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
 * 短剧客户端。
 *
 * 短剧跟电影不是一套东西：电影走采集站的 m3u8，一集一个地址；短剧（红果那类）
 * 是 App 接口 + 加密流，必须由 PC 上的服务解密后再中继出来。
 * 所以这里只跟 movie_service 的 /drama/* 打交道，不直接连源站。
 */
public class DramaClient {
    static final String TAG = "CC10Drama";

    /** 搜索结果里的一部剧（其实是某一季） */
    public static class Show {
        public String id = "";
        public String source = "";
        public String name = "";
        public String remarks = "";
        public String cover = "";
    }

    public static class Ep {
        public int index;
        public String name = "";
        public String url = "";
    }

    /** 某一季的详情 */
    public static class Detail {
        public String id = "";
        public String name = "";
        public int season;
        /** 本季放完接着播的下一季 id，空表示后面没有了 */
        public String nextId = "";
        public List<Ep> eps = new ArrayList<Ep>();
    }

    final String base;

    public DramaClient(String base) {
        this.base = (base == null ? "" : base).trim();
    }

    public List<Show> search(String wd) {
        List<Show> out = new ArrayList<Show>();
        if (base.length() == 0 || wd == null || wd.trim().length() == 0) return out;
        try {
            String body = httpGet(base + "/drama/search?wd=" + URLEncoder.encode(wd.trim(), "UTF-8"), 30000);
            JSONObject j = new JSONObject(body);
            JSONArray arr = j.optJSONArray("items");
            if (arr == null) return out;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                Show s = new Show();
                s.id = o.optString("id", "");
                s.source = o.optString("source", "");
                s.name = o.optString("name", "");
                s.remarks = o.optString("remarks", "");
                s.cover = o.optString("cover", "");
                if (s.id.length() > 0 && s.name.length() > 0) out.add(s);
            }
        } catch (Exception e) {
            Log.e(TAG, "search " + wd, e);
        }
        return out;
    }

    public Detail detail(String id, String source) {
        Detail d = new Detail();
        if (base.length() == 0 || id == null || id.length() == 0) return d;
        try {
            String url = base + "/drama/detail?id=" + URLEncoder.encode(id, "UTF-8")
                    + "&source=" + URLEncoder.encode(source == null ? "hongguo" : source, "UTF-8");
            String body = httpGet(url, 45000);
            JSONObject j = new JSONObject(body);
            d.id = id;
            d.name = j.optString("name", "");
            d.season = j.optInt("season", 0);
            d.nextId = j.optString("next", "");
            JSONArray eps = j.optJSONArray("episodes");
            if (eps != null) {
                for (int i = 0; i < eps.length(); i++) {
                    JSONObject o = eps.getJSONObject(i);
                    Ep e = new Ep();
                    e.index = o.optInt("index", i + 1);
                    e.name = o.optString("name", "第 " + (i + 1) + " 集");
                    e.url = o.optString("url", "");
                    if (e.url.length() > 0) d.eps.add(e);
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "detail " + id, e);
        }
        return d;
    }

    static String httpGet(String url, int readTimeout) throws Exception {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(readTimeout);
            c.setRequestProperty("User-Agent", "CC10/1.0");
            InputStream is = c.getInputStream();
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) b.write(buf, 0, n);
            is.close();
            return new String(b.toByteArray(), "UTF-8");
        } finally {
            if (c != null) try { c.disconnect(); } catch (Exception ignored) {}
        }
    }
}
