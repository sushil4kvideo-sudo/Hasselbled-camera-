package com.example.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.ln

class RotatingZoomDialMathTest {

    @Test
    fun referenceStopAngles_matchCurvedScreenshotAt2_5x() {
        val center = ln(2.5f)
        assertEquals(0f, RotatingZoomDialMath.angleDegForZoom(2.5f, center), 0.01f)
        assertEquals(-45.7f, RotatingZoomDialMath.angleDegForZoom(0.6f, center), 0.3f)
        assertEquals(-29.3f, RotatingZoomDialMath.angleDegForZoom(1.0f, center), 0.3f)
        assertEquals(-7.1f, RotatingZoomDialMath.angleDegForZoom(2.0f, center), 0.3f)
        assertEquals(22.2f, RotatingZoomDialMath.angleDegForZoom(5.0f, center), 0.3f)
        assertEquals(44.4f, RotatingZoomDialMath.angleDegForZoom(10.0f, center), 0.3f)
    }

    @Test
    fun dragLeft_increasesZoom_dragRight_decreasesZoom() {
        val tickRadius = 600f
        val leftDragDelta = RotatingZoomDialMath.logZoomDeltaFromArcDrag(dragDxPx = -40f, tickRadiusPx = tickRadius)
        val rightDragDelta = RotatingZoomDialMath.logZoomDeltaFromArcDrag(dragDxPx = 40f, tickRadiusPx = tickRadius)
        assertTrue("Dragging left must rotate higher zooms under the fixed center indicator", leftDragDelta > 0f)
        assertTrue("Dragging right must rotate lower zooms under the fixed center indicator", rightDragDelta < 0f)
    }

    @Test
    fun snapTarget_locksOntoNearbyMajorStop_andPreservesIntermediateZoom() {
        val stops = listOf(0.6f, 1.0f, 2.0f, 5.0f, 10.0f)
        val nearTwo = RotatingZoomDialMath.computeSnapTargetLog(ln(2.03f), stops, 0.6f, 10f)
        assertEquals(ln(2.0f), nearTwo, 0.001f)

        val midValue = RotatingZoomDialMath.computeSnapTargetLog(ln(2.5f), stops, 0.6f, 10f)
        assertEquals(ln(2.5f), midValue, 0.001f)
    }

    @Test
    fun formatters_matchScreenshotTypography() {
        assertEquals("2.5×", RotatingZoomDialMath.formatActiveZoom(2.5f))
        assertEquals("2×", RotatingZoomDialMath.formatActiveZoom(2.02f))
        assertEquals("0.6×", RotatingZoomDialMath.formatActiveZoom(0.6f))
        assertEquals("10×", RotatingZoomDialMath.formatActiveZoom(10.0f))
        assertEquals("0.6", RotatingZoomDialMath.formatStopLabel(0.6f))
        assertEquals("1", RotatingZoomDialMath.formatStopLabel(1.0f))
        assertEquals("5", RotatingZoomDialMath.formatStopLabel(5.0f))
    }
}
