package com.example.camera

import kotlin.math.abs

/**
 * Pure, JVM-testable orientation, aspect-ratio, GL crop, FPS intersection, and lens-routing
 * math for Special Video multi-lens capture.
 *
 * Ensures:
 * - Portrait and both landscape orientations export upright with exact MP4 rotation metadata
 *   even when the Activity is locked to portrait in AndroidManifest.xml.
 * - GL encoding (`1×`, `0.5×`, `3.5×`) and mirror previews never stretch or double-rotate,
 *   including when `SurfaceTexture.getTransformMatrix()` contains a quarter-turn or when the
 *   ultra-wide sensor has a different `SENSOR_ORIENTATION` than the main sensor.
 * - Main and ultra-wide sensors share a compatible locked AE FPS range and video resolution.
 */
object SpecialVideoMath {

    data class FpsRange(val lower: Int, val upper: Int)

    data class VideoDims(val width: Int, val height: Int)

    data class CropScale(val scaleX: Float, val scaleY: Float)

    /**
     * Final MediaCodec encoder dimensions, GL vertex rotation, and MediaMuxer orientation hint.
     * When [muxerOrientationHint] is `0`, the upright orientation is baked directly into the
     * encoded pixels so every gallery/player displays the video upright with zero metadata drift.
     */
    data class EncoderGeometry(
        val outWidth: Int,
        val outHeight: Int,
        val glRotationDeg: Int,
        val muxerOrientationHint: Int,
    )

    /**
     * Display-space `uCropScale` and `rotationDeg` ready to pass directly into the
     * `SpecialVideoGlEncoder` vertex shader without any extra axis swapping.
     */
    data class ShaderFrameTransform(
        val cropScaleX: Float,
        val cropScaleY: Float,
        val rotationDeg: Int,
    )

    data class MirrorTransform(
        val cropScaleX: Float,
        val cropScaleY: Float,
        val rotationDeg: Int,
    )

    data class LensRouteDecision(
        val showWideLayer: Boolean,
        val mainDigitalZoomRatio: Float,
        val mainPreviewScale: Float,
    )

    /** Normalizes any integer angle into `{0, 90, 180, 270}`. */
    fun normalizeQuarterTurn(degrees: Int): Int = DeviceOrientationMath.normalizeQuarterTurn(degrees)

    /**
     * Resolves the MP4 `MediaMuxer.setOrientationHint` angle using physical device orientation
     * when available (required because `MainActivity` is portrait-locked), falling back to the
     * Android display rotation otherwise.
     */
    fun computeRecordingOrientationHint(
        sensorOrientationDeg: Int,
        physicalDeviceRotationDeg: Int,
        hasPhysicalOrientation: Boolean,
        fallbackDisplayRotationDeg: Int,
        isFront: Boolean = false,
    ): Int {
        val displayDeg = normalizeQuarterTurn(
            if (hasPhysicalOrientation) physicalDeviceRotationDeg else fallbackDisplayRotationDeg
        )
        return PreviewTransformMath.computeOrientationHint(
            sensorOrientation = sensorOrientationDeg,
            displayRotationDegrees = displayDeg,
            isFront = isFront,
        )
    }

    /**
     * Computes encoder output dimensions and metadata rotation from the camera's landscape buffer
     * size (`cameraWidth × cameraHeight`) and raw-to-upright orientation hint (`0/90/180/270`).
     *
     * When [bakeUpright] is true (preferred), portrait recordings are encoded directly at
     * `short × long` (e.g. `1080×1920`) with `muxerOrientationHint = 0`, eliminating double-rotation
     * and stretched playback across all Android galleries and third-party players.
     */
    fun computeEncoderOutputGeometry(
        cameraWidth: Int,
        cameraHeight: Int,
        orientationHintDeg: Int,
        bakeUpright: Boolean,
    ): EncoderGeometry {
        val normHint = normalizeQuarterTurn(orientationHintDeg)
        val longSide = maxOf(cameraWidth, cameraHeight).coerceAtLeast(64) and 1.inv()
        val shortSide = minOf(cameraWidth, cameraHeight).coerceAtLeast(64) and 1.inv()
        if (!bakeUpright) {
            return EncoderGeometry(
                outWidth = (cameraWidth.coerceAtLeast(64)) and 1.inv(),
                outHeight = (cameraHeight.coerceAtLeast(64)) and 1.inv(),
                glRotationDeg = 0,
                muxerOrientationHint = normHint,
            )
        }
        return if (normHint == 90 || normHint == 270) {
            EncoderGeometry(
                outWidth = shortSide,
                outHeight = longSide,
                glRotationDeg = normHint,
                muxerOrientationHint = 0,
            )
        } else {
            EncoderGeometry(
                outWidth = longSide,
                outHeight = shortSide,
                glRotationDeg = normHint,
                muxerOrientationHint = 0,
            )
        }
    }

    /**
     * Computes the relative quarter-turn rotation needed to align a secondary sensor buffer
     * (e.g. `0.5×` ultra-wide) to the primary `1×` sensor's encoded orientation.
     */
    fun computeRelativeSensorRotationDeg(
        mainSensorOrientationDeg: Int,
        secondarySensorOrientationDeg: Int,
    ): Int {
        return normalizeQuarterTurn(secondarySensorOrientationDeg - mainSensorOrientationDeg)
    }

    /**
     * Detects whether a 4×4 column-major OpenGL `SurfaceTexture.getTransformMatrix()` contains a
     * 90° or 270° rotation (swapping texture S and T axes).
     */
    fun detectQuarterTurnFromTexMatrix(matrix: FloatArray): Boolean {
        if (matrix.size < 16) return false
        val m00 = abs(matrix[0])
        val m01 = abs(matrix[1])
        val m10 = abs(matrix[4])
        val m11 = abs(matrix[5])
        return (m01 > m00 * 1.5f) && (m10 > m11 * 1.5f)
    }

    /**
     * Computes centered UV crop scale `(scaleX, scaleY)` in `(0..1]` in **source texture axes**
     * for fill-center rendering from `(srcWidth × srcHeight)` to `(dstWidth × dstHeight)`.
     */
    fun computeFillCenterCropScale(
        srcWidth: Int,
        srcHeight: Int,
        dstWidth: Int,
        dstHeight: Int,
        rotationDeg: Int = 0,
        cropZoom: Float = 1.0f,
    ): CropScale {
        val shader = computeShaderCropScale(
            srcWidth = srcWidth,
            srcHeight = srcHeight,
            dstWidth = dstWidth,
            dstHeight = dstHeight,
            rotationDeg = rotationDeg,
            texMatrixHasQuarterTurn = false,
            cropZoom = cropZoom,
        )
        val rotNorm = normalizeQuarterTurn(shader.rotationDeg)
        val swapped = (rotNorm == 90 || rotNorm == 270)
        // Convert display-space crop axes back to source texture UV axes when quarter-turned.
        return if (swapped) {
            CropScale(scaleX = shader.cropScaleY, scaleY = shader.cropScaleX)
        } else {
            CropScale(scaleX = shader.cropScaleX, scaleY = shader.cropScaleY)
        }
    }

    /**
     * Computes **display-space** `uCropScale` and `rotationDeg` for `SpecialVideoGlEncoder`'s
     * vertex shader (`d = (aTexCoord - 0.5) * uCropScale; r = rot(d) + 0.5; v = uTexMatrix * r`).
     *
     * Handles both unrotated camera buffers and `SurfaceTexture.getTransformMatrix()` matrices
     * that already contain a 90°/270° quarter-turn so the image is NEVER double-rotated or stretched.
     */
    fun computeShaderCropScale(
        srcWidth: Int,
        srcHeight: Int,
        dstWidth: Int,
        dstHeight: Int,
        rotationDeg: Int = 0,
        texMatrixHasQuarterTurn: Boolean = false,
        cropZoom: Float = 1.0f,
    ): ShaderFrameTransform {
        val sw = srcWidth.coerceAtLeast(1).toFloat()
        val sh = srcHeight.coerceAtLeast(1).toFloat()
        val dw = dstWidth.coerceAtLeast(1).toFloat()
        val dh = dstHeight.coerceAtLeast(1).toFloat()
        val rotNorm = normalizeQuarterTurn(rotationDeg)

        // If uTexMatrix already applies a 90°/270° rotation, do not rotate a second time and
        // treat the pre-uTexMatrix source axes as already quarter-turned.
        val appliedRot = if (texMatrixHasQuarterTurn && (rotNorm == 90 || rotNorm == 270)) {
            0
        } else {
            rotNorm
        }
        val sourceSwapped = texMatrixHasQuarterTurn xor (appliedRot == 90 || appliedRot == 270)

        val effSrcW = if (sourceSwapped) sh else sw
        val effSrcH = if (sourceSwapped) sw else sh
        val srcAspect = effSrcW / effSrcH
        val dstAspect = dw / dh

        var dispScaleX = 1f
        var dispScaleY = 1f
        if (srcAspect > dstAspect) {
            // Source is wider than destination -> crop left/right in display space
            dispScaleX = (dstAspect / srcAspect).coerceIn(0.05f, 1f)
        } else if (srcAspect < dstAspect) {
            // Source is taller than destination -> crop top/bottom in display space
            dispScaleY = (srcAspect / dstAspect).coerceIn(0.05f, 1f)
        }

        val invZoom = (1f / cropZoom.coerceAtLeast(1f)).coerceIn(0.05f, 1f)
        dispScaleX *= invZoom
        dispScaleY *= invZoom

        return ShaderFrameTransform(
            cropScaleX = dispScaleX,
            cropScaleY = dispScaleY,
            rotationDeg = appliedRot,
        )
    }

    /**
     * Computes exact **display-space** crop + rotation for EGL live mirror previews rendering
     * straight into a `TextureView` with an identity View matrix.
     */
    fun computeMirrorPreviewTransform(
        srcWidth: Int,
        srcHeight: Int,
        viewWidth: Int,
        viewHeight: Int,
        sensorOrientationDeg: Int,
        displayRotationDeg: Int,
        texMatrixHasQuarterTurn: Boolean,
    ): MirrorTransform {
        val neededRot = if (texMatrixHasQuarterTurn) {
            0
        } else {
            normalizeQuarterTurn(sensorOrientationDeg - normalizeQuarterTurn(displayRotationDeg))
        }
        val shader = computeShaderCropScale(
            srcWidth = srcWidth,
            srcHeight = srcHeight,
            dstWidth = viewWidth,
            dstHeight = viewHeight,
            rotationDeg = neededRot,
            texMatrixHasQuarterTurn = texMatrixHasQuarterTurn,
            cropZoom = 1f,
        )
        return MirrorTransform(
            cropScaleX = shader.cropScaleX,
            cropScaleY = shader.cropScaleY,
            rotationDeg = shader.rotationDeg,
        )
    }

    /**
     * Computes the upright visual aspect ratio `(uprightW, uprightH)` for a Camera2 TextureView
     * buffer across all 4 display rotations.
     */
    fun computeUprightBufferDimensions(
        bufferWidth: Int,
        bufferHeight: Int,
        sensorOrientationDeg: Int,
        displayRotationDeg: Int,
    ): Pair<Float, Float> {
        val rotNorm = normalizeQuarterTurn(displayRotationDeg)
        val rot90or270 = rotNorm == 90 || rotNorm == 270
        val sensorSwapped = (normalizeQuarterTurn(sensorOrientationDeg) % 180) != 0
        return if (sensorSwapped xor rot90or270) {
            bufferHeight.toFloat() to bufferWidth.toFloat()
        } else {
            bufferWidth.toFloat() to bufferHeight.toFloat()
        }
    }

    /**
     * Selects the best AE target FPS range supported by BOTH main and ultra-wide sensors
     * so multi-lens streams stay locked at an identical cadence without HAL stalls.
     */
    fun intersectAeFpsRanges(
        mainRanges: List<FpsRange>,
        wideRanges: List<FpsRange>,
        desiredFps: Int,
    ): FpsRange {
        val safeTarget = desiredFps.coerceIn(24, 30)
        val fallback = FpsRange(safeTarget, safeTarget)
        if (mainRanges.isEmpty() && wideRanges.isEmpty()) return fallback
        if (mainRanges.isEmpty()) return pickSingleFpsRange(wideRanges, safeTarget)
        if (wideRanges.isEmpty()) return pickSingleFpsRange(mainRanges, safeTarget)

        val common = mainRanges.filter { m -> wideRanges.any { w -> w.lower == m.lower && w.upper == m.upper } }
        if (common.isNotEmpty()) return pickSingleFpsRange(common, safeTarget)

        // Fall back to main's best supported range if sensors advertise disjoint range tables.
        return pickSingleFpsRange(mainRanges, safeTarget)
    }

    private fun pickSingleFpsRange(ranges: List<FpsRange>, desiredFps: Int): FpsRange {
        ranges.firstOrNull { it.lower == desiredFps && it.upper == desiredFps }?.let { return it }
        ranges.filter { it.upper == desiredFps }.maxByOrNull { it.lower }?.let { return it }
        ranges.filter { it.upper <= desiredFps }.maxByOrNull { it.upper * 100 + it.lower }?.let { return it }
        return ranges.minByOrNull { abs(it.upper - desiredFps) } ?: FpsRange(desiredFps, desiredFps)
    }

    /**
     * Selects the optimal 16:9 common recording size supported by both main and ultra-wide
     * sensors (preferring 1080p when requested and available, cleanly falling back to 720p).
     */
    fun selectCommonVideoSize(
        mainSizes: List<VideoDims>,
        wideSizes: List<VideoDims>,
        preferred: VideoDims,
    ): VideoDims {
        val common = if (wideSizes.isNotEmpty()) {
            mainSizes.filter { ms -> wideSizes.any { it.width == ms.width && it.height == ms.height } }
        } else mainSizes
        val pool = common.ifEmpty { mainSizes }.ifEmpty { listOf(VideoDims(1920, 1080)) }
        val targetRatio = preferred.width.toFloat() / preferred.height.coerceAtLeast(1)

        // Keep sizes even-dimensioned for H.264 hardware encoders and within 720p..1080p (or preferred).
        val maxW = maxOf(1920, preferred.width)
        val maxH = maxOf(1080, preferred.height)
        val candidates = pool.filter {
            it.width % 2 == 0 && it.height % 2 == 0 &&
                it.width in 1280..maxW && it.height in 720..maxH
        }
        return candidates.minByOrNull { s ->
            val ratioErr = abs(s.width.toFloat() / s.height.coerceAtLeast(1) - targetRatio)
            val sizeErr = abs(s.width - preferred.width) + abs(s.height - preferred.height)
            ratioErr * 10_000f + sizeErr * 0.5f
        } ?: pool.filter { it.width % 2 == 0 && it.height % 2 == 0 }.minByOrNull { s ->
            abs(s.width - preferred.width) + abs(s.height - preferred.height)
        } ?: VideoDims(1920, 1080)
    }

    /**
     * Decides how live preview layers and Camera2 digital zoom should respond when switching
     * among `0.5×`, `1×`, and `3.5×` during Special Video preview or recording.
     *
     * Guarantees:
     * - Never crossfades to a dead/black `wide` TextureView when no wide stream is live.
     * - During multi-stream recording, keeps the physical `1×` sensor at `1.0f` so both the
     *   saved `1×` track and GPU `3.5×` center-crop track remain undistorted and full-resolution.
     * - When wide hardware stream is completely unavailable on a single-stream HAL, uses logical
     *   `CONTROL_ZOOM_RATIO < 1.0f` (when supported by the camera) so `0.5×` still works live!
     */
    fun resolveLensRouting(
        requestedZoom: Float,
        hasLiveWideStream: Boolean,
        mainMinZoomRatio: Float,
        mainMaxZoomRatio: Float,
        isRecording: Boolean,
    ): LensRouteDecision {
        return when {
            requestedZoom < 0.9f -> {
                if (hasLiveWideStream) {
                    LensRouteDecision(
                        showWideLayer = true,
                        mainDigitalZoomRatio = 1.0f,
                        mainPreviewScale = 1.0f,
                    )
                } else if (!isRecording && mainMinZoomRatio < 0.92f) {
                    // Single-stream fallback: use logical camera zoom-out for live 0.5× preview.
                    LensRouteDecision(
                        showWideLayer = false,
                        mainDigitalZoomRatio = requestedZoom.coerceAtLeast(mainMinZoomRatio),
                        mainPreviewScale = 1.0f,
                    )
                } else {
                    // Stay safely on live 1× feed rather than flashing a black screen.
                    LensRouteDecision(
                        showWideLayer = false,
                        mainDigitalZoomRatio = 1.0f,
                        mainPreviewScale = 1.0f,
                    )
                }
            }
            requestedZoom >= 2.5f -> {
                // Keep sensor uncropped during recording (and when multi-stream) so 1× track stays
                // pristine while the UI previews the 3.5× virtual telephoto crop smoothly.
                LensRouteDecision(
                    showWideLayer = false,
                    mainDigitalZoomRatio = 1.0f,
                    mainPreviewScale = 3.5f.coerceAtMost(mainMaxZoomRatio.coerceAtLeast(3.5f)),
                )
            }
            else -> {
                val safeZoom = requestedZoom.coerceIn(1.0f, mainMaxZoomRatio.coerceAtLeast(1.0f))
                val previewScale = if (isRecording || safeZoom <= 1.05f) 1.0f else safeZoom
                LensRouteDecision(
                    showWideLayer = false,
                    mainDigitalZoomRatio = 1.0f,
                    mainPreviewScale = previewScale,
                )
            }
        }
    }
}
