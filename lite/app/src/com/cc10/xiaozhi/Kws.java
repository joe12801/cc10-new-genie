package com.cc10.xiaozhi;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.util.Log;

import com.k2fsa.sherpa.onnx.FeatureConfig;
import com.k2fsa.sherpa.onnx.KeywordSpotter;
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig;
import com.k2fsa.sherpa.onnx.KeywordSpotterResult;
import com.k2fsa.sherpa.onnx.OnlineModelConfig;
import com.k2fsa.sherpa.onnx.OnlineStream;
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig;
import com.k2fsa.sherpa.onnx.QnnConfig;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;

/**
 * 离线唤醒词检测（sherpa-onnx KWS，移植自 phone-ai-assistant/KwsDetector.kt）。
 *
 * 待命时开着麦克风，把 20ms 一帧的 PCM 喂给 zipformer-transducer 关键词模型，
 * 命中回调一次并自行停下——后面接的是一整轮对话，麦克风要让出去。
 * 命中后不自动重启，由 XiaozhiBridge 在这一轮结束回到待命时再叫起来。
 */
final class Kws {

    static final String TAG = "CC10Assistant";
    static final int RATE = 16000;
    static final int FRAME = 320;

    interface Callback {
        void onKeyword(String keyword);
    }

    private final Context ctx;
    private final Callback cb;
    private volatile boolean running;
    private volatile Thread thread;
    private volatile AudioRecord rec;

    /**
     * 唤醒模型加载在 CC10 上要 5~6 秒（手机约 2 秒），每轮对话结束都重载的话，
     * 用户喊唤醒词会长时间没反应。这里缓存一份 spotter（按「模型目录 + 唤醒词」认），
     * 下次 start 只建 stream，几十毫秒就能开听。
     */
    private static KeywordSpotter cachedSpotter;
    private static String cachedKey;

    Kws(Context ctx, Callback cb) {
        this.ctx = ctx;
        this.cb = cb;
    }

    boolean isRunning() {
        Thread t = thread;
        return t != null && t.isAlive();
    }

    synchronized boolean start(final String wakeWord) {
        if (isRunning()) return true;
        if (WakeWords.isPorcupine(ctx)) {
            running = true;
            Thread t = new Thread(new Runnable() {
                @Override public void run() { loopPv(wakeWord); }
            }, "xz-kws-pv");
            t.setDaemon(true);
            thread = t;
            t.start();
            return true;
        }
        final File dir = KwsModel.ensure(ctx);
        if (dir == null) {
            Log.w(TAG, "xz kws: model missing");
            return false;
        }
        final String line = WakeWords.install(dir, wakeWord);
        running = true;
        Thread t = new Thread(new Runnable() {
            @Override public void run() { loop(dir, line); }
        }, "xz-kws");
        t.setDaemon(true);
        thread = t;
        t.start();
        return true;
    }

    private static synchronized KeywordSpotter acquireSpotter(File dir, String line) {
        String key = dir.getAbsolutePath() + "|" + line;
        if (cachedSpotter != null && key.equals(cachedKey)) return cachedSpotter;
        releaseCached();
        cachedSpotter = newSpotter(dir);
        cachedKey = key;
        return cachedSpotter;
    }

    static synchronized void releaseCached() {
        KeywordSpotter s = cachedSpotter;
        cachedSpotter = null;
        cachedKey = null;
        if (s != null) {
            try { s.release(); } catch (Exception ignored) {}
        }
    }

    void stop() {
        running = false;
        AudioRecord r = rec;
        if (r != null) {
            try { r.stop(); } catch (Exception ignored) {}
        }
        Thread t = thread;
        if (t != null && t != Thread.currentThread()) {
            try { t.join(1500); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }

    private AudioRecord openMic(int source) {
        return openMic(source, FRAME);
    }

    private AudioRecord openMic(int source, int frameLen) {
        int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (min <= 0) return null;
        AudioRecord r;
        try {
            r = new AudioRecord(source, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    Math.max(min, frameLen * 2 * 8));
        } catch (Exception e) {
            return null;
        }
        if (r.getState() != AudioRecord.STATE_INITIALIZED) {
            r.release();
            return null;
        }
        try {
            r.startRecording();
        } catch (Exception e) {
            r.release();
            return null;
        }
        return r;
    }

    private static String nameOf(int src) {
        if (src == MediaRecorder.AudioSource.VOICE_RECOGNITION) return "VOICE_RECOGNITION";
        if (src == MediaRecorder.AudioSource.MIC) return "MIC";
        return "src#" + src;
    }

    private void loop(File dir, String line) {
        AudioRecord record = null;
        OnlineStream stream = null;
        String hit = "";
        try {
            long t0 = System.currentTimeMillis();
            KeywordSpotter spotter = acquireSpotter(dir, line);
            stream = spotter.createStream("");
            int src = MediaRecorder.AudioSource.MIC;
            record = openMic(src);
            rec = record;
            if (record == null) {
                Log.w(TAG, "xz kws: mic open failed src=" + nameOf(src));
                return;
            }
            Log.i(TAG, "xz kws ready in " + (System.currentTimeMillis() - t0) + "ms src=" + nameOf(src));

            short[] frame = new short[FRAME];
            float[] floats = new float[FRAME];
            int silent = 0, frames = 0, peakAll = 0;
            while (running) {
                int n = record.read(frame, 0, FRAME);
                if (n <= 0) {
                    if (!running) break;
                    continue;
                }
                int peak = 0;
                for (int i = 0; i < n; i++) {
                    int v = Math.abs(frame[i]);
                    if (v > peak) peak = v;
                }
                if (peak > peakAll) peakAll = peak;
                frames++;
                // 每 5 秒记一次电平：现场「听不见」时，这一行能分清是没数据还是没唤醒
                if (frames % 250 == 0) {
                    Log.i(TAG, "xz kws level src=" + nameOf(src) + " peak=" + peakAll);
                    peakAll = 0;
                }
                // 连续 3 秒整帧近零：这一路没数据（被别的应用占着 / 音源不对），换 VOICE_RECOGNITION 再试
                if (peak < 60) {
                    silent++;
                    if (silent >= 150 && src == MediaRecorder.AudioSource.MIC) {
                        Log.w(TAG, "xz kws: MIC 3s silent, switch VOICE_RECOGNITION");
                        try { record.stop(); } catch (Exception ignored) {}
                        try { record.release(); } catch (Exception ignored) {}
                        src = MediaRecorder.AudioSource.VOICE_RECOGNITION;
                        record = openMic(src);
                        rec = record;
                        silent = 0;
                        if (record == null) {
                            Log.w(TAG, "xz kws: VOICE_RECOGNITION open failed");
                            return;
                        }
                        continue;
                    }
                } else {
                    silent = 0;
                }

                if (n == FRAME) {
                    for (int i = 0; i < FRAME; i++) floats[i] = frame[i] / 32768f;
                    stream.acceptWaveform(floats, RATE);
                } else {
                    float[] f2 = new float[n];
                    for (int i = 0; i < n; i++) f2[i] = frame[i] / 32768f;
                    stream.acceptWaveform(f2, RATE);
                }
                while (spotter.isReady(stream)) spotter.decode(stream);
                KeywordSpotterResult r = spotter.getResult(stream);
                if (r != null && r.getKeyword() != null && r.getKeyword().length() > 0) {
                    hit = r.getKeyword();
                    Log.i(TAG, "xz kws hit: " + hit);
                    break;
                }
            }
        } catch (Throwable e) {
            Log.w(TAG, "xz kws loop exit: " + e.getClass().getSimpleName() + " " + e.getMessage());
        } finally {
            if (record != null) {
                try { record.stop(); } catch (Exception ignored) {}
                try { record.release(); } catch (Exception ignored) {}
            }
            rec = null;
            try { if (stream != null) stream.release(); } catch (Exception ignored) {}
            // spotter 留在缓存里（下次 start 免去 5~6 秒加载），shutdown 时统一释放
            running = false;
            if (thread == Thread.currentThread()) thread = null;
        }
        if (hit.length() > 0) {
            try {
                cb.onKeyword(hit);
            } catch (Exception e) {
                Log.w(TAG, "xz kws cb err", e);
            }
        }
    }

    /**
     * Porcupine 引擎主循环：帧长 512（32ms @ 16k），short[] 直接进引擎，
     * 命中返回关键词下标（单关键词恒为 0）。日志沿用 sherpa 版格式便于对照。
     */
    private void loopPv(String wakeWord) {
        AudioRecord record = null;
        long handle = 0;
        String hit = "";
        final float sens = WakeWords.pvSensitivity(ctx);
        try {
            long t0 = System.currentTimeMillis();
            handle = PvWake.init(ctx, WakeWords.PV_PPN, sens);
            final int frameLen = PvWake.frameLength();
            int src = MediaRecorder.AudioSource.MIC;
            record = openMic(src, frameLen);
            rec = record;
            if (record == null) {
                Log.w(TAG, "xz kws: mic open failed src=" + nameOf(src));
                return;
            }
            Log.i(TAG, "xz kws ready in " + (System.currentTimeMillis() - t0)
                    + "ms src=" + nameOf(src) + " engine=porcupine ppn=" + WakeWords.PV_PPN
                    + " frame=" + frameLen + " sens=" + sens);

            short[] frame = new short[frameLen];
            int silent = 0, frames = 0, peakAll = 0;
            while (running) {
                int n = record.read(frame, 0, frameLen);
                if (n <= 0) {
                    if (!running) break;
                    continue;
                }
                int peak = 0;
                for (int i = 0; i < n; i++) {
                    int v = Math.abs(frame[i]);
                    if (v > peak) peak = v;
                }
                if (peak > peakAll) peakAll = peak;
                frames++;
                // 每 ~5 秒（156 帧 * 32ms）记一次电平
                if (frames % 156 == 0) {
                    Log.i(TAG, "xz kws level src=" + nameOf(src) + " engine=porcupine peak=" + peakAll);
                    peakAll = 0;
                }
                // 连续约 3 秒整帧近零：这一路没数据（被占着 / 音源不对），换 VOICE_RECOGNITION 再试
                if (peak < 60) {
                    silent++;
                    if (silent >= 95 && src == MediaRecorder.AudioSource.MIC) {
                        Log.w(TAG, "xz kws: MIC 3s silent, switch VOICE_RECOGNITION");
                        try { record.stop(); } catch (Exception ignored) {}
                        try { record.release(); } catch (Exception ignored) {}
                        src = MediaRecorder.AudioSource.VOICE_RECOGNITION;
                        record = openMic(src, frameLen);
                        rec = record;
                        silent = 0;
                        if (record == null) {
                            Log.w(TAG, "xz kws: VOICE_RECOGNITION open failed");
                            return;
                        }
                        continue;
                    }
                } else {
                    silent = 0;
                }
                if (n == frameLen) {
                    int idx = PvWake.process(handle, frame);
                    if (idx >= 0) {
                        hit = wakeWord;
                        Log.i(TAG, "xz kws hit: " + hit + " engine=porcupine idx=" + idx);
                        break;
                    }
                }
            }
        } catch (Throwable e) {
            Log.w(TAG, "xz kws pv loop exit: " + e.getClass().getSimpleName() + " " + e.getMessage());
        } finally {
            if (record != null) {
                try { record.stop(); } catch (Exception ignored) {}
                try { record.release(); } catch (Exception ignored) {}
            }
            rec = null;
            PvWake.delete(handle);
            running = false;
            if (thread == Thread.currentThread()) thread = null;
        }
        if (hit.length() > 0) {
            try {
                cb.onKeyword(hit);
            } catch (Exception e) {
                Log.w(TAG, "xz kws cb err", e);
            }
        }
    }

    static KeywordSpotter newSpotter(File dir) {
        FeatureConfig feat = new FeatureConfig(16000, 80, 0.0f);
        OnlineTransducerModelConfig trans = new OnlineTransducerModelConfig(
                KwsModel.encoderOf(dir).getAbsolutePath(),
                KwsModel.decoderOf(dir).getAbsolutePath(),
                KwsModel.joinerOf(dir).getAbsolutePath(),
                new QnnConfig());
        OnlineModelConfig mc = new OnlineModelConfig();
        mc.setTransducer(trans);
        mc.setTokens(new File(dir, "tokens.txt").getAbsolutePath());
        mc.setNumThreads(1);
        mc.setProvider("cpu");
        mc.setModelType("zipformer2");

        KeywordSpotterConfig kc = new KeywordSpotterConfig();
        kc.setFeatConfig(feat);
        kc.setModelConfig(mc);
        kc.setMaxActivePaths(4);
        kc.setKeywordsFile(new File(dir, "keywords.txt").getAbsolutePath());
        kc.setKeywordsScore(1.5f);
        kc.setKeywordsThreshold(0.25f);
        kc.setNumTrailingBlanks(1);
        // 一定要传 null 的 AssetManager：给了它又给绝对路径，sherpa 会当成走 assets，
        // 读不到直接 abort 整个进程
        return new KeywordSpotter(null, kc);
    }

    // ---------------------------------------------------------------- 离线自检

    /**
     * 拿一段 16k/单声道/16bit 的 WAV 走一遍模型，不碰麦克风。
     * adb: am start-foreground-service -n com.cc10.assistant/.AssistantService --es xz_kws_file /sdcard/a.wav
     */
    static String detectFile(Context ctx, String path, String wakeWord) {
        if (WakeWords.isPorcupine(ctx)) return detectFilePv(ctx, path);
        File dir = KwsModel.ensure(ctx);
        if (dir == null) return "no model";
        WakeWords.install(dir, wakeWord);
        KeywordSpotter spotter = null;
        OnlineStream stream = null;
        try {
            File f = new File(path);
            if (!f.isFile()) return "no file: " + path;
            short[] pcm = readWav16k(f);
            if (pcm == null) return "bad wav (need 16k/mono/16bit)";
            spotter = newSpotter(dir);
            stream = spotter.createStream("");
            int chunk = 3200;
            String hit = "";
            for (int i = 0; i < pcm.length; i += chunk) {
                int n = Math.min(chunk, pcm.length - i);
                float[] fl = new float[n];
                for (int j = 0; j < n; j++) fl[j] = pcm[i + j] / 32768f;
                stream.acceptWaveform(fl, RATE);
                while (spotter.isReady(stream)) spotter.decode(stream);
                KeywordSpotterResult r = spotter.getResult(stream);
                if (r != null && r.getKeyword() != null && r.getKeyword().length() > 0) {
                    hit = r.getKeyword();
                    Log.i(TAG, "xz kws file hit: " + hit + " @" + i);
                    spotter.reset(stream);
                }
            }
            return hit.length() > 0 ? hit : "(no hit)";
        } catch (Throwable e) {
            Log.w(TAG, "xz kws detectFile failed", e);
            return "error: " + e;
        } finally {
            try { if (stream != null) stream.release(); } catch (Exception ignored) {}
            try { if (spotter != null) spotter.release(); } catch (Exception ignored) {}
        }
    }

    /** Porcupine 离线自检：拿 16k/单声道/16bit wav 走一遍引擎，按 512 样本切帧。 */
    static String detectFilePv(Context ctx, String path) {
        long handle = 0;
        try {
            File f = new File(path);
            if (!f.isFile()) return "no file: " + path;
            short[] pcm = readWav16k(f);
            if (pcm == null) return "bad wav (need 16k/mono/16bit)";
            handle = PvWake.init(ctx, WakeWords.PV_PPN, WakeWords.pvSensitivity(ctx));
            int frameLen = PvWake.frameLength();
            short[] frame = new short[frameLen];
            for (int i = 0; i + frameLen <= pcm.length; i += frameLen) {
                System.arraycopy(pcm, i, frame, 0, frameLen);
                int idx = PvWake.process(handle, frame);
                if (idx >= 0) {
                    Log.i(TAG, "xz kws file hit: " + WakeWords.PV_WAKE + " @" + i);
                    return WakeWords.PV_WAKE;
                }
            }
            return "(no hit)";
        } catch (Throwable e) {
            Log.w(TAG, "xz pv detectFile failed", e);
            return "error: " + e;
        } finally {
            PvWake.delete(handle);
        }
    }

    private static short[] readWav16k(File f) throws Exception {
        DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(f)));
        try {
            byte[] h = new byte[12];
            in.readFully(h);
            if (!(h[0] == 'R' && h[1] == 'I' && h[2] == 'F' && h[3] == 'F'
                    && h[8] == 'W' && h[9] == 'A' && h[10] == 'V' && h[11] == 'E')) return null;
            int rate = 16000, channels = 1, bits = 16;
            while (true) {
                byte[] id = new byte[4];
                try {
                    in.readFully(id);
                } catch (Exception e) {
                    return null;
                }
                long size = Integer.reverseBytes(in.readInt()) & 0xFFFFFFFFL;
                String name = new String(id, "US-ASCII");
                if (name.equals("fmt ")) {
                    int want = (int) Math.min(size, 64);
                    byte[] fmt = new byte[Math.max(want, 16)];
                    in.readFully(fmt, 0, want);
                    channels = (fmt[2] & 0xFF) | ((fmt[3] & 0xFF) << 8);
                    rate = (fmt[4] & 0xFF) | ((fmt[5] & 0xFF) << 8)
                            | ((fmt[6] & 0xFF) << 16) | ((fmt[7] & 0xFF) << 24);
                    bits = (fmt[14] & 0xFF) | ((fmt[15] & 0xFF) << 8);
                    if (size > want) skip(in, size - want);
                } else if (name.equals("data")) {
                    if (bits != 16 || rate != 16000 || channels != 1) return null;
                    int n = (int) Math.min(size, 64L * 1024 * 1024);
                    n -= n % 2;
                    byte[] raw = new byte[n];
                    int got = 0;
                    try {
                        while (got < n) {
                            int k = in.read(raw, got, n - got);
                            if (k <= 0) break;
                            got += k;
                        }
                    } catch (Exception ignored) {}
                    got -= got % 2;
                    short[] pcm = new short[got / 2];
                    for (int i = 0; i < pcm.length; i++) {
                        int lo = raw[i * 2] & 0xFF;
                        int hi = raw[i * 2 + 1];
                        pcm[i] = (short) ((hi << 8) | lo);
                    }
                    return pcm;
                } else {
                    skip(in, size);
                }
            }
        } finally {
            try { in.close(); } catch (Exception ignored) {}
        }
    }

    private static void skip(DataInputStream in, long n) throws Exception {
        while (n > 0) {
            long s = in.skip(n);
            if (s <= 0) {
                in.readByte();
                s = 1;
            }
            n -= s;
        }
    }
}
