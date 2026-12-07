#!/usr/bin/env bash
# =============================================================================
# build.sh -- 在 Linux / GitHub Actions 上构建本模块
#
#   用法: bash build.sh [versionCode] [versionName]
#   例:   bash build.sh 10005 1.0.5
#
# 依赖: JDK 17 + Android SDK (platforms/android-34, build-tools/34.0.0)
# =============================================================================
set -euo pipefail

# 出错时打印行号，方便在 CI 日志里定位
trap 'echo "::error::build.sh failed at line $LINENO (exit $?)"' ERR

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJ="$ROOT/FanRpmConsole"
SRC="$PROJ/app/src/main"
OUT="$ROOT/work/build"

VERSION_CODE="${1:-1}"
VERSION_NAME="${2:-1.0.0}"
APK_NAME="iqoo-fan-rpm-v${VERSION_NAME}.apk"

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
[ -z "$SDK" ] && { echo "::error::ANDROID_HOME / ANDROID_SDK_ROOT 未设置"; exit 1; }
BT="$SDK/build-tools/34.0.0"
PLATFORM="$SDK/platforms/android-34/android.jar"
XPOSED_JAR="$ROOT/work/tools/api-82.jar"
KEYSTORE="$ROOT/keystore/fanrpm.jks"

echo "==> 环境"
echo "    SDK      = $SDK"
echo "    JAVA     = $(command -v java || echo MISSING)"
java -version 2>&1 | head -1 | sed 's/^/             /'
echo "    aapt2    = $(command -v "$BT/aapt2" || echo MISSING)"

[ -x "$BT/aapt2" ]   || { echo "::error::缺少 aapt2: $BT"; exit 1; }
[ -f "$PLATFORM" ]   || { echo "::error::缺少 android.jar: $PLATFORM"; exit 1; }
[ -f "$KEYSTORE" ]   || { echo "::error::缺少 keystore: $KEYSTORE"; exit 1; }

if [ ! -f "$XPOSED_JAR" ]; then
  echo "==> 下载 Xposed API 82"
  mkdir -p "$(dirname "$XPOSED_JAR")"
  curl -fsSL -o "$XPOSED_JAR" \
    https://api.xposed.info/de/robv/android/xposed/api/82/api-82.jar
fi

rm -rf "$OUT"
mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/dex" "$OUT/assets"

echo "==> 版本: versionName=$VERSION_NAME  versionCode=$VERSION_CODE"

echo "==> 1/7 aapt2 compile"
"$BT/aapt2" compile --dir "$SRC/res" -o "$OUT/res.zip"

echo "==> 2/7 aapt2 link"
"$BT/aapt2" link \
  -o "$OUT/base.apk" \
  -I "$PLATFORM" \
  --manifest "$SRC/AndroidManifest.xml" \
  --java "$OUT/gen" \
  --min-sdk-version 29 \
  --target-sdk-version 34 \
  --version-code "$VERSION_CODE" \
  --version-name "$VERSION_NAME" \
  --auto-add-overlay \
  "$OUT/res.zip"

echo "==> 3/7 assets/xposed_init"
cp "$SRC/assets/xposed_init" "$OUT/assets/xposed_init"
(cd "$OUT" && zip -q base.apk assets/xposed_init)

echo "==> 4/7 javac"
find "$SRC/java" "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
echo "    sources: $(wc -l < "$OUT/sources.txt")"
javac -encoding UTF-8 -source 8 -target 8 \
  -bootclasspath "$PLATFORM" \
  -classpath "$XPOSED_JAR" \
  -d "$OUT/classes" \
  @"$OUT/sources.txt" 2>&1 | grep -v '^注:' || true

echo "==> 5/7 d8"
find "$OUT/classes" -name '*.class' > "$OUT/classes.txt"
echo "    classes: $(wc -l < "$OUT/classes.txt")"
"$BT/d8" --release --lib "$PLATFORM" --min-api 29 \
  --output "$OUT/dex" $(cat "$OUT/classes.txt")

echo "==> 6/7 合成 + zipalign"
cp "$OUT/base.apk" "$OUT/unsigned.apk"
cp "$OUT/dex/classes.dex" "$OUT/classes.dex"
(cd "$OUT" && zip -q unsigned.apk classes.dex)
"$BT/zipalign" -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

echo "==> 7/7 apksigner (v1 + v2)"
"$BT/apksigner" sign \
  --ks "$KEYSTORE" \
  --ks-pass pass:android \
  --key-pass pass:android \
  --ks-key-alias fanrpm \
  --min-sdk-version 29 \
  --v1-signing-enabled true \
  --v2-signing-enabled true \
  --out "$ROOT/$APK_NAME" \
  "$OUT/aligned.apk"

echo ""
echo "==> 产物"
ls -l "$ROOT/$APK_NAME"

if command -v unzip >/dev/null 2>&1; then
  echo ""
  echo "==> 结构校验"
  unzip -l "$ROOT/$APK_NAME" | awk 'NR>3 && $4!="" {printf "    %8s  %s\n", $1, $4}' | grep -v '^    *$' || true
fi

echo ""
echo "完成: $APK_NAME"
