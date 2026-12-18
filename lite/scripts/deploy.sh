#!/bin/bash
# 编译并部署 CC10 小智精简版 APK 到设备
# 构建实际发生在 E:/cc10-build/lite（javac + d8 + aapt2 + apksigner），
# 这里先把源码同步过去；本机 pm 的 install 子命令被砍，用流式 install + -g 一次授齐运行时权限。
set -e
ROOT="$(cd "$(dirname "$0")/../.." && pwd -W 2>/dev/null || pwd)"
SRC="C:/Users/Administrator/WorkBuddy/2026-12-01-14-28-23/cc10-new-genie/lite/app"
DST="/e/cc10-build/lite"

# 自动选设备：USB 优先，其次无线（盒子 DHCP 会换 IP）
SER=""
for s in YDVGFMI7Q44PTK9P 192.168.2.230:5555 192.168.2.229:5555; do
  if adb devices | grep -qE "^$s[[:space:]]+device"; then SER="$s"; break; fi
done
if [ -z "$SER" ]; then
  adb connect 192.168.2.230:5555 >/dev/null 2>&1 || true
  SER="192.168.2.230:5555"
fi
export MSYS_NO_PATHCONV=1
ADB="adb -s $SER"

mkdir -p "$DST/src/com/cc10"
rm -rf "$DST/src/com/cc10/xiaozhi" "$DST/src/ai"
mkdir -p "$DST/src/com/cc10/xiaozhi" "$DST/src/ai/picovoice/porcupine"
cp "$SRC/src/com/cc10/xiaozhi/"*.java "$DST/src/com/cc10/xiaozhi/"
cp "$SRC/src/ai/picovoice/porcupine/"*.java "$DST/src/ai/picovoice/porcupine/"
cp "$SRC/AndroidManifest.xml" "$DST/"
cp "$SRC/build.sh" "$DST/build.sh"
cp "$SRC/wake.wav" "$DST/wake.wav"

bash "$DST/build.sh" | tail -3

APK="E:/cc10-build/lite/build/lite.apk"
SZ=$(wc -c < "$APK" | tr -d ' ')
$ADB push "$APK" /data/local/tmp/lite.apk > /dev/null
$ADB shell "cat /data/local/tmp/lite.apk | cmd package install -r -t -g -S $SZ" | tail -2
# 悬浮球权限：SYSTEM_ALERT_WINDOW 是 appop，install -g 不授，这里补上
$ADB shell "appops set com.cc10.xiaozhi SYSTEM_ALERT_WINDOW allow" >/dev/null 2>&1 || true
$ADB shell "am force-stop com.cc10.xiaozhi; sleep 1; am start-foreground-service -n com.cc10.xiaozhi/.LiteService" > /dev/null

# 开机自启脚本（Magisk service.d）：这台 CC10 的 ROM 拦截 BOOT_COMPLETED 拉起三方 App，
# 所以用 root 脚本开机后拉起 LiteService + 常驻守护
if $ADB shell "[ -d /data/adb/service.d ] && echo yes" 2>/dev/null | grep -q yes; then
  $ADB push "$ROOT/lite/scripts/cc10_xiaozhi.sh" /data/local/tmp/cc10_xiaozhi.sh > /dev/null
  $ADB shell "su -c 'cp /data/local/tmp/cc10_xiaozhi.sh /data/adb/service.d/cc10_xiaozhi.sh; chmod 755 /data/adb/service.d/cc10_xiaozhi.sh; rm -f /data/local/tmp/cc10_xiaozhi.sh'" > /dev/null 2>&1 || true
  echo "installed service.d autostart"
fi
echo "deployed lite ($SER)"
