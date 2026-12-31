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
    /**
     * Scale of the oriented source UV rectangle needed to fill the output without
     * stretching. Values below 1 crop the corresponding axis around its centre.
     *
     * The crop is expressed in display/output coordinates (before the source
     * rotation is mapped), so portrait and landscape frames use the same rule.
     */
    fun textureScale(
        inputWidth: Int,
        inputHeight: Int,
        outputWidth: Int,
        outputHeight: Int,
        rotationDegrees: Int
    ): FloatArray {
        if (inputWidth <= 0 || inputHeight <= 0 || outputWidth <= 0 || outputHeight <= 0) {
            return floatArrayOf(1f, 1f)
        }

        val rotation = ((rotationDegrees % 360) + 360) % 360
        val quarterTurn = rotation == 90 || rotation == 270
        val orientedWidth = if (quarterTurn) inputHeight else inputWidth
        val orientedHeight = if (quarterTurn) inputWidth else inputHeight
        val inputAspect = orientedWidth.toDouble() / orientedHeight.toDouble()
        val outputAspect = outputWidth.toDouble() / outputHeight.toDouble()

        if (!inputAspect.isFinite() || !outputAspect.isFinite() ||
            inputAspect <= 0.0 || outputAspect <= 0.0
        ) {
            return floatArrayOf(1f, 1f)
        }

        return if (inputAspect > outputAspect) {
            floatArrayOf((outputAspect / inputAspect).toFloat().coerceIn(0f, 1f), 1f)
        } else if (inputAspect < outputAspect) {
            floatArrayOf(1f, (inputAspect / outputAspect).toFloat().coerceIn(0f, 1f))
        } else {
            floatArrayOf(1f, 1f)
        }
    }

    /**
     * Independent crop and orientation transform computed directly from the true camera input
     * dimensions for a single render target (encoder, preview, or AI mask).
     *
     * Never derives the preview crop from an already-cropped encoder FBO. Front selfie
     * mirroring is applied independently to both the preview and the encoded pixels. The
     * encoder's source axis is selected from the muxer's orientation hint so the displayed
     * result is mirrored horizontally after the container applies its rotation metadata.
     */
    data class RenderTargetTransform(
        val inputWidth: Int,
        val inputHeight: Int,
        val outputWidth: Int,
        val outputHeight: Int,
        val rotationDegrees: Int,
        val mirrorHorizontal: Boolean,
        val mirrorVertical: Boolean,
        val cropScaleX: Float,
        val cropScaleY: Float,
        val visibleSourceWidth: Float,
        val visibleSourceHeight: Float
    ) {
        val outputAspect: Float
            get() = if (outputHeight > 0) outputWidth.toFloat() / outputHeight.toFloat() else 1f
        val orientedInputWidth: Int
            get() = if (rotationDegrees == 90 || rotationDegrees == 270) inputHeight else inputWidth
        val orientedInputHeight: Int
            get() = if (rotationDegrees == 90 || rotationDegrees == 270) inputWidth else inputHeight
    }

    data class SharedFrameTransforms(
        val encoder: RenderTargetTransform,
        val preview: RenderTargetTransform,
        val maskRotationDegrees: Int,
        val maskMirrorHorizontal: Boolean
    )

    fun computeTargetTransform(
        inputWidth: Int,
        inputHeight: Int,
        outputWidth: Int,
        outputHeight: Int,
        rotationDegrees: Int,
        mirrorHorizontal: Boolean,
        mirrorVertical: Boolean = false
    ): RenderTargetTransform {
        val normRot = ((rotationDegrees % 360) + 360) % 360
        val scale = textureScale(inputWidth, inputHeight, outputWidth, outputHeight, normRot)
        val orientedW = if (normRot == 90 || normRot == 270) inputHeight else inputWidth
        val orientedH = if (normRot == 90 || normRot == 270) inputWidth else inputHeight
        return RenderTargetTransform(
            inputWidth = inputWidth,
            inputHeight = inputHeight,
            outputWidth = outputWidth,
            outputHeight = outputHeight,
            rotationDegrees = normRot,
            mirrorHorizontal = mirrorHorizontal,
            mirrorVertical = mirrorVertical,
            cropScaleX = scale[0],
            cropScaleY = scale[1],
            visibleSourceWidth = orientedW * scale[0],
            visibleSourceHeight = orientedH * scale[1]
        )
    }

    /**
     * Computes separate, stretch-free transforms for the encoder and live preview directly
     * from the raw camera sensor buffer (`inputWidth x inputHeight`).
     *
     * - Encoder keeps `rotationDegrees = 0`; MP4 metadata carries the orientation hint once.
     *   For quarter-turn orientation, a vertical source-axis flip becomes a horizontal
     *   display-space selfie mirror after the muxer/player applies that metadata.
     * - Preview applies `previewRotationDegrees` and a horizontal display-space mirror.
     * - AI mask stays unmirrored in upright sensor space (`maskMirrorHorizontal = false`) so
     *   both encoder and preview sample it accurately via the exact inverse rotation.
     */
    fun computeSharedFrameTransforms(
        inputWidth: Int,
        inputHeight: Int,
        encoderWidth: Int,
        encoderHeight: Int,
        previewWidth: Int,
        previewHeight: Int,
        previewRotationDegrees: Int,
        isFrontCamera: Boolean,
        mirrorPreview: Boolean,
        encoderOrientationHintDegrees: Int = previewRotationDegrees
    ): SharedFrameTransforms {
        val normPreviewRot = ((previewRotationDegrees % 360) + 360) % 360
        val normEncoderHint = ((encoderOrientationHintDegrees % 360) + 360) % 360
        val effectivePreviewMirror = isFrontCamera && mirrorPreview
        val encoderMirrorAxes = if (effectivePreviewMirror) {
            PreviewTransformMath.encoderMirrorAxesForDisplayHorizontal(normEncoderHint)
        } else {
            false to false
        }
        val encoderTransform = computeTargetTransform(
            inputWidth = inputWidth,
            inputHeight = inputHeight,
            outputWidth = encoderWidth,
            outputHeight = encoderHeight,
            rotationDegrees = 0,
            mirrorHorizontal = encoderMirrorAxes.first,
            mirrorVertical = encoderMirrorAxes.second
        )
        val previewTransform = computeTargetTransform(
            inputWidth = inputWidth,
            inputHeight = inputHeight,
            outputWidth = previewWidth,
            outputHeight = previewHeight,
            rotationDegrees = normPreviewRot,
            mirrorHorizontal = effectivePreviewMirror
        )
        return SharedFrameTransforms(
            encoder = encoderTransform,
            preview = previewTransform,
            maskRotationDegrees = normPreviewRot,
            maskMirrorHorizontal = false
        )
    }
}

