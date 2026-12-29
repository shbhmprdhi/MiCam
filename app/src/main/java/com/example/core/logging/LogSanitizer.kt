package com.example.core.logging

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Fail-closed leakproof log sanitizer and deterministic alias redactor (`core.logging`).
 *
 * Keeps `.txt` Lab reports and Trace exports useful for debugging while guaranteeing zero
 * real camera DIDs, P2P UIDs, user IDs, LAN IPs, bot tokens/handles, chat IDs, API keys,
 * PATs, Bearer tokens, or Xiaomi session credentials ever leave the device unredacted.
 */
object LogSanitizer {

    data class AuditResult(
        val isClean: Boolean,
        val violatedRules: List<String>
    )

    // Secret scrubbing patterns (never emit matched text on audit failure — rule name only!)
    private val BOT_URL_REGEX = Regex("(?i)/bot\\d{6,15}:[A-Za-z0-9_-]{20,60}")
    private val BOT_TOKEN_REGEX = Regex("\\b\\d{6,15}:[A-Za-z0-9_-]{20,60}\\b")
    private val GEMINI_KEY_REGEX = Regex("\\bAIza[0-9A-Za-z_-]{25,60}\\b")
    private val GITHUB_PAT_REGEX = Regex("\\b(?:ghp_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,})\\b")
    private val BEARER_REGEX = Regex("(?i)(Authorization\\s*[:=]\\s*Bearer\\s+)[^\\s,;}\"']+")
    private val X_GOOG_KEY_REGEX = Regex("(?i)(x-goog-api-key[\"']?\\s*[:=]\\s*)[\"']?[^\\s,;}\"']+[\"']?")
    private val QUERY_KEY_REGEX = Regex("(?i)([?&]key=)[^&#\\s\"']+")
    private val SENSITIVE_KV_REGEX = Regex(
        "(?i)\\b(serviceToken|ssecurity|passToken|crc_key|crcKey|license|init_string|initString|sign|public_key|publicKey|sessionKey|missSessionKeyB64|password|botToken|bot_token|telegramBotToken|clientPrivateKey|private_key|apiKey|api_key|pat)([\"']?\\s*[=:]\\s*)(?:\"[^\"]*\"|'[^']*'|[^\\s,;}\"']+)"
    )

    // Deterministic alias patterns
    private val BOT_HANDLE_REGEX = Regex("(?<!\\w)@[A-Za-z0-9_]{4,32}bot\\b", RegexOption.IGNORE_CASE)
    private val EMAIL_REGEX = Regex("\\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}\\b")
    private val PHONE_REGEX = Regex("(?<!\\w)\\+?[1-9][0-9\\s-]{8,14}[0-9](?!\\w)")
    private val CHAT_ID_REGEX = Regex("(?<!\\d)-100\\d{7,15}\\b")
    private val USER_ID_KV_REGEX = Regex("(?i)\\b(userId|user_id|cUserId)([\"']?\\s*[=:]\\s*)[\"']?(\\d{5,15})[\"']?")
    private val DID_KV_REGEX = Regex("(?i)\\b(did|device_id)([\"']?\\s*[=:]\\s*)[\"']?(\\d{7,14})[\"']?")
    private val P2P_UID_REGEX = Regex("\\b[A-Z0-9]{5,8}-\\d{5,8}-[A-Z0-9]{4,6}\\b")
    // Raw CS2 PUNCH_PKT (F1 41) / P2P_RDY_* (F1 42/43) dumps: bytes 4..23 encode the 20-byte P2P UID
    private val CS2_RAW_HEX_REGEX = Regex(
        "(?i)\\b(hex\\s*=\\s*F1\\s+4[123](?:\\s+[0-9A-F]{2}){2})(?:\\s+[0-9A-F]{2})+(?:\\s+\\.\\.\\.)?"
    )
    private val PRIVATE_IP_REGEX = Regex(
        "\\b(?:10\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}|192\\.168\\.\\d{1,3}\\.\\d{1,3}|172\\.(?:1[6-9]|2\\d|3[0-1])\\.\\d{1,3}\\.\\d{1,3})\\b"
    )
    private val SUBNET_SUFFIX = Regex("(/\\d{1,2})")

    // Strict fail-closed audit rules (run AFTER sanitization; emit rule names ONLY)
    private val AUDIT_RULES: List<Pair<String, Regex>> = listOf(
        "telegram_bot_url" to BOT_URL_REGEX,
        "telegram_bot_token" to BOT_TOKEN_REGEX,
        "gemini_api_key" to GEMINI_KEY_REGEX,
        "github_pat" to GITHUB_PAT_REGEX,
        "bearer_token" to Regex("(?i)Authorization\\s*[:=]\\s*Bearer\\s+(?!\\[REDACTED\\])[A-Za-z0-9._-]{12,}"),
        "x_goog_api_key" to Regex("(?i)x-goog-api-key[\"']?\\s*[:=]\\s*(?!\\[REDACTED\\])[A-Za-z0-9_-]{12,}"),
        "query_api_key" to Regex("(?i)[?&]key=(?!\\[REDACTED\\])[^&#\\s\"']+"),
        "service_token" to Regex("(?i)\\bserviceToken[\"']?\\s*[=:]\\s*[\"']?(?!\\[REDACTED\\])[A-Za-z0-9+/=_-]{6,}"),
        "ssecurity" to Regex("(?i)\\bssecurity[\"']?\\s*[=:]\\s*[\"']?(?!\\[REDACTED\\])[A-Za-z0-9+/=_-]{6,}"),
        "pass_token" to Regex("(?i)\\bpassToken[\"']?\\s*[=:]\\s*[\"']?(?!\\[REDACTED\\])[A-Za-z0-9+/=_-]{6,}"),
        "crc_key" to Regex("(?i)\\b(?:crcKey|crc_key)[\"']?\\s*[=:]\\s*[\"']?(?!\\[REDACTED\\])[A-Za-z0-9+/=_-]{6,}"),
        "client_private_key" to Regex("(?i)\\bclientPrivateKey[\"']?\\s*[=:]\\s*[\"']?(?!\\[REDACTED\\])[A-Za-z0-9+/=_-]{6,}"),
        "miss_session_key" to Regex("(?i)\\bmissSessionKeyB64[\"']?\\s*[=:]\\s*[\"']?(?!\\[REDACTED\\])[A-Za-z0-9+/=_-]{6,}"),
        "password_kv" to Regex("(?i)\\bpassword[\"']?\\s*[=:]\\s*[\"']?(?!\\[REDACTED\\])[^\\s,;}\"']{3,}"),
        "telegram_chat_id" to CHAT_ID_REGEX,
        "telegram_bot_handle" to BOT_HANDLE_REGEX,
        "email_address" to EMAIL_REGEX,
        "phone_number" to Regex("(?<!\\w)\\+\\d[0-9\\s-]{8,14}\\d(?!\\w)"),
        "p2p_uid" to P2P_UID_REGEX,
        "cs2_raw_uid_hex" to CS2_RAW_HEX_REGEX,
        "private_lan_ip" to PRIVATE_IP_REGEX,
        "xiaomi_did" to Regex("(?i)\\b(?:did|device_id)[\"']?\\s*[=:]\\s*[\"']?\\d{8,14}"),
        "xiaomi_user_id" to Regex("(?i)\\b(?:userId|user_id|cUserId)[\"']?\\s*[=:]\\s*[\"']?\\d{6,15}")
    )

    // Deterministic alias maps (per process session)
    private val didAliases = ConcurrentHashMap<String, String>()
    private val uidAliases = ConcurrentHashMap<String, String>()
    private val ipAliases = ConcurrentHashMap<String, String>()
    private val didCounter = AtomicInteger(0)
    private val uidCounter = AtomicInteger(0)
    private val ipCounter = AtomicInteger(0)

    fun resetAliasesForTest() {
        didAliases.clear()
        uidAliases.clear()
        ipAliases.clear()
        didCounter.set(0)
        uidCounter.set(0)
        ipCounter.set(0)
    }

    private fun letterAlias(prefix: String, index: Int): String {
        val letter = ('A' + (index % 26))
        val suffix = if (index >= 26) "${index / 26}" else ""
        return "<${prefix}_$letter$suffix>"
    }

    fun sanitize(input: String?): String {
        if (input.isNullOrEmpty()) return ""
        var out = input

        // 1. Hard-scrub credentials & tokens
        out = BOT_URL_REGEX.replace(out, "/bot[REDACTED]")
        out = BOT_TOKEN_REGEX.replace(out, "[REDACTED_BOT_TOKEN]")
        out = GEMINI_KEY_REGEX.replace(out, "[REDACTED_GEMINI_KEY]")
        out = GITHUB_PAT_REGEX.replace(out, "[REDACTED_GITHUB_PAT]")
        out = BEARER_REGEX.replace(out) { m -> "${m.groupValues[1]}[REDACTED]" }
        out = X_GOOG_KEY_REGEX.replace(out) { m -> "${m.groupValues[1]}[REDACTED]" }
        out = QUERY_KEY_REGEX.replace(out) { m -> "${m.groupValues[1]}[REDACTED]" }
        out = SENSITIVE_KV_REGEX.replace(out) { m ->
            val key = m.groupValues[1]
            val sep = m.groupValues[2].trimEnd()
            val normalizedSep = if (sep.contains(":")) ":" else "="
            "$key$normalizedSep[REDACTED]"
        }

        // 2. Deterministic privacy aliases & PII scrubbing
        out = BOT_HANDLE_REGEX.replace(out, "<BOT_HANDLE>")
        out = EMAIL_REGEX.replace(out, "<EMAIL>")
        out = PHONE_REGEX.replace(out) { m ->
            val candidate = m.value
            val digitsOnly = candidate.count { it.isDigit() }
            // Avoid scrubbing timestamps (e.g. 2026-12-29) or pure short counters
            if (candidate.startsWith("+") && digitsOnly in 10..15) "<PHONE>" else candidate
        }
        out = CHAT_ID_REGEX.replace(out, "<CHAT_ID>")
        out = USER_ID_KV_REGEX.replace(out) { m -> "${m.groupValues[1]}${m.groupValues[2]}<USER_ID>" }
        out = DID_KV_REGEX.replace(out) { m ->
            val key = m.groupValues[1]
            val sep = m.groupValues[2]
            val rawDid = m.groupValues[3]
            val alias = didAliases.computeIfAbsent(rawDid) { letterAlias("DID", didCounter.getAndIncrement()) }
            "$key$sep$alias"
        }
        out = CS2_RAW_HEX_REGEX.replace(out) { m -> "${m.groupValues[1]} [UID_HEX_REDACTED]" }
        out = P2P_UID_REGEX.replace(out) { m ->
            val rawUid = m.value
            uidAliases.computeIfAbsent(rawUid) { letterAlias("UID", uidCounter.getAndIncrement()) }
        }
        out = PRIVATE_IP_REGEX.replace(out) { m ->
            val rawIp = m.value
            if (rawIp.endsWith(".0")) {
                "<LAN_SUBNET>"
            } else {
                ipAliases.computeIfAbsent(rawIp) { letterAlias("LAN_IP", ipCounter.getAndIncrement()) }
            }
        }
        // Normalize "<LAN_SUBNET>/24" nicely if suffix stayed
        out = out.replace(Regex("<LAN_SUBNET>${SUBNET_SUFFIX.pattern}"), "<LAN_SUBNET>")

        return out
    }

    /**
     * Fail-closed pre-export audit. Returns rule names ONLY (never matched text).
     */
    fun auditClean(text: String?): AuditResult {
        if (text.isNullOrEmpty()) return AuditResult(isClean = true, violatedRules = emptyList())
        val violated = mutableListOf<String>()
        for ((ruleName, regex) in AUDIT_RULES) {
            if (regex.containsMatchIn(text)) {
                violated += ruleName
            }
        }
        return AuditResult(isClean = violated.isEmpty(), violatedRules = violated)
    }

    /**
     * Sanitizes and verifies clean output; throws [SecurityException] naming ONLY rule IDs
     * if any unredacted pattern remains.
     */
    fun sanitizeOrFailClosed(input: String?): String {
        val cleaned = sanitize(input)
        val audit = auditClean(cleaned)
        if (!audit.isClean) {
            throw SecurityException("Export blocked by LogSanitizer rules: ${audit.violatedRules.joinToString(", ")}")
        }
        return cleaned
    }
}
