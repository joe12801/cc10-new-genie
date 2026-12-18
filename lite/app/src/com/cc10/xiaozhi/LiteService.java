package com.cc10.xiaozhi;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.SoundPool;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 小智精简版后台服务：只做三件事
 *  1) 跑 XiaozhiBridge（本地唤醒 + 小智云对话）；
 *  2) 给 MCP 工具提供设备能力：点歌播放 / 打开应用 / 音量 / 时间 / 回桌面；
 *  3) 处理 adb 调试入口（xz_text / xz_wake_now / xz_status / xz_audio_file / xz_kws_file）。
 *
 * 相比旧版 AssistantService（5388 行，管电视直播/电影/短剧/网盘/听书/精灵静音循环/桌面守卫），
 * 这里全都不碰：原厂精灵照常活着，我们在它旁边用「小智小智」独立工作。
 */
public class LiteService extends Service {

    static final String TAG = "CC10Assistant";
    static final String PREFS = "xz";
    static final String CHANNEL = "xz_lite";
    static final int NOTIF_ID = 1;

    static volatile LiteService instance;

    SharedPreferences sp;
    AudioManager am;
    LiteMusic music;
    LiteTools tools;
    volatile XiaozhiBridge xz;
    volatile LiteOverlay overlay;

    SoundPool wakePool;
    int wakeSoundId;
    volatile boolean wakeReady;

    public static LiteService get() { return instance; }

    /** 配置（SharedPreferences "xz"；adb 可直接改 shared_prefs/xz.xml 或 setprop 都不用） */
    String cfg(String k, String def) {
        try {
            String v = sp.getString(k, null);
            return v == null ? def : v;
        } catch (Exception e) {
            return def;
        }
    }

    void setCfg(String k, String v) {
        try { sp.edit().putString(k, v).apply(); } catch (Exception ignored) {}
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        am = (AudioManager) getSystemService(AUDIO_SERVICE);
        startForeground(NOTIF_ID, buildNotification());
        ensureWakeSound();
        music = new LiteMusic(am, cfg("music_url", "http://192.168.2.221:2233"), cfg("music_token", ""));
        tools = new LiteTools(this);
        try {
            Log.i(TAG, "lite alarm vol=" + am.getStreamVolume(AudioManager.STREAM_ALARM)
                    + "/" + am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
                    + " music_stream=" + am.getStreamVolume(AudioManager.STREAM_MUSIC)
                    + "/" + am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        } catch (Exception ignored) {}
        try {
            Log.i(TAG, "lite apps: " + appListText());
        } catch (Exception ignored) {}
        try {
            xz = new XiaozhiBridge(this);
            xz.start();
        } catch (Throwable e) {
            Log.e(TAG, "xz init failed", e);
        }
        ensureOverlay();
        precacheQuickLines();
        Log.i(TAG, "lite service started");
    }

    /** 有悬浮窗权限就把悬浮球挂上（xz_float=0 时不挂）；没权限返回 false，界面开关可再试。 */
    boolean ensureOverlay() {
        if (!"1".equals(cfg("xz_float", "1"))) return false;
        LiteOverlay o = overlay;
        if (o != null && o.isAttached()) return true;
        try {
            o = new LiteOverlay(this);
            if (o.attach()) {
                overlay = o;
                Log.i(TAG, "lite overlay: attached");
                return true;
            }
            Log.w(TAG, "lite overlay: attach failed (no SYSTEM_ALERT_WINDOW?)");
        } catch (Throwable e) {
            Log.w(TAG, "lite overlay: attach err " + e);
        }
        return false;
    }

    void detachOverlay() {
        LiteOverlay o = overlay;
        overlay = null;
        if (o != null) {
            try { o.detach(); } catch (Throwable ignored) {}
        }
        Log.i(TAG, "lite overlay: detached");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null) {
            try {
                handleDebug(intent);
            } catch (Throwable e) {
                Log.w(TAG, "lite debug intent err", e);
            }
        }
        // 服务被系统杀掉后自动拉起
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        Log.i(TAG, "lite service destroy");
        detachOverlay();
        try { if (xz != null) xz.shutdown(); } catch (Throwable ignored) {}
        try { if (music != null) music.release(); } catch (Throwable ignored) {}
        try { if (wakePool != null) wakePool.release(); } catch (Throwable ignored) {}
        if (instance == this) instance = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    // ------------------------------------------------------------ 调试入口
    //
    // am start-foreground-service -n com.cc10.xiaozhi/.LiteService --es xz_text "今天星期几"
    //                            --ez xz_wake_now true  /  --ez xz_status true
    //                            --es xz_audio_file /sdcard/a.pcm  /  --es xz_kws_file /sdcard/a.wav

    private void handleDebug(Intent i) {
        if (i.hasExtra("xz_text")) {
            final String t = i.getStringExtra("xz_text");
            new Thread(new Runnable() {
                @Override public void run() {
                    boolean ok = xz != null && xz.sendText(t);
                    Log.i(TAG, "lite debug xz_text ok=" + ok + " text=" + t);
                }
            }, "xz-debug-text").start();
        }
        if (i.hasExtra("xz_wake_now")) {
            if (xz != null) xz.debugWake();
        }
        if (i.hasExtra("xz_wake_engine")) {
            String e = i.getStringExtra("xz_wake_engine");
            String v = "sherpa".equalsIgnoreCase(e == null ? "" : e.trim())
                    ? WakeWords.ENGINE_SHERPA : WakeWords.ENGINE_PORCUPINE;
            setCfg(WakeWords.ENGINE_KEY, v);
            Log.i(TAG, "lite debug wake_engine=" + v + " (restart service to take effect)");
        }
        if (i.hasExtra("xz_pv_sens")) {
            String s = i.getStringExtra("xz_pv_sens");
            if (s != null) setCfg("xz_pv_sens", s.trim());
            Log.i(TAG, "lite debug pv_sens=" + cfg("xz_pv_sens", ""));
        }
        if (i.hasExtra("xz_status")) {
            Log.i(TAG, "lite status: " + (xz == null ? "xz=null" : xz.status())
                    + " music=" + (music == null ? "null" : music.stateText())
                    + " overlay=" + (overlay != null && overlay.isAttached() ? "on" : "off"));
        }
        if (i.hasExtra("xz_float")) {
            boolean on = i.getBooleanExtra("xz_float", true);
            setCfg("xz_float", on ? "1" : "0");
            if (on) ensureOverlay(); else detachOverlay();
        }
        if (i.hasExtra("xz_audio_file")) {
            final String p = i.getStringExtra("xz_audio_file");
            if (xz != null) xz.debugSendAudioFile(p);
        }
        if (i.hasExtra("xz_play_wav")) {
            final String p = i.getStringExtra("xz_play_wav");
            new Thread(new Runnable() {
                @Override public void run() { playWavDebug(p); }
            }, "xz-debug-wav").start();
        }
        if (i.hasExtra("xz_kws_file")) {
            final String p = i.getStringExtra("xz_kws_file");
            new Thread(new Runnable() {
                @Override public void run() {
                    String r = Kws.detectFile(LiteService.this, p, cfg("xz_wake", WakeWords.DEFAULT));
                    Log.i(TAG, "lite kws file: " + r);
                }
            }, "xz-debug-kws").start();
        }
        if (i.hasExtra("xz_music_token")) {
            setMusicToken(i.getStringExtra("xz_music_token"));
        }
        if (i.hasExtra("xz_tavily_key")) {
            String k = i.getStringExtra("xz_tavily_key");
            if (k != null) setCfg("tavily_key", k.trim());
            String v = cfg("tavily_key", "");
            Log.i(TAG, "lite debug tavily key set len=" + v.length() + " head=" + v.substring(0, Math.min(8, v.length())));
        }
        if (i.hasExtra("xz_reboot")) {
            new Thread(new Runnable() {
                @Override public void run() {
                    boolean ok = rebootDevice();
                    Log.i(TAG, "lite debug reboot ok=" + ok);
                }
            }, "xz-debug-reboot").start();
        }
        if (i.hasExtra("xz_music_playlist")) {
            final String n = i.getStringExtra("xz_music_playlist");
            new Thread(new Runnable() {
                @Override public void run() {
                    String r = musicPlayByName(n);
                    Log.i(TAG, "lite debug music_playlist: " + r);
                }
            }, "xz-debug-playlist").start();
        }
    }

    /** 调试：用喇叭（STREAM_ALARM）放一段 16k 单声道 16bit wav，用来验证放歌时 KWS 还能不能听到唤醒词。 */
    private void playWavDebug(String path) {
        try {
            File f = new File(path);
            byte[] all = new byte[(int) f.length()];
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            int got = 0;
            while (got < all.length) {
                int n = in.read(all, got, all.length - got);
                if (n <= 0) break;
                got += n;
            }
            in.close();
            int off = 44;
            if (got <= off) {
                Log.w(TAG, "lite debug wav too short: " + path);
                return;
            }
            android.media.AudioTrack tr = new android.media.AudioTrack(
                    AudioManager.STREAM_ALARM, 16000,
                    android.media.AudioFormat.CHANNEL_OUT_MONO,
                    android.media.AudioFormat.ENCODING_PCM_16BIT, 8192,
                    android.media.AudioTrack.MODE_STREAM);
            tr.play();
            tr.write(all, off, got - off);
            Thread.sleep(600);
            tr.stop();
            tr.release();
            Log.i(TAG, "lite debug wav played: " + path + " bytes=" + (got - off));
        } catch (Throwable t) {
            Log.w(TAG, "lite debug wav err: " + t);
        }
    }

    // ------------------------------------------------------------ 通知 / 唤醒音

    private Notification buildNotification() {
        String text = "正在待命：喊「" + WakeWords.display(this, cfg("xz_wake", WakeWords.DEFAULT)) + "」";
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            NotificationChannel ch = new NotificationChannel(CHANNEL, "小智语音", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
            b = new Notification.Builder(this, CHANNEL);
        } else {
            b = new Notification.Builder(this);
        }
        b.setContentTitle("小智精简版")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setOngoing(true);
        if (Build.VERSION.SDK_INT >= 26) {
            return b.setChannelId(CHANNEL).build();
        }
        return b.getNotification();
    }

    private void ensureWakeSound() {
        try {
            File f = new File(getFilesDir(), "wake.wav");
            if (!f.isFile() || f.length() == 0) {
                InputStream in = getAssets().open("wake.wav");
                FileOutputStream out = new FileOutputStream(f);
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                out.flush();
                out.close();
                in.close();
            }
            wakePool = new SoundPool(2, AudioManager.STREAM_ALARM, 0);
            wakePool.setOnLoadCompleteListener(new SoundPool.OnLoadCompleteListener() {
                @Override public void onLoadComplete(SoundPool sp, int sampleId, int status) {
                    wakeReady = (status == 0);
                }
            });
            wakeSoundId = wakePool.load(f.getAbsolutePath(), 1);
        } catch (Throwable e) {
            Log.w(TAG, "lite wake sound load fail: " + e);
        }
    }

    void playWake() {
        if (wakeReady) {
            try { wakePool.play(wakeSoundId, 1.0f, 1.0f, 1, 0, 1.0f); } catch (Exception ignored) {}
        }
    }

    // ------------------------------------------------------------ 本地快答 TTS（局域网 TTS 服务）

    /** 固定快答文案：服务起来后后台预合成缓存，说命令时 0 网络等待直接出声。 */
    static final String[] QUICK_FIXED = {
            "已暂停播放。", "继续播放。", "已停止播放。",
            "已静音。", "已取消静音。", "音量已调大。", "音量已调小。", "音量已调好。",
            "已回到桌面。", "好的。", "好的，正在重启天猫精灵。"
    };

    final Object quickTtsLock = new Object();

    private File quickTtsFile(String text) {
        String voice = cfg("tts_voice", "zh-CN-XiaoxiaoNeural");
        String hash = Integer.toHexString((voice + "|" + text).hashCode());
        File dir = new File(getCacheDir(), "ttscache");
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, hash + ".mp3");
    }

    private boolean quickTtsFetch(String text, File out) {
        HttpURLConnection c = null;
        try {
            String base = cfg("tts_url", "http://192.168.2.221:5050/tts");
            String voice = cfg("tts_voice", "zh-CN-XiaoxiaoNeural");
            String u = base + (base.contains("?") ? "&" : "?") + "text="
                    + URLEncoder.encode(text, "UTF-8") + "&voice=" + URLEncoder.encode(voice, "UTF-8");
            c = (HttpURLConnection) new URL(u).openConnection();
            c.setConnectTimeout(1500);
            c.setReadTimeout(5000);
            int code = c.getResponseCode();
            if (code != 200) {
                Log.w(TAG, "lite quick tts http=" + code);
                return false;
            }
            File tmp = new File(out.getAbsolutePath() + ".tmp");
            InputStream is = c.getInputStream();
            FileOutputStream fo = new FileOutputStream(tmp);
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) fo.write(buf, 0, n);
            fo.close();
            is.close();
            if (tmp.length() > 1024) {
                if (out.exists()) out.delete();
                if (!tmp.renameTo(out)) {
                    tmp.delete();
                    return false;
                }
                return true;
            }
            tmp.delete();
            return false;
        } catch (Throwable e) {
            Log.w(TAG, "lite quick tts err: " + e);
            return false;
        } finally {
            if (c != null) {
                try { c.disconnect(); } catch (Exception ignored) {}
            }
        }
    }

    /** 同步放一个本地 mp3（STREAM_ALARM）；返回是否正常放完。 */
    private boolean quickPlayFile(File f) {
        MediaPlayer mp = null;
        final boolean[] err = {false};
        try {
            final CountDownLatch done = new CountDownLatch(1);
            mp = new MediaPlayer();
            mp.setAudioStreamType(AudioManager.STREAM_ALARM);
            mp.setDataSource(f.getAbsolutePath());
            mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override public void onCompletion(MediaPlayer m) { done.countDown(); }
            });
            mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override public boolean onError(MediaPlayer m, int what, int extra) {
                    err[0] = true;
                    done.countDown();
                    return true;
                }
            });
            mp.prepare();
            int dur = 0;
            try { dur = mp.getDuration(); } catch (Exception ignored) {}
            mp.start();
            long waitMs = dur > 0 ? dur + 1500L : 8000L;
            boolean finished = done.await(waitMs, TimeUnit.MILLISECONDS);
            return finished && !err[0];
        } catch (Throwable e) {
            Log.w(TAG, "lite quick play err: " + e);
            return false;
        } finally {
            if (mp != null) {
                try { mp.stop(); } catch (Exception ignored) {}
                try { mp.release(); } catch (Exception ignored) {}
            }
        }
    }

    /**
     * 本地快答出声：走局域网 TTS（tts_url 默认 192.168.2.221:5050）合成并缓存，
     * 固定文案预合成后直接放；拿不到或放失败返回 false，由调用方决定退回云端。
     */
    boolean quickSpeak(String text) {
        if (text == null || text.trim().length() == 0) return false;
        File f = quickTtsFile(text);
        synchronized (quickTtsLock) {
            if (!(f.isFile() && f.length() > 1024)) {
                if (!quickTtsFetch(text, f)) return false;
            }
        }
        return quickPlayFile(f);
    }

    /** 服务启动后台预合成固定快答文案（只做一次，落盘缓存后续秒回）。 */
    void precacheQuickLines() {
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try { Thread.sleep(1500); } catch (InterruptedException e) { return; }
                for (String s : QUICK_FIXED) {
                    try {
                        File f = quickTtsFile(s);
                        synchronized (quickTtsLock) {
                            if (!(f.isFile() && f.length() > 1024)) quickTtsFetch(s, f);
                        }
                    } catch (Throwable ignored) {}
                }
                Log.i(TAG, "lite quick cache ready");
            }
        }, "xz-quick-cache");
        t.setDaemon(true);
        t.start();
    }

    // ------------------------------------------------------------ 工具实现：音乐

    String musicPlay(String song, String singer) {
        if (music == null) return "音乐播放器没准备好。";
        LiteMusic.Track t = music.lookup(song, singer);
        if (t == null) {
            return "没找到《" + song + "》这首歌" + (singer.length() > 0 ? "（" + singer + "）" : "")
                    + "，可以换个歌名或加上歌手名再试试。";
        }
        music.play(t);
        String d = music.describe();
        return "正在播放：" + (d.length() > 0 ? d : song);
    }

    /** 播放音乐服务器上的歌单：歌手歌单（周杰伦/王菲…）、我喜欢的、最近播放。 */
    String musicPlayByName(String name) {
        if (music == null) return "音乐播放器没准备好。";
        String n = name == null ? "" : name.trim();
        if (n.length() == 0) return "没说要播放哪个歌单。";
        java.util.List<LiteMusic.Track> list = music.loadPlaylist(n);
        if (list == null || list.isEmpty()) {
            String names = music.playlistNamesText();
            return "没有找到歌单「" + n + "」" + (names.length() > 0 ? "，现有歌单：" + names : "") + "。";
        }
        if (!music.playQueue(list, 0, n)) return "歌单播放失败。";
        String d = music.describe();
        return "正在播放歌单「" + n + "」，共" + list.size() + "首，第一首：" + (d.length() > 0 ? d : "请稍候");
    }

    String musicControl(String action) {
        if (music == null) return "音乐播放器没准备好。";
        if ("pause".equals(action)) {
            if (music.pause()) return "已暂停播放。";
            if (music.isPaused()) return "音乐已经是暂停状态。";
            return "现在没有在播放音乐。";
        }
        if ("resume".equals(action)) {
            if (music.resume()) return "继续播放：" + music.describe();
            if (music.isPlaying()) return "音乐正在播放中。";
            return "现在没有可以继续播放的音乐。";
        }
        if ("stop".equals(action)) {
            if (music.isActive()) {
                music.stop();
                return "已停止播放。";
            }
            return "现在没有在播放音乐。";
        }
        if ("next".equals(action)) {
            if (!music.isActive()) return "现在没有在播放音乐。";
            if (music.next()) return "下一首：" + music.describe();
            return "已经是最后一首了。";
        }
        if ("prev".equals(action)) {
            if (!music.isActive()) return "现在没有在播放音乐。";
            if (music.prev()) return "上一首：" + music.describe();
            return "现在没有可以切换的歌曲。";
        }
        return "不支持的操作：" + action + "，只支持 pause / resume / stop / next / prev。";
    }

    /** 设置音乐服务器设备 token（Meow Music 网页「设备管理」绑定的 CC10 token）并重建播放器。 */
    void setMusicToken(String tok) {
        if (tok == null) return;
        setCfg("music_token", tok.trim());
        try { if (music != null) music.release(); } catch (Throwable ignored) {}
        music = new LiteMusic(am, cfg("music_url", "http://192.168.2.221:2233"), cfg("music_token", ""));
        Log.i(TAG, "lite music token updated len=" + cfg("music_token", "").length());
    }

    // ------------------------------------------------------------ 工具实现：应用

    static final String[] APP_ALIAS = {
            "百度网盘=com.baidu.netdisk.tv", "网盘=com.baidu.netdisk.tv", "百度云=com.baidu.netdisk.tv",
            "红果=com.hongguotv.nativeapp", "红果短剧=com.hongguotv.nativeapp", "短剧=com.hongguotv.nativeapp",
            "当贝市场=com.dangbeimarket", "应用商店=com.dangbeimarket", "软件商店=com.dangbeimarket",
            "当贝=com.dangbei1.tvlauncher/com.dangbei.launcher.ui.main.MainActivity",
            "当贝桌面=com.dangbei1.tvlauncher/com.dangbei.launcher.ui.main.MainActivity",
            "nplayer=com.newin.nplayer.pro", "n播放器=com.newin.nplayer.pro", "播放器=com.newin.nplayer.pro",
            "夸克=com.quark.yun.tv", "夸克网盘=com.quark.yun.tv",
            "openlist=com.tvmedia.openlist", "alist=com.tvmedia.openlist",
            "优酷=com.youku.iot", "优酷视频=com.youku.iot", "酷喵=com.youku.iot",
            "听书=com.wang.ssts", "随身听书=com.wang.ssts", "ssts=com.wang.ssts",
            "有声书=com.wang.ssts", "听书软件=com.wang.ssts",
            "浏览器=com.mmbox.xbrowser", "xbrowser=com.mmbox.xbrowser",
            "腾讯视频=com.ktcp.aiagent", "云视听=com.ktcp.aiagent", "极光=com.ktcp.aiagent",
            "咪咕=cn.cmvideo.car.play", "咪咕视频=cn.cmvideo.car.play",
            "diyp=com.player.diyp2020", "影音=com.player.diyp2020",
            "设置=com.android.settings", "系统设置=com.android.settings",
            "桌面=com.dangbei1.tvlauncher/com.dangbei.launcher.ui.main.MainActivity",
    };

    static final class AppTarget {
        String pkg = "";
        String activity = "";
        String label = "";
    }

    static String norm(String s) {
        if (s == null) return "";
        return s.toLowerCase().replaceAll("[\\s·\\-_.，。！？!?,]", "");
    }

    static boolean isBuiltin(String pkg) {
        return pkg.startsWith("com.alibaba") || pkg.startsWith("com.aliyun")
                || pkg.startsWith("com.ailabs") || pkg.startsWith("com.aligenie");
    }

    List<AppTarget> launchableApps() {
        LinkedHashMap<String, AppTarget> map = new LinkedHashMap<String, AppTarget>();
        PackageManager pm = getPackageManager();
        String[] cats = {Intent.CATEGORY_LAUNCHER, Intent.CATEGORY_LEANBACK_LAUNCHER};
        for (String cat : cats) {
            try {
                Intent q = new Intent(Intent.ACTION_MAIN).addCategory(cat);
                for (ResolveInfo ri : pm.queryIntentActivities(q, 0)) {
                    String pkg = ri.activityInfo.packageName;
                    if (pkg.equals(getPackageName()) || isBuiltin(pkg) || map.containsKey(pkg)) continue;
                    CharSequence l = null;
                    try { l = ri.loadLabel(pm); } catch (Exception ignored) {}
                    String label = l == null ? "" : l.toString().trim();
                    if (label.length() == 0) label = pkg;
                    AppTarget t = new AppTarget();
                    t.pkg = pkg;
                    t.activity = ri.activityInfo.name;
                    t.label = label;
                    map.put(pkg, t);
                }
            } catch (Exception e) {
                Log.w(TAG, "lite query apps fail: " + e);
            }
        }
        return new ArrayList<AppTarget>(map.values());
    }

    String cleanAppName(String name) {
        String n = name == null ? "" : name.trim();
        n = n.replaceAll("(软件|应用|app|APP|这个|那个|客户端)$", "").trim();
        return n;
    }

    AppTarget resolveApp(String rawName) {
        String n = norm(cleanAppName(rawName));
        if (n.length() == 0) return null;
        // 1) 别名表
        String bestAlias = null;
        String bestAliasName = null;
        int bestLen = 0;
        for (String e : APP_ALIAS) {
            int eq = e.indexOf('=');
            if (eq <= 0) continue;
            String a = norm(e.substring(0, eq));
            if (a.length() == 0 || a.length() <= bestLen) continue;
            if (n.equals(a) || n.startsWith(a) || a.startsWith(n)) {
                bestAlias = e.substring(eq + 1);
                bestAliasName = e.substring(0, eq);
                bestLen = a.length();
            }
        }
        if (bestAlias != null) {
            AppTarget t = new AppTarget();
            int sl = bestAlias.indexOf('/');
            if (sl > 0) {
                t.pkg = bestAlias.substring(0, sl);
                t.activity = bestAlias.substring(sl + 1);
            } else {
                t.pkg = bestAlias;
            }
            // 播报名用别名表里的中文叫法（「红果短剧」比应用自称的 hongguoTV 适合念出来）；
            // activity 没写全（只写了包名）时从已装应用里补。
            t.label = bestAliasName;
            for (AppTarget x : launchableApps()) {
                if (x.pkg.equals(t.pkg)) {
                    if (t.activity.length() == 0) t.activity = x.activity;
                    break;
                }
            }
            return t;
        }
        // 2) 按已装应用显示名模糊匹配
        AppTarget best = null;
        int bestScore = -1;
        for (AppTarget t : launchableApps()) {
            String lab = norm(t.label);
            if (lab.length() < 2) continue;
            boolean m = lab.equals(n) || lab.startsWith(n) || n.startsWith(lab) || lab.contains(n);
            if (!m) continue;
            int score = lab.equals(n) ? 1000 + lab.length() : 500 - Math.abs(lab.length() - n.length());
            if (score > bestScore) {
                best = t;
                bestScore = score;
            }
        }
        return best;
    }

    String openAppByName(String name) {
        AppTarget t = resolveApp(name);
        if (t == null || t.pkg.length() == 0) {
            return "没找到应用「" + name + "」。设备上已安装的应用有：" + appListText();
        }
        Exception last = null;
        try {
            Intent i;
            if (t.activity.length() > 0) {
                i = new Intent();
                i.setClassName(t.pkg, t.activity);
            } else {
                i = getPackageManager().getLaunchIntentForPackage(t.pkg);
                if (i == null) {
                    i = new Intent();
                    i.setClassName(t.pkg, t.pkg + ".MainActivity");
                }
            }
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            Log.i(TAG, "lite app open: " + name + " -> " + t.pkg + "/" + t.activity + " (" + t.label + ")");
            return "已打开「" + t.label + "」。";
        } catch (Exception e) {
            last = e;
            // 兜底：用默认启动意图再来一次
            try {
                Intent i2 = getPackageManager().getLaunchIntentForPackage(t.pkg);
                if (i2 != null) {
                    i2.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(i2);
                    Log.i(TAG, "lite app open(retry): " + name + " -> " + t.pkg + " (" + t.label + ")");
                    return "已打开「" + t.label + "」。";
                }
            } catch (Exception e2) {
                last = e2;
            }
        }
        Log.w(TAG, "lite app open fail: " + t.pkg + " " + last);
        return "打开「" + t.label + "」失败：" + (last == null ? "未知错误" : last.getMessage());
    }

    String appListText() {
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (AppTarget t : launchableApps()) {
            if (t.label.startsWith("com.")) continue;
            if (sb.length() > 0) sb.append("、");
            sb.append(t.label);
            if (++n >= 25) break;
        }
        return sb.length() == 0 ? "（没有可启动的应用）" : sb.toString();
    }

    String goHome() {
        try {
            Intent i = new Intent(Intent.ACTION_MAIN);
            i.setClassName("com.dangbei1.tvlauncher", "com.dangbei.launcher.ui.main.MainActivity");
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            return "已回到桌面。";
        } catch (Exception e) {
            Log.w(TAG, "lite home dangbei fail: " + e);
        }
        try {
            Intent h = new Intent(Intent.ACTION_MAIN);
            h.addCategory(Intent.CATEGORY_HOME);
            h.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(h);
            return "已回到桌面。";
        } catch (Exception e) {
            Log.w(TAG, "lite home fail: " + e);
            return "回桌面失败：" + e.getMessage();
        }
    }

    // ------------------------------------------------------------ 设备重启（天猫精灵盒子本身）

    /** su 重启设备：发出成功返回 true（设备马上断线重启，进程随之结束）。 */
    boolean rebootDevice() {
        final int[] code = {-999};
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", "/system/bin/reboot"});
                    code[0] = p.waitFor();
                } catch (Throwable e) {
                    Log.w(TAG, "lite reboot err: " + e);
                }
            }
        }, "xz-reboot");
        t.setDaemon(true);
        t.start();
        try { t.join(6000); } catch (InterruptedException ignored) {}
        Log.i(TAG, "lite reboot: exit=" + code[0] + (t.isAlive() ? " (timeout)" : ""));
        return code[0] == 0;
    }

    /** 云端 device_reboot 工具：先回一句，几秒后再重启，让 TTS 确认语有机会播完。 */
    String rebootSoon() {
        new Thread(new Runnable() {
            @Override public void run() {
                try { Thread.sleep(3500); } catch (InterruptedException ignored) {}
                boolean ok = rebootDevice();
                Log.i(TAG, "lite reboot soon: ok=" + ok);
            }
        }, "xz-reboot-soon").start();
        return "好的，大约三秒后重启天猫精灵设备，重启期间会断网一小会儿。";
    }

    // ------------------------------------------------------------ 工具实现：音量 / 时间

    String volumeAction(String action, int value) {
        final int stream = AudioManager.STREAM_ALARM;
        int max = Math.max(1, am.getStreamMaxVolume(stream));
        int cur = am.getStreamVolume(stream);
        boolean muted = false;
        try { muted = am.isStreamMute(stream); } catch (Exception ignored) {}
        try {
            if ("up".equals(action)) {
                int step = Math.max(1, max / 10);
                cur = Math.min(max, cur + step);
                am.setStreamVolume(stream, cur, 0);
                saveAlarmVol(cur);
            } else if ("down".equals(action)) {
                int step = Math.max(1, max / 10);
                cur = Math.max(0, cur - step);
                am.setStreamVolume(stream, cur, 0);
                saveAlarmVol(cur);
            } else if ("set".equals(action)) {
                if (value < 0) return "要把音量调到多少？请给一个 0 到 100 的数字。";
                if (value > 100) value = 100;
                cur = Math.max(0, Math.min(max, Math.round(value * max / 100f)));
                am.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, 0);
                am.setStreamVolume(stream, cur, 0);
                saveAlarmVol(cur);
                muted = false;
            } else if ("mute".equals(action)) {
                am.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, 0);
                return "已静音。";
            } else if ("unmute".equals(action)) {
                am.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, 0);
                return "已取消静音，当前音量约 " + Math.round(cur * 100f / max) + "%。";
            } else if ("get".equals(action)) {
                // 只查询
            } else {
                return "不支持的音量操作：" + action + "，支持 up / down / set / mute / unmute / get。";
            }
        } catch (Exception e) {
            Log.w(TAG, "lite volume fail: " + e);
            return "调音量失败：" + e.getMessage();
        }
        if (muted) return "当前处于静音状态，音量约 " + Math.round(cur * 100f / max) + "%。需要取消静音请说取消静音。";
        return "当前音量 " + Math.round(cur * 100f / max) + "%（" + cur + "/" + max + "）。";
    }

    private void saveAlarmVol(int v) {
        try { sp.edit().putString("alarm_volume", String.valueOf(v)).apply(); } catch (Exception ignored) {}
    }

    String timeNowText() {
        Calendar c = Calendar.getInstance();
        String[] wd = {"日", "一", "二", "三", "四", "五", "六"};
        int h = c.get(Calendar.HOUR_OF_DAY);
        int mi = c.get(Calendar.MINUTE);
        return "现在是" + c.get(Calendar.YEAR) + "年" + (c.get(Calendar.MONTH) + 1) + "月"
                + c.get(Calendar.DAY_OF_MONTH) + "日，星期" + wd[c.get(Calendar.DAY_OF_WEEK) - 1]
                + "，" + h + "点" + (mi < 10 ? "0" + mi : String.valueOf(mi)) + "分。";
    }

    // ------------------------------------------------------------ 联网搜索（Tavily，本地 MCP 工具）

    /**
     * 用 Tavily Search API 联网搜索，返回给云端 LLM 总结给用户听的结果文本。
     * 配置：xz.xml 的 tavily_key（adb: --es xz_tavily_key tvly-xxx 写入，不进 git）。
     * 相比控制台自带「联网搜索」（50 次/月），本地直连 Tavily 不限次、结果更适合查项目/技术资料。
     */
    String webSearch(String query, int maxResults) {
        String q = query == null ? "" : query.trim();
        if (q.length() == 0) return "没说要搜索什么内容，请再问一下用户想搜什么。";
        String key = cfg("tavily_key", "").trim();
        if (key.length() == 0) return "还没配置联网搜索的密钥（Tavily API Key），现在没法联网搜索。";
        int n = maxResults <= 0 ? 5 : Math.min(maxResults, 8);
        HttpURLConnection c = null;
        long t0 = System.currentTimeMillis();
        try {
            JSONObject body = new JSONObject();
            body.put("query", q);
            body.put("search_depth", "basic");
            body.put("max_results", n);
            body.put("include_answer", true);
            byte[] payload = body.toString().getBytes("UTF-8");
            c = (HttpURLConnection) new URL("https://api.tavily.com/search").openConnection();
            c.setConnectTimeout(4000);
            c.setReadTimeout(12000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            c.setRequestProperty("Authorization", "Bearer " + key);
            OutputStream os = c.getOutputStream();
            os.write(payload);
            os.flush();
            os.close();
            int code = c.getResponseCode();
            InputStream is = code == 200 ? c.getInputStream() : c.getErrorStream();
            String text = readAllText(is);
            if (code != 200) {
                Log.w(TAG, "lite tavily http=" + code + " " + cut(text, 200));
                return "联网搜索失败（HTTP " + code + "）：" + cut(text, 200);
            }
            JSONObject j = new JSONObject(text);
            JSONArray arr = j.optJSONArray("results");
            StringBuilder sb = new StringBuilder();
            sb.append("联网搜索「").append(q).append("」的结果：");
            String ans = j.optString("answer", "").trim();
            if (ans.length() > 0) sb.append("\n综合回答：").append(cut(ans, 420));
            int cnt = 0;
            if (arr != null) {
                for (int i = 0; i < arr.length() && cnt < n; i++) {
                    JSONObject r = arr.optJSONObject(i);
                    if (r == null) continue;
                    String title = r.optString("title", "").trim();
                    String url = r.optString("url", "").trim();
                    String cont = r.optString("content", "").replace('\n', ' ').replace('\r', ' ').trim();
                    if (title.length() == 0 && cont.length() == 0) continue;
                    cnt++;
                    sb.append("\n").append(cnt).append(". ").append(cut(title, 80));
                    if (url.length() > 0) sb.append("\n   来源：").append(cut(url, 160));
                    if (cont.length() > 0) sb.append("\n   摘要：").append(cut(cont, 200));
                }
            }
            if (cnt == 0 && ans.length() == 0) return "没搜到「" + q + "」相关的网页结果。";
            sb.append("\n（共 ").append(cnt).append(" 条网页结果。请用粤语口语简短总结给用户，不要念出链接）");
            Log.i(TAG, "lite tavily search ok q=" + q + " n=" + cnt + " " + (System.currentTimeMillis() - t0) + "ms");
            return sb.toString();
        } catch (Exception e) {
            Log.w(TAG, "lite tavily search err: " + e);
            return "联网搜索出错：" + e.getMessage();
        } finally {
            if (c != null) { try { c.disconnect(); } catch (Exception ignored) {} }
        }
    }

    private static String readAllText(InputStream is) throws Exception {
        if (is == null) return "";
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
        try { is.close(); } catch (Exception ignored) {}
        return new String(bos.toByteArray(), "UTF-8");
    }

    private static String cut(String s, int max) {
        if (s == null) return "";
        s = s.trim();
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    // ------------------------------------------------------------ 给界面/调试用

    String statusLine() {
        XiaozhiBridge b = xz;
        StringBuilder sb = new StringBuilder();
        sb.append("语音：").append(b == null ? "未启动" : XiaozhiBridge.stateName(b.state)
                + (b.enabled ? "" : "（已禁用）"));
        if (b != null && b.wakeWord != null) sb.append("  唤醒词：").append(b.wakeWord);
        sb.append("\n音乐：").append(music == null ? "无" : music.stateText()
                + "  token=" + music.tokenState());
        if (b != null) sb.append("  连续对话：").append("1".equals(cfg("xz_continue", "1")) ? "开" : "关");
        if (b != null && b.lastStt != null && b.lastStt.length() > 0) sb.append("\n上次听到：").append(b.lastStt);
        if (b != null && b.lastReply != null && b.lastReply.length() > 0) sb.append("\n上次回答：").append(b.lastReply);
        return sb.toString();
    }
}
