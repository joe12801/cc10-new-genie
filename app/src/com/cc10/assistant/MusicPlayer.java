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
    /** 预取好的下一首地址：服务端解析一首歌要十几秒，提前拿好才能无缝切歌 */
    volatile String nextUrl = null;
    volatile int nextUrlIndex = -1;
    /**
     * true = 队列里的第二列已经是播放地址（有声书：服务端直接给 /bd.mp4 代理），
     * 不再走 /stream_pcm 解析。false = 点歌，第二列是歌手名。
     */
    volatile boolean direct = false;
    /** 起播后跳到这个位置（续听用，毫秒） */
    volatile int startOffset = 0;

    public MusicPlayer(AudioManager am, String base, String token) {
        this.am = am; this.base = base; this.token = token;
    }

    public synchronized void playSongs(List<String[]> songs) {
        stop();
        direct = false;
        queue = songs;
        index = -1;
        nextUrl = null;
        nextUrlIndex = -1;
        startOffset = 0;
        active = true;
        next();
    }

    /**
     * 直接播一组地址（有声书）。items 每项是 {标题, 完整 URL}；
     * startIndex 从 0 开始，startPosMs 是这一集已经听了多久（续听）。
     */
    public synchronized void playUrls(List<String[]> items, int startIndex, int startPosMs) {
        stop();
        direct = true;
        queue = items;
        index = Math.max(0, startIndex) - 1;
        nextUrl = null;
        nextUrlIndex = -1;
        startOffset = Math.max(0, startPosMs);
        active = true;
        next();
    }

    /** 当前在放的这一集的标题（写进度用） */
    public String currentName() {
        try {
            return index >= 0 && index < queue.size() ? queue.get(index)[0] : "";
        } catch (Exception e) {
            return "";
        }
    }

    /** 当前播放位置（毫秒），没在放就是 0 */
    public int position() {
        try {
            MediaPlayer p = mp;
            return p == null ? 0 : p.getCurrentPosition();
        } catch (Exception e) {
            return 0;
        }
    }

    public synchronized void seekBy(int ms) {
        try {
            MediaPlayer p = mp;
            if (p == null) return;
            int to = p.getCurrentPosition() + ms;
            p.seekTo(Math.max(0, to));
        } catch (Exception ignored) {}
    }

    /** 后台预取指定序号歌曲的播放地址，切歌时直接命中，避免十几秒空白 */
    void prefetch(final int i) {
        if (i < 0 || i >= queue.size()) return;
        final String[] nx = queue.get(i);
        new Thread(new Runnable() { public void run() {
            String u = fetchAudioUrl(nx[0], nx[1]);
            if (u != null && u.length() > 0 && active) {
                nextUrl = u;
                nextUrlIndex = i;
                Log.i(TAG, "prefetched [" + i + "] " + nx[0]);
            }
        }}, "music-prefetch").start();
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
        String url;
        if (direct) {
            url = s.length > 1 ? s[1] : "";
        } else if (nextUrlIndex == index && nextUrl != null) {
            url = nextUrl; nextUrl = null; nextUrlIndex = -1;
            Log.i(TAG, "url prefetched, instant start");
        } else {
            url = fetchAudioUrl(s[0], s[1]);
        }
        if (url == null || url.length() == 0) { Log.e(TAG, "no url, skip"); next(); return; }
        final int seq = ++playSeq;
        final int seekTo = startOffset;
        startOffset = 0;
        if (!direct) prefetch(index + 1);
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
                public void onPrepared(MediaPlayer m) {
                    // 续听：prepare 完成才能 seek（在 setDataSource 之后调是无效的）
                    if (seekTo > 0) { try { m.seekTo(seekTo); } catch (Exception ignored) {} }
                    m.start(); watchSound(seq); watchProgress(seq);
                }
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

    /**
     * 进度看门狗：/stream_live 是实时转发流，没有 Content-Length，duration 恒为 0。
     * MediaPlayer 播到流末尾时不一定回调 onCompletion（服务端不主动断流时尤其如此），
     * 表现为「播完第一首就卡住，队列不再往下走」。
     * 这里每秒看一次进度：位置连续 3 秒不动且已不在播放态，就认为本首结束，手动切下一首。
     */
    void watchProgress(final int seq) {
        new Thread(new Runnable() { public void run() {
            int lastPos = -1, stillCount = 0;
            while (seq == playSeq && active) {
                try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
                if (seq != playSeq || !active) return;
                MediaPlayer p = mp;
                if (p == null) return;
                int pos; boolean playing;
                try { pos = p.getCurrentPosition(); playing = p.isPlaying(); }
                catch (Exception e) { return; }
                if (pos > 0 && pos == lastPos && !playing) {
                    if (++stillCount >= 3) {
                        Log.i(TAG, "track ended at " + pos + "ms, next");
                        next();
                        return;
                    }
                } else stillCount = 0;
                lastPos = pos;
            }
        }}, "music-progress").start();
    }

    String fetchAudioUrl(String song, String singer) {        try {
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