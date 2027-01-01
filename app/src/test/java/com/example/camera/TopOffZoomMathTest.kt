package com.example.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TopOffZoomMathTest {

    @Test
    fun resolveCropRectCentersAtZeroPan() {
        val rect = TopOffZoomMath.resolveCropRect(zoomRatio = 2f, panX = 0f, panY = 0f)
        assertEquals(0.25f, rect.left, 0.001f)
        assertEquals(0.75f, rect.right, 0.001f)
        assertEquals(0.25f, rect.top, 0.001f)
        assertEquals(0.75f, rect.bottom, 0.001f)
    }

    @Test
    fun resolveCropRectReachesEdgesAtExtremePan() {
        val leftEdge = TopOffZoomMath.resolveCropRect(zoomRatio = 2f, panX = -1f, panY = -1f)
        assertEquals(0f, leftEdge.left, 0.001f)
        assertEquals(0.5f, leftEdge.right, 0.001f)
        assertEquals(0f, leftEdge.top, 0.001f)
        assertEquals(0.5f, leftEdge.bottom, 0.001f)

        val rightEdge = TopOffZoomMath.resolveCropRect(zoomRatio = 4f, panX = 1f, panY = 1f)
        assertEquals(0.75f, rightEdge.left, 0.001f)
        assertEquals(1f, rightEdge.right, 0.001f)
        assertEquals(0.75f, rightEdge.top, 0.001f)
        assertEquals(1f, rightEdge.bottom, 0.001f)
    }

    @Test
    fun resolveRollParamsPreventsBlackCorners() {
        val zero = TopOffZoomMath.resolveRollParams(0f, aspect = 16f / 9f)
        assertEquals(1f, zero.coverScale, 0.001f)
        assertEquals(0f, zero.sinAngle, 0.001f)

        val rotated = TopOffZoomMath.resolveRollParams(45f, aspect = 16f / 9f)
        assertTrue(rotated.coverScale > 1.2f)
    }

    @Test
    fun samplePresetFrameInterpolatesAndCompletes() {
        val preset = TopOffPanPreset.builtInPresets().first { it.id == TopOffPanPreset.BUILTIN_LEFT_RIGHT_ID }
        val mid = TopOffZoomMath.samplePresetFrame(preset, elapsedMs = preset.segmentDurationMs / 2L, loop = false)
        assertFalse(mid.completed)
        assertEquals(0f, mid.panX, 0.01f)

        val end = TopOffZoomMath.samplePresetFrame(preset, elapsedMs = preset.segmentDurationMs, loop = false)
        assertTrue(end.completed)
        assertEquals(0.85f, end.panX, 0.001f)
    }

    @Test
    fun stepJoystickPanClampsToNormalizedBounds() {
        val (nx, ny) = TopOffZoomMath.stepJoystickPan(
            currentPanX = 0.9f,
            currentPanY = -0.9f,
            stickX = 1f,
            stickY = -1f,
            dtSeconds = 0.2f,
            speed = 2f,
        )
        assertEquals(1f, nx, 0.001f)
        assertEquals(-1f, ny, 0.001f)
    }

    @Test
    fun builtInPresetsIncludeGyroAndInceptionRoll() {
        val presets = TopOffPanPreset.builtInPresets()
        assertTrue(presets.any { it.gyroMode == GyroPanMode.POSITION_LOCK })
        assertTrue(presets.any { it.id == TopOffPanPreset.BUILTIN_INCEPTION_ROLL_ID })
        assertEquals(9, presets.size)
    }
}
