# Architecture Decision Records (ADRs)

## ADR-001: Telegram Bot API Only (No MTProto)
- **Decision:** Use the official HTTPS Telegram Bot API exclusively for Backup Vault uploads, topic routing, and pinned status cards.
- **Context:** MTProto requires embedding user session auth, API ID/hash pairs, native/complex protocol state, and carries account-lockout risk.
- **Consequences:** Single-file uploads stay capped at **48 MB** and API calls are paced at **>= 4.5s**, using Android 16 UIDT jobs for reliable background delivery. Zero user-account credentials exist on device.

## ADR-002: Free-Tier Gemini AI Only
- **Decision:** All cloud AI Q&A and event summaries inside `core.ai.GeminiFreeClient` target the Gemini API Free Tier only, with no billing-required endpoints.
- **Context:** Keeps ongoing personal surveillance costs at zero and prevents accidental paid usage.
- **Consequences:** Rate limits and payload sizes are handled conservatively with local fallbacks; all keys stay user-supplied and Tink-encrypted (never committed).

## ADR-003: `IMAGE` + `CONFLATED` Surveillance Frame Pipeline
- **Decision:** Feed on-device MediaPipe inference (`efficientdet_lite0_int8.tflite`) via a single `CONFLATED` frame channel in `IMAGE` running mode rather than an unbounded queue.
- **Context:** Target phone runs at locked 90 Hz (`11.1 ms` frame budget). Unbounded detection queues cause memory spikes, GC pauses, and 25–56 ms UI jank.
- **Consequences:** Slow inference frames drop gracefully to the latest frame, keeping live video decode and Compose rendering smooth.

## ADR-004: Separate `Trace` (Manual) vs `Labs` (Automated)
- **Decision:** Keep a lightweight always-on `Trace` ring buffer for manual user actions and a dedicated `Labs` suite for unattended multi-cycle diagnostics exporting one readable `.txt` report (no `.zip`).
- **Context:** Mixing automated stress tests with manual bug repro traces made analysis noisy and slow to copy into chats.
- **Consequences:** Both export paths pass through fail-closed `LogSanitizer.sanitizeOrFailClosed()` before copy or share.

## ADR-005: Single-App Dual-Channel Releases (`Beta` + `Stable`) & Monotonic `versionCode`
- **Decision:** Ship both `Beta` (fast auto-build on `main`, `isMinifyEnabled = false`, `arm64-v8a`) and `Stable` (tag/dispatch R8-optimised release) under the **same `applicationId` and signing key** with strictly monotonic `versionCode`.
- **Context:** Allows seamless in-place upgrades between Beta and Stable without uninstalling or losing Tink-encrypted camera/Telegram state.
- **Consequences:** In-app updater blocks automatic downgrades when switching from a newer Beta to an older Stable (*"On newer Beta — you'll move to Stable on the next Stable release"*).

## ADR-006: Fail-Closed Deterministic Trace Redaction
- **Decision:** Route all exported `.txt` traces and Lab reports through `core.logging.LogSanitizer` with deterministic aliases (`<DID_A>`, `<UID_A>`, `<LAN_IP_A>`, `<BOT_HANDLE>`, `<CHAT_ID>`) and a post-redaction `auditClean()` gate.
- **Context:** Users paste `.txt` reports into external chats; regex-only scrubbing risks silent leaks if a new secret format appears.
- **Consequences:** Deterministic aliases preserve multi-camera debugging correlation while blocking copy/share if any secret pattern survives.
