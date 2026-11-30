package com.cc10.assistant;

import android.app.*;
import android.content.*;
import android.media.*;
import android.os.*;
import android.util.Log;
import org.json.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;

public class AssistantService extends Service {
    static final String TAG = "CC10Assistant";
    static final int STREAM_TTS = 9;
    AudioManager am;
    ExecutorService exec = Executors.newSingleThreadExecutor();
    JSONObject cfg = new JSONObject();
    MediaPlayer mp;

    public void onCreate() {
        super.onCreate();
        am = (AudioManager) getSystemService(AUDIO_SERVICE);
        loadConfig();
        startForeground(1, buildNotification("喊天猫精灵+问题即可对话"));
        applyAudio();
        startLogcatReader();
        startMuteLoop();
    }

    void applyAudio() {
        try { am.setStreamVolume(STREAM_TTS, 0, 0); } catch (Exception e) { Log.e(TAG, "mute", e); }
        try { am.setStreamVolume(AudioManager.STREAM_ALARM, 80, 0); } catch (Exception ignored) {}
    }

    void startMuteLoop() {
        Thread t = new Thread(new Runnable() { public void run() {
            while (true) {
                try { am.setStreamVolume(STREAM_TTS, 0, 0); } catch (Exception ignored) {}
                try { Thread.sleep(3000); } catch (Exception ignored) {}
            }
        }});
        t.setDaemon(true);
        t.start();
    }

    void loadConfig() {
        try {
            File f = new File(getFilesDir(), "config.json");
            if (f.exists()) {
                BufferedReader r = new BufferedReader(new FileReader(f));
                StringBuilder sb = new StringBuilder(); String l;
                while ((l = r.readLine()) != null) sb.append(l);
                r.close();
                cfg = new JSONObject(sb.toString());
            }
        } catch (Exception e) { Log.e(TAG, "cfg", e); }
    }

    String cfg(String k, String def) { return cfg.optString(k, def); }

    public int onStartCommand(Intent i, int f, int id) {
        applyAudio();
        if (i != null && i.hasExtra("text")) {
            final String t = i.getStringExtra("text");
            if (t != null && t.trim().length() > 0) exec.submit(new Runnable() { public void run() {
                try { String reply = askLLM(t.trim()); Log.i(TAG, "reply: " + reply); speak(reply); }
                catch (Exception e) { Log.e(TAG, "text", e); }
            }});
        }
        return START_STICKY;
    }

    void startLogcatReader() {
        Thread t = new Thread(new Runnable() { public void run() {
            while (true) {
                try {
                    java.lang.Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", "logcat -v time NativeClientCallback:V *:S"});
                    BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
                    String line;
                    String marker = "finish=1, asr=";
                    String lastSession = "";
                    while ((line = r.readLine()) != null) {
                        int idx = line.indexOf(marker);
                        if (idx >= 0) {
                            int start = idx + marker.length();
                            int end = line.indexOf(", sessionId=", start);
                            if (end > start) {
                                String text = line.substring(start, end).trim();
                                int sidStart = end + ", sessionId=".length();
                                int sidEnd = line.indexOf("}", sidStart);
                                String sid = sidEnd > sidStart ? line.substring(sidStart, sidEnd).trim() : "";
                                if (text.length() > 0 && !sid.equals(lastSession)) {
                                    lastSession = sid;
                                    Log.i(TAG, "asr: " + text);
                                    handle(text);
                                }
                            }
                        }
                    }
                    r.close(); p.destroy();
                } catch (Exception e) { Log.e(TAG, "logcat", e); }
                try { Thread.sleep(2000); } catch (Exception ignored) {}
            }
        }});
        t.setDaemon(true);
        t.start();
    }

    void handle(final String text) {
        exec.submit(new Runnable() { public void run() {
            try {
                Log.i(TAG, "query: " + text);
                String reply = askLLM(text);
                Log.i(TAG, "reply: " + reply);
                speak(reply);
            } catch (Exception e) {
                Log.e(TAG, "handle", e);
                try { speak("抱歉，出错了。"); } catch (Exception ignored) {}
            }
        }});
    }

    String askLLM(String text) throws Exception {
        String url = cfg("llm_url", "http://192.168.2.221:3065/v1/chat/completions");
        String key = cfg("llm_key", "");
        String model = cfg("llm_model", "deepseek-v4.1-flash");
        String sys = cfg("system_prompt", "你是友好的中文语音助手，回答简洁口语化，适合朗读，尽量不超过100字。");
        String now = new java.text.SimpleDateFormat("yyyy年MM月dd日 EEEE HH:mm", java.util.Locale.CHINA).format(new java.util.Date());
        sys = sys + " 当前时间：" + now + "。";
        JSONObject body = new JSONObject();
        body.put("model", model);
        JSONArray msgs = new JSONArray();
        msgs.put(new JSONObject().put("role", "system").put("content", sys));
        msgs.put(new JSONObject().put("role", "user").put("content", text));
        body.put("messages", msgs);
        body.put("max_tokens", 400);
        body.put("enable_thinking", false);
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(10000); c.setReadTimeout(60000);
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        if (key.length() > 0) c.setRequestProperty("Authorization", "Bearer " + key);
        OutputStream os = c.getOutputStream();
        os.write(body.toString().getBytes(StandardCharsets.UTF_8)); os.close();
        InputStream is = c.getInputStream();
        String resp = readAll(is); is.close();
        JSONObject j = new JSONObject(resp);
        return j.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content");
    }

    void speak(String text) throws Exception {
        if (text == null || text.trim().length() == 0) return;
        String base = cfg("tts_url", "http://192.168.2.221:5050/tts");
        String voice = cfg("tts_voice", "zh-CN-XiaoxiaoNeural");
        String u = base + "?text=" + URLEncoder.encode(text, "UTF-8") + "&voice=" + URLEncoder.encode(voice, "UTF-8");
        HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
        c.setConnectTimeout(10000); c.setReadTimeout(60000);
        InputStream is = c.getInputStream();
        File f = new File(getCacheDir(), "tts.mp3");
        FileOutputStream fo = new FileOutputStream(f);
        byte[] buf = new byte[8192]; int n;
        while ((n = is.read(buf)) > 0) fo.write(buf, 0, n);
        fo.close(); is.close();
        play(f);
    }

    synchronized void play(File f) throws Exception {
        if (mp != null) { try { mp.release(); } catch (Exception ignored) {} mp = null; }
        final CountDownLatch latch = new CountDownLatch(1);
        mp = new MediaPlayer();
        mp.setAudioStreamType(AudioManager.STREAM_ALARM);
        mp.setDataSource(f.getAbsolutePath());
        mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
            public void onCompletion(MediaPlayer m) { latch.countDown(); }
        });
        mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
            public boolean onError(MediaPlayer m, int what, int extra) { latch.countDown(); return true; }
        });
        mp.prepare();
        mp.start();
        latch.await(120, TimeUnit.SECONDS);
        try { mp.release(); } catch (Exception ignored) {}
        mp = null;
    }

    String readAll(InputStream is) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[8192]; int n;
        while ((n = is.read(buf)) > 0) b.write(buf, 0, n);
        return new String(b.toByteArray(), StandardCharsets.UTF_8);
    }

    Notification buildNotification(String text) {
        String ch = "cc10";
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            NotificationChannel c = new NotificationChannel(ch, "CC10助手", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(c);
        }
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, ch) : new Notification.Builder(this);
        b.setContentTitle("CC10 助手").setContentText(text).setSmallIcon(android.R.drawable.ic_dialog_info);
        return b.build();
    }

    public IBinder onBind(Intent i) { return null; }
    public void onDestroy() { if (mp != null) mp.release(); exec.shutdown(); super.onDestroy(); }
}