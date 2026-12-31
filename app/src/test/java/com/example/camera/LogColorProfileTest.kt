package com.example.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.ln

class LogColorProfileTest {

    @Test
    fun oLogMatchesPublishedFormulaAnchors() {
        val expectedZero = (0.139 * ln(0.019) + 0.614).toFloat().coerceIn(0f, 1f)
        val expectedOne = (0.139 * ln(16.019) + 0.614).toFloat().coerceIn(0f, 1f)

        assertEquals(expectedZero, LogColorMath.encodeOLog(0f), 1e-5f)
        assertEquals(expectedOne, LogColorMath.encodeOLog(1f), 1e-5f)
        // Published O-Log maps black to ~0.063 and white to ~1.0
        assertEquals(0.063f, LogColorMath.encodeOLog(0f), 0.005f)
        assertEquals(1.0f, LogColorMath.encodeOLog(1f), 0.005f)
    }

    @Test
    fun oLogIsStrictlyMonotonic() {
        var prev = -1f
        for (i in 0..100) {
            val r = i / 100f
            val enc = LogColorMath.encodeOLog(r)
            assertTrue("Expected monotonic increase at r=$r: prev=$prev enc=$enc", enc > prev)
            prev = enc
        }
    }

    @Test
    fun oLogRoundTripAccurateAcrossRange() {
        // Test linear reflectance range that stays inside [0, 1] encoded code values
        val samples = listOf(0.0f, 0.005f, 0.02f, 0.1f, 0.18f, 0.4f, 0.7f, 0.95f)
        for (r in samples) {
            val encoded = LogColorMath.encodeOLog(r)
            val decoded = LogColorMath.decodeOLog(encoded)
            assertEquals("Round-trip mismatch at linear=$r (enc=$encoded)", r, decoded, 1e-4f)
        }
    }

    @Test
    fun proLogRoundTripAndMonotonicity() {
        var prev = -1f
        for (i in 0..100) {
            val r = i / 100f
            val enc = LogColorMath.encodeProLog(r)
            assertTrue("ProLog must be non-decreasing at r=$r", enc >= prev)
            if (enc > 0f && enc < 1f) {
                val dec = LogColorMath.decodeProLog(enc)
                assertEquals("ProLog round-trip mismatch at r=$r", r, dec, 1e-4f)
            }
            prev = enc
        }
    }

    @Test
    fun rec709LinearRoundTrip() {
        for (i in 0..50) {
            val v = i / 50f
            val lin = LogColorMath.rec709ToLinear(v)
            val back = LogColorMath.linearToRec709(lin)
            assertEquals("Rec.709 round-trip mismatch at v=$v", v, back, 1e-3f)
        }
    }

    @Test
    fun rec709AndBt2020MatricesAreInverses() {
        val colors = listOf(
            floatArrayOf(1f, 0f, 0f),
            floatArrayOf(0f, 1f, 0f),
            floatArrayOf(0f, 0f, 1f),
            floatArrayOf(0.18f, 0.18f, 0.18f),
            floatArrayOf(0.75f, 0.35f, 0.22f)
        )
        for (rgb in colors) {
            val bt2020 = LogColorMath.linearRec709ToBt2020(rgb)
            val back = LogColorMath.linearBt2020ToRec709(bt2020)
            for (c in 0..2) {
                assertTrue(
                    "BT.2020 matrix round-trip error at c=$c: expected=${rgb[c]} actual=${back[c]}",
                    abs(rgb[c] - back[c]) < 1e-4f
                )
            }
        }
    }

    @Test
    fun softKneeToneMapPreservesMidtonesAndCompressesHighlights() {
        assertEquals(0.18f, LogColorMath.softKneeToneMap(0.18f), 1e-5f)
        assertEquals(0.68f, LogColorMath.softKneeToneMap(0.68f), 1e-5f)
        val high = LogColorMath.softKneeToneMap(2.0f)
        assertTrue("Highlights must be compressed below input: $high", high < 2.0f && high > 0.68f)
    }

    @Test
    fun logProfileLookupHandlesIdAndEnumName() {
        assertEquals(LogProfile.OFF, LogProfile.fromId(null))
        assertEquals(LogProfile.OFF, LogProfile.fromId("unknown"))
        assertEquals(LogProfile.O_LOG_SW, LogProfile.fromId("o_log_sw"))
        assertEquals(LogProfile.PRO_LOG, LogProfile.fromId("pro_log"))
        assertEquals(LogProfile.O_LOG_SW, LogProfile.fromStorage("O_LOG_SW"))
        assertEquals(LogProfile.PRO_LOG, LogProfile.fromStorage("pro_log"))
        assertFalse(LogProfile.OFF.isLog)
        assertTrue(LogProfile.O_LOG_SW.isLog)
        assertTrue(LogProfile.PRO_LOG.isLog)
    }
}
