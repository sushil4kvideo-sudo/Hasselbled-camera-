package com.example.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ZoomSwipeMathTest {
    @Test
    fun leftSwipeZoomsInAndRightSwipeZoomsOut() {
        val zoomIn = zoomAfterHorizontalSwipe(1f, -45f, 180f, 0.6f, 10f)
        val zoomOut = zoomAfterHorizontalSwipe(1f, 45f, 180f, 0.6f, 10f)
        assertTrue(zoomIn > 1f)
        assertTrue(zoomOut < 1f)
    }

    @Test
    fun oneDoublingDistanceExactlyDoublesOrHalvesZoom() {
        assertEquals(2f, zoomAfterHorizontalSwipe(1f, -180f, 180f, 0.4f, 10f), 0.0001f)
        assertEquals(0.5f, zoomAfterHorizontalSwipe(1f, 180f, 180f, 0.4f, 10f), 0.0001f)
    }

    @Test
    fun dragResultIsClampedToCameraRange() {
        assertEquals(10f, zoomAfterHorizontalSwipe(1f, -10000f, 180f, 0.6f, 10f), 0.0001f)
        assertEquals(0.6f, zoomAfterHorizontalSwipe(1f, 10000f, 180f, 0.6f, 10f), 0.0001f)
    }
}
