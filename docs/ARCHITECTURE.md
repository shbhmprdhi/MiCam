# Architecture Overview

MiCam is a 100% Kotlin + Jetpack Compose + Material 3 Android application designed for **zero-cloud local-LAN boot**, **90 Hz smoothness**, and **strict module isolation**.

## Package Layout
| Package | Responsibility | Native `.so`? |
|---|---|---|
| `core.protocol` | `MISS 3.2.7.0`, `CS2`, `RDT (1, 5, 6)` wire codecs and crypto primitives | No (Pure Kotlin) |
| `core.stream` | `StreamEngine`: dual-camera sessions, single-threaded HEVC `MediaCodec` actor, `IDR_QUEUE`, Opus `AudioTrack`, PTZ, PTT, `PCMA8` alarm | No (Pure Kotlin) |
| `core.rdt` | Timeline indexing, clip fetch, allowlist guard (`1, 5, 6`; `11` blocked) | No (Pure Kotlin) |
| `core.telegram` | Bot-API-only Telegram Vault client, topic sync, pinned status card, UIDT background uploader | No (Pure Kotlin) |
| `core.ai` | Free-tier Gemini client (`GeminiFreeClient`) with strict quota/privacy guards | No (Pure Kotlin) |
| `core.logging` | Fail-closed `LogSanitizer` with deterministic alias redaction | No (Pure Kotlin) |
| `core.updater` | Single-channel `Stable` public-repo GitHub Releases updater with SHA-256 verification | No (Pure Kotlin) |
| `core.data` | Tink-encrypted preferences (`MiCamPreferences`), lean `BootTicketsStore`, `FastBootCache` | No (Pure Kotlin) |
| `core.labs` | Unattended automated diagnostics suite + single-file `.txt` `LabReportExporter` | No (Pure Kotlin) |
| `feature.surveillance` | On-device MediaPipe `efficientdet_lite0_int8.tflite` detector, bounding boxes, event history | Phone-only |
| `feature.backup` | Interactive Telegram Vault setup wizard, Bot Health dashboard, upload queue UI | No (Pure Kotlin) |
| `ui` / widgets | `Home`, `Timeline`, `Backup`, `Labs`, `CameraControl`, `QuickPipActivity`, resizable Material You widgets, `WidgetLiveFeedService` | No |

> Keeping `core.stream` and `core.rdt` pure Kotlin ensures future `armeabi-v7a` TV builds stay lean and free of MediaPipe native libraries.

## Two-Phase Startup (`BootGate`)
Cold start prioritizes getting live camera video on screen before initializing background services:
1. **Phase 1 (Offline WLAN-First):**
   - Load minimal `BootTicketsStore` (lean Tink `AeadConfig`) and `FastBootCache.cachedDecoderName`.
   - Render minimal `Home` shell (`Home | Timeline | Backup | Labs`).
   - Connect both `360p` streams over `wlan1` / LAN immediately.
   - `StartupPerfTracker` records monotonic timestamps and runs `isolation_audit`.
2. **Phase 2 (`BootGate.awaitPhase1()`):**
   - Deferred until Phase 1 settles: Telegram Vault sync/UIDT queue, `feature.surveillance` worker initialization, and `core.updater` GitHub release check.
   - All upstream internet calls (`Telegram`, `Gemini`, `GitHub Releases`) use an `OkHttpClient` pinned to the validated upstream internet `Network`, leaving camera LAN sockets isolated.

## Telegram Backup Vault (`Bot API Only`)
- **Transport:** Strictly official Telegram Bot API over HTTPS — **no MTProto** and no user session login.
- **Topics & Status Card:** General (`Topic 1`) holds a single pinned live Sync Status Card edited in place; camera clips route into per-camera forum topics (`<CHAT_ID>`).
- **Rate & Size Guardrails:**
  - Single-file upload ceiling: **48 MB** (staying safely under Bot API limits).
  - Minimum spacing between upload/edit API calls: **>= 4.5s** to avoid flood limits.
  - Background uploads run via Android 16 **User-Initiated Data Transfer (UIDT)** jobs.
- **Credentials:** Bot token, group chat ID, and topic IDs are encrypted via Tink and redacted as `<BOT_TOKEN>`, `<BOT_HANDLE>`, and `<CHAT_ID>` in all logs.

## Surveillance Funnel (`feature.surveillance`)
- Driven via a compact `Watch: ON/OFF` chip in the `Home` header (and integrated inside `CameraControl -> Detect`).
- Feeds `360p` frames through a bounded `IMAGE` + `CONFLATED` channel into MediaPipe `efficientdet_lite0_int8.tflite` (`320x320` RGB, 80 COCO classes) to prevent backlog and keep UI at 90 Hz.
- Optionally summarizes / answers Q&A via `core.ai.GeminiFreeClient` (free tier only) and forwards snapshots to Telegram when enabled.

## Widgets & `QuickPipActivity`
- **Material You Resizable Widgets (`1×1` → `4×3+`):** Built with lightweight XML `RemoteViews(Map<SizeF, RemoteViews>)`.
- **`WidgetLiveFeedService`:** `connectedDevice` foreground service streaming `RGB_565` inline snapshots (~1.5 fps) with direct Play/Stop actions.
- **`QuickPipActivity`:** Standalone low-overhead activity launched from the widget's green PiP button straight into floating 20+ fps video without booting the full Home shell.

## Stable In-App Updater (`core.updater`)
- **Public-Repo First:** Works with **zero GitHub PAT** required.
  - Fetches `https://github.com/{owner}/{repo}/releases/latest/download/update-stable.json` directly with `If-None-Match` ETag caching every 12h (plus manual **Check Now**).
  - Optional collapsible Tink-encrypted PAT field is available for private forks or higher API rate limits.
- **Safety:** Compares strictly by `versionCode` (with Semver fallback), downloads into `cacheDir/updates/*.apk.part`, verifies exact SHA-256 against manifest / `SHA256SUMS.txt`, aborts and deletes on mismatch, prompts `ACTION_MANAGE_UNKNOWN_APP_SOURCES` when needed, and prunes old APKs after update. Small/beta testing uses local USB `debug` installs.
