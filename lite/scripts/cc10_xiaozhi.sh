#!/system/bin/sh
# 精简版小智（com.cc10.xiaozhi）开机自启 + 常驻守护（Magisk service.d）
#
# 为什么不用 APK 里的 BootReceiver：这台天猫精灵 CC10 的 ROM 会拦截第三方 App
# 通过开机广播拉起进程，logcat 里是：
#   BroadcastQueue: Unable to launch app com.cc10.xiaozhi for broadcast BOOT_COMPLETED: process is not permitted.
#   am_broadcast_discard_app: [... BOOT_COMPLETED ... com.cc10.xiaozhi/.BootReceiver ...]
# 所以改由 Magisk 的 root 脚本在开机完成后拉起 LiteService（BootReceiver 仍保留在 APK 里）。

log -p i -t CC10Assistant "lite boot: service.d start"

# 等系统开机完成（最多 ~90s）
i=0
while [ "$(getprop sys.boot_completed)" != "1" ] && [ $i -lt 90 ]; do
  sleep 1
  i=$((i + 1))
done
sleep 3

start_lite() {
  log -p i -t CC10Assistant "lite boot: service.d start service"
  am start-foreground-service -n com.cc10.xiaozhi/.LiteService --ez xz_boot true >/dev/null 2>&1
}

# 首轮重试：等 PackageManager / AMS 就绪
i=0
while [ $i -lt 10 ]; do
  pidof com.cc10.xiaozhi >/dev/null 2>&1 && break
  start_lite
  sleep 3
  i=$((i + 1))
done

# 常驻守护：进程不在就拉起（1GB 内存容易被 LMK 杀）
while true; do
  pidof com.cc10.xiaozhi >/dev/null 2>&1 || start_lite
  sleep 20
done
