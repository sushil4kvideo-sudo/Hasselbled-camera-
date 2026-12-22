package com.example.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class EisStabilizerEngineTest {

    @Test
    fun rearCamera_90deg_pitchUpMovesSampleTowardPositiveU() {
        // Rear camera mounted at 90 deg (typical Android portrait rear sensor):
        // Tilting phone top toward face (+rx) aims rear camera UP -> world scene shifts DOWN
        // in upright portrait -> toward u = 1.0 (+offsetU) in raw landscape sensor buffer.
        val engine = EisStabilizerEngine()
        val cfg = EisConfig(
            width = 1920,
            height = 1080,
            sensorOrientationDegrees = 90,
            isFrontCamera = false,
            focalLengthPx = 1280f
        )
        engine.update(1_000_000_000L, cfg) { _, _, _ -> false }
        val tx = engine.update(1_033_333_333L, cfg) { _, _, out ->
            out[0] = 0.015 // +0.86 deg pitch up
            out[1] = 0.0
            out[2] = 0.0
            true
        }
        assertTrue("Expected positive offsetU for rear 90deg pitch-up, got ${tx.offsetU}", tx.offsetU > 0.005f)
        assertEquals(0f, tx.offsetV, 1e-4f)
        assertTrue(tx.active)
        assertFalse(tx.holding)
    }

    @Test
    fun rearCamera_90deg_yawLeftMovesSampleTowardNegativeV() {
        // Rear camera yaw LEFT (+wy) -> world scene shifts RIGHT in portrait -> toward v = 0.0 (-offsetV).
        val engine = EisStabilizerEngine()
        val cfg = EisConfig(
            width = 1920,
            height = 1080,
            sensorOrientationDegrees = 90,
            isFrontCamera = false,
            focalLengthPx = 1280f
        )
        engine.update(1_000_000_000L, cfg) { _, _, _ -> false }
        val tx = engine.update(1_033_333_333L, cfg) { _, _, out ->
            out[0] = 0.0
            out[1] = 0.015 // +0.86 deg yaw left
            out[2] = 0.0
            true
        }
        assertEquals(0f, tx.offsetU, 1e-4f)
        assertTrue("Expected negative offsetV for rear 90deg yaw-left, got ${tx.offsetV}", tx.offsetV < -0.005f)
    }

    @Test
    fun rearCamera_allSensorOrientations_mapOrthogonallyWithUnitMagnitude() {
        val orientations = intArrayOf(0, 90, 180, 270)
        val magnitudes = mutableListOf<Float>()
        for (orient in orientations) {
            val engine = EisStabilizerEngine()
            val cfg = EisConfig(
                width = 1080,
                height = 1080,
                sensorOrientationDegrees = orient,
                isFrontCamera = false,
                focalLengthPx = 1000f
            )
            engine.update(1_000_000_000L, cfg) { _, _, _ -> false }
            val tx = engine.update(1_033_333_333L, cfg) { _, _, out ->
                out[0] = 0.01
                out[1] = 0.0
                out[2] = 0.0
                true
            }
            magnitudes.add(EisStabilizerEngine.correctionMagnitudePx(tx))
            val isAxisAligned = abs(tx.offsetU) < 1e-4f || abs(tx.offsetV) < 1e-4f
            assertTrue("Expected axis-aligned shift for orient=$orient, got (${tx.offsetU}, ${tx.offsetV})", isAxisAligned)
        }
        val first = magnitudes.first()
        for (m in magnitudes) {
            assertEquals("Correction magnitude must match across sensor orientations", first, m, 0.25f)
        }
    }

    @Test
    fun frontCamera_270deg_invertsPitchAndRollRelativeToRear() {
        val rearEngine = EisStabilizerEngine()
        val frontEngine = EisStabilizerEngine()
        val rearCfg = EisConfig(1920, 1080, sensorOrientationDegrees = 90, isFrontCamera = false, focalLengthPx = 1200f)
        val frontCfg = EisConfig(1920, 1080, sensorOrientationDegrees = 270, isFrontCamera = true, focalLengthPx = 1200f)

        rearEngine.update(1_000_000_000L, rearCfg) { _, _, _ -> false }
        frontEngine.update(1_000_000_000L, frontCfg) { _, _, _ -> false }

        // Pitch + Roll together: front sensor has opposite optical axis (+Z_dev vs -Z_dev),
        // and 270 deg mounting flips the u-axis relative to 90 deg, so pitch offsetU keeps same sign
        // while roll sign strictly inverts.
        val rearTx = rearEngine.update(1_033_333_333L, rearCfg) { _, _, out ->
            out[0] = 0.012; out[1] = 0.0; out[2] = 0.018; true
        }
        val frontTx = frontEngine.update(1_033_333_333L, frontCfg) { _, _, out ->
            out[0] = 0.012; out[1] = 0.0; out[2] = 0.018; true
        }
        assertTrue("Front camera pitch shift must be positive in 270deg sensor space", frontTx.offsetU > 0.004f)
        assertTrue("Front and rear roll compensation signs must oppose each other", rearTx.rollRadians * frontTx.rollRadians < 0f)
    }

    @Test
    fun cornersNeverExceedTextureBoundsUnderExtremeShakeAndRoll() {
        val sizes = listOf(1920 to 1080, 3840 to 2160, 3264 to 2448, 1280 to 720)
        for ((w, h) in sizes) {
            val engine = EisStabilizerEngine()
            val cfg = EisConfig(w, h, sensorOrientationDegrees = 90, isFrontCamera = false, focalLengthPx = w * 0.7f)
            var t = 1_000_000_000L
            repeat(60) { i ->
                val sign = if (i % 2 == 0) 1.0 else -1.0
                val tx = engine.update(t, cfg) { _, _, out ->
                    out[0] = sign * 0.09
                    out[1] = -sign * 0.09
                    out[2] = sign * 0.07
                    true
                }
                val oob = EisStabilizerEngine.maxCornerOutOfBounds(w, h, tx)
                assertTrue(
                    "Border violated on ${w}x${h} frame=$i: maxOob=$oob crop=${tx.cropZoom} off=(${tx.offsetU},${tx.offsetV}) roll=${tx.rollRadians}",
                    oob <= 0f
                )
                t += 33_333_333L
            }
        }
    }

    @Test
    fun droppedGyroGapHoldsSmoothlyWithoutZoomPumpingOrZeroSnap() {
        val engine = EisStabilizerEngine()
        val cfg = EisConfig(1920, 1080, sensorOrientationDegrees = 90, isFrontCamera = false, focalLengthPx = 1280f)
        var t = 1_000_000_000L
        engine.update(t, cfg) { _, _, _ -> false }

        var lastActive: EisFrameTransform? = null
        repeat(10) {
            t += 33_333_333L
            lastActive = engine.update(t, cfg) { _, _, out ->
                out[0] = 0.008; out[1] = 0.005; out[2] = 0.004; true
            }
        }
        val activeU = lastActive!!.offsetU
        val activeCrop = lastActive!!.cropZoom
        assertTrue(activeU > 0.005f)
        assertTrue(activeCrop > 1.02f)

        // Single missed gyro batch: MUST hold & gently decay, NOT snap to (0, 0) / 1.0x!
        t += 33_333_333L
        val heldTx = engine.update(t, cfg) { _, _, _ -> false }
        assertTrue("Expected holding=true on missed gyro batch", heldTx.holding)
        assertTrue("Expected smooth decay without snap-to-zero, got ${heldTx.offsetU}", heldTx.offsetU > activeU * 0.8f)
        assertTrue("Expected no zoom pump back to 1.0x, got ${heldTx.cropZoom}", abs(heldTx.cropZoom - activeCrop) < 0.02f)
    }

    @Test
    fun zoomRatioScalesLinearAngularCompensationProportionally() {
        val engine1x = EisStabilizerEngine()
        val engine2x = EisStabilizerEngine()
        val cfg1x = EisConfig(1920, 1080, sensorOrientationDegrees = 90, isFrontCamera = false, focalLengthPx = 1280f, zoomRatio = 1.0f)
        val cfg2x = cfg1x.copy(zoomRatio = 2.0f)

        engine1x.update(1_000_000_000L, cfg1x) { _, _, _ -> false }
        engine2x.update(1_000_000_000L, cfg2x) { _, _, _ -> false }

        val tx1 = engine1x.update(1_033_333_333L, cfg1x) { _, _, out ->
            out[0] = 0.004; out[1] = 0.0; out[2] = 0.0; true
        }
        val tx2 = engine2x.update(1_033_333_333L, cfg2x) { _, _, out ->
            out[0] = 0.004; out[1] = 0.0; out[2] = 0.0; true
        }
        val ratio = tx2.offsetU / tx1.offsetU
        assertTrue("Expected 2x zoom shift ratio ~1.9-2.0, got $ratio", ratio in 1.75f..2.05f)
    }

    @Test
    fun panFollowTimeConstantMatchesBetween30FpsAnd60Fps() {
        val engine30 = EisStabilizerEngine()
        val engine60 = EisStabilizerEngine()
        val cfg = EisConfig(1920, 1080, sensorOrientationDegrees = 90, isFrontCamera = false, focalLengthPx = 1280f)

        val stepAngle = 0.03
        engine30.update(1_000_000_000L, cfg) { _, _, _ -> false }
        engine60.update(1_000_000_000L, cfg) { _, _, _ -> false }

        // Apply initial step tremor, then hold steady for 0.5 seconds at 30fps vs 60fps
        var t30 = 1_000_000_000L
        var t60 = 1_000_000_000L
        var tx30 = engine30.update(t30 + 33_333_333L, cfg) { _, _, out -> out[0] = stepAngle; true }
        t30 += 33_333_333L
        var tx60 = engine60.update(t60 + 16_666_667L, cfg) { _, _, out -> out[0] = stepAngle; true }
        t60 += 16_666_667L
        tx60 = engine60.update(t60 + 16_666_667L, cfg) { _, _, _ -> true }
        t60 += 16_666_667L

        repeat(15) {
            t30 += 33_333_333L
            tx30 = engine30.update(t30, cfg) { _, _, _ -> true }
        }
        repeat(30) {
            t60 += 16_666_667L
            tx60 = engine60.update(t60, cfg) { _, _, _ -> true }
        }
        assertEquals("30fps and 60fps pan-follow decay must match closely", tx30.offsetU, tx60.offsetU, 0.002f)
    }

    @Test
    fun clockSynchronizer_realtimeUsesDirectTimestampAndExposureMidpoint() {
        val sync = EisClockSynchronizer(timestampSourceRealtime = true)
        val sensorTs = 50_000_000_000L
        val ingestArrivalTs = 50_068_000_000L // 68ms HAL callback latency
        val exposureNs = 16_000_000L          // 16ms shutter

        val mapped = sync.mapToMotionTimestampNs(sensorTs, ingestArrivalTs, exposureNs)
        assertEquals(
            "REALTIME source must NOT inject 68ms callback latency; only add exposure midpoint (8ms)",
            sensorTs + 8_000_000L,
            mapped
        )
    }

    @Test
    fun clockSynchronizer_unknownTracksLowerLatencyEnvelope() {
        val sync = EisClockSynchronizer(timestampSourceRealtime = false)
        // Frame 0 arrives with a large 90ms spike; frame 1 arrives with true 25ms latency.
        val mapped0 = sync.mapToMotionTimestampNs(
            imageTimestampNs = 1_000_000_000L,
            realtimeAtIngestNs = 10_090_000_000L,
            exposureTimeNs = 0L
        )
        assertEquals(10_090_000_000L, mapped0)

        val mapped1 = sync.mapToMotionTimestampNs(
            imageTimestampNs = 1_033_000_000L,
            realtimeAtIngestNs = 10_058_000_000L, // 65ms lower arrival latency relative to epoch
            exposureTimeNs = 0L
        )
        assertEquals(10_058_000_000L, mapped1)

        // Frame 2 arrives late (+40ms jitter spike) -> MUST keep the clean lower-envelope offset!
        val mapped2 = sync.mapToMotionTimestampNs(
            imageTimestampNs = 1_066_000_000L,
            realtimeAtIngestNs = 10_156_000_000L,
            exposureTimeNs = 0L
        )
        assertEquals(10_091_000_000L, mapped2)
    }

    @Test
    fun diagnostics_distinguishFirstFrameFromRealGyroIntegration() {
        val engine = EisStabilizerEngine()
        val cfg = EisConfig(
            width = 1920,
            height = 1080,
            sensorOrientationDegrees = 90,
            isFrontCamera = false,
            focalLengthPx = 1280f
        )

        val first = engine.update(1_000_000_000L, cfg) { _, _, _ -> false }
        assertFalse(first.active)
        assertEquals("WAITING_FOR_SECOND_CAMERA_FRAME", engine.lastUpdateReason)

        val missingGyro = engine.update(1_033_333_333L, cfg) { _, _, _ -> false }
        assertFalse(missingGyro.active)
        assertEquals("GYRO_SAMPLES_DO_NOT_COVER_CAMERA_FRAME_INTERVAL", engine.lastUpdateReason)
        assertEquals(1L, engine.heldFrames)
    }

    @Test
    fun diagnostics_markFrameActiveOnlyAfterSuccessfulGyroIntegration() {
        val engine = EisStabilizerEngine()
        val cfg = EisConfig(
            width = 1920,
            height = 1080,
            sensorOrientationDegrees = 90,
            isFrontCamera = false,
            focalLengthPx = 1280f
        )

        engine.update(1_000_000_000L, cfg) { _, _, _ -> false }
        val active = engine.update(1_033_333_333L, cfg) { _, _, out ->
            out[0] = 0.012
            out[1] = -0.004
            out[2] = 0.006
            true
        }

        assertTrue(active.active)
        assertFalse(active.holding)
        assertEquals("GYRO_INTERVAL_INTEGRATED", engine.lastUpdateReason)
        assertEquals(1L, engine.integratedFrames)
        assertTrue(engine.lastIntegratedAngularSpeedRadPerSec > 0f)
        assertTrue(engine.lastIntegratedDeltaX > 0.0)
        assertEquals(-0.004, engine.lastIntegratedDeltaY, 1e-9)
        assertEquals(0.006, engine.lastIntegratedDeltaZ, 1e-9)
    }

    @Test
    fun diagnostics_keepDisabledStateExplicitAfterIdentityReset() {
        val engine = EisStabilizerEngine()
        val disabled = engine.updateDisabled(immediate = true)
        assertFalse(disabled.active)
        assertEquals("DISABLED", engine.lastUpdateReason)
    }

    @Test
    fun disableTransitionReturnsSmoothlyToIdentity() {
        val engine = EisStabilizerEngine()
        val cfg = EisConfig(1920, 1080, sensorOrientationDegrees = 90, isFrontCamera = false, focalLengthPx = 1280f)
        engine.update(1_000_000_000L, cfg) { _, _, _ -> false }
        engine.update(1_033_333_333L, cfg) { _, _, out -> out[0] = 0.015; out[2] = 0.01; true }

        val mid = engine.updateDisabled(immediate = false)
        assertFalse(mid.active)
        assertTrue(abs(mid.offsetU) > 0.001f)

        var last = mid
        repeat(30) { last = engine.updateDisabled(immediate = false) }
        assertEquals(0f, last.offsetU, 1e-5f)
        assertEquals(0f, last.offsetV, 1e-5f)
        assertEquals(0f, last.rollRadians, 1e-5f)
        assertEquals(1f, last.cropZoom, 1e-4f)
    }
}
