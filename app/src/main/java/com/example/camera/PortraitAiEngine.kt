package com.example.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageProxy
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/**
 * Snapshot of a stabilized AI segmentation mask ready for zero-stall GPU texture upload.
 * Carries source frame timestamp, lens key, rotation, and mirror metadata so shaders always
 * sample the mask using the exact coordinate space in which it was computed.
 */
class PortraitMaskFrame(
    val width: Int,
    val height: Int,
    val alphaBytes: ByteArray,
    val sequence: Long,
    val inferenceMs: Float,
    val acceleratorLabel: String,
    val frameTimestampNs: Long = 0L,
    val lensKey: String = "",
    val rotationDegrees: Int = 0,
    val mirrorHorizontal: Boolean = false,
    val maskDepthLaBytes: ByteArray? = null
)

/**
 * Result of Portrait Photo AI processing with honest status reporting so the UI never claims
 * portrait bokeh was applied when segmentation was unavailable or failed.
 */
data class PortraitCaptureResult(
    val bitmap: Bitmap,
    val applied: Boolean,
    val modelUsed: String? = null,
    val acceleratorUsed: String? = null,
    val inferenceMs: Float = 0f,
    val statusMessage: String = ""
)

/**
 * Production On-Device Two-Layer AI Portrait Engine powered by LiteRT 2.3.0 (GPU + CPU/XNNPACK):
 *
 * Pretrained Models (Apache License 2.0, stored uncompressed in app/src/main/assets/):
 * 1. `selfie_segmenter.tflite` (FP16, 256x256, bundled)
 *    - Ultra-fast real-time human segmentation for live Portrait Photo preview & Portrait Video.
 *    - Input: RGB float32 in [0.0, 1.0]. Output: [1, 256, 256, 1] person probability (sigmoid).
 * 2. `selfie_multiclass_256x256.tflite` (FP32, 256x256, 6 classes, optional if present in assets)
 *    - High-precision semantic segmentation for final captured Portrait photographs.
 *    - Input: RGB float32 in [-1.0, 1.0]. Output: [1, 256, 256, 6]
 *      (0=background, 1=hair, 2=body-skin, 3=face-skin, 4=clothes, 5=others).
 *
 * Zero separate model downloads. Zero internet dependency. Zero fake ellipse fallbacks.
 */
class PortraitAiEngine(private val context: Context) : AutoCloseable {

    private val tag = "[PORTRAIT_AI]"

    private val executorDelegate = lazy {
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "ProCamPortraitAi").apply { priority = Thread.NORM_PRIORITY + 1 }
        }
    }
    private val executor get() = executorDelegate.value

    private val isClosed = AtomicBoolean(false)
    private val inferenceInFlight = AtomicBoolean(false)
    private val maskSequence = AtomicLong(0L)

    // Owned strictly by [executor] thread
    private var sharedEnv: Environment? = null
    private var realtimeSession: ModelSession? = null
    private var captureSession: ModelSession? = null
    private var realtimeInitFailed = false
    private var realtimeInitFailCount = 0
    private var realtimeInitLastFailMs = 0L
    private var realtimeGpuDisabled = false
    private var consecutiveNonFiniteRealtime = 0
    private var consecutiveCollapsedRealtime = 0
    private var captureInitFailed = false

    // Double-buffered pending/active YUV frame slots: prevents the GL/ingest thread from
    // overwriting bytes while the LiteRT worker reads them (eliminates torn-frame jitter!).
    private class PendingYuvSlot {
        var y = ByteArray(0)
        var u = ByteArray(0)
        var v = ByteArray(0)
        var uv = ByteArray(0)
        var isSemiPlanar = false
        var isNv21 = false
        var w = 0
        var h = 0
        var rot = 0
        var mirror = false
        var timestampNs = 0L
        var lensKey = ""
        var callback: ((PortraitMaskFrame) -> Unit)? = null
    }

    private val pendingLock = Any()
    private var hasPendingRealtime = false
    private var writeSlot = PendingYuvSlot()
    private var activeSlot = PendingYuvSlot()
    private var pendingRowScratch = ByteArray(0)

    // Reusable zero-GC inference & refinement buffers (lazily allocated strictly on [executor] thread)
    private val side = PortraitMaskMath.MODEL_INPUT_SIZE
    private val pixelCount = side * side
    private val guidedWorkspace by lazy(LazyThreadSafetyMode.NONE) { PortraitMaskMath.GuidedFilterWorkspace(pixelCount) }
    private val inputTensorBuf by lazy(LazyThreadSafetyMode.NONE) { FloatArray(pixelCount * 3) }
    private val guideLumaBuf by lazy(LazyThreadSafetyMode.NONE) { FloatArray(pixelCount) }
    private val rawAlphaBuf by lazy(LazyThreadSafetyMode.NONE) { FloatArray(pixelCount) }
    private val refinedAlphaBuf by lazy(LazyThreadSafetyMode.NONE) { FloatArray(pixelCount) }
    private val hairRefinedBuf by lazy(LazyThreadSafetyMode.NONE) { FloatArray(pixelCount) }
    private val hairWeightBuf by lazy(LazyThreadSafetyMode.NONE) { FloatArray(pixelCount) }
    private val backgroundProbBuf by lazy(LazyThreadSafetyMode.NONE) { FloatArray(pixelCount) }
    private val prevStabilizedBuf by lazy(LazyThreadSafetyMode.NONE) { FloatArray(pixelCount) }
    private val stabilizedBuf by lazy(LazyThreadSafetyMode.NONE) { FloatArray(pixelCount) }
    private val rawDepthBuf by lazy(LazyThreadSafetyMode.NONE) { FloatArray(pixelCount) }
    private val prevDepthBuf by lazy(LazyThreadSafetyMode.NONE) { FloatArray(pixelCount) }
    private val stabilizedDepthBuf by lazy(LazyThreadSafetyMode.NONE) { FloatArray(pixelCount) }

    // Triple-buffered output pools: prevents overwriting a mask while the GL thread uploads it.
    private val outputMaskPool by lazy(LazyThreadSafetyMode.NONE) { Array(3) { ByteArray(pixelCount) } }
    private val outputLaPool by lazy(LazyThreadSafetyMode.NONE) { Array(3) { ByteArray(pixelCount * 2) } }
    private var outputPoolIdx = 0
    private var hasPreviousFrame = false
    private var hasPreviousDepth = false
    private var lastCameraLensKey: String = ""

    @Volatile
    var lastRealtimeAccelerator: String = "Initializing"
        private set

    @Volatile
    var lastCaptureAccelerator: String = "Initializing"
        private set

    @Volatile
    var lastInferenceMs: Float = 0f
        private set

    @Volatile
    var latestMaskFrame: PortraitMaskFrame? = null
        private set

    private class ModelSession(
        val assetName: String,
        val model: CompiledModel,
        val inputs: List<TensorBuffer>,
        val outputs: List<TensorBuffer>,
        val accelerator: Accelerator
    ) : AutoCloseable {
        val label: String
            get() = if (accelerator == Accelerator.GPU) "GPU" else "CPU/XNNPACK"

        fun run(input: FloatArray): FloatArray {
            inputs[0].writeFloat(input)
            model.run(inputs, outputs)
            return outputs[0].readFloat()
        }

        override fun close() {
            (inputs + outputs).forEach { runCatching { it.close() } }
            runCatching { model.close() }
        }
    }

    /**
     * Stages and warms up the real-time segmentation model asynchronously when Portrait Mode opens,
     * so the very first preview frame is instant with zero stutter.
     */
    fun warmUpAsync() {
        if (isClosed.get()) return
        executor.execute {
            // Allow retrying after a transient failure when the user re-enters Portrait Mode or switches lens.
            if (realtimeSession == null && realtimeInitFailed && realtimeInitFailCount >= 3) {
                realtimeInitFailCount = 0
                realtimeInitFailed = false
                realtimeInitLastFailMs = 0L
            }
            runCatching { ensureRealtimeSession() }
                .onFailure { Log.e(tag, "Portrait real-time warm-up failed", it) }
        }
    }

    /**
     * Resets temporal stabilization history (call when switching front/rear lens or leaving Portrait Mode).
     */
    fun resetTemporalState(lensKey: String = "") {
        executor.execute {
            hasPreviousFrame = false
            hasPreviousDepth = false
            lastCameraLensKey = lensKey
            latestMaskFrame = null
        }
    }

    /**
     * Resets temporal stabilization history only when the camera/lens identity actually changes.
     * Preserves the warm mask across preview-to-recording and recording-to-preview handoffs on
     * the same lens so Portrait Video blur never flickers or blanks out on shutter press.
     */
    fun resetTemporalStateIfLensChanged(lensKey: String) {
        executor.execute {
            if (lensKey.isNotEmpty() && lensKey == lastCameraLensKey) return@execute
            hasPreviousFrame = false
            hasPreviousDepth = false
            lastCameraLensKey = lensKey
            latestMaskFrame = null
        }
    }

    /**
     * Releases the heavy multi-class capture session after idle periods while keeping the tiny
     * 249 KB real-time session hot for fast portrait switching.
     */
    fun trimCaptureMemory() {
        if (isClosed.get()) return
        executor.execute {
            captureSession?.close()
            captureSession = null
        }
    }

    /**
     * Non-blocking entry point for CameraX Portrait Photo `ImageAnalysis` YUV_420_888 frames.
     * Always updates the single latest pending slot (never drops the newest frame just because an
     * earlier inference is finishing) and ALWAYS closes [image].
     */
    fun submitPreviewImageProxy(
        image: ImageProxy,
        mirrorHorizontal: Boolean,
        lensKey: String,
        onMaskReady: (PortraitMaskFrame) -> Unit
    ) {
        try {
            if (isClosed.get()) return
            if (image.format != ImageFormat.YUV_420_888 || image.planes.size < 3) return

            val crop = image.cropRect
            val even = YuvCropCalculator.computeEvenCrop(
                rawWidth = image.width,
                rawHeight = image.height,
                cropLeft = crop.left,
                cropTop = crop.top,
                cropRight = crop.right,
                cropBottom = crop.bottom
            )
            if (even.width < 16 || even.height < 16) return

            val yPlane = image.planes[0]
            val uPlane = image.planes[1]
            val vPlane = image.planes[2]

            copyPlanesIntoPending(
                ySrc = yPlane.buffer, yRowStride = yPlane.rowStride, yPixStride = yPlane.pixelStride,
                uSrc = uPlane.buffer, uRowStride = uPlane.rowStride, uPixStride = uPlane.pixelStride,
                vSrc = vPlane.buffer, vRowStride = vPlane.rowStride, vPixStride = vPlane.pixelStride,
                w = even.width, h = even.height, cropL = even.left, cropT = even.top,
                rotationDegrees = image.imageInfo.rotationDegrees,
                mirrorHorizontal = mirrorHorizontal,
                frameTimestampNs = image.imageInfo.timestamp,
                lensKey = lensKey,
                onMaskReady = onMaskReady
            )
        } catch (t: Throwable) {
            Log.w(tag, "Skipped preview frame for portrait AI: ${t.message}")
        } finally {
            image.close()
        }
    }

    /**
     * Non-blocking entry point for already-packed planar YUV_420_888 frames inside [CustomVideoPipeline].
     * Uses a swapped double-buffered slot so the ingest thread never tears an in-flight inference buffer.
     */
    fun submitPackedYuvFrame(
        yBuf: ByteBuffer,
        uBuf: ByteBuffer,
        vBuf: ByteBuffer,
        width: Int,
        height: Int,
        rotationDegrees: Int,
        mirrorHorizontal: Boolean,
        frameTimestampNs: Long = 0L,
        lensKey: String = "",
        onMaskReady: (PortraitMaskFrame) -> Unit
    ) {
        if (isClosed.get() || width < 16 || height < 16) return

        val ySize = width * height
        val cSize = (width / 2) * (height / 2)
        synchronized(pendingLock) {
            val dst = writeSlot
            if (dst.y.size < ySize) dst.y = ByteArray(ySize)
            if (dst.u.size < cSize) dst.u = ByteArray(cSize)
            if (dst.v.size < cSize) dst.v = ByteArray(cSize)

            val yDup = yBuf.duplicate().apply { clear() }
            val uDup = uBuf.duplicate().apply { clear() }
            val vDup = vBuf.duplicate().apply { clear() }
            if (yDup.remaining() < ySize || uDup.remaining() < cSize || vDup.remaining() < cSize) return

            yDup.get(dst.y, 0, ySize)
            uDup.get(dst.u, 0, cSize)
            vDup.get(dst.v, 0, cSize)
            dst.isSemiPlanar = false
            dst.isNv21 = false
            dst.w = width
            dst.h = height
            dst.rot = PreviewTransformMath.normalizeDegrees(rotationDegrees)
            dst.mirror = mirrorHorizontal
            dst.timestampNs = frameTimestampNs
            dst.lensKey = lensKey
            dst.callback = onMaskReady
            hasPendingRealtime = true
        }
        scheduleRealtimeInference()
    }

    /**
     * Zero-deinterleave entry point for semi-planar NV12/NV21 frames inside [CustomVideoPipeline].
     * Unlocks the fast `GL_LUMINANCE_ALPHA` chroma upload path during Portrait Video recording,
     * saving 3–10 ms/frame of CPU de-interleaving on 1080p/4K hardware!
     */
    fun submitPackedSemiPlanarYuvFrame(
        yBuf: ByteBuffer,
        uvBuf: ByteBuffer,
        isNv21: Boolean,
        width: Int,
        height: Int,
        rotationDegrees: Int,
        mirrorHorizontal: Boolean,
        frameTimestampNs: Long = 0L,
        lensKey: String = "",
        onMaskReady: (PortraitMaskFrame) -> Unit
    ) {
        if (isClosed.get() || width < 16 || height < 16) return

        val ySize = width * height
        val uvSize = (width / 2) * (height / 2) * 2
        synchronized(pendingLock) {
            val dst = writeSlot
            if (dst.y.size < ySize) dst.y = ByteArray(ySize)
            if (dst.uv.size < uvSize) dst.uv = ByteArray(uvSize)

            val yDup = yBuf.duplicate().apply { clear() }
            val uvDup = uvBuf.duplicate().apply { clear() }
            if (yDup.remaining() < ySize || uvDup.remaining() < uvSize) return

            yDup.get(dst.y, 0, ySize)
            uvDup.get(dst.uv, 0, uvSize)
            dst.isSemiPlanar = true
            dst.isNv21 = isNv21
            dst.w = width
            dst.h = height
            dst.rot = PreviewTransformMath.normalizeDegrees(rotationDegrees)
            dst.mirror = mirrorHorizontal
            dst.timestampNs = frameTimestampNs
            dst.lensKey = lensKey
            dst.callback = onMaskReady
            hasPendingRealtime = true
        }
        scheduleRealtimeInference()
    }

    private fun copyPlanesIntoPending(
        ySrc: ByteBuffer, yRowStride: Int, yPixStride: Int,
        uSrc: ByteBuffer, uRowStride: Int, uPixStride: Int,
        vSrc: ByteBuffer, vRowStride: Int, vPixStride: Int,
        w: Int, h: Int, cropL: Int, cropT: Int,
        rotationDegrees: Int,
        mirrorHorizontal: Boolean,
        frameTimestampNs: Long,
        lensKey: String,
        onMaskReady: (PortraitMaskFrame) -> Unit
    ) {
        val ySize = w * h
        val cW = w / 2
        val cH = h / 2
        val cSize = cW * cH
        val maxSpan = maxOf(w * yPixStride, cW * uPixStride, cW * vPixStride).coerceAtLeast(w)

        synchronized(pendingLock) {
            val dst = writeSlot
            if (dst.y.size < ySize) dst.y = ByteArray(ySize)
            if (dst.u.size < cSize) dst.u = ByteArray(cSize)
            if (dst.v.size < cSize) dst.v = ByteArray(cSize)
            if (pendingRowScratch.size < maxSpan) pendingRowScratch = ByteArray(maxSpan)

            packPlaneToArray(ySrc, w, h, yRowStride, yPixStride, cropL, cropT, dst.y, pendingRowScratch, 0)
            packPlaneToArray(uSrc, cW, cH, uRowStride, uPixStride, cropL / 2, cropT / 2, dst.u, pendingRowScratch, 128.toByte())
            packPlaneToArray(vSrc, cW, cH, vRowStride, vPixStride, cropL / 2, cropT / 2, dst.v, pendingRowScratch, 128.toByte())

            dst.isSemiPlanar = false
            dst.isNv21 = false
            dst.w = w
            dst.h = h
            dst.rot = PreviewTransformMath.normalizeDegrees(rotationDegrees)
            dst.mirror = mirrorHorizontal
            dst.timestampNs = frameTimestampNs
            dst.lensKey = lensKey
            dst.callback = onMaskReady
            hasPendingRealtime = true
        }
        scheduleRealtimeInference()
    }

    private fun scheduleRealtimeInference() {
        if (!inferenceInFlight.compareAndSet(false, true)) return
        executor.execute {
            try {
                while (!isClosed.get()) {
                    // Ensure LiteRT session is compiled BEFORE popping the latest frame slot so
                    // cold-start compilation time never ages the first mask past the freshness cutoff.
                    val session = ensureRealtimeSession() ?: run {
                        // Clear pending flag so the worker sleeps during init backoff instead of spin-looping.
                        synchronized(pendingLock) {
                            hasPendingRealtime = false
                        }
                        return@execute
                    }

                    val slot: PendingYuvSlot
                    synchronized(pendingLock) {
                        if (!hasPendingRealtime) return@execute
                        hasPendingRealtime = false
                        // O(1) swap: worker owns activeSlot exclusively while producer writes to writeSlot.
                        val prevActive = activeSlot
                        activeSlot = writeSlot
                        writeSlot = prevActive
                        slot = activeSlot
                    }

                    val lensKey = slot.lensKey
                    if (lensKey.isNotEmpty() && lensKey != lastCameraLensKey) {
                        hasPreviousFrame = false
                        hasPreviousDepth = false
                        lastCameraLensKey = lensKey
                    }

                    val t0 = SystemClock.elapsedRealtimeNanos()

                    // 1. Zero-Bitmap bilinear upright letterboxed sampling directly from YUV_420_888
                    val spec = if (slot.isSemiPlanar) {
                        PortraitMaskMath.fillTensorFromSemiPlanarYuv(
                            yBytes = slot.y,
                            uvBytes = slot.uv,
                            isNv21 = slot.isNv21,
                            srcW = slot.w,
                            srcH = slot.h,
                            rotationDegrees = slot.rot,
                            mirrorHorizontal = slot.mirror,
                            outTensor = inputTensorBuf,
                            outGuideLuma = guideLumaBuf,
                            zeroToOne = true, // selfie_segmenter metadata: mean=0.0, std=255.0
                            dstSize = side
                        )
                    } else {
                        PortraitMaskMath.fillTensorFromPackedYuv(
                            yBytes = slot.y,
                            uBytes = slot.u,
                            vBytes = slot.v,
                            srcW = slot.w,
                            srcH = slot.h,
                            rotationDegrees = slot.rot,
                            mirrorHorizontal = slot.mirror,
                            outTensor = inputTensorBuf,
                            outGuideLuma = guideLumaBuf,
                            zeroToOne = true,
                            dstSize = side
                        )
                    }

                    // 2. Real LiteRT GPU/CPU inference (selfie_segmenter.tflite) with runtime recovery
                    val rawOutput = try {
                        session.run(inputTensorBuf)
                    } catch (t: Throwable) {
                        Log.e(tag, "Realtime inference failed on ${session.label}; evicting session for fallback", t)
                        handleRealtimeSessionFailure(session, disableGpu = session.accelerator == Accelerator.GPU)
                        continue
                    }
                    if (rawOutput.size < pixelCount) {
                        Log.w(tag, "Unexpected realtime mask output size=${rawOutput.size} (expected >= $pixelCount)")
                        handleRealtimeSessionFailure(session, disableGpu = session.accelerator == Accelerator.GPU)
                        continue
                    }
                    val outStats = PortraitMaskMath.analyzeMaskOutput(rawOutput, pixelCount)
                    if (!outStats.allFiniteInRange) {
                        consecutiveNonFiniteRealtime++
                        if (session.accelerator == Accelerator.GPU && consecutiveNonFiniteRealtime >= 2) {
                            Log.w(tag, "GPU realtime mask non-finite/out-of-range x$consecutiveNonFiniteRealtime; switching to CPU/XNNPACK")
                            handleRealtimeSessionFailure(session, disableGpu = true)
                            continue
                        }
                    } else {
                        consecutiveNonFiniteRealtime = 0
                    }
                    if (outStats.allFiniteInRange && outStats.isCollapsedConstant && session.accelerator == Accelerator.GPU) {
                        consecutiveCollapsedRealtime++
                        if (consecutiveCollapsedRealtime >= 8) {
                            Log.w(
                                tag,
                                "GPU realtime mask collapsed to constant ${"%.4f".format(Locale.US, outStats.mean)} " +
                                    "for $consecutiveCollapsedRealtime frames; falling back to CPU/XNNPACK"
                            )
                            handleRealtimeSessionFailure(session, disableGpu = true)
                            continue
                        }
                    } else {
                        consecutiveCollapsedRealtime = 0
                    }

                    // 3. Zero-GC alpha shaping + Guided Filter (tighter edge eps & wider O(W*H) window) + hair/ear/shoulder matte
                    PortraitMaskMath.refineSelfieAlpha(rawOutput, rawAlphaBuf, pixelCount)
                    PortraitMaskMath.guidedFilterRefine(
                        guideLuma = guideLumaBuf,
                        rawAlpha = rawAlphaBuf,
                        outAlpha = refinedAlphaBuf,
                        width = side,
                        height = side,
                        radius = 3,
                        eps = 0.0028f,
                        hairWeight = null,
                        workspace = guidedWorkspace
                    )
                    PortraitMaskMath.refineHairAndEdgeMatte(
                        guideLuma = guideLumaBuf,
                        alpha = refinedAlphaBuf,
                        outAlpha = hairRefinedBuf,
                        width = side,
                        height = side,
                        hairWeight = null
                    )

                    // 4. Global-motion-aware temporal stabilization (steady static shoulders, fast motion snap)
                    val globalMotion = PortraitMaskMath.stabilizeTemporallyAdaptive(
                        previous = prevStabilizedBuf,
                        current = hairRefinedBuf,
                        output = stabilizedBuf,
                        count = pixelCount,
                        hasPrevious = hasPreviousFrame
                    )
                    System.arraycopy(stabilizedBuf, 0, prevStabilizedBuf, 0, pixelCount)
                    hasPreviousFrame = true

                    // 5. Zero-GC relative background depth field + synchronized temporal smoothing
                    PortraitMaskMath.computeBackgroundDepthField(
                        subjectAlpha = stabilizedBuf,
                        outDepth = rawDepthBuf,
                        width = side,
                        height = side,
                        workspace = guidedWorkspace
                    )
                    PortraitMaskMath.stabilizeDepthField(
                        previous = prevDepthBuf,
                        current = rawDepthBuf,
                        output = stabilizedDepthBuf,
                        count = pixelCount,
                        hasPrevious = hasPreviousDepth,
                        globalMotion = globalMotion
                    )
                    System.arraycopy(stabilizedDepthBuf, 0, prevDepthBuf, 0, pixelCount)
                    hasPreviousDepth = true

                    // 6. Un-letterbox once into LA buffer and extract alpha bytes directly (saves 65K bilinear taps/frame!)
                    val poolSlot = outputPoolIdx
                    outputPoolIdx = (outputPoolIdx + 1) % outputMaskPool.size
                    val targetAlphaBytes = outputMaskPool[poolSlot]
                    val targetLaBytes = outputLaPool[poolSlot]
                    PortraitMaskMath.packMaskAndDepthToUprightLaBytes(
                        alphaMask = stabilizedBuf,
                        depthMask = stabilizedDepthBuf,
                        spec = spec,
                        outLaBytes = targetLaBytes,
                        outW = side,
                        outH = side,
                        mirrorHorizontal = false
                    )
                    PortraitMaskMath.extractAlphaFromLaBytes(
                        laBytes = targetLaBytes,
                        outAlphaBytes = targetAlphaBytes,
                        pixelCount = pixelCount
                    )

                    val dtMs = (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000f
                    lastInferenceMs = dtMs
                    val seq = maskSequence.incrementAndGet()
                    if (seq == 1L || seq % 60L == 0L) {
                        Log.i(
                            tag,
                            "seq=$seq accel=${session.label} frameMs=${"%.1f".format(Locale.US, dtMs)} " +
                                "min=${"%.2f".format(Locale.US, outStats.min)} max=${"%.2f".format(Locale.US, outStats.max)} " +
                                "fg=${"%.2f".format(Locale.US, outStats.fgRatio)} " +
                                "target33ms=${dtMs <= 33.3f} lens=$lensKey rot=${slot.rot} mirror=${slot.mirror}"
                        )
                    }
                    val frame = PortraitMaskFrame(
                        width = side,
                        height = side,
                        alphaBytes = targetAlphaBytes,
                        sequence = seq,
                        inferenceMs = dtMs,
                        acceleratorLabel = session.label,
                        frameTimestampNs = slot.timestampNs,
                        lensKey = lensKey,
                        rotationDegrees = slot.rot,
                        mirrorHorizontal = slot.mirror,
                        maskDepthLaBytes = targetLaBytes
                    )
                    latestMaskFrame = frame
                    slot.callback?.invoke(frame)
                }
            } catch (t: Throwable) {
                Log.e(tag, "Real-time portrait segmentation error", t)
            } finally {
                inferenceInFlight.set(false)
                // Re-check once so a frame submitted right as the loop exited is never stranded.
                val needsRestart = synchronized(pendingLock) { hasPendingRealtime } && !isClosed.get()
                if (needsRestart) {
                    scheduleRealtimeInference()
                }
            }
        }
    }

    /**
     * Compatibility entry point returning only the processed [Bitmap].
     * Prefer [processPortraitCaptureWithResult] when honest status reporting is needed.
     */
    suspend fun processPortraitCapture(
        source: Bitmap,
        blurLevel: Float
    ): Bitmap = processPortraitCaptureWithResult(
        source = source,
        blurLevel = blurLevel,
        bokehStyle = PortraitBokehStyle.NATURAL
    ).bitmap

    /**
     * Full-resolution, offline **Two-Layer AI Portrait Processing** for captured photographs:
     *
     * Layer 1 — Subject Layer:
     * - Prefers `selfie_multiclass_256x256.tflite` (6 semantic classes) when present in assets,
     *   falling back transparently to the bundled `selfie_segmenter.tflite` pretrained model.
     * - Applies Guided Filter + hair/edge matte refinement so strands, ears, shoulders, glasses,
     *   and hands stay crisp with reduced background leakage.
     *
     * Layer 2 — Background / Depth Layer:
     * - Estimates relative background depth via Chamfer distance from foreground + perspective falloff.
     * - Runs foreground color decontamination along semi-transparent edges to suppress halos.
     * - Builds two **halo-free, foreground-excluded** optical bokeh layers (`NATURAL` or `CREAMY`)
     *   with bounded specular highlight energy shaping.
     *
     * Final Composite:
     * - Bilinearly upsamples alpha & depth fields to the **exact original photo resolution**
     *   and composites sharp Layer 1 over depth-blurred Layer 2 with zero aspect/size loss.
     */
    suspend fun processPortraitCaptureWithResult(
        source: Bitmap,
        blurLevel: Float,
        bokehStyle: PortraitBokehStyle = PortraitBokehStyle.NATURAL
    ): PortraitCaptureResult = withContext(Dispatchers.Default) {
        val strength = blurLevel.coerceIn(0f, 1f)
        if (strength <= 0.05f) {
            return@withContext PortraitCaptureResult(
                bitmap = source,
                applied = false,
                statusMessage = "Portrait blur off"
            )
        }

        val srcW = source.width
        val srcH = source.height
        var stage = "alloc_src_pixels"
        try {
            val srcArgb = IntArray(srcW * srcH)
            source.getPixels(srcArgb, 0, srcW, 0, 0, srcW, srcH)

            stage = "segmentation_inference"
            // Ensure ARGB mask inference runs on the dedicated LiteRT thread (never concurrent with preview)
            val spec = PortraitMaskMath.computeLetterbox(srcW, srcH, side)
            val inferResult = runCaptureSegmentationOnExecutor(srcArgb, srcW, srcH, spec)
            if (inferResult == null) {
                Log.e(tag, "AI portrait capture model unavailable — returning unblurred image (no fake ellipse fallback)")
                return@withContext PortraitCaptureResult(
                    bitmap = source,
                    applied = false,
                    statusMessage = "Portrait blur unavailable — saved original"
                )
            }

            val (refinedAlpha, depthField, modelUsed, accelUsed, inferMs) = inferResult

            stage = "prepare_bokeh_buffers"
            // Work at balanced bokeh resolution (~1/4 of full image, capped at 960px long side) for smooth
            // optical blur & fast processing, while Layer 1 (sharp subject) stays 100% ORIGINAL FULL RESOLUTION!
            val maxBlurDim = 960
            val blurScale = if (maxOf(srcW, srcH) > maxBlurDim) {
                maxBlurDim.toFloat() / maxOf(srcW, srcH).toFloat()
            } else 1f
            val workW = (srcW * blurScale).roundToInt().coerceAtLeast(32)
            val workH = (srcH * blurScale).roundToInt().coerceAtLeast(32)

            val workSrcArgb = if (workW == srcW && workH == srcH) {
                srcArgb
            } else {
                val scaled = Bitmap.createScaledBitmap(source, workW, workH, true)
                try {
                    IntArray(workW * workH).also { px ->
                        scaled.getPixels(px, 0, workW, 0, 0, workW, workH)
                    }
                } finally {
                    if (scaled !== source) scaled.recycle()
                }
            }

            // Upsample alpha mask to working blur resolution for foreground-excluded (halo-free) blur weights
            val workAlpha = FloatArray(workW * workH)
            val invWorkW = if (workW > 1) 1f / (workW - 1) else 0f
            val invWorkH = if (workH > 1) 1f / (workH - 1) else 0f
            for (y in 0 until workH) {
                val my = spec.imageUvToMaskY(y * invWorkH)
                val row = y * workW
                for (x in 0 until workW) {
                    val mx = spec.imageUvToMaskX(x * invWorkW)
                    workAlpha[row + x] = PortraitMaskMath.sampleBilinear(refinedAlpha, side, side, mx, my)
                }
            }

            stage = "decontaminate_and_bokeh"
            // Decontaminate boundary pixels along the working-resolution band before optical bokeh
            val decontamWork = PortraitMaskMath.decontaminateForegroundColor(
                srcArgb = workSrcArgb,
                subjectAlpha = workAlpha,
                w = workW,
                h = workH,
                searchRadius = 2
            )

            // Two-level depth-aware halo-free optical bokeh (near-plane gentle blur + far-plane creamy bokeh)
            val nearRadius = (2f + strength * 4.5f).roundToInt().coerceIn(2, 8)
            val farRadius = (4f + strength * 12.0f).roundToInt().coerceIn(4, 18)
            val blurNear = PortraitMaskMath.premultipliedOpticalBokeh(
                srcArgb = decontamWork,
                subjectAlpha = workAlpha,
                w = workW,
                h = workH,
                radius = nearRadius,
                bokehStyle = bokehStyle
            )
            val blurFar = PortraitMaskMath.premultipliedOpticalBokeh(
                srcArgb = decontamWork,
                subjectAlpha = workAlpha,
                w = workW,
                h = workH,
                radius = farRadius,
                bokehStyle = bokehStyle
            )

            stage = "composite_full_res"
            // Composite in-place into srcArgb to halve peak memory on 12–50 MP captures.
            PortraitMaskMath.compositeTwoLayerPortraitStyled(
                sharpSrcArgb = srcArgb,
                outArgb = srcArgb,
                srcW = srcW,
                srcH = srcH,
                blurNearArgb = blurNear,
                blurFarArgb = blurFar,
                blurW = workW,
                blurH = workH,
                alphaMask = refinedAlpha,
                depthField = depthField,
                spec = spec,
                strength = strength,
                bokehStyle = bokehStyle
            )

            Log.i(
                tag,
                "Captured two-layer AI portrait ${srcW}x${srcH} model=$modelUsed accel=$accelUsed " +
                    "style=${bokehStyle.label} infer=${"%.1f".format(inferMs)}ms blur=${"%.2f".format(strength)}"
            )

            stage = "create_output_bitmap"
            val outBitmap = Bitmap.createBitmap(srcW, srcH, Bitmap.Config.ARGB_8888).apply {
                setPixels(srcArgb, 0, srcW, 0, 0, srcW, srcH)
            }
            PortraitCaptureResult(
                bitmap = outBitmap,
                applied = true,
                modelUsed = modelUsed,
                acceleratorUsed = accelUsed,
                inferenceMs = inferMs,
                statusMessage = "Portrait saved (${bokehStyle.label})"
            )
        } catch (t: Throwable) {
            Log.e(tag, "Portrait capture processing failed at stage=$stage size=${srcW}x${srcH}", t)
            PortraitCaptureResult(
                bitmap = source,
                applied = false,
                statusMessage = "Portrait blur failed at $stage — saved original"
            )
        }
    }

    private data class CaptureSegmentationResult(
        val refinedAlpha: FloatArray,
        val depthField: FloatArray,
        val modelUsed: String,
        val acceleratorUsed: String,
        val inferenceMs: Float
    )

    private suspend fun runCaptureSegmentationOnExecutor(
        srcArgb: IntArray,
        srcW: Int,
        srcH: Int,
        spec: PortraitMaskMath.LetterboxSpec
    ): CaptureSegmentationResult? {
        if (isClosed.get()) return null
        val deferred = CompletableDeferred<CaptureSegmentationResult?>()
        executor.execute {
            try {
                val t0 = SystemClock.elapsedRealtimeNanos()
                val multiSession = ensureCaptureSession()
                if (multiSession != null) {
                    // Multiclass model metadata: mean=127.5, std=127.5 -> [-1.0, 1.0]
                    PortraitMaskMath.fillLetterboxedRgbTensor(
                        srcArgb = srcArgb,
                        srcW = srcW,
                        srcH = srcH,
                        spec = spec,
                        outTensor = inputTensorBuf,
                        outGuideLuma = guideLumaBuf,
                        zeroToOne = false
                    )
                    val out = multiSession.run(inputTensorBuf)
                    PortraitMaskMath.decodeMulticlassOutput(
                        output = out,
                        width = side,
                        height = side,
                        outSubjectAlpha = rawAlphaBuf,
                        outHairWeight = hairWeightBuf,
                        outBackgroundProb = backgroundProbBuf
                    )
                    val guidedAlpha = FloatArray(pixelCount)
                    PortraitMaskMath.guidedFilterRefine(
                        guideLuma = guideLumaBuf,
                        rawAlpha = rawAlphaBuf,
                        outAlpha = guidedAlpha,
                        width = side,
                        height = side,
                        radius = 3,
                        eps = 0.0042f,
                        hairWeight = hairWeightBuf
                    )
                    val alphaCopy = FloatArray(pixelCount)
                    PortraitMaskMath.refineHairAndEdgeMatte(
                        guideLuma = guideLumaBuf,
                        alpha = guidedAlpha,
                        outAlpha = alphaCopy,
                        width = side,
                        height = side,
                        hairWeight = hairWeightBuf
                    )
                    val depthCopy = FloatArray(pixelCount)
                    PortraitMaskMath.computeBackgroundDepthField(alphaCopy, depthCopy, side, side)
                    val dtMs = (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000f
                    deferred.complete(
                        CaptureSegmentationResult(
                            refinedAlpha = alphaCopy,
                            depthField = depthCopy,
                            modelUsed = MODEL_MULTICLASS_ASSET,
                            acceleratorUsed = multiSession.label,
                            inferenceMs = dtMs
                        )
                    )
                    return@execute
                }

                // Fallback strictly to the bundled real pretrained AI model (never fake blur!)
                val fastSession = ensureRealtimeSession()
                if (fastSession != null) {
                    PortraitMaskMath.fillLetterboxedRgbTensor(
                        srcArgb = srcArgb,
                        srcW = srcW,
                        srcH = srcH,
                        spec = spec,
                        outTensor = inputTensorBuf,
                        outGuideLuma = guideLumaBuf,
                        zeroToOne = true
                    )
                    val out = fastSession.run(inputTensorBuf)
                    PortraitMaskMath.refineSelfieAlpha(out, rawAlphaBuf, pixelCount)
                    val guidedAlpha = FloatArray(pixelCount)
                    PortraitMaskMath.guidedFilterRefine(
                        guideLuma = guideLumaBuf,
                        rawAlpha = rawAlphaBuf,
                        outAlpha = guidedAlpha,
                        width = side,
                        height = side,
                        radius = 3,
                        eps = 0.0048f
                    )
                    val alphaCopy = FloatArray(pixelCount)
                    PortraitMaskMath.refineHairAndEdgeMatte(
                        guideLuma = guideLumaBuf,
                        alpha = guidedAlpha,
                        outAlpha = alphaCopy,
                        width = side,
                        height = side,
                        hairWeight = null
                    )
                    val depthCopy = FloatArray(pixelCount)
                    PortraitMaskMath.computeBackgroundDepthField(alphaCopy, depthCopy, side, side)
                    val dtMs = (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000f
                    deferred.complete(
                        CaptureSegmentationResult(
                            refinedAlpha = alphaCopy,
                            depthField = depthCopy,
                            modelUsed = MODEL_REALTIME_ASSET,
                            acceleratorUsed = fastSession.label,
                            inferenceMs = dtMs
                        )
                    )
                    return@execute
                }

                deferred.complete(null)
            } catch (t: Throwable) {
                Log.e(tag, "Capture segmentation failed", t)
                deferred.complete(null)
            }
        }
        return deferred.await()
    }

    private fun ensureEnvironment(): Environment {
        val existing = sharedEnv
        if (existing != null) return existing
        val created = Environment.create()
        sharedEnv = created
        return created
    }

    private fun handleRealtimeSessionFailure(failed: ModelSession, disableGpu: Boolean) {
        if (realtimeSession === failed) {
            realtimeSession = null
        }
        failed.close()
        if (disableGpu) {
            realtimeGpuDisabled = true
        }
        consecutiveNonFiniteRealtime = 0
        consecutiveCollapsedRealtime = 0
        hasPreviousFrame = false
        hasPreviousDepth = false
        realtimeInitFailed = false
        realtimeInitFailCount = 0
        realtimeInitLastFailMs = 0L
        lastRealtimeAccelerator = "Recovering"
    }

    private fun ensureRealtimeSession(): ModelSession? {
        realtimeSession?.let { return it }
        if (isClosed.get()) return null
        if (realtimeInitFailed) {
            val nowMs = SystemClock.uptimeMillis()
            if (realtimeInitFailCount >= 3 || nowMs - realtimeInitLastFailMs < 3_000L) {
                return null
            }
            realtimeInitFailed = false
        }
        val created = createSessionWithFallback(
            assetName = MODEL_REALTIME_ASSET,
            version = REALTIME_VERSION,
            role = "Realtime",
            allowGpu = !realtimeGpuDisabled
        )
        if (created != null) {
            realtimeSession = created
            realtimeInitFailCount = 0
            realtimeInitFailed = false
            lastRealtimeAccelerator = created.label
        } else {
            realtimeInitFailCount++
            realtimeInitLastFailMs = SystemClock.uptimeMillis()
            realtimeInitFailed = true
            lastRealtimeAccelerator = "Unavailable"
        }
        return created
    }

    private fun ensureCaptureSession(): ModelSession? {
        captureSession?.let { return it }
        if (captureInitFailed || isClosed.get()) return null
        val created = createSessionWithFallback(MODEL_MULTICLASS_ASSET, MULTICLASS_VERSION, "Capture")
        if (created != null) {
            captureSession = created
            lastCaptureAccelerator = created.label
        } else {
            captureInitFailed = true
            lastCaptureAccelerator = "Unavailable"
        }
        return created
    }

    private fun fillWarmupInput(target: FloatArray, zeroToOne: Boolean) {
        for (y in 0 until side) {
            val gy = y.toFloat() / (side - 1).coerceAtLeast(1)
            for (x in 0 until side) {
                val gx = x.toFloat() / (side - 1).coerceAtLeast(1)
                val dx = gx - 0.5f
                val dy = gy - 0.45f
                val inside = if (dx * dx + dy * dy < 0.08f) 0.78f else 0.18f + 0.5f * gy
                val base = (y * side + x) * 3
                val r = (inside * 0.95f).coerceIn(0f, 1f)
                val g = (inside * 0.85f).coerceIn(0f, 1f)
                val b = (inside * 0.75f).coerceIn(0f, 1f)
                if (zeroToOne) {
                    target[base] = r
                    target[base + 1] = g
                    target[base + 2] = b
                } else {
                    target[base] = r * 2f - 1f
                    target[base + 1] = g * 2f - 1f
                    target[base + 2] = b * 2f - 1f
                }
            }
        }
    }

    private fun isWarmupOutputFinite(output: FloatArray, expectedCount: Int): Boolean {
        if (output.size < expectedCount) return false
        val step = (expectedCount / 256).coerceAtLeast(1)
        var i = 0
        while (i < expectedCount) {
            if (!output[i].isFinite()) return false
            i += step
        }
        return true
    }

    private fun createSessionWithFallback(
        assetName: String,
        version: String,
        role: String,
        allowGpu: Boolean = true
    ): ModelSession? {
        val env = try {
            ensureEnvironment()
        } catch (t: Throwable) {
            Log.e(tag, "Failed creating LiteRT Environment", t)
            return null
        }

        val stagedFile = runCatching {
            stageModelAsset(context, assetName, version)
        }.onFailure { t ->
            Log.w(tag, "[$role] Could not stage $assetName to noBackupFilesDir (${t.message}); trying assets directly")
        }.getOrNull()

        val zeroToOne = assetName == MODEL_REALTIME_ASSET
        val expectedOutputCount = if (zeroToOne) pixelCount else pixelCount * PortraitMaskMath.MULTICLASS_CHANNELS
        fillWarmupInput(inputTensorBuf, zeroToOne = zeroToOne)

        // 1. Try GPU acceleration first with explicit LiteRT 2.3.0 GpuOptions matching the repo's
        //    other LiteRT engines (FP16_WITH_FP32_ACCUM -> FP32 with program cache), then validate
        //    warm-up output finiteness and non-collapse so broken drivers never emit blank/NaN masks.
        if (allowGpu) {
            val cacheDir = context.codeCacheDir.apply { if (!exists()) mkdirs() }
            val gpuConfigs = listOf(
                Triple("GPU-FP16A32", CompiledModel.GpuOptions.Precision.FP16_WITH_FP32_ACCUM, "${assetName}_${version}_fp16a32"),
                Triple("GPU-FP32", CompiledModel.GpuOptions.Precision.FP32, "${assetName}_${version}_fp32")
            )
            for ((label, precision, cacheKey) in gpuConfigs) {
                try {
                    val gpuOpts = CompiledModel.GpuOptions(
                        precision = precision,
                        priority = CompiledModel.GpuOptions.Priority.HIGH,
                        serializeProgramCache = true,
                        serializationDir = cacheDir.path,
                        modelCacheKey = cacheKey,
                        allowSrcQuantizedFcConvOps = false
                    )
                    val opts = CompiledModel.Options(Accelerator.GPU).apply {
                        gpuOptions = gpuOpts
                    }
                    val model = try {
                        CompiledModel.create(context.assets, assetName, opts, env)
                    } catch (assetsErr: Throwable) {
                        val file = stagedFile ?: throw assetsErr
                        CompiledModel.create(file.path, opts, env)
                    }
                    val inputs = model.createInputBuffers()
                    val outputs = model.createOutputBuffers()
                    val session = ModelSession(assetName, model, inputs, outputs, Accelerator.GPU)
                    val warmOut = session.run(inputTensorBuf)
                    val finiteOk = isWarmupOutputFinite(warmOut, expectedOutputCount)
                    val stats = if (zeroToOne) PortraitMaskMath.analyzeMaskOutput(warmOut, expectedOutputCount) else null
                    val collapsed = stats != null && (!stats.allFiniteInRange || stats.isCollapsedConstant)
                    if (!finiteOk || collapsed) {
                        Log.w(
                            tag,
                            "[$role] $label failed warm-up check (finite=$finiteOk stats=$stats) for $assetName; trying next backend"
                        )
                        session.close()
                        continue
                    }
                    Log.i(tag, "[$role] Loaded $assetName on $label (LiteRT 2.3.0 warmStats=$stats)")
                    return session
                } catch (t: Throwable) {
                    Log.w(tag, "[$role] $label unavailable for $assetName (${t.message})")
                }
            }
        } else {
            Log.i(tag, "[$role] GPU disabled after runtime failure; loading $assetName on CPU/XNNPACK")
        }

        // 2. Fallback to multi-threaded CPU with XNNPACK weight cache (0x23 preserves default 0x3 + 0x20!)
        try {
            val cacheFile = prepareWeightCache(context, assetName, version)
            val opts = CompiledModel.Options(Accelerator.CPU).apply {
                cpuOptions = CompiledModel.CpuOptions(
                    numThreads = 4,
                    xnnPackFlags = 0x23,
                    xnnPackWeightCachePath = cacheFile.path
                )
            }
            val model = if (stagedFile != null) {
                CompiledModel.create(stagedFile.path, opts, env)
            } else {
                CompiledModel.create(context.assets, assetName, opts, env)
            }
            val inputs = model.createInputBuffers()
            val outputs = model.createOutputBuffers()
            val session = ModelSession(assetName, model, inputs, outputs, Accelerator.CPU)
            val warmOut = session.run(inputTensorBuf)
            if (isWarmupOutputFinite(warmOut, expectedOutputCount)) {
                Log.i(tag, "[$role] Loaded $assetName on CPU/XNNPACK (4 threads, cached)")
                return session
            }
            Log.w(tag, "[$role] CPU/XNNPACK cached output invalid for $assetName; trying plain CPU")
            session.close()
        } catch (t: Throwable) {
            Log.w(tag, "[$role] CPU/XNNPACK cached load failed for $assetName (${t.message}); trying plain CPU")
        }

        // 3. Final fallback: plain CPU without weight cache/flags (protects against corrupt cache files)
        return try {
            val plainOpts = CompiledModel.Options(Accelerator.CPU).apply {
                cpuOptions = CompiledModel.CpuOptions(numThreads = 4)
            }
            val model = CompiledModel.create(context.assets, assetName, plainOpts, env)
            val inputs = model.createInputBuffers()
            val outputs = model.createOutputBuffers()
            val session = ModelSession(assetName, model, inputs, outputs, Accelerator.CPU)
            val warmOut = session.run(inputTensorBuf)
            if (!isWarmupOutputFinite(warmOut, expectedOutputCount)) {
                Log.e(tag, "[$role] Plain CPU output invalid for $assetName")
                session.close()
                return null
            }
            Log.i(tag, "[$role] Loaded $assetName on CPU (4 threads, uncached fallback)")
            session
        } catch (t: Throwable) {
            Log.e(tag, "[$role] Failed loading bundled model $assetName on GPU, XNNPACK, and plain CPU", t)
            null
        }
    }

    private fun stageModelAsset(context: Context, assetName: String, version: String): File {
        val dir = context.noBackupFilesDir
        if (!dir.exists()) dir.mkdirs()
        val target = File(dir, "$version-$assetName")
        if (target.isFile && target.length() > 1024L) return target

        dir.listFiles()?.forEach {
            if (it.name.endsWith("-$assetName")) it.delete()
        }
        val tmp = File("${target.path}.tmp")
        context.assets.open(assetName).use { input ->
            tmp.outputStream().use { output -> input.copyTo(output) }
        }
        if (!tmp.renameTo(target)) {
            if (target.exists()) target.delete()
            check(tmp.renameTo(target)) { "Could not atomically rename staged model $assetName" }
        }
        return target
    }

    private fun prepareWeightCache(context: Context, assetName: String, version: String): File {
        val cacheDir = context.codeCacheDir
        if (!cacheDir.exists()) cacheDir.mkdirs()
        val prefix = "$assetName-"
        val cacheFile = File(cacheDir, "$prefix$version.xnnpack_cache")
        cacheDir.listFiles()?.forEach {
            if (it.name.startsWith(prefix) && it.name.endsWith(".xnnpack_cache") && it != cacheFile) {
                it.delete()
            }
        }
        return cacheFile
    }

    private fun packPlaneToArray(
        src: ByteBuffer,
        planeW: Int,
        planeH: Int,
        rowStride: Int,
        pixStride: Int,
        cropL: Int,
        cropT: Int,
        dst: ByteArray,
        rowScratch: ByteArray,
        padByte: Byte
    ) {
        val dup = src.duplicate()
        val basePos = dup.position()
        val limit = dup.limit()
        var outIdx = 0

        if (pixStride == 1 && rowStride == planeW && cropL == 0) {
            val start = (basePos + cropT * rowStride).coerceIn(basePos, limit)
            val needed = planeW * planeH
            val copyLen = needed.coerceAtMost((limit - start).coerceAtLeast(0))
            dup.position(start)
            dup.get(dst, 0, copyLen)
            if (copyLen < needed) java.util.Arrays.fill(dst, copyLen, needed, padByte)
            return
        }

        val span = (planeW - 1) * pixStride + 1
        for (row in 0 until planeH) {
            val offset = basePos + (cropT + row) * rowStride + cropL * pixStride
            if (offset < 0 || offset >= limit) {
                java.util.Arrays.fill(dst, outIdx, outIdx + planeW, padByte)
                outIdx += planeW
                continue
            }
            val readable = span.coerceAtMost(limit - offset)
            dup.position(offset)
            dup.get(rowScratch, 0, readable)
            if (pixStride == 1) {
                val copyLen = planeW.coerceAtMost(readable)
                System.arraycopy(rowScratch, 0, dst, outIdx, copyLen)
                if (copyLen < planeW) java.util.Arrays.fill(dst, outIdx + copyLen, outIdx + planeW, padByte)
            } else {
                for (col in 0 until planeW) {
                    val sIdx = col * pixStride
                    dst[outIdx + col] = if (sIdx < readable) rowScratch[sIdx] else padByte
                }
            }
            outIdx += planeW
        }
    }

    override fun close() {
        if (!isClosed.compareAndSet(false, true)) return
        synchronized(pendingLock) {
            hasPendingRealtime = false
            writeSlot.callback = null
            activeSlot.callback = null
        }
        if (executorDelegate.isInitialized()) {
            executor.execute {
                realtimeSession?.close(); realtimeSession = null
                captureSession?.close(); captureSession = null
                latestMaskFrame = null
            }
            executor.shutdown()
        } else {
            latestMaskFrame = null
        }
    }

    companion object {
        const val MODEL_REALTIME_ASSET = "selfie_segmenter.tflite"
        const val MODEL_MULTICLASS_ASSET = "selfie_multiclass_256x256.tflite"
        private const val REALTIME_VERSION = "v1"
        private const val MULTICLASS_VERSION = "v1"
    }
}
