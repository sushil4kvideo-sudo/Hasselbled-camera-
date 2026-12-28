package com.example.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

class InstantSwitchOptimizationTest {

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

    @Test
    fun perLensTimingRings_remainIsolatedUnderInterleavedDualSensorWrites() {
        val mainRing = PerLensTimingRing(16)
        val uwRing = PerLensTimingRing(16)

        // Simulate 20 interleaved frames at 30fps with distinct exposure & rolling-shutter skew
        for (i in 1L..20L) {
            val mainTs = 1_000_000_000L + i * 33_333_333L
            val uwTs = 1_000_005_000L + i * 33_333_333L
            mainRing.record(mainTs, expNs = 8_000_000L + i, rollingShutterSkewNs = 16_000_000L, iso = 100)
            uwRing.record(uwTs, expNs = 12_000_000L + i, rollingShutterSkewNs = 22_000_000L, iso = 200)
        }

        // Latest 16 frames must resolve to their exact lens-specific values without cross-contamination
        val checkMainTs = 1_000_000_000L + 19L * 33_333_333L
        val checkUwTs = 1_000_005_000L + 19L * 33_333_333L
        assertEquals(8_000_019L, mainRing.lookupExposureTimeNs(checkMainTs))
        assertEquals(16_000_000L, mainRing.lookupRollingShutterSkewNs(checkMainTs))
        assertEquals(12_000_019L, uwRing.lookupExposureTimeNs(checkUwTs))
        assertEquals(22_000_000L, uwRing.lookupRollingShutterSkewNs(checkUwTs))
        assertEquals(100, mainRing.lastIso)
        assertEquals(200, uwRing.lastIso)
    }

    @Test
    fun dualLensEisCoordinator_prewarmsStandbyAndEliminatesSevenFrameDelay() {
        val coordinator = DualLensEisCoordinator(defaultLookaheadDepth = 7)
        val mainCal = PerLensEisCalibration(
            lensKey = "cam0_phys2",
            focalLengthPx = 2560f,
            sensorOrientationDeg = 90,
            isFrontCamera = false,
            isTimestampSourceRealtime = true,
            width = 3840,
            height = 2160,
            zoomRatio = 1.0f
        )
        val uwCal = PerLensEisCalibration(
            lensKey = "cam0_phys3",
            focalLengthPx = 1536f,
            sensorOrientationDeg = 90,
            isFrontCamera = false,
            isTimestampSourceRealtime = true,
            width = 3840,
            height = 2160,
            zoomRatio = 1.0f
        )
        coordinator.registerLens(mainCal)
        coordinator.registerLens(uwCal)

        val fakeGyro: (Long, Long, DoubleArray) -> Boolean = { fromNs, toNs, out ->
            val dtSec = (toNs - fromNs) / 1_000_000_000.0
            out[0] = 0.08 * dtSec // realistic handheld pitch wobble
            out[1] = -0.05 * dtSec // yaw drift
            out[2] = 0.02 * dtSec // subtle roll
            true
        }

        // Pre-warm Ultra-Wide continuously in background using 10 metadata-only frames (0 MB 4K pixel copy)
        var ts = 10_000_000_000L
        for (i in 0 until 10) {
            ts += 33_333_333L
            val ok = coordinator.ingestBackgroundFrameMetadata(
                lensKey = uwCal.lensKey,
                frameTimestampNs = ts,
                exposureTimeNs = 10_000_000L,
                rollingShutterSkewNs = 18_000_000L,
                sensorElapsedRealtimeNs = ts,
                integrateSignedFn = fakeGyro,
                targetDepth = 7
            )
            assertTrue("Background frame $i should be accepted", ok)
        }

        val uwState = coordinator.stateFor(uwCal.lensKey)
        assertNotNull(uwState)
        assertTrue("Standby UW must be pre-warmed BEFORE switch", uwState!!.isPrewarmed)
        assertTrue("Pre-warmed frame count should be >= 7", uwState.prewarmedFrames >= 7L)

        // Switch immediately to Ultra-Wide -> must report WARM (no 7-frame delay!)
        val warmOnSwitch = coordinator.switchActiveLens(uwCal)
        assertTrue("Switch to pre-warmed UW must be warm immediately", warmOnSwitch)
        assertEquals(1L, coordinator.seamlessSwitchCount)
        assertEquals(0L, coordinator.coldSwitchCount)

        // Frame 0 right after switch MUST immediately emit a stabilized transform
        ts += 33_333_333L
        val frame0Tx = coordinator.emitImmediateForPrewarmedFrame(
            state = coordinator.activeState()!!,
            config = uwCal.toEisConfig(),
            frameTimestampNs = ts,
            motionTimestampNs = ts,
            exposureTimeNs = 10_000_000L,
            rollingShutterSkewNs = 18_000_000L,
            integrateSignedFn = fakeGyro
        )
        assertTrue("Frame 0 after switch must have lookaheadActive=true", frame0Tx.lookaheadActive)
        assertEquals(
            "Frame 0 EIS+ transform must match the exact incoming frame timestamp (zero 200ms gyro lag)",
            ts,
            frame0Tx.matchedFrameTimestampNs
        )
        assertTrue("Frame 0 crop zoom must stay valid", frame0Tx.zoomInv in 0.5f..1.0f)

        // Verify Main lens independent state was NOT wiped by UW activity
        assertEquals(0L, coordinator.stateFor(mainCal.lensKey)?.prewarmedFrames)
    }

    @Test
    fun seamlessTransitionEngine_andExposureMatcher_interpolateSmoothlyWithoutOvershoot() {
        val mainRing = PerLensTimingRing(8).apply {
            record(1000L, expNs = 10_000_000L, rollingShutterSkewNs = 16_000_000L, iso = 100, redGain = 1.8f, greenGain = 1.0f, blueGain = 1.5f)
        }
        val uwRing = PerLensTimingRing(8).apply {
            record(1000L, expNs = 12_000_000L, rollingShutterSkewNs = 20_000_000L, iso = 125, redGain = 1.6f, greenGain = 1.0f, blueGain = 1.7f)
        }
        val engine = SeamlessLensTransitionEngine()
        val out = SeamlessTransitionState()

        val startNs = 5_000_000_000L
        engine.trigger(
            fromEquivalentZoom = 0.7f,
            toEquivalentZoom = 1.0f,
            fromTiming = uwRing,
            toTiming = mainRing,
            nowNs = startNs
        )

        val s0 = engine.sample(out, startNs)
        assertTrue(s0.active)
        val startScale = s0.scale
        val startGain = s0.exposureGain
        assertTrue("Zoom-in should start slightly above 1.0", startScale > 1.01f)
        assertTrue("Start exposure gain must be gently clamped", startGain in 0.85f..1.18f)

        val sMid = engine.sample(out, startNs + 200_000_000L)
        assertTrue(sMid.active)
        assertTrue("Scale must settle monotonically toward 1.0", sMid.scale < startScale && sMid.scale > 1.0f)
        assertTrue(
            "Exposure gain must decay monotonically toward 1.0",
            abs(sMid.exposureGain - 1.0f) < abs(startGain - 1.0f)
        )

        val sStillActive = engine.sample(out, startNs + 380_000_000L)
        assertTrue("Transition must still be active before the shared 400ms endpoint", sStillActive.active)

        val sEnd = engine.sample(out, startNs + 400_000_000L)
        assertFalse(sEnd.active)
        assertEquals(1.0f, sEnd.scale, 0.0001f)
        assertEquals(1.0f, sEnd.exposureGain, 0.0001f)
        assertEquals(1.0f, sEnd.rgbR, 0.0001f)
        assertEquals(1.0f, sEnd.rgbB, 0.0001f)
    }

    @Test
    fun thermalGovernor_adaptsOverheadWithoutDisablingStandbyOrLowering4k() {
        val gov = ThermalAndMemoryAdaptiveGovernor()
        assertEquals(ThermalAndMemoryAdaptiveGovernor.PressureTier.NORMAL, gov.currentTier)
        assertEquals(1, gov.standbyEisMetadataStride())
        assertEquals(9, gov.maxRecycledSlots(isUhd = true))
        assertTrue(gov.shouldKeepStandbyLensWarm)
        assertTrue(gov.shouldPreserveFullResolution)

        gov.updateThermalStatus(2) // THERMAL_STATUS_MODERATE
        assertEquals(ThermalAndMemoryAdaptiveGovernor.PressureTier.ELEVATED, gov.currentTier)
        assertEquals(6, gov.maxRecycledSlots(isUhd = true))
        assertTrue(gov.shouldKeepStandbyLensWarm)
        assertTrue(gov.shouldPreserveFullResolution)

        gov.updateThermalStatus(3) // THERMAL_STATUS_SEVERE
        assertEquals(ThermalAndMemoryAdaptiveGovernor.PressureTier.CRITICAL, gov.currentTier)
        assertEquals(2, gov.standbyEisMetadataStride())
        assertEquals(4, gov.maxRecycledSlots(isUhd = true))
        assertTrue("Must NEVER disable standby lens", gov.shouldKeepStandbyLensWarm)
        assertTrue("Must NEVER reduce 4K resolution", gov.shouldPreserveFullResolution)
    }

    @Test
    fun photoPreviewHandoff_hasOneOwnerAndArmsFreshFrameBeforePublishingSelection() {
        val engine = readCameraSource("CameraEngine.kt")
        val screen = readScreenSource("CameraScreen.kt")
        val start = engine.indexOf("private fun setInstantNativePreviewSource(")
        val end = engine.indexOf("fun updateLatestCameraUiState", start)
        assertTrue("CameraEngine preview selection method must exist", start >= 0 && end > start)
        val handoff = engine.substring(start, end)
        val armFrameWait = handoff.indexOf("view.setActiveUltraWide(")
        val publishSelection = handoff.indexOf("_instantNativePreviewIsUltraWide.value = isUltraWide")
        assertTrue("The TextureView fresh-frame handoff must be armed first", armFrameWait >= 0)
        assertTrue("Compose selection state must be published after the handoff is armed",
            publishSelection > armFrameWait)
        assertTrue(handoff.contains("awaitFreshFrame = awaitFreshFrame"))
        assertTrue(handoff.contains("frameBasedHandoff = frameBasedHandoff"))
        assertFalse("AndroidView must not issue a competing default lens transition",
            screen.contains("it.setActiveUltraWide(instantNativePreviewIsUltraWide)"))
        assertTrue("The registered native preview view must not be reinitialized on every recomposition",
            engine.contains("if (latestInstantLensPreviewView === view) return"))
    }

    @Test
    fun videoInstantHandoff_waitsForCamera2AcceptanceAndFirstProcessedTargetFrame() {
        val engine = readCameraSource("CameraEngine.kt")
        val pipeline = readCameraSource("CustomVideoPipeline.kt")
        val screen = readScreenSource("CameraScreen.kt")

        val videoBranchStart = engine.indexOf("if (videoSwitchCompletion != null && state.isVideoActive)")
        val photoBranchStart = engine.indexOf("// Photo preview fast-path", videoBranchStart)
        assertTrue("Native Video instant-switch branch must exist", videoBranchStart >= 0)
        assertTrue("Video branch must end before the Photo fast-path", photoBranchStart > videoBranchStart)
        val videoBranch = engine.substring(videoBranchStart, photoBranchStart)
        val requestAccepted = videoBranch.indexOf("val requestAccepted =")
        val completion = videoBranch.indexOf("videoSwitchCompletion(handoffAccepted)")
        assertTrue("Camera2 repeating request must be evaluated before completing the switch", requestAccepted >= 0 && completion > requestAccepted)
        assertFalse("Do not tell Compose the Video switch succeeded before Camera2 accepts it", videoBranch.contains("onComplete(true)"))
        assertTrue("Compose completion must be dispatched back to Main", videoBranch.contains("scope.launch(Dispatchers.Main.immediate)"))

        val renderStart = pipeline.indexOf("private fun renderAndEncodeFrame(")
        val firstFrameSignal = pipeline.indexOf("val frameHandoffReady = onFirstFrameAfterLensSwitch", renderStart)
        val previewSwap = maxOf(
            pipeline.lastIndexOf("EGL14.eglSwapBuffers(eglDisplay, previewEglSurface)", firstFrameSignal),
            pipeline.lastIndexOf("EGL14.eglSwapBuffers(eglDisplay, eglSurface)", firstFrameSignal)
        )
        assertTrue("YUV pipeline must publish a frame-handoff callback", firstFrameSignal > renderStart)
        assertTrue(
            "The callback must run only after the two-frame warmup reached either the preview-only or recording preview EGL surface",
            previewSwap > renderStart && firstFrameSignal > previewSwap
        )
        assertTrue("Keep the old preview through Oppo's two fresh-frame warmup buffers", pipeline.contains("if (switchWindowFramesRemaining == 15)"))

        assertTrue("CameraEngine must expose the rendered frame serial to the UI", engine.contains("instantLensSwitchFirstFrameSerial: StateFlow<Long>"))
        assertTrue("CameraEngine must bind the serial to the processed YUV first-frame callback", engine.contains("yuvVideoPipeline.onFirstFrameAfterLensSwitch ="))
        assertTrue("Video preview must retain the outgoing image until the new processed frame arrives", screen.contains("videoLensSwitchAwaitingFirstFrame"))
        assertTrue("Video preview release must be driven by a newer rendered-frame serial", screen.contains("instantLensSwitchFirstFrameSerial > videoLensSwitchFrameBaseline"))
        assertTrue("Only Oppo's eligible frame-based presets should use the Video snapshot blend", screen.contains("frameBasedHandoff && latestState.settings.frameBasedLensHandoffEnabled"))
        assertTrue("Video's in-flight Camera2 request must hold the same zoom generation", screen.contains("cameraRequestSafetyHoldMs = if (videoModeSnapshot)"))
        assertTrue("Video zoom requests must follow the selected recording frame cadence", screen.contains("videoZoomDispatchIntervalNs = if (videoModeSnapshot)"))
        assertTrue("Lens boundary and final zoom frames must bypass cadence throttling", screen.contains("val forceCameraZoomDispatch = zoomFrameScratch.requiresLensSwitch || zoomFrameScratch.finished"))
    }

    @Test
    fun sourceWiring_confirmsInstantSwitchEisAndTimingFixes() {
        val capture = readCameraSource("Camera2SpecialCapture.kt")
        val pipeline = readCameraSource("CustomVideoPipeline.kt")
        val engine = readCameraSource("CameraEngine.kt")
        val preview = readCameraSource("InstantLensPreviewView.kt")
        val screen = readScreenSource("CameraScreen.kt")

        // Isolated per-lens timing rings + separate standby thread + reduced standby 4K buffer count
        assertTrue(capture.contains("private val primaryTimingRing = PerLensTimingRing(16)"))
        assertTrue(capture.contains("private val standbyTimingRing = PerLensTimingRing(16)"))
        assertTrue(capture.contains("ProCamCam2StandbyIngest"))
        assertTrue(capture.contains("ingestBackgroundLensMetadata("))
        assertTrue(capture.contains("Camera2HdrDynamicRangeHelper.chooseDynamicRangeTonemapMode("))
        assertTrue(capture.contains("lensHandoffStartZoom("))
        assertTrue(capture.contains("lastNativeEvIndex"))

        // Continuous dual-lens EIS+ + shader transition uniforms
        assertTrue(pipeline.contains("private val dualLensEisCoordinator = DualLensEisCoordinator"))
        assertTrue(pipeline.contains("fun switchToPrewarmedLens("))
        assertTrue(pipeline.contains("fun ingestBackgroundLensMetadata("))
        assertTrue(pipeline.contains("uTransitionScale"))
        assertTrue(pipeline.contains("uTransitionGain"))
        assertTrue(pipeline.contains("uTransitionRgbGain"))
        assertTrue(pipeline.contains("thermalGovernor.maxRecycledSlots("))

        // CameraEngine wires switchToPrewarmedLens + caps cache + thermal listener
        assertTrue(engine.contains("nativeHardwareCapsCache"))
        assertTrue(engine.contains("OnThermalStatusChangedListener"))
        assertTrue(Regex("yuvVideoPipeline\\.switchToPrewarmedLens\\(").findAll(engine).count() >= 2)
        assertEquals(
            "Only non-instant session reopen may call updateEisLensMetadata",
            1,
            Regex("yuvVideoPipeline\\.updateEisLensMetadata\\(").findAll(engine).count()
        )

        // InstantLensPreviewView keeps BOTH TextureViews VISIBLE so Camera2 BufferQueues never stall
        assertTrue(preview.contains("inactive.visibility = VISIBLE"))
        assertFalse(preview.contains("visibility = INVISIBLE"))

        // CameraScreen uses async callback for video instant switch too, never covers live EIS+ video
        // preview with raw TextureViews, and removes dimming/pre-zoom delay overlaps.
        assertTrue(screen.contains("frameBasedHandoff = useOppoFrameBasedHandoff"))
        assertFalse(
            "All directions must use symmetric frame-based handoff (no hard cut on UW -> 1x)",
            screen.contains("frameBasedPhotoHandoff = false")
        )
        assertTrue(engine.contains("frameBasedHandoff = frameBasedPhotoHandoff"))
        assertTrue(engine.contains("if (latestInstantLensPreviewView === view) return"))
        assertFalse(screen.contains("it.setActiveUltraWide(instantNativePreviewIsUltraWide)"))
        assertTrue(preview.contains("frameHandoffWarmupFrames = 2"))
        assertTrue(preview.contains("frameHandoffRequiredFrames = 16"))
        assertTrue(preview.contains("awaitingFrameBasedHandoff"))
        assertTrue(screen.contains("!state.isVideoActive &&"))
        assertTrue(screen.contains("if (canPreZoomOnSource && !instantSessionReady)"))
        assertTrue(screen.contains("val previewHandoffAlpha = 1f"))

        // Same-logical-device standby EIS+ metadata + stale-frame generation rejection + layout cache
        assertTrue(capture.contains("result.physicalCameraResults[standbyPhysId]"))
        assertTrue(capture.contains("sourceLensKey ="))
        assertTrue(capture.contains("val hasStandbyOutputTarget = (includeYuvOutput && includeStandbyYuvOutput) ||"))
        assertTrue(capture.contains("retryWithoutLogicalStandby"))
        assertTrue(engine.contains("instantPhotoUnavailableKeys"))
        assertTrue(engine.contains("if (videoSwitchCompletion != null && state.isVideoActive) {\n            commitTargetLens()"))
        assertTrue(pipeline.contains("activeLensGeneration.incrementAndGet()"))
        assertTrue(pipeline.contains("cachedUvLayoutKey"))
        assertTrue(pipeline.contains("uvLayoutCache"))
        assertTrue(pipeline.contains("dualLensEisCoordinator.emitForActiveLens("))
        assertFalse(
            "Live preview surface must not receive encoder-anchored eglPresentationTimeANDROID",
            pipeline.contains("EGLExt.eglPresentationTimeANDROID(eglDisplay, previewEglSurface")
        )
        assertTrue(
            "Camera2SpecialCapture must propagate stabilization updates to inactive concurrent device",
            capture.contains("lastStandbyAppliedEisPlusActive") && capture.contains("syncInactiveForStab")
        )
    }

    @Test
    fun dualLensEisCoordinator_isolatesDifferingClockEpochsAndReportsHonestStatus() {
        val coordinator = DualLensEisCoordinator(defaultLookaheadDepth = 7)
        val mainCal = PerLensEisCalibration(
            lensKey = "cam0_phys2",
            focalLengthPx = 2560f,
            sensorOrientationDeg = 90,
            isFrontCamera = false,
            isTimestampSourceRealtime = true,
            width = 1920,
            height = 1080,
            zoomRatio = 1.0f
        )
        val uwCal = PerLensEisCalibration(
            lensKey = "cam0_phys3",
            focalLengthPx = 1536f,
            sensorOrientationDeg = 90,
            isFrontCamera = false,
            isTimestampSourceRealtime = false, // bridged UNKNOWN epoch!
            width = 1920,
            height = 1080,
            zoomRatio = 1.0f
        )
        val fakeGyro: (Long, Long, DoubleArray) -> Boolean = { fromNs, toNs, out ->
            val dtSec = (toNs - fromNs) / 1_000_000_000.0
            out[0] = 0.06 * dtSec
            out[1] = -0.04 * dtSec
            out[2] = 0.015 * dtSec
            true
        }

        // Honest failure reporting before gyro/focal ready
        val (noGyroStatus, noGyroReason) = coordinator.statusForLens(null, eisEnabled = true, gyroActive = false, focalLengthPx = 2560f)
        assertEquals("FAILED", noGyroStatus)
        assertEquals("NO_GYRO", noGyroReason)

        val (lowFocalStatus, lowFocalReason) = coordinator.statusForLens(null, eisEnabled = true, gyroActive = true, focalLengthPx = 0.5f)
        assertEquals("FAILED", lowFocalStatus)
        assertEquals("LOW_FOCAL_LENGTH", lowFocalReason)

        val (offStatus, offReason) = coordinator.statusForLens(null, eisEnabled = false, gyroActive = true, focalLengthPx = 2560f)
        assertEquals("DISABLED", offStatus)
        assertEquals(null, offReason)

        // Run Main with realtime timestamps ~50s epoch
        var mainTs = 50_000_000_000L
        var lastMainState: PerLensEisState? = null
        for (i in 0 until 6) {
            mainTs += 33_333_333L
            val (st, tx) = coordinator.emitForActiveLens(
                calibration = mainCal,
                frameTimestampNs = mainTs,
                realtimeAtIngestNs = mainTs,
                exposureTimeNs = 10_000_000L,
                rollingShutterSkewNs = 16_000_000L,
                integrateSignedFn = fakeGyro
            )
            lastMainState = st
            assertEquals(mainTs, tx.matchedFrameTimestampNs)
        }
        assertEquals("ACTIVE", coordinator.statusForLens(lastMainState, true, true, mainCal.focalLengthPx).first)

        // Run Ultra-Wide with completely different UNKNOWN clock epoch (~900s raw sensor ts mapped to ~50.2s realtime)
        var uwRawTs = 900_000_000_000L
        var uwRt = mainTs
        var lastUwState: PerLensEisState? = null
        for (i in 0 until 6) {
            uwRawTs += 33_333_333L
            uwRt += 33_333_333L
            val (st, tx) = coordinator.emitForActiveLens(
                calibration = uwCal,
                frameTimestampNs = uwRawTs,
                realtimeAtIngestNs = uwRt,
                exposureTimeNs = 12_000_000L,
                rollingShutterSkewNs = 20_000_000L,
                integrateSignedFn = fakeGyro
            )
            lastUwState = st
            assertEquals(uwRawTs, tx.matchedFrameTimestampNs)
        }
        assertEquals("ACTIVE", coordinator.statusForLens(lastUwState, true, true, uwCal.focalLengthPx).first)
        assertEquals(0L, lastUwState!!.rejectedFrames)

        // Switch BACK to Main: Main's isolated state MUST still be intact and accept next frame with zero rejection!
        mainTs = uwRt + 33_333_333L
        val (backMainState, backMainTx) = coordinator.emitForActiveLens(
            calibration = mainCal,
            frameTimestampNs = mainTs,
            realtimeAtIngestNs = mainTs,
            exposureTimeNs = 10_000_000L,
            rollingShutterSkewNs = 16_000_000L,
            integrateSignedFn = fakeGyro
        )
        assertTrue(backMainTx.lookaheadActive)
        assertEquals(mainTs, backMainTx.matchedFrameTimestampNs)
        assertEquals(0L, backMainState.rejectedFrames)
        assertEquals("ACTIVE", coordinator.statusForLens(backMainState, true, true, mainCal.focalLengthPx).first)
    }

    @Test
    fun yuvPlanePacker_directToDirectPaddedStride_preservesExactBytes() {
        val w = 8
        val h = 4
        val rowStride = 16 // padded stride > width
        val srcY = java.nio.ByteBuffer.allocateDirect(rowStride * h)
        for (r in 0 until h) {
            for (c in 0 until rowStride) {
                srcY.put(r * rowStride + c, if (c < w) ((r * 10 + c) and 0xFF).toByte() else 0x7F.toByte())
            }
        }
        srcY.position(0)
        srcY.limit(rowStride * h)
        val dstY = java.nio.ByteBuffer.allocateDirect(w * h)
        YuvPlanePacker.packPlane(
            src = srcY,
            planeWidth = w,
            planeHeight = h,
            rowStride = rowStride,
            pixelStride = 1,
            cropLeft = 0,
            cropTop = 0,
            dst = dstY,
            rowScratch = ByteArray(rowStride)
        )
        assertEquals(w * h, dstY.remaining())
        for (r in 0 until h) {
            for (c in 0 until w) {
                assertEquals(((r * 10 + c) and 0xFF).toByte(), dstY.get(r * w + c))
            }
        }

        val uvW = 4
        val uvH = 2
        val uvStride = 16 // padded > uvW * 2 (8)
        val srcUv = java.nio.ByteBuffer.allocateDirect(uvStride * uvH)
        for (r in 0 until uvH) {
            for (c in 0 until uvStride) {
                srcUv.put(r * uvStride + c, if (c < uvW * 2) ((100 + r * 10 + c) and 0xFF).toByte() else 0x00.toByte())
            }
        }
        srcUv.position(0)
        srcUv.limit(uvStride * uvH)
        val dstUv = java.nio.ByteBuffer.allocateDirect(uvW * uvH * 2)
        YuvPlanePacker.packSemiPlanarUv(
            src = srcUv,
            uvWidth = uvW,
            uvHeight = uvH,
            rowStride = uvStride,
            cropLeftUv = 0,
            cropTopUv = 0,
            dst = dstUv,
            rowScratch = ByteArray(uvStride)
        )
        assertEquals(uvW * uvH * 2, dstUv.remaining())
        for (r in 0 until uvH) {
            for (c in 0 until uvW * 2) {
                assertEquals(((100 + r * 10 + c) and 0xFF).toByte(), dstUv.get(r * uvW * 2 + c))
            }
        }
    }
}
