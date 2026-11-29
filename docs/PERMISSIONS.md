# Permission & System-Toggle Matrix (minSdk 24 / targetSdk 37)

Principles:
1. **Zero upfront permission dump**: Request each permission only when the user enters the feature that needs it, preceded by a one-line Egyptian Arabic rationale.
2. **No dead ends**: Denying any optional permission degrades automatically to another bootstrap/transport method or displays a one-tap Fix Card (never blocks the whole app).
3. **Forbidden permissions**: Never request `MANAGE_EXTERNAL_STORAGE` or `QUERY_ALL_PACKAGES`.

| Permission / Toggle | API Levels | Feature / Transport | Kind | Behavior if Denied / Disabled |
|---|---|---|---|---|
| `INTERNET` | 24+ | Local TCP sockets, HTTP Web Mode server | Normal (install-time) | Always granted. |
| `ACCESS_NETWORK_STATE`, `CHANGE_NETWORK_STATE` | 24+ | Bind sockets to non-internet Wi-Fi `Network`, `WifiNetworkSpecifier`, FGS `connectedDevice` prerequisite | Normal (install-time) | Always granted. |
| `ACCESS_WIFI_STATE`, `CHANGE_WIFI_STATE` | 24+ | LAN info, Wi-Fi Direct, LocalOnlyHotspot (26+), Wi-Fi Aware, `WifiLock`, FGS `connectedDevice` prerequisite | Normal (install-time) | Always granted. |
| `CHANGE_WIFI_MULTICAST_STATE` | 24+ | `MulticastLock` for UDP multicast discovery fallback (`LanTcpTransport`) and FGS prerequisite | Normal (install-time) | Always granted. |
| `ACCESS_LOCAL_NETWORK` | **37+** | LAN TCP sockets, `NsdManager` mDNS discovery, UDP multicast fallback, Web Mode LAN server | **Runtime** (Nearby group; requires Play Console declaration) | Degrade LAN discovery/connect; show Fix Card ("اسمح بالوصول للشبكة المحلية") or auto-fallback to Wi-Fi Direct / LocalOnlyHotspot. |
| `NEARBY_WIFI_DEVICES` (`usesPermissionFlags="neverForLocation"`) | **33+** | Wi-Fi Direct (`createGroup`, `discoverPeers`, `connect`), `LocalOnlyHotspot`, `WifiAware` | **Runtime** (Nearby group) | Skip Wi-Fi Direct / Hotspot / Aware hosting & joining; keep LAN TCP, QR over LAN, Web Mode (if LAN allowed), or Bluetooth fallback; show Fix Card. |
| `ACCESS_FINE_LOCATION` (`maxSdkVersion="32"`) | **24–32** | Wi-Fi Direct, LocalOnlyHotspot (26–32), Wi-Fi Aware (29–32), BLE Radar (24–30) | **Runtime** | On API 24–32, skip Wi-Fi Direct / Hotspot / BLE discovery; continue using existing LAN TCP + QR + Manual IP:port; show Fix Card. |
| **System Location Toggle** (`LocationManager.isLocationEnabled`) | **24–32** (and **33+** specifically for `WifiP2pManager.discoverPeers` / `discoverServices`) | Classic Wi-Fi Direct peer discovery (API 24–28) & service discovery | System Setting (not a runtime permission) | Prefer credentialed `WifiP2pConfig.Builder` (`DIRECT-xy`, API 29+) or `LocalOnlyHotspot` (26+) which avoid `discoverPeers`; if classic discovery is needed, show one-tap Fix Card to Location settings. |
| `BLUETOOTH_SCAN` (`neverForLocation`), `BLUETOOTH_CONNECT`, `BLUETOOTH_ADVERTISE` | **31+** | Nearby Radar (BLE advertise + GATT), Bluetooth L2CAP/RFCOMM fallback | **Runtime** (Nearby group) | Disable Radar/BT transport cleanly; keep QR, NFC, LAN, Wi-Fi Direct, Hotspot. |
| `BLUETOOTH`, `BLUETOOTH_ADMIN` (`maxSdkVersion="30"`) | **24–30** | Nearby Radar (BLE), Bluetooth RFCOMM fallback | Normal (API ≤ 30) + `ACCESS_FINE_LOCATION` | If Location denied on API 24–30, disable BLE Radar; keep QR / LAN / Hotspot. |
| `CAMERA` | 24+ | In-app QR scanner | **Runtime** | Show "Open Settings" Fix Card; offer **Reverse QR** (show QR on this phone for the other phone to scan!), NFC tap, Radar, or Manual IP:port. |
| `NFC` + `<uses-feature android:name="android.hardware.nfc" android:required="false" />` | 24+ | NFC HCE + ReaderMode bootstrap (Phase 4) | Normal (install-time) | Hidden/skipped gracefully if device lacks NFC hardware or NFC toggle is off (Fix Card to NFC Settings if turned off). |
| `POST_NOTIFICATIONS` | **33+** | Foreground Service transfer progress & Cancel action | **Runtime** | Explain notification shows transfer progress & Cancel; if denied, `connectedDevice` Foreground Service still runs, and in-app banner warns user notification is hidden + offers one-tap enable. |
| `FOREGROUND_SERVICE` & `FOREGROUND_SERVICE_CONNECTED_DEVICE` | 28+ / **34+** | Background-safe active transfer (`connectedDevice` API 29+/34+, classic `startForeground` API 24–28) | Normal (API 34+ requires manifest prerequisite e.g. `CHANGE_WIFI_STATE`) | Always granted when prerequisite manifest permission exists; checked before `startForeground`. |
| `WAKE_LOCK` | 24+ | Prevent CPU sleep mid-transfer (released in `finally`) | Normal (install-time) | Always granted. |
| `WRITE_EXTERNAL_STORAGE` (`maxSdkVersion="28"`) | **24–28** | Save received files to `Downloads/[APP_NAME]/` on Android 7–9 | **Runtime** (API 24–28 only) | If denied on API 24–28, save to `getExternalFilesDir(DIRECTORY_DOWNLOADS)` and warn user, or request permission with Fix Card. API 29+ uses `MediaStore` (`IS_PENDING`) with **zero storage permission**. |
| Photo Picker (`PickMultipleVisualMedia`) & SAF (`OpenMultipleDocuments` / `OpenDocumentTree`) | 24+ | Pick photos, videos, files, and folders (`PickVisualMedia` auto-falls back to `GET_CONTENT`/`OPEN_DOCUMENT` on API < 30) | **Zero storage permission** | No runtime storage permission requested; persists URI grants (`takePersistableUriPermission`) where supported for resume. |
| `REQUEST_INSTALL_PACKAGES` + `<queries>` (`MAIN`/`LAUNCHER`) | **App-Sharing Flavor Only** | Optional APK install via `PackageInstaller` after user confirmation (Phase 6 flavor) | Special App Access (Play Store declaration required) | Never included in Play core build flavor; if denied in app-sharing flavor, received APKs are simply saved in Downloads like any file. |

---

## Manifest Verification Checklist (Implemented in `:app` & `:core-transport`)
- `<uses-permission android:name="android.permission.ACCESS_LOCAL_NETWORK" />` (API 37+)
- `<uses-permission android:name="android.permission.NEARBY_WIFI_DEVICES" android:usesPermissionFlags="neverForLocation" />`
- `<uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" android:maxSdkVersion="32" />`
- `<uses-permission android:name="android.permission.BLUETOOTH_SCAN" android:usesPermissionFlags="neverForLocation" />`
- `<uses-permission android:name="android.permission.BLUETOOTH_CONNECT" />`
- `<uses-permission android:name="android.permission.BLUETOOTH_ADVERTISE" />`
- `<uses-permission android:name="android.permission.BLUETOOTH" android:maxSdkVersion="30" />`
- `<uses-permission android:name="android.permission.BLUETOOTH_ADMIN" android:maxSdkVersion="30" />`
- `<uses-permission android:name="android.permission.WRITE_EXTERNAL_STORAGE" android:maxSdkVersion="28" />`
- `<uses-permission android:name="android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE" />`
- `<service ... android:foregroundServiceType="connectedDevice" android:exported="false" />`
