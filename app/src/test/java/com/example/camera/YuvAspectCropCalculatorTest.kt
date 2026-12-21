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
}
