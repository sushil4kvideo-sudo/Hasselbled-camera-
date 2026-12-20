package com.example.camera

import android.content.Context
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Metadata describing a built-in or user-imported 3D `.cube` LUT preset.
 */
data class LutPreset(
    val id: String,
    val name: String,
    val category: String,
    val isCustom: Boolean = false,
    val isConversionLut: Boolean = false,
    val sourceLogProfile: LogProfile? = null,
    val description: String = "",
    val size: Int = 17,
    val filePath: String? = null
)

/**
 * Decoded 3D LUT cube data stored in standard `.cube` R-fastest order:
 * index(r, g, b) = (b * size * size + g * size + r) * 3
 */
class Lut3DData(
    val size: Int,
    val title: String,
    val rgbData: FloatArray,
    val domainMin: FloatArray = floatArrayOf(0f, 0f, 0f),
    val domainMax: FloatArray = floatArrayOf(1f, 1f, 1f),
    val isConversionLut: Boolean = false
) {
    init {
        require(size in 2..65) { "Unsupported 3D LUT size: $size (expected 2..65)" }
        require(rgbData.size == size * size * size * 3) {
            "LUT data length mismatch: expected ${size * size * size * 3}, got ${rgbData.size}"
        }
    }

    /**
     * Exact CPU trilinear interpolation mirroring the GPU fragment shader.
     */
    fun sampleTrilinear(rIn: Float, gIn: Float, bIn: Float): FloatArray {
        val rn = ((rIn - domainMin[0]) / (domainMax[0] - domainMin[0]).coerceAtLeast(1e-5f)).coerceIn(0f, 1f)
        val gn = ((gIn - domainMin[1]) / (domainMax[1] - domainMin[1]).coerceAtLeast(1e-5f)).coerceIn(0f, 1f)
        val bn = ((bIn - domainMin[2]) / (domainMax[2] - domainMin[2]).coerceAtLeast(1e-5f)).coerceIn(0f, 1f)

        val maxIdx = (size - 1).toFloat()
        val rx = rn * maxIdx
        val gx = gn * maxIdx
        val bx = bn * maxIdx

        val r0 = floor(rx).toInt().coerceIn(0, size - 1)
        val g0 = floor(gx).toInt().coerceIn(0, size - 1)
        val b0 = floor(bx).toInt().coerceIn(0, size - 1)
        val r1 = (r0 + 1).coerceAtMost(size - 1)
        val g1 = (g0 + 1).coerceAtMost(size - 1)
        val b1 = (b0 + 1).coerceAtMost(size - 1)

        val fr = rx - r0
        val fg = gx - g0
        val fb = bx - b0

        val out = FloatArray(3)
        for (c in 0..2) {
            val c000 = at(r0, g0, b0, c)
            val c100 = at(r1, g0, b0, c)
            val c010 = at(r0, g1, b0, c)
            val c110 = at(r1, g1, b0, c)
            val c001 = at(r0, g0, b1, c)
            val c101 = at(r1, g0, b1, c)
            val c011 = at(r0, g1, b1, c)
            val c111 = at(r1, g1, b1, c)

            val c00 = c000 + (c100 - c000) * fr
            val c10 = c010 + (c110 - c010) * fr
            val c01 = c001 + (c101 - c001) * fr
            val c11 = c011 + (c111 - c011) * fr

            val c0 = c00 + (c10 - c00) * fg
            val c1 = c01 + (c11 - c01) * fg

            out[c] = (c0 + (c1 - c0) * fb).coerceIn(0f, 1f)
        }
        return out
    }

    private fun at(r: Int, g: Int, b: Int, channel: Int): Float =
        rgbData[((b * size + g) * size + r) * 3 + channel]

    /**
     * Packs the 3D LUT into a universal 2D strip RGBA8 ByteBuffer (width = size * size, height = size)
     * compatible with EVERY OpenGL ES 2.0 / 3.0 GPU without requiring OES_texture_3D.
     *
     * Layout:
     *   texX = b * size + r   (0 .. size*size - 1)
     *   texY = g              (0 .. size - 1)
     *
     * Shader performs exact trilinear interpolation by linearly sampling slice b0 and slice b1
     * and mixing by fract(b * (size - 1)).
     */
    fun packTo2DAtlasRgba8(): ByteBuffer {
        val w = size * size
        val h = size
        val buf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        for (g in 0 until size) {
            for (b in 0 until size) {
                for (r in 0 until size) {
                    val idx = ((b * size + g) * size + r) * 3
                    val rv = (rgbData[idx].coerceIn(0f, 1f) * 255f).roundToInt().toByte()
                    val gv = (rgbData[idx + 1].coerceIn(0f, 1f) * 255f).roundToInt().toByte()
                    val bv = (rgbData[idx + 2].coerceIn(0f, 1f) * 255f).roundToInt().toByte()
                    buf.put(rv)
                    buf.put(gv)
                    buf.put(bv)
                    buf.put(255.toByte())
                }
            }
        }
        buf.flip()
        return buf
    }
}

/**
 * Strict, compliant Adobe/Resolve `.cube` 3D LUT parser.
 * Supports TITLE, LUT_3D_SIZE, DOMAIN_MIN, DOMAIN_MAX, comments (`#`), and CRLF/LF.
 */
object CubeLutParser {
    fun parse(inputStream: InputStream, fallbackTitle: String = "Custom LUT"): Result<Lut3DData> =
        runCatching {
            val reader = BufferedReader(InputStreamReader(inputStream))
            var title = fallbackTitle
            var size = 0
            val domainMin = floatArrayOf(0f, 0f, 0f)
            val domainMax = floatArrayOf(1f, 1f, 1f)
            val values = ArrayList<Float>(17 * 17 * 17 * 3)

            var lineNum = 0
            while (true) {
                val raw = reader.readLine() ?: break
                lineNum++
                val commentStripped = raw.substringBefore('#').trim()
                if (commentStripped.isEmpty()) continue

                val tokens = commentStripped.split(Regex("\\s+"))
                when (tokens[0].uppercase()) {
                    "TITLE" -> {
                        title = commentStripped.substringAfter(' ').trim().trim('"')
                            .ifEmpty { fallbackTitle }
                    }
                    "LUT_3D_SIZE" -> {
                        val parsed = tokens.getOrNull(1)?.toIntOrNull()
                            ?: throw IllegalArgumentException("Invalid LUT_3D_SIZE at line $lineNum")
                        require(parsed in 2..65) { "LUT_3D_SIZE $parsed out of supported range (2..65)" }
                        size = parsed
                    }
                    "LUT_1D_SIZE" -> {
                        throw IllegalArgumentException("1D .cube LUTs are not supported; please import a 3D .cube LUT")
                    }
                    "DOMAIN_MIN" -> {
                        if (tokens.size >= 4) {
                            domainMin[0] = tokens[1].toFloatOrNull() ?: 0f
                            domainMin[1] = tokens[2].toFloatOrNull() ?: 0f
                            domainMin[2] = tokens[3].toFloatOrNull() ?: 0f
                        }
                    }
                    "DOMAIN_MAX" -> {
                        if (tokens.size >= 4) {
                            domainMax[0] = tokens[1].toFloatOrNull() ?: 1f
                            domainMax[1] = tokens[2].toFloatOrNull() ?: 1f
                            domainMax[2] = tokens[3].toFloatOrNull() ?: 1f
                        }
                    }
                    else -> {
                        if (tokens.size == 3) {
                            val r = tokens[0].toFloatOrNull()
                            val g = tokens[1].toFloatOrNull()
                            val b = tokens[2].toFloatOrNull()
                            if (r != null && g != null && b != null && r.isFinite() && g.isFinite() && b.isFinite()) {
                                values.add(r)
                                values.add(g)
                                values.add(b)
                            } else {
                                throw IllegalArgumentException("Invalid LUT triplet at line $lineNum: $commentStripped")
                            }
                        }
                    }
                }
            }

            if (size == 0) {
                throw IllegalArgumentException("Missing LUT_3D_SIZE header in .cube file")
            }
            val expectedFloats = size * size * size * 3
            if (values.size != expectedFloats) {
                throw IllegalArgumentException(
                    "LUT data count mismatch: expected ${expectedFloats / 3} RGB rows for size $size, found ${values.size / 3}"
                )
            }

            val arr = FloatArray(expectedFloats)
            for (i in arr.indices) arr[i] = values[i]

            Lut3DData(
                size = size,
                title = title,
                rgbData = arr,
                domainMin = domainMin,
                domainMax = domainMax,
                isConversionLut = false
            )
        }
}

/**
 * Built-in procedural professional 3D LUT generator & custom `.cube` file repository.
 */
class LutRepository(private val context: Context) {
    private val tag = "[LUT_ENGINE]"
    private val customLutDir: File = File(context.filesDir, "luts").apply { mkdirs() }
    private val cache = mutableMapOf<String, Lut3DData>()

    val builtInPresets: List<LutPreset> = listOf(
        LutPreset(
            id = ID_OLOG_TO_709,
            name = "O-Log → 709",
            category = "CST",
            isConversionLut = true,
            sourceLogProfile = LogProfile.O_LOG_SW,
            description = "Converts OPPO O-Log curve back to natural Rec.709",
            size = 17
        ),
        LutPreset(
            id = ID_PROLOG_TO_709,
            name = "ProLog → 709",
            category = "CST",
            isConversionLut = true,
            sourceLogProfile = LogProfile.PRO_LOG,
            description = "Converts Pro Log footage to balanced Rec.709",
            size = 17
        ),
        LutPreset(
            id = ID_NATURAL_COLOR,
            name = "Natural",
            category = "Color",
            description = "Clean neutral skin tones with refined contrast",
            size = 17
        ),
        LutPreset(
            id = ID_REC709_CLEAN,
            name = "Rec.709",
            category = "Color",
            description = "Standard broadcast Rec.709 contrast curve",
            size = 17
        ),
        LutPreset(
            id = ID_CINEMA_2383,
            name = "Cinema 2383",
            category = "Cinema",
            description = "Warm highlights, cool deep shadows, filmic shoulder",
            size = 17
        ),
        LutPreset(
            id = ID_MATTE_FILM,
            name = "Matte Film",
            category = "Cinema",
            description = "Soft lifted shadow floor with analog highlight roll-off",
            size = 17
        ),
        LutPreset(
            id = ID_SILVER_MONO,
            name = "Silver Mono",
            category = "B&W",
            description = "Classic silver-gelatin monochrome tonality",
            size = 17
        )
    )

    fun listAllPresets(): List<LutPreset> {
        val custom = customLutDir.listFiles { f -> f.isFile && f.extension.equals("cube", ignoreCase = true) }
            ?.sortedBy { it.name.lowercase() }
            ?.map { file ->
                LutPreset(
                    id = "custom:${file.name}",
                    name = file.nameWithoutExtension.replace('_', ' ').take(20),
                    category = "Custom",
                    isCustom = true,
                    description = "Imported .cube LUT",
                    filePath = file.absolutePath
                )
            }.orEmpty()
        return builtInPresets + custom
    }

    fun getPresetById(id: String): LutPreset? =
        listAllPresets().firstOrNull { it.id == id }

    fun loadLutSync(id: String): Lut3DData? {
        cache[id]?.let { return it }
        val builtIn = BuiltInLuts.generate(id)
        if (builtIn != null) {
            cache[id] = builtIn
            return builtIn
        }
        if (id.startsWith("custom:")) {
            val fileName = id.removePrefix("custom:")
            // Path traversal protection: strictly keep inside customLutDir
            val file = File(customLutDir, File(fileName).name)
            if (file.exists() && file.parentFile?.canonicalPath == customLutDir.canonicalPath) {
                val parsed = runCatching {
                    file.inputStream().use { CubeLutParser.parse(it, file.nameWithoutExtension).getOrThrow() }
                }.onFailure {
                    Log.e(tag, "Failed loading custom LUT ${file.name}", it)
                }.getOrNull()
                if (parsed != null) {
                    cache[id] = parsed
                    return parsed
                }
            }
        }
        return null
    }

    suspend fun importCubeLut(uri: Uri, suggestedName: String? = null): Result<LutPreset> =
        withContext(Dispatchers.IO) {
            runCatching {
                val rawBytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IllegalStateException("Cannot open selected .cube file")

                // Validate strictly BEFORE saving to internal storage
                val parsed = CubeLutParser.parse(
                    rawBytes.inputStream(),
                    suggestedName?.substringBeforeLast('.') ?: "Custom"
                ).getOrThrow()

                val safeBase = (suggestedName?.substringBeforeLast('.') ?: parsed.title)
                    .replace(Regex("[^a-zA-Z0-9_-]"), "_")
                    .trim('_')
                    .ifEmpty { "custom_lut" }
                    .take(36)
                var dest = File(customLutDir, "$safeBase.cube")
                var counter = 1
                while (dest.exists()) {
                    dest = File(customLutDir, "${safeBase}_$counter.cube")
                    counter++
                }
                dest.writeBytes(rawBytes)
                val id = "custom:${dest.name}"
                cache[id] = parsed
                Log.i(tag, "Imported custom 3D LUT '${parsed.title}' size=${parsed.size}^3 -> ${dest.name}")
                LutPreset(
                    id = id,
                    name = parsed.title.take(20),
                    category = "Custom",
                    isCustom = true,
                    description = "Imported ${parsed.size}³ .cube LUT",
                    size = parsed.size,
                    filePath = dest.absolutePath
                )
            }
        }

    fun deleteCustomLut(id: String): Boolean {
        if (!id.startsWith("custom:")) return false
        val fileName = File(id.removePrefix("custom:")).name
        val file = File(customLutDir, fileName)
        cache.remove(id)
        return file.exists() && file.delete()
    }

    companion object {
        const val ID_OLOG_TO_709 = "builtin:olog_to_709"
        const val ID_PROLOG_TO_709 = "builtin:prolog_to_709"
        const val ID_NATURAL_COLOR = "builtin:natural_color"
        const val ID_REC709_CLEAN = "builtin:rec709_clean"
        const val ID_CINEMA_2383 = "builtin:cinema_2383"
        const val ID_MATTE_FILM = "builtin:matte_film"
        const val ID_SILVER_MONO = "builtin:silver_mono"
    }
}

/**
 * Deterministic generator producing genuine 3D RGB cube LUT data for all built-in presets.
 */
object BuiltInLuts {
    fun generate(id: String, size: Int = 17): Lut3DData? = when (id) {
        LutRepository.ID_OLOG_TO_709 -> buildCube(size, "O-Log to Rec.709", isConversion = true) { r, g, b ->
            // Invert official OPPO O-Log -> scene linear -> soft-knee tone map -> Rec.709
            val lr = LogColorMath.softKneeToneMap(LogColorMath.decodeOLog(r))
            val lg = LogColorMath.softKneeToneMap(LogColorMath.decodeOLog(g))
            val lb = LogColorMath.softKneeToneMap(LogColorMath.decodeOLog(b))
            val satBoost = applySaturation(lr, lg, lb, 1.06f)
            floatArrayOf(
                LogColorMath.linearToRec709(satBoost[0]),
                LogColorMath.linearToRec709(satBoost[1]),
                LogColorMath.linearToRec709(satBoost[2])
            )
        }

        LutRepository.ID_PROLOG_TO_709 -> buildCube(size, "ProLog to Rec.709", isConversion = true) { r, g, b ->
            val lr = LogColorMath.softKneeToneMap(LogColorMath.decodeProLog(r))
            val lg = LogColorMath.softKneeToneMap(LogColorMath.decodeProLog(g))
            val lb = LogColorMath.softKneeToneMap(LogColorMath.decodeProLog(b))
            val satBoost = applySaturation(lr, lg, lb, 1.05f)
            floatArrayOf(
                LogColorMath.linearToRec709(satBoost[0]),
                LogColorMath.linearToRec709(satBoost[1]),
                LogColorMath.linearToRec709(satBoost[2])
            )
        }

        LutRepository.ID_NATURAL_COLOR -> buildCube(size, "Natural Color") { r, g, b ->
            // Clean natural medium-format inspired neutral curve: gentle S-curve, restrained greens
            val rr = sCurve(r, 0.14f)
            val gg = sCurve(g, 0.12f)
            val bb = sCurve(b, 0.13f)
            val luma = 0.2126f * rr + 0.7152f * gg + 0.0722f * bb
            // Slightly calm overly electric yellows/greens while preserving skin warmth
            val outR = luma + (rr - luma) * 1.04f
            val outG = luma + (gg - luma) * 0.96f
            val outB = luma + (bb - luma) * 1.01f
            floatArrayOf(outR, outG, outB)
        }

        LutRepository.ID_REC709_CLEAN -> buildCube(size, "Rec.709 Clean") { r, g, b ->
            val rr = sCurve(r, 0.20f)
            val gg = sCurve(g, 0.20f)
            val bb = sCurve(b, 0.20f)
            applySaturation(rr, gg, bb, 1.08f)
        }

        LutRepository.ID_CINEMA_2383 -> buildCube(size, "Cinema 2383") { r, g, b ->
            // Classic print-film inspired split toning: cool shadows, warm creamy highlights
            val cr = sCurve(r, 0.28f)
            val cg = sCurve(g, 0.25f)
            val cb = sCurve(b, 0.24f)
            val luma = 0.2126f * cr + 0.7152f * cg + 0.0722f * cb
            val shadowW = (1f - luma).pow(2.0f)
            val hiW = luma.pow(1.6f)
            val tr = cr - shadowW * 0.045f + hiW * 0.055f
            val tg = cg + shadowW * 0.008f + hiW * 0.018f
            val tb = cb + shadowW * 0.052f - hiW * 0.060f
            val sat = applySaturation(tr, tg, tb, 1.05f)
            // Soft filmic shadow floor and highlight shoulder
            floatArrayOf(
                0.025f + sat[0] * 0.945f,
                0.024f + sat[1] * 0.945f,
                0.028f + sat[2] * 0.940f
            )
        }

        LutRepository.ID_MATTE_FILM -> buildCube(size, "Matte Film") { r, g, b ->
            val cr = sCurve(r, 0.16f)
            val cg = sCurve(g, 0.15f)
            val cb = sCurve(b, 0.14f)
            val sat = applySaturation(cr, cg, cb, 0.86f)
            // Lifted blacks & gentle analog shoulder
            floatArrayOf(
                0.060f + sat[0] * 0.865f + (sat[0] * 0.02f),
                0.058f + sat[1] * 0.860f,
                0.062f + sat[2] * 0.845f
            )
        }

        LutRepository.ID_SILVER_MONO -> buildCube(size, "Silver Mono") { r, g, b ->
            val y = 0.299f * r + 0.587f * g + 0.114f * b
            val toned = sCurve(y, 0.30f)
            // Subtle warm selenium-silver print undertone
            floatArrayOf(
                toned * 1.015f,
                toned * 1.005f,
                toned * 0.980f
            )
        }

        else -> null
    }

    fun generateIdentity(size: Int = 17): Lut3DData = buildCube(size, "Identity") { r, g, b ->
        floatArrayOf(r, g, b)
    }

    private fun buildCube(
        size: Int,
        title: String,
        isConversion: Boolean = false,
        fn: (Float, Float, Float) -> FloatArray
    ): Lut3DData {
        val data = FloatArray(size * size * size * 3)
        val denom = (size - 1).toFloat()
        var idx = 0
        for (b in 0 until size) {
            val bf = b / denom
            for (g in 0 until size) {
                val gf = g / denom
                for (r in 0 until size) {
                    val rf = r / denom
                    val out = fn(rf, gf, bf)
                    data[idx++] = out[0].coerceIn(0f, 1f)
                    data[idx++] = out[1].coerceIn(0f, 1f)
                    data[idx++] = out[2].coerceIn(0f, 1f)
                }
            }
        }
        return Lut3DData(size = size, title = title, rgbData = data, isConversionLut = isConversion)
    }

    private fun sCurve(x: Float, strength: Float): Float {
        val v = x.coerceIn(0f, 1f)
        val s = v * v * (3f - 2f * v)
        return (v * (1f - strength) + s * strength).coerceIn(0f, 1f)
    }

    private fun applySaturation(r: Float, g: Float, b: Float, sat: Float): FloatArray {
        val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b
        return floatArrayOf(
            (luma + (r - luma) * sat).coerceIn(0f, 1f),
            (luma + (g - luma) * sat).coerceIn(0f, 1f),
            (luma + (b - luma) * sat).coerceIn(0f, 1f)
        )
    }

    /**
     * Guard helper preventing double LUT conversion (e.g., applying an O-Log -> Rec.709 CST
     * onto already display-referred Rec.709 footage).
     */
    fun shouldApplyLut(
        lutEnabled: Boolean,
        lutPreset: LutPreset?,
        activeLogProfile: LogProfile
    ): Boolean {
        if (!lutEnabled || lutPreset == null) return false
        if (lutPreset.isConversionLut && !activeLogProfile.isLog) return false
        return true
    }

    /**
     * Ensures LUT data can never be applied twice between monitoring preview and encoder output:
     * - Encoder applies LUT ONLY when [bakedLutEnabled] is true.
     * - Live preview applies LUT when [monitoringLutEnabled] OR [bakedLutEnabled] is true
     *   (exactly once in the preview shader so the operator accurately judges the image).
     */
    fun resolveLutRouting(
        lutEnabled: Boolean,
        lutPreset: LutPreset?,
        monitoringLutEnabled: Boolean,
        bakedLutEnabled: Boolean,
        activeLogProfile: LogProfile
    ): Pair<Boolean, Boolean> {
        val allowed = shouldApplyLut(lutEnabled, lutPreset, activeLogProfile)
        if (!allowed) return false to false
        val applyToEncoder = bakedLutEnabled
        val applyToPreview = monitoringLutEnabled || bakedLutEnabled
        return applyToPreview to applyToEncoder
    }

    /**
     * Quick check for whether a LUT matches identity within epsilon (used by tests & diagnostics).
     */
    fun maxDeviationFromIdentity(lut: Lut3DData): Float {
        var maxDev = 0f
        val denom = (lut.size - 1).toFloat()
        for (b in 0 until lut.size) {
            for (g in 0 until lut.size) {
                for (r in 0 until lut.size) {
                    val idx = ((b * lut.size + g) * lut.size + r) * 3
                    maxDev = maxOf(
                        maxDev,
                        abs(lut.rgbData[idx] - r / denom),
                        abs(lut.rgbData[idx + 1] - g / denom),
                        abs(lut.rgbData[idx + 2] - b / denom)
                    )
                }
            }
        }
        return maxDev
    }
}
