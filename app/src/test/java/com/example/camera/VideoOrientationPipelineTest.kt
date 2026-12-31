package com.example.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies the complete orientation export contract for portrait-locked UI recording:
 * - Physical OrientationEventListener sensor angles map accurately to Display.rotation degrees
 *   with hysteresis preventing flicker around 45° diagonals.
 * - Rear and front cameras export portrait MP4s when held vertically and landscape MP4s when
 *   held horizontally, at both 1080p and 4K, without double 90°/270° rotation.
 * - Preview transform stays aligned with the portrait-locked UI while encoder mirror axes
 *   follow the frozen recording MP4 orientation hint.
 */
class VideoOrientationPipelineTest {

    @Test
    fun sensorAngleMapsToDisplayRotationWithHysteresis() {
        // Unknown / flat device keeps previous valid orientation
        assertEquals(0, DeviceOrientationMath.sensorAngleToDisplayRotationDegrees(-1, 0))
        assertEquals(90, DeviceOrientationMath.sensorAngleToDisplayRotationDegrees(-1, 90))
        assertEquals(270, DeviceOrientationMath.sensorAngleToDisplayRotationDegrees(-1, 270))

        // Cardinal positions from portrait (0)
        assertEquals(0, DeviceOrientationMath.sensorAngleToDisplayRotationDegrees(0, 0))
        assertEquals(0, DeviceOrientationMath.sensorAngleToDisplayRotationDegrees(358, 0))
        // Right edge on top (rotated 90° CCW, natural landscape-left) -> sensor 270° -> Display.ROTATION_90
        assertEquals(90, DeviceOrientationMath.sensorAngleToDisplayRotationDegrees(270, 0))
        // Left edge on top (rotated 90° CW, landscape-right) -> sensor 90° -> Display.ROTATION_270
        assertEquals(270, DeviceOrientationMath.sensorAngleToDisplayRotationDegrees(90, 0))
        // Upside-down portrait -> sensor 180° -> Display.ROTATION_180
        assertEquals(180, DeviceOrientationMath.sensorAngleToDisplayRotationDegrees(180, 0))

        // Hysteresis holds portrait at 55° (past 45° diagonal but within 15° deadband)
        assertEquals(0, DeviceOrientationMath.sensorAngleToDisplayRotationDegrees(55, 0, hysteresisDeg = 15))
        // Tilting past 60° transitions cleanly to landscape-right (270)
        assertEquals(270, DeviceOrientationMath.sensorAngleToDisplayRotationDegrees(65, 0, hysteresisDeg = 15))
        // And returning near the boundary holds landscape-right until past 30°
        assertEquals(270, DeviceOrientationMath.sensorAngleToDisplayRotationDegrees(35, 270, hysteresisDeg = 15))
        assertEquals(0, DeviceOrientationMath.sensorAngleToDisplayRotationDegrees(25, 270, hysteresisDeg = 15))
    }

    @Test
    fun gyroCaptureRotationMatchesCameraProRawSensorBuckets() {
        assertEquals(0, DeviceOrientationMath.sensorAngleToCaptureRotationDegrees(0, 0))
        assertEquals(90, DeviceOrientationMath.sensorAngleToCaptureRotationDegrees(90, 0))
        assertEquals(180, DeviceOrientationMath.sensorAngleToCaptureRotationDegrees(180, 0))
        assertEquals(270, DeviceOrientationMath.sensorAngleToCaptureRotationDegrees(270, 0))
        assertEquals(90, DeviceOrientationMath.sensorAngleToCaptureRotationDegrees(95, 90))
        assertEquals(90, DeviceOrientationMath.sensorAngleToCaptureRotationDegrees(-1, 90))
        // The WindowManager fallback is intentionally inverse to capture-frame orientation.
        assertEquals(270, DeviceOrientationMath.displayRotationToCaptureRotationDegrees(90))
        assertEquals(90, DeviceOrientationMath.displayRotationToCaptureRotationDegrees(270))
    }

    @Test
    fun portraitAndLandscapeExportsProduceCorrectMetadataAndDecoupledPreviewTransforms() {
        data class Case(
            val label: String,
            val sensorOrient: Int,
            val isFront: Boolean,
            val sensorAngleDeg: Int,
            val expectedDisplayRot: Int,
            val expectedHint: Int,
            val expectLandscapePlayback: Boolean
        )

        val cases = listOf(
            Case("Rear portrait", 90, false, 0, 0, 90, false),
            Case("Rear landscape-left", 90, false, 270, 90, 0, true),
            Case("Rear landscape-right", 90, false, 90, 270, 180, true),
            Case("Rear upside-down portrait", 90, false, 180, 180, 270, false),
            Case("Front portrait", 270, true, 0, 0, 270, false),
            Case("Front landscape-left", 270, true, 270, 90, 0, true),
            Case("Front landscape-right", 270, true, 90, 270, 180, true),
            Case("Front upside-down portrait", 270, true, 180, 180, 90, false)
        )
        val resolutions = listOf(1920 to 1080, 3840 to 2160)

        for ((w, h) in resolutions) {
            for (c in cases) {
                val physicalDisplayRot = DeviceOrientationMath.sensorAngleToDisplayRotationDegrees(
                    sensorAngleDeg = c.sensorAngleDeg,
                    previousDisplayRotDeg = 0
                )
                assertEquals("${c.label}: displayRot", c.expectedDisplayRot, physicalDisplayRot)

                val encHint = PreviewTransformMath.computeOrientationHint(
                    sensorOrientation = c.sensorOrient,
                    displayRotationDegrees = physicalDisplayRot,
                    isFront = c.isFront
                )
                assertEquals("${c.label}: orientationHint", c.expectedHint, encHint)

                // Encoded buffer stays native landscape (w > h); MP4 orientationHint rotates once at playback
                val playbackW = if (encHint == 90 || encHint == 270) h else w
                val playbackH = if (encHint == 90 || encHint == 270) w else h
                assertEquals(
                    "${c.label} ${w}x${h}: playback aspect",
                    c.expectLandscapePlayback,
                    playbackW > playbackH
                )

                // Portrait-locked UI keeps preview transform at displayRot=0 (90 rear / 270 front)
                val lockedPreviewRot = PreviewTransformMath.computeOrientationHint(
                    sensorOrientation = c.sensorOrient,
                    displayRotationDegrees = 0,
                    isFront = c.isFront
                )

                // Test mirrorSelfie = true and false
                for (mirror in listOf(false, true)) {
                    val shared = YuvAspectCropCalculator.computeSharedFrameTransforms(
                        inputWidth = w,
                        inputHeight = h,
                        encoderWidth = w,
                        encoderHeight = h,
                        previewWidth = 1080,
                        previewHeight = 1920,
                        previewRotationDegrees = lockedPreviewRot,
                        isFrontCamera = c.isFront,
                        mirrorPreview = mirror,
                        encoderOrientationHintDegrees = encHint
                    )
                    // Encoder NEVER double-rotates pixels
                    assertEquals("${c.label}: encoder rotation must stay 0", 0, shared.encoder.rotationDegrees)
                    // Preview stays upright on portrait-locked UI
                    assertEquals("${c.label}: preview rotation stays locked", lockedPreviewRot, shared.preview.rotationDegrees)
                    assertEquals("${c.label}: mask rotation matches preview", lockedPreviewRot, shared.maskRotationDegrees)
                    assertFalse("${c.label}: AI mask remains unmirrored", shared.maskMirrorHorizontal)

                    if (c.isFront && mirror) {
                        val expectedAxes = PreviewTransformMath.encoderMirrorAxesForDisplayHorizontal(encHint)
                        assertEquals("${c.label}: encoder mirrorX follows MP4 hint", expectedAxes.first, shared.encoder.mirrorHorizontal)
                        assertEquals("${c.label}: encoder mirrorY follows MP4 hint", expectedAxes.second, shared.encoder.mirrorVertical)
                    } else {
                        assertFalse("${c.label}: no unexpected mirrorX", shared.encoder.mirrorHorizontal)
                        assertFalse("${c.label}: no unexpected mirrorY", shared.encoder.mirrorVertical)
                    }
                    // No stretching/zero scale
                    assertTrue(shared.encoder.cropScaleX > 0f && shared.encoder.cropScaleX <= 1f)
                    assertTrue(shared.encoder.cropScaleY > 0f && shared.encoder.cropScaleY <= 1f)
                    assertEquals(1f, shared.encoder.cropScaleX, 1e-4f)
                    assertEquals(1f, shared.encoder.cropScaleY, 1e-4f)
                }
            }
        }
    }
}
