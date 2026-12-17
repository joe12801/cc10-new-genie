package com.cc10.xiaozhi;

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
        // 先用 MIC：KWS 用 MIC 源识别语音正常；VOICE_RECOGNITION 会和原厂精灵常驻的
        // 4 通道 VOICE_RECOGNITION 录音共用处理路径，上行音频被处理坏，云端识别全是「嗯不。」。
        int[] sources = {MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.VOICE_RECOGNITION};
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
        return readFrame(frame, 0, frame.length);
    }

    /**
     * 往 frame[off..off+len) 里读，返回实际读到的样本数。
     * 注意：AudioRecord.read 是「有数据就返回」，实测常只给 ~80 样本（5ms），
     * 不一定读满 len；调用方要自己攒满 320 样本（20ms）再送 Opus 编码。
     */
    int readFrame(short[] frame, int off, int len) {
        AudioRecord r = record;
        if (r == null) return 0;
        int n = r.read(frame, off, len);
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
