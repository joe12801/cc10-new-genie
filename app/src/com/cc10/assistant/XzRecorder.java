package com.cc10.assistant;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;

/**
 * 16k / 单声道 / 16bit 的麦克风采集，一次读满一帧（320 样本 = 20ms）。
 * 移植自 phone-ai-assistant/Recorder.kt（去掉通话管道/预录等手机专用部分）。
 */
final class XzRecorder {

    private AudioRecord record;

    boolean start() {
        stop();
        int min = AudioRecord.getMinBufferSize(
                OpusCodec.INPUT_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (min <= 0) return false;
        int buffer = Math.max(min, OpusCodec.FRAME_SAMPLES * 2 * 4);
        int[] sources = {MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC};
        for (int src : sources) {
            AudioRecord r = null;
            try {
                r = new AudioRecord(src, OpusCodec.INPUT_RATE, AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT, buffer);
                if (r.getState() != AudioRecord.STATE_INITIALIZED) {
                    try { r.release(); } catch (Exception ignored) {}
                    continue;
                }
                r.startRecording();
                record = r;
                return true;
            } catch (Exception e) {
                if (r != null) {
                    try { r.release(); } catch (Exception ignored) {}
                }
            }
        }
        return false;
    }

    /** 阻塞读一帧，返回实际样本数；出错或已停止返回 0。 */
    int readFrame(short[] frame) {
        AudioRecord r = record;
        if (r == null) return 0;
        int n = r.read(frame, 0, frame.length);
        return n > 0 ? n : 0;
    }

    void stop() {
        AudioRecord r = record;
        record = null;
        if (r == null) return;
        try { r.stop(); } catch (Exception ignored) {}
        try { r.release(); } catch (Exception ignored) {}
    }
}
