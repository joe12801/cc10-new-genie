package com.cc10.xiaozhi;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * 悬浮球 + 对话面板（照 phone-assistant 的 AssistantOverlay 移植到 CC10 精简版）。
 *
 * 球常驻在屏幕上（盖在别的应用/桌面之上），颜色和表情跟着服务状态走；
 * 点一下从底部升起一块面板并直接开麦听，回答一边播一边把文字落进面板；
 * 点麦克风/再点球收起面板，球还在。说「小智小智」唤醒时面板也会自动升起。
 *
 * 状态不用桥接层回调：每 100ms 轮询 LiteService.xz 的 state/lastStt/lastReply，
 * 看到「待命 → 非待命」的跳变就当一轮开始，把该轮的 stt / 回复画成气泡。
 */
public class LiteOverlay {

    static final String TAG = "CC10Assistant";

    final LiteService svc;
    final Context ctx;
    final WindowManager wm;
    final float density;
    final SharedPreferences store;      // 与 LiteService 共用 "xz"：float_x / float_y / xz_float
    final Handler ui = new Handler(Looper.getMainLooper());

    OrbView orb;
    WindowManager.LayoutParams orbLp;

    LinearLayout panel;
    WindowManager.LayoutParams panelLp;
    ScrollView scroller;
    LinearLayout messages;              // 面板收起后也留着，聊天记录不丢
    TextView hint, contBtn, turnReplyTv;
    LinearLayout inputRow;
    EditText inputBox;
    MicView mic;
    int panelH;

    boolean attached;
    int prevState = -1;
    long readySince;
    long lastCollapseAt;
    String baseStt = "", baseReply = "";
    String shownStt = "", shownReply = "";
    boolean typedMine;                  // 面板打字发出的这一轮：stt 不重复画

    public LiteOverlay(LiteService svc) {
        this.svc = svc;
        this.ctx = svc;
        this.wm = (WindowManager) svc.getSystemService(Context.WINDOW_SERVICE);
        this.density = svc.getResources().getDisplayMetrics().density;
        this.store = svc.getSharedPreferences(LiteService.PREFS, Context.MODE_PRIVATE);
    }

    boolean isAttached() { return attached; }

    int dp(float v) { return (int) (v * density + 0.5f); }

    private int overlayType() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
        }
        return WindowManager.LayoutParams.TYPE_PHONE;
    }

    // ------------------------------------------------------------------ 轮询

    final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!attached) return;
            try { tickOnce(); } catch (Throwable e) { Log.w(TAG, "lite overlay tick err", e); }
            ui.postDelayed(this, 100);
        }
    };

    private void tickOnce() {
        LiteService s = svc;
        XiaozhiBridge xz = s == null ? null : s.xz;
        int st = xz == null ? XiaozhiBridge.S_OFF : xz.state;
        long now = SystemClock.elapsedRealtime();

        if (orb != null) orb.setMood(moodFor(st));

        if (st == XiaozhiBridge.S_READY) {
            if (prevState != XiaozhiBridge.S_READY) readySince = now;
        } else {
            readySince = 0;
        }

        boolean started = prevState == XiaozhiBridge.S_READY && xz != null
                && (st == XiaozhiBridge.S_WAKING || st == XiaozhiBridge.S_LISTENING
                || st == XiaozhiBridge.S_THINKING || st == XiaozhiBridge.S_SPEAKING);
        if (started) {
            baseStt = xz.lastStt == null ? "" : xz.lastStt;
            baseReply = xz.lastReply == null ? "" : xz.lastReply;
            shownStt = baseStt;
            shownReply = baseReply;
            turnReplyTv = null;
            if (panel == null) expand();
        }
        prevState = st;

        if (panel != null && xz != null) {
            renderState(st);

            String stt = xz.lastStt == null ? "" : xz.lastStt;
            if (stt.length() > 0 && !stt.equals(shownStt) && !stt.equals(baseStt)) {
                shownStt = stt;
                if (!typedMine) addBubble(stt, true);
                typedMine = false;
                turnReplyTv = null;
                scrollToEnd();
            }
            String reply = xz.lastReply == null ? "" : xz.lastReply;
            if (reply.length() > 0 && !reply.equals(shownReply) && !reply.equals(baseReply)) {
                shownReply = reply;
                if (turnReplyTv == null) turnReplyTv = addBubble(reply, false);
                else turnReplyTv.setText(reply);
                scrollToEnd();
            }

            // 待命 6 秒没动静就自己收起来（正在打字除外），回到悬浮球
            if (st == XiaozhiBridge.S_READY && readySince > 0
                    && now - readySince > 6000
                    && (inputRow == null || inputRow.getVisibility() != View.VISIBLE)
                    && now - lastCollapseAt > 1500) {
                collapse();
            }
        }
    }

    // ------------------------------------------------------------------ 悬浮球

    boolean attach() {
        if (attached) return true;
        if (orb != null) return true;
        final int size = dp(84);
        final int screenW = ctx.getResources().getDisplayMetrics().widthPixels;
        final int screenH = ctx.getResources().getDisplayMetrics().heightPixels;

        final OrbView v = new OrbView(ctx);
        final WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                size, size, overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.x = clamp(store.getInt("float_x", screenW - size - dp(6)), 0, screenW - size);
        lp.y = clamp(store.getInt("float_y", (int) (screenH * 0.55f)), 0, screenH - size);

        v.setOnTouchListener(new View.OnTouchListener() {
            long downAt;
            float downX, downY;
            int fromX, fromY;
            boolean dragging;

            @Override public boolean onTouch(View view, MotionEvent e) {
                if (!view.isEnabled()) return true;
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downAt = System.currentTimeMillis();
                        downX = e.getRawX();
                        downY = e.getRawY();
                        fromX = lp.x;
                        fromY = lp.y;
                        dragging = false;
                        view.animate().scaleX(0.92f).scaleY(0.92f).setDuration(90).start();
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        float dx = e.getRawX() - downX;
                        float dy = e.getRawY() - downY;
                        if (!dragging && (Math.abs(dx) > dp(6) || Math.abs(dy) > dp(6))) dragging = true;
                        if (dragging) {
                            lp.x = clamp((int) (fromX + dx), 0, screenW - size);
                            lp.y = clamp((int) (fromY + dy), 0, screenH - size);
                            safeUpdate(view, lp);
                            if (panel != null) collapse();
                        }
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        view.animate().scaleX(1f).scaleY(1f).setDuration(110).start();
                        if (dragging) {
                            snapToEdge(v, lp, size, screenW);
                        } else if (System.currentTimeMillis() - downAt < 600) {
                            onOrbTap();
                        }
                        return true;
                    default:
                        return false;
                }
            }
        });

        try {
            wm.addView(v, lp);
        } catch (Throwable e) {
            Log.w(TAG, "lite overlay add orb failed: " + e);
            return false;
        }
        orb = v;
        orbLp = lp;
        attached = true;
        ui.removeCallbacks(tick);
        ui.post(tick);
        return true;
    }

    void detach() {
        attached = false;
        ui.removeCallbacks(tick);
        removePanelNow();
        if (orb != null) {
            try { wm.removeView(orb); } catch (Throwable ignored) {}
            orb = null;
            orbLp = null;
        }
        prevState = -1;
    }

    private static int clamp(int v, int lo, int hi) {
        if (hi < lo) return lo;
        return v < lo ? lo : (v > hi ? hi : v);
    }

    /** 拖动松手后吸到最近的一侧，位置记下来下次开机还在原地。 */
    private void snapToEdge(final View view, final WindowManager.LayoutParams lp, final int size, int screenW) {
        final int left = dp(6);
        final int right = screenW - size - dp(6);
        final int target = (lp.x + size / 2 < screenW / 2) ? left : right;
        ValueAnimator anim = ValueAnimator.ofInt(lp.x, target).setDuration(180);
        anim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override public void onAnimationUpdate(ValueAnimator a) {
                lp.x = (Integer) a.getAnimatedValue();
                safeUpdate(view, lp);
            }
        });
        anim.start();
        store.edit().putInt("float_x", target).putInt("float_y", lp.y).apply();
    }

    private void safeUpdate(View v, WindowManager.LayoutParams lp) {
        try { wm.updateViewLayout(v, lp); } catch (Throwable ignored) {}
    }

    private void setOrbTouchable(boolean on) {
        OrbView v = orb;
        WindowManager.LayoutParams p = orbLp;
        if (v == null || p == null) return;
        int flag = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        int now = on ? (p.flags & ~flag) : (p.flags | flag);
        if (now == p.flags) return;
        p.flags = now;
        safeUpdate(v, p);
    }

    private void onOrbTap() {
        if (panel != null) { collapse(); return; }
        expand();
        LiteService s = svc;
        XiaozhiBridge xz = s == null ? null : s.xz;
        if (xz != null && xz.state == XiaozhiBridge.S_READY) {
            xz.debugWake();      // 点球 = 叫醒它开麦听
        }
    }

    // ------------------------------------------------------------------ 面板

    private void expand() {
        if (panel != null || orb == null) return;
        int screenW = ctx.getResources().getDisplayMetrics().widthPixels;
        int screenH = ctx.getResources().getDisplayMetrics().heightPixels;
        final int w = Math.min(screenW - dp(80), dp(700));
        panelH = Math.min((int) (screenH * 0.72f), dp(540));

        final LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(24));
        bg.setColor(0xFF141821);
        bg.setStroke(Math.max(1, dp(1)), 0xFF252B38);
        card.setBackground(bg);
        card.setPadding(dp(18), dp(10), dp(18), dp(12));

        // 顶部把手
        View handle = new View(ctx);
        GradientDrawable hbg = new GradientDrawable();
        hbg.setCornerRadius(dp(2));
        hbg.setColor(0xFF2E3644);
        handle.setBackground(hbg);
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(dp(40), dp(4));
        hLp.gravity = Gravity.CENTER_HORIZONTAL;
        hLp.topMargin = dp(2);
        hLp.bottomMargin = dp(8);
        card.addView(handle, hLp);

        // 标题行：圆点 + 小智 + 连续对话开关 + 键盘 + 关闭
        LinearLayout topRow = new LinearLayout(ctx);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        View dot = new View(ctx);
        GradientDrawable dbg = new GradientDrawable();
        dbg.setShape(GradientDrawable.OVAL);
        dbg.setColor(0xFF4C9AFF);
        dot.setBackground(dbg);
        LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(dp(8), dp(8));
        dLp.rightMargin = dp(8);
        topRow.addView(dot, dLp);

        TextView title = new TextView(ctx);
        title.setText("小智");
        title.setTextSize(20);
        title.setTextColor(0xFFE6EAF2);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        topRow.addView(title);
        topRow.addView(new View(ctx), new LinearLayout.LayoutParams(0, 1, 1f));

        contBtn = new TextView(ctx);
        contBtn.setTextSize(14);
        contBtn.setTextColor(0xFF7A8496);
        contBtn.setPadding(dp(10), dp(6), dp(10), dp(6));
        contBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean on = "1".equals(svc.cfg("xz_continue", "1"));
                svc.setCfg("xz_continue", on ? "0" : "1");
                if (hint != null) {
                    hint.setText(on ? "已关闭连续对话（每句都要喊唤醒词）" : "已开启连续对话（答完直接接着说即可）");
                }
            }
        });
        topRow.addView(contBtn);

        TextView kbBtn = new TextView(ctx);
        kbBtn.setText("⌨");
        kbBtn.setTextSize(20);
        kbBtn.setTextColor(0xFF7A8496);
        kbBtn.setPadding(dp(12), dp(4), dp(12), dp(8));
        kbBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggleInput(); }
        });
        topRow.addView(kbBtn);

        TextView closeBtn = new TextView(ctx);
        closeBtn.setText("✕");
        closeBtn.setTextSize(22);
        closeBtn.setTextColor(0xFF7A8496);
        closeBtn.setPadding(dp(12), dp(4), dp(6), dp(8));
        closeBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { collapse(); }
        });
        topRow.addView(closeBtn);
        card.addView(topRow);

        // 消息区（messages 列表跨面板复用，历史不丢）
        scroller = new ScrollView(ctx);
        scroller.setFillViewport(true);
        scroller.setVerticalScrollBarEnabled(false);
        scroller.setOverScrollMode(View.OVER_SCROLL_NEVER);
        if (messages == null) {
            messages = new LinearLayout(ctx);
            messages.setOrientation(LinearLayout.VERTICAL);
            messages.setPadding(dp(2), dp(6), dp(2), dp(6));
        }
        ViewGroup oldParent = (ViewGroup) messages.getParent();
        if (oldParent != null) oldParent.removeView(messages);
        scroller.addView(messages, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        if (messages.getChildCount() == 0) messages.addView(welcome());
        LinearLayout.LayoutParams scLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        scLp.topMargin = dp(4);
        card.addView(scroller, scLp);

        // 打字行：默认藏着，点标题栏 ⌨ 才出来（和 phone 一样，出来才抢焦点）
        inputRow = new LinearLayout(ctx);
        inputRow.setOrientation(LinearLayout.HORIZONTAL);
        inputRow.setGravity(Gravity.CENTER_VERTICAL);
        inputRow.setVisibility(View.GONE);
        GradientDrawable ibg = new GradientDrawable();
        ibg.setCornerRadius(dp(12));
        ibg.setColor(0xFF1C2130);
        ibg.setStroke(Math.max(1, dp(1)), 0xFF2E3644);
        inputRow.setBackground(ibg);
        inputRow.setPadding(dp(12), 0, dp(4), 0);

        inputBox = new EditText(ctx);
        inputBox.setHint("打字跟小智说…");
        inputBox.setTextSize(18);
        inputBox.setTextColor(0xFFE6EAF2);
        inputBox.setHintTextColor(0xFF5C6577);
        inputBox.setBackground(null);
        inputBox.setSingleLine(true);
        inputBox.setInputType(InputType.TYPE_CLASS_TEXT);
        inputBox.setImeOptions(EditorInfo.IME_ACTION_SEND);
        inputBox.setPadding(0, dp(10), 0, dp(10));
        inputBox.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override public boolean onEditorAction(TextView v, int actionId, android.view.KeyEvent e) {
                submitInput();
                return true;
            }
        });
        inputRow.addView(inputBox, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView sendBtn = new TextView(ctx);
        sendBtn.setText("发送");
        sendBtn.setTextSize(17);
        sendBtn.setTextColor(0xFF4C9AFF);
        sendBtn.setTypeface(Typeface.DEFAULT_BOLD);
        sendBtn.setGravity(Gravity.CENTER);
        sendBtn.setPadding(dp(14), dp(12), dp(14), dp(12));
        sendBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { submitInput(); }
        });
        inputRow.addView(sendBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams irLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        irLp.bottomMargin = dp(6);
        card.addView(inputRow, irLp);

        // 底部状态 + 麦克风按钮
        hint = new TextView(ctx);
        hint.setTextSize(15);
        hint.setTextColor(0xFF7A8496);
        hint.setGravity(Gravity.CENTER);
        card.addView(hint, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        mic = new MicView(ctx);
        mic.setLook(lookFor(svc.xz == null ? XiaozhiBridge.S_OFF : svc.xz.state));
        mic.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { onMicTap(); }
        });
        LinearLayout.LayoutParams mLp = new LinearLayout.LayoutParams(dp(64), dp(64));
        mLp.gravity = Gravity.CENTER_HORIZONTAL;
        mLp.topMargin = dp(4);
        mLp.bottomMargin = dp(2);
        card.addView(mic, mLp);

        card.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent e) {
                if (e.getActionMasked() == MotionEvent.ACTION_OUTSIDE) {
                    collapse();
                    return true;
                }
                return false;
            }
        });

        panelLp = new WindowManager.LayoutParams(
                w, panelH, overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
                PixelFormat.TRANSLUCENT);
        panelLp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        panelLp.y = dp(14);

        try {
            wm.addView(card, panelLp);
        } catch (Throwable e) {
            Log.w(TAG, "lite overlay add panel failed: " + e);
            panel = null;
            inputRow = null;
            inputBox = null;
            hint = null;
            contBtn = null;
            mic = null;
            scroller = null;
            return;
        }
        panel = card;
        if (readySince == 0) readySince = SystemClock.elapsedRealtime();

        if (orb != null) {
            orb.setEnabled(false);
            setOrbTouchable(false);
            orb.animate().alpha(0f).setDuration(120).start();
        }

        card.setTranslationY(panelH);
        card.setAlpha(0f);
        card.animate().translationY(0f).alpha(1f).setDuration(200).start();

        renderState(svc.xz == null ? XiaozhiBridge.S_OFF : svc.xz.state);
        scrollToEnd();
    }

    private void collapse() {
        final LinearLayout root = panel;
        if (root == null) return;
        lastCollapseAt = SystemClock.elapsedRealtime();
        InputMethodManager im = (InputMethodManager) ctx.getSystemService(Context.INPUT_METHOD_SERVICE);
        if (im != null) im.hideSoftInputFromWindow(root.getWindowToken(), 0);
        panel = null;
        inputRow = null;
        inputBox = null;
        hint = null;
        contBtn = null;
        mic = null;
        scroller = null;
        turnReplyTv = null;
        root.animate().translationY(panelH + dp(30)).alpha(0f).setDuration(160)
                .withEndAction(new Runnable() {
                    @Override public void run() {
                        try { wm.removeView(root); } catch (Throwable ignored) {}
                    }
                }).start();
        if (orb != null) {
            orb.setEnabled(true);
            setOrbTouchable(true);
            orb.animate().alpha(1f).setDuration(140).start();
        }
    }

    private void removePanelNow() {
        final LinearLayout root = panel;
        panel = null;
        inputRow = null;
        inputBox = null;
        hint = null;
        contBtn = null;
        mic = null;
        scroller = null;
        turnReplyTv = null;
        if (root != null) {
            try { wm.removeView(root); } catch (Throwable ignored) {}
        }
    }

    private void onMicTap() {
        LiteService s = svc;
        XiaozhiBridge xz = s == null ? null : s.xz;
        if (xz == null) return;
        int st = xz.state;
        if (st == XiaozhiBridge.S_READY) {
            xz.debugWake();
        } else if (st == XiaozhiBridge.S_WAKING || st == XiaozhiBridge.S_LISTENING
                || st == XiaozhiBridge.S_THINKING || st == XiaozhiBridge.S_SPEAKING) {
            xz.interrupt("overlay");
        }
    }

    private void renderState(int st) {
        if (hint != null) {
            String line;
            switch (st) {
                case XiaozhiBridge.S_OFF: line = "服务未启动"; break;
                case XiaozhiBridge.S_CONNECTING: line = "正在连接小智云端…"; break;
                case XiaozhiBridge.S_READY: line = "说「" + WakeWords.display(ctx, svc.cfg("xz_wake", WakeWords.DEFAULT)) + "」叫我，或点麦克风"; break;
                case XiaozhiBridge.S_WAKING: line = "我在～ 请说"; break;
                case XiaozhiBridge.S_LISTENING: line = "在听… 说完可以直接接着说"; break;
                case XiaozhiBridge.S_THINKING: line = "在想…"; break;
                case XiaozhiBridge.S_SPEAKING: line = "在说… 喊「" + WakeWords.display(ctx, svc.cfg("xz_wake", WakeWords.DEFAULT)) + "」或点按钮可打断"; break;
                default: line = "";
            }
            if (hint.getTag() == null || !line.equals(hint.getText().toString())) hint.setText(line);
        }
        if (mic != null) mic.setLook(lookFor(st));
        if (contBtn != null) {
            boolean on = "1".equals(svc.cfg("xz_continue", "1"));
            String t = "连续对话 " + (on ? "开" : "关");
            if (!t.equals(contBtn.getText().toString())) contBtn.setText(t);
        }
    }

    // ------------------------------------------------------------------ 打字

    private void toggleInput() {
        if (inputRow == null) return;
        if (inputRow.getVisibility() == View.VISIBLE) { hideInput(); return; }
        final LinearLayout root = panel;
        final WindowManager.LayoutParams p = panelLp;
        if (root == null || p == null) return;
        inputRow.setVisibility(View.VISIBLE);
        p.flags &= ~WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
        p.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE;
        safeUpdate(root, p);
        if (hint != null) hint.setText("打完点「发送」，原话直达云端");
        if (inputBox != null) {
            inputBox.requestFocus();
            inputBox.post(new Runnable() {
                @Override public void run() {
                    InputMethodManager im = (InputMethodManager) ctx.getSystemService(Context.INPUT_METHOD_SERVICE);
                    if (im != null && inputBox != null) im.showSoftInput(inputBox, InputMethodManager.SHOW_IMPLICIT);
                }
            });
        }
    }

    private void hideInput() {
        final LinearLayout row = inputRow;
        if (row == null || row.getVisibility() != View.VISIBLE) return;
        final LinearLayout root = panel;
        final WindowManager.LayoutParams p = panelLp;
        InputMethodManager im = (InputMethodManager) ctx.getSystemService(Context.INPUT_METHOD_SERVICE);
        if (im != null && root != null) im.hideSoftInputFromWindow(root.getWindowToken(), 0);
        if (inputBox != null) inputBox.setText("");
        row.setVisibility(View.GONE);
        if (root != null && p != null) {
            p.flags |= WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
            p.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_UNSPECIFIED;
            p.height = panelH;
            safeUpdate(root, p);
        }
        if (svc.xz != null) renderState(svc.xz.state);
    }

    private void submitInput() {
        EditText box = inputBox;
        if (box == null) return;
        String t = box.getText().toString().trim();
        if (t.length() == 0) return;
        LiteService s = svc;
        XiaozhiBridge xz = s == null ? null : s.xz;
        if (xz == null || !xz.sendText(t)) {
            if (hint != null) hint.setText("小智正忙（在说话或断线重连），等一秒再发");
            return;
        }
        typedMine = true;
        addBubble(t, true);
        scrollToEnd();
        box.setText("");
    }

    // ------------------------------------------------------------------ 气泡

    private TextView addBubble(String text, boolean mine) {
        if (messages == null) return new TextView(ctx);
        if (messages.getChildCount() > 0 && "welcome".equals(messages.getChildAt(0).getTag())) {
            messages.removeViewAt(0);
        }
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(19);
        tv.setTextColor(0xFFE9EDF5);
        tv.setLineSpacing(dp(4), 1f);
        tv.setPadding(dp(14), dp(10), dp(14), dp(10));
        int screenW = ctx.getResources().getDisplayMetrics().widthPixels;
        tv.setMaxWidth((int) (Math.min(screenW, dp(700)) * 0.78f));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(15));
        bg.setColor(mine ? 0xFF2B3546 : 0xFF1B2029);
        tv.setBackground(bg);

        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(mine ? Gravity.END : Gravity.START);
        row.setPadding(mine ? dp(48) : 0, dp(4), mine ? 0 : dp(48), dp(4));
        row.addView(tv);
        messages.addView(row);
        while (messages.getChildCount() > 40) messages.removeViewAt(0);
        return tv;
    }

    private View welcome() {
        TextView tv = new TextView(ctx);
        tv.setText("直接说「" + WakeWords.display(ctx, svc.cfg("xz_wake", WakeWords.DEFAULT)) + "」就能叫醒我\n也可以点下面的按钮，或点 ⌨ 打字");
        tv.setTextSize(16);
        tv.setTextColor(0xFF6E7787);
        tv.setGravity(Gravity.CENTER);
        tv.setLineSpacing(dp(5), 1f);
        tv.setPadding(dp(8), dp(30), dp(8), dp(8));
        tv.setTag("welcome");
        return tv;
    }

    private void scrollToEnd() {
        final ScrollView s = scroller;
        if (s == null) return;
        s.post(new Runnable() {
            @Override public void run() { s.fullScroll(View.FOCUS_DOWN); }
        });
    }

    // ------------------------------------------------------------------ 状态映射

    static int moodFor(int st) {
        switch (st) {
            case XiaozhiBridge.S_CONNECTING:
            case XiaozhiBridge.S_OFF: return OrbView.SLEEP;
            case XiaozhiBridge.S_READY: return OrbView.IDLE;
            case XiaozhiBridge.S_WAKING:
            case XiaozhiBridge.S_LISTENING: return OrbView.LISTEN;
            case XiaozhiBridge.S_THINKING: return OrbView.THINK;
            case XiaozhiBridge.S_SPEAKING: return OrbView.SPEAK;
            default: return OrbView.IDLE;
        }
    }

    static int lookFor(int st) {
        switch (st) {
            case XiaozhiBridge.S_READY: return MicView.TALK;
            case XiaozhiBridge.S_WAKING:
            case XiaozhiBridge.S_LISTENING: return MicView.LISTEN;
            case XiaozhiBridge.S_THINKING:
            case XiaozhiBridge.S_SPEAKING: return MicView.WAIT;
            default: return MicView.MUTED;
        }
    }

    // ------------------------------------------------------------------ 悬浮球视图（照 phone OrbView）

    static class OrbView extends View {
        static final int IDLE = 0, LISTEN = 1, THINK = 2, SPEAK = 3, SLEEP = 4;

        final float density;
        final Paint body = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint shade = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint rim = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint halo = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint bar = new Paint(Paint.ANTI_ALIAS_FLAG);

        int mood = IDLE;
        float phase;
        boolean ticking;

        OrbView(Context c) {
            super(c);
            density = getResources().getDisplayMetrics().density;
            body.setStyle(Paint.Style.FILL);
            shade.setStyle(Paint.Style.FILL);
            rim.setStyle(Paint.Style.STROKE);
            rim.setStrokeWidth(dp(1.2f));
            halo.setStyle(Paint.Style.STROKE);
            ink.setStyle(Paint.Style.FILL);
            bar.setStyle(Paint.Style.STROKE);
            bar.setStrokeWidth(dp(2.2f));
            bar.setStrokeCap(Paint.Cap.ROUND);
        }

        float dp(float v) { return v * density; }

        void setMood(int m) {
            if (mood == m) return;
            mood = m;
            invalidate();
            syncTicker();
        }

        final Runnable tick = new Runnable() {
            @Override public void run() {
                if (!ticking) return;
                phase += 0.08f;
                if (phase > 6.2832f) phase -= 6.2832f;
                invalidate();
                postDelayed(this, 40);
            }
        };

        void syncTicker() {
            boolean want = isAttachedToWindow() && mood != IDLE && mood != SLEEP;
            if (want && !ticking) {
                ticking = true;
                post(tick);
            } else if (!want) {
                ticking = false;
                removeCallbacks(tick);
                invalidate();
            }
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            syncTicker();
        }

        @Override protected void onDetachedFromWindow() {
            ticking = false;
            removeCallbacks(tick);
            super.onDetachedFromWindow();
        }

        int accent() {
            switch (mood) {
                case LISTEN: return 0xFF3ECF8E;
                case THINK: return 0xFFF0A93B;
                case SPEAK: return 0xFF6FB4FF;
                case SLEEP: return 0xFF5C6472;
                default: return 0xFF4C9AFF;
            }
        }

        @Override protected void onDraw(Canvas canvas) {
            float cx = getWidth() / 2f, cy = getHeight() / 2f;
            float r = Math.min(getWidth(), getHeight()) * 0.42f;
            int tint = accent();
            float pulse = (float) ((Math.sin(phase) + 1f) / 2f);

            if (mood != IDLE && mood != SLEEP) {
                halo.setColor(tint);
                halo.setAlpha((int) (40 + 70 * pulse));
                halo.setStrokeWidth(dp(1.6f));
                canvas.drawCircle(cx, cy, r + dp(3f) + dp(4f) * pulse, halo);
            }

            body.setShader(new RadialGradient(cx, cy - r * 0.45f, r * 1.7f,
                    new int[]{0xFF2A3242, 0xFF12161F, 0xFF0B0E14},
                    new float[]{0f, 0.62f, 1f}, Shader.TileMode.CLAMP));
            canvas.drawCircle(cx, cy, r, body);
            body.setShader(null);

            rim.setColor(tint);
            rim.setAlpha(120);
            canvas.drawCircle(cx, cy, r - dp(0.8f), rim);

            shade.setShader(new LinearGradient(cx, cy - r, cx, cy,
                    0x33FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP));
            canvas.drawCircle(cx, cy, r * 0.92f, shade);
            shade.setShader(null);

            if (mood == SPEAK) {
                bar.setColor(tint);
                float base = cy + r * 0.34f;
                float top = cy - r * 0.34f;
                float span = base - top;
                for (int i = 0; i < 3; i++) {
                    float off = i == 0 ? 0f : (i == 1 ? 1.6f : 3.1f);
                    float k = (float) ((Math.sin(phase * 2.2f + off) + 1f) / 2f);
                    float h = span * (0.28f + 0.72f * k);
                    float x = cx + (i - 1) * r * 0.30f;
                    canvas.drawLine(x, base - h, x, base, bar);
                }
            } else if (mood == THINK) {
                ink.setColor(tint);
                for (int i = 0; i < 3; i++) {
                    float k = (float) ((Math.sin(phase * 2.0f - i * 0.7f) + 1f) / 2f);
                    ink.setAlpha((int) (70 + 185 * k));
                    canvas.drawCircle(cx + (i - 1) * r * 0.34f, cy, r * 0.085f, ink);
                }
                ink.setAlpha(255);
            } else {
                float open;
                switch (mood) {
                    case LISTEN: open = 1f; break;
                    case SLEEP: open = 0.12f; break;
                    default: open = 0.72f;
                }
                float blink = 1f;
                if (mood == IDLE) {
                    int t = (int) ((phase / 0.08f) % 110f);
                    if (t > 104) blink = 0.1f;
                }
                float eyeR = r * 0.23f;
                float eyeH = eyeR * open * blink;
                float dx = r * 0.31f;
                ink.setColor(tint);
                canvas.drawOval(new RectF(cx - dx - eyeR, cy - eyeH, cx - dx + eyeR, cy + eyeH), ink);
                canvas.drawOval(new RectF(cx + dx - eyeR, cy - eyeH, cx + dx + eyeR, cy + eyeH), ink);
                if (mood == LISTEN) {
                    bar.setColor(tint);
                    float w = r * 0.26f;
                    float y = cy + r * 0.52f;
                    canvas.drawLine(cx - w, y, cx + w, y, bar);
                }
            }
        }
    }

    // ------------------------------------------------------------------ 麦克风按钮（照 phone MicButton）

    static class MicView extends View {
        static final int TALK = 0, LISTEN = 1, WAIT = 2, MUTED = 3;

        final float density;
        final Paint disc = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint wave = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint glyph = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);

        int look = TALK;
        float ripple;
        ValueAnimator animator;

        MicView(Context c) {
            super(c);
            density = getResources().getDisplayMetrics().density;
            disc.setStyle(Paint.Style.FILL);
            wave.setStyle(Paint.Style.STROKE);
            wave.setStrokeWidth(dp(1.5f));
            glyph.setStyle(Paint.Style.FILL);
            glyph.setStrokeCap(Paint.Cap.ROUND);
            line.setStyle(Paint.Style.STROKE);
            line.setStrokeWidth(dp(2f));
            line.setStrokeCap(Paint.Cap.ROUND);
        }

        float dp(float v) { return v * density; }

        void setLook(int l) {
            if (look == l) return;
            look = l;
            if (l == LISTEN) startWave(); else stopWave();
            invalidate();
        }

        void startWave() {
            stopWave();
            animator = ValueAnimator.ofFloat(0f, 1f);
            animator.setDuration(1400);
            animator.setRepeatCount(ValueAnimator.INFINITE);
            animator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                @Override public void onAnimationUpdate(ValueAnimator a) {
                    ripple = (Float) a.getAnimatedValue();
                    invalidate();
                }
            });
            animator.start();
        }

        void stopWave() {
            if (animator != null) {
                animator.cancel();
                animator = null;
            }
            ripple = 0f;
        }

        @Override protected void onDetachedFromWindow() {
            stopWave();
            super.onDetachedFromWindow();
        }

        @Override protected void onMeasure(int wSpec, int hSpec) {
            int size = (int) dp(64f);
            setMeasuredDimension(resolveSize(size, wSpec), resolveSize(size, hSpec));
        }

        @Override protected void onDraw(Canvas canvas) {
            float cx = getWidth() / 2f, cy = getHeight() / 2f;
            float r = Math.min(getWidth(), getHeight()) * 0.34f;
            int tint, icon;
            switch (look) {
                case LISTEN: tint = 0xFF3ECF8E; icon = 0xFF0B0E14; break;
                case WAIT: tint = 0xFF2A3140; icon = 0xFF6B7484; break;
                case MUTED: tint = 0xFF1A1E27; icon = 0xFF6B7484; break;
                default: tint = 0xFFFFFFFF; icon = 0xFF12161F;
            }
            if (look == LISTEN) {
                for (int i = 0; i < 2; i++) {
                    float k = (ripple + i * 0.5f) % 1f;
                    wave.setColor(0xFF3ECF8E);
                    wave.setAlpha((int) ((1f - k) * 120));
                    canvas.drawCircle(cx, cy, r * (1f + k * 0.55f), wave);
                }
            }
            disc.setColor(tint);
            disc.setAlpha(look == WAIT || look == MUTED ? 200 : 255);
            canvas.drawCircle(cx, cy, r, disc);

            line.setColor(icon);
            float capW = r * 0.19f;
            float capTop = cy - r * 0.54f;
            float capBottom = cy - r * 0.04f;
            canvas.drawRoundRect(new RectF(cx - capW, capTop, cx + capW, capBottom), capW, capW, line);
            float arcR = r * 0.33f;
            canvas.drawArc(new RectF(cx - arcR, cy - r * 0.34f, cx + arcR, cy + r * 0.34f), 30f, 120f, false, line);
            canvas.drawLine(cx, cy + r * 0.34f, cx, cy + r * 0.50f, line);
            canvas.drawLine(cx - r * 0.17f, cy + r * 0.50f, cx + r * 0.17f, cy + r * 0.50f, line);

            if (look == WAIT) {
                glyph.setColor(0xFFE6EAF2);
                float s = r * 0.22f;
                canvas.drawRoundRect(new RectF(cx - s, cy - s, cx + s, cy + s), dp(2f), dp(2f), glyph);
            }
        }
    }
}
