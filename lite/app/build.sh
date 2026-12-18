#!/usr/bin/env bash
# 构建 CC10 小智精简版 APK（在 E:/cc10-build/lite 下执行；lite/scripts/deploy.sh 会把源码同步过去）
# 依赖：jdk-17、bt/android-10（d8/aapt2/zipalign/apksigner）、plat/android-8.1.0/android.jar、
#       sherpa-lib（classes.jar + jni/armeabi-v7a/*.so）、kotlin-stdlib.jar、annotations.jar、
#       libs/xzopus/libxzopus.so + libs/sys_libopus.so（原生 Opus JNI）、models/kws（int8 KWS 模型）
set -e
cd /e/cc10-build/lite
export JAVA_HOME="E:/cc10-build/jdk-17.0.21.1+2"
export PATH="$JAVA_HOME/bin:$PATH"
BT="E:/cc10-build/bt/android-10"
AJ="E:/cc10-build/plat/android-8.1.0/android.jar"
SHERPA="E:/cc10-build/sherpa-lib/classes.jar"
KOTLIN="E:/cc10-build/kotlin-stdlib.jar"
ANNOT="E:/cc10-build/annotations.jar"
CP="$AJ;$SHERPA;$KOTLIN;$ANNOT"
XZOPUS="E:/cc10-build/libs/xzopus-lite/libxzopus.so"
SYSOPUS="E:/cc10-build/libs/sys_libopus.so"
# Porcupine 唤醒（Android 版 + 激活绕过补丁库 + Android 版 ppn/模型，见 wakeup-free）
PV="E:/cc10-build/pv"
PVCLS="$PV/porcupine-classes.jar"

rm -rf build assets
mkdir -p build/classes build/dex assets/kws assets/pv

# KWS 模型 + 唤醒提示音打进 assets（首次启动拷到 files/ 兜底）
cp E:/cc10-build/models/kws/encoder-*.int8.onnx assets/kws/encoder.onnx
cp E:/cc10-build/models/kws/decoder-*.int8.onnx assets/kws/decoder.onnx
cp E:/cc10-build/models/kws/joiner-*.int8.onnx assets/kws/joiner.onnx
cp E:/cc10-build/models/kws/tokens.txt assets/kws/tokens.txt
cp wake.wav assets/wake.wav
# Porcupine 模型 + 内置英文唤醒词（Hey Google）
cp "$PV/porcupine_params.pv" assets/pv/porcupine_params.pv
cp "$PV/hey_google.ppn" assets/pv/hey_google.ppn

echo "[1] javac"
"$JAVA_HOME/bin/javac.exe" -encoding UTF-8 -source 8 -target 8 -bootclasspath "$AJ" -classpath "$CP;$PVCLS" -d build/classes src/com/cc10/xiaozhi/*.java src/ai/picovoice/porcupine/*.java

echo "[2] d8"
"$JAVA_HOME/bin/java.exe" -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 --release --min-api 21 --lib "$AJ" --output build/dex $(find build/classes -name '*.class') "$SHERPA" "$KOTLIN" "$ANNOT" "$PVCLS"

echo "[3] aapt2 link"
"$BT/aapt2.exe" link -o build/base.apk -I "$AJ" --manifest AndroidManifest.xml -A assets --auto-add-overlay

echo "[4] add dex + native libs"
python -c "
import zipfile, glob, os, sys
for p in ('$XZOPUS', '$SYSOPUS'):
    if not os.path.exists(p):
        sys.exit('missing native lib: ' + p)
z = zipfile.ZipFile('build/base.apk', 'a')
for d in sorted(glob.glob('build/dex/classes*.dex')):
    z.write(d, os.path.basename(d))
for so in glob.glob('E:/cc10-build/sherpa-lib/jni/armeabi-v7a/*.so'):
    z.write(so, 'lib/armeabi-v7a/' + os.path.basename(so))
z.write('$XZOPUS', 'lib/armeabi-v7a/libxzopus.so')
z.write('$SYSOPUS', 'lib/armeabi-v7a/libopus.so')
z.write('$PV/libpv_porcupine.so', 'lib/armeabi-v7a/libpv_porcupine.so')
z.close()
print('dex + libs added')
"

echo "[5] zipalign"
"$BT/zipalign.exe" -f -p 4 build/base.apk build/aligned.apk

echo "[6] keystore"
if [ ! -f debug.keystore ]; then
  cp /e/cc10-build/app/debug.keystore debug.keystore 2>/dev/null || \
"$JAVA_HOME/bin/keytool.exe" -genkeypair -keystore debug.keystore -alias debug -keyalg RSA -keysize 2048 -validity 10000 -storepass android -keypass android -dname "CN=CC10,O=CC10,C=CN"
fi

echo "[7] sign"
"$JAVA_HOME/bin/java.exe" -jar "$BT/lib/apksigner.jar" sign --ks debug.keystore --ks-pass pass:android --key-pass pass:android --out build/lite.apk build/aligned.apk
echo "DONE"
ls -la build/lite.apk
