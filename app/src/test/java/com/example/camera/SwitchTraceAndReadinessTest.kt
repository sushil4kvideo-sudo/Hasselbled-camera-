package com.example.camera

import android.hardware.camera2.CaptureResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SwitchTraceAndReadinessTest {

    private fun readCameraSource(name: String): String {
        val candidates = listOf(
            File("app/src/main/java/com/example/camera/$name"),
            File("src/main/java/com/example/camera/$name")
        )
        return candidates.first { it.exists() }.readText()
    }

    private fun readScreenSource(name: String): String {
        val candidates = listOf(
            File("app/src/main/java/com/example/ui/screens/$name"),
            File("src/main/java/com/example/ui/screens/$name")
        )
        return candidates.first { it.exists() }.readText()
    }

    private fun make3A(
        lensKey: String = "uw",
        wallNs: Long = 10_000_000_000L,
        expNs: Long = 10_000_000L,
        iso: Int = 100,
        aeState: Int = CaptureResult.CONTROL_AE_STATE_SEARCHING,
        awbState: Int = CaptureResult.CONTROL_AWB_STATE_SEARCHING,
        wbR: Float = 1.7f,
        wbG: Float = 1.0f,
        wbB: Float = 1.6f,
        sampleCount: Long = 1L
    ): Prewarmed3AState = Prewarmed3AState(
        lensKey = lensKey,
        cameraId = "2",
        physicalId = null,
        sensorTimestampNs = wallNs,
        captureWallNs = wallNs,
        exposureTimeNs = expNs,
        rollingShutterSkewNs = 16_000_000L,
        iso = iso,
        aperture = 2.2f,
        aeState = aeState,
        awbState = awbState,
        wbRedGain = wbR,
        wbGreenGain = wbG,
        wbBlueGain = wbB,
        colorTransformMatrix = null,
        sampleCount = sampleCount
    )

    @Test
    fun readinessGate_refusesPrematureColdFrame1AndWaitsForConvergedOrStableMetadata() {
        val gate = CandidateReadinessGate(targetLensKey = "uw")
        val t0 = 10_000_000_000L

        // No valid frame yet -> must wait
        assertEquals(CandidateReadinessStatus.WAIT_NO_VALID_FRAME, gate.evaluate(t0).status)

        // Frame #1 arrives without metadata -> must NOT commit prematurely!
        assertTrue(gate.onValidYuvFrame(t0))
        val d1 = gate.evaluate(t0 + 16_000_000L)
        assertFalse(d1.isReady)
        assertEquals(CandidateReadinessStatus.WAIT_3A_CONVERGENCE, d1.status)

        // Frame #2 arrives, still only 1 searching metadata sample -> wait for 3 samples
        assertFalse(gate.onValidYuvFrame(t0 + 33_000_000L))
        val (first1, ae1, awb1) = gate.onCaptureResult(make3A(wallNs = t0 + 33_000_000L, sampleCount = 1))
        assertTrue(first1)
        assertFalse(ae1)
        assertFalse(awb1)
        assertEquals(CandidateReadinessStatus.WAIT_METADATA, gate.evaluate(t0 + 34_000_000L).status)

        // Second sample still searching
        val (first2, _, _) = gate.onCaptureResult(make3A(wallNs = t0 + 66_000_000L, expNs = 10_200_000L, sampleCount = 2))
        assertFalse(first2)
        assertEquals(CandidateReadinessStatus.WAIT_METADATA, gate.evaluate(t0 + 67_000_000L).status)

        // Third sample reports AE/AWB converged -> commits cleanly!
        val (_, ae3, awb3) = gate.onCaptureResult(
            make3A(
                wallNs = t0 + 100_000_000L,
                expNs = 10_300_000L,
                aeState = CaptureResult.CONTROL_AE_STATE_CONVERGED,
                awbState = CaptureResult.CONTROL_AWB_STATE_CONVERGED,
                sampleCount = 3
            )
        )
        assertTrue(ae3)
        assertTrue(awb3)
        val dReady = gate.evaluate(t0 + 105_000_000L)
        assertTrue(dReady.isReady)
        assertEquals(CandidateReadinessStatus.READY_CONVERGED, dReady.status)
    }

    @Test
    fun readinessGate_acceptsSteadySearchingMetadataAndHasBoundedFallback() {
        val t0 = 20_000_000_000L
        val gateStable = CandidateReadinessGate(targetLensKey = "uw")
        gateStable.onValidYuvFrame(t0)
        gateStable.onValidYuvFrame(t0 + 33_000_000L)
        // 3 steady samples even though HAL never flips CONVERGED
        gateStable.onCaptureResult(make3A(wallNs = t0 + 33_000_000L, expNs = 10_000_000L, sampleCount = 1))
        gateStable.onCaptureResult(make3A(wallNs = t0 + 66_000_000L, expNs = 10_100_000L, sampleCount = 2))
        gateStable.onCaptureResult(make3A(wallNs = t0 + 99_000_000L, expNs = 10_150_000L, sampleCount = 3))
        val dStable = gateStable.evaluate(t0 + 102_000_000L)
        assertTrue(dStable.isReady)
        assertEquals(CandidateReadinessStatus.READY_STABLE, dStable.status)

        // Wildly oscillating exposure with no convergence MUST still commit at bounded timeout
        val gateOsc = CandidateReadinessGate(targetLensKey = "uw")
        gateOsc.onValidYuvFrame(t0)
        gateOsc.onValidYuvFrame(t0 + 33_000_000L)
        gateOsc.onCaptureResult(make3A(wallNs = t0 + 100_000_000L, expNs = 5_000_000L, sampleCount = 1))
        gateOsc.onCaptureResult(make3A(wallNs = t0 + 200_000_000L, expNs = 20_000_000L, sampleCount = 2))
        gateOsc.onCaptureResult(make3A(wallNs = t0 + 300_000_000L, expNs = 6_000_000L, sampleCount = 3))
        assertFalse(gateOsc.evaluate(t0 + 350_000_000L).isReady)
        val dFallback = gateOsc.evaluate(t0 + 700_000_000L)
        assertTrue(dFallback.isReady)
        assertEquals(CandidateReadinessStatus.READY_BOUNDED_FALLBACK, dFallback.status)
    }

    @Test
    fun readinessGate_prewarmedConvergedSeedCommitsFastOnFirstLiveFrameAndResult() {
        val t0 = 30_000_000_000L
        val seed = make3A(
            wallNs = t0 - 50_000_000L,
            aeState = CaptureResult.CONTROL_AE_STATE_CONVERGED,
            awbState = CaptureResult.CONTROL_AWB_STATE_CONVERGED,
            sampleCount = 10L
        )
        val gate = CandidateReadinessGate(targetLensKey = "uw", prewarmedSeed = seed)
        gate.onValidYuvFrame(t0)
        gate.onCaptureResult(
            make3A(
                wallNs = t0 + 5_000_000L,
                aeState = CaptureResult.CONTROL_AE_STATE_CONVERGED,
                awbState = CaptureResult.CONTROL_AWB_STATE_CONVERGED,
                sampleCount = 1L
            )
        )
        val d = gate.evaluate(t0 + 8_000_000L)
        assertTrue(d.isReady)
        assertEquals(CandidateReadinessStatus.READY_PREWARMED_FAST, d.status)
    }

    @Test
    fun dualCameraBufferPolicy_halvesPeak4kCandidateBuffersWithoutDowngradingResolution() {
        assertEquals(4, DualCameraBufferPolicy.candidateMaxImages(3840, 2160, isConcurrentOverlap = true))
        assertEquals(4, DualCameraBufferPolicy.candidateMaxImages(3840, 2160, isConcurrentOverlap = true, isPromotedFromPrewarm = true))
        assertEquals(6, DualCameraBufferPolicy.candidateMaxImages(3840, 2160, isConcurrentOverlap = false))
        assertEquals(5, DualCameraBufferPolicy.candidateMaxImages(1920, 1080, isConcurrentOverlap = true))
    }

    @Test
    fun zoomApplyThrottler_suppressesHighFrequencyHalFloodButAlwaysSendsFinal() {
        val throttler = ZoomApplyThrottler(minIntervalNs = 33_000_000L, minZoomDelta = 0.015f)
        val t0 = 1_000_000_000L
        assertTrue(throttler.shouldDispatch(2.0f, t0))
        // Tiny change 8ms later (120Hz frame) -> suppressed
        assertFalse(throttler.shouldDispatch(1.995f, t0 + 8_000_000L))
        // Larger delta 16ms later -> allowed
        assertTrue(throttler.shouldDispatch(1.97f, t0 + 16_000_000L))
        // Tiny change after 34ms -> allowed
        assertTrue(throttler.shouldDispatch(1.968f, t0 + 50_000_000L))
        // Final zoom 1ms later with zero delta -> ALWAYS allowed
        assertTrue(throttler.shouldDispatch(1.968f, t0 + 51_000_000L, isFinal = true))
    }

    @Test
    fun transitionEngine_survivesCrossLensSensorClockEpochJump() {
        val engine = SeamlessLensTransitionEngine(durationMs = 500L)
        val state = SeamlessTransitionState()
        val from3A = make3A(lensKey = "main", expNs = 10_000_000L, iso = 100, aeState = CaptureResult.CONTROL_AE_STATE_CONVERGED, awbState = CaptureResult.CONTROL_AWB_STATE_CONVERGED, wbR = 2.0f, wbB = 1.4f, sampleCount = 8)
        val to3A = make3A(lensKey = "uw", expNs = 10_000_000L, iso = 100, aeState = CaptureResult.CONTROL_AE_STATE_CONVERGED, awbState = CaptureResult.CONTROL_AWB_STATE_CONVERGED, wbR = 1.6f, wbB = 1.8f, sampleCount = 8)

        val wallStart = 5_000_000_000L
        engine.trigger(
            fromEquivalentZoom = 1.0f,
            toEquivalentZoom = 0.7f,
            nowNs = wallStart,
            animateScale = false,
            awaitFirstFrame = true,
            from3A = from3A,
            to3A = to3A
        )
        // Sensor #1 delivers timestamp from completely different epoch (e.g. 900s)
        engine.onIncomingFramePresented(frameTimestampNs = 900_000_000_000L, nowNs = wallStart + 10_000_000L)
        // Next frame jumps epoch by +100s -> MUST fall back to monotonic wall time instead of snapping to unity!
        val mid = engine.sample(state, nowNs = wallStart + 110_000_000L, frameTimestampNs = 1_000_000_000_000L)
        assertTrue("Transition must remain active across sensor clock epoch jump", mid.active)
        assertTrue("RGB trim must still be smoothly active", mid.rgbR > 1.04f)
    }

    @Test
    fun sourceWiring_confirmsRootCauseFixesAndSwitchTraceDiagnostics() {
        val capture = readCameraSource("Camera2SpecialCapture.kt")
        val pipeline = readCameraSource("CustomVideoPipeline.kt")
        val screen = readScreenSource("CameraScreen.kt")

        // Root Cause 1: readiness gate blocks premature frame-#1 commit
        assertTrue(capture.contains("CandidateReadinessGate("))
        assertTrue(capture.contains("readinessGate.evaluate("))
        assertTrue(capture.contains("onCandidate3AResult"))

        // Root Cause 2: right-sized Stage B ImageReader buffer policy
        assertTrue(capture.contains("DualCameraBufferPolicy.candidateMaxImages("))

        // Root Cause 3: critical swapped nowNs/frameTimestampNs bug FIXED in CustomVideoPipeline
        assertTrue(
            "uploadTransitionUniforms must pass explicit nowNs and frameTimestampNs!",
            pipeline.contains("nowNs = System.nanoTime(),\n            frameTimestampNs = activeRenderFrameTimestampNs")
        )
        assertTrue(
            "onIncomingFramePresented must only anchor on the committed post-switch frame",
            pipeline.contains("awaitingFirstPostSwitchFrame || transitionEngine.isAwaitingFirstFrame")
        )

        // Root Cause 4: CameraScreen throttles intermediate zoom-out HAL updates
        assertTrue(screen.contains("val liveZoomThrottler = ZoomApplyThrottler()"))
        assertTrue(screen.contains("liveZoomThrottler.shouldDispatch("))

        // Required SWITCH_TRACE instrumentation present across Camera2 + GL pipeline
        assertTrue(capture.contains("SwitchTraceSession("))
        assertTrue(capture.contains("pipeline.attachSwitchTrace(switchTrace)"))
        assertTrue(capture.contains("switchTrace.markOutgoingReleased()"))
        assertTrue(pipeline.contains("activeSwitchTrace?.markGpuHandoffStart("))
        assertTrue(pipeline.contains("activeSwitchTrace?.markFirstIncomingEncodedFrame("))
        assertTrue(pipeline.contains("activeSwitchTrace?.markGpuHandoffComplete("))
    }
}
