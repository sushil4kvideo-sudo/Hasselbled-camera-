package com.example.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

class EisStabilizerEngineTest {

    @Test
    fun defaultCropIsFixedAt1_25ForFrontAndRearLensOrientations() {
        val orientations = intArrayOf(0, 90, 180, 270)
        for (isFront in listOf(false, true)) {
            for (orientation in orientations) {
                val config = EisConfig(
                    width = 1920,
                    height = 1080,
                    sensorOrientationDegrees = orientation,
                    isFrontCamera = isFront,
                    focalLengthPx = 1280f
                )
                assertEquals("Base crop must be 1.25x for front=$isFront orientation=$orientation",
                    1.25f, config.baseCropZoom, 1e-4f)
                assertEquals("Maximum crop must be 1.25x for front=$isFront orientation=$orientation",
                    1.25f, config.maxCropZoom, 1e-4f)
            }
        }
    }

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

    @Test
    fun tunedDefaults_holdStrongerWalkingLockWithinCropBoundsAt4kAnd1080p() {
        val defaultCfg4k = EisConfig(3840, 2160, sensorOrientationDegrees = 90, isFrontCamera = false, focalLengthPx = 2560f)
        val weakerCfg4k = defaultCfg4k.copy(
            baseCropZoom = 1.08f,
            maxCropZoom = 1.12f,
            maxRollRadians = Math.toRadians(2.6).toFloat(),
            panFollowTauSec = 0.42f,
            fastPanTauSec = 0.14f,
            deadzoneRadPerSec = 0.012f
        )

        val strong = EisStabilizerEngine()
        val weak = EisStabilizerEngine()
        var ts = 1_000_000_000L
        strong.update(ts, defaultCfg4k) { _, _, _ -> false }
        weak.update(ts, weakerCfg4k) { _, _, _ -> false }

        // Simulate 1 second of 30 FPS walking bob + gentle tilt
        var maxStrongCrop = 1f
        var strongSumAbsU = 0f
        var weakSumAbsU = 0f
        for (i in 1..30) {
            ts += 33_333_333L
            val pitchStep = if (i <= 5) 0.008 else 0.0
            val rollStep = if (i <= 6) 0.008 else 0.0
            val txS = strong.update(ts, defaultCfg4k) { _, _, out ->
                out[0] = pitchStep; out[1] = 0.001; out[2] = rollStep; true
            }
            val txW = weak.update(ts, weakerCfg4k) { _, _, out ->
                out[0] = pitchStep; out[1] = 0.001; out[2] = rollStep; true
            }
            maxStrongCrop = maxOf(maxStrongCrop, txS.cropZoom)
            if (i >= 10) {
                strongSumAbsU += abs(txS.offsetU)
                weakSumAbsU += abs(txW.offsetU)
            }
            // Verify all 4 display corners stay inside [0, 1] raw sensor UV space
            val corners = arrayOf(-0.5f to -0.5f, 0.5f to -0.5f, 0.5f to 0.5f, -0.5f to 0.5f)
            for ((dx, dy) in corners) {
                val px = dx * defaultCfg4k.width
                val py = dy * defaultCfg4k.height
                val rx = px * txS.cosRoll - py * txS.sinRoll
                val ry = px * txS.sinRoll + py * txS.cosRoll
                val u = (rx * txS.zoomInv) / defaultCfg4k.width + 0.5f + txS.offsetU
                val v = (ry * txS.zoomInv) / defaultCfg4k.height + 0.5f + txS.offsetV
                assertTrue("4K corner u out of bounds: $u", u in -0.002f..1.002f)
                assertTrue("4K corner v out of bounds: $v", v in -0.002f..1.002f)
            }
        }
        assertTrue("crop must stay bounded within maxCropZoom", maxStrongCrop <= defaultCfg4k.maxCropZoom + 1e-4f)
        assertTrue(
            "tuned EIS must hold walking shake compensation longer than weaker 0.42s baseline",
            strongSumAbsU > weakSumAbsU
        )
    }

    @Test
    fun movementFollowedBySuddenStopSettlesCrisplyWithoutRubberBandDrift() {
        val engine = EisStabilizerEngine()
        val cfg = EisConfig(1920, 1080, sensorOrientationDegrees = 90, isFrontCamera = false, focalLengthPx = 1280f)
        var t = 1_000_000_000L
        engine.update(t, cfg) { _, _, _ -> false }

        // Pan for 0.3s (9 frames at 30fps)
        var peakU = 0f
        repeat(9) {
            t += 33_333_333L
            val tx = engine.update(t, cfg) { _, _, out ->
                out[0] = 0.012
                out[1] = 0.0
                out[2] = 0.0
                true
            }
            peakU = maxOf(peakU, abs(tx.offsetU))
        }
        assertTrue("Expected noticeable pan offset before stop, got $peakU", peakU > 0.02f)

        // Sudden stop: hold still for 1.0s (30 frames) and verify crisp, monotonic settle with zero overshoot.
        var prevAbsU = peakU
        var lastTx = engine.outputTransform
        repeat(30) {
            t += 33_333_333L
            lastTx = engine.update(t, cfg) { _, _, _ -> true }
            val currAbsU = abs(lastTx.offsetU)
            assertTrue(
                "Post-stop settle must not rebound/overshoot (prev=$prevAbsU curr=$currAbsU)",
                currAbsU <= prevAbsU + 1e-5f
            )
            prevAbsU = currAbsU
        }
        // Under the old constant 0.62s tau, 1.0s still left ~20% residual drift;
        // stationary settle brings it below 8% within 1.0s without losing walking lock.
        assertTrue(
            "Expected crisp post-stop settle (< 8% of peak after 1s), got ${abs(lastTx.offsetU)} vs peak=$peakU",
            abs(lastTx.offsetU) < peakU * 0.08f
        )
        assertEquals("Fixed 1.25x crop must stay bounded", 1.25f, lastTx.cropZoom, 0.02f)
    }

    @Test
    fun slowPanHoldsStrongerLockThanFastPanAndDiagonalShakePreservesAngle() {
        val slowEngine = EisStabilizerEngine()
        val fastEngine = EisStabilizerEngine()
        val cfg = EisConfig(1920, 1080, sensorOrientationDegrees = 90, isFrontCamera = false, focalLengthPx = 1280f)

        var t = 1_000_000_000L
        slowEngine.update(t, cfg) { _, _, _ -> false }
        fastEngine.update(t, cfg) { _, _, _ -> false }

        // Compare tracking lag ratio (offset / rawAngle) after sustained slow vs fast pan
        var slowTx = slowEngine.outputTransform
        var fastTx = fastEngine.outputTransform
        val slowStep = 0.002 // ~3.4 deg/s
        val fastStep = 0.020 // ~34 deg/s
        repeat(18) {
            t += 33_333_333L
            slowTx = slowEngine.update(t, cfg) { _, _, out -> out[0] = slowStep; true }
            fastTx = fastEngine.update(t, cfg) { _, _, out -> out[0] = fastStep; true }
        }
        val slowRatio = abs(slowTx.offsetU) / slowStep.toFloat()
        val fastRatio = abs(fastTx.offsetU) / fastStep.toFloat()
        assertTrue(
            "Fast intentional pan must follow faster (lower relative lag) than slow drift: slowRatio=$slowRatio fastRatio=$fastRatio",
            fastRatio < slowRatio
        )

        // Verify isotropic diagonal soft-clamp preserves exact shake vector direction on 16:9
        val diagEngine = EisStabilizerEngine()
        diagEngine.update(1_000_000_000L, cfg) { _, _, _ -> false }
        val diagTx = diagEngine.update(1_033_333_333L, cfg) { _, _, out ->
            out[0] = 0.08
            out[1] = -0.08
            out[2] = 0.0
            true
        }
        // Raw sensor 90deg: dx = -(-0.08*f) = +0.08*f, dy = -(-0.08*f) = +0.08*f -> exact 45 deg
        val appliedAngle = atan2(diagTx.rawCorrectionPxY, diagTx.rawCorrectionPxX)
        val expectedAngle = Math.PI / 4.0
        assertEquals(
            "Diagonal soft-clamp must preserve exact shake-cancellation angle (no vector bending)",
            expectedAngle,
            appliedAngle.toDouble(),
            1e-3
        )
        assertTrue(
            "Diagonal clamped corners must stay strictly inside texture bounds",
            EisStabilizerEngine.maxCornerOutOfBounds(1920, 1080, diagTx) <= 0f
        )
    }

    @Test
    fun irregularGyroIntervalsStaySmoothWithoutJumps() {
        val engine = EisStabilizerEngine()
        val cfg = EisConfig(1920, 1080, sensorOrientationDegrees = 90, isFrontCamera = false, focalLengthPx = 1280f)
        var t = 1_000_000_000L
        engine.update(t, cfg) { _, _, _ -> false }

        val intervalsMs = longArrayOf(16L, 48L, 12L, 33L, 64L, 20L, 41L, 17L, 33L, 50L)
        val angVelRadPerSec = 0.15 // steady gentle tilt
        var prevU = 0f
        var initialized = false
        for (dtMs in intervalsMs) {
            t += dtMs * 1_000_000L
            val dtSec = dtMs / 1000.0
            val tx = engine.update(t, cfg) { _, _, out ->
                out[0] = angVelRadPerSec * dtSec
                true
            }
            if (initialized) {
                val jump = abs(tx.offsetU - prevU)
                assertTrue("Irregular interval dt=${dtMs}ms caused sudden jump=$jump", jump < 0.015f)
            }
            prevU = tx.offsetU
            initialized = true
            assertTrue(tx.offsetU.isFinite() && tx.offsetV.isFinite() && tx.rollRadians.isFinite())
            assertTrue(EisStabilizerEngine.maxCornerOutOfBounds(1920, 1080, tx) <= 0f)
        }
    }

    @Test
    fun delayedGyroBatchPreservesIntervalAndLongGapDecaysSynchronouslyWithSmoothRecovery() {
        val cfg = EisConfig(1920, 1080, sensorOrientationDegrees = 90, isFrontCamera = false, focalLengthPx = 1280f)

        // Part 1: Single delayed gyro batch must keep lastTimestampNs anchored and integrate [prevNs, t2]
        val delayedEngine = EisStabilizerEngine()
        val t0 = 1_000_000_000L
        val t1 = t0 + 33_333_333L
        val t2 = t1 + 33_333_333L
        val t3 = t2 + 33_333_333L
        delayedEngine.update(t0, cfg) { _, _, _ -> false }
        delayedEngine.update(t1, cfg) { _, _, out -> out[0] = 0.010; true }

        val held = delayedEngine.update(t2, cfg) { _, _, _ -> false }
        assertTrue(held.holding)
        val heldU = held.offsetU
        var observedFrom = 0L
        var observedTo = 0L
        val recovered = delayedEngine.update(t3, cfg) { fromNs, toNs, out ->
            observedFrom = fromNs
            observedTo = toNs
            out[0] = 0.008 // full motion across [t1, t3]
            true
        }
        assertEquals("Delayed batch must integrate from last successfully integrated frame t1", t1, observedFrom)
        assertEquals(t3, observedTo)
        assertFalse(recovered.holding)
        assertTrue("Recovered offset must include delayed motion without drop (recovered=${recovered.offsetU} held=$heldU)", recovered.offsetU > heldU)

        // Part 2: Longer missing gap (5 missed frames, 6th hits 200ms > 180ms maxFrameDeltaNs) decays smoothly
        // with synchronized quaternions and recovers without snapping back violently to pre-gap offset.
        val gapEngine = EisStabilizerEngine()
        var t = 1_000_000_000L
        gapEngine.update(t, cfg) { _, _, _ -> false }
        var preGapU = 0f
        repeat(8) {
            t += 33_333_333L
            preGapU = gapEngine.update(t, cfg) { _, _, out -> out[0] = 0.010; out[2] = 0.006; true }.offsetU
        }
        var decayedTx = gapEngine.outputTransform
        repeat(5) {
            t += 33_333_333L
            decayedTx = gapEngine.update(t, cfg) { _, _, _ -> false }
            assertTrue(decayedTx.holding)
            assertTrue(decayedTx.cropZoom <= 1.25f + 1e-4f)
        }
        val decayedU = decayedTx.offsetU
        assertTrue("Multi-frame gap should decay smoothly below preGapU ($decayedU vs $preGapU)", decayedU < preGapU)

        // Frame after 200ms stall resets cleanly and decays smoothly without snapping back to preGapU.
        t += 33_333_333L
        val stallReset = gapEngine.update(t, cfg) { _, _, _ -> true }
        val stallU = stallReset.offsetU
        assertTrue(
            "Stall transition must not snap back (decayed=$decayedU stall=$stallU preGap=$preGapU)",
            abs(stallU - decayedU) < 0.008f
        )
        // First valid integrated frame after stall must stay smooth via recovery blend.
        t += 33_333_333L
        val resumed = gapEngine.update(t, cfg) { _, _, _ -> true }
        assertTrue(
            "Post-stall valid resume must stay strictly bounded and smooth (stall=$stallU resumed=${resumed.offsetU})",
            abs(resumed.offsetU) <= abs(stallU) + 1e-4f
        )
        assertTrue(EisStabilizerEngine.maxCornerOutOfBounds(1920, 1080, resumed) <= 0f)
    }

    @Test
    fun clockSynchronizer_appliesRealRollingShutterSkewMidpointAndRejectsStaleTimestamps() {
        val syncRealtime = EisClockSynchronizer(timestampSourceRealtime = true)
        val sensorTs = 50_000_000_000L
        val ingestTs = 50_050_000_000L
        val exposureNs = 10_000_000L
        val skewNs = 20_000_000L

        val withSkew = syncRealtime.mapToMotionTimestampNs(sensorTs, ingestTs, exposureNs, skewNs)
        assertEquals(
            "Expected exposure/2 + skew/2 midpoint shift (5ms + 10ms = 15ms)",
            sensorTs + 15_000_000L,
            withSkew
        )
        val withoutSkew = syncRealtime.mapToMotionTimestampNs(sensorTs, ingestTs, exposureNs, 0L)
        assertEquals(
            "Zero rollingShutterSkewNs must add zero readout shift",
            sensorTs + 5_000_000L,
            withoutSkew
        )

        // Engine must ignore backward/duplicate timestamps without moving lastTimestampNs backward.
        val engine = EisStabilizerEngine()
        val cfg = EisConfig(1920, 1080, sensorOrientationDegrees = 90, isFrontCamera = false, focalLengthPx = 1280f)
        engine.update(1_000_000_000L, cfg) { _, _, _ -> false }
        engine.update(1_050_000_000L, cfg) { _, _, out -> out[0] = 0.01; true }
        val stale = engine.update(1_040_000_000L, cfg) { _, _, out -> out[0] = 0.5; true }
        assertTrue("Backward timestamp must hold instead of integrating", stale.holding)

        var nextFrom = 0L
        engine.update(1_083_333_333L, cfg) { fromNs, _, out ->
            nextFrom = fromNs
            out[0] = 0.005
            true
        }
        assertEquals(
            "lastTimestampNs must not rewind on out-of-order frame",
            1_050_000_000L,
            nextFrom
        )
    }

    @Test
    fun frontAndRearOrientationsKeepRigidOrthonormalTransformAnd1_25xCrop() {
        val orientations = intArrayOf(0, 90, 180, 270)
        for (isFront in listOf(false, true)) {
            for (orient in orientations) {
                val engine = EisStabilizerEngine()
                val cfg = EisConfig(1920, 1080, orient, isFront, focalLengthPx = 1280f)
                var t = 1_000_000_000L
                engine.update(t, cfg) { _, _, _ -> false }
                repeat(20) { i ->
                    t += 33_333_333L
                    val s = if (i % 2 == 0) 1.0 else -1.0
                    val tx = engine.update(t, cfg) { _, _, out ->
                        out[0] = s * 0.015
                        out[1] = -s * 0.012
                        out[2] = s * 0.010
                        true
                    }
                    val det = tx.cosRoll * tx.cosRoll + tx.sinRoll * tx.sinRoll
                    assertEquals("Rotation must stay orthonormal (rigid)", 1f, det, 1e-5f)
                    assertEquals("zoomInv must match 1/cropZoom", 1f / tx.cropZoom, tx.zoomInv, 1e-5f)
                    assertTrue("Crop must never exceed 1.25x", tx.cropZoom <= 1.25f + 1e-4f)
                    assertTrue("All corners must remain in-bounds", EisStabilizerEngine.maxCornerOutOfBounds(1920, 1080, tx) <= 0f)
                }
            }
        }
    }

    @Test
    fun longDurationThermalBiasDoesNotAccumulateDrift() {
        val engine = EisStabilizerEngine()
        val cfg = EisConfig(1920, 1080, sensorOrientationDegrees = 90, isFrontCamera = false, focalLengthPx = 1280f)
        var t = 1_000_000_000L
        engine.update(t, cfg) { _, _, _ -> false }

        // 60 seconds at 30fps (1800 frames) of tiny thermal gyro bias below deadzone (0.004 rad/s < 0.008 rad/s)
        var maxOffsetPx = 0f
        var lastTx = engine.outputTransform
        repeat(1800) {
            t += 33_333_333L
            lastTx = engine.update(t, cfg) { _, _, out ->
                out[0] = 0.004 * 0.033333333
                out[1] = -0.003 * 0.033333333
                out[2] = 0.002 * 0.033333333
                true
            }
            maxOffsetPx = maxOf(maxOffsetPx, hypot(lastTx.rawCorrectionPxX, lastTx.rawCorrectionPxY))
        }
        assertTrue(
            "60s of sub-deadzone thermal bias must not accumulate drift (maxOffsetPx=$maxOffsetPx)",
            maxOffsetPx < 1.5f
        )
        assertTrue("Final roll drift must stay negligible", abs(lastTx.rollRadians) < 0.002f)
        assertEquals("Crop must settle at fixed 1.25x", 1.25f, lastTx.cropZoom, 1e-3f)
    }
}
