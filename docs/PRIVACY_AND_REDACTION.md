# Privacy & Redaction Rules

MiCam enforces **zero-leak** hygiene across two boundaries:
1. **Git Repository & CI:** No real secrets, personal identifiers, or regex-matching fake tokens ever committed.
2. **Exported `.txt` Traces & Lab Reports (`core.logging.LogSanitizer`):** Fail-closed redaction before Copy or Share.

## Deterministic Alias Map (`LogSanitizer`)
Deterministic aliases replace identifying values consistently within a session so multi-camera bugs remain debuggable after pasting a trace into a chat:

| Category | Pattern Examples | Exported Alias |
|---|---|---|
| Camera Device ID (`did`) | 10–12 digit configured DIDs | `<DID_A>`, `<DID_B>`, ... |
| P2P UID | 20-char `XXXX-######-XXXXX` | `<UID_A>`, `<UID_B>`, ... |
| Xiaomi User ID | Numeric `userId` | `<USER_ID>` |
| Private LAN IPv4 | `192.168.x.x`, `10.x.x.x`, `172.16–31.x.x` | `<LAN_IP_A>`, `<LAN_IP_B>`, ... |
| LAN Subnet | `192.168.x.0/24` etc. | `<LAN_SUBNET>` |
| Telegram Bot Handle | `@...bot` | `<BOT_HANDLE>` |
| Telegram Supergroup ID | `-100\d{8,}` | `<CHAT_ID>` |

## Hard Secret Scrubbing
These are always stripped unconditionally (never aliased):

| Secret Type | Rule | Replacement |
|---|---|---|
| Telegram Bot Token | `\d{8,11}:[A-Za-z0-9_-]{35}` | `<BOT_TOKEN>` |
| Gemini / Google API Key | `AIza[0-9A-Za-z_-]{35}` | `<GOOGLE_API_KEY>` |
| GitHub PAT | `ghp_...`, `github_pat_...`, `gho_...`, `ghu_...` | `<GITHUB_PAT>` |
| Xiaomi / Camera Creds | `serviceToken`, `ssecurity`, `passToken`, `sessionKey`, `crc_key`, `license`, `init_string`, `public_key`, `sign` | `<REDACTED>` |
| Authorization / Bearer | `Bearer <token>`, `token=<val>` | `<REDACTED>` |
| Email / Phone | Standard email / international phone patterns | `<EMAIL>` / `<PHONE>` |

## Fail-Closed Export Gate
Before any `.txt` trace or Labs report is copied to the clipboard or handed to Android's share sheet:
1. Run `LogSanitizer.sanitize(rawText)`.
2. Run `LogSanitizer.auditClean(sanitizedText)`.
3. If **any** rule still matches, **abort the copy/share** and show a concise message listing only the rule names (never the matched text).

## Unit Test Rule (Prevents GitHub Secret Scanning False Positives)
Never write literal strings matching real token/key/chat-ID regexes inside test files. Construct synthetic values dynamically at runtime:
```kotlin
val fakeBotToken = listOf("123456789", ":", "AA", "B".repeat(33)).joinToString("")
val fakeGeminiKey = listOf("AIza", "Sy", "X".repeat(33)).joinToString("")
val fakeChatId = listOf("-100", "1234567890").joinToString("")
val fakePat = listOf("ghp", "_", "A".repeat(36)).joinToString("")
```

## CI Secret & PII Leak Scan
Every push and PR to `main` runs `.github/workflows/ci-checks.yml`, which executes a regex scan across tracked files (excluding binary assets and explicitly ignored paths) and fails without printing matched secret text if any rule triggers.
