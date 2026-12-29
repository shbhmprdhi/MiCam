package com.example.feature.surveillance

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.core.data.datastore.MiCamPreferences
import com.example.ui.theme.MiCamThemeTokens
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.SansFontFamily

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SurveillanceSettingsSheet(
    visible: Boolean,
    prefs: MiCamPreferences,
    isGeminiBusy: Boolean,
    onDismiss: () -> Unit,
    onTestAndSaveKey: (key: String, model: String) -> Unit,
    onRemoveKey: () -> Unit,
    onUpdatePrefs: ((MiCamPreferences) -> MiCamPreferences) -> Unit
) {
    if (!visible) return
    val colors = MiCamThemeTokens.colors
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var apiKeyDraft by remember(prefs.geminiApiKey) { mutableStateOf("") }
    var selectedZoneCam by remember { mutableStateOf("groundfloor") }
    var aliasDraftIdx by remember { mutableStateOf<Int?>(null) }
    var aliasDraftText by remember { mutableStateOf("") }

    val zoneMasks = remember(prefs.survZoneMasksJson) { ZoneAndCoordMapper.decodeZoneMasks(prefs.survZoneMasksJson) }
    val zoneAliasesMap = remember(prefs.survZoneAliasesJson) { ZoneAndCoordMapper.decodeZoneAliases(prefs.survZoneAliasesJson) }
    val activeCats = remember(prefs.survCocoCategoriesJson) { ZoneAndCoordMapper.decodeCocoCategories(prefs.survCocoCategoriesJson) }

    val currentCamMask = zoneMasks[selectedZoneCam] ?: emptySet()
    val currentCamAliases = zoneAliasesMap[selectedZoneCam] ?: ZoneAndCoordMapper.defaultAliasesFor(selectedZoneCam)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = colors.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                text = "Watch & Free-Tier AI Settings",
                color = colors.textPrimary,
                fontFamily = SansFontFamily,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold
            )

            // ---- Gemini Free-Tier API Key Vault ----
            SectionTitle("Gemini Free-Tier API Key Vault")
            Text(
                text = "Honest Free-Tier Note: Paste your own Google AI Studio key (no billing needed). Stored exclusively in Tink + Android Keystore (allowBackup=false), redacted from all Trace logs and .txt Lab exports. On Free Tier, Google may process prompts/images per its API terms.",
                color = colors.textSecondary,
                fontFamily = SansFontFamily,
                fontSize = 11.sp,
                lineHeight = 15.sp
            )
            Text(
                text = "Stored key: ${SurveillanceRedactor.maskApiKey(prefs.geminiApiKey)}",
                color = if (prefs.geminiApiKey.isNotBlank()) colors.emerald else colors.textTertiary,
                fontFamily = MonoFontFamily,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold
            )
            OutlinedTextField(
                value = apiKeyDraft,
                onValueChange = { apiKeyDraft = it },
                label = { Text("Paste Gemini API key (AIza…)", fontSize = 12.sp) },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("watch_settings_api_key_input")
            )
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        val candidate = apiKeyDraft.trim().ifBlank { prefs.geminiApiKey }
                        onTestAndSaveKey(candidate, prefs.geminiModel)
                        apiKeyDraft = ""
                    },
                    enabled = !isGeminiBusy && (apiKeyDraft.isNotBlank() || prefs.geminiApiKey.isNotBlank()),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.accentPrimary,
                        contentColor = colors.onAccentPrimary
                    ),
                    modifier = Modifier.weight(1f).testTag("watch_settings_test_key_btn")
                ) {
                    Text(if (isGeminiBusy) "Checking…" else "Test & Save Key", fontSize = 12.sp)
                }
                if (prefs.geminiApiKey.isNotBlank()) {
                    OutlinedButton(
                        onClick = onRemoveKey,
                        modifier = Modifier.testTag("watch_settings_remove_key_btn")
                    ) {
                        Text("Remove", color = colors.crimson, fontSize = 12.sp)
                    }
                }
            }

            // ---- Model Picker ----
            SectionTitle("Model Picker")
            GeminiModels.options.forEach { opt ->
                val active = prefs.geminiModel == opt.id
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (active) colors.emeraldContainer else colors.surfaceSubtle)
                        .border(1.dp, if (active) colors.emerald.copy(alpha = 0.45f) else colors.hairline, RoundedCornerShape(12.dp))
                        .clickable { onUpdatePrefs { it.copy(geminiModel = opt.id) } }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(opt.label, color = colors.textPrimary, fontFamily = SansFontFamily, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        Text(opt.subtitle, color = colors.textSecondary, fontFamily = MonoFontFamily, fontSize = 10.sp)
                    }
                    if (active) {
                        Text("ACTIVE", color = colors.emerald, fontFamily = MonoFontFamily, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }

            // ---- Quota Cap ----
            SectionTitle("Daily Free-Tier Cap: ${prefs.geminiDailyRpdCap} RPD • Spacing ${prefs.geminiMinSpacingSec}s")
            Slider(
                value = prefs.geminiDailyRpdCap.toFloat(),
                onValueChange = { v -> onUpdatePrefs { it.copy(geminiDailyRpdCap = v.toInt().coerceIn(5, 100)) } },
                valueRange = 5f..100f
            )

            // ---- Cameras & Detection ----
            SectionTitle("Monitored 360p Cameras")
            SettingToggleRow("Ground Floor Watch", prefs.survGroundEnabled) { v ->
                onUpdatePrefs { it.copy(survGroundEnabled = v) }
            }
            SettingToggleRow("Main Floor Watch", prefs.survMainEnabled) { v ->
                onUpdatePrefs { it.copy(survMainEnabled = v) }
            }

            SectionTitle("COCO Category Filters (Zero Extra CPU)")
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                CocoCategory.entries.forEach { cat ->
                    val enabled = cat in activeCats
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(if (enabled) colors.accentPrimary else colors.surfaceSubtle)
                            .border(1.dp, if (enabled) Color.Transparent else colors.hairline, RoundedCornerShape(999.dp))
                            .clickable {
                                val next = if (enabled) activeCats - cat else activeCats + cat
                                onUpdatePrefs { it.copy(survCocoCategoriesJson = ZoneAndCoordMapper.encodeCocoCategories(next)) }
                            }
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                    ) {
                        Text(
                            cat.displayName,
                            color = if (enabled) colors.onAccentPrimary else colors.textSecondary,
                            fontFamily = SansFontFamily,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }

            SectionTitle("Confidence Threshold: ${"%.2f".format(prefs.survConfidenceThreshold)}")
            Slider(
                value = prefs.survConfidenceThreshold,
                onValueChange = { v -> onUpdatePrefs { it.copy(survConfidenceThreshold = v) } },
                valueRange = 0.25f..0.85f
            )

            SectionTitle("Event Cooldown: ${prefs.survCooldownSec}s")
            Slider(
                value = prefs.survCooldownSec.toFloat(),
                onValueChange = { v -> onUpdatePrefs { it.copy(survCooldownSec = v.toInt()) } },
                valueRange = 10f..120f
            )

            SectionTitle("Motion Sensitivity: ${(prefs.survMotionSensitivity * 100).toInt()}%")
            Slider(
                value = prefs.survMotionSensitivity,
                onValueChange = { v -> onUpdatePrefs { it.copy(survMotionSensitivity = v) } },
                valueRange = 0.15f..0.95f
            )

            // ---- Alerts, Retention & Digests ----
            SectionTitle("Loitering, Retention & Digests")
            SettingToggleRow("Loitering Alert (> ${prefs.survLoiteringSec}s)", prefs.survLoiteringEnabled) { v ->
                onUpdatePrefs { it.copy(survLoiteringEnabled = v) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(30, 60).forEach { sec ->
                    SmallChoiceChip("${sec}s", prefs.survLoiteringSec == sec) {
                        onUpdatePrefs { it.copy(survLoiteringSec = sec) }
                    }
                }
                Spacer(Modifier.width(8.dp))
                listOf(7, 14).forEach { days ->
                    SmallChoiceChip("Keep ${days}d", prefs.survRetentionDays == days) {
                        onUpdatePrefs { it.copy(survRetentionDays = days) }
                    }
                }
            }
            SettingToggleRow("Forward Person/Pet Alerts to Telegram Vault", prefs.survTelegramForward) { v ->
                onUpdatePrefs { it.copy(survTelegramForward = v) }
            }
            SettingToggleRow("Auto Event Tagger (Gemini, ≥60s cooldown)", prefs.geminiAutoTagEnabled) { v ->
                onUpdatePrefs { it.copy(geminiAutoTagEnabled = v) }
            }
            SettingToggleRow("Auto-Tag People Only", prefs.geminiAutoTagPersonOnly) { v ->
                onUpdatePrefs { it.copy(geminiAutoTagPersonOnly = v) }
            }
            SettingToggleRow("Hourly Digest (skips quiet hours)", prefs.geminiHourlyDigestEnabled) { v ->
                onUpdatePrefs { it.copy(geminiHourlyDigestEnabled = v) }
            }
            SettingToggleRow("Daily Digest (${formatDigestHour(prefs.geminiDailyDigestHourIst)})", prefs.geminiDailyDigestEnabled) { v ->
                onUpdatePrefs { it.copy(geminiDailyDigestEnabled = v) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(20 to "8 PM IST", 21 to "9 PM IST", 22 to "10 PM IST").forEach { (hr, lbl) ->
                    SmallChoiceChip(lbl, prefs.geminiDailyDigestHourIst == hr) {
                        onUpdatePrefs { it.copy(geminiDailyDigestHourIst = hr, geminiDailyDigestMinuteIst = 0) }
                    }
                }
            }

            // ---- 3x3 Zone Mask & Alias Editor ----
            SectionTitle("3×3 Zone Mask & Alias Editor")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SmallChoiceChip("Ground Floor", selectedZoneCam == "groundfloor") {
                    selectedZoneCam = "groundfloor"; aliasDraftIdx = null
                }
                SmallChoiceChip("Main Floor", selectedZoneCam == "mainfloor") {
                    selectedZoneCam = "mainfloor"; aliasDraftIdx = null
                }
            }
            Text(
                text = "Tap a cell to toggle mask (red = ignored). Long-press label chip below to rename.",
                color = colors.textTertiary,
                fontFamily = SansFontFamily,
                fontSize = 10.sp
            )
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for (row in 0..2) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (col in 0..2) {
                            val idx = row * 3 + col
                            val isMasked = idx in currentCamMask
                            val label = currentCamAliases.getOrElse(idx) { "Zone ${idx + 1}" }
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (isMasked) colors.crimsonContainer else colors.surfaceSubtle)
                                    .border(1.dp, if (isMasked) colors.crimson else colors.hairline, RoundedCornerShape(10.dp))
                                    .clickable {
                                        val nextMask = if (isMasked) currentCamMask - idx else currentCamMask + idx
                                        val updated = zoneMasks + (selectedZoneCam to nextMask)
                                        onUpdatePrefs { it.copy(survZoneMasksJson = ZoneAndCoordMapper.encodeZoneMasks(updated)) }
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = if (isMasked) "MASKED\n$label" else label,
                                    color = if (isMasked) colors.crimson else colors.textPrimary,
                                    fontFamily = MonoFontFamily,
                                    fontSize = 9.sp,
                                    lineHeight = 11.sp
                                )
                            }
                        }
                    }
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                currentCamAliases.forEachIndexed { idx, name ->
                    SmallChoiceChip("Rename: $name", aliasDraftIdx == idx) {
                        aliasDraftIdx = idx
                        aliasDraftText = name
                    }
                }
            }
            if (aliasDraftIdx != null) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = aliasDraftText,
                        onValueChange = { aliasDraftText = it },
                        label = { Text("Zone ${aliasDraftIdx!! + 1} alias") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = {
                            val idx = aliasDraftIdx ?: return@Button
                            val list = currentCamAliases.toMutableList()
                            if (idx in list.indices) {
                                list[idx] = aliasDraftText.trim().ifBlank { "Zone ${idx + 1}" }
                                val updated = zoneAliasesMap + (selectedZoneCam to list)
                                onUpdatePrefs { it.copy(survZoneAliasesJson = ZoneAndCoordMapper.encodeZoneAliases(updated)) }
                            }
                            aliasDraftIdx = null
                        }
                    ) {
                        Text("Save", fontSize = 12.sp)
                    }
                }
            }

            // ---- Home-Screen Widgets ----
            val ctx = androidx.compose.ui.platform.LocalContext.current
            SectionTitle("Home-Screen Widgets")
            Text(
                text = "Pin a Material You resizable card (1×1 PiP shortcut up to 4×3+ inline live feed). Uses your camera's clean local 360p stream.",
                color = colors.textSecondary,
                fontFamily = SansFontFamily,
                fontSize = 11.sp,
                lineHeight = 15.sp
            )
            OutlinedButton(
                onClick = {
                    val cam = prefs.storedCameras.firstOrNull {
                        it.name.contains(selectedZoneCam.removeSuffix("floor"), ignoreCase = true)
                    } ?: prefs.storedCameras.firstOrNull()
                    val did = cam?.did?.ifBlank { selectedZoneCam } ?: selectedZoneCam
                    val name = cam?.name?.ifBlank { selectedZoneCam } ?: selectedZoneCam
                    val pinned = com.example.feature.widgets.MiCamWidgetProvider.pinWidget(ctx, did, name)
                    val msg = if (pinned) {
                        "Widget pin prompt opened"
                    } else {
                        "Long-press Home Screen → Widgets → MiCam"
                    }
                    android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_SHORT).show()
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("pin_widget_btn")
            ) {
                Text("Pin Widget to Home Screen", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }

            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        color = MiCamThemeTokens.colors.textPrimary,
        fontFamily = SansFontFamily,
        fontSize = 13.sp,
        fontWeight = FontWeight.Bold
    )
}

@Composable
private fun SettingToggleRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            color = MiCamThemeTokens.colors.textPrimary,
            fontFamily = SansFontFamily,
            fontSize = 12.sp,
            modifier = Modifier.weight(1f)
        )
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun SmallChoiceChip(label: String, active: Boolean, onClick: () -> Unit) {
    val colors = MiCamThemeTokens.colors
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(if (active) colors.accentPrimary else colors.surfaceSubtle)
            .border(1.dp, if (active) Color.Transparent else colors.hairline, RoundedCornerShape(999.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        Text(
            text = label,
            color = if (active) colors.onAccentPrimary else colors.textSecondary,
            fontFamily = SansFontFamily,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
}

private fun formatDigestHour(hour24: Int): String = when {
    hour24 == 0 -> "12:00 AM IST"
    hour24 < 12 -> "$hour24:00 AM IST"
    hour24 == 12 -> "12:00 PM IST"
    else -> "${hour24 - 12}:00 PM IST"
}
