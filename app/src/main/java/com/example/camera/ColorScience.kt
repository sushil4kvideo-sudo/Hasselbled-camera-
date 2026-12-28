package com.example.camera

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Pure, JVM-testable colour science foundation shared mathematically with the GLSL ES 1.00
 * preview and video recording pipelines.
 *
 * Design principles:
 * - ITU-R BT.709-6 / BT.601-7 / BT.2020-2 NCL exact matrix coefficients.
 * - Zero artificial red/orange saturation boost; strictly neutral white/grey axis.
 * - Hue-preserving soft gamut compression: exact identity for in-gamut `[0, 1]` pixels,
 *   smooth constant-hue roll-off for out-of-gamut / super-white values so red, reddish-orange,
 *   orange, and yellow never collapse or twist toward pink/yellow/orange when clipped.
 * - Linear-light gain/white-balance trim so multiplicative gains preserve perceptual hue angle.
 * - Physically grounded linear-light Kelvin -> RGGB white balance estimation for manual WB.
 */
object ColorScience {

    const val MATRIX_BT709 = 0
    const val MATRIX_BT601 = 1
    const val MATRIX_BT2020 = 2

    const val RANGE_FULL = 0
    const val RANGE_LIMITED = 1

    // ITU-R BT.709-6 / sRGB luminance weights
    const val LUMA_709_R = 0.2126f
    const val LUMA_709_G = 0.7152f
    const val LUMA_709_B = 0.0722f

    // ITU-R BT.2020-2 NCL luminance weights
    const val LUMA_2020_R = 0.2627f
    const val LUMA_2020_G = 0.6780f
    const val LUMA_2020_B = 0.0593f

    /** Resolved YUV decoding descriptor parsed from Android `DataSpace`. */
    data class YuvColorDescriptor(
        val matrixMode: Int,
        val rangeLimited: Int,
        val label: String
    )

    fun matrixLabel(mode: Int): String = when (mode) {
        MATRIX_BT601 -> "BT.601"
        MATRIX_BT2020 -> "BT.2020"
        else -> "BT.709"
    }

    /**
     * Exact ITU-R BT.709 OETF inverse (non-linear Rec.709 -> scene-referred linear light).
     */
    fun rec709ToLinear(c: Float): Float {
        val x = c.coerceIn(0f, 1f)
        return if (x < 0.081f) x / 4.5f else ((x + 0.099f) / 1.099f).pow(1f / 0.45f)
    }

    /**
     * Exact ITU-R BT.709 OETF (scene-referred linear light -> non-linear Rec.709).
     */
    fun linearToRec709(c: Float): Float {
        val x = c.coerceAtLeast(0f)
        return if (x < 0.018f) (4.5f * x).coerceIn(0f, 1f) else (1.099f * x.pow(0.45f) - 0.099f).coerceIn(0f, 1f)
    }

    /**
     * Exact IEC 61966-2-1 sRGB EOTF (display-encoded sRGB -> display-referred linear light).
     */
    fun srgbToLinear(c: Float): Float {
        val x = c.coerceIn(0f, 1f)
        return if (x <= 0.04045f) x / 12.92f else ((x + 0.055f) / 1.055f).pow(2.4f)
    }

    /**
     * Exact IEC 61966-2-1 sRGB OETF (display-referred linear light -> display-encoded sRGB).
     */
    fun linearToSrgb(c: Float): Float {
        val x = c.coerceAtLeast(0f)
        return if (x <= 0.0031308f) (12.92f * x).coerceIn(0f, 1f) else (1.055f * x.pow(1f / 2.4f) - 0.055f).coerceIn(0f, 1f)
    }

    /**
     * Exact ITU-R BT.2087 linear Rec.709 -> linear BT.2020 gamut conversion.
     */
    fun linearRec709ToBt2020(r: Float, g: Float, b: Float): FloatArray = floatArrayOf(
        0.6274040f * r + 0.3292820f * g + 0.0433136f * b,
        0.0690970f * r + 0.9195400f * g + 0.0113612f * b,
        0.0163916f * r + 0.0880132f * g + 0.8955950f * b
    )

    /**
     * Exact ITU-R BT.2087 linear BT.2020 -> linear Rec.709 gamut conversion.
     */
    fun linearBt2020ToRec709(r: Float, g: Float, b: Float): FloatArray = floatArrayOf(
        1.6604910f * r - 0.5876411f * g - 0.0728499f * b,
        -0.1245505f * r + 1.1328999f * g - 0.0083494f * b,
        -0.0181508f * r - 0.1005789f * g + 1.1187297f * b
    )

    /**
     * Converts non-linear Rec.709 RGB directly into non-linear BT.2020 RGB for standard SDR
     * 10-bit BT.2020 containers when no Log curve is active.
     */
    fun rec709ToBt2020Sdr(r: Float, g: Float, b: Float): FloatArray {
        val lin = linearRec709ToBt2020(rec709ToLinear(r), rec709ToLinear(g), rec709ToLinear(b))
        return floatArrayOf(
            linearToRec709(lin[0].coerceAtLeast(0f)),
            linearToRec709(lin[1].coerceAtLeast(0f)),
            linearToRec709(lin[2].coerceAtLeast(0f))
        )
    }

    /**
     * Encodes RGB `[0, 1]` to normalized YUV (`Y in [0,1]`, `U,V in [-0.5, 0.5]`) using the
     * exact matrix and range requested. Useful for scientific round-trip verification.
     */
    fun rgbToYuv(
        r: Float,
        g: Float,
        b: Float,
        matrixMode: Int = MATRIX_BT709,
        rangeLimited: Boolean = true
    ): FloatArray {
        val cr = r.coerceIn(0f, 1f)
        val cg = g.coerceIn(0f, 1f)
        val cb = b.coerceIn(0f, 1f)
        val kr: Float
        val kb: Float
        when (matrixMode) {
            MATRIX_BT601 -> { kr = 0.299f; kb = 0.114f }
            MATRIX_BT2020 -> { kr = LUMA_2020_R; kb = LUMA_2020_B }
            else -> { kr = LUMA_709_R; kb = LUMA_709_B }
        }
        val kg = 1f - kr - kb
        val yLin = kr * cr + kg * cg + kb * cb
        val uLin = (cb - yLin) / (2f * (1f - kb))
        val vLin = (cr - yLin) / (2f * (1f - kr))
        return if (rangeLimited) {
            floatArrayOf(
                (16f + 219f * yLin) / 255f,
                uLin * (224f / 255f),
                vLin * (224f / 255f)
            )
        } else {
            floatArrayOf(yLin, uLin, vLin)
        }
    }

    /**
     * Exact GPU-mirrored YUV -> RGB decode with hue-preserving soft gamut compression instead
     * of destructive per-channel clamping.
     *
     * Supports:
     * - [MATRIX_BT709] (ITU-R BT.709-6)
     * - [MATRIX_BT601] (ITU-R BT.601-7)
     * - [MATRIX_BT2020] (ITU-R BT.2020-2 NCL)
     */
    fun yuvToRgb(
        yRaw: Float,
        uRaw: Float,
        vRaw: Float,
        matrixMode: Int = MATRIX_BT709,
        rangeLimited: Boolean = true,
        preserveHueOnGamutClip: Boolean = true
    ): FloatArray {
        val y = if (rangeLimited) (yRaw - (16f / 255f)) * (255f / 219f) else yRaw
        val u = if (rangeLimited) uRaw * (255f / 224f) else uRaw
        val v = if (rangeLimited) vRaw * (255f / 224f) else vRaw

        val r: Float
        val g: Float
        val b: Float
        when (matrixMode) {
            MATRIX_BT601 -> {
                r = y + 1.402f * v
                g = y - 0.344136f * u - 0.714136f * v
                b = y + 1.772f * u
            }
            MATRIX_BT2020 -> {
                r = y + 1.4746f * v
                g = y - 0.164553f * u - 0.571353f * v
                b = y + 1.8814f * u
            }
            else -> {
                r = y + 1.5748f * v
                g = y - 0.187324f * u - 0.468124f * v
                b = y + 1.8556f * u
            }
        }
        return if (preserveHueOnGamutClip) {
            softGamutCompressRgb(r, g, b, matrixMode)
        } else {
            floatArrayOf(r.coerceIn(0f, 1f), g.coerceIn(0f, 1f), b.coerceIn(0f, 1f))
        }
    }

    /**
     * Hue-preserving soft gamut compression mirroring the GLSL `softGamutCompressRgb` function.
     *
     * Key guarantee:
     * - For every in-gamut pixel (`min(r,g,b) >= 0 && max(r,g,b) <= 1`), returns `(r, g, b)`
     *   EXACTLY unchanged (zero saturation shift, zero contrast shift, neutral grey untouched).
     * - When any channel falls outside `[0, 1]` (super-white red/orange specular highlights or
     *   out-of-gamut YCbCr chroma excursions), pulls the pixel toward its Rec.709/BT.2020 luma
     *   along the constant-hue vector so red never clips into orange/yellow/pink and adjacent
     *   saturated shades stay cleanly separated.
     */
    fun softGamutCompressRgb(
        r: Float,
        g: Float,
        b: Float,
        matrixMode: Int = MATRIX_BT709
    ): FloatArray {
        val minC = min(r, min(g, b))
        val maxC = max(r, max(g, b))
        if (minC >= 0f && maxC <= 1f) {
            return floatArrayOf(r, g, b)
        }
        val luma = if (matrixMode == MATRIX_BT2020) {
            (LUMA_2020_R * r + LUMA_2020_G * g + LUMA_2020_B * b).coerceIn(0f, 1f)
        } else {
            (LUMA_709_R * r + LUMA_709_G * g + LUMA_709_B * b).coerceIn(0f, 1f)
        }
        val dr = r - luma
        val dg = g - luma
        val db = b - luma

        var scale = 1f
        if (maxC > 1f) {
            val denom = maxC - luma
            if (denom > 1e-5f) {
                scale = min(scale, ((1f - luma) / denom).coerceIn(0f, 1f))
            }
        }
        if (minC < 0f) {
            val denom = luma - minC
            if (denom > 1e-5f) {
                scale = min(scale, (luma / denom).coerceIn(0f, 1f))
            }
        }
        return floatArrayOf(
            (luma + dr * scale).coerceIn(0f, 1f),
            (luma + dg * scale).coerceIn(0f, 1f),
            (luma + db * scale).coerceIn(0f, 1f)
        )
    }

    /**
     * Applies multiplicative RGB white-balance trim and exposure gain in **linear light**
     * with hue-preserving gamut compression, eliminating gamma-space hue twist on reds/oranges.
     */
    fun applyLinearRgbGain(
        r: Float,
        g: Float,
        b: Float,
        gainR: Float,
        gainG: Float,
        gainB: Float,
        exposureGain: Float = 1f
    ): FloatArray {
        val lr = rec709ToLinear(r) * gainR * exposureGain
        val lg = rec709ToLinear(g) * gainG * exposureGain
        val lb = rec709ToLinear(b) * gainB * exposureGain
        val mapped = softGamutCompressRgb(
            linearToRec709(lr.coerceAtLeast(0f)),
            linearToRec709(lg.coerceAtLeast(0f)),
            linearToRec709(lb.coerceAtLeast(0f))
        )
        // Preserve hue if any linear channel exceeded 1.0 before OETF compression
        val maxLin = max(lr, max(lg, lb))
        if (maxLin > 1f) {
            val lumaLin = (LUMA_709_R * lr + LUMA_709_G * lg + LUMA_709_B * lb).coerceAtLeast(0f)
            val lumaClamped = lumaLin.coerceIn(0f, 1f)
            val denom = maxLin - lumaLin
            val s = if (denom > 1e-5f) ((1f - lumaClamped) / denom).coerceIn(0f, 1f) else 0f
            val cr = (lumaClamped + (lr - lumaLin) * s).coerceIn(0f, 1f)
            val cg = (lumaClamped + (lg - lumaLin) * s).coerceIn(0f, 1f)
            val cb = (lumaClamped + (lb - lumaLin) * s).coerceIn(0f, 1f)
            return floatArrayOf(linearToRec709(cr), linearToRec709(cg), linearToRec709(cb))
        }
        return mapped
    }

    /**
     * Converts a correlated colour temperature in Kelvin `[1800, 10000]` to normalized linear
     * RGGB channel gains (`G = 1.0f`) using a CIE D-illuminant / Planckian locus approximation
     * in **linear light** (avoiding the gamma-space bias of raw Tanner-Helland sRGB ratios).
     */
    fun kelvinToLinearRggbGains(kelvin: Int): FloatArray {
        val t = kelvin.coerceIn(1800, 10000).toDouble()
        // Approximate CIE 1931 chromaticity (x, y) on the Planckian/daylight locus
        val invT = 1000.0 / t
        val x = if (t <= 4000.0) {
            -0.2661239 * invT * invT * invT - 0.2343589 * invT * invT + 0.8776956 * invT + 0.179910
        } else {
            -3.0258469 * invT * invT * invT + 2.1070379 * invT * invT + 0.2226347 * invT + 0.240390
        }
        val y = when {
            t <= 2222.0 -> -1.1063814 * x * x * x - 1.34811020 * x * x + 2.18555832 * x - 0.20219683
            t <= 4000.0 -> -0.9549476 * x * x * x - 1.37418593 * x * x + 2.09137015 * x - 0.16748867
            else -> 3.0817580 * x * x * x - 5.87338670 * x * x + 3.75112997 * x - 0.37001483
        }.coerceIn(0.15, 0.65)

        val bigY = 1.0
        val bigX = (bigY / y) * x
        val bigZ = (bigY / y) * (1.0 - x - y)

        // CIE XYZ (D65) -> linear Rec.709 RGB
        val r = (3.2404542 * bigX - 1.5371385 * bigY - 0.4985314 * bigZ).coerceAtLeast(0.05)
        val g = (-0.9692660 * bigX + 1.8760108 * bigY + 0.0415560 * bigZ).coerceAtLeast(0.05)
        val b = (0.0556434 * bigX - 0.2040259 * bigY + 1.0572252 * bigZ).coerceAtLeast(0.05)

        // Inverse gains neutralize the illuminant (warm light needs lower R / higher B gain)
        val gainR = (g / r).toFloat().coerceIn(0.6f, 3.2f)
        val gainB = (g / b).toFloat().coerceIn(0.6f, 3.2f)
        return floatArrayOf(gainR, 1.0f, 1.0f, gainB)
    }

    /**
     * Exact hue angle in degrees `[0, 360)` computed from linear RGB via opponent axes.
     */
    fun computeHueAngleDegrees(r: Float, g: Float, b: Float): Float {
        val lr = rec709ToLinear(r)
        val lg = rec709ToLinear(g)
        val lb = rec709ToLinear(b)
        val x = 1.7320508f * (lg - lb)
        val y = 2f * lr - lg - lb
        if (abs(x) < 1e-6f && abs(y) < 1e-6f) return 0f
        var deg = Math.toDegrees(kotlin.math.atan2(x.toDouble(), y.toDouble())).toFloat()
        if (deg < 0f) deg += 360f
        return deg
    }

    /**
     * Shared GLSL ES 1.00 color-science helper block injected into both preview and recording
     * shaders so YUV decoding, BT.2020 gamut conversion, linear-light WB trim, and hue-preserving
     * gamut compression are mathematically identical everywhere.
     */
    const val GLSL_COLOR_SCIENCE_FUNCTIONS = """
        vec3 softGamutCompressRgb(vec3 rgb, int matrixMode) {
            float minC = min(rgb.r, min(rgb.g, rgb.b));
            float maxC = max(rgb.r, max(rgb.g, rgb.b));
            if (minC >= 0.0 && maxC <= 1.0) {
                return rgb;
            }
            vec3 lumaW = (matrixMode == 2)
                ? vec3(0.2627, 0.6780, 0.0593)
                : vec3(0.2126, 0.7152, 0.0722);
            float luma = clamp(dot(rgb, lumaW), 0.0, 1.0);
            float s = 1.0;
            if (maxC > 1.0) {
                float dHi = maxC - luma;
                if (dHi > 0.00001) s = min(s, clamp((1.0 - luma) / dHi, 0.0, 1.0));
            }
            if (minC < 0.0) {
                float dLo = luma - minC;
                if (dLo > 0.00001) s = min(s, clamp(luma / dLo, 0.0, 1.0));
            }
            return clamp(vec3(luma) + (rgb - vec3(luma)) * s, 0.0, 1.0);
        }

        vec3 csRec709ToLinear(vec3 c) {
            vec3 x = clamp(c, 0.0, 1.0);
            vec3 lo = x / 4.5;
            vec3 hi = pow((x + 0.099) / 1.099, vec3(1.0 / 0.45));
            return mix(lo, hi, step(vec3(0.081), x));
        }

        vec3 csLinearToRec709(vec3 c) {
            vec3 x = max(c, vec3(0.0));
            vec3 lo = x * 4.5;
            vec3 hi = 1.099 * pow(x, vec3(0.45)) - 0.099;
            return clamp(mix(lo, hi, step(vec3(0.018), x)), 0.0, 1.0);
        }

        vec3 applyLinearRgbGainCs(vec3 rgb, vec3 rgbGain, float exposureGain) {
            vec3 lin = csRec709ToLinear(rgb) * rgbGain * exposureGain;
            float maxLin = max(lin.r, max(lin.g, lin.b));
            if (maxLin > 1.0) {
                float lumaLin = max(dot(lin, vec3(0.2126, 0.7152, 0.0722)), 0.0);
                float lumaClamped = min(lumaLin, 1.0);
                float d = maxLin - lumaLin;
                float s = (d > 0.00001) ? clamp((1.0 - lumaClamped) / d, 0.0, 1.0) : 0.0;
                lin = clamp(vec3(lumaClamped) + (lin - vec3(lumaLin)) * s, 0.0, 1.0);
            }
            return csLinearToRec709(lin);
        }
    """
}
