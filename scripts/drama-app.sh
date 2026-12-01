#!/bin/bash
# 红果短剧 App 内点播：拼音 -> 搜索 -> 第一条 -> 开始观看
# 用法: ./drama-app.sh <拼音> [校验关键词]
set -u
PY="${1:?拼音必填}"
CHECK="${2:-}"
A=adb
S() { MSYS_NO_PATHCONV=1 $A shell "$@" >/dev/null 2>&1; }

echo "[1/7] 重启红果"
S "am force-stop com.hongguotv.nativeapp"
sleep 1
S "am start -n com.hongguotv.nativeapp/.MainActivity"
sleep 5

echo "[2/7] 进搜索页"
S "input tap 77 252"
sleep 3

echo "[3/7] 输入拼音 $PY"
S "input tap 303 118"
sleep 1
S "input text '$PY'"
sleep 2

echo "[4/7] 收键盘"
S "input keyevent 4"
sleep 1

echo "[5/7] 点搜索"
S "input tap 341 420"
sleep 4

echo "[6/7] 点第一条结果"
S "input tap 250 145"
sleep 4

echo "[7/7] 开始观看"
S "input tap 254 267"
sleep 6

echo "--- media_session ---"
M=$(MSYS_NO_PATHCONV=1 $A shell "dumpsys media_session" 2>/dev/null \
    | grep -A20 "package=com.hongguotv" | grep -E "state=|description=" | head -3)
echo "$M"

if [ -n "$CHECK" ]; then
  case "$M" in
    *"$CHECK"*) echo "OK 命中 $CHECK" ;;
    *)          echo "MISMATCH 未命中 $CHECK" ;;
  esac
fi
