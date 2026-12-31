package com.example.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageProxy
import android.media.Image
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
 * Dedicated on-device **Depth Anything V2 Small** engine for Back Camera Portrait Mode.
 *
 * Uses the real bundled Apache-2.0 LiteRT model (`assets/models/depth_anything_v2_small_wi8.tflite`,
 * 27.68 MB, weight-only INT8 / FP32 I/O, input `[1, 392, 518, 3]` RGB `[0, 1]`, output `[1, 392, 518]`
 * relative disparity where larger = nearer).
 *
 * Key guarantees:
 * - Zero internet dependency, zero runtime download, zero disk extraction copy (loaded via AssetManager).
 * - Loaded once and kept warm across Front ↔ Back camera switches (only resets temporal history).
 * - Strict asynchronous latest-frame-wins double-buffered slot (zero frame queue buildup or torn frames).
 * - Triple-buffered GPU mask/depth output pool (zero GC churn after warm-up).
 * - Hardware acceleration preference: GPU FP16_WITH_FP32_ACCUM -> GPU FP32 -> CPU/XNNPACK (4 threads),
 *   with warm-up finite/variance sanity check so broken FP16 drivers never produce corrupt depth.
 * - Real per-stage latency telemetry (`preprocessMs`, `inferMs`, `postprocessMs`, `p50`, `p95`, `max`).
 * - Zero fake depth maps: returns `applied = false` honestly if model loading or inference fails.
 */
class DepthAnythingV2Engine(private val context: Context) : AutoCloseable {

    private val tag = "[DEPTH_V2]"

    private val executorDelegate = lazy {
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "ProCamDepthAnythingV2").apply { priority = Thread.NORM_PRIORITY + 1 }
        }
    }
    private val executor get() = executorDelegate.value

    private val isClosed = AtomicBoolean(false)
    private val inferenceInFlight = AtomicBoolean(false)
    private val sequence = AtomicLong(0L)

    // Owned strictly by [executor]
    private var env: Environment? = null
    private var session: DepthSession? = null
    private var initFailed = false

    // Double-buffered latest-frame-wins YUV slot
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
    private var hasPending = false
    private var writeSlot = PendingYuvSlot()
    private var activeSlot = PendingYuvSlot()
    private var rowScratch = ByteArray(0)

    // Optional tap-to-focus coordinate in upright normalized [0, 1] display space
    @Volatile private var focusNormX: Float? = null
    @Volatile private var focusNormY: Float? = null

    // Zero-GC reusable live buffers (lazily allocated strictly on [executor] when Depth mode is used)
    private val liveW = DepthAnythingV2Math.LIVE_MASK_W
    private val liveH = DepthAnythingV2Math.LIVE_MASK_H
    private val liveN = liveW * liveH
    private val inputTensorBuf by lazy(LazyThreadSafetyMode.NONE) { FloatArray(DepthAnythingV2Math.INPUT_FLOATS) }
    private val guideLumaBuf by lazy(LazyThreadSafetyMode.NONE) { FloatArray(liveN) }
    private val rawUprightDispBuf by lazy(LazyThreadSafetyMode.NONE) { FloatArray(liveN) }
    private val refinedDispBuf by lazy(LazyThreadSafetyMode.NONE) { FloatArray(liveN) }
    private val prevDispBuf by lazy(LazyThreadSafetyMode.NONE) { FloatArray(liveN) }
    private val stabilizedDispBuf by lazy(LazyThreadSafetyMode.NONE) { FloatArray(liveN) }
    private val fgSharpBuf by lazy(LazyThreadSafetyMode.NONE) { FloatArray(liveN) }
    private val cocBuf by lazy(LazyThreadSafetyMode.NONE) { FloatArray(liveN) }
    private val pctScratch by lazy(LazyThreadSafetyMode.NONE) { FloatArray(1024) }
    private val guidedWorkspace by lazy(LazyThreadSafetyMode.NONE) { PortraitMaskMath.GuidedFilterWorkspace(liveN) }
    private val normState by lazy(LazyThreadSafetyMode.NONE) { DepthAnythingV2Math.DisparityNormState() }
    private val outputLaPool by lazy(LazyThreadSafetyMode.NONE) { Array(3) { ByteArray(liveN * 2) } }
    private val outputAlphaPool by lazy(LazyThreadSafetyMode.NONE) { Array(3) { ByteArray(liveN) } }
    private var outputPoolIdx = 0
    private var hasPrevDisp = false
    private var lastLensKey = ""
    private var smoothedFocusDisp = 0.72f
    private var hasSmoothedFocus = false
    private var framesLogged = 0L

    private val latencyTracker = DepthAnythingV2Math.DepthLatencyTracker(capacity = 120)

    @Volatile
    var lastAcceleratorLabel: String = "Uninitialized"
        private set

    @Volatile
    var isUnavailable: Boolean = false
        private set

    @Volatile
    var latestDepthFrame: PortraitMaskFrame? = null
        private set

    @Volatile
    private var assetPresenceChecked = false

    private fun ensureAssetAvailabilityChecked(): Boolean {
        if (assetPresenceChecked) return !isUnavailable
        assetPresenceChecked = true
        val assetExists = hasBundledModelAsset()
        if (!assetExists) {
            initFailed = true
            isUnavailable = true
            lastAcceleratorLabel = "AssetMissing"
            Log.w(
                tag,
                "Optional model asset '${DepthAnythingV2Math.ASSET_PATH}' is not bundled in assets/; " +
                    "marking Depth Anything V2 unavailable for immediate PortraitAiEngine fallback."
            )
        }
        return assetExists
    }

    private fun hasBundledModelAsset(): Boolean = try {
        context.assets.open(DepthAnythingV2Math.ASSET_PATH).use { true }
    } catch (_: Throwable) {
        false
    }

    private class DepthSession(
        val model: CompiledModel,
        val inputs: List<TensorBuffer>,
        val outputs: List<TensorBuffer>,
        val label: String
    ) : AutoCloseable {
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

    /** Returns rolling p50/p95/max inference latency breakdown from real device runs. */
    fun latencyStatsSnapshot(): DepthAnythingV2Math.DepthLatencyStats =
        latencyTracker.snapshot(lastAcceleratorLabel)

    /** Sets the tap-to-focus plane in upright normalized `[0, 1]` coordinates. */
    fun setFocusPoint(normX: Float?, normY: Float?) {
        focusNormX = normX?.coerceIn(0f, 1f)
        focusNormY = normY?.coerceIn(0f, 1f)
    }

    /** Lazily loads and warms up Depth Anything V2 off the UI/camera threads. */
    fun warmUpAsync() {
        if (isClosed.get() || isUnavailable) return
        executor.execute {
            runCatching { ensureSession() }
                .onFailure { Log.e(tag, "Depth Anything V2 warm-up failed", it) }
        }
    }

    /** Resets temporal history on lens switch WITHOUT reloading the bundled model. */
    fun resetTemporalState(lensKey: String = "") {
        executor.execute {
            hasPrevDisp = false
            hasSmoothedFocus = false
            normState.reset()
            lastLensKey = lensKey
            latestDepthFrame = null
            focusNormX = null
            focusNormY = null
        }
    }

    /**
     * Non-blocking CameraX YUV_420_888 entry point for Back Camera Portrait live preview.
     * ALWAYS closes [image] and drops stale queued frames via latest-frame-wins.
     */
    fun submitPreviewImageProxy(
        image: ImageProxy,
        mirrorHorizontal: Boolean,
        lensKey: String,
        onDepthReady: (PortraitMaskFrame) -> Unit
    ) {
        try {
            if (isClosed.get()) return
            if (image.format != ImageFormat.YUV_420_888 || image.planes.size < 3) return
            val crop = image.cropRect
            val even = YuvCropCalculator.computeEvenCrop(
                image.width, image.height, crop.left, crop.top, crop.right, crop.bottom
            )
            if (even.width < 16 || even.height < 16) return
            val y = image.planes[0]
            val u = image.planes[1]
            val v = image.planes[2]
            ingestPlanes(
                y.buffer, y.rowStride, y.pixelStride,
                u.buffer, u.rowStride, u.pixelStride,
                v.buffer, v.rowStride, v.pixelStride,
                even.width, even.height, even.left, even.top,
                image.imageInfo.rotationDegrees, mirrorHorizontal,
                image.imageInfo.timestamp, lensKey, onDepthReady
            )
        } catch (t: Throwable) {
            Log.w(tag, "Skipped CameraX frame for Depth Anything V2: ${t.message}")
        } finally {
            image.close()
        }
    }

    /**
     * Non-blocking native Camera2 `Image` entry point for Back Camera physical/hidden lenses.
     * ALWAYS closes [image] so Camera2 ImageReader never stalls.
     */
    fun submitYuvImage(
        image: Image,
        rotationDegrees: Int,
        mirrorHorizontal: Boolean,
        lensKey: String,
        onDepthReady: (PortraitMaskFrame) -> Unit
    ) {
        try {
            if (isClosed.get()) return
            if (image.format != ImageFormat.YUV_420_888 || image.planes.size < 3) return
            val crop = image.cropRect
            val even = YuvCropCalculator.computeEvenCrop(
                image.width, image.height, crop.left, crop.top, crop.right, crop.bottom
            )
            if (even.width < 16 || even.height < 16) return
            val y = image.planes[0]
            val u = image.planes[1]
            val v = image.planes[2]
            ingestPlanes(
                y.buffer, y.rowStride, y.pixelStride,
                u.buffer, u.rowStride, u.pixelStride,
                v.buffer, v.rowStride, v.pixelStride,
                even.width, even.height, even.left, even.top,
                rotationDegrees, mirrorHorizontal,
                image.timestamp, lensKey, onDepthReady
            )
        } catch (t: Throwable) {
            Log.w(tag, "Skipped Camera2 frame for Depth Anything V2: ${t.message}")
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
        onDepthReady: (PortraitMaskFrame) -> Unit
    ) {
        if (isClosed.get() || isUnavailable || width < 16 || height < 16) return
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
            dst.callback = onDepthReady
            hasPending = true
        }
        scheduleInference()
    }

    /**
     * Zero-deinterleave entry point for semi-planar NV12/NV21 frames inside [CustomVideoPipeline].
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
        onDepthReady: (PortraitMaskFrame) -> Unit
    ) {
        if (isClosed.get() || isUnavailable || width < 16 || height < 16) return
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
            dst.callback = onDepthReady
            hasPending = true
        }
        scheduleInference()
    }

    private fun ingestPlanes(
        ySrc: ByteBuffer, yRowStride: Int, yPixStride: Int,
        uSrc: ByteBuffer, uRowStride: Int, uPixStride: Int,
        vSrc: ByteBuffer, vRowStride: Int, vPixStride: Int,
        w: Int, h: Int, cropL: Int, cropT: Int,
        rotationDegrees: Int,
        mirrorHorizontal: Boolean,
        timestampNs: Long,
        lensKey: String,
        onDepthReady: (PortraitMaskFrame) -> Unit
    ) {
        val ySize = w * h
        val cW = w / 2
        val cH = h / 2
        val cSize = cW * cH
        val uvLayout = YuvPlanePacker.detectSemiPlanarLayout(
            uSrc, uRowStride, uPixStride,
            vSrc, vRowStride, vPixStride,
            cW, cH, cropL / 2, cropT / 2
        )
        val useSemiPlanar = uvLayout != YuvPlanePacker.SemiPlanarLayout.NONE
        val maxSpan = maxOf(w * yPixStride, cW * uPixStride, cW * vPixStride, cW * 2).coerceAtLeast(w)

        synchronized(pendingLock) {
            val dst = writeSlot
            if (dst.y.size < ySize) dst.y = ByteArray(ySize)
            if (rowScratch.size < maxSpan) rowScratch = ByteArray(maxSpan)
            packPlane(ySrc, w, h, yRowStride, yPixStride, cropL, cropT, dst.y, rowScratch, 0)
            if (useSemiPlanar) {
                val uvSize = cSize * 2
                if (dst.uv.size < uvSize) dst.uv = ByteArray(uvSize)
                val chromaSrc = if (uvLayout == YuvPlanePacker.SemiPlanarLayout.NV12) uSrc else vSrc
                packSemiPlanar(chromaSrc, cW, cH, uRowStride, cropL / 2, cropT / 2, dst.uv, rowScratch, 128.toByte())
                dst.isSemiPlanar = true
                dst.isNv21 = uvLayout == YuvPlanePacker.SemiPlanarLayout.NV21
            } else {
                if (dst.u.size < cSize) dst.u = ByteArray(cSize)
                if (dst.v.size < cSize) dst.v = ByteArray(cSize)
                packPlane(uSrc, cW, cH, uRowStride, uPixStride, cropL / 2, cropT / 2, dst.u, rowScratch, 128.toByte())
                packPlane(vSrc, cW, cH, vRowStride, vPixStride, cropL / 2, cropT / 2, dst.v, rowScratch, 128.toByte())
                dst.isSemiPlanar = false
                dst.isNv21 = false
            }
            dst.w = w
            dst.h = h
            dst.rot = PreviewTransformMath.normalizeDegrees(rotationDegrees)
            dst.mirror = mirrorHorizontal
            dst.timestampNs = timestampNs
            dst.lensKey = lensKey
            dst.callback = onDepthReady
            hasPending = true
        }
        scheduleInference()
    }

    private fun scheduleInference() {
        if (!inferenceInFlight.compareAndSet(false, true)) return
        executor.execute {
            try {
                while (!isClosed.get()) {
                    val slot: PendingYuvSlot
                    synchronized(pendingLock) {
                        if (!hasPending) return@execute
                        hasPending = false
                        val prev = activeSlot
                        activeSlot = writeSlot
                        writeSlot = prev
                        slot = activeSlot
                    }

                    if (slot.lensKey.isNotEmpty() && slot.lensKey != lastLensKey) {
                        hasPrevDisp = false
                        hasSmoothedFocus = false
                        normState.reset()
                        lastLensKey = slot.lensKey
                    }

                    val activeSession = ensureSession() ?: return@execute
                    val tStart = SystemClock.elapsedRealtimeNanos()

                    // 1. Preprocess: YUV_420_888 -> upright/transposed NHWC [1, 392, 518, 3] RGB [0, 1]
                    val spec = DepthAnythingV2Math.fillInputTensorFromYuv(
                        yBytes = slot.y,
                        uBytes = if (slot.isSemiPlanar) null else slot.u,
                        vBytes = if (slot.isSemiPlanar) null else slot.v,
                        uvInterleaved = if (slot.isSemiPlanar) slot.uv else null,
                        uvSwapVU = slot.isNv21,
                        srcW = slot.w,
                        srcH = slot.h,
                        rotationDegrees = slot.rot,
                        mirrorHorizontal = slot.mirror,
                        outTensor = inputTensorBuf,
                        outGuideLuma = guideLumaBuf,
                        guideW = liveW,
                        guideH = liveH
                    )
                    val tPre = SystemClock.elapsedRealtimeNanos()

                    // 2. Real Depth Anything V2 Small inference
                    val rawDisparity = activeSession.run(inputTensorBuf)
                    val tInf = SystemClock.elapsedRealtimeNanos()

                    // 3. Un-transpose + robust p02..p98 normalization + edge-aware guided refinement
                    val valid = DepthAnythingV2Math.extractAndNormalizeDisparity(
                        rawDisparity = rawDisparity,
                        spec = spec,
                        outDisparity = rawUprightDispBuf,
                        outW = liveW,
                        outH = liveH,
                        normState = normState,
                        percentileScratch = pctScratch
                    )
                    if (!valid) {
                        Log.w(tag, "Skipped invalid/degenerate Depth Anything V2 output on ${activeSession.label}")
                        continue
                    }

                    // Snap disparity boundaries onto crisp sensor luminance edges (hair, ears, shoulders)
                    PortraitMaskMath.guidedFilterRefine(
                        guideLuma = guideLumaBuf,
                        rawAlpha = rawUprightDispBuf,
                        outAlpha = refinedDispBuf,
                        width = liveW,
                        height = liveH,
                        radius = 2,
                        eps = 0.0032f,
                        hairWeight = null,
                        workspace = guidedWorkspace
                    )

                    // 4. Motion-aware temporal depth stabilization
                    DepthAnythingV2Math.stabilizeDisparityTemporally(
                        previous = prevDispBuf,
                        current = refinedDispBuf,
                        output = stabilizedDispBuf,
                        count = liveN,
                        hasPrevious = hasPrevDisp
                    )
                    System.arraycopy(stabilizedDispBuf, 0, prevDispBuf, 0, liveN)
                    hasPrevDisp = true

                    // 5. Focus-plane selection & physically motivated Circle of Confusion
                    val rawFocus = DepthAnythingV2Math.computeFocusDisparity(
                        disparity = stabilizedDispBuf,
                        w = liveW,
                        h = liveH,
                        focusNormX = focusNormX,
                        focusNormY = focusNormY
                    )
                    val focusDisp = if (!hasSmoothedFocus) {
                        hasSmoothedFocus = true
                        rawFocus
                    } else {
                        smoothedFocusDisp + (rawFocus - smoothedFocusDisp) * 0.25f
                    }
                    smoothedFocusDisp = focusDisp

                    DepthAnythingV2Math.computeCoCAndForegroundMask(
                        disparity = stabilizedDispBuf,
                        w = liveW,
                        h = liveH,
                        focusDisparity = focusDisp,
                        outFgSharpness = fgSharpBuf,
                        outCoc = cocBuf
                    )

                    // 6. Triple-buffered GL_LUMINANCE_ALPHA pack (L = fgSharpness, A = continuous CoC)
                    val idx = outputPoolIdx
                    outputPoolIdx = (outputPoolIdx + 1) % outputLaPool.size
                    val outLa = outputLaPool[idx]
                    val outAlpha = outputAlphaPool[idx]
                    DepthAnythingV2Math.packSharpnessAndCocToLaBytes(fgSharpBuf, cocBuf, outLa, liveN)
                    for (i in 0 until liveN) outAlpha[i] = outLa[i * 2]

                    val tEnd = SystemClock.elapsedRealtimeNanos()
                    val preMs = (tPre - tStart) / 1_000_000f
                    val infMs = (tInf - tPre) / 1_000_000f
                    val postMs = (tEnd - tInf) / 1_000_000f
                    latencyTracker.record(preMs, infMs, postMs)
                    val totalMs = preMs + infMs + postMs

                    val frame = PortraitMaskFrame(
                        width = liveW,
                        height = liveH,
                        alphaBytes = outAlpha,
                        sequence = sequence.incrementAndGet(),
                        inferenceMs = totalMs,
                        acceleratorLabel = activeSession.label,
                        frameTimestampNs = slot.timestampNs,
                        lensKey = slot.lensKey,
                        rotationDegrees = slot.rot,
                        mirrorHorizontal = slot.mirror,
                        maskDepthLaBytes = outLa
                    )
                    latestDepthFrame = frame
                    slot.callback?.invoke(frame)

                    framesLogged++
                    if (framesLogged == 1L || framesLogged % 30L == 0L) {
                        val s = latencyTracker.snapshot(activeSession.label)
                        Log.i(
                            tag,
                            String.format(
                                Locale.US,
                                "DepthV2 [%s] pre=%.1fms inf=%.1fms post=%.1fms | p50(inf/tot)=%.1f/%.1fms p95=%.1f/%.1fms max=%.1f/%.1fms target50=%s",
                                s.acceleratorLabel, preMs, infMs, postMs,
                                s.inferP50Ms, s.totalP50Ms, s.inferP95Ms, s.totalP95Ms,
                                s.inferMaxMs, s.totalMaxMs, s.meets50msTarget
                            )
                        )
                    }
                }
            } catch (t: Throwable) {
                Log.e(tag, "Depth Anything V2 real-time error", t)
            } finally {
                inferenceInFlight.set(false)
                val needsRestart = synchronized(pendingLock) { hasPending } && !isClosed.get()
                if (needsRestart) scheduleInference()
            }
        }
    }

    /**
     * Full-resolution **Back Camera Portrait Capture** powered by fresh Depth Anything V2 inference
     * directly on the captured photograph (never reuses stale preview depth maps!).
     */
    suspend fun processBackPortraitCaptureWithResult(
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

            stage = "depth_inference"
            val focusX = focusNormX
            val focusY = focusNormY
            val capDepth = runCaptureDepthOnExecutor(srcArgb, srcW, srcH, focusX, focusY)
                ?: return@withContext PortraitCaptureResult(
                    bitmap = source,
                    applied = false,
                    statusMessage = "Depth Anything V2 unavailable — saved original"
                )

            stage = "prepare_bokeh_buffers"
            // Work at balanced high-quality bokeh resolution (~960px long side) while sharp subject stays 100% full-res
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
                    IntArray(workW * workH).also {
                        scaled.getPixels(it, 0, workW, 0, 0, workW, workH)
                    }
                } finally {
                    if (scaled !== source) scaled.recycle()
                }
            }

            // Bilinearly upsample Depth Anything V2 foreground sharpness & CoC to working blur size
            val dW = capDepth.width
            val dH = capDepth.height
            val workAlpha = FloatArray(workW * workH)
            val invWw = if (workW > 1) 1f / (workW - 1) else 0f
            val invWh = if (workH > 1) 1f / (workH - 1) else 0f
            for (y in 0 until workH) {
                val my = y * invWh * (dH - 1)
                val row = y * workW
                for (x in 0 until workW) {
                    val mx = x * invWw * (dW - 1)
                    workAlpha[row + x] = PortraitMaskMath.sampleBilinear(capDepth.fgSharpness, dW, dH, mx, my)
                }
            }

            stage = "decontaminate_and_bokeh"
            val decontam = PortraitMaskMath.decontaminateForegroundColor(
                srcArgb = workSrcArgb,
                subjectAlpha = workAlpha,
                w = workW,
                h = workH,
                searchRadius = 2
            )

            val nearRadius = (2f + strength * 5.0f).roundToInt().coerceIn(2, 9)
            val farRadius = (4f + strength * 13.0f).roundToInt().coerceIn(4, 20)
            val blurNear = PortraitMaskMath.premultipliedOpticalBokeh(decontam, workAlpha, workW, workH, nearRadius, bokehStyle)
            val blurFar = PortraitMaskMath.premultipliedOpticalBokeh(decontam, workAlpha, workW, workH, farRadius, bokehStyle)

            stage = "composite_full_res"
            // Composite in-place into srcArgb to halve peak memory on 12–50 MP portrait captures.
            val invSw = if (srcW > 1) 1f / (srcW - 1) else 0f
            val invSh = if (srcH > 1) 1f / (srcH - 1) else 0f
            val maxNearIdxX = workW - 1
            val maxNearIdxY = workH - 1
            val onset = ((strength - 0.05f) / 0.11f).coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }
            for (y in 0 until srcH) {
                val v = y * invSh
                val dy = v * (dH - 1)
                val by = (v * maxNearIdxY).roundToInt().coerceIn(0, maxNearIdxY)
                val row = y * srcW
                val bRow = by * workW
                for (x in 0 until srcW) {
                    val u = x * invSw
                    val dx = u * (dW - 1)
                    val fg = PortraitMaskMath.sampleBilinear(capDepth.fgSharpness, dW, dH, dx, dy)
                    val coc = PortraitMaskMath.sampleBilinear(capDepth.coc, dW, dH, dx, dy)
                    val bgMix = (1f - smoothstep(0.12f, 0.88f, fg)) * onset
                    if (bgMix <= 0.004f) continue
                    val pSharp = srcArgb[row + x]
                    val bx = (u * maxNearIdxX).roundToInt().coerceIn(0, maxNearIdxX)
                    val pNear = blurNear[bRow + bx]
                    val pFar = blurFar[bRow + bx]
                    val farT = smoothstep(0.18f, 0.85f, coc)
                    val sr = ((pSharp ushr 16) and 0xFF).toFloat()
                    val sg = ((pSharp ushr 8) and 0xFF).toFloat()
                    val sb = (pSharp and 0xFF).toFloat()
                    val br = lerp(((pNear ushr 16) and 0xFF).toFloat(), ((pFar ushr 16) and 0xFF).toFloat(), farT)
                    val bg = lerp(((pNear ushr 8) and 0xFF).toFloat(), ((pFar ushr 8) and 0xFF).toFloat(), farT)
                    val bb = lerp((pNear and 0xFF).toFloat(), (pFar and 0xFF).toFloat(), farT)
                    val or = lerp(sr, br, bgMix).roundToInt().coerceIn(0, 255)
                    val og = lerp(sg, bg, bgMix).roundToInt().coerceIn(0, 255)
                    val ob = lerp(sb, bb, bgMix).roundToInt().coerceIn(0, 255)
                    srcArgb[row + x] = (0xFF shl 24) or (or shl 16) or (og shl 8) or ob
                }
            }

            Log.i(
                tag,
                String.format(
                    Locale.US,
                    "Captured DepthV2 portrait %dx%d accel=%s pre=%.1fms inf=%.1fms post=%.1fms blur=%.2f style=%s",
                    srcW, srcH, capDepth.accelerator, capDepth.preMs, capDepth.infMs, capDepth.postMs,
                    strength, bokehStyle.label
                )
            )

            stage = "create_output_bitmap"
            val outBitmap = Bitmap.createBitmap(srcW, srcH, Bitmap.Config.ARGB_8888).apply {
                setPixels(srcArgb, 0, srcW, 0, 0, srcW, srcH)
            }
            PortraitCaptureResult(
                bitmap = outBitmap,
                applied = true,
                modelUsed = DepthAnythingV2Math.ASSET_PATH,
                acceleratorUsed = capDepth.accelerator,
                inferenceMs = capDepth.preMs + capDepth.infMs + capDepth.postMs,
                statusMessage = "Portrait saved (Depth Anything V2 · ${bokehStyle.label})"
            )
        } catch (t: Throwable) {
            Log.e(tag, "Back Portrait capture DepthV2 failed at stage=$stage size=${srcW}x${srcH}", t)
            PortraitCaptureResult(
                bitmap = source,
                applied = false,
                statusMessage = "Portrait blur failed at $stage — saved original"
            )
        }
    }

    private data class CaptureDepthResult(
        val width: Int,
        val height: Int,
        val fgSharpness: FloatArray,
        val coc: FloatArray,
        val accelerator: String,
        val preMs: Float,
        val infMs: Float,
        val postMs: Float
    )

    private suspend fun runCaptureDepthOnExecutor(
        srcArgb: IntArray,
        srcW: Int,
        srcH: Int,
        focusX: Float?,
        focusY: Float?
    ): CaptureDepthResult? {
        if (isClosed.get()) return null
        val deferred = CompletableDeferred<CaptureDepthResult?>()
        executor.execute {
            try {
                val activeSession = ensureSession() ?: run { deferred.complete(null); return@execute }
                val longSide = DepthAnythingV2Math.CAPTURE_DEPTH_LONG_SIDE
                val scale = longSide.toFloat() / maxOf(srcW, srcH).toFloat()
                val dW = (srcW * scale).roundToInt().coerceIn(128, longSide)
                val dH = (srcH * scale).roundToInt().coerceIn(128, longSide)
                val dN = dW * dH
                val guide = FloatArray(dN)
                val t0 = SystemClock.elapsedRealtimeNanos()
                val spec = DepthAnythingV2Math.fillInputTensorFromArgb(
                    srcArgb, srcW, srcH, inputTensorBuf, guide, dW, dH
                )
                val t1 = SystemClock.elapsedRealtimeNanos()
                val rawDisp = activeSession.run(inputTensorBuf)
                val t2 = SystemClock.elapsedRealtimeNanos()

                val disp = FloatArray(dN)
                val ok = DepthAnythingV2Math.extractAndNormalizeDisparity(rawDisp, spec, disp, dW, dH)
                if (!ok) {
                    deferred.complete(null)
                    return@execute
                }
                val refined = FloatArray(dN)
                PortraitMaskMath.guidedFilterRefine(
                    guideLuma = guide,
                    rawAlpha = disp,
                    outAlpha = refined,
                    width = dW,
                    height = dH,
                    radius = 3,
                    eps = 0.0028f
                )
                val focusDisp = DepthAnythingV2Math.computeFocusDisparity(refined, dW, dH, focusX, focusY)
                val fg = FloatArray(dN)
                val coc = FloatArray(dN)
                DepthAnythingV2Math.computeCoCAndForegroundMask(refined, dW, dH, focusDisp, fg, coc)
                val t3 = SystemClock.elapsedRealtimeNanos()

                deferred.complete(
                    CaptureDepthResult(
                        width = dW,
                        height = dH,
                        fgSharpness = fg,
                        coc = coc,
                        accelerator = activeSession.label,
                        preMs = (t1 - t0) / 1_000_000f,
                        infMs = (t2 - t1) / 1_000_000f,
                        postMs = (t3 - t2) / 1_000_000f
                    )
                )
            } catch (t: Throwable) {
                Log.e(tag, "Capture Depth Anything V2 failed", t)
                deferred.complete(null)
            }
        }
        return deferred.await()
    }

    private fun ensureSession(): DepthSession? {
        session?.let { return it }
        if (initFailed || isClosed.get()) return null
        if (!ensureAssetAvailabilityChecked()) return null

        val localEnv = try {
            env ?: Environment.create().also { env = it }
        } catch (t: Throwable) {
            Log.e(tag, "Failed creating LiteRT Environment for Depth Anything V2", t)
            initFailed = true
            isUnavailable = true
            lastAcceleratorLabel = "Unavailable"
            return null
        }

        val cacheDir = context.codeCacheDir.apply { if (!exists()) mkdirs() }

        // 1. Try GPU FP16_WITH_FP32_ACCUM (fast mobile throughput + safe DINOv2 Softmax/LayerNorm accumulation)
        tryCreateGpuSession(
            env = localEnv,
            cacheDir = cacheDir,
            precision = CompiledModel.GpuOptions.Precision.FP16_WITH_FP32_ACCUM,
            cacheKey = "dav2_s_wi8_fp16a32_v1",
            label = "GPU-FP16A32"
        )?.let {
            session = it
            lastAcceleratorLabel = it.label
            return it
        }

        // 2. Try GPU FP32 (recommended precision fallback for ViT/DINOv2 drivers that collapse FP16)
        tryCreateGpuSession(
            env = localEnv,
            cacheDir = cacheDir,
            precision = CompiledModel.GpuOptions.Precision.FP32,
            cacheKey = "dav2_s_wi8_fp32_v1",
            label = "GPU-FP32"
        )?.let {
            session = it
            lastAcceleratorLabel = it.label
            return it
        }

        // 3. Fallback to multi-threaded CPU/XNNPACK with persistent weight cache
        try {
            val weightCache = File(cacheDir, "depth_anything_v2_small_wi8_v1.xnnpack_cache")
            val opts = CompiledModel.Options(Accelerator.CPU).apply {
                cpuOptions = CompiledModel.CpuOptions(
                    numThreads = 4,
                    xnnPackFlags = 0x23,
                    xnnPackWeightCachePath = weightCache.path
                )
            }
            val model = CompiledModel.create(context.assets, DepthAnythingV2Math.ASSET_PATH, opts, localEnv)
            val inputs = model.createInputBuffers()
            val outputs = model.createOutputBuffers()
            val cpuSession = DepthSession(model, inputs, outputs, "CPU/XNNPACK-4T")
            fillWarmupGradient(inputTensorBuf)
            val out = cpuSession.run(inputTensorBuf)
            if (DepthAnythingV2Math.isOutputValidAndNonDegenerate(out)) {
                Log.i(tag, "Loaded Depth Anything V2 Small on CPU/XNNPACK (4 threads, cached)")
                session = cpuSession
                lastAcceleratorLabel = cpuSession.label
                return cpuSession
            }
            cpuSession.close()
            Log.e(tag, "CPU/XNNPACK Depth Anything V2 produced degenerate output")
        } catch (t: Throwable) {
            Log.e(tag, "Failed loading Depth Anything V2 Small on CPU/XNNPACK", t)
        }

        initFailed = true
        isUnavailable = true
        lastAcceleratorLabel = "Unavailable"
        return null
    }

    private fun tryCreateGpuSession(
        env: Environment,
        cacheDir: File,
        precision: CompiledModel.GpuOptions.Precision,
        cacheKey: String,
        label: String
    ): DepthSession? {
        return try {
            val gpuOpts = CompiledModel.GpuOptions(
                precision = precision,
                priority = CompiledModel.GpuOptions.Priority.HIGH,
                serializeProgramCache = true,
                serializationDir = cacheDir.path,
                modelCacheKey = cacheKey,
                allowSrcQuantizedFcConvOps = true
            )
            val opts = CompiledModel.Options(Accelerator.GPU).apply {
                gpuOptions = gpuOpts
            }
            val model = CompiledModel.create(context.assets, DepthAnythingV2Math.ASSET_PATH, opts, env)
            val inputs = model.createInputBuffers()
            val outputs = model.createOutputBuffers()
            val gpuSession = DepthSession(model, inputs, outputs, label)
            fillWarmupGradient(inputTensorBuf)
            val t0 = SystemClock.elapsedRealtimeNanos()
            val warmOut = gpuSession.run(inputTensorBuf)
            val warmMs = (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000f
            if (!DepthAnythingV2Math.isOutputValidAndNonDegenerate(warmOut)) {
                Log.w(tag, "Depth Anything V2 [$label] failed warm-up finite/variance check; trying next backend")
                gpuSession.close()
                return null
            }
            Log.i(tag, "Loaded Depth Anything V2 Small on $label (warm-up=${"%.1f".format(Locale.US, warmMs)}ms)")
            gpuSession
        } catch (t: Throwable) {
            Log.w(tag, "Depth Anything V2 [$label] unavailable: ${t.message}")
            null
        }
    }

    private fun fillWarmupGradient(dst: FloatArray) {
        var i = 0
        for (y in 0 until DepthAnythingV2Math.INPUT_H) {
            val fy = y.toFloat() / DepthAnythingV2Math.INPUT_H
            for (x in 0 until DepthAnythingV2Math.INPUT_W) {
                val fx = x.toFloat() / DepthAnythingV2Math.INPUT_W
                dst[i++] = fx
                dst[i++] = fy
                dst[i++] = 0.5f * (fx + fy)
            }
        }
    }

    private fun packPlane(
        src: ByteBuffer, planeW: Int, planeH: Int, rowStride: Int, pixStride: Int,
        cropL: Int, cropT: Int, dst: ByteArray, scratch: ByteArray, padByte: Byte
    ) {
        val dup = src.duplicate()
        val basePos = dup.position()
        val limit = dup.limit()
        if (pixStride == 1 && rowStride == planeW && cropL == 0) {
            val start = (basePos + cropT * rowStride).coerceIn(basePos, limit)
            val needed = planeW * planeH
            val copyLen = needed.coerceAtMost((limit - start).coerceAtLeast(0))
            dup.position(start)
            dup.get(dst, 0, copyLen)
            if (copyLen < needed) java.util.Arrays.fill(dst, copyLen, needed, padByte)
            return
        }
        var outIdx = 0
        val span = (planeW - 1) * pixStride + 1
        for (row in 0 until planeH) {
            val off = basePos + (cropT + row) * rowStride + cropL * pixStride
            if (off < 0 || off >= limit) {
                java.util.Arrays.fill(dst, outIdx, outIdx + planeW, padByte)
                outIdx += planeW
                continue
            }
            val readable = span.coerceAtMost(limit - off)
            dup.position(off)
            dup.get(scratch, 0, readable)
            if (pixStride == 1) {
                val copyLen = planeW.coerceAtMost(readable)
                System.arraycopy(scratch, 0, dst, outIdx, copyLen)
                if (copyLen < planeW) java.util.Arrays.fill(dst, outIdx + copyLen, outIdx + planeW, padByte)
            } else {
                for (col in 0 until planeW) {
                    val sIdx = col * pixStride
                    dst[outIdx + col] = if (sIdx < readable) scratch[sIdx] else padByte
                }
            }
            outIdx += planeW
        }
    }

    private fun packSemiPlanar(
        src: ByteBuffer, uvW: Int, uvH: Int, rowStride: Int,
        cropL: Int, cropT: Int, dst: ByteArray, scratch: ByteArray, padByte: Byte
    ) {
        val dup = src.duplicate()
        val basePos = dup.position()
        val limit = dup.limit()
        val rowBytes = uvW * 2
        var outIdx = 0
        for (row in 0 until uvH) {
            val off = basePos + (cropT + row) * rowStride + cropL * 2
            if (off < 0 || off >= limit) {
                java.util.Arrays.fill(dst, outIdx, outIdx + rowBytes, padByte)
                outIdx += rowBytes
                continue
            }
            val readable = rowBytes.coerceAtMost(limit - off)
            dup.position(off)
            dup.get(scratch, 0, readable)
            System.arraycopy(scratch, 0, dst, outIdx, readable)
            if (readable < rowBytes) java.util.Arrays.fill(dst, outIdx + readable, outIdx + rowBytes, padByte)
            outIdx += rowBytes
        }
    }

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0).coerceAtLeast(1e-5f)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    override fun close() {
        if (!isClosed.compareAndSet(false, true)) return
        synchronized(pendingLock) {
            hasPending = false
            writeSlot.callback = null
            activeSlot.callback = null
        }
        if (executorDelegate.isInitialized()) {
            executor.execute {
                session?.close(); session = null
                latestDepthFrame = null
            }
            executor.shutdown()
        } else {
            latestDepthFrame = null
        }
    }
}
