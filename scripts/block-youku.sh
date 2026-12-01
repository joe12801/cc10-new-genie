#!/usr/bin/env bash
# 停掉原厂「影视」技能的外跳 —— 说「我要流浪地球」时不再弹优酷。
#
# 原理：优酷 TV 版装成普通应用（/data/app），只是云端会显式拉起
#       com.youku.iot/com.youku.tv.detailV2.YkiotDetailActivity。
#       对用户 0 卸载后，这个显式 Intent 会直接「Activity 不存在」，
#       不会有任何画面；APK 仍在 /data/app，随时能装回来（见 restore-youku.sh）。
#
# 用法：./scripts/block-youku.sh [设备序列号]
set -e
DEV="${1:-YDVGFMI7Q44PTK9P}"
adb -s "$DEV" shell "su -c 'cmd package uninstall --user 0 com.youku.iot'" || true
echo "--- 当前仍安装的优酷包（应为空）---"
adb -s "$DEV" shell "pm list packages" | grep -i youku || echo "(none)"
echo "完成。想恢复：./scripts/restore-youku.sh"
