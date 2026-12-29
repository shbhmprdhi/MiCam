package com.example.feature.backup

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.core.telegram.BotIdentity
import com.example.core.telegram.ChatSecurityAudit
import com.example.core.telegram.DetectedGroupCandidate
import com.example.core.telegram.TelegramRedactor
import com.example.core.telegram.VaultRecoveryManifest
import com.example.ui.components.HairlineCard
import com.example.ui.theme.MiCamThemeTokens
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.SansFontFamily
import com.example.ui.theme.WarmBlueAccent
import kotlinx.coroutines.launch

@Composable
fun TelegramSetupWizard(
    onVerifyBotToken: suspend (String) -> Result<Pair<BotIdentity, Long>>,
    onAutoDetectGroups: suspend (String) -> Result<List<DetectedGroupCandidate>>,
    onAuditGroup: suspend (String, String, Long) -> Result<ChatSecurityAudit>,
    onAutoCreateTopics: suspend (String, String, Long, Long) -> Result<Pair<Long, Long>>,
    onRecoverManifest: (String?) -> VaultRecoveryManifest?,
    onCompleteSetup: suspend (
        token: String,
        identity: BotIdentity,
        chatId: String,
        groundTopicId: Long,
        mainTopicId: Long,
        protectContent: Boolean,
        stagingCapMb: Int
    ) -> Result<Long>
) {
    val colors = MiCamThemeTokens.colors
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current

    var step by remember { mutableIntStateOf(0) } // 0..3
    var busy by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    // Step 2: Bot Token
    var botToken by remember { mutableStateOf("") }
    var tokenVisible by remember { mutableStateOf(false) }
    var botIdentity by remember { mutableStateOf<BotIdentity?>(null) }
    var botPingMs by remember { mutableLongStateOf(0L) }

    // Step 3: Private Vault Group
    var manualChatId by remember { mutableStateOf("") }
    var detectedGroups by remember { mutableStateOf<List<DetectedGroupCandidate>>(emptyList()) }
    var auditResult by remember { mutableStateOf<ChatSecurityAudit?>(null) }

    // Step 4: Topics & Protection
    var topicGroundId by remember { mutableLongStateOf(0L) }
    var topicMainId by remember { mutableLongStateOf(0L) }
    var protectContent by remember { mutableStateOf(true) }
    var recoverNotice by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Segmented 4-Step Progress Rail
        val labels = listOf("Safety", "Bot", "Group", "Topics")
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                labels.forEachIndexed { idx, _ ->
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(4.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(if (idx <= step) WarmBlueAccent else colors.hairlineStrong)
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Step ${step + 1} of 4 • ${labels[step]}",
                    color = colors.textSecondary,
                    fontFamily = MonoFontFamily,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "Bot API HTTPS Only",
                    color = colors.emerald,
                    fontFamily = MonoFontFamily,
                    fontSize = 10.sp
                )
            }
        }

        AnimatedContent(
            targetState = step,
            transitionSpec = {
                (fadeIn() + slideInHorizontally { if (targetState > initialState) it / 4 else -it / 4 }) togetherWith
                    (fadeOut() + slideOutHorizontally { if (targetState > initialState) -it / 4 else it / 4 })
            },
            label = "tg_wizard_step"
        ) { currentStep ->
            when (currentStep) {
                0 -> SafetyShieldStep(
                    onContinue = {
                        errorMsg = null
                        step = 1
                    }
                )

                1 -> ConnectBotStep(
                    token = botToken,
                    tokenVisible = tokenVisible,
                    botIdentity = botIdentity,
                    pingMs = botPingMs,
                    busy = busy,
                    errorMsg = errorMsg,
                    onTokenChange = {
                        botToken = it
                        botIdentity = null
                        errorMsg = null
                    },
                    onToggleVisible = { tokenVisible = !tokenVisible },
                    onPaste = {
                        val pasted = clipboard.getText()?.text?.trim().orEmpty()
                        if (pasted.isNotBlank()) {
                            botToken = pasted
                            botIdentity = null
                            errorMsg = null
                        }
                    },
                    onVerify = {
                        scope.launch {
                            busy = true
                            errorMsg = null
                            val res = onVerifyBotToken(botToken)
                            busy = false
                            res.onSuccess { (id, ms) ->
                                botIdentity = id
                                botPingMs = ms
                            }.onFailure { err ->
                                errorMsg = TelegramRedactor.sanitize(err.message ?: "Verification failed")
                            }
                        }
                    },
                    onBack = { step = 0 },
                    onNext = {
                        errorMsg = null
                        step = 2
                    }
                )

                2 -> LinkPrivateGroupStep(
                    manualChatId = manualChatId,
                    detectedGroups = detectedGroups,
                    auditResult = auditResult,
                    busy = busy,
                    errorMsg = errorMsg,
                    onManualChatIdChange = {
                        manualChatId = it
                        auditResult = null
                        errorMsg = null
                    },
                    onAutoDetect = {
                        scope.launch {
                            busy = true
                            errorMsg = null
                            val res = onAutoDetectGroups(botToken)
                            busy = false
                            res.onSuccess { list ->
                                detectedGroups = list
                                if (list.isEmpty()) {
                                    errorMsg = "No recent group updates found. Send a message inside your private group or enter its -100… ID manually."
                                }
                            }.onFailure { err ->
                                errorMsg = TelegramRedactor.sanitize(err.message ?: "Auto-detect failed")
                            }
                        }
                    },
                    onSelectAndAudit = { chatId ->
                        manualChatId = chatId
                        val botId = botIdentity?.id ?: return@LinkPrivateGroupStep
                        scope.launch {
                            busy = true
                            errorMsg = null
                            val res = onAuditGroup(botToken, chatId, botId)
                            busy = false
                            res.onSuccess { audit ->
                                auditResult = audit
                            }.onFailure { err ->
                                errorMsg = TelegramRedactor.sanitize(err.message ?: "Audit failed")
                            }
                        }
                    },
                    onBack = { step = 1 },
                    onNext = {
                        errorMsg = null
                        step = 3
                    }
                )

                else -> TopicsAndPinStep(
                    topicGroundId = topicGroundId,
                    topicMainId = topicMainId,
                    protectContent = protectContent,
                    busy = busy,
                    errorMsg = errorMsg,
                    recoverNotice = recoverNotice,
                    onToggleProtectContent = { protectContent = it },
                    onAutoCreateTopics = {
                        val chatId = auditResult?.chatId ?: manualChatId
                        scope.launch {
                            busy = true
                            errorMsg = null
                            val res = onAutoCreateTopics(botToken, chatId, topicGroundId, topicMainId)
                            busy = false
                            res.onSuccess { (gId, mId) ->
                                topicGroundId = gId
                                topicMainId = mId
                            }.onFailure { err ->
                                errorMsg = TelegramRedactor.sanitize(err.message ?: "Failed to create topics")
                            }
                        }
                    },
                    onRecoverFromPinned = {
                        val manifest = onRecoverManifest(auditResult?.pinnedMessageText)
                        if (manifest != null && manifest.topicGroundFloorId > 1L && manifest.topicMainFloorId > 1L) {
                            topicGroundId = manifest.topicGroundFloorId
                            topicMainId = manifest.topicMainFloorId
                            protectContent = manifest.protectContent
                            recoverNotice = "Recovered topics from # General pinned manifest."
                        } else {
                            recoverNotice = "No MiCam recovery manifest found in # General pinned message."
                        }
                    },
                    onBack = { step = 2 },
                    onComplete = {
                        val identity = botIdentity ?: return@TopicsAndPinStep
                        val chatId = auditResult?.chatId ?: manualChatId
                        scope.launch {
                            busy = true
                            errorMsg = null
                            val res = onCompleteSetup(
                                botToken.trim(),
                                identity,
                                chatId.trim(),
                                topicGroundId,
                                topicMainId,
                                protectContent,
                                512
                            )
                            busy = false
                            res.onFailure { err ->
                                errorMsg = TelegramRedactor.sanitize(err.message ?: "Setup failed")
                            }
                        }
                    }
                )
            }
        }
    }
}

@Composable
private fun SafetyShieldStep(onContinue: () -> Unit) {
    val colors = MiCamThemeTokens.colors
    var expandedWhy by remember { mutableStateOf(false) }

    HairlineCard(shapeRadiusDp = 20, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(colors.emerald.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Rounded.Shield, contentDescription = null, tint = colors.emerald, modifier = Modifier.size(22.dp))
                }
                Column {
                    Text(
                        text = "Safety Shield Checklist",
                        color = colors.textPrimary,
                        fontFamily = SansFontFamily,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Zero phone/OTP login • Strictly Bot API HTTPS",
                        color = colors.textSecondary,
                        fontFamily = MonoFontFamily,
                        fontSize = 10.sp
                    )
                }
            }

            val checks = listOf(
                "Create a private bot via @BotFather (never share your phone number or OTP).",
                "Create a private supergroup with NO public @username and enable Topics.",
                "Add your bot as Administrator: Manage Topics, Delete Messages, Pin Messages.",
                "Token is encrypted with hardware-backed Android Keystore & excluded from backups."
            )
            checks.forEach { text ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
                    Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = colors.emerald, modifier = Modifier.size(16.dp).padding(top = 2.dp))
                    Text(text, color = colors.textPrimary, fontFamily = SansFontFamily, fontSize = 12.sp)
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { expandedWhy = !expandedWhy }
                    .padding(horizontal = 4.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Why Bot API instead of login?", color = WarmBlueAccent, fontFamily = SansFontFamily, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                Icon(if (expandedWhy) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, contentDescription = null, tint = WarmBlueAccent)
            }
            AnimatedVisibility(visible = expandedWhy) {
                Text(
                    text = "Bot tokens can be revoked anytime via /revoke in @BotFather, have zero access to your personal chats or contacts, and never put your Telegram account at risk of bans.",
                    color = colors.textSecondary,
                    fontFamily = SansFontFamily,
                    fontSize = 11.sp
                )
            }

            Button(
                onClick = onContinue,
                colors = ButtonDefaults.buttonColors(containerColor = colors.accentPrimary, contentColor = colors.onAccentPrimary),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("tg_wizard_continue_shield")
            ) {
                Text("I Understand, Continue", fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun ConnectBotStep(
    token: String,
    tokenVisible: Boolean,
    botIdentity: BotIdentity?,
    pingMs: Long,
    busy: Boolean,
    errorMsg: String?,
    onTokenChange: (String) -> Unit,
    onToggleVisible: () -> Unit,
    onPaste: () -> Unit,
    onVerify: () -> Unit,
    onBack: () -> Unit,
    onNext: () -> Unit
) {
    val colors = MiCamThemeTokens.colors
    HairlineCard(shapeRadiusDp = 20, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Connect Your Bot", color = colors.textPrimary, fontFamily = SansFontFamily, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            Text("Paste the Bot Token from @BotFather. It is never logged or exported.", color = colors.textSecondary, fontFamily = SansFontFamily, fontSize = 12.sp)

            OutlinedTextField(
                value = token,
                onValueChange = onTokenChange,
                label = { Text("Bot API Token", fontSize = 12.sp) },
                placeholder = { Text("123456789:AAH...", fontSize = 12.sp) },
                singleLine = true,
                visualTransformation = if (tokenVisible) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    Row {
                        IconButton(onClick = onPaste) {
                            Icon(Icons.Rounded.ContentPaste, contentDescription = "Paste token", tint = colors.textSecondary)
                        }
                        IconButton(onClick = onToggleVisible) {
                            Icon(
                                if (tokenVisible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = if (tokenVisible) "Hide token" else "Show token",
                                tint = colors.textSecondary
                            )
                        }
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("tg_bot_token_input")
            )

            if (botIdentity != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(colors.emerald.copy(alpha = 0.12f))
                        .border(1.dp, colors.emerald.copy(alpha = 0.35f), RoundedCornerShape(14.dp))
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = colors.emerald)
                    Column {
                        Text(
                            text = "@${botIdentity.username} • ${botIdentity.firstName}",
                            color = colors.textPrimary,
                            fontFamily = SansFontFamily,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "getMe verified in ${pingMs}ms",
                            color = colors.emerald,
                            fontFamily = MonoFontFamily,
                            fontSize = 10.sp
                        )
                    }
                }
            }

            if (errorMsg != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.ErrorOutline, contentDescription = null, tint = colors.crimson, modifier = Modifier.size(16.dp))
                    Text(errorMsg, color = colors.crimson, fontFamily = MonoFontFamily, fontSize = 10.sp)
                }
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onBack, shape = RoundedCornerShape(14.dp), modifier = Modifier.height(48.dp)) {
                    Text("Back", color = colors.textPrimary)
                }
                if (botIdentity == null) {
                    Button(
                        onClick = onVerify,
                        enabled = !busy && token.trim().length >= 20,
                        colors = ButtonDefaults.buttonColors(containerColor = colors.accentPrimary, contentColor = colors.onAccentPrimary),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("tg_verify_bot_btn")
                    ) {
                        if (busy) CircularProgressIndicator(strokeWidth = 2.dp, color = colors.onAccentPrimary, modifier = Modifier.size(16.dp))
                        else Text("Verify Bot Token", fontWeight = FontWeight.SemiBold)
                    }
                } else {
                    Button(
                        onClick = onNext,
                        colors = ButtonDefaults.buttonColors(containerColor = colors.emerald, contentColor = Color.White),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("tg_bot_next_btn")
                    ) {
                        Text("Next: Link Group", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
private fun LinkPrivateGroupStep(
    manualChatId: String,
    detectedGroups: List<DetectedGroupCandidate>,
    auditResult: ChatSecurityAudit?,
    busy: Boolean,
    errorMsg: String?,
    onManualChatIdChange: (String) -> Unit,
    onAutoDetect: () -> Unit,
    onSelectAndAudit: (String) -> Unit,
    onBack: () -> Unit,
    onNext: () -> Unit
) {
    val colors = MiCamThemeTokens.colors
    HairlineCard(shapeRadiusDp = 20, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Link Private Vault Group", color = colors.textPrimary, fontFamily = SansFontFamily, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            Text("Group must be a private supergroup with Topics enabled and NO public @username.", color = colors.textSecondary, fontFamily = SansFontFamily, fontSize = 12.sp)

            OutlinedButton(
                onClick = onAutoDetect,
                enabled = !busy,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("tg_auto_detect_group_btn")
            ) {
                Icon(Icons.Rounded.Radar, contentDescription = null, tint = WarmBlueAccent, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Auto-Detect Group", color = colors.textPrimary, fontWeight = FontWeight.SemiBold)
            }

            detectedGroups.forEach { g ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.canvas)
                        .border(1.dp, colors.hairline, RoundedCornerShape(12.dp))
                        .clickable { onSelectAndAudit(g.chatId) }
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(g.title, color = colors.textPrimary, fontFamily = SansFontFamily, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${TelegramRedactor.maskChatId(g.chatId)} • ${g.type} • forum=${g.isForum}", color = colors.textSecondary, fontFamily = MonoFontFamily, fontSize = 10.sp)
                    }
                    Text("Audit", color = WarmBlueAccent, fontFamily = SansFontFamily, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
            }

            OutlinedTextField(
                value = manualChatId,
                onValueChange = onManualChatIdChange,
                label = { Text("Manual Supergroup Chat ID", fontSize = 12.sp) },
                placeholder = { Text("-100<GROUP_ID>", fontSize = 12.sp) },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("tg_manual_chat_id_input")
            )

            if (auditResult != null) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(if (auditResult.passed) colors.emerald.copy(alpha = 0.12f) else colors.crimson.copy(alpha = 0.10f))
                        .border(1.dp, if (auditResult.passed) colors.emerald.copy(alpha = 0.35f) else colors.crimson.copy(alpha = 0.35f), RoundedCornerShape(14.dp))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = if (auditResult.passed) "Security Audit PASSED • ${auditResult.title}" else "Security Audit FAILED",
                        color = if (auditResult.passed) colors.emerald else colors.crimson,
                        fontFamily = SansFontFamily,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Supergroup=${auditResult.type} • Forum=${auditResult.isForum} • Private=${auditResult.isPrivateNoUsername}",
                        color = colors.textSecondary,
                        fontFamily = MonoFontFamily,
                        fontSize = 10.sp
                    )
                    auditResult.failures.forEach { f ->
                        Text("• $f", color = colors.crimson, fontFamily = SansFontFamily, fontSize = 11.sp)
                    }
                }
            }

            if (errorMsg != null) {
                Text(errorMsg, color = colors.crimson, fontFamily = MonoFontFamily, fontSize = 10.sp)
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onBack, shape = RoundedCornerShape(14.dp), modifier = Modifier.height(48.dp)) {
                    Text("Back", color = colors.textPrimary)
                }
                if (auditResult?.passed != true) {
                    Button(
                        onClick = { onSelectAndAudit(manualChatId) },
                        enabled = !busy && manualChatId.trim().startsWith("-100"),
                        colors = ButtonDefaults.buttonColors(containerColor = colors.accentPrimary, contentColor = colors.onAccentPrimary),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("tg_audit_group_btn")
                    ) {
                        if (busy) CircularProgressIndicator(strokeWidth = 2.dp, color = colors.onAccentPrimary, modifier = Modifier.size(16.dp))
                        else Text("Audit Group", fontWeight = FontWeight.SemiBold)
                    }
                } else {
                    Button(
                        onClick = onNext,
                        colors = ButtonDefaults.buttonColors(containerColor = colors.emerald, contentColor = Color.White),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("tg_group_next_btn")
                    ) {
                        Text("Next: Topics", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
private fun TopicsAndPinStep(
    topicGroundId: Long,
    topicMainId: Long,
    protectContent: Boolean,
    busy: Boolean,
    errorMsg: String?,
    recoverNotice: String?,
    onToggleProtectContent: (Boolean) -> Unit,
    onAutoCreateTopics: () -> Unit,
    onRecoverFromPinned: () -> Unit,
    onBack: () -> Unit,
    onComplete: () -> Unit
) {
    val colors = MiCamThemeTokens.colors
    val ready = topicGroundId > 1L && topicMainId > 1L

    HairlineCard(shapeRadiusDp = 20, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Topics & First Pinned Card", color = colors.textPrimary, fontFamily = SansFontFamily, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            Text("Videos are strictly routed into dedicated camera topics—never # General.", color = colors.textSecondary, fontFamily = SansFontFamily, fontSize = 12.sp)

            TopicStatusRow("# General (Status Card Only)", "Thread 1", true)
            TopicStatusRow("Ground Floor", if (topicGroundId > 1L) "Thread $topicGroundId" else "Not created", topicGroundId > 1L)
            TopicStatusRow("Main Floor", if (topicMainId > 1L) "Thread $topicMainId" else "Not created", topicMainId > 1L)

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = onAutoCreateTopics,
                    enabled = !busy && !ready,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("tg_create_topics_btn")
                ) {
                    Icon(Icons.Rounded.AutoAwesome, contentDescription = null, tint = WarmBlueAccent, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Auto-Create", color = colors.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
                OutlinedButton(
                    onClick = onRecoverFromPinned,
                    enabled = !busy,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("tg_recover_topics_btn")
                ) {
                    Icon(Icons.Rounded.Security, contentDescription = null, tint = colors.textSecondary, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Recover", color = colors.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            }

            if (recoverNotice != null) {
                Text(recoverNotice, color = colors.textSecondary, fontFamily = MonoFontFamily, fontSize = 10.sp)
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.canvas)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
                    Icon(Icons.Rounded.Lock, contentDescription = null, tint = colors.emerald, modifier = Modifier.size(16.dp))
                    Column {
                        Text("Protect Content", color = colors.textPrimary, fontFamily = SansFontFamily, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        Text("Blocks forwarding & saving in Telegram", color = colors.textTertiary, fontFamily = SansFontFamily, fontSize = 10.sp)
                    }
                }
                Switch(
                    checked = protectContent,
                    onCheckedChange = onToggleProtectContent,
                    colors = SwitchDefaults.colors(checkedThumbColor = Color.White, checkedTrackColor = colors.emerald)
                )
            }

            if (errorMsg != null) {
                Text(errorMsg, color = colors.crimson, fontFamily = MonoFontFamily, fontSize = 10.sp)
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onBack, shape = RoundedCornerShape(14.dp), modifier = Modifier.height(48.dp)) {
                    Text("Back", color = colors.textPrimary)
                }
                Button(
                    onClick = onComplete,
                    enabled = !busy && ready,
                    colors = ButtonDefaults.buttonColors(containerColor = colors.emerald, contentColor = Color.White),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("tg_complete_setup_btn")
                ) {
                    if (busy) CircularProgressIndicator(strokeWidth = 2.dp, color = Color.White, modifier = Modifier.size(16.dp))
                    else Text("Complete Setup & Pin", fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun TopicStatusRow(title: String, meta: String, ready: Boolean) {
    val colors = MiCamThemeTokens.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(colors.canvas)
            .border(1.dp, colors.hairline, RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column {
            Text(title, color = colors.textPrimary, fontFamily = SansFontFamily, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            Text(meta, color = colors.textSecondary, fontFamily = MonoFontFamily, fontSize = 10.sp)
        }
        Icon(
            Icons.Rounded.CheckCircle,
            contentDescription = if (ready) "Ready" else "Pending",
            tint = if (ready) colors.emerald else colors.hairlineStrong,
            modifier = Modifier.size(18.dp)
        )
    }
}
