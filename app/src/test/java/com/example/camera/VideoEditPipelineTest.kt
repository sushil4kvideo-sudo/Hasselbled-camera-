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
        assertTrue("Expected shadow lift to raise darks without a harsh wash", darkLiftDelta > 0.03f)
        assertTrue("Expected shadow lift to barely touch highlights", brightLiftDelta < 0.01f)

        // Shadow contrast increases separation inside shadow region
        val shContrast = VideoEditParams(shadowContrast = 0.8f)
        val deepSh = VideoEditParams.applyToRgb(0.12f, 0.12f, 0.12f, shContrast)[0]
        val upperSh = VideoEditParams.applyToRgb(0.32f, 0.32f, 0.32f, shContrast)[0]
        assertTrue("Expected shadow contrast to deepen 0.12", deepSh < 0.12f)
        assertTrue("Expected shadow contrast to raise 0.32", upperSh > 0.32f)

        // Tonality lifts midtones smoothly
        val tonality = VideoEditParams(tonality = 0.75f)
        val midUp = VideoEditParams.applyToRgb(0.50f, 0.50f, 0.50f, tonality)[0]
        assertTrue("Expected Camera Pro BasicTone to lift midtones gently", midUp > 0.53f && midUp < 0.57f)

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

        val softenDelta = VideoEditParams.computeSharpnessDelta(
            centerLuma = 0.60f,
            northLuma = 0.50f,
            southLuma = 0.50f,
            eastLuma = 0.50f,
            westLuma = 0.50f,
            sharpness = -1.0f
        )
        assertTrue("Negative Camera Pro sharpness must soften bright detail", softenDelta < 0f)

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
        assertEquals((0.22f - 0.005f) * 2f, clampedMax, 1e-5f)
    }

    @Test
    fun cameraProContrastAndTonality_preserveNeutralPointsAndChroma() {
        val contrast = VideoEditParams(contrast = 1f)
        assertEquals(0f, VideoEditParams.applyToRgb(0f, 0f, 0f, contrast)[0], 1e-6f)
        assertEquals(0.5f, VideoEditParams.applyToRgb(0.5f, 0.5f, 0.5f, contrast)[0], 1e-6f)
        assertEquals(1f, VideoEditParams.applyToRgb(1f, 1f, 1f, contrast)[0], 1e-6f)

        val brightTone = VideoEditParams(tonality = 0.75f)
        val input = VideoEditParams.applyToRgb(0.80f, 0.30f, 0.20f, brightTone)
        assertEquals(0.80f / 0.30f, input[0] / input[1], 0.01f)
        assertEquals(0.30f / 0.20f, input[1] / input[2], 0.01f)

        val darkTone = VideoEditParams(tonality = -0.75f)
        val outputLuma = VideoEditParams.applyToRgb(0.80f, 0.30f, 0.20f, brightTone)
            .let { 0.2126f * it[0] + 0.7152f * it[1] + 0.0722f * it[2] }
        val inputLuma = 0.2126f * 0.80f + 0.7152f * 0.30f + 0.0722f * 0.20f
        val darkOutput = VideoEditParams.applyToRgb(0.80f, 0.30f, 0.20f, darkTone)
            .let { 0.2126f * it[0] + 0.7152f * it[1] + 0.0722f * it[2] }
        assertTrue("Positive tonality should lift", outputLuma > inputLuma)
        assertTrue("Negative tonality should lower", darkOutput < inputLuma)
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
        assertEquals("+35", updated.formatValue(VideoEditParam.SHARPNESS))
        assertEquals("0", updated.formatValue(VideoEditParam.WARMTH))

        val reset = updated.resetParam(VideoEditParam.CONTRAST)
        assertEquals(2, reset.adjustedCount)
        assertEquals("0", reset.formatValue(VideoEditParam.CONTRAST))
    }

    @Test
    fun sharedGpuPipeline_andFloatingUi_areWiredWithoutSeparatePipeline() {
        val pipelineSrc = readProjectFile("app/src/main/java/com/example/camera/CustomVideoPipeline.kt")
        assertTrue(pipelineSrc.contains("private const val GLSL_VIDEO_EDIT_FUNCTIONS"))
        assertTrue(pipelineSrc.contains("applyVideoContrastSCurve"))
        assertTrue(pipelineSrc.contains("applyVideoBasicTone"))
        assertTrue(pipelineSrc.contains("1.0 + amount * 0.5"))
        assertTrue(pipelineSrc.contains("applyVideoContrastSCurve(c, uEditContrast)"))
        assertFalse("Reversed-edge smoothstep is undefined in GLSL", pipelineSrc.contains("smoothstep(0.60, 0.05"))
        assertTrue(pipelineSrc.contains("fun updateVideoEdit(params: VideoEditParams)"))
        assertTrue(pipelineSrc.contains("GlLutPreviewView.GLSL_LOG_AND_LUT_FUNCTIONS + GLSL_VIDEO_EDIT_FUNCTIONS"))
        // Both fused single-pass and blit two-pass paths must invoke applyVideoEdit behind uEditEnabled gate
        val applyCalls = Regex("workRgb = applyVideoEdit\\(workRgb\\)").findAll(pipelineSrc).count()
        assertEquals("Expected applyVideoEdit in both fused and blit shaders", 2, applyCalls)
        val sharpCalls = Regex("abs\\(uEditSharpness\\) > 0\\.005").findAll(pipelineSrc).count()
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
