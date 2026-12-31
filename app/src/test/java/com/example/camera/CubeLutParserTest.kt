package com.example.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class CubeLutParserTest {

    @Test
    fun parseValid3DCubeWithCommentsAndDomain() {
        val cube = """
            # Sample 2x2x2 Adobe .cube LUT
            TITLE "Test Warm"
            DOMAIN_MIN 0.0 0.0 0.0
            DOMAIN_MAX 1.0 1.0 1.0
            LUT_3D_SIZE 2

            0.0 0.0 0.0
            1.0 0.0 0.0
            0.0 1.0 0.0
            1.0 1.0 0.0
            0.0 0.0 1.0
            1.0 0.0 1.0
            0.0 1.0 1.0
            1.0 1.0 1.0
        """.trimIndent()

        val result = CubeLutParser.parse(ByteArrayInputStream(cube.toByteArray()))
        assertTrue(result.isSuccess)
        val lut = result.getOrThrow()
        assertEquals(2, lut.size)
        assertEquals("Test Warm", lut.title)
        assertEquals(0f, BuiltInLuts.maxDeviationFromIdentity(lut), 1e-6f)
    }

    @Test
    fun reject1DCubeLut() {
        val cube = """
            TITLE "Invalid 1D"
            LUT_1D_SIZE 2
            0.0 0.0 0.0
            1.0 1.0 1.0
        """.trimIndent()

        val result = CubeLutParser.parse(ByteArrayInputStream(cube.toByteArray()))
        assertTrue(result.isFailure)
    }

    @Test
    fun rejectWrongEntryCount() {
        val cube = """
            LUT_3D_SIZE 2
            0.0 0.0 0.0
            1.0 0.0 0.0
        """.trimIndent()

        val result = CubeLutParser.parse(ByteArrayInputStream(cube.toByteArray()))
        assertTrue(result.isFailure)
    }

    @Test
    fun rejectMissingSizeHeader() {
        val cube = """
            0.0 0.0 0.0
            1.0 1.0 1.0
        """.trimIndent()

        val result = CubeLutParser.parse(ByteArrayInputStream(cube.toByteArray()))
        assertTrue(result.isFailure)
    }

    @Test
    fun identityLutTrilinearSamplingAndAtlasSize() {
        val idLut = BuiltInLuts.generateIdentity(size = 9)
        assertEquals(0f, BuiltInLuts.maxDeviationFromIdentity(idLut), 1e-6f)

        val sampled = idLut.sampleTrilinear(0.37f, 0.62f, 0.81f)
        assertEquals(0.37f, sampled[0], 1e-5f)
        assertEquals(0.62f, sampled[1], 1e-5f)
        assertEquals(0.81f, sampled[2], 1e-5f)

        val atlas = idLut.packTo2DAtlasRgba8()
        // 2D strip atlas layout: width = size * size, height = size, RGBA8 = 4 bytes/pixel
        assertEquals(9 * 9 * 9 * 4, atlas.remaining())
    }

    @Test
    fun oLogTo709ConversionLutRecoversMiddleGrey() {
        val lut = BuiltInLuts.generate(LutRepository.ID_OLOG_TO_709, size = 17)
        assertNotNull(lut)
        assertTrue(lut!!.isConversionLut)

        val linearMidGrey = 0.18f
        val encoded = LogColorMath.encodeOLog(linearMidGrey)
        val out = lut.sampleTrilinear(encoded, encoded, encoded)
        val expected = LogColorMath.linearToRec709(LogColorMath.softKneeToneMap(linearMidGrey))

        assertEquals(expected, out[0], 0.03f)
        assertEquals(expected, out[1], 0.03f)
        assertEquals(expected, out[2], 0.03f)
    }

    @Test
    fun lutRoutingPreventsDoubleApplicationAndBlocksCstWhenLogOff() {
        val cstPreset = LutPreset(
            id = LutRepository.ID_OLOG_TO_709,
            name = "O-Log → 709",
            category = "CST",
            isConversionLut = true,
            sourceLogProfile = LogProfile.O_LOG_SW
        )
        val lookPreset = LutPreset(
            id = LutRepository.ID_CINEMA_2383,
            name = "Cinema 2383",
            category = "Cinema",
            isConversionLut = false
        )

        // CST LUT blocked when LOG profile is OFF
        val offCst = BuiltInLuts.resolveLutRouting(
            lutEnabled = true,
            lutPreset = cstPreset,
            monitoringLutEnabled = true,
            bakedLutEnabled = true,
            activeLogProfile = LogProfile.OFF
        )
        assertFalse(offCst.first)
        assertFalse(offCst.second)

        // Monitoring-only: preview ON, encoder OFF (raw LOG preserved)
        val monitorOnly = BuiltInLuts.resolveLutRouting(
            lutEnabled = true,
            lutPreset = cstPreset,
            monitoringLutEnabled = true,
            bakedLutEnabled = false,
            activeLogProfile = LogProfile.O_LOG_SW
        )
        assertTrue(monitorOnly.first)
        assertFalse(monitorOnly.second)

        // Baked-only: preview shows the look exactly once, encoder bakes it in
        val bakedOnly = BuiltInLuts.resolveLutRouting(
            lutEnabled = true,
            lutPreset = lookPreset,
            monitoringLutEnabled = false,
            bakedLutEnabled = true,
            activeLogProfile = LogProfile.OFF
        )
        assertTrue(bakedOnly.first)
        assertTrue(bakedOnly.second)

        // Disabled LUT overrides both toggles
        val disabled = BuiltInLuts.resolveLutRouting(
            lutEnabled = false,
            lutPreset = lookPreset,
            monitoringLutEnabled = true,
            bakedLutEnabled = true,
            activeLogProfile = LogProfile.O_LOG_SW
        )
        assertFalse(disabled.first)
        assertFalse(disabled.second)
    }
}
