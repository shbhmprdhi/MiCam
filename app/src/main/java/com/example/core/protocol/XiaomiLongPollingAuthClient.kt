package com.example.core.protocol

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.browser.customtabs.CustomTabColorSchemeParams
import androidx.browser.customtabs.CustomTabsIntent
import com.example.core.network.NetworkMonitor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class LongPollingSession(
    val loginUrl: String,
    val qrUrl: String,
    val lpUrl: String,
    val qrImageBytes: ByteArray?,
    val timeoutSeconds: Int,
    val createdAtMs: Long = System.currentTimeMillis()
)

sealed class LongPollingAuthState {
    data object Idle : LongPollingAuthState()
    data object CreatingSession : LongPollingAuthState()
    data class WaitingForConfirmation(
        val session: LongPollingSession,
        val remainingSeconds: Int,
        val isCompleting: Boolean = false,
        val statusText: String = "Waiting for confirmation in Chrome…"
    ) : LongPollingAuthState()
    data class Authenticated(val authState: XiaomiAuthState.Authenticated) : LongPollingAuthState()
    data class Expired(val message: String) : LongPollingAuthState()
    data class Error(val message: String) : LongPollingAuthState()
}

/**
 * Pure Kotlin client for Xiaomi's official long-polling login flow (`longPolling/loginUrl`).
 * Enables native "Sign in with Google", Passkeys, and saved Chrome sessions via Chrome Custom Tabs
 * without hitting Google's `disallowed_useragent` WebView block.
 */
class XiaomiLongPollingAuthClient(
    private val networkMonitor: NetworkMonitor,
    private val xiaomiCloudAuthClient: XiaomiCloudAuthClient
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val lpCookies = LongPollCookieStore()

    @Volatile
    private var activePollCall: Call? = null

    private fun buildClient(readTimeoutSeconds: Long, callTimeoutSeconds: Long): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .cookieJar(lpCookies)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSeconds, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .callTimeout(callTimeoutSeconds, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)

        val upstream = networkMonitor.status.value.upstreamNetwork
        if (upstream != null) {
            builder.socketFactory(upstream.socketFactory)
            builder.dns(object : okhttp3.Dns {
                override fun lookup(hostname: String): List<java.net.InetAddress> {
                    return upstream.getAllByName(hostname).toList()
                }
            })
        }
        return builder.build()
    }

    /**
     * Step A: Create a Xiaomi long-polling login session for `sid=xiaomiio` (India `i2`).
     */
    suspend fun createSession(): Result<LongPollingSession> = withContext(Dispatchers.IO) {
        cancelActivePoll()
        lpCookies.clear()

        val client = buildClient(readTimeoutSeconds = 20, callTimeoutSeconds = 25)
        runCatching {
            val baseUrl = "${XiaomiCloudAuthClient.ACCOUNT_BASE}/longPolling/loginUrl".toHttpUrlOrNull()
                ?: throw IllegalStateException("Invalid Xiaomi longPolling URL.")
            val requestUrl = baseUrl.newBuilder()
                .addQueryParameter("_qrsize", "480")
                .addEncodedQueryParameter("qs", "%3Fsid%3Dxiaomiio%26_json%3Dtrue")
                .addQueryParameter("callback", "https://sts.api.io.mi.com/sts")
                .addQueryParameter("_hasLogo", "false")
                .addQueryParameter("sid", "xiaomiio")
                .addQueryParameter("serviceParam", "")
                .addQueryParameter("_locale", "en_IN")
                .addQueryParameter("_dc", System.currentTimeMillis().toString())
                .build()

            val req = Request.Builder()
                .url(requestUrl)
                .get()
                .header("User-Agent", BROWSER_USER_AGENT)
                .header("Accept", "application/json")
                .header("Accept-Language", ACCEPT_LANG)
                .build()

            val session = client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    ConnectionTraceLog.error(TraceTag.AUTH, "longPolling/loginUrl HTTP ${resp.code}")
                    throw IllegalStateException("Xiaomi login link failed (HTTP ${resp.code}).")
                }
                val raw = resp.body?.string().orEmpty()
                val obj = parseXiaomiJson(raw)
                val code = obj["code"]?.jsonPrimitive?.intOrNull ?: -1
                if (code != 0) {
                    val desc = obj["desc"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    ConnectionTraceLog.error(TraceTag.AUTH, "longPolling/loginUrl code=$code desc=$desc")
                    throw IllegalStateException("Xiaomi returned code $code${if (desc.isNotBlank()) ": $desc" else ""}.")
                }

                val loginUrlRaw = obj["loginUrl"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val lpUrlRaw = obj["lp"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val qrUrlRaw = obj["qr"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val timeoutSec = (obj["timeout"]?.jsonPrimitive?.intOrNull ?: DEFAULT_TIMEOUT_SEC)
                    .coerceIn(60, 600)

                val safeLoginUrl = XiaomiCloudAuthClient.resolveAllowedXiaomiUrl(loginUrlRaw)
                    ?: throw IllegalStateException("Blocked unexpected loginUrl host.")
                val safeLpUrl = XiaomiCloudAuthClient.resolveAllowedXiaomiUrl(lpUrlRaw)
                    ?: throw IllegalStateException("Blocked unexpected lp polling host.")
                val safeQrUrl = if (qrUrlRaw.isNotBlank()) {
                    XiaomiCloudAuthClient.resolveAllowedXiaomiUrl(qrUrlRaw).orEmpty()
                } else ""

                // Fetch QR image on the validated upstream so it works even while on camera SoftAP
                val qrBytes = if (safeQrUrl.isNotBlank()) {
                    runCatching { fetchQrBytes(client, safeQrUrl) }
                        .onFailure { ConnectionTraceLog.warn(TraceTag.AUTH, "QR image fetch failed: ${it.message}") }
                        .getOrNull()
                } else null

                val loginHost = safeLoginUrl.toHttpUrlOrNull()?.host ?: "?"
                val lpHost = safeLpUrl.toHttpUrlOrNull()?.host ?: "?"
                ConnectionTraceLog.ok(
                    TraceTag.AUTH,
                    "longPolling/loginUrl OK timeout=${timeoutSec}s loginHost=$loginHost lpHost=$lpHost qrBytes=${qrBytes?.size ?: 0}"
                )

                LongPollingSession(
                    loginUrl = safeLoginUrl,
                    qrUrl = safeQrUrl,
                    lpUrl = safeLpUrl,
                    qrImageBytes = qrBytes,
                    timeoutSeconds = timeoutSec
                )
            }
            session
        }
    }

    /**
     * Step B & C: Long-poll Xiaomi's `lp` URL until the user confirms in Chrome (or scans QR),
     * then exchange STS `location` for `serviceToken` and load `device_list`.
     */
    suspend fun awaitConfirmationAndAuthenticate(
        session: LongPollingSession,
        onCompleting: () -> Unit = {}
    ): LongPollingAuthState = withContext(Dispatchers.IO) {
        val safeLp = XiaomiCloudAuthClient.resolveAllowedXiaomiUrl(session.lpUrl)
            ?: return@withContext LongPollingAuthState.Error("Invalid polling URL host.")

        val deadlineMs = session.createdAtMs + session.timeoutSeconds * 1000L
        var attempt = 0

        while (System.currentTimeMillis() < deadlineMs) {
            attempt++
            val remainingSec = ((deadlineMs - System.currentTimeMillis()) / 1000L).coerceAtLeast(10L)
            val perCallTimeoutSec = remainingSec.coerceAtMost(150L) + 15L
            val client = buildClient(
                readTimeoutSeconds = perCallTimeoutSec,
                callTimeoutSeconds = perCallTimeoutSec + 10L
            )

            val req = Request.Builder()
                .url(safeLp)
                .get()
                .header("User-Agent", BROWSER_USER_AGENT)
                .header("Accept", "application/json, text/plain, */*")
                .header("Accept-Language", ACCEPT_LANG)
                .build()

            val pollOutcome = try {
                executeCancellable(client, req)
            } catch (timeout: SocketTimeoutException) {
                ConnectionTraceLog.info(TraceTag.AUTH, "lp poll #$attempt timed out, retrying…")
                continue
            } catch (io: IOException) {
                if (io.message?.contains("Canceled", ignoreCase = true) == true) {
                    return@withContext LongPollingAuthState.Idle
                }
                ConnectionTraceLog.warn(TraceTag.AUTH, "lp poll #$attempt IO error: ${io.message}")
                if (System.currentTimeMillis() + 3_000L < deadlineMs) {
                    kotlinx.coroutines.delay(1_500L)
                    continue
                }
                return@withContext LongPollingAuthState.Error(io.message ?: "Network error while waiting for Xiaomi login.")
            }

            pollOutcome.use { resp ->
                if (resp.code == 408 || resp.code == 504) {
                    ConnectionTraceLog.info(TraceTag.AUTH, "lp poll #$attempt HTTP ${resp.code}, retrying…")
                    return@use
                }
                if (!resp.isSuccessful) {
                    ConnectionTraceLog.warn(TraceTag.AUTH, "lp poll #$attempt HTTP ${resp.code}")
                    return@withContext if (resp.code == 401 || resp.code == 403 || resp.code == 410) {
                        LongPollingAuthState.Expired("Sign-in link expired (HTTP ${resp.code}). Tap Refresh Link.")
                    } else {
                        LongPollingAuthState.Error("Xiaomi polling returned HTTP ${resp.code}.")
                    }
                }

                val raw = resp.body?.string().orEmpty()
                val obj = parseXiaomiJson(raw)
                val code = obj["code"]?.jsonPrimitive?.intOrNull ?: -1
                val userId = obj["userId"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val cUserId = obj["cUserId"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val ssecurity = obj["ssecurity"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val passToken = obj["passToken"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val nonce = obj["nonce"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val location = obj["location"]?.jsonPrimitive?.contentOrNull.orEmpty()

                if (code == 0 && userId.isNotBlank() && ssecurity.isNotBlank() && location.isNotBlank()) {
                    ConnectionTraceLog.ok(
                        TraceTag.AUTH,
                        "lp poll resolved userId=$userId hasSsec=true hasPass=${passToken.isNotBlank()} hasLoc=true hasNonce=${nonce.isNotBlank()}"
                    )
                    onCompleting()
                    val authState = xiaomiCloudAuthClient.completeFromLongPolling(
                        userId = userId,
                        cUserId = cUserId,
                        ssecurity = ssecurity,
                        passToken = passToken,
                        nonce = nonce,
                        location = location,
                        lpCookies = lpCookies.exportAllPairs()
                    )
                    return@withContext when (authState) {
                        is XiaomiAuthState.Authenticated -> LongPollingAuthState.Authenticated(authState)
                        is XiaomiAuthState.Error -> LongPollingAuthState.Error(authState.message)
                        else -> LongPollingAuthState.Error("Could not complete Xiaomi STS token exchange.")
                    }
                }

                // Some Xiaomi responses omit code on timeout or send 70016 / 20003 while waiting
                val desc = obj["desc"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (code == 0 && location.isBlank()) {
                    ConnectionTraceLog.info(TraceTag.AUTH, "lp poll #$attempt code=0 awaiting confirmation…")
                    return@use
                }
                ConnectionTraceLog.warn(
                    TraceTag.AUTH,
                    "lp poll #$attempt ended code=$code desc=${desc.ifBlank { "none" }} keys=${obj.keys.sorted()}"
                )
                return@withContext LongPollingAuthState.Expired(
                    if (desc.isNotBlank()) desc else "Sign-in link expired or cancelled. Tap Refresh Link."
                )
            }
        }

        ConnectionTraceLog.warn(TraceTag.AUTH, "lp poll expired after ${session.timeoutSeconds}s")
        LongPollingAuthState.Expired("Sign-in link expired. Tap Refresh Link to generate a new one.")
    }

    fun cancelActivePoll() {
        runCatching { activePollCall?.cancel() }
        activePollCall = null
    }

    private suspend fun executeCancellable(client: OkHttpClient, req: Request): Response =
        suspendCancellableCoroutine { cont ->
            val call = client.newCall(req)
            activePollCall = call
            cont.invokeOnCancellation {
                runCatching { call.cancel() }
                if (activePollCall === call) activePollCall = null
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (activePollCall === call) activePollCall = null
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    if (activePollCall === call) activePollCall = null
                    if (cont.isActive) cont.resume(response) else response.close()
                }
            })
        }

    private fun fetchQrBytes(client: OkHttpClient, url: String): ByteArray {
        val req = Request.Builder()
            .url(url)
            .get()
            .header("User-Agent", BROWSER_USER_AGENT)
            .build()
        return client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("QR HTTP ${resp.code}")
            resp.body?.bytes() ?: ByteArray(0)
        }
    }

    private fun parseXiaomiJson(raw: String): JsonObject {
        val cleaned = raw.trim().removePrefix(START_PREFIX).trim()
        return if (cleaned.startsWith("{")) {
            runCatching { json.parseToJsonElement(cleaned).jsonObject }.getOrDefault(JsonObject(emptyMap()))
        } else {
            JsonObject(emptyMap())
        }
    }

    companion object {
        private const val START_PREFIX = "&&&START&&&"
        private const val DEFAULT_TIMEOUT_SEC = 300
        private const val BROWSER_USER_AGENT = "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        private const val ACCEPT_LANG = "en-IN,en;q=0.9"

        /**
         * Launches the official Xiaomi loginUrl inside Chrome Custom Tabs styled to match MiCam's theme.
         * Strictly verifies HTTPS + Xiaomi domain allowlist before opening.
         */
        fun launchCustomTab(
            context: Context,
            loginUrl: String,
            isDarkTheme: Boolean,
            toolbarColorArgb: Int
        ): Boolean {
            val safeUrl = XiaomiCloudAuthClient.resolveAllowedXiaomiUrl(loginUrl) ?: run {
                ConnectionTraceLog.error(TraceTag.AUTH, "Refused to launch non-Xiaomi Custom Tab URL")
                return false
            }
            val uri = Uri.parse(safeUrl)
            val colorScheme = if (isDarkTheme) {
                CustomTabsIntent.COLOR_SCHEME_DARK
            } else {
                CustomTabsIntent.COLOR_SCHEME_LIGHT
            }
            val schemeParams = CustomTabColorSchemeParams.Builder()
                .setToolbarColor(toolbarColorArgb)
                .setNavigationBarColor(toolbarColorArgb)
                .build()
            val customTabsIntent = CustomTabsIntent.Builder()
                .setShowTitle(true)
                .setUrlBarHidingEnabled(false)
                .setShareState(CustomTabsIntent.SHARE_STATE_OFF)
                .setColorScheme(colorScheme)
                .setDefaultColorSchemeParams(schemeParams)
                .build()

            return try {
                // Launch in the SAME task as MainActivity (do NOT add FLAG_ACTIVITY_NEW_TASK / singleInstance)
                customTabsIntent.launchUrl(context, uri)
                ConnectionTraceLog.info(TraceTag.AUTH, "Chrome Custom Tab launched (same-task) host=${uri.host}")
                true
            } catch (_: ActivityNotFoundException) {
                runCatching {
                    val viewIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                        if (context !is android.app.Activity) {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                    }
                    context.startActivity(viewIntent)
                    ConnectionTraceLog.warn(TraceTag.AUTH, "No Custom Tab provider; fell back to browser")
                    true
                }.getOrDefault(false)
            }
        }

        private const val AUTH_RETURN_CHANNEL_ID = "chowkidaar_auth_return"
        private const val AUTH_RETURN_NOTIF_ID = 4910

        /**
         * Pops the same-task Chrome Custom Tab immediately after polling confirms Xiaomi sign-in.
         * Also posts a transient high-priority fallback notification in case Android 16 blocks
         * background-to-foreground activity bring-up. NEVER logs URLs or tokens.
         */
        fun bringAppToFrontAfterAuth(context: Context) {
            val appCtx = context.applicationContext
            val returnIntent = Intent(appCtx, com.example.MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
                putExtra("extra_auth_completed", true)
            }
            runCatching { appCtx.startActivity(returnIntent) }

            runCatching {
                val nm = appCtx.getSystemService(android.app.NotificationManager::class.java) ?: return@runCatching
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O &&
                    nm.getNotificationChannel(AUTH_RETURN_CHANNEL_ID) == null
                ) {
                    nm.createNotificationChannel(
                        android.app.NotificationChannel(
                            AUTH_RETURN_CHANNEL_ID,
                            "Sign-In Return",
                            android.app.NotificationManager.IMPORTANCE_HIGH
                        ).apply {
                            description = "Tap to close the browser tab after completing Xiaomi sign-in"
                            setShowBadge(false)
                        }
                    )
                }
                val pi = android.app.PendingIntent.getActivity(
                    appCtx,
                    AUTH_RETURN_NOTIF_ID,
                    returnIntent,
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
                )
                val notif = androidx.core.app.NotificationCompat.Builder(appCtx, AUTH_RETURN_CHANNEL_ID)
                    .setSmallIcon(com.example.R.mipmap.ic_launcher)
                    .setContentTitle("Signed in — tap to return to Chowkidaar")
                    .setContentText("Your Xiaomi session is ready.")
                    .setAutoCancel(true)
                    .setTimeoutAfter(15_000L)
                    .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH)
                    .setContentIntent(pi)
                    .build()
                nm.notify(AUTH_RETURN_NOTIF_ID, notif)
            }
        }

        fun cancelSignedInNotification(context: Context) {
            runCatching {
                context.applicationContext
                    .getSystemService(android.app.NotificationManager::class.java)
                    ?.cancel(AUTH_RETURN_NOTIF_ID)
            }
        }
    }
}

private class LongPollCookieStore : CookieJar {
    private val map = linkedMapOf<String, MutableList<Cookie>>()

    @Synchronized
    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        for (c in cookies) {
            val key = c.domain.lowercase(Locale.US).removePrefix(".").ifBlank { url.host.lowercase(Locale.US) }
            val list = map.getOrPut(key) { mutableListOf() }
            list.removeAll { it.name == c.name }
            if (c.value.isNotEmpty()) list.add(c)
        }
    }

    @Synchronized
    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val host = url.host.lowercase(Locale.US)
        val out = mutableListOf<Cookie>()
        for ((domain, list) in map.entries.sortedByDescending { it.key.length }) {
            if (host == domain || host.endsWith(".$domain")) {
                out.addAll(list)
            }
        }
        return out.distinctBy { it.name }
    }

    @Synchronized
    fun exportAllPairs(): List<Pair<String, String>> =
        map.values.flatten().filter { it.value.isNotBlank() }.map { it.name to it.value }

    @Synchronized
    fun clear() = map.clear()
}
