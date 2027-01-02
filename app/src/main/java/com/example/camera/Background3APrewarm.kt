package com.example.camera

import android.hardware.camera2.CaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow

/**
 * Hardware routing decision for lightweight background AE/AWB prewarming.
 */
internal enum class PrewarmRoute {
    /** Secondary sensor shares the active logical multi-camera device (no extra CameraDevice open). */
    LOGICAL_PHYSICAL_STREAM,

    /** Secondary sensor is a separate public camera explicitly listed in concurrentCameraIds. */
    CONCURRENT_STANDALONE,

    /** Secondary sensor is a separate public camera not listed in concurrentCameraIds (graceful fallback on HAL reject). */
    BEST_EFFORT_STANDALONE,

    /** Cannot prewarm concurrently (same open device ID, hidden non-standalone child, or unsupported). */
    UNAVAILABLE
}

/**
 * Pure-Kotlin immutable snapshot of a sensor's physical 3A (AE/AWB/CCM) state.
 * Safe to share between background metering, active recording, and GPU transition shaders.
 */
internal class Prewarmed3AState(
    val lensKey: String,
    val cameraId: String,
    val physicalId: String?,
    val sensorTimestampNs: Long,
    val captureWallNs: Long,
    val exposureTimeNs: Long,
    val rollingShutterSkewNs: Long,
    val iso: Int,
    val aperture: Float,
    val aeState: Int,
    val awbState: Int,
    val wbRedGain: Float,
    val wbGreenGain: Float,
    val wbBlueGain: Float,
    val colorTransformMatrix: FloatArray? = null,
    val sampleCount: Long = 1L
) {
    /** Effective aperture f-number (uses 1.0f only when hardware omits aperture metadata). */
    val safeAperture: Float
        get() = if (aperture.isFinite() && aperture > 0.5f) aperture else 0f

    /**
     * Aperture-normalized exposure product `(ISO * exposureSec) / N^2` (higher = brighter integration).
     * When aperture metadata is unavailable on either lens, callers compare unnormalized `ISO * exposureSec`.
     */
    val normalizedExposureProduct: Double
        get() {
            if (iso <= 0 || exposureTimeNs <= 0L) return 0.0
            val expSec = exposureTimeNs.toDouble() / 1_000_000_000.0
            val raw = iso.toDouble() * expSec
            val n = safeAperture
            return if (n > 0.5f) raw / (n.toDouble() * n.toDouble()) else raw
        }

    /** Raw sensor exposure product `ISO * exposureSec` without aperture normalization. */
    val rawExposureProduct: Double
        get() = if (iso > 0 && exposureTimeNs > 0L) {
            iso.toDouble() * (exposureTimeNs.toDouble() / 1_000_000_000.0)
        } else 0.0

    /**
     * Physical scene brightness in EV100: `log2(N^2 / t) - log2(ISO / 100)`.
     * Higher EV100 = brighter scene (less light integrated relative to sensitivity).
     */
    val ev100: Double
        get() {
            if (iso <= 0 || exposureTimeNs <= 0L) return Double.NaN
            val expSec = (exposureTimeNs.toDouble() / 1_000_000_000.0).coerceAtLeast(1e-7)
            val n = if (safeAperture > 0.5f) safeAperture.toDouble() else 1.8
            val term1 = ln((n * n) / expSec) / LN_2
            val term2 = ln(iso.toDouble() / 100.0) / LN_2
            return term1 - term2
        }

    val hasValidWb: Boolean
        get() = wbRedGain.isFinite() && wbGreenGain.isFinite() && wbBlueGain.isFinite() &&
            wbRedGain > 0.2f && wbGreenGain > 0.2f && wbBlueGain > 0.2f

    val isAeConverged: Boolean
        get() = aeState == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
            aeState == CaptureResult.CONTROL_AE_STATE_LOCKED ||
            (sampleCount >= MIN_CONVERGENCE_SAMPLES && exposureTimeNs > 0L && iso > 0)

    val isAwbConverged: Boolean
        get() = awbState == CaptureResult.CONTROL_AWB_STATE_CONVERGED ||
            awbState == CaptureResult.CONTROL_AWB_STATE_LOCKED ||
            (sampleCount >= MIN_CONVERGENCE_SAMPLES && hasValidWb)

    fun isFresh(nowNs: Long, maxAgeNs: Long = DEFAULT_MAX_AGE_NS): Boolean {
        if (captureWallNs <= 0L) return false
        val age = nowNs - captureWallNs
        return age in 0L..maxAgeNs
    }

    fun isReadyForHandoff(nowNs: Long, maxAgeNs: Long = DEFAULT_MAX_AGE_NS): Boolean =
        sampleCount >= 2L && isFresh(nowNs, maxAgeNs) && rawExposureProduct > 1e-7

    companion object {
        const val DEFAULT_MAX_AGE_NS: Long = 1_500_000_000L
        const val MIN_CONVERGENCE_SAMPLES: Long = 6L
        private val LN_2 = ln(2.0)

        /** Extracts row-major 3x3 float matrix from Camera2 [ColorSpaceTransform] safely. */
        fun extractMatrix(transform: ColorSpaceTransform?): FloatArray? {
            if (transform == null) return null
            val out = FloatArray(9)
            for (r in 0..2) {
                for (c in 0..2) {
                    val v = transform.getElement(c, r).toFloat()
                    if (!v.isFinite()) return null
                    out[r * 3 + c] = v
                }
            }
            return out
        }
    }
}

/**
 * Result of computing physically matched exposure gain and WB temperature/tint trim
 * between an outgoing lens and an incoming (prewarmed) lens.
 */
internal data class CrossLens3ATrim(
    val gainOffset: Float,
    val redTrim: Float,
    val greenTrim: Float,
    val blueTrim: Float,
    val evDeltaStops: Float,
    val usedPrewarmed3A: Boolean,
    val usedApertureNormalization: Boolean
) {
    companion object {
        val UNITY = CrossLens3ATrim(
            gainOffset = 1.0f,
            redTrim = 1.0f,
            greenTrim = 1.0f,
            blueTrim = 1.0f,
            evDeltaStops = 0f,
            usedPrewarmed3A = false,
            usedApertureNormalization = false
        )
    }
}

/**
 * Lightweight snapshot of background AE/AWB prewarming performance and bandwidth metrics.
 */
internal data class Prewarm3ATelemetry(
    val active: Boolean = false,
    val route: PrewarmRoute = PrewarmRoute.UNAVAILABLE,
    val targetLensKey: String = "",
    val width: Int = 0,
    val height: Int = 0,
    val fpsMin: Int = 0,
    val fpsMax: Int = 0,
    val sampleCount: Long = 0L,
    val discardedFrames: Long = 0L,
    val aeState: Int = 0,
    val awbState: Int = 0,
    val isAeConverged: Boolean = false,
    val isAwbConverged: Boolean = false,
    val lastEv100: Double = Double.NaN,
    val lastEvDeltaStops: Float = 0f,
    val lastGainTrim: Float = 1.0f,
    val promotedCount: Long = 0L,
    val lastOpenLatencyMs: Long = 0L,
    val lastStopReason: String? = null
) {
    /** Estimated raw YUV420 memory bandwidth of the background metering stream in KB/s. */
    val estimatedBandwidthKBps: Int
        get() {
            if (!active || width <= 0 || height <= 0 || fpsMax <= 0) return 0
            val bytesPerFrame = width.toLong() * height.toLong() * 3L / 2L
            return ((bytesPerFrame * fpsMax.toLong()) / 1024L).toInt()
        }
}

/**
 * Pure-Kotlin selectors for the lowest practical YUV resolution, FPS range, and routing policy
 * so background AE/AWB prewarming consumes minimal ISP/CPU/RAM/bandwidth during 4K 30 FPS recording.
 */
internal object Prewarm3ASelector {
    const val DEFAULT_MIN_WIDTH = 160
    const val DEFAULT_MIN_HEIGHT = 120
    const val DEFAULT_MAX_WIDTH = 640
    const val DEFAULT_MAX_HEIGHT = 480
    const val DEFAULT_MAX_FPS = 15

    /**
     * Picks the smallest supported YUV_420_888 size within `[minW x minH .. maxW x maxH]`,
     * avoiding degenerate sub-160x120 vendor sizes that break ISP 3A histograms.
     */
    fun chooseLowestPracticalYuvSize(
        supportedSizes: List<Pair<Int, Int>>,
        maxWidth: Int = DEFAULT_MAX_WIDTH,
        maxHeight: Int = DEFAULT_MAX_HEIGHT,
        minWidth: Int = DEFAULT_MIN_WIDTH,
        minHeight: Int = DEFAULT_MIN_HEIGHT
    ): Pair<Int, Int>? {
        val positive = supportedSizes.filter { (w, h) -> w > 0 && h > 0 }
        if (positive.isEmpty()) return null

        val inWindow = positive.filter { (w, h) ->
            val longSide = maxOf(w, h)
            val shortSide = minOf(w, h)
            longSide >= minWidth && shortSide >= minHeight &&
                longSide <= maxWidth && shortSide <= maxHeight
        }
        if (inWindow.isNotEmpty()) {
            return inWindow.minWithOrNull(compareBy<Pair<Int, Int>> { it.first.toLong() * it.second.toLong() }.thenBy { it.first })
        }

        val aboveMin = positive.filter { (w, h) ->
            maxOf(w, h) >= minWidth && minOf(w, h) >= minHeight
        }
        if (aboveMin.isNotEmpty()) {
            return aboveMin.minWithOrNull(compareBy<Pair<Int, Int>> { it.first.toLong() * it.second.toLong() }.thenBy { it.first })
        }

        return positive.minWithOrNull(compareBy<Pair<Int, Int>> { it.first.toLong() * it.second.toLong() }.thenBy { it.first })
    }

    /**
     * Picks the lowest practical AE FPS range (targeting <= 15 fps) so ISP metering runs
     * stably without stealing memory bandwidth or thermal headroom from 4K 30 FPS recording.
     */
    fun chooseLowestPracticalFpsRange(
        availableRanges: List<Pair<Int, Int>>,
        maxTargetFps: Int = DEFAULT_MAX_FPS
    ): Pair<Int, Int>? {
        val valid = availableRanges.filter { (lo, hi) -> lo > 0 && hi >= lo }
        if (valid.isEmpty()) return null

        val practical = valid.filter { (_, hi) -> hi in 8..maxTargetFps }
        if (practical.isNotEmpty()) {
            return practical.minWithOrNull(
                compareBy<Pair<Int, Int>> { it.second }.thenBy { it.first }
            )
        }

        val aboveMax = valid.filter { (_, hi) -> hi > maxTargetFps }
        if (aboveMax.isNotEmpty()) {
            return aboveMax.minWithOrNull(
                compareBy<Pair<Int, Int>> { it.second }.thenBy { it.first }
            )
        }

        return valid.minWithOrNull(compareBy<Pair<Int, Int>> { it.second }.thenBy { it.first })
    }

    /**
     * Resolves the safest Camera2 concurrency route for prewarming [targetCameraId]/[targetPhysicalId]
     * alongside the currently active camera without risking `ERROR_CAMERA_IN_USE`.
     */
    fun resolvePrewarmRoute(
        activeOpenId: String,
        activeCameraId: String,
        activeIsLogicalMultiCam: Boolean,
        targetCameraId: String,
        targetPhysicalId: String?,
        targetIsStandalonePublic: Boolean,
        concurrentCameraPairs: List<Set<String>>,
        sdkInt: Int
    ): PrewarmRoute {
        val targetOpenId = if (targetPhysicalId != null && targetIsStandalonePublic) {
            targetPhysicalId
        } else {
            targetCameraId
        }
        if (targetOpenId == activeOpenId) {
            return if (activeIsLogicalMultiCam && sdkInt >= 28 && targetPhysicalId != null && targetCameraId == activeCameraId) {
                PrewarmRoute.LOGICAL_PHYSICAL_STREAM
            } else {
                PrewarmRoute.UNAVAILABLE
            }
        }
        if (targetPhysicalId != null && !targetIsStandalonePublic) {
            // Hidden physical child of a different logical parent cannot be opened directly.
            return PrewarmRoute.UNAVAILABLE
        }
        val listedConcurrent = sdkInt >= 30 && concurrentCameraPairs.any { set ->
            activeOpenId in set && targetOpenId in set
        }
        return if (listedConcurrent) {
            PrewarmRoute.CONCURRENT_STANDALONE
        } else {
            PrewarmRoute.BEST_EFFORT_STANDALONE
        }
    }
}

/**
 * Computes physically grounded cross-lens exposure, color temperature, and tint matching
 * while respecting each lens's real aperture, exposure range, ISO range, and EV compensation limits.
 */
internal object CrossLens3AMatcher {
    private val LN_2 = ln(2.0)

    /**
     * Computes exposure gain and normalized RGB (temperature + tint) trim to make Frame #1 of
     * [to3A] visually match the outgoing lens [from3A], decaying smoothly to unity as [to3A]'s
     * hardware AE/AWB finishes fine settling.
     */
    fun computeTransitionTrim(
        from3A: Prewarmed3AState?,
        to3A: Prewarmed3AState?
    ): CrossLens3ATrim {
        if (from3A == null || to3A == null) return CrossLens3ATrim.UNITY
        val bothNormAvailable = from3A.safeAperture > 0.5f && to3A.safeAperture > 0.5f
        val fromProd = if (bothNormAvailable) from3A.normalizedExposureProduct else from3A.rawExposureProduct
        val toProd = if (bothNormAvailable) to3A.normalizedExposureProduct else to3A.rawExposureProduct

        val bothAeReady = from3A.isAeConverged && to3A.isAeConverged
        val gainBlend = if (bothAeReady) 0.85f else 0.55f
        val (gainOffset, evDeltaStops) = if (fromProd > 1e-8 && toProd > 1e-8) {
            val rawRatio = (fromProd / toProd).toFloat().coerceIn(0.68f, 1.46f)
            val stops = (ln(rawRatio.toDouble()) / LN_2).toFloat().coerceIn(-0.55f, 0.55f)
            val blended = (1.0f + (rawRatio - 1.0f) * gainBlend).coerceIn(0.75f, 1.33f)
            blended to stops
        } else {
            1.0f to 0f
        }

        val bothAwbReady = from3A.isAwbConverged && to3A.isAwbConverged
        val wbBlend = if (bothAwbReady) 0.78f else 0.45f
        val redTrim: Float
        val greenTrim: Float
        val blueTrim: Float
        if (from3A.hasValidWb && to3A.hasValidWb) {
            // Match chromaticity (R/G, B/G) for color temperature and gentle G ratio for tint
            // without double-applying exposure brightness changes handled by gainOffset above.
            val fromR = from3A.wbRedGain / from3A.wbGreenGain
            val fromB = from3A.wbBlueGain / from3A.wbGreenGain
            val toR = to3A.wbRedGain / to3A.wbGreenGain
            val toB = to3A.wbBlueGain / to3A.wbGreenGain
            val rawR = (fromR / toR).coerceIn(0.78f, 1.28f)
            val rawB = (fromB / toB).coerceIn(0.78f, 1.28f)
            val rawG = (from3A.wbGreenGain / to3A.wbGreenGain).coerceIn(0.90f, 1.12f)
            redTrim = (1.0f + (rawR - 1.0f) * wbBlend).coerceIn(0.84f, 1.19f)
            greenTrim = (1.0f + (rawG - 1.0f) * (wbBlend * 0.65f)).coerceIn(0.92f, 1.09f)
            blueTrim = (1.0f + (rawB - 1.0f) * wbBlend).coerceIn(0.84f, 1.19f)
        } else {
            redTrim = 1.0f
            greenTrim = 1.0f
            blueTrim = 1.0f
        }

        return CrossLens3ATrim(
            gainOffset = gainOffset,
            redTrim = redTrim,
            greenTrim = greenTrim,
            blueTrim = blueTrim,
            evDeltaStops = evDeltaStops,
            usedPrewarmed3A = true,
            usedApertureNormalization = bothNormAvailable
        )
    }

    /**
     * Converts an EV brightness delta into a safe hardware-clamped `CONTROL_AE_EXPOSURE_COMPENSATION`
     * index offset respecting the target lens's actual compensation range and step.
     */
    fun computeClampedEvIndex(
        baseEvIndex: Int,
        evDeltaStops: Float,
        evStepStops: Float,
        evMinIndex: Int,
        evMaxIndex: Int
    ): Int {
        if (!evDeltaStops.isFinite() || !evStepStops.isFinite() || evStepStops <= 0f) {
            return baseEvIndex.coerceIn(evMinIndex, evMaxIndex)
        }
        val offset = kotlin.math.round(evDeltaStops / evStepStops).toInt()
        return (baseEvIndex + offset).coerceIn(evMinIndex, evMaxIndex)
    }

    /**
     * Approximates an initial `(exposureTimeNs, iso)` seed on the target lens that matches
     * [from3A]'s physical brightness, strictly clamped within the target lens's hardware limits.
     * Returns `null` if either lens lacks valid exposure metadata or hardware ranges.
     */
    fun computeSeedManualExposure(
        from3A: Prewarmed3AState?,
        targetAperture: Float,
        targetExposureRangeNs: LongRange,
        targetIsoRange: IntRange
    ): Pair<Long, Int>? {
        if (from3A == null || from3A.iso <= 0 || from3A.exposureTimeNs <= 0L) return null
        if (targetExposureRangeNs.first <= 0L || targetExposureRangeNs.last < targetExposureRangeNs.first) return null
        if (targetIsoRange.first <= 0 || targetIsoRange.last < targetIsoRange.first) return null

        val fromN = if (from3A.safeAperture > 0.5f) from3A.safeAperture.toDouble() else 1.8
        val toN = if (targetAperture.isFinite() && targetAperture > 0.5f) targetAperture.toDouble() else fromN
        val apertureScale = (toN * toN) / (fromN * fromN)
        val desiredProductNs = from3A.iso.toDouble() * from3A.exposureTimeNs.toDouble() * apertureScale

        // Keep outgoing shutter speed when possible to preserve motion blur cadence, adjusting ISO first.
        val clampedExp = from3A.exposureTimeNs.coerceIn(targetExposureRangeNs)
        val idealIso = (desiredProductNs / clampedExp.toDouble()).toInt()
        val clampedIso = idealIso.coerceIn(targetIsoRange)
        // Recompute exposure if ISO saturated so overall brightness still matches.
        val adjustedExp = if (clampedIso != idealIso && clampedIso > 0) {
            (desiredProductNs / clampedIso.toDouble()).toLong().coerceIn(targetExposureRangeNs)
        } else {
            clampedExp
        }
        return adjustedExp to clampedIso
    }

    /**
     * Optional conservative CCM diagonal bias ratio for matching sensor color science response
     * when both lenses supply valid 3x3 `COLOR_CORRECTION_TRANSFORM` matrices.
     */
    fun computeCcmDiagonalRatio(fromMatrix: FloatArray?, toMatrix: FloatArray?): FloatArray? {
        if (fromMatrix == null || toMatrix == null || fromMatrix.size < 9 || toMatrix.size < 9) return null
        val out = FloatArray(3)
        val diagIdx = intArrayOf(0, 4, 8)
        for (i in 0..2) {
            val f = fromMatrix[diagIdx[i]]
            val t = toMatrix[diagIdx[i]]
            if (!f.isFinite() || !t.isFinite() || abs(t) < 0.05f || f <= 0f || t <= 0f) {
                return null
            }
            out[i] = (f / t).coerceIn(0.90f, 1.12f)
        }
        return out
    }

    /** Convenience helper: computes target EV100 difference in stops for logging/telemetry. */
    fun evDeltaStops(from3A: Prewarmed3AState?, to3A: Prewarmed3AState?): Float {
        if (from3A == null || to3A == null) return 0f
        val fromEv = from3A.ev100
        val toEv = to3A.ev100
        if (!fromEv.isFinite() || !toEv.isFinite()) return 0f
        return (toEv - fromEv).toFloat()
    }
}
