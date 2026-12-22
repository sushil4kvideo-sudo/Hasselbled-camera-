package com.example.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RealEsrganZoomTest {

    @Test
    fun cropPlan_fourTimesZoomOn12Mp_yields075MpTo12MpExactAspect() {
        val halPlan = RealEsrganZoomMath.computeZoomCropPlan(
            origWidth = 4000,
            origHeight = 3000,
            digitalZoomRatio = 4.0f,
            alreadyHalZoomed = true
        )
        assertTrue(halPlan.eligible)
        assertEquals(0, halPlan.cropLeft)
        assertEquals(0, halPlan.cropTop)
        assertEquals(1000, halPlan.modelInputWidth)
        assertEquals(750, halPlan.modelInputHeight)
        assertEquals(4000, halPlan.outputWidth)
        assertEquals(3000, halPlan.outputHeight)
        assertEquals(0.75, halPlan.inputMegapixels, 1e-6)
        assertEquals(12.0, halPlan.outputMegapixels, 1e-6)
        assertEquals(0f, RealEsrganZoomMath.aspectRatioError(1000, 750, halPlan.outputWidth, halPlan.outputHeight), 1e-6f)

        val directPlan = RealEsrganZoomMath.computeZoomCropPlan(
            origWidth = 4000,
            origHeight = 3000,
            digitalZoomRatio = 4.0f,
            alreadyHalZoomed = false
        )
        assertTrue(directPlan.eligible)
        assertEquals(1500, directPlan.cropLeft)
        assertEquals(1125, directPlan.cropTop)
        assertEquals(1000, directPlan.cropWidth)
        assertEquals(750, directPlan.cropHeight)
        assertEquals(4000, directPlan.outputWidth)
        assertEquals(3000, directPlan.outputHeight)
    }

    @Test
    fun cropPlan_square866Input_yields3464Exact16xPixels() {
        val plan = RealEsrganZoomMath.computeZoomCropPlan(
            origWidth = 3464,
            origHeight = 3464,
            digitalZoomRatio = 4.0f,
            alreadyHalZoomed = true
        )
        assertTrue(plan.eligible)
        assertEquals(866, plan.modelInputWidth)
        assertEquals(866, plan.modelInputHeight)
        assertEquals(3464, plan.outputWidth)
        assertEquals(3464, plan.outputHeight)
        assertEquals(16L * plan.modelInputWidth * plan.modelInputHeight, plan.outputWidth.toLong() * plan.outputHeight.toLong())
    }

    @Test
    fun cropPlan_lowZoom_isNotEligible() {
        val plan1x = RealEsrganZoomMath.computeZoomCropPlan(4000, 3000, 1.0f)
        val plan15x = RealEsrganZoomMath.computeZoomCropPlan(4000, 3000, 1.5f)
        assertFalse(plan1x.eligible)
        assertFalse(plan15x.eligible)
        assertFalse(RealEsrganZoomMath.isEligibleZoom(Float.NaN))
        assertFalse(RealEsrganZoomMath.isEligibleZoom(1.9f))
        assertTrue(RealEsrganZoomMath.isEligibleZoom(2.0f))
    }

    @Test
    fun cropPlan_highZoomAndMemoryCap_preservesAspectRatio() {
        val plan10x = RealEsrganZoomMath.computeZoomCropPlan(
            origWidth = 4000,
            origHeight = 3000,
            digitalZoomRatio = 10.0f,
            alreadyHalZoomed = false
        )
        assertTrue(plan10x.eligible)
        assertEquals(400, plan10x.modelInputWidth)
        assertEquals(300, plan10x.modelInputHeight)
        assertEquals(1600, plan10x.outputWidth)
        assertEquals(1200, plan10x.outputHeight)

        // Force memory cap (e.g., 128 MB heap class allows 16 MP output -> 1 MP input) on huge 200 MP 2x shot
        val capped = RealEsrganZoomMath.computeZoomCropPlan(
            origWidth = 16000,
            origHeight = 12000,
            digitalZoomRatio = 2.0f,
            alreadyHalZoomed = true,
            maxOutputPixels = RealEsrganZoomMath.maxOutputPixelsForMemoryClass(128)
        )
        assertTrue(capped.eligible)
        assertTrue(capped.outputWidth.toLong() * capped.outputHeight.toLong() <= 16_500_000L)
        assertTrue(RealEsrganZoomMath.aspectRatioError(16000, 12000, capped.outputWidth, capped.outputHeight) < 0.005f)
    }

    @Test
    fun tileGrid_coversFullImageWithZeroGapsAndValidOverlap() {
        val dims = listOf(866 to 866, 1000 to 750, 256 to 256, 100 to 80, 1600 to 1200)
        for ((w, h) in dims) {
            val tiles = RealEsrganZoomMath.computeTileGrid(w, h)
            assertTrue("Expected non-empty tiles for ${w}x${h}", tiles.isNotEmpty())

            // Verify every single output row & column coordinate is covered cleanly
            val coveredX = BooleanArray(w)
            val coveredY = BooleanArray(h)
            for (t in tiles) {
                assertTrue(t.srcX >= 0 && t.srcX + t.validInW <= w)
                assertTrue(t.srcY >= 0 && t.srcY + t.validInH <= h)
                assertEquals(t.srcX * 4, t.dstX)
                assertEquals(t.srcY * 4, t.dstY)
                assertEquals(t.validInW * 4, t.validOutW)
                assertEquals(t.validInH * 4, t.validOutH)
                for (x in t.srcX until (t.srcX + t.validInW)) coveredX[x] = true
                for (y in t.srcY until (t.srcY + t.validInH)) coveredY[y] = true
            }
            assertTrue("Gap in X coverage for ${w}x${h}", coveredX.all { it })
            assertTrue("Gap in Y coverage for ${w}x${h}", coveredY.all { it })

            // Verify adjacent tiles in the same row overlap by >= OVERLAP_IN
            val byRow = tiles.groupBy { it.row }
            for ((_, rowTiles) in byRow) {
                val sorted = rowTiles.sortedBy { it.col }
                for (i in 1 until sorted.size) {
                    val ov = RealEsrganZoomMath.computeOverlapWidth(
                        sorted[i - 1].srcX,
                        sorted[i - 1].validInW,
                        sorted[i].srcX
                    )
                    assertTrue("Insufficient H overlap ($ov px) for ${w}x${h}", ov >= RealEsrganZoomMath.OVERLAP_IN)
                }
            }
            // Verify adjacent tiles in the same column overlap by >= OVERLAP_IN
            val byCol = tiles.groupBy { it.col }
            for ((_, colTiles) in byCol) {
                val sorted = colTiles.sortedBy { it.row }
                for (i in 1 until sorted.size) {
                    val ov = RealEsrganZoomMath.computeOverlapWidth(
                        sorted[i - 1].srcY,
                        sorted[i - 1].validInH,
                        sorted[i].srcY
                    )
                    assertTrue("Insufficient V overlap ($ov px) for ${w}x${h}", ov >= RealEsrganZoomMath.OVERLAP_IN)
                }
            }
        }
    }

    @Test
    fun smoothFeatherWeight_isMonotonicAndSymmetric() {
        val n = 64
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
