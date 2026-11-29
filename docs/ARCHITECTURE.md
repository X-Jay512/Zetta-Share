# Architecture Plan (Phase 0)

## 1. Module Graph & Responsibility Boundaries

```
              ┌───────────────────────┐
              │         :app          │
              │ Compose UI, Service,  │
              │ SQLite, SAF/Media,    │
              │ CameraX/ZXing, Web    │
              └──────────┬────────────┘
                         │ depends on
         ┌───────────────┴───────────────┐
         ▼                               ▼
┌─────────────────┐             ┌──────────────────┐
│ :core-transport │────────────▶│  :core-protocol  │
│ Radio adapters, │ depends on  │ Pure Kotlin JVM, │
│ TLS sockets,    │             │ zero Android deps│
│ ConnectionMgr   │             │ Framing, Security│
└─────────────────┘             └──────────────────┘
```

- **`:core-protocol`** (Pure Kotlin JVM library, zero Android imports):
  - `OSP/1.0` binary framing codec (`FrameHeader`, `ProtocolFrame`, strict size bounds before buffer allocation).
  - Compact bootstrap payload (`BootstrapPayload` encode/decode for `OSP1` binary and URI fragment).
  - Commit-then-reveal SAS math, constant-time token comparison, path traversal & filename sanitizer.
  - Streaming pipeline abstractions (`DuplexChannel`, `BufferPool`, single-pass hashing stream engine, resume offset verification, protocol state machine).
  - Runs fast deterministic unit & fuzz tests on JVM (`./gradlew :core-protocol:test`).
- **`:core-transport`** (Android library module):
  - Defines `TransportAdapter`:
    - `val priority: Int`
    - `fun isSupported(): Boolean`
    - `fun missingRequirements(): List<TransportRequirement>` (missing permissions, Wi-Fi/Location toggles, VPN conflict)
    - `suspend fun host(session: HostingSession): TransportHostHandle` (returns `List<TransportCandidate>`)
    - `suspend fun connect(candidate: TransportCandidate, timeoutMs: Long): DuplexChannel`
    - `suspend fun close()`
  - One adapter per transport (added incrementally by phase):
    1. `LanTcpTransport` (Phase 1): `ServerSocket`, `NsdManager` (`_osp1._tcp.`), UDP multicast fallback with `MulticastLock`, manual IP:port, quick RTT/throughput probe, 1.5 s connect timeout for router client isolation.
    2. `WifiDirectTransport` (Phase 2): API 29+ `WifiP2pConfig.Builder` (`DIRECT-xy`, random passphrase, 5 GHz -> `GROUP_OWNER_BAND_AUTO` fallback); API 24–28 `discoverPeers`/`connect`; explicit `Network.bindSocket()` (available API 23+).
    3. `LocalHotspotTransport` (Phase 2): `WifiManager.startLocalOnlyHotspot` (API 26+ only: `getSoftApConfiguration` API 30+ / `getWifiConfiguration` API 26–29) + joiner `WifiNetworkSpecifier` (API 29+) or manual Wi-Fi QR/passphrase (API 24–28); explicit `Network.bindSocket`. On API 24–25 hosting is unsupported, so peer hosts or Wi-Fi Direct / LAN TCP is used.
    4. `WifiAwareTransport` (Phase 6, optional feature flag): API 29+ when `FEATURE_WIFI_AWARE` and `WifiAwareManager.isAvailable`.
    5. `BluetoothTransport` (Phase 6, feature flag): L2CAP CoC (API 29+) / RFCOMM fallback (handling Android 17 `read() == -1` cleanly), pre-transfer ETA warning.
    6. `UsbAoaTransport` (Phase 6, experimental feature flag): AOA host/accessory probe prototype.
  - `ConnectionManager`:
    - Priority-sorted candidate evaluator with structured per-candidate failure telemetry (`CandidateFailure(transportType, stage, reasonCode, elapsedMs)` — zero PII/tokens/filenames for Connection Doctor export).
    - Timeout, coroutine cancellation, and deterministic `try/finally` radio/lock teardown.
  - `TlsChannelFactory`:
    - Per-install ECDSA P-256 identity keypair & self-signed X.509 certificate stored in app-private storage / Android Keystore.
    - TLSv1.3 (API 29+) / TLSv1.2 (API 24–28) `SSLSocket` / `SSLServerSocket` bound explicitly to the transport's `Network` (`network.socketFactory` or `network.bindSocket(socket)`).
    - Leaf cert SHA-256 pinning `TrustManager` (never trust-all) for QR/NFC, or cert-fingerprint extraction for SAS commit-then-reveal.
- **`:app`** (Android Application):
  - Jetpack Compose + Material 3 UI (Arabic RTL + English, Light/Dark, dynamic & accessible large targets, no `material-icons-extended`).
  - Minimal Home (`ابعت` / `استقبل` + compact History & Settings).
  - CameraX (`camera-core` + `camera-camera2` + `camera-lifecycle` rendered via Compose `AndroidExternalSurface`) + `com.google.zxing:core` analyzer on a dedicated single-thread executor.
  - `TransferForegroundService` (`android:foregroundServiceType="connectedDevice"`, `ServiceCompat.startForeground`) holding `WakeLock` + `WifiLock(WIFI_MODE_FULL_LOW_LATENCY)` solely while active, released in `finally`.
  - Plain `SQLiteOpenHelper` database (`history.db`): `transfers`, `transfer_items`, `partial_resume_state`, `trusted_devices` (no Room/ORM size overhead).
  - Media picking: Android Photo Picker (`PickMultipleVisualMedia`) + SAF (`OpenDocument`, `OpenMultipleDocuments`, `OpenDocumentTree`) + Share Sheet (`ACTION_SEND`, `ACTION_SEND_MULTIPLE`) + SAF "Send Originals" fallback + persistent URI permissions when granted.
  - Media saving: `MediaStore.Downloads` with `IS_PENDING = 1 -> 0` under `Downloads/[APP_NAME]/` on API 29+, and safe `Environment.DIRECTORY_DOWNLOADS/[APP_NAME]` collision-free file creation on API 24–28.
  - Embedded HTTP Web Mode server (Phase 5): tiny plain-socket HTTP/1.1 server (< 30 KB inline bilingual HTML/JS), per-browser approval, random URL token, HTTP `Range` resume, explicit plain-HTTP warning banner.

---

## 2. Bootstrap vs. Data Transport Separation

```
Bootstrap (Discovery + Trust Establishment)
  ├── QR Code (primary, bidirectional: Receive shows OR Send shows)
  ├── NFC HCE / ReaderMode (Phase 4)
  ├── Nearby Radar: BLE rotating random ID + GATT + mDNS + SAS (Phase 4)
  └── Manual IP:Port + SAS (Phase 1/4)
          │
          ▼ produces BootstrapSession(peerCertFp / sasMode, token, List<TransportCandidate>)
ConnectionManager State Machine
  ├── 1. LanTcpTransport (1.5 s probe; zero disruption to user Wi-Fi)
  ├── 2. WifiDirectTransport (API 29+ DIRECT-xy + 5 GHz / Auto; API 26-28 peers)
  ├── 3. LocalHotspotTransport (LocalOnlyHotspot + WifiNetworkSpecifier / manual)
  ├── 4. WifiAwareTransport (optional API 29+)
  └── 5. BluetoothTransport (last resort, flagged) / 6. UsbAoaTransport (experimental)
          │
          ▼ establishes DuplexChannel (TLS-wrapped Socket)
Protocol Session (OSP/1.0)
  └── HELLO -> [SAS AUTH_REVEAL/CONFIRM] -> OFFER -> ACCEPT (resume?) -> DATA/FILE_END <-> ACK
```

- When the **Receive** screen opens, the host prepares LAN TCP immediately (plus Wi-Fi Direct / LocalOnlyHotspot group when enabled or requested) and refreshes the QR payload whenever candidates change; unused hosting listeners are torn down immediately once a transport connects or the screen closes.
- **Throughput Probe**: Over existing LAN, run a lightweight post-handshake throughput probe (or measure first transfer window). If throughput is below threshold (e.g. `< 4 MB/s`) on a large batch (`>= 100 MB`), surface a one-tap suggestion to switch to Wi-Fi Direct.

---

## 3. Performance & Memory Architecture

- **Buffer Pool**: Pre-allocated bounded pool (e.g., 4–6 reusable `ByteArray(262_144)` / direct `ByteBuffer` slots = ~1.5 MB total). Zero per-chunk allocations during `DATA` read/write loops.
- **Dispatchers**:
  - `diskIoDispatcher`: dedicated single/2-thread pool for sequential storage reads/writes (`ContentResolver` / `FileChannel`) so storage stalls never starve UI or heartbeats.
  - `socketIoDispatcher`: dedicated I/O dispatcher for TLS socket read/write + `BufferedOutputStream`/direct framing.
  - `uiProgress`: throttled via `sample(200)` / timestamp gate (`<= 5 updates/sec`).
- **Single-Pass Hashing**: `MessageDigest.getInstance("SHA-256")` updated inline as bytes flow into/out of the buffer pool.
- **Memory Target**: Flat `< 150 MB` PSS regardless of whether transferring a 10 GB file or 5,000 small files (critical both for performance budget and Android 17 `MemoryLimiter` enforcement).
- **Benchmark Screen (Debug build)**: Isolated measurement tabs for:
  1. Sequential disk read speed (`256 KB` buffers)
  2. Sequential disk write speed (`MediaStore` / app cache)
  3. Raw socket loopback/peer throughput (`1` vs `2–4` streams, socket buffer sizes `256 KB`–`2 MB`)
  4. Full TLS + SHA-256 + framing pipeline throughput (target `>= 80%` of raw socket throughput).

---

## 4. Phased Roadmap

- **Phase 0 (Current)**: Architecture, risks, `PROTOCOL.md` draft, permission matrix, dependency size audit, compiling `:core-protocol` + skeleton modules.
- **Phase 1**: Full `OSP/1.0` framing + TLS pinning + `LanTcpTransport` (`ServerSocket`, `NsdManager`, UDP multicast fallback, manual IP:port) + QR encode/scan (`ZXing` + `CameraX`) + Photo Picker/SAF + MediaStore `IS_PENDING` save + basic Send/Receive/Benchmark UI + JVM loopback & fuzz tests.
- **Phase 2**: `WifiDirectTransport`, `LocalHotspotTransport`, `Network.bindSocket()`, `ConnectionManager` automatic fallback, Wi-Fi/Location/VPN/Hotspot Fix Cards.
- **Phase 3**: `TransferForegroundService` (`connectedDevice`), SQLite history + trusted devices + partial-file auto-resume, Share Sheet target, folder tree preservation, text/clipboard/vCard sharing.
- **Phase 4**: NFC HCE + ReaderMode, Nearby Radar (BLE rotating ID + GATT + mDNS merge) + commit-then-reveal 6-digit SAS, Connection Doctor scrubbed log export.
- **Phase 5**: Embedded HTTP Web Mode (`< 30 KB` bilingual web UI, HTTP Range, browser approval, idle auto-stop, explicit plain-HTTP notice).
- **Phase 6**: Feature-flagged experiments (Bluetooth L2CAP/RFCOMM with ETA, Wi-Fi Aware, USB AOA prototype, App Sharing build flavor, multi-receiver benchmark 1 vs N).
- **Phase 7**: 1 vs 2–4 stream tuning (`>= 15%` rule), R8 full mode + resource shrinking + Baseline Profile + AAB size audit (`< 8 MB`, stretch `< 5 MB`), accessibility & RTL audit, release build.
- **Phase 8**: iOS Swift/SwiftUI architecture & feasibility document grounded in `PROTOCOL.md` and Apple `Network.framework` / `NEHotspotConfiguration` / iOS 26 Wi-Fi Aware spike notes.
