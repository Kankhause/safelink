#!/usr/bin/env bash
# ---------------------------------------------------------------------------
# SafeLink APK 构建脚本（无 Gradle，proot Ubuntu / 本机 Android 环境）
#
# 用法:  ./build.sh              在 /root/workspace/safelink 下构建
#        ./build.sh --clean      先清理中间产物再构建
#        ./build.sh --verify     构建后额外执行 apksigner verify --print-certs
#
# 输入:  app/AndroidManifest.xml, app/src/**/*.java, app/res/**(可选)
# 输出:  out/safelink.apk, out/safelink.apk.sha256
#
# 链路:  aapt2 compile res -> aapt2 link(+生成 R.java) -> javac(Java 8)
#        -> d8(min-api 24) -> classes.dex 并入 APK 根目录 -> zipalign -p 4
#        -> apksigner sign -> apksigner verify
# 可用环境变量覆盖:
#        APP_DIR / OUT_DIR / APK_NAME / ANDROID_JAR / D8_JAR / KEYSTORE /
#        KSTOREPASS / KEYPASS / KS_ALIAS / MIN_API
# ---------------------------------------------------------------------------
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APP="${APP_DIR:-$ROOT/app}"
TOOLCHAIN="$ROOT/toolchain"
OUT="${OUT_DIR:-$ROOT/out}"
BUILD="$TOOLCHAIN/build"
MANIFEST="$APP/AndroidManifest.xml"
SRC="$APP/src"
RES="$APP/res"

ANDROID_JAR="${ANDROID_JAR:-$TOOLCHAIN/android.jar}"
D8_JAR="${D8_JAR:-$TOOLCHAIN/d8.jar}"
KEYSTORE="${KEYSTORE:-$TOOLCHAIN/debug.keystore}"
KS_ALIAS="${KS_ALIAS:-safelink}"
KSTOREPASS="${KSTOREPASS:-safelink123}"
KEYPASS="${KEYPASS:-safelink123}"
APK_NAME="${APK_NAME:-safelink.apk}"
MIN_API="${MIN_API:-24}"
JAVA_SOURCE="${JAVA_SOURCE:-8}"
JAVA_TARGET="${JAVA_TARGET:-8}"

AAPT2="${AAPT2:-/usr/bin/aapt2}"
ZIPALIGN="${ZIPALIGN:-/usr/bin/zipalign}"
APKSIGNER="${APKSIGNER:-/usr/bin/apksigner}"

DO_CLEAN=0
DO_VERIFY=0
for arg in "$@"; do
  case "$arg" in
    --clean) DO_CLEAN=1 ;;
    --verify) DO_VERIFY=1 ;;
    -h|--help) sed -n '2,24p' "$0"; exit 0 ;;
    *) echo "未知参数: $arg (可用: --clean --verify)" >&2; exit 2 ;;
  esac
done

step() { printf '\n\033[1;34m==> %s\033[0m\n' "$*"; }
die()  { printf '\n\033[1;31m[BUILD FAILED] %s\033[0m\n' "$*" >&2; exit 1; }
need_file() { [ -f "$1" ] || die "缺少文件: $1"; }
need_cmd()  { command -v "$1" >/dev/null 2>&1 || die "缺少命令: $1"; }

trap 'die "脚本在第 $LINENO 行失败，见上方报错"' ERR

# ------------------------------ 0. 环境检查 --------------------------------
step "检查构建环境"
need_cmd java; need_cmd javac; need_cmd python3
need_cmd keytool
[ -x "$AAPT2" ]     || die "缺少 aapt2: $AAPT2"
[ -x "$ZIPALIGN" ]  || die "缺少 zipalign: $ZIPALIGN"
[ -x "$APKSIGNER" ] || die "缺少 apksigner: $APKSIGNER"
[ -f "$ANDROID_JAR" ] || die "缺少 android.jar: $ANDROID_JAR"
[ -f "$D8_JAR" ]      || die "缺少 d8.jar: $D8_JAR"
[ -f "$KEYSTORE" ]    || die "缺少 keystore: $KEYSTORE"
[ -f "$MANIFEST" ]    || die "缺少 AndroidManifest.xml: $MANIFEST"
[ -d "$SRC" ]         || die "缺少 Java 源码目录: $SRC"
if ! unzip -l "$ANDROID_JAR" 2>/dev/null | grep 'android/app/Activity.class' >/dev/null; then
  die "android.jar 不可用（没有 android/app/Activity.class）: $ANDROID_JAR"
fi
JAVA_VER="$(java -version 2>&1 | head -1 || true)"
D8_VER="$(java -cp "$D8_JAR" com.android.tools.r8.D8 --version 2>/dev/null | head -1 || true)"
AAPT2_VER="$($AAPT2 version 2>&1 | head -1 || true)"
APKSIGNER_VER="$($APKSIGNER --version 2>&1 | head -1 || true)"
echo "java      : $JAVA_VER"
echo "d8        : $D8_VER"
echo "aapt2     : $AAPT2_VER"
echo "apksigner : $APKSIGNER_VER"
echo "android.jar: $ANDROID_JAR"

# ------------------------------ 1. 清理 ------------------------------------
if [ "$DO_CLEAN" -eq 1 ]; then
  step "清理"
  rm -rf "$BUILD"
fi
mkdir -p "$OUT" "$BUILD/gen" "$BUILD/classes" "$BUILD/dex" "$BUILD/res"

# ------------------------------ 2. 资源编译 --------------------------------
RES_ARGS=()
HAS_RES=0
if [ -d "$RES" ] && find "$RES" -mindepth 1 -print -quit 2>/dev/null | grep -q .; then
  HAS_RES=1
  step "aapt2 compile: app/res -> toolchain/build/res/*.flat"
  rm -f "$TOOLCHAIN/build/res.zip"
  "$AAPT2" compile --dir "$RES" -o "$TOOLCHAIN/build/res.zip" \
    || die "aapt2 compile 失败（检查 app/res 下的 xml/图片）"
  RES_ARGS=(-R "$TOOLCHAIN/build/res.zip" --auto-add-overlay)
  echo "资源条目: $(unzip -l "$TOOLCHAIN/build/res.zip" | tail -1 | awk '{print $2}')"
else
  echo "[info] app/res 不存在或为空，跳过资源编译/链接（无 R.java）"
fi

# ------------------------------ 3. aapt2 link ------------------------------
# link 先生成基础 APK 并（有资源时）生成 R.java，供 javac 使用。
step "aapt2 link: 生成 base.apk"
AAPT2_LINK=("$AAPT2" link -o "$BUILD/base.apk" -I "$ANDROID_JAR" \
            --manifest "$MANIFEST" --java "$BUILD/gen")
if [ "$HAS_RES" -eq 1 ]; then
  AAPT2_LINK+=("${RES_ARGS[@]}")
fi
"${AAPT2_LINK[@]}" || die "aapt2 link 失败（检查 Manifest 包名/资源引用）"
if [ -d "$BUILD/gen" ]; then
  echo "生成的 R.java: $(find "$BUILD/gen" -name 'R.java' | wc -l) 个"
fi

# ------------------------------ 4. javac -----------------------------------
step "javac (source/target $JAVA_SOURCE) -> class 文件"
mapfile -t JAVA_FILES < <(find "$SRC" -name '*.java' -type f | sort)
GEN_FILES=()
while IFS= read -r f; do GEN_FILES+=("$f"); done < <(find "$BUILD/gen" -name '*.java' -type f 2>/dev/null | sort)
[ "${#JAVA_FILES[@]}" -gt 0 ] || die "app/src 下没有 .java 文件"
echo "源码: ${#JAVA_FILES[@]} 个 Java + ${#GEN_FILES[@]} 个生成的 R.java"
rm -rf "$BUILD/classes"; mkdir -p "$BUILD/classes"
javac -source "$JAVA_SOURCE" -target "$JAVA_TARGET" \
      -bootclasspath "$ANDROID_JAR" -classpath "$ANDROID_JAR" \
      -encoding UTF-8 -Xlint:-options \
      -d "$BUILD/classes" \
      "${JAVA_FILES[@]}" "${GEN_FILES[@]}" \
  || die "javac 编译失败"

# ------------------------------ 5. d8 --------------------------------------
step "d8 --min-api $MIN_API: class -> classes.dex"
# 注意: 本机 d8 8.2.2 对「目录输入」会报 Unsupported source file type，
# 因此先把 class 文件打成 jar 再喂给 d8（已验证稳定）。
need_cmd jar
rm -rf "$BUILD/dex"; mkdir -p "$BUILD/dex"
rm -f "$BUILD/classes.jar"
jar cf "$BUILD/classes.jar" -C "$BUILD/classes" . \
  || die "打包 classes.jar 失败"
java -cp "$D8_JAR" com.android.tools.r8.D8 \
     --min-api "$MIN_API" --lib "$ANDROID_JAR" \
     --output "$BUILD/dex" "$BUILD/classes.jar" \
  || die "d8 失败"
[ -f "$BUILD/dex/classes.dex" ] || die "d8 未生成 classes.dex"
echo "classes.dex: $(du -h "$BUILD/dex/classes.dex" | cut -f1)"

# --------------------- 6. classes.dex 并入 APK 根目录 ----------------------
step "把 classes.dex 加入 base.apk 根目录（stored，不压缩）"
cp "$BUILD/base.apk" "$BUILD/unaligned.apk"
python3 - "$BUILD/unaligned.apk" "$BUILD/dex/classes.dex" <<'PY' \
  || die "向 APK 写入 classes.dex 失败"
import sys, zipfile, os
apk, dex = sys.argv[1], sys.argv[2]
data = open(dex, 'rb').read()
# 以 stored(不压缩) 方式追加 classes.dex，这是 Android 运行时推荐/兼容的布局
with zipfile.ZipFile(apk, 'a', zipfile.ZIP_STORED) as z:
    z.writestr('classes.dex', data, compress_type=zipfile.ZIP_STORED)
print('classes.dex 已写入 APK 根目录 (%d bytes)' % len(data))
PY
if command -v unzip >/dev/null 2>&1; then
  unzip -l "$BUILD/unaligned.apk" | grep ' classes.dex$' >/dev/null || die "APK 中找不到 classes.dex"
fi

# ------------------------------ 7. zipalign --------------------------------
step "zipalign -p 4"
rm -f "$BUILD/aligned.apk"
"$ZIPALIGN" -p -f 4 "$BUILD/unaligned.apk" "$BUILD/aligned.apk" \
  || die "zipalign 失败"

# ------------------------------ 8. 签名 ------------------------------------
step "apksigner sign -> out/$APK_NAME"
mkdir -p "$OUT"
rm -f "$OUT/$APK_NAME" "$OUT/$APK_NAME.sha256" "$OUT/$APK_NAME.idsig"
"$APKSIGNER" sign \
  --ks "$KEYSTORE" --ks-key-alias "$KS_ALIAS" \
  --ks-pass "pass:$KSTOREPASS" --key-pass "pass:$KEYPASS" \
  --out "$OUT/$APK_NAME" "$BUILD/aligned.apk" \
  || die "apksigner 签名失败"

# ------------------------------ 9. 校验 + 摘要 -----------------------------
step "apksigner verify --print-certs"
"$APKSIGNER" verify --print-certs "$OUT/$APK_NAME" \
  || die "apksigner verify 失败"
if [ "$DO_VERIFY" -eq 1 ]; then
  "$APKSIGNER" verify --verbose --print-certs "$OUT/$APK_NAME"
fi
( cd "$OUT" && sha256sum "$APK_NAME" > "$APK_NAME.sha256" )
(
  cd "$OUT"
  unzip -l "$APK_NAME" | sed -n '1,20p'
)

trap - ERR
printf '\n\033[1;32m[BUILD OK]\033[0m %s\n' "$OUT/$APK_NAME"
printf 'sha256 : '; cat "$OUT/$APK_NAME.sha256"
printf 'size   : '; du -h "$OUT/$APK_NAME" | cut -f1
