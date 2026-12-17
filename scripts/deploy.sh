#!/bin/bash
# 编译并部署助手 APK 到设备
# 构建实际发生在 E:/cc10-build/app（javac + d8 + aapt2 + apksigner），
# 这里先把源码同步过去，再用流式方式安装 —— 本机 pm 的 install 子命令不认参数，
# 只有 `cat apk | cmd package install -S <size>` 能装。
set -e
SRC="C:/Users/Administrator/WorkBuddy/2026-12-01-14-28-23/cc10-new-genie/app"
DST="/e/cc10-build/app"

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

cp "$SRC/src/com/cc10/assistant/"*.java "$DST/src/com/cc10/assistant/"
cp "$SRC/AndroidManifest.xml" "$DST/"
cp "$SRC/build.sh" "$DST/build.sh"

bash "$DST/build.sh" | tail -3

APK="E:/cc10-build/app/build/assistant.apk"
SZ=$(wc -c < "$APK" | tr -d ' ')
$ADB push "$APK" /data/local/tmp/a.apk > /dev/null
# 这个固件的 pm 砍掉了 grant 子命令，用 -g 在安装时把运行时权限（RECORD_AUDIO）一次授齐
$ADB shell "cat /data/local/tmp/a.apk | cmd package install -r -t -g -S $SZ" | tail -2
$ADB shell "am force-stop com.cc10.assistant; sleep 1; am start-foreground-service -n com.cc10.assistant/.AssistantService" > /dev/null
echo "deployed ($SER)"
