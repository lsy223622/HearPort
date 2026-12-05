# HearPort for Android

The Android receiver uses the same HearPort v1 control messages, TLS identity, pairing and audio records as the Windows and iOS apps. It supports Android 8.0 and later on arm64 and x86-64. Open the `android` directory in Android Studio.

## Build

Use JDK 17 or newer, Gradle 8.13, Android SDK 36, NDK 28.2.13676358, Rust with `cargo-ndk`, CMake with Ninja, and the toolchain required by BoringSSL (Go and libclang) available to the build. The Gradle build generates Java Lite bindings from the repository's `protocol/hearport-v1.proto` and packages the Rust, QUIC, SPAKE2 and Opus library for both ABIs.

```powershell
rustup target add aarch64-linux-android x86_64-linux-android
cargo install cargo-ndk --locked
gradle -p android --gradle-user-home T:/temp/HearPort/android/gradle --project-cache-dir T:/temp/HearPort/android/project-cache :app:assembleDebug
```

On Windows the project puts app build outputs and Cargo targets in `T:/temp/HearPort/android` by default. Set `HEARPORT_ANDROID_CACHE` to place them elsewhere. Pass `-PhearportNdkVersion=<installed-version>` to use another installed NDK. In Android Studio, select the same Gradle user home when building from the IDE.

For an ARM64 phone APK, pass `-PhearportAbi=arm64-v8a`. The standard build includes both the phone and x86-64 emulator libraries.

## Connect

On the PC, start the current HearPort sender and open its pairing window. Choose the PC found on the local network, or enter the sender's address and port. Enter the six-digit code. Selecting **Remember this PC** enables future HMAC authentication with the saved pairing. On Windows versions with **Pair device**, each remembered receiver keeps its own pairing. **Allow simultaneous playback** is available in Windows Settings.

Use **Settings** to select **Automatic**, **Network only**, or **USB only**, and choose the latency and codec for each route. Automatic mode uses an authenticated USB route in preference to the network route for the same PC. Selecting **Disconnect** ends the session and pauses automatic reconnection. Audio continues through a Media3 media playback foreground service while the device is locked. The app requests audio focus and stops when the user ends the media session.

The last paired PC can reconnect when the app opens or the local network returns. Press and hold the app icon for route-specific connection shortcuts, Disconnect, and Connection details. Automation apps can open `hearport://connect`, `hearport://connect?route=network`, `hearport://connect?route=usb`, `hearport://disconnect`, `hearport://status`, or `hearport://mark`. You can also launch the `com.hearport.android.READ_STATUS` and `com.hearport.android.RECORD_TRIGGER` activity actions for a JSON response in the `result` extra. Android applies its normal foreground and lock-screen rules. A compatible media button can resume the last paired PC through Media3.

Tap the active connection to see its route, negotiated format, latency budget, and recent link timing. Hold a network computer or open its detail page to start network calibration. The result explains measured gaps and offers to apply validated parameters to the network profile. Android evaluates probe timing using its own playout model, so recommendations can differ from iPad measurements.

**Settings → Diagnostics** can save, share, or clear local logs. Logs retain connection events and counters and exclude audio and authentication material. The Windows Diagnostics page can also request timed playback diagnostics, network tests, or music comparisons. The receiver uploads reports to the authenticated sender and keeps unacknowledged reports for retry.

## Android Open Accessory on Windows

Build the Windows sender with this checkout for AOA. The Windows implementation uses WinUSB. It opens only interfaces that register the HearPort device interface GUID `{8FE8657C-4D45-46F0-83EA-768C4C88B35F}`. Provision a signed WinUSB binding for the chosen Android interface before accessory mode and for the AOA accessory interface after it re-enumerates. An interface-specific WinUSB INF can register the GUID using `DeviceInterfaceGUIDs`. AOA reports VID/PID `18D1:2D00` or `18D1:2D01`. On the latter composite device, target the accessory interface separately from the ADB interface.

Connect a USB data cable, unlock Android, and grant HearPort access when prompted. Choose **USB computer** for the initial pairing over the cable. Switch through **USB only** to check that the session works with Wi-Fi disconnected. The AOA path carries encrypted QUIC packets with the existing HPUQ wire framing. Pairing works over this path without USB debugging.

For a USB network-sharing connection, enable **USB tethering** in Android settings and enter the Windows USB adapter's IP address in HearPort. This is an IP connection and uses **Network only** or **Automatic** mode. Verify the Windows firewall permits the sender on that adapter.

References: [Android Open Accessory](https://source.android.com/docs/core/interaction/accessories/aoa), [Android accessory permission and I/O](https://developer.android.com/develop/connectivity/usb/accessory), [Microsoft WinUSB binding](https://learn.microsoft.com/windows-hardware/drivers/usbcon/automatic-installation-of-winusb).

## Native dependencies

Android builds include [quiche](https://github.com/cloudflare/quiche/tree/0.30.1), its bundled BoringSSL, [opusic-sys and its bundled libopus](https://docs.rs/crate/opusic-sys/0.7.6), and the existing [HearPort SPAKE2 provider](../security/spake2-provider/). Include their notices along with the AndroidX and Protobuf dependency notices when packaging a release.
