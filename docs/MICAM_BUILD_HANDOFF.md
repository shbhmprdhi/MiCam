# MiCam — Master Build Handoff Document

> **Last updated:** 2026-12-29  
> **Purpose:** Complete, self-contained onboarding & engineering handoff so any AI coding agent or engineer can safely build, verify, debug, and extend **MiCam** without prior chat history.  
> **Privacy & Safety:** This document intentionally contains **zero** real tokens, API keys, camera DIDs, P2P UIDs, private LAN IPs, Telegram chat IDs, emails, or personal identifiers.

---

## 1. Executive Summary & Target Platform

- **App Name:** `MiCam` (`res/values/strings.xml`, `metadata.json`, launcher label)
- **Description:** Local-WLAN-first home security camera viewer, 2K PiP companion, on-device object detection, and ₹0 Telegram archival app for dual **Xiaomi MJSXJ18CM** (`chuangmi.camera.029b06`) cameras (`Ground Floor`, `Main Floor`).
- **Package / Identity:**
  - `namespace`: `"com.example"` (keep unchanged — drives `R` class and directory tree)
  - `applicationId`: `"com.aistudio.micam.kxqmzp"` (keep unchanged)
  - `minSdk`: `24` · `targetSdk`: `37` · `compileSdk`: `37` (`minorApiLevel = 0`)
  - Java compatibility: `JavaVersion.VERSION_11` (CI builds with Temurin JDK 21)
  - Default ABI filter: `arm64-v8a` (overridable via `-PabiFilter=armeabi-v7a` for future TV builds)
- **Primary Physical Target:** Snapdragon 778G, Android 16 (API 36+), locked **90 Hz** (`11.1 ms` frame budget).
- **Future Portability Constraint:** Keep `core.stream`, `core.rdt`, and `core.protocol` **100% Pure Kotlin with zero native `.so` dependencies** so a future `armeabi-v7a` Android TV APK can reuse them cleanly. Phone-only native libraries (MediaPipe Tasks Vision) live exclusively inside `feature.surveillance`.
- **Platform Metadata (`metadata.json`):** Preserve `"majorCapabilities": ["MAJOR_CAPABILITY_SERVER_SIDE_GEMINI_API"]`. Keep `name` synced with `app_name` (`"MiCam"`).

---

## 2. Non-Negotiable Hard Safety & Security Invariants

**Violating any rule below can brick camera hardware, break device signing/upgrades, expose secrets, or regress Android 15/16 compatibility.**

1. **RDT Command Allowlist (`core.protocol.RdtProtocol`):**
   - **ONLY** `RDT 1` (MP4 download), `RDT 5` (thumbnail), and `RDT 6` (timeline list) are permitted.
   - **`RDT 11` is strictly blocked** (throws `SecurityException`).
2. **MISS Opcode Allowlist (`core.protocol.MissAllowlist` in `CameraSafetyPolicy.kt`):**
   - Allowed opcodes: `0x100` (auth req), `0x102` (video start/quality), `0x103` (video stop), `0x104` (audio start/unmute), `0x105` (audio stop/mute), `0x106` (speaker start/PTT), `0x108` (speaker stop), `0x10B` (audio format query — *not* PTZ), `0x110` (RDT close), `0x112` (relative PTZ move: `1=Left, 2=Right, 3=Up, 4=Down`, `350 ms` min cooldown, single in-flight).
   - Anything else throws `SecurityException`.
3. **miIO / MIoT Policy (`core.protocol.MiioSafetyPolicy` in `CameraSafetyPolicy.kt`):**
   - Allowed methods: `miIO.info`, `get_properties`, `set_properties`.
   - Permanently blocked substrings: `set_motor`, `motor`, `ota`, `firmware`, `flash`, `reboot`, `reset`, `factory`, `format`, `eject`, `upgrade`, `burn`, `erase`, `dd`, `shell`.
   - **`SIID 4` (microSD storage) is strictly read-only.**
   - Allowed writable SIIDs: `2, 3, 6, 8` (`300 ms` min write cooldown + `TemporaryWriteRollbackGuard` for temporary writes).
   - Allowed readable SIIDs: `2, 3, 4, 6, 8`.
4. **SoftAP Network Routing:**
   - **NEVER** call `ConnectivityManager.bindProcessToNetwork()`.
   - Bind local `CS2` sockets to the SoftAP (`wlan1`) IPv4 interface; pin upstream `OkHttpClient` instances (Xiaomi Cloud, Telegram, Gemini, Updater, MediaPipe model downloads) to the validated upstream internet `Network` via `PinnedOkHttpFactory` + `NetworkMonitor`.
5. **Telegram Vault Policy:**
   - Bot API only (no MTProto). Private forum supergroup only.
   - Topic `1` (`# General`) is strictly status-card only — **video uploads blocked on Topic `1`**.
   - `<= 48 MB` file cap, `>= 4.5s` pacing, Android UIDT background uploads (`TelegramUploadJobService`).
6. **Signing, Keystores & APK Compatibility:**
   - **NEVER** modify `debug.keystore`, `debug.keystore.base64`, `signingConfigs`, or `buildTypes` signing assignments in `app/build.gradle.kts`.
   - Do **NOT** change `applicationId` or `namespace`.
   - Keep `jniLibs.useLegacyPackaging` at its default (uncompressed `.so`) for Android 15/16 **16 KB page-size compatibility**.
   - Keep bundled fonts intact: **Plus Jakarta Sans**, **Pacifico**, and **JetBrains Mono**.
7. **Working Burglar Alarm Transport:**
   - Preserve `AudioFramePacer` (`160 B @ 20 ms`, 50 pkt/s, `4`-frame silence pre-buffer at `5 ms` spacing, no `setSoTimeout` mutations in `sendSpeakerAlaw()`).
   - Peak PCM strictly capped at **75%** (`MAX_PCM_PEAK = 24575`, `-2.5 dBFS`), monotonic `20 ms` raised-cosine fade-in/out to `0`, `MAX_ALARM_SEC = 10` clamp, `2 s` cooldown.
8. **Secrets, PII & Credential Storage:**
   - Credentials stored exclusively in Tink-encrypted DataStore (`SecureCredentialsStore`, `BootTicketsStore`, `TelegramVaultStore`) — **fail-closed, zero plaintext fallback**.
   - All `.txt` exports pass through `core.logging.LogSanitizer` (deterministic alias redaction).
   - In unit tests, build synthetic credentials **dynamically at runtime** (never literal regex-matching strings — CI `secret-scan` fails closed).
   - Never commit `MiCam_LabReport_*.txt`, real keystores (`.jks`/`.keystore` outside `debug.keystore`), tokens, chat IDs, camera DIDs, P2P UIDs, or private LAN IPs.

---

## 3. Tech Stack & Exact Dependency Versions (`gradle/libs.versions.toml`)

| Category | Dependency / Plugin | Version |
|---|---|---|
| Build / Compiler | AGP (`com.android.application`) | `9.1.1` |
| | Kotlin (`compose` & `serialization` plugins) | `2.4.21` |
| | KSP (`com.google.devtools.ksp`) | `2.3.14` |
| | Secrets Gradle Plugin | `2.0.1` |
| | Google Services Plugin (`missingGoogleServicesStrategy = WARN`) | `4.5.0` |
| UI / Compose | Compose BOM (Material 3, Icons Core & Extended, UI) | `2026.06.01` |
| | Activity Compose | `1.10.1` |
| | Navigation Compose (type-safe `@Serializable` routes) | `2.8.9` |
| | Core KTX / Core SplashScreen | `1.18.0` / `1.2.0` |
| | Lifecycle (`runtime-ktx`, `viewmodel-compose`, `runtime-compose`) | `2.8.7` |
| | Coil Compose | `2.7.0` |
| | AndroidX Browser (Custom Tabs for Xiaomi OAuth) | `1.10.0` |
| | Metrics Performance (`JankStats`) | `1.0.0` |
| Concurrency / Data | Kotlinx Coroutines (`core`, `android`, `test`) | `1.10.2` |
| | Kotlinx Serialization JSON | `1.8.0` |
| | Room (`runtime`, `ktx`, `compiler` via KSP) | `2.7.0` |
| | DataStore | `1.1.7` |
| | WorkManager (`work-runtime-ktx`) | `2.12.0` |
| Security / Net | Google Tink Android (`tink-android`) | `1.15.0` |
| | OkHttp | `4.10.0` |
| Media / ML | Media3 (`exoplayer`, `ui`) | `1.5.1` |
| | MediaPipe Tasks Vision (`tasks-vision`) | `1.5.0` |
| Testing | JUnit / AndroidX JUnit / Test Core / Runner | `4.13.2` / `1.3.0` / `1.6.1` / `1.6.2` |
| | Robolectric | `4.16.1` |
| | Espresso Core (template test dep only — do **not** run emulator tests in cloud env) | `3.7.0` |

> **Unused dependencies in `app/build.gradle.kts` are intentionally commented out** (Firebase, Retrofit, Moshi, CameraX, Accompanist, Play Services Location, Media3 Transformer/Muxer, OkHttp logging interceptor) to minimize APK size and build time. Do not uncomment unless actually needed.

### Build & Release Flags (`gradle.properties` & `app/build.gradle.kts`)
- **Locale stripping:** `androidResources { localeFilters += listOf("en") }`
- **Release optimizations:** `isMinifyEnabled = true`, `isShrinkResources = true`, `isCrunchPngs = true`, `isDebuggable = false`, `proguard-android-optimize.txt` + `app/proguard-rules.pro`
- **APK metadata:** `dependenciesInfo { includeInApk = false; includeInBundle = true }`
- **ABI default:** `resolvedAbiFilter` defaults to `"arm64-v8a"` (keeps debug and release APKs small for Snapdragon 778G while supporting `-PabiFilter=armeabi-v7a`).
- **Debug signing fallback order:**
  1. `localRelease` (gitignored `keystore.properties` if present — allows seamless USB upgrades over Stable)
  2. `debugConfig` (`debug.keystore` if present on disk)
  3. AGP built-in `debug` (on CI runners without `debug.keystore`)
- **Release signing order:** `ci` (env vars `ANDROID_KEYSTORE_PATH/PASSWORD/ALIAS/KEY_PASSWORD`) → `release` (AI Studio default).

---

## 4. Architecture & Complete Package Map (`app/src/main/java/com/example/`)

### Entry Points
- `MiCamApp.kt` — Application class (`WorkManager` `Configuration.Provider`, deferred init via `BootGate`)
- `MainActivity.kt` — Single-activity edge-to-edge host, Navigation Compose, PiP & intent routing
- `QuickPipActivity.kt` — Standalone translucent instant-launch floating 360p PiP (used by widgets)
- `ui/StopConfirmDialogActivity.kt` — Confirmation dialog for stopping active widget/service feeds

### Navigation Routes (`ui/navigation/MiCamRoutes.kt`)
All type-safe `@Serializable` Navigation Compose destinations:
- `OnboardingRoute`
- `HomeRoute` (bottom nav tab 1)
- `TimelineRoute` (bottom nav tab 2)
- `BackupRoute` (bottom nav tab 3)
- `LabsRoute` (bottom nav tab 4)
- `QuickView2KRoute(cameraId: String, fromControl: Boolean = false)`
- `CameraControlRoute(cameraId: String, initialTab: Int = 0)` (tabs include Live/Controls + Detect)

### `core/` (Shared Engine & Data Layer)
- **`core/data/`**
  - `BootGate.kt` — Two-phase startup coordinator:
    - *Phase 0:* `FastBootCache` paints Home skeleton + snapshots; lean Tink `BootTicketsStore` loads in parallel with `wlan1` probe; dials local `CS2+TCP` → `MISS 0x100/0x101` → `TX 0x102` 360p immediately.
    - *Phase 1:* Opens on `dual_360p_ready`, `3.0 s` safety timeout, or `user_tab_tap`. Gates Room, Telegram Vault, MediaPipe, Gemini, WorkManager, RDT, and Updater.
  - `MiCamRepository.kt` — Central coordinator wiring cameras, streams, prefs, surveillance detector, and trace state. Restores persisted `survModelId` asynchronously on `Dispatchers.IO` (never `runBlocking`).
  - `StartupPerfTracker.kt` — Monotonic startup waterfall + `isolation_audit` telemetry.
  - `RdtGalleryController.kt`, `RdtGalleryManager.kt`, `RdtTimelineModels.kt` — Timeline/SD clip indexing & downloads.
  - `datastore/`: `BootTicketsStore.kt`, `FastBootCache.kt`, `MiCamPreferences.kt` (includes `survModelId`), `SecureCredentialsStore.kt`
  - `db/`: `MiCamDatabase.kt`, `MiCamDao.kt`, `MiCamEntities.kt`, `SurveillanceDao.kt`, `SurveillanceEntities.kt`
- **`core/protocol/`** *(Pure Kotlin, zero `.so`)*
  - `CameraSafetyPolicy.kt` — `MissAllowlist`, `MiioSafetyPolicy`, `PtzCommandHelper`, `CameraRateLimiter`, `TemporaryWriteRollbackGuard`
  - `Cs2Connection.kt`, `Cs2MissClient.kt` — Local CS2+TCP/UDP transport, `MISS 3.2.7.0` auth & commands, **universal 8s zero-HEVC watchdog reconnect** (see §5.1)
  - `MissCrypto.kt`, `MissWireCodec.kt`, `PureKotlinCodecs.kt`, `ProtocolModels.kt`
  - `RdtProtocol.kt` — `RDT 1, 5, 6` framing (`RDT 11` blocked)
  - `RealXiaomiProtocolEngine.kt`, `XiaomiCloudAuthClient.kt`, `XiaomiLongPollingAuthClient.kt`
  - `ConnectionTraceLog.kt` — Thread-safe ring buffer (`snapshotNow()` for lag-free report exports)
- **`core/media/`**
  - `HevcDecoderLadder.kt` — Single-threaded `MediaCodec` actor (HW `c2.qti.hevc.decoder` with SW fallback), strict `IDR_QUEUE` gate (`VPS/SPS/PPS + IDR`), green-frame pixel-variance detector
  - `HevcSpsParser.kt`, `LiveOpusAudioPlayer.kt` (deferred until Unmute, `codec=1032`), `MediaPipelineController.kt`
- **`core/stream/`** *(Pure Kotlin, zero `.so`)*
  - `StreamEngine.kt`, `HevcAnnexBParser.kt`, `IdrGateStateMachine.kt`, `OpusHeaderBuilder.kt`
  - `AudioFramePacer.kt` — `160 B @ 20 ms` (50 pkt/s), `DEFAULT_PRE_BUFFER_FRAMES = 4`, `DEFAULT_PRE_BUFFER_INTERVAL_NS = 5_000_000L`
  - `AlarmAndToneSynthesizer.kt` — 7 pure-sine presets + 3 8-bit piezo presets + custom + 440 Hz Labs tone
  - `CustomAlarmToneProcessor.kt` — Custom audio file slicing/looping + local phone preview decoding
- **`core/rdt/`**: `RdtRetrievalEngine.kt` *(Pure Kotlin, zero `.so`)*
- **`core/network/`**: `NetworkMonitor.kt`, `PinnedOkHttpFactory.kt`
- **`core/labs/`**: `IsoBmffInspector.kt`, `JankStatsTracker.kt`, `LabReportExporter.kt`, `LabsModels.kt`, `LabsTelemetryCollector.kt`
- **`core/logging/`**: `LogSanitizer.kt`
- **`core/telegram/`**: `TelegramBotApiClient.kt`, `TelegramModels.kt`, `TelegramPayloadBuilder.kt`, `TelegramRateLimiter.kt`, `TelegramRedactor.kt`, `TelegramUploadJobService.kt`, `TelegramVaultManager.kt`, `TelegramVaultStore.kt`
- **`core/updater/`**: `GitHubReleaseUpdater.kt` (public-repo-friendly, `releases/latest/download/update-stable.json`, ETag caching, SHA-256 verification), `Semver.kt`, `UpdateBottomSheet.kt`, `UpdateModels.kt`

### `feature/`
- **`feature/surveillance/`** *(Houses MediaPipe native `.so` dependency)*
  - `SurveillanceEngine.kt`, `SurveillanceRepository.kt`, `SurveillanceModels.kt`, `SurveillanceForegroundService.kt`, `SurveillanceDigestWorker.kt`, `SurveillanceTelegramForwarder.kt`
  - `EfficientDetObjectDetector.kt` — Multi-model download/switch/cache manager & MediaPipe `ObjectDetector` wrapper
  - `MotionDetector.kt`, `CrossCamLinker.kt`, `ZoneAndCoordMapper.kt`, `GeminiQuotaGuard.kt`, `SurveillanceRedactor.kt`
  - `SurveillanceAskAiView.kt`, `SurveillanceEventsView.kt`, `SurveillanceSummariesView.kt`, `SurveillanceSettingsSheet.kt`, `NightWatchDimOverlay.kt`
  - `SurveillanceScreen.kt` *(currently unreferenced — live UI uses `CameraControlSurveillanceViews.kt`)*
- **`feature/timeline/`**: `NvrTimelineScrubber.kt`, `TimelineCalendarSheet.kt`, `TimelineExoPlayer.kt`, `TimelineFormatters.kt`, `TimelineGalleryGrid.kt`
- **`feature/backup/`**: `TelegramSetupWizard.kt`, `VaultDashboardView.kt`
- **`feature/labs/`**: `LabsTestRunner.kt`
- **`feature/widgets/`**: `MiCamWidgetConfigActivity.kt`, `MiCamWidgetProvider.kt`, `MiCamWidgetRenderer.kt`, `WidgetLiveFeedService.kt` (`connectedDevice` FGS, `RGB_565` ~1.5 fps), `WidgetPrefs.kt`

### `ui/`
- `MiCamViewModel.kt`
- `theme/`: `Color.kt`, `Theme.kt`, `Type.kt` (`PlusJakartaSansFontFamily`, `PacificoFontFamily`, `MonoFontFamily`)
- `components/`: `ConnectionTraceSheet.kt`, `LiveCameraSurface.kt`, `SharedComponents.kt`
- `screens/`: `HomeScreen.kt`, `CameraControlScreen.kt`, `CameraControlSurveillanceViews.kt`, `QuickView2KScreen.kt`, `TimelineScreen.kt`, `BackupScreen.kt`, `LabsScreen.kt`, `OnboardingScreen.kt`, `SettingsOverlay.kt`, `XiaomiAuthDialogs.kt`

### Existing Repository Docs (`docs/`)
- `docs/ARCHITECTURE.md`
- `docs/CAMERA_PROTOCOL.md`
- `docs/DECISIONS.md`
- `docs/PRIVACY_AND_REDACTION.md`
- `docs/STATUS_AND_BACKLOG.md` (update after completing milestones)
- `docs/prompts/NEW_CHAT_BOOTSTRAP.md`

---

## 5. Key Subsystem Contracts & Latest Implemented Changes

### 5.1 CS2/MISS No-Video Watchdog (`Cs2MissClient.kt` lines 1130–1169)
- After `MISS 0x101` auth OK and `TX 0x102 video_start`:
  - At **`+2.5 s`**, if `videoPackets == 0`, re-sends `0x102` once.
  - At **`+8.0 s`** (`+5.5 s` after retry), if still `videoPackets == 0`, logs `still 0 HEVC packets 8s after 0x102 retry (<protocolLabel>)` and invokes `handleSocketClosed(...)` to trigger a clean socket reconnect.
- **Recent fix:** Removed the legacy `isGroundFloor` gate so **both `Ground Floor` and `Main Floor`** recover automatically instead of sitting stuck on a stale frame as green `LIVE` / `0 fps` (seen when `Main Floor` fell back to `CS2+UDP`, received audio `codec=1032`, and missed its `0x102` ACK).

### 5.2 Alarm, Test Tones & Camera Control Layout (`AlarmAndToneSynthesizer.kt`, `CameraControlScreen.kt`)
- **11 Presets in `AlarmPreset`:**
  - **7 Pure-Sine Tones (`isPureSine = true`):** `PURE_650HZ` (650 Hz), `PURE_800HZ` (800 Hz), `PURE_1000HZ` (1 kHz), `PURE_1250HZ` (1.25 kHz), `PURE_1500HZ` (1.5 kHz), `PURE_2000HZ` (2 kHz), `PURE_SWEEP` (`Pure Siren`, 750↔1,450 Hz smooth 1.0 s cycle, zero silent gaps). Zero `tanh`, zero harmonics, continuous phase, `0.85 * MAX_PCM_PEAK` (`-3.9 dBFS`).
  - **3 8-Bit Piezo Buzzer Presets:** `KLAXON_HILO` (`Piezo Hi-Lo`, 960↔1,440 Hz), `SECURITY_WAIL` (`Retro Siren`, 880↔1,520 Hz), `STROBE_ALERT` (`Piezo Beep`, 1,280 Hz triple-beep). Peak capped at `MAX_PCM_PEAK = 24575` (`75%`, `-2.5 dBFS`).
  - **Custom Tone:** `CUSTOM` (loaded audio file via `CustomAlarmToneProcessor`).
  - Plus `generate440HzToneFrames()` for Labs PTT verification.
- **Control Tab UI (`control_ptz_ptt_card`):**
  - Side-by-side `Row`: **LEFT** = Talk + Alarm (`weight(1f)`), **RIGHT** = compact `CircularPtzDPad(outerSize = 148.dp)` preserving `>= 48.dp` touch targets.
  - Removed stale `Pan __° · Tilt __°` readout.
  - Material 3 `DropdownMenu` (`alarm_preset_dropdown`) with `PURE` badges, inline **Preview**, **Load Audio**, **Delete custom**, and expandable `Fire <label>: [3s] [5s] [10s]` confirmation row.

### 5.3 Multi-Model On-Device Object Detection (`SurveillanceModels.kt`, `EfficientDetObjectDetector.kt`)
All 6 models are verified official Google MediaPipe `.tflite` downloads hosted under `https://storage.googleapis.com/mediapipe-models/object_detector/...`:

| Model ID | Display Name | Size | Input / Precision | Badge & Notes |
|---|---|---|---|---|
| `efficientdet_lite0_int8` *(default)* | EfficientDet-Lite0 INT8 | `~4.6 MB` | `320×320` · INT8 | Fast Default (~25.7% mAP, bundled asset path `models/efficientdet_lite0_int8.tflite`) |
| `efficientdet_lite0_fp16` | EfficientDet-Lite0 FP16 | `~7.3 MB` | `320×320` · FP16 | Crisper Scores |
| `efficientdet_lite2_int8` | EfficientDet-Lite2 INT8 | `~7.5 MB` | `448×448` · INT8 | Small Objects (~34% mAP) |
| `ssd_mobilenet_v2_fp32` | SSD MobileNetV2 FP32 | `~11.3 MB` | `320×320` · FP32 | Low Latency (~20% mAP) |
| `efficientdet_lite2_fp16` | EfficientDet-Lite2 FP16 | `~12.1 MB` | `448×448` · FP16 | Balanced Pro |
| `efficientdet_lite2_fp32` | EfficientDet-Lite2 FP32 | `~23.1 MB` | `448×448` · FP32 | Max Accuracy (heavier CPU) |

- **UI:** Persistent `DetectionModelSelectorCard` in `CameraDetectTabContent` (`surv_model_dropdown`, `surv_model_option_<id>`, `surv_model_download_btn`).
- **Persistence:** `survModelId` saved in `MiCamPreferences` and restored asynchronously on `Dispatchers.IO` inside `MiCamRepository`.
- **Optional Cloud AI Q&A (`GeminiModels`):** `gemini-3.5-flash-lite` (default, minimal thinking), `gemini-3.1-flash-lite` (429 fallback), `gemini-helium`, `gemini-4-hydrogen` — gated behind `GeminiQuotaGuard` (free-tier protection).
- **R8 Release Fix (`app/proguard-rules.pro` lines 43–52):**
  - On-device release crash showed `ExceptionInInitializerError | IllegalStateException: no caller found on the stack for: v41 @ Graph.<clinit>(SourceFile:1)` due to R8 stripping/inlining Google Flogger.
  - Added `-keep class com.google.common.flogger.** { *; }` and `-dontwarn com.google.common.flogger.**` alongside existing `com.google.mediapipe.**` and `com.google.protobuf.GeneratedMessageLite**` keeps.

### 5.4 Home Screen & Labs Polish
- **`HomeScreen.kt`:** `HomeCameraCard` titles (`Main Floor` / `Ground Floor`) styled in `MonoFontFamily`, `SemiBold`, `15.5.sp`, `letterSpacing = (-0.3).sp`.
- **`MiCamViewModel.kt` Labs fixes:**
  - `startLabsRun()` clears stale cached report text/path so mid-run or failed-run exports never leak old output.
  - `stopLabsRun()` immediately sets `isRunning = false` in addition to cancelling the job.
  - `copyLabsReportText` / `exportLabsReportTxt` read `ConnectionTraceLog.snapshotNow()` instead of conflated `StateFlow` snapshots.

---

## 6. CI/CD Workflows & Context Bundles

### `.github/workflows/ci-checks.yml` (push & PR to `main`)
1. **`secret-scan`:** Fail-closed Python regex scan (suppresses raw values). Blocks Telegram bot tokens, Gemini API keys, GitHub PATs, private key blocks, `serviceToken`/`ssecurity`/`passToken` literals, numeric `userId`/`cUserId`/`did`, `-100...` chat IDs, P2P UIDs, private LAN IPs, `MiCam_LabReport_*` files, and non-template `.jks`/`.keystore` files.
2. **`build-and-test`:** Temurin JDK 21 → `./gradlew testDebugUnitTest assembleDebug --no-daemon --stacktrace`.
3. **`context-bundle` (on push to `main`):** Runs `bash .github/scripts/build_context_bundle.sh --split "${RUNNER_TEMP}"` and uploads `ctx-part-01.txt` .. `ctx-part-16.txt` (unarchived, 7-day retention).

### `.github/workflows/stable-release.yml` (`v*` tags or `workflow_dispatch`)
1. Checks signing secrets (`ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`) — skips build cleanly if unset.
2. Runs `./gradlew testDebugUnitTest --no-daemon --stacktrace`.
3. Builds R8-minified APK: `./gradlew assembleRelease -PabiFilter="arm64-v8a" -PversionName=... -PversionCode=... --no-daemon --stacktrace`.
4. Prints full APK size, ABI `.so` breakdown, and top 15 largest entries.
5. Generates `dist-stable/MiCam-v<VER>.apk`, `SHA256SUMS.txt`, and `update-stable.json` (used by `core.updater.GitHubReleaseUpdater`), plus `${RUNNER_TEMP}/micam-context.txt`.
6. Publishes GitHub Release (`make_latest: "true"`), then always deletes temporary keystore and context bundle.

---

## 7. Verified Test Baseline

- **21 unit/Robolectric test files** under `app/src/test/java/com/example/` (covering `BootGate`, `LogSanitizer`, `CameraSafetyAndCodec`, `MissProtocolCrypto`, `RdtAndTimeline`, `StreamAndDecoderRegression`, `HevcAnnexBParser`, `IdrGateStateMachine`, `OpusHeaderBuilder`, `StreamEngineAndAlarm`, `LabsAndDecoderGate`, `TelegramPayloadBuilder/RateLimiter/Redactor`, `SemverAndUpdater`, `GeminiQuotaGuard`, `MotionDetector`, `SurveillanceRedactor`, `ZoneAndCoordMapper`, `ExampleUnitTest`, `ExampleRobolectricTest`).
- **Latest verified local status:**
  - `./gradlew :app:testDebugUnitTest :app:assembleDebug --no-daemon` → **`BUILD SUCCESSFUL`** (`114/114` tests passed, `0` failures, `0` errors, `0` skipped).
  - `./gradlew :app:compileDebugKotlin --rerun-tasks --no-daemon --stacktrace` → **`BUILD SUCCESSFUL`**.

---

## 8. Open Items & Pending Verification Checklist

### Needs Physical Device / Release APK Verification
1. **MediaPipe Flogger R8 keep rule:** Build a new minified release APK, open `Camera Control → Detect`, enable `Live AI` + `Boxes` + `Verbose`, and verify trace logs `MediaPipe ObjectDetector initialized` (no `Graph.<clinit>` Flogger crash).
2. **`Main Floor` 8s no-video watchdog:** Confirm on physical hardware that if `Main Floor` falls back to `CS2+UDP` with `0` HEVC packets, it cleanly reconnects after ~8s rather than staying stuck at `0 fps` / `LIVE`.
3. **Pure-sine alarm tones & multi-model dropdown:** Audition `650 Hz`–`2 kHz` + `Pure Siren` on the physical MJSXJ18CM speaker and test downloading/switching between `efficientdet_lite0_int8`, `efficientdet_lite2_int8`, and `efficientdet_lite2_fp16`/`fp32`.
4. **Telegram Bot rotation:** Ensure a fresh BotFather token is configured in-app via the Telegram Setup Wizard.
5. **90 Hz frame budget check:** Verify idle `Backup` / `Labs` jank remains `< 5%` on Android 16.
6. **Timeline `video_stop` regression watch:** Verify zero unintended socket teardown across rapid tab switches and background/foreground cycles.

### Open Engineering / CI Items
7. **GitHub Actions `Stable Release` truncated failure:** A prior CI run failed during `testDebugUnitTest` at `:app:compileDebugKotlin` (pasted log cut off above `HandleStaleOutputsStep.java:77`). Local `--rerun-tasks` passes cleanly. **Action:** Pull the full raw GitHub Actions log above `HandleStaleOutputsStep.java:77` to diagnose whether it is a stale Gradle cache/daemon output issue or a Linux-runner path/case error.
8. **GitHub Release Signing Secrets:** Confirm `ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, and `ANDROID_KEY_PASSWORD` are configured in repo settings before tagging the next `v*` stable release.
9. **Minor cleanup / optional enhancements (non-blocking):**
   - `feature/surveillance/SurveillanceScreen.kt` is currently unreferenced (`CameraControlSurveillanceViews.kt` powers the live Detect tab).
   - Optional UX polish: add a "Test on Current Frame" button in the Detect tab to compare downloaded detection models side-by-side on demand.
   - Monitor earlier non-blocking trace observations: `Ground Floor` staying on SW briefly after a `3.5s` watchdog trip, and an occasional `strict IDR gate dropping` right after `IDR_QUEUE OK` on `Main Floor`.

---

## 9. Quick-Start Commands for the Next AI Agent

```bash
# 1. Review current backlog & protocol invariants before editing
cat docs/STATUS_AND_BACKLOG.md
cat app/src/main/java/com/example/core/protocol/CameraSafetyPolicy.kt

# 2. Run unit tests + debug build (arm64-v8a default)
./gradlew :app:testDebugUnitTest :app:assembleDebug --no-daemon

# 3. Clean Kotlin recompile check (if diagnosing stale Gradle outputs)
./gradlew :app:compileDebugKotlin --rerun-tasks --no-daemon --stacktrace

# 4. Build release APK (only when release signing env vars are configured)
./gradlew :app:assembleRelease -PabiFilter="arm64-v8a" --no-daemon --stacktrace

# 5. Re-run the same secret-scan rules locally before pushing (never echo raw matches)
bash .github/scripts/build_context_bundle.sh --split /tmp/micam-ctx
```

### Checklist Before Finishing Any PR / Turn
- [ ] Zero changes to `debug.keystore*`, `signingConfigs`, `buildTypes` signing assignments, `applicationId`, or `MAJOR_CAPABILITY_SERVER_SIDE_GEMINI_API`
- [ ] `RDT 11` blocked; `SIID 4` read-only; no `bindProcessToNetwork()`
- [ ] Synthetic credentials in unit tests constructed dynamically at runtime
- [ ] `docs/STATUS_AND_BACKLOG.md` updated after completing a milestone
- [ ] `./gradlew :app:testDebugUnitTest :app:assembleDebug --no-daemon` passes cleanly
