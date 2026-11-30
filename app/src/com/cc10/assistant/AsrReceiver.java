package com.cc10.assistant;
import android.content.*;
import android.os.Build;
public class AsrReceiver extends BroadcastReceiver {
    public void onReceive(Context c, Intent i) {
        String t = i.getStringExtra("text");
        Intent s = new Intent(c, AssistantService.class);
        if (t != null) s.putExtra("text", t);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(s); else c.startService(s);
    }
}