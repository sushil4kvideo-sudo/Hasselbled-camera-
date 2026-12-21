package com.example.camera

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class YuvAspectCropCalculatorTest {

    @Test
    fun landscapeEncoderFrameFitsPortraitPreviewAfterQuarterTurnWithoutStretching() {
        val scale = YuvAspectCropCalculator.textureScale(
            inputWidth = 1920,
            inputHeight = 1080,
            outputWidth = 1080,
            outputHeight = 1920,
            rotationDegrees = 270
        )

        assertArrayEquals(floatArrayOf(1f, 1f), scale, 1e-5f)
    }

    @Test
    fun tallerPortraitPreviewCropsHorizontallyInsteadOfStretching() {
        val scale = YuvAspectCropCalculator.textureScale(
            inputWidth = 1920,
            inputHeight = 1080,
            outputWidth = 1080,
            outputHeight = 2400,
            rotationDegrees = 270
        )

        assertEquals(0.8f, scale[0], 1e-5f)
        assertEquals(1f, scale[1], 1e-5f)
    }

    @Test
    fun frontSelfieMirrorFlipsDisplayHorizontallyAfterMuxerRotation() {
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
            val quarterTurn = rotation == 90 || rotation == 270
            assertEquals(!quarterTurn, transforms.encoder.mirrorHorizontal)
            assertEquals(quarterTurn, transforms.encoder.mirrorVertical)
            assertEquals(true, transforms.preview.mirrorHorizontal)
            assertEquals(false, transforms.preview.mirrorVertical)
        }
    }

    @Test
    fun portraitPreviewAndLandscapeEncoderUseEquivalentSensorCropAfterMuxerRotation() {
        for (rotation in listOf(90, 270)) {
            val transforms = YuvAspectCropCalculator.computeSharedFrameTransforms(
                inputWidth = 3264,
                inputHeight = 2448,
                encoderWidth = 3840,
                encoderHeight = 2160,
                previewWidth = 1080,
                previewHeight = 1920,
                previewRotationDegrees = rotation,
                isFrontCamera = false,
                mirrorPreview = false
            )

            // The encoded landscape frame is rotated by MP4 metadata at playback. Its
            // source-space vertical crop must therefore equal the preview's horizontal crop.
            assertEquals(1f, transforms.encoder.cropScaleX, 1e-5f)
            assertEquals(0.75f, transforms.encoder.cropScaleY, 1e-5f)
            assertEquals(0.75f, transforms.preview.cropScaleX, 1e-5f)
            assertEquals(1f, transforms.preview.cropScaleY, 1e-5f)
            assertEquals(rotation, transforms.preview.rotationDegrees)
        }
    }

    @Test
    fun rearCameraNeverReceivesSelfieMirroring() {
        for (rotation in listOf(0, 90, 180, 270)) {
            val transforms = YuvAspectCropCalculator.computeSharedFrameTransforms(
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
            assertEquals(false, transforms.encoder.mirrorHorizontal)
            assertEquals(false, transforms.encoder.mirrorVertical)
            assertEquals(false, transforms.preview.mirrorHorizontal)
            assertEquals(false, transforms.preview.mirrorVertical)
        }
    }
}
