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
            CaptureRequest.EDGE_MODE_FAST,
            AeFpsRangeSelector.chooseBestVideoEdgeMode(
                intArrayOf(
                    CaptureRequest.EDGE_MODE_FAST,
                    CaptureRequest.EDGE_MODE_HIGH_QUALITY,
                    CaptureRequest.EDGE_MODE_OFF
                )
            )
        )
        assertEquals(
            CaptureRequest.EDGE_MODE_HIGH_QUALITY,
            AeFpsRangeSelector.chooseBestVideoEdgeMode(
                intArrayOf(
                    CaptureRequest.EDGE_MODE_OFF,
                    CaptureRequest.EDGE_MODE_HIGH_QUALITY
                )
            )
        )
        assertNull(AeFpsRangeSelector.chooseBestVideoNoiseReductionMode(null))
        assertNull(AeFpsRangeSelector.chooseBestVideoEdgeMode(intArrayOf()))
    }
}
