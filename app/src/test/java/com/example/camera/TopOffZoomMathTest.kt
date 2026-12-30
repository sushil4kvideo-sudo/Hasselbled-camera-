package com.example.camera

import org.junit.Assert.assertEquals
import org.junit.Test

class TopOffZoomMathTest {

    @Test
    fun centeredOneXCropHasNoOffset() {
        assertEquals(
            TopOffCropOffset(0f, 0f),
            TopOffZoomMath.samplingOffset(1f, 1f, -1f, 90)
        )
    }

    @Test
    fun twoXCropUsesHalfOfAvailableTravelForFullPan() {
        assertEquals(
            TopOffCropOffset(0.25f, -0.25f),
            TopOffZoomMath.samplingOffset(2f, 1f, -1f, 0)
        )
    }

    @Test
    fun displayPanIsRemappedToSensorAxes() {
        assertEquals(TopOffCropOffset(0.4f, -0.2f), TopOffZoomMath.sensorPan(0.2f, 0.4f, 90))
        assertEquals(TopOffCropOffset(-0.2f, -0.4f), TopOffZoomMath.sensorPan(0.2f, 0.4f, 180))
        assertEquals(TopOffCropOffset(-0.4f, 0.2f), TopOffZoomMath.sensorPan(0.2f, 0.4f, 270))
    }

    @Test
    fun verticalDisplayPanMapsToSensorOffsetForPortraitRearCamera() {
        // Rear sensors are normally mounted at 90 degrees. A pure up/down display
        // correction must survive that rotation as a horizontal sensor-buffer offset.
        assertEquals(
            TopOffCropOffset(0.25f, 0f),
            TopOffZoomMath.samplingOffset(2f, 0f, 1f, 90)
        )
        assertEquals(
            TopOffCropOffset(0f, 0.25f),
            TopOffZoomMath.samplingOffset(2f, 0f, 1f, 0)
        )
        assertEquals(
            TopOffCropOffset(-0.25f, 0f),
            TopOffZoomMath.samplingOffset(2f, 0f, 1f, 270)
        )
    }

    @Test
    fun invalidPanAndZoomAreBounded() {
        assertEquals(
            TopOffCropOffset(0f, 0f),
            TopOffZoomMath.samplingOffset(Float.NaN, Float.NaN, Float.POSITIVE_INFINITY, 0)
        )
        assertEquals(0.1f, TopOffZoomMath.combineZoomInverse(Float.NaN, 10f), 0.000001f)
        assertEquals(0.25f, TopOffZoomMath.combineZoomInverse(0.5f, 2f), 0.000001f)
    }
}
