package com.example.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.math.abs
import kotlin.math.hypot

@RunWith(RobolectricTestRunner::class)
class PositionLockAndSpecialVideoTest {

    private fun makePositionLockConfig(
        width: Int = 1920,
        height: Int = 1080,
        sensorOrientation: Int = 90,
        focalPx: Float = 1400f,
        cropZoom: Float = 1.4f,
        maxRollRad: Float = Math.toRadians(15.0).toFloat(),
    ) = EisConfig(
        width = width,
        height = height,
        sensorOrientationDegrees = sensorOrientation,
        isFrontCamera = false,
        focalLengthPx = focalPx,
        zoomRatio = cropZoom,
        baseCropZoom = cropZoom,
        maxCropZoom = cropZoom,
        maxRollRadians = maxRollRad,
        positionLockEnabled = true,
    )

    private fun integrateRates(
        fromNs: Long,
        toNs: Long,
        outDeltaRad: DoubleArray,
        wx: (Double) -> Double = { 0.0 },
        wy: (Double) -> Double = { 0.0 },
        wz: (Double) -> Double = { 0.0 },
        steps: Int = 16,
    ): Boolean {
        if (toNs == fromNs) {
            outDeltaRad[0] = 0.0; outDeltaRad[1] = 0.0; outDeltaRad[2] = 0.0
            return true
        }
        val t0 = fromNs / 1_000_000_000.0
        val t1 = toNs / 1_000_000_000.0
        val dt = (t1 - t0) / steps
        var sx = 0.0; var sy = 0.0; var sz = 0.0
        for (i in 0 until steps) {
            val tm = t0 + (i + 0.5) * dt
            sx += wx(tm) * dt
            sy += wy(tm) * dt
            sz += wz(tm) * dt
        }
        outDeltaRad[0] = sx
        outDeltaRad[1] = sy
        outDeltaRad[2] = sz
        return true
    }

    @Test
    fun positionLockHoldsXAndYAndRollZeroDriftInPortraitAndLandscape() {
        val frameNs = 33_333_333L
        val orientations = listOf(0, 90, 180, 270)

        for (orient in orientations) {
            val stabilizer = EisLookaheadStabilizer(EisLookaheadStabilizer.DEFAULT_LOOKAHEAD_FRAMES)
            val cfg = makePositionLockConfig(sensorOrientation = orient, cropZoom = 1.6f)

            // Frames 1..15 (0.0s..0.5s): ramp +4° pitch (X), +5° yaw (Y), +8° roll (Z)
            // Frames 16..255 (0.5s..8.5s): hold camera rotated 8 seconds (must NOT drift back!)
            val outputs = ArrayList<Triple<Float, Float, Float>>()
            for (i in 1..255) {
                val ts = i * frameNs
                assertTrue(stabilizer.enqueueFrame(i.toLong(), ts, ts, 0L, 0L))
                val out = stabilizer.emitLatestExact(cfg) { fromNs, toNs, d ->
                    integrateRates(
                        fromNs, toNs, d,
                        wx = { t -> if (t <= 0.5) Math.toRadians(8.0) else 0.0 },
                        wy = { t -> if (t <= 0.5) Math.toRadians(10.0) else 0.0 },
                        wz = { t -> if (t <= 0.5) Math.toRadians(16.0) else 0.0 },
                    )
                }
                outputs.add(Triple(out.offsetU, out.offsetV, out.rollRadians))
                assertEquals(
                    0f,
                    EisRowMeshTransform.maxMeshCornerOutOfBounds(cfg.width, cfg.height, out.zoomInv, out.mesh),
                    1e-4f,
                )
            }

            // Pick a settled hold frame early after ramp vs 7 seconds later
            val (earlyU, earlyV, earlyRoll) = outputs[40]
            val (lateU, lateV, lateRoll) = outputs.last()
            assertTrue("Expected non-zero horizontal lock offset for orient=$orient", abs(earlyU) > 0.01f)
            assertTrue("Expected non-zero vertical lock offset for orient=$orient", abs(earlyV) > 0.01f)
            assertTrue("Expected non-zero roll compensation for orient=$orient", abs(earlyRoll) > 0.05f)

            // Zero drift over 7 seconds of stationary offset hold!
            val driftPx = hypot(
                (lateU - earlyU) * cfg.width,
                (lateV - earlyV) * cfg.height,
            )
            assertTrue("Position Lock drifted ${driftPx}px over 7s at orient=$orient", driftPx < 1.0f)
            assertTrue(
                "Position Lock roll drifted at orient=$orient",
                abs(lateRoll - earlyRoll) < 0.005f,
            )
        }
    }

    @Test
    fun positionLockFeasibilityBisectionPreventsOutOfBoundsAcrossExtremeRotation() {
        val stabilizer = EisLookaheadStabilizer(7)
        val cfg14 = makePositionLockConfig(cropZoom = 1.4f)
        val cfg20 = makePositionLockConfig(cropZoom = 2.0f)
        val frameNs = 33_333_333L

        var maxDisplacement14 = 0f
        var prevOffsetU = 0f
        var maxStepPx = 0f
        for (i in 1..120) {
            val ts = i * frameNs
            stabilizer.enqueueFrame(i.toLong(), ts, ts, 0L, 0L)
            val out = stabilizer.emitLatestExact(cfg14) { fromNs, toNs, d ->
                // Rotate smoothly through 25 degrees total (exceeds 1.4x safe margin)
                integrateRates(fromNs, toNs, d, wy = { Math.toRadians(6.5) }, wz = { Math.toRadians(3.0) })
            }
            assertEquals(
                0f,
                EisRowMeshTransform.maxMeshCornerOutOfBounds(cfg14.width, cfg14.height, out.zoomInv, out.mesh),
                1e-4f,
            )
            val mag = hypot(out.offsetU, out.offsetV)
            if (mag > maxDisplacement14) maxDisplacement14 = mag
            val step = abs(out.offsetU - prevOffsetU) * cfg14.width
            if (i > 10 && step > maxStepPx) maxStepPx = step
            prevOffsetU = out.offsetU
        }
        assertTrue("Expected non-trivial margin clamping step, got maxStepPx=$maxStepPx", maxStepPx < 15f)

        // With 2.0x crop zoom, larger offset before feasibility clamping must be reachable
        val stab2 = EisLookaheadStabilizer(7)
        var maxDisplacement20 = 0f
        for (i in 1..120) {
            val ts = i * frameNs
            stab2.enqueueFrame(i.toLong(), ts, ts, 0L, 0L)
            val out = stab2.emitLatestExact(cfg20) { fromNs, toNs, d ->
                integrateRates(fromNs, toNs, d, wy = { Math.toRadians(6.5) }, wz = { Math.toRadians(3.0) })
            }
            assertEquals(
                0f,
                EisRowMeshTransform.maxMeshCornerOutOfBounds(cfg20.width, cfg20.height, out.zoomInv, out.mesh),
                1e-4f,
            )
            val mag = hypot(out.offsetU, out.offsetV)
            if (mag > maxDisplacement20) maxDisplacement20 = mag
        }
        assertTrue(
            "2.0x zoom ($maxDisplacement20) must allow more translation than 1.4x zoom ($maxDisplacement14)",
            maxDisplacement20 > maxDisplacement14 * 1.15f,
        )
    }

    @Test
    fun perLensCalibrationPreservesStateAndForwardsPositionLock() {
        val state = PerLensEisState()
        val cal1 = PerLensEisCalibration(
            lensKey = "0",
            focalLengthPx = 1400f,
            sensorOrientationDeg = 90,
            isFrontCamera = false,
            isTimestampSourceRealtime = true,
            width = 1920,
            height = 1080,
            zoomRatio = 1.6f,
            baseCropZoom = 1.6f,
            maxCropZoom = 1.6f,
            positionLockEnabled = true,
            maxRollRadians = 0.25f,
        )
        state.updateCalibration(cal1)
        val eisCfg = cal1.toEisConfig()
        assertTrue(eisCfg.positionLockEnabled)
        assertEquals(0.25f, eisCfg.maxRollRadians, 1e-5f)

        val stabilizer = state.lookahead
        val cal2 = cal1.copy(
            zoomRatio = 1.8f,
            baseCropZoom = 1.8f,
            maxCropZoom = 3.0f,
            maxRollRadians = 0.30f,
        )
        state.updateCalibration(cal2)
        assertTrue("Calibration update must retain same lookahead stabilizer", state.lookahead === stabilizer)
        val nextCfg = requireNotNull(state.calibration).toEisConfig()
        assertEquals(1.8f, nextCfg.zoomRatio, 1e-5f)
        assertEquals(1.8f, nextCfg.baseCropZoom, 1e-5f)
        assertEquals(0.30f, nextCfg.maxRollRadians, 1e-5f)
        assertTrue(nextCfg.positionLockEnabled)
    }

    @Test
    fun specialVideoTimelineResolvesCommonOffsetAndTrimsSharedEnd() {
        val timeline = SpecialVideoRecordingTimeline()
        timeline.reset(includeTelephoto = true)

        val sharedOff = timeline.resolveCameraTimestampOffsetNs(1_000_000_000L)
        assertEquals(1_000_000_000L, sharedOff)
        // Second sensor must receive identical offset lock
        assertEquals(1_000_000_000L, timeline.resolveCameraTimestampOffsetNs(1_050_000_000L))

        val stopUs = timeline.requestStop(nowBoottimeUs = 5_000_000L)
        assertEquals(5_000_000L, stopUs)
        assertEquals(5_000_000L, timeline.currentStopTimeUs())

        timeline.reportVideoEnd(SpecialVideoRecordingTimeline.StreamId.MAIN, 4_200_000L)
        timeline.reportVideoEnd(SpecialVideoRecordingTimeline.StreamId.ULTRA_WIDE, 4_120_000L)
        timeline.reportVideoEnd(SpecialVideoRecordingTimeline.StreamId.TELEPHOTO, 4_180_000L)
        val commonEnd = kotlinx.coroutines.runBlocking { timeline.awaitCommonVideoEndUs() }
        assertNotNull(commonEnd)
        assertEquals(4_120_000L, commonEnd)
    }

    @Test
    fun specialVideoTimelineDisablesTrimWhenEndDeltaExceedsSafetyLimit() {
        val timeline = SpecialVideoRecordingTimeline()
        timeline.reset(includeTelephoto = false)
        timeline.reportVideoEnd(SpecialVideoRecordingTimeline.StreamId.MAIN, 6_000_000L)
        timeline.reportVideoEnd(SpecialVideoRecordingTimeline.StreamId.ULTRA_WIDE, 2_500_000L)
        val commonEnd = kotlinx.coroutines.runBlocking { timeline.awaitCommonVideoEndUs() }
        assertNull(commonEnd)
    }

    @Test
    fun specialVideoTimelineForceOriginUnblocksStalledSecondaryStream() {
        val timeline = SpecialVideoRecordingTimeline()
        timeline.reset(includeTelephoto = false)
        assertNull(timeline.currentOriginUs())

        // Only 1x main reports frames; ultra-wide is stalled.
        timeline.reportFirstAcceptedFrame(SpecialVideoRecordingTimeline.StreamId.MAIN, 1_250_000L)
        assertNull(timeline.currentOriginUs())

        val forced = timeline.forceOriginWithAvailableStreams()
        assertEquals(1_250_000L, forced)
        assertEquals(1_250_000L, timeline.currentOriginUs())

        // Subsequent late wide frame must not overwrite the locked origin.
        timeline.reportFirstAcceptedFrame(SpecialVideoRecordingTimeline.StreamId.ULTRA_WIDE, 2_000_000L)
        assertEquals(1_250_000L, timeline.currentOriginUs())

        assertEquals(false, timeline.isCameraDrainCompleted())
        timeline.completeCameraDrain()
        assertEquals(true, timeline.isCameraDrainCompleted())
    }
}
