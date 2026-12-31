package com.example.camera

import android.content.Context
import android.hardware.camera2.CaptureRequest
import androidx.test.core.app.ApplicationProvider
import com.example.data.SettingsRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VideoDetailAndStabilizationTest {

    private fun resolveSourceFile(relativePath: String): File {
        val candidates = listOf(
            File(relativePath),
            File("app/$relativePath"),
            File("../$relativePath")
        )
        return candidates.firstOrNull { it.exists() }
            ?: error("Could not locate source file: $relativePath (cwd=${File(".").absolutePath})")
    }

    @Test
    fun sharpness_producesMeasurableMonotonicEdgeGainWithoutHalos() {
        // Real edge pixel: center slightly brighter than surrounding average.
        val center = 0.60f
        val neighbors = floatArrayOf(0.45f, 0.45f, 0.55f, 0.55f, 0.46f, 0.54f, 0.47f, 0.53f)

        val outMin = VideoEditParams.computeAntiHaloSharpenedLuma(center, neighbors, sharpness = 0f)
        val outMed = VideoEditParams.computeAntiHaloSharpenedLuma(center, neighbors, sharpness = 0.5f)
        val outMax = VideoEditParams.computeAntiHaloSharpenedLuma(center, neighbors, sharpness = 1.0f)

        assertEquals("sharpness=0 must be an exact passthrough", center, outMin, 1e-6f)
        assertTrue("medium sharpness ($outMed) must visibly boost edge over min ($outMin)", outMed > outMin + 0.05f)
        assertTrue("max sharpness ($outMax) must exceed medium ($outMed)", outMax > outMed + 0.02f)

        // Anti-halo bound check: output must stay strictly within local [minN - margin, maxN + margin].
        val strongEdgeCenter = 0.85f
        val strongEdgeNeighbors = floatArrayOf(0.15f, 0.15f, 0.15f, 0.85f, 0.15f, 0.85f, 0.15f, 0.85f)
        val maxBound = 0.85f + (0.035f + 1.0f * 0.065f)
        val minBound = 0.15f - (0.035f + 1.0f * 0.065f)
        val clampedMax = VideoEditParams.computeAntiHaloSharpenedLuma(
            strongEdgeCenter,
            strongEdgeNeighbors,
            sharpness = 1.0f
        )
        assertTrue("strong edge overshoot must be clamped <= $maxBound (got $clampedMax)", clampedMax <= maxBound + 1e-5f)
        assertTrue("strong edge must stay >= $minBound (got $clampedMax)", clampedMax >= minBound - 1e-5f)

        // Coring check: tiny flat-region micro-noise must produce negligible amplification.
        val flatCenter = 0.500f
        val flatNeighbors = floatArrayOf(0.499f, 0.501f, 0.498f, 0.502f, 0.499f, 0.501f, 0.498f, 0.502f)
        val flatOut = VideoEditParams.computeAntiHaloSharpenedLuma(flatCenter, flatNeighbors, sharpness = 1.0f)
        assertTrue("coring must suppress flat-region micro-noise (delta=${abs(flatOut - flatCenter)})", abs(flatOut - flatCenter) < 0.005f)
    }

    @Test
    fun noiseReduction_reducesLumaAndChromaNoiseWhilePreservingEdges() {
        // Noisy flat patch: center displaced by +0.05 relative to smooth 0.45 neighbors.
        val noisyCenter = 0.50f
        val noisyNeighbors = floatArrayOf(0.44f, 0.46f, 0.43f, 0.47f, 0.45f, 0.44f, 0.46f, 0.45f)

        val lumaMin = VideoEditParams.computeBilateralDenoisedLuma(noisyCenter, noisyNeighbors, 0f)
        val lumaMed = VideoEditParams.computeBilateralDenoisedLuma(noisyCenter, noisyNeighbors, 0.5f)
        val lumaMax = VideoEditParams.computeBilateralDenoisedLuma(noisyCenter, noisyNeighbors, 1.0f)

        val errMin = abs(lumaMin - 0.45f)
        val errMed = abs(lumaMed - 0.45f)
        val errMax = abs(lumaMax - 0.45f)
        assertEquals(noisyCenter, lumaMin, 1e-6f)
        assertTrue("medium NR must reduce luma noise error ($errMed < $errMin)", errMed < errMin - 0.01f)
        assertTrue("max NR must reduce luma noise further ($errMax < $errMed)", errMax < errMed - 0.01f)

        // Strong step edge (dark 0.15 vs bright 0.85): bilateral filter must NOT blur across edge.
        val edgeNeighbors = floatArrayOf(0.15f, 0.15f, 0.15f, 0.15f, 0.15f, 0.15f, 0.85f, 0.85f)
        val edgePreserved = VideoEditParams.computeBilateralDenoisedLuma(0.85f, edgeNeighbors, 1.0f)
        assertTrue("step edge must remain crisp under max NR (got $edgePreserved)", edgePreserved > 0.82f)

        // Chroma noise speckle on flat luma surface must be suppressed monotonically.
        val flatLuma = FloatArray(8) { 0.50f }
        val cleanU = FloatArray(8) { 0.0f }
        val cleanV = FloatArray(8) { 0.0f }
        val (uMin, vMin) = VideoEditParams.computeJointBilateralChroma(0.50f, 0.06f, -0.05f, flatLuma, cleanU, cleanV, 0f)
        val (uMed, vMed) = VideoEditParams.computeJointBilateralChroma(0.50f, 0.06f, -0.05f, flatLuma, cleanU, cleanV, 0.5f)
        val (uMax, vMax) = VideoEditParams.computeJointBilateralChroma(0.50f, 0.06f, -0.05f, flatLuma, cleanU, cleanV, 1.0f)
        assertEquals(0.06f, uMin, 1e-6f)
        assertEquals(-0.05f, vMin, 1e-6f)
        assertTrue("medium NR must suppress chroma noise U ($uMed < $uMin)", abs(uMed) < abs(uMin) - 0.01f)
        assertTrue("max NR must suppress chroma noise U further ($uMax < $uMed)", abs(uMax) < abs(uMed) - 0.01f)
        assertTrue("max NR must suppress chroma noise V further ($vMax < $vMed)", abs(vMax) < abs(vMed) - 0.01f)

        // Joint-bilateral edge guard: neighbor with completely different luma & color must NOT bleed.
        val diffLuma = FloatArray(8) { 0.05f }
        val redNeighborU = FloatArray(8) { -0.25f }
        val redNeighborV = FloatArray(8) { 0.40f }
        val (guardedU, guardedV) = VideoEditParams.computeJointBilateralChroma(
            centerLuma = 0.85f,
            centerU = 0.15f,
            centerV = -0.10f,
            neighborLuma = diffLuma,
            neighborU = redNeighborU,
            neighborV = redNeighborV,
            noiseReduction = 1.0f
        )
        assertEquals("chroma must not bleed across strong luma edge (U)", 0.15f, guardedU, 0.005f)
        assertEquals("chroma must not bleed across strong luma edge (V)", -0.10f, guardedV, 0.005f)
    }

    @Test
    fun sharpnessAndNoiseReduction_workIndependentlyAndTogether() {
        val nrOnly = VideoEditParams.NEUTRAL.withParam(VideoEditParam.NOISE_REDUCTION, 0.65f)
        val sharpOnly = VideoEditParams.NEUTRAL.withParam(VideoEditParam.SHARPNESS, 0.70f)
        val both = nrOnly.withParam(VideoEditParam.SHARPNESS, 0.70f)

        assertTrue(nrOnly.isActive)
        assertEquals(0.65f, nrOnly.noiseReduction, 1e-5f)
        assertEquals(0f, nrOnly.sharpness, 1e-5f)

        assertTrue(sharpOnly.isActive)
        assertEquals(0f, sharpOnly.noiseReduction, 1e-5f)
        assertEquals(0.70f, sharpOnly.sharpness, 1e-5f)

        assertTrue(both.isActive)
        assertEquals(0.65f, both.noiseReduction, 1e-5f)
        assertEquals(0.70f, both.sharpness, 1e-5f)
        assertEquals(2, both.adjustedCount)

        // Resetting one leaves the other intact.
        val afterResetSharp = both.resetParam(VideoEditParam.SHARPNESS)
        assertEquals(0f, afterResetSharp.sharpness, 1e-5f)
        assertEquals(0.65f, afterResetSharp.noiseReduction, 1e-5f)

        // Combined pipeline: NR runs first to clean flat noise, sharpening runs second on real edges.
        val noisyCenter = 0.50f
        val flatNeighbors = floatArrayOf(0.45f, 0.45f, 0.45f, 0.45f, 0.45f, 0.45f, 0.45f, 0.45f)
        val denoised = VideoEditParams.computeBilateralDenoisedLuma(noisyCenter, flatNeighbors, 0.8f)
        val combined = VideoEditParams.computeAntiHaloSharpenedLuma(denoised, flatNeighbors, 0.6f, 0.8f)
        assertTrue(
            "combined NR + sharpness must still keep flat patch cleaner than un-denoised input ($combined vs $noisyCenter)",
            abs(combined - 0.45f) < abs(noisyCenter - 0.45f)
        )
    }

    @Test
    fun settingsRepository_persistsSharpnessAndNoiseReductionAndClamps() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = SettingsRepository(context)
        assertEquals("first-run defaults must remain neutral", VideoEditParams.NEUTRAL, VideoEditParams.DEFAULT)
        assertFalse("neutral defaults must not activate the grading shader", VideoEditParams.DEFAULT.isActive)

        // Simulate values saved by the previous built-in preset. The one-time migration
        // clears those exact preset values while preserving controls the user changed.
        val legacyPreset = VideoEditParams(
            contrast = -0.30f,
            shadowContrast = -0.20f,
            tonality = 0.50f,
            shadows = 0.19f,
            sharpness = 0.72f,
            noiseReduction = 0.48f
        )
        repo.saveVideoEditParams(legacyPreset)

        val reloaded = repo.videoEditFlow.first()
        assertEquals(0f, reloaded.contrast, 1e-4f)
        assertEquals(0f, reloaded.shadowContrast, 1e-4f)
        assertEquals(0f, reloaded.tonality, 1e-4f)
        assertEquals(0f, reloaded.shadows, 1e-4f)
        assertEquals(0.72f, reloaded.sharpness, 1e-4f)
        assertEquals(0.48f, reloaded.noiseReduction, 1e-4f)

        // Out-of-bounds values must clamp cleanly to 0f..1f.
        repo.saveVideoEditParams(VideoEditParams.NEUTRAL.copy(sharpness = 1.8f, noiseReduction = -0.4f))
        val clamped = repo.videoEditFlow.first()
        assertEquals(1.0f, clamped.sharpness, 1e-4f)
        assertEquals(0.0f, clamped.noiseReduction, 1e-4f)
    }

    @Test
    fun stabilizationCoordinator_fullTruthTable() {
        // Main lens (OIS + HAL EIS supported)
        // 1. Video + EIS+ ON -> HAL EIS OFF, OIS OFF (no double stabilization!)
        val eisPlusOn = VideoStabilizationCoordinator.resolve(
            isVideoMode = true,
            userStabilizationEnabled = true,
            gyroEisActive = true,
            supportsHalEis = true,
            supportsOis = true
        )
        assertEquals(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF, eisPlusOn.halVideoStabMode)
        assertEquals(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF, eisPlusOn.oisMode)
        assertFalse(eisPlusOn.halVideoStabOn)

        // 2. Video + user stab ON, gyro unavailable -> HAL EIS ON, OIS OFF
        val halFallback = VideoStabilizationCoordinator.resolve(
            isVideoMode = true,
            userStabilizationEnabled = true,
            gyroEisActive = false,
            supportsHalEis = true,
            supportsOis = true
        )
        assertEquals(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON, halFallback.halVideoStabMode)
        assertEquals(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF, halFallback.oisMode)
        assertTrue(halFallback.halVideoStabOn)

        // 3. Video + EIS+ OFF -> HAL EIS OFF, OIS restored ON
        val stabOff = VideoStabilizationCoordinator.resolve(
            isVideoMode = true,
            userStabilizationEnabled = false,
            gyroEisActive = false,
            supportsHalEis = true,
            supportsOis = true
        )
        assertEquals(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF, stabOff.halVideoStabMode)
        assertEquals(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON, stabOff.oisMode)

        // 4. Photo mode -> HAL EIS OFF, OIS ON
        val photoMode = VideoStabilizationCoordinator.resolve(
            isVideoMode = false,
            userStabilizationEnabled = true,
            gyroEisActive = true,
            supportsHalEis = true,
            supportsOis = true
        )
        assertEquals(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF, photoMode.halVideoStabMode)
        assertEquals(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON, photoMode.oisMode)

        // Non-OIS ultra-wide lens -> oisMode must be null in all scenarios
        listOf(true, false).forEach { isVideo ->
            listOf(true, false).forEach { stabOn ->
                listOf(true, false).forEach { gyroOn ->
                    val uwDecision = VideoStabilizationCoordinator.resolve(
                        isVideoMode = isVideo,
                        userStabilizationEnabled = stabOn,
                        gyroEisActive = gyroOn,
                        supportsHalEis = true,
                        supportsOis = false
                    )
                    if (isVideo && stabOn) {
                        assertEquals(
                            "stabilization must explicitly request OIS OFF even when lens metadata omits OIS",
                            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF,
                            uwDecision.oisMode
                        )
                    } else {
                        assertNull("Non-OIS lens without video stabilization must not receive an OIS mode", uwDecision.oisMode)
                    }
                }
            }
        }
    }

    @Test
    fun sourceWiringAudit_videoDetailAndStabilizationCoordination() {
        val pipelineSrc = resolveSourceFile("src/main/java/com/example/camera/CustomVideoPipeline.kt").readText()
        assertTrue("uEditNoiseReduction uniform must be declared", pipelineSrc.contains("uniform float uEditNoiseReduction;"))
        assertTrue("uEditNoiseReduction must be looked up in both shader programs",
            pipelineSrc.split("glGetUniformLocation(").count { it.contains("\"uEditNoiseReduction\"") } >= 2
        )
        assertTrue("resolveAntiHaloSharpen helper must be used in both shader passes",
            pipelineSrc.split("resolveAntiHaloSharpen(").size - 1 >= 3 // 1 def + 2 calls
        )
        assertTrue("uEditNoiseReduction must guard bilateral pass in both shaders",
            pipelineSrc.split("uEditNoiseReduction > 0.005").size - 1 == 2
        )

        val settingsSrc = resolveSourceFile("src/main/java/com/example/ui/screens/SettingsScreen.kt").readText()
        assertTrue(settingsSrc.contains("setting_video_sharpness_slider"))
        assertTrue(settingsSrc.contains("setting_video_noise_reduction_slider"))
        assertTrue(settingsSrc.contains("VideoEditParam.SHARPNESS"))
        assertTrue(settingsSrc.contains("VideoEditParam.NOISE_REDUCTION"))

        val screenSrc = resolveSourceFile("src/main/java/com/example/ui/screens/CameraScreen.kt").readText()
        assertTrue(screenSrc.contains("onVideoEditParamChange = viewModel::setVideoEditParam"))

        val cam2Src = resolveSourceFile("src/main/java/com/example/camera/Camera2SpecialCapture.kt").readText()
        assertTrue(
            "Camera2SpecialCapture must apply shared stabilization policy in all four YUV request builders",
            cam2Src.split("applyStabilizationToRequest(").size - 1 >= 5 // one definition + four request paths
        )
        assertTrue(
            "Logical-camera requests must include the selected physical sensor ID",
            cam2Src.contains("device.createCaptureRequest(template, setOf(physicalId))") &&
                cam2Src.contains("setPhysicalCameraKey(")
        )
        assertTrue(
            "EIS+ must request OIS position telemetry when the HAL supports it",
            cam2Src.contains("CaptureRequest.STATISTICS_OIS_DATA_MODE_ON") &&
                cam2Src.contains("CaptureResult.STATISTICS_OIS_SAMPLES")
        )
        assertTrue(
            "OIS diagnostics must read the active physical sensor result",
            cam2Src.contains("result.physicalCameraResults[it]") &&
                cam2Src.contains("oisActual=")
        )
        assertFalse(
            "Old broken applyHalEis OIS fallback must be completely removed from Camera2SpecialCapture",
            cam2Src.contains("if (applyHalEis) CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF")
        )
        assertTrue(
            "CaptureResult OIS diagnostic logging must be present",
            cam2Src.contains("CaptureResult.LENS_OPTICAL_STABILIZATION_MODE")
        )

        val engineSrc = resolveSourceFile("src/main/java/com/example/camera/CameraEngine.kt").readText()
        assertTrue(
            "CameraEngine CameraX interop path must use VideoStabilizationCoordinator",
            engineSrc.contains("VideoStabilizationCoordinator.resolve(")
        )
        assertTrue(
            "CameraEngine must propagate eisPlusActive to Camera2SpecialCapture",
            engineSrc.contains("eisPlusActive =")
        )
    }
}
