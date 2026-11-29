# Dependency Audit & Size Budget (Verified Nov 2026)

Target budgets:
- Delivered per-device download size (AAB split): **< 8 MB** (stretch goal: **< 5 MB**).
- Cold start: **< 1.0 s** on mid-range 4 GB RAM phone.
- Active transfer memory: **< 150 MB** flat regardless of file size.

All artifact sizes below were measured directly from Maven Central (`repo1.maven.org`) and Google Maven (`dl.google.com`) on `2026-11-27` (pre-R8 raw archive sizes; R8 full mode + resource shrinking + ABI/density AAB splitting reduce final per-device download size substantially).

---

## 1. Selected Production Dependencies

| Library | Version | Raw Archive Size | Purpose & Justification | Alternatives Rejected & Why |
|---|---|---:|---|---|
| `org.jetbrains.kotlin:kotlin-stdlib` | `2.4.21` | 1,809.9 KB JAR | Kotlin language runtime (bundled by AGP 9.5.3 / KGP) | Required by Kotlin. R8 strips unused stdlib classes heavily. |
| `org.jetbrains.kotlinx:kotlinx-coroutines-core` + `kotlinx-coroutines-android` | `1.11.0` | 1,540.1 KB + 17.4 KB | Structured concurrency, cancellation, `Flow` state & backpressure | Required by stack. |
| `androidx.compose:compose-bom` (`ui`, `foundation`, `material3`, `runtime`) | `2026.09.00` (Compose `1.12.1`, Material3 `1.4.0`) | `ui-android` 3,953.0 KB, `material3-android` 5,046.6 KB AARs (shared/shrunk heavily by R8) | Declarative Material 3 UI, RTL, `AndroidExternalSurface` for CameraX | Matches `compileSdk = 37` cleanly (`2026.11.01` requires `37.1`). **Excluded** `material-icons-extended` (saves tens of MB raw / ~1–2 MB post-R8; use inline `ImageVector`/vector drawables for ~10–15 icons). |
| `androidx.core:core-ktx` (`core`) | `1.19.1` | 5.4 KB + `core` 1,567.4 KB AAR | `ServiceCompat`, `ContextCompat`, edge-to-edge/insets, `FileProvider` | Essential AndroidX foundation. |
| `androidx.activity:activity-compose` | `1.13.0` | 140.9 KB AAR | `ComponentActivity`, Photo Picker & SAF `ActivityResultLauncher`, `BackHandler` | Essential for Compose + zero-permission pickers. |
| `androidx.lifecycle:lifecycle-runtime-compose` | `2.11.1` | 4.5 KB AAR (+ runtime) | `collectAsStateWithLifecycle`, lifecycle-aware camera/service binding | Minimal lifecycle bridge; no ViewModel library bloat needed if lightweight state holders are used. |
| `com.google.zxing:core` | `3.5.4` | 596.1 KB JAR | Pure Java QR encode (`QRCodeWriter`) & decode (`QRCodeReader`), zero `.so` files | ML Kit Barcode Scanning (requires GMS or bundles large native models); `zxing-android-embedded` (adds legacy View/Intent wrappers). |
| `androidx.camera:camera-core` | `1.7.0` | 1,241.6 KB AAR | CameraX `ImageAnalysis` + `Preview` pipeline; **16 KB page-size aligned** (fixed in 1.4.0+) | Camera2 manual boilerplate (~1,000+ lines fragile OEM quirks). |
| `androidx.camera:camera-camera2` (pulls `camera-camera2-pipe`) | `1.7.0` | 1,317.0 KB + 1,738.8 KB AAR | Camera2/CameraPipe backend | Required by CameraX. |
| `androidx.camera:camera-lifecycle` | `1.7.0` | 62.2 KB AAR | `ProcessCameraProvider` lifecycle binding | Minimal lifecycle glue (~62 KB). |
| `androidx.profileinstaller:profileinstaller` | `1.4.1` | 52.8 KB AAR | Delivers Baseline Profile AOT hints for `< 1 s` cold start | Tiny (~53 KB) and critical for Compose startup budget. |

### Intentionally Omitted Dependencies (and Measured Savings)
- **`camera-compose` (`1.7.0`)**: Rejected because its POM pulls `com.google.guava:guava:33.2.1-jre` (**2,979.8 KB** raw!) + `kotlinx-coroutines-guava` + `viewfinder-compose`. Using `camera-core` + `camera-lifecycle` + Compose `AndroidExternalSurface` (`Preview.SurfaceProvider`) only pulls `guava:listenablefuture:1.0` (~2 KB).
- **`camera-view` (`1.7.0`)**: Rejected because its POM pulls `camera-video:1.7.0`, `androidx.appcompat:appcompat:1.1.0`, and `androidx.fragment:fragment:1.1.0`.
- **`material-icons-extended`**: Explicitly banned; draw bespoke vector XMLs / minimal `ImageVector`s (~15 icons < 15 KB total).
- **DI (Hilt/Dagger/Koin), Serialization (Gson/Moshi/Kotlinx-Serialization), Room/SQLDelight, OkHttp/Ktor, Glide/Coil**: Rejected; hand-written binary codecs in `:core-protocol`, manual constructor injection, plain `SQLiteOpenHelper`, raw `SSLSocket`/`ServerSocket`, and system thumbnails (`ContentResolver.loadThumbnail` API 29+ / `ThumbnailUtils` fallback API 26–28) + `android.util.LruCache` keep APK lean and dependency surface auditable.
- **Google Play Services / Firebase**: Strictly zero GMS dependencies (works on de-Googled / Huawei / non-GMS phones).

---

## 2. Test & Tooling Dependencies (Not Shipped in Release AAB)

| Dependency | Version | Scope |
|---|---|---|
| `junit:junit` | `4.13.2` (375.6 KB) | `testImplementation` (`:core-protocol`, `:core-transport`, `:app`) |
| `org.jetbrains.kotlinx:kotlinx-coroutines-test` | `1.11.0` (102.8 KB) | `testImplementation` |
| `androidx.baselineprofile` Gradle plugin | `1.5.0` | Phase 7 Baseline Profile generation module (`:baselineprofile`, not packaged in release APK) |

---

## 3. Native `.so` & 16 KB Page-Size Audit

- Observed native `.so` binaries inside `app-debug.apk` (across `arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64`):
  - `libandroidx.graphics.path.so` (from `androidx.graphics:graphics-path` pulled by Compose)
  - `libimage_processing_util_jni.so` (`androidx.camera:camera-core:1.7.0`)
  - `libsurface_util_jni.so` (`androidx.camera:camera-core:1.7.0`)
- All other libraries (`kotlin-stdlib`, `coroutines`, `zxing:core`, `core-ktx`, `profileinstaller`) are pure JVM/ART bytecode with zero native `.so` files.
- Phase 0 check: `zipalign -c -P 16 -v 4 app-debug.apk` reported `Verification successful` for all `.so` entries. Phase 7 gate will also verify ELF `PT_LOAD` `p_align >= 0x4000` inside each `.so` and final AAB per-device download size.

---

## 4. Measured Phase 0 Baseline & Projected Release AAB Size

- Phase 0 universal unminified `app-debug.apk` (all 4 ABIs, zero R8): **13.44 MB**.
- Phase 0 `app-release.aab` (R8 full mode + resource shrinking, before Phase 1 wires CameraX/ZXing code paths): **2.06 MB**.
- Projected Phase 1–7 per-device AAB download size once CameraX + ZXing + transfers are active: **< 8 MB** budget (stretch **< 5 MB** — re-measured on every phase).
