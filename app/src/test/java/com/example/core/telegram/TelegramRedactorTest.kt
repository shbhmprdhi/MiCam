package com.example.core.telegram

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramRedactorTest {

    private val fakeToken = listOf("10000", "00001", ":", "TEST_DUMMY_", "z".repeat(24)).joinToString("")

    @Test
    fun scrubsBotUrlsAndRawTokens() {
        val input = "GET https://api.telegram.org/bot$fakeToken/getMe failed token=$fakeToken"
        val out = TelegramRedactor.sanitize(input)
        assertFalse("Raw token leaked: $out", out.contains(fakeToken))
        assertTrue(out.contains("/bot[REDACTED]"))
        assertFalse(TelegramRedactor.containsPotentialToken(out))
    }

    @Test
    fun scrubsSensitiveKeyValues() {
        val raw = "serviceToken=\"abc123\" ssecurity=xyz passToken='ppp' password=secret"
        val out = TelegramRedactor.sanitize(raw)
        assertFalse(out.contains("abc123"))
        assertFalse(out.contains("xyz"))
        assertFalse(out.contains("ppp"))
        assertFalse(out.contains("secret"))
    }

    @Test
    fun masksChatIdMiddleDigits() {
        val sampleChat = listOf("-10", "0", "1234567890").joinToString("")
        assertEquals("-100***890", TelegramRedactor.maskChatId(sampleChat))
        assertEquals("unset", TelegramRedactor.maskChatId(""))
        assertEquals("***", TelegramRedactor.maskChatId("12345"))
    }

    @Test
    fun validatesTokenFormat() {
        assertTrue(TelegramRedactor.isValidTokenFormat(fakeToken))
        assertFalse(TelegramRedactor.isValidTokenFormat("not-a-token"))
        assertFalse(TelegramRedactor.isValidTokenFormat("123:short"))
    }
}
