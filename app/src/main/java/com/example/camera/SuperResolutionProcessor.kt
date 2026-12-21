package com.example.camera

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.Image
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Compact un-recompressed YUV_420_888 sensor frame (~18MB for 12MP vs 48MB for ARGB_8888).
 * Retains full luma & chroma information directly from Camera2 ImageReader.
 */
class YuvFrameBuffer(
    val width: Int,
    val height: Int,
    val y: ByteArray,
    val u: ByteArray,
    val v: ByteArray,
    val timestampNs: Long,
    val rotationDegrees: Int,
    val exposureTimeNs: Long = 0L,
    val iso: Int = 0
) {
    val uvWidth: Int get() = width / 2
    val uvHeight: Int get() = height / 2

    companion object {
        fun fromCamera2Image(
            image: Image,
            rotationDegrees: Int,
            exposureTimeNs: Long = 0L,
            iso: Int = 0
        ): YuvFrameBuffer? {
            if (image.format != ImageFormat.YUV_420_888 || image.planes.size < 3) return null
            val crop = image.cropRect
            val w = crop.width().coerceIn(4, image.width - crop.left) and -2
            val h = crop.height().coerceIn(4, image.height - crop.top) and -2
            val cropL = crop.left and -2
            val cropT = crop.top and -2

            val yArr = ByteArray(w * h)
            val uArr = ByteArray((w / 2) * (h / 2))
            val vArr = ByteArray((w / 2) * (h / 2))

            extractPlaneToArray(image.planes[0].buffer, w, h, image.planes[0].rowStride, image.planes[0].pixelStride, cropL, cropT, yArr)
            extractPlaneToArray(image.planes[1].buffer, w / 2, h / 2, image.planes[1].rowStride, image.planes[1].pixelStride, cropL / 2, cropT / 2, uArr)
            extractPlaneToArray(image.planes[2].buffer, w / 2, h / 2, image.planes[2].rowStride, image.planes[2].pixelStride, cropL / 2, cropT / 2, vArr)

            return YuvFrameBuffer(
                width = w,
                height = h,
                y = yArr,
                u = uArr,
                v = vArr,
                timestampNs = image.timestamp,
                rotationDegrees = rotationDegrees,
                exposureTimeNs = exposureTimeNs,
                iso = iso
            )
        }

        private fun extractPlaneToArray(
            buf: ByteBuffer,
            pw: Int,
            ph: Int,
            rowStride: Int,
            pixStride: Int,
            cropL: Int,
            cropT: Int,
            dst: ByteArray
        ) {
            val dup = buf.duplicate()
            val limit = dup.limit()
            val scratch = ByteArray(maxOf(pw * pixStride, pw))
            var dstPos = 0
            for (row in 0 until ph) {
                val start = (cropT + row) * rowStride + cropL * pixStride
                if (start < 0 || start >= limit) break
                if (pixStride == 1) {
                    val len = pw.coerceAtMost(limit - start)
                    dup.position(start)
                    dup.get(dst, dstPos, len)
                    dstPos += pw
                } else {
                    val span = ((pw - 1) * pixStride + 1).coerceAtMost(limit - start)
                    dup.position(start)
                    dup.get(scratch, 0, span)
                    for (col in 0 until pw) {
                        val idx = col * pixStride
                        dst[dstPos++] = if (idx < span) scratch[idx] else 128.toByte()
                    }
                }
            }
        }
    }
}

/**
 * Result of 4-frame subpixel registration + super-resolution fusion.
 */
data class SuperResResult(
    val uri: Uri,
    val inputFrameCount: Int,
    val alignedFrameCount: Int,
    val inputWidth: Int,
    val inputHeight: Int,
    val savedWidth: Int,
    val savedHeight: Int,
    val megapixels: Double,
    val scaleFactor: Float,
    val subpixelOffsets: List<Pair<Float, Float>>,
    val hasGenuineSubpixelDiversity: Boolean,
    val gyroSamplesUsed: Int,
    val memoryCapped: Boolean,
    val deghostedFraction: Float,
    val toastMessage: String
)

/**
 * Lightweight gyroscope recorder capturing angular velocity during burst acquisition
 * to seed image registration with physical camera shake vectors.
 */
class GyroMotionTracker(context: Context) : SensorEventListener {
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val gyroSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

    private data class Sample(val timestampNs: Long, val wx: Float, val wy: Float, val wz: Float)
    private val samples = mutableListOf<Sample>()
    private val lock = Any()
    @Volatile private var active = false
    private val maxSamples = 4096
    private val historyWindowNs = 2_000_000_000L

    val sampleCount: Int get() = synchronized(lock) { samples.size }

    fun start() {
        if (active) return
        val sm = sensorManager ?: return
        val sensor = gyroSensor ?: return
        synchronized(lock) { samples.clear() }
        active = true
        runCatching {
            sm.registerListener(this, sensor, SensorManager.SENSOR_DELAY_FASTEST)
        }
    }

    fun stop() {
        if (!active) return
        active = false
        runCatching { sensorManager?.unregisterListener(this) }
    }

    /**
     * Integrates gyroscope angular velocity between [fromNs] and [toNs] and projects onto
     * estimated image pixel displacement `(dx, dy)` using focal length in pixels.
     */
    fun estimatePixelShift(fromNs: Long, toNs: Long, focalLengthPx: Float): Pair<Float, Float> {
        if (fromNs <= 0L || toNs <= fromNs || focalLengthPx <= 1f) return 0f to 0f
        val snap: List<Sample> = synchronized(lock) { samples.toList() }
        if (snap.size < 2) return 0f to 0f

        var rotX = 0.0
        var rotY = 0.0
        for (i in 1 until snap.size) {
            val prev = snap[i - 1]
            val cur = snap[i]
            val t0 = maxOf(prev.timestampNs, fromNs)
            val t1 = minOf(cur.timestampNs, toNs)
            if (t1 <= t0) continue
            val dt = (t1 - t0) / 1_000_000_000.0
            rotX += ((prev.wx + cur.wx) * 0.5) * dt
            rotY += ((prev.wy + cur.wy) * 0.5) * dt
        }
        // Small-angle projection: dx ≈ f * θ_yaw, dy ≈ -f * θ_pitch
        val dx = (rotY * focalLengthPx).toFloat().coerceIn(-48f, 48f)
        val dy = (-rotX * focalLengthPx).toFloat().coerceIn(-48f, 48f)
        return dx to dy
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event?.sensor?.type != Sensor.TYPE_GYROSCOPE) return
        synchronized(lock) {
            val timestamp = event.timestamp
            samples.add(Sample(timestamp, event.values[0], event.values[1], event.values[2]))
            // Keep a rolling time window; a fixed "first 512 samples" cap would stop
            // stabilization permanently a few seconds after recording began.
            val cutoff = timestamp - historyWindowNs
            while (samples.size > 2 && samples.first().timestampNs < cutoff) {
                samples.removeAt(0)
            }
            while (samples.size > maxSamples) samples.removeAt(0)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}

/**
 * Pure, unit-testable mathematical core for subpixel alignment, optical flow,
 * exposure normalization, deghosting, and normalized-convolution SR fusion.
 */
object SuperResMath {

    data class AlignmentResult(
        val dx: Float,
        val dy: Float,
        val meanError: Float,
        val tileFlowX: FloatArray,
        val tileFlowY: FloatArray,
        val tileValid: BooleanArray,
        val gridCols: Int,
        val gridRows: Int
    )

    /**
     * Computes mean luma (0..255) over a subsampled grid.
     */
    fun meanLuma(y: ByteArray, step: Int = 8): Float {
        if (y.isEmpty()) return 0f
        var sum = 0L
        var cnt = 0
        var i = 0
        while (i < y.size) {
            sum += (y[i].toInt() and 0xFF)
            cnt++
            i += step
        }
        return if (cnt > 0) sum.toFloat() / cnt else 0f
    }

    /**
     * Exposure gain ratio matching candidate frame brightness to reference frame,
     * clamped tightly so noise is never exploded.
     */
    fun estimateExposureGain(refY: ByteArray, candY: ByteArray): Float {
        val rm = meanLuma(refY)
        val cm = meanLuma(candY)
        if (cm < 2f || rm < 2f) return 1f
        return (rm / cm).coerceIn(0.65f, 1.55f)
    }

    /**
     * Coarse integer translation search via SAD on downsampled luminance,
     * seeded by optional gyroscope displacement `(seedDx, seedDy)`.
     */
    fun estimateCoarseShiftSad(
        refY: ByteArray,
        candY: ByteArray,
        w: Int,
        h: Int,
        seedDx: Int = 0,
        seedDy: Int = 0,
        searchRadius: Int = 10,
        stride: Int = 4,
        candGain: Float = 1f
    ): Triple<Int, Int, Float> {
        var bestDx = seedDx
        var bestDy = seedDy
        var bestSad = Float.MAX_VALUE
        val margin = maxOf(searchRadius + abs(seedDx) + 2, searchRadius + abs(seedDy) + 2)
            .coerceAtMost(minOf(w, h) / 4)

        for (dy in (seedDy - searchRadius)..(seedDy + searchRadius) step 2) {
            for (dx in (seedDx - searchRadius)..(seedDx + searchRadius) step 2) {
                var sum = 0f
                var cnt = 0
                var y = margin
                while (y < h - margin) {
                    val rRow = y * w
                    val cRow = (y + dy).coerceIn(0, h - 1) * w
                    var x = margin
                    while (x < w - margin) {
                        val rv = (refY[rRow + x].toInt() and 0xFF).toFloat()
                        val cv = ((candY[cRow + (x + dx).coerceIn(0, w - 1)].toInt() and 0xFF) * candGain).coerceIn(0f, 255f)
                        sum += abs(rv - cv)
                        cnt++
                        x += stride
                    }
                    y += stride
                }
                val avg = if (cnt > 0) sum / cnt else Float.MAX_VALUE
                if (avg < bestSad) {
                    bestSad = avg
                    bestDx = dx
                    bestDy = dy
                }
            }
        }
        return Triple(bestDx, bestDy, bestSad)
    }

    /**
     * Subpixel Lucas-Kanade gradient optical flow refinement on a single patch or global region.
     * Solves 2×2 structure tensor:
     *   [ΣIx²   ΣIxIy] [Δx] = -[ΣIxIt]
     *   [ΣIxIy  ΣIy² ] [Δy]    [ΣIyIt]
     */
    fun refineSubpixelLucasKanade(
        refY: ByteArray,
        candY: ByteArray,
        w: Int,
        h: Int,
        x0: Int,
        y0: Int,
        x1: Int,
        y1: Int,
        initDx: Float,
        initDy: Float,
        candGain: Float = 1f,
        iterations: Int = 3
    ): Triple<Float, Float, Float> {
        var dx = initDx
        var dy = initDy

        val startX = x0.coerceAtLeast(2)
        val startY = y0.coerceAtLeast(2)
        val endX = x1.coerceAtMost(w - 3)
        val endY = y1.coerceAtMost(h - 3)

        var lastMeanErr = 255f
        for (iter in 0 until iterations) {
            var sxx = 0.0
            var syy = 0.0
            var sxy = 0.0
            var sxt = 0.0
            var syt = 0.0
            var errSum = 0.0
            var count = 0

            val step = if ((endX - startX) > 256) 2 else 1
            var y = startY
            while (y < endY) {
                val rRow = y * w
                var x = startX
                while (x < endX) {
                    val refVal = (refY[rRow + x].toInt() and 0xFF).toDouble()
                    val ix = ((refY[rRow + x + 1].toInt() and 0xFF) - (refY[rRow + x - 1].toInt() and 0xFF)) * 0.5
                    val iy = ((refY[rRow + w + x].toInt() and 0xFF) - (refY[rRow - w + x].toInt() and 0xFF)) * 0.5

                    val sx = x + dx
                    val sy = y + dy
                    if (sx >= 1f && sx < w - 2 && sy >= 1f && sy < h - 2) {
                        val candVal = sampleBilinear(candY, w, h, sx, sy) * candGain
                        val it = candVal - refVal
                        sxx += ix * ix
                        syy += iy * iy
                        sxy += ix * iy
                        sxt += ix * it
                        syt += iy * it
                        errSum += abs(it)
                        count++
                    }
                    x += step
                }
                y += step
            }

            if (count < 24) break
            lastMeanErr = (errSum / count).toFloat()

            val det = sxx * syy - sxy * sxy
            if (abs(det) < 1e-2) break

            val stepX = (-(syy * sxt - sxy * syt) / det).toFloat().coerceIn(-1.5f, 1.5f)
            val stepY = (-(-sxy * sxt + sxx * syt) / det).toFloat().coerceIn(-1.5f, 1.5f)
            dx += stepX
            dy += stepY
            if (abs(stepX) < 0.01f && abs(stepY) < 0.01f) break
        }
        return Triple(dx, dy, lastMeanErr)
    }

    /**
     * Full coarse-to-fine global + local tile-based optical flow registration.
     */
    fun alignFrameToReference(
        refY: ByteArray,
        candY: ByteArray,
        w: Int,
        h: Int,
        candGain: Float,
        gyroSeedDx: Float = 0f,
        gyroSeedDy: Float = 0f,
        gridCols: Int = 4,
        gridRows: Int = 4
    ): AlignmentResult {
        val (coarseDx, coarseDy, _) = estimateCoarseShiftSad(
            refY = refY,
            candY = candY,
            w = w,
            h = h,
            seedDx = gyroSeedDx.roundToInt().coerceIn(-24, 24),
            seedDy = gyroSeedDy.roundToInt().coerceIn(-24, 24),
            searchRadius = if (minOf(w, h) > 64) 10 else 4,
            stride = maxOf(2, minOf(w, h) / 96),
            candGain = candGain
        )

        val (globalDx, globalDy, globalErr) = refineSubpixelLucasKanade(
            refY = refY,
            candY = candY,
            w = w,
            h = h,
            x0 = w / 10,
            y0 = h / 10,
            x1 = w - w / 10,
            y1 = h - h / 10,
            initDx = coarseDx.toFloat(),
            initDy = coarseDy.toFloat(),
            candGain = candGain,
            iterations = 4
        )

        val tileFlowX = FloatArray(gridCols * gridRows)
        val tileFlowY = FloatArray(gridCols * gridRows)
        val tileValid = BooleanArray(gridCols * gridRows)
        val tileW = w / gridCols
        val tileH = h / gridRows

        for (gr in 0 until gridRows) {
            for (gc in 0 until gridCols) {
                val tIdx = gr * gridCols + gc
                val (tdx, tdy, terr) = refineSubpixelLucasKanade(
                    refY = refY,
                    candY = candY,
                    w = w,
                    h = h,
                    x0 = gc * tileW + 2,
                    y0 = gr * tileH + 2,
                    x1 = (gc + 1) * tileW - 2,
                    y1 = (gr + 1) * tileH - 2,
                    initDx = globalDx,
                    initDy = globalDy,
                    candGain = candGain,
                    iterations = 2
                )
                // Reject local tiles with extreme residual (moving subject) or wildly diverging vector
                val diverge = hypot(tdx - globalDx, tdy - globalDy)
                if (terr < 36f && diverge < 3.5f) {
                    tileFlowX[tIdx] = tdx
                    tileFlowY[tIdx] = tdy
                    tileValid[tIdx] = true
                } else {
                    tileFlowX[tIdx] = globalDx
                    tileFlowY[tIdx] = globalDy
                    tileValid[tIdx] = false
                }
            }
        }

        return AlignmentResult(
            dx = globalDx,
            dy = globalDy,
            meanError = globalErr,
            tileFlowX = tileFlowX,
            tileFlowY = tileFlowY,
            tileValid = tileValid,
            gridCols = gridCols,
            gridRows = gridRows
        )
    }

    /**
     * Evaluates whether the aligned frame offsets contain real fractional subpixel diversity
     * capable of recovering complementary spatial detail beyond a single frame.
     */
    fun hasSubpixelDiversity(offsets: List<Pair<Float, Float>>): Boolean {
        if (offsets.size < 2) return false
        return offsets.drop(1).any { (dx, dy) ->
            val fx = abs(dx - dx.roundToInt())
            val fy = abs(dy - dy.roundToInt())
            fx >= 0.08f || fy >= 0.08f
        }
    }

    /**
     * Bilinear sample from an unsigned-byte luminance plane.
     */
    fun sampleBilinear(plane: ByteArray, w: Int, h: Int, fx: Float, fy: Float): Float {
        val x = fx.coerceIn(0f, (w - 1.001f))
        val y = fy.coerceIn(0f, (h - 1.001f))
        val x0 = floor(x).toInt()
        val y0 = floor(y).toInt()
        val x1 = (x0 + 1).coerceAtMost(w - 1)
        val y1 = (y0 + 1).coerceAtMost(h - 1)
        val ax = x - x0
        val ay = y - y0
        val p00 = plane[y0 * w + x0].toInt() and 0xFF
        val p10 = plane[y0 * w + x1].toInt() and 0xFF
        val p01 = plane[y1 * w + x0].toInt() and 0xFF
        val p11 = plane[y1 * w + x1].toInt() and 0xFF
        val top = p00 + (p10 - p00) * ax
        val bot = p01 + (p11 - p01) * ax
        return top + (bot - top) * ay
    }

    /**
     * Normalized Gaussian kernel weight for drizzle subpixel splatting on the HR grid.
     */
    fun drizzleKernelWeight(distSq: Float, sigmaSq: Float = 0.55f): Float =
        exp(-distSq / (2f * sigmaSq))

    /**
     * Robust motion / deghosting weight based on photometric residual between
     * warped candidate pixel and reference pixel.
     */
    fun deghostWeight(absResidual: Float, noiseThreshold: Float = 18f): Float {
        if (absResidual <= noiseThreshold * 0.55f) return 1.0f
        if (absResidual >= noiseThreshold * 1.9f) return 0.0f
        val t = (absResidual - noiseThreshold * 0.55f) / (noiseThreshold * 1.35f)
        return 1f - t * t * (3f - 2f * t)
    }

    /**
     * Pure CPU multi-frame super-resolution fusion over a single output band `[outYStart, outYEnd)`.
     * Splatting each pixel from all aligned frames into the exact subpixel HR coordinate genuinely
     * reconstructs complementary high-frequency information with motion-aware deghosting.
     */
    fun fuseLumaBand(
        framesY: List<ByteArray>,
        inW: Int,
        inH: Int,
        alignments: List<AlignmentResult>,
        gains: FloatArray,
        outW: Int,
        outH: Int,
        outYStart: Int,
        outYEnd: Int,
        scale: Float,
        sigmaSq: Float = 0.52f
    ): Pair<FloatArray, Int> {
        val bandH = outYEnd - outYStart
        val accum = FloatArray(outW * bandH)
        val wSum = FloatArray(outW * bandH)
        val refY = framesY[0]
        var deghostedSamples = 0

        val invScale = 1f / scale
        // Pass 1: Seed reference frame with exact subpixel Gaussian kernel (guaranteed full coverage)
        val splatR = 1 // 3x3 HR footprint
        val srcYMin = ((outYStart - 2) * invScale).toInt().coerceAtLeast(0)
        val srcYMax = ((outYEnd + 2) * invScale).toInt().coerceAtMost(inH - 1)

        for (sy in srcYMin..srcYMax) {
            val sRow = sy * inW
            val hrY = sy * scale
            val hyCenter = hrY.roundToInt()
            for (sx in 0 until inW) {
                val valRef = (refY[sRow + sx].toInt() and 0xFF).toFloat()
                val hrX = sx * scale
                val hxCenter = hrX.roundToInt()
                for (oy in -splatR..splatR) {
                    val hy = hyCenter + oy
                    if (hy < outYStart || hy >= outYEnd) continue
                    val dy = hy - hrY
                    val dy2 = dy * dy
                    val bRow = (hy - outYStart) * outW
                    for (ox in -splatR..splatR) {
                        val hx = hxCenter + ox
                        if (hx < 0 || hx >= outW) continue
                        val dx = hx - hrX
                        val w = drizzleKernelWeight(dx * dx + dy2, sigmaSq)
                        val idx = bRow + hx
                        accum[idx] += valRef * w
                        wSum[idx] += w
                    }
                }
            }
        }

        // Pass 2: Splat aligned complementary frames with tile optical flow + motion deghosting
        for (fIdx in 1 until framesY.size) {
            val candY = framesY[fIdx]
            val align = alignments[fIdx]
            if (align.meanError > 38f) continue
            val gain = gains[fIdx]
            val frameConfidence = (1f - (align.meanError / 42f)).coerceIn(0.25f, 1.0f)
            val tileW = (inW / align.gridCols).coerceAtLeast(1)
            val tileH = (inH / align.gridRows).coerceAtLeast(1)

            for (sy in srcYMin..srcYMax) {
                val gr = (sy / tileH).coerceIn(0, align.gridRows - 1)
                val sRow = sy * inW
                for (sx in 0 until inW) {
                    val gc = (sx / tileW).coerceIn(0, align.gridCols - 1)
                    val tIdx = gr * align.gridCols + gc
                    val fxShift = align.tileFlowX[tIdx]
                    val fyShift = align.tileFlowY[tIdx]
                    val srcX = sx + fxShift
                    val srcY = sy + fyShift
                    if (srcX < 0f || srcX >= inW - 1 || srcY < 0f || srcY >= inH - 1) continue

                    // Read candidate sample at its integer coordinate mapped onto reference HR coordinate:
                    // Since cand(x + dx, y + dy) ≈ ref(x, y), candidate pixel (cx, cy) lives at ref coord (cx - dx, cy - dy)!
                    val refCoordX = sx - fxShift
                    val refCoordY = sy - fyShift
                    if (refCoordX < 0f || refCoordX >= inW - 1 || refCoordY < 0f || refCoordY >= inH - 1) continue

                    val candVal = ((candY[sRow + sx].toInt() and 0xFF) * gain).coerceIn(0f, 255f)
                    val refExpected = sampleBilinear(refY, inW, inH, refCoordX, refCoordY)
                    val residual = abs(candVal - refExpected)
                    val dgW = deghostWeight(residual)
                    if (dgW <= 0.01f) {
                        deghostedSamples++
                        continue
                    }

                    val hrX = refCoordX * scale
                    val hrY = refCoordY * scale
                    val hxCenter = hrX.roundToInt()
                    val hyCenter = hrY.roundToInt()
                    val sampleWeight = frameConfidence * dgW

                    for (oy in -splatR..splatR) {
                        val hy = hyCenter + oy
                        if (hy < outYStart || hy >= outYEnd) continue
                        val dy = hy - hrY
                        val dy2 = dy * dy
                        val bRow = (hy - outYStart) * outW
                        for (ox in -splatR..splatR) {
                            val hx = hxCenter + ox
                            if (hx < 0 || hx >= outW) continue
                            val dx = hx - hrX
                            val w = drizzleKernelWeight(dx * dx + dy2, sigmaSq) * sampleWeight
                            val idx = bRow + hx
                            accum[idx] += candVal * w
                            wSum[idx] += w
                        }
                    }
                }
            }
        }

        // Normalize accumulated weights
        val out = FloatArray(outW * bandH)
        for (i in out.indices) {
            out[i] = if (wSum[i] > 1e-5f) {
                (accum[i] / wSum[i]).coerceIn(0f, 255f)
            } else {
                // Smooth fallback to reference bilinear sample if a border pixel had zero weight
                val by = (outYStart + (i / outW)) * invScale
                val bx = (i % outW) * invScale
                sampleBilinear(refY, inW, inH, bx, by)
            }
        }
        return out to deghostedSamples
    }

    /**
     * Gentle edge-preserving bilateral noise reduction on reconstructed luma band.
     * Preserves real reconstructed high-frequency edges — NEVER applies artificial oversharpening!
     */
    fun bilateralDenoiseBand(luma: FloatArray, w: Int, h: Int, strength: Float = 0.35f): FloatArray {
        val out = luma.copyOf()
        val sigmaSq = 2f * (12f + strength * 18f) * (12f + strength * 18f)
        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val idx = row + x
                val c = luma[idx]
                var s = c
                var ws = 1f
                val n0 = luma[idx - 1]
                val n1 = luma[idx + 1]
                val n2 = luma[idx - w]
                val n3 = luma[idx + w]
                val w0 = exp(-((n0 - c) * (n0 - c)) / sigmaSq) * strength
                val w1 = exp(-((n1 - c) * (n1 - c)) / sigmaSq) * strength
                val w2 = exp(-((n2 - c) * (n2 - c)) / sigmaSq) * strength
                val w3 = exp(-((n3 - c) * (n3 - c)) / sigmaSq) * strength
                s += n0 * w0 + n1 * w1 + n2 * w2 + n3 * w3
                ws += w0 + w1 + w2 + w3
                out[idx] = (s / ws).coerceIn(0f, 255f)
            }
        }
        return out
    }
}

/**
 * Full 4-frame ~12MP -> targeting ~50MP Multi-Frame Super-Resolution engine.
 * Runs completely on [Dispatchers.Default] / [Dispatchers.IO] with bounded strip processing
 * so the camera UI never freezes or runs out of heap.
 */
object SuperResolutionProcessor {
    private const val TAG = "[SR_50MP]"

    suspend fun fuseAndSave(
        context: Context,
        frames: List<YuvFrameBuffer>,
        gyroTracker: GyroMotionTracker?,
        focalLengthPx: Float,
        onProgress: (String) -> Unit
    ): Result<SuperResResult> = withContext(Dispatchers.Default) {
        runCatching {
            require(frames.size >= 2) { "Super-Resolution requires at least 2 captured frames (got ${frames.size})" }
            val ref = frames[0]
            val inW = ref.width
            val inH = ref.height
            val rawMp = (inW.toLong() * inH.toLong()) / 1_000_000.0
            Log.i(TAG, "Starting SR fusion on ${frames.size} YUV frames of ${inW}x${inH} (${String.format(Locale.US, "%.1f", rawMp)} MP)")

            // Determine safe output scale targeting 2.0x linear (~4x pixels: 12.5MP -> 50MP)
            val runtime = Runtime.getRuntime()
            val freeHeapBytes = runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())
            val idealScale = 2.0f
            val idealW = ((inW * idealScale).roundToInt() and -2)
            val idealH = ((inH * idealScale).roundToInt() and -2)
            val idealBytes = idealW.toLong() * idealH.toLong() * 4L

            val (scale, memoryCapped) = when {
                freeHeapBytes > idealBytes + 96L * 1024L * 1024L -> idealScale to false
                freeHeapBytes > (idealBytes * 0.65).toLong() + 64L * 1024L * 1024L -> 1.6f to true
                freeHeapBytes > (idealBytes * 0.45).toLong() + 48L * 1024L * 1024L -> 1.35f to true
                else -> 1.25f to true
            }

            // Cap total dimension safely to GPU/JPEG encoder friendly limits while targeting ~50MP
            val outW = ((inW * scale).roundToInt().coerceAtMost(8400)) and -2
            val outH = ((inH * scale).roundToInt().coerceAtMost(6400)) and -2
            val actualScale = outW.toFloat() / inW.toFloat()

            onProgress("Aligning ${frames.size} frames…")

            // 1. Exposure normalization + Gyro-seeded subpixel optical flow registration
            val gains = FloatArray(frames.size) { 1f }
            val alignments = mutableListOf<SuperResMath.AlignmentResult>()
            val refAlign = SuperResMath.AlignmentResult(
                dx = 0f, dy = 0f, meanError = 0f,
                tileFlowX = FloatArray(16), tileFlowY = FloatArray(16),
                tileValid = BooleanArray(16) { true },
                gridCols = 4, gridRows = 4
            )
            alignments.add(refAlign)

            val offsets = mutableListOf(0f to 0f)
            var alignedCount = 1

            for (i in 1 until frames.size) {
                val cand = frames[i]
                gains[i] = SuperResMath.estimateExposureGain(ref.y, cand.y)
                val (gDx, gDy) = gyroTracker?.estimatePixelShift(ref.timestampNs, cand.timestampNs, focalLengthPx)
                    ?: (0f to 0f)
                val align = SuperResMath.alignFrameToReference(
                    refY = ref.y,
                    candY = cand.y,
                    w = inW,
                    h = inH,
                    candGain = gains[i],
                    gyroSeedDx = gDx,
                    gyroSeedDy = gDy,
                    gridCols = 4,
                    gridRows = 4
                )
                alignments.add(align)
                offsets.add(align.dx to align.dy)
                if (align.meanError <= 38f) alignedCount++
                Log.i(
                    TAG,
                    "Frame #$i registered: gyroSeed=(${fmt(gDx)},${fmt(gDy)}) " +
                        "subpixel=(${fmt(align.dx)},${fmt(align.dy)}) err=${fmt(align.meanError)} gain=${fmt(gains[i])}"
                )
            }

            val subpixelDiverse = SuperResMath.hasSubpixelDiversity(offsets)

            // 2. Band-by-band super-resolution fusion (keeps peak temp RAM tiny!)
            val outBitmap = try {
                Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            } catch (oom: OutOfMemoryError) {
                throw IllegalStateException("Insufficient memory to allocate ${outW}×${outH} bitmap")
            }

            val framesY = frames.map { it.y }
            val bandHeight = 128
            val rowArgb = IntArray(outW * bandHeight)
            var totalDeghosted = 0L
            val totalCandSamples = (frames.size - 1).toLong() * inW.toLong() * inH.toLong()

            var yStart = 0
            var lastPct = -1
            while (yStart < outH) {
                val yEnd = (yStart + bandHeight).coerceAtMost(outH)
                val bh = yEnd - yStart
                val pct = ((yStart * 100) / outH)
                if (pct / 10 != lastPct / 10) {
                    lastPct = pct
                    onProgress("Fusing 50MP… $pct%")
                }

                // Fuse luma via normalized Gaussian subpixel splatting + motion deghosting
                val (fusedLuma, deghosted) = SuperResMath.fuseLumaBand(
                    framesY = framesY,
                    inW = inW,
                    inH = inH,
                    alignments = alignments,
                    gains = gains,
                    outW = outW,
                    outH = outH,
                    outYStart = yStart,
                    outYEnd = yEnd,
                    scale = actualScale
                )
                totalDeghosted += deghosted

                // Gentle edge-preserving denoise (zero artificial oversharpening!)
                val cleanLuma = SuperResMath.bilateralDenoiseBand(fusedLuma, outW, bh, strength = 0.28f)

                // Reconstruct YUV -> ARGB directly in the strip buffer with multi-frame denoised chroma
                val uScaleX = (ref.uvWidth.toFloat() / outW.toFloat())
                val uScaleY = (ref.uvHeight.toFloat() / outH.toFloat())
                val argbTarget = if (bh == bandHeight) rowArgb else IntArray(outW * bh)

                for (by in 0 until bh) {
                    val hy = yStart + by
                    val lRow = by * outW
                    val cy = (hy * uScaleY).coerceIn(0f, (ref.uvHeight - 1.001f))
                    for (hx in 0 until outW) {
                        val lVal = cleanLuma[lRow + hx]
                        val cx = (hx * uScaleX).coerceIn(0f, (ref.uvWidth - 1.001f))

                        // Blend reference chroma with aligned frames for low chroma noise
                        var uSum = SuperResMath.sampleBilinear(ref.u, ref.uvWidth, ref.uvHeight, cx, cy)
                        var vSum = SuperResMath.sampleBilinear(ref.v, ref.uvWidth, ref.uvHeight, cx, cy)
                        var cW = 1f
                        for (fIdx in 1 until frames.size) {
                            val al = alignments[fIdx]
                            if (al.meanError > 38f) continue
                            val ux = (cx + al.dx * 0.5f)
                            val uy = (cy + al.dy * 0.5f)
                            if (ux >= 0f && ux < ref.uvWidth - 1 && uy >= 0f && uy < ref.uvHeight - 1) {
                                uSum += SuperResMath.sampleBilinear(frames[fIdx].u, ref.uvWidth, ref.uvHeight, ux, uy) * 0.65f
                                vSum += SuperResMath.sampleBilinear(frames[fIdx].v, ref.uvWidth, ref.uvHeight, ux, uy) * 0.65f
                                cW += 0.65f
                            }
                        }
                        val u = (uSum / cW) - 128f
                        val v = (vSum / cW) - 128f

                        // BT.601 full-range YUV -> RGB
                        val r = (lVal + 1.402f * v).roundToInt().coerceIn(0, 255)
                        val g = (lVal - 0.344136f * u - 0.714136f * v).roundToInt().coerceIn(0, 255)
                        val b = (lVal + 1.772f * u).roundToInt().coerceIn(0, 255)
                        argbTarget[lRow + hx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                    }
                }
                outBitmap.setPixels(argbTarget, 0, outW, 0, yStart, outW, bh)
                yStart = yEnd
            }

            // Apply display rotation cleanly if needed
            onProgress("Saving high-res image…")
            val finalBitmap = if (ref.rotationDegrees != 0) {
                val m = android.graphics.Matrix().apply { postRotate(ref.rotationDegrees.toFloat()) }
                val rotated = try {
                    Bitmap.createBitmap(outBitmap, 0, 0, outBitmap.width, outBitmap.height, m, true)
                } catch (_: OutOfMemoryError) {
                    outBitmap // fallback without OOM if rotation copy exceeds heap
                }
                if (rotated !== outBitmap) outBitmap.recycle()
                rotated
            } else outBitmap

            val fbW = finalBitmap.width
            val fbH = finalBitmap.height
            val uri = saveHighResJpeg(context, finalBitmap)
                ?: run {
                    finalBitmap.recycle()
                    throw IllegalStateException("Failed writing Super-Resolution JPEG to MediaStore")
                }
            finalBitmap.recycle()

            // Verify actual on-disk saved dimensions (honest reporting!)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            val savedW = bounds.outWidth.takeIf { it > 0 } ?: fbW
            val savedH = bounds.outHeight.takeIf { it > 0 } ?: fbH
            val mp = (savedW.toLong() * savedH.toLong()) / 1_000_000.0
            val deghostFrac = (totalDeghosted.toFloat() / totalCandSamples.coerceAtLeast(1L)).coerceIn(0f, 1f)

            val detailNote = if (subpixelDiverse) {
                "$alignedCount/${frames.size}f subpixel"
            } else {
                "$alignedCount/${frames.size}f low-shift"
            }
            val capTag = if (memoryCapped) " · RAM cap" else ""
            val toast = String.format(
                Locale.US,
                "SR saved: %d×%d (%.1f MP · %s%s)",
                savedW, savedH, mp, detailNote, capTag
            )
            Log.i(TAG, "VERIFIED SAVED: $toast uri=$uri deghosted=${fmt(deghostFrac * 100f)}% gyroSamples=${gyroTracker?.sampleCount ?: 0}")

            SuperResResult(
                uri = uri,
                inputFrameCount = frames.size,
                alignedFrameCount = alignedCount,
                inputWidth = inW,
                inputHeight = inH,
                savedWidth = savedW,
                savedHeight = savedH,
                megapixels = mp,
                scaleFactor = actualScale,
                subpixelOffsets = offsets,
                hasGenuineSubpixelDiversity = subpixelDiverse,
                gyroSamplesUsed = gyroTracker?.sampleCount ?: 0,
                memoryCapped = memoryCapped,
                deghostedFraction = deghostFrac,
                toastMessage = toast
            )
        }
    }

    private suspend fun saveHighResJpeg(context: Context, bitmap: Bitmap): Uri? =
        withContext(Dispatchers.IO) {
            val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val cv = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "SR50MP_$ts")
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/ProCamera")
                }
            }
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)
                ?: return@withContext null
            val ok = runCatching {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 96, out)
                } ?: false
            }.getOrDefault(false)
            if (ok) uri else {
                runCatching { context.contentResolver.delete(uri, null, null) }
                null
            }
        }

    private fun fmt(v: Float): String = String.format(Locale.US, "%.2f", v)
}
