package com.cc10.assistant;
import android.content.*;
import android.os.Build;
public class BootReceiver extends BroadcastReceiver {
    public void onReceive(Context c, Intent i) {
        // 开机把无线调试端口带起来。
        //
        // 只写 persist.adb.tcp.port 不够可靠：有的 ROM 的 init.rc 没有
        // 「persist 变化 -> 同步 service.adb.tcp.port」这条规则，开机时
        // service.adb.tcp.port 是空的，adbd 就只开 USB，拔了线远程就失联。
        // 这里显式设一次；已经是 5555 就什么都不做，避免无谓地掐断现有连接。
        try {
            Runtime.getRuntime().exec(new String[]{"su", "-c",
                    "if [ \"$(getprop service.adb.tcp.port)\" != \"5555\" ]; then "
                    + "setprop persist.adb.tcp.port 5555; "
                    + "setprop service.adb.tcp.port 5555; "
                    + "stop adbd; sleep 1; start adbd; fi"});
        } catch (Exception ignored) {}
        Intent s = new Intent(c, AssistantService.class);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(s); else c.startService(s);
    }
}
