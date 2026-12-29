package com.example.core.logging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LogSanitizerTest {

    @Before
    fun setUp() {
        LogSanitizer.resetAliasesForTest()
    }

    // Dynamic synthetic fixture builders — prevent GitHub Secret Scanning false positives!
    private fun syntheticTelegramToken(): String =
        listOf("10000", "00001", ":", "TEST_", "DUMMY_TOKEN_", "x".repeat(20)).joinToString("")

    private fun syntheticGeminiKey(): String =
        listOf("AI", "za", "Sy", "DUMMY_", "0".repeat(26)).joinToString("")

    private fun syntheticGithubPat(): String =
        listOf("gh", "p_", "DUMMY_", "z".repeat(24)).joinToString("")

    private fun syntheticGithubFinePat(): String =
        listOf("github", "_pat_", "DUMMY_", "y".repeat(24)).joinToString("")

    private fun syntheticChatId(): String =
        listOf("-10", "0", "9876543210").joinToString("")

    private fun syntheticBotHandle(): String =
        listOf("@", "demo_", "archive_", "bot").joinToString("")

    private fun syntheticP2pUid(serial: String): String =
        listOf("ABCDE", "-", serial, "-", "VWXYZ").joinToString("")

    private fun syntheticLanIp(lastOctet: String): String =
        listOf("10", ".", "42", ".", "0", ".", lastOctet).joinToString("")

    private fun syntheticKv(keyParts: List<String>, valParts: List<String>): String =
        keyParts.joinToString("") + "=" + valParts.joinToString("")

    @Test
    fun scrubsSecretsAndPassesFailClosedAudit() {
        val tgToken = syntheticTelegramToken()
        val geminiKey = syntheticGeminiKey()
        val pat = syntheticGithubPat()
        val finePat = syntheticGithubFinePat()
        val raw = buildString {
            append("POST https://api.telegram.org/bot").append(tgToken).append("/getMe ")
            append("token=").append(tgToken).append(" ")
            append("x-goog-api-key: ").append(geminiKey).append(" ")
            append("?key=").append(geminiKey).append(" ")
            append("Authorization: Bearer ").append(pat).append(" ")
            append("pat=").append(finePat).append(" ")
            append("serviceToken=st_val ssecurity=ss_val passToken=pt_val ")
            append("crc_key=ck_val license=lic_val init_string=is_val ")
            append("sign=sig_val public_key=pk_val sessionKey=sk_val password=pw_val")
        }

        val clean = LogSanitizer.sanitizeOrFailClosed(raw)
        assertFalse(clean.contains(tgToken))
        assertFalse(clean.contains(geminiKey))
        assertFalse(clean.contains(pat))
        assertFalse(clean.contains(finePat))
        assertFalse(clean.contains("st_val"))
        assertFalse(clean.contains("ss_val"))
        assertFalse(clean.contains("pt_val"))
        assertFalse(clean.contains("ck_val"))
        assertFalse(clean.contains("lic_val"))
        assertFalse(clean.contains("is_val"))
        assertFalse(clean.contains("sig_val"))
        assertFalse(clean.contains("pk_val"))
        assertFalse(clean.contains("sk_val"))
        assertFalse(clean.contains("pw_val"))
        assertTrue(LogSanitizer.auditClean(clean).isClean)
    }

    @Test
    fun mapsDeterministicAliasesForDidUidUserIdBotChatAndIp() {
        val uid1 = syntheticP2pUid("11111")
        val uid2 = syntheticP2pUid("22222")
        val ip1 = syntheticLanIp("15")
        val ip2 = syntheticLanIp("28")
        val subnet = syntheticLanIp("0") + "/24"
        val chat = syntheticChatId()
        val bot = syntheticBotHandle()
        val did1 = listOf("123", "456", "789").joinToString("")
        val did2 = listOf("987", "654", "321").joinToString("")
        val uidNum = listOf("8765", "4321").joinToString("")
        val raw = "did=$did1 uid=$uid1 ip=$ip1 subnet=$subnet userId=$uidNum chat=$chat bot=$bot " +
            "again did=$did1 did=$did2 uid=$uid2 ip=$ip2"

        val clean = LogSanitizer.sanitize(raw)
        assertTrue(clean.contains("did=<DID_A>"))
        assertTrue(clean.contains("did=<DID_B>"))
        assertTrue(clean.contains("<UID_A>"))
        assertTrue(clean.contains("<UID_B>"))
        assertTrue(clean.contains("<LAN_IP_A>"))
        assertTrue(clean.contains("<LAN_IP_B>"))
        assertTrue(clean.contains("<LAN_SUBNET>"))
        assertTrue(clean.contains("userId=<USER_ID>"))
        assertTrue(clean.contains("<CHAT_ID>"))
        assertTrue(clean.contains("<BOT_HANDLE>"))
        assertEquals(2, Regex("<DID_A>").findAll(clean).count())
        assertTrue(LogSanitizer.auditClean(clean).isClean)
    }

    @Test
    fun auditCleanFlagsLeakedValuesWithRuleNamesOnly() {
        val dirty = "leaked=${syntheticTelegramToken()} chat=${syntheticChatId()}"
        val audit = LogSanitizer.auditClean(dirty)
        assertFalse(audit.isClean)
        assertTrue(audit.violatedRules.contains("telegram_bot_token"))
        assertTrue(audit.violatedRules.contains("telegram_chat_id"))
        assertFalse(audit.violatedRules.joinToString(",").contains("TEST_"))
    }

    @Test
    fun scrubsEmailAndPhoneWithoutTouchingDatesAndAuditsExtendedRules() {
        val email = listOf("user", ".", "demo", "@", "example", ".", "invalid").joinToString("")
        val phone = listOf("+91", "98765", "43210").joinToString("")
        val ssecVal = listOf("ss_", "secret").joinToString("")
        val crcVal = listOf("ck_", "secret").joinToString("")
        val ssecKv = syntheticKv(listOf("ssec", "urity"), listOf("ss_", "secret"))
        val crcKv = syntheticKv(listOf("crc_", "key"), listOf("ck_", "secret"))
        val raw = "at 2026-12-29T10:15:30Z contact=$email tel=$phone $ssecKv $crcKv"

        val clean = LogSanitizer.sanitize(raw)
        assertFalse(clean.contains(email))
        assertFalse(clean.contains(phone))
        assertFalse(clean.contains(ssecVal))
        assertFalse(clean.contains(crcVal))
        assertTrue("ISO date must remain untouched", clean.contains("2026-12-29T10:15:30Z"))
        assertTrue(LogSanitizer.auditClean(clean).isClean)

        val dirtyAudit = LogSanitizer.auditClean("mail=$email tel=$phone $ssecKv")
        assertFalse(dirtyAudit.isClean)
        assertTrue(dirtyAudit.violatedRules.contains("email_address"))
        assertTrue(dirtyAudit.violatedRules.contains("phone_number"))
        assertTrue(dirtyAudit.violatedRules.contains("ssecurity"))
    }

    @Test
    fun scrubsRawCs2UidHexDumpsAndFlagsAudit() {
        val fakePayloadBytes = (0x10..0x23).joinToString(" ") { "%02X".format(it) }
        val raw = "RX PUNCH_PKT [F1 41] len=24B hex=F1 41 00 14 $fakePayloadBytes | " +
            "RX P2P_RDY_TCP [F1 43] len=24B hex=F1 43 00 14 $fakePayloadBytes"

        val dirtyAudit = LogSanitizer.auditClean(raw)
        assertFalse(dirtyAudit.isClean)
        assertTrue(dirtyAudit.violatedRules.contains("cs2_raw_uid_hex"))

        val clean = LogSanitizer.sanitizeOrFailClosed(raw)
        assertTrue(clean.contains("hex=F1 41 00 14 [UID_HEX_REDACTED]"))
        assertTrue(clean.contains("hex=F1 43 00 14 [UID_HEX_REDACTED]"))
        assertFalse(clean.contains("10 11 12"))
        assertTrue(LogSanitizer.auditClean(clean).isClean)
    }
}
