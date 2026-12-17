package com.cc10.assistant;

import java.util.Arrays;

import io.github.jaredmdobson.concentus.OpusApplication;
import io.github.jaredmdobson.concentus.OpusDecoder;
import io.github.jaredmdobson.concentus.OpusEncoder;
import io.github.jaredmdobson.concentus.OpusSignal;

/**
 * 上下行的 Opus 编解码（纯 Java Concentus，移植自 phone-ai-assistant/OpusCodec.kt）。
 * 上行固定 16k / 单声道 / 20ms 一帧；下行采样率由服务端 tts 消息决定（当前 24k）。
 */
final class OpusCodec {

    static final int INPUT_RATE = 16000;
    static final int FRAME_MS = 20;
    static final int FRAME_SAMPLES = INPUT_RATE * FRAME_MS / 1000;
    private static final int MAX_PACKET = 1275;

    private final OpusEncoder encoder;
    private OpusDecoder decoder;
    private int decoderRate;

    OpusCodec() {
        OpusEncoder e = null;
        try {
            e = new OpusEncoder(INPUT_RATE, 1, OpusApplication.OPUS_APPLICATION_VOIP);
            e.setBitrate(24000);
            e.setComplexity(5);
            e.setUseVBR(true);
            e.setSignalType(OpusSignal.OPUS_SIGNAL_VOICE);
        } catch (Exception ex) {
            e = null;
        }
        encoder = e;
    }

    byte[] encode(short[] pcm) throws Exception {
        if (encoder == null) throw new IllegalStateException("opus encoder init failed");
        byte[] out = new byte[MAX_PACKET];
        int n = encoder.encode(pcm, 0, pcm.length, out, 0, out.length);
        if (n < 0) throw new IllegalStateException("opus encode error " + n);
        return n == out.length ? out : Arrays.copyOf(out, n);
    }

    short[] decode(byte[] packet, int sampleRate) throws Exception {
        if (decoder == null || decoderRate != sampleRate) {
            decoder = new OpusDecoder(sampleRate, 1);
            decoderRate = sampleRate;
        }
        short[] pcm = new short[sampleRate * FRAME_MS / 1000];
        int n = decoder.decode(packet, 0, packet.length, pcm, 0, pcm.length, false);
        if (n <= 0) return new short[0];
        return n == pcm.length ? pcm : Arrays.copyOf(pcm, n);
    }
}
