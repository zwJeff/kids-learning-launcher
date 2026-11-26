#!/bin/bash
# ============================================================
#  星星闯关 · 平板横版 APK 构建脚本
#  纯命令行：aapt2 -> javac -> d8 -> zipalign -> apksigner
#  不需要 Android Studio / Gradle / 任何第三方依赖
#  前置：先在项目根目录执行  ./.toolchain/setup.sh
# ============================================================
set -e
ROOT="$(cd "$(dirname "$0")" && pwd)"
TC="$(cd "$ROOT/../.toolchain" && pwd)"
JAVA_HOME="$TC/jdk/Contents/Home"
SDK="$TC/sdk"
BT="$SDK/build-tools/34.0.0"
ANDROID_JAR="$SDK/platforms/android-34/android.jar"
AAPT2="$BT/aapt2"; D8="$BT/d8"; ZIPALIGN="$BT/zipalign"; APKSIGNER="$BT/apksigner"
export JAVA_HOME PATH="$JAVA_HOME/bin:$PATH"
OUT="$ROOT/build"
KS="$ROOT/debug.keystore"          # 放在 build/ 之外，重建时保持同一证书，才能覆盖安装
APK="$ROOT/../星星闯关-平板版-v1.4.apk"

for f in "$AAPT2" "$D8" "$ZIPALIGN" "$APKSIGNER" "$ANDROID_JAR"; do
  [ -e "$f" ] || { echo "缺少工具：$f  —— 请先运行 ./.toolchain/setup.sh"; exit 1; }
done

echo "[0/6] 清理输出目录"
rm -rf "$OUT"; mkdir -p "$OUT/compiled" "$OUT/classes" "$OUT/gen" "$OUT/dex"

echo "[1/6] aapt2 compile 资源"
"$AAPT2" compile --dir "$ROOT/res" -o "$OUT/compiled/"
FLATS=("$OUT"/compiled/*.flat)

echo "[2/6] aapt2 link 生成基础包（含 assets）"
"$AAPT2" link -o "$OUT/base.apk" \
  -I "$ANDROID_JAR" \
  --manifest "$ROOT/AndroidManifest.xml" \
  -A "$ROOT/assets" \
  --java "$OUT/gen" \
  --min-sdk-version 26 --target-sdk-version 34 \
  --version-code 5 --version-name "1.4.0" \
  --auto-add-overlay \
  "${FLATS[@]}"

echo "[3/6] javac 编译 MainActivity"
SRCS=()
while IFS= read -r -d '' f; do SRCS+=("$f"); done < <(find "$ROOT/java" -name '*.java' -print0)
"$JAVA_HOME/bin/javac" -source 8 -target 8 -encoding UTF-8 -Xlint:-options \
  -classpath "$ANDROID_JAR" -d "$OUT/classes" "${SRCS[@]}"

echo "[4/6] d8 转换 dex 并写入 APK"
"$JAVA_HOME/bin/jar" cf "$OUT/classes.jar" -C "$OUT/classes" .
"$D8" --lib "$ANDROID_JAR" --min-api 26 --output "$OUT/dex" "$OUT/classes.jar"
cp "$OUT/base.apk" "$OUT/unsigned.apk"
(cd "$OUT/dex" && zip -q "$OUT/unsigned.apk" classes.dex)
"$ZIPALIGN" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

echo "[5/6] 生成自签名证书"
if [ ! -f "$KS" ]; then
  "$JAVA_HOME/bin/keytool" -genkeypair \
    -keystore "$KS" -alias starquest \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass android -keypass android \
    -dname "CN=StarQuest, OU=Home, O=StarQuest, L=Shenzhen, ST=Guangdong, C=CN" >/dev/null 2>&1
fi
"$APKSIGNER" sign \
  --ks "$KS" --ks-key-alias starquest \
  --ks-pass pass:android --key-pass pass:android \
  --v1-signing-enabled true --v2-signing-enabled true \
  --out "$APK" "$OUT/aligned.apk"

echo "[6/6] 校验签名与包内容"
"$APKSIGNER" verify --verbose "$APK" | head -8
echo "--- 关键文件 ---"
unzip -l "$APK" | grep -E 'classes.dex|AndroidManifest.xml|resources.arsc|assets/index.html|voice/.*\.m4a' | head -20
echo "--- 语音资源数量: $(unzip -l "$APK" | grep -c 'assets/voice/.*\.m4a') ---"
echo "APK READY: $APK"
ls -lh "$APK"
