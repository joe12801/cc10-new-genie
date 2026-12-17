#!/usr/bin/env bash
# 交叉编译 libxzopus.so（armeabi-v7a 的 Opus JNI 包装，依赖设备自带的 libopus.so）
# 工具链：zig 0.13.0（https://ziglang.org/download/0.13.0/zig-windows-x86_64-0.13.0.zip，解压到 E:/cc10-build/zig）
# 头文件：OpenJDK 的 jni.h（放 E:/cc10-build/jni/jni.h）+ 本目录的 jni_md.h / stdio.h 桩
# libopus.so：从盒子 /system/lib/libopus.so 拉下来，放 E:/cc10-build/libs/sys_libopus.so
# 产物：E:/cc10-build/libs/xzopus/libxzopus.so（build.sh 会打进 APK 的 lib/armeabi-v7a/）
set -e
cd /e/cc10-build/jni
../zig/zig-windows-x86_64-0.13.0/zig.exe cc -target arm-linux-android \
  -shared -fPIC -O2 -nostdlib -Wl,-soname,libxzopus.so \
  -I. -I"C:/Users/Administrator/WorkBuddy/2026-12-01-14-28-23/cc10-new-genie/app/jni" \
  xzopus.c ../libs/sys_libopus.so -o ../libs/xzopus/libxzopus.so
