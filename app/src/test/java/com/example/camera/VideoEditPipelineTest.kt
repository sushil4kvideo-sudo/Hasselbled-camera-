package com.example.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class VideoEditPipelineTest {

    @Test
    fun neutralParams_areInactiveAndExactIdentity() {
        val neutral = VideoEditParams.NEUTRAL
        assertFalse(neutral.isActive)
        assertTrue(neutral.isNeutral)
        assertEquals(0, neutral.adjustedCount)

        val samples = listOf(
            floatArrayOf(0f, 0f, 0f),
            floatArrayOf(0.12f, 0.20f, 0.31f),
            floatArrayOf(0.50f, 0.50f, 0.50f),
            floatArrayOf(0.85f, 0.62f, 0.41f),
            floatArrayOf(1f, 1f, 1f)
        )
        samples.forEach { rgb ->
            val out = VideoEditParams.applyToRgb(rgb[0], rgb[1], rgb[2], neutral)
            assertEquals(rgb[0], out[0], 0f)
            assertEquals(rgb[1], out[1], 0f)
            assertEquals(rgb[2], out[2], 0f)
        }
        assertEquals(0f, VideoEditParams.computeSharpnessDelta(0.7f, 0.3f, 0.3f, 0.3f, 0.3f, 0f), 0f)
    }

    @Test
    fun eachToneAndColorParameter_producesExpectedPixelDirection() {
        // Contrast increases separation between shadows and highlights
        val hiContrast = VideoEditParams(contrast = 0.6f)
        val darkC = VideoEditParams.applyToRgb(0.25f, 0.25f, 0.25f, hiContrast)[0]
        val brightC = VideoEditParams.applyToRgb(0.75f, 0.75f, 0.75f, hiContrast)[0]
        assertTrue("Expected contrast to darken 0.25", darkC < 0.25f)
        assertTrue("Expected contrast to brighten 0.75", brightC > 0.75f)

        // Shadow lift raises dark tones significantly more than highlights
        val shadowLift = VideoEditParams(shadows = 0.7f)
        val darkLiftDelta = VideoEditParams.applyToRgb(0.15f, 0.15f, 0.15f, shadowLift)[0] - 0.15f
        val brightLiftDelta = VideoEditParams.applyToRgb(0.90f, 0.90f, 0.90f, shadowLift)[0] - 0.90f
        assertTrue("Expected Camera Pro shadow lift to raise darks", darkLiftDelta > 0.03f)
        assertTrue("Expected shadow lift to barely touch highlights", brightLiftDelta < 0.01f)

        // Shadow contrast matches normal contrast S-curve inside shadow region without lifting upper shadows
        val shContrast = VideoEditParams(shadowContrast = 0.8f)
        val deepSh = VideoEditParams.applyToRgb(0.12f, 0.12f, 0.12f, shContrast)[0]
        val upperSh = VideoEditParams.applyToRgb(0.32f, 0.32f, 0.32f, shContrast)[0]
        val normalAtDeep = VideoEditParams.applyToRgb(0.12f, 0.12f, 0.12f, VideoEditParams(contrast = 0.8f))[0]
        assertEquals("Expected shadow contrast to match normal contrast in deep shadows", normalAtDeep, deepSh, 1e-4f)
        assertTrue("Expected positive shadow contrast to deepen 0.32 like normal contrast", upperSh < 0.32f)

        // Tonality lifts midtones smoothly
        val tonality = VideoEditParams(tonality = 0.75f)
        val midUp = VideoEditParams.applyToRgb(0.50f, 0.50f, 0.50f, tonality)[0]
        assertTrue("Expected positive tonality to lift midtones", midUp > 0.60f)

        // Highlights recovery pulls bright areas down more than shadows
        val hiRec = VideoEditParams(highlights = -0.8f)
        val hiDelta = VideoEditParams.applyToRgb(0.88f, 0.88f, 0.88f, hiRec)[0] - 0.88f
        val lowDelta = VideoEditParams.applyToRgb(0.15f, 0.15f, 0.15f, hiRec)[0] - 0.15f
        assertTrue("Expected negative highlights to pull brights down", hiDelta < -0.15f)
        assertTrue("Expected negative highlights to barely affect shadows", kotlin.math.abs(lowDelta) < 0.02f)

        // Warmth boosts red and lowers blue
        val warm = VideoEditParams(warmth = 0.7f)
        val warmOut = VideoEditParams.applyToRgb(0.50f, 0.50f, 0.50f, warm)
        assertTrue("Expected warmth to raise red", warmOut[0] > 0.54f)
        assertTrue("Expected warmth to lower blue", warmOut[2] < 0.46f)

        // Saturation desaturates toward luma when negative and boosts chroma when positive
        val desat = VideoEditParams(saturation = -1.0f)
        val desatOut = VideoEditParams.applyToRgb(0.80f, 0.30f, 0.20f, desat)
        val boostOut = VideoEditParams.applyToRgb(0.80f, 0.30f, 0.20f, VideoEditParams(saturation = 0.6f))
        assertTrue("Expected desat to shrink R-B spread", (desatOut[0] - desatOut[2]) < 0.15f)
        assertTrue("Expected sat boost to widen R-B spread", (boostOut[0] - boostOut[2]) > 0.60f)
    }

    @Test
    fun sharpnessDelta_amplifiesLocalEdgesAndRespectsClamp() {
        val edgeDelta = VideoEditParams.computeSharpnessDelta(
            centerLuma = 0.60f,
            northLuma = 0.50f,
            southLuma = 0.50f,
            eastLuma = 0.50f,
            westLuma = 0.50f,
            sharpness = 0.5f
        )
        assertTrue("Expected positive unsharp delta on bright edge", edgeDelta > 0.08f)

        val flatDelta = VideoEditParams.computeSharpnessDelta(
            centerLuma = 0.50f,
            northLuma = 0.50f,
            southLuma = 0.50f,
            eastLuma = 0.50f,
            westLuma = 0.50f,
            sharpness = 1.0f
        )
        assertEquals(0f, flatDelta, 1e-6f)

        val clampedMax = VideoEditParams.computeSharpnessDelta(
            centerLuma = 1.0f,
            northLuma = 0.0f,
            southLuma = 0.0f,
            eastLuma = 0.0f,
            westLuma = 0.0f,
            sharpness = 1.0f
        )
        assertEquals(0.22f * 1.8f, clampedMax, 1e-5f)
    }

    @Test
    fun toneControlsPreserveChromaAndContrastUsesCameraProSCurve() {
        val red = 0.24f
        val green = 0.36f
        val blue = 0.52f

        val shadowContrast = VideoEditParams.applyToRgb(
            red, green, blue, VideoEditParams(shadowContrast = 0.65f)
        )
        assertEquals(red / green, shadowContrast[0] / shadowContrast[1], 0.002f)
        assertEquals(green / blue, shadowContrast[1] / shadowContrast[2], 0.002f)

        val tonality = VideoEditParams.applyToRgb(
            red, green, blue, VideoEditParams(tonality = 0.50f)
        )
        assertEquals(red / green, tonality[0] / tonality[1], 0.002f)
        assertEquals(green / blue, tonality[1] / tonality[2], 0.002f)

        val cameraProContrast = VideoEditParams.applyToRgb(
            0.25f, 0.25f, 0.25f, VideoEditParams(contrast = 0.60f)
        )[0]
        assertTrue("Camera Pro S-curve should deepen values below middle gray", cameraProContrast < 0.23f)
    }

    @Test
    fun shadowContrast_matchesNormalContrastInShadowsAndLeavesRestUntouched() {
        val amounts = listOf(-1.0f, -0.6f, 0.6f, 1.0f)
        val deepShadows = listOf(0.02f, 0.08f, 0.12f, 0.18f, 0.20f)
        val untouched = listOf(0.50f, 0.62f, 0.78f, 0.92f, 1.0f)

        for (amount in amounts) {
            val shParams = VideoEditParams(shadowContrast = amount)
            val normalParams = VideoEditParams(contrast = amount)

            // Exact 1:1 parity with normal Contrast inside deep shadows [0.0..0.20]
            for (v in deepShadows) {
                val shOut = VideoEditParams.applyToRgb(v, v, v, shParams)[0]
                val normOut = VideoEditParams.applyToRgb(v, v, v, normalParams)[0]
                assertEquals("shadowContrast=$amount at v=$v must match normal contrast", normOut, shOut, 1e-4f)
            }

            // Strictly zero difference on midtones & highlights [0.50..1.00]
            for (v in untouched) {
                val out = VideoEditParams.applyToRgb(v, v, v, shParams)
                assertEquals("shadowContrast=$amount must not alter r at $v", v, out[0], 0f)
                assertEquals("shadowContrast=$amount must not alter g at $v", v, out[1], 0f)
                assertEquals("shadowContrast=$amount must not alter b at $v", v, out[2], 0f)
            }

            // Strictly monotonic across [0.0..1.0] — no black-level inversion or banding
            var prev = -1f
            for (i in 0..200) {
                val v = i / 200f
                val out = VideoEditParams.applyToRgb(v, v, v, shParams)[0]
                assertTrue("Non-monotonic output for shadowContrast=$amount at $v ($out < $prev)", out >= prev)
                prev = out
            }
        }
    }

    @Test
    fun shadowContrastNegative_preventsOversaturationDampsColorNoiseAndPreservesTexture() {
        val softSh = VideoEditParams(shadowContrast = -0.8f)
        val softNorm = VideoEditParams(contrast = -0.8f)

        // Dark green pixel: old luma-scaling blew chroma spread up proportionally to luma (~2x-3x);
        // per-channel S-curve + chroma-noise guard lowers relative saturation and stays cleaner than normal Contrast.
        val r = 0.05f; val g = 0.12f; val b = 0.04f
        val shOut = VideoEditParams.applyToRgb(r, g, b, softSh)
        val normOut = VideoEditParams.applyToRgb(r, g, b, softNorm)
        val inputLuma = 0.2126f * r + 0.7152f * g + 0.0722f * b
        val shLuma = 0.2126f * shOut[0] + 0.7152f * shOut[1] + 0.0722f * shOut[2]
        val inputSpread = g - b
        val shSpread = shOut[1] - shOut[2]
        val normSpread = normOut[1] - normOut[2]
        val oldRatioSpread = inputSpread * (shLuma / inputLuma)
        val inputRelSat = inputSpread / inputLuma
        val shRelSat = shSpread / shLuma
        assertTrue(
            "Negative shadow contrast must lower relative saturation ($shRelSat vs input $inputRelSat)",
            shRelSat < inputRelSat
        )
        assertTrue(
            "Negative shadow contrast must avoid old luma-ratio chroma blow-up ($shSpread vs old $oldRatioSpread)",
            shSpread < oldRatioSpread * 0.85f
        )
        assertTrue(
            "Negative shadow contrast must stay cleaner than normal Contrast ($shSpread vs norm $normSpread)",
            shSpread <= normSpread
        )

        // Deep noisy color speckle gets damped below its raw input spread (0.060) instead of turning neon.
        val speckle = VideoEditParams.applyToRgb(0.06f, 0.03f, 0.09f, VideoEditParams(shadowContrast = -1.0f))
        val speckleNorm = VideoEditParams.applyToRgb(0.06f, 0.03f, 0.09f, VideoEditParams(contrast = -1.0f))
        val speckleSpread = speckle[2] - speckle[1]
        assertTrue(
            "Deep shadow color noise spread should be damped below input ($speckleSpread vs 0.060)",
            speckleSpread < 0.052f
        )
        assertTrue(
            "Deep shadow color noise spread should be far lower than normal Contrast ($speckleSpread vs ${speckleNorm[2] - speckleNorm[1]})",
            speckleSpread < (speckleNorm[2] - speckleNorm[1]) * 0.55f
        )

        // Real texture edge in lifted shadows stays crisper than flat noise.
        val edgeHi = VideoEditParams.applyToRgb(0.14f, 0.14f, 0.14f, softSh, localLumaAvg = 0.09f)[0]
        val edgeLo = VideoEditParams.applyToRgb(0.14f, 0.14f, 0.14f, softSh, localLumaAvg = 0.14f)[0]
        assertTrue("Real shadow edge should receive gated texture boost", edgeHi > edgeLo + 0.01f)

        // Tiny sub-threshold grain (delta 0.004) must NOT be amplified.
        val grainPx = VideoEditParams.applyToRgb(0.10f, 0.10f, 0.10f, softSh, localLumaAvg = 0.096f)[0]
        val flatPx = VideoEditParams.applyToRgb(0.10f, 0.10f, 0.10f, softSh, localLumaAvg = 0.10f)[0]
        assertEquals("Sub-threshold grain must be gated out", flatPx, grainPx, 0.0005f)
    }

    @Test
    fun highlightsNegative_dimsBrightAreasStronglyWithDetailAndNoMidtoneFlattening() {
        val hiMin = VideoEditParams(highlights = -1.0f)

        // Shadows and midtones [0.0..0.50] must remain bit-exact untouched (zero global flattening!).
        for (v in listOf(0.0f, 0.15f, 0.30f, 0.45f, 0.50f)) {
            val out = VideoEditParams.applyToRgb(v, v, v, hiMin)
            assertEquals("highlights=-1 must not flatten midtone/shadow at $v", v, out[0], 0f)
        }

        // Global highlight curve pulls peak white dramatically down while remaining strictly monotonic.
        val peak = VideoEditParams.computeHighlightCurveLuma(1.0f, -1.0f)
        assertTrue("Peak white must drop dramatically at highlights=-1 (got $peak)", peak <= 0.59f)
        var prev = -1f
        for (i in 0..200) {
            val l = i / 200f
            val y = VideoEditParams.computeHighlightCurveLuma(l, -1.0f)
            assertTrue("Highlight curve must stay strictly monotonic at $l ($y < $prev)", y >= prev)
            prev = y
        }

        // Broad bright region (e.g. blown sky/lamp) dims strongly when localLumaAvg is available.
        val broadBright = VideoEditParams.applyToRgb(0.95f, 0.95f, 0.95f, hiMin, localLumaAvg = 0.94f)[0]
        assertTrue("Broad bright region should dim deeply (got $broadBright)", broadBright <= 0.42f)

        // Local highlight micro-detail pops sharply instead of flattening to grey.
        val cloudEdge = VideoEditParams.applyToRgb(0.95f, 0.95f, 0.95f, hiMin, localLumaAvg = 0.85f)[0]
        val cloudBase = VideoEditParams.applyToRgb(0.85f, 0.85f, 0.85f, hiMin, localLumaAvg = 0.92f)[0]
        assertTrue(
            "Highlight micro-detail separation must be crisp ($cloudEdge vs $cloudBase)",
            cloudEdge - cloudBase > 0.30f
        )

        // Bright sunset/sky color retains rich relative chroma rather than turning muddy grey.
        val inputSkyLuma = 0.2126f * 0.72f + 0.7152f * 0.85f + 0.0722f * 1.0f
        val sky = VideoEditParams.applyToRgb(0.72f, 0.85f, 1.0f, hiMin, localLumaAvg = 0.88f)
        val skyLuma = 0.2126f * sky[0] + 0.7152f * sky[1] + 0.0722f * sky[2]
        val inputRelBlue = (1.0f - 0.72f) / inputSkyLuma
        val outRelBlue = (sky[2] - sky[0]) / skyLuma
        assertTrue(
            "Blue sky must retain relative blue chroma after highlight recovery ($outRelBlue vs $inputRelBlue)",
            outRelBlue >= inputRelBlue
        )
        assertTrue("Blue sky must stay distinctly blue after highlight recovery", sky[2] > sky[0] + 0.08f)
    }

    @Test
    fun formattingAndEpsilonSnapping_workAsExpected() {
        val updated = VideoEditParams.NEUTRAL
            .withParam(VideoEditParam.CONTRAST, 0.25f)
            .withParam(VideoEditParam.SHADOWS, -0.18f)
            .withParam(VideoEditParam.SHARPNESS, 0.35f)
            .withParam(VideoEditParam.WARMTH, 0.002f) // snaps to 0

        assertTrue(updated.isActive)
        assertEquals(3, updated.adjustedCount)
        assertEquals("+25", updated.formatValue(VideoEditParam.CONTRAST))
        assertEquals("-18", updated.formatValue(VideoEditParam.SHADOWS))
        assertEquals("35", updated.formatValue(VideoEditParam.SHARPNESS))
        assertEquals("0", updated.formatValue(VideoEditParam.WARMTH))

        val reset = updated.resetParam(VideoEditParam.CONTRAST)
        assertEquals(2, reset.adjustedCount)
        assertEquals("0", reset.formatValue(VideoEditParam.CONTRAST))
    }

    @Test
    fun sharedGpuPipeline_andFloatingUi_areWiredWithoutSeparatePipeline() {
        val pipelineSrc = readProjectFile("app/src/main/java/com/example/camera/CustomVideoPipeline.kt")
        assertTrue(pipelineSrc.contains("private const val GLSL_VIDEO_EDIT_FUNCTIONS"))
        assertTrue(pipelineSrc.contains("applyCameraProContrastSCurve"))
        assertTrue(pipelineSrc.contains("setVideoEditLumaPreservingChroma"))
        assertTrue(pipelineSrc.contains("applyCameraProShadowsHighlights"))
        assertFalse(pipelineSrc.contains("smoothstep(0.60, 0.05, lum)"))
        assertFalse(pipelineSrc.contains("0.20 + (toneLuma - 0.20)"))
        assertFalse(pipelineSrc.contains("smoothstep(0.005, 0.055, toneLuma)"))
        assertTrue(pipelineSrc.contains("smoothstep(0.20, 0.50, toneLuma)"))
        assertTrue(pipelineSrc.contains("fun updateVideoEdit(params: VideoEditParams)"))
        assertTrue(pipelineSrc.contains("GlLutPreviewView.GLSL_LOG_AND_LUT_FUNCTIONS + GLSL_VIDEO_EDIT_FUNCTIONS"))
        // Both fused single-pass and blit two-pass paths must invoke applyVideoEdit behind uEditEnabled gate
        val applyCalls = Regex("workRgb = applyVideoEdit\\(workRgb,").findAll(pipelineSrc).count()
        assertEquals("Expected applyVideoEdit in both fused and blit shaders", 2, applyCalls)
        assertTrue(pipelineSrc.contains("computeHighlightCurveLuma("))
        val sharpCalls = Regex("uEditSharpness > 0\\.005").findAll(pipelineSrc).count()
        assertEquals("Expected software sharpness in both fused and blit shaders", 2, sharpCalls)
        val uploadCalls = Regex("uploadVideoEditUniforms\\(").findAll(pipelineSrc).count()
        assertTrue("Expected uploadVideoEditUniforms called in both draw passes", uploadCalls >= 3)

        val engineSrc = readProjectFile("app/src/main/java/com/example/camera/CameraEngine.kt")
        assertTrue(engineSrc.contains("fun updateVideoEdit(state: CameraUiState)"))
        assertTrue(engineSrc.contains("yuvVideoPipeline.updateVideoEdit("))
        val passCalls = Regex("videoEdit = if \\(state\\.isYuvVideoActive\\) state\\.videoEdit else VideoEditParams\\.NEUTRAL")
            .findAll(engineSrc).count()
        assertEquals("Expected videoEdit passed into both preview and recording", 2, passCalls)

        // Ensure videoEdit is NOT part of the YUV preview rebind key so sliding stays glitch-free
        val keyFnMatch = Regex("private fun buildYuvPreviewProcessingKey[\\s\\S]*?\\n    \\}").find(engineSrc)
        if (keyFnMatch != null) {
            assertFalse(
                "videoEdit must not trigger camera session rebind",
                keyFnMatch.value.contains("videoEdit")
            )
        }

        val panelsSrc = readProjectFile("app/src/main/java/com/example/ui/components/FloatingPanels.kt")
        assertTrue(panelsSrc.contains("testTag = \"quick_video_edit\""))
        assertTrue(panelsSrc.contains("stabItem, gridItem, audioItem, videoEditItem"))
        assertTrue(panelsSrc.contains("VideoEditControlsContent("))
        assertTrue(panelsSrc.contains("showVideoEditControls = true"))
        assertTrue(panelsSrc.contains("onInlinePickerExpandedChanged?.invoke(expandedItemKey != null || showVideoEditControls)"))

        val screenSrc = readProjectFile("app/src/main/java/com/example/ui/screens/CameraScreen.kt")
        assertFalse(screenSrc.contains("VideoEditFloatingButton("))
        assertFalse(screenSrc.contains("VideoEditFloatingPanel("))
        assertFalse(screenSrc.contains("ActivePanel.VIDEO_EDIT_PANEL"))
        assertTrue(screenSrc.contains("cameraEngine.updateVideoEdit(state)"))
        assertTrue(screenSrc.contains("onVideoEditParamChange = viewModel::setVideoEditParam"))
        assertTrue(screenSrc.contains("onVideoEditResetParam = viewModel::resetVideoEditParam"))
        assertTrue(screenSrc.contains("onVideoEditResetAll = viewModel::resetAllVideoEdit"))
    }

    private fun readProjectFile(relativePath: String): String {
        val candidates = listOf(
            File(relativePath),
            File("..", relativePath)
        )
        val file = candidates.firstOrNull { it.exists() }
            ?: error("Could not locate $relativePath from ${File(".").absolutePath}")
        return file.readText()
    }
}
