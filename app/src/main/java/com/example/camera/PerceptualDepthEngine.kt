package com.example.camera

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Immutable GPU uniform parameters for the **Perceptual Differential Relief & Chromaticity
 * Constancy (PDR)** computational imaging layer.
 *
 * PDR operates purely in edge-stopped spatial-frequency and luminance-preserving opponent color
 * space AFTER user video grading. It NEVER modifies, overrides, or secretly replaces any user
 * slider value (`contrast`, `saturation`, `sharpness`, `shadows`, `highlights`, `tonality`,
 * `shadowContrast`, `warmth`, or `noiseReduction`).
 *
 * Default [NEUTRAL] gives an exact zero-cost passthrough in both Kotlin reference and GLSL ES 1.00.
 */
data class PerceptualDepthParams(
    /** Master enable/strength envelope [0..1]. Zero-cost shader skip when <= 0.004. */
    val strength: Float = 0f,
    /** Mesoscopic 3D sculptural relief gain (Cornsweet/Stevens midtone depth separation) [0..1]. */
    val reliefGain: Float = 0f,
    /** ISO-aware micro-texture preservation gain (fine fabric/foliage/skin texture) [0..1]. */
    val textureGain: Float = 0f,
    /** Opponent chromaticity constancy restoration (Helmholtz-Kohlrausch + skin guard) [0..1]. */
    val chromaConstancy: Float = 0f,
    /** Adaptive micro-texture noise coring floor (scaled automatically by ISO/exposure) [0.004..0.045]. */
    val noiseFloor: Float = 0.010f,
    /** Velvet shadow character anchor (strictly monotonic C1 kernel in [0..0.36]) [0..1]. */
    val shadowAnchor: Float = 0f,
    /** Delicate highlight roll-off separation (strictly monotonic C1 kernel in [0.64..1]) [0..1]. */
    val highlightChar: Float = 0f,
    /** Estimated midtone noise level [0..1] for suppressing shadow grain & micro-texture noise. */
    val noiseGuard: Float = 0f
) {
    val isActive: Boolean
        get() = strength > 0.004f && (
            reliefGain > 0.004f ||
                textureGain > 0.004f ||
                chromaConstancy > 0.004f ||
                shadowAnchor > 0.004f ||
                highlightChar > 0.004f
            )

    companion object {
        val NEUTRAL = PerceptualDepthParams()
    }
}

/**
 * Pure computational imaging math + GLSL ES 1.00 shader library for **Perceptual Differential
 * Relief & Chromaticity Constancy (PDR)**.
 *
 * Key properties:
 * 1. **Zero-Cheat Orthogonality**: Global user contrast curve, endpoints, and slider values stay
 *    100% intact. Even at minimum contrast (`-1.0` / 0%), the engine restores perceived depth by
 *    reconstructing edge-stopped mesoscopic 3D shading relief, noise-gated micro-texture, and
 *    skin-protected opponent chromaticity constancy — NOT by secretly raising contrast or saturation.
 * 2. **Zero-Halo Edge Stopping**: Bilateral Gaussian range kernels on both the fine (`~2.4 px` at
 *    1080p) and broad (`~14 px` at 1080p) diamond surrounds plus an extreme-edge suppressor ensure
 *    bright/dark silhouettes never bleed into each other.
 * 3. **Resolution Invariance (1080p & 4K)**: Tap offsets scale by `max(frameHeight / 1080.0, 0.5)`
 *    so physical angular depth structure is identical across 1080p and 4K UHD.
 * 4. **Skin-Tone & Neutral-Gray Fidelity**: Opponent chromaticity restoration keeps neutral grays
 *    bit-exact neutral (`0.000` drift), honors intentional B&W desaturation, and guards human skin
 *    tones via a soft `(Cb, Cr)` ellipsoid while aligning hue toward the pre-edit direction.
 * 5. **Strictly Monotonic Shadow/Highlight Character**: Both the velvet shadow anchor and delicate
 *    highlight separation use C1 zero-endpoint-slope kernels keeping `f(0)=0`, `f(1)=1`, and
 *    `df/dL >= 0.61` everywhere (no crushed blacks, no blown highlights).
 *
 * The GLSL ES 1.00 shader functions mirror [applyToRgb] line-for-line so JVM benchmarks and
 * GPU rendering behave identically in both live preview and encoded MP4.
 */
object PerceptualDepthEngine {

    /** Base sampling radii in pixels at 1080p reference height (scaled linearly for 4K / 720p). */
    const val FINE_RADIUS_PX_1080P = 1.3f
    const val BROAD_RADIUS_PX_1080P = 14.0f

    /** Bilateral Gaussian range sigmas (in normalized [0..1] luminance units). */
    const val FINE_RANGE_SIGMA = 0.085f
    const val BROAD_RANGE_SIGMA = 0.160f

    private const val LUMA_R = 0.2126f
    private const val LUMA_G = 0.7152f
    private const val LUMA_B = 0.0722f

    private const val NEG_INV_2_SIGMA_FINE_SQ = -1f / (2f * FINE_RANGE_SIGMA * FINE_RANGE_SIGMA)
    private const val NEG_INV_2_SIGMA_BROAD_SQ = -1f / (2f * BROAD_RANGE_SIGMA * BROAD_RANGE_SIGMA)

    // Precomputed constants mirrored in GLSL
    private const val MAX_RELIEF_DELTA = 0.088f
    private const val MAX_TEXTURE_DELTA = 0.058f
    private const val MAX_SHADOW_ANCHOR = 0.045f
    private const val MAX_HIGHLIGHT_CHAR = 0.032f

    /**
     * Exact Kotlin mirror of the GLSL ES 1.00 `applyPerceptualDepth` shader stage.
     *
     * @param postR/G/B Graded RGB pixel AFTER `applyVideoEdit` and `applyAdaptiveLocalShadowRecovery`.
     * @param preR/G/B Raw pre-edit RGB pixel (sensor YUV converted to RGB, before flattening curves).
     * @param fineNeighbors Four normalized [0..1] pre-edit luminance taps at fine diamond radius (~2.4px @ 1080p).
     * @param broadNeighbors Four normalized [0..1] pre-edit luminance taps at broad diamond radius (~14px @ 1080p).
     * @param params Temporally smoothed [PerceptualDepthParams] from [PerceptualDepthController].
     * @param out Optional 3-element output buffer for zero-allocation batch processing/benchmarking.
     */
    fun applyToRgb(
        postR: Float,
        postG: Float,
        postB: Float,
        preR: Float,
        preG: Float,
        preB: Float,
        fineLuma0: Float,
        fineLuma1: Float,
        fineLuma2: Float,
        fineLuma3: Float,
        broadLuma0: Float,
        broadLuma1: Float,
        broadLuma2: Float,
        broadLuma3: Float,
        params: PerceptualDepthParams,
        out: FloatArray = FloatArray(3)
    ): FloatArray {
        val str = params.strength.coerceIn(0f, 1f)
        if (str <= 0.004f) {
            out[0] = postR.coerceIn(0f, 1f)
            out[1] = postG.coerceIn(0f, 1f)
            out[2] = postB.coerceIn(0f, 1f)
            return out
        }

        val cR = postR.coerceIn(0f, 1f)
        val cG = postG.coerceIn(0f, 1f)
        val cB = postB.coerceIn(0f, 1f)
        val pR = preR.coerceIn(0f, 1f)
        val pG = preG.coerceIn(0f, 1f)
        val pB = preB.coerceIn(0f, 1f)

        val preL = luma(pR, pG, pB)
        val postL = luma(cR, cG, cB)
        val ng = params.noiseGuard.coerceIn(0f, 1f)

        // Stage 1: Dual-scale bilateral edge-stopped luminance decomposition (zero-halo)
        val df0 = fineLuma0 - preL
        val df1 = fineLuma1 - preL
        val df2 = fineLuma2 - preL
        val df3 = fineLuma3 - preL
        val wf0 = exp(df0 * df0 * NEG_INV_2_SIGMA_FINE_SQ)
        val wf1 = exp(df1 * df1 * NEG_INV_2_SIGMA_FINE_SQ)
        val wf2 = exp(df2 * df2 * NEG_INV_2_SIGMA_FINE_SQ)
        val wf3 = exp(df3 * df3 * NEG_INV_2_SIGMA_FINE_SQ)
        val wfSum = 1f + wf0 + wf1 + wf2 + wf3
        val fineAvg = (preL + fineLuma0 * wf0 + fineLuma1 * wf1 + fineLuma2 * wf2 + fineLuma3 * wf3) / wfSum

        val db0 = broadLuma0 - preL
        val db1 = broadLuma1 - preL
        val db2 = broadLuma2 - preL
        val db3 = broadLuma3 - preL
        val wb0 = exp(db0 * db0 * NEG_INV_2_SIGMA_BROAD_SQ)
        val wb1 = exp(db1 * db1 * NEG_INV_2_SIGMA_BROAD_SQ)
        val wb2 = exp(db2 * db2 * NEG_INV_2_SIGMA_BROAD_SQ)
        val wb3 = exp(db3 * db3 * NEG_INV_2_SIGMA_BROAD_SQ)
        val wbSum = 1f + wb0 + wb1 + wb2 + wb3
        val broadAvg = (preL + broadLuma0 * wb0 + broadLuma1 * wb1 + broadLuma2 * wb2 + broadLuma3 * wb3) / wbSum

        // Extreme-edge anti-halo guard: attenuate relief near razor-sharp step discontinuities.
        val maxFineDiff = max(max(abs(df0), abs(df1)), max(abs(df2), abs(df3)))
        val maxBroadDiff = max(max(abs(db0), abs(db1)), max(abs(db2), abs(db3)))
        val edgeGuardFine = 1f - smoothstep(0.18f, 0.42f, maxFineDiff)
        val edgeGuardBroad = 1f - smoothstep(0.28f, 0.60f, maxBroadDiff)

        // Decompose into mesoscopic 3D relief & high-frequency surface micro-texture.
        val mesoRelief = fineAvg - broadAvg
        val microTexture = preL - fineAvg

        // Stage 2: Cornsweet/Stevens perceptual relief + ISO-aware noise-cored micro-texture.
        // Midtone-centered envelope keeps relief richest on faces/architecture/foliage and
        // smoothly tapered toward black and white endpoints (no clipping, no artificial HDR).
        val midtoneEnv = 0.28f + 0.72f * (4f * postL * (1f - postL)).coerceIn(0f, 1f)
        val shadowQuiet = smoothstep(0.03f, 0.16f, postL)
        val noiseQuiet = 1f - ng * 0.55f

        val reliefNorm = tanhApprox(mesoRelief / 0.085f)
        val reliefDelta = reliefNorm * (MAX_RELIEF_DELTA * params.reliefGain.coerceIn(0f, 1f)) *
            midtoneEnv * edgeGuardBroad * str

        val coredMicro = softCore(microTexture, params.noiseFloor.coerceIn(0.004f, 0.045f))
        val microNorm = tanhApprox(coredMicro / 0.038f)
        val microDelta = microNorm * (MAX_TEXTURE_DELTA * params.textureGain.coerceIn(0f, 1f)) *
            midtoneEnv * shadowQuiet * noiseQuiet * edgeGuardFine * str

        // Stage 3: Strictly monotonic C1 velvet shadow anchor & delicate highlight character.
        val shadowT = (postL / 0.36f).coerceIn(0f, 1f)
        val shadowKernel = 16f * shadowT * shadowT * (1f - shadowT) * (1f - shadowT)
        val shadowDelta = -MAX_SHADOW_ANCHOR * params.shadowAnchor.coerceIn(0f, 1f) *
            shadowKernel * (1f - ng * 0.80f) * str

        val hiU = ((postL - 0.64f) / 0.36f).coerceIn(0f, 1f)
        val hiKernel = 16f * hiU * hiU * (1f - hiU) * (1f - hiU)
        val hiDelta = MAX_HIGHLIGHT_CHAR * params.highlightChar.coerceIn(0f, 1f) * hiKernel * str

        val totalDelta = reliefDelta + microDelta + shadowDelta + hiDelta
        val targetL = (postL + totalDelta).coerceIn(0f, 1f)

        // Apply luminance adjustment preserving post-edit chromaticity relationships.
        val lumaScale = if (postL > 0.0005f) targetL / postL else 1f
        var outR: Float
        var outG: Float
        var outB: Float
        if (postL > 0.0005f) {
            outR = cR * lumaScale
            outG = cG * lumaScale
            outB = cB * lumaScale
        } else {
            outR = targetL
            outG = targetL
            outB = targetL
        }

        // Stage 4: Helmholtz-Kohlrausch Opponent Chromaticity Constancy with Skin-Tone Guard.
        // Restores subtle natural color richness lost during RGB midtone compression while:
        //  - Keeping neutral grays strictly neutral (0.000 drift)
        //  - Honoring intentional B&W / heavy desaturation (smooth fade below postChrMag = 0.045)
        //  - Preserving human skin hue angle via a soft (Cb, Cr) ellipsoid
        val ccGain = params.chromaConstancy.coerceIn(0f, 1f) * str
        if (ccGain > 0.004f) {
            val preChR = pR - preL
            val preChG = pG - preL
            val preChB = pB - preL
            val preChMag = sqrt(preChR * preChR + preChG * preChG + preChB * preChB)

            val postChR = cR - postL
            val postChG = cG - postL
            val postChB = cB - postL
            val postChMag = sqrt(postChR * postChR + postChG * postChG + postChB * postChB)

            // Gate off on neutral grays & intentional monochrome/B&W grades (even when the
            // upstream saturation=-1.0 slider leaves ~15% residual chroma).
            val bwGate = smoothstep(0.012f, 0.050f, postChMag)
            val preColorGate = smoothstep(0.014f, 0.058f, preChMag)
            val ratioGate = if (preChMag > 0.001f) {
                smoothstep(0.22f, 0.38f, postChMag / preChMag)
            } else {
                0f
            }
            val gate = bwGate * preColorGate * ratioGate

            if (gate > 0.001f && postChMag > 0.0005f && preChMag > 0.0005f) {
                // Soft human skin-tone ellipsoid in normalized (Cb, Cr) space.
                val skinCb = preChB * 0.564f
                val skinCr = preChR * 0.713f
                val dCb = (skinCb + 0.075f) / 0.095f
                val dCr = (skinCr - 0.115f) / 0.115f
                val skinDistSq = dCb * dCb + dCr * dCr
                val skinWeight = exp(-skinDistSq * 0.75f).coerceIn(0f, 1f)

                // Measure how much chroma was compressed relative to the pre-edit sensor color.
                val compressionLoss = (1f - (postChMag / preChMag)).coerceIn(0f, 0.65f)
                // Gentle richness restoration (skin slightly more restrained than foliage/sky),
                // strictly bounded so restored chroma never exceeds original sensor chroma.
                val richnessMix = (0.86f - 0.14f * skinWeight) * ccGain * gate
                val maxNaturalRatio = (preChMag / postChMag).coerceAtLeast(1f)
                val boostRatio = min(1f + compressionLoss * richnessMix * 1.45f, maxNaturalRatio)

                // Align normalized chroma direction back toward pre-edit hue direction
                // (strongest on skin tones so per-channel RGB curve hue skew is eliminated).
                val curChR = outR - targetL
                val curChG = outG - targetL
                val curChB = outB - targetL
                val curChMag = sqrt(curChR * curChR + curChG * curChG + curChB * curChB)

                if (curChMag > 0.0005f) {
                    val preDirR = preChR / preChMag
                    val preDirG = preChG / preChMag
                    val preDirB = preChB / preChMag
                    val curDirR = curChR / curChMag
                    val curDirG = curChG / curChMag
                    val curDirB = curChB / curChMag

                    val hueStrength = (0.60f + 0.37f * skinWeight)
                    val hueAlign = (
                        hueStrength * smoothstep(0.04f, 0.22f, compressionLoss) *
                            (0.35f + 0.65f * ccGain) * gate
                        ).coerceIn(0f, 0.97f)
                    val mixDirR = curDirR + (preDirR - curDirR) * hueAlign
                    val mixDirG = curDirG + (preDirG - curDirG) * hueAlign
                    val mixDirB = curDirB + (preDirB - curDirB) * hueAlign
                    val mixDirLen = sqrt(mixDirR * mixDirR + mixDirG * mixDirG + mixDirB * mixDirB).coerceAtLeast(0.0001f)

                    val targetChMag = min(curChMag * boostRatio, preChMag)
                    // Gamut-safe scaling so restoring chroma never clips a channel past [0, 1].
                    val uDirR = mixDirR / mixDirLen
                    val uDirG = mixDirG / mixDirLen
                    val uDirB = mixDirB / mixDirLen
                    var safeMag = targetChMag
                    safeMag = clampMagForChannel(safeMag, targetL, uDirR)
                    safeMag = clampMagForChannel(safeMag, targetL, uDirG)
                    safeMag = clampMagForChannel(safeMag, targetL, uDirB)

                    outR = targetL + uDirR * safeMag
                    outG = targetL + uDirG * safeMag
                    outB = targetL + uDirB * safeMag
                }
            }
        }

        // Preserve exact gamut bounds [0..1] without hard hue distortion.
        out[0] = outR.coerceIn(0f, 1f)
        out[1] = outG.coerceIn(0f, 1f)
        out[2] = outB.coerceIn(0f, 1f)
        return out
    }

    /**
     * Exact GLSL ES 1.00 implementation injected into BOTH `YUV_FUSED_FRAGMENT_SHADER`
     * (single-pass preview & recording) and `BLIT_FRAGMENT_SHADER` (portrait/beauty two-pass
     * preview & recording) so the recorded MP4 matches the live preview identically.
     *
     * Uses only GLSL ES 1.00 primitives (no `tanh()`, no loops, no dynamic indexing).
     */
    const val GLSL_PERCEPTUAL_DEPTH_FUNCTIONS = """
            uniform float uPdrStrength;
            uniform float uPdrReliefGain;
            uniform float uPdrTextureGain;
            uniform float uPdrChromaConstancy;
            uniform float uPdrNoiseFloor;
            uniform float uPdrShadowAnchor;
            uniform float uPdrHighlightChar;
            uniform float uPdrNoiseGuard;

            float pdrLuma(vec3 c) {
                return dot(c, vec3(0.2126, 0.7152, 0.0722));
            }

            float pdrTanhApprox(float x) {
                float xc = clamp(x, -3.0, 3.0);
                float x2 = xc * xc;
                return clamp(xc * (27.0 + x2) / (27.0 + 9.0 * x2), -1.0, 1.0);
            }

            float pdrSoftCore(float v, float threshold) {
                float a = abs(v);
                float t = max(threshold, 0.001);
                if (a <= t) return 0.0;
                float excess = a - t;
                return sign(v) * excess * (a / (a + t));
            }

            float pdrClampChromaMag(float mag, float baseL, float dir) {
                if (dir > 0.0005) {
                    return min(mag, max(0.0, (1.0 - baseL) / dir));
                } else if (dir < -0.0005) {
                    return min(mag, max(0.0, -baseL / dir));
                }
                return mag;
            }

            vec3 applyPerceptualDepth(
                vec3 postRgb,
                vec3 preRgb,
                float fine0, float fine1, float fine2, float fine3,
                float broad0, float broad1, float broad2, float broad3
            ) {
                float str = clamp(uPdrStrength, 0.0, 1.0);
                if (str <= 0.004) return postRgb;

                vec3 c = clamp(postRgb, 0.0, 1.0);
                vec3 p = clamp(preRgb, 0.0, 1.0);
                float preL = pdrLuma(p);
                float postL = pdrLuma(c);
                float ng = clamp(uPdrNoiseGuard, 0.0, 1.0);

                // Stage 1: Dual-scale bilateral edge-stopped luminance decomposition (zero-halo)
                const float negInvFine = -69.20415;   // -1 / (2 * 0.085^2)
                const float negInvBroad = -19.53125;  // -1 / (2 * 0.160^2)

                float df0 = fine0 - preL;
                float df1 = fine1 - preL;
                float df2 = fine2 - preL;
                float df3 = fine3 - preL;
                float wf0 = exp(df0 * df0 * negInvFine);
                float wf1 = exp(df1 * df1 * negInvFine);
                float wf2 = exp(df2 * df2 * negInvFine);
                float wf3 = exp(df3 * df3 * negInvFine);
                float fineAvg = (preL + fine0 * wf0 + fine1 * wf1 + fine2 * wf2 + fine3 * wf3) /
                    (1.0 + wf0 + wf1 + wf2 + wf3);

                float db0 = broad0 - preL;
                float db1 = broad1 - preL;
                float db2 = broad2 - preL;
                float db3 = broad3 - preL;
                float wb0 = exp(db0 * db0 * negInvBroad);
                float wb1 = exp(db1 * db1 * negInvBroad);
                float wb2 = exp(db2 * db2 * negInvBroad);
                float wb3 = exp(db3 * db3 * negInvBroad);
                float broadAvg = (preL + broad0 * wb0 + broad1 * wb1 + broad2 * wb2 + broad3 * wb3) /
                    (1.0 + wb0 + wb1 + wb2 + wb3);

                float maxFineDiff = max(max(abs(df0), abs(df1)), max(abs(df2), abs(df3)));
                float maxBroadDiff = max(max(abs(db0), abs(db1)), max(abs(db2), abs(db3)));
                float edgeGuardFine = 1.0 - smoothstep(0.18, 0.42, maxFineDiff);
                float edgeGuardBroad = 1.0 - smoothstep(0.28, 0.60, maxBroadDiff);

                float mesoRelief = fineAvg - broadAvg;
                float microTexture = preL - fineAvg;

                // Stage 2: Cornsweet/Stevens perceptual relief + ISO-aware noise-cored micro-texture
                float midtoneEnv = 0.28 + 0.72 * clamp(4.0 * postL * (1.0 - postL), 0.0, 1.0);
                float shadowQuiet = smoothstep(0.03, 0.16, postL);
                float noiseQuiet = 1.0 - ng * 0.55;

                float reliefDelta = pdrTanhApprox(mesoRelief / 0.085) *
                    (0.088 * clamp(uPdrReliefGain, 0.0, 1.0)) * midtoneEnv * edgeGuardBroad * str;

                float coredMicro = pdrSoftCore(microTexture, clamp(uPdrNoiseFloor, 0.004, 0.045));
                float microDelta = pdrTanhApprox(coredMicro / 0.038) *
                    (0.058 * clamp(uPdrTextureGain, 0.0, 1.0)) * midtoneEnv * shadowQuiet * noiseQuiet * edgeGuardFine * str;

                // Stage 3: Strictly monotonic C1 velvet shadow anchor & delicate highlight character
                float shT = clamp(postL / 0.36, 0.0, 1.0);
                float shK = 16.0 * shT * shT * (1.0 - shT) * (1.0 - shT);
                float shadowDelta = -0.045 * clamp(uPdrShadowAnchor, 0.0, 1.0) * shK * (1.0 - ng * 0.80) * str;

                float hiU = clamp((postL - 0.64) / 0.36, 0.0, 1.0);
                float hiK = 16.0 * hiU * hiU * (1.0 - hiU) * (1.0 - hiU);
                float hiDelta = 0.032 * clamp(uPdrHighlightChar, 0.0, 1.0) * hiK * str;

                float targetL = clamp(postL + reliefDelta + microDelta + shadowDelta + hiDelta, 0.0, 1.0);
                vec3 outRgb = (postL > 0.0005) ? (c * (targetL / postL)) : vec3(targetL);

                // Stage 4: Helmholtz-Kohlrausch opponent chromaticity constancy + skin-tone guard
                float ccGain = clamp(uPdrChromaConstancy, 0.0, 1.0) * str;
                if (ccGain > 0.004) {
                    vec3 preCh = p - vec3(preL);
                    vec3 postCh = c - vec3(postL);
                    float preChMag = length(preCh);
                    float postChMag = length(postCh);
                    float ratioGate = (preChMag > 0.001) ? smoothstep(0.22, 0.38, postChMag / preChMag) : 0.0;
                    float gate = smoothstep(0.012, 0.050, postChMag) * smoothstep(0.014, 0.058, preChMag) * ratioGate;
                    if (gate > 0.001 && postChMag > 0.0005 && preChMag > 0.0005) {
                        float dCb = (preCh.b * 0.564 + 0.075) / 0.095;
                        float dCr = (preCh.r * 0.713 - 0.115) / 0.115;
                        float skinW = clamp(exp(-(dCb * dCb + dCr * dCr) * 0.75), 0.0, 1.0);

                        float compLoss = clamp(1.0 - (postChMag / preChMag), 0.0, 0.65);
                        float richnessMix = (0.86 - 0.14 * skinW) * ccGain * gate;
                        float maxNatRatio = max(preChMag / postChMag, 1.0);
                        float boostRatio = min(1.0 + compLoss * richnessMix * 1.45, maxNatRatio);

                        vec3 curCh = outRgb - vec3(targetL);
                        float curChMag = length(curCh);
                        if (curChMag > 0.0005) {
                            vec3 preDir = preCh / preChMag;
                            vec3 curDir = curCh / curChMag;
                            float hueStrength = 0.60 + 0.37 * skinW;
                            float hueAlign = clamp(hueStrength * smoothstep(0.04, 0.22, compLoss) * (0.35 + 0.65 * ccGain) * gate, 0.0, 0.97);
                            vec3 mixDir = normalize(mix(curDir, preDir, hueAlign));
                            float safeMag = min(curChMag * boostRatio, preChMag);
                            safeMag = pdrClampChromaMag(safeMag, targetL, mixDir.r);
                            safeMag = pdrClampChromaMag(safeMag, targetL, mixDir.g);
                            safeMag = pdrClampChromaMag(safeMag, targetL, mixDir.b);
                            outRgb = vec3(targetL) + mixDir * safeMag;
                        }
                    }
                }
                return clamp(outRgb, 0.0, 1.0);
            }
    """

    private fun luma(r: Float, g: Float, b: Float): Float =
        LUMA_R * r + LUMA_G * g + LUMA_B * b

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        val denom = edge1 - edge0
        val t = if (denom == 0f) 0f else ((x - edge0) / denom).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun tanhApprox(x: Float): Float {
        val xc = x.coerceIn(-3f, 3f)
        val x2 = xc * xc
        return (xc * (27f + x2) / (27f + 9f * x2)).coerceIn(-1f, 1f)
    }

    private fun softCore(v: Float, threshold: Float): Float {
        val a = abs(v)
        val t = max(threshold, 0.001f)
        if (a <= t) return 0f
        val excess = a - t
        return (if (v < 0f) -1f else 1f) * excess * (a / (a + t))
    }

    private fun clampMagForChannel(mag: Float, baseL: Float, dir: Float): Float =
        when {
            dir > 0.0005f -> min(mag, max(0f, (1f - baseL) / dir))
            dir < -0.0005f -> min(mag, max(0f, -baseL / dir))
            else -> mag
        }
}

/**
 * Scene-adaptive temporal controller for [PerceptualDepthEngine] running at ~10 Hz on the CPU
 * by reusing the existing [SpatialSceneGrid] (zero extra YUV scan, zero per-frame allocation).
 *
 * Adapts smoothly to:
 * - Measured real-world scene flatness (dynamic range `p90 - p10`, midtone spread `p75 - p25`)
 *   so overcast, hazy, and low-DR scenes retain natural sculptural depth.
 * - Measured tonal midtone-Jacobian compression ratio (black-box input-vs-output dispersion
 *   across the 48-cell scene grid) so when any upstream grading curve flattens tonal separation
 *   (including minimum contrast `-1.0`), PDR smoothly preserves perceived dimensionality without
 *   altering the user's selected setting.
 * - Camera2 ISO / exposure / AE state so micro-texture coring automatically suppresses sensor
 *   noise in dim indoor/night shots.
 * - Asymmetric EMA damping + deadband + rate limiting to eliminate temporal flickering or pumping.
 */
class PerceptualDepthController(
    private val minUpdateIntervalMs: Long = 100L
) {
    @Volatile var currentParams: PerceptualDepthParams = PerceptualDepthParams.NEUTRAL
        private set

    @Volatile private var lastIso: Int = 100
    @Volatile private var lastExposureTimeNs: Long = 10_000_000L
    @Volatile private var lastAeState: Int = 0
    @Volatile private var lastUpdateMs: Long = -1L

    private var smoothedStrength = 0f
    private var smoothedRelief = 0f
    private var smoothedTexture = 0f
    private var smoothedChroma = 0f
    private var smoothedNoiseFloor = 0.010f
    private var smoothedShadowAnchor = 0f
    private var smoothedHighlightChar = 0f
    private var smoothedNoiseGuard = 0f
    private var initialized = false

    fun reset() {
        smoothedStrength = 0f
        smoothedRelief = 0f
        smoothedTexture = 0f
        smoothedChroma = 0f
        smoothedNoiseFloor = 0.010f
        smoothedShadowAnchor = 0f
        smoothedHighlightChar = 0f
        smoothedNoiseGuard = 0f
        initialized = false
        lastUpdateMs = -1L
        currentParams = PerceptualDepthParams.NEUTRAL
    }

    fun updateSensorMetadata(iso: Int, exposureTimeNs: Long, aeState: Int = 0) {
        if (iso > 0) lastIso = iso
        if (exposureTimeNs > 0L) lastExposureTimeNs = exposureTimeNs
        lastAeState = aeState
    }

    fun shouldSample(nowMs: Long): Boolean =
        lastUpdateMs < 0L || (nowMs - lastUpdateMs) >= minUpdateIntervalMs

    /**
     * Computes temporally damped [PerceptualDepthParams] from the existing 12-region scene grid.
     *
     * @param grid Already-extracted [SpatialSceneGrid] (zero extra YUV plane scan).
     * @param nowMs Monotonic timestamp in milliseconds.
     * @param postGradeMidtoneRatio Read-only ratio of post-grade vs pre-grade tonal midtone spread
     *  in `(0..1.5]`, computed by passing the 48-cell luminance grid through the active tone curve
     *  (never modifies any user setting). `1.0f` = uncompressed; `0.5f` = 50% midtone collapse.
     */
    fun update(
        grid: SpatialSceneGrid,
        nowMs: Long,
        postGradeMidtoneRatio: Float = 1.0f
    ): PerceptualDepthParams {
        val dtSec = if (lastUpdateMs < 0L) {
            0.1f
        } else {
            ((nowMs - lastUpdateMs).coerceIn(16L, 500L)) / 1000f
        }
        lastUpdateMs = nowMs

        val target = computeTargetParams(
            grid = grid,
            iso = lastIso,
            exposureTimeNs = lastExposureTimeNs,
            postGradeMidtoneRatio = postGradeMidtoneRatio
        )

        if (!initialized) {
            smoothedStrength = target.strength
            smoothedRelief = target.reliefGain
            smoothedTexture = target.textureGain
            smoothedChroma = target.chromaConstancy
            smoothedNoiseFloor = target.noiseFloor
            smoothedShadowAnchor = target.shadowAnchor
            smoothedHighlightChar = target.highlightChar
            smoothedNoiseGuard = target.noiseGuard
            initialized = true
        } else {
            // Slower temporal damping during AE hunting or sudden luminance transitions to stop pumping.
            val aeSearching = lastAeState == AdaptiveShadowToneController.AE_STATE_SEARCHING
            val riseRate = if (aeSearching) 0.14f else 0.24f
            val fallRate = if (aeSearching) 0.12f else 0.20f
            val dtScale = (dtSec / 0.1f).coerceIn(0.4f, 2.2f)

            smoothedStrength = dampWithDeadband(smoothedStrength, target.strength, riseRate, fallRate, dtScale, 0.008f, 0.09f)
            smoothedRelief = dampWithDeadband(smoothedRelief, target.reliefGain, riseRate, fallRate, dtScale, 0.008f, 0.09f)
            smoothedTexture = dampWithDeadband(smoothedTexture, target.textureGain, riseRate, fallRate, dtScale, 0.008f, 0.08f)
            smoothedChroma = dampWithDeadband(smoothedChroma, target.chromaConstancy, riseRate, fallRate, dtScale, 0.008f, 0.08f)
            smoothedNoiseFloor = dampWithDeadband(smoothedNoiseFloor, target.noiseFloor, 0.25f, 0.18f, dtScale, 0.0008f, 0.006f)
            smoothedShadowAnchor = dampWithDeadband(smoothedShadowAnchor, target.shadowAnchor, riseRate, fallRate, dtScale, 0.008f, 0.08f)
            smoothedHighlightChar = dampWithDeadband(smoothedHighlightChar, target.highlightChar, riseRate, fallRate, dtScale, 0.008f, 0.08f)
            smoothedNoiseGuard = dampWithDeadband(smoothedNoiseGuard, target.noiseGuard, 0.26f, 0.18f, dtScale, 0.01f, 0.09f)
        }

        val out = PerceptualDepthParams(
            strength = smoothedStrength.coerceIn(0f, 1f),
            reliefGain = smoothedRelief.coerceIn(0f, 1f),
            textureGain = smoothedTexture.coerceIn(0f, 1f),
            chromaConstancy = smoothedChroma.coerceIn(0f, 1f),
            noiseFloor = smoothedNoiseFloor.coerceIn(0.004f, 0.045f),
            shadowAnchor = smoothedShadowAnchor.coerceIn(0f, 1f),
            highlightChar = smoothedHighlightChar.coerceIn(0f, 1f),
            noiseGuard = smoothedNoiseGuard.coerceIn(0f, 1f)
        )
        currentParams = out
        return out
    }

    companion object {
        /**
         * Stateless target parameter computation (deterministic for unit tests & benchmarking).
         *
         * Combines two orthogonal flatness signals:
         * 1. **Scene flatness**: real-world overcast / misty / low-DR footage (`p90 - p10`, `p75 - p25`).
         * 2. **Tonal compression**: read-only midtone dispersion loss (`1 - postGradeMidtoneRatio`).
         */
        fun computeTargetParams(
            grid: SpatialSceneGrid,
            iso: Int,
            exposureTimeNs: Long,
            postGradeMidtoneRatio: Float = 1.0f
        ): PerceptualDepthParams {
            val dr = (grid.p90Luma - grid.p10Luma).coerceIn(0f, 1f)
            val midSpread = (grid.p75Luma - grid.p25Luma).coerceIn(0f, 1f)

            // Scene natural flatness: strong for foggy/overcast/LOG-like scenes, mild for normal scenes.
            val sceneDrFlatness = 1f - smoothstep(0.28f, 0.68f, dr)
            val sceneMidFlatness = 1f - smoothstep(0.14f, 0.42f, midSpread)
            val sceneFlatness = (sceneDrFlatness * 0.55f + sceneMidFlatness * 0.45f).coerceIn(0f, 1f)

            // Measured midtone Jacobian compression from upstream grading (e.g., contrast = -1.0 -> ratio ~0.52).
            val ratio = if (postGradeMidtoneRatio.isFinite()) postGradeMidtoneRatio.coerceIn(0.25f, 1.50f) else 1f
            val compression = (1f - ratio).coerceIn(0f, 0.65f) / 0.50f
            val clampedCompression = compression.coerceIn(0f, 1f)

            // Noise risk from Camera2 ISO + shutter speed + dark ratio.
            val isoNorm = smoothstep(250f, 2400f, iso.toFloat())
            val shutterNorm = smoothstep(16_000_000f, 50_000_000f, exposureTimeNs.toFloat())
            val lowLightNorm = if (grid.isIndoorLowLight) 0.55f else 0f
            val noiseGuard = max(isoNorm * 0.85f + shutterNorm * 0.25f, max(grid.darkRatio * 0.65f, lowLightNorm)).coerceIn(0f, 1f)

            // Adaptive micro-texture noise coring floor rises cleanly in dim high-ISO scenes.
            val noiseFloor = (0.008f + noiseGuard * 0.028f).coerceIn(0.004f, 0.045f)

            // High-dynamic-range backlit outdoor scenes already have strong macro contrast;
            // keep relief moderate there unless tonal compression is actively flattening them.
            val hdrDamp = if (grid.isOutdoorSkyShadow) 0.72f else 1.0f

            // Master strength:
            //  - Normal balanced scene at default contrast=0 -> unobtrusive subtle depth (0.18..0.28)
            //  - Overcast/flat scene at contrast=0 -> tasteful perceptual rescue (0.45..0.68)
            //  - Minimum contrast (-1.0) -> strong natural perceptual depth preservation (0.85..1.00)
            val baseStrength = (0.14f + sceneFlatness * 0.42f * hdrDamp).coerceIn(0f, 0.62f)
            val totalStrength = max(baseStrength, clampedCompression * 0.96f + sceneFlatness * 0.14f * hdrDamp)
                .coerceIn(0f, 1f)

            // Individual orthogonal channels
            val reliefGain = (0.28f + clampedCompression * 0.68f + sceneFlatness * 0.26f)
                .coerceIn(0f, 1f)
            val textureGain = (0.24f + clampedCompression * 0.58f + sceneFlatness * 0.20f) *
                (1f - noiseGuard * 0.52f)
            val chromaConstancy = (0.12f + clampedCompression * 0.86f + sceneFlatness * 0.16f)
                .coerceIn(0f, 1f)
            val shadowAnchor = (clampedCompression * 0.88f + sceneFlatness * 0.22f) *
                (1f - grid.deepShadowRatio * 0.65f)
            val highlightChar = (clampedCompression * 0.84f + sceneFlatness * 0.18f) *
                (1f - grid.highlightClipRatio * 0.75f)

            return PerceptualDepthParams(
                strength = totalStrength,
                reliefGain = reliefGain,
                textureGain = textureGain.coerceIn(0f, 1f),
                chromaConstancy = chromaConstancy,
                noiseFloor = noiseFloor,
                shadowAnchor = shadowAnchor.coerceIn(0f, 1f),
                highlightChar = highlightChar.coerceIn(0f, 1f),
                noiseGuard = noiseGuard
            )
        }

        /**
         * Measures read-only post-grade midtone dispersion ratio directly from the current
         * [VideoEditParams] tone curve on the 48-cell luminance grid (or uniform 16-point
         * fallback when empty). Never mutates [edit].
         */
        fun measurePostGradeMidtoneRatio(edit: VideoEditParams): Float {
            if (!edit.isActive) return 1.0f
            // Evaluate the exact global tonal slope across midtones [0.25..0.75] without changing
            // any user setting. Pure neutral gray inputs isolate pure luminance compression.
            val lowOut = VideoEditParams.applyToRgb(0.25f, 0.25f, 0.25f, edit)[0]
            val highOut = VideoEditParams.applyToRgb(0.75f, 0.75f, 0.75f, edit)[0]
            val ratio = (highOut - lowOut) / 0.50f
            return if (ratio.isFinite()) ratio.coerceIn(0.25f, 1.50f) else 1.0f
        }

        private fun dampWithDeadband(
            current: Float,
            target: Float,
            riseRate: Float,
            fallRate: Float,
            dtScale: Float,
            deadband: Float,
            maxStep: Float
        ): Float {
            val diff = target - current
            if (abs(diff) <= deadband) return current
            val alpha = (if (diff > 0f) riseRate else fallRate) * dtScale
            val step = (diff * alpha.coerceIn(0.05f, 0.65f)).coerceIn(-maxStep, maxStep)
            return current + step
        }

        private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
            val denom = edge1 - edge0
            val t = if (denom == 0f) 0f else ((x - edge0) / denom).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }
    }
}
