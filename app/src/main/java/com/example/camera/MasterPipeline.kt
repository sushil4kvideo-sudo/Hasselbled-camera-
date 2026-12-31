package com.example.camera

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Operating mode for the dedicated Hasselblad-inspired MASTER camera interface.
 */
enum class MasterControlMode(val id: String, val label: String) {
    AUTO("auto", "Auto"),
    MANUAL("manual", "Manual");

    companion object {
        fun fromStorage(value: String?): MasterControlMode =
            entries.firstOrNull { it.name.equals(value, true) || it.id.equals(value, true) } ?: AUTO
    }
}

/**
 * Capture file format selector at the top-right of MASTER mode.
 */
enum class MasterFormat(val id: String, val shortLabel: String, val fullLabel: String, val description: String) {
    JPEG("jpeg", "JPG", "JPEG (Master Pipeline)", "Minimally processed natural JPEG using active Master style"),
    RAW_DNG("raw", "RAW", "RAW (DNG Sensor)", "Unprocessed Bayer sensor data with original metadata");

    companion object {
        fun fromStorage(value: String?): MasterFormat =
            entries.firstOrNull { it.name.equals(value, true) || it.id.equals(value, true) } ?: JPEG
    }
}

/**
 * Extensible rendering style preset configuration for MASTER mode.
 * Each preset drives real mathematical color, tone, contrast, micro-clarity,
 * and monochrome processing in BOTH live GL preview and saved MASTER JPEG output.
 */
data class MasterStylePreset(
    val id: String,
    val name: String,
    val subtitle: String,
    val isMonochrome: Boolean = false,
    /** Gentle S-curve contrast strength (0 = strictly linear/natural). */
    val contrast: Float = 0.0f,
    /** Subtle shadow toe lift in [0..0.12]. */
    val shadowLift: Float = 0.0f,
    /** Soft highlight shoulder roll-off strength (higher = smoother highlight preservation). */
    val highlightRollOff: Float = 0.0f,
    /** Global chroma multiplier (1.0 = neutral). */
    val saturation: Float = 1.0f,
    /** Selective mid-low saturation boost without pushing skin tones. */
    val vibrance: Float = 0.0f,
    /** Warm/cool white-balance bias (-1 = cool, +1 = warm). */
    val warmth: Float = 0.0f,
    /** Green/magenta tint bias (-1 = green, +1 = magenta). */
    val tint: Float = 0.0f,
    /** Monochrome channel weights (R, G, B). Sum ≈ 1.0. */
    val monoR: Float = 0.299f,
    val monoG: Float = 0.587f,
    val monoB: Float = 0.114f,
    /** Subtle shadow split-tint RGB offsets (-0.08..+0.08). */
    val shadowTintR: Float = 0f,
    val shadowTintG: Float = 0f,
    val shadowTintB: Float = 0f,
    /** Subtle highlight split-tint RGB offsets (-0.08..+0.08). */
    val highlightTintR: Float = 0f,
    val highlightTintG: Float = 0f,
    val highlightTintB: Float = 0f,
    /** Optical edge vignette strength (0 = off). */
    val vignette: Float = 0f,
    /** Subtle edge-gated natural micro-sharpening (kept minimal to avoid halos). */
    val microSharpen: Float = 0f,
    /** Swatch preview gradient colors (ARGB Longs) for style picker cards. */
    val swatchStartArgb: Long = 0xFF5A5D62,
    val swatchEndArgb: Long = 0xFF282B30
) {
    val isIdentityNeutral: Boolean
        get() = !isMonochrome &&
            abs(contrast) < 1e-3f &&
            abs(shadowLift) < 1e-3f &&
            abs(highlightRollOff) < 1e-3f &&
            abs(saturation - 1f) < 1e-3f &&
            abs(vibrance) < 1e-3f &&
            abs(warmth) < 1e-3f &&
            abs(tint) < 1e-3f &&
            abs(shadowTintR) < 1e-3f &&
            abs(shadowTintG) < 1e-3f &&
            abs(shadowTintB) < 1e-3f &&
            abs(highlightTintR) < 1e-3f &&
            abs(highlightTintG) < 1e-3f &&
            abs(highlightTintB) < 1e-3f &&
            abs(vignette) < 1e-3f
}

/**
 * Registry of extensible MASTER mode rendering styles.
 * Baseline [ID_NATURAL] applies zero artificial HDR, saturation, or sharpening.
 */
object MasterStyleRegistry {
    const val ID_NATURAL = "natural"
    const val ID_RADIANCE = "radiance"
    const val ID_SERENITY = "serenity"
    const val ID_EMERALD = "emerald"
    const val ID_CLASSIC_MONO = "classic_mono"
    const val ID_WARM_FILM = "warm_film"

    private val builtInStyles: MutableList<MasterStylePreset> = mutableListOf(
        MasterStylePreset(
            id = ID_NATURAL,
            name = "Natural",
            subtitle = "True-to-life baseline",
            contrast = 0.0f,
            shadowLift = 0.0f,
            highlightRollOff = 0.08f,
            saturation = 1.0f,
            warmth = 0.0f,
            microSharpen = 0.0f,
            swatchStartArgb = 0xFF7D8085,
            swatchEndArgb = 0xFF3E4045
        ),
        MasterStylePreset(
            id = ID_RADIANCE,
            name = "Radiance",
            subtitle = "Clean luminous tones",
            contrast = 0.12f,
            shadowLift = 0.025f,
            highlightRollOff = 0.22f,
            saturation = 1.03f,
            vibrance = 0.08f,
            warmth = 0.14f,
            highlightTintR = 0.025f,
            highlightTintG = 0.014f,
            highlightTintB = -0.018f,
            microSharpen = 0.08f,
            swatchStartArgb = 0xFFD2A87E,
            swatchEndArgb = 0xFF5A4331
        ),
        MasterStylePreset(
            id = ID_SERENITY,
            name = "Serenity",
            subtitle = "Cool calm shadows",
            contrast = 0.10f,
            shadowLift = 0.018f,
            highlightRollOff = 0.18f,
            saturation = 0.91f,
            warmth = -0.18f,
            tint = -0.04f,
            shadowTintR = -0.020f,
            shadowTintG = 0.004f,
            shadowTintB = 0.032f,
            vignette = 0.10f,
            microSharpen = 0.06f,
            swatchStartArgb = 0xFF7491AD,
            swatchEndArgb = 0xFF283748
        ),
        MasterStylePreset(
            id = ID_EMERALD,
            name = "Emerald",
            subtitle = "Rich muted foliage",
            contrast = 0.20f,
            shadowLift = 0.008f,
            highlightRollOff = 0.16f,
            saturation = 1.07f,
            vibrance = 0.12f,
            warmth = -0.05f,
            tint = -0.11f,
            shadowTintR = -0.018f,
            shadowTintG = 0.018f,
            shadowTintB = 0.006f,
            highlightTintR = 0.012f,
            highlightTintG = 0.010f,
            highlightTintB = -0.012f,
            vignette = 0.14f,
            microSharpen = 0.12f,
            swatchStartArgb = 0xFF4F876F,
            swatchEndArgb = 0xFF1D382D
        ),
        MasterStylePreset(
            id = ID_CLASSIC_MONO,
            name = "Mono",
            subtitle = "Silver-gelatin B&W",
            isMonochrome = true,
            contrast = 0.30f,
            shadowLift = 0.012f,
            highlightRollOff = 0.24f,
            monoR = 0.32f,
            monoG = 0.56f,
            monoB = 0.12f,
            highlightTintR = 0.0f,
            highlightTintG = 0.0f,
            highlightTintB = 0.0f,
            vignette = 0.18f,
            microSharpen = 0.14f,
            swatchStartArgb = 0xFFBEBEBE,
            swatchEndArgb = 0xFF1C1C1E
        ),
        MasterStylePreset(
            id = ID_WARM_FILM,
            name = "Warm Film",
            subtitle = "Analog matte roll-off",
            contrast = 0.16f,
            shadowLift = 0.042f,
            highlightRollOff = 0.28f,
            saturation = 0.94f,
            warmth = 0.24f,
            tint = 0.05f,
            shadowTintR = 0.018f,
            shadowTintG = 0.008f,
            shadowTintB = -0.016f,
            highlightTintR = 0.032f,
            highlightTintG = 0.016f,
            highlightTintB = -0.026f,
            vignette = 0.16f,
            microSharpen = 0.05f,
            swatchStartArgb = 0xFFCE9265,
            swatchEndArgb = 0xFF3F2C22
        )
    )

    fun allStyles(): List<MasterStylePreset> = builtInStyles.toList()

    fun getById(id: String?): MasterStylePreset =
        builtInStyles.firstOrNull { it.id == id } ?: builtInStyles.first()

    /**
     * Allows registering additional custom MASTER styles at runtime cleanly.
     */
    fun registerStyle(preset: MasterStylePreset) {
        val idx = builtInStyles.indexOfFirst { it.id == preset.id }
        if (idx >= 0) builtInStyles[idx] = preset else builtInStyles.add(preset)
    }

    /**
     * Pure, testable single-pixel color/tone transform matching the live GLSL shader exactly.
     * Operates on normalized sRGB values in [0, 1].
     */
    fun transformPixel(
        rIn: Float,
        gIn: Float,
        bIn: Float,
        style: MasterStylePreset,
        normX: Float = 0.5f,
        normY: Float = 0.5f
    ): FloatArray {
        var r = rIn.coerceIn(0f, 1f)
        var g = gIn.coerceIn(0f, 1f)
        var b = bIn.coerceIn(0f, 1f)

        // 1. Subtle linear white-balance warmth & green/magenta tint offset
        if (abs(style.warmth) > 1e-4f || abs(style.tint) > 1e-4f) {
            r = (r * (1f + style.warmth * 0.09f + style.tint * 0.04f)).coerceIn(0f, 1f)
            g = (g * (1f - style.tint * 0.05f)).coerceIn(0f, 1f)
            b = (b * (1f - style.warmth * 0.09f + style.tint * 0.04f)).coerceIn(0f, 1f)
        }

        // 2. Soft highlight shoulder roll-off (preserves natural highlight latitude)
        if (style.highlightRollOff > 1e-4f) {
            r = rollOffHighlight(r, style.highlightRollOff)
            g = rollOffHighlight(g, style.highlightRollOff)
            b = rollOffHighlight(b, style.highlightRollOff)
        }

        // 3. Gentle S-curve contrast (preserves smooth tonal transitions)
        if (style.contrast > 1e-4f) {
            r = sCurve(r, style.contrast)
            g = sCurve(g, style.contrast)
            b = sCurve(b, style.contrast)
        }

        // 4. Shadow toe lift (film matte floor when requested)
        if (style.shadowLift > 1e-4f) {
            val lift = style.shadowLift
            r = lift + r * (1f - lift)
            g = lift + g * (1f - lift)
            b = lift + b * (1f - lift)
        }

        val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b

        // 5. Monochrome conversion OR restrained saturation + vibrance
        if (style.isMonochrome) {
            val y = (style.monoR * r + style.monoG * g + style.monoB * b).coerceIn(0f, 1f)
            r = y
            g = y
            b = y
        } else {
            val maxC = maxOf(r, g, b)
            val minC = minOf(r, g, b)
            val currentSat = (maxC - minC)
            val vibScale = 1f + style.vibrance * (1f - currentSat)
            val satTotal = style.saturation * vibScale
            r = (luma + (r - luma) * satTotal).coerceIn(0f, 1f)
            g = (luma + (g - luma) * satTotal).coerceIn(0f, 1f)
            b = (luma + (b - luma) * satTotal).coerceIn(0f, 1f)
        }

        // 6. Subtle split-toning (shadows vs highlights)
        val shadowW = (1f - luma).pow(1.8f)
        val hiW = luma.pow(1.5f)
        r = (r + shadowW * style.shadowTintR + hiW * style.highlightTintR).coerceIn(0f, 1f)
        g = (g + shadowW * style.shadowTintG + hiW * style.highlightTintG).coerceIn(0f, 1f)
        b = (b + shadowW * style.shadowTintB + hiW * style.highlightTintB).coerceIn(0f, 1f)

        // 7. Optional optical vignette (smooth radial falloff matching natural lens physics)
        if (style.vignette > 1e-4f) {
            val dx = (normX - 0.5f) * 2f
            val dy = (normY - 0.5f) * 2f
            val d2 = (dx * dx + dy * dy).coerceIn(0f, 2f)
            val vig = (1f - style.vignette * (d2 * 0.48f)).coerceIn(0.65f, 1f)
            r *= vig
            g *= vig
            b *= vig
        }

        return floatArrayOf(r, g, b)
    }

    private fun rollOffHighlight(v: Float, strength: Float): Float {
        if (v <= 0.70f) return v
        val t = (v - 0.70f) / 0.30f
        val compressed = t / (1f + t * strength * 1.15f)
        return (0.70f + compressed * 0.30f * (1f + strength * 0.35f)).coerceIn(0f, 1f)
    }

    private fun sCurve(x: Float, strength: Float): Float {
        val v = x.coerceIn(0f, 1f)
        val s = v * v * (3f - 2f * v)
        return (v * (1f - strength) + s * strength).coerceIn(0f, 1f)
    }
}

/**
 * Dedicated MASTER mode natural image processor.
 * Architecturally completely separate from Photo mode's computational HDR/AI/beauty pipeline:
 * - Zero aggressive HDR tone mapping
 * - Zero beauty smoothing
 * - Minimal edge-gated micro-sharpening only if requested by the selected Master style
 * - Exact parity with the live GL preview shader
 */
object MasterImageProcessor {

    /**
     * Processes a minimally processed MASTER capture bitmap through the selected [MasterStylePreset].
     * Always works on a fresh mutable bitmap and never alters skin textures destructively.
     */
    fun process(source: Bitmap, style: MasterStylePreset): Bitmap {
        // Fast path: Natural identity with negligible highlight roll-off preserves raw pixels identically
        if (style.isIdentityNeutral) {
            return source.copy(Bitmap.Config.ARGB_8888, false)
        }

        val w = source.width
        val h = source.height
        val pixels = IntArray(w * h)
        source.getPixels(pixels, 0, w, 0, 0, w, h)

        val outPixels = IntArray(w * h)
        val invW = if (w > 1) 1f / (w - 1) else 0f
        val invH = if (h > 1) 1f / (h - 1) else 0f

        for (y in 0 until h) {
            val ny = y * invH
            val rowOffset = y * w
            for (x in 0 until w) {
                val c = pixels[rowOffset + x]
                val r = ((c shr 16) and 0xFF) / 255f
                val g = ((c shr 8) and 0xFF) / 255f
                val b = (c and 0xFF) / 255f
                val mapped = MasterStyleRegistry.transformPixel(r, g, b, style, x * invW, ny)
                val ri = (mapped[0] * 255f).roundToInt().coerceIn(0, 255)
                val gi = (mapped[1] * 255f).roundToInt().coerceIn(0, 255)
                val bi = (mapped[2] * 255f).roundToInt().coerceIn(0, 255)
                outPixels[rowOffset + x] = (0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi
            }
        }

        // Optional minimal natural micro-sharpen (edge-gated, no halos, skips flat sky/skin)
        if (style.microSharpen > 0.02f && w > 8 && h > 8) {
            applyGentleMicroSharpen(outPixels, w, h, style.microSharpen.coerceAtMost(0.22f))
        }

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(outPixels, 0, w, 0, 0, w, h)
        return out
    }

    private fun applyGentleMicroSharpen(pixels: IntArray, w: Int, h: Int, amount: Float) {
        val copy = pixels.clone()
        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val idx = row + x
                val c = copy[idx]
                val l = copy[idx - 1]
                val r = copy[idx + 1]
                val u = copy[idx - w]
                val d = copy[idx + w]

                val lumC = 0.299f * ((c shr 16) and 0xFF) + 0.587f * ((c shr 8) and 0xFF) + 0.114f * (c and 0xFF)
                val lumAvg = (
                    (0.299f * ((l shr 16) and 0xFF) + 0.587f * ((l shr 8) and 0xFF) + 0.114f * (l and 0xFF)) +
                        (0.299f * ((r shr 16) and 0xFF) + 0.587f * ((r shr 8) and 0xFF) + 0.114f * (r and 0xFF)) +
                        (0.299f * ((u shr 16) and 0xFF) + 0.587f * ((u shr 8) and 0xFF) + 0.114f * (u and 0xFF)) +
                        (0.299f * ((d shr 16) and 0xFF) + 0.587f * ((d shr 8) and 0xFF) + 0.114f * (d and 0xFF))
                    ) * 0.25f

                val detail = lumC - lumAvg
                // Coring threshold prevents amplifying sensor grain or creating bright edge halos
                if (abs(detail) < 3.5f || abs(detail) > 48f) continue
                val delta = (detail * amount).coerceIn(-12f, 12f)
                val ri = (((c shr 16) and 0xFF) + delta).roundToInt().coerceIn(0, 255)
                val gi = (((c shr 8) and 0xFF) + delta).roundToInt().coerceIn(0, 255)
                val bi = ((c and 0xFF) + delta).roundToInt().coerceIn(0, 255)
                pixels[idx] = (0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi
            }
        }
    }
}
