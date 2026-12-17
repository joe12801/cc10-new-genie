package com.cc10.assistant;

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
 * 小智语音桥：本地 sherpa 唤醒 + 小智云协议（OTA → WSS → Opus 双向）。
 *
 * 状态机：
 *   CONNECTING ──(hello 完成)──> READY ──(唤醒词)──> WAKING ──(开麦)──> LISTENING
 *        ^                        ^                                           │ stt
 *        │ 断线/失败                │ 播完/超时                                 v
 *        └────────────────────────┴────────── SPEAKING <──(tts start)──── THINKING
 *
 * 与 AssistantService 的旧链路（精灵 ASR → handle()）并存：
 *  - 唤醒词「小智小智」走本桥（云端 LLM + 云端 TTS）；
 *  - 唤醒词「天猫精灵」仍走原 handle()（点播/听书/音量等设备控制）。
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

    private final Context ctx;
    private final AssistantService svc;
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
    private volatile String lastStt = "";
    private volatile String lastReply = "";
    private volatile int reconnectTries;
    private volatile int connSeq;

    XiaozhiBridge(AssistantService svc) {
        this.svc = svc;
        this.ctx = svc;
    }

    synchronized void start() {
        enabled = !"0".equals(svc.cfg("xz_enable", "1"));
        wakeWord = svc.cfg("xz_wake", WakeWords.DEFAULT);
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
        Log.i(TAG, "xz start wake=" + wakeWord);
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

    /** config.json 热更新时调用：开关或唤醒词变了。 */
    synchronized void onConfigChanged() {
        boolean want = !"0".equals(svc.cfg("xz_enable", "1"));
        String ww = svc.cfg("xz_wake", WakeWords.DEFAULT);
        boolean wordChanged = !ww.equals(wakeWord);
        wakeWord = ww;
        if (!want && enabled) {
            Log.i(TAG, "xz disabled by config");
            stopKws();
            stopListening();
            player.stop();
            XiaozhiClient c = client;
            client = null;
            if (c != null) c.close();
            enabled = false;
            state = S_OFF;
            if (netExec != null) netExec.shutdownNow();
            if (wakeExec != null) wakeExec.shutdownNow();
        } else if (want && !enabled) {
            state = S_OFF;
            start();
        } else if (wordChanged && state == S_READY) {
            Log.i(TAG, "xz wake word changed -> " + ww);
            stopKws();
            startKws();
        }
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

    private void onKwsHit(String kw) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastWakeAt < 1500) return;
        if (state != S_READY) {
            Log.i(TAG, "xz kws hit ignored state=" + state);
            return;
        }
        lastWakeAt = now;
        state = S_WAKING;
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
            svc.playWake();
            // 等应答音放出去再开麦，免得把它自己录进去
            Thread.sleep(450);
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

    private boolean startListening(XiaozhiClient c) {
        XzRecorder r = new XzRecorder();
        if (!r.start()) return false;
        recorder = r;
        listening = true;
        state = S_LISTENING;
        c.startListening("auto");
        Log.i(TAG, "xz listen start");
        final XzRecorder rr = r;
        final XiaozhiClient cc = c;
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                short[] frame = new short[OpusCodec.FRAME_SAMPLES];
                int frames = 0;
                int peakAll = 0;
                try {
                    while (listening && !stopped) {
                        int n = rr.readFrame(frame);
                        if (n <= 0) continue;
                        short[] pcm = (n == frame.length) ? frame : Arrays.copyOf(frame, n);
                        if (frames < 250) {
                            for (int i = 0; i < n; i++) {
                                int v = Math.abs(pcm[i]);
                                if (v > peakAll) peakAll = v;
                            }
                            if (++frames == 250) Log.i(TAG, "xz up level peak=" + peakAll);
                        }
                        byte[] packet = uploadCodec.encode(pcm);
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

    private void onSpeechText(String text) {
        lastStt = text;
        Log.i(TAG, "xz stt: " + text);
        if (state == S_LISTENING) {
            stopListening();
            state = S_THINKING;
            Log.i(TAG, "xz -> thinking");
        }
    }

    private void onReplyText(String text) {
        lastReply = text;
        Log.i(TAG, "xz reply: " + text);
    }

    private void onTtsStart(int rate) {
        if (state == S_LISTENING) stopListening();
        player.start(rate);
        state = S_SPEAKING;
        Log.i(TAG, "xz tts start rate=" + rate);
    }

    private void onTtsAudio(short[] pcm) {
        player.write(pcm);
    }

    private void onTtsStop() {
        Log.i(TAG, "xz tts stop");
        player.finish();
        if (state == S_SPEAKING || state == S_THINKING || state == S_LISTENING) {
            state = S_READY;
            final XiaozhiClient c = client;
            ExecutorService ex = wakeExec;
            if (ex != null && !ex.isShutdown()) {
                ex.submit(new Runnable() {
                    @Override public void run() {
                        try { Thread.sleep(350); } catch (InterruptedException ignored) { return; }
                        if (state == S_READY && !stopped && enabled && c != null && c.isReady()) startKws();
                    }
                });
            }
        }
    }

    // ------------------------------------------------------------ MCP（最小应答）

    private void onMcp(JSONObject payload) {
        if (payload == null) return;
        String method = payload.optString("method");
        if (!payload.has("id") || payload.isNull("id")) {
            Log.i(TAG, "xz mcp notify " + method);
            return;
        }
        Object id = payload.opt("id");
        Log.i(TAG, "xz mcp " + method);
        try {
            if ("initialize".equals(method) || "server/discover".equals(method)) {
                JSONObject result = new JSONObject();
                result.put("protocolVersion", "2024-11-05");
                result.put("capabilities", new JSONObject().put("tools", new JSONObject()));
                JSONObject info = new JSONObject();
                info.put("name", "cc10-assistant");
                info.put("version", "1.0");
                result.put("serverInfo", info);
                replyMcp(id, result);
            } else if ("ping".equals(method)) {
                replyMcp(id, new JSONObject());
            } else if ("tools/list".equals(method)) {
                replyMcp(id, new JSONObject().put("tools", new JSONArray()));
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

    /** 文字注入（调试 / 替代说话）：只在待命态可用。 */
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
        stopKws();
        c.sendText(text);
        Log.i(TAG, "xz sendText: " + text);
        return true;
    }

    /** 本地链路（点播/听书/旧 TTS）开始说话时，把正在进行的云端对话掐掉。 */
    void interrupt(String why) {
        int st = state;
        if (st != S_WAKING && st != S_LISTENING && st != S_THINKING && st != S_SPEAKING) return;
        Log.i(TAG, "xz interrupt: " + why + " state=" + st);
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
        return "state=" + state + " enabled=" + enabled + " wake=" + wakeWord
                + " ws=" + (c != null && c.isReady()) + " stt=" + lastStt + " reply=" + lastReply;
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
