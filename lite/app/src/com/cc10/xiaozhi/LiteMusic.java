package com.cc10.xiaozhi;

import android.media.AudioManager;
import android.media.MediaPlayer;
import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * 精简版点歌播放（从旧 AssistantService 里的 MusicPlayer 裁出来，只保留「点一首歌 播放/暂停/继续/停止」）。
 *
 * 音频源：本机自建 Meow Music（config: music_url，默认 http://192.168.2.221:2233）
 *   GET /stream_pcm?song=歌名&singer=歌手 → {title, artist, audio_url}
 *   audio_url 指向 /cache/music/... 的直接 mp3 地址，交给 MediaPlayer。
 *
 * 走 STREAM_ALARM：这台 CC10 原厂精灵的静音循环会每 120ms 把 STREAM_MUSIC/TTS 压 0，
 * 只有 STREAM_ALARM 不受影响（旧版助手验证过，和小智 TTS 同一条流）。
 */
final class LiteMusic {

    static final String TAG = "CC10Assistant";

    static final class Track {
        String title = "";
        String artist = "";
        String url = "";
    }

    private final AudioManager am;
    private final String base;
    private final String token;

    private MediaPlayer mp;
    /** true = 有曲目已起播/暂停中（stop 或自然播完才清） */
    private volatile boolean active;
    private volatile boolean paused;
    private volatile int seq = 0;
    private volatile String title = "";
    private volatile String artist = "";
    private volatile String url = "";

    LiteMusic(AudioManager am, String base, String token) {
        this.am = am;
        this.base = base == null ? "" : base;
        this.token = token == null ? "" : token;
    }

    /** 同步解析播放地址（网络请求，调用方在后台线程里跑）。失败返回 null。 */
    Track lookup(String song, String singer) {
        try {
            if (base.length() == 0) return null;
            String u = base + "/stream_pcm?song=" + URLEncoder.encode(song == null ? "" : song, "UTF-8")
                    + "&singer=" + URLEncoder.encode(singer == null ? "" : singer, "UTF-8");
            HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
            c.setConnectTimeout(10000);
            c.setReadTimeout(40000);
            if (token.length() > 0) c.setRequestProperty("X-Device-Token", token);
            String resp = readAll(c.getInputStream());
            JSONObject j = new JSONObject(resp);
            String au = j.optString("audio_url", "");
            if (au.length() == 0) au = j.optString("audio_full_url", "");
            if (au.length() == 0) return null;
            Track t = new Track();
            t.title = j.optString("title", song == null ? "" : song);
            t.artist = j.optString("artist", singer == null ? "" : singer);
            t.url = au;
            if (t.title.length() == 0) t.title = song;
            return t;
        } catch (Exception e) {
            Log.w(TAG, "music lookup fail: " + e);
            return null;
        }
    }

    /** 先把当前曲目停掉，再起播一首（已解析好的 Track）。 */
    void play(Track t) {
        stop();
        if (t == null || t.url == null || t.url.length() == 0) return;
        final int s = ++seq;
        title = t.title;
        artist = t.artist;
        url = t.url;
        paused = false;
        active = true;
        Log.i(TAG, "music play: " + artist + " - " + title + " " + shortUrl(url));
        try {
            mp = new MediaPlayer();
            mp.setAudioStreamType(AudioManager.STREAM_ALARM);
            mp.setDataSource(url);
            mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override public void onCompletion(MediaPlayer m) {
                    if (s != seq) return;
                    active = false;
                    Log.i(TAG, "music done: " + title);
                }
            });
            mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override public boolean onError(MediaPlayer m, int what, int extra) {
                    Log.e(TAG, "music err " + what + "/" + extra);
                    if (s == seq) active = false;
                    return true;
                }
            });
            mp.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override public void onPrepared(MediaPlayer m) {
                    if (s != seq) return;
                    if (paused) {
                        // 准备期间被暂停了（比如刚点歌就喊了唤醒词）：先不出声，等 resume()
                        Log.i(TAG, "music prepared (paused): " + title);
                        return;
                    }
                    try {
                        m.start();
                        watchSound(s);
                    } catch (Exception e) {
                        Log.e(TAG, "music start err: " + e);
                        active = false;
                    }
                }
            });
            mp.prepareAsync();
        } catch (Exception e) {
            Log.e(TAG, "music play err: " + e);
            active = false;
        }
    }

    /** 起播后 6 秒还没出声（进度一直 0）→ 音源没缓存成功，放弃并标记未在播。 */
    private void watchSound(final int s) {
        new Thread(new Runnable() {
            @Override public void run() {
                long end = System.currentTimeMillis() + 6000;
                while (System.currentTimeMillis() < end) {
                    if (s != seq || !active) return;
                    try {
                        MediaPlayer p = mp;
                        if (p != null && p.getCurrentPosition() > 0) {
                            Log.i(TAG, "music started: " + title + " pos=" + p.getCurrentPosition());
                            return;
                        }
                    } catch (Exception e) {
                        return;
                    }
                    try { Thread.sleep(300); } catch (InterruptedException e) { return; }
                }
                if (s != seq || !active) return;
                Log.e(TAG, "music no sound in 6s: " + title);
                try { if (mp != null) { mp.stop(); mp.release(); mp = null; } } catch (Exception ignored) {}
                active = false;
            }
        }, "music-watch").start();
    }

    /** 暂停。还在 prepare 中也算成功：置 paused 后 onPrepared 不会再自动 start。 */
    synchronized boolean pause() {
        if (!active || paused) return false;
        paused = true;
        try {
            if (mp != null && mp.isPlaying()) mp.pause();
        } catch (Exception ignored) {}
        return true;
    }

    /** 继续播放。prepare 还没完成时清掉 paused，等 onPrepared 自己 start。 */
    synchronized boolean resume() {
        if (!active || !paused) return false;
        paused = false;
        try {
            if (mp != null && !mp.isPlaying()) mp.start();
        } catch (Exception ignored) {}
        return true;
    }

    synchronized void stop() {
        seq++;
        active = false;
        paused = false;
        MediaPlayer p = mp;
        mp = null;
        if (p != null) {
            try { p.stop(); } catch (Exception ignored) {}
            try { p.release(); } catch (Exception ignored) {}
        }
    }

    void release() { stop(); }

    boolean isPlaying() {
        try {
            MediaPlayer p = mp;
            return active && !paused && p != null && p.isPlaying();
        } catch (Exception e) {
            return false;
        }
    }

    boolean isActive() { return active; }
    boolean isPaused() { return active && paused; }

    String currentTitle() { return active ? title : ""; }
    String currentArtist() { return active ? artist : ""; }

    /** 当前播放位置（秒），调试/续播用 */
    int positionSec() {
        try {
            MediaPlayer p = mp;
            return p == null ? 0 : p.getCurrentPosition() / 1000;
        } catch (Exception e) {
            return 0;
        }
    }

    /** 「歌手 - 歌名」；没在播返回空串 */
    String describe() {
        if (!active) return "";
        if (artist.length() > 0 && !artist.equals(title)) return artist + " - " + title;
        return title;
    }

    String stateText() {
        if (!active) return "idle";
        if (paused) return "paused";
        return "playing: " + describe();
    }

    private static String shortUrl(String u) {
        return u.length() > 100 ? u.substring(0, 100) + "…" : u;
    }

    private static String readAll(InputStream is) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) > 0) b.write(buf, 0, n);
        is.close();
        return new String(b.toByteArray(), StandardCharsets.UTF_8);
    }
}
