package com.example.camera

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

class PortraitVideoOpticalBokehTest {

    @Test
    fun computeBokehBufferSize_preservesAspectRatioAndEvenAlignment() {
        val cases = listOf(
            3840 to 2160, // 4K 16:9
            1920 to 1080, // 1080p 16:9
            1280 to 720,  // 720p 16:9
            1080 to 1920, // 1080p 9:16 portrait
            1440 to 1080, // 4:3
            1080 to 1440  // 3:4 portrait
        )
        for ((srcW, srcH) in cases) {
            val srcAspect = srcW.toFloat() / srcH.toFloat()
            for (cap in listOf(
                PortraitMaskMath.BOKEH_SIDE_HIGH,
                PortraitMaskMath.BOKEH_SIDE_MEDIUM,
                PortraitMaskMath.BOKEH_SIDE_LOW
            )) {
                val (bw, bh) = PortraitMaskMath.computeBokehBufferSize(srcW, srcH, cap)
                assertTrue("Width must be even for ${srcW}x${srcH}@$cap: $bw", bw % 2 == 0)
                assertTrue("Height must be even for ${srcW}x${srcH}@$cap: $bh", bh % 2 == 0)
                assertTrue("Width must not exceed source: $bw > $srcW", bw <= srcW)
                assertTrue("Height must not exceed source: $bh > $srcH", bh <= srcH)
                val maxOut = maxOf(bw, bh)
                assertTrue("Long side must not exceed cap $cap: $maxOut", maxOut <= cap)
                val outAspect = bw.toFloat() / bh.toFloat()
                assertTrue(
                    "Aspect mismatch for ${srcW}x${srcH}@$cap: src=$srcAspect out=$outAspect",
                    abs(outAspect - srcAspect) < 0.03f
                )
            }
        }
    }

    @Test
    fun computeAdaptiveBokehMaxSide_stepsDownUnderPressureAndUpWithHeadroom() {
        // 30 FPS budget is 33.33ms. >90% (~30.0ms) steps down; <62% (~20.67ms) steps up.
        val steppedDown1 = PortraitMaskMath.computeAdaptiveBokehMaxSide(
            avgFrameMs = 31.5f,
            targetFps = 30,
            currentMaxSide = PortraitMaskMath.BOKEH_SIDE_HIGH
        )
        assertEquals(PortraitMaskMath.BOKEH_SIDE_MEDIUM, steppedDown1)

        val steppedDown2 = PortraitMaskMath.computeAdaptiveBokehMaxSide(
            avgFrameMs = 32.0f,
            targetFps = 30,
            currentMaxSide = steppedDown1
        )
        assertEquals(PortraitMaskMath.BOKEH_SIDE_LOW, steppedDown2)

        // Cannot drop below LOW floor
        val floored = PortraitMaskMath.computeAdaptiveBokehMaxSide(
            avgFrameMs = 50.0f,
            targetFps = 30,
            currentMaxSide = steppedDown2
        )
        assertEquals(PortraitMaskMath.BOKEH_SIDE_LOW, floored)

        // Hysteresis deadband (~25ms at 30fps) keeps current side stable without oscillation
        val held = PortraitMaskMath.computeAdaptiveBokehMaxSide(
            avgFrameMs = 25.0f,
            targetFps = 30,
            currentMaxSide = PortraitMaskMath.BOKEH_SIDE_MEDIUM
        )
        assertEquals(PortraitMaskMath.BOKEH_SIDE_MEDIUM, held)

        // Clear headroom steps back up smoothly
        val steppedUp1 = PortraitMaskMath.computeAdaptiveBokehMaxSide(
            avgFrameMs = 15.0f,
            targetFps = 30,
            currentMaxSide = PortraitMaskMath.BOKEH_SIDE_LOW
        )
        assertEquals(PortraitMaskMath.BOKEH_SIDE_MEDIUM, steppedUp1)

        val steppedUp2 = PortraitMaskMath.computeAdaptiveBokehMaxSide(
            avgFrameMs = 14.0f,
            targetFps = 30,
            currentMaxSide = steppedUp1
        )
        assertEquals(PortraitMaskMath.BOKEH_SIDE_HIGH, steppedUp2)
    }

    @Test
    fun maskFreshnessConfidence_fadesSmoothlyAndRejectsMismatchOrHardStale() {
        val base = 10_000_000_000L
        // Fresh within soft window -> 1.0
        assertEquals(
            1f,
            PortraitMaskMath.maskFreshnessConfidence(base, base + 120_000_000L, "back:0", "back:0"),
            1e-4f
        )
        // Midpoint between 280ms and 700ms -> ~0.5
        val midConf = PortraitMaskMath.maskFreshnessConfidence(base, base + 490_000_000L, "back:0", "back:0")
        assertTrue("Expected smooth fade near midpoint, got $midConf", midConf in 0.40f..0.60f)

        // Monotonically decreasing across transition
        val earlyFade = PortraitMaskMath.maskFreshnessConfidence(base, base + 350_000_000L, "back:0", "back:0")
        val lateFade = PortraitMaskMath.maskFreshnessConfidence(base, base + 620_000_000L, "back:0", "back:0")
        assertTrue("Expected monotonic fade: early=$earlyFade mid=$midConf late=$lateFade", earlyFade > midConf && midConf > lateFade)

        // Past hard max -> 0
        assertEquals(
            0f,
            PortraitMaskMath.maskFreshnessConfidence(base, base + 750_000_000L, "back:0", "back:0"),
            1e-4f
        )
        // Lens mismatch -> 0 even when timestamp is identical
        assertEquals(
            0f,
            PortraitMaskMath.maskFreshnessConfidence(base, base, "back:0", "front:1"),
            1e-4f
        )
        // Wildly future mask -> 0
        assertEquals(
            0f,
            PortraitMaskMath.maskFreshnessConfidence(base + 200_000_000L, base, "back:0", "back:0"),
            1e-4f
        )
    }

    @Test
    fun stabilizeTemporallyAdaptive_dampsStaticJitterSnapsMotionAndBoostsGlobalPan() {
        val n = 256
        val prev = FloatArray(n) { 0.50f }
        val currJitter = FloatArray(n) { 0.53f }
        val outJitter = FloatArray(n)
        val jitterMotion = PortraitMaskMath.stabilizeTemporallyAdaptive(prev, currJitter, outJitter, n, true)
        assertTrue("Expected small global motion, got $jitterMotion", jitterMotion < 0.04f)
        assertTrue("Static jitter should be strongly damped: ${outJitter[10]}", outJitter[10] - prev[10] < 0.01f)

        // Fast localized subject motion on one edge snaps cleanly without ghost trails
        val currMove = prev.copyOf()
        currMove[100] = 0.95f
        val outMove = FloatArray(n)
        PortraitMaskMath.stabilizeTemporallyAdaptive(prev, currMove, outMove, n, true)
        assertTrue("Moving pixel should snap close to target: ${outMove[100]}", outMove[100] > 0.90f)

        // Whole-frame pan boosts responsiveness even for moderate per-pixel shifts
        val currPan = FloatArray(n) { 0.68f }
        val outPan = FloatArray(n)
        val panMotion = PortraitMaskMath.stabilizeTemporallyAdaptive(prev, currPan, outPan, n, true)
        assertTrue("Pan motion should exceed threshold: $panMotion", panMotion > 0.15f)
        assertTrue("Pan should track quickly: ${outPan[10]}", outPan[10] > 0.64f)
    }

    @Test
    fun stabilizeDepthField_smoothsStaticDepthAndTracksDistanceChange() {
        val n = 64
        val prev = FloatArray(n) { 0.40f }
        val currSmallNoise = FloatArray(n) { 0.43f }
        val outStatic = FloatArray(n)
        PortraitMaskMath.stabilizeDepthField(prev, currSmallNoise, outStatic, n, true, globalMotion = 0.01f)
        assertTrue("Static depth noise should be damped: ${outStatic[0]}", outStatic[0] - prev[0] < 0.015f)

        val currFarShift = FloatArray(n) { 0.95f }
        val outShift = FloatArray(n)
        PortraitMaskMath.stabilizeDepthField(prev, currFarShift, outShift, n, true, globalMotion = 0.25f)
        assertTrue("Global depth shift should respond swiftly: ${outShift[0]}", outShift[0] > 0.90f)
    }

    @Test
    fun fillTensorFromSemiPlanarYuv_matchesPlanarForNv12AndNv21AcrossRotationsAndMirror() {
        val w = 32
        val h = 24
        val ySize = w * h
        val uvW = w / 2
        val uvH = h / 2
        val uvSize = uvW * uvH

        val yBytes = ByteArray(ySize) { i -> ((i * 37) and 0xFF).toByte() }
        val uBytes = ByteArray(uvSize) { i -> ((60 + (i * 13) % 140)).toByte() }
        val vBytes = ByteArray(uvSize) { i -> ((40 + (i * 17) % 160)).toByte() }
        val nv12 = ByteArray(uvSize * 2)
        val nv21 = ByteArray(uvSize * 2)
        for (i in 0 until uvSize) {
            nv12[i * 2] = uBytes[i]
            nv12[i * 2 + 1] = vBytes[i]
            nv21[i * 2] = vBytes[i]
            nv21[i * 2 + 1] = uBytes[i]
        }

        val dst = 16
        val refTensor = FloatArray(dst * dst * 3)
        val refGuide = FloatArray(dst * dst)
        val spTensor = FloatArray(dst * dst * 3)
        val spGuide = FloatArray(dst * dst)

        for (rot in listOf(0, 90, 180, 270)) {
            for (mirror in listOf(false, true)) {
                val refSpec = PortraitMaskMath.fillTensorFromPackedYuv(
                    yBytes, uBytes, vBytes, w, h, rot, mirror, refTensor, refGuide, true, dst
                )
                val nv12Spec = PortraitMaskMath.fillTensorFromSemiPlanarYuv(
                    yBytes, nv12, isNv21 = false, w, h, rot, mirror, spTensor, spGuide, true, dst
                )
                assertEquals(refSpec, nv12Spec)
                assertArrayEquals("NV12 tensor mismatch rot=$rot mirror=$mirror", refTensor, spTensor, 1e-5f)
                assertArrayEquals("NV12 guide mismatch rot=$rot mirror=$mirror", refGuide, spGuide, 1e-5f)

                val nv21Spec = PortraitMaskMath.fillTensorFromSemiPlanarYuv(
                    yBytes, nv21, isNv21 = true, w, h, rot, mirror, spTensor, spGuide, true, dst
                )
                assertEquals(refSpec, nv21Spec)
                assertArrayEquals("NV21 tensor mismatch rot=$rot mirror=$mirror", refTensor, spTensor, 1e-5f)
                assertArrayEquals("NV21 guide mismatch rot=$rot mirror=$mirror", refGuide, spGuide, 1e-5f)
            }
        }
    }

    @Test
    fun guidedFilterWorkspace_matchesUnpooledAndDepthFieldIsZeroOnSubject() {
        val side = 32
        val n = side * side
        val guide = FloatArray(n) { i ->
            val x = i % side
            val y = i / side
            if (x in 10..21 && y in 6..25) 0.78f else 0.18f
        }
        val raw = FloatArray(n) { i ->
            val x = i % side
            val y = i / side
            if (x in 11..20 && y in 7..24) 0.96f else 0.04f
        }
        val ws = PortraitMaskMath.GuidedFilterWorkspace(n)

        val outUnpooled = FloatArray(n)
        val outPooled = FloatArray(n)
        PortraitMaskMath.guidedFilterRefine(guide, raw, outUnpooled, side, side, radius = 2, eps = 0.0038f)
        PortraitMaskMath.guidedFilterRefine(guide, raw, outPooled, side, side, radius = 2, eps = 0.0038f, workspace = ws)
        assertArrayEquals("Pooled guided filter must match unpooled bit-for-bit", outUnpooled, outPooled, 1e-6f)

        val depthUnpooled = FloatArray(n)
        val depthPooled = FloatArray(n)
        PortraitMaskMath.computeBackgroundDepthField(outPooled, depthUnpooled, side, side)
        PortraitMaskMath.computeBackgroundDepthField(outPooled, depthPooled, side, side, workspace = ws)
        assertArrayEquals("Pooled depth field must match unpooled", depthUnpooled, depthPooled, 1e-6f)

        // Foreground core must have zero depth (in-focus) and far corners must have higher depth (defocused)
        val centerIdx = 16 * side + 16
        val cornerIdx = 0
        assertEquals("Subject center depth must be 0", 0f, depthPooled[centerIdx], 1e-4f)
        assertTrue("Far background depth must exceed near edge", depthPooled[cornerIdx] > depthPooled[16 * side + 9])
    }

    @Test
    fun packMaskAndDepthToUprightLaBytes_packsAlphaAndDepthCorrectly() {
        val side = 16
        val n = side * side
        val spec = PortraitMaskMath.computeLetterbox(srcW = side, srcH = side, dstSize = side)
        val alpha = FloatArray(n) { 0.8f }
        val depth = FloatArray(n) { 0.25f }
        val la = ByteArray(n * 2)
        PortraitMaskMath.packMaskAndDepthToUprightLaBytes(alpha, depth, spec, la, outW = side, outH = side)
        for (i in 0 until n) {
            val lByte = la[i * 2].toInt() and 0xFF
            val aByte = la[i * 2 + 1].toInt() and 0xFF
            assertEquals(204, lByte)
            assertEquals(64, aByte)
        }
    }

    @Test
    fun customVideoPipelineShaders_enforceZeroFogOpticalBokehAndStrictGles100() {
        val candidates = listOf(
            File("app/src/main/java/com/example/camera/CustomVideoPipeline.kt"),
            File("src/main/java/com/example/camera/CustomVideoPipeline.kt")
        )
        val file = candidates.firstOrNull { it.exists() }
        assertTrue("CustomVideoPipeline.kt must exist for shader contract check", file != null)
        val src = file!!.readText()

        // Must NOT contain foggy cross-fade multiplied by bokeh level
        assertFalse(
            "Foggy mix(workRgb, bokehRgb, ... * uBokehLevel ...) must be gone",
            src.contains("mix(workRgb, bokehRgb, bgMask * uBokehLevel")
        )
        // Must contain linear-light prep, premultiplied disc gather, joint-bilateral edge snap, LA mask, confidence fade
        assertTrue(src.contains("BOKEH_PREP_FRAGMENT_SHADER"))
        assertTrue(src.contains("BOKEH_DISC_FRAGMENT_SHADER"))
        assertTrue(src.contains("refineMaskJointBilateral"))
        assertTrue(src.contains("uMaskConfidence"))
        assertTrue(src.contains("GL_LUMINANCE_ALPHA"))
        // Must NOT contain dynamic GLSL local array indexing (illegal in strict GLSL ES 1.00)
        assertFalse("Dynamic array indexing offs[ must not appear in shaders", src.contains("offs["))
        assertFalse("Dynamic array indexing taps[ must not appear in shaders", src.contains("taps["))
        // Must NOT leave stale dead uniform/shader references
        assertFalse(src.contains("bhTexelDirUniform"))
        assertFalse(src.contains("bvTexelDirUniform"))
        assertFalse(src.contains("bhBokehLevelUniform"))
        assertFalse(src.contains("BOKEH_PYRAMID_FRAGMENT_SHADER"))
        // Semi-planar fast path must stay enabled regardless of bokeh state
        assertFalse(src.contains("val useSemiPlanar = activeBokehLevel <= 0.05f"))
    }

    @Test
    fun bokehStrengthTierAndCap_scaleDownWorkloadAtLowerStrength() {
        assertEquals(PortraitMaskMath.BokehStrengthTier.LOW, PortraitMaskMath.computeBokehStrengthTier(0.15f))
        assertEquals(PortraitMaskMath.BokehStrengthTier.LOW, PortraitMaskMath.computeBokehStrengthTier(0.34f))
        assertEquals(PortraitMaskMath.BokehStrengthTier.MEDIUM, PortraitMaskMath.computeBokehStrengthTier(0.50f))
        assertEquals(PortraitMaskMath.BokehStrengthTier.MEDIUM, PortraitMaskMath.computeBokehStrengthTier(0.72f))
        assertEquals(PortraitMaskMath.BokehStrengthTier.HIGH, PortraitMaskMath.computeBokehStrengthTier(0.90f))

        // At full perf cap (640), lower blur strengths strictly reduce bokeh FBO resolution
        val lowCap = PortraitMaskMath.computeStrengthAwareBokehMaxSide(0.20f, 640)
        val medCap = PortraitMaskMath.computeStrengthAwareBokehMaxSide(0.55f, 640)
        val highCap = PortraitMaskMath.computeStrengthAwareBokehMaxSide(0.95f, 640)
        assertTrue("Expected lowCap <= 448, got $lowCap", lowCap <= 448)
        assertTrue("Expected medCap <= 544, got $medCap", medCap <= 544)
        assertTrue("Expected highCap <= 640, got $highCap", highCap <= 640)
        assertTrue("Expected lowCap < medCap < highCap ($lowCap, $medCap, $highCap)", lowCap < medCap && medCap < highCap)

        // Thermal/FPS perf cap must always be respected even at high slider strength
        val throttledHigh = PortraitMaskMath.computeStrengthAwareBokehMaxSide(0.95f, 400)
        assertEquals(400, throttledHigh)
    }

    @Test
    fun customVideoPipelineShaders_useAliasFreeSeparablePreBlurAndAdaptiveFeathering() {
        val candidates = listOf(
            File("app/src/main/java/com/example/camera/CustomVideoPipeline.kt"),
            File("src/main/java/com/example/camera/CustomVideoPipeline.kt")
        )
        val file = candidates.firstOrNull { it.exists() }
        assertTrue("CustomVideoPipeline.kt must exist for shader contract check", file != null)
        val src = file!!.readText()

        assertTrue(src.contains("BOKEH_SEP_BLUR_FRAGMENT_SHADER"))
        assertTrue(src.contains("uFarBokehTex"))
        assertTrue(src.contains("uSrcTexelSize"))
        assertTrue(src.contains("uPrepStrength"))
        assertTrue(src.contains("computeStrengthAwareBokehMaxSide"))
        assertTrue(src.contains("edgeLo = mix(0.16, 0.10, uBokehLevel)"))
        assertTrue(src.contains("edgeHi = mix(0.84, 0.89, uBokehLevel)"))
        assertTrue(src.contains("smoothstep(0.0001, 0.004, accumA)"))
        assertFalse(src.contains("DepthAnythingV2"))
    }
}
