package com.cc10.assistant;

import android.content.Context;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.util.Log;
import org.json.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * 电视直播播放器。
 *
 * 播放列表由局域网 iptv-api（Guovin/iptv-api）生成，格式为 m3u（含 group-title 分组）。
 * 兼容 m3u / m3u8 / txt(#genre# 分组) 三种常见格式。
 *
 * 音频走 STREAM_ALARM，避免被精灵静音策略压掉（与 MusicPlayer 一致）。
 */
public class LiveTv {
    static final String TAG = "CC10Live";

    String playlistUrl;
    AudioManager am;
    Context ctx;
    MediaPlayer mp;

    /** 频道名 -> 该频道所有可用地址（按优先级排列） */
    final LinkedHashMap<String, List<String>> channels = new LinkedHashMap<String, List<String>>();
    /** 频道名 -> 分组名 */
    final LinkedHashMap<String, String> groups = new LinkedHashMap<String, String>();

    String currentName = "";
    String currentUrl = "";
    volatile boolean active = false;
    volatile long lastRefresh = 0;
    /** 列表刷新间隔。官方源 token 只有约 2 分钟寿命，必须频繁重拉 */
    static final long REFRESH_MS = 90 * 1000L;

    /** 起播后 5 秒内没有声音（进度为 0）就判定音源没缓存成功，直接停掉换下一个 */
    static final long SOUND_TIMEOUT_MS = 5000;

    public LiveTv(AudioManager am, String playlistUrl) {
        this.am = am;
        this.playlistUrl = playlistUrl;
    }

    public void setContext(Context c) { this.ctx = c; }

    /** 主列表（PC 上的官方源服务）拿不到时的兜底列表（NAS 上的公开源） */
    String fallbackUrl;
    public void setFallback(String u) { this.fallbackUrl = u; }

    public void setPlaylistUrl(String u) { this.playlistUrl = u; }

    public boolean isActive() { return active; }
    public boolean isPlaying() {
        try { return mp != null && mp.isPlaying(); } catch (Exception e) { return false; }
    }
    public String current() { return currentName; }

    /** 拉取并解析播放列表；失败返回 false 保留旧列表 */
    public synchronized boolean load() {
        if (loadFrom(playlistUrl)) return true;
        if (fallbackUrl != null && fallbackUrl.length() > 0 && !fallbackUrl.equals(playlistUrl)) {
            Log.w(TAG, "primary playlist failed, try fallback " + fallbackUrl);
            if (loadFrom(fallbackUrl)) return true;
        }
        return false;
    }

    synchronized boolean loadFrom(String url) {
        if (url == null || url.length() == 0) return false;
        try {
            String body = httpGet(url);
            if (body == null || body.length() < 20) return false;
            LinkedHashMap<String, List<String>> ch = new LinkedHashMap<String, List<String>>();
            LinkedHashMap<String, String> gp = new LinkedHashMap<String, String>();
            if (body.contains("#EXTINF")) {
                parseM3u(body, ch, gp);
            } else {
                parseTxt(body, ch, gp);
            }
            if (ch.isEmpty()) return false;
            channels.clear(); channels.putAll(ch);
            groups.clear(); groups.putAll(gp);
            lastRefresh = System.currentTimeMillis();
            Log.i(TAG, "playlist loaded: " + channels.size() + " channels from " + url);
            return true;
        } catch (Exception e) {
            Log.e(TAG, "load playlist " + url, e);
            return false;
        }
    }

    /** 解析 m3u：#EXTINF 行携带 tvg-name / group-title，下一非注释行为地址 */
    void parseM3u(String body, Map<String, List<String>> ch, Map<String, String> gp) {
        String[] lines = body.split("\\r?\\n");
        String pendingName = null, pendingGroup = "";
        for (String raw : lines) {
            String line = raw.trim();
            if (line.length() == 0) continue;
            if (line.startsWith("#EXTINF")) {
                pendingName = attr(line, "tvg-name");
                if (pendingName == null || pendingName.length() == 0) {
                    int c = line.lastIndexOf(',');
                    if (c >= 0) pendingName = line.substring(c + 1).trim();
                }
                String g = attr(line, "group-title");
                pendingGroup = g == null ? "" : g.replaceAll("[^\\u4e00-\\u9fa5A-Za-z0-9]", "");
            } else if (line.startsWith("#")) {
                continue;
            } else if (pendingName != null && pendingName.length() > 0) {
                addChannel(ch, gp, pendingName, pendingGroup, line);
                pendingName = null;
            }
        }
    }

    /** 解析 txt：形如「频道名,url」或「频道名,#genre#」分组行 */
    void parseTxt(String body, Map<String, List<String>> ch, Map<String, String> gp) {
        String group = "";
        for (String raw : body.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.length() == 0 || line.startsWith("#")) continue;
            int c = line.indexOf(',');
            if (c <= 0) continue;
            String name = line.substring(0, c).trim();
            String rest = line.substring(c + 1).trim();
            if (rest.startsWith("#genre#")) { group = name.replaceAll("[^\\u4e00-\\u9fa5A-Za-z0-9]", ""); continue; }
            if (rest.startsWith("http")) addChannel(ch, gp, name, group, rest);
        }
    }

    void addChannel(Map<String, List<String>> ch, Map<String, String> gp, String name, String group, String url) {
        name = name.trim();
        if (name.length() == 0 || url == null || !url.startsWith("http")) return;
        List<String> l = ch.get(name);
        if (l == null) { l = new ArrayList<String>(); ch.put(name, l); }
        if (l.size() < 5 && !l.contains(url)) l.add(url);
        if (!gp.containsKey(name)) gp.put(name, group);
    }

    String attr(String line, String key) {
        String k = key + "=\"";
        int i = line.indexOf(k);
        if (i < 0) return null;
        i += k.length();
        int e = line.indexOf('"', i);
        return e > i ? line.substring(i, e) : null;
    }

    /** 频道名模糊匹配：支持「广东卫视」「我想看广东卫视」「换到珠江台」 */
    public String matchChannel(String query) {
        if (query == null) return null;
        String q = query.replaceAll("[\\s，。？！,.?!]", "");
        for (String alias : new String[]{"我想看", "我要看", "看一下", "看看", "打开", "播放", "切换到", "换到", "调到", "电视台", "频道", "直播"}) {
            q = q.replace(alias, "");
        }
        if (q.length() == 0) return null;
        // 1) 完全相等
        for (String name : channels.keySet()) if (name.equals(q)) return name;
        // 2) 双向包含
        for (String name : channels.keySet()) {
            if (name.contains(q) || q.contains(name)) return name;
        }
        // 3) 去掉「台/卫视/频道」后缀再比
        String q2 = q.replace("台", "").replace("卫视", "").replace("频道", "");
        if (q2.length() > 0) {
            for (String name : channels.keySet()) {
                String n2 = name.replace("台", "").replace("卫视", "").replace("频道", "");
                if (n2.contains(q2) || q2.contains(n2)) return name;
            }
        }
        return null;
    }

    /** 荔枝台（tcdn.itouchtv.cn）做了防盗链，必须带 Referer 才不返回 403 */
    static boolean needReferer(String url) {
        if (url == null) return false;
        String u = url.toLowerCase();
        return u.contains("itouchtv") || u.contains("gdtv.cn") || u.contains("gdtv.com");
    }

    /** 解析真实播放地址：跟随 301/302 跳转（很多 IPTV 源用反盗链跳转，MediaPlayer 不跟） */
    public String resolveUrl(String url) {
        String cur = url;
        for (int i = 0; i < 4; i++) {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(cur).openConnection();
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(5000);
                c.setReadTimeout(5000);
                c.setRequestProperty("User-Agent", "okhttp/3.12.0");
                c.setRequestProperty("Accept", "*/*");
                if (needReferer(cur)) c.setRequestProperty("Referer", "https://www.gdtv.cn/");
                int code = c.getResponseCode();
                String loc = c.getHeaderField("Location");
                c.disconnect();
                if ((code == 301 || code == 302 || code == 303 || code == 307 || code == 308)
                        && loc != null && loc.length() > 0) {
                    if (loc.startsWith("/")) {
                        URL u = new URL(cur);
                        loc = u.getProtocol() + "://" + u.getHost() + (u.getPort() > 0 ? ":" + u.getPort() : "") + loc;
                    }
                    Log.i(TAG, "redirect " + code + " -> " + loc);
                    cur = loc;
                    continue;
                }
                return cur;
            } catch (Exception e) {
                Log.w(TAG, "resolve fail, keep: " + cur);
                return cur;
            }
        }
        return cur;
    }

    /** 播放指定频道，返回是否成功 */
    public synchronized boolean play(String name) {
        // 列表里的官方地址会很快过期，起播前先确认列表还新鲜
        if (System.currentTimeMillis() - lastRefresh > REFRESH_MS) load();
        List<String> urls = channels.get(name);
        if (urls == null || urls.isEmpty()) return false;
        stop();
        currentName = name;
        active = true;
        // 逐个地址尝试，直到成功
        for (int i = 0; i < urls.size(); i++) {
            String u = urls.get(i);
            if (tryPlay(u)) {
                currentUrl = u;
                Log.i(TAG, "playing " + name + " via #" + i);
                return true;
            }
        }
        Log.e(TAG, "all urls failed for " + name);
        active = false;
        return false;
    }

    boolean tryPlay(final String url) {
        MediaPlayer p = null;
        try {
            if (mp != null) { try { mp.release(); } catch (Exception ignored) {} mp = null; }
            p = new MediaPlayer();
            mp = p;
            p.setAudioStreamType(AudioManager.STREAM_ALARM);
            final String real = resolveUrl(url);
            if (needReferer(real) && ctx != null) {
                Map<String, String> h = new HashMap<String, String>();
                h.put("Referer", "https://www.gdtv.cn/");
                h.put("User-Agent", "Mozilla/5.0 (Linux; Android 8.1)");
                p.setDataSource(ctx, Uri.parse(real), h);
            } else {
                p.setDataSource(real);
            }
            final boolean[] ok = new boolean[]{false};
            final Object lock = new Object();
            p.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                public void onPrepared(MediaPlayer m) {
                    synchronized (lock) { ok[0] = true; lock.notifyAll(); }
                    try { m.start(); } catch (Exception e) { Log.e(TAG, "start", e); }
                }
            });
            p.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                public boolean onError(MediaPlayer m, int w, int e) {
                    Log.e(TAG, "mp error " + w + "/" + e + " " + url);
                    synchronized (lock) { ok[0] = false; lock.notifyAll(); }
                    return true;
                }
            });
            p.prepareAsync();
            synchronized (lock) {
                try { lock.wait(8000); } catch (InterruptedException ignored) {}
            }
            if (!ok[0]) { try { p.release(); } catch (Exception ignored) {} if (mp == p) mp = null; return false; }
            // 看门狗：5 秒内进度还是 0，说明音源没缓存成功（空流 / 403 / 死链），立刻停掉换下一个
            if (!awaitSound(p, SOUND_TIMEOUT_MS)) {
                Log.e(TAG, "no sound in " + SOUND_TIMEOUT_MS + "ms, stop: " + url);
                try { p.stop(); } catch (Exception ignored) {}
                try { p.release(); } catch (Exception ignored) {}
                if (mp == p) mp = null;
                return false;
            }
            return true;
        } catch (Exception e) {
            Log.e(TAG, "tryPlay", e);
            if (p != null) { try { p.release(); } catch (Exception ignored) {} if (mp == p) mp = null; }
            return false;
        }
    }

    /** 轮询播放进度，判断是否真的出声了 */
    static boolean awaitSound(MediaPlayer p, long ms) {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            try {
                if (p.getCurrentPosition() > 0) return true;
            } catch (Exception e) {
                return false;
            }
            try { Thread.sleep(250); } catch (InterruptedException e) { return false; }
        }
        return false;
    }

    /** 换台：+1 或 -1 */
    public synchronized String switchChannel(int delta) {
        List<String> names = new ArrayList<String>(channels.keySet());
        if (names.isEmpty()) return null;
        int idx = names.indexOf(currentName);
        if (idx < 0) idx = 0;
        int n = ((idx + delta) % names.size() + names.size()) % names.size();
        String target = names.get(n);
        if (play(target)) return target;
        return null;
    }

    /** 下一个同名分组内的频道（如都在「卫视频道」） */
    public synchronized String switchInSameGroup(int delta) {
        String g = groups.get(currentName);
        if (g == null) return switchChannel(delta);
        List<String> names = new ArrayList<String>();
        for (Map.Entry<String, String> e : groups.entrySet()) if (g.equals(e.getValue())) names.add(e.getKey());
        if (names.size() < 2) return switchChannel(delta);
        int idx = names.indexOf(currentName);
        if (idx < 0) idx = 0;
        int n = ((idx + delta) % names.size() + names.size()) % names.size();
        String target = names.get(n);
        if (play(target)) return target;
        return null;
    }

    public synchronized void pause() { if (mp != null) { try { if (mp.isPlaying()) mp.pause(); } catch (Exception ignored) {} } }
    public synchronized void resume() { if (mp != null) { try { mp.start(); } catch (Exception ignored) {} } }

    public synchronized void stop() {
        active = false;
        currentName = "";
        currentUrl = "";
        if (mp != null) {
            try { mp.stop(); } catch (Exception ignored) {}
            try { mp.release(); } catch (Exception ignored) {}
            mp = null;
        }
    }

    public void release() { stop(); }

    String httpGet(String u) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
        c.setConnectTimeout(6000);
        c.setReadTimeout(12000);
        c.setRequestProperty("User-Agent", "CC10Assistant/1.0");
        InputStream is = c.getInputStream();
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[8192]; int n;
        while ((n = is.read(buf)) > 0) b.write(buf, 0, n);
        is.close();
        String s = new String(b.toByteArray(), StandardCharsets.UTF_8);
        if (s.startsWith("\uFEFF")) s = s.substring(1);
        return s;
    }
}