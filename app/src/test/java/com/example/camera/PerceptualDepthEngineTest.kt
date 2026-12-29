package com.example.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Comprehensive verification and measurable before/after benchmark suite for the
 * **Perceptual Differential Relief & Chromaticity Constancy (PDR)** engine.
 */
class PerceptualDepthEngineTest {

    private fun minContrastEdit(): VideoEditParams =
        VideoEditParams.NEUTRAL.withParam(VideoEditParam.CONTRAST, -1.0f)

    private fun balancedOutdoorGrid(): SpatialSceneGrid =
        SpatialSceneGrid(
            regionMeans = FloatArray(12) { idx -> 0.24f + (idx / 11f) * 0.52f },
            regionDarkRatios = FloatArray(12) { 0.10f },
            regionHighlightRatios = FloatArray(12) { 0.04f },
            meanLuma = 0.48f,
            p05Luma = 0.10f,
            p10Luma = 0.14f,
            p25Luma = 0.28f,
            p50Luma = 0.48f,
            p75Luma = 0.68f,
            p90Luma = 0.84f,
            p99Luma = 0.94f,
            darkRatio = 0.12f,
            deepShadowRatio = 0.04f,
            highlightClipRatio = 0.02f,
            upperMeanLuma = 0.66f,
            subjectMeanLuma = 0.46f,
            lowerMeanLuma = 0.36f,
            skyHighlightRatio = 0.12f,
            shadowedSubjectRatio = 0.08f,
            skyShadowGap = 0.20f,
            isOutdoorSkyShadow = false,
            isIndoorLowLight = false
        )

    private fun flatOvercastGrid(): SpatialSceneGrid =
        SpatialSceneGrid(
            regionMeans = FloatArray(12) { 0.48f + ((it % 4) - 1.5f) * 0.015f },
            regionDarkRatios = FloatArray(12) { 0.02f },
            regionHighlightRatios = FloatArray(12) { 0.0f },
            meanLuma = 0.50f,
            p05Luma = 0.38f,
            p10Luma = 0.40f,
            p25Luma = 0.45f,
            p50Luma = 0.50f,
            p75Luma = 0.55f,
            p90Luma = 0.60f,
            p99Luma = 0.64f,
            darkRatio = 0.02f,
            deepShadowRatio = 0.00f,
            highlightClipRatio = 0.00f,
            upperMeanLuma = 0.56f,
            subjectMeanLuma = 0.49f,
            lowerMeanLuma = 0.44f,
            skyHighlightRatio = 0.0f,
            shadowedSubjectRatio = 0.02f,
            skyShadowGap = 0.07f,
            isOutdoorSkyShadow = false,
            isIndoorLowLight = false
        )

    private fun dimIndoorHighIsoGrid(): SpatialSceneGrid =
        SpatialSceneGrid(
            regionMeans = FloatArray(12) { 0.12f + (idxToNorm(it)) * 0.34f },
            regionDarkRatios = FloatArray(12) { 0.55f },
            regionHighlightRatios = FloatArray(12) { 0.0f },
            meanLuma = 0.25f,
            p05Luma = 0.06f,
            p10Luma = 0.09f,
            p25Luma = 0.16f,
            p50Luma = 0.24f,
            p75Luma = 0.35f,
            p90Luma = 0.46f,
            p99Luma = 0.62f,
            darkRatio = 0.55f,
            deepShadowRatio = 0.22f,
            highlightClipRatio = 0.00f,
            upperMeanLuma = 0.32f,
            subjectMeanLuma = 0.22f,
            lowerMeanLuma = 0.18f,
            skyHighlightRatio = 0.0f,
            shadowedSubjectRatio = 0.52f,
            skyShadowGap = 0.10f,
            isOutdoorSkyShadow = false,
            isIndoorLowLight = true
        )

    private fun idxToNorm(i: Int): Float = i / 11f

    private fun luma(r: Float, g: Float, b: Float): Float =
        0.2126f * r + 0.7152f * g + 0.0722f * b

    private fun chromaMag(r: Float, g: Float, b: Float): Float {
        val y = luma(r, g, b)
        val dr = r - y
        val dg = g - y
        val db = b - y
        return sqrt(dr * dr + dg * dg + db * db)
    }

    private fun hueAngleDeg(r: Float, g: Float, b: Float): Float {
        val y = luma(r, g, b)
        val cb = (b - y) * 0.564f
        val cr = (r - y) * 0.713f
        return (atan2(cr.toDouble(), cb.toDouble()) * 180.0 / PI).toFloat()
    }

    private fun angleDiffDeg(a: Float, b: Float): Float {
        var d = (a - b) % 360f
        if (d > 180f) d -= 360f
        if (d < -180f) d += 360f
        return abs(d)
    }

    @Test
    fun zeroCheat_userContrastAndOtherSettingsRemainCompletelyUnmodified() {
        val edit = minContrastEdit()
        assertEquals(-1.0f, edit.contrast, 0f)
        assertEquals(0.0f, edit.saturation, 0f)
        assertEquals(0.0f, edit.sharpness, 0f)
        assertEquals(0.0f, edit.shadows, 0f)
        assertEquals(0.0f, edit.highlights, 0f)
        assertEquals(0.0f, edit.tonality, 0f)
        assertEquals(0.0f, edit.shadowContrast, 0f)
        assertEquals(0.0f, edit.warmth, 0f)
        assertEquals(0.0f, edit.noiseReduction, 0f)

        val ratio = PerceptualDepthController.measurePostGradeMidtoneRatio(edit)
        // At contrast = -1.0, exact S-curve maps [0.25..0.75] -> [0.361..0.639], collapsing midtone slope to ~0.555
        assertTrue("Expected measured midtone collapse ratio < 0.60, got $ratio", ratio < 0.60f && ratio > 0.45f)

        // Neutral gray solid flat uniform patch: PDR MUST NOT fake global contrast shift!
        val params = PerceptualDepthController.computeTargetParams(
            grid = balancedOutdoorGrid(),
            iso = 100,
            exposureTimeNs = 8_000_000L,
            postGradeMidtoneRatio = ratio
        )
        val rawMid = VideoEditParams.applyToRgb(0.50f, 0.50f, 0.50f, edit)
        val pdrMid = PerceptualDepthEngine.applyToRgb(
            rawMid[0], rawMid[1], rawMid[2],
            0.50f, 0.50f, 0.50f,
            0.50f, 0.50f, 0.50f, 0.50f,
            0.50f, 0.50f, 0.50f, 0.50f,
            params
        )
        assertEquals("Uniform mid-gray must stay unchanged", rawMid[0], pdrMid[0], 0.0005f)
        assertEquals("Uniform neutral gray must have zero R-G drift", 0f, abs(pdrMid[0] - pdrMid[1]), 0.0001f)
        assertEquals("Uniform neutral gray must have zero R-B drift", 0f, abs(pdrMid[0] - pdrMid[2]), 0.0001f)
    }

    @Test
    fun neutralGrayRamp_isStrictlyMonotonicZeroDriftAndExactEndpoints() {
        val edit = minContrastEdit()
        val ratio = PerceptualDepthController.measurePostGradeMidtoneRatio(edit)
        val params = PerceptualDepthController.computeTargetParams(
            grid = balancedOutdoorGrid(),
            iso = 100,
            exposureTimeNs = 8_000_000L,
            postGradeMidtoneRatio = ratio
        )

        var prevOut = -1f
        for (i in 0..200) {
            val g = i / 200f
            val graded = VideoEditParams.applyToRgb(g, g, g, edit)
            val out = PerceptualDepthEngine.applyToRgb(
                graded[0], graded[1], graded[2],
                g, g, g,
                g, g, g, g,
                g, g, g, g,
                params
            )
            // Exact neutral gray invariant
            assertEquals("Chroma drift at gray=$g", 0f, chromaMag(out[0], out[1], out[2]), 0.0001f)
            // Strictly monotonic (no black crush inversion, no banding folds)
            assertTrue("Non-monotonic output at gray=$g: prev=$prevOut cur=${out[0]}", out[0] >= prevOut - 0.00001f)
            prevOut = out[0]
            if (i == 0) assertEquals("Black endpoint exact", 0f, out[0], 0.0001f)
            if (i == 200) assertEquals("White endpoint exact", 1f, out[0], 0.0001f)
        }
    }

    @Test
    fun intentionalBlackAndWhite_staysPureMonochromeAtMinimumContrast() {
        val bwMinContrast = VideoEditParams.NEUTRAL
            .withParam(VideoEditParam.CONTRAST, -1.0f)
            .withParam(VideoEditParam.SATURATION, -1.0f)
        val ratio = PerceptualDepthController.measurePostGradeMidtoneRatio(bwMinContrast)
        val params = PerceptualDepthController.computeTargetParams(
            grid = balancedOutdoorGrid(),
            iso = 100,
            exposureTimeNs = 8_000_000L,
            postGradeMidtoneRatio = ratio
        )

        val graded = VideoEditParams.applyToRgb(0.76f, 0.56f, 0.44f, bwMinContrast)
        val out = PerceptualDepthEngine.applyToRgb(
            graded[0], graded[1], graded[2],
            0.76f, 0.56f, 0.44f,
            0.74f, 0.72f, 0.73f, 0.74f,
            0.60f, 0.61f, 0.58f, 0.62f,
            params
        )
        val beforeChroma = chromaMag(graded[0], graded[1], graded[2])
        val afterChroma = chromaMag(out[0], out[1], out[2])
        assertTrue(
            "Intentional B&W must not gain chroma from PDR (before=$beforeChroma, after=$afterChroma)",
            abs(afterChroma - beforeChroma) < 0.002f
        )
    }

    @Test
    fun sharpStepEdge_producesZeroHaloAndZeroOvershoot() {
        val edit = minContrastEdit()
        val ratio = PerceptualDepthController.measurePostGradeMidtoneRatio(edit)
        val params = PerceptualDepthController.computeTargetParams(
            grid = balancedOutdoorGrid(),
            iso = 100,
            exposureTimeNs = 8_000_000L,
            postGradeMidtoneRatio = ratio
        )

        // Bright side of a sharp building-vs-sky step edge (0.90 next to 0.10)
        val brightGraded = VideoEditParams.applyToRgb(0.90f, 0.90f, 0.90f, edit)
        val brightNoEdge = PerceptualDepthEngine.applyToRgb(
            brightGraded[0], brightGraded[1], brightGraded[2],
            0.90f, 0.90f, 0.90f,
            0.90f, 0.90f, 0.90f, 0.90f,
            0.90f, 0.90f, 0.90f, 0.90f,
            params
        )
        val brightOnEdge = PerceptualDepthEngine.applyToRgb(
            brightGraded[0], brightGraded[1], brightGraded[2],
            0.90f, 0.90f, 0.90f,
            0.90f, 0.90f, 0.90f, 0.10f,
            0.90f, 0.90f, 0.10f, 0.10f,
            params
        )
        val brightHalo = abs(brightOnEdge[0] - brightNoEdge[0])
        assertTrue("Bright-side halo must be virtually zero (< 0.005), got $brightHalo", brightHalo < 0.005f)

        // Dark side of the same sharp step edge (0.10 next to 0.90)
        val darkGraded = VideoEditParams.applyToRgb(0.10f, 0.10f, 0.10f, edit)
        val darkNoEdge = PerceptualDepthEngine.applyToRgb(
            darkGraded[0], darkGraded[1], darkGraded[2],
            0.10f, 0.10f, 0.10f,
            0.10f, 0.10f, 0.10f, 0.10f,
            0.10f, 0.10f, 0.10f, 0.10f,
            params
        )
        val darkOnEdge = PerceptualDepthEngine.applyToRgb(
            darkGraded[0], darkGraded[1], darkGraded[2],
            0.10f, 0.10f, 0.10f,
            0.10f, 0.10f, 0.10f, 0.90f,
            0.10f, 0.10f, 0.90f, 0.90f,
            params
        )
        val darkHalo = abs(darkOnEdge[0] - darkNoEdge[0])
        assertTrue("Dark-side halo must be virtually zero (< 0.005), got $darkHalo", darkHalo < 0.005f)
    }

    @Test
    fun skinTones_preserveNaturalHueUnder1DegreeAndRestoreRichness() {
        val edit = minContrastEdit()
        val ratio = PerceptualDepthController.measurePostGradeMidtoneRatio(edit)
        val params = PerceptualDepthController.computeTargetParams(
            grid = balancedOutdoorGrid(),
            iso = 100,
            exposureTimeNs = 8_000_000L,
            postGradeMidtoneRatio = ratio
        )

        val skinPatches = listOf(
            "Light skin" to floatArrayOf(0.84f, 0.67f, 0.56f),
            "Medium skin" to floatArrayOf(0.71f, 0.50f, 0.37f),
            "Deep skin" to floatArrayOf(0.45f, 0.29f, 0.21f)
        )

        for ((label, rgb) in skinPatches) {
            val origHue = hueAngleDeg(rgb[0], rgb[1], rgb[2])
            val origChr = chromaMag(rgb[0], rgb[1], rgb[2])
            val graded = VideoEditParams.applyToRgb(rgb[0], rgb[1], rgb[2], edit)
            val beforeChr = chromaMag(graded[0], graded[1], graded[2])
            val beforeHueDrift = angleDiffDeg(origHue, hueAngleDeg(graded[0], graded[1], graded[2]))

            val y = luma(rgb[0], rgb[1], rgb[2])
            val after = PerceptualDepthEngine.applyToRgb(
                graded[0], graded[1], graded[2],
                rgb[0], rgb[1], rgb[2],
                y, y, y, y,
                y, y, y, y,
                params
            )
            val afterChr = chromaMag(after[0], after[1], after[2])
            val afterHueDrift = angleDiffDeg(origHue, hueAngleDeg(after[0], after[1], after[2]))

            assertTrue("$label must recover natural richness ($beforeChr -> $afterChr)", afterChr > beforeChr * 1.15f)
            assertTrue("$label must never exceed original sensor chroma ($afterChr vs $origChr)", afterChr <= origChr * 1.02f)
            assertTrue("$label hue drift must be < 1.0° (got $afterHueDrift° vs before $beforeHueDrift°)", afterHueDrift < 1.0f)
            assertTrue("$label hue drift must improve or match unassisted min-contrast", afterHueDrift <= beforeHueDrift + 0.1f)
        }
    }

    @Test
    fun highIsoNoiseCoring_suppressesDimGrainWhilePreservingRealTexture() {
        val edit = minContrastEdit()
        val ratio = PerceptualDepthController.measurePostGradeMidtoneRatio(edit)
        val lowIsoParams = PerceptualDepthController.computeTargetParams(
            grid = balancedOutdoorGrid(),
            iso = 100,
            exposureTimeNs = 8_000_000L,
            postGradeMidtoneRatio = ratio
        )
        val highIsoParams = PerceptualDepthController.computeTargetParams(
            grid = dimIndoorHighIsoGrid(),
            iso = 3200,
            exposureTimeNs = 33_000_000L,
            postGradeMidtoneRatio = ratio
        )

        assertTrue("High-ISO noise floor must rise cleanly", highIsoParams.noiseFloor > lowIsoParams.noiseFloor * 2.0f)

        // Small grain oscillation (0.015) in dim scene should NOT be amplified at ISO 3200
        val dimBase = 0.18f
        val dimNoisy = dimBase + 0.015f
        val dimGraded = VideoEditParams.applyToRgb(dimNoisy, dimNoisy, dimNoisy, edit)
        val dimAvgGraded = VideoEditParams.applyToRgb(dimBase, dimBase, dimBase, edit)
        val outHighIso = PerceptualDepthEngine.applyToRgb(
            dimGraded[0], dimGraded[1], dimGraded[2],
            dimNoisy, dimNoisy, dimNoisy,
            dimBase, dimBase, dimBase, dimBase,
            dimBase, dimBase, dimBase, dimBase,
            highIsoParams
        )
        // Measure PURE grain amplification (difference between noisy pixel and clean base pixel)
        val outHighIsoBase = PerceptualDepthEngine.applyToRgb(
            dimAvgGraded[0], dimAvgGraded[1], dimAvgGraded[2],
            dimBase, dimBase, dimBase,
            dimBase, dimBase, dimBase, dimBase,
            dimBase, dimBase, dimBase, dimBase,
            highIsoParams
        )
        val inputGrainAmp = abs(dimGraded[0] - dimAvgGraded[0])
        val outputGrainAmp = abs(outHighIso[0] - outHighIsoBase[0])
        assertTrue(
            "Dim high-ISO grain must not be amplified by noise coring (in=$inputGrainAmp, out=$outputGrainAmp)",
            outputGrainAmp <= inputGrainAmp + 0.001f
        )

        // Real fabric/foliage texture (0.065) in daylight MUST be preserved
        val dayBase = 0.50f
        val dayTex = dayBase + 0.065f
        val dayGraded = VideoEditParams.applyToRgb(dayTex, dayTex, dayTex, edit)
        val outLowIso = PerceptualDepthEngine.applyToRgb(
            dayGraded[0], dayGraded[1], dayGraded[2],
            dayTex, dayTex, dayTex,
            dayBase, dayBase, dayBase, dayBase,
            dayBase, dayBase, dayBase, dayBase,
            lowIsoParams
        )
        val beforeTexAmp = abs(dayGraded[0] - 0.50f)
        val afterTexAmp = abs(outLowIso[0] - 0.50f)
        assertTrue("Daylight micro-texture must be meaningfully restored ($beforeTexAmp -> $afterTexAmp)", afterTexAmp > beforeTexAmp * 1.25f)
        // Unused variable guard
        assertTrue(dimAvgGraded[0] > 0f)
    }

    @Test
    fun temporalController_eliminatesFlickerDuringAbruptSceneTransition() {
        val controller = PerceptualDepthController(minUpdateIntervalMs = 100L)
        val ratio = PerceptualDepthController.measurePostGradeMidtoneRatio(minContrastEdit())

        // Warmup on balanced outdoor scene
        var nowMs = 0L
        controller.update(balancedOutdoorGrid(), nowMs, ratio)
        var prevStrength = controller.currentParams.strength
        var maxStep = 0f

        // Sudden transition to dim high-ISO indoor with AE searching + slight frame jitter
        controller.updateSensorMetadata(
            iso = 2400,
            exposureTimeNs = 33_000_000L,
            aeState = AdaptiveShadowToneController.AE_STATE_SEARCHING
        )
        val stepHistory = mutableListOf<Float>()
        for (frame in 1..25) {
            nowMs += 100L
            val jitter = if (frame % 2 == 0) 0.01f else -0.01f
            val baseGrid = if (frame < 12) dimIndoorHighIsoGrid() else flatOvercastGrid()
            val jittered = baseGrid.copy(
                p10Luma = (baseGrid.p10Luma + jitter).coerceIn(0f, 1f),
                p90Luma = (baseGrid.p90Luma + jitter).coerceIn(0f, 1f)
            )
            val cur = controller.update(jittered, nowMs, ratio)
            val delta = abs(cur.strength - prevStrength)
            stepHistory.add(delta)
            maxStep = max(maxStep, delta)
            prevStrength = cur.strength
        }

        assertTrue("Single-tick strength jump must be rate-limited (<= 0.095), got $maxStep", maxStep <= 0.095f)
        assertTrue("Average frame-to-frame delta must be smooth (< 0.03), got ${stepHistory.average()}", stepHistory.average() < 0.03)
    }

    @Test
    fun benchmark_beforeVsAfterImageQualityAndPerformance() {
        val edit = minContrastEdit()
        val ratio = PerceptualDepthController.measurePostGradeMidtoneRatio(edit)
        val grid = balancedOutdoorGrid()
        val params = PerceptualDepthController.computeTargetParams(
            grid = grid,
            iso = 100,
            exposureTimeNs = 8_000_000L,
            postGradeMidtoneRatio = ratio
        )

        // Build a synthetic 256x144 multi-region cinema scene (sky, clouds, warm skin subject,
        // foliage, shadowed architecture, textured fabric, neutral gray ramp, sharp step edge).
        val w = 256
        val h = 144
        val preR = FloatArray(w * h)
        val preG = FloatArray(w * h)
        val preB = FloatArray(w * h)
        val preL = FloatArray(w * h)

        for (y in 0 until h) {
            val ny = y.toFloat() / (h - 1)
            for (x in 0 until w) {
                val nx = x.toFloat() / (w - 1)
                val idx = y * w + x
                val reliefWave = 0.09f * sin(nx * 20.0).toFloat() * cos(ny * 12.0).toFloat()
                val texWave = 0.035f * sin(x * 1.45).toFloat() * cos(y * 1.35).toFloat()
                var r: Float
                var g: Float
                var b: Float
                when {
                    // Sky + soft cloud relief
                    ny < 0.30f -> {
                        val cloud = (0.14f * max(0f, sin(nx * 9.0 + ny * 4.0).toFloat()))
                        r = 0.38f + cloud + reliefWave * 0.4f
                        g = 0.56f + cloud + reliefWave * 0.4f
                        b = 0.84f + cloud * 0.7f
                    }
                    // Warm portrait skin-tone subject with 3D facial cheek/brow curvature
                    nx in 0.34f..0.64f && ny in 0.30f..0.78f -> {
                        val dx = (nx - 0.49f) / 0.15f
                        val dy = (ny - 0.52f) / 0.24f
                        val sphere = sqrt(max(0f, 1f - dx * dx - dy * dy)) * 0.16f
                        r = 0.62f + sphere + reliefWave * 0.5f + texWave * 0.35f
                        g = 0.43f + sphere * 0.82f + reliefWave * 0.42f + texWave * 0.30f
                        b = 0.32f + sphere * 0.70f + reliefWave * 0.34f + texWave * 0.24f
                    }
                    // Shadowed foliage with rich micro-texture
                    nx < 0.34f -> {
                        r = 0.18f + reliefWave * 0.6f + texWave
                        g = 0.34f + reliefWave * 0.8f + texWave * 1.1f
                        b = 0.16f + reliefWave * 0.4f + texWave * 0.7f
                    }
                    // Sunlit textured architecture / stone wall
                    else -> {
                        val stepEdge = if (nx > 0.82f) 0.30f else 0f
                        r = 0.48f + stepEdge + reliefWave + texWave
                        g = 0.45f + stepEdge + reliefWave + texWave
                        b = 0.41f + stepEdge + reliefWave + texWave
                    }
                }
                preR[idx] = r.coerceIn(0f, 1f)
                preG[idx] = g.coerceIn(0f, 1f)
                preB[idx] = b.coerceIn(0f, 1f)
                preL[idx] = luma(preR[idx], preG[idx], preB[idx])
            }
        }

        // Baseline (BEFORE PDR): graded with minimum contrast (-1.0) only
        val baseR = FloatArray(w * h)
        val baseG = FloatArray(w * h)
        val baseB = FloatArray(w * h)
        val baseL = FloatArray(w * h)
        val outR = FloatArray(w * h)
        val outG = FloatArray(w * h)
        val outB = FloatArray(w * h)
        val outL = FloatArray(w * h)
        val tmp = FloatArray(3)

        val tBaseStart = System.nanoTime()
        for (i in 0 until w * h) {
            val g = VideoEditParams.applyToRgb(preR[i], preG[i], preB[i], edit)
            baseR[i] = g[0]
            baseG[i] = g[1]
            baseB[i] = g[2]
            baseL[i] = luma(g[0], g[1], g[2])
        }
        val baseMs = (System.nanoTime() - tBaseStart) / 1e6

        fun sampleL(x: Int, y: Int): Float =
            preL[y.coerceIn(0, h - 1) * w + x.coerceIn(0, w - 1)]

        // Warmup JIT
        for (i in 0 until 2000) {
            val x = i % w
            val y = i / w
            PerceptualDepthEngine.applyToRgb(
                baseR[i], baseG[i], baseB[i], preR[i], preG[i], preB[i],
                sampleL(x + 2, y), sampleL(x - 2, y), sampleL(x, y + 2), sampleL(x, y - 2),
                sampleL(x + 8, y + 8), sampleL(x - 8, y + 8), sampleL(x + 8, y - 8), sampleL(x - 8, y - 8),
                params, tmp
            )
        }

        // AFTER PDR (benchmark full frame)
        val tPdrStart = System.nanoTime()
        for (y in 0 until h) {
            for (x in 0 until w) {
                val i = y * w + x
                PerceptualDepthEngine.applyToRgb(
                    baseR[i], baseG[i], baseB[i],
                    preR[i], preG[i], preB[i],
                    sampleL(x + 1, y), sampleL(x - 1, y), sampleL(x, y + 1), sampleL(x, y - 1),
                    sampleL(x + 10, y + 10), sampleL(x - 10, y + 10), sampleL(x + 10, y - 10), sampleL(x - 10, y - 10),
                    params, tmp
                )
                outR[i] = tmp[0]
                outG[i] = tmp[1]
                outB[i] = tmp[2]
                outL[i] = luma(tmp[0], tmp[1], tmp[2])
            }
        }
        val pdrMs = (System.nanoTime() - tPdrStart) / 1e6

        // Measure 10 Hz controller update cost (1,000 iterations)
        val ctrl = PerceptualDepthController(minUpdateIntervalMs = 0L)
        val tCtrlStart = System.nanoTime()
        for (k in 0 until 1000) {
            ctrl.update(grid, k * 100L, ratio)
        }
        val ctrlUsPerTick = (System.nanoTime() - tCtrlStart) / 1000.0 / 1000.0

        // Compute objective image-quality metrics
        var preMesoEnergy = 0.0
        var baseMesoEnergy = 0.0
        var pdrMesoEnergy = 0.0
        var preTexEnergy = 0.0
        var baseTexEnergy = 0.0
        var pdrTexEnergy = 0.0
        var preChromaSum = 0.0
        var baseChromaSum = 0.0
        var pdrChromaSum = 0.0
        var skinHueErrBase = 0.0
        var skinHueErrPdr = 0.0
        var skinCount = 0
        var clipBase = 0
        var clipPdr = 0
        var meanBase = 0.0
        var meanPdr = 0.0
        var validCount = 0

        for (y in 4 until h - 4) {
            for (x in 4 until w - 4) {
                val i = y * w + x
                // Local mesoscopic gradient (4 px stride)
                val pM = abs(preL[i + 4] - preL[i - 4]) + abs(preL[i + 4 * w] - preL[i - 4 * w])
                val bM = abs(baseL[i + 4] - baseL[i - 4]) + abs(baseL[i + 4 * w] - baseL[i - 4 * w])
                val dM = abs(outL[i + 4] - outL[i - 4]) + abs(outL[i + 4 * w] - outL[i - 4 * w])
                preMesoEnergy += pM
                baseMesoEnergy += bM
                pdrMesoEnergy += dM

                // High-frequency micro-texture Laplacian (1 px stride)
                val pT = abs(4f * preL[i] - preL[i + 1] - preL[i - 1] - preL[i + w] - preL[i - w])
                val bT = abs(4f * baseL[i] - baseL[i + 1] - baseL[i - 1] - baseL[i + w] - baseL[i - w])
                val dT = abs(4f * outL[i] - outL[i + 1] - outL[i - 1] - outL[i + w] - outL[i - w])
                preTexEnergy += pT
                baseTexEnergy += bT
                pdrTexEnergy += dT

                preChromaSum += chromaMag(preR[i], preG[i], preB[i])
                baseChromaSum += chromaMag(baseR[i], baseG[i], baseB[i])
                pdrChromaSum += chromaMag(outR[i], outG[i], outB[i])

                val nx = x.toFloat() / (w - 1)
                val ny = y.toFloat() / (h - 1)
                if (nx in 0.36f..0.62f && ny in 0.34f..0.74f) {
                    val oh = hueAngleDeg(preR[i], preG[i], preB[i])
                    skinHueErrBase += angleDiffDeg(oh, hueAngleDeg(baseR[i], baseG[i], baseB[i]))
                    skinHueErrPdr += angleDiffDeg(oh, hueAngleDeg(outR[i], outG[i], outB[i]))
                    skinCount++
                }
                if (baseL[i] <= 0.002f || baseL[i] >= 0.998f) clipBase++
                if (outL[i] <= 0.002f || outL[i] >= 0.998f) clipPdr++
                meanBase += baseL[i]
                meanPdr += outL[i]
                validCount++
            }
        }

        val reliefGainPct = ((pdrMesoEnergy / baseMesoEnergy) - 1.0) * 100.0
        val texGainPct = ((pdrTexEnergy / baseTexEnergy) - 1.0) * 100.0
        val chromaGainPct = ((pdrChromaSum / baseChromaSum) - 1.0) * 100.0
        val baseHueMean = skinHueErrBase / max(1, skinCount)
        val pdrHueMean = skinHueErrPdr / max(1, skinCount)
        val meanShift = abs((meanPdr - meanBase) / validCount)
        val mpixPerSec = ((w * h) / 1e6) / (pdrMs / 1000.0)

        println(
            String.format(
                Locale.US,
                """
                === PDR BENCHMARK (contrast = -1.0 / 0%%, 256x144 synthetic cinema scene) ===
                User contrast setting: ${edit.contrast} (UNCHANGED)
                Midtone slope ratio (post/pre): %.3f
                PDR active params: str=%.2f relief=%.2f tex=%.2f chroma=%.2f sh=%.2f hi=%.2f noiseFloor=%.3f
                Mesoscopic 3D relief: pre=%.4f -> before=%.4f -> after=%.4f (%+.1f%% vs before)
                Micro-texture energy: pre=%.4f -> before=%.4f -> after=%.4f (%+.1f%% vs before)
                Opponent chroma mean: pre=%.4f -> before=%.4f -> after=%.4f (%+.1f%% vs before)
                Skin-tone mean hue drift: before=%.2f deg -> after=%.2f deg
                Added clipping pixels: before=%d -> after=%d (delta=%d)
                Global mean luma shift: %.4f (preserves user exposure/contrast target)
                CPU 10Hz controller cost: %.2f us/tick (0 extra YUV scan)
                Reference per-pixel throughput: %.2f Mpix/s (base=%.2f ms, pdr=%.2f ms)
                """.trimIndent(),
                ratio,
                params.strength, params.reliefGain, params.textureGain, params.chromaConstancy,
                params.shadowAnchor, params.highlightChar, params.noiseFloor,
                preMesoEnergy / validCount, baseMesoEnergy / validCount, pdrMesoEnergy / validCount, reliefGainPct,
                preTexEnergy / validCount, baseTexEnergy / validCount, pdrTexEnergy / validCount, texGainPct,
                preChromaSum / validCount, baseChromaSum / validCount, pdrChromaSum / validCount, chromaGainPct,
                baseHueMean, pdrHueMean,
                clipBase, clipPdr, clipPdr - clipBase,
                meanShift,
                ctrlUsPerTick,
                mpixPerSec, baseMs, pdrMs
            )
        )

        assertTrue("Expected measurable relief gain > +20%, got +$reliefGainPct%", reliefGainPct > 20.0)
        assertTrue("Expected measurable micro-texture gain > +18%, got +$texGainPct%", texGainPct > 18.0)
        assertTrue("Expected measurable chroma constancy recovery > +25%, got +$chromaGainPct%", chromaGainPct > 25.0)
        assertTrue("Expected skin-tone hue drift < 0.8 deg, got $pdrHueMean deg", pdrHueMean < 0.8)
        assertEquals("Expected zero added clipping", clipBase, clipPdr)
        assertTrue("Global mean luma must stay tightly anchored (< 0.02), got $meanShift", meanShift < 0.02)
    }

    @Test
    fun shaderAndPipelineContracts_wiredIdenticallyInPreviewAndRecordingPaths() {
        val candidates = listOf(
            File("src/main/java/com/example/camera/CustomVideoPipeline.kt"),
            File("app/src/main/java/com/example/camera/CustomVideoPipeline.kt")
        )
        val pipelineFile = candidates.firstOrNull { it.exists() }
            ?: error("Could not locate CustomVideoPipeline.kt from ${File(".").absolutePath}")
        val src = pipelineFile.readText()

        // Both fused 1-pass and blit 2-pass shaders must include the PDR GLSL library
        val includeCount = Regex("PerceptualDepthEngine\\.GLSL_PERCEPTUAL_DEPTH_FUNCTIONS")
            .findAll(src).count()
        assertEquals("Expected PDR GLSL library injected in both shaders", 2, includeCount)

        // Both shaders must call applyPerceptualDepth identically
        val applyCount = Regex("workRgb = applyPerceptualDepth\\(").findAll(src).count()
        assertEquals("Expected applyPerceptualDepth invoked in both fused and blit shaders", 2, applyCount)

        // Both draw passes must upload all 8 uniforms
        val uploadCount = Regex("uploadPerceptualDepthUniforms\\(").findAll(src).count()
        assertTrue("Expected uploadPerceptualDepthUniforms defined + called in both draw passes", uploadCount >= 3)

        // Resolution-invariant scaling across 1080p & 4K (and portrait/landscape)
        assertTrue(
            "Expected short-side / 1080.0 scaling in fused shader",
            src.contains("min(uFrameSize.x, uFrameSize.y) / 1080.0")
        )
        assertTrue(
            "Expected short-side / 1080.0 scaling in blit shader",
            src.contains("min(pdrWB, pdrHB) / 1080.0")
        )

        // Zero-cheat check: GLSL library must never reference or modify uEditContrast or uEditSaturation
        val glsl = PerceptualDepthEngine.GLSL_PERCEPTUAL_DEPTH_FUNCTIONS
        assertFalse("PDR shader must not touch uEditContrast", glsl.contains("uEditContrast"))
        assertFalse("PDR shader must not touch uEditSaturation", glsl.contains("uEditSaturation"))
        assertFalse("PDR shader must not touch uEditSharpness", glsl.contains("uEditSharpness"))
        assertFalse("PDR shader must use GLSL ES 1.00 safe pdrTanhApprox instead of tanh()", glsl.contains(" tanh("))
    }
}
