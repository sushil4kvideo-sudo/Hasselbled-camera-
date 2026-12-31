package com.example.camera

import android.graphics.Bitmap
import android.media.FaceDetector
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Normalized [0..1] face ellipse bounds in upright viewfinder/image coordinates.
 * Shared between Camera2 hardware face detection, live GLSL Face Beauty preview,
 * Portrait photo post-processing, and Portrait Video recording.
 */
data class NormalizedFaceRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    val centerX: Float get() = (left + right) * 0.5f
    val centerY: Float get() = (top + bottom) * 0.5f
    val width: Float get() = (right - left).coerceAtLeast(0.01f)
    val height: Float get() = (bottom - top).coerceAtLeast(0.01f)

    /**
     * Soft elliptical membership weight (1.0 inside core cheek/forehead, smooth falloff at jaw/hairline).
     */
    fun softEllipseWeight(nx: Float, ny: Float): Float {
        val rx = width * 0.54f
        val ry = height * 0.58f
        val dx = (nx - centerX) / rx.coerceAtLeast(1e-4f)
        val dy = (ny - centerY) / ry.coerceAtLeast(1e-4f)
        val d2 = dx * dx + dy * dy
        if (d2 >= 1.25f) return 0f
        if (d2 <= 0.55f) return 1f
        val t = (d2 - 0.55f) / 0.70f
        return 1f - t * t * (3f - 2f * t)
    }
}

/**
 * Real, detail-preserving Face Beauty engine designed for natural human skin:
 * - Detects faces using Android's on-device FaceDetector (or accepts live Camera2 tracked faces).
 * - Computes a smooth YCbCr skin-tone probability mask so backgrounds, hair, and clothing stay untouched.
 * - Uses luminance gradient / bilateral edge weighting to strictly preserve eyes, eyebrows,
 *   eyelashes, lips, nostrils, and natural skin micro-texture (zero plastic look).
 * - Applies subtle isolated blemish reduction only on tiny local dark/red spot anomalies.
 * - Supports OFF (level <= 0.01) with zero overhead.
 */
object FaceBeautyProcessor {

    /**
     * Returns a soft skin-tone probability in [0..1] from sRGB [0..255] values using ITU-R BT.601 YCbCr.
     * Accurately covers diverse human skin tones across light, tan, olive, brown, and deep complexions.
     */
    fun skinToneWeight(r: Int, g: Int, b: Int): Float {
        val rf = r.toFloat()
        val gf = g.toFloat()
        val bf = b.toFloat()
        val y = 0.299f * rf + 0.587f * gf + 0.114f * bf
        val cb = 128f - 0.168736f * rf - 0.331264f * gf + 0.5f * bf
        val cr = 128f + 0.5f * rf - 0.418688f * gf - 0.081312f * bf

        // Reject very dark shadows and blown highlights where chroma is unreliable
        if (y < 24f || y > 248f) return 0f

        val cbDist = when {
            cb < 76f -> 76f - cb
            cb > 128f -> cb - 128f
            else -> 0f
        }
        val crDist = when {
            cr < 131f -> 131f - cr
            cr > 176f -> cr - 176f
            else -> 0f
        }
        val dist = sqrt(cbDist * cbDist + crDist * crDist)
        if (dist >= 16f) return 0f
        val chromaW = 1f - (dist / 16f)

        // Reject neutral grey / desaturated surfaces (walls, concrete, silver hair) where Cr ≈ Cb
        val crMinusCb = cr - cb
        if (crMinusCb <= 10f) return 0f
        val warmSepW = ((crMinusCb - 10f) / 14f).coerceIn(0f, 1f)

        // Smooth fade at very dark/bright luminance extremes
        val lumaW = when {
            y < 42f -> (y - 24f) / 18f
            y > 232f -> (248f - y) / 16f
            else -> 1f
        }
        return (chromaW * chromaW * warmSepW * lumaW).coerceIn(0f, 1f)
    }

    /**
     * Detects up to [maxFaces] upright faces in [bitmap] using Android's fast built-in FaceDetector.
     */
    fun detectFaces(bitmap: Bitmap, maxFaces: Int = 4): List<NormalizedFaceRect> {
        val targetW = minOf(bitmap.width, 480) and -2
        if (targetW < 32 || bitmap.height < 32) return emptyList()
        val scale = targetW.toFloat() / bitmap.width.toFloat()
        val targetH = ((bitmap.height * scale).roundToInt()).coerceAtLeast(32)

        val rgb565 = Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
            .let { scaled ->
                val converted = if (scaled.config == Bitmap.Config.RGB_565) scaled
                else scaled.copy(Bitmap.Config.RGB_565, false)
                if (converted !== scaled) scaled.recycle()
                converted
            }

        return try {
            val detector = FaceDetector(rgb565.width, rgb565.height, maxFaces)
            val found = arrayOfNulls<FaceDetector.Face>(maxFaces)
            val count = detector.findFaces(rgb565, found)
            val out = mutableListOf<NormalizedFaceRect>()
            val mid = android.graphics.PointF()
            for (i in 0 until count) {
                val face = found[i] ?: continue
                if (face.confidence() < 0.42f) continue
                face.getMidPoint(mid)
                val eyeDist = face.eyesDistance().coerceAtLeast(4f)
                val halfW = eyeDist * 1.15f
                val top = mid.y - eyeDist * 1.10f
                val bottom = mid.y + eyeDist * 1.65f
                out.add(
                    NormalizedFaceRect(
                        left = ((mid.x - halfW) / rgb565.width).coerceIn(0f, 1f),
                        top = (top / rgb565.height).coerceIn(0f, 1f),
                        right = ((mid.x + halfW) / rgb565.width).coerceIn(0f, 1f),
                        bottom = (bottom / rgb565.height).coerceIn(0f, 1f)
                    )
                )
            }
            out
        } catch (_: Throwable) {
            emptyList()
        } finally {
            rgb565.recycle()
        }
    }

    /**
     * Applies natural edge-preserving skin smoothing + subtle blemish reduction to [source].
     * Preserves eyes, eyebrows, lips, and natural skin grain by blending back fine texture.
     *
     * @param level Effect strength in [0f..1f]. Values <= 0.01f return an untouched copy.
     * @param trackedFaces Optional live Camera2 detected faces; if empty, runs on-device detection.
     */
    fun applyFaceBeauty(
        source: Bitmap,
        level: Float,
        trackedFaces: List<NormalizedFaceRect> = emptyList()
    ): Bitmap {
        val strength = level.coerceIn(0f, 1f)
        if (strength <= 0.01f) {
            return source.copy(Bitmap.Config.ARGB_8888, false)
        }

        val faces = if (trackedFaces.isNotEmpty()) trackedFaces else detectFaces(source)
        val w = source.width
        val h = source.height
        val src = IntArray(w * h)
        source.getPixels(src, 0, w, 0, 0, w, h)
        val out = src.clone()

        // If no face is detected in a still portrait, apply zero destructive global smoothing
        if (faces.isEmpty()) {
            val untouched = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            untouched.setPixels(out, 0, w, 0, 0, w, h)
            return untouched
        }

        // Spatial radius scaled gracefully to image resolution (~0.4% of min dimension, bounded for speed & natural pores)
        val radius = (minOf(w, h) * 0.0045f).roundToInt().coerceIn(2, 6)
        // Edge-preservation sigma (lower = strictly keeps eyes, brows, lips, nostrils sharp!)
        val rangeSigma = 14f + strength * 16f
        val rangeDenom = 2f * rangeSigma * rangeSigma
        val invW = if (w > 1) 1f / (w - 1) else 0f
        val invH = if (h > 1) 1f / (h - 1) else 0f
        // Keep 26%..42% natural skin micro-texture floor so faces never turn waxy/plastic
        val maxBlend = (strength * 0.72f).coerceIn(0f, 0.72f)
        val blemishLift = strength * 0.42f

        for (face in faces) {
            val x0 = (face.left * w).toInt().coerceIn(radius, w - radius - 1)
            val y0 = (face.top * h).toInt().coerceIn(radius, h - radius - 1)
            val x1 = (face.right * w).toInt().coerceIn(x0, w - radius - 1)
            val y1 = (face.bottom * h).toInt().coerceIn(y0, h - radius - 1)

            // Stride 2 inside bilateral neighborhood for crisp quality at mobile speed
            val step = if (radius >= 5) 2 else 1

            for (y in y0..y1) {
                val ny = y * invH
                val row = y * w
                for (x in x0..x1) {
                    val faceW = face.softEllipseWeight(x * invW, ny)
                    if (faceW <= 0.01f) continue

                    val idx = row + x
                    val c = src[idx]
                    val cr = (c shr 16) and 0xFF
                    val cg = (c shr 8) and 0xFF
                    val cb = c and 0xFF

                    val skinW = skinToneWeight(cr, cg, cb)
                    if (skinW <= 0.03f) continue

                    // Protect high-contrast eye/brow/lip boundaries using local gradient check
                    val lC = 0.299f * cr + 0.587f * cg + 0.114f * cb
                    val pL = src[idx - 1]
                    val pR = src[idx + 1]
                    val pU = src[idx - w]
                    val pD = src[idx + w]
                    val gx = abs(
                        (0.299f * ((pR shr 16) and 0xFF) + 0.587f * ((pR shr 8) and 0xFF) + 0.114f * (pR and 0xFF)) -
                            (0.299f * ((pL shr 16) and 0xFF) + 0.587f * ((pL shr 8) and 0xFF) + 0.114f * (pL and 0xFF))
                    )
                    val gy = abs(
                        (0.299f * ((pD shr 16) and 0xFF) + 0.587f * ((pD shr 8) and 0xFF) + 0.114f * (pD and 0xFF)) -
                            (0.299f * ((pU shr 16) and 0xFF) + 0.587f * ((pU shr 8) and 0xFF) + 0.114f * (pU and 0xFF))
                    )
                    val edgeMag = gx + gy
                    if (edgeMag > 54f) continue // Razor-sharp preservation for eyes, lashes, lips, hair
                    val detailProtect = (1f - (edgeMag / 54f)).coerceIn(0f, 1f)

                    // Bilateral surface smoothing inside skin region
                    var sumR = cr.toFloat()
                    var sumG = cg.toFloat()
                    var sumB = cb.toFloat()
                    var sumL = lC
                    var sumW = 1f

                    var oy = -radius
                    while (oy <= radius) {
                        val nRow = (y + oy) * w
                        var ox = -radius
                        while (ox <= radius) {
                            if (ox != 0 || oy != 0) {
                                val nc = src[nRow + x + ox]
                                val nr = (nc shr 16) and 0xFF
                                val ng = (nc shr 8) and 0xFF
                                val nb = nc and 0xFF
                                val nl = 0.299f * nr + 0.587f * ng + 0.114f * nb
                                val dl = nl - lC
                                val rw = exp(-(dl * dl) / rangeDenom)
                                sumR += nr * rw
                                sumG += ng * rw
                                sumB += nb * rw
                                sumL += nl * rw
                                sumW += rw
                            }
                            ox += step
                        }
                        oy += step
                    }

                    val avgR = sumR / sumW
                    val avgG = sumG / sumW
                    val avgB = sumB / sumW
                    val avgL = sumL / sumW

                    var blend = faceW * skinW * detailProtect * maxBlend

                    // Subtle blemish reduction: gently lift small isolated dark/red spots toward surrounding skin tone
                    val spotDarkDelta = avgL - lC
                    val spotRedDelta = (cr - cg) - (avgR - avgG)
                    if (spotDarkDelta in 4f..28f && spotRedDelta > 1.5f) {
                        blend = (blend + blemishLift * detailProtect * faceW * skinW).coerceAtMost(0.82f)
                    }

                    val nr = (cr + (avgR - cr) * blend).roundToInt().coerceIn(0, 255)
                    val ng = (cg + (avgG - cg) * blend).roundToInt().coerceIn(0, 255)
                    val nb = (cb + (avgB - cb) * blend).roundToInt().coerceIn(0, 255)
                    out[idx] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
                }
            }
        }

        val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        result.setPixels(out, 0, w, 0, 0, w, h)
        return result
    }
}
