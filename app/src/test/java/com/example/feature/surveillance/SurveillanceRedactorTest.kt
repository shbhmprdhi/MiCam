package com.example.feature.surveillance

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SurveillanceRedactorTest {

    @Test
    fun scrubsRawGeminiApiKeyAndHeadersAndUrlParams() {
        val fakeKey = listOf("AI", "za", "Sy", "TEST_", "0".repeat(27)).joinToString("")
        val raw = "POST https://generativelanguage.googleapis.com/v1beta/models/x?key=$fakeKey x-goog-api-key: $fakeKey apiKey=\"$fakeKey\""
        val clean = SurveillanceRedactor.sanitize(raw)

        assertFalse(clean.contains(fakeKey))
        assertFalse(SurveillanceRedactor.containsPotentialApiKey(clean))
        assertTrue(clean.contains("[REDACTED]"))
    }

    @Test
    fun masksApiKeyForUiDisplay() {
        assertEquals("Not set", SurveillanceRedactor.maskApiKey(""))
        assertEquals("AIzaSy••••vwxy", SurveillanceRedactor.maskApiKey("AIzaSyABCDEFGHIJKLMNvwxy"))
    }

    @Test
    fun plausibleKeyCheckRejectsWhitespaceAndShortStrings() {
        assertFalse(SurveillanceRedactor.isPlausibleApiKey("short"))
        assertFalse(SurveillanceRedactor.isPlausibleApiKey("AIzaSy bad key with spaces 1234567890"))
        val validKey = listOf("AI", "za", "Sy", "TEST_", "0".repeat(27)).joinToString("")
        assertTrue(SurveillanceRedactor.isPlausibleApiKey(validKey))
    }
}
