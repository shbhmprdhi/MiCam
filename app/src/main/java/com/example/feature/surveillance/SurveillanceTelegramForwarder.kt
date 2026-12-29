package com.example.feature.surveillance

import android.net.Network
import com.example.core.network.PinnedOkHttpFactory
import com.example.core.protocol.ConnectionTraceLog
import com.example.core.protocol.TraceTag
import com.example.core.telegram.TelegramRateLimiter
import com.example.core.telegram.TelegramRedactor
import com.example.core.telegram.TelegramVaultStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Optional alert forwarder reusing the existing encrypted Telegram Vault (`<BOT_HANDLE>`)
 * without modifying any file inside `core.telegram`. Paced strictly by a dedicated cooldown.
 */
class SurveillanceTelegramForwarder(
    private val vaultStore: TelegramVaultStore,
    private val upstreamNetworkProvider: () -> Network?,
    private val sharedRateLimiter: TelegramRateLimiter
) {
    private val lastAlertMs = AtomicLong(0L)

    suspend fun sendAlertIfConfigured(
        cameraId: String,
        caption: String,
        snapshotFile: File?
    ): Boolean = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (now - lastAlertMs.get() < MIN_ALERT_SPACING_MS) return@withContext false

        val prefs = vaultStore.currentPrefs()
        if (!prefs.survTelegramForward || !prefs.telegramVaultConnected) return@withContext false
        val token = prefs.telegramBotToken.trim()
        val chatId = prefs.telegramChatId.trim()
        if (!TelegramRedactor.isValidTokenFormat(token) || chatId.isBlank()) return@withContext false

        val threadId = when {
            cameraId.lowercase().contains("ground") && prefs.topicGroundFloorId > 1L -> prefs.topicGroundFloorId
            cameraId.lowercase().contains("main") && prefs.topicMainFloorId > 1L -> prefs.topicMainFloorId
            else -> prefs.topicGeneralId.takeIf { it > 1L }
        }

        lastAlertMs.set(now)
        runCatching {
            sharedRateLimiter.acquireSlot()
            val client = PinnedOkHttpFactory.buildUpstreamClient(upstreamNetworkProvider())
                .newBuilder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .build()

            val hasPhoto = snapshotFile != null && snapshotFile.exists() && snapshotFile.length() in 1..4_000_000L
            val method = if (hasPhoto) "sendPhoto" else "sendMessage"
            val url = "https://api.telegram.org/bot$token/$method"
            val safeCaption = sharedRateLimiter.clampCaption("🚨 $caption")

            val req = if (hasPhoto && snapshotFile != null) {
                val mp = MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .addFormDataPart("chat_id", chatId)
                    .addFormDataPart("caption", safeCaption)
                    .addFormDataPart("protect_content", prefs.telegramProtectContent.toString())
                    .addFormDataPart("photo", snapshotFile.name, snapshotFile.asRequestBody("image/jpeg".toMediaType()))
                if (threadId != null) {
                    mp.addFormDataPart("message_thread_id", threadId.toString())
                }
                Request.Builder().url(url).post(mp.build()).build()
            } else {
                val form = okhttp3.FormBody.Builder()
                    .add("chat_id", chatId)
                    .add("text", safeCaption)
                    .add("protect_content", prefs.telegramProtectContent.toString())
                if (threadId != null) {
                    form.add("message_thread_id", threadId.toString())
                }
                Request.Builder().url(url).post(form.build()).build()
            }

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    ConnectionTraceLog.warn(TraceTag.SURV, "Telegram alert forward HTTP ${resp.code}")
                    false
                } else {
                    ConnectionTraceLog.ok(TraceTag.SURV, "Forwarded alert to Telegram Vault ($method)")
                    true
                }
            }
        }.getOrElse { err ->
            val safe = TelegramRedactor.sanitize(err.message ?: err.javaClass.simpleName)
            ConnectionTraceLog.warn(TraceTag.SURV, "Telegram alert forward failed: $safe")
            false
        }
    }

    companion object {
        private const val MIN_ALERT_SPACING_MS = 30_000L
    }
}
