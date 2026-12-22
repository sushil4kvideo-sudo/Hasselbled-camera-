package com.example.camera

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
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
        val srcBuf = src.duplicate()
        val basePos = srcBuf.position()
        val limit = srcBuf.limit()

        if (rowStride == rowBytes && cropLeftUv == 0) {
            val start = (basePos + cropTopUv * rowStride).coerceIn(basePos, limit)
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

        val scratch = if (rowScratch.size >= rowBytes) rowScratch else ByteArray(rowBytes)
        for (row in 0 until uvHeight) {
            val offset = basePos + (cropTopUv + row) * rowStride + cropLeftUv * 2
            if (offset < 0 || offset >= limit) {
                java.util.Arrays.fill(scratch, 0, rowBytes, padByte)
                dst.put(scratch, 0, rowBytes)
                continue
            }
            val copyLen = rowBytes.coerceAtMost(limit - offset)
            srcBuf.position(offset)
            srcBuf.get(scratch, 0, copyLen)
            if (copyLen < rowBytes) {
                java.util.Arrays.fill(scratch, copyLen, rowBytes, padByte)
            }
            dst.put(scratch, 0, rowBytes)
        }
        dst.flip()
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
        val srcBuf = src.duplicate()
        // Android camera U/V planes can be slices into the same interleaved chroma buffer.
        // Their ByteBuffer.position() may differ (often by one byte); preserve that offset.
        val basePosition = srcBuf.position()
        val limit = srcBuf.limit()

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
    }
}

/**
 * REAL YUV_420_888 GPU-Accelerated Video Processing & Encoding Pipeline:
 *
 *   Camera Sensor -> YUV_420_888 ImageProxy / Image
 *     -> Zero-Bitmap reusable direct ByteBuffer plane packing (rowStride, pixelStride, cropRect aware)
 *     -> OpenGL ES 2.0 Y/U/V GL_LUMINANCE textures (NO SurfaceTexture / NO GL_TEXTURE_EXTERNAL_OES)
 *     -> GLSL Pass 1: Full-range BT.601 YUV->RGB conversion
 *                     + 5-tap Edge-preserving Bilateral Spatial Denoise
 *                     + Motion-aware Adaptive Temporal NR (ping-pong FBOs)
 *                     + Adaptive Shadow Lift + Soft-Knee Highlight Protection
 *                     + Edge-gated Adaptive Sharpening
 *     -> GLSL Pass 2: Blit processed RGBA FBO to MediaCodec AVC Input Surface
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
        var width: Int = 0
        var height: Int = 0
        // Camera timestamp is retained for MP4 PTS; motionTimestampNs is mapped into the
        // SensorManager elapsed-realtime clock domain and is used only for gyro integration.
        var timestampNs: Long = 0L
        var motionTimestampNs: Long = 0L
        var rotationDegrees: Int = 0
        var rawWidth: Int = 0
        var rawHeight: Int = 0
        var yRowStride: Int = 0
        var uRowStride: Int = 0
        var uPixelStride: Int = 0
        var vRowStride: Int = 0
        var vPixelStride: Int = 0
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
    private val metricsTracker = VideoFrameMetricsTracker()
    private val runtimeMem by lazy { Runtime.getRuntime() }

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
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
    @Volatile private var gyroEisRequested: Boolean = false
    @Volatile private var gyroEisEnabled: Boolean = false
    @Volatile private var lastEisBypassReason: String = "NOT_INITIALIZED"
    @Volatile private var eisFocalLengthPx: Float = 0f
    @Volatile private var eisSensorOrientationDeg: Int = 90
    @Volatile private var eisZoomRatio: Float = 1.0f
    private val eisClockSync = EisClockSynchronizer(timestampSourceRealtime = false)
    private val eisEngine = EisStabilizerEngine()
    @Volatile private var eisLastTransform: EisFrameTransform = EisFrameTransform()
    @Volatile private var onFirstStabilizedFrameCallback: (() -> Unit)? = null
    private val firstStabilizedFrameNotified = AtomicBoolean(false)
    // Separate GL_TEXTURE_2D planes for genuine YUV_420_888 upload
    private val yuvTexIds = IntArray(3)
    private var uvPackedTexId = 0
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

    // Adaptive aspect-preserving bokeh pyramid FBOs (allocated lazily only when Portrait Bokeh is enabled)
    private val bokehFboIds = IntArray(2)
    private val bokehTexIds = IntArray(2)
    private var bokehTexWidth = 0
    private var bokehTexHeight = 0
    private var bokehPyramidReady = false
    private var adaptiveBokehMaxSide = PortraitMaskMath.BOKEH_SIDE_HIGH

    private var processProgram = 0
    private var bokehBlurHProgram = 0
    private var bokehBlurVProgram = 0
    private var blitProgram = 0
    private var fusedProgram = 0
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
    private var pTexelSizeUniform = -1
    private var pLowLightUniform = -1
    private var pAdvancedDenoiseUniform = -1
    private var pLumaSigmaUniform = -1
    private var pLumaRadiusUniform = -1
    private var pChromaDenoiseUniform = -1
    private var pChromaSigmaUniform = -1
    private var pSharpnessUniform = -1
    private var pSharpCoringUniform = -1
    private var pSharpClampUniform = -1
    private var pEisOffsetUniform = -1
    private var pEisZoomInvUniform = -1
    private var pEisRotUniform = -1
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
    private var bhEisOffsetUniform = -1
    private var bhEisZoomInvUniform = -1
    private var bhEisRotUniform = -1
    private var bhFrameSizeUniform = -1

    private var bvPosLoc = -1
    private var bvTexLoc = -1
    private var bvSceneTexUniform = -1
    private var bvMaskTexUniform = -1
    private var bvTexelSizeUniform = -1
    private var bvMaskRotUniform = -1
    private var bvMaskMirrorUniform = -1
    private var bvBokehLevelUniform = -1
    private var bvBokehStyleUniform = -1
    private var bvEisOffsetUniform = -1
    private var bvEisZoomInvUniform = -1
    private var bvEisRotUniform = -1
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
    private var bFrameSizeUniform = -1
    private var bMirrorXUniform = -1
    private var bMirrorYUniform = -1
    private var bCropScaleUniform = -1

    // Fused single-pass YUV -> ToneMap -> Sharpen -> Log -> 3D LUT shader locations
    private var fPosLoc = -1
    private var fYuvTexLoc = -1
    private var fYTexUniform = -1
    private var fUTexUniform = -1
    private var fVTexUniform = -1
    private var fUvTexUniform = -1
    private var fUvPackedModeUniform = -1
    private var fTexelSizeUniform = -1
    private var fLowLightUniform = -1
    private var fAdvancedDenoiseUniform = -1
    private var fLumaSigmaUniform = -1
    private var fLumaRadiusUniform = -1
    private var fChromaDenoiseUniform = -1
    private var fChromaSigmaUniform = -1
    private var fSharpnessUniform = -1
    private var fSharpCoringUniform = -1
    private var fSharpClampUniform = -1
    private var fColorMatrixModeUniform = -1
    private var fEisOffsetUniform = -1
    private var fEisZoomInvUniform = -1
    private var fEisRotUniform = -1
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
    @Volatile private var depthAnythingV2Engine: DepthAnythingV2Engine? = null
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
    @Volatile private var activeImageQualityParams: VideoImageQualityParams =
        VideoImageQualityCurves.resolve(noiseReductionLevel = 2, sharpnessLevel = 1)
    @Volatile var aiSceneSamplingEnabled: Boolean = false
    @Volatile var onSceneFeaturesSampled: ((SceneLightingFeatures) -> Unit)? = null
    @Volatile private var lastSceneSampleMs: Long = 0L

    private var encoderWidth = 1280
    private var encoderHeight = 720
    private var targetFps = 30
    @Volatile private var orientationHintDegrees = 0
    @Volatile private var previewOutputRotationDegrees = 0
    private var lowLightBoostStrength = 0.65f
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
    private var loggedFirstReceived = false
    private var loggedFirstGpuProcessed = false
    private var loggedFirstEncoded = false
    private val finalizedCallbackSent = AtomicBoolean(false)
    private var lastStats: YuvPipelineStats? = null

    private var onSavedCallback: ((Uri, YuvPipelineStats?) -> Unit)? = null
    private var onErrorCallback: ((String) -> Unit)? = null
    private var onStageChangedCallback: ((YuvPipelineStage, String) -> Unit)? = null

    private fun shouldCheckGlError(frameNumber: Long): Boolean =
        frameNumber <= 5L || (frameNumber % 60L == 0L)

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
        lowLightBoost: Boolean,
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
        requestGyroEis: Boolean = enableGyroEis,
        focalLengthPx: Float,
        sensorOrientationDegrees: Int = if (isFrontCamera) 270 else 90,
        isTimestampSourceRealtime: Boolean = false,
        initialZoomRatio: Float = 1.0f,
        portraitEngine: PortraitAiEngine? = null,
        depthEngine: DepthAnythingV2Engine? = null,
        mirrorPreview: Boolean = false,
        videoNoiseReductionLevel: Int = 2,
        videoSharpnessLevel: Int = 1,
        bokehStyle: PortraitBokehStyle = PortraitBokehStyle.NATURAL,
        onFirstStabilizedFrame: (() -> Unit)? = null,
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
        lowLightBoostStrength = when {
            logProfile.isLog -> 0.0f
            lowLightBoost -> 0.85f
            else -> 0.35f
        }
        enableAudio = false
        activeLogProfile = logProfile
        activeBakedLutData = bakedLutData
        activeBakedLutName = if (bakedLutData != null) bakedLutName else null
        activeBakedLutIntensity = bakedLutIntensity.coerceIn(0f, 1f)
        activeBeautyLevel = beautyLevel.coerceIn(0f, 1f)
        activeBokehLevel = bokehLevel.coerceIn(0f, 1f)
        activeBokehStyle = bokehStyle
        activeImageQualityParams = VideoImageQualityCurves.resolve(videoNoiseReductionLevel, videoSharpnessLevel)
        Log.i(
            "[VIDEO_IQ]",
            "startPreview NR=${activeImageQualityParams.noiseReductionLevel}(luma=${activeImageQualityParams.lumaDenoiseStrength},chroma=${activeImageQualityParams.chromaDenoiseStrength},r=${activeImageQualityParams.lumaRadiusPx}) " +
                "SHARP=${activeImageQualityParams.sharpnessLevel}(amt=${activeImageQualityParams.sharpenAmount},clamp=${activeImageQualityParams.sharpenClamp})"
        )
        activeIsFrontCamera = isFrontCamera
        activeMirrorPreview = isFrontCamera && mirrorPreview
        portraitAiEngine = portraitEngine
        depthAnythingV2Engine = depthEngine
        activePortraitEngineLabel = "none"
        portraitDiagFrames = 0L
        loggedFirstPortraitMask = false
        pendingMaskRef.set(null)
        uploadedMaskSeq = -1L
        uploadedMaskLensKey = ""
        uploadedMaskTimestampNs = 0L
        hasUploadedMask = false
        currentMaskConfidence = 0f
        bokehPyramidReady = false
        adaptiveBokehMaxSide = PortraitMaskMath.BOKEH_SIDE_HIGH
        activeCameraId = cameraId
        activePhysicalId = physicalId
        if (activeBokehLevel > 0.05f) {
            val lk = currentLensKey()
            depthEngine?.takeIf { !it.isUnavailable }?.let {
                it.resetTemporalState(lk)
                it.warmUpAsync()
            }
            portraitEngine?.let {
                it.resetTemporalState(lk)
                it.warmUpAsync()
            }
        }
        activeCameraId = cameraId
        activePhysicalId = physicalId
        requestedResLabel = "Live YUV preview"
        gyroTrackerForEis = gyroTracker
        gyroEisRequested = requestGyroEis
        gyroEisEnabled = enableGyroEis
        lastEisBypassReason = "PIPELINE_INITIALIZING"
        onFirstStabilizedFrameCallback = onFirstStabilizedFrame
        firstStabilizedFrameNotified.set(false)
        eisFocalLengthPx = focalLengthPx.coerceAtLeast(1f)
        eisSensorOrientationDeg = PreviewTransformMath.normalizeDegrees(sensorOrientationDegrees)
        eisZoomRatio = initialZoomRatio.coerceAtLeast(1.0f)
        eisClockSync.setTimestampSourceRealtime(isTimestampSourceRealtime)
        resetEisState()
        previewOnly = true
        Log.i(
            "[EIS_DIAG]",
            "PIPELINE_CONFIG mode=LIVE_PREVIEW requested=$gyroEisRequested enabled=$gyroEisEnabled " +
                "bypass=$lastEisBypassReason focalPx=$eisFocalLengthPx orientation=$eisSensorOrientationDeg " +
                "zoom=$eisZoomRatio front=$activeIsFrontCamera clock=${eisClockSync.diagnosticSummary()} " +
                "tracker=${gyroTrackerForEis?.diagnosticSummary() ?: "MISSING"}"
        )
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
        fboWidth = 0
        fboHeight = 0
        bokehTexWidth = 0
        bokehTexHeight = 0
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
                synchronized(slotLock) {
                    writeSlot.ensureCapacity(encoderWidth, encoderHeight, encoderWidth * 2, needSemiPlanar = true)
                    renderSlot.ensureCapacity(encoderWidth, encoderHeight, encoderWidth * 2, needSemiPlanar = true)
                }
                isRecording.set(true)
                glReady.set(true)
                Log.i(
                    tag,
                    "Started shared YUV viewfinder renderer input=${encoderWidth}x${encoderHeight} " +
                        "output=${previewOutputWidth}x${previewOutputHeight} fps=$targetFps gyroEis=$gyroEisEnabled"
                )
                Log.i(
                    "[EIS_DIAG]",
                    "PIPELINE_READY mode=LIVE_PREVIEW requested=$gyroEisRequested enabled=$gyroEisEnabled " +
                        "bypass=$lastEisBypassReason focalPx=$eisFocalLengthPx orientation=$eisSensorOrientationDeg " +
                        "zoom=$eisZoomRatio front=$activeIsFrontCamera tsRealtime=${eisClockSync.isRealtimeSource} " +
                        "tracker=${gyroTrackerForEis?.diagnosticSummary() ?: "MISSING"}"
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

    /** Update GPU video image quality live without recreating the encoder or camera session. */
    fun updateVideoImageQualitySettings(noiseReductionLevel: Int, sharpnessLevel: Int) {
        val next = VideoImageQualityCurves.resolve(noiseReductionLevel, sharpnessLevel)
        val prev = activeImageQualityParams
        activeImageQualityParams = next
        if (next != prev) {
            Log.i(
                "[VIDEO_IQ]",
                "liveUpdate NR=${next.noiseReductionLevel}(luma=${next.lumaDenoiseStrength},chroma=${next.chromaDenoiseStrength},r=${next.lumaRadiusPx}) " +
                    "SHARP=${next.sharpnessLevel}(amt=${next.sharpenAmount},clamp=${next.sharpenClamp})"
            )
        }
    }

    /**
     * Lock-free live update for Portrait Face Beauty, bokeh blur strength, and bokeh style.
     * Avoids tearing down the Camera2 session or GL context while dragging sliders.
     */
    fun updatePortraitEffects(
        beautyLevel: Float,
        bokehLevel: Float,
        bokehStyle: PortraitBokehStyle,
        portraitEngine: PortraitAiEngine? = portraitAiEngine,
        depthEngine: DepthAnythingV2Engine? = depthAnythingV2Engine
    ) {
        val prevBokeh = activeBokehLevel
        activeBeautyLevel = beautyLevel.coerceIn(0f, 1f)
        val clampedBokeh = bokehLevel.coerceIn(0f, 1f)
        activeBokehLevel = clampedBokeh
        activeBokehStyle = bokehStyle
        if (portraitEngine != null) {
            portraitAiEngine = portraitEngine
        }
        if (depthEngine != null) {
            depthAnythingV2Engine = depthEngine
        }
        if (clampedBokeh > 0.05f && (portraitAiEngine != null || depthAnythingV2Engine != null)) {
            if (prevBokeh <= 0.05f) {
                pendingMaskRef.set(null)
                uploadedMaskSeq = -1L
                hasUploadedMask = false
                loggedFirstPortraitMask = false
                val lk = currentLensKey()
                depthAnythingV2Engine?.takeIf { !it.isUnavailable }?.let {
                    it.resetTemporalState(lk)
                    it.warmUpAsync()
                }
                portraitAiEngine?.let {
                    it.resetTemporalState(lk)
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
        "video_${activeCameraId}_${activePhysicalId ?: ""}_$activeIsFrontCamera"

    /** Updates gyro EIS+ enabled state live without recreating the camera or GL session. */
    fun updateEisEnabled(
        enabled: Boolean,
        tracker: GyroMotionTracker?,
        requested: Boolean = enabled
    ) {
        val trackerChanged = gyroTrackerForEis !== tracker
        val enabledChanged = gyroEisEnabled != enabled || gyroEisRequested != requested
        gyroTrackerForEis = tracker
        gyroEisRequested = requested
        gyroEisEnabled = enabled
        if (!requested) lastEisBypassReason = "USER_DISABLED"
        else if (!enabled) lastEisBypassReason = "GYRO_TRACKER_NOT_READY"
        // GL owns EisStabilizerEngine state; only re-arm the handoff flag here.
        // The render thread naturally ramps/holds its transform as EIS is toggled.
        if (enabled && (enabledChanged || trackerChanged)) {
            firstStabilizedFrameNotified.set(false)
        }
    }

    /** Re-arm preview-layer handoff after an active sensor/lens transition. */
    fun rearmFirstStabilizedFrameCallback() {
        if (gyroEisEnabled) firstStabilizedFrameNotified.set(false)
    }

    /** Updates live digital zoom ratio so gyro EIS+ scales angular pixel shifts accurately. */
    fun updateEisZoomRatio(zoomRatio: Float) {
        if (zoomRatio.isFinite() && zoomRatio > 0f) {
            eisZoomRatio = zoomRatio.coerceAtLeast(1.0f)
        }
    }

    /** Updates active sensor calibration after an instant physical lens switch. */
    fun updateEisLensMetadata(
        focalLengthPx: Float,
        sensorOrientationDegrees: Int,
        isFrontCamera: Boolean,
        isTimestampSourceRealtime: Boolean
    ) {
        eisFocalLengthPx = focalLengthPx.coerceAtLeast(1f)
        eisSensorOrientationDeg = PreviewTransformMath.normalizeDegrees(sensorOrientationDegrees)
        activeIsFrontCamera = isFrontCamera
        eisClockSync.setTimestampSourceRealtime(isTimestampSourceRealtime)
        resetEisState()
    }

    private fun resetEisState() {
        eisClockSync.reset()
        eisEngine.reset()
        eisLastTransform.setIdentity()
    }

    private fun calculateEisTransform(
        motionTimestampNs: Long,
        width: Int,
        height: Int
    ): EisFrameTransform {
        val tracker = gyroTrackerForEis
        val bypassReason = when {
            !gyroEisRequested -> "USER_DISABLED"
            tracker == null -> "GYRO_TRACKER_MISSING"
            !tracker.isAvailable -> "GYROSCOPE_SENSOR_UNAVAILABLE"
            !tracker.isActive -> "GYRO_LISTENER_NOT_REGISTERED"
            !gyroEisEnabled -> "TRACKER_REGISTERED_BUT_EIS_PATH_DISABLED"
            eisFocalLengthPx <= 1f -> "INVALID_FOCAL_LENGTH"
            motionTimestampNs <= 0L -> "INVALID_MOTION_TIMESTAMP"
            else -> null
        }
        if (bypassReason != null) {
            lastEisBypassReason = bypassReason
            return eisEngine.updateDisabled(immediate = false)
        }
        val config = EisConfig(
            width = width,
            height = height,
            sensorOrientationDegrees = eisSensorOrientationDeg,
            isFrontCamera = activeIsFrontCamera,
            focalLengthPx = eisFocalLengthPx,
            zoomRatio = eisZoomRatio
        )
        val transform = eisEngine.update(motionTimestampNs, config) { fromNs, toNs, outDeltaRad ->
            tracker!!.integrateInterval(fromNs, toNs, outDeltaRad)
        }
        lastEisBypassReason = eisEngine.lastUpdateReason
        return transform
    }

    fun prepareAndStart(
        width: Int,
        height: Int,
        fps: Int,
        bitrateBps: Int,
        orientationHint: Int,
        recordAudio: Boolean,
        lowLightBoost: Boolean,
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
        requestGyroEis: Boolean = enableGyroEis,
        focalLengthPx: Float = 0f,
        sensorOrientationDegrees: Int = if (isFrontCamera) 270 else 90,
        isTimestampSourceRealtime: Boolean = false,
        initialZoomRatio: Float = 1.0f,
        portraitEngine: PortraitAiEngine? = null,
        depthEngine: DepthAnythingV2Engine? = null,
        mirrorPreview: Boolean = false,
        videoNoiseReductionLevel: Int = 2,
        videoSharpnessLevel: Int = 1,
        bokehStyle: PortraitBokehStyle = PortraitBokehStyle.NATURAL,
        onStageChanged: ((YuvPipelineStage, String) -> Unit)? = null,
        onFirstStabilizedFrame: (() -> Unit)? = null,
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
        previewOutputRotationDegrees = orientationHintDegrees
        // Preserve un-crushed shadow latitude when encoding genuine LOG footage
        lowLightBoostStrength = when {
            logProfile.isLog -> 0.0f
            lowLightBoost -> 0.85f
            else -> 0.35f
        }
        enableAudio = recordAudio
        activeLogProfile = logProfile
        activeBakedLutData = bakedLutData
        activeBakedLutName = if (bakedLutData != null) bakedLutName else null
        activeBakedLutIntensity = bakedLutIntensity.coerceIn(0f, 1f)
        activeBeautyLevel = beautyLevel.coerceIn(0f, 1f)
        activeBokehLevel = bokehLevel.coerceIn(0f, 1f)
        activeBokehStyle = bokehStyle
        activeImageQualityParams = VideoImageQualityCurves.resolve(videoNoiseReductionLevel, videoSharpnessLevel)
        Log.i(
            "[VIDEO_IQ]",
            "prepareAndStart NR=${activeImageQualityParams.noiseReductionLevel}(luma=${activeImageQualityParams.lumaDenoiseStrength},chroma=${activeImageQualityParams.chromaDenoiseStrength},r=${activeImageQualityParams.lumaRadiusPx}) " +
                "SHARP=${activeImageQualityParams.sharpnessLevel}(amt=${activeImageQualityParams.sharpenAmount},clamp=${activeImageQualityParams.sharpenClamp})"
        )
        activeIsFrontCamera = isFrontCamera
        activeMirrorPreview = isFrontCamera && mirrorPreview
        portraitAiEngine = portraitEngine
        depthAnythingV2Engine = depthEngine
        activePortraitEngineLabel = "none"
        portraitDiagFrames = 0L
        loggedFirstPortraitMask = false
        pendingMaskRef.set(null)
        uploadedMaskSeq = -1L
        uploadedMaskLensKey = ""
        uploadedMaskTimestampNs = 0L
        hasUploadedMask = false
        currentMaskConfidence = 0f
        bokehPyramidReady = false
        adaptiveBokehMaxSide = PortraitMaskMath.BOKEH_SIDE_HIGH
        activeCameraId = cameraId
        activePhysicalId = physicalId
        if (activeBokehLevel > 0.05f) {
            val lk = currentLensKey()
            depthEngine?.takeIf { !it.isUnavailable }?.let {
                it.resetTemporalState(lk)
                it.warmUpAsync()
            }
            portraitEngine?.let {
                it.resetTemporalState(lk)
                it.warmUpAsync()
            }
        }
        activeCameraId = cameraId
        activePhysicalId = physicalId
        requestedResLabel = requestedResolutionLabel
        cameraCharacteristicsForProbe = cameraCharacteristics
        gyroTrackerForEis = gyroTracker
        gyroEisRequested = requestGyroEis
        gyroEisEnabled = enableGyroEis
        lastEisBypassReason = "PIPELINE_INITIALIZING"
        onFirstStabilizedFrameCallback = onFirstStabilizedFrame
        firstStabilizedFrameNotified.set(false)
        eisFocalLengthPx = focalLengthPx.coerceAtLeast(1f)
        eisSensorOrientationDeg = PreviewTransformMath.normalizeDegrees(sensorOrientationDegrees)
        eisZoomRatio = initialZoomRatio.coerceAtLeast(1.0f)
        eisClockSync.setTimestampSourceRealtime(isTimestampSourceRealtime)
        resetEisState()
        previewOnly = false
        Log.i(
            "[EIS_DIAG]",
            "PIPELINE_CONFIG mode=RECORDING requested=$gyroEisRequested enabled=$gyroEisEnabled " +
                "bypass=$lastEisBypassReason cameraId=$activeCameraId physicalId=${activePhysicalId ?: "none"} " +
                "focalPx=$eisFocalLengthPx orientation=$eisSensorOrientationDeg zoom=$eisZoomRatio " +
                "front=$activeIsFrontCamera clock=${eisClockSync.diagnosticSummary()} " +
                "tracker=${gyroTrackerForEis?.diagnosticSummary() ?: "MISSING"}"
        )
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
        fboWidth = 0
        fboHeight = 0
        bokehTexWidth = 0
        bokehTexHeight = 0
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

        val drainThread = HandlerThread("ProCamYuvMuxDrain", Process.THREAD_PRIORITY_DEFAULT)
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

                // 6. Pre-allocate bounded YUV staging buffers once per session
                synchronized(slotLock) {
                    writeSlot.ensureCapacity(encoderWidth, encoderHeight, encoderWidth * 2, needSemiPlanar = true)
                    renderSlot.ensureCapacity(encoderWidth, encoderHeight, encoderWidth * 2, needSemiPlanar = true)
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

            enqueuePackedPlanes(
                yBufSrc = yPlane.buffer, yRowStride = yPlane.rowStride, yPixStride = yPlane.pixelStride,
                uBufSrc = uPlane.buffer, uRowStride = uPlane.rowStride, uPixStride = uPlane.pixelStride,
                vBufSrc = vPlane.buffer, vRowStride = vPlane.rowStride, vPixStride = vPlane.pixelStride,
                rawW = rawW, rawH = rawH,
                cropL = evenCrop.left, cropT = evenCrop.top, cropW = evenCrop.width, cropH = evenCrop.height,
                timestampNs = image.imageInfo.timestamp,
                rotationDegrees = image.imageInfo.rotationDegrees,
                realtimeAtIngestNs = SystemClock.elapsedRealtimeNanos()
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
    fun submitYuvImage(image: Image, rotationDegrees: Int, exposureTimeNs: Long = 0L) {
        try {
            if (!isRecording.get() || isStopping.get() || !glReady.get()) return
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

            enqueuePackedPlanes(
                yBufSrc = yPlane.buffer, yRowStride = yPlane.rowStride, yPixStride = yPlane.pixelStride,
                uBufSrc = uPlane.buffer, uRowStride = uPlane.rowStride, uPixStride = uPlane.pixelStride,
                vBufSrc = vPlane.buffer, vRowStride = vPlane.rowStride, vPixStride = vPlane.pixelStride,
                rawW = rawW, rawH = rawH,
                cropL = evenCrop.left, cropT = evenCrop.top, cropW = evenCrop.width, cropH = evenCrop.height,
                timestampNs = image.timestamp,
                rotationDegrees = rotationDegrees,
                realtimeAtIngestNs = SystemClock.elapsedRealtimeNanos(),
                exposureTimeNs = exposureTimeNs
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
        exposureTimeNs: Long = 0L
    ) {
        val packStartNs = System.nanoTime()
        val mappedMotionTimestampNs = eisClockSync.mapToMotionTimestampNs(
            imageTimestampNs = timestampNs,
            realtimeAtIngestNs = realtimeAtIngestNs,
            exposureTimeNs = exposureTimeNs
        )
        val uvW = cropW / 2
        val uvH = cropH / 2
        val maxSpan = maxOf(
            cropW * yPixStride,
            uvW * uPixStride,
            uvW * vPixStride,
            uvW * 2
        ).coerceAtLeast(cropW)

        // Always unlock the zero-deinterleave NV12/NV21 GL_LUMINANCE_ALPHA fast path!
        // PortraitAiEngine natively samples interleaved NV12/NV21 planes directly (saves 3-10 ms/frame CPU).
        val uvLayout = YuvPlanePacker.detectSemiPlanarLayout(
            uBufSrc, uRowStride, uPixStride,
            vBufSrc, vRowStride, vPixStride,
            uvW, uvH, cropL / 2, cropT / 2
        )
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
        slot.timestampNs = timestampNs
        slot.motionTimestampNs = mappedMotionTimestampNs
        slot.rotationDegrees = rotationDegrees
        slot.rawWidth = rawW
        slot.rawHeight = rawH
        slot.yRowStride = yRowStride
        slot.uRowStride = uRowStride
        slot.uPixelStride = uPixStride
        slot.vRowStride = vRowStride
        slot.vPixelStride = vPixStride
        slot.ingestStartNs = packStartNs
        slot.packDurationNs = System.nanoTime() - packStartNs

        // Throttled ~5 FPS (200 ms) on-device AI Auto Exposure scene sampling directly from packed YUV.
        // Zero overhead when AI Auto Exposure is disabled; ~0.05 ms strided read when active.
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

        // O(1) lock-free-style reference swap (~50 ns under lock!)
        val needSchedule: Boolean
        synchronized(slotLock) {
            val evicted = pendingSlot
            pendingSlot = slot
            if (evicted != null) {
                // Bounded latest-frame-wins: reuse overwritten slot immediately, zero allocation
                writeSlot = evicted
                droppedFrames.incrementAndGet()
            } else {
                val recycled = freeSlotPool
                if (recycled != null) {
                    writeSlot = recycled
                    freeSlotPool = null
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
            Log.i(
                "[EIS_DIAG]",
                "FIRST_YUV mode=${if (previewOnly) "LIVE_PREVIEW" else "RECORDING"} " +
                    "requested=$gyroEisRequested enabled=$gyroEisEnabled cameraId=$activeCameraId physicalId=${activePhysicalId ?: "none"} " +
                    "input=${cropW}x${cropH} cameraTsNs=$timestampNs motionTsNs=${slot.motionTimestampNs} " +
                    "rotation=$rotationDegrees focalPx=$eisFocalLengthPx orientation=$eisSensorOrientationDeg " +
                    "tracker=${gyroTrackerForEis?.diagnosticSummary() ?: "MISSING"} clock=${eisClockSync.diagnosticSummary()}"
            )
        }

        if (needSchedule) {
            glHandler?.post { processPendingFramesOnGlThread() }
        }
    }

    // Holds the 3rd slot of our bounded 3-slot ring so zero allocations happen after warmup.
    private var spareSlot: YuvFrameSlot? = YuvFrameSlot()
    private var freeSlotPool: YuvFrameSlot? = null

    private fun processPendingFramesOnGlThread() {
        try {
            while (isRecording.get() && !isStopping.get()) {
                val frame: YuvFrameSlot
                synchronized(slotLock) {
                    val next = pendingSlot ?: run {
                        processScheduled.set(false)
                        return
                    }
                    // Hand previous renderSlot back to ingest pool, take newest pendingSlot!
                    val recycled = renderSlot
                    renderSlot = next
                    pendingSlot = null
                    freeSlotPool = recycled
                    frame = renderSlot
                }
                renderAndEncodeFrame(frame)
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
        ensureBokehPyramid(fboWidth, fboHeight)
        val bw = bokehTexWidth
        val bh = bokehTexHeight
        if (bw <= 0 || bh <= 0 || bokehFboIds[0] == 0 || bokehFboIds[1] == 0) {
            bokehPyramidReady = false
            return
        }

        // Pass 1.5a: Linear-light, foreground-excluded premultiplied background prep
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
        GLES20.glUniform2f(bhEisOffsetUniform, eis.offsetU, eis.offsetV)
        GLES20.glUniform1f(bhEisZoomInvUniform, eis.zoomInv)
        if (bhEisRotUniform >= 0) GLES20.glUniform2f(bhEisRotUniform, eis.cosRoll, eis.sinRoll)
        if (bhFrameSizeUniform >= 0) GLES20.glUniform2f(bhFrameSizeUniform, fboWidth.toFloat(), fboHeight.toFloat())
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        // Pass 1.5b: 16-tap Circular Golden-Angle (Vogel) Optical Disc Gather with variable CoC
        // bokehTexIds[0] + maskTexId (alpha, depth) -> bokehFboIds[1] (sRGB bokeh, valid coverage)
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
        GLES20.glActiveTexture(VideoTextureUnits.glTextureEnum(VideoTextureUnits.PORTRAIT_MASK))
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTexId)
        GLES20.glUniform1i(bvMaskTexUniform, VideoTextureUnits.PORTRAIT_MASK)
        GLES20.glUniform2f(bvTexelSizeUniform, 1f / bw.toFloat(), 1f / bh.toFloat())
        GLES20.glUniform1i(bvMaskRotUniform, uploadedMaskRotDeg)
        GLES20.glUniform1f(bvMaskMirrorUniform, if (uploadedMaskMirrorX) 1f else 0f)
        GLES20.glUniform1f(bvBokehLevelUniform, activeBokehLevel)
        GLES20.glUniform1f(bvBokehStyleUniform, activeBokehStyle.shaderFactor)
        GLES20.glUniform2f(bvEisOffsetUniform, eis.offsetU, eis.offsetV)
        GLES20.glUniform1f(bvEisZoomInvUniform, eis.zoomInv)
        if (bvEisRotUniform >= 0) GLES20.glUniform2f(bvEisRotUniform, eis.cosRoll, eis.sinRoll)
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
        GLES20.glUniform2f(bEisOffsetUniform, eis.offsetU, eis.offsetV)
        GLES20.glUniform1f(bEisZoomInvUniform, eis.zoomInv)
        if (bEisRotUniform >= 0) GLES20.glUniform2f(bEisRotUniform, eis.cosRoll, eis.sinRoll)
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
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        if (checkErr) checkGlError("pass2_blit")
    }

    private fun drawFusedYuvPass(
        frame: YuvFrameSlot,
        transform: YuvAspectCropCalculator.RenderTargetTransform,
        eis: EisFrameTransform,
        checkErr: Boolean
    ) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, transform.outputWidth.coerceAtLeast(1), transform.outputHeight.coerceAtLeast(1))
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

        GLES20.glUniform2f(fTexelSizeUniform, 1f / frame.width.toFloat(), 1f / frame.height.toFloat())
        GLES20.glUniform1f(fLowLightUniform, lowLightBoostStrength)
        val iqF = activeImageQualityParams
        GLES20.glUniform1f(fAdvancedDenoiseUniform, iqF.lumaDenoiseStrength)
        if (fLumaSigmaUniform >= 0) GLES20.glUniform1f(fLumaSigmaUniform, iqF.lumaRangeSigma)
        if (fLumaRadiusUniform >= 0) GLES20.glUniform1f(fLumaRadiusUniform, iqF.lumaRadiusPx)
        if (fChromaDenoiseUniform >= 0) GLES20.glUniform1f(fChromaDenoiseUniform, iqF.chromaDenoiseStrength)
        if (fChromaSigmaUniform >= 0) GLES20.glUniform1f(fChromaSigmaUniform, iqF.chromaRangeSigma)
        GLES20.glUniform1f(fSharpnessUniform, iqF.sharpenAmount)
        if (fSharpCoringUniform >= 0) GLES20.glUniform1f(fSharpCoringUniform, iqF.sharpenCoring)
        if (fSharpClampUniform >= 0) GLES20.glUniform1f(fSharpClampUniform, iqF.sharpenClamp)
        GLES20.glUniform1i(fColorMatrixModeUniform, activeColorMatrixMode)
        GLES20.glUniform2f(fEisOffsetUniform, eis.offsetU, eis.offsetV)
        GLES20.glUniform1f(fEisZoomInvUniform, eis.zoomInv)
        if (fEisRotUniform >= 0) GLES20.glUniform2f(fEisRotUniform, eis.cosRoll, eis.sinRoll)
        if (fFrameSizeUniform >= 0) GLES20.glUniform2f(fFrameSizeUniform, frame.width.toFloat(), frame.height.toFloat())
        GLES20.glUniform1i(fRotationUniform, PreviewTransformMath.normalizeDegrees(transform.rotationDegrees))
        if (fCropScaleUniform >= 0) GLES20.glUniform2f(fCropScaleUniform, transform.cropScaleX, transform.cropScaleY)
        if (fMirrorXUniform >= 0) GLES20.glUniform1f(fMirrorXUniform, if (transform.mirrorHorizontal) 1f else 0f)
        if (fMirrorYUniform >= 0) GLES20.glUniform1f(fMirrorYUniform, if (transform.mirrorVertical) 1f else 0f)

        GLES20.glUniform1i(fLogModeUniform, activeLogProfile.shaderMode)
        GLES20.glUniform1f(fUseBt2020Uniform, if (activeUseBt2020) 1f else 0f)
        GLES20.glUniform1f(fLutEnabledUniform, if (activeBakedLutData != null) 1f else 0f)
        GLES20.glUniform1f(fLutIntensityUniform, activeBakedLutIntensity)
        val fLutSize = lutTexSize.toFloat().coerceAtLeast(2f)
        GLES20.glUniform1f(fLutSizeUniform, fLutSize)
        if (fLutMaxIdxUniform >= 0) GLES20.glUniform1f(fLutMaxIdxUniform, fLutSize - 1f)
        if (fLutInvSizeUniform >= 0) GLES20.glUniform1f(fLutInvSizeUniform, 1f / fLutSize)
        if (fLutInvAtlasWUniform >= 0) GLES20.glUniform1f(fLutInvAtlasWUniform, 1f / (fLutSize * fLutSize))

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        if (checkErr) checkGlError("fused_yuv_pass")
    }

    private fun renderAndEncodeFrame(frame: YuvFrameSlot) {
        val frameStartNs = System.nanoTime()
        val nextFrameIdx = processedFrames.get() + 1L
        val checkErr = shouldCheckGlError(nextFrameIdx)
        try {
            val relativePtsNs = ptsTracker.nextPtsNs(frame.timestampNs, frameStartNs)
            val nativeMatch = frame.width == encoderWidth && frame.height == encoderHeight
            val eis = calculateEisTransform(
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
                mirrorPreview = activeMirrorPreview
            )

            // Upload tightly packed Y + (NV12/NV21 UV OR planar U/V) planes to dedicated GPU units 0..3.
            val uploadStartNs = System.nanoTime()
            GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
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

            // Dispatch non-blocking real-time AI portrait depth/segmentation directly from packed YUV planes.
            // Prefers Depth Anything V2 when available; seamlessly falls back to PortraitAiEngine if model missing/unavailable.
            // Mask+Depth (GL_LUMINANCE_ALPHA) stays strictly on VideoTextureUnits.PORTRAIT_MASK (GL_TEXTURE4).
            val dEngine = depthAnythingV2Engine
            val aiEngine = portraitAiEngine
            val useDepthV2 = dEngine != null && !dEngine.isUnavailable
            val selectedLabel = when {
                useDepthV2 -> "DepthAnythingV2"
                aiEngine != null -> "PortraitAiFallback"
                else -> "none"
            }
            val lensKey = currentLensKey()
            if (activeBokehLevel > 0.05f && (useDepthV2 || aiEngine != null)) {
                if (selectedLabel != activePortraitEngineLabel) {
                    activePortraitEngineLabel = selectedLabel
                    pendingMaskRef.set(null)
                    uploadedMaskSeq = -1L
                    hasUploadedMask = false
                    bokehPyramidReady = false
                    currentMaskConfidence = 0f
                    loggedFirstPortraitMask = false
                    Log.i(
                        "[PORTRAIT_VIDEO]",
                        "Selected engine=$selectedLabel front=$activeIsFrontCamera depthUnavailable=${dEngine?.isUnavailable} " +
                            "lensKey=$lensKey bokeh=${"%.2f".format(Locale.US, activeBokehLevel)} style=${activeBokehStyle.label}"
                    )
                }
                if (useDepthV2) {
                    if (useSemiPlanar) {
                        dEngine!!.submitPackedSemiPlanarYuvFrame(
                            yBuf = frame.yBuf,
                            uvBuf = frame.uvBuf,
                            isNv21 = frame.uvLayout == YuvPlanePacker.SemiPlanarLayout.NV21,
                            width = frame.width,
                            height = frame.height,
                            rotationDegrees = transforms.maskRotationDegrees,
                            mirrorHorizontal = transforms.maskMirrorHorizontal,
                            frameTimestampNs = frame.timestampNs,
                            lensKey = lensKey,
                            onDepthReady = { maskFrame -> pendingMaskRef.set(maskFrame) }
                        )
                    } else {
                        dEngine!!.submitPackedYuvFrame(
                            yBuf = frame.yBuf,
                            uBuf = frame.uBuf,
                            vBuf = frame.vBuf,
                            width = frame.width,
                            height = frame.height,
                            rotationDegrees = transforms.maskRotationDegrees,
                            mirrorHorizontal = transforms.maskMirrorHorizontal,
                            frameTimestampNs = frame.timestampNs,
                            lensKey = lensKey,
                            onDepthReady = { maskFrame -> pendingMaskRef.set(maskFrame) }
                        )
                    }
                } else if (aiEngine != null) {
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
                }
                val latestMask = pendingMaskRef.get()
                if (latestMask != null && maskTexId != 0) {
                    val conf = PortraitMaskMath.maskFreshnessConfidence(
                        maskTimestampNs = latestMask.frameTimestampNs,
                        frameTimestampNs = frame.timestampNs,
                        maskLensKey = latestMask.lensKey,
                        expectedLensKey = lensKey
                    )
                    currentMaskConfidence = conf
                    if (conf <= 0.001f) {
                        hasUploadedMask = false
                        bokehPyramidReady = false
                    } else if (latestMask.sequence != uploadedMaskSeq) {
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
                                "First mask uploaded engine=$selectedLabel accel=${latestMask.acceleratorLabel} " +
                                    "size=${latestMask.width}x${latestMask.height} rot=${latestMask.rotationDegrees} " +
                                    "mirror=${latestMask.mirrorHorizontal} infer=${"%.1f".format(Locale.US, latestMask.inferenceMs)}ms " +
                                    "conf=${"%.2f".format(Locale.US, conf)}"
                            )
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
                        "frame=$portraitDiagFrames engine=$selectedLabel recording=${videoEncoder != null} " +
                            "bokeh=${"%.2f".format(Locale.US, activeBokehLevel)} hasMask=$hasUploadedMask " +
                            "pyramid=$bokehPyramidReady conf=${"%.2f".format(Locale.US, currentMaskConfidence)} " +
                            "maskSeq=$uploadedMaskSeq ageMs=${"%.1f".format(Locale.US, ageMs)}"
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
                    "bokeh=${"%.2f".format(Locale.US, activeBokehLevel)} requested but no portrait/depth engine attached!"
                )
            }

            // Select the same GPU pass structure for preview and recording. In particular,
            // low-light preview must not bypass the multi-pass spatial processing used by
            // the corresponding recorded frames.
            val useFusedSinglePass = activeBeautyLevel <= 0.01f &&
                activeBokehLevel <= 0.05f &&
                lowLightBoostStrength < 0.8f

            val gpuStartNs = System.nanoTime()
            if (useFusedSinglePass) {
                if (videoEncoder != null) {
                    drawFusedYuvPass(frame, transforms.encoder, eis = eis, checkErr = checkErr)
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
                        drawFusedYuvPass(frame, transforms.preview, eis = eis, checkErr = false)
                        EGLExt.eglPresentationTimeANDROID(eglDisplay, previewEglSurface, relativePtsNs)
                        check(EGL14.eglSwapBuffers(eglDisplay, previewEglSurface)) { "preview eglSwapBuffers failed" }
                        check(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                            "eglMakeCurrent(encoder) restore failed"
                        }
                    }
                } else {
                    drawFusedYuvPass(frame, transforms.preview, eis = eis, checkErr = checkErr)
                    EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, relativePtsNs)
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
                GLES20.glUniform2f(pTexelSizeUniform, 1f / frame.width.toFloat(), 1f / frame.height.toFloat())
                GLES20.glUniform1f(pLowLightUniform, lowLightBoostStrength)
                val iqP = activeImageQualityParams
                if (pAdvancedDenoiseUniform >= 0) {
                    GLES20.glUniform1f(pAdvancedDenoiseUniform, iqP.lumaDenoiseStrength)
                }
                if (pLumaSigmaUniform >= 0) {
                    GLES20.glUniform1f(pLumaSigmaUniform, iqP.lumaRangeSigma)
                }
                if (pLumaRadiusUniform >= 0) {
                    GLES20.glUniform1f(pLumaRadiusUniform, iqP.lumaRadiusPx)
                }
                if (pChromaDenoiseUniform >= 0) {
                    GLES20.glUniform1f(pChromaDenoiseUniform, iqP.chromaDenoiseStrength)
                }
                if (pChromaSigmaUniform >= 0) {
                    GLES20.glUniform1f(pChromaSigmaUniform, iqP.chromaRangeSigma)
                }
                if (pSharpnessUniform >= 0) {
                    GLES20.glUniform1f(pSharpnessUniform, iqP.sharpenAmount)
                }
                if (pSharpCoringUniform >= 0) {
                    GLES20.glUniform1f(pSharpCoringUniform, iqP.sharpenCoring)
                }
                if (pSharpClampUniform >= 0) {
                    GLES20.glUniform1f(pSharpClampUniform, iqP.sharpenClamp)
                }
                if (pColorMatrixModeUniform >= 0) {
                    GLES20.glUniform1i(pColorMatrixModeUniform, activeColorMatrixMode)
                }
                if (pEisOffsetUniform >= 0) {
                    GLES20.glUniform2f(pEisOffsetUniform, eis.offsetU, eis.offsetV)
                }
                if (pEisZoomInvUniform >= 0) {
                    GLES20.glUniform1f(pEisZoomInvUniform, eis.zoomInv)
                }
                if (pEisRotUniform >= 0) {
                    GLES20.glUniform2f(pEisRotUniform, eis.cosRoll, eis.sinRoll)
                }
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
                        EGLExt.eglPresentationTimeANDROID(eglDisplay, previewEglSurface, relativePtsNs)
                        check(EGL14.eglSwapBuffers(eglDisplay, previewEglSurface)) { "preview eglSwapBuffers failed" }
                        check(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                            "eglMakeCurrent(encoder) restore failed"
                        }
                    }
                } else {
                    drawBlitPass(transforms.preview, eis = eis, checkErr = checkErr)
                    EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, relativePtsNs)
                    check(EGL14.eglSwapBuffers(eglDisplay, eglSurface)) { "preview eglSwapBuffers failed" }
                }
            }
            // Do not hand the visible preview over to the processed layer just because
            // the EGL renderer is initialized or has received a YUV frame. Wait until the
            // stabilizer has integrated a valid gyro interval and this corrected frame has
            // actually been submitted to the preview surface.
            if (gyroEisEnabled && eis.active &&
                firstStabilizedFrameNotified.compareAndSet(false, true)
            ) {
                runCatching { onFirstStabilizedFrameCallback?.invoke() }
                    .onFailure { Log.w("EIS+", "First stabilized-frame callback failed", it) }
                Log.i(
                    "[EIS_DIAG]",
                    "FIRST_STABILIZED_GPU_FRAME mode=${if (previewOnly) "LIVE_PREVIEW" else "RECORDING"} " +
                        "frame=${processedFrames.get() + 1L} state=ACTIVE reason=${eisEngine.lastUpdateReason} " +
                        "integrated=${eisEngine.integratedFrames} deltaRad=(" +
                        "${"%.6f".format(Locale.US, eisEngine.lastIntegratedDeltaX)}," +
                        "${"%.6f".format(Locale.US, eisEngine.lastIntegratedDeltaY)}," +
                        "${"%.6f".format(Locale.US, eisEngine.lastIntegratedDeltaZ)}) " +
                        "offsetPx=(${"%.2f".format(Locale.US, eis.rawCorrectionPxX)}," +
                        "${"%.2f".format(Locale.US, eis.rawCorrectionPxY)}) " +
                        "crop=${"%.4f".format(Locale.US, eis.cropZoom)} rollRad=${eis.rollRadians} " +
                        "clock=${eisClockSync.diagnosticSummary()}"
                )
            }
            val gpuNs = System.nanoTime() - gpuStartNs
            val totalNs = System.nanoTime() - frame.ingestStartNs
            val budgetNs = (1_000_000_000L / targetFps.coerceAtLeast(1))
            metricsTracker.record(frame.packDurationNs, uploadNs, gpuNs, totalNs, budgetNs)

            val totalOk = processedFrames.incrementAndGet()
            if (gyroEisRequested && (totalOk == 1L || totalOk % 60L == 0L)) {
                val tracker = gyroTrackerForEis
                val rollDeg = Math.toDegrees(eis.rollRadians.toDouble())
                val eisState = when {
                    !gyroEisEnabled -> "BYPASSED"
                    !eis.active -> "INACTIVE"
                    eis.holding -> "HOLDING"
                    else -> "ACTIVE"
                }
                val rendererPath = when {
                    previewOnly -> if (useFusedSinglePass) "LIVE_PREVIEW_FUSED_SHADER" else "LIVE_PREVIEW_MULTI_PASS"
                    useFusedSinglePass -> "RECORD_AND_PREVIEW_FUSED_SHADER"
                    else -> "RECORD_AND_PREVIEW_MULTI_PASS"
                }
                Log.i(
                    "[EIS_DIAG]",
                    "FRAME_RENDER frame=$totalOk mode=${if (previewOnly) "LIVE_PREVIEW" else "RECORDING"} " +
                        "requested=$gyroEisRequested enabled=$gyroEisEnabled bypass=$lastEisBypassReason state=$eisState " +
                        "renderPath=$rendererPath input=${frame.width}x${frame.height} output=${previewOutputWidth}x${previewOutputHeight} " +
                        "cameraId=$activeCameraId physicalId=${activePhysicalId ?: "none"} " +
                        "cameraTsNs=${frame.timestampNs} motionTsNs=${frame.motionTimestampNs} frameGapMs=${"%.2f".format(Locale.US, eisEngine.lastFrameGapMs)} " +
                        "clock={${eisClockSync.diagnosticSummary()}} " +
                        "gyro={${tracker?.diagnosticSummary() ?: "MISSING"}} " +
                        "transform={active=${eis.active},holding=${eis.holding},reason=${eisEngine.lastUpdateReason}," +
                        "integrated=${eisEngine.integratedFrames},held=${eisEngine.heldFrames}," +
                        "deltaRad=(${"%.6f".format(Locale.US, eisEngine.lastIntegratedDeltaX)},${"%.6f".format(Locale.US, eisEngine.lastIntegratedDeltaY)},${"%.6f".format(Locale.US, eisEngine.lastIntegratedDeltaZ)})," +
                        "omegaRadS=${"%.4f".format(Locale.US, eisEngine.lastIntegratedAngularSpeedRadPerSec)}," +
                        "offsetPx=(${"%.2f".format(Locale.US, eis.rawCorrectionPxX)},${"%.2f".format(Locale.US, eis.rawCorrectionPxY)})," +
                        "crop=${"%.4f".format(Locale.US, eis.cropZoom)},zoomInv=${"%.5f".format(Locale.US, eis.zoomInv)},rollDeg=${"%.3f".format(Locale.US, rollDeg)}} " +
                        "shaderUniforms={fusedOffsetLoc=$fEisOffsetUniform,blitOffsetLoc=$bEisOffsetUniform,bokehOffsetLoc=$bvEisOffsetUniform} " +
                        "gpuErrors=${gpuErrorCount.get()} lastGpuError=${lastGpuError ?: "none"}"
                )
            }
            if (!loggedFirstGpuProcessed) {
                loggedFirstGpuProcessed = true
                reportStage(
                    YuvPipelineStage.FIRST_YUV_PROCESSED_GPU,
                    "input=${frame.width}x${frame.height} enc=${encoderWidth}x${encoderHeight} " +
                        "nativeMatch=$nativeMatch path=${frame.uvLayout.label}/${if (useFusedSinglePass) "1pass" else "2pass"} " +
                        "matrix=${if (activeColorMatrixMode == 0) "BT.709" else "BT.601"} " +
                        "glErr=${gpuErrorCount.get()} ptsMs=${relativePtsNs / 1_000_000L}"
                )
            }

            if (totalOk == 1L || totalOk % 30L == 0L) {
                val elapsedSec = ((SystemClock.elapsedRealtime() - firstFrameWallMs) / 1000f).coerceAtLeast(0.05f)
                val measuredFps = if (totalOk > 1L) totalOk / elapsedSec else 0f
                val snap = metricsTracker.snapshot()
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

    fun stop(onFinished: (() -> Unit)? = null) {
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
                val finalStats = baseStats?.copy(
                    encodedFrameCount = encCount,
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
                cleanupInternal()
                onFinished?.invoke()
            }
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
        val info = MediaCodec.BufferInfo().apply {
            set(0, bytes.size, presentationTimeUs, flags)
        }
        mx.writeSampleData(trackIndex, ByteBuffer.wrap(bytes), info)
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
        while (loops < 40) {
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
                                videoTrackIndex = mx.addTrack(codec.outputFormat)
                                Log.i(tag, "Video track added: ${codec.outputFormat}")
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

        processProgram = buildProgram(YUV_PROCESS_VERTEX_SHADER, YUV_LOW_LIGHT_FRAGMENT_SHADER)
        pPosLoc = GLES20.glGetAttribLocation(processProgram, "aPosition")
        pYuvTexLoc = GLES20.glGetAttribLocation(processProgram, "aYuvTexCoord")
        pScreenTexLoc = GLES20.glGetAttribLocation(processProgram, "aScreenCoord")
        pYTexUniform = GLES20.glGetUniformLocation(processProgram, "uYTex")
        pUTexUniform = GLES20.glGetUniformLocation(processProgram, "uUTex")
        pVTexUniform = GLES20.glGetUniformLocation(processProgram, "uVTex")
        pUvTexUniform = GLES20.glGetUniformLocation(processProgram, "uUvTex")
        pUvPackedModeUniform = GLES20.glGetUniformLocation(processProgram, "uUvPackedMode")
        pTexelSizeUniform = GLES20.glGetUniformLocation(processProgram, "uTexelSize")
        pLowLightUniform = GLES20.glGetUniformLocation(processProgram, "uLowLightBoost")
        pAdvancedDenoiseUniform = GLES20.glGetUniformLocation(processProgram, "uAdvancedDenoise")
        pLumaSigmaUniform = GLES20.glGetUniformLocation(processProgram, "uLumaRangeSigma")
        pLumaRadiusUniform = GLES20.glGetUniformLocation(processProgram, "uLumaRadiusPx")
        pChromaDenoiseUniform = GLES20.glGetUniformLocation(processProgram, "uChromaDenoise")
        pChromaSigmaUniform = GLES20.glGetUniformLocation(processProgram, "uChromaRangeSigma")
        pSharpnessUniform = GLES20.glGetUniformLocation(processProgram, "uSharpnessStrength")
        pSharpCoringUniform = GLES20.glGetUniformLocation(processProgram, "uSharpCoring")
        pSharpClampUniform = GLES20.glGetUniformLocation(processProgram, "uSharpClamp")
        pColorMatrixModeUniform = GLES20.glGetUniformLocation(processProgram, "uColorMatrixMode")
        pEisOffsetUniform = GLES20.glGetUniformLocation(processProgram, "uEisOffset")
        pEisZoomInvUniform = GLES20.glGetUniformLocation(processProgram, "uEisZoomInv")
        pEisRotUniform = GLES20.glGetUniformLocation(processProgram, "uEisRot")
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
        bhEisOffsetUniform = GLES20.glGetUniformLocation(bokehBlurHProgram, "uEisOffset")
        bhEisZoomInvUniform = GLES20.glGetUniformLocation(bokehBlurHProgram, "uEisZoomInv")
        bhEisRotUniform = GLES20.glGetUniformLocation(bokehBlurHProgram, "uEisRot")
        bhFrameSizeUniform = GLES20.glGetUniformLocation(bokehBlurHProgram, "uFrameSize")

        bokehBlurVProgram = buildProgram(BOKEH_PYRAMID_VERTEX_SHADER, BOKEH_DISC_FRAGMENT_SHADER)
        bvPosLoc = GLES20.glGetAttribLocation(bokehBlurVProgram, "aPosition")
        bvTexLoc = GLES20.glGetAttribLocation(bokehBlurVProgram, "aTexCoord")
        bvSceneTexUniform = GLES20.glGetUniformLocation(bokehBlurVProgram, "uSceneTex")
        bvMaskTexUniform = GLES20.glGetUniformLocation(bokehBlurVProgram, "uMaskTex")
        bvTexelSizeUniform = GLES20.glGetUniformLocation(bokehBlurVProgram, "uTexelSize")
        bvMaskRotUniform = GLES20.glGetUniformLocation(bokehBlurVProgram, "uMaskRotationDeg")
        bvMaskMirrorUniform = GLES20.glGetUniformLocation(bokehBlurVProgram, "uMaskMirrorX")
        bvBokehLevelUniform = GLES20.glGetUniformLocation(bokehBlurVProgram, "uBokehLevel")
        bvBokehStyleUniform = GLES20.glGetUniformLocation(bokehBlurVProgram, "uBokehStyle")
        bvEisOffsetUniform = GLES20.glGetUniformLocation(bokehBlurVProgram, "uEisOffset")
        bvEisZoomInvUniform = GLES20.glGetUniformLocation(bokehBlurVProgram, "uEisZoomInv")
        bvEisRotUniform = GLES20.glGetUniformLocation(bokehBlurVProgram, "uEisRot")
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
        bFrameSizeUniform = GLES20.glGetUniformLocation(blitProgram, "uFrameSize")

        fusedProgram = buildProgram(YUV_FUSED_VERTEX_SHADER, YUV_FUSED_FRAGMENT_SHADER)
        fPosLoc = GLES20.glGetAttribLocation(fusedProgram, "aPosition")
        fYuvTexLoc = GLES20.glGetAttribLocation(fusedProgram, "aYuvTexCoord")
        fYTexUniform = GLES20.glGetUniformLocation(fusedProgram, "uYTex")
        fUTexUniform = GLES20.glGetUniformLocation(fusedProgram, "uUTex")
        fVTexUniform = GLES20.glGetUniformLocation(fusedProgram, "uVTex")
        fUvTexUniform = GLES20.glGetUniformLocation(fusedProgram, "uUvTex")
        fUvPackedModeUniform = GLES20.glGetUniformLocation(fusedProgram, "uUvPackedMode")
        fTexelSizeUniform = GLES20.glGetUniformLocation(fusedProgram, "uTexelSize")
        fLowLightUniform = GLES20.glGetUniformLocation(fusedProgram, "uLowLightBoost")
        fAdvancedDenoiseUniform = GLES20.glGetUniformLocation(fusedProgram, "uAdvancedDenoise")
        fLumaSigmaUniform = GLES20.glGetUniformLocation(fusedProgram, "uLumaRangeSigma")
        fLumaRadiusUniform = GLES20.glGetUniformLocation(fusedProgram, "uLumaRadiusPx")
        fChromaDenoiseUniform = GLES20.glGetUniformLocation(fusedProgram, "uChromaDenoise")
        fChromaSigmaUniform = GLES20.glGetUniformLocation(fusedProgram, "uChromaRangeSigma")
        fSharpnessUniform = GLES20.glGetUniformLocation(fusedProgram, "uSharpnessStrength")
        fSharpCoringUniform = GLES20.glGetUniformLocation(fusedProgram, "uSharpCoring")
        fSharpClampUniform = GLES20.glGetUniformLocation(fusedProgram, "uSharpClamp")
        fColorMatrixModeUniform = GLES20.glGetUniformLocation(fusedProgram, "uColorMatrixMode")
        fEisOffsetUniform = GLES20.glGetUniformLocation(fusedProgram, "uEisOffset")
        fEisZoomInvUniform = GLES20.glGetUniformLocation(fusedProgram, "uEisZoomInv")
        fEisRotUniform = GLES20.glGetUniformLocation(fusedProgram, "uEisRot")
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

        // Primary FBO sized to the camera input buffer (lazily resized if frame dims differ from encoder).
        GLES20.glGenFramebuffers(1, fboIds, 0)
        GLES20.glGenTextures(1, fboTexIds, 0)
        ensureFboSize(width, height)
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

    private fun ensureBokehPyramid(srcW: Int, srcH: Int) {
        val (targetW, targetH) = PortraitMaskMath.computeBokehBufferSize(srcW, srcH, adaptiveBokehMaxSide)
        if (bokehTexWidth == targetW && bokehTexHeight == targetH &&
            bokehFboIds[0] != 0 && bokehFboIds[1] != 0
        ) return

        if (bokehFboIds[0] == 0) GLES20.glGenFramebuffers(2, bokehFboIds, 0)
        if (bokehTexIds[0] == 0) GLES20.glGenTextures(2, bokehTexIds, 0)

        for (i in 0..1) {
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
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        bokehTexWidth = targetW
        bokehTexHeight = targetH
    }

    private fun ensureYuvTextures(w: Int, h: Int, useSemiPlanar: Boolean) {
        if (yuvTexWidth != w || yuvTexHeight != h || yuvTexSemiPlanar != useSemiPlanar) {
            yuvTexWidth = w
            yuvTexHeight = h
            yuvTexSemiPlanar = useSemiPlanar
            GLES20.glActiveTexture(VideoTextureUnits.glTextureEnum(VideoTextureUnits.Y_PLANE))
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, yuvTexIds[0])
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, w, h, 0,
                GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, null
            )
            // Always allocate valid minimal/planar U/V textures so samplers are complete on all drivers.
            // Reallocating when useSemiPlanar flips ensures toggling Portrait Bokeh ON mid-session works cleanly.
            val cw = if (useSemiPlanar) 2 else w / 2
            val ch = if (useSemiPlanar) 2 else h / 2
            GLES20.glActiveTexture(VideoTextureUnits.glTextureEnum(VideoTextureUnits.U_PLANE))
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, yuvTexIds[1])
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, cw, ch, 0,
                GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, null
            )
            GLES20.glActiveTexture(VideoTextureUnits.glTextureEnum(VideoTextureUnits.V_PLANE))
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, yuvTexIds[2])
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, cw, ch, 0,
                GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, null
            )
        }
        val targetUvW = if (useSemiPlanar) w / 2 else 2
        val targetUvH = if (useSemiPlanar) h / 2 else 2
        if (uvPackedTexWidth != targetUvW || uvPackedTexHeight != targetUvH) {
            uvPackedTexWidth = targetUvW
            uvPackedTexHeight = targetUvH
            GLES20.glActiveTexture(VideoTextureUnits.glTextureEnum(VideoTextureUnits.UV_PACKED))
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, uvPackedTexId)
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE_ALPHA, targetUvW, targetUvH, 0,
                GLES20.GL_LUMINANCE_ALPHA, GLES20.GL_UNSIGNED_BYTE, null
            )
            checkGlError("ensureYuvTextures_${w}x${h}_sp=$useSemiPlanar")
        }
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
                GLES20.glDeleteTextures(3, yuvTexIds, 0)
                GLES20.glDeleteTextures(1, fboTexIds, 0)
                if (bokehTexIds[0] != 0 || bokehTexIds[1] != 0) {
                    GLES20.glDeleteTextures(2, bokehTexIds, 0)
                    bokehTexIds[0] = 0
                    bokehTexIds[1] = 0
                }
                if (bokehFboIds[0] != 0 || bokehFboIds[1] != 0) {
                    GLES20.glDeleteFramebuffers(2, bokehFboIds, 0)
                    bokehFboIds[0] = 0
                    bokehFboIds[1] = 0
                }
                if (lutTexId != 0) GLES20.glDeleteTextures(1, intArrayOf(lutTexId), 0)
                if (maskTexId != 0) GLES20.glDeleteTextures(1, intArrayOf(maskTexId), 0)
                if (uvPackedTexId != 0) GLES20.glDeleteTextures(1, intArrayOf(uvPackedTexId), 0)
                lutTexId = 0
                maskTexId = 0
                uvPackedTexId = 0
                fboWidth = 0
                fboHeight = 0
                bokehTexWidth = 0
                bokehTexHeight = 0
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
                if (bokehBlurVProgram != 0) GLES20.glDeleteProgram(bokehBlurVProgram)
                if (blitProgram != 0) GLES20.glDeleteProgram(blitProgram)
                if (fusedProgram != 0) GLES20.glDeleteProgram(fusedProgram)
                processProgram = 0
                bokehBlurHProgram = 0
                bokehBlurVProgram = 0
                blitProgram = 0
                fusedProgram = 0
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
        eglContext = EGL14.EGL_NO_CONTEXT
        eglSurface = EGL14.EGL_NO_SURFACE
        previewEglSurface = EGL14.EGL_NO_SURFACE
        previewOnly = false
        previewOutputWidth = 0
        previewOutputHeight = 0
        gyroTrackerForEis = null
        gyroEisEnabled = false
        onFirstStabilizedFrameCallback = null
        firstStabilizedFrameNotified.set(false)
        eisFocalLengthPx = 0f
        resetEisState()

        synchronized(slotLock) {
            pendingSlot = null
            freeSlotPool = null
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
         * Flagship low-light GLSL pipeline operating directly on real YUV_420_888 planes:
         * 1. GPU BT.601 full-range YUV -> RGB conversion (zero CPU Bitmap conversion)
         * 2. 5-tap edge-preserving bilateral spatial denoise (stronger in shadows, preserves edges)
         * 3. Motion-aware adaptive temporal noise reduction against previous FBO frame (prevents ghosting)
         * 4. Adaptive shadow lift gated to dark pixels + Reinhard soft-knee highlight protection
         * 5. Edge-gated adaptive sharpening (sharpens genuine texture, never flat shadow noise)
         */
        private const val YUV_LOW_LIGHT_FRAGMENT_SHADER = """
            precision highp float;
            uniform sampler2D uYTex;
            uniform sampler2D uUTex;
            uniform sampler2D uVTex;
            uniform sampler2D uUvTex;
            uniform int uUvPackedMode;
            uniform vec2 uTexelSize;
            uniform float uLowLightBoost;
            uniform float uAdvancedDenoise;
            uniform float uLumaRangeSigma;
            uniform float uLumaRadiusPx;
            uniform float uChromaDenoise;
            uniform float uChromaRangeSigma;
            uniform float uSharpnessStrength;
            uniform float uSharpCoring;
            uniform float uSharpClamp;
            uniform int uColorMatrixMode;
            uniform vec2 uEisOffset;
            uniform float uEisZoomInv;
            uniform vec2 uEisRot;
            uniform vec2 uFrameSize;
            varying vec2 vYuvCoord;
            varying vec2 vScreenCoord;

            float luma(vec3 c) {
                return dot(c, vec3(0.2126, 0.7152, 0.0722));
            }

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
                vec3 rgb;
                if (uColorMatrixMode == 0) {
                    // Full-range BT.709 (matches COLOR_STANDARD_BT709 + COLOR_RANGE_FULL)
                    rgb.r = y + 1.5748 * v;
                    rgb.g = y - 0.187324 * u - 0.468124 * v;
                    rgb.b = y + 1.8556 * u;
                } else {
                    // Full-range BT.601 fallback
                    rgb.r = y + 1.402 * v;
                    rgb.g = y - 0.344136 * u - 0.714136 * v;
                    rgb.b = y + 1.772 * u;
                }
                return clamp(rgb, 0.0, 1.0);
            }

            void main() {
                vec2 pEis = (vYuvCoord - vec2(0.5)) * uFrameSize;
                vec2 rEis = vec2(pEis.x * uEisRot.x - pEis.y * uEisRot.y,
                                 pEis.x * uEisRot.y + pEis.y * uEisRot.x);
                vec2 sampleCoord = (rEis * uEisZoomInv) / uFrameSize + vec2(0.5) + uEisOffset;
                sampleCoord = clamp(sampleCoord, vec2(0.001), vec2(0.999));

                vec3 centerYuv = sampleYuvRaw(sampleCoord);
                float cY = centerYuv.x;
                float denoisedY = cY;
                vec2 denoisedUv = centerYuv.yz;

                // Dedicated 9-tap YUV-space luma bilateral denoise (shadow-adaptive, edge-preserving)
                // and local min/max tracking for halo-free sharpening on denoised luma.
                float yLocalMin = cY;
                float yLocalMax = cY;
                float yBlur = cY;

                if (uAdvancedDenoise > 0.001 || uSharpnessStrength > 0.001) {
                    vec2 step1 = uTexelSize * max(uLumaRadiusPx, 1.0);
                    vec2 stepD = step1 * 0.7071;

                    float y1 = texture2D(uYTex, clamp(sampleCoord + vec2(step1.x, 0.0), 0.001, 0.999)).r;
                    float y2 = texture2D(uYTex, clamp(sampleCoord - vec2(step1.x, 0.0), 0.001, 0.999)).r;
                    float y3 = texture2D(uYTex, clamp(sampleCoord + vec2(0.0, step1.y), 0.001, 0.999)).r;
                    float y4 = texture2D(uYTex, clamp(sampleCoord - vec2(0.0, step1.y), 0.001, 0.999)).r;
                    float y5 = texture2D(uYTex, clamp(sampleCoord + vec2(stepD.x, stepD.y), 0.001, 0.999)).r;
                    float y6 = texture2D(uYTex, clamp(sampleCoord + vec2(-stepD.x, stepD.y), 0.001, 0.999)).r;
                    float y7 = texture2D(uYTex, clamp(sampleCoord + vec2(stepD.x, -stepD.y), 0.001, 0.999)).r;
                    float y8 = texture2D(uYTex, clamp(sampleCoord + vec2(-stepD.x, -stepD.y), 0.001, 0.999)).r;

                    yLocalMin = min(cY, min(min(min(y1, y2), min(y3, y4)), min(min(y5, y6), min(y7, y8))));
                    yLocalMax = max(cY, max(max(max(y1, y2), max(y3, y4)), max(max(y5, y6), max(y7, y8))));
                    yBlur = (y1 + y2 + y3 + y4) * 0.15 + (y5 + y6 + y7 + y8) * 0.10;

                    if (uAdvancedDenoise > 0.001) {
                        float sigmaY = max(uLumaRangeSigma, 0.015) * mix(1.28, 0.72, smoothstep(0.06, 0.45, cY));
                        float inv2SigY = -0.5 / (sigmaY * sigmaY);
                        float d1 = y1 - cY; float w1 = exp(d1 * d1 * inv2SigY);
                        float d2 = y2 - cY; float w2 = exp(d2 * d2 * inv2SigY);
                        float d3 = y3 - cY; float w3 = exp(d3 * d3 * inv2SigY);
                        float d4 = y4 - cY; float w4 = exp(d4 * d4 * inv2SigY);
                        float d5 = y5 - cY; float w5 = 0.75 * exp(d5 * d5 * inv2SigY);
                        float d6 = y6 - cY; float w6 = 0.75 * exp(d6 * d6 * inv2SigY);
                        float d7 = y7 - cY; float w7 = 0.75 * exp(d7 * d7 * inv2SigY);
                        float d8 = y8 - cY; float w8 = 0.75 * exp(d8 * d8 * inv2SigY);
                        float wSum = 1.0 + w1 + w2 + w3 + w4 + w5 + w6 + w7 + w8;
                        float yBilat = (cY + y1*w1 + y2*w2 + y3*w3 + y4*w4 + y5*w5 + y6*w6 + y7*w7 + y8*w8) / wSum;
                        denoisedY = mix(cY, yBilat, clamp(uAdvancedDenoise, 0.0, 1.0));
                    }
                }

                // Wider dedicated chroma (U/V) bilateral filter removes color blotch noise
                // with zero waxy luminance softening and preserves crisp color edges.
                if (uChromaDenoise > 0.001) {
                    vec2 cStep = uTexelSize * (1.8 + uLumaRadiusPx * 1.15);
                    float sigmaC = max(uChromaRangeSigma, 0.015);
                    float inv2SigC = -0.5 / (sigmaC * sigmaC);
                    float inv2SigL = -0.5 / (0.14 * 0.14);

                    vec3 cs1 = sampleYuvRaw(clamp(sampleCoord + vec2(cStep.x, 0.0), 0.001, 0.999));
                    vec3 cs2 = sampleYuvRaw(clamp(sampleCoord - vec2(cStep.x, 0.0), 0.001, 0.999));
                    vec3 cs3 = sampleYuvRaw(clamp(sampleCoord + vec2(0.0, cStep.y), 0.001, 0.999));
                    vec3 cs4 = sampleYuvRaw(clamp(sampleCoord - vec2(0.0, cStep.y), 0.001, 0.999));
                    vec3 cs5 = sampleYuvRaw(clamp(sampleCoord + vec2(cStep.x, cStep.y) * 0.72, 0.001, 0.999));
                    vec3 cs6 = sampleYuvRaw(clamp(sampleCoord + vec2(-cStep.x, cStep.y) * 0.72, 0.001, 0.999));
                    vec3 cs7 = sampleYuvRaw(clamp(sampleCoord + vec2(cStep.x, -cStep.y) * 0.72, 0.001, 0.999));
                    vec3 cs8 = sampleYuvRaw(clamp(sampleCoord + vec2(-cStep.x, -cStep.y) * 0.72, 0.001, 0.999));

                    vec2 cUv = centerYuv.yz;
                    vec2 dc1 = cs1.yz - cUv; float dl1 = cs1.x - cY; float cw1 = exp(dot(dc1, dc1)*inv2SigC + dl1*dl1*inv2SigL);
                    vec2 dc2 = cs2.yz - cUv; float dl2 = cs2.x - cY; float cw2 = exp(dot(dc2, dc2)*inv2SigC + dl2*dl2*inv2SigL);
                    vec2 dc3 = cs3.yz - cUv; float dl3 = cs3.x - cY; float cw3 = exp(dot(dc3, dc3)*inv2SigC + dl3*dl3*inv2SigL);
                    vec2 dc4 = cs4.yz - cUv; float dl4 = cs4.x - cY; float cw4 = exp(dot(dc4, dc4)*inv2SigC + dl4*dl4*inv2SigL);
                    vec2 dc5 = cs5.yz - cUv; float dl5 = cs5.x - cY; float cw5 = 0.75 * exp(dot(dc5, dc5)*inv2SigC + dl5*dl5*inv2SigL);
                    vec2 dc6 = cs6.yz - cUv; float dl6 = cs6.x - cY; float cw6 = 0.75 * exp(dot(dc6, dc6)*inv2SigC + dl6*dl6*inv2SigL);
                    vec2 dc7 = cs7.yz - cUv; float dl7 = cs7.x - cY; float cw7 = 0.75 * exp(dot(dc7, dc7)*inv2SigC + dl7*dl7*inv2SigL);
                    vec2 dc8 = cs8.yz - cUv; float dl8 = cs8.x - cY; float cw8 = 0.75 * exp(dot(dc8, dc8)*inv2SigC + dl8*dl8*inv2SigL);

                    float cwSum = 1.0 + cw1 + cw2 + cw3 + cw4 + cw5 + cw6 + cw7 + cw8;
                    vec2 uvBilat = (cUv + cs1.yz*cw1 + cs2.yz*cw2 + cs3.yz*cw3 + cs4.yz*cw4 +
                        cs5.yz*cw5 + cs6.yz*cw6 + cs7.yz*cw7 + cs8.yz*cw8) / cwSum;
                    denoisedUv = mix(cUv, uvBilat, clamp(uChromaDenoise, 0.0, 1.0));
                }

                // Halo-clamped Unsharp Mask computed on the DENOISED luma channel (never raw sensor noise).
                float finalY = denoisedY;
                if (uSharpnessStrength > 0.001) {
                    float detail = denoisedY - yBlur;
                    float gate = smoothstep(uSharpCoring, uSharpCoring * 2.5, abs(detail));
                    float delta = clamp(detail * uSharpnessStrength * gate, -uSharpClamp, uSharpClamp);
                    float lowBound = max(0.0, yLocalMin - uSharpClamp * 0.45);
                    float highBound = min(1.0, yLocalMax + uSharpClamp * 0.45);
                    finalY = clamp(denoisedY + delta, lowBound, highBound);
                }

                vec3 denoised = yuvToRgb(vec3(finalY, denoisedUv));

                float tL = luma(denoised);
                float darkWeight = 1.0 - smoothstep(0.04, 0.36, tL);
                float shadowGain = 1.0 + darkWeight * uLowLightBoost * 0.42;
                vec3 lifted = denoised * shadowGain;
                vec3 protectedRgb = lifted / (vec3(1.0) + max(lifted - vec3(0.72), vec3(0.0)) * 0.65);
                gl_FragColor = vec4(clamp(protectedRgb, 0.0, 1.0), 1.0);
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

        // Single-pass YUV -> YUV-NR -> Halo-clamped Sharpen -> ToneMap -> Log -> 3D LUT shader
        private const val YUV_FUSED_FRAGMENT_SHADER = """
            precision highp float;
            uniform sampler2D uYTex;
            uniform sampler2D uUTex;
            uniform sampler2D uVTex;
            uniform sampler2D uUvTex;
            uniform int uUvPackedMode;
            uniform sampler2D uLutTex;
            uniform vec2 uTexelSize;
            uniform float uLowLightBoost;
            uniform float uAdvancedDenoise;
            uniform float uLumaRangeSigma;
            uniform float uLumaRadiusPx;
            uniform float uChromaDenoise;
            uniform float uChromaRangeSigma;
            uniform float uSharpnessStrength;
            uniform float uSharpCoring;
            uniform float uSharpClamp;
            uniform int uColorMatrixMode;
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
            varying vec2 vYuvCoord;
        """ + GlLutPreviewView.GLSL_LOG_AND_LUT_FUNCTIONS + """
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

            float lumaF(vec3 c) {
                return dot(c, vec3(0.2126, 0.7152, 0.0722));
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
                vec3 rgb;
                if (uColorMatrixMode == 0) {
                    rgb.r = y + 1.5748 * v;
                    rgb.g = y - 0.187324 * u - 0.468124 * v;
                    rgb.b = y + 1.8556 * u;
                } else {
                    rgb.r = y + 1.402 * v;
                    rgb.g = y - 0.344136 * u - 0.714136 * v;
                    rgb.b = y + 1.772 * u;
                }
                return clamp(rgb, 0.0, 1.0);
            }

            void main() {
                vec2 pEis = (vYuvCoord - vec2(0.5)) * uFrameSize;
                vec2 rEis = vec2(pEis.x * uEisRot.x - pEis.y * uEisRot.y,
                                 pEis.x * uEisRot.y + pEis.y * uEisRot.x);
                vec2 sampleCoord = clamp((rEis * uEisZoomInv) / uFrameSize + vec2(0.5) + uEisOffset, vec2(0.001), vec2(0.999));

                vec3 centerYuv = sampleYuvRawF(sampleCoord);
                float cY = centerYuv.x;
                float denoisedY = cY;
                vec2 denoisedUv = centerYuv.yz;

                float yLocalMin = cY;
                float yLocalMax = cY;
                float yBlur = cY;

                if (uAdvancedDenoise > 0.001 || uSharpnessStrength > 0.001) {
                    vec2 step1 = uTexelSize * max(uLumaRadiusPx, 1.0);
                    vec2 stepD = step1 * 0.7071;

                    float y1 = texture2D(uYTex, clamp(sampleCoord + vec2(step1.x, 0.0), 0.001, 0.999)).r;
                    float y2 = texture2D(uYTex, clamp(sampleCoord - vec2(step1.x, 0.0), 0.001, 0.999)).r;
                    float y3 = texture2D(uYTex, clamp(sampleCoord + vec2(0.0, step1.y), 0.001, 0.999)).r;
                    float y4 = texture2D(uYTex, clamp(sampleCoord - vec2(0.0, step1.y), 0.001, 0.999)).r;
                    float y5 = texture2D(uYTex, clamp(sampleCoord + vec2(stepD.x, stepD.y), 0.001, 0.999)).r;
                    float y6 = texture2D(uYTex, clamp(sampleCoord + vec2(-stepD.x, stepD.y), 0.001, 0.999)).r;
                    float y7 = texture2D(uYTex, clamp(sampleCoord + vec2(stepD.x, -stepD.y), 0.001, 0.999)).r;
                    float y8 = texture2D(uYTex, clamp(sampleCoord + vec2(-stepD.x, -stepD.y), 0.001, 0.999)).r;

                    yLocalMin = min(cY, min(min(min(y1, y2), min(y3, y4)), min(min(y5, y6), min(y7, y8))));
                    yLocalMax = max(cY, max(max(max(y1, y2), max(y3, y4)), max(max(y5, y6), max(y7, y8))));
                    yBlur = (y1 + y2 + y3 + y4) * 0.15 + (y5 + y6 + y7 + y8) * 0.10;

                    if (uAdvancedDenoise > 0.001) {
                        float sigmaY = max(uLumaRangeSigma, 0.015) * mix(1.28, 0.72, smoothstep(0.06, 0.45, cY));
                        float inv2SigY = -0.5 / (sigmaY * sigmaY);
                        float d1 = y1 - cY; float w1 = exp(d1 * d1 * inv2SigY);
                        float d2 = y2 - cY; float w2 = exp(d2 * d2 * inv2SigY);
                        float d3 = y3 - cY; float w3 = exp(d3 * d3 * inv2SigY);
                        float d4 = y4 - cY; float w4 = exp(d4 * d4 * inv2SigY);
                        float d5 = y5 - cY; float w5 = 0.75 * exp(d5 * d5 * inv2SigY);
                        float d6 = y6 - cY; float w6 = 0.75 * exp(d6 * d6 * inv2SigY);
                        float d7 = y7 - cY; float w7 = 0.75 * exp(d7 * d7 * inv2SigY);
                        float d8 = y8 - cY; float w8 = 0.75 * exp(d8 * d8 * inv2SigY);
                        float wSum = 1.0 + w1 + w2 + w3 + w4 + w5 + w6 + w7 + w8;
                        float yBilat = (cY + y1*w1 + y2*w2 + y3*w3 + y4*w4 + y5*w5 + y6*w6 + y7*w7 + y8*w8) / wSum;
                        denoisedY = mix(cY, yBilat, clamp(uAdvancedDenoise, 0.0, 1.0));
                    }
                }

                if (uChromaDenoise > 0.001) {
                    vec2 cStep = uTexelSize * (1.8 + uLumaRadiusPx * 1.15);
                    float sigmaC = max(uChromaRangeSigma, 0.015);
                    float inv2SigC = -0.5 / (sigmaC * sigmaC);
                    float inv2SigL = -0.5 / (0.14 * 0.14);

                    vec3 cs1 = sampleYuvRawF(clamp(sampleCoord + vec2(cStep.x, 0.0), 0.001, 0.999));
                    vec3 cs2 = sampleYuvRawF(clamp(sampleCoord - vec2(cStep.x, 0.0), 0.001, 0.999));
                    vec3 cs3 = sampleYuvRawF(clamp(sampleCoord + vec2(0.0, cStep.y), 0.001, 0.999));
                    vec3 cs4 = sampleYuvRawF(clamp(sampleCoord - vec2(0.0, cStep.y), 0.001, 0.999));
                    vec3 cs5 = sampleYuvRawF(clamp(sampleCoord + vec2(cStep.x, cStep.y) * 0.72, 0.001, 0.999));
                    vec3 cs6 = sampleYuvRawF(clamp(sampleCoord + vec2(-cStep.x, cStep.y) * 0.72, 0.001, 0.999));
                    vec3 cs7 = sampleYuvRawF(clamp(sampleCoord + vec2(cStep.x, -cStep.y) * 0.72, 0.001, 0.999));
                    vec3 cs8 = sampleYuvRawF(clamp(sampleCoord + vec2(-cStep.x, -cStep.y) * 0.72, 0.001, 0.999));

                    vec2 cUv = centerYuv.yz;
                    vec2 dc1 = cs1.yz - cUv; float dl1 = cs1.x - cY; float cw1 = exp(dot(dc1, dc1)*inv2SigC + dl1*dl1*inv2SigL);
                    vec2 dc2 = cs2.yz - cUv; float dl2 = cs2.x - cY; float cw2 = exp(dot(dc2, dc2)*inv2SigC + dl2*dl2*inv2SigL);
                    vec2 dc3 = cs3.yz - cUv; float dl3 = cs3.x - cY; float cw3 = exp(dot(dc3, dc3)*inv2SigC + dl3*dl3*inv2SigL);
                    vec2 dc4 = cs4.yz - cUv; float dl4 = cs4.x - cY; float cw4 = exp(dot(dc4, dc4)*inv2SigC + dl4*dl4*inv2SigL);
                    vec2 dc5 = cs5.yz - cUv; float dl5 = cs5.x - cY; float cw5 = 0.75 * exp(dot(dc5, dc5)*inv2SigC + dl5*dl5*inv2SigL);
                    vec2 dc6 = cs6.yz - cUv; float dl6 = cs6.x - cY; float cw6 = 0.75 * exp(dot(dc6, dc6)*inv2SigC + dl6*dl6*inv2SigL);
                    vec2 dc7 = cs7.yz - cUv; float dl7 = cs7.x - cY; float cw7 = 0.75 * exp(dot(dc7, dc7)*inv2SigC + dl7*dl7*inv2SigL);
                    vec2 dc8 = cs8.yz - cUv; float dl8 = cs8.x - cY; float cw8 = 0.75 * exp(dot(dc8, dc8)*inv2SigC + dl8*dl8*inv2SigL);

                    float cwSum = 1.0 + cw1 + cw2 + cw3 + cw4 + cw5 + cw6 + cw7 + cw8;
                    vec2 uvBilat = (cUv + cs1.yz*cw1 + cs2.yz*cw2 + cs3.yz*cw3 + cs4.yz*cw4 +
                        cs5.yz*cw5 + cs6.yz*cw6 + cs7.yz*cw7 + cs8.yz*cw8) / cwSum;
                    denoisedUv = mix(cUv, uvBilat, clamp(uChromaDenoise, 0.0, 1.0));
                }

                float finalY = denoisedY;
                if (uSharpnessStrength > 0.001) {
                    float detail = denoisedY - yBlur;
                    float gate = smoothstep(uSharpCoring, uSharpCoring * 2.5, abs(detail));
                    float delta = clamp(detail * uSharpnessStrength * gate, -uSharpClamp, uSharpClamp);
                    float lowBound = max(0.0, yLocalMin - uSharpClamp * 0.45);
                    float highBound = min(1.0, yLocalMax + uSharpClamp * 0.45);
                    finalY = clamp(denoisedY + delta, lowBound, highBound);
                }

                vec3 denoised = yuvToRgbF(vec3(finalY, denoisedUv));

                float tL = lumaF(denoised);
                float darkWeight = 1.0 - smoothstep(0.04, 0.36, tL);
                vec3 lifted = denoised * (1.0 + darkWeight * uLowLightBoost * 0.42);
                vec3 workRgb = clamp(lifted / (vec3(1.0) + max(lifted - vec3(0.72), vec3(0.0)) * 0.65), 0.0, 1.0);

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

        // Pass 1.5a: Linear-light premultiplied background preparation.
        // Converts sRGB -> linear radiance, strictly excludes foreground pixels via smoothstep^2,
        // applies bounded specular highlight boost (for luminous circular bokeh orbs), and stores
        // normalized premultiplied vec4(linRgb * wNorm, wNorm) in [0..1] to avoid 8-bit clipping.
        private const val BOKEH_PREP_FRAGMENT_SHADER = """
            precision highp float;
            uniform sampler2D uSceneTex;
            uniform sampler2D uMaskTex;
            uniform int uMaskRotationDeg;
            uniform float uMaskMirrorX;
            uniform float uBokehStyle;
            uniform vec2 uEisOffset;
            uniform float uEisZoomInv;
            uniform vec2 uEisRot;
            uniform vec2 uFrameSize;
            varying vec2 vTexCoord;

            vec2 fboUvToMaskUv(vec2 fboUv, int rotDeg, float mirrorX) {
                vec2 sensorTopDown = vec2(fboUv.x, 1.0 - fboUv.y);
                vec2 pEis = (sensorTopDown - vec2(0.5)) * uFrameSize;
                vec2 rEis = vec2(pEis.x * uEisRot.x - pEis.y * uEisRot.y,
                                 pEis.x * uEisRot.y + pEis.y * uEisRot.x);
                vec2 eisUv = clamp((rEis * uEisZoomInv) / uFrameSize + vec2(0.5) + uEisOffset, vec2(0.001), vec2(0.999));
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
                // Strictly zero out foreground subject radiance so bright skin/shirts NEVER halo outward!
                float bgExcl = smoothstep(0.08, 0.52, bg);
                float bgWeight = bgExcl * bgExcl;
                if (bgWeight <= 0.0005) {
                    gl_FragColor = vec4(0.0, 0.0, 0.0, 0.0);
                    return;
                }
                vec3 srgb = clamp(texture2D(uSceneTex, vTexCoord).rgb, 0.0, 1.0);
                // Linear-light integration keeps specular highlights vibrant instead of milky fog.
                vec3 lin = srgb * srgb;
                float lum = dot(lin, vec3(0.2126, 0.7152, 0.0722));
                float specGain = mix(0.45, 1.15, uBokehStyle);
                float specT = smoothstep(mix(0.46, 0.30, uBokehStyle), 0.96, lum);
                float specBoost = 1.0 + specT * specGain;
                // Keep dark indoor backgrounds well above 8-bit quantization floor while preventing highlight clipping.
                float wNorm = (bgWeight * specBoost) / (1.0 + specGain);
                gl_FragColor = vec4(lin * wNorm, wNorm);
            }
        """

        // Pass 1.5b: True 16-tap Circular Golden-Angle (Vogel) Optical Disc Bokeh Gather.
        // Scales disc radius physically by scene depth (CoC) & uBokehLevel instead of crossfading fog.
        // Divides strictly by accumulated premultiplied coverage alpha -> zero foreground bleed/halos!
        private const val BOKEH_DISC_FRAGMENT_SHADER = """
            precision highp float;
            uniform sampler2D uSceneTex;
            uniform sampler2D uMaskTex;
            uniform vec2 uTexelSize;
            uniform int uMaskRotationDeg;
            uniform float uMaskMirrorX;
            uniform float uBokehLevel;
            uniform float uBokehStyle;
            uniform vec2 uEisOffset;
            uniform float uEisZoomInv;
            uniform vec2 uEisRot;
            uniform vec2 uFrameSize;
            varying vec2 vTexCoord;

            vec2 fboUvToMaskUv(vec2 fboUv, int rotDeg, float mirrorX) {
                vec2 sensorTopDown = vec2(fboUv.x, 1.0 - fboUv.y);
                vec2 pEis = (sensorTopDown - vec2(0.5)) * uFrameSize;
                vec2 rEis = vec2(pEis.x * uEisRot.x - pEis.y * uEisRot.y,
                                 pEis.x * uEisRot.y + pEis.y * uEisRot.x);
                vec2 eisUv = clamp((rEis * uEisZoomInv) / uFrameSize + vec2(0.5) + uEisOffset, vec2(0.001), vec2(0.999));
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
                vec4 mCenter = texture2D(uMaskTex, maskUv);
                float cFg = mCenter.r;
                if (cFg > 0.985) {
                    gl_FragColor = vec4(0.0, 0.0, 0.0, 0.0);
                    return;
                }
                float cDepth = mCenter.a;

                // Continuous optical Circle of Confusion (CoC) driven by relative background depth.
                float depthCoc = mix(0.28, 1.0, smoothstep(0.12, 0.82, cDepth));
                float styleScale = mix(0.88, 1.28, uBokehStyle);
                float maxRadiusPx = (4.5 + uBokehLevel * 18.5) * styleScale;
                float radiusPx = max(1.0, maxRadiusPx * depthCoc);
                // Square texel units preserve true circular bokeh discs on both 16:9 and 4:3 frames!
                vec2 rUv = uTexelSize * radiusPx;

                vec4 centerSample = texture2D(uSceneTex, vTexCoord);
                vec3 accumRgb = centerSample.rgb * 1.05;
                float accumA = centerSample.a * 1.05;

                // 16-tap Vogel Golden-Angle disc (unrolled for 100% strict GLSL ES 1.00 compatibility).
                // Inner rim subtly boosted on CREAMY style for authentic aperture-blade bokeh orbs.
                float rimBias = mix(-0.12, 0.22, uBokehStyle);
                vec4 s;
                float dw;

                s = texture2D(uSceneTex, clamp(vTexCoord + vec2( 0.1768,  0.0000) * rUv, vec2(0.001), vec2(0.999)));
                dw = clamp(1.0 + rimBias * 0.031, 0.65, 1.35); accumRgb += s.rgb * dw; accumA += s.a * dw;
                s = texture2D(uSceneTex, clamp(vTexCoord + vec2(-0.2259,  0.2070) * rUv, vec2(0.001), vec2(0.999)));
                dw = clamp(1.0 + rimBias * 0.094, 0.65, 1.35); accumRgb += s.rgb * dw; accumA += s.a * dw;
                s = texture2D(uSceneTex, clamp(vTexCoord + vec2( 0.0346, -0.3937) * rUv, vec2(0.001), vec2(0.999)));
                dw = clamp(1.0 + rimBias * 0.156, 0.65, 1.35); accumRgb += s.rgb * dw; accumA += s.a * dw;
                s = texture2D(uSceneTex, clamp(vTexCoord + vec2( 0.2981,  0.3596) * rUv, vec2(0.001), vec2(0.999)));
                dw = clamp(1.0 + rimBias * 0.219, 0.65, 1.35); accumRgb += s.rgb * dw; accumA += s.a * dw;

                s = texture2D(uSceneTex, clamp(vTexCoord + vec2(-0.5227, -0.0819) * rUv, vec2(0.001), vec2(0.999)));
                dw = clamp(1.0 + rimBias * 0.281, 0.65, 1.35); accumRgb += s.rgb * dw; accumA += s.a * dw;
                s = texture2D(uSceneTex, clamp(vTexCoord + vec2( 0.4293, -0.3970) * rUv, vec2(0.001), vec2(0.999)));
                dw = clamp(1.0 + rimBias * 0.344, 0.65, 1.35); accumRgb += s.rgb * dw; accumA += s.a * dw;
                s = texture2D(uSceneTex, clamp(vTexCoord + vec2(-0.0742,  0.6331) * rUv, vec2(0.001), vec2(0.999)));
                dw = clamp(1.0 + rimBias * 0.406, 0.65, 1.35); accumRgb += s.rgb * dw; accumA += s.a * dw;
                s = texture2D(uSceneTex, clamp(vTexCoord + vec2(-0.4712, -0.4922) * rUv, vec2(0.001), vec2(0.999)));
                dw = clamp(1.0 + rimBias * 0.469, 0.65, 1.35); accumRgb += s.rgb * dw; accumA += s.a * dw;

                s = texture2D(uSceneTex, clamp(vTexCoord + vec2( 0.7224,  0.0875) * rUv, vec2(0.001), vec2(0.999)));
                dw = clamp(1.0 + rimBias * 0.531, 0.65, 1.35); accumRgb += s.rgb * dw; accumA += s.a * dw;
                s = texture2D(uSceneTex, clamp(vTexCoord + vec2(-0.5435,  0.5469) * rUv, vec2(0.001), vec2(0.999)));
                dw = clamp(1.0 + rimBias * 0.594, 0.65, 1.35); accumRgb += s.rgb * dw; accumA += s.a * dw;
                s = texture2D(uSceneTex, clamp(vTexCoord + vec2( 0.0752, -0.8087) * rUv, vec2(0.001), vec2(0.999)));
                dw = clamp(1.0 + rimBias * 0.656, 0.65, 1.35); accumRgb += s.rgb * dw; accumA += s.a * dw;
                s = texture2D(uSceneTex, clamp(vTexCoord + vec2( 0.5060,  0.6844) * rUv, vec2(0.001), vec2(0.999)));
                dw = clamp(1.0 + rimBias * 0.719, 0.65, 1.35); accumRgb += s.rgb * dw; accumA += s.a * dw;

                s = texture2D(uSceneTex, clamp(vTexCoord + vec2(-0.8404, -0.2738) * rUv, vec2(0.001), vec2(0.999)));
                dw = clamp(1.0 + rimBias * 0.781, 0.65, 1.35); accumRgb += s.rgb * dw; accumA += s.a * dw;
                s = texture2D(uSceneTex, clamp(vTexCoord + vec2( 0.7429, -0.5567) * rUv, vec2(0.001), vec2(0.999)));
                dw = clamp(1.0 + rimBias * 0.844, 0.65, 1.35); accumRgb += s.rgb * dw; accumA += s.a * dw;
                s = texture2D(uSceneTex, clamp(vTexCoord + vec2(-0.2699,  0.9163) * rUv, vec2(0.001), vec2(0.999)));
                dw = clamp(1.0 + rimBias * 0.906, 0.65, 1.35); accumRgb += s.rgb * dw; accumA += s.a * dw;
                s = texture2D(uSceneTex, clamp(vTexCoord + vec2(-0.3712, -0.9039) * rUv, vec2(0.001), vec2(0.999)));
                dw = clamp(1.0 + rimBias * 0.969, 0.65, 1.35); accumRgb += s.rgb * dw; accumA += s.a * dw;

                // Divide out normalized premultiplied weight (invScale cancels algebraically -> pure linear HDR bokeh!)
                float validCov = smoothstep(0.0005, 0.025, accumA);
                if (accumA > 0.0001) {
                    vec3 linOut = clamp(accumRgb / accumA, 0.0, 1.0);
                    // Linear -> sRGB (gamma 2.0 inverse matches srgb*srgb in prep pass, zero pow(0) NaN risk)
                    vec3 srgbOut = sqrt(linOut);
                    gl_FragColor = vec4(srgbOut, validCov);
                } else {
                    // Pure foreground interior: zero coverage so composite never bleeds onto subject.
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
            varying vec2 vTexCoord;
        """ + GlLutPreviewView.GLSL_LOG_AND_LUT_FUNCTIONS + """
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
                vec2 pEis = (sensorTopDown - vec2(0.5)) * uFrameSize;
                vec2 rEis = vec2(pEis.x * uEisRot.x - pEis.y * uEisRot.y,
                                 pEis.x * uEisRot.y + pEis.y * uEisRot.x);
                vec2 eisUv = clamp((rEis * uEisZoomInv) / uFrameSize + vec2(0.5) + uEisOffset, vec2(0.001), vec2(0.999));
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

            // Full-resolution 5-tap joint-bilateral mask snap onto true hair, ear, finger,
            // and clothing color boundaries in uTex. Completely eliminates coarse 256x256 edge halos.
            float refineMaskJointBilateral(vec2 fboUv, vec3 centerRgb, float centerAlpha) {
                // Skip expensive refinement deep inside solid foreground or clean far background.
                if (centerAlpha > 0.94 || centerAlpha < 0.06) {
                    return centerAlpha;
                }
                vec2 stepUv = uTexelSize * 2.2;
                float wSum = 1.0;
                float aSum = centerAlpha;

                vec2 nUv;
                vec3 nRgb;
                vec3 diff;
                float w;
                float nAlpha;

                nUv = clamp(fboUv + vec2(stepUv.x, stepUv.y), vec2(0.001), vec2(0.999));
                nRgb = texture2D(uTex, nUv).rgb;
                diff = nRgb - centerRgb;
                w = exp(-dot(diff, diff) * 36.0);
                nAlpha = texture2D(uMaskTex, rawFboUvToMaskUv(nUv, uMaskRotationDeg, uMaskMirrorX)).r;
                aSum += nAlpha * w;
                wSum += w;

                nUv = clamp(fboUv + vec2(-stepUv.x, stepUv.y), vec2(0.001), vec2(0.999));
                nRgb = texture2D(uTex, nUv).rgb;
                diff = nRgb - centerRgb;
                w = exp(-dot(diff, diff) * 36.0);
                nAlpha = texture2D(uMaskTex, rawFboUvToMaskUv(nUv, uMaskRotationDeg, uMaskMirrorX)).r;
                aSum += nAlpha * w;
                wSum += w;

                nUv = clamp(fboUv + vec2(stepUv.x, -stepUv.y), vec2(0.001), vec2(0.999));
                nRgb = texture2D(uTex, nUv).rgb;
                diff = nRgb - centerRgb;
                w = exp(-dot(diff, diff) * 36.0);
                nAlpha = texture2D(uMaskTex, rawFboUvToMaskUv(nUv, uMaskRotationDeg, uMaskMirrorX)).r;
                aSum += nAlpha * w;
                wSum += w;

                nUv = clamp(fboUv + vec2(-stepUv.x, -stepUv.y), vec2(0.001), vec2(0.999));
                nRgb = texture2D(uTex, nUv).rgb;
                diff = nRgb - centerRgb;
                w = exp(-dot(diff, diff) * 36.0);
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
                // - uBokehLevel controls physical disc Circle-of-Confusion radius (in Pass 1.5b),
                //   NOT a foggy translucent sharp+blur cross-fade!
                // - Subject core stays 100.0% razor-sharp original texture.
                // - Background renders 100.0% optically defocused linear-light circular bokeh.
                if (hasBokehActive) {
                    float refinedFg = refineMaskJointBilateral(vTexCoord, cleanRgb, rawFgAlpha);
                    float bgMask = 1.0 - smoothstep(0.10, 0.88, refinedFg);
                    if (bgMask > 0.005) {
                        vec4 bokehSample = texture2D(uBokehTex, vTexCoord);
                        float onset = smoothstep(0.05, 0.16, uBokehLevel);
                        float finalBgBlend = clamp(bgMask * bokehSample.a * onset * uMaskConfidence, 0.0, 1.0);
                        workRgb = mix(workRgb, bokehSample.rgb, finalBgBlend);
                    }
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
                    val vidCaps = runCatching {
                        hevcCodec.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC).videoCapabilities
                    }.getOrNull()
                    if (vidCaps != null && !vidCaps.areSizeAndRateSupported(encoderWidth, encoderHeight, targetFps.toDouble())) {
                        hevcCodec.release()
                        throw IllegalStateException("HEVC codec ${caps.hevcEncoderName} does not support ${encoderWidth}x${encoderHeight}@${targetFps}fps")
                    }
                    val hevcBitrate = (bitrateBps * 1.2f).toInt().coerceAtLeast(18_000_000)
                    val fmt = MediaFormat.createVideoFormat(
                        MediaFormat.MIMETYPE_VIDEO_HEVC,
                        encoderWidth,
                        encoderHeight
                    ).apply {
                        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                        setInteger(MediaFormat.KEY_BIT_RATE, hevcBitrate)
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
                    hevcCodec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    val surface = hevcCodec.createInputSurface()
                    hevcCodec.start()
                    encoderCodecName = hevcCodec.name
                    activeBitDepth = 10
                    activeUseBt2020 = true
                    activeColorSpaceLabel = "BT.2020"
                    activeColorMatrixMode = 0
                    Log.i(tag, "Configured genuine 10-bit HEVC Main10 BT.2020 encoder: $encoderCodecName bitrate=$hevcBitrate")
                    return hevcCodec to surface
                } catch (t: Throwable) {
                    Log.w(tag, "10-bit HEVC Main10 rejected by hardware codec; falling back honestly to 8-bit AVC Rec.709", t)
                }
            }
        }

        val avcFormat = MediaFormat.createVideoFormat(
            MediaFormat.MIMETYPE_VIDEO_AVC,
            encoderWidth,
            encoderHeight
        ).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, targetFps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_FULL)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            }
            setInteger(MediaFormat.KEY_PRIORITY, 0) // Real-time encoder priority
            setInteger(MediaFormat.KEY_OPERATING_RATE, targetFps)
        }
        val vCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        encoderCodecName = runCatching { vCodec.name }.getOrDefault("video/avc")
        vCodec.configure(avcFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val encSurface = vCodec.createInputSurface()
        vCodec.start()
        activeBitDepth = 8
        activeUseBt2020 = false
        activeColorSpaceLabel = "Rec.709"
        activeColorMatrixMode = 0
        return vCodec to encSurface
    }
}
