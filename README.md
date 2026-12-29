# MiCam

Offline-WLAN-first Android companion for Xiaomi `chuangmi.camera.029b06` (MJSXJ18CM) cameras: dual local 360p live feeds, instant 2K PiP & resizable home-screen widgets, microSD RDT playback, optional on-device surveillance + Free-Tier Gemini Q&A, and encrypted private Telegram archival.

## Highlights
- **Two-phase offline-WLAN-first boot (`BootGate`):** paints the minimal Home shell and dials local `CS2+TCP` 360p feeds over SoftAP (`wlan1`) first; Room, Telegram Vault, MediaPipe, Gemini, and RDT remain gated until `dual_360p_ready`, `3.0s` timeout, or tab tap.
- **Material You resizable widgets (`1×1` → `4×3+`):** inline `~1.5 fps` `RGB_565` live preview plus emerald PiP button launching standalone `QuickPipActivity`.
- **100% Pure-Kotlin core:** `core.stream`, `core.rdt`, and `core.protocol` carry zero native `.so` or Go/NDK dependencies.
- **Fail-closed privacy & zero secrets in repo:** bring-your-own Xiaomi, Telegram Bot API, and optional Free-Tier Gemini credentials stored strictly on-device in Tink + Android Keystore (`allowBackup=false`).

## Build & Test
```bash
./gradlew testDebugUnitTest
./gradlew assembleDebug
```
Small/beta testing runs via local USB `debug` installs; signed R8-optimised Stable releases publish from GitHub Actions on `v*` tags or manual dispatch (and auto-update via `update-stable.json`).
See `AGENTS.md`, `docs/ARCHITECTURE.md`, and `docs/PRIVACY_AND_REDACTION.md` for full contributor and AI onboarding instructions.

## Privacy & Security
No credentials, keys, camera IDs, or personal logs are stored in this repository. All exported `.txt` diagnostics pass through `core.logging.LogSanitizer` (fail-closed deterministic alias redaction). See `SECURITY.md`.
