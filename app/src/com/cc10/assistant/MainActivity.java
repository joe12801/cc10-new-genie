package com.cc10.assistant;
import android.app.*;
import android.content.*;
import android.os.*;
import android.view.View;
import android.widget.*;
public class MainActivity extends Activity {
    public void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(40, 40, 40, 40);
        TextView tv = new TextView(this);
        tv.setText("CC10 大模型助手\n\n喊「天猫精灵」+ 问题即可对话。\n回答由本地大模型生成，edge-tts 朗读。\n\n若 genie 仍出声，点下方按钮重新静音。");
        tv.setTextSize(18);
        Button btn = new Button(this);
        btn.setText("启动 / 重启助手服务");
        btn.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            startSvc(null);
            Toast.makeText(MainActivity.this, "已启动", Toast.LENGTH_SHORT).show();
        }});
        Button test = new Button(this);
        test.setText("测试：给我讲个笑话");
        test.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            startSvc("给我讲个笑话");
        }});
        l.addView(tv); l.addView(btn); l.addView(test);
        setContentView(l);
        startSvc(null);
    }
    void startSvc(String text) {
        Intent s = new Intent(this, AssistantService.class);
        if (text != null) s.putExtra("text", text);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(s); else startService(s);
    }
}