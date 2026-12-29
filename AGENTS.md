# AGENTS.md — Master AI Onboarding Brief

## 1. Mission & Target Hardware
- **App:** MiCam — Pure Kotlin + Jetpack Compose + Material 3 Android app.
- **Primary device:** Snapdragon 778G, Android 16 (API 36+), locked **90 Hz** (`11.1 ms` frame budget).
- **Future constraint:** Keep `core.stream`, `core.rdt`, and `core.protocol` **100% Pure Kotlin** with **zero native `.so`** dependencies so a future `armeabi-v7a` Android TV APK can reuse them cleanly.
- **Phone-only native dependencies** (MediaPipe Tasks Vision) live exclusively inside `feature.surveillance`.

## 2. Hard Safety & Anti-Brick Invariants (NEVER VIOLATE)
1. **RDT Allowlist:** ONLY `RDT 1` (MP4 download), `RDT 5` (thumbnail), and `RDT 6` (timeline list) are permitted. **`RDT 11` is strictly blocked** (`SecurityException`).
2. **MIoT Allowlist:** `SIID 4` properties are **read-only**. Never issue destructive, OTA, reset, or formatting commands.
3. **SoftAP Routing:** NEVER call `ConnectivityManager.bindProcessToNetwork()`. Always bind local `CS2` sockets to the SoftAP (`wlan1`) IPv4 interface and pin upstream `OkHttpClient` instances (Xiaomi Cloud, Telegram, Gemini, Updater) to the validated upstream internet `Network`.
4. **Telegram Vault:** Bot API only (no MTProto). Private forum supergroup only. Topic `1` (`# General`) is strictly status-card only — video uploads blocked on Topic `1`. `<= 48 MB` file cap, `>= 4.5s` pacing, Android UIDT background uploads.
5. **Keystores & AI Studio Signing:** Never modify `debug.keystore`, `debug.keystore.base64`, or AI Studio's `release`/`debugConfig` signing assignments in `app/build.gradle.kts`.

## 3. Architecture Summary
- **Two-Phase Startup (`BootGate`):**
  - Phase 0: `FastBootCache` paints Home skeleton + snapshots; lean `AeadConfig` Tink `boot_tickets` loads in parallel with `wlan1` probe; dials local `CS2+TCP` -> `MISS 0x100/0x101` -> `TX 0x102` 360p immediately.
  - Phase 1: Opens on `dual_360p_ready`, `3.0s` safety timeout, or `user_tab_tap`. Room, Telegram Vault, MediaPipe, Gemini, WorkManager (`Configuration.Provider`), RDT, and Updater are strictly gated behind `BootGate.awaitPhase1()`.
- **Media Pipeline:** Single-threaded HEVC `MediaCodec` actor (`HevcDecoderLadder`) with strict `IDR_QUEUE` gate (`VPS/SPS/PPS + IDR`). Live Opus (`codec=1032`) `AudioTrack` stays deferred until Unmute.
- **Widgets & PiP:** Material You XML `RemoteViews(Map<SizeF, RemoteViews>)` (`1×1` → `4×3+`), `WidgetLiveFeedService` (`connectedDevice` FGS, `RGB_565` ~1.5 fps), standalone `QuickPipActivity`.
- **Stable Updater (`core.updater`):** Public-repo-friendly (no PAT required) fetching `releases/latest/download/update-stable.json` with ETag caching and SHA-256 verification. Small/beta testing uses local USB `debug` installs.
- **Privacy (`core.logging.LogSanitizer`):** Fail-closed deterministic alias redaction for all `.txt` exports.

## 4. Build & Verification Commands
```bash
./gradlew testDebugUnitTest
./gradlew assembleDebug
./gradlew assembleRelease
```

## 5. Privacy Rule for AI Sessions
- NEVER commit, paste, or echo real tokens, keys, chat IDs, camera DIDs, P2P UIDs, private LAN IPs, emails, phone numbers, or city names.
- In unit tests, build synthetic tokens **dynamically at runtime** (never literal regex-matching strings).

## 6. Session Discipline
Before making changes, read `docs/STATUS_AND_BACKLOG.md` (and relevant protocol/architecture doc). Update `docs/STATUS_AND_BACKLOG.md` after finishing milestones.
