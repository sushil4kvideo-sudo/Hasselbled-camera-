package com.example.camera

import com.example.data.VideoFrameRate
import com.example.data.VideoResolution
import kotlin.math.abs

/**
 * Camera Pro-compatible physical sensor pairing rules for Special Video.
 * Ratios are system-equivalent video magnification values, not the currently selected UI zoom.
 */
object SpecialVideoPhysicalPairMath {

    fun isOneXMain(intrinsicZoomRatio: Float): Boolean =
        intrinsicZoomRatio.isFinite() && intrinsicZoomRatio > 0f &&
            abs(intrinsicZoomRatio - 1f) <= MAIN_ONE_X_TOLERANCE

    fun isUltraWideCandidate(mainZoomRatio: Float, candidateZoomRatio: Float): Boolean {
        if (!isOneXMain(mainZoomRatio)) return false
        if (!candidateZoomRatio.isFinite() || candidateZoomRatio <= 0f) return false
        val widestAllowedRatio = minOf(MAX_ULTRA_WIDE_RATIO, mainZoomRatio - MIN_LENS_RATIO_SEPARATION)
        return widestAllowedRatio >= MIN_ULTRA_WIDE_RATIO &&
            candidateZoomRatio in MIN_ULTRA_WIDE_RATIO..widestAllowedRatio
    }

    /** Choose the widest verified physical field of view, matching Camera Pro's pair resolver. */
    fun selectWidestUltraWideRatio(mainZoomRatio: Float, candidateZoomRatios: List<Float>): Float? =
        candidateZoomRatios
            .filter { isUltraWideCandidate(mainZoomRatio, it) }
            .minOrNull()

    /**
     * Prefer the primary output resolution when the companion supports it. Otherwise use the
     * highest verified YUV source at the same recording FPS; the two MP4 video tracks may have
     * different sensor/output dimensions while sharing the same timeline.
     */
    fun selectCompanionVideoConfig(
        candidates: List<SupportedVideoConfig>,
        preferredResolution: VideoResolution,
        targetFps: Int,
    ): SupportedVideoConfig? {
        val valid = candidates.filter { config ->
            config.verifiedYuvStream && config.width > 0 && config.height > 0 &&
                config.outputWidth > 0 && config.outputHeight > 0 &&
                config.supportedFps.any { it.value == targetFps }
        }
        return valid.firstOrNull { it.resolution == preferredResolution }
            ?: valid.maxByOrNull { it.width.toLong() * it.height.toLong() }
    }

    private const val MAIN_ONE_X_TOLERANCE = 0.15f
    private const val MIN_LENS_RATIO_SEPARATION = 0.15f
    private const val MIN_ULTRA_WIDE_RATIO = 0.2f
    private const val MAX_ULTRA_WIDE_RATIO = 0.85f
}
