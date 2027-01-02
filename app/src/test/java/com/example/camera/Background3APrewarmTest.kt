package com.example.camera

import android.hardware.camera2.CaptureResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

class Background3APrewarmTest {

    private fun readCameraSource(name: String): String {
        val candidates = listOf(
            File("app/src/main/java/com/example/camera/$name"),
            File("src/main/java/com/example/camera/$name")
        )
        return candidates.first { it.exists() }.readText()
    }

    private fun sample3A(
        lensKey: String = "cam0_phys2",
        cameraId: String = "0",
        physicalId: String? = "2",
        captureWallNs: Long = 10_000_000_000L,
        exposureTimeNs: Long = 10_000_000L,
        iso: Int = 100,
        aperture: Float = 1.8f,
        aeState: Int = CaptureResult.CONTROL_AE_STATE_CONVERGED,
        awbState: Int = CaptureResult.CONTROL_AWB_STATE_CONVERGED,
        wbR: Float = 1.8f,
        wbG: Float = 1.0f,
        wbB: Float = 1.5f,
        ccm: FloatArray? = null,
        sampleCount: Long = 10L
    ): Prewarmed3AState = Prewarmed3AState(
        lensKey = lensKey,
        cameraId = cameraId,
        physicalId = physicalId,
        sensorTimestampNs = captureWallNs,
        captureWallNs = captureWallNs,
        exposureTimeNs = exposureTimeNs,
        rollingShutterSkewNs = 16_000_000L,
        iso = iso,
        aperture = aperture,
        aeState = aeState,
        awbState = awbState,
        wbRedGain = wbR,
        wbGreenGain = wbG,
        wbBlueGain = wbB,
        colorTransformMatrix = ccm,
        sampleCount = sampleCount
    )

    // -------------------------------------------------------------------------
    // 1. Prewarm3ASelector — YUV size, FPS range, and concurrency routing
    // -------------------------------------------------------------------------

    @Test
    fun chooseLowestPracticalYuvSize_skipsDegenerateSizesAndPicksSmallestInWindow() {
        val sizes = listOf(
            64 to 48,      // too small / degenerate
            128 to 96,     // below minHeight 120
            320 to 240,    // ideal lowest practical
            640 to 480,    // larger in-window
            1280 to 720,   // above max
            3840 to 2160
        )
        assertEquals(320 to 240, Prewarm3ASelector.chooseLowestPracticalYuvSize(sizes))

        val portrait = listOf(120 to 160, 240 to 320, 480 to 640)
        assertEquals(120 to 160, Prewarm3ASelector.chooseLowestPracticalYuvSize(portrait))

        val onlyLarge = listOf(1280 to 720, 1920 to 1080)
        assertEquals(1280 to 720, Prewarm3ASelector.chooseLowestPracticalYuvSize(onlyLarge))

        val onlyTiny = listOf(64 to 48, 80 to 60)
        assertEquals(64 to 48, Prewarm3ASelector.chooseLowestPracticalYuvSize(onlyTiny))

        assertNull(Prewarm3ASelector.chooseLowestPracticalYuvSize(emptyList()))
    }

    @Test
    fun chooseLowestPracticalFpsRange_prefersLowestRangeBetween8And15() {
        val ranges = listOf(
            5 to 5,
            10 to 15,
            15 to 15,
            15 to 30,
            30 to 30,
            60 to 60
        )
        assertEquals(10 to 15, Prewarm3ASelector.chooseLowestPracticalFpsRange(ranges))

        val onlyHigh = listOf(24 to 24, 30 to 30, 60 to 60)
        assertEquals(24 to 24, Prewarm3ASelector.chooseLowestPracticalFpsRange(onlyHigh))

        val onlyVeryLow = listOf(4 to 6, 5 to 7)
        assertEquals(4 to 6, Prewarm3ASelector.chooseLowestPracticalFpsRange(onlyVeryLow))

        assertNull(Prewarm3ASelector.chooseLowestPracticalFpsRange(emptyList()))
    }

    @Test
    fun resolvePrewarmRoute_handlesLogicalConcurrentBestEffortAndUnavailable() {
        // Same logical multi-cam device -> zero extra CameraDevice open
        assertEquals(
            PrewarmRoute.LOGICAL_PHYSICAL_STREAM,
            Prewarm3ASelector.resolvePrewarmRoute(
                activeOpenId = "0",
                activeCameraId = "0",
                activeIsLogicalMultiCam = true,
                targetCameraId = "0",
                targetPhysicalId = "3",
                targetIsStandalonePublic = false,
                concurrentCameraPairs = emptyList(),
                sdkInt = 34
            )
        )

        // Listed in concurrentCameraIds on API 30+
        assertEquals(
            PrewarmRoute.CONCURRENT_STANDALONE,
            Prewarm3ASelector.resolvePrewarmRoute(
                activeOpenId = "0",
                activeCameraId = "0",
                activeIsLogicalMultiCam = false,
                targetCameraId = "2",
                targetPhysicalId = null,
                targetIsStandalonePublic = true,
                concurrentCameraPairs = listOf(setOf("0", "2")),
                sdkInt = 34
            )
        )

        // Unlisted pair on API 30+ or API 29 -> best-effort standalone with safe fallback
        assertEquals(
            PrewarmRoute.BEST_EFFORT_STANDALONE,
            Prewarm3ASelector.resolvePrewarmRoute(
                activeOpenId = "0",
                activeCameraId = "0",
                activeIsLogicalMultiCam = false,
                targetCameraId = "2",
                targetPhysicalId = null,
                targetIsStandalonePublic = true,
                concurrentCameraPairs = listOf(setOf("0", "1")),
                sdkInt = 34
            )
        )
        assertEquals(
            PrewarmRoute.BEST_EFFORT_STANDALONE,
            Prewarm3ASelector.resolvePrewarmRoute(
                activeOpenId = "0",
                activeCameraId = "0",
                activeIsLogicalMultiCam = false,
                targetCameraId = "2",
                targetPhysicalId = null,
                targetIsStandalonePublic = true,
                concurrentCameraPairs = listOf(setOf("0", "2")),
                sdkInt = 29
            )
        )

        // Same open ID without logical multi-cam -> unavailable
        assertEquals(
            PrewarmRoute.UNAVAILABLE,
            Prewarm3ASelector.resolvePrewarmRoute(
                activeOpenId = "0",
                activeCameraId = "0",
                activeIsLogicalMultiCam = false,
                targetCameraId = "0",
                targetPhysicalId = null,
                targetIsStandalonePublic = true,
                concurrentCameraPairs = emptyList(),
                sdkInt = 34
            )
        )

        // Hidden physical child under a different logical parent -> unavailable
        assertEquals(
            PrewarmRoute.UNAVAILABLE,
            Prewarm3ASelector.resolvePrewarmRoute(
                activeOpenId = "0",
                activeCameraId = "0",
                activeIsLogicalMultiCam = false,
                targetCameraId = "4",
                targetPhysicalId = "5",
                targetIsStandalonePublic = false,
                concurrentCameraPairs = emptyList(),
                sdkInt = 34
            )
        )
    }

    // -------------------------------------------------------------------------
    // 2. Prewarmed3AState — EV100, normalization, freshness & convergence
    // -------------------------------------------------------------------------

    @Test
    fun prewarmed3AState_computesEv100FreshnessAndConvergence() {
        val state = sample3A(
            captureWallNs = 10_000_000_000L,
            exposureTimeNs = 10_000_000L, // 1/100s
            iso = 100,
            aperture = 2.0f, // N^2 = 4 -> EV100 = log2(4 / 0.01) = log2(400) ~= 8.644
            sampleCount = 6L
        )
        assertEquals(8.64385, state.ev100, 0.01)
        assertEquals(0.25, state.normalizedExposureProduct, 0.001)
        assertTrue(state.isAeConverged)
        assertTrue(state.isAwbConverged)
        assertTrue(state.isFresh(10_500_000_000L))
        assertTrue(state.isReadyForHandoff(10_500_000_000L))
        assertFalse(state.isFresh(12_000_000_000L)) // older than 1.5s default max age
        assertFalse(state.isReadyForHandoff(12_000_000_000L))

        val singleSample = sample3A(
            aeState = CaptureResult.CONTROL_AE_STATE_SEARCHING,
            awbState = CaptureResult.CONTROL_AWB_STATE_SEARCHING,
            sampleCount = 1L
        )
        assertFalse(singleSample.isAeConverged)
        assertFalse(singleSample.isAwbConverged)
        assertFalse(singleSample.isReadyForHandoff(10_100_000_000L))
    }

    // -------------------------------------------------------------------------
    // 3. CrossLens3AMatcher — brightness, aperture, temperature, tint, clamping
    // -------------------------------------------------------------------------

    @Test
    fun computeTransitionTrim_apertureNormalizesAndBlendsByConvergence() {
        // Outgoing Main: f/1.8, 1/100s, ISO 100
        // Incoming UW:   f/2.2, same shutter & ISO -> physically darker by (2.2/1.8)^2 ~= 1.49x
        val main = sample3A(lensKey = "main", aperture = 1.8f, exposureTimeNs = 10_000_000L, iso = 100, wbR = 2.0f, wbG = 1.0f, wbB = 1.4f)
        val uw = sample3A(lensKey = "uw", aperture = 2.2f, exposureTimeNs = 10_000_000L, iso = 100, wbR = 1.7f, wbG = 1.05f, wbB = 1.6f)

        val trim = CrossLens3AMatcher.computeTransitionTrim(main, uw)
        assertTrue(trim.usedPrewarmed3A)
        assertTrue(trim.usedApertureNormalization)
        assertTrue("Incoming darker f/2.2 UW must get positive gain boost", trim.gainOffset > 1.15f)
        assertTrue("Gain must remain safely clamped", trim.gainOffset <= 1.33f)
        assertTrue("Positive EV delta stops expected when UW integrates less light", trim.evDeltaStops > 0.2f)
        assertTrue("Warmer main should nudge cooler UW red gain upward", trim.redTrim > 1.05f)
        assertTrue("Warmer main should nudge cooler UW blue gain downward", trim.blueTrim < 0.95f)
        assertTrue("Green tint trim should remain gentle and valid", trim.greenTrim in 0.92f..1.09f)

        // Unconverged states must blend more conservatively than converged states
        val uwUnconverged = sample3A(
            lensKey = "uw",
            aperture = 2.2f,
            exposureTimeNs = 10_000_000L,
            iso = 100,
            aeState = CaptureResult.CONTROL_AE_STATE_SEARCHING,
            awbState = CaptureResult.CONTROL_AWB_STATE_SEARCHING,
            wbR = 1.7f,
            wbG = 1.05f,
            wbB = 1.6f,
            sampleCount = 2L
        )
        val trimSoft = CrossLens3AMatcher.computeTransitionTrim(main, uwUnconverged)
        assertTrue(
            "Unconverged trim must deviate less from unity than converged trim",
            abs(trimSoft.gainOffset - 1.0f) < abs(trim.gainOffset - 1.0f)
        )
        assertTrue(
            "Unconverged red trim must deviate less from unity than converged trim",
            abs(trimSoft.redTrim - 1.0f) < abs(trim.redTrim - 1.0f)
        )

        // Null inputs yield unity
        assertEquals(CrossLens3ATrim.UNITY, CrossLens3AMatcher.computeTransitionTrim(null, uw))
        assertEquals(CrossLens3ATrim.UNITY, CrossLens3AMatcher.computeTransitionTrim(main, null))
    }

    @Test
    fun computeTransitionTrim_clampsExtremeMismatch() {
        val bright = sample3A(exposureTimeNs = 30_000_000L, iso = 1600, wbR = 3.0f, wbG = 1.0f, wbB = 0.8f)
        val dark = sample3A(exposureTimeNs = 2_000_000L, iso = 100, wbR = 0.9f, wbG = 1.4f, wbB = 2.9f)
        val trim = CrossLens3AMatcher.computeTransitionTrim(bright, dark)
        assertTrue(trim.gainOffset in 0.75f..1.33f)
        assertTrue(trim.evDeltaStops in -0.55f..0.55f)
        assertTrue(trim.redTrim in 0.84f..1.19f)
        assertTrue(trim.greenTrim in 0.92f..1.09f)
        assertTrue(trim.blueTrim in 0.84f..1.19f)
    }

    @Test
    fun computeClampedEvIndex_andSeedManualExposure_respectHardwareLimits() {
        assertEquals(2, CrossLens3AMatcher.computeClampedEvIndex(baseEvIndex = 0, evDeltaStops = 0.6f, evStepStops = 1f / 3f, evMinIndex = -6, evMaxIndex = 6))
        assertEquals(6, CrossLens3AMatcher.computeClampedEvIndex(baseEvIndex = 5, evDeltaStops = 2.0f, evStepStops = 1f / 3f, evMinIndex = -6, evMaxIndex = 6))
        assertEquals(-6, CrossLens3AMatcher.computeClampedEvIndex(baseEvIndex = -5, evDeltaStops = -2.0f, evStepStops = 1f / 3f, evMinIndex = -6, evMaxIndex = 6))
        assertEquals(0, CrossLens3AMatcher.computeClampedEvIndex(baseEvIndex = 0, evDeltaStops = Float.NaN, evStepStops = 0f, evMinIndex = -6, evMaxIndex = 6))

        // Main f/1.8 @ 1/100s ISO 200 -> UW f/2.2 preserves shutter and raises ISO
        val main = sample3A(aperture = 1.8f, exposureTimeNs = 10_000_000L, iso = 200)
        val uwSeed = CrossLens3AMatcher.computeSeedManualExposure(
            from3A = main,
            targetAperture = 2.2f,
            targetExposureRangeNs = 100_000L..33_000_000L,
            targetIsoRange = 50..3200
        )
        assertNotNull(uwSeed)
        assertEquals(10_000_000L, uwSeed!!.first)
        assertTrue("Expected ISO ~298 for f/2.2", uwSeed.second in 285..310)

        // When ISO hits upper hardware limit, shutter adjusts and clamps strictly inside targetExposureRangeNs
        val clampedSeed = CrossLens3AMatcher.computeSeedManualExposure(
            from3A = sample3A(aperture = 1.8f, exposureTimeNs = 20_000_000L, iso = 1600),
            targetAperture = 2.4f,
            targetExposureRangeNs = 1_000_000L..16_000_000L,
            targetIsoRange = 100..800
        )
        assertNotNull(clampedSeed)
        assertEquals(16_000_000L, clampedSeed!!.first)
        assertEquals(800, clampedSeed.second)
    }

    @Test
    fun ccmDiagonalRatio_andTransitionEngine_settleSmoothlyToUnity() {
        val fromCcm = floatArrayOf(1.2f, 0f, 0f, 0f, 1.0f, 0f, 0f, 0f, 1.1f)
        val toCcm = floatArrayOf(1.0f, 0f, 0f, 0f, 1.0f, 0f, 0f, 0f, 1.25f)
        val ratio = CrossLens3AMatcher.computeCcmDiagonalRatio(fromCcm, toCcm)
        assertNotNull(ratio)
        assertEquals(1.12f, ratio!![0], 0.001f) // clamped upper bound
        assertEquals(1.0f, ratio[1], 0.001f)
        assertEquals(0.90f, ratio[2], 0.001f) // clamped lower bound

        val from3A = sample3A(lensKey = "main", aperture = 1.8f, exposureTimeNs = 10_000_000L, iso = 100, wbR = 1.9f, wbG = 1.0f, wbB = 1.4f, ccm = fromCcm)
        val to3A = sample3A(lensKey = "uw", aperture = 2.2f, exposureTimeNs = 10_000_000L, iso = 100, wbR = 1.6f, wbG = 1.0f, wbB = 1.7f, ccm = toCcm)

        val matcher = LensExposureAndColorMatcher()
        val trim = matcher.captureTransitionTrimFrom3A(from3A, to3A)
        assertTrue(trim.usedPrewarmed3A)
        assertTrue(trim.gainOffset > 1.0f)

        val engine = SeamlessLensTransitionEngine()
        val out = SeamlessTransitionState()
        val startNs = 5_000_000_000L
        engine.trigger(
            fromEquivalentZoom = 1.0f,
            toEquivalentZoom = 0.7f,
            nowNs = startNs,
            animateScale = false,
            from3A = from3A,
            to3A = to3A
        )
        val s0 = engine.sample(out, startNs)
        assertTrue(s0.active)
        assertEquals(1.0f, s0.scale, 0.0001f)
        assertTrue(s0.exposureGain > 1.1f)
        assertTrue(s0.rgbR > 1.05f)
        assertTrue(s0.rgbB < 0.95f)

        val sEnd = engine.sample(out, startNs + 510_000_000L)
        assertFalse(sEnd.active)
        assertEquals(1.0f, sEnd.exposureGain, 0.0001f)
        assertEquals(1.0f, sEnd.rgbR, 0.0001f)
        assertEquals(1.0f, sEnd.rgbG, 0.0001f)
        assertEquals(1.0f, sEnd.rgbB, 0.0001f)
    }

    @Test
    fun telemetry_estimatesYuv420BandwidthAccurately() {
        val active = Prewarm3ATelemetry(
            active = true,
            route = PrewarmRoute.CONCURRENT_STANDALONE,
            targetLensKey = "cam2",
            width = 320,
            height = 240,
            fpsMin = 10,
            fpsMax = 15
        )
        // 320 * 240 * 1.5 * 15 / 1024 = 1687.5 -> 1687 KB/s
        assertEquals(1687, active.estimatedBandwidthKBps)

        val inactive = active.copy(active = false)
        assertEquals(0, inactive.estimatedBandwidthKBps)
    }

    // -------------------------------------------------------------------------
    // 4. Static Wiring Contracts — ensure safe snapshot order, zero copy, promotion & teardown
    // -------------------------------------------------------------------------

    @Test
    fun wiringContracts_enforceSafePrewarmPromotionAndTeardown() {
        val capture = readCameraSource("Camera2SpecialCapture.kt")
        val engine = readCameraSource("CameraEngine.kt")
        val pipeline = readCameraSource("CustomVideoPipeline.kt")

        // Outgoing 3A must be snapshotted BEFORE sessionLock swaps active lens state
        val snapIdx = capture.indexOf("val from3ASnapshot = snapshotActive3AState()")
        val swapIdx = capture.indexOf("synchronized(sessionLock) {", snapIdx.coerceAtLeast(0))
        assertTrue("from3ASnapshot must exist", snapIdx >= 0)
        assertTrue("from3ASnapshot must run BEFORE synchronized(sessionLock) swaps yuvLens", swapIdx > snapIdx)

        // Prewarm reader must discard frames immediately (zero pixel copy/render/encode)
        assertTrue(capture.contains("fun startBackground3APrewarm("))
        assertTrue(capture.contains("img.close()"))
        assertTrue(capture.contains("THREAD_PRIORITY_BACKGROUND"))
        assertTrue(capture.contains("takePrewarmedDeviceForPromotion("))
        assertTrue(capture.contains("stopBackground3APrewarm(\"session_stopped\")"))

        // Pipeline forwards 3A snapshots into transition engine
        assertTrue(pipeline.contains("from3A: Prewarmed3AState? = null"))
        assertTrue(pipeline.contains("to3A: Prewarmed3AState? = null"))

        // Engine coordinates prewarm lifecycle, thermal guard, and metadata handoff
        assertTrue(engine.contains("onCommitWith3AMetadata"))
        assertTrue(engine.contains("syncBackground3APrewarm("))
        assertTrue(engine.contains("PowerManager.THERMAL_STATUS_SEVERE"))
        assertTrue(engine.contains("stopBackground3APrewarm(\"engine_release\")"))
        assertTrue(engine.contains("stopBackground3APrewarm(\"preview_rebind\")"))
    }
}
