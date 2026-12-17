#!/usr/bin/env bash
# 交叉编译精简版的 libxzopus.so（包名 com.cc10.xiaozhi）
# 与旧版 app/jni/build.sh 相同，只是 JNI 符号名从 Java_com_cc10_assistant_* 换成 Java_com_cc10_xiaozhi_*
# 产物：E:/cc10-build/libs/xzopus-lite/libxzopus.so（lite/app/build.sh 会打进 APK）
# 注意：旧版 com.cc10.assistant 用的是 libs/xzopus/libxzopus.so，两份互不影响。
set -e
cd /e/cc10-build/jni
../zig/zig-windows-x86_64-0.13.0/zig.exe cc -target arm-linux-android \
  -shared -fPIC -O2 -nostdlib -Wl,-soname,libxzopus.so \
  -I. -I"C:/Users/Administrator/WorkBuddy/2026-12-01-14-28-23/cc10-new-genie/lite/app/jni" \
  "C:/Users/Administrator/WorkBuddy/2026-12-01-14-28-23/cc10-new-genie/lite/app/jni/xzopus.c" \
  ../libs/sys_libopus.so -o ../libs/xzopus-lite/libxzopus.so
