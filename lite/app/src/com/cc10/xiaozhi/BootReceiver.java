package com.cc10.xiaozhi;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/** 开机自启：拉起 LiteService（顺带确保无线 adb 端口还在 5555）。 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        try {
            Runtime.getRuntime().exec(new String[]{"su", "-c",
                    "if [ \"$(getprop service.adb.tcp.port)\" != \"5555\" ]; then "
                    + "setprop persist.adb.tcp.port 5555; "
                    + "setprop service.adb.tcp.port 5555; "
                    + "stop adbd; sleep 1; start adbd; fi"});
        } catch (Exception ignored) {}
        Intent s = new Intent(c, LiteService.class);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(s); else c.startService(s);
    }
}
