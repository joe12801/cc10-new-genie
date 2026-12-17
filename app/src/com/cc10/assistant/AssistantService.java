package com.cc10.assistant;

import android.app.*;
import android.content.*;
import android.media.*;
import android.os.*;
import android.util.Log;
import android.view.KeyEvent;
import org.json.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

public class AssistantService extends Service {
    static final String TAG = "CC10Assistant";
    static final int STREAM_TTS = 9;
    AudioManager am;
    ExecutorService exec = Executors.newSingleThreadExecutor();
    JSONObject cfg = new JSONObject();
    MediaPlayer mp;
    MusicPlayer music;
    LiveTv live;
    /** 小智语音桥：本地 sherpa 唤醒 + 小智云协议（可为 null，初始化失败不影响旧功能） */
    volatile XiaozhiBridge xz;
    /** 供 TvActivity 复用的单例引用（界面与语音共用同一份频道列表） */
    static volatile LiveTv liveRef;
    android.media.SoundPool wakePool;
    int wakeSoundId;
    volatile boolean wakeReady = false;
    volatile boolean wakeAcked = false;
    volatile long wakeAckTime = 0;
    static final long WAKE_ACK_TIMEOUT_MS = 15000L;
    /** 「再见」之后的静默截止时间戳；0 表示没在静默 */
    volatile long sleepUntil = 0;
    /** 静默期内最近一次唤醒的时间，用于「连喊两声」快速恢复 */
    volatile long sleepWakeAt = 0;
    /** 最近一次检测到唤醒词的时刻，用于给「静默期刚喊完唤醒词」留一个处理宽限窗口 */
    volatile long wakeSeenAt = 0;
    volatile boolean audioApplied = false;
    volatile long cfgMtime = -1;

    // ---- 官方技能答复（复用天猫精灵云端能力）----
    /** 等待官方答复时非空；收到 Speak 文本后写入 */
    volatile String officialReply = null;
    /** 最近处理过的 commandId，防止同一条答复重复播报 */
    volatile String lastCommandId = "";
    volatile String lastOfficialText = "";
    /** 是否正在等待官方答复（只有 true 时收到的 Speak 文本才算答复） */
    volatile boolean awaitingOfficial = false;
    /** 本轮查询开始时间：仅用于日志排查 */
    volatile long queryStartTime = 0;
    /** 轮次序号：每次 ASR 递增，用于判定答复是否属于当前轮 */
    volatile int querySeq = 0;
    static final long OFFICIAL_WAIT_MS = 8000L;
    /** 命中这些词的查询优先交给天猫精灵官方处理 */
    static final String[] OFFICIAL_KEYS = {
            "天气", "气温", "下雨", "下雪", "几度", "空气质量", "雾霾", "台风",
            "限行", "股票", "股价", "汇率", "几点", "日期", "农历",
            "百科", "是谁", "什么是", "多少度"
    };
    JSONArray chatHistory = new JSONArray();
    long lastChatTime = 0;

    public void onCreate() {
        super.onCreate();
        am = (AudioManager) getSystemService(AUDIO_SERVICE);
        loadConfig();
        try { cfgMtime = new File(getFilesDir(), "config.json").lastModified(); } catch (Exception ignored) {}
        startForeground(1, buildNotification("喊天猫精灵+问题即可对话"));
        applyAudio();
        music = new MusicPlayer(am, cfg("music_url", "http://192.168.2.221:2233"), cfg("music_token", ""));
        live = new LiveTv(am, cfg("tv_playlist", "http://192.168.2.221:8899/m3u"));
        live.setContext(this);
        live.setFallback(cfg("tv_playlist_fallback", "http://192.168.2.221:8899/m3u"));
        liveRef = live;
        Thread lt = new Thread(new Runnable() { public void run() {
            try { live.load(); } catch (Exception e) { Log.e(TAG, "live preload", e); }
        }});
        lt.setDaemon(true);
        lt.start();
        wakePool = new android.media.SoundPool(2, AudioManager.STREAM_ALARM, 0);
        wakePool.setOnLoadCompleteListener(new android.media.SoundPool.OnLoadCompleteListener() {
            public void onLoadComplete(android.media.SoundPool sp, int sampleId, int status) { wakeReady = (status == 0); }
        });
        wakeSoundId = wakePool.load(getFilesDir() + "/wake.wav", 1);
        ensureRootQuiet();
        startLogcatReader();
        startMuteLoop();
        startHomeGuard();
        try {
            xz = new XiaozhiBridge(this);
            xz.start();
        } catch (Throwable e) {
            Log.e(TAG, "xz init failed", e);
        }
        /*
         * 不再启动音量键监听。
         *
         * 它靠 `su -c cat /dev/input/event0` 读取 pmic 按键，可 App 进程里的
         * su 基本不通（实测 27~121ms 就 EOF 退出），于是每 5 秒重启一次
         * Magisk su —— 每次是一个 app_process，实测单个 127% CPU。两个设备
         * 两个线程，开机几分钟就能把 4 核 MT8167 压到 loadavg 4+，连
         * adb shell 都进不去，用户看到的就是「网盘卡死」。
         * 白名单修好之后系统音量本身就是通的，音量键交给系统即可。
         */
        // startVolumeKeys();
    }

    // ---------------------------------------------------------------- 桌面守卫
    //
    // 这台天猫精灵 CC10 的固件把 HOME 键、开机首屏都写死成精灵桌面
    // （com.alibaba.ailabs.genie.children/...AdultHomeActivity），系统设置里的
    // 「默认桌面」对它无效，`pm disable` 也被砍掉了。所以用守卫的方式：
    // 精灵桌面一起动，我们立刻把当贝桌面拉到前台。关掉：config.json 里 home_guard=0。

    static final String HOME_PKG = "com.dangbei1.tvlauncher";
    static final String HOME_ACT = "com.dangbei.launcher.ui.main.MainActivity";
    static final String GENIE_HOME_PKG = "com.alibaba.ailabs.genie.children";
    volatile long lastHomeGuard = 0;

    void startHomeGuard() {
        // 开机时精灵桌面先于我们起来，logcat 里那条 START 多半赶不上，
        // 所以开机后头 40 秒内再查几次前台：还停在精灵桌面就拉回来。
        Thread t = new Thread(new Runnable() { public void run() {
            int[] waits = {6000, 8000, 10000, 16000};
            for (int w : waits) {
                try { Thread.sleep(w); } catch (Exception ignored) { return; }
                if (!"1".equals(cfg("home_guard", "1"))) return;
                fgAt = 0;                       // 绕过缓存，拿最新前台
                if (foregroundPkg().startsWith(GENIE_HOME_PKG)) bringDangbeiHome(true);
            }
        }});
        t.setDaemon(true);
        t.start();
    }

    void bringDangbeiHome() { bringDangbeiHome(false); }

    void bringDangbeiHome(boolean force) {
        if (!"1".equals(cfg("home_guard", "1"))) return;
        long now = System.currentTimeMillis();
        // 精灵桌面自己会连着 start 好几次（onNewIntent 也算），3 秒内只处理一次
        if (!force && now - lastHomeGuard < 3000) return;
        lastHomeGuard = now;
        // 精灵框架会连着启动它的桌面两次，而且冷启动要 1~2 秒才画出来，会盖过我们
        // 第一次拉起：1.2 秒后再压一次（当贝已在前台时是空操作）
        new Thread(new Runnable() { public void run() {
            launchHome();
            try { Thread.sleep(1200); } catch (Exception ignored) { return; }
            launchHome();
        }}).start();
    }

    void launchHome() {
        /*
         * 普通 App 发起的启动，在按 HOME 后的 5 秒内会被固件压住不处理（防桌面劫持），
         * 等 5 秒窗口过了才执行 —— 用户就盯着精灵桌面 5 秒。
         * root / shell 身份发起的 `am start` 不受这个限制，实测 0.3 秒就切过来，
         * 所以走 su；su 不可用时退回 startActivity（至少 5 秒后也能回来）。
         */
        try {
            java.lang.Process p = Runtime.getRuntime().exec(new String[]{"su", "-c",
                    "am start -n " + HOME_PKG + "/" + HOME_ACT});
            // 吞掉输出，免得管道满了把 am 卡住；顺便把返回码记下来
            java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
            java.io.InputStream in = p.getInputStream();
            byte[] b = new byte[512];
            long deadline = System.currentTimeMillis() + 3000;
            int n;
            while (System.currentTimeMillis() < deadline && (n = in.read(b)) > 0) buf.write(b, 0, n);
            int rc = -1;
            while (System.currentTimeMillis() < deadline) {
                try { rc = p.exitValue(); break; } catch (IllegalThreadStateException running) {}
                try { Thread.sleep(50); } catch (Exception ignored) {}
            }
            String out = new String(buf.toByteArray()).trim();
            if (rc == 0) {
                Log.i(TAG, "home guard -> dangbei (su)");
                return;
            }
            try {
                java.io.InputStream er = p.getErrorStream();
                while ((n = er.read(b)) > 0) buf.write(b, 0, n);
            } catch (Exception ignored) {}
            Log.w(TAG, "home guard su rc=" + rc + " out=" + new String(buf.toByteArray()).trim());
        } catch (Exception e) {
            Log.w(TAG, "home guard su fail", e);
        }
        try {
            // 只用显式组件 + NEW_TASK，不加 HOME 类别：带 HOME 类别的启动会被系统
            // 路由进「桌面栈」（里面是精灵桌面的任务），等于替精灵桌面重新压栈。
            Intent i = new Intent(Intent.ACTION_MAIN);
            i.setClassName(HOME_PKG, HOME_ACT);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            Log.i(TAG, "home guard -> dangbei");
        } catch (Exception e) {
            Log.w(TAG, "home guard fail", e);
        }
    }

    void playWake() {
        if (wakeReady) { try { wakePool.play(wakeSoundId, 1.0f, 1.0f, 1, 0, 1.0f); } catch (Exception ignored) {} }
    }

    /** 调试用：延迟 delayMs 后用喇叭（闹钟流，临时 70 档）播一段 16k 单声道 s16le PCM 文件。 */
    void playPcmTest(final String p, final long delayMs, final String tag) {
        new Thread(new Runnable() { public void run() {
            try {
                Thread.sleep(delayMs);
                int testVol = Math.min(70, am.getStreamMaxVolume(AudioManager.STREAM_ALARM));
                try { am.setStreamVolume(AudioManager.STREAM_ALARM, testVol, 0); } catch (Exception ignored) {}
                java.io.FileInputStream in = new java.io.FileInputStream(p);
                byte[] buf = new byte[3200];
                android.media.AudioTrack tr = new android.media.AudioTrack(
                        android.media.AudioManager.STREAM_ALARM, 16000,
                        android.media.AudioFormat.CHANNEL_OUT_MONO,
                        android.media.AudioFormat.ENCODING_PCM_16BIT,
                        6400, android.media.AudioTrack.MODE_STREAM);
                tr.play();
                int k;
                while ((k = in.read(buf)) > 0) tr.write(buf, 0, k);
                in.close();
                try { Thread.sleep(600); } catch (Exception ignored) {}
                tr.stop();
                tr.release();
                try { am.setStreamVolume(AudioManager.STREAM_ALARM, alarmVol, 0); } catch (Exception ignored) {}
                Log.i(TAG, tag + " played");
            } catch (Throwable t) {
                Log.w(TAG, tag + " err: " + t);
            }
        }}, "xz-play-test").start();
    }

    /**
     * 2026-12-01 实测修正：setStreamVolume(stream, 0, 0) 并 **不会** 给该流打 Muted 标记。
     *
     *   STREAM_TTS index=0 时 dumpsys 输出仍是 "Muted: false"，
     *   只有 setStreamMute()/ADJUST_MUTE 才会把标记置 true。
     *
     * 所以这里直接落到 0 —— 精灵播报真正无声，且 AudioManager.isStreamMute() == false，
     * 不会踩「设备禁止唤醒」。助手自己的回复走 STREAM_ALARM（音量默认 30），完全不受影响。
     */
    static int SILENT_VOL = 0;

    /**
     * 我们自己那组音频（回复 TTS / 音乐 / 电视）统一走 STREAM_ALARM，音量独立于精灵那组。
     * 硬件音量键改的是 STREAM_MUSIC（后台播放时没有 Activity 抢占），而那条流被我们压成 0，
     * 所以实体键对我们是无效的 —— 音量只能靠语音调，这里把值持久化到 config.json 的 alarm_volume。
     * 默认 30（用户 2026-12-03：以前 80 太响，和视频音量 19 一比明显吵）。
     * 注意：这是「没有存过值」时的默认，config.json 里已有 alarm_volume 的以存值为准。
     */
    static int alarmVol = 30;
    /**
     * 媒体流解锁截止时间。
     * 电影走 nPlayer 时用的是 STREAM_MUSIC，这条流平时被压成 0 封精灵，
     * 所以看片期间要临时放开，否则就是「有画面没声音」。
     * 定成 static：TvActivity 把播放交棒给 nPlayer 后自己没有引用，
     * 需要静态地把窗口续上。
     */
    static     volatile long musicUnlockUntil = 0;
    /**
     * 夸克 App 播放窗口。
     *
     * 这条链路是电视上的夸克网盘 App 自己解码出声，声音在**别人的进程**里；
     * 我们的静音循环如果照常把 MUSIC/TTS 压到 0，App 也会跟着没声（实测）。
     * 所以给一段时间无条件解锁，再用 isMusicActive 兜住「用户提前退出 App」的情况。
     */
    static     volatile long quarkAppUntil = 0;
    static     volatile long quarkAppGrace = 0;
    /** 最近一次听到系统有音乐在响。暂停后还要能接住「继续」，所以留 5 分钟 */
    static     volatile long quarkAppSeen = 0;
    /**
     * 百度网盘正在放的那部：片名 + 真实集号（电影 = 0）+ 有效期。
     * 「下一集 / 上一集」要靠它：网盘里每次只转存了当前这一集，换集必须让
     * 服务端再转一集、再点开，和第一次点播是同一条流程。
     */
    static     volatile String bdAppTitle = "";
    static     volatile int    bdAppNo = 0;
    static     volatile long   bdAppUntil = 0;

    /** 正在听的有声书：书名 + 这段时间内「下一集/快进」都算它的控制词 */
    static     volatile String audioBook = "";
    static     volatile long   audioBookUntil = 0;
    /** 进度上报线程的序号，换书就作废上一条 */
    volatile int audioSeq = 0;

    /**
     * 视频类 App 白名单：在这些 App 里看片，声音必须放开。
     *
     * 背景：这台机器上 Android 的音量对扬声器是**死的** —— setStreamVolume
     * 返回成功，但 settings 里 volume_music_speaker 永远读回 0，按音量键也只会
     * 把索引往下推。真正决定出声的是混音器上的功放增益：
     *     Audio Amp Playback Volume   0..7   （0 = 没声音）
     * 所以白名单里的 App：
     *   1) 静音循环不再压 MUSIC/TTS（压着就是「有画面没声音」）
     *   2) 音量键直接推功放档位（见 onVolumeKey）
     * 其它场景照旧静音，精灵的播报不会漏出来。
     */
    static final String[] VOL_WHITELIST = {
            "com.baidu.netdisk.tv",                  // 百度网盘 TV
            "com.baidu.netdisk",
            "com.hongguotv.nativeapp",               // 红果短剧 TV（以前漏了，4 分钟后会误静音）
            "com.wang.ssts",                         // 随身听书（听书时静音循环不能压它的音量）
            "com.qiyi.video.tv", "com.qiyi.video",   // 爱奇艺
            "com.tcent.tmsvideo", "com.ktcp.video",  // 腾讯视频
            "com.youku.tv", "com.tudou.tv",          // 优酷
            "com.hunantv.imgo.tv",                   // 芒果 TV
            "tv.danmaku.bili", "com.bilibili.tv",    // B 站
            "com.mxtech.videoplayer.ad",             // MX Player
            "org.xbmc.kodi",
            "com.cc10.assistant",                    // 我们自己的播放器
    };

    /*
     * 只要在前台就放开音量的 App（不再要求「证明它确实在播」）。
     *
     * 门槛在于这台机器根本没法便宜地证明：随身听书（ssts）用 media3 ExoPlayer 播放，
     * 实测 `dumpsys audio` 的 players 列表是空的（AudioService 不认这个 player），
     * 所以 isMusicActive() 恒 false；退到 dumpsys media_session 那条路又要 fork su，
     * 而 Magisk 的 su 从 App 进程调用时灵时不灵（见 foregroundPkg 的注释）。
     * 两条路都断，白名单永远 false → 静音循环每 120ms 把 MUSIC/TTS 压回 0 →
     * 用户看到的就是「听书没声音，按音量键还自己跳回去」。
     *
     * 所以这类「用户点开就是为了听」的 App，判定只认前台。代价是如果精灵在这期间
     * 自己播报，声音会漏出来；比起听不了书，这个代价可以接受，而且开 App 那条链
     * 上 watchGenieMusic 本来就会掐精灵的音乐。
     */
    static final String[] AUDIO_FG_UNLOCK = {
            "com.wang.ssts",                         // 随身听书
    };
    static final String AMP_CTL = "Audio Amp Playback Volume";    static final int AMP_MAX = 7;
    /** 功放当前档位；-1 = 还没从混音器读过 */
    static volatile int ampVol = -1;
    static volatile long fgAt = 0;
    static volatile String fgPkg = "";
    /** 听书类 App 最近在前台/在播的时间窗（10 分钟），窗内才去查后台会话 */
    static volatile long audioAppHotUntil = 0;
    /** 热点之外的兜底探测时刻（60 秒一次） */
    static volatile long audioProbeAt = 0;

    /*
     * 「白名单 App 正在播放」的判定与缓存。
     *
     * 这个 App 没有 BIND_NOTIFICATION_LISTENER 权限，拿不到 MediaSession 的
     * 系统回调，只能用 root 读 `dumpsys media_session`。而静音循环 120ms 一跳，
     * 每跳都 fork 一次 su 会把 MT8167 拖垮，所以结果缓存 2 秒：
     * 播放状态的变化（暂停/换集）最多慢 2 秒被看见，可以接受。
     */
    static volatile long mediaAt = 0;
    static volatile boolean mediaPlaying = false;
    /** 缓存是给哪个包算的：换包必须重算，否则会拿红果的结果去判听书 */
    static volatile String mediaPkg = "";

    boolean mediaPlaying(String pkg) {
        long now = System.currentTimeMillis();
        if (now - mediaAt < 2000 && pkg != null && pkg.equals(mediaPkg)) return mediaPlaying;
        mediaAt = now;
        mediaPkg = pkg == null ? "" : pkg;
        mediaPlaying = false;
        try {
            String out = sh("dumpsys media_session");
            if (out != null && out.length() > 0) {
                // 只取这个包自己的会话段落：state=3 是 PLAYING（6/7/8 缓冲/快进也算在播）
                String[] lines = out.split("\n");
                boolean inPkg = false;
                for (String l : lines) {
                    if (l.contains("package=")) inPkg = l.contains("package=" + pkg);
                    else if (l.contains("Media button session is")) inPkg = l.contains(pkg);
                    if (inPkg && l.contains("state=PlaybackState")) {
                        java.util.regex.Matcher m = java.util.regex.Pattern
                                .compile("state=(\\d+)").matcher(l);
                        if (m.find()) {
                            int st = Integer.parseInt(m.group(1));
                            if (st == 3 || st == 6 || st == 7 || st == 8) mediaPlaying = true;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return mediaPlaying;
    }

    /** 前台包名。4 秒缓存：静音循环跑得很勤，每次都 dump 会把这颗 MT8167 拖慢 */    String foregroundPkg() {
        long now = System.currentTimeMillis();
        if (now - fgAt < 3000) return fgPkg;
        fgAt = now;
        /*
         * 优先用 UsageStatsManager，不再靠 su 跑 dumpsys。
         *
         * 这台机器的 su 是 Magisk 25.2，从 App 进程调用**时灵时不灵**：实测
         * 一次调用 27~121ms 就异常退出（EOFException），偶尔才成功。原来靠
         * `su -c dumpsys activity` 取前台包名，su 一失败就返回空字符串，
         * 白名单判断随之失效 —— 于是静音循环把 STREAM_MUSIC 死死压在 0，
         * 表现就是「看片没声音，按音量键还自己跳回去」。
         * UsageStats 只要 appops 里给一次 get_usage_stats 就行，不需要 root。
         */
        fgPkg = "";
        try {
            android.app.usage.UsageStatsManager usm =
                    (android.app.usage.UsageStatsManager) getSystemService(Context.USAGE_STATS_SERVICE);
            if (usm != null) {
                java.util.List<android.app.usage.UsageStats> st =
                        usm.queryUsageStats(android.app.usage.UsageStatsManager.INTERVAL_BEST,
                                now - 300000, now);
                long best = 0;
                if (st != null) {
                    for (android.app.usage.UsageStats s : st) {
                        if (s.getLastTimeUsed() > best) {
                            best = s.getLastTimeUsed();
                            fgPkg = s.getPackageName();
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        // 兜底：usage 统计偶尔滞后，su 万一这次好使就补上
        if (fgPkg.length() == 0) {
            String out = sh("dumpsys activity activities | grep -m1 mResumedActivity");
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("([A-Za-z0-9_.]+)/[A-Za-z0-9_.]+").matcher(out);
            if (m.find()) fgPkg = m.group(1);
        }
        return fgPkg;
    }

    /**
     * pkg 最近一次「切到前台」的时间戳，0 = 没记录。
     *
     * 跟 foregroundPkg 用同一份 UsageStats，不需要 root、不用 dump。
     * 用来回答「它到底开起来过没有」——只查当前前台会被抢屏的 App 骗。
     */
    long lastForegroundAt(String pkg) {
        try {
            android.app.usage.UsageStatsManager usm =
                    (android.app.usage.UsageStatsManager) getSystemService(Context.USAGE_STATS_SERVICE);
            if (usm == null) return 0;
            long now = System.currentTimeMillis();
            java.util.List<android.app.usage.UsageStats> st =
                    usm.queryUsageStats(android.app.usage.UsageStatsManager.INTERVAL_BEST,
                            now - 120000, now);
            if (st == null) return 0;
            long best = 0;
            for (android.app.usage.UsageStats s : st) {
                if (pkg.equals(s.getPackageName()) && s.getLastTimeUsed() > best) {
                    best = s.getLastTimeUsed();
                }
            }
            return best;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /** 当前是不是在白名单 App 里看片 */
    boolean inVolumeWhitelist() {
        String p = foregroundPkg();
        if (p == null) p = "";
        boolean white = false;
        for (String w : VOL_WHITELIST) {
            if (p.equals(w) || p.startsWith(w)) { white = true; break; }
        }
        if (!white) {
            /*
             * 按 HOME 退到桌面还在听（2026-12-04 实测：听书时按 HOME 逛桌面，
             * STREAM_MUSIC 被静音循环压成 0，书就听不见了）。听书这类 App 只要
             * 会话还是 state=3 就放开，不看前台。视频类仍要求在前台 —— 它们
             * 退到后台本来就会自己暂停，放开只会漏精灵的声音。
             *
             * 只在「刚听过的 10 分钟」里查：正常待机（桌面 / 精灵首页）一次 su 都不 fork，
             * 这颗 MT8167 经不起每 2 秒起一个 root shell。
             */
            if (System.currentTimeMillis() >= audioAppHotUntil) {
                // 热点过期（听了超过 10 分钟 / 服务刚重启）：每 60 秒探一次，
                // 探到在播就续 10 分钟，别让「重启后已经播很久」一直静音
                long now2 = System.currentTimeMillis();
                if (now2 - audioProbeAt < 60000) return false;
                audioProbeAt = now2;
            }
            for (String w : AUDIO_FG_UNLOCK) {
                if (mediaPlaying(w)) {
                    audioAppHotUntil = System.currentTimeMillis() + 600000;
                    return true;
                }
            }
            return false;
        }
        for (String w : AUDIO_FG_UNLOCK) {
            if (p.equals(w) || p.startsWith(w)) {
                audioAppHotUntil = System.currentTimeMillis() + 600000;   // 10 分钟热点
                return true;
            }
        }
        /*
         * 2026-12-03 用户：「红果的声音还是不行，手动加音量就马上静音」。
         *
         * 根因：这里原来第一行是 `if (!am.isMusicActive()) return false;`。
         * 红果 TV 是 Flutter 播放器，AudioManager.isMusicActive() 在它身上**恒为 false**
         * （日志实测：红果在播、media_session state=3，而 mute tick 一直 unlock=false，
         * fg 明明是 com.hongguotv.nativeapp）。于是白名单形同虚设，静音循环每 120ms
         * 把 MUSIC/TTS 压回 0；用户手动调上来的音量立刻被打回去，听起来就是「一调就静音」。
         *
         * 现在改成「前台是白名单 App + 它确实在播」：先看 isMusicActive（对普通播放器
         * 够用、也最便宜），不成立再看 MediaSession 的 PlaybackState（红果这类靠它）。
         * 判断只看前台 App 自己的会话，避免把别处的声音当成本 App 在播。
         */
        if (am.isMusicActive()) return true;
        return mediaPlaying(p);
    }

    /** 读功放档位（0..7）。读不到就当 5，总比当 0 好 —— 0 是真静音。 */
    int ampGet() {
        if (ampVol >= 0) return ampVol;
        String out = sh("tinymix | grep '" + AMP_CTL + "'");
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile(AMP_CTL + "\\s+(\\d+)").matcher(out);
        ampVol = m.find() ? Integer.parseInt(m.group(1)) : 5;
        return ampVol;
    }

    void ampSet(int v) {
        v = Math.max(0, Math.min(AMP_MAX, v));
        ampVol = v;
        sh("tinymix '" + AMP_CTL + "' " + v + " " + v);
        Log.i(TAG, "amp " + v + "/" + AMP_MAX);
    }
    volatile long lastUnlockLog = 0;
    /** 解锁期间最后一次写音量的时间（读回来的值不可信，只能限频重写） */
    volatile long lastUnlockApply = 0;
    /** 最近一句话与时间：官方抢播优酷时用它「截胡」，改由我们自己的源播放 */
    volatile String lastQuery = "";
    volatile long lastQueryAt = 0;
    /** 最近一次跑我们自己的点播流程的时间，用于避免官方抢播触发重复搜索 */
    volatile long movieFlowAt = 0;
    /** 抢播计数：抢播时自增，正在跑的那一轮对话发现变了就不再念大模型的答复 */
    volatile int handleAbort = 0;
    /** 官方影视应用的拦截去重时间戳 */
    volatile long lastVideoBlockAt = 0;
    /** 音量范围 3~100：下限用 3，夜里想听个响用（10 在音箱上仍偏大） */
    static final int VOL_MIN = 3;
    static final int VOL_MAX = 100;

    /** 这几条流必须保持非静音状态，否则精灵会判定设备静音 */
    static final int[] KEEP_UNMUTED = {
            AudioManager.STREAM_MUSIC,
            AudioManager.STREAM_SYSTEM,
            AudioManager.STREAM_NOTIFICATION,
            AudioManager.STREAM_RING,
            STREAM_TTS
    };

    /** 清除历史遗留的 Muted 标记（之前用音量 0 静音留下的后遗症） */
    void clearMuteFlags() {
        for (int s = 0; s <= 10; s++) {
            try { am.setStreamMute(s, false); } catch (Exception ignored) {}
        }
    }

    /**
     * 把所有该压的流设成 1。
     * 只在音量确实被改动时才写回，避免每 3 秒刷一次音频日志把关键日志淹没。
     * setStreamMute 已废弃且调用会刷 W 级日志，因此只在首次启动时清一次，
     * 之后靠「音量不为 0」来保证 Muted 标记不会被重新置上。
     */
    /**
     * 按下音量键后的一小段窗口：让 MUSIC 停在真实音量上，
     * 这样系统那个音量条显示的是 30 而不是被我们压成的 0。
     * 窗口一过（900ms）照旧压回静音，精灵的播报照样漏不出来。
     */
    static volatile long volKeyGraceUntil = 0;
    /** 已经把这组流放开过（只在 锁→解锁 的那一次写音量，之后放手让用户调） */
    static volatile boolean soundUnlocked = false;

    /**
     * 视频期间的音量（0..100，系统音量条上显示的就是这个数）。
     *
     * 以前跟着 alarmVol（90）走：一播视频音量条就跳到 90，用户 2026-12-03：
     * 「现在音量还是百分之百」，而官方音箱默认是 30。所以默认 30 和官方对齐；
     * 播放中手动调过（播放器自己的音量 / 音量键 / 语音大小声）的值记到
     * video_volume，下次点播沿用（见 rememberVideoVol）。功放档位由服务端固定 30%。
     */
    int videoVol() {
        try { return Math.max(0, Math.min(100, Integer.parseInt(cfg("video_volume", "30")))); }
        catch (Exception ignored) { return 30; }
    }
    /** 解锁时写进 MUSIC 的值；之后音量条只要不等于它就是用户改的 */
    static volatile int videoVolWritten = -1;

    /** 播放中音量条被改过：记下来，下次点播沿用 */
    static volatile long lastVideoVolSaveAt = 0;

    /*
     * 只在「刚按过音量键 / 刚说完大小声」之后的一小段窗口里记录，并且 1 秒最多记一次。
     *
     * 2026-12-03 实测：红果播放时 REMEMBER 在 120ms 的静音循环里被反复调用，
     * 而 Flutter 播放器自己也在改 STREAM_MUSIC（日志里 video volume 在 13/19/25/31
     * 之间来回跳），结果每次读到的值都不一样，配置被不停覆盖、音量听起来忽大忽小。
     * 属于「用户的意图」只有按键/语音那一下，其余时间看到的波动都是 App 内部在动。
     */
    void rememberVideoVol() {
        long now = System.currentTimeMillis();
        if (now > volKeyGraceUntil + 2000) return;      // 不在用户操作窗口内，忽略 App 自己的抖动
        if (now - lastVideoVolSaveAt < 1000) return;
        try {
            int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            if (cur > 0 && cur != videoVol()) {
                lastVideoVolSaveAt = now;
                videoVolWritten = cur;
                saveCfg("video_volume", String.valueOf(cur));
                Log.i(TAG, "video volume -> " + cur);
            }
        } catch (Exception ignored) {}
    }

    void silenceStreams() {
        /*
         * 解锁条件从「4 小时定时窗口」收紧到「真的在看片」：
         * 之前每次点电影都无条件放开 4 小时，片看完 / 没搜到 / 直接退出后
         * 精灵那组音频流仍然是正常音量，官方播报就全漏出来了。
         * 现在只有三种情况解锁：
         *   1) 点播流程刚启动的短暂窗口（搜索、起播这几秒）
         *   2) 我们自己的全屏播放器正停在电影模式
         *   3) 夸克 App 正在放（声音不在我们进程里，压了就是静音）
         * nPlayer 接管时会单独续一个窗口（见 TvActivity.fallbackToNPlayer）。
         */
        long now = System.currentTimeMillis();
        boolean active = am.isMusicActive();
        if (active) quarkAppSeen = now;
        boolean inQuarkApp = now < quarkAppUntil && (now < quarkAppGrace || active);
        if (inQuarkApp) quarkAppGrace = now + 15000;   // 片头缓冲完就不用再看 grace
        boolean inVideoApp = inVolumeWhitelist();
        boolean unlockMusic = now < musicUnlockUntil
                || TvActivity.isMoviePlaying() || inQuarkApp || inVideoApp;
        if (now - lastUnlockLog > 5000) {
            lastUnlockLog = now;
            Log.w(TAG, "mute tick unlock=" + unlockMusic + " until=" + musicUnlockUntil
                    + " now=" + now + " vol=" + alarmVol + " fg=" + fgPkg);
        }
        if (unlockMusic) {
            /*
             * 白名单 App 里看片：功放可能还停在 0（混音器状态重启就归零，
             * 表现是「昨天有声音，今天又没了」）。这里兜底拉回一档，
             * 但只在确实是 0 的时候动，不覆盖用户自己调好的音量。
             */
            if (inVideoApp && ampGet() == 0) {
                // 红果和百度网盘统一从 30%（8 档里的第 2 档）恢复；其它 App 保留旧行为。
                ampSet(HG_PKG.equals(fgPkg) ? 2 : 5);
            }
            /*
             * 视频播放期间整组恢复音量。
             *
             * 2026-12-01 实测：MT8167 把 STREAM_MUSIC 的扬声器音量挂在 TTS 那一组上 ——
             * 只放开 MUSIC、把 TTS 留在 0 时，setStreamVolume(MUSIC, 50) 读回来仍然是 0
             * （settings 里 volume_music_speaker 也一直是 0），nPlayer 照样没声音。
             * 所以这里必须把 KEEP_UNMUTED 整组拉起来，没得挑。
             *
             * 只在**刚进入解锁**的那一刻写一次：以前是每秒重写一遍，结果用户按音量键、
             * 说「声音大一点」调好的值，一秒内又被这次的 videoVol() 盖回去 ——
             * 表现就是「看片时音量怎么都调不动」。
             */
            if (soundUnlocked) { rememberVideoVol(); return; }
            soundUnlocked = true;
            int v = videoVol();
            for (int s : KEEP_UNMUTED) {
                try { am.setStreamVolume(s, v, 0); } catch (Exception ignored) {}
            }
            videoVolWritten = v;
            return;
        }
        soundUnlocked = false;
        for (int s : KEEP_UNMUTED) {
            // 刚按过音量键：MUSIC/TTS 先留一会儿，让系统的音量条显示真实值。
            // 这两条流在 MT8167 上是绑在一起的，只放 MUSIC 不放开 TTS 时
            // setStreamVolume(MUSIC, N) 读回来仍是 0，条上永远显示 0。
            if ((s == AudioManager.STREAM_MUSIC || s == STREAM_TTS) && now < volKeyGraceUntil) continue;
            try {
                if (am.getStreamVolume(s) != SILENT_VOL) am.setStreamVolume(s, SILENT_VOL, 0);
            } catch (Exception ignored) {}
        }
    }

    void applyAudio() {
        clearMuteFlags();
        silenceStreams();
        try { am.setStreamVolume(AudioManager.STREAM_ALARM, alarmVol, 0); } catch (Exception ignored) {}
    }

    /** 只在服务启动时设定一次闹钟音量，避免覆盖用户手动调节 */
    void applyAudioOnce() {
        if (audioApplied) return;
        audioApplied = true;
        applyAudio();
    }

    /**
     * 实体音量键。
     *
     * 为什么要绕过系统自己读按键：后台播放时没有 Activity，音量键改的是
     * STREAM_MUSIC，而这条流被静音循环按着压 0（封精灵播报）。表现就是
     * 「按音量键，音量条跳一下就归零，声音一点没变」——精灵那边收到键事件
     * 写了个值（日志里 flags=0x1 的 setStreamVolume），120ms 后又被我们压回去。
     *
     * event0 是 mtk-pmic-keys（机身，只有音量减），event1 是 ali-kpd（遥控器，加减都有）。
     *
     * 这里直接 cat 设备节点读**二进制** input_event，而不是 getevent -l：
     * 这台机器的 getevent 是 toybox 版，只认一个 device 参数（给两个就打印 Usage），
     * 而且写管道时是全缓冲，4KB 才 flush 一次 —— 按键一小时都读不到一行。
     * cat 走 read/write 原样搬字节，没有缓冲，问题全消。
     *
     * 看电影/夸克 App 时不接管：那些场景 MUSIC 是解锁的，系统自己调得动，
     * 我们再插一脚会打架。
     */
    static final int KEY_VOLUMEUP = 115;
    static final int KEY_VOLUMEDOWN = 114;
    static volatile long lastVolKeyAt = 0;

    void startVolumeKeys() {
        // 两个设备一次 su 搞定：这台机器的 su 是 Magisk 实现的，每调用一次都要
        // 起一个 app_process（实测单个 127% CPU、几十 MB 内存）。原来 event0、
        // event1 各起一个线程各调一次 su，开销直接翻倍，开机自启时叠加起来能把
        // 4 核 MT8167 压到 loadavg 4+，连 adb shell 都进不去。
        watchInput();
    }

    void watchInput() {
        Thread t = new Thread(new Runnable() { public void run() {
            int fails = 0;
            while (true) {
                long started = System.currentTimeMillis();
                try {
                    // 绝对路径 + 显式 PATH：app 进程的环境跟 shell 不一样，偶发"找不到命令"
                    java.lang.Process p = Runtime.getRuntime().exec(new String[]{"su", "-c",
                            "PATH=/system/bin:/system/xbin:/sbin; "
                            + "cat /dev/input/event0 & cat /dev/input/event1 & wait"});
                    java.io.DataInputStream in = new java.io.DataInputStream(p.getInputStream());
                    byte[] b = new byte[16];      // 32 位 Android：input_event 是 16 字节
                    while (true) {
                        in.readFully(b);
                        int type = (b[8] & 0xff) | ((b[9] & 0xff) << 8);
                        if (type != 1) continue;                    // 只要 EV_KEY
                        int code = (b[10] & 0xff) | ((b[11] & 0xff) << 8);
                        if (code != KEY_VOLUMEUP && code != KEY_VOLUMEDOWN) continue;
                        int value = (b[12] & 0xff) | ((b[13] & 0xff) << 8)
                                | ((b[14] & 0xff) << 16) | ((b[15] & 0xff) << 24);
                        if (value != 1 && value != 2) continue;     // 只认按下/连发，抬起丢掉
                        long now = System.currentTimeMillis();
                        // 单击一档 10；长按连发（value=2）改成 200ms 一小步 5，
                        // 否则按住一秒就能从 13 冲到 100，手上完全没法停。
                        int step = (value == 2) ? 5 : 10;
                        synchronized (AssistantService.class) {
                            if (now - lastVolKeyAt < (value == 2 ? 200 : 120)) continue;
                            lastVolKeyAt = now;
                        }
                        onVolumeKey(code == KEY_VOLUMEUP ? step : -step);
                    }
                } catch (Exception e) {
                    Log.w(TAG, "volkey: " + e.getMessage());
                }
                // 退避：能撑过 30 秒说明 cat 是正常在读的，挂了就快速重来；
                // 起来就死说明权限/设备有问题，5 秒一次只会把 su 反复拉起烧 CPU，
                // 改成 60 秒一次并逐步拉长。
                long lived = System.currentTimeMillis() - started;
                fails = lived > 30000 ? 0 : fails + 1;
                long wait = fails == 0 ? 3000 : Math.min(60000L * fails, 300000L);
                if (fails > 0) Log.w(TAG, "volkey 存活 " + lived + "ms，退避 " + wait + "ms");
                try { Thread.sleep(wait); } catch (Exception ignored) {}
            }
        }});
        t.setDaemon(true);
        t.start();
    }

    /** 媒体流是解锁状态：电影、nPlayer、夸克 App 自己出声 */
    boolean movieAudioActive() {
        long now = System.currentTimeMillis();
        return now < musicUnlockUntil || TvActivity.isMoviePlaying() || now < quarkAppUntil
                || inVolumeWhitelist();   // 红果/网盘超过临时窗口后，语音调音量仍要落到视频流
    }

    void onVolumeKey(int delta) {
        if (inVolumeWhitelist()) {
            /*
             * 白名单 App 里看片：直接推功放档位，一步一档（共 8 档）。
             *
             * 不能交给系统：这台机器 AudioService 的扬声器音量索引恒为 0，
             * 按音量键只是「0 再加一档仍然 0」，用户看到的现象就是
             * 「一调大，声音自己又关了」。真正管声音的是混音器上的功放。
             *
             * 2026-12-03 补充：功放调到 7 档（顶格）后就没法再响了，用户在红果里
             * 按音量键仍是「一加就静音」。所以这里同时把系统视频音量抬起来（MUSIC/TTS
             * 一组），并写进 video_volume，让静音循环按新值放开，不再 900ms 后压回 0。
             */
            int cur = ampGet();
            int want = Math.max(0, Math.min(AMP_MAX, cur + (delta > 0 ? 1 : -1)));
            if (want != cur) ampSet(want);
            int v = videoVol() + (delta > 0 ? 10 : -10);
            v = Math.max(0, Math.min(100, v));
            saveCfg("video_volume", String.valueOf(v));
            try { am.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0); } catch (Exception ignored) {}
            try { am.setStreamVolume(STREAM_TTS, v, 0); } catch (Exception ignored) {}
            videoVolWritten = v;
            soundUnlocked = true;
            volKeyGraceUntil = System.currentTimeMillis() + 900;
            Log.i(TAG, "volkey(movie) " + delta + " amp=" + want + "/" + AMP_MAX + " vol=" + v);
            return;
        }
        if (movieAudioActive()) return;   // 交给系统，那边 MUSIC 是通的
        int v = clampVol(alarmVol + delta);
        if (v != alarmVol) {
            alarmVol = v;
            saveCfg("alarm_volume", String.valueOf(v));
            saveVolFile(String.valueOf(v));
        }
        try { am.setStreamVolume(AudioManager.STREAM_ALARM, v, 0); } catch (Exception ignored) {}
        // 让音量条显示真实值：MUSIC/TTS 是一组，要一起写才读得回来。
        // 900ms 后静音循环会把它们压回去，精灵的播报照旧不漏。
        try { am.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0); } catch (Exception ignored) {}
        try { am.setStreamVolume(STREAM_TTS, v, 0); } catch (Exception ignored) {}
        volKeyGraceUntil = System.currentTimeMillis() + 900;
        Log.i(TAG, "volkey " + delta + " -> " + v);
    }

    void startMuteLoop() {
        Thread t = new Thread(new Runnable() { public void run() {
            while (true) {
                silenceStreams();
                try { Thread.sleep(MUTE_TICK_MS); } catch (Exception ignored) {}
            }
        }});
        t.setDaemon(true);
        t.start();
    }

    /**
     * 精灵每次播报前会自己把音量调回正常值。轮询周期直接决定漏音窗口：
     * 3 秒 → 能听见小半句；120ms → 只有几毫秒的起音，基本无感。
     * silenceStreams() 只在音量真的被改动时才写系统，空转成本极低。
     */
    static final long MUTE_TICK_MS = 120;

    static final String[] CFG_FALLBACKS = {"config.bak2", "config.json.bak", "config.bak"};

    /** 读一个 JSON 配置文件；文件不存在 / 是空的 / 解析不了都返回 null */
    JSONObject readCfgFile(String name) {
        File f = new File(getFilesDir(), name);
        if (!f.exists() || f.length() == 0) return null;
        try {
            BufferedReader r = new BufferedReader(new FileReader(f));
            StringBuilder sb = new StringBuilder(); String l;
            while ((l = r.readLine()) != null) sb.append(l);
            r.close();
            JSONObject o = new JSONObject(sb.toString());
            return o.length() > 0 ? o : null;
        } catch (Exception e) {
            Log.w(TAG, "cfg " + name + " 读不出来: " + e.getMessage());
            return null;
        }
    }

    void loadConfig() {
        // 2026-12-03 踩过：config.json 被清成 0 字节，所有配置都退回默认 ——
        // movie_service 默认指向早就没了的 .200、llm_key 为空，点播全部失败。
        // 现在读不到就依次退回备份文件，别让一个坏文件把整台机器搞哑。
        JSONObject o = null;
        String from = "config.json";
        try {
            o = readCfgFile("config.json");
            for (int i = 0; o == null && i < CFG_FALLBACKS.length; i++) {
                o = readCfgFile(CFG_FALLBACKS[i]);
                from = CFG_FALLBACKS[i];
            }
            if (o == null) o = new JSONObject();
        } catch (Exception e) { Log.e(TAG, "cfg", e); o = new JSONObject(); }
        if (!"config.json".equals(from)) {
            Log.e(TAG, "config.json 坏了/是空的，改用 " + from);
            // 顺手把备份写回 config.json，下次就不用再退回备份
            writeCfgFile("config.json", o);
        }
        cfg = o;
        // genie_volume：精灵那组音频流压到多少。0 = 彻底无声（实测不会打 Muted 标记，
        // 不会触发禁唤醒）；若某天唤醒失效，把它改成 1 即可回滚，无需重新打包。
        try { SILENT_VOL = Integer.parseInt(cfg.optString("genie_volume", "0")); } catch (Exception ignored) {}
        // alarm_volume：我们自己那组音频（回复/音乐/电视）的音量，语音调完会写回这里。
        // 优先读 config.json；读不到就退回独立小文件 —— config.json 常被 root/adb 改写，
        // 属主一变应用就写不进去，音量这种"当场生效"的东西不能依赖它。
        boolean got = false;
        try {
            String s = cfg.optString("alarm_volume", "");
            if (s.length() > 0) { alarmVol = clampVol(Integer.parseInt(s)); got = true; }
        } catch (Exception ignored) {}
        if (!got) {
            try {
                File vf = new File(getFilesDir(), "alarm_vol.txt");
                if (vf.exists()) {
                    BufferedReader r = new BufferedReader(new FileReader(vf));
                    String s = r.readLine(); r.close();
                    if (s != null && s.trim().length() > 0) alarmVol = clampVol(Integer.parseInt(s.trim()));
                }
            } catch (Exception ignored) {}
        }
    }

    int clampVol(int v) { return Math.max(VOL_MIN, Math.min(VOL_MAX, v)); }

    /** 只改一个键并写回 config.json，其余配置原样保留；写不进去时退到独立文件 */
    boolean saveCfg(String key, String val) {
        try {
            JSONObject o = readCfgFile("config.json");
            if (o == null) {
                // 文件坏了/是空的：拿内存里的配置当底子，别把其他键全弄丢
                o = (cfg != null && cfg.length() > 0) ? cfg : new JSONObject();
            }
            o.put(key, val);
            if (!writeCfgFile("config.json", o)) throw new Exception("写入失败");
            cfg = o;
            cfgMtime = new File(getFilesDir(), "config.json").lastModified();
            return true;
        } catch (Exception e) {
            Log.w(TAG, "saveCfg failed, fallback to alarm_vol.txt: " + e.getMessage());
            return saveVolFile(val);
        }
    }

    /**
     * 先写临时文件再改名：直接 FileOutputStream 打开原文件会先把它截成 0 字节，
     * 写到一半要是抛了异常，config.json 就空了（2026-12-03 就这么坏过一次）。
     */
    boolean writeCfgFile(String name, JSONObject o) {
        File f = new File(getFilesDir(), name);
        File tmp = new File(getFilesDir(), name + ".tmp");
        try {
            FileOutputStream out = new FileOutputStream(tmp);
            out.write(o.toString(2).getBytes(StandardCharsets.UTF_8));
            out.flush();
            out.close();
            if (!tmp.renameTo(f)) {
                // rename 不行（属主不对等）就退回直接写，至少别把配置丢了
                FileInputStream in = new FileInputStream(tmp);
                FileOutputStream out2 = new FileOutputStream(f);
                byte[] buf = new byte[8192]; int n;
                while ((n = in.read(buf)) > 0) out2.write(buf, 0, n);
                out2.flush(); out2.close(); in.close();
                tmp.delete();
            }
            return true;
        } catch (Exception e) {
            Log.w(TAG, "writeCfg " + name + " failed: " + e.getMessage());
            tmp.delete();
            return false;
        }
    }

    /** config.json 是 root 属主时应用写不进去，音量退到自己的小文件 */
    boolean saveVolFile(String val) {
        try {
            File vf = new File(getFilesDir(), "alarm_vol.txt");
            FileOutputStream out = new FileOutputStream(vf);
            out.write(val.getBytes(StandardCharsets.UTF_8));
            out.close();
            return true;
        } catch (Exception e) { Log.e(TAG, "saveVolFile", e); return false; }
    }

    String cfg(String k, String def) { return cfg.optString(k, def); }

    /** 配置热重载：config.json 变更后无需重启服务 */
    void reloadConfigIfChanged() {
        try {
            File f = new File(getFilesDir(), "config.json");
            if (!f.exists()) return;
            long m = f.lastModified();
            if (m == cfgMtime) return;
            JSONObject old = cfg;
            loadConfig();
            cfgMtime = m;
            if (!cfg.optString("music_url", "").equals(old.optString("music_url", ""))
                    || !cfg.optString("music_token", "").equals(old.optString("music_token", ""))) {
                if (music != null) {
                    music.release();
                    music = new MusicPlayer(am, cfg("music_url", "http://192.168.2.221:2233"), cfg("music_token", ""));
                }
            }
            if (live != null && !cfg.optString("tv_playlist", "").equals(old.optString("tv_playlist", ""))) {
                live.setPlaylistUrl(cfg("tv_playlist", "http://192.168.2.221:8899/m3u"));
                final LiveTv lv = live;
                new Thread(new Runnable() { public void run() { lv.load(); } }).start();
            }
            Log.i(TAG, "config reloaded");
            if (xz != null) xz.onConfigChanged();
        } catch (Exception e) { Log.e(TAG, "reload", e); }
    }

    public int onStartCommand(Intent i, int f, int id) {
        Log.i(TAG, "onStartCommand, hasText=" + (i != null && i.hasExtra("text")));
        applyAudioOnce();
        reloadConfigIfChanged();
        if (i != null && i.hasExtra("text")) {
            final String t = i.getStringExtra("text");
            // 与 logcat 语音路径保持一致：统一走 handle()，否则点歌/控制/重置会失效
            if (t != null && t.trim().length() > 0) handle(t.trim());
        }
        // ---- 小智调试入口（adb am start-foreground-service ... --es xz_text 你好）----
        if (i != null && i.hasExtra("xz_kws_file")) {
            final String p = i.getStringExtra("xz_kws_file");
            new Thread(new Runnable() { public void run() {
                String r = Kws.detectFile(AssistantService.this, p, cfg("xz_wake", WakeWords.DEFAULT));
                Log.i(TAG, "xz kws file result: " + r);
            }}, "xz-kws-test").start();
        }
        if (i != null && i.hasExtra("xz_text")) {
            final String t = i.getStringExtra("xz_text");
            new Thread(new Runnable() { public void run() {
                boolean ok = xz != null && xz.sendText(t);
                Log.i(TAG, "xz text injected ok=" + ok + " (" + t + ")");
            }}).start();
        }
        if (i != null && i.hasExtra("xz_status")) {
            Log.i(TAG, "xz status: " + (xz == null ? "null" : xz.status()));
        }
        if (i != null && i.hasExtra("xz_wake_now")) {
            Log.i(TAG, "xz wake injected");
            if (xz != null) xz.debugWake();
        }
        if (i != null && i.hasExtra("xz_audio_file")) {
            // 调试：把一段 16k 单声道 s16le PCM 文件当麦克风上行（不占真实麦克风），验证云端 STT
            final String p = i.getStringExtra("xz_audio_file");
            Log.i(TAG, "xz audio file injected: " + p);
            if (xz != null) xz.debugSendAudioFile(p);
        }
        if (i != null && i.hasExtra("xz_loop_test")) {
            // 调试：模拟唤醒后，用喇叭（闹钟流）播一段 PCM，让真实麦克风去听，验证真实录音上行
            final String p = i.getStringExtra("xz_loop_test");
            Log.i(TAG, "xz loop test injected: " + p);
            if (xz != null) xz.debugWake();
            playPcmTest(p, 1000, "xz loop test");
        }
        if (i != null && i.hasExtra("xz_play_file")) {
            // 调试：只播一段 PCM（不唤醒），配合 xz_mic_rec 录下麦克风听到的音频再送去识别
            final String p = i.getStringExtra("xz_play_file");
            Log.i(TAG, "xz play file injected: " + p);
            playPcmTest(p, 700, "xz play file");
        }
        if (i != null && i.hasExtra("xz_mic_rec")) {
            // 调试：用与上行线程相同的读帧方式录 5 秒存成 PCM（16k 单声道 s16le）
            final String p = i.getStringExtra("xz_mic_rec");
            Log.i(TAG, "xz mic rec start -> " + p);
            new Thread(new Runnable() { public void run() {
                try {
                    XzRecorder r = new XzRecorder();
                    if (!r.start()) { Log.w(TAG, "xz mic rec open failed"); return; }
                    java.io.FileOutputStream out = new java.io.FileOutputStream(p);
                    short[] frame = new short[OpusCodec.FRAME_SAMPLES];
                    byte[] raw = new byte[OpusCodec.FRAME_SAMPLES * 2];
                    int filled = 0, frames = 0;
                    long t0 = android.os.SystemClock.elapsedRealtime();
                    while (android.os.SystemClock.elapsedRealtime() - t0 < 5000) {
                        int n = r.readFrame(frame, filled, frame.length - filled);
                        if (n <= 0) continue;
                        filled += n;
                        if (filled < frame.length) continue;
                        filled = 0;
                        for (int k = 0; k < frame.length; k++) {
                            raw[k * 2] = (byte) (frame[k] & 0xFF);
                            raw[k * 2 + 1] = (byte) ((frame[k] >> 8) & 0xFF);
                        }
                        out.write(raw);
                        frames++;
                    }
                    out.close();
                    r.stop();
                    Log.i(TAG, "xz mic rec done frames=" + frames);
                } catch (Throwable t) {
                    Log.w(TAG, "xz mic rec err: " + t);
                }
            }}, "xz-mic-rec").start();
        }
        if (i != null && i.hasExtra("xz_mic_test")) {
            // 不依赖云端连接，单独把本地唤醒跑 12 秒：看日志里的 xz kws level 判断麦克风有没有被占用
            new Thread(new Runnable() { public void run() {
                Log.i(TAG, "xz mic test start");
                Kws k = new Kws(AssistantService.this, new Kws.Callback() {
                    public void onKeyword(String kw) { Log.i(TAG, "xz mic test hit: " + kw); }
                });
                boolean ok = k.start(cfg("xz_wake", WakeWords.DEFAULT));
                Log.i(TAG, "xz mic test kws started=" + ok);
                try { Thread.sleep(12000); } catch (Exception ignored) {}
                k.stop();
                Log.i(TAG, "xz mic test end");
            }}, "xz-mic-test").start();
        }
        if (i != null && i.hasExtra("xz_mic_dump")) {
            // 录 2 秒 16k PCM 存到 files/xz_mic.pcm，并在本机用同一个编码器跑一遍，定位编码器断言
            new Thread(new Runnable() { public void run() {
                try {
                    XzRecorder r = new XzRecorder();
                    boolean ok = r.start();
                    Log.i(TAG, "xz dump start ok=" + ok);
                    if (!ok) return;
                    java.io.FileOutputStream out = new java.io.FileOutputStream(
                            new java.io.File(getFilesDir(), "xz_mic.pcm"));
                    OpusCodec codec = new OpusCodec();
                    short[] frame = new short[OpusCodec.FRAME_SAMPLES];
                    int encFails = 0, encOk = 0;
                    long encNs = 0, encMaxNs = 0;
                    for (int f = 0; f < 150; f++) {
                        int n = r.readFrame(frame);
                        if (n <= 0) { Log.w(TAG, "xz dump read " + n + " at frame " + f); continue; }
                        int peak = 0, mn = 0, mx = 0;
                        long sum = 0;
                        for (int k = 0; k < n; k++) {
                            int v = frame[k];
                            int a = Math.abs(v);
                            if (a > peak) peak = a;
                            if (v < mn) mn = v;
                            if (v > mx) mx = v;
                            sum += v;
                        }
                        if (f < 12 || peak > 8000) Log.i(TAG, "xz dump f=" + f + " n=" + n
                                + " peak=" + peak + " min=" + mn + " max=" + mx + " mean=" + (sum / n));
                        byte[] raw = new byte[n * 2];
                        for (int k = 0; k < n; k++) {
                            raw[k * 2] = (byte) (frame[k] & 0xFF);
                            raw[k * 2 + 1] = (byte) ((frame[k] >> 8) & 0xFF);
                        }
                        out.write(raw);
                        try {
                            long ts = System.nanoTime();
                            codec.encode(frame);
                            long dt = System.nanoTime() - ts;
                            encNs += dt;
                            if (dt > encMaxNs) encMaxNs = dt;
                            encOk++;
                        } catch (Throwable t) {
                            encFails++;
                            StackTraceElement[] st = t.getStackTrace();
                            String where = st.length > 1 ? (st[0].getClassName() + "." + st[0].getMethodName()
                                    + ":" + st[0].getLineNumber() + " <- " + st[1].getClassName() + "." + st[1].getMethodName() + ":" + st[1].getLineNumber()) : "";
                            Log.w(TAG, "xz dump encode FAIL f=" + f + " peak=" + peak + " -> " + t + " @ " + where);
                        }
                    }
                    out.close();
                    r.stop();
                    // 再验证：全新编码器单独编一帧全零，看是不是 ART 上必然失败
                    try {
                        OpusCodec z = new OpusCodec();
                        byte[] outZ = new byte[1275];
                        int nz = z.encode(new short[320]) == null ? -1 : 1;
                        Log.i(TAG, "xz dump zero-frame encode ok=" + nz);
                    } catch (Throwable t) {
                        Log.w(TAG, "xz dump zero-frame encode FAIL " + t + " @ " + (t.getStackTrace().length > 1 ? t.getStackTrace()[1] : null));
                    }
                    Log.i(TAG, "xz dump end encOk=" + encOk + " encFails=" + encFails
                            + " avgMs=" + (encOk > 0 ? (encNs / encOk) / 1000000.0 : -1)
                            + " maxMs=" + encMaxNs / 1000000.0);
                } catch (Throwable t) {
                    Log.w(TAG, "xz dump err: " + t);
                }
            }}, "xz-mic-dump").start();
        }
        return START_STICKY;
    }

    /** 判断这行是否只是纯唤醒词（用户还没开口） */
    boolean isWakeOnly(String line) {
        int ci = line.indexOf(",clean=");
        if (ci < 0) return true; // 无 clean 字段时退回原行为
        String clean = line.substring(ci + 7).trim();
        // 去掉可能的尾部残留
        int sp = clean.indexOf(' ');
        if (sp > 0) clean = clean.substring(0, sp);
        return clean.length() == 0;
    }

    /** 这条查询是否适合交给天猫精灵官方技能处理（天气等实时数据） */
    boolean shouldUseOfficial(String t) {
        for (String k : OFFICIAL_KEYS) if (t.contains(k)) return true;
        return false;
    }

    /** 从 Websocket-gateway 行里提取 Speak 文本 */
    String extractSpeakText(String line) {
        int ti = line.indexOf("\"commandName\":\"Speak\"");
        if (ti < 0) return null;
        int pi = line.indexOf("\"text\":\"", ti);
        if (pi < 0) return null;
        pi += 8;
        int end = line.indexOf('"', pi);
        if (end <= pi) return null;
        return line.substring(pi, end).trim();
    }

    /** 从行里提取 commandId（用于去重） */
    String extractCommandId(String line) {
        int ci = line.indexOf("\"commandId\":\"");
        if (ci < 0) return "";
        ci += 13;
        int end = line.indexOf('"', ci);
        return end > ci ? line.substring(ci, end) : "";
    }

    /** 收到官方 Speak 文本：若正在等待，则唤醒等待方 */
    void onOfficialReply(String line) {
        try {
            String text = extractSpeakText(line);
            if (text == null || text.length() == 0) return;
            String cid = extractCommandId(line);
            if (cid.length() > 0 && cid.equals(lastCommandId)) return;
            lastCommandId = cid;
            onOfficialText(text, line.length() > 3900);
        } catch (Exception e) { Log.e(TAG, "official", e); }
    }

    /** 统一的官方文本入口（带去重） */
    void onOfficialText(String text, boolean possiblyTruncated) {
        if (text == null) return;
        text = text.trim();
        if (text.length() == 0) return;
        // 精灵自己的闲聊/提示语，不是技能答复
        if (isGenieChatter(text)) {
            Log.i(TAG, "official text is chatter, skip: " + text);
            return;
        }
        if (text.equals(lastOfficialText)) return;   // 同一句重复到达不重复播
        lastOfficialText = text;
        // 只有正在等待官方答复时才记录，避免把精灵的闲聊当成答复
        if (!awaitingOfficial) {
            Log.i(TAG, "official text ignored (not awaiting): " + text);
            return;
        }
        if (possiblyTruncated) {
            Log.w(TAG, "official text may be truncated: " + text);
        }
        Log.i(TAG, "official reply: " + text);
        officialReply = text;
    }

    /** 过滤精灵的寒暄/兜底话术 */
    boolean isGenieChatter(String t) {
        return t.contains("主人你还在吗") || t.contains("我在听呢")
                || t.contains("没有听清") || t.contains("请您再说一遍")
                || t.contains("没听懂") || t.contains("网络不太好");
    }

    /**
     * 等待官方答复最多 OFFICIAL_WAIT_MS。
     * 拿到则朗读并返回 true；超时返回 false 交由大模型兜底。
     */
    boolean waitAndSpeakOfficial() {
        final int mySeq = querySeq;
        long deadline = System.currentTimeMillis() + OFFICIAL_WAIT_MS;
        awaitingOfficial = true;
        try {
            while (System.currentTimeMillis() < deadline) {
                String r = officialReply;
                if (r != null) {
                    officialReply = null;
                    // 若期间又来了新一轮查询，这条答复已过期，丢弃
                    if (querySeq != mySeq) {
                        Log.i(TAG, "official reply stale, drop");
                        return false;
                    }
                    try {
                        speak(r);
                    } catch (Exception e) { Log.e(TAG, "speakOfficial", e); }
                    return true;
                }
                try { Thread.sleep(50); } catch (Exception ignored) {}
            }
            return false;
        } finally {
            awaitingOfficial = false;
        }
    }

    /** 官方影视技能会拉起的应用：优酷 TV、AliVideoPlayer、咪咕视频、爱奇艺 */
    static final String[] VIDEO_PKGS = {
            "com.youku.iot", "com.ailabs.youku.iot", "cn.cmvideo.car.play", "com.qiyi.video"
    };

    /**
     * 官方影视技能的启动特征：
     *   START u0 {act=android.intent.action.VIEW dat=ykiot://yingshi_detail?id=... cmp=com.youku.iot/...}
     * 注意即使目标 Activity 已经被卸载，ActivityManager 也会先打一行 START —— 所以这行
     * 是「官方想放片」最可靠的信号，比盯着窗口变化稳。
     */
    String officialVideoPkg(String line) {
        if (line == null || !line.contains("START u0")) return null;
        for (String p : VIDEO_PKGS) if (line.contains(p)) return p;
        return null;
    }

    /**
     * 掐掉官方的影视启动，并把这次点播接管过来。
     *
     * 官方只往 Intent 里塞了一个内容 id（ykiot://yingshi_detail?id=xxx），拿不到片名，
     * 但它触发的前提是「用户刚才那句话被云端判定为点播」—— 所以我们复用 lastQuery，
     * 换成自己的片源重新搜一遍。这样「我要流浪地球」这种不带「看」字的说法也能放出来。
     */
    void onOfficialVideoStart(final String line, final String pkg) {
        long now = System.currentTimeMillis();
        if (now - lastVideoBlockAt < 3000) return;
        lastVideoBlockAt = now;
        if (!"true".equals(cfg("block_official_video", "true"))) return;

        Log.w(TAG, "official video start blocked: " + pkg);
        final String q = lastQuery;
        final boolean fresh = now - lastQueryAt < 20000;
        final boolean notOurs = now - movieFlowAt > 30000;
        // 先把正在念的那句掐掉：官方抢播往往紧跟在一次闲聊之后，
        // 不打断的话大模型那段话会把点播流程堵在单线程队列里十几秒。
        if (fresh && notOurs) {
            handleAbort++;
            stopSpeak();
        }
        exec.submit(new Runnable() { public void run() {
            killPkg(pkg);
        }});
        if (fresh && notOurs && q.length() > 0) {
            Log.i(TAG, "hijack official video -> own play: " + q);
            // 单独开线程：handle() 可能还在等大模型/播报，别让搜索排在它后面
            new Thread(new Runnable() { public void run() {
                try {
                    if (isDrama(q)) handleDrama(q); else handleMovie(q);
                } catch (Exception e) { Log.e(TAG, "hijack", e); }
            }}).start();
        }
    }

    /** 以 root 杀掉指定应用（nPlayer 之外的播放器我们关不掉，只能 force-stop） */
    void killPkg(String pkg) {
        if (pkg == null || pkg.length() == 0) return;
        try {
            java.lang.Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", "am force-stop " + pkg});
            p.waitFor();
        } catch (Exception e) { Log.w(TAG, "kill " + pkg + " failed: " + e.getMessage()); }
    }

    // ==================== 截断精灵自己的音乐（酷狗曲库） ====================
    /*
     * 2026-12-03 用户：「我叫天猫精灵，打开红果短剧，结果也触发 kugou 音乐播放了」。
     *
     * 云端把「红果短剧」既派给了我们（开 App），又当成歌名派给了精灵自带的音乐技能，
     * 于是红果在加载的同时，精灵的 MusicService 在后台用酷狗曲库放歌。更糟的是
     * siliconStreams 按「前台是不是白名单视频 App」整体放开 STREAM_MUSIC：红果一开播，
     * 音量一放开，精灵那首歌就跟着一起响出来 —— 用户听到的就是「打开短剧却在放歌」。
     *
     * 用户明确不许 force-stop 精灵（「停上之后没法识别了」），所以只针对这一个 Service：
     * 先 am stop-service，两次都停不掉才杀掉放歌所在的 :business 进程。
     * 语音识别在 main / :core 进程里，杀 :business 不影响唤醒和识别，进程精灵自己会拉回来。
     */
    static final String GENIE_PKG = "com.alibaba.ailabs.genie.smartapp";
    static final String GENIE_MUSIC_SVC =
            GENIE_PKG + "/com.alibaba.ailabs.genie.musicplayer.service.MusicService";

    /** dumpsys media_session 里精灵音乐会话的段（给 genieMusicState/Pid 共用） */
    String genieMusicSection() {
        String out;
        try { out = sh("dumpsys media_session"); } catch (Throwable t) { return ""; }
        if (out == null || out.length() == 0) return "";
        String[] lines = out.split("\n");
        for (int i = 0; i < lines.length; i++) {
            if (!lines[i].contains("MusicService " + GENIE_PKG)) continue;
            StringBuilder sb = new StringBuilder();
            for (int j = i; j < lines.length && j < i + 30; j++) {
                if (j > i && lines[j].contains("MusicService " + GENIE_PKG)) break;
                sb.append(lines[j]).append('\n');
            }
            return sb.toString();
        }
        return "";
    }

    /** 播放状态：3/6/7/8 算在放；没有会话或读不到给 -1 */
    int genieMusicState() {
        String sec = genieMusicSection();
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("state=PlaybackState \\{state=(\\d+)").matcher(sec);
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }

    boolean genieMusicPlaying() {
        int st = genieMusicState();
        return st == 3 || st == 6 || st == 7 || st == 8;
    }

    /** 放歌那个进程的 pid（dumpsys 里的 ownerPid） */
    String genieMusicPid() {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("ownerPid=(\\d+)").matcher(genieMusicSection());
        return m.find() ? m.group(1) : "";
    }

    static boolean geniePlayingState(int st) {
        return st == 3 || st == 6 || st == 7 || st == 8;
    }

    /**
     * 一次 dumpsys 同时拿「播放状态 + 放歌进程 pid」。
     * 这颗 MT8167 上一次 su dumpsys 要 1 秒多，不能为了两个字段 dump 两遍。
     * 返回 {state, pid}，读不到给 {-1, 0}。
     */
    int[] genieMusicSnap() {
        String sec = genieMusicSection();
        int st = -1, pid = 0;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("state=PlaybackState \\{state=(\\d+)").matcher(sec);
        if (m.find()) { try { st = Integer.parseInt(m.group(1)); } catch (Throwable ignored) {} }
        java.util.regex.Matcher p = java.util.regex.Pattern
                .compile("ownerPid=(\\d+)").matcher(sec);
        if (p.find()) { try { pid = Integer.parseInt(p.group(1)); } catch (Throwable ignored) {} }
        return new int[]{st, pid};
    }

    /**
     * 关掉精灵正在放的那首歌（不动精灵的语音）。**阻塞**，只在 watchGenieMusic 的线程里调。
     *
     * 实测 am stop-service 停不掉播放（音乐页照放），原来先试两轮白白耗掉 2.4 秒，
     * 那段时间音乐播放页正盖在用户要看的 App 上 —— 用户的原话是「能停，但音乐没退出」。
     * 所以拿到 pid 直接 kill：进程一死，音乐页窗口跟着消失（WIN DEATH），最快。
     */
    void cutGenieMusic(String why, String pkg) {
        try {
            int[] s = genieMusicSnap();
            int pid = s[1];
            if (pid <= 0) {
                // 连 pid 都拿不到才退回 stop-service 碰运气
                sh("am stop-service -n " + GENIE_MUSIC_SVC);
                nap(500);
                s = genieMusicSnap();
                pid = s[1];
            }
            for (int i = 0; i < 3; i++) {
                if (pid <= 0) break;
                sh("kill -9 " + pid);
                nap(500);
                s = genieMusicSnap();
                Log.w(TAG, "genie music cut pid=" + pid + " round=" + i
                        + " state=" + s[0] + " nextPid=" + s[1] + " (" + why + ")");
                if (!geniePlayingState(s[0])) break;
                pid = s[1];
            }
            if (geniePlayingState(s[0])) Log.w(TAG, "genie music still playing (" + why + ")");
            else Log.i(TAG, "genie music exited (" + why + ")");
            refrontApp(pkg, why);
        } catch (Throwable t) {
            Log.w(TAG, "cut genie music failed (" + why + ")", t);
        }
    }

    /**
     * 精灵音乐页抢到前台时，把用户要的 App 重新拉回来。
     * 2026-12-03 实测：开红果的同一秒精灵把 musicplayer.activity.MainActivity 显示出来，
     * 盖住红果 5 秒多，看起来就是「音乐没退出」。
     */
    void refrontApp(String pkg, String why) {
        if (pkg == null || pkg.length() == 0) return;
        try {
            fgAt = 0;                                  // 缓存是掐之前的，作废
            String fg = foregroundPkg();
            if (fg != null && fg.startsWith(pkg)) return;
            // UsageStats 可能滞后，跟前台窗口再核一次
            String focus = sh("dumpsys window | grep mCurrentFocus");
            if (focus == null || focus.indexOf(GENIE_PKG) < 0) return;
            android.content.Intent i = getPackageManager().getLaunchIntentForPackage(pkg);
            if (i == null) return;
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            Log.i(TAG, "genie music page was front, refront " + pkg + " (" + why + ")");
        } catch (Throwable ignored) {}
    }

    /**
     * 开 App 之后盯一会儿精灵音乐：一响就掐，掐完再盯，防它在 :business 重启后自己续播。
     * 只在 handleAppOpen 里调用 —— 用户真是点歌时走的是 handleMusic，不经过这里。
     *
     * 先用 am.isMusicActive() 做便宜的前置过滤（不用 su、不 dump），
     * 没声音就跳过，免得在这颗 MT8167 上白 fork 一堆 dumpsys。
     */
    void watchGenieMusic(final String label, final String pkg) {
        new Thread(new Runnable() { public void run() {
            int cuts = 0;
            long end = System.currentTimeMillis() + 12000;
            while (System.currentTimeMillis() < end) {
                nap(700);
                try {
                    String fg = foregroundPkg();
                    boolean genieFront = fg != null && fg.startsWith(GENIE_PKG);
                    boolean playing = am.isMusicActive() && genieMusicPlaying();
                    if (!playing) {
                        // 没声音但精灵音乐页顶到前台来了：也把它挤掉，不然看着就是「没退出」
                        if (genieFront) {
                            Log.w(TAG, "genie page front while opening " + label + " -> refront");
                            refrontApp(pkg, label);
                            end = System.currentTimeMillis() + 8000;
                        }
                        continue;
                    }
                    if (cuts >= 3) break;
                    cuts++;
                    Log.w(TAG, "genie music started while opening " + label + " -> cut #" + cuts);
                    cutGenieMusic(label, pkg);         // 阻塞：掐完再继续盯
                    end = System.currentTimeMillis() + 10000;
                } catch (Throwable ignored) {}
            }
            if (cuts > 0) Log.i(TAG, "genie music watch done, cuts=" + cuts);
        }}).start();
    }

    void startLogcatReader() {
        Thread t = new Thread(new Runnable() { public void run() {
            // lastSession 提到外层：logcat 进程重启后不会重复处理同一 session
            String lastSession = "";
            // 新一代 genie 的会话编号（跟上面 finish=1, asr= 那套不共用，单独记）
            String lastDispatch = "";
            // 上一句长文本 + 时刻。同一句话有时会被官方技能接管后再派发一次，
            // sessionId 换了、文本一模一样，只看 sessionId 拦不住。
            String lastText = "";
            long lastTextAt = 0;
            // logcat 刚起就挂时的重试间隔，指数退避，封顶 60 秒
            long backoff = 1000;
            while (true) {
                long startedAt = System.currentTimeMillis();
                try {
                    // ActivityManager 只用来盯「官方把优酷/咪咕拉到前台」这件事
                    java.lang.Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", "logcat -v time NativeClientCallback:V VadStateMachine:V Websocket-gateway:V SessionDispatch:V SessionManager:V ActivityManager:I *:S"});
                    BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
                    String line;
                    String marker = "finish=1, asr=";
                    while ((line = r.readLine()) != null) {
                        // 官方影视技能抢播：优酷/咪咕的启动 Intent 一出现就掐掉，
                        // 并用刚才那句话改由我们自己的源播放（官方只给了片名 id，没法复用）
                        String vpkg = officialVideoPkg(line);
                        if (vpkg != null) onOfficialVideoStart(line, vpkg);
                        // 桌面守卫：精灵固件把 HOME 键和开机的桌面**写死**成自己的
                        // AdultHomeActivity（系统「默认桌面」设置对它无效，pm disable 也被砍了）。
                        // 它一起动就把当贝桌面拉回前台：按 HOME、开机、屏保结束都走这一条。
                        if (line.contains("START u0") && line.contains("AdultHomeActivity")
                                && line.contains("com.alibaba.ailabs.genie.children")) {
                            bringDangbeiHome();
                        }
                        // 新一代 genie（UI 换过一版）不再打 finish=1, asr= 了，识别
                        // 文本改从 SessionDispatch 出：
                        //   sessionId = 1967766, isFinished = 1, text = 我要看短剧万妖屠龙传
                        // 挑 SessionDispatch 而不是 SessionManager，是因为这里已经把
                        // 「天猫精灵」唤醒词剥掉了，而且一句会话只出一次最终结果；
                        // isFinished=0 的那些是逐字增量（「我要看短」「我要看短剧」…），
                        // 拿它们当指令会连着触发十几次。
                        // 找不到这行时程序完全听不见——这就是「说了没反应」的真因。
                        if (line.contains("SessionDispatch") && line.contains("isFinished = 1")) {
                            java.util.regex.Matcher dm = java.util.regex.Pattern
                                    .compile("sessionId = (\\d+), isFinished = 1, text = (.*)$")
                                    .matcher(line);
                            if (dm.find()) {
                                String sid = dm.group(1);
                                String dtext = dm.group(2).trim();
                                // 光喊唤醒词也会凑出一句「天猫」，那不是指令
                                boolean justWake = dtext.matches("^(天猫|天猫精灵|你好天猫|小精灵|啊|嗯)$");
                                if (!sid.equals(lastDispatch) && dtext.length() >= 2 && !justWake) {
                                    lastDispatch = sid;
                                    wakeAcked = false;
                                    officialReply = null;
                                    lastOfficialText = "";
                                    queryStartTime = System.currentTimeMillis();
                                    querySeq++;
                                    awaitingOfficial = true;
                                    Log.i(TAG, "asr(dispatch): " + dtext);
                                    handle(dtext);
                                }
                            }
                        }
                        // 官方技能答复：三条路径从短到长，优先用最不易被 logcat 截断的
                        if (line.contains("asrToClient") && line.contains("{tts=")) {
                            // 形如 asrToClient = Bundle[{tts=文本, extra={...}}]
                            int i = line.indexOf("{tts=");
                            int e = line.indexOf(", extra=", i);
                            if (e < 0) e = line.indexOf("}", i);
                            if (e > i) {
                                String t = line.substring(i + 5, e).trim();
                                if (t.length() > 0 && !t.equals("null")) onOfficialText(t, true);
                            }
                        } else if (line.contains("ttsTextCallback data = ")) {
                            String key = "ttsTextCallback data = ";
                            int i = line.indexOf(key);
                            int e = line.indexOf(" extra =", i);
                            if (e < 0) e = line.length();
                            if (e > i) {
                                String t = line.substring(i + key.length(), e).trim();
                                // logcat 单行上限会截断超长 JSON，末尾残缺时标记
                                boolean truncated = line.length() > 3900;
                                if (t.length() > 0 && !t.equals("null")) onOfficialText(t, truncated);
                            }
                        } else if (line.contains("receive text") && line.contains("\"commandName\":\"Speak\"")) {
                            onOfficialReply(line);
                        }
                        if (line.contains("dirty=\u5929\u732b\u7cbe\u7075")) {
                            // clean 为空说明用户只喊了唤醒词、还没开口，才应答「我在」
                            // clean 非空说明已在说话，此时插话会盖住用户声音
                            if (isWakeOnly(line)) {
                                long now = System.currentTimeMillis();
                                if (sleeping()) {
                                    // 静默期：喊一声唤醒词就恢复。
                                    // 之前要求「8 秒内连喊两声」，用户根本不知道这条规则，
                                    // 喊一次没反应就直接判定「坏了」。会话边界应当是：
                                    // 说再见 = 本次结束，喊唤醒词 = 下一次开始。
                                    sleepUntil = 0;
                                    wakeSeenAt = now;
                                    Log.i(TAG, "sleep: wake -> resume");
                                    playWake();
                                } else if (!wakeAcked || now - wakeAckTime > WAKE_ACK_TIMEOUT_MS) {
                                    wakeAcked = true;
                                    wakeAckTime = now;
                                    Log.i(TAG, "wake -> play ack");
                                    playWake();
                                }
                            }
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
                                boolean dup = text.equals(lastText)
                                        && text.length() >= 6
                                        && System.currentTimeMillis() - lastTextAt < 2500;
                                if (dup) Log.i(TAG, "asr dup ignored: " + text);
                                if (text.length() > 0 && !dup && !sid.equals(lastSession)) {
                                    lastSession = sid;
                                    lastText = text;
                                    lastTextAt = System.currentTimeMillis();
                                    wakeAcked = false;
                                    // 新一轮查询开始，丢弃上一轮残留的官方答复
                                    officialReply = null;
                                    lastOfficialText = "";
                                    queryStartTime = System.currentTimeMillis();
                                    querySeq++;
                                    // 立刻开启收集窗口：官方答复可能早于 handle() 执行就到，
                                    // 若等到 handle() 里才置位会漏掉
                                    awaitingOfficial = true;
                                    Log.i(TAG, "asr: " + text);
                                    handle(text);
                                }
                            }
                        }
                    }
                    r.close(); p.destroy();
                } catch (Exception e) { Log.e(TAG, "logcat", e); }
                /*
                 * 退避重试。2026-12-03 的事故：Magisk 策略被误写成「拒绝」后，这里的
                 * su 每 2 秒被拒一次，Magisk 每次拒绝都弹 toast、把管理器 App 连同
                 * 它的 root 服务（每个 50~70MB 的完整安卓运行时）拉起来一个且不回收，
                 * 半小时攒了 33 个，1GB 内存被吃光、整机 swap 抖动卡死。
                 * 刚起不到 30 秒就断 = 环境有问题（多半是 su 没权限），退避到最多 60 秒；
                 * 正常读满 30 秒以上才断 = 偶发，立刻重连。
                 * 注意 Magisk 的 policies.policy 取值是 1=拒绝、2=允许，别再写反。
                 */
                if (System.currentTimeMillis() - startedAt < 30000) {
                    backoff = Math.min(backoff * 2, 60000);
                } else {
                    backoff = 2000;
                }
                try { Thread.sleep(backoff); } catch (Exception ignored) {}
            }
        }});
        t.setDaemon(true);
        t.start();
    }

    void handle(final String text) {
        exec.submit(new Runnable() { public void run() {
          final int myH = handleAbort;
          try {
            try {
                reloadConfigIfChanged();
                if (xz != null) xz.interrupt("local-cmd");
                Log.i(TAG, "query: " + text);
                lastQuery = text;
                lastQueryAt = System.currentTimeMillis();
                if (sleeping()) {
                    // 告别后的静默期：听见了也不接，一个字都不回。
                    // 留一个语音出口，免得静默期想用它却叫不动。
                    if (text.contains("醒醒") || text.contains("起来") || text.contains("别睡了")
                            || text.contains("取消") || text.contains("恢复")) {
                        sleepUntil = 0;
                        wakeSeenAt = System.currentTimeMillis();
                        Log.i(TAG, "sleep: resume by voice -> " + text);
                        say("我在。");
                    } else {
                        Log.i(TAG, "sleep: ignore -> " + text);
                    }
                    return;
                }
                if (isGoodbye(text)) { awaitingOfficial = false; doGoodbye(); return; }
                if (text.contains("换个话题") || text.contains("重新开始") || text.contains("清除记忆") || text.contains("忘记之前")) {
                    awaitingOfficial = false;
                    chatHistory = new JSONArray();
                    speak("好的，我们重新开始。");
                    return;
                }
                if (isVolumeControl(text)) { awaitingOfficial = false; doVolumeControl(text); return; }
                // 「打开XX」：只有后面跟着认识的应用名才接，不会抢点播 / 闲聊
                if (handleAppOpen(text)) { awaitingOfficial = false; return; }
                // 「听到哪了 / 第几集了」：查询类，先接住再谈控制 ——
                // 落到后面就会被 LLM 判成闲聊（实测回「我这边没在播放什么」），
                // 也会和电影控制里的「跳到第几集」抢话
                if (nowPlayingQuery(text)) { awaitingOfficial = false; return; }
                if (quarkAppControl(text)) { awaitingOfficial = false; return; }
                if (genericAppControl(text)) { awaitingOfficial = false; return; }
                // 有声书在放时，「快进 15 秒 / 下一集 / 继续」归它，
                // 不能落到 isControl（那里只有歌的上一首下一首）
                if (audioControl(text)) { awaitingOfficial = false; return; }
                if (isMovieControl(text)) { awaitingOfficial = false; doMovieControl(text); return; }
                if (isControl(text)) { awaitingOfficial = false; doControl(text); return; }
                if (isTvControl(text)) { awaitingOfficial = false; doTvControl(text); return; }
                if (isTv(text)) { awaitingOfficial = false; handleTv(text); return; }
                // 听书：必须在 isMusic 之前 —— 「播放评书」含「播放」，会被 isMusic 捞走
                if (isAudioBook(text)) { awaitingOfficial = false; handleAudioBook(text); return; }
                // 关键词漏掉的交给模型判一次：「放个万妖图录传」里没有「短剧」二字，
                // isDrama 会放过它，接着被 isMovie 的宽口径捞走，拿去苹果 CMS 搜
                // 短剧当然搜不到；生僻剧名还会被 ASR 写成谐音（图录 → 屠龙）。
                // 判出类型就以模型为准；判成闲聊/问答时也别再让关键词去猜片名，
                // 「我看不懂这个」里的「看」不该当成点播。
                String route = llmRoute(text);
                boolean routeDone = false;
                if (route.length() > 0) {
                    int bar = route.indexOf('|');
                    String it = bar > 0 ? route.substring(0, bar) : route;
                    String ti = bar > 0 ? route.substring(bar + 1) : "";
                    if (it.equals("drama")) {
                        awaitingOfficial = false;
                        handleDrama(text, ti);
                        return;
                    }
                    if (it.equals("movie")) {
                        awaitingOfficial = false;
                        handleMovie(text);
                        return;
                    }
                    if (it.equals("music")) {
                        awaitingOfficial = false;
                        if ("official".equals(cfg("music_mode", "self"))) return;
                        handleMusic(text);
                        return;
                    }
                    routeDone = true;   // 模型说不是点播，压住下面的关键词判断
                }
                // 但点名了片源就是在点片，模型判成 chat 也不作数：
                // 它偶尔把「百度网盘的三国演义」当成在聊网盘，回一句「百度网盘可以
                // 存东西」就完了。片源词是很硬的信号，优先级高于模型的 chat 判断。
                if (routeDone && (isBaidu(text) || isQuark(text) || isYoutube(text))) {
                    Log.i(TAG, "source named, force movie: " + text);
                    awaitingOfficial = false;
                    handleMovie(text);
                    return;
                }
                // 短剧要排在电影前面：「我想看短剧万妖图录传」也含「看」，
                // 落到 isMovie 里会拿去苹果CMS源搜，那边没有短剧。
                if (!routeDone && isDrama(text)) { awaitingOfficial = false; handleDrama(text); return; }
                if (!routeDone && isMovie(text)) { awaitingOfficial = false; handleMovie(text); return; }
                if (!routeDone && isMusic(text)) {
                    awaitingOfficial = false;
                    // music_mode=official：放歌整体交给天猫精灵自带技能（酷狗曲库 + 原生播放器），
                    // 我们不插手，避免两个播放器抢音频焦点导致互相打断。
                    if ("official".equals(cfg("music_mode", "self"))) return;
                    handleMusic(text);
                    return;
                }
                boolean wasPlaying = music.isPlaying();
                if (wasPlaying) music.pause();
                // 实时数据类问题（天气/股票/限行等）交给天猫精灵官方技能，
                // 从 logcat 读它生成的答复文字，再用我们的 TTS 播报。
                if (shouldUseOfficial(text)) {
                    boolean got = waitAndSpeakOfficial();
                    if (got) {
                        Log.i(TAG, "reply source: official");
                        if (wasPlaying) music.resume();
                        return;
                    }
                    Log.i(TAG, "official timeout, fallback to LLM");
                } else {
                    // 非官方技能问题，立刻关闭收集窗口，避免误收精灵的闲聊
                    awaitingOfficial = false;
                }
                String reply = askLLM(text);
                // 大模型这趟可能跑了一两秒，期间若官方抢播已经被我们接管，
                // 这句闲聊就不该再念出来（会盖住/拖慢点播）
                if (myH != handleAbort) { Log.i(TAG, "reply superseded by movie hijack, skip"); return; }
                Log.i(TAG, "reply: " + reply);
                speak(reply);
                if (wasPlaying) music.resume();
            } catch (Exception e) {
                Log.e(TAG, "handle", e);
                try { speak("抱歉，出错了。"); } catch (Exception ignored) {}
            }
          } finally {
                awaitingOfficial = false;
          }
        }});
    }

    // ==================== 电视直播 ====================

    /** 电视直播相关说法：包含「电视」「直播」「卫视」「台」等，或含已知频道名 */
    boolean isTv(String t) {
        if (t == null) return false;
        // 明确排除：点歌、天气等
        if (t.contains("天气") || t.contains("气温")) return false;
        if (t.contains("电视机") && !t.contains("看")) return false;
        // 「电视剧」是点播不是直播：「我要看狂飙这部电视剧」里的「电视」不能拿去猜频道
        String s = t.replace("电视剧", "");
        boolean key = s.contains("电视") || s.contains("直播") || s.contains("卫视")
                || s.contains("看台") || s.contains("换台") || s.contains("频道")
                || s.contains("新闻联播") || s.contains("珠江台") || s.contains("广东台")
                || s.contains("体育台") || s.contains("少儿台");
        if (key) return true;
        // 直接说出频道名，如「广东卫视」（已由上一条覆盖）、「广州综合」「大湾区卫视」
        if (live != null) {
            for (String name : live.channels.keySet()) {
                if (s.contains(name)) return true;
            }
        }
        return false;
    }

    // ---------------- 电影点播 ----------------

    /** 影视搜索服务地址，可在 config.json 的 movie_service 里改 */
    String movieService() { return cfg("movie_service", "http://192.168.2.221:8897"); }

    /**
     * 服务地址的静态出口：短剧换季时 TvActivity 要自己再去问一次服务，
     * 它拿不到 Service 实例，只能读这里（点播流程开始时已经写过一次）。
     */
    static volatile String serviceBase = "http://192.168.2.221:8897";

    static String movieServiceStatic() { return serviceBase; }

    /**
     * 是不是「看电影」这类请求。
     * 注意顺序：电视（isTv）先判定，所以「看广东卫视」不会被当成电影。
     */
    boolean isMovie(String t) {
        if (t == null) return false;
        if (t.contains("天气") || t.contains("气温") || t.contains("歌")) return false;
        if (isDrama(t)) return false;      // 短剧有自己的流程
        if (isYoutube(t)) return true;     // 「放个油管视频」不含「看」也要接住
        // 「我要夸克网盘的沙丘2」「百度网盘里的沙丘2」——连动词都没有，但这就是点片
        if (isQuark(t) || isBaidu(t)) return true;
        if (t.contains("电影") || t.contains("影片") || t.contains("片子")) return true;
        // 「我想看流浪地球」这类说法不含「电影」二字，但显然是在点片。
        // 电视、电视频道已在 isTv 里先一步拦掉，这里不会误伤。
        if (t.contains("想看") || t.contains("要看")) return true;
        // 「我要流浪地球」——连「看」都没有，但这就是在点片。
        // 这是官方抢播优酷最常见的说法，必须接住，否则我们只会闲聊。
        if (wantsTitle(t)) return true;
        // 「看部剧」「放个片」
        return (t.contains("看") || t.contains("播放") || t.contains("放"))
                && (t.contains("部") || t.contains("片"));
    }

    /** 「我要X」「我想X」里的 X 像不像片名（排除明显不是片名的诉求） */
    boolean wantsTitle(String t) {
        String rest = null;
        for (String p : new String[]{"我要看", "我想看", "我要", "我想", "想要", "来一部", "来部", "来个"}) {
            if (t.startsWith(p)) { rest = t.substring(p.length()); break; }
        }
        if (rest == null) return false;
        rest = rest.trim();
        if (rest.length() < 2 || rest.length() > 20) return false;
        String[] no = {"听", "歌", "音乐", "电视", "卫视", "电台", "广播", "新闻", "故事",
                "笑话", "睡", "关灯", "开灯", "空调", "知道", "问", "为什么", "怎么", "什么"};
        for (String k : no) if (rest.contains(k)) return false;
        return true;
    }

    /**
     * 从话里取片名。
     * 只剥离开头的动词短语，不逐个删字 —— 否则「看不见的客人」会被剥成「不见的客人」。
     */
    String extractMovieName(String t) {
        String s = t == null ? "" : t.trim();
        String[] pre = {
            "我想看个电影", "我想看电影", "我想看部电影", "我要看个电影", "我要看电影", "我要看部电影",
            "我想看个", "我想看部", "我要看个", "我要看部",
            "我想看", "我要看", "我想", "我要", "想要看", "想要",
            "帮我找一下", "帮我找", "帮我放", "帮我", "给我放", "给我",
            "播放电影", "播放影片", "播放", "放个电影", "放一下", "看一下",
            "看个电影", "看部电影", "看个", "看部", "看",
            "来一部", "来部", "来个", "来一个"
        };
        for (String p : pre) {
            if (s.startsWith(p)) { s = s.substring(p.length()).trim(); break; }
        }
        // 只从尾部剥指代词。以前是无脑 replace("电影","")，
        // 结果「战狼这部电影」被剥成「战狼这部」，搜出来全是别的片子。
        // 用尾剥也保住了《这个杀手不太冷》这类把指示词放在片名里的情况。
        String[] tail = {
            "这部电影", "那部电影", "这部影片", "那部影片", "这部片子", "那部片子",
            "这个电影", "那个电影", "这部片", "那部片", "这个片", "那个片",
            "电影", "影片", "片子", "电视剧", "这部剧",
            "这部", "那部", "一部"
        };
        boolean cut = true;
        while (cut) {
            cut = false;
            for (String x : tail) {
                // 允许剥到空：「我想看一部电影」剥完只剩「一部」，
                // 留着它去搜会搜到《一部喜剧》，不如判定为没给片名。
                if (s.endsWith(x) && s.length() >= x.length()) {
                    s = s.substring(0, s.length() - x.length()).trim();
                    cut = true;
                    break;
                }
            }
        }
        s = s.replaceAll("\\s+", "").trim();
        String[] junk = {"一部", "这个", "那个", "这部", "那部", "个", "部"};
        for (String j : junk) if (s.equals(j)) return "";
        return s.length() < 2 ? "" : s;   // 单字不可能是片名
    }

    /** 电影/短剧播放中的控制词（暂停/继续/停止，短剧还有上一集/下一集/跳到第几集） */
    boolean isMovieControl(String t) {
        if (t == null) return false;
        // 两种可能在放：我们自己的播放器，或者红果（地址存过就认为可能在放）
        if (!TvActivity.isMoviePlaying() && !hgKnown()) return false;
        if (t.contains("吗") || t.contains("怎么") || t.contains("为什么")) return false;
        if (t.contains("下一集") || t.contains("下一節") || t.contains("下一节")
                || t.contains("上集") || t.contains("下集") || t.contains("跳过")) return true;
        if (episodeOf(t) > 0) return true;
        if (t.contains("快进") || t.contains("快退") || t.contains("前进") || t.contains("倒退")) return true;
        if (t.length() > 14) return false;
        // 句子里点了片源（「播放百度网盘的三国演义」），那是换片，不是控制
        if (isBaidu(t) || isQuark(t) || isYoutube(t)) return false;
        if (t.contains("暂停") || t.contains("继续") || t.contains("停止")
                || t.contains("关掉") || t.contains("关闭") || t.contains("退出") || t.contains("别看了")) return true;
        // 剩下的情况里，光说「播放」「放吧」「接着放」是继续；「播放三国演义」是点播。
        // 以前这里见「播放」二字就 return true，正在放片时说「播放XX」永远只会继续，
        // 换不了片 —— 用户只能先说「退出」再说片名。
        String rest = t.replaceAll("^(继续|接着|帮我|给我|请|麻烦|再)+", "")
                .replaceAll("^(播放|放|看)", "").trim();
        if (rest.length() == 0) return t.contains("播放") || t.contains("放") || t.contains("看");
        return rest.matches("^(吧|啊|呀|呗|一下|一点|会儿|电视|视频|电影|片子|这个|那个)$");
    }

    void doMovieControl(String t) {
        try {
            // 我们自己的播放器没在放，就看看是不是红果在放。红果在电视上是独立
            // 一个 App，控制词得走它的遥控台；落到下面那几个分支（碰 TvActivity、
            // 发媒体键）全是空转。
            if (!TvActivity.isMoviePlaying()) {
                String base = hgProbe();
                if (base.length() == 0) base = hgUrlFromHeap();
                if (base.length() > 0) { hgBaseCache = base; hgPrefSet("hg_base", base); }
                if (base.length() > 0 && hgIsActive(base)) { hongguoControl(base, t); return; }
                Log.i(TAG, "movieControl: nothing playing (hg base=" + base.length() + ")");
                return;
            }
            if (t.contains("停止") || t.contains("关掉") || t.contains("关闭")
                    || t.contains("退出") || t.contains("别看了")) {
                // 先把媒体流重新压回去，nPlayer 我们关不掉，但能立刻掐掉声音
                musicUnlockUntil = 0;
                silenceStreams();
                TvActivity.closeMovie();
                sendMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE);
                say("已停止。");
                return;
            }
            // 短剧专用：上一集 / 下一集
            if (t.contains("下一集") || t.contains("下集") || t.contains("跳过")) {
                String r = TvActivity.skipEpisode(true);
                if (r != null) say(r);
                return;
            }
            if (t.contains("上集") || t.contains("上一集")) {
                String r = TvActivity.skipEpisode(false);
                if (r != null) say(r);
                return;
            }
            String r = TvActivity.togglePause();
            if (r != null) say(r);
        } catch (Exception e) { Log.e(TAG, "movieControl", e); }
    }

    /** 给第三方播放器发媒体键（nPlayer 停不掉进程，但能试暂停） */
    void sendMediaKey(int code) {
        try {
            AudioManager am2 = (AudioManager) getSystemService(AUDIO_SERVICE);
            am2.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, code));
            am2.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, code));
        } catch (Exception e) { Log.w(TAG, "mediaKey", e); }
    }

    /** 处理看电影请求：搜片 -> 取直链 -> 全屏播放 */
    void handleMovie(String text) throws Exception {        // 片名先用大模型抽，失败再退回规则切词（网络断了也还能用）
        serviceBase = movieService();
        // 「用夸克网盘放沙丘2」里的「夸克网盘」不是片名，先剔掉再交给模型抽，
        // 否则抽出来的标题会带上源头名字，搜什么都搜不到。
        boolean wantBaidu = isBaidu(text);
        boolean wantQuark = !wantBaidu && isQuark(text);
        String clean = stripSourceWords(text);
        // 集数单独抽出来（「三国演义第三集」）。留着它会拼进片名去搜，
        // 「三国演义第三集」当关键词是搜不到东西的。
        int wantEp = episodeOf(clean);
        if (wantEp > 0) {
            String t2 = clean.replaceAll("第\\s*([0-9]+|[零一二三四五六七八九十百两]+)\\s*[集话話期]", " ").trim();
            if (t2.length() > 0) clean = t2;
        }
        String kw = llmExtractTitle(clean);
        if (kw.length() == 0) kw = extractMovieName(clean);
        if (kw.length() == 0) { speak("你想看什么电影？"); return; }
        /*
         * 片名恰好就是个 App 名 → 用户说的是 App，不是片子，开 App 就完了。
         *
         * 2026-12-03 实测：「红果短剧」被模型判成 movie|红果，服务端真去网盘搜「红果」，
         * 捞到一个 47 个视频的野分享，把它的 1.mp4 转存改名成 /2026/12/03/红果.mp4 ——
         * 既播不出来，还往网盘里塞垃圾（西游记那套 18.5GB 也是这么重复转存了两份）。
         * 点名了片源（网盘/夸克/油管）的不算，那种是用户真要在某个源里找片。
         */
        String appOnly = appAliasExact(kw);
        if (appOnly != null && !wantBaidu && !wantQuark && !isYoutube(text)) {
            Log.i(TAG, "movie title is an app name, open app instead: " + kw + " -> " + appOnly);
            say("正在打开" + labelOf(appOnly, kw) + "。");
            openTarget(appOnly, labelOf(appOnly, kw));
            return;
        }
        movieFlowAt = System.currentTimeMillis();
        // 电影还是电视剧：说了「第N集」的肯定是剧集，否则问大模型（问不出来给 -1，
        // 服务端退回按分享里的文件猜）。剧集会整套转存，换集才不用再等一次转存。
        int isSeries = wantEp > 0 ? 1 : llmIsSeries(kw);
        // 大模型顺手给的别名（英文名/港台译名），网盘分享里文件名常是这些
        String aliases = wantEp > 0 ? "" : llmAliases;
        Log.i(TAG, "series=" + isSeries + " (" + kw + ")" + (aliases.length() > 0 ? " alias=" + aliases : ""));

        // 明确说 YouTube/油管 才走这条：YouTube 上没有院线片，搜「沙丘2」只会
        // 拿到预告和影评，播了就是坑，所以不做默认兜底。
        if (isYoutube(text)) { playYoutube(kw); return; }
        // 电视上装了夸克网盘 TV 版就让它自己播：1080p、带字幕、能拖，比我们
        // 代理非会员那路 480p 转码流稳。失败（没装/没登录/列表里找不到）再走 API。
        if (wantQuark && playQuarkApp(kw)) return;
        // 百度网盘同理：电视上装了 App 就直接让 App 播。服务端负责「搜片 → 转存到
        // /年/月/日 → adb 点开」，走的还是同一个号，所以转存过去立刻就能看见。
        if (wantBaidu && playBaiduApp(kw, wantEp, isSeries, false, aliases)) return;
        // 2026-12-03 起**电影默认走百度网盘 App**：采集站的 m3u8 在这台 1GB 内存的
        // 机器上实在带不动（每片一次 TLS 握手、源站还经常 502），实测黑屏转圈，
        // 用户决定放弃。想改回采集站在 config.json 里设 movie_default=cm。
        boolean baiduDefault = !wantQuark && !wantBaidu
                && "baidu_app".equals(cfg("movie_default", "baidu_app"))
                && "1".equals(cfg("baidu_app", "1"));
        if (baiduDefault) {
            if (playBaiduApp(kw, wantEp, isSeries, false, aliases)) return;
            // 网盘 App 这条链路没播出来（没搜到 / 电视正忙 / 服务没响应）：不退回 m3u8，
            // 把原因说清楚，让用户决定换一部还是等会儿再说一次。
            Log.i(TAG, "baidu_app default path failed: " + kw + " | " + bdappFail);
            musicUnlockUntil = 0;
            TvActivity.closeUi();
            if (TvActivity.instance == null) silenceStreams();
            say(bdappFail.length() > 0 ? bdappFail : ("百度网盘暂时播不了" + kw + "，稍后再试。"));
            return;
        }
        // 点名百度网盘但 App 链路失败：说明原因后仍退到 /bd.mp4 代理那条（同一个号，限速）
        if (wantBaidu && bdappFail.length() > 0) Log.i(TAG, "bdapp fallback to proxy: " + bdappFail);

        // 搜索通常要几秒，先给个等待画面，否则用户会以为没反应
        try { TvActivity.openLoading(this, "正在查找：" + kw); } catch (Exception ignored) {}

        // 只放开两分钟：够搜索 + 起播。之后由 TvActivity 的电影模式维持解锁，
        // 关掉播放器就立刻恢复静音（以前是 4 小时，片看完了官方声音全漏出来）。
        musicUnlockUntil = System.currentTimeMillis() + 2 * 60 * 1000L;
        silenceStreams();

        if (music.isActive()) music.stop();
        if (live != null) { try { live.stop(); } catch (Exception ignored) {} }

        MovieClient client = new MovieClient(movieService());
        // 语音里点名了网盘，就**只**用那一家，全程不换源。
        //
        // 以前是「点名优先、搜不到偷偷换采集站」：用户说「百度网盘的三国演义」，
        // 百度那边没搜到就静悄悄换成采集站播了 —— 播是播出来了，但他要的是网盘里
        // 那一份，换了他看不出来，还以为网盘里真有。所以点名即锁定，没搜到就直说
        // 没搜到，把选择权还给他（想去别的源，再说一句不带网盘的话）。
        //
        // 没点名时才走「采集站优先 → 夸克兜底」那套；movie_quark_first=1 可全局反过来。
        boolean netDisk = wantBaidu || wantQuark;
        boolean quarkFirst = wantQuark || (!netDisk && "1".equals(cfg("movie_quark_first", "0")));
        List<MovieClient.Item> items;
        if (wantBaidu) {
            try { TvActivity.openLoading(this, "正在百度网盘找：" + kw); } catch (Exception ignored) {}
            items = client.searchBaidu(kw, wantEp);
            if (items.isEmpty()) Log.i(TAG, "baidu miss (locked, no fallback): " + kw);
        } else if (quarkFirst) {
            if (wantQuark) { try { TvActivity.openLoading(this, "正在网盘找：" + kw); } catch (Exception ignored) {} }
            items = client.searchQuark(kw);
            if (items.isEmpty()) Log.i(TAG, "quark miss (locked, no fallback): " + kw);
        } else {
            items = client.search(kw);
        }
        // 按模型给的片名没搜到，用规则切出来的再试一次（两边都可能有偏差）
        if (items.isEmpty()) {
            String alt = extractMovieName(clean);
            if (alt.length() > 0 && !alt.equals(kw)) {
                Log.i(TAG, "movie retry with rule title: " + alt);
                items = wantBaidu ? client.searchBaidu(alt, wantEp)
                        : (wantQuark ? client.searchQuark(alt) : client.search(alt));
                // 点名网盘时不能在这儿换源，否则前面那把锁形同虚设
                if (items.isEmpty() && !netDisk) items = client.search(alt);
            }
        }
        // 采集站没有的片，最后走夸克网盘。慢一些（要转存），但覆盖的是采集站缺的那部分，
        // 代价是非会员只能 480p —— 所以放在最后，不跟正常片源抢时间。
        // 点名了百度就跳过：他要的是百度那份，不能拿夸克的顶替。
        if (items.isEmpty() && !quarkFirst && !netDisk) {
            Log.i(TAG, "movie not in vod, try quark: " + kw);
            try { TvActivity.openLoading(this, "采集站没有，正在找网盘：" + kw); } catch (Exception ignored) {}
            items = client.searchQuark(kw);
            if (!items.isEmpty()) Log.i(TAG, "movie quark hit: " + items.get(0).name);
        }
        if (items.isEmpty()) {
            Log.i(TAG, "movie not found: " + kw);
            musicUnlockUntil = 0;
            // 点名网盘时说清是「哪家没找到」：不然用户会以为全网都没有
            String where = wantBaidu ? "百度网盘里" : (wantQuark ? "夸克网盘里" : "");
            if (where.length() > 0) {
                say(where + "没找到" + kw + "。要去别的地方找，再说一遍不带网盘名就行。");
            } else {
                say("没找到" + kw + "，换个说法试试。");
            }
            TvActivity.closeMovie();
            if (TvActivity.instance == null) silenceStreams();
            return;
        }

        // 搜「战狼」会同时回来《战狼2》《战狼之父亲归来》《战狼犬》，谁才是用户要的那部由模型判断。
        // 但首条标题跟片名完全一致时显而易见，省掉这趟调用（少等一两秒）。
        MovieClient.Item it;
        int pick = -1;
        if (items.get(0).name.equals(kw)) {
            it = items.get(0);
            pick = 0;
            Log.i(TAG, "exact title match, skip pick");
        } else {
            pick = llmPickItem(kw, items);
            if (pick >= 0 && pick < items.size()) {
                it = items.get(pick);
            } else if (pick == -2) {
                it = items.get(0);          // 模型不可用：退回服务端排好的第一条
                pick = 0;
            } else {
                // 模型说一条都不像。这时信它：宁可回「没找到」，也不能把《英雄秀》
                // 当成《英雄》播出去（标题里只是恰好带着片名两个字）。
                it = null;
            }
        }
        if (it == null) {
            Log.i(TAG, "movie no plausible match for: " + kw + " | top=" + items.get(0).name);
            musicUnlockUntil = 0;
            say("没找到" + kw + "，换个说法试试。");
            TvActivity.closeMovie();
            if (TvActivity.instance == null) silenceStreams();
            return;
        }

        // 片名对上了不代表线路是活的：采集站的直链经常 404 或返回一段 HTML。
        // 交给播放器才发现（nPlayer 弹「此文件不可播放」）就白等了，所以先探一下，
        // 播不了就换下一个源的同名片。
        it = pickPlayable(items, pick, 6, kw);
        if (it == null) {
            Log.i(TAG, "movie no playable link for: " + kw);
            musicUnlockUntil = 0;
            say("没找到" + kw + "，换个说法试试。");
            TvActivity.closeMovie();
            if (TvActivity.instance == null) silenceStreams();
            return;
        }

        Log.i(TAG, "movie: " + it.label() + " | " + it.source + " | " + it.url);
        boolean fromQuark = it.url.contains("/qc.m3u8");
        boolean fromBaidu = it.url.contains("/bd.mp4");
        if (MovieClient.looksLikeSeries(it)) {
            say("找到" + it.label() + "，从" + it.epName + "开始。");
        } else if (wantBaidu && !fromBaidu) {
            say("百度网盘里没有，用片源播放" + it.label() + "。");
        } else if (wantQuark && !fromQuark) {
            // 用户点名了网盘，但实际播的是采集站 —— 说清楚，免得他以为网盘通了
            say("网盘里没有，用片源播放" + it.label() + "。");
        } else if (fromBaidu) {
            // 非会员限速是个硬事实，先报数字再播，用户拖进度条卡住时才知道不是坏了
            int kb = (int) Math.round(it.mbps * 1024);
            String ep = epLabel(it.epName);
            if (it.mbps > 0 && it.mbps < 0.15) {
                // 0.04MB/s 对 1.5GB 一集的剧是放不动的：比码率低一个数量级，
                // 与其让他盯着转圈，不如先把话说死
                say("正在从百度网盘播放" + it.label() + ep + "，这个号被限到每秒" + kb
                        + "KB，比片子码率低，会一直卡。要顺畅得开会员，或者换夸克。");
            } else if (it.mbps > 0 && it.mbps < 0.3) {
                say("正在从百度网盘播放" + it.label() + ep + "，限速每秒" + kb
                        + "KB，是边下边放，快进要等一会儿。");
            } else {
                say("正在从百度网盘播放" + it.label() + ep + "。");
            }
        } else if (fromQuark) {
            say("正在从网盘播放" + it.label() + "。");
        } else {
            say("正在播放" + it.label() + "。");
        }
        // 夸克的代理列表分片要带 cookie，只有 nPlayer 配合服务端代理最稳
        // （实测 166 分钟整片直接拖得动）；百度的整片 mp4 也走它：只有 nPlayer
        // 会老实按 Range 边下边播，内置播放器遇到慢源容易直接放弃。
        //
        // 采集站的 /hls 反过来 —— 先给内置播放器：分片已经由服务端代理成局域网
        // 地址（/hs/<pid>/<n>.ts），MediaPlayer 拿得到完整绝对地址就能播，而且
        // 这样语音暂停/继续还能用。解不了 12 秒看门狗会自动转 nPlayer（之前那
        // 个「空等 110 秒」是分片路径没补全导致的，现在不会了）。
        if (it.url.contains("/qc.m3u8") || it.url.contains("/bd.mp4")) {
            TvActivity.openExternal(this, it.url);
        } else {
            TvActivity.openUrl(this, it.name, it.url);
        }
    }

    /**
     * 让电视上的百度网盘 App 自己播。
     *
     * 服务端负责「搜片 → 转存到 /2026/12/02 这样的当天目录 → 用 adb 在 App 里
     * 一层层点进去」，播放交给 App 自己：这个号是 SVIP，App 里是满速原画。
     *
     * 为什么不再用 /bd.mp4 那条代理：非会员只有 0.14MB/s，而一集 1.5GB、
     * 码率 0.23MB/s —— 边下边放十几分钟必卡，只能当兜底。
     */
    /** 上一次 playBaiduApp 失败的原因（已经是对用户说的话），空表示没失败 */
    String bdappFail = "";

    boolean playBaiduApp(String kw, int ep) { return playBaiduApp(kw, ep, -1, false); }

    boolean playBaiduApp(String kw, int ep, int series) { return playBaiduApp(kw, ep, series, false); }

    /**
     * @param series 1 剧集（服务端整套转存到同一目录，换集不用再转）0 电影（只转一个文件）
     *              -1 没判断出来（服务端按分享里的文件自己猜）。见 llmIsSeries
     * @param quick  换集用：不弹「正在找」的等待画面，并告诉服务端先走快速通道。
     *              等待画面是一个全屏 Activity，会把网盘 App 盖住；服务端一看前台
     *              不是网盘，就只能强停重启、从根目录一层层点回去（40 秒起）。
     *              不弹它，网盘停在原地，服务端按一次返回回列表直接点下一集。
     */
    boolean playBaiduApp(String kw, int ep, int series, boolean quick) { return playBaiduApp(kw, ep, series, quick, ""); }

    /**
     * @param aliases 大模型给的别名（逗号分隔），服务端拿它去对分享里的文件名
     */
    boolean playBaiduApp(String kw, int ep, int series, boolean quick, String aliases) {
        bdappFail = "";
        // 「长津湖二」→「长津湖2」：服务端搜分享用的是这个词，中文数字搜不到（见 normalizeSequel）
        kw = normalizeSequel(kw);
        if (!"1".equals(cfg("baidu_app", "1"))) { bdappFail = "百度网盘播放已关闭。"; return false; }
        try {
            if (!quick) {
                try { TvActivity.openLoading(this, "正在百度网盘找：" + kw); } catch (Exception ignored) {}
            }
            musicUnlockUntil = System.currentTimeMillis() + 2 * 60 * 1000L;
            silenceStreams();
            // 从听书切到看片：先落盘进度
            if (audioBook.length() > 0) { saveAudioProgress(); audioBook = ""; audioSeq++; }
            if (music.isActive()) music.stop();
            if (live != null) { try { live.stop(); } catch (Exception ignored) {} }

            String url = movieService() + "/bdapp/play?wd=" + URLEncoder.encode(kw, "UTF-8")
                    + "&ep=" + ep + (series >= 0 ? "&series=" + series : "")
                    + (quick ? "&quick=1" : "")
                    + (aliases != null && aliases.length() > 0 ? "&alias=" + URLEncoder.encode(aliases, "UTF-8") : "");
            String body = httpBody(url, 8192, 180000);
            if (body == null) { bdappFail = "电影服务没响应，稍后再试。"; Log.i(TAG, "bdapp: 服务端没响应"); return false; }
            JSONObject j = new JSONObject(body);
            if (!j.optBoolean("ok")) {
                String msg = j.optString("msg");
                Log.i(TAG, "bdapp miss: " + msg + " | " + body);
                boolean busy = j.optBoolean("busy") || msg.contains("忙") || msg.contains("等它结束");
                if (busy) {
                    bdappFail = "网盘正在忙，等它播完这一次再说。";
                } else {
                    // 找不到就停：关掉等待画面，并让服务端把网盘 App 整个退出，
                    // 不让它留在前台（转圈时吃 88% CPU + 160MB 内存）
                    if (msg.contains("没有") || msg.contains("没找到") || msg.contains("没搜到")) {
                        bdappFail = "百度网盘里没找到" + kw + "。";
                    } else {
                        bdappFail = "百度网盘播放没成功：" + msg + "。";
                    }
                    TvActivity.closeUi();
                    stopBaiduApp();
                }
                return false;
            }
            Log.i(TAG, "bdapp ok: " + j.optString("file"));
            // 记下片名和真实集号，「下一集 / 上一集」要用。no 由服务端从文件名里抠
            // （电影是 0）；老服务端不回 no 时自己从 ep 文本里再抠一次兜底
            bdAppTitle = kw;
            int no = j.optInt("no", 0);
            if (no <= 0) {
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("第\\s*0*(\\d{1,3})\\s*[集话]").matcher(j.optString("ep"));
                if (m.find()) no = Integer.parseInt(m.group(1));
            }
            bdAppNo = no;
            bdAppUntil = System.currentTimeMillis() + 3 * 60 * 60 * 1000L;
            // 网盘 App 已经盖到前面了，等待画面收掉，免得退出网盘后看到一张定格的「正在找」
            TvActivity.closeUi();
            // 复用夸克那套「App 自己在放」的窗口：控制词转成遥控器键，
            // /qapp/key 其实就是 input keyevent，对哪个播放器都管用。
            quarkAppUntil = System.currentTimeMillis() + 3 * 60 * 60 * 1000L;
            quarkAppGrace = System.currentTimeMillis() + 60 * 1000L;
            say("正在百度网盘播放" + shortTitle(j.optString("name"), kw) + "。");
            return true;
        } catch (Exception e) {
            bdappFail = "百度网盘播放出了点问题，稍后再试。";
            Log.w(TAG, "bdapp failed", e);
            return false;
        }
    }

    /** 让服务端把网盘 App 整个退出（force-stop）。找不到片时就走这里，不让它留在前台转圈。 */
    void stopBaiduApp() {
        quarkAppUntil = 0;
        bdAppUntil = 0;
        new Thread(new Runnable() { public void run() {
            try { httpText(movieService() + "/bdapp/exit", 2048, 8000); }
            catch (Exception e) { Log.w(TAG, "bdapp exit fail", e); }
        }}).start();
    }

    /**
     * 返回上一步：让服务端在网盘里按返回键退一层（播放页 → 文件列表，列表页 → 上一层
     * 目录），**不关 App**。播到一半想回列表看一眼、或者想换一部再点，用这个；
     * 「退出百度网盘」才是 force-stop。
     */
    boolean backBaiduUi() {
        try {
            String body = httpText(movieService() + "/bdapp/back", 2048, 25000);
            Log.i(TAG, "bdapp back: " + body);
            JSONObject j = new JSONObject(body == null ? "{}" : body);
            if (!j.optBoolean("ok")) {
                say(j.optString("msg", "退不回去了。"));
                return true;
            }
            String at = j.optString("at");
            if (at.length() > 0 && !at.matches("\\d+")) {
                say("好，回到" + at + "了。");
            } else {
                say("好，退回上一层了。");
            }
            return true;
        } catch (Exception e) {
            Log.w(TAG, "bdapp back failed", e);
            say("退不回去，稍后再试。");
            return true;
        }
    }

    /**
     * 百度网盘换集（「下一集 / 上一集」）。
     *
     * 剧集是整套转存在同一个目录里的，换集不用再转存：服务端在网盘里找到
     * 「剧名 第N集」直接点开。网盘 App 这时就停在那个目录（或正在播它里面的
     * 文件），所以走快速通道 —— 这里不弹等待画面，服务端按一次返回回列表、
     * 点下一集，二十秒左右；条件不满足它会自己退回重启 App 的完整流程。
     * 集号用服务端回的真实集号加减：请求里的 ep=0 表示「第一集」，拿它加 1 还是
     * 第一集。
     */
    boolean switchBaiduEpisode(boolean next) {
        final int cur = bdAppNo;
        final String title = bdAppTitle;
        if (cur <= 0) { say("这部不是剧集，没有分集。"); return true; }
        final int target = cur + (next ? 1 : -1);
        if (target < 1) { say("已经是第一集了。"); return true; }
        Log.i(TAG, "bdapp switch ep: " + title + " " + cur + " -> " + target);
        say(next ? ("好，第" + target + "集。") : ("好，回到第" + target + "集。"));
        // playBaiduApp 要等服务端找片 + 点开，别堵着语音分发线程
        new Thread(new Runnable() { public void run() {
            if (!playBaiduApp(title, target, 1, true)) {
                Log.w(TAG, "bdapp switch failed: " + bdappFail);
                musicUnlockUntil = 0;
                TvActivity.closeUi();
                if (TvActivity.instance == null) silenceStreams();
                say(bdappFail.length() > 0 ? bdappFail : "换集没成功，稍后再试。");
            }
        }}).start();
        return true;
    }

    /**
     * 让电视上的夸克网盘 App 自己播。
     *
     * 和 API 代理那条的区别：服务端仍然负责「搜片 + 转存」（7 秒，靠接口），
     * 但**播放交给 App**（PC 端用 adb 在列表里点开那个文件，约 16 秒）。
     * 换来的是 1080p + 字幕 + 能拖，而不是非会员的 480p 转码流。
     *
     * 任何一步失败都返回 false，让调用方退回原来的 API 链路 —— 宁可慢，不能不出画面。
     */
    boolean playQuarkApp(String kw) {
        if (!"1".equals(cfg("quark_app", "1"))) return false;
        try {
            try { TvActivity.openLoading(this, "正在夸克网盘找：" + kw); } catch (Exception ignored) {}
            musicUnlockUntil = System.currentTimeMillis() + 2 * 60 * 1000L;
            silenceStreams();
            // 从听书切到看片：先落盘进度
            if (audioBook.length() > 0) { saveAudioProgress(); audioBook = ""; audioSeq++; }
            if (music.isActive()) music.stop();
            if (live != null) { try { live.stop(); } catch (Exception ignored) {} }

            String url = movieService() + "/qapp/play?wd=" + URLEncoder.encode(kw, "UTF-8");
            String body = httpText(url, 8192, 90000);
            if (body == null) { Log.i(TAG, "qapp: 服务端没响应"); return false; }
            JSONObject j = new JSONObject(body);
            if (!j.optBoolean("ok")) {
                Log.i(TAG, "qapp miss: " + j.optString("msg") + " | " + body);
                return false;
            }
            Log.i(TAG, "qapp ok: " + j.optString("hit") + " | file=" + j.optString("file"));
            quarkAppUntil = System.currentTimeMillis() + 3 * 60 * 60 * 1000L;
            quarkAppGrace = System.currentTimeMillis() + 60 * 1000L;
            say("正在夸克网盘播放" + shortTitle(j.optString("name"), kw) + "。");
            return true;
        } catch (Exception e) {
            Log.w(TAG, "qapp failed", e);
            return false;
        }
    }

    /**
     * 夸克 App 自己在放片时，把控制词翻成遥控器键。
     *
     * App 的播放不进我们的播放器，TvActivity.isMoviePlaying() 是 false，原来的
     * 控制流程一个字都不会响应。所以这里单独接：满足「刚点过夸克 App」+
     * 「最近 5 分钟内确实有声音」才认，避免把「播放周杰伦」这种点播吞掉。
     */
    /**
     * 「听到哪了 / 第几集了 / 播到哪儿了 / 什么进度」——查询类语音。
     *
     * 数据源是前台 App 的 MediaSession：随身听书的 session 里
     * `metadata:size=10, description=第5集, 完美世界:多人剧版, 完美世界:多人剧版`
     * 第一段是集号、第二段是书名，state=3 表示在播、2 表示暂停（实测 2026-12-04）。
     * 精灵自己的音乐会话也长这样（description=光辉岁月, BEYOND），
     * 所以这个函数对任何有 MediaSession 的 App 都成立，不只是听书。
     *
     * 优先级说明：插在开 App 之后、控制类之前。第一次实测没接住时它落到了 LLM，
     * 回了一句「我这边没在播放什么」；而电影控制那边「跳到第几集」是真的换集，
     * 先把查询接住，控制词才不会互相抢。
     */
    boolean nowPlayingQuery(String t) {
        if (t == null || t.length() > 16) return false;
        boolean ask = t.contains("听到哪") || t.contains("听到那") || t.contains("听哪了")
                || t.contains("播到哪") || t.contains("播到那") || t.contains("放到哪")
                || t.contains("第几集") || t.contains("几集了") || t.contains("什么进度")
                || t.contains("在听什么") || t.contains("听的是什么") || t.contains("放的是什么")
                || t.contains("听的啥") || t.contains("放的啥");
        if (!ask) return false;
        // 「下一集 / 上一集 / 换一集」是控制，不是查询
        if (t.contains("下一集") || t.contains("上一集") || t.contains("换一集")
                || t.contains("换个") || t.contains("跳到")) return false;

        String pkg = foregroundPkg();
        if (pkg == null) pkg = "";
        // 桌面 / 自家界面 / 系统界面：用户可能按 HOME 退出来了还在听，照样回答
        boolean desk = pkg.length() == 0 || pkg.equals(getPackageName())
                || pkg.startsWith("com.dangbei1.tvlauncher") || pkg.startsWith("com.android.launcher")
                || pkg.startsWith("com.tvmedia.launcher") || pkg.startsWith("com.android.systemui");
        // 前台不是 App 时就按「谁在播」找（实测：按 HOME 后说「听到哪了」也该答得出来）
        String[] info = nowPlayingInfo(desk ? "" : pkg);
        if (info == null && !desk) info = nowPlayingInfo("");
        if (info == null) {
            Log.i(TAG, "now playing: no session (fg=" + pkg + ")");
            // 红果没暴露 MediaSession，它自己的播放/剧集控制还归它，别在这里截胡
            if (pkg.equals(HG_PKG)) return false;
            say("现在没在放东西。");
            return true;
        }
        String what = info[0];                 // 第5集 / 光辉岁月
        String name = info[1];                 // 完美世界:多人剧版 / BEYOND
        // 「完美世界:多人剧版」这种副标题念出来是「冒号多人剧版」，没意义，去掉
        name = name.replaceAll("[:：][^:：]{1,10}版$", "").trim();
        int st = 0;
        try { st = Integer.parseInt(info[2]); } catch (Exception ignored) {}
        String act = "com.wang.ssts".equals(info[4]) ? "正在听" : "正在播放";
        StringBuilder sb = new StringBuilder(act);
        if (name.length() > 0 && !name.equals(what)) sb.append(name).append("，");
        sb.append(what);
        if (st == 2) sb.append("，已暂停");
        else if (st != 3 && st != 6 && st != 7 && st != 8) sb.append("，停着");
        sb.append("。");
        Log.i(TAG, "now playing: " + info[4] + " -> " + what + " / " + name + " st=" + st);
        say(sb.toString());
        return true;
    }

    /**
     * 读 MediaSession：返回 { 描述, 名字, state, 秒, 包名 }；没有可用会话返回 null。
     *
     * pkg 有值时只认这个包；pkg 为空时挑「真正在播的那个」（state=3/6/7/8），
     * 并且跳过精灵自己的音乐会话、蓝牙和本 App —— 它们永远挂在会话栈里，
     * 混着看会把「正在听第5集」答成「正在播放光辉岁月」。
     */
    String[] nowPlayingInfo(String pkg) {
        String out;
        try { out = sh("dumpsys media_session"); } catch (Throwable t) { return null; }
        if (out == null || out.length() == 0) return null;
        java.util.ArrayList<String[]> all = new java.util.ArrayList<String[]>();
        String cur = null, desc = "", name = "";
        int st = -1, sec = 0;
        String[] lines = out.split("\n");
        for (int i = 0; i <= lines.length; i++) {
            String l = i < lines.length ? lines[i] : "package=__end__";
            String tl = l.trim();
            if (tl.startsWith("package=")) {
                if (cur != null && desc.length() > 0 && !"null".equals(desc)) {
                    all.add(new String[]{desc, name, String.valueOf(st), String.valueOf(sec), cur});
                }
                cur = tl.substring("package=".length()).trim();
                desc = ""; name = ""; st = -1; sec = 0;
                continue;
            }
            if (cur == null) continue;
            if (l.contains("state=PlaybackState")) {
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("state=(-?\\d+)").matcher(l);
                if (m.find()) { try { st = Integer.parseInt(m.group(1)); } catch (Exception ignored) {} }
                m = java.util.regex.Pattern.compile("position=(\\d+)").matcher(l);
                if (m.find()) { try { sec = Integer.parseInt(m.group(1)) / 1000; } catch (Exception ignored) {} }
            }
            if (l.contains("metadata:")) {
                int i2 = l.indexOf("description=");
                String rest = i2 >= 0 ? l.substring(i2 + "description=".length()).trim() : "";
                String[] parts = rest.split(", ");
                if (parts.length > 0) desc = parts[0].trim();
                if (parts.length > 1 && !"null".equals(parts[1].trim())) name = parts[1].trim();
            }
        }
        if (pkg != null && pkg.length() > 0) {
            for (String[] s : all) if (pkg.equals(s[4])) return s;
            return null;
        }
        for (String[] s : all) {
            int v = -1;
            try { v = Integer.parseInt(s[2]); } catch (Exception ignored) {}
            if (v != 3 && v != 6 && v != 7 && v != 8) continue;
            if (s[4].equals(getPackageName()) || s[4].startsWith("com.alibaba.")
                    || s[4].startsWith("com.android.bluetooth")) continue;
            return s;
        }
        return null;
    }

    /**
     * 通用 App 控制（用户 2026-12-03：「退出、关闭、暂停这些指令最好通用大部分 App」）。
     *
     * 只要前台是个 App，退出类的话就把它整个关掉（第三方 App force-stop；设置这类
     * 系统应用只按返回，不碰系统进程），暂停 / 继续 / 快进 / 快退发标准的媒体键
     * （KEYCODE_MEDIA_PAUSE / PLAY / FAST_FORWARD / REWIND，绝大多数视频 App 都认）。
     * 网盘和夸克有专用逻辑（quarkAppControl，先于这里执行），走到这里的都是别的 App。
     *
     * 不接的情况：前台是桌面 / 精灵自家界面 / 我们自己的界面，或者话里带着
     * 音量、电视、蓝牙这类词（那是别的控制，不是在说当前 App）。
     */
    boolean genericAppControl(String t) {
        if (t == null || t.length() > 10) return false;
        boolean exitWord = t.contains("退出") || t.contains("关掉") || t.contains("关闭") || t.contains("不看了");
        // 返回上一步（别的 App：按一次返回键，不关进程）——网盘有专用逻辑，走不到这里
        boolean backWord = (t.contains("返回") || t.contains("退回") || t.contains("退一步")
                || t.contains("退一层") || t.contains("上一页") || t.contains("上一级")
                || t.contains("回到列表") || t.contains("退出播放"))
                && !t.contains("桌面") && !t.contains("首页") && !t.contains("主页");
        if (backWord) exitWord = false;
        boolean pause = t.contains("暂停") || t.contains("暂时") || t.contains("停一下") || t.equals("停");
        boolean resume = !pause && (t.contains("继续") || t.contains("接着") || t.contains("恢复"));
        boolean ff = t.contains("快进") || t.contains("前进") || t.contains("下一段");
        boolean rw = t.contains("快退") || t.contains("后退") || t.contains("上一段");
        // 换集：只有随身听书认（media_session 的 NEXT/PREVIOUS 动作实测能把
        // 第1集切到第2集，见 2026-12-04 的 dumpsys）。别的 App 不在这里接，
        // 让后面的短剧 / 影视逻辑照旧走（红果的「下一集」是 TvActivity.skipEpisode）。
        boolean epNext = t.contains("下一集") || t.contains("下集") || t.contains("下一章");
        boolean epPrev = !epNext && (t.contains("上一集") || t.contains("上集") || t.contains("上一章"));
        if (!(exitWord || backWord || pause || resume || ff || rw || epNext || epPrev)) return false;
        if (t.contains("音量") || t.contains("声音") || t.contains("电视") || t.contains("蓝牙")
                || t.contains("网络") || t.contains("音乐")) return false;

        String pkg = foregroundPkg();
        if (pkg == null || pkg.length() == 0) return false;
        if (pkg.equals(getPackageName()) || pkg.startsWith("com.dangbei1.tvlauncher")
                || pkg.startsWith("com.alibaba.") || pkg.startsWith("com.android.systemui")
                || pkg.startsWith("com.android.launcher") || pkg.startsWith("com.tvmedia.launcher")) return false;

        String label = pkg;
        // 只有 com.android.*（设置、文件管理等真系统界面）才按返回退出，不碰系统进程。
        // 不能看 FLAG_SYSTEM：当贝市场这类预装 App 也带系统标志，但它就是普通 App，
        // 按返回退不出去，得 force-stop。
        boolean system = pkg.startsWith("com.android.");
        try {
            android.content.pm.ApplicationInfo ai = getPackageManager().getApplicationInfo(pkg, 0);
            CharSequence l = getPackageManager().getApplicationLabel(ai);
            if (l != null && l.length() > 0) label = l.toString();
        } catch (Exception ignored) {}

        if (epNext || epPrev) {
            // 只有随身听书走媒体键换集；别的 App 原样交给后面的专用逻辑
            if (!"com.wang.ssts".equals(pkg)) return false;
            int key = epNext ? 87 : 88;        // KEYCODE_MEDIA_NEXT / MEDIA_PREVIOUS
            sh("su -c input keyevent " + key);
            Log.i(TAG, "ssts " + (epNext ? "next" : "prev") + " by voice -> " + pkg);
            say(epNext ? "下一集。" : "上一集。");
            return true;
        }

        // ssts 在前台时，「继续听 三体」这种带书名的要留给网盘听书那条，
        // 只有光秃秃的「继续 / 继续听」才是把 ssts 里停下的那集接着放
        if (resume && "com.wang.ssts".equals(pkg)
                && (t.contains("听书") || t.contains("有声") || t.contains("评书")
                    || t.contains("相声") || t.contains("播客"))) return false;

        if (backWord) {
            Log.i(TAG, "app back by voice: " + pkg);
            sh("su -c input keyevent 4");
            say("好，退回上一层了。");
            return true;
        }

        if (exitWord) {
            Log.i(TAG, "app exit by voice: " + pkg + (system ? " (back)" : " (force-stop)"));
            if (system) {
                sh("su -c input keyevent 4");
            } else {
                killPkg(pkg);
            }
            musicUnlockUntil = 0;
            bdAppUntil = 0;
            quarkAppUntil = 0;
            say("已退出" + label + "。");
            return true;
        }

        int code = pause ? 127 : resume ? 126 : ff ? 90 : 89;
        String act = pause ? "暂停" : resume ? "继续" : ff ? "快进" : "快退";
        // 媒体键用 su 发：普通 App 身份跑 input 会因没有 INJECT_EVENTS 失败
        sh("su -c input keyevent " + code);
        Log.i(TAG, "app key " + code + " (" + act + ") -> " + pkg);
        // 随身听书没有暴露 FF/REW 动作（session 的 custom action 只有「快退 15 秒」），
        // 发 90/89 实测进度不动，别嘴上说「快进」了实际没反应
        if ((ff || rw) && "com.wang.ssts".equals(pkg)) say("随身听书只能整集跳，要换集说下一集。");
        else say(act + "。");
        return true;
    }

    boolean quarkAppControl(String t) {
        if (t == null) return false;
        long now = System.currentTimeMillis();
        if (t.length() > 10) return false;      // 长句是别的意图，别抢
        boolean exitWord = t.contains("退出") || t.contains("关掉") || t.contains("关闭") || t.contains("不看了");
        /*
         * 返回上一步（2026-12-03 用户：「我正在播余欢水，想返回百度网盘里面，不是
         * 退出百度网盘」）。以前只有「退出」，一退就是 force-stop，播到一半想回
         * 列表看一眼再点下一集就没路走。这里只按返回键退一层，App 留着。
         * 「退出播放」也归到这里：它带着「退出」两个字，但用户要的是回列表。
         * 「返回桌面 / 首页」不算 —— 那是回桌面，不是退一层。
         */
        boolean backWord = (t.contains("返回") || t.contains("退回") || t.contains("退一步")
                || t.contains("退一层") || t.contains("上一页") || t.contains("上一级")
                || t.contains("回到列表") || t.contains("回到文件夹") || t.contains("退出播放"))
                && !t.contains("桌面") && !t.contains("首页") && !t.contains("主页");
        if (backWord) exitWord = false;
        boolean nextEp = t.contains("下一集") || t.contains("下集") || t.contains("下一期");
        boolean prevEp = !nextEp && (t.contains("上一集") || t.contains("上集") || t.contains("上一期"));
        /*
         * 百度网盘在前台时的退出要单独接（2026-12-03 用户：「没有按钮退出」）。
         * 原来和夸克一样按两次返回：第一下退到列表页，第二下再上一层，App 还在
         * 前台，而控制词窗口已经被关掉 —— 用户就困在列表页里了。
         * 现在只要网盘 App 还在前台，退出类的话一律认（不看有没有声音、暂停多久、
         * 是不是刚点过播 —— 服务重启后窗口变量会丢，但 App 还在前台），直接让
         * 服务端 force-stop 整个 App。只在话里带退出词时才查前台包名（3 秒缓存），
         * 平时不多花那次 UsageStats 查询。
         */
        boolean inBd = false;
        if (exitWord || backWord || nextEp || prevEp) {
            String fg = foregroundPkg();
            inBd = fg != null && fg.startsWith("com.baidu.netdisk");
        }
        // 换集：网盘 App 在前台，或者刚用它点过播（比如按 HOME 退到桌面后说「下一集」）
        if ((nextEp || prevEp) && (inBd || (bdAppTitle.length() > 0 && now < bdAppUntil))) {
            return switchBaiduEpisode(nextEp);
        }
        // 返回上一步：网盘在前台才接（在桌面上说「返回」没有意义）
        if (backWord && inBd) {
            Log.i(TAG, "bdapp back by voice: " + t);
            return backBaiduUi();
        }
        if (!inBd && (now > quarkAppUntil || now - quarkAppSeen > 5 * 60 * 1000L)) return false;

        int code = -1;
        String act = "";
        // 实测：MEDIA_PLAY_PAUSE(85) 快应用不认，按了没反应；DPAD_CENTER(23) 才是
        // 播放页的开关 —— 按一下出控制条并暂停，再按一下继续。
        if (t.contains("暂停") || t.contains("停一下") || t.contains("定住")) {
            code = 23; act = "暂停";
        } else if (t.contains("继续") || t.contains("接着") || t.contains("恢复")) {
            code = 23; act = "继续";
        } else if (exitWord) {
            if (inBd) {
                Log.i(TAG, "bdapp exit by voice: " + t);
                stopBaiduApp();
                musicUnlockUntil = 0;
                say("已退出百度网盘。");
                return true;
            }
            code = 4; act = "退出";
        } else if (t.contains("快进") || t.contains("前进") || t.contains("下一段")) {
            code = 22; act = "快进";
        } else if (t.contains("快退") || t.contains("后退") || t.contains("上一段")) {
            code = 21; act = "快退";
        }
        if (code < 0) return false;
        String base = movieService() + "/qapp/key?k=";
        try {
            httpText(base + code, 256, 5000);
            Log.i(TAG, "qapp key " + code + " (" + act + ")");
            if (code == 4) {
                // 播放页的返回要按两次：第一下只收起控制条，第二下才真的退
                Thread.sleep(700);
                httpText(base + 4, 256, 5000);
                quarkAppUntil = 0;
                musicUnlockUntil = 0;
            }
            return true;
        } catch (Exception e) {
            Log.w(TAG, "qapp key failed", e);
            return false;
        }
    }

    /** 话里点明了 YouTube / 油管 */
    boolean isYoutube(String t) {
        if (t == null) return false;
        String s = t.toLowerCase();
        return s.contains("youtube") || s.contains("油管") || s.contains("优兔")
                || s.contains("utube");
    }

    /**
     * 话里点明了夸克 / 网盘。
     *
     * 这条是「用户指定源头」，跟采集站搜不到时的自动兜底不是一回事：说了就优先走，
     * 搜不到再悄悄换片源。百度网盘不接 —— 非会员限速 0.04MB/s、转码 HLS 又 400，
     * 实测放不动，说了也只会更慢。
     */
    boolean isQuark(String t) {
        if (t == null) return false;
        String s = t.toLowerCase();
        if (s.contains("百度网盘") || s.contains("百度云")) return false;
        return s.contains("夸克") || s.contains("网盘") || s.contains("云盘");
    }

    /**
     * 话里点明了百度网盘。
     *
     * 「百度」两个字单独出现不算 —— 「百度一下」也是百度。得带上盘的说法，
     * 或者配合「看/放/找」这类动作词。
     */
    boolean isBaidu(String t) {
        if (t == null) return false;
        String s = t.toLowerCase();
        if (s.contains("百度网盘") || s.contains("百度云盘") || s.contains("百度云")
                || s.contains("baidupan") || s.contains("baidu pan") || s.contains("百度盘")) {
            return true;
        }
        return s.contains("百度") && (t.contains("看") || t.contains("放")
                || t.contains("播") || t.contains("找"));
    }

    /** 剔掉「用夸克网盘」这类指源头的词，剩下的才是片名 */
    String stripSourceWords(String t) {
        if (t == null) return "";
        String s = t;
        // 长的在前（「百度网盘」先于「网盘」），连后面的「的 / 里的 / 中的」一起吃掉：
        // 只把「百度网盘」换成空格的话，「百度网盘的三国演义」会剩「的三国演义」，
        // 拿去搜当然一条都搜不到（实测就是这么漏的）。
        s = s.replaceAll("(百度网盘|百度云盘|百度盘|百度云|夸克网盘|夸克云盘|夸克|网盘|云盘)"
                + "(里面|里边|里|中|上)?的?", " ");
        for (String p : new String[]{"直链", "资源库"}) {
            s = s.replace(p, " ");
        }
        s = s.replaceAll("\\s+", " ").trim();
        // 还是以「的」开头（「的 三国演义」）就掐掉
        s = s.replaceAll("^的+", "").trim();
        // 全被剔光了（只说「用夸克网盘」）就交回原文，让上层问「想看什么」
        return s.length() == 0 ? t : s;
    }

    /** 从「1.5GB E01.[].mp4」里抠出「第1集」，抠不出来返回空串 */
    String epLabel(String epName) {
        if (epName == null) return "";
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("[Ee][Pp]?\\.?\\s*0*(\\d{1,3})(?![0-9])|第\\s*0*(\\d{1,3})\\s*[集话話]")
                .matcher(epName);
        if (m.find()) {
            String n = m.group(1) != null ? m.group(1) : m.group(2);
            try { return "第" + Integer.parseInt(n) + "集"; } catch (Exception ignored) {}
        }
        return "";
    }

    /**
     * 这个 mp4 地址还活着吗？（只取响应头，不读正文）
     *
     * 必须带**闭区间** Range：服务端 /bd.mp4 不带 Range 会返回 502 —— 百度对
     * 整片请求一律 403，服务端如实转发就成了 502。以前这里用 httpText 裸 GET，
     * 于是每条百度链接都被判死链，用户听到的是「百度网盘里没找到」。
     */
    boolean mp4Alive(String url) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(5000);
            c.setReadTimeout(8000);
            c.setRequestProperty("Range", "bytes=0-1023");
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 8.1) AppleWebKit/537.36");
            int code = c.getResponseCode();
            return code == 200 || code == 206;
        } catch (Exception e) {
            Log.w(TAG, "mp4 probe fail: " + e.getClass().getSimpleName());
            return false;
        } finally {
            if (c != null) try { c.disconnect(); } catch (Exception ignored) {}
        }
    }

    /** 片名太长，念出来像报菜名 */
    String shortTitle(String a, String b) {
        String s = (a == null || a.length() == 0) ? b : a;
        if (s == null) return "";
        s = s.replaceAll("[\\[\\]【】()（）|]", " ").replaceAll("\\s+", " ").trim();
        return s.length() > 22 ? s.substring(0, 22) : s;
    }

    /**
     * YouTube 点播。
     *
     * 跟采集站最大的不同是「要先下好」：yt-dlp 在前台接口会被判「不是人」而 502，
     * 只有后台任务能下（实测 3.5MB/s），下完再由本机代理出 mp4（8MB/s、支持拖动）。
     * 所以这里会先 prepare，短片刻把钟就好；长片报个进度，让用户过会儿再说一次，
     * 说的时候通常已经缓存完，直接开播。
     */
    void playYoutube(String kw) throws Exception {
        String k = kw == null ? "" : kw.replace("YouTube", "").replace("youtube", "")
                .replace("油管", "").replace("优兔", "").replace("视频", "").trim();
        if (k.length() == 0) { speak("你想在 YouTube 上看什么？"); return; }
        kw = k;
        try { TvActivity.openLoading(this, "正在 YouTube 找：" + kw); } catch (Exception ignored) {}
        musicUnlockUntil = System.currentTimeMillis() + 2 * 60 * 1000L;
        silenceStreams();
        if (music.isActive()) music.stop();
        if (live != null) { try { live.stop(); } catch (Exception ignored) {} }

        MovieClient client = new MovieClient(movieService());
        MovieClient.YtItem it = client.searchYoutube(kw);
        if (it == null) {
            Log.i(TAG, "yt not found: " + kw);
            musicUnlockUntil = 0;
            say("YouTube 上没找到" + kw + "。");
            TvActivity.closeMovie();
            if (TvActivity.instance == null) silenceStreams();
            return;
        }
        Log.i(TAG, "yt: " + it.title + " | " + it.dur + "s | " + it.id);

        MovieClient.YtPrep p = client.ytPrepare(it.id, 720);
        if (!p.ok) {
            Log.i(TAG, "yt prepare failed: " + p.msg);
            musicUnlockUntil = 0;
            say("YouTube 这边没准备好：" + p.msg);
            TvActivity.closeMovie();
            if (TvActivity.instance == null) silenceStreams();
            return;
        }
        if (!p.ready) {
            Log.i(TAG, "yt still caching: " + p.pct + "%");
            say("找到" + shortTitle(p.title, it.title) + "，正在缓存"
                    + (p.pct > 0 ? "，已经 " + (int) p.pct + "%" : "")
                    + "，过一会儿再跟我说一次。");
            musicUnlockUntil = 0;
            TvActivity.closeMovie();
            if (TvActivity.instance == null) silenceStreams();
            return;
        }
        Log.i(TAG, "yt play: " + p.title + " | " + p.url);
        say("正在播放" + shortTitle(p.title, it.title) + "。");
        TvActivity.openExternal(this, movieService() + p.url);
    }

    // ---------------- 「打开XX」启动 App（用户 2026-12-03 要求） ----------------
    //
    // 「打开百度网盘」「打开红果」「打开设置」。口头叫法千奇百怪，先查别名表，
    // 再按 App 的显示名模糊匹配；都不认识就不接，交给后面的意图（闲聊 / 点播）。
    // 「打开百度网盘播放沙丘」这种是在点播，不在这里接。

    /** 口头叫法 → 包名。值也可以写成 "包名/Activity"（桌面那种不能走默认启动意图的）。 */
    static final String[] APP_ALIAS = {
        "百度网盘=com.baidu.netdisk.tv", "网盘=com.baidu.netdisk.tv", "百度云=com.baidu.netdisk.tv",
        "红果=com.hongguotv.nativeapp", "红果短剧=com.hongguotv.nativeapp", "短剧=com.hongguotv.nativeapp",
        "当贝市场=com.dangbeimarket", "应用商店=com.dangbeimarket", "软件商店=com.dangbeimarket",
        "nplayer=com.newin.nplayer.pro", "n播放器=com.newin.nplayer.pro", "播放器=com.newin.nplayer.pro",
        "夸克=com.quark.yun.tv", "夸克网盘=com.quark.yun.tv",
        "openlist=com.tvmedia.openlist", "alist=com.tvmedia.openlist",
        "优酷=com.youku.iot", "优酷视频=com.youku.iot",
        // 随身听书（ssts）：聚合听书，插件源在 files/plugins/ShunSources
        "听书=com.wang.ssts", "随身听书=com.wang.ssts", "ssts=com.wang.ssts",
        "有声书=com.wang.ssts", "听书软件=com.wang.ssts",
        "浏览器=com.mmbox.xbrowser", "xbrowser=com.mmbox.xbrowser",
        "设置=com.android.settings", "系统设置=com.android.settings",
        "桌面=com.dangbei1.tvlauncher/com.dangbei.launcher.ui.main.MainActivity",
        "当贝桌面=com.dangbei1.tvlauncher/com.dangbei.launcher.ui.main.MainActivity",
    };

    static final java.util.regex.Pattern APP_OPEN_RE = java.util.regex.Pattern
            .compile("^(打开|启动|开一下|开开|进入|帮我打开)(一下)?(.+)$");

    /** 从「打开XX软件」里剥出应用名；不是这类话返回空 */
    String appNameFrom(String text) {
        if (text == null) return "";
        java.util.regex.Matcher m = APP_OPEN_RE.matcher(text.trim());
        if (!m.find()) return "";
        String n = m.group(3).trim();
        // 去掉尾巴上的「软件 / 应用 / app / 这个」
        n = n.replaceAll("(软件|应用|app|APP|这个|那个|客户端)$", "").trim();
        return n;
    }

    /** 应用名 -> 目标（包名 或 包名/Activity）；不认识返回 null */
    String resolveApp(String name) {
        String n = name.toLowerCase();
        String best = null;
        int bestLen = 0;
        for (String e : APP_ALIAS) {
            int eq = e.indexOf('=');
            String a = e.substring(0, eq).toLowerCase(), v = e.substring(eq + 1);
            if (a.length() <= bestLen) continue;
            if (n.equals(a) || n.startsWith(a) || a.startsWith(n)) {
                best = v;
                bestLen = a.length();
            }
        }
        if (best != null) return best;

        // 别名表没有：按已装 App 的显示名模糊匹配（如用户叫法「当贝」→「当贝市场」）
        try {
            android.content.pm.PackageManager pm = getPackageManager();
            android.content.Intent q = new android.content.Intent(android.content.Intent.ACTION_MAIN);
            q.addCategory(android.content.Intent.CATEGORY_LEANBACK_LAUNCHER);
            String nb = n.replaceAll("[\\s·\\-_.]", "");
            for (android.content.pm.ResolveInfo ri : pm.queryIntentActivities(q, 0)) {
                String pkg = ri.activityInfo.packageName;
                if (pkg.equals(getPackageName()) || pkg.startsWith("com.alibaba")) continue;
                CharSequence l = ri.loadLabel(pm);
                if (l == null) continue;
                String lab = l.toString().toLowerCase().replaceAll("[\\s·\\-_.]", "");
                if (lab.length() < 2) continue;
                if (lab.equals(nb) || lab.startsWith(nb) || nb.startsWith(lab)) {
                    if (lab.length() > bestLen) { best = pkg; bestLen = lab.length(); }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "app label match failed", e);
        }
        return best;
    }

    boolean handleAppOpen(String text) {
        String name = appNameFrom(text);
        if (name.length() == 0) return false;
        // 「打开百度网盘播放沙丘」是点播，不是单纯开 App；「播放器」是别名，先排除掉
        if (!(name.equals("播放器") || name.equals("n播放器"))
                && (name.contains("播放") || name.contains("看") || name.contains("里面的")
                    || name.contains("里的"))) return false;
        String target = resolveApp(name);
        if (target == null) return false;
        String label = labelOf(target, name);
        Log.i(TAG, "app open: " + text + " -> " + target);
        say("正在打开" + label + "。");
        openTarget(target, label);
        return true;
    }

    /** 别名表里最能代表 target 的叫法（当播报词用）；都不匹配就用用户原话 */
    String labelOf(String target, String fallback) {
        String label = fallback;
        for (String e : APP_ALIAS) {
            int eq = e.indexOf('=');
            if (e.substring(eq + 1).equals(target) && eq > label.length()) label = e.substring(0, eq);
        }
        return label;
    }

    /**
     * kw 是不是「就是个 App 名」——只有完全对得上别名表才算（红果 / 红果短剧 / 短剧 / 夸克…）。
     *
     * 故意用全等而不是包含：片名里带「播放器」三个字的电影不该被当成开 App。
     */
    String appAliasExact(String kw) {
        if (kw == null) return null;
        String n = kw.toLowerCase().replaceAll("[\\s·\\-_.]", "");
        if (n.length() < 2 || n.length() > 8) return null;
        String best = null;
        int bestLen = 0;
        for (String e : APP_ALIAS) {
            int eq = e.indexOf('=');
            String a = e.substring(0, eq).toLowerCase().replaceAll("[\\s·\\-_.]", "");
            if (a.length() < 2) continue;
            if (n.equals(a) || n.equals(a + "app") || n.equals(a + "软件")) {
                if (a.length() > bestLen) { best = e.substring(eq + 1); bestLen = a.length(); }
            }
        }
        return best;
    }

    /**
     * 真正把 target 拉起来（包名，或 包名/Activity），并接管后续：盯精灵音乐 + 校验开没开。
     * 两个入口共用（语音「打开XX」、片名其实是个 App 名），免得各写一遍走偏。
     */
    void openTarget(String target, String label) {
        final String pkg = target.indexOf('/') > 0 ? target.substring(0, target.indexOf('/')) : target;
        final String fl = label;
        musicUnlockUntil = 0;
        try {
            android.content.Intent i;
            if (target.indexOf('/') > 0) {
                i = new android.content.Intent();
                i.setClassName(pkg, target.substring(target.indexOf('/') + 1));
            } else {
                i = getPackageManager().getLaunchIntentForPackage(pkg);
                if (i == null) {
                    // 没有启动入口的（被停用的 / 只有内部入口）：按入口 Activity 硬拉
                    i = new android.content.Intent();
                    i.setClassName(pkg, pkg + ".MainActivity");
                }
            }
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) {
            Log.w(TAG, "startActivity failed, fallback su: " + e.getMessage());
            sh("su -c am start -n " + target);
        }
        // 云端常把「打开红果短剧」同时当成点歌派给精灵自己的音乐技能：
        // 我们开了 App，它却在后台放酷狗的歌，还把音乐页顶到前台。开完 App 盯一会儿，
        // 一响就掐、被抢了前台就把 App 拉回来。
        for (String w : AUDIO_FG_UNLOCK) {
            if (pkg.equals(w)) audioAppHotUntil = System.currentTimeMillis() + 600000;
        }
        watchGenieMusic(fl, pkg);
        verifyAppOpen(pkg, fl);
    }

    /**
     * 开完 App 之后确认它到底有没有到前台，没到才播报「没打开」。
     *
     * 原来只查 2.5 秒那一瞬间的前台。2026-12-03 用户实测：说「打开红果短剧」，红果确实
     * 起来了，但同一秒精灵音乐页把前台抢走 → 2.5 秒时前台是精灵 → 播报「红果短剧没打开，
     * 再试一次？」。用户看着红果开着，听到这句，以为报错了。误报比漏报讨厌得多。
     *
     * 现在：查 5 轮（约 7.5 秒）；前台是精灵算「被抢」（watchGenieMusic 会掐掉并拉回，
     * 不算失败）；最后再问 UsageStats——启动之后它到过前台就算开成功。
     */
    void verifyAppOpen(final String pkg, final String fl) {
        final long askedAt = System.currentTimeMillis();
        new Thread(new Runnable() { public void run() {
            try {
                for (int k = 0; k < 5; k++) {
                    Thread.sleep(1500);
                    fgAt = 0;                       // 缓存是上一轮的，作废
                    String fg = foregroundPkg();
                    if (fg != null && fg.startsWith(pkg)) {
                        Log.i(TAG, "app open ok: " + pkg + " (check " + k + ")");
                        return;
                    }
                    if (fg != null && fg.startsWith(GENIE_PKG)) {
                        Log.i(TAG, "app open: genie page stole front, left to watchGenieMusic (" + pkg + ")");
                    }
                }
                long t = lastForegroundAt(pkg);
                if (t >= askedAt) {                 // 开起来过，只是被抢/被切走
                    Log.i(TAG, "app open ok by usage: " + pkg + " +" + (t - askedAt) + "ms");
                    return;
                }
                Log.w(TAG, "app open failed: want=" + pkg + " fg=" + foregroundPkg()
                        + " lastForeground=" + (t == 0 ? -1 : t - askedAt) + "ms");
                say(fl + "没打开，再试一次？");
            } catch (Throwable ignored) {}
        }}).start();
    }

    // ---------------- 短剧点播 ----------------
    /** 短剧相关说法：短剧 / 漫剧 / 微短剧 */
    boolean isDrama(String t) {
        if (t == null) return false;
        return t.contains("短剧") || t.contains("漫剧");
    }

    /** 从话里剥出剧名（大模型抽不出来时的兜底） */
    String extractDramaName(String t) {
        String s = t == null ? "" : t.trim();
        String[] pre = {
            "我想看个短剧", "我想看短剧", "我要看短剧", "帮我找短剧", "帮我放短剧",
            "我想看个漫剧", "我想看漫剧", "我要看漫剧",
            "短剧", "漫剧", "微短剧",
            "我想看", "我要看", "帮我找", "帮我放", "播放", "放", "看"
        };
        boolean cut = true;
        while (cut) {
            cut = false;
            for (String p : pre) {
                if (s.startsWith(p) && s.length() > p.length()) {
                    s = s.substring(p.length()).trim();
                    cut = true;
                    break;
                }
            }
        }
        if (s.equals("短剧") || s.equals("漫剧") || s.length() < 2) return "";
        return s;
    }

    /**
     * 短剧点播：只走红果短剧 App（局域网遥控台接口搜剧、开播）。
     *
     * 以前红果拿不到会退回自建 m3u8 中继（整季交给 TvActivity 连播），采集站太卡，
     * 2026-12-03 用户决定彻底放弃 m3u8：红果打不开就播报收场，不再有退路。
     */
    void handleDrama(String text) throws Exception {
        handleDrama(text, "");
    }

    /** 有一条短剧点播流程正在跑 */
    static volatile boolean dramaRunning = false;

    /** knownName 由意图分类顺手给出（含谐音纠错），给了就不再重复问模型 */
    void handleDrama(String text, String knownName) throws Exception {
        // 同一句话被派发两次时，整条流程（拉起红果、点扫码、搜索、开播）会完整跑
        // 两遍，用户看到的就是红果被反复打开。这里加个单飞锁，第二条直接丢掉。
        if (dramaRunning) {
            Log.i(TAG, "drama flow already running, ignore: " + text);
            return;
        }
        dramaRunning = true;
        try {
            handleDrama0(text, knownName);
        } finally {
            dramaRunning = false;
        }
    }

    /** 上一次成功开播的剧名与时刻，用来挡「同一部剧被连点两次」 */
    static String lastDramaKw = "";
    static long lastDramaAt = 0;

    void handleDrama0(String text, String knownName) throws Exception {
        serviceBase = movieService();
        String kw = knownName == null ? "" : knownName.trim();
        if (kw.length() == 0) kw = llmExtractTitle(text);
        if (kw.length() == 0) kw = extractDramaName(text);
        if (kw.length() == 0) { speak("你想看哪部短剧？"); return; }

        // 同一部剧二十秒内再点一次直接忽略。genie 有时会把同一句话派发两遍，
        // 单飞锁挡不住（第一条一秒多就跑完了），第二遍会让红果重新开播、再被拉
        // 一次前台——用户看到的就是「重复打开」。换剧不受影响，剧名不同。
        if (kw.equals(lastDramaKw) && System.currentTimeMillis() - lastDramaAt < 20000) {
            Log.i(TAG, "same drama just played, ignore: " + kw);
            return;
        }

        movieFlowAt = System.currentTimeMillis();

        try { TvActivity.openLoading(this, "正在找短剧：" + kw); } catch (Exception ignored) {}

        musicUnlockUntil = System.currentTimeMillis() + 4 * 60 * 1000L;
        silenceStreams();
        if (music.isActive()) music.stop();
        if (live != null) { try { live.stop(); } catch (Exception ignored) {} }

        // 首选设备自带的红果短剧：正版片源、有观看记录、一集放完会自己接下一集。
        // 它左下角「扫码」会开一个局域网遥控台，直接调接口就能搜索并开播。
        // m3u8 中继那条退路已经砍掉（很卡，用户 2026-12-03 放弃），接口拿不到就明确播报。
        new Thread(new Runnable() {
            public void run() { say("正在打开红果短剧"); }
        }).start();
        // 第二个参数是「用户原话」：搜不到时靠它让模型判断到底想看哪部，
        // 校验有没有播错时也拿它比（片名往往比嘴上说的完整）。
        if (playDramaViaApi(kw, text)) {
            Log.i(TAG, "drama via hongguo api: " + kw);
            lastDramaKw = kw;
            lastDramaAt = System.currentTimeMillis();
            return;
        }
        // m3u8 中继那条退路已经砍掉（用户 2026-12-03：「m3u8那些视频源不要，放弃 很卡」）：
        // 原来红果打不开就退回自建中继连播，采集站分片 502 / 卡顿，体验比不播还差。
        // 现在红果打不开就明确告诉用户并收掉等待画面，不再有任何 m3u8 退路。
        Log.w(TAG, "hongguo app miss, no fallback: " + kw);
        musicUnlockUntil = 0;
        if (hgLastError.length() > 0) say(hgLastError);
        else say("红果短剧暂时打不开，" + kw + "先看不了。");
        TvActivity.closeUi();
        if (TvActivity.instance == null) silenceStreams();
    }

    // ---------------- 红果短剧 App 内点播 ----------------
    //
    // 设备本来就装了红果短剧（com.hongguotv.nativeapp）。跟自建中继比，它片源
    // 正规、有观看记录、一集放完自动接下一集，所以当首选。
    //
    // 麻烦在三个地方：一是 Flutter 写的，uiautomator 导不出控件树，只能按坐标点；
    // 二是 input 命令送不进中文（会直接把 input 进程打挂），只能靠拼音搜；
    // 三是搜索框只认完整拼音，少一个字母就是「暂无结果」。
    // 好在搜索结果按相关度排，完整拼音的第一条就是正季，播放后 media_session
    // 会报出「剧名第几季, 第几集」，正好可以用来验收有没有点错。

    static final String HG_PKG = "com.hongguotv.nativeapp";
    /** 与百度网盘 PLAY_VOL=30 一致：0..7 共 8 档，第 2 档约 30%。 */
    static final int HG_AMP_VOL = 2;
    /** 开播验收发现的具体错误；空串表示走原来的通用失败提示。 */
    static String hgLastError = "";

    /**
     * 红果每次新开一部剧时，音量与百度网盘对齐。
     *
     * 功放是混音器状态，重启会归零；只在 isMusicActive() 的白名单分支里等它恢复，
     * 重启后的第一次开播就会出现「有画面、功放仍是 0」。这里在 play 接口受理后
     * 主动设一次 30%，然后让静音循环按 video_volume 写一次系统音量。进入持续播放后
     * 由 VOL_WHITELIST 接管，不再依赖那 4 分钟的临时解锁窗口。
     * 播放中用户按音量键调功放不会被覆盖；下次重新点播才回到默认档。
     */
    void hgPrepareAudio() {
        // 和百度网盘走同一个服务端 ADB 通道。App 里的 su 在 MT8167 上偶发 EOF，
        // ampSet 又会先写缓存，曾出现「缓存是 2，真实混音器还是 0」的假成功。
        boolean serverOk = false;
        for (int attempt = 0; attempt < 2 && !serverOk; attempt++) {
            try {
                String r = httpText(movieService() + "/bdapp/vol?set=30", 1024, 10000);
                int real = new org.json.JSONObject(r).optInt("amp", -1);
                if (real >= 0) ampVol = real;
                serverOk = real == HG_AMP_VOL;
                Log.i(TAG, "hg audio server[" + attempt + "]: " + r);
            } catch (Exception e) {
                Log.w(TAG, "hg audio server failed[" + attempt + "]: " + e.getMessage());
            }
            if (!serverOk) nap(400);   // ADB 偶尔第一次读不到混音器，立即复核一次
        }
        if (!serverOk) {
            ampVol = -1;                  // 不拿旧缓存判断，强制尝试本地兜底
            if (ampGet() != HG_AMP_VOL) ampSet(HG_AMP_VOL);
        }
        soundUnlocked = false;             // 新片开始时应用一次已记住的视频音量
        silenceStreams();
        Log.i(TAG, "hg audio: amp=" + ampGet() + "/" + AMP_MAX + " video=" + videoVol());
    }

    /** 红果 0.16.30 的片源/解码错误页有原生控件，可直接读出来，不靠截图猜。 */
    boolean hgPlaybackError() {
        String xml = sh("rm -f /sdcard/hg.xml; uiautomator dump /sdcard/hg.xml >/dev/null 2>&1; "
                + "cat /sdcard/hg.xml");
        return xml.contains("没有符合当前清晰度") || xml.contains("没有符合当前清晰度和解码能力")
                || (xml.contains("立即重试") && xml.contains("切换解码方式") && xml.contains("返回选集"));
    }

    /** 剧名转拼音：红果的搜索框吃拼音，中文送不进去 */
    String llmPinyin(String name) {
        if (name == null || name.length() == 0) return "";
        final String n = name;
        try {
            java.util.concurrent.FutureTask<String> task =
                    new java.util.concurrent.FutureTask<String>(
                            new java.util.concurrent.Callable<String>() {
                                public String call() {
                                    try {
                                        String sys = "把中文影视剧名转成拼音，用来在 App 的搜索框里搜。"
                                                + "只输出拼音：全小写、不带声调、不带空格、不带标点，不要解释、不要加字。"
                                                + "最多取前 6 个字，长了就截断，搜索框太长会报错。"
                                                + "多音字按剧名的读法：「万妖图录传」的传是 zhuàn，"
                                                + "「重生」的重是 chóng，「还珠」的还读 huán，"
                                                + "「斩神」是 zhanshen，「赘婿」是 zhuixu。";
                                        String r = askLLMOnce(sys, n, 64);
                                        if (r == null) return "";
                                        r = r.trim().toLowerCase();
                                        // 顺带把声调符号和模型爱加的引号注释一起滤掉
                                        r = r.replaceAll("[^a-z]", "");
                                        return r;
                                    } catch (Exception e) { return ""; }
                                }
                            });
            llmExec.execute(task);
            String py = task.get(6, TimeUnit.SECONDS);
            Log.i(TAG, "pinyin: " + n + " -> " + py);
            return py == null ? "" : py;
        } catch (Exception e) {
            Log.w(TAG, "pinyin failed: " + name);
            return "";
        }
    }

    /**
     * 每次服务启动校正自己的 Magisk 策略：永久允许、不记录、不弹通知。
     *
     * ROOT 授权仍由 Magisk 强制执行；没有 policy=2 时这里并不能绕过系统授权。
     * 已授权后，主动把 logging/notification 归 0，避免重启后一次 su 又拉起授权界面和
     * 50MB+ 的 Magisk 管理器（这台 1GB 盒子很容易因此卡死）。
     *
     * 真正的兜底在 /data/adb/service.d/cc10_root.sh（仓库 magisk/ 目录）：
     * 断电会让 magisk.db 回滚到旧状态（policy=1），那时 App 连 su 都用不了，
     * 只能由 Magisk 自己的开机脚本来修。这里写完顺手 sync，尽量减少没落盘的窗口。
     */
    void ensureRootQuiet() {
        int uid = android.os.Process.myUid();
        String sql = "update policies set policy=2,logging=0,notification=0,until=0 where uid="
                + uid + "; select uid,policy,logging,notification,until from policies where uid="
                + uid + ";";
        String out = sh("magisk --sqlite \"" + sql + "\"; sync");
        if (out.contains("policy=2") && out.contains("logging=0") && out.contains("notification=0"))
            Log.i(TAG, "root quiet: uid=" + uid + " policy=2 logging=0 notification=0");
        else Log.w(TAG, "root quiet check unavailable: " + out.trim());
    }

    /** 跑一条 root shell 并取标准输出（stderr 也并进来，命令失败时能看见原因） */
    String sh(String cmd) {
        try {
            java.lang.ProcessBuilder pb = new java.lang.ProcessBuilder("su", "-c", cmd);
            pb.redirectErrorStream(true);
            java.lang.Process p = pb.start();
            String out = readAll(p.getInputStream());
            p.waitFor();
            return out == null ? "" : out;
        } catch (Exception e) {
            Log.w(TAG, "sh failed: " + e.getMessage());
            return "";
        }
    }

    static void nap(long ms) {
        try { Thread.sleep(ms); } catch (Exception ignored) {}
    }

    /** 红果是不是在前台 */
    boolean hgForeground() {
        return sh("dumpsys window | grep mCurrentFocus").contains(HG_PKG);
    }

    /**
     * 直接从红果进程的内存里把遥控台地址挖出来。
     *
     * 这是看它源码（github.com/N3urda/hongguoTV）之后定下的正经办法。它的
     * PhoneControlServer 长这样：
     *
     *     token = ByteArray(24).also { SecureRandom().nextBytes(it) }
     *     listener = ServerSocket(0)                 // 端口由系统随机给
     *     url = "http://${hostAddress}:${localPort}/$token"
     *
     * 也就是说端口和 token 都是启动时随机生成的，铁定不是固定值（实测换过
     * 五六个）。更要命的是 PhoneConsole 的 resume()/stop()：切后台就 close
     * 掉服务，回前台又 start() 起一个全新的——而那时 show=false，屏幕上
     * 根本不显示新地址。所以「扫码一次记下来」这条路走不通，每隔一会儿就失效。
     *
     * 但 url 这个 String 就活生生躺在它的 Java 堆里。我们有 root，am dumpheap
     * 导出堆再从里面 grep 出来即可：不点屏幕、不挑页面、播放页照样能用。
     *
     * @return 验证可用的地址，拿不到给空串
     */
    String hgUrlFromHeap() {
        String pids = sh("pidof " + HG_PKG).trim();
        if (pids.length() == 0) return "";
        String f = "/data/local/tmp/hg.hprof";
        java.util.LinkedHashSet<String> cands = new java.util.LinkedHashSet<String>();
        for (String pid : pids.split("\\s+")) {
            if (pid.length() == 0) continue;
            // 这里最容易踩的坑：am dumpheap 是异步的，下发请求就返回，真正写盘
            // 要好几秒（播放中 30MB 那个堆实测 4~6 秒）。以前的写法是「dump 完
            // 立刻 grep」，读到的永远是刚创建的 0 字节文件，于是判定「堆里没有
            // 地址」，每次都白等二十多秒退回去点扫码——用户在电视前看到的就是
            // 莫名其妙卡半天。现在改成等文件大小不再变化再读。
            if (!hgDumpAndWait(pid, f)) {
                Log.i(TAG, "hg heap: dump not ready pid=" + pid);
                sh("rm -f " + f);
                continue;
            }
            String out = sh("grep -a -oE 'http://[0-9.]+:[0-9]+/[0-9a-f]{32,64}' " + f
                    + " 2>/dev/null | sort -u");
            sh("rm -f " + f);
            if (out.trim().length() == 0) {
                Log.i(TAG, "hg heap: no url in dump pid=" + pid);
                continue;
            }
            for (String line : out.split("\n")) {
                line = line.trim();
                if (line.endsWith("/")) continue;
                // 堆里可能同时留着上一轮的旧地址，token 是 24 字节 → 48 位十六进制
                String tk = line.substring(line.lastIndexOf('/') + 1);
                if (tk.length() < 32) continue;
                cands.add(line);
            }
        }
        for (String c : cands) {
            if (hgApi(c, "{\"action\":\"status\"}").length() > 0) {
                Log.i(TAG, "hg url from heap: " + c);
                return c;
            }
        }
        Log.w(TAG, "hg heap: no live url among " + cands.size());
        return "";
    }

    /**
     * 下发一次堆导出，并等它真正写完。
     *
     * am dumpheap 只是「请你导一下」，立刻返回；写盘由目标进程的 ART 异步完成。
     * 判断写完的办法很简单：每秒看一次文件大小，连续两次一样且不为 0 就算齐了。
     * 红果播放中约 30MB，四到六秒能出齐，最多等 10 秒。
     */
    boolean hgDumpAndWait(String pid, String f) {
        sh("rm -f " + f);
        sh("am dumpheap " + pid + " " + f + " >/dev/null 2>&1");
        long last = -1;
        for (int i = 0; i < 10; i++) {
            nap(1000);
            long sz = hgFileSize(f);
            if (sz > 1024 && sz == last) {
                Log.i(TAG, "hg dump ready after " + (i + 1) + "s: " + sz + " bytes");
                return true;
            }
            last = sz;
        }
        long sz = hgFileSize(f);
        if (sz > 1024) return true;
        return false;
    }

    long hgFileSize(String f) {
        try {
            String s = sh("stat -c %s " + f + " 2>/dev/null").trim();
            return s.length() == 0 ? 0 : Long.parseLong(s);
        } catch (Exception e) { return 0; }
    }

    /**
     * 打开「手机扫码控制」弹窗，从控件树里捡出控制台地址；拿不到返回空。
     *
     * 红果左下角那个「扫码」不是登录用的，是把它自己变成一台局域网遥控台：
     * 手机浏览器打开就能搜剧、选片、直接让电视播。
     *
     * 这条路现在只是兜底（首选 hgUrlFromHeap）。难点是「扫码」只在首页能点开，
     * 播放页和详情页上根本没渲染；判断当前在哪个页面试过几套办法都不可靠
     * （Flutter 不出控件树，media_session 在播放页暂停时会短暂报不出状态）。
     * 所以这里不猜，三档重试，一档比一档多做一步，哪档成了算哪档。
     */
    String hgControlUrl(int sw, int shh) {
        java.util.regex.Pattern P =
                java.util.regex.Pattern.compile("http://[0-9.]+:\\d+/[0-9a-f]{16,}");

        String hit = hgDumpUrl(P);
        if (hit != null) return hit;      // 弹窗还开着，直接拿

        int bx = 70 * sw / 1280, by = 533 * shh / 800;   // 左侧导航的空白处，用来挪焦点
        int x  = 45 * sw / 1280, y  = 708 * shh / 800;   // 左下「扫码」

        String[] how = {"直点", "先左滑退播放页", "退到首页重试"};
        for (int r = 0; r < how.length; r++) {
            if (r == 1) {
                Log.i(TAG, "hg round 1: leave player with right-to-left swipe");
                // 红果全屏播放页要向左滑才退得出来，按返回容易直接把 App 退掉
                sh("input swipe " + (1000 * sw / 1280) + " " + (400 * shh / 800) + " "
                 + (80 * sw / 1280) + " " + (400 * shh / 800) + " 300; sleep 2");
            }
            if (r == 2) {
                // 这一档以前是 am force-stop 再启动，好处是必然落在首页，代价是把正在
                // 播的那集直接杀掉，屏幕上连着闪启动画面——用户看到的就是「反复重开」。
                // 现在只按一次返回：上一档左滑已经把播放页退成详情页，再退一步就是首页。
                // 万一按过了头把 App 退掉，下面这个 hgLaunch 会把它拉回来。
                Log.i(TAG, "hg round 2: back to home without killing app");
                sh("input keyevent 4; sleep 2");
                if (!hgForeground()) hgLaunch(0, 6);
            }

            // 焦点停在热门卡片上时，第一下点「扫码」只会把焦点挪开，所以先点一下空白
            sh("input tap " + bx + " " + by + "; sleep 1; input tap " + x + " " + y);
            Log.i(TAG, "hg tap(" + x + "," + y + ") round=" + r);

            // 弹窗是渐进渲染的：先出现外框和说明，地址那行晚一点才有，多抓几次
            for (int i = 0; i < 3; i++) {
                nap(1500);
                hit = hgDumpUrl(P);
                if (hit != null) {
                    Log.i(TAG, "hg url round=" + r + " try=" + i + ": " + hit);
                    return hit;
                }
            }
        }
        Log.w(TAG, "hg no panel after " + how.length + " rounds");
        return "";
    }

    /** dump 一次控件树找遥控台地址；没有返回 null */
    String hgDumpUrl(java.util.regex.Pattern P) {        String xml = sh("rm -f /sdcard/hg.xml; uiautomator dump /sdcard/hg.xml >/dev/null 2>&1; "
                + "cat /sdcard/hg.xml");
        java.util.regex.Matcher m = P.matcher(xml);
        if (m.find()) return m.group();
        if (xml.contains("手机扫码控制")) Log.i(TAG, "hg panel up but no url yet");
        return null;
    }

    /** 遥控台地址。token 只在红果进程重启时重生成，所以本进程内能复用就复用 */
    static String hgBaseCache = "";

    /** 上次把红果拉到前台的时刻，用来节流 */
    static long hgLaunchAt = 0;

    /**
     * 把红果拉到前台，按最小间隔节流。
     *
     * 一次点播里原本有三处都会 am start（主流程两处 + 兜底梯最后一档），实测
     * 一句话能让同一个界面被 resume 三次以上，屏幕上就是「反复重开」。同一实例
     * 上再 start 一次其实只是 onNewIntent，什么也不会重来，纯属多余动作。
     *
     * @param minGapMs 距上次拉起不足这个毫秒数就跳过；0 表示不节流
     */
    void hgLaunch(long minGapMs, int sleepMs) {
        long now = System.currentTimeMillis();
        if (minGapMs > 0 && hgLaunchAt > 0 && now - hgLaunchAt < minGapMs) {
            Log.i(TAG, "hg launch skipped (+" + (now - hgLaunchAt) + "ms)");
            return;
        }
        hgLaunchAt = now;
        Log.i(TAG, "hg launch");
        sh("am start -n " + HG_PKG + "/.MainActivity; sleep " + sleepMs);
    }

    /**
     * 地址落盘。
     *
     * 端口和 token 只在红果自己重启时才变，我们这边服务重启、重装 APK 都不该
     * 再去扫一次码——用户扫一次就该一直用下去，这也是用户明确要求的。
     */
    String hgPref(String k) {
        try {
            return getSharedPreferences("cc10", MODE_PRIVATE).getString(k, "");
        } catch (Exception e) { return ""; }
    }

    void hgPrefSet(String k, String v) {
        try {
            getSharedPreferences("cc10", MODE_PRIVATE).edit().putString(k, v).apply();
        } catch (Exception ignored) {}
    }

    /** 有没有存过地址（只看本地，不打网络） */
    boolean hgKnown() {
        if (hgBaseCache.length() == 0) hgBaseCache = hgPref("hg_base");
        return hgBaseCache.length() > 0;
    }

    /**
     * 只试缓存里那个地址，绝不碰界面。
     *
     * 分出来是因为「开弹窗」要先把 App 拉到前台、移焦点、点坐标、等渲染，全程
     * 十几秒；而缓存探测只是一个 HTTP 请求，App 在后台也照样能用。先把便宜的事
     * 做掉，省得每次点播都白等一轮。
     */
    String hgProbe() {
        if (!hgKnown()) return "";
        if (hgApi(hgBaseCache, "{\"action\":\"status\"}").length() > 0) return hgBaseCache;
        Log.i(TAG, "hg cached url dead: " + hgBaseCache);
        hgBaseCache = "";
        hgPrefSet("hg_base", "");
        return "";
    }

    /** 拿遥控台地址：缓存 → 读进程内存 → 兜底才去点「扫码」 */
    String hgBase(int sw, int shh) {
        String b = hgProbe();
        if (b.length() == 0) b = hgUrlFromHeap();
        if (b.length() == 0) b = hgControlUrl(sw, shh);
        if (b.length() > 0) { hgBaseCache = b; hgPrefSet("hg_base", b); }
        return b;
    }

    /** 遥控台是不是正在放东西 */
    boolean hgIsActive(String base) {
        try {
            return new org.json.JSONObject(hgApi(base, "{\"action\":\"status\"}"))
                    .optBoolean("active", false);
        } catch (Exception e) { return false; }
    }

    /** 给遥控台发一条命令 */
    String hgCmd(String base, String action, String extra) {
        String json = "{\"action\":\"" + action + "\"" + (extra == null ? "" : "," + extra) + "}";
        String r = hgApi(base, json);
        Log.i(TAG, "hg cmd " + action + (extra == null ? "" : " " + extra) + " -> " + r);
        return r;
    }

    /** 中文或阿拉伯数字转成数：「第十二集」和「第12集」都要认 */
    int cnNumber(String s) {
        if (s == null || s.length() == 0) return 0;
        try { return Integer.parseInt(s); } catch (Exception ignored) {}
        String d = "零一二三四五六七八九";
        int n = 0, cur = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            int k = d.indexOf(c);
            if (k >= 0) cur = k;
            else if (c == '十') { n += (cur == 0 ? 1 : cur) * 10; cur = 0; }
            else if (c == '百') { n += (cur == 0 ? 1 : cur) * 100; cur = 0; }
            else if (c == '两') cur = 2;
            else return 0;
        }
        return n + cur;
    }

    /** 从「跳到第12集」「看第三集」里抠集数，抠不到给 0 */
    int episodeOf(String t) {
        if (t == null) return 0;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("第\\s*([0-9]+|[零一二三四五六七八九十百两]+)\\s*[集话話期]")
                .matcher(t);
        if (!m.find()) return 0;
        return cnNumber(m.group(1));
    }

    /**
     * 红果播放中的控制词。
     *
     * 跟手机上那个网页的按钮一一对应：上一集 previous、下一集 next、
     * 「播放此集」episode{value}、暂停 pause、继续 resume、±15 秒 forward/backward。
     * 电视上真正在跑的是红果，我们内置播放器此刻是空的，所以命令必须发给它。
     */
    void hongguoControl(String base, String t) {
        if (t.contains("停止") || t.contains("关掉") || t.contains("关闭")
                || t.contains("退出") || t.contains("别看了")) {
            hgCmd(base, "pause", null);
            say("已暂停。要退出播放，遥控器上按一下返回。");
            return;
        }
        int ep = episodeOf(t);
        if (ep > 0) {
            hgCmd(base, "episode", "\"value\":" + ep);
            say("已跳到第" + ep + "集。");
            return;
        }
        if (t.contains("上一集") || t.contains("上集")) {
            hgCmd(base, "previous", null);
            say("上一集。");
            return;
        }
        if (t.contains("下一集") || t.contains("下集") || t.contains("跳过")) {
            hgCmd(base, "next", null);
            say("下一集。");
            return;
        }
        if (t.contains("快退") || t.contains("倒退") || t.contains("后退")) {
            hgCmd(base, "backward", null);
            say("倒退十五秒。");
            return;
        }
        if (t.contains("快进") || t.contains("前进")) {
            hgCmd(base, "forward", null);
            say("前进十五秒。");
            return;
        }
        if (t.contains("暂停")) {
            hgCmd(base, "pause", null);
            say("已暂停。");
            return;
        }
        hgCmd(base, "resume", null);
        say("继续播放。");
    }

    /** 往遥控台发一条命令，返回响应 JSON（失败给空串） */
    String hgApi(String base, String json) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(base + "/api").openConnection();
            c.setConnectTimeout(5000);
            c.setReadTimeout(20000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("X-Control-Request", "1");     // 少这个头会回 403
            c.setRequestProperty("Origin", base.substring(0, base.indexOf('/', 7)));
            c.setRequestProperty("Referer", base);
            OutputStream os = c.getOutputStream();
            os.write(json.getBytes(StandardCharsets.UTF_8));
            os.close();
            InputStream is = c.getInputStream();
            String r = readAll(is);
            is.close();
            return r == null ? "" : r;
        } catch (Exception e) {
            Log.w(TAG, "hg api failed: " + e.getMessage());
            return "";
        }
    }

    /**
     * 用红果自己的遥控接口搜剧并开播。
     *
     * 比照着界面点坐标强得多：接口收中文（不用赌拼音）、按 id 播放（不会点岔）、
     * 一次请求就到底（不用等页面一层层加载），还能直接问它现在播到第几集。
     *
     * @return 接口确认已经在放这部
     */
    boolean playDramaViaApi(String kw, String spoken) {
        if (kw == null || kw.length() == 0) return false;

        int sw = 1280, shh = 800;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(\\d{3,4})x(\\d{3,4})").matcher(sh("wm size"));
        if (m.find()) { sw = Integer.parseInt(m.group(1)); shh = Integer.parseInt(m.group(2)); }

        // 一、先试缓存里的地址（一个请求的事，App 在后台也能用）。
        String base = hgProbe();

        // 进程压根不在，说明它是被杀掉重起的：遥控服务这时还没起，堆里不可能有
        // 地址。实测这种情况下连读两次都要白等 8 秒（导出的 16MB 堆里一个 url 都
        // 没有），而点扫码后 4 秒弹窗就出来了。所以直接跳到点扫码那一档。
        boolean fresh = sh("pidof " + HG_PKG).trim().length() == 0;

        // 二、读堆只在它留在前台时才有意义。源码里 PhoneConsole.stop() 在切后台时
        // 就把遥控服务关了，url 那时已经不在堆里——实测后台状态下导出的 16MB 堆里
        // 一个地址都搜不到，白等 6 秒。所以先判断在不在前台，不在就先拉起来再读。
        boolean fg = hgForeground();
        if (base.length() == 0 && fg && !fresh) base = hgUrlFromHeap();

        // 三、不在前台 / 读不到：拉起来再读一次（这时服务会重建，新地址进堆）。
        if (base.length() == 0 && !fresh) {
            if (!hgForeground()) {
                Log.i(TAG, "hg: bring to front");
                hgLaunch(8000, 4);
            }
            base = hgUrlFromHeap();
        }
        if (base.length() > 0) { hgBaseCache = base; hgPrefSet("hg_base", base); }

        // 四、进程全新（遥控服务压根没起）才点一次「扫码」。这里直接调 hgControlUrl，
        // 不走 hgBase——否则它会再读一遍堆，又白等 5 秒。
        if (base.length() == 0) {
            if (!hgForeground()) hgLaunch(8000, 4);
            base = hgControlUrl(sw, shh);
            if (base.length() > 0) { hgBaseCache = base; hgPrefSet("hg_base", base); }
        }
        if (base.length() == 0) { Log.w(TAG, "hg: no control url"); return false; }
        Log.i(TAG, "hg control: " + base);

        // 红果的搜索是严格子串匹配，用户那句话多半搜不到（多字/错字），
        // 所以按梯队试：原词 → 逐字缩短 → 中段切片 → 模型猜名。
        StringBuilder usedQ = new StringBuilder();
        org.json.JSONArray arr = hgSearchLadder(base, kw, spoken, usedQ);
        if (arr == null) {
            Log.w(TAG, "hg: no result for " + kw);
            sh("input keyevent 4");
            return false;
        }
        String q = usedQ.toString();
        Log.i(TAG, "hg search: " + kw + " -> " + q + " (" + arr.length() + "条)");

        String id = "", name = "";
        int scope = 0;
        try {
            int idx = hgChoose(arr, spoken, kw, q);
            org.json.JSONObject it = arr.getJSONObject(idx);
            id = it.optString("id");
            name = it.optString("title", "");
            scope = it.optInt("scope", 0);
            if (id.length() == 0) { sh("input keyevent 4"); return false; }
        } catch (Exception e) {
            Log.w(TAG, "hg search parse failed", e);
            sh("input keyevent 4");
            return false;
        }

        Log.i(TAG, "hg pick: " + name + " (" + id + ")");
        String pr = hgApi(base, "{\"action\":\"play\",\"id\":\"" + id
                + "\",\"source\":\"search\",\"scope\":" + scope + "}");
        Log.i(TAG, "hg play: " + pr);
        if (pr.length() == 0) { hgLastError = ""; return false; }
        hgLastError = "";
        hgPrepareAudio();
        // 这里千万别按 BACK 去关弹窗：播放页刚起来，一按就退回详情页，等于没播。
        // 弹窗在开播后会自己收起来。
        // 但要把我们那张「正在找短剧」的等待画面收掉，否则它被红果盖在后台，
        // 用户退出红果时会看到一张定格的等待画面。
        try { TvActivity.closeUi(); } catch (Exception ignored) {}

        // 开播后隔一会儿问一次状态，兼做两件事：确认放的是不是这部剧、以及
        // 「被按了暂停就按回来」。
        //
        // 后者是实测踩出来的：接口回「已发送到电视」、播放页也起来了，但语音
        // 播报那一下会短暂抢走音频焦点，红果就停在第一帧不动了（media_session
        // 里能看到 position 定在那儿、speed=0），而且它自己不会恢复。用户看到
        // 的就是「剧打开了但没在放」，所以这里必须补一次 resume。
        boolean resumed = false;
        for (int i = 0; i < 10; i++) {
            nap(800);
            String st = hgApi(base, "{\"action\":\"status\"}");
            if (st.length() == 0) continue;
            try {
                org.json.JSONObject j = new org.json.JSONObject(st);
                if (!j.optBoolean("active", false)) continue;
                String t = j.optString("title", "");
                Log.i(TAG, "hg status: " + t + " ep" + j.optInt("episode", 0)
                        + "/" + j.optInt("episodes", 0) + " playing=" + j.optBoolean("playing", false));
                if (!j.optBoolean("playing", false) && !resumed) {
                    resumed = true;
                    Log.i(TAG, "hg paused after play, resume: "
                            + hgApi(base, "{\"action\":\"resume\"}"));
                    continue;      // 让它再跑一轮，确认真的动起来了
                }
                if (!j.optBoolean("playing", false)) {
                    // 0.16.30 遇到单集无兼容片源时，status 仍是 active=true、playing=false。
                    // 以前补一次 resume 后直接 return true，嘴上成功、屏幕却是错误页。
                    if (hgPlaybackError()) {
                        hgLastError = "这一集没有符合解码能力的片源，可以换一集，或在红果里切换解码方式。";
                        Log.w(TAG, "hg episode source/decoder unavailable: " + t
                                + " ep" + j.optInt("episode", 0));
                        return false;
                    }
                    continue;      // 普通起播缓冲多等一轮，不急着报错
                }
                // 实际标题常常比嘴上说的更完整（说「聚宝仙盆砸灵根」，真名是
                // 《聚宝仙盆之杂灵根才是真BOSS》），而且带同音错字，纯比子串会
                // 把「播对了」误判成「播错了」，进而退回更不准的中继。所以按
                // 「共享汉字够多」判同一部。
                // 回到这里只做个记录，不再据此判失败。片名是模型在真实候选里挑的，
                // 用户又可能只在描述剧情，这时按字面判「播错」会把正常情况打回去，
                // 变成电视上明明在放、嘴里却说「没找到」，然后去中继白找一圈。
                if (t.length() > 0 && !(t.contains(kw) || kw.contains(t)
                        || hgSharedChars(spoken, t) >= 2)) {
                    Log.w(TAG, "hg title differs from speech: want=" + kw + " got=" + t);
                }
                return true;
            } catch (Exception ignored) {}
        }
        // 接口已经受理，电视可能还在缓冲；查不到状态别急着判失败去换中继
        return true;
    }

    /**
     * 按梯队把搜索词丢给红果，返回第一份有结果的东西。
     *
     * 实测红果搜索是严格子串匹配：搜索词必须原样出现在标题里，多一字、少一字、
     * 错一字都是 0 条（「聚宝仙盆砸灵根」「聚宝仙盆杂灵根」「聚宝仙盆之神界篇」
     * 全空，只有「聚宝仙盆」能搜到）。所以顺序是：
     *
     *   一、原词。用户说得准就直接中，最常见的情况只花一次请求。
     *   二、逐字缩短的前缀链。「聚宝仙盆砸灵根」→「聚宝仙盆砸灵」→…→「聚宝仙盆」，
     *       命中即停。保留得越长红果排得越准（搜「聚宝仙盆」第一条是正季，
     *       搜「聚宝」第一条就跑到第十七季去了），所以砍到能搜到就不要再砍。
     *   三、中段切片。有些剧名的特征在后半段（「杂灵根才是真BOSS」比「聚宝仙盆」
     *       独特得多），前缀全空时按长度递减试一遍中间窗口。
     *   四、模型猜名。前面全空说明用户根本没在念片名，交给模型联想。
     *
     * @param used 出参：真正命中的那个词（挑片和事后校验都要用它）
     * @return 最多 10 条候选；全空给 null
     */
    org.json.JSONArray hgSearchLadder(String base, String kw, String spoken, StringBuilder used) {
        String k = hgClean(kw);
        if (k.length() == 0) return null;

        // 一、原词
        org.json.JSONArray a = hgSearchOne(base, k);
        if (a != null) {
            if (hgLooksRelevant(a, spoken)) { used.setLength(0); used.append(k); return a; }
            Log.i(TAG, "hg search: " + k + " hit but irrelevant, keep looking");
        }

        // 二、前缀链。片名极少超过 8 个字，口语再长也先切到 8 位，不然要试十几次。
        // 下限取一半：砍掉四分之三还叫「同名」是不成立的 —— 实测「捡了个破盆子
        // 砸人升级」一路砍到「捡了个」，红果真返回 3 条《捡了个失忆女魔头当娘子》
        // 这种毫不相干的剧，播出去就是乱放。
        String head = k.length() > 8 ? k.substring(0, 8) : k;
        int floor = Math.max(3, (head.length() + 1) / 2);
        for (int n = head.length() - 1; n >= floor; n--) {
            String t = head.substring(0, n);
            a = hgSearchOne(base, t);
            Log.i(TAG, "hg search prefix: " + t + " -> " + (a == null ? 0 : a.length()));
            if (a != null) {
                if (hgLooksRelevant(a, spoken)) { used.setLength(0); used.append(t); return a; }
                // 命中了却对不上：再往下砍只会更泛，没意义，直接换招
                Log.i(TAG, "hg search prefix: " + t + " irrelevant, give up on prefixes");
                break;
            }
        }

        // 三、中段切片：有些剧名的特征词在后半段（「杂灵根才是真BOSS」比「聚宝仙盆」
        // 独特得多）。同样不许缩太狠，最多试 6 次，别让点播变慢。
        int budget = 6;
        int minLen = Math.max(4, (k.length() + 1) / 2);
        for (int len = k.length() - 2; len >= minLen && budget > 0; len--) {
            for (int st = 1; st + len <= k.length() && budget > 0; st++) {
                String t = k.substring(st, st + len);
                budget--;
                a = hgSearchOne(base, t);
                Log.i(TAG, "hg search mid: " + t + " -> " + (a == null ? 0 : a.length()));
                if (a != null && hgLooksRelevant(a, spoken)) {
                    used.setLength(0); used.append(t); return a;
                }
            }
        }

        // 四、模型猜名
        return hgSearchByGuess(base, k, spoken, used);
    }

    /**
     * 这批结果里有没有一条跟用户原话真的对得上。
     *
     * 光「搜到了」不算数：搜「捡了个」能搜到三条，全是别的剧。判据是至少两个
     * 「实词汉字」重合 —— 「的、了、个」这种谁都有，不能算。
     */
    boolean hgLooksRelevant(org.json.JSONArray arr, String spoken) {
        if (arr == null) return false;
        int n = Math.min(arr.length(), 10);
        for (int i = 0; i < n; i++) {
            org.json.JSONObject it = arr.optJSONObject(i);
            if (it == null) continue;
            if (hgRealChars(spoken, it.optString("title", "")) >= 2) return true;
        }
        return false;
    }

    /** 两串共有的「实词」汉字个数（虚词不算） */
    int hgRealChars(String a, String b) {
        if (a == null || b == null) return 0;
        Set<Character> sa = new HashSet<Character>();
        for (int i = 0; i < a.length(); i++) {
            char c = a.charAt(i);
            if (isHan(c) && !isStopChar(c)) sa.add(c);
        }
        int n = 0;
        Set<Character> seen = new HashSet<Character>();
        for (int i = 0; i < b.length(); i++) {
            char c = b.charAt(i);
            if (isHan(c) && !isStopChar(c) && sa.contains(c) && seen.add(c)) n++;
        }
        return n;
    }

    /** 这些字几乎每句话都有，拿来判断「像不像」会全中，要排掉 */
    boolean isStopChar(char c) {
        return "的了个一是就都在有和与之什么这那你我他她它们很还也把被给让对从到为没不要会能想看做说点".indexOf(c) >= 0;
    }

    /** 搜一次，没有结果给 null（有结果时最多 10 条，红果一页就给这些） */
    org.json.JSONArray hgSearchOne(String base, String q) {
        if (q == null || q.length() == 0) return null;
        String sr = hgApi(base, "{\"action\":\"search\",\"kind\":\"search\",\"page\":1,\"query\":\""
                + q.replace("\\", "").replace("\"", "") + "\"}");
        if (sr.length() == 0) return null;
        try {
            org.json.JSONArray a = new org.json.JSONObject(sr).optJSONArray("items");
            return (a == null || a.length() == 0) ? null : a;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 最后一招：让模型凭自己的知识猜几个片名，逐个搜。
     *
     * 走到这里说明用户压根没在念片名（「那个捡了破盆子砸人升级的短剧」），
     * 前面的截断全落空。模型不一定猜得中，猜中就是白捡，猜不中也不比直接
     * 报「没找到」更差。
     */
    org.json.JSONArray hgSearchByGuess(String base, final String kw, final String spoken, StringBuilder used) {
        try {
            java.util.concurrent.FutureTask<String> task =
                    new java.util.concurrent.FutureTask<String>(
                            new java.util.concurrent.Callable<String>() {
                                public String call() throws Exception {
                                    String sys = "用户在找一部短剧，但他说的是口语：可能记混了名字，"
                                            + "也可能只在描述剧情。请猜 3 个他可能想看的短剧名，"
                                            + "一行一个，只写片名，不要序号、不要解释。\n"
                                            + "必须是真实存在的中文短剧；不确定就输出空，不要编造。\n"
                                            + "必须对得上用户话里的具体特征（比如「破盆子」对应《聚宝仙盆》），"
                                            + "只是题材相近、听着像那类剧的，一律不要输出。";
                                    return askLLMOnce(sys, kw, 90);
                                }
                            });
            llmExec.execute(task);
            String r = task.get(4, TimeUnit.SECONDS);
            if (r == null) return null;
            for (String line : r.split("\n")) {
                String cand = hgClean(line.replaceAll("^\\s*[0-9一二三四五六七八九]+[.、)）]?\\s*", ""));
                if (cand.length() < 2 || cand.length() > 20) continue;
                org.json.JSONArray a = hgSearchOne(base, cand);
                Log.i(TAG, "hg guess: " + cand + " -> " + (a == null ? 0 : a.length()));
                if (a == null) continue;
                // 猜名这条路要留一道最低门槛：模型经常给出「题材相近」的剧，
                // 实测「捡了个破盆子砸人升级」被猜成《我不是神仙》——听着合理，
                // 其实毫无关系。至少得跟原话有一个实词重合（「破盆子」对「盆」）。
                String top = a.optJSONObject(0) == null ? "" : a.optJSONObject(0).optString("title", "");
                if (hgRealChars(spoken, top) < 1) {
                    Log.i(TAG, "hg guess: " + top + " shares nothing with speech, skip");
                    continue;
                }
                used.setLength(0); used.append(cand); return a;
            }
        } catch (Exception e) {
            Log.w(TAG, "hg guess failed", e);
        }
        return null;
    }

    /**
     * 从候选里挑出用户真正想看的那一部。
     *
     * 这一步是「猜」的关键。说「聚宝仙盆砸灵根」时，片库回的是《聚宝仙盆》
     * 《聚宝仙盆之杂灵根才是真BOSS》《聚宝仙盆神界篇》一大串，字面上前两条
     * 都带「聚宝仙盆」，只有语义能分出「砸灵根」=「杂灵根」。所以先让模型挑，
     * 挑不出来再按字面兜底。
     */
    int hgChoose(org.json.JSONArray arr, String spoken, String kw, String q) {
        int n = arr.length();
        if (n <= 1) return 0;

        // 原话里还有片名之外的实词：说明他要的是这个名字一族里更具体的那部。
        // 说「聚宝仙盆砸灵根」，片库里《聚宝仙盆》和《聚宝仙盆之杂灵根才是真BOSS》
        // 并存，光看搜到的第一跳是「聚宝仙盆」，就会播成 119 集那部正剧。
        //
        // 判据很直白：多出来的字能不能在候选标题里找到。
        //   「砸灵根」→《…之杂灵根才是真BOSS》里有「灵」「根」，说明这是真特征；
        //   「屠龙」  →《万妖图录传》里一个都没有，说明只是语音听错了，不用折腾。
        Set<Character> extra = hgExtraSet(spoken, kw);
        int extraHit = 0;
        for (int i = 0; i < n; i++) {
            org.json.JSONObject it = arr.optJSONObject(i);
            String t = it == null ? "" : it.optString("title", "");
            int h = 0;
            for (Character c : extra) if (t.indexOf(c) >= 0) h++;
            if (h > extraHit) extraHit = h;
        }

        // 说全了、也没多出有意义的字，候选里又有同名那部：直接用，省一次模型调用。
        // 「万妖图录传」这种最常见的情况走这条，一毫秒都不多花。
        if (extraHit == 0 && q.equals(hgClean(kw))) {
            for (int i = 0; i < n; i++) {
                org.json.JSONObject it = arr.optJSONObject(i);
                if (it != null && q.equals(it.optString("title", ""))) {
                    Log.i(TAG, "hg choose: exact #" + (i + 1) + " " + q);
                    return i;
                }
            }
        }
        if (extraHit > 0) Log.i(TAG, "hg choose: extra words hit " + extraHit + ", ask llm");

        int p = llmPickDrama(spoken, arr);
        if (p >= 0 && p < n) { Log.i(TAG, "hg choose: llm #" + (p + 1)); return p; }

        // 模型不可用、或说「都不像」：按跟用户原话共享的汉字数打分。
        // 「第N季」扣分 —— 用户一般说的是正季，不是第十七季。
        int best = 0, bestScore = Integer.MIN_VALUE;
        for (int i = 0; i < n; i++) {
            org.json.JSONObject it = arr.optJSONObject(i);
            String t = it == null ? "" : it.optString("title", "");
            int sc = hgSharedChars(spoken, t);
            if (t.matches(".*第[一二三四五六七八九十百零0-9]+季.*")) sc -= 3;
            if (sc > bestScore) { bestScore = sc; best = i; }
        }
        Log.i(TAG, "hg choose: literal #" + (best + 1) + " score=" + bestScore);
        return best;
    }

    /**
     * 让模型在真实候选里挑一部。
     *
     * 模型不知道片库里有什么，但它知道「砸灵根」八成是「杂灵根」的误听，也能看出
     * 哪条标题同时命中了用户说过的所有特征词。它只在真实候选里选，编不出不存在的剧。
     */
    int llmPickDrama(String spoken, org.json.JSONArray arr) {
        try {
            final int n = Math.min(arr.length(), 10);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < n; i++) {
                org.json.JSONObject it = arr.optJSONObject(i);
                if (it == null) continue;
                sb.append(i + 1).append(". ").append(it.optString("title", ""));
                String badge = it.optString("badge", "");
                if (badge.length() > 0) sb.append("（").append(badge).append("）");
                sb.append("\n");
            }
            final String sys = "你是短剧点播的选片器。用户想看某部短剧，但他是用嘴说的：\n"
                    + "· 会多说或少说几个字\n"
                    + "· 会有同音错字，要按读音和语义合并着看（砸≈杂、坠≈赘、战≈斩、屠龙≈图录）\n"
                    + "· 也可能在描述剧情，不是在念片名\n"
                    + "下面是片库里搜到的候选，只有一部分字对得上。选出用户真正想看的那一部，"
                    + "只输出候选前面的序号数字，不要输出任何其它字符。\n"
                    + "判断顺序：\n"
                    + "1. 用户说到的特征词，候选标题里能对上的优先\n"
                    + "2. 同一部剧有正季（没有副标题、没有季号）时，优先选正季；"
                    + "只有用户明确说到了副标题里的词（例如「灵根」「神界」），才选带副标题的那部\n"
                    + "3. 有很多「第N季」时，选没有季号的那一条\n"
                    + "如果确实都不像，输出 0。";
            final String u = "用户说：" + (spoken == null ? "" : spoken) + "\n候选：\n" + sb;
            java.util.concurrent.FutureTask<String> task =
                    new java.util.concurrent.FutureTask<String>(
                            new java.util.concurrent.Callable<String>() {
                                public String call() throws Exception { return askLLMOnce(sys, u, 8); }
                            });
            llmExec.execute(task);
            String r;
            try {
                r = task.get(3, TimeUnit.SECONDS);
            } catch (java.util.concurrent.TimeoutException te) {
                task.cancel(true);
                Log.w(TAG, "llm drama pick timeout");
                return -1;
            }
            int idx = -1;
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("[0-9]+").matcher(r == null ? "" : r);
            if (m.find()) idx = Integer.parseInt(m.group());
            Log.i(TAG, "llm drama pick: [" + r + "] -> " + idx);
            if (idx <= 0 || idx > n) return -1;
            return idx - 1;
        } catch (Exception e) {
            Log.w(TAG, "llm drama pick failed", e);
            return -1;
        }
    }

    /** 两串共有多少个不同的汉字（标点、数字、字母都不算） */
    int hgSharedChars(String a, String b) {
        if (a == null || b == null) return 0;
        Set<Character> sa = new HashSet<Character>();
        for (int i = 0; i < a.length(); i++) {
            char c = a.charAt(i);
            if (isHan(c)) sa.add(c);
        }
        int n = 0;
        Set<Character> seen = new HashSet<Character>();
        for (int i = 0; i < b.length(); i++) {
            char c = b.charAt(i);
            if (isHan(c) && sa.contains(c) && seen.add(c)) n++;
        }
        return n;
    }

    boolean isHan(char c) { return c >= 0x4E00 && c <= 0x9FFF; }

    /**
     * 原话里、片名之外还剩哪些实词。
     *
     * 「我要看聚宝仙盆砸灵根什么短剧」跟片名「聚宝仙盆」一比，多出「砸」「灵」「根」。
     * 这三个字就是用户和片库之间唯一的桥：要看它出没出现在候选标题里，才知道用户
     * 是在说一部更具体的剧，还是只是把名字听错了。
     *
     * @return 多出来的汉字集合（「我想看」「什么短剧」这类口水不算）
     */
    Set<Character> hgExtraSet(String spoken, String kw) {
        Set<Character> out = new HashSet<Character>();
        if (spoken == null) return out;
        String fill = "我要看想放播放帮找这那个的短剧漫微什么一部请给我能吗呀啊嗯";
        Set<Character> inKw = new HashSet<Character>();
        String k = hgClean(kw);
        for (int i = 0; i < k.length(); i++) inKw.add(k.charAt(i));
        for (int i = 0; i < spoken.length(); i++) {
            char c = spoken.charAt(i);
            if (isHan(c) && !inKw.contains(c) && fill.indexOf(c) < 0) out.add(c);
        }
        return out;
    }

    /** 去掉空白、引号、书名号和常见标点，只留能拿去搜的字 */
    String hgClean(String s) {
        if (s == null) return "";
        return s.replaceAll("[\\s《》〈〉<>\"'“”‘’「」『』【】\\[\\]()（）,，.。!！?？、;；:：…—~～/\\\\|\\-]", "").trim();
    }

    /**
     * 从候选里挑一条真的能播的。
     *
     * 采集站的「有这部片」和「直链能播」是两回事：实测《英雄》在 U酷资源88 上
     * 给出的 m3u8 是死的，一路走到 nPlayer 才弹「此文件不可播放：110」。
     * 与其让用户对着黑屏等，不如播放前花一两秒探一下，坏的直接跳过换源。
     *
     * @param prefer 优先试的下标（模型选中的那条），其余按顺序补
     * @param tries  最多试几条，太多会让点播越来越慢
     */
    MovieClient.Item pickPlayable(List<MovieClient.Item> items, int prefer, int tries, String kw) {
        List<MovieClient.Item> order = new ArrayList<MovieClient.Item>();
        if (prefer >= 0 && prefer < items.size()) order.add(items.get(prefer));
        for (int i = 0; i < items.size(); i++) if (i != prefer) order.add(items.get(i));

        int n = Math.min(order.size(), Math.max(1, tries));
        MovieClient.Item proxied = null;      // 需要改写的备选：只能交 nPlayer
        String proxiedUrl = null;
        for (int i = 0; i < n; i++) {
            MovieClient.Item cand = order.get(i);
            String play = preparePlayableUrl(cand.url);
            if (play == null) {
                Log.i(TAG, "dead link, skip: " + cand.label() + " | " + cand.source);
                continue;
            }
            if (!play.contains("/hls?u=")) {
                // 直连能播的源优先：走内置播放器，语音暂停/继续还能用
                if (i > 0) Log.i(TAG, "link ok after " + i + " dead/skip: " + cand.label() + " | " + cand.source);
                cand.url = play;
                return cand;
            }
            if (proxied == null) { proxied = cand; proxiedUrl = play; }
        }
        if (proxied != null) {
            Log.i(TAG, "only rewritten links available, hand to nplayer: " + proxied.label() + " | " + proxied.source);
            proxied.url = proxiedUrl;
            return proxied;
        }
        return null;
    }

    /**
     * 把直链变成播放器真的打得开的地址，返回 null 表示这条死了。
     *
     * 采集站的 m3u8 有两套写法（同一批 CMS 模板）：
     *   ① 相对路径            3000k/hls/mixed.m3u8      播放器自己能拼
     *   ② 省略域名的绝对路径   /2024.../hls/index.m3u8   播放器会拼成
     *      .../hls/2024.../index.m3u8 然后 404（nPlayer 报「不可播放：110」）
     * 魔都、U酷这两个搜索质量最高的源正好是②，AES key 的 URI 也是这种。
     * 本地改写试过：MediaPlayer 不认带 AES 的本地 m3u8，nPlayer 又读不到应用私有目录。
     * 所以改成走 PC 端的一层代理 /hls?u=…，拿回来就是补全过的播放列表，
     * 分片仍然直接走源站，播放器看到的是一条普通 HLS 地址。
     */
    String preparePlayableUrl(String url) {
        if (url == null || url.length() == 0) return null;
        if (!url.startsWith("http")) return null;
        String low = url.toLowerCase();
        // 单文件 mp4（百度/夸克网盘代理）不能按 m3u8 那样下 512KB 去认：
        // 百度非会员实测 0.04MB/s，512KB 要十几秒，8 秒读超时一到 httpText 返回
        // null，整条链接被判死链 —— 表现就是「百度网盘里没找到」，其实链接是好的。
        // 只读 1KB 确认有响应就把地址交出去，能不能流畅放由播放器和限速决定。
        if (low.contains(".mp4")) {
            // 必须带闭区间的 Range：服务端 /bd.mp4 不带 Range 会拿到 502
            // （百度对整片请求一律 403），以前这里当死链处理，把好链接毙了。
            boolean alive = mp4Alive(url);
            Log.i(TAG, "mp4 probe " + (alive ? "ok" : "FAIL") + ": " + url);
            return alive ? url : null;
        }
        try {
            String body = httpText(url, 512 * 1024);
            if (body == null) return null;
            if (!body.contains("#EXTM3U")) {
                // mp4 这类单文件直接交给播放器，能不能解由它判断
                return url.toLowerCase().contains(".mp4") ? url : null;
            }
            // 一律过服务端代理，不再区分「播放器拼不拼得对」。
            // 采集站每条分片都要新开一条 TLS 连接（实测 1.0~1.7 秒/片），
            // 而一片只播 2~3 秒，握手吃掉一半时间，这才是卡的根子。
            // 服务端 /hls 会把分片改写成 /hs/<pid>/<n>.ts，复用长连接 + 落盘缓存
            // + 顺序预取（实测 0.09~0.33 秒/片），顺带也能拉自签证书的源。
            String proxied = movieService() + "/hls?u=" + URLEncoder.encode(url, "UTF-8");
            Log.i(TAG, "playlist -> proxy: " + proxied);
            return proxied;
        } catch (Exception e) {
            Log.w(TAG, "prepare fail: " + url + " (" + e.getClass().getSimpleName() + ")");
            return null;
        }
    }

    /**
     * 播放列表里有没有播放器拼不对的路径。
     *
     * 只认「省略域名的绝对路径」（/2024.../x.ts）和指向这种路径的 key。
     * 普通相对路径（3000k/hls/mixed.m3u8）MediaPlayer 自己能拼对，实测战狼、
     * 流浪地球这些走非凡的片子都是这样，不必绕代理 —— 少一跳、还能用语音暂停。
     */
    boolean needsRewrite(String body, String url) {
        if (hasBareAbsolute(body)) return true;
        if (!body.contains("#EXT-X-STREAM-INF")) return false;
        String sub = firstUriLine(body);
        if (sub == null) return true;
        try {
            String subBody = httpText(absolutize(sub, url), 1024 * 1024);
            if (subBody == null || !subBody.contains("#EXTINF")) return true;
            return hasBareAbsolute(subBody);
        } catch (Exception e) {
            return true;
        }
    }

    boolean hasBareAbsolute(String body) {
        for (String line : body.split("\n")) {
            String t = line.trim();
            if (t.length() == 0) continue;
            if (t.startsWith("#")) {
                if (t.contains("URI=\"/")) return true;
                continue;
            }
            if (t.startsWith("/") && !t.startsWith("//")) return true;
        }
        return false;
    }

    /** 把 m3u8 里的路径补成绝对地址：/x 补域名，x 补目录，//host 补协议 */
    String absolutize(String p, String refUrl) {
        try {
            if (p.startsWith("http://") || p.startsWith("https://")) return p;
            java.net.URL u = new java.net.URL(refUrl);
            String port = u.getPort() > 0 ? (":" + u.getPort()) : "";
            String origin = u.getProtocol() + "://" + u.getHost() + port;
            if (p.startsWith("//")) return u.getProtocol() + ":" + p;
            if (p.startsWith("/")) return origin + p;
            return refUrl.substring(0, refUrl.lastIndexOf('/') + 1) + p;
        } catch (Exception e) {
            return p;
        }
    }

    /** m3u8 里第一条非注释行（master playlist 的子列表地址） */
    String firstUriLine(String body) {
        for (String line : body.split("\n")) {
            String t = line.trim();
            if (t.length() > 0 && !t.startsWith("#")) return t;
        }
        return null;
    }

    /** 取文本（限大小，防止把整个电影当文本拉下来） */
    String httpText(String url, int max) throws Exception {
        return httpText(url, max, 8000);
    }

    /** 点播网盘要等服务端转存 + adb 点屏幕，默认 8 秒的读超时远不够 */
    String httpText(String url, int max, int readMs) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(5000);
            c.setReadTimeout(readMs);
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 8.1) AppleWebKit/537.36");
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) return null;
            return _readBody(c, max);
        } finally {
            try { c.disconnect(); } catch (Exception ignored) {}
        }
    }

    /**
     * 和 httpText 一样，但 4xx/5xx 也把正文交出来。
     * /bdapp/play 把失败原因写在 JSON 里（404 网盘里没有、409 电视正忙、502 搜索出错），
     * 用 httpText 一律变成 null，用户听到的是「服务没响应」—— 其实是没找到。
     */
    String httpBody(String url, int max, int readMs) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(5000);
            c.setReadTimeout(readMs);
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 8.1) AppleWebKit/537.36");
            int code = c.getResponseCode();
            InputStream is = null;
            try { is = code >= 400 ? c.getErrorStream() : c.getInputStream(); } catch (Exception ignored) {}
            if (is == null) return null;
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n, total = 0;
            while ((n = is.read(buf)) > 0) {
                bo.write(buf, 0, n);
                total += n;
                if (total > max) break;
            }
            is.close();
            return new String(bo.toByteArray(), "UTF-8");
        } finally {
            try { c.disconnect(); } catch (Exception ignored) {}
        }
    }

    private String _readBody(HttpURLConnection c, int max) throws Exception {
        InputStream is = c.getInputStream();
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n, total = 0;
        while ((n = is.read(buf)) > 0) {
            bo.write(buf, 0, n);
            total += n;
            if (total > max) break;
        }
        is.close();
        return new String(bo.toByteArray(), "UTF-8");
    }

    /** 直播播放中的控制词 */
    boolean isTvControl(String t) {
        if (TvActivity.isMoviePlaying()) return false;   // 电影有自己的一套控制
        if (TvActivity.instance == null && (live == null || !live.isActive())) return false;
        if (t.contains("吗") || t.contains("为什么") || t.contains("怎么")) return false;
        if (t.length() > 14) return false;
        return t.contains("关掉") || t.contains("关闭") || t.contains("停止") || t.contains("退出")
                || t.contains("暂停") || t.contains("继续") || t.contains("下一个台") || t.contains("上一个台")
                || t.contains("换台") || t.contains("换个台") || t.contains("下一台") || t.contains("上一台")
                || t.contains("换一个") || t.contains("别看了");
    }

    void doTvControl(String t) {
        final boolean inTv = TvActivity.instance != null;
        try {
            if (t.contains("下一个台") || t.contains("下一台") || t.contains("换台") || t.contains("换个台") || t.contains("换一个")) {
                String n = live.switchInSameGroup(1);
                if (n != null && inTv) TvActivity.switchTo(n);
                speak(n == null ? "没有别的台了。" : "好的，" + n + "。");
            } else if (t.contains("上一个台") || t.contains("上一台")) {
                String n = live.switchInSameGroup(-1);
                if (n != null && inTv) TvActivity.switchTo(n);
                speak(n == null ? "没有别的台了。" : "好的，" + n + "。");
            } else if (t.contains("暂停")) {
                live.pause(); speak("已暂停。");
            } else if (t.contains("继续")) {
                live.resume(); speak("继续播放。");
            } else {
                String cur = live.current();
                live.stop();
                if (inTv) {
                    try { TvActivity.instance.finish(); } catch (Exception ignored) {}
                }
                speak(cur.length() > 0 ? "已关闭" + cur + "。" : "已关闭电视直播。");
            }
        } catch (Exception e) { Log.e(TAG, "tvControl", e); }
    }

    /** 处理看电视请求：先从话里取出频道名，匹配播放列表 */
    void handleTv(String text) throws Exception {
        if (live == null) { speak("电视功能没有启用。"); return; }
        // 列表可能过期（iptv-api 定时更新），超过 10 分钟或为空则重拉
        if (live.channels.isEmpty()
                || System.currentTimeMillis() - live.lastRefresh > LiveTv.REFRESH_MS) {
            live.load();
        }
        if (live.channels.isEmpty()) { speak("还没拿到频道列表，稍后再试试。"); return; }

        String name = live.matchChannel(text);
        if (name == null) {
            // 没说具体频道，则先用大模型从话里提取（兼容「我想看广东的新闻台」这类说法）
            name = live.matchChannel(extractTvChannel(text));
        }
        if (name == null) {
            String cur = live.current();
            if (cur.length() > 0) { speak("现在放的是" + cur + "，你想换哪个台？"); return; }
            speak("你想看哪个台？可以说广东卫视、珠江台、体育台。");
            return;
        }

        boolean wasMusic = music.isActive();
        if (wasMusic) music.stop();

        /*
         * 画面交给 nPlayer 播放：
         *  - 它自带 ijkplayer/FFmpeg，能跟随 302 反盗链跳转，容错远好于系统 MediaPlayer
         *  - 支持 VIEW Intent 直接传 URL，可由语音直接唤起，无需进 App 菜单
         * 系统 MediaPlayer 不跟随 302，且裸 MediaPlayer 无 Surface 时只出声不出画。
         */
        final String target = name;
        String url = pickUrl(name);
        if (url == null || url.length() == 0) { speak("没有找到" + name + "的地址。"); return; }

        speak("好的，正在为你播放" + name + "。");
        boolean ok = false;
        if (LiveTv.needReferer(url)) {
            // 官方源要带 Referer，只有自带界面能做到（nPlayer 的 VIEW Intent 传不了请求头）
            try {
                if (!TvActivity.switchTo(target)) TvActivity.open(this, target);
                ok = true;
            } catch (Exception e) { Log.e(TAG, "open tv(app)", e); }
        }
        if (!ok && cfg("tv_player", "nplayer").equals("nplayer")) ok = openWithNPlayer(url);
        if (!ok) {
            try {
                if (!TvActivity.switchTo(target)) TvActivity.open(this, target);
                ok = true;
            } catch (Exception e) { Log.e(TAG, "open tv", e); }
        }
        if (!ok) speak("打开播放器失败。");
    }

    /** 取该频道的首选地址 */
    String pickUrl(String name) {
        try {
            java.util.List<String> l = live.channels.get(name);
            if (l == null || l.isEmpty()) return null;
            // 优先选 https 且不含重定向端口的源
            for (String u : l) if (u.startsWith("https")) return u;
            return l.get(0);
        } catch (Exception e) { return null; }
    }

    /** 用 nPlayer 打开播放地址（支持 VIEW Intent） */
    boolean openWithNPlayer(String url) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(android.net.Uri.parse(url), "application/x-mpegURL");
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            i.setClassName("com.newin.nplayer.pro", "com.newin.nplayer.activities.BridgeActivity");
            startActivity(i);
            Log.i(TAG, "opened with nPlayer: " + url);
            return true;
        } catch (Exception e) {
            Log.e(TAG, "nPlayer open fail", e);
            // 包名不存在时退回系统选择器
            try {
                Intent i = new Intent(Intent.ACTION_VIEW);
                i.setDataAndType(android.net.Uri.parse(url), "application/x-mpegURL");
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
                return true;
            } catch (Exception e2) { return false; }
        }
    }

    /** 用大模型把口语化的说法抽成频道名 */
    String extractTvChannel(String text) {
        try {
            String url = cfg("llm_url", "http://192.168.2.221:3065/v1/chat/completions");
            String key = cfg("llm_key", "");
            String model = cfg("llm_model", "deepseek-v4.1-flash");
            String prompt = "从用户的话里提取他想看的电视频道名。用户说：「" + text + "」。"
                    + "只输出频道名本身，不要任何解释。例如：广东卫视、CCTV-13、广东体育、大湾区卫视。"
                    + "如果没提到具体频道，输出空字符串。";
            JSONObject body = new JSONObject();
            body.put("model", model);
            JSONArray msgs = new JSONArray();
            msgs.put(new JSONObject().put("role", "user").put("content", prompt));
            body.put("messages", msgs);
            body.put("max_tokens", 30);
            body.put("enable_thinking", false);
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(5000); c.setReadTimeout(12000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            if (key.length() > 0) c.setRequestProperty("Authorization", "Bearer " + key);
            OutputStream os = c.getOutputStream();
            os.write(body.toString().getBytes(StandardCharsets.UTF_8)); os.close();
            InputStream is = c.getInputStream();
            String resp = readAll(is); is.close();
            String name = new JSONObject(resp).getJSONArray("choices").getJSONObject(0)
                    .getJSONObject("message").getString("content").trim();
            name = name.replace("\"", "").replace("《", "").replace("》", "").trim();
            Log.i(TAG, "tv channel guess: " + name);
            return name;
        } catch (Exception e) { Log.e(TAG, "extractTvChannel", e); return ""; }
    }

    boolean isControl(String t) {
        if (!music.isActive()) return false;
        // 疑问句不当作控制指令（如「为什么会停止」）
        if (t.contains("吗") || t.contains("为什么") || t.contains("怎么") || t.contains("什么")) return false;
        if (t.length() > 12) return false;
        return t.contains("停止") || t.contains("暂停") || t.contains("下一首") || t.contains("上一首")
                || t.contains("继续") || t.contains("别唱了") || t.contains("关闭音乐") || t.contains("别放了");
    }

    void doControl(String t) {
        if (t.contains("下一首")) { music.next(); }
        else if (t.contains("上一首")) { music.prev(); }
        else if (t.contains("继续")) { music.resume(); say("继续播放。"); }
        else if (t.contains("暂停")) { music.pause(); say("已暂停。"); }
        else { music.stop(); say("已停止。"); }
    }

    // ---------------- 告别 / 静默 ----------------

    boolean sleeping() {
        long now = System.currentTimeMillis();
        if (sleepUntil <= now) return false;
        // 刚喊过唤醒词后的 10 秒内放行：logcat 里 asr 行可能比唤醒行先到，
        // 不设宽限的话这一轮会被静默逻辑吞掉，表现为「喊了没反应」。
        return now - wakeSeenAt > 10000;
    }

    /**
     * 「再见」= 收工。说的是让我们闭嘴，而不是聊一句再见。
     * 注意别把点歌命中（「播放再见」「唱一首晚安」）当成告辞。
     */
    boolean isGoodbye(String t) {
        if (t == null) return false;
        if (t.length() > 12) return false;
        if (t.contains("吗") || t.contains("怎么") || t.contains("为什么")) return false;
        if (t.contains("播放") || t.contains("唱") || t.contains("歌") || t.contains("听")) return false;
        return t.contains("再见") || t.contains("拜拜") || t.contains("退下") || t.contains("晚安")
                || t.contains("歇着") || t.contains("关闭监听") || t.contains("别听了") || t.contains("睡觉吧");
    }

    void doGoodbye() {
        musicUnlockUntil = 0;
        silenceStreams();
        try { music.stop(); } catch (Exception ignored) {}
        try { if (live != null) live.stop(); } catch (Exception ignored) {}
        try {
            final TvActivity tv = TvActivity.instance;
            if (tv != null) tv.runOnUiThread(new Runnable() { public void run() {
                try { tv.finish(); } catch (Exception ignored) {}
            }});
        } catch (Exception ignored) {}
        int min = 30;
        try { min = Integer.parseInt(cfg("goodbye_minutes", "30")); } catch (Exception ignored) {}
        if (min < 1) min = 1;
        sleepUntil = System.currentTimeMillis() + min * 60000L;
        wakeSeenAt = 0;
        sleepWakeAt = 0;
        Log.i(TAG, "goodbye -> sleep " + min + " min");
        say("好的，我先退下了。叫我我就来。");
    }

    // ---------------- 音量 ----------------

    /**
     * 音量指令独立于音乐状态判断：不管是放歌、看电视还是什么都不放，都应该能调。
     * 因此不能塞进 isControl()（那里开头就 return !music.isActive()）。
     */
    boolean isVolumeControl(String t) {
        if (t == null) return false;
        if (t.length() > 14) return false;
        // 疑问句不问音量（如「声音为什么会变小」）
        if (t.contains("为什么") || t.contains("怎么") || t.contains("是不是")) return false;
        // 点歌场景不拦（如「播放声音大一点的歌」）
        if (t.contains("歌")) return false;
        if (t.contains("好听") || t.contains("声音好听")) return false;
        boolean volWord = t.contains("音量") || t.contains("分贝") || t.contains("声音")
                || t.contains("响度") || t.contains("声");
        // 「播放」只在没有音量词时才算点播。以前一刀切排除，导致放着音乐说
        // 「播放声音大一点」被丢给大模型，一句空话什么都没变。
        if (!volWord && t.contains("播放")) return false;
        if (t.contains("音量") || t.contains("分贝")) return true;
        boolean dir = t.contains("大") || t.contains("小") || t.contains("高") || t.contains("低")
                || t.contains("响") || t.contains("轻") || t.contains("减") || t.contains("加");
        if (volWord && dir) return true;
        // 放歌/看电视时常见的省略说法：「大一点」「小点声」「小声点」
        if (t.length() <= 4 && (t.contains("大") || t.contains("小"))) return true;
        return t.contains("太吵") || t.contains("有点吵") || t.contains("吵死");
    }

    /** 从「音量调到60」「音量60%」里抠出数字，抠不到返回 -1 */
    int parseVolNum(String t) {
        String d = t.replaceAll("[^0-9]", " ").trim();
        if (d.length() == 0) return -1;
        String first = d.split("\\s+")[0];
        if (first.length() > 3) return -1;
        try {
            int v = Integer.parseInt(first);
            return (v >= 0 && v <= 100) ? v : -1;
        } catch (Exception e) { return -1; }
    }

    void setAlarmVol(int v) {
        v = clampVol(v);
        boolean same = (v == alarmVol);
        alarmVol = v;
        try { am.setStreamVolume(AudioManager.STREAM_ALARM, v, 0); } catch (Exception e) { Log.e(TAG, "setVol", e); }
        // 看片/夸克 App 时声音走 MUSIC，那条流是解锁的，要一起改，否则语音调了没反应
        if (movieAudioActive()) {
            try { am.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0); } catch (Exception ignored) {}
        }
        if (same) { say("音量" + v); return; }
        // 两处都写：config.json 给用户看，alarm_vol.txt 保证即使 config.json 写不进去也不丢
        saveCfg("alarm_volume", String.valueOf(v));
        saveVolFile(String.valueOf(v));
        Log.i(TAG, "alarm volume -> " + v);
        say("音量" + v);
    }

    void doVolumeControl(String t) {
        int num = parseVolNum(t);
        if (num >= 0) { setAlarmVol(num); return; }
        if (t.contains("最大") || t.contains("最高") || t.contains("全开")) { setAlarmVol(VOL_MAX); return; }
        if (t.contains("最小") || t.contains("最低")) { setAlarmVol(VOL_MIN); return; }
        boolean down = t.contains("小") || t.contains("低") || t.contains("轻")
                || t.contains("减") || t.contains("吵");
        boolean up = t.contains("大") || t.contains("高") || t.contains("响") || t.contains("加");
        // 「小一点」轻推一档，「小很多/太小了」跨两档，避免一句一档调半天
        int step = (t.contains("很多") || t.contains("太多") || t.contains("太小") || t.contains("太大")) ? 20 : 10;
        if (down && !up) setAlarmVol(alarmVol - step);
        else if (up && !down) setAlarmVol(alarmVol + step);
        else say("现在音量" + alarmVol);
    }

    /** speak() 会抛异常，控制类指令不因为一次 TTS 失败就中断流程 */
    void say(String s) { try { speak(s); } catch (Exception ignored) {} }

    boolean isMusic(String t) {
        // 排除「听」的常见非点歌用法，避免闲聊被误判
        if (t.contains("听说") || t.contains("听不懂") || t.contains("听起来")
                || t.contains("听写") || t.contains("打听") || t.contains("医生听")) return false;
        if (t.contains("播放") || t.contains("歌单") || t.contains("音乐") || t.contains("唱歌")
                || t.contains("来一首") || t.contains("放一首") || t.contains("换一首")) return true;
        if (t.contains("想听") || t.contains("我要听") || t.contains("给我听") || t.contains("给我放")) return true;
        // 单独一个「听」必须同时出现「歌」才算点歌
        return t.contains("听") && t.contains("歌");
    }

    // ---------------------------------------------------------------- 有声书 / 播客
    //
    // 音源只在用户自己的网盘里：聚合站搜不到有声书（「单田芳」「有声小说」都是 0
    // 候选，那几个站只收影视），YouTube 那条路缺 key。所以这里只做三件事：
    // 按书名找到书 → 按文件名顺序播 → 每 15 秒记一次「听到第几集第几秒」。
    // 书放在网盘任意文件夹下都行（/有声书/三体/001.mp3），说「听书 三体」。

    boolean isAudioBook(String t) {
        if (t == null) return false;
        if (t.contains("听说") || t.contains("听不懂") || t.contains("听写")) return false;
        if (t.contains("听书") || t.contains("有声书") || t.contains("有声小说")
                || t.contains("有声读物") || t.contains("评书") || t.contains("相声")
                || t.contains("播客") || t.contains("讲书")) return true;
        // 没点名书目：接着上次那本
        return (t.contains("继续听") || t.contains("接着听")) && !t.contains("歌");
    }

    /** 有声书在放时的控制词。语义和音乐不同（「下一集」不是「下一首」） */
    boolean audioControl(String t) {
        if (audioBook.length() == 0) return false;
        if (System.currentTimeMillis() > audioBookUntil) return false;
        if (!music.isActive()) return false;
        if (t.contains("吗") || t.contains("为什么") || t.contains("怎么") || t.contains("什么")) return false;
        if (t.length() > 14) return false;
        boolean hit = t.contains("快进") || t.contains("快退") || t.contains("前进") || t.contains("倒退")
                || t.contains("下一集") || t.contains("上一集") || t.contains("下一章")
                || t.contains("上一章") || t.contains("暂停") || t.contains("继续")
                || t.contains("停止") || t.contains("不听了") || t.contains("关掉")
                || t.contains("退出");
        if (hit) doAudioControl(t);
        return hit;
    }

    void doAudioControl(String t) {
        if (t.contains("快进") || t.contains("前进")) { music.seekBy(15000); say("快进十五秒。"); }
        else if (t.contains("快退") || t.contains("倒退")) { music.seekBy(-15000); say("倒退十五秒。"); }
        else if (t.contains("下一集") || t.contains("下一章")) { music.next(); say("下一集。"); }
        else if (t.contains("上一集") || t.contains("上一章")) { music.prev(); say("上一集。"); }
        else if (t.contains("暂停")) { music.pause(); say("暂停。"); }
        else if (t.contains("继续")) { music.resume(); say("继续。"); }
        else {
            saveAudioProgress();
            music.stop();
            audioBook = "";
            audioSeq++;
            say("不听了。");
        }
    }

    /**
     * 从话里取书名。只剥固定词，不逐字删 ——「平凡的世界」里的「的」是书名的一部分。
     */
    String extractAudioTitle(String t) {
        String s = t == null ? "" : t;
        String[] junk = {"帮我", "麻烦你", "麻烦", "我想", "我要", "给我", "继续听", "接着听",
                "继续", "接着", "播放一下", "播放", "放一下", "放一首", "听一下", "听听",
                "听书", "有声书", "有声小说", "有声读物", "评书", "相声", "播客", "讲书",
                "全集", "一下", "一首", "吧", "。", "，", ",", "？", "?"};
        for (String w : junk) s = s.replace(w, "");
        s = s.replace("听", "").replace("书", "").trim();
        s = s.replaceAll("^的+|的+$", "").trim();
        if (s.length() < 1 || s.length() > 20) return "";
        return s;
    }

    void handleAudioBook(String text) throws Exception {
        // 换书之前先把上一本的进度落盘
        if (audioBook.length() > 0) { saveAudioProgress(); audioSeq++; }

        String book = extractAudioTitle(text);
        if (book.length() == 0) {
            try {
                JSONObject p = new JSONObject(httpBody(movieService() + "/audio/progress", 4096, 8000));
                book = p.optString("book");
            } catch (Exception ignored) {}
            if (book.length() == 0) {
                speak("你想听哪本书？把音频放网盘里，说书名就行。");
                return;
            }
            say("继续听" + book + "。");
        } else {
            say("好，正在找" + book + "。");
        }

        String body;
        try {
            body = httpBody(movieService() + "/audio/find?wd="
                    + URLEncoder.encode(book, "UTF-8"), 512 * 1024, 90000);
        } catch (Exception e) {
            Log.w(TAG, "audio find failed: " + e.getMessage());
            speak("电影服务连不上，稍后再试。");
            return;
        }
        JSONObject j = new JSONObject(body);
        if (!j.optBoolean("ok")) {
            Log.i(TAG, "audio miss: " + j.optString("msg"));
            // 网盘里没有这本书：直接把人送到随身听书（它自带 39 个源的聚合搜索），
            // 别只回一句「没找到」然后让用户自己去翻 App
            speak(book + "网盘里没有，我打开随身听书，你在里面搜一下。");
            try { openTarget("com.wang.ssts", "随身听书"); } catch (Exception ignored) {}
            return;
        }
        String realBook = j.optString("book", book);
        JSONArray items = j.optJSONArray("items");
        if (items == null || items.length() == 0) { speak("这本书里没有音频。"); return; }

        java.util.List<String[]> q = new java.util.ArrayList<String[]>();
        String base = movieService();
        for (int i = 0; i < items.length(); i++) {
            JSONObject it = items.getJSONObject(i);
            q.add(new String[]{it.optString("name"), base + it.optString("url")});
        }
        int idx = Math.max(0, Math.min(j.optInt("index", 0), q.size() - 1));
        int pos = Math.max(0, j.optInt("pos", 0));

        if (music.isActive()) music.stop();
        music.playUrls(q, idx, pos * 1000);
        audioBook = realBook;
        audioBookUntil = System.currentTimeMillis() + 6 * 60 * 60 * 1000L;
        startAudioReport(realBook);
        String ep = q.get(idx)[0];
        if (pos > 0) {
            say("接着听" + realBook + "，" + (pos / 60) + "分" + (pos % 60) + "秒。");
        } else {
            say("开始听" + realBook + "，共" + q.size() + "集。");
        }
        Log.i(TAG, "audio play: " + realBook + " idx=" + idx + " pos=" + pos + " n=" + q.size());
    }

    /** 每 15 秒把「听到第几集第几秒」报给服务端；换书/停止时线程自己退出 */
    void startAudioReport(final String book) {
        final int seq = ++audioSeq;
        new Thread(new Runnable() { public void run() {
            while (seq == audioSeq && music.isActive()) {
                try { Thread.sleep(15000); } catch (InterruptedException e) { return; }
                if (seq != audioSeq) return;
                int pos = music.position() / 1000;
                String name = music.currentName();
                if (pos > 0 && name.length() > 0) saveAudioProgress(book, pos, name);
            }
        }}, "audio-progress").start();
    }

    void saveAudioProgress() {
        saveAudioProgress(audioBook, music.position() / 1000, music.currentName());
    }

    void saveAudioProgress(String book, int pos, String name) {
        if (book == null || book.length() == 0 || pos <= 0) return;
        try {
            httpBody(movieService() + "/audio/progress?book=" + URLEncoder.encode(book, "UTF-8")
                    + "&pos=" + pos
                    + "&name=" + URLEncoder.encode(name == null ? "" : name, "UTF-8"), 2048, 6000);
        } catch (Exception ignored) {}
    }

    void handleMusic(String text) throws Exception {
        // 从听书切到点歌：先把听书进度落盘，否则下次「继续听」会从很早的位置开始
        if (audioBook.length() > 0) { saveAudioProgress(); audioBook = ""; audioSeq++; }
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
        c.setConnectTimeout(5000); c.setReadTimeout(20000);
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
        c.setConnectTimeout(5000); c.setReadTimeout(20000);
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

    /**
     * 单轮、独立 system 的 LLM 调用，不掺聊天历史。
     *
     * 片名抽取、候选挑片这类任务要的是稳定输出，混进闲聊上下文会跟着跑偏，
     * 所以单独开一条不带 history 的通道。
     */
    String askLLMOnce(String sys, String user, int maxTokens) throws Exception {
        String url = cfg("llm_url", "http://192.168.2.221:3065/v1/chat/completions");
        String key = cfg("llm_key", "");
        String model = cfg("llm_model", "deepseek-v4.1-flash");
        JSONObject body = new JSONObject();
        body.put("model", model);
        JSONArray msgs = new JSONArray();
        msgs.put(new JSONObject().put("role", "system").put("content", sys));
        msgs.put(new JSONObject().put("role", "user").put("content", user));
        body.put("messages", msgs);
        body.put("max_tokens", maxTokens);
        body.put("temperature", 0.1);
        body.put("enable_thinking", false);
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(4000); c.setReadTimeout(12000);
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        if (key.length() > 0) c.setRequestProperty("Authorization", "Bearer " + key);
        OutputStream os = c.getOutputStream();
        os.write(body.toString().getBytes(StandardCharsets.UTF_8)); os.close();
        InputStream is = c.getInputStream();
        String resp = readAll(is); is.close();
        JSONObject j = new JSONObject(resp);
        String out = j.getJSONArray("choices").getJSONObject(0).getJSONObject("message").optString("content", "");
        return out == null ? "" : out.trim();
    }

    /**
     * 让大模型判「这句话想干什么」，代替关键词硬匹配。
     *
     * 关键词有两处必漏：
     * 1. 「放个万妖图录传」里压根没有「短剧」二字，isDrama 返回 false，
     *    接着落到 isMovie 拿苹果 CMS 去搜，那边没有短剧，只能报「没找到」；
     * 2. 生僻剧名被 ASR 听成谐音（万妖图录传 → 万妖屠龙传），拿错名字去搜，
     *    搜到的要么是别的剧，要么一条都没有。
     * 这两件事规则补不了，交给模型一句话判完：要什么类型、名字是什么。
     *
     * 返回 "drama|万妖图录传" 这种形式，判不出来或超时返回空串，
     * 调用方退回原来的关键词链路——所以断网也不会哑。
     */
    String llmRoute(String text) {
        try {
            final String t = text;
            java.util.concurrent.FutureTask<String> task =
                    new java.util.concurrent.FutureTask<String>(
                            new java.util.concurrent.Callable<String>() {
                                public String call() { return llmRouteBlocking(t); }
                            });
            llmExec.execute(task);
            try {
                return task.get(5, TimeUnit.SECONDS);
            } catch (java.util.concurrent.TimeoutException te) {
                task.cancel(true);
                Log.w(TAG, "llm route timeout");
                return "";
            }
        } catch (Exception e) {
            Log.w(TAG, "llm route failed", e);
            return "";
        }
    }

    String llmRouteBlocking(String text) {
        try {
            String sys = "你是电视语音助手的意图分类器。只输出一行 JSON，不要解释、不要代码块、不要引号包裹。\n"
                    + "格式：{\"intent\":\"...\",\"title\":\"...\"}\n"
                    + "intent 必须是以下之一：\n"
                    + "  drama   想看短剧/微短剧（一集几分钟、几十上百集那种）\n"
                    + "  movie   想看长视频：电影、电视剧、综艺、动漫，以及 YouTube/油管上的视频、\n"
                    + "          用夸克网盘/百度网盘找的片（不是短剧）\n"
                    + "  music   想听歌、放音乐\n"
                    + "  volume  调音量（大声点、小声点、静音、音量调到N）\n"
                    + "  control 播放控制（暂停、继续、上一集、下一集、跳到第N集、快进、快退、停止、退出）\n"
                    + "  tv      对电视本身的操作（打开某个应用、关机、调亮度）\n"
                    + "  chat    其他一切（闲聊、问问题、问天气、问时间）\n"
                    + "title：只在 drama/movie/music 时填作品名本身，其余填空字符串。\n"
                    + "只去掉「我想看」「帮我放」「什么短剧」这类口水话，用户说的其它字一个都别丢。\n"
                    + "语音识别常把生僻名字写成同音字，例如「万妖图录传」被识别成\n"
                    + "「万妖屠龙传」、「赘婿」被识别成「坠婿」、「斩神」被识别成「战神」。\n"
                    + "如果 title 看着像谐音错字，请输出你认为正确的原名；拿不准就原样输出，\n"
                    + "绝对不要编造一个不存在的新名字。\n"
                    + "重要：不要为了「看起来像个正经片名」而砍字。宁可留着多余的字，\n"
                    + "也不要擅自缩成一个你熟悉的短名 —— 后面要拿它去片库里对真实标题，\n"
                    + "多留的字恰恰是区分同一系列不同剧的唯一线索。\n"
                    + "例：「我要看聚宝仙盆砸灵根什么短剧」→ title 填「聚宝仙盆砸灵根」，\n"
                    + "不要只填「聚宝仙盆」。";
            String r = askLLMOnce(sys, text, 90);
            if (r == null) return "";
            int a = r.indexOf('{'), b = r.lastIndexOf('}');
            if (a < 0 || b <= a) return "";
            org.json.JSONObject j = new org.json.JSONObject(r.substring(a, b + 1));
            String it = j.optString("intent", "").trim().toLowerCase();
            String ti = j.optString("title", "").trim();
            ti = ti.replace("《", "").replace("》", "").replace("\"", "").trim();
            if (it.length() == 0) return "";
            // title 只对这三类有意义，别的类型即便模型硬填也丢掉
            boolean wantsTitle = it.equals("drama") || it.equals("movie") || it.equals("music");
            if (!wantsTitle) ti = "";
            if (ti.matches("^[（(【\\[]?\\s*(空|无|没有|暂无|null|none|n/a)\\s*[）)】\\]]?\\.?$")) ti = "";
            Log.i(TAG, "llm route: " + it + " | " + ti);
            return it + "|" + ti;
        } catch (Exception e) {
            Log.w(TAG, "llm route failed", e);
            return "";
        }
    }

    /**
     * 让大模型从整句话里抽片名。
     *
     * 规则切词在这类口语上一定漏：说「我想看战狼这部电影」，删掉「电影」会剩
     * 「战狼这部」，拿它去搜，采集接口会返回一堆不相干的新剧（实测第一条是
     * 《第五名发家》）。所以片名交给模型，抽不出来再退回规则结果。
     */
    String llmExtractTitle(String text) {
        // 模型平时一两秒，偶尔会拖到七八秒。点播已经够慢了（搜索要十来秒），
        // 这里设个上限，超时就退回规则切词，别让用户干等。
        try {
            final String t = text;
            java.util.concurrent.FutureTask<String> task =
                    new java.util.concurrent.FutureTask<String>(
                            new java.util.concurrent.Callable<String>() {
                                public String call() { return llmExtractTitleBlocking(t); }
                            });
            llmExec.execute(task);
            try {
                return task.get(6, TimeUnit.SECONDS);
            } catch (java.util.concurrent.TimeoutException te) {
                task.cancel(true);
                Log.w(TAG, "llm title timeout, fallback to rule");
                return "";
            }
        } catch (Exception e) {
            Log.w(TAG, "llm title failed", e);
            return "";
        }
    }

    static final java.util.concurrent.ExecutorService llmExec =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    /**
     * 「长津湖二 / 长津湖第二部 / 长津湖Ⅱ」→「长津湖2」。
     *
     * 用户 2026-12-03：「我要看长津湖二，这个二字要改成 2 才能搜出长津湖2」。
     * 大模型多数时候会自己转，但不是每次都转，这里再兜一层（幂等）。
     * 只动**结尾**的中文/罗马数字，且不含「一」：「三国演义」「天下第一」
     * 里的字是片名本身，不能变成「3国演义」「天下第1」。
     */
    String normalizeSequel(String t) {
        if (t == null) return "";
        String s = t.trim();
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("^(.*?)(?:第\\s*)?([二三四五六七八九两ⅡⅢⅣⅤⅥ])(?:\\s*[部季])?$").matcher(s);
        if (!m.matches()) return s;
        String base = m.group(1).trim();
        if (base.length() < 2) return s;          // 「二」本身不是片名
        // 「一九四二」这种年份片名：结尾的「二」是年份的一部分，不是续集编号
        if (base.matches(".*[零一二三四五六七八九十百千万]$")) return s;
        String d;
        switch (m.group(2)) {
            case "二": case "两": case "Ⅱ": d = "2"; break;
            case "三": case "Ⅲ": d = "3"; break;
            case "四": case "Ⅳ": d = "4"; break;
            case "五": case "Ⅴ": d = "5"; break;
            case "六": case "Ⅵ": d = "6"; break;
            case "七": d = "7"; break;
            case "八": d = "8"; break;
            case "九": d = "9"; break;
            default: return s;
        }
        String out = base + d;
        if (!out.equals(s)) Log.i(TAG, "sequel normalized: " + s + " -> " + out);
        return out;
    }

    String llmExtractTitleBlocking(String text) {
        try {
            String sys = "你是影视点播的片名抽取器：从用户的一句话里取出他想看的那部片子或剧的名字。"
                    + "规则：只输出片名本身；不要书名号、引号、句末标点；"
                    + "不要「这部电影」「那部片」这类指代后缀；不要解释、不要加字；"
                    + "续集编号写成阿拉伯数字（战狼二 → 战狼2）。"
                    + "如果话里没有具体片名（例如只说「我想看电影」），输出空。";
            String r = askLLMOnce(sys, text, 24);
            if (r == null) return "";
            int nl = r.indexOf('\n');
            if (nl > 0) r = r.substring(0, nl);
            r = r.replace("《", "").replace("》", "").replace("\"", "")
                 .replace("“", "").replace("”", "").replace("「", "").replace("」", "")
                 .replace("这部电影", "").replace("那部电影", "")
                 .replace("这部片", "").replace("那部片", "").trim();
            r = r.replaceAll("^(片名|名字|电影名)[是为：:]+", "").trim();
            r = r.replaceAll("[。！？，、；：\\.!?,]+$", "").trim();
            // 模型有时不返回空串，而是写个「（空）」「无」「null」交差
            if (r.matches("^[（(【\\[]?\\s*(空|无|没有|暂无|null|none|n/a)\\s*[）)】\\]]?\\.?$")
                    || r.equalsIgnoreCase("null") || r.equalsIgnoreCase("none")) {
                Log.i(TAG, "llm title empty (model wrote placeholder: " + r + ")");
                return "";
            }
            if (r.length() == 0 || r.length() > 20) { Log.i(TAG, "llm title empty (no title in speech)"); return ""; }
            if (r.contains("没有") || r.contains("无法") || r.contains("抱歉") || r.contains("不知")) return "";
            r = normalizeSequel(r);
            Log.i(TAG, "llm title: " + r);
            return r;
        } catch (Exception e) {
            Log.w(TAG, "llm title failed", e);
            return "";
        }
    }

    /**
     * 片名是电影还是电视剧？交给大模型判断。
     *
     * 服务端自己只会按「分享里有几个带集号的文件」猜：碰到「沙丘1-2」这种两部曲
     * 合集，1 和 2 都被当成集号，电影就被当成剧集 —— 整套转存 + 改名成「沙丘 第2集」。
     * 用户 2026-12-03 指定用大模型判断，服务端拿这个结果决定整套转存还是只转一个文件。
     *
     * @return 1 剧集，0 电影，-1 没问出来（服务端退回自己的规则）
     */
    int llmIsSeries(final String title) {
        try {
            java.util.concurrent.FutureTask<Integer> task = new java.util.concurrent.FutureTask<Integer>(
                    new java.util.concurrent.Callable<Integer>() {
                        public Integer call() { return llmIsSeriesBlocking(title); }
                    });
            llmExec.execute(task);
            try {
                return task.get(6, TimeUnit.SECONDS);
            } catch (java.util.concurrent.TimeoutException te) {
                task.cancel(true);
                Log.w(TAG, "llm series timeout");
                return -1;
            }
        } catch (Exception e) {
            Log.w(TAG, "llm series failed", e);
            return -1;
        }
    }

    /** llmIsSeries 顺手问出来的别名（英文名 / 港台译名 / 简称），逗号分隔；给服务端对文件名用 */
    volatile String llmAliases = "";

    int llmIsSeriesBlocking(String title) {
        llmAliases = "";
        try {
            // 一次问两件事：「剧集/电影」+ 别名。网盘分享里文件名常是英文名或改过字
            // （Wolf Warrior / 我不是Y神），服务端拿别名去对文件名才对得上。
            String sys = "判断一个片名是电视剧/剧集（含动画番剧、系列纪录片）还是单部电影。"
                    + "回答一行，格式：剧集|别名1,别名2  或  电影|别名1,别名2。"
                    + "别名是这部片的其他常见叫法（英文名、港台译名、简称），最多 3 个，没有就留空。"
                    + "如果片名带续集编号（长津湖2、战狼二、流浪地球2），别名里必须写出这一部的"
                    + "正式片名（长津湖2 → 长津湖之水门桥，战狼2 → 战狼2 不用重复），"
                    + "因为网盘里的文件名常常用正式片名而不是编号。"
                    + "不要解释。";
            String r = askLLMOnce(sys, "《" + title + "》", 40);
            if (r == null) return -1;
            r = r.trim();
            int bar = r.indexOf('|');
            if (bar < 0) bar = r.indexOf('｜');
            String head = (bar >= 0 ? r.substring(0, bar) : r).trim();
            if (bar >= 0) {
                String a = r.substring(bar + 1).trim();
                // 只留像别名的片段：不含空格以外的标点、长度 1~40、不是片名本身
                StringBuilder sb = new StringBuilder();
                for (String p : a.split("[,，、;；]")) {
                    p = p.replace("《", "").replace("》", "").replace("\"", "").trim();
                    if (p.length() == 0 || p.length() > 40 || p.equals(title) || p.contains("无")
                            || p.contains("没有") || p.equalsIgnoreCase("null")) continue;
                    if (sb.length() > 0) sb.append(',');
                    sb.append(p);
                    if (sb.toString().split(",").length >= 3) break;
                }
                llmAliases = sb.toString();
            }
            if (head.contains("剧") || head.contains("剧集") || head.contains("电视")) return 1;
            if (head.contains("电影")) return 0;
            Log.i(TAG, "llm series unclear: " + r);
            return -1;
        } catch (Exception e) {
            Log.w(TAG, "llm series failed", e);
            return -1;
        }
    }

    /**
     * 让大模型从候选里挑出真正对得上的那一条。
     *
     * 搜索「战狼」会同时回来《战狼2》《战狼之父亲归来》《战狼犬》《战狼传说》，
     * 光按字面长度排容易排错，交给模型判断用户到底要哪部。
     *
     * @return 0 起的候选下标；-1 表示模型认为一条都不对；-2 表示调用失败
     */
    int llmPickItem(String title, List<MovieClient.Item> items) {
        if (items == null || items.isEmpty()) return -1;
        if (items.size() == 1) return 0;
        try {
            int n = Math.min(items.size(), 10);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < n; i++) {
                MovieClient.Item it = items.get(i);
                sb.append(i + 1).append(". ").append(it.label());
                if (it.epCount > 1) sb.append("（连续剧，").append(it.epCount).append("集）");
                sb.append("\n");
            }
            String sys = "你是影视点播的选片器。用户想看一部片子，下面是多个片源搜到的候选。"
                    + "选出与用户想看的那一部完全对应的一条：同名续集、番外、名字里只带片名的其它作品都不算。"
                    + "只输出候选前面的序号数字，不要输出任何其它字符。如果全都对不上，输出 0。";
            String u = "用户想看：" + title + "\n候选：\n" + sb;
            String r = askLLMOnce(sys, u, 8);
            int idx = -1;
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\d+")
                    .matcher(r == null ? "" : r);
            if (m.find()) idx = Integer.parseInt(m.group());
            Log.i(TAG, "llm pick: [" + r + "] -> " + idx);
            if (idx <= 0 || idx > n) return -1;
            return idx - 1;
        } catch (Exception e) {
            Log.w(TAG, "llm pick failed", e);
            return -2;
        }
    }

    void speak(String text) throws Exception {
        if (text == null || text.trim().length() == 0) return;
        // 本地要开口了：把小智云端正在进行的对话/播报掐掉，免得两边叠在一起
        if (xz != null) xz.interrupt("local-tts");
        String base = cfg("tts_url", "http://192.168.2.221:5050/tts");
        String voice = cfg("tts_voice", "zh-CN-XiaoxiaoNeural");
        // 固定话术缓存：同一句 + 同一音色只合成一次
        String hash = Integer.toHexString((voice + "|" + text).hashCode());
        File cacheDir = new File(getCacheDir(), "ttscache");
        if (!cacheDir.exists()) cacheDir.mkdirs();
        File f = new File(cacheDir, hash + ".mp3");
        if (f.exists() && f.length() > 1024) {
            Log.i(TAG, "tts cache hit");
            play(f);
            return;
        }
        String u = base + "?text=" + URLEncoder.encode(text, "UTF-8") + "&voice=" + URLEncoder.encode(voice, "UTF-8");
        HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
        c.setConnectTimeout(5000); c.setReadTimeout(15000);
        InputStream is = c.getInputStream();
        File tmp = new File(getCacheDir(), "tts_tmp.mp3");
        FileOutputStream fo = new FileOutputStream(tmp);
        byte[] buf = new byte[8192]; int n;
        while ((n = is.read(buf)) > 0) fo.write(buf, 0, n);
        fo.close(); is.close();
        if (tmp.length() > 1024) {
            if (f.exists()) f.delete();
            tmp.renameTo(f);
            play(f);
        } else {
            tmp.delete();
            throw new IOException("tts empty");
        }
    }

    synchronized void play(File f) throws Exception {
        final int myId = ++speakSeq;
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
        int dur = 0;
        try { dur = mp.getDuration(); } catch (Exception ignored) {}
        long waitSec = dur > 0 ? dur / 1000 + 15 : 60;
        mp.start();
        // 分段等待而不是一口气等到播完：中途来了「官方抢播」之类的指令要能立刻打断，
        // 否则这句闲聊会把点播流程堵在队列里十几秒。
        long end = System.currentTimeMillis() + waitSec * 1000L;
        while (System.currentTimeMillis() < end) {
            try {
                if (latch.await(100, TimeUnit.MILLISECONDS)) break;
            } catch (InterruptedException ignored) {}
            if (speakAbort >= myId) break;
        }
        try { mp.release(); } catch (Exception ignored) {}
        mp = null;
    }

    /** 正在播的 TTS 序号；stopSpeak() 用它把当前这句掐掉 */
    volatile int speakSeq = 0;
    volatile int speakAbort = 0;

    /** 立刻停止当前播报（点播接管 / 紧急打断时用） */
    void stopSpeak() {
        speakAbort = speakSeq;
        MediaPlayer m = mp;
        if (m != null) {
            try { m.release(); } catch (Exception ignored) {}
            mp = null;
        }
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
    public void onDestroy() {
        try { if (xz != null) { xz.shutdown(); xz = null; } } catch (Throwable ignored) {}
        if (mp != null) mp.release(); if (music != null) music.release(); exec.shutdown(); super.onDestroy(); }
}