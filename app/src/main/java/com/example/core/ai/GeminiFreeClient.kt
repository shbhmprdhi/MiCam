package com.example.core.ai

import android.net.Network
import android.util.Base64
import com.example.core.network.PinnedOkHttpFactory
import com.example.core.protocol.ConnectionTraceLog
import com.example.core.protocol.TraceTag
import com.example.feature.surveillance.GeminiModels
import com.example.feature.surveillance.SurveillanceRedactor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

class GeminiApiException(
    val httpCode: Int,
    val safeMessage: String
) : IOException(SurveillanceRedactor.sanitize("Gemini HTTP $httpCode: $safeMessage")) {
    val isRateLimited: Boolean get() = httpCode == 429
    val isAuthError: Boolean get() = httpCode == 400 || httpCode == 401 || httpCode == 403
}

data class GeminiAutoTagResult(
    val subject: String,
    val action: String,
    val suspicious: Boolean,
    val tags: List<String>,
    val note: String
)

data class GeminiQaResult(
    val answerText: String,
    val citedEventIds: List<String>,
    val apiCallsMade: Int
)

/**
 * Direct HTTPS Free-Tier Gemini REST client (`core.ai`).
 *
 * Security & SoftAP rules:
 * - Pins OkHttpClient to validated upstream internet `Network` (never `bindProcessToNetwork()`).
 * - Sends user-entered key exclusively via `x-goog-api-key` header (never URL query parameter).
 * - Redacts every log line and thrown error via [SurveillanceRedactor.sanitize].
 * - Zero automatic retries on HTTP `429`.
 */
class GeminiFreeClient(
    private val upstreamNetworkProvider: () -> Network?
) {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private var cachedNetwork: Network? = null
    private var cachedClient: OkHttpClient? = null

    private fun clientForUpstream(): OkHttpClient {
        com.example.core.data.BootGate.auditGeminiLoad()
        val net = upstreamNetworkProvider()
        val existing = cachedClient
        if (existing != null && cachedNetwork == net) return existing
        val built = PinnedOkHttpFactory.buildUpstreamClient(net)
            .newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
        cachedNetwork = net
        cachedClient = built
        return built
    }

    private fun buildEndpoint(model: String, action: String): String {
        val safeModel = model.trim().ifBlank { GeminiModels.DEFAULT_MODEL }
        return "$BASE_URL/models/$safeModel:$action"
    }

    private fun executePost(
        apiKey: String,
        model: String,
        action: String,
        payload: JSONObject
    ): JSONObject {
        val trimmedKey = apiKey.trim()
        require(SurveillanceRedactor.isPlausibleApiKey(trimmedKey)) {
            "Enter a valid Google AI Studio API key first."
        }
        val url = buildEndpoint(model, action)
        val req = Request.Builder()
            .url(url)
            .addHeader("x-goog-api-key", trimmedKey)
            .addHeader("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()
        val startMs = System.currentTimeMillis()
        return clientForUpstream().newCall(req).execute().use { resp ->
            val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            val bodyStr = resp.body?.string().orEmpty()
            val json = runCatching { JSONObject(bodyStr) }.getOrElse { JSONObject() }
            if (!resp.isSuccessful) {
                val errMsg = SurveillanceRedactor.sanitize(
                    json.optJSONObject("error")?.optString("message").orEmpty().ifBlank { "HTTP ${resp.code}" }
                )
                ConnectionTraceLog.warn(
                    TraceTag.AI,
                    "$action [$model] failed HTTP ${resp.code} (${elapsed}ms): $errMsg"
                )
                throw GeminiApiException(resp.code, errMsg)
            }
            ConnectionTraceLog.ok(TraceTag.AI, "$action [$model] OK (${elapsed}ms)")
            json
        }
    }

    private fun maybeAttachMinimalThinking(payload: JSONObject, model: String) {
        if (GeminiModels.optionFor(model).supportsMinimalThinking) {
            val genCfg = payload.optJSONObject("generationConfig") ?: JSONObject().also {
                payload.put("generationConfig", it)
            }
            genCfg.put("thinkingConfig", JSONObject().put("thinkingLevel", "MINIMAL"))
        }
    }

    /**
     * Lightweight API key check using `countTokens` (consumes minimal/zero generation output tokens).
     */
    suspend fun testKey(apiKey: String, model: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = JSONObject().put(
                "contents",
                JSONArray().put(
                    JSONObject().put("parts", JSONArray().put(JSONObject().put("text", "ping")))
                )
            )
            val resp = executePost(apiKey, model, "countTokens", payload)
            val tokens = resp.optInt("totalTokens", 1)
            "Key verified on $model ($tokens token ping)"
        }.recoverCatching { err ->
            if (err is GeminiApiException) throw err
            throw IOException(SurveillanceRedactor.sanitize(err.message ?: err.javaClass.simpleName))
        }
    }

    /**
     * Feature A: Auto Event Tagger — sends 1 unmarked `640x360` JPEG with strict JSON schema output.
     */
    suspend fun tagEventSnapshot(
        apiKey: String,
        model: String,
        snapshotFile: File,
        cameraName: String,
        detectedLabel: String,
        zoneName: String
    ): Result<GeminiAutoTagResult> = withContext(Dispatchers.IO) {
        runCatching {
            require(snapshotFile.exists() && snapshotFile.length() in 1..2_500_000L) {
                "Snapshot unavailable or too large."
            }
            val b64 = Base64.encodeToString(snapshotFile.readBytes(), Base64.NO_WRAP)
            val prompt = """
                Analyze this home security camera snapshot from "$cameraName" (zone: "$zoneName", local detector saw: "$detectedLabel").
                Return strict JSON with keys:
                - "subject": short label (e.g. "delivery person", "resident", "stray dog", "car")
                - "action": brief action (max 6 words)
                - "suspicious": boolean (true only for unusual/trespassing/loitering/tampering behavior)
                - "tags": array of up to 4 short lowercase tags
                - "note": one calm, factual sentence (max 20 words)
            """.trimIndent()

            val parts = JSONArray()
                .put(JSONObject().put("text", prompt))
                .put(
                    JSONObject().put(
                        "inline_data",
                        JSONObject()
                            .put("mime_type", "image/jpeg")
                            .put("data", b64)
                    )
                )

            val payload = JSONObject()
                .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
                .put(
                    "generationConfig",
                    JSONObject()
                        .put("response_mime_type", "application/json")
                        .put("max_output_tokens", 180)
                        .put("temperature", 0.2)
                )
            maybeAttachMinimalThinking(payload, model)

            val json = executePost(apiKey, model, "generateContent", payload)
            val rawText = extractFirstText(json)
            val parsed = JSONObject(rawText)
            val tagsArr = parsed.optJSONArray("tags")
            val tags = buildList {
                if (tagsArr != null) {
                    for (i in 0 until tagsArr.length()) {
                        tagsArr.optString(i).takeIf { it.isNotBlank() }?.let { add(it) }
                    }
                }
            }
            GeminiAutoTagResult(
                subject = parsed.optString("subject").ifBlank { detectedLabel },
                action = parsed.optString("action").ifBlank { "Observed in frame" },
                suspicious = parsed.optBoolean("suspicious", false),
                tags = tags.take(4),
                note = parsed.optString("note").ifBlank { "Observed $detectedLabel in $zoneName." }
            )
        }
    }

    /**
     * Features B & C: Hourly / Daily / Custom Timebound summary from structured event log + thumbnails.
     */
    suspend fun generateSummary(
        apiKey: String,
        model: String,
        scopeTitle: String,
        structuredEventLog: String,
        thumbnailFiles: List<File>,
        maxThumbnails: Int = 4
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val parts = JSONArray().put(
                JSONObject().put(
                    "text",
                    """
                    You are summarizing home security camera events for "$scopeTitle" (timestamps are IST).
                    Write a concise, factual summary (3–6 bullet points max) highlighting notable people, pets, vehicles, cross-camera movement, and any SD recording gaps.
                    Include exact HH:mm IST timestamps so the user can tap back to footage. Do not invent events not in the log.

                    EVENT LOG:
                    $structuredEventLog
                    """.trimIndent()
                )
            )
            thumbnailFiles
                .filter { it.exists() && it.length() in 1..1_500_000L }
                .take(maxThumbnails.coerceIn(0, 8))
                .forEach { file ->
                    val b64 = Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
                    parts.put(
                        JSONObject().put(
                            "inline_data",
                            JSONObject()
                                .put("mime_type", "image/jpeg")
                                .put("data", b64)
                        )
                    )
                }

            val payload = JSONObject()
                .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
                .put(
                    "generationConfig",
                    JSONObject()
                        .put("max_output_tokens", 420)
                        .put("temperature", 0.3)
                )
            maybeAttachMinimalThinking(payload, model)

            val json = executePost(apiKey, model, "generateContent", payload)
            extractFirstText(json).ifBlank { "No notable narrative returned." }
        }
    }

    /**
     * Feature D: Natural-Language Q&A with safe local read-only Function Calling:
     * - `query_events(camera, date, start_hhmm, end_hhmm, labels[], keywords[])`
     * - `fetch_snapshots(event_ids[])` (hard-capped at 8 images)
     *
     * Preserves the exact unmodified model `content` object (including any `thoughtSignature`)
     * across multi-turn tool calls as required by Gemini 3.x REST APIs.
     */
    suspend fun runQaWithFunctionCalling(
        apiKey: String,
        model: String,
        userQuestion: String,
        localRedFlagsText: String,
        onQueryEvents: suspend (args: JSONObject) -> JSONObject,
        onFetchSnapshots: suspend (eventIds: List<String>) -> Pair<JSONObject, List<File>>
    ): Result<GeminiQaResult> = withContext(Dispatchers.IO) {
        runCatching {
            val citedIds = linkedSetOf<String>()
            var calls = 0

            val sysText = """
                You are MiCam's local home surveillance Q&A assistant. All timestamps are IST (Asia/Kolkata).
                Use the read-only tools `query_events` and `fetch_snapshots` (max 8 images) to inspect real local recordings before answering.
                Never fabricate events. Cite event times clearly as HH:mm IST.
                Deterministic local red flags already found:
                ${localRedFlagsText.ifBlank { "None in the last 24h." }}
            """.trimIndent()

            val tools = buildQaToolsDeclaration()
            val contents = JSONArray().put(
                JSONObject()
                    .put("role", "user")
                    .put("parts", JSONArray().put(JSONObject().put("text", userQuestion)))
            )

            // Up to 3 tool round-trips so Free-Tier RPD stays strictly bounded
            repeat(3) {
                val payload = JSONObject()
                    .put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", sysText))))
                    .put("tools", tools)
                    .put("contents", contents)
                    .put("generationConfig", JSONObject().put("max_output_tokens", 500).put("temperature", 0.25))
                maybeAttachMinimalThinking(payload, model)

                val resp = executePost(apiKey, model, "generateContent", payload)
                calls++

                val candidateContent = resp.optJSONArray("candidates")
                    ?.optJSONObject(0)
                    ?.optJSONObject("content")
                    ?: return@runCatching GeminiQaResult(
                        answerText = "No response content returned.",
                        citedEventIds = citedIds.toList(),
                        apiCallsMade = calls
                    )

                // Preserve unmodified model content (including any thoughtSignature fields)
                contents.put(candidateContent)

                val parts = candidateContent.optJSONArray("parts") ?: JSONArray()
                val fnCalls = mutableListOf<JSONObject>()
                for (i in 0 until parts.length()) {
                    val p = parts.optJSONObject(i) ?: continue
                    val fc = p.optJSONObject("functionCall")
                    if (fc != null) fnCalls += fc
                }

                if (fnCalls.isEmpty()) {
                    val text = extractPartsText(parts).ifBlank { "Done checking local events." }
                    return@runCatching GeminiQaResult(
                        answerText = text,
                        citedEventIds = citedIds.toList(),
                        apiCallsMade = calls
                    )
                }

                val responseParts = JSONArray()
                for (fc in fnCalls) {
                    val name = fc.optString("name")
                    val args = fc.optJSONObject("args") ?: JSONObject()
                    when (name) {
                        "query_events" -> {
                            val resultJson = onQueryEvents(args)
                            val evArr = resultJson.optJSONArray("events")
                            if (evArr != null) {
                                for (j in 0 until evArr.length()) {
                                    evArr.optJSONObject(j)?.optString("id")
                                        ?.takeIf { it.isNotBlank() }
                                        ?.let { citedIds.add(it) }
                                }
                            }
                            responseParts.put(
                                JSONObject().put(
                                    "functionResponse",
                                    JSONObject()
                                        .put("name", name)
                                        .put("response", resultJson)
                                )
                            )
                        }
                        "fetch_snapshots" -> {
                            val idsArr = args.optJSONArray("event_ids") ?: JSONArray()
                            val requestedIds = buildList {
                                for (j in 0 until idsArr.length()) {
                                    idsArr.optString(j).takeIf { it.isNotBlank() }?.let { add(it) }
                                }
                            }.take(8)
                            citedIds.addAll(requestedIds)
                            val (metaJson, files) = onFetchSnapshots(requestedIds)
                            responseParts.put(
                                JSONObject().put(
                                    "functionResponse",
                                    JSONObject()
                                        .put("name", name)
                                        .put("response", metaJson)
                                )
                            )
                            files.filter { it.exists() && it.length() in 1..1_500_000L }
                                .take(8)
                                .forEach { f ->
                                    val b64 = Base64.encodeToString(f.readBytes(), Base64.NO_WRAP)
                                    responseParts.put(
                                        JSONObject().put(
                                            "inline_data",
                                            JSONObject()
                                                .put("mime_type", "image/jpeg")
                                                .put("data", b64)
                                        )
                                    )
                                }
                        }
                        else -> {
                            responseParts.put(
                                JSONObject().put(
                                    "functionResponse",
                                    JSONObject()
                                        .put("name", name)
                                        .put("response", JSONObject().put("error", "Unknown read-only tool"))
                                )
                            )
                        }
                    }
                }
                contents.put(JSONObject().put("role", "user").put("parts", responseParts))
            }

            GeminiQaResult(
                answerText = "Reached tool turn limit — try narrowing the time window or camera filter.",
                citedEventIds = citedIds.toList(),
                apiCallsMade = calls
            )
        }
    }

    /**
     * Optional video inspection: sends a single local RDT 1 MP4 strictly `< 20 MB` via `inline_data`
     * (`video/mp4`) and returns factual `MM:SS` observations.
     */
    suspend fun inspectVideoClip(
        apiKey: String,
        model: String,
        mp4File: File,
        cameraName: String,
        question: String = "List notable activity with exact MM:SS timestamps, noting anything unusual."
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            require(mp4File.exists() && mp4File.length() > 1024L) { "MP4 clip unavailable." }
            require(mp4File.length() < MAX_INLINE_VIDEO_BYTES) {
                "Clip exceeds 20 MB inline Free-Tier limit (${mp4File.length() / (1024 * 1024)} MB)."
            }
            val b64 = Base64.encodeToString(mp4File.readBytes(), Base64.NO_WRAP)
            val parts = JSONArray()
                .put(JSONObject().put("text", "Security clip from $cameraName. $question Keep response concise."))
                .put(
                    JSONObject().put(
                        "inline_data",
                        JSONObject()
                            .put("mime_type", "video/mp4")
                            .put("data", b64)
                    )
                )
            val payload = JSONObject()
                .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
                .put("generationConfig", JSONObject().put("max_output_tokens", 420).put("temperature", 0.25))
            maybeAttachMinimalThinking(payload, model)

            val json = executePost(apiKey, model, "generateContent", payload)
            extractFirstText(json).ifBlank { "No video observations returned." }
        }
    }

    private fun buildQaToolsDeclaration(): JSONArray {
        val queryEvents = JSONObject()
            .put("name", "query_events")
            .put("description", "Queries local on-device surveillance events stored in Room. Read-only.")
            .put(
                "parameters",
                JSONObject()
                    .put("type", "OBJECT")
                    .put(
                        "properties",
                        JSONObject()
                            .put("camera", JSONObject().put("type", "STRING").put("description", "both, groundfloor, or mainfloor"))
                            .put("date", JSONObject().put("type", "STRING").put("description", "YYYY-MM-DD in IST"))
                            .put("start_hhmm", JSONObject().put("type", "STRING").put("description", "HH:mm IST start"))
                            .put("end_hhmm", JSONObject().put("type", "STRING").put("description", "HH:mm IST end"))
                            .put("labels", JSONObject().put("type", "ARRAY").put("items", JSONObject().put("type", "STRING")))
                            .put("keywords", JSONObject().put("type", "ARRAY").put("items", JSONObject().put("type", "STRING")))
                    )
            )
        val fetchSnapshots = JSONObject()
            .put("name", "fetch_snapshots")
            .put("description", "Fetches up to 8 unmarked 640x360 JPEG snapshots for specific event IDs. Read-only.")
            .put(
                "parameters",
                JSONObject()
                    .put("type", "OBJECT")
                    .put(
                        "properties",
                        JSONObject().put(
                            "event_ids",
                            JSONObject().put("type", "ARRAY").put("items", JSONObject().put("type", "STRING"))
                        )
                    )
                    .put("required", JSONArray().put("event_ids"))
            )
        return JSONArray().put(
            JSONObject().put(
                "functionDeclarations",
                JSONArray().put(queryEvents).put(fetchSnapshots)
            )
        )
    }

    private fun extractFirstText(response: JSONObject): String {
        val parts = response.optJSONArray("candidates")
            ?.optJSONObject(0)
            ?.optJSONObject("content")
            ?.optJSONArray("parts")
            ?: return ""
        return extractPartsText(parts)
    }

    private fun extractPartsText(parts: JSONArray): String = buildString {
        for (i in 0 until parts.length()) {
            val p = parts.optJSONObject(i) ?: continue
            val t = p.optString("text")
            if (t.isNotBlank()) {
                if (isNotEmpty()) append('\n')
                append(t.trim())
            }
        }
    }

    companion object {
        private const val BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
        const val MAX_INLINE_VIDEO_BYTES = 20L * 1024L * 1024L
    }
}
