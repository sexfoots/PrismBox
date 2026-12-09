# PrismBox (Android & iOS TrollStore 双端版)

基于官方 **sing-box v1.14.7** + **Mieru v3.40.0** 原生双引擎打造的全协议代理客户端，融合 **v2rayNG** 的极简直觉操作与 **NekoBox** 的全协议链式能力，同时提供：
- **Android 端**（`app/`）：支持全架构物理安卓手机与主流安卓模拟器（`arm64-v8a` / `armeabi-v7a` / `x86_64` / `x86`）。
- **iOS 巨魔端**（`ios/`）：原生 SwiftUI + `NEPacketTunnelProvider` 系统级 VPN 扩展，内置 `ldid` CoreTrust 永久权限签名，产出巨魔（TrollStore）直装 `.tipa` / `.ipa` 安装包，免开发者证书、永不掉签。

---

## 支持协议与核心亮点

1. **13 种主流协议 + 原生 JSON 全覆盖**
   - **VLESS**（TCP / WS / gRPC / HTTP / HTTPUpgrade + XTLS-Vision + **REALITY** 抗后量子 ClientHello 分片优化 `fp=edge`）
   - **Hysteria 2**（多端口跳跃 `server_ports`、Salamander 混淆、BBR / Brutal 带宽控制）
   - **TUIC v5**（BBR 拥塞控制、native/quic UDP 转发、0-RTT 握手、IP 自签证书智能兼容）
   - **Mieru v3 (`mierus://` / `mieru://`)**（Android 端内置 `libmieru.so` 守护进程桥接；iOS 端在 `Libbox.xcframework` 同一 Go Runtime 内置 `mieru_bridge.go` 进程内 SOCKS5 桥接，完美突破 iOS NetworkExtension 禁止 `fork/exec` 子进程与 50MB 内存硬限制）
   - **VMess**、**Trojan**、**Shadowsocks / SS2022**、**WireGuard**（支持 URI 与 `.conf` 配置）、**AnyTLS**、**NaiveProxy**、**Hysteria v1**、**SOCKS5**、**HTTP/HTTPS** 及 **Sing-box 原生 JSON**。

2. **对齐桌面端 v2rayN 的真 1-RTT 延迟测速**
   - 摒弃会导致 `sing-box` 强制改写 `Connection: close` 的普通 HTTP 代理测速，全端统一采用 **原生 SOCKS5 `CONNECT` 隧道流式 Keep-Alive 双跳/三跳探测**：第 1 跳预热打通 TLS / QUIC / REALITY / Mieru 隧道，第 2、3 跳在同一复用的加密流上测量纯粹的 **1-RTT 真实往返延迟**，无论开启或关闭 VPN 均可并发实测全协议真延迟。

3. **0 毫秒不断流热切换 & 万能订阅**
   - 开启 VPN 状态下切换节点或分流模式（规则分流 / 全局代理 / 全局直连）毫秒级热重载；支持多行 URI、Base64 订阅、Clash / Mihomo YAML、WireGuard `.conf` 与 `Subscription-Userinfo` 流量进度展示。

---

## 一、iOS 巨魔 (TrollStore) `.tipa` / `.ipa` 编译与直装指南

由于 Apple 封闭了 iOS 原生 Mach-O (`arm64-apple-ios`) 与 `NetworkExtension.framework` SDK，Windows 本机不具备苹果 `iPhoneOS.sdk` 交叉编译头文件；本项目已在 [`.github/workflows/build-ios-trollstore.yml`](.github/workflows/build-ios-trollstore.yml) 配好全自动 **GitHub Actions `macos-15` (Xcode 16) 云端编译与巨魔 CoreTrust 签名流水线**。

### 方式 A：在 Windows 上推送到 GitHub 自动编译并下载 `.tipa` / `.ipa`（推荐，零苹果电脑需求）

在项目根目录打开 PowerShell 执行以下 3 条命令推送至你的 GitHub 仓库（私有库或公开库均可）：

```powershell
git init
git add .
git commit -m "feat: PrismBox Android + iOS TrollStore v1.3.0"
git branch -M main
git remote add origin https://github.com/<你的用户名>/<你的仓库名>.git
git push -u origin main
```

1. 打开 GitHub 仓库顶部的 **Actions** 标签页 -> 点击 **Build iOS TrollStore TIPA & IPA**（也可手动点击右侧 **Run workflow**）。
2. 等待流水线跑完后，在页面底部 **Artifacts** 下载 **`PrismBox-iOS-TrollStore.zip`**，解压即得：
   - `PrismBox-TrollStore.tipa`（巨魔原生关联格式）
   - `PrismBox-TrollStore.ipa`（通用 IPA 格式）
3. 将 `PrismBox-TrollStore.tipa` 通过 AirDrop、微信/Telegram 文件传输或 iCloud 网盘发到 iPhone -> 点击「用其他应用打开」-> 选择 **TrollStore** 一键永久安装。
4. 首次在 PrismBox 内导入节点并点击 **「启动代理」** 时，iOS 系统会弹出 *“PrismBox 想要添加 VPN 配置”*，输入锁屏密码/FaceID 允许即可全局接管流量（已注入 `com.apple.developer.networking.networkextension` 与 `group.dev.prismbox.ios` 巨魔特权，无需付费 Apple Developer 账号）。

### 方式 B：在 macOS 本地一键编译

若你有 Mac 电脑（Xcode 15/16 + Go 1.26+）：

```bash
brew install xcodegen ldid
chmod +x ios/scripts/*.sh

# 1. 编译注入了 Mieru v3.40.0 桥接层的 Libbox.xcframework (sing-box v1.14.7)
./ios/scripts/build-libbox.sh

# 2. 生成 Xcode 工程并执行无证书 Release 编译
cd ios && xcodegen generate
xcodebuild build \
  -project PrismBox.xcodeproj \
  -scheme PrismBox \
  -configuration Release \
  -sdk iphoneos \
  -derivedDataPath build \
  CODE_SIGN_IDENTITY="" CODE_SIGNING_REQUIRED=NO CODE_SIGNING_ALLOWED=NO
cd ..

# 3. 使用 ldid 由内向外签入巨魔权限并打包 .tipa / .ipa
./ios/scripts/package-trollstore.sh
```

产物位于 `ios/dist/PrismBox-TrollStore.tipa` 与 `ios/dist/PrismBox-TrollStore.ipa`。

---

## 二、Android 真机与模拟器 APK 本地编译

```powershell
$env:JAVA_HOME = "$env:USERPROFILE\.jdks\jbr-21.0.11"
$env:ANDROID_HOME = "F:\Android\SDK"

.\gradlew.bat testDebugUnitTest assembleDebug assembleRelease
```

产物位于 `app/build/outputs/apk/release/app-release.apk`。
