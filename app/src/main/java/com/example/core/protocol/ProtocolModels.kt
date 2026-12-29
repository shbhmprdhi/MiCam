package com.example.core.protocol

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable

@Serializable
enum class StreamQuality(val label: String, val width: Int, val height: Int, val subtype: Int) {
    SD_360P("360p", 640, 360, 1),
    UHD_2K("2K", 2304, 1296, 4)
}

@Serializable
enum class ConnectionState {
    LIVE,
    RECONNECTING,
    OFFLINE
}

@Serializable
enum class TransportMode(val label: String) {
    CS2_TCP("CS2+TCP"),
    CS2_UDP("CS2+UDP")
}

@Serializable
enum class NightVisionMode(val label: String) {
    GLIMMER_COLOR("Glimmer Color"),
    IR_MONOCHROME("IR Mono")
}

/**
 * Persisted inside Tink StreamingAead-encrypted DataStore only.
 */
@Serializable
data class StoredCameraCredentials(
    val did: String,
    val name: String,
    val model: String = "chuangmi.camera.029b06",
    val localIp: String = "",
    val deviceToken: String = "",
    val p2pId: String = "",
    val vendor: String = "cs2",
    val port: Int = 32108,
    val devicePublicKeyB64: String = "",
    val signB64: String = "",
    val clientPublicKeyB64: String = "",
    val clientPrivateKeyB64: String = "",
    val missSessionKeyB64: String = "",
    val crcKey: String = "",
    val license: String = "",
    val initString: String = "",
    val reqKeyHex: String = "",
    val ticketExpiresAtEpochSec: Long = 0L,
    val isOnline: Boolean = false
)

data class MissVendorInfo(
    val did: String,
    val vendor: String,
    val p2pId: String,
    val port: Int,
    val host: String,
    val devicePublicKey: ByteArray,
    val sign: ByteArray,
    val clientPublicKey: ByteArray,
    val clientPrivateKey: ByteArray,
    val missSessionKey: ByteArray,
    val rawFieldKeys: List<String>,
    val crcKey: String = "",
    val license: String = "",
    val initString: String = "",
    val reqKeyHex: String = "",
    val expiresEpochSec: Long = 0L
)

/**
 * Strict RDT allowlist:
 * 1 = MP4 clip download
 * 5 = 640x360 JPEG thumbnail (optional user toggle)
 * 6 = 8-byte little-endian Unix timeline index
 * 11 = PERMANENTLY BLOCKED (unbounded camera heap / firmware crash vector)
 */
object RdtAllowlist {
    const val RDT_MP4_CLIP = 1
    const val RDT_JPEG_THUMB_640X360 = 5
    const val RDT_TIMELINE_INDEX_LE = 6
    const val RDT_BLOCKED_COMMAND_11 = 11

    fun requireAllowed(commandId: Int) {
        if (commandId == RDT_BLOCKED_COMMAND_11) {
            throw SecurityException("RDT command 11 is permanently blocked by MiCam safety policy.")
        }
        if (commandId != RDT_MP4_CLIP && commandId != RDT_JPEG_THUMB_640X360 && commandId != RDT_TIMELINE_INDEX_LE) {
            throw IllegalArgumentException("RDT command $commandId is not in the strict allowlist (1, 5, 6).")
        }
    }
}

/**
 * MISS 3.2.7.0 command codes (0x100 - 0x113) for chuangmi.camera.029b06
 */
object MissCommands {
    const val CMD_AUTH_REQ = 0x100
    const val CMD_AUTH_RES = 0x101
    const val CMD_VIDEO_START = 0x102
    const val CMD_VIDEO_STOP = 0x103
    const val CMD_AUDIO_START = 0x104
    const val CMD_AUDIO_STOP = 0x105
    const val CMD_SPEAKER_START = 0x106
    const val CMD_SPEAKER_RES = 0x107
    const val CMD_SPEAKER_STOP = 0x108
    const val CMD_AUDIO_FORMAT_REQ = 0x10B
    const val CMD_AUDIO_FORMAT_RES = 0x10C
    const val CMD_RDT_CLOSE = 0x110
    const val CMD_MOTOR_REQ = 0x112
    const val CMD_MOTOR_RES = 0x113

    const val CODEC_OPUS_16K = 1032
    const val CODEC_ALAW_8K = 1027
    const val CODEC_HEVC = 5
    const val CODEC_H264 = 4
}

/**
 * MIoT SIID definitions for Xiaomi MJSXJ18CM (chuangmi.camera.029b06).
 * SIID 4 (SD card) is strictly READ-ONLY — Format/Eject are blocked.
 */
data class MiioSpecProperty(
    val siid: Int,
    val piid: Int,
    val name: String,
    val value: String,
    val readOnly: Boolean = siid == 4
) {
    init {
        if (siid == 4 && !readOnly) {
            throw SecurityException("SIID 4 (MicroSD storage) is strictly read-only. Format/Eject disabled.")
        }
    }
}

@Immutable
data class PtzMoveProgress(
    val targetLabel: String,
    val step: Int,
    val maxSteps: Int,
    val targetAngle: Int,
    val targetElevation: Int
)

@Immutable
data class BurglarAlarmState(
    val active: Boolean = false,
    val cameraId: String? = null,
    val remainingSec: Int = 0,
    val totalSec: Int = 0,
    val cooldownSec: Int = 0,
    val error: String? = null
)

@Immutable
data class CameraDeviceState(
    val id: String,
    val did: String = "",
    val displayName: String,
    val model: String = "chuangmi.camera.029b06",
    val firmware: String = "5.1.6_0500",
    val missVersion: String = "3.2.7.0",
    val vendor: String = "cs2",
    val p2pId: String = "",
    val lanIp: String,
    val nightVisionMode: NightVisionMode,
    val connectionState: ConnectionState,
    val activeQuality: StreamQuality = StreamQuality.SD_360P,
    val warmHandoffSecondsLeft: Int = 0,
    val isMuted: Boolean = true,
    val transportMode: TransportMode = TransportMode.CS2_TCP,
    val lastTimestampText: String = "",
    val statusDetail: String = "Waiting for session",
    val telemetry: CameraTelemetry = CameraTelemetry(),
    val ptzAngle: Int? = null,
    val ptzElevation: Int? = null,
    val ptzMoving: Boolean = false,
    val ptzPresetProgress: PtzMoveProgress? = null,
    val sdUsedGb: Float = 0f,
    val sdTotalGb: Float = 128f,
    val sdHealthLabel: String = "Healthy",
    val retentionDaysLeft: Int = 0,
    val motionEventsToday: Int = 0
)

@Immutable
data class CameraTelemetry(
    val fps: Float = 0f,
    val bitrateMbps: Float = 0f,
    val bitrateKbps: Float = 0f,
    val latencyMs: Int = 0,
    val packetLossPct: Float = 0f,
    val droppedFrames: Int = 0,
    val idrGatePFrameDrops: Long = 0L,
    val greenFrameDetections: Int = 0,
    val codecExceptionCount: Int = 0,
    val streamGapCount: Int = 0,
    val lastIdrWaitMs: Long = 0L,
    val gopDurationSec: Float = 0f,
    val cs2DroppedPackets: Long = 0L,
    val cs2ReorderedPackets: Long = 0L,
    val cs2ReceivedPackets: Long = 0L,
    val decoderName: String = "waiting-csd0",
    val decoderStage: Int = 1,
    val isHwDecoder: Boolean = false,
    val csd0Ready: Boolean = false,
    val awaitingIdr: Boolean = true,
    val audioDecodedPackets: Long = 0L,
    val audioPcmBytes: Long = 0L,
    val audioRms: Int = 0,
    val audioUnderruns: Int = 0,
    val bytesReceived: Long = 0L,
    val lastError: String? = null,
    val gopCacheSeconds: Float = 6.5f,
    val thermalStatus: String = "NOMINAL",
    val rssiDbm: Int = 0,
    val ringBufferUsedSlots: Int = 0,
    val ringBufferCapacity: Int = 256,
    val cpuLoadPct: Int = 0
)

fun formatTitleCaseCameraName(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return "Camera"
    // Split camelCase / PascalCase ("GroundFloor" -> "Ground Floor") and normalize underscores
    val spaced = trimmed
        .replace("_", " ")
        .replace(Regex("([a-z0-9])([A-Z])"), "$1 $2")
        .replace(Regex("\\s+"), " ")
        .trim()
    return spaced.split(" ").joinToString(" ") { word ->
        if (word.isEmpty()) word else word.lowercase().replaceFirstChar { it.uppercase() }
    }
}

data class DiscoveryResult(
    val foundCount: Int,
    val subnet: String,
    val cameras: List<CameraDeviceState>,
    val message: String
)

data class DiagnosticRunResult(
    val networkPingOk: Boolean,
    val fpsStabilityOk: Boolean,
    val packetLossOk: Boolean,
    val cs2StreamOk: Boolean,
    val rdtAllowlistOk: Boolean,
    val bandwidthOk: Boolean,
    val latencyMs: Int,
    val bitrateMbps: Float,
    val frameDropPct: Float,
    val cpuLoadPct: Int,
    val rssiDbm: Int,
    val statusText: String
)

interface CameraProtocolEngine {
    val cameraStates: StateFlow<List<CameraDeviceState>>

    suspend fun start()
    suspend fun stop()
    suspend fun discoverCamerasOnLan(): DiscoveryResult
    suspend fun signInXiaomiIndia(email: String, password: String): Result<String>
    suspend fun setCameraMuted(cameraId: String, muted: Boolean)
    suspend fun requestStreamQuality(cameraId: String, quality: StreamQuality, warmHandoff: Boolean)
    suspend fun sendPtzCommand(cameraId: String, panDelta: Int, tiltDelta: Int)
    suspend fun toggleTransportMode(cameraId: String, mode: TransportMode)
    suspend fun runDiagnostics(cameraId: String): DiagnosticRunResult
    suspend fun reconnectCamera(cameraId: String)
    suspend fun readMiioProperties(cameraId: String): List<MiioSpecProperty>
    suspend fun writeMiioProperty(cameraId: String, property: MiioSpecProperty): Result<Unit>
    suspend fun requestRdtCommand(cameraId: String, commandId: Int): Result<ByteArray>
}
