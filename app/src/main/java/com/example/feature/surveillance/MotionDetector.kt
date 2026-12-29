package com.example.feature.surveillance

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Pure-Kotlin Tier-1 Motion Gate with 8-connected component clustering (zero Android/native deps).
 *
 * Operates on a downscaled `64x36` luma frame (0..255):
 * - Auto-masks the top-left timestamp overlay band (`y < 10%`, `x < 40%`).
 * - Respects an optional 3x3 grid mask (set of masked cell indices 0..8).
 * - Filters isolated single-pixel sensor noise (requires >= 2 active 8-neighbours).
 * - Groups active pixels into contiguous 8-connected clusters, dropping tiny specks (<1.5% area).
 * - Emits up to top 3 tight bounding boxes + `clusterCount` (never a fake full-frame 0..1 box).
 * - Rejects sudden global luminance/exposure/IR shifts (uniform delta or mean luma flip).
 */
class MotionDetector(
    val width: Int = GRID_W,
    val height: Int = GRID_H
) {
    data class MotionCluster(
        val box: NormBox,
        val centroid: NormPoint,
        val cellCount: Int,
        val areaPct: Float
    )

    data class MotionResult(
        val triggered: Boolean,
        val motionPct: Float,
        val bbox: NormBox?,
        val centroid: NormPoint?,
        val globalLuminanceFlip: Boolean,
        val changedCells: Int,
        val activeCells: Int,
        val clusters: List<MotionCluster> = emptyList(),
        val clusterCount: Int = 0,
        val meanLumaDelta: Float = 0f,
        val maskedHits: Int = 0,
        val irReason: String? = null
    )

    private val prevLuma = HashMap<String, IntArray>()

    fun resetCamera(cameraKey: String) {
        prevLuma.remove(cameraKey)
    }

    fun resetAll() {
        prevLuma.clear()
    }

    /**
     * Evaluates a grayscale luma array of length `width * height` (values 0..255).
     *
     * @param sensitivity 0.1f..1.0f (higher = more sensitive, lower pixel delta & area threshold)
     * @param maskedZones3x3 indices 0..8 (row-major) ignored by motion detection
     */
    fun analyzeLuma(
        cameraKey: String,
        luma: IntArray,
        sensitivity: Float = 0.55f,
        maskedZones3x3: Set<Int> = emptySet()
    ): MotionResult {
        require(luma.size == width * height) {
            "Expected ${width * height} luma samples, got ${luma.size}"
        }
        val clampedSens = sensitivity.coerceIn(0.1f, 1.0f)
        val previous = prevLuma[cameraKey]
        prevLuma[cameraKey] = luma.copyOf()

        if (previous == null) {
            return MotionResult(
                triggered = false,
                motionPct = 0f,
                bbox = null,
                centroid = null,
                globalLuminanceFlip = false,
                changedCells = 0,
                activeCells = 0
            )
        }

        // Pixel intensity diff threshold: sens 0.1 -> 38, sens 0.55 -> 25, sens 1.0 -> 12
        val diffThreshold = (41f - clampedSens * 29f).toInt().coerceIn(10, 48)
        // Required active area percentage: sens 0.1 -> 6.0%, sens 0.55 -> 3.4%, sens 1.0 -> 0.9%
        val minMotionPct = (6.6f - clampedSens * 5.7f).coerceIn(0.8f, 8.0f)

        val totalPixels = width * height
        val rawChanged = BooleanArray(totalPixels)
        var activeTotal = 0
        var allFlipCount = 0
        var maskedHits = 0
        var prevSum = 0L
        var currSum = 0L
        var posShiftCount = 0
        var negShiftCount = 0

        val timestampMaxY = (height * TIMESTAMP_BAND_HEIGHT_FRAC).toInt().coerceAtLeast(1)
        val timestampMaxX = (width * TIMESTAMP_BAND_WIDTH_FRAC).toInt().coerceAtLeast(1)

        for (y in 0 until height) {
            val rowOffset = y * width
            val inTsY = y < timestampMaxY
            for (x in 0 until width) {
                val idx = rowOffset + x
                val prevVal = previous[idx]
                val currVal = luma[idx]
                prevSum += prevVal
                currSum += currVal
                val signedDelta = currVal - prevVal
                val delta = abs(signedDelta)
                if (delta >= diffThreshold) {
                    allFlipCount++
                }
                if (signedDelta >= UNIFORM_SHIFT_DELTA_PX) posShiftCount++
                else if (signedDelta <= -UNIFORM_SHIFT_DELTA_PX) negShiftCount++

                // Auto-mask top-left camera timestamp overlay
                if (inTsY && x < timestampMaxX) {
                    if (delta >= diffThreshold) maskedHits++
                    continue
                }
                // Apply user-configured 3x3 zone mask
                if (maskedZones3x3.isNotEmpty()) {
                    val col = ((x.toFloat() / width) * 3f).toInt().coerceIn(0, 2)
                    val row = ((y.toFloat() / height) * 3f).toInt().coerceIn(0, 2)
                    if ((row * 3 + col) in maskedZones3x3) {
                        if (delta >= diffThreshold) maskedHits++
                        continue
                    }
                }
                activeTotal++
                if (delta >= diffThreshold) {
                    rawChanged[idx] = true
                }
            }
        }

        val prevMean = prevSum.toFloat() / totalPixels.toFloat()
        val currMean = currSum.toFloat() / totalPixels.toFloat()
        val meanDelta = currMean - prevMean
        val globalFlipRatio = allFlipCount.toFloat() / totalPixels.toFloat()
        val dominantSameDirRatio = max(posShiftCount, negShiftCount).toFloat() / totalPixels.toFloat()

        // Suppress IR-cut switches, auto-exposure jumps, and uniform global brightness shifts
        val isUniformShift = dominantSameDirRatio >= UNIFORM_SHIFT_RATIO && abs(meanDelta) >= UNIFORM_MEAN_LUMA_DELTA
        if (globalFlipRatio > GLOBAL_FLIP_THRESHOLD || abs(meanDelta) >= GLOBAL_MEAN_FLIP_DELTA || isUniformShift) {
            val pct = max(globalFlipRatio * 100f, dominantSameDirRatio * 100f)
            return MotionResult(
                triggered = false,
                motionPct = pct,
                bbox = null,
                centroid = null,
                globalLuminanceFlip = true,
                changedCells = allFlipCount,
                activeCells = activeTotal,
                meanLumaDelta = meanDelta,
                maskedHits = maskedHits,
                irReason = "IR_FLASH"
            )
        }

        if (activeTotal == 0) {
            return MotionResult(
                triggered = false,
                motionPct = 0f,
                bbox = null,
                centroid = null,
                globalLuminanceFlip = false,
                changedCells = 0,
                activeCells = 0,
                meanLumaDelta = meanDelta,
                maskedHits = maskedHits
            )
        }

        // Morphological noise filter: keep a changed cell only if >= 2 of its 8 neighbours also changed
        val denoised = BooleanArray(totalPixels)
        var changedTotal = 0
        for (y in 0 until height) {
            val rowOffset = y * width
            val y0 = max(0, y - 1)
            val y1 = min(height - 1, y + 1)
            for (x in 0 until width) {
                val idx = rowOffset + x
                if (!rawChanged[idx]) continue
                val x0 = max(0, x - 1)
                val x1 = min(width - 1, x + 1)
                var neighbours = 0
                for (ny in y0..y1) {
                    val nRow = ny * width
                    for (nx in x0..x1) {
                        val nIdx = nRow + nx
                        if (nIdx != idx && rawChanged[nIdx]) neighbours++
                    }
                }
                if (neighbours >= MIN_ACTIVE_NEIGHBOURS) {
                    denoised[idx] = true
                    changedTotal++
                }
            }
        }

        if (changedTotal == 0) {
            return MotionResult(
                triggered = false,
                motionPct = 0f,
                bbox = null,
                centroid = null,
                globalLuminanceFlip = false,
                changedCells = 0,
                activeCells = activeTotal,
                meanLumaDelta = meanDelta,
                maskedHits = maskedHits
            )
        }

        // 8-connected component clustering (BFS over primitive IntArray queue)
        val visited = BooleanArray(totalPixels)
        val queue = IntArray(totalPixels)
        val minClusterCells = max(MIN_CLUSTER_CELLS_ABS, (activeTotal * MIN_CLUSTER_AREA_FRAC).toInt())
        val rawClusters = ArrayList<MotionCluster>(6)
        var survivingCells = 0

        for (startIdx in 0 until totalPixels) {
            if (!denoised[startIdx] || visited[startIdx]) continue
            var head = 0
            var tail = 0
            queue[tail++] = startIdx
            visited[startIdx] = true

            var cMinX = width
            var cMinY = height
            var cMaxX = -1
            var cMaxY = -1
            var cSumX = 0.0
            var cSumY = 0.0
            var count = 0

            while (head < tail) {
                val cur = queue[head++]
                val cy = cur / width
                val cx = cur % width
                count++
                cMinX = min(cMinX, cx)
                cMinY = min(cMinY, cy)
                cMaxX = max(cMaxX, cx)
                cMaxY = max(cMaxY, cy)
                cSumX += cx + 0.5
                cSumY += cy + 0.5

                val y0 = max(0, cy - 1)
                val y1 = min(height - 1, cy + 1)
                val x0 = max(0, cx - 1)
                val x1 = min(width - 1, cx + 1)
                for (ny in y0..y1) {
                    val nRow = ny * width
                    for (nx in x0..x1) {
                        val nIdx = nRow + nx
                        if (denoised[nIdx] && !visited[nIdx]) {
                            visited[nIdx] = true
                            queue[tail++] = nIdx
                        }
                    }
                }
            }

            if (count >= minClusterCells) {
                survivingCells += count
                val box = NormBox(
                    x1 = (cMinX.toFloat() / width).coerceIn(0f, 1f),
                    y1 = (cMinY.toFloat() / height).coerceIn(0f, 1f),
                    x2 = ((cMaxX + 1).toFloat() / width).coerceIn(0f, 1f),
                    y2 = ((cMaxY + 1).toFloat() / height).coerceIn(0f, 1f)
                )
                val centroid = NormPoint(
                    x = (cSumX / count / width).toFloat().coerceIn(0f, 1f),
                    y = (cSumY / count / height).toFloat().coerceIn(0f, 1f)
                )
                val areaPct = (count.toFloat() / activeTotal.toFloat()) * 100f
                rawClusters.add(MotionCluster(box, centroid, count, areaPct))
            }
        }

        if (rawClusters.isEmpty()) {
            return MotionResult(
                triggered = false,
                motionPct = 0f,
                bbox = null,
                centroid = null,
                globalLuminanceFlip = false,
                changedCells = 0,
                activeCells = activeTotal,
                meanLumaDelta = meanDelta,
                maskedHits = maskedHits
            )
        }

        rawClusters.sortByDescending { it.cellCount }
        val largest = rawClusters.first()
        val motionPct = (survivingCells.toFloat() / activeTotal.toFloat()) * 100f

        // Extra guard: if a single contiguous blob covers >75% of masked area AND mean luma moved noticeably,
        // treat it as an auto-exposure / IR shift instead of emitting a bogus full-frame box.
        val largestAreaFrac = largest.cellCount.toFloat() / activeTotal.toFloat()
        if (largestAreaFrac > SINGLE_MASS_IR_CHECK_FRAC && abs(meanDelta) >= SINGLE_MASS_MEAN_DELTA) {
            return MotionResult(
                triggered = false,
                motionPct = motionPct,
                bbox = null,
                centroid = null,
                globalLuminanceFlip = true,
                changedCells = survivingCells,
                activeCells = activeTotal,
                meanLumaDelta = meanDelta,
                maskedHits = maskedHits,
                irReason = "IR_FLASH"
            )
        }

        val topClusters = rawClusters.take(MAX_CLUSTERS)
        return MotionResult(
            triggered = motionPct >= minMotionPct,
            motionPct = motionPct,
            bbox = largest.box,
            centroid = largest.centroid,
            globalLuminanceFlip = false,
            changedCells = survivingCells,
            activeCells = activeTotal,
            clusters = topClusters,
            clusterCount = rawClusters.size,
            meanLumaDelta = meanDelta,
            maskedHits = maskedHits
        )
    }

    /**
     * Converts an ARGB pixel array of size `width * height` into BT.601 grayscale luma (0..255).
     */
    fun analyzeArgb(
        cameraKey: String,
        argbPixels: IntArray,
        sensitivity: Float = 0.55f,
        maskedZones3x3: Set<Int> = emptySet()
    ): MotionResult {
        val luma = IntArray(argbPixels.size) { i ->
            val p = argbPixels[i]
            val r = (p ushr 16) and 0xFF
            val g = (p ushr 8) and 0xFF
            val b = p and 0xFF
            ((299 * r + 587 * g + 114 * b) / 1000).coerceIn(0, 255)
        }
        return analyzeLuma(cameraKey, luma, sensitivity, maskedZones3x3)
    }

    companion object {
        const val GRID_W = 64
        const val GRID_H = 36
        const val TIMESTAMP_BAND_HEIGHT_FRAC = 0.10f
        const val TIMESTAMP_BAND_WIDTH_FRAC = 0.40f
        const val GLOBAL_FLIP_THRESHOLD = 0.45f
        private const val GLOBAL_MEAN_FLIP_DELTA = 22f
        private const val UNIFORM_SHIFT_DELTA_PX = 10
        private const val UNIFORM_SHIFT_RATIO = 0.60f
        private const val UNIFORM_MEAN_LUMA_DELTA = 12f
        private const val MIN_ACTIVE_NEIGHBOURS = 2
        private const val MIN_CLUSTER_AREA_FRAC = 0.015f
        private const val MIN_CLUSTER_CELLS_ABS = 4
        private const val SINGLE_MASS_IR_CHECK_FRAC = 0.75f
        private const val SINGLE_MASS_MEAN_DELTA = 10f
        const val MAX_CLUSTERS = 3
    }
}
