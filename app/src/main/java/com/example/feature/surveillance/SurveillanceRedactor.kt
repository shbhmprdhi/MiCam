package com.example.feature.surveillance

/**
 * Pure-Kotlin secret redactor ensuring user-entered Gemini API keys (`AIza...`),
 * `x-goog-api-key` headers, and query `?key=...` parameters never appear in Trace logs,
 * Lab `.txt` exports, or thrown exception messages.
 */
object SurveillanceRedactor {
    private val GEMINI_KEY_REGEX = Regex("""\bAIza[0-9A-Za-z\-_]{20,60}\b""")
    private val HEADER_KEY_REGEX = Regex(
        """(?i)(x-goog-api-key|gemini_api_key|geminiApiKey|api_key|apiKey)["']?\s*[=:]\s*(?:"[^"]*"|'[^']*'|[^\s,;}"']+)"""
    )
    private val URL_KEY_PARAM_REGEX = Regex("""(?i)([?&]key=)[^&\s"'<>]+""")

    fun sanitize(input: String?): String {
        if (input.isNullOrEmpty()) return ""
        var out = input
        out = URL_KEY_PARAM_REGEX.replace(out) { m -> "${m.groupValues[1]}[REDACTED]" }
        out = GEMINI_KEY_REGEX.replace(out, "[REDACTED_GEMINI_KEY]")
        out = HEADER_KEY_REGEX.replace(out) { m ->
            val key = m.groupValues.getOrNull(1).orEmpty().ifBlank { "api_key" }
            "$key=[REDACTED]"
        }
        return out
    }

    /**
     * Validates basic Google AI Studio key shape without printing the key in any error.
     */
    fun isPlausibleApiKey(key: String?): Boolean {
        val trimmed = key?.trim().orEmpty()
        return trimmed.length in 25..80 && !trimmed.any { it.isWhitespace() }
    }

    fun maskApiKey(key: String?): String {
        val trimmed = key?.trim().orEmpty()
        if (trimmed.isEmpty()) return "Not set"
        if (trimmed.length <= 10) return "••••••"
        return "${trimmed.take(6)}••••${trimmed.takeLast(4)}"
    }

    fun containsPotentialApiKey(text: String?): Boolean {
        if (text.isNullOrEmpty()) return false
        if (GEMINI_KEY_REGEX.containsMatchIn(text)) return true
        return URL_KEY_PARAM_REGEX.findAll(text).any { match ->
            val afterEq = match.value.substringAfter('=')
            !afterEq.startsWith("[REDACTED", ignoreCase = true)
        }
    }
}
