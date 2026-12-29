package com.example.core.data

import android.os.SystemClock
import com.example.core.protocol.ConnectionTraceLog
import com.example.core.protocol.TraceTag
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

data class CameraWaterfall(
    val cameraName: String,
    val dialMs: Long = -1L,
    val punch41Ms: Long = -1L,
    val rdy43Ms: Long = -1L,
    val tcpMs: Long = -1L,
    val miss101Ms: Long = -1L,
    val missCacheHit: Boolean = true,
    val tx102Ms: Long = -1L,
    val firstIdrMs: Long = -1L,
    val codecCfgMs: Long = -1L,
    val renderedMs: Long = -1L,
    val cleanMs: Long = -1L
)

data class WaterfallSnapshot(
    val source: String = "launcher",
    val target: String = "all",
    val coldStart: Boolean = true,
    val mainActivityMs: Long = -1L,
    val fastUiShellMs: Long = -1L,
    val wlanReadyMs: Long = -1L,
    val tinkTicketsMs: Long = -1L,
    val gapToDialMs: Long = -1L,
    val pipEnterMs: Long = -1L,
    val cachedThumbMs: Long = -1L,
    val dualFirstFrameMs: Long = -1L,
    val phase1OpenReason: String = "pending",
    val phase1OpenMs: Long = -1L,
    val cameras: Map<String, CameraWaterfall> = emptyMap(),
    val isolationAudit: BootGate.IsolationAudit = BootGate.IsolationAudit(0, 0, 0, 0, 0, 0)
)

/**
 * Monotonic (`SystemClock.elapsedRealtime()`) startup, stream, and widget waterfall tracker.
 * Emits structured `[BOOT]`, `[WIDGET]`, and `isolation_audit` trace lines and powers both
 * the `Labs` Launch Waterfall mini-bar and the single-file `.txt` Labs report.
 */
object StartupPerfTracker {
    @Volatile private var appStartMs: Long = 0L
    @Volatile private var source: String = "launcher"
    @Volatile private var target: String = "all"
    @Volatile private var coldStart: Boolean = true
    @Volatile private var mainActivityMs: Long = -1L
    @Volatile private var firstUiFrameMs: Long = -1L
    @Volatile private var tinkReadyMs: Long = -1L
    @Volatile private var wlanReadyMs: Long = -1L
    @Volatile private var gapToDialMs: Long = -1L
    @Volatile private var pipEnterMs: Long = -1L
    @Volatile private var cachedThumbMs: Long = -1L
    @Volatile private var dualFirstFrameMs: Long = -1L
    @Volatile private var phase1Reason: String = "pending"
    @Volatile private var phase1Ms: Long = -1L
    @Volatile private var expectedCameras: Int = 2

    private val renderedCameraIds = ConcurrentHashMap.newKeySet<String>()
    private val loggedCleanCameras = ConcurrentHashMap.newKeySet<String>()
    private val camWaterfalls = ConcurrentHashMap<String, CameraWaterfall>()
    private val summaryLogged = AtomicBoolean(false)
    private val coldBootComplete = AtomicBoolean(false)
    private val phase0StartLogged = AtomicBoolean(false)

    private val _waterfallFlow = MutableStateFlow(WaterfallSnapshot())
    val waterfallFlow: StateFlow<WaterfallSnapshot> = _waterfallFlow.asStateFlow()

    @Volatile
    var onDualReadyCallback: (() -> Unit)? = null

    private fun nowMs(): Long = runCatching { SystemClock.elapsedRealtime() }.getOrElse { System.currentTimeMillis() }
    private fun relMs(): Long = if (appStartMs == 0L) 0L else (nowMs() - appStartMs).coerceAtLeast(0L)

    fun markAppOnCreate(src: String = "launcher", tgt: String = "all", cold: Boolean = true) {
        appStartMs = nowMs()
        source = src
        target = tgt
        coldStart = cold
        mainActivityMs = -1L
        firstUiFrameMs = -1L
        tinkReadyMs = -1L
        wlanReadyMs = -1L
        gapToDialMs = -1L
        pipEnterMs = -1L
        cachedThumbMs = -1L
        dualFirstFrameMs = -1L
        phase1Reason = "pending"
        phase1Ms = -1L
        renderedCameraIds.clear()
        loggedCleanCameras.clear()
        camWaterfalls.clear()
        summaryLogged.set(false)
        coldBootComplete.set(false)
        phase0StartLogged.set(true)
        BootGate.resetForColdStart()
        ConnectionTraceLog.info(
            TraceTag.PERF,
            "[BOOT] phase0_start src=$src target=$tgt cold=$cold"
        )
        publishSnapshot()
    }

    fun markLaunchSourceIfWarm(src: String, tgt: String) {
        if (!phase0StartLogged.get()) {
            markAppOnCreate(src = src, tgt = tgt, cold = true)
            return
        }
        source = src
        target = tgt
        coldStart = false
        ConnectionTraceLog.info(
            TraceTag.PERF,
            "[BOOT] phase0_start src=$src target=$tgt cold=false"
        )
        publishSnapshot()
    }

    fun markMainActivityOnCreate() {
        if (appStartMs == 0L) appStartMs = nowMs()
        if (mainActivityMs < 0L) {
            mainActivityMs = relMs()
            publishSnapshot()
        }
    }

    fun markFirstUiFrame() {
        if (appStartMs == 0L) return
        if (firstUiFrameMs < 0L) {
            firstUiFrameMs = relMs()
            ConnectionTraceLog.info(
                TraceTag.PERF,
                "[BOOT] fastUiShell=${firstUiFrameMs}ms wlanReady=${fmt(wlanReadyMs)} tinkTickets=${fmt(tinkReadyMs)} " +
                    "gapToDial=${fmt(gapToDialMs)} pipEnter=${fmtOrNa(pipEnterMs)} cachedThumb=${fmtOrNa(cachedThumbMs)}"
            )
            publishSnapshot()
        }
    }

    fun markPipEnter() {
        if (appStartMs == 0L) appStartMs = nowMs()
        if (pipEnterMs < 0L) {
            pipEnterMs = relMs()
            ConnectionTraceLog.info(TraceTag.PERF, "[BOOT] pipEnter=${pipEnterMs}ms src=$source target=$target")
            publishSnapshot()
        }
    }

    fun markCachedThumb() {
        if (appStartMs == 0L) appStartMs = nowMs()
        if (cachedThumbMs < 0L) {
            cachedThumbMs = relMs()
            ConnectionTraceLog.info(TraceTag.PERF, "[BOOT] cachedThumb=${cachedThumbMs}ms src=$source target=$target")
            publishSnapshot()
        }
    }

    fun markTinkReady() {
        if (appStartMs == 0L) return
        if (tinkReadyMs < 0L) {
            tinkReadyMs = relMs()
            ConnectionTraceLog.info(TraceTag.PERF, "[BOOT] tinkTickets=${tinkReadyMs}ms")
            publishSnapshot()
        }
    }

    fun markWlanReady(iface: String, ip: String) {
        if (appStartMs == 0L) return
        if (wlanReadyMs < 0L) {
            wlanReadyMs = relMs()
            ConnectionTraceLog.info(TraceTag.PERF, "[BOOT] wlanReady=${wlanReadyMs}ms $iface=$ip")
            publishSnapshot()
        }
    }

    fun markPhase1Open(reason: String): Long {
        val at = relMs()
        phase1Reason = reason
        phase1Ms = at
        coldBootComplete.set(true)
        val audit = BootGate.auditSnapshot()
        ConnectionTraceLog.info(TraceTag.PERF, "[BOOT] phase1_open reason=$reason at=${at}ms")
        if (audit.totalViolations == 0) {
            ConnectionTraceLog.ok(TraceTag.PERF, "[BOOT] ${audit.toLogLine()}")
        } else {
            ConnectionTraceLog.warn(TraceTag.PERF, "[BOOT] ${audit.toLogLine()}")
        }
        publishSnapshot()
        return at
    }

    fun setExpectedCameraCount(count: Int) {
        if (count > 0) expectedCameras = count
    }

    fun markCameraDial(cameraName: String) = updateCam(cameraName) { w ->
        val at = relMs()
        if (gapToDialMs < 0L) {
            val base = maxOf(tinkReadyMs, wlanReadyMs)
            if (base >= 0L) gapToDialMs = (at - base).coerceAtLeast(0L)
        }
        if (w.dialMs < 0L) w.copy(dialMs = at) else w
    }

    fun markCameraPunch41(cameraName: String) = updateCam(cameraName) { w ->
        if (w.punch41Ms < 0L) w.copy(punch41Ms = relMs()) else w
    }

    fun markCameraRdy43(cameraName: String) = updateCam(cameraName) { w ->
        if (w.rdy43Ms < 0L) w.copy(rdy43Ms = relMs()) else w
    }

    fun markCameraTcp(cameraName: String) = updateCam(cameraName) { w ->
        if (w.tcpMs < 0L) w.copy(tcpMs = relMs()) else w
    }

    fun markCameraMiss101(cameraName: String, cacheHit: Boolean) = updateCam(cameraName) { w ->
        if (w.miss101Ms < 0L) w.copy(miss101Ms = relMs(), missCacheHit = cacheHit) else w
    }

    fun markCameraTx102(cameraName: String) = updateCam(cameraName) { w ->
        if (w.tx102Ms < 0L) w.copy(tx102Ms = relMs()) else w
    }

    fun markCameraFirstIdr(cameraName: String) = updateCam(cameraName) { w ->
        if (w.firstIdrMs < 0L) w.copy(firstIdrMs = relMs()) else w
    }

    fun markCameraCodecCfg(cameraName: String) = updateCam(cameraName) { w ->
        if (w.codecCfgMs < 0L) w.copy(codecCfgMs = relMs()) else w
    }

    fun markCameraFirstFrame(cameraId: String, cameraName: String) {
        if (appStartMs == 0L || coldBootComplete.get() || BootGate.isOpen) return
        val elapsed = relMs()
        updateCam(cameraName) { w ->
            if (w.renderedMs < 0L) w.copy(renderedMs = elapsed) else w
        }
        if (renderedCameraIds.add(cameraId)) {
            ConnectionTraceLog.ok(TraceTag.PERF, "[BOOT] FirstFrame[$cameraName] (${elapsed}ms)")
            if (renderedCameraIds.size >= expectedCameras && summaryLogged.compareAndSet(false, true)) {
                dualFirstFrameMs = elapsed
                coldBootComplete.set(true)
                val w = camWaterfalls[cameraName]
                ConnectionTraceLog.ok(
                    TraceTag.PERF,
                    "[BOOT] fastUiShell=${fmt(firstUiFrameMs)} wlanReady=${fmt(wlanReadyMs)} tinkTickets=${fmt(tinkReadyMs)} " +
                        "gapToDial=${fmt(gapToDialMs)} dual360pReady=${dualFirstFrameMs}ms lastCam=$cameraName(${fmt(w?.renderedMs ?: elapsed)})"
                )
                BootGate.open("dual_360p_ready")
                onDualReadyCallback?.invoke()
                publishSnapshot()
            }
        }
    }

    fun markCameraCleanFrame(cameraName: String) {
        if (appStartMs == 0L) return
        if (!loggedCleanCameras.add(cameraName)) return
        val existing = camWaterfalls[cameraName]
        if ((coldBootComplete.get() || BootGate.isOpen) && (existing == null || existing.renderedMs < 0L)) {
            return
        }
        val updated = updateCam(cameraName) { w ->
            if (w.cleanMs < 0L) w.copy(cleanMs = relMs()) else w
        }
        logCameraWaterfall(updated)
    }

    fun logWidgetInlineFeed(cameraName: String, event: String, reason: String, avgFps: Float = 0f, avgFrameKb: Int = 0) {
        val fpsText = String.format(Locale.US, "%.2f", avgFps)
        ConnectionTraceLog.info(
            TraceTag.PERF,
            "[WIDGET] $cameraName: inlineFeed $event reason=$reason avgFps=$fpsText avgFrameKB=$avgFrameKb"
        )
    }

    private fun updateCam(cameraName: String, transform: (CameraWaterfall) -> CameraWaterfall): CameraWaterfall {
        val key = cameraName.ifBlank { "cam" }
        val next = camWaterfalls.compute(key) { _, existing ->
            transform(existing ?: CameraWaterfall(cameraName = key))
        } ?: CameraWaterfall(cameraName = key)
        publishSnapshot()
        return next
    }

    private fun logCameraWaterfall(w: CameraWaterfall) {
        ConnectionTraceLog.ok(
            TraceTag.PERF,
            "[BOOT] cam[${w.cameraName}]: dial=${fmt(w.dialMs)} punch41=${fmt(w.punch41Ms)} rdy43=${fmt(w.rdy43Ms)} " +
                "tcp=${fmt(w.tcpMs)} miss101=${fmt(w.miss101Ms)}(cacheHit=${w.missCacheHit}) tx102=${fmt(w.tx102Ms)} " +
                "firstIdr=${fmt(w.firstIdrMs)} codecCfg=${fmt(w.codecCfgMs)} rendered=${fmt(w.renderedMs)} clean=${fmt(w.cleanMs)}"
        )
    }

    private fun publishSnapshot() {
        _waterfallFlow.value = WaterfallSnapshot(
            source = source,
            target = target,
            coldStart = coldStart,
            mainActivityMs = mainActivityMs,
            fastUiShellMs = firstUiFrameMs,
            wlanReadyMs = wlanReadyMs,
            tinkTicketsMs = tinkReadyMs,
            gapToDialMs = gapToDialMs,
            pipEnterMs = pipEnterMs,
            cachedThumbMs = cachedThumbMs,
            dualFirstFrameMs = dualFirstFrameMs,
            phase1OpenReason = phase1Reason,
            phase1OpenMs = phase1Ms,
            cameras = camWaterfalls.toMap(),
            isolationAudit = BootGate.auditSnapshot()
        )
    }

    fun formatWaterfallReportLines(): List<String> {
        val s = _waterfallFlow.value
        val lines = mutableListOf<String>()
        lines += "[BOOT] phase0_start src=${s.source} target=${s.target} cold=${s.coldStart}"
        lines += "[BOOT] fastUiShell=${fmt(s.fastUiShellMs)} wlanReady=${fmt(s.wlanReadyMs)} tinkTickets=${fmt(s.tinkTicketsMs)} " +
            "gapToDial=${fmt(s.gapToDialMs)} pipEnter=${fmtOrNa(s.pipEnterMs)} cachedThumb=${fmtOrNa(s.cachedThumbMs)}"
        s.cameras.values.forEach { w ->
            lines += "[BOOT] cam[${w.cameraName}]: dial=${fmt(w.dialMs)} punch41=${fmt(w.punch41Ms)} rdy43=${fmt(w.rdy43Ms)} " +
                "tcp=${fmt(w.tcpMs)} miss101=${fmt(w.miss101Ms)}(cacheHit=${w.missCacheHit}) tx102=${fmt(w.tx102Ms)} " +
                "firstIdr=${fmt(w.firstIdrMs)} codecCfg=${fmt(w.codecCfgMs)} rendered=${fmt(w.renderedMs)} clean=${fmt(w.cleanMs)}"
        }
        lines += "[BOOT] phase1_open reason=${s.phase1OpenReason} at=${fmt(s.phase1OpenMs)}"
        lines += "[BOOT] ${s.isolationAudit.toLogLine()}"
        return lines
    }

    data class StartupPerfSnapshot(
        val mainActivityMs: Long,
        val firstUiFrameMs: Long,
        val tinkReadyMs: Long,
        val wlanReadyMs: Long,
        val dualFirstFrameMs: Long
    )

    fun snapshot(): StartupPerfSnapshot = StartupPerfSnapshot(
        mainActivityMs = mainActivityMs,
        firstUiFrameMs = firstUiFrameMs,
        tinkReadyMs = tinkReadyMs,
        wlanReadyMs = wlanReadyMs,
        dualFirstFrameMs = dualFirstFrameMs
    )

    private fun fmt(ms: Long): String = if (ms >= 0L) "${ms}ms" else "--"
    private fun fmtOrNa(ms: Long): String = if (ms >= 0L) "${ms}ms" else "n/a"
}
