# Security Policy

## Reporting a Vulnerability
Please do **not** open a public issue containing credentials, tokens, camera IDs, or raw diagnostic traces. Use GitHub Security Advisories (private vulnerability reporting) or contact the repository owner privately.

## Credential Storage
- All user-entered credentials (Xiaomi session, CS2 boot tickets, Telegram Bot token/chat ID, optional Gemini API key, optional GitHub PAT) are encrypted on-device with **Google Tink** backed by **Android Keystore**.
- `android:allowBackup="false"` is enforced in `AndroidManifest.xml`.
- Only strictly non-secret UI boot metadata (`displayName`, cached decoder name, snapshot file path) lives in `FastBootCache`.

## Leakproof Diagnostics
- Every `.txt` Labs report and Trace export passes through `com.example.core.logging.LogSanitizer`.
- Exports fail closed if any secret or unaliased identifier matches an audit rule, displaying **only the rule name** (never the matched value).

## CI & Secret Scanning
- Pull requests and pushes to `main` run `.github/workflows/ci-checks.yml`, which blocks committed keystores, tokens, PATs, camera UIDs/DIDs, and raw trace files.
- Unit tests generate synthetic fixtures dynamically at runtime to avoid false-positive secret scanner alerts.
