#!/usr/bin/env bash
# Gstar录屏 —— 手工构建（aapt2 + javac + d8 + zipalign + apksigner）
# 不依赖 Gradle / Android Studio / Termux，只需 Android SDK + JDK。
set -euo pipefail

PROJ="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/opt/android-sdk}}"
BT="$SDK/build-tools/35.0.0"
JAR="$SDK/platforms/android-35/android.jar"
SRC="$PROJ/app/src/main"
OUT="$PROJ/build/manual"
KS="$PROJ/debug.keystore"
ZX="$PROJ/app/libs/zxing-core-3.5.3.jar"
ZX_URL="https://maven.aliyun.com/repository/public/com/google/zxing/core/3.5.3/core-3.5.3.jar"
FINAL="${1:-$PROJ/../Gstar录屏_v2.2.0_通用版.apk}"
ABI="${2:-}"

for f in "$BT/aapt2" "$BT/d8" "$BT/zipalign" "$BT/apksigner" "$JAR"; do
    [ -e "$f" ] || { echo "缺少: $f"; exit 1; }
done

if [ ! -f "$ZX" ]; then
    echo "[依赖] 下载二维码库 ZXing core 3.5.3"
    mkdir -p "$PROJ/app/libs"
    curl -sSL --max-time 180 -o "$ZX" "$ZX_URL"
fi

rm -rf "$OUT"
mkdir -p "$OUT/compiled" "$OUT/gen" "$OUT/classes" "$OUT/dex" "$OUT/apk" "$OUT/zx"

# ZXing jar 内含 module-info / META-INF，只保留 com/google/zxing 供 d8 使用
(cd "$OUT/zx" && jar xf "$ZX" com)
jar cf "$OUT/zxing-clean.jar" -C "$OUT/zx" .
ZX_CLEAN="$OUT/zxing-clean.jar"

echo "[1/7] 编译资源"
"$BT/aapt2" compile --dir "$SRC/res" -o "$OUT/compiled/res.zip"

echo "[2/7] 链接资源与 Manifest"
"$BT/aapt2" link \
    -o "$OUT/apk/base.apk" \
    -I "$JAR" \
    --manifest "$SRC/AndroidManifest.xml" \
    -R "$OUT/compiled/res.zip" \
    --java "$OUT/gen" \
    --auto-add-overlay \
    --min-sdk-version 26 \
    --target-sdk-version 35 \
    --version-code 9 \
    --version-name 2.2.0

echo "[3/7] 编译 Java 源码"
find "$OUT/gen" "$SRC/java" -name '*.java' > "$OUT/sources.txt"
javac -source 8 -target 8 -encoding UTF-8 \
    -bootclasspath "$JAR" -cp "$JAR:$ZX_CLEAN" \
    -d "$OUT/classes" @"$OUT/sources.txt" 2>&1 | grep -v '^Note:' || true
[ -f "$OUT/classes/com/gstar/recorder/DouyinApi.class" ] || { echo "javac 失败"; exit 1; }

echo "[4/7] 转换为 DEX"
jar cf "$OUT/classes.jar" -C "$OUT/classes" .
"$BT/d8" --lib "$JAR" --min-api 26 --output "$OUT/dex" "$OUT/classes.jar" "$ZX_CLEAN"
(cd "$OUT/dex" && zip -q "$OUT/apk/base.apk" classes.dex)

# 按目标架构放入 ELF 标记库：纯 Java 应用本无 so，这里用 2KB 的占位库
# 让 PackageManager 能按 ABI 识别/校验（arm64-v8a / x86），不参与任何实际逻辑。
if [ -n "$ABI" ]; then
    SO="$PROJ/app/abi/$ABI/libgstar.so"
    [ -f "$SO" ] || { echo "缺少架构标记库: $SO"; exit 1; }
    mkdir -p "$OUT/apk/lib/$ABI"
    cp "$SO" "$OUT/apk/lib/$ABI/libgstar.so"
    (cd "$OUT/apk" && zip -q -0 base.apk "lib/$ABI/libgstar.so")
    echo "      架构标记: $ABI"
fi

echo "[5/7] 对齐"
"$BT/zipalign" -f -p 4 "$OUT/apk/base.apk" "$OUT/apk/aligned.apk"

echo "[6/7] 生成签名并打包"
if [ ! -f "$KS" ]; then
    keytool -genkeypair -keystore "$KS" -alias gstar \
        -keyalg RSA -keysize 2048 -validity 10950 \
        -storepass android -keypass android \
        -dname "CN=Gstar Recorder, OU=Gstar, O=Gstar, L=Shenzhen, ST=Guangdong, C=CN" \
        >/dev/null 2>&1
fi
"$BT/apksigner" sign \
    --ks "$KS" --ks-pass pass:android --key-pass pass:android \
    --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true \
    --out "$FINAL" "$OUT/apk/aligned.apk"

echo "[7/7] 校验"
"$BT/apksigner" verify --verbose "$FINAL" | head -8
echo
echo "APK 已生成: $FINAL"
ls -lh "$FINAL"
sha256sum "$FINAL"
