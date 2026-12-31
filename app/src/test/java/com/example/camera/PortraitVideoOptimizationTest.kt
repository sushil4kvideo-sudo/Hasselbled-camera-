package com.example.camera

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PortraitVideoOptimizationTest {

    private fun resolveSource(relPath: String): String {
        val f1 = File(relPath)
        val f2 = File("app/$relPath")
        val target = when {
            f1.exists() -> f1
            f2.exists() -> f2
            else -> throw AssertionError("Source file not found: $relPath")
        }
        return target.readText()
    }

    @Test
    fun extractAlphaFromLaBytes_matchesPackedLuminanceChannelExactly() {
        val side = 16
        val n = side * side
        val spec = PortraitMaskMath.computeLetterbox(side, side, side)
        val alpha = FloatArray(n) { i -> (i % 17) / 16f }
        val depth = FloatArray(n) { i -> ((i * 3) % 11) / 10f }

        val refAlphaBytes = ByteArray(n)
        val laBytes = ByteArray(n * 2)
        val fastAlphaBytes = ByteArray(n)

        PortraitMaskMath.packMaskToUprightBytes(alpha, spec, refAlphaBytes, side, side)
        PortraitMaskMath.packMaskAndDepthToUprightLaBytes(alpha, depth, spec, laBytes, side, side)
        PortraitMaskMath.extractAlphaFromLaBytes(laBytes, fastAlphaBytes, n)

        assertArrayEquals(
            "Extracted alpha from LA buffer must match direct packMaskToUprightBytes bit-for-bit",
            refAlphaBytes,
            fastAlphaBytes
        )
    }

    @Test
    fun refineHairAndEdgeMatte_preservesLowContrastEarAndShoulderTransitions() {
        val w = 8
        val h = 8
        val n = w * h
        // Subtle 0.065 luminance gradient (simulates ear/shoulder against indoor wall)
        val luma = FloatArray(n) { i -> if (i % w >= 4) 0.565f else 0.50f }
        val alpha = FloatArray(n) { 0.35f }
        val out = FloatArray(n)

        PortraitMaskMath.refineHairAndEdgeMatte(luma, alpha, out, w, h, hairWeight = null)
        val edgeIdx = 4 * w + 4
        val flatIdx = 4 * w + 1
        assertTrue(
            "Transition pixel on subtle luminance edge (${out[edgeIdx]}) should retain softer strand alpha than flat pixel (${out[flatIdx]})",
            out[edgeIdx] > out[flatIdx]
        )
    }

    @Test
    fun stabilizeTemporallyAdaptive_steadiesStaticJitterAndSnapsFastMotion() {
        val n = 256
        val prev = FloatArray(n) { 0.50f }
        val jitter = FloatArray(n) { 0.52f }
        val outJitter = FloatArray(n)
        PortraitMaskMath.stabilizeTemporallyAdaptive(prev, jitter, outJitter, n, hasPrevious = true)
        assertTrue("Static jitter should be damped tightly", outJitter[0] - prev[0] <= 0.005f)

        val fastMove = FloatArray(n) { 0.90f }
        val outMove = FloatArray(n)
        PortraitMaskMath.stabilizeTemporallyAdaptive(prev, fastMove, outMove, n, hasPrevious = true)
        assertTrue("Fast movement should snap swiftly", outMove[0] >= 0.87f)
    }

    @Test
    fun backCameraFallbackAndLensSyncContracts_areWiredCleanly() {
        val depthSrc = resolveSource("src/main/java/com/example/camera/DepthAnythingV2Engine.kt")
        val pipelineSrc = resolveSource("src/main/java/com/example/camera/CustomVideoPipeline.kt")
        val engineSrc = resolveSource("src/main/java/com/example/camera/CameraEngine.kt")

        assertTrue(
            "DepthAnythingV2Engine must check bundled asset upfront to avoid stalling fallback",
            depthSrc.contains("hasBundledModelAsset()") &&
                depthSrc.contains("if (isClosed.get() || isUnavailable) return")
        )
        assertTrue(
            "CustomVideoPipeline must expose updateActiveLens and sync lensKey on instant rear lens handoff",
            pipelineSrc.contains("fun updateActiveLens(") &&
                engineSrc.contains("yuvVideoPipeline.updateActiveLens(")
        )
        assertTrue(
            "CustomVideoPipeline joint bilateral refinement must use fast exp2() without dynamic arrays",
            pipelineSrc.contains("exp2(-dot(diff, diff)") &&
                !pipelineSrc.contains("offs[") &&
                !pipelineSrc.contains("taps[")
        )
    }

    @Test
    fun portraitVideo_isRestrictedTo1080pWithoutAlteringNormalVideo() {
        val vmSrc = resolveSource("src/main/java/com/example/ui/CameraViewModel.kt")
        val engineSrc = resolveSource("src/main/java/com/example/camera/CameraEngine.kt")
        val panelSrc = resolveSource("src/main/java/com/example/ui/components/FloatingPanels.kt")
        val screenSrc = resolveSource("src/main/java/com/example/ui/screens/CameraScreen.kt")

        assertTrue(vmSrc.contains("Portrait Video supports 1080p only"))
        assertTrue(vmSrc.contains("savedNormalVideoResolution"))
        assertTrue(engineSrc.contains("state?.activeMoreSubMode == MoreSubMode.PORTRAIT_VIDEO ->"))
        assertTrue(panelSrc.contains("isPortraitVideo: Boolean = false"))
        assertTrue(panelSrc.contains("listOf(VideoResolution.RES_1080P)"))
        assertTrue(screenSrc.contains("isPortraitVideo = state.activeMoreSubMode == MoreSubMode.PORTRAIT_VIDEO"))
        assertFalse(
            "Normal video must not hardcode 1080p unconditionally",
            panelSrc.contains("val availableRes = listOf(VideoResolution.RES_1080P)")
        )
    }
}
