# New Chat Bootstrap Prompt

Copy and paste the block below at the start of any new AI coding session to load full MiCam context in under 10 seconds with zero leaked secrets.

```text
You are working on MiCam (Android, 100% Kotlin + Jetpack Compose + Material 3, target: chuangmi.camera.029b06 local-LAN cameras).

Before editing code:
1. Read `AGENTS.md` (and `docs/CAMERA_PROTOCOL.md`, `docs/ARCHITECTURE.md`, `docs/DECISIONS.md`, `docs/STATUS_AND_BACKLOG.md`, `docs/PRIVACY_AND_REDACTION.md` as relevant).
2. Enforce all hard constraints:
   - Keep `core.stream` and `core.rdt` 100% Pure Kotlin (zero native `.so` dependencies).
   - Keep camera anti-brick allowlists strictly locked (`RDT 1, 5, 6` allowed; `RDT 11` BLOCKED; `SIID 4` read-only).
   - Never call `bindProcessToNetwork()`; pin upstream clients to the validated internet `Network` only.
   - Keep Telegram Backup strictly Bot-API-only (no MTProto, 48 MB cap, >= 4.5s spacing, UIDT).
   - Keep Gemini AI strictly Free-Tier only (`core.ai.GeminiFreeClient`).
   - Route all exported `.txt` traces/reports through fail-closed `core.logging.LogSanitizer`.
   - Never commit real secrets/PII or literal regex-matching fake tokens in unit tests (build fake tokens dynamically at runtime).
   - Never print raw secret values in responses or audit tables.
   - Preserve dual-channel release compatibility (same `applicationId`, single signing key, monotonic `versionCode`).

Task for this session:
<DESCRIBE YOUR TASK HERE>
```
