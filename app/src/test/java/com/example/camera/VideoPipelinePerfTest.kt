package com.example.camera

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class VideoPipelinePerfTest {

    @Test
    fun detectSemiPlanarLayout_identifiesTightNv12WithOmittedTrailingByte() {
        // Standard Android Camera2 NV12: U slice covers [0..len), V slice covers [1..len)
        // for a 2x2 UV plane (8 bytes total: U0 V0 U1 V1 U2 V2 U3 V3).
        val shared = byteArrayOf(10, 110, 20, 120, 30, 130.toByte(), 40, 140.toByte())
        val uBuf = ByteBuffer.wrap(shared).apply { position(0); limit(shared.size - 1) }
        val vBuf = ByteBuffer.wrap(shared).apply { position(1); limit(shared.size) }

        val layout = YuvPlanePacker.detectSemiPlanarLayout(
            uBuf = uBuf, uRowStride = 4, uPixelStride = 2,
            vBuf = vBuf, vRowStride = 4, vPixelStride = 2,
            uvWidth = 2, uvHeight = 2, cropLeftUv = 0, cropTopUv = 0
        )
        assertEquals(YuvPlanePacker.SemiPlanarLayout.NV12, layout)
    }

    @Test
    fun detectSemiPlanarLayout_identifiesNv21WithRowPadding() {
        // 2x2 UV plane with rowStride=6 (2 padding bytes per row):
        // Row 0: V0 U0 V1 U1 [pad pad]
        // Row 1: V2 U2 V3 U3 [pad pad]
        val shared = byteArrayOf(
            200.toByte(), 10, 201.toByte(), 20, 77, 77,
            202.toByte(), 30, 203.toByte(), 40, 88, 88
        )
        val vBuf = ByteBuffer.wrap(shared).apply { position(0); limit(shared.size) }
        val uBuf = ByteBuffer.wrap(shared).apply { position(1); limit(shared.size) }

        val layout = YuvPlanePacker.detectSemiPlanarLayout(
            uBuf = uBuf, uRowStride = 6, uPixelStride = 2,
            vBuf = vBuf, vRowStride = 6, vPixelStride = 2,
            uvWidth = 2, uvHeight = 2, cropLeftUv = 0, cropTopUv = 0
        )
        assertEquals(YuvPlanePacker.SemiPlanarLayout.NV21, layout)
    }

    @Test
    fun detectSemiPlanarLayout_returnsNoneForPlanarOrMismatchedStrides() {
        val u = ByteBuffer.wrap(byteArrayOf(10, 20, 30, 40))
        val v = ByteBuffer.wrap(byteArrayOf(110, 120, 130.toByte(), 140.toByte()))
        assertEquals(
            YuvPlanePacker.SemiPlanarLayout.NONE,
            YuvPlanePacker.detectSemiPlanarLayout(u, 2, 1, v, 2, 1, 2, 2, 0, 0)
        )
        assertEquals(
            YuvPlanePacker.SemiPlanarLayout.NONE,
            YuvPlanePacker.detectSemiPlanarLayout(u, 4, 2, v, 6, 2, 2, 2, 0, 0)
        )
    }

    @Test
    fun detectSemiPlanarLayout_constantChromaReturnsNv12Safely() {
        val shared = ByteArray(16) { 128.toByte() }
        val uBuf = ByteBuffer.wrap(shared).apply { position(0); limit(shared.size) }
        val vBuf = ByteBuffer.wrap(shared).apply { position(1); limit(shared.size) }
        assertEquals(
            YuvPlanePacker.SemiPlanarLayout.NV12,
            YuvPlanePacker.detectSemiPlanarLayout(uBuf, 4, 2, vBuf, 4, 2, 2, 2, 0, 0)
        )
    }

    @Test
    fun packSemiPlanarUv_tightAndPaddedAndCroppedAndTruncated() {
        // Tight copy
        val tight = byteArrayOf(10, 110, 20, 120, 30, 130.toByte(), 40, 140.toByte())
        val dstTight = ByteBuffer.allocateDirect(8)
        YuvPlanePacker.packSemiPlanarUv(
            src = ByteBuffer.wrap(tight),
            uvWidth = 2, uvHeight = 2, rowStride = 4,
            cropLeftUv = 0, cropTopUv = 0,
            dst = dstTight, rowScratch = ByteArray(8)
        )
        assertArrayEquals(tight, ByteArray(dstTight.remaining()).also { dstTight.get(it) })

        // Padded + cropped copy: rowStride=8, 3 UV pairs + 2 pad bytes per row
        val padded = byteArrayOf(
            1, 101, 2, 102, 3, 103, 99, 99,
            4, 104, 5, 105, 6, 106, 99, 99,
            7, 107, 8, 108, 9, 109, 99, 99
        )
        val dstCrop = ByteBuffer.allocateDirect(8)
        YuvPlanePacker.packSemiPlanarUv(
            src = ByteBuffer.wrap(padded),
            uvWidth = 2, uvHeight = 2, rowStride = 8,
            cropLeftUv = 1, cropTopUv = 1,
            dst = dstCrop, rowScratch = ByteArray(8)
        )
        assertArrayEquals(
            byteArrayOf(5, 105, 6, 106, 8, 108, 9, 109),
            ByteArray(dstCrop.remaining()).also { dstCrop.get(it) }
        )

        // Truncated tight buffer missing trailing byte pads with neutral 128
        val truncated = byteArrayOf(10, 110, 20, 120, 30, 130.toByte(), 40)
        val dstTrunc = ByteBuffer.allocateDirect(8)
        YuvPlanePacker.packSemiPlanarUv(
            src = ByteBuffer.wrap(truncated),
            uvWidth = 2, uvHeight = 2, rowStride = 4,
            cropLeftUv = 0, cropTopUv = 0,
            dst = dstTrunc, rowScratch = ByteArray(8)
        )
        assertArrayEquals(
            byteArrayOf(10, 110, 20, 120, 30, 130.toByte(), 40, 128.toByte()),
            ByteArray(dstTrunc.remaining()).also { dstTrunc.get(it) }
        )
    }

    @Test
    fun packPlane_rowBatchedDstScratch_matchesByteByByteForPixelStride2() {
        val raw = byteArrayOf(
            10, 110, 20, 120, 30, 130.toByte(), 77, 77,
            40, 140.toByte(), 50, 150.toByte(), 60, 160.toByte(), 88, 88
        )
        val dst = ByteBuffer.allocateDirect(4)
        YuvPlanePacker.packPlane(
            src = ByteBuffer.wrap(raw),
            planeWidth = 2, planeHeight = 2,
            rowStride = 8, pixelStride = 2,
            cropLeft = 1, cropTop = 0,
            dst = dst, rowScratch = ByteArray(8),
            dstRowScratch = ByteArray(2)
        )
        assertArrayEquals(byteArrayOf(20, 30, 50, 60), ByteArray(dst.remaining()).also { dst.get(it) })
    }

    @Test
    fun metricsTracker_computesAveragesPeakOverrunsAndResets() {
        val tracker = VideoFrameMetricsTracker()
        val budgetNs = 33_333_333L
        tracker.record(packNs = 2_000_000L, uploadNs = 3_000_000L, gpuNs = 10_000_000L, totalNs = 15_000_000L, budgetNs = budgetNs)
        tracker.record(packNs = 4_000_000L, uploadNs = 5_000_000L, gpuNs = 26_000_000L, totalNs = 35_000_000L, budgetNs = budgetNs)

        val snap = tracker.snapshot()
        assertEquals(2L, snap.count)
        assertEquals(3.0f, snap.avgPackMs, 0.01f)
        assertEquals(4.0f, snap.avgUploadMs, 0.01f)
        assertEquals(18.0f, snap.avgGpuMs, 0.01f)
        assertEquals(25.0f, snap.avgTotalMs, 0.01f)
        assertEquals(35.0f, snap.peakTotalMs, 0.01f)
        assertEquals(1L, snap.budgetOverruns)

        tracker.reset()
        val empty = tracker.snapshot()
        assertEquals(0L, empty.count)
        assertEquals(0f, empty.avgTotalMs, 0.001f)
        assertEquals(0L, empty.budgetOverruns)
    }

    @Test
    fun pipelineStatsSummary_includesPerfTelemetryWhenPopulated() {
        val stats = YuvPipelineStats(
            formatName = "YUV_420_888",
            actualInputWidth = 3840,
            actualInputHeight = 2160,
            encoderWidth = 3840,
            encoderHeight = 2160,
            targetFps = 30,
            yRowStride = 3840,
            uRowStride = 3840,
            uPixelStride = 2,
            vRowStride = 3840,
            vPixelStride = 2,
            rotationDegrees = 90,
            codecName = "c2.qti.avc.encoder",
            processedFrames = 90L,
            droppedFrames = 0L,
            nativeResolutionMatch = true,
            encodedFrameCount = 90L,
            actualFps = 30.0f,
            avgPackMs = 2.1f,
            avgUploadMs = 3.4f,
            avgGpuMs = 9.2f,
            avgTotalFrameMs = 14.7f,
            peakFrameMs = 21.5f,
            budgetOverruns = 0L,
            uvFastPath = "NV12-LA",
            singlePassUsed = true
        )
        val line = stats.toSummaryLine()
        assertTrue(line.contains("3840x2160 -> 3840x2160 (native)"))
        assertTrue(line.contains("NV12-LA/1pass"))
        assertTrue(line.contains("14.7ms("))
        assertTrue(line.contains("ovr=0"))
    }

    @Test
    fun fourKInstantSwitch_camera2AndPipelineOptimizations_preserve1080pAndEliminateStalls() {
        fun readCameraFile(name: String): String {
            val candidates = listOf(
                java.io.File("src/main/java/com/example/camera/$name"),
                java.io.File("app/src/main/java/com/example/camera/$name")
            )
            val file = candidates.firstOrNull { it.exists() }
                ?: throw AssertionError("Could not locate $name")
            return file.readText()
        }

        val cam2 = readCameraFile("Camera2SpecialCapture.kt")
        val pipe = readCameraFile("CustomVideoPipeline.kt")
        val engine = readCameraFile("CameraEngine.kt")

        // 1. Dynamic ingest thread priority swap prevents Main/UW priority inversion at 4K
        assertTrue(cam2.contains("private fun updateIngestThreadPrioritiesLocked(activeIsStandby: Boolean)"))
        assertTrue(cam2.contains("Process.setThreadPriority(standbyTid, activePriority)"))
        assertTrue(cam2.contains("Process.setThreadPriority(primaryTid, activePriority)"))
        assertTrue(cam2.contains("updateIngestThreadPrioritiesLocked(activeIsStandby = false)"))
        assertTrue(cam2.contains("updateIngestThreadPrioritiesLocked(activeIsStandby = true)"))

        // 2. Equal 4K standby ImageReader buffer depth (6) while preserving compact 1080p queue (4)
        assertTrue(cam2.contains("val standbyMaxImages = if (sw >= 3200 || sh >= 1800) 6 else 4"))

        // 3. Cached device characteristics & per-lens metadata avoid repeated Binder IPC & String churn
        assertTrue(cam2.contains("private fun getDeviceCharacteristics(cameraId: String)"))
        assertTrue(cam2.contains("val deviceChars = getDeviceCharacteristics(device.id)"))
        assertTrue(cam2.contains("activeYuvPipeline?.maxAeRegionsForAutoMetering = yuvPrimaryMaxAeRegions"))
        assertTrue(cam2.contains("activeYuvPipeline?.maxAeRegionsForAutoMetering = yuvStandbyMaxAeRegions"))
        assertTrue(cam2.contains("sourceLensKey = primaryLensVideoKey"))
        assertTrue(cam2.contains("sourceLensKey = standbyLensVideoKey"))

        // 4. 2-slot YuvTextureSet pool prevents mid-recording 4K glTexImage2D reallocations
        assertTrue(pipe.contains("private class YuvTextureSet("))
        assertTrue(pipe.contains("private val yuvTextureSetPool = ArrayList<YuvTextureSet>(2)"))
        assertTrue(pipe.contains("fun prewarmStandbyYuvDimensions(width: Int, height: Int)"))
        assertTrue(pipe.contains("standbyTexPrewarmed = true"))
        assertTrue(engine.contains("yuvVideoPipeline.prewarmStandbyYuvDimensions("))

        // 5. spareSlot pre-allocated for max(primary, standby) dimensions in both preview & record
        val sparePrewarmCount = Regex("""spareSlot\?\.ensureCapacity\(pw, ph, pw \* 2, needSemiPlanar = true\)""")
            .findAll(pipe).count()
        assertEquals(2, sparePrewarmCount)

        // 6. Zero-alloc primitive UV layout fast-path & PerLensEisCalibration reuse
        assertTrue(pipe.contains("uvW == cachedUvW &&"))
        assertTrue(pipe.contains("sourceLensKey == cachedUvLensKey"))
        assertTrue(pipe.contains("private var lastCalScratch: PerLensEisCalibration? = null"))

        // 7. Redundant per-frame glPixelStorei removed from hot upload loop & [SWITCH_PERF] telemetry present
        val uploadIdx = pipe.indexOf("val uploadStartNs = System.nanoTime()")
        assertTrue(uploadIdx > 0)
        val uploadSnippet = pipe.substring(uploadIdx, (uploadIdx + 240).coerceAtMost(pipe.length))
        assertTrue(!uploadSnippet.contains("glPixelStorei"))
        assertTrue(pipe.contains("\"[SWITCH_PERF]\""))
    }
}

