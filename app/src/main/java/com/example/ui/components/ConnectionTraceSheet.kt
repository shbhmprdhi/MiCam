package com.example.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.IosShare
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.core.labs.LabReportExporter
import com.example.core.protocol.ConnectionTraceLog
import com.example.core.protocol.TraceEntry
import com.example.core.protocol.TraceLevel
import com.example.core.protocol.TraceTag
import com.example.ui.theme.MiCamThemeTokens
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.SansFontFamily
import com.example.ui.theme.WarmBlueAccent
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Scrollable, copyable real-time Connection Trace debug sheet opened from the Home "Trace" pill.
 */
@Composable
fun ConnectionTraceSheet(
    visible: Boolean,
    entries: List<TraceEntry>,
    onClear: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val colors = MiCamThemeTokens.colors
    var filterMode by remember { mutableStateOf("ALL") }

    val filtered = remember(entries, filterMode) {
        when (filterMode) {
            "ALL" -> entries
            "ACTIONS" -> entries.filter { it.tag == TraceTag.USER || it.tag == TraceTag.VERIFY }
            else -> entries.filter { it.tag.label == filterMode }
        }
    }
    val listState = rememberLazyListState()
    val coroutineScope = androidx.compose.runtime.rememberCoroutineScope()

    LaunchedEffect(filtered.size, visible) {
        if (visible && filtered.isNotEmpty()) {
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            val nearBottom = (filtered.lastIndex - lastVisible) <= 8
            if (nearBottom) {
                listState.scrollToItem(filtered.lastIndex)
            }
        }
    }

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn() + slideInVertically { it / 10 },
        exit = fadeOut() + slideOutVertically { it / 10 }
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = if (colors.isDark) 0.65f else 0.55f))
                .clickable(onClick = onDismiss)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = 10.dp, vertical = 14.dp),
            contentAlignment = Alignment.BottomCenter
        ) {
            val sheetShape = RoundedCornerShape(24.dp)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 600.dp)
                    .height(540.dp)
                    .clip(sheetShape)
                    .background(Color(0xFF0D0F13))
                    .border(1.dp, Color.White.copy(alpha = 0.12f), sheetShape)
                    .clickable(enabled = false) {}
                    .testTag("connection_trace_sheet")
            ) {
                // Header
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 18.dp, end = 6.dp, top = 10.dp, bottom = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(
                            text = stringResource(R.string.trace_title),
                            color = Color.White,
                            fontFamily = SansFontFamily,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "${filtered.size} / ${entries.size} events • live CS2/MISS/HEVC",
                            color = Color(0xFF94A3B8),
                            fontFamily = MonoFontFamily,
                            fontSize = 10.sp
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = {
                                val snapshot = filtered.toList()
                                coroutineScope.launch {
                                    val result = withContext(Dispatchers.Default) {
                                        val cleaned = LabReportExporter.sanitizeText(ConnectionTraceLog.formatForClipboard(snapshot))
                                        val audit = com.example.core.logging.LogSanitizer.auditClean(cleaned)
                                        cleaned to audit
                                    }
                                    val (text, audit) = result
                                    if (!audit.isClean) {
                                        Toast.makeText(
                                            context,
                                            "Copy blocked (LogSanitizer: ${audit.violatedRules.joinToString(", ")})",
                                            Toast.LENGTH_LONG
                                        ).show()
                                        return@launch
                                    }
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    cm.setPrimaryClip(ClipData.newPlainText("MiCam Connection Trace", text))
                                    Toast.makeText(context, "Trace copied (${snapshot.size} lines)", Toast.LENGTH_SHORT).show()
                                }
                            },
                            modifier = Modifier.testTag("trace_copy_button")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.ContentCopy,
                                contentDescription = "Copy trace log",
                                tint = Color(0xFF6EE7B7),
                                modifier = Modifier.size(19.dp)
                            )
                        }
                        IconButton(
                            onClick = {
                                val snapshot = filtered.toList()
                                coroutineScope.launch {
                                    val exported = withContext(Dispatchers.IO) {
                                        runCatching {
                                            val body = com.example.core.logging.LogSanitizer.sanitizeOrFailClosed(
                                                LabReportExporter.sanitizeText(ConnectionTraceLog.formatForClipboard(snapshot))
                                            )
                                            val dir = File(context.cacheDir, "lab_exports").apply { mkdirs() }
                                            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                                            val file = File(dir, "MiCam_Trace_$stamp.txt")
                                            file.writeText(body, Charsets.UTF_8)
                                            file
                                        }
                                    }
                                    exported.onSuccess { file ->
                                        runCatching {
                                            val uri = FileProvider.getUriForFile(
                                                context,
                                                "${context.packageName}.fileprovider",
                                                file
                                            )
                                            val share = Intent(Intent.ACTION_SEND).apply {
                                                type = "text/plain"
                                                putExtra(Intent.EXTRA_STREAM, uri)
                                                putExtra(Intent.EXTRA_SUBJECT, "MiCam Trace (${file.name})")
                                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                            }
                                            context.startActivity(Intent.createChooser(share, "Export Trace .txt"))
                                        }.onFailure {
                                            Toast.makeText(context, "Export failed: ${it.message}", Toast.LENGTH_SHORT).show()
                                        }
                                    }.onFailure { err ->
                                        val msg = if (err is SecurityException) {
                                            err.message ?: "Export blocked by LogSanitizer"
                                        } else {
                                            "Could not write trace file"
                                        }
                                        Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                    }
                                }
                            },
                            modifier = Modifier.testTag("trace_export_txt_button")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.IosShare,
                                contentDescription = "Export trace as .txt",
                                tint = Color(0xFF38BDF8),
                                modifier = Modifier.size(19.dp)
                            )
                        }
                        IconButton(
                            onClick = onClear,
                            modifier = Modifier.testTag("trace_clear_button")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.DeleteOutline,
                                contentDescription = "Clear trace log",
                                tint = Color(0xFFCBD5E1),
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        IconButton(
                            onClick = onDismiss,
                            modifier = Modifier.testTag("trace_close_button")
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(30.dp)
                                    .clip(CircleShape)
                                    .background(Color.White.copy(alpha = 0.1f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = stringResource(R.string.cd_close),
                                    tint = Color.White,
                                    modifier = Modifier.size(17.dp)
                                )
                            }
                        }
                    }
                }

                // Filter chips row
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    TraceFilterChip("ALL", filterMode == "ALL") { filterMode = "ALL" }
                    TraceFilterChip("Actions", filterMode == "ACTIONS", tag = "trace_filter_actions") {
                        filterMode = if (filterMode == "ACTIONS") "ALL" else "ACTIONS"
                    }
                    TraceTag.entries.forEach { tag ->
                        TraceFilterChip(tag.label, filterMode == tag.label) {
                            filterMode = if (filterMode == tag.label) "ALL" else tag.label
                        }
                    }
                }

                HorizontalDivider(color = Color.White.copy(alpha = 0.08f))

                if (filtered.isEmpty()) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "No trace events yet. Sign in or tap retry to inspect packets.",
                            color = Color(0xFF64748B),
                            fontFamily = MonoFontFamily,
                            fontSize = 11.sp
                        )
                    }
                } else {
                    SelectionContainer(modifier = Modifier.fillMaxSize()) {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            items(
                                items = filtered,
                                key = { it.seq },
                                contentType = { "trace_row" }
                            ) { entry ->
                                val tagColor = when (entry.tag) {
                                    TraceTag.USER -> Color(0xFFFDE047)
                                    TraceTag.VERIFY -> when (entry.level) {
                                        TraceLevel.OK -> Color(0xFF4ADE80)
                                        TraceLevel.WARN -> Color(0xFFFBBF24)
                                        TraceLevel.ERROR -> Color(0xFFF87171)
                                        TraceLevel.INFO -> Color(0xFF67E8F9)
                                    }
                                    TraceTag.AUTH -> Color(0xFF60A5FA)
                                    TraceTag.VENDOR -> Color(0xFFA78BFA)
                                    TraceTag.NET -> Color(0xFF34D399)
                                    TraceTag.CS2 -> Color(0xFFFBBF24)
                                    TraceTag.MISS -> Color(0xFF38BDF8)
                                    TraceTag.MEDIA -> Color(0xFF4ADE80)
                                    TraceTag.CODEC -> Color(0xFFF472B6)
                                    TraceTag.PERF -> Color(0xFF2DD4BF)
                                    TraceTag.JANK -> Color(0xFFFB923C)
                                    TraceTag.LIFE -> Color(0xFF818CF8)
                                    TraceTag.ALARM -> Color(0xFFEF4444)
                                    TraceTag.TG -> Color(0xFF38BDF8)
                                    TraceTag.SURV -> Color(0xFF10B981)
                                    TraceTag.AI -> Color(0xFFF59E0B)
                                    TraceTag.UPDATE -> Color(0xFF38BDF8)
                                    TraceTag.ERR -> Color(0xFFF87171)
                                }
                                val msgColor = when (entry.level) {
                                    TraceLevel.ERROR -> Color(0xFFFCA5A5)
                                    TraceLevel.WARN -> Color(0xFFFDE68A)
                                    TraceLevel.OK -> Color(0xFFD1FAE5)
                                    TraceLevel.INFO -> Color(0xFFE2E8F0)
                                }
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(Color.White.copy(alpha = if (entry.level == TraceLevel.ERROR) 0.08f else 0.03f))
                                        .padding(horizontal = 8.dp, vertical = 5.dp)
                                ) {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = entry.timestamp,
                                            color = Color(0xFF64748B),
                                            fontFamily = MonoFontFamily,
                                            fontSize = 9.sp
                                        )
                                        Text(
                                            text = entry.tag.label,
                                            color = tagColor,
                                            fontFamily = MonoFontFamily,
                                            fontSize = 9.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                    Spacer(Modifier.height(1.dp))
                                    Text(
                                        text = entry.message,
                                        color = msgColor,
                                        fontFamily = MonoFontFamily,
                                        fontSize = 10.sp,
                                        lineHeight = 14.sp
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    // Reference theme tokens silently to avoid unused warnings if needed
    @Suppress("UNUSED_EXPRESSION") colors
}

@Composable
private fun TraceFilterChip(
    label: String,
    selected: Boolean,
    tag: String? = null,
    onClick: () -> Unit
) {
    val baseMod = Modifier
        .height(34.dp)
        .clip(RoundedCornerShape(999.dp))
        .background(if (selected) WarmBlueAccent else Color.White.copy(alpha = 0.07f))
        .border(
            width = 1.dp,
            color = if (selected) WarmBlueAccent else Color.White.copy(alpha = 0.12f),
            shape = RoundedCornerShape(999.dp)
        )
        .clickable(onClick = onClick)
        .padding(horizontal = 11.dp)
    Box(
        modifier = if (tag != null) baseMod.testTag(tag) else baseMod,
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = if (selected) Color.White else Color(0xFFCBD5E1),
            fontFamily = MonoFontFamily,
            fontSize = 10.sp,
            fontWeight = FontWeight.Medium
        )
    }
}
