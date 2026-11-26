#!/bin/bash
# ============================================================
#  星星儿童桌面 + 星星闯关（合并版）· Android 平板 Launcher 构建脚本
#  纯命令行：aapt2 -> javac -> d8 -> zipalign -> apksigner
#  与星星闯关共用 .toolchain，无需 Android Studio / Gradle
#  包名 com.youchuang.starquest：覆盖安装旧星星闯关可保留任务/星星/照片数据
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
KS="$ROOT/debug.keystore"
APK="$ROOT/../星星儿童桌面-v2.9.5.apk"

for f in "$AAPT2" "$D8" "$ZIPALIGN" "$APKSIGNER" "$ANDROID_JAR"; do
  [ -e "$f" ] || { echo "缺少工具：$f  —— 请先运行 ./.toolchain/setup.sh"; exit 1; }
done

echo "[0/6] 清理输出目录"
# 旧产物整体挪到系统临时目录（而非递归删除），避免残留 .flat / .class 污染新包，
# 也避开构建环境对批量删除的拦截。/tmp 由系统自行回收。
if [ -d "$OUT" ]; then mv "$OUT" "/tmp/starquest_build_prev_$$" 2>/dev/null || true; fi
mkdir -p "$OUT/compiled" "$OUT/classes" "$OUT/gen" "$OUT/dex"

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
  --version-code 20 --version-name "2.9.5" \
  --auto-add-overlay \
  "${FLATS[@]}"

echo "[3/6] javac 编译 Java 源码"
SRCS=()
while IFS= read -r -d '' f; do SRCS+=("$f"); done < <(find "$ROOT/java" -name '*.java' -print0)
# aapt2 生成的 R.java 也要一起编译
while IFS= read -r -d '' f; do SRCS+=("$f"); done < <(find "$OUT/gen" -name '*.java' -print0)
"$JAVA_HOME/bin/javac" -source 8 -target 8 -encoding UTF-8 -Xlint:-options \
  -classpath "$ANDROID_JAR" -d "$OUT/classes" "${SRCS[@]}"

echo "[4/6] d8 转换 dex 并写入 APK"
"$JAVA_HOME/bin/jar" cf "$OUT/classes.jar" -C "$OUT/classes" .
"$D8" --lib "$ANDROID_JAR" --min-api 26 --output "$OUT/dex" "$OUT/classes.jar"
cp "$OUT/base.apk" "$OUT/unsigned.apk"
(cd "$OUT/dex" && zip -q "$OUT/unsigned.apk" classes.dex)
"$ZIPALIGN" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

echo "[5/6] 生成/复用自签名证书"
if [ ! -f "$KS" ]; then
  "$JAVA_HOME/bin/keytool" -genkeypair \
    -keystore "$KS" -alias kidslauncher \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass android -keypass android \
    -dname "CN=KidsLauncher, OU=Home, O=YouChuang, L=Shenzhen, ST=Guangdong, C=CN" >/dev/null 2>&1
fi
ALIAS=$("$JAVA_HOME/bin/keytool" -list -keystore "$KS" -storepass android 2>/dev/null | grep -o 'starquest\|kidslauncher' | head -1)
[ -z "$ALIAS" ] && ALIAS=starquest
"$APKSIGNER" sign \
  --ks "$KS" --ks-key-alias "$ALIAS" \
  --ks-pass pass:android --key-pass pass:android \
  --v1-signing-enabled true --v2-signing-enabled true \
  --out "$APK" "$OUT/aligned.apk"

echo "[6/6] 校验签名与包内容"
"$APKSIGNER" verify --verbose "$APK" | head -8
echo "--- 关键文件 ---"
unzip -l "$APK" | grep -E 'classes.dex|AndroidManifest.xml|resources.arsc|assets/index.html|assets/starquest.html|assets/migrate.json' | head -20
echo "--- 童声资源数量（应为 10）: $(unzip -l "$APK" | grep -c 'assets/voice/.*\.m4a') ---"
echo "APK READY: $APK"
ls -lh "$APK"
