<div align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="ios/HearPortApp/Resources/Assets.xcassets/HearPortSymbol.imageset/HearPortSymbol-Dark.png" />
    <source media="(prefers-color-scheme: light)" srcset="ios/HearPortApp/Resources/Assets.xcassets/HearPortSymbol.imageset/HearPortSymbol-Light.png" />
    <img src="ios/HearPortApp/Resources/Assets.xcassets/HearPortSymbol.imageset/HearPortSymbol-Light.png" alt="HearPort" width="96" />
  </picture>

  <h1>HearPort</h1>

  <p>
    <strong>Stream Windows PC audio to your iPad over Wi-Fi or USB — low-latency, encrypted, and open source.</strong>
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
    <a href="#showcase">Showcase</a> ·
    <a href="#features">Features</a> ·
    <a href="#quick-start">Quick Start</a> ·
    <a href="#how-it-works">How It Works</a> ·
    <a href="#latency-jitter-and-failover">Latency &amp; Failover</a> ·
    <a href="#local-development-verification">Building from Source</a> ·
    <a href="#documentation">Docs</a>
  </p>

  <p>
    <strong>English</strong> | <a href="README.zh-CN.md">简体中文</a>
  </p>
</div>

HearPort turns your iPad into a low-latency wireless or wired audio output for your Windows 11 PC. Pair once, stream over your local network or a USB cable with automatic route switching, and keep everything offline with zero cloud accounts or telemetry.

## Showcase

<!-- DEMO_GIF_SLOT: Drop docs/screenshots/hearport-failover-demo.gif into the repo and uncomment the block below.
<p align="center">
  <img src="docs/screenshots/hearport-failover-demo.gif" alt="HearPort live Wi-Fi streaming, USB plug-in upgrade, and unplug fallback demo" width="840" />
</p>
-->

> [!NOTE]
> **Live Failover Demo Slot (`docs/screenshots/hearport-failover-demo.gif`):** Reserved for a ~30 s real-device clip demonstrating Wi-Fi Opus playback → USB-C plug-in automatic handover → USB unplug fallback back to Wi-Fi. Place the GIF at `docs/screenshots/hearport-failover-demo.gif` and uncomment the preview block directly above to enable it at the top of this README.

<table>
  <tr>
    <td align="center" width="50%">
      <img src="docs/screenshots/windows-overview.png" alt="HearPort Windows 11 WinUI 3 Overview connected via Wi-Fi Opus" width="100%" />
      <br />
      <sub><strong>Windows 11 Sender (Overview · Wi-Fi)</strong> — Active Opus 256 kbps / 5 ms session, process loopback capture, and live remote iPad volume slider</sub>
    </td>
    <td align="center" width="50%">
      <img src="docs/screenshots/windows-usb.png" alt="HearPort Windows 11 WinUI 3 Overview connected via USB PCM" width="100%" />
      <br />
      <sub><strong>Windows 11 Sender (Overview · USB)</strong> — Wired <code>usbmux</code> path automatically upgrades to 48 kHz / 32-bit PCM at 2.5 ms packetization</sub>
    </td>
  </tr>
  <tr>
    <td align="center" colspan="2">
      <img src="docs/screenshots/windows-tray.png" alt="HearPort Windows 11 Acrylic Tray Flyout" width="352" />
      <br />
      <sub><strong>Windows 11 System Tray Flyout</strong> — Acrylic quick-control card with connection status, start/stop toggle, mute, and 5% scroll-wheel volume steps</sub>
    </td>
  </tr>
</table>

<!-- IPAD_SCREENSHOTS_SLOT: Capture on physical iPadOS hardware and uncomment once added to docs/screenshots/.
<table>
  <tr>
    <td align="center" width="33%">
      <img src="docs/screenshots/ipad-connected.png" alt="HearPort iPadOS Connected Home" width="100%" />
      <br /><sub><strong>iPadOS Receiver (Connected)</strong></sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/screenshots/ipad-playback-settings.png" alt="HearPort iPadOS Playback Settings" width="100%" />
      <br /><sub><strong>Network &amp; USB Audio Profiles</strong></sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/screenshots/ipad-calibration.png" alt="HearPort iPadOS Auto-Tuning Recommendations" width="100%" />
      <br /><sub><strong>One-Tap Wi-Fi Auto-Tuning</strong></sub>
    </td>
  </tr>
</table>
-->

## Features

- **Automatic LAN ↔ USB Handover**: Streams over your local network by default. Plug in a USB data cable and HearPort automatically upgrades to USB, then falls back to your remembered LAN route when unplugged.
- **Per-Route Codec & Delay Profiles**: Keep independent settings for **Network audio** (defaults to Opus 256 kbps / 5 ms / Datagram) and **USB audio** (defaults to Float32 PCM / 2.5 ms / Reliable), with configurable PCM sample-rate and bit-depth caps on Windows.
- **App-Level Audio Capture**: Uses WASAPI Process Loopback by default (excluding HearPort itself), so muting or lowering your PC speakers does not silence the stream — or switch to the default output device in one click.
- **Private & Encrypted by Default**: Pairs via a 6-digit PIN using RFC 9382 SPAKE2 (P-256) and TLS certificate SPKI pinning. Long-term credentials stay in Windows Credential Manager and iPadOS Keychain.
- **System Tray & iPadOS Integration**: Control your iPad's volume right from the Windows tray (scroll wheel for 5% steps, click speaker to mute), use lock-screen/headphone media controls, and trigger connections via built-in iPadOS App Shortcuts.
- **One-Tap Network Auto-Tuning**: Long-press any PC on iPad to run a quick LAN benchmark tailored to **Low latency**, **Balanced**, or **Stability first**, then apply the recommended settings in one tap.

## Requirements

| Platform | Minimum Requirements | Notes |
| --- | --- | --- |
| **Windows (Sender)** | Windows 11 (x64)<br>[Windows App Runtime 2.6.5 (x64)](https://aka.ms/windowsappsdk/2.6/2.6.5/windowsappruntimeinstall-x64.exe)+ | Portable ZIP bundling VC++ runtime and `msquic.dll` — keep all extracted files in one folder. Unsigned `v0.1.0` binaries may trigger Windows SmartScreen (**More info → Run anyway** after verifying `SHA256SUMS.txt`). Optional USB mode requires **Apple Devices** or **iTunes** (`Apple Mobile Device Service`). |
| **iPad (Receiver)** | iPadOS 16.0+<br>*(iPadOS 17.2+ for audio App Shortcuts)* | Distributed as an unsigned `.ipa`. Sideload using AltStore, SideStore, Sideloadly, or Xcode (free Apple IDs require 7-day re-signing; allow **Local Network** access and trust your developer profile on iPad). |

> [!NOTE]
> **`v0.1.0` Release vs. `main` Source Tree:** Public **`v0.1.0`** binaries (`windows-x64.zip` + `ipad-203-unsigned.ipa`, commit [`9927991a`](https://github.com/lsy223622/HearPort/tree/v0.1.0)) support Windows 11 + a single remembered iPad (`Pair new iPad` / `Unpair iPad`). Unreleased commits on **`main`** add multi-receiver management (`Pair device`, **Settings → Allow simultaneous playback**, **Clear all pairings**) and an experimental native [Android receiver](android/README.md) in source form. Always run matching PC & receiver builds from the same Release or CI commit.

## Quick Start

1. **Install prerequisites & verify the downloads**  
   On Windows 11, install [Windows App Runtime 2.6.5 (x64)](https://aka.ms/windowsappsdk/2.6/2.6.5/windowsappruntimeinstall-x64.exe) or newer *(needed before `HearPort.exe` will start)*.  
   Download a matched pair (`HearPort-*-windows-x64.zip` and `HearPort-*-unsigned.ipa`) from [GitHub Releases](https://github.com/lsy223622/HearPort/releases) (or `HearPort-windows-release` and `HearPort-unsigned-ipa` from the **same commit** in [GitHub Actions](https://github.com/lsy223622/HearPort/actions)), optionally verify checksums against `SHA256SUMS.txt`, extract **all files** from the Windows ZIP into one folder, and sign/install the `.ipa` onto your iPad via AltStore, SideStore, Sideloadly, or Xcode.

2. **Launch & grant permissions**  
   Run `HearPort.exe` on Windows (click **More info → Run anyway** if SmartScreen warns on an unsigned binary, and allow **UDP `52137`** on your local network if Windows Firewall prompts). Open **HearPort** on your iPad and grant **Local Network** permission. Your PC appears automatically via DNS-SD (`_hearport._udp`); if multicast discovery is unavailable, enter the PC's hostname or IP address shown in Windows **Overview → Connection** manually.

3. **Pair once with a 6-digit PIN**  
   - In **`v0.1.0`**: Click **Pair new iPad** on Windows **Overview** to display a 6-digit PIN, then tap your PC on iPad, pick **Pair and remember**, and enter the PIN.
   - In **`main` source/Actions builds**: Click **Pair device** on Windows **Overview** and enter the PIN on each receiver you want to remember. In Windows **Settings**, leave **Allow simultaneous playback** off for single-device USB-priority handoff, or turn it on to stream to multiple paired receivers at once.

4. **Stream over Wi-Fi or plug in USB**  
   Tap your paired PC on iPad to start playing. For wired USB streaming, install Apple's **Apple Devices** app or **iTunes** on Windows *(not needed for Wi-Fi)*, connect a data cable, unlock your iPad, and tap **Trust** if prompted. In **Automatic** mode, USB automatically preempts Wi-Fi and unplugging returns playback to your remembered LAN route.

> [!TIP]
> **Firewall & Public Wi-Fi trap:** Windows marks new home/hotspot Wi-Fi connections as **Public** by default, which can block inbound mDNS (`_hearport._udp`) and **UDP `52137`** audio. Set trusted home networks to **Private** (or allow `HearPort.exe` on UDP `52137` in Windows Security). USB forwards encrypted QUIC packets through `Apple Mobile Device Service` over loopback **TCP `52138`**, requiring no LAN TCP firewall rule. See the [Windows onboarding & firewall guide](https://github.com/lsy223622/HearPort/blob/main/windows/installer/README.md) for details.

## Everyday Usage

- **Windows Volume Controls**: The tray popup and the main window's **Overview** show a separate volume slider for each connected receiver. Scroll over a slider to adjust that device by 5%, or click its speaker button in the tray popup to toggle mute. Double-click the tray icon to open **Overview**, or right-click for **Open HearPort** / **Exit**.
- **Auto-Tuning Your Wi-Fi**: Long-press an available PC on the iPad home screen to start **Automatic test and recommendations** (unpaired PCs prompt for a PIN first). Pick **Low latency**, **Balanced**, or **Stability first**. HearPort pauses playback, benchmarks random traffic across Datagram and Reliable QUIC in ABBA order, verifies the winning profile, applies it to **Network audio** only, and reconnects automatically.
- **Unpairing**: Long-press a PC on iPad to forget it, or click **Unpair iPad** on Windows **Overview** *(in `main` builds: **Settings → Clear all pairings**)*. Both delete local credentials and send a best-effort authenticated unpair notice if connected. Explicit authentication rejections pause automatic retries without deleting saved credentials; ordinary network timeouts preserve them.
- **Keep Screen Awake**: Enabling **Keep screen awake** on iPad keeps the display on while HearPort is in the foreground; automated network tests also keep the screen awake while running.

## How It Works

HearPort runs QUIC (`hearport/1` ALPN) identically across LAN UDP and a framed `usbmux` USB loopback tunnel, pairing Windows WASAPI Process Loopback capture with SPAKE2/SPKI cryptographic authentication, clock-skew estimation, adaptive playout scheduling, and lock-free CoreAudio rendering on iPad:

```mermaid
flowchart LR
  subgraph WIN["Windows 11 PC — Sender (HearPort.exe)"]
    CAP["WASAPI Capture<br/>Process Loopback / Default Output"]
    ENC["PCM Normalizer / libopus 1.6.1<br/>32B Timed Record + Deadline Gate"]
    SEC_W["RFC 9382 SPAKE2 P-256 + SPKI Pin<br/>DPAPI Credential Manager"]
    QUIC_TX["MsQuic Server<br/>UDP 52137 (LAN) + 127.0.0.1 (USB)"]
    USB_TX["USB Tunnel (usbmuxd TCP 27015)<br/>8B HPUQ Frame + Identity Check"]
    CAP --> ENC --> QUIC_TX
    SEC_W -. "Control Stream Auth" .-> QUIC_TX
    QUIC_TX <--> USB_TX
  end

  QUIC_TX <-- "LAN QUIC Datagrams / Reliable Stream + Control" --> QUIC_RX
  USB_TX <-- "HPUQ Encrypted QUIC over USB Data Cable" --> USB_RX

  subgraph IPAD["iPadOS — Receiver (HearPort.app)"]
    USB_RX["USBPacketTunnel<br/>127.0.0.1:52138 Loopback"]
    ROUTE["ReceiverConnectionCoordinator<br/>USB Preemption / NWPathMonitor Fallback"]
    QUIC_RX["Network.framework QUIC<br/>Keychain SPKI Pinned TLS"]
    CLK["ClockMapping + PlayoutController<br/>Bounded Drift + Adaptive p98 Target"]
    DSP["JitterBuffer + Opus Decode / MusicConcealment<br/>+ WOLA Time-Stretch (+/-5%)"]
    RING["Lock-Free C11 AudioRing (100 ms)<br/>+ DriftController (+/-1000 ppm Resampler)"]
    OUT["CoreAudio AVAudioSourceNode<br/>5 ms IO Buffer"]
    USB_RX <--> QUIC_RX
    ROUTE -. "Automatic Mode State Machine" .-> USB_RX
    ROUTE -. "1s..10s Backoff + 20s BG Recovery" .-> QUIC_RX
    QUIC_RX --> CLK --> DSP --> RING --> OUT
  end
```

<a id="latency-jitter-and-failover"></a>
## Latency, Jitter & USB/Wi-Fi Failover Mechanics

### 1. Delay Budgets, Clock Tracking & Jitter Absorption

- **Independent Route Delay Budgets**: **Network audio** and **USB audio** maintain separate latency budgets (`10–2000 ms`, starting at **50 ms normal target / 100 ms maximum total delay**, editable per route and applied on next connection). Total delay accounts for packet collection (`2.5` / `5` / `10 ms`), `libopus 1.6.1` lookahead, encoding/decoding, network transit, playout buffering, and the CoreAudio output reserve (`preferredIOBufferDuration = 5 ms`).
- **Clock Skew & Uncertainty Bounds (`ClockMapping`)**: Control-plane probes filter round-trip outliers (`<= 500 ms` and `<= max(1 ms, 2 × minRTT)` over a rolling 10 s window), smooth cross-device clock slope within `[0.998, 1.002]` (`30 s` holdover), and bound stale-sample expiry by monotonic `RTT/2 + drift growth`.
- **Adaptive Buffer, Time-Stretch & Concealment**: In adaptive mode, `PlayoutController` tracks the **98th percentile** of recent arrival delays (up to 256 samples) with asymmetric slewing (**`0.2 ms/ms`** fast ramp-up against bursts, **`0.005 ms/ms`** gradual drain back down) and drives WOLA pitch-matched time-stretch (`StreamingTimeStretch`, up to **`±5%`** outside a `±2.5 ms` deadzone). Audio transfers through a lock-free C11 atomic SPSC ring (`AudioRing.c`, 4,800 frames / 100 ms default) paired with a fine `±1000 ppm` `DriftController` resampler (`lowPassAlpha = 0.02`, frozen during concealment or heavy time-stretch). Unrecovered gaps invoke `MusicConcealment` (pitch-period autocorrelation over `48–480` frames with an ~10 ms `exp(-n/480)` decay).

### 2. USB ↔ Wi-Fi Automatic Failover

- **Cryptographic Identity Grouping**: On every USB connection, Windows transmits an unauthenticated `HPUQ` Flag `1` discovery frame carrying its 64-hex `SHA256(DER SPKI)` matching DNS-SD TXT `id`, so `ReceiverConnectionCoordinator` groups Wi-Fi and USB routes under one logical PC without relying on hostnames or IPs *(QUIC leaf SPKI pinning + SPAKE2/HMAC remain authoritative before any audio flows)*.
- **Clean USB Preemption**: In **Automatic** mode, when USB completes authentication, `ConnectionSelectionPolicy` (iPad) and `ConnectionSelection` (Windows) cleanly displace the active LAN session (`allow_multiple` off, or per-peer replacement on `main`), rebuild the stream and clock mapping, and upgrade playback to the USB cable (`usbmuxd` -> `127.0.0.1:52138` `HPUQ` frames with 100 ms / 128-frame / 64 KiB write queue limits).
- **Unplug Fallback & Background Recovery**: Unplugging the cable immediately triggers `ReceiverConnectionCoordinator` + `NWPathMonitor` to fall back to the remembered LAN route with exponential backoff (`1 s` → `10 s` cap), while `PlaybackBackgroundRecovery` holds a single non-renewing **20 s** iOS background recovery window during active playback. Manual **Disconnect** / **Pause** pauses auto-reconnect; explicit authentication rejection halts background retries without deleting Keychain credentials.

### 3. Measured Hardware Benchmarks & Simulation Boundaries

All measurements below reflect recorded repository test datasets *(never cherry-picked best-of-1 runs)* alongside their explicit scope boundaries:

| Scenario & Source | Conditions & Budget | Measured Results & Notes |
| --- | --- | --- |
| **Physical USB Music Benchmark** ([`docs/compression-tests.md`](docs/compression-tests.md)) | iPad build 162, 32 rounds × 60 s across Float32/PCM16 & Opus `192`/`256 kbps` (`2.5`/`5`/`10 ms`), `225/300 ms` budget (`11 ms` output reserve) | **0.000% missing source frames** (`0.0 ms` longest gap, `0` decode failures) across all 32 Datagram & Reliable rounds. Windows encode p99 `0.002–0.124 ms` (`0.068–0.124 ms` Opus); iPad decode p99 `0.019–0.506 ms` (`0.152–0.506 ms` Opus). |
| **Physical Weak Wi-Fi Music Benchmark** ([`docs/validation-matrix.md`](docs/validation-matrix.md#compression-test-candidate-evidence-2026-10-20)) | iPad build 162, same 32 × 60 s matrix in weak Wi-Fi placement (`225/300 ms` budget) | **Opus 256 kbps @ 5 ms** cuts application wire bytes by **~90.3%** vs. Float32 PCM (`2,304,000 B` vs. `23,808,000 B` per 60 s); **192 kbps @ 10 ms** cuts **93.15%** (excludes QUIC/IP/ACK). iPad Opus decode p99 **`0.171–0.492 ms`** (`< 0.50 ms`). Source gaps (rep 1 / 2): Datagram Float32 `0.596% / 0.613%` (max `15 / 17.5 ms`); Datagram Opus 256 @ 5 ms `0.158% / 0.529%` (max `10 / 20 ms`); Reliable PCM & Opus 256 @ 5 ms `0.000% / 0.000%`, though late-session Wi-Fi bursts still caused `80–150 ms` gaps on 2 Opus 10 ms / 192 kbps Reliable rounds. |
| **2.4 GHz Wi-Fi Room vs. Router-Adjacent** | Build 99, 20 × 30 s rounds per location (`108,000` Datagram + `108,000` Reliable packets each) | Placing the iPad next to the router reduced Datagram packet loss by **68.64%** (`0.6731%` → `0.2111%`), Datagram P99 extra arrival delay `67.46 ms` → `32.21 ms` (max gap `1184.03 ms` → `258.92 ms`), and Reliable P99 extra arrival delay `45.88 ms` → `33.34 ms` (`0` lost packets). |
| **Offline Controller Simulation** ([`diagnostics/offline-transport.md`](diagnostics/offline-transport.md)) | 2,400 × 30 s synthetic cases at **`50 / 100 ms`** default budget (Swift `PlayoutController` + C++ `ReliableAudioLag`, excludes PHY/audio DSP) | `healthy`: **`0.000%`** unavailable source; `jitter` (adaptive Datagram / Reliable corrected): **`0.947%`** / **`1.278%`**; synthetic `weak_wifi`: **`8.386%`** Datagram — illustrating why `50/100 ms` suffices on healthy LAN while weak Wi-Fi benefits from auto-tuning upward. |

## Advanced Settings & Diagnostics

<details>
<summary><strong>Audio capture modes & PCM format limits</strong></summary>

- **Capture source**: HearPort defaults to **WASAPI Process Loopback** (excluding its own process tree), capturing system-wide app audio across output devices before Windows master volume or mute. If Process Loopback fails to start, it falls back to the default output device. You can switch explicitly via **Settings → Audio capture → Default output device** (or `--capture=process` / `--capture=endpoint` on the CLI sender); changing it restarts the sender.
- **PCM caps**: In Windows **Settings**, **PCM sample rate limit (Hz)** and **PCM bit depth limit** display your default output device's format as placeholders. Leave blank to follow Windows within HearPort's supported range, or enter a value to cap normal PCM output (e.g., capping 48 kHz / 24-bit to 16-bit sends 48 kHz / 16-bit stereo PCM). Opus uses its own settings, and receivers without variable PCM support use 48 kHz / Float32 PCM.

</details>

<details>
<summary><strong>Playback delay budgets</strong></summary>

- iPad **Playback** settings maintain separate **Network audio** and **USB audio** pages for transport mode, codec, normal target delay, and maximum total delay.
- Both routes start with a **50 ms** target and **100 ms** maximum budget (upgrades preserve any previous shared budget for the network route).
- These budgets cover end-to-end playback (transport, processing, and output reserve) rather than measured acoustic latency; the maximum sets how long a transient stall can be absorbed. Changes take effect on the next connection.

</details>

<details>
<summary><strong>Logs, diagnostics & benchmark tools</strong></summary>

- **Local-only storage**: Both endpoints keep ~4 MiB of ordinary runtime logs (1 MiB × 4 files) or ~128 MiB when detailed logging is enabled (16 MiB × 8 files; turning it off prunes older/oversized files). Detailed iPad logs include each auto-tuning observation, and iPad exports stream a fixed-length snapshot including USB listener/forwarder state.
- **Diagnostics panel**: Shows up to 2,000 recent in-memory entries (which does not truncate disk logs or exports) and provides synthetic compression-load tests plus real PCM/Opus music benchmarks from Windows.
- **Privacy note**: Logs and exported diagnostic reports are stored locally only, but can contain local hostnames, IP addresses, and port numbers — review them before sharing publicly.

</details>

## Documentation

| Guide | What it covers |
| --- | --- |
| [Windows Onboarding & Firewall](https://github.com/lsy223622/HearPort/blob/main/windows/installer/README.md) | Portable ZIP setup, USB device support, and Windows Firewall rules |
| [Connection Automation & Shortcuts](https://github.com/lsy223622/HearPort/blob/main/docs/connection-automation.md) | Auto-reconnect rules, built-in iPadOS App Shortcuts, URL kit, and verification matrix |
| [Compression & Music Benchmarks](https://github.com/lsy223622/HearPort/blob/main/docs/compression-tests.md) | Synthetic load & 32-round PCM/Opus music tests and analysis scripts |
| [Wire Protocol](https://github.com/lsy223622/HearPort/blob/main/protocol/README.md) | `hearport-v1.proto`, `HPUQ` USB framing, audio datagrams, and format negotiation |
| [Security Implementation](https://github.com/lsy223622/HearPort/blob/main/docs/security-implementation.md) | RFC 9382 SPAKE2 pairing, TLS SPKI pinning, and Credential Manager / Keychain storage |
| [Local Diagnostics & PLC](https://github.com/lsy223622/HearPort/blob/main/diagnostics/README.md) & [Offline Transport](https://github.com/lsy223622/HearPort/blob/main/diagnostics/offline-transport.md) | JSONL event schemas, offline music concealment (`music_plc.py`), and transport simulations |
| [Validation Matrix](https://github.com/lsy223622/HearPort/blob/main/docs/validation-matrix.md) & [Release Checklist](https://github.com/lsy223622/HearPort/blob/main/docs/release-checklist.md) | Automated, native build, and physical device verification records |

<a id="local-development-verification"></a>
## Building from Source

### Prerequisites (Windows Release Build)

- **Python** 3.11+
- **Rust / Cargo** 1.87+
- **CMake** 3.24+ and a **Visual Studio 2022 x64 Developer Shell** (with VC++ redistributables)
- **vcpkg** with `msquic:x64-windows` installed and `VCPKG_ROOT` pointing to your vcpkg checkout
- **Windows App Runtime 2.6.5 (x64)** and **Windows SDK C++/WinRT** tools
- **`nuget.exe`** on `PATH`

### Build, Test & Package (PowerShell)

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
> Local packages are for development verification and require a clean committed working tree. To distribute a matched pair, trigger both **Windows Release package** and **iOS receiver package tests** in GitHub Actions on the same commit (or pass `--ipa <path-to-ipa>` from that exact commit's workflow output to `scripts/package_release.py`). `package_release.py` emits a portable Windows ZIP, source archive, and `SHA256SUMS.txt`, rejecting Debug runtimes, missing DLLs, version mismatches, or non-empty target files.

## License

HearPort is licensed under the [GNU General Public License v3.0](LICENSE). See [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) for bundled third-party components (including Opus 1.6.1, MsQuic, and the Rust SPAKE2 provider dependencies).
