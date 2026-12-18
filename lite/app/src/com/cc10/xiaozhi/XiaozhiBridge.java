package com.cc10.xiaozhi;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 小智语音桥：本地 sherpa 唤醒 + 小智云协议（OTA → WSS → Opus 双向）+ 精简 MCP 工具。
 *
 * 状态机：
 *   CONNECTING ──(hello 完成)──> READY ──(唤醒词)──> WAKING ──(开麦)──> LISTENING
 *        ^                        ^                                           │ stt
 *        │ 断线/失败                │ 播完/超时                                 v
 *        └────────────────────────┴────────── SPEAKING <──(tts start)──── THINKING
 *
 * 多轮对话（照 phone-ai-assistant 的 sessionUntil 逻辑抄过来）：
 *  - 听到真话（stt 非语气词）→ sessionUntil = now + 90s，会话一直续着；
 *  - TTS 念完 → 若在连续对话会话内（且不是打字、音乐没在放）→ 400ms 后直接续听 follow-up，
 *    下一句不用再喊唤醒词；
 *  - follow-up 10 秒没人说话 / 听到的只是语气词 → 会话结束回待命，重新等唤醒词。
 *
 * 提速（照 freefall 思路）：
 *  - 待命时预热 AudioTrack（XzPlayer.warm），首帧 TTS 到了直接写；
 *  - 本地即时命令（LiteQuick）：暂停播放/静音/打开设置/回桌面/现在几点等，stt 一到
 *    直接本地干 + 局域网 TTS 快答（固定文案预合成缓存），不走云端大模型；
 *  - 每轮打 LATENCY 分段计时（唤醒→开麦→识别→首句→起播→首音→念完），看瓶颈在哪。
 */
final class XiaozhiBridge {

    static final String TAG = "CC10Assistant";

    static final int S_OFF = 0;
    static final int S_CONNECTING = 1;
    static final int S_READY = 2;
    static final int S_WAKING = 3;
    static final int S_LISTENING = 4;
    static final int S_THINKING = 5;
    static final int S_SPEAKING = 6;

    /** 听音看门狗：这么久没有像人声的电平就当用户没说话，收麦回待命。 */
    private static final int LISTEN_IDLE_MS = 10000;
    /** 单轮听音硬上限：一直有环境噪音也不会无限听下去。 */
    private static final int LISTEN_MAX_MS = 30000;
    /** 本地「像人声」的电平阈值（安静房间实测底噪峰值 ~800）。 */
    private static final int VOICE_PEAK = 1500;

    /** 一场连续对话的静默上限（phone-ai-assistant SESSION_IDLE_MS）：最后一句之后晾 90s 回待命。 */
    private static final long SESSION_IDLE_MS = 90000L;
    /** 连续对话：TTS 念完隔多久续听（phone TAIL_CHAT_MS=400）。 */
    private static final long TAIL_CHAT_MS = 400L;
    /** 回唤醒词待命：TTS 念完隔多久重开 KWS（留一点喇叭尾音）。 */
    private static final long TAIL_WAKE_MS = 300L;
    /** 本地快答念完后压制云端残余 TTS 的窗口（phone QUICK_TAIL_MS=1500）。 */
    private static final long QUICK_TAIL_MS = 1500L;

    // ---- 六钟打点（照 freefall 的 six clocks / phone TurnClock）----
    private static final int T_WAKE = 0;
    private static final int T_LISTEN = 1;
    private static final int T_STT = 2;
    private static final int T_REPLY = 3;
    private static final int T_TTS = 4;
    private static final int T_FIRST = 5;
    private static final int T_STOP = 6;

    private final Context ctx;
    private final LiteService svc;
    private final XzPlayer player = new XzPlayer();
    private final OpusCodec uploadCodec = new OpusCodec();

    private ExecutorService netExec;
    private ExecutorService wakeExec;

    volatile int state = S_OFF;
    volatile boolean enabled;
    volatile boolean stopped;
    volatile String wakeWord = WakeWords.DEFAULT;
    volatile XiaozhiClient client;
    private volatile Kws kws;
    private volatile XzRecorder recorder;
    private volatile Thread upThread;
    private volatile boolean listening;
    private volatile long lastWakeAt;
    volatile String lastStt = "";
    volatile String lastReply = "";
    private volatile int reconnectTries;
    private volatile int connSeq;
    private volatile long listenStartAt;
    private volatile long lastVoiceAt;
    private volatile boolean followUpListen;
    /** 文字注入的一问一答：答完回唤醒待命，不顺手开麦做连续对话。 */
    private volatile boolean textTurn;
    /** 这次唤醒顺手暂停了音乐：如果用户没说话（听音超时），把音乐接着放。 */
    private volatile boolean wakePausedMusic;
    /** 连续对话的会话截止时间（elapsedRealtime）；0 表示不在会话里。 */
    private volatile long sessionUntil;
    /** 本地快答正在进行：云端这一轮推来的 reply/tts 全部丢弃。 */
    private volatile boolean quickBusy;
    /** 本地快答结束后再压云端残余 TTS 到这个时刻（elapsedRealtime）。 */
    private volatile long quickUntil;
    /** 最近一轮的 LATENCY 摘要（调试/状态用）。 */
    volatile String lastLatency = "";

    private final Object clockLock = new Object();
    private long turnId;
    private long turnStartAt;
    private final long[] marks = new long[7];

    XiaozhiBridge(LiteService svc) {
        this.svc = svc;
        this.ctx = svc;
    }

    synchronized void start() {
        enabled = !"0".equals(svc.cfg("xz_enable", "1"));
        wakeWord = WakeWords.display(ctx, svc.cfg("xz_wake", WakeWords.DEFAULT));
        if (!enabled) {
            Log.i(TAG, "xz disabled (xz_enable=0)");
            return;
        }
        if (state != S_OFF) return;
        stopped = false;
        state = S_CONNECTING;
        reconnectTries = 0;
        netExec = Executors.newSingleThreadExecutor();
        wakeExec = Executors.newSingleThreadExecutor();
        Log.i(TAG, "xz start wake=" + wakeWord + " continue=" + svc.cfg("xz_continue", "1"));
        netExec.submit(new Runnable() {
            @Override public void run() { connectLoop(); }
        });
    }

    synchronized void shutdown() {
        stopped = true;
        enabled = false;
        state = S_OFF;
        Log.i(TAG, "xz shutdown");
        stopKws();
        Kws.releaseCached();
        stopListening();
        player.stop();
        XiaozhiClient c = client;
        client = null;
        if (c != null) c.close();
        if (netExec != null) netExec.shutdownNow();
        if (wakeExec != null) wakeExec.shutdownNow();
    }

    // ------------------------------------------------------------ 六钟打点

    private void beginTurn(int stage) {
        synchronized (clockLock) {
            long now = SystemClock.elapsedRealtime();
            turnId++;
            turnStartAt = now;
            Arrays.fill(marks, 0L);
            marks[stage] = now;
        }
    }

    private void markTurn(int stage) {
        synchronized (clockLock) {
            if (turnStartAt == 0L) {
                long now = SystemClock.elapsedRealtime();
                turnId++;
                turnStartAt = now;
                Arrays.fill(marks, 0L);
                marks[stage] = now;
                return;
            }
            if (marks[stage] == 0L) marks[stage] = SystemClock.elapsedRealtime();
        }
    }

    private void span(StringBuilder sb, String name, int a, int b) {
        long x = marks[a], y = marks[b];
        if (x > 0 && y > 0 && y >= x) sb.append(" ").append(name).append("=").append(y - x).append("ms");
    }

    private void logTurn(String why) {
        String line;
        synchronized (clockLock) {
            if (turnStartAt == 0L) return;
            StringBuilder sb = new StringBuilder();
            sb.append("turn#").append(turnId);
            span(sb, "唤醒→开麦", T_WAKE, T_LISTEN);
            span(sb, "开麦→识别", T_LISTEN, T_STT);
            span(sb, "识别→首句", T_STT, T_REPLY);
            span(sb, "识别→起播", T_STT, T_TTS);
            span(sb, "识别→首音", T_STT, T_FIRST);
            span(sb, "起播→首音", T_TTS, T_FIRST);
            span(sb, "首音→念完", T_FIRST, T_STOP);
            span(sb, "唤醒→首音", T_WAKE, T_FIRST);
            if (why != null && why.length() > 0) sb.append(" | ").append(why);
            line = sb.toString();
        }
        lastLatency = line;
        Log.i(TAG, "xz latency " + line);
    }

    // ------------------------------------------------------------ 连接

    private long backoff() {
        int t = Math.min(8, 1 + reconnectTries);
        if (reconnectTries < 10) reconnectTries++;
        return t * 1000L;
    }

    private static String shortTok(String t) {
        if (t == null) return "";
        return t.length() > 8 ? t.substring(0, 8) + "…" : t;
    }

    private final class Conn implements XiaozhiClient.Listener {
        XiaozhiClient c;
        final CountDownLatch latch = new CountDownLatch(1);
        volatile String closedReason = "";

        @Override public void onConnected() {
            Log.i(TAG, "xz tcp/tls/ws ok, hello sent");
        }

        @Override public void onSessionReady() {
            Log.i(TAG, "xz session ready");
            latch.countDown();
            onReady(c);
        }

        @Override public void onSpeechText(String text) {
            XiaozhiBridge.this.onSpeechText(text);
        }

        @Override public void onReplyText(String text) {
            XiaozhiBridge.this.onReplyText(text);
        }

        @Override public void onTtsStart(int sampleRate) {
            XiaozhiBridge.this.onTtsStart(sampleRate);
        }

        @Override public void onTtsAudio(short[] pcm) {
            XiaozhiBridge.this.onTtsAudio(pcm);
        }

        @Override public void onTtsStop() {
            XiaozhiBridge.this.onTtsStop();
        }

        @Override public void onMcp(JSONObject payload) {
            XiaozhiBridge.this.onMcp(payload);
        }

        @Override public void onAlert(String status, String message) {
            Log.w(TAG, "xz alert " + status + ": " + message);
        }

        @Override public void onClosed(String reason) {
            closedReason = reason;
            latch.countDown();
            onConnClosed(this, reason);
        }
    }

    private void connectLoop() {
        while (!stopped && enabled) {
            try {
                if (state != S_CONNECTING) {
                    Thread.sleep(400);
                    continue;
                }
                String[] id = OtaClient.identity(ctx);
                OtaClient.Result r = OtaClient.fetch(id[0], id[1]);
                if (r.needActivation()) {
                    Log.i(TAG, "xz ota need activation code=" + r.code + " (去 xiaozhi.me 输入)");
                    writeFile("xz_code.txt", r.code);
                    Thread.sleep(4000);
                    continue;
                }
                if (!r.ready()) {
                    Log.w(TAG, "xz ota failed: " + r.error);
                    Thread.sleep(backoff());
                    continue;
                }
                Log.i(TAG, "xz ota ok dev=" + id[0] + " ws=" + r.url + " token=" + shortTok(r.token));

                final int seq = ++connSeq;
                final Conn conn = new Conn();
                conn.c = new XiaozhiClient(r.url, id[0], id[1], r.token, conn);
                client = conn.c;
                conn.c.connect();
                boolean ok = conn.latch.await(20, TimeUnit.SECONDS);
                if (!ok || !conn.c.isReady()) {
                    Log.w(TAG, "xz ws not ready: " + (ok ? conn.closedReason : "timeout"));
                    conn.c.close();
                    if (client == conn.c) client = null;
                    if (state != S_OFF) state = S_CONNECTING;
                    Thread.sleep(backoff());
                    continue;
                }
                reconnectTries = 0;
                onReady(conn.c);
                // 留在这里直到这条连接断开
                while (!stopped && enabled && seq == connSeq && client == conn.c && conn.c.isReady()) {
                    Thread.sleep(500);
                }
                if (client == conn.c) {
                    client = null;
                    conn.c.close();
                }
                if (!stopped && enabled && state != S_OFF) {
                    state = S_CONNECTING;
                    Log.i(TAG, "xz -> reconnecting");
                }
            } catch (InterruptedException e) {
                return;
            } catch (Throwable e) {
                Log.w(TAG, "xz connect err: " + e);
                try { Thread.sleep(2000); } catch (InterruptedException ie) { return; }
            }
        }
    }

    private void onConnClosed(Conn conn, String reason) {
        if (client != conn.c) return;
        Log.w(TAG, "xz conn lost: " + reason);
        sessionUntil = 0;
        quickBusy = false;
        quickUntil = 0;
        stopListening();
        player.stop();
        stopKws();
        if (!stopped && enabled && state != S_OFF) {
            state = S_CONNECTING;
            Log.i(TAG, "xz -> reconnecting");
        }
    }

    private void onReady(XiaozhiClient c) {
        if (stopped || !enabled) return;
        if (client != c) return;
        if (state == S_CONNECTING) {
            state = S_READY;
            Log.i(TAG, "xz ready (standby)");
            // freefall 的 warm 思路：待命就把 AudioTrack 建好，首帧 TTS 到直接写
            player.warm(c.ttsSampleRate());
            startKws();
        }
    }

    // ------------------------------------------------------------ 唤醒

    synchronized void startKws() {
        if (stopped || !enabled || state != S_READY) return;
        XiaozhiClient c = client;
        if (c == null || !c.isReady()) return;
        if (kws != null && kws.isRunning()) return;
        final Kws k = new Kws(ctx, new Kws.Callback() {
            @Override public void onKeyword(String kw) {
                onKwsHit(kw);
            }
        });
        kws = k;
        boolean ok = k.start(wakeWord);
        Log.i(TAG, "xz kws start wake=" + wakeWord + " ok=" + ok);
    }

    private void stopKws() {
        Kws k = kws;
        if (k != null) k.stop();
    }

    /** 播报期间同时听唤醒词：用户喊「小智小智」可随时打断它的话。 */
    private void startBargeKws() {
        if (stopped || !enabled || state != S_SPEAKING) return;
        XiaozhiClient c = client;
        if (c == null || !c.isReady()) return;
        if (kws != null && kws.isRunning()) return;
        final Kws k = new Kws(ctx, new Kws.Callback() {
            @Override public void onKeyword(String kw) {
                onKwsHit(kw);
            }
        });
        kws = k;
        boolean ok = k.start(wakeWord);
        if (!ok) Log.w(TAG, "xz barge kws start failed");
    }

    /** 调试入口：不等真实唤醒词命中，直接模拟一次唤醒。 */
    void debugWake() {
        onKwsHit(wakeWord);
    }

    private void onKwsHit(String kw) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastWakeAt < 1500) return;
        int st = state;
        if (st == S_THINKING || st == S_SPEAKING) {
            // 说话/思考时也开着唤醒检测：用户再喊一声「小智小智」立刻掐掉当前播报重新听（打断）
            lastWakeAt = now;
            textTurn = false;
            quickBusy = false;
            quickUntil = 0;
            stopKws();
            stopListening();
            player.stop();
            XiaozhiClient old = client;
            if (old != null) old.abort();
            state = S_WAKING;
            sessionUntil = now + SESSION_IDLE_MS;
            beginTurn(T_WAKE);
            Log.i(TAG, "xz barge-in wake: " + kw + " from=" + stateName(st));
            ExecutorService ex0 = wakeExec;
            if (ex0 != null && !ex0.isShutdown()) {
                ex0.submit(new Runnable() {
                    @Override public void run() { wakeFlow(); }
                });
            }
            return;
        }
        if (st != S_READY) {
            Log.i(TAG, "xz kws hit ignored state=" + st);
            return;
        }
        lastWakeAt = now;
        textTurn = false;
        state = S_WAKING;
        beginTurn(T_WAKE);
        Log.i(TAG, "xz wake hit: " + kw);
        ExecutorService ex = wakeExec;
        if (ex == null || ex.isShutdown()) return;
        ex.submit(new Runnable() {
            @Override public void run() { wakeFlow(); }
        });
    }

    private void wakeFlow() {
        try {
            stopKws();
            // 正在放歌时先暂停（含还在 prepare 的）：不然麦克风里全是歌，云端识别不了用户在说什么
            try {
                if (svc.music != null && svc.music.isActive() && !svc.music.isPaused()) {
                    boolean ok = svc.music.pause();
                    if (ok) wakePausedMusic = true;
                    Log.i(TAG, "xz wake: music paused ok=" + ok);
                }
            } catch (Throwable ignored) {}
            svc.playWake();
            // 等应答音放出去再开麦，免得把它自己录进去（wake.wav 提示音 0.15~0.65s，留一点输出余响）
            Thread.sleep(700);
            XiaozhiClient c = client;
            if (c == null || !c.isReady()) {
                Log.w(TAG, "xz wake: ws not ready, wait reconnect");
                long deadline = SystemClock.elapsedRealtime() + 10000;
                while (!stopped && enabled && SystemClock.elapsedRealtime() < deadline) {
                    if (state != S_WAKING) {
                        Log.i(TAG, "xz wake: state changed " + state);
                        return;
                    }
                    c = client;
                    if (c != null && c.isReady()) break;
                    Thread.sleep(150);
                }
            }
            if (stopped || state != S_WAKING) {
                Log.i(TAG, "xz wake: aborted state=" + state);
                return;
            }
            if (c == null || !c.isReady()) {
                Log.w(TAG, "xz wake: no connection, back to standby");
                state = S_READY;
                startKws();
                return;
            }
            if (!startListening(c)) {
                Log.w(TAG, "xz wake: mic open failed");
                state = S_READY;
                startKws();
            }
        } catch (Throwable e) {
            Log.w(TAG, "xz wake err: " + e);
            if (state == S_WAKING) state = S_READY;
            startKws();
        }
    }

    // ------------------------------------------------------------ 听 / 说

    private boolean startListening(XiaozhiClient c) { return startListening(c, false); }

    private boolean startListening(XiaozhiClient c, boolean followUp) {
        XzRecorder r = new XzRecorder();
        if (!r.start()) return false;
        recorder = r;
        listening = true;
        state = S_LISTENING;
        long now = SystemClock.elapsedRealtime();
        listenStartAt = now;
        lastVoiceAt = now;
        followUpListen = followUp;
        if (sessionUntil == 0L) sessionUntil = now + SESSION_IDLE_MS;
        synchronized (clockLock) {
            if (turnStartAt == 0L || marks[T_STOP] != 0L) beginTurn(T_LISTEN);
            else if (marks[T_LISTEN] == 0L) marks[T_LISTEN] = now;
        }
        c.startListening("auto");
        Log.i(TAG, "xz listen start" + (followUp ? " follow-up" : ""));
        final XzRecorder rr = r;
        final XiaozhiClient cc = c;
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                short[] frame = new short[OpusCodec.FRAME_SAMPLES];
                int filled = 0;
                int frames = 0;
                int peakLog = 0;
                try {
                    while (listening && !stopped) {
                        // AudioRecord.read 常常只返回一小块（实测 ~80 样本 = 5ms），
                        // 必须攒满 320 样本（20ms）再编码：hello 里声明的就是 20ms 一帧。
                        int n = rr.readFrame(frame, filled, frame.length - filled);
                        if (n <= 0) continue;
                        filled += n;
                        if (filled < frame.length) continue;
                        filled = 0;
                        int peak = 0;
                        for (int i = 0; i < frame.length; i++) {
                            int v = Math.abs(frame[i]);
                            if (v > peak) peak = v;
                        }
                        long tnow = SystemClock.elapsedRealtime();
                        if (peak >= VOICE_PEAK) lastVoiceAt = tnow;
                        if (state == S_LISTENING
                                && (tnow - lastVoiceAt > LISTEN_IDLE_MS
                                    || tnow - listenStartAt > LISTEN_MAX_MS)) {
                            Log.i(TAG, "xz listen timeout follow=" + followUpListen);
                            listenTimeout();
                            break;
                        }
                        frames++;
                        if (peak > peakLog) peakLog = peak;
                        if (frames % 50 == 0) {
                            Log.i(TAG, "xz up level peak=" + peakLog + " frames=" + frames);
                            peakLog = 0;
                        }
                        byte[] packet = uploadCodec.encode(frame);
                        cc.sendAudio(packet);
                    }
                } catch (Exception e) {
                    Log.w(TAG, "xz up err: " + e);
                }
                Log.i(TAG, "xz up end");
            }
        }, "xz-up");
        t.setDaemon(true);
        upThread = t;
        t.start();
        return true;
    }

    /** 调试入口：把 16k 单声道 s16le PCM 文件当麦克风上行（实时节奏 20ms/帧），验证云端 STT 链路。 */
    void debugSendAudioFile(final String path) {
        final XiaozhiClient c = client;
        if (c == null || !c.isReady()) {
            Log.w(TAG, "xz audio file: ws not ready state=" + state);
            return;
        }
        if (state != S_READY) {
            Log.w(TAG, "xz audio file: busy state=" + state);
            return;
        }
        stopKws();
        listening = true;
        textTurn = false;
        followUpListen = false;
        long now = SystemClock.elapsedRealtime();
        listenStartAt = now;
        lastVoiceAt = now;
        sessionUntil = now + SESSION_IDLE_MS;
        beginTurn(T_LISTEN);
        state = S_LISTENING;
        c.startListening("auto");
        Log.i(TAG, "xz listen start file=" + path);
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                int frames = 0;
                try {
                    java.io.FileInputStream in = new java.io.FileInputStream(path);
                    byte[] buf = new byte[OpusCodec.FRAME_SAMPLES * 2];
                    short[] frame = new short[OpusCodec.FRAME_SAMPLES];
                    long t0 = SystemClock.elapsedRealtime();
                    while (listening && !stopped) {
                        int got = 0;
                        while (got < buf.length) {
                            int k = in.read(buf, got, buf.length - got);
                            if (k < 0) break;
                            got += k;
                        }
                        if (got < buf.length) break;
                        for (int i = 0; i < frame.length; i++) {
                            frame[i] = (short) ((buf[i * 2] & 0xFF) | (buf[i * 2 + 1] << 8));
                        }
                        byte[] packet = uploadCodec.encode(frame);
                        c.sendAudio(packet);
                        frames++;
                        long wait = t0 + frames * OpusCodec.FRAME_MS - SystemClock.elapsedRealtime();
                        if (wait > 0) Thread.sleep(wait);
                    }
                    in.close();
                } catch (Exception e) {
                    Log.w(TAG, "xz up file err: " + e);
                }
                Log.i(TAG, "xz up file done frames=" + frames);
                if (listening) stopListening();
                Log.i(TAG, "xz up end");
            }
        }, "xz-up");
        t.setDaemon(true);
        upThread = t;
        t.start();
    }

    /** 听了一会儿没人说话：收麦回待命，重新等唤醒词（也代表这场连续对话结束了）。 */
    private void listenTimeout() {
        if (state != S_LISTENING) return;
        boolean wasFollow = followUpListen;
        stopListening();
        state = S_READY;
        sessionUntil = 0;   // 沉默就是这场对话结束了，别再续听（phone watchdog 同款）
        logTurn(wasFollow ? "续听沉默" : "沉默");
        // 唤醒后没人说话（误唤醒/只是想接着听歌）：把刚才暂停的音乐续上
        if (wakePausedMusic) {
            wakePausedMusic = false;
            try {
                if (svc.music != null && svc.music.isPaused() && svc.music.resume()) {
                    Log.i(TAG, "xz listen timeout: music resumed");
                }
            } catch (Throwable ignored) {}
        }
        XiaozhiClient c = client;
        // 告诉服务端这一轮不要了：否则它可能晚一拍把识别结果/TTS 推回来。
        if (c != null && c.isReady()) c.abort("silence");
        Log.i(TAG, "xz listen timeout -> standby");
        ExecutorService ex = wakeExec;
        if (ex != null && !ex.isShutdown() && c != null && c.isReady()) {
            ex.submit(new Runnable() {
                @Override public void run() {
                    try { Thread.sleep(150); } catch (InterruptedException ignored) { return; }
                    if (state == S_READY && !stopped && enabled) startKws();
                }
            });
        }
    }

    private void stopListening() {
        if (!listening) return;
        listening = false;
        XzRecorder r = recorder;
        recorder = null;
        if (r != null) r.stop();
        Thread t = upThread;
        upThread = null;
        if (t != null && t != Thread.currentThread()) {
            try { t.join(300); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        XiaozhiClient c = client;
        if (c != null) c.stopListening();
    }

    /**
     * 只有语气词/噪音的识别结果（「嗯。」「哦。」「啊」这类）：多半是环境声、电视或自己播报的尾音，
     * 云端却会当成人话接一句闲聊 → 开启连续对话时自说自话停不下来。直接丢弃回待命。
     */
    private static boolean isNoiseFiller(String t) {
        if (t == null) return true;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < t.length(); i++) {
            char ch = t.charAt(i);
            if (Character.isLetterOrDigit(ch)) sb.append(ch);
        }
        String s = sb.toString();
        if (s.length() == 0) return true;
        if (s.length() > 3) return false;
        final String fillers = "嗯哦噢啊呃额唉哎诶嘿哈呵嗷喔咩么嘛呀吧呢呐哪唔呜";
        for (int i = 0; i < s.length(); i++) {
            if (fillers.indexOf(s.charAt(i)) < 0) return false;
        }
        return true;
    }

    private void onSpeechText(String text) {
        if (state != S_LISTENING) {
            // 已经超时回待命 / 被掐掉的旧轮次，服务端晚到的 stt 不接
            Log.i(TAG, "xz stt ignored state=" + state + ": " + text);
            return;
        }
        if (quickBusy) {
            Log.i(TAG, "xz stt ignored (quick): " + text);
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (!textTurn && isNoiseFiller(text)) {
            Log.i(TAG, "xz stt filler ignored: " + text);
            stopListening();
            state = S_READY;
            sessionUntil = 0;   // 噪音：这场会话结束，回待命
            logTurn("噪音");
            if (wakePausedMusic) {
                wakePausedMusic = false;
                try {
                    if (svc.music != null && svc.music.isPaused() && svc.music.resume()) {
                        Log.i(TAG, "xz stt filler: music resumed");
                    }
                } catch (Throwable ignored) {}
            }
            XiaozhiClient c0 = client;
            if (c0 != null && c0.isReady()) c0.abort("noise");
            startKws();
            return;
        }
        // 真听到人说话了，会话往后延：连续对话是「说到你不想说为止」（phone 同款）
        sessionUntil = now + SESSION_IDLE_MS;
        lastVoiceAt = now;
        if (quickUntil != Long.MAX_VALUE) quickUntil = 0L;
        markTurn(T_STT);
        lastStt = text;
        wakePausedMusic = false;   // 用户真说话了：音乐先保持暂停，由用户决定要不要「继续播放」
        Log.i(TAG, "xz stt: " + text);
        // 本地即时命令（freefall 零模型快答）：命中就本地干 + 本地出声，不上去问云端大模型
        if (!textTurn) {
            LiteQuick.Cmd q = LiteQuick.parse(text);
            if (q != null && canQuick(q)) {
                Log.i(TAG, "xz quick: " + text + " -> " + q);
                stopListening();
                runQuick(q, text);
                return;
            }
        }
        stopListening();
        state = S_THINKING;
        Log.i(TAG, "xz -> thinking");
    }

    /** 这个本地命令现在能不能直接办（办不了就交云端，别硬答）。 */
    private boolean canQuick(LiteQuick.Cmd q) {
        // 报时/日期不本地快答：局域网 TTS 现场合成要 ~5s，云端 time_now 首音只要 ~1.9s（实测）
        if (q.kind == LiteQuick.K_CLOCK) return false;
        if (q.kind == LiteQuick.K_OPEN_APP) {
            try {
                return svc.resolveApp(q.app) != null;
            } catch (Throwable e) {
                return false;
            }
        }
        if (q.kind == LiteQuick.K_MUSIC) {
            if (svc.music == null) return false;
            try {
                // 唤醒时若音乐在放，wakeFlow 已经先把它暂停了；这时说「暂停播放」就本地确认一下，
                // 说「继续播放」把 wakeFlow 暂停的那首接着放，不用再去云端绕一圈。
                if ("pause".equals(q.action)) return svc.music.isActive();
                if ("resume".equals(q.action)) return svc.music.isPaused();
                if ("stop".equals(q.action)) return svc.music.isActive();
                if ("next".equals(q.action) || "prev".equals(q.action)) return svc.music.isActive();
            } catch (Throwable e) {
                return false;
            }
            return false;
        }
        return true;
    }

    /**
     * 本地快答：把这一轮从云端手里接过来（phone runQuick 同款）。
     * abort 掐掉云端这一轮，本地执行 + 局域网 TTS 出声；念完按连续对话规矩回到续听或唤醒待命。
     */
    private void runQuick(final LiteQuick.Cmd q, final String raw) {
        final XiaozhiClient c = client;
        quickBusy = true;
        quickUntil = Long.MAX_VALUE;
        state = S_SPEAKING;
        textTurn = false;
        final long t0 = SystemClock.elapsedRealtime();
        markTurn(T_REPLY);
        if (c != null && c.isReady()) c.abort("quick");
        Log.i(TAG, "xz quick start: " + q);
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                boolean spoken = false;
                boolean cloudFallback = false;
                boolean rebootAfter = false;
                try {
                    String say = null;
                    if (q.kind == LiteQuick.K_MUSIC) {
                        if ("pause".equals(q.action) && svc.music.isPaused()) {
                            // 唤醒时已先暂停：直接本地回执，不再重复 pause
                            say = "已暂停播放。";
                        } else if ("next".equals(q.action) || "prev".equals(q.action)) {
                            String r = svc.musicControl(q.action);
                            if (r.startsWith("下一首") || r.startsWith("上一首")) say = "好的。";
                            else cloudFallback = true;   // 已经最后一首 / 没在放：交云端说清楚
                        } else {
                            String r = svc.musicControl(q.action);
                            if (r.startsWith("已暂停") || r.startsWith("继续播放") || r.startsWith("已停止")) {
                                if ("pause".equals(q.action)) say = "已暂停播放。";
                                else if ("resume".equals(q.action)) say = "继续播放。";
                                else say = "已停止播放。";
                            } else {
                                cloudFallback = true;   // 状态对不上（例如已经没在放）：交云端说清楚
                            }
                        }
                    } else if (q.kind == LiteQuick.K_VOLUME) {
                        if ("up".equals(q.action)) {
                            svc.volumeAction("up", -1);
                            say = "音量已调大。";
                        } else if ("down".equals(q.action)) {
                            svc.volumeAction("down", -1);
                            say = "音量已调小。";
                        } else if ("mute".equals(q.action)) {
                            svc.volumeAction("mute", -1);
                            say = "已静音。";
                        } else if ("unmute".equals(q.action)) {
                            svc.volumeAction("unmute", -1);
                            say = "已取消静音。";
                        } else if ("set".equals(q.action)) {
                            svc.volumeAction("set", q.value);
                            say = "音量已调好。";
                        }
                    } else if (q.kind == LiteQuick.K_OPEN_APP) {
                        String r = svc.openAppByName(q.app);
                        Log.i(TAG, "xz quick open: " + r);
                        if (r.startsWith("已打开")) say = "好的。";
                        else cloudFallback = true;
                    } else if (q.kind == LiteQuick.K_HOME) {
                        svc.goHome();
                        say = "已回到桌面。";
                    } else if (q.kind == LiteQuick.K_POWER) {
                        // 重启天猫精灵（CC10 盒子本身）：先本地念确认语，念完再 su -c reboot
                        say = "好的，正在重启天猫精灵。";
                        rebootAfter = true;
                    } else if (q.kind == LiteQuick.K_CLOCK) {
                        say = LiteQuick.clockText(q.clockKind, System.currentTimeMillis());
                        cloudFallback = true;   // 本地 TTS 念不出来时退回云端（time_now）
                    }
                    if (say != null) {
                        lastReply = say;
                        markTurn(T_TTS);
                        spoken = svc.quickSpeak(say);
                    }
                } catch (Throwable e) {
                    Log.w(TAG, "xz quick err: " + e);
                }
                quickBusy = false;
                quickUntil = SystemClock.elapsedRealtime() + QUICK_TAIL_MS;
                markTurn(T_STOP);
                logTurn("本地 " + q);
                Log.i(TAG, "xz quick done in " + (SystemClock.elapsedRealtime() - t0)
                        + "ms spoken=" + spoken + (cloudFallback && !spoken ? " -> fallback cloud" : ""));
                if (rebootAfter) {
                    // 重启天猫精灵：等确认语尾音放完再 reboot；成功则进程随重启结束，失败回待命
                    try { Thread.sleep(spoken ? 800 : 100); } catch (InterruptedException ignored) {}
                    boolean ok = svc.rebootDevice();
                    Log.i(TAG, "xz quick reboot: ok=" + ok);
                    if (ok) return;
                    quickUntil = 0L;
                    state = S_READY;
                    startKws();
                    return;
                }
                if (cloudFallback && !spoken) {
                    // 本地没办成 / 没念出来：退回云端处理这句话（此时已 abort 上一轮，用文字直发）
                    quickUntil = 0L;
                    XiaozhiClient cc = client;
                    state = S_READY;
                    if (cc != null && cc.isReady()) {
                        sendText(raw);
                    } else {
                        startKws();
                    }
                    return;
                }
                state = S_READY;
                resumeAfterSpeak();
            }
        }, "xz-quick");
        t.setDaemon(true);
        t.start();
    }

    /** 一轮说完（云端 TTS 或本地快答）之后的去向：续听（连续对话）或回唤醒待命。 */
    private void resumeAfterSpeak() {
        if (stopped || !enabled || state != S_READY) return;
        final long now = SystemClock.elapsedRealtime();
        final boolean musicBusy = svc.music != null && svc.music.isActive() && !svc.music.isPaused();
        // 连续对话默认开（与 phone-ai-assistant prefs.continuous 默认 true 一致），xz_continue=0 可关
        final boolean continuous = "1".equals(svc.cfg("xz_continue", "1"));
        final boolean inSession = now < sessionUntil;
        final boolean wasText = textTurn;
        textTurn = false;
        final boolean cont = continuous && inSession && !wasText && !musicBusy;
        if (musicBusy) Log.i(TAG, "xz no follow-up: music playing");
        ExecutorService ex = wakeExec;
        if (ex == null || ex.isShutdown()) {
            sessionUntil = 0;
            startKws();
            return;
        }
        if (cont) {
            Log.i(TAG, "xz follow-up in " + TAIL_CHAT_MS + "ms (session left "
                    + ((sessionUntil - now) / 1000) + "s)");
            ex.submit(new Runnable() {
                @Override public void run() {
                    try { Thread.sleep(TAIL_CHAT_MS); } catch (InterruptedException ignored) { return; }
                    if (stopped || !enabled || state != S_READY) return;
                    XiaozhiClient cc = client;
                    if (cc == null || !cc.isReady()) {
                        sessionUntil = 0;
                        startKws();
                        return;
                    }
                    if (SystemClock.elapsedRealtime() >= sessionUntil) {
                        sessionUntil = 0;
                        startKws();
                        return;
                    }
                    if (!startListening(cc, true)) {
                        Log.w(TAG, "xz follow-up mic failed");
                        sessionUntil = 0;
                        startKws();
                    }
                }
            });
        } else {
            sessionUntil = 0;
            ex.submit(new Runnable() {
                @Override public void run() {
                    try { Thread.sleep(TAIL_WAKE_MS); } catch (InterruptedException ignored) { return; }
                    if (state == S_READY && !stopped && enabled) startKws();
                }
            });
        }
    }

    private void onReplyText(String text) {
        if (quickBusy || SystemClock.elapsedRealtime() < quickUntil) {
            Log.i(TAG, "xz reply ignored (quick): " + text);
            return;
        }
        if (state != S_THINKING && state != S_SPEAKING) {
            Log.i(TAG, "xz reply ignored state=" + state + ": " + text);
            return;
        }
        lastReply = text;
        markTurn(T_REPLY);
        Log.i(TAG, "xz reply: " + text);
    }

    private void onTtsStart(int rate) {
        long now = SystemClock.elapsedRealtime();
        if (quickBusy || now < quickUntil) {
            Log.i(TAG, "xz tts start ignored (quick)");
            return;
        }
        if (state != S_THINKING && state != S_LISTENING && state != S_SPEAKING) {
            Log.i(TAG, "xz tts start ignored state=" + state);
            return;
        }
        if (state == S_LISTENING) stopListening();
        markTurn(T_TTS);
        player.start(rate);
        state = S_SPEAKING;
        Log.i(TAG, "xz tts start rate=" + rate);
        startBargeKws();
    }

    private void onTtsAudio(short[] pcm) {
        if (quickBusy || SystemClock.elapsedRealtime() < quickUntil) return;
        if (state != S_SPEAKING) return;
        markTurn(T_FIRST);
        player.write(pcm);
    }

    private void onTtsStop() {
        long now = SystemClock.elapsedRealtime();
        if (quickBusy || now < quickUntil) {
            Log.i(TAG, "xz tts stop ignored (quick)");
            return;
        }
        if (state != S_SPEAKING && state != S_THINKING && state != S_LISTENING) {
            Log.i(TAG, "xz tts stop ignored state=" + state);
            return;
        }
        Log.i(TAG, "xz tts stop");
        final XiaozhiClient c = client;
        ExecutorService ex = wakeExec;
        if (ex == null || ex.isShutdown()) {
            player.finish();
            return;
        }
        ex.submit(new Runnable() {
            @Override public void run() {
                // finish() 要把 AudioTrack 缓冲的尾巴放完（最多 2.5s），别卡住 WebSocket 读线程
                player.finish();
                int st = state;
                if (st != S_SPEAKING && st != S_THINKING && st != S_LISTENING) return;
                markTurn(T_STOP);
                logTurn("播完");
                state = S_READY;
                // 下一轮待命前先把轨道建好（warm）
                try { player.warm(c == null ? 24000 : c.ttsSampleRate()); } catch (Throwable ignored) {}
                resumeAfterSpeak();
            }
        });
    }

    // ------------------------------------------------------------ MCP（精简工具集）

    private void onMcp(JSONObject payload) {
        if (payload == null) return;
        String method = payload.optString("method");
        if (!payload.has("id") || payload.isNull("id")) {
            Log.i(TAG, "xz mcp notify " + method);
            return;
        }
        final Object id = payload.opt("id");
        Log.i(TAG, "xz mcp " + method);
        try {
            if ("initialize".equals(method) || "server/discover".equals(method)) {
                JSONObject result = new JSONObject();
                result.put("protocolVersion", "2024-11-05");
                result.put("capabilities", new JSONObject().put("tools", new JSONObject()));
                JSONObject info = new JSONObject();
                info.put("name", "cc10-xiaozhi-lite");
                info.put("version", "1.0");
                result.put("serverInfo", info);
                replyMcp(id, result);
            } else if ("ping".equals(method)) {
                replyMcp(id, new JSONObject());
            } else if ("tools/list".equals(method)) {
                replyMcp(id, new JSONObject().put("tools", svc.tools.listJson()));
            } else if ("tools/call".equals(method)) {
                // abort 和云端 LLM 派工具可能赛跑：本地快答已经办过的事，晚到的云端工具调用别再重复执行
                // （打开应用重复无害，但「声音大一点」重复会加两次音量）
                if (quickBusy || SystemClock.elapsedRealtime() < quickUntil) {
                    Log.i(TAG, "xz tool call ignored (quick)");
                    JSONObject result = new JSONObject();
                    JSONArray content = new JSONArray();
                    content.put(new JSONObject().put("type", "text").put("text", "已由本地直接执行，无需重复操作。"));
                    result.put("content", content);
                    result.put("isError", false);
                    replyMcp(id, result);
                    return;
                }
                final JSONObject params = payload.optJSONObject("params");
                final String name = params == null ? "" : params.optString("name", "");
                final JSONObject args = params == null ? null : params.optJSONObject("arguments");
                // 工具可能干网络/扫包的活，别卡住 WebSocket 读线程
                Thread tt = new Thread(new Runnable() {
                    @Override public void run() {
                        long t0 = SystemClock.elapsedRealtime();
                        String text;
                        try {
                            text = svc.tools.call(name, args == null ? new JSONObject() : args);
                        } catch (Throwable e) {
                            Log.w(TAG, "xz tool " + name + " failed", e);
                            text = "执行失败：" + e.getMessage();
                        }
                        Log.i(TAG, "xz tool> " + name + " " + (args == null ? "{}" : brief(args.toString()))
                                + " (" + (SystemClock.elapsedRealtime() - t0) + "ms) -> " + brief(text));
                        try {
                            JSONObject result = new JSONObject();
                            JSONArray content = new JSONArray();
                            content.put(new JSONObject().put("type", "text").put("text", text));
                            result.put("content", content);
                            result.put("isError", false);
                            replyMcp(id, result);
                        } catch (Exception e) {
                            Log.w(TAG, "xz tool reply err", e);
                        }
                    }
                }, "xz-tool");
                tt.setDaemon(true);
                tt.start();
            } else {
                JSONObject err = new JSONObject();
                err.put("code", -32601);
                err.put("message", "Method not found: " + method);
                XiaozhiClient c = client;
                if (c != null) {
                    JSONObject m = new JSONObject();
                    m.put("jsonrpc", "2.0");
                    m.put("id", id);
                    m.put("error", err);
                    c.sendMcp(m);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "xz mcp err", e);
        }
    }

    private static String brief(String s) {
        if (s == null) return "";
        return s.length() > 120 ? s.substring(0, 120) + "…" : s;
    }

    private void replyMcp(Object id, JSONObject result) throws Exception {
        XiaozhiClient c = client;
        if (c == null) return;
        JSONObject m = new JSONObject();
        m.put("jsonrpc", "2.0");
        m.put("id", id);
        m.put("result", result);
        c.sendMcp(m);
    }

    // ------------------------------------------------------------ 对外

    /** 文字注入（调试 / 替代说话）：只在待命态可用，一问一答不续听（phone sendText 同款）。 */
    boolean sendText(String text) {
        XiaozhiClient c = client;
        if (c == null || !c.isReady()) {
            Log.w(TAG, "xz sendText: not ready state=" + state);
            return false;
        }
        if (state != S_READY) {
            Log.w(TAG, "xz sendText: busy state=" + state);
            return false;
        }
        state = S_THINKING;
        textTurn = true;
        sessionUntil = 0L;
        stopKws();
        beginTurn(T_STT);
        c.sendText(text);
        Log.i(TAG, "xz sendText: " + text);
        return true;
    }

    /** 正在进行的云端对话掐掉（比如本地要播提示音时）。 */
    void interrupt(String why) {
        int st = state;
        if (st != S_WAKING && st != S_LISTENING && st != S_THINKING && st != S_SPEAKING) return;
        Log.i(TAG, "xz interrupt: " + why + " state=" + st);
        logTurn("打断:" + why);
        textTurn = false;
        sessionUntil = 0;
        quickBusy = false;
        quickUntil = 0;
        stopListening();
        player.stop();
        XiaozhiClient c = client;
        if (c != null) c.abort();
        state = S_READY;
        ExecutorService ex = wakeExec;
        if (ex != null && !ex.isShutdown() && c != null && c.isReady()) {
            ex.submit(new Runnable() {
                @Override public void run() {
                    try { Thread.sleep(200); } catch (InterruptedException ignored) { return; }
                    if (state == S_READY && !stopped && enabled) startKws();
                }
            });
        }
    }

    String status() {
        XiaozhiClient c = client;
        long now = SystemClock.elapsedRealtime();
        long left = sessionUntil > now ? (sessionUntil - now) / 1000 : 0;
        return "state=" + stateName(state) + " enabled=" + enabled + " wake=" + wakeWord
                + " ws=" + (c != null && c.isReady()) + " stt=" + lastStt + " reply=" + lastReply
                + " cont=" + ("1".equals(svc.cfg("xz_continue", "1")) ? "on" : "off")
                + " session=" + (left > 0 ? left + "s" : "0");
    }

    static String stateName(int s) {
        switch (s) {
            case S_OFF: return "off";
            case S_CONNECTING: return "connecting";
            case S_READY: return "standby";
            case S_WAKING: return "waking";
            case S_LISTENING: return "listening";
            case S_THINKING: return "thinking";
            case S_SPEAKING: return "speaking";
            default: return "?" + s;
        }
    }

    private void writeFile(String name, String content) {
        try {
            FileOutputStream out = new FileOutputStream(new File(ctx.getFilesDir(), name));
            out.write(content.getBytes("UTF-8"));
            out.flush();
            out.close();
        } catch (Exception e) {
            Log.w(TAG, "xz write " + name + " failed: " + e.getMessage());
        }
    }
}
