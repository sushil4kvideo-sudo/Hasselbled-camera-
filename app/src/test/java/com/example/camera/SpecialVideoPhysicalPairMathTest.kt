package com.example.camera

import com.example.data.VideoFrameRate
import com.example.data.VideoResolution
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpecialVideoPhysicalPairMathTest {

    @Test
    fun acceptsMainOnlyWithinOneXCalibrationTolerance() {
        assertTrue(SpecialVideoPhysicalPairMath.isOneXMain(1.0f))
        assertTrue(SpecialVideoPhysicalPairMath.isOneXMain(0.9f))
        assertTrue(SpecialVideoPhysicalPairMath.isOneXMain(1.1f))
        assertFalse(SpecialVideoPhysicalPairMath.isOneXMain(0.7f))
        assertFalse(SpecialVideoPhysicalPairMath.isOneXMain(Float.NaN))
    }

    @Test
    fun acceptsOnlyMeaningfullyWiderUltraWidePhysicalSensors() {
        assertTrue(SpecialVideoPhysicalPairMath.isUltraWideCandidate(1.0f, 0.5f))
        assertTrue(SpecialVideoPhysicalPairMath.isUltraWideCandidate(1.0f, 0.85f))
        assertFalse(SpecialVideoPhysicalPairMath.isUltraWideCandidate(1.0f, 0.9f))
        assertFalse(SpecialVideoPhysicalPairMath.isUltraWideCandidate(1.0f, 0.1f))
        assertFalse(SpecialVideoPhysicalPairMath.isUltraWideCandidate(0.7f, 0.5f))
    }

    @Test
    fun selectsWidestVerifiedUltraWideCandidate() {
        assertEquals(
            0.5f,
            SpecialVideoPhysicalPairMath.selectWidestUltraWideRatio(
                1.0f,
                listOf(1.0f, 0.7f, 0.5f, 2.0f, Float.NaN)
            ) ?: -1f,
            0.0001f
        )
    }

    @Test
    fun companionPrefersRequestedResolutionWhenAvailable() {
        val requested4k = videoConfig(VideoResolution.RES_4K, 3840, 2160, listOf(VideoFrameRate.FPS_30))
        val fallback1080 = videoConfig(VideoResolution.RES_1080P, 1920, 1080, listOf(VideoFrameRate.FPS_30))
        assertEquals(
            requested4k,
            SpecialVideoPhysicalPairMath.selectCompanionVideoConfig(
                listOf(fallback1080, requested4k),
                VideoResolution.RES_4K,
                30
            )
        )
    }

    @Test
    fun companionFallsBackToHighestVerifiedYuvInputAtTheSameFps() {
        val unsupported4k = videoConfig(VideoResolution.RES_4K, 3840, 2160, listOf(VideoFrameRate.FPS_24))
        val low1080 = videoConfig(VideoResolution.RES_1080P, 1280, 720, listOf(VideoFrameRate.FPS_30))
        val high1080 = videoConfig(VideoResolution.RES_1080P, 1920, 1080, listOf(VideoFrameRate.FPS_30))
        val selected = SpecialVideoPhysicalPairMath.selectCompanionVideoConfig(
            listOf(unsupported4k, low1080, high1080),
            VideoResolution.RES_4K,
            30
        )
        assertEquals(high1080, selected)
    }

    private fun videoConfig(
        resolution: VideoResolution,
        width: Int,
        height: Int,
        fps: List<VideoFrameRate>
    ) = SupportedVideoConfig(
        resolution = resolution,
        width = width,
        height = height,
        supportedFps = fps,
        maxBitrateBps = 20_000_000,
        minFrameDurationNs = 33_333_333L,
        verifiedYuvStream = true
    )

    @Test
    fun rejectsPairWhenNoSafeUltraWideCandidateExists() {
        assertNull(
            SpecialVideoPhysicalPairMath.selectWidestUltraWideRatio(
                1.0f,
                listOf(0.9f, 1.5f, Float.POSITIVE_INFINITY)
            )
        )
    }
}
