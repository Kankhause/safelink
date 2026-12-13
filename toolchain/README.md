# SafeLink 本机 APK 构建链（无 Gradle / 无 Android Studio）

proot Ubuntu 24.04 (Android 手机上) 上可用的最小 Android 构建工具链。
构建入口：`../build.sh`（项目根 `项目根 `build.sh``）。

## 组件版本与路径

| 组件 | 版本 | 路径 |
|---|---|---|
| JDK | OpenJDK 21.0.13.1 | `/usr/bin/java`、`/usr/bin/javac`、`/usr/bin/keytool`、`/usr/bin/jar` |
| android.jar | SDK Platform 34 (`AndroidVersion.ApiLevel=34`) | `toolchain/android.jar`（26 MB） |
| d8 | D8 8.2.2-dev（来自 build-tools 34.0.0） | `toolchain/d8.jar`（15 MB） |
| aapt2 | Android Asset Packaging Tool 2.19-debian | `/usr/bin/aapt2`（Debian 包） |
| zipalign | build-tools 版本，Debian 包提供 | `/usr/bin/zipalign` |
| apksigner | 0.9（Debian 包） | `/usr/bin/apksigner` |
| 签名 keystore | 本地生成的调试密钥（alias `safelink`，RSA2048）；**不随仓库发布**，首次构建前用 keytool 生成即可 | `toolchain/debug.keystore` |
| python3 | 3.12 | `/usr/local/bin/python3`（用于往 APK 追加 classes.dex） |

所有 jar 都是从本机已有的 `/root/workspace/android-sdk/`（build-tools 34.0.0 /
platforms/android-34）复制来的，**没有额外联网下载**。这也意味着不依赖
dl.google.com 是否可达；若以后该目录消失，按原任务描述的 URL 重新下载即可
（platform-29_r03.zip 或 r8 maven 包），替换同名文件即可。

## build.sh 用法

```bash
cd /root/workspace/safelink
./build.sh                 # 增量构建（内部每阶段都会重建，幂等）
./build.sh --clean         # 先删 toolchain/build 再构建
./build.sh --verify        # 构建完额外跑 apksigner verify --verbose --print-certs
```

输入：
- `app/AndroidManifest.xml`（必需）
- `app/src/**/*.java`（必需，至少 1 个）
- `app/res/**`（可选：存在且有内容才走 aapt2 compile/link + R.java）

输出：
- `out/safelink.apk`（已签名，v2+v3；minSdk 24 无需 v1）
- `out/safelink.apk.sha256`
- 中间产物：`toolchain/build/`（可随时删）

可覆盖的环境变量：`APP_DIR`、`OUT_DIR`、`APK_NAME`、`ANDROID_JAR`、`D8_JAR`、
`KEYSTORE`、`KS_ALIAS`、`KSTOREPASS`、`KEYPASS`、`MIN_API`、`JAVA_SOURCE`、
`JAVA_TARGET`、`AAPT2`、`ZIPALIGN`、`APKSIGNER`。
例（跑 selftest）：`APP_DIR=$PWD/toolchain/selftest/app OUT_DIR=$PWD/toolchain/selftest/out APK_NAME=hello.apk ./build.sh --clean --verify`

## 构建链路

1. **aapt2 compile** `app/res` → `toolchain/build/res.zip`（vector drawable 可正常处理）
2. **aapt2 link** `-I toolchain/android.jar --manifest app/AndroidManifest.xml --java toolchain/build/gen`
   → `base.apk` + `R.java`。*（link 放在 javac 之前，是为了先把 R.java 生成出来；
   此时 APK 里还没有 dex，dex 在下一步之后注入。）*
3. **javac** `-source 8 -target 8 -bootclasspath toolchain/android.jar`
   （**不用 `-cp`**，避免混进 JDK 的 `java.*`；同时编译生成的 `R.java`）
4. **d8** `--min-api 24 --lib toolchain/android.jar --output build/dex build/classes.jar`
5. 用 python3 `zipfile` 以 **stored（不压缩）** 方式把 `classes.dex` 追加进 APK 根目录
6. **zipalign -p -f 4**
7. **apksigner sign**（keystore/alias 见上）
8. **apksigner verify --print-certs** 自检，然后写 `.sha256`

任一阶段失败 → 打印 `[BUILD FAILED] 原因` 并以非零退出。

## selftest

```bash
cd /root/workspace/safelink
APP_DIR=$PWD/toolchain/selftest/app OUT_DIR=$PWD/toolchain/selftest/out APK_NAME=hello.apk ./build.sh --clean --verify
APP_DIR=$PWD/toolchain/selftest/nores/app OUT_DIR=$PWD/toolchain/selftest/out APK_NAME=hello-nores.apk ./build.sh --clean
```

- `selftest/app/`：Hello Activity + vector drawable（覆盖 res/R.java 路径）
- `selftest/nores/app/`：无 res 的 Hello Activity（覆盖无资源路径）
- `selftest/out/`：`hello.apk`、`hello-nores.apk` 及 `.sha256`（自测产物保留在此）

实测结果：两者的 `apksigner verify --print-certs` 均输出 `Verifies`，
`Verified using v2 scheme: true`、`v3: true`，证书 `CN=SafeLink Debug`。

## 踩过的坑（重要）

1. **本机 d8 8.2.2 不接受「目录」作为 program input**：报
   `com.android.tools.r8.internal.Sb: Unsupported source file type`
   （r8 8.2.33 同样）。解决：`jar cf build/classes.jar -C build/classes .` 后喂 jar。
   build.sh 已内置该步骤。
2. **`set -o pipefail` + `grep -q`**：`unzip -l ... | grep -q` 会让上游收到 SIGPIPE
   导致整条 pipeline 返回非零，误判成「android.jar 不可用」。脚本里已改成
   `grep ... >/dev/null`（读完输入，无 SIGPIPE）。
3. **apksigner 0.9 只签 v2+v3**（minSdk 24 时默认不加 v1）。目标是 API 24+ 没问题；
   若要装到 API < 24 的设备，需加 `--v1-signing-enabled true`。
4. **签名后 APK 不能再改动**（v2 签名覆盖整个 zip）；先注入 dex/再 zipalign/最后签名。
5. **APK 每次构建的 sha256 会变**（zip 时间戳/签名随机化），这是正常的，不是构建不稳定。
6. `aapt2 link` 对 `targetSdkVersion=33` 和 vector drawable 均无意见，不需要额外加
   `--min-sdk-version/--target-sdk-version` 参数（值从 Manifest 读取）。生成的
   `base.apk` 里 `compileSdkVersion=34` 来自 android.jar，属正常。
7. 系统里的 `aapt2` 是 Debian 的 2.19-debian，与 build-tools 34 的 d8 混搭实测兼容；
   若日后换 aapt2，注意 `aapt2 compile --dir` 输出 zip 的用法。
