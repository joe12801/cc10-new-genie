package com.cc10.assistant;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.os.Handler;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 电视直播全屏播放界面。
 *
 * MediaPlayer 必须绑定 Surface 才会输出视频，否则只有声音 —— 这就是之前「只有声音没画面」的原因。
 * 本 Activity 提供 SurfaceView，并接管频道切换与退出。
 */
public class TvActivity extends Activity implements SurfaceHolder.Callback {
    static final String TAG = "CC10Tv";
    static final String EXTRA_CHANNEL = "channel";
    static final String EXTRA_URL = "url";
    static final String EXTRA_TITLE = "title";
    // 短剧：整季的分集一起传进来，播完一集自动接下一集
    static final String EXTRA_EP_URLS = "ep_urls";
    static final String EXTRA_EP_NAMES = "ep_names";
    static final String EXTRA_NEXT_SEASON = "next_season";
    static final String EXTRA_DRAMA_SOURCE = "drama_source";

    public static volatile TvActivity instance;

    SurfaceView surface;
    TextView tip;
    TextView osd;
    MediaPlayer mp;
    AudioManager am;
    Handler ui = new Handler();

    String channel = "";
    String pendingUrl = "";
    boolean prepared = false;
    /** 电影模式：不走频道表，直接用给定地址播放，且允许暂停/继续 */
    boolean movieMode = false;
    String movieTitle = "";

    /** 短剧模式：整季分集连播，一集放完自动下一集，本季完自动接下一季 */
    boolean dramaMode = false;
    String[] epUrls = new String[0];
    String[] epNames = new String[0];
    int epIndex = 0;
    String nextSeasonId = "";
    String dramaSource = "hongguo";
    String seriesTitle = "";
    /** 连续起播失败计数，避免所有分集都坏了还在死循环 */
    int epFailCount = 0;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        instance = this;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_FULLSCREEN
                | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        am = (AudioManager) getSystemService(AUDIO_SERVICE);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        surface = new SurfaceView(this);
        root.addView(surface, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        surface.getHolder().addCallback(this);

        tip = new TextView(this);
        tip.setTextColor(Color.WHITE);
        tip.setTextSize(18);
        tip.setGravity(Gravity.CENTER);
        tip.setText("正在连接…");
        root.addView(tip, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER));

        osd = new TextView(this);
        osd.setTextColor(Color.WHITE);
        osd.setTextSize(22);
        osd.setGravity(Gravity.CENTER);
        osd.setPadding(24, 14, 24, 14);
        osd.setBackgroundColor(0x99000000);
        osd.setVisibility(View.GONE);
        FrameLayout.LayoutParams olp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.LEFT);
        olp.setMargins(32, 32, 0, 0);
        root.addView(osd, olp);

        setContentView(root);

        channel = getIntent().getStringExtra(EXTRA_CHANNEL);
        if (channel == null) channel = "";
        String directUrl = getIntent().getStringExtra(EXTRA_URL);
        String title = getIntent().getStringExtra(EXTRA_TITLE);
        if (title == null) title = "";
        // 音频继续走闹钟流：与助手播报一致，且不受精灵静音策略影响
        setVolumeControlStream(AudioManager.STREAM_ALARM);

        String[] eus = getIntent().getStringArrayExtra(EXTRA_EP_URLS);
        if (eus != null && eus.length > 0) {
            // 短剧：整季一次传进来，播完自动接下一集
            beginDrama(eus,
                    getIntent().getStringArrayExtra(EXTRA_EP_NAMES),
                    getIntent().getStringExtra(EXTRA_NEXT_SEASON),
                    getIntent().getStringExtra(EXTRA_DRAMA_SOURCE),
                    title);
        } else if (directUrl != null && directUrl.length() > 0) {
            // 电影模式：地址已由服务端解析好，直接起播
            movieMode = true;
            movieTitle = title.length() > 0 ? title : "电影";
            showOsd(movieTitle);
            final String u = directUrl;
            new Thread(new Runnable() { public void run() {
                // 电影要缓冲，看门狗给足时间，否则刚起播就被判「没声音」
                if (playUrl(u, MOVIE_SOUND_TIMEOUT_MS)) {
                    postTip(null);
                    Log.i(TAG, "movie playing " + movieTitle);
                } else {
                    postTip("内置播放器解不了，交给 nPlayer");
                    fallbackToNPlayer(u);
                }
            }}).start();
        } else {
            if (title.length() > 0) {
                // 只有标题没有地址：搜索电影时的等待画面，先给个视觉反馈
                showOsd(title);
                tip.setText(title);
                tip.setVisibility(View.VISIBLE);
            } else {
                showOsd(channel.length() > 0 ? channel : "电视直播");
            }
            // 打开界面即开始播放（可直接由语音触发）
            if (channel.length() > 0) {
                final String ch = channel;
                new Thread(new Runnable() { public void run() { startChannel(ch); } }).start();
            }
        }
    }

    /** 电影起播比直播慢（要拉分片、缓冲），无声判定放宽到 12 秒 */
    static final long MOVIE_SOUND_TIMEOUT_MS = 12000L;

    /** 供 AssistantService 调用的静态入口 */
    public static void open(Context c, String channel) {
        Intent i = new Intent(c, TvActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        i.putExtra(EXTRA_CHANNEL, channel);
        c.startActivity(i);
    }

    /** 电影模式入口：直接播放给定地址 */
    public static void openUrl(Context c, String title, String url) {
        Intent i = new Intent(c, TvActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        i.putExtra(EXTRA_TITLE, title);
        i.putExtra(EXTRA_URL, url);
        c.startActivity(i);
    }

    /**
     * 短剧入口：把整季分集一起传进来。
     * 短剧一集才两分钟，靠「播完再回来问一次服务」会明显卡顿，所以一次给全季，
     * 播到第 N 集时已经在放第 N+1 集的地址了（切换只花一次 MediaPlayer 准备的时间）。
     */
    public static void openDrama(Context c, String title, String[] urls, String[] names,
                                 String nextSeason, String source) {
        Intent i = new Intent(c, TvActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        i.putExtra(EXTRA_TITLE, title);
        i.putExtra(EXTRA_URL, "");
        i.putExtra(EXTRA_EP_URLS, urls);
        i.putExtra(EXTRA_EP_NAMES, names);
        i.putExtra(EXTRA_NEXT_SEASON, nextSeason == null ? "" : nextSeason);
        i.putExtra(EXTRA_DRAMA_SOURCE, source == null ? "hongguo" : source);
        c.startActivity(i);
    }

    /** 搜索中的等待画面：只显示文字，不播放 */
    public static void openLoading(Context c, String text) {
        Intent i = new Intent(c, TvActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        i.putExtra(EXTRA_TITLE, text);
        i.putExtra(EXTRA_URL, "");
        c.startActivity(i);
    }

    /** 当前是否在放电影（用于语音暂停/继续走对分支） */
    public static boolean isMoviePlaying() {
        TvActivity a = instance;
        return a != null && a.movieMode;
    }

    /**
     * 暂停/继续电影。返回 null 表示没在处理（调用方走音乐的逻辑），
     * 否则返回提示语。
     */
    public static String togglePause() {
        final TvActivity a = instance;
        if (a == null || !a.movieMode || a.mp == null) return null;
        try {
            if (a.mp.isPlaying()) {
                a.mp.pause();
                a.postOsd("已暂停");
                return "已暂停。";
            } else {
                a.mp.start();
                a.postOsd(a.movieTitle);
                return "继续播放。";
            }
        } catch (Exception e) {
            Log.e(TAG, "togglePause", e);
            return null;
        }
    }

    // ---------------- 短剧连播 ----------------

    void beginDrama(String[] urls, String[] names, String next, String source, String title) {
        dramaMode = true;
        // 复用电影模式：唤醒/解锁音量/语音暂停都走同一条路，少一套分支
        movieMode = true;
        epUrls = urls == null ? new String[0] : urls;
        epNames = names == null ? new String[0] : names;
        nextSeasonId = next == null ? "" : next;
        dramaSource = (source == null || source.length() == 0) ? "hongguo" : source;
        seriesTitle = title == null ? "短剧" : title;
        epIndex = 0;
        epFailCount = 0;
        showOsd(seriesTitle + " · " + epLabel(0));
        new Thread(new Runnable() { public void run() { playCurrentEpisode(); } }).start();
    }

    String epLabel(int i) {
        if (i >= 0 && i < epNames.length && epNames[i] != null && epNames[i].length() > 0) {
            return epNames[i];
        }
        return "第 " + (i + 1) + " 集";
    }

    void playCurrentEpisode() {
        if (epIndex < 0 || epIndex >= epUrls.length) { finish(); return; }
        final String url = epUrls[epIndex];
        movieTitle = seriesTitle + " · " + epLabel(epIndex);
        postOsd(movieTitle);
        boolean ok = playUrl(url, MOVIE_SOUND_TIMEOUT_MS);
        if (ok) {
            epFailCount = 0;
            postTip(null);
            Log.i(TAG, "drama playing " + movieTitle);
            return;
        }
        // 这一集起不来就跳下一集（短剧分集多，个别坏链很常见）
        epFailCount++;
        Log.w(TAG, "drama ep failed " + movieTitle + " (" + epFailCount + ")");
        if (epFailCount >= 3) {
            postTip("这几集都播不了，先停一下");
            return;
        }
        advanceEpisode();
    }

    /** 播完一集：还有下一集就接着播，本季放完就拉下一季 */
    void onEpisodeDone() {
        if (!dramaMode) return;
        Log.i(TAG, "drama ep done " + epIndex + "/" + epUrls.length);
        advanceEpisode();
    }

    void advanceEpisode() {
        if (epIndex + 1 < epUrls.length) {
            epIndex++;
            new Thread(new Runnable() { public void run() { playCurrentEpisode(); } }).start();
            return;
        }
        // 本季到底了：有下一季就无缝接上
        if (nextSeasonId != null && nextSeasonId.length() > 0) {
            postTip("本季完，接着下一季…");
            new Thread(new Runnable() { public void run() { loadNextSeason(); } }).start();
            return;
        }
        Log.i(TAG, "drama finished: " + seriesTitle);
        postOsd("看完了");
        ui.postDelayed(new Runnable() { public void run() { finish(); } }, 1500);
    }

    void loadNextSeason() {
        String b = "";
        try { b = AssistantService.movieServiceStatic(); } catch (Exception ignored) {}
        if (b.length() == 0) b = "http://192.168.2.221:8897";
        DramaClient.Detail d = new DramaClient(b).detail(nextSeasonId, dramaSource);
        if (d.eps.isEmpty()) {
            Log.w(TAG, "next season empty: " + nextSeasonId);
            postOsd("看完了");
            ui.postDelayed(new Runnable() { public void run() { finish(); } }, 1500);
            return;
        }
        epUrls = new String[d.eps.size()];
        epNames = new String[d.eps.size()];
        for (int i = 0; i < d.eps.size(); i++) {
            epUrls[i] = d.eps.get(i).url;
            epNames[i] = d.eps.get(i).name;
        }
        nextSeasonId = d.nextId == null ? "" : d.nextId;
        epIndex = 0;
        epFailCount = 0;
        if (d.name != null && d.name.length() > 0) {
            seriesTitle = d.name;
            if (d.season > 0) seriesTitle = d.name + "（第" + d.season + "季）";
        }
        Log.i(TAG, "drama next season: " + seriesTitle + " eps=" + epUrls.length);
        playCurrentEpisode();
    }

    /** 语音「下一集 / 上一集」 */
    public static String skipEpisode(boolean forward) {
        final TvActivity a = instance;
        if (a == null || !a.dramaMode) return null;
        if (forward) {
            if (a.epIndex + 1 >= a.epUrls.length && (a.nextSeasonId == null || a.nextSeasonId.length() == 0)) {
                return "已经是最后一集了。";
            }
        } else {
            if (a.epIndex <= 0) return "已经是第一集了。";
            a.epIndex--;
        }
        final boolean fwd = forward;
        a.runOnUiThread(new Runnable() { public void run() {
            a.postOsd(fwd ? "下一集" : "上一集");
        }});
        new Thread(new Runnable() { public void run() {
            if (fwd) a.advanceEpisode();
            else a.playCurrentEpisode();
        }}).start();
        int n = forward ? a.epIndex + 1 : a.epIndex + 1;
        return "第 " + n + " 集。";
    }

    public static boolean isDramaPlaying() {
        TvActivity a = instance;
        return a != null && a.dramaMode;
    }

    /** 停止电影并关闭界面 */
    public static boolean closeMovie() {
        final TvActivity a = instance;
        if (a == null || !a.movieMode) return false;
        a.runOnUiThread(new Runnable() { public void run() {
            try { a.finish(); } catch (Exception ignored) {}
        }});
        return true;
    }

    /**
     * 关掉这个界面，不管它是在放片还是只挂着一张「正在找」的等待画面。
     *
     * 交给红果播之后必须收掉：那张等待画面被红果盖在后面，用户一旦退出红果
     * 就会看到一张定格的「正在找短剧：xxx」，像卡住了。
     */
    public static void closeUi() {
        final TvActivity a = instance;
        if (a == null) return;
        a.runOnUiThread(new Runnable() { public void run() {
            try { a.movieMode = false; a.finish(); } catch (Exception ignored) {}
        }});
    }

    /** 若界面已打开，直接切台；返回是否处理成功 */
    public static boolean switchTo(final String channel) {
        final TvActivity a = instance;
        if (a == null) return false;
        a.channel = channel;
        new Thread(new Runnable() { public void run() { a.startChannel(channel); } }).start();
        return true;
    }

    void startChannel(final String ch) {
        LiveTv live = AssistantService.liveRef;
        if (live == null) { postTip("直播服务未就绪"); return; }
        if (live.channels.isEmpty()) live.load();
        String name = live.matchChannel(ch);
        if (name == null) name = ch;
        java.util.List<String> urls = live.channels.get(name);
        if (urls == null || urls.isEmpty()) { postTip("找不到频道：" + ch); return; }
        channel = name;
        postOsd(name);
        for (int i = 0; i < urls.size(); i++) {
            if (playUrl(urls.get(i))) {
                postTip(null);
                Log.i(TAG, "tv playing " + name + " #" + i);
                return;
            }
        }
        postTip("这个台暂时播放不了");
    }

    synchronized boolean playUrl(String url) {
        return playUrl(url, LiveTv.SOUND_TIMEOUT_MS);
    }

    synchronized boolean playUrl(String url, long soundTimeout) {
        releasePlayer();
        try {
            // 跟随反盗链跳转，否则很多源会 302 失败
            if (AssistantService.liveRef != null) url = AssistantService.liveRef.resolveUrl(url);
            MediaPlayer p = new MediaPlayer();
            mp = p;
            p.setAudioStreamType(AudioManager.STREAM_ALARM);
            // 荔枝台等官方源必须带 Referer，否则 403
            if (LiveTv.needReferer(url)) {
                java.util.Map<String, String> hdr = new java.util.HashMap<String, String>();
                hdr.put("Referer", "https://www.gdtv.cn/");
                hdr.put("User-Agent", "Mozilla/5.0 (Linux; Android 8.1)");
                p.setDataSource(this, android.net.Uri.parse(url), hdr);
            } else {
                p.setDataSource(url);
            }
            prepared = false;
            final Object lock = new Object();
            final boolean[] ok = {false};
            p.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                public void onPrepared(MediaPlayer m) {
                    prepared = true;
                    synchronized (lock) { ok[0] = true; lock.notifyAll(); }
                    runOnUiThread(new Runnable() { public void run() { tip.setVisibility(View.GONE); }});
                    try { m.start(); } catch (Exception e) { Log.e(TAG, "start", e); }
                }
            });
            p.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                public boolean onError(MediaPlayer m, int w, int e) {
                    Log.e(TAG, "mp error " + w + "/" + e);
                    boolean wasPlaying = prepared;
                    synchronized (lock) { ok[0] = false; lock.notifyAll(); }
                    // 放到一半断流（短剧常见：中继超时/源端掐线）就跳下一集，
                    // 别停在黑屏上等用户自己发现
                    if (dramaMode && wasPlaying) onEpisodeDone();
                    return true;
                }
            });
            SurfaceHolder h = surface.getHolder();
            if (h.getSurface() != null && h.getSurface().isValid()) p.setDisplay(h);
            p.prepareAsync();
            synchronized (lock) {
                try { lock.wait(9000); } catch (InterruptedException ignored) {}
            }
            if (!ok[0]) { releasePlayer(); return false; }
            // 无声看门狗：源没缓存成功就弃用，换下一个地址
            if (!LiveTv.awaitSound(p, soundTimeout)) {
                Log.e(TAG, "no sound in " + soundTimeout + "ms, drop this url");
                releasePlayer();
                return false;
            }
            // 电影额外看画面：硬解能力不足时音频照常出声、视频轨静默失败，
            // 光看声音会误判成功，表现为「只有声音没有画面」。
            if (movieMode && !awaitVideo(p, 5000)) {
                Log.e(TAG, "no video track decoded, treat as failure");
                releasePlayer();
                return false;
            }
            // 短剧：播完自动接下一集
            if (dramaMode && mp == p) {
                p.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                    public void onCompletion(MediaPlayer m) { onEpisodeDone(); }
                });
            }
            return true;
        } catch (Exception e) {
            Log.e(TAG, "playUrl", e);
            releasePlayer();
            return false;
        }
    }

    /** 等视频轨解出画面（宽高非 0 才算真的出图） */
    boolean awaitVideo(MediaPlayer p, long ms) {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            try {
                if (p.getVideoWidth() > 0 && p.getVideoHeight() > 0) {
                    Log.i(TAG, "video ok " + p.getVideoWidth() + "x" + p.getVideoHeight());
                    return true;
                }
            } catch (Exception ignored) {}
            try { Thread.sleep(300); } catch (InterruptedException ignored) {}
        }
        return false;
    }

    /**
     * 电影播不了就交给 nPlayer。
     *
     * MT8167 的硬件解码器只认到较低 profile/level，而网络片源普遍是
     * H.264 High Profile / Level 5.1（1280x504 就会报 mp error 1/-1），
     * 系统 MediaPlayer 硬解必然失败；nPlayer 走软解能播。
     * 内置播放器能语音暂停，所以先试它，失败再兜底。
     */
    void fallbackToNPlayer(final String url) {
        Log.i(TAG, "fallback to nplayer: " + url);
        // 交棒给 nPlayer 后我们的界面就关了，静音逻辑会立刻把 MUSIC 压回 0，
        // 表现为「nPlayer 里没声音」。续一个窗口给它。
        AssistantService.musicUnlockUntil = System.currentTimeMillis() + 3 * 60 * 60 * 1000L;
        runOnUiThread(new Runnable() { public void run() {
            try {
                Intent i = new Intent(Intent.ACTION_VIEW);
                i.setDataAndType(android.net.Uri.parse(url), "application/x-mpegURL");
                i.setClassName("com.newin.nplayer.pro", "com.newin.nplayer.activities.BridgeActivity");
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
                finish();
            } catch (Exception e) {
                Log.e(TAG, "nplayer", e);
                postTip("这部电影暂时播放不了");
            }
        }});
    }

    /**
     * 直接交给 nPlayer 播，不经过我们的界面。
     *
     * 有些采集站的分片地址不规范（省略域名的绝对路径），内置 MediaPlayer 打开后
     * 会一直卡着不给结果，实测要等 110 秒才报错，用户体验就是「点了没反应」。
     * 这类地址我们已经在服务端改写过，直接给 nPlayer 反而是秒开。
     */
    public static void openExternal(Context c, final String url) {
        Log.i(TAG, "open external player: " + url);
        // nPlayer 只认 STREAM_MUSIC，这条流平时被压 0 封精灵，得续个窗口给它
        AssistantService.musicUnlockUntil = System.currentTimeMillis() + 3 * 60 * 60 * 1000L;
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(android.net.Uri.parse(url), "application/x-mpegURL");
            i.setClassName("com.newin.nplayer.pro", "com.newin.nplayer.activities.BridgeActivity");
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
        } catch (Exception e) {
            Log.e(TAG, "openExternal", e);
        }
    }

    void releasePlayer() {
        prepared = false;
        if (mp != null) {
            try { mp.reset(); } catch (Exception ignored) {}
            try { mp.release(); } catch (Exception ignored) {}
            mp = null;
        }
    }

    void postTip(final String s) {
        runOnUiThread(new Runnable() { public void run() {
            if (s == null) { tip.setVisibility(View.GONE); return; }
            tip.setText(s); tip.setVisibility(View.VISIBLE);
        }});
    }

    void postOsd(final String s) {
        runOnUiThread(new Runnable() { public void run() { showOsd(s); }});
    }

    void showOsd(String s) {
        osd.setText(s);
        osd.setVisibility(View.VISIBLE);
        ui.removeCallbacks(hideOsd);
        ui.postDelayed(hideOsd, 3000);
    }

    final Runnable hideOsd = new Runnable() { public void run() {
        try { osd.setVisibility(View.GONE); } catch (Exception ignored) {}
    }};

    @Override public void surfaceCreated(SurfaceHolder h) {
        if (mp != null && prepared) { try { mp.setDisplay(h); } catch (Exception ignored) {} }
    }
    @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int ht) {
        if (mp != null && prepared) { try { mp.setDisplay(h); } catch (Exception ignored) {} }
    }
    @Override public void surfaceDestroyed(SurfaceHolder h) {}

    @Override public boolean onKeyDown(int code, KeyEvent e) {
        if (code == KeyEvent.KEYCODE_BACK) { finish(); return true; }
        // 遥控器/键盘：左右键切集（短剧一集两分钟，实体操作比语音更快）
        if (dramaMode) {
            if (code == KeyEvent.KEYCODE_DPAD_RIGHT || code == KeyEvent.KEYCODE_MEDIA_NEXT) {
                advanceEpisode();
                return true;
            }
            if (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_MEDIA_PREVIOUS) {
                if (epIndex > 0) {
                    epIndex--;
                    new Thread(new Runnable() { public void run() { playCurrentEpisode(); } }).start();
                }
                return true;
            }
        }
        if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
            String r = togglePause();
            if (r != null) return true;
        }
        return super.onKeyDown(code, e);
    }

    @Override public void onNewIntent(Intent i) {
        super.onNewIntent(i);
        String[] eus = i.getStringArrayExtra(EXTRA_EP_URLS);
        if (eus != null && eus.length > 0) {
            String t = i.getStringExtra(EXTRA_TITLE);
            beginDrama(eus, i.getStringArrayExtra(EXTRA_EP_NAMES),
                    i.getStringExtra(EXTRA_NEXT_SEASON),
                    i.getStringExtra(EXTRA_DRAMA_SOURCE),
                    t == null ? "短剧" : t);
            return;
        }
        String url = i.getStringExtra(EXTRA_URL);
        if (url != null && url.length() > 0) {
            String t = i.getStringExtra(EXTRA_TITLE);
            movieMode = true;
            // 从短剧切到电影：必须清掉连播状态，否则这部片放完会接着播上一部短剧
            dramaMode = false;
            epUrls = new String[0];
            epNames = new String[0];
            nextSeasonId = "";
            movieTitle = (t != null && t.length() > 0) ? t : "电影";
            channel = "";
            showOsd(movieTitle);
            final String u = url;
            new Thread(new Runnable() { public void run() {
                if (playUrl(u, MOVIE_SOUND_TIMEOUT_MS)) postTip(null);
                else fallbackToNPlayer(u);
            }}).start();
            return;
        }
        String ch = i.getStringExtra(EXTRA_CHANNEL);
        if (ch != null && ch.length() > 0) {
            movieMode = false;
            channel = ch;
            new Thread(new Runnable() { public void run() { startChannel(ch); } }).start();
            return;
        }
        // 只有标题没有地址：搜索中的等待画面
        String lt = i.getStringExtra(EXTRA_TITLE);
        if (lt != null && lt.length() > 0) {
            showOsd(lt);
            postTip(lt);
        }
    }

    @Override protected void onPause() {
        super.onPause();
        // 退到后台不停止播放（语音场景下需要继续出声）
    }

    @Override protected void onDestroy() {
        instance = null;
        ui.removeCallbacksAndMessages(null);
        releasePlayer();
        super.onDestroy();
    }
}