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
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Comprehensive verification and measurable before/after benchmark suite for **PDR v2**
 * (scene-anchored luminance poise, silky 2.0/24.0px optical relief, linear-light constant-purity
 * color separation, and skin-tone hue lock).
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

    private fun outdoorSkyShadowRooftopGrid(): SpatialSceneGrid =
        balancedOutdoorGrid().copy(
            p50Luma = 0.44f,
            skyHighlightRatio = 0.36f,
            shadowedSubjectRatio = 0.24f,
            skyShadowGap = 0.28f,
            isOutdoorSkyShadow = true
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
            regionMeans = FloatArray(12) { 0.12f + (it / 11f) * 0.34f },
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
        assertTrue("Expected measured midtone collapse ratio in (0.45..0.60), got $ratio", ratio in 0.45f..0.60f)

        val params = PerceptualDepthController.computeTargetParams(
            grid = balancedOutdoorGrid().copy(p50Luma = 0.50f),
            iso = 100,
            exposureTimeNs = 8_000_000L,
            postGradeMidtoneRatio = ratio
        )
        // Uniform mid-gray at pivot stays exact
        val rawMid = VideoEditParams.applyToRgb(0.50f, 0.50f, 0.50f, edit)
        val pdrMid = PerceptualDepthEngine.applyToRgb(
            rawMid[0], rawMid[1], rawMid[2],
            0.50f, 0.50f, 0.50f,
            0.50f, 0.50f, 0.50f, 0.50f,
            0.50f, 0.50f, 0.50f, 0.50f,
            params
        )
        assertEquals("Uniform mid-gray must stay unchanged", rawMid[0], pdrMid[0], 0.0005f)
        assertEquals("Zero R-G drift on neutral gray", 0f, abs(pdrMid[0] - pdrMid[1]), 0.0001f)
        assertEquals("Zero R-B drift on neutral gray", 0f, abs(pdrMid[0] - pdrMid[2]), 0.0001f)

        // Ensure minimum contrast (-1.0) remains genuinely softer than normal (0.0) across shadows/highlights
        val raw20 = VideoEditParams.applyToRgb(0.20f, 0.20f, 0.20f, edit)
        val pdr20 = PerceptualDepthEngine.applyToRgb(
            raw20[0], raw20[1], raw20[2],
            0.20f, 0.20f, 0.20f,
            0.20f, 0.20f, 0.20f, 0.20f,
            0.20f, 0.20f, 0.20f, 0.20f,
            params
        )
        val raw80 = VideoEditParams.applyToRgb(0.80f, 0.80f, 0.80f, edit)
        val pdr80 = PerceptualDepthEngine.applyToRgb(
            raw80[0], raw80[1], raw80[2],
            0.80f, 0.80f, 0.80f,
            0.80f, 0.80f, 0.80f, 0.80f,
            0.80f, 0.80f, 0.80f, 0.80f,
            params
        )
        assertTrue("Min contrast shadow must stay softer than normal 0.20 (got ${pdr20[0]})", pdr20[0] > 0.22f)
        assertTrue("Min contrast highlight must stay softer than normal 0.80 (got ${pdr80[0]})", pdr80[0] < 0.78f)
    }

    @Test
    fun normalBalancedSceneAtDefaultContrast_staysVirtuallyTransparent() {
        val params = PerceptualDepthController.computeTargetParams(
            grid = balancedOutdoorGrid(),
            iso = 100,
            exposureTimeNs = 8_000_000L,
            postGradeMidtoneRatio = 1.0f
        )
        assertTrue("Balanced normal scene should keep PDR near zero (got ${params.strength})", params.strength < 0.05f)
        val out = PerceptualDepthEngine.applyToRgb(
            0.48f, 0.56f, 0.72f,
            0.48f, 0.56f, 0.72f,
            0.48f, 0.48f, 0.48f, 0.48f,
            0.48f, 0.48f, 0.48f, 0.48f,
            params
        )
        assertEquals(0.48f, out[0], 0.004f)
        assertEquals(0.56f, out[1], 0.004f)
        assertEquals(0.72f, out[2], 0.004f)
    }

    @Test
    fun outdoorSkyShadowScene_isNotChokedByHdrDampAtMinimumContrast() {
        val ratio = PerceptualDepthController.measurePostGradeMidtoneRatio(minContrastEdit())
        val normalOutdoor = PerceptualDepthController.computeTargetParams(
            grid = balancedOutdoorGrid(),
            iso = 100,
            exposureTimeNs = 4_000_000L,
            postGradeMidtoneRatio = ratio
        )
        val skyShadowOutdoor = PerceptualDepthController.computeTargetParams(
            grid = outdoorSkyShadowRooftopGrid(),
            iso = 100,
            exposureTimeNs = 4_000_000L,
            postGradeMidtoneRatio = ratio
        )
        assertTrue(
            "Outdoor sky-shadow scene must NOT be choked (got ${skyShadowOutdoor.strength} vs ${normalOutdoor.strength})",
            skyShadowOutdoor.strength >= normalOutdoor.strength * 0.95f
        )
        assertTrue(
            "Outdoor sky-shadow chroma constancy must stay strong (got ${skyShadowOutdoor.chromaConstancy})",
            skyShadowOutdoor.chromaConstancy >= 0.85f
        )
        assertTrue(
            "Scene pivot adapts cleanly inside [0.42..0.58] (got ${skyShadowOutdoor.scenePivot})",
            skyShadowOutdoor.scenePivot in 0.42f..0.58f
        )
    }

    @Test
    fun neutralGrayRamp_isStrictlyMonotonicZeroDriftAcrossAllScenePivots() {
        val edit = minContrastEdit()
        val ratio = PerceptualDepthController.measurePostGradeMidtoneRatio(edit)
        val baseParams = PerceptualDepthController.computeTargetParams(
            grid = balancedOutdoorGrid(),
            iso = 100,
            exposureTimeNs = 8_000_000L,
            postGradeMidtoneRatio = ratio
        )

        for (pivot in listOf(0.42f, 0.46f, 0.50f, 0.54f, 0.58f)) {
            val params = baseParams.copy(scenePivot = pivot)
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
                assertEquals("Chroma drift at pivot=$pivot gray=$g", 0f, chromaMag(out[0], out[1], out[2]), 0.0001f)
                assertTrue("Non-monotonic output at pivot=$pivot gray=$g: prev=$prevOut cur=${out[0]}", out[0] > prevOut)
                prevOut = out[0]
                if (i == 0) assertEquals("Black endpoint exact", 0f, out[0], 0.0001f)
                if (i == 200) assertEquals("White endpoint exact", 1f, out[0], 0.0001f)
            }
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
            abs(afterChroma - beforeChroma) < 0.004f
        )
    }

    @Test
    fun sharpStepEdge_doorframeSilhouetteProducesZeroHaloAndZeroOvershoot() {
        val edit = minContrastEdit()
        val ratio = PerceptualDepthController.measurePostGradeMidtoneRatio(edit)
        val params = PerceptualDepthController.computeTargetParams(
            grid = outdoorSkyShadowRooftopGrid(),
            iso = 100,
            exposureTimeNs = 4_000_000L,
            postGradeMidtoneRatio = ratio
        )

        // Bright sky next to dark doorframe (0.90 vs 0.10)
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
        assertTrue("Bright-side halo must be virtually zero (< 0.003), got $brightHalo", brightHalo < 0.003f)

        // Dark doorframe next to bright sky (0.10 vs 0.90)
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
        assertTrue("Dark-side halo must be virtually zero (< 0.003), got $darkHalo", darkHalo < 0.003f)
    }

    @Test
    fun colorChart_skinRedsOrangesYellowsGreensBlues_preserveRichnessAndNaturalHues() {
        val edit = minContrastEdit()
        val ratio = PerceptualDepthController.measurePostGradeMidtoneRatio(edit)
        val params = PerceptualDepthController.computeTargetParams(
            grid = balancedOutdoorGrid().copy(p50Luma = 0.50f),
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
            val graded = VideoEditParams.applyToRgb(rgb[0], rgb[1], rgb[2], edit)
            val beforeChr = chromaMag(graded[0], graded[1], graded[2])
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
            assertTrue("$label must recover natural richness ($beforeChr -> $afterChr)", afterChr > beforeChr * 1.25f)
            assertTrue("$label hue drift must be < 1.0° (got $afterHueDrift°)", afterHueDrift < 1.0f)
        }

        val chromaticPatches = listOf(
            "Deep red" to floatArrayOf(0.68f, 0.14f, 0.14f),
            "Bright red" to floatArrayOf(0.88f, 0.22f, 0.19f),
            "Burnt orange" to floatArrayOf(0.82f, 0.38f, 0.14f),
            "Warm orange" to floatArrayOf(0.92f, 0.54f, 0.18f),
            "Amber yellow" to floatArrayOf(0.88f, 0.72f, 0.18f),
            "Lemon yellow" to floatArrayOf(0.94f, 0.88f, 0.28f),
            "Olive green" to floatArrayOf(0.36f, 0.44f, 0.22f),
            "Leaf green" to floatArrayOf(0.24f, 0.52f, 0.22f),
            "Dark moss" to floatArrayOf(0.16f, 0.26f, 0.14f),
            "Sky blue" to floatArrayOf(0.36f, 0.58f, 0.86f)
        )
        for ((label, rgb) in chromaticPatches) {
            val origHue = hueAngleDeg(rgb[0], rgb[1], rgb[2])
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
            assertTrue("$label must recover rich color ($beforeChr -> $afterChr)", afterChr > beforeChr * 1.25f)
            assertTrue("$label hue accuracy must improve or hold ($beforeHueDrift° -> $afterHueDrift°)", afterHueDrift <= beforeHueDrift + 0.15f)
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
            "Dim high-ISO grain must not be stretched (in=$inputGrainAmp, out=$outputGrainAmp)",
            outputGrainAmp <= inputGrainAmp + 0.002f
        )

        // Real daylight fabric/foliage texture (0.065) must stay gently enhanced (not crunchy)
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
        assertTrue("Daylight texture must gently improve without oversharpening ($beforeTexAmp -> $afterTexAmp)", afterTexAmp > beforeTexAmp * 1.05f && afterTexAmp < beforeTexAmp * 1.75f)
    }

    @Test
    fun temporalController_eliminatesFlickerDuringAbruptSceneTransition() {
        val controller = PerceptualDepthController(minUpdateIntervalMs = 100L)
        val ratio = PerceptualDepthController.measurePostGradeMidtoneRatio(minContrastEdit())

        var nowMs = 0L
        controller.update(balancedOutdoorGrid(), nowMs, ratio)
        var prevStrength = controller.currentParams.strength
        var maxStep = 0f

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
                    ny < 0.30f -> {
                        val cloud = (0.14f * max(0f, sin(nx * 9.0 + ny * 4.0).toFloat()))
                        r = 0.38f + cloud + reliefWave * 0.4f
                        g = 0.56f + cloud + reliefWave * 0.4f
                        b = 0.84f + cloud * 0.7f
                    }
                    nx in 0.34f..0.64f && ny in 0.30f..0.78f -> {
                        val dx = (nx - 0.49f) / 0.15f
                        val dy = (ny - 0.52f) / 0.24f
                        val sphere = sqrt(max(0f, 1f - dx * dx - dy * dy)) * 0.16f
                        r = 0.62f + sphere + reliefWave * 0.5f + texWave * 0.35f
                        g = 0.43f + sphere * 0.82f + reliefWave * 0.42f + texWave * 0.30f
                        b = 0.32f + sphere * 0.70f + reliefWave * 0.34f + texWave * 0.24f
                    }
                    nx < 0.34f -> {
                        r = 0.18f + reliefWave * 0.6f + texWave
                        g = 0.34f + reliefWave * 0.8f + texWave * 1.1f
                        b = 0.16f + reliefWave * 0.4f + texWave * 0.7f
                    }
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

        val baseR = FloatArray(w * h)
        val baseG = FloatArray(w * h)
        val baseB = FloatArray(w * h)
        val baseL = FloatArray(w * h)
        val outR = FloatArray(w * h)
        val outG = FloatArray(w * h)
        val outB = FloatArray(w * h)
        val outL = FloatArray(w * h)
        val tmp = FloatArray(3)

        for (i in 0 until w * h) {
            val g = VideoEditParams.applyToRgb(preR[i], preG[i], preB[i], edit)
            baseR[i] = g[0]
            baseG[i] = g[1]
            baseB[i] = g[2]
            baseL[i] = luma(g[0], g[1], g[2])
        }

        fun sampleL(x: Int, y: Int): Float =
            preL[y.coerceIn(0, h - 1) * w + x.coerceIn(0, w - 1)]

        val tStart = System.nanoTime()
        for (y in 0 until h) {
            for (x in 0 until w) {
                val i = y * w + x
                PerceptualDepthEngine.applyToRgb(
                    baseR[i], baseG[i], baseB[i],
                    preR[i], preG[i], preB[i],
                    sampleL(x + 2, y), sampleL(x - 2, y), sampleL(x, y + 2), sampleL(x, y - 2),
                    sampleL(x + 12, y + 12), sampleL(x - 12, y + 12), sampleL(x + 12, y - 12), sampleL(x - 12, y - 12),
                    params, tmp
                )
                outR[i] = tmp[0]
                outG[i] = tmp[1]
                outB[i] = tmp[2]
                outL[i] = luma(tmp[0], tmp[1], tmp[2])
            }
        }
        val pdrMs = (System.nanoTime() - tStart) / 1e6

        var baseMeso = 0.0
        var pdrMeso = 0.0
        var baseTex = 0.0
        var pdrTex = 0.0
        var baseChroma = 0.0
        var pdrChroma = 0.0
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
                baseMeso += abs(baseL[i + 4] - baseL[i - 4]) + abs(baseL[i + 4 * w] - baseL[i - 4 * w])
                pdrMeso += abs(outL[i + 4] - outL[i - 4]) + abs(outL[i + 4 * w] - outL[i - 4 * w])
                baseTex += abs(4f * baseL[i] - baseL[i + 1] - baseL[i - 1] - baseL[i + w] - baseL[i - w])
                pdrTex += abs(4f * outL[i] - outL[i + 1] - outL[i - 1] - outL[i + w] - outL[i - w])
                baseChroma += chromaMag(baseR[i], baseG[i], baseB[i])
                pdrChroma += chromaMag(outR[i], outG[i], outB[i])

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

        val reliefGainPct = ((pdrMeso / baseMeso) - 1.0) * 100.0
        val texGainPct = ((pdrTex / baseTex) - 1.0) * 100.0
        val chromaGainPct = ((pdrChroma / baseChroma) - 1.0) * 100.0
        val baseHueMean = skinHueErrBase / max(1, skinCount)
        val pdrHueMean = skinHueErrPdr / max(1, skinCount)
        val meanShift = abs((meanPdr - meanBase) / validCount)

        println(
            String.format(
                Locale.US,
                "PDR v2 BENCHMARK: relief=%+.1f%% tex=%+.1f%% chroma=%+.1f%% skinHue=%.2f°->%.2f° clipDelta=%d meanShift=%.4f pdrMs=%.2f",
                reliefGainPct, texGainPct, chromaGainPct, baseHueMean, pdrHueMean, clipPdr - clipBase, meanShift, pdrMs
            )
        )

        // Silky, natural gains (measurable depth + rich chroma, zero crunchy oversharpening)
        assertTrue("Expected natural relief gain in (+10%..+60%), got +$reliefGainPct%", reliefGainPct in 10.0..60.0)
        assertTrue("Expected natural texture fidelity gain in (+5%..+45%), got +$texGainPct%", texGainPct in 5.0..45.0)
        assertTrue("Expected strong linear chroma constancy recovery > +35%, got +$chromaGainPct%", chromaGainPct > 35.0)
        assertTrue("Expected skin-tone hue drift < 1.0 deg and improved vs before (before=$baseHueMean, after=$pdrHueMean)", pdrHueMean < 1.0 && pdrHueMean < baseHueMean)
        assertEquals("Expected zero added clipping", clipBase, clipPdr)
        assertTrue("Global mean luma must stay tightly anchored (< 0.025), got $meanShift", meanShift < 0.025)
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

        // Both fused 1-pass and blit 2-pass shaders must include & call PDR v2 identically
        assertEquals(2, Regex("PerceptualDepthEngine\\.GLSL_PERCEPTUAL_DEPTH_FUNCTIONS").findAll(src).count())
        assertEquals(2, Regex("workRgb = applyPerceptualDepth\\(").findAll(src).count())
        assertTrue(Regex("uploadPerceptualDepthUniforms\\(").findAll(src).count() >= 3)
        assertTrue("uPdrScenePivot must be looked up in both shaders", Regex("\"uPdrScenePivot\"").findAll(src).count() == 2)

        // Silky optical radii (2.0 / 24.0) scaled cleanly across 1080p & 4K
        assertTrue(src.contains("pdrTexel * (2.0 * pdrScale)"))
        assertTrue(src.contains("pdrTexel * (24.0 * pdrScale)"))
        assertTrue(src.contains("uTexelSize * (2.0 * pdrScaleB)"))
        assertTrue(src.contains("uTexelSize * (24.0 * pdrScaleB)"))

        // Pass order consistency: applyVideoEdit MUST run BEFORE applyAdaptiveLocalShadowRecovery in BOTH shaders
        val fusedStart = src.indexOf("private const val YUV_FUSED_FRAGMENT_SHADER")
        val fusedEnd = src.indexOf("private const val BLIT_VERTEX_SHADER")
        val fusedSrc = src.substring(fusedStart, fusedEnd)
        assertTrue(
            "Fused shader must run applyVideoEdit before applyAdaptiveLocalShadowRecovery",
            fusedSrc.indexOf("workRgb = applyVideoEdit(") < fusedSrc.indexOf("workRgb = applyAdaptiveLocalShadowRecovery(")
        )

        val blitStart = src.indexOf("private const val BLIT_LOG_LUT_FRAGMENT_SHADER")
        val blitSrc = src.substring(blitStart)
        assertTrue(
            "Blit shader must run applyVideoEdit before applyAdaptiveLocalShadowRecovery",
            blitSrc.indexOf("workRgb = applyVideoEdit(") < blitSrc.indexOf("workRgb = applyAdaptiveLocalShadowRecovery(")
        )
        assertTrue("Blit shader must compute local shadow avg from pre-edit pdrPreRgbB", blitSrc.contains("float blC = dot(pdrPreRgbB, lW);"))

        // Zero-cheat & GLSL ES 1.00 safety checks
        val glsl = PerceptualDepthEngine.GLSL_PERCEPTUAL_DEPTH_FUNCTIONS
        assertFalse(glsl.contains("uEditContrast"))
        assertFalse(glsl.contains("uEditSaturation"))
        assertFalse(glsl.contains("uEditSharpness"))
        assertFalse(glsl.contains(" tanh("))
        assertTrue(glsl.contains("csRec709ToLinear("))
        assertTrue(glsl.contains("csLinearToRec709("))
    }
}
