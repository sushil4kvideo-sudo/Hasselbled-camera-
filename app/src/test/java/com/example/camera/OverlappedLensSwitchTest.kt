package com.example.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class OverlappedLensSwitchTest {

    private val validFrame = OverlappedFrameCandidate(
        width = 3840,
        height = 2160,
        timestampNs = 1_234_567_890L,
        planeCount = 3
    )

    @Test
    fun initialState_hasNoBackgroundSession() {
        val coord = OverlappedLensSwitchCoordinator(initialActiveLensKey = "rear_main")
        val snap = coord.snapshot()
        assertEquals(OverlappedSwitchPhase.IDLE, snap.phase)
        assertEquals("rear_main", snap.activeLensKey)
        assertNull(snap.candidateLensKey)
        assertFalse(coord.hasActiveBackgroundSession)
    }

    @Test
    fun beginSwitch_sameLens_returnsNullWithoutOpeningBackground() {
        val coord = OverlappedLensSwitchCoordinator(initialActiveLensKey = "rear_main")
        assertNull(coord.beginSwitch("rear_main", "rear_main"))
        assertFalse(coord.hasActiveBackgroundSession)
        assertEquals(OverlappedSwitchPhase.IDLE, coord.snapshot().phase)
    }

    @Test
    fun invalidCandidateFrames_areIgnoredAndKeepOutgoingLensAlive() {
        val coord = OverlappedLensSwitchCoordinator(initialActiveLensKey = "rear_main")
        val gen = coord.beginSwitch("rear_main", "rear_uw")
        assertNotNull(gen)
        assertTrue(coord.markTargetSessionConfigured(gen!!))
        assertEquals(OverlappedSwitchPhase.AWAITING_VALID_FRAME, coord.snapshot().phase)
        assertEquals("rear_main", coord.snapshot().activeLensKey)

        val invalidSamples = listOf(
            OverlappedFrameCandidate(0, 2160, 100L, 3),
            OverlappedFrameCandidate(3840, 0, 100L, 3),
            OverlappedFrameCandidate(3840, 2160, 0L, 3),
            OverlappedFrameCandidate(3840, 2160, -5L, 3),
            OverlappedFrameCandidate(3840, 2160, 100L, 2)
        )
        for (sample in invalidSamples) {
            assertEquals(
                OverlappedCommitDecision.IgnoreInvalidFrame,
                coord.tryCommitOnValidFrame(gen, sample)
            )
            assertEquals("rear_main", coord.snapshot().activeLensKey)
            assertEquals(OverlappedSwitchPhase.AWAITING_VALID_FRAME, coord.snapshot().phase)
        }
    }

    @Test
    fun firstValidFrame_commitsOnce_thenReleasesOldLensToIdle() {
        val coord = OverlappedLensSwitchCoordinator(initialActiveLensKey = "rear_main")
        val gen = coord.beginSwitch("rear_main", "rear_uw")!!
        assertTrue(coord.markTargetSessionConfigured(gen))

        val decision = coord.tryCommitOnValidFrame(gen, validFrame)
        assertTrue(decision is OverlappedCommitDecision.Commit)
        val commit = decision as OverlappedCommitDecision.Commit
        assertEquals("rear_main", commit.previousLensKey)
        assertEquals("rear_uw", commit.targetLensKey)
        assertEquals("rear_uw", coord.snapshot().activeLensKey)
        assertEquals(OverlappedSwitchPhase.RELEASING_OLD, coord.snapshot().phase)

        // Second valid frame for same generation must not trigger a duplicate handoff.
        assertEquals(OverlappedCommitDecision.DropStale, coord.tryCommitOnValidFrame(gen, validFrame))

        // Releasing previous lens returns cleanly to IDLE with no background session.
        assertTrue(coord.markOldLensReleased(gen))
        assertEquals(OverlappedSwitchPhase.IDLE, coord.snapshot().phase)
        assertFalse(coord.hasActiveBackgroundSession)
        assertNull(coord.snapshot().candidateLensKey)
    }

    @Test
    fun failedOrTimedOutCandidate_preservesOutgoingLens() {
        val coord = OverlappedLensSwitchCoordinator(initialActiveLensKey = "rear_main")
        val gen = coord.beginSwitch("rear_main", "rear_tele")!!
        assertTrue(coord.markTargetSessionConfigured(gen))

        assertTrue(coord.cancelOrFail(gen, "timeout_waiting_for_frame"))
        val snap = coord.snapshot()
        assertEquals(OverlappedSwitchPhase.FAILED_KEEP_OLD, snap.phase)
        assertEquals("rear_main", snap.activeLensKey)
        assertNull(snap.candidateLensKey)
        assertFalse(coord.hasActiveBackgroundSession)

        // Late frame from the failed candidate must be dropped.
        assertEquals(OverlappedCommitDecision.DropStale, coord.tryCommitOnValidFrame(gen, validFrame))
    }

    @Test
    fun rapidMultiTap_cancelsStaleCandidate_andOnlyLatestLensCommits() {
        val coord = OverlappedLensSwitchCoordinator(initialActiveLensKey = "rear_main")
        val genUw = coord.beginSwitch("rear_main", "rear_uw")!!
        assertTrue(coord.markTargetSessionConfigured(genUw))

        // User taps Telephoto before Ultra-wide produces a valid frame.
        val genTele = coord.beginSwitch("rear_main", "rear_tele")!!
        assertTrue(genTele > genUw)
        assertEquals("rear_main", coord.snapshot().activeLensKey)
        assertEquals("rear_tele", coord.snapshot().candidateLensKey)

        // Stale frame arriving from Ultra-wide must be dropped without disturbing Main.
        assertEquals(OverlappedCommitDecision.DropStale, coord.tryCommitOnValidFrame(genUw, validFrame))
        assertEquals("rear_main", coord.snapshot().activeLensKey)

        // First valid frame from Telephoto commits handoff and signals Main release.
        assertTrue(coord.markTargetSessionConfigured(genTele))
        val commit = coord.tryCommitOnValidFrame(genTele, validFrame) as OverlappedCommitDecision.Commit
        assertEquals("rear_main", commit.previousLensKey)
        assertEquals("rear_tele", commit.targetLensKey)
        assertTrue(coord.markOldLensReleased(genTele))
        assertEquals("rear_tele", coord.snapshot().activeLensKey)
        assertFalse(coord.hasActiveBackgroundSession)
    }

    @Test
    fun camera2AndEngineContract_waitsForValidFrameAndPreservesInstantFallback() {
        val specialCaptureFile = locateSource("app/src/main/java/com/example/camera/Camera2SpecialCapture.kt")
        val specialCapture = specialCaptureFile.readText()
        val mbbStart = specialCapture.indexOf("fun switchNativeYuvDeviceMakeBeforeBreak(")
        assertTrue(mbbStart >= 0)
        val mbbEnd = specialCapture.indexOf("private data class Tuple7<", mbbStart)
        assertTrue(mbbEnd > mbbStart)
        val mbbBody = specialCapture.substring(mbbStart, mbbEnd)

        assertTrue(mbbBody.contains("overlappedSwitchCoordinator.tryCommitOnValidFrame("))
        assertTrue(mbbBody.contains("OverlappedCommitDecision.IgnoreInvalidFrame"))
        assertTrue(mbbBody.contains("OVERLAPPED_FIRST_FRAME_TIMEOUT_MS"))
        assertFalse(
            "switchNativeYuvDeviceMakeBeforeBreak must not clear active timing before frame #1",
            mbbBody.contains("clearFrameTiming()")
        )
        // Old camera must only be released strictly inside the Commit branch after valid frame #1.
        val commitIdx = mbbBody.indexOf("is OverlappedCommitDecision.Commit ->")
        val releaseIdx = mbbBody.indexOf("releasePreviousResourcesAsync(", commitIdx)
        val onConfiguredIdx = mbbBody.indexOf("override fun onConfigured(")
        assertTrue(commitIdx in 0 until releaseIdx)
        assertTrue(releaseIdx < onConfiguredIdx)

        val engineFile = locateSource("app/src/main/java/com/example/camera/CameraEngine.kt")
        val engine = engineFile.readText()
        assertTrue(engine.contains("fun switchRearLensVideoPreviewOverlapped("))
        assertTrue(engine.contains("fun switchRearLensInstantly("))
        assertTrue(engine.contains("fun switchRearLensWhileRecording("))

        val screenFile = locateSource("app/src/main/java/com/example/ui/screens/CameraScreen.kt")
        val screen = screenFile.readText()
        assertTrue(screen.contains("fun handleVideoPreviewOverlappedSwitch()"))
        assertTrue(screen.contains("handleVideoPreviewOverlappedSwitch()"))
        assertTrue(screen.contains("cameraEngine.switchRearLensInstantly("))
        // Overlapped video must skip the two-part UW->1x->2x pre-zoom split and pre-open at t=0.
        assertTrue(screen.contains("val canPreZoomOnSource = crossesUpFromUw && !latestState.isRecording && !overlappedVideoReady"))
        assertTrue(screen.contains("readyToCommitGate = { crossingReached.get() }"))
        // Dual-4K overlapped candidate buffers are right-sized via DualCameraBufferPolicy and exposure/WB snapshot captured before replace.
        assertTrue(mbbBody.contains("DualCameraBufferPolicy.candidateMaxImages("))
        assertTrue(mbbBody.contains("fromTimingSnapshot.replaceFrom(primaryTimingRing)"))
    }

    @Test
    fun seamlessTransition_appliesExposureWbAndFovScaleCompensation() {
        val from = PerLensTimingRing(16)
        val to = PerLensTimingRing(16)
        from.record(100L, 10_000_000L, 1_000_000L, iso = 400, redGain = 1.9f, greenGain = 1.0f, blueGain = 1.3f)
        to.record(200L, 8_000_000L, 800_000L, iso = 400, redGain = 1.6f, greenGain = 1.0f, blueGain = 1.6f)

        val snapshot = PerLensTimingRing(16)
        snapshot.replaceFrom(from)
        assertEquals(from.lastExposureTimeNs, snapshot.lastExposureTimeNs)
        assertEquals(from.lastWbRed, snapshot.lastWbRed, 0.0001f)
        assertEquals(from.lastWbBlue, snapshot.lastWbBlue, 0.0001f)

        val engine = SeamlessLensTransitionEngine(durationMs = 500L)
        engine.trigger(
            fromEquivalentZoom = 1.0f,
            toEquivalentZoom = 1.05f,
            fromTiming = snapshot,
            toTiming = to,
            nowNs = 1_000L,
            animateScale = true,
            awaitFirstFrame = true,
            startScaleOverride = 1.05f
        )
        val out = SeamlessTransitionState()
        engine.sample(out, nowNs = 2_000L, frameTimestampNs = 10_000_000L)
        assertTrue(out.active)
        assertEquals(1.05f, out.scale, 0.005f)
        assertTrue(out.exposureGain > 1.0f)
        assertTrue(out.rgbR > 1.0f)
        assertTrue(out.rgbB < 1.0f)

        // End of transition returns cleanly to unity.
        engine.sample(out, nowNs = 600_000_000L, frameTimestampNs = 600_000_000L)
        assertFalse(out.active)
        assertEquals(1.0f, out.scale, 0.0001f)
        assertEquals(1.0f, out.exposureGain, 0.0001f)
    }

    @Test
    fun timingRing_tracksPerFrameRenderedZoomRatio_acrossReplaceAndClear() {
        val ring = PerLensTimingRing(16)
        ring.record(1000L, 10_000_000L, 500_000L, iso = 200, renderedZoomRatio = 1.0f)
        ring.record(2000L, 10_000_000L, 500_000L, iso = 200, renderedZoomRatio = 1.45f)
        ring.record(3000L, 10_000_000L, 500_000L, iso = 200, renderedZoomRatio = 2.0f)

        // Exact SENSOR_TIMESTAMP lookup returns the exact hardware zoom for that frame.
        assertEquals(1.0f, ring.lookupRenderedZoomRatio(1000L), 0.0001f)
        assertEquals(1.45f, ring.lookupRenderedZoomRatio(2000L), 0.0001f)
        assertEquals(2.0f, ring.lookupRenderedZoomRatio(3000L), 0.0001f)
        // Unknown timestamp falls back to latest rendered zoom ratio.
        assertEquals(2.0f, ring.lookupRenderedZoomRatio(9999L), 0.0001f)

        val copy = PerLensTimingRing(16)
        copy.replaceFrom(ring)
        assertEquals(1.0f, copy.lookupRenderedZoomRatio(1000L), 0.0001f)
        assertEquals(2.0f, copy.lookupRenderedZoomRatio(3000L), 0.0001f)
        assertEquals(2.0f, copy.lastRenderedZoomRatio, 0.0001f)

        copy.clear()
        assertEquals(1.0f, copy.lastRenderedZoomRatio, 0.0001f)
        assertEquals(1.0f, copy.lookupRenderedZoomRatio(1000L), 0.0001f)
    }

    @Test
    fun gpuZoomBridgeContract_isWiredInBlitAndFusedShadersAndPreventsPostCommitDrop() {
        val pipeline = locateSource("app/src/main/java/com/example/camera/CustomVideoPipeline.kt").readText()
        // BLIT_LOG_LUT_FRAGMENT_SHADER must declare and apply uTransitionScale so Portrait/Beauty/2-pass zooms identically.
        val blitStart = pipeline.indexOf("private const val BLIT_LOG_LUT_FRAGMENT_SHADER")
        assertTrue(blitStart >= 0)
        val blitBody = pipeline.substring(blitStart)
        assertTrue(blitBody.contains("uniform float uTransitionScale;"))
        assertTrue(blitBody.contains("vec2 zUv = vTexCoord;"))
        assertTrue(blitBody.contains("texture2D(uTex, zUv)"))
        // uploadTransitionUniforms must divide targetGpu by SENSOR_TIMESTAMP-matched frame hardware zoom.
        assertTrue(pipeline.contains("targetGpu / activeRenderFrameHwZoom.coerceAtLeast(1.0f)"))
        assertTrue(pipeline.contains("realtimeGpuTargetLensKey"))

        val engine = locateSource("app/src/main/java/com/example/camera/CameraEngine.kt").readText()
        // Post-commit zoom frames must never be silently dropped while finally() runs caps/Main dispatch.
        assertTrue(engine.contains("if (recordingLensSwitchPending && !overlappedCandidatePreWarming && !postCommitZoomAllowed) return"))
        assertTrue(engine.contains("postCommitZoomAllowed = true"))
        assertTrue(engine.contains("fun isUsingYuvGpuZoomBridge()"))
        assertTrue(engine.contains("fun setRealtimeGpuTargetLocalZoom("))

        val screen = locateSource("app/src/main/java/com/example/ui/screens/CameraScreen.kt").readText()
        assertTrue(screen.contains("val gpuBridgeActive = overlappedVideoReady && cameraEngine.isUsingYuvGpuZoomBridge()"))
        assertTrue(screen.contains("useGpuZoomBridge = gpuBridgeActive"))
        assertTrue(screen.contains("cameraEngine.setRealtimeGpuTargetLocalZoom("))
        assertTrue(screen.contains("cameraEngine.clearRealtimeGpuTargetLocalZoom()"))
    }

    private fun locateSource(relativePath: String): File {
        val candidates = listOf(File(relativePath), File("..", relativePath))
        return candidates.firstOrNull { it.exists() }
            ?: error("Could not locate $relativePath from ${File(".").absolutePath}")
    }
}
