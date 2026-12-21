package com.example.camera

import kotlin.math.abs

/**
 * Calculates centered OpenGL texture coordinates for a fill-style aspect-ratio crop.
 *
 * The returned coordinates map the full output quad to the largest centered region
 * of the input texture that matches the requested output aspect ratio. This crops
 * texture coordinates only; it does not resize, stretch, or allocate image buffers.
 *
 * Vertex order matches the pipeline's triangle-strip layout:
 * bottom-left, bottom-right, top-left, top-right.
 */
object YuvAspectCropCalculator {

    private val fullFrameCoordinates = floatArrayOf(
        0f, 1f,
        1f, 1f,
        0f, 0f,
        1f, 0f
    )

    /**
     * Returns normalized UV coordinates for a centered "center-crop" operation.
     *
     * Invalid dimensions safely fall back to the full input frame rather than
     * producing NaN/Infinity values that could break OpenGL rendering.
     */
    fun textureCoordinates(
        inputWidth: Int,
        inputHeight: Int,
        outputWidth: Int,
        outputHeight: Int
    ): FloatArray {
        if (
            inputWidth <= 0 || inputHeight <= 0 ||
            outputWidth <= 0 || outputHeight <= 0
        ) {
            return fullFrameCoordinates.copyOf()
        }

        val inputAspect = inputWidth.toDouble() / inputHeight.toDouble()
        val outputAspect = outputWidth.toDouble() / outputHeight.toDouble()

        if (!inputAspect.isFinite() || !outputAspect.isFinite() ||
            inputAspect <= 0.0 || outputAspect <= 0.0
        ) {
            return fullFrameCoordinates.copyOf()
        }

        if (abs(inputAspect - outputAspect) < 1e-9) {
            return fullFrameCoordinates.copyOf()
        }

        return if (inputAspect > outputAspect) {
            // Input is wider: crop equally from the left and right.
            val visibleWidth = (outputAspect / inputAspect).coerceIn(0.0, 1.0)
            val horizontalCrop = ((1.0 - visibleWidth) / 2.0).toFloat()
            val left = horizontalCrop
            val right = 1f - horizontalCrop

            floatArrayOf(
                left, 1f,
                right, 1f,
                left, 0f,
                right, 0f
            )
        } else {
            // Input is taller/narrower: crop equally from the top and bottom.
            val visibleHeight = (inputAspect / outputAspect).coerceIn(0.0, 1.0)
            val verticalCrop = ((1.0 - visibleHeight) / 2.0).toFloat()
            val top = 1f - verticalCrop
            val bottom = verticalCrop

            floatArrayOf(
                0f, top,
                1f, top,
                0f, bottom,
                1f, bottom
            )
        }
    }
}
