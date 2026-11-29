# Risk Register & Platform Verification Notes (November 2026)

## 1. Verified Platform Facts (Checked Nov 2026 Official Docs)

| Area | Verified Fact | Architectural Impact |
|---|---|---|
| **Android 17 (`API 37`) Local Network** | Apps targeting API 37+ have local network access (TCP/UDP, mDNS, `.local`) **blocked by default** unless `ACCESS_LOCAL_NETWORK` runtime permission is granted (or `NsdManager` `DiscoveryRequest.FLAG_SHOW_PICKER` is used for single-device selection). Play Store requires declaration for `ACCESS_LOCAL_NETWORK`. | Declare `ACCESS_LOCAL_NETWORK` on day one; request it only when entering LAN/Web/Manual flows; explain in Arabic; degrade to Wi-Fi Direct / Hotspot if denied. |
| **Android 17 (`API 37`) RFCOMM `read()`** | For apps targeting API 37+, `BluetoothSocket.getInputStream().read()` on a closed RFCOMM socket returns `-1` instead of throwing `IOException`. | Bluetooth adapter read loop MUST treat `-1` as clean EOF and exit immediately (prevents infinite spin / battery drain). |
| **Android 17 (`API 37`) Memory Limiter** | System enforces per-process RAM limits tied to device RAM (`MemoryLimiter` in `ApplicationExitInfo`). | Bounded `256 KB` buffer pool + thumbnail `LruCache` cap keeps transfer PSS flat `< 150 MB`. |
| **Android 16 (`API 36`) Enforcement** | Google Play requires `targetSdk >= 36` (Aug 31, 2026+). `windowOptOutEdgeToEdgeEnforcement` disabled (mandatory edge-to-edge). Predictive back (`OnBackInvokedDispatcher`) enforced. `NETWORK_STATE_CHANGED_ACTION` no longer includes `EXTRA_SSID`/`EXTRA_BSSID`; non-SDK reflection on connectivity/hotspot blocked. | Compose edge-to-edge insets on every screen; `BackHandler` / `OnBackInvokedCallback` for cancelling active setups; use `WifiP2pManager.getConnectionInfo()` instead of broadcast extras; zero hidden API reflection. |
| **Android 13–15 (`API 33–35`) Permissions** | `NEARBY_WIFI_DEVICES` + `neverForLocation` covers `WifiP2pManager` (`discoverPeers`, `createGroup`, `connect`, etc.), `startLocalOnlyHotspot`, and `WifiAware`. **However**, `WifiP2pManager.discoverPeers()` and `discoverServices()` STILL require the system **Location Mode toggle ON**. | Separate runtime permission checks from system Location toggle checks on API 24–32 (and for API 24–28 P2P `discoverPeers` / discovery). Surface a dedicated "Turn on Location" Fix Card when required. |
| **Foreground Service (`API 34+`)** | `foregroundServiceType="connectedDevice"` + `FOREGROUND_SERVICE_CONNECTED_DEVICE` requires at least one prerequisite permission (`CHANGE_WIFI_STATE`, `CHANGE_NETWORK_STATE`, `CHANGE_WIFI_MULTICAST_STATE`, `NFC`, or Bluetooth/USB runtime grant) before `startForeground()`. | Manifest declares `CHANGE_WIFI_STATE`, `CHANGE_NETWORK_STATE`, `CHANGE_WIFI_MULTICAST_STATE`; use `ServiceCompat.startForeground(..., FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)`. |
| **16 KB Page Sizes (`API 35+`)** | CameraX native JNI (`libimage_processing_util_jni.so`) fixed 16 KB alignment in `1.4.0+`. | Use CameraX `1.7.0`; verify all `.so` files in AAB with `zipalign`/ELF alignment check in Phase 7. |
| **`WifiLock` (`API 34+`)** | `WIFI_MODE_FULL_HIGH_PERF` deprecated in API 34 and mapped to `WIFI_MODE_FULL_LOW_LATENCY` (API 29+). | Use `WIFI_MODE_FULL_LOW_LATENCY` on API 29+, `WIFI_MODE_FULL_HIGH_PERF` only on API 24–28. |
| **Android 7.x (`API 24–25`) Guards** | `LocalOnlyHotspot` and `NotificationChannel` require API 26+. `Network.bindSocket()` is supported from API 23+. | `LocalHotspotTransport.isSupported()` returns `false` for hosting on API 24–25 (falls back to Wi-Fi Direct / LAN / manual hotspot join); guard `NotificationChannel` on API 26+. |

---

## 2. Technical & OEM Risks

| ID | Risk | Likelihood / Impact | Mitigation & Real-Device Validation Plan |
|---|---|---|---|
| **R1** | **OEM Wi-Fi Direct System Dialogs & Passphrase Rejection** (Xiaomi HyperOS/MIUI, Oppo/Realme ColorOS, Infinix/Tecno, Samsung OneUI): `WifiP2pConfig.Builder` with custom `DIRECT-xy` SSID/passphrase may trigger OS confirmation popups or fail on 5 GHz on some chipsets. | High / High | Retry 5 GHz -> `GROUP_OWNER_BAND_AUTO` automatically; log exact failure code; document per-OEM behavior on real pairs in Phase 2; fall back seamlessly to `LocalOnlyHotspot`. |
| **R2** | **Router Client Isolation (AP Isolation)** on public/university/corporate Wi-Fi silently drops peer-to-peer TCP/mDNS packets. | High / Medium | Fast `1.5 s` TCP connect probe timeout in `LanTcpTransport`; log `LAN_ISOLATED_OR_TIMEOUT` and immediately advance `ConnectionManager` to Wi-Fi Direct / LocalOnlyHotspot. |
| **R3** | **Mobile Data or Active VPN Hijacking Peer Sockets**: Android prefers cellular or VPN interface when Wi-Fi Direct / LocalOnlyHotspot reports `NO_INTERNET`. | High / High | Bind every peer socket explicitly via `Network.bindSocket(socket)` or `network.socketFactory` obtained from `ConnectivityManager.NetworkCallback`; detect active `TRANSPORT_VPN` and display one-tap VPN Fix Card. |
| **R4** | **STA+AP Concurrency Limits on Budget / Older Devices** (API 26–28 or single-band radios): Calling `startLocalOnlyHotspot` may fail with `ERROR_INCOMPATIBLE_MODE` if hotspot/tethering is active or radio cannot share STA+AP. | Medium / High | Catch `onFailed(reason)`, tear down cleanly, surface "Hotspot conflict" Fix Card or swap host/client role (reverse QR!). |
| **R5** | **Photo Picker Stripping Original Filenames / EXIF / Motion Video** on some OEMs or cloud-backed providers. | Medium / Medium | Verify `DISPLAY_NAME` & byte size in Phase 1; provide explicit one-tap **"Send Originals (Files)"** button opening SAF (`ACTION_OPEN_DOCUMENT`) alongside Photo Picker. |
| **R6** | **Android Open Accessory (AOA) Between Two Phones**: Requires one phone in USB Host (OTG) mode supplying bus power and custom control transfers (`0x2D00`/`0x2D01`), which many OEM USB-C controllers reject or refuse power role swap on. | High / Low (Experimental) | Keep behind Phase 6 experimental feature flag; prototype on 2 real phones first; rely on USB Tethering via `LanTcpTransport` as the reliable wired path. |
| **R7** | **iOS 26+ Wi-Fi Aware Cross-Platform Interop**: Apple added Wi-Fi Aware in iOS 26 (`com.apple.developer.wifi-aware`), but Android NAN ↔ iOS Wi-Fi Aware protocol/pairing interoperability is **not verified** in public docs. | High / Low (Future) | Treat as experimental spike only in Phase 8; design iOS Phase 8 around Bonjour/LAN, Android hotspot join (`NEHotspotConfiguration` / Wi-Fi QR), iPhone hotspot join, and Web Mode. |
| **R8** | **Download Size Creep (< 8 MB / 5 MB stretch)**: Compose Material3 + CameraX transitive deps (`guava`, `camera-video`, `appcompat`) can bloat APK/AAB. | Medium / High | Verified exact POM dependencies in Phase 0: exclude `camera-view`, `camera-compose` (pulls `guava-jre` ~3 MB), and `material-icons-extended`; use `camera-core` + `camera-camera2` + `camera-lifecycle` + `AndroidExternalSurface` + R8 full mode + resource shrinking + AAB splits. |

---

## 3. What Emulators Cannot Validate (Must Be Tested on 2 Real Phones)

Emulators **cannot** validate:
- Real Wi-Fi Direct (`WifiP2pManager`), 5 GHz band negotiation, or OEM acceptance dialogs.
- `LocalOnlyHotspot` + `WifiNetworkSpecifier` system sheet and non-internet `Network.bindSocket()` routing vs cellular data.
- Wi-Fi Aware NAN discovery and NDP data paths.
- BLE advertising/scanning, GATT throughput, and Bluetooth L2CAP/RFCOMM radios.
- NFC HCE / ReaderMode RF field exchange.
- USB OTG / AOA power & host/accessory enumeration.
- Real router client isolation, background OEM battery killers (MIUI/ColorOS/OneUI), thermal throttling, and real NAND disk speeds on 10 GB / 5,000-file runs.
