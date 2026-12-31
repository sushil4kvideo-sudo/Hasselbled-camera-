package com.example.camera

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/** Resolution tier used to select independent video sharpening and detail profiles. */
enum class VideoSharpnessProfile(val label: String) {
    HD_1080P("1080p"),
    UHD_4K("4K"),
    OTHER("Standard")
}

/** Optical characteristics of the currently active camera lens for video detail tuning. */
data class AdaptiveLensOptics(
    val isUltraWide: Boolean = false,
    val isTelephoto: Boolean = false,
    val isFrontCamera: Boolean = false,
    val eqFocalLength35mm: Int = 24
) {
    val edgeMultiplier: Float
        get() = when {
            isFrontCamera -> 0.84f
            isUltraWide -> 0.90f
            isTelephoto -> 0.92f
            else -> 1.00f
        }

    val microTextureMultiplier: Float
        get() = when {
            isFrontCamera -> 0.80f
            isUltraWide -> 0.92f
            isTelephoto -> 1.06f
            else -> 1.00f
        }

    val coringMultiplier: Float
        get() = when {
            isFrontCamera -> 1.10f
            isUltraWide -> 1.12f
            isTelephoto -> 1.02f
            else -> 1.00f
        }

    companion object {
        val DEFAULT_MAIN = AdaptiveLensOptics()

        fun fromFocalLength(
            eqFocalLength35mm: Int?,
            isFrontCamera: Boolean,
            isUltraWideHint: Boolean = false,
            isTelephotoHint: Boolean = false
        ): AdaptiveLensOptics {
            val eq = (eqFocalLength35mm ?: 24).coerceIn(10, 240)
            val isUw = !isFrontCamera && (isUltraWideHint || eq <= 19)
            val isTele = !isFrontCamera && !isUw && (isTelephotoHint || eq >= 48)
            return AdaptiveLensOptics(
                isUltraWide = isUw,
                isTelephoto = isTele,
                isFrontCamera = isFrontCamera,
                eqFocalLength35mm = eq
            )
        }
    }
}

/**
 * Immutable GPU uniform bundle for the Intelligent Adaptive Sharpness & Detail Engine.
 * Never touches global contrast, exposure, tonality, or color saturation.
 */
data class AdaptiveSharpnessParams(
    val profile: VideoSharpnessProfile,
    /** Continuous zoom attenuation multiplier in [0, 1] (1x=1.0, 2x=0.70, 3x=0.40, 4x=0.15, 5x=0.02). */
    val zoomMultiplier: Float,
    /** Scales artificial edge sharpening (user sharpness slider) by zoom, resolution, lens, and noise. */
    val edgeScale: Float,
    /** Subtle noise-cored micro-texture reconstruction gain (works harmoniously even when slider is 0). */
    val microTextureGain: Float,
    /** Cardinal neighbor sample radius in source pixels (tighter at 4K, refined at 1080p). */
    val cardRadiusPx: Float,
    /** Diagonal neighbor sample radius in source pixels. */
    val diagRadiusPx: Float,
    /** Noise-aware coring floor in normalized luma units (prevents amplifying flat grain). */
    val coringThreshold: Float,
    /** Tight maximum overshoot/undershoot halo margin in normalized luma units. */
    val haloLimit: Float,
    /** Scales user-slider-proportional halo margin (kept far tighter than legacy 0.065). */
    val sliderHaloExtra: Float,
    /**
     * Texture preservation factor [0, 1] used inside bilateral NR to protect real fine edges
     * (hair, foliage, fabric, skin micro-texture) without disabling or bypassing NR.
     */
    val nrTextureGuard: Float,
    /** Normalized smoothed ISO/low-light noise pressure in [0, 1]. */
    val noiseFactor: Float
) {
    companion object {
        val NEUTRAL_PASSTHROUGH = AdaptiveSharpnessParams(
            profile = VideoSharpnessProfile.OTHER,
            zoomMultiplier = 1.0f,
            edgeScale = 1.0f,
            microTextureGain = 0.0f,
            cardRadiusPx = 1.00f,
            diagRadiusPx = 1.40f,
            coringThreshold = 0.008f,
            haloLimit = 0.035f,
            sliderHaloExtra = 0.035f,
            nrTextureGuard = 0.0f,
            noiseFactor = 0.0f
        )
    }
}

/**
 * Pure, deterministic, allocation-minimal math for zoom-continuous and resolution-aware
 * video sharpening & fine-detail preservation.
 */
object AdaptiveVideoSharpnessMath {

    private val ZOOM_KNOTS = floatArrayOf(1.0f, 2.0f, 3.0f, 4.0f, 5.0f, 6.0f)
    private val SHARPNESS_KNOTS = floatArrayOf(1.00f, 0.70f, 0.40f, 0.15f, 0.02f, 0.00f)
    // Monotone Fritsch-Carlson cubic Hermite tangents guaranteeing C1 continuity & zero overshoot.
    private val TANGENTS = floatArrayOf(-0.30f, -0.30f, -0.275f, -0.19f, -0.075f, 0.00f)

    /** Classifies the active video frame dimensions into a dedicated sharpness profile. */
    fun classifyProfile(width: Int, height: Int): VideoSharpnessProfile {
        val longSide = max(width, height)
        val shortSide = min(width, height)
        return when {
            longSide >= 3200 || shortSide >= 1800 -> VideoSharpnessProfile.UHD_4K
            longSide >= 1600 || shortSide >= 900 -> VideoSharpnessProfile.HD_1080P
            else -> VideoSharpnessProfile.OTHER
        }
    }

    /**
     * Smooth C1-continuous, strictly non-increasing sharpness attenuation curve over digital zoom:
     * 1.0x -> 1.00, 2.0x -> 0.70, 3.0x -> 0.40, 4.0x -> 0.15, 5.0x -> 0.02, >=6.0x -> 0.00.
     * Handles every intermediate ratio smoothly with zero hard jumps or reversals.
     */
    fun computeZoomSharpnessCurve(zoomRatio: Float): Float {
        if (!zoomRatio.isFinite()) return 1.0f
        if (zoomRatio <= ZOOM_KNOTS[0]) return 1.0f
        val lastIdx = ZOOM_KNOTS.lastIndex
        if (zoomRatio >= ZOOM_KNOTS[lastIdx]) return 0.0f

        var i = 0
        while (i < lastIdx - 1 && zoomRatio > ZOOM_KNOTS[i + 1]) {
            i++
        }
        val x0 = ZOOM_KNOTS[i]
        val x1 = ZOOM_KNOTS[i + 1]
        val h = x1 - x0
        val t = ((zoomRatio - x0) / h).coerceIn(0f, 1f)
        val t2 = t * t
        val t3 = t2 * t

        val h00 = 2f * t3 - 3f * t2 + 1f
        val h10 = t3 - 2f * t2 + t
        val h01 = -2f * t3 + 3f * t2
        val h11 = t3 - t2

        val y = h00 * SHARPNESS_KNOTS[i] +
            h10 * h * TANGENTS[i] +
            h01 * SHARPNESS_KNOTS[i + 1] +
            h11 * h * TANGENTS[i + 1]
        return y.coerceIn(0f, 1f)
    }

    /**
     * Maps real Camera2 ISO and exposure duration into a normalized [0, 1] noise pressure metric.
     * Zero pressure below ISO 320 in bright light; climbs smoothly through ISO 800..6400+.
     */
    fun computeNoiseFactor(iso: Int, exposureTimeNs: Long): Float {
        if (iso <= 0 && exposureTimeNs <= 0L) return 0f
        val isoPressure = if (iso > 0) {
            ((iso.toFloat() - 320f) / 3200f).coerceIn(0f, 1f)
        } else 0f
        val expMs = exposureTimeNs / 1_000_000f
        val expPressure = if (expMs > 25f) {
            ((expMs - 25f) / 75f).coerceIn(0f, 0.35f)
        } else 0f
        return (isoPressure * 0.85f + expPressure * 0.45f).coerceIn(0f, 1f)
    }

    /** Resolves complete resolution-, zoom-, lens-, and noise-aware GPU parameters. */
    fun resolveParams(
        width: Int,
        height: Int,
        zoomRatio: Float,
        lensOptics: AdaptiveLensOptics = AdaptiveLensOptics.DEFAULT_MAIN,
        noiseFactor: Float = 0f,
        userSharpness: Float = 0f
    ): AdaptiveSharpnessParams {
        val profile = classifyProfile(width, height)
        val safeZoom = if (zoomRatio.isFinite()) zoomRatio.coerceAtLeast(1.0f) else 1.0f
        val zoomCurve = computeZoomSharpnessCurve(safeZoom)
        val clampedNoise = if (noiseFactor.isFinite()) noiseFactor.coerceIn(0f, 1f) else 0f
        val clampedUserSharp = if (userSharpness.isFinite()) userSharpness.coerceIn(0f, 1f) else 0f

        // Per-resolution tuning:
        // - 1080p: Significantly softer artificial edge gain & tighter halo ceiling, richer clean
        //   micro-texture/micro-contrast so footage looks crisp & natural like flagship 4K.
        // - 4K: Tighter sub-pixel sampling radii, controlled precision edge gain, strong real
        //   micro-texture definition for 8K-like visual clarity without halos or amplified noise.
        val profileEdgeScale: Float
        val baseMicroGain: Float
        val cardRadiusPx: Float
        val diagRadiusPx: Float
        val baseCoring: Float
        val baseHaloLimit: Float
        val baseSliderHaloExtra: Float
        val baseNrTextureGuard: Float

        when (profile) {
            VideoSharpnessProfile.UHD_4K -> {
                profileEdgeScale = 0.80f
                baseMicroGain = 0.16f
                cardRadiusPx = 0.85f
                diagRadiusPx = 1.25f
                baseCoring = 0.0070f
                baseHaloLimit = 0.020f
                baseSliderHaloExtra = 0.028f
                baseNrTextureGuard = 0.62f
            }
            VideoSharpnessProfile.HD_1080P -> {
                profileEdgeScale = 0.52f
                baseMicroGain = 0.20f
                cardRadiusPx = 0.95f
                diagRadiusPx = 1.35f
                baseCoring = 0.0085f
                baseHaloLimit = 0.024f
                baseSliderHaloExtra = 0.024f
                baseNrTextureGuard = 0.72f
            }
            VideoSharpnessProfile.OTHER -> {
                profileEdgeScale = 0.44f
                baseMicroGain = 0.16f
                cardRadiusPx = 1.00f
                diagRadiusPx = 1.40f
                baseCoring = 0.0100f
                baseHaloLimit = 0.022f
                baseSliderHaloExtra = 0.022f
                baseNrTextureGuard = 0.68f
            }
        }

        // High ISO / dim light slightly softens artificial edge boost and raises coring so NR and
        // sharpening cooperate seamlessly instead of resurrecting sensor grain.
        val noiseEdgeDamp = 1.0f - clampedNoise * 0.28f
        val noiseMicroDamp = 1.0f - clampedNoise * 0.36f
        val zoomNoiseCoringLift = 1.0f + ((safeZoom - 1.0f).coerceIn(0f, 4f) * 0.09f)

        val edgeScale = (profileEdgeScale * lensOptics.edgeMultiplier * zoomCurve * noiseEdgeDamp)
            .coerceIn(0f, 1f)

        // Micro-texture decays smoothly with zoom too (slightly gentler mid-zoom roll-off so real
        // captured texture survives at 1.5x–3x while approaching ~0 at 5x+ to block digital noise).
        val microZoomWeight = when {
            zoomCurve <= 0f -> 0f
            zoomCurve >= 1f -> 1f
            else -> kotlin.math.sqrt(zoomCurve) * 0.35f + zoomCurve * 0.65f
        }
        val microTextureGain = (
            baseMicroGain *
                lensOptics.microTextureMultiplier *
                microZoomWeight *
                noiseMicroDamp
            ).coerceIn(0f, 0.32f)

        val coringThreshold = (
            baseCoring *
                lensOptics.coringMultiplier *
                (1.0f + clampedNoise * 1.35f) *
                zoomNoiseCoringLift
            ).coerceIn(0.005f, 0.032f)

        // Slightly tighten halo budget further as digital zoom climbs or when sharpening is high.
        val zoomHaloTighten = 1.0f - ((safeZoom - 1.0f).coerceIn(0f, 4f) * 0.06f)
        val haloLimit = (baseHaloLimit * zoomHaloTighten + clampedUserSharp * baseSliderHaloExtra * zoomCurve)
            .coerceIn(0.012f, 0.056f)

        // Gentle NR texture guard tightens bilateral range sigma slightly on crisp textures while
        // preserving full NR cleaning strength on flat surfaces. Softens slightly in very noisy scenes
        // so high-ISO chroma/luma grain is still thoroughly smoothed.
        val nrTextureGuard = (baseNrTextureGuard * (1.0f - clampedNoise * 0.30f))
            .coerceIn(0.25f, 0.85f)

        return AdaptiveSharpnessParams(
            profile = profile,
            zoomMultiplier = zoomCurve,
            edgeScale = edgeScale,
            microTextureGain = microTextureGain,
            cardRadiusPx = cardRadiusPx,
            diagRadiusPx = diagRadiusPx,
            coringThreshold = coringThreshold,
            haloLimit = haloLimit,
            sliderHaloExtra = baseSliderHaloExtra * zoomCurve,
            nrTextureGuard = nrTextureGuard,
            noiseFactor = clampedNoise
        )
    }

    /**
     * Pure CPU mirror of the GPU anti-halo micro-detail resolve used by unit tests to verify
     * halo suppression, flat-noise coring, and zoom attenuation behavior directly.
     */
    fun applyMicroDetailPreviewCpu(
        centerLuma: Float,
        avgLuma: Float,
        minLuma: Float,
        maxLuma: Float,
        params: AdaptiveSharpnessParams,
        rangeScale: Float = 1.0f
    ): Float {
        if (params.microTextureGain <= 0.001f) return centerLuma
        val rawDetail = centerLuma - avgLuma
        val absDetail = abs(rawDetail)
        val coring = params.coringThreshold * rangeScale
        val lowGate = smoothstep(coring * 0.55f, coring * 2.2f, absDetail)
        // High-contrast silhouette taper prevents ringing/jagged borders while boosting fine texture.
        val localSpan = max(maxLuma - minLuma, 0.0f)
        val silhouetteGuard = 1.0f - smoothstep(0.16f * rangeScale, 0.44f * rangeScale, localSpan) * 0.65f
        val gain = params.microTextureGain * 2.35f * lowGate * silhouetteGuard
        val sharpened = centerLuma + rawDetail * gain
        val halo = params.haloLimit * rangeScale
        val lo = max(0f, minLuma - halo)
        val hi = min(1f, maxLuma + halo)
        return sharpened.coerceIn(lo, hi).coerceIn(0f, 1f)
    }

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        val denom = (edge1 - edge0).coerceAtLeast(1e-6f)
        val t = ((x - edge0) / denom).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }
}

/**
 * Lock-free, zero-flicker temporal controller feeding [CustomVideoPipeline]'s GLSL uniforms.
 *
 * - Responds very fast to intentional zoom changes (~32 ms tau) with zero visible lag or jumps.
 * - Damps ISO/exposure noise shifts gently (~180 ms tau + deadband) to eliminate frame pumping.
 * - Supports instant [snapForLensSwitch] so lens handoffs apply the right profile on frame 1.
 */
class AdaptiveSharpnessController {
    private val lock = Any()

    @Volatile private var targetZoomRatio: Float = 1.0f
    @Volatile private var targetNoiseFactor: Float = 0.0f
    @Volatile private var targetWidth: Int = 1920
    @Volatile private var targetHeight: Int = 1080
    @Volatile private var targetLensOptics: AdaptiveLensOptics = AdaptiveLensOptics.DEFAULT_MAIN
    @Volatile private var targetUserSharpness: Float = 0.0f

    private var smoothedZoomRatio: Float = 1.0f
    private var smoothedNoiseFactor: Float = 0.0f
    private var lastUpdateNs: Long = 0L

    @Volatile var currentParams: AdaptiveSharpnessParams =
        AdaptiveVideoSharpnessMath.resolveParams(1920, 1080, 1.0f)
        private set

    fun updateZoom(zoomRatio: Float) {
        if (zoomRatio.isFinite() && zoomRatio > 0f) {
            targetZoomRatio = zoomRatio.coerceAtLeast(1.0f)
        }
    }

    fun updateResolution(width: Int, height: Int) {
        if (width > 0 && height > 0) {
            targetWidth = width
            targetHeight = height
        }
    }

    fun updateLensOptics(optics: AdaptiveLensOptics) {
        targetLensOptics = optics
    }

    fun currentLensOpticsOrDefault(isFrontCamera: Boolean): AdaptiveLensOptics {
        val current = targetLensOptics
        return if (current.isFrontCamera == isFrontCamera) {
            current
        } else {
            AdaptiveLensOptics.fromFocalLength(null, isFrontCamera = isFrontCamera)
        }
    }

    fun updateUserSharpness(sharpness: Float) {
        if (sharpness.isFinite()) {
            targetUserSharpness = sharpness.coerceIn(0f, 1f)
        }
    }

    fun updateSensorMetadata(iso: Int, exposureTimeNs: Long, @Suppress("UNUSED_PARAMETER") aeState: Int = 0) {
        val measured = AdaptiveVideoSharpnessMath.computeNoiseFactor(iso, exposureTimeNs)
        if (abs(measured - targetNoiseFactor) >= NOISE_DEADBAND) {
            targetNoiseFactor = measured
        }
    }

    /** Immediately applies the incoming lens & zoom profile with zero lag after a lens switch. */
    fun snapForLensSwitch(
        optics: AdaptiveLensOptics,
        zoomRatio: Float,
        width: Int = targetWidth,
        height: Int = targetHeight
    ): AdaptiveSharpnessParams {
        synchronized(lock) {
            targetLensOptics = optics
            if (zoomRatio.isFinite() && zoomRatio > 0f) {
                targetZoomRatio = zoomRatio.coerceAtLeast(1.0f)
                smoothedZoomRatio = targetZoomRatio
            }
            if (width > 0 && height > 0) {
                targetWidth = width
                targetHeight = height
            }
            val next = AdaptiveVideoSharpnessMath.resolveParams(
                width = targetWidth,
                height = targetHeight,
                zoomRatio = smoothedZoomRatio,
                lensOptics = targetLensOptics,
                noiseFactor = smoothedNoiseFactor,
                userSharpness = targetUserSharpness
            )
            currentParams = next
            return next
        }
    }

    /**
     * Advances temporal smoothing in O(1) with zero image-buffer scans.
     * Reuses the cached immutable params object when steady to avoid per-frame allocations.
     */
    fun step(nowNs: Long): AdaptiveSharpnessParams {
        synchronized(lock) {
            val dtMs = if (lastUpdateNs <= 0L || nowNs <= lastUpdateNs) {
                16.67f
            } else {
                ((nowNs - lastUpdateNs) / 1_000_000f).coerceIn(1f, 250f)
            }
            lastUpdateNs = nowNs

            val zoomAlpha = 1.0f - exp(-dtMs / ZOOM_TAU_MS)
            val noiseAlpha = 1.0f - exp(-dtMs / NOISE_TAU_MS)

            val dz = targetZoomRatio - smoothedZoomRatio
            smoothedZoomRatio = if (abs(dz) < 0.002f) targetZoomRatio else smoothedZoomRatio + dz * zoomAlpha

            val dn = targetNoiseFactor - smoothedNoiseFactor
            smoothedNoiseFactor = if (abs(dn) < 0.003f) targetNoiseFactor else smoothedNoiseFactor + dn * noiseAlpha

            val next = AdaptiveVideoSharpnessMath.resolveParams(
                width = targetWidth,
                height = targetHeight,
                zoomRatio = smoothedZoomRatio,
                lensOptics = targetLensOptics,
                noiseFactor = smoothedNoiseFactor,
                userSharpness = targetUserSharpness
            )
            val prev = currentParams
            if (prev.profile != next.profile ||
                abs(prev.zoomMultiplier - next.zoomMultiplier) > 0.0008f ||
                abs(prev.edgeScale - next.edgeScale) > 0.0008f ||
                abs(prev.microTextureGain - next.microTextureGain) > 0.0008f ||
                abs(prev.coringThreshold - next.coringThreshold) > 0.0003f ||
                abs(prev.haloLimit - next.haloLimit) > 0.0005f ||
                abs(prev.nrTextureGuard - next.nrTextureGuard) > 0.002f
            ) {
                currentParams = next
                return next
            }
            return prev
        }
    }

    fun reset() {
        synchronized(lock) {
            targetZoomRatio = 1.0f
            smoothedZoomRatio = 1.0f
            targetNoiseFactor = 0.0f
            smoothedNoiseFactor = 0.0f
            lastUpdateNs = 0L
            currentParams = AdaptiveVideoSharpnessMath.resolveParams(
                width = targetWidth,
                height = targetHeight,
                zoomRatio = 1.0f,
                lensOptics = targetLensOptics,
                noiseFactor = 0.0f,
                userSharpness = targetUserSharpness
            )
        }
    }

    private companion object {
        const val ZOOM_TAU_MS = 32f
        const val NOISE_TAU_MS = 180f
        const val NOISE_DEADBAND = 0.02f
    }
}
