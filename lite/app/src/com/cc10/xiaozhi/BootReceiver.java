package com.cc10.xiaozhi;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

/**
 * 开机自启：拉起 LiteService（顺带确保无线 adb 端口还在 5555）。
 * 接收 BOOT_COMPLETED 和 QUICKBOOT_POWERON（部分 MTK 固件发的是后者，phone-ai-assistant 同款）。
 */
public class BootReceiver extends BroadcastReceiver {
    static final String TAG = "CC10Assistant";

    @Override
    public void onReceive(Context c, Intent i) {
        String action = i == null || i.getAction() == null ? "" : i.getAction();
        Log.i(TAG, "lite boot: onReceive " + action);
        try {
            Runtime.getRuntime().exec(new String[]{"su", "-c",
                    "if [ \"$(getprop service.adb.tcp.port)\" != \"5555\" ]; then "
                    + "setprop persist.adb.tcp.port 5555; "
                    + "setprop service.adb.tcp.port 5555; "
                    + "stop adbd; sleep 1; start adbd; fi"});
        } catch (Exception ignored) {}
        try {
            Intent s = new Intent(c, LiteService.class);
            s.putExtra("xz_boot", true);
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(s); else c.startService(s);
            Log.i(TAG, "lite boot: start service ok");
        } catch (Exception e) {
            Log.w(TAG, "lite boot: start service fail " + e);
        }
    }
}
