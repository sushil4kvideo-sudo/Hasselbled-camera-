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
    val overlapIn: Int = RealEsrganZoomMath.OVERLAP_IN,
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
        appendLine("Tiling: ${tileSizeIn}×${tileSizeIn} → ${tileSizeIn * RealEsrganZoomMath.UPSCALE}×${tileSizeIn * RealEsrganZoomMath.UPSCALE} (overlap ${overlapIn}px)")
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
    /** Source crop rectangle inside the decoded bitmap before resizing/feeding Real-ESRGAN. */
    val cropLeft: Int,
    val cropTop: Int,
    val cropWidth: Int,
    val cropHeight: Int,
    /** Exact effective input dimensions fed into Real-ESRGAN (never artificially upscaled). */
    val modelInputWidth: Int,
    val modelInputHeight: Int,
    /** Exact 4x super-resolved output dimensions (always modelInput * 4). */
    val outputWidth: Int,
    val outputHeight: Int,
    val cropStrategy: String
) {
    val inputMegapixels: Double
        get() = (modelInputWidth.toLong() * modelInputHeight.toLong()) / 1_000_000.0
    val outputMegapixels: Double
        get() = (outputWidth.toLong() * outputHeight.toLong()) / 1_000_000.0
}

data class EsrganTile(
    val row: Int,
    val col: Int,
    val srcX: Int,
    val srcY: Int,
    /** Number of valid (unpadded) input pixels inside this tile. */
    val validInW: Int,
    val validInH: Int,
    /** Destination offset in the 4x output image. */
    val dstX: Int,
    val dstY: Int,
    val validOutW: Int,
    val validOutH: Int
)

/**
 * Pure, JVM-testable math for **Real-ESRGAN General-x4v3** tiled 4× super-resolution.
 */
object RealEsrganZoomMath {

    const val ASSET_PATH = "models/realesr_general_x4v3.tflite"
    const val UPSCALE = 4
    const val TILE_IN = 256
    const val TILE_OUT = TILE_IN * UPSCALE // 1024
    const val OVERLAP_IN = 16
    const val OVERLAP_OUT = OVERLAP_IN * UPSCALE // 64
    const val STRIDE_IN = TILE_IN - OVERLAP_IN // 224
    const val STRIDE_OUT = STRIDE_IN * UPSCALE // 896
    const val INPUT_FLOATS = TILE_IN * TILE_IN * 3
    const val OUTPUT_FLOATS = TILE_OUT * TILE_OUT * 3

    /** Minimum sensor-local digital zoom ratio eligible for AI Zoom Enhance. */
    const val MIN_ELIGIBLE_ZOOM_RATIO = 2.0f

    /** Target cap for model input area (~3.1 MP -> ~50 MP 4x max output) to prevent OOM on giant sensors. */
    const val DEFAULT_MAX_INPUT_PIXELS = 3_145_728L

    /**
     * Maximum output pixel count allowed before softly capping input dimensions to fit device memory.
     * On devices with >= 256 MB heap class this easily allows ~12–24 MP+ outputs (0.75 MP -> 12 MP uses 48 MB Bitmap).
     */
    fun maxOutputPixelsForMemoryClass(memoryClassMb: Int): Long = when {
        memoryClassMb >= 512 -> 36_000_000L // up to 36 MP output (e.g., 2.25 MP -> 36 MP)
        memoryClassMb >= 256 -> 24_000_000L // up to 24 MP output (e.g., 1.5 MP -> 24 MP)
        else -> 16_000_000L                 // up to 16 MP output (e.g., 1.0 MP -> 16 MP; covers 0.75 MP -> 12 MP cleanly!)
    }

    fun isEligibleZoom(digitalZoomRatio: Float): Boolean =
        digitalZoomRatio.isFinite() && digitalZoomRatio >= MIN_ELIGIBLE_ZOOM_RATIO - 0.01f

    /**
     * Computes exact crop/input/output plan for a captured photo at [digitalZoomRatio].
     *
     * Handles BOTH real Android HAL behaviors:
     * - [alreadyHalZoomed] = true (standard CameraX/Camera2 `CONTROL_ZOOM_RATIO` output):
     *   The camera HAL has already digitally zoomed & interpolated the image back up to `(origW, origH)`.
     *   We compute the TRUE effective native sensor resolution `(origW / zoom) × (origH / zoom)`
     *   (e.g., 4000×3000 at 4× zoom = 1000×750 = **0.75 MP**!) and feed that native resolution into
     *   Real-ESRGAN so the 4× output is a genuine **4000×3000 = 12 MP** AI reconstruction — never
     *   pointlessly turning an interpolated 12 MP frame into 192 MP!
     * - [alreadyHalZoomed] = false (uncropped full-sensor frame):
     *   Extracts the exact center zoomed crop rectangle `(origW / zoom) × (origH / zoom)` directly
     *   without downscaling, preserving aspect ratio and composition.
     */
    fun computeZoomCropPlan(
        origWidth: Int,
        origHeight: Int,
        digitalZoomRatio: Float,
        alreadyHalZoomed: Boolean = true,
        maxOutputPixels: Long = 24_000_000L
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
        val effW = (origWidth / safeZoom).roundToInt().coerceIn(64, origWidth)
        val effH = (origHeight / safeZoom).roundToInt().coerceIn(64, origHeight)

        val cropLeft: Int
        val cropTop: Int
        val cropW: Int
        val cropH: Int
        val strategy: String
        if (alreadyHalZoomed) {
            // HAL already cropped the sensor ROI and rescaled to (origW, origH).
            cropLeft = 0
            cropTop = 0
            cropW = origWidth
            cropH = origHeight
            strategy = "hal_native_deinterp"
        } else {
            // Uncropped full frame: slice the exact center ROI directly.
            cropW = effW
            cropH = effH
            cropLeft = ((origWidth - cropW) / 2).coerceAtLeast(0)
            cropTop = ((origHeight - cropH) / 2).coerceAtLeast(0)
            strategy = "direct_center_crop"
        }

        // Preserve exact aspect ratio of the cropped region while capping strictly for device memory.
        var inW = effW
        var inH = effH
        val maxInByOut = maxOutputPixels / (UPSCALE.toLong() * UPSCALE.toLong())
        val maxInPixels = min(DEFAULT_MAX_INPUT_PIXELS, maxInByOut).coerceAtLeast(16_384L)
        val currentInPixels = inW.toLong() * inH.toLong()
        if (currentInPixels > maxInPixels) {
            val scale = sqrt(maxInPixels.toDouble() / currentInPixels.toDouble())
            inW = (inW * scale).roundToInt().coerceAtLeast(64)
            inH = (inH * scale).roundToInt().coerceAtLeast(64)
        }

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
     * Generates a deterministic overlapping tile grid covering `[0..inW) × [0..inH)` with zero gaps.
     * Step size is `TILE_IN - OVERLAP_IN` so adjacent tiles share exact `OVERLAP_IN` (`OVERLAP_OUT` at 4×).
     */
    fun computeTileGrid(
        inWidth: Int,
        inHeight: Int,
        tileIn: Int = TILE_IN,
        overlapIn: Int = OVERLAP_IN
    ): List<EsrganTile> {
        if (inWidth <= 0 || inHeight <= 0) return emptyList()
        val strideIn = (tileIn - overlapIn).coerceAtLeast(1)
        val cols = if (inWidth <= tileIn) 1 else ceil((inWidth - tileIn).toDouble() / strideIn.toDouble()).toInt() + 1
        val rows = if (inHeight <= tileIn) 1 else ceil((inHeight - tileIn).toDouble() / strideIn.toDouble()).toInt() + 1

        val tiles = ArrayList<EsrganTile>(rows * cols)
        for (r in 0 until rows) {
            val srcY = if (rows == 1) 0 else min(r * strideIn, max(0, inHeight - tileIn))
            val validInH = min(tileIn, inHeight - srcY)
            for (c in 0 until cols) {
                val srcX = if (cols == 1) 0 else min(c * strideIn, max(0, inWidth - tileIn))
                val validInW = min(tileIn, inWidth - srcX)
                tiles.add(
                    EsrganTile(
                        row = r,
                        col = c,
                        srcX = srcX,
                        srcY = srcY,
                        validInW = validInW,
                        validInH = validInH,
                        dstX = srcX * UPSCALE,
                        dstY = srcY * UPSCALE,
                        validOutW = validInW * UPSCALE,
                        validOutH = validInH * UPSCALE
                    )
                )
            }
        }
        return tiles
    }

    /**
     * Smooth raised-cosine ramp `[0f..1f]` used across overlap strips for seamless tile blending.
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
     * Computes exact overlap width between two adjacent tiles sharing the same row or column.
     */
    fun computeOverlapWidth(prevStart: Int, prevSize: Int, curStart: Int): Int =
        ((prevStart + prevSize) - curStart).coerceAtLeast(0)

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
