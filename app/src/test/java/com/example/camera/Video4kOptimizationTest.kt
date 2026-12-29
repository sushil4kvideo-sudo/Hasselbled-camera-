package com.example.camera

import android.hardware.camera2.CaptureRequest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer

/**
 * Verifies the 4K video recording lag & sharpness optimizations without disabling or weakening
 * Noise Reduction, Sharpness, EIS+, or native 4K stream/bitrate configuration.
 */
class Video4kOptimizationTest {

    private fun readSource(relativePath: String): String {
        val candidates = listOf(
            File(relativePath),
            File("..", relativePath)
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("Could not locate source file: $relativePath")
        return file.readText()
    }

    @Test
    fun edgeModeMatchesNoiseReductionSymmetryFor4kAnd1080p() {
        val allModes = intArrayOf(
            CaptureRequest.EDGE_MODE_OFF,
            CaptureRequest.EDGE_MODE_FAST,
            CaptureRequest.EDGE_MODE_HIGH_QUALITY
        )
        // Default args preserve FAST contract
        assertEquals(
            CaptureRequest.EDGE_MODE_FAST,
            AeFpsRangeSelector.chooseBestVideoEdgeMode(allModes)
        )
        // 4K 30fps matches NR HIGH_QUALITY with EDGE HIGH_QUALITY
        assertEquals(
            CaptureRequest.EDGE_MODE_HIGH_QUALITY,
            AeFpsRangeSelector.chooseBestVideoEdgeMode(allModes, targetFps = 30, isHighRes = true)
        )
        assertEquals(
            CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY,
            AeFpsRangeSelector.chooseBestVideoNoiseReductionMode(allModes, targetFps = 30, isHighRes = true)
        )
        // 4K 60fps keeps FAST for frame pacing
        assertEquals(
            CaptureRequest.EDGE_MODE_FAST,
            AeFpsRangeSelector.chooseBestVideoEdgeMode(allModes, targetFps = 60, isHighRes = true)
        )
        // 1080p 30fps / 60fps keep FAST
        assertEquals(
            CaptureRequest.EDGE_MODE_FAST,
            AeFpsRangeSelector.chooseBestVideoEdgeMode(allModes, targetFps = 30, isHighRes = false)
        )
        assertEquals(
            CaptureRequest.EDGE_MODE_FAST,
            AeFpsRangeSelector.chooseBestVideoEdgeMode(allModes, targetFps = 60, isHighRes = false)
        )
        // Fallback when HIGH_QUALITY absent
        val fastOnly = intArrayOf(CaptureRequest.EDGE_MODE_OFF, CaptureRequest.EDGE_MODE_FAST)
        assertEquals(
            CaptureRequest.EDGE_MODE_FAST,
            AeFpsRangeSelector.chooseBestVideoEdgeMode(fastOnly, targetFps = 30, isHighRes = true)
        )
    }

    @Test
    fun yuvPlanePackerDirectPaddedCopiesRestoreSourcePositionAndLimit() {
        // Test packPlane direct -> direct with row padding & non-zero slice position
        val w = 6
        val h = 4
        val rowStride = 10
        val baseOffset = 3
        val src = ByteBuffer.allocateDirect(baseOffset + h * rowStride)
        val expected = ByteArray(w * h)
        var outIdx = 0
        for (r in 0 until h) {
            for (c in 0 until w) {
                val v = ((r * 17) + c + 1).toByte()
                src.put(baseOffset + r * rowStride + c, v)
                expected[outIdx++] = v
            }
        }
        src.position(baseOffset)
        src.limit(src.capacity() - 1)
        val savedPos = src.position()
        val savedLim = src.limit()

        val dst = ByteBuffer.allocateDirect(w * h)
        YuvPlanePacker.packPlane(
            src = src,
            planeWidth = w,
            planeHeight = h,
            rowStride = rowStride,
            pixelStride = 1,
            cropLeft = 0,
            cropTop = 0,
            dst = dst,
            rowScratch = ByteArray(rowStride)
        )
        val actual = ByteArray(dst.remaining())
        dst.get(actual)
        assertArrayEquals(expected, actual)
        assertEquals(savedPos, src.position())
        assertEquals(savedLim, src.limit())

        // Test packSemiPlanarUv direct -> direct with row padding & crop offset
        val uvW = 4
        val uvH = 3
        val uvRowBytes = uvW * 2
        val uvStride = 12
        val uvBase = 2
        val uvSrc = ByteBuffer.allocateDirect(uvBase + (uvH + 1) * uvStride)
        val expectedUv = ByteArray(uvRowBytes * uvH)
        var uvOut = 0
        for (r in 0 until uvH) {
            for (b in 0 until uvRowBytes) {
                val v = (100 + r * 11 + b).toByte()
                uvSrc.put(uvBase + (r + 1) * uvStride + 2 + b, v)
                expectedUv[uvOut++] = v
            }
        }
        uvSrc.position(uvBase)
        uvSrc.limit(uvSrc.capacity())
        val uvSavedPos = uvSrc.position()
        val uvSavedLim = uvSrc.limit()

        val uvDst = ByteBuffer.allocateDirect(uvRowBytes * uvH)
        YuvPlanePacker.packSemiPlanarUv(
            src = uvSrc,
            uvWidth = uvW,
            uvHeight = uvH,
            rowStride = uvStride,
            cropLeftUv = 1,
            cropTopUv = 1,
            dst = uvDst,
            rowScratch = ByteArray(uvStride)
        )
        val actualUv = ByteArray(uvDst.remaining())
        uvDst.get(actualUv)
        assertArrayEquals(expectedUv, actualUv)
        assertEquals(uvSavedPos, uvSrc.position())
        assertEquals(uvSavedLim, uvSrc.limit())
    }

    @Test
    fun pipelineUsesZeroTeardownHotSwapShaderOptimizationsAndHighProfileVbr() {
        val pipeline = readSource("app/src/main/java/com/example/camera/CustomVideoPipeline.kt")
        val cam2 = readSource("app/src/main/java/com/example/camera/Camera2SpecialCapture.kt")
        val engine = readSource("app/src/main/java/com/example/camera/CameraEngine.kt")

        // Zero-teardown preview <-> recording hot-swap
        assertTrue(pipeline.contains("fun transitionPreviewToRecording("))
        assertTrue(pipeline.contains("fun stop(keepPreviewAlive: Boolean = false"))
        assertTrue(pipeline.contains("private fun detachRecordingKeepPreviewAlive(): Boolean"))
        assertTrue(engine.contains("yuvVideoPipeline.transitionPreviewToRecording("))
        assertTrue(engine.contains("keepPreviewAlive = canKeepPreviewAlive"))

        // GPU shader optimizations preserving full NR + Sharpness
        assertTrue(pipeline.contains("private const val FAST_COPY_FRAGMENT_SHADER"))
        assertTrue(pipeline.contains("drawFastCopyPass("))
        assertTrue(pipeline.contains("1.44269504"))
        assertTrue(pipeline.contains("exp2("))
        assertTrue(pipeline.contains("if (uUvPackedMode == 1) {"))
        assertFalse(pipeline.contains("exp(d0 * d0 * negInv2L)"))
        assertFalse(pipeline.contains("exp(dl0 * dl0 * negInv2L)"))

        // Buffer packing, slot pool leak fix, and muxer drain tuning
        assertTrue(pipeline.contains("recycleSlot(recycled)"))
        assertFalse(pipeline.contains("freeSlotPool = recycled"))
        assertTrue(pipeline.contains("ProCamYuvMuxDrain\", Process.THREAD_PRIORITY_MORE_FAVORABLE"))
        assertTrue(pipeline.contains("while (loops < 64)"))

        // 4K encoder profile + VBR quality tuning without lowering bitrate or resolution
        assertTrue(pipeline.contains("MediaCodecInfo.CodecProfileLevel.AVCProfileHigh"))
        assertTrue(pipeline.contains("MediaCodecInfo.CodecProfileLevel.AVCLevel51"))
        assertTrue(pipeline.contains("MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR"))

        // ISP edge symmetry & idle standby thread priority
        assertTrue(cam2.contains("isHighRes = isHighRes"))
        assertTrue(cam2.contains("isHighRes = standbyIsHighRes"))
        assertTrue(cam2.contains("HandlerThread(\"ProCamInstantStandby\", Process.THREAD_PRIORITY_DEFAULT)"))
        assertTrue(cam2.contains("yuvStandbyThreadTid"))
    }
}
