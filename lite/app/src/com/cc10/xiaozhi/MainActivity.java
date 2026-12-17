package com.cc10.xiaozhi;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 小智精简版界面：看状态 + 打字测试（不依赖麦克风就能测通云端链路）。
 * 正常使用不用打开它，服务在后台自己跑：喊「小智小智」就行。
 */
public class MainActivity extends Activity {

    EditText input;
    TextView status;
    TextView log;
    Handler handler = new Handler();
    final StringBuilder buf = new StringBuilder();

    final Runnable refresh = new Runnable() {
        @Override public void run() {
            LiteService svc = LiteService.get();
            status.setText(svc == null ? "服务未启动" : svc.statusLine());
            handler.postDelayed(this, 1000);
        }
    };

    @Override
    public void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(48, 36, 48, 36);
        l.setBackgroundColor(Color.parseColor("#101418"));

        TextView title = new TextView(this);
        title.setText("小智精简版");
        title.setTextSize(26);
        title.setTextColor(Color.WHITE);
        l.addView(title);

        TextView tip = new TextView(this);
        tip.setText("喊「小智小智」唤醒，然后说话。\n可以点歌（放一首晴天）、打开应用（打开设置/红果/优酷）、调音量、问时间、回桌面。");
        tip.setTextSize(15);
        tip.setTextColor(Color.parseColor("#9fb3c8"));
        tip.setPadding(0, 8, 0, 16);
        l.addView(tip);

        status = new TextView(this);
        status.setTextSize(17);
        status.setTextColor(Color.parseColor("#7ee0a3"));
        status.setPadding(0, 0, 0, 16);
        l.addView(status);

        input = new EditText(this);
        input.setHint("打字发给小智（回车发送）");
        input.setHintTextColor(Color.parseColor("#607080"));
        input.setTextColor(Color.WHITE);
        input.setSingleLine(true);
        input.setImeOptions(EditorInfo.IME_ACTION_SEND);
        input.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override public boolean onEditorAction(TextView v, int actionId, KeyEvent e) {
                send(input.getText().toString());
                input.setText("");
                return true;
            }
        });
        l.addView(input);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, 12, 0, 0);
        l.addView(row);

        row.addView(button("发送", new View.OnClickListener() {
            @Override public void onClick(View v) {
                send(input.getText().toString());
                input.setText("");
            }
        }));
        row.addView(button("模拟唤醒", new View.OnClickListener() {
            @Override public void onClick(View v) {
                LiteService svc = LiteService.get();
                if (svc != null && svc.xz != null) svc.xz.debugWake();
                toast("已模拟唤醒（等同喊了一次唤醒词）");
            }
        }));
        row.addView(button("重启服务", new View.OnClickListener() {
            @Override public void onClick(View v) {
                stopService(new Intent(MainActivity.this, LiteService.class));
                startSvc();
                toast("已重启服务");
            }
        }));

        log = new TextView(this);
        log.setTextSize(14);
        log.setTextColor(Color.parseColor("#c8d4e0"));
        log.setPadding(0, 18, 0, 0);
        l.addView(log);

        setContentView(l);
        startSvc();
    }

    Button button(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setOnClickListener(l);
        return b;
    }

    void send(String t) {
        if (t == null) return;
        t = t.trim();
        if (t.length() == 0) return;
        buf.append("> ").append(t).append("\n");
        log.setText(buf.toString());
        LiteService svc = LiteService.get();
        if (svc == null || svc.xz == null) {
            toast("服务还没起来，稍等一下");
            return;
        }
        boolean ok = svc.xz.sendText(t);
        if (!ok) toast("小智正忙（在说话或断线重连），等一秒再发");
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
}
