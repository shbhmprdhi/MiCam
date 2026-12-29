package com.example.core.labs

import android.content.Context
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import com.example.core.network.NetworkStatus
import com.example.core.protocol.CameraDeviceState
import com.example.core.protocol.ConnectionState

/**
 * Collects live system, memory, thermal, network, and camera-engine telemetry
 * for the Labs live dashboard and exported metrics.json / environment.json.
 */
class LabsTelemetryCollector(context: Context) {

    private val appContext = context.applicationContext
    private val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager

    fun readThermalStatusLabel(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return "NOMINAL"
        return when (runCatching { powerManager.currentThermalStatus }.getOrDefault(PowerManager.THERMAL_STATUS_NONE)) {
            PowerManager.THERMAL_STATUS_NONE -> "NONE"
            PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
            PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
            PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
            PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
            PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
            PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
            else -> "UNKNOWN"
        }
    }

    fun readMemoryMb(): Triple<Float, Float, Float> {
        val info = Debug.MemoryInfo()
        Debug.getMemoryInfo(info)
        val totalPssMb = info.totalPss / 1024f
        val nativeHeapMb = Debug.getNativeHeapAllocatedSize() / (1024f * 1024f)
        val rt = Runtime.getRuntime()
        val dalvikHeapMb = (rt.totalMemory() - rt.freeMemory()) / (1024f * 1024f)
        return Triple(totalPssMb, nativeHeapMb, dalvikHeapMb)
    }

    fun sample(
        cameras: List<CameraDeviceState>,
        network: NetworkStatus,
        jank: JankSnapshot
    ): LabLiveTelemetry {
        val (pssMb, nativeMb, dalvikMb) = readMemoryMb()
        val thermal = readThermalStatusLabel()
        val primary = cameras.firstOrNull { it.connectionState == ConnectionState.LIVE } ?: cameras.firstOrNull()
        val totalBitrateKbps = cameras.sumOf { it.telemetry.bitrateKbps.toDouble() }.toFloat()
        val avgRtt = cameras.map { it.telemetry.latencyMs }.filter { it > 0 }.average().let { if (it.isNaN()) 0 else it.toInt() }
        val maxDropPct = cameras.maxOfOrNull { it.telemetry.packetLossPct } ?: 0f
        val droppedPkts = cameras.sumOf { it.telemetry.cs2DroppedPackets }
        val reorderedPkts = cameras.sumOf { it.telemetry.cs2ReorderedPackets }
        val idrDrops = cameras.sumOf { it.telemetry.idrGatePFrameDrops }
        val greenHits = cameras.sumOf { it.telemetry.greenFrameDetections }
        val codecErrors = cameras.sumOf { it.telemetry.codecExceptionCount }
        val activeDec = primary?.telemetry?.decoderName ?: "--"
        val fps = primary?.telemetry?.fps ?: 0f

        return LabLiveTelemetry(
            cs2RttMs = avgRtt,
            bitrateKbps = totalBitrateKbps,
            frameDropPct = maxDropPct,
            uiJankPct = jank.jankPct,
            uiSlowFrames = jank.jankyFrames,
            uiTotalFrames = jank.totalFrames,
            appRamPssMb = pssMb,
            nativeHeapMb = nativeMb,
            dalvikHeapMb = dalvikMb,
            thermalStatus = thermal,
            activeDecoder = activeDec,
            liveFps = fps,
            softApSubnet = if (network.softApInetAddress != null) "${network.softApInterface} ${network.softApSubnet}" else "Offline",
            upstreamLabel = "${network.upstreamLabel}${if (network.upstreamValidated) " (val)" else ""}",
            cs2DroppedPackets = droppedPkts,
            cs2ReorderedPackets = reorderedPkts,
            idrGatePFrameDrops = idrDrops,
            greenFrameDetections = greenHits,
            codecExceptions = codecErrors,
            lastIdrWaitMs = primary?.telemetry?.lastIdrWaitMs ?: 0L,
            gopDurationSec = primary?.telemetry?.gopDurationSec ?: 0f
        )
    }
}
