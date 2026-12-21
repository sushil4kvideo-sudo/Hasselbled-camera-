package com.example.camera

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure, JVM-testable adaptive Night Mode exposure & frame-count planner.
 * Analyzes scene luminance, shadow depth, bright highlights, camera shake (gyro),
 * tripod mode, and hardware manual exposure limits to select the slowest practical
 * shutter speed and optimal multi-frame count.
 */
object NightScenePlanner {

    enum class SceneClass(val label: String) {
        BRIGHT("Bright"),
        MODERATE_LOW("Low Light"),
        VERY_DARK("Very Dark"),
        EXTREME_DARK("Extreme Dark")
    }

    data class NightCapturePlan(
        val sceneClass: SceneClass,
        val frameCount: Int,
        val exposureTimeNs: Long,
        val iso: Int,
        val useManualExposure: Boolean,
        val captureHighlightBracket: Boolean,
        val highlightExposureTimeNs: Long,
        val avgLuma: Float,
        val shadowP10: Float,
        val highlightP99: Float,
        val cameraMotionRadPerSec: Float
    )

    fun analyzeLuminanceHistogram(lumaSamples: ByteArray, step: Int = 4): Triple<Float, Float, Float> {
        if (lumaSamples.isEmpty()) return Triple(64f, 20f, 180f)
        val hist = IntArray(256)
        var sum = 0L
        var cnt = 0
        var i = 0
        val s = step.coerceAtLeast(1)
        while (i < lumaSamples.size) {
            val v = lumaSamples[i].toInt() and 0xFF
            hist[v]++
            sum += v
            cnt++
            i += s
        }
        if (cnt == 0) return Triple(64f, 20f, 180f)
        val avg = sum.toFloat() / cnt
        val p10Target = (cnt * 0.10f).toInt()
        val p99Target = (cnt * 0.99f).toInt()
        var acc = 0
        var p10 = 0f
        var p99 = 255f
        var foundP10 = false
        for (v in 0..255) {
            acc += hist[v]
            if (!foundP10 && acc >= p10Target) {
                p10 = v.toFloat()
                foundP10 = true
            }
            if (acc >= p99Target) {
                p99 = v.toFloat()
                break
            }
        }
        return Triple(avg, p10, p99)
    }

    fun plan(
        avgLuma: Float,
        shadowP10: Float,
        highlightP99: Float,
        cameraMotionRadPerSec: Float,
        tripodMode: Boolean,
        supportsManualSensor: Boolean,
        minExposureNs: Long,
        maxExposureNs: Long,
        minIso: Int,
        maxIso: Int,
        meteredExposureNs: Long = 33_333_333L,
        meteredIso: Int = 400
    ): NightCapturePlan {
        val safeMinExp = minExposureNs.coerceAtLeast(100_000L)
        val safeMaxExp = maxExposureNs.coerceAtLeast(safeMinExp)
        val safeMinIso = minIso.coerceAtLeast(50)
        val safeMaxIso = maxIso.coerceAtLeast(safeMinIso)

        val sceneClass = when {
            avgLuma >= 110f -> SceneClass.BRIGHT
            avgLuma >= 45f -> SceneClass.MODERATE_LOW
            avgLuma >= 18f -> SceneClass.VERY_DARK
            else -> SceneClass.EXTREME_DARK
        }

        val isShaky = !tripodMode && cameraMotionRadPerSec > 0.18f
        val isMovingFast = !tripodMode && cameraMotionRadPerSec > 0.45f

        val baseFrames = when (sceneClass) {
            SceneClass.BRIGHT -> 4
            SceneClass.MODERATE_LOW -> if (tripodMode) 8 else if (isMovingFast) 6 else 8
            SceneClass.VERY_DARK -> if (tripodMode) 14 else if (isMovingFast) 10 else 12
            SceneClass.EXTREME_DARK -> if (tripodMode) 20 else if (isMovingFast) 12 else 16
        }

        // Balance maximum light collection vs motion blur & ISO noise
        val maxPracticalShutterNs = when {
            tripodMode -> when (sceneClass) {
                SceneClass.BRIGHT -> 33_333_333L
                SceneClass.MODERATE_LOW -> 250_000_000L // 1/4s
                SceneClass.VERY_DARK -> 1_000_000_000L // 1.0s
                SceneClass.EXTREME_DARK -> 2_000_000_000L // 2.0s (clamped to hardware max)
            }
            isMovingFast -> 16_666_667L // 1/60s to freeze motion
            isShaky -> 33_333_333L // 1/30s handheld shake guard
            else -> when (sceneClass) {
                SceneClass.BRIGHT -> 20_000_000L // 1/50s
                SceneClass.MODERATE_LOW -> 66_666_667L // 1/15s
                SceneClass.VERY_DARK -> 100_000_000L // 1/10s
                SceneClass.EXTREME_DARK -> 125_000_000L // 1/8s
            }
        }.coerceIn(safeMinExp, safeMaxExp)

        // Total exposure product from AE metering (ns * ISO)
        val baseEvProduct = (meteredExposureNs.coerceAtLeast(safeMinExp).toDouble() *
            meteredIso.coerceIn(safeMinIso, safeMaxIso).toDouble())

        // Gently boost exposure only when scene is genuinely dark; avoid overexposing bright signs
        val exposureBoost = when (sceneClass) {
            SceneClass.BRIGHT -> 1.0
            SceneClass.MODERATE_LOW -> if (shadowP10 < 20f) 1.35 else 1.15
            SceneClass.VERY_DARK -> if (highlightP99 > 235f) 1.45 else 1.85
            SceneClass.EXTREME_DARK -> if (highlightP99 > 235f) 1.65 else 2.4
        }

        val desiredProduct = baseEvProduct * exposureBoost
        // Prefer LONGEST practical shutter FIRST so ISO drops as low as possible for clean sensor SNR
        val chosenExp = maxPracticalShutterNs.coerceIn(safeMinExp, safeMaxExp)
        val idealIso = (desiredProduct / chosenExp.toDouble()).roundToInt()
        val chosenIso = idealIso.coerceIn(
            safeMinIso,
            minOf(safeMaxIso, if (tripodMode) 1600 else if (isMovingFast) 6400 else 3200)
        )

        val needsBracket = (sceneClass != SceneClass.BRIGHT && highlightP99 >= 220f) ||
            (sceneClass == SceneClass.VERY_DARK && highlightP99 >= 195f) ||
            (sceneClass == SceneClass.EXTREME_DARK && highlightP99 >= 180f)
        val bracketExp = (chosenExp / 4L).coerceIn(safeMinExp, maxOf(safeMinExp, chosenExp / 2L))

        return NightCapturePlan(
            sceneClass = sceneClass,
            frameCount = baseFrames,
            exposureTimeNs = chosenExp,
            iso = chosenIso,
            useManualExposure = supportsManualSensor && sceneClass != SceneClass.BRIGHT,
            captureHighlightBracket = needsBracket,
            highlightExposureTimeNs = bracketExp,
            avgLuma = avgLuma,
            shadowP10 = shadowP10,
            highlightP99 = highlightP99,
            cameraMotionRadPerSec = cameraMotionRadPerSec
        )
    }
}

/**
 * Advanced Computational Multi-Frame Night Photography engine, plus Tilt-Shift,
 * Text clarity, and Panorama stitching. Runs off the UI thread with parallel row-band workers.
 */
object NightModeProcessor {

    private const val TAG = "[NIGHT_MODE]"

    data class NightStats(
        val inputFrames: Int,
        val alignedFrames: Int,
        val avgSceneLuma: Float,
        val lowLightDetected: Boolean,
        val hdrBracketUsed: Boolean = false,
        val exposureTimeMs: Float = 0f,
        val iso: Int = 0,
        val rejectedGhostFraction: Float = 0f,
        val processingMs: Long = 0L
    )

    data class NightResult(
        val bitmap: Bitmap,
        val stats: NightStats
    )

    // Precomputed 256-entry bilateral weight LUT builders (zero Math.exp in hot pixel loops!)
    private fun buildRangeLut(sigma: Float): FloatArray {
        val invTwoSigmaSq = 1f / (2f * sigma * sigma).coerceAtLeast(1e-4f)
        return FloatArray(256) { d -> exp(-(d * d) * invTwoSigmaSq) }
    }

    /**
     * Production **Computational Night Photography** pipeline on uncompressed `YUV_420_888` frames:
     * 1. Picks the sharpest frame as the reference anchor via fast Laplacian gradient score.
     * 2. Registers every frame with gyro-seeded coarse-to-fine SAD + subpixel Lucas-Kanade
     *    global alignment + **6×6 local tile optical flow** (eliminates double edges & ghosting).
     * 3. Performs variance/motion-aware robust temporal averaging on BOTH luma and chroma in parallel.
     * 4. Fuses optional short-exposure highlight bracket (Mertens-style HDR roll-off) so street lights
     *    and bright signs keep natural detail while dark buildings recover rich texture.
     * 5. Applies edge-preserving LUT bilateral denoise + conservative micro-contrast (no watercolor!).
     */
    suspend fun processNightYuvBurst(
        frames: List<YuvFrameBuffer>,
        highlightFrame: YuvFrameBuffer? = null,
        tripodMode: Boolean = false,
        gyroTracker: GyroMotionTracker? = null,
        focalLengthPx: Float = 1500f,
        onProgress: ((String) -> Unit)? = null
    ): NightResult = withContext(Dispatchers.Default) {
        require(frames.isNotEmpty()) { "Night burst requires at least 1 YUV frame" }
        val t0 = System.currentTimeMillis()

        // 1. Score sharpness to anchor on the sharpest frame (never align sharp frames to a blurry one!)
        val ranked = coroutineScope {
            frames.mapIndexed { idx, f ->
                async(Dispatchers.Default) {
                    idx to FrameQualityScorer.scoreYuvFrame(f)
                }
            }.awaitAll()
        }
        val refIdx = ranked.maxByOrNull { it.second.combinedScore }?.first ?: 0
        val orderedFrames = buildList {
            add(frames[refIdx])
            frames.forEachIndexed { idx, f -> if (idx != refIdx) add(f) }
        }

        val ref = orderedFrames[0]
        val w = ref.width
        val h = ref.height
        val (avgLuma, shadowP10, highlightP99) = NightScenePlanner.analyzeLuminanceHistogram(ref.y, step = 12)
        val isLowLight = avgLuma < 105f

        onProgress?.invoke("Aligning ${orderedFrames.size} night frames…")

        // 2. Align all burst frames (+ optional highlight bracket) in parallel using gyro seed + 6×6 local tile flow
        val gains = FloatArray(orderedFrames.size) { 1f }
        val alignments = coroutineScope {
            orderedFrames.mapIndexed { idx, cand ->
                async(Dispatchers.Default) {
                    if (idx == 0) {
                        SuperResMath.AlignmentResult(
                            dx = 0f, dy = 0f, meanError = 0f,
                            tileFlowX = FloatArray(36), tileFlowY = FloatArray(36),
                            tileValid = BooleanArray(36) { true },
                            gridCols = 6, gridRows = 6
                        )
                    } else if (tripodMode) {
                        gains[idx] = SuperResMath.estimateExposureGain(ref.y, cand.y)
                        SuperResMath.alignFrameToReference(
                            refY = ref.y, candY = cand.y, w = w, h = h,
                            candGain = gains[idx], gyroSeedDx = 0f, gyroSeedDy = 0f,
                            gridCols = 6, gridRows = 6
                        )
                    } else {
                        gains[idx] = SuperResMath.estimateExposureGain(ref.y, cand.y)
                        val (gDx, gDy) = gyroTracker?.estimatePixelShift(
                            ref.timestampNs, cand.timestampNs, focalLengthPx
                        ) ?: (0f to 0f)
                        SuperResMath.alignFrameToReference(
                            refY = ref.y, candY = cand.y, w = w, h = h,
                            candGain = gains[idx], gyroSeedDx = gDx, gyroSeedDy = gDy,
                            gridCols = 6, gridRows = 6
                        )
                    }
                }
            }.awaitAll()
        }

        // Align optional underexposed highlight frame (don't match its brightness to ref — use raw ratio!)
        val highlightAlign = if (highlightFrame != null && highlightFrame.width == w && highlightFrame.height == h) {
            val hGain = SuperResMath.estimateExposureGain(ref.y, highlightFrame.y)
            SuperResMath.alignFrameToReference(
                refY = ref.y, candY = highlightFrame.y, w = w, h = h,
                candGain = hGain, gridCols = 4, gridRows = 4
            )
        } else null

        val maxAllowedErr = if (tripodMode) 36f else 42f
        val validIndices = orderedFrames.indices.filter { idx -> idx == 0 || alignments[idx].meanError <= maxAllowedErr }
        val alignedCount = validIndices.size

        onProgress?.invoke("Merging $alignedCount/${orderedFrames.size} frames…")

        // 3. Parallel multi-core row-band temporal NR + HDR highlight fusion + natural night tone curve
        val outPixels = IntArray(w * h)
        val numWorkers = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)
        val bandH = ((h + numWorkers - 1) / numWorkers).coerceAtLeast(32)
        val motionThresh = if (tripodMode) 22f else 30f
        val noiseLut = buildRangeLut(sigma = motionThresh * 0.65f)
        val denoiseLut = buildRangeLut(sigma = if (isLowLight) 16f else 10f)
        val denoiseStrength = if (isLowLight) 0.42f else 0.18f

        // Conservative natural tone mapping: lifts dark shadows without bleaching night sky or street lights
        val shadowLift = when {
            avgLuma < 22f -> 0.56f
            avgLuma < 45f -> 0.42f
            avgLuma < 75f -> 0.28f
            avgLuma < 105f -> 0.14f
            else -> 0.0f
        }
        val midGain = when {
            avgLuma < 22f -> 1.55f
            avgLuma < 45f -> 1.32f
            avgLuma < 75f -> 1.16f
            avgLuma < 105f -> 1.05f
            else -> 1.0f
        }
        // Keep dark night skies anchored cleanly near deep black when shadowP10 is very low
        val skyBlackAnchor = if (avgLuma < 40f && shadowP10 < 12f) 0.025f else 0f

        val ghostRejectedCounts = IntArray(numWorkers)
        val totalSamplesCounts = LongArray(numWorkers)

        coroutineScope {
            val jobs = (0 until numWorkers).mapNotNull { workerIdx ->
                val yStart = workerIdx * bandH
                if (yStart >= h) return@mapNotNull null
                val yEnd = (yStart + bandH).coerceAtMost(h)
                async(Dispatchers.Default) {
                    val bh = yEnd - yStart
                    val mergedY = FloatArray(w * bh)
                    val mergedU = FloatArray(w * bh)
                    val mergedV = FloatArray(w * bh)
                    val uvW = ref.uvWidth
                    val uvH = ref.uvHeight
                    var rejected = 0
                    var totalCand = 0L

                    for (y in yStart until yEnd) {
                        val localY = y - yStart
                        val dstRow = localY * w
                        val srcRow = y * w
                        val cy = (y shr 1).coerceIn(0, uvH - 1)
                        val cRow = cy * uvW

                        for (x in 0 until w) {
                            val refYVal = (ref.y[srcRow + x].toInt() and 0xFF).toFloat()
                            val cx = (x shr 1).coerceIn(0, uvW - 1)
                            val refUVal = (ref.u[cRow + cx].toInt() and 0xFF).toFloat()
                            val refVVal = (ref.v[cRow + cx].toInt() and 0xFF).toFloat()

                            var ySum = refYVal
                            var uSum = refUVal
                            var vSum = refVVal
                            var wSum = 1f

                            for (k in 1 until validIndices.size) {
                                val fIdx = validIndices[k]
                                val cand = orderedFrames[fIdx]
                                val al = alignments[fIdx]
                                val tw = (w / al.gridCols).coerceAtLeast(1)
                                val th = (h / al.gridRows).coerceAtLeast(1)
                                val tIdx = ((y / th).coerceIn(0, al.gridRows - 1)) * al.gridCols +
                                    (x / tw).coerceIn(0, al.gridCols - 1)
                                val fx = x + al.tileFlowX[tIdx]
                                val fy = y + al.tileFlowY[tIdx]
                                if (fx < 0f || fx >= w - 1 || fy < 0f || fy >= h - 1) continue

                                totalCand++
                                val candYVal = (SuperResMath.sampleBilinear(cand.y, w, h, fx, fy) * gains[fIdx]).coerceIn(0f, 255f)
                                val diff = abs(candYVal - refYVal).roundToInt().coerceIn(0, 255)
                                val motionW = if (diff >= motionThresh * 1.9f) 0f else noiseLut[diff]
                                if (motionW < 0.05f) {
                                    rejected++
                                    continue
                                }
                                val cfx = (fx * 0.5f).coerceIn(0f, uvW - 1.001f)
                                val cfy = (fy * 0.5f).coerceIn(0f, uvH - 1.001f)
                                val candU = SuperResMath.sampleBilinear(cand.u, uvW, uvH, cfx, cfy)
                                val candV = SuperResMath.sampleBilinear(cand.v, uvW, uvH, cfx, cfy)

                                ySum += candYVal * motionW
                                uSum += candU * motionW
                                vSum += candV * motionW
                                wSum += motionW
                            }

                            var finalY = (ySum / wSum).coerceIn(0f, 255f)
                            var finalU = (uSum / wSum).coerceIn(0f, 255f)
                            var finalV = (vSum / wSum).coerceIn(0f, 255f)

                            // HDR exposure fusion: recover clipped highlights from short-exposure bracket frame
                            if (highlightFrame != null && highlightAlign != null && finalY > 195f) {
                                val hfx = x + highlightAlign.dx
                                val hfy = y + highlightAlign.dy
                                if (hfx >= 0f && hfx < w - 1 && hfy >= 0f && hfy < h - 1) {
                                    val blendT = ((finalY - 195f) / 55f).coerceIn(0f, 1f)
                                    val hY = SuperResMath.sampleBilinear(highlightFrame.y, w, h, hfx, hfy)
                                    val hU = SuperResMath.sampleBilinear(highlightFrame.u, uvW, uvH, (hfx * 0.5f).coerceIn(0f, uvW - 1.001f), (hfy * 0.5f).coerceIn(0f, uvH - 1.001f))
                                    val hV = SuperResMath.sampleBilinear(highlightFrame.v, uvW, uvH, (hfx * 0.5f).coerceIn(0f, uvW - 1.001f), (hfy * 0.5f).coerceIn(0f, uvH - 1.001f))
                                    // Preserve natural street-light color & sign legibility instead of pure white clip
                                    val recoverW = blendT * 0.72f
                                    finalY = finalY * (1f - recoverW) + hY * recoverW
                                    finalU = finalU * (1f - recoverW * 0.85f) + hU * (recoverW * 0.85f)
                                    finalV = finalV * (1f - recoverW * 0.85f) + hV * (recoverW * 0.85f)
                                }
                            }

                            val outIdx = dstRow + x
                            mergedY[outIdx] = finalY
                            mergedU[outIdx] = finalU
                            mergedV[outIdx] = finalV
                        }
                    }

                    // Fast LUT-based spatial edge-preserving polish + natural dynamic-range curve
                    for (localY in 0 until bh) {
                        val y = yStart + localY
                        val row = localY * w
                        val outRow = y * w
                        val hasUp = localY > 0
                        val hasDown = localY < bh - 1
                        for (x in 0 until w) {
                            val i = row + x
                            val cY = mergedY[i]
                            var sY = cY
                            var sU = mergedU[i]
                            var sV = mergedV[i]
                            var ws = 1f

                            if (x > 0) {
                                val ni = i - 1
                                val d = abs(mergedY[ni] - cY).roundToInt().coerceIn(0, 255)
                                val wgt = denoiseLut[d] * denoiseStrength
                                sY += mergedY[ni] * wgt; sU += mergedU[ni] * wgt; sV += mergedV[ni] * wgt; ws += wgt
                            }
                            if (x < w - 1) {
                                val ni = i + 1
                                val d = abs(mergedY[ni] - cY).roundToInt().coerceIn(0, 255)
                                val wgt = denoiseLut[d] * denoiseStrength
                                sY += mergedY[ni] * wgt; sU += mergedU[ni] * wgt; sV += mergedV[ni] * wgt; ws += wgt
                            }
                            if (hasUp) {
                                val ni = i - w
                                val d = abs(mergedY[ni] - cY).roundToInt().coerceIn(0, 255)
                                val wgt = denoiseLut[d] * denoiseStrength
                                sY += mergedY[ni] * wgt; sU += mergedU[ni] * wgt; sV += mergedV[ni] * wgt; ws += wgt
                            }
                            if (hasDown) {
                                val ni = i + w
                                val d = abs(mergedY[ni] - cY).roundToInt().coerceIn(0, 255)
                                val wgt = denoiseLut[d] * denoiseStrength
                                sY += mergedY[ni] * wgt; sU += mergedU[ni] * wgt; sV += mergedV[ni] * wgt; ws += wgt
                            }

                            val dY = sY / ws
                            // Conservative edge-gated micro-detail recovery (never amplifies flat shadow noise)
                            val detail = cY - dY
                            val sharpY = if (abs(detail) > 3.5f && dY > 18f) dY + detail * 0.24f else dY

                            // Adaptive natural night tone mapping:
                            // log-shoulder protects highlights; gentle shadow lift recovers building textures;
                            // skyBlackAnchor keeps dark night skies deep and natural.
                            val norm = ((sharpY / 255f) - skyBlackAnchor).coerceAtLeast(0f) / (1f - skyBlackAnchor)
                            val lifted = if (shadowLift > 0f) {
                                val s = norm * midGain
                                val shadowCurve = s / (1f + s * 0.22f)
                                val mix = (1f - norm).coerceIn(0f, 1f)
                                (norm + (shadowCurve.pow(1f - shadowLift * 0.55f) - norm) * (0.45f + 0.55f * mix))
                                    .coerceIn(0f, 1f)
                            } else {
                                norm
                            }
                            val mappedY = (lifted * 255f).coerceIn(0f, 255f)
                            // Gentle chroma preservation matching luminance lift without oversaturating shadows
                            val satScale = if (mappedY < 24f) 0.85f else 1.04f
                            val u = ((sU / ws) - 128f) * satScale
                            val v = ((sV / ws) - 128f) * satScale

                            val r = (mappedY + 1.402f * v).roundToInt().coerceIn(0, 255)
                            val g = (mappedY - 0.344136f * u - 0.714136f * v).roundToInt().coerceIn(0, 255)
                            val b = (mappedY + 1.772f * u).roundToInt().coerceIn(0, 255)
                            outPixels[outRow + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                        }
                    }

                    ghostRejectedCounts[workerIdx] = rejected
                    totalSamplesCounts[workerIdx] = totalCand
                }
            }
            jobs.awaitAll()
        }

        val outBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        outBitmap.setPixels(outPixels, 0, w, 0, 0, w, h)

        val finalBitmap = if (ref.rotationDegrees != 0) {
            val mat = android.graphics.Matrix().apply { postRotate(ref.rotationDegrees.toFloat()) }
            val rotated = runCatching {
                Bitmap.createBitmap(outBitmap, 0, 0, outBitmap.width, outBitmap.height, mat, true)
            }.getOrDefault(outBitmap)
            if (rotated !== outBitmap) outBitmap.recycle()
            rotated
        } else outBitmap

        val totalRej = ghostRejectedCounts.sum()
        val totalSamp = totalSamplesCounts.sum().coerceAtLeast(1L)
        val dtMs = System.currentTimeMillis() - t0
        val expMs = ref.exposureTimeNs / 1_000_000f

        Log.i(
            TAG,
            "Night YUV processed: ${w}x${h} aligned=$alignedCount/${orderedFrames.size} " +
                "avgLuma=${"%.1f".format(avgLuma)} p10=${"%.0f".format(shadowP10)} p99=${"%.0f".format(highlightP99)} " +
                "hdrBracket=${highlightFrame != null && highlightAlign != null} exp=${"%.1f".format(expMs)}ms iso=${ref.iso} " +
                "ghostRej=${"%.1f".format(totalRej * 100f / totalSamp)}% took=${dtMs}ms"
        )

        NightResult(
            bitmap = finalBitmap,
            stats = NightStats(
                inputFrames = orderedFrames.size + (if (highlightFrame != null) 1 else 0),
                alignedFrames = alignedCount,
                avgSceneLuma = avgLuma,
                lowLightDetected = isLowLight,
                hdrBracketUsed = highlightFrame != null && highlightAlign != null,
                exposureTimeMs = expMs,
                iso = ref.iso,
                rejectedGhostFraction = (totalRej.toFloat() / totalSamp).coerceIn(0f, 1f),
                processingMs = dtMs
            )
        )
    }

    /**
     * Upgraded Bitmap fallback Night Mode pipeline (used only if Camera2 YUV night session is unavailable).
     */
    suspend fun processNightBurst(
        frames: List<Bitmap>,
        tripodMode: Boolean = false
    ): NightResult = withContext(Dispatchers.Default) {
        require(frames.isNotEmpty()) { "Night burst requires at least 1 frame" }
        val t0 = System.currentTimeMillis()

        val refRaw = frames.first()
        val maxDim = 2560
        val scale = if (maxOf(refRaw.width, refRaw.height) > maxDim) {
            maxDim.toFloat() / maxOf(refRaw.width, refRaw.height)
        } else 1f
        val w = (refRaw.width * scale).roundToInt().coerceAtLeast(16) and -2
        val h = (refRaw.height * scale).roundToInt().coerceAtLeast(16) and -2

        val workingFrames = frames.map { bmp ->
            if (bmp.width == w && bmp.height == h) bmp
            else Bitmap.createScaledBitmap(bmp, w, h, true)
        }

        // Convert to compact YuvFrameBuffers to reuse the exact full-strength computational stack
        val yuvFrames = workingFrames.map { bmp ->
            val px = IntArray(w * h)
            bmp.getPixels(px, 0, w, 0, 0, w, h)
            val yArr = ByteArray(w * h)
            val uArr = ByteArray((w / 2) * (h / 2))
            val vArr = ByteArray((w / 2) * (h / 2))
            for (y in 0 until h) {
                val row = y * w
                val crow = (y shr 1) * (w / 2)
                for (x in 0 until w) {
                    val c = px[row + x]
                    val r = (c shr 16) and 0xFF
                    val g = (c shr 8) and 0xFF
                    val b = c and 0xFF
                    yArr[row + x] = (0.299f * r + 0.587f * g + 0.114f * b).roundToInt().coerceIn(0, 255).toByte()
                    if ((y and 1) == 0 && (x and 1) == 0) {
                        val cIdx = crow + (x shr 1)
                        uArr[cIdx] = ((-0.168736f * r - 0.331264f * g + 0.5f * b) + 128f).roundToInt().coerceIn(0, 255).toByte()
                        vArr[cIdx] = ((0.5f * r - 0.418688f * g - 0.081312f * b) + 128f).roundToInt().coerceIn(0, 255).toByte()
                    }
                }
            }
            YuvFrameBuffer(w, h, yArr, uArr, vArr, 0L, 0)
        }

        workingFrames.forEachIndexed { i, b ->
            if (b !== frames[i]) b.recycle()
        }

        val res = processNightYuvBurst(yuvFrames, highlightFrame = null, tripodMode = tripodMode)
        res.copy(stats = res.stats.copy(processingMs = System.currentTimeMillis() - t0))
    }

    /**
     * Deprecated legacy stub retained only for binary compatibility with older call sites.
     * All real Portrait Mode bokeh (preview, video, and high-res capture) is now processed
     * exclusively by [PortraitAiEngine] using bundled MediaPipe LiteRT segmentation models.
     */
    @Deprecated(
        message = "Use PortraitAiEngine.processPortraitCapture for real AI two-layer portrait segmentation."
    )
    suspend fun processPortraitBokeh(source: Bitmap, blurLevel: Float): Bitmap =
        withContext(Dispatchers.Default) {
            source
        }

    /**
     * Real selective-focus Tilt-Shift blur rendered directly into the captured JPEG.
     */
    suspend fun processTiltShift(source: Bitmap, focusBandPos: Float): Bitmap =
        withContext(Dispatchers.Default) {
            val w = source.width
            val h = source.height
            val smallW = (w / 5).coerceAtLeast(32)
            val smallH = (h / 5).coerceAtLeast(32)
            val blurredSmall = boxBlurBitmap(Bitmap.createScaledBitmap(source, smallW, smallH, true), radius = 6)
            val blurred = Bitmap.createScaledBitmap(blurredSmall, w, h, true)
            blurredSmall.recycle()

            val srcPx = IntArray(w * h)
            val blurPx = IntArray(w * h)
            source.getPixels(srcPx, 0, w, 0, 0, w, h)
            blurred.getPixels(blurPx, 0, w, 0, 0, w, h)

            val centerY = h * focusBandPos.coerceIn(0.2f, 0.8f)
            val sharpHalf = h * 0.12f
            val fadeZone = h * 0.18f

            for (y in 0 until h) {
                val dist = abs(y - centerY)
                val mask = ((dist - sharpHalf) / fadeZone).coerceIn(0f, 1f)
                if (mask > 0.01f) {
                    val row = y * w
                    for (x in 0 until w) {
                        val s = srcPx[row + x]
                        val b = blurPx[row + x]
                        val r = (((s shr 16) and 0xFF) * (1f - mask) + ((b shr 16) and 0xFF) * mask).roundToInt()
                        val g = (((s shr 8) and 0xFF) * (1f - mask) + ((b shr 8) and 0xFF) * mask).roundToInt()
                        val bl = ((s and 0xFF) * (1f - mask) + (b and 0xFF) * mask).roundToInt()
                        srcPx[row + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
                    }
                }
            }
            blurred.recycle()
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
                setPixels(srcPx, 0, w, 0, 0, w, h)
            }
        }

    /**
     * Real document clarity enhancement for TEXT mode (contrast stretch + gentle desaturation).
     */
    suspend fun processTextClarity(source: Bitmap): Bitmap =
        withContext(Dispatchers.Default) {
            val w = source.width
            val h = source.height
            val px = IntArray(w * h)
            source.getPixels(px, 0, w, 0, 0, w, h)
            for (i in px.indices) {
                val c = px[i]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val luma = (0.299f * r + 0.587f * g + 0.114f * b)
                val stretched = (((luma - 128f) * 1.48f) + 142f).coerceIn(0f, 255f)
                val nr = ((r * 0.25f + stretched * 0.75f)).roundToInt().coerceIn(0, 255)
                val ng = ((g * 0.25f + stretched * 0.75f)).roundToInt().coerceIn(0, 255)
                val nb = ((b * 0.25f + stretched * 0.75f)).roundToInt().coerceIn(0, 255)
                px[i] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
            }
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
                setPixels(px, 0, w, 0, 0, w, h)
            }
        }

    /**
     * Stitches multiple panoramic keyframes horizontally into a seamless wide bitmap.
     */
    suspend fun stitchPanorama(frames: List<Bitmap>): Bitmap =
        withContext(Dispatchers.Default) {
            require(frames.isNotEmpty())
            if (frames.size == 1) return@withContext frames.first()
            val h = frames.first().height
            val stripW = (frames.first().width * 0.52f).roundToInt().coerceAtLeast(16)
            val totalW = frames.first().width + (frames.size - 1) * stripW
            val out = Bitmap.createBitmap(totalW.coerceAtMost(8192), h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            var xOffset = 0
            frames.forEachIndexed { idx, bmp ->
                val srcRect = if (idx == 0) {
                    Rect(0, 0, bmp.width, bmp.height)
                } else {
                    Rect((bmp.width - stripW) / 2, 0, (bmp.width + stripW) / 2, bmp.height)
                }
                val dstW = srcRect.width()
                val dstRect = Rect(xOffset, 0, (xOffset + dstW).coerceAtMost(out.width), h)
                canvas.drawBitmap(bmp, srcRect, dstRect, paint)
                xOffset += dstW
            }
            out
        }

    private fun boxBlurBitmap(src: Bitmap, radius: Int): Bitmap {
        val w = src.width
        val h = src.height
        val px = IntArray(w * h)
        val tmp = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val r = radius.coerceIn(1, 10)
        val win = r * 2 + 1
        repeat(2) {
            for (y in 0 until h) {
                val row = y * w
                var sr = 0; var sg = 0; var sb = 0
                for (i in -r..r) {
                    val c = px[row + i.coerceIn(0, w - 1)]
                    sr += (c shr 16) and 0xFF; sg += (c shr 8) and 0xFF; sb += c and 0xFF
                }
                for (x in 0 until w) {
                    tmp[row + x] = (0xFF shl 24) or ((sr / win) shl 16) or ((sg / win) shl 8) or (sb / win)
                    val rem = px[row + (x - r).coerceIn(0, w - 1)]
                    val add = px[row + (x + r + 1).coerceIn(0, w - 1)]
                    sr += ((add shr 16) and 0xFF) - ((rem shr 16) and 0xFF)
                    sg += ((add shr 8) and 0xFF) - ((rem shr 8) and 0xFF)
                    sb += (add and 0xFF) - (rem and 0xFF)
                }
            }
            for (x in 0 until w) {
                var sr = 0; var sg = 0; var sb = 0
                for (i in -r..r) {
                    val c = tmp[i.coerceIn(0, h - 1) * w + x]
                    sr += (c shr 16) and 0xFF; sg += (c shr 8) and 0xFF; sb += c and 0xFF
                }
                for (y in 0 until h) {
                    px[y * w + x] = (0xFF shl 24) or ((sr / win) shl 16) or ((sg / win) shl 8) or (sb / win)
                    val rem = tmp[(y - r).coerceIn(0, h - 1) * w + x]
                    val add = tmp[(y + r + 1).coerceIn(0, h - 1) * w + x]
                    sr += ((add shr 16) and 0xFF) - ((rem shr 16) and 0xFF)
                    sg += ((add shr 8) and 0xFF) - ((rem shr 8) and 0xFF)
                    sb += (add and 0xFF) - (rem and 0xFF)
                }
            }
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            setPixels(px, 0, w, 0, 0, w, h)
        }
    }
}
