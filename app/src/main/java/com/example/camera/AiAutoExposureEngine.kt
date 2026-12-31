package com.example.camera

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Compact, privacy-preserving on-device scene lighting & chromaticity descriptor extracted from
 * a subsampled YUV camera frame (<= 768 Y + 108 UV samples per tick at ~15 FPS). Zero cloud dependency.
 */
data class SceneLightingFeatures(
    val meanLuma: Float,
    val medianLuma: Float,
    val p10Luma: Float,
    val p90Luma: Float,
    val p99Luma: Float,
    val highlightClipRatio: Float,
    val brightRatio: Float,
    val crushedShadowRatio: Float,
    val darkRatio: Float,
    val centerMeanLuma: Float,
    val borderMeanLuma: Float,
    val backlightRatio: Float,
    val dynamicRange: Float,
    val histogram8: FloatArray,
    val chromaSpread: Float = 0f,
    val meanU: Float = 0f,
    val meanV: Float = 0f,
    val warmEarthRatio: Float = 0f,
    val greenFoliageRatio: Float = 0f,
    val neutralHighlightRatio: Float = 0f,
    val groundColorDominance: Float = 0f,
    val isGrayWorldTrap: Boolean = false
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SceneLightingFeatures) return false
        return meanLuma == other.meanLuma &&
            medianLuma == other.medianLuma &&
            p10Luma == other.p10Luma &&
            p90Luma == other.p90Luma &&
            p99Luma == other.p99Luma &&
            highlightClipRatio == other.highlightClipRatio &&
            brightRatio == other.brightRatio &&
            crushedShadowRatio == other.crushedShadowRatio &&
            darkRatio == other.darkRatio &&
            centerMeanLuma == other.centerMeanLuma &&
            borderMeanLuma == other.borderMeanLuma &&
            backlightRatio == other.backlightRatio &&
            dynamicRange == other.dynamicRange &&
            chromaSpread == other.chromaSpread &&
            histogram8.contentEquals(other.histogram8)
    }

    override fun hashCode(): Int {
        var r = meanLuma.hashCode()
        r = 31 * r + medianLuma.hashCode()
        r = 31 * r + p10Luma.hashCode()
        r = 31 * r + p90Luma.hashCode()
        r = 31 * r + highlightClipRatio.hashCode()
        r = 31 * r + darkRatio.hashCode()
        r = 31 * r + backlightRatio.hashCode()
        r = 31 * r + histogram8.contentHashCode()
        return r
    }
}

/** A user-taught exposure preference bound to a specific lens and lighting signature. */
data class LearnedExposureProfile(
    val id: String,
    val lensKey: String,
    val features: SceneLightingFeatures,
    val originalEv: Float,
    val targetEv: Float,
    val learnedDeltaEv: Float,
    val sampleCount: Int,
    val updatedAtMs: Long
)

/** Live state of the ground-consistent AI Auto White Balance safeguard. */
enum class AiWhiteBalanceMode { TRACKING, GROUND_LOCKED, ADAPTING }

/** Latest AI White Balance decision fused from scene chromaticity, live ISP gains, and device tilt. */
data class AiWhiteBalanceDecision(
    val mode: AiWhiteBalanceMode = AiWhiteBalanceMode.TRACKING,
    val shouldLockHardwareAwb: Boolean = false,
    val anchorRedGain: Float = 0f,
    val anchorGreenGain: Float = 0f,
    val anchorBlueGain: Float = 0f,
    val trimRed: Float = 1f,
    val trimGreen: Float = 1f,
    val trimBlue: Float = 1f,
    val groundConfidence: Float = 0f,
    val pitchDownDeg: Float = 0f,
    val statusLabel: String = "AWB Auto"
)

/** Latest result produced by the ~15 FPS on-device AI Auto Exposure & AWB analyzer. */
data class AiExposureDecision(
    val targetDeltaEv: Float = 0f,
    val smoothedDeltaEv: Float = 0f,
    val matchedConfidence: Float = 0f,
    val matchedProfileId: String? = null,
    val sceneLabel: String = "Normal AE",
    val highlightRisk: Float = 0f,
    val shadowRisk: Float = 0f,
    val features: SceneLightingFeatures? = null,
    val awbDecision: AiWhiteBalanceDecision? = null
)

/**
 * Zero-allocation-friendly strided YUV scene sampler. Reads at most 32x24 = 768 luma bytes
 * directly from already-packed frame memory, keeping CPU cost under ~0.1 ms per 200 ms tick.
 */
object SceneFeatureExtractor {
    private const val GRID_COLS = 32
    private const val GRID_ROWS = 24
    private const val HIST_FINE_BINS = 256

    fun extractFromPackedYuv(
        yData: ByteArray,
        width: Int,
        height: Int,
        uvData: ByteArray? = null,
        uData: ByteArray? = null,
        vData: ByteArray? = null,
        isNv12: Boolean = true
    ): SceneLightingFeatures? {
        if (width < 4 || height < 4 || yData.size < width * height) return null

        val cols = min(GRID_COLS, width)
        val rows = min(GRID_ROWS, height)
        val fineHist = IntArray(HIST_FINE_BINS)
        val hist8 = FloatArray(8)

        var totalSamples = 0
        var sumLuma = 0.0
        var highlightClipCount = 0
        var brightCount = 0
        var crushedCount = 0
        var darkCount = 0

        var centerSum = 0.0
        var centerCount = 0
        var borderSum = 0.0
        var borderCount = 0

        val cLeft = (cols * 0.30f).toInt()
        val cRight = (cols * 0.70f).toInt()
        val cTop = (rows * 0.30f).toInt()
        val cBottom = (rows * 0.70f).toInt()

        for (ry in 0 until rows) {
            val y = ((ry + 0.5f) * height / rows).toInt().coerceIn(0, height - 1)
            val rowOffset = y * width
            val inCenterY = ry in cTop until cBottom
            val isBorderY = ry <= 2 || ry >= rows - 3

            for (rx in 0 until cols) {
                val x = ((rx + 0.5f) * width / cols).toInt().coerceIn(0, width - 1)
                val lumaByte = yData[rowOffset + x].toInt() and 0xFF
                fineHist[lumaByte]++
                hist8[(lumaByte ushr 5).coerceIn(0, 7)] += 1f
                totalSamples++
                sumLuma += lumaByte

                if (lumaByte >= 244) highlightClipCount++
                if (lumaByte >= 218) brightCount++
                if (lumaByte <= 16) crushedCount++
                if (lumaByte <= 44) darkCount++

                val inCenterX = rx in cLeft until cRight
                val isBorderX = rx <= 2 || rx >= cols - 3
                if (inCenterY && inCenterX) {
                    centerSum += lumaByte
                    centerCount++
                } else if (isBorderY || isBorderX) {
                    borderSum += lumaByte
                    borderCount++
                }
            }
        }

        if (totalSamples == 0) return null
        val invTotal = 1f / totalSamples.toFloat()
        for (i in 0 until 8) {
            hist8[i] *= invTotal
        }

        val p10 = percentileFromHist(fineHist, totalSamples, 0.10f) / 255f
        val p50 = percentileFromHist(fineHist, totalSamples, 0.50f) / 255f
        val p90 = percentileFromHist(fineHist, totalSamples, 0.90f) / 255f
        val p99 = percentileFromHist(fineHist, totalSamples, 0.99f) / 255f

        val meanLuma = (sumLuma / totalSamples / 255.0).toFloat().coerceIn(0f, 1f)
        val centerMean = if (centerCount > 0) (centerSum / centerCount / 255.0).toFloat() else meanLuma
        val borderMean = if (borderCount > 0) (borderSum / borderCount / 255.0).toFloat() else meanLuma
        val backlightRatio = (borderMean / max(centerMean, 0.05f)).coerceIn(0f, 8f)

        val chroma = computeChromaMetrics(yData, uvData, uData, vData, width, height, isNv12)

        return SceneLightingFeatures(
            meanLuma = meanLuma,
            medianLuma = p50,
            p10Luma = p10,
            p90Luma = p90,
            p99Luma = p99,
            highlightClipRatio = highlightClipCount * invTotal,
            brightRatio = brightCount * invTotal,
            crushedShadowRatio = crushedCount * invTotal,
            darkRatio = darkCount * invTotal,
            centerMeanLuma = centerMean.coerceIn(0f, 1f),
            borderMeanLuma = borderMean.coerceIn(0f, 1f),
            backlightRatio = backlightRatio,
            dynamicRange = (p90 - p10).coerceIn(0f, 1f),
            histogram8 = hist8,
            chromaSpread = chroma.chromaSpread,
            meanU = chroma.meanU,
            meanV = chroma.meanV,
            warmEarthRatio = chroma.warmEarthRatio,
            greenFoliageRatio = chroma.greenFoliageRatio,
            neutralHighlightRatio = chroma.neutralHighlightRatio,
            groundColorDominance = chroma.groundColorDominance,
            isGrayWorldTrap = chroma.isGrayWorldTrap
        )
    }

    /** Zero-copy direct-ByteBuffer overload used on the live Camera2/CameraX packed YUV path. */
    fun extractFromPackedYuvBuffers(
        yBuf: java.nio.ByteBuffer,
        width: Int,
        height: Int,
        uvBuf: java.nio.ByteBuffer? = null,
        uBuf: java.nio.ByteBuffer? = null,
        vBuf: java.nio.ByteBuffer? = null,
        isNv12: Boolean = true
    ): SceneLightingFeatures? {
        if (width < 4 || height < 4 || yBuf.capacity() < width * height) return null

        val cols = min(GRID_COLS, width)
        val rows = min(GRID_ROWS, height)
        val fineHist = IntArray(HIST_FINE_BINS)
        val hist8 = FloatArray(8)

        var totalSamples = 0
        var sumLuma = 0.0
        var highlightClipCount = 0
        var brightCount = 0
        var crushedCount = 0
        var darkCount = 0

        var centerSum = 0.0
        var centerCount = 0
        var borderSum = 0.0
        var borderCount = 0

        val cLeft = (cols * 0.30f).toInt()
        val cRight = (cols * 0.70f).toInt()
        val cTop = (rows * 0.30f).toInt()
        val cBottom = (rows * 0.70f).toInt()

        for (ry in 0 until rows) {
            val y = ((ry + 0.5f) * height / rows).toInt().coerceIn(0, height - 1)
            val rowOffset = y * width
            val inCenterY = ry in cTop until cBottom
            val isBorderY = ry <= 2 || ry >= rows - 3

            for (rx in 0 until cols) {
                val x = ((rx + 0.5f) * width / cols).toInt().coerceIn(0, width - 1)
                val lumaByte = yBuf.get(rowOffset + x).toInt() and 0xFF
                fineHist[lumaByte]++
                hist8[(lumaByte ushr 5).coerceIn(0, 7)] += 1f
                totalSamples++
                sumLuma += lumaByte

                if (lumaByte >= 244) highlightClipCount++
                if (lumaByte >= 218) brightCount++
                if (lumaByte <= 16) crushedCount++
                if (lumaByte <= 44) darkCount++

                val inCenterX = rx in cLeft until cRight
                val isBorderX = rx <= 2 || rx >= cols - 3
                if (inCenterY && inCenterX) {
                    centerSum += lumaByte
                    centerCount++
                } else if (isBorderY || isBorderX) {
                    borderSum += lumaByte
                    borderCount++
                }
            }
        }

        if (totalSamples == 0) return null
        val invTotal = 1f / totalSamples.toFloat()
        for (i in 0 until 8) {
            hist8[i] *= invTotal
        }

        val p10 = percentileFromHist(fineHist, totalSamples, 0.10f) / 255f
        val p50 = percentileFromHist(fineHist, totalSamples, 0.50f) / 255f
        val p90 = percentileFromHist(fineHist, totalSamples, 0.90f) / 255f
        val p99 = percentileFromHist(fineHist, totalSamples, 0.99f) / 255f

        val meanLuma = (sumLuma / totalSamples / 255.0).toFloat().coerceIn(0f, 1f)
        val centerMean = if (centerCount > 0) (centerSum / centerCount / 255.0).toFloat() else meanLuma
        val borderMean = if (borderCount > 0) (borderSum / borderCount / 255.0).toFloat() else meanLuma
        val backlightRatio = (borderMean / max(centerMean, 0.05f)).coerceIn(0f, 8f)

        val uvW = width / 2
        val uvH = height / 2
        var sumMag = 0.0
        var sumU = 0.0
        var sumV = 0.0
        var warmEarthCount = 0
        var greenFoliageCount = 0
        var brightSampleCount = 0
        var neutralBrightCount = 0
        var cCount = 0
        if (uvW >= 2 && uvH >= 2) {
            val cCols = min(12, uvW)
            val cRows = min(9, uvH)
            if (uvBuf != null && uvBuf.capacity() >= uvW * uvH * 2) {
                for (ry in 0 until cRows) {
                    val y = ((ry + 0.5f) * uvH / cRows).toInt().coerceIn(0, uvH - 1)
                    val rowOff = y * uvW * 2
                    val ly = (y * 2).coerceIn(0, height - 1) * width
                    for (rx in 0 until cCols) {
                        val x = ((rx + 0.5f) * uvW / cCols).toInt().coerceIn(0, uvW - 1)
                        val idx = rowOff + x * 2
                        val b0 = (uvBuf.get(idx).toInt() and 0xFF) - 128
                        val b1 = (uvBuf.get(idx + 1).toInt() and 0xFF) - 128
                        val u = (if (isNv12) b0 else b1) / 255f
                        val v = (if (isNv12) b1 else b0) / 255f
                        val luma = yBuf.get(ly + (x * 2).coerceIn(0, width - 1)).toInt() and 0xFF
                        sumMag += sqrt((u * u + v * v).toDouble()) / 0.7098
                        sumU += u
                        sumV += v
                        // Warm soil / brown earth / terracotta / dry stubble signature in YUV
                        if (v > 0.022f && u < -0.012f && luma in 24..215) warmEarthCount++
                        // Green crops / grass / foliage signature in YUV (R & B suppressed relative to G)
                        if (u < -0.018f && v < 0.018f && luma in 24..215) greenFoliageCount++
                        if (luma >= 168) {
                            brightSampleCount++
                            if (abs(u) < 0.036f && abs(v) < 0.036f) neutralBrightCount++
                        }
                        cCount++
                    }
                }
            } else if (uBuf != null && vBuf != null && uBuf.capacity() >= uvW * uvH && vBuf.capacity() >= uvW * uvH) {
                for (ry in 0 until cRows) {
                    val y = ((ry + 0.5f) * uvH / cRows).toInt().coerceIn(0, uvH - 1)
                    val rowOff = y * uvW
                    val ly = (y * 2).coerceIn(0, height - 1) * width
                    for (rx in 0 until cCols) {
                        val x = ((rx + 0.5f) * uvW / cCols).toInt().coerceIn(0, uvW - 1)
                        val u = ((uBuf.get(rowOff + x).toInt() and 0xFF) - 128) / 255f
                        val v = ((vBuf.get(rowOff + x).toInt() and 0xFF) - 128) / 255f
                        val luma = yBuf.get(ly + (x * 2).coerceIn(0, width - 1)).toInt() and 0xFF
                        sumMag += sqrt((u * u + v * v).toDouble()) / 0.7098
                        sumU += u
                        sumV += v
                        if (v > 0.022f && u < -0.012f && luma in 24..215) warmEarthCount++
                        if (u < -0.018f && v < 0.018f && luma in 24..215) greenFoliageCount++
                        if (luma >= 168) {
                            brightSampleCount++
                            if (abs(u) < 0.036f && abs(v) < 0.036f) neutralBrightCount++
                        }
                        cCount++
                    }
                }
            }
        }
        val chroma = finalizeChromaMetrics(
            cCount = cCount,
            sumMag = sumMag,
            sumU = sumU,
            sumV = sumV,
            warmEarthCount = warmEarthCount,
            greenFoliageCount = greenFoliageCount,
            brightSampleCount = brightSampleCount,
            neutralBrightCount = neutralBrightCount
        )

        return SceneLightingFeatures(
            meanLuma = meanLuma,
            medianLuma = p50,
            p10Luma = p10,
            p90Luma = p90,
            p99Luma = p99,
            highlightClipRatio = highlightClipCount * invTotal,
            brightRatio = brightCount * invTotal,
            crushedShadowRatio = crushedCount * invTotal,
            darkRatio = darkCount * invTotal,
            centerMeanLuma = centerMean.coerceIn(0f, 1f),
            borderMeanLuma = borderMean.coerceIn(0f, 1f),
            backlightRatio = backlightRatio,
            dynamicRange = (p90 - p10).coerceIn(0f, 1f),
            histogram8 = hist8,
            chromaSpread = chroma.chromaSpread,
            meanU = chroma.meanU,
            meanV = chroma.meanV,
            warmEarthRatio = chroma.warmEarthRatio,
            greenFoliageRatio = chroma.greenFoliageRatio,
            neutralHighlightRatio = chroma.neutralHighlightRatio,
            groundColorDominance = chroma.groundColorDominance,
            isGrayWorldTrap = chroma.isGrayWorldTrap
        )
    }

    private data class ChromaMetrics(
        val chromaSpread: Float,
        val meanU: Float,
        val meanV: Float,
        val warmEarthRatio: Float,
        val greenFoliageRatio: Float,
        val neutralHighlightRatio: Float,
        val groundColorDominance: Float,
        val isGrayWorldTrap: Boolean
    )

    private fun finalizeChromaMetrics(
        cCount: Int,
        sumMag: Double,
        sumU: Double,
        sumV: Double,
        warmEarthCount: Int,
        greenFoliageCount: Int,
        brightSampleCount: Int,
        neutralBrightCount: Int
    ): ChromaMetrics {
        if (cCount <= 0) {
            return ChromaMetrics(0f, 0f, 0f, 0f, 0f, 0f, 0f, false)
        }
        val inv = 1f / cCount.toFloat()
        val spread = (sumMag / cCount).toFloat().coerceIn(0f, 1f)
        val meanU = (sumU / cCount).toFloat().coerceIn(-0.5f, 0.5f)
        val meanV = (sumV / cCount).toFloat().coerceIn(-0.5f, 0.5f)
        val warmRatio = (warmEarthCount * inv).coerceIn(0f, 1f)
        val greenRatio = (greenFoliageCount * inv).coerceIn(0f, 1f)
        val neutralHiRatio = if (brightSampleCount > 0) {
            (neutralBrightCount.toFloat() / cCount.toFloat()).coerceIn(0f, 1f)
        } else 0f

        val dominantGround = max(warmRatio, greenRatio)
        val combinedGround = (warmRatio + greenRatio).coerceIn(0f, 1f)
        val lacksNeutralRef = neutralHiRatio < 0.06f
        val hasRealChroma = spread >= 0.032f
        val biasStrength = ((combinedGround - 0.34f) / 0.42f).coerceIn(0f, 1f)
        val neutralPenalty = (1f - (neutralHiRatio / 0.10f).coerceIn(0f, 1f))
        val dominance = if (hasRealChroma) {
            (biasStrength * (0.65f + 0.35f * neutralPenalty)).coerceIn(0f, 1f)
        } else 0f
        val isTrap = hasRealChroma && lacksNeutralRef && (dominantGround >= 0.42f || combinedGround >= 0.56f)

        return ChromaMetrics(
            chromaSpread = spread,
            meanU = meanU,
            meanV = meanV,
            warmEarthRatio = warmRatio,
            greenFoliageRatio = greenRatio,
            neutralHighlightRatio = neutralHiRatio,
            groundColorDominance = dominance,
            isGrayWorldTrap = isTrap
        )
    }

    private fun percentileFromHist(hist: IntArray, total: Int, fraction: Float): Int {
        val target = (total * fraction.coerceIn(0f, 1f)).toInt().coerceAtLeast(1)
        var acc = 0
        for (i in 0 until hist.size) {
            acc += hist[i]
            if (acc >= target) return i
        }
        return hist.lastIndex
    }

    private fun computeChromaMetrics(
        yData: ByteArray,
        uvData: ByteArray?,
        uData: ByteArray?,
        vData: ByteArray?,
        width: Int,
        height: Int,
        isNv12: Boolean
    ): ChromaMetrics {
        val uvW = width / 2
        val uvH = height / 2
        if (uvW < 2 || uvH < 2) return ChromaMetrics(0f, 0f, 0f, 0f, 0f, 0f, 0f, false)

        var sumMag = 0.0
        var sumU = 0.0
        var sumV = 0.0
        var warmEarthCount = 0
        var greenFoliageCount = 0
        var brightSampleCount = 0
        var neutralBrightCount = 0
        var count = 0
        val cols = min(12, uvW)
        val rows = min(9, uvH)

        if (uvData != null && uvData.size >= uvW * uvH * 2) {
            for (ry in 0 until rows) {
                val y = ((ry + 0.5f) * uvH / rows).toInt().coerceIn(0, uvH - 1)
                val rowOff = y * uvW * 2
                val ly = (y * 2).coerceIn(0, height - 1) * width
                for (rx in 0 until cols) {
                    val x = ((rx + 0.5f) * uvW / cols).toInt().coerceIn(0, uvW - 1)
                    val idx = rowOff + x * 2
                    val b0 = (uvData[idx].toInt() and 0xFF) - 128
                    val b1 = (uvData[idx + 1].toInt() and 0xFF) - 128
                    val u = (if (isNv12) b0 else b1) / 255f
                    val v = (if (isNv12) b1 else b0) / 255f
                    val luma = yData[ly + (x * 2).coerceIn(0, width - 1)].toInt() and 0xFF
                    sumMag += sqrt((u * u + v * v).toDouble()) / 0.7098
                    sumU += u
                    sumV += v
                    if (v > 0.022f && u < -0.012f && luma in 24..215) warmEarthCount++
                    if (u < -0.018f && v < 0.018f && luma in 24..215) greenFoliageCount++
                    if (luma >= 168) {
                        brightSampleCount++
                        if (abs(u) < 0.036f && abs(v) < 0.036f) neutralBrightCount++
                    }
                    count++
                }
            }
        } else if (uData != null && vData != null && uData.size >= uvW * uvH && vData.size >= uvW * uvH) {
            for (ry in 0 until rows) {
                val y = ((ry + 0.5f) * uvH / rows).toInt().coerceIn(0, uvH - 1)
                val rowOff = y * uvW
                val ly = (y * 2).coerceIn(0, height - 1) * width
                for (rx in 0 until cols) {
                    val x = ((rx + 0.5f) * uvW / cols).toInt().coerceIn(0, uvW - 1)
                    val u = ((uData[rowOff + x].toInt() and 0xFF) - 128) / 255f
                    val v = ((vData[rowOff + x].toInt() and 0xFF) - 128) / 255f
                    val luma = yData[ly + (x * 2).coerceIn(0, width - 1)].toInt() and 0xFF
                    sumMag += sqrt((u * u + v * v).toDouble()) / 0.7098
                    sumU += u
                    sumV += v
                    if (v > 0.022f && u < -0.012f && luma in 24..215) warmEarthCount++
                    if (u < -0.018f && v < 0.018f && luma in 24..215) greenFoliageCount++
                    if (luma >= 168) {
                        brightSampleCount++
                        if (abs(u) < 0.036f && abs(v) < 0.036f) neutralBrightCount++
                    }
                    count++
                }
            }
        }

        return finalizeChromaMetrics(
            cCount = count,
            sumMag = sumMag,
            sumU = sumU,
            sumV = sumV,
            warmEarthCount = warmEarthCount,
            greenFoliageCount = greenFoliageCount,
            brightSampleCount = brightSampleCount,
            neutralBrightCount = neutralBrightCount
        )
    }
}

/**
 * Pure Kotlin compact codec for persisting learned exposure profiles locally inside DataStore
 * with zero external JSON/Android runtime dependencies.
 */
object AiExposureProfileCodec {
    private const val MAGIC = "AIAE_V1"
    private const val RECORD_SEP = "\n"
    private const val FIELD_SEP = "|"

    fun encode(profiles: List<LearnedExposureProfile>): String {
        if (profiles.isEmpty()) return ""
        return buildString {
            append(MAGIC)
            profiles.forEach { p ->
                append(RECORD_SEP)
                val safeId = p.id.replace(FIELD_SEP, "_").replace(RECORD_SEP, "")
                val safeLens = p.lensKey.replace(FIELD_SEP, "_").replace(RECORD_SEP, "")
                val f = p.features
                append(safeId).append(FIELD_SEP)
                append(safeLens).append(FIELD_SEP)
                append(p.originalEv).append(FIELD_SEP)
                append(p.targetEv).append(FIELD_SEP)
                append(p.learnedDeltaEv).append(FIELD_SEP)
                append(p.sampleCount).append(FIELD_SEP)
                append(p.updatedAtMs).append(FIELD_SEP)
                append(f.meanLuma).append(FIELD_SEP)
                append(f.medianLuma).append(FIELD_SEP)
                append(f.p10Luma).append(FIELD_SEP)
                append(f.p90Luma).append(FIELD_SEP)
                append(f.p99Luma).append(FIELD_SEP)
                append(f.highlightClipRatio).append(FIELD_SEP)
                append(f.brightRatio).append(FIELD_SEP)
                append(f.crushedShadowRatio).append(FIELD_SEP)
                append(f.darkRatio).append(FIELD_SEP)
                append(f.centerMeanLuma).append(FIELD_SEP)
                append(f.borderMeanLuma).append(FIELD_SEP)
                append(f.backlightRatio).append(FIELD_SEP)
                append(f.dynamicRange).append(FIELD_SEP)
                append(f.chromaSpread).append(FIELD_SEP)
                append(f.histogram8.joinToString(","))
            }
        }
    }

    fun decode(raw: String?): List<LearnedExposureProfile> {
        if (raw.isNullOrBlank()) return emptyList()
        val lines = raw.split(RECORD_SEP)
        if (lines.firstOrNull() != MAGIC) return emptyList()
        val result = ArrayList<LearnedExposureProfile>(lines.size - 1)
        for (i in 1 until lines.size) {
            val line = lines[i]
            if (line.isBlank()) continue
            val parts = line.split(FIELD_SEP)
            if (parts.size < 22) continue
            runCatching {
                val histParts = parts[21].split(",")
                if (histParts.size != 8) return@runCatching
                val hist = FloatArray(8) { idx -> histParts[idx].toFloat().coerceIn(0f, 1f) }
                val features = SceneLightingFeatures(
                    meanLuma = parts[7].toFloat(),
                    medianLuma = parts[8].toFloat(),
                    p10Luma = parts[9].toFloat(),
                    p90Luma = parts[10].toFloat(),
                    p99Luma = parts[11].toFloat(),
                    highlightClipRatio = parts[12].toFloat(),
                    brightRatio = parts[13].toFloat(),
                    crushedShadowRatio = parts[14].toFloat(),
                    darkRatio = parts[15].toFloat(),
                    centerMeanLuma = parts[16].toFloat(),
                    borderMeanLuma = parts[17].toFloat(),
                    backlightRatio = parts[18].toFloat(),
                    dynamicRange = parts[19].toFloat(),
                    histogram8 = hist,
                    chromaSpread = parts[20].toFloat()
                )
                result.add(
                    LearnedExposureProfile(
                        id = parts[0],
                        lensKey = parts[1],
                        features = features,
                        originalEv = parts[2].toFloat(),
                        targetEv = parts[3].toFloat(),
                        learnedDeltaEv = parts[4].toFloat(),
                        sampleCount = parts[5].toInt().coerceAtLeast(1),
                        updatedAtMs = parts[6].toLong()
                    )
                )
            }
        }
        return result
    }
}

/**
 * Intelligent ~15 FPS on-device Auto Exposure & consistent ground-aware Auto White Balance
 * controller with highlight recovery, restrained shadow lift, backlight compensation,
 * confidence-based manual teaching recall, and time-scaled temporal smoothing to eliminate
 * brightness jumps, flicker, pumping, and gray-world ground color bleaching.
 */
class AiAutoExposureController {
    companion object {
        const val ANALYSIS_INTERVAL_MS = 67L // ~15 FPS (1000 / 15 ≈ 66.7 ms)
        const val SIMILARITY_THRESHOLD = 0.72f
        const val MERGE_THRESHOLD = 0.88f
        const val MAX_PROFILES = 40
        private const val DEADBAND_EV = 0.05f
        // Scaled smoothly from 5 FPS (0.16 EV / 200 ms) -> 15 FPS (0.06 EV / 67 ms) so
        // response is immediate and 3x finer with zero flicker or brightness pumping.
        private const val MAX_STEP_PER_TICK_EV = 0.06f
        private const val SMOOTHING_ALPHA = 0.19f
        private const val MAX_AUTO_HIGHLIGHT_CUT_EV = -1.65f
        private const val MAX_AUTO_SHADOW_LIFT_EV = 1.30f
    }

    private val lock = Any()
    private val profiles = ArrayList<LearnedExposureProfile>()
    val awbController = AiWhiteBalanceController()
    private var lastAnalysisMs: Long = 0L
    private var smoothedDeltaEv: Float = 0f
    private var lastDecision = AiExposureDecision()
    private var activeLensKey: String = ""

    fun shouldSample(nowMs: Long): Boolean = synchronized(lock) {
        if (lastAnalysisMs == 0L || nowMs - lastAnalysisMs >= ANALYSIS_INTERVAL_MS) {
            lastAnalysisMs = nowMs
            true
        } else {
            false
        }
    }

    fun getProfiles(): List<LearnedExposureProfile> = synchronized(lock) {
        profiles.toList()
    }

    fun loadProfiles(loaded: List<LearnedExposureProfile>) = synchronized(lock) {
        profiles.clear()
        profiles.addAll(loaded.sortedByDescending { it.updatedAtMs }.take(MAX_PROFILES))
    }

    fun clearProfiles() = synchronized(lock) {
        profiles.clear()
    }

    fun resetState() = synchronized(lock) {
        lastAnalysisMs = 0L
        smoothedDeltaEv = 0f
        activeLensKey = ""
        awbController.reset()
        lastDecision = AiExposureDecision()
    }

    fun currentDecision(): AiExposureDecision = synchronized(lock) { lastDecision }

    fun currentSmoothedDelta(): Float = synchronized(lock) { smoothedDeltaEv }

    fun analyze(
        features: SceneLightingFeatures,
        lensKey: String,
        baseManualEv: Float,
        minEv: Float,
        maxEv: Float,
        liveWbRedGain: Float = 0f,
        liveWbGreenGain: Float = 0f,
        liveWbBlueGain: Float = 0f,
        pitchDownDeg: Float = 0f,
        nowMs: Long = 0L
    ): AiExposureDecision = synchronized(lock) {
        if (lensKey != activeLensKey) {
            activeLensKey = lensKey
            smoothedDeltaEv = 0f
            awbController.reset()
        }

        val minDelta = (minEv - baseManualEv).coerceAtMost(0f)
        val maxDelta = (maxEv - baseManualEv).coerceAtLeast(0f)
        if (minEv >= maxEv) {
            val unsupported = AiExposureDecision(
                targetDeltaEv = 0f,
                smoothedDeltaEv = 0f,
                sceneLabel = "EV unsupported",
                features = features
            )
            smoothedDeltaEv = 0f
            lastDecision = unsupported
            return unsupported
        }

        val highlightRisk = computeHighlightRisk(features)
        val shadowRisk = computeShadowRisk(features)
        val (autoDelta, autoLabel) = computeAutoCorrection(features, highlightRisk, shadowRisk)

        // Check per-lens learned exposure preferences using confidence-based similarity matching.
        var bestProfile: LearnedExposureProfile? = null
        var bestScore = 0f
        for (p in profiles) {
            if (p.lensKey != lensKey) continue
            val score = computeSimilarity(features, p.features)
            if (score > bestScore) {
                bestScore = score
                bestProfile = p
            }
        }

        val rawTargetDelta: Float
        val sceneLabel: String
        val matchedConfidence: Float
        val matchedId: String?

        if (bestProfile != null && bestScore >= SIMILARITY_THRESHOLD) {
            val blend = ((bestScore - SIMILARITY_THRESHOLD) / (1f - SIMILARITY_THRESHOLD))
                .coerceIn(0.35f, 1.0f)
            rawTargetDelta = (autoDelta * (1f - blend) + bestProfile.learnedDeltaEv * blend)
                .coerceIn(minDelta, maxDelta)
            val pct = (bestScore * 100f).toInt().coerceIn(0, 100)
            sceneLabel = "Learned ($pct%)"
            matchedConfidence = bestScore
            matchedId = bestProfile.id
        } else {
            rawTargetDelta = autoDelta.coerceIn(minDelta, maxDelta)
            sceneLabel = autoLabel
            matchedConfidence = 0f
            matchedId = null
        }

        // Smooth asymmetric temporal filtering: deadband + EMA + max slew rate per tick.
        // Outdoor -> indoor lift ramps slightly slower to avoid brightness pumping while HAL AE settles.
        val diff = rawTargetDelta - smoothedDeltaEv
        if (abs(diff) >= DEADBAND_EV || (abs(rawTargetDelta) < 0.03f && abs(smoothedDeltaEv) > 0.02f)) {
            val alpha = when {
                diff > 0f && features.darkRatio > 0.40f -> SMOOTHING_ALPHA * 0.65f
                diff < 0f && highlightRisk > 0.35f -> SMOOTHING_ALPHA
                else -> SMOOTHING_ALPHA * 0.85f
            }
            val maxUp = if (diff > 0f && features.darkRatio > 0.40f) MAX_STEP_PER_TICK_EV * 0.72f else MAX_STEP_PER_TICK_EV
            val blended = smoothedDeltaEv + diff * alpha
            val step = (blended - smoothedDeltaEv).coerceIn(-MAX_STEP_PER_TICK_EV, maxUp)
            smoothedDeltaEv = (smoothedDeltaEv + step).coerceIn(minDelta, maxDelta)
        }

        val awbDecision = awbController.update(
            features = features,
            liveRedGain = liveWbRedGain,
            liveGreenGain = liveWbGreenGain,
            liveBlueGain = liveWbBlueGain,
            pitchDownDeg = pitchDownDeg,
            nowMs = nowMs
        )

        val decision = AiExposureDecision(
            targetDeltaEv = rawTargetDelta,
            smoothedDeltaEv = smoothedDeltaEv,
            matchedConfidence = matchedConfidence,
            matchedProfileId = matchedId,
            sceneLabel = sceneLabel,
            highlightRisk = highlightRisk,
            shadowRisk = shadowRisk,
            features = features,
            awbDecision = awbDecision
        )
        lastDecision = decision
        return decision
    }

    /**
     * Records a manual exposure teaching sample. If a highly similar scene already exists on
     * this lens, updates/refines it smoothly rather than creating duplicates.
     */
    fun recordTeaching(
        lensKey: String,
        features: SceneLightingFeatures,
        originalEv: Float,
        targetEv: Float,
        nowMs: Long
    ): LearnedExposureProfile = synchronized(lock) {
        val delta = (targetEv - originalEv).coerceIn(-3.0f, 3.0f)
        val mergeIndex = profiles.indexOfFirst { p ->
            p.lensKey == lensKey && computeSimilarity(features, p.features) >= MERGE_THRESHOLD
        }

        val saved: LearnedExposureProfile
        if (mergeIndex >= 0) {
            val existing = profiles[mergeIndex]
            val n = existing.sampleCount + 1
            // Favor the latest user choice strongly while retaining stability across repeated teaches.
            val newWeight = 0.68f
            val mergedDelta = existing.learnedDeltaEv * (1f - newWeight) + delta * newWeight
            val mergedOriginal = existing.originalEv * (1f - newWeight) + originalEv * newWeight
            val mergedTarget = existing.targetEv * (1f - newWeight) + targetEv * newWeight
            val mergedFeatures = blendFeatures(existing.features, features, 0.35f)
            saved = existing.copy(
                features = mergedFeatures,
                originalEv = mergedOriginal,
                targetEv = mergedTarget,
                learnedDeltaEv = mergedDelta,
                sampleCount = n,
                updatedAtMs = nowMs
            )
            profiles[mergeIndex] = saved
        } else {
            saved = LearnedExposureProfile(
                id = "${lensKey}_${nowMs}_${profiles.size}",
                lensKey = lensKey,
                features = features,
                originalEv = originalEv,
                targetEv = targetEv,
                learnedDeltaEv = delta,
                sampleCount = 1,
                updatedAtMs = nowMs
            )
            profiles.add(0, saved)
            if (profiles.size > MAX_PROFILES) {
                profiles.sortByDescending { it.updatedAtMs }
                while (profiles.size > MAX_PROFILES) {
                    profiles.removeAt(profiles.lastIndex)
                }
            }
        }
        // Smoothly steer live smoothing toward the newly taught preference right away.
        smoothedDeltaEv = saved.learnedDeltaEv
        saved
    }

    fun computeSimilarity(a: SceneLightingFeatures, b: SceneLightingFeatures): Float {
        // 1. Histogram Bhattacharyya coefficient (invariant to small spatial shifts)
        var bhatt = 0.0
        for (i in 0 until 8) {
            bhatt += sqrt((a.histogram8[i].coerceAtLeast(0f) * b.histogram8[i].coerceAtLeast(0f)).toDouble())
        }
        val histSim = bhatt.toFloat().coerceIn(0f, 1f)

        // 2. Global luma distribution similarity
        val lumaDist = (
            abs(a.meanLuma - b.meanLuma) * 0.35f +
                abs(a.medianLuma - b.medianLuma) * 0.25f +
                abs(a.p10Luma - b.p10Luma) * 0.20f +
                abs(a.p90Luma - b.p90Luma) * 0.20f
            )
        val lumaSim = (1f - lumaDist / 0.45f).coerceIn(0f, 1f)

        // 3. Highlight & shadow proportion similarity
        val extremeDist = (
            abs(a.highlightClipRatio - b.highlightClipRatio) * 1.4f +
                abs(a.brightRatio - b.brightRatio) * 0.8f +
                abs(a.darkRatio - b.darkRatio) * 0.6f +
                abs(a.crushedShadowRatio - b.crushedShadowRatio) * 1.0f
            )
        val extremeSim = (1f - extremeDist / 0.65f).coerceIn(0f, 1f)

        // 4. Contrast & backlight geometry similarity
        val drSim = (1f - abs(a.dynamicRange - b.dynamicRange) / 0.55f).coerceIn(0f, 1f)
        val blSim = (1f - abs(min(a.backlightRatio, 4f) - min(b.backlightRatio, 4f)) / 2.2f).coerceIn(0f, 1f)
        val geoSim = drSim * 0.55f + blSim * 0.45f

        return (histSim * 0.40f + lumaSim * 0.30f + extremeSim * 0.18f + geoSim * 0.12f)
            .coerceIn(0f, 1f)
    }

    private fun computeHighlightRisk(f: SceneLightingFeatures): Float {
        val clipTerm = (f.highlightClipRatio / 0.12f).coerceIn(0f, 1f) * 0.55f
        val brightTerm = ((f.brightRatio - 0.10f) / 0.45f).coerceIn(0f, 1f) * 0.30f
        val peakTerm = ((f.p99Luma - 0.90f) / 0.10f).coerceIn(0f, 1f) * 0.15f
        return (clipTerm + brightTerm + peakTerm).coerceIn(0f, 1f)
    }

    private fun computeShadowRisk(f: SceneLightingFeatures): Float {
        val darkTerm = ((f.darkRatio - 0.25f) / 0.55f).coerceIn(0f, 1f) * 0.50f
        val meanTerm = ((0.30f - f.meanLuma) / 0.24f).coerceIn(0f, 1f) * 0.35f
        val crushTerm = (f.crushedShadowRatio / 0.25f).coerceIn(0f, 1f) * 0.15f
        return (darkTerm + meanTerm + crushTerm).coerceIn(0f, 1f)
    }

    private fun computeAutoCorrection(
        f: SceneLightingFeatures,
        highlightRisk: Float,
        shadowRisk: Float
    ): Pair<Float, String> {
        val isBacklit = f.backlightRatio > 1.75f && f.centerMeanLuma < 0.42f && f.borderMeanLuma > 0.50f
        val hasBrightSkyEvidence = f.p90Luma >= 0.68f || f.brightRatio >= 0.10f || f.borderMeanLuma >= 0.50f
        val hasShadowedSubjectWithSky = hasBrightSkyEvidence &&
            f.centerMeanLuma < 0.36f &&
            f.darkRatio > 0.34f &&
            f.highlightClipRatio < 0.14f &&
            f.meanLuma < 0.62f

        // Priority 1: Overexposed / washed-out highlights (do not crush shadowed subjects for moderate sky)
        if ((highlightRisk > 0.28f || f.meanLuma > 0.64f) && !hasShadowedSubjectWithSky) {
            val excessMean = ((f.meanLuma - 0.58f) / 0.30f).coerceIn(0f, 1f)
            val severity = max(highlightRisk, excessMean)
            val cut = (-severity * 1.55f).coerceIn(MAX_AUTO_HIGHLIGHT_CUT_EV, -0.15f)
            return cut to "Highlight recovery"
        }

        // Priority 2: Strong backlight or outdoor tree-shadow under bright sky — lift gently with highlight guard
        if ((isBacklit || hasShadowedSubjectWithSky) && f.highlightClipRatio < 0.14f) {
            val lift = ((0.42f - f.centerMeanLuma) * 1.65f).coerceIn(0.14f, 0.72f)
            val highlightGuard = (1f - f.highlightClipRatio / 0.16f).coerceIn(0.22f, 1f)
            return (lift * highlightGuard) to "Backlight balance"
        }

        // Priority 3: Unnecessarily dark shadows with highlight headroom (including small dappled highlights)
        if (shadowRisk > 0.28f && f.highlightClipRatio < 0.08f && f.p99Luma < 0.96f) {
            val headroom = (1f - ((f.p90Luma - 0.55f) / 0.42f).coerceIn(0f, 1f)).coerceIn(0.22f, 1f)
            val lift = (shadowRisk * MAX_AUTO_SHADOW_LIFT_EV * headroom).coerceIn(0.15f, MAX_AUTO_SHADOW_LIFT_EV)
            return lift to "Shadow lift"
        }

        return 0f to "Balanced"
    }

    private fun blendFeatures(
        oldF: SceneLightingFeatures,
        newF: SceneLightingFeatures,
        alpha: Float
    ): SceneLightingFeatures {
        val inv = 1f - alpha
        val hist = FloatArray(8) { i -> oldF.histogram8[i] * inv + newF.histogram8[i] * alpha }
        return SceneLightingFeatures(
            meanLuma = oldF.meanLuma * inv + newF.meanLuma * alpha,
            medianLuma = oldF.medianLuma * inv + newF.medianLuma * alpha,
            p10Luma = oldF.p10Luma * inv + newF.p10Luma * alpha,
            p90Luma = oldF.p90Luma * inv + newF.p90Luma * alpha,
            p99Luma = oldF.p99Luma * inv + newF.p99Luma * alpha,
            highlightClipRatio = oldF.highlightClipRatio * inv + newF.highlightClipRatio * alpha,
            brightRatio = oldF.brightRatio * inv + newF.brightRatio * alpha,
            crushedShadowRatio = oldF.crushedShadowRatio * inv + newF.crushedShadowRatio * alpha,
            darkRatio = oldF.darkRatio * inv + newF.darkRatio * alpha,
            centerMeanLuma = oldF.centerMeanLuma * inv + newF.centerMeanLuma * alpha,
            borderMeanLuma = oldF.borderMeanLuma * inv + newF.borderMeanLuma * alpha,
            backlightRatio = oldF.backlightRatio * inv + newF.backlightRatio * alpha,
            dynamicRange = oldF.dynamicRange * inv + newF.dynamicRange * alpha,
            histogram8 = hist,
            chromaSpread = oldF.chromaSpread * inv + newF.chromaSpread * alpha,
            meanU = oldF.meanU * inv + newF.meanU * alpha,
            meanV = oldF.meanV * inv + newF.meanV * alpha,
            warmEarthRatio = oldF.warmEarthRatio * inv + newF.warmEarthRatio * alpha,
            greenFoliageRatio = oldF.greenFoliageRatio * inv + newF.greenFoliageRatio * alpha,
            neutralHighlightRatio = oldF.neutralHighlightRatio * inv + newF.neutralHighlightRatio * alpha,
            groundColorDominance = oldF.groundColorDominance * inv + newF.groundColorDominance * alpha,
            isGrayWorldTrap = newF.isGrayWorldTrap
        )
    }
}

/**
 * Ground-consistent Auto White Balance controller built specifically to prevent gray-world AWB
 * from neutralizing brown farm soil, dry earth, and green crops into fake white when tilting the
 * camera down toward the same land.
 *
 * Strategy:
 * 1. While viewing a balanced/horizon scene (upright or with neutral highlights/sky), smoothly
 *    learns the true ambient illuminant gains (`anchorR/G/B`) via slow EMA.
 * 2. When tilting down toward the ground (`pitchDownDeg >= 28°`) OR detecting a gray-world trap
 *    (soil/crop dominance with scarce neutral highlights), locks hardware `CONTROL_AWB_LOCK`
 *    and computes a gentle residual GPU RGB gain trim (`anchor / live`, safely clamped) so
 *    both preview and recorded video keep true, consistent natural ground color.
 * 3. Releases the lock smoothly if the phone returns upright with neutral references OR if a
 *    sustained major lighting change occurs (e.g., walking from sunny farm into an indoor barn).
 */
class AiWhiteBalanceController {
    companion object {
        private const val ANCHOR_EMA_ALPHA = 0.08f
        private const val TRIM_EMA_ALPHA = 0.22f
        private const val MIN_TRIM_GAIN = 0.82f
        private const val MAX_TRIM_GAIN = 1.22f
        private const val PITCH_ENTER_GROUND_DEG = 28f
        private const val PITCH_EXIT_GROUND_DEG = 18f
        private const val ENTER_CONFIRM_TICKS = 2
        private const val EXIT_CONFIRM_TICKS = 4
        private const val SUSTAINED_LIGHT_SHIFT_TICKS = 22 // ~1.5 s at 15 FPS
    }

    private var anchorR = 0f
    private var anchorG = 0f
    private var anchorB = 0f
    private var anchorLuma = 0f
    private var hasAnchor = false

    private var mode = AiWhiteBalanceMode.TRACKING
    private var enterCounter = 0
    private var exitCounter = 0
    private var lightShiftCounter = 0

    private var smoothedTrimR = 1f
    private var smoothedTrimG = 1f
    private var smoothedTrimB = 1f

    @Volatile var lastDecision = AiWhiteBalanceDecision()
        private set

    fun reset() {
        anchorR = 0f
        anchorG = 0f
        anchorB = 0f
        anchorLuma = 0f
        hasAnchor = false
        mode = AiWhiteBalanceMode.TRACKING
        enterCounter = 0
        exitCounter = 0
        lightShiftCounter = 0
        smoothedTrimR = 1f
        smoothedTrimG = 1f
        smoothedTrimB = 1f
        lastDecision = AiWhiteBalanceDecision()
    }

    fun update(
        features: SceneLightingFeatures,
        liveRedGain: Float,
        liveGreenGain: Float,
        liveBlueGain: Float,
        pitchDownDeg: Float,
        nowMs: Long = 0L
    ): AiWhiteBalanceDecision {
        val validGains = liveRedGain > 0.2f && liveGreenGain > 0.2f && liveBlueGain > 0.2f &&
            liveRedGain.isFinite() && liveGreenGain.isFinite() && liveBlueGain.isFinite()

        val pitchGroundScore = ((pitchDownDeg - 18f) / 28f).coerceIn(0f, 1f)
        val groundConfidence = max(
            features.groundColorDominance,
            if (features.warmEarthRatio + features.greenFoliageRatio > 0.22f) pitchGroundScore else pitchGroundScore * 0.5f
        ).coerceIn(0f, 1f)

        val likelyGround = (pitchDownDeg >= PITCH_ENTER_GROUND_DEG &&
            (features.warmEarthRatio + features.greenFoliageRatio >= 0.22f || features.neutralHighlightRatio < 0.08f)) ||
            features.isGrayWorldTrap
        val clearReferenceScene = pitchDownDeg < PITCH_EXIT_GROUND_DEG &&
            !features.isGrayWorldTrap &&
            (features.neutralHighlightRatio >= 0.05f || features.groundColorDominance < 0.30f)

        // Detect sustained major exposure/illuminant transition (e.g., sunny farm -> dark indoor shed)
        val majorLumaShift = hasAnchor && abs(features.meanLuma - anchorLuma) > 0.28f
        if (majorLumaShift) {
            lightShiftCounter++
        } else {
            lightShiftCounter = max(0, lightShiftCounter - 1)
        }

        when (mode) {
            AiWhiteBalanceMode.TRACKING -> {
                if (likelyGround && hasAnchor) {
                    enterCounter++
                    if (enterCounter >= ENTER_CONFIRM_TICKS) {
                        mode = AiWhiteBalanceMode.GROUND_LOCKED
                        enterCounter = 0
                        exitCounter = 0
                    }
                } else {
                    enterCounter = max(0, enterCounter - 1)
                }

                // Update anchor illuminant smoothly only when seeing a trustworthy balanced scene.
                if (validGains && !likelyGround && (!hasAnchor || clearReferenceScene || features.neutralHighlightRatio >= 0.04f)) {
                    if (!hasAnchor) {
                        anchorR = liveRedGain
                        anchorG = liveGreenGain
                        anchorB = liveBlueGain
                        anchorLuma = features.meanLuma
                        hasAnchor = true
                    } else {
                        anchorR += (liveRedGain - anchorR) * ANCHOR_EMA_ALPHA
                        anchorG += (liveGreenGain - anchorG) * ANCHOR_EMA_ALPHA
                        anchorB += (liveBlueGain - anchorB) * ANCHOR_EMA_ALPHA
                        anchorLuma += (features.meanLuma - anchorLuma) * ANCHOR_EMA_ALPHA
                    }
                }
            }
            AiWhiteBalanceMode.GROUND_LOCKED -> {
                if (lightShiftCounter >= SUSTAINED_LIGHT_SHIFT_TICKS) {
                    mode = AiWhiteBalanceMode.ADAPTING
                    lightShiftCounter = 0
                    exitCounter = 0
                } else if (clearReferenceScene) {
                    exitCounter++
                    if (exitCounter >= EXIT_CONFIRM_TICKS) {
                        mode = AiWhiteBalanceMode.TRACKING
                        exitCounter = 0
                    }
                } else {
                    exitCounter = max(0, exitCounter - 1)
                }
            }
            AiWhiteBalanceMode.ADAPTING -> {
                // Re-anchor smoothly to the new genuine illuminant (e.g., indoor lighting)
                if (validGains) {
                    anchorR += (liveRedGain - anchorR) * 0.20f
                    anchorG += (liveGreenGain - anchorG) * 0.20f
                    anchorB += (liveBlueGain - anchorB) * 0.20f
                    anchorLuma += (features.meanLuma - anchorLuma) * 0.20f
                }
                if (!majorLumaShift || clearReferenceScene) {
                    mode = AiWhiteBalanceMode.TRACKING
                }
            }
        }

        // Compute gentle residual GPU RGB trim if Camera2 drifted before hardware lock engaged.
        var targetTrimR = 1f
        var targetTrimG = 1f
        var targetTrimB = 1f
        if (mode == AiWhiteBalanceMode.GROUND_LOCKED && hasAnchor && validGains) {
            val rawR = (anchorR / liveRedGain).coerceIn(MIN_TRIM_GAIN, MAX_TRIM_GAIN)
            val rawG = (anchorG / liveGreenGain).coerceIn(MIN_TRIM_GAIN, MAX_TRIM_GAIN)
            val rawB = (anchorB / liveBlueGain).coerceIn(MIN_TRIM_GAIN, MAX_TRIM_GAIN)
            // Normalize around green so luminance stays rock-steady while chroma matches the horizon anchor!
            val norm = rawG.coerceAtLeast(0.5f)
            targetTrimR = (rawR / norm).coerceIn(MIN_TRIM_GAIN, MAX_TRIM_GAIN)
            targetTrimG = 1f
            targetTrimB = (rawB / norm).coerceIn(MIN_TRIM_GAIN, MAX_TRIM_GAIN)
        }

        smoothedTrimR += (targetTrimR - smoothedTrimR) * TRIM_EMA_ALPHA
        smoothedTrimG += (targetTrimG - smoothedTrimG) * TRIM_EMA_ALPHA
        smoothedTrimB += (targetTrimB - smoothedTrimB) * TRIM_EMA_ALPHA

        val shouldLock = mode == AiWhiteBalanceMode.GROUND_LOCKED
        val label = when (mode) {
            AiWhiteBalanceMode.GROUND_LOCKED -> "AWB Land Lock"
            AiWhiteBalanceMode.ADAPTING -> "AWB Adapting"
            AiWhiteBalanceMode.TRACKING -> "AWB Auto"
        }

        val decision = AiWhiteBalanceDecision(
            mode = mode,
            shouldLockHardwareAwb = shouldLock,
            anchorRedGain = anchorR,
            anchorGreenGain = anchorG,
            anchorBlueGain = anchorB,
            trimRed = smoothedTrimR,
            trimGreen = smoothedTrimG,
            trimBlue = smoothedTrimB,
            groundConfidence = groundConfidence,
            pitchDownDeg = pitchDownDeg,
            statusLabel = label
        )
        lastDecision = decision
        return decision
    }
}

