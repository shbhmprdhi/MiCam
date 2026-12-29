package com.example.core.telegram

/**
 * Mandatory secret-redaction utility applied to EVERY Telegram URL, exception message,
 * JSON body, Trace line, telemetry string, and exported `.txt` Labs report.
 * Never allows raw Bot API tokens (`<digits>:<secret>`) or `/bot<token>` paths to leak.
 */
object TelegramRedactor {
    private val BOT_URL_REGEX = Regex("(?i)/bot\\d{6,15}:[A-Za-z0-9_-]{20,60}")
    private val BOT_TOKEN_REGEX = Regex("\\b\\d{6,15}:[A-Za-z0-9_-]{20,60}\\b")
    private val SENSITIVE_KV_REGEX = Regex(
        "(?i)(serviceToken|ssecurity|passToken|password|botToken|bot_token|telegramBotToken|clientPrivateKey|private_key)[\"']?\\s*[=:]\\s*(?:\"[^\"]*\"|'[^']*'|[^\\s,;}\"']+)"
    )

    fun sanitize(input: String?): String {
        if (input.isNullOrEmpty()) return ""
        var out = input
        out = BOT_URL_REGEX.replace(out, "/bot[REDACTED]")
        out = BOT_TOKEN_REGEX.replace(out, "[REDACTED_BOT_TOKEN]")
        out = SENSITIVE_KV_REGEX.replace(out) { m ->
            val key = m.groupValues.getOrNull(1).orEmpty().ifBlank { "secret" }
            "$key=[REDACTED]"
        }
        return out
    }

    /**
     * Masks middle digits of a Telegram numeric chat ID for logs/reports (e.g., `<CHAT_ID>` -> `-100***890`).
     */
    fun maskChatId(chatId: String?): String {
        val raw = chatId?.trim().orEmpty()
        if (raw.isEmpty()) return "unset"
        if (raw.length <= 6) return "***"
        val prefix = if (raw.startsWith("-100") && raw.length > 7) "-100" else raw.take(3)
        val suffix = raw.takeLast(3)
        return "$prefix***$suffix"
    }

    /**
     * Validates basic BotFather token format `<digits>:<secret>` without exposing the token on error.
     */
    fun isValidTokenFormat(token: String?): Boolean {
        val trimmed = token?.trim().orEmpty()
        return trimmed.matches(Regex("^\\d{6,15}:[A-Za-z0-9_-]{20,60}$"))
    }

    /**
     * Returns true if the supplied text contains any unmasked Telegram bot token pattern.
     */
    fun containsPotentialToken(text: String?): Boolean {
        if (text.isNullOrEmpty()) return false
        return BOT_URL_REGEX.containsMatchIn(text) || BOT_TOKEN_REGEX.containsMatchIn(text)
    }
}
