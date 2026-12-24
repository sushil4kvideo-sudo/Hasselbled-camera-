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
    NOISE_REDUCTION("noise_reduction", 0f, 1f, isBipolar = false),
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
    val noiseReduction: Float = 0f,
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
            noiseReduction > EPSILON ||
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
        VideoEditParam.NOISE_REDUCTION -> noiseReduction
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
            VideoEditParam.NOISE_REDUCTION -> copy(noiseReduction = clamped)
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

        /** First-run and reset defaults are a completely neutral GPU passthrough. */
        val DEFAULT = VideoEditParams()

        /** Alias retained for pipeline call sites that explicitly request neutral values. */
        val NEUTRAL = DEFAULT

        /**
         * Pure reference implementation mirroring GLSL `applyVideoEdit` in
         * `CustomVideoPipeline.kt`. Used by unit tests to verify math behavior.
         */
        /**
         * Pure reference for the four-neighbour luma unsharp mask used by both
         * GPU video-edit shader passes in CustomVideoPipeline.kt.
         *
         * Keep the detail clamp and gain in the same order as GLSL:
         * clamp(center - neighbourAverage, -0.22, 0.22) * sharpness * 1.8.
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
            val neighbourAverage =
                (northLuma + southLuma + eastLuma + westLuma) * 0.25f
            val detail = (centerLuma - neighbourAverage).coerceIn(-0.22f, 0.22f)
            return detail * sharpness.coerceIn(0f, 1f) * 1.8f
        }

        /**
         * Pure Kotlin reference mirroring the upgraded anti-halo, noise-gated adaptive
         * unsharp mask executed in both GPU shaders of `CustomVideoPipeline.kt`.
         *
         * Properties:
         * - Suppresses micro-jitter/sensor grain below a soft coring threshold.
         * - Clamps sharpened luma to the local neighborhood `[minN - margin, maxN + margin]`
         *   so strong edges stay crisp without white/black ringing halos.
         * - Produces a clearly measurable progression from 0.0 -> 0.5 -> 1.0.
         */
        fun computeAntiHaloSharpenedLuma(
            centerLuma: Float,
            neighbors: FloatArray,
            sharpness: Float,
            noiseReduction: Float = 0f
        ): Float {
            val s = sharpness.coerceIn(0f, 1f)
            if (s <= EPSILON || neighbors.isEmpty()) return centerLuma.coerceIn(0f, 1f)
            var sum = 0f
            var minN = centerLuma
            var maxN = centerLuma
            for (n in neighbors) {
                sum += n
                if (n < minN) minN = n
                if (n > maxN) maxN = n
            }
            val avg = sum / neighbors.size.toFloat()
            val rawDetail = centerLuma - avg
            // Soft coring gate suppresses faint noise amplification in flat regions;
            // eased down when upstream noise reduction has already cleaned the luma plane.
            val coring = (0.008f * (1f - 0.55f * noiseReduction.coerceIn(0f, 1f)))
            val absD = abs(rawDetail)
            val gate = smoothstep(coring * 0.4f, coring * 2.2f, absD)
            val gain = s * 3.0f
            val sharpened = centerLuma + rawDetail * gate * gain
            // Tight anti-halo overshoot/undershoot clamp relative to local neighborhood contrast.
            val haloMargin = 0.035f + s * 0.065f
            val lowBound = max(0f, minN - haloMargin)
            val highBound = min(1f, maxN + haloMargin)
            return sharpened.coerceIn(lowBound, highBound).coerceIn(0f, 1f)
        }

        /**
         * Pure Kotlin reference mirroring the edge-preserving bilateral luminance filter
         * executed in both GPU shaders of `CustomVideoPipeline.kt`.
         */
        fun computeBilateralDenoisedLuma(
            centerLuma: Float,
            neighbors: FloatArray,
            noiseReduction: Float,
            weights: FloatArray? = null
        ): Float {
            val nr = noiseReduction.coerceIn(0f, 1f)
            if (nr <= EPSILON || neighbors.isEmpty()) return centerLuma.coerceIn(0f, 1f)
            val sigma = 0.022f + nr * 0.135f
            val negInvTwoSigma2 = -0.5f / (sigma * sigma)
            val strength = (0.18f + nr * 0.82f).coerceIn(0f, 1f)
            var sum = centerLuma
            var wSum = 1f
            for (i in neighbors.indices) {
                val n = neighbors[i]
                val spatialW = weights?.getOrNull(i) ?: 1f
                val diff = n - centerLuma
                val rangeW = kotlin.math.exp(diff * diff * negInvTwoSigma2)
                val w = spatialW * rangeW
                sum += n * w
                wSum += w
            }
            val filtered = sum / wSum
            return mix(centerLuma, filtered, strength).coerceIn(0f, 1f)
        }

        /**
         * Pure Kotlin reference mirroring the joint-bilateral chroma denoising filter:
         * weights each neighbor UV by BOTH its luminance similarity and chroma similarity
         * so color speckle vanishes without bleeding across edges.
         */
        fun computeJointBilateralChroma(
            centerLuma: Float,
            centerU: Float,
            centerV: Float,
            neighborLuma: FloatArray,
            neighborU: FloatArray,
            neighborV: FloatArray,
            noiseReduction: Float
        ): Pair<Float, Float> {
            val nr = noiseReduction.coerceIn(0f, 1f)
            if (nr <= EPSILON || neighborLuma.isEmpty()) return centerU to centerV
            val sigmaL = 0.028f + nr * 0.11f
            val sigmaC = 0.032f + nr * 0.14f
            val negInv2L = -0.5f / (sigmaL * sigmaL)
            val negInv2C = -0.5f / (sigmaC * sigmaC)
            val strength = (0.28f + nr * 0.72f).coerceIn(0f, 1f)
            var sumU = centerU
            var sumV = centerV
            var wSum = 1f
            for (i in neighborLuma.indices) {
                val dL = neighborLuma[i] - centerLuma
                val dU = neighborU[i] - centerU
                val dV = neighborV[i] - centerV
                val w = kotlin.math.exp(dL * dL * negInv2L + (dU * dU + dV * dV) * negInv2C)
                sumU += neighborU[i] * w
                sumV += neighborV[i] * w
                wSum += w
            }
            return mix(centerU, sumU / wSum, strength) to mix(centerV, sumV / wSum, strength)
        }

        /**
         * Strictly monotonic perceptual HDR highlight shoulder curve.
         * - Shadows & midtones (`luma <= 0.50`) remain bit-exact untouched (zero global flattening!).
         * - Negative values pull bright regions down strongly (up to ~2+ stops linear pullback at `-1.0`)
         *   while keeping `f(1.0) > f(0.95) > ... > f(0.50)` with zero inversion halos.
         */
        fun computeHighlightCurveLuma(luma: Float, highlights: Float): Float {
            val l = luma.coerceIn(0f, 1f)
            val h = highlights.coerceIn(-1f, 1f)
            if (abs(h) <= 0.001f || l <= 0.50f) return l
            val u = ((l - 0.50f) / 0.50f).coerceIn(0f, 1f)
            return if (h < 0f) {
                val pull = -h
                // At pull = 1.0, 1.00 -> 0.58 display (~0.30 linear, deep crisp recovery)
                // while preserving strictly positive slope across the entire range.
                val maxOut = 1.0f - 0.42f * pull
                val shape = u * (0.34f + 0.66f * u)
                val target = 0.50f + (maxOut - 0.50f) * shape
                // Linear blend for small adjustments; smooth progressive pull toward target.
                mix(l, target, pull).coerceIn(0.50f, 1f)
            } else {
                val boost = h
                val lifted = l + 0.28f * boost * u * (2.0f - u)
                lifted.coerceIn(0f, 1f)
            }
        }

        fun applyToRgb(
            r: Float,
            g: Float,
            b: Float,
            params: VideoEditParams,
            localLumaAvg: Float = -1f
        ): FloatArray {
            if (!params.isActive) return floatArrayOf(r, g, b)

            var cr = r.coerceIn(0f, 1f)
            var cg = g.coerceIn(0f, 1f)
            var cb = b.coerceIn(0f, 1f)

            val sourceLuma = luma(cr, cg, cb).coerceIn(0f, 1f)
            val shadowMask = 1f - smoothstep(0f, 0.5f, sourceLuma)
            val hasLocal = localLumaAvg >= 0f

            // 1. Midtone-preserving HDR highlight recovery (zero flattening below 0.50).
            if (abs(params.highlights) > EPSILON && sourceLuma > 0.50f) {
                val h = params.highlights.coerceIn(-1f, 1f)
                val baseCurveLuma = computeHighlightCurveLuma(sourceLuma, h)
                var targetLuma = baseCurveLuma
                if (h < 0f) {
                    val pull = -h
                    val hiMask = smoothstep(0.50f, 0.90f, sourceLuma)
                    if (hasLocal) {
                        val safeLocal = localLumaAvg.coerceIn(0f, 1f)
                        val broadHi = smoothstep(0.58f, 0.98f, safeLocal)
                        // Broad bright-area dimming simulates wide HDR roll-off without touching midtones.
                        val broadDim = broadHi * hiMask * pull * 0.22f
                        // Local micro-contrast restoration brings out clouds, lamps & bright textures cleanly.
                        val rawDetail = (sourceLuma - safeLocal).coerceIn(-0.22f, 0.22f)
                        val detailBoost = rawDetail * hiMask * pull * 2.0f
                        targetLuma = (targetLuma - broadDim + detailBoost).coerceIn(0.08f, 1f)
                    }
                    // Preserve highlight chroma smoothly so skies/sunsets stay rich instead of grey.
                    val lumScaled = setLumaPreservingChroma(cr, cg, cb, targetLuma)
                    val ratioProtect = mix(1f, 1.12f, hiMask * pull * 0.65f)
                    val outL = luma(lumScaled[0], lumScaled[1], lumScaled[2])
                    cr = (outL + (lumScaled[0] - outL) * ratioProtect).coerceAtLeast(0f)
                    cg = (outL + (lumScaled[1] - outL) * ratioProtect).coerceAtLeast(0f)
                    cb = (outL + (lumScaled[2] - outL) * ratioProtect).coerceAtLeast(0f)
                } else {
                    val lumScaled = setLumaPreservingChroma(cr, cg, cb, targetLuma)
                    cr = lumScaled[0]
                    cg = lumScaled[1]
                    cb = lumScaled[2]
                }
            }

            // 2. Shadow lift/depth (unchanged Camera Pro mask behavior).
            if (abs(params.shadows) > EPSILON) {
                val amount = params.shadows.coerceIn(-1f, 1f)
                val (targetR, targetG, targetB) = if (amount > 0f) {
                    Triple(
                        mix(cr, sourceLuma, amount * 0.2f) + cr * amount * 0.5f,
                        mix(cg, sourceLuma, amount * 0.2f) + cg * amount * 0.5f,
                        mix(cb, sourceLuma, amount * 0.2f) + cb * amount * 0.5f
                    )
                } else {
                    val factor = 1f + amount * 0.5f
                    Triple(cr * factor, cg * factor, cb * factor)
                }
                cr = mix(cr, targetR, shadowMask)
                cg = mix(cg, targetG, shadowMask)
                cb = mix(cb, targetB, shadowMask)
            }

            // 3. Global S-curve contrast (per RGB channel).
            val slope = (1f + params.contrast * 0.5f).coerceIn(0.5f, 1.5f)
            cr = applyContrastSCurve(cr, slope)
            cg = applyContrastSCurve(cg, slope)
            cb = applyContrastSCurve(cb, slope)

            // 4. Shadow contrast strictly masked to shadows [0.0, 0.50].
            // - Negative shadowContrast uses the EXACT SAME per-channel S-curve as normal Contrast
            //   (prevents 2x-3.4x chroma-ratio explosion / neon oversaturation!), adds deep-shadow
            //   chroma-noise damping, and restores noise-gated local texture when localLumaAvg is available.
            // - Positive shadowContrast keeps luminance-preserving chroma scaling.
            var toneLuma = luma(cr, cg, cb).coerceIn(0f, 1f)
            if (abs(params.shadowContrast) > EPSILON) {
                val shadowContrastMask = 1f - smoothstep(0.20f, 0.50f, toneLuma)
                if (shadowContrastMask > 0.0001f) {
                    val shadowSlope = (1f + params.shadowContrast * 0.5f).coerceIn(0.5f, 1.5f)
                    if (params.shadowContrast < 0f) {
                        val origToneLuma = toneLuma
                        val curvedR = applyContrastSCurve(cr, shadowSlope)
                        val curvedG = applyContrastSCurve(cg, shadowSlope)
                        val curvedB = applyContrastSCurve(cb, shadowSlope)
                        cr = mix(cr, curvedR, shadowContrastMask)
                        cg = mix(cg, curvedG, shadowContrastMask)
                        cb = mix(cb, curvedB, shadowContrastMask)

                        // Deep-shadow chroma-noise guard (zero effect on neutral grey; eliminates colored grain).
                        val negAmt = (-params.shadowContrast).coerceIn(0f, 1f)
                        val afterLuma = luma(cr, cg, cb).coerceIn(0f, 1f)
                        val chromaNoiseMask = (1f - smoothstep(0.02f, 0.22f, origToneLuma)) *
                            shadowContrastMask * negAmt * 0.58f
                        cr = mix(cr, afterLuma, chromaNoiseMask)
                        cg = mix(cg, afterLuma, chromaNoiseMask)
                        cb = mix(cb, afterLuma, chromaNoiseMask)

                        // Noise-gated local texture preservation (keeps real shadow detail crisp without grain).
                        if (hasLocal) {
                            val safeLocal = localLumaAvg.coerceIn(0f, 1f)
                            val rawDetail = (sourceLuma - safeLocal).coerceIn(-0.15f, 0.15f)
                            val floorGate = smoothstep(0.035f, 0.14f, origToneLuma)
                            val coring = smoothstep(0.008f, 0.035f, abs(rawDetail))
                            val texBoost = rawDetail * coring * floorGate * shadowContrastMask * negAmt * 0.95f
                            cr = (cr + texBoost).coerceIn(0f, 1f)
                            cg = (cg + texBoost).coerceIn(0f, 1f)
                            cb = (cb + texBoost).coerceIn(0f, 1f)
                        }
                    } else {
                        val contrastedShadow = applyContrastSCurve(toneLuma, shadowSlope)
                        val adjustedLuma = mix(toneLuma, contrastedShadow, shadowContrastMask)
                        val adjusted = setLumaPreservingChroma(cr, cg, cb, adjustedLuma)
                        cr = adjusted[0]
                        cg = adjusted[1]
                        cb = adjusted[2]
                    }
                    toneLuma = luma(cr, cg, cb).coerceIn(0f, 1f)
                }
            }

            // 5. Tonality (midtone bend, chroma-preserving).
            if (abs(params.tonality) > EPSILON) {
                val toneAmount = params.tonality * 0.22f * 4f
                val adjustedLuma = (
                    toneLuma + toneAmount * toneLuma * (1f - toneLuma)
                    ).coerceIn(0f, 1f)
                val adjusted = setLumaPreservingChroma(cr, cg, cb, adjustedLuma)
                cr = adjusted[0]
                cg = adjusted[1]
                cb = adjusted[2]
            }

            // 6. Warmth & saturation.
            cr += params.warmth * 0.1f
            cb -= params.warmth * 0.1f

            val finalLuma = luma(cr, cg, cb)
            val saturationScale = 1f + params.saturation * 0.85f
            cr = finalLuma + (cr - finalLuma) * saturationScale
            cg = finalLuma + (cg - finalLuma) * saturationScale
            cb = finalLuma + (cb - finalLuma) * saturationScale

            return floatArrayOf(
                cr.coerceIn(0f, 1f),
                cg.coerceIn(0f, 1f),
                cb.coerceIn(0f, 1f)
            )
        }

        private fun luma(r: Float, g: Float, b: Float): Float =
            0.2126f * r + 0.7152f * g + 0.0722f * b

        private fun mix(start: Float, end: Float, amount: Float): Float =
            start + (end - start) * amount

        private fun applyContrastSCurve(value: Float, slope: Float): Float {
            val bounded = value.coerceIn(0f, 1f)
            val centered = bounded * 2f - 1f
            val slopeSquared = slope * slope
            val curved = 0.5f + 0.5f * slope * centered /
                kotlin.math.sqrt(1f + (slopeSquared - 1f) * centered * centered)
            return curved + (value - bounded) / slopeSquared
        }

        private fun setLumaPreservingChroma(
            r: Float,
            g: Float,
            b: Float,
            targetLuma: Float
        ): FloatArray {
            val safeR = max(r, 0f)
            val safeG = max(g, 0f)
            val safeB = max(b, 0f)
            val sourceLuma = luma(safeR, safeG, safeB)
            val target = max(targetLuma, 0f)
            if (sourceLuma <= 0.0001f) {
                return floatArrayOf(target, target, target)
            }
            val scale = target / sourceLuma
            return floatArrayOf(safeR * scale, safeG * scale, safeB * scale)
        }

        private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
            val denom = edge1 - edge0
            val t = if (denom == 0f) 0f else ((x - edge0) / denom).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }
    }
}
