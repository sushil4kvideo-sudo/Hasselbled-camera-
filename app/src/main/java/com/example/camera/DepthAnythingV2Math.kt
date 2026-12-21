package com.example.camera

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure-Kotlin, zero-GC math pipeline for **Depth Anything V2 Small** (`depth_anything_v2_small_wi8.tflite`).
 *
 * Verified model contract (LiteRT FlatBuffer):
 * - Asset path: `models/depth_anything_v2_small_wi8.tflite` (27,678,560 bytes, Apache 2.0)
 * - Input  `[1, 392, 518, 3]` FLOAT32 RGB in `[0.0, 1.0]` (ImageNet normalization is inside the graph)
 * - Output `[1, 392, 518]`    FLOAT32 relative disparity (bigger value = closer to camera)
 *
 * For portrait frames (`uprightH > uprightW`), input is cleanly transposed into the landscape
 * `[518 x 392]` tensor so the DINOv2 ViT backbone keeps maximum spatial detail on subjects,
 * and output is un-transposed back into upright camera display coordinates.
 */
object DepthAnythingV2Math {

    const val ASSET_PATH = "models/depth_anything_v2_small_wi8.tflite"
    const val INPUT_W = 518
    const val INPUT_H = 392
    const val OUTPUT_W = 518
    const val OUTPUT_H = 392
    const val INPUT_FLOATS = INPUT_W * INPUT_H * 3
    const val OUTPUT_FLOATS = OUTPUT_W * OUTPUT_H

    /** Working upright depth/mask resolution uploaded to GPU for real-time optical bokeh. */
    const val LIVE_MASK_W = 256
    const val LIVE_MASK_H = 256

    /** Working upright depth/mask resolution used for high-precision final photo compositing. */
    const val CAPTURE_DEPTH_LONG_SIDE = 512

    /** Maximum target inference latency budget (ms) for real-time monitoring. */
    const val TARGET_MAX_LATENCY_MS = 50f

    /**
     * Exact coordinate transform between the upright camera image and the model's landscape tensor.
     */
    data class DepthTransformSpec(
        val uprightW: Int,
        val uprightH: Int,
        val transposed: Boolean,
        val rotationDegrees: Int,
        val mirrorHorizontal: Boolean
    )

    /**
     * Running percentile normalization state with hysteresis so depth maps never jump or pump
     * when a bright lamp, hand, or distant wall briefly enters the edge of the frame.
     */
    class DisparityNormState {
        var initialized = false
        var lo = 0f
        var hi = 1f

        fun reset() {
            initialized = false
            lo = 0f
            hi = 1f
        }
    }

    /**
     * Rolling p50/p95/max latency tracker separating preprocessing, inference, and postprocessing.
     */
    data class DepthLatencyStats(
        val sampleCount: Int,
        val acceleratorLabel: String,
        val preprocessP50Ms: Float,
        val inferP50Ms: Float,
        val postprocessP50Ms: Float,
        val totalP50Ms: Float,
        val inferP95Ms: Float,
        val totalP95Ms: Float,
        val inferMaxMs: Float,
        val totalMaxMs: Float
    ) {
        val meets50msTarget: Boolean get() = sampleCount > 0 && inferMaxMs <= TARGET_MAX_LATENCY_MS
    }

    class DepthLatencyTracker(private val capacity: Int = 120) {
        private val preBuf = FloatArray(capacity)
        private val infBuf = FloatArray(capacity)
        private val postBuf = FloatArray(capacity)
        private val totBuf = FloatArray(capacity)
        private val sortTmp = FloatArray(capacity)
        private var writeIdx = 0
        private var count = 0

        @Synchronized
        fun record(preprocessMs: Float, inferMs: Float, postprocessMs: Float) {
            val total = preprocessMs + inferMs + postprocessMs
            preBuf[writeIdx] = preprocessMs
            infBuf[writeIdx] = inferMs
            postBuf[writeIdx] = postprocessMs
            totBuf[writeIdx] = total
            writeIdx = (writeIdx + 1) % capacity
            if (count < capacity) count++
        }

        @Synchronized
        fun reset() {
            writeIdx = 0
            count = 0
        }

        @Synchronized
        fun snapshot(acceleratorLabel: String): DepthLatencyStats {
            if (count == 0) {
                return DepthLatencyStats(0, acceleratorLabel, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)
            }
            return DepthLatencyStats(
                sampleCount = count,
                acceleratorLabel = acceleratorLabel,
                preprocessP50Ms = percentile(preBuf, count, 0.50f),
                inferP50Ms = percentile(infBuf, count, 0.50f),
                postprocessP50Ms = percentile(postBuf, count, 0.50f),
                totalP50Ms = percentile(totBuf, count, 0.50f),
                inferP95Ms = percentile(infBuf, count, 0.95f),
                totalP95Ms = percentile(totBuf, count, 0.95f),
                inferMaxMs = maxVal(infBuf, count),
                totalMaxMs = maxVal(totBuf, count)
            )
        }

        private fun percentile(buf: FloatArray, n: Int, q: Float): Float {
            System.arraycopy(buf, 0, sortTmp, 0, n)
            java.util.Arrays.sort(sortTmp, 0, n)
            val idx = ((n - 1) * q).roundToInt().coerceIn(0, n - 1)
            return sortTmp[idx]
        }

        private fun maxVal(buf: FloatArray, n: Int): Float {
            var m = 0f
            for (i in 0 until n) if (buf[i] > m) m = buf[i]
            return m
        }
    }

    /**
     * Zero-Bitmap bilinear YUV_420_888 (planar or semi-planar NV12/NV21) sampler directly into
     * the NHWC `[1, 392, 518, 3]` FLOAT32 RGB `[0, 1]` input tensor required by Depth Anything V2.
     */
    fun fillInputTensorFromYuv(
        yBytes: ByteArray,
        uBytes: ByteArray?,
        vBytes: ByteArray?,
        uvInterleaved: ByteArray?,
        uvSwapVU: Boolean,
        srcW: Int,
        srcH: Int,
        rotationDegrees: Int,
        mirrorHorizontal: Boolean,
        outTensor: FloatArray,
        outGuideLuma: FloatArray? = null,
        guideW: Int = LIVE_MASK_W,
        guideH: Int = LIVE_MASK_H
    ): DepthTransformSpec {
        val rot = ((rotationDegrees % 360) + 360) % 360
        val uprightW = if (rot == 90 || rot == 270) srcH else srcW
        val uprightH = if (rot == 90 || rot == 270) srcW else srcH
        val transposed = uprightH > uprightW

        val maxSx = (srcW - 1).coerceAtLeast(0)
        val maxSy = (srcH - 1).coerceAtLeast(0)
        val halfW = (srcW / 2).coerceAtLeast(1)
        val halfH = (srcH / 2).coerceAtLeast(1)
        val uprightMaxX = (uprightW - 1).coerceAtLeast(0).toFloat()
        val uprightMaxY = (uprightH - 1).coerceAtLeast(0).toFloat()

        // Fill NHWC [INPUT_H, INPUT_W, 3] RGB in [0, 1]
        var tOut = 0
        for (ty in 0 until INPUT_H) {
            val tv = ty.toFloat() / (INPUT_H - 1)
            for (tx in 0 until INPUT_W) {
                val tu = tx.toFloat() / (INPUT_W - 1)
                // If upright frame is portrait, transpose (u, v) <-> (v, u) so subject spans full 518 long side
                val uNorm = if (transposed) tv else tu
                val vNorm = if (transposed) tu else tv
                var ux = uNorm * uprightMaxX
                val uy = vNorm * uprightMaxY
                if (mirrorHorizontal) ux = uprightMaxX - ux

                val fsx: Float
                val fsy: Float
                when (rot) {
                    90 -> { fsx = uy; fsy = maxSy - ux }
                    180 -> { fsx = maxSx - ux; fsy = maxSy - uy }
                    270 -> { fsx = maxSx - uy; fsy = ux }
                    else -> { fsx = ux; fsy = uy }
                }
                val sx = fsx.coerceIn(0f, maxSx.toFloat())
                val sy = fsy.coerceIn(0f, maxSy.toFloat())
                val x0 = sx.toInt()
                val y0 = sy.toInt()
                val x1 = (x0 + 1).coerceAtMost(maxSx)
                val y1 = (y0 + 1).coerceAtMost(maxSy)
                val fx = sx - x0
                val fy = sy - y0

                val row0 = y0 * srcW
                val row1 = y1 * srcW
                val y00 = yBytes[row0 + x0].toInt() and 0xFF
                val y10 = yBytes[row0 + x1].toInt() and 0xFF
                val y01 = yBytes[row1 + x0].toInt() and 0xFF
                val y11 = yBytes[row1 + x1].toInt() and 0xFF
                val yTop = y00 + (y10 - y00) * fx
                val yBot = y01 + (y11 - y01) * fx
                val yVal = (yTop + (yBot - yTop) * fy) / 255f

                val cx = (sx.roundToInt() shr 1).coerceIn(0, halfW - 1)
                val cy = (sy.roundToInt() shr 1).coerceIn(0, halfH - 1)
                val cIdx = cy * halfW + cx
                val uRaw: Int
                val vRaw: Int
                if (uvInterleaved != null) {
                    val p = cIdx * 2
                    if (uvSwapVU) {
                        vRaw = uvInterleaved[p].toInt() and 0xFF
                        uRaw = uvInterleaved[p + 1].toInt() and 0xFF
                    } else {
                        uRaw = uvInterleaved[p].toInt() and 0xFF
                        vRaw = uvInterleaved[p + 1].toInt() and 0xFF
                    }
                } else {
                    uRaw = uBytes!![cIdx].toInt() and 0xFF
                    vRaw = vBytes!![cIdx].toInt() and 0xFF
                }
                val uVal = uRaw / 255f - 0.5f
                val vVal = vRaw / 255f - 0.5f

                // Full-range BT.709 YUV -> RGB [0, 1]
                outTensor[tOut] = (yVal + 1.5748f * vVal).coerceIn(0f, 1f)
                outTensor[tOut + 1] = (yVal - 0.187324f * uVal - 0.468124f * vVal).coerceIn(0f, 1f)
                outTensor[tOut + 2] = (yVal + 1.8556f * uVal).coerceIn(0f, 1f)
                tOut += 3
            }
        }

        // Optional upright luminance guide for edge-aware guided filter refinement
        if (outGuideLuma != null && guideW > 0 && guideH > 0) {
            val invGw = if (guideW > 1) uprightMaxX / (guideW - 1) else 0f
            val invGh = if (guideH > 1) uprightMaxY / (guideH - 1) else 0f
            for (gy in 0 until guideH) {
                val uy = gy * invGh
                val gRow = gy * guideW
                for (gx in 0 until guideW) {
                    var ux = gx * invGw
                    if (mirrorHorizontal) ux = uprightMaxX - ux
                    val fsx: Float
                    val fsy: Float
                    when (rot) {
                        90 -> { fsx = uy; fsy = maxSy - ux }
                        180 -> { fsx = maxSx - ux; fsy = maxSy - uy }
                        270 -> { fsx = maxSx - uy; fsy = ux }
                        else -> { fsx = ux; fsy = uy }
                    }
                    val sx = fsx.coerceIn(0f, maxSx.toFloat())
                    val sy = fsy.coerceIn(0f, maxSy.toFloat())
                    val x0 = sx.toInt()
                    val y0 = sy.toInt()
                    val x1 = (x0 + 1).coerceAtMost(maxSx)
                    val y1 = (y0 + 1).coerceAtMost(maxSy)
                    val fx = sx - x0
                    val fy = sy - y0
                    val y00 = yBytes[y0 * srcW + x0].toInt() and 0xFF
                    val y10 = yBytes[y0 * srcW + x1].toInt() and 0xFF
                    val y01 = yBytes[y1 * srcW + x0].toInt() and 0xFF
                    val y11 = yBytes[y1 * srcW + x1].toInt() and 0xFF
                    val top = y00 + (y10 - y00) * fx
                    val bot = y01 + (y11 - y01) * fx
                    outGuideLuma[gRow + gx] = (top + (bot - top) * fy) / 255f
                }
            }
        }

        return DepthTransformSpec(uprightW, uprightH, transposed, rot, mirrorHorizontal)
    }

    /**
     * Zero-allocation bilinear ARGB sampler into `[1, 392, 518, 3]` FLOAT32 RGB `[0, 1]`
     * for final captured Back Camera photographs (exact orientation parity with live preview).
     */
    fun fillInputTensorFromArgb(
        srcArgb: IntArray,
        srcW: Int,
        srcH: Int,
        outTensor: FloatArray,
        outGuideLuma: FloatArray? = null,
        guideW: Int = 0,
        guideH: Int = 0
    ): DepthTransformSpec {
        val transposed = srcH > srcW
        val maxX = (srcW - 1).coerceAtLeast(0).toFloat()
        val maxY = (srcH - 1).coerceAtLeast(0).toFloat()
        val inv255 = 1f / 255f

        var tOut = 0
        for (ty in 0 until INPUT_H) {
            val tv = ty.toFloat() / (INPUT_H - 1)
            for (tx in 0 until INPUT_W) {
                val tu = tx.toFloat() / (INPUT_W - 1)
                val uNorm = if (transposed) tv else tu
                val vNorm = if (transposed) tu else tv
                val sx = (uNorm * maxX).coerceIn(0f, maxX)
                val sy = (vNorm * maxY).coerceIn(0f, maxY)
                val x0 = sx.toInt()
                val y0 = sy.toInt()
                val x1 = (x0 + 1).coerceAtMost(srcW - 1)
                val y1 = (y0 + 1).coerceAtMost(srcH - 1)
                val fx = sx - x0
                val fy = sy - y0

                val p00 = srcArgb[y0 * srcW + x0]
                val p10 = srcArgb[y0 * srcW + x1]
                val p01 = srcArgb[y1 * srcW + x0]
                val p11 = srcArgb[y1 * srcW + x1]

                val r = bilerpChannel(p00, p10, p01, p11, 16, fx, fy) * inv255
                val g = bilerpChannel(p00, p10, p01, p11, 8, fx, fy) * inv255
                val b = bilerpChannel(p00, p10, p01, p11, 0, fx, fy) * inv255
                outTensor[tOut] = r.coerceIn(0f, 1f)
                outTensor[tOut + 1] = g.coerceIn(0f, 1f)
                outTensor[tOut + 2] = b.coerceIn(0f, 1f)
                tOut += 3
            }
        }

        if (outGuideLuma != null && guideW > 0 && guideH > 0) {
            val invGw = if (guideW > 1) maxX / (guideW - 1) else 0f
            val invGh = if (guideH > 1) maxY / (guideH - 1) else 0f
            for (gy in 0 until guideH) {
                val sy = (gy * invGh).toInt().coerceIn(0, srcH - 1)
                val sRow = sy * srcW
                val gRow = gy * guideW
                for (gx in 0 until guideW) {
                    val sx = (gx * invGw).toInt().coerceIn(0, srcW - 1)
                    val p = srcArgb[sRow + sx]
                    val r = (p ushr 16) and 0xFF
                    val g = (p ushr 8) and 0xFF
                    val b = p and 0xFF
                    outGuideLuma[gRow + gx] = (0.2126f * r + 0.7152f * g + 0.0722f * b) * inv255
                }
            }
        }

        return DepthTransformSpec(srcW, srcH, transposed, rotationDegrees = 0, mirrorHorizontal = false)
    }

    private fun bilerpChannel(p00: Int, p10: Int, p01: Int, p11: Int, shift: Int, fx: Float, fy: Float): Float {
        val c00 = (p00 ushr shift) and 0xFF
        val c10 = (p10 ushr shift) and 0xFF
        val c01 = (p01 ushr shift) and 0xFF
        val c11 = (p11 ushr shift) and 0xFF
        val top = c00 + (c10 - c00) * fx
        val bot = c01 + (c11 - c01) * fx
        return top + (bot - top) * fy
    }

    /**
     * Sanity-checks raw Depth Anything V2 output to detect NaN, Inf, or degenerate flat FP16 GPU collapse.
     */
    fun isOutputValidAndNonDegenerate(rawDisparity: FloatArray, stride: Int = 64): Boolean {
        if (rawDisparity.size < OUTPUT_FLOATS) return false
        var minV = Float.POSITIVE_INFINITY
        var maxV = Float.NEGATIVE_INFINITY
        var i = 0
        while (i < OUTPUT_FLOATS) {
            val v = rawDisparity[i]
            if (!v.isFinite()) return false
            if (v < minV) minV = v
            if (v > maxV) maxV = v
            i += stride
        }
        return (maxV - minV) > 1e-4f
    }

    /**
     * Un-transposes raw `[1, 392, 518]` Depth Anything V2 relative disparity (bigger = nearer)
     * into an upright `outW x outH` map normalized to `[0, 1]` using robust p02..p98 percentiles
     * with optional temporal hysteresis to prevent exposure/edge depth pumping.
     */
    fun extractAndNormalizeDisparity(
        rawDisparity: FloatArray,
        spec: DepthTransformSpec,
        outDisparity: FloatArray,
        outW: Int,
        outH: Int,
        normState: DisparityNormState? = null,
        percentileScratch: FloatArray? = null
    ): Boolean {
        val n = outW * outH
        if (rawDisparity.size < OUTPUT_FLOATS || outDisparity.size < n || n <= 0) return false

        // 1. Sample raw disparity back into upright coordinates
        val invW = if (outW > 1) 1f / (outW - 1) else 0f
        val invH = if (outH > 1) 1f / (outH - 1) else 0f
        var minRaw = Float.POSITIVE_INFINITY
        var maxRaw = Float.NEGATIVE_INFINITY

        for (y in 0 until outH) {
            val vNorm = y * invH
            val row = y * outW
            for (x in 0 until outW) {
                val uNorm = x * invW
                // Invert transpose performed in fillInputTensor
                val txNorm = if (spec.transposed) vNorm else uNorm
                val tyNorm = if (spec.transposed) uNorm else vNorm
                val fx = txNorm * (OUTPUT_W - 1)
                val fy = tyNorm * (OUTPUT_H - 1)
                val x0 = fx.toInt().coerceIn(0, OUTPUT_W - 1)
                val y0 = fy.toInt().coerceIn(0, OUTPUT_H - 1)
                val x1 = (x0 + 1).coerceAtMost(OUTPUT_W - 1)
                val y1 = (y0 + 1).coerceAtMost(OUTPUT_H - 1)
                val wx = fx - x0
                val wy = fy - y0
                val d00 = rawDisparity[y0 * OUTPUT_W + x0]
                val d10 = rawDisparity[y0 * OUTPUT_W + x1]
                val d01 = rawDisparity[y1 * OUTPUT_W + x0]
                val d11 = rawDisparity[y1 * OUTPUT_W + x1]
                val top = d00 + (d10 - d00) * wx
                val bot = d01 + (d11 - d01) * wx
                val d = top + (bot - top) * wy
                if (!d.isFinite()) return false
                outDisparity[row + x] = d
                if (d < minRaw) minRaw = d
                if (d > maxRaw) maxRaw = d
            }
        }
        if ((maxRaw - minRaw) <= 1e-4f) return false

        // 2. Robust p02..p98 percentile bounds (ignores tiny outlier pixels / specular noise)
        val scratchSize = min(n, 1024)
        val sampleBuf = if (percentileScratch != null && percentileScratch.size >= scratchSize) {
            percentileScratch
        } else {
            FloatArray(scratchSize)
        }
        val stride = max(1, n / scratchSize)
        var sCount = 0
        var idx = 0
        while (idx < n && sCount < scratchSize) {
            sampleBuf[sCount++] = outDisparity[idx]
            idx += stride
        }
        java.util.Arrays.sort(sampleBuf, 0, sCount)
        val rawLo = sampleBuf[(sCount * 0.02f).toInt().coerceIn(0, sCount - 1)]
        val rawHi = sampleBuf[(sCount * 0.98f).toInt().coerceIn(0, sCount - 1)]
        val spanRaw = (rawHi - rawLo).coerceAtLeast(1e-4f)

        val lo: Float
        val hi: Float
        if (normState != null) {
            if (!normState.initialized) {
                normState.lo = rawLo
                normState.hi = rawHi
                normState.initialized = true
            } else {
                // Smoothly track lighting/distance shifts without pumping on tiny edge changes
                normState.lo += (rawLo - normState.lo) * 0.18f
                normState.hi += (rawHi - normState.hi) * 0.18f
                if (normState.hi - normState.lo < spanRaw * 0.25f) {
                    normState.lo = rawLo
                    normState.hi = rawHi
                }
            }
            lo = normState.lo
            hi = normState.hi
        } else {
            lo = rawLo
            hi = rawHi
        }

        val invSpan = 1f / (hi - lo).coerceAtLeast(1e-4f)
        for (i in 0 until n) {
            outDisparity[i] = ((outDisparity[i] - lo) * invSpan).coerceIn(0f, 1f)
        }
        return true
    }

    /**
     * Selects the in-focus subject disparity plane (larger = closer to camera):
     * - When the user taps to focus (`focusNormX`, `focusNormY`), samples the local robust median
     *   in a small window around the tap point.
     * - Otherwise estimates the dominant foreground subject plane using a center-upper saliency
     *   prior (handles single portraits, multiple people, off-center objects, and pets cleanly).
     */
    fun computeFocusDisparity(
        disparity: FloatArray,
        w: Int,
        h: Int,
        focusNormX: Float? = null,
        focusNormY: Float? = null
    ): Float {
        if (disparity.size < w * h || w <= 0 || h <= 0) return 0.75f

        if (focusNormX != null && focusNormY != null) {
            val cx = (focusNormX.coerceIn(0f, 1f) * (w - 1)).roundToInt()
            val cy = (focusNormY.coerceIn(0f, 1f) * (h - 1)).roundToInt()
            val r = max(2, min(w, h) / 28)
            val vals = FloatArray((r * 2 + 1) * (r * 2 + 1))
            var cnt = 0
            for (y in (cy - r).coerceAtLeast(0)..(cy + r).coerceAtMost(h - 1)) {
                val row = y * w
                for (x in (cx - r).coerceAtLeast(0)..(cx + r).coerceAtMost(w - 1)) {
                    vals[cnt++] = disparity[row + x]
                }
            }
            if (cnt > 0) {
                java.util.Arrays.sort(vals, 0, cnt)
                return vals[cnt / 2].coerceIn(0.15f, 1f)
            }
        }

        // Auto subject plane: take the 80th percentile of the center-upper region
        // (avoids focusing on distant sky/walls when 1 or more subjects are slightly off-center).
        val x0 = (w * 0.22f).toInt()
        val x1 = (w * 0.78f).toInt().coerceAtLeast(x0 + 1)
        val y0 = (h * 0.16f).toInt()
        val y1 = (h * 0.80f).toInt().coerceAtLeast(y0 + 1)
        val step = max(1, min(x1 - x0, y1 - y0) / 16)
        val samples = ArrayList<Float>(300)
        var y = y0
        while (y < y1) {
            val row = y * w
            var x = x0
            while (x < x1) {
                samples.add(disparity[row + x])
                x += step
            }
            y += step
        }
        if (samples.isEmpty()) return 0.75f
        samples.sort()
        val p80 = samples[(samples.size * 0.80f).toInt().coerceIn(0, samples.size - 1)]
        return p80.coerceIn(0.28f, 1f)
    }

    /**
     * Converts normalized relative disparity `[0, 1]` (bigger = nearer) into:
     * - [outFgSharpness]: `1.0` inside the sharp in-focus subject plane, `0.0` in defocused regions.
     * - [outCoc]: physically motivated continuous Circle of Confusion in `[0, 1]` proportional to
     *   `|d_focus - d_pixel| / max(d_focus, 0.22)` so background blur ramps smoothly with real distance!
     */
    fun computeCoCAndForegroundMask(
        disparity: FloatArray,
        w: Int,
        h: Int,
        focusDisparity: Float,
        outFgSharpness: FloatArray,
        outCoc: FloatArray,
        dofTolerance: Float = 0.13f,
        fgProtectionBand: Float = 0.08f
    ) {
        val n = w * h
        if (disparity.size < n || outFgSharpness.size < n || outCoc.size < n) return

        val focus = focusDisparity.coerceIn(0.20f, 1f)
        val invFocus = 1f / max(focus, 0.25f)
        // Smooth asymmetric depth-of-field:
        // - Near-foreground slightly closer than focus stays protected (natural real-lens behavior)
        // - Background farther than focus ramps smoothly into full CoC optical defocus
        val bgSpan = max(0.32f, focus - 0.10f)
        val invBgSpan = 1f / bgSpan

        for (i in 0 until n) {
            val d = disparity[i]
            val deltaBehind = focus - d
            if (deltaBehind <= dofTolerance) {
                // In-focus subject plane or slightly closer foreground object
                val deltaFront = d - focus
                if (deltaFront > dofTolerance + fgProtectionBand) {
                    // Very close foreground occlusion gets gentle defocus without cutting hard edges
                    val fgT = ((deltaFront - (dofTolerance + fgProtectionBand)) / 0.30f).coerceIn(0f, 1f)
                    val fgCoc = fgT * fgT * 0.55f
                    outCoc[i] = fgCoc
                    outFgSharpness[i] = (1f - smoothstep(0.08f, 0.45f, fgCoc)).coerceIn(0f, 1f)
                } else {
                    outCoc[i] = 0f
                    outFgSharpness[i] = 1f
                }
            } else {
                // Thin-lens motivated relative CoC: proportional to disparity separation behind focus plane
                val rawCoc = ((deltaBehind - dofTolerance) * invBgSpan).coerceIn(0f, 1f)
                // Boost linearity slightly with inverse focus distance (closer subject -> shallower DoF)
                val shaped = sqrt(rawCoc) * (0.72f + 0.28f * focus).coerceIn(0.75f, 1f)
                val coc = (shaped * (0.85f + 0.15f * invFocus).coerceAtMost(1.1f)).coerceIn(0f, 1f)
                outCoc[i] = coc
                // Subject stays 100% sharp inside DoF; background falls smoothly off behind focus plane
                val fg = 1f - smoothstep(0.04f, 0.34f, rawCoc)
                outFgSharpness[i] = fg.coerceIn(0f, 1f)
            }
        }
    }

    /**
     * Motion-aware temporal stabilization for Depth Anything V2 disparity maps.
     * Prevents low-light flickering and depth pumping while snapping immediately on camera pans
     * or fast subject distance shifts.
     */
    fun stabilizeDisparityTemporally(
        previous: FloatArray,
        current: FloatArray,
        output: FloatArray,
        count: Int,
        hasPrevious: Boolean
    ) {
        val n = min(count, min(current.size, output.size))
        if (!hasPrevious || previous.size < n || n <= 0) {
            System.arraycopy(current, 0, output, 0, n)
            return
        }
        var sumDiff = 0f
        var moved = 0
        var probes = 0
        val stride = max(1, n / 256)
        var i = 0
        while (i < n) {
            val d = abs(current[i] - previous[i])
            sumDiff += d
            if (d > 0.08f) moved++
            probes++
            i += stride
        }
        val globalMotion = if (probes > 0) sumDiff / probes else 0f
        val movedRatio = if (probes > 0) moved.toFloat() / probes.toFloat() else 0f
        val globalBoost = if (movedRatio >= 0.35f) {
            ((globalMotion - 0.04f) / 0.12f).coerceIn(0f, 1f) * 0.50f
        } else 0f

        for (idx in 0 until n) {
            val p = previous[idx]
            val c = current[idx]
            val d = abs(c - p)
            val t = ((d - 0.03f) / 0.16f).coerceIn(0f, 1f)
            val s = t * t * (3f - 2f * t)
            val w = (0.24f + s * 0.70f + globalBoost).coerceIn(0.24f, 0.96f)
            output[idx] = (p + (c - p) * w).coerceIn(0f, 1f)
        }
    }

    /**
     * Packs `[fgSharpness, coc]` pairs into tightly packed `GL_LUMINANCE_ALPHA` bytes
     * (`L = fgSharpness`, `A = continuous CoC`) for zero-copy GPU upload.
     */
    fun packSharpnessAndCocToLaBytes(
        fgSharpness: FloatArray,
        coc: FloatArray,
        outLaBytes: ByteArray,
        pixelCount: Int
    ) {
        val n = min(pixelCount, min(fgSharpness.size, coc.size))
        for (i in 0 until n) {
            val dst = i * 2
            outLaBytes[dst] = (fgSharpness[i].coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255).toByte()
            outLaBytes[dst + 1] = (coc[i].coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255).toByte()
        }
    }

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0).coerceAtLeast(1e-5f)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }
}
