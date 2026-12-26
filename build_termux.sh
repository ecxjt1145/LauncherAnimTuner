#!/data/data/com.termux/files/usr/bin/bash
# 在 Termux 上不使用 Gradle 直接构建 Xposed 模块 APK。
# 依赖：javac / d8 / aapt2 / zipalign / apksigner / keytool
set -e
HERE="$(cd "$(dirname "$0")" && pwd)"
PROJ="$HERE"
WORK="$PROJ/.build"
OUT="$PROJ/out"
KS="$PROJ/keystore.jks"
KS_PASS="launcheranim"

SDK="${ANDROID_JAR:-}"
if [ -z "$SDK" ]; then
  for p in \
    "$HOME/android-sdk/platforms/android-35/android.jar" \
    "$HOME/android-sdk/platforms/android-34/android.jar" \
    "$HOME/android-sdk/platforms/android-37.0/android.jar" \
    "/data/data/com.termux/files/usr/var/lib/proot-distro/containers/archlinuxarm/rootfs/root/work/deps/androidsdk/android-34/android.jar"; do
    if [ -f "$p" ]; then SDK="$p"; break; fi
  done
fi
if [ -z "$SDK" ] || [ ! -f "$SDK" ]; then
  echo "[!] 找不到 android.jar，请设置 ANDROID_JAR=/path/to/android.jar"
  exit 1
fi

API="${XPOSED_API_JAR:-$HOME/xposed-build/libs/api-82.jar}"
if [ ! -f "$API" ]; then
  echo "[!] 找不到 Xposed API 82 jar，请设置 XPOSED_API_JAR=/path/to/api-82.jar"
  exit 1
fi

rm -rf "$WORK"
mkdir -p "$WORK/classes" "$WORK/dex" "$OUT"

echo "[1/6] 编译 Java 源码"
javac -encoding UTF-8 -source 11 -target 11 \
  -classpath "$SDK:$API" \
  -d "$WORK/classes" \
  $(find "$PROJ/app/src/main/java" -name '*.java')

echo "[2/6] d8 生成 classes.dex"
d8 --lib "$SDK" --min-api 26 --output "$WORK/dex" \
  $(find "$WORK/classes" -name '*.class')

echo "[3/6] aapt2 编译资源"
aapt2 compile --dir "$PROJ/app/src/main/res" -o "$WORK/res.zip"
aapt2 link -o "$WORK/base.apk" \
  -I "$SDK" \
  --manifest "$PROJ/app/src/main/AndroidManifest.xml" \
  -A "$PROJ/app/src/main/assets" \
  --min-sdk-version 26 \
  --target-sdk-version 35 \
  "$WORK/res.zip"

echo "[4/6] 合并 classes.dex"
python3 - "$WORK/base.apk" "$WORK/dex/classes.dex" <<'PY'
import sys, zipfile, shutil
apk, dex = sys.argv[1], sys.argv[2]
tmp = apk + '.tmp'
with zipfile.ZipFile(apk, 'r') as zin, zipfile.ZipFile(tmp, 'w', zipfile.ZIP_DEFLATED) as zout:
    for item in zin.infolist():
        zout.writestr(item, zin.read(item.filename))
    zout.write(dex, 'classes.dex')
shutil.move(tmp, apk)
PY

echo "[5/6] zipalign"
zipalign -f -p 4 "$WORK/base.apk" "$WORK/aligned.apk"

echo "[6/6] 签名"
if [ ! -f "$KS" ]; then
  keytool -genkeypair -keystore "$KS" -alias launcheranim \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass "$KS_PASS" -keypass "$KS_PASS" \
    -dname "CN=Launcher Anim Tuner, O=local, C=CN" >/dev/null 2>&1
  echo "    生成调试密钥: $KS"
fi
apksigner sign \
  --ks "$KS" --ks-pass "pass:$KS_PASS" --key-pass "pass:$KS_PASS" \
  --out "$OUT/LauncherAnimTuner.apk" \
  "$WORK/aligned.apk"

rm -rf "$WORK"
echo
echo "完成: $OUT/LauncherAnimTuner.apk"
sha256sum "$OUT/LauncherAnimTuner.apk"
