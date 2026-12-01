#!/bin/bash
# 编译并部署助手 APK 到设备
# 构建实际发生在 E:/cc10-build/app（javac + d8 + aapt2 + apksigner），
# 这里先把源码同步过去，再用流式方式安装 —— 本机 pm 的 install 子命令不认参数，
# 只有 `cat apk | cmd package install -S <size>` 能装。
set -e
SRC="C:/Users/Administrator/WorkBuddy/2026-12-01-14-28-23/cc10-new-genie/app"
DST="/e/cc10-build/app"

cp "$SRC/src/com/cc10/assistant/"*.java "$DST/src/com/cc10/assistant/"
cp "$SRC/AndroidManifest.xml" "$DST/"

bash "$DST/build.sh" | tail -3

APK="E:/cc10-build/app/build/assistant.apk"
SZ=$(wc -c < "$APK" | tr -d ' ')
MSYS_NO_PATHCONV=1 adb push "$APK" /data/local/tmp/a.apk > /dev/null
MSYS_NO_PATHCONV=1 adb shell "cat /data/local/tmp/a.apk | cmd package install -r -t -S $SZ" | tail -2
MSYS_NO_PATHCONV=1 adb shell "am force-stop com.cc10.assistant; sleep 1; am start-foreground-service -n com.cc10.assistant/.AssistantService" > /dev/null
echo "deployed"
