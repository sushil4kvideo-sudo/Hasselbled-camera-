package com.example.camera

import android.hardware.camera2.CaptureRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin

class EisLookaheadAndMeshTest {

    private fun integrateSinusoid(
        fromNs: Long,
        toNs: Long,
        outDeltaRad: DoubleArray,
        wx: (Double) -> Double = { 0.0 },
        wy: (Double) -> Double = { 0.0 },
        wz: (Double) -> Double = { 0.0 },
        steps: Int = 16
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

    private fun makeConfig(
        width: Int = 1920,
        height: Int = 1080,
        sensorOrientation: Int = 90,
        isFront: Boolean = false,
        focalPx: Float = 1400f
    ) = EisConfig(
        width = width,
        height = height,
        sensorOrientationDegrees = sensorOrientation,
        isFrontCamera = isFront,
        focalLengthPx = focalPx,
        zoomRatio = 1.0f
    )

    @Test
    fun stationaryCameraSixtySecondsHasZeroDrift() {
        val stabilizer = EisLookaheadStabilizer(EisLookaheadStabilizer.DEFAULT_LOOKAHEAD_FRAMES)
        val config = makeConfig()
        val frameNs = 33_333_333L
        var maxOffsetPx = 0f
        var maxRollRad = 0f
        var emitted = 0

        for (i in 1..1800) {
            val ts = i * frameNs
            assertTrue(stabilizer.enqueueFrame(i.toLong(), ts, ts, 10_000_000L, 12_000_000L))
            if (stabilizer.canEmit()) {
                val t = stabilizer.emitNext(config, flushing = false) { _, _, out ->
                    out[0] = 0.0; out[1] = 0.0; out[2] = 0.0
                    true
                }
                emitted++
                maxOffsetPx = max(maxOffsetPx, hypot(t.rawCorrectionPxX, t.rawCorrectionPxY))
                maxRollRad = max(maxRollRad, abs(t.rollRadians))
                assertEquals(0f, EisRowMeshTransform.maxMeshCornerOutOfBounds(config.width, config.height, t.zoomInv, t.mesh), 1e-4f)
            }
        }
        while (stabilizer.pendingEmitCount > 0) {
            val t = stabilizer.emitNext(config, flushing = true) { _, _, out ->
                out[0] = 0.0; out[1] = 0.0; out[2] = 0.0
                true
            }
            emitted++
            maxOffsetPx = max(maxOffsetPx, hypot(t.rawCorrectionPxX, t.rawCorrectionPxY))
        }
        assertEquals(1800, emitted)
        assertTrue("Stationary camera drifted: ${maxOffsetPx}px", maxOffsetPx < 0.01f)
        assertTrue("Stationary camera rolled: ${maxRollRad}rad", maxRollRad < 0.0001f)
    }

    @Test
    fun walkingShakeShowsStrongHorizontalAndVerticalAttenuation() {
        val stabilizer = EisLookaheadStabilizer(7)
        val config = makeConfig(width = 1920, height = 1080, sensorOrientation = 90)
        val frameNs = 33_333_333L
        val omega = 2.0 * PI * 2.0 // 2 Hz walking bob
        val ampRad = Math.toRadians(2.2)

        val rawXList = ArrayList<Float>()
        val rawYList = ArrayList<Float>()
        val resXList = ArrayList<Float>()
        val resYList = ArrayList<Float>()

        for (i in 1..150) {
            val ts = i * frameNs
            stabilizer.enqueueFrame(i.toLong(), ts, ts, 8_000_000L, 12_000_000L)
            if (stabilizer.canEmit()) {
                val out = stabilizer.emitNext(config) { fromNs, toNs, d ->
                    integrateSinusoid(
                        fromNs, toNs, d,
                        wx = { t -> ampRad * omega * kotlin.math.cos(omega * t) },
                        wy = { t -> ampRad * 0.8 * omega * kotlin.math.cos(omega * t + 0.6) }
                    )
                }
                val emitSec = out.matchedMotionTimestampNs / 1_000_000_000.0
                val tStartSec = frameNs / 1_000_000_000.0
                val rawPitchPx = (ampRad * (sin(omega * emitSec) - sin(omega * tStartSec)) * config.focalLengthPx).toFloat()
                val rawYawPx = (ampRad * 0.8 * (sin(omega * emitSec + 0.6) - sin(omega * tStartSec + 0.6)) * config.focalLengthPx).toFloat()
                if (i > 25) {
                    // For sensorOrient=90 rear camera, rawCorrectionPx matches (+pitch, -yaw) directly
                    val trueRawX = rawPitchPx
                    val trueRawY = -rawYawPx
                    rawXList.add(trueRawX)
                    rawYList.add(trueRawY)
                    resXList.add(trueRawX - out.rawCorrectionPxX)
                    resYList.add(trueRawY - out.rawCorrectionPxY)
                    assertEquals(0f, EisRowMeshTransform.maxMeshCornerOutOfBounds(config.width, config.height, out.zoomInv, out.mesh), 1e-4f)
                }
            }
        }
        fun acRms(xs: List<Float>, ys: List<Float>): Float {
            val mx = xs.average().toFloat()
            val my = ys.average().toFloat()
            var sumSq = 0.0
            for (k in xs.indices) {
                val dx = xs[k] - mx
                val dy = ys[k] - my
                sumSq += dx * dx + dy * dy
            }
            return kotlin.math.sqrt(sumSq / xs.size).toFloat()
        }
        val rawRms = acRms(rawXList, rawYList)
        val resRms = acRms(resXList, resYList)
        assertTrue(
            "Expected strong walking shake AC attenuation (rawRms=$rawRms, resRms=$resRms)",
            resRms < rawRms * 0.40f
        )
    }

    @Test
    fun fastPanWithSuddenStopSettlesWithoutRubberBandRebound() {
        val stabilizer = EisLookaheadStabilizer(7)
        val config = makeConfig(width = 1920, height = 1080, sensorOrientation = 90)
        val frameNs = 33_333_333L
        val panOffsetsAfterStop = ArrayList<Float>()

        // Frames 1..30: fast steady pan (1.0 rad/s yaw), Frames 31..65: sudden dead stop
        for (i in 1..65) {
            val ts = i * frameNs
            stabilizer.enqueueFrame(i.toLong(), ts, ts, 8_000_000L, 12_000_000L)
            if (stabilizer.canEmit()) {
                val out = stabilizer.emitNext(config) { fromNs, toNs, d ->
                    integrateSinusoid(
                        fromNs, toNs, d,
                        wy = { t -> if (t <= 1.0) 1.0 else 0.0 }
                    )
                }
                val emitFrame = out.matchedFrameTimestampNs / frameNs
                if (emitFrame >= 32L) {
                    panOffsetsAfterStop.add(out.rawCorrectionPxY)
                }
            }
        }
        while (stabilizer.pendingEmitCount > 0) {
            val out = stabilizer.emitNext(config, flushing = true) { fromNs, toNs, d ->
                integrateSinusoid(
                    fromNs, toNs, d,
                    wy = { t -> if (t <= 1.0) 1.0 else 0.0 }
                )
            }
            val emitFrame = out.matchedFrameTimestampNs / frameNs
            if (emitFrame >= 32L) {
                panOffsetsAfterStop.add(out.rawCorrectionPxY)
            }
        }
        val finalResidual = abs(panOffsetsAfterStop.last())
        assertTrue("Expected settled residual near 0 after pan stop, got ${finalResidual}px", finalResidual < 2.0f)
        // Verify no large opposite-sign rubber-band overshoot after stop
        val peakOppositeSign = panOffsetsAfterStop.maxOfOrNull { it } ?: 0f
        assertTrue("Unexpected rubber-band overshoot after pan stop: ${peakOppositeSign}px", peakOppositeSign < 15.0f)
    }

    @Test
    fun delayedGyroBatchWaitsInLookaheadAndNeverSlamsOnArrival() {
        val stabilizer = EisLookaheadStabilizer(7)
        val config = makeConfig()
        val frameNs = 33_333_333L
        val deliveredUpToNs = longArrayOf(0L)
        val prevOffsets = ArrayList<Float>()
        val maxFrameJumpLimitPx = 120f
        var maxJumpPx = 0f

        for (i in 1..40) {
            val ts = i * frameNs
            // SensorHub delivers gyro samples 3 frames behind camera frames!
            deliveredUpToNs[0] = ((i - 3).coerceAtLeast(0)) * frameNs
            stabilizer.enqueueFrame(i.toLong(), ts, ts, 8_000_000L, 12_000_000L)
            if (stabilizer.canEmit()) {
                val out = stabilizer.emitNext(config) { fromNs, toNs, d ->
                    val maxT = max(fromNs, toNs)
                    if (maxT > deliveredUpToNs[0]) {
                        false
                    } else {
                        integrateSinusoid(fromNs, toNs, d, wy = { 0.45 * sin(2.0 * PI * 1.5 * it) })
                    }
                }
                assertTrue("Delayed gyro by 3 frames should still integrate cleanly via 7-frame lookahead", !out.holding)
                val mag = hypot(out.rawCorrectionPxX, out.rawCorrectionPxY)
                if (prevOffsets.isNotEmpty()) {
                    val jump = abs(mag - prevOffsets.last())
                    if (jump > maxJumpPx) maxJumpPx = jump
                }
                prevOffsets.add(mag)
            }
        }
        assertEquals(0L, stabilizer.missingGyroIntervals)
        assertTrue("Unexpected single-frame slam jump: ${maxJumpPx}px", maxJumpPx < maxFrameJumpLimitPx)
    }

    @Test
    fun genuineMissingGyroAdvancesAnchorInsteadOfAccumulatingMultiFrameSlam() {
        val stabilizer = EisLookaheadStabilizer(3)
        val config = makeConfig()
        val frameNs = 33_333_333L
        var lastOffsetU = 0f
        var maxJumpAfterRecoveryU = 0f

        for (i in 1..20) {
            val ts = i * frameNs
            stabilizer.enqueueFrame(i.toLong(), ts, ts, 8_000_000L, 0L)
            if (stabilizer.canEmit()) {
                val out = stabilizer.emitNext(config) { fromNs, toNs, d ->
                    // Drop gyro completely for frames 6..9 even at emission time
                    val toFrame = toNs / frameNs
                    if (toFrame in 6L..9L) {
                        false
                    } else {
                        // Huge steady rotation rate during gap would slam violently if anchor stayed pinned!
                        integrateSinusoid(fromNs, toNs, d, wy = { 1.2 })
                    }
                }
                if (i >= 9) {
                    val jump = abs(out.offsetU - lastOffsetU)
                    if (jump > maxJumpAfterRecoveryU) maxJumpAfterRecoveryU = jump
                }
                lastOffsetU = out.offsetU
            }
        }
        assertTrue("Expected missing intervals to be counted", stabilizer.missingGyroIntervals > 0L)
        assertTrue(
            "Recovery after genuine gyro gap must stay smoothly bounded (jumpU=$maxJumpAfterRecoveryU)",
            maxJumpAfterRecoveryU < 0.08f
        )
    }

    @Test
    fun twelveRowRollingShutterMeshCompensatesSkewAndCollapsesWhenZero() {
        val stabilizer = EisLookaheadStabilizer(7)
        val config = makeConfig(width = 1920, height = 1080, sensorOrientation = 90)
        val frameNs = 33_333_333L

        // Case A: real 18 ms rolling shutter skew under fast yaw
        var skewTransform: EisFrameTransform? = null
        for (i in 1..15) {
            val ts = i * frameNs
            stabilizer.enqueueFrame(i.toLong(), ts, ts, 8_000_000L, 18_000_000L)
            if (stabilizer.canEmit()) {
                skewTransform = stabilizer.emitNext(config) { fromNs, toNs, d ->
                    integrateSinusoid(fromNs, toNs, d, wy = { 1.5 })
                }
            }
        }
        val active = requireNotNull(skewTransform)
        assertTrue("Expected 12-row rolling shutter mesh active", active.mesh.rollingShutterActive)
        assertTrue("Expected non-zero row delta under yaw + skew", active.mesh.maxRowDeltaPx > 1.5f)
        // Top row (0) and bottom row (12) must differ opposite sides around center row (6)
        val topV = active.mesh.getOffsetV(0)
        val midV = active.mesh.getOffsetV(6)
        val botV = active.mesh.getOffsetV(12)
        assertTrue("Top and bottom knots must skew symmetrically around center", (topV - midV) * (botV - midV) < 0f)
        // Verify monotonic continuity and strict bounds across ALL 13 knots
        assertEquals(0f, EisRowMeshTransform.maxMeshCornerOutOfBounds(config.width, config.height, active.zoomInv, active.mesh), 1e-4f)
        for (k in 0 until EisRowMeshTransform.KNOT_COUNT - 1) {
            val dPx = hypot(
                (active.mesh.getOffsetU(k + 1) - active.mesh.getOffsetU(k)) * config.width,
                (active.mesh.getOffsetV(k + 1) - active.mesh.getOffsetV(k)) * config.height
            )
            assertTrue("Adjacent row shear too large: ${dPx}px", dPx <= 22.1f)
        }

        // Case B: rollingShutterSkewNs == 0 MUST collapse to uniform rigid transform (never fabricate skew)
        stabilizer.reset()
        var rigidTransform: EisFrameTransform? = null
        for (i in 1..15) {
            val ts = i * frameNs
            stabilizer.enqueueFrame(i.toLong(), ts, ts, 8_000_000L, 0L)
            if (stabilizer.canEmit()) {
                rigidTransform = stabilizer.emitNext(config) { fromNs, toNs, d ->
                    integrateSinusoid(fromNs, toNs, d, wy = { 1.5 })
                }
            }
        }
        val rigid = requireNotNull(rigidTransform)
        assertFalse("Rolling shutter MUST stay inactive when skewNs == 0", rigid.mesh.rollingShutterActive)
        assertEquals(0f, rigid.mesh.maxRowDeltaPx, 1e-5f)
        for (k in 0 until EisRowMeshTransform.KNOT_COUNT) {
            assertEquals(rigid.mesh.getOffsetU(0), rigid.mesh.getOffsetU(k), 1e-6f)
            assertEquals(rigid.mesh.getOffsetV(0), rigid.mesh.getOffsetV(k), 1e-6f)
        }
    }

    @Test
    fun orientationsResolutionsAndFlushMaintainExactTimestampMatching() {
        val configs = listOf(
            makeConfig(1920, 1080, sensorOrientation = 0, isFront = false),
            makeConfig(1920, 1080, sensorOrientation = 90, isFront = false),
            makeConfig(1920, 1080, sensorOrientation = 180, isFront = false),
            makeConfig(1920, 1080, sensorOrientation = 270, isFront = true),
            makeConfig(3840, 2160, sensorOrientation = 90, isFront = false, focalPx = 2800f)
        )
        val frameNs = 33_333_333L

        for (cfg in configs) {
            val stabilizer = EisLookaheadStabilizer(7)
            val expectedTimestamps = ArrayList<Long>()
            val emittedTimestamps = ArrayList<Long>()

            for (i in 1..30) {
                val ts = i * frameNs
                assertTrue(stabilizer.enqueueFrame(i.toLong(), ts, ts, 8_000_000L, 14_000_000L))
                expectedTimestamps.add(ts)
                if (stabilizer.canEmit()) {
                    val out = stabilizer.emitNext(cfg) { fromNs, toNs, d ->
                        integrateSinusoid(
                            fromNs, toNs, d,
                            wx = { 0.35 * sin(2.0 * PI * 1.2 * it) },
                            wy = { 0.45 * sin(2.0 * PI * 0.9 * it) },
                            wz = { 0.12 * sin(2.0 * PI * 1.0 * it) }
                        )
                    }
                    emittedTimestamps.add(out.matchedFrameTimestampNs)
                    assertEquals(0f, EisRowMeshTransform.maxMeshCornerOutOfBounds(cfg.width, cfg.height, out.zoomInv, out.mesh), 1e-4f)
                }
            }
            while (stabilizer.pendingEmitCount > 0) {
                val out = stabilizer.emitNext(cfg, flushing = true) { fromNs, toNs, d ->
                    integrateSinusoid(fromNs, toNs, d, wy = { 0.2 })
                }
                emittedTimestamps.add(out.matchedFrameTimestampNs)
            }
            assertEquals("All queued frames must flush completely for ${cfg.width}x${cfg.height} orient=${cfg.sensorOrientationDegrees}", expectedTimestamps, emittedTimestamps)
        }
    }

    @Test
    fun duplicateAndOutOfOrderFramesRejectedAndResetCleanly() {
        val stabilizer = EisLookaheadStabilizer(7)
        val frameNs = 33_333_333L
        assertTrue(stabilizer.enqueueFrame(1, 100L, 100L, 0L, 0L))
        assertFalse(stabilizer.enqueueFrame(2, 100L, 100L, 0L, 0L)) // duplicate
        assertFalse(stabilizer.enqueueFrame(3, 50L, 50L, 0L, 0L)) // out-of-order
        assertEquals(1L, stabilizer.duplicateFrames)
        assertEquals(1L, stabilizer.outOfOrderFrames)
        stabilizer.reset()
        assertEquals(0L, stabilizer.duplicateFrames)
        assertEquals(0L, stabilizer.outOfOrderFrames)
        assertTrue(stabilizer.enqueueFrame(1, frameNs, frameNs, 0L, 0L))
    }

    @Test
    fun oisAndHalEisConflictDetectionFlagsEveryUnsafeCase() {
        val clean = VideoStabilizationCoordinator.assessOisConflict(
            eisPlusActive = true,
            requestedOisMode = CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF,
            actualOisMode = CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF,
            requestedHalEisMode = CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
            actualHalEisMode = CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
            oisSampleCount = 4,
            oisMaxShiftUm = 0.2f
        )
        assertFalse(clean.conflictDetected)

        val oisRetained = VideoStabilizationCoordinator.assessOisConflict(
            eisPlusActive = true,
            requestedOisMode = CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF,
            actualOisMode = CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON,
            requestedHalEisMode = CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
            actualHalEisMode = CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
            oisSampleCount = 0,
            oisMaxShiftUm = 0f
        )
        assertTrue(oisRetained.conflictDetected)

        val oisMoving = VideoStabilizationCoordinator.assessOisConflict(
            eisPlusActive = true,
            requestedOisMode = CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF,
            actualOisMode = CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF,
            requestedHalEisMode = CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
            actualHalEisMode = CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
            oisSampleCount = 6,
            oisMaxShiftUm = 8.4f
        )
        assertTrue(oisMoving.conflictDetected)

        val halEisOn = VideoStabilizationCoordinator.assessOisConflict(
            eisPlusActive = true,
            requestedOisMode = CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF,
            actualOisMode = CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF,
            requestedHalEisMode = CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
            actualHalEisMode = CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON,
            oisSampleCount = 0,
            oisMaxShiftUm = 0f
        )
        assertTrue(halEisOn.conflictDetected)
    }

    @Test
    fun sourceWiringAndDiagnosticsReportContainAllRequiredGuarantees() {
        val specialCapture = File("src/main/java/com/example/camera/Camera2SpecialCapture.kt").readText()
        assertFalse(
            "applyNativeControls must not pass null CaptureCallback",
            Regex("""applyNativeControls[\s\S]{0,4500}session\.setRepeatingRequest\(req\.build\(\),\s*null,\s*handler\)""").containsMatchIn(specialCapture)
        )
        assertTrue(specialCapture.contains("activeRepeatingCaptureCallback"))
        assertTrue(specialCapture.contains("VideoStabilizationCoordinator.assessOisConflict("))

        val pipeline = File("src/main/java/com/example/camera/CustomVideoPipeline.kt").readText()
        assertTrue(pipeline.contains("uniform vec2 uEisRowOffset[13];"))
        assertTrue(pipeline.contains("uniform vec2 uEisRowRot[13];"))
        assertTrue(pipeline.contains("for (int i = 0; i <= 12; i++)"))
        val meshUses = Regex("applyEisRowMesh\\(").findAll(pipeline).count()
        assertTrue("Expected applyEisRowMesh used in all 5 shaders (+1 definition), got $meshUses", meshUses >= 6)

        val report = EisDiagnosticsSnapshot(
            timestampMs = 1_700_000_000_000L,
            eisEnabled = true,
            activeLensLabel = "cam0/phys2",
            resolutionLabel = "1920x1080",
            targetFps = 30,
            actualGyroHz = 200f,
            syncStatus = "SYNCED_RT",
            lookaheadDepth = 7,
            lookaheadQueueSize = 7,
            rollingShutterEnabled = true,
            rollingShutterSkewMs = 12.5f,
            oisConflictDetected = true,
            oisRejectionDetail = "OIS retained ON"
        ).toDetailedReport()

        assertTrue(report.contains("actualRate=200.0 Hz"))
        assertTrue(report.contains("syncStatus=SYNCED_RT"))
        assertTrue(report.contains("frameToTransformMatch=EXACT_MATCH"))
        assertTrue(report.contains("ACTIVE (12-row mesh)"))
        assertTrue(report.contains("oisConflict=DETECTED"))
        assertTrue(report.contains("OIS retained ON"))
    }
}
