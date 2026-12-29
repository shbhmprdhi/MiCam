# Status & Backlog

Last updated: 2026-12-28

## Working & Verified
- **Local-LAN Boot & `BootGate`:** Two-phase startup (lean `BootTicketsStore`, `FastBootCache.cachedDecoderName`, `StartupPerfTracker` monotonic waterfall + `isolation_audit`).
- **Live Video (`core.stream`):** Dual `360p` `CS2+TCP` / `MISS 3.2.7.0` streams, `2K` HW switches (`173–378ms`), `IDR_QUEUE` eliminating first-IDR green screen on `c2.qti.hevc.decoder`, green-frame pixel-variance detector.
- **Audio & Controls:** Jitter-buffered Opus live audio (`codec=1032`), `MISS 0x112 -> 0x113` PTZ with live `angle`/`elevation`, speaker-safe `PCMA8` Burglar Alarm (`3s` / `5s` / `10s`).
- **RDT Playback (`core.rdt`):** `RDT 1`, `5`, `6` working (`RDT 6` verified at 10,000+ entries); `RDT 11` blocked; `SIID 4` read-only.
- **Telegram Backup Vault (`core.telegram` + `feature.backup`):** Bot-API-only setup wizard, topic creation, pinned live status card, Android 16 UIDT uploads, safe smoke test, Tink-encrypted storage.
- **Surveillance (`feature.surveillance`):** Integrated into `CameraControl -> Detect` + `Home` `Watch: ON/OFF` chip (4-tab bottom nav preserved), MediaPipe `efficientdet_lite0_int8.tflite` + optional `GeminiFreeClient` free-tier Q&A.
- **Widgets & `QuickPipActivity`:** Resizable Material You `1×1` → `4×3+` widgets, `WidgetLiveFeedService` (`RGB_565` ~1.5 fps inline preview), standalone `QuickPipActivity` green PiP button.
- **Privacy & Repo Hardening:** Full secret/PII audit & scrub, dynamic runtime fake tokens in all unit tests, fail-closed `core.logging.LogSanitizer`, chat-agnostic `AGENTS.md`/`GEMINI.md`/`docs/*`, dual-channel CI & Release workflows, public-repo-friendly `core.updater`.

## Open Items & Follow-Ups
- **Configure GitHub Release Signing Secrets:** Add `ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD` in GitHub repo settings to activate automated Beta/Stable APK publishing (pre-secrets CI runs green without them).
- **Re-provision New Telegram Bot:** Rotate to a fresh BotFather token inside the app's Telegram Setup Wizard (old bot was deleted after the prior secret-scanning alert).
- **Timeline `video_stop` Edge-Case Regression Watch:** Continue verifying zero socket teardown during rapid tab switches and background/foreground transitions on physical hardware.
- **90 Hz Frame Budget Polish:** Verify idle `Backup`/`Labs` jank remains `< 5%` on PixelOS Android 16 across extended sessions.

## Next Milestones
1. **First Signed `Beta` Auto-Release** pushed from `main` and verified via in-app `Settings -> Updates` (no PAT).
2. **First `Stable` R8 Release (`v*` tag)** verified for install-in-place upgrade compatibility and APK size.
3. **Optional TV (`armeabi-v7a`) Flavor Audit** leveraging pure-Kotlin `core.stream` + `core.rdt` isolation.
