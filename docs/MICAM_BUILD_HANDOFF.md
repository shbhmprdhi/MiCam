# Xiaomi MJSXJ18CM (`chuangmi.camera.029b06`) — Complete Camera Protocol Research & Cross-Platform Build Handoff

> **Last updated:** 2026-12-29  
> **Scope:** Complete, platform-agnostic hardware & wire-protocol specification extracted from real working hardware implementations — sufficient to build **a Web App** (Go / Node.js / Python backend + WebRTC / MSE / WebCodecs browser UI), **an Android / Android TV app**, **a Desktop app**, or **an NVR/archival bridge** from scratch, plus the complete **MiCam** Android codebase context.  
> **Privacy & Redaction:** Contains **zero** real tokens, API keys, passwords, camera DIDs, P2P UIDs, private LAN IPs, Telegram chat IDs, emails, or personal identifiers.

---

## Table of Contents
1. [Target Camera Hardware & Media Specs](#1-target-camera-hardware--media-specs)
2. [Non-Negotiable Anti-Brick & Safety Invariants](#2-non-negotiable-anti-brick--safety-invariants)
3. [Network Topology & SoftAP Isolation](#3-network-topology--softap-isolation)
4. [Part A — Xiaomi Cloud Auth & Ticket Acquisition (HTTPS)](#4-part-a--xiaomi-cloud-auth--ticket-acquisition-https)
5. [Part B — CS2 Local-LAN Transport (UDP / TCP Framing)](#5-part-b--cs2-local-lan-transport-udp--tcp-framing)
6. [Part C — MISS 3.2.7.0 Cryptography & Session Key](#6-part-c--miss-3270-cryptography--session-key)
7. [Part D — MISS Control Commands (`0x100`–`0x113`)](#7-part-d--miss-control-commands-0x1000x113)
8. [Part E — Live Video & Audio Framing (RX & TX)](#8-part-e--live-video--audio-framing-rx--tx)
9. [Part F — RDT Channel 1: SD Card Timeline, Thumbnails & MP4 Clips](#9-part-f--rdt-channel-1-sd-card-timeline-thumbnails--mp4-clips)
10. [Part G — Speaker-Safe Audio / Alarm Synthesis (`PCMA8`)](#10-part-g--speaker-safe-audio--alarm-synthesis-pcma8)
11. [Part H — Building a Web App (Architecture Blueprint)](#11-part-h--building-a-web-app-architecture-blueprint)
12. [Part I — Telegram Vault & Optional AI Layer](#12-part-i--telegram-vault--optional-ai-layer)
13. [Part J — Verified MiCam Android App Context & Open Items](#13-part-j--verified-micam-android-app-context--open-items)
14. [Appendix — Privacy Rules, CI Checks & Quick Verification](#14-appendix--privacy-rules-ci-checks--quick-verification)

---

## 1. Target Camera Hardware & Media Specs

| Property | Verified Value |
|---|---|
| **Product** | Xiaomi Smart Camera C300 / MJSXJ18CM (2K Pan-Tilt) |
| **MIoT Model ID** | `chuangmi.camera.029b06` |
| **Verified Firmware** | `5.1.6_0500` |
| **P2P Vendor** | `cs2` (vendor enum `4` or `5`; `1=tutk`, `3=mtp`) |
| **Control Protocol** | `MISS 3.2.7.0` over `CS2+TCP` (preferred) or `CS2+UDP` (fallback) |
| **Default CS2 Port** | UDP/TCP `32108` (camera replies from its session port during punch handshake) |
| **Sub-stream (`subtype=1`)** | **360p** — `640×360`, **HEVC (H.265) Annex-B** |
| **Main-stream (`subtype=4`)** | **2K** — `2304×1296`, **HEVC (H.265) Annex-B** |
| **Inbound Live Audio** | **Opus** (`codec = 1032`), **16 kHz**, **mono**, RFC 7845 `OpusHead` (`preSkip=0`, `seekPreRoll=80 ms`) |
| **Outbound Speaker / PTT / Alarm** | **G.711 A-law (`PCMA8`)** (`codec = 1027`), **8 kHz**, **mono**, **160 bytes / 20 ms** (`50 pkt/s`), silence byte = `0xD5` |
| **SD Card Clips (`RDT 1`)** | ~`60–63 s` **MP4** (`2304×1296` HEVC + `16 kHz` mono Opus) |
| **SD Card Thumbnails (`RDT 5`)** | `640×360` **JPEG** (`FF D8 .. FF D9`; oldest entry may return `len=0, status=0`) |
| **SD Card Index (`RDT 6`)** | Flat array of **8-byte** little-endian records `[uint32 startSec][uint32 opaque]` (10,000+ entries verified) |
| **Motor / PTZ** | Relative steps via `MISS 0x112` → `0x113` (`angle`, `elevation`, `ret` JSON response) |
| **Typical Ticket Expiry** | Cloud-issued `miss_get_vendor` tickets carry Unix `expires`; cache encrypted and only refresh on `0x101` auth rejection or expiry (do **not** refresh on TCP timeouts/resets) |

---

## 2. Non-Negotiable Anti-Brick & Safety Invariants

Every client — **web, desktop, Android, TV, or CLI** — MUST enforce these guardrails **before any byte touches a socket**:

1. **RDT Command Allowlist (strict fail-closed):**
   - ✅ **`1`** — Download MP4 clip (`4-byte LE uint32 rdt_start_sec`)
   - ✅ **`5`** — Download `640×360` JPEG thumbnail (`4-byte LE uint32 rdt_start_sec`)
   - ✅ **`6`** — Fetch timeline index (empty body → 8-byte LE records)
   - ❌ **`11` is PERMANENTLY BLOCKED** (unbounded camera heap / firmware crash vector). Reject locally with an exception before sending.
   - ❌ All other RDT command IDs outside `{1, 5, 6}` must fail closed locally.
2. **MISS Opcode Allowlist:**
   - ✅ `0x100` (auth req), `0x102` (video start/quality), `0x103` (video stop), `0x104` (audio start/unmute), `0x105` (audio stop/mute), `0x106` (speaker start/PTT), `0x108` (speaker stop), `0x10B` (audio format query — **read-only, NOT PTZ!**), `0x110` (RDT close), `0x112` (relative PTZ move).
   - ❌ Block everything else.
3. **miIO / MIoT Policy:**
   - Allowed RPC methods: `miIO.info`, `get_properties`, `set_properties`.
   - Permanently blocked substrings: `set_motor`, `motor`, `ota`, `firmware`, `flash`, `reboot`, `reset`, `factory`, `format`, `eject`, `upgrade`, `burn`, `erase`, `dd`, `shell`.
   - **`SIID 4` (microSD storage) is STRICTLY READ-ONLY** (never Format/Eject/write).
   - Allowed writable SIIDs: `2, 3, 6, 8` (`>= 300 ms` write cooldown + rollback intent tracking for temporary writes like volume). Allowed readable SIIDs: `2, 3, 4, 6, 8`.
4. **PTZ Rate Limiting:**
   - Single in-flight move per camera, minimum **`350 ms` cooldown** between moves.
5. **Speaker Coil Protection:**
   - Peak PCM strictly capped at **`75%` (`24575` / `-2.5 dBFS`)**, monotonic `20 ms` raised-cosine fade-in/out to `0`, max alarm duration **`10 s`**, minimum cooldown **`2 s`**, always send `0x108 speaker_stop` strictly once when ending a session.
6. **SoftAP / Split-Network Rule (Mobile/Dual-NIC hosts):**
   - Never call `bindProcessToNetwork()` (Android) or override the system default route on a dual-NIC host. Bind CS2 sockets explicitly to the camera-facing LAN/SoftAP IPv4 address (`wlan1` / LAN NIC), and pin HTTPS cloud requests (Xiaomi, Telegram, AI, Updater) to the upstream internet interface.
7. **Zero Plaintext Secrets:**
   - Never hardcode, log, or commit `serviceToken`, `ssecurity`, `passToken`, `devicePublicKey`, `clientPrivateKey`, `sign`, `missSessionKey`, `crc_key`, `license`, `init_string`, camera `did`, `p2p_id`, private LAN IPs, Telegram bot tokens, chat IDs, or API keys.

---

## 3. Network Topology & SoftAP Isolation

Two common deployments work identically at the wire layer:

1. **Phone Hotspot / SoftAP (`wlan1`):** Cameras join the phone's Wi-Fi hotspot (`<LAN_SUBNET>`). CS2 sockets bind to the phone's SoftAP IPv4 interface; HTTPS cloud traffic goes over cellular/upstream Wi-Fi.
2. **Home Router LAN (for a Web App / Server / NVR):** A headless server (Raspberry Pi, mini-PC, NAS, Docker host with `network_mode: host`) sits on the same L2 broadcast domain as the cameras (`<LAN_SUBNET>`). Broadcast `F1 30` reaches UDP `32108`.
   - **Important for Docker:** Standard NAT bridge networking drops UDP broadcast replies and isolates L2; use `network_mode: host` (Linux) or macvlan on the camera VLAN.

---

## 4. Part A — Xiaomi Cloud Auth & Ticket Acquisition (HTTPS)

Xiaomi Cloud is needed **only** to: (a) discover cameras (`did`, `localIp`, `token`, `model`, `isOnline`), and (b) mint/refresh CS2/MISS crypto tickets (`miss_get_vendor`). Once tickets are cached, **local-LAN streaming requires zero internet**.

### 4.1 Region Hosts (`sid = "xiaomiio"`)
Probe regions in order: `[session.region, "i2", "in", "sg", "global"]` (India account uses `"i2"`).
- Account base: `https://account.xiaomi.com`
- API base:
  - Regional: `https://<region>.api.io.mi.com` (e.g., `https://i2.api.io.mi.com`)
  - Global: `https://api.io.mi.com`
- Smart Camera base:
  - Regional: `https://<region>.business.smartcamera.api.io.mi.com`
  - Global: `https://business.smartcamera.api.io.mi.com`
- Allowed HTTPS host suffixes (SSRF/redirect guard): `xiaomi.com`, `mi.com`, `mi-img.com`, `xiaomi.net`.
- Responses from `account.xiaomi.com` often start with the anti-XSSI prefix **`&&&START&&&`** — strip it before parsing JSON.
- Standard User-Agent:
  - Account/Login: `Android-7.1.1-1.0.0-ONEPLUS A3010-136-MIBOT APP/xiaomi.smarthome APPV/62830`
  - Mi Home RC4 API: `Android-7.1.1-1.0.0-ONEPLUS A3010-136-<deviceId> APP/xiaomi.smarthome APPV/62830`
- Default seed cookies on `xiaomi.com`: `sdkVersion=accountsdk-18.8.15`.

### 4.2 Auth Option 1 — Long-Polling Browser / QR Flow (Recommended — supports Google Sign-In & Passkeys)
Avoids WebView `disallowed_useragent` blocks and never asks the user for a password:
1. **`GET https://account.xiaomi.com/longPolling/loginUrl`** with query params:
   - `_qrsize=480`, `qs=%3Fsid%3Dxiaomiio%26_json%3Dtrue` (encoded), `callback=https://sts.api.io.mi.com/sts`, `_hasLogo=false`, `sid=xiaomiio`, `serviceParam=`, `_locale=en_IN`, `_dc=<epochMs>`.
   - Returns `{ code: 0, loginUrl, lp, qr, timeout }`.
   - Open `loginUrl` in the system browser / Chrome Custom Tab (or render `qr` PNG bytes).
2. **Long-poll `GET <lp>`** (timeout `~timeoutSec`, retry on socket timeout) until Xiaomi returns `{ userId, cUserId, ssecurity, passToken, nonce, location }`.
3. **Complete STS exchange** (see §4.4).

### 4.3 Auth Option 2 — Password Flow (+ Captcha / 2FA)
1. `GET /pass/serviceLogin?sid=xiaomiio&_json=true&_locale=en_IN` → obtain `_sign`, `qs`, `callback`.
2. `POST /pass/serviceLoginAuth2?_locale=en_IN` form body: `sid=xiaomiio`, `user=<email>`, `hash=UPPERCASE(MD5(password))`, `callback`, `qs`, `_sign` (+ `captCode` if retrying captcha).
3. Handle `captchaUrl`, `notificationUrl` (2FA via `/identity/list` → `/identity/auth/sendEmailTicket` or `sendPhoneTicket` → verify → `/identity/result/check`), or `code == 0` with `ssecurity`, `userId`, `location`, `nonce`, `passToken`.

### 4.4 STS Token Exchange
1. If `nonce` is present and `location` lacks `clientSign=`:
   ```text
   clientSign = Base64( SHA-1( "nonce=" + nonce + "&" + ssecurity ) )
   stsUrl     = location + ("&" or "?") + "clientSign=" + urlEncode(clientSign)
   ```
2. `GET <stsUrl>` with in-memory cookie jar → collect `serviceToken` cookie (preferring domain `api.io.mi.com`).

### 4.5 RC4-drop-1024 Request Signing (`MIOT-ENCRYPT-ALGORITHM: ENCRYPT-RC4`)
Every signed POST to `api.io.mi.com` or `business.smartcamera.api.io.mi.com` uses:
- **`fullPath`** includes `/app/...` (e.g., `/app/v2/device/miss_get_vendor`).
- **`signPath`** strips `/app` (e.g., `/v2/device/miss_get_vendor`).
- **Nonce (12 bytes → Base64):** `[8 random bytes][BE32 floor(epochMs / 60000)]`.
- **`signedNonce` (Base64):** `Base64( SHA-256( Base64Decode(ssecurity) || Base64Decode(nonce) ) )`.
- **Signature function (`generateEncSignature`):**
  ```text
  parts = ["POST", signPath, ...sorted("k=v" of params), signedNonce]
  sig   = Base64( SHA-1( UTF8( parts.join("&") ) ) )
  ```
- **RC4-drop-1024:** Standard RC4 KSA using `key = Base64Decode(signedNonce)`, discard the first **1024** keystream bytes, then XOR.
- **Double-signing steps:**
  1. `params = { "data": dataJson }`
  2. `rawSig = generateEncSignature("POST", signPath, signedNonce, params)`
  3. `params["rc4_hash__"] = rawSig`
  4. Encrypt each value in `params` with `Base64(rc4Drop1024(signedNonce, UTF8(v)))` → `encParams`
  5. `finalSig = generateEncSignature("POST", signPath, signedNonce, encParams)`
- **POST `application/x-www-form-urlencoded` fields:** `signature=finalSig`, `ssecurity`, `_nonce=nonce`, `data=encParams["data"]`, `rc4_hash__=encParams["rc4_hash__"]`.
- **Headers:**
  - `User-Agent: Android-7.1.1-1.0.0-ONEPLUS A3010-136-<deviceId> APP/xiaomi.smarthome APPV/62830`
  - `Accept-Encoding: identity`
  - `x-xiaomi-protocal-flag-cli: PROTOCAL-HTTP2`
  - `MIOT-ENCRYPT-ALGORITHM: ENCRYPT-RC4`
  - `Cookie: userId=<uid>; yetAnotherServiceToken=<svc>; serviceToken=<svc>; cUserId=<cUid>; PassportDeviceId=<devId>; locale=en_IN; timezone=GMT%2B05%3A30; is_daylight=0; dst_offset=0; channel=MI_APP_STORE`
- **Decrypt response:** If trimmed response does not start with `{`, Base64-decode and decrypt with the same `rc4Drop1024(signedNonce, ...)` key.

### 4.6 Device Discovery Endpoints
Try in order per region:
1. `POST /app/v2/home/device_list_page` (`signPath = /v2/home/device_list_page`, paginated)
2. Fallback: `POST /app/home/device_list` (`signPath = /home/device_list`)

Extract per camera: `did`, `name`, `model` (`chuangmi.camera.029b06`), `localip`/`localIp`, `token` (device token), `isOnline`.

### 4.7 Ticket Acquisition (`miss_get_vendor`)
1. Generate an ephemeral **RFC 7748 X25519** keypair (`clientPriv` 32B, `clientPub` 32B) and a random 16-byte `req_key` (hex).
2. Endpoints tried in order:
   - `POST <apiBase>/app/v2/device/miss_get_vendor`
   - `POST <smartCameraBase>/app/v2/device/miss_get_vendor`
   - Fallback: `POST <smartCameraBase>/miot/camera/app/v2/get_p2p_info`
3. JSON payload (`data`):
   ```json
   {
     "did": "<DID>",
     "model": "chuangmi.camera.029b06",
     "support_vendors": "CS2_TUTK_MTP",
     "public_key": "<64-char hex clientPub>",
     "req_key": "<32-char hex random 16B>",
     "p2pkey_version": 1,
     "miss_version": "3.2.7.0",
     "app_pubkey": "<hex clientPub (fallback: base64 clientPub)>",
     "token": "<optional deviceToken>"
   }
   ```
4. Extract from `result` (checking nested `vendor`, `vendor_params`, `p2p_info`, `data`, or vendor-named sub-object `cs2`):
   - `vendor` (normalize enum `4`/`5` → `"cs2"`)
   - `p2p_id` / `p2pid` / `uid`
   - `device_public_key` / `dev_public_key` / `public_key` (32 bytes, hex or base64)
   - `sign` / `signature` (bytes, hex or base64)
   - `crc_key`, `license`, `init_string`, `expires` (epoch seconds), optional `port` (default `32108`), optional `ip`/`local_ip`.
5. **Persist the ticket pair securely** (`clientPriv`, `clientPub`, `devPub`, `sign`, `p2pId`, `expires`).

---

## 5. Part B — CS2 Local-LAN Transport (UDP / TCP Framing)

*(Byte-for-byte compatible with `go2rtc v1.9.14 pkg/xiaomi/miss/cs2`.)*

### 5.1 Common Frame Envelope
All CS2 frames start with a 4-byte header:
```text
[0xF1][msgType:1B][BE16 payloadLen][payload: payloadLen bytes]
```

| Constant | Hex | Meaning |
|---|---|---|
| `MAGIC_F1` | `0xF1` | CS2 frame magic |
| `MAGIC_DRW` | `0xD1` | DRW sub-header magic |
| `MAGIC_TCP` | `0x68` | TCP wrapper magic byte |
| `MSG_LAN_SEARCH` | `0x30` | UDP discovery broadcast |
| `MSG_PUNCH_PKT` | `0x41` | 24-byte punch reply (`4B hdr + 20B binary UID`) |
| `MSG_P2P_RDY_UDP` | `0x42` | UDP session ready |
| `MSG_P2P_RDY_TCP` | `0x43` | TCP session ready |
| `MSG_DRW` | `0xD0` | Multiplexed data channel packet |
| `MSG_DRW_ACK` | `0xD1` | ACK for `MSG_DRW` (required on UDP) |
| `MSG_PING` / `MSG_PONG` | `0xE0` / `0xE1` | Keepalive & RTT measurement |
| `MSG_CLOSE_F0` / `MSG_CLOSE` | `0xF0` / `0xF1` | Peer close |

### 5.2 Channels inside `MSG_DRW`
| Channel ID | Direction | Purpose |
|---|---|---|
| `0` (`CH_CMD`) | Bi-directional | MISS commands (`0x100`, `0x101`, `0x1001` encrypted wrapper) |
| `1` (`CH_RDT`) | Bi-directional | SD card RDT transfer (`1`, `5`, `6`; `11` blocked) |
| `2` (`CH_MEDIA_RX`) | Camera → Client | Encrypted live HEVC video + Opus audio |
| `3` (`CH_AUDIO_TX`) | Client → Camera | Encrypted outbound `PCMA8` speaker audio (PTT & alarm) |

### 5.3 Dial Handshake (UDP → optional TCP upgrade)
Bind an unconnected UDP socket to the camera-facing IPv4 address (port `0`, `SO_RCVBUF = 2 MiB`, `SO_BROADCAST = true`):
1. **Stage 1 (`LAN_SEARCH` → `PUNCH_PKT`):**
   - Send `[F1 30 00 00]` to `<cameraIp>:32108` (alternating broadcast on odd retries, up to 4 trials × `750 ms`).
   - Accept 24-byte reply from `<cameraIp>` where `buf[0]==0xF1`, `buf[1]==0x41`, `BE16(buf[2..3])==20`.
   - Record the reply **source port** as `peerPort`.
   - Decode the 20-byte binary UID at `buf[4..23]`:
     - `prefix = ASCII(bytes[0..7]).trimEnd('\0')`
     - `serial = BE32_uint(bytes[8..11])`
     - `check  = ASCII(bytes[12..19]).trimEnd('\0')`
     - Canonical string: `"<prefix>-<serial>-<check>"` (compare ignoring hyphens & case).
2. **Stage 2 (`PUNCH_PKT` echo → `P2P_RDY`):**
   - Echo the exact 24-byte `F1 41` packet back to `<cameraIp>:<peerPort>`.
   - Wait for `F1 43` (`CS2+TCP`) or `F1 42` (`CS2+UDP`).
3. **Stage 3 (Transport setup):**
   - **TCP (preferred):** Close UDP socket, open TCP socket bound to `localIp:0` with `TCP_NODELAY = true`, `SO_RCVBUF = 2 MiB`, connect to `<cameraIp>:<peerPort>` (`3 s` timeout).
   - **UDP (fallback):** Keep the UDP socket; filter incoming packets by matching `srcIp == cameraIp && srcPort == peerPort`.
   - Recommended dial policy: try **CS2+TCP twice** (`300 ms` delay) before falling back to **CS2+UDP**.

### 5.4 Exact Wire Formats
- **TCP Wrapper** (around every CS2 frame on TCP):
  ```text
  TX: [BE16 frameLen][0x68][00 00 00 00 00][cs2Frame]
  RX: Read 8 bytes, read frameLen = BE16(hdr[0..1]), read frameLen bytes.
  ```
- **DRW Command Packet (`CH_CMD = 0`):**
  ```text
  [0xF1][0xD0][BE16 (12 + payloadLen)]
  [0xD1][0x00][BE16 seq]
  [BE32 (4 + payloadLen)][BE32 cmdOpcode][payload]
  ```
  - On UDP, retry up to `4 × 550 ms` until matching `DRW_ACK` `seq` arrives.
  - Note: When decoding RX command opcode on `CH_CMD`, read `LE32`; if `> 0xFFFF`, fall back to `BE32`.
- **DRW RDT Packet (`CH_RDT = 1`):**
  ```text
  [0xF1][0xD0][BE16 (8 + dataLen)]
  [0xD1][0x01][BE16 seq]
  [BE32 dataLen][data]   // dataLen must be in 4..1032
  ```
- **DRW Media TX Packet (`CH_AUDIO_TX = 3`)** *(includes go2rtc `#2679` offset fix — payload starts at offset `12 + 32`)*:
  ```text
  n = 32 + payloadLen
  [0xF1][0xD0][BE16 (n + 8)]
  [0xD1][0x03][BE16 seq]
  [BE32 n][mediaHdr: 32B][sealedPayload]
  ```
- **DRW ACK (send on UDP for every accepted RX `MSG_DRW`):**
  ```text
  [0xF1][0xD1][0x00 0x06][0xD1][ch][0x00 0x01][BE16 seq]
  ```
- **Ping / Pong:**
  - `TX/RX`: `[0xF1][0xE0][0x00 0x00]` (PING) → reply `[0xF1][0xE1][0x00 0x00]` (PONG).
  - Send keepalive PING every `1 s` (on DRW activity) / `5 s` (in TCP media loop).
- **Channel Stream Reassembly (`dataChannel`):**
  - Each RX channel payload stream is length-prefixed with **`BE32 frameSize`** (max `4 MiB`).
  - On **TCP**, bytes arrive in order → push directly into reassembler.
  - On **UDP**, packets may arrive out of order → track `waitSeq` (`uint16` wraparound, `diff = int16(seq - waitSeq)`), buffer future packets (`pushSize = 256`), drop duplicates (`diff < 0`), drain contiguous packets in order.
  - For `CH_MEDIA_RX` (`popSize = 256`), **drop oldest on overflow** to prevent latency runaway.

---

## 6. Part C — MISS 3.2.7.0 Cryptography & Session Key

**Zero external crypto magic — implementable in ~80 lines in any language (JS/TS, Go, Python, Rust, Kotlin).**

### 6.1 Session Key Derivation (`box.Precompute`)
> **Critical:** `Cs2MissClient` uses exact NaCl **`crypto_box_beforenm` / Go `box.Precompute`**, **NOT** a raw SHA-256 hash:
```text
shared     = X25519(clientPrivateKey_32B, devicePublicKey_32B)
sessionKey = HSalsa20(key = shared, nonce = 16 zero bytes)   // sigma = "expand 32-byte k", 20 rounds, NO feed-forward
```
*(In Node.js/browser JS: `tweetnacl` `nacl.box.before(devicePub, clientPriv)` produces the exact same 32-byte key! In Go: `box.Precompute(&key, &devPub, &clientPriv)`. In Python: `nacl.bindings.crypto_box_beforenm`.)*

### 6.2 Symmetric Packet Cipher (`seal` / `unseal`)
- Uses **RFC 8439 ChaCha20** with **32-byte `sessionKey`**, **initial block counter = `0`**, and a **12-byte nonce** constructed as:
  ```text
  nonce12 = [0x00, 0x00, 0x00, 0x00] || nonce8
  ```
  (In RFC 8439 state matrix: `state[12] = counter (0)`, `state[13] = 0`, `state[14] = LE32(nonce8[0..3])`, `state[15] = LE32(nonce8[4..7])`.)
- **`seal(plain, key)`:**
  ```text
  nonce8 = cryptoRandomBytes(8)
  out    = nonce8 || ChaCha20(key, nonce12 = [0,0,0,0]||nonce8, counter=0, plain)
  ```
- **`unseal(sealed, key)`:**
  ```text
  nonce8 = sealed[0..7]
  plain  = ChaCha20(key, nonce12 = [0,0,0,0]||nonce8, counter=0, sealed[8..])
  ```
- Note: This is **ChaCha20 XOR stream encryption without a Poly1305 tag** — exact match to the camera firmware and go2rtc.

### 6.3 Encrypted Command Wrapper (`0x1001`)
After `0x100`/`0x101` auth succeeds, every MISS command is wrapped inside outer opcode **`0x1001`**:
```text
TX outer payload = seal( [BE32 innerOpcode][UTF-8 jsonBody], sessionKey )
RX outer payload = unseal(outerPayload, sessionKey)
  -> innerOpcode = BE32(plain[0..3]) (if > 0xFFFF, fall back to LE32)
  -> bodyBytes   = plain[4..]
```

---

## 7. Part D — MISS Control Commands (`0x100`–`0x113`)

| Opcode | Name | Wrapped in `0x1001`? | Request Payload | Response / Notes |
|---|---|---|---|---|
| `0x100` | `AUTH_REQ` | **No (plaintext)** | `{"public_key":"<clientPubHex>","sign":"<signHex>","uuid":"","support_encrypt":0}` | Replies `0x101` (unencrypted) |
| `0x101` | `AUTH_RES` | **No (plaintext)** | — | JSON containing `"result":"success"` (otherwise refresh `miss_get_vendor` ticket!) |
| `0x102` | `VIDEO_START` | Yes | `{"videoquality":<q>,"subtype":<q>,"enableaudio":1}` (`q=1` → 360p, `q=4` → 2K) | Starts/switches stream. **Watchdog:** if `0` HEVC packets after `2.5 s`, re-send `0x102` once; if still `0` at `8.0 s`, close & reconnect socket (applies to **all** cameras, especially after `CS2+UDP` fallback). |
| `0x103` | `VIDEO_STOP` | Yes | `""` | Best-effort on disconnect. Never tear down healthy sockets on transient errors. |
| `0x104` | `AUDIO_START` | Yes | `""` | Unmute live inbound Opus (`codec=1032`) |
| `0x105` | `AUDIO_STOP` | Yes | `""` | Mute live inbound Opus |
| `0x106` | `SPEAKER_START` | Yes | `""` | Opens camera speaker for PTT / Alarm. **Wait for `0x107` ACK** (`4 s` timeout). |
| `0x107` | `SPEAKER_RES` | Yes (RX) | — | First 4 bytes `LE32 retCode` (`0` = OK) |
| `0x108` | `SPEAKER_STOP` | Yes | `""` | Always send strictly **once** when ending speaker session |
| `0x10B` | `AUDIO_FORMAT_REQ` | Yes | `""` | Read-only diagnostic query (NOT PTZ). Replies `0x10C`. |
| `0x110` | `RDT_CLOSE` | Yes | `""` | Closes RDT transfer if needed |
| `0x112` | `MOTOR_REQ` | Yes | `{"operation":<op>}` (`1`=Pan Left, `2`=Pan Right, `3`=Tilt Up, `4`=Tilt Down) | Replies `0x113` JSON: `{"ret":0,"angle":<int>,"elevation":<int>}`. Enforce `350 ms` cooldown + single in-flight. |

---

## 8. Part E — Live Video & Audio Framing (RX & TX)

### 8.1 Incoming Media Packet (`CH_MEDIA_RX = 2`)
Each popped frame from `CH_MEDIA_RX` is `[32-byte header][sealedPayload]`:
```text
Header (32 bytes, little-endian):
  [0..3]   LE32  payloadLen (sealedPayload size)
  [4..7]   LE32  codecId
  [8..11]  LE32  timestampMs (uint32)
  [12..15] LE32  seq (optional/firmware)
  [16..23] LE64  timestampMs (extended)
  [24..31] reserved

Plaintext = unseal(sealedPayload, sessionKey)
```

| `codecId` | Meaning | Format Details |
|---|---|---|
| `5` | **HEVC (H.265)** | Annex-B (`00 00 00 01` or `00 00 01` start codes). NAL type = `(byte >> 1) & 0x3F`: `32=VPS`, `33=SPS`, `34=PPS`, `19/20/21=IDR`, `0..9=non-IDR`. |
| `4` | **H.264** | Fallback path if firmware ever emits H.264. |
| `1032` | **Opus Audio** | **16 kHz mono**, raw Opus packets. For MediaCodec / decoders needing CSD: `csd-0` = 19-byte RFC 7845 `OpusHead` (`"OpusHead"`, ver=`1`, ch=`1`, preSkip=`0`, rate=`16000`, gain=`0`, mapping=`0`), `csd-1` = `0L` (8B LE), `csd-2` = `80_000_000L` ns (8B LE). |

### 8.2 Hardware Decoder / Green-Screen Avoidance (`IDR_QUEUE`)
- On Qualcomm/Android `c2.qti.hevc.decoder` (and browser WebCodecs `VideoDecoder`), feeding a P-frame before parameter sets + keyframe produces green/corrupt reference frames.
- **Rule:** Gate incoming HEVC packets until you receive **`VPS + SPS + PPS + IDR`** (or SPS+PPS+IDR after caching VPS), then feed cleanly. Reset the timestamp discontinuity detector on quality switch (`360p` ↔ `2K`).
- Also detect timestamp jumps `< -1000 ms` or `> +3000 ms` as stream gaps and re-arm the IDR gate.

### 8.3 Outgoing Speaker Audio (`CH_AUDIO_TX = 3`)
1. Send `0x106 SPEAKER_START`, wait for `0x107` ACK.
2. Reset relative speaker `timestampMs = 0` and `seq = 0`.
3. For each **160-byte ITU-T G.711 A-law (`PCMA8`) frame** (20 ms @ 8 kHz mono):
   - `sealed = seal(alaw160, sessionKey)`
   - Build **32-byte TX header**:
     ```text
     [0..3]   LE32  sealed.size
     [4..7]   LE32  1027                  // CODEC_ALAW_8K
     [8..11]  LE32  timestampMs (low 32b) // monotonic +20 ms per frame (NOT wall clock!)
     [12..15] LE32  seq                   // monotonic +1 per frame
     [16..23] LE64  timestampMs           // monotonic +20 ms per frame
     [24..31] 0x00 (reserved)
     ```
   - Call `WritePacket(hdr32, sealed)` on `CH_AUDIO_TX = 3`.
4. **Critical FIFO Pre-Buffer:** Send **`4` silence frames** (`0xD5` × 160 bytes) at **`5 ms` spacing** before real audio frames to cushion the camera speaker FIFO, then pace audio strictly at **`20 ms` / frame (`50 pkt/s`)**.
5. Do **not** mutate socket `soTimeout` while streaming audio.
6. When done (or on error/cancel), send `0x108 SPEAKER_STOP` strictly once.

---

## 9. Part F — RDT Channel 1: SD Card Timeline, Thumbnails & MP4 Clips

Run **one RDT request at a time per camera** (`rdtLock` mutex). All RDT requests and response chunks are encrypted with `seal()` / `unseal()` using `sessionKey`.

### 9.1 Request Wire Format (`CH_RDT = 1`)
```text
Plaintext request: [LE32 commandId][LE32 bodyLen][body (<= 1024 B)]
Send on CH_RDT:    WriteRDT( seal(request, sessionKey) )
```

| `commandId` | Allowed? | Request `body` | Response Payload |
|---|---|---|---|
| **`6`** | ✅ YES | Empty (`0` bytes) | Concatenated **8-byte records**: `[LE32 uint32 startSec][LE32 opaque]`. Filter valid epoch `2020-01-01 .. 2040-01-01`, dedupe & sort ascending. Gaps `> 90 s` indicate power cuts / missing footage. |
| **`5`** | ✅ YES | `4-byte LE uint32 startSec` | `640×360` JPEG (`FF D8 .. FF D9`; trim trailing zero padding on older firmware). `payloadLength == 0, status == 0` = valid empty entry (common on oldest record). Safety cap: `2 MiB`. |
| **`1`** | ✅ YES | `4-byte LE uint32 startSec` | ~`60–63 s` **MP4** (`2304×1296` HEVC `hvc1`/`hev1` + `16 kHz` mono Opus). Stream directly to disk with SHA-256 (do **not** buffer whole file in RAM). Safety cap: `64 MiB`, hard timeout `120 s`. |
| **`11`** | ❌ **BLOCKED** | — | **NEVER SEND.** Throws `SecurityException`. |

### 9.2 Response Stream Format (`CH_RDT = 1`)
Multiple encrypted chunks arrive on `CH_RDT`, each unsealed to `<= 2048 B`:
- The **first 12 bytes** of the concatenated plaintext stream are:
  ```text
  [0..3]  LE32 commandId      // must match requested commandId
  [4..7]  LE32 payloadLength  // total bytes following this 12B header
  [8..11] LE32 status         // 0 = OK
  ```
- Concatenate remaining bytes until `payloadReceived == payloadLength`.
- Adaptive SoC safety valve for `RDT 1`: add brief `250–1000 ms` cooldown if chunk RTT drifts to avoid overheating/stalling the camera SoC.
- **MP4 Web Compatibility Note:** Check whether `moov` appears before `mdat` (`faststart`) and whether the sample entry tag is **`hvc1`** vs **`hev1`**. For browser HTML5 `<video>`, `moov`-first (`faststart`) and `hvc1` (or transcoding/remuxing via `ffmpeg`) ensures instant seeking and Safari/Chrome playback.

---

## 10. Part G — Speaker-Safe Audio / Alarm Synthesis (`PCMA8`)

All audio sent to the camera speaker is **8 kHz mono 16-bit signed linear PCM** converted to **ITU-T G.711 A-law** (`0x0000` → `0xD5`, positive mask `0xD5`, negative mask `0x55`, clip `32635`).

### Safety Limits
- `MAX_AMPLITUDE_RATIO = 0.75` (`MAX_PCM_PEAK = 24575`, `-2.5 dBFS`)
- `FADE_MS = 20` (`160` samples raised-cosine fade-in/fade-out strictly to `0` at sample `0` and last sample)
- `MIN_ALARM_SEC = 3`, `MAX_ALARM_SEC = 10`, `ALARM_COOLDOWN_MS = 2000`
- Zero DC offset, continuous phase (no step discontinuities).

### Verified Presets (`AlarmAndToneSynthesizer.kt`)
- **7 Pure-Sine Tones** (`0.85 × MAX_PCM_PEAK`, zero `tanh`, zero harmonics — cleanest on MJSXJ18CM's small speaker):
  - `pure_650hz` (650 Hz), `pure_800hz` (800 Hz), `pure_1000hz` (1 kHz), `pure_1250hz` (1.25 kHz), `pure_1500hz` (1.5 kHz), `pure_2000hz` (2 kHz), `pure_sweep` (750 ↔ 1,450 Hz smooth 1.0 s cycle, zero silent gaps).
- **3 8-Bit Piezo Buzzer Presets:**
  - `klaxon_hilo` (960 ↔ 1,440 Hz), `security_wail` (880 ↔ 1,520 Hz), `strobe_alert` (1,280 Hz triple-beep).
- **Custom Tone:** Resample/slice user audio to 8 kHz mono PCMA8 (`160 B` frames) and loop up to `10 s`.
- **Diagnostic Tone:** 440 Hz clean sine (`160 B @ 20 ms`, 50 pkt/s).

---

## 11. Part H — Building a Web App (Architecture Blueprint)

**Browsers cannot send raw UDP/TCP sockets, LAN broadcasts, or bind NICs.** To build a web app for these cameras, run a lightweight **local LAN gateway daemon** on the same subnet as the cameras (Go, Node.js, or Python), and let the browser talk to it over **HTTPS + WebRTC / WebSockets**.

```text
[Xiaomi MJSXJ18CM Cameras]  <── CS2+TCP/UDP :32108 (MISS 3.2.7.0 + ChaCha20) ──>  [LAN Bridge Backend]
                                                                                         │
        ┌────────────────────────────────────────────────────────────────────────────────┤
        │  REST / WebSocket API (Auth, PTZ, Alarm, RDT Timeline/Thumbnails/MP4, Status) │
        │  Media: WebRTC (WHEP/WHIP) OR fMP4/MSE (HEVC→H.264/HEVC) OR WebCodecs WS      │
        ▼                                                                                ▼
[Web App Frontend (React / Next / Vue / Vanilla)]                               [Optional: ffmpeg / Storage]
```

### Recommended Backend Options
1. **Go (Fastest — matches exact reference):** Reuse/adapt `go2rtc` (`pkg/xiaomi/miss/cs2`) or port `MissWireCodec` + `MissCrypto` + `RdtProtocol` directly. Go natively supports `golang.org/x/crypto/nacl/box`, `chacha20`, `pion/webrtc`, and zero-copy TCP/UDP sockets.
2. **Node.js / TypeScript:** Use `dgram` (UDP), `net` (TCP), `tweetnacl` (`nacl.box.before` for exact HSalsa20+X25519!), a 30-line pure-JS RFC 8439 ChaCha20 (`nonce=[0,0,0,0]+nonce8`, counter `0`), and `ws` + `ffmpeg` / `mediasoup` / `werift`.
3. **Python (`asyncio`):** `socket` + `pynacl` (`crypto_box_beforenm`) + `cryptography` (`ChaCha20` with 16-byte IV `[0,0,0,0]||nonce8` counter LE `0` — verify byte order!) + `FastAPI` + `aiortc`.

### Browser Media Strategy (Important Codec Caveat!)
- **Video (`HEVC / H.265`):**
  - *Best compatibility across all browsers (Chrome/Firefox/Safari/Mobile):* Transcode live HEVC → H.264 baseline/main on the backend (`ffmpeg -c:v libx264 -preset ultrafast -tune zerolatency` or HW VAAPI/NVENC/VideoToolbox) and serve via **WebRTC** (sub-300 ms latency) or **HLS/fMP4**.
  - *Zero-transcode (Safari / Chrome w/ HW HEVC):* Remux Annex-B HEVC → fragmented MP4 (`hvc1`) over **MSE** or stream NAL units over **WebSocket** to **WebCodecs `VideoDecoder`** (be sure to send `VPS+SPS+PPS+IDR` first!).
- **Live Audio (`Opus 16 kHz mono`):**
  - Plays **natively in WebRTC** with zero transcoding (browser supports Opus out of the box!). For WebSocket fallback, feed raw Opus frames to **WebCodecs `AudioDecoder`** or WebAssembly `opus-decoder`.
- **Two-Way Talk (PTT) & Alarm (Browser → Camera):**
  - Capture mic via `navigator.mediaDevices.getUserMedia({ audio: true })` → `AudioWorklet` downsample to **8 kHz mono**, encode to **G.711 A-law (`160 B / 20 ms`)** → send over WebSocket to backend → backend sends `0x106`, waits for `0x107`, sends 4 × `0xD5` silence pre-buffer (`5 ms` spacing), paces `20 ms`, sends `0x108` on stop.
- **SD Card Clips (`RDT 1`):**
  - Backend serves `GET /api/cameras/:did/timeline` (cached `RDT 6`), `GET /api/cameras/:did/thumb/:sec` (`RDT 5` JPEG), `GET /api/cameras/:did/clip/:sec` (`RDT 1` streamed to disk, optionally remuxed `ffmpeg -i in.mp4 -c copy -movflags +faststart -tag:v hvc1 out.mp4` or transcoded to H.264/AAC for universal `<video>` playback).
- **Web App Security:**
  - Keep Xiaomi tokens, `miss_get_vendor` keys, and Telegram/AI keys **strictly on the backend** (encrypted at rest, never sent to the browser).
  - Never expose port `32108` or unauthenticated PTZ/alarm/RDT endpoints directly to the public internet (require auth / Tailscale / WireGuard / Cloudflare Tunnel).
  - Enforce the **exact same `RDT {1,5,6}` allowlist, `RDT 11` block, `SIID 4` read-only, `MISS` allowlist, PTZ cooldown, and speaker peak/duration caps** on the backend!

### Minimal Web App API Surface
```text
GET  /api/auth/xiaomi/start        -> starts longPolling/loginUrl, returns { loginUrl, qrPngBase64 }
GET  /api/auth/xiaomi/status       -> polls until authenticated, stores encrypted session server-side
GET  /api/cameras                  -> [{ did, name, model, online, transport, quality, ptzAngle, ptzElevation }]
POST /api/cameras/:did/stream      -> { quality: 1 | 4 }  (triggers MISS 0x102)
POST /api/cameras/:did/audio       -> { muted: boolean }  (triggers MISS 0x104 / 0x105)
POST /api/cameras/:did/ptz         -> { operation: 1|2|3|4 } (MISS 0x112, server-side 350 ms mutex/cooldown)
POST /api/cameras/:did/alarm       -> { preset, durationSec: 3..10 } (PCMA8 75% peak, 2 s cooldown)
WS   /ws/cameras/:did/talk         -> binary 160-byte PCMA8 frames @ 20 ms (server handles 0x106/0x107/0x108)
GET  /api/cameras/:did/timeline    -> RDT 6 parsed records + >90s gap list
GET  /api/cameras/:did/thumb/:sec  -> RDT 5 640x360 JPEG
GET  /api/cameras/:did/clip/:sec   -> RDT 1 MP4 stream (cached, Range-header friendly)
```

---

## 12. Part I — Telegram Vault & Optional AI Layer

- **Telegram Backup Vault (`Bot API only — NO MTProto`):**
  - Private forum supergroup only.
  - **Topic `1` (`# General`):** Single pinned live Sync Status Card edited in place — **video uploads strictly blocked on Topic `1`**.
  - Per-camera forum topics hold archived clips/snapshots.
  - Caps: **`<= 48 MB`** per file, **`>= 4.5 s`** minimum spacing between upload/edit calls.
  - Deep link format: `https://t.me/c/<chatIdWithout-100>/<threadId>/<messageId>`.
- **On-Device Object Detection (`feature.surveillance`, Android phone-only):**
  - Multi-model Google MediaPipe `.tflite` catalog (`efficientdet_lite0_int8` ~4.6 MB default, `efficientdet_lite0_fp16` ~7.3 MB, `efficientdet_lite2_int8` ~7.5 MB, `ssd_mobilenet_v2_fp32` ~11.3 MB, `efficientdet_lite2_fp16` ~12.1 MB, `efficientdet_lite2_fp32` ~23.1 MB).
  - Runs in `IMAGE` mode via a `CONFLATED` frame channel so UI stays at 90 Hz.
  - *(For a web app backend: substitute Ultralytics YOLO / ONNX Runtime / Frigate on the same 360p stream.)*
- **Optional Cloud AI Q&A (`GeminiModels`):**
  - Free-tier only (`gemini-3.5-flash-lite` default, `gemini-3.1-flash-lite` 429 fallback, `gemini-helium`, `gemini-4-hydrogen`), quota-guarded.

---

## 13. Part J — Verified MiCam Android App Context & Open Items

### Key Android Project Facts
- `applicationId`: `com.aistudio.micam.kxqmzp` · `namespace`: `com.example` · `minSdk=24` · `compileSdk/targetSdk=37` · `AGP 9.1.1` · `Kotlin 2.4.21` · `Compose BOM 2026.06.01` · `Room 2.7.0` · `Tink 1.15.0` · `Media3 1.5.1` · `MediaPipe 1.5.0`.
- Pure-Kotlin camera/protocol modules (zero native `.so`): `core.protocol`, `core.stream`, `core.rdt`.
- Default ABI filter: `arm64-v8a` (overridable via `-PabiFilter=armeabi-v7a`). Keep uncompressed `.so` (`jniLibs.useLegacyPackaging` default) for Android 15/16 16 KB page-size compatibility.
- Preserve `debug.keystore*`, `signingConfigs`, `buildTypes` signing assignments, bundled fonts (`Plus Jakarta Sans`, `Pacifico`, `JetBrains Mono`), and `MAJOR_CAPABILITY_SERVER_SIDE_GEMINI_API` in `metadata.json`.
- **Two-phase startup (`BootGate`):** Phase 0 paints cached Home + dials `360p` streams immediately; Phase 1 (`dual_360p_ready`, `3.0 s` timeout, or tab tap) unlocks Room, Telegram, MediaPipe, WorkManager, RDT, and Updater.
- **Verified baseline:** `114/114` unit/Robolectric tests pass (`./gradlew :app:testDebugUnitTest :app:assembleDebug --no-daemon` → `BUILD SUCCESSFUL`).

### Recent Fixes Already Applied
1. **Universal 8s zero-HEVC watchdog (`Cs2MissClient.kt`):** Removed legacy `isGroundFloor` gate so **all cameras** reconnect cleanly if still at `0` HEVC packets 8s after `0x102` retry (fixes `Main Floor` stuck at `0 fps` / `LIVE` after `CS2+UDP` fallback).
2. **Pure-sine alarm tones & Control UI (`AlarmAndToneSynthesizer.kt`, `CameraControlScreen.kt`):** Added 6 new pure-sine presets + `Pure Siren` sweep, moved Talk+Alarm left / compact PTZ D-pad right, removed stale pan/tilt degree pill, switched presets to a Material 3 dropdown.
3. **Multi-model MediaPipe selector (`SurveillanceModels.kt`, `EfficientDetObjectDetector.kt`):** 6 downloadable official `.tflite` models persisted via `survModelId` (async restore on `Dispatchers.IO`).
4. **MediaPipe R8 release fix (`app/proguard-rules.pro`):** Added `-keep class com.google.common.flogger.** { *; }` to fix `Graph.<clinit>` Flogger crash in minified release APKs.
5. **Labs & Home polish:** `startLabsRun()` clears stale report text, `stopLabsRun()` resets `isRunning = false` immediately, report exports read `ConnectionTraceLog.snapshotNow()`, Home camera card titles use `MonoFontFamily` `SemiBold`.

### Pending On-Device / CI Checks
- Verify MediaPipe Flogger keep rule in a fresh minified release APK (`Live AI` + `Boxes` + `Verbose` → `MediaPipe ObjectDetector initialized`).
- Verify `Main Floor` 8s no-video watchdog on physical hardware during `CS2+UDP` fallback.
- Audition pure-sine speaker presets and test switching larger MediaPipe models on device.
- Check raw GitHub Actions log above `HandleStaleOutputsStep.java:77` for the truncated `Stable Release` CI failure (local `--rerun-tasks` passes).
- Confirm GitHub Release signing secrets (`ANDROID_KEYSTORE_*`) are configured and Telegram bot token is rotated.

---

## 14. Appendix — Privacy Rules, CI Checks & Quick Verification

### Repository Docs Map
- `AGENTS.md` — concise onboarding brief & invariants
- `docs/CAMERA_PROTOCOL.md`, `docs/ARCHITECTURE.md`, `docs/DECISIONS.md`, `docs/PRIVACY_AND_REDACTION.md`, `docs/STATUS_AND_BACKLOG.md`

### Secret/PII Hygiene Rules (`.github/workflows/ci-checks.yml`)
Never commit or echo raw values matching:
- Telegram bot tokens (`\d{6,15}:[A-Za-z0-9_-]{30,50}`) or chat IDs (`-100\d{7,15}`)
- Gemini/Google keys (`AIza...`), GitHub PATs (`ghp_...`, `github_pat_...`), PEM private keys
- Literal `serviceToken=...`, `ssecurity=...`, `passToken=...` (in unit tests, construct dynamically at runtime)
- Numeric `userId` / `cUserId` / `did`, P2P UIDs (`XXXXX-######-XXXXX`), or private LAN IPs (`10.x`, `192.168.x`, `172.16–31.x`)
- `MiCam_LabReport_*.txt` or non-template `.jks`/`.keystore` files

### Build & Test Commands (Android)
```bash
./gradlew :app:testDebugUnitTest :app:assembleDebug --no-daemon
./gradlew :app:compileDebugKotlin --rerun-tasks --no-daemon --stacktrace
./gradlew :app:assembleRelease -PabiFilter="arm64-v8a" --no-daemon --stacktrace
bash .github/scripts/build_context_bundle.sh --split /tmp/micam-ctx
```
