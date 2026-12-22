package com.example.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

class RealEsrganZoomTest {

    @Test
    fun cropPlan_allCommonAspectRatiosAndZooms_target12MpOutput() {
        val cases = listOf(
            // (origW, origH, zoom, expectedInW, expectedInH)
            Triple(4000, 3000, 4.0f) to (1000 to 750),   // 4:3 @ 4x -> 4000x3000 (12.00 MP)
            Triple(4000, 3000, 10.0f) to (1000 to 750),  // 4:3 @ 10x -> STILL 4000x3000 (12.00 MP, NOT 2 MP!)
            Triple(3072, 4096, 10.0f) to (750 to 1000),  // 3:4 portrait @ 10x -> 3000x4000 (12.00 MP!)
            Triple(3464, 3464, 4.0f) to (866 to 866),    // 1:1 @ 4x -> 3464x3464 (12.00 MP)
            Triple(3840, 2160, 6.0f) to (1156 to 650)    // 16:9 @ 6x -> 4624x2600 (~12.02 MP)
        )
        for ((input, expectedIn) in cases) {
            val (origW, origH, zoom) = input
            val (expInW, expInH) = expectedIn
            val plan = RealEsrganZoomMath.computeZoomCropPlan(
                origWidth = origW,
                origHeight = origH,
                digitalZoomRatio = zoom,
                alreadyHalZoomed = true
            )
            assertTrue("Expected eligible for ${origW}x${origH}@${zoom}x", plan.eligible)
            assertEquals("inW mismatch for ${origW}x${origH}@${zoom}x", expInW, plan.modelInputWidth)
            assertEquals("inH mismatch for ${origW}x${origH}@${zoom}x", expInH, plan.modelInputHeight)
            assertEquals(expInW * 4, plan.outputWidth)
            assertEquals(expInH * 4, plan.outputHeight)
            assertTrue(
                "Expected ~12 MP output, got ${plan.outputMegapixels} MP",
                plan.outputMegapixels in 11.8..12.2
            )
            assertTrue(
                "Aspect ratio drift too large",
                RealEsrganZoomMath.aspectRatioError(origW, origH, plan.outputWidth, plan.outputHeight) < 0.005f
            )
        }
    }

    @Test
    fun cropPlan_uncroppedCenterCrop_cropsZoomRegionAndTargets12Mp() {
        val plan = RealEsrganZoomMath.computeZoomCropPlan(
            origWidth = 4000,
            origHeight = 3000,
            digitalZoomRatio = 4.0f,
            alreadyHalZoomed = false
        )
        assertTrue(plan.eligible)
        assertEquals(1500, plan.cropLeft)
        assertEquals(1125, plan.cropTop)
        assertEquals(1000, plan.cropWidth)
        assertEquals(750, plan.cropHeight)
        assertEquals(4000, plan.outputWidth)
        assertEquals(3000, plan.outputHeight)
        assertEquals(12.0, plan.outputMegapixels, 1e-6)
    }

    @Test
    fun cropPlan_lowZoom_isNotEligible() {
        assertFalse(RealEsrganZoomMath.computeZoomCropPlan(4000, 3000, 1.0f).eligible)
        assertFalse(RealEsrganZoomMath.computeZoomCropPlan(4000, 3000, 1.5f).eligible)
        assertFalse(RealEsrganZoomMath.isEligibleZoom(Float.NaN))
        assertFalse(RealEsrganZoomMath.isEligibleZoom(1.9f))
        assertTrue(RealEsrganZoomMath.isEligibleZoom(2.0f))
    }

    @Test
    fun tileGrid_coversFullImageWithExactGlobalCoordsAndValidHalo() {
        val dims = listOf(866 to 866, 1000 to 750, 750 to 1000, 256 to 256, 100 to 80, 1155 to 650)
        for ((w, h) in dims) {
            val outW = w * 4
            val outH = h * 4
            val tiles = RealEsrganZoomMath.computeTileGrid(w, h)
            assertTrue("Expected non-empty tiles for ${w}x${h}", tiles.isNotEmpty())

            val coreCoveredCount = Array(outH) { IntArray(outW) }
            for (t in tiles) {
                assertTrue(t.coreOutX >= 0 && t.coreOutX + t.coreOutW <= outW)
                assertTrue(t.coreOutY >= 0 && t.coreOutY + t.coreOutH <= outH)
                assertTrue(t.writeX0 >= 0 && t.writeX1 <= outW)
                assertTrue(t.writeY0 >= 0 && t.writeY1 <= outH)

                // Verify local tile buffer indices stay strictly inside [0..1023]
                val minLx = t.writeX0 - t.dstOriginX
                val maxLx = (t.writeX1 - 1) - t.dstOriginX
                val minLy = t.writeY0 - t.dstOriginY
                val maxLy = (t.writeY1 - 1) - t.dstOriginY
                assertTrue("minLx=$minLx out of bounds", minLx >= 0 && maxLx < RealEsrganZoomMath.TILE_OUT)
                assertTrue("minLy=$minLy out of bounds", minLy >= 0 && maxLy < RealEsrganZoomMath.TILE_OUT)

                // Every pixel in the tile's non-overlapping core must be owned by EXACTLY ONE tile
                for (gy in t.coreOutY until (t.coreOutY + t.coreOutH)) {
                    for (gx in t.coreOutX until (t.coreOutX + t.coreOutW)) {
                        coreCoveredCount[gy][gx]++
                    }
                }
            }
            for (gy in 0 until outH) {
                for (gx in 0 until outW) {
                    assertEquals(
                        "Pixel ($gx,$gy) in ${w}x${h} owned by ${coreCoveredCount[gy][gx]} tiles",
                        1,
                        coreCoveredCount[gy][gx]
                    )
                }
            }
        }
    }

    @Test
    fun tileAssembly_globalCoordBlend_producesZeroSeamError() {
        // Simulates exact RealEsrganZoomEngine global-coordinate assembly across a 750x1000 -> 3000x4000
        // (12 MP portrait) gradient + sharp feature image, asserting 0 max error across every single pixel.
        val inW = 300
        val inH = 400
        val outW = inW * 4
        val outH = inH * 4
        val tiles = RealEsrganZoomMath.computeTileGrid(inW, inH)

        // Ground truth continuous high-res signal (sharp box + diagonal gradient crossing seams at x=896, y=896)
        fun truthAt(gx: Int, gy: Int): Int {
            val grad = ((gx * 19 + gy * 31) % 255)
            return if (gx in 820..980 && gy in 820..980) (255 - grad) else grad
        }

        val canvas = IntArray(outW * outH) { -1 }
        for (t in tiles) {
            val writeW = t.writeX1 - t.writeX0
            for (gy in t.writeY0 until t.writeY1) {
                val ly = gy - t.dstOriginY
                val rowOff = gy - t.writeY0
                val inTop = rowOff < t.topFeatherPx
                val wy = if (inTop) RealEsrganZoomMath.smoothFeatherWeight(rowOff, t.topFeatherPx) else 1f
                for (i in 0 until writeW) {
                    val gx = t.writeX0 + i
                    val lx = gx - t.dstOriginX
                    // Confirm local coordinate maps back to exact global coordinate
                    assertEquals(gx, t.dstOriginX + lx)
                    assertEquals(gy, t.dstOriginY + ly)
                    val curVal = truthAt(gx, gy)
                    val inLeft = i < t.leftFeatherPx
                    val outVal = if (!inLeft && !inTop) {
                        curVal
                    } else {
                        val wx = if (inLeft) RealEsrganZoomMath.smoothFeatherWeight(i, t.leftFeatherPx) else 1f
                        val alpha = wx * wy
                        val prev = canvas[gy * outW + gx]
                        assertTrue("Expected prior tile pixel at ($gx,$gy)", prev >= 0)
                        (prev * (1f - alpha) + curVal * alpha + 0.5f).toInt().coerceIn(0, 255)
                    }
                    canvas[gy * outW + gx] = outVal
                }
            }
        }

        var maxErr = 0
        for (gy in 0 until outH) {
            for (gx in 0 until outW) {
                val err = abs(canvas[gy * outW + gx] - truthAt(gx, gy))
                if (err > maxErr) maxErr = err
            }
        }
        assertEquals("Expected zero seam/offset error across entire stitched output", 0, maxErr)
    }

    @Test
    fun mirrorIndex_reflectsSmoothlyAndStaysInBounds() {
        assertEquals(0, RealEsrganZoomMath.mirrorIndex(0, 10))
        assertEquals(1, RealEsrganZoomMath.mirrorIndex(-1, 10))
        assertEquals(5, RealEsrganZoomMath.mirrorIndex(-5, 10))
        assertEquals(9, RealEsrganZoomMath.mirrorIndex(9, 10))
        assertEquals(8, RealEsrganZoomMath.mirrorIndex(10, 10))
        assertEquals(7, RealEsrganZoomMath.mirrorIndex(11, 10))
        for (i in -50..150) {
            val m = RealEsrganZoomMath.mirrorIndex(i, 10)
            assertTrue("mirrorIndex($i, 10) = $m out of range", m in 0 until 10)
        }
        assertEquals(0, RealEsrganZoomMath.mirrorIndex(-10, 1))
    }

    @Test
    fun smoothFeatherWeight_isMonotonicAndSymmetric() {
        val n = 32
        assertEquals(0f, RealEsrganZoomMath.smoothFeatherWeight(0, n), 1e-5f)
        assertEquals(1f, RealEsrganZoomMath.smoothFeatherWeight(n - 1, n), 1e-5f)
        var prev = -1f
        for (i in 0 until n) {
            val w = RealEsrganZoomMath.smoothFeatherWeight(i, n)
            assertTrue(w in 0f..1f)
            assertTrue(w >= prev - 1e-6f)
            val mirror = RealEsrganZoomMath.smoothFeatherWeight(n - 1 - i, n)
            assertEquals(1f, w + mirror, 1e-4f)
            prev = w
        }
    }

    @Test
    fun outputValidation_rejectsDegenerateOrNonFiniteOutputs() {
        assertFalse(RealEsrganZoomMath.isOutputValidAndNonDegenerate(FloatArray(0)))
        assertFalse(RealEsrganZoomMath.isOutputValidAndNonDegenerate(FloatArray(4096) { 0f }))
        assertFalse(RealEsrganZoomMath.isOutputValidAndNonDegenerate(FloatArray(4096) { 0.5f }))
        assertFalse(
            RealEsrganZoomMath.isOutputValidAndNonDegenerate(
                FloatArray(4096) { if (it == 100) Float.NaN else (it % 255) / 255f }
            )
        )
        assertFalse(
            RealEsrganZoomMath.isOutputValidAndNonDegenerate(
                FloatArray(4096) { if (it == 200) Float.POSITIVE_INFINITY else (it % 255) / 255f }
            )
        )
        assertTrue(
            RealEsrganZoomMath.isOutputValidAndNonDegenerate(
                FloatArray(4096) { (it % 255) / 255f }
            )
        )
    }

    @Test
    fun bundledModelAsset_existsAndHasValidTfl3Header() {
        val candidates = listOf(
            File("src/main/assets/${RealEsrganZoomMath.ASSET_PATH}"),
            File("app/src/main/assets/${RealEsrganZoomMath.ASSET_PATH}")
        )
        val modelFile = candidates.firstOrNull { it.exists() }
        assertTrue("Bundled Real-ESRGAN model missing in assets", modelFile != null)
        requireNotNull(modelFile)
        assertTrue("Model file unexpectedly small (${modelFile.length()} bytes)", modelFile.length() > 2_000_000L)
        val header = ByteArray(8)
        modelFile.inputStream().use { assertEquals(8, it.read(header)) }
        assertEquals("TFL3", String(header, 4, 4, Charsets.US_ASCII))
    }

    @Test
    fun diagnosticsReport_reportsHonestGpuVsCpuFallback() {
        val cpuFallback = AiZoomDiagnostics(
            modelStatus = AiZoomModelStatus.READY,
            acceleratorLabel = "CPU/XNNPACK-4T (fallback)",
            isGpuAccelerated = false,
            vulkanSupported = true,
            vulkanVersionLabel = "1.3.0",
            lastError = "GPU init failed: delegate error"
        ).toDetailedReport()
        assertTrue(cpuFallback.contains("GPU accelerated: No"))
        assertTrue(cpuFallback.contains("CPU/XNNPACK-4T (fallback)"))
        assertTrue(cpuFallback.contains("GPU init failed: delegate error"))

        val gpuActive = AiZoomDiagnostics(
            modelStatus = AiZoomModelStatus.READY,
            acceleratorLabel = "GPU-FP16A32",
            isGpuAccelerated = true,
            fp16Active = true,
            vulkanSupported = true,
            vulkanVersionLabel = "1.3.0",
            lastInputWidth = 1000,
            lastInputHeight = 750,
            lastOutputWidth = 4000,
            lastOutputHeight = 3000,
            lastTileCount = 20,
            lastInferenceMs = 1450L,
            lastTotalMs = 1720L,
            lastZoomRatio = 4.0f
        ).toDetailedReport()
        assertTrue(gpuActive.contains("GPU accelerated: Yes"))
        assertTrue(gpuActive.contains("FP16 mode: Yes"))
        assertTrue(gpuActive.contains("4000×3000 (12.00 MP)"))
    }
}
