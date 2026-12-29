package com.example.core.protocol

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

enum class TraceTag(val label: String) {
    PERF("PERF"),
    USER("USER"),
    VERIFY("VERIFY"),
    AUTH("AUTH"),
    VENDOR("VENDOR"),
    NET("NET"),
    CS2("CS2"),
    MISS("MISS"),
    MEDIA("MEDIA"),
    CODEC("CODEC"),
    JANK("JANK"),
    LIFE("LIFE"),
    ALARM("ALARM"),
    TG("TG"),
    SURV("SURV"),
    AI("AI"),
    UPDATE("UPDATE"),
    ERR("ERR")
}

enum class TraceLevel {
    INFO,
    OK,
    WARN,
    ERROR
}

data class TraceEntry(
    val seq: Long,
    val timestamp: String,
    val tag: TraceTag,
    val level: TraceLevel,
    val message: String
)

/**
 * Thread-safe live ring buffer (500 entries) powering the Home "Trace" sheet.
 *
 * UI Jank Fix:
 * - Appends write directly to the bounded ring buffer in O(1) with zero list allocation.
 * - A background conflated flusher on [Dispatchers.Default] snapshots and emits [entries]
 *   at most once per 250 ms (4 Hz) so Compose never recomposes on every network packet.
 *
 * Security rule: NEVER pass raw passwords, ssecurity, serviceToken, passToken, or private keys here.
 */
object ConnectionTraceLog {
    private const val MAX_ENTRIES = 500
    private const val FLUSH_INTERVAL_MS = 250L

    private val lock = Any()
    private val buffer = ArrayDeque<TraceEntry>(MAX_ENTRIES)
    private var nextSeq = 1L

    private val dirty = AtomicBoolean(false)
    private val flusherScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _entries = MutableStateFlow<List<TraceEntry>>(emptyList())
    val entries: StateFlow<List<TraceEntry>> = _entries.asStateFlow()

    private val timeFormat = ThreadLocal.withInitial {
        SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    }

    init {
        flusherScope.launch {
            while (true) {
                delay(FLUSH_INTERVAL_MS)
                if (dirty.getAndSet(false)) {
                    val snapshot = synchronized(lock) { buffer.toList() }
                    _entries.value = snapshot
                }
            }
        }
    }

    fun info(tag: TraceTag, message: String) = append(tag, TraceLevel.INFO, message)
    fun ok(tag: TraceTag, message: String) = append(tag, TraceLevel.OK, message)
    fun warn(tag: TraceTag, message: String) = append(tag, TraceLevel.WARN, message)
    fun error(tag: TraceTag, message: String, throwable: Throwable? = null) {
        val full = if (throwable != null) {
            "$message | ${throwable.javaClass.simpleName}: ${throwable.message ?: "no message"}"
        } else {
            message
        }
        append(tag, TraceLevel.ERROR, full)
    }

    fun userAction(cameraName: String, intent: String) =
        append(TraceTag.USER, TraceLevel.INFO, "$cameraName: $intent")

    fun verifyOk(cameraName: String, action: String, detail: String, elapsedMs: Long) =
        append(TraceTag.VERIFY, TraceLevel.OK, "$cameraName: VERIFIED $action (${elapsedMs}ms) — $detail")

    fun verifyFail(cameraName: String, action: String, detail: String, elapsedMs: Long) =
        append(TraceTag.VERIFY, TraceLevel.ERROR, "$cameraName: FAILED $action (${elapsedMs}ms) — $detail")

    fun verifyTimeout(cameraName: String, action: String, detail: String, elapsedMs: Long) =
        append(TraceTag.VERIFY, TraceLevel.WARN, "$cameraName: TIMEOUT $action (${elapsedMs}ms) — $detail")

    fun append(tag: TraceTag, level: TraceLevel, message: String) {
        val safeMessage = com.example.feature.surveillance.SurveillanceRedactor.sanitize(
            com.example.core.telegram.TelegramRedactor.sanitize(message)
        )
        val ts = timeFormat.get()?.format(Date()) ?: "--:--:--.---"
        synchronized(lock) {
            if (buffer.size >= MAX_ENTRIES) {
                buffer.removeFirst()
            }
            buffer.addLast(
                TraceEntry(
                    seq = nextSeq++,
                    timestamp = ts,
                    tag = tag,
                    level = level,
                    message = safeMessage
                )
            )
        }
        dirty.set(true)
    }

    /**
     * Returns an immediate exact snapshot of the ring buffer (for .zip / .txt exports).
     */
    fun snapshotNow(): List<TraceEntry> = synchronized(lock) { buffer.toList() }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
        }
        dirty.set(false)
        _entries.value = emptyList()
    }

    fun formatForClipboard(items: List<TraceEntry> = snapshotNow()): String = buildString {
        appendLine("=== MiCam Connection Trace (${items.size} entries) ===")
        for (e in items) {
            append(e.timestamp)
            append(" [")
            append(e.tag.label)
            append("] ")
            if (e.level == TraceLevel.ERROR) append("ERR: ")
            else if (e.level == TraceLevel.WARN) append("WARN: ")
            appendLine(e.message)
        }
    }

    fun hexPrefix(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset, maxBytes: Int = 24): String {
        if (length <= 0 || offset >= bytes.size) return "<empty>"
        val count = minOf(length, bytes.size - offset, maxBytes)
        val sb = StringBuilder(count * 3 + 4)
        for (i in 0 until count) {
            if (i > 0) sb.append(' ')
            val b = bytes[offset + i].toInt() and 0xFF
            sb.append(HEX_CHARS[b ushr 4])
            sb.append(HEX_CHARS[b and 0x0F])
        }
        if (length > maxBytes) sb.append(" ...")
        return sb.toString()
    }

    fun maskPresence(value: String?): String =
        if (value.isNullOrBlank()) "missing" else "present(${value.length}ch)"

    private const val HEX_CHARS = "0123456789ABCDEF"
}
