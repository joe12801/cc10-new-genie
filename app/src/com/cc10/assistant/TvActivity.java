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
        // 音频继续走闹钟流：与助手播报一致，且不受精灵静音策略影响
        setVolumeControlStream(AudioManager.STREAM_ALARM);
        showOsd(channel.length() > 0 ? channel : "电视直播");

        // 打开界面即开始播放（可直接由语音触发）
        if (channel.length() > 0) {
            final String ch = channel;
            new Thread(new Runnable() { public void run() { startChannel(ch); } }).start();
        }
    }

    /** 供 AssistantService 调用的静态入口 */
    public static void open(Context c, String channel) {
        Intent i = new Intent(c, TvActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        i.putExtra(EXTRA_CHANNEL, channel);
        c.startActivity(i);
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
                    synchronized (lock) { ok[0] = false; lock.notifyAll(); }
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
            // 5 秒无声看门狗：源没缓存成功就弃用，换下一个地址
            if (!LiveTv.awaitSound(p, LiveTv.SOUND_TIMEOUT_MS)) {
                Log.e(TAG, "no sound in " + LiveTv.SOUND_TIMEOUT_MS + "ms, drop this url");
                releasePlayer();
                return false;
            }
            return true;
        } catch (Exception e) {
            Log.e(TAG, "playUrl", e);
            releasePlayer();
            return false;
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
        return super.onKeyDown(code, e);
    }

    @Override public void onNewIntent(Intent i) {
        super.onNewIntent(i);
        String ch = i.getStringExtra(EXTRA_CHANNEL);
        if (ch != null && ch.length() > 0) {
            channel = ch;
            new Thread(new Runnable() { public void run() { startChannel(ch); } }).start();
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