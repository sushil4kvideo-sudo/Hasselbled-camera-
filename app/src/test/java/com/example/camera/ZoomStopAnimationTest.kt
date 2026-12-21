package com.example.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ZoomStopAnimationTest {
    @Test
    fun interpolationPreservesEndpoints() {
        assertEquals(0.6f, interpolateZoomRatio(0.6f, 1.0f, 0f), 0.0001f)
        assertEquals(1.0f, interpolateZoomRatio(0.6f, 1.0f, 1f), 0.0001f)
    }

    @Test
    fun midpointIsLogarithmicRatherThanLinear() {
        val midpoint = interpolateZoomRatio(0.6f, 1.0f, 0.5f)
        assertEquals(kotlin.math.sqrt(0.6f), midpoint, 0.0001f)
        assertTrue(midpoint < 0.8f)
    }

    @Test
    fun progressIsClamped() {
        assertEquals(0.6f, interpolateZoomRatio(0.6f, 1.0f, -1f), 0.0001f)
        assertEquals(1.0f, interpolateZoomRatio(0.6f, 1.0f, 2f), 0.0001f)
    }

    @Test
    fun durationIs300Millis() {
        assertEquals(300, ZoomStopAnimationDurationMillis)
    }
    @Test
    fun lensHandoffKeepsFieldOfViewWhenMovingFromTeleToMain() {
        assertEquals(2.0f, lensHandoffStartZoom(2.0f, 1.0f), 0.0001f)
    }

    @Test
    fun lensHandoffKeepsFieldOfViewWhenMovingFromMainToUltraWide() {
        assertEquals(1.6666667f, lensHandoffStartZoom(1.0f, 0.6f), 0.0001f)
    }

    @Test
    fun lensHandoffClampsToTargetSensorZoomRange() {
        assertEquals(4.0f, lensHandoffStartZoom(10.0f, 0.6f, maxLocalZoom = 4.0f), 0.0001f)
    }

}
