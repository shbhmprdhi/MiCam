package com.example.core.telegram

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramPayloadBuilderTest {

    @Test
    fun formatsPlainTextCaptionWithin1024Limit() {
        val caption = TelegramPayloadBuilder.formatVideoCaption(
            cameraName = "Ground Floor",
            startEpochSec = 1_760_000_000L,
            endEpochSec = 1_760_000_060L,
            sizeBytes = 5_242_880L,
            sha256Hex = "abcdef0123456789abcdef012345",
            codecTag = "hevc"
        )
        assertTrue(caption.contains("Ground Floor"))
        assertTrue(caption.contains("IST"))
        assertTrue(caption.contains("5.00 MB"))
        assertTrue(caption.contains("abcdef012345"))
        assertTrue(caption.length <= 1_024)
    }

    @Test
    fun roundTripsRecoveryManifestJson() {
        val sampleChat = listOf("-10", "0", "1234567890").joinToString("")
        val manifest = VaultRecoveryManifest(
            chatId = sampleChat,
            topicGroundFloorId = 42L,
            topicMainFloorId = 43L,
            pinnedStatusMsgId = 99L,
            protectContent = true,
            updatedAtEpochSec = 1_760_000_000L
        )
        val wrapped = "Status Card\n\nMiCamManifest:\n${TelegramPayloadBuilder.buildRecoveryManifestJson(manifest)}"
        val decoded = TelegramPayloadBuilder.parseRecoveryManifestJson(wrapped)
        assertNotNull(decoded)
        assertEquals(manifest, decoded)
    }

    @Test
    fun validatesPrivateSupergroupForumAndAdminPerms() {
        val sampleChat = listOf("-10", "0", "1234567890").joinToString("")
        val good = TelegramPayloadBuilder.validateTargetChat(
            ChatAuditInput(
                chatId = sampleChat,
                type = "supergroup",
                isForum = true,
                username = null,
                botStatus = "administrator",
                canManageTopics = true,
                canDeleteMessages = true,
                canPinMessages = true
            )
        )
        assertTrue(good.passed)
        assertTrue(good.failures.isEmpty())

        val bad = TelegramPayloadBuilder.validateTargetChat(
            ChatAuditInput(
                chatId = sampleChat,
                type = "group",
                isForum = false,
                username = "public_vault",
                botStatus = "member",
                canManageTopics = false,
                canDeleteMessages = false,
                canPinMessages = false
            )
        )
        assertFalse(bad.passed)
        assertTrue(bad.failures.size >= 4)
    }

    @Test(expected = IllegalArgumentException::class)
    fun blocksVideoUploadsToGeneralTopic1() {
        TelegramPayloadBuilder.assertAllowedVideoTopic(1L)
    }

    @Test
    fun buildsValidTelegramDeepLinks() {
        val sampleChat = listOf("-10", "0", "1234567890").joinToString("")
        assertEquals(
            "https://t.me/c/1234567890/42",
            TelegramPayloadBuilder.buildTopicDeepLink(sampleChat, 42L)
        )
        assertEquals(
            "https://t.me/c/1234567890/42/999",
            TelegramPayloadBuilder.buildMessageDeepLink(sampleChat, 42L, 999L)
        )
    }

    @Test
    fun rendersInitialGeneralStatusCard_withoutDatePatternCrash() {
        val botHandle = listOf("@", "demo_", "vault_", "bot").joinToString("")
        val card = TelegramPayloadBuilder.buildStatusCardText(
            botUsername = botHandle,
            isConnected = true,
            uploadedCount = 0,
            pendingCount = 0,
            stagingUsedMb = 0f,
            stagingCapMb = 512,
            lastUploadedLabel = null,
            protectContent = true,
            updatedEpochSec = 1_760_000_000L
        )
        assertTrue(card.contains("MiCam Private Vault Status"))
        assertTrue(card.contains("State: Connected ($botHandle)"))
        assertTrue(card.contains("Content Protection: ON"))
        assertTrue(card.contains("IST"))
        assertTrue(card.length <= TelegramRateLimiter.MAX_CAPTION_LENGTH)
    }

    @Test
    fun rendersSmokeTestStatusEdit_withoutDatePatternCrash() {
        val edited = TelegramPayloadBuilder.buildStatusCardText(
            botUsername = "micam_vault_bot",
            isConnected = true,
            uploadedCount = 4,
            pendingCount = 1,
            stagingUsedMb = 42.5f,
            stagingCapMb = 512,
            lastUploadedLabel = "Smoke test OK",
            protectContent = true,
            updatedEpochSec = 1_760_000_300L
        )
        assertTrue(edited.contains("Uploaded: 4 | Queue: 1"))
        assertTrue(edited.contains("Latest: Smoke test OK"))
        assertTrue(edited.contains("42.5 / 512 MB"))
        assertTrue(edited.contains("IST"))
    }

    @Test
    fun rendersBackupLabelWithIstWindow() {
        val label = TelegramPayloadBuilder.formatBackupLabel(
            cameraName = "Ground Floor",
            startEpochSec = 1_760_000_000L,
            endEpochSec = 1_760_000_120L
        )
        assertTrue(label.startsWith("Ground Floor • "))
        assertTrue(label.contains("–"))
        assertTrue(label.endsWith(" IST"))
    }
}
