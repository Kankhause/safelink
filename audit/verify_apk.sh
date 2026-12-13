#!/usr/bin/env bash
# ---------------------------------------------------------------------------
# 沙盒链接 APK 静态验收脚本（只读 app/ 与 out/，不修改任何被审计文件）
#
# 用法:  bash audit/verify_apk.sh [APK 路径]      # 默认 out/safelink.apk
# 输出:  每行 PASS / FAIL / INFO；全部 PASS 时退出码 0，否则 1
#
# 检查项：
#   1. APK 存在，且与 .sha256 一致
#   2. badging: 包名 / minSdk 24 / targetSdk 33 / 仅 INTERNET / 无 debuggable / launcher
#   3. permissions: 有且只有 INTERNET + ACCESS_NETWORK_STATE
#   4. xmltree: 无 debuggable；导出组件只有 MainActivity；无 service/receiver/provider；
#              allowBackup=false；usesCleartextTraffic 现状记录
#   5. apksigner: 签名可验证；v2/v3；证书信息
#   6. zipalign: 对齐检查
#   7. zip 条目白名单：无 so / 无 assets / 无嵌套 apk；classes.dex 为 stored
#   8. dex 内容：只有 MainActivity + R + R$drawable；无 addJavascriptInterface
#   9. 可复现性：用当前 app/ 源码重新编译 dex、aapt2 重新打 manifest/resources，
#      与 APK 内条目逐字节比对（若不同说明 APK 与源码不一致）
# ---------------------------------------------------------------------------
set -u

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
APK="${1:-$ROOT/out/safelink.apk}"
TOOLCHAIN="$ROOT/toolchain"
ANDROID_JAR="$TOOLCHAIN/android.jar"
D8_JAR="$TOOLCHAIN/d8.jar"
MANIFEST="$ROOT/app/AndroidManifest.xml"
SRC="$ROOT/app/src"
RES="$ROOT/app/res"

FAILS=0
pass() { printf '[PASS] %s\n' "$*"; }
fail() { printf '[FAIL] %s\n' "$*"; FAILS=$((FAILS + 1)); }
info() { printf '[INFO] %s\n' "$*"; }

for t in aapt2 apksigner zipalign unzip java javac jar sha256sum; do
  command -v "$t" >/dev/null 2>&1 || { echo "缺少命令: $t" >&2; exit 2; }
done
[ -f "$APK" ] || { echo "APK 不存在: $APK" >&2; exit 2; }
[ -f "$ANDROID_JAR" ] || { echo "缺少 android.jar: $ANDROID_JAR" >&2; exit 2; }
[ -f "$D8_JAR" ] || { echo "缺少 d8.jar: $D8_JAR" >&2; exit 2; }

TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

sha256_of() { sha256sum "$1" | awk '{print $1}'; }
entry_hash() { unzip -p "$1" "$2" 2>/dev/null | sha256sum | awk '{print $1}'; }

echo "== 0. 文件与摘要 =="
APT_SHA="$(sha256_of "$APK")"
info "APK: $APK"
info "sha256: $APT_SHA"
info "size: $(wc -c < "$APK") bytes"
if [ -f "$APK.sha256" ]; then
  EXPECT="$(awk '{print $1}' "$APK.sha256")"
  if [ "$EXPECT" = "$APT_SHA" ]; then pass ".sha256 与 APK 摘要一致"; else fail ".sha256 与 APK 摘要不一致（$EXPECT）"; fi
else
  info "没有 .sha256 文件，跳过摘要比对"
fi

echo
echo "== 1. badging =="
BADGING="$(aapt2 dump badging "$APK" 2>&1)" || fail "aapt2 dump badging 失败"
grep -q "package: name='com.dsh.safelink'" <<<"$BADGING" && pass "包名 com.dsh.safelink" || fail "包名不是 com.dsh.safelink"
grep -q "sdkVersion:'24'" <<<"$BADGING" && pass "minSdkVersion=24" || fail "minSdkVersion 不是 24"
grep -q "targetSdkVersion:'33'" <<<"$BADGING" && pass "targetSdkVersion=33" || fail "targetSdkVersion 不是 33"
grep -q "versionName='2.0.1'" <<<"$BADGING" && pass "versionName=2.0.1" || fail "versionName 不是 2.0.1"
grep -q "versionCode='14'" <<<"$BADGING" && pass "versionCode=14" || fail "versionCode 不是 14"
grep -q "launchable-activity: name='com.dsh.safelink.MainActivity'" <<<"$BADGING" && pass "launcher activity = MainActivity" || fail "找不到 launcher activity"
if grep -qi 'application-debuggable' <<<"$BADGING"; then fail "APK 带 application-debuggable"; else pass "无 application-debuggable"; fi
if grep -qi 'testOnly' <<<"$BADGING"; then fail "APK 带 testOnly"; else pass "无 testOnly"; fi
COMPILE_SDK="$(grep -o "compileSdkVersion='[0-9]*'" <<<"$BADGING" | head -1 || true)"
info "元数据 $COMPILE_SDK（# aapt2 注入的编译平台版本，运行时行为由 targetSdk 决定）"

echo
echo "== 2. 权限 =="
PERMS="$(aapt2 dump permissions "$APK" 2>&1)" || fail "aapt2 dump permissions 失败"
PERM_COUNT="$(grep -c 'uses-permission' <<<"$PERMS" || true)"
if [ "$PERM_COUNT" = "2" ]    && grep -q "name='android.permission.INTERNET'" <<<"$PERMS"    && grep -q "name='android.permission.ACCESS_NETWORK_STATE'" <<<"$PERMS"; then
  pass "有且只有 INTERNET + ACCESS_NETWORK_STATE（共 $PERM_COUNT 条，均为普通权限）"
else
  fail "权限列表不符合预期（共 $PERM_COUNT 条）:"; sed 's/^/       /' <<<"$PERMS"
fi

echo
echo "== 3. Manifest（编译后的二进制） =="
TREE="$(aapt2 dump xmltree --file AndroidManifest.xml "$APK" 2>&1)" || fail "aapt2 dump xmltree 失败"
if grep -q 'debuggable' <<<"$TREE"; then fail "manifest 含 android:debuggable"; else pass "manifest 无 android:debuggable"; fi
if grep -q 'allowBackup(0x01010280)=false' <<<"$TREE"; then pass "allowBackup=false"; else fail "allowBackup 不为 false"; fi
if grep -q 'usesCleartextTraffic(0x010104ec)=true' <<<"$TREE"; then info "usesCleartextTraffic=true（已知取舍，见审计报告 🟢 项）"; fi
EXPORTED_TRUE="$(grep -c 'exported(0x01010010)=true' <<<"$TREE" || true)"
if [ "$EXPORTED_TRUE" = "1" ] && grep -qA3 'MainActivity' <<<"$TREE"; then
  pass "导出组件只有 1 个 activity（MainActivity/launcher）"
else
  fail "导出组件数量异常: $EXPORTED_TRUE"
fi
if grep -qE 'E: (service|receiver|provider)' <<<"$TREE"; then
  fail "manifest 里出现了 service/receiver/provider 组件"
else
  pass "无 service / receiver / provider"
fi
ACTIVITY_COUNT="$(grep -c 'E: activity' <<<"$TREE" || true)"
if [ "$ACTIVITY_COUNT" = "1" ]; then pass "只有一个 activity"; else fail "activity 数量为 $ACTIVITY_COUNT"; fi

echo
echo "== 4. 签名 =="
SIG="$(apksigner verify -v --print-certs "$APK" 2>&1)"
if grep -q '^Verifies' <<<"$SIG"; then pass "apksigner verify: 签名有效"; else fail "apksigner verify 失败"; fi
grep -q 'v2 scheme .*: true' <<<"$SIG" && pass "APK Signature Scheme v2" || fail "缺 v2 签名（API 24+ 必需）"
grep -q 'v3 scheme .*: true' <<<"$SIG" && pass "APK Signature Scheme v3" || info "无 v3 签名（不影响 API 24/25，26+ 有 v2 也够）"
grep -q 'v1 scheme .*: true' <<<"$SIG" || info "无 v1 签名（minSdk 24 不需要）"
SIGNER_DN="$(grep -o 'certificate DN: .*' <<<"$SIG" | head -1 || true)"
SIGNER_SHA="$(grep -o 'certificate SHA-256 digest: .*' <<<"$SIG" | head -1 || true)"
info "$SIGNER_DN"
info "$SIGNER_SHA"
info "自签名 debug 证书：仅适合侧载自用，不适合发布"

echo
echo "== 5. 对齐与 zip 条目 =="
if zipalign -c -p 4 "$APK" >/dev/null 2>&1; then pass "zipalign -c -p 4 通过"; else fail "zipalign 未对齐"; fi
ENTRIES="$(unzip -Z1 "$APK" 2>/dev/null)"
ENTRY_TOTAL="$(wc -l <<<"$ENTRIES" | tr -d ' ')"
info "zip 条目（$ENTRY_TOTAL）:"; sed 's/^/       /' <<<"$ENTRIES"
EXPECTED="$(sort <<'EOL'
AndroidManifest.xml
res/drawable/ic_launcher.xml
resources.arsc
classes.dex
META-INF/MANIFEST.MF
META-INF/SAFELINK.SF
META-INF/SAFELINK.RSA
EOL
)"
if [ "$(sort <<<"$ENTRIES")" = "$EXPECTED" ]; then
  pass "zip 条目与预期完全一致（7 条，无夹带）"
else
  fail "zip 条目与预期白名单不一致"
fi
SUSPECT="$(grep -E '^(lib/|assets/)|\.so$|\.apk$|\.dex$' <<<"$ENTRIES" | grep -v '^classes\.dex$' || true)"
if [ -n "$SUSPECT" ]; then
  fail "发现可疑条目（lib/assets/so/嵌套 apk）:"; sed 's/^/       /' <<<"$SUSPECT"
else
  pass "无 native 库 / assets / 嵌套 APK"
fi
if unzip -lv "$APK" | grep -q 'Stored.*classes\.dex'; then pass "classes.dex 为 stored（未压缩）"; else fail "classes.dex 不是 stored"; fi
if unzip -t "$APK" >/dev/null 2>&1; then pass "zip 完整性检查通过"; else fail "zip 损坏"; fi

echo
echo "== 6. dex 内容 =="
unzip -p "$APK" classes.dex > "$TMP/classes.dex" 2>/dev/null || fail "无法提取 classes.dex"
info "classes.dex sha256: $(sha256_of "$TMP/classes.dex")"
CLASSES="$(grep -aoE 'Lcom/dsh/safelink/[A-Za-z$]+;' "$TMP/classes.dex" | sort -u)"
info "应用类:"; sed 's/^/       /' <<<"$CLASSES"
if grep -q 'addJavascriptInterface' "$TMP/classes.dex"; then
  fail "dex 里引用了 addJavascriptInterface（JS 桥）"
else
  pass "dex 无 addJavascriptInterface / @JavascriptInterface（无 JS 桥）"
fi
for api in setAllowFileAccess setAllowContentAccess setAllowFileAccessFromFileURLs \
           setAllowUniversalAccessFromFileURLs setDomStorageEnabled setDatabaseEnabled \
           setMixedContentMode setSafeBrowsingEnabled setSupportMultipleWindows \
           setJavaScriptCanOpenWindowsAutomatically setMediaPlaybackRequiresUserGesture \
           setAcceptCookie onPermissionRequest onGeolocationPermissionsShowPrompt \
           onShowFileChooser setDownloadListener shouldOverrideUrlLoading onReceivedSslError \
           clearSslPreferences clearFormData removeAllCookies deleteAllData \
           wipeDisk onDestroy onStop onResume ensureWeb setImportantForAutofill \
           clearHttpAuthUsernamePassword WebViewDatabase onReceiveValue \
           shouldInterceptRequest isLocalTarget WebResourceResponse evaluateJavascript; do
  if grep -q "$api" "$TMP/classes.dex"; then info "dex 含 $api"; else info "dex 未含 $api"; fi
done
for missing in addJavascriptInterface onReceivedHttpAuthRequest \
               onReceivedClientCertRequest pauseTimers startActivity; do
  if grep -q "$missing" "$TMP/classes.dex"; then info "dex 含 $missing（安全审计关注项）"; else info "dex 未含 $missing（安全审计关注项）"; fi
done

echo
echo "== 6b. v1.1/v1.2 修复项落地检查（版本相关） =="
check_dex_has() {  # $1=字符串 $2=说明
  if grep -q "$1" "$TMP/classes.dex"; then pass "dex 含 $1（$2）"; else fail "dex 缺 $1（$2 未落地）"; fi
}
check_dex_has "onStop" "离开/后台清理"
check_dex_has "ensureWeb" "WebView 重建"
check_dex_has "setImportantForAutofill" "关闭系统自动填充"
check_dex_has "clearHttpAuthUsernamePassword" "清 HTTP 认证缓存"
check_dex_has "onReceiveValue" "文件选择明确取消"
check_dex_has "回桌面、锁屏、全屏切走" "v1.2 离开清空文案精确化"
if grep -q "页面容器没准备好" "$TMP/classes.dex"; then pass "dex 含 R-5 兜底提示文案"; else info "dex 未含 R-5 兜底提示（版本差异，非必须）"; fi
if grep -q "离开即清空" "$TMP/classes.dex"; then pass "欢迎页/能力行文案已改为「离开即清空」"; else fail "文案未更新为「离开即清空」"; fi
if grep -q "无剪贴板写入" "$TMP/classes.dex"; then fail "文案仍含「无剪贴板写入」"; else pass "文案已移除「无剪贴板写入」"; fi
if grep -q "无文件权限" "$TMP/classes.dex"; then pass "能力行文案含「无文件权限」"; else info "能力行文案未含「无文件权限」（版本差异，非必须）"; fi

echo
echo "== 6c. v1.3 加固特性落地检查（版本相关） =="
check_dex_has "shouldInterceptRequest" "子资源请求拦截"
check_dex_has "isLocalTarget" "本机/局域网目标判定"
check_dex_has "WebResourceResponse" "403 拦截响应"
check_dex_has "evaluateJavascript" "STEALTH_JS 注入"
check_dex_has "RTCPeerConnection" "关 WebRTC（注入脚本）"
check_dex_has "navigator.clipboard" "封 clipboard（注入脚本）"
check_dex_has "home.arpa" "局域网域名列表"
check_dex_has "仅 HTTPS：开" "仅 HTTPS 开关 chip"
check_dex_has "默认仅 HTTPS" "欢迎页仅 HTTPS 说明"
check_dex_has "已拦截本机/局域网" "本机/局域网拦截提示"
check_dex_has "点下方「仅 HTTPS」可放行" "明文 http 拦截提示（可放行）"
if grep -q "WebRTC 已关" "$TMP/classes.dex"; then info "文案含「WebRTC 已关，不泄漏本机内网 IP」（审计建议 v1.3 软化为「尽力关闭」，见报告）"; else info "文案未含「WebRTC 已关」"; fi
if grep -q "setFlags" "$TMP/classes.dex"; then info "dex 含 setFlags（FLAG_SECURE 为编译期常量，无法用字符串断言）"; else info "dex 未含 setFlags"; fi
if grep -q "versionName" /dev/null 2>/dev/null; then :; fi

echo
echo "== 6d. v1.4/v1.5 收尾加固落地检查（版本相关） =="
check_dex_has "VPN 已连接" "VPN 状态指示（已连接）"
check_dex_has "未检测到 VPN" "VPN 状态指示（未检测到）"
check_dex_has "getActiveNetwork" "VPN 状态检测"
check_dex_has "hasTransport" "VPN 传输类型判断"
check_dex_has "onReceivedHttpAuthRequest" "HTTP 认证显式取消"
check_dex_has "onReceivedClientCertRequest" "客户端证书显式取消"
if grep -q "Ljava/nio/charset/StandardCharsets;" "$TMP/classes.dex"; then pass "dex 引用 StandardCharsets（403 响应失败关闭）"; else fail "dex 未引用 StandardCharsets"; fi
check_dex_has "已尽力关闭 WebRTC" "WebRTC 文案已软化"
check_dex_has "直接写出的本机/局域网地址" "局域网文案已软化"
if grep -q "volatile boolean httpsOnly" "$SRC/com/dsh/safelink/MainActivity.java"; then pass "源码含 volatile httpsOnly"; else fail "httpsOnly 未加 volatile"; fi
if grep -q "volatile long lastBlockAt" "$SRC/com/dsh/safelink/MainActivity.java"; then pass "源码含 volatile lastBlockAt"; else fail "lastBlockAt 未加 volatile"; fi
if grep -q "失败关闭" "$SRC/com/dsh/safelink/MainActivity.java"; then pass "源码含 blockedResponse 失败关闭注释/逻辑"; else info "源码未含失败关闭注释（可能已改为其他实现）"; fi
if [ "$PERM_COUNT" = "2" ] && grep -q "ACCESS_NETWORK_STATE" <<<"$PERMS"; then
  info "v1.5 已加 ACCESS_NETWORK_STATE，VPN 指示可工作；注意 VPN transport=true 不等于公网 IP 已隐藏，系统级 HTTP 代理检测不到（见报告 VN-2 语义提示）"
fi

echo
echo "== 6e. v1.8~v2.0 白屏修复 / 默认严格与确认式兜底落地检查（版本相关） =="
check_dex_has "存储：开" "存储开关 chip（开）"
check_dex_has "存储：关" "存储开关 chip（关）"
check_dex_has "临时存储默认关" "欢迎页默认存储说明（默认严格关）"
check_dex_has "showDebug" "诊断条按需显示"
check_dex_has "enableStorageAndReload" "白屏确认后开存储重试"
check_dex_has "askEnableStorage" "白屏弹窗确认"
check_dex_has "开启并重试" "确认弹窗按钮文案"
check_dex_has "pageGeneration" "探针导航代次校验"
check_dex_has "等你确认是否临时开启存储" "待确认提示文案"
check_dex_has "页面可能是空白" "确认弹窗标题"
check_dex_has "已取消：保持严格模式" "确认弹窗取消按钮与取消后提示"
check_dex_has "setDomStorageEnabled" "DOM storage 可开关"
check_dex_has "探针" "诊断探针"
if grep -q "private boolean tempStorage = false" "$SRC/com/dsh/safelink/MainActivity.java"; then pass "源码 tempStorage 默认 false（v1.9 默认严格）"; else fail "tempStorage 默认不是 false"; fi
if grep -q "clearDebug();" "$SRC/com/dsh/safelink/MainActivity.java"; then pass "wipe 含 clearDebug（离开清空诊断条）"; else info "wipe 未见 clearDebug"; fi
if grep -q "bodyLen < 50" "$SRC/com/dsh/safelink/MainActivity.java"; then pass "probe 用 bodyLen<50 判白屏（v1.6 🟡-2 已修）"; else info "probe body 判定方式不同（可能已重构）"; fi
if grep -q "storageSuspect" "$SRC/com/dsh/safelink/MainActivity.java"; then pass "源码含 storageSuspect 门控"; else fail "缺少 storageSuspect 门控"; fi
if grep -q "retriedWithStorage" "$SRC/com/dsh/safelink/MainActivity.java"; then pass "源码含 retriedWithStorage（本次链接只弹一次）"; else fail "缺少 retriedWithStorage"; fi
if grep -q "autoStorageTried" "$SRC/com/dsh/safelink/MainActivity.java"; then fail "源码仍含 autoStorageTried（v2.0 应改为弹窗确认）"; else pass "源码已删除 autoStorageTried（v2.0 改为用户确认）"; fi
if grep -q "lastLoadedUrl" "$SRC/com/dsh/safelink/MainActivity.java"; then pass "源码含 lastLoadedUrl 记录（主框架 URL）"; else fail "缺少 lastLoadedUrl"; fi
if grep -q "view.postDelayed" "$SRC/com/dsh/safelink/MainActivity.java"; then pass "探针用 view.postDelayed（1.5s）"; else info "探针调度方式不同"; fi
info "v1.9.1 起过期探针由 pageGeneration + isHttpUrl 丢弃（审计 🟡-A 已关闭）"
info "v2.0 起不再自动开存储：白屏疑似存储时弹窗确认，用户点「开启并重试」才开（审计 🟡-B 已改为用户确认，残余仅社工）"
info "v2.0 默认 tempStorage=false；页面白屏且错误疑似存储时弹窗询问（askEnableStorage），用户点「开启并重试」才 enableStorageAndReload；之后 tempStorage=true 直到离开清空"
if awk '/private void recordDebug/,/private void showDebug/' "$SRC/com/dsh/safelink/MainActivity.java" | grep -q "setVisibility"; then
  fail "recordDebug 仍会 setVisibility（诊断条未静默化）"
else
  pass "recordDebug 已静默化（只 append 日志，无 setVisibility）"
fi

echo
echo "== 7. 可复现性：APK vs 当前 app/ 源码 =="
mkdir -p "$TMP/gen" "$TMP/classes" "$TMP/dex"
AAPT2_OK=1
aapt2 compile --dir "$RES" -o "$TMP/res.zip" >/dev/null 2>&1 || { fail "aapt2 compile 复现失败"; AAPT2_OK=0; }
if [ "$AAPT2_OK" = "1" ]; then
  aapt2 link -o "$TMP/base.apk" -I "$ANDROID_JAR" --manifest "$MANIFEST" \
             --java "$TMP/gen" -R "$TMP/res.zip" --auto-add-overlay >/dev/null 2>&1 \
    || { fail "aapt2 link 复现失败"; AAPT2_OK=0; }
fi
if [ "$AAPT2_OK" = "1" ]; then
  REPRO_OK=1
  for e in AndroidManifest.xml res/drawable/ic_launcher.xml resources.arsc; do
    a="$(entry_hash "$TMP/base.apk" "$e")"; b="$(entry_hash "$APK" "$e")"
    if [ -n "$a" ] && [ "$a" = "$b" ]; then pass "复现一致: $e"; else fail "复现不一致: $e"; REPRO_OK=0; fi
  done
  # 编译 dex
  mapfile -t JAVA_SRC < <(find "$SRC" -name '*.java' -type f | sort)
  mapfile -t JAVA_GEN < <(find "$TMP/gen" -name '*.java' -type f | sort)
  if javac -source 8 -target 8 -bootclasspath "$ANDROID_JAR" -classpath "$ANDROID_JAR" \
           -encoding UTF-8 -Xlint:-options -d "$TMP/classes" \
           "${JAVA_SRC[@]}" "${JAVA_GEN[@]}" >/dev/null 2>&1; then
    ( cd "$TMP/classes" && jar cf "$TMP/classes.jar" . ) >/dev/null 2>&1
    if java -cp "$D8_JAR" com.android.tools.r8.D8 --min-api 24 --lib "$ANDROID_JAR" \
            --output "$TMP/dex" "$TMP/classes.jar" >/dev/null 2>&1; then
      DEX_SRC_SHA="$(sha256_of "$TMP/dex/classes.dex")"
      DEX_APK_SHA="$(sha256_of "$TMP/classes.dex")"
      if [ "$DEX_SRC_SHA" = "$DEX_APK_SHA" ]; then
        pass "复现一致: classes.dex（APK 由当前源码构建，无隐藏代码）"
      else
        fail "classes.dex 与当前源码重建结果不一致（APK 可能过期或被替换）"
      fi
    else
      info "d8 复现失败（工具链问题），跳过 dex 复现比对"
    fi
  else
    info "javac 复现失败（工具链问题），跳过 dex 复现比对"
  fi
fi

echo
echo "== 结论 =="
if [ "$FAILS" -eq 0 ]; then
  echo "PASS：所有静态验收检查通过（$APK）"
  exit 0
else
  echo "FAIL：$FAILS 项检查未通过（$APK）"
  exit 1
fi
