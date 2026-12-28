package com.example.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

class UnifiedZoomTransitionTest {

    // Motorola moto g96 5G-style dual rear setup: physical 0.7x Ultra-Wide + 1.0x Main Wide
    private val uwLens = ZoomLensDescriptor(
        index = 0,
        isUltraWide = true,
        isTelephoto = false,
        isLogicalMultiCam = false,
        zoomEquivalent = 0.7f,
        hardwareMaxLocalZoom = 10.0f
    )
    private val mainLens = ZoomLensDescriptor(
        index = 1,
        isUltraWide = false,
        isTelephoto = false,
        isLogicalMultiCam = false,
        zoomEquivalent = 1.0f,
        hardwareMaxLocalZoom = 10.0f
    )
    private val dualLenses = listOf(uwLens, mainLens)

    private val expectedUwMaxLocal = 1.0f / 0.7f // 1.4285715x local == 1.0x equivalent!

    private fun readSource(relativePath: String): String {
        val candidates = listOf(
            File("app/src/main/java/$relativePath"),
            File("src/main/java/$relativePath")
        )
        return candidates.first { it.exists() }.readText()
    }

    private fun traceTransition(
        startLens: ZoomLensDescriptor,
        startGlobal: Float,
        targetGlobal: Float,
        steps: Int = 40
    ): List<Triple<Float, Int, Float>> {
        val controller = UnifiedZoomController()
        val frame = ZoomTransitionFrame()
        val gen = controller.startTransition(startGlobal, targetGlobal, nowNs = 0L)
        var currentLens = startLens
        val trace = mutableListOf<Triple<Float, Int, Float>>()

        for (i in 0..steps) {
            val t = i.toFloat() / steps.toFloat()
            val ok = controller.sampleProgress(
                expectedGeneration = gen,
                linearProgress = t,
                currentLens = currentLens,
                lenses = dualLenses,
                globalMin = 0.7f,
                outFrame = frame
            )
            assertTrue("Expected sample to succeed for gen=$gen at t=$t", ok)
            if (frame.targetLensIndex == uwLens.index) {
                val eqZoom = frame.targetLocalZoom * uwLens.zoomEquivalent
                assertTrue(
                    "ULTRA-WIDE EXCEEDED 1.0x EQUIVALENT CROP! local=${frame.targetLocalZoom} eq=$eqZoom (transition $startGlobal -> $targetGlobal at t=$t)",
                    eqZoom <= 1.0005f
                )
                assertTrue(
                    "Ultra-wide local zoom must stay >= 1.0f (got ${frame.targetLocalZoom})",
                    frame.targetLocalZoom >= 1.0f
                )
                currentLens = uwLens
            } else {
                currentLens = mainLens
            }
            trace.add(Triple(frame.logicalGlobalZoom, frame.targetLensIndex, frame.targetLocalZoom))
        }
        return trace
    }

    @Test
    fun timelineCurveUsesTheSameOppoEasingAsThePhotoZoomStop() {
        for (i in 0..100) {
            val progress = i / 100f
            assertEquals(
                evaluateOppoZoomTransitionProgress(progress),
                UnifiedZoomMath.evaluateSmoothCurve(progress),
                0.0001f
            )
        }
    }

    @Test
    fun ultraWideMaxLocalZoom_strictlyCapsAtOneXEquivalent() {
        assertEquals(expectedUwMaxLocal, ultraWideMaxLocalZoom(0.7f, hardwareMaxZoom = 10.0f), 0.0005f)
        assertEquals(1.6666667f, ultraWideMaxLocalZoom(0.6f, hardwareMaxZoom = 10.0f), 0.0005f)
        // Respects hardware cap if lower than 1/uwEq
        assertEquals(1.25f, ultraWideMaxLocalZoom(0.7f, hardwareMaxZoom = 1.25f), 0.0005f)
        assertEquals(expectedUwMaxLocal, uwLens.maxLocalZoom(1.0f), 0.0005f)
        // Even when passed 2x or 10x global zoom, localZoomFor(uw) NEVER exceeds 1.0x equivalent!
        assertEquals(expectedUwMaxLocal, uwLens.localZoomFor(2.0f), 0.0005f)
        assertEquals(expectedUwMaxLocal, uwLens.localZoomFor(10.0f), 0.0005f)
        assertEquals(1.0f, uwLens.localZoomFor(0.7f), 0.0005f)
    }

    @Test
    fun transition_0_7xTo1x_animatesUwUpTo1xThenSwitchesToMain() {
        val trace = traceTransition(uwLens, 0.7f, 1.0f)
        // First frames stay on UW and ramp strictly monotonically toward 1.0x
        assertEquals(uwLens.index, trace.first().second)
        assertEquals(0.7f, trace.first().first, 0.001f)
        assertEquals(1.0f, trace.first().third, 0.001f)

        val switchIdx = trace.indexOfFirst { it.second == mainLens.index }
        assertTrue("Must hand off to Main before/at completion", switchIdx > 0)
        // Frame immediately before switch must already be very close to 1.0x equiv
        val beforeSwitch = trace[switchIdx - 1]
        assertEquals(uwLens.index, beforeSwitch.second)
        assertTrue("UW must zoom close to 1.0x before handoff (got ${beforeSwitch.first})", beforeSwitch.first >= 0.95f)
        // Frame at switch must start Main at 1.0x (zero jump)
        val atSwitch = trace[switchIdx]
        assertEquals(1.0f, atSwitch.third, 0.002f)
        // End exactly on Main 1.0x
        assertEquals(mainLens.index, trace.last().second)
        assertEquals(1.0f, trace.last().first, 0.001f)
        assertEquals(1.0f, trace.last().third, 0.001f)
        // Logical zoom must be strictly non-decreasing
        for (i in 1 until trace.size) {
            assertTrue(trace[i].first >= trace[i - 1].first - 0.0001f)
        }
    }

    @Test
    fun transition_1xTo0_7x_switchesAt1xEquivalenceAndZoomsSmoothlyTo0_7x() {
        val trace = traceTransition(mainLens, 1.0f, 0.7f)
        val firstUwIdx = trace.indexOfFirst { it.second == uwLens.index }
        assertTrue("Must hand off to UW", firstUwIdx >= 0)
        assertTrue(
            "UW must start near 1.0x equiv (got ${trace[firstUwIdx].third * 0.7f})",
            trace[firstUwIdx].third * 0.7f in 0.90f..1.001f
        )
        assertEquals(uwLens.index, trace.last().second)
        assertEquals(0.7f, trace.last().first, 0.001f)
        assertEquals(1.0f, trace.last().third, 0.001f)
        // Logical zoom must be strictly non-increasing
        for (i in 1 until trace.size) {
            assertTrue(trace[i].first <= trace[i - 1].first + 0.0001f)
        }
    }

    @Test
    fun transition_2xTo0_7x_staysOnMainUntil1x_neverInitializesUwAt2x() {
        val trace = traceTransition(mainLens, 2.0f, 0.7f, steps = 80)
        assertEquals(mainLens.index, trace.first().second)
        assertEquals(2.0f, trace.first().third, 0.001f)

        val switchIdx = trace.indexOfFirst { it.second == uwLens.index }
        assertTrue("Must switch from Main to UW at the 1.0x boundary", switchIdx > 0)

        // Every frame BEFORE switch MUST be on Main descending smoothly toward 1.0x
        for (i in 0 until switchIdx) {
            assertEquals(mainLens.index, trace[i].second)
            assertTrue("Main must handle all framing > 1.0x (got ${trace[i].first})", trace[i].first > 0.99f)
        }
        // At handoff, UW must be <= 1.0x equivalent (~1.4286x local), NEVER 2.0x equiv (~2.857x local)!
        val uwEntry = trace[switchIdx]
        val uwEntryEq = uwEntry.third * uwLens.zoomEquivalent
        assertTrue("UW entry equiv zoom must be <= 1.0x (got $uwEntryEq)", uwEntryEq <= 1.001f)
        assertTrue("UW entry equiv zoom must match Main 1.0x closely (got $uwEntryEq)", uwEntryEq >= 0.95f)
        // Exactly ONE lens switch (no ping-ponging!)
        val switches = trace.zipWithNext().count { (a, b) -> a.second != b.second }
        assertEquals("Must perform exactly 1 physical lens switch during 2x -> 0.7x", 1, switches)
        // Ends cleanly on UW 0.7x (local 1.0x)
        assertEquals(uwLens.index, trace.last().second)
        assertEquals(1.0f, trace.last().third, 0.001f)
    }

    @Test
    fun transition_10xTo0_7x_staysOnMainUntil1x_singleSwitch_neverExceedsUw1x() {
        val trace = traceTransition(mainLens, 10.0f, 0.7f, steps = 120)
        assertEquals(mainLens.index, trace.first().second)
        assertEquals(10.0f, trace.first().third, 0.001f)
        val switches = trace.zipWithNext().count { (a, b) -> a.second != b.second }
        assertEquals("Must perform exactly 1 physical lens switch during 10x -> 0.7x", 1, switches)
        val uwEntry = trace.first { it.second == uwLens.index }
        assertTrue("UW entry must never exceed 1.0x equiv", uwEntry.third * uwLens.zoomEquivalent <= 1.001f)
        assertEquals(uwLens.index, trace.last().second)
        assertEquals(1.0f, trace.last().third, 0.001f)
    }

    @Test
    fun transition_0_7xTo2x_and_0_7xTo10x_singleSwitchThrough1xEquivalence() {
        for (target in listOf(2.0f, 10.0f)) {
            val trace = traceTransition(uwLens, 0.7f, target, steps = 100)
            assertEquals(uwLens.index, trace.first().second)
            assertEquals(0.7f, trace.first().first, 0.001f)
            val switches = trace.zipWithNext().count { (a, b) -> a.second != b.second }
            assertEquals("Must perform exactly 1 switch for 0.7x -> ${target}x", 1, switches)
            val mainEntry = trace.first { it.second == mainLens.index }
            assertTrue("Main must enter near 1.0x equiv (got ${mainEntry.third})", mainEntry.third in 1.0f..1.10f)
            assertEquals(mainLens.index, trace.last().second)
            assertEquals(target, trace.last().third, 0.001f)
        }
    }

    @Test
    fun transition_1xTo2x_and_2xTo1x_stayOnMainWithZeroSwitches() {
        val up = traceTransition(mainLens, 1.0f, 2.0f)
        assertTrue(up.all { it.second == mainLens.index })
        assertEquals(2.0f, up.last().third, 0.001f)

        val down = traceTransition(mainLens, 2.0f, 1.0f)
        assertTrue(down.all { it.second == mainLens.index })
        assertEquals(1.0f, down.last().third, 0.001f)
    }

    @Test
    fun rapidRetargeting_continuesFromInstantaneousZoomAndRejectsStaleGeneration() {
        val controller = UnifiedZoomController()
        val frame = ZoomTransitionFrame()

        val gen1 = controller.startTransition(0.7f, 10.0f, nowNs = 0L)
        assertTrue(controller.sampleProgress(gen1, 0.25f, uwLens, dualLenses, 0.7f, frame))
        val midZoom = frame.logicalGlobalZoom
        assertTrue("Expected mid-transition zoom between 0.7x and 10x (got $midZoom)", midZoom > 0.75f && midZoom < 9.5f)

        // Rapidly retarget back to 0.7x mid-transition!
        val gen2 = controller.startTransition(0.7f, 0.7f, nowNs = 100_000_000L)
        assertTrue(gen2 > gen1)
        // Old generation MUST be rejected immediately
        assertFalse(controller.sampleProgress(gen1, 0.5f, mainLens, dualLenses, 0.7f, frame))
        // New generation MUST start from exact instantaneous midZoom (zero jump!)
        assertEquals(midZoom, controller.startGlobalZoom, 0.0001f)
        assertTrue(controller.sampleProgress(gen2, 0.0f, mainLens, dualLenses, 0.7f, frame))
        assertEquals(midZoom, frame.logicalGlobalZoom, 0.0001f)
        // And finish cleanly at 0.7x
        assertTrue(controller.sampleProgress(gen2, 1.0f, uwLens, dualLenses, 0.7f, frame))
        assertEquals(0.7f, frame.logicalGlobalZoom, 0.001f)
        assertEquals(uwLens.index, frame.targetLensIndex)
    }

    @Test
    fun interactiveDrag_neverRetainsUltraWideAbove1xAndMatchesHysteresis() {
        // Dragging UP from UW: crosses to Main immediately at 1.0x
        val stayUw = UnifiedZoomMath.resolveLensForTransition(0.95f, 0.95f, uwLens, dualLenses, isInteractiveDrag = true)
        assertEquals(uwLens.index, stayUw?.index)
        val switchMain = UnifiedZoomMath.resolveLensForTransition(1.00f, 1.00f, uwLens, dualLenses, isInteractiveDrag = true)
        assertEquals(mainLens.index, switchMain?.index)

        // Dragging DOWN from Main: holds Main in tiny dead-band, switches to UW below 0.992x
        val holdMain = UnifiedZoomMath.resolveLensForTransition(0.995f, 0.995f, mainLens, dualLenses, isInteractiveDrag = true)
        assertEquals(mainLens.index, holdMain?.index)
        val switchUw = UnifiedZoomMath.resolveLensForTransition(0.985f, 0.985f, mainLens, dualLenses, isInteractiveDrag = true)
        assertEquals(uwLens.index, switchUw?.index)
    }

    @Test
    fun seamlessTransitionEngine_animateScaleFalse_keepsScaleLockedAt1WhileMatchingExposure() {
        val mainRing = PerLensTimingRing(4).apply {
            record(100L, expNs = 10_000_000L, rollingShutterSkewNs = 16_000_000L, iso = 100, redGain = 1.7f, greenGain = 1.0f, blueGain = 1.4f)
        }
        val uwRing = PerLensTimingRing(4).apply {
            record(100L, expNs = 14_000_000L, rollingShutterSkewNs = 20_000_000L, iso = 125, redGain = 1.5f, greenGain = 1.0f, blueGain = 1.6f)
        }
        val engine = SeamlessLensTransitionEngine()
        val out = SeamlessTransitionState()
        engine.trigger(0.7f, 1.0f, uwRing, mainRing, nowNs = 1_000_000_000L, animateScale = false)

        val s0 = engine.sample(out, 1_000_000_000L)
        assertTrue(s0.active)
        assertEquals("Shader scale must stay 1.0 when unified zoom handles framing", 1.0f, s0.scale, 0.0001f)
        assertTrue("Exposure trim must still be applied smoothly", abs(s0.exposureGain - 1.0f) > 0.001f)
    }

    @Test
    fun sourceWiring_confirmsNoDoubleScaleAndStrictUwCap() {
        val capture = readSource("com/example/camera/Camera2SpecialCapture.kt")
        val pipeline = readSource("com/example/camera/CustomVideoPipeline.kt")
        val preview = readSource("com/example/camera/InstantLensPreviewView.kt")
        val engine = readSource("com/example/camera/CameraEngine.kt")
        val screen = readSource("com/example/ui/screens/CameraScreen.kt")
        val vm = readSource("com/example/ui/CameraViewModel.kt")
        val portrait = readSource("com/example/ui/components/PortraitModeComponents.kt")
        val master = readSource("com/example/ui/components/MasterModeComponents.kt")

        assertTrue(capture.contains("ultraWideMaxLocalZoom("))
        assertTrue(capture.contains("characteristicsCache"))
        assertTrue(pipeline.contains("animateScale = false"))
        assertFalse("InstantLensPreviewView must not apply artificial 1.035x bounce", preview.contains("1.035f"))
        assertTrue(engine.contains("ultraWideMaxLocalZoom("))
        assertTrue(engine.contains("instantSwitchZoomGeneration"))
        assertTrue(vm.contains("ultraWideMaxLocalZoom("))
        assertTrue(screen.contains("UnifiedZoomController"))
        assertTrue(screen.contains("animateUnifiedZoomTo("))
        assertTrue(portrait.contains("zoomRatio = displayZoomRatio"))
        assertTrue(master.contains("zoomRatio = displayZoomRatio"))

        // OPPO-style 400 ms frame-based hand-off & constant-brightness crossfade checks
        assertTrue(
            "CameraScreen must drive the shared Oppo 400ms zoom timeline",
            screen.contains("durationMillis = ZoomStopAnimationDurationMillis")
        )
        assertTrue(
            "InstantLensPreviewView must use the configured overlap duration",
            preview.contains("duration = lensOverlapDurationMs")
        )
        assertTrue(
            "InstantLensPreviewView must track real SurfaceTexture timestamps",
            preview.contains("surface.timestamp") && preview.contains("awaitFreshFrame")
        )
        assertTrue(
            "InstantLensPreviewView must keep outgoing layer opaque during crossfade (zero dark dip)",
            preview.contains("source.alpha = 1f")
        )
        assertTrue(
            "CustomVideoPipeline must anchor transitionEngine on incoming frame timestamp and reject duplicate timestamps",
            pipeline.contains("awaitFirstFrame = true") &&
                pipeline.contains("transitionEngine.onIncomingFramePresented(incoming.timestampNs)") &&
                pipeline.contains("lastRenderedLensFrameTimestampNs") &&
                pipeline.contains("frameTimestampNs = activeRenderFrameTimestampNs")
        )
    }

    @Test
    fun frameBasedHandoff_holdsUntilFirstIncomingFrame_thenAdvancesByFrameTimestampsOver400ms() {
        val mainRing = PerLensTimingRing(4).apply {
            record(100L, expNs = 10_000_000L, rollingShutterSkewNs = 16_000_000L, iso = 100, redGain = 1.7f, greenGain = 1.0f, blueGain = 1.4f)
        }
        val uwRing = PerLensTimingRing(4).apply {
            record(100L, expNs = 14_000_000L, rollingShutterSkewNs = 20_000_000L, iso = 125, redGain = 1.5f, greenGain = 1.0f, blueGain = 1.6f)
        }
        val engine = SeamlessLensTransitionEngine()
        val out = SeamlessTransitionState()

        val triggerWallNs = 1_000_000_000L
        engine.trigger(
            fromEquivalentZoom = 0.7f,
            toEquivalentZoom = 1.0f,
            fromTiming = uwRing,
            toTiming = mainRing,
            nowNs = triggerWallNs,
            animateScale = false,
            awaitFirstFrame = true
        )
        assertEquals(SeamlessLensTransitionEngine.TransitionStage.AWAITING_FIRST_FRAME, engine.currentStage)

        // During the 60 ms pipeline wait before first incoming frame, hold exact t = 0 state.
        val held0 = engine.sample(out, nowNs = triggerWallNs + 30_000_000L, frameTimestampNs = 0L)
        val initialGain = held0.exposureGain
        assertTrue(held0.active)
        assertTrue(engine.isAwaitingFirstFrame)

        val held1 = engine.sample(out, nowNs = triggerWallNs + 60_000_000L, frameTimestampNs = 0L)
        assertEquals("Held gain must not decay before incoming frame arrives", initialGain, held1.exposureGain, 0.0001f)

        // First genuinely new sensor frame arrives!
        val firstFrameTsNs = 50_000_000_000L
        assertTrue(engine.onIncomingFramePresented(firstFrameTsNs, nowNs = triggerWallNs + 75_000_000L))
        assertEquals(SeamlessLensTransitionEngine.TransitionStage.SETTLING, engine.currentStage)
        assertFalse(engine.onIncomingFramePresented(firstFrameTsNs + 33_000_000L))

        // Mid-transition sampled purely by frame timestamps (250 ms after first frame)
        val mid = engine.sample(out, nowNs = triggerWallNs + 75_000_000L, frameTimestampNs = firstFrameTsNs + 250_000_000L)
        assertTrue(mid.active)
        assertTrue("Gain must decay smoothly toward 1.0", abs(mid.exposureGain - 1.0f) < abs(initialGain - 1.0f))

        // Still active at 380 ms after first frame
        val nearEnd = engine.sample(out, nowNs = triggerWallNs + 75_000_000L, frameTimestampNs = firstFrameTsNs + 380_000_000L)
        assertTrue("400 ms curve must stay active at 380 ms", nearEnd.active)

        // Completes cleanly at 400 ms after first frame
        val done = engine.sample(out, nowNs = triggerWallNs + 75_000_000L, frameTimestampNs = firstFrameTsNs + 400_000_000L)
        assertFalse(done.active)
        assertEquals(SeamlessLensTransitionEngine.TransitionStage.IDLE, engine.currentStage)
        assertEquals(1.0f, done.exposureGain, 0.0001f)
        assertEquals(1.0f, done.scale, 0.0001f)
    }

    @Test
    fun frameBasedHandoff_releasesHoldAfterSafetyTimeoutIfSensorStalls() {
        val engine = SeamlessLensTransitionEngine()
        val out = SeamlessTransitionState()
        val t0 = 2_000_000_000L
        engine.trigger(1.0f, 0.7f, nowNs = t0, animateScale = true, awaitFirstFrame = true)
        assertTrue(engine.isAwaitingFirstFrame)

        // Before 160 ms timeout -> still awaiting
        engine.sample(out, nowNs = t0 + 100_000_000L, frameTimestampNs = 0L)
        assertTrue(engine.isAwaitingFirstFrame)

        // At timeout -> releases into SETTLING so preview can never freeze
        engine.sample(out, nowNs = t0 + SeamlessLensTransitionEngine.MAX_FRAME_HOLD_NS, frameTimestampNs = 0L)
        assertEquals(SeamlessLensTransitionEngine.TransitionStage.SETTLING, engine.currentStage)
    }

    @Test
    fun animateUnifiedZoomTo_usesFrameSyncedChoreographerLoop_withoutDoubleEasingOrHold() {
        val screen = readSource("com/example/ui/screens/CameraScreen.kt")
        val fnStart = screen.indexOf("fun animateUnifiedZoomTo(")
        assertTrue("animateUnifiedZoomTo must exist", fnStart >= 0)
        val timelineStart = screen.indexOf("unifiedZoomController.sample(", fnStart)
        assertTrue("Unified timeline sample(...) call must exist", timelineStart > fnStart)
        val driverBlock = screen.substring(fnStart, minOf(screen.length, timelineStart + 600))
        assertTrue(
            "animateUnifiedZoomTo must drive transitions via Choreographer withFrameNanos",
            driverBlock.contains("withFrameNanos")
        )
        assertTrue(
            "animateUnifiedZoomTo must guard live control zoom updates via isUnifiedZoomAnimating",
            driverBlock.contains("cameraEngine.isUnifiedZoomAnimating = true")
        )
        assertTrue(
            "animateUnifiedZoomTo must hold timeline clock during async Photo IO rather than skipping forward",
            driverBlock.contains("unifiedZoomController.holdTimeline(")
        )
        val fnEnd = screen.indexOf("fun selectRearLensWithTransition(", timelineStart)
            .takeIf { it > timelineStart } ?: minOf(screen.length, timelineStart + 5000)
        val callBlock = screen.substring(timelineStart, fnEnd)
        assertTrue(
            "animateUnifiedZoomTo must pass holdBeforeInstantSwitchMs = 0L in BOTH Photo and Video",
            callBlock.contains("holdBeforeInstantSwitchMs = handoffHoldDurationMs")
        )
        assertFalse(
            "animateUnifiedZoomTo Choreographer loop must NOT double-apply ZoomStopAnimationEasing",
            callBlock.contains("easing = ZoomStopAnimationEasing")
        )
    }

    @Test
    fun transition_1xTo0_7x_staysOnMainAtT0_noPrematureCroppedUwFrame() {
        val controller = UnifiedZoomController()
        val frame = ZoomTransitionFrame()
        val gen = controller.startTransition(1.0f, 0.7f, nowNs = 0L)
        assertTrue(controller.sampleProgress(gen, 0.0f, mainLens, dualLenses, 0.7f, frame))
        assertEquals(
            "Frame 0 of 1x -> 0.7x MUST stay on Main (never swap to paused cropped-1x UW frame before motion starts)",
            mainLens.index,
            frame.targetLensIndex
        )
        assertFalse(frame.requiresLensSwitch)
        assertEquals(1.0f, frame.targetLocalZoom, 0.001f)
    }

    @Test
    fun holdAndResumeTimeline_preservesZoomAndReleasesAtTimeout() {
        val controller = UnifiedZoomController()
        val frame = ZoomTransitionFrame()
        val gen = controller.startTransition(0.7f, 2.0f, nowNs = 0L)

        // Advance 120 ms smoothly
        assertTrue(controller.sample(gen, 120_000_000L, uwLens, dualLenses, 0.7f, frame))
        val heldZoom = frame.logicalGlobalZoom
        assertTrue(heldZoom > 0.75f && heldZoom < 1.95f)

        // Hold for 60 ms while awaiting cold Photo Camera2 IO -> logical zoom must NOT teleport
        controller.holdTimeline(gen, 120_000_000L)
        assertTrue(controller.sample(gen, 180_000_000L, uwLens, dualLenses, 0.7f, frame))
        assertEquals(heldZoom, frame.logicalGlobalZoom, 0.0005f)

        // Resume at 180 ms -> continues seamlessly from heldZoom without jump
        controller.resumeTimeline(gen, 180_000_000L)
        assertEquals(60_000_000L, controller.lastPausedTotalNs)
        assertTrue(controller.sample(gen, 196_000_000L, uwLens, dualLenses, 0.7f, frame))
        assertTrue("Expected slight forward motion after resume", frame.logicalGlobalZoom >= heldZoom)
        assertTrue("Must not teleport past 1.5x after 16 ms resume step", frame.logicalGlobalZoom < heldZoom * 1.15f)

        // Safety timeout: holding >= MAX_TIMELINE_HOLD_NS auto-releases so preview cannot freeze
        controller.holdTimeline(gen, 200_000_000L)
        val afterTimeout = 200_000_000L + UnifiedZoomController.MAX_TIMELINE_HOLD_NS + 50_000_000L
        assertTrue(controller.sample(gen, afterTimeout, mainLens, dualLenses, 0.7f, frame))
        assertTrue("Timeline must release after MAX_TIMELINE_HOLD_NS", frame.logicalGlobalZoom > heldZoom)
    }

    @Test
    fun fullMatrix_60fpsFrameSynced_telemetryAndSmoothnessAllDirections() {
        val frameNs = 16_666_667L // 60 FPS Choreographer tick
        val matrix = listOf(
            Triple(uwLens, 0.7f, 1.0f) to 1,
            Triple(mainLens, 1.0f, 0.7f) to 1,
            Triple(uwLens, 0.7f, 2.0f) to 1,
            Triple(mainLens, 2.0f, 0.7f) to 1,
            Triple(mainLens, 1.0f, 2.0f) to 0,
            Triple(mainLens, 2.0f, 1.0f) to 0,
            Triple(uwLens, 0.7f, 10.0f) to 1,
            Triple(mainLens, 10.0f, 0.7f) to 1
        )
        for ((spec, expectedHandoffs) in matrix) {
            val (startLens, fromZ, toZ) = spec
            val controller = UnifiedZoomController()
            val frame = ZoomTransitionFrame()
            val gen = controller.startTransition(fromZ, toZ, nowNs = 0L, anchorOnFirstFrame = true)
            var currentLens = startLens
            var tNs = 0L
            val zoomSamples = mutableListOf<Float>()
            var handoffs = 0

            while (tNs <= 700_000_000L) {
                val ok = controller.sample(gen, tNs, currentLens, dualLenses, 0.7f, frame)
                assertTrue(ok)
                if (frame.requiresLensSwitch) {
                    handoffs++
                    currentLens = if (frame.targetLensIndex == uwLens.index) uwLens else mainLens
                }
                zoomSamples.add(frame.logicalGlobalZoom)
                if (frame.finished) break
                tNs += frameNs
            }

            assertTrue("Transition $fromZ -> $toZ must finish", frame.finished)
            assertEquals("Wrong handoff count for $fromZ -> $toZ", expectedHandoffs, handoffs)
            assertEquals(toZ, zoomSamples.last(), 0.002f)

            // Verify no mid-transition pause/stall around 1.0x on direct 0.7x <-> 2x / 10x transitions
            if (abs(fromZ - toZ) >= 1.2f) {
                val interior = zoomSamples.subList(2, zoomSamples.size - 2)
                for (i in 1 until interior.size) {
                    val step = abs(kotlin.math.ln((interior[i] / interior[i - 1]).toDouble())).toFloat()
                    assertTrue(
                        "Mid-transition pause detected in $fromZ -> $toZ at frame $i (step=$step, z=${interior[i]})",
                        step > 0.0005f
                    )
                }
            }
            // Verify smooth acceleration/deceleration (no giant single-frame jump)
            assertTrue(
                "Excessive single-frame jump in $fromZ -> $toZ (maxLogStep=${controller.lastMaxLogStep})",
                controller.lastMaxLogStep < 0.25f
            )
            assertTrue("Expected ~24-26 frames for the shared 400ms transition at 60 FPS, got ${controller.lastFrameCount}", controller.lastFrameCount in 23..27)
        }
    }

    @Test
    fun fullZoomMatrix_forwardReverseAndRandomJumps_areMonotonicWithExactSingleSwitch() {
        val chains = listOf(
            // Forward progression 0.7 -> 1 -> 2 -> 5 -> 10
            Triple(uwLens, 0.7f, 1.0f) to 1,
            Triple(mainLens, 1.0f, 2.0f) to 0,
            Triple(mainLens, 2.0f, 5.0f) to 0,
            Triple(mainLens, 5.0f, 10.0f) to 0,
            // Reverse progression 10 -> 5 -> 2 -> 1 -> 0.7
            Triple(mainLens, 10.0f, 5.0f) to 0,
            Triple(mainLens, 5.0f, 2.0f) to 0,
            Triple(mainLens, 2.0f, 1.0f) to 0,
            Triple(mainLens, 1.0f, 0.7f) to 1,
            // Random jumps
            Triple(uwLens, 0.7f, 5.0f) to 1,
            Triple(mainLens, 10.0f, 0.7f) to 1,
            Triple(mainLens, 2.0f, 0.7f) to 1
        )
        for ((spec, expectedSwitches) in chains) {
            val (startLens, fromZ, toZ) = spec
            val trace = traceTransition(startLens, fromZ, toZ, steps = 80)
            val lensSequence = listOf(startLens.index) + trace.map { it.second }
            val switches = lensSequence.zipWithNext().count { (a, b) -> a != b }
            assertEquals("Wrong switch count for $fromZ -> $toZ", expectedSwitches, switches)
            assertEquals(fromZ, trace.first().first, 0.002f)
            assertEquals(toZ, trace.last().first, 0.002f)
            val zoomingIn = toZ >= fromZ
            for (i in 1 until trace.size) {
                if (zoomingIn) {
                    assertTrue("Non-monotonic zoom-in $fromZ->$toZ at $i", trace[i].first >= trace[i - 1].first - 0.0002f)
                } else {
                    assertTrue("Non-monotonic zoom-out $fromZ->$toZ at $i", trace[i].first <= trace[i - 1].first + 0.0002f)
                }
            }
        }

        // Verify exact forward/reverse log-space curve parity at mid-transition
        val fwd = traceTransition(uwLens, 0.7f, 10.0f, steps = 50)
        val rev = traceTransition(mainLens, 10.0f, 0.7f, steps = 50)
        for (i in 0..50) {
            val logFwd = kotlin.math.ln(fwd[i].first / 0.7f) / kotlin.math.ln(10.0f / 0.7f)
            val logRev = kotlin.math.ln(10.0f / rev[i].first) / kotlin.math.ln(10.0f / 0.7f)
            assertEquals("Forward/reverse curve asymmetry at step $i", logFwd, logRev, 0.002f)
        }
    }

    @Test
    fun directToUltraWide_2x_3x_10x_1x_anchorFrame0AndNeverJumpToCropped1x() {
        val startZooms = listOf(1.0f, 2.0f, 3.0f, 10.0f)
        val frameNs = 16_666_667L
        for (startZ in startZooms) {
            val controller = UnifiedZoomController()
            val frame = ZoomTransitionFrame()
            // Simulate a 40 ms gap before the first vsync frame arrives.
            val gen = controller.startTransition(startZ, 0.7f, nowNs = 0L, anchorOnFirstFrame = true)
            var currentLens = mainLens
            var tNs = 40_000_000L
            val firstOk = controller.sample(gen, tNs, currentLens, dualLenses, 0.7f, frame)
            assertTrue("First sample must succeed for $startZ -> 0.7x", firstOk)
            assertEquals(
                "Frame 0 of $startZ -> 0.7x must start from exact current FOV",
                startZ,
                frame.logicalGlobalZoom,
                0.001f
            )
            assertEquals(
                "Frame 0 of $startZ -> 0.7x must stay on Main",
                mainLens.index,
                frame.targetLensIndex
            )
            assertFalse("Frame 0 of $startZ -> 0.7x must not switch prematurely", frame.requiresLensSwitch)

            var prevGlobal = frame.logicalGlobalZoom
            var switches = 0
            var uwEntryEq = 0f
            tNs += frameNs
            while (tNs <= 700_000_000L) {
                assertTrue(controller.sample(gen, tNs, currentLens, dualLenses, 0.7f, frame))
                assertTrue(
                    "Zoom must stay monotonically non-increasing for $startZ -> 0.7x (prev=$prevGlobal, cur=${frame.logicalGlobalZoom})",
                    frame.logicalGlobalZoom <= prevGlobal + 0.0005f
                )
                if (frame.requiresLensSwitch) {
                    switches++
                    assertEquals(uwLens.index, frame.targetLensIndex)
                    uwEntryEq = frame.targetLocalZoom * uwLens.zoomEquivalent
                    assertTrue(
                        "UW entry eq zoom for $startZ -> 0.7x must be <= 1.0x (got $uwEntryEq)",
                        uwEntryEq <= 1.001f
                    )
                    currentLens = uwLens
                }
                prevGlobal = frame.logicalGlobalZoom
                if (frame.finished) break
                tNs += frameNs
            }
            assertTrue("Transition $startZ -> 0.7x must finish", frame.finished)
            assertEquals("Expected exactly 1 switch for $startZ -> 0.7x", 1, switches)
            assertEquals(uwLens.index, frame.targetLensIndex)
            assertEquals(0.7f, frame.logicalGlobalZoom, 0.001f)
            assertEquals(1.0f, frame.targetLocalZoom, 0.001f)
        }
    }

    @Test
    fun directToUltraWide_sourceWiring_guardsStaleStandbyAndPipelineLag() {
        val preview = readSource("com/example/camera/InstantLensPreviewView.kt")
        val capture = readSource("com/example/camera/Camera2SpecialCapture.kt")
        val engine = readSource("com/example/camera/CameraEngine.kt")
        val screen = readSource("com/example/ui/screens/CameraScreen.kt")

        assertTrue(
            "InstantLensPreviewView must gate warmup skip on skipWarmupIfPrewarmed",
            preview.contains("skipWarmupIfPrewarmed && hasFreshPreparedTargetFrames")
        )
        assertTrue(
            "Camera2SpecialCapture must track rendered CaptureResult zoom",
            capture.contains("fun renderedGlobalZoomForActiveLens(") &&
                capture.contains("fun isLensRenderedZoomMatchedForHandoff(") &&
                capture.contains("private fun extractRenderedZoomRatio(")
        )
        assertTrue(
            "CameraEngine must expose Main rendered-zoom readiness, bypass stale UI key during animation, and disable warmup skip on cold Photo handoff",
            engine.contains("fun isMainReadyForUltraWideHandoff(") &&
                engine.contains("bypassStaleUiCheck") &&
                engine.contains("!isUnifiedZoomAnimating &&") &&
                engine.contains("commitTargetLens(skipWarmupIfPrewarmed = false)") &&
                engine.contains("commitTargetLens(skipWarmupIfPrewarmed = renderedMatched)")
        )
        assertTrue(
            "CameraScreen must anchor frame 0, await Main rendered zoom settle before UW handoff, and stop loop on reopen fallback",
            screen.contains("startTransition(startGlobal, targetGlobal, anchorOnFirstFrame = true)") &&
                screen.contains("cameraEngine.isMainReadyForUltraWideHandoff(mainEq)") &&
                screen.contains("awaitingMainSettleForUw") &&
                screen.contains("if (pendingLensZoomTransition != null)")
        )
    }
}
