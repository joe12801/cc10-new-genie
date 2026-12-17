package com.cc10.xiaozhi;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

/**
 * 小智 TTS 播放（移植自 phone-ai-assistant/Player.kt，并适配 CC10）。
 *
 * 关键差异：CC10 的静音循环每 120ms 把 STREAM_MUSIC / STREAM_TTS 压到 0（封精灵播报），
 * 只有 STREAM_ALARM 不在 KEEP_UNMUTED 里、不受影响，所以这里用 USAGE_ALARM，
 * 和现有 speak()（MediaPlayer STREAM_ALARM）走同一条流，音量由 alarm_volume 控制。
 *
 * 提速（照 freefall「先热身，别在关键路径上现建」）：
 *  - warm()：待命时就把 AudioTrack 建好，云端 tts/start 一到直接写第一帧；
 *  - 建轨时申请 PERFORMANCE_MODE_LOW_LATENCY（API 26+），不认就退回普通模式。
 *
 * finish() 按 playbackHeadPosition 把缓冲里的尾巴放完再释放：stop() 会直接丢掉最后几百毫秒。
 */
final class XzPlayer {

    static final String TAG = "CC10Assistant";

    private AudioTrack track;
    private int rate;
    private long written;
    private boolean playing;

    /** 预热好的空轨：还没 play()，等第一句 TTS 来直接接手。 */
    private AudioTrack warm;
    private int warmRate;

    synchronized void start(int sampleRate) {
        if (sampleRate <= 0) return;
        if (track != null && rate == sampleRate) {
            if (!playing) {
                try {
                    track.play();
                    playing = true;
                } catch (Exception ignored) {}
            }
            return;
        }
        stop();
        AudioTrack t;
        if (warm != null && warmRate == sampleRate) {
            t = warm;
            warm = null;
            warmRate = 0;
        } else {
            releaseWarm();
            t = build(sampleRate);
        }
        if (t == null) {
            Log.w(TAG, "xz player: build failed rate=" + sampleRate);
            return;
        }
        try {
            t.play();
        } catch (Exception e) {
            try { t.release(); } catch (Exception ignored) {}
            return;
        }
        track = t;
        rate = sampleRate;
        written = 0;
        playing = true;
        Log.i(TAG, "xz player start rate=" + sampleRate);
    }

    /** 提前把轨道建好（只建不播、不出声）；重复调用无害，正在播时不抢。 */
    synchronized void warm(int sampleRate) {
        if (sampleRate <= 0) return;
        if (playing || track != null) return;
        if (warm != null && warmRate == sampleRate) return;
        releaseWarm();
        AudioTrack t = build(sampleRate);
        if (t == null) return;
        warm = t;
        warmRate = sampleRate;
    }

    private void releaseWarm() {
        if (warm != null) {
            try { warm.release(); } catch (Exception ignored) {}
            warm = null;
            warmRate = 0;
        }
    }

    @SuppressWarnings("deprecation")
    private AudioTrack build(int sampleRate) {
        int min = AudioTrack.getMinBufferSize(
                sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (min <= 0) return null;
        // 先试低延迟模式（API 26+），个别机型不认就退回普通模式
        if (Build.VERSION.SDK_INT >= 26) {
            try {
                AudioAttributes attrs = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build();
                AudioFormat fmt = new AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build();
                AudioTrack t = new AudioTrack.Builder()
                        .setAudioAttributes(attrs)
                        .setAudioFormat(fmt)
                        .setBufferSizeInBytes(min * 4)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                        .build();
                if (t.getState() == AudioTrack.STATE_INITIALIZED) return t;
                try { t.release(); } catch (Exception ignored) {}
            } catch (Throwable e) {
                Log.w(TAG, "xz player low-latency build err: " + e);
            }
        }
        try {
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build();
            AudioFormat fmt = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build();
            AudioTrack t = new AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(min * 4)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
            if (t.getState() != AudioTrack.STATE_INITIALIZED) {
                t.release();
                return null;
            }
            return t;
        } catch (Throwable e) {
            Log.w(TAG, "xz player build err: " + e);
            // 退回旧构造（stream type = STREAM_ALARM）
            try {
                AudioTrack t = new AudioTrack(android.media.AudioManager.STREAM_ALARM,
                        sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT,
                        min * 4, AudioTrack.MODE_STREAM);
                if (t.getState() != AudioTrack.STATE_INITIALIZED) {
                    t.release();
                    return null;
                }
                return t;
            } catch (Throwable e2) {
                return null;
            }
        }
    }

    synchronized void write(short[] pcm) {
        AudioTrack t = track;
        if (t == null || !playing) return;
        try {
            int n = t.write(pcm, 0, pcm.length);
            if (n > 0) written += n;
        } catch (Exception ignored) {}
    }

    synchronized void stop() {
        playing = false;
        AudioTrack t = track;
        track = null;
        rate = 0;
        written = 0;
        if (t == null) return;
        try {
            t.pause();
            t.flush();
        } catch (Exception ignored) {}
        try { t.release(); } catch (Exception ignored) {}
    }

    /** 把已经写进去的放完再关（最后一句的尾音不被切掉）。 */
    void finish() {
        AudioTrack t;
        int sr;
        long total;
        synchronized (this) {
            playing = false;
            t = track;
            sr = rate;
            total = written;
            track = null;
            rate = 0;
            written = 0;
        }
        if (t == null) return;

        long t0 = SystemClock.elapsedRealtime();
        if (sr > 0 && total > 0) {
            while (SystemClock.elapsedRealtime() - t0 < 2500) {
                long played = t.getPlaybackHeadPosition() & 0xFFFFFFFFL;
                long left = total - played;
                if (left <= 0) break;
                long remainMs = left * 1000 / sr;
                if (remainMs <= 0) break;
                try {
                    Thread.sleep(Math.min(remainMs, 40));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        try {
            t.stop();
            t.flush();
        } catch (Exception ignored) {}
        try { t.release(); } catch (Exception ignored) {}
        Log.i(TAG, "xz tts drain " + (SystemClock.elapsedRealtime() - t0) + "ms " + total + "f");
    }
}
