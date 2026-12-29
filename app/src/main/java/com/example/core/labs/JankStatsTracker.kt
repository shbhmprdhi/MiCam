package com.example.core.labs

import android.app.Activity
import android.os.Build
import androidx.metrics.performance.JankStats
import androidx.metrics.performance.PerformanceMetricsState
import com.example.core.protocol.ConnectionTraceLog
import com.example.core.protocol.TraceTag
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale

data class JankSnapshot(
    val totalFrames: Long = 0L,
    val jankyFrames: Long = 0L,
    val jankPct: Float = 0f,
    val lastFrameDurationMs: Float = 0f,
    val maxFrameDurationMs: Float = 0f,
    val activeScreen: String = "Home",
    val targetRefreshHz: Float = 90f
)

private data class RawFrameSample(
    val uiNs: Long,
    val isJank: Boolean,
    val screen: String,
    val suspectedState: String,
    val timestampMs: Long
)

/**
 * Wraps Jetpack JankStats (androidx.metrics:metrics-performance:1.0.0) on MainActivity's window
 * while keeping 100% of aggregation, throttling, and trace logging OFF the UI thread.
 */
class JankStatsTracker(activity: Activity) {

    private val _snapshot = MutableStateFlow(JankSnapshot())
    val snapshot: StateFlow<JankSnapshot> = _snapshot.asStateFlow()

    private val targetHz: Float = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            activity.display?.refreshRate ?: 90f
        } else {
            @Suppress("DEPRECATION")
            activity.windowManager.defaultDisplay?.refreshRate ?: 90f
        }
    }.getOrDefault(90f).coerceIn(60f, 144f)

    private val budgetNs: Long = (1_000_000_000f / targetHz).toLong()

    private val metricsStateHolder = runCatching {
        PerformanceMetricsState.getHolderForHierarchy(activity.window.decorView)
    }.getOrNull()

    private val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val sampleChannel = Channel<RawFrameSample>(
        capacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    @Volatile private var currentScreen = "Home"
    @Volatile private var suspectedState = "idle"
    @Volatile private var resetRequested = false

    private var totalFrames = 0L
    private var jankyFrames = 0L
    private var maxDurationNs = 0L
    private var lastSnapshotEmitMs = 0L
    private var lastSnapshotScreen = "Home"
    private var lastJankLogMs = 0L

    init {
        workerScope.launch {
            for (sample in sampleChannel) {
                if (resetRequested) {
                    resetRequested = false
                    totalFrames = 0L
                    jankyFrames = 0L
                    maxDurationNs = 0L
                    lastSnapshotEmitMs = 0L
                }
                totalFrames++
                if (sample.isJank) jankyFrames++
                if (sample.uiNs > maxDurationNs) maxDurationNs = sample.uiNs

                val pct = if (totalFrames > 0L) (jankyFrames.toFloat() * 100f / totalFrames.toFloat()) else 0f
                val uiMs = sample.uiNs / 1_000_000f

                // Emit snapshot at most ~1 Hz (or immediately when screen changes) to avoid root churn
                val screenChanged = sample.screen != lastSnapshotScreen
                if (screenChanged || sample.timestampMs - lastSnapshotEmitMs >= SNAPSHOT_THROTTLE_MS) {
                    lastSnapshotEmitMs = sample.timestampMs
                    lastSnapshotScreen = sample.screen
                    _snapshot.value = JankSnapshot(
                        totalFrames = totalFrames,
                        jankyFrames = jankyFrames,
                        jankPct = pct,
                        lastFrameDurationMs = uiMs,
                        maxFrameDurationMs = maxDurationNs / 1_000_000f,
                        activeScreen = sample.screen,
                        targetRefreshHz = targetHz
                    )
                }

                // Log one concise line when a frame exceeds 25 ms (rate-limited off the main thread)
                if (sample.isJank && uiMs > JANK_LOG_THRESHOLD_MS) {
                    if (sample.timestampMs - lastJankLogMs >= JANK_LOG_INTERVAL_MS) {
                        lastJankLogMs = sample.timestampMs
                        val budgetMs = budgetNs / 1_000_000f
                        ConnectionTraceLog.warn(
                            TraceTag.JANK,
                            "${sample.screen} [${sample.suspectedState}]: slow frame ${"%.1f".format(Locale.US, uiMs)}ms (budget ${"%.1f".format(Locale.US, budgetMs)}ms, jank=${"%.1f".format(Locale.US, pct)}%)"
                        )
                    }
                }
            }
        }
    }

    private val jankStats: JankStats? = runCatching {
        JankStats.createAndTrack(activity.window) { frameData ->
            val uiNs = frameData.frameDurationUiNanos
            val isJank = frameData.isJank || uiNs > budgetNs
            sampleChannel.trySend(
                RawFrameSample(
                    uiNs = uiNs,
                    isJank = isJank,
                    screen = currentScreen,
                    suspectedState = suspectedState,
                    timestampMs = System.currentTimeMillis()
                )
            )
        }
    }.getOrNull()

    fun setScreenTag(screenName: String) {
        currentScreen = screenName
        runCatching {
            metricsStateHolder?.state?.putState("Screen", screenName)
        }
    }

    fun setSuspectedState(stateLabel: String) {
        suspectedState = stateLabel
        runCatching {
            metricsStateHolder?.state?.putState("UIState", stateLabel)
        }
    }

    fun resetCounters() {
        resetRequested = true
        _snapshot.value = JankSnapshot(activeScreen = currentScreen, targetRefreshHz = targetHz)
    }

    fun setTrackingEnabled(enabled: Boolean) {
        runCatching { jankStats?.isTrackingEnabled = enabled }
    }

    fun release() {
        setTrackingEnabled(false)
        sampleChannel.close()
        workerScope.cancel()
    }

    companion object {
        private const val SNAPSHOT_THROTTLE_MS = 1_000L
        private const val JANK_LOG_THRESHOLD_MS = 25f
        private const val JANK_LOG_INTERVAL_MS = 2_000L
    }
}
