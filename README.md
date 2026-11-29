# Zetta Share (`com.xjay512.zettashare`)

Ultra-lightweight, offline phone-to-phone file transfer app (`minSdk 24`, `targetSdk 37`, `compileSdk 37`).
Zero ads, zero trackers, zero GMS/Firebase dependency.
Link base: `https://x-jay512.github.io/X-Jay/` (`p#<base64url>`).

## Modules
- `:core-protocol` — Pure Kotlin `OSP/1.0` framing, bootstrap codec, SAS & path security (no Android imports).
- `:core-transport` — Transport adapters (`LanTcp`, `WifiDirect`, `LocalOnlyHotspot`, etc.) and `ConnectionManager`.
- `:app` — Compose Material 3 UI, foreground service (`connectedDevice`), SQLite history, CameraX + ZXing QR, SAF/MediaStore.

## Documentation
- [PROTOCOL.md](PROTOCOL.md) — Complete `OSP/1.0` binary specification & test vectors.
- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) — Module graph, transport state machine, streaming pipeline.
- [docs/PERMISSIONS.md](docs/PERMISSIONS.md) — API 26–37 permission & toggle matrix.
- [docs/RISKS.md](docs/RISKS.md) — Platform risks, OEM quirks, emulator limitations.
- [docs/DEPENDENCIES.md](docs/DEPENDENCIES.md) — Verified dependency versions, measured sizes, 16 KB check.

## Build & Verify
```bash
# Pure-Kotlin protocol tests (works even without Android SDK):
./gradlew :core-protocol:test -PprotocolOnly=true

# Full Android build (requires Android SDK 37 + Build-Tools 36.0.0+):
./gradlew :core-protocol:test :app:assembleDebug
```
