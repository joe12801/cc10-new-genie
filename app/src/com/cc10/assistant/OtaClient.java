package com.cc10.assistant;

import android.content.Context;
import android.content.SharedPreferences;
import android.provider.Settings;
import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.UUID;

/**
 * 小智 OTA（「报到」接口，移植自 phone-ai-assistant/OtaClient.kt，改用 HttpURLConnection）。
 *
 * 回包两种形态：
 *  - 带 activation.code：设备还没绑定，要去 xiaozhi.me 输入 6 位数字；
 *  - 不带：已授权，直接给 websocket 地址和 token。
 */
final class OtaClient {

    static final String TAG = "CC10Assistant";
    static final String OTA_URL = "https://api.tenclass.net/xiaozhi/ota/";

    static final class Result {
        String code = "";
        String url = "";
        String token = "";
        String error = "";

        boolean ready() { return url.length() > 0 && token.length() > 0; }
        boolean needActivation() { return code.length() > 0; }
    }

    private OtaClient() {}

    /** 设备身份：优先复用 SharedPreferences 里存过的，否则从 ANDROID_ID 派生（重装也稳定）。 */
    static String[] identity(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences("xz", Context.MODE_PRIVATE);
        String dev = sp.getString("device_id", "");
        String cli = sp.getString("client_id", "");
        if (dev.length() == 0) {
            dev = macFromAndroidId(ctx);
            sp.edit().putString("device_id", dev).commit();
        }
        if (cli.length() == 0) {
            cli = UUID.randomUUID().toString();
            sp.edit().putString("client_id", cli).commit();
        }
        return new String[]{dev, cli};
    }

    private static String macFromAndroidId(Context ctx) {
        String aid = "";
        try {
            aid = Settings.Secure.getString(ctx.getContentResolver(), Settings.Secure.ANDROID_ID);
        } catch (Exception ignored) {}
        if (aid == null || aid.length() == 0) aid = "cc10-fallback";
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(("cc10-xiaozhi:" + aid).getBytes(StandardCharsets.UTF_8));
            byte[] m = new byte[6];
            m[0] = (byte) ((d[0] & 0xFE) | 0x02); // 本地管理单播 MAC
            for (int i = 1; i < 6; i++) m[i] = d[i];
            return String.format(Locale.US, "%02x:%02x:%02x:%02x:%02x:%02x",
                    m[0] & 0xFF, m[1] & 0xFF, m[2] & 0xFF, m[3] & 0xFF, m[4] & 0xFF, m[5] & 0xFF);
        } catch (Exception e) {
            return "02:10:cc:00:00:01";
        }
    }

    static Result fetch(String deviceId, String clientId) {
        Result r = new Result();
        HttpURLConnection c = null;
        try {
            JSONObject payload = new JSONObject();
            payload.put("version", 2);
            payload.put("language", "zh-CN");
            payload.put("mac_address", deviceId);
            payload.put("uuid", clientId);
            JSONObject app = new JSONObject();
            app.put("name", "xiaozhi");
            app.put("version", "2.0.0");
            StringBuilder zeros = new StringBuilder();
            for (int i = 0; i < 64; i++) zeros.append('0');
            app.put("elf_sha256", zeros.toString());
            payload.put("application", app);
            JSONObject board = new JSONObject();
            board.put("type", "bread-compact-wifi");
            board.put("name", "xiaozhi");
            board.put("ip", "0.0.0.0");
            board.put("mac", deviceId);
            payload.put("board", board);

            byte[] body = payload.toString().getBytes(StandardCharsets.UTF_8);
            c = (HttpURLConnection) new URL(OTA_URL).openConnection();
            c.setConnectTimeout(10000);
            c.setReadTimeout(15000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            c.setRequestProperty("Device-Id", deviceId);
            c.setRequestProperty("Client-Id", clientId);
            c.setRequestProperty("Activation-Version", "1");
            c.setRequestProperty("Accept-Language", "zh-CN");
            c.setRequestProperty("User-Agent", "bread-compact-wifi/xiaozhi-2.0.0");
            c.setFixedLengthStreamingMode(body.length);
            OutputStream os = c.getOutputStream();
            os.write(body);
            os.flush();
            os.close();

            int code = c.getResponseCode();
            InputStream is = (code >= 200 && code < 300) ? c.getInputStream() : c.getErrorStream();
            String text = readAll(is);
            if (code < 200 || code >= 300) {
                r.error = "OTA " + code + ": " + (text.length() > 160 ? text.substring(0, 160) : text);
                return r;
            }
            JSONObject json = new JSONObject(text);
            JSONObject ws = json.optJSONObject("websocket");
            if (ws != null) {
                r.url = ws.optString("url", "");
                r.token = ws.optString("token", "");
            }
            JSONObject act = json.optJSONObject("activation");
            if (act != null) r.code = act.optString("code", "");
            if (!r.ready() && !r.needActivation()) r.error = "OTA 回包没有 websocket/activation";
            return r;
        } catch (Exception e) {
            r.error = e.getClass().getSimpleName() + ": " + e.getMessage();
            return r;
        } finally {
            if (c != null) {
                try { c.disconnect(); } catch (Exception ignored) {}
            }
        }
    }

    private static String readAll(InputStream is) throws Exception {
        if (is == null) return "";
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = is.read(buf)) > 0) b.write(buf, 0, n);
        is.close();
        return new String(b.toByteArray(), StandardCharsets.UTF_8);
    }
}
