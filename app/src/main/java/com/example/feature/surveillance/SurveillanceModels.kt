package com.example.feature.surveillance

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable

@Immutable
@Serializable
data class NormBox(
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float
) {
    val cx: Float get() = ((x1 + x2) * 0.5f).coerceIn(0f, 1f)
    val cy: Float get() = ((y1 + y2) * 0.5f).coerceIn(0f, 1f)
    val width: Float get() = (x2 - x1).coerceAtLeast(0f)
    val height: Float get() = (y2 - y1).coerceAtLeast(0f)
}

@Immutable
@Serializable
data class NormPoint(
    val x: Float,
    val y: Float
)

@Serializable
enum class CocoCategory(val displayName: String, val labels: Set<String>) {
    PEOPLE("People", setOf("person")),
    PETS("Pets & Animals", setOf("dog", "cat", "bird", "cow", "horse", "sheep")),
    VEHICLES("Vehicles", setOf("car", "motorcycle", "bicycle", "bus", "truck")),
    BAGS("Bags & Delivery", setOf("backpack", "handbag", "suitcase", "umbrella"));

    companion object {
        fun categoryForLabel(raw: String): CocoCategory? {
            val l = raw.trim().lowercase()
            return entries.firstOrNull { l in it.labels }
        }
    }
}

enum class SurveillanceKind {
    MOTION,
    OBJECT,
    CROSS_CAM
}

enum class SurveillanceModelState {
    NOT_INSTALLED,
    DOWNLOADING,
    READY,
    ERROR
}

@Immutable
data class DetectionModelSpec(
    val id: String,
    val displayName: String,
    val sizeLabel: String,
    val shortBadge: String,
    val detailText: String,
    val inputResolution: String,
    val precision: String,
    val filename: String,
    val downloadUrl: String,
    val minBytes: Long,
    val nominalSizeMb: Float,
    val bundledAssetPath: String? = null
)

object DetectionModelCatalog {
    const val DEFAULT_MODEL_ID = "efficientdet_lite0_int8"

    val models: List<DetectionModelSpec> = listOf(
        DetectionModelSpec(
            id = "efficientdet_lite0_int8",
            displayName = "EfficientDet-Lite0 INT8",
            sizeLabel = "~4.6 MB",
            shortBadge = "Fast Default",
            detailText = "320×320 • INT8 • ~25.7% mAP • Lowest CPU & memory use",
            inputResolution = "320×320",
            precision = "INT8",
            filename = "efficientdet_lite0_int8.tflite",
            downloadUrl = "https://storage.googleapis.com/mediapipe-models/object_detector/efficientdet_lite0/int8/latest/efficientdet_lite0.tflite",
            minBytes = 1_000_000L,
            nominalSizeMb = 4.6f,
            bundledAssetPath = "models/efficientdet_lite0_int8.tflite"
        ),
        DetectionModelSpec(
            id = "efficientdet_lite0_fp16",
            displayName = "EfficientDet-Lite0 FP16",
            sizeLabel = "~7.3 MB",
            shortBadge = "Crisper Scores",
            detailText = "320×320 • FP16 • Half-precision weights for cleaner confidence",
            inputResolution = "320×320",
            precision = "FP16",
            filename = "efficientdet_lite0_fp16.tflite",
            downloadUrl = "https://storage.googleapis.com/mediapipe-models/object_detector/efficientdet_lite0/float16/latest/efficientdet_lite0.tflite",
            minBytes = 3_000_000L,
            nominalSizeMb = 7.3f
        ),
        DetectionModelSpec(
            id = "efficientdet_lite2_int8",
            displayName = "EfficientDet-Lite2 INT8",
            sizeLabel = "~7.5 MB",
            shortBadge = "Small Objects",
            detailText = "448×448 • INT8 • ~34% mAP • Stronger on distant people & pets",
            inputResolution = "448×448",
            precision = "INT8",
            filename = "efficientdet_lite2_int8.tflite",
            downloadUrl = "https://storage.googleapis.com/mediapipe-models/object_detector/efficientdet_lite2/int8/latest/efficientdet_lite2.tflite",
            minBytes = 3_000_000L,
            nominalSizeMb = 7.5f
        ),
        DetectionModelSpec(
            id = "ssd_mobilenet_v2_fp32",
            displayName = "SSD MobileNetV2 FP32",
            sizeLabel = "~11.3 MB",
            shortBadge = "Low Latency",
            detailText = "320×320 • FP32 • Fast MobileNetV2 alternative (~20% mAP)",
            inputResolution = "320×320",
            precision = "FP32",
            filename = "ssd_mobilenet_v2_fp32.tflite",
            downloadUrl = "https://storage.googleapis.com/mediapipe-models/object_detector/ssd_mobilenet_v2/float32/latest/ssd_mobilenet_v2.tflite",
            minBytes = 5_000_000L,
            nominalSizeMb = 11.3f
        ),
        DetectionModelSpec(
            id = "efficientdet_lite2_fp16",
            displayName = "EfficientDet-Lite2 FP16",
            sizeLabel = "~12.1 MB",
            shortBadge = "Balanced Pro",
            detailText = "448×448 • FP16 • Higher-res + half-precision accuracy balance",
            inputResolution = "448×448",
            precision = "FP16",
            filename = "efficientdet_lite2_fp16.tflite",
            downloadUrl = "https://storage.googleapis.com/mediapipe-models/object_detector/efficientdet_lite2/float16/latest/efficientdet_lite2.tflite",
            minBytes = 5_000_000L,
            nominalSizeMb = 12.1f
        ),
        DetectionModelSpec(
            id = "efficientdet_lite2_fp32",
            displayName = "EfficientDet-Lite2 FP32",
            sizeLabel = "~23.1 MB",
            shortBadge = "Max Accuracy",
            detailText = "448×448 • FP32 • Full precision for best detail (heavier CPU)",
            inputResolution = "448×448",
            precision = "FP32",
            filename = "efficientdet_lite2_fp32.tflite",
            downloadUrl = "https://storage.googleapis.com/mediapipe-models/object_detector/efficientdet_lite2/float32/latest/efficientdet_lite2.tflite",
            minBytes = 10_000_000L,
            nominalSizeMb = 23.1f
        )
    )

    fun specFor(id: String?): DetectionModelSpec =
        models.firstOrNull { it.id == id } ?: models.first()
}

@Immutable
data class SurveillanceModelStatus(
    val state: SurveillanceModelState = SurveillanceModelState.NOT_INSTALLED,
    val progressPct: Int = 0,
    val sourceLabel: String = "Not downloaded",
    val sizeMb: Float = 0f,
    val sha256Prefix: String = "",
    val errorMessage: String? = null,
    val selectedModelId: String = DetectionModelCatalog.DEFAULT_MODEL_ID,
    val selectedModelLabel: String = DetectionModelCatalog.specFor(DetectionModelCatalog.DEFAULT_MODEL_ID).displayName,
    val installedModelIds: Set<String> = emptySet()
)

@Immutable
data class SurveillanceDetection(
    val label: String,
    val category: CocoCategory?,
    val confidence: Float,
    val bbox: NormBox
)

@Immutable
data class SurveillanceLiveOverlay(
    val cameraId: String,
    val cameraDid: String,
    val cameraLabel: String,
    val timestampMs: Long,
    val motionPct: Float,
    val detections: List<SurveillanceDetection> = emptyList()
)

@Immutable
data class LiveOverlayState(
    val cameraId: String = "",
    val cameraDid: String = "",
    val cameraLabel: String = "",
    val timestampMs: Long = 0L,
    val motionPct: Float = 0f,
    val clusterCount: Int = 0,
    val motionBoxes: List<NormBox> = emptyList(),
    val motionCentroids: List<NormPoint> = emptyList(),
    val detections: List<SurveillanceDetection> = emptyList(),
    val inferenceMs: Long = 0L,
    val activeFps: Float = 0f,
    val droppedFrames: Long = 0L,
    val threshold: Float = 0.45f,
    val irSuppressed: Boolean = false,
    val loiteringActive: Boolean = false,
    val crossCamActive: Boolean = false,
    val verboseHudLine: String = ""
)

enum class VerboseDecisionLevel {
    INFO,
    MOTION,
    PASS,
    SKIP,
    SUPPRESSED
}

@Immutable
data class VerboseDecisionEntry(
    val id: Long,
    val timestampMs: Long,
    val cameraId: String,
    val line: String,
    val level: VerboseDecisionLevel
)

@Immutable
data class SurveillanceEngineStatus(
    val isRunning: Boolean = false,
    val activeCameraCount: Int = 0,
    val lastTickMs: Long = 0L,
    val groundMotionPct: Float = 0f,
    val mainMotionPct: Float = 0f,
    val totalMotionTriggers: Int = 0,
    val totalObjectEvents: Int = 0,
    val totalCrossCamLinks: Int = 0,
    val avgInferenceMs: Long = 0L,
    val lastInferenceLabel: String = "Idle",
    val statusText: String = "Stopped — tap Watch to monitor 360p feeds",
    val lastAlertCameraId: String? = null,
    val lastAlertCaption: String? = null,
    val lastAlertMs: Long = 0L,
    val overlaysByCamera: Map<String, SurveillanceLiveOverlay> = emptyMap()
)

@Immutable
data class GeminiModelOption(
    val id: String,
    val label: String,
    val subtitle: String,
    val supportsMinimalThinking: Boolean = true
)

object GeminiModels {
    const val DEFAULT_MODEL = "gemini-3.5-flash-lite"
    const val FALLBACK_MODEL = "gemini-3.1-flash-lite"

    val options = listOf(
        GeminiModelOption(
            id = "gemini-3.5-flash-lite",
            label = "Gemini 3.5 Flash-Lite",
            subtitle = "Default • Fast Free-Tier (Minimal thinking)",
            supportsMinimalThinking = true
        ),
        GeminiModelOption(
            id = "gemini-3.1-flash-lite",
            label = "Gemini 3.1 Flash-Lite",
            subtitle = "429 Fallback • Light quota",
            supportsMinimalThinking = true
        ),
        GeminiModelOption(
            id = "gemini-helium",
            label = "Gemini Helium",
            subtitle = "Deep Q&A • Higher latency",
            supportsMinimalThinking = false
        ),
        GeminiModelOption(
            id = "gemini-4-hydrogen",
            label = "Gemini 4 Hydrogen",
            subtitle = "Deep reasoning • Use sparingly on Free Tier",
            supportsMinimalThinking = false
        )
    )

    fun optionFor(id: String): GeminiModelOption =
        options.firstOrNull { it.id == id } ?: options.first()
}

@Immutable
data class SurveillanceQaMessage(
    val id: String,
    val isUser: Boolean,
    val text: String,
    val timestampMs: Long,
    val citedEventIds: List<String> = emptyList(),
    val isError: Boolean = false
)

@Immutable
data class RedFlagFinding(
    val eventId: String?,
    val title: String,
    val detail: String,
    val timestampMs: Long
)

@Immutable
data class TimelineEventMarker(
    val eventId: String,
    val timestampMs: Long,
    val secOfDay: Int,
    val kind: String,
    val label: String,
    val confidence: Float,
    val zoneName: String,
    val snapshotPath: String,
    val bboxNormJson: String,
    val aiSuspicious: Boolean,
    val caption: String
)
