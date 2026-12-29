package com.example.camera

import android.util.Range
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Comprehensive verification of the affine video stabilization rebuild:
 * 1. Live `emitLatestExact` produces strictly affine transforms: constant global roll across
 *    all rows plus exact linear rolling-shutter deskew when real Camera2 skew metadata is
 *    reported (zero non-rigid curvature, zero liquid/jelly warping, zero corner out-of-bounds).
 * 2. Fast left-right pans cancel CMOS diagonal shear accurately at both 1080p and 4K on front
 *    and rear cameras, while stationary or skew=0 frames collapse cleanly to rigid mode.
 * 3. Delayed SensorHub gyro batches (1-2 frames late) keep the integration anchor intact and
 *    integrate full motion on arrival with zero dropped intervals or recovery stutter.
 * 4. Crisp, monotonic, zero-overshoot stop settling (no post-stop floating or rubber-band rebound).
 * 5. Offline/unit-test `emitNext` rolling-shutter mesh uses constant global roll and a pure
 *    least-squares linear slope so straight lines remain mathematically straight.
 * 6. Exact physical Camera2 `computeFocalLengthPx` eliminates rounded 35mm FOV error on 4:3 -> 16:9
 *    cropped Main and Ultra-Wide lenses.
 * 7. Source contracts confirm `uEisRigidMode` fast-path in shaders and `computeFocalLengthPx`
 *    wiring in `CameraEngine.kt`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class EisRigidStabilityTest {

    private fun readSource(relativePath: String): String {
        val candidates = listOf(
            File("app/src/main/java/$relativePath"),
            File("src/main/java/$relativePath")
        )
        return candidates.first { it.exists() }.readText()
    }

    private fun makeConfig(
        width: Int = 3840,
        height: Int = 2160,
        focalLengthPx: Float = 2667f,
        sensorOrientationDeg: Int = 90,
        isFrontCamera: Boolean = false
    ) = EisConfig(
        width = width,
        height = height,
        focalLengthPx = focalLengthPx,
        sensorOrientationDegrees = sensorOrientationDeg,
        isFrontCamera = isFrontCamera
    )

    private fun assertStrictlyAffineLinear(
        t: EisFrameTransform,
        cfg: EisConfig,
        label: String
    ) {
        // Constant global roll across all 13 knots (zero curved/arc lines)
        for (k in 0 until EisRowMeshTransform.KNOT_COUNT) {
            assertEquals(
                "$label: knot $k cosRoll must equal global cosRoll",
                t.cosRoll,
                t.mesh.rowRots[k * 2],
                1e-6f
            )
            assertEquals(
                "$label: knot $k sinRoll must equal global sinRoll",
                t.sinRoll,
                t.mesh.rowRots[k * 2 + 1],
                1e-6f
            )
        }
        // Strictly collinear row offsets (zero second difference / zero jelly or rubber-sheet wave)
        val stepU = t.mesh.rowOffsets[2] - t.mesh.rowOffsets[0]
        val stepV = t.mesh.rowOffsets[3] - t.mesh.rowOffsets[1]
        for (k in 1 until EisRowMeshTransform.KNOT_COUNT - 1) {
            val dU = t.mesh.rowOffsets[(k + 1) * 2] - t.mesh.rowOffsets[k * 2]
            val dV = t.mesh.rowOffsets[(k + 1) * 2 + 1] - t.mesh.rowOffsets[k * 2 + 1]
            assertEquals("$label: row $k U slope must be strictly linear", stepU, dU, 1e-5f)
            assertEquals("$label: row $k V slope must be strictly linear", stepV, dV, 1e-5f)
        }
        // Zero black borders / out-of-bounds corners
        assertEquals(
            "$label: mesh corners must stay strictly inside frame",
            0f,
            EisRowMeshTransform.maxMeshCornerOutOfBounds(cfg.width, cfg.height, t.zoomInv, t.mesh),
            1e-4f
        )
        if (!t.mesh.rollingShutterActive) {
            assertEquals("$label: rigid maxRowDeltaPx must be 0", 0f, t.mesh.maxRowDeltaPx, 0f)
        }
    }

    @Test
    fun liveModeRemainsStrictlyAffineAcrossAllMotionProfilesAndResolutions() {
        val configs = listOf(
            "4K Main" to makeConfig(3840, 2160, 2780f),
            "1080p Main" to makeConfig(1920, 1080, 1390f),
            "4K Ultra-Wide" to makeConfig(3840, 2160, 1500f),
            "1080p Ultra-Wide" to makeConfig(1920, 1080, 750f)
        )
        for ((name, cfg) in configs) {
            val stabilizer = EisLookaheadStabilizer()
            val dtNs = 33_333_333L // 30 fps
            var ts = 1_000_000_000L
            var sawActiveDeskewOnFastPan = false
            var sawRigidWhenStationary = false
            for (i in 0 until 90) {
                ts += dtNs
                val tSec = i / 30.0
                val (wx, wy, wz) = when {
                    i < 10 -> Triple(0.0, 0.0, 0.0) // stationary
                    i < 35 -> Triple(0.0, 0.9, 0.0) // horizontal pan
                    i < 55 -> Triple(0.35 * sin(2.0 * Math.PI * 2.0 * tSec), 0.25 * cos(2.0 * Math.PI * 1.5 * tSec), 0.12 * sin(2.0 * Math.PI * 1.8 * tSec)) // walking bob
                    i < 68 -> Triple(0.0, -2.4, 0.2) // sudden reversal / whip pan
                    else -> Triple(0.0, 0.0, 0.0) // crisp stop
                }
                assertTrue(
                    stabilizer.enqueueFrame(
                        sequenceId = i.toLong() + 1L,
                        frameTimestampNs = ts,
                        motionTimestampNs = ts,
                        exposureTimeNs = 8_000_000L,
                        rollingShutterSkewNs = 20_000_000L
                    )
                )
                val out = stabilizer.emitLatestExact(cfg) { fromNs, toNs, outDelta ->
                    val dtSec = (toNs - fromNs) / 1_000_000_000.0
                    outDelta[0] = wx * dtSec
                    outDelta[1] = wy * dtSec
                    outDelta[2] = wz * dtSec
                    true
                }
                assertStrictlyAffineLinear(out, cfg, "$name frame $i")
                assertEquals("$name frame $i exact timestamp match", ts, out.matchedFrameTimestampNs)
                assertTrue("$name frame $i finite offsetU", out.offsetU.isFinite())
                assertTrue("$name frame $i finite offsetV", out.offsetV.isFinite())
                assertTrue("$name frame $i finite roll", out.rollRadians.isFinite())
                assertTrue(
                    "$name frame $i crop bounds safe",
                    abs(out.offsetU) <= 0.12f && abs(out.offsetV) <= 0.12f
                )
                if (i in 60..66 && out.mesh.rollingShutterActive && out.mesh.maxRowDeltaPx > 5f) {
                    sawActiveDeskewOnFastPan = true
                }
                if (i >= 80 && !out.mesh.rollingShutterActive) {
                    sawRigidWhenStationary = true
                }
            }
            assertTrue("$name must activate linear rolling-shutter deskew during fast pan", sawActiveDeskewOnFastPan)
            assertTrue("$name must collapse back to rigid fast path when stationary", sawRigidWhenStationary)
        }
    }

    @Test
    fun liveFastLeftRightPanCancelsDiagonalRollingShutterShearAt1080pAnd4K() {
        val cases = listOf(
            Triple("Rear 4K landscape-left pan LEFT (+wx)", makeConfig(3840, 2160, 2665f, 90, false), 2.5),
            Triple("Rear 4K landscape-left pan RIGHT (-wx)", makeConfig(3840, 2160, 2665f, 90, false), -2.5),
            Triple("Rear 1080p landscape-left pan LEFT (+wx)", makeConfig(1920, 1080, 1332f, 90, false), 3.0),
            Triple("Front 1080p pan (+wx)", makeConfig(1920, 1080, 1332f, 270, true), 2.5)
        )
        val skewNs = 20_000_000L
        val skewSec = skewNs / 1_000_000_000.0
        val dtNs = 33_333_333L

        for ((label, cfg, wx) in cases) {
            val stabilizer = EisLookaheadStabilizer()
            var ts = 5_000_000_000L
            var last: EisFrameTransform? = null
            for (i in 0 until 20) {
                ts += dtNs
                stabilizer.enqueueFrame(i + 1L, ts, ts, 8_000_000L, skewNs)
                last = stabilizer.emitLatestExact(cfg) { fromNs, toNs, outDelta ->
                    val dt = (toNs - fromNs) / 1_000_000_000.0
                    outDelta[0] = wx * dt
                    outDelta[1] = 0.0
                    outDelta[2] = 0.0
                    true
                }
            }
            val out = last!!
            assertStrictlyAffineLinear(out, cfg, label)
            assertTrue("$label: rolling shutter must be active", out.mesh.rollingShutterActive)
            // Exact total top-to-bottom horizontal shear in raw sensor U pixels for landscape pan:
            // Rear 90: +wx shifts bottom row +U -> deskew samples +U at knot 12 vs knot 0
            // Front 270: +wx shifts bottom row +U -> deskew samples +U at knot 12 vs knot 0
            val expectedTotalShearPx = (wx * skewSec * cfg.focalLengthPx).toFloat()
            val actualTotalShearPx = (out.mesh.getOffsetU(12) - out.mesh.getOffsetU(0)) * cfg.width
            assertEquals(
                "$label: linear RS deskew must cancel >98% of diagonal shear",
                expectedTotalShearPx,
                actualTotalShearPx,
                abs(expectedTotalShearPx) * 0.02f
            )
            // Verify fast direction reversal flips deskew sign immediately with zero overshoot
            ts += dtNs
            stabilizer.enqueueFrame(21L, ts, ts, 8_000_000L, skewNs)
            val rev = stabilizer.emitLatestExact(cfg) { fromNs, toNs, outDelta ->
                val dt = (toNs - fromNs) / 1_000_000_000.0
                outDelta[0] = -wx * dt
                outDelta[1] = 0.0
                outDelta[2] = 0.0
                true
            }
            assertStrictlyAffineLinear(rev, cfg, "$label reversal")
            val revShearPx = (rev.mesh.getOffsetU(12) - rev.mesh.getOffsetU(0)) * cfg.width
            assertTrue(
                "$label: reversal must immediately flip deskew sign (orig=$actualTotalShearPx, rev=$revShearPx)",
                actualTotalShearPx * revShearPx < 0f
            )
        }
    }

    @Test
    fun delayedGyroBatchKeepsAnchorAndIntegratesFullMotionWithoutDropOrStutter() {
        val stabilizer = EisLookaheadStabilizer()
        val cfg = makeConfig(width = 1920, height = 1080, focalLengthPx = 1350f)
        val dtNs = 33_333_333L
        val baseTs = 2_000_000_000L
        val queriedRanges = mutableListOf<Pair<Long, Long>>()

        // Frame 0: initial anchor
        stabilizer.enqueueFrame(1, baseTs, baseTs, 8_000_000L, 18_000_000L)
        val t0 = stabilizer.emitLatestExact(cfg) { _, _, d -> d[0] = 0.0; d[1] = 0.0; d[2] = 0.0; true }
        assertStrictlyAffineLinear(t0, cfg, "init")
        assertFalse(t0.holding)

        // Frame 1: gyro sample arrives late -> returns false
        val ts1 = baseTs + dtNs
        stabilizer.enqueueFrame(2, ts1, ts1, 8_000_000L, 18_000_000L)
        val t1 = stabilizer.emitLatestExact(cfg) { fromNs, toNs, _ ->
            queriedRanges.add(fromNs to toNs)
            false
        }
        assertTrue("Frame 1 must hold smoothly on 1-frame delayed gyro", t1.holding)
        assertEquals("Short delay must NOT increment missingGyroIntervals", 0L, stabilizer.missingGyroIntervals)
        assertStrictlyAffineLinear(t1, cfg, "delayed frame 1")

        // Frame 2: delayed gyro batch arrives -> query MUST still start from baseTs (no dropped interval!)
        val ts2 = baseTs + 2L * dtNs
        stabilizer.enqueueFrame(3, ts2, ts2, 8_000_000L, 18_000_000L)
        val t2 = stabilizer.emitLatestExact(cfg) { fromNs, toNs, outDelta ->
            queriedRanges.add(fromNs to toNs)
            val dtSec = (toNs - fromNs) / 1_000_000_000.0
            outDelta[0] = 0.8 * dtSec // real motion over full 2-frame span
            outDelta[1] = 0.0
            outDelta[2] = 0.0
            true
        }
        assertEquals("Delayed frame query must stay anchored at baseTs", baseTs to ts2, queriedRanges.first { it.second == ts2 })
        assertFalse("Frame 2 must recover cleanly once gyro arrives", t2.holding)
        assertEquals("No interval should be permanently lost", 0L, stabilizer.missingGyroIntervals)
        assertTrue("Full delayed motion must produce real compensation", hypot(t2.rawCorrectionPxX, t2.rawCorrectionPxY) > 10f)
        assertStrictlyAffineLinear(t2, cfg, "recovered frame 2")
    }

    @Test
    fun stopSettlingIsMonotonicWithZeroOvershootOrPostStopFloating() {
        val stabilizer = EisLookaheadStabilizer()
        val cfg = makeConfig(width = 1920, height = 1080, focalLengthPx = 1350f)
        val dtNs = 33_333_333L
        var ts = 3_000_000_000L

        // Initial frame
        stabilizer.enqueueFrame(1, ts, ts, 8_000_000L, 0L)
        stabilizer.emitLatestExact(cfg) { _, _, d -> d[0] = 0.0; d[1] = 0.0; d[2] = 0.0; true }

        // Pan steadily for 0.4s (12 frames) to build a real stabilization offset
        var peakMag = 0f
        var peakSign = 0f
        for (i in 1..12) {
            ts += dtNs
            stabilizer.enqueueFrame(i.toLong() + 1L, ts, ts, 8_000_000L, 0L)
            val out = stabilizer.emitLatestExact(cfg) { fromNs, toNs, d ->
                val dtSec = (toNs - fromNs) / 1_000_000_000.0
                d[0] = 0.35 * dtSec
                d[1] = 0.0
                d[2] = 0.0
                true
            }
            if (abs(out.offsetU) > peakMag) {
                peakMag = abs(out.offsetU)
                peakSign = if (out.offsetU >= 0f) 1f else -1f
            }
        }
        assertTrue("Pan must build meaningful rigid offset", peakMag > 0.01f)

        // Stop abruptly and observe 18 frames (0.60 s): must decay monotonically with ZERO overshoot
        var prevMag = peakMag
        var finalMag = peakMag
        for (i in 1..18) {
            ts += dtNs
            stabilizer.enqueueFrame(13L + i.toLong(), ts, ts, 8_000_000L, 0L)
            val out = stabilizer.emitLatestExact(cfg) { _, _, d ->
                d[0] = 0.0; d[1] = 0.0; d[2] = 0.0; true
            }
            val mag = abs(out.offsetU)
            if (mag > 1e-4f) {
                assertTrue(
                    "Frame $i after stop must NOT rebound/overshoot past zero (offsetU=${out.offsetU})",
                    out.offsetU * peakSign >= -1e-4f
                )
            }
            assertTrue(
                "Frame $i after stop must decay monotonically (mag=$mag > prev=$prevMag)",
                mag <= prevMag + 1e-4f
            )
            prevMag = mag
            finalMag = mag
        }
        assertTrue(
            "After 0.60s stationary, residual offset must be < 5% of peak (residual=$finalMag, peak=$peakMag)",
            finalMag < peakMag * 0.05f
        )
    }

    @Test
    fun offlineRollingShutterMeshIsPurelyLinearWithConstantRoll() {
        val stabilizer = EisLookaheadStabilizer(lookaheadFrames = 7)
        val cfg = makeConfig(width = 1920, height = 1080, focalLengthPx = 1350f)
        val dtNs = 33_333_333L
        val baseTs = 4_000_000_000L
        val wx = 0.6
        val wy = 0.8
        val wz = 0.3

        // Enqueue noisy RS interval rates to verify least-squares linear deskew removes ripples
        var emitted: EisFrameTransform? = null
        for (i in 0 until 10) {
            val ts = baseTs + i * dtNs
            stabilizer.enqueueFrame(i.toLong() + 1L, ts, ts, 8_000_000L, 18_000_000L)
            if (stabilizer.canEmit()) {
                emitted = stabilizer.emitNext(cfg) { fromNs, toNs, outDelta ->
                    val dtSec = (toNs - fromNs) / 1_000_000_000.0
                    // Inject slight synthetic knot ripple on sub-frame queries
                    val ripple = if (abs(dtSec) < 0.02) 0.002 * sin(toNs / 1_000_000.0) else 0.0
                    outDelta[0] = wx * dtSec + ripple
                    outDelta[1] = wy * dtSec - ripple
                    outDelta[2] = wz * dtSec + ripple
                    true
                }
            }
        }
        val out = emitted!!
        assertTrue(out.mesh.rollingShutterActive)

        // All 13 knots must share the exact same global roll (zero curved arc lines)
        val c0 = out.mesh.rowRots[0]
        val s0 = out.mesh.rowRots[1]
        for (k in 1 until EisRowMeshTransform.KNOT_COUNT) {
            assertEquals("Knot $k cosRoll must be constant", c0, out.mesh.rowRots[k * 2], 1e-6f)
            assertEquals("Knot $k sinRoll must be constant", s0, out.mesh.rowRots[k * 2 + 1], 1e-6f)
        }

        // All 13 knots must be strictly collinear (zero second difference / zero wavy jelly)
        val stepU = out.mesh.rowOffsets[2] - out.mesh.rowOffsets[0]
        val stepV = out.mesh.rowOffsets[3] - out.mesh.rowOffsets[1]
        for (k in 1 until EisRowMeshTransform.KNOT_COUNT - 1) {
            val dU = out.mesh.rowOffsets[(k + 1) * 2] - out.mesh.rowOffsets[k * 2]
            val dV = out.mesh.rowOffsets[(k + 1) * 2 + 1] - out.mesh.rowOffsets[k * 2 + 1]
            assertEquals("Row $k U slope must be strictly linear", stepU, dU, 1e-5f)
            assertEquals("Row $k V slope must be strictly linear", stepV, dV, 1e-5f)
        }
    }

    @Test
    fun computeFocalLengthPxUsesPhysicalSensorAndAspectCropInsteadOfRounded35mm() {
        // Real-world flagship Main: 6.8mm on 9.8x7.35mm 4:3 sensor (active array full)
        // Diagonal 35mm equiv ~ 24mm -> naive formula gives 3840 * 24 / 36 = 2560 px.
        // True horizontal focal length on 16:9 crop (full 9.8mm width) = 3840 * 6.8 / 9.8 = 2664.5 px!
        val mainLens = DetectedLensInfo(
            cameraId = "0",
            physicalId = null,
            isStandalonePublic = true,
            isLogicalMultiCamera = false,
            isFront = false,
            focalLengthMm = 6.8f,
            focalLength35mmEquiv = 24,
            sensorWidthMm = 9.8f,
            sensorHeightMm = 7.35f,
            aperture = 1.7f,
            label = "1×",
            zoomEquivalent = 1.0f,
            zoomRatioRange = Range(1.0f, 10.0f),
            lensType = LensType.WIDE_MAIN,
            hasFlash = true,
            supportsManualSensor = true,
            supportsManualFocus = true,
            supportsRawSensor = true,
            supportsSustainedRawVideo = false,
            supportsVideoStabilization = true,
            supportsUltraHighResSensor = false,
            maxJpegSize = null,
            maxResJpegSize = null,
            pixelArraySize = null,
            activeArraySize = null,
            minFocusDistance = 10f,
            isoRange = Range(100, 3200),
            exposureTimeRangeNs = Range(100_000L, 1_000_000_000L),
            supportedYuvSizes = emptyList(),
            supportedVideoConfigs = emptyList(),
            switchMethod = LensSwitchMethod.STANDALONE_CAMERA_ID,
            sensorOrientation = 90,
            isTimestampSourceRealtime = true
        )
        val mainPx = OpticalCalibrationMath.computeFocalLengthPx(mainLens, 3840, 2160)
        assertEquals(3840f * 6.8f / 9.8f, mainPx, 1f)

        // Ultra-Wide: 2.2mm on 6.4x4.8mm 4:3 sensor
        val uwLens = mainLens.copy(
            cameraId = "2",
            lensType = LensType.ULTRA_WIDE,
            label = "0.5×",
            zoomEquivalent = 0.5f,
            focalLengthMm = 2.2f,
            focalLength35mmEquiv = 13,
            sensorWidthMm = 6.4f,
            sensorHeightMm = 4.8f
        )
        val uwPx = OpticalCalibrationMath.computeFocalLengthPx(uwLens, 3840, 2160)
        assertEquals(3840f * 2.2f / 6.4f, uwPx, 1f)

        // Fallback when physical sensor metadata is missing
        val noPhysical = mainLens.copy(sensorWidthMm = null, sensorHeightMm = null, focalLengthMm = null)
        assertEquals(1920f * 24f / 36f, OpticalCalibrationMath.computeFocalLengthPx(noPhysical, 1920, 1080), 0.1f)
    }

    @Test
    fun shaderFastPathAndEngineFocalLengthWiringAreIntact() {
        val pipelineSrc = readSource("com/example/camera/CustomVideoPipeline.kt")
        assertTrue(pipelineSrc.contains("uniform float uEisRigidMode;"))
        assertTrue(pipelineSrc.contains("if (uEisRigidMode > 0.5)"))
        val rigidLookupCount = Regex("""glGetUniformLocation\([^,]+,\s*"uEisRigidMode"\)""")
            .findAll(pipelineSrc)
            .count()
        assertEquals("All 5 GLSL programs must look up uEisRigidMode", 5, rigidLookupCount)

        val engineSrc = readSource("com/example/camera/CameraEngine.kt")
        val exactCalls = Regex("""OpticalCalibrationMath\.computeFocalLengthPx\(""")
            .findAll(engineSrc)
            .count()
        assertTrue("CameraEngine must wire computeFocalLengthPx across all 7 EIS+ call sites", exactCalls >= 7)

        val specialSrc = readSource("com/example/camera/Camera2SpecialCapture.kt")
        assertFalse(
            "lookupRollingShutterSkewNs must never fall back to stale lastCapturedRollingShutterSkewNs",
            specialSrc.contains("return if (skew > 0L) skew else lastCapturedRollingShutterSkewNs")
        )
    }
}
