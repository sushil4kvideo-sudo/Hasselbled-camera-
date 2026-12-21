package com.example.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraProUhdSourceTest {

    @Test
    fun acceptsGenuineEightMpFourThreeYuvInputForUhd() {
        assertTrue(CameraVideoInputPolicy.isEightMpFourThreeSource(3264, 2448))
        assertTrue(CameraVideoInputPolicy.isEightMpFourThreeSource(3280, 2464))
    }

    @Test
    fun rejectsSmallVideoAndTwelveMpStillSourcesAsEightMpUhdInput() {
        assertFalse(CameraVideoInputPolicy.isEightMpFourThreeSource(1920, 1080))
        assertFalse(CameraVideoInputPolicy.isEightMpFourThreeSource(1280, 720))
        assertFalse(CameraVideoInputPolicy.isEightMpFourThreeSource(4000, 3000))
        assertFalse(CameraVideoInputPolicy.isEightMpFourThreeSource(0, 0))
    }

    @Test
    fun cropsFourThreeInputToSixteenNineWithoutStretching() {
        val coords = YuvAspectCropCalculator.textureCoordinates(
            inputWidth = 3264,
            inputHeight = 2448,
            outputWidth = 3840,
            outputHeight = 2160
        )

        assertEquals(0f, coords[0], 0.0001f)
        assertEquals(1f, coords[2], 0.0001f)
        assertEquals(0.875f, coords[1], 0.0001f)
        assertEquals(0.125f, coords[5], 0.0001f)
    }

    @Test
    fun keepsFullFrameWhenInputAndOutputAspectRatiosAlreadyMatch() {
        val coords = YuvAspectCropCalculator.textureCoordinates(
            inputWidth = 1920,
            inputHeight = 1080,
            outputWidth = 3840,
            outputHeight = 2160
        )

        assertTrue(coords.contentEquals(floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f)))
    }
    @Test
    fun cropsRotatedFourThreeInputToPortraitNineSixteenWithoutStretching() {
        val scale = YuvAspectCropCalculator.textureScale(
            inputWidth = 3264,
            inputHeight = 2448,
            outputWidth = 2160,
            outputHeight = 3840,
            rotationDegrees = 90
        )

        // After rotation the source is 3:4; a 9:16 portrait output crops
        // 25% from the oriented horizontal axis instead of squeezing it.
        assertEquals(0.75f, scale[0], 0.0001f)
        assertEquals(1f, scale[1], 0.0001f)
    }

    @Test
    fun cropsUnrotatedFourThreeInputToPortraitNineSixteenWithoutStretching() {
        val scale = YuvAspectCropCalculator.textureScale(
            inputWidth = 3264,
            inputHeight = 2448,
            outputWidth = 2160,
            outputHeight = 3840,
            rotationDegrees = 0
        )

        assertEquals(0.421875f, scale[0], 0.0001f)
        assertEquals(1f, scale[1], 0.0001f)
    }

}
