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
    fun durationIs400Millis() {
        assertEquals(400, ZoomStopAnimationDurationMillis)
    }

    @Test
    fun easingCurveMatchesMonotonicEaseOutWithoutOvershoot() {
        assertEquals(0.22f, ZoomBezierX1, 0.0001f)
        assertEquals(0.0f, ZoomBezierY1, 0.0001f)
        assertEquals(0.0f, ZoomBezierX2, 0.0001f)
        assertEquals(1.0f, ZoomBezierY2, 0.0001f)

        assertEquals(0.0f, evaluateZoomBezier(0.0f), 0.0001f)
        assertEquals(1.0f, evaluateZoomBezier(1.0f), 0.0001f)

        var prev = 0.0f
        for (i in 1..100) {
            val t = i / 100f
            val v = evaluateZoomBezier(t)
            assertTrue("Curve must stay within [0, 1] at t=$t (got $v)", v in 0f..1f)
            assertTrue("Curve must be strictly monotonic at t=$t ($prev -> $v)", v >= prev)
            assertEquals(
                "evaluateZoomBezier must match Compose CubicBezierEasing at t=$t",
                ZoomStopAnimationEasing.transform(t),
                v,
                0.002f
            )
            prev = v
        }

        // Fast/normal start, steady mid, very slow smooth settle at the end.
        val startSlope = (evaluateZoomBezier(0.1f) - evaluateZoomBezier(0.0f)) / 0.1f
        val endSlope = (evaluateZoomBezier(1.0f) - evaluateZoomBezier(0.9f)) / 0.1f
        assertTrue("Start speed ($startSlope) must be much faster than ending settle ($endSlope)", startSlope > endSlope * 10f)
        assertTrue("Midpoint should already be well past 50% for smooth ease-out", evaluateZoomBezier(0.5f) > 0.8f)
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
