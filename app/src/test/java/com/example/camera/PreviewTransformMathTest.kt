package com.example.camera

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pure JVM verification of [PreviewTransformMath] across all display rotations (0/90/180/270),
 * front/rear sensor orientations, and mirror preferences (default non-mirrored vs mirror enabled).
 * Verifies exact algebraic parity between the 2-pass BLIT shader, the 1-pass FUSED YUV shader,
 * and [PortraitMaskMath.fillTensorFromPackedYuv].
 */
class PreviewTransformMathTest {

    @Test
    fun computeOrientationHint_frontAndRear_standardSensors() {
        // Typical Android rear camera: sensorOrientation = 90
        assertEquals(90, PreviewTransformMath.computeOrientationHint(90, 0, isFront = false))
        assertEquals(0, PreviewTransformMath.computeOrientationHint(90, 90, isFront = false))
        assertEquals(270, PreviewTransformMath.computeOrientationHint(90, 180, isFront = false))
        assertEquals(180, PreviewTransformMath.computeOrientationHint(90, 270, isFront = false))

        // Typical Android front camera: sensorOrientation = 270
        assertEquals(270, PreviewTransformMath.computeOrientationHint(270, 0, isFront = true))
        assertEquals(0, PreviewTransformMath.computeOrientationHint(270, 90, isFront = true))
        assertEquals(90, PreviewTransformMath.computeOrientationHint(270, 180, isFront = true))
        assertEquals(180, PreviewTransformMath.computeOrientationHint(270, 270, isFront = true))
    }

    @Test
    fun computeOrientationHint_handlesNegativeAndOverflowAngles() {
        assertEquals(90, PreviewTransformMath.computeOrientationHint(90, 360, isFront = false))
        assertEquals(270, PreviewTransformMath.computeOrientationHint(-90, 0, isFront = false))
        assertEquals(0, PreviewTransformMath.computeOrientationHint(270, 450, isFront = true))
    }

    @Test
    fun blitAndFusedShaders_matchForAllRotationsAndMirrorStates() {
        val rotations = listOf(0, 90, 180, 270)
        val mirrorStates = listOf(false to false, false to true, true to false, true to true)
        val testPoints = listOf(
            0.0f to 1.0f, // top-left of screen
            1.0f to 1.0f, // top-right of screen
            0.0f to 0.0f, // bottom-left of screen
            1.0f to 0.0f, // bottom-right of screen
            0.25f to 0.8f,
            0.73f to 0.31f
        )

        for (rot in rotations) {
            for ((mirrorX, mirrorY) in mirrorStates) {
                for ((sx, sy) in testPoints) {
                    val (fboU, fboV) = PreviewTransformMath.mapScreenToFboUv(sx, sy, rot, mirrorX, mirrorY)
                    val (yuvU, yuvV) = PreviewTransformMath.mapYuvTexCoord(sx, 1f - sy, rot, mirrorX, mirrorY)
                    // FBO stores GL Y-up (fboV = 1 - yuvV), raw YUV texture stores row-0 at V=0
                    assertEquals("rot=$rot mirrorX=$mirrorX mirrorY=$mirrorY pt=($sx,$sy) U", yuvU, fboU, 1e-5f)
                    assertEquals("rot=$rot mirrorX=$mirrorX mirrorY=$mirrorY pt=($sx,$sy) V", 1f - yuvV, fboV, 1e-5f)
                }
            }
        }
    }

    @Test
    fun encodedFrontVideoMirrorsDisplayHorizontallyForEveryOrientation() {
        for (rotation in listOf(0, 90, 180, 270)) {
            val transforms = YuvAspectCropCalculator.computeSharedFrameTransforms(
                inputWidth = 1920,
                inputHeight = 1080,
                encoderWidth = 1920,
                encoderHeight = 1080,
                previewWidth = 1080,
                previewHeight = 1920,
                previewRotationDegrees = rotation,
                isFrontCamera = true,
                mirrorPreview = true
            )
            val expectedAxes = PreviewTransformMath.encoderMirrorAxesForDisplayHorizontal(rotation)
            assertEquals("rotation=$rotation encoder mirror X", expectedAxes.first, transforms.encoder.mirrorHorizontal)
            assertEquals("rotation=$rotation encoder mirror Y", expectedAxes.second, transforms.encoder.mirrorVertical)

            val rearTransforms = YuvAspectCropCalculator.computeSharedFrameTransforms(
                inputWidth = 1920,
                inputHeight = 1080,
                encoderWidth = 1920,
                encoderHeight = 1080,
                previewWidth = 1080,
                previewHeight = 1920,
                previewRotationDegrees = rotation,
                isFrontCamera = false,
                mirrorPreview = true
            )
            assertEquals("rotation=$rotation rear mirror X", false, rearTransforms.encoder.mirrorHorizontal)
            assertEquals("rotation=$rotation rear mirror Y", false, rearTransforms.encoder.mirrorVertical)
        }
    }

    @Test
    fun exifOrientation_preservesDisplayHorizontalMirrorAcrossQuarterTurns() {
        assertEquals(2, PreviewTransformMath.exifOrientationForDisplayTransform(0, true))
        assertEquals(5, PreviewTransformMath.exifOrientationForDisplayTransform(90, true))
        assertEquals(4, PreviewTransformMath.exifOrientationForDisplayTransform(180, true))
        assertEquals(7, PreviewTransformMath.exifOrientationForDisplayTransform(270, true))

        assertEquals(1, PreviewTransformMath.exifOrientationForDisplayTransform(0, false))
        assertEquals(6, PreviewTransformMath.exifOrientationForDisplayTransform(90, false))
        assertEquals(3, PreviewTransformMath.exifOrientationForDisplayTransform(180, false))
        assertEquals(8, PreviewTransformMath.exifOrientationForDisplayTransform(270, false))
    }

    @Test
    fun portraitFrontCamera_nonMirrored_mapsTopLeftAndBottomLeftCorrectly() {
        // Front camera (sensor 270) held upright portrait (display 0) -> orientationHint = 270
        val hint = PreviewTransformMath.computeOrientationHint(270, 0, isFront = true)
        assertEquals(270, hint)

        // Screen top-left (sx=0, sy=1) => upright (ux=0, uy=0) => sensor (rx=1, ry=0)
        val (uTopLeft, vTopLeft) = PreviewTransformMath.mapYuvTexCoord(0f, 0f, hint, mirrorX = false)
        assertEquals(1f, uTopLeft, 1e-5f)
        assertEquals(0f, vTopLeft, 1e-5f)

        // Screen top-right (sx=1, sy=1) => upright (ux=1, uy=0) => sensor (rx=1, ry=1)
        val (uTopRight, vTopRight) = PreviewTransformMath.mapYuvTexCoord(1f, 0f, hint, mirrorX = false)
        assertEquals(1f, uTopRight, 1e-5f)
        assertEquals(1f, vTopRight, 1e-5f)

        // When user explicitly enables mirrorSelfie=true, top-left and top-right swap horizontally ONLY
        val (uTopLeftMir, vTopLeftMir) = PreviewTransformMath.mapYuvTexCoord(0f, 0f, hint, mirrorX = true)
        assertEquals(uTopRight, uTopLeftMir, 1e-5f)
        assertEquals(vTopRight, vTopLeftMir, 1e-5f)
    }

    @Test
    fun matchesPortraitMaskMath_fillTensorMappingForAllRotationsAndMirrorStates() {
        val srcW = 8
        val srcH = 6
        val yBytes = ByteArray(srcW * srcH) { idx -> idx.toByte() }
        val uBytes = ByteArray((srcW / 2) * (srcH / 2)) { 128.toByte() }
        val vBytes = ByteArray((srcW / 2) * (srcH / 2)) { 128.toByte() }
        val dstSize = 8
        val outTensor = FloatArray(dstSize * dstSize * 3)
        val outLuma = FloatArray(dstSize * dstSize)

        for (rot in listOf(0, 90, 180, 270)) {
            for (mirror in listOf(false, true)) {
                val spec = PortraitMaskMath.fillTensorFromPackedYuv(
                    yBytes = yBytes,
                    uBytes = uBytes,
                    vBytes = vBytes,
                    srcW = srcW,
                    srcH = srcH,
                    rotationDegrees = rot,
                    mirrorHorizontal = mirror,
                    outTensor = outTensor,
                    outGuideLuma = outLuma,
                    zeroToOne = true,
                    dstSize = dstSize
                )
                val uprightW = if (rot == 90 || rot == 270) srcH else srcW
                val uprightH = if (rot == 90 || rot == 270) srcW else srcH

                // Check all 4 corners of the upright image inside the letterboxed mask buffer
                val corners = listOf(0 to 0, (spec.scaledWidth - 1) to 0, 0 to (spec.scaledHeight - 1), (spec.scaledWidth - 1) to (spec.scaledHeight - 1))
                for ((dx, dy) in corners) {
                    val yuvX = dx.toFloat() / (spec.scaledWidth - 1).coerceAtLeast(1)
                    val yuvY = dy.toFloat() / (spec.scaledHeight - 1).coerceAtLeast(1)
                    val (rx, ry) = PreviewTransformMath.mapYuvTexCoord(yuvX, yuvY, rot, mirror)
                    val expectedSx = (rx * (srcW - 1)).toInt().coerceIn(0, srcW - 1)
                    val expectedSy = (ry * (srcH - 1)).toInt().coerceIn(0, srcH - 1)
                    val expectedLuma = (yBytes[expectedSy * srcW + expectedSx].toInt() and 0xFF) / 255f
                    val actualLuma = outLuma[(dy + spec.padY) * dstSize + (dx + spec.padX)]
                    assertEquals(
                        "rot=$rot mirror=$mirror upright=${uprightW}x$uprightH corner=($dx,$dy)",
                        expectedLuma,
                        actualLuma,
                        1e-4f
                    )
                }
            }
        }
    }
}
