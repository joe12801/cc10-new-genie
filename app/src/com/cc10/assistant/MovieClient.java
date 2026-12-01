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
