package com.example.camera

import com.example.data.VideoFrameRate
import com.example.data.VideoResolution
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class CameraEngineUpgradeTest {

    // -------------------------------------------------------------------------
    // HighSpeedMatrixMath (Slow Motion & Time-Lapse capability matrix)
    // -------------------------------------------------------------------------

    @Test
    fun mapSizeToVideoResolution_accepts16by9AndRejects4by3() {
        assertEquals(VideoResolution.RES_4K, HighSpeedMatrixMath.mapSizeToVideoResolution(3840, 2160))
        assertEquals(VideoResolution.RES_1080P, HighSpeedMatrixMath.mapSizeToVideoResolution(1920, 1080))
        assertEquals(VideoResolution.RES_720P, HighSpeedMatrixMath.mapSizeToVideoResolution(1280, 720))
        // Must never misclassify 4:3 still sizes as 4K/1080p video
        assertNull(HighSpeedMatrixMath.mapSizeToVideoResolution(4000, 3000))
        assertNull(HighSpeedMatrixMath.mapSizeToVideoResolution(1440, 1080))
        assertNull(HighSpeedMatrixMath.mapSizeToVideoResolution(640, 480))
    }

    @Test
    fun choosePreferredRange_prefersFixedHighSpeedRange() {
        val ranges = listOf(30 to 120, 120 to 120, 60 to 120)
        assertEquals(120 to 120, HighSpeedMatrixMath.choosePreferredRange(ranges, 120))
        assertEquals(60 to 240, HighSpeedMatrixMath.choosePreferredRange(listOf(30 to 240, 60 to 240), 240))
        assertNull(HighSpeedMatrixMath.choosePreferredRange(listOf(30 to 60), 240))
    }

    @Test
    fun slowMoFactorAndBitrate_scaleProperly() {
        assertEquals(4f, HighSpeedMatrixMath.computeSlowMoFactor(120, 30), 0.001f)
        assertEquals(8f, HighSpeedMatrixMath.computeSlowMoFactor(240, 30), 0.001f)
        assertEquals(16f, HighSpeedMatrixMath.computeSlowMoFactor(480, 30), 0.001f)

        val b120 = HighSpeedMatrixMath.computeHighSpeedBitrateBps(1920, 1080, 120)
        val b240 = HighSpeedMatrixMath.computeHighSpeedBitrateBps(1920, 1080, 240)
        assertTrue("Expected higher bitrate at 240fps than 120fps", b240 > b120)
        assertTrue(HighSpeedMatrixMath.isHighSpeedFpsSupportedByEnum(120))
        assertTrue(HighSpeedMatrixMath.isHighSpeedFpsSupportedByEnum(240))
        assertTrue(HighSpeedMatrixMath.isHighSpeedFpsSupportedByEnum(960))
        assertNotNull(VideoFrameRate.fromValue(24))
    }

    @Test
    fun timeLapseCaptureFps_distinguishesIntervalFromPlaybackFps() {
        assertEquals(2.0, HighSpeedMatrixMath.computeTimeLapseCaptureFps(0.5), 1e-6)
        assertEquals(1.0, HighSpeedMatrixMath.computeTimeLapseCaptureFps(1.0), 1e-6)
        assertEquals(0.2, HighSpeedMatrixMath.computeTimeLapseCaptureFps(5.0), 1e-6)
        assertEquals(1.0 / 60.0, HighSpeedMatrixMath.computeTimeLapseCaptureFps(60.0), 1e-6)
        assertTrue(HighSpeedMatrixMath.DEFAULT_TIME_LAPSE_INTERVALS.any { it.intervalSeconds == 1.0 })
        assertTrue(HighSpeedMatrixMath.DEFAULT_TIME_LAPSE_INTERVALS.any { it.intervalSeconds == 30.0 })
    }

    // -------------------------------------------------------------------------
    // NightScenePlanner (Adaptive Night Mode planning & histogram)
    // -------------------------------------------------------------------------

    @Test
    fun analyzeLuminanceHistogram_reportsAccurateStats() {
        val data = ByteArray(200) { i -> (if (i < 100) 20 else 220).toByte() }
        val (avg, p10, p99) = NightScenePlanner.analyzeLuminanceHistogram(data, step = 1)
        assertEquals(120f, avg, 1.5f)
        assertEquals(20f, p10, 1.5f)
        assertEquals(220f, p99, 1.5f)
    }

    @Test
    fun nightScenePlanner_adaptsFramesShutterAndHighlightBracket() {
        val bright = NightScenePlanner.plan(
            avgLuma = 140f, shadowP10 = 80f, highlightP99 = 230f,
            cameraMotionRadPerSec = 0.05f, tripodMode = false,
            supportsManualSensor = true, minExposureNs = 100_000L, maxExposureNs = 2_000_000_000L,
            minIso = 50, maxIso = 6400
        )
        assertEquals(NightScenePlanner.SceneClass.BRIGHT, bright.sceneClass)
        assertEquals(4, bright.frameCount)
        assertFalse(bright.useManualExposure)

        val darkSteady = NightScenePlanner.plan(
            avgLuma = 25f, shadowP10 = 8f, highlightP99 = 240f,
            cameraMotionRadPerSec = 0.03f, tripodMode = false,
            supportsManualSensor = true, minExposureNs = 100_000L, maxExposureNs = 2_000_000_000L,
            minIso = 50, maxIso = 6400
        )
        val darkShaky = NightScenePlanner.plan(
            avgLuma = 25f, shadowP10 = 8f, highlightP99 = 240f,
            cameraMotionRadPerSec = 0.65f, tripodMode = false,
            supportsManualSensor = true, minExposureNs = 100_000L, maxExposureNs = 2_000_000_000L,
            minIso = 50, maxIso = 6400
        )
        val darkTripod = NightScenePlanner.plan(
            avgLuma = 12f, shadowP10 = 3f, highlightP99 = 210f,
            cameraMotionRadPerSec = 0.0f, tripodMode = true,
            supportsManualSensor = true, minExposureNs = 100_000L, maxExposureNs = 2_000_000_000L,
            minIso = 50, maxIso = 6400
        )

        assertTrue("Expected manual exposure in very dark scene", darkSteady.useManualExposure)
        assertTrue("Expected HDR highlight recovery bracket when bright lights present", darkSteady.captureHighlightBracket)
        assertTrue("Expected shorter shutter when camera shakes", darkShaky.exposureTimeNs < darkSteady.exposureTimeNs)
        assertTrue("Expected longer shutter & more frames on tripod", darkTripod.exposureTimeNs > darkSteady.exposureTimeNs)
        assertTrue("Expected more frames on tripod extreme dark", darkTripod.frameCount >= 16)
    }

    // -------------------------------------------------------------------------
    // FrameQualityScorer & SuperResMath LUT pipeline
    // -------------------------------------------------------------------------

    @Test
    fun frameQualityScorer_prefersSharpOverFlatAndPenalizesClipping() {
        val w = 64
        val h = 64
        val sharp = ByteArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            (if (((x / 2) + (y / 2)) % 2 == 0) 40 else 210).toByte()
        }
        val flat = ByteArray(w * h) { 125.toByte() }
        val clipped = ByteArray(w * h) { 255.toByte() }

        val sharpScore = FrameQualityScorer.scoreLumaPlane(sharp, w, h)
        val flatScore = FrameQualityScorer.scoreLumaPlane(flat, w, h)
        val clippedScore = FrameQualityScorer.scoreLumaPlane(clipped, w, h)

        assertTrue("Sharp frame must beat flat frame", sharpScore.combinedScore > flatScore.combinedScore)
        assertTrue("Clipped frame must have high clippedFraction", clippedScore.clippedFraction > 0.9f)
        assertTrue("Sharp frame must beat clipped frame", sharpScore.combinedScore > clippedScore.combinedScore)
    }

    @Test
    fun superResMath_lutKernelBilateralAndFusionWorkCorrectly() {
        assertEquals(1f, SuperResMath.drizzleKernelWeight(0f), 0.01f)
        assertTrue(SuperResMath.drizzleKernelWeight(0.5f) < SuperResMath.drizzleKernelWeight(0.05f))
        assertTrue(SuperResMath.drizzleKernelWeight(2.0f) < SuperResMath.drizzleKernelWeight(0.5f))

        // Bilateral denoise preserves strong step edge while smoothing mild noise
        val w = 32
        val h = 16
        val noisyStep = FloatArray(w * h) { idx ->
            val x = idx % w
            val base = if (x < 16) 40f else 200f
            base + if (idx % 2 == 0) 2f else -2f
        }
        val denoised = SuperResMath.bilateralDenoiseBand(noisyStep, w, h, strength = 0.45f)
        val leftSmooth = denoised[8 * w + 6]
        val rightSmooth = denoised[8 * w + 25]
        val edgeJump = abs(rightSmooth - leftSmooth)
        assertTrue("Edge jump should stay strong ($edgeJump)", edgeJump > 140f)

        // Inverse-mapped gather SR fusion across 4 frames with 1 moving ghost pixel block
        val inW = 32
        val inH = 32
        val base = ByteArray(inW * inH) { idx ->
            val x = idx % inW
            val y = idx / inW
            (40 + ((x * 5 + y * 3) % 160)).toByte()
        }
        val ghosted = base.copyOf()
        for (y in 10 until 18) {
            for (x in 10 until 18) {
                ghosted[y * inW + x] = 250.toByte()
            }
        }
        val alignments = List(4) { i ->
            val dx = if (i == 1) 0.5f else 0f
            val dy = if (i == 2) 0.5f else 0f
            SuperResMath.AlignmentResult(
                dx = dx,
                dy = dy,
                meanError = 2.0f,
                tileFlowX = FloatArray(1) { dx },
                tileFlowY = FloatArray(1) { dy },
                tileValid = BooleanArray(1) { true },
                gridCols = 1,
                gridRows = 1
            )
        }
        val outW = 64
        val outH = 64
        val (fused, deghosted) = SuperResMath.fuseLumaBand(
            framesY = listOf(base, base.copyOf(), base.copyOf(), ghosted),
            inW = inW,
            inH = inH,
            alignments = alignments,
            gains = floatArrayOf(1f, 1f, 1f, 1f),
            outW = outW,
            outH = outH,
            outYStart = 0,
            outYEnd = outH,
            scale = 2f
        )
        assertEquals(outW * outH, fused.size)
        assertTrue("Expected moving ghost region to be rejected", deghosted > 0)
    }
}
