# OfflineShare Wire & Bootstrap Protocol Specification (`OSP/1.0`)

Status: **Draft v1.0 (Phase 0)** — target implementation in `:core-protocol` (pure Kotlin, zero Android dependencies) and future Swift client (`Phase 8`).

All multi-byte integers are **unsigned big-endian** (network byte order) unless explicitly marked `int64` (two's complement big-endian). Strings are **UTF-8** without NUL terminators.

---

## 1. Security Model & Transport Layer

1. **TLS Requirement**:
   - Every app-to-app control and data stream MUST run inside TLS (`TLSv1.3` on API 29+ / modern OS; `TLSv1.2` fallback on API 24–28 with AEAD cipher suites only, e.g., `TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256`, `TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384`, `TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256`).
   - Both peers possess a per-install ECDSA P-256 identity keypair and self-signed X.509 certificate.
   - **Never** use a trust-all `TrustManager` or skip peer certificate verification.
   - Wi-Fi Direct, LocalOnlyHotspot, BLE, and LAN credentials are treated as exposed to nearby observers; confidentiality and peer authentication come strictly from the TLS + application-layer handshake.
2. **Authentication Modes**:
   - **QR / NFC Bootstrap (`AUTH_TOKEN = 0x01`)**:
     - The bootstrap payload carries the host certificate's 32-byte `SHA-256` DER fingerprint (`certFingerprintSha256`) and a 128-bit CSPRNG one-time `token`.
     - The client pins `certFingerprintSha256` during the TLS handshake (verifies exact match on the server leaf certificate's DER-encoded `SHA-256`).
     - Inside TLS, the client sends `token` in `HELLO`. The host validates `token` in constant time, verifies expiry (`<= 120 s`), and **invalidates it immediately upon first use** (whether accepted or rejected after mismatch threshold).
   - **Radar / Manual IP:Port (`AUTH_SAS_COMMIT = 0x02`)**:
     - Both peers exchange self-signed certificates inside TLS (extracting `fpA` = SHA-256 of initiator cert DER, `fpB` = SHA-256 of responder cert DER, and TLS `tls-exporter` / session transcript binding where available, or both cert fingerprints).
     - Commit-then-reveal prevents an active MITM from grinding a matching 6-digit Short Authentication String (SAS):
       1. Initiator (Peer A) picks CSPRNG 32-byte `nonceA`, computes `commitA = SHA-256(nonceA)`, and sends `HELLO` with `authMode = 0x02` and `authMaterial = commitA`.
       2. Responder (Peer B) picks CSPRNG 32-byte `nonceB` and sends `HELLO` with `authMode = 0x02` and `authMaterial = nonceB`.
       3. Initiator sends `AUTH_REVEAL (0x02)` containing `nonceA`.
       4. Peer B verifies `SHA-256(nonceA) == commitA`.
       5. Both peers compute:
          `sasDigest = SHA-256("OSPv1-SAS" || nonceA || nonceB || fpA || fpB)`
          `sasCode = uint32_be(sasDigest[0..3]) % 1_000_000` formatted as 6 zero-padded decimal digits (`000000`–`999999`).
       6. Both users visually confirm the same 6-digit code and tap Confirm (`AUTH_CONFIRM (0x03)`). Any transfer frame before auth completion MUST close the connection with `ERR_UNAUTHENTICATED`.

---

## 2. Bootstrap Binary Payload (`OSP1`)

Used identically by **QR**, **NFC HCE/NDEF**, and **BLE GATT detail characteristic**.

### 2.1 Binary Layout

| Offset / Field | Type | Size | Notes |
|---|---|---:|---|
| `magic` | ASCII | 4 | Fixed `"OSP1"` (`0x4F 0x53 0x50 0x31`) |
| `version` | `uint8` | 1 | `0x01` |
| `flags` | `uint8` | 1 | Bit 0: `1` = issuer is Receiver hosting, `0` = issuer is Sender hosting (reverse QR). Bits 1–7: reserved (`0`) |
| `sessionId` | `bytes` | 16 | CSPRNG UUID bytes |
| `token` | `bytes` | 16 | 128-bit CSPRNG one-time auth token |
| `certFingerprintSha256` | `bytes` | 32 | SHA-256 of host X.509 DER certificate |
| `expiryEpochSec` | `uint64` | 8 | Unix UTC seconds (`now + 120`) |
| `nicknameLen` | `uint8` | 1 | `1..48` |
| `nicknameUtf8` | `bytes` | `nicknameLen` | Device display name |
| `candidateCount` | `uint8` | 1 | `1..8` |
| `candidates[...]` | `Candidate[]` | var | Ordered by priority |

Each `Candidate` record:

| Field | Type | Size | Notes |
|---|---|---:|---|
| `type` | `uint8` | 1 | `0x01` LAN IPv4 TCP, `0x02` LAN IPv6 TCP, `0x03` Wi-Fi Direct, `0x04` LocalOnlyHotspot, `0x05` Wi-Fi Aware, `0x06` Bluetooth L2CAP/RFCOMM |
| `len` | `uint8` | 1 | Payload length (`<= 255`) |
| `data` | `bytes` | `len` | Type-specific encoding |

Candidate `data` encodings:
- `0x01` (`LAN_IPV4_TCP`, len `6`): `ipv4[4] || port(uint16)`
- `0x02` (`LAN_IPV6_TCP`, len `18`): `ipv6[16] || port(uint16)`
- `0x03` (`WIFI_DIRECT`, len `var`): `band(uint8: 0=auto,1=2.4G,2=5G,3=6G) || ssidLen(uint8) || ssidUtf8 || passLen(uint8) || passUtf8 || port(uint16)`
- `0x04` (`LOCAL_HOTSPOT`, len `var`): `ssidLen(uint8) || ssidUtf8 || passLen(uint8) || passUtf8 || port(uint16) || hostIpv4[4]` (host IPv4 `0.0.0.0` if gateway IP discovered via DHCP)
- `0x05` (`WIFI_AWARE`, len `var`): `serviceHintLen(uint8) || serviceHintUtf8 || port(uint16)`
- `0x06` (`BLUETOOTH`, len `var`): `mode(uint8: 1=L2CAP,2=RFCOMM) || mac[6] || psmOrChannel(uint16)` (or 16-byte service UUID for RFCOMM)

### 2.2 QR / App Link Representation

- **With `[LINK_DOMAIN]`**: `https://[LINK_DOMAIN]/p#<base64url-no-padding(payload)>`
  - The `#` URL fragment MUST remain client-side; the static landing page MUST NOT read/transmit the fragment in network requests or analytics.
- **Without `[LINK_DOMAIN]`**: `osp1:<base64url-no-padding(payload)>` (or raw binary QR if scanned strictly in-app; `osp1:` prefix allows alphanumeric-friendly validation and safe fallback handling).
- NFC NDEF wraps the exact same URI record (`https://...#...` or `osp1:...`) or MIME record `application/vnd.offlineshare.p1` containing the raw binary payload.

---

## 3. Wire Framing (Over TLS Stream)

Every message on the TLS stream uses an **8-byte fixed header** followed by `payloadLength` bytes:

```
 0                   1                   2                   3
 0 1 2 3 4 5 6 7 8 9 0 1 2 3 4 5 6 7 8 9 0 1 2 3 4 5 6 7 8 9 0 1
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|     type      |     flags     |           streamId            |
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|                         payloadLength                         |
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|                     payload (0 .. MAX_FRAME)                  |
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
```

### Bounds (Mandatory Before Allocation)
- `MAX_CONTROL_FRAME_BYTES = 1_048_576` (1 MiB) for all non-`DATA` frames.
- `MAX_DATA_FRAME_BYTES = 4_194_304` (4 MiB) for `DATA (0x06)` frames.
- Any unknown frame type (without `FLAG_OPTIONAL`) or oversized `payloadLength` MUST fail fast and close the socket with `ERR_FRAME_TOO_LARGE` / `ERR_PROTOCOL_VIOLATION` **before** allocating buffers.
- Maximum `OFFER` item count: `100_000`. Maximum `relativePath` UTF-8 length: `1024` bytes.

---

## 4. Frame Catalog

| Type | Name | Direction | Payload Layout |
|---|---|---|---|
| `0x01` | `HELLO` | Both | `major(u16) \| minor(u16) \| capabilities(u32) \| nameLen(u8, 1..64) \| nameUtf8 \| authMode(u8) \| authLen(u16) \| authMaterial` |
| `0x02` | `AUTH_REVEAL` | Initiator -> Responder (SAS) | `nonceA[32]` |
| `0x03` | `AUTH_CONFIRM` | Both (after pairing/SAS) | `accepted(u8: 1=ok,0=reject)` |
| `0x04` | `OFFER` | Either (after auth) | `batchId[16] \| itemCount(u32) \| totalBytes(u64) \| items[itemCount]` |
| `0x05` | `ACCEPT` | Receiver -> Sender | `batchId[16] \| decision(u8: 1=accept,0=reject) \| count(u32) \| acceptedItems[count]` |
| `0x06` | `DATA` | Sender -> Receiver | `itemId(u32) \| offset(u64) \| rawChunkBytes` |
| `0x07` | `FILE_END` | Sender -> Receiver | `itemId(u32) \| totalBytesSent(u64) \| sha256[32]` |
| `0x08` | `ACK` | Receiver -> Sender | `itemId(u32) \| status(u8: 0=OK,1=HASH_MISMATCH,2=DISK_FULL,3=IO_ERR) \| persistedBytes(u64)` |
| `0x09` | `PAUSE` | Either | `batchId[16] \| reason(u8: 1=USER,2=SYSTEM,3=LINK_DROP)` |
| `0x0A` | `CANCEL` | Either | `batchId[16] \| itemId(u32, 0xFFFFFFFF=batch) \| reason(u8)` |
| `0x0B` | `ERROR` | Either | `code(u16) \| fatal(u8) \| msgLen(u16, <=512) \| msgUtf8` |
| `0x0C` | `PING` | Either | `seq(u32) \| timestampMs(u64)` |
| `0x0D` | `PONG` | Either | `seq(u32) \| timestampMs(u64)` |

### 4.1 `HELLO.capabilities` Bitmask
- Bit 0 (`0x00000001`): `CAP_RESUME` (partial file + prefix hash verification)
- Bit 1 (`0x00000002`): `CAP_MULTI_STREAM` (parallel data sockets, disabled by default unless benchmarked >= +15%)
- Bit 2 (`0x00000004`): `CAP_BIDIRECTIONAL` (both sides can send `OFFER` after pairing)
- Bit 3 (`0x00000008`): `CAP_STREAM_SHA256` (single-pass SHA-256 in `FILE_END`)

### 4.2 `OFFER` Item Encoding
- `itemId(u32)` (unique within batch, `0..N-1`)
- `kind(u8)`: `1=FILE`, `2=DIRECTORY`, `3=TEXT_UTF8`, `4=VCARD`
- `pathLen(u16, 1..1024) | relativePathUtf8` (forward-slash normalized, e.g. `Photos/Trip/img.jpg`)
- `sizeBytes(u64)` (`0` for `DIRECTORY`)
- `mtimeUtcMs(i64)` (`0` if unknown)
- `mimeLen(u8) | mimeUtf8`
- `sourceTagLen(u8, <=64) | sourceTagUtf8` (opaque sender-side fingerprint for resume verification, e.g., `size:mtime` or partial hash hint)

### 4.3 `ACCEPT` Item Encoding (Resume Verification)
- `itemId(u32)`
- `resumeOffset(u64)` (`0` for fresh transfer; `>0` when partial file exists)
- `partialSha256Len(u8)`: `0` when `resumeOffset == 0`, `32` when `resumeOffset > 0`
- `partialSha256[0 or 32]`: SHA-256 of bytes `[0 .. resumeOffset)` of the receiver's partial file.
- **Sender rule on resume**: Before sending `DATA` from `resumeOffset`, sender hashes `[0 .. resumeOffset)` of its local source file and verifies exact equality with `partialSha256` and confirms source size/mtime are unchanged. If mismatched, sender restarts `itemId` from `offset = 0` (explicitly sending `DATA` with `offset = 0`, signaling receiver to truncate/replace `.partial`).

### 4.4 Pipelined Small-File Streaming & No Default Compression
- Sender streams `OFFER` -> waits for `ACCEPT` -> streams `DATA` + `FILE_END` for files back-to-back **without** waiting for `ACK` between files.
- Receiver writes sequentially to `.partial` / `IS_PENDING` entry while updating a single-pass `SHA-256` digest, commits file upon matching `FILE_END.sha256`, persists completion state, and emits asynchronous `ACK` frames.
- **No compression** is applied to `DATA` payloads by default.

---

## 5. Path Sanitization & Storage Safety (Mandatory Receiver Checks)

Before creating any file or directory from `OFFER.relativePathUtf8`:
1. Reject empty paths, NUL (`\0`), ASCII control chars (`< 0x20`), backslashes (`\`), drive letters (`C:`), or leading `/`.
2. Split on `/` and reject any segment equal to `""`, `"."`, or `".."`.
3. Sanitize OS-reserved filename characters (`<`, `>`, `:`, `"`, `|`, `?`, `*`) to `_` and prevent trailing dots/spaces on individual segments.
4. Resolve canonical target inside the designated destination directory and verify containment (`canonicalTarget.startsWith(canonicalRoot + separator)`).
5. Check available free storage bytes (`usableSpace >= totalAcceptedRemainingBytes + safetyMargin`) before sending `ACCEPT`; abort with `ERROR(ERR_DISK_FULL)` if insufficient.
6. Never auto-open or auto-install any received file.

---

## 6. Deterministic Test Vectors

All test vectors below are machine-verified (`SHA-256` and big-endian byte layouts).

### Vector A — Compact Bootstrap Payload (`OSP1`)
Inputs:
- `flags = 0x01` (receiver hosting)
- `sessionId = 000102030405060708090a0b0c0d0e0f`
- `token = 101112131415161718191a1b1c1d1e1f`
- `certFingerprintSha256 = SHA-256("test-host-cert") = 65b403326a5652346ee2b88693df01814cb551be8b56b0b5d5e42e97c51f7ee5`
- `expiryEpochSec = 1800000000` (`0x000000006b49d200`)
- `nickname = "Pixel"` (`506978656c`)
- `candidates = [ LAN_IPV4_TCP(192.168.1.42, port=48291) ]` (`48291 = 0xbca3`)

Expected 93-byte payload hex:
```
4f5350310101000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f65b403326a5652346ee2b88693df01814cb551be8b56b0b5d5e42e97c51f7ee5000000006b49d20005506978656c010106c0a8012abca3
```
Expected unpadded Base64url:
```
T1NQMQEBAAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh9ltAMyalZSNG7iuIaT3wGBTLVRvotWsLXV5C6XxR9-5QAAAABrSdIABVBpeGVsAQEGwKgBKryj
```

### Vector B — `HELLO` Wire Frame (`TOKEN` auth)
Inputs:
- `major = 1`, `minor = 0`, `capabilities = 0x0000000D` (`RESUME | BIDIRECTIONAL | STREAM_SHA256`)
- `deviceName = "Pixel"`, `authMode = 0x01`, `token = 101112131415161718191a1b1c1d1e1f`

Expected 41-byte wire frame hex (`8-byte header + 33-byte payload`):
```
0100000000000021000100000000000d05506978656c010010101112131415161718191a1b1c1d1e1f
```

### Vector C — Commit-then-Reveal 6-Digit SAS
Inputs:
- `nonceA = 0xaa * 32` -> `commitA = e0e77a507412b120f6ede61f62295b1a7b2ff19d3dcc8f7253e51663470c888e`
- `nonceB = 0xbb * 32`
- `fpA = SHA-256("certA") = 8e5f33ad826e4d949ef229197d0377dfad991a89632ac01359d83827790f2917`
- `fpB = SHA-256("certB") = 204f71b59cdcc1d1c8419e1c4955d5ddd90c0d734458722020e302a4924c00f7`
- `sasDigest = SHA-256("OSPv1-SAS" || nonceA || nonceB || fpA || fpB)`
  `= 6d6548fa56061082d5894c7a0a3402d4e8fa3c609bbfdc32206f00180860a5d2`
- `uint32_be(sasDigest[0..3]) = 0x6d6548fa = 1835354362`
- `1835354362 % 1_000_000 = 354362` -> **`"354362"`**

### Vector D — `FILE_END` Single-Pass SHA-256
Inputs:
- File bytes: UTF-8 `"hello\n"` (`68656c6c6f0a`, 6 bytes)
- Expected `SHA-256`: `5891b5b522d5df086d0ff0b110fbd9d21bb4fc7163af34d08286a2e846f6be03`
