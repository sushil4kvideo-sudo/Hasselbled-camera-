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
