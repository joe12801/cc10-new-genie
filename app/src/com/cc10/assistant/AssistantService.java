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
    MusicPlayer music;
    android.media.SoundPool wakePool;
    int wakeSoundId;
    volatile boolean wakeReady = false;
    volatile boolean wakeAcked = false;
    JSONArray chatHistory = new JSONArray();
    long lastChatTime = 0;

    public void onCreate() {
        super.onCreate();
        am = (AudioManager) getSystemService(AUDIO_SERVICE);
        loadConfig();
        startForeground(1, buildNotification("喊天猫精灵+问题即可对话"));
        applyAudio();
        music = new MusicPlayer(am, cfg("music_url", "http://192.168.2.221:2233"), cfg("music_token", ""));
        wakePool = new android.media.SoundPool(2, AudioManager.STREAM_ALARM, 0);
        wakePool.setOnLoadCompleteListener(new android.media.SoundPool.OnLoadCompleteListener() {
            public void onLoadComplete(android.media.SoundPool sp, int sampleId, int status) { wakeReady = (status == 0); }
        });
        wakeSoundId = wakePool.load(getFilesDir() + "/wake.wav", 1);
        startLogcatReader();
        startMuteLoop();
    }

    void playWake() {
        if (wakeReady) { try { wakePool.play(wakeSoundId, 1.0f, 1.0f, 1, 0, 1.0f); } catch (Exception ignored) {} }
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
                    java.lang.Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", "logcat -v time NativeClientCallback:V VadStateMachine:V *:S"});
                    BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
                    String line;
                    String marker = "finish=1, asr=";
                    String lastSession = "";
                    while ((line = r.readLine()) != null) {
                        if (line.contains("dirty=\u5929\u732b\u7cbe\u7075") && !wakeAcked) {
                            wakeAcked = true;
                            Log.i(TAG, "wake -> play ack");
                            playWake();
                        }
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
                                    wakeAcked = false;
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
                if (text.contains("换个话题") || text.contains("重新开始") || text.contains("清除记忆") || text.contains("忘记之前")) {
                    chatHistory = new JSONArray();
                    speak("好的，我们重新开始。");
                    return;
                }
                if (isControl(text)) { doControl(text); return; }
                if (isMusic(text)) { handleMusic(text); return; }
                boolean wasPlaying = music.isPlaying();
                if (wasPlaying) music.pause();
                String reply = askLLM(text);
                Log.i(TAG, "reply: " + reply);
                speak(reply);
                if (wasPlaying) music.resume();
            } catch (Exception e) {
                Log.e(TAG, "handle", e);
                try { speak("抱歉，出错了。"); } catch (Exception ignored) {}
            }
        }});
    }

    boolean isControl(String t) {
        return t.contains("停止") || t.contains("暂停") || t.contains("下一首") || t.contains("上一首")
                || t.contains("继续播放") || t.contains("别唱了") || t.contains("关闭音乐");
    }

    void doControl(String t) {
        if (t.contains("下一首")) { music.next(); }
        else if (t.contains("上一首")) { music.prev(); }
        else if (t.contains("继续播放")) { music.resume(); }
        else if (t.contains("暂停")) { music.pause(); }
        else { music.stop(); }
    }

    boolean isMusic(String t) {
        return t.contains("听") || t.contains("播放") || t.contains("歌单") || t.contains("来一首")
                || t.contains("放一首") || t.contains("音乐") || t.contains("的歌");
    }

    void handleMusic(String text) throws Exception {
        JSONObject j = extractMusic(text);
        String type = j.optString("type", "song");
        String singer = j.optString("singer", "");
        if (type.equals("favorite")) {
            java.util.List<String[]> fav = music.loadFavorite();
            if (fav.isEmpty()) { speak("没有找到你喜欢的歌单。"); return; }
            music.playSongs(fav);
            return;
        }
        if (type.equals("playlist")) {
            JSONArray songs = j.optJSONArray("songs");
            java.util.List<String[]> q = new java.util.ArrayList<String[]>();
            if (songs != null) for (int i = 0; i < songs.length(); i++) {
                q.add(new String[]{songs.optString(i, ""), singer});
            }
            if (q.isEmpty()) { speak("没想好放什么，换个歌手试试。"); return; }
            music.playSongs(q);
            return;
        }
        String song = j.optString("song", "");
        if (song.length() == 0) { speak("你想听哪首歌？"); return; }
        java.util.List<String[]> q = new java.util.ArrayList<String[]>();
        q.add(new String[]{song, singer});
        music.playSongs(q);
    }

    JSONObject extractMusic(String text) throws Exception {
        String url = cfg("llm_url", "http://192.168.2.221:3065/v1/chat/completions");
        String key = cfg("llm_key", "");
        String model = cfg("llm_model", "deepseek-v4.1-flash");
        String prompt = "你是点歌意图解析器。用户说：「" + text + "」。只输出一个JSON对象，不要任何其它文字或 markdown："
                + "{\"type\":\"song或playlist或favorite\",\"singer\":\"歌手名\",\"song\":\"歌名\",\"songs\":[\"歌名1\",\"歌名2\"]}。"
                + "规则：点具体一首歌type=song并填song和singer；点某歌手的歌单type=playlist，singer填歌手，songs填该歌手10首最知名代表作歌名(只要歌名)；"
                + "点我喜欢的或收藏type=favorite。歌手未知则singer留空字符串。";
        JSONObject body = new JSONObject();
        body.put("model", model);
        JSONArray msgs = new JSONArray();
        msgs.put(new JSONObject().put("role", "user").put("content", prompt));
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
        String content = new JSONObject(resp).getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content");
        content = content.trim();
        int a = content.indexOf('{'); int b = content.lastIndexOf('}');
        if (a >= 0 && b > a) content = content.substring(a, b + 1);
        Log.i(TAG, "music intent: " + content);
        return new JSONObject(content);
    }

    String askLLM(String text) throws Exception {
        String url = cfg("llm_url", "http://192.168.2.221:3065/v1/chat/completions");
        String key = cfg("llm_key", "");
        String model = cfg("llm_model", "deepseek-v4.1-flash");
        String sys = cfg("system_prompt", "你是友好的中文语音助手，回答简洁口语化，适合朗读，尽量不超过100字。");
        String now = new java.text.SimpleDateFormat("yyyy年MM月dd日 EEEE HH:mm", java.util.Locale.CHINA).format(new java.util.Date());
        sys = sys + " 当前时间：" + now + "。";
        if (System.currentTimeMillis() - lastChatTime > 300000) chatHistory = new JSONArray();
        lastChatTime = System.currentTimeMillis();
        chatHistory.put(new JSONObject().put("role", "user").put("content", text));
        trimHistory();
        JSONObject body = new JSONObject();
        body.put("model", model);
        JSONArray msgs = new JSONArray();
        msgs.put(new JSONObject().put("role", "system").put("content", sys));
        for (int i = 0; i < chatHistory.length(); i++) msgs.put(chatHistory.get(i));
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
        String reply = j.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content");
        chatHistory.put(new JSONObject().put("role", "assistant").put("content", reply));
        trimHistory();
        return reply;
    }

    void trimHistory() {
        while (chatHistory.length() > 12) chatHistory.remove(0);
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
    public void onDestroy() { if (mp != null) mp.release(); if (music != null) music.release(); exec.shutdown(); super.onDestroy(); }
}