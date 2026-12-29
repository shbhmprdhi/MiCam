package com.example.core.data

import android.os.SystemClock
import com.example.core.protocol.ConnectionTraceLog
import com.example.core.protocol.TraceTag
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Strict two-phase offline-WLAN-first startup gate.
 *
 * Phase 0 (gate closed): ONLY minimal Home shell + last clean snapshots + lean Tink `boot_tickets`
 * + `wlan1` probe + local CS2+TCP/MISS 0x100..0x102 + 360p HEVC decoder.
 *
 * Phase 1 (gate open): opens on `dual_360p_ready`, `timeout_3s`, or `user_tab_tap`.
 * Heavy subsystems (Room, Telegram Vault, MediaPipe/Surveillance, Gemini, WorkManager, RDT)
 * call [awaitPhase1] to stay deferred until the gate opens, and call [auditViolation]
 * if invoked prematurely so `isolation_audit` catches leaks with caller class names.
 */
object BootGate {
    private val _isOpen = MutableStateFlow(false)
    val isOpenFlow: StateFlow<Boolean> = _isOpen.asStateFlow()

    val isOpen: Boolean get() = _isOpen.value

    @Volatile
    var openReason: String = "pending"
        private set

    @Volatile
    var openAtElapsedMs: Long = -1L
        private set

    @Volatile
    private var phase0StartMs: Long = -1L

    @Volatile
    private var deferred: CompletableDeferred<String> = CompletableDeferred()
    private val openedOnce = AtomicBoolean(false)

    // Isolation audit counters (must all remain 0 during Phase 0)
    private val roomOpens = AtomicInteger(0)
    private val tgCalls = AtomicInteger(0)
    private val mediaPipeLoads = AtomicInteger(0)
    private val geminiLoads = AtomicInteger(0)
    private val workMgrInits = AtomicInteger(0)
    private val rdtCalls = AtomicInteger(0)

    data class IsolationAudit(
        val roomOpens: Int,
        val tgCalls: Int,
        val mediaPipeLoads: Int,
        val geminiLoads: Int,
        val workMgrInits: Int,
        val rdtCalls: Int
    ) {
        val totalViolations: Int
            get() = roomOpens + tgCalls + mediaPipeLoads + geminiLoads + workMgrInits + rdtCalls

        fun toLogLine(): String =
            "isolation_audit: roomOpens=$roomOpens tgCalls=$tgCalls mediaPipeLoads=$mediaPipeLoads " +
                "geminiLoads=$geminiLoads workMgrInits=$workMgrInits rdtCalls=$rdtCalls"
    }

    fun resetForColdStart() {
        openedOnce.set(false)
        openReason = "pending"
        openAtElapsedMs = -1L
        phase0StartMs = runCatching { SystemClock.elapsedRealtime() }.getOrDefault(0L)
        deferred = CompletableDeferred()
        _isOpen.value = false
        roomOpens.set(0)
        tgCalls.set(0)
        mediaPipeLoads.set(0)
        geminiLoads.set(0)
        workMgrInits.set(0)
        rdtCalls.set(0)
    }

    /**
     * Opens Phase 1 idempotently with the winning trigger reason.
     * Returns true if this call actually opened the gate.
     */
    fun open(reason: String): Boolean {
        if (!openedOnce.compareAndSet(false, true)) return false
        openReason = reason
        openAtElapsedMs = StartupPerfTracker.markPhase1Open(reason)
        _isOpen.value = true
        deferred.complete(reason)
        return true
    }

    /**
     * Suspends until Phase 1 opens. Returns immediately once open.
     */
    suspend fun awaitPhase1(): String = deferred.await()

    fun auditSnapshot(): IsolationAudit = IsolationAudit(
        roomOpens = roomOpens.get(),
        tgCalls = tgCalls.get(),
        mediaPipeLoads = mediaPipeLoads.get(),
        geminiLoads = geminiLoads.get(),
        workMgrInits = workMgrInits.get(),
        rdtCalls = rdtCalls.get()
    )

    fun auditRoomOpen(caller: String = inferCaller()) {
        if (!isOpen) {
            roomOpens.incrementAndGet()
            warnLeak("roomOpens", caller)
        }
    }

    fun auditTelegramCall(caller: String = inferCaller()) {
        if (!isOpen) {
            tgCalls.incrementAndGet()
            warnLeak("tgCalls", caller)
        }
    }

    fun auditMediaPipeLoad(caller: String = inferCaller()) {
        if (!isOpen) {
            mediaPipeLoads.incrementAndGet()
            warnLeak("mediaPipeLoads", caller)
        }
    }

    fun auditGeminiLoad(caller: String = inferCaller()) {
        if (!isOpen) {
            geminiLoads.incrementAndGet()
            warnLeak("geminiLoads", caller)
        }
    }

    fun auditWorkMgrInit(caller: String = inferCaller()) {
        if (!isOpen) {
            workMgrInits.incrementAndGet()
            warnLeak("workMgrInits", caller)
        }
    }

    fun auditRdtCall(caller: String = inferCaller()) {
        if (!isOpen) {
            rdtCalls.incrementAndGet()
            warnLeak("rdtCalls", caller)
        }
    }

    private fun warnLeak(counter: String, caller: String) {
        val now = runCatching { SystemClock.elapsedRealtime() }.getOrDefault(0L)
        val elapsed = if (phase0StartMs > 0L) (now - phase0StartMs).coerceAtLeast(0L) else 0L
        ConnectionTraceLog.warn(
            TraceTag.PERF,
            "[BOOT] WARN phase0_leak $counter caller=$caller elapsed=${elapsed}ms"
        )
    }

    private fun inferCaller(): String {
        val frames = runCatching { Throwable().stackTrace }.getOrNull() ?: return "unknown"
        for (f in frames) {
            val cls = f.className
            if (cls.startsWith("com.example.") && !cls.contains("BootGate")) {
                return "${cls.substringAfterLast('.')}.${f.methodName}"
            }
        }
        return "unknown"
    }
}
