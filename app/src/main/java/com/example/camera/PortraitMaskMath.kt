package com.example.camera

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure Kotlin math & signal-processing core for the Two-Layer AI Portrait Engine.
 * Contains zero Android UI dependencies so every stage is 100% JVM unit-testable:
 *
 * 1. Aspect-preserving letterbox mapping (never distorts subject proportions or crops).
 * 2. MediaPipe 6-class semantic output decoding (auto-detects probabilities vs raw logits).
 * 3. Hair/ear/shoulder-preserving soft alpha refinement via Fast Joint Guided Filter.
 * 4. Motion-aware temporal mask stabilization (eliminates flicker during movement).
 * 5. Layer 2 relative background depth field (distance-from-subject + perspective falloff).
 * 6. Halo-free premultiplied background bokeh blur (excludes foreground pixels from blur kernel).
 * 7. Resolution-aware bilinear mask upsampling + sharp Layer 1 over blurred Layer 2 compositing.
 * 8. Zero-Bitmap upright YUV_420_888 -> RGB float sampler for real-time preview/video inference.
 */
/**
 * Controls the optical character of background separation in both Portrait Photo and Portrait Video.
 * Strictly affects real computational bokeh rendering (not physical lens aperture).
 */
enum class PortraitBokehStyle(val label: String, val shaderFactor: Float) {
    NATURAL("Natural", 0.0f),
    CREAMY("Creamy", 1.0f);

    companion object {
        fun fromStorage(raw: String?): PortraitBokehStyle =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: NATURAL
    }
}

object PortraitMaskMath {

    const val MODEL_INPUT_SIZE = 256
    const val MULTICLASS_CHANNELS = 6

    /** Maximum allowed age difference between a segmentation mask and a video frame before treating it as stale. */
    const val DEFAULT_MAX_MASK_AGE_NS = 280_000_000L

    /** Hard cutoff after which an expired mask smoothly fades out rather than popping abruptly. */
    const val HARD_MAX_MASK_AGE_NS = 700_000_000L

    /** Upper caps for latency-adaptive freshness windows when running on slower CPU fallback hardware. */
    const val MAX_ADAPTIVE_SOFT_AGE_NS = 1_500_000_000L
    const val MAX_ADAPTIVE_HARD_AGE_NS = 2_100_000_000L

    /**
     * Canonical lens key shared between [CameraEngine] and [CustomVideoPipeline] so Portrait Video
     * temporal resets never mismatch and wipe filter history between frames.
     */
    fun videoLensKey(cameraId: String, physicalId: String?, isFrontCamera: Boolean): String =
        "video_${cameraId}_${physicalId ?: ""}_$isFrontCamera"

    /**
     * Computes adaptive `(softAgeNs, hardAgeNs)` freshness bounds for a mask produced in
     * [inferenceMs]. Fast GPU inference stays on the tight default `(280ms, 700ms)` window,
     * while slower CPU/XNNPACK devices avoid dropping every newly produced mask forever.
     */
    fun computeAdaptiveMaskAgeBoundsNs(inferenceMs: Float): Pair<Long, Long> {
        val safeMs = if (inferenceMs.isFinite() && inferenceMs > 0f) inferenceMs else 0f
        val measuredSoftNs = (safeMs * 1.6f * 1_000_000f).toLong()
        if (measuredSoftNs <= DEFAULT_MAX_MASK_AGE_NS) {
            return DEFAULT_MAX_MASK_AGE_NS to HARD_MAX_MASK_AGE_NS
        }
        val softNs = measuredSoftNs.coerceAtMost(MAX_ADAPTIVE_SOFT_AGE_NS)
        val hardNs = max(HARD_MAX_MASK_AGE_NS, softNs + 600_000_000L)
            .coerceAtMost(MAX_ADAPTIVE_HARD_AGE_NS)
        return softNs to hardNs
    }

    /** Summary statistics from a segmentation output tensor for finiteness and collapse checks. */
    data class MaskOutputStats(
        val allFiniteInRange: Boolean,
        val min: Float,
        val max: Float,
        val mean: Float,
        val fgRatio: Float
    ) {
        val dynamicRange: Float get() = max - min
        val isCollapsedConstant: Boolean get() = dynamicRange < 1e-4f
    }

    /**
     * Evaluates a strided sample of a model output tensor `[0..1]` for finiteness, valid
     * probability range, dynamic range, and foreground ratio.
     */
    fun analyzeMaskOutput(output: FloatArray, expectedCount: Int, sampleTarget: Int = 256): MaskOutputStats {
        if (expectedCount <= 0 || output.size < expectedCount) {
            return MaskOutputStats(allFiniteInRange = false, min = 0f, max = 0f, mean = 0f, fgRatio = 0f)
        }
        val step = (expectedCount / sampleTarget.coerceAtLeast(16)).coerceAtLeast(1)
        var minVal = Float.POSITIVE_INFINITY
        var maxVal = Float.NEGATIVE_INFINITY
        var sum = 0.0
        var fg = 0
        var count = 0
        var i = 0
        while (i < expectedCount) {
            val v = output[i]
            if (!v.isFinite() || v < -0.05f || v > 1.05f) {
                return MaskOutputStats(allFiniteInRange = false, min = 0f, max = 0f, mean = 0f, fgRatio = 0f)
            }
            if (v < minVal) minVal = v
            if (v > maxVal) maxVal = v
            sum += v.toDouble()
            if (v > 0.5f) fg++
            count++
            i += step
        }
        if (count == 0) {
            return MaskOutputStats(allFiniteInRange = false, min = 0f, max = 0f, mean = 0f, fgRatio = 0f)
        }
        return MaskOutputStats(
            allFiniteInRange = true,
            min = minVal,
            max = maxVal,
            mean = (sum / count).toFloat(),
            fgRatio = fg.toFloat() / count.toFloat()
        )
    }

    // Adaptive bokeh FBO long-side tiers (preserves exact aspect ratio; never reduces final video resolution!)
    const val BOKEH_SIDE_HIGH = 640
    const val BOKEH_SIDE_MEDIUM = 512
    const val BOKEH_SIDE_LOW = 384

    enum class BokehStrengthTier(val label: String) {
        LOW("LOW"),
        MEDIUM("MEDIUM"),
        HIGH("HIGH")
    }

    /**
     * Classifies normalized bokeh strength [0..1] into quality/performance tiers without ever
     * reducing AI segmentation resolution or subject-edge accuracy.
     */
    fun computeBokehStrengthTier(bokehLevel: Float): BokehStrengthTier {
        val lvl = bokehLevel.coerceIn(0f, 1f)
        return when {
            lvl <= 0.34f -> BokehStrengthTier.LOW
            lvl <= 0.72f -> BokehStrengthTier.MEDIUM
            else -> BokehStrengthTier.HIGH
        }
    }

    /**
     * Combines the user's blur strength with the rolling frame-time cap so lower blur strength
     * actively runs fewer background blur pixels (lower latency, higher FPS) while full-res
     * subject segmentation and edge compositing remain at maximum quality.
     */
    fun computeStrengthAwareBokehMaxSide(
        bokehLevel: Float,
        perfCapMaxSide: Int
    ): Int {
        val safeCap = perfCapMaxSide.coerceIn(BOKEH_SIDE_LOW, BOKEH_SIDE_HIGH)
        return when (computeBokehStrengthTier(bokehLevel)) {
            BokehStrengthTier.LOW -> min(safeCap, 448)
            BokehStrengthTier.MEDIUM -> min(safeCap, 544)
            BokehStrengthTier.HIGH -> safeCap
        }
    }

    // Semantic channel indices for MediaPipe selfie_multiclass_256x256.tflite
    const val CLASS_BACKGROUND = 0
    const val CLASS_HAIR = 1
    const val CLASS_BODY_SKIN = 2
    const val CLASS_FACE_SKIN = 3
    const val CLASS_CLOTHES = 4
    const val CLASS_OTHERS = 5

    /**
     * Reusable zero-GC workspace owned strictly by the AI inference thread.
     * Eliminates ~3 MB/frame of temporary FloatArray allocations in Guided Filter & depth passes.
     */
    class GuidedFilterWorkspace(val size: Int) {
        val meanI = FloatArray(size)
        val meanP = FloatArray(size)
        val corrI = FloatArray(size)
        val corrIP = FloatArray(size)
        val scratch = FloatArray(size)
        val tmpI = FloatArray(size)
        val tmpIP = FloatArray(size)
        val dist = FloatArray(size)
    }

    /**
     * Computes an aspect-ratio-preserving, even-aligned bokeh working buffer size.
     * Never distorts geometry and never alters the full-resolution final recorded video output.
     */
    fun computeBokehBufferSize(srcW: Int, srcH: Int, maxLongSide: Int = BOKEH_SIDE_HIGH): Pair<Int, Int> {
        val safeW = srcW.coerceAtLeast(16)
        val safeH = srcH.coerceAtLeast(16)
        val longSide = max(safeW, safeH)
        val targetLong = maxLongSide.coerceIn(192, longSide)
        val scale = targetLong.toFloat() / longSide.toFloat()
        val bw = ((safeW * scale).roundToInt().coerceIn(96, safeW)) and -2
        val bh = ((safeH * scale).roundToInt().coerceIn(72, safeH)) and -2
        return bw.coerceAtLeast(64) to bh.coerceAtLeast(64)
    }

    /**
     * Dynamically adapts the bokeh FBO working resolution based on rolling GPU frame duration
     * with hysteresis so quality stays smooth and never oscillates frame-to-frame.
     */
    fun computeAdaptiveBokehMaxSide(
        avgFrameMs: Float,
        targetFps: Int,
        currentMaxSide: Int
    ): Int {
        val budgetMs = 1000f / targetFps.coerceIn(24, 60).toFloat()
        return when {
            avgFrameMs > budgetMs * 0.90f && currentMaxSide > BOKEH_SIDE_LOW -> {
                if (currentMaxSide > BOKEH_SIDE_MEDIUM) BOKEH_SIDE_MEDIUM else BOKEH_SIDE_LOW
            }
            avgFrameMs < budgetMs * 0.62f && currentMaxSide < BOKEH_SIDE_HIGH -> {
                if (currentMaxSide < BOKEH_SIDE_MEDIUM) BOKEH_SIDE_MEDIUM else BOKEH_SIDE_HIGH
            }
            else -> currentMaxSide.coerceIn(BOKEH_SIDE_LOW, BOKEH_SIDE_HIGH)
        }
    }

    /**
     * Checks whether a segmentation mask captured at [maskTimestampNs] is fresh enough to apply
     * to a video frame at [frameTimestampNs] and came from the same active camera [expectedLensKey].
     */
    fun isMaskFresh(
        maskTimestampNs: Long,
        frameTimestampNs: Long,
        maskLensKey: String,
        expectedLensKey: String,
        maxAgeNs: Long = DEFAULT_MAX_MASK_AGE_NS
    ): Boolean {
        if (expectedLensKey.isNotEmpty() && maskLensKey != expectedLensKey) return false
        if (maskTimestampNs <= 0L || frameTimestampNs <= 0L) return true
        val delta = frameTimestampNs - maskTimestampNs
        // Reject masks older than maxAgeNs or wildly from the future (> 2 frames ahead)
        return delta >= -80_000_000L && delta <= maxAgeNs
    }

    /**
     * Smooth confidence weight in `[0..1]` for mask aging.
     * Prevents jarring bokeh ON/OFF flickering during brief thermal spikes while fading out
     * cleanly if inference stalls or the active lens changes.
     */
    fun maskFreshnessConfidence(
        maskTimestampNs: Long,
        frameTimestampNs: Long,
        maskLensKey: String,
        expectedLensKey: String,
        softAgeNs: Long = DEFAULT_MAX_MASK_AGE_NS,
        hardAgeNs: Long = HARD_MAX_MASK_AGE_NS
    ): Float {
        if (expectedLensKey.isNotEmpty() && maskLensKey != expectedLensKey) return 0f
        if (maskTimestampNs <= 0L || frameTimestampNs <= 0L) return 1f
        val delta = frameTimestampNs - maskTimestampNs
        if (delta < -80_000_000L || delta >= hardAgeNs) return 0f
        if (delta <= softAgeNs) return 1f
        val t = ((delta - softAgeNs).toFloat() / (hardAgeNs - softAgeNs).coerceAtLeast(1L).toFloat()).coerceIn(0f, 1f)
        return 1f - t * t * (3f - 2f * t)
    }

    /**
     * Aspect-preserving letterbox mapping from source image (srcW x srcH) into square model input (dstSize x dstSize).
     * Guarantees the full subject fits inside the model receptive field with zero aspect distortion.
     */
    data class LetterboxSpec(
        val srcWidth: Int,
        val srcHeight: Int,
        val dstSize: Int,
        val scaledWidth: Int,
        val scaledHeight: Int,
        val padX: Int,
        val padY: Int
    ) {
        /** Maps normalized image coordinate [u, v] in [0..1] to model mask coordinate in [0..dstSize-1]. */
        fun imageUvToMaskX(u: Float): Float =
            padX + u.coerceIn(0f, 1f) * (scaledWidth - 1).coerceAtLeast(1)

        fun imageUvToMaskY(v: Float): Float =
            padY + v.coerceIn(0f, 1f) * (scaledHeight - 1).coerceAtLeast(1)
    }

    fun computeLetterbox(srcW: Int, srcH: Int, dstSize: Int = MODEL_INPUT_SIZE): LetterboxSpec {
        val safeW = srcW.coerceAtLeast(1)
        val safeH = srcH.coerceAtLeast(1)
        val safeDst = dstSize.coerceAtLeast(1)
        val scale = safeDst.toFloat() / max(safeW, safeH).toFloat()
        val scaledW = (safeW * scale).roundToInt().coerceIn(1, safeDst)
        val scaledH = (safeH * scale).roundToInt().coerceIn(1, safeDst)
        val padX = (safeDst - scaledW) / 2
        val padY = (safeDst - scaledH) / 2
        return LetterboxSpec(safeW, safeH, safeDst, scaledW, scaledH, padX, padY)
    }

    /**
     * Holds the decomposed two-layer semantic probabilities from `selfie_multiclass_256x256.tflite`:
     * - [subjectAlpha]: Layer 1 soft foreground probability in [0..1] (1 = person, 0 = background).
     * - [hairWeight]: Probability of fine hair strands (channel 1) for tighter edge matting.
     * - [backgroundProb]: Raw background class probability (channel 0).
     */
    data class MulticlassPortraitMask(
        val width: Int,
        val height: Int,
        val subjectAlpha: FloatArray,
        val hairWeight: FloatArray,
        val backgroundProb: FloatArray
    )

    /**
     * Decodes `[1, H, W, 6]` output from `selfie_multiclass_256x256.tflite`.
     * Automatically detects whether the exported graph already ends in softmax probabilities
     * or emits raw logits, preventing both double-softmax and unnormalized logit bugs.
     */
    fun decodeMulticlassOutput(
        output: FloatArray,
        width: Int = MODEL_INPUT_SIZE,
        height: Int = MODEL_INPUT_SIZE,
        outSubjectAlpha: FloatArray? = null,
        outHairWeight: FloatArray? = null,
        outBackgroundProb: FloatArray? = null
    ): MulticlassPortraitMask {
        val n = width * height
        require(output.size >= n * MULTICLASS_CHANNELS) {
            "Expected >= ${n * MULTICLASS_CHANNELS} floats, got ${output.size}"
        }
        val subj = if (outSubjectAlpha != null && outSubjectAlpha.size >= n) outSubjectAlpha else FloatArray(n)
        val hair = if (outHairWeight != null && outHairWeight.size >= n) outHairWeight else FloatArray(n)
        val bg = if (outBackgroundProb != null && outBackgroundProb.size >= n) outBackgroundProb else FloatArray(n)

        val alreadySoftmaxed = detectAlreadyProbabilityDistribution(output, n)

        for (i in 0 until n) {
            val base = i * MULTICLASS_CHANNELS
            val pBg: Float
            val pHair: Float
            val pBody: Float
            val pFace: Float
            val pClothes: Float
            val pOthers: Float

            if (alreadySoftmaxed) {
                pBg = output[base + CLASS_BACKGROUND].coerceIn(0f, 1f)
                pHair = output[base + CLASS_HAIR].coerceIn(0f, 1f)
                pBody = output[base + CLASS_BODY_SKIN].coerceIn(0f, 1f)
                pFace = output[base + CLASS_FACE_SKIN].coerceIn(0f, 1f)
                pClothes = output[base + CLASS_CLOTHES].coerceIn(0f, 1f)
                pOthers = output[base + CLASS_OTHERS].coerceIn(0f, 1f)
            } else {
                var maxLogit = output[base]
                for (c in 1 until MULTICLASS_CHANNELS) {
                    val v = output[base + c]
                    if (v > maxLogit) maxLogit = v
                }
                val e0 = exp((output[base + CLASS_BACKGROUND] - maxLogit).toDouble()).toFloat()
                val e1 = exp((output[base + CLASS_HAIR] - maxLogit).toDouble()).toFloat()
                val e2 = exp((output[base + CLASS_BODY_SKIN] - maxLogit).toDouble()).toFloat()
                val e3 = exp((output[base + CLASS_FACE_SKIN] - maxLogit).toDouble()).toFloat()
                val e4 = exp((output[base + CLASS_CLOTHES] - maxLogit).toDouble()).toFloat()
                val e5 = exp((output[base + CLASS_OTHERS] - maxLogit).toDouble()).toFloat()
                val invSum = 1f / (e0 + e1 + e2 + e3 + e4 + e5).coerceAtLeast(1e-6f)
                pBg = e0 * invSum
                pHair = e1 * invSum
                pBody = e2 * invSum
                pFace = e3 * invSum
                pClothes = e4 * invSum
                pOthers = e5 * invSum
            }

            // Combine semantic foreground classes; give tiny extra preservation boost to wispy hair & face/ears
            val rawFg = (1f - pBg).coerceIn(0f, 1f)
            val solidFg = (pBody + pFace + pClothes + pOthers).coerceIn(0f, 1f)
            // Keep delicate translucent hair edges soft rather than thresholded hard
            val hairAwareFg = if (pHair > 0.10f) {
                max(rawFg, (solidFg + pHair * 1.08f).coerceAtMost(1f))
            } else {
                rawFg
            }

            // Soft S-curve ONLY outside the hair transition zone to eliminate background haze
            // inside solid clothing/shoulders without crunching fine hair strands
            val refined = if (pHair > 0.12f) {
                hairAwareFg
            } else {
                softConfidenceCurve(hairAwareFg, lo = 0.08f, hi = 0.90f)
            }

            subj[i] = refined.coerceIn(0f, 1f)
            hair[i] = pHair
            bg[i] = pBg
        }

        return MulticlassPortraitMask(width, height, subj, hair, bg)
    }

    private fun detectAlreadyProbabilityDistribution(output: FloatArray, numPixels: Int): Boolean {
        val sampleStep = max(1, numPixels / 64)
        var checked = 0
        var validSum = 0
        var i = 0
        while (i < numPixels) {
            val base = i * MULTICLASS_CHANNELS
            var sum = 0f
            var allInUnit = true
            for (c in 0 until MULTICLASS_CHANNELS) {
                val v = output[base + c]
                if (!v.isFinite() || v < -0.02f || v > 1.02f) {
                    allInUnit = false
                    break
                }
                sum += v
            }
            if (allInUnit && abs(sum - 1f) < 0.06f) {
                validSum++
            }
            checked++
            i += sampleStep
        }
        return checked > 0 && validSum.toFloat() / checked.toFloat() >= 0.85f
    }

    /**
     * Smooth Hermite ramp remapping `[lo..hi]` -> `[0..1]`.
     * Removes faint background bleed (0.01..0.08) and weak interior holes (0.90..0.99)
     * while preserving genuine soft edge transitions.
     */
    fun softConfidenceCurve(alpha: Float, lo: Float = 0.10f, hi: Float = 0.88f): Float {
        if (alpha <= lo) return 0f
        if (alpha >= hi) return 1f
        val t = (alpha - lo) / (hi - lo).coerceAtLeast(1e-5f)
        return t * t * (3f - 2f * t)
    }

    /**
     * Refines a single-channel binary/person mask from `selfie_segmenter.tflite`
     * with a gentle confidence curve so mid-range probabilities stay natural around hair.
     */
    fun refineSelfieAlpha(
        rawMask: FloatArray,
        dstMask: FloatArray,
        count: Int
    ) {
        val n = min(count, min(rawMask.size, dstMask.size))
        for (i in 0 until n) {
            val raw = rawMask[i]
            val p = if (raw.isFinite()) raw.coerceIn(0f, 1f) else 0f
            // Keep delicate hair wisps (0.2..0.8) smooth; suppress faint background mist (<0.12)
            dstMask[i] = softConfidenceCurve(p, lo = 0.12f, hi = 0.86f)
        }
    }

    /**
     * Motion-aware adaptive temporal stabilization for real-time preview & Portrait Video.
     * - Static pixels with tiny noise (|delta| < 0.045) get strong smoothing (alphaMix = 0.22) -> zero flicker.
     * - Moderate/fast moving edges (|delta| > 0.16) snap decisively (alphaMix = 0.94) -> zero ghost trails.
     */
    fun stabilizeTemporally(
        previous: FloatArray,
        current: FloatArray,
        output: FloatArray,
        count: Int,
        hasPrevious: Boolean
    ) {
        stabilizeTemporallyAdaptive(
            previous = previous,
            current = current,
            output = output,
            count = count,
            hasPrevious = hasPrevious
        )
    }

    /**
     * Enhanced motion-aware temporal stabilization that tracks BOTH per-pixel edge delta AND
     * global frame motion energy (camera pan, fast subject entry/exit, sudden distance shift).
     * Returns the measured mean absolute delta so callers can also gate depth smoothing cleanly.
     */
    fun stabilizeTemporallyAdaptive(
        previous: FloatArray,
        current: FloatArray,
        output: FloatArray,
        count: Int,
        hasPrevious: Boolean,
        minWeight: Float = 0.18f,
        maxWeight: Float = 0.97f
    ): Float {
        val n = min(count, min(current.size, output.size))
        if (!hasPrevious || previous.size < n || n <= 0) {
            System.arraycopy(current, 0, output, 0, n)
            return 1f
        }

        // Fast subsampled global motion probe (O(256) ops) detects camera pan / subject entry-exit.
        // Only activate globalBoost when the frame is large enough (n >= 64) and a substantial
        // portion of pixels shifted — preventing a single moving limb from destabilizing static areas.
        var probeSum = 0f
        var probeCount = 0
        var movedCount = 0
        if (n >= 64) {
            val stride = max(1, n / 256)
            var idx = 0
            while (idx < n) {
                val d = abs(current[idx] - previous[idx])
                probeSum += d
                if (d > 0.08f) movedCount++
                probeCount++
                idx += stride
            }
        }
        val globalMotion = if (probeCount > 0) probeSum / probeCount else 0f
        val movedRatio = if (probeCount > 0) movedCount.toFloat() / probeCount.toFloat() else 0f
        // Boost responsiveness cleanly during whole-frame pans or when a subject enters/leaves.
        val globalBoost = if (movedRatio >= 0.35f) {
            ((globalMotion - 0.040f) / 0.095f).coerceIn(0f, 1f) * 0.50f
        } else {
            0f
        }
        val range = (maxWeight - minWeight).coerceAtLeast(0f)

        for (i in 0 until n) {
            val prev = previous[i]
            val curr = current[i]
            val diff = abs(curr - prev)
            // Tight hysteresis: steady low-light jitter stays locked; moving edges snap decisively
            // so old-frame masks never trail or ghost behind moving subjects.
            val motionT = ((diff - 0.040f) / 0.120f).coerceIn(0f, 1f)
            val smoothMotion = motionT * motionT * (3f - 2f * motionT)
            val weight = (minWeight + smoothMotion * range + globalBoost).coerceIn(minWeight, maxWeight)
            output[i] = (prev + (curr - prev) * weight).coerceIn(0f, 1f)
        }
        return globalMotion
    }

    /**
     * Stabilizes the Layer 2 background depth map synchronously with the foreground alpha motion,
     * eliminating sudden bokeh-strength jumps while staying responsive to camera distance changes.
     */
    fun stabilizeDepthField(
        previous: FloatArray,
        current: FloatArray,
        output: FloatArray,
        count: Int,
        hasPrevious: Boolean,
        globalMotion: Float
    ) {
        val n = min(count, min(current.size, output.size))
        if (!hasPrevious || previous.size < n || n <= 0) {
            System.arraycopy(current, 0, output, 0, n)
            return
        }
        val globalBoost = ((globalMotion - 0.04f) / 0.12f).coerceIn(0f, 1f) * 0.50f
        for (i in 0 until n) {
            val prev = previous[i]
            val curr = current[i]
            val diff = abs(curr - prev)
            val t = ((diff - 0.04f) / 0.18f).coerceIn(0f, 1f)
            val s = t * t * (3f - 2f * t)
            val weight = (0.28f + s * 0.66f + globalBoost).coerceIn(0.28f, 0.96f)
            output[i] = (prev + (curr - prev) * weight).coerceIn(0f, 1f)
        }
    }

    /**
     * Fast edge-aware Guided Filter (He et al.) operating on a grayscale luminance guide in [0..1].
     * Snaps the coarse AI mask cleanly onto true hair strands, ears, shoulders, and clothing borders
     * while smoothing noisy flat regions. Complexity is strictly O(W * H) regardless of radius!
     * Pass a pre-allocated [workspace] on real-time threads for zero GC allocations.
     */
    fun guidedFilterRefine(
        guideLuma: FloatArray,
        rawAlpha: FloatArray,
        outAlpha: FloatArray,
        width: Int,
        height: Int,
        radius: Int = 3,
        eps: Float = 0.0045f,
        hairWeight: FloatArray? = null,
        workspace: GuidedFilterWorkspace? = null
    ) {
        val n = width * height
        if (n <= 0 || guideLuma.size < n || rawAlpha.size < n || outAlpha.size < n) return

        val ws = if (workspace != null && workspace.size >= n) workspace else null
        val meanI = ws?.meanI ?: FloatArray(n)
        val meanP = ws?.meanP ?: FloatArray(n)
        val corrI = ws?.corrI ?: FloatArray(n)
        val corrIP = ws?.corrIP ?: FloatArray(n)
        val scratch = ws?.scratch ?: FloatArray(n)
        val tmpI = ws?.tmpI ?: FloatArray(n)
        val tmpIP = ws?.tmpIP ?: FloatArray(n)

        for (i in 0 until n) {
            val g = guideLuma[i]
            val p = rawAlpha[i]
            tmpI[i] = g * g
            tmpIP[i] = g * p
        }

        boxFilterFloat(guideLuma, meanI, scratch, width, height, radius)
        boxFilterFloat(rawAlpha, meanP, scratch, width, height, radius)
        boxFilterFloat(tmpI, corrI, scratch, width, height, radius)
        boxFilterFloat(tmpIP, corrIP, scratch, width, height, radius)

        val a = tmpI // reuse buffer
        val b = tmpIP // reuse buffer
        for (i in 0 until n) {
            val mI = meanI[i]
            val mP = meanP[i]
            val varI = (corrI[i] - mI * mI).coerceAtLeast(0f)
            val covIP = corrIP[i] - mI * mP
            // Slightly tighter regularization around hair to preserve wispy edge detail
            val localEps = if (hairWeight != null && hairWeight[i] > 0.12f) eps * 0.45f else eps
            val ai = covIP / (varI + localEps)
            a[i] = ai
            b[i] = mP - ai * mI
        }

        val meanA = meanI // reuse
        val meanB = meanP // reuse
        boxFilterFloat(a, meanA, scratch, width, height, radius)
        boxFilterFloat(b, meanB, scratch, width, height, radius)

        for (i in 0 until n) {
            val refined = (meanA[i] * guideLuma[i] + meanB[i]).coerceIn(0f, 1f)
            // Keep solid interior core confidently locked at 1.0 and far background at 0.0
            val raw = rawAlpha[i]
            outAlpha[i] = when {
                raw >= 0.96f && refined >= 0.85f -> max(refined, raw)
                raw <= 0.04f && refined <= 0.15f -> min(refined, raw)
                else -> refined
            }
        }
    }

    /**
     * Computes Layer 2 relative background depth factor in [0..1] from the subject alpha mask:
     * - 0.0 = subject foreground (keep razor sharp)
     * - ~0.35..0.65 = near-background plane right around shoulders/torso (gentle natural transition)
     * - 1.0 = far background (full optical bokeh disc)
     *
     * Uses two-pass Chamfer distance from foreground pixels blended with a subtle vertical
     * perspective gradient so skies/upper walls naturally fall further out of focus than ground.
     */
    fun computeBackgroundDepthField(
        subjectAlpha: FloatArray,
        outDepth: FloatArray,
        width: Int,
        height: Int,
        workspace: GuidedFilterWorkspace? = null
    ) {
        val n = width * height
        if (n <= 0 || subjectAlpha.size < n || outDepth.size < n) return

        val maxDist = (min(width, height) * 0.16f).coerceAtLeast(8f)
        val dist = if (workspace != null && workspace.size >= n) workspace.dist else FloatArray(n)
        val inf = maxDist * 4f

        for (i in 0 until n) {
            dist[i] = if (subjectAlpha[i] >= 0.45f) 0f else inf
        }

        // Forward Chamfer pass (3-4-3 metric approximation)
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                val idx = row + x
                var d = dist[idx]
                if (d == 0f) continue
                if (x > 0) d = min(d, dist[idx - 1] + 1f)
                if (y > 0) {
                    val up = idx - width
                    d = min(d, dist[up] + 1f)
                    if (x > 0) d = min(d, dist[up - 1] + 1.414f)
                    if (x < width - 1) d = min(d, dist[up + 1] + 1.414f)
                }
                dist[idx] = d
            }
        }
        // Backward Chamfer pass
        for (y in height - 1 downTo 0) {
            val row = y * width
            for (x in width - 1 downTo 0) {
                val idx = row + x
                var d = dist[idx]
                if (d == 0f) continue
                if (x < width - 1) d = min(d, dist[idx + 1] + 1f)
                if (y < height - 1) {
                    val dn = idx + width
                    d = min(d, dist[dn] + 1f)
                    if (x < width - 1) d = min(d, dist[dn + 1] + 1.414f)
                    if (x > 0) d = min(d, dist[dn - 1] + 1.414f)
                }
                dist[idx] = d
            }
        }

        val invH = if (height > 1) 1f / (height - 1) else 0f
        for (y in 0 until height) {
            val row = y * width
            // Upper background is typically farther from the camera lens than lower ground plane
            val perspectivePrior = (1f - y * invH * 0.28f).coerceIn(0.72f, 1f)
            for (x in 0 until width) {
                val idx = row + x
                val bg = (1f - subjectAlpha[idx]).coerceIn(0f, 1f)
                if (bg <= 0.08f) {
                    outDepth[idx] = 0f
                } else {
                    val normDist = (dist[idx] / maxDist).coerceIn(0f, 1f)
                    val falloff = 0.48f + 0.52f * sqrt(normDist)
                    outDepth[idx] = (bg * falloff * perspectivePrior).coerceIn(0f, 1f)
                }
            }
        }
    }

    /**
     * Separable box blur (O(W*H)) with running sum for fast guided filtering.
     */
    private fun boxFilterFloat(
        src: FloatArray,
        dst: FloatArray,
        tmp: FloatArray,
        w: Int,
        h: Int,
        radius: Int
    ) {
        val r = radius.coerceAtLeast(1)
        val win = (r * 2 + 1).toFloat()
        // Horizontal
        for (y in 0 until h) {
            val row = y * w
            var sum = 0f
            for (k in -r..r) {
                sum += src[row + k.coerceIn(0, w - 1)]
            }
            for (x in 0 until w) {
                tmp[row + x] = sum / win
                val rem = src[row + (x - r).coerceIn(0, w - 1)]
                val add = src[row + (x + r + 1).coerceIn(0, w - 1)]
                sum += add - rem
            }
        }
        // Vertical
        for (x in 0 until w) {
            var sum = 0f
            for (k in -r..r) {
                sum += tmp[k.coerceIn(0, h - 1) * w + x]
            }
            for (y in 0 until h) {
                dst[y * w + x] = sum / win
                val rem = tmp[(y - r).coerceIn(0, h - 1) * w + x]
                val add = tmp[(y + r + 1).coerceIn(0, h - 1) * w + x]
                sum += add - rem
            }
        }
    }

    /**
     * Builds a **halo-free, foreground-excluded** blurred background image at working resolution.
     * Each pixel contributes weight `wBg = (1 - subjectAlpha)^2` so bright/dark subject colors
     * (skin, shirts, hair) NEVER bleed outward into the bokeh background — completely eliminating
     * glowing halos around hair and shoulders!
     */
    fun premultipliedBackgroundBlur(
        srcArgb: IntArray,
        subjectAlpha: FloatArray,
        w: Int,
        h: Int,
        radius: Int
    ): IntArray {
        val n = w * h
        val wr = FloatArray(n)
        val wg = FloatArray(n)
        val wb = FloatArray(n)
        val ww = FloatArray(n)

        for (i in 0 until n) {
            val c = srcArgb[i]
            val r = ((c shr 16) and 0xFF).toFloat()
            val g = ((c shr 8) and 0xFF).toFloat()
            val b = (c and 0xFF).toFloat()
            val bg = (1f - subjectAlpha[i]).coerceIn(0f, 1f)
            // Small epsilon weight keeps deep interior subject pixels safe from division by zero
            val weight = bg * bg + 0.002f
            wr[i] = r * weight
            wg[i] = g * weight
            wb[i] = b * weight
            ww[i] = weight
        }

        val scratch = FloatArray(n)
        val tmpR = FloatArray(n)
        val tmpG = FloatArray(n)
        val tmpB = FloatArray(n)
        val tmpW = FloatArray(n)
        val rad = radius.coerceIn(2, 18)

        // Two-pass separable box blur closely approximates a creamy Gaussian/optical bokeh disc
        repeat(2) {
            boxFilterFloat(wr, tmpR, scratch, w, h, rad)
            boxFilterFloat(wg, tmpG, scratch, w, h, rad)
            boxFilterFloat(wb, tmpB, scratch, w, h, rad)
            boxFilterFloat(ww, tmpW, scratch, w, h, rad)
            System.arraycopy(tmpR, 0, wr, 0, n)
            System.arraycopy(tmpG, 0, wg, 0, n)
            System.arraycopy(tmpB, 0, wb, 0, n)
            System.arraycopy(tmpW, 0, ww, 0, n)
        }

        val out = IntArray(n)
        for (i in 0 until n) {
            val invW = 1f / ww[i].coerceAtLeast(1e-5f)
            val r = (wr[i] * invW).roundToInt().coerceIn(0, 255)
            val g = (wg[i] * invW).roundToInt().coerceIn(0, 255)
            val b = (wb[i] * invW).roundToInt().coerceIn(0, 255)
            out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return out
    }

    /**
     * Bilinear sample from a float array (e.g. 256x256 mask or depth map) at continuous coordinates.
     */
    fun sampleBilinear(
        field: FloatArray,
        w: Int,
        h: Int,
        fx: Float,
        fy: Float
    ): Float {
        val x = fx.coerceIn(0f, (w - 1).toFloat())
        val y = fy.coerceIn(0f, (h - 1).toFloat())
        val x0 = x.toInt()
        val y0 = y.toInt()
        val x1 = (x0 + 1).coerceAtMost(w - 1)
        val y1 = (y0 + 1).coerceAtMost(h - 1)
        val dx = x - x0
        val dy = y - y0
        val v00 = field[y0 * w + x0]
        val v10 = field[y0 * w + x1]
        val v01 = field[y1 * w + x0]
        val v11 = field[y1 * w + x1]
        val top = v00 + (v10 - v00) * dx
        val bot = v01 + (v11 - v01) * dx
        return top + (bot - top) * dy
    }

    /**
     * Converts a packed ARGB int array into a letterboxed RGB float tensor (`[0, 1]` or `[-1, 1]`)
     * AND returns the matching grayscale luminance guide (for Guided Filter refinement).
     */
    fun fillLetterboxedRgbTensor(
        srcArgb: IntArray,
        srcW: Int,
        srcH: Int,
        spec: LetterboxSpec,
        outTensor: FloatArray,
        outGuideLuma: FloatArray,
        zeroToOne: Boolean
    ) {
        val dst = spec.dstSize
        java.util.Arrays.fill(outTensor, 0f)
        java.util.Arrays.fill(outGuideLuma, 0f)

        val invScaledW = if (spec.scaledWidth > 1) (srcW - 1).toFloat() / (spec.scaledWidth - 1) else 0f
        val invScaledH = if (spec.scaledHeight > 1) (srcH - 1).toFloat() / (spec.scaledHeight - 1) else 0f

        for (dy in 0 until spec.scaledHeight) {
            val sy = (dy * invScaledH).roundToInt().coerceIn(0, srcH - 1)
            val srcRow = sy * srcW
            val outRow = (dy + spec.padY) * dst
            for (dx in 0 until spec.scaledWidth) {
                val sx = (dx * invScaledW).roundToInt().coerceIn(0, srcW - 1)
                val c = srcArgb[srcRow + sx]
                val r = ((c shr 16) and 0xFF) / 255f
                val g = ((c shr 8) and 0xFF) / 255f
                val b = (c and 0xFF) / 255f
                val idx = outRow + dx + spec.padX
                val tBase = idx * 3
                if (zeroToOne) {
                    outTensor[tBase] = r
                    outTensor[tBase + 1] = g
                    outTensor[tBase + 2] = b
                } else {
                    outTensor[tBase] = r * 2f - 1f
                    outTensor[tBase + 1] = g * 2f - 1f
                    outTensor[tBase + 2] = b * 2f - 1f
                }
                outGuideLuma[idx] = 0.299f * r + 0.587f * g + 0.114f * b
            }
        }
    }

    /**
     * Un-letterboxes a mask from the square model space (`256x256`) into an upright `[outW x outH]`
     * grayscale byte buffer ready for GPU `GL_LUMINANCE` upload (`0 = background, 255 = subject`).
     * Optionally mirrors horizontally for front camera preview.
     */
    fun packMaskToUprightBytes(
        mask: FloatArray,
        spec: LetterboxSpec,
        outBytes: ByteArray,
        outW: Int = MODEL_INPUT_SIZE,
        outH: Int = MODEL_INPUT_SIZE,
        mirrorHorizontal: Boolean = false
    ) {
        val invW = if (outW > 1) 1f / (outW - 1) else 0f
        val invH = if (outH > 1) 1f / (outH - 1) else 0f
        for (y in 0 until outH) {
            val v = y * invH
            val my = spec.imageUvToMaskY(v)
            val row = y * outW
            for (x in 0 until outW) {
                val u = if (mirrorHorizontal) 1f - x * invW else x * invW
                val mx = spec.imageUvToMaskX(u)
                val a = sampleBilinear(mask, spec.dstSize, spec.dstSize, mx, my)
                outBytes[row + x] = (a.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255).toByte()
            }
        }
    }

    /**
     * Un-letterboxes BOTH subject alpha and relative background depth into a packed upright
     * `GL_LUMINANCE_ALPHA` buffer (`[alpha, depth]` pairs, size `outW * outH * 2`).
     * Allows the real-time Portrait Video shader to read refined foreground alpha (`.r`)
     * AND continuous optical depth/CoC (`.a`) from the SAME texture unit with zero extra slots!
     */
    fun packMaskAndDepthToUprightLaBytes(
        alphaMask: FloatArray,
        depthMask: FloatArray,
        spec: LetterboxSpec,
        outLaBytes: ByteArray,
        outW: Int = MODEL_INPUT_SIZE,
        outH: Int = MODEL_INPUT_SIZE,
        mirrorHorizontal: Boolean = false
    ) {
        val invW = if (outW > 1) 1f / (outW - 1) else 0f
        val invH = if (outH > 1) 1f / (outH - 1) else 0f
        for (y in 0 until outH) {
            val v = y * invH
            val my = spec.imageUvToMaskY(v)
            val row = y * outW
            for (x in 0 until outW) {
                val u = if (mirrorHorizontal) 1f - x * invW else x * invW
                val mx = spec.imageUvToMaskX(u)
                val a = sampleBilinear(alphaMask, spec.dstSize, spec.dstSize, mx, my)
                val d = sampleBilinear(depthMask, spec.dstSize, spec.dstSize, mx, my)
                val dst = (row + x) * 2
                outLaBytes[dst] = (a.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255).toByte()
                outLaBytes[dst + 1] = (d.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255).toByte()
            }
        }
    }

    /**
     * Copies the subject alpha channel (L byte) directly out of a packed `GL_LUMINANCE_ALPHA`
     * buffer, eliminating a redundant full bilinear resample pass per real-time video frame.
     */
    fun extractAlphaFromLaBytes(
        laBytes: ByteArray,
        outAlphaBytes: ByteArray,
        pixelCount: Int
    ) {
        val n = min(pixelCount, min(outAlphaBytes.size, laBytes.size / 2))
        for (i in 0 until n) {
            outAlphaBytes[i] = laBytes[i * 2]
        }
    }

    /**
     * Zero-Bitmap upright sampler directly from tightly packed YUV_420_888 planes into a square
     * `[256x256x3]` float tensor in `[0, 1]` (or `[-1, 1]`) and luminance guide.
     * Rotates by `rotationDegrees` so the AI network always receives upright human subjects!
     */
    /**
     * Zero-Bitmap upright bilinear sampler directly from tightly packed YUV_420_888 planes
     * (supports BOTH planar `uBytes`/`vBytes` AND semi-planar NV12/NV21 `uvBytes` with zero
     * CPU chroma de-interleaving!) into a square `[256x256x3]` float tensor and luminance guide.
     *
     * Bilinear Y sampling removes nearest-neighbor hair/edge aliasing & temporal shimmering.
     */
    fun fillTensorFromPackedYuv(
        yBytes: ByteArray,
        uBytes: ByteArray,
        vBytes: ByteArray,
        srcW: Int,
        srcH: Int,
        rotationDegrees: Int,
        mirrorHorizontal: Boolean,
        outTensor: FloatArray,
        outGuideLuma: FloatArray,
        zeroToOne: Boolean,
        dstSize: Int = MODEL_INPUT_SIZE
    ): LetterboxSpec = fillTensorFromYuvInternal(
        yBytes = yBytes,
        uBytes = uBytes,
        vBytes = vBytes,
        uvInterleaved = null,
        uvSwapVU = false,
        srcW = srcW,
        srcH = srcH,
        rotationDegrees = rotationDegrees,
        mirrorHorizontal = mirrorHorizontal,
        outTensor = outTensor,
        outGuideLuma = outGuideLuma,
        zeroToOne = zeroToOne,
        dstSize = dstSize
    )

    fun fillTensorFromSemiPlanarYuv(
        yBytes: ByteArray,
        uvBytes: ByteArray,
        isNv21: Boolean,
        srcW: Int,
        srcH: Int,
        rotationDegrees: Int,
        mirrorHorizontal: Boolean,
        outTensor: FloatArray,
        outGuideLuma: FloatArray,
        zeroToOne: Boolean,
        dstSize: Int = MODEL_INPUT_SIZE
    ): LetterboxSpec = fillTensorFromYuvInternal(
        yBytes = yBytes,
        uBytes = null,
        vBytes = null,
        uvInterleaved = uvBytes,
        uvSwapVU = isNv21,
        srcW = srcW,
        srcH = srcH,
        rotationDegrees = rotationDegrees,
        mirrorHorizontal = mirrorHorizontal,
        outTensor = outTensor,
        outGuideLuma = outGuideLuma,
        zeroToOne = zeroToOne,
        dstSize = dstSize
    )

    private fun fillTensorFromYuvInternal(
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
        outGuideLuma: FloatArray,
        zeroToOne: Boolean,
        dstSize: Int
    ): LetterboxSpec {
        val rot = ((rotationDegrees % 360) + 360) % 360
        val uprightW = if (rot == 90 || rot == 270) srcH else srcW
        val uprightH = if (rot == 90 || rot == 270) srcW else srcH
        val spec = computeLetterbox(uprightW, uprightH, dstSize)

        java.util.Arrays.fill(outTensor, 0f)
        java.util.Arrays.fill(outGuideLuma, 0f)

        val maxSx = (srcW - 1).coerceAtLeast(0)
        val maxSy = (srcH - 1).coerceAtLeast(0)
        val halfW = (srcW / 2).coerceAtLeast(1)
        val halfH = (srcH / 2).coerceAtLeast(1)
        val invScaledW = if (spec.scaledWidth > 1) maxOf(0, uprightW - 1).toFloat() / (spec.scaledWidth - 1) else 0f
        val invScaledH = if (spec.scaledHeight > 1) maxOf(0, uprightH - 1).toFloat() / (spec.scaledHeight - 1) else 0f
        val uprightMaxX = (uprightW - 1).coerceAtLeast(0).toFloat()

        for (dy in 0 until spec.scaledHeight) {
            val uy = dy * invScaledH
            val outRow = (dy + spec.padY) * dstSize
            for (dx in 0 until spec.scaledWidth) {
                var ux = dx * invScaledW
                if (mirrorHorizontal) ux = uprightMaxX - ux

                // Map upright coordinate (ux, uy) back to continuous raw sensor coordinate (fsx, fsy)
                val fsx: Float
                val fsy: Float
                when (rot) {
                    90 -> {
                        fsx = uy
                        fsy = maxSy - ux
                    }
                    180 -> {
                        fsx = maxSx - ux
                        fsy = maxSy - uy
                    }
                    270 -> {
                        fsx = maxSx - uy
                        fsy = ux
                    }
                    else -> {
                        fsx = ux
                        fsy = uy
                    }
                }

                val sx = fsx.coerceIn(0f, maxSx.toFloat())
                val sy = fsy.coerceIn(0f, maxSy.toFloat())
                val x0 = sx.toInt()
                val y0 = sy.toInt()
                val x1 = (x0 + 1).coerceAtMost(maxSx)
                val y1 = (y0 + 1).coerceAtMost(maxSy)
                val fx = sx - x0
                val fy = sy - y0

                // Bilinear luminance sampling preserves fine hair & shoulder edges without shimmering.
                val row0 = y0 * srcW
                val row1 = y1 * srcW
                val y00 = yBytes[row0 + x0].toInt() and 0xFF
                val y10 = yBytes[row0 + x1].toInt() and 0xFF
                val y01 = yBytes[row1 + x0].toInt() and 0xFF
                val y11 = yBytes[row1 + x1].toInt() and 0xFF
                val yTop = y00 + (y10 - y00) * fx
                val yBot = y01 + (y11 - y01) * fx
                val yVal = (yTop + (yBot - yTop) * fy) / 255f

                val cx = ((sx.roundToInt()) shr 1).coerceIn(0, halfW - 1)
                val cy = ((sy.roundToInt()) shr 1).coerceIn(0, halfH - 1)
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

                // Full-range BT.709 YUV -> sRGB (matches CustomVideoPipeline primary color matrix)
                val r = (yVal + 1.5748f * vVal).coerceIn(0f, 1f)
                val g = (yVal - 0.187324f * uVal - 0.468124f * vVal).coerceIn(0f, 1f)
                val b = (yVal + 1.8556f * uVal).coerceIn(0f, 1f)

                val idx = outRow + dx + spec.padX
                val tBase = idx * 3
                if (zeroToOne) {
                    outTensor[tBase] = r
                    outTensor[tBase + 1] = g
                    outTensor[tBase + 2] = b
                } else {
                    outTensor[tBase] = r * 2f - 1f
                    outTensor[tBase + 1] = g * 2f - 1f
                    outTensor[tBase + 2] = b * 2f - 1f
                }
                outGuideLuma[idx] = yVal
            }
        }
        return spec
    }

    /**
     * Final resolution-aware Layer 1 over Layer 2 alpha compositing:
     * - [sharpSrcArgb]: Original full-resolution camera image (Layer 1 source, zero cropping/downscale!).
     * - [blurNearArgb], [blurFarArgb]: Halo-free foreground-excluded background layers (Layer 2).
     * - [alphaMask], [depthField]: Edge-refined subject alpha & depth map (256x256, bilinearly upsampled).
     * - [spec]: Exact letterbox mapping preserving subject proportions.
     */
    fun compositeTwoLayerPortrait(
        sharpSrcArgb: IntArray,
        outArgb: IntArray,
        srcW: Int,
        srcH: Int,
        blurNearArgb: IntArray,
        blurFarArgb: IntArray,
        blurW: Int,
        blurH: Int,
        alphaMask: FloatArray,
        depthField: FloatArray,
        spec: LetterboxSpec,
        strength: Float
    ) {
        val clampedStrength = strength.coerceIn(0f, 1f)
        val invSrcW = if (srcW > 1) 1f / (srcW - 1) else 0f
        val invSrcH = if (srcH > 1) 1f / (srcH - 1) else 0f
        val scaleBlurX = (blurW - 1).coerceAtLeast(0).toFloat()
        val scaleBlurY = (blurH - 1).coerceAtLeast(0).toFloat()

        for (y in 0 until srcH) {
            val v = y * invSrcH
            val my = spec.imageUvToMaskY(v)
            val by = (v * scaleBlurY).roundToInt().coerceIn(0, blurH - 1)
            val srcRow = y * srcW
            val blurRow = by * blurW
            for (x in 0 until srcW) {
                val idx = srcRow + x
                val u = x * invSrcW
                val mx = spec.imageUvToMaskX(u)

                val fgAlpha = sampleBilinear(alphaMask, spec.dstSize, spec.dstSize, mx, my).coerceIn(0f, 1f)
                if (fgAlpha >= 0.985f) {
                    outArgb[idx] = sharpSrcArgb[idx]
                    continue
                }

                val bgDepth = sampleBilinear(depthField, spec.dstSize, spec.dstSize, mx, my).coerceIn(0f, 1f)
                val bx = (u * scaleBlurX).roundToInt().coerceIn(0, blurW - 1)
                val bIdx = blurRow + bx

                // Blend between near-plane soft bokeh and far-plane creamy bokeh by estimated depth
                val nearC = blurNearArgb[bIdx]
                val farC = blurFarArgb[bIdx]
                val depthMix = ((bgDepth - 0.30f) / 0.58f).coerceIn(0f, 1f)
                val bgR = ((nearC shr 16) and 0xFF) * (1f - depthMix) + ((farC shr 16) and 0xFF) * depthMix
                val bgG = ((nearC shr 8) and 0xFF) * (1f - depthMix) + ((farC shr 8) and 0xFF) * depthMix
                val bgB = (nearC and 0xFF) * (1f - depthMix) + (farC and 0xFF) * depthMix

                // Apply strength-weighted alpha composite: sharp Layer 1 over depth-blurred Layer 2
                val bgBlend = ((1f - fgAlpha) * clampedStrength).coerceIn(0f, 1f)
                val fgBlend = 1f - bgBlend

                val sc = sharpSrcArgb[idx]
                val sr = (sc shr 16) and 0xFF
                val sg = (sc shr 8) and 0xFF
                val sb = sc and 0xFF

                val nr = (sr * fgBlend + bgR * bgBlend).roundToInt().coerceIn(0, 255)
                val ng = (sg * fgBlend + bgG * bgBlend).roundToInt().coerceIn(0, 255)
                val nb = (sb * fgBlend + bgB * bgBlend).roundToInt().coerceIn(0, 255)
                outArgb[idx] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
            }
        }
    }

    /**
     * Hair-aware & edge-aware alpha matte refinement:
     * Suppresses low-opacity mist leakage in solid background regions, locks confident interior
     * foreground cores (preventing clothing/face blur holes), and preserves fine high-frequency
     * strands (hair, ears, glasses, fingers) using local luminance gradient contrast.
     */
    fun refineHairAndEdgeMatte(
        guideLuma: FloatArray,
        alpha: FloatArray,
        outAlpha: FloatArray,
        width: Int,
        height: Int,
        hairWeight: FloatArray? = null
    ) {
        val n = width * height
        if (n <= 0 || guideLuma.size < n || alpha.size < n || outAlpha.size < n) return
        for (y in 0 until height) {
            val row = y * width
            val ym = (y - 1).coerceAtLeast(0) * width
            val yp = (y + 1).coerceAtMost(height - 1) * width
            for (x in 0 until width) {
                val idx = row + x
                val a = alpha[idx].coerceIn(0f, 1f)
                val hw = hairWeight?.getOrNull(idx)?.coerceIn(0f, 1f) ?: 0f

                // Confident solid interior and clean distant background pass through untouched.
                if (a >= 0.96f && hw < 0.15f) {
                    outAlpha[idx] = 1f
                    continue
                }
                if (a <= 0.03f && hw < 0.08f) {
                    outAlpha[idx] = 0f
                    continue
                }

                val xm = (x - 1).coerceAtLeast(0)
                val xp = (x + 1).coerceAtMost(width - 1)
                val gx = abs(guideLuma[row + xp] - guideLuma[row + xm])
                val gy = abs(guideLuma[yp + x] - guideLuma[ym + x])
                val edgeEnergy = (gx + gy).coerceIn(0f, 1f)

                // In wispy transition regions (hair/ears/neck/shoulders), keep soft alpha proportional
                // to true luminance edge detail so strands stay crisp without harsh binary cutouts.
                val isTransition = a in 0.05f..0.95f
                if (isTransition && (hw > 0.10f || edgeEnergy > 0.055f)) {
                    val gentleContrast = softConfidenceCurve(a, lo = 0.05f, hi = 0.93f)
                    val strandPreserve = (0.48f * a + 0.52f * gentleContrast).coerceIn(0f, 1f)
                    outAlpha[idx] = strandPreserve
                } else {
                    outAlpha[idx] = softConfidenceCurve(a, lo = 0.08f, hi = 0.90f)
                }
            }
        }
    }

    /**
     * Suppresses background colour spill / bright-edge halos on semi-transparent foreground
     * boundary pixels (`0.08 < alpha < 0.92`). Estimates the uncontaminated foreground RGB
     * from nearby high-alpha subject pixels and blends smoothly only along the transition band.
     */
    fun decontaminateForegroundColor(
        srcArgb: IntArray,
        subjectAlpha: FloatArray,
        w: Int,
        h: Int,
        searchRadius: Int = 2
    ): IntArray {
        val n = w * h
        val out = srcArgb.copyOf()
        val rLim = searchRadius.coerceIn(1, 4)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val idx = row + x
                val a = subjectAlpha[idx].coerceIn(0f, 1f)
                if (a <= 0.08f || a >= 0.92f) continue

                var sumR = 0f
                var sumG = 0f
                var sumB = 0f
                var sumW = 0f
                for (dy in -rLim..rLim) {
                    val ny = (y + dy).coerceIn(0, h - 1)
                    val nRow = ny * w
                    for (dx in -rLim..rLim) {
                        val nx = (x + dx).coerceIn(0, w - 1)
                        val nIdx = nRow + nx
                        val na = subjectAlpha[nIdx]
                        if (na < 0.82f) continue
                        val weight = na * na
                        val c = srcArgb[nIdx]
                        sumR += ((c shr 16) and 0xFF) * weight
                        sumG += ((c shr 8) and 0xFF) * weight
                        sumB += (c and 0xFF) * weight
                        sumW += weight
                    }
                }
                if (sumW <= 1e-4f) continue

                val fgR = sumR / sumW
                val fgG = sumG / sumW
                val fgB = sumB / sumW
                val c = srcArgb[idx]
                val sr = ((c shr 16) and 0xFF).toFloat()
                val sg = ((c shr 8) and 0xFF).toFloat()
                val sb = (c and 0xFF).toFloat()

                // Blend gently toward the uncontaminated subject edge colour strongest at alpha ~ 0.5
                val band = (4f * a * (1f - a)).coerceIn(0f, 1f)
                val mix = (band * 0.62f).coerceIn(0f, 0.62f)
                val nr = (sr + (fgR - sr) * mix).roundToInt().coerceIn(0, 255)
                val ng = (sg + (fgG - sg) * mix).roundToInt().coerceIn(0, 255)
                val nb = (sb + (fgB - sb) * mix).roundToInt().coerceIn(0, 255)
                out[idx] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
            }
        }
        return out
    }

    /**
     * Optical foreground-excluded background bokeh with natural specular highlight energy boost.
     *
     * Bright background point highlights receive gently elevated energy weights (bounded so they
     * never clip or wash out) to produce creamy circular bokeh discs instead of flat dull smudges,
     * while foreground pixels remain excluded (`(1 - alpha)^2`) to completely prevent halos.
     */
    fun premultipliedOpticalBokeh(
        srcArgb: IntArray,
        subjectAlpha: FloatArray,
        w: Int,
        h: Int,
        radius: Int,
        bokehStyle: PortraitBokehStyle
    ): IntArray {
        val n = w * h
        val wr = FloatArray(n)
        val wg = FloatArray(n)
        val wb = FloatArray(n)
        val ww = FloatArray(n)

        val highlightGain = if (bokehStyle == PortraitBokehStyle.CREAMY) 1.35f else 0.45f
        val rad = when (bokehStyle) {
            PortraitBokehStyle.NATURAL -> radius.coerceIn(2, 18)
            PortraitBokehStyle.CREAMY -> (radius * 1.28f).roundToInt().coerceIn(3, 22)
        }

        for (i in 0 until n) {
            val c = srcArgb[i]
            val r = ((c shr 16) and 0xFF).toFloat()
            val g = ((c shr 8) and 0xFF).toFloat()
            val b = (c and 0xFF).toFloat()
            val bg = (1f - subjectAlpha[i]).coerceIn(0f, 1f)
            val lumaNorm = (0.2126f * r + 0.7152f * g + 0.0722f * b) / 255f
            val specT = ((lumaNorm - 0.72f) / 0.28f).coerceIn(0f, 1f)
            val specBoost = 1f + specT * specT * highlightGain
            val weight = (bg * bg + 0.002f) * specBoost
            wr[i] = r * weight
            wg[i] = g * weight
            wb[i] = b * weight
            ww[i] = weight
        }

        val scratch = FloatArray(n)
        val tmpR = FloatArray(n)
        val tmpG = FloatArray(n)
        val tmpB = FloatArray(n)
        val tmpW = FloatArray(n)

        // Three-pass box blur closely approximates a smooth optical disc / Gaussian falloff
        repeat(3) {
            boxFilterFloat(wr, tmpR, scratch, w, h, rad)
            boxFilterFloat(wg, tmpG, scratch, w, h, rad)
            boxFilterFloat(wb, tmpB, scratch, w, h, rad)
            boxFilterFloat(ww, tmpW, scratch, w, h, rad)
            System.arraycopy(tmpR, 0, wr, 0, n)
            System.arraycopy(tmpG, 0, wg, 0, n)
            System.arraycopy(tmpB, 0, wb, 0, n)
            System.arraycopy(tmpW, 0, ww, 0, n)
        }

        val out = IntArray(n)
        for (i in 0 until n) {
            val invW = 1f / ww[i].coerceAtLeast(1e-5f)
            val r = (wr[i] * invW).roundToInt().coerceIn(0, 255)
            val g = (wg[i] * invW).roundToInt().coerceIn(0, 255)
            val b = (wb[i] * invW).roundToInt().coerceIn(0, 255)
            out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return out
    }

    /**
     * Enhanced resolution-aware two-layer portrait composite supporting [PortraitBokehStyle]
     * and foreground colour spill / halo suppression around transition edges.
     */
    fun compositeTwoLayerPortraitStyled(
        sharpSrcArgb: IntArray,
        outArgb: IntArray,
        srcW: Int,
        srcH: Int,
        blurNearArgb: IntArray,
        blurFarArgb: IntArray,
        blurW: Int,
        blurH: Int,
        alphaMask: FloatArray,
        depthField: FloatArray,
        spec: LetterboxSpec,
        strength: Float,
        bokehStyle: PortraitBokehStyle
    ) {
        val clampedStrength = strength.coerceIn(0f, 1f)
        val styleBlendCurve = if (bokehStyle == PortraitBokehStyle.CREAMY) 0.22f else 0.34f
        val styleMaxBg = if (bokehStyle == PortraitBokehStyle.CREAMY) 1.0f else 0.90f
        val invSrcW = if (srcW > 1) 1f / (srcW - 1) else 0f
        val invSrcH = if (srcH > 1) 1f / (srcH - 1) else 0f
        val scaleBlurX = (blurW - 1).coerceAtLeast(0).toFloat()
        val scaleBlurY = (blurH - 1).coerceAtLeast(0).toFloat()

        for (y in 0 until srcH) {
            val v = y * invSrcH
            val my = spec.imageUvToMaskY(v)
            val by = (v * scaleBlurY).roundToInt().coerceIn(0, blurH - 1)
            val srcRow = y * srcW
            val blurRow = by * blurW
            for (x in 0 until srcW) {
                val idx = srcRow + x
                val u = x * invSrcW
                val mx = spec.imageUvToMaskX(u)

                val fgAlpha = sampleBilinear(alphaMask, spec.dstSize, spec.dstSize, mx, my).coerceIn(0f, 1f)
                if (fgAlpha >= 0.985f) {
                    outArgb[idx] = sharpSrcArgb[idx]
                    continue
                }

                val bgDepth = sampleBilinear(depthField, spec.dstSize, spec.dstSize, mx, my).coerceIn(0f, 1f)
                val bx = (u * scaleBlurX).roundToInt().coerceIn(0, blurW - 1)
                val bIdx = blurRow + bx

                val nearC = blurNearArgb[bIdx]
                val farC = blurFarArgb[bIdx]
                val depthMix = ((bgDepth - styleBlendCurve) / 0.56f).coerceIn(0f, 1f)
                val bgR = ((nearC shr 16) and 0xFF) * (1f - depthMix) + ((farC shr 16) and 0xFF) * depthMix
                val bgG = ((nearC shr 8) and 0xFF) * (1f - depthMix) + ((farC shr 8) and 0xFF) * depthMix
                val bgB = (nearC and 0xFF) * (1f - depthMix) + (farC and 0xFF) * depthMix

                // Smooth edge ramp avoids bright halos around wispy hair while maintaining sharp cores
                val bgAlpha = (1f - fgAlpha).coerceIn(0f, 1f)
                val bgBlend = (bgAlpha * clampedStrength * styleMaxBg).coerceIn(0f, 1f)
                val fgBlend = 1f - bgBlend

                val sc = sharpSrcArgb[idx]
                val sr = (sc shr 16) and 0xFF
                val sg = (sc shr 8) and 0xFF
                val sb = sc and 0xFF

                val nr = (sr * fgBlend + bgR * bgBlend).roundToInt().coerceIn(0, 255)
                val ng = (sg * fgBlend + bgG * bgBlend).roundToInt().coerceIn(0, 255)
                val nb = (sb * fgBlend + bgB * bgBlend).roundToInt().coerceIn(0, 255)
                outArgb[idx] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
            }
        }
    }
}

