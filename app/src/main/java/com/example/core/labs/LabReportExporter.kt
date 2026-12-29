package com.example.core.labs

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.FileProvider
import com.example.core.network.NetworkStatus
import com.example.core.protocol.CameraDeviceState
import com.example.core.protocol.TraceEntry
import com.example.core.telegram.TelegramRedactor
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Generates a single readable, privacy-sanitised plain-text UTF-8 diagnostic report
 * inside `cacheDir/lab_exports/MiCam_LabReport_YYYYMMDD_HHmmss.txt` (`text/plain`).
 *
 * Security rule: NEVER include passwords, serviceToken, ssecurity, passToken, Telegram bot tokens,
 * `/bot<token>` URLs, unmasked chat_ids, private keys, or raw `.mp4` videos.
 */
object LabReportExporter {

    private const val MAX_EVENTS_BYTES = 60_000

    private val prettyJson = Json { prettyPrint = true; encodeDefaults = true }
    private val compactJson = Json { encodeDefaults = true }

    fun sanitizeText(input: String): String =
        com.example.core.logging.LogSanitizer.sanitize(
            com.example.feature.surveillance.SurveillanceRedactor.sanitize(
                TelegramRedactor.sanitize(input)
            )
        )

    @Serializable
    data class EnvironmentInfo(
        val phoneManufacturer: String,
        val phoneModel: String,
        val androidRelease: String,
        val androidSdkInt: Int,
        val buildId: String,
        val appVersionName: String,
        val appVersionCode: Long,
        val softApInterface: String,
        val softApSubnet: String,
        val upstreamLabel: String,
        val upstreamValidated: Boolean,
        val cameras: List<CameraEnvEntry>,
        val privacyNotice: String = "Credentials, tokens, bot URLs, unmasked chat_ids, and raw MP4 files are strictly excluded."
    )

    @Serializable
    data class CameraEnvEntry(
        val id: String,
        val displayName: String,
        val model: String,
        val firmware: String,
        val missVersion: String,
        val vendor: String,
        val transportMode: String,
        val lanIp: String,
        val connectionState: String
    )

    fun buildReportText(
        report: LabRunReport,
        env: EnvironmentInfo,
        events: List<TraceEntry>,
        telegramMetricsJson: String? = null
    ): String {
        val sanitizedReport = report.copy(
            subTestResults = report.subTestResults.map { r ->
                r.copy(
                    summary = sanitizeText(r.summary),
                    detail = sanitizeText(r.detail),
                    manualNote = r.manualNote?.let { sanitizeText(it) },
                    metrics = r.metrics.mapValues { sanitizeText(it.value) }
                )
            },
            bottlenecks = report.bottlenecks.map { sanitizeText(it) }
        )

        val dedupedEvents = deduplicateEvents(events)

        return buildString {
            appendLine("=== ENVIRONMENT ===")
            appendLine(sanitizeText(prettyJson.encodeToString(env)))
            appendLine()

            appendLine("=== SUMMARY ===")
            appendLine("Run ID: ${sanitizedReport.runId}")
            appendLine("Started: ${sanitizedReport.startedAtIso} | Finished: ${sanitizedReport.finishedAtIso} | Duration: ${"%.1f".format(Locale.US, sanitizedReport.durationMs / 1000f)}s | Aborted: ${sanitizedReport.aborted}")
            appendLine("Counts: PASS=${sanitizedReport.passCount} FAIL=${sanitizedReport.failCount} INCONCLUSIVE=${sanitizedReport.inconclusiveCount} SKIPPED=${sanitizedReport.skippedCount} NOT_RUN=${sanitizedReport.notRunCount}")
            appendLine()
            appendLine("| ID | Test | Verdict | Expected | Actual | Threshold | Time |")
            appendLine("| :--- | :--- | :---: | :--- | :--- | :--- | ---: |")
            for (r in sanitizedReport.subTestResults) {
                val time = if (r.elapsedMs > 0) "${r.elapsedMs}ms" else "—"
                val expected = (r.metrics["expected"] ?: specDefaultExpected(r.id)).replace("|", "/")
                val actual = (r.metrics["actual"] ?: r.summary.ifBlank { "—" }).replace("|", "/")
                val threshold = (r.metrics["threshold"] ?: specDefaultThreshold(r.id)).replace("|", "/")
                appendLine("| ${r.id} | ${r.title} | ${r.status.name} | $expected | $actual | $threshold | $time |")
            }

            val notes = sanitizedReport.subTestResults.filter { !it.manualNote.isNullOrBlank() }
            if (notes.isNotEmpty()) {
                appendLine()
                appendLine("Manual Notes:")
                for (n in notes) {
                    appendLine("- ${n.id} (${n.status.name}): ${n.manualNote}")
                }
            }
            if (sanitizedReport.bottlenecks.isNotEmpty()) {
                appendLine()
                appendLine("Detected Issues:")
                for (b in sanitizedReport.bottlenecks) {
                    appendLine("- $b")
                }
            }
            appendLine()
            val waterfallLines = com.example.core.data.StartupPerfTracker.formatWaterfallReportLines()
            appendLine("Boot Waterfall & Isolation Audit:")
            for (wl in waterfallLines) {
                appendLine(wl)
            }
            appendLine()

            appendLine("=== METRICS ===")
            val metricsMap = linkedMapOf<String, String>()
            metricsMap["boot_waterfall"] = compactJson.encodeToString(waterfallLines)
            metricsMap["telemetry"] = compactJson.encodeToString(sanitizedReport.finalTelemetry)
            for (r in sanitizedReport.subTestResults) {
                if (r.metrics.isNotEmpty()) {
                    metricsMap[r.id] = compactJson.encodeToString(r.metrics)
                }
            }
            if (!telegramMetricsJson.isNullOrBlank()) {
                metricsMap["telegram_vault"] = sanitizeText(telegramMetricsJson)
            }
            for ((k, v) in metricsMap) {
                appendLine("$k: ${sanitizeText(v)}")
            }
            appendLine()

            appendLine("=== EVENTS ===")
            val keptNewestFirst = ArrayList<String>()
            var bytesUsed = 0
            for (line in dedupedEvents.asReversed()) {
                val candidateLen = line.length + 1
                if (bytesUsed + candidateLen > MAX_EVENTS_BYTES) {
                    break
                }
                keptNewestFirst.add(line)
                bytesUsed += candidateLen
            }
            val truncatedCount = dedupedEvents.size - keptNewestFirst.size
            if (truncatedCount > 0) {
                appendLine("... ($truncatedCount older/overflow event lines omitted to stay within ~60 KB)")
            }
            for (line in keptNewestFirst.asReversed()) {
                appendLine(line)
            }
        }.let { raw ->
            val cleaned = com.example.core.logging.LogSanitizer.sanitize(TelegramRedactor.sanitize(raw))
            val audit = com.example.core.logging.LogSanitizer.auditClean(cleaned)
            if (!audit.isClean) {
                "EXPORT BLOCKED (fail-closed LogSanitizer). Violated rules: ${audit.violatedRules.joinToString(", ")}"
            } else {
                cleaned
            }
        }
    }

    fun exportReportTxt(
        context: Context,
        report: LabRunReport,
        cameras: List<CameraDeviceState>,
        network: NetworkStatus,
        events: List<TraceEntry>,
        telegramMetricsJson: String? = null
    ): Pair<File, String> {
        val exportDir = File(context.cacheDir, "lab_exports").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val txtFile = File(exportDir, "MiCam_LabReport_$stamp.txt")

        val pkgInfo = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
        }.getOrNull()
        val versionCode = pkgInfo?.let {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) it.longVersionCode else @Suppress("DEPRECATION") it.versionCode.toLong()
        } ?: 1L

        val env = EnvironmentInfo(
            phoneManufacturer = Build.MANUFACTURER,
            phoneModel = Build.MODEL,
            androidRelease = Build.VERSION.RELEASE ?: "unknown",
            androidSdkInt = Build.VERSION.SDK_INT,
            buildId = Build.DISPLAY ?: Build.ID,
            appVersionName = pkgInfo?.versionName ?: "1.0",
            appVersionCode = versionCode,
            softApInterface = network.softApInterface,
            softApSubnet = network.softApSubnet,
            upstreamLabel = network.upstreamLabel,
            upstreamValidated = network.upstreamValidated,
            cameras = cameras.map { c ->
                CameraEnvEntry(
                    id = c.id,
                    displayName = c.displayName,
                    model = c.model,
                    firmware = c.firmware,
                    missVersion = c.missVersion,
                    vendor = c.vendor,
                    transportMode = c.transportMode.label,
                    lanIp = c.lanIp,
                    connectionState = c.connectionState.name
                )
            }
        )

        val text = buildReportText(report, env, events, telegramMetricsJson)
        txtFile.writeText(text, Charsets.UTF_8)

        // Retain only latest 5 exported .txt files (and clean any legacy .zip files)
        val legacyZips = exportDir.listFiles { f -> f.extension == "zip" }.orEmpty()
        legacyZips.forEach { runCatching { it.delete() } }
        val existing = exportDir.listFiles { f -> f.extension == "txt" }?.sortedByDescending { it.lastModified() }.orEmpty()
        existing.drop(5).forEach { runCatching { it.delete() } }

        return txtFile to text
    }

    fun buildShareIntent(context: Context, txtFile: File): Intent {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            txtFile
        )
        return Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "MiCam Lab Diagnostic Report (${txtFile.name})")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun deduplicateEvents(events: List<TraceEntry>): List<String> {
        if (events.isEmpty()) return emptyList()
        val out = mutableListOf<String>()
        var lastKey: String? = null
        var lastLine = ""
        var repeatCount = 0

        fun flushLast() {
            if (lastKey == null) return
            if (repeatCount > 1) {
                out.add("$lastLine (x$repeatCount)")
            } else {
                out.add(lastLine)
            }
        }

        for (e in events) {
            val safeMsg = sanitizeText(e.message)
            val key = "${e.tag.label}|${e.level.name}|$safeMsg"
            if (key == lastKey) {
                repeatCount++
            } else {
                flushLast()
                lastKey = key
                lastLine = "${e.timestamp} [${e.tag.label}/${e.level.name}] $safeMsg"
                repeatCount = 1
            }
        }
        flushLast()
        return out
    }

    private fun specDefaultExpected(id: String): String = when {
        id.startsWith("M6") -> "firstFrameGreenPct <= 65% all cycles"
        id == "M5.4" -> "getMe + audit + topic/pin ping OK"
        id == "M4.3" -> "Valid ftyp/moov/mdat & uptime stable"
        id == "M1.2" -> "Drop < 2%, 90Hz jank < 15%"
        else -> "Healthy PASS"
    }

    private fun specDefaultThreshold(id: String): String = when {
        id.startsWith("M6") -> "green<=65%"
        id == "M5.4" -> "HTTPS 200 & private forum"
        id == "M1.3" -> "switch<3000ms"
        id == "M4.1" -> "entries>0"
        else -> "default"
    }
}
