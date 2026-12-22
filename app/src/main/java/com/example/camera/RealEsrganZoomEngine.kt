package com.example.camera

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min

data class AiZoomEnhanceResult(
    val bitmap: Bitmap,
    val applied: Boolean,
    val inputWidth: Int,
    val inputHeight: Int,
    val outputWidth: Int,
    val outputHeight: Int,
    val tileCount: Int,
    val inferenceMs: Long,
    val totalMs: Long,
    val acceleratorLabel: String,
    val isGpuAccelerated: Boolean,
    val statusMessage: String
)

/**
 * On-device **Real-ESRGAN General-x4v3** (`SRVGGNetCompact`, 2.34 MB FP16 weights) super-resolution
 * engine powered by **LiteRT 2.3.0** (`Accelerator.GPU` with `FP16_WITH_FP32_ACCUM` -> `FP32`,
 * honest `CPU/XNNPACK` fallback only when GPU is unavailable).
 *
 * Guarantees:
 * - 100% offline: loads bundled `assets/models/realesr_general_x4v3.tflite` with zero download.
 * - Loaded once and reused across captures (never reloads weights per photo).
 * - Memory-safe streaming 2D separable cosine overlap blending (`rowOverlapBuf` + `colOverlapBuf`),
 *   keeping extra blend RAM under ~4 MB even at 12–24 MP+ outputs.
 * - Zero fake enhancement: never silently substitutes bicubic resizing or sharpening when model fails.
 * - Honest diagnostics: never claims GPU acceleration when running on CPU fallback.
 */
class RealEsrganZoomEngine(private val context: Context) : AutoCloseable {

    private val tag = "[AI_ZOOM_ESRGAN]"

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ProCamRealEsrgan").apply { priority = Thread.NORM_PRIORITY }
    }

    private val isClosed = AtomicBoolean(false)
    private val activeCancelFlag = AtomicBoolean(false)

    // Owned strictly by [executor]
    private var env: Environment? = null
    private var session: EsrganSession? = null
    private var initFailed = false

    // Single reusable tile I/O buffers (owned strictly by [executor], zero per-tile GC)
    private val tileInputBuf = FloatArray(RealEsrganZoomMath.INPUT_FLOATS)
    private var tilePixelsScratch = IntArray(RealEsrganZoomMath.TILE_IN * RealEsrganZoomMath.TILE_IN)

    private val vulkanInfo = detectVulkanHardware(context)
    private val memoryClassMb: Int = runCatching {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        am?.memoryClass ?: 256
    }.getOrDefault(256)

    private val _diagnostics = MutableStateFlow(
        AiZoomDiagnostics(
            modelStatus = if (hasBundledModelAsset()) AiZoomModelStatus.UNINITIALIZED else AiZoomModelStatus.UNAVAILABLE,
            vulkanSupported = vulkanInfo.first,
            vulkanVersionLabel = vulkanInfo.second,
            lastError = if (hasBundledModelAsset()) null else "Model asset missing: ${RealEsrganZoomMath.ASSET_PATH}"
        )
    )
    val diagnostics: StateFlow<AiZoomDiagnostics> = _diagnostics.asStateFlow()

    private class EsrganSession(
        val model: CompiledModel,
        val inputs: List<TensorBuffer>,
        val outputs: List<TensorBuffer>,
        val label: String,
        val isGpu: Boolean,
        val fp16: Boolean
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

    private fun hasBundledModelAsset(): Boolean = try {
        context.assets.open(RealEsrganZoomMath.ASSET_PATH).use { true }
    } catch (_: Throwable) {
        false
    }

    /**
     * Asynchronously warms up Real-ESRGAN off the main thread so the first zoomed capture is fast
     * and Settings diagnostics reflect real GPU / CPU status immediately.
     */
    fun warmUpAsync() {
        if (isClosed.get()) return
        executor.execute {
            runCatching { ensureSession() }
                .onFailure { Log.e(tag, "Real-ESRGAN warm-up failed", it) }
        }
    }

    /**
     * Cancels an in-progress tiled super-resolution run cleanly.
     */
    fun cancelCurrent() {
        activeCancelFlag.set(true)
    }

    /**
     * Enhances a zoomed photo using genuine tiled 4× Real-ESRGAN General-x4v3 inference.
     *
     * @param source Decoded upright full captured bitmap (must NOT be recycled by caller until this returns).
     * @param digitalZoomRatio Active sensor-local digital zoom ratio (e.g., 2.0f..10.0f).
     * @param alreadyHalZoomed True if CameraX/Camera2 already digitally cropped & rescaled [source].
     * @param onTileProgress Optional progress callback `(completedTiles, totalTiles)` fired on background thread.
     */
    suspend fun enhanceZoomedCapture(
        source: Bitmap,
        digitalZoomRatio: Float,
        alreadyHalZoomed: Boolean = true,
        onTileProgress: ((Int, Int) -> Unit)? = null
    ): AiZoomEnhanceResult? = withContext(Dispatchers.Default) {
        if (isClosed.get() || source.isRecycled) return@withContext null

        val maxOutPixels = RealEsrganZoomMath.maxOutputPixelsForMemoryClass(memoryClassMb)
        val plan = RealEsrganZoomMath.computeZoomCropPlan(
            origWidth = source.width,
            origHeight = source.height,
            digitalZoomRatio = digitalZoomRatio,
            alreadyHalZoomed = alreadyHalZoomed,
            maxOutputPixels = maxOutPixels
        )
        if (!plan.eligible) return@withContext null

        activeCancelFlag.set(false)
        val deferred = CompletableDeferred<AiZoomEnhanceResult?>()

        executor.execute {
            var cropped: Bitmap? = null
            var inputBmp: Bitmap? = null
            var outputBmp: Bitmap? = null
            val tTotalStart = SystemClock.elapsedRealtime()
            try {
                val activeSession = ensureSession()
                if (activeSession == null) {
                    deferred.complete(null)
                    return@execute
                }
                if (activeCancelFlag.get() || isClosed.get()) {
                    deferred.complete(null)
                    return@execute
                }

                // 1. Extract zoomed ROI (direct slice if uncropped frame, or full frame if HAL already cropped)
                val roiBmp = if (plan.cropLeft == 0 && plan.cropTop == 0 &&
                    plan.cropWidth == source.width && plan.cropHeight == source.height
                ) {
                    source
                } else {
                    Bitmap.createBitmap(
                        source,
                        plan.cropLeft,
                        plan.cropTop,
                        plan.cropWidth,
                        plan.cropHeight
                    ).also { cropped = it }
                }

                // 2. Match effective true sensor input dimensions (never downscale below true zoom resolution)
                val modelInput = if (roiBmp.width == plan.modelInputWidth && roiBmp.height == plan.modelInputHeight) {
                    roiBmp
                } else {
                    Bitmap.createScaledBitmap(
                        roiBmp,
                        plan.modelInputWidth,
                        plan.modelInputHeight,
                        true
                    ).also { inputBmp = it }
                }

                val inW = modelInput.width
                val inH = modelInput.height
                val outW = inW * RealEsrganZoomMath.UPSCALE
                val outH = inH * RealEsrganZoomMath.UPSCALE
                val tiles = RealEsrganZoomMath.computeTileGrid(inW, inH)
                if (tiles.isEmpty()) {
                    deferred.complete(null)
                    return@execute
                }

                Log.i(
                    tag,
                    "Starting AI Zoom Enhance: zoom=${String.format(Locale.US, "%.2f", digitalZoomRatio)}x " +
                        "orig=${source.width}x${source.height} -> input=${inW}x${inH} (${String.format(Locale.US, "%.2f", plan.inputMegapixels)} MP) " +
                        "-> output=${outW}x${outH} (${String.format(Locale.US, "%.2f", plan.outputMegapixels)} MP) " +
                        "tiles=${tiles.size} backend=${activeSession.label} strategy=${plan.cropStrategy}"
                )

                val outBitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                outputBmp = outBitmap

                val tileOut = RealEsrganZoomMath.TILE_OUT
                val overlapOut = RealEsrganZoomMath.OVERLAP_OUT

                // Memory-safe streaming overlap buffers (~3.4 MB total for 12 MP output!)
                val prevRowOverlap = FloatArray(overlapOut * outW * 3)
                val curRowOverlap = FloatArray(overlapOut * outW * 3)
                val prevColOverlap = FloatArray(tileOut * overlapOut * 3)
                val curColOverlap = FloatArray(tileOut * overlapOut * 3)
                val rowPixelsOut = IntArray(tileOut)
                var prevRowDstY = -1
                var prevRowValidH = 0
                var prevColDstX = -1
                var prevColValidW = 0

                val tilesByRow = tiles.groupBy { it.row }.toSortedMap()
                var totalInferenceMs = 0L
                var completedTiles = 0

                for ((rowIdx, rowTiles) in tilesByRow) {
                    var rowDstY = 0
                    var rowValidH = 0
                    prevColDstX = -1
                    prevColValidW = 0

                    for (tile in rowTiles) {
                        if (activeCancelFlag.get() || isClosed.get()) {
                            Log.i(tag, "AI Zoom Enhance cancelled at tile $completedTiles/${tiles.size}")
                            outBitmap.recycle()
                            outputBmp = null
                            deferred.complete(null)
                            return@execute
                        }

                        rowDstY = tile.dstY
                        rowValidH = tile.validOutH

                        // Fill tileInputBuf with edge-replicated padding for border tiles
                        fillTileInput(modelInput, tile, tileInputBuf)

                        val tInf0 = SystemClock.elapsedRealtime()
                        val tileResult = activeSession.run(tileInputBuf)
                        totalInferenceMs += (SystemClock.elapsedRealtime() - tInf0)

                        if (tileResult.size < RealEsrganZoomMath.OUTPUT_FLOATS) {
                            throw IllegalStateException("Unexpected output tensor size: ${tileResult.size}")
                        }

                        val hOverlap = if (tile.col > 0 && prevColDstX >= 0) {
                            RealEsrganZoomMath.computeOverlapWidth(prevColDstX, prevColValidW, tile.dstX)
                                .coerceAtMost(overlapOut)
                        } else 0
                        val vOverlap = if (rowIdx > 0 && prevRowDstY >= 0) {
                            RealEsrganZoomMath.computeOverlapWidth(prevRowDstY, prevRowValidH, tile.dstY)
                                .coerceAtMost(overlapOut)
                        } else 0

                        // Seamless separable 2D cosine feather blend:
                        // 1) Horizontal blend against left tile's saved right edge (in float space).
                        // 2) Save this tile's raw right edge for next tile in the same row.
                        // 3) Vertical blend against previous row's saved horizontally-blended bottom edge.
                        // 4) Save horizontally-blended bottom edge into curRowOverlap for next row.
                        val validOutW = tile.validOutW
                        val validOutH = tile.validOutH
                        val nextColStart = max(0, validOutW - overlapOut)
                        val rowSaveStart = max(0, validOutH - overlapOut)

                        for (y in 0 until validOutH) {
                            val srcRowBase = y * tileOut * 3
                            val dstXStart = tile.dstX
                            val dstYAbs = tile.dstY + y
                            val wy = if (y < vOverlap) {
                                RealEsrganZoomMath.smoothFeatherWeight(y, vOverlap)
                            } else 1f
                            val invWy = 1f - wy

                            for (x in 0 until validOutW) {
                                val p = srcRowBase + x * 3
                                var r = tileResult[p]
                                var g = tileResult[p + 1]
                                var b = tileResult[p + 2]

                                // Save unblended right edge of current tile for the next tile to its right
                                if (x >= nextColStart) {
                                    val cx = x - nextColStart
                                    val cp = (y * overlapOut + cx) * 3
                                    curColOverlap[cp] = r
                                    curColOverlap[cp + 1] = g
                                    curColOverlap[cp + 2] = b
                                }

                                // Horizontal cosine blend with left tile's saved right edge
                                if (x < hOverlap) {
                                    val prevColOffset = prevColValidW - hOverlap + x
                                    val lp = (y * overlapOut + prevColOffset.coerceIn(0, overlapOut - 1)) * 3
                                    val wx = RealEsrganZoomMath.smoothFeatherWeight(x, hOverlap)
                                    val invWx = 1f - wx
                                    r = prevColOverlap[lp] * invWx + r * wx
                                    g = prevColOverlap[lp + 1] * invWx + g * wx
                                    b = prevColOverlap[lp + 2] * invWx + b * wx
                                }

                                // Save horizontally-blended bottom edge for next row's vertical blend
                                if (y >= rowSaveStart) {
                                    val ry = y - rowSaveStart
                                    val rp = (ry * outW + dstXStart + x) * 3
                                    curRowOverlap[rp] = r
                                    curRowOverlap[rp + 1] = g
                                    curRowOverlap[rp + 2] = b
                                }

                                // Vertical cosine blend with previous row's saved bottom edge
                                if (y < vOverlap) {
                                    val prevRowOffset = prevRowValidH - vOverlap + y
                                    val tp = (prevRowOffset.coerceIn(0, overlapOut - 1) * outW + dstXStart + x) * 3
                                    r = prevRowOverlap[tp] * invWy + r * wy
                                    g = prevRowOverlap[tp + 1] * invWy + g * wy
                                    b = prevRowOverlap[tp + 2] * invWy + b * wy
                                }

                                val ri = RealEsrganZoomMath.clampByte(r)
                                val gi = RealEsrganZoomMath.clampByte(g)
                                val bi = RealEsrganZoomMath.clampByte(b)
                                rowPixelsOut[x] = (0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi
                            }

                            outBitmap.setPixels(rowPixelsOut, 0, validOutW, dstXStart, dstYAbs, validOutW, 1)
                        }

                        // Swap horizontal overlap buffer for next tile in this row
                        System.arraycopy(curColOverlap, 0, prevColOverlap, 0, validOutH * overlapOut * 3)
                        prevColDstX = tile.dstX
                        prevColValidW = validOutW

                        completedTiles++
                        onTileProgress?.invoke(completedTiles, tiles.size)
                    }

                    // Copy this row's bottom strip into prevRowOverlap for the next row
                    val stripLen = min(overlapOut, rowValidH) * outW * 3
                    System.arraycopy(curRowOverlap, 0, prevRowOverlap, 0, stripLen)
                    prevRowDstY = rowDstY
                    prevRowValidH = rowValidH
                }

                val totalMs = SystemClock.elapsedRealtime() - tTotalStart
                val msg = "AI Zoom Enhance · ${inW}×${inH} → ${outW}×${outH} (${String.format(Locale.US, "%.1f", plan.outputMegapixels)} MP)"

                _diagnostics.value = _diagnostics.value.copy(
                    modelStatus = AiZoomModelStatus.READY,
                    acceleratorLabel = activeSession.label,
                    isGpuAccelerated = activeSession.isGpu,
                    fp16Active = activeSession.fp16,
                    lastInputWidth = inW,
                    lastInputHeight = inH,
                    lastOutputWidth = outW,
                    lastOutputHeight = outH,
                    lastTileCount = tiles.size,
                    lastInferenceMs = totalInferenceMs,
                    lastTotalMs = totalMs,
                    lastZoomRatio = digitalZoomRatio,
                    lastCropStrategy = plan.cropStrategy,
                    lastError = if (activeSession.isGpu) null else _diagnostics.value.lastError
                )

                Log.i(
                    tag,
                    "Completed AI Zoom Enhance: ${inW}x${inH} -> ${outW}x${outH} (${tiles.size} tiles, " +
                        "infer=${totalInferenceMs}ms, total=${totalMs}ms, backend=${activeSession.label})"
                )

                outputBmp = null // ownership transfers to caller
                deferred.complete(
                    AiZoomEnhanceResult(
                        bitmap = outBitmap,
                        applied = true,
                        inputWidth = inW,
                        inputHeight = inH,
                        outputWidth = outW,
                        outputHeight = outH,
                        tileCount = tiles.size,
                        inferenceMs = totalInferenceMs,
                        totalMs = totalMs,
                        acceleratorLabel = activeSession.label,
                        isGpuAccelerated = activeSession.isGpu,
                        statusMessage = msg
                    )
                )
            } catch (t: Throwable) {
                Log.e(tag, "AI Zoom Enhance failed", t)
                outputBmp?.let { if (!it.isRecycled) it.recycle() }
                _diagnostics.value = _diagnostics.value.copy(
                    lastError = "${t.javaClass.simpleName}: ${t.localizedMessage ?: "inference failed"}"
                )
                deferred.complete(null)
            } finally {
                if (inputBmp != null && inputBmp !== cropped && inputBmp !== source && !inputBmp!!.isRecycled) {
                    inputBmp!!.recycle()
                }
                if (cropped != null && cropped !== source && !cropped!!.isRecycled) {
                    cropped!!.recycle()
                }
            }
        }

        deferred.await()
    }

    private fun fillTileInput(src: Bitmap, tile: EsrganTile, dst: FloatArray) {
        val tileIn = RealEsrganZoomMath.TILE_IN
        val validW = tile.validInW
        val validH = tile.validInH
        if (tilePixelsScratch.size < tileIn * tileIn) {
            tilePixelsScratch = IntArray(tileIn * tileIn)
        }
        src.getPixels(tilePixelsScratch, 0, tileIn, tile.srcX, tile.srcY, validW, validH)

        var outIdx = 0
        for (y in 0 until tileIn) {
            val clampedY = min(y, validH - 1)
            val rowOff = clampedY * tileIn
            for (x in 0 until tileIn) {
                val clampedX = min(x, validW - 1)
                val px = tilePixelsScratch[rowOff + clampedX]
                dst[outIdx++] = ((px ushr 16) and 0xFF) / 255f
                dst[outIdx++] = ((px ushr 8) and 0xFF) / 255f
                dst[outIdx++] = (px and 0xFF) / 255f
            }
        }
    }

    private fun ensureSession(): EsrganSession? {
        session?.let { return it }
        if (initFailed || isClosed.get()) return null
        if (!hasBundledModelAsset()) {
            initFailed = true
            _diagnostics.value = _diagnostics.value.copy(
                modelStatus = AiZoomModelStatus.UNAVAILABLE,
                acceleratorLabel = "AssetMissing",
                isGpuAccelerated = false,
                lastError = "Bundled model asset missing: ${RealEsrganZoomMath.ASSET_PATH}"
            )
            return null
        }

        _diagnostics.value = _diagnostics.value.copy(
            modelStatus = AiZoomModelStatus.LOADING,
            lastError = null
        )

        val localEnv = try {
            env ?: Environment.create().also { env = it }
        } catch (t: Throwable) {
            val reason = "LiteRT Environment init failed: ${t.localizedMessage ?: t.javaClass.simpleName}"
            Log.e(tag, reason, t)
            initFailed = true
            _diagnostics.value = _diagnostics.value.copy(
                modelStatus = AiZoomModelStatus.UNAVAILABLE,
                acceleratorLabel = "Unavailable",
                isGpuAccelerated = false,
                lastError = reason
            )
            return null
        }

        val cacheDir = context.codeCacheDir.apply { if (!exists()) mkdirs() }
        var gpuFailureReason: String? = null

        // 1. Primary: GPU FP16_WITH_FP32_ACCUM (fast Snapdragon Adreno throughput + safe residual accuracy)
        tryCreateGpuSession(
            env = localEnv,
            cacheDir = cacheDir,
            precision = CompiledModel.GpuOptions.Precision.FP16_WITH_FP32_ACCUM,
            cacheKey = "realesr_general_x4v3_fp16a32_v1",
            label = "GPU-FP16A32",
            fp16 = true
        )?.let {
            session = it
            _diagnostics.value = _diagnostics.value.copy(
                modelStatus = AiZoomModelStatus.READY,
                acceleratorLabel = it.label,
                isGpuAccelerated = true,
                fp16Active = true,
                lastError = null
            )
            return it
        } ?: run {
            gpuFailureReason = "GPU FP16A32 initialization or warm-up failed"
        }

        // 2. Secondary GPU: FP32 (handles strict drivers where FP16 overflows)
        tryCreateGpuSession(
            env = localEnv,
            cacheDir = cacheDir,
            precision = CompiledModel.GpuOptions.Precision.FP32,
            cacheKey = "realesr_general_x4v3_fp32_v1",
            label = "GPU-FP32",
            fp16 = false
        )?.let {
            session = it
            _diagnostics.value = _diagnostics.value.copy(
                modelStatus = AiZoomModelStatus.READY,
                acceleratorLabel = it.label,
                isGpuAccelerated = true,
                fp16Active = false,
                lastError = "FP16 unavailable; running on GPU FP32"
            )
            return it
        } ?: run {
            gpuFailureReason = "GPU FP16A32 and GPU FP32 both unavailable on this device"
        }

        // 3. Honest fallback: multi-threaded CPU/XNNPACK (explicitly marks isGpuAccelerated = false!)
        try {
            val weightCache = File(cacheDir, "realesr_general_x4v3_v1.xnnpack_cache")
            val opts = CompiledModel.Options(Accelerator.CPU).apply {
                cpuOptions = CompiledModel.CpuOptions(
                    numThreads = 4,
                    xnnPackFlags = 0x23,
                    xnnPackWeightCachePath = weightCache.path
                )
            }
            val model = CompiledModel.create(context.assets, RealEsrganZoomMath.ASSET_PATH, opts, localEnv)
            val inputs = model.createInputBuffers()
            val outputs = model.createOutputBuffers()
            val cpuSession = EsrganSession(model, inputs, outputs, "CPU/XNNPACK-4T (fallback)", isGpu = false, fp16 = false)
            fillWarmupPattern(tileInputBuf)
            val out = cpuSession.run(tileInputBuf)
            if (RealEsrganZoomMath.isOutputValidAndNonDegenerate(out)) {
                Log.w(tag, "Loaded Real-ESRGAN General-x4v3 on CPU/XNNPACK-4T fallback ($gpuFailureReason)")
                session = cpuSession
                _diagnostics.value = _diagnostics.value.copy(
                    modelStatus = AiZoomModelStatus.READY,
                    acceleratorLabel = cpuSession.label,
                    isGpuAccelerated = false,
                    fp16Active = false,
                    lastError = gpuFailureReason
                )
                return cpuSession
            }
            cpuSession.close()
            Log.e(tag, "CPU/XNNPACK Real-ESRGAN produced degenerate warm-up output")
        } catch (t: Throwable) {
            Log.e(tag, "Failed loading Real-ESRGAN on CPU/XNNPACK", t)
            gpuFailureReason = "${gpuFailureReason ?: "GPU failed"}; CPU failed: ${t.localizedMessage ?: t.javaClass.simpleName}"
        }

        initFailed = true
        _diagnostics.value = _diagnostics.value.copy(
            modelStatus = AiZoomModelStatus.UNAVAILABLE,
            acceleratorLabel = "Unavailable",
            isGpuAccelerated = false,
            fp16Active = false,
            lastError = gpuFailureReason ?: "Unable to initialize Real-ESRGAN runtime"
        )
        return null
    }

    private fun tryCreateGpuSession(
        env: Environment,
        cacheDir: File,
        precision: CompiledModel.GpuOptions.Precision,
        cacheKey: String,
        label: String,
        fp16: Boolean
    ): EsrganSession? {
        return try {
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
            val model = CompiledModel.create(context.assets, RealEsrganZoomMath.ASSET_PATH, opts, env)
            val inputs = model.createInputBuffers()
            val outputs = model.createOutputBuffers()
            val gpuSession = EsrganSession(model, inputs, outputs, label, isGpu = true, fp16 = fp16)
            fillWarmupPattern(tileInputBuf)
            val t0 = SystemClock.elapsedRealtime()
            val warmOut = gpuSession.run(tileInputBuf)
            val warmMs = SystemClock.elapsedRealtime() - t0
            if (!RealEsrganZoomMath.isOutputValidAndNonDegenerate(warmOut)) {
                Log.w(tag, "Real-ESRGAN [$label] failed finite/variance warm-up check")
                gpuSession.close()
                return null
            }
            Log.i(tag, "Loaded Real-ESRGAN General-x4v3 on $label (warm-up=${warmMs}ms)")
            gpuSession
        } catch (t: Throwable) {
            Log.w(tag, "Real-ESRGAN [$label] unavailable: ${t.message}")
            null
        }
    }

    private fun fillWarmupPattern(dst: FloatArray) {
        val w = RealEsrganZoomMath.TILE_IN
        var i = 0
        for (y in 0 until w) {
            val fy = y.toFloat() / w
            for (x in 0 until w) {
                val fx = x.toFloat() / w
                dst[i++] = fx
                dst[i++] = fy
                dst[i++] = (fx + fy) * 0.5f
            }
        }
    }

    override fun close() {
        if (!isClosed.compareAndSet(false, true)) return
        activeCancelFlag.set(true)
        executor.execute {
            runCatching { session?.close() }
            session = null
            runCatching { env?.close() }
            env = null
        }
        executor.shutdown()
    }

    private fun detectVulkanHardware(ctx: Context): Pair<Boolean, String> {
        return try {
            val pm = ctx.packageManager
            val hasLevel = pm.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_LEVEL)
            if (!hasLevel) return false to "Unavailable"
            val version = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val features = pm.systemAvailableFeatures
                val vkFeat = features.firstOrNull { it.name == PackageManager.FEATURE_VULKAN_HARDWARE_VERSION }
                val raw = vkFeat?.version ?: 0
                if (raw != 0) {
                    val major = (raw ushr 22) and 0x3FF
                    val minor = (raw ushr 12) and 0x3FF
                    "v$major.$minor"
                } else "Level 0+"
            } else {
                "Unknown"
            }
            true to version
        } catch (_: Throwable) {
            false to "Check failed"
        }
    }
}
