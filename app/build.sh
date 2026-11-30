#!/usr/bin/env bash
set -e
cd /e/cc10-build/app
export JAVA_HOME="E:/cc10-build/jdk-17.0.21.1+2"
export PATH="$JAVA_HOME/bin:$PATH"
BT="E:/cc10-build/bt/android-10"
AJ="E:/cc10-build/plat/android-8.1.0/android.jar"
rm -rf build
mkdir -p build/classes build/dex
echo "[1] javac"
"$JAVA_HOME/bin/javac.exe" -encoding UTF-8 -source 8 -target 8 -bootclasspath "$AJ" -classpath "$AJ" -d build/classes src/com/cc10/assistant/*.java
echo "[2] d8"
"$JAVA_HOME/bin/java.exe" -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 --release --lib "$AJ" --output build/dex $(find build/classes -name '*.class')
echo "[3] aapt2 link"
"$BT/aapt2.exe" link -o build/base.apk -I "$AJ" --manifest AndroidManifest.xml --auto-add-overlay
echo "[4] add dex"
python -c "import zipfile; z=zipfile.ZipFile('build/base.apk','a'); z.write('build/dex/classes.dex','classes.dex'); z.close(); print('dex added')"
echo "[5] zipalign"
"$BT/zipalign.exe" -f 4 build/base.apk build/aligned.apk
echo "[6] keystore"
if [ ! -f debug.keystore ]; then
"$JAVA_HOME/bin/keytool.exe" -genkeypair -keystore debug.keystore -alias debug -keyalg RSA -keysize 2048 -validity 10000 -storepass android -keypass android -dname "CN=CC10,O=CC10,C=CN"
fi
echo "[7] sign"
"$JAVA_HOME/bin/java.exe" -jar "$BT/lib/apksigner.jar" sign --ks debug.keystore --ks-pass pass:android --key-pass pass:android --out build/assistant.apk build/aligned.apk
echo "DONE"
ls -la build/assistant.apk