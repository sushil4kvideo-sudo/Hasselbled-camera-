package com.example.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TopOffGyroMathTest {

    @Test
    fun pitchRotationChangesOnlyVerticalPan() {
        val result = TopOffGyroMath.panFromRotationVector(
            rotationVector = floatArrayOf(0.08f, 0f, 0f),
            basePanX = 0f,
            basePanY = 0f,
            horizontalFovDegrees = 65f,
            verticalFovDegrees = 40f,
            zoomRatio = 2f
        )

        assertEquals(0f, result.first, 0.000001f)
        assertTrue("Pitch/up-down rotation must change vertical crop", kotlin.math.abs(result.second) > 0.01f)
    }

    @Test
    fun yawRotationChangesOnlyHorizontalPan() {
        val result = TopOffGyroMath.panFromRotationVector(
            rotationVector = floatArrayOf(0f, 0.08f, 0f),
            basePanX = 0f,
            basePanY = 0f,
            horizontalFovDegrees = 65f,
            verticalFovDegrees = 40f,
            zoomRatio = 2f
        )

        assertTrue("Yaw/left-right rotation must change horizontal crop", kotlin.math.abs(result.first) > 0.01f)
        assertEquals(0f, result.second, 0.000001f)
    }

    @Test
    fun combinedPitchAndYawRemainIndependent() {
        val result = TopOffGyroMath.panFromRotationVector(
            rotationVector = floatArrayOf(0.08f, -0.06f, 0f),
            basePanX = 0f,
            basePanY = 0f,
            horizontalFovDegrees = 65f,
            verticalFovDegrees = 40f,
            zoomRatio = 2f
        )

        assertTrue(kotlin.math.abs(result.first) > 0.01f)
        assertTrue(kotlin.math.abs(result.second) > 0.01f)
    }

    @Test
    fun bothAxesPreserveTheRequestedManualAnchor() {
        val result = TopOffGyroMath.panFromRotationVector(
            rotationVector = floatArrayOf(0f, 0f, 0f),
            basePanX = 0.25f,
            basePanY = -0.4f,
            horizontalFovDegrees = 65f,
            verticalFovDegrees = 40f,
            zoomRatio = 2f
        )

        assertEquals(0.25f, result.first, 0.000001f)
        assertEquals(-0.4f, result.second, 0.000001f)
    }
}
