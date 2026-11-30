#!/system/bin/sh
# Keep wireless adb on port 5555 after boot (Magisk service.d)
setprop service.adb.tcp.port 5555
setprop persist.sys.adb.enabled 1
stop adbd
start adbd