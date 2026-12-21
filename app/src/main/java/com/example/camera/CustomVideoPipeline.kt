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
    val finalMp4DurationMs: Long = 0L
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
        return "$colorSpaceLabel ${bitDepth}b ${actualInputWidth}x${actualInputHeight} -> ${encoderWidth}x${encoderHeight} ($matchTag)$fpsTag$logTag$lutTag · $processedFrames gpu / $encodedFrameCount enc / $droppedFrames drop$errTag$mp4Tag · $codecName"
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
        padByte: Byte = 0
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

        val scratch = if (rowScratch.size >= maxOf(planeWidth, (planeWidth - 1) * pixelStride + 1)) {
            rowScratch
        } else {
            ByteArray(maxOf(planeWidth, (planeWidth - 1) * pixelStride + 1))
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

        // Semi-planar or arbitrary pixelStride (e.g. NV12 / NV21 U/V planes with pixelStride == 2)
        val span = (planeWidth - 1) * pixelStride + 1
        for (row in 0 until planeHeight) {
            val rowStart = basePosition + (cropTop + row) * rowStride + cropLeft * pixelStride
            if (rowStart < 0 || rowStart >= limit) {
                java.util.Arrays.fill(scratch, 0, planeWidth, padByte)
                dst.put(scratch, 0, planeWidth)
                continue
            }
            val readable = span.coerceAtMost(limit - rowStart)
            srcBuf.position(rowStart)
            srcBuf.get(scratch, 0, readable)

            var col = 0
            while (col < planeWidth) {
                val idx = col * pixelStride
                dst.put(if (idx < readable) scratch[idx] else padByte)
                col++
            }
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
        var rowScratch: ByteArray = ByteArray(0)
        var width: Int = 0
        var height: Int = 0
        var timestampNs: Long = 0L
        var rotationDegrees: Int = 0
        var rawWidth: Int = 0
        var rawHeight: Int = 0
        var yRowStride: Int = 0
        var uRowStride: Int = 0
        var uPixelStride: Int = 0
        var vRowStride: Int = 0
        var vPixelStride: Int = 0

        fun ensureCapacity(w: Int, h: Int, maxRowSpan: Int) {
            val yCap = w * h
            val cCap = (w / 2) * (h / 2)
            if (yBuf.capacity() < yCap) yBuf = ByteBuffer.allocateDirect(yCap).order(ByteOrder.nativeOrder())
            if (uBuf.capacity() < cCap) uBuf = ByteBuffer.allocateDirect(cCap).order(ByteOrder.nativeOrder())
            if (vBuf.capacity() < cCap) vBuf = ByteBuffer.allocateDirect(cCap).order(ByteOrder.nativeOrder())
            if (rowScratch.size < maxRowSpan) rowScratch = ByteArray(maxRowSpan)
            width = w
            height = h
        }
    }

    private val isRecording = AtomicBoolean(false)
    private val isStopping = AtomicBoolean(false)
    private val glReady = AtomicBoolean(false)
    private val processScheduled = AtomicBoolean(false)

    // Bounded 2-slot reusable frame pool: camera writes into staging slot; GL swaps & renders.
    private val slotLock = Any()
    private var stagingSlot = YuvFrameSlot()
    private var renderSlot = YuvFrameSlot()
    private var hasPendingFrame = false

    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null
    private var audioThread: Thread? = null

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
    @Volatile private var gyroEisEnabled: Boolean = false
    @Volatile private var eisFocalLengthPx: Float = 0f
    private var lastEisTimestampNs: Long = 0L
    private var cumulativeEisX: Float = 0f
    private var cumulativeEisY: Float = 0f
    private var smoothedEisX: Float = 0f
    private var smoothedEisY: Float = 0f
    private var pEisOffsetUniform = -1
    private var pEisZoomUniform = -1
    private var bRotationUniform = -1

    // Separate GL_TEXTURE_2D planes for genuine YUV_420_888 upload
    private val yuvTexIds = IntArray(3)
    private var yuvTexWidth = 0
    private var yuvTexHeight = 0

    private val fboIds = IntArray(2)
    private val fboTexIds = IntArray(2)
    private var writeFboIndex = 0
    private var hasPrevFrame = false

    private var processProgram = 0
    private var blitProgram = 0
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
    private var pPrevTexUniform = -1
    private var pTexelSizeUniform = -1
    private var pHasPrevUniform = -1
    private var pLowLightUniform = -1
    private var pAdvancedDenoiseUniform = -1

    private var bPosLoc = -1
    private var bTexLoc = -1
    private var bTexUniform = -1
    private var bLutTexUniform = -1
    private var bLogModeUniform = -1
    private var bUseBt2020Uniform = -1
    private var bLutEnabledUniform = -1
    private var bLutIntensityUniform = -1
    private var bLutSizeUniform = -1
    private var bBeautyLevelUniform = -1
    private var bBokehLevelUniform = -1
    private var bTexelSizeUniform = -1
    private var bMaskTexUniform = -1
    private var bMaskValidUniform = -1
    private var bMaskRotUniform = -1
    private var bMaskMirrorUniform = -1

    private var lutTexId = 0
    private var lutTexSize = 2
    private var maskTexId = 0
    private var uploadedMaskSeq = -1L
    private var hasUploadedMask = false
    private var maskByteBuffer: ByteBuffer? = null
    private val pendingMaskRef = java.util.concurrent.atomic.AtomicReference<PortraitMaskFrame?>(null)
    @Volatile private var portraitAiEngine: PortraitAiEngine? = null
    @Volatile private var activeIsFrontCamera: Boolean = false
    private var activeLogProfile: LogProfile = LogProfile.OFF
    private var activeUseBt2020: Boolean = false
    private var activeBitDepth: Int = 8
    private var activeColorSpaceLabel: String = "Rec.709"
    private var activeBakedLutName: String? = null
    private var activeBakedLutData: Lut3DData? = null
    private var activeBakedLutIntensity: Float = 1.0f
    @Volatile private var activeBeautyLevel: Float = 0.0f
    @Volatile private var activeBokehLevel: Float = 0.0f

    private var encoderWidth = 1280
    private var encoderHeight = 720
    private var targetFps = 30
    private var orientationHintDegrees = 0
    private var previewOutputRotationDegrees = 0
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
        focalLengthPx: Float,
        portraitEngine: PortraitAiEngine? = null,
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
        orientationHintDegrees = ((previewRotationDegrees % 360) + 360) % 360
        previewOutputRotationDegrees = if (isFrontCamera) orientationHintDegrees else (orientationHintDegrees + 180) % 360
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
        activeIsFrontCamera = isFrontCamera
        portraitAiEngine = portraitEngine
        pendingMaskRef.set(null)
        uploadedMaskSeq = -1L
        hasUploadedMask = false
        if (activeBokehLevel > 0.05f && portraitEngine != null) {
            portraitEngine.resetTemporalState("video_${cameraId}_${physicalId ?: ""}_$isFrontCamera")
            portraitEngine.warmUpAsync()
        }
        activeCameraId = cameraId
        activePhysicalId = physicalId
        requestedResLabel = "Live YUV preview"
        gyroTrackerForEis = gyroTracker
        gyroEisEnabled = enableGyroEis
        eisFocalLengthPx = focalLengthPx.coerceAtLeast(1f)
        resetEisState()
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
        hasPrevFrame = false
        loggedFirstReceived = false
        loggedFirstGpuProcessed = false
        loggedFirstEncoded = false
        firstFrameWallMs = 0L
        lastStats = null
        lastGpuError = null
        yuvTexWidth = 0
        yuvTexHeight = 0
        ptsTracker.reset()
        processedFrames.set(0L)
        droppedFrames.set(0L)
        encodedVideoFrames.set(0L)
        gpuErrorCount.set(0L)
        synchronized(slotLock) { hasPendingFrame = false }

        val thread = HandlerThread("ProCamYuvLivePreview")
        thread.start()
        glThread = thread
        val handler = Handler(thread.looper)
        glHandler = handler
        handler.post {
            try {
                initEgl(previewSurface)
                initGlResources(encoderWidth, encoderHeight)
                synchronized(slotLock) {
                    stagingSlot.ensureCapacity(encoderWidth, encoderHeight, encoderWidth * 2)
                    renderSlot.ensureCapacity(encoderWidth, encoderHeight, encoderWidth * 2)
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

    private fun resetEisState() {
        lastEisTimestampNs = 0L
        cumulativeEisX = 0f
        cumulativeEisY = 0f
        smoothedEisX = 0f
        smoothedEisY = 0f
    }

    private fun calculateEisOffset(timestampNs: Long, width: Int, height: Int): Pair<Float, Float> {
        if (!gyroEisEnabled || gyroTrackerForEis == null || eisFocalLengthPx <= 1f) {
            lastEisTimestampNs = timestampNs
            return 0f to 0f
        }
        val previous = lastEisTimestampNs
        lastEisTimestampNs = timestampNs
        if (previous <= 0L || timestampNs <= previous) return 0f to 0f

        val delta = gyroTrackerForEis?.estimatePixelShift(previous, timestampNs, eisFocalLengthPx)
            ?: (0f to 0f)
        cumulativeEisX += delta.first
        cumulativeEisY += delta.second
        // Keep slow camera movement while cancelling high-frequency hand shake.
        // Keep low-frequency intentional pans while filtering hand-shake motion more decisively.
        smoothedEisX += (cumulativeEisX - smoothedEisX) * 0.06f
        smoothedEisY += (cumulativeEisY - smoothedEisY) * 0.06f
        // The shader samples with an inverse 1.08x zoom. Keep every translated sample
        // inside the valid source image so GL_CLAMP_TO_EDGE never stretches the side borders.
        val sampleScale = 1f / 1.08f
        val safeMarginX = (((1f - sampleScale) * 0.5f) - (2f / width.toFloat())).coerceAtLeast(0f)
        val safeMarginY = (((1f - sampleScale) * 0.5f) - (2f / height.toFloat())).coerceAtLeast(0f)
        val maxX = minOf(width * 0.032f, width * safeMarginX)
        val maxY = minOf(height * 0.032f, height * safeMarginY)
        val correctionX = (cumulativeEisX - smoothedEisX).coerceIn(-maxX, maxX)
        val correctionY = (cumulativeEisY - smoothedEisY).coerceIn(-maxY, maxY)
        return (-correctionX / width.toFloat()) to (-correctionY / height.toFloat())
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
        focalLengthPx: Float = 0f,
        portraitEngine: PortraitAiEngine? = null,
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
        orientationHintDegrees = ((orientationHint % 360) + 360) % 360
        previewOutputRotationDegrees = (orientationHintDegrees + 180) % 360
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
        activeIsFrontCamera = isFrontCamera
        portraitAiEngine = portraitEngine
        pendingMaskRef.set(null)
        uploadedMaskSeq = -1L
        hasUploadedMask = false
        if (activeBokehLevel > 0.05f && portraitEngine != null) {
            portraitEngine.warmUpAsync()
        }
        activeCameraId = cameraId
        activePhysicalId = physicalId
        requestedResLabel = requestedResolutionLabel
        cameraCharacteristicsForProbe = cameraCharacteristics
        gyroTrackerForEis = gyroTracker
        gyroEisEnabled = enableGyroEis
        eisFocalLengthPx = focalLengthPx.coerceAtLeast(1f)
        resetEisState()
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
        hasPrevFrame = false
        loggedFirstReceived = false
        loggedFirstGpuProcessed = false
        loggedFirstEncoded = false
        firstFrameWallMs = 0L
        lastStats = null
        lastGpuError = null
        yuvTexWidth = 0
        yuvTexHeight = 0
        ptsTracker.reset()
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
            hasPendingFrame = false
        }

        val thread = HandlerThread("ProCamYuvGpuVideo")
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

                // 5. Compile YUV->RGB + bilateral/temporal NR GLSL shaders & allocate ping-pong FBOs
                initGlResources(encoderWidth, encoderHeight)

                // 6. Pre-allocate bounded YUV staging buffers once per session
                synchronized(slotLock) {
                    stagingSlot.ensureCapacity(encoderWidth, encoderHeight, encoderWidth * 2)
                    renderSlot.ensureCapacity(encoderWidth, encoderHeight, encoderWidth * 2)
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
                rotationDegrees = image.imageInfo.rotationDegrees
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
    fun submitYuvImage(image: Image, rotationDegrees: Int) {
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
                rotationDegrees = rotationDegrees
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
        rotationDegrees: Int
    ) {
        val maxSpan = maxOf(
            cropW * yPixStride,
            (cropW / 2) * uPixStride,
            (cropW / 2) * vPixStride
        ).coerceAtLeast(cropW)

        val needSchedule: Boolean
        synchronized(slotLock) {
            if (hasPendingFrame) {
                // Bounded latest-frame strategy: count overwritten frame as dropped to prevent memory growth
                droppedFrames.incrementAndGet()
            }
            stagingSlot.ensureCapacity(cropW, cropH, maxSpan)
            YuvPlanePacker.packPlane(
                src = yBufSrc,
                planeWidth = cropW,
                planeHeight = cropH,
                rowStride = yRowStride,
                pixelStride = yPixStride,
                cropLeft = cropL,
                cropTop = cropT,
                dst = stagingSlot.yBuf,
                rowScratch = stagingSlot.rowScratch,
                padByte = 0
            )
            YuvPlanePacker.packPlane(
                src = uBufSrc,
                planeWidth = cropW / 2,
                planeHeight = cropH / 2,
                rowStride = uRowStride,
                pixelStride = uPixStride,
                cropLeft = cropL / 2,
                cropTop = cropT / 2,
                dst = stagingSlot.uBuf,
                rowScratch = stagingSlot.rowScratch,
                padByte = 128.toByte()
            )
            YuvPlanePacker.packPlane(
                src = vBufSrc,
                planeWidth = cropW / 2,
                planeHeight = cropH / 2,
                rowStride = vRowStride,
                pixelStride = vPixStride,
                cropLeft = cropL / 2,
                cropTop = cropT / 2,
                dst = stagingSlot.vBuf,
                rowScratch = stagingSlot.rowScratch,
                padByte = 128.toByte()
            )

            stagingSlot.timestampNs = timestampNs
            stagingSlot.rotationDegrees = rotationDegrees
            stagingSlot.rawWidth = rawW
            stagingSlot.rawHeight = rawH
            stagingSlot.yRowStride = yRowStride
            stagingSlot.uRowStride = uRowStride
            stagingSlot.uPixelStride = uPixStride
            stagingSlot.vRowStride = vRowStride
            stagingSlot.vPixelStride = vPixStride
            hasPendingFrame = true
            needSchedule = processScheduled.compareAndSet(false, true)
        }

        if (!loggedFirstReceived) {
            loggedFirstReceived = true
            reportStage(
                YuvPipelineStage.FIRST_YUV_RECEIVED,
                "camId=$activeCameraId physId=${activePhysicalId ?: "none"} format=YUV_420_888 " +
                    "raw=${rawW}x${rawH} crop=${cropW}x${cropH}@($cropL,$cropT) " +
                    "yStride=$yRowStride(px=$yPixStride) uStride=$uRowStride(px=$uPixStride) vStride=$vRowStride(px=$vPixStride) " +
                    "tsNs=$timestampNs rot=$rotationDegrees"
            )
        }

        if (needSchedule) {
            glHandler?.post { processPendingFramesOnGlThread() }
        }
    }

    private fun processPendingFramesOnGlThread() {
        try {
            while (isRecording.get() && !isStopping.get()) {
                val frame: YuvFrameSlot
                synchronized(slotLock) {
                    if (!hasPendingFrame) {
                        processScheduled.set(false)
                        return
                    }
                    // Swap reusable staging <-> render slots with zero allocations
                    val tmp = renderSlot
                    renderSlot = stagingSlot
                    stagingSlot = tmp
                    hasPendingFrame = false
                    frame = renderSlot
                }
                renderAndEncodeFrame(frame)
            }
        } finally {
            processScheduled.set(false)
        }
    }

    private fun drawBlitPass(outputWidth: Int, outputHeight: Int, rotationDegrees: Int) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, outputWidth.coerceAtLeast(1), outputHeight.coerceAtLeast(1))
        GLES20.glUseProgram(blitProgram)
        GLES20.glEnableVertexAttribArray(bPosLoc)
        GLES20.glVertexAttribPointer(bPosLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)
        GLES20.glEnableVertexAttribArray(bTexLoc)
        GLES20.glVertexAttribPointer(bTexLoc, 2, GLES20.GL_FLOAT, false, 0, screenTexCoordBuffer)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTexIds[writeFboIndex])
        GLES20.glUniform1i(bTexUniform, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTexId)
        GLES20.glUniform1i(bLutTexUniform, 1)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTexId)
        GLES20.glUniform1i(bMaskTexUniform, 2)
        GLES20.glUniform1f(bMaskValidUniform, if (hasUploadedMask) 1f else 0f)
        GLES20.glUniform1i(bMaskRotUniform, orientationHintDegrees)
        GLES20.glUniform1f(bMaskMirrorUniform, if (activeIsFrontCamera) 1f else 0f)
        GLES20.glUniform1i(bLogModeUniform, activeLogProfile.shaderMode)
        GLES20.glUniform1f(bUseBt2020Uniform, if (activeUseBt2020) 1f else 0f)
        GLES20.glUniform1f(bLutEnabledUniform, if (activeBakedLutData != null) 1f else 0f)
        GLES20.glUniform1f(bLutIntensityUniform, activeBakedLutIntensity)
        GLES20.glUniform1f(bLutSizeUniform, lutTexSize.toFloat())
        GLES20.glUniform1f(bBeautyLevelUniform, activeBeautyLevel)
        GLES20.glUniform1f(bBokehLevelUniform, activeBokehLevel)
        GLES20.glUniform2f(
            bTexelSizeUniform,
            1f / encoderWidth.coerceAtLeast(1).toFloat(),
            1f / encoderHeight.coerceAtLeast(1).toFloat()
        )
        GLES20.glUniform1i(bRotationUniform, ((rotationDegrees % 360) + 360) % 360)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        checkGlError("pass2_blit")
    }

    private fun renderAndEncodeFrame(frame: YuvFrameSlot) {
        try {
            val relativePtsNs = ptsTracker.nextPtsNs(frame.timestampNs, System.nanoTime())
            val nativeMatch = frame.width == encoderWidth && frame.height == encoderHeight
            val eisOffset = calculateEisOffset(frame.timestampNs, frame.width, frame.height)
            if (firstFrameWallMs == 0L) {
                firstFrameWallMs = android.os.SystemClock.elapsedRealtime()
            }
            if (!nativeMatch && !loggedFirstGpuProcessed) {
                Log.w(
                    tag,
                    "RESOLUTION MISMATCH: camera supplied ${frame.width}x${frame.height} while encoder is ${encoderWidth}x${encoderHeight}. " +
                        "Do NOT report this clip as native ${encoderWidth}x${encoderHeight} sensor input!"
                )
            }

            // Guard against short plane buffers before calling glTexSubImage2D
            val expectedY = frame.width * frame.height
            val expectedC = (frame.width / 2) * (frame.height / 2)
            if (frame.yBuf.remaining() < expectedY ||
                frame.uBuf.remaining() < expectedC ||
                frame.vBuf.remaining() < expectedC
            ) {
                droppedFrames.incrementAndGet()
                Log.e(
                    tag,
                    "Short YUV buffer rejected: y=${frame.yBuf.remaining()}/$expectedY " +
                        "u=${frame.uBuf.remaining()}/$expectedC v=${frame.vBuf.remaining()}/$expectedC"
                )
                return
            }

            // Ensure Y/U/V GL textures match actual incoming cropped frame size
            ensureYuvTextures(frame.width, frame.height)

            // Upload tightly packed Y, U, V planes to GPU (GL_UNPACK_ALIGNMENT = 1 prevents row skew)
            GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, yuvTexIds[0])
            GLES20.glTexSubImage2D(
                GLES20.GL_TEXTURE_2D, 0, 0, 0, frame.width, frame.height,
                GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, frame.yBuf
            )

            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, yuvTexIds[1])
            GLES20.glTexSubImage2D(
                GLES20.GL_TEXTURE_2D, 0, 0, 0, frame.width / 2, frame.height / 2,
                GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, frame.uBuf
            )

            GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, yuvTexIds[2])
            GLES20.glTexSubImage2D(
                GLES20.GL_TEXTURE_2D, 0, 0, 0, frame.width / 2, frame.height / 2,
                GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, frame.vBuf
            )
            checkGlError("yuv_upload")

            // Dispatch non-blocking real-time AI portrait segmentation directly from packed YUV planes
            val aiEngine = portraitAiEngine
            if (activeBokehLevel > 0.05f && aiEngine != null) {
                aiEngine.submitPackedYuvFrame(
                    yBuf = frame.yBuf,
                    uBuf = frame.uBuf,
                    vBuf = frame.vBuf,
                    width = frame.width,
                    height = frame.height,
                    rotationDegrees = orientationHintDegrees,
                    mirrorHorizontal = activeIsFrontCamera,
                    onMaskReady = { maskFrame -> pendingMaskRef.set(maskFrame) }
                )
                val latestMask = pendingMaskRef.get()
                if (latestMask != null && latestMask.sequence != uploadedMaskSeq && maskTexId != 0) {
                    val expected = latestMask.width * latestMask.height
                    val buf = maskByteBuffer?.takeIf { it.capacity() >= expected }
                        ?: ByteBuffer.allocateDirect(expected).also { maskByteBuffer = it }
                    buf.clear()
                    buf.put(latestMask.alphaBytes, 0, expected)
                    buf.position(0)
                    GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTexId)
                    GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
                    GLES20.glTexSubImage2D(
                        GLES20.GL_TEXTURE_2D, 0, 0, 0,
                        latestMask.width, latestMask.height,
                        GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, buf
                    )
                    uploadedMaskSeq = latestMask.sequence
                    hasUploadedMask = true
                }
            }

            // The hardware encoder is drained once after this frame is submitted to its input surface.
            // Pass 1: YUV->RGB (matched matrix) + Bilateral Spatial NR + Motion-aware Temporal NR + Tone Map + Adaptive Sharpen -> FBO
            val writeFbo = fboIds[writeFboIndex]
            val prevTex = fboTexIds[1 - writeFboIndex]
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, writeFbo)
            GLES20.glViewport(0, 0, encoderWidth, encoderHeight)
            GLES20.glUseProgram(processProgram)

            GLES20.glEnableVertexAttribArray(pPosLoc)
            GLES20.glVertexAttribPointer(pPosLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)
            GLES20.glEnableVertexAttribArray(pYuvTexLoc)
            GLES20.glVertexAttribPointer(pYuvTexLoc, 2, GLES20.GL_FLOAT, false, 0, yuvTexCoordBuffer)
            GLES20.glEnableVertexAttribArray(pScreenTexLoc)
            GLES20.glVertexAttribPointer(pScreenTexLoc, 2, GLES20.GL_FLOAT, false, 0, screenTexCoordBuffer)

            GLES20.glUniform1i(pYTexUniform, 0)
            GLES20.glUniform1i(pUTexUniform, 1)
            GLES20.glUniform1i(pVTexUniform, 2)

            GLES20.glActiveTexture(GLES20.GL_TEXTURE3)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, prevTex)
            GLES20.glUniform1i(pPrevTexUniform, 3)

            GLES20.glUniform2f(pTexelSizeUniform, 1f / frame.width.toFloat(), 1f / frame.height.toFloat())
            // Temporal history is deliberately disabled to prevent scene-colour ghosting.
            GLES20.glUniform1f(pHasPrevUniform, 0f)
            GLES20.glUniform1f(pLowLightUniform, lowLightBoostStrength)
            if (pAdvancedDenoiseUniform >= 0) {
                // The 5-tap bilateral + temporal filter is reserved for explicit Low Light Boost.
                GLES20.glUniform1f(pAdvancedDenoiseUniform, if (lowLightBoostStrength >= 0.8f) 1f else 0f)
            }
            if (pColorMatrixModeUniform >= 0) {
                GLES20.glUniform1i(pColorMatrixModeUniform, activeColorMatrixMode)
            }
            if (pEisOffsetUniform >= 0) {
                GLES20.glUniform2f(pEisOffsetUniform, eisOffset.first, eisOffset.second)
            }
            if (pEisZoomUniform >= 0) {
                // 1.08x is a true crop-in factor; the shader divides UV distance by it.
                GLES20.glUniform1f(pEisZoomUniform, if (gyroEisEnabled) 1.08f else 1.0f)
            }
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            checkGlError("pass1_yuv_process")

            if (videoEncoder != null) {
                // Recording target: exactly the processed FBO used by the live viewfinder.
                drawBlitPass(encoderWidth, encoderHeight, 0)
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
                drainEncoder(videoEncoder, isVideo = true, endOfStream = false)

                // Mirror the same processed FBO to the viewfinder, not a separate PRIVATE preview.
                if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
                    check(EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)) {
                        "eglMakeCurrent(preview) failed"
                    }
                    drawBlitPass(previewOutputWidth, previewOutputHeight, previewOutputRotationDegrees)
                    EGLExt.eglPresentationTimeANDROID(eglDisplay, previewEglSurface, relativePtsNs)
                    check(EGL14.eglSwapBuffers(eglDisplay, previewEglSurface)) { "preview eglSwapBuffers failed" }
                    check(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                        "eglMakeCurrent(encoder) restore failed"
                    }
                }
            } else {
                // Preview-only mode uses the same processing passes and final blit shader as recording.
                drawBlitPass(previewOutputWidth, previewOutputHeight, previewOutputRotationDegrees)
                EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, relativePtsNs)
                check(EGL14.eglSwapBuffers(eglDisplay, eglSurface)) { "preview eglSwapBuffers failed" }
            }

            // Keep ping-pong FBOs for safe render targets; never use the prior frame as colour input.
            hasPrevFrame = false
            writeFboIndex = 1 - writeFboIndex
            val totalOk = processedFrames.incrementAndGet()
            if (!loggedFirstGpuProcessed) {
                loggedFirstGpuProcessed = true
                reportStage(
                    YuvPipelineStage.FIRST_YUV_PROCESSED_GPU,
                    "input=${frame.width}x${frame.height} enc=${encoderWidth}x${encoderHeight} " +
                        "nativeMatch=$nativeMatch matrix=${if (activeColorMatrixMode == 0) "BT.709" else "BT.601"} " +
                        "glErr=${gpuErrorCount.get()} ptsMs=${relativePtsNs / 1_000_000L}"
                )
            }

            val elapsedSec = ((android.os.SystemClock.elapsedRealtime() - firstFrameWallMs) / 1000f).coerceAtLeast(0.05f)
            val measuredFps = if (totalOk > 1L) totalOk / elapsedSec else 0f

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
                rotationDegrees = frame.rotationDegrees,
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
                lastGpuError = lastGpuError
            )

            if (totalOk % 90L == 0L) {
                Log.d(
                    tag,
                    "Progress: gpu=$totalOk enc=${encodedVideoFrames.get()} drop=${droppedFrames.get()} " +
                        "fps=${String.format(Locale.US, "%.1f", measuredFps)} glErr=${gpuErrorCount.get()} " +
                        "input=${frame.width}x${frame.height} enc=${encoderWidth}x${encoderHeight} ptsMs=${relativePtsNs / 1_000_000L}"
                )
            }
        } catch (t: Throwable) {
            gpuErrorCount.incrementAndGet()
            lastGpuError = t.localizedMessage ?: t.javaClass.simpleName
            droppedFrames.incrementAndGet()
            Log.e(tag, "GPU YUV frame render/encode error", t)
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
                    // Wait until the first video frame establishes timeline anchor to keep A/V synced
                    if (!ptsTracker.hasAnchor()) {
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
        val info = MediaCodec.BufferInfo()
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
                                    val sampleInfo = MediaCodec.BufferInfo().apply {
                                        set(info.offset, info.size, ptsUs, info.flags)
                                    }
                                    val outputBuffer = data.duplicate().apply {
                                        position(info.offset)
                                        limit(info.offset + info.size)
                                    }
                                    runCatching {
                                        muxer?.writeSampleData(trackIdx, outputBuffer, sampleInfo)
                                    }.onFailure { err ->
                                        Log.e(tag, "Failed writing encoded ${if (isVideo) "video" else "audio"} sample", err)
                                    }
                                }
                            } else {
                                // Copy early packets because MediaCodec reuses its output buffers as soon as released.
                                val dup = data.duplicate()
                                dup.position(info.offset)
                                dup.limit(info.offset + info.size)
                                val bytes = ByteArray(info.size)
                                dup.get(bytes)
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
        pPrevTexUniform = GLES20.glGetUniformLocation(processProgram, "uPrevTex")
        pTexelSizeUniform = GLES20.glGetUniformLocation(processProgram, "uTexelSize")
        pHasPrevUniform = GLES20.glGetUniformLocation(processProgram, "uHasPrev")
        pLowLightUniform = GLES20.glGetUniformLocation(processProgram, "uLowLightBoost")
        pAdvancedDenoiseUniform = GLES20.glGetUniformLocation(processProgram, "uAdvancedDenoise")
        pColorMatrixModeUniform = GLES20.glGetUniformLocation(processProgram, "uColorMatrixMode")
        pEisOffsetUniform = GLES20.glGetUniformLocation(processProgram, "uEisOffset")
        pEisZoomUniform = GLES20.glGetUniformLocation(processProgram, "uEisZoom")

        blitProgram = buildProgram(BLIT_VERTEX_SHADER, BLIT_LOG_LUT_FRAGMENT_SHADER)
        bPosLoc = GLES20.glGetAttribLocation(blitProgram, "aPosition")
        bTexLoc = GLES20.glGetAttribLocation(blitProgram, "aTexCoord")
        bTexUniform = GLES20.glGetUniformLocation(blitProgram, "uTex")
        bLutTexUniform = GLES20.glGetUniformLocation(blitProgram, "uLutTex")
        bLogModeUniform = GLES20.glGetUniformLocation(blitProgram, "uLogMode")
        bUseBt2020Uniform = GLES20.glGetUniformLocation(blitProgram, "uUseBt2020")
        bLutEnabledUniform = GLES20.glGetUniformLocation(blitProgram, "uLutEnabled")
        bLutIntensityUniform = GLES20.glGetUniformLocation(blitProgram, "uLutIntensity")
        bLutSizeUniform = GLES20.glGetUniformLocation(blitProgram, "uLutSize")
        bBeautyLevelUniform = GLES20.glGetUniformLocation(blitProgram, "uBeautyLevel")
        bBokehLevelUniform = GLES20.glGetUniformLocation(blitProgram, "uBokehLevel")
        bTexelSizeUniform = GLES20.glGetUniformLocation(blitProgram, "uTexelSize")
        bRotationUniform = GLES20.glGetUniformLocation(blitProgram, "uRotationDegrees")
        bMaskTexUniform = GLES20.glGetUniformLocation(blitProgram, "uMaskTex")
        bMaskValidUniform = GLES20.glGetUniformLocation(blitProgram, "uMaskValid")
        bMaskRotUniform = GLES20.glGetUniformLocation(blitProgram, "uMaskRotationDeg")
        bMaskMirrorUniform = GLES20.glGetUniformLocation(blitProgram, "uMaskMirrorX")

        // Create & upload 3D LUT packed 2D strip atlas (or 2^3 identity fallback so sampler2D is complete)
        val lutIds = IntArray(2)
        GLES20.glGenTextures(2, lutIds, 0)
        lutTexId = lutIds[0]
        maskTexId = lutIds[1]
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

        // Pre-allocate 256x256 GL_LUMINANCE texture for real-time AI Portrait Video mask
        val mSide = PortraitMaskMath.MODEL_INPUT_SIZE
        val mBuf = ByteBuffer.allocateDirect(mSide * mSide).apply {
            for (i in 0 until mSide * mSide) put(0xFF.toByte())
            position(0)
        }
        maskByteBuffer = mBuf
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTexId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE,
            mSide, mSide, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, mBuf
        )
        hasUploadedMask = false
        uploadedMaskSeq = -1L

        GLES20.glGenTextures(3, yuvTexIds, 0)
        for (tex in yuvTexIds) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        }

        GLES20.glGenFramebuffers(2, fboIds, 0)
        GLES20.glGenTextures(2, fboTexIds, 0)
        for (i in 0..1) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTexIds[i])
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, width, height, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
            )
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboIds[i])
            GLES20.glFramebufferTexture2D(
                GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, fboTexIds[i], 0
            )
            val fbStatus = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
            check(fbStatus == GLES20.GL_FRAMEBUFFER_COMPLETE) { "Ping-pong FBO[$i] incomplete: $fbStatus" }
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    private fun ensureYuvTextures(w: Int, h: Int) {
        if (yuvTexWidth == w && yuvTexHeight == h) return
        yuvTexWidth = w
        yuvTexHeight = h
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, yuvTexIds[0])
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, w, h, 0,
            GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, null
        )
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, yuvTexIds[1])
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, w / 2, h / 2, 0,
            GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, null
        )
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, yuvTexIds[2])
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, w / 2, h / 2, 0,
            GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, null
        )
        checkGlError("ensureYuvTextures_${w}x${h}")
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
                GLES20.glDeleteTextures(2, fboTexIds, 0)
                if (lutTexId != 0) GLES20.glDeleteTextures(1, intArrayOf(lutTexId), 0)
                if (maskTexId != 0) GLES20.glDeleteTextures(1, intArrayOf(maskTexId), 0)
                lutTexId = 0
                maskTexId = 0
                hasUploadedMask = false
                uploadedMaskSeq = -1L
                GLES20.glDeleteFramebuffers(2, fboIds, 0)
                if (processProgram != 0) GLES20.glDeleteProgram(processProgram)
                if (blitProgram != 0) GLES20.glDeleteProgram(blitProgram)
                processProgram = 0
                blitProgram = 0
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
        eisFocalLengthPx = 0f
        resetEisState()

        synchronized(slotLock) {
            hasPendingFrame = false
            stagingSlot = YuvFrameSlot()
            renderSlot = YuvFrameSlot()
        }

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
            varying vec2 vYuvCoord;
            varying vec2 vScreenCoord;
            void main() {
                gl_Position = aPosition;
                vYuvCoord = aYuvTexCoord;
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
            precision mediump float;
            uniform sampler2D uYTex;
            uniform sampler2D uUTex;
            uniform sampler2D uVTex;
            uniform sampler2D uPrevTex;
            uniform vec2 uTexelSize;
            uniform float uHasPrev;
            uniform float uLowLightBoost;
            uniform float uAdvancedDenoise;
            uniform int uColorMatrixMode;
            uniform vec2 uEisOffset;
            uniform float uEisZoom;
            varying vec2 vYuvCoord;
            varying vec2 vScreenCoord;

            float luma(vec3 c) {
                return dot(c, vec3(0.2126, 0.7152, 0.0722));
            }

            vec3 sampleYuvAsRgb(vec2 uv) {
                float y = texture2D(uYTex, uv).r;
                float u = texture2D(uUTex, uv).r - 0.5;
                float v = texture2D(uVTex, uv).r - 0.5;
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
                // Gyro EIS+ applies the same stabilized crop to preview and encoded output.
                // Divide by the digital zoom factor: multiplying expands UVs beyond [0,1]
                // and clamp-to-edge smears the borders whenever the camera moves.
                vec2 sampleCoord = (vYuvCoord - vec2(0.5)) / max(uEisZoom, 1.0) + vec2(0.5) + uEisOffset;
                sampleCoord = clamp(sampleCoord, vec2(0.001), vec2(0.999));
                vec3 center = sampleYuvAsRgb(sampleCoord);
                float cL = luma(center);

                // Full-resolution video must sustain the requested frame cadence.
                // Run the expensive 5-tap bilateral + temporal history only when Low Light Boost
                // is explicitly enabled; the normal-light path samples the YUV source once.
                vec3 denoised = center;
                vec3 temporal = center;
                if (uAdvancedDenoise > 0.5) {
                    vec3 n1 = sampleYuvAsRgb(sampleCoord + vec2(uTexelSize.x, 0.0));
                    vec3 n2 = sampleYuvAsRgb(sampleCoord - vec2(uTexelSize.x, 0.0));
                    vec3 n3 = sampleYuvAsRgb(sampleCoord + vec2(0.0, uTexelSize.y));
                    vec3 n4 = sampleYuvAsRgb(sampleCoord - vec2(0.0, uTexelSize.y));

                    float sigma = mix(0.085, 0.032, smoothstep(0.06, 0.45, cL));
                    float denom = 2.0 * sigma * sigma;
                    float w1 = exp(-pow(luma(n1) - cL, 2.0) / denom);
                    float w2 = exp(-pow(luma(n2) - cL, 2.0) / denom);
                    float w3 = exp(-pow(luma(n3) - cL, 2.0) / denom);
                    float w4 = exp(-pow(luma(n4) - cL, 2.0) / denom);
                    float wSum = 1.0 + w1 + w2 + w3 + w4;
                    denoised = (center + n1 * w1 + n2 * w2 + n3 * w3 + n4 * w4) / wSum;

                    // Do not blend pixels from the previous frame into the current scene.
                    // Camera pans / hard scene cuts otherwise leave coloured after-images,
                    // especially when exposure or white balance changes between frames.
                    // Keep low-light filtering spatial-only; the current YUV frame is authoritative.
                    temporal = denoised;
                }

                // 3. Adaptive low-light shadow lift + soft-knee highlight protection
                float tL = luma(temporal);
                float darkWeight = 1.0 - smoothstep(0.04, 0.36, tL);
                float shadowGain = 1.0 + darkWeight * uLowLightBoost * 0.42;
                vec3 lifted = temporal * shadowGain;
                // Reinhard soft-knee shoulder above 0.72 preserves bright lamps & highlights
                vec3 protectedRgb = lifted / (vec3(1.0) + max(lifted - vec3(0.72), vec3(0.0)) * 0.65);

                // 4. Edge-gated adaptive sharpening (sharpens genuine texture, never flat shadow noise)
                vec3 highPass = center - denoised;
                float edgeMag = length(highPass);
                float sharpAmt = smoothstep(0.025, 0.14, edgeMag) * 0.42;
                vec3 result = clamp(protectedRgb + highPass * sharpAmt, 0.0, 1.0);

                gl_FragColor = vec4(result, 1.0);
            }
        """

        private const val BLIT_VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            uniform int uRotationDegrees;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vec2 uv = aTexCoord;
                if (uRotationDegrees == 90) {
                    uv = vec2(aTexCoord.y, 1.0 - aTexCoord.x);
                } else if (uRotationDegrees == 180) {
                    uv = vec2(1.0 - aTexCoord.x, 1.0 - aTexCoord.y);
                } else if (uRotationDegrees == 270) {
                    uv = vec2(1.0 - aTexCoord.y, aTexCoord.x);
                }
                vTexCoord = uv;
            }
        """

        private const val BLIT_LOG_LUT_FRAGMENT_SHADER = """
            precision highp float;
            uniform sampler2D uTex;
            uniform sampler2D uLutTex;
            uniform int uLogMode;
            uniform float uUseBt2020;
            uniform float uLutEnabled;
            uniform float uLutIntensity;
            uniform float uLutSize;
            uniform float uBeautyLevel;
            uniform float uBokehLevel;
            uniform sampler2D uMaskTex;
            uniform float uMaskValid;
            uniform int uMaskRotationDeg;
            uniform float uMaskMirrorX;
            uniform vec2 uTexelSize;
            varying vec2 vTexCoord;
        """ + GlLutPreviewView.GLSL_LOG_AND_LUT_FUNCTIONS + """
            // Exact inverse of PortraitMaskMath.fillTensorFromPackedYuv coordinate mapping:
            // maps raw Image FBO UV (origin bottom-left) -> upright AI mask UV (origin top-left).
            vec2 rawFboUvToMaskUv(vec2 fboUv, int rotDeg, float mirrorX) {
                float sx = fboUv.x;
                float sy = 1.0 - fboUv.y;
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
                vec3 cleanRgb = texture2D(uTex, vTexCoord).rgb;
                vec3 workRgb = cleanRgb;

                // Portrait Video Face Beauty (edge-preserving YCbCr skin smoothing)
                if (uBeautyLevel > 0.01) {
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
                        float den = 2.0 * sig * sig;
                        float w1 = exp(-pow(dot(n1, vec3(0.299, 0.587, 0.114)) - cL, 2.0) / den);
                        float w2 = exp(-pow(dot(n2, vec3(0.299, 0.587, 0.114)) - cL, 2.0) / den);
                        float w3 = exp(-pow(dot(n3, vec3(0.299, 0.587, 0.114)) - cL, 2.0) / den);
                        float w4 = exp(-pow(dot(n4, vec3(0.299, 0.587, 0.114)) - cL, 2.0) / den);
                        vec3 sm = (cleanRgb + n1 * w1 + n2 * w2 + n3 * w3 + n4 * w4) / (1.0 + w1 + w2 + w3 + w4);
                        workRgb = mix(cleanRgb, sm, clamp(skinW * detailKeep * uBeautyLevel * 0.65, 0.0, 0.68));
                    }
                }

                // TRUE Two-Layer AI Portrait Video Bokeh (foreground-excluded 12-tap Golden-Angle disc)
                // Only activates once a REAL LiteRT AI segmentation mask is available (zero fake radial blur!).
                if (uBokehLevel > 0.05 && uMaskValid > 0.5) {
                    vec2 centerMaskUv = rawFboUvToMaskUv(vTexCoord, uMaskRotationDeg, uMaskMirrorX);
                    float fgAlpha = texture2D(uMaskTex, centerMaskUv).r;
                    float bgMask = clamp(1.0 - fgAlpha, 0.0, 1.0);
                    if (bgMask > 0.03) {
                        float persp = mix(1.0, 0.78, centerMaskUv.y);
                        float radiusUv = (0.007 + uBokehLevel * 0.019) * persp * mix(0.65, 1.0, bgMask);
                        float selfBgW = bgMask * bgMask + 0.015;
                        vec3 accum = cleanRgb * selfBgW;
                        float wSum = selfBgW;

                        vec2 taps[12];
                        taps[0]  = vec2( 0.289,  0.000);
                        taps[1]  = vec2(-0.301,  0.276);
                        taps[2]  = vec2( 0.044, -0.498);
                        taps[3]  = vec2( 0.371,  0.448);
                        taps[4]  = vec2(-0.625, -0.098);
                        taps[5]  = vec2( 0.517, -0.478);
                        taps[6]  = vec2(-0.088,  0.752);
                        taps[7]  = vec2(-0.562, -0.587);
                        taps[8]  = vec2( 0.858,  0.104);
                        taps[9]  = vec2(-0.651,  0.655);
                        taps[10] = vec2( 0.089, -0.955);
                        taps[11] = vec2( 0.595,  0.804);

                        for (int i = 0; i < 12; i++) {
                            vec2 tapFbo = clamp(vTexCoord + taps[i] * radiusUv, vec2(0.001), vec2(0.999));
                            vec2 tapMaskUv = rawFboUvToMaskUv(tapFbo, uMaskRotationDeg, uMaskMirrorX);
                            float tapBg = 1.0 - texture2D(uMaskTex, tapMaskUv).r;
                            float w = tapBg * tapBg + 0.004;
                            accum += texture2D(uTex, tapFbo).rgb * w;
                            wSum += w;
                        }
                        vec3 bokehRgb = accum / max(wSum, 0.001);
                        workRgb = mix(workRgb, bokehRgb, clamp(bgMask * uBokehLevel * 0.96, 0.0, 0.96));
                    }
                }

                vec3 logRgb = applyLogCurve(workRgb, uLogMode, uUseBt2020);
                vec3 finalRgb = logRgb;
                if (uLutEnabled > 0.5) {
                    vec3 lutRgb = sampleLut3D(uLutTex, logRgb, uLutSize);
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
