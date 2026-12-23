package com.example.camera

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Parameters available in the live floating Video Edit window.
 * Every adjustment is applied inside the existing GPU [CustomVideoPipeline]
 * so live preview and recorded MP4 output match identically.
 */
enum class VideoEditParam(
    val id: String,
    val min: Float,
    val max: Float,
    val isBipolar: Boolean
) {
    CONTRAST("contrast", -1f, 1f, isBipolar = true),
    SHADOW_CONTRAST("shadow_contrast", -1f, 1f, isBipolar = true),
    TONALITY("tonality", -1f, 1f, isBipolar = true),
    SHADOWS("shadows", -1f, 1f, isBipolar = true),
    SHARPNESS("sharpness", 0f, 1f, isBipolar = false),
    HIGHLIGHTS("highlights", -1f, 1f, isBipolar = true),
    SATURATION("saturation", -1f, 1f, isBipolar = true),
    WARMTH("warmth", -1f, 1f, isBipolar = true)
}

/**
 * Immutable real-time video grading & software sharpness state.
 * All values default to 0f so the GPU shader runs as a zero-cost passthrough.
 */
data class VideoEditParams(
    val contrast: Float = 0f,
    val shadowContrast: Float = 0f,
    val tonality: Float = 0f,
    val shadows: Float = 0f,
    val sharpness: Float = 0f,
    val highlights: Float = 0f,
    val saturation: Float = 0f,
    val warmth: Float = 0f
) {
    val isActive: Boolean
        get() = abs(contrast) > EPSILON ||
            abs(shadowContrast) > EPSILON ||
            abs(tonality) > EPSILON ||
            abs(shadows) > EPSILON ||
            sharpness > EPSILON ||
            abs(highlights) > EPSILON ||
            abs(saturation) > EPSILON ||
            abs(warmth) > EPSILON

    val isNeutral: Boolean
        get() = !isActive

    val adjustedCount: Int
        get() = VideoEditParam.entries.count { abs(valueOf(it)) > EPSILON }

    fun valueOf(param: VideoEditParam): Float = when (param) {
        VideoEditParam.CONTRAST -> contrast
        VideoEditParam.SHADOW_CONTRAST -> shadowContrast
        VideoEditParam.TONALITY -> tonality
        VideoEditParam.SHADOWS -> shadows
        VideoEditParam.SHARPNESS -> sharpness
        VideoEditParam.HIGHLIGHTS -> highlights
        VideoEditParam.SATURATION -> saturation
        VideoEditParam.WARMTH -> warmth
    }

    fun withParam(param: VideoEditParam, value: Float): VideoEditParams {
        val clamped = value.coerceIn(param.min, param.max).let {
            if (abs(it) <= EPSILON) 0f else it
        }
        return when (param) {
            VideoEditParam.CONTRAST -> copy(contrast = clamped)
            VideoEditParam.SHADOW_CONTRAST -> copy(shadowContrast = clamped)
            VideoEditParam.TONALITY -> copy(tonality = clamped)
            VideoEditParam.SHADOWS -> copy(shadows = clamped)
            VideoEditParam.SHARPNESS -> copy(sharpness = clamped)
            VideoEditParam.HIGHLIGHTS -> copy(highlights = clamped)
            VideoEditParam.SATURATION -> copy(saturation = clamped)
            VideoEditParam.WARMTH -> copy(warmth = clamped)
        }
    }

    fun resetParam(param: VideoEditParam): VideoEditParams = withParam(param, 0f)

    fun formatValue(param: VideoEditParam): String {
        val scaled = kotlin.math.round(valueOf(param) * 100f).toInt()
        return when {
            !param.isBipolar -> scaled.toString()
            scaled > 0 -> "+$scaled"
            else -> scaled.toString()
        }
    }

    companion object {
        const val EPSILON = 0.005f

        /**
         * First-run Video Edit preset matching the requested controls:
         * Contrast -30, Shadow Contrast -20, Tonality +50, Shadows +19.
         * Sharpness and the remaining controls stay at zero.
         */
        val DEFAULT = VideoEditParams(
            contrast = -0.30f,
            shadowContrast = -0.20f,
            tonality = 0.50f,
            shadows = 0.19f
        )

        /** Explicit all-zero values for a neutral GPU passthrough. */
        val NEUTRAL = VideoEditParams(
            contrast = 0f,
            shadowContrast = 0f,
            tonality = 0f,
            shadows = 0f,
            sharpness = 0f,
            highlights = 0f,
            saturation = 0f,
            warmth = 0f
        )

        /**
         * Pure reference implementation mirroring GLSL `applyVideoEdit` in
         * `CustomVideoPipeline.kt`. Used by unit tests to verify math behavior.
         */
        fun applyToRgb(
            r: Float,
            g: Float,
            b: Float,
            params: VideoEditParams
        ): FloatArray {
            if (!params.isActive) return floatArrayOf(r, g, b)

            var cr = r.coerceIn(0f, 1f)
            var cg = g.coerceIn(0f, 1f)
            var cb = b.coerceIn(0f, 1f)

            val lum = 0.2126f * cr + 0.7152f * cg + 0.0722f * cb

            // Shadows lift/recovery (no pow(0) risk).
            val invLum = 1f - lum
            val shadowWeight = invLum * invLum * invLum
            val shadowShift = params.shadows * 0.28f * shadowWeight
            cr += shadowShift
            cg += shadowShift
            cb += shadowShift

            // Highlights recovery/boost.
            val highlightWeight = lum * lum * (3f - 2f * lum)
            val highlightShift = params.highlights * 0.28f * highlightWeight
            cr += highlightShift
            cg += highlightShift
            cb += highlightShift

            // Shadow contrast: local contrast pivot at 0.22 inside shadow mask.
            val scMask = smoothstep(0.60f, 0.05f, lum)
            val scScale = 1f + params.shadowContrast * 0.90f * scMask
            cr = (cr - 0.22f) * scScale + 0.22f
            cg = (cg - 0.22f) * scScale + 0.22f
            cb = (cb - 0.22f) * scScale + 0.22f

            // Tonality: smooth quadratic midtone bend around 0.5.
            val toneAmt = params.tonality * 0.22f * 4f
            val cRc = cr.coerceIn(0f, 1f)
            val cGc = cg.coerceIn(0f, 1f)
            val cBc = cb.coerceIn(0f, 1f)
            cr = cRc + toneAmt * cRc * (1f - cRc)
            cg = cGc + toneAmt * cGc * (1f - cGc)
            cb = cBc + toneAmt * cBc * (1f - cBc)

            // Global contrast pivoted around 0.5.
            val contrastScale = 1f + params.contrast * 0.65f
            cr = (cr - 0.5f) * contrastScale + 0.5f
            cg = (cg - 0.5f) * contrastScale + 0.5f
            cb = (cb - 0.5f) * contrastScale + 0.5f

            // Warmth shift (cool <-> warm).
            val w = params.warmth
            cr += w * 0.08f
            cg += w * 0.015f
            cb -= w * 0.08f

            // Saturation around post-grade luminance.
            val finalLum = 0.2126f * cr + 0.7152f * cg + 0.0722f * cb
            val satScale = 1f + params.saturation * 0.85f
            cr = finalLum + (cr - finalLum) * satScale
            cg = finalLum + (cg - finalLum) * satScale
            cb = finalLum + (cb - finalLum) * satScale

            return floatArrayOf(
                cr.coerceIn(0f, 1f),
                cg.coerceIn(0f, 1f),
                cb.coerceIn(0f, 1f)
            )
        }

        /**
         * Software unsharp-mask luma delta matching the 4-tap cardinal kernel
         * used inside `CustomVideoPipeline.kt`.
         */
        fun computeSharpnessDelta(
            centerLuma: Float,
            northLuma: Float,
            southLuma: Float,
            eastLuma: Float,
            westLuma: Float,
            sharpness: Float
        ): Float {
            if (sharpness <= EPSILON) return 0f
            val avg = (northLuma + southLuma + eastLuma + westLuma) * 0.25f
            val detail = (centerLuma - avg).coerceIn(-0.22f, 0.22f)
            return detail * sharpness.coerceIn(0f, 1f) * 1.8f
        }

        private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
            val denom = edge1 - edge0
            val t = if (denom == 0f) 0f else ((x - edge0) / denom).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }
    }
}
