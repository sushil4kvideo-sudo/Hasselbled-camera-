package com.example.camera

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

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
    SHARPNESS("sharpness", -1f, 1f, isBipolar = true),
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
            abs(sharpness) > EPSILON ||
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
        val NEUTRAL = VideoEditParams()

        /**
         * Pure reference implementation mirroring GLSL `applyVideoEdit` in
         * `CustomVideoPipeline.kt`. Used by unit tests to verify math behavior.
         */
        /**
         * Display-referred video grading reference. This mirrors the shared GLSL helper in
         * CustomVideoPipeline.kt while keeping the existing YUV/GL render path unchanged.
         */
        fun applyToRgb(
            r: Float,
            g: Float,
            b: Float,
            params: VideoEditParams
        ): FloatArray {
            if (!params.isActive) return floatArrayOf(r, g, b)

            var cr = r
            var cg = g
            var cb = b
            var lum = luma(cr, cg, cb)

            // Camera Pro preview highlight/shadow masks. Use an ascending smoothstep range
            // for shadows rather than undefined reversed-edge GLSL smoothstep.
            val highlights = params.highlights.coerceIn(-1f, 1f)
            if (abs(highlights) > EPSILON) {
                val highlightMask = smoothstep(0.5f, 1f, lum)
                val factor = 1f + highlights * (if (highlights > 0f) 0.7f else 0.3f)
                cr = mix(cr, cr * factor, highlightMask)
                cg = mix(cg, cg * factor, highlightMask)
                cb = mix(cb, cb * factor, highlightMask)
            }

            val shadows = params.shadows.coerceIn(-1f, 1f)
            if (abs(shadows) > EPSILON) {
                lum = luma(cr, cg, cb)
                val shadowMask = 1f - smoothstep(0f, 0.5f, lum)
                val (targetR, targetG, targetB) = if (shadows > 0f) {
                    val blendToGray = shadows * 0.2f
                    val lift = shadows * 0.5f
                    Triple(
                        mix(cr, lum, blendToGray) + cr * lift,
                        mix(cg, lum, blendToGray) + cg * lift,
                        mix(cb, lum, blendToGray) + cb * lift
                    )
                } else {
                    val scale = 1f + shadows * 0.5f
                    Triple(cr * scale, cg * scale, cb * scale)
                }
                cr = mix(cr, targetR, shadowMask)
                cg = mix(cg, targetG, shadowMask)
                cb = mix(cb, targetB, shadowMask)
            }

            // Camera Pro's endpoint-preserving S-curve. The UI's -100..+100 control maps
            // to Camera Pro's 0.5..1.5 contrast slope.
            val slope = (1f + params.contrast.coerceIn(-1f, 1f) * 0.5f).coerceIn(0.5f, 1.5f)
            cr = applyContrastComponent(cr, slope)
            cg = applyContrastComponent(cg, slope)
            cb = applyContrastComponent(cb, slope)

            // Camera Pro BasicTone endpoint behavior: apply a luminance power curve while
            // scaling RGB together, preserving chromaticity. Positive = high key, negative = low key.
            val toneStrength = abs(params.tonality).coerceIn(0f, 1f)
            if (toneStrength > EPSILON) {
                val toneR = cr.coerceIn(0f, 1f)
                val toneG = cg.coerceIn(0f, 1f)
                val toneB = cb.coerceIn(0f, 1f)
                val toneLuma = luma(toneR, toneG, toneB).coerceIn(0f, 1f)
                if (toneLuma > 0.00001f) {
                    val exponent = if (params.tonality > 0f) 0.82f else 1.22f
                    val adjustedLuma = toneLuma.pow(exponent)
                    val gain = adjustedLuma / toneLuma
                    val endR = (toneR * gain).coerceIn(0f, 1f)
                    val endG = (toneG * gain).coerceIn(0f, 1f)
                    val endB = (toneB * gain).coerceIn(0f, 1f)
                    cr = mix(cr, endR, toneStrength)
                    cg = mix(cg, endG, toneStrength)
                    cb = mix(cb, endB, toneStrength)
                }
            }

            // Camera Pro shadow contrast: operate on a restrained shadow mask and change
            // luminance only, keeping RGB ratios intact instead of scaling each channel around gray.
            val shadowContrast = params.shadowContrast.coerceIn(-1f, 1f)
            if (abs(shadowContrast) > EPSILON) {
                lum = luma(max(cr, 0f), max(cg, 0f), max(cb, 0f)).coerceIn(0f, 1f)
                val mask = (1f - smoothstep(0.10f, 0.58f, lum)) *
                    smoothstep(0.005f, 0.055f, lum)
                val contrasted = (0.20f + (lum - 0.20f) * (1f + shadowContrast * 0.90f))
                    .coerceIn(0f, 1f)
                val targetLuma = mix(lum, contrasted, mask)
                val scaled = setLumaPreservingChroma(cr, cg, cb, targetLuma)
                cr = scaled[0]
                cg = scaled[1]
                cb = scaled[2]
            }

            // Camera Pro temperature control changes red/blue only.
            cr += params.warmth.coerceIn(-1f, 1f) * 0.1f
            cb -= params.warmth.coerceIn(-1f, 1f) * 0.1f

            // Camera Pro uses an actual 0..2 saturation multiplier; map the bipolar UI to it.
            val finalLum = luma(cr, cg, cb)
            val saturationScale = (1f + params.saturation.coerceIn(-1f, 1f)).coerceIn(0f, 2f)
            cr = finalLum + (cr - finalLum) * saturationScale
            cg = finalLum + (cg - finalLum) * saturationScale
            cb = finalLum + (cb - finalLum) * saturationScale

            return floatArrayOf(
                cr.coerceIn(0f, 1f),
                cg.coerceIn(0f, 1f),
                cb.coerceIn(0f, 1f)
            )
        }

        /**
         * 4-tap luminance unsharp-mask delta with Camera Pro's noise threshold and strength scale.
         */
        fun computeSharpnessDelta(
            centerLuma: Float,
            northLuma: Float,
            southLuma: Float,
            eastLuma: Float,
            westLuma: Float,
            sharpness: Float
        ): Float {
            if (abs(sharpness) <= EPSILON) return 0f
            val avg = (northLuma + southLuma + eastLuma + westLuma) * 0.25f
            val detail = (centerLuma - avg).coerceIn(-0.22f, 0.22f)
            val thresholded = kotlin.math.sign(detail) * max(abs(detail) - SHARPNESS_THRESHOLD, 0f)
            val strength = if (sharpness > 0f) sharpness.coerceIn(0f, 1f) * 2f else sharpness.coerceIn(-1f, 0f)
            return thresholded * strength
        }

        private fun applyContrastComponent(value: Float, slope: Float): Float {
            if (abs(slope - 1f) < 0.0001f) return value
            val bounded = value.coerceIn(0f, 1f)
            val centered = bounded * 2f - 1f
            val slopeSquared = slope * slope
            val curved = 0.5f + 0.5f * slope * centered /
                sqrt(1f + (slopeSquared - 1f) * centered * centered)
            return curved + (value - bounded) / slopeSquared
        }

        private fun setLumaPreservingChroma(r: Float, g: Float, b: Float, targetLuma: Float): FloatArray {
            val sourceLuma = luma(max(r, 0f), max(g, 0f), max(b, 0f))
            if (sourceLuma <= 0.0001f) return floatArrayOf(max(targetLuma, 0f), max(targetLuma, 0f), max(targetLuma, 0f))
            val scale = max(targetLuma, 0f) / sourceLuma
            return floatArrayOf(max(r, 0f) * scale, max(g, 0f) * scale, max(b, 0f) * scale)
        }

        private fun luma(r: Float, g: Float, b: Float): Float =
            0.2126f * r + 0.7152f * g + 0.0722f * b

        private fun mix(a: Float, b: Float, amount: Float): Float =
            a + (b - a) * amount

        private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
            val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        private const val SHARPNESS_THRESHOLD = 0.005f
    }
}
