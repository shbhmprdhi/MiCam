package com.example.ui.screens

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.net.http.SslError
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Email
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.OpenInBrowser
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Sms
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import com.example.core.protocol.ConnectionTraceLog
import com.example.core.protocol.TraceTag
import com.example.core.protocol.XiaomiAuthState
import com.example.core.protocol.XiaomiCloudAuthClient
import com.example.ui.components.HairlineCard
import com.example.ui.theme.MiCamThemeTokens
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.SansFontFamily
import com.example.ui.theme.WarmBlueAccent

@Composable
fun XiaomiCaptchaDialog(
    state: XiaomiAuthState.CaptchaRequired,
    isLoading: Boolean,
    onSubmitCode: (String) -> Unit,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit
) {
    val colors = MiCamThemeTokens.colors
    var code by remember { mutableStateOf("") }
    val bitmap = remember(state.captchaBytes) {
        runCatching { BitmapFactory.decodeByteArray(state.captchaBytes, 0, state.captchaBytes.size) }.getOrNull()
    }

    Dialog(onDismissRequest = onDismiss) {
        HairlineCard(shapeRadiusDp = 24, modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Security Verification",
                        color = colors.textPrimary,
                        fontFamily = SansFontFamily,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold
                    )
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Rounded.Close, contentDescription = "Close", tint = colors.textPrimary)
                    }
                }

                Text(
                    text = state.message,
                    color = colors.textSecondary,
                    fontFamily = SansFontFamily,
                    fontSize = 13.sp
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(64.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color.White)
                            .border(1.dp, colors.hairline, RoundedCornerShape(12.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        if (bitmap != null) {
                            Image(
                                bitmap = bitmap.asImageBitmap(),
                                contentDescription = "Xiaomi captcha image",
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.fillMaxSize().padding(4.dp)
                            )
                        } else {
                            Text("Captcha unavailable", color = Color.DarkGray, fontSize = 12.sp)
                        }
                    }
                    IconButton(
                        onClick = onRefresh,
                        modifier = Modifier
                            .size(48.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.surfaceSubtle)
                    ) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "Refresh captcha", tint = colors.textPrimary)
                    }
                }

                OutlinedTextField(
                    value = code,
                    onValueChange = { code = it },
                    placeholder = { Text("Enter captcha characters", fontSize = 13.sp) },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = colors.accentPrimary,
                        unfocusedBorderColor = colors.hairline
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("xiaomi_captcha_input")
                )

                Button(
                    onClick = { onSubmitCode(code) },
                    enabled = code.isNotBlank() && !isLoading,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = colors.accentPrimary, contentColor = colors.onAccentPrimary),
                    modifier = Modifier.fillMaxWidth().height(48.dp).testTag("xiaomi_captcha_submit_button")
                ) {
                    if (isLoading) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = colors.onAccentPrimary)
                    } else {
                        Text("Verify Captcha", fontFamily = SansFontFamily, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
fun XiaomiTwoFactorDialog(
    state: XiaomiAuthState.TwoFactorRequired,
    isLoading: Boolean,
    onSendTicket: (Int) -> Unit,
    onVerifyTicket: (Int, String) -> Unit,
    onOpenBrowserCheck: (String) -> Unit,
    onOpenTrace: () -> Unit,
    onDismiss: () -> Unit
) {
    val colors = MiCamThemeTokens.colors
    var selectedFlag by remember(state.selectedFlag) { mutableIntStateOf(state.selectedFlag) }
    var otpCode by remember { mutableStateOf("") }

    Dialog(onDismissRequest = onDismiss) {
        HairlineCard(shapeRadiusDp = 24, modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Rounded.VerifiedUser, null, tint = WarmBlueAccent, modifier = Modifier.size(20.dp))
                        Text(
                            text = "2FA Verification",
                            color = colors.textPrimary,
                            fontFamily = SansFontFamily,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    IconButton(onClick = onOpenTrace, modifier = Modifier.testTag("xiaomi_2fa_trace_button")) {
                        Icon(Icons.Rounded.BugReport, contentDescription = "Open auth trace", tint = colors.textSecondary, modifier = Modifier.size(20.dp))
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Rounded.Close, contentDescription = "Close", tint = colors.textPrimary)
                    }
                }

                // Inline status or OTP error banner (stays open so user never loses active session)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (state.isError) colors.amber.copy(alpha = 0.14f) else colors.surfaceSubtle)
                        .border(
                            1.dp,
                            if (state.isError) colors.amber.copy(alpha = 0.45f) else colors.hairline,
                            RoundedCornerShape(12.dp)
                        )
                        .padding(horizontal = 12.dp, vertical = 9.dp)
                ) {
                    Text(
                        text = state.statusMessage,
                        color = if (state.isError) colors.amber else colors.textSecondary,
                        fontFamily = SansFontFamily,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        fontWeight = if (state.isError) FontWeight.Medium else FontWeight.Normal
                    )
                }

                // Channel Selector (Email vs SMS)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    state.options.forEach { opt ->
                        val active = opt.flag == selectedFlag
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (active) WarmBlueAccent else colors.surfaceSubtle)
                                .border(1.dp, if (active) WarmBlueAccent else colors.hairline, RoundedCornerShape(12.dp))
                                .clickable { selectedFlag = opt.flag }
                                .padding(horizontal = 10.dp, vertical = 10.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center
                            ) {
                                Icon(
                                    imageVector = if (opt.flag == 4) Icons.Rounded.Sms else Icons.Rounded.Email,
                                    contentDescription = null,
                                    tint = if (active) Color.White else colors.textPrimary,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = opt.label,
                                    color = if (active) Color.White else colors.textPrimary,
                                    fontFamily = SansFontFamily,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1
                                )
                            }
                            if (opt.maskedAddress.isNotBlank()) {
                                Text(
                                    text = opt.maskedAddress,
                                    color = if (active) Color.White.copy(alpha = 0.85f) else colors.textTertiary,
                                    fontFamily = MonoFontFamily,
                                    fontSize = 9.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }

                OutlinedButton(
                    onClick = { onSendTicket(selectedFlag) },
                    enabled = !isLoading,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth().height(48.dp).testTag("xiaomi_send_2fa_button")
                ) {
                    Text(
                        text = if (state.ticketSent) "Resend Code" else "Send Verification Code",
                        fontFamily = SansFontFamily,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                OutlinedTextField(
                    value = otpCode,
                    onValueChange = { otpCode = it.filter { ch -> ch.isDigit() }.take(8) },
                    placeholder = { Text("Enter 6-digit code", fontSize = 13.sp) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    shape = RoundedCornerShape(12.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = colors.accentPrimary,
                        unfocusedBorderColor = colors.hairline
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("xiaomi_2fa_code_input")
                )

                Button(
                    onClick = { onVerifyTicket(selectedFlag, otpCode) },
                    enabled = otpCode.length >= 4 && !isLoading,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = colors.accentPrimary, contentColor = colors.onAccentPrimary),
                    modifier = Modifier.fillMaxWidth().height(48.dp).testTag("xiaomi_verify_2fa_button")
                ) {
                    if (isLoading) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = colors.onAccentPrimary)
                    } else {
                        Text("Verify & Sign In", fontFamily = SansFontFamily, fontWeight = FontWeight.SemiBold)
                    }
                }

                // Always offer scoped HTTPS browser verification fallback
                OutlinedButton(
                    onClick = { onOpenBrowserCheck(state.notificationUrl) },
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth().height(48.dp).testTag("xiaomi_open_browser_2fa_button")
                ) {
                    Icon(Icons.Rounded.OpenInBrowser, null, modifier = Modifier.size(17.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Open Verification Page", fontFamily = SansFontFamily, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                }
            }
        }
    }
}

/**
 * Full-screen in-window Compose overlay for Xiaomi Passport WebView sign-in / 2FA fallback.
 * Rendered directly inside the Activity window (NOT a separate Dialog window) to prevent
 * MIUI/Chromium hardware compositor black-surface bugs.
 *
 * Strictly allows only HTTPS requests to *.xiaomi.com / *.mi.com / *.mi-img.com / *.xiaomi.net.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun XiaomiWebAuthOverlay(
    initialUrl: String,
    seedCookies: List<Pair<String, String>>,
    onCookiesCaptured: (cookieHeader: String, userId: String, serviceToken: String) -> Unit,
    onOpenTrace: () -> Unit,
    onDismiss: () -> Unit
) {
    val colors = MiCamThemeTokens.colors
    var capturedOnce by remember { mutableStateOf(false) }
    var progress by remember { mutableIntStateOf(0) }
    var currentHost by remember { mutableStateOf("account.xiaomi.com") }
    var loadError by remember { mutableStateOf<String?>(null) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    val safeStartUrl = remember(initialUrl) {
        val allowed = XiaomiCloudAuthClient.resolveAllowedXiaomiUrl(initialUrl)
            ?: XiaomiCloudAuthClient.WEB_LOGIN_URL
        if (allowed.contains("_locale=")) allowed else {
            val sep = if (allowed.contains("?")) "&" else "?"
            "$allowed${sep}_locale=en_IN"
        }
    }

    BackHandler(onBack = {
        val wv = webViewRef
        if (wv != null && wv.canGoBack()) {
            wv.goBack()
        } else {
            onDismiss()
        }
    })

    DisposableEffect(Unit) {
        onDispose {
            runCatching {
                webViewRef?.stopLoading()
                webViewRef?.destroy()
                webViewRef = null
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.canvas)
            .windowInsetsPadding(WindowInsets.safeDrawing)
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Header bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.surface)
                    .padding(start = 16.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Xiaomi Account Verification",
                        color = colors.textPrimary,
                        fontFamily = SansFontFamily,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "$currentHost • HTTPS only",
                        color = colors.emerald,
                        fontFamily = MonoFontFamily,
                        fontSize = 10.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(
                    onClick = onOpenTrace,
                    modifier = Modifier.testTag("xiaomi_webview_trace_button")
                ) {
                    Icon(Icons.Rounded.BugReport, contentDescription = "Open auth trace", tint = colors.textSecondary, modifier = Modifier.size(20.dp))
                }
                IconButton(
                    onClick = {
                        loadError = null
                        webViewRef?.reload()
                    },
                    modifier = Modifier.testTag("xiaomi_webview_reload_button")
                ) {
                    Icon(Icons.Rounded.Refresh, contentDescription = "Reload page", tint = colors.textPrimary)
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.testTag("xiaomi_webview_close_button")
                ) {
                    Icon(Icons.Rounded.Close, contentDescription = "Close", tint = colors.textPrimary)
                }
            }

            if (progress in 1..99) {
                LinearProgressIndicator(
                    progress = { progress / 100f },
                    color = WarmBlueAccent,
                    trackColor = colors.surfaceSubtle,
                    modifier = Modifier.fillMaxWidth().height(3.dp)
                )
            } else {
                Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(colors.hairline))
            }

            // WebView container with explicit white background & MATCH_PARENT layout params
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .background(Color.White)
            ) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        val cookieManager = CookieManager.getInstance()
                        cookieManager.setAcceptCookie(true)
                        // Seed existing session cookies (e.g., identity_session / deviceId) if switching from native 2FA
                        seedCookies.forEach { (k, v) ->
                            if (v.isNotBlank()) {
                                cookieManager.setCookie("https://account.xiaomi.com", "$k=$v; Path=/; Secure")
                            }
                        }
                        cookieManager.flush()

                        WebView(ctx).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                            setBackgroundColor(android.graphics.Color.WHITE)
                            visibility = View.VISIBLE

                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            @Suppress("DEPRECATION")
                            settings.databaseEnabled = true
                            settings.loadWithOverviewMode = true
                            settings.useWideViewPort = true
                            settings.javaScriptCanOpenWindowsAutomatically = false
                            settings.setSupportMultipleWindows(false)
                            settings.allowFileAccess = false
                            settings.allowContentAccess = false
                            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                            settings.cacheMode = WebSettings.LOAD_DEFAULT
                            settings.builtInZoomControls = true
                            settings.displayZoomControls = false

                            cookieManager.setAcceptThirdPartyCookies(this, true)

                            webChromeClient = object : WebChromeClient() {
                                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                    progress = newProgress
                                }

                                override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                                    if (consoleMessage?.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                                        ConnectionTraceLog.warn(
                                            TraceTag.AUTH,
                                            "WebView JS error: ${consoleMessage.message().take(120)}"
                                        )
                                    }
                                    return true
                                }
                            }

                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                    val uri = request?.url ?: return true
                                    val scheme = uri.scheme?.lowercase().orEmpty()
                                    val host = uri.host.orEmpty()
                                    if (scheme != "https" || !XiaomiCloudAuthClient.isAllowedXiaomiHost(host)) {
                                        ConnectionTraceLog.warn(
                                            TraceTag.AUTH,
                                            "WebView blocked redirect scheme=$scheme host=$host"
                                        )
                                        return true
                                    }
                                    return false
                                }

                                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                    super.onPageStarted(view, url, favicon)
                                    loadError = null
                                    val host = url?.let { runCatching { Uri.parse(it).host }.getOrNull() }
                                    if (!host.isNullOrBlank()) currentHost = host
                                    ConnectionTraceLog.info(TraceTag.AUTH, "WebView loading host=${host ?: "?"}")
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    super.onPageFinished(view, url)
                                    progress = 100
                                    if (capturedOnce || url.isNullOrBlank()) return

                                    cookieManager.flush()
                                    val stsCookies = cookieManager.getCookie("https://sts.api.io.mi.com").orEmpty()
                                    val i2Cookies = cookieManager.getCookie("https://i2.api.io.mi.com").orEmpty()
                                    val acctCookies = cookieManager.getCookie("https://account.xiaomi.com").orEmpty()
                                    val miCookies = cookieManager.getCookie("https://mi.com").orEmpty()
                                    val combined = listOf(stsCookies, i2Cookies, acctCookies, miCookies)
                                        .filter { it.isNotBlank() }
                                        .joinToString("; ")

                                    val serviceToken = extractCookieValue(stsCookies, "serviceToken")
                                        .ifBlank { extractCookieValue(i2Cookies, "serviceToken") }
                                        .ifBlank { extractCookieValue(combined, "serviceToken") }
                                    val passToken = extractCookieValue(acctCookies, "passToken")
                                        .ifBlank { extractCookieValue(combined, "passToken") }
                                    val userId = extractCookieValue(combined, "userId")

                                    val isSuccessRedirect = url.contains("sts.api.io.mi.com", ignoreCase = true) ||
                                        url.contains("api.io.mi.com", ignoreCase = true) ||
                                        url.contains("account.xiaomi.com/pass/user", ignoreCase = true) ||
                                        url.contains("account.xiaomi.com/fe/service/account", ignoreCase = true)

                                    if (userId.isNotBlank() && (serviceToken.isNotBlank() || (passToken.isNotBlank() && isSuccessRedirect))) {
                                        capturedOnce = true
                                        ConnectionTraceLog.ok(
                                            TraceTag.AUTH,
                                            "WebView auth complete host=${runCatching { Uri.parse(url).host }.getOrNull() ?: "?"} hasSvc=${serviceToken.isNotBlank()} hasPass=${passToken.isNotBlank()}"
                                        )
                                        onCookiesCaptured(combined, userId, serviceToken)
                                    }
                                }

                                override fun onReceivedError(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                    error: WebResourceError?
                                ) {
                                    if (request?.isForMainFrame == true) {
                                        val desc = error?.description?.toString().orEmpty().ifBlank { "Unable to load page." }
                                        val code = error?.errorCode ?: -1
                                        loadError = "Connection failed ($code): $desc"
                                        ConnectionTraceLog.error(
                                            TraceTag.AUTH,
                                            "WebView main-frame error code=$code host=${request.url?.host}: $desc"
                                        )
                                    }
                                }

                                override fun onReceivedHttpError(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                    errorResponse: WebResourceResponse?
                                ) {
                                    if (request?.isForMainFrame == true && (errorResponse?.statusCode ?: 0) >= 400) {
                                        val status = errorResponse?.statusCode ?: 0
                                        ConnectionTraceLog.warn(
                                            TraceTag.AUTH,
                                            "WebView HTTP $status on ${request.url?.host}${request.url?.path}"
                                        )
                                        if (status >= 500) {
                                            loadError = "Xiaomi server returned HTTP $status. Please retry."
                                        }
                                    }
                                }

                                override fun onReceivedSslError(
                                    view: WebView?,
                                    handler: SslErrorHandler?,
                                    error: SslError?
                                ) {
                                    handler?.cancel()
                                    loadError = "SSL certificate error. Refused insecure connection."
                                    ConnectionTraceLog.error(TraceTag.AUTH, "WebView SSL error cancelled: ${error?.primaryError}")
                                }
                            }

                            ConnectionTraceLog.info(TraceTag.AUTH, "WebView opening $safeStartUrl")
                            webViewRef = this
                            loadUrl(safeStartUrl)
                        }
                    }
                )

                // Loading indicator on initial blank frame
                if (progress in 0..20 && loadError == null) {
                    Column(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .clip(RoundedCornerShape(16.dp))
                            .background(colors.surface.copy(alpha = 0.94f))
                            .border(1.dp, colors.hairline, RoundedCornerShape(16.dp))
                            .padding(horizontal = 24.dp, vertical = 18.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(26.dp),
                            strokeWidth = 2.5.dp,
                            color = WarmBlueAccent
                        )
                        Text(
                            text = "Loading Xiaomi Passport…",
                            color = colors.textPrimary,
                            fontFamily = SansFontFamily,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }

                // Visible error state with Retry button
                val errText = loadError
                if (errText != null) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(colors.canvas)
                            .padding(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        HairlineCard(shapeRadiusDp = 20, modifier = Modifier.fillMaxWidth()) {
                            Column(
                                modifier = Modifier.padding(20.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Icon(
                                    Icons.Rounded.ErrorOutline,
                                    contentDescription = null,
                                    tint = colors.amber,
                                    modifier = Modifier.size(32.dp)
                                )
                                Text(
                                    text = "Browser Sign-In Couldn't Load",
                                    color = colors.textPrimary,
                                    fontFamily = SansFontFamily,
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.Bold,
                                    textAlign = TextAlign.Center
                                )
                                Text(
                                    text = errText,
                                    color = colors.textSecondary,
                                    fontFamily = MonoFontFamily,
                                    fontSize = 11.sp,
                                    textAlign = TextAlign.Center
                                )
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    OutlinedButton(
                                        onClick = onDismiss,
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier.weight(1f).height(48.dp)
                                    ) {
                                        Text("Close", fontFamily = SansFontFamily)
                                    }
                                    Button(
                                        onClick = {
                                            loadError = null
                                            webViewRef?.loadUrl(safeStartUrl)
                                        },
                                        shape = RoundedCornerShape(12.dp),
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = colors.accentPrimary,
                                            contentColor = colors.onAccentPrimary
                                        ),
                                        modifier = Modifier.weight(1f).height(48.dp)
                                    ) {
                                        Text("Retry", fontFamily = SansFontFamily, fontWeight = FontWeight.SemiBold)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun extractCookieValue(header: String, key: String): String =
    header.split(";")
        .map { it.trim() }
        .firstOrNull { it.startsWith("$key=") }
        ?.substringAfter("=")
        .orEmpty()
