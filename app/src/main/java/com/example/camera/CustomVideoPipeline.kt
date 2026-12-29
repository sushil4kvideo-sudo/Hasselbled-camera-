package com.example.camera

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.DataSpace
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import android.hardware.camera2.CameraCharacteristics
import android.media.MediaMetadataRetriever
import androidx.camera.core.ImageProxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.ArrayDeque
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Verifiable runtime pipeline milestones so diagnostics never claim SUCCESS
 * merely because the pipeline object was constructed.
 */
enum class YuvPipelineStage(val stepNumber: Int, val label: String) {
    IDLE(0, "Idle"),
    INITIALIZED(1, "Pipeline initialized"),
    FIRST_YUV_RECEIVED(2, "First YUV frame received"),
    FIRST_YUV_PROCESSED_GPU(3, "First YUV frame processed by GPU"),
    FIRST_ENCODED_FRAME_RECEIVED(4, "First encoded frame received"),
    MUXER_STARTED(5, "Muxer started"),
    FINALIZED(6, "Recording successfully finalized"),
    FAILED(-1, "Pipeline failed")
}

/**
 * Runtime diagnostics snapshot reported by [CustomVideoPipeline].
 * Contains strictly verified runtime values — never fabricated or hardcoded claims.
 */
data class YuvPipelineStats(
    val formatName: String,
    val actualInputWidth: Int,
    val actualInputHeight: Int,
    val encoderWidth: Int,
    val encoderHeight: Int,
    val targetFps: Int,
    val yRowStride: Int,
    val uRowStride: Int,
    val uPixelStride: Int,
    val vRowStride: Int,
    val vPixelStride: Int,
    val rotationDegrees: Int,
    val codecName: String,
    val processedFrames: Long,
    val droppedFrames: Long,
    val nativeResolutionMatch: Boolean,
    val bitDepth: Int = 8,
    val colorSpaceLabel: String = "Rec.709",
    val logProfileLabel: String = "Off",
    val bakedLutName: String? = null,
    val stage: YuvPipelineStage = YuvPipelineStage.IDLE,
    val activeCameraId: String = "",
    val activePhysicalId: String? = null,
    val requestedResLabel: String = "",
    val rawInputWidth: Int = actualInputWidth,
    val rawInputHeight: Int = actualInputHeight,
    val encodedFrameCount: Long = 0L,
    val actualFps: Float = 0f,
    val gpuErrorCount: Long = 0L,
    val lastGpuError: String? = null,
    val finalMp4Width: Int = 0,
    val finalMp4Height: Int = 0,
    val finalMp4DurationMs: Long = 0L,
    val avgPackMs: Float = 0f,
    val avgUploadMs: Float = 0f,
    val avgGpuMs: Float = 0f,
    val avgTotalFrameMs: Float = 0f,
    val peakFrameMs: Float = 0f,
    val budgetOverruns: Long = 0L,
    val heapUsedMb: Float = 0f,
    val uvFastPath: String = "planar",
    val singlePassUsed: Boolean = false
) {
    fun toSummaryLine(): String {
        val matchTag = if (nativeResolutionMatch) "native" else "scaled/mismatch"
        val logTag = if (logProfileLabel != "Off") " · $logProfileLabel" else ""
        val lutTag = if (!bakedLutName.isNullOrBlank()) " · LUT:$bakedLutName" else ""
        val mp4Tag = if (finalMp4Width > 0 && finalMp4Height > 0) {
            " · MP4:${finalMp4Width}x${finalMp4Height}(${finalMp4DurationMs}ms)"
        } else ""
        val errTag = if (gpuErrorCount > 0L) " · glErr=$gpuErrorCount" else ""
        val fpsTag = if (actualFps > 0f) String.format(Locale.US, " %.1ffps", actualFps) else ""
        val perfTag = if (avgTotalFrameMs > 0f) {
            String.format(
                Locale.US,
                " · %.1fms(pk=%.1f up=%.1f gl=%.1f max=%.1f ovr=%d %s%s)",
                avgTotalFrameMs, avgPackMs, avgUploadMs, avgGpuMs, peakFrameMs, budgetOverruns,
                uvFastPath, if (singlePassUsed) "/1pass" else "/2pass"
            )
        } else ""
        return "$colorSpaceLabel ${bitDepth}b ${actualInputWidth}x${actualInputHeight} -> ${encoderWidth}x${encoderHeight} ($matchTag)$fpsTag$logTag$lutTag$perfTag · $processedFrames gpu / $encodedFrameCount enc / $droppedFrames drop$errTag$mp4Tag · $codecName"
    }
}

/**
 * Pure, JVM-testable rolling frame timing & budget tracker (33.33ms budget at 30 FPS).
 */
class VideoFrameMetricsTracker {
    private var count: Long = 0L
    private var sumPackNs: Long = 0L
    private var sumUploadNs: Long = 0L
    private var sumGpuNs: Long = 0L
    private var sumTotalNs: Long = 0L
    private var peakTotalNs: Long = 0L
    private var budgetOverruns: Long = 0L

    data class Snapshot(
        val count: Long,
        val avgPackMs: Float,
        val avgUploadMs: Float,
        val avgGpuMs: Float,
        val avgTotalMs: Float,
        val peakTotalMs: Float,
        val budgetOverruns: Long
    )

    fun reset() {
        count = 0L
        sumPackNs = 0L
        sumUploadNs = 0L
        sumGpuNs = 0L
        sumTotalNs = 0L
        peakTotalNs = 0L
        budgetOverruns = 0L
    }

    fun record(packNs: Long, uploadNs: Long, gpuNs: Long, totalNs: Long, budgetNs: Long) {
        count++
        sumPackNs += packNs
        sumUploadNs += uploadNs
        sumGpuNs += gpuNs
        sumTotalNs += totalNs
        if (totalNs > peakTotalNs) peakTotalNs = totalNs
        if (totalNs > budgetNs) budgetOverruns++
    }

    fun snapshot(): Snapshot {
        if (count <= 0L) return Snapshot(0L, 0f, 0f, 0f, 0f, 0f, 0L)
        val inv = 1.0 / (count.toDouble() * 1_000_000.0)
        return Snapshot(
            count = count,
            avgPackMs = (sumPackNs * inv).toFloat(),
            avgUploadMs = (sumUploadNs * inv).toFloat(),
            avgGpuMs = (sumGpuNs * inv).toFloat(),
            avgTotalMs = (sumTotalNs * inv).toFloat(),
            peakTotalMs = (peakTotalNs / 1_000_000.0).toFloat(),
            budgetOverruns = budgetOverruns
        )
    }
}

/**
 * Pure, testable even-aligned crop boundary calculator that guarantees valid even
 * dimensions inside `[0, rawW] x [0, rawH]` even when HAL returns odd crop rectangles.
 */
object YuvCropCalculator {
    data class EvenCrop(val left: Int, val top: Int, val width: Int, val height: Int)

    fun computeEvenCrop(
        rawWidth: Int,
        rawHeight: Int,
        cropLeft: Int,
        cropTop: Int,
        cropRight: Int,
        cropBottom: Int
    ): EvenCrop {
        if (rawWidth < 2 || rawHeight < 2) return EvenCrop(0, 0, 0, 0)
        val safeMaxW = rawWidth and -2
        val safeMaxH = rawHeight and -2
        // Round start inward/up to even if odd? Rounding down to even keeps full coverage and aligns 4:2:0 chroma.
        val l = (cropLeft.coerceIn(0, safeMaxW - 2)) and -2
        val t = (cropTop.coerceIn(0, safeMaxH - 2)) and -2
        val r = (cropRight.coerceIn(l + 2, safeMaxW)) and -2
        val b = (cropBottom.coerceIn(t + 2, safeMaxH)) and -2
        val w = (r - l).coerceIn(2, safeMaxW - l) and -2
        val h = (b - t).coerceIn(2, safeMaxH - t) and -2
        return EvenCrop(l, t, w, h)
    }
}

/**
 * Pure, JVM-testable single source of truth for Camera2 sensor -> upright display rotation
 * and optional horizontal selfie mirroring. Matches [PortraitMaskMath.fillTensorFromPackedYuv].
 *
 * - When `mirrorPreview = true`, the live front preview is mirrored in upright display space.
 * - The recorded output uses the equivalent source-axis flip for its MP4 orientation metadata,
 *   so portrait and landscape clips are mirrored horizontally after playback rotation.
 */
object PreviewTransformMath {
    fun normalizeDegrees(degrees: Int): Int = ((degrees % 360) + 360) % 360

    /**
     * Selects the raw encoder axis that becomes horizontal after MP4 orientation metadata
     * rotates the encoded frame. A quarter-turn maps display-horizontal to source-vertical.
     */
    fun encoderMirrorAxesForDisplayHorizontal(rotationDegrees: Int): Pair<Boolean, Boolean> =
        if (normalizeDegrees(rotationDegrees) == 90 || normalizeDegrees(rotationDegrees) == 270) {
            false to true
        } else {
            true to false
        }

    /**
     * EXIF orientation that produces an upright image and, when requested, a horizontal
     * reflection in display coordinates. EXIF codes 2/4/5/7 represent mirrored transforms.
     */
    fun exifOrientationForDisplayTransform(rotationDegrees: Int, mirrorHorizontal: Boolean): Int {
        val rotation = normalizeDegrees(rotationDegrees)
        return when (rotation) {
            90 -> if (mirrorHorizontal) 5 else 6
            180 -> if (mirrorHorizontal) 4 else 3
            270 -> if (mirrorHorizontal) 7 else 8
            else -> if (mirrorHorizontal) 2 else 1
        }
    }

    fun computeOrientationHint(
        sensorOrientation: Int,
        displayRotationDegrees: Int,
        isFront: Boolean
    ): Int {
        val sensor = normalizeDegrees(sensorOrientation)
        val display = normalizeDegrees(displayRotationDegrees)
        return if (isFront) {
            (sensor + display) % 360
        } else {
            (sensor - display + 360) % 360
        }
    }

    /** Exact GL UV for `BLIT_VERTEX_SHADER` (FBO origin bottom-left) from screen UV `(sx, sy)`. */
    fun mapScreenToFboUv(
        sx: Float,
        sy: Float,
        rotationDegrees: Int,
        mirrorX: Boolean,
        mirrorY: Boolean = false
    ): Pair<Float, Float> {
        val ux = if (mirrorX) 1f - sx else sx
        val uy = if (mirrorY) sy else 1f - sy
        return when (normalizeDegrees(rotationDegrees)) {
            90 -> uy to ux
            180 -> (1f - ux) to uy
            270 -> (1f - uy) to (1f - ux)
            else -> ux to (1f - uy)
        }
    }

    /** Exact GL UV for `YUV_FUSED_VERTEX_SHADER` from `aYuvTexCoord = (sx, 1 - sy)`. */
    fun mapYuvTexCoord(
        yuvX: Float,
        yuvY: Float,
        rotationDegrees: Int,
        mirrorX: Boolean,
        mirrorY: Boolean = false
    ): Pair<Float, Float> {
        val ux = if (mirrorX) 1f - yuvX else yuvX
        val uy = if (mirrorY) 1f - yuvY else yuvY
        return when (normalizeDegrees(rotationDegrees)) {
            90 -> uy to (1f - ux)
            180 -> (1f - ux) to (1f - uy)
            270 -> (1f - uy) to ux
            else -> ux to uy
        }
    }
}

/**
 * Pure, testable helper enforcing strictly monotonic relative presentation timestamps.
 */
class MonotonicPtsTracker(private val minStepNs: Long = 1_000_000L) {
    private var anchorNs: Long = -1L
    private var lastPtsNs: Long = -1L

    fun hasAnchor(): Boolean = anchorNs >= 0L

    fun anchorNs(): Long = anchorNs

    fun reset() {
        anchorNs = -1L
        lastPtsNs = -1L
    }

    fun nextPtsNs(rawTimestampNs: Long, fallbackNowNs: Long): Long {
        val ts = if (rawTimestampNs > 0L) rawTimestampNs else fallbackNowNs
        if (anchorNs < 0L) anchorNs = ts
        var rel = (ts - anchorNs).coerceAtLeast(0L)
        if (rel <= lastPtsNs) {
            rel = lastPtsNs + minStepNs
        }
        lastPtsNs = rel
        return rel
    }
}

/**
 * Pure, testable helper for packing arbitrary YUV_420_888 planes (respecting cropRect,
 * rowStride padding, and pixelStride == 1 [I420] or pixelStride == 2 [NV12/NV21] or arbitrary stride)
 * into tightly packed direct ByteBuffers with ZERO per-frame allocations when scratch is reused.
 * Always produces EXACTLY `planeWidth * planeHeight` bytes, padding truncated rows deterministically.
 */
object YuvPlanePacker {

    enum class SemiPlanarLayout(val shaderMode: Int, val label: String) {
        NONE(0, "planar"),
        NV12(1, "NV12-LA"),
        NV21(2, "NV21-LA")
    }

    /**
     * Checks in O(1) time (32 spread samples, zero allocations) whether U and V planes share
     * a single interleaved semi-planar NV12 (UV) or NV21 (VU) buffer that can be uploaded directly
     * as a `GL_LUMINANCE_ALPHA` texture with ZERO CPU de-interleaving.
     */
    fun detectSemiPlanarLayout(
        uBuf: ByteBuffer, uRowStride: Int, uPixelStride: Int,
        vBuf: ByteBuffer, vRowStride: Int, vPixelStride: Int,
        uvWidth: Int, uvHeight: Int,
        cropLeftUv: Int, cropTopUv: Int
    ): SemiPlanarLayout {
        if (uPixelStride != 2 || vPixelStride != 2 || uRowStride != vRowStride) {
            return SemiPlanarLayout.NONE
        }
        if (uvWidth < 2 || uvHeight < 2 || uRowStride < uvWidth * 2) {
            return SemiPlanarLayout.NONE
        }
        val uBase = uBuf.position()
        val vBase = vBuf.position()
        val uLim = uBuf.limit()
        val vLim = vBuf.limit()
        val lastRowStart = (cropTopUv + uvHeight - 1) * uRowStride + cropLeftUv * 2
        val neededFromStart = lastRowStart + (uvWidth - 1) * 2 + 2
        if (uLim - uBase < neededFromStart - 1 || vLim - vBase < neededFromStart - 1) {
            return SemiPlanarLayout.NONE
        }

        val rowsToProbe = minOf(8, uvHeight)
        val colsToProbe = minOf(4, uvWidth)
        var nv12Match = true
        var nv21Match = true
        var sawNonConst = false

        var checkedNv12Pairs = 0
        var checkedNv21Pairs = 0

        for (ri in 0 until rowsToProbe) {
            val row = cropTopUv + (ri * (uvHeight - 1)) / (rowsToProbe - 1).coerceAtLeast(1)
            for (ci in 0 until colsToProbe) {
                val col = cropLeftUv + (ci * (uvWidth - 1)) / (colsToProbe - 1).coerceAtLeast(1)
                val off = row * uRowStride + col * 2
                val uPos = uBase + off
                val vPos = vBase + off
                if (uPos >= uLim || vPos >= vLim) return SemiPlanarLayout.NONE
                val u0 = uBuf.get(uPos)
                val v0 = vBuf.get(vPos)
                if (u0 != v0) sawNonConst = true
                if (uPos + 1 < uLim) {
                    val u1 = uBuf.get(uPos + 1)
                    if (u1 != v0) nv12Match = false
                    if (u1 != v0 || u1 != u0) sawNonConst = true
                    checkedNv12Pairs++
                }
                if (vPos + 1 < vLim) {
                    val v1 = vBuf.get(vPos + 1)
                    if (v1 != u0) nv21Match = false
                    if (v1 != u0 || v1 != v0) sawNonConst = true
                    checkedNv21Pairs++
                }
                if (!nv12Match && !nv21Match) return SemiPlanarLayout.NONE
            }
        }
        return when {
            nv12Match && checkedNv12Pairs > 0 && (!nv21Match || !sawNonConst) -> SemiPlanarLayout.NV12
            nv21Match && checkedNv21Pairs > 0 -> SemiPlanarLayout.NV21
            else -> SemiPlanarLayout.NONE
        }
    }

    /**
     * Copies interleaved NV12/NV21 chroma directly into a tightly packed `GL_LUMINANCE_ALPHA`
     * direct ByteBuffer (`uvWidth * uvHeight * 2` bytes) using bulk row copies — ZERO de-interleaving!
     */
    fun packSemiPlanarUv(
        src: ByteBuffer,
        uvWidth: Int,
        uvHeight: Int,
        rowStride: Int,
        cropLeftUv: Int,
        cropTopUv: Int,
        dst: ByteBuffer,
        rowScratch: ByteArray,
        padByte: Byte = 128.toByte()
    ) {
        dst.clear()
        val rowBytes = uvWidth * 2
        if (uvWidth <= 0 || uvHeight <= 0 || rowStride < rowBytes) {
            dst.flip()
            return
        }
        val expectedBytes = rowBytes * uvHeight
        val basePos = src.position()
        val limit = src.limit()
        try {
            if (rowStride == rowBytes && cropLeftUv == 0) {
                val start = (basePos + cropTopUv * rowStride).coerceIn(basePos, limit)
                val end = (start + expectedBytes).coerceAtMost(limit)
                src.position(start)
                src.limit(end)
                dst.put(src)
                val missing = expectedBytes - dst.position()
                if (missing > 0) {
                    var rem = missing
                    while (rem > 0) {
                        val chunk = rem.coerceAtMost(rowScratch.size.coerceAtLeast(1))
                        if (rowScratch.isEmpty()) {
                            dst.put(padByte); rem--
                        } else {
                            java.util.Arrays.fill(rowScratch, 0, chunk, padByte)
                            dst.put(rowScratch, 0, chunk)
                            rem -= chunk
                        }
                    }
                }
                dst.flip()
                return
            }

            if (src.isDirect && dst.isDirect) {
                val firstOffset = basePos + cropTopUv * rowStride + cropLeftUv * 2
                val lastEnd = basePos + (cropTopUv + uvHeight - 1) * rowStride + cropLeftUv * 2 + rowBytes
                if (firstOffset >= 0 && lastEnd in firstOffset..limit) {
                    var offset = firstOffset
                    for (row in 0 until uvHeight) {
                        src.limit(offset + rowBytes)
                        src.position(offset)
                        dst.put(src)
                        offset += rowStride
                    }
                } else {
                    for (row in 0 until uvHeight) {
                        val offset = basePos + (cropTopUv + row) * rowStride + cropLeftUv * 2
                        if (offset < 0 || offset >= limit) {
                            val padScratch = if (rowScratch.size >= rowBytes) rowScratch else ByteArray(rowBytes)
                            java.util.Arrays.fill(padScratch, 0, rowBytes, padByte)
                            dst.put(padScratch, 0, rowBytes)
                            continue
                        }
                        val copyLen = rowBytes.coerceAtMost(limit - offset)
                        src.limit(offset + copyLen)
                        src.position(offset)
                        dst.put(src)
                        if (copyLen < rowBytes) {
                            val missing = rowBytes - copyLen
                            val padScratch = if (rowScratch.size >= missing) rowScratch else ByteArray(missing)
                            java.util.Arrays.fill(padScratch, 0, missing, padByte)
                            dst.put(padScratch, 0, missing)
                        }
                    }
                }
                dst.flip()
                return
            }

            val scratch = if (rowScratch.size >= rowBytes) rowScratch else ByteArray(rowBytes)
            for (row in 0 until uvHeight) {
                val offset = basePos + (cropTopUv + row) * rowStride + cropLeftUv * 2
                if (offset < 0 || offset >= limit) {
                    java.util.Arrays.fill(scratch, 0, rowBytes, padByte)
                    dst.put(scratch, 0, rowBytes)
                    continue
                }
                val copyLen = rowBytes.coerceAtMost(limit - offset)
                src.position(offset)
                src.get(scratch, 0, copyLen)
                if (copyLen < rowBytes) {
                    java.util.Arrays.fill(scratch, copyLen, rowBytes, padByte)
                }
                dst.put(scratch, 0, rowBytes)
            }
            dst.flip()
        } finally {
            src.limit(limit)
            src.position(basePos)
        }
    }

    fun packPlane(
        src: ByteBuffer,
        planeWidth: Int,
        planeHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        cropLeft: Int,
        cropTop: Int,
        dst: ByteBuffer,
        rowScratch: ByteArray,
        padByte: Byte = 0,
        dstRowScratch: ByteArray? = null
    ) {
        dst.clear()
        if (planeWidth <= 0 || planeHeight <= 0 || rowStride <= 0 || pixelStride <= 0) {
            dst.flip()
            return
        }
        val expectedBytes = planeWidth * planeHeight
        // Android camera U/V planes can be slices into the same interleaved chroma buffer.
        // Their ByteBuffer.position() may differ (often by one byte); preserve and restore it.
        val basePosition = src.position()
        val limit = src.limit()
        val srcBuf = src
        try {
            if (pixelStride == 1 && rowStride == planeWidth && cropLeft == 0) {
                val start = (basePosition + cropTop * rowStride).coerceIn(basePosition, limit)
                val end = (start + expectedBytes).coerceAtMost(limit)
                srcBuf.position(start)
                srcBuf.limit(end)
                dst.put(srcBuf)
                val missing = expectedBytes - dst.position()
                if (missing > 0) {
                    var rem = missing
                    while (rem > 0) {
                        val chunk = rem.coerceAtMost(rowScratch.size.coerceAtLeast(1))
                        if (rowScratch.isEmpty()) {
                            dst.put(padByte)
                            rem--
                        } else {
                            java.util.Arrays.fill(rowScratch, 0, chunk, padByte)
                            dst.put(rowScratch, 0, chunk)
                            rem -= chunk
                        }
                    }
                }
                dst.flip()
                return
            }

            val span = (planeWidth - 1) * pixelStride + 1
            val scratch = if (rowScratch.size >= maxOf(planeWidth, span)) {
                rowScratch
            } else {
                ByteArray(maxOf(planeWidth, span))
            }

            if (pixelStride == 1) {
                if (srcBuf.isDirect && dst.isDirect) {
                    val firstOffset = basePosition + cropTop * rowStride + cropLeft
                    val lastEnd = basePosition + (cropTop + planeHeight - 1) * rowStride + cropLeft + planeWidth
                    if (firstOffset >= 0 && lastEnd in firstOffset..limit) {
                        var offset = firstOffset
                        for (row in 0 until planeHeight) {
                            srcBuf.limit(offset + planeWidth)
                            srcBuf.position(offset)
                            dst.put(srcBuf)
                            offset += rowStride
                        }
                    } else {
                        for (row in 0 until planeHeight) {
                            val offset = basePosition + (cropTop + row) * rowStride + cropLeft
                            if (offset < 0 || offset >= limit) {
                                java.util.Arrays.fill(scratch, 0, planeWidth, padByte)
                                dst.put(scratch, 0, planeWidth)
                                continue
                            }
                            val copyLen = planeWidth.coerceAtMost(limit - offset)
                            srcBuf.limit(offset + copyLen)
                            srcBuf.position(offset)
                            dst.put(srcBuf)
                            if (copyLen < planeWidth) {
                                val missing = planeWidth - copyLen
                                java.util.Arrays.fill(scratch, 0, missing, padByte)
                                dst.put(scratch, 0, missing)
                            }
                        }
                    }
                    dst.flip()
                    return
                }
                for (row in 0 until planeHeight) {
                    val offset = basePosition + (cropTop + row) * rowStride + cropLeft
                    if (offset < 0 || offset >= limit) {
                        java.util.Arrays.fill(scratch, 0, planeWidth, padByte)
                        dst.put(scratch, 0, planeWidth)
                        continue
                    }
                    val copyLen = planeWidth.coerceAtMost(limit - offset)
                    srcBuf.position(offset)
                    srcBuf.get(scratch, 0, copyLen)
                    if (copyLen < planeWidth) {
                        java.util.Arrays.fill(scratch, copyLen, planeWidth, padByte)
                    }
                    dst.put(scratch, 0, planeWidth)
                }
                dst.flip()
                return
            }

        // Semi-planar or arbitrary pixelStride (e.g. NV12 / NV21 U/V planes with pixelStride == 2).
        // Batch each row into a heap ByteArray and issue ONE bulk dst.put() per row instead of
        // millions of individual byte-by-byte JNI ByteBuffer.put() calls!
        val outRow = if (dstRowScratch != null && dstRowScratch.size >= planeWidth) {
            dstRowScratch
        } else {
            ByteArray(planeWidth)
        }
        for (row in 0 until planeHeight) {
            val rowStart = basePosition + (cropTop + row) * rowStride + cropLeft * pixelStride
            if (rowStart < 0 || rowStart >= limit) {
                java.util.Arrays.fill(outRow, 0, planeWidth, padByte)
                dst.put(outRow, 0, planeWidth)
                continue
            }
            val readable = span.coerceAtMost(limit - rowStart)
            srcBuf.position(rowStart)
            srcBuf.get(scratch, 0, readable)

            var col = 0
            var srcIdx = 0
            while (col < planeWidth) {
                outRow[col] = if (srcIdx < readable) scratch[srcIdx] else padByte
                col++
                srcIdx += pixelStride
            }
            dst.put(outRow, 0, planeWidth)
        }
        dst.flip()
        } finally {
            src.limit(limit)
            src.position(basePosition)
        }
    }
}

/**
 * REAL YUV_420_888 GPU-Accelerated Video Processing & Encoding Pipeline:
 *
 *   Camera Sensor -> YUV_420_888 ImageProxy / Image
 *     -> Zero-Bitmap reusable direct ByteBuffer plane packing (rowStride, pixelStride, cropRect aware)
 *     -> OpenGL ES 2.0 Y/U/V GL_LUMINANCE (or NV12/NV21 GL_LUMINANCE_ALPHA) textures
 *     -> GLSL direct GPU YUV->RGB conversion (full-range BT.709, optional low-light lift,
 *        optional EIS+ gyro warp, Log curve, and 3D LUT sampling)
 *     -> Single-pass directly to MediaCodec AVC/HEVC Input Surface when Portrait effects are off,
 *        or FBO + bokeh/beauty blit pass when Portrait effects are enabled
 *     -> Synchronized AudioRecord + AAC MediaCodec
 *     -> MediaMuxer -> MediaStore MP4 (with orientationHint matching camera rotation)
 *
 * Threading & Backpressure:
 * - Dedicated HandlerThread owns EGL14 context, GL textures/FBOs, MediaCodec video encoder, and MediaMuxer.
 * - Bounded 1-in-flight / latest-frame reusable slot pool prevents memory growth and never blocks preview.
 * - Every submitted ImageProxy / Image is guaranteed to be closed in a `finally` block.
 */
class CustomVideoPipeline(private val context: Context) {

    private val tag = "[YUV_PIPELINE]"
    private data class PendingEncodedSample(
        val isVideo: Boolean,
        val presentationTimeUs: Long,
        val flags: Int,
        val bytes: ByteArray
    )

    private class YuvFrameSlot {
        var yBuf: ByteBuffer = ByteBuffer.allocateDirect(0)
        var uBuf: ByteBuffer = ByteBuffer.allocateDirect(0)
        var vBuf: ByteBuffer = ByteBuffer.allocateDirect(0)
        var uvBuf: ByteBuffer = ByteBuffer.allocateDirect(0)
        var rowScratch: ByteArray = ByteArray(0)
        var dstRowScratch: ByteArray = ByteArray(0)
        var uvLayout: YuvPlanePacker.SemiPlanarLayout = YuvPlanePacker.SemiPlanarLayout.NONE
        var colorMatrixMode: Int = 0 // 0 = BT.709, 1 = BT.601
        var colorRangeLimited: Int = 0 // 0 = FULL, 1 = LIMITED
        var width: Int = 0
        var height: Int = 0
        // Camera timestamp is retained for MP4 PTS; realtimeAtIngestNs anchors each lens's
        // isolated EisClockSynchronizer without cross-lens epoch corruption.
        var timestampNs: Long = 0L
        var motionTimestampNs: Long = 0L
        var realtimeAtIngestNs: Long = 0L
        var rotationDegrees: Int = 0
        var rawWidth: Int = 0
        var rawHeight: Int = 0
        var yRowStride: Int = 0
        var uRowStride: Int = 0
        var uPixelStride: Int = 0
        var vRowStride: Int = 0
        var vPixelStride: Int = 0
        var exposureTimeNs: Long = 0L
        var rollingShutterSkewNs: Long = 0L
        var sequenceId: Long = 0L
        var lensKey: String = ""
        var lensGeneration: Long = 0L
        var ingestStartNs: Long = 0L
        var packDurationNs: Long = 0L

        fun ensureCapacity(w: Int, h: Int, maxRowSpan: Int, needSemiPlanar: Boolean = false) {
            val yCap = w * h
            val cCap = (w / 2) * (h / 2)
            if (yBuf.capacity() < yCap) yBuf = ByteBuffer.allocateDirect(yCap).order(ByteOrder.nativeOrder())
            if (needSemiPlanar) {
                val uvCap = cCap * 2
                if (uvBuf.capacity() < uvCap) uvBuf = ByteBuffer.allocateDirect(uvCap).order(ByteOrder.nativeOrder())
            } else {
                if (uBuf.capacity() < cCap) uBuf = ByteBuffer.allocateDirect(cCap).order(ByteOrder.nativeOrder())
                if (vBuf.capacity() < cCap) vBuf = ByteBuffer.allocateDirect(cCap).order(ByteOrder.nativeOrder())
            }
            if (rowScratch.size < maxRowSpan) rowScratch = ByteArray(maxRowSpan)
            if (dstRowScratch.size < w) dstRowScratch = ByteArray(w)
            width = w
            height = h
        }
    }

    private val isRecording = AtomicBoolean(false)
    private val isStopping = AtomicBoolean(false)
    private val glReady = AtomicBoolean(false)
    private val processScheduled = AtomicBoolean(false)

    // Bounded lock-free triple-buffered reusable slot pool:
    // - writeSlot is owned EXCLUSIVELY by Camera2 ingest thread (packs OUTSIDE slotLock!)
    // - pendingSlot holds at most ONE latest unrendered frame (swapped in O(1) under slotLock)
    // - renderSlot is owned EXCLUSIVELY by GL thread (uploads/renders OUTSIDE slotLock!)
    private val slotLock = Any()
    private var writeSlot = YuvFrameSlot()
    private var pendingSlot: YuvFrameSlot? = null
    private var renderSlot = YuvFrameSlot()

    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null
    private var videoDrainThread: HandlerThread? = null
    private var videoDrainHandler: Handler? = null
    private val videoDrainPending = AtomicBoolean(false)
    private var audioThread: Thread? = null

    // Pre-allocated BufferInfo instances eliminate per-frame GC churn during 4K recording.
    private val videoBufferInfo = MediaCodec.BufferInfo()
    private val videoSampleInfo = MediaCodec.BufferInfo()
    private val audioBufferInfo = MediaCodec.BufferInfo()
    private val audioSampleInfo = MediaCodec.BufferInfo()
    private val pendingFlushSampleInfo = MediaCodec.BufferInfo()
    private val metricsTracker = VideoFrameMetricsTracker()
    private val runtimeMem by lazy { Runtime.getRuntime() }

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglConfig: EGLConfig? = null
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private val isTransitioningToRecord = AtomicBoolean(false)
    @Volatile private var previewOnly: Boolean = false
    private var previewOutputWidth: Int = 0
    private var previewOutputHeight: Int = 0

    private var videoEncoder: MediaCodec? = null
    private var audioEncoder: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var muxer: MediaMuxer? = null
    private var outputPfd: ParcelFileDescriptor? = null
    private var outputUri: Uri? = null
    private var encoderCodecName: String = "unknown"

    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var muxerStarted = false
    private val muxerLock = Any()
    // Some devices deliver AAC output format later than AVC (or never, if AudioRecord fails).
    // Keep early encoded packets until tracks are known instead of silently discarding the GOP.
    private val pendingMuxerSamples = ArrayDeque<PendingEncodedSample>()
    @Volatile private var audioFormatFallbackRunnable: Runnable? = null
    private val maxPendingMuxerSamples = 90

    private var encoderInputSurface: Surface? = null
    @Volatile private var gyroTrackerForEis: GyroMotionTracker? = null
    @Volatile private var gyroEisEnabled: Boolean = false
    @Volatile private var eisFocalLengthPx: Float = 0f
    @Volatile private var eisSensorOrientationDeg: Int = 90
    @Volatile private var eisZoomRatio: Float = 1.0f
    private val eisClockSync = EisClockSynchronizer(timestampSourceRealtime = false)
    private val eisEngine = EisStabilizerEngine()
    private val eisLookahead = EisLookaheadStabilizer(EisLookaheadStabilizer.DEFAULT_LOOKAHEAD_FRAMES)
    private val dualLensEisCoordinator = DualLensEisCoordinator(EisLookaheadStabilizer.DEFAULT_LOOKAHEAD_FRAMES)
    private val transitionEngine = SeamlessLensTransitionEngine()
    private val transitionScratch = SeamlessTransitionState()
    private val thermalGovernor = ThermalAndMemoryAdaptiveGovernor()
    @Volatile private var prewarmedSwitchActive: Boolean = false
    @Volatile private var lastSwitchedFromLensKey: String = ""
    @Volatile private var lastBackgroundPrewarmLogMs: Long = 0L
    private val activeLensGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var cachedUvLayoutKey: String = ""
    @Volatile private var cachedUvLayout: YuvPlanePacker.SemiPlanarLayout = YuvPlanePacker.SemiPlanarLayout.NONE
    private var cachedUvLensKey: String = ""
    private var cachedUvW: Int = -1
    private var cachedUvH: Int = -1
    private var cachedURowStride: Int = -1
    private var cachedUPixStride: Int = -1
    private var cachedVRowStride: Int = -1
    private var cachedVPixStride: Int = -1
    private var cachedCropL: Int = -1
    private var cachedCropT: Int = -1
    private val uvLayoutCache = java.util.concurrent.ConcurrentHashMap<String, YuvPlanePacker.SemiPlanarLayout>(4)
    private var lastCalScratch: PerLensEisCalibration? = null
    @Volatile private var prewarmStandbyWidth: Int = 0
    @Volatile private var prewarmStandbyHeight: Int = 0
    private var standbyTexPrewarmed: Boolean = false
    // Lightweight switch-window frame-pacing diagnostics (no quality/FPS side effects)
    @Volatile private var switchCommitWallNs: Long = 0L
    @Volatile private var awaitingFirstPostSwitchFrame: Boolean = false
    @Volatile private var lastSwitchFirstFrameGapMs: Float = 0f
    @Volatile private var lastSwitchPeakGpuMs: Float = 0f
    @Volatile private var switchWindowFramesRemaining: Int = 0
    @Volatile private var switchStaleDrops: Long = 0L
    @Volatile private var switchWindowDrops: Long = 0L
    val eisDiagnostics = EisDiagnosticsHolder()
    private val pendingEisReset = AtomicBoolean(false)
    private val lookaheadSlots = ArrayDeque<YuvFrameSlot>()
    private var frameSequenceCounter = 0L
    private var lastTransformMismatchCount = 0L
    private var lastMatchedFrameOk = true
    private var lastActiveLookaheadDepth = EisLookaheadStabilizer.DEFAULT_LOOKAHEAD_FRAMES
    private var lastAvgGpuMsForDiag = 0f
    private var lastPeakGpuMsForDiag = 0f
    private var lastAvgTotalMsForDiag = 0f
    private var lastRenderedRollingShutterSkewNs = 0L
    private var lastRenderedLensGeneration = -1L
    private var lastRenderedLensFrameTimestampNs = 0L
    private var activeRenderFrameTimestampNs = 0L
    @Volatile private var eisLastTransform: EisFrameTransform = EisFrameTransform()

    fun updateOisTelemetry(telemetry: OisRuntimeTelemetry) {
        eisDiagnostics.updateOisTelemetry(telemetry)
    }

    /**
     * Records standby sensor YUV dimensions before streaming so 4K staging buffers and GL
     * texture storage can be pre-allocated once instead of stalling during the first switch.
     */
    fun prewarmStandbyYuvDimensions(width: Int, height: Int) {
        val sw = (width and -2).coerceAtLeast(0)
        val sh = (height and -2).coerceAtLeast(0)
        prewarmStandbyWidth = sw
        prewarmStandbyHeight = sh
        standbyTexPrewarmed = false
    }

    private class YuvTextureSet(
        var width: Int,
        var height: Int,
        var useSemiPlanar: Boolean,
        val yTexId: Int,
        val uTexId: Int,
        val vTexId: Int,
        val uvPackedTexId: Int,
        var uvPackedWidth: Int = 0,
        var uvPackedHeight: Int = 0,
        var lastUsedSeq: Long = 0L
    )

    // Separate GL_TEXTURE_2D planes for genuine YUV_420_888 upload.
    // Maintaining up to 2 sets avoids mid-recording 4K glTexImage2D reallocations when
    // Main and Ultra-Wide lenses deliver differing resolutions or semi-planar layouts.
    private val yuvTexIds = IntArray(3)
    private var uvPackedTexId = 0
    private val yuvTextureSetPool = ArrayList<YuvTextureSet>(2)
    private var activeYuvTexSet: YuvTextureSet? = null
    private var yuvTexPoolSeq: Long = 0L
    private var yuvTexWidth = 0
    private var yuvTexHeight = 0
    private var yuvTexSemiPlanar = false
    private var uvPackedTexWidth = 0
    private var uvPackedTexHeight = 0

    // Primary uncropped, unrotated processing FBO sized to the true camera input buffer
    private val fboIds = IntArray(1)
    private val fboTexIds = IntArray(1)
    private var fboWidth = 0
    private var fboHeight = 0

    // Adaptive aspect-preserving bokeh FBOs (allocated lazily only when Portrait Bokeh is enabled):
    // - bokehFboIds[0]: prep output / smooth near-field premultiplied linear background
    // - bokehFboIds[1]: final resolved sRGB bokeh + coverage
    // - bokehFboIds[2]: horizontal separable pre-blur scratch
    // - bokehHalfFboIds[0..1]: half-res creamy far-field cascade (active only on MEDIUM/HIGH strength)
    private val bokehFboIds = IntArray(3)
    private val bokehTexIds = IntArray(3)
    private val bokehHalfFboIds = IntArray(2)
    private val bokehHalfTexIds = IntArray(2)
    private var bokehTexWidth = 0
    private var bokehTexHeight = 0
    private var bokehHalfWidth = 0
    private var bokehHalfHeight = 0
    private var bokehPyramidReady = false
    private var adaptiveBokehMaxSide = PortraitMaskMath.BOKEH_SIDE_HIGH

    private var processProgram = 0
    private var bokehBlurHProgram = 0
    private var bokehSepProgram = 0
    private var bokehBlurVProgram = 0
    private var blitProgram = 0
    private var fusedProgram = 0
    private var fastCopyProgram = 0
    private var cPosLoc = -1
    private var cTexLoc = -1
    private var cTexUniform = -1
    private var cRotationUniform = -1
    private var cCropScaleUniform = -1
    private var cMirrorXUniform = -1
    private var cMirrorYUniform = -1
    private var vertexBuffer: FloatBuffer? = null
    private var yuvTexCoordBuffer: FloatBuffer? = null
    private var screenTexCoordBuffer: FloatBuffer? = null

    // Uniform/attrib locations cached after link
    private var pPosLoc = -1
    private var pYuvTexLoc = -1
    private var pScreenTexLoc = -1
    private var pYTexUniform = -1
    private var pUTexUniform = -1
    private var pVTexUniform = -1
    private var pUvTexUniform = -1
    private var pUvPackedModeUniform = -1
    private var pColorRangeLimitedUniform = -1
    private var pEisOffsetUniform = -1
    private var pEisZoomInvUniform = -1
    private var pEisRotUniform = -1
    private var pEisRowOffsetUniform = -1
    private var pEisRowRotUniform = -1
    private var pEisRigidUniform = -1
    private var pFrameSizeUniform = -1
    private var pRotationUniform = -1
    private var pCropScaleUniform = -1

    private var bhPosLoc = -1
    private var bhTexLoc = -1
    private var bhSceneTexUniform = -1
    private var bhMaskTexUniform = -1
    private var bhMaskRotUniform = -1
    private var bhMaskMirrorUniform = -1
    private var bhBokehStyleUniform = -1
    private var bhPrepStrengthUniform = -1
    private var bhSrcTexelSizeUniform = -1
    private var bhEisOffsetUniform = -1
    private var bhEisZoomInvUniform = -1
    private var bhEisRotUniform = -1
    private var bhEisRowOffsetUniform = -1
    private var bhEisRowRotUniform = -1
    private var bhEisRigidUniform = -1
    private var bhFrameSizeUniform = -1

    private var bsPosLoc = -1
    private var bsTexLoc = -1
    private var bsTexUniform = -1
    private var bsStepUniform = -1

    private var bvPosLoc = -1
    private var bvTexLoc = -1
    private var bvSceneTexUniform = -1
    private var bvFarTexUniform = -1
    private var bvMaskTexUniform = -1
    private var bvTexelSizeUniform = -1
    private var bvMaskRotUniform = -1
    private var bvMaskMirrorUniform = -1
    private var bvBokehLevelUniform = -1
    private var bvBokehStyleUniform = -1
    private var bvUseFarFieldUniform = -1
    private var bvEisOffsetUniform = -1
    private var bvEisZoomInvUniform = -1
    private var bvEisRotUniform = -1
    private var bvEisRowOffsetUniform = -1
    private var bvEisRowRotUniform = -1
    private var bvEisRigidUniform = -1
    private var bvFrameSizeUniform = -1

    private var bPosLoc = -1
    private var bTexLoc = -1
    private var bTexUniform = -1
    private var bBokehTexUniform = -1
    private var bLutTexUniform = -1
    private var bLogModeUniform = -1
    private var bUseBt2020Uniform = -1
    private var bLutEnabledUniform = -1
    private var bLutIntensityUniform = -1
    private var bLutSizeUniform = -1
    private var bLutMaxIdxUniform = -1
    private var bLutInvSizeUniform = -1
    private var bLutInvAtlasWUniform = -1
    private var bBeautyLevelUniform = -1
    private var bBokehLevelUniform = -1
    private var bBokehStyleUniform = -1
    private var bBokehReadyUniform = -1
    private var bTexelSizeUniform = -1
    private var bMaskTexUniform = -1
    private var bMaskValidUniform = -1
    private var bMaskConfidenceUniform = -1
    private var bMaskRotUniform = -1
    private var bMaskMirrorUniform = -1
    private var bEisOffsetUniform = -1
    private var bEisZoomInvUniform = -1
    private var bEisRotUniform = -1
    private var bEisRowOffsetUniform = -1
    private var bEisRowRotUniform = -1
    private var bEisRigidUniform = -1
    private var bFrameSizeUniform = -1
    private var bMirrorXUniform = -1
    private var bMirrorYUniform = -1
    private var bCropScaleUniform = -1
    private var bEditEnabledUniform = -1
    private var bEditContrastUniform = -1
    private var bEditShadowContrastUniform = -1
    private var bEditTonalityUniform = -1
    private var bEditShadowsUniform = -1
    private var bEditHighlightsUniform = -1
    private var bEditSharpnessUniform = -1
    private var bEditNoiseReductionUniform = -1
    private var bEditSaturationUniform = -1
    private var bEditWarmthUniform = -1
    private var bAutoShadowRecoveryUniform = -1
    private var bAutoShadowCeilingUniform = -1
    private var bAutoHighlightGuardUniform = -1
    private var bAutoShadowNoiseGuardUniform = -1
    private var bAutoLocalContrastMixUniform = -1
    private var bPdrStrengthUniform = -1
    private var bPdrReliefGainUniform = -1
    private var bPdrTextureGainUniform = -1
    private var bPdrChromaConstancyUniform = -1
    private var bPdrNoiseFloorUniform = -1
    private var bPdrShadowAnchorUniform = -1
    private var bPdrHighlightCharUniform = -1
    private var bPdrNoiseGuardUniform = -1
    private var bPdrScenePivotUniform = -1
    private var bTransitionScaleUniform = -1
    private var bTransitionGainUniform = -1
    private var bTransitionRgbGainUniform = -1
    private var bAdaptEdgeScaleUniform = -1
    private var bAdaptMicroGainUniform = -1
    private var bAdaptCardRadiusUniform = -1
    private var bAdaptDiagRadiusUniform = -1
    private var bAdaptCoringUniform = -1
    private var bAdaptHaloLimitUniform = -1
    private var bAdaptSliderHaloExtraUniform = -1
    private var bAdaptNrTextureGuardUniform = -1

    // Fused single-pass YUV -> Optional Low-Light Lift -> Log -> 3D LUT shader locations
    private var fPosLoc = -1
    private var fYuvTexLoc = -1
    private var fYTexUniform = -1
    private var fUTexUniform = -1
    private var fVTexUniform = -1
    private var fUvTexUniform = -1
    private var fUvPackedModeUniform = -1
    private var fColorMatrixModeUniform = -1
    private var fColorRangeLimitedUniform = -1
    private var fEisOffsetUniform = -1
    private var fEisZoomInvUniform = -1
    private var fEisRotUniform = -1
    private var fEisRowOffsetUniform = -1
    private var fEisRowRotUniform = -1
    private var fEisRigidUniform = -1
    private var fFrameSizeUniform = -1
    private var fRotationUniform = -1
    private var fCropScaleUniform = -1
    private var fMirrorXUniform = -1
    private var fMirrorYUniform = -1
    private var fLutTexUniform = -1
    private var fLogModeUniform = -1
    private var fUseBt2020Uniform = -1
    private var fLutEnabledUniform = -1
    private var fLutIntensityUniform = -1
    private var fLutSizeUniform = -1
    private var fLutMaxIdxUniform = -1
    private var fLutInvSizeUniform = -1
    private var fLutInvAtlasWUniform = -1
    private var fEditEnabledUniform = -1
    private var fEditContrastUniform = -1
    private var fEditShadowContrastUniform = -1
    private var fEditTonalityUniform = -1
    private var fEditShadowsUniform = -1
    private var fEditHighlightsUniform = -1
    private var fEditSharpnessUniform = -1
    private var fEditNoiseReductionUniform = -1
    private var fEditSaturationUniform = -1
    private var fEditWarmthUniform = -1
    private var fAutoShadowRecoveryUniform = -1
    private var fAutoShadowCeilingUniform = -1
    private var fAutoHighlightGuardUniform = -1
    private var fAutoShadowNoiseGuardUniform = -1
    private var fAutoLocalContrastMixUniform = -1
    private var fPdrStrengthUniform = -1
    private var fPdrReliefGainUniform = -1
    private var fPdrTextureGainUniform = -1
    private var fPdrChromaConstancyUniform = -1
    private var fPdrNoiseFloorUniform = -1
    private var fPdrShadowAnchorUniform = -1
    private var fPdrHighlightCharUniform = -1
    private var fPdrNoiseGuardUniform = -1
    private var fPdrScenePivotUniform = -1
    private var fTransitionScaleUniform = -1
    private var fTransitionGainUniform = -1
    private var fTransitionRgbGainUniform = -1
    private var fAdaptEdgeScaleUniform = -1
    private var fAdaptMicroGainUniform = -1
    private var fAdaptCardRadiusUniform = -1
    private var fAdaptDiagRadiusUniform = -1
    private var fAdaptCoringUniform = -1
    private var fAdaptHaloLimitUniform = -1
    private var fAdaptSliderHaloExtraUniform = -1
    private var fAdaptNrTextureGuardUniform = -1

    private var lutTexId = 0
    private var lutTexSize = 2
    private var maskTexId = 0
    private var uploadedMaskSeq = -1L
    private var uploadedMaskRotDeg = 0
    private var uploadedMaskMirrorX = false
    private var uploadedMaskLensKey = ""
    private var uploadedMaskTimestampNs = 0L
    private var uploadedMaskTexW = PortraitMaskMath.MODEL_INPUT_SIZE
    private var uploadedMaskTexH = PortraitMaskMath.MODEL_INPUT_SIZE
    private var hasUploadedMask = false
    private var currentMaskConfidence = 1.0f
    private var maskByteBuffer: ByteBuffer? = null
    private val pendingMaskRef = java.util.concurrent.atomic.AtomicReference<PortraitMaskFrame?>(null)
    @Volatile private var portraitAiEngine: PortraitAiEngine? = null
    private var activePortraitEngineLabel: String = "none"
    private var portraitDiagFrames = 0L
    private var loggedFirstPortraitMask = false
    @Volatile private var activeIsFrontCamera: Boolean = false
    @Volatile private var activeMirrorPreview: Boolean = false
    private var activeLogProfile: LogProfile = LogProfile.OFF
    private var activeUseBt2020: Boolean = false
    private var activeBitDepth: Int = 8
    private var activeColorSpaceLabel: String = "Rec.709"
    private var activeBakedLutName: String? = null
    private var activeBakedLutData: Lut3DData? = null
    private var activeBakedLutIntensity: Float = 1.0f
    @Volatile private var activeBeautyLevel: Float = 0.0f
    @Volatile private var activeBokehLevel: Float = 0.0f
    @Volatile private var activeBokehStyle: PortraitBokehStyle = PortraitBokehStyle.NATURAL
    @Volatile private var activeVideoEdit: VideoEditParams = VideoEditParams.NEUTRAL
    @Volatile private var lastLoggedEditKey: String = ""
    @Volatile var aiSceneSamplingEnabled: Boolean = false
    @Volatile var onSceneFeaturesSampled: ((SceneLightingFeatures) -> Unit)? = null
    @Volatile private var lastSceneSampleMs: Long = 0L
    @Volatile private var aiWbTrimR: Float = 1f
    @Volatile private var aiWbTrimG: Float = 1f
    @Volatile private var aiWbTrimB: Float = 1f

    fun setAiWhiteBalanceTrim(r: Float, g: Float, b: Float) {
        aiWbTrimR = if (r.isFinite()) r.coerceIn(0.80f, 1.25f) else 1f
        aiWbTrimG = if (g.isFinite()) g.coerceIn(0.80f, 1.25f) else 1f
        aiWbTrimB = if (b.isFinite()) b.coerceIn(0.80f, 1.25f) else 1f
    }

    // Adaptive local shadow recovery & multi-region AE metering (shared identically by preview + MP4 encoder)
    private val spatialSceneAnalyzer = SpatialSceneAnalyzer()
    private val adaptiveShadowController = AdaptiveShadowToneController()
    private val perceptualDepthController = PerceptualDepthController()
    private val adaptiveSharpnessController = AdaptiveSharpnessController()
    private val multiRegionAePlanner = MultiRegionAeMeteringPlanner()
    @Volatile private var adaptiveShadowEnabled: Boolean = true
    @Volatile private var perceptualDepthEnabled: Boolean = true
    @Volatile private var adaptiveSharpnessEnabled: Boolean = true
    @Volatile private var hardwareHdrActiveForShadow: Boolean = false
    @Volatile var maxAeRegionsForAutoMetering: Int = 0
    @Volatile var onAutoMeteringRegionsChanged: ((List<NormalizedMeteringRegion>) -> Unit)? = null
    @Volatile private var lastAutoShadowLogMs: Long = 0L
    @Volatile private var lastPdrLogMs: Long = 0L
    @Volatile private var lastAdaptiveSharpLogMs: Long = 0L
    @Volatile private var lastAdaptiveSharpLogKey: String = ""

    private var encoderWidth = 1280
    private var encoderHeight = 720
    private var targetFps = 30
    @Volatile private var orientationHintDegrees = 0
    @Volatile private var previewOutputRotationDegrees = 0
    private var enableAudio = false

    private val ptsTracker = MonotonicPtsTracker()
    private var lastVideoPtsUs = -1L
    private var lastAudioPtsUs = -1L

    private val processedFrames = AtomicLong(0L)
    private val droppedFrames = AtomicLong(0L)
    private val encodedVideoFrames = AtomicLong(0L)
    private val gpuErrorCount = AtomicLong(0L)
    @Volatile private var lastGpuError: String? = null
    @Volatile private var currentStage: YuvPipelineStage = YuvPipelineStage.IDLE
    private var firstFrameWallMs: Long = 0L
    private var activeCameraId: String = ""
    private var activePhysicalId: String? = null
    private var requestedResLabel: String = ""
    private var cameraCharacteristicsForProbe: CameraCharacteristics? = null
    private var bRotationUniform = -1
    private var pColorMatrixModeUniform = -1
    private var activeColorMatrixMode = 0 // 0 = BT.709 full-range, 1 = BT.601 fallback
    private var lastLoggedDataSpaceKey: String? = null
    private var loggedFirstReceived = false
    private var loggedFirstGpuProcessed = false
    private var loggedFirstEncoded = false
    private val finalizedCallbackSent = AtomicBoolean(false)
    private var lastStats: YuvPipelineStats? = null

    private var onSavedCallback: ((Uri, YuvPipelineStats?) -> Unit)? = null
    private var onErrorCallback: ((String) -> Unit)? = null
    private var onStageChangedCallback: ((YuvPipelineStage, String) -> Unit)? = null

    private fun shouldCheckGlError(frameNumber: Long): Boolean =
        frameNumber <= 5L || (frameNumber % thermalGovernor.glErrorCheckInterval() == 0L)

    fun standbyEisMetadataStride(): Int = thermalGovernor.standbyEisMetadataStride()

    fun updateThermalStatus(status: Int) {
        thermalGovernor.updateThermalStatus(status)
    }

    val isActive: Boolean
        get() = isRecording.get()

    val isPreviewing: Boolean
        get() = isRecording.get() && previewOnly

    val isBusy: Boolean
        get() = isRecording.get() || isStopping.get()

    val latestStage: YuvPipelineStage
        get() = currentStage

    private fun reportStage(stage: YuvPipelineStage, detail: String) {
        currentStage = stage
        Log.i(tag, "[STAGE ${stage.stepNumber}/6: ${stage.label}] $detail")
        onStageChangedCallback?.invoke(stage, detail)
    }

    private fun checkGlError(op: String) {
        val err = GLES20.glGetError()
        if (err != GLES20.GL_NO_ERROR) {
            val count = gpuErrorCount.incrementAndGet()
            val msg = "glError 0x${Integer.toHexString(err)} at $op"
            lastGpuError = msg
            if (count <= 5L || count % 60L == 0L) {
                Log.e(tag, "GPU error #$count: $msg")
            }
        }
    }

    /**
     * Prepares EGL14, YUV GLSL shaders, ping-pong FBOs, hardware AVC encoder, AAC audio encoder,
     * and MediaMuxer. Once ready, invokes [onReady] on the GL thread so camera YUV frames can begin.
     */
    @SuppressLint("MissingPermission")
    /**
     * Starts the exact YUV->GPU shader used by recording as a live viewfinder renderer.
     * The EGL window target is a TextureView Surface; no MediaCodec or file is created.
     */
    fun startPreview(
        width: Int,
        height: Int,
        fps: Int,
        previewSurface: Surface,
        previewWidth: Int,
        previewHeight: Int,
        previewRotationDegrees: Int,
        isFrontCamera: Boolean,
        logProfile: LogProfile,
        bakedLutData: Lut3DData?,
        bakedLutName: String?,
        bakedLutIntensity: Float,
        beautyLevel: Float,
        bokehLevel: Float,
        cameraId: String,
        physicalId: String?,
        gyroTracker: GyroMotionTracker?,
        enableGyroEis: Boolean,
        focalLengthPx: Float,
        sensorOrientationDegrees: Int = if (isFrontCamera) 270 else 90,
        isTimestampSourceRealtime: Boolean = false,
        initialZoomRatio: Float = 1.0f,
        portraitEngine: PortraitAiEngine? = null,
        mirrorPreview: Boolean = false,
        bokehStyle: PortraitBokehStyle = PortraitBokehStyle.NATURAL,
        videoEdit: VideoEditParams = VideoEditParams.NEUTRAL,
        onReady: () -> Unit,
        onError: (String) -> Unit
    ) {
        if (isRecording.get() || isStopping.get()) {
            onError("YUV preview renderer is already active")
            return
        }
        encoderWidth = (width and -2).coerceAtLeast(16)
        encoderHeight = (height and -2).coerceAtLeast(16)
        targetFps = fps.coerceIn(24, 60)
        orientationHintDegrees = PreviewTransformMath.normalizeDegrees(previewRotationDegrees)
        previewOutputRotationDegrees = orientationHintDegrees
        enableAudio = false
        activeLogProfile = logProfile
        activeBakedLutData = bakedLutData
        activeBakedLutName = if (bakedLutData != null) bakedLutName else null
        activeBakedLutIntensity = bakedLutIntensity.coerceIn(0f, 1f)
        activeBeautyLevel = beautyLevel.coerceIn(0f, 1f)
        activeBokehLevel = bokehLevel.coerceIn(0f, 1f)
        activeBokehStyle = bokehStyle
        activeVideoEdit = videoEdit
        activeIsFrontCamera = isFrontCamera
        adaptiveSharpnessController.updateUserSharpness(videoEdit.sharpness)
        val startOptics = adaptiveSharpnessController.currentLensOpticsOrDefault(isFrontCamera)
        adaptiveSharpnessController.snapForLensSwitch(
            optics = startOptics,
            zoomRatio = initialZoomRatio,
            width = encoderWidth,
            height = encoderHeight
        )
        activeMirrorPreview = isFrontCamera && mirrorPreview
        portraitAiEngine = portraitEngine
        activePortraitEngineLabel = "none"
        portraitDiagFrames = 0L
        loggedFirstPortraitMask = false
        uploadedMaskSeq = -1L
        uploadedMaskLensKey = ""
        uploadedMaskTimestampNs = 0L
        hasUploadedMask = false
        currentMaskConfidence = 0f
        bokehPyramidReady = false
        adaptiveBokehMaxSide = PortraitMaskMath.BOKEH_SIDE_HIGH
        activeCameraId = cameraId
        activePhysicalId = physicalId
        val previewLensKey = currentLensKey()
        val warmPreviewMask = if (activeBokehLevel > 0.05f) {
            portraitEngine?.latestMaskFrame?.takeIf { it.lensKey == previewLensKey }
        } else null
        pendingMaskRef.set(warmPreviewMask)
        if (activeBokehLevel > 0.05f) {
            portraitEngine?.let {
                it.resetTemporalStateIfLensChanged(previewLensKey)
                it.warmUpAsync()
            }
        }
        activeCameraId = cameraId
        activePhysicalId = physicalId
        requestedResLabel = "Live YUV preview"
        gyroTrackerForEis = gyroTracker
        gyroEisEnabled = enableGyroEis
        eisFocalLengthPx = focalLengthPx.coerceAtLeast(1f)
        eisSensorOrientationDeg = PreviewTransformMath.normalizeDegrees(sensorOrientationDegrees)
        eisZoomRatio = initialZoomRatio.coerceAtLeast(1.0f)
        activeClockSourceRealtime = isTimestampSourceRealtime
        eisClockSync.setTimestampSourceRealtime(isTimestampSourceRealtime)
        resetEisState(preserveCoordinator = false)
        registerActiveLensInCoordinator(encoderWidth, encoderHeight, isTimestampSourceRealtime)
        previewOnly = true
        previewOutputWidth = previewWidth.coerceAtLeast(16)
        previewOutputHeight = previewHeight.coerceAtLeast(16)
        outputUri = null
        onSavedCallback = null
        onErrorCallback = onError
        onStageChangedCallback = null
        isStopping.set(false)
        glReady.set(false)
        processScheduled.set(false)
        loggedFirstReceived = false
        loggedFirstGpuProcessed = false
        loggedFirstEncoded = false
        firstFrameWallMs = 0L
        lastStats = null
        lastGpuError = null
        yuvTexWidth = 0
        yuvTexHeight = 0
        yuvTexSemiPlanar = false
        uvPackedTexWidth = 0
        uvPackedTexHeight = 0
        yuvTextureSetPool.clear()
        activeYuvTexSet = null
        standbyTexPrewarmed = false
        cachedUvW = -1
        lastCalScratch = null
        awaitingFirstPostSwitchFrame = false
        switchWindowFramesRemaining = 0
        fboWidth = 0
        fboHeight = 0
        bokehTexWidth = 0
        bokehTexHeight = 0
        bokehHalfWidth = 0
        bokehHalfHeight = 0
        ptsTracker.reset()
        metricsTracker.reset()
        processedFrames.set(0L)
        droppedFrames.set(0L)
        encodedVideoFrames.set(0L)
        gpuErrorCount.set(0L)
        synchronized(slotLock) { pendingSlot = null }

        val thread = HandlerThread("ProCamYuvLivePreview", Process.THREAD_PRIORITY_URGENT_DISPLAY)
        thread.start()
        glThread = thread
        val handler = Handler(thread.looper)
        glHandler = handler
        handler.post {
            try {
                initEgl(previewSurface)
                initGlResources(encoderWidth, encoderHeight)
                val pw = maxOf(encoderWidth, prewarmStandbyWidth)
                val ph = maxOf(encoderHeight, prewarmStandbyHeight)
                synchronized(slotLock) {
                    writeSlot.ensureCapacity(pw, ph, pw * 2, needSemiPlanar = true)
                    renderSlot.ensureCapacity(pw, ph, pw * 2, needSemiPlanar = true)
                    spareSlot?.ensureCapacity(pw, ph, pw * 2, needSemiPlanar = true)
                }
                isRecording.set(true)
                glReady.set(true)
                Log.i(
                    tag,
                    "Started shared YUV viewfinder renderer input=${encoderWidth}x${encoderHeight} " +
                        "output=${previewOutputWidth}x${previewOutputHeight} fps=$targetFps gyroEis=$gyroEisEnabled"
                )
                onReady()
            } catch (t: Throwable) {
                Log.e(tag, "Failed to initialize YUV live preview renderer", t)
                cleanupInternal()
                onError(t.localizedMessage ?: "YUV preview initialization failed")
            }
        }
    }

    /** Stops preview-only processing without attempting to finalize an MP4. */
    fun stopPreview(onFinished: (() -> Unit)? = null) {
        if (!previewOnly) {
            onFinished?.invoke()
            return
        }
        if (isStopping.getAndSet(true)) {
            onFinished?.invoke()
            return
        }
        isRecording.set(false)
        glReady.set(false)
        val handler = glHandler
        if (handler == null) {
            cleanupInternal()
            onFinished?.invoke()
            return
        }
        handler.post {
            cleanupInternal()
            onFinished?.invoke()
        }
    }

    /**
     * Zero-teardown preview -> recording transition: prepares MediaStore URI, MediaMuxer,
     * MediaCodec encoder + input Surface, and optional AudioRecord/AAC on a background thread
     * while the live viewfinder keeps rendering uninterrupted, then attaches the encoder
     * EGLSurface to the ALREADY-LIVE EGL14 context, shaders, textures, and 4K staging slots.
     *
     * Returns `false` if no live preview EGL context is ready (caller should fall back to
     * `stopPreview()` + `prepareAndStart()`).
     */
    @SuppressLint("MissingPermission")
    fun transitionPreviewToRecording(
        width: Int,
        height: Int,
        fps: Int,
        bitrateBps: Int,
        orientationHint: Int,
        previewRotationDegrees: Int = orientationHint,
        recordAudio: Boolean,
        logProfile: LogProfile = LogProfile.OFF,
        prefer10BitHevc: Boolean = false,
        bakedLutData: Lut3DData? = null,
        bakedLutName: String? = null,
        bakedLutIntensity: Float = 1.0f,
        beautyLevel: Float = 0.0f,
        bokehLevel: Float = 0.0f,
        cameraId: String = "",
        physicalId: String? = null,
        requestedResolutionLabel: String = "",
        cameraCharacteristics: CameraCharacteristics? = null,
        previewWidth: Int = 0,
        previewHeight: Int = 0,
        isFrontCamera: Boolean = false,
        gyroTracker: GyroMotionTracker? = null,
        enableGyroEis: Boolean = false,
        focalLengthPx: Float = 0f,
        sensorOrientationDegrees: Int = if (isFrontCamera) 270 else 90,
        isTimestampSourceRealtime: Boolean = false,
        initialZoomRatio: Float = 1.0f,
        portraitEngine: PortraitAiEngine? = null,
        mirrorPreview: Boolean = false,
        bokehStyle: PortraitBokehStyle = PortraitBokehStyle.NATURAL,
        videoEdit: VideoEditParams = activeVideoEdit,
        onStageChanged: ((YuvPipelineStage, String) -> Unit)? = null,
        onReady: () -> Unit,
        onSaved: (Uri, YuvPipelineStats?) -> Unit,
        onError: (String) -> Unit
    ): Boolean {
        if (!isPreviewing || isStopping.get() || isTransitioningToRecord.get()) return false
        val liveGlHandler = glHandler ?: return false
        if (eglContext == EGL14.EGL_NO_CONTEXT || eglDisplay == EGL14.EGL_NO_DISPLAY || eglConfig == null) {
            return false
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        if (!isTransitioningToRecord.compareAndSet(false, true)) return false

        val reqW = (width and -2).coerceAtLeast(16)
        val reqH = (height and -2).coerceAtLeast(16)
        val reqFps = fps.coerceIn(24, 60)
        val reqOrient = PreviewTransformMath.normalizeDegrees(orientationHint)
        val reqPrevRot = PreviewTransformMath.normalizeDegrees(previewRotationDegrees)

        // Prepare slow binder/codec/audio/storage work OFF the GL thread so live 4K preview
        // continues rendering at full FPS until the encoder surface is ready to attach.
        val setupThread = Thread({
            var newUri: Uri? = null
            var newPfd: ParcelFileDescriptor? = null
            var newMuxer: MediaMuxer? = null
            var newVideoCodec: MediaCodec? = null
            var newEncSurface: Surface? = null
            var newAudioOk = false
            var newAudioRecord: AudioRecord? = null
            var newAudioCodec: MediaCodec? = null
            var newCodecName = "unknown"
            var newBitDepth = 8
            var newUseBt2020 = false
            var newColorSpaceLabel = "Rec.709"
            var newColorMatrixMode = 0
            try {
                if (!isPreviewing || isStopping.get()) {
                    isTransitioningToRecord.set(false)
                    return@Thread
                }
                val uri = createMediaStoreVideoUri()
                newUri = uri
                val pfd = context.contentResolver.openFileDescriptor(uri, "rw")
                    ?: throw IllegalStateException("Cannot open MP4 output descriptor")
                newPfd = pfd
                val mx = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).apply {
                    setOrientationHint(reqOrient)
                }
                newMuxer = mx

                val prevW = encoderWidth
                val prevH = encoderHeight
                val prevFps = targetFps
                encoderWidth = reqW
                encoderHeight = reqH
                targetFps = reqFps
                val codecPair = try {
                    createConfiguredVideoEncoder(
                        bitrateBps = bitrateBps,
                        prefer10BitHevc = prefer10BitHevc,
                        cameraChars = cameraCharacteristics
                    )
                } catch (t: Throwable) {
                    encoderWidth = prevW
                    encoderHeight = prevH
                    targetFps = prevFps
                    throw t
                }
                newVideoCodec = codecPair.first
                newEncSurface = codecPair.second
                newCodecName = encoderCodecName
                newBitDepth = activeBitDepth
                newUseBt2020 = activeUseBt2020
                newColorSpaceLabel = activeColorSpaceLabel
                newColorMatrixMode = activeColorMatrixMode

                // Restore preview color fields until GL-thread commit so live preview stays consistent
                activeBitDepth = 8
                activeUseBt2020 = false
                activeColorSpaceLabel = "Rec.709"
                activeColorMatrixMode = 0

                if (recordAudio) {
                    val sampleRate = 48_000
                    val channelConfig = AudioFormat.CHANNEL_IN_MONO
                    val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig, AudioFormat.ENCODING_PCM_16BIT)
                    val audioBufSize = (minBuf * 2).coerceAtLeast(4096)
                    val aRec = AudioRecord(
                        MediaRecorder.AudioSource.CAMCORDER,
                        sampleRate,
                        channelConfig,
                        AudioFormat.ENCODING_PCM_16BIT,
                        audioBufSize
                    )
                    if (aRec.state == AudioRecord.STATE_INITIALIZED) {
                        val aFmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
                            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, audioBufSize)
                        }
                        val aCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                        aCodec.configure(aFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                        aCodec.start()
                        newAudioRecord = aRec
                        newAudioCodec = aCodec
                        newAudioOk = true
                    } else {
                        runCatching { aRec.release() }
                        Log.w(tag, "AudioRecord not initialized during hot-swap; continuing video-only")
                    }
                }

                val drainThread = HandlerThread("ProCamYuvMuxDrain", Process.THREAD_PRIORITY_MORE_FAVORABLE)
                drainThread.start()
                val drainHandler = Handler(drainThread.looper)

                // Sub-millisecond attach on the already-live GL thread: zero shader recompile,
                // zero texture deletion, zero 4K ByteBuffer reallocation!
                liveGlHandler.post {
                    try {
                        val cfg = eglConfig
                        val encSurf = newEncSurface
                        if (!isPreviewing || isStopping.get() || cfg == null ||
                            eglDisplay == EGL14.EGL_NO_DISPLAY || eglContext == EGL14.EGL_NO_CONTEXT ||
                            encSurf == null
                        ) {
                            throw IllegalStateException("Live preview EGL context closed before recording attach")
                        }
                        val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
                        val newEncEglSurface = EGL14.eglCreateWindowSurface(
                            eglDisplay, cfg, encSurf, surfaceAttribs, 0
                        )
                        check(newEncEglSurface != EGL14.EGL_NO_SURFACE) { "encoder eglCreateWindowSurface failed" }

                        val savedPreviewEglSurface = eglSurface
                        if (!EGL14.eglMakeCurrent(eglDisplay, newEncEglSurface, newEncEglSurface, eglContext)) {
                            EGL14.eglDestroySurface(eglDisplay, newEncEglSurface)
                            throw IllegalStateException("eglMakeCurrent(encoder) failed during hot-swap")
                        }

                        // Commit recording surfaces & codecs atomically on GL thread
                        previewEglSurface = savedPreviewEglSurface
                        eglSurface = newEncEglSurface
                        outputUri = newUri
                        outputPfd = newPfd
                        muxer = newMuxer
                        videoEncoder = newVideoCodec
                        encoderInputSurface = encSurf
                        encoderCodecName = newCodecName
                        audioRecord = newAudioRecord
                        audioEncoder = newAudioCodec
                        enableAudio = newAudioOk
                        videoDrainThread = drainThread
                        videoDrainHandler = drainHandler
                        videoDrainPending.set(false)

                        activeBitDepth = newBitDepth
                        activeUseBt2020 = newUseBt2020
                        activeColorSpaceLabel = newColorSpaceLabel
                        activeColorMatrixMode = newColorMatrixMode

                        encoderWidth = reqW
                        encoderHeight = reqH
                        targetFps = reqFps
                        orientationHintDegrees = reqOrient
                        previewOutputRotationDegrees = reqPrevRot
                        activeLogProfile = logProfile
                        val lutChanged = (bakedLutData !== activeBakedLutData) || (bakedLutName != activeBakedLutName)
                        activeBakedLutData = bakedLutData
                        activeBakedLutName = if (bakedLutData != null) bakedLutName else null
                        activeBakedLutIntensity = bakedLutIntensity.coerceIn(0f, 1f)
                        if (lutChanged && lutTexId != 0) {
                            val lutToUpload = bakedLutData ?: BuiltInLuts.generateIdentity(size = 2)
                            val atlasBuf = lutToUpload.packTo2DAtlasRgba8()
                            GLES20.glActiveTexture(VideoTextureUnits.glTextureEnum(VideoTextureUnits.LUT_3D))
                            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTexId)
                            GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
                            GLES20.glTexImage2D(
                                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA,
                                lutToUpload.size * lutToUpload.size, lutToUpload.size,
                                0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, atlasBuf
                            )
                            lutTexSize = lutToUpload.size
                        }
                        activeBeautyLevel = beautyLevel.coerceIn(0f, 1f)
                        activeBokehLevel = bokehLevel.coerceIn(0f, 1f)
                        activeBokehStyle = bokehStyle
                        activeVideoEdit = videoEdit
                        activeIsFrontCamera = isFrontCamera
                        activeMirrorPreview = isFrontCamera && mirrorPreview
                        portraitAiEngine = portraitEngine
                        activeCameraId = cameraId
                        activePhysicalId = physicalId
                        requestedResLabel = requestedResolutionLabel
                        cameraCharacteristicsForProbe = cameraCharacteristics
                        gyroTrackerForEis = gyroTracker
                        gyroEisEnabled = enableGyroEis
                        eisFocalLengthPx = focalLengthPx.coerceAtLeast(1f)
                        eisSensorOrientationDeg = PreviewTransformMath.normalizeDegrees(sensorOrientationDegrees)
                        eisZoomRatio = initialZoomRatio.coerceAtLeast(1.0f)
                        adaptiveSharpnessController.updateUserSharpness(videoEdit.sharpness)
                        adaptiveSharpnessController.updateResolution(encoderWidth, encoderHeight)
                        adaptiveSharpnessController.updateZoom(eisZoomRatio)
                        activeClockSourceRealtime = isTimestampSourceRealtime
                        eisClockSync.setTimestampSourceRealtime(isTimestampSourceRealtime)
                        val recordLensKey = currentLensKey()
                        val keepWarmEis = enableGyroEis &&
                            dualLensEisCoordinator.activeLensKey == recordLensKey &&
                            dualLensEisCoordinator.activeState()?.isPrewarmed == true
                        resetEisState(preserveCoordinator = keepWarmEis)
                        registerActiveLensInCoordinator(encoderWidth, encoderHeight, isTimestampSourceRealtime)
                        if (previewWidth > 0) previewOutputWidth = previewWidth
                        if (previewHeight > 0) previewOutputHeight = previewHeight
                        onStageChangedCallback = onStageChanged
                        onSavedCallback = onSaved
                        onErrorCallback = onError

                        finalizedCallbackSent.set(false)
                        loggedFirstReceived = false
                        loggedFirstGpuProcessed = false
                        loggedFirstEncoded = false
                        firstFrameWallMs = 0L
                        lastStats = null
                        lastGpuError = null
                        ptsTracker.reset()
                        metricsTracker.reset()
                        lastVideoPtsUs = -1L
                        lastAudioPtsUs = -1L
                        processedFrames.set(0L)
                        droppedFrames.set(0L)
                        encodedVideoFrames.set(0L)
                        gpuErrorCount.set(0L)
                        videoTrackIndex = -1
                        audioTrackIndex = -1
                        muxerStarted = false
                        audioFormatFallbackRunnable?.let { glHandler?.removeCallbacks(it) }
                        audioFormatFallbackRunnable = null
                        synchronized(muxerLock) { pendingMuxerSamples.clear() }

                        previewOnly = false
                        isTransitioningToRecord.set(false)
                        if (enableAudio) startAudioPump()

                        reportStage(
                            YuvPipelineStage.INITIALIZED,
                            "[HOT_SWAP] camId=$activeCameraId physId=${activePhysicalId ?: "none"} " +
                                "requested=${requestedResLabel.ifEmpty { "${encoderWidth}x${encoderHeight}" }} " +
                                "encoder=${encoderWidth}x${encoderHeight}@${targetFps}fps " +
                                "orientHint=$orientationHintDegrees previewRotation=$previewOutputRotationDegrees " +
                                "bitrate=$bitrateBps audio=$enableAudio color=$activeColorSpaceLabel/${activeBitDepth}b " +
                                "codec=$encoderCodecName"
                        )
                        onReady()
                    } catch (t: Throwable) {
                        Log.e(tag, "Hot-swap GL attach failed; keeping live preview intact", t)
                        drainThread.quitSafely()
                        runCatching { newAudioRecord?.release() }
                        runCatching { newAudioCodec?.stop(); newAudioCodec?.release() }
                        runCatching { newVideoCodec?.stop(); newVideoCodec?.release() }
                        runCatching { newEncSurface?.release() }
                        runCatching { newMuxer?.release() }
                        runCatching { newPfd?.close() }
                        newUri?.let { runCatching { context.contentResolver.delete(it, null, null) } }
                        isTransitioningToRecord.set(false)
                        onError(t.localizedMessage ?: "Failed to start recording from live preview")
                    }
                }
            } catch (t: Throwable) {
                Log.e(tag, "Hot-swap recording setup failed; keeping live preview intact", t)
                runCatching { newAudioRecord?.release() }
                runCatching { newAudioCodec?.stop(); newAudioCodec?.release() }
                runCatching { newVideoCodec?.stop(); newVideoCodec?.release() }
                runCatching { newEncSurface?.release() }
                runCatching { newMuxer?.release() }
                runCatching { newPfd?.close() }
                newUri?.let { runCatching { context.contentResolver.delete(it, null, null) } }
                isTransitioningToRecord.set(false)
                onError(t.localizedMessage ?: "Failed to prepare recording encoder")
            }
        }, "ProCamYuvRecSetup")
        setupThread.start()
        return true
    }

    /** Updates preview orientation and mirroring live (e.g. device rotation or mirror toggle). */
    fun updatePreviewOrientation(orientationHint: Int, mirrorPreview: Boolean) {
        val norm = PreviewTransformMath.normalizeDegrees(orientationHint)
        if (previewOnly) {
            // In preview-only mode there is no muxer metadata, so the live orientation can
            // follow display rotation. During recording, keep the orientation locked to the
            // value already written into MP4 metadata; changing only the preview would make
            // the live viewfinder diverge from the saved clip when the device is rotated.
            orientationHintDegrees = norm
            previewOutputRotationDegrees = norm
        }
        activeMirrorPreview = activeIsFrontCamera && mirrorPreview
    }

    /** Updates the live preview window dimensions after a TextureView size change. */
    fun updatePreviewSize(width: Int, height: Int) {
        previewOutputWidth = width.coerceAtLeast(16)
        previewOutputHeight = height.coerceAtLeast(16)
    }

    /**
     * Lock-free live update for the floating Video Edit sliders (contrast, shadow contrast,
     * tonality, shadows, highlights, sharpness, saturation, warmth). Applies directly in the
     * shared GPU shaders so live preview and recorded MP4 stay identical with zero rebind.
     */
    fun updateVideoEdit(params: VideoEditParams) {
        activeVideoEdit = params
        adaptiveSharpnessController.updateUserSharpness(params.sharpness)
        val key = "${(params.sharpness * 100f).toInt()}_${(params.noiseReduction * 100f).toInt()}_${params.isActive}"
        if (key != lastLoggedEditKey) {
            lastLoggedEditKey = key
            Log.i(
                "[VIDEO_EDIT]",
                "Live GPU update: enabled=${params.isActive} " +
                    "sharpness=${(params.sharpness * 100f).toInt()} " +
                    "noiseReduction=${(params.noiseReduction * 100f).toInt()}"
            )
        }
    }

    /** Configures adaptive local shadow recovery without resetting the active GL/recording pipeline. */
    fun setAdaptiveShadowConfig(enabled: Boolean, hardwareHdrActive: Boolean = false) {
        adaptiveShadowEnabled = enabled
        hardwareHdrActiveForShadow = hardwareHdrActive
        if (!enabled) {
            adaptiveShadowController.reset()
            multiRegionAePlanner.reset()
            onAutoMeteringRegionsChanged?.invoke(emptyList())
        }
    }

    /** Configures the Perceptual Differential Relief (PDR) layer without altering user settings. */
    fun setPerceptualDepthEnabled(enabled: Boolean) {
        perceptualDepthEnabled = enabled
        if (!enabled) {
            perceptualDepthController.reset()
        }
    }

    /** Configures the Intelligent Adaptive Sharpness & Detail Engine without resetting GL/recording. */
    fun setAdaptiveSharpnessEnabled(enabled: Boolean) {
        adaptiveSharpnessEnabled = enabled
        if (!enabled) {
            adaptiveSharpnessController.reset()
        }
    }

    /** Updates optical metadata for the active video lens (UW / Main / Tele / Front). */
    fun updateAdaptiveLensOptics(optics: AdaptiveLensOptics) {
        adaptiveSharpnessController.updateLensOptics(optics)
    }

    /** Forwards real Camera2 ISO/exposure/AE state so shadow recovery, PDR, and sharpness stay noise-aware. */
    fun updateSensorExposureMetadata(iso: Int, exposureTimeNs: Long, aeState: Int = 0) {
        adaptiveShadowController.updateSensorMetadata(iso = iso, exposureTimeNs = exposureTimeNs, aeState = aeState)
        perceptualDepthController.updateSensorMetadata(iso = iso, exposureTimeNs = exposureTimeNs, aeState = aeState)
        adaptiveSharpnessController.updateSensorMetadata(iso = iso, exposureTimeNs = exposureTimeNs, aeState = aeState)
    }

    /** Current adaptive local shadow recovery parameters (exposed for diagnostics and verification). */
    fun currentAdaptiveShadowParams(): AdaptiveShadowToneParams =
        if (adaptiveShadowEnabled) adaptiveShadowController.currentParams else AdaptiveShadowToneParams.NEUTRAL

    /** Current perceptual depth preservation parameters (exposed for diagnostics and verification). */
    fun currentPerceptualDepthParams(): PerceptualDepthParams =
        if (perceptualDepthEnabled) perceptualDepthController.currentParams else PerceptualDepthParams.NEUTRAL

    /** Current adaptive video sharpness parameters (exposed for diagnostics and verification). */
    fun currentAdaptiveSharpnessParams(): AdaptiveSharpnessParams =
        if (adaptiveSharpnessEnabled) adaptiveSharpnessController.currentParams else AdaptiveSharpnessParams.NEUTRAL_PASSTHROUGH

    /**
     * Lock-free live update for Portrait Face Beauty, bokeh blur strength, and bokeh style.
     * Avoids tearing down the Camera2 session or GL context while dragging sliders.
     */
    fun updatePortraitEffects(
        beautyLevel: Float,
        bokehLevel: Float,
        bokehStyle: PortraitBokehStyle,
        portraitEngine: PortraitAiEngine? = portraitAiEngine
    ) {
        val prevBokeh = activeBokehLevel
        activeBeautyLevel = beautyLevel.coerceIn(0f, 1f)
        val clampedBokeh = bokehLevel.coerceIn(0f, 1f)
        activeBokehLevel = clampedBokeh
        activeBokehStyle = bokehStyle
        if (portraitEngine != null) {
            portraitAiEngine = portraitEngine
        }
        if (clampedBokeh > 0.05f && portraitAiEngine != null) {
            if (prevBokeh <= 0.05f) {
                val lk = currentLensKey()
                val warmMask = portraitAiEngine?.latestMaskFrame?.takeIf { it.lensKey == lk }
                pendingMaskRef.set(warmMask)
                uploadedMaskSeq = -1L
                hasUploadedMask = false
                loggedFirstPortraitMask = false
                portraitAiEngine?.let {
                    it.resetTemporalStateIfLensChanged(lk)
                    it.warmUpAsync()
                }
            }
        } else {
            pendingMaskRef.set(null)
            hasUploadedMask = false
            currentMaskConfidence = 0f
            bokehPyramidReady = false
        }
    }

    private fun currentLensKey(): String =
        PortraitMaskMath.videoLensKey(activeCameraId, activePhysicalId, activeIsFrontCamera)

    /**
     * Synchronizes active lens identity after an instant Camera2 rear-lens handoff so
     * Portrait Video mask freshness validation never rejects masks due to a stale lensKey.
     */
    fun updateActiveLens(cameraId: String, physicalId: String?, isFrontCamera: Boolean) {
        val prevKey = currentLensKey()
        activeCameraId = cameraId
        activePhysicalId = physicalId
        activeIsFrontCamera = isFrontCamera
        val nextKey = currentLensKey()
        if (nextKey != prevKey && activeBokehLevel > 0.05f) {
            pendingMaskRef.set(null)
            uploadedMaskSeq = -1L
            uploadedMaskLensKey = ""
            uploadedMaskTimestampNs = 0L
            hasUploadedMask = false
            currentMaskConfidence = 0f
            bokehPyramidReady = false
            loggedFirstPortraitMask = false
            portraitAiEngine?.resetTemporalState(nextKey)
            Log.i("[PORTRAIT_VIDEO]", "Switched active lens key $prevKey -> $nextKey; reset portrait temporal mask")
        }
    }

    /** Updates gyro EIS+ enabled state live without recreating the camera or GL session. */
    fun updateEisEnabled(enabled: Boolean, tracker: GyroMotionTracker?) {
        gyroTrackerForEis = tracker
        gyroEisEnabled = enabled
    }

    /** Updates live digital zoom ratio so gyro EIS+ scales angular pixel shifts accurately. */
    fun updateEisZoomRatio(zoomRatio: Float) {
        if (zoomRatio.isFinite() && zoomRatio > 0f) {
            val safeZoom = zoomRatio.coerceAtLeast(1.0f)
            eisZoomRatio = safeZoom
            adaptiveSharpnessController.updateZoom(safeZoom)
        }
    }

    /** Updates active sensor calibration after a full session change (resets EIS+ state). */
    fun updateEisLensMetadata(
        focalLengthPx: Float,
        sensorOrientationDegrees: Int,
        isFrontCamera: Boolean,
        isTimestampSourceRealtime: Boolean
    ) {
        eisFocalLengthPx = focalLengthPx.coerceAtLeast(1f)
        eisSensorOrientationDeg = PreviewTransformMath.normalizeDegrees(sensorOrientationDegrees)
        activeIsFrontCamera = isFrontCamera
        activeClockSourceRealtime = isTimestampSourceRealtime
        eisClockSync.setTimestampSourceRealtime(isTimestampSourceRealtime)
        resetEisState(preserveCoordinator = false)
        registerActiveLensInCoordinator(encoderWidth, encoderHeight, isTimestampSourceRealtime)
    }

    /**
     * Continuously pre-warms the background (standby) lens's independent EIS+ stabilizer using
     * lightweight CaptureResult metadata and live gyro integration — ZERO 4K pixel copies!
     * Ensures the incoming lens already has a full lookahead window ready before switching.
     */
    fun ingestBackgroundLensMetadata(
        lensKey: String,
        frameTimestampNs: Long,
        exposureTimeNs: Long,
        rollingShutterSkewNs: Long,
        sensorOrientationDeg: Int,
        isFrontCamera: Boolean,
        isTimestampSourceRealtime: Boolean,
        focalLength35mmEquiv: Int,
        standbyZoomRatio: Float = 1.0f,
        lensInfo: DetectedLensInfo? = null
    ) {
        if (!gyroEisEnabled) return
        val tracker = gyroTrackerForEis ?: return
        if (!tracker.isActive) return
        val refWidth = if (encoderWidth > 0) encoderWidth else 1920
        val refHeight = if (encoderHeight > 0) encoderHeight else 1080
        val focalPx = if (lensInfo != null) {
            OpticalCalibrationMath.computeFocalLengthPx(lensInfo, refWidth, refHeight)
        } else {
            (refWidth * focalLength35mmEquiv.coerceIn(12, 200) / 36f).coerceAtLeast(1f)
        }
        val safeStandbyZoom = if (standbyZoomRatio.isFinite() && standbyZoomRatio > 0f) {
            standbyZoomRatio.coerceAtLeast(1.0f)
        } else 1.0f
        val cal = PerLensEisCalibration(
            lensKey = lensKey,
            focalLengthPx = focalPx,
            sensorOrientationDeg = PreviewTransformMath.normalizeDegrees(sensorOrientationDeg),
            isFrontCamera = isFrontCamera,
            isTimestampSourceRealtime = isTimestampSourceRealtime,
            width = refWidth,
            height = refHeight,
            zoomRatio = safeStandbyZoom
        )
        dualLensEisCoordinator.registerLens(cal)
        val depth = effectiveLookaheadDepth(refWidth, refHeight)
        val warmed = dualLensEisCoordinator.ingestBackgroundFrameMetadata(
            lensKey = lensKey,
            frameTimestampNs = frameTimestampNs,
            exposureTimeNs = exposureTimeNs,
            rollingShutterSkewNs = rollingShutterSkewNs,
            sensorElapsedRealtimeNs = SystemClock.elapsedRealtimeNanos(),
            integrateSignedFn = { fromNs, toNs, outDeltaRad ->
                tracker.integrateSignedInterval(fromNs, toNs, outDeltaRad)
            },
            targetDepth = depth
        )
        if (warmed) {
            val nowMs = SystemClock.uptimeMillis()
            if (nowMs - lastBackgroundPrewarmLogMs >= 5000L) {
                lastBackgroundPrewarmLogMs = nowMs
                val st = dualLensEisCoordinator.stateFor(lensKey)
                Log.d(
                    "[EIS+]",
                    "Standby EIS+ warm lens=$lensKey prewarmed=${st?.prewarmedFrames ?: 0} " +
                        "queue=${st?.lookahead?.pendingEmitCount ?: 0} ready=${st?.isPrewarmed == true}"
                )
            }
        }
    }

    /**
     * Switches instantaneously to a pre-warmed lens in O(1) WITHOUT calling [resetEisState].
     * Eliminates the ~7-frame stabilization delay by keeping the incoming lens's independent
     * gyro pose history, rolling-shutter deltas, and crop state alive across the handoff.
     *
     * Also triggers the shared 300 ms optical settle + exposure/WB gain matching curve used
     * by the encoded MP4 shader pipeline so the recorded file matches the seamless preview.
     */
    internal fun switchToPrewarmedLens(
        cameraId: String,
        physicalId: String?,
        isFrontCamera: Boolean,
        focalLengthPx: Float,
        sensorOrientationDegrees: Int,
        isTimestampSourceRealtime: Boolean,
        zoomRatio: Float,
        fromEquivalentZoom: Float = 1.0f,
        toEquivalentZoom: Float = 1.0f,
        fromTiming: PerLensTimingRing? = null,
        toTiming: PerLensTimingRing? = null,
        lensOptics: AdaptiveLensOptics? = null
    ): Boolean {
        val prevKey = currentLensKey()
        lastSwitchedFromLensKey = prevKey
        activeLensGeneration.incrementAndGet()
        cachedUvLayoutKey = ""
        cachedUvW = -1
        switchCommitWallNs = System.nanoTime()
        awaitingFirstPostSwitchFrame = true
        lastSwitchFirstFrameGapMs = 0f
        lastSwitchPeakGpuMs = 0f
        switchWindowFramesRemaining = 15
        switchStaleDrops = 0L
        switchWindowDrops = 0L
        updateActiveLens(cameraId, physicalId, isFrontCamera)
        val nextKey = currentLensKey()
        // Drop any queued frame captured on the previous lens so the first rendered frame
        // after handoff is guaranteed to come from the destination sensor with matching crop.
        synchronized(slotLock) {
            val stalePending = pendingSlot
            if (stalePending != null) {
                pendingSlot = null
                recycledSlotQueue.addLast(stalePending)
                switchStaleDrops++
            }
            while (lookaheadSlots.isNotEmpty()) {
                recycledSlotQueue.addLast(lookaheadSlots.removeFirst())
            }
        }

        eisFocalLengthPx = focalLengthPx.coerceAtLeast(1f)
        eisSensorOrientationDeg = PreviewTransformMath.normalizeDegrees(sensorOrientationDegrees)
        activeIsFrontCamera = isFrontCamera
        activeClockSourceRealtime = isTimestampSourceRealtime
        eisZoomRatio = if (zoomRatio.isFinite() && zoomRatio > 0f) zoomRatio.coerceAtLeast(1.0f) else eisZoomRatio
        eisClockSync.setTimestampSourceRealtime(isTimestampSourceRealtime)
        adaptiveSharpnessController.snapForLensSwitch(
            optics = lensOptics ?: AdaptiveLensOptics.fromFocalLength(
                eqFocalLength35mm = null,
                isFrontCamera = isFrontCamera,
                isUltraWideHint = !isFrontCamera && toEquivalentZoom in 0.1f..0.85f,
                isTelephotoHint = false
            ),
            zoomRatio = eisZoomRatio,
            width = encoderWidth.coerceAtLeast(16),
            height = encoderHeight.coerceAtLeast(16)
        )

        val targetCal = PerLensEisCalibration(
            lensKey = nextKey,
            focalLengthPx = eisFocalLengthPx,
            sensorOrientationDeg = eisSensorOrientationDeg,
            isFrontCamera = isFrontCamera,
            isTimestampSourceRealtime = isTimestampSourceRealtime,
            width = encoderWidth.coerceAtLeast(16),
            height = encoderHeight.coerceAtLeast(16),
            zoomRatio = eisZoomRatio
        )
        val isWarm = dualLensEisCoordinator.switchActiveLens(targetCal)
        prewarmedSwitchActive = isWarm
        transitionEngine.trigger(
            fromEquivalentZoom = fromEquivalentZoom,
            toEquivalentZoom = toEquivalentZoom,
            fromTiming = fromTiming,
            toTiming = toTiming,
            animateScale = false,
            awaitFirstFrame = true
        )
        Log.i(
            "[EIS+]",
            "Instant lens handoff $prevKey -> $nextKey warm=$isWarm " +
                "switchUs=${dualLensEisCoordinator.lastSwitchElapsedNs / 1_000L} " +
                "seamless=${dualLensEisCoordinator.seamlessSwitchCount} cold=${dualLensEisCoordinator.coldSwitchCount}"
        )
        return isWarm
    }

    private fun resetEisState(preserveCoordinator: Boolean = false) {
        if (!preserveCoordinator) {
            prewarmedSwitchActive = false
            transitionEngine.cancel()
            dualLensEisCoordinator.resetAll()
        } else {
            val active = dualLensEisCoordinator.activeState()
            prewarmedSwitchActive = active?.isPrewarmed == true
            transitionEngine.cancel()
        }
        eisClockSync.reset()
        eisEngine.reset()
        eisLastTransform.setIdentity()
        if (Thread.currentThread() === glThread || !isRecording.get()) {
            eisLookahead.reset()
            synchronized(slotLock) {
                while (lookaheadSlots.isNotEmpty()) {
                    recycledSlotQueue.addLast(lookaheadSlots.removeFirst())
                }
            }
            frameSequenceCounter = 0L
            lastTransformMismatchCount = 0L
            lastMatchedFrameOk = true
            lastRenderedRollingShutterSkewNs = 0L
            pendingEisReset.set(false)
        } else {
            pendingEisReset.set(true)
        }
    }

    private fun effectiveLookaheadDepth(width: Int, height: Int): Int {
        val isUhd = width.toLong() * height.toLong() >= 3840L * 2000L
        return if (isUhd && runtimeMem.maxMemory() < 256L * 1024L * 1024L) {
            5
        } else {
            EisLookaheadStabilizer.DEFAULT_LOOKAHEAD_FRAMES
        }
    }

    private fun buildEisConfig(width: Int, height: Int): EisConfig = EisConfig(
        width = width,
        height = height,
        sensorOrientationDegrees = eisSensorOrientationDeg,
        isFrontCamera = activeIsFrontCamera,
        focalLengthPx = eisFocalLengthPx,
        zoomRatio = eisZoomRatio
    )

    private fun uploadEisMeshUniforms(
        offsetLoc: Int,
        zoomInvLoc: Int,
        rotLoc: Int,
        rowOffsetLoc: Int,
        rowRotLoc: Int,
        rigidModeLoc: Int,
        eis: EisFrameTransform
    ) {
        if (offsetLoc >= 0) GLES20.glUniform2f(offsetLoc, eis.offsetU, eis.offsetV)
        if (zoomInvLoc >= 0) GLES20.glUniform1f(zoomInvLoc, eis.zoomInv)
        if (rotLoc >= 0) GLES20.glUniform2f(rotLoc, eis.cosRoll, eis.sinRoll)
        val isRigid = !eis.mesh.rollingShutterActive
        if (rigidModeLoc >= 0) GLES20.glUniform1f(rigidModeLoc, if (isRigid) 1f else 0f)
        if (!isRigid) {
            if (rowOffsetLoc >= 0) {
                GLES20.glUniform2fv(rowOffsetLoc, EisRowMeshTransform.KNOT_COUNT, eis.mesh.rowOffsets, 0)
            }
            if (rowRotLoc >= 0) {
                GLES20.glUniform2fv(rowRotLoc, EisRowMeshTransform.KNOT_COUNT, eis.mesh.rowRots, 0)
            }
        }
    }

    @Volatile private var activeClockSourceRealtime: Boolean = false

    private fun registerActiveLensInCoordinator(
        width: Int,
        height: Int,
        isTimestampSourceRealtime: Boolean = activeClockSourceRealtime
    ): PerLensEisCalibration {
        val cal = PerLensEisCalibration(
            lensKey = currentLensKey(),
            focalLengthPx = eisFocalLengthPx.coerceAtLeast(1f),
            sensorOrientationDeg = eisSensorOrientationDeg,
            isFrontCamera = activeIsFrontCamera,
            isTimestampSourceRealtime = isTimestampSourceRealtime,
            width = width.coerceAtLeast(16),
            height = height.coerceAtLeast(16),
            zoomRatio = eisZoomRatio.coerceAtLeast(1.0f)
        )
        dualLensEisCoordinator.setActiveLens(cal)
        return cal
    }

    private fun publishEisDiagnosticsSnapshot(
        frame: YuvFrameSlot,
        eis: EisFrameTransform,
        processedCount: Long
    ) {
        val tracker = gyroTrackerForEis
        val gyroActive = tracker != null && tracker.isActive
        val activeState = dualLensEisCoordinator.activeState()
        val standbyPair = dualLensEisCoordinator.standbyState()
        val activeClock = activeState?.clockSync ?: eisClockSync
        val activeLookahead = activeState?.lookahead ?: eisLookahead
        val isUhd = frame.width.toLong() * frame.height.toLong() >= 3840L * 2000L
        val (activeStatus, activeFailure) = dualLensEisCoordinator.statusForLens(
            state = activeState,
            eisEnabled = gyroEisEnabled,
            gyroActive = gyroActive,
            focalLengthPx = eisFocalLengthPx
        )
        val standbyLabel = standbyPair?.first ?: "—"
        val standbyStatus = if (standbyPair == null) {
            "UNAVAILABLE"
        } else {
            val sbState = standbyPair.second
            val sbFocal = sbState.calibration?.focalLengthPx ?: 0f
            dualLensEisCoordinator.statusForLens(
                state = sbState,
                eisEnabled = gyroEisEnabled,
                gyroActive = gyroActive,
                focalLengthPx = sbFocal
            ).first.let { if (sbState.isPrewarmed && it == "WARMING") "WARM" else it }
        }
        val lensLabel = if (!activePhysicalId.isNullOrBlank()) {
            "cam${activeCameraId}/phys${activePhysicalId}"
        } else if (activeCameraId.isNotBlank()) {
            "cam${activeCameraId}"
        } else {
            "—"
        }
        val syncStatus = when {
            !gyroEisEnabled -> "OFF"
            !gyroActive -> "NO_GYRO"
            eis.holding -> "HOLDING"
            activeClock.isRealtimeSource -> "SYNCED_RT"
            else -> "SYNCED_BRIDGE"
        }
        val rollDeg = Math.toDegrees(eis.rollRadians.toDouble()).toFloat()
        val magPx = kotlin.math.hypot(eis.rawCorrectionPxX, eis.rawCorrectionPxY)
        eisDiagnostics.publish(
            EisDiagnosticsSnapshot(
                timestampMs = System.currentTimeMillis(),
                eisEnabled = gyroEisEnabled,
                activeLensLabel = lensLabel,
                resolutionLabel = "${frame.width}x${frame.height}",
                targetFps = targetFps,
                isFrontCamera = activeIsFrontCamera,
                sensorOrientationDeg = eisSensorOrientationDeg,
                actualGyroHz = tracker?.estimatedHz ?: 0f,
                gyroSensorType = tracker?.sensorTypeName ?: "unavailable",
                gyroSampleCount = tracker?.sampleCount ?: 0,
                gyroGapCount = tracker?.gyroGapCount ?: 0L,
                maxGyroGapMs = tracker?.maxGyroGapMs ?: 0f,
                missingGyroIntervalCount = activeLookahead.missingGyroIntervals,
                gyroDuplicateCount = tracker?.duplicateSampleCount ?: 0L,
                gyroOutOfOrderCount = tracker?.outOfOrderSampleCount ?: 0L,
                syncStatus = syncStatus,
                cameraTimestampGapLastMs = activeClock.lastCameraGapMs,
                cameraTimestampGapMaxMs = activeClock.maxCameraGapMs,
                cameraDuplicateCount = activeClock.duplicateFrameCount + activeLookahead.duplicateFrames,
                cameraOutOfOrderCount = activeClock.outOfOrderFrameCount + activeLookahead.outOfOrderFrames,
                frameToTransformMatchOk = activeState?.lastMatchedFrameOk ?: lastMatchedFrameOk,
                lastTransformMismatchCount = activeState?.transformMismatchCount ?: lastTransformMismatchCount,
                lookaheadDepth = lastActiveLookaheadDepth,
                lookaheadQueueSize = activeLookahead.pendingEmitCount,
                lookaheadCapacity = activeLookahead.lookaheadFrames,
                lookaheadFlushedFrames = activeLookahead.flushedFrames,
                transformActive = eis.active,
                transformHolding = eis.holding,
                transformMagnitudePx = magPx,
                transformOffsetPxX = eis.rawCorrectionPxX,
                transformOffsetPxY = eis.rawCorrectionPxY,
                transformRollDeg = rollDeg,
                cropZoom = eis.cropZoom,
                rollingShutterEnabled = eis.mesh.rollingShutterActive,
                rollingShutterSkewMs = lastRenderedRollingShutterSkewNs / 1_000_000f,
                rollingShutterRows = EisRowMeshTransform.ROW_BANDS,
                rollingShutterMaxRowDeltaPx = eis.mesh.maxRowDeltaPx,
                framesProcessed = processedCount,
                framesDropped = droppedFrames.get(),
                framesHeld = activeLookahead.heldFrames + eisEngine.heldFrames,
                framesRecovered = activeLookahead.recoveredFrames,
                avgGpuProcessMs = lastAvgGpuMsForDiag,
                peakGpuProcessMs = lastPeakGpuMsForDiag,
                avgTotalFrameMs = lastAvgTotalMsForDiag,
                activeLensEisStatus = activeStatus,
                activeLensFailureReason = activeFailure,
                standbyLensLabel = standbyLabel,
                standbyLensEisStatus = standbyStatus,
                standbyLensWarmFrames = standbyPair?.second?.prewarmedFrames ?: 0L,
                dualLensSwitchCount = dualLensEisCoordinator.seamlessSwitchCount,
                dualLensColdSwitchCount = dualLensEisCoordinator.coldSwitchCount,
                zeroDelay4kMode = isUhd
            )
        )
    }

    private fun calculateEisTransform(
        motionTimestampNs: Long,
        width: Int,
        height: Int
    ): EisFrameTransform {
        val tracker = gyroTrackerForEis
        if (!gyroEisEnabled || tracker == null || !tracker.isActive || eisFocalLengthPx <= 1f) {
            return eisEngine.updateDisabled(immediate = false)
        }
        val config = buildEisConfig(width, height)
        return eisEngine.update(motionTimestampNs, config) { fromNs, toNs, outDeltaRad ->
            tracker.integrateInterval(fromNs, toNs, outDeltaRad)
        }
    }

    fun prepareAndStart(
        width: Int,
        height: Int,
        fps: Int,
        bitrateBps: Int,
        orientationHint: Int,
        previewRotationDegrees: Int = orientationHint,
        recordAudio: Boolean,
        logProfile: LogProfile = LogProfile.OFF,
        prefer10BitHevc: Boolean = false,
        bakedLutData: Lut3DData? = null,
        bakedLutName: String? = null,
        bakedLutIntensity: Float = 1.0f,
        beautyLevel: Float = 0.0f,
        bokehLevel: Float = 0.0f,
        cameraId: String = "",
        physicalId: String? = null,
        requestedResolutionLabel: String = "",
        cameraCharacteristics: CameraCharacteristics? = null,
        previewSurface: Surface? = null,
        previewWidth: Int = 0,
        previewHeight: Int = 0,
        isFrontCamera: Boolean = false,
        gyroTracker: GyroMotionTracker? = null,
        enableGyroEis: Boolean = false,
        focalLengthPx: Float = 0f,
        sensorOrientationDegrees: Int = if (isFrontCamera) 270 else 90,
        isTimestampSourceRealtime: Boolean = false,
        initialZoomRatio: Float = 1.0f,
        portraitEngine: PortraitAiEngine? = null,
        mirrorPreview: Boolean = false,
        bokehStyle: PortraitBokehStyle = PortraitBokehStyle.NATURAL,
        videoEdit: VideoEditParams = activeVideoEdit,
        onStageChanged: ((YuvPipelineStage, String) -> Unit)? = null,
        onReady: () -> Unit,
        onSaved: (Uri, YuvPipelineStats?) -> Unit,
        onError: (String) -> Unit
    ) {
        if (isRecording.get() || isStopping.get()) {
            Log.w(tag, "prepareAndStart rejected: pipeline busy (recording=${isRecording.get()} stopping=${isStopping.get()})")
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            onError("YUV MediaMuxer pipeline requires Android 8.0+ (API 26)")
            return
        }

        encoderWidth = (width and -2).coerceAtLeast(16)
        encoderHeight = (height and -2).coerceAtLeast(16)
        targetFps = fps.coerceIn(24, 60)
        orientationHintDegrees = PreviewTransformMath.normalizeDegrees(orientationHint)
        previewOutputRotationDegrees = PreviewTransformMath.normalizeDegrees(previewRotationDegrees)
        enableAudio = recordAudio
        activeLogProfile = logProfile
        activeBakedLutData = bakedLutData
        activeBakedLutName = if (bakedLutData != null) bakedLutName else null
        activeBakedLutIntensity = bakedLutIntensity.coerceIn(0f, 1f)
        activeBeautyLevel = beautyLevel.coerceIn(0f, 1f)
        activeBokehLevel = bokehLevel.coerceIn(0f, 1f)
        activeBokehStyle = bokehStyle
        activeVideoEdit = videoEdit
        activeIsFrontCamera = isFrontCamera
        adaptiveSharpnessController.updateUserSharpness(videoEdit.sharpness)
        val recordOptics = adaptiveSharpnessController.currentLensOpticsOrDefault(isFrontCamera)
        adaptiveSharpnessController.snapForLensSwitch(
            optics = recordOptics,
            zoomRatio = initialZoomRatio,
            width = encoderWidth,
            height = encoderHeight
        )
        activeMirrorPreview = isFrontCamera && mirrorPreview
        portraitAiEngine = portraitEngine
        activePortraitEngineLabel = "none"
        portraitDiagFrames = 0L
        loggedFirstPortraitMask = false
        uploadedMaskSeq = -1L
        uploadedMaskLensKey = ""
        uploadedMaskTimestampNs = 0L
        hasUploadedMask = false
        currentMaskConfidence = 0f
        bokehPyramidReady = false
        adaptiveBokehMaxSide = PortraitMaskMath.BOKEH_SIDE_HIGH
        activeCameraId = cameraId
        activePhysicalId = physicalId
        val recordLensKey = currentLensKey()
        val warmRecordMask = if (activeBokehLevel > 0.05f) {
            portraitEngine?.latestMaskFrame?.takeIf { it.lensKey == recordLensKey }
        } else null
        pendingMaskRef.set(warmRecordMask)
        if (activeBokehLevel > 0.05f) {
            portraitEngine?.let {
                it.resetTemporalStateIfLensChanged(recordLensKey)
                it.warmUpAsync()
            }
        }
        activeCameraId = cameraId
        activePhysicalId = physicalId
        requestedResLabel = requestedResolutionLabel
        cameraCharacteristicsForProbe = cameraCharacteristics
        gyroTrackerForEis = gyroTracker
        gyroEisEnabled = enableGyroEis
        eisFocalLengthPx = focalLengthPx.coerceAtLeast(1f)
        eisSensorOrientationDeg = PreviewTransformMath.normalizeDegrees(sensorOrientationDegrees)
        eisZoomRatio = initialZoomRatio.coerceAtLeast(1.0f)
        activeClockSourceRealtime = isTimestampSourceRealtime
        eisClockSync.setTimestampSourceRealtime(isTimestampSourceRealtime)
        cachedUvLayoutKey = ""
        val keepWarmEis = enableGyroEis &&
            dualLensEisCoordinator.activeLensKey == recordLensKey &&
            dualLensEisCoordinator.activeState()?.isPrewarmed == true
        resetEisState(preserveCoordinator = keepWarmEis)
        registerActiveLensInCoordinator(encoderWidth, encoderHeight, isTimestampSourceRealtime)
        previewOnly = false
        previewOutputWidth = previewWidth.coerceAtLeast(0)
        previewOutputHeight = previewHeight.coerceAtLeast(0)
        onStageChangedCallback = onStageChanged
        onSavedCallback = onSaved
        onErrorCallback = onError

        isStopping.set(false)
        glReady.set(false)
        processScheduled.set(false)
        finalizedCallbackSent.set(false)
        loggedFirstReceived = false
        loggedFirstGpuProcessed = false
        loggedFirstEncoded = false
        firstFrameWallMs = 0L
        lastStats = null
        lastGpuError = null
        yuvTexWidth = 0
        yuvTexHeight = 0
        yuvTexSemiPlanar = false
        uvPackedTexWidth = 0
        uvPackedTexHeight = 0
        yuvTextureSetPool.clear()
        activeYuvTexSet = null
        standbyTexPrewarmed = false
        cachedUvW = -1
        lastCalScratch = null
        awaitingFirstPostSwitchFrame = false
        switchWindowFramesRemaining = 0
        fboWidth = 0
        fboHeight = 0
        bokehTexWidth = 0
        bokehTexHeight = 0
        bokehHalfWidth = 0
        bokehHalfHeight = 0
        ptsTracker.reset()
        metricsTracker.reset()
        videoDrainPending.set(false)
        lastVideoPtsUs = -1L
        lastAudioPtsUs = -1L
        processedFrames.set(0L)
        droppedFrames.set(0L)
        encodedVideoFrames.set(0L)
        gpuErrorCount.set(0L)
        videoTrackIndex = -1
        audioTrackIndex = -1
        muxerStarted = false
        audioFormatFallbackRunnable?.let { glHandler?.removeCallbacks(it) }
        audioFormatFallbackRunnable = null
        synchronized(muxerLock) {
            pendingMuxerSamples.clear()
        }
        currentStage = YuvPipelineStage.IDLE
        synchronized(slotLock) {
            pendingSlot = null
        }

        val drainThread = HandlerThread("ProCamYuvMuxDrain", Process.THREAD_PRIORITY_MORE_FAVORABLE)
        drainThread.start()
        videoDrainThread = drainThread
        videoDrainHandler = Handler(drainThread.looper)

        val thread = HandlerThread("ProCamYuvGpuVideo", Process.THREAD_PRIORITY_URGENT_DISPLAY)
        thread.start()
        glThread = thread
        val handler = Handler(thread.looper)
        glHandler = handler

        handler.post {
            try {
                // 1. Create MediaStore MP4 descriptor & muxer
                val uri = createMediaStoreVideoUri()
                outputUri = uri
                val pfd = context.contentResolver.openFileDescriptor(uri, "rw")
                    ?: throw IllegalStateException("Cannot open MP4 output descriptor")
                outputPfd = pfd
                muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).apply {
                    // Encoded pixels stay in the codec's native landscape buffer orientation; the MP4 rotation metadata presents the clip upright.
                    // Keep encoded pixels in the codec's native landscape buffer orientation.
                    // The MP4 container carries the sensor-to-display rotation exactly once.
                    setOrientationHint(orientationHintDegrees)
                }

                // 2. Configure hardware encoder: attempt genuine 10-bit HEVC + BT.2020 when requested & supported,
                //    falling back cleanly to verified 8-bit AVC Rec.709 if the device codec rejects Main10.
                val (vCodec, encSurface) = createConfiguredVideoEncoder(
                    bitrateBps = bitrateBps,
                    prefer10BitHevc = prefer10BitHevc,
                    cameraChars = cameraCharacteristicsForProbe
                )
                videoEncoder = vCodec
                encoderInputSurface = encSurface

                // 3. Configure optional synchronized AAC audio encoder + AudioRecord
                //    If AudioRecord fails to initialize, disable audio cleanly so muxer.start() never deadlocks!
                if (enableAudio) {
                    val audioOk = runCatching { setupAudioEncoder() }.onFailure { err ->
                        Log.w(tag, "Audio setup failed; continuing with video-only MP4 so muxer does not deadlock", err)
                    }.isSuccess
                    if (!audioOk) {
                        runCatching { audioRecord?.release() }; audioRecord = null
                        runCatching { audioEncoder?.stop(); audioEncoder?.release() }; audioEncoder = null
                        enableAudio = false
                    }
                }

                // 4. Initialize EGL14 context bound to MediaCodec input Surface
                initEgl(encSurface, previewSurface, previewOutputWidth, previewOutputHeight)

                // 5. Compile YUV->RGB + bilateral/NR + fused Log/LUT GLSL shaders & allocate single FBO
                initGlResources(encoderWidth, encoderHeight)

                // 6. Pre-allocate bounded YUV staging buffers once per session (including spareSlot
                //    so overlapping 4K frames or Main<->UW switches never allocate ~12.4 MB mid-stream).
                val pw = maxOf(encoderWidth, prewarmStandbyWidth)
                val ph = maxOf(encoderHeight, prewarmStandbyHeight)
                synchronized(slotLock) {
                    writeSlot.ensureCapacity(pw, ph, pw * 2, needSemiPlanar = true)
                    renderSlot.ensureCapacity(pw, ph, pw * 2, needSemiPlanar = true)
                    spareSlot?.ensureCapacity(pw, ph, pw * 2, needSemiPlanar = true)
                }

                isRecording.set(true)
                glReady.set(true)
                if (enableAudio) startAudioPump()

                reportStage(
                    YuvPipelineStage.INITIALIZED,
                    "camId=$activeCameraId physId=${activePhysicalId ?: "none"} " +
                        "requested=${requestedResLabel.ifEmpty { "${encoderWidth}x${encoderHeight}" }} " +
                        "encoder=${encoderWidth}x${encoderHeight}@${targetFps}fps " +
                        "orientHint=$orientationHintDegrees previewRotation=$previewOutputRotationDegrees bitrate=$bitrateBps audio=$enableAudio " +
                        "color=$activeColorSpaceLabel/${activeBitDepth}b matrix=${if (activeColorMatrixMode == 0) "BT.709" else "BT.601"} " +
                        "codec=$encoderCodecName"
                )
                onReady()
            } catch (t: Throwable) {
                reportStage(YuvPipelineStage.FAILED, "Init failed: ${t.localizedMessage ?: t.javaClass.simpleName}")
                Log.e(tag, "Failed to initialize YUV_420_888 GPU video pipeline", t)
                cleanupInternal()
                outputUri?.let { runCatching { context.contentResolver.delete(it, null, null) } }
                if (finalizedCallbackSent.compareAndSet(false, true)) {
                    onError(t.localizedMessage ?: "YUV GPU pipeline initialization failed")
                }
            }
        }
    }

    /**
     * Submits a real CameraX YUV_420_888 [ImageProxy] to the GPU processing thread.
     * ALWAYS closes [image] in a `finally` block so CameraX analyzer buffers never leak.
     */
    fun submitYuvFrame(image: ImageProxy) {
        try {
            if (!isRecording.get() || isStopping.get() || !glReady.get()) return
            if (image.format != ImageFormat.YUV_420_888 || image.planes.size < 3) {
                droppedFrames.incrementAndGet()
                Log.w(tag, "Rejected non-YUV_420_888 ImageProxy: format=${image.format} planes=${image.planes.size}")
                return
            }

            val crop = image.cropRect
            val rawW = image.width
            val rawH = image.height
            val evenCrop = YuvCropCalculator.computeEvenCrop(
                rawWidth = rawW,
                rawHeight = rawH,
                cropLeft = crop.left,
                cropTop = crop.top,
                cropRight = crop.right,
                cropBottom = crop.bottom
            )
            if (evenCrop.width < 2 || evenCrop.height < 2) {
                droppedFrames.incrementAndGet()
                return
            }

            val yPlane = image.planes[0]
            val uPlane = image.planes[1]
            val vPlane = image.planes[2]

            var frameColorMatrixMode = 0
            var frameColorRangeLimited = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val rawImg = image.image
                if (rawImg != null) {
                    val ds = runCatching { rawImg.dataSpace }.getOrDefault(DataSpace.DATASPACE_UNKNOWN)
                    val std = DataSpace.getStandard(ds)
                    val rng = DataSpace.getRange(ds)
                    frameColorMatrixMode = when (std) {
                        DataSpace.STANDARD_BT601_625,
                        DataSpace.STANDARD_BT601_625_UNADJUSTED,
                        DataSpace.STANDARD_BT601_525,
                        DataSpace.STANDARD_BT601_525_UNADJUSTED -> ColorScience.MATRIX_BT601
                        DataSpace.STANDARD_BT2020 -> ColorScience.MATRIX_BT2020
                        else -> ColorScience.MATRIX_BT709
                    }
                    frameColorRangeLimited = when (rng) {
                        DataSpace.RANGE_LIMITED -> ColorScience.RANGE_LIMITED
                        else -> ColorScience.RANGE_FULL
                    }
                }
            }

            enqueuePackedPlanes(
                yBufSrc = yPlane.buffer, yRowStride = yPlane.rowStride, yPixStride = yPlane.pixelStride,
                uBufSrc = uPlane.buffer, uRowStride = uPlane.rowStride, uPixStride = uPlane.pixelStride,
                vBufSrc = vPlane.buffer, vRowStride = vPlane.rowStride, vPixStride = vPlane.pixelStride,
                rawW = rawW, rawH = rawH,
                cropL = evenCrop.left, cropT = evenCrop.top, cropW = evenCrop.width, cropH = evenCrop.height,
                timestampNs = image.imageInfo.timestamp,
                rotationDegrees = image.imageInfo.rotationDegrees,
                realtimeAtIngestNs = SystemClock.elapsedRealtimeNanos(),
                colorMatrixMode = frameColorMatrixMode,
                colorRangeLimited = frameColorRangeLimited
            )
        } catch (t: Throwable) {
            droppedFrames.incrementAndGet()
            Log.e(tag, "Error reading YUV ImageProxy", t)
        } finally {
            image.close()
        }
    }

    /**
     * Submits a real native Camera2 YUV_420_888 [Image] from [android.media.ImageReader].
     * ALWAYS closes [image] in a `finally` block so ImageReader buffers never stall or leak.
     */
    fun submitYuvImage(
        image: Image,
        rotationDegrees: Int,
        exposureTimeNs: Long = 0L,
        rollingShutterSkewNs: Long = 0L,
        sourceLensKey: String = ""
    ) {
        try {
            if (!isRecording.get() || isStopping.get() || !glReady.get()) return
            val expectedKey = currentLensKey()
            if (sourceLensKey.isNotEmpty() && expectedKey.isNotEmpty() && sourceLensKey != expectedKey) {
                // Reject stale frame delivered from the previous lens after an instant handoff.
                droppedFrames.incrementAndGet()
                return
            }
            val captureGeneration = activeLensGeneration.get()
            if (image.format != ImageFormat.YUV_420_888 || image.planes.size < 3) {
                droppedFrames.incrementAndGet()
                Log.w(tag, "Rejected non-YUV_420_888 Camera2 Image: format=${image.format} planes=${image.planes.size}")
                return
            }

            val crop: Rect = image.cropRect
            val rawW = image.width
            val rawH = image.height
            val evenCrop = YuvCropCalculator.computeEvenCrop(
                rawWidth = rawW,
                rawHeight = rawH,
                cropLeft = crop.left,
                cropTop = crop.top,
                cropRight = crop.right,
                cropBottom = crop.bottom
            )
            if (evenCrop.width < 2 || evenCrop.height < 2) {
                droppedFrames.incrementAndGet()
                return
            }

            val yPlane = image.planes[0]
            val uPlane = image.planes[1]
            val vPlane = image.planes[2]

            var frameColorMatrixMode = 0
            var frameColorRangeLimited = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val ds = runCatching { image.dataSpace }.getOrDefault(DataSpace.DATASPACE_UNKNOWN)
                val std = DataSpace.getStandard(ds)
                val rng = DataSpace.getRange(ds)
                val trf = DataSpace.getTransfer(ds)
                frameColorMatrixMode = when (std) {
                    DataSpace.STANDARD_BT601_625,
                    DataSpace.STANDARD_BT601_625_UNADJUSTED,
                    DataSpace.STANDARD_BT601_525,
                    DataSpace.STANDARD_BT601_525_UNADJUSTED -> ColorScience.MATRIX_BT601
                    DataSpace.STANDARD_BT2020 -> ColorScience.MATRIX_BT2020
                    DataSpace.STANDARD_BT709 -> ColorScience.MATRIX_BT709
                    else -> ColorScience.MATRIX_BT709
                }
                frameColorRangeLimited = when (rng) {
                    DataSpace.RANGE_LIMITED -> ColorScience.RANGE_LIMITED
                    DataSpace.RANGE_FULL -> ColorScience.RANGE_FULL
                    else -> ColorScience.RANGE_FULL
                }
                val dsKey = "${evenCrop.width}x${evenCrop.height}:$frameColorMatrixMode:$frameColorRangeLimited:$trf:$ds"
                if (dsKey != lastLoggedDataSpaceKey) {
                    lastLoggedDataSpaceKey = dsKey
                    Log.i(
                        tag,
                        "[COLOR_SCIENCE] [YUV_COLOR] size=${evenCrop.width}x${evenCrop.height} dataSpace=$ds " +
                            "matrix=${ColorScience.matrixLabel(frameColorMatrixMode)} " +
                            "range=${if (frameColorRangeLimited == ColorScience.RANGE_LIMITED) "LIMITED" else "FULL"} " +
                            "transfer=$trf"
                    )
                }
            }

            enqueuePackedPlanes(
                yBufSrc = yPlane.buffer, yRowStride = yPlane.rowStride, yPixStride = yPlane.pixelStride,
                uBufSrc = uPlane.buffer, uRowStride = uPlane.rowStride, uPixStride = uPlane.pixelStride,
                vBufSrc = vPlane.buffer, vRowStride = vPlane.rowStride, vPixStride = vPlane.pixelStride,
                rawW = rawW, rawH = rawH,
                cropL = evenCrop.left, cropT = evenCrop.top, cropW = evenCrop.width, cropH = evenCrop.height,
                timestampNs = image.timestamp,
                rotationDegrees = rotationDegrees,
                realtimeAtIngestNs = SystemClock.elapsedRealtimeNanos(),
                exposureTimeNs = exposureTimeNs,
                rollingShutterSkewNs = rollingShutterSkewNs,
                colorMatrixMode = frameColorMatrixMode,
                colorRangeLimited = frameColorRangeLimited,
                sourceLensKey = sourceLensKey,
                sourceLensGeneration = captureGeneration
            )
        } catch (t: Throwable) {
            droppedFrames.incrementAndGet()
            Log.e(tag, "Error reading YUV Camera2 Image", t)
        } finally {
            image.close()
        }
    }

    private fun enqueuePackedPlanes(
        yBufSrc: ByteBuffer, yRowStride: Int, yPixStride: Int,
        uBufSrc: ByteBuffer, uRowStride: Int, uPixStride: Int,
        vBufSrc: ByteBuffer, vRowStride: Int, vPixStride: Int,
        rawW: Int, rawH: Int,
        cropL: Int, cropT: Int, cropW: Int, cropH: Int,
        timestampNs: Long,
        rotationDegrees: Int,
        realtimeAtIngestNs: Long,
        exposureTimeNs: Long = 0L,
        rollingShutterSkewNs: Long = 0L,
        colorMatrixMode: Int = 0,
        colorRangeLimited: Int = 0,
        sourceLensKey: String = "",
        sourceLensGeneration: Long = activeLensGeneration.get()
    ) {
        val packStartNs = System.nanoTime()
        val mappedMotionTimestampNs = if (!gyroEisEnabled) {
            timestampNs
        } else if (dualLensEisCoordinator.activeState() == null) {
            eisClockSync.mapToMotionTimestampNs(
                imageTimestampNs = timestampNs,
                realtimeAtIngestNs = realtimeAtIngestNs,
                exposureTimeNs = exposureTimeNs,
                rollingShutterSkewNs = rollingShutterSkewNs
            )
        } else {
            // Mapped on the GL thread through the active lens's own isolated EisClockSynchronizer
            // so switching lenses with differing timestamp epochs can never corrupt either lens.
            timestampNs
        }
        val uvW = cropW / 2
        val uvH = cropH / 2
        val maxSpan = maxOf(
            cropW * yPixStride,
            uvW * uPixStride,
            uvW * vPixStride,
            uvW * 2
        ).coerceAtLeast(cropW)

        // Zero-allocation primitive fast path: avoids String formatting + map lookup on steady-state
        // 4K frames (~99% of frames), while still caching per-lens NV12/NV21 detection across switches.
        val uvLayout = if (
            uvW == cachedUvW &&
            uvH == cachedUvH &&
            uRowStride == cachedURowStride &&
            uPixStride == cachedUPixStride &&
            vRowStride == cachedVRowStride &&
            vPixStride == cachedVPixStride &&
            cropL == cachedCropL &&
            cropT == cachedCropT &&
            sourceLensKey == cachedUvLensKey
        ) {
            cachedUvLayout
        } else {
            val layoutKey = "$sourceLensKey|$uvW|$uvH|$uRowStride|$uPixStride|$vRowStride|$vPixStride|$cropL|$cropT"
            val resolved = if (layoutKey == cachedUvLayoutKey) {
                cachedUvLayout
            } else {
                uvLayoutCache[layoutKey]?.also {
                    cachedUvLayout = it
                    cachedUvLayoutKey = layoutKey
                } ?: YuvPlanePacker.detectSemiPlanarLayout(
                    uBufSrc, uRowStride, uPixStride,
                    vBufSrc, vRowStride, vPixStride,
                    uvW, uvH, cropL / 2, cropT / 2
                ).also {
                    if (uvLayoutCache.size >= 8) uvLayoutCache.clear()
                    uvLayoutCache[layoutKey] = it
                    cachedUvLayout = it
                    cachedUvLayoutKey = layoutKey
                }
            }
            cachedUvLensKey = sourceLensKey
            cachedUvW = uvW
            cachedUvH = uvH
            cachedURowStride = uRowStride
            cachedUPixStride = uPixStride
            cachedVRowStride = vRowStride
            cachedVPixStride = vPixStride
            cachedCropL = cropL
            cachedCropT = cropT
            resolved
        }
        val useSemiPlanar = uvLayout != YuvPlanePacker.SemiPlanarLayout.NONE

        // Pack completely OUTSIDE slotLock so Camera2 ingest NEVER blocks the GL render thread!
        val slot = writeSlot
        slot.ensureCapacity(cropW, cropH, maxSpan, needSemiPlanar = useSemiPlanar)
        YuvPlanePacker.packPlane(
            src = yBufSrc,
            planeWidth = cropW,
            planeHeight = cropH,
            rowStride = yRowStride,
            pixelStride = yPixStride,
            cropLeft = cropL,
            cropTop = cropT,
            dst = slot.yBuf,
            rowScratch = slot.rowScratch,
            padByte = 0,
            dstRowScratch = slot.dstRowScratch
        )
        if (useSemiPlanar) {
            val chromaSrc = if (uvLayout == YuvPlanePacker.SemiPlanarLayout.NV12) uBufSrc else vBufSrc
            YuvPlanePacker.packSemiPlanarUv(
                src = chromaSrc,
                uvWidth = uvW,
                uvHeight = uvH,
                rowStride = uRowStride,
                cropLeftUv = cropL / 2,
                cropTopUv = cropT / 2,
                dst = slot.uvBuf,
                rowScratch = slot.rowScratch,
                padByte = 128.toByte()
            )
        } else {
            YuvPlanePacker.packPlane(
                src = uBufSrc,
                planeWidth = uvW,
                planeHeight = uvH,
                rowStride = uRowStride,
                pixelStride = uPixStride,
                cropLeft = cropL / 2,
                cropTop = cropT / 2,
                dst = slot.uBuf,
                rowScratch = slot.rowScratch,
                padByte = 128.toByte(),
                dstRowScratch = slot.dstRowScratch
            )
            YuvPlanePacker.packPlane(
                src = vBufSrc,
                planeWidth = uvW,
                planeHeight = uvH,
                rowStride = vRowStride,
                pixelStride = vPixStride,
                cropLeft = cropL / 2,
                cropTop = cropT / 2,
                dst = slot.vBuf,
                rowScratch = slot.rowScratch,
                padByte = 128.toByte(),
                dstRowScratch = slot.dstRowScratch
            )
        }

        slot.uvLayout = uvLayout
        slot.colorMatrixMode = colorMatrixMode
        slot.colorRangeLimited = colorRangeLimited
        slot.timestampNs = timestampNs
        slot.motionTimestampNs = mappedMotionTimestampNs
        slot.realtimeAtIngestNs = realtimeAtIngestNs
        slot.exposureTimeNs = exposureTimeNs
        slot.rollingShutterSkewNs = rollingShutterSkewNs
        slot.rotationDegrees = rotationDegrees
        slot.rawWidth = rawW
        slot.rawHeight = rawH
        slot.yRowStride = yRowStride
        slot.uRowStride = uRowStride
        slot.uPixelStride = uPixStride
        slot.vRowStride = vRowStride
        slot.vPixelStride = vPixStride
        slot.lensKey = sourceLensKey
        slot.lensGeneration = sourceLensGeneration
        slot.ingestStartNs = packStartNs
        slot.packDurationNs = System.nanoTime() - packStartNs

        // Throttled ~15 FPS (67 ms) on-device AI Auto Exposure & AWB scene sampling directly from packed YUV.
        // Zero overhead when AI Auto Exposure is disabled; ~0.08 ms strided read when active.
        val sceneCallback = onSceneFeaturesSampled
        if (aiSceneSamplingEnabled && sceneCallback != null) {
            val nowMs = android.os.SystemClock.uptimeMillis()
            if (lastSceneSampleMs == 0L || nowMs - lastSceneSampleMs >= AiAutoExposureController.ANALYSIS_INTERVAL_MS) {
                lastSceneSampleMs = nowMs
                val features = SceneFeatureExtractor.extractFromPackedYuvBuffers(
                    yBuf = slot.yBuf,
                    width = cropW,
                    height = cropH,
                    uvBuf = if (useSemiPlanar) slot.uvBuf else null,
                    uBuf = if (!useSemiPlanar) slot.uBuf else null,
                    vBuf = if (!useSemiPlanar) slot.vBuf else null,
                    isNv12 = uvLayout == YuvPlanePacker.SemiPlanarLayout.NV12
                )
                if (features != null) {
                    sceneCallback(features)
                }
            }
        }

        // Throttled ~10 Hz (100 ms) zero-allocation spatial scene analysis powering adaptive
        // local shadow recovery, Perceptual Differential Relief (PDR), and multi-region AE metering.
        if (adaptiveShadowEnabled || perceptualDepthEnabled) {
            val nowMs = SystemClock.uptimeMillis()
            val needShadowSample = adaptiveShadowEnabled && adaptiveShadowController.shouldSample(nowMs)
            val needPdrSample = perceptualDepthEnabled && perceptualDepthController.shouldSample(nowMs)
            if (needShadowSample || needPdrSample) {
                val grid = spatialSceneAnalyzer.extractFromPackedYBuffer(
                    yBuf = slot.yBuf,
                    width = cropW,
                    height = cropH,
                    rotationDegrees = previewOutputRotationDegrees,
                    mirrorHorizontal = activeMirrorPreview,
                    colorRangeLimited = colorRangeLimited == 1
                )
                if (grid != null) {
                    if (needShadowSample) {
                        val updated = adaptiveShadowController.update(
                            grid = grid,
                            nowMs = nowMs,
                            hardwareHdrActive = hardwareHdrActiveForShadow
                        )
                        val regionsCb = onAutoMeteringRegionsChanged
                        val maxRegions = maxAeRegionsForAutoMetering
                        if (regionsCb != null && maxRegions > 0) {
                            val planned = multiRegionAePlanner.planIfChanged(
                                grid = grid,
                                maxAeRegions = maxRegions,
                                nowMs = nowMs
                            )
                            if (planned != null) {
                                regionsCb(planned)
                            }
                        }
                        if (updated.isActive && (lastAutoShadowLogMs == 0L || nowMs - lastAutoShadowLogMs >= 3_000L)) {
                            lastAutoShadowLogMs = nowMs
                            Log.i(
                                tag,
                                "[AUTO_SHADOW] recovery=${"%.2f".format(Locale.US, updated.shadowRecovery)} " +
                                    "hiGuard=${"%.2f".format(Locale.US, updated.highlightGuard)} " +
                                    "noiseGuard=${"%.2f".format(Locale.US, updated.noiseGuard)} " +
                                    "skyGap=${"%.2f".format(Locale.US, grid.skyShadowGap)} " +
                                    "subj=${"%.2f".format(Locale.US, grid.subjectMeanLuma)} " +
                                    "upper=${"%.2f".format(Locale.US, grid.upperMeanLuma)} " +
                                    "skyShadow=${grid.isOutdoorSkyShadow} indoorLow=${grid.isIndoorLowLight}"
                            )
                        }
                    }
                    if (needPdrSample) {
                        val postRatio = PerceptualDepthController.measurePostGradeMidtoneRatio(activeVideoEdit)
                        val pdr = perceptualDepthController.update(
                            grid = grid,
                            nowMs = nowMs,
                            postGradeMidtoneRatio = postRatio
                        )
                        if (pdr.isActive && (lastPdrLogMs == 0L || nowMs - lastPdrLogMs >= 3_000L)) {
                            lastPdrLogMs = nowMs
                            Log.i(
                                tag,
                                "[PDR] strength=${"%.2f".format(Locale.US, pdr.strength)} " +
                                    "relief=${"%.2f".format(Locale.US, pdr.reliefGain)} " +
                                    "tex=${"%.2f".format(Locale.US, pdr.textureGain)} " +
                                    "chroma=${"%.2f".format(Locale.US, pdr.chromaConstancy)} " +
                                    "midRatio=${"%.2f".format(Locale.US, postRatio)} " +
                                    "noiseFloor=${"%.3f".format(Locale.US, pdr.noiseFloor)}"
                            )
                        }
                    }
                }
            }
        }

        // O(1) reference swap under lock using bounded reusable slot pool (zero alloc after warmup)
        val needSchedule: Boolean
        synchronized(slotLock) {
            val evicted = pendingSlot
            pendingSlot = slot
            if (evicted != null) {
                writeSlot = evicted
                droppedFrames.incrementAndGet()
                if (switchWindowFramesRemaining > 0 || awaitingFirstPostSwitchFrame) {
                    switchWindowDrops++
                }
            } else {
                val recycled = recycledSlotQueue.pollFirst() ?: freeSlotPool
                if (recycled != null) {
                    writeSlot = recycled
                    if (recycled === freeSlotPool) freeSlotPool = null
                } else {
                    writeSlot = spareSlot ?: YuvFrameSlot()
                    spareSlot = null
                }
            }
            needSchedule = processScheduled.compareAndSet(false, true)
        }

        if (!loggedFirstReceived) {
            loggedFirstReceived = true
            reportStage(
                YuvPipelineStage.FIRST_YUV_RECEIVED,
                "camId=$activeCameraId physId=${activePhysicalId ?: "none"} format=YUV_420_888(${uvLayout.label}) " +
                    "raw=${rawW}x${rawH} crop=${cropW}x${cropH}@($cropL,$cropT) " +
                    "yStride=$yRowStride(px=$yPixStride) uStride=$uRowStride(px=$uPixStride) vStride=$vRowStride(px=$vPixStride) " +
                    "packMs=${String.format(Locale.US, "%.2f", slot.packDurationNs / 1_000_000.0)} tsNs=$timestampNs rot=$rotationDegrees"
            )
        }

        if (needSchedule) {
            glHandler?.post { processPendingFramesOnGlThread() }
        }
    }

    // Reusable slot pool sized cleanly for the 7-frame lookahead window + ingest/render overlap.
    private var spareSlot: YuvFrameSlot? = YuvFrameSlot()
    private var freeSlotPool: YuvFrameSlot? = null
    private val recycledSlotQueue = ArrayDeque<YuvFrameSlot>()

    private fun recycleSlot(slot: YuvFrameSlot) {
        val isUhd = slot.width.toLong() * slot.height.toLong() >= 3840L * 2000L
        val maxSlots = thermalGovernor.maxRecycledSlots(isUhd)
        synchronized(slotLock) {
            if (recycledSlotQueue.size < maxSlots) {
                recycledSlotQueue.addLast(slot)
            }
        }
    }

    private fun drainAndFlushLookaheadQueue(flushing: Boolean) {
        val tracker = gyroTrackerForEis
        while (lookaheadSlots.isNotEmpty() && eisLookahead.pendingEmitCount > 0) {
            val frameToRender = lookaheadSlots.removeFirst()
            val eis = if (tracker != null && tracker.isActive && eisFocalLengthPx > 1f) {
                val config = buildEisConfig(frameToRender.width, frameToRender.height)
                eisLookahead.emitNext(config, flushing = flushing) { fromNs, toNs, outDeltaRad ->
                    tracker.integrateSignedInterval(fromNs, toNs, outDeltaRad)
                }
            } else {
                eisEngine.updateDisabled(immediate = false)
            }
            val exactMatch = !eis.lookaheadActive || eis.matchedFrameTimestampNs == frameToRender.timestampNs
            lastMatchedFrameOk = exactMatch
            if (!exactMatch) {
                lastTransformMismatchCount++
                Log.e(
                    "[EIS+]",
                    "Lookahead timestamp mismatch: frameTs=${frameToRender.timestampNs} " +
                        "matchedTs=${eis.matchedFrameTimestampNs}"
                )
            }
            lastRenderedRollingShutterSkewNs = frameToRender.rollingShutterSkewNs
            renderAndEncodeFrame(frameToRender, precomputedEis = eis)
            recycleSlot(frameToRender)
        }
        // Recycle any stray slots if queues diverged
        while (lookaheadSlots.isNotEmpty()) {
            recycleSlot(lookaheadSlots.removeFirst())
        }
    }

    private fun processPendingFramesOnGlThread() {
        try {
            while (isRecording.get() && !isStopping.get()) {
                if (pendingEisReset.getAndSet(false)) {
                    drainAndFlushLookaheadQueue(flushing = true)
                    eisLookahead.reset()
                    frameSequenceCounter = 0L
                    lastMatchedFrameOk = true
                    lastRenderedRollingShutterSkewNs = 0L
                }

                val incoming: YuvFrameSlot
                synchronized(slotLock) {
                    val next = pendingSlot ?: run {
                        processScheduled.set(false)
                        return
                    }
                    pendingSlot = null
                    incoming = next
                }

                // Drop stale frames packed right before an instant lens handoff completed.
                val currentLensGen = activeLensGeneration.get()
                if (incoming.lensGeneration != currentLensGen) {
                    droppedFrames.incrementAndGet()
                    switchStaleDrops++
                    recycleSlot(incoming)
                    continue
                }
                // Reject duplicate frames sharing the exact same sensor timestamp on the same lens.
                if (incoming.timestampNs > 0L &&
                    incoming.lensGeneration == lastRenderedLensGeneration &&
                    incoming.timestampNs == lastRenderedLensFrameTimestampNs
                ) {
                    droppedFrames.incrementAndGet()
                    recycleSlot(incoming)
                    continue
                }
                // Anchor the 500 ms frame-based hand-off curve to the exact first valid frame
                // delivered by the incoming physical sensor.
                transitionEngine.onIncomingFramePresented(incoming.timestampNs)

                val tracker = gyroTrackerForEis
                val useLookahead = gyroEisEnabled && tracker != null && tracker.isActive && eisFocalLengthPx > 1f
                if (useLookahead) {
                    val isUhd = incoming.width.toLong() * incoming.height.toLong() >= 3840L * 2000L
                    lastActiveLookaheadDepth = if (isUhd) 1 else effectiveLookaheadDepth(incoming.width, incoming.height)
                    // Drop any lingering legacy 7-frame lookahead buffers back to pool immediately
                    // so 4K recording never retains ~87 MB of stale native frame slots.
                    if (lookaheadSlots.isNotEmpty()) {
                        val isUhdSlot = incoming.width.toLong() * incoming.height.toLong() >= 3840L * 2000L
                        val maxSlots = thermalGovernor.maxRecycledSlots(isUhdSlot)
                        synchronized(slotLock) {
                            while (lookaheadSlots.isNotEmpty()) {
                                val old = lookaheadSlots.removeFirst()
                                if (recycledSlotQueue.size < maxSlots) {
                                    recycledSlotQueue.addLast(old)
                                }
                            }
                        }
                    }
                    // Route BOTH lenses unconditionally through the unified DualLensEisCoordinator
                    // with per-lens isolated EisClockSynchronizer and pose history. This removes:
                    // - split-brain fallback to the other lens's stale clockSync / lookahead queue
                    // - 233 ms latency mismatch between lens A and lens B on switch
                    // - ~87 MB 4K lookahead buffer backlog and direct ByteBuffer thrashing
                    val calLensKey = if (incoming.lensKey.isNotBlank()) incoming.lensKey else currentLensKey()
                    val calFocal = eisFocalLengthPx.coerceAtLeast(1f)
                    val calZoom = eisZoomRatio.coerceAtLeast(1.0f)
                    val prevCal = lastCalScratch
                    val cal = if (prevCal != null &&
                        prevCal.lensKey == calLensKey &&
                        prevCal.focalLengthPx == calFocal &&
                        prevCal.sensorOrientationDeg == eisSensorOrientationDeg &&
                        prevCal.isFrontCamera == activeIsFrontCamera &&
                        prevCal.isTimestampSourceRealtime == activeClockSourceRealtime &&
                        prevCal.width == incoming.width &&
                        prevCal.height == incoming.height &&
                        prevCal.zoomRatio == calZoom
                    ) {
                        prevCal
                    } else {
                        PerLensEisCalibration(
                            lensKey = calLensKey,
                            focalLengthPx = calFocal,
                            sensorOrientationDeg = eisSensorOrientationDeg,
                            isFrontCamera = activeIsFrontCamera,
                            isTimestampSourceRealtime = activeClockSourceRealtime,
                            width = incoming.width,
                            height = incoming.height,
                            zoomRatio = calZoom
                        ).also { lastCalScratch = it }
                    }
                    val (activeEisState, eis) = dualLensEisCoordinator.emitForActiveLens(
                        calibration = cal,
                        frameTimestampNs = incoming.timestampNs,
                        realtimeAtIngestNs = if (incoming.realtimeAtIngestNs > 0L) {
                            incoming.realtimeAtIngestNs
                        } else {
                            SystemClock.elapsedRealtimeNanos()
                        },
                        exposureTimeNs = incoming.exposureTimeNs,
                        rollingShutterSkewNs = incoming.rollingShutterSkewNs
                    ) { fromNs, toNs, outDeltaRad ->
                        tracker.integrateSignedInterval(fromNs, toNs, outDeltaRad)
                    }
                    val exactMatch = activeEisState.lastMatchedFrameOk
                    lastMatchedFrameOk = exactMatch
                    lastTransformMismatchCount = activeEisState.transformMismatchCount
                    if (!exactMatch) {
                        Log.e(
                            "[EIS+]",
                            "Per-lens timestamp mismatch lens=${cal.lensKey}: frameTs=${incoming.timestampNs} " +
                                "matchedTs=${eis.matchedFrameTimestampNs}"
                        )
                    }
                    lastRenderedRollingShutterSkewNs = incoming.rollingShutterSkewNs
                    renderAndEncodeFrame(incoming, precomputedEis = eis)
                    recycleSlot(incoming)
                } else {
                    // EIS+ OFF or gyro unavailable: flush any lingering lookahead frames first (no lost frames)
                    if (lookaheadSlots.isNotEmpty()) {
                        drainAndFlushLookaheadQueue(flushing = true)
                        eisLookahead.reset()
                    }
                    val recycled = synchronized(slotLock) {
                        val prev = renderSlot
                        renderSlot = incoming
                        prev
                    }
                    // Route previous slot through the bounded pool instead of overwriting freeSlotPool
                    // (which silently dropped a 12.4 MB 4K direct ByteBuffer slot per frame).
                    recycleSlot(recycled)
                    lastRenderedRollingShutterSkewNs = 0L
                    lastMatchedFrameOk = true
                    renderAndEncodeFrame(renderSlot, precomputedEis = null)
                }
            }
        } finally {
            processScheduled.set(false)
        }
    }

    private fun bindYuvTexturesExplicit(frame: YuvFrameSlot) {
        val useSemiPlanar = frame.uvLayout != YuvPlanePacker.SemiPlanarLayout.NONE
        GLES20.glActiveTexture(VideoTextureUnits.glTextureEnum(VideoTextureUnits.Y_PLANE))
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, yuvTexIds[0])
        GLES20.glActiveTexture(VideoTextureUnits.glTextureEnum(VideoTextureUnits.U_PLANE))
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, yuvTexIds[1])
        GLES20.glActiveTexture(VideoTextureUnits.glTextureEnum(VideoTextureUnits.V_PLANE))
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, yuvTexIds[2])
        if (useSemiPlanar || uvPackedTexId != 0) {
            GLES20.glActiveTexture(VideoTextureUnits.glTextureEnum(VideoTextureUnits.UV_PACKED))
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, uvPackedTexId)
        }
    }

    private fun drawBokehPyramidPasses(
        eis: EisFrameTransform,
        checkErr: Boolean
    ) {
        if (!hasUploadedMask || maskTexId == 0 || fboWidth <= 0 || fboHeight <= 0) {
            bokehPyramidReady = false
            return
        }
        val level = activeBokehLevel.coerceIn(0f, 1f)
        val tier = PortraitMaskMath.computeBokehStrengthTier(level)
        val useFarField = tier != PortraitMaskMath.BokehStrengthTier.LOW
        val effectiveMaxSide = PortraitMaskMath.computeStrengthAwareBokehMaxSide(
            bokehLevel = level,
            perfCapMaxSide = adaptiveBokehMaxSide
        )
        ensureBokehPyramid(fboWidth, fboHeight, effectiveMaxSide)
        val bw = bokehTexWidth
        val bh = bokehTexHeight
        val hw = bokehHalfWidth
        val hh = bokehHalfHeight
        if (bw <= 0 || bh <= 0 || bokehFboIds[0] == 0 || bokehFboIds[1] == 0 || bokehFboIds[2] == 0) {
            bokehPyramidReady = false
            return
        }
        val canRunFar = useFarField && hw > 0 && hh > 0 &&
            bokehHalfFboIds[0] != 0 && bokehHalfFboIds[1] != 0

        // Pass 1.5a: 4-tap anti-aliased linear-light foreground-excluded background prep.
        // fboTexIds[0] + maskTexId (alpha, depth) -> bokehFboIds[0] (premultiplied linRGB, normWeight)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, bokehFboIds[0])
        GLES20.glViewport(0, 0, bw, bh)
        GLES20.glUseProgram(bokehBlurHProgram)
        GLES20.glEnableVertexAttribArray(bhPosLoc)
        GLES20.glVertexAttribPointer(bhPosLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)
        GLES20.glEnableVertexAttribArray(bhTexLoc)
        GLES20.glVertexAttribPointer(bhTexLoc, 2, GLES20.GL_FLOAT, false, 0, screenTexCoordBuffer)
        GLES20.glActiveTexture(VideoTextureUnits.glTextureEnum(VideoTextureUnits.SCENE_COLOR))
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTexIds[0])
        GLES20.glUniform1i(bhSceneTexUniform, VideoTextureUnits.SCENE_COLOR)
        GLES20.glActiveTexture(VideoTextureUnits.glTextureEnum(VideoTextureUnits.PORTRAIT_MASK))
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTexId)
        GLES20.glUniform1i(bhMaskTexUniform, VideoTextureUnits.PORTRAIT_MASK)
        GLES20.glUniform1i(bhMaskRotUniform, uploadedMaskRotDeg)
        GLES20.glUniform1f(bhMaskMirrorUniform, if (uploadedMaskMirrorX) 1f else 0f)
        GLES20.glUniform1f(bhBokehStyleUniform, activeBokehStyle.shaderFactor)
        if (bhPrepStrengthUniform >= 0) GLES20.glUniform1f(bhPrepStrengthUniform, level)
        if (bhSrcTexelSizeUniform >= 0) {
            GLES20.glUniform2f(bhSrcTexelSizeUniform, 0.5f / bw.toFloat(), 0.5f / bh.toFloat())
        }
        uploadEisMeshUniforms(
            offsetLoc = bhEisOffsetUniform,
            zoomInvLoc = bhEisZoomInvUniform,
            rotLoc = bhEisRotUniform,
            rowOffsetLoc = bhEisRowOffsetUniform,
            rowRotLoc = bhEisRowRotUniform,
            rigidModeLoc = bhEisRigidUniform,
            eis = eis
        )
        if (bhFrameSizeUniform >= 0) GLES20.glUniform2f(bhFrameSizeUniform, fboWidth.toFloat(), fboHeight.toFloat())
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        // Pass 1.5b: Alias-free separable bilinear Gaussian pre-blur (near-field).
        // Step is capped <= 1.50 px so hardware bilinear taps overlap completely with zero stipple/ghosting.
        val nearSepScale = (0.65f + level * 0.85f).coerceIn(0.65f, 1.50f)
        GLES20.glUseProgram(bokehSepProgram)
        GLES20.glEnableVertexAttribArray(bsPosLoc)
        GLES20.glVertexAttribPointer(bsPosLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)
        GLES20.glEnableVertexAttribArray(bsTexLoc)
        GLES20.glVertexAttribPointer(bsTexLoc, 2, GLES20.GL_FLOAT, false, 0, screenTexCoordBuffer)
        GLES20.glActiveTexture(VideoTextureUnits.glTextureEnum(VideoTextureUnits.SCENE_COLOR))
        GLES20.glUniform1i(bsTexUniform, VideoTextureUnits.SCENE_COLOR)

        // H: bokehTexIds[0] -> bokehFboIds[2]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, bokehFboIds[2])
        GLES20.glViewport(0, 0, bw, bh)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, bokehTexIds[0])
        GLES20.glUniform2f(bsStepUniform, nearSepScale / bw.toFloat(), 0f)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        // V: bokehTexIds[2] -> bokehFboIds[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, bokehFboIds[0])
        GLES20.glViewport(0, 0, bw, bh)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, bokehTexIds[2])
        GLES20.glUniform2f(bsStepUniform, 0f, nearSepScale / bh.toFloat())
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        // Pass 1.5c (MEDIUM & HIGH strength only): half-res far-field cascade for creamy DSLR blur
        // at 1/4 the fill cost with zero undersampling or double-image ghosts.
        if (canRunFar) {
            val farSepScale = (0.85f + level * 0.65f).coerceIn(0.85f, 1.50f)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, bokehHalfFboIds[0])
            GLES20.glViewport(0, 0, hw, hh)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, bokehTexIds[0])
            GLES20.glUniform2f(bsStepUniform, farSepScale / hw.toFloat(), 0f)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, bokehHalfFboIds[1])
            GLES20.glViewport(0, 0, hw, hh)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, bokehHalfTexIds[0])
            GLES20.glUniform2f(bsStepUniform, 0f, farSepScale / hh.toFloat())
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }

        // Pass 1.5d: Nyquist-matched circular optical bokeh resolve blending pre-filtered near & far fields.
        // Because the inputs are already smoothly pre-blurred, the compact Vogel disc yields zero dots or ghosts.
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, bokehFboIds[1])
        GLES20.glViewport(0, 0, bw, bh)
        GLES20.glUseProgram(bokehBlurVProgram)
        GLES20.glEnableVertexAttribArray(bvPosLoc)
        GLES20.glVertexAttribPointer(bvPosLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)
        GLES20.glEnableVertexAttribArray(bvTexLoc)
        GLES20.glVertexAttribPointer(bvTexLoc, 2, GLES20.GL_FLOAT, false, 0, screenTexCoordBuffer)
        GLES20.glActiveTexture(VideoTextureUnits.glTextureEnum(VideoTextureUnits.SCENE_COLOR))
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, bokehTexIds[0])
        GLES20.glUniform1i(bvSceneTexUniform, VideoTextureUnits.SCENE_COLOR)
        GLES20.glActiveTexture(VideoTextureUnits.glTextureEnum(VideoTextureUnits.BOKEH_BLUR))
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, if (canRunFar) bokehHalfTexIds[1] else bokehTexIds[0])
        if (bvFarTexUniform >= 0) GLES20.glUniform1i(bvFarTexUniform, VideoTextureUnits.BOKEH_BLUR)
        GLES20.glActiveTexture(VideoTextureUnits.glTextureEnum(VideoTextureUnits.PORTRAIT_MASK))
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTexId)
        GLES20.glUniform1i(bvMaskTexUniform, VideoTextureUnits.PORTRAIT_MASK)
        GLES20.glUniform2f(bvTexelSizeUniform, 1f / bw.toFloat(), 1f / bh.toFloat())
        GLES20.glUniform1i(bvMaskRotUniform, uploadedMaskRotDeg)
        GLES20.glUniform1f(bvMaskMirrorUniform, if (uploadedMaskMirrorX) 1f else 0f)
        GLES20.glUniform1f(bvBokehLevelUniform, level)
        GLES20.glUniform1f(bvBokehStyleUniform, activeBokehStyle.shaderFactor)
        if (bvUseFarFieldUniform >= 0) GLES20.glUniform1f(bvUseFarFieldUniform, if (canRunFar) 1f else 0f)
        uploadEisMeshUniforms(
            offsetLoc = bvEisOffsetUniform,
            zoomInvLoc = bvEisZoomInvUniform,
            rotLoc = bvEisRotUniform,
            rowOffsetLoc = bvEisRowOffsetUniform,
            rowRotLoc = bvEisRowRotUniform,
            rigidModeLoc = bvEisRigidUniform,
            eis = eis
        )
        if (bvFrameSizeUniform >= 0) GLES20.glUniform2f(bvFrameSizeUniform, fboWidth.toFloat(), fboHeight.toFloat())
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        bokehPyramidReady = true
        if (checkErr) checkGlError("bokeh_pyramid")
    }

    private fun drawBlitPass(
        transform: YuvAspectCropCalculator.RenderTargetTransform,
        eis: EisFrameTransform,
        checkErr: Boolean
    ) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, transform.outputWidth.coerceAtLeast(1), transform.outputHeight.coerceAtLeast(1))
        GLES20.glUseProgram(blitProgram)
        GLES20.glEnableVertexAttribArray(bPosLoc)
        GLES20.glVertexAttribPointer(bPosLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)
        GLES20.glEnableVertexAttribArray(bTexLoc)
        GLES20.glVertexAttribPointer(bTexLoc, 2, GLES20.GL_FLOAT, false, 0, screenTexCoordBuffer)

        // Explicitly bind every texture dependency on its dedicated, non-overlapping GL texture unit.
        GLES20.glActiveTexture(VideoTextureUnits.glTextureEnum(VideoTextureUnits.SCENE_COLOR))
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTexIds[0])
        GLES20.glUniform1i(bTexUniform, VideoTextureUnits.SCENE_COLOR)

        GLES20.glActiveTexture(VideoTextureUnits.glTextureEnum(VideoTextureUnits.LUT_3D))
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTexId)
        GLES20.glUniform1i(bLutTexUniform, VideoTextureUnits.LUT_3D)

        GLES20.glActiveTexture(VideoTextureUnits.glTextureEnum(VideoTextureUnits.PORTRAIT_MASK))
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTexId)
        GLES20.glUniform1i(bMaskTexUniform, VideoTextureUnits.PORTRAIT_MASK)

        GLES20.glActiveTexture(VideoTextureUnits.glTextureEnum(VideoTextureUnits.BOKEH_BLUR))
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, if (bokehPyramidReady) bokehTexIds[1] else fboTexIds[0])
        GLES20.glUniform1i(bBokehTexUniform, VideoTextureUnits.BOKEH_BLUR)

        GLES20.glUniform1f(bMaskValidUniform, if (hasUploadedMask) 1f else 0f)
        if (bMaskConfidenceUniform >= 0) GLES20.glUniform1f(bMaskConfidenceUniform, currentMaskConfidence)
        GLES20.glUniform1i(bMaskRotUniform, uploadedMaskRotDeg)
        GLES20.glUniform1f(bMaskMirrorUniform, if (uploadedMaskMirrorX) 1f else 0f)
        uploadEisMeshUniforms(
            offsetLoc = bEisOffsetUniform,
            zoomInvLoc = bEisZoomInvUniform,
            rotLoc = bEisRotUniform,
            rowOffsetLoc = bEisRowOffsetUniform,
            rowRotLoc = bEisRowRotUniform,
            rigidModeLoc = bEisRigidUniform,
            eis = eis
        )
        if (bFrameSizeUniform >= 0) GLES20.glUniform2f(bFrameSizeUniform, fboWidth.toFloat(), fboHeight.toFloat())
        GLES20.glUniform1f(bBokehReadyUniform, if (bokehPyramidReady) 1f else 0f)
        GLES20.glUniform1f(bBokehStyleUniform, activeBokehStyle.shaderFactor)

        GLES20.glUniform1i(bLogModeUniform, activeLogProfile.shaderMode)
        GLES20.glUniform1f(bUseBt2020Uniform, if (activeUseBt2020) 1f else 0f)
        GLES20.glUniform1f(bLutEnabledUniform, if (activeBakedLutData != null) 1f else 0f)
        GLES20.glUniform1f(bLutIntensityUniform, activeBakedLutIntensity)
        val fLutSize = lutTexSize.toFloat().coerceAtLeast(2f)
        GLES20.glUniform1f(bLutSizeUniform, fLutSize)
        if (bLutMaxIdxUniform >= 0) GLES20.glUniform1f(bLutMaxIdxUniform, fLutSize - 1f)
        if (bLutInvSizeUniform >= 0) GLES20.glUniform1f(bLutInvSizeUniform, 1f / fLutSize)
        if (bLutInvAtlasWUniform >= 0) GLES20.glUniform1f(bLutInvAtlasWUniform, 1f / (fLutSize * fLutSize))
        GLES20.glUniform1f(bBeautyLevelUniform, activeBeautyLevel)
        GLES20.glUniform1f(bBokehLevelUniform, activeBokehLevel)
        GLES20.glUniform2f(
            bTexelSizeUniform,
            1f / fboWidth.coerceAtLeast(1).toFloat(),
            1f / fboHeight.coerceAtLeast(1).toFloat()
        )
        if (bCropScaleUniform >= 0) {
            GLES20.glUniform2f(bCropScaleUniform, transform.cropScaleX, transform.cropScaleY)
        }
        GLES20.glUniform1i(bRotationUniform, PreviewTransformMath.normalizeDegrees(transform.rotationDegrees))
        if (bMirrorXUniform >= 0) GLES20.glUniform1f(bMirrorXUniform, if (transform.mirrorHorizontal) 1f else 0f)
        if (bMirrorYUniform >= 0) GLES20.glUniform1f(bMirrorYUniform, if (transform.mirrorVertical) 1f else 0f)
        uploadVideoEditUniforms(
            enabledLoc = bEditEnabledUniform,
            contrastLoc = bEditContrastUniform,
            shadowContrastLoc = bEditShadowContrastUniform,
            tonalityLoc = bEditTonalityUniform,
            shadowsLoc = bEditShadowsUniform,
            highlightsLoc = bEditHighlightsUniform,
            sharpnessLoc = bEditSharpnessUniform,
            noiseReductionLoc = bEditNoiseReductionUniform,
            saturationLoc = bEditSaturationUniform,
            warmthLoc = bEditWarmthUniform
        )
        uploadAdaptiveShadowUniforms(
            recoveryLoc = bAutoShadowRecoveryUniform,
            ceilingLoc = bAutoShadowCeilingUniform,
            highlightGuardLoc = bAutoHighlightGuardUniform,
            noiseGuardLoc = bAutoShadowNoiseGuardUniform,
            localMixLoc = bAutoLocalContrastMixUniform
        )
        uploadPerceptualDepthUniforms(
            strengthLoc = bPdrStrengthUniform,
            reliefLoc = bPdrReliefGainUniform,
            textureLoc = bPdrTextureGainUniform,
            chromaLoc = bPdrChromaConstancyUniform,
            noiseFloorLoc = bPdrNoiseFloorUniform,
            shadowAnchorLoc = bPdrShadowAnchorUniform,
            highlightCharLoc = bPdrHighlightCharUniform,
            noiseGuardLoc = bPdrNoiseGuardUniform,
            scenePivotLoc = bPdrScenePivotUniform
        )
        uploadTransitionUniforms(
            scaleLoc = bTransitionScaleUniform,
            gainLoc = bTransitionGainUniform,
            rgbGainLoc = bTransitionRgbGainUniform
        )
        uploadAdaptiveSharpnessUniforms(
            edgeScaleLoc = bAdaptEdgeScaleUniform,
            microGainLoc = bAdaptMicroGainUniform,
            cardRadiusLoc = bAdaptCardRadiusUniform,
            diagRadiusLoc = bAdaptDiagRadiusUniform,
            coringLoc = bAdaptCoringUniform,
            haloLimitLoc = bAdaptHaloLimitUniform,
            sliderHaloExtraLoc = bAdaptSliderHaloExtraUniform,
            nrTextureGuardLoc = bAdaptNrTextureGuardUniform
        )
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        if (checkErr) checkGlError("pass2_blit")
    }

    private fun drawFastCopyPass(
        transform: YuvAspectCropCalculator.RenderTargetTransform,
        checkErr: Boolean
    ) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, transform.outputWidth.coerceAtLeast(1), transform.outputHeight.coerceAtLeast(1))
        GLES20.glUseProgram(fastCopyProgram)
        GLES20.glEnableVertexAttribArray(cPosLoc)
        GLES20.glVertexAttribPointer(cPosLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)
        GLES20.glEnableVertexAttribArray(cTexLoc)
        GLES20.glVertexAttribPointer(cTexLoc, 2, GLES20.GL_FLOAT, false, 0, screenTexCoordBuffer)
        GLES20.glActiveTexture(VideoTextureUnits.glTextureEnum(VideoTextureUnits.SCENE_COLOR))
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTexIds[0])
        GLES20.glUniform1i(cTexUniform, VideoTextureUnits.SCENE_COLOR)
        if (cCropScaleUniform >= 0) {
            GLES20.glUniform2f(cCropScaleUniform, transform.cropScaleX, transform.cropScaleY)
        }
        GLES20.glUniform1i(cRotationUniform, PreviewTransformMath.normalizeDegrees(transform.rotationDegrees))
        if (cMirrorXUniform >= 0) GLES20.glUniform1f(cMirrorXUniform, if (transform.mirrorHorizontal) 1f else 0f)
        if (cMirrorYUniform >= 0) GLES20.glUniform1f(cMirrorYUniform, if (transform.mirrorVertical) 1f else 0f)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        if (checkErr) checkGlError("fast_copy_pass")
    }

    private fun drawFusedYuvPass(
        frame: YuvFrameSlot,
        transform: YuvAspectCropCalculator.RenderTargetTransform,
        eis: EisFrameTransform,
        checkErr: Boolean,
        targetFbo: Int = 0,
        forceSensorSpace: Boolean = false
    ) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, targetFbo)
        if (forceSensorSpace) {
            GLES20.glViewport(0, 0, frame.width.coerceAtLeast(1), frame.height.coerceAtLeast(1))
        } else {
            GLES20.glViewport(0, 0, transform.outputWidth.coerceAtLeast(1), transform.outputHeight.coerceAtLeast(1))
        }
        GLES20.glUseProgram(fusedProgram)

        GLES20.glEnableVertexAttribArray(fPosLoc)
        GLES20.glVertexAttribPointer(fPosLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)
        GLES20.glEnableVertexAttribArray(fYuvTexLoc)
        GLES20.glVertexAttribPointer(fYuvTexLoc, 2, GLES20.GL_FLOAT, false, 0, yuvTexCoordBuffer)

        bindYuvTexturesExplicit(frame)
        GLES20.glUniform1i(fYTexUniform, VideoTextureUnits.Y_PLANE)
        GLES20.glUniform1i(fUTexUniform, VideoTextureUnits.U_PLANE)
        GLES20.glUniform1i(fVTexUniform, VideoTextureUnits.V_PLANE)
        GLES20.glUniform1i(fUvTexUniform, VideoTextureUnits.UV_PACKED)
        GLES20.glUniform1i(fUvPackedModeUniform, frame.uvLayout.shaderMode)
        GLES20.glActiveTexture(VideoTextureUnits.glTextureEnum(VideoTextureUnits.LUT_3D))
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTexId)
        GLES20.glUniform1i(fLutTexUniform, VideoTextureUnits.LUT_3D)

        GLES20.glUniform1i(fColorMatrixModeUniform, frame.colorMatrixMode)
        if (fColorRangeLimitedUniform >= 0) {
            GLES20.glUniform1i(fColorRangeLimitedUniform, frame.colorRangeLimited)
        }
        uploadEisMeshUniforms(
            offsetLoc = fEisOffsetUniform,
            zoomInvLoc = fEisZoomInvUniform,
            rotLoc = fEisRotUniform,
            rowOffsetLoc = fEisRowOffsetUniform,
            rowRotLoc = fEisRowRotUniform,
            rigidModeLoc = fEisRigidUniform,
            eis = eis
        )
        if (fFrameSizeUniform >= 0) GLES20.glUniform2f(fFrameSizeUniform, frame.width.toFloat(), frame.height.toFloat())
        if (forceSensorSpace) {
            GLES20.glUniform1i(fRotationUniform, 0)
            if (fCropScaleUniform >= 0) GLES20.glUniform2f(fCropScaleUniform, 1f, 1f)
            if (fMirrorXUniform >= 0) GLES20.glUniform1f(fMirrorXUniform, 0f)
            if (fMirrorYUniform >= 0) GLES20.glUniform1f(fMirrorYUniform, 0f)
        } else {
            GLES20.glUniform1i(fRotationUniform, PreviewTransformMath.normalizeDegrees(transform.rotationDegrees))
            if (fCropScaleUniform >= 0) GLES20.glUniform2f(fCropScaleUniform, transform.cropScaleX, transform.cropScaleY)
            if (fMirrorXUniform >= 0) GLES20.glUniform1f(fMirrorXUniform, if (transform.mirrorHorizontal) 1f else 0f)
            if (fMirrorYUniform >= 0) GLES20.glUniform1f(fMirrorYUniform, if (transform.mirrorVertical) 1f else 0f)
        }

        GLES20.glUniform1i(fLogModeUniform, activeLogProfile.shaderMode)
        GLES20.glUniform1f(fUseBt2020Uniform, if (activeUseBt2020) 1f else 0f)
        GLES20.glUniform1f(fLutEnabledUniform, if (activeBakedLutData != null) 1f else 0f)
        GLES20.glUniform1f(fLutIntensityUniform, activeBakedLutIntensity)
        val fLutSize = lutTexSize.toFloat().coerceAtLeast(2f)
        GLES20.glUniform1f(fLutSizeUniform, fLutSize)
        if (fLutMaxIdxUniform >= 0) GLES20.glUniform1f(fLutMaxIdxUniform, fLutSize - 1f)
        if (fLutInvSizeUniform >= 0) GLES20.glUniform1f(fLutInvSizeUniform, 1f / fLutSize)
        if (fLutInvAtlasWUniform >= 0) GLES20.glUniform1f(fLutInvAtlasWUniform, 1f / (fLutSize * fLutSize))
        uploadVideoEditUniforms(
            enabledLoc = fEditEnabledUniform,
            contrastLoc = fEditContrastUniform,
            shadowContrastLoc = fEditShadowContrastUniform,
            tonalityLoc = fEditTonalityUniform,
            shadowsLoc = fEditShadowsUniform,
            highlightsLoc = fEditHighlightsUniform,
            sharpnessLoc = fEditSharpnessUniform,
            noiseReductionLoc = fEditNoiseReductionUniform,
            saturationLoc = fEditSaturationUniform,
            warmthLoc = fEditWarmthUniform
        )
        uploadAdaptiveShadowUniforms(
            recoveryLoc = fAutoShadowRecoveryUniform,
            ceilingLoc = fAutoShadowCeilingUniform,
            highlightGuardLoc = fAutoHighlightGuardUniform,
            noiseGuardLoc = fAutoShadowNoiseGuardUniform,
            localMixLoc = fAutoLocalContrastMixUniform
        )
        uploadPerceptualDepthUniforms(
            strengthLoc = fPdrStrengthUniform,
            reliefLoc = fPdrReliefGainUniform,
            textureLoc = fPdrTextureGainUniform,
            chromaLoc = fPdrChromaConstancyUniform,
            noiseFloorLoc = fPdrNoiseFloorUniform,
            shadowAnchorLoc = fPdrShadowAnchorUniform,
            highlightCharLoc = fPdrHighlightCharUniform,
            noiseGuardLoc = fPdrNoiseGuardUniform,
            scenePivotLoc = fPdrScenePivotUniform
        )
        uploadTransitionUniforms(
            scaleLoc = fTransitionScaleUniform,
            gainLoc = fTransitionGainUniform,
            rgbGainLoc = fTransitionRgbGainUniform
        )
        uploadAdaptiveSharpnessUniforms(
            edgeScaleLoc = fAdaptEdgeScaleUniform,
            microGainLoc = fAdaptMicroGainUniform,
            cardRadiusLoc = fAdaptCardRadiusUniform,
            diagRadiusLoc = fAdaptDiagRadiusUniform,
            coringLoc = fAdaptCoringUniform,
            haloLimitLoc = fAdaptHaloLimitUniform,
            sliderHaloExtraLoc = fAdaptSliderHaloExtraUniform,
            nrTextureGuardLoc = fAdaptNrTextureGuardUniform
        )

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        if (checkErr) checkGlError("fused_yuv_pass")
    }

    private fun uploadVideoEditUniforms(
        enabledLoc: Int,
        contrastLoc: Int,
        shadowContrastLoc: Int,
        tonalityLoc: Int,
        shadowsLoc: Int,
        highlightsLoc: Int,
        sharpnessLoc: Int,
        noiseReductionLoc: Int,
        saturationLoc: Int,
        warmthLoc: Int
    ) {
        val edit = activeVideoEdit
        val enabled = edit.isActive
        if (enabledLoc >= 0) GLES20.glUniform1f(enabledLoc, if (enabled) 1f else 0f)
        if (!enabled) {
            // Explicitly clear detail/denoise uniforms so no driver caches stale values.
            if (sharpnessLoc >= 0) GLES20.glUniform1f(sharpnessLoc, 0f)
            if (noiseReductionLoc >= 0) GLES20.glUniform1f(noiseReductionLoc, 0f)
            return
        }
        if (contrastLoc >= 0) GLES20.glUniform1f(contrastLoc, edit.contrast)
        if (shadowContrastLoc >= 0) GLES20.glUniform1f(shadowContrastLoc, edit.shadowContrast)
        if (tonalityLoc >= 0) GLES20.glUniform1f(tonalityLoc, edit.tonality)
        if (shadowsLoc >= 0) GLES20.glUniform1f(shadowsLoc, edit.shadows)
        if (highlightsLoc >= 0) GLES20.glUniform1f(highlightsLoc, edit.highlights)
        if (sharpnessLoc >= 0) GLES20.glUniform1f(sharpnessLoc, edit.sharpness.coerceIn(0f, 1f))
        if (noiseReductionLoc >= 0) GLES20.glUniform1f(noiseReductionLoc, edit.noiseReduction.coerceIn(0f, 1f))
        if (saturationLoc >= 0) GLES20.glUniform1f(saturationLoc, edit.saturation)
        if (warmthLoc >= 0) GLES20.glUniform1f(warmthLoc, edit.warmth)
    }

    private fun uploadAdaptiveShadowUniforms(
        recoveryLoc: Int,
        ceilingLoc: Int,
        highlightGuardLoc: Int,
        noiseGuardLoc: Int,
        localMixLoc: Int
    ) {
        val p = if (adaptiveShadowEnabled) adaptiveShadowController.currentParams else AdaptiveShadowToneParams.NEUTRAL
        if (recoveryLoc >= 0) GLES20.glUniform1f(recoveryLoc, p.shadowRecovery)
        if (ceilingLoc >= 0) GLES20.glUniform1f(ceilingLoc, p.shadowCeiling)
        if (highlightGuardLoc >= 0) GLES20.glUniform1f(highlightGuardLoc, p.highlightGuard)
        if (noiseGuardLoc >= 0) GLES20.glUniform1f(noiseGuardLoc, p.noiseGuard)
        if (localMixLoc >= 0) GLES20.glUniform1f(localMixLoc, p.localContrastMix)
    }

    private fun uploadPerceptualDepthUniforms(
        strengthLoc: Int,
        reliefLoc: Int,
        textureLoc: Int,
        chromaLoc: Int,
        noiseFloorLoc: Int,
        shadowAnchorLoc: Int,
        highlightCharLoc: Int,
        noiseGuardLoc: Int,
        scenePivotLoc: Int
    ) {
        val p = if (perceptualDepthEnabled) perceptualDepthController.currentParams else PerceptualDepthParams.NEUTRAL
        if (strengthLoc >= 0) GLES20.glUniform1f(strengthLoc, p.strength)
        if (reliefLoc >= 0) GLES20.glUniform1f(reliefLoc, p.reliefGain)
        if (textureLoc >= 0) GLES20.glUniform1f(textureLoc, p.textureGain)
        if (chromaLoc >= 0) GLES20.glUniform1f(chromaLoc, p.chromaConstancy)
        if (noiseFloorLoc >= 0) GLES20.glUniform1f(noiseFloorLoc, p.noiseFloor)
        if (shadowAnchorLoc >= 0) GLES20.glUniform1f(shadowAnchorLoc, p.shadowAnchor)
        if (highlightCharLoc >= 0) GLES20.glUniform1f(highlightCharLoc, p.highlightChar)
        if (noiseGuardLoc >= 0) GLES20.glUniform1f(noiseGuardLoc, p.noiseGuard)
        if (scenePivotLoc >= 0) GLES20.glUniform1f(scenePivotLoc, p.scenePivot)
    }

    private fun uploadTransitionUniforms(
        scaleLoc: Int,
        gainLoc: Int,
        rgbGainLoc: Int
    ) {
        val ts = transitionEngine.sample(
            outState = transitionScratch,
            frameTimestampNs = activeRenderFrameTimestampNs
        )
        if (scaleLoc >= 0) GLES20.glUniform1f(scaleLoc, ts.scale)
        if (gainLoc >= 0) GLES20.glUniform1f(gainLoc, ts.exposureGain)
        if (rgbGainLoc >= 0) {
            GLES20.glUniform3f(
                rgbGainLoc,
                ts.rgbR * aiWbTrimR,
                ts.rgbG * aiWbTrimG,
                ts.rgbB * aiWbTrimB
            )
        }
    }

    private fun uploadAdaptiveSharpnessUniforms(
        edgeScaleLoc: Int,
        microGainLoc: Int,
        cardRadiusLoc: Int,
        diagRadiusLoc: Int,
        coringLoc: Int,
        haloLimitLoc: Int,
        sliderHaloExtraLoc: Int,
        nrTextureGuardLoc: Int
    ) {
        val p = if (adaptiveSharpnessEnabled) {
            adaptiveSharpnessController.currentParams
        } else {
            AdaptiveSharpnessParams.NEUTRAL_PASSTHROUGH
        }
        if (edgeScaleLoc >= 0) GLES20.glUniform1f(edgeScaleLoc, p.edgeScale)
        if (microGainLoc >= 0) GLES20.glUniform1f(microGainLoc, p.microTextureGain)
        if (cardRadiusLoc >= 0) GLES20.glUniform1f(cardRadiusLoc, p.cardRadiusPx)
        if (diagRadiusLoc >= 0) GLES20.glUniform1f(diagRadiusLoc, p.diagRadiusPx)
        if (coringLoc >= 0) GLES20.glUniform1f(coringLoc, p.coringThreshold)
        if (haloLimitLoc >= 0) GLES20.glUniform1f(haloLimitLoc, p.haloLimit)
        if (sliderHaloExtraLoc >= 0) GLES20.glUniform1f(sliderHaloExtraLoc, p.sliderHaloExtra)
        if (nrTextureGuardLoc >= 0) GLES20.glUniform1f(nrTextureGuardLoc, p.nrTextureGuard)
    }

    private fun renderAndEncodeFrame(
        frame: YuvFrameSlot,
        precomputedEis: EisFrameTransform? = null
    ) {
        val frameStartNs = System.nanoTime()
        activeRenderFrameTimestampNs = frame.timestampNs
        lastRenderedLensGeneration = frame.lensGeneration
        if (frame.timestampNs > 0L) lastRenderedLensFrameTimestampNs = frame.timestampNs
        val nextFrameIdx = processedFrames.get() + 1L
        val checkErr = shouldCheckGlError(nextFrameIdx)
        try {
            val relativePtsNs = ptsTracker.nextPtsNs(frame.timestampNs, frameStartNs)
            val nativeMatch = frame.width == encoderWidth && frame.height == encoderHeight
            val eis = precomputedEis ?: calculateEisTransform(
                motionTimestampNs = frame.motionTimestampNs,
                width = frame.width,
                height = frame.height
            )
            eisLastTransform = eis
            if (firstFrameWallMs == 0L) {
                firstFrameWallMs = SystemClock.elapsedRealtime()
            }
            if (!nativeMatch && !loggedFirstGpuProcessed) {
                Log.w(
                    tag,
                    "RESOLUTION MISMATCH: camera supplied ${frame.width}x${frame.height} while encoder is ${encoderWidth}x${encoderHeight}. " +
                        "Do NOT report this clip as native ${encoderWidth}x${encoderHeight} sensor input!"
                )
            }

            val useSemiPlanar = frame.uvLayout != YuvPlanePacker.SemiPlanarLayout.NONE
            val expectedY = frame.width * frame.height
            val expectedC = (frame.width / 2) * (frame.height / 2)
            val uvOk = if (useSemiPlanar) {
                frame.uvBuf.remaining() >= expectedC * 2
            } else {
                frame.uBuf.remaining() >= expectedC && frame.vBuf.remaining() >= expectedC
            }
            if (frame.yBuf.remaining() < expectedY || !uvOk) {
                droppedFrames.incrementAndGet()
                Log.e(tag, "Short YUV buffer rejected: y=${frame.yBuf.remaining()}/$expectedY layout=${frame.uvLayout}")
                return
            }

            // Compute independent, stretch-free camera transforms directly from true sensor dimensions.
            val transforms = YuvAspectCropCalculator.computeSharedFrameTransforms(
                inputWidth = frame.width,
                inputHeight = frame.height,
                encoderWidth = encoderWidth,
                encoderHeight = encoderHeight,
                previewWidth = previewOutputWidth.coerceAtLeast(16),
                previewHeight = previewOutputHeight.coerceAtLeast(16),
                // YUV planes are raw sensor pixels. Use the same canonical orientation as
                // MediaMuxer.setOrientationHint(), not ImageProxy metadata which can lag or
                // differ after display rotation changes.
                previewRotationDegrees = previewOutputRotationDegrees,
                isFrontCamera = activeIsFrontCamera,
                mirrorPreview = activeMirrorPreview,
                encoderOrientationHintDegrees = orientationHintDegrees
            )

            // Upload tightly packed Y + (NV12/NV21 UV OR planar U/V) planes to dedicated GPU units 0..3.
            // GL_UNPACK_ALIGNMENT=1 is configured once in initGlResources() and never altered.
            val uploadStartNs = System.nanoTime()
            ensureYuvTextures(frame.width, frame.height, useSemiPlanar)

            GLES20.glActiveTexture(VideoTextureUnits.glTextureEnum(VideoTextureUnits.Y_PLANE))
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, yuvTexIds[0])
            GLES20.glTexSubImage2D(
                GLES20.GL_TEXTURE_2D, 0, 0, 0, frame.width, frame.height,
                GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, frame.yBuf
            )

            if (useSemiPlanar) {
                GLES20.glActiveTexture(VideoTextureUnits.glTextureEnum(VideoTextureUnits.UV_PACKED))
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, uvPackedTexId)
                GLES20.glTexSubImage2D(
                    GLES20.GL_TEXTURE_2D, 0, 0, 0, frame.width / 2, frame.height / 2,
                    GLES20.GL_LUMINANCE_ALPHA, GLES20.GL_UNSIGNED_BYTE, frame.uvBuf
                )
            } else {
                GLES20.glActiveTexture(VideoTextureUnits.glTextureEnum(VideoTextureUnits.U_PLANE))
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, yuvTexIds[1])
                GLES20.glTexSubImage2D(
                    GLES20.GL_TEXTURE_2D, 0, 0, 0, frame.width / 2, frame.height / 2,
                    GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, frame.uBuf
                )
                GLES20.glActiveTexture(VideoTextureUnits.glTextureEnum(VideoTextureUnits.V_PLANE))
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, yuvTexIds[2])
                GLES20.glTexSubImage2D(
                    GLES20.GL_TEXTURE_2D, 0, 0, 0, frame.width / 2, frame.height / 2,
                    GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, frame.vBuf
                )
            }
            if (checkErr) checkGlError("yuv_upload")
            val uploadNs = System.nanoTime() - uploadStartNs

            // Dispatch non-blocking real-time AI portrait segmentation directly from packed YUV planes
            // using the exact same shared PortraitAiEngine (selfie_segmenter.tflite, 244 KB) that powers
            // Front Portrait Photo — for both front and rear Portrait Video, with zero heavy depth model.
            // Mask+Depth (GL_LUMINANCE_ALPHA) stays strictly on VideoTextureUnits.PORTRAIT_MASK (GL_TEXTURE4).
            val aiEngine = portraitAiEngine
            val selectedLabel = if (aiEngine != null) {
                "PortraitAiShared(${PortraitAiEngine.MODEL_REALTIME_ASSET})"
            } else {
                "none"
            }
            val lensKey = currentLensKey()
            if (activeBokehLevel > 0.05f && aiEngine != null) {
                if (selectedLabel != activePortraitEngineLabel) {
                    activePortraitEngineLabel = selectedLabel
                    loggedFirstPortraitMask = false
                    Log.i(
                        "[PORTRAIT_VIDEO]",
                        "Selected engine=$selectedLabel front=$activeIsFrontCamera " +
                            "lensKey=$lensKey bokeh=${"%.2f".format(Locale.US, activeBokehLevel)} style=${activeBokehStyle.label}"
                    )
                }
                if (useSemiPlanar) {
                    aiEngine.submitPackedSemiPlanarYuvFrame(
                        yBuf = frame.yBuf,
                        uvBuf = frame.uvBuf,
                        isNv21 = frame.uvLayout == YuvPlanePacker.SemiPlanarLayout.NV21,
                        width = frame.width,
                        height = frame.height,
                        rotationDegrees = transforms.maskRotationDegrees,
                        mirrorHorizontal = transforms.maskMirrorHorizontal,
                        frameTimestampNs = frame.timestampNs,
                        lensKey = lensKey,
                        onMaskReady = { maskFrame -> pendingMaskRef.set(maskFrame) }
                    )
                } else {
                    aiEngine.submitPackedYuvFrame(
                        yBuf = frame.yBuf,
                        uBuf = frame.uBuf,
                        vBuf = frame.vBuf,
                        width = frame.width,
                        height = frame.height,
                        rotationDegrees = transforms.maskRotationDegrees,
                        mirrorHorizontal = transforms.maskMirrorHorizontal,
                        frameTimestampNs = frame.timestampNs,
                        lensKey = lensKey,
                        onMaskReady = { maskFrame -> pendingMaskRef.set(maskFrame) }
                    )
                }
                val latestMask = pendingMaskRef.get()
                if (latestMask != null && maskTexId != 0) {
                    val lensMatches = latestMask.lensKey == lensKey
                    val timestampDeltaNs = if (latestMask.frameTimestampNs > 0L && frame.timestampNs > 0L) {
                        frame.timestampNs - latestMask.frameTimestampNs
                    } else 0L
                    val futureTimestampJump = timestampDeltaNs < -80_000_000L
                    val olderThanUploaded = latestMask.lensKey == uploadedMaskLensKey &&
                        latestMask.frameTimestampNs > 0L &&
                        uploadedMaskTimestampNs > 0L &&
                        latestMask.frameTimestampNs < uploadedMaskTimestampNs
                    val (softAgeNs, hardAgeNs) = PortraitMaskMath.computeAdaptiveMaskAgeBoundsNs(latestMask.inferenceMs)
                    if (!lensMatches || futureTimestampJump) {
                        hasUploadedMask = false
                        bokehPyramidReady = false
                        currentMaskConfidence = 0f
                        if (portraitDiagFrames == 0L || portraitDiagFrames % 60L == 0L) {
                            val ageMs = timestampDeltaNs / 1_000_000f
                            Log.w(
                                "[PORTRAIT_VIDEO]",
                                "Mask rejected by freshness/lens check: ageMs=${"%.1f".format(Locale.US, ageMs)} " +
                                    "softMs=${softAgeNs / 1_000_000L} hardMs=${hardAgeNs / 1_000_000L} " +
                                    "inferMs=${"%.1f".format(Locale.US, latestMask.inferenceMs)} " +
                                    "maskLens=${latestMask.lensKey} expectedLens=$lensKey"
                            )
                        }
                    } else if (!olderThanUploaded) {
                        // Mirror Front Portrait Photo (GlLutPreviewView): keep the valid matching-lens
                        // mask continuously active at full confidence instead of fading or blanking out
                        // to sharp during brief inference gaps.
                        currentMaskConfidence = 1.0f
                        if (latestMask.sequence != uploadedMaskSeq) {
                            val pixelN = latestMask.width * latestMask.height
                            val expectedLaBytes = pixelN * 2
                            val buf = maskByteBuffer?.takeIf { it.capacity() >= expectedLaBytes }
                                ?: ByteBuffer.allocateDirect(expectedLaBytes).also { maskByteBuffer = it }
                            buf.clear()
                            val laSrc = latestMask.maskDepthLaBytes
                            if (laSrc != null && laSrc.size >= expectedLaBytes) {
                                buf.put(laSrc, 0, expectedLaBytes)
                            } else {
                                // Legacy single-channel fallback: alpha in L, inverse alpha in A
                                val alphaSrc = latestMask.alphaBytes
                                for (i in 0 until pixelN) {
                                    val aByte = alphaSrc[i]
                                    buf.put(aByte)
                                    buf.put((255 - (aByte.toInt() and 0xFF)).toByte())
                                }
                            }
                            buf.position(0)
                            GLES20.glActiveTexture(VideoTextureUnits.glTextureEnum(VideoTextureUnits.PORTRAIT_MASK))
                            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTexId)
                            GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
                            if (uploadedMaskTexW != latestMask.width || uploadedMaskTexH != latestMask.height) {
                                GLES20.glTexImage2D(
                                    GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE_ALPHA,
                                    latestMask.width, latestMask.height, 0,
                                    GLES20.GL_LUMINANCE_ALPHA, GLES20.GL_UNSIGNED_BYTE, buf
                                )
                                uploadedMaskTexW = latestMask.width
                                uploadedMaskTexH = latestMask.height
                            } else {
                                GLES20.glTexSubImage2D(
                                    GLES20.GL_TEXTURE_2D, 0, 0, 0,
                                    latestMask.width, latestMask.height,
                                    GLES20.GL_LUMINANCE_ALPHA, GLES20.GL_UNSIGNED_BYTE, buf
                                )
                            }
                            uploadedMaskSeq = latestMask.sequence
                            uploadedMaskRotDeg = latestMask.rotationDegrees
                            uploadedMaskMirrorX = latestMask.mirrorHorizontal
                            uploadedMaskLensKey = latestMask.lensKey
                            uploadedMaskTimestampNs = latestMask.frameTimestampNs
                            hasUploadedMask = true
                            if (!loggedFirstPortraitMask) {
                                loggedFirstPortraitMask = true
                                Log.i(
                                    "[PORTRAIT_VIDEO]",
                                    "First mask uploaded engine=$selectedLabel front=$activeIsFrontCamera " +
                                        "accel=${latestMask.acceleratorLabel} size=${latestMask.width}x${latestMask.height} " +
                                        "rot=${latestMask.rotationDegrees} mirror=${latestMask.mirrorHorizontal} " +
                                        "infer=${"%.1f".format(Locale.US, latestMask.inferenceMs)}ms"
                                )
                            }
                        } else if (!hasUploadedMask && latestMask.lensKey == uploadedMaskLensKey) {
                            // Recover cleanly if a transient freshness dip cleared hasUploadedMask while
                            // the matching texture is already resident on the GPU.
                            hasUploadedMask = true
                        }
                    }
                }
                portraitDiagFrames++
                if (portraitDiagFrames == 1L || portraitDiagFrames % 60L == 0L) {
                    val ageMs = latestMask?.let {
                        if (it.frameTimestampNs > 0L && frame.timestampNs > 0L) {
                            (frame.timestampNs - it.frameTimestampNs) / 1_000_000f
                        } else 0f
                    } ?: -1f
                    Log.i(
                        "[PORTRAIT_VIDEO]",
                        "frame=$portraitDiagFrames engine=$selectedLabel front=$activeIsFrontCamera " +
                            "recording=${videoEncoder != null} bokeh=${"%.2f".format(Locale.US, activeBokehLevel)} " +
                            "hasMask=$hasUploadedMask pyramid=$bokehPyramidReady " +
                            "conf=${"%.2f".format(Locale.US, currentMaskConfidence)} " +
                            "maskSeq=$uploadedMaskSeq ageMs=${"%.1f".format(Locale.US, ageMs)} " +
                            "inferMs=${"%.1f".format(Locale.US, latestMask?.inferenceMs ?: -1f)}"
                    )
                }
            } else if (activeBokehLevel <= 0.05f) {
                hasUploadedMask = false
                bokehPyramidReady = false
                currentMaskConfidence = 0f
            } else if (portraitDiagFrames == 0L) {
                portraitDiagFrames++
                Log.w(
                    "[PORTRAIT_VIDEO]",
                    "bokeh=${"%.2f".format(Locale.US, activeBokehLevel)} requested but no portrait engine attached!"
                )
            }

            // Keep non-beauty, non-bokeh frames on the fused 1-pass shader to avoid allocating/copying
            // a 33 MB 4K RGBA FBO per frame.
            val useFusedSinglePass = activeBeautyLevel <= 0.01f &&
                activeBokehLevel <= 0.05f

            if (adaptiveSharpnessEnabled) {
                adaptiveSharpnessController.updateResolution(frame.width, frame.height)
                val adapt = adaptiveSharpnessController.step(frameStartNs)
                val nowMs = SystemClock.uptimeMillis()
                val band = (eisZoomRatio * 2f).toInt()
                val sharpKey = "${adapt.profile.label}_${band}"
                if (sharpKey != lastAdaptiveSharpLogKey &&
                    (lastAdaptiveSharpLogMs == 0L || nowMs - lastAdaptiveSharpLogMs >= 1_500L)
                ) {
                    lastAdaptiveSharpLogKey = sharpKey
                    lastAdaptiveSharpLogMs = nowMs
                    Log.i(
                        tag,
                        "[ADAPTIVE_SHARP] profile=${adapt.profile.label} zoom=${"%.2f".format(Locale.US, eisZoomRatio)}x " +
                            "curve=${"%.2f".format(Locale.US, adapt.zoomMultiplier)} edge=${"%.2f".format(Locale.US, adapt.edgeScale)} " +
                            "micro=${"%.3f".format(Locale.US, adapt.microTextureGain)} coring=${"%.4f".format(Locale.US, adapt.coringThreshold)} " +
                            "halo=${"%.3f".format(Locale.US, adapt.haloLimit)} nrGuard=${"%.2f".format(Locale.US, adapt.nrTextureGuard)} " +
                            "noise=${"%.2f".format(Locale.US, adapt.noiseFactor)}"
                    )
                }
            }
            val heavySpatialShaderActive =
                (activeVideoEdit.isActive && (activeVideoEdit.noiseReduction > 0.005f || activeVideoEdit.sharpness > 0.005f)) ||
                    (perceptualDepthEnabled && perceptualDepthController.currentParams.strength > 0.004f) ||
                    (adaptiveSharpnessEnabled && adaptiveSharpnessController.currentParams.microTextureGain > 0.004f)
            val gpuStartNs = System.nanoTime()
            if (useFusedSinglePass) {
                if (videoEncoder != null) {
                    val shareHeavyPass = heavySpatialShaderActive &&
                        previewEglSurface != EGL14.EGL_NO_SURFACE &&
                        fastCopyProgram != 0
                    if (shareHeavyPass) {
                        // Execute expensive NR/Sharpness/PDR/Log/LUT shader ONCE at native sensor
                        // resolution into fboIds[0], then 1-tap copy identically to encoder + preview.
                        ensureFboSize(frame.width, frame.height)
                        drawFusedYuvPass(
                            frame, transforms.encoder, eis = eis, checkErr = checkErr,
                            targetFbo = fboIds[0], forceSensorSpace = true
                        )
                        drawFastCopyPass(transforms.encoder, checkErr = false)
                    } else {
                        drawFusedYuvPass(frame, transforms.encoder, eis = eis, checkErr = checkErr)
                    }
                    EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, relativePtsNs)
                    val swapped = EGL14.eglSwapBuffers(eglDisplay, eglSurface)
                    if (!swapped) {
                        val eglErr = EGL14.eglGetError()
                        gpuErrorCount.incrementAndGet()
                        lastGpuError = "encoder eglSwapBuffers failed: 0x${Integer.toHexString(eglErr)}"
                        Log.e(tag, lastGpuError!!)
                        droppedFrames.incrementAndGet()
                        return
                    }
                    scheduleAsyncVideoDrain()

                    if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
                        check(EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)) {
                            "eglMakeCurrent(preview) failed"
                        }
                        if (shareHeavyPass) {
                            drawFastCopyPass(transforms.preview, checkErr = false)
                        } else {
                            drawFusedYuvPass(frame, transforms.preview, eis = eis, checkErr = false)
                        }
                        check(EGL14.eglSwapBuffers(eglDisplay, previewEglSurface)) { "preview eglSwapBuffers failed" }
                        check(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                            "eglMakeCurrent(encoder) restore failed"
                        }
                    }
                } else {
                    drawFusedYuvPass(frame, transforms.preview, eis = eis, checkErr = checkErr)
                    check(EGL14.eglSwapBuffers(eglDisplay, eglSurface)) { "preview eglSwapBuffers failed" }
                }
            } else {
                // Multi-pass FBO path used when spatial bilateral (low light boost), Face Beauty, or Portrait Bokeh run.
                // Pass 1 renders uncropped, unrotated sensor pixels into fboIds[0] sized to frame.width x frame.height.
                ensureFboSize(frame.width, frame.height)
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboIds[0])
                GLES20.glViewport(0, 0, frame.width, frame.height)
                GLES20.glUseProgram(processProgram)

                GLES20.glEnableVertexAttribArray(pPosLoc)
                GLES20.glVertexAttribPointer(pPosLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)
                GLES20.glEnableVertexAttribArray(pYuvTexLoc)
                GLES20.glVertexAttribPointer(pYuvTexLoc, 2, GLES20.GL_FLOAT, false, 0, yuvTexCoordBuffer)
                GLES20.glEnableVertexAttribArray(pScreenTexLoc)
                GLES20.glVertexAttribPointer(pScreenTexLoc, 2, GLES20.GL_FLOAT, false, 0, screenTexCoordBuffer)

                bindYuvTexturesExplicit(frame)
                GLES20.glUniform1i(pYTexUniform, VideoTextureUnits.Y_PLANE)
                GLES20.glUniform1i(pUTexUniform, VideoTextureUnits.U_PLANE)
                GLES20.glUniform1i(pVTexUniform, VideoTextureUnits.V_PLANE)
                GLES20.glUniform1i(pUvTexUniform, VideoTextureUnits.UV_PACKED)
                GLES20.glUniform1i(pUvPackedModeUniform, frame.uvLayout.shaderMode)
                if (pColorMatrixModeUniform >= 0) {
                    GLES20.glUniform1i(pColorMatrixModeUniform, frame.colorMatrixMode)
                }
                if (pColorRangeLimitedUniform >= 0) {
                    GLES20.glUniform1i(pColorRangeLimitedUniform, frame.colorRangeLimited)
                }
                uploadEisMeshUniforms(
                    offsetLoc = pEisOffsetUniform,
                    zoomInvLoc = pEisZoomInvUniform,
                    rotLoc = pEisRotUniform,
                    rowOffsetLoc = pEisRowOffsetUniform,
                    rowRotLoc = pEisRowRotUniform,
                    rigidModeLoc = pEisRigidUniform,
                    eis = eis
                )
                if (pFrameSizeUniform >= 0) {
                    GLES20.glUniform2f(pFrameSizeUniform, frame.width.toFloat(), frame.height.toFloat())
                }
                if (pRotationUniform >= 0) {
                    GLES20.glUniform1i(pRotationUniform, 0)
                }
                if (pCropScaleUniform >= 0) {
                    GLES20.glUniform2f(pCropScaleUniform, 1f, 1f)
                }
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                if (checkErr) checkGlError("pass1_yuv_process")

                // Pass 1.5: Downscaled separable foreground-excluded optical bokeh pyramid (only when active)
                if (activeBokehLevel > 0.05f && hasUploadedMask) {
                    drawBokehPyramidPasses(eis = eis, checkErr = checkErr)
                } else {
                    bokehPyramidReady = false
                }

                // Pass 2: Independent target crop/orientation/mirror directly from the uncropped sensor FBO.
                if (videoEncoder != null) {
                    drawBlitPass(transforms.encoder, eis = eis, checkErr = checkErr)
                    EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, relativePtsNs)
                    val swapped = EGL14.eglSwapBuffers(eglDisplay, eglSurface)
                    if (!swapped) {
                        val eglErr = EGL14.eglGetError()
                        gpuErrorCount.incrementAndGet()
                        lastGpuError = "encoder eglSwapBuffers failed: 0x${Integer.toHexString(eglErr)}"
                        Log.e(tag, lastGpuError!!)
                        droppedFrames.incrementAndGet()
                        return
                    }
                    scheduleAsyncVideoDrain()

                    if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
                        check(EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)) {
                            "eglMakeCurrent(preview) failed"
                        }
                        drawBlitPass(transforms.preview, eis = eis, checkErr = false)
                        check(EGL14.eglSwapBuffers(eglDisplay, previewEglSurface)) { "preview eglSwapBuffers failed" }
                        check(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                            "eglMakeCurrent(encoder) restore failed"
                        }
                    }
                } else {
                    drawBlitPass(transforms.preview, eis = eis, checkErr = checkErr)
                    check(EGL14.eglSwapBuffers(eglDisplay, eglSurface)) { "preview eglSwapBuffers failed" }
                }
            }
            val gpuNs = System.nanoTime() - gpuStartNs
            val totalNs = System.nanoTime() - frame.ingestStartNs
            val budgetNs = (1_000_000_000L / targetFps.coerceAtLeast(1))
            metricsTracker.record(frame.packDurationNs, uploadNs, gpuNs, totalNs, budgetNs)

            if (awaitingFirstPostSwitchFrame) {
                awaitingFirstPostSwitchFrame = false
                val gapNs = (System.nanoTime() - switchCommitWallNs).coerceAtLeast(0L)
                lastSwitchFirstFrameGapMs = gapNs / 1_000_000f
                lastSwitchPeakGpuMs = gpuNs / 1_000_000f
            } else if (switchWindowFramesRemaining > 0) {
                val gpuMs = gpuNs / 1_000_000f
                if (gpuMs > lastSwitchPeakGpuMs) lastSwitchPeakGpuMs = gpuMs
                switchWindowFramesRemaining--
                if (switchWindowFramesRemaining == 0) {
                    Log.i(
                        "[SWITCH_PERF]",
                        "res=${encoderWidth}x${encoderHeight}@${targetFps}fps lens=${currentLensKey()} " +
                            "firstFrameGapMs=${"%.1f".format(Locale.US, lastSwitchFirstFrameGapMs)} " +
                            "peakGpuMs=${"%.2f".format(Locale.US, lastSwitchPeakGpuMs)} " +
                            "stalePreSwitchDrops=$switchStaleDrops windowDrops=$switchWindowDrops " +
                            "texPoolSize=${yuvTextureSetPool.size} warm=$prewarmedSwitchActive"
                    )
                }
            } else if (!standbyTexPrewarmed &&
                prewarmStandbyWidth > 0 && prewarmStandbyHeight > 0 &&
                (prewarmStandbyWidth != frame.width || prewarmStandbyHeight != frame.height) &&
                yuvTextureSetPool.size < 2
            ) {
                // Pre-allocate the standby resolution texture set once during idle preview/recording
                // so the very first Main -> Ultra-Wide 4K switch avoids glTexImage2D stalls.
                standbyTexPrewarmed = true
                val curSet = activeYuvTexSet
                ensureYuvTextures(prewarmStandbyWidth, prewarmStandbyHeight, useSemiPlanar)
                if (curSet != null) applyActiveYuvTextureSet(curSet)
            }

            val totalOk = processedFrames.incrementAndGet()
            if (gyroEisEnabled && (totalOk == 1L || totalOk % 120L == 0L)) {
                val tracker = gyroTrackerForEis
                val activeSt = dualLensEisCoordinator.activeState()
                val activeClk = activeSt?.clockSync ?: eisClockSync
                val activeLa = activeSt?.lookahead ?: eisLookahead
                val (statusStr, failReason) = dualLensEisCoordinator.statusForLens(
                    state = activeSt,
                    eisEnabled = gyroEisEnabled,
                    gyroActive = tracker != null && tracker.isActive,
                    focalLengthPx = eisFocalLengthPx
                )
                val rollDeg = Math.toDegrees(eis.rollRadians.toDouble())
                Log.i(
                    "[EIS+]",
                    "gpuFrame=$totalOk lens=${currentLensKey()} status=$statusStr" +
                        (if (failReason != null) " reason=$failReason" else "") +
                        " tsSrc=${if (activeClk.isRealtimeSource) "REALTIME" else "BRIDGED"} " +
                        "sensorOrient=${eisSensorOrientationDeg} front=$activeIsFrontCamera " +
                        "gyroHz=${"%.0f".format(Locale.US, tracker?.estimatedHz ?: 0f)} " +
                        "samples=${tracker?.sampleCount ?: 0} zoom=${"%.2f".format(Locale.US, eisZoomRatio)}x " +
                        "crop=${"%.3f".format(Locale.US, eis.cropZoom)}x " +
                        "offsetPx=(${"%.2f".format(Locale.US, eis.rawCorrectionPxX)}, ${"%.2f".format(Locale.US, eis.rawCorrectionPxY)}) " +
                        "roll=${"%.2f".format(Locale.US, rollDeg)}deg " +
                        "la=${activeLa.pendingEmitCount}/${lastActiveLookaheadDepth} " +
                        "mode=${if (eis.mesh.rollingShutterActive) "RS_LINEAR" else "RIGID"} " +
                        "rs=${if (eis.mesh.rollingShutterActive) "${EisRowMeshTransform.ROW_BANDS}r/${"%.1f".format(Locale.US, eis.mesh.maxRowDeltaPx)}px" else "off"} " +
                        "integrated=${activeLa.integratedFrames + eisEngine.integratedFrames} held=${activeLa.heldFrames + eisEngine.heldFrames}"
                )
            }
            if (!loggedFirstGpuProcessed) {
                loggedFirstGpuProcessed = true
                reportStage(
                    YuvPipelineStage.FIRST_YUV_PROCESSED_GPU,
                    "input=${frame.width}x${frame.height} enc=${encoderWidth}x${encoderHeight} " +
                        "nativeMatch=$nativeMatch path=${frame.uvLayout.label}/${if (useFusedSinglePass) "1pass" else "2pass"} " +
                        "matrix=${ColorScience.matrixLabel(frame.colorMatrixMode)} " +
                        "range=${if (frame.colorRangeLimited == ColorScience.RANGE_LIMITED) "LIMITED" else "FULL"} " +
                        "glErr=${gpuErrorCount.get()} ptsMs=${relativePtsNs / 1_000_000L}"
                )
            }

            if (totalOk == 1L || totalOk % 30L == 0L) {
                val elapsedSec = ((SystemClock.elapsedRealtime() - firstFrameWallMs) / 1000f).coerceAtLeast(0.05f)
                val measuredFps = if (totalOk > 1L) totalOk / elapsedSec else 0f
                val snap = metricsTracker.snapshot()
                lastAvgGpuMsForDiag = snap.avgGpuMs
                lastPeakGpuMsForDiag = snap.peakTotalMs
                lastAvgTotalMsForDiag = snap.avgTotalMs
                thermalGovernor.recordGpuFrameTimeMs(snap.avgGpuMs)
                thermalGovernor.updateMemoryUsage(
                    usedBytes = runtimeMem.totalMemory() - runtimeMem.freeMemory(),
                    maxBytes = runtimeMem.maxMemory()
                )
                publishEisDiagnosticsSnapshot(frame, eis, totalOk)
                // Dynamically adjust bokeh FBO tier to maintain stable 30 FPS without reducing final video resolution!
                if (activeBokehLevel > 0.05f && snap.avgTotalMs > 0f) {
                    adaptiveBokehMaxSide = PortraitMaskMath.computeAdaptiveBokehMaxSide(
                        avgFrameMs = snap.avgTotalMs,
                        targetFps = targetFps,
                        currentMaxSide = adaptiveBokehMaxSide
                    )
                }
                val heapMb = ((runtimeMem.totalMemory() - runtimeMem.freeMemory()) / (1024f * 1024f))
                lastStats = YuvPipelineStats(
                    formatName = "YUV_420_888",
                    actualInputWidth = frame.width,
                    actualInputHeight = frame.height,
                    encoderWidth = encoderWidth,
                    encoderHeight = encoderHeight,
                    targetFps = targetFps,
                    yRowStride = frame.yRowStride,
                    uRowStride = frame.uRowStride,
                    uPixelStride = frame.uPixelStride,
                    vRowStride = frame.vRowStride,
                    vPixelStride = frame.vPixelStride,
                    rotationDegrees = previewOutputRotationDegrees,
                    codecName = encoderCodecName,
                    processedFrames = totalOk,
                    droppedFrames = droppedFrames.get(),
                    nativeResolutionMatch = nativeMatch,
                    bitDepth = activeBitDepth,
                    colorSpaceLabel = activeColorSpaceLabel,
                    logProfileLabel = activeLogProfile.shortLabel,
                    bakedLutName = activeBakedLutName,
                    stage = currentStage,
                    activeCameraId = activeCameraId,
                    activePhysicalId = activePhysicalId,
                    requestedResLabel = requestedResLabel,
                    rawInputWidth = frame.rawWidth,
                    rawInputHeight = frame.rawHeight,
                    encodedFrameCount = encodedVideoFrames.get(),
                    actualFps = measuredFps,
                    gpuErrorCount = gpuErrorCount.get(),
                    lastGpuError = lastGpuError,
                    avgPackMs = snap.avgPackMs,
                    avgUploadMs = snap.avgUploadMs,
                    avgGpuMs = snap.avgGpuMs,
                    avgTotalFrameMs = snap.avgTotalMs,
                    peakFrameMs = snap.peakTotalMs,
                    budgetOverruns = snap.budgetOverruns,
                    heapUsedMb = heapMb,
                    uvFastPath = frame.uvLayout.label,
                    singlePassUsed = useFusedSinglePass
                )
                if (totalOk % 90L == 0L) {
                    Log.i(
                        tag,
                        "PERF: ${String.format(Locale.US, "%.1f", measuredFps)}fps " +
                            "pack=${String.format(Locale.US, "%.1f", snap.avgPackMs)}ms " +
                            "up=${String.format(Locale.US, "%.1f", snap.avgUploadMs)}ms " +
                            "gl=${String.format(Locale.US, "%.1f", snap.avgGpuMs)}ms " +
                            "total=${String.format(Locale.US, "%.1f", snap.avgTotalMs)}ms " +
                            "peak=${String.format(Locale.US, "%.1f", snap.peakTotalMs)}ms " +
                            "ovr=${snap.budgetOverruns} heap=${String.format(Locale.US, "%.0f", heapMb)}MB " +
                            "drop=${droppedFrames.get()} enc=${encodedVideoFrames.get()} " +
                            "path=${frame.uvLayout.label}/${if (useFusedSinglePass) "1pass" else "2pass"}"
                    )
                }
            }
        } catch (t: Throwable) {
            gpuErrorCount.incrementAndGet()
            lastGpuError = t.localizedMessage ?: t.javaClass.simpleName
            droppedFrames.incrementAndGet()
            Log.e(tag, "GPU YUV frame render/encode error", t)
        }
    }

    private fun scheduleAsyncVideoDrain() {
        val h = videoDrainHandler ?: return
        val enc = videoEncoder ?: return
        if (videoDrainPending.compareAndSet(false, true)) {
            h.post {
                try {
                    drainEncoder(enc, isVideo = true, endOfStream = false)
                } finally {
                    videoDrainPending.set(false)
                }
            }
        }
    }

    /**
     * Aborts the pipeline silently on external startup failure (e.g. Camera2 session failed)
     * without emitting a duplicate onError callback.
     */
    fun abort() {
        if (isStopping.getAndSet(true)) return
        isRecording.set(false)
        glReady.set(false)
        finalizedCallbackSent.set(true)
        val uri = outputUri
        val handler = glHandler
        if (handler != null) {
            handler.post {
                runCatching { audioThread?.join(500) }
                cleanupInternal()
                uri?.let { runCatching { context.contentResolver.delete(it, null, null) } }
            }
        } else {
            cleanupInternal()
            uri?.let { runCatching { context.contentResolver.delete(it, null, null) } }
        }
    }

    fun stop(keepPreviewAlive: Boolean = false, onFinished: (() -> Unit)? = null) {
        if (!isRecording.get() || isStopping.getAndSet(true)) {
            onFinished?.invoke()
            return
        }
        isRecording.set(false)
        glReady.set(false)
        audioFormatFallbackRunnable?.let { glHandler?.removeCallbacks(it) }

        // Stop AudioRecord to unblock a pending blocking read so the AAC pump can enqueue EOS.
        runCatching { audioRecord?.stop() }

        val savedUri = outputUri
        val handler = glHandler
        if (handler == null) {
            cleanupInternal()
            onFinished?.invoke()
            return
        }
        handler.post {
            try {
                audioThread?.join(1_200)
                // Flush any remaining frames in the 7-frame lookahead queue so trailing frames are never lost!
                val pendingOnStop = synchronized(slotLock) {
                    pendingSlot.also { pendingSlot = null }
                }
                if (pendingOnStop != null) {
                    if (gyroEisEnabled && gyroTrackerForEis?.isActive == true && eisFocalLengthPx > 1f) {
                        val seq = ++frameSequenceCounter
                        pendingOnStop.sequenceId = seq
                        if (eisLookahead.enqueueFrame(
                                sequenceId = seq,
                                frameTimestampNs = pendingOnStop.timestampNs,
                                motionTimestampNs = pendingOnStop.motionTimestampNs,
                                exposureTimeNs = pendingOnStop.exposureTimeNs,
                                rollingShutterSkewNs = pendingOnStop.rollingShutterSkewNs
                            )
                        ) {
                            lookaheadSlots.addLast(pendingOnStop)
                        } else {
                            recycleSlot(pendingOnStop)
                        }
                    } else {
                        renderAndEncodeFrame(pendingOnStop, precomputedEis = null)
                        recycleSlot(pendingOnStop)
                    }
                }
                if (lookaheadSlots.isNotEmpty()) {
                    drainAndFlushLookaheadQueue(flushing = true)
                    publishEisDiagnosticsSnapshot(renderSlot, eisLastTransform, processedFrames.get())
                }
                // Stop async drain handler cleanly before flushing EOS on the GL thread
                videoDrainThread?.quitSafely()
                runCatching { videoDrainThread?.join(800) }
                videoDrainThread = null
                videoDrainHandler = null
                videoDrainPending.set(false)
                runCatching { videoEncoder?.signalEndOfInputStream() }
                drainEncoder(videoEncoder, isVideo = true, endOfStream = true)
                drainEncoder(audioEncoder, isVideo = false, endOfStream = true)

                // If AAC never announced its output format (for example AudioRecord.startRecording
                // failed), the old code skipped this recovery whenever any AVC packets had already
                // been encoded. Those packets had also been discarded before muxer start, leaving
                // a zero-sample MP4. Always start a video-only muxer when the video track exists.
                synchronized(muxerLock) {
                    if (!muxerStarted && videoTrackIndex >= 0) {
                        if (enableAudio && audioTrackIndex >= 0) {
                            startMuxerLocked("finalize with video+audio tracks")
                        } else {
                            startMuxerLocked("finalize video-only fallback", forceVideoOnly = true)
                        }
                    }
                    if (muxerStarted) {
                        flushPendingMuxerSamplesLocked(videoOnly = !enableAudio)
                        runCatching { muxer?.stop() }.onFailure {
                            Log.e(tag, "MediaMuxer stop failed", it)
                        }
                        muxerStarted = false
                    }
                }

                // Close PFD before probing finalized MP4 with MediaMetadataRetriever
                runCatching { outputPfd?.close() }
                outputPfd = null

                val mp4Meta = if (savedUri != null && encodedVideoFrames.get() > 0L) {
                    probeFinalMp4(savedUri)
                } else null

                val encCount = encodedVideoFrames.get()
                val procCount = processedFrames.get()
                val baseStats = lastStats
                val verifiedOutputFps = if (mp4Meta != null && mp4Meta.durationMs > 0L && encCount > 0L) {
                    (encCount * 1000f) / mp4Meta.durationMs.toFloat()
                } else {
                    baseStats?.actualFps ?: 0f
                }
                val finalStats = baseStats?.copy(
                    encodedFrameCount = encCount,
                    actualFps = verifiedOutputFps,
                    droppedFrames = droppedFrames.get(),
                    gpuErrorCount = gpuErrorCount.get(),
                    lastGpuError = lastGpuError,
                    finalMp4Width = mp4Meta?.width ?: 0,
                    finalMp4Height = mp4Meta?.height ?: 0,
                    finalMp4DurationMs = mp4Meta?.durationMs ?: 0L,
                    stage = if (encCount > 0L && (mp4Meta?.durationMs ?: 0L) >= 0L) YuvPipelineStage.FINALIZED else YuvPipelineStage.FAILED
                )

                val verifiedPlayable = savedUri != null && procCount > 0L && encCount > 0L &&
                    (mp4Meta == null || (mp4Meta.width > 0 && mp4Meta.height > 0))

                if (verifiedPlayable && savedUri != null) {
                    reportStage(
                        YuvPipelineStage.FINALIZED,
                        "gpu=$procCount enc=$encCount drop=${droppedFrames.get()} " +
                            "targetFps=$targetFps actualFps=${String.format(Locale.US, "%.2f", verifiedOutputFps)} " +
                            "input=${finalStats?.actualInputWidth ?: 0}x${finalStats?.actualInputHeight ?: 0} " +
                            "enc=${encoderWidth}x${encoderHeight} " +
                            "mp4=${mp4Meta?.width ?: 0}x${mp4Meta?.height ?: 0} durMs=${mp4Meta?.durationMs ?: 0L} " +
                            "codec=$encoderCodecName uri=$savedUri"
                    )
                    if (finalizedCallbackSent.compareAndSet(false, true)) {
                        onSavedCallback?.invoke(savedUri, finalStats)
                    }
                } else {
                    val reason = when {
                        procCount == 0L -> "No YUV_420_888 frames reached GPU pipeline"
                        encCount == 0L -> "GPU processed $procCount frame(s), but MediaCodec/MediaMuxer produced 0 encoded video frames"
                        else -> "Final MP4 verification failed (0×0 output)"
                    }
                    reportStage(YuvPipelineStage.FAILED, reason)
                    savedUri?.let { runCatching { context.contentResolver.delete(it, null, null) } }
                    if (finalizedCallbackSent.compareAndSet(false, true)) {
                        onErrorCallback?.invoke(reason)
                    }
                }
            } catch (t: Throwable) {
                reportStage(YuvPipelineStage.FAILED, "Finalize error: ${t.localizedMessage ?: t.javaClass.simpleName}")
                Log.e(tag, "Error finalizing YUV MP4", t)
                if (finalizedCallbackSent.compareAndSet(false, true)) {
                    onErrorCallback?.invoke(t.localizedMessage ?: "Failed to save YUV video")
                }
            } finally {
                val restoredPreview = keepPreviewAlive && detachRecordingKeepPreviewAlive()
                if (!restoredPreview) {
                    cleanupInternal()
                }
                onFinished?.invoke()
            }
        }
    }

    /**
     * Releases ONLY recording resources (MediaCodec, AudioRecord, MediaMuxer, encoder EGLSurface)
     * and restores the live preview EGLSurface onto the existing EGL14 context so returning from
     * 4K recording to viewfinder requires zero shader recompiles or 4K buffer reallocations.
     */
    private fun detachRecordingKeepPreviewAlive(): Boolean {
        val savedPrevSurface = previewEglSurface
        if (savedPrevSurface == EGL14.EGL_NO_SURFACE ||
            eglDisplay == EGL14.EGL_NO_DISPLAY ||
            eglContext == EGL14.EGL_NO_CONTEXT
        ) {
            return false
        }
        return try {
            audioFormatFallbackRunnable?.let { glHandler?.removeCallbacks(it) }
            audioFormatFallbackRunnable = null
            synchronized(muxerLock) { pendingMuxerSamples.clear() }
            runCatching { audioRecord?.release() }; audioRecord = null
            runCatching { audioEncoder?.stop(); audioEncoder?.release() }; audioEncoder = null
            runCatching { videoEncoder?.stop(); videoEncoder?.release() }; videoEncoder = null
            runCatching { encoderInputSurface?.release() }; encoderInputSurface = null
            runCatching { muxer?.release() }; muxer = null
            runCatching { outputPfd?.close() }; outputPfd = null
            videoDrainThread?.quitSafely()
            videoDrainThread = null
            videoDrainHandler = null
            videoDrainPending.set(false)

            val oldEncSurface = eglSurface
            check(EGL14.eglMakeCurrent(eglDisplay, savedPrevSurface, savedPrevSurface, eglContext)) {
                "eglMakeCurrent(preview restore) failed"
            }
            eglSurface = savedPrevSurface
            previewEglSurface = EGL14.EGL_NO_SURFACE
            if (oldEncSurface != EGL14.EGL_NO_SURFACE && oldEncSurface != savedPrevSurface) {
                EGL14.eglDestroySurface(eglDisplay, oldEncSurface)
            }

            outputUri = null
            onSavedCallback = null
            onErrorCallback = null
            onStageChangedCallback = null
            enableAudio = false
            activeBitDepth = 8
            activeUseBt2020 = false
            activeColorSpaceLabel = "Rec.709"
            activeColorMatrixMode = 0
            orientationHintDegrees = previewOutputRotationDegrees
            previewOnly = true
            isStopping.set(false)
            isRecording.set(true)
            glReady.set(true)
            Log.i(tag, "[HOT_SWAP] Returned to live preview with zero EGL/shader/buffer teardown")
            true
        } catch (t: Throwable) {
            Log.w(tag, "Unable to keep preview EGL context alive on stop; falling back to full cleanup", t)
            false
        }
    }

    private data class Mp4Metadata(val width: Int, val height: Int, val durationMs: Long)

    private fun probeFinalMp4(uri: Uri): Mp4Metadata? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val dur = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            Mp4Metadata(w, h, dur)
        } catch (t: Throwable) {
            Log.w(tag, "Could not inspect finalized MP4 metadata: ${t.message}")
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    @SuppressLint("MissingPermission")
    private fun setupAudioEncoder() {
        val sampleRate = 48_000
        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig, encoding).coerceAtLeast(4096)
        val rec = AudioRecord(
            MediaRecorder.AudioSource.CAMCORDER,
            sampleRate,
            channelConfig,
            encoding,
            minBuf * 2
        )
        check(rec.state == AudioRecord.STATE_INITIALIZED) {
            rec.release()
            "AudioRecord failed to initialize (state=${rec.state})"
        }
        audioRecord = rec
        val audioFmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, minBuf * 2)
        }
        audioEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
            configure(audioFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }
    }

    private fun startAudioPump() {
        val rec = audioRecord ?: return
        val enc = audioEncoder ?: return
        val thread = Thread({
            val buf = ByteArray(2048)
            var samplesWritten = 0L
            runCatching { rec.startRecording() }.onFailure { err ->
                Log.w(tag, "AudioRecord.startRecording failed: ${err.message}")
                return@Thread
            }
            while (isRecording.get() && !isStopping.get()) {
                val read = rec.read(buf, 0, buf.size)
                if (read < 0) {
                    Log.w(tag, "AudioRecord.read failed: $read; ending AAC input pump")
                    break
                }
                if (read > 0) {
                    // Wait until the first video frame establishes timeline anchor without busy-spinning CPU
                    if (!ptsTracker.hasAnchor()) {
                        try { Thread.sleep(5L) } catch (_: InterruptedException) { break }
                        continue
                    }
                    val inIdx = runCatching { enc.dequeueInputBuffer(10_000) }.getOrDefault(-1)
                    if (inIdx >= 0) {
                        val inBuf = enc.getInputBuffer(inIdx)
                        inBuf?.clear()
                        inBuf?.put(buf, 0, read)
                        val ptsUs = (samplesWritten * 1_000_000L) / 48_000L
                        runCatching { enc.queueInputBuffer(inIdx, 0, read, ptsUs, 0) }
                        samplesWritten += (read / 2)
                    }
                    drainEncoder(enc, isVideo = false, endOfStream = false)
                }
            }
            val eosIdx = runCatching { enc.dequeueInputBuffer(10_000) }.getOrDefault(-1)
            if (eosIdx >= 0) {
                val ptsUs = (samplesWritten * 1_000_000L) / 48_000L
                runCatching { enc.queueInputBuffer(eosIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM) }
            }
            runCatching { rec.stop() }
        }, "ProCamYuvAudioPump")
        thread.start()
        audioThread = thread
    }

    private fun startMuxerLocked(detail: String, forceVideoOnly: Boolean = false) {
        if (muxerStarted || videoTrackIndex < 0) return
        if (forceVideoOnly) {
            enableAudio = false
            audioTrackIndex = -1
        } else if (enableAudio && audioTrackIndex < 0) {
            return
        }
        val mx = muxer ?: return
        mx.start()
        muxerStarted = true
        audioFormatFallbackRunnable?.let { glHandler?.removeCallbacks(it) }
        audioFormatFallbackRunnable = null
        reportStage(
            YuvPipelineStage.MUXER_STARTED,
            "$detail · videoTrack=$videoTrackIndex audioTrack=$audioTrackIndex enableAudio=$enableAudio"
        )
        flushPendingMuxerSamplesLocked(videoOnly = !enableAudio)
    }

    /** Called after the first AVC format notification if AAC has not announced a track yet. */
    private fun scheduleAudioFormatFallback() {
        val handler = glHandler ?: return
        if (audioFormatFallbackRunnable != null) return
        val fallback = Runnable {
            synchronized(muxerLock) {
                audioFormatFallbackRunnable = null
                if (!muxerStarted && enableAudio && videoTrackIndex >= 0 && audioTrackIndex < 0) {
                    Log.w(tag, "AAC output format timed out; starting a verified video-only YUV MP4")
                    runCatching { audioRecord?.stop() }
                    runCatching {
                        startMuxerLocked("AAC format timeout; video-only fallback", forceVideoOnly = true)
                    }.onFailure { err ->
                        Log.e(tag, "Video-only muxer fallback failed", err)
                    }
                }
            }
        }
        audioFormatFallbackRunnable = fallback
        handler.postDelayed(fallback, 1_500L)
    }

    /** Muxer operations and packet ordering are serialized by muxerLock. */
    private fun writeMuxerSampleLocked(
        trackIndex: Int,
        bytes: ByteArray,
        presentationTimeUs: Long,
        flags: Int
    ) {
        val mx = muxer ?: return
        pendingFlushSampleInfo.set(0, bytes.size, presentationTimeUs, flags)
        mx.writeSampleData(trackIndex, ByteBuffer.wrap(bytes), pendingFlushSampleInfo)
    }

    /** Flush buffered early packets only after MediaMuxer.start() has succeeded. */
    private fun flushPendingMuxerSamplesLocked(videoOnly: Boolean) {
        if (!muxerStarted || pendingMuxerSamples.isEmpty()) return
        val queued = pendingMuxerSamples.toList().sortedBy { it.presentationTimeUs }
        pendingMuxerSamples.clear()
        queued.forEach { sample ->
            if (videoOnly && !sample.isVideo) return@forEach
            val track = if (sample.isVideo) videoTrackIndex else audioTrackIndex
            if (track >= 0) {
                runCatching {
                    writeMuxerSampleLocked(track, sample.bytes, sample.presentationTimeUs, sample.flags)
                }.onFailure { err ->
                    Log.e(tag, "Failed writing buffered ${if (sample.isVideo) "video" else "audio"} packet", err)
                }
            }
        }
    }

    private fun drainEncoder(codec: MediaCodec?, isVideo: Boolean, endOfStream: Boolean) {
        if (codec == null) return
        val info = if (isVideo) videoBufferInfo else audioBufferInfo
        val sampleInfo = if (isVideo) videoSampleInfo else audioSampleInfo
        val timeoutUs = if (endOfStream) 10_000L else 0L
        var loops = 0
        while (loops < 64) {
            loops++
            val status = runCatching { codec.dequeueOutputBuffer(info, timeoutUs) }.getOrElse { err ->
                Log.e(tag, "MediaCodec dequeue failed (${if (isVideo) "video" else "audio"})", err)
                return
            }
            when {
                status == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) break
                    if (loops > 10) break
                }
                status == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    synchronized(muxerLock) {
                        val mx = muxer ?: return
                        if (!muxerStarted) {
                            if (isVideo && videoTrackIndex < 0) {
                                val outFmt = codec.outputFormat
                                val negotiatedFps = if (outFmt.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                                    runCatching { outFmt.getInteger(MediaFormat.KEY_FRAME_RATE) }.getOrNull()
                                } else null
                                videoTrackIndex = mx.addTrack(outFmt)
                                Log.i(
                                    tag,
                                    "Video track added: targetFps=$targetFps negotiatedFps=${negotiatedFps ?: "unset"} fmt=$outFmt"
                                )
                            } else if (!isVideo && enableAudio && audioTrackIndex < 0) {
                                audioTrackIndex = mx.addTrack(codec.outputFormat)
                                Log.i(tag, "Audio track added: ${codec.outputFormat}")
                            }
                            val ready = videoTrackIndex >= 0 && (!enableAudio || audioTrackIndex >= 0)
                            if (ready) {
                                runCatching {
                                    startMuxerLocked("Encoder tracks ready")
                                }.onFailure { err ->
                                    Log.e(tag, "MediaMuxer start failed", err)
                                    throw err
                                }
                            } else if (isVideo && enableAudio && audioTrackIndex < 0) {
                                scheduleAudioFormatFallback()
                            }
                        }
                    }
                }
                status >= 0 -> {
                    val data = codec.getOutputBuffer(status)
                    val isRealFrame = data != null &&
                        (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 &&
                        info.size > 0
                    if (isRealFrame && isVideo) {
                        val encN = encodedVideoFrames.incrementAndGet()
                        if (!loggedFirstEncoded) {
                            loggedFirstEncoded = true
                            reportStage(
                                YuvPipelineStage.FIRST_ENCODED_FRAME_RECEIVED,
                                "codec=$encoderCodecName size=${info.size}B ptsUs=${info.presentationTimeUs} flags=${info.flags} count=$encN"
                            )
                        }
                    }
                    if (isRealFrame && data != null) {
                        synchronized(muxerLock) {
                            val prev = if (isVideo) lastVideoPtsUs else lastAudioPtsUs
                            val ptsUs = if (info.presentationTimeUs <= prev) prev + 1L else info.presentationTimeUs
                            if (isVideo) lastVideoPtsUs = ptsUs else lastAudioPtsUs = ptsUs

                            if (muxerStarted) {
                                val trackIdx = if (isVideo) videoTrackIndex else audioTrackIndex
                                if (trackIdx >= 0) {
                                    sampleInfo.set(info.offset, info.size, ptsUs, info.flags)
                                    data.position(info.offset)
                                    data.limit(info.offset + info.size)
                                    runCatching {
                                        muxer?.writeSampleData(trackIdx, data, sampleInfo)
                                    }.onFailure { err ->
                                        Log.e(tag, "Failed writing encoded ${if (isVideo) "video" else "audio"} sample", err)
                                    }
                                }
                            } else {
                                // Copy early packets because MediaCodec reuses its output buffers as soon as released.
                                data.position(info.offset)
                                data.limit(info.offset + info.size)
                                val bytes = ByteArray(info.size)
                                data.get(bytes)
                                if (pendingMuxerSamples.size >= maxPendingMuxerSamples) {
                                    val dropped = pendingMuxerSamples.removeFirst()
                                    if (dropped.isVideo) droppedFrames.incrementAndGet()
                                }
                                pendingMuxerSamples.addLast(
                                    PendingEncodedSample(isVideo, ptsUs, info.flags, bytes)
                                )
                            }
                        }
                    }
                    codec.releaseOutputBuffer(status, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                }
            }
        }
    }

    private fun initEgl(
        outputSurface: Surface,
        previewSurface: Surface? = null,
        previewWidth: Int = 0,
        previewHeight: Int = 0
    ) {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "EGL_NO_DISPLAY" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) { "eglInitialize failed" }
        val configAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            0x3142, 1, // EGL_RECORDABLE_ANDROID
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        check(EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0) && numConfigs[0] > 0) {
            "No recordable EGLConfig found"
        }
        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglConfig = configs[0]
        eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        check(eglContext != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }
        val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], outputSurface, surfaceAttribs, 0)
        check(eglSurface != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface failed" }
        if (previewSurface != null && previewSurface.isValid) {
            previewEglSurface = EGL14.eglCreateWindowSurface(
                eglDisplay, configs[0], previewSurface, surfaceAttribs, 0
            )
            check(previewEglSurface != EGL14.EGL_NO_SURFACE) { "preview eglCreateWindowSurface failed" }
            previewOutputWidth = previewWidth.coerceAtLeast(16)
            previewOutputHeight = previewHeight.coerceAtLeast(16)
        }
        check(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) { "eglMakeCurrent failed" }
    }

    private fun initGlResources(width: Int, height: Int) {
        val quadCoords = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        // Android Image row 0 is top; flip V coordinate so camera top maps to GL y = +1 (upright FBO)
        val yuvTexCoords = floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f)
        // Unflipped coordinates for ping-pong FBO texture & blit pass
        val screenTexCoords = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)

        vertexBuffer = ByteBuffer.allocateDirect(quadCoords.size * 4).order(ByteOrder.nativeOrder())
            .asFloatBuffer().apply { put(quadCoords); position(0) }
        yuvTexCoordBuffer = ByteBuffer.allocateDirect(yuvTexCoords.size * 4).order(ByteOrder.nativeOrder())
            .asFloatBuffer().apply { put(yuvTexCoords); position(0) }
        screenTexCoordBuffer = ByteBuffer.allocateDirect(screenTexCoords.size * 4).order(ByteOrder.nativeOrder())
            .asFloatBuffer().apply { put(screenTexCoords); position(0) }

        val glRenderer = GLES20.glGetString(GLES20.GL_RENDERER) ?: "unknown"
        val glVendor = GLES20.glGetString(GLES20.GL_VENDOR) ?: "unknown"
        val glVersion = GLES20.glGetString(GLES20.GL_VERSION) ?: "unknown"
        Log.i(tag, "GPU pipeline active: renderer='$glRenderer' vendor='$glVendor' version='$glVersion'")

        processProgram = buildProgram(YUV_PROCESS_VERTEX_SHADER, YUV_LOW_LIGHT_FRAGMENT_SHADER)
        pPosLoc = GLES20.glGetAttribLocation(processProgram, "aPosition")
        pYuvTexLoc = GLES20.glGetAttribLocation(processProgram, "aYuvTexCoord")
        pScreenTexLoc = GLES20.glGetAttribLocation(processProgram, "aScreenCoord")
        pYTexUniform = GLES20.glGetUniformLocation(processProgram, "uYTex")
        pUTexUniform = GLES20.glGetUniformLocation(processProgram, "uUTex")
        pVTexUniform = GLES20.glGetUniformLocation(processProgram, "uVTex")
        pUvTexUniform = GLES20.glGetUniformLocation(processProgram, "uUvTex")
        pUvPackedModeUniform = GLES20.glGetUniformLocation(processProgram, "uUvPackedMode")
        pColorMatrixModeUniform = GLES20.glGetUniformLocation(processProgram, "uColorMatrixMode")
        pColorRangeLimitedUniform = GLES20.glGetUniformLocation(processProgram, "uColorRangeLimited")
        pEisOffsetUniform = GLES20.glGetUniformLocation(processProgram, "uEisOffset")
        pEisZoomInvUniform = GLES20.glGetUniformLocation(processProgram, "uEisZoomInv")
        pEisRotUniform = GLES20.glGetUniformLocation(processProgram, "uEisRot")
        pEisRowOffsetUniform = GLES20.glGetUniformLocation(processProgram, "uEisRowOffset")
        pEisRowRotUniform = GLES20.glGetUniformLocation(processProgram, "uEisRowRot")
        pEisRigidUniform = GLES20.glGetUniformLocation(processProgram, "uEisRigidMode")
        pFrameSizeUniform = GLES20.glGetUniformLocation(processProgram, "uFrameSize")
        pRotationUniform = GLES20.glGetUniformLocation(processProgram, "uRotationDegrees")
        pCropScaleUniform = GLES20.glGetUniformLocation(processProgram, "uCropScale")

        bokehBlurHProgram = buildProgram(BOKEH_PYRAMID_VERTEX_SHADER, BOKEH_PREP_FRAGMENT_SHADER)
        bhPosLoc = GLES20.glGetAttribLocation(bokehBlurHProgram, "aPosition")
        bhTexLoc = GLES20.glGetAttribLocation(bokehBlurHProgram, "aTexCoord")
        bhSceneTexUniform = GLES20.glGetUniformLocation(bokehBlurHProgram, "uSceneTex")
        bhMaskTexUniform = GLES20.glGetUniformLocation(bokehBlurHProgram, "uMaskTex")
        bhMaskRotUniform = GLES20.glGetUniformLocation(bokehBlurHProgram, "uMaskRotationDeg")
        bhMaskMirrorUniform = GLES20.glGetUniformLocation(bokehBlurHProgram, "uMaskMirrorX")
        bhBokehStyleUniform = GLES20.glGetUniformLocation(bokehBlurHProgram, "uBokehStyle")
        bhPrepStrengthUniform = GLES20.glGetUniformLocation(bokehBlurHProgram, "uPrepStrength")
        bhSrcTexelSizeUniform = GLES20.glGetUniformLocation(bokehBlurHProgram, "uSrcTexelSize")
        bhEisOffsetUniform = GLES20.glGetUniformLocation(bokehBlurHProgram, "uEisOffset")
        bhEisZoomInvUniform = GLES20.glGetUniformLocation(bokehBlurHProgram, "uEisZoomInv")
        bhEisRotUniform = GLES20.glGetUniformLocation(bokehBlurHProgram, "uEisRot")
        bhEisRowOffsetUniform = GLES20.glGetUniformLocation(bokehBlurHProgram, "uEisRowOffset")
        bhEisRowRotUniform = GLES20.glGetUniformLocation(bokehBlurHProgram, "uEisRowRot")
        bhEisRigidUniform = GLES20.glGetUniformLocation(bokehBlurHProgram, "uEisRigidMode")
        bhFrameSizeUniform = GLES20.glGetUniformLocation(bokehBlurHProgram, "uFrameSize")

        bokehSepProgram = buildProgram(BOKEH_PYRAMID_VERTEX_SHADER, BOKEH_SEP_BLUR_FRAGMENT_SHADER)
        bsPosLoc = GLES20.glGetAttribLocation(bokehSepProgram, "aPosition")
        bsTexLoc = GLES20.glGetAttribLocation(bokehSepProgram, "aTexCoord")
        bsTexUniform = GLES20.glGetUniformLocation(bokehSepProgram, "uTex")
        bsStepUniform = GLES20.glGetUniformLocation(bokehSepProgram, "uBlurStep")

        bokehBlurVProgram = buildProgram(BOKEH_PYRAMID_VERTEX_SHADER, BOKEH_DISC_FRAGMENT_SHADER)
        bvPosLoc = GLES20.glGetAttribLocation(bokehBlurVProgram, "aPosition")
        bvTexLoc = GLES20.glGetAttribLocation(bokehBlurVProgram, "aTexCoord")
        bvSceneTexUniform = GLES20.glGetUniformLocation(bokehBlurVProgram, "uSceneTex")
        bvFarTexUniform = GLES20.glGetUniformLocation(bokehBlurVProgram, "uFarBokehTex")
        bvMaskTexUniform = GLES20.glGetUniformLocation(bokehBlurVProgram, "uMaskTex")
        bvTexelSizeUniform = GLES20.glGetUniformLocation(bokehBlurVProgram, "uTexelSize")
        bvMaskRotUniform = GLES20.glGetUniformLocation(bokehBlurVProgram, "uMaskRotationDeg")
        bvMaskMirrorUniform = GLES20.glGetUniformLocation(bokehBlurVProgram, "uMaskMirrorX")
        bvBokehLevelUniform = GLES20.glGetUniformLocation(bokehBlurVProgram, "uBokehLevel")
        bvBokehStyleUniform = GLES20.glGetUniformLocation(bokehBlurVProgram, "uBokehStyle")
        bvUseFarFieldUniform = GLES20.glGetUniformLocation(bokehBlurVProgram, "uUseFarField")
        bvEisOffsetUniform = GLES20.glGetUniformLocation(bokehBlurVProgram, "uEisOffset")
        bvEisZoomInvUniform = GLES20.glGetUniformLocation(bokehBlurVProgram, "uEisZoomInv")
        bvEisRotUniform = GLES20.glGetUniformLocation(bokehBlurVProgram, "uEisRot")
        bvEisRowOffsetUniform = GLES20.glGetUniformLocation(bokehBlurVProgram, "uEisRowOffset")
        bvEisRowRotUniform = GLES20.glGetUniformLocation(bokehBlurVProgram, "uEisRowRot")
        bvEisRigidUniform = GLES20.glGetUniformLocation(bokehBlurVProgram, "uEisRigidMode")
        bvFrameSizeUniform = GLES20.glGetUniformLocation(bokehBlurVProgram, "uFrameSize")

        blitProgram = buildProgram(BLIT_VERTEX_SHADER, BLIT_LOG_LUT_FRAGMENT_SHADER)
        bPosLoc = GLES20.glGetAttribLocation(blitProgram, "aPosition")
        bTexLoc = GLES20.glGetAttribLocation(blitProgram, "aTexCoord")
        bTexUniform = GLES20.glGetUniformLocation(blitProgram, "uTex")
        bBokehTexUniform = GLES20.glGetUniformLocation(blitProgram, "uBokehTex")
        bLutTexUniform = GLES20.glGetUniformLocation(blitProgram, "uLutTex")
        bLogModeUniform = GLES20.glGetUniformLocation(blitProgram, "uLogMode")
        bUseBt2020Uniform = GLES20.glGetUniformLocation(blitProgram, "uUseBt2020")
        bLutEnabledUniform = GLES20.glGetUniformLocation(blitProgram, "uLutEnabled")
        bLutIntensityUniform = GLES20.glGetUniformLocation(blitProgram, "uLutIntensity")
        bLutSizeUniform = GLES20.glGetUniformLocation(blitProgram, "uLutSize")
        bLutMaxIdxUniform = GLES20.glGetUniformLocation(blitProgram, "uLutMaxIdx")
        bLutInvSizeUniform = GLES20.glGetUniformLocation(blitProgram, "uLutInvSize")
        bLutInvAtlasWUniform = GLES20.glGetUniformLocation(blitProgram, "uLutInvAtlasW")
        bBeautyLevelUniform = GLES20.glGetUniformLocation(blitProgram, "uBeautyLevel")
        bBokehLevelUniform = GLES20.glGetUniformLocation(blitProgram, "uBokehLevel")
        bBokehStyleUniform = GLES20.glGetUniformLocation(blitProgram, "uBokehStyle")
        bBokehReadyUniform = GLES20.glGetUniformLocation(blitProgram, "uBokehReady")
        bTexelSizeUniform = GLES20.glGetUniformLocation(blitProgram, "uTexelSize")
        bRotationUniform = GLES20.glGetUniformLocation(blitProgram, "uRotationDegrees")
        bMirrorXUniform = GLES20.glGetUniformLocation(blitProgram, "uMirrorX")
        bMirrorYUniform = GLES20.glGetUniformLocation(blitProgram, "uMirrorY")
        bCropScaleUniform = GLES20.glGetUniformLocation(blitProgram, "uCropScale")
        bMaskTexUniform = GLES20.glGetUniformLocation(blitProgram, "uMaskTex")
        bMaskValidUniform = GLES20.glGetUniformLocation(blitProgram, "uMaskValid")
        bMaskConfidenceUniform = GLES20.glGetUniformLocation(blitProgram, "uMaskConfidence")
        bMaskRotUniform = GLES20.glGetUniformLocation(blitProgram, "uMaskRotationDeg")
        bMaskMirrorUniform = GLES20.glGetUniformLocation(blitProgram, "uMaskMirrorX")
        bEisOffsetUniform = GLES20.glGetUniformLocation(blitProgram, "uEisOffset")
        bEisZoomInvUniform = GLES20.glGetUniformLocation(blitProgram, "uEisZoomInv")
        bEisRotUniform = GLES20.glGetUniformLocation(blitProgram, "uEisRot")
        bEisRowOffsetUniform = GLES20.glGetUniformLocation(blitProgram, "uEisRowOffset")
        bEisRowRotUniform = GLES20.glGetUniformLocation(blitProgram, "uEisRowRot")
        bEisRigidUniform = GLES20.glGetUniformLocation(blitProgram, "uEisRigidMode")
        bFrameSizeUniform = GLES20.glGetUniformLocation(blitProgram, "uFrameSize")
        bEditEnabledUniform = GLES20.glGetUniformLocation(blitProgram, "uEditEnabled")
        bEditContrastUniform = GLES20.glGetUniformLocation(blitProgram, "uEditContrast")
        bEditShadowContrastUniform = GLES20.glGetUniformLocation(blitProgram, "uEditShadowContrast")
        bEditTonalityUniform = GLES20.glGetUniformLocation(blitProgram, "uEditTonality")
        bEditShadowsUniform = GLES20.glGetUniformLocation(blitProgram, "uEditShadows")
        bEditHighlightsUniform = GLES20.glGetUniformLocation(blitProgram, "uEditHighlights")
        bEditSharpnessUniform = GLES20.glGetUniformLocation(blitProgram, "uEditSharpness")
        bEditNoiseReductionUniform = GLES20.glGetUniformLocation(blitProgram, "uEditNoiseReduction")
        bEditSaturationUniform = GLES20.glGetUniformLocation(blitProgram, "uEditSaturation")
        bEditWarmthUniform = GLES20.glGetUniformLocation(blitProgram, "uEditWarmth")
        bAutoShadowRecoveryUniform = GLES20.glGetUniformLocation(blitProgram, "uAutoShadowRecovery")
        bAutoShadowCeilingUniform = GLES20.glGetUniformLocation(blitProgram, "uAutoShadowCeiling")
        bAutoHighlightGuardUniform = GLES20.glGetUniformLocation(blitProgram, "uAutoHighlightGuard")
        bAutoShadowNoiseGuardUniform = GLES20.glGetUniformLocation(blitProgram, "uAutoShadowNoiseGuard")
        bAutoLocalContrastMixUniform = GLES20.glGetUniformLocation(blitProgram, "uAutoLocalContrastMix")
        bPdrStrengthUniform = GLES20.glGetUniformLocation(blitProgram, "uPdrStrength")
        bPdrReliefGainUniform = GLES20.glGetUniformLocation(blitProgram, "uPdrReliefGain")
        bPdrTextureGainUniform = GLES20.glGetUniformLocation(blitProgram, "uPdrTextureGain")
        bPdrChromaConstancyUniform = GLES20.glGetUniformLocation(blitProgram, "uPdrChromaConstancy")
        bPdrNoiseFloorUniform = GLES20.glGetUniformLocation(blitProgram, "uPdrNoiseFloor")
        bPdrShadowAnchorUniform = GLES20.glGetUniformLocation(blitProgram, "uPdrShadowAnchor")
        bPdrHighlightCharUniform = GLES20.glGetUniformLocation(blitProgram, "uPdrHighlightChar")
        bPdrNoiseGuardUniform = GLES20.glGetUniformLocation(blitProgram, "uPdrNoiseGuard")
        bPdrScenePivotUniform = GLES20.glGetUniformLocation(blitProgram, "uPdrScenePivot")
        bTransitionScaleUniform = GLES20.glGetUniformLocation(blitProgram, "uTransitionScale")
        bTransitionGainUniform = GLES20.glGetUniformLocation(blitProgram, "uTransitionGain")
        bTransitionRgbGainUniform = GLES20.glGetUniformLocation(blitProgram, "uTransitionRgbGain")
        bAdaptEdgeScaleUniform = GLES20.glGetUniformLocation(blitProgram, "uAdaptEdgeScale")
        bAdaptMicroGainUniform = GLES20.glGetUniformLocation(blitProgram, "uAdaptMicroGain")
        bAdaptCardRadiusUniform = GLES20.glGetUniformLocation(blitProgram, "uAdaptCardRadius")
        bAdaptDiagRadiusUniform = GLES20.glGetUniformLocation(blitProgram, "uAdaptDiagRadius")
        bAdaptCoringUniform = GLES20.glGetUniformLocation(blitProgram, "uAdaptCoring")
        bAdaptHaloLimitUniform = GLES20.glGetUniformLocation(blitProgram, "uAdaptHaloLimit")
        bAdaptSliderHaloExtraUniform = GLES20.glGetUniformLocation(blitProgram, "uAdaptSliderHaloExtra")
        bAdaptNrTextureGuardUniform = GLES20.glGetUniformLocation(blitProgram, "uAdaptNrTextureGuard")

        fusedProgram = buildProgram(YUV_FUSED_VERTEX_SHADER, YUV_FUSED_FRAGMENT_SHADER)
        fPosLoc = GLES20.glGetAttribLocation(fusedProgram, "aPosition")
        fYuvTexLoc = GLES20.glGetAttribLocation(fusedProgram, "aYuvTexCoord")
        fYTexUniform = GLES20.glGetUniformLocation(fusedProgram, "uYTex")
        fUTexUniform = GLES20.glGetUniformLocation(fusedProgram, "uUTex")
        fVTexUniform = GLES20.glGetUniformLocation(fusedProgram, "uVTex")
        fUvTexUniform = GLES20.glGetUniformLocation(fusedProgram, "uUvTex")
        fUvPackedModeUniform = GLES20.glGetUniformLocation(fusedProgram, "uUvPackedMode")
        fColorMatrixModeUniform = GLES20.glGetUniformLocation(fusedProgram, "uColorMatrixMode")
        fColorRangeLimitedUniform = GLES20.glGetUniformLocation(fusedProgram, "uColorRangeLimited")
        fEisOffsetUniform = GLES20.glGetUniformLocation(fusedProgram, "uEisOffset")
        fEisZoomInvUniform = GLES20.glGetUniformLocation(fusedProgram, "uEisZoomInv")
        fEisRotUniform = GLES20.glGetUniformLocation(fusedProgram, "uEisRot")
        fEisRowOffsetUniform = GLES20.glGetUniformLocation(fusedProgram, "uEisRowOffset")
        fEisRowRotUniform = GLES20.glGetUniformLocation(fusedProgram, "uEisRowRot")
        fEisRigidUniform = GLES20.glGetUniformLocation(fusedProgram, "uEisRigidMode")
        fFrameSizeUniform = GLES20.glGetUniformLocation(fusedProgram, "uFrameSize")
        fRotationUniform = GLES20.glGetUniformLocation(fusedProgram, "uRotationDegrees")
        fCropScaleUniform = GLES20.glGetUniformLocation(fusedProgram, "uCropScale")
        fMirrorXUniform = GLES20.glGetUniformLocation(fusedProgram, "uMirrorX")
        fMirrorYUniform = GLES20.glGetUniformLocation(fusedProgram, "uMirrorY")
        fLutTexUniform = GLES20.glGetUniformLocation(fusedProgram, "uLutTex")
        fLogModeUniform = GLES20.glGetUniformLocation(fusedProgram, "uLogMode")
        fUseBt2020Uniform = GLES20.glGetUniformLocation(fusedProgram, "uUseBt2020")
        fLutEnabledUniform = GLES20.glGetUniformLocation(fusedProgram, "uLutEnabled")
        fLutIntensityUniform = GLES20.glGetUniformLocation(fusedProgram, "uLutIntensity")
        fLutSizeUniform = GLES20.glGetUniformLocation(fusedProgram, "uLutSize")
        fLutMaxIdxUniform = GLES20.glGetUniformLocation(fusedProgram, "uLutMaxIdx")
        fLutInvSizeUniform = GLES20.glGetUniformLocation(fusedProgram, "uLutInvSize")
        fLutInvAtlasWUniform = GLES20.glGetUniformLocation(fusedProgram, "uLutInvAtlasW")
        fEditEnabledUniform = GLES20.glGetUniformLocation(fusedProgram, "uEditEnabled")
        fEditContrastUniform = GLES20.glGetUniformLocation(fusedProgram, "uEditContrast")
        fEditShadowContrastUniform = GLES20.glGetUniformLocation(fusedProgram, "uEditShadowContrast")
        fEditTonalityUniform = GLES20.glGetUniformLocation(fusedProgram, "uEditTonality")
        fEditShadowsUniform = GLES20.glGetUniformLocation(fusedProgram, "uEditShadows")
        fEditHighlightsUniform = GLES20.glGetUniformLocation(fusedProgram, "uEditHighlights")
        fEditSharpnessUniform = GLES20.glGetUniformLocation(fusedProgram, "uEditSharpness")
        fEditNoiseReductionUniform = GLES20.glGetUniformLocation(fusedProgram, "uEditNoiseReduction")
        fEditSaturationUniform = GLES20.glGetUniformLocation(fusedProgram, "uEditSaturation")
        fEditWarmthUniform = GLES20.glGetUniformLocation(fusedProgram, "uEditWarmth")
        fAutoShadowRecoveryUniform = GLES20.glGetUniformLocation(fusedProgram, "uAutoShadowRecovery")
        fAutoShadowCeilingUniform = GLES20.glGetUniformLocation(fusedProgram, "uAutoShadowCeiling")
        fAutoHighlightGuardUniform = GLES20.glGetUniformLocation(fusedProgram, "uAutoHighlightGuard")
        fAutoShadowNoiseGuardUniform = GLES20.glGetUniformLocation(fusedProgram, "uAutoShadowNoiseGuard")
        fAutoLocalContrastMixUniform = GLES20.glGetUniformLocation(fusedProgram, "uAutoLocalContrastMix")
        fPdrStrengthUniform = GLES20.glGetUniformLocation(fusedProgram, "uPdrStrength")
        fPdrReliefGainUniform = GLES20.glGetUniformLocation(fusedProgram, "uPdrReliefGain")
        fPdrTextureGainUniform = GLES20.glGetUniformLocation(fusedProgram, "uPdrTextureGain")
        fPdrChromaConstancyUniform = GLES20.glGetUniformLocation(fusedProgram, "uPdrChromaConstancy")
        fPdrNoiseFloorUniform = GLES20.glGetUniformLocation(fusedProgram, "uPdrNoiseFloor")
        fPdrShadowAnchorUniform = GLES20.glGetUniformLocation(fusedProgram, "uPdrShadowAnchor")
        fPdrHighlightCharUniform = GLES20.glGetUniformLocation(fusedProgram, "uPdrHighlightChar")
        fPdrNoiseGuardUniform = GLES20.glGetUniformLocation(fusedProgram, "uPdrNoiseGuard")
        fPdrScenePivotUniform = GLES20.glGetUniformLocation(fusedProgram, "uPdrScenePivot")
        fTransitionScaleUniform = GLES20.glGetUniformLocation(fusedProgram, "uTransitionScale")
        fTransitionGainUniform = GLES20.glGetUniformLocation(fusedProgram, "uTransitionGain")
        fTransitionRgbGainUniform = GLES20.glGetUniformLocation(fusedProgram, "uTransitionRgbGain")
        fAdaptEdgeScaleUniform = GLES20.glGetUniformLocation(fusedProgram, "uAdaptEdgeScale")
        fAdaptMicroGainUniform = GLES20.glGetUniformLocation(fusedProgram, "uAdaptMicroGain")
        fAdaptCardRadiusUniform = GLES20.glGetUniformLocation(fusedProgram, "uAdaptCardRadius")
        fAdaptDiagRadiusUniform = GLES20.glGetUniformLocation(fusedProgram, "uAdaptDiagRadius")
        fAdaptCoringUniform = GLES20.glGetUniformLocation(fusedProgram, "uAdaptCoring")
        fAdaptHaloLimitUniform = GLES20.glGetUniformLocation(fusedProgram, "uAdaptHaloLimit")
        fAdaptSliderHaloExtraUniform = GLES20.glGetUniformLocation(fusedProgram, "uAdaptSliderHaloExtra")
        fAdaptNrTextureGuardUniform = GLES20.glGetUniformLocation(fusedProgram, "uAdaptNrTextureGuard")

        fastCopyProgram = buildProgram(BLIT_VERTEX_SHADER, FAST_COPY_FRAGMENT_SHADER)
        cPosLoc = GLES20.glGetAttribLocation(fastCopyProgram, "aPosition")
        cTexLoc = GLES20.glGetAttribLocation(fastCopyProgram, "aTexCoord")
        cTexUniform = GLES20.glGetUniformLocation(fastCopyProgram, "uTex")
        cRotationUniform = GLES20.glGetUniformLocation(fastCopyProgram, "uRotationDegrees")
        cCropScaleUniform = GLES20.glGetUniformLocation(fastCopyProgram, "uCropScale")
        cMirrorXUniform = GLES20.glGetUniformLocation(fastCopyProgram, "uMirrorX")
        cMirrorYUniform = GLES20.glGetUniformLocation(fastCopyProgram, "uMirrorY")

        // Create & upload 3D LUT packed 2D strip atlas (or 2^3 identity fallback so sampler2D is complete)
        val extraTexIds = IntArray(3)
        GLES20.glGenTextures(3, extraTexIds, 0)
        lutTexId = extraTexIds[0]
        maskTexId = extraTexIds[1]
        uvPackedTexId = extraTexIds[2]

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTexId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        val lutToUpload = activeBakedLutData ?: BuiltInLuts.generateIdentity(size = 2)
        val atlasBuf = lutToUpload.packTo2DAtlasRgba8()
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA,
            lutToUpload.size * lutToUpload.size, lutToUpload.size,
            0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, atlasBuf
        )
        lutTexSize = lutToUpload.size

        // Pre-allocate 256x256 GL_LUMINANCE_ALPHA texture for real-time AI Portrait Video (L=alpha, A=depth)
        val mSide = PortraitMaskMath.MODEL_INPUT_SIZE
        val mBuf = ByteBuffer.allocateDirect(mSide * mSide * 2).apply {
            for (i in 0 until mSide * mSide) {
                put(0xFF.toByte()) // solid sharp foreground initially
                put(0x00.toByte()) // zero background depth initially
            }
            position(0)
        }
        maskByteBuffer = mBuf
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTexId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE_ALPHA,
            mSide, mSide, 0, GLES20.GL_LUMINANCE_ALPHA, GLES20.GL_UNSIGNED_BYTE, mBuf
        )
        uploadedMaskTexW = mSide
        uploadedMaskTexH = mSide
        hasUploadedMask = false
        uploadedMaskSeq = -1L
        currentMaskConfidence = 0f

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, uvPackedTexId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        GLES20.glGenTextures(3, yuvTexIds, 0)
        for (tex in yuvTexIds) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        }

        // Primary FBO handles are created here; texture storage (~33 MB at 4K) is allocated
        // lazily by ensureFboSize() only when the 2-pass beauty/bokeh path actually executes.
        GLES20.glGenFramebuffers(1, fboIds, 0)
        GLES20.glGenTextures(1, fboTexIds, 0)
        fboWidth = 0
        fboHeight = 0
    }

    private fun ensureFboSize(w: Int, h: Int) {
        val targetW = w.coerceAtLeast(16)
        val targetH = h.coerceAtLeast(16)
        if (fboWidth == targetW && fboHeight == targetH && fboTexIds[0] != 0) return
        fboWidth = targetW
        fboHeight = targetH
        GLES20.glActiveTexture(VideoTextureUnits.glTextureEnum(VideoTextureUnits.SCENE_COLOR))
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTexIds[0])
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, targetW, targetH, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
        )
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboIds[0])
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D, fboTexIds[0], 0
        )
        val fbStatus = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
        check(fbStatus == GLES20.GL_FRAMEBUFFER_COMPLETE) { "Processing FBO incomplete: $fbStatus" }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    private fun ensureBokehPyramid(srcW: Int, srcH: Int, maxLongSide: Int = adaptiveBokehMaxSide) {
        val (targetW, targetH) = PortraitMaskMath.computeBokehBufferSize(srcW, srcH, maxLongSide)
        val halfW = ((targetW / 2) and -2).coerceAtLeast(32)
        val halfH = ((targetH / 2) and -2).coerceAtLeast(32)
        if (bokehTexWidth == targetW && bokehTexHeight == targetH &&
            bokehHalfWidth == halfW && bokehHalfHeight == halfH &&
            bokehFboIds[0] != 0 && bokehFboIds[1] != 0 && bokehFboIds[2] != 0 &&
            bokehHalfFboIds[0] != 0 && bokehHalfFboIds[1] != 0
        ) return

        if (bokehFboIds[0] == 0) GLES20.glGenFramebuffers(3, bokehFboIds, 0)
        if (bokehTexIds[0] == 0) GLES20.glGenTextures(3, bokehTexIds, 0)
        if (bokehHalfFboIds[0] == 0) GLES20.glGenFramebuffers(2, bokehHalfFboIds, 0)
        if (bokehHalfTexIds[0] == 0) GLES20.glGenTextures(2, bokehHalfTexIds, 0)

        for (i in 0..2) {
            GLES20.glActiveTexture(VideoTextureUnits.glTextureEnum(VideoTextureUnits.BOKEH_BLUR))
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, bokehTexIds[i])
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, targetW, targetH, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
            )
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, bokehFboIds[i])
            GLES20.glFramebufferTexture2D(
                GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, bokehTexIds[i], 0
            )
            val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
            check(status == GLES20.GL_FRAMEBUFFER_COMPLETE) { "Bokeh pyramid FBO[$i] incomplete: $status" }
        }
        for (i in 0..1) {
            GLES20.glActiveTexture(VideoTextureUnits.glTextureEnum(VideoTextureUnits.BOKEH_BLUR))
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, bokehHalfTexIds[i])
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, halfW, halfH, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
            )
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, bokehHalfFboIds[i])
            GLES20.glFramebufferTexture2D(
                GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, bokehHalfTexIds[i], 0
            )
            val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
            check(status == GLES20.GL_FRAMEBUFFER_COMPLETE) { "Bokeh half FBO[$i] incomplete: $status" }
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        bokehTexWidth = targetW
        bokehTexHeight = targetH
        bokehHalfWidth = halfW
        bokehHalfHeight = halfH
    }

    private fun applyActiveYuvTextureSet(set: YuvTextureSet) {
        set.lastUsedSeq = ++yuvTexPoolSeq
        activeYuvTexSet = set
        yuvTexIds[0] = set.yTexId
        yuvTexIds[1] = set.uTexId
        yuvTexIds[2] = set.vTexId
        uvPackedTexId = set.uvPackedTexId
        yuvTexWidth = set.width
        yuvTexHeight = set.height
        yuvTexSemiPlanar = set.useSemiPlanar
        uvPackedTexWidth = set.uvPackedWidth
        uvPackedTexHeight = set.uvPackedHeight
    }

    private fun allocateYuvTextureSetStorage(set: YuvTextureSet, w: Int, h: Int, useSemiPlanar: Boolean) {
        set.width = w
        set.height = h
        set.useSemiPlanar = useSemiPlanar
        GLES20.glActiveTexture(VideoTextureUnits.glTextureEnum(VideoTextureUnits.Y_PLANE))
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, set.yTexId)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, w, h, 0,
            GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, null
        )
        // Always allocate valid minimal/planar U/V textures so samplers are complete on all drivers.
        val cw = if (useSemiPlanar) 2 else w / 2
        val ch = if (useSemiPlanar) 2 else h / 2
        GLES20.glActiveTexture(VideoTextureUnits.glTextureEnum(VideoTextureUnits.U_PLANE))
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, set.uTexId)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, cw, ch, 0,
            GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, null
        )
        GLES20.glActiveTexture(VideoTextureUnits.glTextureEnum(VideoTextureUnits.V_PLANE))
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, set.vTexId)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, cw, ch, 0,
            GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, null
        )
        val targetUvW = if (useSemiPlanar) w / 2 else 2
        val targetUvH = if (useSemiPlanar) h / 2 else 2
        set.uvPackedWidth = targetUvW
        set.uvPackedHeight = targetUvH
        GLES20.glActiveTexture(VideoTextureUnits.glTextureEnum(VideoTextureUnits.UV_PACKED))
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, set.uvPackedTexId)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE_ALPHA, targetUvW, targetUvH, 0,
            GLES20.GL_LUMINANCE_ALPHA, GLES20.GL_UNSIGNED_BYTE, null
        )
        checkGlError("ensureYuvTextures_${w}x${h}_sp=$useSemiPlanar")
    }

    private fun configureLinearClamp2D(texId: Int) {
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    private fun ensureYuvTextures(w: Int, h: Int, useSemiPlanar: Boolean) {
        val current = activeYuvTexSet
        if (current != null && current.width == w && current.height == h && current.useSemiPlanar == useSemiPlanar) {
            return
        }
        // Fast O(1) swap when switching between cached Main/Ultra-Wide resolution sets (zero glTexImage2D stall).
        for (i in 0 until yuvTextureSetPool.size) {
            val candidate = yuvTextureSetPool[i]
            if (candidate.width == w && candidate.height == h && candidate.useSemiPlanar == useSemiPlanar) {
                applyActiveYuvTextureSet(candidate)
                return
            }
        }
        val targetSet = when {
            yuvTextureSetPool.isEmpty() -> {
                // Reuse the 4 texture handles already created in initGlResources() for set 0.
                YuvTextureSet(
                    width = w, height = h, useSemiPlanar = useSemiPlanar,
                    yTexId = yuvTexIds[0], uTexId = yuvTexIds[1], vTexId = yuvTexIds[2],
                    uvPackedTexId = uvPackedTexId
                ).also { yuvTextureSetPool.add(it) }
            }
            yuvTextureSetPool.size < 2 -> {
                val ids = IntArray(4)
                GLES20.glGenTextures(4, ids, 0)
                for (id in ids) configureLinearClamp2D(id)
                YuvTextureSet(
                    width = w, height = h, useSemiPlanar = useSemiPlanar,
                    yTexId = ids[0], uTexId = ids[1], vTexId = ids[2],
                    uvPackedTexId = ids[3]
                ).also { yuvTextureSetPool.add(it) }
            }
            else -> {
                // Evict least-recently-used texture set only if a 3rd distinct geometry appears.
                var lru = yuvTextureSetPool[0]
                for (i in 1 until yuvTextureSetPool.size) {
                    if (yuvTextureSetPool[i].lastUsedSeq < lru.lastUsedSeq) lru = yuvTextureSetPool[i]
                }
                lru
            }
        }
        allocateYuvTextureSetStorage(targetSet, w, h, useSemiPlanar)
        applyActiveYuvTextureSet(targetSet)
    }

    private fun buildProgram(vs: String, fs: String): Int {
        val v = compileShader(GLES20.GL_VERTEX_SHADER, vs)
        val f = compileShader(GLES20.GL_FRAGMENT_SHADER, fs)
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, v)
        GLES20.glAttachShader(prog, f)
        GLES20.glLinkProgram(prog)
        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linkStatus, 0)
        GLES20.glDeleteShader(v)
        GLES20.glDeleteShader(f)
        if (linkStatus[0] == 0) {
            val log = GLES20.glGetProgramInfoLog(prog)
            GLES20.glDeleteProgram(prog)
            throw IllegalStateException("GLSL program link failed: $log")
        }
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val sh = GLES20.glCreateShader(type)
        GLES20.glShaderSource(sh, src)
        GLES20.glCompileShader(sh)
        val status = IntArray(1)
        GLES20.glGetShaderiv(sh, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(sh)
            GLES20.glDeleteShader(sh)
            throw IllegalStateException("GLSL shader compile failed ($type): $log")
        }
        return sh
    }

    private fun createMediaStoreVideoUri(): Uri {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "VID_YUV_$ts")
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/ProCamera")
            }
        }
        return context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv)
            ?: throw IllegalStateException("MediaStore insert returned null")
    }

    private fun cleanupInternal() {
        glReady.set(false)
        audioFormatFallbackRunnable?.let { glHandler?.removeCallbacks(it) }
        audioFormatFallbackRunnable = null
        synchronized(muxerLock) {
            pendingMuxerSamples.clear()
        }
        runCatching { audioRecord?.release() }; audioRecord = null
        runCatching { audioEncoder?.stop(); audioEncoder?.release() }; audioEncoder = null
        runCatching { videoEncoder?.stop(); videoEncoder?.release() }; videoEncoder = null
        runCatching { encoderInputSurface?.release() }; encoderInputSurface = null
        runCatching { muxer?.release() }; muxer = null
        runCatching { outputPfd?.close() }; outputPfd = null

        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            runCatching {
                if (yuvTextureSetPool.isNotEmpty()) {
                    for (set in yuvTextureSetPool) {
                        val ids = intArrayOf(set.yTexId, set.uTexId, set.vTexId, set.uvPackedTexId)
                        GLES20.glDeleteTextures(ids.size, ids, 0)
                    }
                    yuvTextureSetPool.clear()
                    activeYuvTexSet = null
                    yuvTexIds[0] = 0; yuvTexIds[1] = 0; yuvTexIds[2] = 0
                    uvPackedTexId = 0
                } else {
                    GLES20.glDeleteTextures(3, yuvTexIds, 0)
                    if (uvPackedTexId != 0) GLES20.glDeleteTextures(1, intArrayOf(uvPackedTexId), 0)
                    uvPackedTexId = 0
                }
                standbyTexPrewarmed = false
                cachedUvW = -1
                lastCalScratch = null
                GLES20.glDeleteTextures(1, fboTexIds, 0)
                if (bokehTexIds[0] != 0 || bokehTexIds[1] != 0 || bokehTexIds[2] != 0) {
                    GLES20.glDeleteTextures(3, bokehTexIds, 0)
                    bokehTexIds[0] = 0
                    bokehTexIds[1] = 0
                    bokehTexIds[2] = 0
                }
                if (bokehHalfTexIds[0] != 0 || bokehHalfTexIds[1] != 0) {
                    GLES20.glDeleteTextures(2, bokehHalfTexIds, 0)
                    bokehHalfTexIds[0] = 0
                    bokehHalfTexIds[1] = 0
                }
                if (bokehFboIds[0] != 0 || bokehFboIds[1] != 0 || bokehFboIds[2] != 0) {
                    GLES20.glDeleteFramebuffers(3, bokehFboIds, 0)
                    bokehFboIds[0] = 0
                    bokehFboIds[1] = 0
                    bokehFboIds[2] = 0
                }
                if (bokehHalfFboIds[0] != 0 || bokehHalfFboIds[1] != 0) {
                    GLES20.glDeleteFramebuffers(2, bokehHalfFboIds, 0)
                    bokehHalfFboIds[0] = 0
                    bokehHalfFboIds[1] = 0
                }
                if (lutTexId != 0) GLES20.glDeleteTextures(1, intArrayOf(lutTexId), 0)
                if (maskTexId != 0) GLES20.glDeleteTextures(1, intArrayOf(maskTexId), 0)
                lutTexId = 0
                maskTexId = 0
                fboWidth = 0
                fboHeight = 0
                bokehTexWidth = 0
                bokehTexHeight = 0
                bokehHalfWidth = 0
                bokehHalfHeight = 0
                bokehPyramidReady = false
                hasUploadedMask = false
                currentMaskConfidence = 0f
                adaptiveBokehMaxSide = PortraitMaskMath.BOKEH_SIDE_HIGH
                uploadedMaskSeq = -1L
                uploadedMaskLensKey = ""
                uploadedMaskTimestampNs = 0L
                uploadedMaskTexW = PortraitMaskMath.MODEL_INPUT_SIZE
                uploadedMaskTexH = PortraitMaskMath.MODEL_INPUT_SIZE
                portraitDiagFrames = 0L
                loggedFirstPortraitMask = false
                activePortraitEngineLabel = "none"
                GLES20.glDeleteFramebuffers(1, fboIds, 0)
                if (processProgram != 0) GLES20.glDeleteProgram(processProgram)
                if (bokehBlurHProgram != 0) GLES20.glDeleteProgram(bokehBlurHProgram)
                if (bokehSepProgram != 0) GLES20.glDeleteProgram(bokehSepProgram)
                if (bokehBlurVProgram != 0) GLES20.glDeleteProgram(bokehBlurVProgram)
                if (blitProgram != 0) GLES20.glDeleteProgram(blitProgram)
                if (fusedProgram != 0) GLES20.glDeleteProgram(fusedProgram)
                if (fastCopyProgram != 0) GLES20.glDeleteProgram(fastCopyProgram)
                processProgram = 0
                bokehBlurHProgram = 0
                bokehSepProgram = 0
                bokehBlurVProgram = 0
                blitProgram = 0
                fusedProgram = 0
                fastCopyProgram = 0
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(eglDisplay, previewEglSurface)
                }
                EGL14.eglDestroySurface(eglDisplay, eglSurface)
                EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglTerminate(eglDisplay)
            }
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglConfig = null
        eglContext = EGL14.EGL_NO_CONTEXT
        eglSurface = EGL14.EGL_NO_SURFACE
        previewEglSurface = EGL14.EGL_NO_SURFACE
        isTransitioningToRecord.set(false)
        previewOnly = false
        previewOutputWidth = 0
        previewOutputHeight = 0
        gyroTrackerForEis = null
        gyroEisEnabled = false
        eisFocalLengthPx = 0f
        resetEisState()

        synchronized(slotLock) {
            pendingSlot = null
            freeSlotPool = null
            lookaheadSlots.clear()
            recycledSlotQueue.clear()
            writeSlot = YuvFrameSlot()
            spareSlot = YuvFrameSlot()
            renderSlot = YuvFrameSlot()
        }

        videoDrainThread?.quitSafely()
        videoDrainThread = null
        videoDrainHandler = null
        videoDrainPending.set(false)
        glThread?.quitSafely()
        glThread = null
        glHandler = null
        isRecording.set(false)
        isStopping.set(false)
    }

    companion object {
        // GLSL ES 1.00-safe 12-row (13-knot) rolling-shutter mesh interpolation helper.
        // Uses a constant-index loop with hat weights summing to 1.0 for exact piecewise-linear
        // row interpolation matching EisRowMeshTransform.sampleRow() with zero dynamic array indexing.
        private const val GLSL_EIS_ROW_MESH_FUNCTION = """
            uniform float uEisRigidMode;
            uniform vec2 uEisRowOffset[13];
            uniform vec2 uEisRowRot[13];
            vec2 applyEisRowMesh(vec2 sensorUv) {
                if (uEisRigidMode > 0.5) {
                    vec2 pEis = (sensorUv - vec2(0.5)) * uFrameSize;
                    vec2 rEis = vec2(pEis.x * uEisRot.x - pEis.y * uEisRot.y,
                                     pEis.x * uEisRot.y + pEis.y * uEisRot.x);
                    return clamp((rEis * uEisZoomInv) / uFrameSize + vec2(0.5) + uEisOffset, vec2(0.001), vec2(0.999));
                }
                float s = clamp(sensorUv.y, 0.0, 1.0) * 12.0;
                vec2 rowOff = vec2(0.0);
                vec2 rowRot = vec2(0.0);
                for (int i = 0; i <= 12; i++) {
                    float w = max(0.0, 1.0 - abs(s - float(i)));
                    rowOff += uEisRowOffset[i] * w;
                    rowRot += uEisRowRot[i] * w;
                }
                float rLen = max(length(rowRot), 0.0001);
                rowRot /= rLen;
                vec2 pEis = (sensorUv - vec2(0.5)) * uFrameSize;
                vec2 rEis = vec2(pEis.x * rowRot.x - pEis.y * rowRot.y,
                                 pEis.x * rowRot.y + pEis.y * rowRot.x);
                return clamp((rEis * uEisZoomInv) / uFrameSize + vec2(0.5) + rowOff, vec2(0.001), vec2(0.999));
            }
        """

        private const val YUV_PROCESS_VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aYuvTexCoord;
            attribute vec2 aScreenCoord;
            uniform int uRotationDegrees;
            uniform vec2 uCropScale;
            varying vec2 vYuvCoord;
            varying vec2 vScreenCoord;
            void main() {
                gl_Position = aPosition;
                // Crop in final/display coordinates, then map those coordinates into sensor UV space.
                vec2 outputUv = (aYuvTexCoord - vec2(0.5)) * uCropScale + vec2(0.5);
                float ux = outputUv.x;
                float uy = outputUv.y;
                vec2 uv;
                if (uRotationDegrees == 90) {
                    uv = vec2(uy, 1.0 - ux);
                } else if (uRotationDegrees == 180) {
                    uv = vec2(1.0 - ux, 1.0 - uy);
                } else if (uRotationDegrees == 270) {
                    uv = vec2(1.0 - uy, ux);
                } else {
                    uv = vec2(ux, uy);
                }
                vYuvCoord = uv;
                vScreenCoord = aScreenCoord;
            }
        """

        /**
         * Lean GPU GLSL shader operating directly on real YUV_420_888 planes:
         * - DataSpace-aware BT.709 / BT.601 and full / limited-range YUV -> RGB conversion on the GPU
         * - EIS+ gyro warp when enabled
         * - Pure natural passthrough preserving original sensor detail, color, and texture
         */
        private const val YUV_LOW_LIGHT_FRAGMENT_SHADER = """
            precision highp float;
            uniform sampler2D uYTex;
            uniform sampler2D uUTex;
            uniform sampler2D uVTex;
            uniform sampler2D uUvTex;
            uniform int uUvPackedMode;
            uniform int uColorMatrixMode;
            uniform int uColorRangeLimited;
            uniform vec2 uEisOffset;
            uniform float uEisZoomInv;
            uniform vec2 uEisRot;
            uniform vec2 uFrameSize;
            varying vec2 vYuvCoord;
            varying vec2 vScreenCoord;
        """ + GLSL_EIS_ROW_MESH_FUNCTION + ColorScience.GLSL_COLOR_SCIENCE_FUNCTIONS + """

            vec3 sampleYuvRaw(vec2 uv) {
                float y = texture2D(uYTex, uv).r;
                float u;
                float v;
                if (uUvPackedMode == 1) {
                    vec2 pair = texture2D(uUvTex, uv).ra - 0.5;
                    u = pair.x;
                    v = pair.y;
                } else if (uUvPackedMode == 2) {
                    vec2 pair = texture2D(uUvTex, uv).ar - 0.5;
                    u = pair.x;
                    v = pair.y;
                } else {
                    u = texture2D(uUTex, uv).r - 0.5;
                    v = texture2D(uVTex, uv).r - 0.5;
                }
                return vec3(y, u, v);
            }

            vec3 yuvToRgb(vec3 yuv) {
                float y = yuv.x;
                float u = yuv.y;
                float v = yuv.z;
                if (uColorRangeLimited == 1) {
                    y = (y - (16.0 / 255.0)) * (255.0 / 219.0);
                    u = u * (255.0 / 224.0);
                    v = v * (255.0 / 224.0);
                }
                vec3 rgb;
                if (uColorMatrixMode == 0) {
                    // BT.709 (matches COLOR_STANDARD_BT709)
                    rgb.r = y + 1.5748 * v;
                    rgb.g = y - 0.187324 * u - 0.468124 * v;
                    rgb.b = y + 1.8556 * u;
                } else if (uColorMatrixMode == 2) {
                    // BT.2020 NCL (matches COLOR_STANDARD_BT2020)
                    rgb.r = y + 1.4746 * v;
                    rgb.g = y - 0.164553 * u - 0.571353 * v;
                    rgb.b = y + 1.8814 * u;
                } else {
                    // BT.601
                    rgb.r = y + 1.402 * v;
                    rgb.g = y - 0.344136 * u - 0.714136 * v;
                    rgb.b = y + 1.772 * u;
                }
                return softGamutCompressRgb(rgb, uColorMatrixMode);
            }

            void main() {
                vec2 sampleCoord = applyEisRowMesh(vYuvCoord);

                vec3 rgb = yuvToRgb(sampleYuvRaw(sampleCoord));
                gl_FragColor = vec4(rgb, 1.0);
            }
        """

        private const val YUV_FUSED_VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aYuvTexCoord;
            uniform int uRotationDegrees;
            uniform float uMirrorX;
            uniform float uMirrorY;
            uniform vec2 uCropScale;
            varying vec2 vYuvCoord;
            void main() {
                gl_Position = aPosition;
                // Crop in final/display coordinates before applying the sensor-to-display rotation.
                vec2 outputUv = (aYuvTexCoord - vec2(0.5)) * uCropScale + vec2(0.5);
                float ux = (uMirrorX > 0.5) ? (1.0 - outputUv.x) : outputUv.x;
                float uy = (uMirrorY > 0.5) ? (1.0 - outputUv.y) : outputUv.y;
                vec2 uv;
                if (uRotationDegrees == 90) {
                    uv = vec2(uy, 1.0 - ux);
                } else if (uRotationDegrees == 180) {
                    uv = vec2(1.0 - ux, 1.0 - uy);
                } else if (uRotationDegrees == 270) {
                    uv = vec2(1.0 - uy, ux);
                } else {
                    uv = vec2(ux, uy);
                }
                vYuvCoord = uv;
            }
        """

        // Shared GLSL ES 1.00 video grading & software sharpness uniforms/helper.
        // Zero-cost when uEditEnabled <= 0.5; safe against pow(0)/NaN on all GPUs.
        private const val GLSL_VIDEO_EDIT_FUNCTIONS = """
            uniform float uEditEnabled;
            uniform float uEditContrast;
            uniform float uEditShadowContrast;
            uniform float uEditTonality;
            uniform float uEditShadows;
            uniform float uEditHighlights;
            uniform float uEditSharpness;
            uniform float uEditNoiseReduction;
            uniform float uEditSaturation;
            uniform float uEditWarmth;
            uniform float uAdaptEdgeScale;
            uniform float uAdaptMicroGain;
            uniform float uAdaptCardRadius;
            uniform float uAdaptDiagRadius;
            uniform float uAdaptCoring;
            uniform float uAdaptHaloLimit;
            uniform float uAdaptSliderHaloExtra;
            uniform float uAdaptNrTextureGuard;

            float videoEditLuma(vec3 color) {
                return dot(color, vec3(0.2126, 0.7152, 0.0722));
            }

            // Anti-halo, noise-gated luma unsharp resolve shared by both GPU video shaders.
            float resolveAntiHaloSharpen(
                float centerLuma,
                float avgLuma,
                float minLuma,
                float maxLuma,
                float sharpness,
                float noiseReduction,
                float rangeScale
            ) {
                float s = clamp(sharpness, 0.0, 1.0);
                float rawDetail = centerLuma - avgLuma;
                // Fixed clean coring gate keeps Sharpening strictly independent of Noise Reduction.
                float coring = 0.008 * rangeScale;
                float gate = smoothstep(coring * 0.4, coring * 2.2, abs(rawDetail));
                float sharpened = centerLuma + rawDetail * gate * (s * 3.0);
                float haloMargin = (0.035 + s * 0.065) * rangeScale;
                float lowBound = max(0.0, minLuma - haloMargin);
                float highBound = min(1.0, maxLuma + haloMargin);
                return clamp(clamp(sharpened, lowBound, highBound), 0.0, 1.0);
            }

            // Resolution-, zoom-, and noise-aware micro-texture boost with silhouette halo suppression.
            // Never modifies global contrast, exposure, tonality, or color saturation.
            float resolveAdaptiveMicroDetail(
                float centerLuma,
                float avgLuma,
                float minLuma,
                float maxLuma,
                float microGain,
                float coringThreshold,
                float haloLimit,
                float rangeScale
            ) {
                if (microGain <= 0.004) return centerLuma;
                float rawDetail = centerLuma - avgLuma;
                float absDetail = abs(rawDetail);
                float coring = max(coringThreshold * rangeScale, 0.002);
                float lowGate = smoothstep(coring * 0.55, coring * 2.2, absDetail);
                float localSpan = max(maxLuma - minLuma, 0.0);
                float silhouetteGuard = 1.0 - smoothstep(0.16 * rangeScale, 0.44 * rangeScale, localSpan) * 0.65;
                float detailDelta = rawDetail * (microGain * 2.35 * lowGate * silhouetteGuard);
                float halo = max(haloLimit * rangeScale, 0.008);
                float lo = max(0.0, minLuma - halo);
                float hi = min(1.0, maxLuma + halo);
                return clamp(clamp(centerLuma + detailDelta, lo, hi), 0.0, 1.0);
            }

            // Exact luminance-preserving chroma scaling used by Camera Pro's
            // preview colour shader for shadow, midtone and highlight tone edits.
            vec3 setVideoEditLumaPreservingChroma(vec3 rgb, float targetLuma) {
                vec3 safeRgb = max(rgb, vec3(0.0));
                float sourceLuma = videoEditLuma(safeRgb);
                if (sourceLuma <= 0.0001) return vec3(max(targetLuma, 0.0));
                return safeRgb * (max(targetLuma, 0.0) / sourceLuma);
            }

            // Camera Pro ContrastShader's normalized algebraic S-curve.
            vec3 applyCameraProContrastSCurve(vec3 color, float normalizedContrast) {
                float slope = clamp(1.0 + normalizedContrast * 0.5, 0.5, 1.5);
                if (abs(slope - 1.0) < 0.0001) return color;
                vec3 bounded = clamp(color, 0.0, 1.0);
                vec3 centered = bounded * 2.0 - 1.0;
                float slopeSquared = slope * slope;
                vec3 curved = 0.5 + 0.5 * slope * centered *
                    inversesqrt(vec3(1.0) + (slopeSquared - 1.0) * centered * centered);
                return curved + (color - bounded) / slopeSquared;
            }

            // Strictly monotonic perceptual HDR highlight shoulder curve matching VideoEditParams.computeHighlightCurveLuma.
            float computeHighlightCurveLuma(float luma, float highlights) {
                float l = clamp(luma, 0.0, 1.0);
                float h = clamp(highlights, -1.0, 1.0);
                if (abs(h) <= 0.001 || l <= 0.50) return l;
                float u = clamp((l - 0.50) / 0.50, 0.0, 1.0);
                if (h < 0.0) {
                    float pull = -h;
                    float maxOut = 1.0 - 0.42 * pull;
                    float shape = u * (0.34 + 0.66 * u);
                    float target = 0.50 + (maxOut - 0.50) * shape;
                    return clamp(mix(l, target, pull), 0.50, 1.0);
                } else {
                    float lifted = l + 0.28 * h * u * (2.0 - u);
                    return clamp(lifted, 0.0, 1.0);
                }
            }

            // Camera Pro PreviewShadowsHighlightsShader masks upgraded with midtone-preserving HDR highlight recovery.
            vec3 applyCameraProShadowsHighlights(vec3 inputColor, float localLumaAvg) {
                vec3 color = inputColor;
                float sourceLuma = clamp(videoEditLuma(color), 0.0, 1.0);
                float highlights = clamp(uEditHighlights, -1.0, 1.0);
                float shadows = clamp(uEditShadows, -1.0, 1.0);

                if (abs(highlights) > 0.001 && sourceLuma > 0.50) {
                    float targetLuma = computeHighlightCurveLuma(sourceLuma, highlights);
                    if (highlights < 0.0) {
                        float pull = -highlights;
                        float hiMask = smoothstep(0.50, 0.90, sourceLuma);
                        if (localLumaAvg >= 0.0) {
                            float safeLocal = clamp(localLumaAvg, 0.0, 1.0);
                            float broadHi = smoothstep(0.58, 0.98, safeLocal);
                            // Deeply dim broad bright regions without flattening midtones/shadows.
                            float broadDim = broadHi * hiMask * pull * 0.22;
                            // Restore highlight micro-contrast for crisp clouds, lamps & bright textures.
                            float rawDetail = clamp(sourceLuma - safeLocal, -0.22, 0.22);
                            float detailBoost = rawDetail * hiMask * pull * 2.0;
                            targetLuma = clamp(targetLuma - broadDim + detailBoost, 0.08, 1.0);
                        }
                        vec3 lumScaled = setVideoEditLumaPreservingChroma(color, targetLuma);
                        color = max(lumScaled, vec3(0.0));
                    } else {
                        color = setVideoEditLumaPreservingChroma(color, targetLuma);
                    }
                }

                if (abs(shadows) > 0.001) {
                    float shadowMask = 1.0 - smoothstep(0.0, 0.5, sourceLuma);
                    vec3 shadowTarget = (shadows > 0.0)
                        ? (mix(color, vec3(sourceLuma), shadows * 0.2) + color * shadows * 0.5)
                        : (color * (1.0 + shadows * 0.5));
                    color = mix(color, shadowTarget, shadowMask);
                }
                return max(color, vec3(0.0));
            }

            vec3 applyVideoEdit(vec3 rgb, float localLumaAvg) {
                vec3 c = clamp(rgb, 0.0, 1.0);
                float inputSourceLuma = clamp(videoEditLuma(c), 0.0, 1.0);

                // Camera Pro grading order: shadows/highlights -> S-curve contrast.
                c = applyCameraProShadowsHighlights(c, localLumaAvg);
                c = applyCameraProContrastSCurve(c, uEditContrast);

                // Shadow contrast strictly masked to shadows [0.0, 0.50] so midtones and highlights
                // (>= 0.50) remain bit-exact untouched.
                // Pure tonal S-curve ONLY — strictly independent of Texture Enhancement, Sharpening,
                // and Noise Reduction (no hidden chroma desaturation or local unsharp boost).
                // - Negative shadow contrast applies the S-curve per RGB channel (identical to normal
                //   Contrast, avoiding luma-ratio chroma blow-up / oversaturation).
                // - Positive shadow contrast keeps luminance-preserving chroma scaling.
                float toneLuma = clamp(videoEditLuma(c), 0.0, 1.0);
                if (abs(uEditShadowContrast) > 0.0001) {
                    float shadowContrastMask = 1.0 - smoothstep(0.20, 0.50, toneLuma);
                    if (shadowContrastMask > 0.0001) {
                        if (uEditShadowContrast < 0.0) {
                            vec3 curvedRgb = applyCameraProContrastSCurve(c, uEditShadowContrast);
                            c = mix(c, curvedRgb, shadowContrastMask);
                        } else {
                            float contrastedShadow = applyCameraProContrastSCurve(
                                vec3(toneLuma),
                                uEditShadowContrast
                            ).x;
                            float adjustedShadowLuma = mix(toneLuma, contrastedShadow, shadowContrastMask);
                            c = setVideoEditLumaPreservingChroma(c, adjustedShadowLuma);
                        }
                        toneLuma = clamp(videoEditLuma(c), 0.0, 1.0);
                    }
                }

                // Keep the existing quadratic Tonality response, but bend only
                // luminance and carry chroma by the same scalar ratio.
                if (abs(uEditTonality) > 0.0001) {
                    float toneAmount = uEditTonality * 0.22 * 4.0;
                    float adjustedToneLuma = clamp(
                        toneLuma + toneAmount * toneLuma * (1.0 - toneLuma),
                        0.0, 1.0
                    );
                    c = setVideoEditLumaPreservingChroma(c, adjustedToneLuma);
                }

                // Camera Pro temperature/saturation stage.
                c.r += uEditWarmth * 0.1;
                c.b -= uEditWarmth * 0.1;
                float finalLuma = videoEditLuma(c);
                c = mix(vec3(finalLuma), c, 1.0 + uEditSaturation * 0.85);

                return softGamutCompressRgb(c, 0);
            }
        """

        // Shared GLSL ES 1.00 adaptive local shadow recovery & highlight shoulder guard.
        // Zero-cost skip when balanced (uAutoShadowRecovery <= 0.004 && uAutoHighlightGuard <= 0.004).
        // Mirrors AdaptiveShadowToneParams.applyToRgb exactly so live preview and encoded MP4 match.
        private const val GLSL_ADAPTIVE_LOCAL_SHADOW_FUNCTIONS = """
            uniform float uAutoShadowRecovery;
            uniform float uAutoShadowCeiling;
            uniform float uAutoHighlightGuard;
            uniform float uAutoShadowNoiseGuard;
            uniform float uAutoLocalContrastMix;

            vec3 applyAdaptiveLocalShadowRecovery(vec3 rgb, float localLumaAvg) {
                float luma = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
                if (luma <= 0.0001) return rgb;
                float safeLocal = clamp(localLumaAvg, 0.0, 1.0);
                float mixAmt = clamp(uAutoLocalContrastMix, 0.0, 0.9);
                float effectiveLuma = mix(luma, safeLocal, mixAmt);
                float targetLuma = luma;

                if (uAutoShadowRecovery > 0.004) {
                    float ceilL = clamp(uAutoShadowCeiling, 0.32, 0.56);
                    float localMask = 1.0 - smoothstep(ceilL * 0.26, ceilL, effectiveLuma);
                    float pixelGuard = 1.0 - smoothstep(ceilL * 0.78, ceilL + 0.14, luma);
                    float ng = clamp(uAutoShadowNoiseGuard, 0.0, 1.0);
                    float floorStart = 0.004 + ng * 0.020;
                    float floorEnd = 0.032 + ng * 0.085;
                    float noiseFloorGate = smoothstep(floorStart, floorEnd, luma);
                    float floorBlend = 1.0 - ng * 0.58;
                    float effectiveFloor = mix(floorBlend, 1.0, noiseFloorGate);

                    float mask = localMask * pixelGuard * effectiveFloor;
                    float darkDeficit = max(ceilL - luma, 0.0) / ceilL;
                    float liftShape = darkDeficit * (1.0 - darkDeficit * 0.28);
                    float gainLimit = uAutoShadowRecovery * (1.0 - ng * 0.34);
                    float localDetail = (luma - safeLocal) * (0.14 * uAutoShadowRecovery * (1.0 - ng * 0.65));
                    float lift = (luma * 0.42 + 0.055) * liftShape * gainLimit * 2.15;
                    targetLuma = clamp(luma + lift * mask + localDetail * mask, 0.0, 1.0);
                }

                if (uAutoHighlightGuard > 0.004 && targetLuma > 0.84) {
                    float hiT = clamp((targetLuma - 0.84) / 0.16, 0.0, 1.0);
                    float compressed = hiT * hiT * uAutoHighlightGuard * 0.42;
                    targetLuma = clamp(targetLuma - compressed * 0.16, 0.0, 1.0);
                }

                float ratio = clamp(targetLuma / luma, 0.4, 3.2);
                vec3 outRgb = softGamutCompressRgb(rgb * ratio, 0);

                // Subtle noise-aware chroma suppression strictly in deeply lifted high-ISO shadows.
                if (uAutoShadowNoiseGuard > 0.15 && uAutoShadowRecovery > 0.05 && luma < 0.14) {
                    float chMask = (1.0 - smoothstep(0.03, 0.14, luma)) *
                        uAutoShadowNoiseGuard * uAutoShadowRecovery * 0.45;
                    outRgb = mix(outRgb, vec3(targetLuma), clamp(chMask, 0.0, 0.45));
                }
                return outRgb;
            }
        """

        // Single-pass GPU YUV -> Log -> 3D LUT shader
        private const val YUV_FUSED_FRAGMENT_SHADER = """
            precision highp float;
            uniform sampler2D uYTex;
            uniform sampler2D uUTex;
            uniform sampler2D uVTex;
            uniform sampler2D uUvTex;
            uniform int uUvPackedMode;
            uniform sampler2D uLutTex;
            uniform int uColorMatrixMode;
            uniform int uColorRangeLimited;
            uniform vec2 uEisOffset;
            uniform float uEisZoomInv;
            uniform vec2 uEisRot;
            uniform vec2 uFrameSize;
            uniform int uLogMode;
            uniform float uUseBt2020;
            uniform float uLutEnabled;
            uniform float uLutIntensity;
            uniform float uLutSize;
            uniform float uLutMaxIdx;
            uniform float uLutInvSize;
            uniform float uLutInvAtlasW;
            uniform float uTransitionScale;
            uniform float uTransitionGain;
            uniform vec3 uTransitionRgbGain;
            varying vec2 vYuvCoord;
        """ + ColorScience.GLSL_COLOR_SCIENCE_FUNCTIONS + GlLutPreviewView.GLSL_LOG_AND_LUT_FUNCTIONS + GLSL_VIDEO_EDIT_FUNCTIONS + GLSL_EIS_ROW_MESH_FUNCTION + GLSL_ADAPTIVE_LOCAL_SHADOW_FUNCTIONS + PerceptualDepthEngine.GLSL_PERCEPTUAL_DEPTH_FUNCTIONS + """
            vec3 sampleLut3DFast(sampler2D lutTex, vec3 color) {
                vec3 c = clamp(color, 0.0, 1.0);
                float bScaled = c.b * uLutMaxIdx;
                float b0 = floor(bScaled);
                float b1 = min(b0 + 1.0, uLutMaxIdx);
                float bFrac = bScaled - b0;
                float rCoord = c.r * uLutMaxIdx + 0.5;
                float gCoord = (c.g * uLutMaxIdx + 0.5) * uLutInvSize;
                vec2 uv0 = vec2((b0 * uLutSize + rCoord) * uLutInvAtlasW, gCoord);
                vec2 uv1 = vec2((b1 * uLutSize + rCoord) * uLutInvAtlasW, gCoord);
                return mix(texture2D(lutTex, uv0).rgb, texture2D(lutTex, uv1).rgb, bFrac);
            }

            vec3 sampleYuvRawF(vec2 uv) {
                float y = texture2D(uYTex, uv).r;
                float u;
                float v;
                if (uUvPackedMode == 1) {
                    vec2 pair = texture2D(uUvTex, uv).ra - 0.5;
                    u = pair.x;
                    v = pair.y;
                } else if (uUvPackedMode == 2) {
                    vec2 pair = texture2D(uUvTex, uv).ar - 0.5;
                    u = pair.x;
                    v = pair.y;
                } else {
                    u = texture2D(uUTex, uv).r - 0.5;
                    v = texture2D(uVTex, uv).r - 0.5;
                }
                return vec3(y, u, v);
            }

            vec3 yuvToRgbF(vec3 yuv) {
                float y = yuv.x;
                float u = yuv.y;
                float v = yuv.z;
                if (uColorRangeLimited == 1) {
                    y = (y - (16.0 / 255.0)) * (255.0 / 219.0);
                    u = u * (255.0 / 224.0);
                    v = v * (255.0 / 224.0);
                }
                vec3 rgb;
                if (uColorMatrixMode == 0) {
                    rgb.r = y + 1.5748 * v;
                    rgb.g = y - 0.187324 * u - 0.468124 * v;
                    rgb.b = y + 1.8556 * u;
                } else if (uColorMatrixMode == 2) {
                    rgb.r = y + 1.4746 * v;
                    rgb.g = y - 0.164553 * u - 0.571353 * v;
                    rgb.b = y + 1.8814 * u;
                } else {
                    rgb.r = y + 1.402 * v;
                    rgb.g = y - 0.344136 * u - 0.714136 * v;
                    rgb.b = y + 1.772 * u;
                }
                return softGamutCompressRgb(rgb, uColorMatrixMode);
            }

            void main() {
                vec2 baseUv = vYuvCoord;
                if (abs(uTransitionScale - 1.0) > 0.001) {
                    baseUv = clamp((baseUv - vec2(0.5)) / max(uTransitionScale, 0.5) + vec2(0.5), vec2(0.001), vec2(0.999));
                }
                vec2 sampleCoord = applyEisRowMesh(baseUv);

                vec3 rawYuv = sampleYuvRawF(sampleCoord);
                vec2 yTexelAdapt = vec2(1.0) / max(uFrameSize, vec2(1.0));
                vec2 uvMinAdapt = vec2(0.001);
                vec2 uvMaxAdapt = vec2(0.999);
                float rangeScaleAdapt = (uColorRangeLimited == 1) ? (219.0 / 255.0) : 1.0;
                bool adaptiveDetailAppliedF = false;
                if (uEditEnabled > 0.5) {
                    vec2 yTexel = yTexelAdapt;
                    vec2 uvMin = uvMinAdapt;
                    vec2 uvMax = uvMaxAdapt;
                    float rangeScale = rangeScaleAdapt;

                    // Stage 1: Edge-preserving joint-bilateral Noise Reduction (luma + chroma)
                    // Runs before sharpening so detail boost enhances clean signal, not grain.
                    // uAdaptNrTextureGuard gently tightens range sigma on fine texture without disabling NR.
                    if (uEditNoiseReduction > 0.005) {
                        float nr = clamp(uEditNoiseReduction, 0.0, 1.0);
                        float nrSigmaGuard = 1.0 - clamp(uAdaptNrTextureGuard, 0.0, 0.85) * 0.22;
                        vec2 nrStep = yTexel * (1.0 + nr * 1.25);
                        vec2 nrDiag = nrStep * 0.92;
                        float sigL = (0.015 + nr * 0.115) * rangeScale * nrSigmaGuard;
                        float negInv2L = (-0.5 * 1.44269504) / max(sigL * sigL, 0.00001);
                        float nrStrength = clamp(nr * 0.96, 0.0, 0.96);

                        float cY = rawYuv.x;
                        vec2 nUv0 = clamp(sampleCoord + vec2(nrStep.x, 0.0), uvMin, uvMax);
                        vec2 nUv1 = clamp(sampleCoord - vec2(nrStep.x, 0.0), uvMin, uvMax);
                        vec2 nUv2 = clamp(sampleCoord + vec2(0.0, nrStep.y), uvMin, uvMax);
                        vec2 nUv3 = clamp(sampleCoord - vec2(0.0, nrStep.y), uvMin, uvMax);
                        vec2 nUv4 = clamp(sampleCoord + vec2(nrDiag.x, nrDiag.y), uvMin, uvMax);
                        vec2 nUv5 = clamp(sampleCoord + vec2(-nrDiag.x, nrDiag.y), uvMin, uvMax);
                        vec2 nUv6 = clamp(sampleCoord + vec2(nrDiag.x, -nrDiag.y), uvMin, uvMax);
                        vec2 nUv7 = clamp(sampleCoord + vec2(-nrDiag.x, -nrDiag.y), uvMin, uvMax);

                        float y0 = texture2D(uYTex, nUv0).r;
                        float y1 = texture2D(uYTex, nUv1).r;
                        float y2 = texture2D(uYTex, nUv2).r;
                        float y3 = texture2D(uYTex, nUv3).r;
                        float y4 = texture2D(uYTex, nUv4).r;
                        float y5 = texture2D(uYTex, nUv5).r;
                        float y6 = texture2D(uYTex, nUv6).r;
                        float y7 = texture2D(uYTex, nUv7).r;

                        float d0 = y0 - cY; float w0 = exp2(d0 * d0 * negInv2L);
                        float d1 = y1 - cY; float w1 = exp2(d1 * d1 * negInv2L);
                        float d2 = y2 - cY; float w2 = exp2(d2 * d2 * negInv2L);
                        float d3 = y3 - cY; float w3 = exp2(d3 * d3 * negInv2L);
                        float d4 = y4 - cY; float w4 = 0.72 * exp2(d4 * d4 * negInv2L);
                        float d5 = y5 - cY; float w5 = 0.72 * exp2(d5 * d5 * negInv2L);
                        float d6 = y6 - cY; float w6 = 0.72 * exp2(d6 * d6 * negInv2L);
                        float d7 = y7 - cY; float w7 = 0.72 * exp2(d7 * d7 * negInv2L);

                        float ySum = cY + y0 * w0 + y1 * w1 + y2 * w2 + y3 * w3 + y4 * w4 + y5 * w5 + y6 * w6 + y7 * w7;
                        float wSum = 1.0 + w0 + w1 + w2 + w3 + w4 + w5 + w6 + w7;
                        rawYuv.x = mix(cY, ySum / wSum, nrStrength);

                        // Tighter joint-bilateral chroma denoising preserves neighbouring red/orange/yellow
                        // shade boundaries while still suppressing colour blotches on uniform surfaces.
                        // Hoist uUvPackedMode outside the 8 chroma fetches to eliminate 8 branches per pixel.
                        vec2 cUv = rawYuv.yz;
                        vec2 chStep = yTexel * (1.6 + nr * 2.0);
                        vec2 chDiag = chStep * 0.85;
                        float sigCL = (0.020 + nr * 0.085) * rangeScale;
                        float sigCC = (0.018 + nr * 0.075) * rangeScale;
                        float negInv2CL = (-0.5 * 1.44269504) / max(sigCL * sigCL, 0.00001);
                        float negInv2CC = (-0.5 * 1.44269504) / max(sigCC * sigCC, 0.00001);
                        float chStrength = clamp(nr * 0.88, 0.0, 0.88);

                        vec2 cUv0 = clamp(sampleCoord + vec2(chStep.x, 0.0), uvMin, uvMax);
                        vec2 cUv1 = clamp(sampleCoord - vec2(chStep.x, 0.0), uvMin, uvMax);
                        vec2 cUv2 = clamp(sampleCoord + vec2(0.0, chStep.y), uvMin, uvMax);
                        vec2 cUv3 = clamp(sampleCoord - vec2(0.0, chStep.y), uvMin, uvMax);
                        vec2 cUv4 = clamp(sampleCoord + vec2(chDiag.x, chDiag.y), uvMin, uvMax);
                        vec2 cUv5 = clamp(sampleCoord + vec2(-chDiag.x, chDiag.y), uvMin, uvMax);
                        vec2 cUv6 = clamp(sampleCoord + vec2(chDiag.x, -chDiag.y), uvMin, uvMax);
                        vec2 cUv7 = clamp(sampleCoord + vec2(-chDiag.x, -chDiag.y), uvMin, uvMax);

                        vec3 s0; vec3 s1; vec3 s2; vec3 s3; vec3 s4; vec3 s5; vec3 s6; vec3 s7;
                        if (uUvPackedMode == 1) {
                            s0 = vec3(texture2D(uYTex, cUv0).r, texture2D(uUvTex, cUv0).ra - 0.5);
                            s1 = vec3(texture2D(uYTex, cUv1).r, texture2D(uUvTex, cUv1).ra - 0.5);
                            s2 = vec3(texture2D(uYTex, cUv2).r, texture2D(uUvTex, cUv2).ra - 0.5);
                            s3 = vec3(texture2D(uYTex, cUv3).r, texture2D(uUvTex, cUv3).ra - 0.5);
                            s4 = vec3(texture2D(uYTex, cUv4).r, texture2D(uUvTex, cUv4).ra - 0.5);
                            s5 = vec3(texture2D(uYTex, cUv5).r, texture2D(uUvTex, cUv5).ra - 0.5);
                            s6 = vec3(texture2D(uYTex, cUv6).r, texture2D(uUvTex, cUv6).ra - 0.5);
                            s7 = vec3(texture2D(uYTex, cUv7).r, texture2D(uUvTex, cUv7).ra - 0.5);
                        } else if (uUvPackedMode == 2) {
                            s0 = vec3(texture2D(uYTex, cUv0).r, texture2D(uUvTex, cUv0).ar - 0.5);
                            s1 = vec3(texture2D(uYTex, cUv1).r, texture2D(uUvTex, cUv1).ar - 0.5);
                            s2 = vec3(texture2D(uYTex, cUv2).r, texture2D(uUvTex, cUv2).ar - 0.5);
                            s3 = vec3(texture2D(uYTex, cUv3).r, texture2D(uUvTex, cUv3).ar - 0.5);
                            s4 = vec3(texture2D(uYTex, cUv4).r, texture2D(uUvTex, cUv4).ar - 0.5);
                            s5 = vec3(texture2D(uYTex, cUv5).r, texture2D(uUvTex, cUv5).ar - 0.5);
                            s6 = vec3(texture2D(uYTex, cUv6).r, texture2D(uUvTex, cUv6).ar - 0.5);
                            s7 = vec3(texture2D(uYTex, cUv7).r, texture2D(uUvTex, cUv7).ar - 0.5);
                        } else {
                            s0 = vec3(texture2D(uYTex, cUv0).r, texture2D(uUTex, cUv0).r - 0.5, texture2D(uVTex, cUv0).r - 0.5);
                            s1 = vec3(texture2D(uYTex, cUv1).r, texture2D(uUTex, cUv1).r - 0.5, texture2D(uVTex, cUv1).r - 0.5);
                            s2 = vec3(texture2D(uYTex, cUv2).r, texture2D(uUTex, cUv2).r - 0.5, texture2D(uVTex, cUv2).r - 0.5);
                            s3 = vec3(texture2D(uYTex, cUv3).r, texture2D(uUTex, cUv3).r - 0.5, texture2D(uVTex, cUv3).r - 0.5);
                            s4 = vec3(texture2D(uYTex, cUv4).r, texture2D(uUTex, cUv4).r - 0.5, texture2D(uVTex, cUv4).r - 0.5);
                            s5 = vec3(texture2D(uYTex, cUv5).r, texture2D(uUTex, cUv5).r - 0.5, texture2D(uVTex, cUv5).r - 0.5);
                            s6 = vec3(texture2D(uYTex, cUv6).r, texture2D(uUTex, cUv6).r - 0.5, texture2D(uVTex, cUv6).r - 0.5);
                            s7 = vec3(texture2D(uYTex, cUv7).r, texture2D(uUTex, cUv7).r - 0.5, texture2D(uVTex, cUv7).r - 0.5);
                        }

                        float dl0 = s0.x - cY; vec2 dc0 = s0.yz - cUv; float cw0 = exp2(dl0 * dl0 * negInv2CL + dot(dc0, dc0) * negInv2CC);
                        float dl1 = s1.x - cY; vec2 dc1 = s1.yz - cUv; float cw1 = exp2(dl1 * dl1 * negInv2CL + dot(dc1, dc1) * negInv2CC);
                        float dl2 = s2.x - cY; vec2 dc2 = s2.yz - cUv; float cw2 = exp2(dl2 * dl2 * negInv2CL + dot(dc2, dc2) * negInv2CC);
                        float dl3 = s3.x - cY; vec2 dc3 = s3.yz - cUv; float cw3 = exp2(dl3 * dl3 * negInv2CL + dot(dc3, dc3) * negInv2CC);
                        float dl4 = s4.x - cY; vec2 dc4 = s4.yz - cUv; float cw4 = 0.72 * exp2(dl4 * dl4 * negInv2CL + dot(dc4, dc4) * negInv2CC);
                        float dl5 = s5.x - cY; vec2 dc5 = s5.yz - cUv; float cw5 = 0.72 * exp2(dl5 * dl5 * negInv2CL + dot(dc5, dc5) * negInv2CC);
                        float dl6 = s6.x - cY; vec2 dc6 = s6.yz - cUv; float cw6 = 0.72 * exp2(dl6 * dl6 * negInv2CL + dot(dc6, dc6) * negInv2CC);
                        float dl7 = s7.x - cY; vec2 dc7 = s7.yz - cUv; float cw7 = 0.72 * exp2(dl7 * dl7 * negInv2CL + dot(dc7, dc7) * negInv2CC);

                        vec2 uvSum = cUv + s0.yz * cw0 + s1.yz * cw1 + s2.yz * cw2 + s3.yz * cw3 +
                            s4.yz * cw4 + s5.yz * cw5 + s6.yz * cw6 + s7.yz * cw7;
                        float cwSum = 1.0 + cw0 + cw1 + cw2 + cw3 + cw4 + cw5 + cw6 + cw7;
                        rawYuv.yz = mix(cUv, uvSum / cwSum, chStrength);
                    }

                    // Stage 2: Zoom- & resolution-aware anti-halo adaptive Sharpness (luma only)
                    if (uEditSharpness > 0.005) {
                        float rCard = max(uAdaptCardRadius, 0.5);
                        float rDiag = max(uAdaptDiagRadius, 0.7);
                        vec2 shCard = yTexel * rCard;
                        vec2 shDiag = yTexel * rDiag;
                        float cYSh = rawYuv.x;
                        float yN = texture2D(uYTex, clamp(sampleCoord + vec2(0.0, shCard.y), uvMin, uvMax)).r;
                        float yS = texture2D(uYTex, clamp(sampleCoord - vec2(0.0, shCard.y), uvMin, uvMax)).r;
                        float yE = texture2D(uYTex, clamp(sampleCoord + vec2(shCard.x, 0.0), uvMin, uvMax)).r;
                        float yW = texture2D(uYTex, clamp(sampleCoord - vec2(shCard.x, 0.0), uvMin, uvMax)).r;
                        float yNE = texture2D(uYTex, clamp(sampleCoord + vec2(shDiag.x, shDiag.y), uvMin, uvMax)).r;
                        float yNW = texture2D(uYTex, clamp(sampleCoord + vec2(-shDiag.x, shDiag.y), uvMin, uvMax)).r;
                        float ySE = texture2D(uYTex, clamp(sampleCoord + vec2(shDiag.x, -shDiag.y), uvMin, uvMax)).r;
                        float ySW = texture2D(uYTex, clamp(sampleCoord + vec2(-shDiag.x, -shDiag.y), uvMin, uvMax)).r;
                        float yAvg = ((yN + yS + yE + yW) * 1.35 + (yNE + yNW + ySE + ySW) * 0.65) * 0.125;
                        float yMin = min(cYSh, min(min(min(yN, yS), min(yE, yW)), min(min(yNE, yNW), min(ySE, ySW))));
                        float yMax = max(cYSh, max(max(max(yN, yS), max(yE, yW)), max(max(yNE, yNW), max(ySE, ySW))));
                        float scaledSharp = clamp(uEditSharpness * uAdaptEdgeScale, 0.0, 1.0);
                        float edgeOut = resolveAntiHaloSharpen(
                            cYSh, yAvg, yMin, yMax,
                            scaledSharp, uEditNoiseReduction, rangeScale
                        );
                        float microOut = resolveAdaptiveMicroDetail(
                            edgeOut, yAvg, yMin, yMax,
                            uAdaptMicroGain, uAdaptCoring, uAdaptHaloLimit, rangeScale
                        );
                        float tightHalo = max(
                            (uAdaptHaloLimit + uEditSharpness * uAdaptSliderHaloExtra) * rangeScale,
                            0.010
                        );
                        rawYuv.x = clamp(clamp(microOut, max(0.0, yMin - tightHalo), min(1.0, yMax + tightHalo)), 0.0, 1.0);
                        adaptiveDetailAppliedF = true;
                    }
                }
                // Automatic lightweight 4-tap micro-detail pass when manual sharpness slider is off.
                if (!adaptiveDetailAppliedF && uAdaptMicroGain > 0.004) {
                    vec2 mcStep = yTexelAdapt * max(uAdaptCardRadius, 0.5);
                    float cYm = rawYuv.x;
                    float ymN = texture2D(uYTex, clamp(sampleCoord + vec2(0.0, mcStep.y), uvMinAdapt, uvMaxAdapt)).r;
                    float ymS = texture2D(uYTex, clamp(sampleCoord - vec2(0.0, mcStep.y), uvMinAdapt, uvMaxAdapt)).r;
                    float ymE = texture2D(uYTex, clamp(sampleCoord + vec2(mcStep.x, 0.0), uvMinAdapt, uvMaxAdapt)).r;
                    float ymW = texture2D(uYTex, clamp(sampleCoord - vec2(mcStep.x, 0.0), uvMinAdapt, uvMaxAdapt)).r;
                    float ymAvg = (ymN + ymS + ymE + ymW) * 0.25;
                    float ymMin = min(cYm, min(min(ymN, ymS), min(ymE, ymW)));
                    float ymMax = max(cYm, max(max(ymN, ymS), max(ymE, ymW)));
                    rawYuv.x = resolveAdaptiveMicroDetail(
                        cYm, ymAvg, ymMin, ymMax,
                        uAdaptMicroGain, uAdaptCoring, uAdaptHaloLimit, rangeScaleAdapt
                    );
                }
                vec3 workRgb = yuvToRgbF(rawYuv);
                vec3 pdrPreRgb = workRgb;
                float sharedLocalLuma = -1.0;
                bool needAutoLocal = uAutoShadowRecovery > 0.004 || uAutoHighlightGuard > 0.004;
                bool needEditLocal = uEditEnabled > 0.5 && uEditHighlights < -0.005;
                if (needAutoLocal || needEditLocal) {
                    vec2 locStep = vec2(12.0) / max(uFrameSize, vec2(1.0));
                    vec2 locMin = vec2(0.001);
                    vec2 locMax = vec2(0.999);
                    float lyC = (uColorRangeLimited == 1)
                        ? clamp((rawYuv.x - (16.0 / 255.0)) * (255.0 / 219.0), 0.0, 1.0)
                        : rawYuv.x;
                    float ly0 = texture2D(uYTex, clamp(sampleCoord + vec2(locStep.x, locStep.y), locMin, locMax)).r;
                    float ly1 = texture2D(uYTex, clamp(sampleCoord + vec2(-locStep.x, locStep.y), locMin, locMax)).r;
                    float ly2 = texture2D(uYTex, clamp(sampleCoord + vec2(locStep.x, -locStep.y), locMin, locMax)).r;
                    float ly3 = texture2D(uYTex, clamp(sampleCoord + vec2(-locStep.x, -locStep.y), locMin, locMax)).r;
                    float lyAvgRaw = (lyC * 1.4 + ly0 + ly1 + ly2 + ly3) / 5.4;
                    sharedLocalLuma = (uColorRangeLimited == 1)
                        ? clamp((lyAvgRaw - (16.0 / 255.0)) * (255.0 / 219.0), 0.0, 1.0)
                        : lyAvgRaw;
                }
                if (uEditEnabled > 0.5) {
                    workRgb = applyVideoEdit(workRgb, sharedLocalLuma);
                }
                if (needAutoLocal) {
                    workRgb = applyAdaptiveLocalShadowRecovery(workRgb, sharedLocalLuma);
                }
                if (uPdrStrength > 0.004) {
                    float pdrScale = max(min(uFrameSize.x, uFrameSize.y) / 1080.0, 0.5);
                    vec2 pdrTexel = vec2(1.0) / max(uFrameSize, vec2(1.0));
                    vec2 pdrFine = pdrTexel * (2.0 * pdrScale);
                    vec2 pdrBroad = pdrTexel * (24.0 * pdrScale);
                    vec2 pdrMin = vec2(0.001);
                    vec2 pdrMax = vec2(0.999);
                    float pf0 = texture2D(uYTex, clamp(sampleCoord + vec2(pdrFine.x, 0.0), pdrMin, pdrMax)).r;
                    float pf1 = texture2D(uYTex, clamp(sampleCoord - vec2(pdrFine.x, 0.0), pdrMin, pdrMax)).r;
                    float pf2 = texture2D(uYTex, clamp(sampleCoord + vec2(0.0, pdrFine.y), pdrMin, pdrMax)).r;
                    float pf3 = texture2D(uYTex, clamp(sampleCoord - vec2(0.0, pdrFine.y), pdrMin, pdrMax)).r;
                    float pb0 = texture2D(uYTex, clamp(sampleCoord + vec2(pdrBroad.x, pdrBroad.y), pdrMin, pdrMax)).r;
                    float pb1 = texture2D(uYTex, clamp(sampleCoord + vec2(-pdrBroad.x, pdrBroad.y), pdrMin, pdrMax)).r;
                    float pb2 = texture2D(uYTex, clamp(sampleCoord + vec2(pdrBroad.x, -pdrBroad.y), pdrMin, pdrMax)).r;
                    float pb3 = texture2D(uYTex, clamp(sampleCoord + vec2(-pdrBroad.x, -pdrBroad.y), pdrMin, pdrMax)).r;
                    if (uColorRangeLimited == 1) {
                        pf0 = clamp((pf0 - (16.0 / 255.0)) * (255.0 / 219.0), 0.0, 1.0);
                        pf1 = clamp((pf1 - (16.0 / 255.0)) * (255.0 / 219.0), 0.0, 1.0);
                        pf2 = clamp((pf2 - (16.0 / 255.0)) * (255.0 / 219.0), 0.0, 1.0);
                        pf3 = clamp((pf3 - (16.0 / 255.0)) * (255.0 / 219.0), 0.0, 1.0);
                        pb0 = clamp((pb0 - (16.0 / 255.0)) * (255.0 / 219.0), 0.0, 1.0);
                        pb1 = clamp((pb1 - (16.0 / 255.0)) * (255.0 / 219.0), 0.0, 1.0);
                        pb2 = clamp((pb2 - (16.0 / 255.0)) * (255.0 / 219.0), 0.0, 1.0);
                        pb3 = clamp((pb3 - (16.0 / 255.0)) * (255.0 / 219.0), 0.0, 1.0);
                    }
                    workRgb = applyPerceptualDepth(workRgb, pdrPreRgb, pf0, pf1, pf2, pf3, pb0, pb1, pb2, pb3);
                }
                if (abs(uTransitionGain - 1.0) > 0.002 || length(uTransitionRgbGain - vec3(1.0)) > 0.004) {
                    workRgb = applyLinearRgbGainCs(workRgb, uTransitionRgbGain, uTransitionGain);
                }

                vec3 logRgb = applyLogCurve(workRgb, uLogMode, uUseBt2020);
                vec3 finalRgb = logRgb;
                if (uLutEnabled > 0.5) {
                    vec3 lutRgb = sampleLut3DFast(uLutTex, logRgb);
                    finalRgb = mix(logRgb, lutRgb, clamp(uLutIntensity, 0.0, 1.0));
                }
                gl_FragColor = vec4(clamp(finalRgb, 0.0, 1.0), 1.0);
            }
        """

        private const val BLIT_VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            uniform int uRotationDegrees;
            uniform float uMirrorX;
            uniform float uMirrorY;
            uniform vec2 uCropScale;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                // Crop the unrotated encoder FBO to the actual preview aspect before
                // applying the sensor-to-display rotation. This prevents portrait
                // preview stretching when the two-pass image path is active.
                vec2 outputUv = (vec2(aTexCoord.x, 1.0 - aTexCoord.y) - vec2(0.5)) * uCropScale + vec2(0.5);
                float ux = (uMirrorX > 0.5) ? (1.0 - outputUv.x) : outputUv.x;
                // For quarter-turn MP4 metadata, display-horizontal selfie mirroring
                // maps to the encoder's vertical source axis.
                float uy = (uMirrorY > 0.5) ? (1.0 - outputUv.y) : outputUv.y;
                vec2 uv;
                if (uRotationDegrees == 90) {
                    uv = vec2(uy, ux);
                } else if (uRotationDegrees == 180) {
                    uv = vec2(1.0 - ux, uy);
                } else if (uRotationDegrees == 270) {
                    uv = vec2(1.0 - uy, 1.0 - ux);
                } else {
                    uv = vec2(ux, 1.0 - uy);
                }
                vTexCoord = uv;
            }
        """

        private const val BOKEH_PYRAMID_VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = aTexCoord;
            }
        """

        // Pass 1.5a: 4-tap anti-aliased linear-light premultiplied background preparation.
        // Box-averages the full-res source before any blur runs to eliminate aliasing stripes,
        // strictly excludes foreground pixels (tighter at lower strength for ultra-clean edges),
        // and preserves dark indoor shadow precision in 8-bit RGBA8.
        private const val BOKEH_PREP_FRAGMENT_SHADER = """
            precision highp float;
            uniform sampler2D uSceneTex;
            uniform sampler2D uMaskTex;
            uniform int uMaskRotationDeg;
            uniform float uMaskMirrorX;
            uniform float uBokehStyle;
            uniform float uPrepStrength;
            uniform vec2 uSrcTexelSize;
            uniform vec2 uEisOffset;
            uniform float uEisZoomInv;
            uniform vec2 uEisRot;
            uniform vec2 uFrameSize;
            varying vec2 vTexCoord;
        """ + GLSL_EIS_ROW_MESH_FUNCTION + ColorScience.GLSL_COLOR_SCIENCE_FUNCTIONS + """

            vec2 fboUvToMaskUv(vec2 fboUv, int rotDeg, float mirrorX) {
                vec2 sensorTopDown = vec2(fboUv.x, 1.0 - fboUv.y);
                vec2 eisUv = applyEisRowMesh(sensorTopDown);
                float sx = eisUv.x;
                float sy = eisUv.y;
                vec2 u;
                if (rotDeg == 90) {
                    u = vec2(1.0 - sy, sx);
                } else if (rotDeg == 180) {
                    u = vec2(1.0 - sx, 1.0 - sy);
                } else if (rotDeg == 270) {
                    u = vec2(sy, 1.0 - sx);
                } else {
                    u = vec2(sx, sy);
                }
                if (mirrorX > 0.5) {
                    u.x = 1.0 - u.x;
                }
                return clamp(u, vec2(0.001), vec2(0.999));
            }

            void main() {
                vec2 maskUv = fboUvToMaskUv(vTexCoord, uMaskRotationDeg, uMaskMirrorX);
                float fg = texture2D(uMaskTex, maskUv).r;
                float bg = clamp(1.0 - fg, 0.0, 1.0);
                // Strictly exclude foreground radiance; slightly tighter margin at low strength keeps hair/ears spotless.
                float exclLo = mix(0.14, 0.08, uPrepStrength);
                float exclHi = mix(0.46, 0.56, uPrepStrength);
                float bgExcl = smoothstep(exclLo, exclHi, bg);
                float bgWeight = bgExcl * bgExcl;
                if (bgWeight <= 0.0005) {
                    gl_FragColor = vec4(0.0, 0.0, 0.0, 0.0);
                    return;
                }
                // 4-tap anti-aliased downsample removes high-frequency aliasing BEFORE separable & disc blur.
                vec2 d = uSrcTexelSize * 0.5;
                vec3 s0 = clamp(texture2D(uSceneTex, clamp(vTexCoord + vec2(-d.x, -d.y), vec2(0.001), vec2(0.999))).rgb, 0.0, 1.0);
                vec3 s1 = clamp(texture2D(uSceneTex, clamp(vTexCoord + vec2( d.x, -d.y), vec2(0.001), vec2(0.999))).rgb, 0.0, 1.0);
                vec3 s2 = clamp(texture2D(uSceneTex, clamp(vTexCoord + vec2(-d.x,  d.y), vec2(0.001), vec2(0.999))).rgb, 0.0, 1.0);
                vec3 s3 = clamp(texture2D(uSceneTex, clamp(vTexCoord + vec2( d.x,  d.y), vec2(0.001), vec2(0.999))).rgb, 0.0, 1.0);
                // Average in exact Rec.709 linear light for hue-accurate bokeh highlights and shadows.
                vec3 lin = (
                    csRec709ToLinear(s0) +
                    csRec709ToLinear(s1) +
                    csRec709ToLinear(s2) +
                    csRec709ToLinear(s3)
                ) * 0.25;
                float lum = dot(lin, vec3(0.2126, 0.7152, 0.0722));
                float specGain = mix(0.22, 0.62, uBokehStyle);
                float specT = smoothstep(mix(0.48, 0.34, uBokehStyle), 0.96, lum);
                float specBoost = 1.0 + specT * specGain;
                // Gentle divisor preserves shadow precision in 8-bit RGBA8 (no wall/floor banding).
                float wNorm = (bgWeight * specBoost) / (1.0 + specGain);
                gl_FragColor = vec4(lin * wNorm, wNorm);
            }
        """

        // Pass 1.5b/c: Continuous 9-tap-effective separable premultiplied Gaussian blur
        // using 5 hardware bilinear taps. With uBlurStep <= 1.50 px, every sample overlaps
        // continuously — mathematically eliminating stipple dots, double images, and ghost edges!
        private const val BOKEH_SEP_BLUR_FRAGMENT_SHADER = """
            precision highp float;
            uniform sampler2D uTex;
            uniform vec2 uBlurStep;
            varying vec2 vTexCoord;

            void main() {
                vec4 sum = texture2D(uTex, vTexCoord) * 0.227027;
                vec2 o1 = uBlurStep * 1.384615;
                vec2 o2 = uBlurStep * 3.230769;
                sum += texture2D(uTex, clamp(vTexCoord + o1, vec2(0.001), vec2(0.999))) * 0.316216;
                sum += texture2D(uTex, clamp(vTexCoord - o1, vec2(0.001), vec2(0.999))) * 0.316216;
                sum += texture2D(uTex, clamp(vTexCoord + o2, vec2(0.001), vec2(0.999))) * 0.070270;
                sum += texture2D(uTex, clamp(vTexCoord - o2, vec2(0.001), vec2(0.999))) * 0.070270;
                gl_FragColor = sum;
            }
        """

        // Pass 1.5d: Nyquist-matched circular optical bokeh resolve.
        // Blends pre-filtered near-field (uSceneTex) & creamy half-res far-field (uFarBokehTex)
        // by smooth scene depth, then applies a compact oversampled Vogel disc for DSLR orbs
        // with ZERO stipple dots, ZERO ghost outlines, and ZERO geometric warping.
        private const val BOKEH_DISC_FRAGMENT_SHADER = """
            precision highp float;
            uniform sampler2D uSceneTex;
            uniform sampler2D uFarBokehTex;
            uniform sampler2D uMaskTex;
            uniform vec2 uTexelSize;
            uniform int uMaskRotationDeg;
            uniform float uMaskMirrorX;
            uniform float uBokehLevel;
            uniform float uBokehStyle;
            uniform float uUseFarField;
            uniform vec2 uEisOffset;
            uniform float uEisZoomInv;
            uniform vec2 uEisRot;
            uniform vec2 uFrameSize;
            varying vec2 vTexCoord;
        """ + GLSL_EIS_ROW_MESH_FUNCTION + ColorScience.GLSL_COLOR_SCIENCE_FUNCTIONS + """

            vec2 fboUvToMaskUv(vec2 fboUv, int rotDeg, float mirrorX) {
                vec2 sensorTopDown = vec2(fboUv.x, 1.0 - fboUv.y);
                vec2 eisUv = applyEisRowMesh(sensorTopDown);
                float sx = eisUv.x;
                float sy = eisUv.y;
                vec2 u;
                if (rotDeg == 90) {
                    u = vec2(1.0 - sy, sx);
                } else if (rotDeg == 180) {
                    u = vec2(1.0 - sx, 1.0 - sy);
                } else if (rotDeg == 270) {
                    u = vec2(sy, 1.0 - sx);
                } else {
                    u = vec2(sx, sy);
                }
                if (mirrorX > 0.5) {
                    u.x = 1.0 - u.x;
                }
                return clamp(u, vec2(0.001), vec2(0.999));
            }

            vec4 samplePremulBokeh(vec2 uv, float farMix) {
                vec2 cUv = clamp(uv, vec2(0.001), vec2(0.999));
                vec4 nearS = texture2D(uSceneTex, cUv);
                if (uUseFarField < 0.5 || farMix <= 0.01) {
                    return nearS;
                }
                vec4 farS = texture2D(uFarBokehTex, cUv);
                return mix(nearS, farS, farMix);
            }

            void main() {
                vec2 maskUv = fboUvToMaskUv(vTexCoord, uMaskRotationDeg, uMaskMirrorX);
                vec4 mCenter = texture2D(uMaskTex, maskUv);
                float cFg = mCenter.r;
                if (cFg > 0.985) {
                    gl_FragColor = vec4(0.0, 0.0, 0.0, 0.0);
                    return;
                }
                float cDepth = mCenter.a;

                // Continuous, gentle depth progression (no abrupt radius cliff near objects!).
                float depthCoc = smoothstep(0.06, 0.90, cDepth);
                float farMix = uUseFarField * smoothstep(0.10, 0.85, depthCoc) * smoothstep(0.30, 0.82, uBokehLevel);
                float styleScale = mix(0.85, 1.15, uBokehStyle);
                // Strictly oversampled radius relative to the pre-blurred input -> zero discrete ghost taps!
                float maxRadiusPx = (0.8 + uBokehLevel * 6.8) * styleScale;
                float radiusPx = maxRadiusPx * mix(0.35, 1.0, depthCoc);
                vec2 rUv = uTexelSize * radiusPx;

                vec4 centerSample = samplePremulBokeh(vTexCoord, farMix);
                vec3 accumRgb = centerSample.rgb * 1.15;
                float accumA = centerSample.a * 1.15;

                // Compact 16-tap Vogel disc layered strictly over the pre-filtered field for creamy circular bokeh.
                float rimBias = mix(-0.10, 0.14, uBokehStyle);
                vec4 s;
                float dw;

                s = samplePremulBokeh(vTexCoord + vec2( 0.1768,  0.0000) * rUv, farMix);
                dw = clamp(1.0 + rimBias * 0.031, 0.72, 1.22); accumRgb += s.rgb * dw; accumA += s.a * dw;
                s = samplePremulBokeh(vTexCoord + vec2(-0.2259,  0.2070) * rUv, farMix);
                dw = clamp(1.0 + rimBias * 0.094, 0.72, 1.22); accumRgb += s.rgb * dw; accumA += s.a * dw;
                s = samplePremulBokeh(vTexCoord + vec2( 0.0346, -0.3937) * rUv, farMix);
                dw = clamp(1.0 + rimBias * 0.156, 0.72, 1.22); accumRgb += s.rgb * dw; accumA += s.a * dw;
                s = samplePremulBokeh(vTexCoord + vec2( 0.2981,  0.3596) * rUv, farMix);
                dw = clamp(1.0 + rimBias * 0.219, 0.72, 1.22); accumRgb += s.rgb * dw; accumA += s.a * dw;

                s = samplePremulBokeh(vTexCoord + vec2(-0.5227, -0.0819) * rUv, farMix);
                dw = clamp(1.0 + rimBias * 0.281, 0.72, 1.22); accumRgb += s.rgb * dw; accumA += s.a * dw;
                s = samplePremulBokeh(vTexCoord + vec2( 0.4293, -0.3970) * rUv, farMix);
                dw = clamp(1.0 + rimBias * 0.344, 0.72, 1.22); accumRgb += s.rgb * dw; accumA += s.a * dw;
                s = samplePremulBokeh(vTexCoord + vec2(-0.0742,  0.6331) * rUv, farMix);
                dw = clamp(1.0 + rimBias * 0.406, 0.72, 1.22); accumRgb += s.rgb * dw; accumA += s.a * dw;
                s = samplePremulBokeh(vTexCoord + vec2(-0.4712, -0.4922) * rUv, farMix);
                dw = clamp(1.0 + rimBias * 0.469, 0.72, 1.22); accumRgb += s.rgb * dw; accumA += s.a * dw;

                s = samplePremulBokeh(vTexCoord + vec2( 0.7224,  0.0875) * rUv, farMix);
                dw = clamp(1.0 + rimBias * 0.531, 0.72, 1.22); accumRgb += s.rgb * dw; accumA += s.a * dw;
                s = samplePremulBokeh(vTexCoord + vec2(-0.5435,  0.5469) * rUv, farMix);
                dw = clamp(1.0 + rimBias * 0.594, 0.72, 1.22); accumRgb += s.rgb * dw; accumA += s.a * dw;
                s = samplePremulBokeh(vTexCoord + vec2( 0.0752, -0.8087) * rUv, farMix);
                dw = clamp(1.0 + rimBias * 0.656, 0.72, 1.22); accumRgb += s.rgb * dw; accumA += s.a * dw;
                s = samplePremulBokeh(vTexCoord + vec2( 0.5060,  0.6844) * rUv, farMix);
                dw = clamp(1.0 + rimBias * 0.719, 0.72, 1.22); accumRgb += s.rgb * dw; accumA += s.a * dw;

                s = samplePremulBokeh(vTexCoord + vec2(-0.8404, -0.2738) * rUv, farMix);
                dw = clamp(1.0 + rimBias * 0.781, 0.72, 1.22); accumRgb += s.rgb * dw; accumA += s.a * dw;
                s = samplePremulBokeh(vTexCoord + vec2( 0.7429, -0.5567) * rUv, farMix);
                dw = clamp(1.0 + rimBias * 0.844, 0.72, 1.22); accumRgb += s.rgb * dw; accumA += s.a * dw;
                s = samplePremulBokeh(vTexCoord + vec2(-0.2699,  0.9163) * rUv, farMix);
                dw = clamp(1.0 + rimBias * 0.906, 0.72, 1.22); accumRgb += s.rgb * dw; accumA += s.a * dw;
                s = samplePremulBokeh(vTexCoord + vec2(-0.3712, -0.9039) * rUv, farMix);
                dw = clamp(1.0 + rimBias * 0.969, 0.72, 1.22); accumRgb += s.rgb * dw; accumA += s.a * dw;

                // Tight valid-coverage ramp prevents sharp unblurred background pixels from leaking back as double outlines.
                float validCov = smoothstep(0.0001, 0.004, accumA);
                if (accumA > 0.0001) {
                    vec3 linOut = clamp(accumRgb / accumA, 0.0, 1.0);
                    vec3 srgbOut = csLinearToRec709(linOut);
                    gl_FragColor = vec4(srgbOut, validCov);
                } else {
                    gl_FragColor = vec4(0.0, 0.0, 0.0, 0.0);
                }
            }
        """

        private const val BLIT_LOG_LUT_FRAGMENT_SHADER = """
            precision highp float;
            uniform sampler2D uTex;
            uniform sampler2D uBokehTex;
            uniform sampler2D uLutTex;
            uniform int uLogMode;
            uniform float uUseBt2020;
            uniform float uLutEnabled;
            uniform float uLutIntensity;
            uniform float uLutSize;
            uniform float uLutMaxIdx;
            uniform float uLutInvSize;
            uniform float uLutInvAtlasW;
            uniform float uBeautyLevel;
            uniform float uBokehLevel;
            uniform float uBokehStyle;
            uniform float uBokehReady;
            uniform sampler2D uMaskTex;
            uniform float uMaskValid;
            uniform float uMaskConfidence;
            uniform int uMaskRotationDeg;
            uniform float uMaskMirrorX;
            uniform vec2 uEisOffset;
            uniform float uEisZoomInv;
            uniform vec2 uEisRot;
            uniform vec2 uFrameSize;
            uniform vec2 uTexelSize;
            uniform float uTransitionGain;
            uniform vec3 uTransitionRgbGain;
            varying vec2 vTexCoord;
        """ + ColorScience.GLSL_COLOR_SCIENCE_FUNCTIONS + GlLutPreviewView.GLSL_LOG_AND_LUT_FUNCTIONS + GLSL_VIDEO_EDIT_FUNCTIONS + GLSL_EIS_ROW_MESH_FUNCTION + GLSL_ADAPTIVE_LOCAL_SHADOW_FUNCTIONS + PerceptualDepthEngine.GLSL_PERCEPTUAL_DEPTH_FUNCTIONS + """
            vec3 sampleLut3DFast(sampler2D lutTex, vec3 color) {
                vec3 c = clamp(color, 0.0, 1.0);
                float bScaled = c.b * uLutMaxIdx;
                float b0 = floor(bScaled);
                float b1 = min(b0 + 1.0, uLutMaxIdx);
                float bFrac = bScaled - b0;
                float rCoord = c.r * uLutMaxIdx + 0.5;
                float gCoord = (c.g * uLutMaxIdx + 0.5) * uLutInvSize;
                vec2 uv0 = vec2((b0 * uLutSize + rCoord) * uLutInvAtlasW, gCoord);
                vec2 uv1 = vec2((b1 * uLutSize + rCoord) * uLutInvAtlasW, gCoord);
                return mix(texture2D(lutTex, uv0).rgb, texture2D(lutTex, uv1).rgb, bFrac);
            }

            // Exact inverse of PortraitMaskMath.fillTensorFromPackedYuv coordinate mapping:
            // accounts for Pass 1 EIS offset/zoom, then maps raw FBO UV (bottom-left origin)
            // into upright AI mask UV (top-left origin).
            vec2 rawFboUvToMaskUv(vec2 fboUv, int rotDeg, float mirrorX) {
                vec2 sensorTopDown = vec2(fboUv.x, 1.0 - fboUv.y);
                vec2 eisUv = applyEisRowMesh(sensorTopDown);
                float sx = eisUv.x;
                float sy = eisUv.y;
                vec2 u;
                if (rotDeg == 90) {
                    u = vec2(1.0 - sy, sx);
                } else if (rotDeg == 180) {
                    u = vec2(1.0 - sx, 1.0 - sy);
                } else if (rotDeg == 270) {
                    u = vec2(sy, 1.0 - sx);
                } else {
                    u = vec2(sx, sy);
                }
                if (mirrorX > 0.5) {
                    u.x = 1.0 - u.x;
                }
                return clamp(u, vec2(0.001), vec2(0.999));
            }

            // Full-resolution 9-tap (center + 4 cardinal + 4 diagonal) joint-bilateral mask snap
            // onto true hair, ear, neck, and shoulder boundaries in uTex using fast exp2().
            // Eliminates coarse 256x256 edge halos & cutout contours in strict GLSL ES 1.00.
            float refineMaskJointBilateral(vec2 fboUv, vec3 centerRgb, float centerAlpha) {
                // Skip refinement deep inside solid foreground or clean far background.
                if (centerAlpha > 0.95 || centerAlpha < 0.05) {
                    return centerAlpha;
                }
                vec2 stepUv = uTexelSize * 2.0;
                vec2 diagUv = stepUv * 0.85;
                float wSum = 1.0;
                float aSum = centerAlpha;

                vec2 nUv;
                vec3 nRgb;
                vec3 diff;
                float w;
                float nAlpha;

                float cGain = mix(88.0, 70.0, uBokehLevel);
                float dGain = mix(76.0, 62.0, uBokehLevel);

                // Cardinal taps (adaptive color sensitivity: tighter at low strength for sharper hair/ear/shoulder contours)
                nUv = clamp(fboUv + vec2(stepUv.x, 0.0), vec2(0.001), vec2(0.999));
                nRgb = texture2D(uTex, nUv).rgb;
                diff = nRgb - centerRgb;
                w = exp2(-dot(diff, diff) * cGain);
                nAlpha = texture2D(uMaskTex, rawFboUvToMaskUv(nUv, uMaskRotationDeg, uMaskMirrorX)).r;
                aSum += nAlpha * w;
                wSum += w;

                nUv = clamp(fboUv + vec2(-stepUv.x, 0.0), vec2(0.001), vec2(0.999));
                nRgb = texture2D(uTex, nUv).rgb;
                diff = nRgb - centerRgb;
                w = exp2(-dot(diff, diff) * cGain);
                nAlpha = texture2D(uMaskTex, rawFboUvToMaskUv(nUv, uMaskRotationDeg, uMaskMirrorX)).r;
                aSum += nAlpha * w;
                wSum += w;

                nUv = clamp(fboUv + vec2(0.0, stepUv.y), vec2(0.001), vec2(0.999));
                nRgb = texture2D(uTex, nUv).rgb;
                diff = nRgb - centerRgb;
                w = exp2(-dot(diff, diff) * cGain);
                nAlpha = texture2D(uMaskTex, rawFboUvToMaskUv(nUv, uMaskRotationDeg, uMaskMirrorX)).r;
                aSum += nAlpha * w;
                wSum += w;

                nUv = clamp(fboUv + vec2(0.0, -stepUv.y), vec2(0.001), vec2(0.999));
                nRgb = texture2D(uTex, nUv).rgb;
                diff = nRgb - centerRgb;
                w = exp2(-dot(diff, diff) * cGain);
                nAlpha = texture2D(uMaskTex, rawFboUvToMaskUv(nUv, uMaskRotationDeg, uMaskMirrorX)).r;
                aSum += nAlpha * w;
                wSum += w;

                // Diagonal taps (smooth anti-aliased edge continuity along angled shoulders/hairline)
                nUv = clamp(fboUv + vec2(diagUv.x, diagUv.y), vec2(0.001), vec2(0.999));
                nRgb = texture2D(uTex, nUv).rgb;
                diff = nRgb - centerRgb;
                w = exp2(-dot(diff, diff) * dGain) * 0.75;
                nAlpha = texture2D(uMaskTex, rawFboUvToMaskUv(nUv, uMaskRotationDeg, uMaskMirrorX)).r;
                aSum += nAlpha * w;
                wSum += w;

                nUv = clamp(fboUv + vec2(-diagUv.x, diagUv.y), vec2(0.001), vec2(0.999));
                nRgb = texture2D(uTex, nUv).rgb;
                diff = nRgb - centerRgb;
                w = exp2(-dot(diff, diff) * dGain) * 0.75;
                nAlpha = texture2D(uMaskTex, rawFboUvToMaskUv(nUv, uMaskRotationDeg, uMaskMirrorX)).r;
                aSum += nAlpha * w;
                wSum += w;

                nUv = clamp(fboUv + vec2(diagUv.x, -diagUv.y), vec2(0.001), vec2(0.999));
                nRgb = texture2D(uTex, nUv).rgb;
                diff = nRgb - centerRgb;
                w = exp2(-dot(diff, diff) * dGain) * 0.75;
                nAlpha = texture2D(uMaskTex, rawFboUvToMaskUv(nUv, uMaskRotationDeg, uMaskMirrorX)).r;
                aSum += nAlpha * w;
                wSum += w;

                nUv = clamp(fboUv + vec2(-diagUv.x, -diagUv.y), vec2(0.001), vec2(0.999));
                nRgb = texture2D(uTex, nUv).rgb;
                diff = nRgb - centerRgb;
                w = exp2(-dot(diff, diff) * dGain) * 0.75;
                nAlpha = texture2D(uMaskTex, rawFboUvToMaskUv(nUv, uMaskRotationDeg, uMaskMirrorX)).r;
                aSum += nAlpha * w;
                wSum += w;

                return clamp(aSum / wSum, 0.0, 1.0);
            }

            void main() {
                vec3 cleanRgb = texture2D(uTex, vTexCoord).rgb;
                vec3 workRgb = cleanRgb;

                float rawFgAlpha = 1.0;
                bool hasBokehActive = (uBokehLevel > 0.05 && uMaskValid > 0.5 && uBokehReady > 0.5 && uMaskConfidence > 0.001);
                if (hasBokehActive) {
                    vec2 centerMaskUv = rawFboUvToMaskUv(vTexCoord, uMaskRotationDeg, uMaskMirrorX);
                    rawFgAlpha = texture2D(uMaskTex, centerMaskUv).r;
                }

                // Portrait Video Face Beauty (edge-preserving YCbCr skin smoothing, foreground-gated when mask active)
                if (uBeautyLevel > 0.01 && (!hasBokehActive || rawFgAlpha > 0.20)) {
                    float skinW = skinMaskYCbCr(cleanRgb);
                    if (skinW > 0.02) {
                        vec2 r = uTexelSize * (2.5 + uBeautyLevel * 3.0);
                        vec3 n1 = texture2D(uTex, vTexCoord + vec2(r.x, 0.0)).rgb;
                        vec3 n2 = texture2D(uTex, vTexCoord - vec2(r.x, 0.0)).rgb;
                        vec3 n3 = texture2D(uTex, vTexCoord + vec2(0.0, r.y)).rgb;
                        vec3 n4 = texture2D(uTex, vTexCoord - vec2(0.0, r.y)).rgb;
                        float cL = dot(cleanRgb, vec3(0.299, 0.587, 0.114));
                        float edge = abs(dot(n1 - n2, vec3(0.299, 0.587, 0.114))) +
                                     abs(dot(n3 - n4, vec3(0.299, 0.587, 0.114)));
                        float detailKeep = 1.0 - smoothstep(0.05, 0.19, edge);
                        float sig = 0.055 + uBeautyLevel * 0.06;
                        float negInvDen = -0.5 / (sig * sig);
                        float d1 = dot(n1, vec3(0.299, 0.587, 0.114)) - cL;
                        float d2 = dot(n2, vec3(0.299, 0.587, 0.114)) - cL;
                        float d3 = dot(n3, vec3(0.299, 0.587, 0.114)) - cL;
                        float d4 = dot(n4, vec3(0.299, 0.587, 0.114)) - cL;
                        float w1 = exp(d1 * d1 * negInvDen);
                        float w2 = exp(d2 * d2 * negInvDen);
                        float w3 = exp(d3 * d3 * negInvDen);
                        float w4 = exp(d4 * d4 * negInvDen);
                        vec3 sm = (cleanRgb + n1 * w1 + n2 * w2 + n3 * w3 + n4 * w4) / (1.0 + w1 + w2 + w3 + w4);
                        float fgGate = hasBokehActive ? smoothstep(0.20, 0.70, rawFgAlpha) : 1.0;
                        workRgb = mix(cleanRgb, sm, clamp(skinW * detailKeep * fgGate * uBeautyLevel * 0.65, 0.0, 0.68));
                    }
                }

                // TRUE ZERO-FOG Optical Portrait Video Bokeh Composite:
                // - uBokehLevel controls physical disc Circle-of-Confusion radius, pre-blur
                //   cascade depth, and edge feathering — NOT a foggy translucent cross-fade!
                // - Subject core stays 100.0% razor-sharp original texture.
                // - Background renders smooth, continuous, alias-free optical bokeh.
                if (hasBokehActive) {
                    float refinedFg = refineMaskJointBilateral(vTexCoord, cleanRgb, rawFgAlpha);
                    float edgeLo = mix(0.16, 0.10, uBokehLevel);
                    float edgeHi = mix(0.84, 0.89, uBokehLevel);
                    float bgMask = 1.0 - smoothstep(edgeLo, edgeHi, refinedFg);
                    if (bgMask > 0.005) {
                        vec4 bokehSample = texture2D(uBokehTex, vTexCoord);
                        float onset = smoothstep(0.05, 0.22, uBokehLevel);
                        float finalBgBlend = clamp(bgMask * bokehSample.a * onset * uMaskConfidence, 0.0, 1.0);
                        workRgb = mix(workRgb, bokehSample.rgb, finalBgBlend);
                    }
                }

                vec3 pdrPreRgbB = workRgb;
                vec2 uvMinBAdapt = vec2(0.001);
                vec2 uvMaxBAdapt = vec2(0.999);
                vec3 lumaWBAdapt = vec3(0.2126, 0.7152, 0.0722);
                bool adaptiveDetailAppliedB = false;
                if (uEditEnabled > 0.5) {
                    vec2 uvMinB = uvMinBAdapt;
                    vec2 uvMaxB = uvMaxBAdapt;
                    vec3 lumaWB = lumaWBAdapt;

                    // Stage 1: Edge-preserving joint-bilateral Noise Reduction (luma + chroma)
                    if (uEditNoiseReduction > 0.005) {
                        float nr = clamp(uEditNoiseReduction, 0.0, 1.0);
                        float nrSigmaGuardB = 1.0 - clamp(uAdaptNrTextureGuard, 0.0, 0.85) * 0.22;
                        vec2 nrStep = uTexelSize * (1.0 + nr * 1.25);
                        vec2 nrDiag = nrStep * 0.92;
                        float sigL = (0.015 + nr * 0.115) * nrSigmaGuardB;
                        float sigC = 0.018 + nr * 0.075;
                        float negInv2L = (-0.5 * 1.44269504) / max(sigL * sigL, 0.00001);
                        float negInv2C = (-0.5 * 1.44269504) / max(sigC * sigC, 0.00001);
                        float lumaStrength = clamp(nr * 0.96, 0.0, 0.96);
                        float chromaStrength = clamp(nr * 0.88, 0.0, 0.88);

                        float cL = dot(workRgb, lumaWB);
                        vec3 cCh = workRgb - vec3(cL);

                        vec3 c0 = texture2D(uTex, clamp(vTexCoord + vec2(nrStep.x, 0.0), uvMinB, uvMaxB)).rgb;
                        vec3 c1 = texture2D(uTex, clamp(vTexCoord - vec2(nrStep.x, 0.0), uvMinB, uvMaxB)).rgb;
                        vec3 c2 = texture2D(uTex, clamp(vTexCoord + vec2(0.0, nrStep.y), uvMinB, uvMaxB)).rgb;
                        vec3 c3 = texture2D(uTex, clamp(vTexCoord - vec2(0.0, nrStep.y), uvMinB, uvMaxB)).rgb;
                        vec3 c4 = texture2D(uTex, clamp(vTexCoord + vec2(nrDiag.x, nrDiag.y), uvMinB, uvMaxB)).rgb;
                        vec3 c5 = texture2D(uTex, clamp(vTexCoord + vec2(-nrDiag.x, nrDiag.y), uvMinB, uvMaxB)).rgb;
                        vec3 c6 = texture2D(uTex, clamp(vTexCoord + vec2(nrDiag.x, -nrDiag.y), uvMinB, uvMaxB)).rgb;
                        vec3 c7 = texture2D(uTex, clamp(vTexCoord + vec2(-nrDiag.x, -nrDiag.y), uvMinB, uvMaxB)).rgb;

                        float l0 = dot(c0, lumaWB); float dl0 = l0 - cL; float lw0 = exp2(dl0 * dl0 * negInv2L);
                        float l1 = dot(c1, lumaWB); float dl1 = l1 - cL; float lw1 = exp2(dl1 * dl1 * negInv2L);
                        float l2 = dot(c2, lumaWB); float dl2 = l2 - cL; float lw2 = exp2(dl2 * dl2 * negInv2L);
                        float l3 = dot(c3, lumaWB); float dl3 = l3 - cL; float lw3 = exp2(dl3 * dl3 * negInv2L);
                        float l4 = dot(c4, lumaWB); float dl4 = l4 - cL; float lw4 = 0.72 * exp2(dl4 * dl4 * negInv2L);
                        float l5 = dot(c5, lumaWB); float dl5 = l5 - cL; float lw5 = 0.72 * exp2(dl5 * dl5 * negInv2L);
                        float l6 = dot(c6, lumaWB); float dl6 = l6 - cL; float lw6 = 0.72 * exp2(dl6 * dl6 * negInv2L);
                        float l7 = dot(c7, lumaWB); float dl7 = l7 - cL; float lw7 = 0.72 * exp2(dl7 * dl7 * negInv2L);

                        float denL = mix(
                            cL,
                            (cL + l0 * lw0 + l1 * lw1 + l2 * lw2 + l3 * lw3 + l4 * lw4 + l5 * lw5 + l6 * lw6 + l7 * lw7) /
                                (1.0 + lw0 + lw1 + lw2 + lw3 + lw4 + lw5 + lw6 + lw7),
                            lumaStrength
                        );

                        vec3 dch0 = (c0 - vec3(l0)) - cCh; float cw0 = lw0 * exp2(dot(dch0, dch0) * negInv2C);
                        vec3 dch1 = (c1 - vec3(l1)) - cCh; float cw1 = lw1 * exp2(dot(dch1, dch1) * negInv2C);
                        vec3 dch2 = (c2 - vec3(l2)) - cCh; float cw2 = lw2 * exp2(dot(dch2, dch2) * negInv2C);
                        vec3 dch3 = (c3 - vec3(l3)) - cCh; float cw3 = lw3 * exp2(dot(dch3, dch3) * negInv2C);
                        vec3 dch4 = (c4 - vec3(l4)) - cCh; float cw4 = lw4 * exp2(dot(dch4, dch4) * negInv2C);
                        vec3 dch5 = (c5 - vec3(l5)) - cCh; float cw5 = lw5 * exp2(dot(dch5, dch5) * negInv2C);
                        vec3 dch6 = (c6 - vec3(l6)) - cCh; float cw6 = lw6 * exp2(dot(dch6, dch6) * negInv2C);
                        vec3 dch7 = (c7 - vec3(l7)) - cCh; float cw7 = lw7 * exp2(dot(dch7, dch7) * negInv2C);

                        vec3 chAvg = (cCh + (c0 - vec3(l0)) * cw0 + (c1 - vec3(l1)) * cw1 +
                            (c2 - vec3(l2)) * cw2 + (c3 - vec3(l3)) * cw3 +
                            (c4 - vec3(l4)) * cw4 + (c5 - vec3(l5)) * cw5 +
                            (c6 - vec3(l6)) * cw6 + (c7 - vec3(l7)) * cw7) /
                            (1.0 + cw0 + cw1 + cw2 + cw3 + cw4 + cw5 + cw6 + cw7);
                        vec3 denCh = mix(cCh, chAvg, chromaStrength);
                        workRgb = clamp(vec3(denL) + denCh, 0.0, 1.0);
                    }

                    // Stage 2: Zoom- & resolution-aware anti-halo adaptive Sharpness (luma only)
                    if (uEditSharpness > 0.005) {
                        vec2 shCard = uTexelSize * max(uAdaptCardRadius, 0.5);
                        vec2 shDiag = uTexelSize * max(uAdaptDiagRadius, 0.7);
                        float cL = dot(workRgb, lumaWB);
                        float nL = dot(texture2D(uTex, clamp(vTexCoord + vec2(0.0, shCard.y), uvMinB, uvMaxB)).rgb, lumaWB);
                        float sL = dot(texture2D(uTex, clamp(vTexCoord - vec2(0.0, shCard.y), uvMinB, uvMaxB)).rgb, lumaWB);
                        float eL = dot(texture2D(uTex, clamp(vTexCoord + vec2(shCard.x, 0.0), uvMinB, uvMaxB)).rgb, lumaWB);
                        float wL = dot(texture2D(uTex, clamp(vTexCoord - vec2(shCard.x, 0.0), uvMinB, uvMaxB)).rgb, lumaWB);
                        float neL = dot(texture2D(uTex, clamp(vTexCoord + vec2(shDiag.x, shDiag.y), uvMinB, uvMaxB)).rgb, lumaWB);
                        float nwL = dot(texture2D(uTex, clamp(vTexCoord + vec2(-shDiag.x, shDiag.y), uvMinB, uvMaxB)).rgb, lumaWB);
                        float seL = dot(texture2D(uTex, clamp(vTexCoord + vec2(shDiag.x, -shDiag.y), uvMinB, uvMaxB)).rgb, lumaWB);
                        float swL = dot(texture2D(uTex, clamp(vTexCoord + vec2(-shDiag.x, -shDiag.y), uvMinB, uvMaxB)).rgb, lumaWB);
                        float avgL = ((nL + sL + eL + wL) * 1.35 + (neL + nwL + seL + swL) * 0.65) * 0.125;
                        float minL = min(cL, min(min(min(nL, sL), min(eL, wL)), min(min(neL, nwL), min(seL, swL))));
                        float maxL = max(cL, max(max(max(nL, sL), max(eL, wL)), max(max(neL, nwL), max(seL, swL))));
                        float scaledSharpB = clamp(uEditSharpness * uAdaptEdgeScale, 0.0, 1.0);
                        float edgeOutB = resolveAntiHaloSharpen(
                            cL, avgL, minL, maxL,
                            scaledSharpB, uEditNoiseReduction, 1.0
                        );
                        float microOutB = resolveAdaptiveMicroDetail(
                            edgeOutB, avgL, minL, maxL,
                            uAdaptMicroGain, uAdaptCoring, uAdaptHaloLimit, 1.0
                        );
                        float tightHaloB = max(uAdaptHaloLimit + uEditSharpness * uAdaptSliderHaloExtra, 0.010);
                        float sharpL = clamp(clamp(microOutB, max(0.0, minL - tightHaloB), min(1.0, maxL + tightHaloB)), 0.0, 1.0);
                        workRgb = clamp(workRgb + vec3(sharpL - cL), 0.0, 1.0);
                        adaptiveDetailAppliedB = true;
                    }
                    float blitLocalLuma = -1.0;
                    if (uEditHighlights < -0.005) {
                        vec2 eStepB = uTexelSize * 12.0;
                        vec2 eMinB = vec2(0.001);
                        vec2 eMaxB = vec2(0.999);
                        float ecL = dot(pdrPreRgbB, lumaWB);
                        float e0 = dot(texture2D(uTex, clamp(vTexCoord + vec2(eStepB.x, eStepB.y), eMinB, eMaxB)).rgb, lumaWB);
                        float e1 = dot(texture2D(uTex, clamp(vTexCoord + vec2(-eStepB.x, eStepB.y), eMinB, eMaxB)).rgb, lumaWB);
                        float e2 = dot(texture2D(uTex, clamp(vTexCoord + vec2(eStepB.x, -eStepB.y), eMinB, eMaxB)).rgb, lumaWB);
                        float e3 = dot(texture2D(uTex, clamp(vTexCoord + vec2(-eStepB.x, -eStepB.y), eMinB, eMaxB)).rgb, lumaWB);
                        blitLocalLuma = (ecL * 1.4 + e0 + e1 + e2 + e3) / 5.4;
                    }
                    workRgb = applyVideoEdit(workRgb, blitLocalLuma);
                }
                if (!adaptiveDetailAppliedB && uAdaptMicroGain > 0.004) {
                    vec2 mcStepB = uTexelSize * max(uAdaptCardRadius, 0.5);
                    float cmL = dot(workRgb, lumaWBAdapt);
                    float nmL = dot(texture2D(uTex, clamp(vTexCoord + vec2(0.0, mcStepB.y), uvMinBAdapt, uvMaxBAdapt)).rgb, lumaWBAdapt);
                    float smL = dot(texture2D(uTex, clamp(vTexCoord - vec2(0.0, mcStepB.y), uvMinBAdapt, uvMaxBAdapt)).rgb, lumaWBAdapt);
                    float emL = dot(texture2D(uTex, clamp(vTexCoord + vec2(mcStepB.x, 0.0), uvMinBAdapt, uvMaxBAdapt)).rgb, lumaWBAdapt);
                    float wmL = dot(texture2D(uTex, clamp(vTexCoord - vec2(mcStepB.x, 0.0), uvMinBAdapt, uvMaxBAdapt)).rgb, lumaWBAdapt);
                    float avgmL = (nmL + smL + emL + wmL) * 0.25;
                    float minmL = min(cmL, min(min(nmL, smL), min(emL, wmL)));
                    float maxmL = max(cmL, max(max(nmL, smL), max(emL, wmL)));
                    float outmL = resolveAdaptiveMicroDetail(
                        cmL, avgmL, minmL, maxmL,
                        uAdaptMicroGain, uAdaptCoring, uAdaptHaloLimit, 1.0
                    );
                    workRgb = clamp(workRgb + vec3(outmL - cmL), 0.0, 1.0);
                }
                if (uAutoShadowRecovery > 0.004 || uAutoHighlightGuard > 0.004) {
                    vec2 locStepB = uTexelSize * 12.0;
                    vec2 locMinB = vec2(0.001);
                    vec2 locMaxB = vec2(0.999);
                    vec3 lW = vec3(0.2126, 0.7152, 0.0722);
                    float blC = dot(pdrPreRgbB, lW);
                    float bl0 = dot(texture2D(uTex, clamp(vTexCoord + vec2(locStepB.x, locStepB.y), locMinB, locMaxB)).rgb, lW);
                    float bl1 = dot(texture2D(uTex, clamp(vTexCoord + vec2(-locStepB.x, locStepB.y), locMinB, locMaxB)).rgb, lW);
                    float bl2 = dot(texture2D(uTex, clamp(vTexCoord + vec2(locStepB.x, -locStepB.y), locMinB, locMaxB)).rgb, lW);
                    float bl3 = dot(texture2D(uTex, clamp(vTexCoord + vec2(-locStepB.x, -locStepB.y), locMinB, locMaxB)).rgb, lW);
                    float blAvg = (blC * 1.4 + bl0 + bl1 + bl2 + bl3) / 5.4;
                    workRgb = applyAdaptiveLocalShadowRecovery(workRgb, blAvg);
                }
                if (uPdrStrength > 0.004) {
                    float pdrWB = 1.0 / max(uTexelSize.x, 0.00001);
                    float pdrHB = 1.0 / max(uTexelSize.y, 0.00001);
                    float pdrScaleB = max(min(pdrWB, pdrHB) / 1080.0, 0.5);
                    vec2 pdrFineB = uTexelSize * (2.0 * pdrScaleB);
                    vec2 pdrBroadB = uTexelSize * (24.0 * pdrScaleB);
                    vec2 pdrMinB = vec2(0.001);
                    vec2 pdrMaxB = vec2(0.999);
                    float pf0B = pdrLuma(texture2D(uTex, clamp(vTexCoord + vec2(pdrFineB.x, 0.0), pdrMinB, pdrMaxB)).rgb);
                    float pf1B = pdrLuma(texture2D(uTex, clamp(vTexCoord - vec2(pdrFineB.x, 0.0), pdrMinB, pdrMaxB)).rgb);
                    float pf2B = pdrLuma(texture2D(uTex, clamp(vTexCoord + vec2(0.0, pdrFineB.y), pdrMinB, pdrMaxB)).rgb);
                    float pf3B = pdrLuma(texture2D(uTex, clamp(vTexCoord - vec2(0.0, pdrFineB.y), pdrMinB, pdrMaxB)).rgb);
                    float pb0B = pdrLuma(texture2D(uTex, clamp(vTexCoord + vec2(pdrBroadB.x, pdrBroadB.y), pdrMinB, pdrMaxB)).rgb);
                    float pb1B = pdrLuma(texture2D(uTex, clamp(vTexCoord + vec2(-pdrBroadB.x, pdrBroadB.y), pdrMinB, pdrMaxB)).rgb);
                    float pb2B = pdrLuma(texture2D(uTex, clamp(vTexCoord + vec2(pdrBroadB.x, -pdrBroadB.y), pdrMinB, pdrMaxB)).rgb);
                    float pb3B = pdrLuma(texture2D(uTex, clamp(vTexCoord + vec2(-pdrBroadB.x, -pdrBroadB.y), pdrMinB, pdrMaxB)).rgb);
                    workRgb = applyPerceptualDepth(workRgb, pdrPreRgbB, pf0B, pf1B, pf2B, pf3B, pb0B, pb1B, pb2B, pb3B);
                }
                if (abs(uTransitionGain - 1.0) > 0.002 || length(uTransitionRgbGain - vec3(1.0)) > 0.004) {
                    workRgb = applyLinearRgbGainCs(workRgb, uTransitionRgbGain, uTransitionGain);
                }

                vec3 logRgb = applyLogCurve(workRgb, uLogMode, uUseBt2020);
                vec3 finalRgb = logRgb;
                if (uLutEnabled > 0.5) {
                    vec3 lutRgb = sampleLut3DFast(uLutTex, logRgb);
                    finalRgb = mix(logRgb, lutRgb, clamp(uLutIntensity, 0.0, 1.0));
                }
                gl_FragColor = vec4(clamp(finalRgb, 0.0, 1.0), 1.0);
            }
        """

        // Ultra-lightweight 1-tap copy shader for sharing a single heavy NR/Sharpness/PDR pass
        // identically across both 4K encoder and live preview surfaces without re-running filters.
        private const val FAST_COPY_FRAGMENT_SHADER = """
            precision mediump float;
            uniform sampler2D uTex;
            varying vec2 vTexCoord;
            void main() {
                gl_FragColor = texture2D(uTex, vTexCoord);
            }
        """
    }

    private fun createConfiguredVideoEncoder(
        bitrateBps: Int,
        prefer10BitHevc: Boolean,
        cameraChars: CameraCharacteristics?
    ): Pair<MediaCodec, Surface> {
        // Attempt genuine 10-bit HEVC + BT.2020 wide-gamut encoding when requested AND encoder supports size+fps
        if (prefer10BitHevc && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val caps = VideoColorCapabilityProbe.probe(cameraChars)
            if (caps.supports10BitHevcEncoder && caps.hevcEncoderName != null) {
                try {
                    val hevcCodec = MediaCodec.createByCodecName(caps.hevcEncoderName)
                    val hevcTypeCaps = runCatching {
                        hevcCodec.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC)
                    }.getOrNull()
                    val vidCaps = hevcTypeCaps?.videoCapabilities
                    if (vidCaps != null && !vidCaps.areSizeAndRateSupported(encoderWidth, encoderHeight, targetFps.toDouble())) {
                        hevcCodec.release()
                        throw IllegalStateException("HEVC codec ${caps.hevcEncoderName} does not support ${encoderWidth}x${encoderHeight}@${targetFps}fps")
                    }
                    val hevcBitrate = (bitrateBps * 1.2f).toInt().coerceAtLeast(18_000_000)
                    val hevcSupportsVbr = runCatching {
                        hevcTypeCaps?.encoderCapabilities?.isBitrateModeSupported(
                            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                        ) == true
                    }.getOrDefault(false)
                    val fmt = MediaFormat.createVideoFormat(
                        MediaFormat.MIMETYPE_VIDEO_HEVC,
                        encoderWidth,
                        encoderHeight
                    ).apply {
                        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                        setInteger(MediaFormat.KEY_BIT_RATE, hevcBitrate)
                        if (hevcSupportsVbr) {
                            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                        }
                        setInteger(MediaFormat.KEY_FRAME_RATE, targetFps)
                        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                        setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
                        setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                        setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                        }
                        setInteger(MediaFormat.KEY_PRIORITY, 0) // Real-time encoder priority
                        setInteger(MediaFormat.KEY_OPERATING_RATE, targetFps)
                    }
                    try {
                        hevcCodec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    } catch (cfgErr: Throwable) {
                        if (hevcSupportsVbr) {
                            fmt.removeKey(MediaFormat.KEY_BITRATE_MODE)
                            hevcCodec.reset()
                            hevcCodec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                        } else throw cfgErr
                    }
                    val surface = hevcCodec.createInputSurface()
                    hevcCodec.start()
                    encoderCodecName = hevcCodec.name
                    activeBitDepth = 10
                    activeUseBt2020 = true
                    activeColorSpaceLabel = "BT.2020"
                    activeColorMatrixMode = 0
                    Log.i(tag, "Configured genuine 10-bit HEVC Main10 BT.2020 encoder: $encoderCodecName bitrate=$hevcBitrate vbr=$hevcSupportsVbr")
                    return hevcCodec to surface
                } catch (t: Throwable) {
                    Log.w(tag, "10-bit HEVC Main10 rejected by hardware codec; falling back honestly to 8-bit AVC Rec.709", t)
                }
            }
        }

        val vCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        encoderCodecName = runCatching { vCodec.name }.getOrDefault("video/avc")
        val avcTypeCaps = runCatching {
            vCodec.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
        }.getOrNull()
        val avcCaps = avcTypeCaps?.videoCapabilities
        val avcRateSupported = avcCaps?.areSizeAndRateSupported(
            encoderWidth,
            encoderHeight,
            targetFps.toDouble()
        )
        if (avcRateSupported == false) {
            Log.w(
                tag,
                "[YUV_FPS] AVC encoder $encoderCodecName reports size+rate unsupported for " +
                    "${encoderWidth}x${encoderHeight}@${targetFps}fps"
            )
        }
        val isUhd = encoderWidth.toLong() * encoderHeight.toLong() >= 3840L * 2000L
        val targetMinAvcLevel = when {
            isUhd && targetFps >= 50 -> MediaCodecInfo.CodecProfileLevel.AVCLevel52
            isUhd -> MediaCodecInfo.CodecProfileLevel.AVCLevel51
            targetFps >= 50 -> MediaCodecInfo.CodecProfileLevel.AVCLevel42
            else -> MediaCodecInfo.CodecProfileLevel.AVCLevel4
        }
        val selectedAvcHighLevel = avcTypeCaps?.profileLevels
            ?.filter { it.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh && it.level >= targetMinAvcLevel }
            ?.maxByOrNull { it.level }
            ?.level
        val avcSupportsVbr = runCatching {
            avcTypeCaps?.encoderCapabilities?.isBitrateModeSupported(
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
            ) == true
        }.getOrDefault(false)

        val avcFormat = MediaFormat.createVideoFormat(
            MediaFormat.MIMETYPE_VIDEO_AVC,
            encoderWidth,
            encoderHeight
        ).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
            if (avcSupportsVbr) {
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
            }
            if (selectedAvcHighLevel != null) {
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
                setInteger(MediaFormat.KEY_LEVEL, selectedAvcHighLevel)
            }
            setInteger(MediaFormat.KEY_FRAME_RATE, targetFps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            }
            setInteger(MediaFormat.KEY_PRIORITY, 0) // Real-time encoder priority
            setInteger(MediaFormat.KEY_OPERATING_RATE, targetFps)
        }
        var appliedOperatingRate = targetFps
        var appliedHighProfile = selectedAvcHighLevel != null
        var appliedVbr = avcSupportsVbr
        try {
            vCodec.configure(avcFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (t: Throwable) {
            Log.w(
                tag,
                "AVC encoder $encoderCodecName rejected optional encoding key; retrying progressively",
                t
            )
            // First drop optional operating rate / profile / bitrate-mode keys cleanly without lowering bitrate or resolution.
            avcFormat.removeKey(MediaFormat.KEY_OPERATING_RATE)
            appliedOperatingRate = -1
            vCodec.reset()
            try {
                vCodec.configure(avcFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (t2: Throwable) {
                avcFormat.removeKey(MediaFormat.KEY_PROFILE)
                avcFormat.removeKey(MediaFormat.KEY_LEVEL)
                avcFormat.removeKey(MediaFormat.KEY_BITRATE_MODE)
                appliedHighProfile = false
                appliedVbr = false
                vCodec.reset()
                vCodec.configure(avcFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
        }
        val encSurface = vCodec.createInputSurface()
        vCodec.start()
        activeBitDepth = 8
        activeUseBt2020 = false
        activeColorSpaceLabel = "Rec.709"
        activeColorMatrixMode = 0
        Log.i(
            tag,
            "[COLOR_SCIENCE] Configured 8-bit AVC Rec.709 LIMITED encoder: $encoderCodecName " +
                "size=${encoderWidth}x${encoderHeight} fps=$targetFps highProfile=$appliedHighProfile vbr=$appliedVbr " +
                "opRate=${if (appliedOperatingRate > 0) appliedOperatingRate else "omitted"} " +
                "capsSupported=${avcRateSupported ?: "unknown"} bitrate=$bitrateBps"
        )
        return vCodec to encSurface
    }
}
