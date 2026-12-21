#!/bin/bash
# =============================================================================
# build.sh —— 车机「开机自启」APK 构建脚本
#
# 无 Android Studio 时的手工构建链路：
#   编译器 → ecj.jar（Eclipse 编译器，可在 JRE 上跑）
#   打包   → aapt2 + d8（build-tools r34）
#   签名   → 本分享版跳过，输出未签名 APK，接收方自行签名
#
# 路径均可用环境变量覆盖：
#   W     工程根目录（默认 = 本脚本所在目录的上一级）
#   BT    Android build-tools 目录
#   AJAR  目标 API 的 android.jar
#   JAVA  JRE / JDK 的 java 可执行文件
# =============================================================================
set -e

W=${W:-"$(cd "$(dirname "$0")/.." && pwd)"}
APP=$W/app_clean
BT=${BT:-"$W/buildtools/bt/android-14"}
AJAR=${AJAR:-"$W/buildtools/plat/android-9/android.jar"}
JAVA=${JAVA:-java}

OUT=$APP/out
rm -rf "$OUT"
mkdir -p "$OUT/classes" "$OUT/dex"

echo "==> 1/7 aapt2 compile (res -> res.zip)"
"$BT/aapt2.exe" compile --dir "$APP/res" -o "$OUT/res.zip"

echo "==> 2/7 aapt2 link (manifest + res -> base.apk)"
"$BT/aapt2.exe" link -o "$OUT/base.apk" \
  -I "$AJAR" \
  --manifest "$APP/AndroidManifest.xml" \
  --min-sdk-version 21 \
  --target-sdk-version 28 \
  --version-code 3 \
  --version-name "2.1-通用版-20261221" \
  "$OUT/res.zip"

echo "==> 3/7 ecj 编译 java"
"$JAVA" -jar "$W/buildtools/ecj.jar" -source 1.8 -target 1.8 \
  -bootclasspath "$AJAR" \
  -encoding UTF-8 \
  -nowarn \
  -d "$OUT/classes" \
  $(find "$APP/src" -name "*.java")

echo "==> 4/7 d8 转 dex"
find "$OUT/classes" -name "*.class" > "$OUT/classes.txt"
"$JAVA" -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 \
  --lib "$AJAR" \
  --min-api 21 \
  --output "$OUT/dex" \
  $(cat "$OUT/classes.txt")

echo "==> 5/7 把 classes.dex 塞进 APK"
python - "$OUT/base.apk" "$OUT/dex/classes.dex" "$OUT/unsigned.apk" <<'PY'
import sys, zipfile, shutil
base, dex, out = sys.argv[1], sys.argv[2], sys.argv[3]
shutil.copyfile(base, out)
with zipfile.ZipFile(out, 'a', zipfile.ZIP_DEFLATED) as z:
    z.write(dex, 'classes.dex')
print('    added classes.dex')
PY

echo "==> 6/7 zipalign"
"$BT/zipalign.exe" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

echo "==> 7/7 跳过签名（分享版：输出未签名 APK，接收方自行签名）"
cp "$OUT/aligned.apk" "$OUT/autostart-unsigned.apk"

echo
echo "==> 确认未签名"
"$JAVA" -jar "$BT/lib/apksigner.jar" verify "$OUT/autostart-unsigned.apk" 2>&1 | head -2 || true

echo
ls -lh "$OUT/autostart-unsigned.apk"
