package com.cc10.assistant;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;

/**
 * 影视搜索客户端。
 *
 * 音乐有 MeowMusicServer 负责「歌名 -> 可播地址」，电影没有对应服务，
 * 所以 PC 上跑 movie_service.py 聚合影视采集接口，这里只负责查词和取直链。
 */
public class MovieClient {
    static final String TAG = "CC10Movie";

    public static class Item {
        public String name = "";
        public String year = "";
        public String source = "";
        public String epName = "";
        public String url = "";
        public int epCount = 0;
        /** 服务端实测的下载速度（MB/s），只有百度源会填：非会员限速多少得让用户先知道 */
        public double mbps = 0;

        public String label() {
            if (year != null && year.length() > 0) return name + "（" + year + "）";
            return name;
        }
    }

    final String base;

    public MovieClient(String base) {
        this.base = (base == null ? "" : base).trim();
    }

    public List<Item> search(String wd) {
        return query("/search?wd=", wd, 30000);
    }

    /**
     * 采集站没有的片，最后走夸克。
     *
     * 服务端要搜分享、转存到自己网盘、再取转码流，慢（实测 3~15 秒），
     * 而且非会员只有 480p —— 所以只在采集站确实搜不到时才调。
     */
    public List<Item> searchQuark(String wd) {
        return query("/quark/search?wd=", wd, 60000);
    }

    /**
     * 百度网盘：用户点名「百度网盘」时才走。
     *
     * 服务端要转存分享、递归找片、取 dlink，还要实测一次速度（非会员被限到
     * 0.17MB/s，得先说一声），所以给足 180 秒。
     */
    public List<Item> searchBaidu(String wd) {
        return searchBaidu(wd, 0);
    }

    /**
     * ep：剧集要第几集。0 交给服务端「从第 1 集开始」——
     * 「百度网盘的三国演义」不指定集数时会随机落到中间某一集（实测 E20）。
     */
    public List<Item> searchBaidu(String wd, int ep) {
        if (ep <= 0) return query("/bd/search?wd=", wd, 180000);
        return query("/bd/search?ep=" + ep + "&wd=", wd, 180000);
    }

    /** YouTube 片源的一条结果 */
    public static class YtItem {
        public String id = "";
        public String title = "";
        public int dur = 0;
    }

    /** 缓存准备结果 */
    public static class YtPrep {
        public boolean ok = false;
        public boolean ready = false;
        public String id = "";
        public String title = "";
        public String url = "";
        public String msg = "";
        public double pct = 0;
    }

    /**
     * 在 YouTube 上搜一条。
     *
     * 电视上不用知道 mp3.994938.xyz 和它的 key —— 服务端 /yt/search 代查，
     * 返回的播放地址也是本机代理（/yt.mp4），nPlayer 直接播就行。
     */
    public YtItem searchYoutube(String wd) {
        if (base.length() == 0 || wd == null || wd.trim().length() == 0) return null;
        HttpURLConnection c = null;
        try {
            URL u = new URL(base + "/yt/search?wd=" + URLEncoder.encode(wd.trim(), "UTF-8"));
            c = (HttpURLConnection) u.openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(30000);
            c.setRequestProperty("User-Agent", "CC10/1.0");
            InputStream is = c.getInputStream();
            JSONObject j = new JSONObject(readAll(is));
            is.close();
            JSONArray arr = j.optJSONArray("items");
            if (arr == null || arr.length() == 0) return null;
            JSONObject o = arr.getJSONObject(0);
            YtItem it = new YtItem();
            it.id = o.optString("id", "");
            it.title = o.optString("title", "");
            it.dur = o.optInt("dur", 0);
            return it.id.length() == 0 ? null : it;
        } catch (Exception e) {
            Log.e(TAG, "searchYoutube " + wd, e);
            return null;
        } finally {
            if (c != null) try { c.disconnect(); } catch (Exception ignored) {}
        }
    }

    /**
     * 让服务端把这条片缓存好。
     *
     * YouTube 那条接口的前台 /api/video 会被判「不是人」而 502，只有后台任务能下，
     * 所以点播必须分两步：先 prepare（可能等 20 秒），ready=true 再播。
     */
    public YtPrep ytPrepare(String id, int h) {
        YtPrep p = new YtPrep();
        if (base.length() == 0 || id == null || id.length() == 0) return p;
        HttpURLConnection c = null;
        try {
            URL u = new URL(base + "/yt/prepare?id=" + URLEncoder.encode(id, "UTF-8") + "&h=" + h);
            c = (HttpURLConnection) u.openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(90000);
            c.setRequestProperty("User-Agent", "CC10/1.0");
            InputStream is = c.getInputStream();
            JSONObject j = new JSONObject(readAll(is));
            is.close();
            p.ok = j.optBoolean("ok", false);
            p.ready = j.optBoolean("ready", false);
            p.id = j.optString("id", id);
            p.title = j.optString("title", "");
            p.url = j.optString("url", "");
            p.msg = j.optString("msg", "");
            p.pct = j.optDouble("pct", 0);
            return p;
        } catch (Exception e) {
            Log.e(TAG, "ytPrepare " + id, e);
            p.msg = "连不上片源服务";
            return p;
        } finally {
            if (c != null) try { c.disconnect(); } catch (Exception ignored) {}
        }
    }

    List<Item> query(String path, String wd, int readTimeoutMs) {
        List<Item> out = new ArrayList<Item>();
        if (base.length() == 0 || wd == null || wd.trim().length() == 0) return out;
        HttpURLConnection c = null;
        try {
            String q = URLEncoder.encode(wd.trim(), "UTF-8");
            URL u = new URL(base + path + q);
            c = (HttpURLConnection) u.openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(readTimeoutMs);
            c.setRequestProperty("User-Agent", "CC10/1.0");
            InputStream is = c.getInputStream();
            String body = readAll(is);
            is.close();

            JSONObject j = new JSONObject(body);
            JSONArray arr = j.optJSONArray("items");
            if (arr == null) return out;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                JSONArray eps = o.optJSONArray("episodes");
                if (eps == null || eps.length() == 0) continue;
                JSONObject e0 = eps.getJSONObject(0);
                String url = e0.optString("url", "");
                if (url.length() == 0) continue;
                Item it = new Item();
                it.name = o.optString("name", "");
                it.year = o.optString("year", "");
                it.source = o.optString("source", "");
                it.epName = e0.optString("name", "正片");
                it.url = url;
                it.epCount = eps.length();
                it.mbps = o.optDouble("mbps", 0);
                out.add(it);
            }
        } catch (Exception e) {
            Log.e(TAG, "query " + path + wd, e);
        } finally {
            if (c != null) try { c.disconnect(); } catch (Exception ignored) {}
        }
        return out;
    }

    /** 直链是否像剧集（多集且分集名带「第N集」），用于决定提示语 */
    public static boolean looksLikeSeries(Item it) {
        if (it == null || it.epCount <= 1) return false;
        return it.epName != null && it.epName.contains("第");
    }

    static String readAll(InputStream is) throws Exception {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) > 0) b.write(buf, 0, n);
        return new String(b.toByteArray(), "UTF-8");
    }
}
