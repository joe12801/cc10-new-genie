package com.cc10.assistant;
import android.content.*;
import android.os.Build;
import android.util.Base64;
import java.nio.charset.StandardCharsets;
public class AsrReceiver extends BroadcastReceiver {
    public void onReceive(Context c, Intent i) {
        // 优先用 base64：am broadcast 传中文会因编码问题变成乱码
        String t = null;
        String b64 = i.getStringExtra("b64");
        if (b64 != null && b64.length() > 0) {
            try { t = new String(Base64.decode(b64, Base64.DEFAULT), StandardCharsets.UTF_8); }
            catch (Exception ignored) {}
        }
        if (t == null) t = i.getStringExtra("text");
        Intent s = new Intent(c, AssistantService.class);
        if (t != null) s.putExtra("text", t);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(s); else c.startService(s);
    }
}