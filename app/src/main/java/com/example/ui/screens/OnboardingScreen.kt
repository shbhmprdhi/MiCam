package com.example.ui.screens

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Email
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.OpenInBrowser
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.example.R
import com.example.core.protocol.DiscoveryResult
import com.example.core.protocol.LongPollingAuthState
import com.example.core.protocol.XiaomiAuthState
import com.example.core.protocol.XiaomiCloudAuthClient
import com.example.core.protocol.XiaomiLongPollingAuthClient
import com.example.ui.components.HairlineCard
import com.example.ui.theme.PlusJakartaSansFontFamily
import com.example.ui.theme.MiCamThemeTokens
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.WarmBlueAccent

@Composable
fun OnboardingScreen(
    @Suppress("UNUSED_PARAMETER") isDiscovering: Boolean,
    @Suppress("UNUSED_PARAMETER") discoveryResult: DiscoveryResult?,
    isSigningIn: Boolean,
    signInFeedback: String?,
    xiaomiAuthState: XiaomiAuthState,
    longPollingState: LongPollingAuthState,
    isDarkTheme: Boolean,
    webAuthUrl: String?,
    webAuthSeedCookies: List<Pair<String, String>>,
    isTraceVisible: Boolean,
    onStartBrowserSignIn: (onReadyToLaunch: (String) -> Unit) -> Unit,
    onCancelBrowserSignIn: () -> Unit,
    onSignInXiaomi: (String, String) -> Unit,
    onSubmitCaptcha: (String) -> Unit,
    onRefreshCaptcha: () -> Unit,
    onSendTwoFactorTicket: (Int) -> Unit,
    onVerifyTwoFactorTicket: (Int, String) -> Unit,
    onOpenWebAuth: (String) -> Unit,
    onCloseWebAuth: () -> Unit,
    onCompleteWebAuth: (String, String, String) -> Unit,
    onDismissAuthChallenge: () -> Unit,
    onOpenTrace: () -> Unit,
    @Suppress("UNUSED_PARAMETER") onDiscoverLan: () -> Unit,
    onCompleteLive: (email: String, botToken: String, chatId: String) -> Unit
) {
    val colors = MiCamThemeTokens.colors
    val context = LocalContext.current
    val activity = context as? Activity
    val customTabToolbarColor = colors.surface.toArgb()

    var showPasswordForm by remember { mutableStateOf(false) }
    var showQrCode by remember { mutableStateOf(false) }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var passwordVisible by remember { mutableStateOf(false) }

    val isAuthenticated = xiaomiAuthState is XiaomiAuthState.Authenticated ||
        longPollingState is LongPollingAuthState.Authenticated

    fun checkNotif() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    } else true

    fun checkMic() = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun checkLan(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED
    } else {
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }

    var notifGranted by remember { mutableStateOf(checkNotif()) }
    var micGranted by remember { mutableStateOf(checkMic()) }
    var lanGranted by remember { mutableStateOf(checkLan()) }
    var hasAutoPromptedThisSession by rememberSaveable { mutableStateOf(false) }
    var permanentlyDeniedAny by remember { mutableStateOf(false) }

    fun refreshPermStates() {
        notifGranted = checkNotif()
        micGranted = checkMic()
        lanGranted = checkLan()
    }

    fun missingPermissions(): List<String> = buildList {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (!notifGranted) add(Manifest.permission.POST_NOTIFICATIONS)
            if (!lanGranted) add(Manifest.permission.NEARBY_WIFI_DEVICES)
        } else {
            if (!lanGranted) add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (!micGranted) add(Manifest.permission.RECORD_AUDIO)
    }

    fun updatePermanentDenialFlag(checkedPerms: Collection<String>) {
        val act = activity ?: return
        permanentlyDeniedAny = checkedPerms.any { perm ->
            ContextCompat.checkSelfPermission(context, perm) != PackageManager.PERMISSION_GRANTED &&
                !ActivityCompat.shouldShowRequestPermissionRationale(act, perm)
        }
    }

    val singlePermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        refreshPermStates()
        updatePermanentDenialFlag(missingPermissions())
    }

    val autoPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        refreshPermStates()
        updatePermanentDenialFlag(results.keys)
    }

    val finalMultiPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        refreshPermStates()
        updatePermanentDenialFlag(results.keys)
        if (isAuthenticated) {
            onCompleteLive(email, "", "")
        }
    }

    // Automatically request missing runtime permissions once per startup (never looping on permanent denial)
    LaunchedEffect(Unit) {
        if (!hasAutoPromptedThisSession) {
            hasAutoPromptedThisSession = true
            val missing = missingPermissions()
            if (missing.isNotEmpty()) {
                autoPermLauncher.launch(missing.toTypedArray())
            }
        }
    }

    // Auto-advance straight into Home as soon as auth succeeds and all runtime permissions are granted
    LaunchedEffect(isAuthenticated, notifGranted, micGranted, lanGranted) {
        if (isAuthenticated && notifGranted && micGranted && lanGranted) {
            onCompleteLive(email, "", "")
        }
    }

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = colors.accentPrimary,
        unfocusedBorderColor = colors.hairline,
        focusedTextColor = colors.textPrimary,
        unfocusedTextColor = colors.textPrimary,
        focusedContainerColor = colors.canvas,
        unfocusedContainerColor = colors.canvas,
        cursorColor = colors.accentPrimary
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.canvas),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .imePadding()
                .widthIn(max = 560.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Subtle logo + Chowkidaar headline
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(top = 8.dp, bottom = 2.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(64.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .background(Color.White)
                        .border(1.dp, colors.hairlineStrong, RoundedCornerShape(18.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.ic_micam_camera),
                        contentDescription = stringResource(R.string.cd_camera_logo),
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.size(50.dp)
                    )
                }
                Text(
                    text = stringResource(R.string.onboarding_headline),
                    color = colors.textPrimary,
                    fontFamily = PlusJakartaSansFontFamily,
                    fontSize = 26.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = (-0.5).sp
                )
                Text(
                    text = stringResource(R.string.onboarding_subtitle),
                    color = colors.textSecondary,
                    fontFamily = PlusJakartaSansFontFamily,
                    fontWeight = FontWeight.Normal,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 10.dp)
                )
            }

            // Card 1: Xiaomi India (i2) Sign-In (Chrome Custom Tabs primary + Password/OTP fallback)
            HairlineCard(
                shapeRadiusDp = 20,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Xiaomi India (i2) Sign-In",
                            color = colors.textPrimary,
                            fontFamily = PlusJakartaSansFontFamily,
                            fontSize = 14.5.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.weight(1f)
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = "X25519",
                                color = colors.textTertiary,
                                fontFamily = MonoFontFamily,
                                fontSize = 9.5.sp,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(colors.surfaceSubtle)
                                    .padding(horizontal = 7.dp, vertical = 2.dp)
                            )
                            IconButton(
                                onClick = onOpenTrace,
                                modifier = Modifier.testTag("onboarding_trace_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.BugReport,
                                    contentDescription = "Open auth trace log",
                                    tint = colors.textTertiary.copy(alpha = 0.65f),
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }

                    Text(
                        text = stringResource(R.string.auth_browser_hint),
                        color = colors.textSecondary,
                        fontFamily = PlusJakartaSansFontFamily,
                        fontWeight = FontWeight.Normal,
                        fontSize = 12.sp,
                        lineHeight = 17.sp
                    )

                    val isCreatingSession = longPollingState is LongPollingAuthState.CreatingSession
                    val launchBrowser: () -> Unit = {
                        showQrCode = false
                        onStartBrowserSignIn { loginUrl ->
                            XiaomiLongPollingAuthClient.launchCustomTab(
                                context = context,
                                loginUrl = loginUrl,
                                isDarkTheme = isDarkTheme,
                                toolbarColorArgb = customTabToolbarColor
                            )
                        }
                    }

                    Button(
                        onClick = launchBrowser,
                        enabled = !isCreatingSession && !isSigningIn,
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = WarmBlueAccent,
                            contentColor = Color.White
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp)
                            .testTag("xiaomi_chrome_signin_button")
                    ) {
                        if (isCreatingSession) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = Color.White
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(
                                text = "Preparing Chrome sign-in…",
                                fontFamily = PlusJakartaSansFontFamily,
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.Medium
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.OpenInBrowser,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(
                                text = stringResource(R.string.auth_browser_cta),
                                fontFamily = PlusJakartaSansFontFamily,
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1
                            )
                        }
                    }

                    // Compact waiting state box: Cancel sits inline beside the countdown timer
                    if (longPollingState is LongPollingAuthState.WaitingForConfirmation) {
                        val mins = longPollingState.remainingSeconds / 60
                        val secs = longPollingState.remainingSeconds % 60
                        val countdownText = "%d:%02d".format(mins, secs)

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(colors.surfaceSubtle)
                                .border(1.dp, WarmBlueAccent.copy(alpha = 0.35f), RoundedCornerShape(14.dp))
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                        color = WarmBlueAccent
                                    )
                                    Text(
                                        text = longPollingState.statusText,
                                        color = colors.textPrimary,
                                        fontFamily = PlusJakartaSansFontFamily,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium
                                    )
                                }
                                if (!longPollingState.isCompleting) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Text(
                                            text = countdownText,
                                            color = if (longPollingState.remainingSeconds <= 30) colors.amber else colors.textSecondary,
                                            fontFamily = MonoFontFamily,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Medium,
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(7.dp))
                                                .background(colors.canvas)
                                                .border(1.dp, colors.hairline, RoundedCornerShape(7.dp))
                                                .padding(horizontal = 7.dp, vertical = 3.dp)
                                        )
                                        TextButton(
                                            onClick = onCancelBrowserSignIn,
                                            modifier = Modifier.testTag("xiaomi_cancel_browser_button")
                                        ) {
                                            Text(
                                                text = "Cancel",
                                                color = colors.textSecondary,
                                                fontFamily = PlusJakartaSansFontFamily,
                                                fontSize = 11.5.sp,
                                                fontWeight = FontWeight.Medium
                                            )
                                        }
                                    }
                                }
                            }

                            if (!longPollingState.isCompleting) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    OutlinedButton(
                                        onClick = {
                                            XiaomiLongPollingAuthClient.launchCustomTab(
                                                context = context,
                                                loginUrl = longPollingState.session.loginUrl,
                                                isDarkTheme = isDarkTheme,
                                                toolbarColorArgb = customTabToolbarColor
                                            )
                                        },
                                        shape = RoundedCornerShape(10.dp),
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(44.dp)
                                            .testTag("xiaomi_reopen_chrome_button")
                                    ) {
                                        Icon(Icons.Rounded.OpenInBrowser, null, modifier = Modifier.size(15.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text(
                                            text = stringResource(R.string.auth_reopen_chrome),
                                            fontFamily = PlusJakartaSansFontFamily,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1
                                        )
                                    }

                                    OutlinedButton(
                                        onClick = launchBrowser,
                                        shape = RoundedCornerShape(10.dp),
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(44.dp)
                                            .testTag("xiaomi_refresh_link_button")
                                    ) {
                                        Icon(Icons.Rounded.Refresh, null, modifier = Modifier.size(15.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text(
                                            text = stringResource(R.string.auth_refresh_link),
                                            fontFamily = PlusJakartaSansFontFamily,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1
                                        )
                                    }
                                }

                                val qrBitmap = remember(longPollingState.session.qrImageBytes) {
                                    val bytes = longPollingState.session.qrImageBytes
                                    if (bytes != null && bytes.isNotEmpty()) {
                                        runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()
                                    } else null
                                }
                                if (qrBitmap != null) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(colors.canvas)
                                            .border(1.dp, colors.hairline, RoundedCornerShape(10.dp))
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(44.dp)
                                                .clickable { showQrCode = !showQrCode }
                                                .padding(horizontal = 12.dp)
                                                .testTag("xiaomi_qr_expand_row"),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.SpaceBetween
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                modifier = Modifier.weight(1f)
                                            ) {
                                                Icon(Icons.Rounded.QrCode2, null, tint = colors.textPrimary, modifier = Modifier.size(17.dp))
                                                Text(
                                                    text = stringResource(R.string.auth_qr_toggle),
                                                    color = colors.textPrimary,
                                                    fontFamily = PlusJakartaSansFontFamily,
                                                    fontSize = 11.5.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    maxLines = 1
                                                )
                                            }
                                            Icon(
                                                imageVector = if (showQrCode) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                                contentDescription = if (showQrCode) "Hide QR code" else "Show QR code",
                                                tint = colors.textSecondary
                                            )
                                        }

                                        AnimatedVisibility(visible = showQrCode) {
                                            Column(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                                                horizontalAlignment = Alignment.CenterHorizontally,
                                                verticalArrangement = Arrangement.spacedBy(6.dp)
                                            ) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(180.dp)
                                                        .clip(RoundedCornerShape(14.dp))
                                                        .background(Color.White)
                                                        .border(1.dp, colors.hairline, RoundedCornerShape(14.dp))
                                                        .padding(8.dp),
                                                    contentAlignment = Alignment.Center
                                                ) {
                                                    Image(
                                                        bitmap = qrBitmap.asImageBitmap(),
                                                        contentDescription = stringResource(R.string.cd_qr_login_code),
                                                        contentScale = ContentScale.Fit,
                                                        modifier = Modifier.fillMaxSize()
                                                    )
                                                }
                                                Text(
                                                    text = "Open Mi Home → Profile → Scan QR",
                                                    color = colors.textTertiary,
                                                    fontFamily = MonoFontFamily,
                                                    fontSize = 10.sp,
                                                    textAlign = TextAlign.Center
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    when (longPollingState) {
                        is LongPollingAuthState.Expired -> Text(
                            text = longPollingState.message,
                            color = colors.amber,
                            fontFamily = MonoFontFamily,
                            fontSize = 11.sp
                        )
                        is LongPollingAuthState.Error -> Text(
                            text = longPollingState.message,
                            color = colors.amber,
                            fontFamily = MonoFontFamily,
                            fontSize = 11.sp
                        )
                        else -> Unit
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(44.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { showPasswordForm = !showPasswordForm }
                            .padding(horizontal = 4.dp)
                            .testTag("xiaomi_toggle_password_form"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        Text(
                            text = if (showPasswordForm) stringResource(R.string.auth_password_toggle_hide)
                            else stringResource(R.string.auth_password_toggle_show),
                            color = colors.textSecondary,
                            fontFamily = PlusJakartaSansFontFamily,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Spacer(Modifier.width(4.dp))
                        Icon(
                            imageVector = if (showPasswordForm) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            contentDescription = null,
                            tint = colors.textSecondary,
                            modifier = Modifier.size(18.dp)
                        )
                    }

                    AnimatedVisibility(visible = showPasswordForm) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedTextField(
                                value = email,
                                onValueChange = { email = it },
                                placeholder = { Text("Mi Account Email / ID", fontSize = 13.sp, fontFamily = PlusJakartaSansFontFamily) },
                                leadingIcon = { Icon(Icons.Rounded.Email, null, modifier = Modifier.size(18.dp)) },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                                shape = RoundedCornerShape(12.dp),
                                colors = fieldColors,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("xiaomi_email_input")
                            )
                            OutlinedTextField(
                                value = password,
                                onValueChange = { password = it },
                                placeholder = { Text("Password", fontSize = 13.sp, fontFamily = PlusJakartaSansFontFamily) },
                                leadingIcon = { Icon(Icons.Rounded.Lock, null, modifier = Modifier.size(18.dp)) },
                                trailingIcon = {
                                    IconButton(onClick = { passwordVisible = !passwordVisible }) {
                                        Icon(
                                            imageVector = if (passwordVisible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                            contentDescription = "Toggle password visibility",
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                },
                                singleLine = true,
                                visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                                shape = RoundedCornerShape(12.dp),
                                colors = fieldColors,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("xiaomi_password_input")
                            )
                            Button(
                                onClick = { onSignInXiaomi(email, password) },
                                enabled = !isSigningIn,
                                shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = colors.accentPrimary,
                                    contentColor = colors.onAccentPrimary
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("xiaomi_signin_button")
                            ) {
                                if (isSigningIn) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp,
                                        color = colors.onAccentPrimary
                                    )
                                } else {
                                    Text("Sign In (i2.api.io.mi.com)", fontFamily = PlusJakartaSansFontFamily, fontWeight = FontWeight.Medium)
                                }
                            }
                            OutlinedButton(
                                onClick = { onOpenWebAuth(XiaomiCloudAuthClient.WEB_LOGIN_URL) },
                                enabled = !isSigningIn,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(46.dp)
                                    .testTag("xiaomi_browser_signin_button")
                            ) {
                                Text("Embedded Verification Page", fontFamily = PlusJakartaSansFontFamily, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                            }
                        }
                    }

                    if (signInFeedback != null) {
                        val isOk = xiaomiAuthState is XiaomiAuthState.Authenticated
                        Text(
                            text = signInFeedback,
                            color = if (isOk) colors.emerald else colors.amber,
                            fontFamily = MonoFontFamily,
                            fontSize = 11.sp
                        )
                    }
                }
            }

            // Card 2: Compact Android Runtime Permissions Checklist (no pre-login LAN or Telegram cards)
            HairlineCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "App Permissions",
                            color = colors.textPrimary,
                            fontFamily = PlusJakartaSansFontFamily,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium
                        )
                        if (permanentlyDeniedAny) {
                            TextButton(
                                onClick = {
                                    val intent = Intent(
                                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                        Uri.fromParts("package", context.packageName, null)
                                    )
                                    runCatching { context.startActivity(intent) }
                                }
                            ) {
                                Text(
                                    text = "Open Settings",
                                    color = WarmBlueAccent,
                                    fontFamily = PlusJakartaSansFontFamily,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        }
                    }

                    PermissionToggleRow(
                        icon = Icons.Rounded.Notifications,
                        title = "Notifications",
                        subtitle = "Background STOP & alert status",
                        granted = notifGranted,
                        onRequest = {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                singlePermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            }
                        }
                    )
                    PermissionToggleRow(
                        icon = Icons.Rounded.Mic,
                        title = "Microphone (PTT)",
                        subtitle = "Half-duplex 8 kHz G.711",
                        granted = micGranted,
                        onRequest = { singlePermLauncher.launch(Manifest.permission.RECORD_AUDIO) }
                    )
                    PermissionToggleRow(
                        icon = Icons.Rounded.Wifi,
                        title = "Local Network (LAN)",
                        subtitle = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            "Nearby Wi-Fi devices (runtime)"
                        } else {
                            "Location for local Wi-Fi (runtime)"
                        },
                        granted = lanGranted,
                        onRequest = {
                            val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                Manifest.permission.NEARBY_WIFI_DEVICES
                            } else Manifest.permission.ACCESS_FINE_LOCATION
                            singlePermLauncher.launch(perm)
                        }
                    )
                }
            }

            // Bottom CTA reflects auth progress cleanly
            Button(
                onClick = {
                    val missing = missingPermissions()
                    if (missing.isEmpty()) {
                        onCompleteLive(email, "", "")
                    } else {
                        finalMultiPermLauncher.launch(missing.toTypedArray())
                    }
                },
                enabled = isAuthenticated,
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = colors.accentPrimary,
                    contentColor = colors.onAccentPrimary,
                    disabledContainerColor = colors.surfaceSubtle,
                    disabledContentColor = colors.textTertiary
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp)
                    .testTag("grant_all_start_button")
            ) {
                Text(
                    text = if (isAuthenticated) "Grant All & Get Started" else "Sign in to continue",
                    fontFamily = PlusJakartaSansFontFamily,
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    }

    when (xiaomiAuthState) {
        is XiaomiAuthState.CaptchaRequired -> {
            if (!isTraceVisible) {
                XiaomiCaptchaDialog(
                    state = xiaomiAuthState,
                    isLoading = isSigningIn,
                    onSubmitCode = onSubmitCaptcha,
                    onRefresh = onRefreshCaptcha,
                    onDismiss = onDismissAuthChallenge
                )
            }
        }
        is XiaomiAuthState.TwoFactorRequired -> {
            if (webAuthUrl == null && !isTraceVisible) {
                XiaomiTwoFactorDialog(
                    state = xiaomiAuthState,
                    isLoading = isSigningIn,
                    onSendTicket = onSendTwoFactorTicket,
                    onVerifyTicket = onVerifyTwoFactorTicket,
                    onOpenBrowserCheck = { url -> onOpenWebAuth(url) },
                    onOpenTrace = onOpenTrace,
                    onDismiss = onDismissAuthChallenge
                )
            }
        }
        else -> Unit
    }

    if (webAuthUrl != null) {
        XiaomiWebAuthOverlay(
            initialUrl = webAuthUrl,
            seedCookies = webAuthSeedCookies,
            onCookiesCaptured = onCompleteWebAuth,
            onOpenTrace = onOpenTrace,
            onDismiss = onCloseWebAuth
        )
    }
}

@Composable
private fun PermissionToggleRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    granted: Boolean,
    onRequest: () -> Unit
) {
    val colors = MiCamThemeTokens.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.weight(1f)
        ) {
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(colors.surfaceSubtle),
                contentAlignment = Alignment.Center
            ) {
                Icon(icon, null, tint = colors.textPrimary, modifier = Modifier.size(16.dp))
            }
            Column {
                Text(title, color = colors.textPrimary, fontFamily = PlusJakartaSansFontFamily, fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
                Text(subtitle, color = colors.textTertiary, fontFamily = MonoFontFamily, fontSize = 10.sp)
            }
        }
        Switch(
            checked = granted,
            onCheckedChange = { if (!granted) onRequest() },
            colors = SwitchDefaults.colors(
                checkedTrackColor = colors.accentPrimary,
                checkedThumbColor = colors.onAccentPrimary,
                uncheckedTrackColor = colors.surfaceSubtle
            )
        )
    }
}
