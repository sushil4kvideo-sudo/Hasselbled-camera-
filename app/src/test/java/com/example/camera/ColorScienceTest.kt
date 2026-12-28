package com.example.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

class ColorScienceTest {

    @Test
    fun ciede2000_matchesSharmaWuDalalReferencePairs() {
        // Published test pairs from Sharma, Wu, Dalal (2005), Color Research & Application 30(1)
        data class PairCase(
            val l1: Float, val a1: Float, val b1: Float,
            val l2: Float, val a2: Float, val b2: Float,
            val expected: Float
        )
        val cases = listOf(
            PairCase(50.0000f, 2.6772f, -79.7751f, 50.0000f, 0.0000f, -82.7485f, 2.0425f),
            PairCase(50.0000f, 3.1571f, -77.2803f, 50.0000f, 0.0000f, -82.7485f, 2.8615f),
            PairCase(50.0000f, 2.8361f, -74.0200f, 50.0000f, 0.0000f, -82.7485f, 3.4412f),
            PairCase(50.0000f, -1.3802f, -84.2814f, 50.0000f, 0.0000f, -82.7485f, 1.0000f),
            PairCase(50.0000f, 0.0000f, 0.0000f, 50.0000f, -1.0000f, 2.0000f, 2.3669f),
            PairCase(50.0000f, 2.5000f, 0.0000f, 73.0000f, 25.0000f, -18.0000f, 27.1492f),
            PairCase(60.2574f, -34.0099f, 36.2677f, 60.4626f, -34.1751f, 39.4387f, 1.2644f),
            PairCase(63.0109f, -31.0961f, -5.8663f, 62.8187f, -29.7946f, -4.0864f, 1.2630f),
            PairCase(2.0776f, 0.0795f, -1.1350f, 0.9033f, -0.0636f, -0.5514f, 0.9082f)
        )
        for (c in cases) {
            val actual = ColorAccuracyAnalyzer.deltaE2000(
                ColorAccuracyAnalyzer.LabColor(c.l1, c.a1, c.b1),
                ColorAccuracyAnalyzer.LabColor(c.l2, c.a2, c.b2)
            )
            assertEquals("CIEDE2000 mismatch for expected ${c.expected}", c.expected, actual, 5e-3f)
        }
    }

    @Test
    fun colorChecker24_roundTripAcrossBt709Bt601AndBt2020_isAccurate() {
        for (matrix in listOf(ColorScience.MATRIX_BT709, ColorScience.MATRIX_BT601, ColorScience.MATRIX_BT2020)) {
            val report = ColorAccuracyAnalyzer.evaluateChart(ColorAccuracyAnalyzer.COLOR_CHECKER_24) { r, g, b ->
                val yuv = ColorScience.rgbToYuv(r, g, b, matrixMode = matrix, rangeLimited = true)
                // Simulate 8-bit plane quantization exactly as Camera2 YUV_420_888 delivers
                val qy = (yuv[0] * 255f).roundToInt().coerceIn(0, 255) / 255f
                val qu = ((yuv[1] + 0.5f) * 255f).roundToInt().coerceIn(0, 255) / 255f - 0.5f
                val qv = ((yuv[2] + 0.5f) * 255f).roundToInt().coerceIn(0, 255) / 255f - 0.5f
                ColorScience.yuvToRgb(qy, qu, qv, matrixMode = matrix, rangeLimited = true)
            }
            val label = ColorScience.matrixLabel(matrix)
            assertTrue("$label mean dE00 too high: ${report.meanDeltaE00}", report.meanDeltaE00 < 1.2f)
            assertTrue("$label max dE00 too high: ${report.maxDeltaE00}", report.maxDeltaE00 < 3.0f)
            assertTrue("$label red/orange mean dE00 too high: ${report.redOrangeMeanDeltaE00}", report.redOrangeMeanDeltaE00 < 1.2f)
            assertTrue("$label neutral max chroma too high: ${report.neutralMaxChroma}", report.neutralMaxChroma < 1.5f)
            assertEquals("$label should clip zero patches", 0, report.clippedPatchCount)
        }
    }

    @Test
    fun bt601DecodedAsBt709_reproducesRedPopAndOrangeToRedShift_whileMatchedMatrixFixesIt() {
        val orange = floatArrayOf(0.84f, 0.49f, 0.17f) // ColorChecker Orange
        val yuv601 = ColorScience.rgbToYuv(orange[0], orange[1], orange[2], ColorScience.MATRIX_BT601, true)
        val wrong = ColorScience.yuvToRgb(yuv601[0], yuv601[1], yuv601[2], ColorScience.MATRIX_BT709, true)
        val right = ColorScience.yuvToRgb(yuv601[0], yuv601[1], yuv601[2], ColorScience.MATRIX_BT601, true)

        val wrongDe = ColorAccuracyAnalyzer.deltaE2000(
            ColorAccuracyAnalyzer.srgbToLab(orange[0], orange[1], orange[2]),
            ColorAccuracyAnalyzer.srgbToLab(wrong[0], wrong[1], wrong[2])
        )
        val rightDe = ColorAccuracyAnalyzer.deltaE2000(
            ColorAccuracyAnalyzer.srgbToLab(orange[0], orange[1], orange[2]),
            ColorAccuracyAnalyzer.srgbToLab(right[0], right[1], right[2])
        )

        assertTrue("Mismatch must inflate red channel on orange (${wrong[0]} vs ${orange[0]})", wrong[0] > orange[0] + 0.03f)
        assertTrue("Mismatch dE00 ($wrongDe) must be severely worse than matched ($rightDe)", wrongDe > 2.0f && rightDe < 0.05f)
    }

    @Test
    fun redOrangeYellowShadeRamp_preservesMonotonicHueSeparationAndDistinctShades() {
        val ramp = ColorAccuracyAnalyzer.RED_ORANGE_YELLOW_SHADE_RAMP
        val decoded = ramp.map { p ->
            val yuv = ColorScience.rgbToYuv(p.r, p.g, p.b, ColorScience.MATRIX_BT709, rangeLimited = true)
            ColorScience.yuvToRgb(yuv[0], yuv[1], yuv[2], ColorScience.MATRIX_BT709, rangeLimited = true)
        }
        // Adjacent shades must remain clearly distinguishable (Delta E 2000 >= 8.0 on this ramp)
        for (i in 0 until decoded.size - 1) {
            val labA = ColorAccuracyAnalyzer.srgbToLab(decoded[i][0], decoded[i][1], decoded[i][2])
            val labB = ColorAccuracyAnalyzer.srgbToLab(decoded[i + 1][0], decoded[i + 1][1], decoded[i + 1][2])
            val de = ColorAccuracyAnalyzer.deltaE2000(labA, labB)
            assertTrue(
                "Adjacent shades ${ramp[i].name} vs ${ramp[i + 1].name} collapsed (dE00=$de)",
                de >= 8.0f
            )
        }
        // Hue angles from True Red -> Red-Orange -> Pure Orange -> Warm Amber -> Pure Yellow must increase strictly
        val hueIndices = listOf(2, 4, 5, 6, 7)
        var prevHue = Float.NEGATIVE_INFINITY
        for (idx in hueIndices) {
            val px = decoded[idx]
            val hue = ColorScience.computeHueAngleDegrees(px[0], px[1], px[2])
            assertTrue("Expected strictly increasing hue at ${ramp[idx].name}: $hue vs $prevHue", hue > prevHue + 4f)
            prevHue = hue
        }
    }

    @Test
    fun softGamutCompress_isBitExactInGamut_andPreservesHueOnBrightRedHighlight() {
        // In-gamut pixel must be bit-exact untouched
        val exact = ColorScience.softGamutCompressRgb(0.73f, 0.24f, 0.19f)
        assertEquals(0.73f, exact[0], 0f)
        assertEquals(0.24f, exact[1], 0f)
        assertEquals(0.19f, exact[2], 0f)

        // Super-white reddish-orange excursion: R exceeds 1.0
        val src = floatArrayOf(1.28f, 0.42f, 0.12f)
        val soft = ColorScience.softGamutCompressRgb(src[0], src[1], src[2])
        val hard = floatArrayOf(src[0].coerceIn(0f, 1f), src[1].coerceIn(0f, 1f), src[2].coerceIn(0f, 1f))

        // Vectorscope / linear RGB ratio hue angle compared against unclipped source
        val targetHue = hueAngleFromRawRgb(src[0], src[1], src[2])
        val softHue = hueAngleFromRawRgb(soft[0], soft[1], soft[2])
        val hardHue = hueAngleFromRawRgb(hard[0], hard[1], hard[2])

        val softDrift = abs(ColorAccuracyAnalyzer.shortestSignedHueDiff(softHue, targetHue))
        val hardDrift = abs(ColorAccuracyAnalyzer.shortestSignedHueDiff(hardHue, targetHue))
        assertTrue(
            "Soft gamut compression hue drift ($softDrift°) must be far smaller than hard clip ($hardDrift°)",
            softDrift < 0.2f && hardDrift > 4.0f
        )
    }

    @Test
    fun builtInNaturalAndCleanLuts_areNeutralWithoutRedChannelBoost() {
        val neutralId = listOf(
            LutRepository.ID_NATURAL_COLOR,
            LutRepository.ID_REC709_CLEAN,
            LutRepository.ID_OLOG_TO_709,
            LutRepository.ID_PROLOG_TO_709
        )
        for (id in neutralId) {
            val lut = BuiltInLuts.generate(id, size = 17)!!
            // Check neutral diagonal (R == G == B) stays strictly neutral across the entire ramp
            for (i in 0 until lut.size) {
                val idx = (i * lut.size * lut.size + i * lut.size + i) * 3
                val r = lut.rgbData[idx]
                val g = lut.rgbData[idx + 1]
                val b = lut.rgbData[idx + 2]
                assertEquals("$id R-G neutral cast at step $i", g, r, 1e-4f)
                assertEquals("$id B-G neutral cast at step $i", g, b, 1e-4f)
            }
        }
        // Natural Color must not artificially inflate red relative to green on warm orange input
        val nat = BuiltInLuts.generate(LutRepository.ID_NATURAL_COLOR, size = 17)!!
        val orangeOut = sampleNearest(nat, 0.85f, 0.50f, 0.15f)
        val inRatio = 0.85f / 0.50f
        val outRatio = orangeOut[0] / orangeOut[1]
        assertTrue("Natural Color LUT must not inflate R/G ratio heavily ($outRatio vs $inRatio)", outRatio <= inRatio + 0.08f)
    }

    @Test
    fun linearWbTrim_preservesOrangeHueBetterThanGammaTrim() {
        val orange = floatArrayOf(0.88f, 0.42f, 0.14f)
        val linTrim = ColorScience.applyLinearRgbGain(orange[0], orange[1], orange[2], 1.15f, 1.0f, 0.88f)
        assertTrue("All output channels stay in [0, 1]", linTrim.all { it in 0f..1f })
        assertTrue("Orange must remain clearly orange (R > G > B)", linTrim[0] > linTrim[1] && linTrim[1] > linTrim[2])

        val gains3000 = ColorScience.kelvinToLinearRggbGains(3000)
        val gains6500 = ColorScience.kelvinToLinearRggbGains(6500)
        assertTrue("Tungsten 3000K needs lower R gain than daylight 6500K", gains3000[0] < gains6500[0])
        assertTrue("Tungsten 3000K needs higher B gain than daylight 6500K", gains3000[3] > gains6500[3])
        assertEquals(1.0f, gains6500[1], 1e-5f)
        assertEquals(1.0f, gains6500[2], 1e-5f)
    }

    @Test
    fun paradeVectorscopeAndWaveformAnalyzers_reportExpectedMetrics() {
        val pixels = listOf(
            floatArrayOf(0.0f, 0.0f, 0.0f),
            floatArrayOf(0.5f, 0.5f, 0.5f),
            floatArrayOf(1.0f, 0.2f, 0.2f)
        )
        val parade = ColorAccuracyAnalyzer.analyzeRgbParade(pixels)
        assertEquals(1f / 3f, parade.rClipHighFraction, 1e-4f)
        assertEquals(0f, parade.gClipHighFraction, 1e-4f)
        assertEquals(0f, parade.bClipHighFraction, 1e-4f)

        val wave = ColorAccuracyAnalyzer.analyzeWaveform(pixels)
        assertEquals(0f, wave.minIre, 0.1f)
        assertEquals(1f / 3f, wave.clipBlackFraction, 1e-4f)

        val redVec = ColorAccuracyAnalyzer.toVectorscopeSample(0.85f, 0.15f, 0.15f)
        val orangeVec = ColorAccuracyAnalyzer.toVectorscopeSample(0.90f, 0.45f, 0.12f)
        val hueSep = abs(ColorAccuracyAnalyzer.shortestSignedHueDiff(redVec.angleDeg, orangeVec.angleDeg))
        assertTrue("Red and orange must separate cleanly on vectorscope (sep=$hueSep°)", hueSep > 15f)
    }

    @Test
    fun shaderAndEncoderContracts_preventBt2020MislabelingAndRangeMismatch() {
        val glPreview = readProjectFile("app/src/main/java/com/example/camera/GlLutPreviewView.kt")
        assertTrue(
            "applyLogCurve must convert Rec.709 -> BT.2020 even when logMode == 0",
            glPreview.contains("if (logMode == 0 && useBt2020 <= 0.5) return rec709Rgb;")
        )
        assertTrue(
            "applyLogCurve must re-encode BT.2020 linear SDR via linearToRec709 when logMode == 0",
            glPreview.contains("return linearToRec709(lin);")
        )

        val pipeline = readProjectFile("app/src/main/java/com/example/camera/CustomVideoPipeline.kt")
        assertTrue("Pipeline must decode BT.2020 DataSpace", pipeline.contains("ColorScience.MATRIX_BT2020"))
        assertTrue("Pipeline must use hue-preserving gamut compression", pipeline.contains("softGamutCompressRgb("))
        assertTrue("Pipeline must apply transition/WB gain in linear light", pipeline.contains("applyLinearRgbGainCs("))
        assertTrue("8-bit AVC Rec.709 encoder must tag COLOR_RANGE_LIMITED", pipeline.contains("MediaFormat.COLOR_RANGE_LIMITED"))
        assertFalse("Old 8-bit AVC FULL-range tag must be removed", pipeline.contains("MediaFormat.COLOR_RANGE_FULL"))
        assertFalse("Artificial 1.12x highlight saturation boost must be removed", pipeline.contains("mix(1.0, 1.12, hiMask"))

        val nativeRec = readProjectFile("app/src/main/java/com/example/camera/NativeCamera2VideoRecorder.kt")
        assertTrue("Native recorder must declare BT.709 color standard", nativeRec.contains("MediaFormat.COLOR_STANDARD_BT709"))
        assertTrue("Native recorder must declare limited color range", nativeRec.contains("MediaFormat.COLOR_RANGE_LIMITED"))

        val camEngine = readProjectFile("app/src/main/java/com/example/camera/CameraEngine.kt")
        assertTrue(
            "Manual WB must always supply COLOR_CORRECTION_TRANSFORM",
            camEngine.split("CaptureRequest.COLOR_CORRECTION_TRANSFORM").size - 1 >= 2
        )
    }

    private fun hueAngleFromRawRgb(r: Float, g: Float, b: Float): Float {
        val x = 1.7320508f * (g - b)
        val y = 2f * r - g - b
        var deg = Math.toDegrees(kotlin.math.atan2(x.toDouble(), y.toDouble())).toFloat()
        if (deg < 0f) deg += 360f
        return deg
    }

    private fun sampleNearest(lut: Lut3DData, r: Float, g: Float, b: Float): FloatArray {
        val n = lut.size
        val ri = (r.coerceIn(0f, 1f) * (n - 1)).roundToInt()
        val gi = (g.coerceIn(0f, 1f) * (n - 1)).roundToInt()
        val bi = (b.coerceIn(0f, 1f) * (n - 1)).roundToInt()
        val idx = (bi * n * n + gi * n + ri) * 3
        return floatArrayOf(lut.rgbData[idx], lut.rgbData[idx + 1], lut.rgbData[idx + 2])
    }

    private fun readProjectFile(relativePath: String): String {
        val candidates = listOf(File(relativePath), File("..", relativePath))
        return candidates.firstOrNull { it.exists() }?.readText()
            ?: error("Could not locate $relativePath from ${File(".").absolutePath}")
    }
}
