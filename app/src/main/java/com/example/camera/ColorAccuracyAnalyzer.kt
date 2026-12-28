package com.example.camera

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-Kotlin scientific colour metrology suite for offline verification and diagnostics.
 * Zero allocation / zero runtime cost on the live 4K video recording path.
 *
 * Includes:
 * - Rec.709/sRGB -> CIE XYZ (D65) -> CIE L*a*b* conversions.
 * - Reference CIEDE2000 (Delta E 00) per Sharma, Wu & Dalal (2005).
 * - Standard 24-patch X-Rite ColorChecker Classic D65 sRGB reference dataset.
 * - Extended red/orange/yellow/skin/green/blue/purple shade-ramp patches.
 * - RGB Parade, Vectorscope, and Waveform summary analyzers.
 */
object ColorAccuracyAnalyzer {

    data class LabColor(val l: Float, val a: Float, val b: Float)

    data class ColorPatch(
        val name: String,
        val r: Float,
        val g: Float,
        val b: Float,
        val category: String
    )

    data class PatchErrorResult(
        val name: String,
        val category: String,
        val deltaE00: Float,
        val refHueDeg: Float,
        val measuredHueDeg: Float,
        val hueDriftDeg: Float
    )

    data class ChartValidationReport(
        val results: List<PatchErrorResult>,
        val meanDeltaE00: Float,
        val maxDeltaE00: Float,
        val redOrangeMeanDeltaE00: Float,
        val neutralMaxChroma: Float,
        val clippedPatchCount: Int
    )

    data class RgbParadeStats(
        val rMin: Float, val rMean: Float, val rMax: Float, val rClipHighFraction: Float,
        val gMin: Float, val gMean: Float, val gMax: Float, val gClipHighFraction: Float,
        val bMin: Float, val bMean: Float, val bMax: Float, val bClipHighFraction: Float
    )

    data class VectorscopeSample(
        val cb: Float,
        val cr: Float,
        val angleDeg: Float,
        val radius: Float
    )

    data class WaveformStats(
        val minIre: Float,
        val meanIre: Float,
        val maxIre: Float,
        val clipBlackFraction: Float,
        val clipWhiteFraction: Float
    )

    // CIE D65 reference white point (Y = 1.0)
    private const val D65_X = 0.95047
    private const val D65_Y = 1.00000
    private const val D65_Z = 1.08883

    /**
     * Converts display-referred sRGB `[0, 1]` to CIE L*a*b* under illuminant D65.
     */
    fun srgbToLab(r: Float, g: Float, b: Float): LabColor {
        val lr = ColorScience.srgbToLinear(r).toDouble()
        val lg = ColorScience.srgbToLinear(g).toDouble()
        val lb = ColorScience.srgbToLinear(b).toDouble()

        val x = 0.4124564 * lr + 0.3575761 * lg + 0.1804375 * lb
        val y = 0.2126729 * lr + 0.7151522 * lg + 0.0721750 * lb
        val z = 0.0193339 * lr + 0.1191920 * lg + 0.9503041 * lb

        return xyzToLab(x, y, z)
    }

    /**
     * Converts linear Rec.709 RGB directly to CIE L*a*b* under D65.
     */
    fun linearRgbToLab(lr: Float, lg: Float, lb: Float): LabColor {
        val x = 0.4124564 * lr + 0.3575761 * lg + 0.1804375 * lb
        val y = 0.2126729 * lr + 0.7151522 * lg + 0.0721750 * lb
        val z = 0.0193339 * lr + 0.1191920 * lg + 0.9503041 * lb
        return xyzToLab(x, y, z)
    }

    private fun xyzToLab(x: Double, y: Double, z: Double): LabColor {
        fun f(t: Double): Double {
            val delta = 6.0 / 29.0
            return if (t > delta * delta * delta) {
                t.pow(1.0 / 3.0)
            } else {
                t / (3.0 * delta * delta) + 4.0 / 29.0
            }
        }
        val fx = f(x / D65_X)
        val fy = f(y / D65_Y)
        val fz = f(z / D65_Z)
        return LabColor(
            l = (116.0 * fy - 16.0).toFloat(),
            a = (500.0 * (fx - fy)).toFloat(),
            b = (200.0 * (fy - fz)).toFloat()
        )
    }

    /**
     * Reference CIEDE2000 (ΔE₀₀) implementation verified against Sharma, Wu & Dalal (2005).
     */
    fun deltaE2000(lab1: LabColor, lab2: LabColor): Float {
        val l1 = lab1.l.toDouble()
        val a1 = lab1.a.toDouble()
        val b1 = lab1.b.toDouble()
        val l2 = lab2.l.toDouble()
        val a2 = lab2.a.toDouble()
        val b2 = lab2.b.toDouble()

        val c1 = sqrt(a1 * a1 + b1 * b1)
        val c2 = sqrt(a2 * a2 + b2 * b2)
        val avgC = (c1 + c2) * 0.5
        val avgC7 = avgC.pow(7.0)
        val pow25_7 = 25.0.pow(7.0)
        val g = 0.5 * (1.0 - sqrt(avgC7 / (avgC7 + pow25_7)))

        val a1p = (1.0 + g) * a1
        val a2p = (1.0 + g) * a2
        val c1p = sqrt(a1p * a1p + b1 * b1)
        val c2p = sqrt(a2p * a2p + b2 * b2)

        fun hueDeg(ap: Double, b: Double): Double {
            if (abs(ap) < 1e-12 && abs(b) < 1e-12) return 0.0
            val deg = Math.toDegrees(atan2(b, ap))
            return if (deg < 0.0) deg + 360.0 else deg
        }

        val h1p = hueDeg(a1p, b1)
        val h2p = hueDeg(a2p, b2)

        val dLp = l2 - l1
        val dCp = c2p - c1p

        val dhp = when {
            c1p * c2p == 0.0 -> 0.0
            abs(h2p - h1p) <= 180.0 -> h2p - h1p
            h2p - h1p > 180.0 -> h2p - h1p - 360.0
            else -> h2p - h1p + 360.0
        }
        val dHp = 2.0 * sqrt(c1p * c2p) * sin(Math.toRadians(dhp * 0.5))

        val avgLp = (l1 + l2) * 0.5
        val avgCp = (c1p + c2p) * 0.5
        val avghp = when {
            c1p * c2p == 0.0 -> h1p + h2p
            abs(h1p - h2p) <= 180.0 -> (h1p + h2p) * 0.5
            h1p + h2p < 360.0 -> (h1p + h2p + 360.0) * 0.5
            else -> (h1p + h2p - 360.0) * 0.5
        }

        val t = 1.0 -
            0.17 * cos(Math.toRadians(avghp - 30.0)) +
            0.24 * cos(Math.toRadians(2.0 * avghp)) +
            0.32 * cos(Math.toRadians(3.0 * avghp + 6.0)) -
            0.20 * cos(Math.toRadians(4.0 * avghp - 63.0))

        val dTheta = 30.0 * exp(-(((avghp - 275.0) / 25.0).pow(2.0)))
        val avgCp7 = avgCp.pow(7.0)
        val rC = 2.0 * sqrt(avgCp7 / (avgCp7 + pow25_7))
        val sL = 1.0 + (0.015 * (avgLp - 50.0).pow(2.0)) / sqrt(20.0 + (avgLp - 50.0).pow(2.0))
        val sC = 1.0 + 0.045 * avgCp
        val sH = 1.0 + 0.015 * avgCp * t
        val rT = -sin(Math.toRadians(2.0 * dTheta)) * rC

        val lTerm = dLp / sL
        val cTerm = dCp / sC
        val hTerm = dHp / sH
        return sqrt(lTerm * lTerm + cTerm * cTerm + hTerm * hTerm + rT * cTerm * hTerm).toFloat()
    }

    /**
     * Standard 24-patch X-Rite ColorChecker Classic reference values in sRGB (D65, [0..1]).
     */
    val COLOR_CHECKER_24: List<ColorPatch> = listOf(
        ColorPatch("Dark Skin", 115 / 255f, 82 / 255f, 68 / 255f, "skin"),
        ColorPatch("Light Skin", 194 / 255f, 150 / 255f, 130 / 255f, "skin"),
        ColorPatch("Blue Sky", 98 / 255f, 122 / 255f, 157 / 255f, "blue"),
        ColorPatch("Foliage", 87 / 255f, 108 / 255f, 67 / 255f, "green"),
        ColorPatch("Blue Flower", 133 / 255f, 128 / 255f, 177 / 255f, "purple"),
        ColorPatch("Bluish Green", 103 / 255f, 189 / 255f, 170 / 255f, "green"),
        ColorPatch("Orange", 214 / 255f, 126 / 255f, 44 / 255f, "orange"),
        ColorPatch("Purplish Blue", 80 / 255f, 91 / 255f, 166 / 255f, "blue"),
        ColorPatch("Moderate Red", 193 / 255f, 90 / 255f, 99 / 255f, "red"),
        ColorPatch("Purple", 94 / 255f, 60 / 255f, 108 / 255f, "purple"),
        ColorPatch("Yellow Green", 157 / 255f, 188 / 255f, 64 / 255f, "green"),
        ColorPatch("Orange Yellow", 224 / 255f, 163 / 255f, 46 / 255f, "orange"),
        ColorPatch("Blue", 56 / 255f, 61 / 255f, 150 / 255f, "blue"),
        ColorPatch("Green", 70 / 255f, 148 / 255f, 73 / 255f, "green"),
        ColorPatch("Red", 175 / 255f, 54 / 255f, 60 / 255f, "red"),
        ColorPatch("Yellow", 231 / 255f, 199 / 255f, 31 / 255f, "yellow"),
        ColorPatch("Magenta", 187 / 255f, 86 / 255f, 149 / 255f, "purple"),
        ColorPatch("Cyan", 8 / 255f, 133 / 255f, 161 / 255f, "blue"),
        ColorPatch("White", 243 / 255f, 243 / 255f, 242 / 255f, "neutral"),
        ColorPatch("Neutral 8", 200 / 255f, 200 / 255f, 200 / 255f, "neutral"),
        ColorPatch("Neutral 6.5", 160 / 255f, 160 / 255f, 160 / 255f, "neutral"),
        ColorPatch("Neutral 5", 122 / 255f, 122 / 255f, 121 / 255f, "neutral"),
        ColorPatch("Neutral 3.5", 85 / 255f, 85 / 255f, 85 / 255f, "neutral"),
        ColorPatch("Black", 52 / 255f, 52 / 255f, 52 / 255f, "neutral")
    )

    /**
     * Extended shade-differentiation ramp spanning deep red -> bright red -> reddish-orange ->
     * orange -> amber -> yellow, plus foliage/sky/skin shades.
     */
    val RED_ORANGE_YELLOW_SHADE_RAMP: List<ColorPatch> = listOf(
        ColorPatch("Deep Red", 0.45f, 0.08f, 0.09f, "red"),
        ColorPatch("Dark Red", 0.62f, 0.12f, 0.12f, "red"),
        ColorPatch("True Red", 0.80f, 0.16f, 0.16f, "red"),
        ColorPatch("Light Red", 0.92f, 0.36f, 0.34f, "red"),
        ColorPatch("Red-Orange", 0.88f, 0.28f, 0.10f, "orange"),
        ColorPatch("Pure Orange", 0.92f, 0.46f, 0.10f, "orange"),
        ColorPatch("Warm Amber", 0.94f, 0.64f, 0.12f, "orange"),
        ColorPatch("Pure Yellow", 0.94f, 0.84f, 0.14f, "yellow")
    )

    fun evaluateChart(
        patches: List<ColorPatch>,
        transform: (Float, Float, Float) -> FloatArray
    ): ChartValidationReport {
        val results = ArrayList<PatchErrorResult>(patches.size)
        var sumDe = 0f
        var maxDe = 0f
        var roSum = 0f
        var roCount = 0
        var maxNeutralC = 0f
        var clipped = 0

        for (p in patches) {
            val out = transform(p.r, p.g, p.b)
            val or = out[0].coerceIn(0f, 1f)
            val og = out[1].coerceIn(0f, 1f)
            val ob = out[2].coerceIn(0f, 1f)

            if ((p.r < 0.99f && or >= 0.999f) || (p.g < 0.99f && og >= 0.999f) || (p.b < 0.99f && ob >= 0.999f)) {
                clipped++
            }

            val refLab = srgbToLab(p.r, p.g, p.b)
            val measLab = srgbToLab(or, og, ob)
            val de = deltaE2000(refLab, measLab)
            sumDe += de
            if (de > maxDe) maxDe = de
            if (p.category == "red" || p.category == "orange") {
                roSum += de
                roCount++
            }
            if (p.category == "neutral") {
                val chroma = sqrt(measLab.a * measLab.a + measLab.b * measLab.b)
                if (chroma > maxNeutralC) maxNeutralC = chroma
            }
            val refHue = labHueDeg(refLab)
            val measHue = labHueDeg(measLab)
            val drift = shortestSignedHueDiff(measHue, refHue)
            results.add(PatchErrorResult(p.name, p.category, de, refHue, measHue, drift))
        }

        return ChartValidationReport(
            results = results,
            meanDeltaE00 = if (patches.isNotEmpty()) sumDe / patches.size else 0f,
            maxDeltaE00 = maxDe,
            redOrangeMeanDeltaE00 = if (roCount > 0) roSum / roCount else 0f,
            neutralMaxChroma = maxNeutralC,
            clippedPatchCount = clipped
        )
    }

    fun analyzeRgbParade(pixels: List<FloatArray>): RgbParadeStats {
        if (pixels.isEmpty()) return RgbParadeStats(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)
        var rMin = 1f; var rMax = 0f; var rSum = 0f; var rClip = 0
        var gMin = 1f; var gMax = 0f; var gSum = 0f; var gClip = 0
        var bMin = 1f; var bMax = 0f; var bSum = 0f; var bClip = 0
        for (px in pixels) {
            val r = px[0]; val g = px[1]; val b = px[2]
            if (r < rMin) rMin = r; if (r > rMax) rMax = r; rSum += r; if (r >= 0.999f) rClip++
            if (g < gMin) gMin = g; if (g > gMax) gMax = g; gSum += g; if (g >= 0.999f) gClip++
            if (b < bMin) bMin = b; if (b > bMax) bMax = b; bSum += b; if (b >= 0.999f) bClip++
        }
        val n = pixels.size.toFloat()
        return RgbParadeStats(
            rMin, rSum / n, rMax, rClip / n,
            gMin, gSum / n, gMax, gClip / n,
            bMin, bSum / n, bMax, bClip / n
        )
    }

    fun toVectorscopeSample(r: Float, g: Float, b: Float, matrixMode: Int = ColorScience.MATRIX_BT709): VectorscopeSample {
        val yuv = ColorScience.rgbToYuv(r, g, b, matrixMode = matrixMode, rangeLimited = false)
        val cb = yuv[1]
        val cr = yuv[2]
        var angle = Math.toDegrees(atan2(cr.toDouble(), cb.toDouble())).toFloat()
        if (angle < 0f) angle += 360f
        return VectorscopeSample(cb = cb, cr = cr, angleDeg = angle, radius = sqrt(cb * cb + cr * cr))
    }

    fun analyzeWaveform(pixels: List<FloatArray>): WaveformStats {
        if (pixels.isEmpty()) return WaveformStats(0f, 0f, 0f, 0f, 0f)
        var minY = 1f; var maxY = 0f; var sumY = 0f; var clipLo = 0; var clipHi = 0
        for (px in pixels) {
            val y = ColorScience.LUMA_709_R * px[0] + ColorScience.LUMA_709_G * px[1] + ColorScience.LUMA_709_B * px[2]
            if (y < minY) minY = y
            if (y > maxY) maxY = y
            sumY += y
            if (y <= 0.004f) clipLo++
            if (y >= 0.996f) clipHi++
        }
        val n = pixels.size.toFloat()
        return WaveformStats(minY * 100f, (sumY / n) * 100f, maxY * 100f, clipLo / n, clipHi / n)
    }

    private fun labHueDeg(lab: LabColor): Float {
        if (abs(lab.a) < 1e-4f && abs(lab.b) < 1e-4f) return 0f
        var deg = (atan2(lab.b.toDouble(), lab.a.toDouble()) * 180.0 / PI).toFloat()
        if (deg < 0f) deg += 360f
        return deg
    }

    fun shortestSignedHueDiff(measuredDeg: Float, refDeg: Float): Float {
        var diff = measuredDeg - refDeg
        while (diff > 180f) diff -= 360f
        while (diff < -180f) diff += 360f
        return diff
    }
}
