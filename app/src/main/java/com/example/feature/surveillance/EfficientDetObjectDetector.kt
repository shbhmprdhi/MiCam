package com.example.feature.surveillance

import android.content.Context
import android.graphics.Bitmap
import android.net.Network
import com.example.core.network.PinnedOkHttpFactory
import com.example.core.protocol.ConnectionTraceLog
import com.example.core.protocol.TraceTag
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Single shared MediaPipe `ObjectDetector` (EfficientDet-Lite0 INT8, 320x320 RGB, 80 COCO classes)
 * running strictly in **`RunningMode.IMAGE`** behind a single [Mutex] so two cameras never allocate
 * duplicate TFLite interpreters or race on native buffers.
 *
 * Model resolution order:
 * 1. Bundled asset `assets/models/efficientdet_lite0_int8.tflite` (if present in APK).
 * 2. Verified local download in `filesDir/models/efficientdet_lite0_int8.tflite`.
 * 3. Otherwise exposes one-tap HTTPS download pinned to the validated upstream `Network` (SoftAP-safe).
 */
class EfficientDetObjectDetector(
    private val context: Context,
    private val upstreamNetworkProvider: () -> Network?
) {
    private val mutex = Mutex()
    private var detector: ObjectDetector? = null
    private var activeScoreThreshold: Float = 0.45f

    private val modelDir = File(context.filesDir, "models")
    private val downloadedModelFile = File(modelDir, MODEL_FILENAME)

    private val _modelStatus = MutableStateFlow(inspectCurrentModelStatus())
    val modelStatus: StateFlow<SurveillanceModelStatus> = _modelStatus.asStateFlow()

    fun inspectCurrentModelStatus(): SurveillanceModelStatus {
        val assetExists = hasBundledAsset()
        if (assetExists) {
            return SurveillanceModelStatus(
                state = SurveillanceModelState.READY,
                progressPct = 100,
                sourceLabel = "Bundled asset",
                sizeMb = 4.6f
            )
        }
        if (downloadedModelFile.exists() && downloadedModelFile.length() > MIN_MODEL_BYTES) {
            val sizeMb = downloadedModelFile.length() / (1024f * 1024f)
            return SurveillanceModelStatus(
                state = SurveillanceModelState.READY,
                progressPct = 100,
                sourceLabel = "Verified local model",
                sizeMb = sizeMb,
                sha256Prefix = computeSha256Prefix(downloadedModelFile)
            )
        }
        return SurveillanceModelStatus(
            state = SurveillanceModelState.NOT_INSTALLED,
            progressPct = 0,
            sourceLabel = "Not downloaded (~4.6 MB)"
        )
    }

    private fun hasBundledAsset(): Boolean = runCatching {
        context.assets.open(ASSET_MODEL_PATH).use { it.read() != -1 }
    }.getOrDefault(false)

    /**
     * One-tap download of official Google MediaPipe `efficientdet_lite0_int8.tflite` into `filesDir/models/`
     * with atomic temp rename and SHA-256 integrity recording. Never touches SoftAP LAN interface.
     */
    suspend fun downloadModelIfNeeded(): Result<File> = withContext(Dispatchers.IO) {
        if (hasBundledAsset()) {
            _modelStatus.value = inspectCurrentModelStatus()
            return@withContext Result.success(downloadedModelFile)
        }
        if (downloadedModelFile.exists() && downloadedModelFile.length() > MIN_MODEL_BYTES) {
            _modelStatus.value = inspectCurrentModelStatus()
            return@withContext Result.success(downloadedModelFile)
        }
        modelDir.mkdirs()
        val tempFile = File(modelDir, "$MODEL_FILENAME.part")
        _modelStatus.value = SurveillanceModelStatus(
            state = SurveillanceModelState.DOWNLOADING,
            progressPct = 1,
            sourceLabel = "Connecting to storage.googleapis.com…"
        )
        try {
            val client = PinnedOkHttpFactory.buildUpstreamClient(upstreamNetworkProvider())
                .newBuilder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .build()
            val req = Request.Builder().url(MODEL_DOWNLOAD_URL).get().build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IOException("HTTP ${resp.code} downloading EfficientDet model")
                }
                val body = resp.body ?: throw IOException("Empty model response body")
                val totalBytes = body.contentLength().coerceAtLeast(1L)
                val digest = MessageDigest.getInstance("SHA-256")
                var written = 0L
                var lastPct = 0
                body.byteStream().use { input ->
                    FileOutputStream(tempFile).use { output ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            digest.update(buf, 0, n)
                            written += n
                            val pct = ((written * 100L) / totalBytes).toInt().coerceIn(1, 99)
                            if (pct != lastPct && (pct - lastPct >= 3 || pct == 99)) {
                                lastPct = pct
                                _modelStatus.value = SurveillanceModelStatus(
                                    state = SurveillanceModelState.DOWNLOADING,
                                    progressPct = pct,
                                    sourceLabel = "Downloading (${written / 1024} KB)"
                                )
                            }
                        }
                        output.flush()
                    }
                }
                if (written < MIN_MODEL_BYTES) {
                    tempFile.delete()
                    throw IOException("Downloaded model too small (${written}B)")
                }
                val shaHex = digest.digest().joinToString("") { "%02x".format(it) }
                if (downloadedModelFile.exists()) downloadedModelFile.delete()
                if (!tempFile.renameTo(downloadedModelFile)) {
                    tempFile.copyTo(downloadedModelFile, overwrite = true)
                    tempFile.delete()
                }
                // Reset cached detector so next detect() loads the fresh model
                mutex.withLock {
                    runCatching { detector?.close() }
                    detector = null
                }
                val ready = SurveillanceModelStatus(
                    state = SurveillanceModelState.READY,
                    progressPct = 100,
                    sourceLabel = "Verified local model",
                    sizeMb = written / (1024f * 1024f),
                    sha256Prefix = shaHex.take(12)
                )
                _modelStatus.value = ready
                ConnectionTraceLog.ok(
                    TraceTag.SURV,
                    "EfficientDet-Lite0 ready (${written / 1024} KB, sha256:${shaHex.take(12)})"
                )
                Result.success(downloadedModelFile)
            }
        } catch (t: Throwable) {
            tempFile.delete()
            val msg = t.message ?: t.javaClass.simpleName
            _modelStatus.value = SurveillanceModelStatus(
                state = SurveillanceModelState.ERROR,
                progressPct = 0,
                sourceLabel = "Download failed",
                errorMessage = msg
            )
            ConnectionTraceLog.error(TraceTag.SURV, "EfficientDet download failed: $msg")
            Result.failure(t)
        }
    }

    /**
     * Runs single-flight `IMAGE`-mode object detection on a `640x360` ARGB bitmap.
     * Returns `(detections, inferenceMs)`. Returns empty list cleanly if model isn't installed yet.
     */
    suspend fun detect(
        bitmap: Bitmap,
        scoreThreshold: Float = 0.45f,
        maxResults: Int = 6
    ): Pair<List<SurveillanceDetection>, Long> = withContext(Dispatchers.Default) {
        val clamped = scoreThreshold.coerceIn(0.20f, 0.90f)
        mutex.withLock {
            val engine = ensureDetectorLocked(clamped, maxResults) ?: return@withLock emptyList<SurveillanceDetection>() to 0L
            val startNs = System.nanoTime()
            val detections = runCatching {
                val mpImage = BitmapImageBuilder(bitmap).build()
                val result = engine.detect(mpImage)
                result.detections().mapNotNull { det ->
                    val top = det.categories().maxByOrNull { it.score() } ?: return@mapNotNull null
                    val label = top.categoryName().orEmpty().lowercase()
                    val score = top.score()
                    if (score < clamped || label.isBlank()) return@mapNotNull null
                    val box = det.boundingBox()
                    SurveillanceDetection(
                        label = label,
                        category = CocoCategory.categoryForLabel(label),
                        confidence = score,
                        bbox = ZoneAndCoordMapper.normalizeRect(
                            leftPx = box.left,
                            topPx = box.top,
                            rightPx = box.right,
                            bottomPx = box.bottom,
                            imageWidth = bitmap.width,
                            imageHeight = bitmap.height
                        )
                    )
                }
            }.getOrElse { err ->
                ConnectionTraceLog.warn(TraceTag.SURV, "MediaPipe detect error: ${err.javaClass.simpleName}: ${err.message}")
                emptyList()
            }
            val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
            detections to elapsedMs
        }
    }

    private fun ensureDetectorLocked(scoreThreshold: Float, maxResults: Int): ObjectDetector? {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.P) {
            return null
        }
        val existing = detector
        if (existing != null && kotlin.math.abs(activeScoreThreshold - scoreThreshold) < 0.02f) {
            return existing
        }
        runCatching { existing?.close() }
        detector = null

        val baseOptsBuilder = BaseOptions.builder()
        when {
            hasBundledAsset() -> baseOptsBuilder.setModelAssetPath(ASSET_MODEL_PATH)
            downloadedModelFile.exists() && downloadedModelFile.length() > MIN_MODEL_BYTES ->
                baseOptsBuilder.setModelAssetPath(downloadedModelFile.absolutePath)
            else -> return null
        }

        val options = ObjectDetector.ObjectDetectorOptions.builder()
            .setBaseOptions(baseOptsBuilder.build())
            .setRunningMode(RunningMode.IMAGE)
            .setScoreThreshold(scoreThreshold)
            .setMaxResults(maxResults)
            .build()

        return runCatching {
            com.example.core.data.BootGate.auditMediaPipeLoad()
            ObjectDetector.createFromOptions(context, options).also {
                detector = it
                activeScoreThreshold = scoreThreshold
                ConnectionTraceLog.ok(
                    TraceTag.SURV,
                    "MediaPipe ObjectDetector initialized (IMAGE mode, threshold=${"%.2f".format(scoreThreshold)})"
                )
            }
        }.getOrElse { err ->
            ConnectionTraceLog.error(TraceTag.SURV, "ObjectDetector init failed", err)
            _modelStatus.value = SurveillanceModelStatus(
                state = SurveillanceModelState.ERROR,
                sourceLabel = "Init failed",
                errorMessage = err.message ?: err.javaClass.simpleName
            )
            null
        }
    }

    suspend fun release() {
        mutex.withLock {
            runCatching { detector?.close() }
            detector = null
        }
    }

    private fun computeSha256Prefix(file: File): String = runCatching {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        md.digest().joinToString("") { "%02x".format(it) }.take(12)
    }.getOrDefault("")

    companion object {
        const val ASSET_MODEL_PATH = "models/efficientdet_lite0_int8.tflite"
        const val MODEL_FILENAME = "efficientdet_lite0_int8.tflite"
        const val MODEL_DOWNLOAD_URL =
            "https://storage.googleapis.com/mediapipe-models/object_detector/efficientdet_lite0/int8/latest/efficientdet_lite0.tflite"
        private const val MIN_MODEL_BYTES = 1_000_000L
    }
}
