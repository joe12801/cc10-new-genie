package com.cc10.xiaozhi;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.text.InputType;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 小智 App 界面（手机 App 风格）：
 *  - 中央呼吸球随状态变色（待命蓝 / 唤醒青 / 听话绿 / 思考黄 / 说话紫）；
 *  - 对话气泡显示「你说了什么」和「小智回复」；
 *  - 底部输入框支持打字发送；右上角小按钮：模拟唤醒 / 重启服务。
 * 正常使用不用打开它：后台常驻，喊「小智小智」就行。
 */
public class MainActivity extends Activity {

    static final int COLOR_BG_TOP = 0xFF0B1020;
    static final int COLOR_BG_BOTTOM = 0xFF151D33;
    static final int COLOR_TEXT = 0xFFE6EDF7;
    static final int COLOR_SUB = 0xFF8A9BB8;
    static final int COLOR_BUBBLE_ME = 0xFF2B6DFF;
    static final int COLOR_BUBBLE_AI = 0xFF1E2740;

    OrbView orb;
    TextView stateText, hintText, userText, aiText, pillText, logText, contBtn, floatBtn;
    EditText input;
    Handler handler = new Handler();
    float phase;
    String typedPending;
    String lastSeenStt = "";
    boolean meHas, aiHas;
    final StringBuilder buf = new StringBuilder();

    final Runnable refresh = new Runnable() {
        @Override public void run() {
            LiteService svc = LiteService.get();
            XiaozhiBridge xz = svc == null ? null : svc.xz;
            int st = xz == null ? -1 : xz.state;
            orb.setState(st == -1 ? XiaozhiBridge.S_OFF : st);
            orb.setPhase(phase);
            phase += 0.16f;
            if (phase > 1000f) phase = 0f;

            String name = st < 0 ? "off" : XiaozhiBridge.stateName(st);
            int color = orb.colorFor(st < 0 ? XiaozhiBridge.S_OFF : st);
            pillText.setText("● " + stateLabel(st));
            pillText.setTextColor(color);
            stateText.setText(stateLabel(st));
            stateText.setTextColor(color);
            hintText.setText(hintFor(MainActivity.this, st));

            if (contBtn != null) {
                boolean on = svc != null && "1".equals(svc.cfg("xz_continue", "1"));
                contBtn.setText("连续对话 " + (svc == null ? "-" : (on ? "开" : "关")));
            }
            if (floatBtn != null) {
                boolean on = svc != null && svc.overlay != null && svc.overlay.isAttached();
                floatBtn.setText("悬浮球 " + (on ? "开" : "关"));
            }
            if (xz != null) {
                String stt = xz.lastStt == null ? "" : xz.lastStt;
                if (!stt.equals(lastSeenStt)) {
                    lastSeenStt = stt;
                    if (stt.length() > 0) typedPending = null;
                }
                String me = typedPending != null ? typedPending : stt;
                String reply = xz.lastReply == null ? "" : xz.lastReply;
                boolean hasMe = me.length() > 0;
                if (hasMe != meHas) {
                    meHas = hasMe;
                    userText.setBackground(roundBg(hasMe ? COLOR_BUBBLE_ME : COLOR_BUBBLE_AI, dp(18)));
                    userText.setTextColor(hasMe ? Color.WHITE : 0xFF8A9BB8);
                }
                userText.setText(hasMe ? "你：" + me : "你：（还没说话）");
                boolean hasAi = reply.length() > 0;
                if (hasAi != aiHas) {
                    aiHas = hasAi;
                    aiText.setTextColor(hasAi ? COLOR_TEXT : 0xFF8A9BB8);
                }
                aiText.setText(hasAi ? reply : "小智：（等你的命令）");
                String ms = svc.music == null ? "" : svc.music.stateText();
                if (ms.length() > 0 && !"idle".equals(ms)) {
                    logText.setVisibility(View.VISIBLE);
                    logText.setText("♪ " + ms);
                } else {
                    logText.setVisibility(View.GONE);
                }
            } else {
                pillText.setText("● 服务未启动");
                pillText.setTextColor(COLOR_SUB);
                stateText.setText("服务未启动");
                userText.setText("你：（还没说话）");
                aiText.setText("小智：（等你的命令）");
                logText.setVisibility(View.GONE);
            }
            handler.postDelayed(this, 50);
        }
    };

    static String stateLabel(int st) {
        switch (st) {
            case XiaozhiBridge.S_OFF: return "未启动";
            case XiaozhiBridge.S_CONNECTING: return "连接中";
            case XiaozhiBridge.S_READY: return "待命";
            case XiaozhiBridge.S_WAKING: return "唤醒中";
            case XiaozhiBridge.S_LISTENING: return "在听你说";
            case XiaozhiBridge.S_THINKING: return "思考中";
            case XiaozhiBridge.S_SPEAKING: return "小智在说话";
            default: return "未知";
        }
    }

    static String hintFor(Context ctx, int st) {
        String wake = WakeWords.display(ctx, ctx.getSharedPreferences(LiteService.PREFS, Context.MODE_PRIVATE)
                .getString("xz_wake", WakeWords.DEFAULT));
        switch (st) {
            case XiaozhiBridge.S_OFF: return "正在启动后台服务…";
            case XiaozhiBridge.S_CONNECTING: return "正在连接小智云端…";
            case XiaozhiBridge.S_READY: return "喊「" + wake + "」唤醒";
            case XiaozhiBridge.S_WAKING: return "我在～ 请说";
            case XiaozhiBridge.S_LISTENING: return "请说，我在听…（答完可直接接着说）";
            case XiaozhiBridge.S_THINKING: return "让我想想…（再喊一声可打断）";
            case XiaozhiBridge.S_SPEAKING: return "小智正在回答（喊「" + wake + "」可打断）";
            default: return "";
        }
    }

    @Override
    public void onCreate(Bundle b) {
        super.onCreate(b);
        requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        getWindow().setFlags(android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN,
                android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);

        FrameLayout root = new FrameLayout(this);
        GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{COLOR_BG_TOP, COLOR_BG_BOTTOM});
        root.setBackground(bg);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        col.setPadding(dp(36), dp(22), dp(36), dp(18));
        int maxW = dp(720);
        FrameLayout.LayoutParams colLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        root.addView(col, colLp);

        // ---- 顶部栏 ----
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout titleBox = new LinearLayout(this);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        titleBox.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView title = new TextView(this);
        title.setText("小智");
        title.setTextSize(30);
        title.setTextColor(Color.WHITE);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        titleBox.addView(title);
        TextView sub = new TextView(this);
        sub.setText("天猫精灵 CC10 · 语音助手");
        sub.setTextSize(13);
        sub.setTextColor(COLOR_SUB);
        titleBox.addView(sub);
        top.addView(titleBox);

        LinearLayout tools = new LinearLayout(this);
        tools.setOrientation(LinearLayout.HORIZONTAL);
        tools.setGravity(Gravity.CENTER_VERTICAL);
        contBtn = smallBtn("连续对话 开", new View.OnClickListener() {
            @Override public void onClick(View v) {
                LiteService svc = LiteService.get();
                if (svc == null) { toast("服务还没起来，稍等一下"); return; }
                boolean on = "1".equals(svc.cfg("xz_continue", "1"));
                svc.setCfg("xz_continue", on ? "0" : "1");
                toast(on ? "已关闭连续对话（每句都要喊唤醒词）" : "已开启连续对话（答完直接接着说即可）");
            }
        });
        tools.addView(contBtn);
        floatBtn = smallBtn("悬浮球 开", new View.OnClickListener() {
            @Override public void onClick(View v) {
                LiteService svc = LiteService.get();
                if (svc == null) { toast("服务还没起来，稍等一下"); return; }
                boolean on = svc.overlay != null && svc.overlay.isAttached();
                if (on) {
                    svc.setCfg("xz_float", "0");
                    svc.detachOverlay();
                    toast("已关闭悬浮球");
                } else {
                    svc.setCfg("xz_float", "1");
                    boolean ok = svc.ensureOverlay();
                    toast(ok ? "已开启悬浮球" : "悬浮球没挂上：请给「显示在其他应用上层」权限");
                }
            }
        });
        tools.addView(floatBtn);
        tools.addView(smallBtn("模拟唤醒", new View.OnClickListener() {
            @Override public void onClick(View v) {
                LiteService svc = LiteService.get();
                if (svc != null && svc.xz != null) svc.xz.debugWake();
                toast("已模拟唤醒（等同喊了一次唤醒词）");
            }
        }));
        tools.addView(smallBtn("重启服务", new View.OnClickListener() {
            @Override public void onClick(View v) {
                stopService(new Intent(MainActivity.this, LiteService.class));
                startSvc();
                toast("已重启服务");
            }
        }));
        top.addView(tools);
        col.addView(top);

        // 状态胶囊
        pillText = new TextView(this);
        pillText.setTextSize(14);
        pillText.setTextColor(COLOR_SUB);
        pillText.setGravity(Gravity.CENTER);
        pillText.setPadding(dp(14), dp(4), dp(14), dp(4));
        pillText.setBackground(roundBg(0xFF18223A, 999));
        LinearLayout.LayoutParams pillLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pillLp.gravity = Gravity.CENTER_HORIZONTAL;
        pillLp.topMargin = dp(8);
        col.addView(pillText, pillLp);

        // ---- 呼吸球 ----
        orb = new OrbView(this);
        LinearLayout.LayoutParams orbLp = new LinearLayout.LayoutParams(dp(190), dp(190));
        orbLp.gravity = Gravity.CENTER_HORIZONTAL;
        orbLp.topMargin = dp(8);
        orb.setLayoutParams(orbLp);
        orb.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                LiteService svc = LiteService.get();
                if (svc != null && svc.xz != null) svc.xz.debugWake();
            }
        });
        col.addView(orb);

        stateText = new TextView(this);
        stateText.setTextSize(24);
        stateText.setTypeface(Typeface.DEFAULT_BOLD);
        stateText.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stLp.topMargin = dp(6);
        col.addView(stateText, stLp);

        hintText = new TextView(this);
        hintText.setTextSize(15);
        hintText.setTextColor(COLOR_SUB);
        hintText.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hintLp.topMargin = dp(2);
        col.addView(hintText, hintLp);

        logText = new TextView(this);
        logText.setTextSize(14);
        logText.setTextColor(0xFF7EE0A3);
        logText.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams logLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        logLp.topMargin = dp(2);
        col.addView(logText, logLp);

        // ---- 对话气泡 ----
        LinearLayout bubbles = new LinearLayout(this);
        bubbles.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bLp.topMargin = dp(10);
        bubbles.setLayoutParams(bLp);

        userText = new TextView(this);
        userText.setTextSize(16);
        userText.setPadding(dp(16), dp(10), dp(16), dp(10));
        userText.setTextColor(0xFF8A9BB8);
        userText.setBackground(roundBg(COLOR_BUBBLE_AI, dp(18)));
        userText.setMaxLines(2);
        LinearLayout.LayoutParams uLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        uLp.gravity = Gravity.END;
        uLp.bottomMargin = dp(8);
        bubbles.addView(userText, uLp);

        aiText = new TextView(this);
        aiText.setTextSize(16);
        aiText.setPadding(dp(16), dp(10), dp(16), dp(10));
        aiText.setBackground(roundBg(COLOR_BUBBLE_AI, dp(18)));
        aiText.setMaxLines(3);
        LinearLayout.LayoutParams aLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        aLp.gravity = Gravity.START;
        bubbles.addView(aiText, aLp);
        col.addView(bubbles);

        // ---- 能力提示 ----
        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cLp.topMargin = dp(10);
        String[] caps = {"点歌", "暂停/继续", "打开应用", "调音量", "问时间", "回桌面"};
        for (int i = 0; i < caps.length; i++) {
            TextView chip = new TextView(this);
            chip.setText(caps[i]);
            chip.setTextSize(13);
            chip.setTextColor(0xFFA9BCE0);
            chip.setPadding(dp(12), dp(5), dp(12), dp(5));
            chip.setBackground(roundBg(0xFF1A2440, dp(14)));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = dp(6);
            chips.addView(chip, lp);
        }
        col.addView(chips, cLp);

        // 弹性占位，把输入条推到底部
        View spacer = new View(this);
        col.addView(spacer, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // ---- 底部输入条 ----
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        input = new EditText(this);
        input.setHint("打字跟小智说…");
        input.setHintTextColor(0xFF60708C);
        input.setTextColor(Color.WHITE);
        input.setTextSize(16);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        input.setImeOptions(EditorInfo.IME_ACTION_SEND);
        input.setPadding(dp(18), dp(11), dp(18), dp(11));
        input.setBackground(roundBg(0xFF161F36, dp(24)));
        input.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override public boolean onEditorAction(TextView v, int actionId, KeyEvent e) {
                send(input.getText().toString());
                input.setText("");
                return true;
            }
        });
        LinearLayout.LayoutParams inLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        bar.addView(input, inLp);

        Button sendBtn = new Button(this);
        sendBtn.setText("发送");
        sendBtn.setAllCaps(false);
        sendBtn.setTextSize(16);
        sendBtn.setTextColor(Color.WHITE);
        sendBtn.setTypeface(Typeface.DEFAULT_BOLD);
        sendBtn.setPadding(dp(22), dp(10), dp(22), dp(10));
        sendBtn.setBackground(roundBg(0xFF2B6DFF, dp(24)));
        sendBtn.setStateListAnimator(null);
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sLp.leftMargin = dp(10);
        sendBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                send(input.getText().toString());
                input.setText("");
            }
        });
        bar.addView(sendBtn, sLp);
        col.addView(bar);

        setContentView(root);
        startSvc();
    }

    TextView smallBtn(String text, View.OnClickListener l) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextSize(13);
        b.setTextColor(0xFFA9BCE0);
        b.setPadding(dp(12), dp(6), dp(12), dp(6));
        b.setBackground(roundBg(0xFF18223A, dp(16)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(8);
        b.setLayoutParams(lp);
        b.setOnClickListener(l);
        return b;
    }

    GradientDrawable roundBg(int color, int radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radius);
        return g;
    }

    int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    void send(String t) {
        if (t == null) return;
        t = t.trim();
        if (t.length() == 0) return;
        LiteService svc = LiteService.get();
        if (svc == null || svc.xz == null) {
            toast("服务还没起来，稍等一下");
            return;
        }
        boolean ok = svc.xz.sendText(t);
        if (!ok) {
            toast("小智正忙（在说话或断线重连），等一秒再发");
            return;
        }
        typedPending = t;
        lastSeenStt = svc.xz.lastStt == null ? "" : svc.xz.lastStt;
    }

    void toast(String s) {
        android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show();
    }

    void startSvc() {
        Intent s = new Intent(this, LiteService.class);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(s); else startService(s);
    }

    @Override
    protected void onResume() {
        super.onResume();
        startSvc();
        handler.post(refresh);
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(refresh);
    }

    /** 呼吸球：外圈光晕 + 两层脉动环 + 中心亮核，颜色随状态变化。 */
    static class OrbView extends View {
        final Paint core = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint halo = new Paint(Paint.ANTI_ALIAS_FLAG);
        int state = XiaozhiBridge.S_OFF;
        float phase;

        OrbView(Context c) {
            super(c);
            ring.setStyle(Paint.Style.STROKE);
            core.setStyle(Paint.Style.FILL);
        }

        void setState(int s) { state = s; }

        void setPhase(float p) { phase = p; invalidate(); }

        int colorFor(int s) {
            switch (s) {
                case XiaozhiBridge.S_CONNECTING: return 0xFF6B7C99;
                case XiaozhiBridge.S_READY: return 0xFF3F7DFF;
                case XiaozhiBridge.S_WAKING: return 0xFF22D3EE;
                case XiaozhiBridge.S_LISTENING: return 0xFF34D399;
                case XiaozhiBridge.S_THINKING: return 0xFFFBBF24;
                case XiaozhiBridge.S_SPEAKING: return 0xFFC084FC;
                default: return 0xFF5A6B8C;
            }
        }

        @Override protected void onDraw(Canvas cv) {
            float w = getWidth(), h = getHeight();
            float cx = w / 2f, cy = h / 2f;
            float r = Math.min(w, h) * 0.30f;
            int col = colorFor(state);
            boolean active = state == XiaozhiBridge.S_WAKING || state == XiaozhiBridge.S_LISTENING
                    || state == XiaozhiBridge.S_THINKING || state == XiaozhiBridge.S_SPEAKING;

            // 光晕
            int c1 = (col & 0x00FFFFFF) | 0x55000000;
            halo.setShader(new RadialGradient(cx, cy, r * 1.55f, c1, (col & 0x00FFFFFF), Shader.TileMode.CLAMP));
            cv.drawCircle(cx, cy, r * 1.55f, halo);

            // 脉动环
            for (int i = 0; i < 2; i++) {
                float t = ((phase * 0.5f + i * 0.5f) % 1f);
                float rr = r * (1.0f + 0.55f * t);
                int a = (int) ((1f - t) * (active ? 140 : 70));
                ring.setColor((col & 0x00FFFFFF) | (a << 24));
                ring.setStrokeWidth(Math.max(2f, r * 0.045f));
                cv.drawCircle(cx, cy, rr, ring);
            }

            // 中心球体
            int c2 = (col & 0x00FFFFFF) | 0xFF000000;
            int c3 = darken(col, 0.55f);
            core.setShader(new RadialGradient(cx - r * 0.25f, cy - r * 0.28f, r * 1.9f, c2, c3, Shader.TileMode.CLAMP));
            cv.drawCircle(cx, cy, r, core);

            // 内核高光
            Paint hi = new Paint(Paint.ANTI_ALIAS_FLAG);
            hi.setColor(0x55FFFFFF);
            cv.drawCircle(cx - r * 0.25f, cy - r * 0.28f, r * 0.28f, hi);
        }

        static int darken(int color, float f) {
            int r = (int) (Color.red(color) * f);
            int g = (int) (Color.green(color) * f);
            int b = (int) (Color.blue(color) * f);
            return Color.rgb(r, g, b);
        }
    }
}
