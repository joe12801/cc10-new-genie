#!/usr/bin/env bash
# 把优酷 TV 版装回用户 0（撤销 block-youku.sh）。
#
# Android 8.1 没有 `cmd package install-existing`，只能重装 APK；
# 仓库里的 backup/youku_base.apk 就是卸载前从 /data/app 拉出来的原件。
#
# 用法：./scripts/restore-youku.sh [设备序列号]
set -e
DEV="${1:-YDVGFMI7Q44PTK9P}"
APK="$(cd "$(dirname "$0")/.." && pwd)/backup/youku_base.apk"
if [ ! -f "$APK" ]; then
  echo "缺少 $APK（卸载前应从 /data/app/com.youku.iot-*/base.apk 备份）" >&2
  exit 1
fi
adb -s "$DEV" push "$APK" /data/local/tmp/youku_base.apk >/dev/null
SIZE=$(adb -s "$DEV" shell "stat -c %s /data/local/tmp/youku_base.apk" | tr -d '\r')
SID=$(adb -s "$DEV" shell "cmd package install-create -r -S $SIZE" | tr -d '\r' | grep -o "\[[0-9]*\]" | tr -d '[]')
# 必须让重定向发生在设备端，否则 adb 会报 APK content must be streamed
adb -s "$DEV" shell "cmd package install-write -S $SIZE $SID base < /data/local/tmp/youku_base.apk"
adb -s "$DEV" shell "cmd package install-commit $SID"
adb -s "$DEV" shell "pm list packages" | grep -i youku || echo "(仍未安装)"
