package com.cc10.assistant;

import android.util.Log;

import java.util.Arrays;

/**
 * 上下行的 Opus 编解码：走原生 libopus（libxzopus.so + libopus.so，随 APK 打包在 lib/armeabi-v7a）。
 * 上行固定 16k / 单声道 / 20ms 一帧；下行采样率由服务端 tts 消息决定（当前 24k）。
 *
 * 以前用纯 Java 的 Concentus（照搬 phone-ai-assistant/OpusCodec.kt），但 CC10 的 Android 8.1
 * ART JIT 会把 Concentus 的定点运算编错（OpusAssert 断言崩溃 / 输出错误），而 vmSafeMode 纯解释
 * 执行又慢 20 倍（150 帧 60 秒），所以改用设备自带的 libopus.so（/system/lib/libopus.so 完整导出
 * opus_encoder / opus_decoder 系列函数），用 26KB 的 libxzopus.so 做 JNI 包装。
 */
final class OpusCodec {

    private static final String TAG = "CC10Assistant";
    static final int INPUT_RATE = 16000;
    static final int FRAME_MS = 20;
    static final int FRAME_SAMPLES = INPUT_RATE * FRAME_MS / 1000;
    private static final int MAX_PACKET = 1275;

    // opus_defines.h 里的常量
    private static final int OPUS_APPLICATION_VOIP = 2048;
    private static final int OPUS_SET_BITRATE_REQUEST = 4002;
    private static final int OPUS_SET_VBR_REQUEST = 4006;
    private static final int OPUS_SET_COMPLEXITY_REQUEST = 4010;
    private static final int OPUS_SET_SIGNAL_REQUEST = 4024;
    private static final int OPUS_SIGNAL_VOICE = 3001;

    private static final boolean LIB_OK;

    static {
        boolean ok = false;
        try {
            System.loadLibrary("xzopus");
            ok = true;
            Log.i(TAG, "xz opus native " + nativeVersion());
        } catch (Throwable t) {
            Log.w(TAG, "xz opus native load failed: " + t);
        }
        LIB_OK = ok;
    }

    private static native String nativeVersion();
    private static native long nativeCreateEncoder(int sampleRate, int channels, int application);
    private static native int nativeCtl(long handle, int request, int value);
    private static native int nativeEncode(long handle, short[] pcm, int frameSamples, byte[] out, int maxOut);
    private static native void nativeDestroyEncoder(long handle);
    private static native long nativeCreateDecoder(int sampleRate, int channels);
    private static native int nativeDecode(long handle, byte[] packet, int pktLen, short[] pcm, int frameSamples);
    private static native void nativeDestroyDecoder(long handle);

    private final long enc;
    private long dec;
    private int decRate;

    OpusCodec() {
        long h = 0;
        if (LIB_OK) {
            try {
                h = nativeCreateEncoder(INPUT_RATE, 1, OPUS_APPLICATION_VOIP);
                if (h != 0) {
                    nativeCtl(h, OPUS_SET_BITRATE_REQUEST, 24000);
                    nativeCtl(h, OPUS_SET_COMPLEXITY_REQUEST, 5);
                    nativeCtl(h, OPUS_SET_VBR_REQUEST, 1);
                    nativeCtl(h, OPUS_SET_SIGNAL_REQUEST, OPUS_SIGNAL_VOICE);
                }
            } catch (Throwable t) {
                h = 0;
            }
        }
        enc = h;
    }

    byte[] encode(short[] pcm) throws Exception {
        if (enc == 0) throw new IllegalStateException("opus encoder init failed");
        byte[] out = new byte[MAX_PACKET];
        int n = nativeEncode(enc, pcm, pcm.length, out, out.length);
        if (n < 0) throw new IllegalStateException("opus encode error " + n);
        return n == out.length ? out : Arrays.copyOf(out, n);
    }

    short[] decode(byte[] packet, int sampleRate) throws Exception {
        synchronized (this) {
            if (dec == 0 || decRate != sampleRate) {
                if (dec != 0) nativeDestroyDecoder(dec);
                dec = nativeCreateDecoder(sampleRate, 1);
                decRate = sampleRate;
            }
            if (dec == 0) throw new IllegalStateException("opus decoder init failed");
            short[] pcm = new short[sampleRate * FRAME_MS / 1000];
            int n = nativeDecode(dec, packet, packet.length, pcm, pcm.length);
            if (n <= 0) return new short[0];
            return n == pcm.length ? pcm : Arrays.copyOf(pcm, n);
        }
    }
}
