package com.example.core.protocol

import android.util.Base64
import com.example.core.network.NetworkMonitor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.TimeUnit

@Serializable
data class XiaomiSession(
    val userId: String,
    val cUserId: String,
    val ssecurity: String,
    val serviceToken: String,
    val passToken: String = "",
    val deviceId: String,
    val region: String = "i2",
    val email: String = ""
)

data class XiaomiCloudDevice(
    val did: String,
    val name: String,
    val model: String,
    val localIp: String,
    val token: String,
    val isOnline: Boolean
)

data class CloudDeviceFetchResult(
    val session: XiaomiSession,
    val devices: List<XiaomiCloudDevice>
)

data class TwoFactorOption(
    val flag: Int, // 4 = phone, 8 = email
    val label: String,
    val maskedAddress: String
)

sealed class XiaomiAuthState {
    data object Idle : XiaomiAuthState()
    data class Loading(val stepLabel: String) : XiaomiAuthState()
    data class CaptchaRequired(
        val captchaBytes: ByteArray,
        val message: String
    ) : XiaomiAuthState()
    data class TwoFactorRequired(
        val notificationUrl: String,
        val options: List<TwoFactorOption>,
        val selectedFlag: Int,
        val ticketSent: Boolean = false,
        val statusMessage: String = "Two-factor verification required by Xiaomi.",
        val isError: Boolean = false
    ) : XiaomiAuthState()
    data class Authenticated(
        val session: XiaomiSession,
        val devices: List<XiaomiCloudDevice>,
        val message: String
    ) : XiaomiAuthState()
    data class Error(val message: String) : XiaomiAuthState()
}

/**
 * 100% Pure Kotlin Xiaomi India (i2) Passport + STS + RC4-drop-1024 Cloud API client.
 * Implements the full multi-step Xiaomi authentication handshake:
 * 1. GET  /pass/serviceLogin?sid=xiaomiio&_json=true -> _sign, qs, callback
 * 2. POST /pass/serviceLoginAuth2 -> handles code=0, captchaUrl, notificationUrl (2FA), error codes
 * 3. Native 2FA identity verification (authStart -> sendEmailTicket/sendPhoneTicket -> verifyEmail/verifyPhone)
 *    with safe HTTPS-allowlisted WebView fallback
 * 4. STS exchange on location?clientSign=... -> serviceToken, cUserId, passToken
 * 5. Pure-Kotlin RC4-drop-1024 + SHA-256 signed POST to https://i2.api.io.mi.com/app/home/device_list
 */
class XiaomiCloudAuthClient(
    private val networkMonitor: NetworkMonitor
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val cookieStore = InMemoryXiaomiCookieJar()
    private val deviceId: String = generateDeviceId()

    // Pending handshake state kept purely in memory (never written plaintext to disk)
    private var pendingEmail: String = ""
    private var pendingPasswordHash: String = ""
    private var pendingSign: String = ""
    private var pendingQs: String = ""
    private var pendingCallback: String = ""
    private var pendingNotificationUrl: String = ""
    private var pendingVerifyContext: String = ""
    private var pendingIdentityListUrl: String = ""
    private var pendingTwoFactorOptions: List<TwoFactorOption> = emptyList()
    private var pendingLastSentFlag: Int? = null
    private var pendingCaptchaUrl: String = ""

    private fun buildClient(): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .cookieJar(cookieStore)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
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

    suspend fun startLogin(
        email: String,
        password: String,
        captchaCode: String? = null
    ): XiaomiAuthState = withContext(Dispatchers.IO) {
        val cleanEmail = email.trim()
        if (cleanEmail.isBlank() || password.isBlank()) {
            return@withContext XiaomiAuthState.Error("Please enter your Mi Account email/ID and password.")
        }

        val isCaptchaRetry = !captchaCode.isNullOrBlank() && pendingSign.isNotBlank() && pendingEmail == cleanEmail
        if (!isCaptchaRetry) {
            cookieStore.clear()
            seedDefaultCookies()
            pendingEmail = cleanEmail
            pendingPasswordHash = md5Hex(password).uppercase(Locale.US)
            pendingSign = ""
            pendingQs = ""
            pendingCallback = ""
            pendingNotificationUrl = ""
            pendingVerifyContext = ""
            pendingIdentityListUrl = ""
            pendingTwoFactorOptions = emptyList()
            pendingLastSentFlag = null
            pendingCaptchaUrl = ""
        }

        val client = buildClient()

        return@withContext runCatching {
            // Step 1: GET /pass/serviceLogin to obtain _sign, qs, callback
            if (!isCaptchaRetry) {
                ConnectionTraceLog.info(TraceTag.AUTH, "i2 login step1 GET /pass/serviceLogin (user=${cleanEmail.take(3)}***)")
                val step1Req = Request.Builder()
                    .url("$ACCOUNT_BASE/pass/serviceLogin?sid=xiaomiio&_json=true&_locale=en_IN")
                    .get()
                    .header("User-Agent", USER_AGENT)
                    .header("Accept", "application/json")
                    .header("Accept-Language", ACCEPT_LANG)
                    .build()
                client.newCall(step1Req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        ConnectionTraceLog.error(TraceTag.AUTH, "serviceLogin HTTP ${resp.code}")
                        return@runCatching XiaomiAuthState.Error("Xiaomi login init failed (HTTP ${resp.code}).")
                    }
                    val obj = parseXiaomiJson(resp.body?.string().orEmpty())
                    val code = obj["code"]?.jsonPrimitive?.intOrNull ?: -1
                    pendingSign = obj["_sign"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    pendingQs = obj["qs"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    pendingCallback = obj["callback"]?.jsonPrimitive?.contentOrNull.orEmpty()

                    // Rare case where existing cookies already completed login
                    val existingLocation = obj["location"]?.jsonPrimitive?.contentOrNull
                    val existingSsec = obj["ssecurity"]?.jsonPrimitive?.contentOrNull
                    val existingUid = obj["userId"]?.jsonPrimitive?.contentOrNull
                    if (code == 0 && !existingLocation.isNullOrBlank() && !existingSsec.isNullOrBlank() && !existingUid.isNullOrBlank()) {
                        val nonce = obj["nonce"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val passToken = obj["passToken"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val cUserId = obj["cUserId"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        return@runCatching finalizeStsAndFetchDevices(
                            client = client,
                            userId = existingUid,
                            cUserId = cUserId,
                            ssecurity = existingSsec,
                            passToken = passToken,
                            nonce = nonce,
                            location = existingLocation
                        )
                    }
                }
            }

            // Step 2: POST /pass/serviceLoginAuth2
            val formBuilder = FormBody.Builder()
                .add("sid", "xiaomiio")
                .add("user", pendingEmail)
                .add("hash", pendingPasswordHash)
                .add("callback", pendingCallback.ifBlank { "https://sts.api.io.mi.com/sts" })
                .add("qs", pendingQs.ifBlank { "%3Fsid%3Dxiaomiio%26_json%3Dtrue" })
                .add("_sign", pendingSign)
                .add("_json", "true")
                .add("_locale", "en_IN")
            if (!captchaCode.isNullOrBlank()) {
                formBuilder.add("captCode", captchaCode.trim())
            }

            val step2Req = Request.Builder()
                .url("$ACCOUNT_BASE/pass/serviceLoginAuth2?_locale=en_IN")
                .post(formBuilder.build())
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .header("Accept-Language", ACCEPT_LANG)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .build()

            client.newCall(step2Req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    ConnectionTraceLog.error(TraceTag.AUTH, "serviceLoginAuth2 HTTP ${resp.code}")
                    return@runCatching XiaomiAuthState.Error("Xiaomi auth server returned HTTP ${resp.code}.")
                }
                val obj = parseXiaomiJson(resp.body?.string().orEmpty())
                val code = obj["code"]?.jsonPrimitive?.intOrNull ?: -1
                val desc = obj["desc"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val tips = obj["tips"]?.jsonPrimitive?.contentOrNull.orEmpty()
                ConnectionTraceLog.info(TraceTag.AUTH, "serviceLoginAuth2 code=$code desc=${desc.ifBlank { "ok" }}")

                // Check Captcha Challenge
                val captchaUrlRaw = obj["captchaUrl"]?.jsonPrimitive?.contentOrNull
                if (!captchaUrlRaw.isNullOrBlank()) {
                    val fullCaptchaUrl = resolveAllowedXiaomiUrl(captchaUrlRaw)
                        ?: return@runCatching XiaomiAuthState.Error("Blocked unexpected captcha URL host.")
                    pendingCaptchaUrl = fullCaptchaUrl
                    ConnectionTraceLog.warn(TraceTag.AUTH, "Captcha challenge required (code=$code)")
                    val imgBytes = fetchBytes(client, fullCaptchaUrl)
                    val msg = if (code == 87001) "Incorrect captcha code. Please try again." else "Enter the characters shown below."
                    return@runCatching XiaomiAuthState.CaptchaRequired(imgBytes, msg)
                }

                // Check 2FA Notification Challenge
                val notificationUrlRaw = obj["notificationUrl"]?.jsonPrimitive?.contentOrNull
                val ssecurity = obj["ssecurity"]?.jsonPrimitive?.contentOrNull
                if (!notificationUrlRaw.isNullOrBlank() && ssecurity.isNullOrBlank()) {
                    val fullNotifUrl = resolveAllowedXiaomiUrl(notificationUrlRaw)
                        ?: return@runCatching XiaomiAuthState.Error("Blocked unexpected 2FA URL host.")
                    pendingNotificationUrl = fullNotifUrl
                    ConnectionTraceLog.warn(TraceTag.AUTH, "2FA notification challenge required")
                    return@runCatching prepareTwoFactorChallenge(client, fullNotifUrl)
                }

                // Check Success
                val userId = obj["userId"]?.jsonPrimitive?.contentOrNull
                val location = obj["location"]?.jsonPrimitive?.contentOrNull
                if (code == 0 && !ssecurity.isNullOrBlank() && !userId.isNullOrBlank() && !location.isNullOrBlank()) {
                    pendingPasswordHash = ""
                    val nonce = obj["nonce"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val passToken = obj["passToken"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val cUserId = obj["cUserId"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    ConnectionTraceLog.ok(TraceTag.AUTH, "Passport auth OK userId=$userId ssecurity=${ConnectionTraceLog.maskPresence(ssecurity)}")
                    return@runCatching finalizeStsAndFetchDevices(
                        client = client,
                        userId = userId,
                        cUserId = cUserId,
                        ssecurity = ssecurity,
                        passToken = passToken,
                        nonce = nonce,
                        location = location
                    )
                }

                // Explicit error mapping
                pendingPasswordHash = ""
                val friendly = mapXiaomiErrorCode(code, desc.ifBlank { tips })
                ConnectionTraceLog.error(TraceTag.AUTH, "Login rejected code=$code: $friendly")
                XiaomiAuthState.Error(friendly)
            }
        }.getOrElse { err ->
            ConnectionTraceLog.error(TraceTag.AUTH, "Login network exception", err)
            XiaomiAuthState.Error(err.message ?: "Network error while contacting Xiaomi Passport.")
        }
    }

    suspend fun refreshCaptcha(): XiaomiAuthState = withContext(Dispatchers.IO) {
        if (pendingCaptchaUrl.isBlank()) {
            return@withContext XiaomiAuthState.Error("No active captcha challenge.")
        }
        val client = buildClient()
        runCatching {
            val sep = if (pendingCaptchaUrl.contains("?")) "&" else "?"
            val bytes = fetchBytes(client, "$pendingCaptchaUrl${sep}t=${System.currentTimeMillis()}")
            XiaomiAuthState.CaptchaRequired(bytes, "Captcha refreshed. Enter the characters shown.")
        }.getOrElse {
            XiaomiAuthState.Error("Could not reload captcha image.")
        }
    }

    private fun prepareTwoFactorChallenge(client: OkHttpClient, notificationUrl: String): XiaomiAuthState {
        // Ensure _locale=en_IN is attached so Xiaomi responds in English
        val localizedNotifUrl = appendQueryParamIfMissing(notificationUrl, "_locale", "en_IN")
        pendingNotificationUrl = localizedNotifUrl
        val parsed = localizedNotifUrl.toHttpUrlOrNull()
        pendingVerifyContext = parsed?.queryParameter("context").orEmpty()
        pendingLastSentFlag = null

        val options = mutableListOf<TwoFactorOption>()
        runCatching {
            // Prime identity_session & ick cookies from notificationUrl (never re-hit later!)
            val startReq = Request.Builder()
                .url(localizedNotifUrl)
                .get()
                .header("User-Agent", USER_AGENT)
                .header("Accept-Language", ACCEPT_LANG)
                .build()
            client.newCall(startReq).execute().use { resp ->
                ConnectionTraceLog.info(
                    TraceTag.AUTH,
                    "2FA authStart HTTP ${resp.code} host=${resp.request.url.host} cookies=[${cookieStore.cookieNamesSummary()}]"
                )
            }

            if (pendingVerifyContext.isNotBlank()) {
                val listUrl = "$ACCOUNT_BASE/identity/list?sid=xiaomiio&context=${urlEncode(pendingVerifyContext)}&_locale=en_IN&_json=true"
                pendingIdentityListUrl = listUrl
                val listReq = Request.Builder()
                    .url(listUrl)
                    .get()
                    .header("User-Agent", USER_AGENT)
                    .header("Accept", "application/json")
                    .header("Accept-Language", ACCEPT_LANG)
                    .header("Referer", localizedNotifUrl)
                    .build()
                client.newCall(listReq).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    val obj = parseXiaomiJson(raw)
                    val code = obj["code"]?.jsonPrimitive?.intOrNull ?: -1
                    val topFlag = obj["flag"]?.jsonPrimitive?.intOrNull ?: 0
                    val optArr = obj["options"] as? JsonArray
                    ConnectionTraceLog.info(
                        TraceTag.AUTH,
                        "2FA identity/list HTTP ${resp.code} code=$code flag=$topFlag optionsCount=${optArr?.size ?: 0} keys=${obj.keys.sorted()} cookies=[${cookieStore.cookieNamesSummary()}]"
                    )

                    if (optArr != null && optArr.isNotEmpty()) {
                        for (el in optArr) {
                            val item = el as? JsonObject ?: continue
                            val itemFlag = item["flag"]?.jsonPrimitive?.intOrNull ?: continue
                            val address = item["address"]?.jsonPrimitive?.contentOrNull
                                ?: item["option"]?.jsonPrimitive?.contentOrNull
                                ?: ""
                            when (itemFlag) {
                                4 -> options.add(TwoFactorOption(4, "SMS Code", address.ifBlank { "Bound phone" }))
                                8 -> options.add(TwoFactorOption(8, "Email Code", address.ifBlank { "Bound email" }))
                            }
                        }
                    }

                    // Fallback to top-level flag bitmask if options[] was absent
                    if (options.isEmpty()) {
                        val masked = obj["option"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        if ((topFlag and 8) != 0) {
                            options.add(TwoFactorOption(8, "Email Code", masked.ifBlank { "Bound email" }))
                        }
                        if ((topFlag and 4) != 0) {
                            options.add(TwoFactorOption(4, "SMS Code", masked.ifBlank { "Bound phone" }))
                        }
                    }

                    // Also query authStart hints (read-only) to capture masked email/phone if missing
                    val resolvedOptions = if (options.isNotEmpty()) options.distinctBy { it.flag } else listOf(
                        TwoFactorOption(8, "Email Code", "Registered email"),
                        TwoFactorOption(4, "SMS Code", "Registered phone")
                    )
                    options.clear()
                    options.addAll(resolvedOptions)
                }
            }
        }.onFailure { err ->
            ConnectionTraceLog.error(TraceTag.AUTH, "2FA prepare error", err)
        }

        if (options.isEmpty()) {
            options.add(TwoFactorOption(8, "Email Code", "Registered email"))
            options.add(TwoFactorOption(4, "SMS Code", "Registered phone"))
        }

        pendingTwoFactorOptions = options.toList()
        return XiaomiAuthState.TwoFactorRequired(
            notificationUrl = localizedNotifUrl,
            options = pendingTwoFactorOptions,
            selectedFlag = pendingTwoFactorOptions.first().flag,
            ticketSent = false,
            statusMessage = "Xiaomi requires 2FA verification. Tap Send Verification Code for Email or SMS.",
            isError = false
        )
    }

    suspend fun sendTwoFactorTicket(flag: Int): XiaomiAuthState = withContext(Dispatchers.IO) {
        val currentOptions = pendingTwoFactorOptions.ifEmpty {
            listOf(
                TwoFactorOption(8, "Email Code", "Registered email"),
                TwoFactorOption(4, "SMS Code", "Registered phone")
            )
        }
        if (pendingVerifyContext.isBlank()) {
            return@withContext XiaomiAuthState.TwoFactorRequired(
                notificationUrl = pendingNotificationUrl,
                options = currentOptions,
                selectedFlag = flag,
                ticketSent = false,
                statusMessage = "2FA session context missing — tap Open Verification Page.",
                isError = true
            )
        }
        val client = buildClient()
        val endpoint = if (flag == 4) "sendPhoneTicket" else "sendEmailTicket"
        val ickCookie = cookieStore.findCookieValue("ick").orEmpty()
        val query = buildString {
            append("_dc=").append(System.currentTimeMillis())
            append("&sid=xiaomiio")
            append("&context=").append(urlEncode(pendingVerifyContext))
            append("&_flag=").append(flag)
            append("&mask=0")
            append("&_locale=en_IN")
            append("&_json=true")
        }
        val form = FormBody.Builder()
            .add("retry", "0")
            .add("icode", "")
            .add("_flag", flag.toString())
            .add("ick", ickCookie)
            .add("_json", "true")
            .build()
        val url = "$ACCOUNT_BASE/identity/auth/$endpoint?$query"
        return@withContext runCatching {
            val req = Request.Builder()
                .url(url)
                .post(form)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .header("Accept-Language", ACCEPT_LANG)
                .header("Origin", ACCOUNT_BASE)
                .header("Referer", pendingIdentityListUrl.ifBlank { pendingNotificationUrl })
                .build()
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                val obj = parseXiaomiJson(raw)
                val code = obj["code"]?.jsonPrimitive?.intOrNull ?: -1
                val rawDesc = obj["desc"]?.jsonPrimitive?.contentOrNull
                    ?: obj["tips"]?.jsonPrimitive?.contentOrNull
                    ?: ""
                ConnectionTraceLog.info(
                    TraceTag.AUTH,
                    "2FA $endpoint HTTP ${resp.code} code=$code flag=$flag desc=${rawDesc.ifBlank { "ok" }} keys=${obj.keys.sorted()} cookies=[${cookieStore.cookieNamesSummary()}]"
                )
                if (code == 0) {
                    pendingLastSentFlag = flag
                    val target = currentOptions.firstOrNull { it.flag == flag }?.maskedAddress ?: if (flag == 4) "your phone" else "your email"
                    XiaomiAuthState.TwoFactorRequired(
                        notificationUrl = pendingNotificationUrl,
                        options = currentOptions,
                        selectedFlag = flag,
                        ticketSent = true,
                        statusMessage = if (flag == 4) "SMS code sent to $target. Enter the latest code below." else "Email code sent to $target. Check your inbox and enter it below.",
                        isError = false
                    )
                } else {
                    val friendly = mapXiaomiErrorCode(code, rawDesc)
                    XiaomiAuthState.TwoFactorRequired(
                        notificationUrl = pendingNotificationUrl,
                        options = currentOptions,
                        selectedFlag = flag,
                        ticketSent = false,
                        statusMessage = friendly,
                        isError = true
                    )
                }
            }
        }.getOrElse { err ->
            ConnectionTraceLog.error(TraceTag.AUTH, "2FA $endpoint exception", err)
            XiaomiAuthState.TwoFactorRequired(
                notificationUrl = pendingNotificationUrl,
                options = currentOptions,
                selectedFlag = flag,
                ticketSent = false,
                statusMessage = "Network error sending code. Try again or tap Open Verification Page.",
                isError = true
            )
        }
    }

    suspend fun verifyTwoFactorTicket(flag: Int, ticket: String): XiaomiAuthState = withContext(Dispatchers.IO) {
        val currentOptions = pendingTwoFactorOptions.ifEmpty {
            listOf(
                TwoFactorOption(8, "Email Code", "Registered email"),
                TwoFactorOption(4, "SMS Code", "Registered phone")
            )
        }
        val cleanTicket = ticket.trim().filter { it.isDigit() }
        if (cleanTicket.length < 4) {
            return@withContext XiaomiAuthState.TwoFactorRequired(
                notificationUrl = pendingNotificationUrl,
                options = currentOptions,
                selectedFlag = flag,
                ticketSent = true,
                statusMessage = "Enter the full verification code sent by Xiaomi.",
                isError = true
            )
        }
        if (pendingVerifyContext.isBlank()) {
            return@withContext XiaomiAuthState.TwoFactorRequired(
                notificationUrl = pendingNotificationUrl,
                options = currentOptions,
                selectedFlag = flag,
                ticketSent = false,
                statusMessage = "2FA session expired. Please tap Open Verification Page or sign in again.",
                isError = true
            )
        }

        // Prefer the channel flag that actually dispatched the last OTP if user kept default
        val effectiveFlag = if (pendingLastSentFlag != null && flag != pendingLastSentFlag) {
            ConnectionTraceLog.warn(TraceTag.AUTH, "2FA flag mismatch UI=$flag sent=$pendingLastSentFlag -> using UI=$flag")
            flag
        } else {
            flag
        }

        val client = buildClient()
        val endpoint = if (effectiveFlag == 4) "verifyPhone" else "verifyEmail"
        val ickCookie = cookieStore.findCookieValue("ick").orEmpty()
        val query = buildString {
            append("_flag=").append(effectiveFlag)
            append("&_json=true")
            append("&sid=xiaomiio")
            append("&context=").append(urlEncode(pendingVerifyContext))
            append("&mask=0")
            append("&_locale=en_IN")
            append("&_dc=").append(System.currentTimeMillis())
        }
        val form = FormBody.Builder()
            .add("_flag", effectiveFlag.toString())
            .add("ticket", cleanTicket)
            .add("trust", "true")
            .add("_json", "true")
            .add("ick", ickCookie)
            .build()
        val url = "$ACCOUNT_BASE/identity/auth/$endpoint?$query"
        return@withContext runCatching {
            val req = Request.Builder()
                .url(url)
                .post(form)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .header("Accept-Language", ACCEPT_LANG)
                .header("Origin", ACCOUNT_BASE)
                .header("Referer", pendingIdentityListUrl.ifBlank { pendingNotificationUrl })
                .build()
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                val obj = parseXiaomiJson(raw)
                val code = obj["code"]?.jsonPrimitive?.intOrNull ?: -1
                val rawDesc = obj["desc"]?.jsonPrimitive?.contentOrNull
                    ?: obj["tips"]?.jsonPrimitive?.contentOrNull
                    ?: ""
                val nextLocationRaw = obj["location"]?.jsonPrimitive?.contentOrNull
                ConnectionTraceLog.info(
                    TraceTag.AUTH,
                    "2FA $endpoint HTTP ${resp.code} code=$code flag=$effectiveFlag hasLoc=${!nextLocationRaw.isNullOrBlank()} desc=${rawDesc.ifBlank { "ok" }} keys=${obj.keys.sorted()} cookies=[${cookieStore.cookieNamesSummary()}]"
                )
                if (code != 0) {
                    val friendly = mapXiaomiErrorCode(code, rawDesc)
                    // Keep the 2FA dialog OPEN so the user can retry/resend without losing identity_session!
                    return@runCatching XiaomiAuthState.TwoFactorRequired(
                        notificationUrl = pendingNotificationUrl,
                        options = currentOptions,
                        selectedFlag = effectiveFlag,
                        ticketSent = true,
                        statusMessage = friendly,
                        isError = true
                    )
                }

                // Follow Xiaomi's verification completion redirect (preserving cookies)
                if (!nextLocationRaw.isNullOrBlank()) {
                    val nextUrl = resolveAllowedXiaomiUrl(nextLocationRaw)
                    if (nextUrl != null) {
                        client.newCall(
                            Request.Builder()
                                .url(nextUrl)
                                .get()
                                .header("User-Agent", USER_AGENT)
                                .header("Accept-Language", ACCEPT_LANG)
                                .build()
                        ).execute().use { finishResp ->
                            ConnectionTraceLog.info(
                                TraceTag.AUTH,
                                "2FA finish redirect HTTP ${finishResp.code} host=${finishResp.request.url.host} cookies=[${cookieStore.cookieNamesSummary()}]"
                            )
                        }
                    }
                } else {
                    val fallbackCheck = "$ACCOUNT_BASE/identity/result/check?sid=xiaomiio&context=${urlEncode(pendingVerifyContext)}&_locale=en_IN"
                    client.newCall(
                        Request.Builder()
                            .url(fallbackCheck)
                            .get()
                            .header("User-Agent", USER_AGENT)
                            .header("Accept-Language", ACCEPT_LANG)
                            .build()
                    ).execute().use { finishResp ->
                        ConnectionTraceLog.info(
                            TraceTag.AUTH,
                            "2FA result/check HTTP ${finishResp.code} host=${finishResp.request.url.host} cookies=[${cookieStore.cookieNamesSummary()}]"
                        )
                    }
                }

                // Resume login with verified identity_session / passToken cookies
                resumeServiceLoginAfter2FA(client)
            }
        }.getOrElse { err ->
            ConnectionTraceLog.error(TraceTag.AUTH, "2FA $endpoint exception", err)
            XiaomiAuthState.TwoFactorRequired(
                notificationUrl = pendingNotificationUrl,
                options = currentOptions,
                selectedFlag = effectiveFlag,
                ticketSent = true,
                statusMessage = err.message ?: "Failed to verify 2FA code. Please try again.",
                isError = true
            )
        }
    }

    /**
     * Exports current non-empty auth cookies for syncing into the scoped HTTPS WebView
     * when falling back from native 2FA to the browser verification page.
     */
    fun exportCookiesForWebView(): List<Pair<String, String>> =
        cookieStore.exportDomainCookiePairs("account.xiaomi.com")

    /**
     * Silently renews an expired serviceToken using a persisted passToken + userId + deviceId.
     */
    suspend fun refreshSessionWithPassToken(session: XiaomiSession): Result<XiaomiSession> = withContext(Dispatchers.IO) {
        if (session.passToken.isBlank() || session.userId.isBlank()) {
            return@withContext Result.failure(IllegalStateException("No passToken available for silent refresh."))
        }
        cookieStore.clear()
        cookieStore.putCookie("xiaomi.com", "sdkVersion", "accountsdk-18.8.15")
        cookieStore.putCookie("xiaomi.com", "deviceId", session.deviceId.ifBlank { deviceId })
        cookieStore.putCookie("xiaomi.com", "uLocale", "en_IN")
        cookieStore.putCookie("xiaomi.com", "passToken", session.passToken)
        cookieStore.putCookie("xiaomi.com", "userId", session.userId)
        if (session.cUserId.isNotBlank()) {
            cookieStore.putCookie("xiaomi.com", "cUserId", session.cUserId)
        }
        pendingEmail = session.email
        val client = buildClient()
        runCatching {
            ConnectionTraceLog.info(TraceTag.AUTH, "Silent passToken refresh for userId=${session.userId}")
            val state = resumeServiceLoginAfter2FA(client)
            if (state is XiaomiAuthState.Authenticated) {
                ConnectionTraceLog.ok(TraceTag.AUTH, "Silent passToken refresh succeeded")
                state.session
            } else {
                val msg = (state as? XiaomiAuthState.Error)?.message ?: "passToken refresh incomplete"
                ConnectionTraceLog.warn(TraceTag.AUTH, "Silent passToken refresh did not complete: $msg")
                throw IllegalStateException(msg)
            }
        }
    }

    /**
     * Completes login when the user finishes 2FA or full sign-in inside the scoped HTTPS WebView.
     */
    suspend fun completeFromWebViewCookies(
        cookieHeader: String,
        fallbackUserId: String = "",
        fallbackServiceToken: String = ""
    ): XiaomiAuthState = withContext(Dispatchers.IO) {
        val pairs = cookieHeader.split(";")
            .map { it.trim() }
            .filter { it.contains("=") }
            .associate {
                val idx = it.indexOf("=")
                it.substring(0, idx).trim() to it.substring(idx + 1).trim()
            }

        val userId = pairs["userId"].orEmpty().ifBlank { fallbackUserId }
        val cUserId = pairs["cUserId"].orEmpty()
        val passToken = pairs["passToken"].orEmpty()
        val serviceToken = pairs["serviceToken"].orEmpty().ifBlank { fallbackServiceToken }

        ConnectionTraceLog.info(
            TraceTag.AUTH,
            "WebView captured cookies=[${pairs.keys.sorted().joinToString(",")}] userId=${userId.ifBlank { "none" }} hasPass=${passToken.isNotBlank()} hasSvc=${serviceToken.isNotBlank()}"
        )

        pairs.forEach { (k, v) ->
            if (v.isNotBlank()) {
                cookieStore.putCookie("xiaomi.com", k, v)
                cookieStore.putCookie("mi.com", k, v)
            }
        }

        val client = buildClient()
        return@withContext runCatching {
            // Try serviceLogin silently using the freshly verified WebView passToken cookies
            val resumeResult = resumeServiceLoginAfter2FA(client)
            if (resumeResult is XiaomiAuthState.Authenticated) {
                resumeResult
            } else if (userId.isNotBlank() && serviceToken.isNotBlank()) {
                val session = XiaomiSession(
                    userId = userId,
                    cUserId = cUserId,
                    ssecurity = "",
                    serviceToken = serviceToken,
                    passToken = passToken,
                    deviceId = deviceId,
                    region = "i2",
                    email = pendingEmail
                )
                XiaomiAuthState.Authenticated(
                    session = session,
                    devices = emptyList(),
                    message = "Signed in via browser (userId $userId). Session encrypted."
                )
            } else {
                resumeResult
            }
        }.getOrElse { err ->
            ConnectionTraceLog.error(TraceTag.AUTH, "WebView cookie completion failed", err)
            XiaomiAuthState.Error(err.message ?: "Could not finalize browser sign-in.")
        }
    }

    /**
     * Finalizes login after Xiaomi's long-polling endpoint resolves with userId/ssecurity/passToken/location.
     * Reuses the exact STS exchange + clientSign + RC4 device_list path.
     */
    suspend fun completeFromLongPolling(
        userId: String,
        cUserId: String,
        ssecurity: String,
        passToken: String,
        nonce: String,
        location: String,
        lpCookies: List<Pair<String, String>> = emptyList()
    ): XiaomiAuthState = withContext(Dispatchers.IO) {
        cookieStore.clear()
        seedDefaultCookies()
        lpCookies.forEach { (k, v) ->
            // Only carry passport cookies onto xiaomi.com so they never shadow STS serviceToken on mi.com
            if (v.isNotBlank() && k != "serviceToken" && k != "yetAnotherServiceToken") {
                cookieStore.putCookie("xiaomi.com", k, v)
            }
        }
        if (passToken.isNotBlank()) {
            cookieStore.putCookie("xiaomi.com", "passToken", passToken)
        }
        if (userId.isNotBlank()) {
            cookieStore.putCookie("xiaomi.com", "userId", userId)
        }
        if (cUserId.isNotBlank()) {
            cookieStore.putCookie("xiaomi.com", "cUserId", cUserId)
        }
        val client = buildClient()
        runCatching {
            finalizeStsAndFetchDevices(
                client = client,
                userId = userId,
                cUserId = cUserId,
                ssecurity = ssecurity,
                passToken = passToken,
                nonce = nonce,
                location = location
            )
        }.getOrElse { err ->
            ConnectionTraceLog.error(TraceTag.AUTH, "STS exchange after long-polling failed", err)
            XiaomiAuthState.Error(err.message ?: "Failed to exchange Xiaomi STS serviceToken.")
        }
    }

    private fun resumeServiceLoginAfter2FA(client: OkHttpClient): XiaomiAuthState {
        val req = Request.Builder()
            .url("$ACCOUNT_BASE/pass/serviceLogin?sid=xiaomiio&_json=true&_locale=en_IN")
            .get()
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .header("Accept-Language", ACCEPT_LANG)
            .build()
        client.newCall(req).execute().use { resp ->
            val obj = parseXiaomiJson(resp.body?.string().orEmpty())
            val code = obj["code"]?.jsonPrimitive?.intOrNull ?: -1
            val ssecurity = obj["ssecurity"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val userId = obj["userId"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val location = obj["location"]?.jsonPrimitive?.contentOrNull.orEmpty()
            ConnectionTraceLog.info(
                TraceTag.AUTH,
                "resumeServiceLogin HTTP ${resp.code} code=$code hasSsec=${ssecurity.isNotBlank()} hasUid=${userId.isNotBlank()} hasLoc=${location.isNotBlank()} cookies=[${cookieStore.cookieNamesSummary()}]"
            )
            if (code == 0 && ssecurity.isNotBlank() && userId.isNotBlank() && location.isNotBlank()) {
                return finalizeStsAndFetchDevices(
                    client = client,
                    userId = userId,
                    cUserId = obj["cUserId"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    ssecurity = ssecurity,
                    passToken = obj["passToken"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    nonce = obj["nonce"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    location = location
                )
            }
            return XiaomiAuthState.Error(
                mapXiaomiErrorCode(code, obj["desc"]?.jsonPrimitive?.contentOrNull ?: "Verification incomplete. Try Open Verification Page.")
            )
        }
    }

    private fun finalizeStsAndFetchDevices(
        client: OkHttpClient,
        userId: String,
        cUserId: String,
        ssecurity: String,
        passToken: String,
        nonce: String,
        location: String
    ): XiaomiAuthState {
        val safeLocation = resolveAllowedXiaomiUrl(location)
            ?: return XiaomiAuthState.Error("Blocked untrusted STS redirect URL.")

        val clientSignAppended = nonce.isNotBlank() && !safeLocation.contains("clientSign=")
        val stsUrl = if (clientSignAppended) {
            val clientSign = Base64.encodeToString(
                MessageDigest.getInstance("SHA-1")
                    .digest("nonce=$nonce&$ssecurity".toByteArray(Charsets.UTF_8)),
                Base64.NO_WRAP
            )
            val sep = if (safeLocation.contains("?")) "&" else "?"
            "$safeLocation${sep}clientSign=${urlEncode(clientSign)}"
        } else {
            safeLocation
        }

        val resolvedDeviceId = cookieStore.findCookieValue("deviceId").orEmpty().ifBlank { deviceId }
        val miHomeUa = buildMiHomeUserAgent(resolvedDeviceId)
        val stsReq = Request.Builder()
            .url(stsUrl)
            .get()
            .header("User-Agent", miHomeUa)
            .header("Accept-Language", ACCEPT_LANG)
            .build()
        var stsHttpCode = 0
        var stsFinalHost = ""
        var stsSetCookieNames = ""
        client.newCall(stsReq).execute().use { resp ->
            stsHttpCode = resp.code
            stsFinalHost = resp.request.url.host
            stsSetCookieNames = resp.headers("Set-Cookie")
                .map { it.substringBefore("=").trim() }
                .filter { it.isNotBlank() }
                .distinct()
                .sorted()
                .joinToString(",")
            resp.body?.close()
        }

        val apiServiceToken = cookieStore.findCookieValueForHost("api.io.mi.com", "serviceToken").orEmpty()
        val serviceToken = apiServiceToken.ifBlank { cookieStore.findCookieValue("serviceToken").orEmpty() }
        if (serviceToken.isBlank()) {
            ConnectionTraceLog.error(
                TraceTag.AUTH,
                "STS HTTP $stsHttpCode host=$stsFinalHost returned no serviceToken setCookies=[$stsSetCookieNames] allCookies=[${cookieStore.cookieNamesSummary()}]"
            )
            return XiaomiAuthState.Error("STS exchange completed without issuing serviceToken.")
        }

        val resolvedCUserId = cUserId.ifBlank { cookieStore.findCookieValue("cUserId").orEmpty() }
        val resolvedPassToken = passToken.ifBlank { cookieStore.findCookieValue("passToken").orEmpty() }
        val baseSession = XiaomiSession(
            userId = userId,
            cUserId = resolvedCUserId,
            ssecurity = ssecurity,
            serviceToken = serviceToken,
            passToken = resolvedPassToken,
            deviceId = resolvedDeviceId,
            region = "i2",
            email = pendingEmail
        )
        ConnectionTraceLog.ok(
            TraceTag.AUTH,
            "STS HTTP $stsHttpCode host=$stsFinalHost userId=$userId clientSign=$clientSignAppended ssecLen=${ssecurity.length} svc=${ConnectionTraceLog.maskPresence(serviceToken)} setCookies=[$stsSetCookieNames]"
        )

        val fetchRes = runCatching { fetchDeviceListWithRegionFallback(client, baseSession) }
            .onFailure { ConnectionTraceLog.error(TraceTag.AUTH, "device_list failed", it) }
            .getOrNull()
        val finalSession = fetchRes?.session ?: baseSession
        val devices = fetchRes?.devices ?: emptyList()
        val camCount = devices.count { it.model.contains("camera") || it.model.contains("029b06") }
        val regionLabel = finalSession.region.ifBlank { "global" }
        val msg = if (devices.isEmpty()) {
            "Signed in to Xiaomi ($regionLabel, userId $userId). Session encrypted."
        } else {
            "Signed in ($regionLabel, userId $userId) • $camCount camera(s) found (${devices.size} total)."
        }

        return XiaomiAuthState.Authenticated(
            session = finalSession,
            devices = devices,
            message = msg
        )
    }

    /**
     * Refreshes the camera device list using an already-persisted encrypted XiaomiSession.
     * Tries regional Xiaomi hosts in order, and if all return HTTP 401 and passToken exists,
     * performs one silent passToken refresh and retries.
     */
    suspend fun fetchDevicesForSession(session: XiaomiSession): Result<CloudDeviceFetchResult> = withContext(Dispatchers.IO) {
        if (session.ssecurity.isBlank() || session.serviceToken.isBlank()) {
            return@withContext Result.failure(IllegalStateException("Missing ssecurity or serviceToken for device_list."))
        }
        val client = buildClient()
        val firstTry = runCatching { fetchDeviceListWithRegionFallback(client, session) }
        if (firstTry.isSuccess) {
            return@withContext firstTry
        }
        val err = firstTry.exceptionOrNull()
        val looksUnauthorized = isAuthExpiredError(err)
        if (looksUnauthorized && session.passToken.isNotBlank() && session.userId.isNotBlank()) {
            ConnectionTraceLog.warn(TraceTag.AUTH, "device_list auth error across regions; attempting silent passToken refresh…")
            val refreshedRes = refreshSessionWithPassToken(session)
            if (refreshedRes.isSuccess) {
                val refreshed = refreshedRes.getOrThrow()
                val retryClient = buildClient()
                return@withContext runCatching { fetchDeviceListWithRegionFallback(retryClient, refreshed) }
                    .onFailure { ConnectionTraceLog.error(TraceTag.AUTH, "device_list retry after passToken refresh failed", it) }
            }
        }
        firstTry.onFailure { ConnectionTraceLog.error(TraceTag.AUTH, "fetchDevicesForSession failed", it) }
    }

    /**
     * Exchanges an ephemeral X25519 key pair with Xiaomi India /v2/device/miss_get_vendor
     * (falling back to i2.business.smartcamera.api.io.mi.com) using RC4-drop-1024 request signing.
     */
    suspend fun fetchMissVendor(
        session: XiaomiSession,
        did: String,
        model: String,
        deviceToken: String,
        cameraName: String = did
    ): Result<MissVendorInfo> = withContext(Dispatchers.IO) {
        if (session.ssecurity.isBlank() || session.serviceToken.isBlank()) {
            val err = IllegalStateException("Xiaomi session missing ssecurity/serviceToken for miss_get_vendor.")
            ConnectionTraceLog.error(TraceTag.VENDOR, "$cameraName: ${err.message}")
            return@withContext Result.failure(err)
        }

        val keyPair = PureKotlinCodecs.generateEphemeralX25519KeyPair()
        val clientPubHex = PureKotlinCodecs.bytesToHex(keyPair.publicKey)
        val clientPubB64 = Base64.encodeToString(keyPair.publicKey, Base64.NO_WRAP)

        // Generate 16-byte request nonce/key expected by _sync.miss_get_vendor (hex)
        val reqKeyBytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val reqKeyHex = PureKotlinCodecs.bytesToHex(reqKeyBytes)

        // Matches Xiaomi _sync.miss_get_vendor schema (hex public_key, req_key, p2pkey_version=1)
        val extendedNoAppPubJson = buildString {
            append("{")
            append("\"did\":\"").append(did).append("\",")
            append("\"model\":\"").append(model).append("\",")
            append("\"support_vendors\":\"CS2_TUTK_MTP\",")
            append("\"public_key\":\"").append(clientPubHex).append("\",")
            append("\"req_key\":\"").append(reqKeyHex).append("\",")
            append("\"p2pkey_version\":1,")
            append("\"miss_version\":\"3.2.7.0\"")
            if (deviceToken.isNotBlank()) {
                append(",\"token\":\"").append(deviceToken).append("\"")
            }
            append("}")
        }
        val extendedHexAppPubJson = buildString {
            append("{")
            append("\"did\":\"").append(did).append("\",")
            append("\"model\":\"").append(model).append("\",")
            append("\"support_vendors\":\"CS2_TUTK_MTP\",")
            append("\"public_key\":\"").append(clientPubHex).append("\",")
            append("\"req_key\":\"").append(reqKeyHex).append("\",")
            append("\"p2pkey_version\":1,")
            append("\"miss_version\":\"3.2.7.0\",")
            append("\"app_pubkey\":\"").append(clientPubHex).append("\"")
            if (deviceToken.isNotBlank()) {
                append(",\"token\":\"").append(deviceToken).append("\"")
            }
            append("}")
        }
        val extendedB64AppPubJson = buildString {
            append("{")
            append("\"did\":\"").append(did).append("\",")
            append("\"model\":\"").append(model).append("\",")
            append("\"support_vendors\":\"CS2_TUTK_MTP\",")
            append("\"public_key\":\"").append(clientPubHex).append("\",")
            append("\"req_key\":\"").append(reqKeyHex).append("\",")
            append("\"p2pkey_version\":1,")
            append("\"miss_version\":\"3.2.7.0\",")
            append("\"app_pubkey\":\"").append(clientPubB64).append("\"")
            if (deviceToken.isNotBlank()) {
                append(",\"token\":\"").append(deviceToken).append("\"")
            }
            append("}")
        }
        val payloadVariants = listOf(
            "ext_hex_apppub" to extendedHexAppPubJson,
            "ext_b64_apppub" to extendedB64AppPubJson
        )

        val client = buildClient()
        val regions = orderedRegionsForSession(session.region)
        val endpoints = buildList {
            for (r in regions) {
                val apiBase = apiBaseUrlForRegion(r)
                val camBase = smartCameraBaseUrlForRegion(r)
                add(apiBase to "/app/v2/device/miss_get_vendor")
                add(camBase to "/app/v2/device/miss_get_vendor")
            }
            val primaryCamBase = smartCameraBaseUrlForRegion(regions.first())
            add(primaryCamBase to "/miot/camera/app/v2/get_p2p_info")
        }.distinct()

        var lastError: Throwable? = null
        for ((host, fullPath) in endpoints) {
            val signPath = fullPath.removePrefix("/app")
            val attempt = runCatching {
                ConnectionTraceLog.info(TraceTag.VENDOR, "$cameraName: POST $host$fullPath (did=$did, x25519=32B, reqKey=${reqKeyHex.length}ch)")
                var chosenVariant = payloadVariants.first().first
                var respObj: JsonObject? = null
                var code = -1
                var resultObj: JsonObject? = null
                for ((variantName, payloadJson) in payloadVariants) {
                    val candidateResp = executeRc4Post(client, session, host, fullPath, signPath, payloadJson)
                    val candidateCode = candidateResp["code"].safeIntOrNull() ?: -1
                    val candidateResult = candidateResp["result"] as? JsonObject
                    chosenVariant = variantName
                    respObj = candidateResp
                    code = candidateCode
                    resultObj = candidateResult
                    if (candidateCode == 0 && candidateResult != null) break
                    ConnectionTraceLog.info(TraceTag.VENDOR, "$cameraName: vendor variant $variantName code=$candidateCode")
                }
                val finalResp = respObj ?: throw IllegalStateException("Empty miss_get_vendor response")
                val topKeys = finalResp.keys.sorted()
                val msg = finalResp["message"].safeStringOrNull().orEmpty()

                if (code != 0 || resultObj == null) {
                    ConnectionTraceLog.warn(
                        TraceTag.VENDOR,
                        "$cameraName: $host$fullPath -> code=$code msg=$msg keys=$topKeys"
                    )
                    throw IllegalStateException("miss_get_vendor code=$code ($msg) keys=$topKeys")
                }

                val resultKeys = resultObj.keys.sorted()
                val shape = describeJsonShape(resultObj)
                ConnectionTraceLog.info(TraceTag.VENDOR, "$cameraName: $host$fullPath code=0 variant=$chosenVariant resultShape=$shape")

                val vendorObj = resultObj["vendor"] as? JsonObject
                val nestedObjects = listOfNotNull(
                    resultObj,
                    resultObj["vendor_params"] as? JsonObject,
                    vendorObj,
                    vendorObj?.get("vendor_params") as? JsonObject,
                    resultObj["p2p_info"] as? JsonObject,
                    resultObj["data"] as? JsonObject
                )

                fun findStr(vararg keys: String): String {
                    for (obj in nestedObjects) {
                        for (k in keys) {
                            val v = obj[k].safeStringOrNull()
                            if (!v.isNullOrBlank()) return v
                        }
                    }
                    return ""
                }

                fun findInt(vararg keys: String): Int? {
                    for (obj in nestedObjects) {
                        for (k in keys) {
                            val v = obj[k].safeIntOrNull()
                            if (v != null && v > 0) return v
                        }
                    }
                    return null
                }

                // Xiaomi MISS vendor enum: 1=tutk, 3=mtp, 4/5=cs2 (or string "cs2"/"tutk")
                val vendorNum = vendorObj?.get("vendor").safeIntOrNull()
                    ?: resultObj["vendor"].safeIntOrNull()
                val rawVendorStr = findStr("vendor_name", "name", "vendor")
                val vendor = when {
                    rawVendorStr.contains("cs2", ignoreCase = true) -> "cs2"
                    rawVendorStr.contains("tutk", ignoreCase = true) -> "tutk"
                    rawVendorStr.contains("mtp", ignoreCase = true) -> "mtp"
                    vendorNum == 4 || vendorNum == 5 -> "cs2"
                    vendorNum == 1 -> "tutk"
                    vendorNum == 3 -> "mtp"
                    rawVendorStr.isNotBlank() && rawVendorStr.toIntOrNull() == null -> rawVendorStr.lowercase(Locale.US)
                    resultObj["cs2"] is JsonObject -> "cs2"
                    else -> "cs2"
                }

                // Check vendor-named sub-object too (e.g. result.vendor.vendor_params.cs2 or result.cs2)
                val vendorSubObj = (vendorObj?.get("vendor_params") as? JsonObject)?.get(vendor) as? JsonObject
                    ?: (resultObj["vendor_params"] as? JsonObject)?.get(vendor) as? JsonObject
                    ?: resultObj[vendor] as? JsonObject
                    ?: vendorObj?.get(vendor) as? JsonObject
                val allObjects = if (vendorSubObj != null) nestedObjects + vendorSubObj else nestedObjects

                fun findStrDeep(vararg keys: String): String {
                    for (obj in allObjects) {
                        for (k in keys) {
                            val v = obj[k].safeStringOrNull()
                            if (!v.isNullOrBlank()) return v
                        }
                    }
                    return ""
                }

                val p2pId = findStrDeep("p2p_id", "p2pid", "p2pId", "uid", "did_str")
                val crcKey = findStrDeep("crc_key", "crcKey")
                val license = findStrDeep("license", "p2p_license")
                val initString = findStrDeep("init_string", "initString")
                val expiresEpochSec = allObjects.firstNotNullOfOrNull { obj ->
                    val el = obj["expires"]
                    if (el is JsonPrimitive) el.longOrNull ?: el.contentOrNull?.toLongOrNull() else null
                } ?: 0L
                val port = findInt("port", "lan_port", "p2p_port") ?: 32108
                val camHost = findStrDeep("ip", "host", "localip", "local_ip")

                val devPubRaw = findStrDeep(
                    "device_public_key",
                    "device_public",
                    "dev_public_key",
                    "public_key",
                    "pub_key",
                    "device_pubkey"
                )
                val signRaw = findStrDeep("sign", "signature", "device_sign", "auth_sign")

                val devPubBytes = decodeKeyMaterial(devPubRaw)
                val signBytes = decodeKeyMaterial(signRaw)

                val sessionKey = if (devPubBytes.size == 32) {
                    val shared = PureKotlinCodecs.x25519SharedSecret(keyPair.privateKey, devPubBytes)
                    PureKotlinCodecs.deriveMissSessionKey(shared, keyPair.publicKey, devPubBytes, signBytes)
                } else {
                    PureKotlinCodecs.sha256(keyPair.publicKey + did.toByteArray(Charsets.UTF_8) + signBytes)
                }

                ConnectionTraceLog.ok(
                    TraceTag.VENDOR,
                    "$cameraName: OK vendor=$vendor(enum=${vendorNum ?: "?"}) p2pid=${p2pId.ifBlank { "none" }} crcLen=${crcKey.length} licLen=${license.length} initLen=${initString.length} exp=$expiresEpochSec port=$port devPub=${devPubBytes.size}B sign=${signBytes.size}B sessionKey=${sessionKey.size}B"
                )

                MissVendorInfo(
                    did = did,
                    vendor = vendor,
                    p2pId = p2pId,
                    port = port,
                    host = camHost,
                    devicePublicKey = devPubBytes,
                    sign = signBytes,
                    clientPublicKey = keyPair.publicKey,
                    clientPrivateKey = keyPair.privateKey,
                    missSessionKey = sessionKey,
                    rawFieldKeys = resultKeys,
                    crcKey = crcKey,
                    license = license,
                    initString = initString,
                    reqKeyHex = reqKeyHex,
                    expiresEpochSec = expiresEpochSec
                )
            }
            if (attempt.isSuccess) {
                return@withContext attempt
            } else {
                lastError = attempt.exceptionOrNull()
                ConnectionTraceLog.warn(TraceTag.VENDOR, "$cameraName: fallback after ${lastError?.message}")
            }
        }

        Result.failure(lastError ?: IllegalStateException("All miss_get_vendor endpoints failed."))
    }

    private fun JsonElement?.safeStringOrNull(): String? = when (this) {
        is JsonPrimitive -> contentOrNull
        else -> null
    }

    private fun JsonElement?.safeIntOrNull(): Int? = when (this) {
        is JsonPrimitive -> intOrNull ?: contentOrNull?.toIntOrNull()
        else -> null
    }

    /**
     * Produces a redacted schema summary of a JSON object (keys, types, and lengths only — zero secret values).
     */
    private fun describeJsonShape(obj: JsonObject, depth: Int = 0): String {
        if (depth > 2) return "obj(${obj.size})"
        return obj.entries.sortedBy { it.key }.joinToString(prefix = "{", postfix = "}", separator = ", ") { (k, v) ->
            val desc = when (v) {
                is JsonObject -> describeJsonShape(v, depth + 1)
                is JsonArray -> "arr(${v.size})"
                is JsonPrimitive -> if (v.isString) "str(${v.content.length})" else "num"
            }
            "$k:$desc"
        }
    }

    private fun decodeKeyMaterial(raw: String): ByteArray {
        val clean = raw.trim()
        if (clean.isEmpty()) return ByteArray(0)
        PureKotlinCodecs.hexToBytesOrNull(clean)?.let {
            if (it.isNotEmpty() && (it.size == 32 || it.size == 64 || clean.length >= 32)) return it
        }
        return runCatching { Base64.decode(clean, Base64.DEFAULT) }.getOrDefault(ByteArray(0))
    }

    /**
     * Pure-Kotlin RC4-drop-1024 + SHA-256 signed POST discovering cameras via Xiaomi
     * /app/v2/home/device_list_page (with pagination and fallback to /app/home/device_list).
     * Probes regional clusters in order ([session.region, "i2", "in", "sg", "global"]).
     */
    private fun fetchDeviceListWithRegionFallback(
        client: OkHttpClient,
        session: XiaomiSession
    ): CloudDeviceFetchResult {
        val regions = orderedRegionsForSession(session.region)
        val endpoints = listOf(
            "/v2/home/device_list_page" to "device_list_page",
            "/home/device_list" to "device_list"
        )

        var lastError: Throwable? = null
        var firstEmptySuccess: CloudDeviceFetchResult? = null

        for (region in regions) {
            val baseUrl = apiBaseUrlForRegion(region)
            val regionLabel = region.ifBlank { "global" }
            for ((path, label) in endpoints) {
                val attempt = runCatching {
                    fetchAllDevicesAtEndpoint(client, session, baseUrl, path, label, regionLabel)
                }

                if (attempt.isSuccess) {
                    val parsed = attempt.getOrThrow()
                    val updatedSession = session.copy(region = region.ifBlank { "global" })
                    if (parsed.isNotEmpty()) {
                        val cams = parsed.filter { it.model.contains("camera") || it.model.contains("029b06") }
                        ConnectionTraceLog.ok(
                            TraceTag.AUTH,
                            "$label OK [$regionLabel]: ${parsed.size} total, ${cams.size} cam(s): " +
                                cams.joinToString { "${it.name}(did=${it.did},ip=${it.localIp.ifBlank { "?" }},online=${it.isOnline},tok=${ConnectionTraceLog.maskPresence(it.token)})" }
                        )
                        return CloudDeviceFetchResult(session = updatedSession, devices = parsed)
                    }
                    ConnectionTraceLog.info(TraceTag.AUTH, "$label [$regionLabel] returned 0 devices; checking next…")
                    if (firstEmptySuccess == null) {
                        firstEmptySuccess = CloudDeviceFetchResult(session = updatedSession, devices = emptyList())
                    }
                    // No need to fall back to legacy endpoint on the same region if v2 succeeded with 0 devices
                    break
                } else {
                    val err = attempt.exceptionOrNull()
                    lastError = err
                    ConnectionTraceLog.warn(TraceTag.AUTH, "$label [$regionLabel] failed: ${err?.message}")
                    if (isAuthExpiredError(err)) {
                        // Auth expired applies across endpoints in this region; skip legacy fallback noise
                        break
                    }
                }
            }
        }

        if (firstEmptySuccess != null) {
            ConnectionTraceLog.warn(
                TraceTag.AUTH,
                "device_list returned 0 devices on all checked regions (${regions.joinToString { it.ifBlank { "global" } }})"
            )
            return firstEmptySuccess
        }
        throw lastError ?: IllegalStateException("All Xiaomi device_list regional endpoints failed.")
    }

    private fun fetchAllDevicesAtEndpoint(
        client: OkHttpClient,
        session: XiaomiSession,
        baseUrl: String,
        path: String,
        label: String,
        regionLabel: String
    ): List<XiaomiCloudDevice> {
        val isPagedV2 = path == "/v2/home/device_list_page"
        val collected = linkedMapOf<String, XiaomiCloudDevice>()
        var startDid = ""
        var page = 0
        val maxPages = if (isPagedV2) 5 else 1

        while (page < maxPages) {
            page++
            val dataJson = if (isPagedV2) {
                buildString {
                    append("""{"getVirtualModel":false,"getHuamiDevices":0,"get_split_device":false,"support_smart_home":true,"limit":200""")
                    if (startDid.isNotBlank()) {
                        append(""","start_did":"""").append(startDid).append("\"")
                    }
                    append("}")
                }
            } else {
                """{"getVirtualModel":false,"getHuamiDevices":0}"""
            }

            val root = try {
                executeRc4Post(
                    client = client,
                    session = session,
                    baseUrl = baseUrl,
                    fullPath = "/app$path",
                    signPath = path,
                    dataJson = dataJson
                )
            } catch (io: java.io.IOException) {
                ConnectionTraceLog.warn(TraceTag.AUTH, "$label [$regionLabel] transient IO (${io.message}); retrying once…")
                Thread.sleep(450L)
                executeRc4Post(
                    client = client,
                    session = session,
                    baseUrl = baseUrl,
                    fullPath = "/app$path",
                    signPath = path,
                    dataJson = dataJson
                )
            }

            val code = root["code"].safeIntOrNull() ?: -1
            val msg = root["message"].safeStringOrNull().orEmpty()
            if (code != 0) {
                throw IllegalStateException("code=$code ($msg) on $baseUrl/app$path")
            }

            val resultObj = root["result"] as? JsonObject
            val listArr = resultObj?.get("list") as? JsonArray
            if (listArr == null) {
                ConnectionTraceLog.warn(TraceTag.AUTH, "$label [$regionLabel] returned no result.list (code=$code)")
                break
            }

            for (el in listArr) {
                val obj = el as? JsonObject ?: continue
                val did = obj["did"].safeStringOrNull() ?: continue
                collected[did] = XiaomiCloudDevice(
                    did = did,
                    name = obj["name"].safeStringOrNull().orEmpty(),
                    model = obj["model"].safeStringOrNull().orEmpty(),
                    localIp = obj["localip"].safeStringOrNull().orEmpty(),
                    token = obj["token"].safeStringOrNull().orEmpty(),
                    isOnline = (obj["isOnline"] as? JsonPrimitive)?.booleanOrNull == true
                )
            }

            if (!isPagedV2) break
            val hasMore = (resultObj["has_more"] as? JsonPrimitive)?.booleanOrNull == true
            val nextStartDid = resultObj["next_start_did"].safeStringOrNull().orEmpty()
            if (!hasMore || nextStartDid.isBlank() || nextStartDid == startDid) break
            startDid = nextStartDid
        }

        return collected.values.toList()
    }

    private fun orderedRegionsForSession(currentRegion: String): List<String> {
        val normalized = when (currentRegion.lowercase(Locale.US).trim()) {
            "global", "cn" -> ""
            "i2", "in", "sg" -> currentRegion.lowercase(Locale.US).trim()
            else -> "i2"
        }
        return listOf(normalized, "i2", "in", "sg", "").distinct()
    }

    private fun apiBaseUrlForRegion(region: String): String =
        if (region.isBlank() || region == "global") "https://api.io.mi.com" else "https://$region.api.io.mi.com"

    private fun smartCameraBaseUrlForRegion(region: String): String =
        if (region.isBlank() || region == "global") {
            "https://business.smartcamera.api.io.mi.com"
        } else {
            "https://$region.business.smartcamera.api.io.mi.com"
        }

    private fun executeRc4Post(
        client: OkHttpClient,
        session: XiaomiSession,
        baseUrl: String,
        fullPath: String,
        signPath: String,
        dataJson: String
    ): JsonObject {
        val devId = session.deviceId.ifBlank { deviceId }
        val nonce = generateMiioCloudNonce()
        val signedNonce = computeSignedNonce(session.ssecurity, nonce)

        val params = linkedMapOf("data" to dataJson)
        val rawSig = generateEncSignature("POST", signPath, signedNonce, params)
        params["rc4_hash__"] = rawSig

        val encParams = linkedMapOf<String, String>()
        for ((k, v) in params) {
            encParams[k] = rc4Drop1024TransformBase64(signedNonce, v.toByteArray(Charsets.UTF_8))
        }
        val finalSig = generateEncSignature("POST", signPath, signedNonce, encParams)

        val form = FormBody.Builder()
            .add("signature", finalSig)
            .add("ssecurity", session.ssecurity)
            .add("_nonce", nonce)
            .add("data", encParams["data"].orEmpty())
            .add("rc4_hash__", encParams["rc4_hash__"].orEmpty())
            .build()

        val cookieHeader = buildString {
            append("userId=").append(session.userId)
            append("; yetAnotherServiceToken=").append(session.serviceToken)
            append("; serviceToken=").append(session.serviceToken)
            if (session.cUserId.isNotBlank()) append("; cUserId=").append(session.cUserId)
            append("; PassportDeviceId=").append(devId)
            append("; locale=en_IN")
            append("; timezone=GMT%2B05%3A30")
            append("; is_daylight=0")
            append("; dst_offset=0")
            append("; channel=MI_APP_STORE")
        }

        val req = Request.Builder()
            .url("$baseUrl$fullPath")
            .post(form)
            .header("User-Agent", buildMiHomeUserAgent(devId))
            .header("Accept-Encoding", "identity")
            .header("Accept-Language", ACCEPT_LANG)
            .header("x-xiaomi-protocal-flag-cli", "PROTOCAL-HTTP2")
            .header("MIOT-ENCRYPT-ALGORITHM", "ENCRYPT-RC4")
            .header("Cookie", cookieHeader)
            .build()

        val clockMin = (System.currentTimeMillis() / 60_000L).toInt()
        return client.newCall(req).execute().use { resp ->
            val rawBody = resp.body?.string().orEmpty()
            if (!resp.isSuccessful || rawBody.isBlank()) {
                ConnectionTraceLog.warn(
                    TraceTag.AUTH,
                    "RC4 POST HTTP ${resp.code} $baseUrl$fullPath signPath=$signPath uid=${session.userId} ssecLen=${session.ssecurity.length} svcLen=${session.serviceToken.length} devIdLen=${devId.length} clockMin=$clockMin body=${rawBody.take(120)}"
                )
                throw IllegalStateException("HTTP ${resp.code} on $baseUrl$fullPath (body=${rawBody.take(120)})")
            }
            val trimmed = rawBody.trim()
            val plainText = if (trimmed.startsWith("{")) {
                trimmed
            } else {
                rc4Drop1024DecryptBase64(signedNonce, trimmed).toString(Charsets.UTF_8)
            }
            if (!plainText.trimStart().startsWith("{")) {
                throw IllegalStateException("Unexpected non-JSON response on $fullPath (${plainText.take(64)})")
            }
            json.parseToJsonElement(plainText).jsonObject
        }
    }

    private fun parseXiaomiJson(raw: String): JsonObject {
        val cleaned = raw.trim().removePrefix(START_PREFIX).trim()
        return if (cleaned.startsWith("{")) {
            json.parseToJsonElement(cleaned).jsonObject
        } else {
            JsonObject(emptyMap())
        }
    }

    private fun fetchBytes(client: OkHttpClient, url: String): ByteArray {
        val req = Request.Builder().url(url).get().header("User-Agent", USER_AGENT).build()
        return client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Captcha fetch HTTP ${resp.code}")
            resp.body?.bytes() ?: ByteArray(0)
        }
    }

    private fun seedDefaultCookies() {
        cookieStore.putCookie("xiaomi.com", "sdkVersion", "accountsdk-18.8.15")
        cookieStore.putCookie("xiaomi.com", "deviceId", deviceId)
        cookieStore.putCookie("xiaomi.com", "uLocale", "en_IN")
    }

    private fun mapXiaomiErrorCode(code: Int, serverDesc: String): String {
        val normalized = translateXiaomiMessage(serverDesc)
        return when (code) {
            70016 -> "Incorrect Mi Account email/ID or password."
            70014 -> "Incorrect or expired verification code. Check the latest OTP or tap Resend Code."
            87001 -> "Incorrect captcha code. Please try again."
            70002 -> "Invalid login parameters. Check your email or Mi ID."
            21327 -> "Verification ticket expired. Request a new code."
            20031 -> "Account requires browser verification. Use Browser Sign-In."
            else -> normalized.ifBlank { "Xiaomi sign-in failed (code $code). Try Browser Sign-In." }
        }
    }

    private fun translateXiaomiMessage(raw: String): String {
        val trimmed = raw.trim()
        return when {
            trimmed.contains("验证码错误") -> "Incorrect or expired verification code. Check the latest OTP or tap Resend Code."
            trimmed.contains("验证码已过期") || trimmed.contains("过期") -> "Verification code expired. Please tap Resend Code."
            trimmed.contains("频率") || trimmed.contains("频繁") -> "Too many attempts. Wait a minute and try again."
            trimmed.contains("参数错误") -> "Invalid verification request. Please tap Open Verification Page."
            trimmed.contains("密码") -> "Incorrect Mi Account password."
            else -> trimmed
        }
    }

    private fun appendQueryParamIfMissing(url: String, key: String, value: String): String {
        val parsed = url.toHttpUrlOrNull() ?: return url
        if (parsed.queryParameter(key) != null) return url
        return parsed.newBuilder().addQueryParameter(key, value).build().toString()
    }

    private fun generateDeviceId(): String {
        val chars = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        val rng = SecureRandom()
        return (1..16).map { chars[rng.nextInt(chars.length)] }.joinToString("")
    }

    private fun generateMiioCloudNonce(): String {
        val buf = ByteArray(12)
        SecureRandom().nextBytes(buf)
        val minutes = (System.currentTimeMillis() / 60_000L).toInt()
        ByteBuffer.wrap(buf, 8, 4).order(ByteOrder.BIG_ENDIAN).putInt(minutes)
        return Base64.encodeToString(buf, Base64.NO_WRAP)
    }

    private fun computeSignedNonce(ssecurity: String, nonce: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(Base64.decode(ssecurity, Base64.DEFAULT))
        md.update(Base64.decode(nonce, Base64.DEFAULT))
        return Base64.encodeToString(md.digest(), Base64.NO_WRAP)
    }

    private fun generateEncSignature(
        method: String,
        path: String,
        signedNonce: String,
        params: Map<String, String>
    ): String {
        val parts = mutableListOf(method.uppercase(Locale.US), path)
        params.toSortedMap().forEach { (k, v) -> parts.add("$k=$v") }
        parts.add(signedNonce)
        val raw = parts.joinToString("&").toByteArray(Charsets.UTF_8)
        return Base64.encodeToString(MessageDigest.getInstance("SHA-1").digest(raw), Base64.NO_WRAP)
    }

    /**
     * Pure-Kotlin RC4 cipher discarding the first 1024 keystream bytes (no JCE provider dependency).
     */
    private fun rc4Drop1024(key: ByteArray, input: ByteArray): ByteArray {
        val s = IntArray(256) { it }
        var j = 0
        for (i in 0 until 256) {
            j = (j + s[i] + (key[i % key.size].toInt() and 0xFF)) and 0xFF
            val tmp = s[i]; s[i] = s[j]; s[j] = tmp
        }
        var i = 0
        j = 0
        // Drop first 1024 keystream bytes per Xiaomi MIOT-ENCRYPT-ALGORITHM spec
        repeat(1024) {
            i = (i + 1) and 0xFF
            j = (j + s[i]) and 0xFF
            val tmp = s[i]; s[i] = s[j]; s[j] = tmp
        }
        val out = ByteArray(input.size)
        for (k in input.indices) {
            i = (i + 1) and 0xFF
            j = (j + s[i]) and 0xFF
            val tmp = s[i]; s[i] = s[j]; s[j] = tmp
            val keystreamByte = s[(s[i] + s[j]) and 0xFF]
            out[k] = ((input[k].toInt() and 0xFF) xor keystreamByte).toByte()
        }
        return out
    }

    private fun rc4Drop1024TransformBase64(signedNonce: String, data: ByteArray): String {
        val key = Base64.decode(signedNonce, Base64.DEFAULT)
        return Base64.encodeToString(rc4Drop1024(key, data), Base64.NO_WRAP)
    }

    private fun rc4Drop1024DecryptBase64(signedNonce: String, base64Data: String): ByteArray {
        val key = Base64.decode(signedNonce, Base64.DEFAULT)
        return rc4Drop1024(key, Base64.decode(base64Data.trim(), Base64.DEFAULT))
    }

    private fun md5Hex(input: String): String =
        MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun urlEncode(value: String): String = URLEncoder.encode(value, "UTF-8")

    companion object {
        const val ACCOUNT_BASE = "https://account.xiaomi.com"
        const val WEB_LOGIN_URL = "https://account.xiaomi.com/pass/serviceLogin?sid=xiaomiio&_locale=en_IN"
        private const val START_PREFIX = "&&&START&&&"
        private const val USER_AGENT = "Android-7.1.1-1.0.0-ONEPLUS A3010-136-MIBOT APP/xiaomi.smarthome APPV/62830"
        private const val ACCEPT_LANG = "en-IN,en;q=0.9"

        fun buildMiHomeUserAgent(deviceId: String): String =
            "Android-7.1.1-1.0.0-ONEPLUS A3010-136-${deviceId.ifBlank { "MIBOT" }} APP/xiaomi.smarthome APPV/62830"

        val ALLOWED_HOSTS_SUFFIXES = listOf(
            "xiaomi.com",
            "mi.com",
            "mi-img.com",
            "xiaomi.net"
        )

        fun isAllowedXiaomiHost(host: String?): Boolean {
            if (host.isNullOrBlank()) return false
            val h = host.lowercase(Locale.US)
            return ALLOWED_HOSTS_SUFFIXES.any { h == it || h.endsWith(".$it") }
        }

        fun isAuthExpiredError(err: Throwable?): Boolean {
            val msg = err?.message.orEmpty()
            return msg.contains("HTTP 401") ||
                msg.contains("auth error", ignoreCase = true) ||
                msg.contains("code=2") ||
                msg.contains("code=3")
        }

        fun resolveAllowedXiaomiUrl(raw: String): String? {
            val full = when {
                raw.startsWith("https://", ignoreCase = true) -> raw
                raw.startsWith("/") -> "$ACCOUNT_BASE$raw"
                else -> return null
            }
            val parsed = full.toHttpUrlOrNull() ?: return null
            if (parsed.scheme != "https") return null
            return if (isAllowedXiaomiHost(parsed.host)) full else null
        }
    }
}

private class InMemoryXiaomiCookieJar : CookieJar {
    private val cookies = mutableMapOf<String, MutableList<Cookie>>()

    @Synchronized
    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        for (incoming in cookies) {
            val domainKey = incoming.domain.lowercase(Locale.US).removePrefix(".").ifBlank { url.host.lowercase(Locale.US) }
            val list = this.cookies.getOrPut(domainKey) { mutableListOf() }
            list.removeAll { it.name == incoming.name }
            if (incoming.value.isNotEmpty() && incoming.expiresAt > System.currentTimeMillis()) {
                list.add(incoming)
            }
        }
    }

    @Synchronized
    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val reqHost = url.host.lowercase(Locale.US)
        val matched = mutableListOf<Cookie>()
        // Prioritize most-specific domain first so duplicate cookie names resolve accurately
        val sortedEntries = cookies.entries.sortedByDescending { it.key.length }
        for ((domain, list) in sortedEntries) {
            if (reqHost == domain || reqHost.endsWith(".$domain")) {
                matched.addAll(list)
            }
        }
        return matched.distinctBy { it.name }
    }

    @Synchronized
    fun putCookie(domain: String, name: String, value: String) {
        val key = domain.lowercase(Locale.US).removePrefix(".")
        val c = Cookie.Builder()
            .domain(key)
            .path("/")
            .name(name)
            .value(value)
            .secure()
            .build()
        val list = cookies.getOrPut(key) { mutableListOf() }
        list.removeAll { it.name == name }
        list.add(c)
    }

    @Synchronized
    fun findCookieValue(name: String): String? =
        cookies.values.flatten().firstOrNull { it.name == name && it.value.isNotBlank() }?.value

    /**
     * Resolves a cookie by name preferring the most specific matching domain for [host].
     */
    @Synchronized
    fun findCookieValueForHost(host: String, name: String): String? {
        val reqHost = host.lowercase(Locale.US)
        for ((domain, list) in cookies.entries.sortedByDescending { it.key.length }) {
            if (reqHost == domain || reqHost.endsWith(".$domain")) {
                list.firstOrNull { it.name == name && it.value.isNotBlank() }?.value?.let { return it }
            }
        }
        return null
    }

    /**
     * Returns ONLY cookie names for redacted diagnostics — never logs secret values.
     */
    @Synchronized
    fun cookieNamesSummary(): String =
        cookies.values.flatten().map { it.name }.distinct().sorted().joinToString(",")

    @Synchronized
    fun exportDomainCookiePairs(host: String): List<Pair<String, String>> {
        val reqHost = host.lowercase(Locale.US)
        val out = linkedMapOf<String, String>()
        for ((domain, list) in cookies.entries.sortedBy { it.key.length }) {
            if (reqHost == domain || reqHost.endsWith(".$domain")) {
                for (c in list) {
                    if (c.value.isNotBlank()) out[c.name] = c.value
                }
            }
        }
        return out.entries.map { it.key to it.value }
    }

    @Synchronized
    fun clear() = cookies.clear()
}
