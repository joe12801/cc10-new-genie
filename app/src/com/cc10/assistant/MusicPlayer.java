package com.cc10.assistant;

import android.media.AudioManager;
import android.media.MediaPlayer;
import android.util.Log;
import org.json.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

public class MusicPlayer {
    static final String TAG = "CC10Music";
    String base;
    String token;
    AudioManager am;
    MediaPlayer mp;
    List<String[]> queue = new ArrayList<String[]>();
    int index = -1;
    volatile boolean active = false;
    /** 每次起播自增，用于让上一条看门狗线程失效 */
    volatile int playSeq = 0;
    /** 起播后 5 秒还没声音就判定失败 */
    static final long SOUND_TIMEOUT_MS = 5000;

    public MusicPlayer(AudioManager am, String base, String token) {
        this.am = am; this.base = base; this.token = token;
    }

    public synchronized void playSongs(List<String[]> songs) {
        stop();
        queue = songs;
        index = -1;
        active = true;
        next();
    }

    public synchronized void next() {
        if (!active) return;
        index++;
        if (index >= queue.size()) { active = false; Log.i(TAG, "queue end"); return; }
        playCurrent();
    }

    public synchronized void prev() {
        if (!active) return;
        if (index > 0) index--;
        playCurrent();
    }

    void playCurrent() {
        String[] s = queue.get(index);
        Log.i(TAG, "play [" + index + "] " + s[1] + " - " + s[0]);
        String url = fetchAudioUrl(s[0], s[1]);
        if (url == null || url.length() == 0) { Log.e(TAG, "no url, skip"); next(); return; }
        final int seq = ++playSeq;
        try {
            if (mp != null) { try { mp.release(); } catch (Exception ignored) {} mp = null; }
            mp = new MediaPlayer();
            mp.setAudioStreamType(AudioManager.STREAM_ALARM);
            mp.setDataSource(url);
            mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                public void onCompletion(MediaPlayer m) { next(); }
            });
            mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                public boolean onError(MediaPlayer m, int w, int e) { Log.e(TAG, "mp error " + w + "/" + e); next(); return true; }
            });
            mp.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                public void onPrepared(MediaPlayer m) { m.start(); watchSound(seq); }
            });
            mp.prepareAsync();
        } catch (Exception e) { Log.e(TAG, "play", e); next(); }
    }

    /** 起播后 5 秒没有声音（进度一直为 0）→ 音源没缓存成功，停掉换下一首 */
    void watchSound(final int seq) {
        new Thread(new Runnable() {
            public void run() {
                long end = System.currentTimeMillis() + SOUND_TIMEOUT_MS;
                while (System.currentTimeMillis() < end) {
                    if (seq != playSeq || !active) return;
                    try {
                        MediaPlayer p = mp;
                        if (p != null && p.getCurrentPosition() > 0) return; // 已出声
                    } catch (Exception e) { return; }
                    try { Thread.sleep(250); } catch (InterruptedException e) { return; }
                }
                if (seq != playSeq || !active) return;
                Log.e(TAG, "no sound in " + SOUND_TIMEOUT_MS + "ms, stop and skip");
                try { if (mp != null) { mp.stop(); mp.release(); mp = null; } } catch (Exception ignored) {}
                next();
            }
        }, "music-watch").start();
    }

    String fetchAudioUrl(String song, String singer) {
        try {
            String u = base + "/stream_pcm?song=" + URLEncoder.encode(song, "UTF-8")
                    + "&singer=" + URLEncoder.encode(singer == null ? "" : singer, "UTF-8");
            HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
            c.setConnectTimeout(10000); c.setReadTimeout(40000);
            InputStream is = c.getInputStream();
            String resp = readAll(is); is.close();
            JSONObject j = new JSONObject(resp);
            String url = j.optString("audio_url", "");
            if (url.length() == 0) url = j.optString("audio_full_url", "");
            return url;
        } catch (Exception e) { Log.e(TAG, "fetch", e); return null; }
    }

    public List<String[]> loadFavorite() {
        List<String[]> out = new ArrayList<String[]>();
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(base + "/api/user/playlists").openConnection();
            c.setConnectTimeout(10000); c.setReadTimeout(20000);
            if (token != null && token.length() > 0) c.setRequestProperty("X-Device-Token", token);
            InputStream is = c.getInputStream();
            String resp = readAll(is); is.close();
            JSONArray arr = new JSONArray(resp);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject pl = arr.getJSONObject(i);
                if (pl.optString("name", "").contains("喜欢")) {
                    JSONArray songs = pl.optJSONArray("songs");
                    if (songs != null) for (int k = 0; k < songs.length(); k++) {
                        JSONObject sg = songs.getJSONObject(k);
                        out.add(new String[]{sg.optString("title", ""), sg.optString("artist", "")});
                    }
                    break;
                }
            }
        } catch (Exception e) { Log.e(TAG, "favorite", e); }
        return out;
    }

    public synchronized void stop() {
        active = false;
        if (mp != null) { try { mp.stop(); } catch (Exception ignored) {} try { mp.release(); } catch (Exception ignored) {} mp = null; }
    }

    public synchronized void pause() { if (mp != null) { try { if (mp.isPlaying()) mp.pause(); } catch (Exception ignored) {} } }
    public synchronized void resume() { if (mp != null) { try { mp.start(); } catch (Exception ignored) {} } }
    public boolean isPlaying() { try { return mp != null && mp.isPlaying(); } catch (Exception e) { return false; } }
    public boolean isActive() { return active; }

    String readAll(InputStream is) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[8192]; int n;
        while ((n = is.read(buf)) > 0) b.write(buf, 0, n);
        return new String(b.toByteArray(), StandardCharsets.UTF_8);
    }

    public void release() { stop(); }
}