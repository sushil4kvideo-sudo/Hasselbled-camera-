package com.example.camera

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Immutable GPU uniform parameters for the **Perceptual Differential Relief & Linear Chromaticity
 * Constancy (PDR v2)** computational imaging layer.
 *
 * PDR operates purely in edge-stopped spatial-frequency, scene-anchored luminance poise, and
 * linear-light opponent chromaticity space AFTER user video grading. It NEVER modifies, overrides,
 * or secretly replaces any user slider value (`contrast`, `saturation`, `sharpness`, `shadows`,
 * `highlights`, `tonality`, `shadowContrast`, `warmth`, or `noiseReduction`).
 *
 * Default [NEUTRAL] gives an exact zero-cost passthrough in both Kotlin reference and GLSL ES 1.00.
 */
data class PerceptualDepthParams(
    /** Master enable/strength envelope [0..1]. Zero-cost shader skip when <= 0.004. */
    val strength: Float = 0f,
    /** Silky mesoscopic 3D shading relief gain [0..1]. */
    val reliefGain: Float = 0f,
    /** ISO-aware micro-texture fidelity gain [0..1]. */
    val textureGain: Float = 0f,
    /** Linear-light opponent chromaticity constancy + skin hue lock gain [0..1]. */
    val chromaConstancy: Float = 0f,
    /** Adaptive micro-texture noise coring floor (scaled automatically by ISO/exposure) [0.004..0.045]. */
    val noiseFloor: Float = 0.010f,
    /** Scene-anchored shadow veil removal kernel gain (strictly monotonic C1 in [0..scenePivot]) [0..1]. */
    val shadowAnchor: Float = 0f,
    /** Scene-anchored sunlit highlight poise kernel gain (strictly monotonic C1 in [scenePivot..1]) [0..1]. */
    val highlightChar: Float = 0f,
    /** Estimated midtone noise level [0..1] for suppressing shadow grain & micro-texture noise. */
    val noiseGuard: Float = 0f,
    /** Scene-adaptive midtone poise pivot [0.42..0.58] derived from the 12-region scene median. */
    val scenePivot: Float = 0.50f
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
 * Relief & Linear Chromaticity Constancy (PDR v2)**.
 *
 * Key upgrades over v1 (diagnosed directly from real on-device minimum-contrast captures):
 * 1. **Scene-Anchored Luminance Poise (Replaces Blind `[0..0.36]` Shadow Kernel)**:
 *    Outdoor concrete floors, walls, and foliage under minimum contrast sit in `[0.36..0.52]` where
 *    v1's fixed `[0..0.36]` kernel gave literally `0.000` correction. V2 uses C1 zero-endpoint-slope
 *    kernels split at the scene-adaptive pivot `[0.42..0.58]` — removing milky gray haze and keeping
 *    whites crisp/airy while maintaining strictly positive tone slope (`df/dL_pre >= 0.501`) and
 *    leaving user `contrast = -1.0` genuinely softer than `contrast = 0.0` (zero slider override).
 * 2. **Silky Optical Multi-Scale Relief (Eliminates Crunchy Twigs & Doorframe Glow)**:
 *    Widened bilateral radii (`2.0 px` / `24.0 px` @ 1080p, scaled cleanly for 4K) with >3x gentler
 *    gains (`0.026` relief, `0.016` micro-texture) and tight edge-stopping eliminate all visible
 *    halos along sharp silhouettes (doorframes, roofs, pipes) and avoid synthetic HDR crunch.
 * 3. **True Linear-Light Constant-Purity Color Separation & Skin-Tone Hue Lock**:
 *    Restores chromaticity in true linear Rec.709 light (instead of gamma sRGB, which drained sky
 *    and foliage purity when shadows deepened), scales chroma proportionally to linear luminance
 *    ratio, removes v1's `hdrDamp` outdoor choke, locks human skin hue drift under `~0.8°`, adds a
 *    subtle `+6%` max mid-saturation separation strictly on non-skin/non-gray/non-neon tones, keeps
 *    neutral grays bit-exact neutral (`0.000` drift), and strictly honors intentional B&W.
 *
 * The GLSL ES 1.00 shader functions mirror [applyToRgb] line-for-line so JVM verification and
 * GPU rendering behave identically across live preview and encoded MP4 (1080p & 4K).
 */
object PerceptualDepthEngine {

    /** Base sampling radii in pixels at 1080p reference height (scaled linearly for 4K / 720p). */
    const val FINE_RADIUS_PX_1080P = 2.0f
    const val BROAD_RADIUS_PX_1080P = 24.0f

    /** Bilateral Gaussian range sigmas (in normalized [0..1] luminance units). */
    const val FINE_RANGE_SIGMA = 0.085f
    const val BROAD_RANGE_SIGMA = 0.180f

    private const val LUMA_R = 0.2126f
    private const val LUMA_G = 0.7152f
    private const val LUMA_B = 0.0722f

    private const val NEG_INV_2_SIGMA_FINE_SQ = -1f / (2f * FINE_RANGE_SIGMA * FINE_RANGE_SIGMA)
    private const val NEG_INV_2_SIGMA_BROAD_SQ = -1f / (2f * BROAD_RANGE_SIGMA * BROAD_RANGE_SIGMA)

    // Silky optical constants mirrored verbatim in GLSL
    private const val MAX_RELIEF_DELTA = 0.026f
    private const val MAX_TEXTURE_DELTA = 0.016f
    private const val MAX_SHADOW_POISE = 0.084f
    private const val MAX_HIGHLIGHT_POISE = 0.070f
    private const val MAX_MID_SAT_SEPARATION = 0.060f

    /**
     * Exact Kotlin mirror of the GLSL ES 1.00 `applyPerceptualDepth` shader stage.
     *
     * @param postR/G/B Graded RGB pixel AFTER `applyVideoEdit` and `applyAdaptiveLocalShadowRecovery`.
     * @param preR/G/B Raw pre-edit RGB pixel (sensor YUV converted to RGB, before flattening curves).
     * @param fineLuma0..3 Four normalized [0..1] pre-edit luminance taps at fine radius (~2.0px @ 1080p).
     * @param broadLuma0..3 Four normalized [0..1] pre-edit luminance taps at broad radius (~24.0px @ 1080p).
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
        val pivot = params.scenePivot.coerceIn(0.42f, 0.58f)

        // Stage 1: Silky dual-scale bilateral edge-stopped luminance decomposition (zero-halo)
        val df0 = fineLuma0 - preL
        val df1 = fineLuma1 - preL
        val df2 = fineLuma2 - preL
        val df3 = fineLuma3 - preL
        val wf0 = exp(df0 * df0 * NEG_INV_2_SIGMA_FINE_SQ)
        val wf1 = exp(df1 * df1 * NEG_INV_2_SIGMA_FINE_SQ)
        val wf2 = exp(df2 * df2 * NEG_INV_2_SIGMA_FINE_SQ)
        val wf3 = exp(df3 * df3 * NEG_INV_2_SIGMA_FINE_SQ)
        val fineAvg = (preL + fineLuma0 * wf0 + fineLuma1 * wf1 + fineLuma2 * wf2 + fineLuma3 * wf3) /
            (1f + wf0 + wf1 + wf2 + wf3)

        val db0 = broadLuma0 - preL
        val db1 = broadLuma1 - preL
        val db2 = broadLuma2 - preL
        val db3 = broadLuma3 - preL
        val wb0 = exp(db0 * db0 * NEG_INV_2_SIGMA_BROAD_SQ)
        val wb1 = exp(db1 * db1 * NEG_INV_2_SIGMA_BROAD_SQ)
        val wb2 = exp(db2 * db2 * NEG_INV_2_SIGMA_BROAD_SQ)
        val wb3 = exp(db3 * db3 * NEG_INV_2_SIGMA_BROAD_SQ)
        val broadAvg = (preL + broadLuma0 * wb0 + broadLuma1 * wb1 + broadLuma2 * wb2 + broadLuma3 * wb3) /
            (1f + wb0 + wb1 + wb2 + wb3)

        // Strict anti-halo guard near sharp high-contrast silhouettes (doorframes, roofs, foliage sky edges)
        val maxFineDiff = max(max(abs(df0), abs(df1)), max(abs(df2), abs(df3)))
        val maxBroadDiff = max(max(abs(db0), abs(db1)), max(abs(db2), abs(db3)))
        val edgeGuardFine = 1f - smoothstep(0.18f, 0.42f, maxFineDiff)
        val edgeGuardBroad = 1f - smoothstep(0.26f, 0.56f, maxBroadDiff)

        val mesoRelief = fineAvg - broadAvg
        val microTexture = preL - fineAvg

        // Stage 2: Gentle optical 3D shading relief + ISO-aware noise-cored micro-texture
        val midtoneEnv = 0.25f + 0.75f * (4f * postL * (1f - postL)).coerceIn(0f, 1f)
        val shadowQuiet = smoothstep(0.03f, 0.16f, postL)
        val noiseQuiet = 1f - ng * 0.58f

        val reliefDelta = tanhApprox(mesoRelief / 0.110f) *
            (MAX_RELIEF_DELTA * params.reliefGain.coerceIn(0f, 1f)) *
            midtoneEnv * edgeGuardBroad * str

        val coredMicro = softCore(microTexture, params.noiseFloor.coerceIn(0.004f, 0.045f))
        val microDelta = tanhApprox(coredMicro / 0.055f) *
            (MAX_TEXTURE_DELTA * params.textureGain.coerceIn(0f, 1f)) *
            midtoneEnv * shadowQuiet * noiseQuiet * edgeGuardFine * str

        // Stage 3: Scene-anchored strictly monotonic C1 luminance poise (no global curve override)
        val shadowT = (postL / pivot).coerceIn(0f, 1f)
        val shadowKernel = 16f * shadowT * shadowT * (1f - shadowT) * (1f - shadowT)
        val shadowDelta = -MAX_SHADOW_POISE * params.shadowAnchor.coerceIn(0f, 1f) *
            shadowKernel * (1f - ng * 0.88f) * str

        val hiDenom = max(1f - pivot, 0.01f)
        val hiU = ((postL - pivot) / hiDenom).coerceIn(0f, 1f)
        val hiKernel = 16f * hiU * hiU * (1f - hiU) * (1f - hiU)
        val hiDelta = MAX_HIGHLIGHT_POISE * params.highlightChar.coerceIn(0f, 1f) * hiKernel * str

        val targetL = (postL + reliefDelta + microDelta + shadowDelta + hiDelta).coerceIn(0f, 1f)

        // Stage 4: Linear-light constant-purity color separation & skin-tone hue lock
        val ccGain = params.chromaConstancy.coerceIn(0f, 1f) * str
        if (ccGain <= 0.004f) {
            val lumaScale = if (postL > 0.0005f) targetL / postL else 1f
            out[0] = (if (postL > 0.0005f) cR * lumaScale else targetL).coerceIn(0f, 1f)
            out[1] = (if (postL > 0.0005f) cG * lumaScale else targetL).coerceIn(0f, 1f)
            out[2] = (if (postL > 0.0005f) cB * lumaScale else targetL).coerceIn(0f, 1f)
            return out
        }

        val lpR = rec709ToLinear(pR)
        val lpG = rec709ToLinear(pG)
        val lpB = rec709ToLinear(pB)
        val lcR = rec709ToLinear(cR)
        val lcG = rec709ToLinear(cG)
        val lcB = rec709ToLinear(cB)

        val linPreL = luma(lpR, lpG, lpB)
        val linPostL = luma(lcR, lcG, lcB)
        val linTargL = rec709ToLinear(targetL)

        val pChR = lpR - linPreL
        val pChG = lpG - linPreL
        val pChB = lpB - linPreL
        val pMag = sqrt(pChR * pChR + pChG * pChG + pChB * pChB)

        val cChR = lcR - linPostL
        val cChG = lcG - linPostL
        val cChB = lcB - linPostL
        val cMag = sqrt(cChR * cChR + cChG * cChG + cChB * cChB)

        // Exact neutral-gray protection & intentional B&W ratio gate (allows subtle olive/stone hues)
        val ratioGate = if (pMag > 0.0005f) smoothstep(0.20f, 0.36f, cMag / pMag) else 0f
        val gate = smoothstep(0.002f, 0.010f, pMag) * smoothstep(0.001f, 0.008f, cMag) * ratioGate

        if (gate <= 0.001f || cMag <= 0.0005f || pMag <= 0.0005f) {
            val lumaScale = if (postL > 0.0005f) targetL / postL else 1f
            out[0] = (if (postL > 0.0005f) cR * lumaScale else targetL).coerceIn(0f, 1f)
            out[1] = (if (postL > 0.0005f) cG * lumaScale else targetL).coerceIn(0f, 1f)
            out[2] = (if (postL > 0.0005f) cB * lumaScale else targetL).coerceIn(0f, 1f)
            return out
        }

        // Soft human skin-tone ellipsoid in Rec.709 (Cb, Cr) chroma space (scale-invariant)
        val dCb = ((pB - preL) * 0.564f + 0.075f) / 0.095f
        val dCr = ((pR - preL) * 0.713f - 0.115f) / 0.115f
        val skinW = exp(-(dCb * dCb + dCr * dCr) * 0.75f).coerceIn(0f, 1f)

        // Align linear hue direction back toward pre-edit sensor direction (skin locked tightly under ~0.8°)
        val hueMix = ((0.78f + 0.21f * skinW) * smoothstep(0.04f, 0.45f, ccGain) * gate).coerceIn(0f, 0.99f)
        val pDR = pChR / pMag
        val pDG = pChG / pMag
        val pDB = pChB / pMag
        val cDR = cChR / cMag
        val cDG = cChG / cMag
        val cDB = cChB / cMag
        val mDR = cDR + (pDR - cDR) * hueMix
        val mDG = cDG + (pDG - cDG) * hueMix
        val mDB = cDB + (pDB - cDB) * hueMix
        val mLen = sqrt(mDR * mDR + mDG * mDG + mDB * mDB).coerceAtLeast(0.0001f)
        val uDR = mDR / mLen
        val uDG = mDG / mLen
        val uDB = mDB / mLen

        // Constant-purity scaling in linear light so shadow poise deepens color naturally
        val scaleRatio = (linTargL / max(linPreL, 0.015f)).coerceIn(0.35f, 1.35f)
        val natMag = pMag * scaleRatio
        val restoreMix = (0.95f - 0.07f * skinW) * ccGain * gate

        // Subtle flagship mid-saturation shade separation (+6% max; 0% on gray, skin, or neon colors)
        val gpR = pR - preL
        val gpG = pG - preL
        val gpB = pB - preL
        val preGammaMag = sqrt(gpR * gpR + gpG * gpG + gpB * gpB)
        val midSat = smoothstep(0.03f, 0.12f, preGammaMag) *
            (1f - smoothstep(0.28f, 0.45f, preGammaMag)) *
            (1f - skinW)
        val sepBoost = 1f + MAX_MID_SAT_SEPARATION * midSat * ccGain * gate

        val targetMag = (cMag + (natMag - cMag) * restoreMix) * sepBoost
        var safeMag = targetMag
        safeMag = clampMagForChannel(safeMag, linTargL, uDR)
        safeMag = clampMagForChannel(safeMag, linTargL, uDG)
        safeMag = clampMagForChannel(safeMag, linTargL, uDB)

        out[0] = linearToRec709(linTargL + uDR * safeMag)
        out[1] = linearToRec709(linTargL + uDG * safeMag)
        out[2] = linearToRec709(linTargL + uDB * safeMag)
        return out
    }

    /**
     * Exact GLSL ES 1.00 implementation injected into BOTH `YUV_FUSED_FRAGMENT_SHADER`
     * (single-pass preview & recording) and `BLIT_FRAGMENT_SHADER` (portrait/beauty two-pass
     * preview & recording) so the recorded MP4 matches the live preview identically.
     *
     * Depends on `csRec709ToLinear` and `csLinearToRec709` from `ColorScience.GLSL_COLOR_SCIENCE_FUNCTIONS`
     * (already injected before this block in both shaders). Uses only GLSL ES 1.00 primitives.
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
            uniform float uPdrScenePivot;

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
                float pivot = clamp(uPdrScenePivot, 0.42, 0.58);

                // Stage 1: Silky dual-scale bilateral edge-stopped luminance decomposition (zero-halo)
                const float negInvFine = -69.20415;   // -1 / (2 * 0.085^2)
                const float negInvBroad = -15.43210;  // -1 / (2 * 0.180^2)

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
                float edgeGuardBroad = 1.0 - smoothstep(0.26, 0.56, maxBroadDiff);

                float mesoRelief = fineAvg - broadAvg;
                float microTexture = preL - fineAvg;

                // Stage 2: Gentle optical 3D shading relief + ISO-aware noise-cored micro-texture
                float midtoneEnv = 0.25 + 0.75 * clamp(4.0 * postL * (1.0 - postL), 0.0, 1.0);
                float shadowQuiet = smoothstep(0.03, 0.16, postL);
                float noiseQuiet = 1.0 - ng * 0.58;

                float reliefDelta = pdrTanhApprox(mesoRelief / 0.110) *
                    (0.026 * clamp(uPdrReliefGain, 0.0, 1.0)) * midtoneEnv * edgeGuardBroad * str;

                float coredMicro = pdrSoftCore(microTexture, clamp(uPdrNoiseFloor, 0.004, 0.045));
                float microDelta = pdrTanhApprox(coredMicro / 0.055) *
                    (0.016 * clamp(uPdrTextureGain, 0.0, 1.0)) * midtoneEnv * shadowQuiet * noiseQuiet * edgeGuardFine * str;

                // Stage 3: Scene-anchored strictly monotonic C1 luminance poise
                float shT = clamp(postL / pivot, 0.0, 1.0);
                float shK = 16.0 * shT * shT * (1.0 - shT) * (1.0 - shT);
                float shadowDelta = -0.084 * clamp(uPdrShadowAnchor, 0.0, 1.0) * shK * (1.0 - ng * 0.88) * str;

                float hiU = clamp((postL - pivot) / max(1.0 - pivot, 0.01), 0.0, 1.0);
                float hiK = 16.0 * hiU * hiU * (1.0 - hiU) * (1.0 - hiU);
                float hiDelta = 0.070 * clamp(uPdrHighlightChar, 0.0, 1.0) * hiK * str;

                float targetL = clamp(postL + reliefDelta + microDelta + shadowDelta + hiDelta, 0.0, 1.0);

                // Stage 4: Linear-light constant-purity color separation + skin-tone hue lock
                float ccGain = clamp(uPdrChromaConstancy, 0.0, 1.0) * str;
                if (ccGain <= 0.004) {
                    return clamp((postL > 0.0005) ? (c * (targetL / postL)) : vec3(targetL), 0.0, 1.0);
                }

                vec3 lp = csRec709ToLinear(p);
                vec3 lc = csRec709ToLinear(c);
                float linPreL = pdrLuma(lp);
                float linPostL = pdrLuma(lc);
                float linTargL = csRec709ToLinear(vec3(targetL)).r;

                vec3 pCh = lp - vec3(linPreL);
                vec3 cCh = lc - vec3(linPostL);
                float pMag = length(pCh);
                float cMag = length(cCh);

                float ratioGate = (pMag > 0.0005) ? smoothstep(0.20, 0.36, cMag / pMag) : 0.0;
                float gate = smoothstep(0.002, 0.010, pMag) * smoothstep(0.001, 0.008, cMag) * ratioGate;
                if (gate <= 0.001 || cMag <= 0.0005 || pMag <= 0.0005) {
                    return clamp((postL > 0.0005) ? (c * (targetL / postL)) : vec3(targetL), 0.0, 1.0);
                }

                float dCb = ((p.b - preL) * 0.564 + 0.075) / 0.095;
                float dCr = ((p.r - preL) * 0.713 - 0.115) / 0.115;
                float skinW = clamp(exp(-(dCb * dCb + dCr * dCr) * 0.75), 0.0, 1.0);

                float hueMix = clamp((0.78 + 0.21 * skinW) * smoothstep(0.04, 0.45, ccGain) * gate, 0.0, 0.99);
                vec3 uDir = normalize(mix(cCh / cMag, pCh / pMag, hueMix));

                float scaleRatio = clamp(linTargL / max(linPreL, 0.015), 0.35, 1.35);
                float natMag = pMag * scaleRatio;
                float restoreMix = (0.95 - 0.07 * skinW) * ccGain * gate;

                float preGammaMag = length(p - vec3(preL));
                float midSat = smoothstep(0.03, 0.12, preGammaMag) *
                    (1.0 - smoothstep(0.28, 0.45, preGammaMag)) * (1.0 - skinW);
                float sepBoost = 1.0 + 0.060 * midSat * ccGain * gate;

                float safeMag = mix(cMag, natMag, restoreMix) * sepBoost;
                safeMag = pdrClampChromaMag(safeMag, linTargL, uDir.r);
                safeMag = pdrClampChromaMag(safeMag, linTargL, uDir.g);
                safeMag = pdrClampChromaMag(safeMag, linTargL, uDir.b);

                return csLinearToRec709(vec3(linTargL) + uDir * safeMag);
            }
    """

    private fun luma(r: Float, g: Float, b: Float): Float =
        LUMA_R * r + LUMA_G * g + LUMA_B * b

    private fun rec709ToLinear(c: Float): Float {
        val x = c.coerceIn(0f, 1f)
        return if (x < 0.081f) x / 4.5f else ((x + 0.099f) / 1.099f).pow(1f / 0.45f)
    }

    private fun linearToRec709(c: Float): Float {
        val x = max(c, 0f)
        val out = if (x < 0.018f) x * 4.5f else 1.099f * x.pow(0.45f) - 0.099f
        return out.coerceIn(0f, 1f)
    }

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
 *   and scene median pivot (`p50Luma`) so overcast, hazy, and outdoor sunlit scenes retain
 *   natural dimensionality without fighting bright sky/shadow lighting.
 * - Measured tonal midtone-Jacobian compression ratio (read-only evaluation of the active curve)
 *   so when upstream grading flattens tonal separation (including minimum contrast `-1.0`), PDR
 *   smoothly restores perceptual depth and linear color purity without altering any user setting.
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
    private var smoothedScenePivot = 0.50f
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
        smoothedScenePivot = 0.50f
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
            smoothedScenePivot = target.scenePivot
            initialized = true
        } else {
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
            smoothedScenePivot = dampWithDeadband(smoothedScenePivot, target.scenePivot, 0.18f, 0.18f, dtScale, 0.004f, 0.025f)
        }

        val out = PerceptualDepthParams(
            strength = smoothedStrength.coerceIn(0f, 1f),
            reliefGain = smoothedRelief.coerceIn(0f, 1f),
            textureGain = smoothedTexture.coerceIn(0f, 1f),
            chromaConstancy = smoothedChroma.coerceIn(0f, 1f),
            noiseFloor = smoothedNoiseFloor.coerceIn(0.004f, 0.045f),
            shadowAnchor = smoothedShadowAnchor.coerceIn(0f, 1f),
            highlightChar = smoothedHighlightChar.coerceIn(0f, 1f),
            noiseGuard = smoothedNoiseGuard.coerceIn(0f, 1f),
            scenePivot = smoothedScenePivot.coerceIn(0.42f, 0.58f)
        )
        currentParams = out
        return out
    }

    companion object {
        /**
         * Stateless target parameter computation (deterministic for unit tests & benchmarking).
         *
         * Keeps normal balanced scenes at `contrast = 0.0` virtually transparent, gently rescues
         * flat/overcast scenes, and activates full perceptual poise + linear color constancy when
         * upstream grading flattens tonal separation (including minimum contrast `-1.0`).
         */
        fun computeTargetParams(
            grid: SpatialSceneGrid,
            iso: Int,
            exposureTimeNs: Long,
            postGradeMidtoneRatio: Float = 1.0f
        ): PerceptualDepthParams {
            val dr = (grid.p90Luma - grid.p10Luma).coerceIn(0f, 1f)
            val midSpread = (grid.p75Luma - grid.p25Luma).coerceIn(0f, 1f)

            val sceneDrFlatness = 1f - smoothstep(0.28f, 0.68f, dr)
            val sceneMidFlatness = 1f - smoothstep(0.14f, 0.42f, midSpread)
            val sceneFlatness = (sceneDrFlatness * 0.55f + sceneMidFlatness * 0.45f).coerceIn(0f, 1f)

            // Measured midtone Jacobian compression from upstream grading (contrast = -1.0 -> ratio ~0.556 -> comp ~0.89).
            val ratio = if (postGradeMidtoneRatio.isFinite()) postGradeMidtoneRatio.coerceIn(0.25f, 1.50f) else 1f
            val clampedCompression = ((1f - ratio).coerceIn(0f, 0.65f) / 0.50f).coerceIn(0f, 1f)

            // Noise risk from Camera2 ISO + shutter speed + dark ratio.
            val isoNorm = smoothstep(250f, 2400f, iso.toFloat())
            val shutterNorm = smoothstep(16_000_000f, 50_000_000f, exposureTimeNs.toFloat())
            val lowLightNorm = if (grid.isIndoorLowLight) 0.55f else 0f
            val noiseGuard = max(
                isoNorm * 0.85f + shutterNorm * 0.25f,
                max(grid.darkRatio * 0.65f, lowLightNorm)
            ).coerceIn(0f, 1f)

            val noiseFloor = (0.008f + noiseGuard * 0.028f).coerceIn(0.004f, 0.045f)

            // Scene-adaptive midtone poise pivot anchored smoothly near 0.50
            val scenePivot = (grid.p50Luma * 0.5f + 0.50f * 0.5f).coerceIn(0.42f, 0.58f)

            // Balanced sunny/normal scene at contrast=0.0 stays pure (no unnecessary processing);
            // flat/overcast scenes get subtle natural rescue; compressed/min-contrast gets full PDR v2
            // (NO hdrDamp choke on outdoor sky+shadow scenes!).
            val flatStrength = smoothstep(0.16f, 0.85f, sceneFlatness) * 0.48f
            val totalStrength = max(flatStrength, clampedCompression * 0.98f + sceneFlatness * 0.06f)
                .coerceIn(0f, 1f)

            val reliefGain = (clampedCompression * 0.92f + sceneFlatness * 0.48f).coerceIn(0f, 1f)
            val textureGain = ((clampedCompression * 0.84f + sceneFlatness * 0.36f) * (1f - noiseGuard * 0.55f))
                .coerceIn(0f, 1f)
            val chromaConstancy = (clampedCompression * 1.00f + sceneFlatness * 0.24f).coerceIn(0f, 1f)
            val shadowAnchor = ((clampedCompression * 0.98f + sceneFlatness * 0.26f) * (1f - grid.deepShadowRatio * 0.45f))
                .coerceIn(0f, 1f)
            val highlightChar = ((clampedCompression * 0.96f + sceneFlatness * 0.24f) * (1f - grid.highlightClipRatio * 0.60f))
                .coerceIn(0f, 1f)

            return PerceptualDepthParams(
                strength = totalStrength,
                reliefGain = reliefGain,
                textureGain = textureGain,
                chromaConstancy = chromaConstancy,
                noiseFloor = noiseFloor,
                shadowAnchor = shadowAnchor,
                highlightChar = highlightChar,
                noiseGuard = noiseGuard,
                scenePivot = scenePivot
            )
        }

        /**
         * Measures read-only post-grade midtone dispersion ratio directly from the current
         * [VideoEditParams] tone curve on pure neutral midtone grays `[0.25..0.75]`. Never mutates [edit].
         */
        fun measurePostGradeMidtoneRatio(edit: VideoEditParams): Float {
            if (!edit.isActive) return 1.0f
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
