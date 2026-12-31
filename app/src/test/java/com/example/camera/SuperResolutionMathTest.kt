package com.example.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class SuperResolutionMathTest {

    private fun renderSyntheticTexture(
        w: Int,
        h: Int,
        shiftX: Float = 0f,
        shiftY: Float = 0f,
        gain: Float = 1f
    ): ByteArray {
        val out = ByteArray(w * h)
        for (y in 0 until h) {
            val sy = y + shiftY
            for (x in 0 until w) {
                val sx = x + shiftX
                val v = 128.0 +
                    50.0 * sin(sx * 0.19) * cos(sy * 0.17) +
                    32.0 * sin((sx + sy) * 0.27) +
                    18.0 * cos((sx - sy * 1.1) * 0.35)
                out[y * w + x] = (v * gain).toInt().coerceIn(0, 255).toByte()
            }
        }
        return out
    }

    @Test
    fun exposureGainNormalizationMatchesBrightness() {
        val ref = ByteArray(1024) { 120.toByte() }
        val darker = ByteArray(1024) { 80.toByte() }
        val gain = SuperResMath.estimateExposureGain(ref, darker)
        assertEquals(1.5f, gain, 0.02f)

        // Clamped tightly to prevent amplifying extreme dark noise
        val veryDark = ByteArray(1024) { 10.toByte() }
        val clamped = SuperResMath.estimateExposureGain(ref, veryDark)
        assertEquals(1.55f, clamped, 1e-4f)
    }

    @Test
    fun lucasKanadeRecoversSubpixelShift() {
        val w = 96
        val h = 96
        val trueDx = 1.45f
        val trueDy = -0.65f
        val ref = renderSyntheticTexture(w, h, shiftX = 0f, shiftY = 0f)
        val cand = renderSyntheticTexture(w, h, shiftX = -trueDx, shiftY = -trueDy)

        val align = SuperResMath.alignFrameToReference(
            refY = ref,
            candY = cand,
            w = w,
            h = h,
            candGain = 1f,
            gyroSeedDx = 1f,
            gyroSeedDy = -1f
        )

        assertEquals("Subpixel dx mismatch", trueDx, align.dx, 0.25f)
        assertEquals("Subpixel dy mismatch", trueDy, align.dy, 0.25f)
        assertTrue("Expected low residual after alignment, got ${align.meanError}", align.meanError < 12f)
    }

    @Test
    fun hasSubpixelDiversityDetectsFractionalOffsets() {
        assertFalse(SuperResMath.hasSubpixelDiversity(listOf(0f to 0f)))
        assertFalse(SuperResMath.hasSubpixelDiversity(listOf(0f to 0f, 1.0f to 0.0f, 0.0f to -2.01f)))
        assertTrue(SuperResMath.hasSubpixelDiversity(listOf(0f to 0f, 0.42f to 0.15f)))
    }

    @Test
    fun deghostWeightSuppressesLargeMotionResiduals() {
        assertEquals(1.0f, SuperResMath.deghostWeight(2f, 18f), 1e-5f)
        assertEquals(0.0f, SuperResMath.deghostWeight(40f, 18f), 1e-5f)
        val mid = SuperResMath.deghostWeight(22f, 18f)
        assertTrue("Expected smooth taper between 0 and 1, got $mid", mid > 0f && mid < 1f)
    }

    @Test
    fun fuseLumaBandProducesClean2xSuperResolvedOutput() {
        val w = 48
        val h = 48
        val shifts = listOf(0f to 0f, 0.5f to 0f, 0f to 0.5f, 0.5f to 0.5f)
        val frames = shifts.map { (dx, dy) -> renderSyntheticTexture(w, h, shiftX = -dx, shiftY = -dy) }
        val alignments = shifts.map { (dx, dy) ->
            SuperResMath.AlignmentResult(
                dx = dx,
                dy = dy,
                meanError = if (dx == 0f && dy == 0f) 0f else 1.5f,
                tileFlowX = FloatArray(16) { dx },
                tileFlowY = FloatArray(16) { dy },
                tileValid = BooleanArray(16) { true },
                gridCols = 4,
                gridRows = 4
            )
        }
        val gains = floatArrayOf(1f, 1f, 1f, 1f)

        val outW = w * 2
        val outH = h * 2
        val (fused, _) = SuperResMath.fuseLumaBand(
            framesY = frames,
            inW = w,
            inH = h,
            alignments = alignments,
            gains = gains,
            outW = outW,
            outH = outH,
            outYStart = 0,
            outYEnd = outH,
            scale = 2f
        )

        assertEquals(outW * outH, fused.size)
        for (v in fused) {
            assertTrue("Fused output must be finite, got $v", v.isFinite())
            assertTrue("Fused output out of [0,255]: $v", v in 0f..255f)
        }
        // Check non-trivial contrast preserved (not flat/zeroed)
        val minV = fused.minOrNull() ?: 0f
        val maxV = fused.maxOrNull() ?: 0f
        assertTrue("Expected dynamic range > 80, got ${maxV - minV}", (maxV - minV) > 80f)
    }
}
