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

    @Test
    fun gyroPanFilterMathMapsAngleUsingFovAndCropZoom() {
        // At 1x zoom there is zero pan travel.
        assertEquals(0f, GyroPanFilterMath.normalizedPanForAngle(0.2f, 60f, 1f), 0.0001f)
        // At default 2.5x crop zoom, positive angle yields positive clamped pan; zero angle yields zero.
        assertEquals(0f, GyroPanFilterMath.normalizedPanForAngle(0f, 60f, POSITION_LOCK_CROP_ZOOM), 0.0001f)
        val panPos = GyroPanFilterMath.normalizedPanForAngle(0.15f, 60f, POSITION_LOCK_CROP_ZOOM)
        val panNeg = GyroPanFilterMath.normalizedPanForAngle(-0.15f, 60f, POSITION_LOCK_CROP_ZOOM)
        assertTrue(panPos > 0f && panPos <= 1f)
        assertEquals(-panPos, panNeg, 0.0001f)
    }

    @Test
    fun gyroPanFilterMathExtractsAxisAngleFromRotationMatrix() {
        val out = FloatArray(3)
        val identity = floatArrayOf(
            1f, 0f, 0f,
            0f, 1f, 0f,
            0f, 0f, 1f,
        )
        assertTrue(GyroPanFilterMath.rotationVectorFromMatrix(identity, out))
        assertEquals(0f, out[0], 0.0001f)
        assertEquals(0f, out[1], 0.0001f)
        assertEquals(0f, out[2], 0.0001f)

        // 90° rotation around Y axis
        val rotY90 = floatArrayOf(
            0f, 0f, 1f,
            0f, 1f, 0f,
            -1f, 0f, 0f,
        )
        assertTrue(GyroPanFilterMath.rotationVectorFromMatrix(rotY90, out))
        assertEquals(0f, out[0], 0.001f)
        assertEquals((Math.PI / 2.0).toFloat(), out[1], 0.001f)
        assertEquals(0f, out[2], 0.001f)
    }

    @Test
    fun computeJoystickStepMatchesDisplayDirectionAndCurve() {
        // Dead-zone suppresses micro jitter
        val dead = TopOffZoomMath.computeJoystickStep(0.02f, -0.02f, dtSeconds = 0.016f, speedMultiplier = 1f)
        assertEquals(0f, dead.first, 0.0001f)
        assertEquals(0f, dead.second, 0.0001f)

        // Thumb UP (negative Compose Y) must decrease panY so crop.top moves toward 0 (TOP of frame)
        val up = TopOffZoomMath.computeJoystickStep(0f, -0.8f, dtSeconds = 0.016f, speedMultiplier = 1f)
        assertEquals(0f, up.first, 0.0001f)
        assertTrue(up.second < 0f)
        val cropCenter = TopOffZoomMath.resolveCropRect(zoomRatio = 2f, panX = 0f, panY = 0f)
        val cropAfterUp = TopOffZoomMath.resolveCropRect(zoomRatio = 2f, panX = 0f, panY = up.second)
        assertTrue(cropAfterUp.top < cropCenter.top)

        // Thumb DOWN (positive Compose Y) must increase panY toward bottom of frame
        val down = TopOffZoomMath.computeJoystickStep(0f, 0.8f, dtSeconds = 0.016f, speedMultiplier = 1f)
        assertEquals(-up.second, down.second, 0.0001f)

        // Progressive curve: half deflection is much slower than half of full deflection for fine control
        val half = TopOffZoomMath.computeJoystickStep(0.5f, 0f, dtSeconds = 0.016f, speedMultiplier = 1f)
        val full = TopOffZoomMath.computeJoystickStep(1f, 0f, dtSeconds = 0.016f, speedMultiplier = 1f)
        assertTrue(half.first > 0f && half.first < full.first * 0.5f)
    }
}
