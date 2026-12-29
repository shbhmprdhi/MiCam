package com.example.core.telegram

import android.net.Network
import com.example.core.network.PinnedOkHttpFactory
import com.example.core.protocol.ConnectionTraceLog
import com.example.core.protocol.TraceTag
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class TelegramApiException(
    val httpCode: Int,
    val errorCode: Int,
    val retryAfterSec: Int?,
    val safeDescription: String
) : IOException(TelegramRedactor.sanitize("Telegram API error (http=$httpCode, code=$errorCode): $safeDescription")) {
    val isAuthError: Boolean get() = httpCode == 401 || httpCode == 403 || errorCode == 401 || errorCode == 403
    val isRateLimited: Boolean get() = httpCode == 429 || errorCode == 429
}

/**
 * Pure HTTPS Telegram Bot API client pinned to the validated upstream `Network`
 * via [PinnedOkHttpFactory.buildUpstreamClient].
 *
 * Security invariants:
 * - Strictly `https://api.telegram.org/bot...` — NO MTProto, NO phone/OTP, NO `api_id`/`api_hash`.
 * - ZERO `HttpLoggingInterceptor` or request URL logging.
 * - Every exception, log line, and error string passes through [TelegramRedactor.sanitize].
 * - Single-lane pacing and HTTP 429 backoff enforced via [TelegramRateLimiter].
 */
class TelegramBotApiClient(
    private val upstreamNetworkProvider: () -> Network?,
    val rateLimiter: TelegramRateLimiter = TelegramRateLimiter()
) {
    private val baseHost = "https://api.telegram.org"

    private val sentCounter = AtomicLong(0L)
    private val recvCounter = AtomicLong(0L)
    @Volatile var lastHttpCode: Int = 0
    @Volatile var lastPingMs: Long = 0L
    @Volatile var lastOkEpochMs: Long = 0L
    @Volatile var lastErrorSafe: String? = null

    private var cachedNetwork: Network? = null
    private var cachedClient: OkHttpClient? = null

    val requestsSent: Long get() = sentCounter.get()
    val responsesReceived: Long get() = recvCounter.get()

    private fun clientForUpstream(): OkHttpClient {
        val net = upstreamNetworkProvider()
        val existing = cachedClient
        if (existing != null && cachedNetwork == net) return existing
        val built = PinnedOkHttpFactory.buildUpstreamClient(net)
            .newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(180, TimeUnit.SECONDS)
            .build()
        cachedNetwork = net
        cachedClient = built
        return built
    }

    private suspend fun executeJson(
        token: String,
        method: String,
        buildRequest: (String) -> Request,
        applyPacing: Boolean = true,
        maxRetries: Int = 2
    ): Pair<JSONObject, Long> = withContext(Dispatchers.IO) {
        val trimmedToken = token.trim()
        require(TelegramRedactor.isValidTokenFormat(trimmedToken)) {
            "Invalid Bot API token format."
        }
        val url = "$baseHost/bot$trimmedToken/$method"
        var attempt = 0
        while (true) {
            if (applyPacing) {
                rateLimiter.acquireSlot()
            }
            val startMs = System.currentTimeMillis()
            sentCounter.incrementAndGet()
            try {
                val req = buildRequest(url)
                clientForUpstream().newCall(req).execute().use { resp ->
                    val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                    lastHttpCode = resp.code
                    recvCounter.incrementAndGet()
                    val bodyStr = resp.body?.string().orEmpty()
                    val json = runCatching { JSONObject(bodyStr) }.getOrElse { JSONObject() }
                    val ok = json.optBoolean("ok", resp.isSuccessful)
                    if (resp.isSuccessful && ok) {
                        lastPingMs = elapsed
                        lastOkEpochMs = System.currentTimeMillis()
                        lastErrorSafe = null
                        return@withContext json to elapsed
                    }
                    val errCode = json.optInt("error_code", resp.code)
                    val desc = TelegramRedactor.sanitize(
                        json.optString("description").ifBlank { "HTTP ${resp.code}" }
                    )
                    val retryAfter = json.optJSONObject("parameters")?.optInt("retry_after", 0)?.takeIf { it > 0 }
                    val apiEx = TelegramApiException(resp.code, errCode, retryAfter, desc)
                    lastErrorSafe = apiEx.safeDescription

                    if (apiEx.isRateLimited && attempt < maxRetries) {
                        val waitSec = retryAfter ?: 5
                        ConnectionTraceLog.append(
                            TraceTag.TG,
                            com.example.core.protocol.TraceLevel.WARN,
                            "$method hit HTTP 429; sleeping ${waitSec + TelegramRateLimiter.RETRY_AFTER_MARGIN_SEC}s"
                        )
                        rateLimiter.onRateLimited429(waitSec)
                        attempt++
                        continue
                    }
                    throw apiEx
                }
            } catch (e: TelegramApiException) {
                throw e
            } catch (t: Throwable) {
                val safeMsg = TelegramRedactor.sanitize(t.message ?: t.javaClass.simpleName)
                lastErrorSafe = safeMsg
                throw IOException("Telegram $method failed: $safeMsg")
            }
        }
        throw IOException("Telegram $method retries exhausted")
    }

    suspend fun getMe(token: String): Pair<BotIdentity, Long> {
        val (json, ms) = executeJson(
            token = token,
            method = "getMe",
            buildRequest = { url -> Request.Builder().url(url).get().build() },
            applyPacing = false
        )
        val r = json.getJSONObject("result")
        val id = r.getLong("id")
        val username = r.optString("username").orEmpty()
        val firstName = r.optString("first_name").orEmpty()
        ConnectionTraceLog.append(
            TraceTag.TG,
            com.example.core.protocol.TraceLevel.OK,
            "getMe OK @${username.ifBlank { "bot" }} (${ms}ms)"
        )
        return BotIdentity(id, username, firstName) to ms
    }

    suspend fun getUpdates(token: String): List<DetectedGroupCandidate> {
        val (json, _) = executeJson(
            token = token,
            method = "getUpdates",
            buildRequest = { url ->
                val body = FormBody.Builder()
                    .add("limit", "50")
                    .add("timeout", "0")
                    .build()
                Request.Builder().url(url).post(body).build()
            },
            applyPacing = false
        )
        val arr = json.optJSONArray("result") ?: return emptyList()
        val seen = linkedMapOf<String, DetectedGroupCandidate>()
        for (i in 0 until arr.length()) {
            val upd = arr.optJSONObject(i) ?: continue
            val chat = upd.optJSONObject("message")?.optJSONObject("chat")
                ?: upd.optJSONObject("my_chat_member")?.optJSONObject("chat")
                ?: upd.optJSONObject("channel_post")?.optJSONObject("chat")
                ?: continue
            val type = chat.optString("type")
            if (type != "supergroup" && type != "group") continue
            val idStr = chat.optLong("id").toString()
            seen[idStr] = DetectedGroupCandidate(
                chatId = idStr,
                title = chat.optString("title").ifBlank { "Group" },
                type = type,
                isForum = chat.optBoolean("is_forum", false),
                username = chat.optString("username").takeIf { it.isNotBlank() }
            )
        }
        return seen.values.toList()
    }

    suspend fun auditGroup(token: String, chatId: String, botId: Long): ChatSecurityAudit {
        val (chatJson, _) = executeJson(
            token = token,
            method = "getChat",
            buildRequest = { url ->
                val body = FormBody.Builder().add("chat_id", chatId.trim()).build()
                Request.Builder().url(url).post(body).build()
            },
            applyPacing = false
        )
        val chatObj = chatJson.getJSONObject("result")
        val type = chatObj.optString("type")
        val title = chatObj.optString("title").ifBlank { "Private Group" }
        val isForum = chatObj.optBoolean("is_forum", false)
        val username = chatObj.optString("username").takeIf { it.isNotBlank() }
        val pinnedObj = chatObj.optJSONObject("pinned_message")
        val pinnedText = pinnedObj?.optString("text")?.takeIf { it.isNotBlank() }
        val pinnedMsgId = pinnedObj?.optLong("message_id", 0L) ?: 0L

        val (memberJson, _) = executeJson(
            token = token,
            method = "getChatMember",
            buildRequest = { url ->
                val body = FormBody.Builder()
                    .add("chat_id", chatId.trim())
                    .add("user_id", botId.toString())
                    .build()
                Request.Builder().url(url).post(body).build()
            },
            applyPacing = false
        )
        val memberObj = memberJson.getJSONObject("result")
        val status = memberObj.optString("status")
        val canManageTopics = memberObj.optBoolean("can_manage_topics", false)
        val canDeleteMessages = memberObj.optBoolean("can_delete_messages", false)
        val canPinMessages = memberObj.optBoolean("can_pin_messages", false)

        val validation = TelegramPayloadBuilder.validateTargetChat(
            ChatAuditInput(
                chatId = chatId.trim(),
                type = type,
                isForum = isForum,
                username = username,
                botStatus = status,
                canManageTopics = canManageTopics,
                canDeleteMessages = canDeleteMessages,
                canPinMessages = canPinMessages
            )
        )
        ConnectionTraceLog.append(
            TraceTag.TG,
            if (validation.passed) com.example.core.protocol.TraceLevel.OK else com.example.core.protocol.TraceLevel.WARN,
            "Audit chat=${TelegramRedactor.maskChatId(chatId)} passed=${validation.passed} forum=$isForum private=${validation.isPrivateNoUsername}"
        )
        return ChatSecurityAudit(
            chatId = chatId.trim(),
            title = title,
            type = type,
            isForum = isForum,
            isPrivateNoUsername = validation.isPrivateNoUsername,
            botStatus = status,
            canManageTopics = canManageTopics,
            canDeleteMessages = canDeleteMessages,
            canPinMessages = canPinMessages,
            passed = validation.passed,
            failures = validation.failures,
            pinnedMessageText = pinnedText,
            pinnedMessageId = pinnedMsgId
        )
    }

    suspend fun createForumTopic(
        token: String,
        chatId: String,
        name: String,
        iconColor: Int
    ): Long {
        val (json, _) = executeJson(
            token = token,
            method = "createForumTopic",
            buildRequest = { url ->
                val body = FormBody.Builder()
                    .add("chat_id", chatId.trim())
                    .add("name", name.take(128))
                    .add("icon_color", iconColor.toString())
                    .build()
                Request.Builder().url(url).post(body).build()
            }
        )
        val threadId = json.getJSONObject("result").getLong("message_thread_id")
        ConnectionTraceLog.append(
            TraceTag.TG,
            com.example.core.protocol.TraceLevel.OK,
            "Created topic '$name' threadId=$threadId in ${TelegramRedactor.maskChatId(chatId)}"
        )
        return threadId
    }

    /**
     * Sends a plain-text message (NO `parse_mode` to prevent Markdown/HTML escaping errors).
     */
    suspend fun sendMessage(
        token: String,
        chatId: String,
        text: String,
        threadId: Long? = null,
        disableNotification: Boolean = true,
        protectContent: Boolean = true
    ): Long {
        val (json, _) = executeJson(
            token = token,
            method = "sendMessage",
            buildRequest = { url ->
                val form = FormBody.Builder()
                    .add("chat_id", chatId.trim())
                    .add("text", rateLimiter.clampCaption(text))
                    .add("disable_notification", disableNotification.toString())
                    .add("protect_content", protectContent.toString())
                if (threadId != null && threadId > 1L) {
                    form.add("message_thread_id", threadId.toString())
                }
                Request.Builder().url(url).post(form.build()).build()
            }
        )
        return json.getJSONObject("result").getLong("message_id")
    }

    /**
     * Edits a plain-text message in place (NO `parse_mode`).
     */
    suspend fun editMessageText(
        token: String,
        chatId: String,
        messageId: Long,
        text: String
    ): Boolean {
        val (json, _) = executeJson(
            token = token,
            method = "editMessageText",
            buildRequest = { url ->
                val form = FormBody.Builder()
                    .add("chat_id", chatId.trim())
                    .add("message_id", messageId.toString())
                    .add("text", rateLimiter.clampCaption(text))
                Request.Builder().url(url).post(form.build()).build()
            }
        )
        return json.optBoolean("ok", false)
    }

    suspend fun pinChatMessage(
        token: String,
        chatId: String,
        messageId: Long,
        disableNotification: Boolean = true
    ): Boolean {
        val (json, _) = executeJson(
            token = token,
            method = "pinChatMessage",
            buildRequest = { url ->
                val form = FormBody.Builder()
                    .add("chat_id", chatId.trim())
                    .add("message_id", messageId.toString())
                    .add("disable_notification", disableNotification.toString())
                Request.Builder().url(url).post(form.build()).build()
            }
        )
        return json.optBoolean("ok", false)
    }

    /**
     * Uploads an MP4 clip into a dedicated camera topic via multipart `sendVideo`.
     * Hard guards:
     * - Blocks Topic `1` (`# General`).
     * - Rejects files > 48 MB.
     * - Omits `parse_mode` and `reply_to_message_id`.
     */
    suspend fun sendVideo(
        token: String,
        chatId: String,
        threadId: Long,
        videoFile: File,
        caption: String,
        durationSec: Int,
        width: Int,
        height: Int,
        protectContent: Boolean,
        thumbFile: File? = null
    ): Long {
        TelegramPayloadBuilder.assertAllowedVideoTopic(threadId)
        val size = videoFile.length()
        require(rateLimiter.validateUploadSize(size)) {
            "Clip size $size B exceeds safe Bot API limit (${TelegramRateLimiter.MAX_UPLOAD_BYTES} B)."
        }

        val (json, elapsed) = executeJson(
            token = token,
            method = "sendVideo",
            buildRequest = { url ->
                val mp = MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .addFormDataPart("chat_id", chatId.trim())
                    .addFormDataPart("message_thread_id", threadId.toString())
                    .addFormDataPart("supports_streaming", "true")
                    .addFormDataPart("duration", durationSec.coerceAtLeast(1).toString())
                    .addFormDataPart("width", width.coerceAtLeast(16).toString())
                    .addFormDataPart("height", height.coerceAtLeast(16).toString())
                    .addFormDataPart("caption", rateLimiter.clampCaption(caption))
                    .addFormDataPart("protect_content", protectContent.toString())
                    .addFormDataPart("disable_notification", "true")
                    .addFormDataPart(
                        "video",
                        videoFile.name,
                        videoFile.asRequestBody("video/mp4".toMediaType())
                    )
                if (thumbFile != null && thumbFile.exists() && thumbFile.length() in 1..200_000L) {
                    mp.addFormDataPart("thumbnail", "attach://thumb")
                    mp.addFormDataPart(
                        "thumb",
                        thumbFile.name,
                        thumbFile.asRequestBody("image/jpeg".toMediaType())
                    )
                }
                Request.Builder().url(url).post(mp.build()).build()
            }
        )
        val msgId = json.getJSONObject("result").getLong("message_id")
        ConnectionTraceLog.append(
            TraceTag.TG,
            com.example.core.protocol.TraceLevel.OK,
            "sendVideo OK msg=$msgId topic=$threadId size=${size / 1024}KB (${elapsed}ms)"
        )
        return msgId
    }
}
