package com.example.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PortraitVideoRecoveryAndSyncTest {

    private fun readSource(relPath: String): String {
        val f = File(relPath)
        val alt = File("app/$relPath")
        val target = when {
            f.exists() -> f
            alt.exists() -> alt
            else -> throw AssertionError("Source file not found: $relPath")
        }
        return target.readText()
    }

    @Test
    fun computeAdaptiveMaskAgeBoundsNs_preservesFastDefaultsScalesForSlowCpuAndCapsCeiling() {
        val (fastSoft, fastHard) = PortraitMaskMath.computeAdaptiveMaskAgeBoundsNs(18f)
        assertEquals(PortraitMaskMath.DEFAULT_MAX_MASK_AGE_NS, fastSoft)
        assertEquals(PortraitMaskMath.HARD_MAX_MASK_AGE_NS, fastHard)

        val (zeroSoft, zeroHard) = PortraitMaskMath.computeAdaptiveMaskAgeBoundsNs(Float.NaN)
        assertEquals(PortraitMaskMath.DEFAULT_MAX_MASK_AGE_NS, zeroSoft)
        assertEquals(PortraitMaskMath.HARD_MAX_MASK_AGE_NS, zeroHard)

        // Slow CPU fallback (~550ms/frame) must not permanently reject every newly completed mask.
        val (cpuSoft, cpuHard) = PortraitMaskMath.computeAdaptiveMaskAgeBoundsNs(550f)
        assertTrue("Expected soft bound >= 800ms for 550ms CPU inference, got $cpuSoft", cpuSoft >= 800_000_000L)
        assertTrue("Expected hard bound > 1300ms for 550ms CPU inference, got $cpuHard", cpuHard >= 1_300_000_000L)
        assertTrue("Hard bound must exceed soft bound", cpuHard > cpuSoft)

        // Truly stalled inference stays capped so a dead worker still fades blur out cleanly.
        val (capSoft, capHard) = PortraitMaskMath.computeAdaptiveMaskAgeBoundsNs(5_000f)
        assertEquals(PortraitMaskMath.MAX_ADAPTIVE_SOFT_AGE_NS, capSoft)
        assertEquals(PortraitMaskMath.MAX_ADAPTIVE_HARD_AGE_NS, capHard)
    }

    @Test
    fun maskFreshnessConfidence_withAdaptiveBoundsAcceptsLiveSlowMaskAndRejectsDeadOrMismatched() {
        val base = 50_000_000_000L
        val key = PortraitMaskMath.videoLensKey(cameraId = "0", physicalId = "2", isFrontCamera = false)
        val (softNs, hardNs) = PortraitMaskMath.computeAdaptiveMaskAgeBoundsNs(550f)

        // At 750ms behind frame clock, static 700ms cutoff would drop it to 0, while live adaptive keeps full confidence.
        val staticConf = PortraitMaskMath.maskFreshnessConfidence(base, base + 750_000_000L, key, key)
        val adaptiveConf = PortraitMaskMath.maskFreshnessConfidence(
            maskTimestampNs = base,
            frameTimestampNs = base + 750_000_000L,
            maskLensKey = key,
            expectedLensKey = key,
            softAgeNs = softNs,
            hardAgeNs = hardNs
        )
        assertEquals(0f, staticConf, 1e-4f)
        assertEquals(1f, adaptiveConf, 1e-4f)

        // Far beyond adaptive hard cap still drops cleanly to zero.
        val deadConf = PortraitMaskMath.maskFreshnessConfidence(
            maskTimestampNs = base,
            frameTimestampNs = base + hardNs + 50_000_000L,
            maskLensKey = key,
            expectedLensKey = key,
            softAgeNs = softNs,
            hardAgeNs = hardNs
        )
        assertEquals(0f, deadConf, 1e-4f)

        // Front/rear mismatch always returns zero regardless of adaptive window.
        val frontKey = PortraitMaskMath.videoLensKey(cameraId = "1", physicalId = null, isFrontCamera = true)
        assertEquals(
            0f,
            PortraitMaskMath.maskFreshnessConfidence(base, base, frontKey, key, softNs, hardNs),
            1e-4f
        )
    }

    @Test
    fun analyzeMaskOutput_detectsValidCollapsedNonFiniteOutOfRangeAndShortTensors() {
        val count = 256
        val valid = FloatArray(count) { i -> if (i in 80..175) 0.92f else 0.05f }
        val validStats = PortraitMaskMath.analyzeMaskOutput(valid, count)
        assertTrue(validStats.allFiniteInRange)
        assertFalse(validStats.isCollapsedConstant)
        assertTrue(validStats.fgRatio in 0.30f..0.45f)

        val collapsedOnes = FloatArray(count) { 1.0f }
        val collapsedStats = PortraitMaskMath.analyzeMaskOutput(collapsedOnes, count)
        assertTrue(collapsedStats.allFiniteInRange)
        assertTrue(collapsedStats.isCollapsedConstant)

        val withNan = valid.copyOf().also { it[0] = Float.NaN }
        assertFalse(PortraitMaskMath.analyzeMaskOutput(withNan, count).allFiniteInRange)

        val outOfRange = valid.copyOf().also { it[0] = 2.5f }
        assertFalse(PortraitMaskMath.analyzeMaskOutput(outOfRange, count).allFiniteInRange)

        assertFalse(PortraitMaskMath.analyzeMaskOutput(FloatArray(16), count).allFiniteInRange)
    }

    @Test
    fun videoLensKey_distinguishesFrontRearAndPhysicalSensorsConsistently() {
        val front = PortraitMaskMath.videoLensKey("1", null, isFrontCamera = true)
        val rearMain = PortraitMaskMath.videoLensKey("0", "2", isFrontCamera = false)
        val rearUltraWide = PortraitMaskMath.videoLensKey("0", "3", isFrontCamera = false)
        val rearDefault = PortraitMaskMath.videoLensKey("0", null, isFrontCamera = false)

        assertEquals("video_1__true", front)
        assertEquals("video_0_2_false", rearMain)
        assertNotEquals(front, rearMain)
        assertNotEquals(rearMain, rearUltraWide)
        assertNotEquals(rearMain, rearDefault)
    }

    @Test
    fun portraitVideoPipelineAndEngine_wireRecoveryGpuOptionsAndRotationSync() {
        val aiSrc = readSource("src/main/java/com/example/camera/PortraitAiEngine.kt")
        val pipelineSrc = readSource("src/main/java/com/example/camera/CustomVideoPipeline.kt")
        val engineSrc = readSource("src/main/java/com/example/camera/CameraEngine.kt")

        assertTrue(
            "PortraitAiEngine must configure explicit LiteRT GpuOptions with precision fallback",
            aiSrc.contains("CompiledModel.GpuOptions(") &&
                aiSrc.contains("FP16_WITH_FP32_ACCUM") &&
                aiSrc.contains("handleRealtimeSessionFailure(")
        )
        assertTrue(
            "PortraitAiEngine must clear pending frame flag when init fails to avoid spin-looping",
            aiSrc.contains("hasPendingRealtime = false") &&
                aiSrc.contains("realtimeGpuDisabled")
        )
        assertTrue(
            "CustomVideoPipeline must use canonical videoLensKey and latency-adaptive freshness bounds",
            pipelineSrc.contains("PortraitMaskMath.videoLensKey(") &&
                pipelineSrc.contains("PortraitMaskMath.computeAdaptiveMaskAgeBoundsNs(")
        )
        assertTrue(
            "CameraEngine must resolve recording orientation from YuvPreviewView first and keep temporal key aligned",
            engineSrc.contains("latestYuvPreviewView?.display?.rotation") &&
                engineSrc.contains("PortraitMaskMath.videoLensKey(") &&
                engineSrc.contains("updatePortraitEffects(liveState)")
        )
    }

    @Test
    fun portraitVideo_holdsMatchingLensMaskAndRemovesHeavyDepthFromVideoPath() {
        val aiSrc = readSource("src/main/java/com/example/camera/PortraitAiEngine.kt")
        val pipelineSrc = readSource("src/main/java/com/example/camera/CustomVideoPipeline.kt")
        val engineSrc = readSource("src/main/java/com/example/camera/CameraEngine.kt")

        assertFalse(
            "CustomVideoPipeline must have zero DepthAnythingV2 references",
            pipelineSrc.contains("DepthAnythingV2") || pipelineSrc.contains("depthAnythingV2Engine")
        )
        assertTrue(
            "Portrait Video must label and execute the exact shared PortraitAiEngine selfie_segmenter pipeline",
            pipelineSrc.contains("PortraitAiShared(\${PortraitAiEngine.MODEL_REALTIME_ASSET})") &&
                pipelineSrc.contains("aiEngine.submitPackedSemiPlanarYuvFrame(") &&
                pipelineSrc.contains("aiEngine.submitPackedYuvFrame(")
        )
        assertTrue(
            "Portrait Video must hold valid matching-lens masks at full confidence and reject mismatched/future/older masks",
            pipelineSrc.contains("val lensMatches = latestMask.lensKey == lensKey") &&
                pipelineSrc.contains("val futureTimestampJump = timestampDeltaNs < -80_000_000L") &&
                pipelineSrc.contains("val olderThanUploaded =") &&
                pipelineSrc.contains("currentMaskConfidence = 1.0f")
        )
        assertTrue(
            "Portrait Video preview/recording restarts on the same lens must preserve warm mask history",
            pipelineSrc.contains("it.resetTemporalStateIfLensChanged(previewLensKey)") &&
                pipelineSrc.contains("it.resetTemporalStateIfLensChanged(recordLensKey)") &&
                aiSrc.contains("fun resetTemporalStateIfLensChanged(")
        )
        assertTrue(
            "CameraEngine tap-to-focus and bindCamera must exclude Portrait Video from DepthAnythingV2Engine",
            engineSrc.contains("currentState.activeMoreSubMode != MoreSubMode.PORTRAIT_VIDEO") &&
                engineSrc.contains("if (state.activeMoreSubMode != MoreSubMode.PORTRAIT_VIDEO)")
        )
    }
}
