package com.example.camera

import android.hardware.camera2.CaptureRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AeFpsRangeSelectorTest {

    @Test
    fun chooseBestVideoFpsRange_prefersExactFixed30OverVariableOr24() {
        val ranges = listOf(15 to 15, 15 to 30, 24 to 24, 24 to 30, 30 to 30, 30 to 60)
        assertEquals(30 to 30, AeFpsRangeSelector.chooseBestVideoFpsRange(ranges, 30))
    }

    @Test
    fun chooseBestVideoFpsRange_picksHighestLowerWithMatchingUpperWhenFixedMissing() {
        val ranges = listOf(15 to 30, 24 to 24, 20 to 30, 24 to 30)
        assertEquals(24 to 30, AeFpsRangeSelector.chooseBestVideoFpsRange(ranges, 30))
    }

    @Test
    fun chooseBestVideoFpsRange_neverFallsBackTo24WhenHigherRangeSupports30() {
        val ranges = listOf(24 to 24, 15 to 60, 30 to 60)
        assertEquals(30 to 60, AeFpsRangeSelector.chooseBestVideoFpsRange(ranges, 30))
    }

    @Test
    fun chooseBestVideoFpsRange_fallsBackHonestlyWhenHardwareCapsBelowTarget() {
        val ranges = listOf(15 to 15, 15 to 24, 24 to 24)
        assertEquals(24 to 24, AeFpsRangeSelector.chooseBestVideoFpsRange(ranges, 30))
    }

    @Test
    fun chooseBestVideoFpsRange_selects60FixedAndHandlesEmptyOrInvalid() {
        val ranges = listOf(24 to 24, 30 to 30, 30 to 60, 60 to 60)
        assertEquals(60 to 60, AeFpsRangeSelector.chooseBestVideoFpsRange(ranges, 60))
        assertNull(AeFpsRangeSelector.chooseBestVideoFpsRange(emptyList(), 30))
        assertNull(AeFpsRangeSelector.chooseBestVideoFpsRange(listOf(30 to 15, 0 to 0), 30))
    }

    @Test
    fun videoNrAndEdgeModeSelection_prefersNaturalHardwareFastModes() {
        assertEquals(
            CaptureRequest.NOISE_REDUCTION_MODE_FAST,
            AeFpsRangeSelector.chooseBestVideoNoiseReductionMode(
                intArrayOf(
                    CaptureRequest.NOISE_REDUCTION_MODE_OFF,
                    CaptureRequest.NOISE_REDUCTION_MODE_FAST,
                    CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY,
                    CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL
                )
            )
        )
        assertEquals(
            CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY,
            AeFpsRangeSelector.chooseBestVideoNoiseReductionMode(
                intArrayOf(
                    CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL,
                    CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
                )
            )
        )
        assertEquals(
            CaptureRequest.EDGE_MODE_OFF,
            AeFpsRangeSelector.chooseBestVideoEdgeMode(
                intArrayOf(
                    CaptureRequest.EDGE_MODE_FAST,
                    CaptureRequest.EDGE_MODE_HIGH_QUALITY,
                    CaptureRequest.EDGE_MODE_OFF
                )
            )
        )
        assertEquals(
            CaptureRequest.EDGE_MODE_OFF,
            AeFpsRangeSelector.chooseBestVideoEdgeMode(
                intArrayOf(
                    CaptureRequest.EDGE_MODE_OFF,
                    CaptureRequest.EDGE_MODE_HIGH_QUALITY
                )
            )
        )
        assertEquals(
            CaptureRequest.EDGE_MODE_FAST,
            AeFpsRangeSelector.chooseBestVideoEdgeMode(
                intArrayOf(
                    CaptureRequest.EDGE_MODE_HIGH_QUALITY,
                    CaptureRequest.EDGE_MODE_FAST
                )
            )
        )
        assertNull(AeFpsRangeSelector.chooseBestVideoNoiseReductionMode(null))
        assertNull(AeFpsRangeSelector.chooseBestVideoEdgeMode(intArrayOf()))
    }

    @Test
    fun video4kNrSelection_prefersHighQualityAt30FpsAndFastAt1080pOr60Fps() {
        val modes = intArrayOf(
            CaptureRequest.NOISE_REDUCTION_MODE_OFF,
            CaptureRequest.NOISE_REDUCTION_MODE_FAST,
            CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY,
            CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL
        )
        assertEquals(
            CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY,
            AeFpsRangeSelector.chooseBestVideoNoiseReductionMode(modes, targetFps = 30, isHighRes = true)
        )
        assertEquals(
            CaptureRequest.NOISE_REDUCTION_MODE_FAST,
            AeFpsRangeSelector.chooseBestVideoNoiseReductionMode(modes, targetFps = 60, isHighRes = true)
        )
        assertEquals(
            CaptureRequest.NOISE_REDUCTION_MODE_FAST,
            AeFpsRangeSelector.chooseBestVideoNoiseReductionMode(modes, targetFps = 30, isHighRes = false)
        )
    }

    @Test
    fun videoColorTonemapAndShadingHelpers_lockConsistentModes() {
        assertEquals(
            CaptureRequest.COLOR_CORRECTION_MODE_HIGH_QUALITY,
            AeFpsRangeSelector.chooseBestVideoColorCorrectionMode(
                intArrayOf(CaptureRequest.COLOR_CORRECTION_MODE_FAST, CaptureRequest.COLOR_CORRECTION_MODE_HIGH_QUALITY),
                targetFps = 30
            )
        )
        assertEquals(
            CaptureRequest.COLOR_CORRECTION_MODE_FAST,
            AeFpsRangeSelector.chooseBestVideoColorCorrectionMode(
                intArrayOf(CaptureRequest.COLOR_CORRECTION_MODE_FAST, CaptureRequest.COLOR_CORRECTION_MODE_HIGH_QUALITY),
                targetFps = 60
            )
        )
        assertEquals(
            CaptureRequest.TONEMAP_MODE_HIGH_QUALITY,
            AeFpsRangeSelector.chooseBestVideoTonemapMode(
                intArrayOf(CaptureRequest.TONEMAP_MODE_FAST, CaptureRequest.TONEMAP_MODE_HIGH_QUALITY),
                targetFps = 30
            )
        )
        assertEquals(
            CaptureRequest.TONEMAP_MODE_FAST,
            AeFpsRangeSelector.chooseBestVideoTonemapMode(
                intArrayOf(CaptureRequest.TONEMAP_MODE_FAST, CaptureRequest.TONEMAP_MODE_HIGH_QUALITY),
                targetFps = 60
            )
        )
        assertEquals(
            CaptureRequest.SHADING_MODE_HIGH_QUALITY,
            AeFpsRangeSelector.chooseBestVideoShadingMode(
                intArrayOf(CaptureRequest.SHADING_MODE_FAST, CaptureRequest.SHADING_MODE_HIGH_QUALITY),
                targetFps = 30
            )
        )
        assertEquals(
            CaptureRequest.SHADING_MODE_FAST,
            AeFpsRangeSelector.chooseBestVideoShadingMode(
                intArrayOf(CaptureRequest.SHADING_MODE_FAST, CaptureRequest.SHADING_MODE_HIGH_QUALITY),
                targetFps = 60
            )
        )
        assertNull(AeFpsRangeSelector.chooseBestVideoColorCorrectionMode(null))
        assertNull(AeFpsRangeSelector.chooseBestVideoTonemapMode(intArrayOf()))
        assertNull(AeFpsRangeSelector.chooseBestVideoShadingMode(null))
    }
}
