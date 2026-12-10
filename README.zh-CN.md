<div align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="ios/HearPortApp/Resources/Assets.xcassets/HearPortSymbol.imageset/HearPortSymbol-Dark.png" />
    <source media="(prefers-color-scheme: light)" srcset="ios/HearPortApp/Resources/Assets.xcassets/HearPortSymbol.imageset/HearPortSymbol-Light.png" />
    <img src="ios/HearPortApp/Resources/Assets.xcassets/HearPortSymbol.imageset/HearPortSymbol-Light.png" alt="HearPort" width="96" />
  </picture>

  <h1>HearPort</h1>

  <p>
    <strong>把 Windows 电脑的声音低延迟传到 iPad —— 支持 Wi-Fi 与 USB 有线直连，全程本地加密，开源免费。</strong>
  </p>

  <p>
    <a href="https://github.com/lsy223622/HearPort/actions/workflows/windows-release.yml">
      <img src="https://github.com/lsy223622/HearPort/actions/workflows/windows-release.yml/badge.svg" alt="Windows Release package" />
    </a>
    <a href="https://github.com/lsy223622/HearPort/actions/workflows/ios-receiver.yml">
      <img src="https://github.com/lsy223622/HearPort/actions/workflows/ios-receiver.yml/badge.svg" alt="iOS receiver package tests" />
    </a>
    <a href="LICENSE">
      <img src="https://img.shields.io/badge/License-GPL--3.0-blue.svg" alt="License: GPL-3.0" />
    </a>
    <img src="https://img.shields.io/badge/Windows-11%20x64-0078D6.svg" alt="Windows 11 x64" />
    <img src="https://img.shields.io/badge/iPadOS-16.0%2B-000000.svg" alt="iPadOS 16.0+" />
  </p>

  <p>
    <a href="#界面预览与演示">界面预览</a> ·
    <a href="#功能特性">功能特性</a> ·
    <a href="#快速上手">快速上手</a> ·
    <a href="#工作原理">工作原理</a> ·
    <a href="#延迟抖动与故障切换机制">延迟与切换机制</a> ·
    <a href="#从源码构建">从源码构建</a> ·
    <a href="#相关文档">相关文档</a>
  </p>

  <p>
    <a href="README.md">English</a> | <strong>简体中文</strong>
  </p>
</div>

HearPort 可以把 iPad 变成 Windows 11 电脑的低延迟无线或有线音频输出设备。配对一次之后，日常在局域网和 USB 数据线之间自动无感切换；所有连接与音频流均在本地完成，不需要任何云端账号，也没有遥测上报。

<a id="界面预览与演示"></a>
## 界面预览与实机演示

<!-- DEMO_GIF_SLOT：将录制好的 30 秒实机演示 GIF 放到 docs/screenshots/hearport-failover-demo.gif 并取消下面注释即可在 README 顶部直接展示
<p align="center">
  <img src="docs/screenshots/hearport-failover-demo.gif" alt="HearPort 无线推流、插入 USB 自动升级及拔线切回局域网演示" width="840" />
</p>
-->

> [!NOTE]
> **实机演示 GIF 展示位（`docs/screenshots/hearport-failover-demo.gif`）：** 已预留顶部演示位，推荐展示约 30 秒真实场景：**Wi-Fi Opus 播放 → 插入 USB-C 线自动无缝切换 → 拔出 USB 自动回落 Wi-Fi**。将文件放入 `docs/screenshots/hearport-failover-demo.gif` 并取消上方注释即可直接生效。

<table>
  <tr>
    <td align="center" width="50%">
      <img src="docs/screenshots/windows-overview-zh.png" alt="HearPort Windows 11 概览页（无线网络已连接 Opus）" width="100%" />
      <br />
      <sub><strong>Windows 11 发送端（概览 · 无线网络）</strong> — Opus 256 kbps / 5 ms 推流中、进程回环抓音与实时 iPad 音量调节</sub>
    </td>
    <td align="center" width="50%">
      <img src="docs/screenshots/windows-usb-zh.png" alt="HearPort Windows 11 概览页（USB 有线连接 PCM）" width="100%" />
      <br />
      <sub><strong>Windows 11 发送端（概览 · USB 直连）</strong> — 经 <code>usbmux</code> 自动升级为 48 kHz / 32-bit PCM（2.5 ms 分包）</sub>
    </td>
  </tr>
  <tr>
    <td align="center" colspan="2">
      <img src="docs/screenshots/windows-tray-zh.png" alt="HearPort Windows 11 亚克力托盘快捷浮窗" width="352" />
      <br />
      <sub><strong>Windows 11 托盘快捷浮窗</strong> — 亚克力毛玻璃卡片，支持状态指示、启停发送服务、静音及滚轮 5% 步进调音</sub>
    </td>
  </tr>
</table>

<!-- IPAD_SCREENSHOTS_SLOT：在真机 iPadOS 截屏并保存到 docs/screenshots/ 后取消下方注释即可联动展示
<table>
  <tr>
    <td align="center" width="33%">
      <img src="docs/screenshots/ipad-connected.png" alt="HearPort iPadOS 已连接首页" width="100%" />
      <br /><sub><strong>iPadOS 接收端（已连接播放中）</strong></sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/screenshots/ipad-playback-settings.png" alt="HearPort iPadOS 网络与 USB 音频设置" width="100%" />
      <br /><sub><strong>网络与 USB 独立音频配置</strong></sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/screenshots/ipad-calibration.png" alt="HearPort iPadOS 自动测速推荐结果" width="100%" />
      <br /><sub><strong>局域网一键测速与推荐参数</strong></sub>
    </td>
  </tr>
</table>
-->

## 功能特性

- **Wi-Fi 与 USB 自动切换**：默认通过局域网传输；插上 USB 数据线并完成信任后会自动切到 USB 通道，拔线后再自动切回已记住的局域网连接。
- **双路线独立编码与延迟预算**：**网络音频**（默认 Opus 256 kbps / 5 ms / Datagram）与 **USB 音频**（默认 Float32 PCM / 2.5 ms / Reliable）各自保存独立的传输方式、编码和延迟设置；Windows 端还支持限制 PCM 采样率与位深。
- **按进程抓音，不怕误静音**：默认使用 WASAPI Process Loopback 抓取应用声音（自动排除 HearPort 自身），调低或静音电脑扬声器也不影响 iPad 播放；也可一键改为抓取默认输出设备。
- **本地加密与设备绑定**：通过 6 位一次性 PIN 码完成 RFC 9382 SPAKE2（P-256）认证并固定 TLS 证书 SPKI 指纹，长期凭据保存在 Windows 凭据管理器与 iPadOS 钥匙串中。
- **桌面托盘与系统集成**：在 Windows 托盘即可查看状态并直接调节 iPad 音量（滚轮每格 5%、点击喇叭静音）；iPad 端支持锁屏/耳机媒体按键控制，并内置 iPadOS App Shortcuts 快捷指令动作。
- **一键网络测速调优**：在 iPad 首页长按电脑即可针对「低延迟 / 均衡 / 稳定优先」跑一轮局域网压测，一键应用推荐参数。

## 运行环境

| 端 | 最低要求 | 说明 |
| --- | --- | --- |
| **Windows 发送端** | Windows 11 (x64)<br>[Windows App Runtime 2.6.5 (x64)](https://aka.ms/windowsappsdk/2.6/2.6.5/windowsappruntimeinstall-x64.exe) 或更高版本 | 以绿色便携 ZIP 分发，内含 VC++ 运行库与 `msquic.dll`，解压后请保持目录内文件完整。`v0.1.0` 二进制未签代码签名证书，校验 `SHA256SUMS.txt` 后若触发 SmartScreen 请点击**详细信息 → 仍要运行**。仅在使用 USB 模式时需另装 **Apple Devices（Apple 设备）** 或 **iTunes**。 |
| **iPad 接收端** | iPadOS 16.0+<br>*（音频类快捷指令需 iPadOS 17.2+）* | 以未签名 `.ipa` 分发，需使用 AltStore、SideStore、Sideloadly 或 Xcode 自行签名安装（免费 Apple ID 每 7 天需续签；首次打开请允许**本地网络**权限并信任开发者证书）。 |

> [!NOTE]
> **`v0.1.0` 正式包与 `main` 源码分支差异：** 公开的 **`v0.1.0`** Release（`windows-x64.zip` + `ipad-203-unsigned.ipa`，对应提交 [`9927991a`](https://github.com/lsy223622/HearPort/tree/v0.1.0)）面向 Windows 11 与单台已记住的 iPad（按钮显示为 **配对新 iPad** / **取消配对**）。`main` 分支后续提交新增了多设备管理（**配对设备**、**设置 → 允许多设备同时播放**、**清除所有配对**）及源码态原生 [Android 接收端](android/README.md)。请务必保证电脑与接收端来自同一次 Release 或同一个 CI commit。

<a id="快速上手"></a>
## 快速上手

1. **安装运行环境并下载配套包**  
   在 Windows 11 上先安装 [Windows App Runtime 2.6.5 (x64)](https://aka.ms/windowsappsdk/2.6/2.6.5/windowsappruntimeinstall-x64.exe) 或更高版本（未安装将无法启动 `HearPort.exe`）。  
   从 [GitHub Releases](https://github.com/lsy223622/HearPort/releases) 下载配套包（`HearPort-*-windows-x64.zip` 与 `HearPort-*-unsigned.ipa`），或在 [GitHub Actions](https://github.com/lsy223622/HearPort/actions) 从**同一个 commit** 下载 `HearPort-windows-release` 与 `HearPort-unsigned-ipa`。可选对照 `SHA256SUMS.txt` 校验哈希，将 Windows 压缩包**全部文件**解压到同一文件夹，并用 AltStore / SideStore / Sideloadly / Xcode 为 `.ipa` 签名后安装到 iPad。

2. **启动并授权网络发现**  
   在电脑上运行 `HearPort.exe`（若 SmartScreen 弹窗，先核对哈希再点**更多信息 → 仍要运行**；若防火墙提示，请放行本地网络 **UDP `52137`**）。同时打开 iPad 上的 **HearPort** 并授予**本地网络**权限。局域网内会通过 DNS-SD（`_hearport._udp`）自动发现电脑；若路由器屏蔽组播，可在连接设置中手动输入电脑**概览 → 连接信息**显示的主机名或 IP 地址。

3. **首次配对（6 位 PIN 码）**  
   - **下载 `v0.1.0` 的用户**：在 Windows **概览**页点击**配对新 iPad** 生成 6 位临时 PIN 码；在 iPad 点击你的电脑、选择**配对并记住**并输入该 PIN 码即可完成绑定。
   - **使用 `main` 源码 / Actions 构建的用户**：在 Windows **概览**页点击**配对设备**分别给不同接收端生成 PIN 码；在**设置**中关闭**允许多设备同时播放**时保持“USB 优先 + 单设备独占”，打开后可向多台已配对设备同步推流。

4. **开始播放（Wi-Fi 或 USB）**  
   在 iPad 首页点击已配对的电脑即可推流。如需 USB 有线低延迟直连，请在电脑安装微软商店的 **Apple Devices** 或桌面版 **iTunes**（仅用 Wi-Fi 无需安装），插入数据线、解锁 iPad 并轻点**信任此电脑**——**自动模式**会在 USB 就绪时自动切到有线，拔线后自动回落 Wi-Fi。

> [!TIP]
> **Windows 防火墙“公用网络”常见坑：** Windows 默认经常把新连接的家庭 Wi-Fi 或手机热点识别为**公用网络（Public）**，从而拦截 mDNS 发现（`_hearport._udp`）和 **UDP `52137`** 音频包。建议将自家 Wi-Fi 改为**专用网络（Private）**，或在 Windows 安全中心放行 `HearPort.exe` 的 UDP `52137`。USB 模式经由 Apple 设备服务通过本机回环 **TCP `52138`** 转发加密 QUIC 数据包，不需要开放局域网 TCP 入站规则。详见 [Windows 上手与防火墙指南](https://github.com/lsy223622/HearPort/blob/main/windows/installer/README.md)。

## 日常使用

- **Windows 音量控制**：托盘弹窗和主窗口的**概览**页为每台已连接设备显示独立音量条。将鼠标悬停在音量条上，滚轮每格调节该设备 5%，也可在托盘弹窗点击对应的喇叭按钮切换静音。双击托盘图标直达**概览**页，右键可打开菜单（**打开 HearPort** / **退出**）。
- **自动测速调优**：在 iPad 首页长按可用电脑即可发起**自动测试与推荐**（未配对会先提示输入 PIN），按需选择「低延迟」「均衡」或「稳定优先」。测试会短暂暂停当前播放，在局域网内按 ABBA 顺序对比 Datagram / Reliable QUIC 及编码预算，验证完成后仅更新**网络音频**配置并自动恢复播放。
- **取消配对**：在 iPad 上长按电脑移除配对，或在 Windows **概览**页点击**取消配对**（`main` 分支位于**设置 → 清除所有配对**）。两端都会删除本地凭据；处于连接状态时还会向对端发送一条经过认证的解除通知。遇到明确认证拒绝时会自动停止后台重试但保留凭据（不会因临时断网或超时误删配对）。
- **保持屏幕常亮**：在 iPad 设置中开启**保持屏幕常亮**后，应用处于前台期间不会自动锁屏；自动网络测试运行期间也会保持常亮。

<a id="工作原理"></a>
## 工作原理

HearPort 在局域网 UDP 与 `usbmux` 封装的 USB 回环隧道上统一承载 QUIC（`hearport/1` ALPN），把 Windows 端 WASAPI 进程回环抓音与发送端截止期门控、SPAKE2/SPKI 身份认证、跨端时钟漂移估计、自适应播放调度以及 iPad 端无锁 CoreAudio 渲染管线串联为一体：

```mermaid
flowchart LR
  subgraph WIN["Windows 11 电脑 — 发送端（HearPort.exe）"]
    CAP["WASAPI 抓音<br/>进程回环（排除自身）/ 默认输出"]
    ENC["PCM 归一化 / libopus 1.6.1<br/>32B 定时帧头与发送截止期门控"]
    SEC_W["RFC 9382 SPAKE2 P-256 + SPKI 固定<br/>DPAPI Windows 凭据管理器"]
    QUIC_TX["MsQuic 服务端<br/>UDP 52137（局域网）+ 127.0.0.1（USB）"]
    USB_TX["USB 隧道（usbmuxd TCP 27015）<br/>8B HPUQ 帧与指纹校验"]
    CAP --> ENC --> QUIC_TX
    SEC_W -. "控制流认证" .-> QUIC_TX
    QUIC_TX <--> USB_TX
  end

  QUIC_TX <-- "局域网 QUIC 数据报 / 可靠流与控制流" --> QUIC_RX
  USB_TX <-- "经 USB 数据线的 HPUQ 加密 QUIC 流量" --> USB_RX

  subgraph IPAD["iPadOS — 接收端（HearPort.app）"]
    USB_RX["USBPacketTunnel<br/>127.0.0.1:52138 本机回环"]
    ROUTE["ReceiverConnectionCoordinator<br/>USB 抢占切换 / NWPathMonitor 回落"]
    QUIC_RX["Network.framework QUIC<br/>钥匙串 SPKI 固定 TLS"]
    CLK["ClockMapping + PlayoutController<br/>有界时钟斜率与自适应 P98 目标"]
    DSP["JitterBuffer + Opus 解码 / MusicConcealment<br/>+ WOLA 变速（+/-5%）"]
    RING["无锁 C11 AudioRing（100 ms）<br/>+ DriftController（+/-1000 ppm 重采样）"]
    OUT["CoreAudio AVAudioSourceNode<br/>5 ms IO 音频缓冲"]
    USB_RX <--> QUIC_RX
    ROUTE -. "自动路由状态机" .-> USB_RX
    ROUTE -. "1s..10s 退避 + 20s 后台恢复窗口" .-> QUIC_RX
    QUIC_RX --> CLK --> DSP --> RING --> OUT
  end
```

<a id="延迟抖动与故障切换机制"></a>
## 延迟、抖动与 USB / Wi-Fi 故障切换机制

### 1. 端到端延迟预算、时钟映射与抖动吸收

- **双路线独立预算**：**网络音频**与**USB 音频**各自保存独立的传输配置（默认均以 **50 ms 常规目标 / 100 ms 最大总延迟**起步，支持 `10–2000 ms` 范围按需调整并在下次连接生效）。总预算涵盖打包收集时长（`2.5` / `5` / `10 ms`）、`libopus 1.6.1` 前瞻（lookahead）、编解码耗时、网络传输、抖动缓冲以及 CoreAudio 输出预留（`preferredIOBufferDuration = 5 ms`）。
- **跨设备时钟映射与不确定度边界（`ClockMapping`）**：控制面周期性交换时间戳，过滤异常 RTT（仅纳入 `<= 500 ms` 且 `<= max(1 ms, 2 × 10 s 窗口最小 RTT)` 的样本），把两端晶振频偏斜率限制在 `[0.998, 1.002]`（断连保持 30 s），并显式维护单调递增的不确定度上界（`RTT/2 + 漂移累积`），防止过时音频被错误塞入播放链。
- **自适应缓冲、WOLA 变速与丢包隐藏**：启用自适应后，`PlayoutController` 持续追踪最近到达延迟窗口（最多 256 个样本）的 **P98 尾部**，以**快速抬升 `0.2 ms/ms`、缓慢回落 `0.005 ms/ms`** 的非对称速率平滑目标缓冲，并在超出 `±2.5 ms` 死区时调用波形叠加变速（`StreamingTimeStretch`，最高 **`±5%`**）；数据通过 C11 原子无锁 SPSC 环形缓冲（`AudioRing.c`，默认 4,800 帧 / 100 ms）送往输出端，由精细的 `DriftController` 重采样器（`±1000 ppm`，丢包隐藏或强变速期间冻结积分）消除声卡时钟微差。若偶发包仍超时未到，`MusicConcealment` 会按基音周期自相关（`48–480` 帧）结合约 `10 ms` 指数衰减平滑填补短缺口。

### 2. USB ↔ Wi-Fi 自动故障切换策略

- **加密身份统一聚合**：每次 USB 隧道建连时，Windows 端先发送一条 Flag `1` 的 `HPUQ` 发现帧，携带与局域网 DNS-SD TXT `id` 一致的 64 位十六进制 `SHA256(DER SPKI)` 指纹。iPad 端的 `ReceiverConnectionCoordinator` 据此将两条物理路径识别为同一台 PC *(真正信任与音频放行仍强制经过 TLS SPKI 指纹校检与 SPAKE2/HMAC 认证)*。
- **有线无感抢占升级**：在**自动**连接模式下，一旦 USB 路径完成认证，iPad 端 `ConnectionSelectionPolicy` 与 Windows 端 `ConnectionSelection` 会协同触发 `SuspendForHandover`（单设备模式下或同一设备多路线替换时断开旧 LAN 会话），重建音频流与时钟映射并切入高稳定 `usbmuxd` 隧道（`127.0.0.1:52138`，写入队列限制 `100 ms` / 128 包 / 64 KiB）。
- **拔线回落与 20 秒后台抢救**：拔出 USB 数据线后，`ReceiverConnectionCoordinator` 结合 `NWPathMonitor` 自动切回已记住的局域网入口，并采用指数退避重连（`1 s` 起步，封顶 `10 s`）；若恰好处于后台正常播放阶段，`PlaybackBackgroundRecovery` 会向系统申请单次不续期的 **20 秒** 后台恢复窗口。用户手动点击**断开**或**暂停**会暂缓自动重连；收到明确认证拒绝则停止重试而不清除本地钥匙串凭据。

### 3. 实测硬件基准与离线仿真数据（附测量边界）

以下指标均摘自仓库实际留存的测试报告与仿真记录，完整保留测试条件与统计边界（不拿最佳单组代表全部场景）：

| 测试场景与出处 | 实验条件与延迟配置 | 实测结果与客观边界 |
| --- | --- | --- |
| **USB 真机 32 组音乐测试**（[`docs/compression-tests.md`](docs/compression-tests.md)） | iPad 构建 162，32 组 × 60 s 音乐片段覆盖 Float32/PCM16 与 Opus `192`/`256 kbps`（`2.5`/`5`/`10 ms`），`225/300 ms` 预算（含 `11 ms` 输出预留） | 全部 32 组 Datagram 与 Reliable **原始源音频缺失均 `0.000%`**（最长缺口 **`0.0 ms`**，解码失败 `0`）。Windows 编码 P99 为 `0.002–0.124 ms`（Opus 仅 `0.068–0.124 ms`）；iPad 解码 P99 为 `0.019–0.506 ms`（Opus `0.152–0.506 ms`）。 |
| **弱信号 Wi-Fi 真机 32 组音乐测试**（[`docs/validation-matrix.md`](docs/validation-matrix.md#compression-test-candidate-evidence-2026-10-20)） | iPad 构建 162，同上 32 组 × 60 s 矩阵置于弱无线位置（`225/300 ms` 预算） | **Opus 256 kbps @ 5 ms** 使应用记录字节相对 Float32 减少约 **90.3%**（每 60 秒 `2,304,000 B` vs `23,808,000 B`）；**192 kbps @ 10 ms** 减少 **93.15%**（均不含 QUIC/IP/ACK）。iPad 端 Opus 解码 P99 **`0.171–0.492 ms`**（`< 0.50 ms`）。两次重复源缺口：Datagram Float32 为 `0.596% / 0.613%`（最长 `15 / 17.5 ms`）；Datagram Opus 256 @ 5 ms 为 `0.158% / 0.529%`（最长 `10 / 20 ms`）；Reliable PCM 与 Opus 256 @ 5 ms 为 `0.000% / 0.000%`，但后段突发卡顿仍令 2 组 Opus 10 ms / 192 kbps Reliable 出现 `80–150 ms` 源缺口（重传无法突破硬期限）。 |
| **2.4 GHz 路由器旁 vs 房间内对比** | 构建 99，每处 20 组 × 30 s（Datagram 与 Reliable 各 `108,000` 包） | 移至路由器旁后，Datagram 缺包率下降 **68.64%**（`0.6731%` → `0.2111%`），P99 额外到达延迟从 `67.46 ms` 降至 `32.21 ms`（最大收包空隙 `1184.03 ms` → `258.92 ms`），Reliable P99 额外延迟从 `45.88 ms` 降至 `33.34 ms`（`0` 丢包）。 |
| **离线控制器消融仿真**（[`diagnostics/offline-transport.md`](diagnostics/offline-transport.md)） | **`50 / 100 ms`** 默认预算下 2,400 组 × 30 s 合成轨迹（驱动 Swift `PlayoutController` + C++ `ReliableAudioLag`，不含真实无线 PHY/音频 DSP） | `healthy` 场景 **`0.000%`** 不可用源；合成 `jitter`（自适应 Datagram / Reliable corrected）：**`0.947%`** / **`1.278%`**；合成弱网 `weak_wifi` Datagram **`8.386%`**——印证健康局域网下 `50/100 ms` 即可稳态零缺口，弱网建议用 iPad 一键测速调高预算或切 Opus。 |

## 进阶设置与诊断

<details>
<summary><strong>抓音模式与 PCM 格式上限</strong></summary>

- **抓音来源**：默认使用 **WASAPI Process Loopback**（自动排除 HearPort 自身进程树），在系统总音量和静音控制之前抓取全系统应用混音；若环境不支持会回退到 Windows 默认输出设备。可在**设置 → 音频捕获 → 默认输出设备**手动切换（命令行发送端对应 `--capture=process` 或 `--capture=endpoint`），切换会重启发送服务。
- **PCM 上限**：Windows **设置**中的 **PCM 采样率上限（Hz）** 与 **PCM 位深上限** 默认以当前输出设备格式作为占位提示。留空表示在 HearPort 支持范围内跟随系统；填入数值则用于限制普通 PCM 播放上限（例如系统为 48 kHz / 24-bit 时限制 16-bit，将发送 48 kHz / 16-bit 立体声 PCM）。Opus 使用各自独立的配置；不支持可变 PCM 的接收端固定使用 48 kHz / Float32。

</details>

<details>
<summary><strong>播放延迟预算说明</strong></summary>

- iPad 端**播放设置**分别为**网络音频**和**USB 音频**保存传输方式、编码格式、常规目标延迟和最大总延迟。
- 两条路线初始均为 **50 ms** 目标延迟与 **100 ms** 最大延迟（从旧版升级时会保留此前共用的预算到网络路线）。
- 这些数值代表从传输、编解码处理到输出缓冲的端到端总预算，而非实测声学延迟；最大延迟决定了能容忍多少毫秒的短时卡顿。修改后将在下次建立连接时生效。

</details>

<details>
<summary><strong>本地日志、隐私与对比基准测试</strong></summary>

- **纯本地留存**：两端普通模式各保留约 4 MiB 循环日志（1 MiB × 4 个文件）；开启详细日志后扩容至约 128 MiB（16 MiB × 8 个文件），关闭后自动清理旧文件和超限文件。iPad 开启详细日志时会记录每轮自动调优的观测参数，导出时会在后台流式打包定长快照及当前 USB 监听/转发状态。
- **诊断面板**：页面内展示最近 2,000 条内存日志预览（不会截断磁盘日志或导出文件），并可在 Windows **诊断**页发起合成压缩负载测试与 32 组真实 PCM/Opus 音乐对比测试。
- **隐私提示**：所有诊断文件均保存在本地，但日志和导出报告可能包含局域网主机名、IP 地址与端口号，对外分享前请先检查脱敏。

</details>

## 相关文档

| 文档 | 内容说明 |
| --- | --- |
| [Windows 上手与防火墙指南](https://github.com/lsy223622/HearPort/blob/main/windows/installer/README.md) | 便携版目录说明、Apple USB 驱动与 Windows 防火墙配置 |
| [自动连接与 iPad 快捷指令](https://github.com/lsy223622/HearPort/blob/main/docs/connection-automation.md) | 自动重连机制、内置 iPadOS 快捷动作、URL 启动包与真机验证清单 |
| [压缩与传输对比测试](https://github.com/lsy223622/HearPort/blob/main/docs/compression-tests.md) | 合成负载与 32 组 PCM/Opus 音乐实测矩阵及分析脚本 |
| [Wire 协议说明](https://github.com/lsy223622/HearPort/blob/main/protocol/README.md) | `hearport-v1.proto`、USB `HPUQ` 帧格式、音频报文与格式协商 |
| [安全实现说明](https://github.com/lsy223622/HearPort/blob/main/docs/security-implementation.md) | RFC 9382 SPAKE2 配对、TLS SPKI 固定及凭据安全存储边界 |
| [本地诊断与 PLC](https://github.com/lsy223622/HearPort/blob/main/diagnostics/README.md) · [离线传输模拟](https://github.com/lsy223622/HearPort/blob/main/diagnostics/offline-transport.md) | JSONL 事件格式规范、离线丢包隐藏（`music_plc.py`）与传输仿真实验 |
| [验证矩阵](https://github.com/lsy223622/HearPort/blob/main/docs/validation-matrix.md) 与 [发布检查清单](https://github.com/lsy223622/HearPort/blob/main/docs/release-checklist.md) | 自动化测试、原生构建及真机实测记录 |

<a id="local-development-verification"></a>
## 从源码构建

### 构建前置要求（Windows Release）

- **Python** 3.11+
- **Rust / Cargo** 1.87+
- **CMake** 3.24+ 与 **Visual Studio 2022 x64 开发者命令行**（含 VC++ 可再发行组件）
- **vcpkg**：已安装 `msquic:x64-windows`，且设置好 `VCPKG_ROOT` 环境变量
- **Windows App Runtime 2.6.5 (x64)** 与 **Windows SDK C++/WinRT** 工具
- **`nuget.exe`**（位于 `PATH` 中）

### 编译、测试与打包（PowerShell）

```powershell
nuget install Microsoft.Web.WebView2 -Version 1.0.3719.77 -OutputDirectory out/winui -NonInteractive
$webViewMetadata = Get-ChildItem out/winui -Recurse -Filter Microsoft.Web.WebView2.Core.winmd | Select-Object -First 1
./scripts/generate_winui_projection.ps1 -OutputDir "$PWD/out/winui/projection" -WebViewMetadata $webViewMetadata.FullName
python scripts/fetch_opus.py
cmake -S . -B out/build/windows-release -G "Visual Studio 17 2022" -A x64 `
  "-DHEARPORT_WINUI_PROJECTION_DIR=$PWD/out/winui/projection" `
  "-DCMAKE_TOOLCHAIN_FILE=$env:VCPKG_ROOT/scripts/buildsystems/vcpkg.cmake" `
  "-DHEARPORT_MSQUIC_LIBRARY=$env:VCPKG_ROOT/installed/x64-windows/lib/msquic.lib" `
  "-DHEARPORT_MSQUIC_DLL=$env:VCPKG_ROOT/installed/x64-windows/bin/msquic.dll"
cmake --build out/build/windows-release --config Release --parallel 4
ctest --test-dir out/build/windows-release -C Release --output-on-failure
python scripts/collect_notices.py --output-dir out/release-notices `
  --msquic-copyright "$env:VCPKG_ROOT/installed/x64-windows/share/msquic/copyright"
python scripts/package_release.py --build-dir out/build/windows-release --output-dir out/release `
  --notices-dir out/release-notices --runtime-dir "$env:VCToolsRedistDir/x64/Microsoft.VC143.CRT"
```

> [!NOTE]
> 本地构建包仅用于开发验证，打包前需确保 Git 工作区已提交干净。正式分发时，请在同一个 commit 上触发 GitHub Actions 中的 **Windows Release package** 与 **iOS receiver package tests**（或向 `scripts/package_release.py` 传入同一 commit 的 `--ipa <ipa路径>`）。打包脚本会生成 Windows 便携压缩包、源码归档与 `SHA256SUMS.txt`，若检测到 Debug 运行库、缺失 DLL、版本不一致或目标目录已有残留文件则会直接拦截报错。

## 开源许可

HearPort 基于 [GNU General Public License v3.0](LICENSE) 开源。内置第三方组件（Opus 1.6.1、MsQuic 及 Rust SPAKE2 依赖）的版权与许可声明见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
