package com.example.camera

/**
 * Pure Kotlin, unit-testable mapping from user-facing integer quality levels
 * (0 = Off, 1 = Low, 2 = Standard, 3 = High, 4 = Maximum) to physically motivated
 * YUV-space denoising and halo-clamped sharpening parameters used identically in
 * both preview and recording GLSL shaders.
 */
data class VideoImageQualityParams(
    val noiseReductionLevel: Int,
    val sharpnessLevel: Int,
    val lumaDenoiseStrength: Float,
    val lumaRangeSigma: Float,
    val lumaRadiusPx: Float,
    val chromaDenoiseStrength: Float,
    val chromaRangeSigma: Float,
    val sharpenAmount: Float,
    val sharpenCoring: Float,
    val sharpenClamp: Float
)

object VideoImageQualityCurves {
    val LEVEL_LABELS = listOf("Off", "Low", "Standard", "High", "Maximum")

    fun resolve(noiseReductionLevel: Int, sharpnessLevel: Int): VideoImageQualityParams {
        val nr = noiseReductionLevel.coerceIn(0, 4)
        val sh = sharpnessLevel.coerceIn(0, 4)

        val lumaStrength = when (nr) {
            0 -> 0.00f
            1 -> 0.35f
            2 -> 0.62f
            3 -> 0.84f
            else -> 1.00f
        }
        val lumaSigma = when (nr) {
            0 -> 0.001f
            1 -> 0.042f
            2 -> 0.064f
            3 -> 0.088f
            else -> 0.118f
        }
        val lumaRadius = when (nr) {
            0 -> 1.00f
            1 -> 1.25f
            2 -> 1.65f
            3 -> 2.15f
            else -> 2.70f
        }
        // Color blotches in 4:2:0 YUV are wider than luma grain; smoothing chroma more
        // strongly eliminates color noise while keeping luminance texture natural and non-waxy.
        val chromaStrength = when (nr) {
            0 -> 0.00f
            1 -> 0.45f
            2 -> 0.72f
            3 -> 0.90f
            else -> 1.00f
        }
        val chromaSigma = when (nr) {
            0 -> 0.001f
            1 -> 0.048f
            2 -> 0.075f
            3 -> 0.105f
            else -> 0.140f
        }

        // Unsharp mask on denoised luma with neighborhood min/max overshoot clamping
        // and noise-floor coring to prevent halos, ringing, and noise amplification.
        val sharpenAmount = when (sh) {
            0 -> 0.00f
            1 -> 0.38f
            2 -> 0.72f
            3 -> 1.08f
            else -> 1.42f
        }
        val sharpenCoring = when (sh) {
            0 -> 0.022f
            1 -> 0.016f
            2 -> 0.012f
            3 -> 0.009f
            else -> 0.007f
        }
        val sharpenClamp = when (sh) {
            0 -> 0.00f
            1 -> 0.048f
            2 -> 0.078f
            3 -> 0.108f
            else -> 0.138f
        }

        return VideoImageQualityParams(
            noiseReductionLevel = nr,
            sharpnessLevel = sh,
            lumaDenoiseStrength = lumaStrength,
            lumaRangeSigma = lumaSigma,
            lumaRadiusPx = lumaRadius,
            chromaDenoiseStrength = chromaStrength,
            chromaRangeSigma = chromaSigma,
            sharpenAmount = sharpenAmount,
            sharpenCoring = sharpenCoring,
            sharpenClamp = sharpenClamp
        )
    }

    /**
     * Scales spatial denoising and sharpening parameters relative to a 1080p (1920 px long-edge)
     * baseline so 4K UHD (3840x2160) and 8 MP 4:3 (3264x2448) frames receive comparable perceptual
     * noise reduction and detail preservation without turning flat grain into waxy smoothing.
     *
     * At <= 1920 px long edge this returns the exact output of [resolve].
     */
    fun resolveForFrame(
        noiseReductionLevel: Int,
        sharpnessLevel: Int,
        frameWidth: Int,
        frameHeight: Int
    ): VideoImageQualityParams {
        val base = resolve(noiseReductionLevel, sharpnessLevel)
        val longEdge = maxOf(frameWidth, frameHeight).coerceAtLeast(1)
        val resScale = (longEdge / 1920f).coerceIn(1.0f, 2.0f)
        if (resScale <= 1.001f) return base

        val k = resScale - 1.0f // 0.0 at 1080p, 0.70 at 3264x2448, 1.0 at 4K (3840x2160)
        val nrEnabled = base.noiseReductionLevel > 0
        val shEnabled = base.sharpnessLevel > 0

        return base.copy(
            lumaDenoiseStrength = if (nrEnabled) {
                (base.lumaDenoiseStrength * (1f + k * 0.12f)).coerceAtMost(1.0f)
            } else 0f,
            lumaRangeSigma = if (nrEnabled) {
                base.lumaRangeSigma * (1f + k * 0.18f)
            } else base.lumaRangeSigma,
            lumaRadiusPx = if (nrEnabled) {
                base.lumaRadiusPx * (1f + k * 0.85f)
            } else base.lumaRadiusPx,
            chromaDenoiseStrength = if (nrEnabled) {
                (base.chromaDenoiseStrength * (1f + k * 0.10f)).coerceAtMost(1.0f)
            } else 0f,
            chromaRangeSigma = if (nrEnabled) {
                base.chromaRangeSigma * (1f + k * 0.22f)
            } else base.chromaRangeSigma,
            sharpenAmount = if (shEnabled) {
                base.sharpenAmount * (1f + k * 0.08f)
            } else 0f,
            sharpenCoring = if (shEnabled) {
                base.sharpenCoring * (1f + k * 0.25f)
            } else base.sharpenCoring
        )
    }

    /**
     * Pure CPU reference evaluation of halo-clamped unsharp masking on a single luma sample.
     * Matches the GLSL shader math so unit tests can verify overshoot bounds and monotonicity.
     */
    fun applyHaloClampedSharpen(
        centerLuma: Float,
        blurLuma: Float,
        localMin: Float,
        localMax: Float,
        params: VideoImageQualityParams
    ): Float {
        if (params.sharpenAmount <= 0f) return centerLuma.coerceIn(0f, 1f)
        val detail = centerLuma - blurLuma
        val absDetail = kotlin.math.abs(detail)
        val low = params.sharpenCoring
        val high = params.sharpenCoring * 2.5f
        val t = ((absDetail - low) / (high - low).coerceAtLeast(1e-4f)).coerceIn(0f, 1f)
        val gate = t * t * (3f - 2f * t) // smoothstep
        val delta = (detail * params.sharpenAmount * gate).coerceIn(-params.sharpenClamp, params.sharpenClamp)
        val lowBound = (localMin - params.sharpenClamp * 0.45f).coerceAtLeast(0f)
        val highBound = (localMax + params.sharpenClamp * 0.45f).coerceAtMost(1f)
        return (centerLuma + delta).coerceIn(lowBound, highBound).coerceIn(0f, 1f)
    }
}
