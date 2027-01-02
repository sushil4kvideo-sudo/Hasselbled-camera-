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
     * Computes centered UV crop scale `(scaleX, scaleY)` in `(0..1]` for fill-center rendering
     * from a source texture `(srcWidth × srcHeight)` to a destination viewport `(dstWidth × dstHeight)`
     * with an extra rotation `rotationDeg` and optional zoom magnification `cropZoom >= 1.0`.
     *
     * Never stretches: if the source aspect (after accounting for quarter-turn rotation) differs
     * from the destination aspect, the excess axis is center-cropped symmetrically.
     */
    fun computeFillCenterCropScale(
        srcWidth: Int,
        srcHeight: Int,
        dstWidth: Int,
        dstHeight: Int,
        rotationDeg: Int = 0,
        cropZoom: Float = 1.0f,
    ): CropScale {
        val sw = srcWidth.coerceAtLeast(1).toFloat()
        val sh = srcHeight.coerceAtLeast(1).toFloat()
        val dw = dstWidth.coerceAtLeast(1).toFloat()
        val dh = dstHeight.coerceAtLeast(1).toFloat()
        val rotNorm = normalizeQuarterTurn(rotationDeg)
        val swapped = (rotNorm == 90 || rotNorm == 270)

        val effSrcW = if (swapped) sh else sw
        val effSrcH = if (swapped) sw else sh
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

        // Map display-space crop axes back to source texture UV axes when quarter-turned.
        return if (swapped) {
            CropScale(scaleX = dispScaleY, scaleY = dispScaleX)
        } else {
            CropScale(scaleX = dispScaleX, scaleY = dispScaleY)
        }
    }

    /**
     * Computes exact crop + rotation for the 3-stream fallback live mirror preview TextureView
     * so a raw landscape sensor SurfaceTexture (`srcWidth × srcHeight`) renders upright and
     * fill-center on a portrait or landscape TextureView (`viewWidth × viewHeight`).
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
        val crop = computeFillCenterCropScale(
            srcWidth = srcWidth,
            srcHeight = srcHeight,
            dstWidth = viewWidth,
            dstHeight = viewHeight,
            rotationDeg = neededRot,
            cropZoom = 1f,
        )
        return MirrorTransform(
            cropScaleX = crop.scaleX,
            cropScaleY = crop.scaleY,
            rotationDeg = neededRot,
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
