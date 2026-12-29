package com.example.camera

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Pure normalized metering rectangle in upright frame coordinates `[0f, 1f]`.
 * `(0, 0)` is top-left (sky side in upright orientation), `(1, 1)` is bottom-right.
 */
data class NormalizedMeteringRegion(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val weight: Int
) {
    val centerX: Float get() = (left + right) * 0.5f
    val centerY: Float get() = (top + bottom) * 0.5f
    val width: Float get() = (right - left).coerceAtLeast(0f)
    val height: Float get() = (bottom - top).coerceAtLeast(0f)
}

/**
 * Lightweight 4x3 (12-region) upright spatial scene luminance summary extracted
 * directly from the Y plane of YUV_420_888 frames with zero per-frame heap allocation
 * when backed by [SpatialSceneAnalyzer].
 */
data class SpatialSceneGrid(
    val regionMeans: FloatArray,
    val regionDarkRatios: FloatArray,
    val regionHighlightRatios: FloatArray,
    val meanLuma: Float,
    val p05Luma: Float,
    val p10Luma: Float,
    val p25Luma: Float,
    val p50Luma: Float,
    val p75Luma: Float,
    val p90Luma: Float,
    val p99Luma: Float,
    val darkRatio: Float,
    val deepShadowRatio: Float,
    val highlightClipRatio: Float,
    val upperMeanLuma: Float,
    val subjectMeanLuma: Float,
    val lowerMeanLuma: Float,
    val skyHighlightRatio: Float,
    val shadowedSubjectRatio: Float,
    val skyShadowGap: Float,
    val isOutdoorSkyShadow: Boolean,
    val isIndoorLowLight: Boolean
) {
    val dynamicRange: Float get() = (p90Luma - p10Luma).coerceIn(0f, 1f)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SpatialSceneGrid) return false
        return meanLuma == other.meanLuma &&
            p10Luma == other.p10Luma &&
            p50Luma == other.p50Luma &&
            p90Luma == other.p90Luma &&
            skyShadowGap == other.skyShadowGap &&
            isOutdoorSkyShadow == other.isOutdoorSkyShadow &&
            isIndoorLowLight == other.isIndoorLowLight &&
            regionMeans.contentEquals(other.regionMeans)
    }

    override fun hashCode(): Int {
        var r = regionMeans.contentHashCode()
        r = 31 * r + meanLuma.hashCode()
        r = 31 * r + skyShadowGap.hashCode()
        return r
    }

    companion object {
        const val GRID_COLS = 4
        const val GRID_ROWS = 3
        const val REGION_COUNT = GRID_COLS * GRID_ROWS
        const val MIN_SAMPLE_INTERVAL_MS = 100L
    }
}

/**
 * Reusable zero-allocation analyzer producing [SpatialSceneGrid] from tightly packed
 * Y plane buffers (or byte arrays in JVM tests).
 * Properly rotates raw sensor `(x, y)` coordinates into upright display coordinates
 * so "upper/sky" always matches the top of the recorded video regardless of orientation.
 */
class SpatialSceneAnalyzer {
    private val hist = IntArray(256)
    private val regionCount = IntArray(SpatialSceneGrid.REGION_COUNT)
    private val regionSum = LongArray(SpatialSceneGrid.REGION_COUNT)
    private val regionDark = IntArray(SpatialSceneGrid.REGION_COUNT)
    private val regionBright = IntArray(SpatialSceneGrid.REGION_COUNT)

    fun extractFromPackedYBuffer(
        yBuf: ByteBuffer,
        width: Int,
        height: Int,
        rotationDegrees: Int = 0,
        mirrorHorizontal: Boolean = false,
        colorRangeLimited: Boolean = false,
        targetGridSamples: Int = 48
    ): SpatialSceneGrid? {
        if (width < 4 || height < 4) return null
        val ySize = width * height
        if (yBuf.capacity() < ySize) return null
        val dup = yBuf.duplicate()
        val basePos = 0

        val stepX = max(1, width / targetGridSamples)
        val stepY = max(1, height / targetGridSamples)
        resetAccumulators()

        val normRot = ((rotationDegrees % 360) + 360) % 360
        var total = 0
        var sum = 0L
        var darkCount = 0
        var deepShadowCount = 0
        var clipCount = 0

        val invW = 1f / width.toFloat()
        val invH = 1f / height.toFloat()

        var y = 0
        while (y < height) {
            val rowOff = basePos + y * width
            val sy = (y + 0.5f) * invH
            var x = 0
            while (x < width) {
                val raw = dup.get(rowOff + x).toInt() and 0xFF
                val luma255 = if (colorRangeLimited) {
                    (((raw - 16) * 255) / 219).coerceIn(0, 255)
                } else {
                    raw
                }
                val idx = mapToRegionIndex(
                    sensorX = (x + 0.5f) * invW,
                    sensorY = sy,
                    rotationDegrees = normRot,
                    mirrorHorizontal = mirrorHorizontal
                )
                hist[luma255]++
                sum += luma255
                total++
                regionCount[idx]++
                regionSum[idx] += luma255.toLong()
                if (luma255 < 58) { // ~0.23
                    darkCount++
                    regionDark[idx]++
                }
                if (luma255 < 36) { // ~0.14
                    deepShadowCount++
                }
                if (luma255 >= 244) { // ~0.96
                    clipCount++
                }
                if (luma255 >= 224) { // ~0.88
                    regionBright[idx]++
                }
                x += stepX
            }
            y += stepY
        }

        return finalizeGrid(total, sum, darkCount, deepShadowCount, clipCount)
    }

    fun extractFromByteArray(
        yBytes: ByteArray,
        width: Int,
        height: Int,
        rotationDegrees: Int = 0,
        mirrorHorizontal: Boolean = false,
        colorRangeLimited: Boolean = false,
        targetGridSamples: Int = 48
    ): SpatialSceneGrid? {
        if (width < 4 || height < 4 || yBytes.size < width * height) return null
        val stepX = max(1, width / targetGridSamples)
        val stepY = max(1, height / targetGridSamples)
        resetAccumulators()

        val normRot = ((rotationDegrees % 360) + 360) % 360
        var total = 0
        var sum = 0L
        var darkCount = 0
        var deepShadowCount = 0
        var clipCount = 0

        val invW = 1f / width.toFloat()
        val invH = 1f / height.toFloat()

        var y = 0
        while (y < height) {
            val rowOff = y * width
            val sy = (y + 0.5f) * invH
            var x = 0
            while (x < width) {
                val raw = yBytes[rowOff + x].toInt() and 0xFF
                val luma255 = if (colorRangeLimited) {
                    (((raw - 16) * 255) / 219).coerceIn(0, 255)
                } else {
                    raw
                }
                val idx = mapToRegionIndex(
                    sensorX = (x + 0.5f) * invW,
                    sensorY = sy,
                    rotationDegrees = normRot,
                    mirrorHorizontal = mirrorHorizontal
                )
                hist[luma255]++
                sum += luma255
                total++
                regionCount[idx]++
                regionSum[idx] += luma255.toLong()
                if (luma255 < 58) {
                    darkCount++
                    regionDark[idx]++
                }
                if (luma255 < 36) {
                    deepShadowCount++
                }
                if (luma255 >= 244) {
                    clipCount++
                }
                if (luma255 >= 224) {
                    regionBright[idx]++
                }
                x += stepX
            }
            y += stepY
        }

        return finalizeGrid(total, sum, darkCount, deepShadowCount, clipCount)
    }

    private fun resetAccumulators() {
        hist.fill(0)
        regionCount.fill(0)
        regionSum.fill(0L)
        regionDark.fill(0)
        regionBright.fill(0)
    }

    /**
     * Inverse of [PreviewTransformMath.mapYuvTexCoord]: maps raw sensor UV `(sensorX, sensorY)`
     * into upright display `(ux, uy)` where `uy = 0` is the top edge (sky).
     */
    private fun mapToRegionIndex(
        sensorX: Float,
        sensorY: Float,
        rotationDegrees: Int,
        mirrorHorizontal: Boolean
    ): Int {
        var ux: Float
        var uy: Float
        when (rotationDegrees) {
            90 -> {
                ux = 1f - sensorY
                uy = sensorX
            }
            180 -> {
                ux = 1f - sensorX
                uy = 1f - sensorY
            }
            270 -> {
                ux = sensorY
                uy = 1f - sensorX
            }
            else -> {
                ux = sensorX
                uy = sensorY
            }
        }
        if (mirrorHorizontal) ux = 1f - ux
        val col = (ux * SpatialSceneGrid.GRID_COLS).toInt().coerceIn(0, SpatialSceneGrid.GRID_COLS - 1)
        val row = (uy * SpatialSceneGrid.GRID_ROWS).toInt().coerceIn(0, SpatialSceneGrid.GRID_ROWS - 1)
        return row * SpatialSceneGrid.GRID_COLS + col
    }

    private fun finalizeGrid(
        total: Int,
        sum: Long,
        darkCount: Int,
        deepShadowCount: Int,
        clipCount: Int
    ): SpatialSceneGrid? {
        if (total <= 0) return null
        val means = FloatArray(SpatialSceneGrid.REGION_COUNT)
        val darks = FloatArray(SpatialSceneGrid.REGION_COUNT)
        val brights = FloatArray(SpatialSceneGrid.REGION_COUNT)

        var upperSum = 0f
        var upperBrightSum = 0f
        var subjectSum = 0f
        var subjectDarkSum = 0f
        var lowerSum = 0f

        for (r in 0 until SpatialSceneGrid.GRID_ROWS) {
            for (c in 0 until SpatialSceneGrid.GRID_COLS) {
                val i = r * SpatialSceneGrid.GRID_COLS + c
                val cnt = regionCount[i]
                val m = if (cnt > 0) (regionSum[i].toFloat() / (cnt * 255f)).coerceIn(0f, 1f) else 0f
                val d = if (cnt > 0) (regionDark[i].toFloat() / cnt.toFloat()).coerceIn(0f, 1f) else 0f
                val b = if (cnt > 0) (regionBright[i].toFloat() / cnt.toFloat()).coerceIn(0f, 1f) else 0f
                means[i] = m
                darks[i] = d
                brights[i] = b
                when (r) {
                    0 -> {
                        upperSum += m
                        upperBrightSum += b
                    }
                    1 -> {
                        // Weight center subject columns slightly higher inside mid row
                        val w = if (c == 1 || c == 2) 1.35f else 0.65f
                        subjectSum += m * w
                        subjectDarkSum += d * w
                    }
                    2 -> {
                        lowerSum += m
                    }
                }
            }
        }

        val upperMean = upperSum / 4f
        val skyHighlightRatio = upperBrightSum / 4f
        val midSubjectMean = subjectSum / 4f
        val lowerMean = lowerSum / 4f
        // Subject zone blends mid-row weighted mean with lower-center ground/subject
        val lowerCenterMean = (means[9] + means[10]) * 0.5f
        val subjectMean = midSubjectMean * 0.68f + lowerCenterMean * 0.32f
        val shadowedSubjectRatio = (subjectDarkSum / 4f) * 0.68f +
            ((darks[9] + darks[10]) * 0.5f) * 0.32f

        val meanLuma = (sum.toFloat() / (total * 255f)).coerceIn(0f, 1f)
        val p05 = percentile(total, 0.05f)
        val p10 = percentile(total, 0.10f)
        val p25 = percentile(total, 0.25f)
        val p50 = percentile(total, 0.50f)
        val p75 = percentile(total, 0.75f)
        val p90 = percentile(total, 0.90f)
        val p99 = percentile(total, 0.99f)
        val darkRatio = (darkCount.toFloat() / total.toFloat()).coerceIn(0f, 1f)
        val deepShadowRatio = (deepShadowCount.toFloat() / total.toFloat()).coerceIn(0f, 1f)
        val clipRatio = (clipCount.toFloat() / total.toFloat()).coerceIn(0f, 1f)
        val skyShadowGap = (upperMean - subjectMean).coerceAtLeast(0f)

        val isOutdoorSkyShadow =
            (upperMean >= 0.56f || skyHighlightRatio >= 0.28f || p90 >= 0.80f) &&
                (subjectMean <= 0.36f || shadowedSubjectRatio >= 0.36f) &&
                (skyShadowGap >= 0.20f || (p90 - p25) >= 0.48f)

        val isIndoorLowLight =
            !isOutdoorSkyShadow &&
                p90 < 0.74f &&
                (meanLuma < 0.30f || darkRatio >= 0.46f)

        return SpatialSceneGrid(
            regionMeans = means,
            regionDarkRatios = darks,
            regionHighlightRatios = brights,
            meanLuma = meanLuma,
            p05Luma = p05,
            p10Luma = p10,
            p25Luma = p25,
            p50Luma = p50,
            p75Luma = p75,
            p90Luma = p90,
            p99Luma = p99,
            darkRatio = darkRatio,
            deepShadowRatio = deepShadowRatio,
            highlightClipRatio = clipRatio,
            upperMeanLuma = upperMean,
            subjectMeanLuma = subjectMean,
            lowerMeanLuma = lowerMean,
            skyHighlightRatio = skyHighlightRatio,
            shadowedSubjectRatio = shadowedSubjectRatio,
            skyShadowGap = skyShadowGap,
            isOutdoorSkyShadow = isOutdoorSkyShadow,
            isIndoorLowLight = isIndoorLowLight
        )
    }

    private fun percentile(total: Int, q: Float): Float {
        val target = (total * q).toInt().coerceIn(0, total - 1)
        var acc = 0
        for (bin in 0..255) {
            acc += hist[bin]
            if (acc > target) return bin / 255f
        }
        return 1f
    }
}

/**
 * Intelligent multi-region AE metering planner.
 * Prevents bright sky regions from dominating exposure decisions when the subject
 * sits in tree shadow or backlight, while retaining a small highlight-anchor weight
 * so bright skies don't clip excessively.
 *
 * Includes hysteresis so Camera2 repeating requests are only updated when scene
 * metering geometry changes meaningfully — preventing AE hunting/pumping.
 */
class MultiRegionAeMeteringPlanner {
    private var lastEmitted: List<NormalizedMeteringRegion> = emptyList()
    private var lastUpdateMs: Long = 0L

    fun reset() {
        lastEmitted = emptyList()
        lastUpdateMs = 0L
    }

    /**
     * Plans weighted AE metering regions in upright normalized coordinates `[0, 1]`.
     * Returns `null` when no repeating-request update is needed (hysteresis / throttle).
     * Returns `emptyList()` when transitioning back to default HAL metering.
     */
    fun planIfChanged(
        grid: SpatialSceneGrid,
        maxAeRegions: Int,
        nowMs: Long,
        minIntervalMs: Long = DEFAULT_UPDATE_INTERVAL_MS
    ): List<NormalizedMeteringRegion>? {
        val candidate = planRegions(grid, maxAeRegions)
        if (lastUpdateMs > 0L && nowMs - lastUpdateMs < minIntervalMs) {
            return null
        }
        if (areEquivalent(lastEmitted, candidate)) {
            return null
        }
        lastEmitted = candidate
        lastUpdateMs = nowMs
        return candidate
    }

    companion object {
        const val DEFAULT_UPDATE_INTERVAL_MS = 650L
        private const val REGION_MAX_WEIGHT = 1000

        /**
         * Stateless multi-region metering computation for unit tests and runtime planning.
         */
        fun planRegions(
            grid: SpatialSceneGrid,
            maxAeRegions: Int
        ): List<NormalizedMeteringRegion> {
            if (maxAeRegions <= 0) return emptyList()

            // Balanced well-exposed scene: let Camera2 HAL use its native default metering.
            val needsMultiRegion = grid.isOutdoorSkyShadow ||
                grid.skyShadowGap >= 0.18f ||
                (grid.shadowedSubjectRatio >= 0.45f && grid.p90Luma >= 0.72f) ||
                (grid.isIndoorLowLight && grid.p90Luma < 0.65f && grid.meanLuma < 0.22f)
            if (!needsMultiRegion) return emptyList()

            // Single-region HAL fallback: meter the subject/shadowed region rather than the sky.
            if (maxAeRegions == 1) {
                val bestIdx = selectShadowSubjectAnchor(grid)
                val col = bestIdx % SpatialSceneGrid.GRID_COLS
                val row = bestIdx / SpatialSceneGrid.GRID_COLS
                val l = (col * 0.25f - 0.08f).coerceIn(0f, 0.45f)
                val r = (l + 0.55f).coerceAtMost(1f)
                val t = if (grid.isOutdoorSkyShadow) {
                    (row * (1f / 3f)).coerceIn(0.28f, 0.52f)
                } else {
                    (row * (1f / 3f) - 0.05f).coerceIn(0.18f, 0.50f)
                }
                val b = (t + 0.48f).coerceAtMost(1f)
                return listOf(NormalizedMeteringRegion(l, t, r, b, weight = 850))
            }

            // Multi-region HAL path: combine high-weight subject/shadow regions with
            // a low-weight bright-sky guard so sky neither crushes subject nor blows out.
            val result = ArrayList<NormalizedMeteringRegion>(min(maxAeRegions, 4))
            val cellW = 1f / SpatialSceneGrid.GRID_COLS
            val cellH = 1f / SpatialSceneGrid.GRID_ROWS

            val candidateScores = ArrayList<Pair<Int, Float>>(SpatialSceneGrid.REGION_COUNT)
            for (i in 0 until SpatialSceneGrid.REGION_COUNT) {
                val r = i / SpatialSceneGrid.GRID_COLS
                val c = i % SpatialSceneGrid.GRID_COLS
                val mean = grid.regionMeans[i]
                val dark = grid.regionDarkRatios[i]
                val bright = grid.regionHighlightRatios[i]
                // Skip pure sky cells for subject weighting
                val isCenterCol = c == 1 || c == 2
                val rowBias = when (r) {
                    1 -> if (isCenterCol) 1.35f else 0.90f
                    2 -> if (isCenterCol) 1.20f else 0.75f
                    else -> 0.10f
                }
                val shadowDesire = (1f - (mean / 0.55f).coerceIn(0f, 1f)) * 0.55f + dark * 0.45f
                val brightPenalty = bright * 0.85f
                val score = rowBias * (shadowDesire - brightPenalty).coerceAtLeast(0f)
                if (r >= 1 && score > 0.12f) {
                    candidateScores.add(i to score)
                }
            }
            candidateScores.sortByDescending { it.second }

            val subjectBudget = if (grid.skyHighlightRatio >= 0.25f || grid.upperMeanLuma >= 0.62f) {
                max(1, min(maxAeRegions - 1, 3))
            } else {
                min(maxAeRegions, 3)
            }

            val topSubjects = candidateScores.take(subjectBudget)
            if (topSubjects.isEmpty()) {
                // Fallback to center-lower subject box
                result.add(NormalizedMeteringRegion(0.20f, 0.34f, 0.80f, 0.82f, weight = 850))
            } else {
                for ((rank, pair) in topSubjects.withIndex()) {
                    val idx = pair.first
                    val col = idx % SpatialSceneGrid.GRID_COLS
                    val row = idx / SpatialSceneGrid.GRID_COLS
                    val w = when (rank) {
                        0 -> REGION_MAX_WEIGHT
                        1 -> 780
                        else -> 620
                    }
                    result.add(
                        NormalizedMeteringRegion(
                            left = (col * cellW).coerceIn(0f, 1f),
                            top = (row * cellH).coerceIn(0f, 1f),
                            right = ((col + 1) * cellW).coerceIn(0f, 1f),
                            bottom = ((row + 1) * cellH).coerceIn(0f, 1f),
                            weight = w
                        )
                    )
                }
            }

            // Small protective highlight anchor on the brightest upper-row cell
            if (result.size < maxAeRegions && (grid.skyHighlightRatio >= 0.25f || grid.upperMeanLuma >= 0.62f)) {
                var brightestIdx = 0
                var brightestVal = -1f
                for (c in 0 until SpatialSceneGrid.GRID_COLS) {
                    val score = grid.regionMeans[c] + grid.regionHighlightRatios[c] * 0.5f
                    if (score > brightestVal) {
                        brightestVal = score
                        brightestIdx = c
                    }
                }
                // Low weight (150..240) prevents sky from dominating while guarding clipping.
                val skyWeight = (150 + (grid.highlightClipRatio * 600f).toInt()).coerceIn(150, 240)
                result.add(
                    NormalizedMeteringRegion(
                        left = (brightestIdx * cellW).coerceIn(0f, 1f),
                        top = 0f,
                        right = ((brightestIdx + 1) * cellW).coerceIn(0f, 1f),
                        bottom = cellH,
                        weight = skyWeight
                    )
                )
            }

            return result
        }

        private fun selectShadowSubjectAnchor(grid: SpatialSceneGrid): Int {
            var bestIdx = 5 // mid-row left-center default
            var bestScore = Float.NEGATIVE_INFINITY
            for (r in 1 until SpatialSceneGrid.GRID_ROWS) {
                for (c in 0 until SpatialSceneGrid.GRID_COLS) {
                    val idx = r * SpatialSceneGrid.GRID_COLS + c
                    val centerBonus = if (c == 1 || c == 2) 0.25f else 0f
                    val shadowScore = grid.regionDarkRatios[idx] * 0.6f +
                        (1f - grid.regionMeans[idx]) * 0.4f -
                        grid.regionHighlightRatios[idx] * 0.9f
                    val total = shadowScore + centerBonus
                    if (total > bestScore) {
                        bestScore = total
                        bestIdx = idx
                    }
                }
            }
            return bestIdx
        }

        internal fun areEquivalent(
            a: List<NormalizedMeteringRegion>,
            b: List<NormalizedMeteringRegion>
        ): Boolean {
            if (a.size != b.size) return false
            for (i in a.indices) {
                val ra = a[i]
                val rb = b[i]
                if (abs(ra.left - rb.left) > 0.12f ||
                    abs(ra.top - rb.top) > 0.12f ||
                    abs(ra.right - rb.right) > 0.12f ||
                    abs(ra.bottom - rb.bottom) > 0.12f ||
                    abs(ra.weight - rb.weight) > 160
                ) {
                    return false
                }
            }
            return true
        }

        /**
         * Maps upright normalized `[0, 1]` metering coords to sensor coordinates `[0, 1]`
         * respecting camera sensor orientation and digital zoom crop rect.
         */
        fun mapUprightToSensor(
            ux: Float,
            uy: Float,
            sensorOrientationDegrees: Int,
            isFrontMirror: Boolean = false
        ): Pair<Float, Float> {
            val mx = if (isFrontMirror) 1f - ux else ux
            return when (((sensorOrientationDegrees % 360) + 360) % 360) {
                90 -> uy to (1f - mx)
                180 -> (1f - mx) to (1f - uy)
                270 -> (1f - uy) to mx
                else -> mx to uy
            }
        }
    }
}

/**
 * Immutable GPU uniform packet for adaptive local shadow recovery & highlight knee protection.
 * Identical values are uploaded to both the 1-pass fused shader and the 2-pass blit shader,
 * ensuring live preview and encoded MP4 match frame-for-frame.
 */
data class AdaptiveShadowToneParams(
    /** `[0f, 0.78f]` local shadow lift strength. `0f` = exact identity passthrough. */
    val shadowRecovery: Float = 0f,
    /** Upper luminance knee where shadow recovery smoothly fades to zero. */
    val shadowCeiling: Float = 0.46f,
    /** `[0f, 0.35f]` gentle highlight shoulder roll-off strictly above 0.85 luma. */
    val highlightGuard: Float = 0f,
    /** `[0f, 1f]` ISO-aware noise guard protecting deep shadows from grain/chroma blotches. */
    val noiseGuard: Float = 0f,
    /** `[0f, 0.9f]` local neighborhood weighting for true local tone mapping vs global curve. */
    val localContrastMix: Float = 0.72f
) {
    val isActive: Boolean get() = shadowRecovery > 0.004f || highlightGuard > 0.004f

    companion object {
        val NEUTRAL = AdaptiveShadowToneParams(
            shadowRecovery = 0f,
            shadowCeiling = 0.46f,
            highlightGuard = 0f,
            noiseGuard = 0f,
            localContrastMix = 0.72f
        )

        /**
         * Pure Kotlin reference matching the exact GLSL ES 1.00 math in
         * `CustomVideoPipeline.GLSL_ADAPTIVE_LOCAL_SHADOW_FUNCTIONS`.
         * Used in JVM tests to verify shadow lift, midtone/highlight preservation,
         * and chroma/saturation preservation.
         */
        fun applyToRgb(
            r: Float,
            g: Float,
            b: Float,
            localLumaAvg: Float,
            params: AdaptiveShadowToneParams
        ): FloatArray {
            if (!params.isActive) return floatArrayOf(r, g, b)
            val cr = r.coerceIn(0f, 1f)
            val cg = g.coerceIn(0f, 1f)
            val cb = b.coerceIn(0f, 1f)
            val luma = 0.2126f * cr + 0.7152f * cg + 0.0722f * cb
            if (luma <= 0.0001f) return floatArrayOf(cr, cg, cb)

            val safeLocal = localLumaAvg.coerceIn(0f, 1f)
            val effectiveLuma = luma * (1f - params.localContrastMix) + safeLocal * params.localContrastMix

            var targetLuma = luma
            if (params.shadowRecovery > 0.004f) {
                val ceil = params.shadowCeiling.coerceIn(0.32f, 0.56f)
                // Shadow mask driven by local neighborhood luma so local shadow regions
                // lift evenly without flattening edges or shifting midtones/global contrast.
                val localMask = 1f - smoothstep(ceil * 0.26f, ceil, effectiveLuma)
                // Extra pixel-domain guard so bright pixels inside a dark border don't blow out.
                val pixelGuard = 1f - smoothstep(ceil * 0.78f, ceil + 0.14f, luma)
                // Noise-aware black floor taper: prevents lifting pure sensor noise at high ISO.
                val floorStart = 0.004f + params.noiseGuard * 0.020f
                val floorEnd = 0.032f + params.noiseGuard * 0.085f
                val noiseFloorGate = smoothstep(floorStart, floorEnd, luma)
                val floorBlend = 1f - params.noiseGuard * 0.58f
                val effectiveFloor = floorBlend + (1f - floorBlend) * noiseFloorGate

                val mask = localMask * pixelGuard * effectiveFloor
                // Logarithmic-like soft lift strictly concentrated in underexposed shadows.
                val darkDeficit = (ceil - luma).coerceAtLeast(0f) / ceil
                val liftShape = darkDeficit * (1f - darkDeficit * 0.28f)
                val gainLimit = params.shadowRecovery * (1f - params.noiseGuard * 0.34f)
                // Micro-detail boost keeps foliage/bark crisp inside lifted shadows
                val localDetail = (luma - safeLocal) * (0.14f * params.shadowRecovery * (1f - params.noiseGuard * 0.65f))
                val lift = (luma * 0.42f + 0.055f) * liftShape * gainLimit * 2.15f
                targetLuma = (luma + lift * mask + localDetail * mask).coerceIn(0f, 1f)
            }

            // Gentle highlight shoulder roll-off strictly above 0.84 luma when bright sky exists.
            if (params.highlightGuard > 0.004f && targetLuma > 0.84f) {
                val hiT = ((targetLuma - 0.84f) / 0.16f).coerceIn(0f, 1f)
                val compressed = hiT * hiT * params.highlightGuard * 0.42f
                targetLuma = (targetLuma - compressed * 0.16f).coerceIn(0f, 1f)
            }

            // Preserve chroma ratios strictly (exact same color science & saturation) and avoid
            // destructive per-channel clipping when lifted bright reds/oranges approach 1.0.
            val ratio = (targetLuma / luma).coerceIn(0.4f, 3.2f)
            val compressed = ColorScience.softGamutCompressRgb(cr * ratio, cg * ratio, cb * ratio)
            var outR = compressed[0]
            var outG = compressed[1]
            var outB = compressed[2]

            // Subtle desaturation ONLY in deeply lifted high-ISO noise floor to kill color speckles.
            if (params.noiseGuard > 0.15f && params.shadowRecovery > 0.05f && luma < 0.14f) {
                val chMask = (1f - smoothstep(0.03f, 0.14f, luma)) * params.noiseGuard * params.shadowRecovery * 0.45f
                outR = outR + (targetLuma - outR) * chMask
                outG = outG + (targetLuma - outG) * chMask
                outB = outB + (targetLuma - outB) * chMask
            }
            return floatArrayOf(outR, outG, outB)
        }

        private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
            if (edge1 <= edge0) return if (x >= edge1) 1f else 0f
            val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }
    }
}

/**
 * Temporal, noise-aware adaptive local shadow recovery controller.
 *
 * Key behaviors:
 * - Zero lift on balanced/well-exposed scenes (preserves default contrast/tonality 100%).
 * - Recovers outdoor tree-shadow details even when bright sky is present in the upper band.
 * - Uses Camera2 ISO (`SENSOR_SENSITIVITY`) & exposure time (`SENSOR_EXPOSURE_TIME`) to ramp
 *   noise guard smoothly indoors / in dim scenes so grain and color noise aren't amplified.
 * - Asymmetric temporal EMA + rate limiting + deadband:
 *   - Smooth gradual shadow recovery during outdoor → indoor transitions (no brightness pumping).
 *   - Faster highlight guard response during indoor → outdoor transitions (no blown skies).
 */
class AdaptiveShadowToneController {
    @Volatile var currentParams: AdaptiveShadowToneParams = AdaptiveShadowToneParams.NEUTRAL
        private set

    @Volatile private var lastIso: Int = 100
    @Volatile private var lastExposureTimeNs: Long = 10_000_000L
    @Volatile private var lastAeState: Int = 0
    @Volatile private var lastUpdateMs: Long = 0L

    private var smoothedRecovery: Float = 0f
    private var smoothedCeiling: Float = 0.46f
    private var smoothedHighlightGuard: Float = 0f
    private var smoothedNoiseGuard: Float = 0f
    private var previousMeanLuma: Float = -1f

    @Synchronized
    fun reset() {
        currentParams = AdaptiveShadowToneParams.NEUTRAL
        smoothedRecovery = 0f
        smoothedCeiling = 0.46f
        smoothedHighlightGuard = 0f
        smoothedNoiseGuard = 0f
        previousMeanLuma = -1f
        lastUpdateMs = 0L
    }

    fun updateSensorMetadata(iso: Int, exposureTimeNs: Long, aeState: Int = 0) {
        if (iso > 0) lastIso = iso
        if (exposureTimeNs > 0L) lastExposureTimeNs = exposureTimeNs
        lastAeState = aeState
    }

    fun shouldSample(nowMs: Long): Boolean {
        val prev = lastUpdateMs
        return prev == 0L || nowMs - prev >= SpatialSceneGrid.MIN_SAMPLE_INTERVAL_MS
    }

    @Synchronized
    fun update(
        grid: SpatialSceneGrid,
        nowMs: Long,
        hardwareHdrActive: Boolean = false
    ): AdaptiveShadowToneParams {
        val dtSec = if (lastUpdateMs > 0L && nowMs > lastUpdateMs) {
            ((nowMs - lastUpdateMs) / 1000f).coerceIn(0.03f, 0.50f)
        } else {
            0.10f
        }
        lastUpdateMs = nowMs

        val target = computeTargetParams(
            grid = grid,
            iso = lastIso,
            exposureTimeNs = lastExposureTimeNs,
            aeState = lastAeState,
            hardwareHdrActive = hardwareHdrActive
        )

        val lumaDrop = if (previousMeanLuma >= 0f) previousMeanLuma - grid.meanLuma else 0f
        previousMeanLuma = grid.meanLuma

        // Outdoor -> indoor sudden drop: dampen shadow recovery ramp slightly while HAL AE settles
        val transitioningDarker = lumaDrop > 0.06f || (grid.isIndoorLowLight && target.shadowRecovery > smoothedRecovery + 0.12f)
        val aeSearching = lastAeState == AE_STATE_SEARCHING

        val recRiseTau = when {
            aeSearching -> 1.15f
            transitioningDarker -> 0.85f
            else -> 0.50f
        }
        val recFallTau = 0.35f
        val recMaxStepUp = (if (aeSearching) 0.18f else 0.34f) * dtSec
        val recMaxStepDown = 0.50f * dtSec

        smoothedRecovery = stepAsymmetric(
            current = smoothedRecovery,
            target = target.shadowRecovery,
            dtSec = dtSec,
            riseTauSec = recRiseTau,
            fallTauSec = recFallTau,
            maxStepUp = recMaxStepUp,
            maxStepDown = recMaxStepDown,
            deadband = 0.015f
        )

        smoothedHighlightGuard = stepAsymmetric(
            current = smoothedHighlightGuard,
            target = target.highlightGuard,
            dtSec = dtSec,
            riseTauSec = 0.25f, // protect sky highlights promptly
            fallTauSec = 0.55f,
            maxStepUp = 0.45f * dtSec,
            maxStepDown = 0.30f * dtSec,
            deadband = 0.012f
        )

        smoothedNoiseGuard = stepAsymmetric(
            current = smoothedNoiseGuard,
            target = target.noiseGuard,
            dtSec = dtSec,
            riseTauSec = 0.30f,
            fallTauSec = 0.65f,
            maxStepUp = 0.60f * dtSec,
            maxStepDown = 0.35f * dtSec,
            deadband = 0.018f
        )

        smoothedCeiling = smoothedCeiling + (target.shadowCeiling - smoothedCeiling) * (dtSec / (dtSec + 0.40f))

        val out = AdaptiveShadowToneParams(
            shadowRecovery = smoothedRecovery.coerceIn(0f, MAX_SHADOW_RECOVERY),
            shadowCeiling = smoothedCeiling.coerceIn(0.34f, 0.52f),
            highlightGuard = smoothedHighlightGuard.coerceIn(0f, MAX_HIGHLIGHT_GUARD),
            noiseGuard = smoothedNoiseGuard.coerceIn(0f, 1f),
            localContrastMix = target.localContrastMix
        )
        currentParams = out
        return out
    }

    companion object {
        const val MAX_SHADOW_RECOVERY = 0.78f
        const val MAX_HIGHLIGHT_GUARD = 0.35f
        // Matches CaptureResult.CONTROL_AE_STATE_SEARCHING = 1 without Android framework import
        const val AE_STATE_SEARCHING = 1

        fun computeNoiseGuard(iso: Int, exposureTimeNs: Long): Float {
            // Outdoor daylight (ISO 50-250): clean shadows, near-zero noise suppression.
            // Indoor / low light (ISO 400-3200+): smoothly ramp guard to protect grain & color speckles.
            val isoNorm = ((iso.coerceAtLeast(50) - 220f) / 1400f).coerceIn(0f, 1f)
            val expPenalty = if (exposureTimeNs > 25_000_000L) {
                ((exposureTimeNs - 25_000_000f) / 40_000_000f).coerceIn(0f, 0.25f)
            } else {
                0f
            }
            return (isoNorm * 0.85f + expPenalty).coerceIn(0f, 1f)
        }

        fun computeTargetParams(
            grid: SpatialSceneGrid,
            iso: Int,
            exposureTimeNs: Long,
            aeState: Int,
            hardwareHdrActive: Boolean
        ): AdaptiveShadowToneParams {
            val noiseGuard = computeNoiseGuard(iso, exposureTimeNs)

            // Balanced / well-exposed scene: exact zero recovery so original contrast & tonality stay 100% pure.
            val shadowDeficit = (0.28f - grid.p25Luma).coerceAtLeast(0f) / 0.22f
            val darkMass = ((grid.darkRatio - 0.16f) / 0.45f).coerceIn(0f, 1f)
            val deepCrush = (grid.deepShadowRatio / 0.20f).coerceIn(0f, 1f)
            val drSpread = ((grid.p90Luma - grid.p10Luma - 0.46f) / 0.34f).coerceIn(0f, 1f)
            val skyGapSeverity = ((grid.skyShadowGap - 0.16f) / 0.34f).coerceIn(0f, 1f)

            val needShadowRecovery = grid.isOutdoorSkyShadow ||
                grid.isIndoorLowLight ||
                (grid.darkRatio > 0.24f && grid.p25Luma < 0.24f) ||
                (grid.skyShadowGap > 0.20f && grid.subjectMeanLuma < 0.38f)

            var rawRecovery = 0f
            var ceiling = 0.44f
            if (needShadowRecovery) {
                val baseNeed = max(
                    darkMass * 0.50f + shadowDeficit * 0.35f + deepCrush * 0.15f,
                    skyGapSeverity * 0.65f + drSpread * 0.35f
                ).coerceIn(0f, 1f)

                val outdoorBoost = if (grid.isOutdoorSkyShadow) 1.15f else 1.0f
                val hdrScale = if (hardwareHdrActive) 0.55f else 1.0f
                val highIsoDamp = 1f - noiseGuard * 0.28f
                val aeDamp = if (aeState == AE_STATE_SEARCHING) 0.85f else 1.0f

                rawRecovery = (baseNeed * 0.72f * outdoorBoost * hdrScale * highIsoDamp * aeDamp)
                    .coerceIn(0f, MAX_SHADOW_RECOVERY)

                // Keep shadow lift focused on genuinely dark recesses without lifting shaded concrete/walls into gray haze
                ceiling = if (grid.isOutdoorSkyShadow) {
                    (0.40f + skyGapSeverity * 0.05f).coerceIn(0.38f, 0.45f)
                } else {
                    0.40f
                }
            }

            // Soft highlight guard ONLY when bright sky / clipping risk exists AND shadows need lift
            val highlightGuard = if (rawRecovery > 0.05f && (grid.highlightClipRatio > 0.02f || grid.skyHighlightRatio > 0.18f || grid.p99Luma > 0.92f)) {
                val clipSev = (grid.highlightClipRatio / 0.14f).coerceIn(0f, 1f)
                val skySev = ((grid.skyHighlightRatio - 0.15f) / 0.50f).coerceIn(0f, 1f)
                val peakSev = ((grid.p99Luma - 0.90f) / 0.10f).coerceIn(0f, 1f)
                (max(clipSev, max(skySev * 0.8f, peakSev * 0.6f)) * MAX_HIGHLIGHT_GUARD)
                    .coerceIn(0f, MAX_HIGHLIGHT_GUARD)
            } else {
                0f
            }

            return AdaptiveShadowToneParams(
                shadowRecovery = if (rawRecovery < 0.02f) 0f else rawRecovery,
                shadowCeiling = ceiling,
                highlightGuard = if (highlightGuard < 0.015f) 0f else highlightGuard,
                noiseGuard = noiseGuard,
                localContrastMix = if (grid.isOutdoorSkyShadow) 0.76f else 0.68f
            )
        }

        private fun stepAsymmetric(
            current: Float,
            target: Float,
            dtSec: Float,
            riseTauSec: Float,
            fallTauSec: Float,
            maxStepUp: Float,
            maxStepDown: Float,
            deadband: Float
        ): Float {
            val delta = target - current
            if (abs(delta) < deadband) return current
            val tau = if (delta > 0f) riseTauSec else fallTauSec
            val alpha = (dtSec / (dtSec + tau)).coerceIn(0.05f, 0.75f)
            val proposed = delta * alpha
            val clamped = if (proposed > 0f) min(proposed, maxStepUp) else max(proposed, -maxStepDown)
            return current + clamped
        }
    }
}

/**
 * Pure capability helper for hardware-supported HDR / dynamic range video selection.
 * Never forces unsupported modes and never sacrifices video stabilization (EIS+/OIS)
 * or AE metering compatibility.
 */
object Camera2HdrDynamicRangeHelper {
    /**
     * Evaluates whether a Camera2 sensor supports 10-bit HLG10 dynamic range profile
     * (API 33+ `DynamicRangeProfiles.HLG10`) using probed profile flags.
     */
    fun supportsHardwareHlg10(hasHlg10Profile: Boolean, sdkInt: Int): Boolean {
        return sdkInt >= 33 && hasHlg10Profile
    }

    /**
     * Selects a safe Camera2 `TONEMAP_MODE` preserving maximum shadow/highlight dynamic range.
     * Prefer `HIGH_QUALITY` (which enables vendor local tone-mapping / multi-curve ISP dynamic range)
     * at <=30fps or whenever `hdrEnabled` is true and supported.
     */
    fun chooseDynamicRangeTonemapMode(
        availableModes: IntArray?,
        targetFps: Int,
        hdrEnabled: Boolean
    ): Int? {
        if (availableModes == null || availableModes.isEmpty()) return null
        val hq = 2 // CaptureRequest.TONEMAP_MODE_HIGH_QUALITY
        val fast = 1 // CaptureRequest.TONEMAP_MODE_FAST
        return if (hdrEnabled || targetFps <= 30) {
            when {
                hq in availableModes -> hq
                fast in availableModes -> fast
                else -> null
            }
        } else {
            when {
                fast in availableModes -> fast
                hq in availableModes -> hq
                else -> null
            }
        }
    }

    /**
     * Determines whether `CONTROL_SCENE_MODE_HDR` is genuinely safe to advertise for video.
     * Note: On Android Camera2, activating `CONTROL_SCENE_MODE_HDR` requires `CONTROL_MODE_USE_SCENE_MODE`,
     * which on most OEM HALs overrides `CONTROL_VIDEO_STABILIZATION_MODE`, `TONEMAP_MODE`, and
     * `CONTROL_AE_REGIONS`. Therefore we only activate it if explicitly supported AND stabilization /
     * custom AE metering is not active.
     */
    fun canSafelyUseSceneModeHdr(
        availableSceneModes: IntArray?,
        useSceneModeHdrConstant: Int,
        eisPlusOrStabilizationActive: Boolean,
        multiRegionAeActive: Boolean
    ): Boolean {
        if (availableSceneModes == null || availableSceneModes.isEmpty()) return false
        if (eisPlusOrStabilizationActive || multiRegionAeActive) return false
        return useSceneModeHdrConstant in availableSceneModes
    }
}
