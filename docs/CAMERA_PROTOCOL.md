# Camera Protocol Reference (`chuangmi.camera.029b06`)

This document captures the verified local-LAN protocol behavior, wire constants, and **hard anti-brick allowlists** for the MiCam client. Never expand or bypass these allowlists without explicit hardware verification.

## Device Target & Transport
- **Model:** `chuangmi.camera.029b06` (two local cameras aliased as `<DID_A>` / `<DID_B>`, P2P UIDs `<UID_A>` / `<UID_B>`).
- **Primary Transport:** Local-LAN `CS2+TCP` (with `CS2+UDP` fallback only where supported) over the phone's Wi-Fi interface (`wlan1` SoftAP or LAN `Network` bound per-socket via `Socket.bindSocket(network)` — **never** `bindProcessToNetwork()`).
- **Wire Protocol:** `MISS 3.2.7.0` with Curve25519 / ECDH handshake, encrypted control/media channels, and strict sequence tracking.
- **Anti-Brick Rule:** Only read-only or verified commands listed below may be sent to cameras. No firmware flash, factory reset, AP credential wipe, or unverified `RDT`/`MIoT` write commands.

## Live Video (`HEVC`)
- **Channels:** Dual simultaneous `360p` streams on Home (`<DID_A>`, `<DID_B>`); `2K` hardware decode on single focused camera.
- **Codec:** H.265 / HEVC via single-threaded `MediaCodec` actor (hardware decoder cached in `FastBootCache.cachedDecoderName` to skip repeated codec probing).
- **IDR Recovery (`IDR_QUEUE`):**
  - First-IDR green-screen / blank reference artifacts are prevented by queuing frames strictly from the first valid IDR NALU (`VPS`/`SPS`/`PPS` + `IDR`).
  - Automated green-frame pixel-variance detector monitors startup and reconnect frames.
  - HW vs SW A/B decoding is exposed strictly for `Labs` diagnostics.
- **Pause / Stop Safety:**
  - `sendVideoStop(0x103)` must never tear down healthy `CS2` sockets on transient/null exceptions. Log exception class + message safely and reconnect cleanly if needed.

## Live Audio & Speaker-Safe Burglar Alarm
- **Inbound Live Audio:** Opus (`codec=1032`) decoded into a jitter-buffered `AudioTrack` with underrun counting exposed to `Labs`.
- **Two-Way Talk (PTT):** Speaker-gated push-to-talk over the verified MISS audio return channel.
- **Burglar Alarm:**
  - **Codec:** `PCMA8` (G.711 A-law, 8 kHz) speaker-safe synthesized siren or validated custom uploaded tone.
  - **Durations:** Fixed presets only (`3s` / `5s` / `10s`) with hard ceiling and automatic stop so the camera speaker cannot overheat or hang on a stuck loop.

## PTZ Telemetry
- **Commands:** `MISS 0x112` -> `0x113` for pan/tilt control.
- **Telemetry:** Live `angle` and `elevation` reported back from camera responses.

## RDT Recording Protocol (`Allowlist Locked`)
- **Permitted RDT Channels (Strictly Locked):**
  - `RDT 1` — Allowed (index / clip metadata).
  - `RDT 5` — Allowed (recording stream / clip fetch).
  - `RDT 6` — Allowed (timeline entry listing; verified 10,000+ entries).
- **Blocked RDT Channels:**
  - **`RDT 11` is explicitly BLOCKED** (never send, probe, or fallback to `RDT 11`).
  - Any RDT channel outside `{1, 5, 6}` must fail closed locally before touching the socket.

## MIoT / Spec Properties
- **`SIID 4`:** Strictly **read-only**. Do not send write/set actions to `SIID 4`.
- **Cloud Auth:** Session credentials (`serviceToken`, `ssecurity`, `passToken`, `sessionKey`, `crc_key`, `sign`) are stored exclusively inside Tink-encrypted on-device storage and are never committed, logged, or exported in traces.
