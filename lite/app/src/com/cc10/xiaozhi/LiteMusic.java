package com.cc10.xiaozhi;

import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * 精简版音乐播放器：对接本机自建 Meow Music（config: music_url，默认 http://192.168.2.221:2233）。
 *
 * 抄完整版（旧 CC10 AssistantService + MusicPlayer）的接法：
 *   单曲点歌   GET /stream_pcm?song=歌名&singer=歌手 → {title, artist, audio_url} → MediaPlayer
 *   歌单/收藏  GET /api/user/playlists（带 X-Device-Token: 音乐服务器设备 token）取「我喜欢」「周杰伦」等歌单
 *   最近播放   GET /api/history?limit=30 → recent[]
 *   队列播放   playQueue()：一首播完自动下一首，并提前把下一首地址预取好（prefetch）无缝切歌
 *   控制       pause / resume / stop / next / prev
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
    private final Handler main = new Handler(Looper.getMainLooper());
    /** 解析地址 / 预取下一首都走这一条后台线程，避免堵住唤醒、暂停 */
    private final ExecutorService netExec = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "music-net");
            t.setDaemon(true);
            return t;
        }
    });

    private MediaPlayer mp;
    /** true = 有曲目已起播/暂停中/正在解析（stop 或整队播完才清） */
    private volatile boolean active;
    private volatile boolean paused;
    private volatile int seq = 0;
    private volatile String title = "";
    private volatile String artist = "";
    private volatile String url = "";
    /** 播放队列（单曲点歌就是只有 1 首的队列） */
    private final List<Track> queue = new ArrayList<Track>();
    private volatile int index = -1;
    private volatile String queueName = "";
    /** 预取好的下一首地址：服务端解析一首歌要十几秒，提前拿好才能无缝切歌 */
    private volatile String nextUrl = null;
    private volatile int nextUrlIndex = -1;

    LiteMusic(AudioManager am, String base, String token) {
        this.am = am;
        this.base = base == null ? "" : base;
        this.token = token == null ? "" : token;
    }

    String tokenState() { return token.length() > 0 ? "on" : "off"; }

    // ------------------------------------------------------------ 服务器接口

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

    private String lookupUrl(String song, String singer) {
        Track t = lookup(song, singer);
        return t == null ? null : t.url;
    }

    private String httpGet(String path, int readTimeoutMs) throws Exception {
        if (base.length() == 0) return null;
        HttpURLConnection c = (HttpURLConnection) new URL(base + path).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(readTimeoutMs);
        if (token.length() > 0) c.setRequestProperty("X-Device-Token", token);
        int code = c.getResponseCode();
        if (code < 200 || code >= 300) {
            Log.w(TAG, "music http " + code + " " + path);
            return null;
        }
        return readAll(c.getInputStream());
    }

    /**
     * 从音乐服务器取歌单（完整版 loadFavorite 的升级）：
     *   「我喜欢 / 收藏」→ 名字含「喜欢/收藏」的歌单
     *   「最近播放 / 最近常听」→ /api/history 的 recent
     *   其它 → /api/user/playlists 里按歌单名/歌手名模糊匹配（周杰伦、王菲、张学友…）
     * 找不到返回 null。
     */
    List<Track> loadPlaylist(String query) {
        String q = query == null ? "" : query.trim();
        if (q.length() == 0) return null;
        if (q.contains("最近") || q.contains("历史") || q.contains("常听")) return loadHistory();
        try {
            String resp = httpGet("/api/user/playlists", 15000);
            if (resp == null) return null;
            JSONArray arr = parseArray(resp, "playlists");
            if (arr == null) return null;
            String want = normPlaylistName(q);
            JSONObject best = null;
            int bestScore = 0;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject pl = arr.optJSONObject(i);
                if (pl == null) continue;
                String name = pl.optString("name", "");
                int sc = playlistScore(want, name);
                if (sc > bestScore) { bestScore = sc; best = pl; }
            }
            if (best == null || bestScore <= 0) return null;
            JSONArray songs = best.optJSONArray("songs");
            if (songs == null) return null;
            List<Track> out = new ArrayList<Track>();
            for (int i = 0; i < songs.length(); i++) {
                JSONObject sg = songs.optJSONObject(i);
                if (sg == null) continue;
                Track t = new Track();
                t.title = sg.optString("title", sg.optString("name", ""));
                t.artist = sg.optString("artist", sg.optString("singer", ""));
                if (t.title.length() > 0) out.add(t);
            }
            if (out.isEmpty()) return null;
            Log.i(TAG, "music playlist: " + q + " -> " + best.optString("name", "") + " (" + out.size() + " songs)");
            return out;
        } catch (Exception e) {
            Log.w(TAG, "music playlist fail: " + e);
            return null;
        }
    }

    List<Track> loadHistory() {
        try {
            String resp = httpGet("/api/history?limit=30", 10000);
            if (resp == null) return null;
            JSONObject o = new JSONObject(resp);
            JSONArray arr = o.optJSONArray("recent");
            if (arr == null) arr = o.optJSONArray("top");
            if (arr == null) return null;
            List<Track> out = new ArrayList<Track>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject it = arr.optJSONObject(i);
                if (it == null) continue;
                Track t = new Track();
                t.title = it.optString("title", "");
                t.artist = it.optString("artist", "");
                if (t.title.length() > 0) out.add(t);
            }
            Log.i(TAG, "music history: " + out.size() + " songs");
            return out.isEmpty() ? null : out;
        } catch (Exception e) {
            Log.w(TAG, "music history fail: " + e);
            return null;
        }
    }

    /** 服务器上现有歌单名（报「没找到歌单」时念给用户听） */
    String playlistNamesText() {
        try {
            String resp = httpGet("/api/user/playlists", 8000);
            if (resp == null) return token.length() == 0 ? "（还没配置音乐 token）" : "";
            JSONArray arr = parseArray(resp, "playlists");
            if (arr == null) return "";
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject pl = arr.optJSONObject(i);
                if (pl == null) continue;
                String n = pl.optString("name", "");
                if (n.length() == 0) continue;
                if (sb.length() > 0) sb.append("、");
                sb.append(n);
            }
            if (sb.length() > 0) sb.append("、最近播放");
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static JSONArray parseArray(String resp, String key) throws Exception {
        String tr = resp == null ? "" : resp.trim();
        if (tr.startsWith("[")) return new JSONArray(tr);
        JSONObject o = new JSONObject(tr);
        JSONArray arr = o.optJSONArray(key);
        if (arr == null) arr = o.optJSONArray("data");
        return arr;
    }

    /** 「播放周杰伦的歌单」「我想听王菲的歌」→ 歌单名/歌手名 */
    private static String normPlaylistName(String q) {
        String s = q;
        s = s.replaceAll("^(?:请|帮我|麻烦)?(?:播放一下|播放|放一下|放|我想听|我要听|想听|给我放|听听|听)+", "");
        s = s.replaceAll("(?:的)?(?:歌单|歌曲列表|歌曲|音乐|列表|全部歌曲|全部|歌)+$", "");
        s = s.replaceAll("^(?:一下|所有|全部)", "");
        s = s.replaceAll("[，。！？?!,.\\s]", "");
        return s;
    }

    private static int playlistScore(String want, String name) {
        if (want.length() == 0 || name.length() == 0) return 0;
        boolean wantFav = want.contains("喜欢") || want.contains("收藏") || want.contains("最爱") || want.contains("红心");
        boolean nameFav = name.contains("喜欢") || name.contains("收藏") || name.contains("最爱");
        if (wantFav && nameFav) return 100;
        if (want.equals(name)) return 100;
        if (name.contains(want) || want.contains(name)) return 60 + Math.min(name.length(), want.length());
        return 0;
    }

    // ------------------------------------------------------------ 播放队列

    /** 先把当前曲目停掉，再起播一首（已解析好的 Track）。 */
    void play(Track t) {
        if (t == null) return;
        List<Track> one = new ArrayList<Track>();
        one.add(t);
        playQueue(one, 0, "");
    }

    /** 播放整个队列（歌单/我喜欢/最近播放），从 startIndex 开始；播完自动下一首。 */
    boolean playQueue(List<Track> list, int startIndex, String name) {
        if (list == null || list.isEmpty()) return false;
        synchronized (this) {
            releasePlayer();
            queue.clear();
            for (Track t : list) {
                if (t == null) continue;
                boolean hasUrl = t.url != null && t.url.length() > 0;
                if (t.title != null && t.title.length() > 0 || hasUrl) queue.add(t);
            }
            if (queue.isEmpty()) return false;
            index = Math.max(0, Math.min(startIndex, queue.size() - 1));
            queueName = name == null ? "" : name;
            active = true;
            paused = false;
            nextUrl = null;
            nextUrlIndex = -1;
            startCurrent();
            return true;
        }
    }

    /** 开始解析/起播 queue[index]（必须持有锁或在同步块里调）。 */
    private void startCurrent() {
        if (!active || index < 0 || index >= queue.size()) { active = false; return; }
        releasePlayer();   // seq++ 作废上一条的 onCompletion / 看门狗
        final int s = seq;
        final Track t = queue.get(index);
        final int pos = index + 1, total = queue.size();
        final String givenUrl = t.url == null ? "" : t.url;
        title = t.title == null ? "" : t.title;
        artist = t.artist == null ? "" : t.artist;
        url = givenUrl;
        Log.i(TAG, "music play [" + pos + "/" + total + "]: " + artist + " - " + title);
        netExec.execute(new Runnable() {
            @Override public void run() {
                String u = givenUrl;
                if (u.length() == 0) {
                    if (nextUrlIndex == index && nextUrl != null) {
                        u = nextUrl;
                        nextUrl = null;
                        nextUrlIndex = -1;
                        Log.i(TAG, "music url prefetched, instant start");
                    } else {
                        u = lookupUrl(t.title, t.artist);
                    }
                }
                if (s != seq || !active) return;
                if (u == null || u.length() == 0) {
                    Log.e(TAG, "music no url: " + t.title);
                    failSkip(s);
                    return;
                }
                url = u;
                startPlayer(s, u);
                if (givenUrl.length() == 0) prefetch(index + 1);
            }
        });
    }

    private void startPlayer(final int s, final String u) {
        main.post(new Runnable() {
            @Override public void run() {
                if (s != seq || !active) return;
                Log.i(TAG, "music stream: " + shortUrl(u));
                try {
                    releaseMp();
                    mp = new MediaPlayer();
                    mp.setAudioStreamType(AudioManager.STREAM_ALARM);
                    mp.setDataSource(u);
                    mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                        @Override public void onCompletion(MediaPlayer m) {
                            if (s != seq) return;
                            Log.i(TAG, "music track done: " + title);
                            advance();
                        }
                    });
                    mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                        @Override public boolean onError(MediaPlayer m, int what, int extra) {
                            Log.e(TAG, "music err " + what + "/" + extra);
                            if (s == seq) failSkip(s);
                            return true;
                        }
                    });
                    mp.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                        @Override public void onPrepared(MediaPlayer m) {
                            if (s != seq || !active) return;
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
                                failSkip(s);
                            }
                        }
                    });
                    mp.prepareAsync();
                } catch (Exception e) {
                    Log.e(TAG, "music play err: " + e);
                    failSkip(s);
                }
            }
        });
    }

    /** 起播后 6 秒还没出声（进度一直 0）→ 音源没缓存成功，跳过这首（整队只有一首就停）。 */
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
                failSkip(s);
            }
        }, "music-watch").start();
    }

    /** 后台预取第 i 首的播放地址，切歌时直接命中，避免十几秒空白。 */
    private void prefetch(final int i) {
        final Track nx;
        synchronized (this) {
            if (i < 0 || i >= queue.size()) return;
            if (nextUrlIndex == i && nextUrl != null) return;
            nx = queue.get(i);
        }
        if (nx.url != null && nx.url.length() > 0) return;
        netExec.execute(new Runnable() {
            @Override public void run() {
                String u = lookupUrl(nx.title, nx.artist);
                if (u != null && u.length() > 0 && active && (i == index + 1 || i == index)) {
                    nextUrl = u;
                    nextUrlIndex = i;
                    Log.i(TAG, "music prefetched [" + i + "]: " + nx.title);
                }
            }
        });
    }

    /** 一首播完自动切下一首；到队尾就停。 */
    private synchronized void advance() {
        if (!active) return;
        if (index + 1 < queue.size()) {
            index++;
            paused = false;
            startCurrent();
            return;
        }
        active = false;
        paused = false;
        seq++;
        queueName = "";
        Log.i(TAG, "music queue end");
        main.post(new Runnable() { @Override public void run() { releaseMp(); } });
    }

    /** 解析失败/没声音：队列里还有就跳下一首，没有就停。 */
    private synchronized void failSkip(int s) {
        if (s != seq || !active) return;
        if (index + 1 < queue.size()) {
            index++;
            paused = false;
            Log.i(TAG, "music skip to next after fail");
            startCurrent();
            return;
        }
        active = false;
        paused = false;
        seq++;
        queueName = "";
        Log.i(TAG, "music queue end (fail)");
        main.post(new Runnable() { @Override public void run() { releaseMp(); } });
    }

    /** 用户说「下一首」：最后一首返回 false（不打断当前这首）。 */
    synchronized boolean next() {
        if (!active || index + 1 >= queue.size()) return false;
        index++;
        paused = false;
        startCurrent();
        return true;
    }

    /** 用户说「上一首」：已经是第一首就重播当前这首。 */
    synchronized boolean prev() {
        if (!active) return false;
        if (index > 0) index--;
        paused = false;
        startCurrent();
        return true;
    }

    // ------------------------------------------------------------ 播放控制

    /** 暂停。还在 prepare 中也算成功：置 paused 后 onPrepared 不会再自动 start。 */
    synchronized boolean pause() {
        if (!active || paused) return false;
        paused = true;
        try {
            MediaPlayer p = mp;
            if (p != null && p.isPlaying()) p.pause();
        } catch (Exception ignored) {}
        return true;
    }

    /** 继续播放。prepare 还没完成时清掉 paused，等 onPrepared 自己 start。 */
    synchronized boolean resume() {
        if (!active || !paused) return false;
        paused = false;
        try {
            MediaPlayer p = mp;
            if (p != null && !p.isPlaying()) p.start();
        } catch (Exception ignored) {}
        return true;
    }

    synchronized void stop() {
        seq++;
        active = false;
        paused = false;
        queue.clear();
        index = -1;
        queueName = "";
        nextUrl = null;
        nextUrlIndex = -1;
        releaseMp();
    }

    void release() { stop(); }

    /** 作废当前这一首（seq++），释放 MediaPlayer。 */
    private void releasePlayer() {
        seq++;
        releaseMp();
    }

    private void releaseMp() {
        MediaPlayer p = mp;
        mp = null;
        if (p != null) {
            try { p.stop(); } catch (Exception ignored) {}
            try { p.release(); } catch (Exception ignored) {}
        }
    }

    // ------------------------------------------------------------ 状态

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

    int queueIndex() { return index; }
    int queueSize() { return queue.size(); }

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
        String q = "";
        int n = queue.size();
        if (n > 1) {
            q = " [" + (index + 1) + "/" + n + (queueName.length() > 0 ? " " + queueName : "") + "]";
        }
        if (paused) return "paused" + q;
        return "playing: " + describe() + q;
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
