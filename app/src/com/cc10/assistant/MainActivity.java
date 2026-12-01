package com.cc10.assistant;
import android.app.*;
import android.content.*;
import android.os.*;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.*;
public class MainActivity extends Activity {
    EditText input;
    TextView log;
    StringBuilder buf = new StringBuilder();
    public void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(40, 40, 40, 40);
        TextView tv = new TextView(this);
        tv.setText("CC10 大模型助手\n\n喊「天猫精灵」+ 问题即可对话。\n回答由大模型生成，edge-tts 朗读。\n\n下方可输入文字直接测试链路。");
        tv.setTextSize(16);
        l.addView(tv);

        input = new EditText(this);
        input.setHint("输入要说的话，回车发送");
        input.setSingleLine(true);
        input.setImeOptions(EditorInfo.IME_ACTION_SEND);
        input.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            public boolean onEditorAction(TextView v, int actionId, KeyEvent e) {
                send(input.getText().toString());
                input.setText("");
                return true;
            }
        });
        l.addView(input);

        Button send = new Button(this);
        send.setText("发送测试");
        send.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            send(input.getText().toString());
            input.setText("");
        }});
        l.addView(send);

        Button btn = new Button(this);
        btn.setText("重启助手服务");
        btn.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            stopService(new Intent(MainActivity.this, AssistantService.class));
            startSvc(null);
            toast("已重启");
        }});
        l.addView(btn);

        Button joke = new Button(this);
        joke.setText("测试：给我讲个笑话");
        joke.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { send("给我讲个笑话"); }});
        l.addView(joke);

        Button music = new Button(this);
        music.setText("测试：我想听周杰伦的晴天");
        music.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { send("我想听周杰伦的晴天"); }});
        l.addView(music);

        Button stop = new Button(this);
        stop.setText("停止播放");
        stop.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { send("停止"); }});
        l.addView(stop);

        log = new TextView(this);
        log.setTextSize(13);
        log.setPadding(0, 20, 0, 0);
        l.addView(log);

        setContentView(l);
        startSvc(null);
    }

    void send(String t) {
        if (t == null) return;
        t = t.trim();
        if (t.length() == 0) return;
        buf.append("> ").append(t).append("\n");
        log.setText(buf.toString());
        startSvc(t);
    }

    void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    void startSvc(String text) {
        Intent s = new Intent(this, AssistantService.class);
        if (text != null) s.putExtra("text", text);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(s); else startService(s);
    }
}