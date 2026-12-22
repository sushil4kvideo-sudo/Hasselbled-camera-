package com.example.camera

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

enum class AiZoomModelStatus(val label: String) {
    UNINITIALIZED("Not loaded"),
    LOADING("Loading…"),
    READY("Ready"),
    UNAVAILABLE("Unavailable")
}

data class AiZoomDiagnostics(
    val modelStatus: AiZoomModelStatus = AiZoomModelStatus.UNINITIALIZED,
    val acceleratorLabel: String = "Not initialized",
    val isGpuAccelerated: Boolean = false,
    val vulkanSupported: Boolean = false,
    val vulkanVersionLabel: String = "Unknown",
    val fp16Active: Boolean = false,
    val tileSizeIn: Int = RealEsrganZoomMath.TILE_IN,
    val overlapIn: Int = RealEsrganZoomMath.TILE_PAD_IN,
    val lastError: String? = null,
    val lastInputWidth: Int = 0,
    val lastInputHeight: Int = 0,
    val lastOutputWidth: Int = 0,
    val lastOutputHeight: Int = 0,
    val lastTileCount: Int = 0,
    val lastInferenceMs: Long = 0L,
    val lastTotalMs: Long = 0L,
    val lastZoomRatio: Float = 1.0f,
    val lastCropStrategy: String? = null
) {
    fun toDetailedReport(): String = buildString {
        appendLine("Model: Real-ESRGAN General-x4v3 (SRVGGNetCompact)")
        appendLine("Asset: ${RealEsrganZoomMath.ASSET_PATH} (2.34 MB, FP16 weights)")
        appendLine("Status: ${modelStatus.label}")
        appendLine("Backend: $acceleratorLabel")
        appendLine("GPU accelerated: ${if (isGpuAccelerated) "Yes" else "No"}")
        appendLine("FP16 mode: ${if (fp16Active) "Yes" else "No"}")
        appendLine("Vulkan hardware: ${if (vulkanSupported) "Supported ($vulkanVersionLabel)" else "Not reported"}")
        appendLine("Target output: ~12.0 MP (0.75 MP → 4× super-resolution)")
        appendLine(
            "Tiling: ${tileSizeIn}×${tileSizeIn} (core ${RealEsrganZoomMath.STRIDE_IN}, " +
                "pad ${overlapIn}px, blend ${RealEsrganZoomMath.FEATHER_OUT}px)"
        )
        if (lastInputWidth > 0 && lastOutputWidth > 0) {
            val inMp = (lastInputWidth.toLong() * lastInputHeight.toLong()) / 1_000_000.0
            val outMp = (lastOutputWidth.toLong() * lastOutputHeight.toLong()) / 1_000_000.0
            appendLine("Last zoom: ${String.format(java.util.Locale.US, "%.2f", lastZoomRatio)}× (${lastCropStrategy ?: "auto"})")
            appendLine("Last input: ${lastInputWidth}×${lastInputHeight} (${String.format(java.util.Locale.US, "%.2f", inMp)} MP)")
            appendLine("Last output: ${lastOutputWidth}×${lastOutputHeight} (${String.format(java.util.Locale.US, "%.2f", outMp)} MP)")
            appendLine("Tiles processed: $lastTileCount")
            appendLine("Inference time: ${lastInferenceMs} ms (total ${lastTotalMs} ms)")
        } else {
            appendLine("Last enhancement: None yet")
        }
        if (!lastError.isNullOrBlank()) {
            appendLine("Diagnostic note: $lastError")
        }
    }.trimEnd()
}

data class ZoomCropPlan(
    /** True if AI Zoom Enhance should process this capture. */
    val eligible: Boolean,
    /** Source crop rectangle inside the decoded bitmap before preparing the model input. */
    val cropLeft: Int,
    val cropTop: Int,
    val cropWidth: Int,
    val cropHeight: Int,
    /** Exact aspect-preserving ~0.75 MP input dimensions fed into Real-ESRGAN. */
    val modelInputWidth: Int,
    val modelInputHeight: Int,
    /** Exact 4x super-resolved output dimensions (always modelInput * 4, ~12 MP). */
    val outputWidth: Int,
    val outputHeight: Int,
    val cropStrategy: String
) {
    val inputMegapixels: Double
        get() = (modelInputWidth.toLong() * modelInputHeight.toLong()) / 1_000_000.0
    val outputMegapixels: Double
        get() = (outputWidth.toLong() * outputHeight.toLong()) / 1_000_000.0
}

/**
 * Reflect-padded tile descriptor using fixed interior core stride so adjacent tiles share
 * identical real CNN context on every interior seam (eliminating offsets and edge streaks).
 */
data class EsrganTile(
    val row: Int,
    val col: Int,
    /** Non-overlapping core origin in the model input image `[0..inW) × [0..inH)`. */
    val coreX: Int,
    val coreY: Int,
    /** Non-overlapping core size in the model input image. */
    val coreW: Int,
    val coreH: Int,
    /** Top-left corner of the padded `TILE_IN × TILE_IN` CNN input window (may be negative near outer border). */
    val inputOriginX: Int,
    val inputOriginY: Int,
    /** Corresponding top-left global coordinate of the `TILE_OUT × TILE_OUT` CNN output buffer. */
    val dstOriginX: Int,
    val dstOriginY: Int,
    /** Exact core origin & size in the 4× output image. */
    val coreOutX: Int,
    val coreOutY: Int,
    val coreOutW: Int,
    val coreOutH: Int,
    /** Inclusive-exclusive write rectangle in global 4× output space (extends left/up by `FEATHER_OUT` for seam blend). */
    val writeX0: Int,
    val writeY0: Int,
    val writeX1: Int,
    val writeY1: Int,
    val leftFeatherPx: Int,
    val topFeatherPx: Int
)

/**
 * Pure, JVM-testable math for **Real-ESRGAN General-x4v3** tiled 4× super-resolution.
 */
object RealEsrganZoomMath {

    const val ASSET_PATH = "models/realesr_general_x4v3.tflite"
    const val UPSCALE = 4
    const val TILE_IN = 256
    const val TILE_OUT = TILE_IN * UPSCALE // 1024

    /** Context halo on every side of each tile's core so 33 conv layers see identical real neighbors at seams. */
    const val TILE_PAD_IN = 16
    const val TILE_PAD_OUT = TILE_PAD_IN * UPSCALE // 64

    /** Usable interior core stride per tile (256 - 2*16 = 224 input -> 896 output). */
    const val STRIDE_IN = TILE_IN - (TILE_PAD_IN * 2) // 224
    const val STRIDE_OUT = STRIDE_IN * UPSCALE // 896

    /** Smooth raised-cosine blend apron strictly inside the valid `TILE_PAD_OUT` (64 px) context halo. */
    const val FEATHER_OUT = 32

    const val INPUT_FLOATS = TILE_IN * TILE_IN * 3
    const val OUTPUT_FLOATS = TILE_OUT * TILE_OUT * 3

    /** Minimum sensor-local digital zoom ratio eligible for AI Zoom Enhance. */
    const val MIN_ELIGIBLE_ZOOM_RATIO = 2.0f

    /** Target final super-resolved output (~12 MP) and corresponding 4× model input (~0.75 MP). */
    const val TARGET_OUTPUT_PIXELS = 12_000_000L
    const val TARGET_INPUT_PIXELS = TARGET_OUTPUT_PIXELS / (UPSCALE.toLong() * UPSCALE.toLong()) // 750_000L

    /** Keep memory cap safely above 12 MP even on smaller heap devices. */
    fun maxOutputPixelsForMemoryClass(memoryClassMb: Int): Long = when {
        memoryClassMb >= 512 -> 16_000_000L
        memoryClassMb >= 256 -> 12_500_000L
        else -> 12_000_000L
    }

    fun isEligibleZoom(digitalZoomRatio: Float): Boolean =
        digitalZoomRatio.isFinite() && digitalZoomRatio >= MIN_ELIGIBLE_ZOOM_RATIO - 0.01f

    /**
     * Computes exact aspect-preserving crop/input/output dimensions targeting **~12 MP final output**
     * (from **~0.75 MP** Real-ESRGAN input at 4× spatial upscaling), regardless of zoom factor (2×..10×+).
     *
     * Examples:
     * - 4:3 (4000×3000) -> 1000×750 (0.75 MP) -> 4000×3000 (12.00 MP)
     * - 3:4 (3072×4096) -> 750×1000 (0.75 MP) -> 3000×4000 (12.00 MP)
     * - 1:1 (3464×3464) -> 866×866  (0.75 MP) -> 3464×3464 (12.00 MP)
     * - 16:9 (3840×2160) -> 1155×650 (0.75 MP) -> 4620×2600 (12.01 MP)
     */
    fun computeZoomCropPlan(
        origWidth: Int,
        origHeight: Int,
        digitalZoomRatio: Float,
        alreadyHalZoomed: Boolean = true,
        targetOutputPixels: Long = TARGET_OUTPUT_PIXELS,
        maxOutputPixels: Long = 16_000_000L
    ): ZoomCropPlan {
        if (origWidth <= 0 || origHeight <= 0 || !isEligibleZoom(digitalZoomRatio)) {
            return ZoomCropPlan(
                eligible = false,
                cropLeft = 0,
                cropTop = 0,
                cropWidth = origWidth.coerceAtLeast(0),
                cropHeight = origHeight.coerceAtLeast(0),
                modelInputWidth = origWidth.coerceAtLeast(0),
                modelInputHeight = origHeight.coerceAtLeast(0),
                outputWidth = origWidth.coerceAtLeast(0),
                outputHeight = origHeight.coerceAtLeast(0),
                cropStrategy = "not_eligible"
            )
        }

        val safeZoom = digitalZoomRatio.coerceIn(MIN_ELIGIBLE_ZOOM_RATIO, 20f)
        val cropLeft: Int
        val cropTop: Int
        val cropW: Int
        val cropH: Int
        val strategy: String
        if (alreadyHalZoomed) {
            // HAL already cropped the zoomed sensor region and scaled it to (origW, origH).
            cropLeft = 0
            cropTop = 0
            cropW = origWidth
            cropH = origHeight
            strategy = "hal_zoom_target_12mp"
        } else {
            // Uncropped full frame: slice the exact center zoomed ROI first.
            cropW = (origWidth / safeZoom).roundToInt().coerceIn(64, origWidth)
            cropH = (origHeight / safeZoom).roundToInt().coerceIn(64, origHeight)
            cropLeft = ((origWidth - cropW) / 2).coerceAtLeast(0)
            cropTop = ((origHeight - cropH) / 2).coerceAtLeast(0)
            strategy = "center_crop_target_12mp"
        }

        // Compute exact aspect-preserving ~0.75 MP model input so 4× Real-ESRGAN ALWAYS outputs ~12 MP.
        val effectiveTargetOut = min(targetOutputPixels, maxOutputPixels).coerceAtLeast(262_144L)
        val targetInPixels = effectiveTargetOut.toDouble() / (UPSCALE * UPSCALE).toDouble()
        val aspect = cropW.toDouble() / cropH.toDouble()
        val inH = sqrt(targetInPixels / aspect).roundToInt().coerceAtLeast(64)
        val inW = (inH * aspect).roundToInt().coerceAtLeast(64)

        return ZoomCropPlan(
            eligible = true,
            cropLeft = cropLeft,
            cropTop = cropTop,
            cropWidth = cropW,
            cropHeight = cropH,
            modelInputWidth = inW,
            modelInputHeight = inH,
            outputWidth = inW * UPSCALE,
            outputHeight = inH * UPSCALE,
            cropStrategy = strategy
        )
    }

    /**
     * Generates a reflect-padded tile grid with fixed non-overlapping core stride (`STRIDE_IN = 224`).
     * Every interior pixel belongs to an exact tile core with `TILE_PAD_IN = 16` real neighboring pixels
     * on every interior side, and overlapping writes occur ONLY inside that valid halo (`FEATHER_OUT = 32 px`).
     */
    fun computeTileGrid(
        inWidth: Int,
        inHeight: Int,
        strideIn: Int = STRIDE_IN,
        padIn: Int = TILE_PAD_IN,
        featherOut: Int = FEATHER_OUT
    ): List<EsrganTile> {
        if (inWidth <= 0 || inHeight <= 0) return emptyList()
        val safeStride = strideIn.coerceAtLeast(1)
        val safeFeather = featherOut.coerceIn(0, padIn * UPSCALE)
        val cols = ceil(inWidth.toDouble() / safeStride.toDouble()).toInt().coerceAtLeast(1)
        val rows = ceil(inHeight.toDouble() / safeStride.toDouble()).toInt().coerceAtLeast(1)

        val tiles = ArrayList<EsrganTile>(rows * cols)
        for (r in 0 until rows) {
            val coreY = r * safeStride
            val coreH = min(safeStride, inHeight - coreY)
            val inputOriginY = coreY - padIn
            val dstOriginY = inputOriginY * UPSCALE
            val coreOutY = coreY * UPSCALE
            val coreOutH = coreH * UPSCALE
            val topFeather = if (r > 0) min(safeFeather, coreOutY) else 0
            val writeY0 = coreOutY - topFeather
            val writeY1 = coreOutY + coreOutH

            for (c in 0 until cols) {
                val coreX = c * safeStride
                val coreW = min(safeStride, inWidth - coreX)
                val inputOriginX = coreX - padIn
                val dstOriginX = inputOriginX * UPSCALE
                val coreOutX = coreX * UPSCALE
                val coreOutW = coreW * UPSCALE
                val leftFeather = if (c > 0) min(safeFeather, coreOutX) else 0
                val writeX0 = coreOutX - leftFeather
                val writeX1 = coreOutX + coreOutW

                tiles.add(
                    EsrganTile(
                        row = r,
                        col = c,
                        coreX = coreX,
                        coreY = coreY,
                        coreW = coreW,
                        coreH = coreH,
                        inputOriginX = inputOriginX,
                        inputOriginY = inputOriginY,
                        dstOriginX = dstOriginX,
                        dstOriginY = dstOriginY,
                        coreOutX = coreOutX,
                        coreOutY = coreOutY,
                        coreOutW = coreOutW,
                        coreOutH = coreOutH,
                        writeX0 = writeX0,
                        writeY0 = writeY0,
                        writeX1 = writeX1,
                        writeY1 = writeY1,
                        leftFeatherPx = leftFeather,
                        topFeatherPx = topFeather
                    )
                )
            }
        }
        return tiles
    }

    /**
     * Symmetric reflection indexing at image outer boundaries (zero hard border replication).
     * Always returns an index strictly inside `[0, size)`.
     */
    fun mirrorIndex(index: Int, size: Int): Int {
        if (size <= 1) return 0
        var i = index
        val period = (size - 1) * 2
        if (i < 0) i = -i
        i %= period
        if (i >= size) i = period - i
        return i.coerceIn(0, size - 1)
    }

    /**
     * Smooth raised-cosine ramp `[0f..1f]` used across the overlap apron for seamless tile blending.
     */
    fun smoothFeatherWeight(position: Int, overlapSize: Int): Float {
        if (overlapSize <= 1) return 1f
        val t = (position.toFloat() / (overlapSize - 1).toFloat()).coerceIn(0f, 1f)
        return (0.5 - 0.5 * cos(t * PI)).toFloat()
    }

    /**
     * Validates that a warm-up tile output contains finite, non-constant, non-black values.
     */
    fun isOutputValidAndNonDegenerate(output: FloatArray): Boolean {
        if (output.isEmpty()) return false
        var minV = Float.POSITIVE_INFINITY
        var maxV = Float.NEGATIVE_INFINITY
        val step = max(1, output.size / 4096)
        var i = 0
        while (i < output.size) {
            val v = output[i]
            if (!v.isFinite()) return false
            if (v < minV) minV = v
            if (v > maxV) maxV = v
            i += step
        }
        return (maxV - minV) > 0.02f && maxV > 0.05f
    }

    fun clampByte(v: Float): Int {
        if (!v.isFinite()) return 0
        return (v.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
    }

    /**
     * Keeps output pixel aspect error measurable for unit tests & diagnostics.
     */
    fun aspectRatioError(inW: Int, inH: Int, outW: Int, outH: Int): Float {
        if (inW <= 0 || inH <= 0 || outW <= 0 || outH <= 0) return 1f
        val inRatio = inW.toFloat() / inH.toFloat()
        val outRatio = outW.toFloat() / outH.toFloat()
        return abs(inRatio - outRatio) / inRatio
    }
}
