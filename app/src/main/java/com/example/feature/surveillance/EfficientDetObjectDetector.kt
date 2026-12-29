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
 * Single shared MediaPipe `ObjectDetector` (configurable via [DetectionModelCatalog] — EfficientDet-Lite0/Lite2
 * and SSD MobileNetV2, 80 COCO classes) running strictly in **`RunningMode.IMAGE`** behind a single [Mutex]
 * so two cameras never allocate duplicate TFLite interpreters or race on native buffers.
 *
 * Model resolution order for the selected [DetectionModelSpec]:
 * 1. Bundled asset (`spec.bundledAssetPath`, if present in APK).
 * 2. Verified local download in `filesDir/models/<spec.filename>`.
 * 3. Otherwise exposes one-tap HTTPS download pinned to the validated upstream `Network` (SoftAP-safe).
 */
class EfficientDetObjectDetector(
    private val context: Context,
    private val upstreamNetworkProvider: () -> Network?,
    initialModelId: String = DetectionModelCatalog.DEFAULT_MODEL_ID
) {
    private val mutex = Mutex()
    private var detector: ObjectDetector? = null
    private var activeScoreThreshold: Float = 0.45f
    private var activeLoadedModelId: String? = null

    @Volatile
    private var selectedSpec: DetectionModelSpec = DetectionModelCatalog.specFor(initialModelId)

    private val modelDir = File(context.filesDir, "models")

    private val _modelStatus = MutableStateFlow(inspectCurrentModelStatus())
    val modelStatus: StateFlow<SurveillanceModelStatus> = _modelStatus.asStateFlow()

    private fun fileFor(spec: DetectionModelSpec): File = File(modelDir, spec.filename)

    private fun hasBundledAsset(spec: DetectionModelSpec): Boolean {
        val path = spec.bundledAssetPath ?: return false
        return runCatching {
            context.assets.open(path).use { it.read() != -1 }
        }.getOrDefault(false)
    }

    private fun isInstalledOnDisk(spec: DetectionModelSpec): Boolean {
        val f = fileFor(spec)
        return f.exists() && f.length() > spec.minBytes
    }

    private fun computeInstalledIds(): Set<String> =
        DetectionModelCatalog.models
            .filter { hasBundledAsset(it) || isInstalledOnDisk(it) }
            .map { it.id }
            .toSet()

    fun currentModelId(): String = selectedSpec.id

    fun inspectCurrentModelStatus(): SurveillanceModelStatus {
        val spec = selectedSpec
        val installed = computeInstalledIds()
        if (hasBundledAsset(spec)) {
            return SurveillanceModelStatus(
                state = SurveillanceModelState.READY,
                progressPct = 100,
                sourceLabel = "${spec.displayName} • Bundled asset",
                sizeMb = spec.nominalSizeMb,
                selectedModelId = spec.id,
                selectedModelLabel = spec.displayName,
                installedModelIds = installed
            )
        }
        val f = fileFor(spec)
        if (isInstalledOnDisk(spec)) {
            val sizeMb = f.length() / (1024f * 1024f)
            return SurveillanceModelStatus(
                state = SurveillanceModelState.READY,
                progressPct = 100,
                sourceLabel = "${spec.displayName} • Verified local",
                sizeMb = sizeMb,
                sha256Prefix = computeSha256Prefix(f),
                selectedModelId = spec.id,
                selectedModelLabel = spec.displayName,
                installedModelIds = installed
            )
        }
        return SurveillanceModelStatus(
            state = SurveillanceModelState.NOT_INSTALLED,
            progressPct = 0,
            sourceLabel = "${spec.displayName} • Not downloaded (${spec.sizeLabel})",
            selectedModelId = spec.id,
            selectedModelLabel = spec.displayName,
            installedModelIds = installed
        )
    }

    /**
     * Switches the active model selection and resets the cached native `ObjectDetector`
     * so the next frame lazily initializes the newly chosen `.tflite` file.
     */
    suspend fun selectModel(modelId: String): DetectionModelSpec {
        val next = DetectionModelCatalog.specFor(modelId)
        val changed = next.id != selectedSpec.id || activeLoadedModelId != next.id
        selectedSpec = next
        if (changed) {
            mutex.withLock {
                runCatching { detector?.close() }
                detector = null
                activeLoadedModelId = null
            }
        }
        _modelStatus.value = inspectCurrentModelStatus()
        ConnectionTraceLog.info(TraceTag.SURV, "Selected object model: ${next.displayName} (${next.sizeLabel})")
        return next
    }

    /**
     * One-tap download of the specified official Google MediaPipe `.tflite` model into `filesDir/models/`
     * with atomic temp rename and SHA-256 integrity recording. Never touches SoftAP LAN interface.
     */
    suspend fun downloadModelIfNeeded(modelId: String = selectedSpec.id): Result<File> = withContext(Dispatchers.IO) {
        val spec = DetectionModelCatalog.specFor(modelId)
        if (spec.id != selectedSpec.id) {
            selectModel(spec.id)
        }
        val targetFile = fileFor(spec)
        if (hasBundledAsset(spec) || isInstalledOnDisk(spec)) {
            _modelStatus.value = inspectCurrentModelStatus()
            return@withContext Result.success(targetFile)
        }
        modelDir.mkdirs()
        val tempFile = File(modelDir, "${spec.filename}.part")
        val installedBefore = computeInstalledIds()
        _modelStatus.value = SurveillanceModelStatus(
            state = SurveillanceModelState.DOWNLOADING,
            progressPct = 1,
            sourceLabel = "Connecting for ${spec.displayName}…",
            selectedModelId = spec.id,
            selectedModelLabel = spec.displayName,
            installedModelIds = installedBefore
        )
        try {
            val client = PinnedOkHttpFactory.buildUpstreamClient(upstreamNetworkProvider())
                .newBuilder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(90, TimeUnit.SECONDS)
                .build()
            val req = Request.Builder().url(spec.downloadUrl).get().build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IOException("HTTP ${resp.code} downloading ${spec.displayName}")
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
                                    sourceLabel = "Downloading ${spec.displayName} (${written / 1024} KB)",
                                    selectedModelId = spec.id,
                                    selectedModelLabel = spec.displayName,
                                    installedModelIds = installedBefore
                                )
                            }
                        }
                        output.flush()
                    }
                }
                if (written < spec.minBytes) {
                    tempFile.delete()
                    throw IOException("Downloaded model too small (${written}B)")
                }
                val shaHex = digest.digest().joinToString("") { "%02x".format(it) }
                if (targetFile.exists()) targetFile.delete()
                if (!tempFile.renameTo(targetFile)) {
                    tempFile.copyTo(targetFile, overwrite = true)
                    tempFile.delete()
                }
                // Reset cached detector so next detect() loads the fresh model
                mutex.withLock {
                    runCatching { detector?.close() }
                    detector = null
                    activeLoadedModelId = null
                }
                val installedAfter = computeInstalledIds()
                val ready = SurveillanceModelStatus(
                    state = SurveillanceModelState.READY,
                    progressPct = 100,
                    sourceLabel = "${spec.displayName} • Verified local",
                    sizeMb = written / (1024f * 1024f),
                    sha256Prefix = shaHex.take(12),
                    selectedModelId = spec.id,
                    selectedModelLabel = spec.displayName,
                    installedModelIds = installedAfter
                )
                _modelStatus.value = ready
                ConnectionTraceLog.ok(
                    TraceTag.SURV,
                    "${spec.displayName} ready (${written / 1024} KB, sha256:${shaHex.take(12)})"
                )
                Result.success(targetFile)
            }
        } catch (t: Throwable) {
            tempFile.delete()
            val msg = t.message ?: t.javaClass.simpleName
            _modelStatus.value = SurveillanceModelStatus(
                state = SurveillanceModelState.ERROR,
                progressPct = 0,
                sourceLabel = "${spec.displayName} • Download failed",
                errorMessage = msg,
                selectedModelId = spec.id,
                selectedModelLabel = spec.displayName,
                installedModelIds = computeInstalledIds()
            )
            ConnectionTraceLog.error(TraceTag.SURV, "${spec.displayName} download failed: $msg")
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
        val spec = selectedSpec
        val existing = detector
        if (existing != null && activeLoadedModelId == spec.id && kotlin.math.abs(activeScoreThreshold - scoreThreshold) < 0.02f) {
            return existing
        }
        runCatching { existing?.close() }
        detector = null
        activeLoadedModelId = null

        val targetFile = fileFor(spec)
        val baseOptsBuilder = BaseOptions.builder()
        when {
            hasBundledAsset(spec) -> baseOptsBuilder.setModelAssetPath(spec.bundledAssetPath!!)
            isInstalledOnDisk(spec) -> baseOptsBuilder.setModelAssetPath(targetFile.absolutePath)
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
                activeLoadedModelId = spec.id
                ConnectionTraceLog.ok(
                    TraceTag.SURV,
                    "MediaPipe ObjectDetector initialized (${spec.displayName}, IMAGE mode, threshold=${"%.2f".format(scoreThreshold)})"
                )
            }
        }.getOrElse { err ->
            ConnectionTraceLog.error(TraceTag.SURV, "ObjectDetector init failed (${spec.displayName})", err)
            _modelStatus.value = SurveillanceModelStatus(
                state = SurveillanceModelState.ERROR,
                sourceLabel = "${spec.displayName} • Init failed",
                errorMessage = err.message ?: err.javaClass.simpleName,
                selectedModelId = spec.id,
                selectedModelLabel = spec.displayName,
                installedModelIds = computeInstalledIds()
            )
            null
        }
    }

    suspend fun release() {
        mutex.withLock {
            runCatching { detector?.close() }
            detector = null
            activeLoadedModelId = null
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
}
