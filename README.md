# 沙盒链接（SafeLink）

[![License: MITNC-1.0](https://img.shields.io/badge/License-MITNC--1.0-red.svg)](https://github.com/the-shop/mitnc/blob/main/LICENSE)

把**不确定是否安全的链接**放进一个独立、零权限的小 App 里打开，避免危及手机上的其他数据。

- 独立 App / 独立 UID，只申请 `INTERNET` 与 `ACCESS_NETWORK_STATE` 两条普通权限
- 无任何 JS 桥，网页碰不到原生代码
- 禁文件/内容访问、禁下载、禁文件选择、拒绝定位/相机/麦克风等网页权限
- 只允许 `http(s)` 导航，其余 scheme（`intent:` / `tel:` / `market:` / `file:` / `data:` …）全部拦截
- 默认仅 HTTPS；可一键关闭以打开明文站点
- 拦截指向**本机/局域网**的请求（`127.0.0.1`、`192.168/16`、`10/8`、`172.16/12`、`*.local`、`home.arpa` …），防止网页探测路由器后台或本机服务
- 注入脚本关闭 WebRTC（降低内网 IP 经 ICE 候选泄漏）、封 `getUserMedia` 与剪贴板 API
- `FLAG_SECURE`：最近任务缩略图与截屏不显示页面内容
- **离开即清空**：回桌面 / 锁屏 / 全屏切走 / 点「清空并关闭」都会清 Cookie、缓存、历史、表单、本地存储、SSL/HTTP 认证状态，并递归删除 WebView 私有目录残留；进程被杀后下次启动会补删
- **临时存储默认关**：很多 SPA 硬依赖 `localStorage`，必要时 App 会弹窗询问，确认后才临时开启并重载（离开仍清空）
- 顶栏如实显示 `VPN 已连接 / 未检测到 VPN`（公网 IP 只能靠代理/VPN 隐藏，App 内无法伪造）

> 安全模型、逐项审计与已知边界见 [docs/审计报告.md](docs/审计报告.md) 与 [docs/使用说明.md](docs/使用说明.md)。

## 它挡不住什么

- 公网出口 IP、TLS 指纹（JA3/JA4）是网络层事实，App 内无法隐藏；要在网络层隐藏请用分应用代理/VPN
- 同一 WiFi 下的网络攻击、恶意热点
- 你在沙盒里主动输入的账号密码
- 系统级 / WebView 内核漏洞
- WebRTC 注入是尽力而为：iframe 等子框架、DNS 解析到内网的域名（DNS rebinding）属已知边界

## 目录结构

```
app/                 Android 源码（MainActivity.java + Manifest + 矢量图标）
build.sh             一键构建（aapt2 → javac → d8 → zipalign → apksigner）
toolchain/           本机构建链说明与自备依赖（大文件不入库）
audit/verify_apk.sh  APK 静态验收脚本（权限/组件/签名/源码一致性）
docs/                使用说明与安全审计报告
```

## 构建

需要：JDK 17+、Android SDK build-tools（aapt2 / zipalign / apksigner）。

1. 按 [toolchain/README.md](toolchain/README.md) 准备 `toolchain/android.jar` 与 `toolchain/d8.jar`
2. 生成调试签名密钥（不入库）：
   ```bash
   keytool -genkeypair -keystore toolchain/debug.keystore -alias safelink \
     -keyalg RSA -keysize 2048 -validity 10000 \
     -storepass safelink123 -keypass safelink123 -dname "CN=SafeLink Debug,O=SafeLink,C=CN"
   ```
3. 构建：
   ```bash
   ./build.sh --clean --verify
   ```
   产物：`out/safelink.apk` + `.sha256`
4. 静态验收：
   ```bash
   bash audit/verify_apk.sh
   ```

## 使用

1. 安装 `out/safelink.apk`（需允许安装未知来源）
2. 打开 App，粘贴链接，点「粘贴」或「打开」
3. 页面空白时：先点「清空并关闭」重试；若疑似缺少存储，按弹窗提示决定是否临时开启
4. 结束访问：点「🧹 清空并关闭」

## 版本

当前 `v2.0.1`（versionCode 14）。

## 免责声明

本项目为个人自用工具，按「现状」提供，不提供任何安全保证；请勿用于违法用途。侧载 APK 的风险自负。

## License

**MIT + NO CLAUDE License（MITNC-1.0）**，见 [LICENSE](LICENSE)（SPDX：`LicenseRef-MITNC-1.0`）。

- 对所有人保留 MIT 式自由权限（使用、复制、修改、分发、商用），**唯独排除 Anthropic, PBC** 及其关联方、代其行事人员、爬虫与训练/评估管线、产品及内部研究模型；并保留文本与数据挖掘权利（含 EU DSM Directive Art. 4(3)）。
- 这是 **source-available** 许可，不是 OSI 开源许可（OSD §5 不允许针对特定组织设限），因此 GitHub 会显示为 Other / 自定义许可。
- 协议来源：[the-shop/mitnc](https://github.com/the-shop/mitnc)。仅适用于本仓库中由版权人原创的代码与文档。
- 历史说明：`v2.0.1` 及更早的提交/发布按 MIT 发布（MIT 不可撤回）；自本许可变更提交起，后续版本按 MITNC-1.0 发布。
- 该许可的对抗性条款法律效力未经司法检验，本质上是社区立场声明；不构成法律意见。
