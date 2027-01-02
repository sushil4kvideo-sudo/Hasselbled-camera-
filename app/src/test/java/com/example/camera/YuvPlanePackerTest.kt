package com.example.camera

import org.junit.Assert.assertArrayEquals
import org.junit.Test
import java.nio.ByteBuffer

class YuvPlanePackerTest {

    @Test
    fun packTightPlanarY_copiesExactBytes() {
        val src = ByteBuffer.wrap(byteArrayOf(10, 20, 30, 40, 50, 60))
        val dst = ByteBuffer.allocateDirect(6)
        val scratch = ByteArray(6)

        YuvPlanePacker.packPlane(
            src = src,
            planeWidth = 3,
            planeHeight = 2,
            rowStride = 3,
            pixelStride = 1,
            cropLeft = 0,
            cropTop = 0,
            dst = dst,
            rowScratch = scratch
        )

        val out = ByteArray(dst.remaining()).also { dst.get(it) }
        assertArrayEquals(byteArrayOf(10, 20, 30, 40, 50, 60), out)
    }

    @Test
    fun packPaddedPlanarY_withCrop_skipsPaddingAndCropMargins() {
        // 4x3 buffer with rowStride=6 (2 padding bytes per row)
        val raw = byteArrayOf(
            0, 1, 2, 3, 99, 99,
            10, 11, 12, 13, 99, 99,
            20, 21, 22, 23, 99, 99
        )
        val src = ByteBuffer.wrap(raw)
        val dst = ByteBuffer.allocateDirect(4)
        val scratch = ByteArray(6)

        // Crop 2x2 starting at (left=1, top=1) -> expects [11, 12, 21, 22]
        YuvPlanePacker.packPlane(
            src = src,
            planeWidth = 2,
            planeHeight = 2,
            rowStride = 6,
            pixelStride = 1,
            cropLeft = 1,
            cropTop = 1,
            dst = dst,
            rowScratch = scratch
        )

        val out = ByteArray(dst.remaining()).also { dst.get(it) }
        assertArrayEquals(byteArrayOf(11, 12, 21, 22), out)
    }

    @Test
    fun packSemiPlanarUv_pixelStride2_withRowStridePadding() {
        // Semi-planar interleaved UV rows with 2 trailing padding bytes per row:
        // Row 0: U0 V0 U1 V1 U2 V2 [pad pad]
        // Row 1: U3 V3 U4 V4 U5 V5 [pad pad]
        val raw = byteArrayOf(
            100, 200.toByte(), 101, 201.toByte(), 102, 202.toByte(), 77, 77,
            103, 203.toByte(), 104, 204.toByte(), 105, 205.toByte(), 88, 88
        )
        val src = ByteBuffer.wrap(raw)
        val dst = ByteBuffer.allocateDirect(4)
        val scratch = ByteArray(8)

        // Crop 2x2 starting at (left=1, top=0) -> expects U1, U2, U4, U5
        YuvPlanePacker.packPlane(
            src = src,
            planeWidth = 2,
            planeHeight = 2,
            rowStride = 8,
            pixelStride = 2,
            cropLeft = 1,
            cropTop = 0,
            dst = dst,
            rowScratch = scratch
        )

        val out = ByteArray(dst.remaining()).also { dst.get(it) }
        assertArrayEquals(byteArrayOf(101, 102, 104, 105), out)
    }

    @Test
    fun packPlane_respectsNonZeroBufferPositionForSlicedCameraPlanes() {
        val src = ByteBuffer.wrap(byteArrayOf(99, 98, 10, 20, 30, 40, 97, 96)).apply {
            position(2)
            limit(6)
        }
        val dst = ByteBuffer.allocateDirect(4)

        YuvPlanePacker.packPlane(
            src = src,
            planeWidth = 2,
            planeHeight = 2,
            rowStride = 2,
            pixelStride = 1,
            cropLeft = 0,
            cropTop = 0,
            dst = dst,
            rowScratch = ByteArray(4)
        )

        val out = ByteArray(dst.remaining()).also { dst.get(it) }
        assertArrayEquals(byteArrayOf(10, 20, 30, 40), out)
    }

    @Test
    fun packSemiPlanarUv_respectsDifferentUAndVPlanePositions() {
        // Simulate Android's shared interleaved chroma buffer exposed as offset U/V slices.
        val shared = ByteBuffer.wrap(byteArrayOf(90, 91, 10, 110, 20, 120, 80, 81))
        val uPlane = shared.duplicate().apply { position(2); limit(6) }
        val vPlane = shared.duplicate().apply { position(3); limit(6) }
        val uDst = ByteBuffer.allocateDirect(2)
        val vDst = ByteBuffer.allocateDirect(2)

        YuvPlanePacker.packPlane(
            src = uPlane, planeWidth = 2, planeHeight = 1,
            rowStride = 4, pixelStride = 2, cropLeft = 0, cropTop = 0,
            dst = uDst, rowScratch = ByteArray(4)
        )
        YuvPlanePacker.packPlane(
            src = vPlane, planeWidth = 2, planeHeight = 1,
            rowStride = 4, pixelStride = 2, cropLeft = 0, cropTop = 0,
            dst = vDst, rowScratch = ByteArray(4)
        )

        val u = ByteArray(uDst.remaining()).also { uDst.get(it) }
        val v = ByteArray(vDst.remaining()).also { vDst.get(it) }
        assertArrayEquals(byteArrayOf(10, 20), u)
        assertArrayEquals(byteArrayOf(110, 120), v)
    }

    @Test
    fun packTruncatedPlanarY_padsMissingBytesWithZero() {
        val src = ByteBuffer.wrap(byteArrayOf(10, 20, 30))
        val dst = ByteBuffer.allocateDirect(6)
        val scratch = ByteArray(6)

        YuvPlanePacker.packPlane(
            src = src,
            planeWidth = 3,
            planeHeight = 2,
            rowStride = 3,
            pixelStride = 1,
            cropLeft = 0,
            cropTop = 0,
            dst = dst,
            rowScratch = scratch,
            padByte = 0
        )

        val out = ByteArray(dst.remaining()).also { dst.get(it) }
        assertArrayEquals(byteArrayOf(10, 20, 30, 0, 0, 0), out)
    }

    @Test
    fun packTruncatedSemiPlanarUv_missingTrailingByte_padsWithNeutral128() {
        // Row 0 has U0 V0 U1 (missing trailing V1), row 1 completely truncated
        val src = ByteBuffer.wrap(byteArrayOf(50, 200.toByte(), 60))
        val dst = ByteBuffer.allocateDirect(4)
        val scratch = ByteArray(2) // intentionally smaller than span to test resizing

        YuvPlanePacker.packPlane(
            src = src,
            planeWidth = 2,
            planeHeight = 2,
            rowStride = 4,
            pixelStride = 2,
            cropLeft = 0,
            cropTop = 0,
            dst = dst,
            rowScratch = scratch,
            padByte = 128.toByte()
        )

        val out = ByteArray(dst.remaining()).also { dst.get(it) }
        assertArrayEquals(byteArrayOf(50, 60, 128.toByte(), 128.toByte()), out)
    }

    @Test
    fun computeEvenCrop_alignsOddRectAndClampsToBuffer() {
        val odd = YuvCropCalculator.computeEvenCrop(
            rawWidth = 1921,
            rawHeight = 1081,
            cropLeft = 3,
            cropTop = 5,
            cropRight = 1919,
            cropBottom = 1079
        )
        org.junit.Assert.assertEquals(2, odd.left)
        org.junit.Assert.assertEquals(4, odd.top)
        org.junit.Assert.assertEquals(1916, odd.width)
        org.junit.Assert.assertEquals(1074, odd.height)
        org.junit.Assert.assertEquals(0, odd.left % 2)
        org.junit.Assert.assertEquals(0, odd.top % 2)
        org.junit.Assert.assertEquals(0, odd.width % 2)
        org.junit.Assert.assertEquals(0, odd.height % 2)

        val tiny = YuvCropCalculator.computeEvenCrop(1, 1, 0, 0, 1, 1)
        org.junit.Assert.assertEquals(0, tiny.width)
        org.junit.Assert.assertEquals(0, tiny.height)
    }

    @Test
    fun monotonicPtsTracker_enforcesStrictIncreaseOnZeroAndBackwardTimestamps() {
        val tracker = MonotonicPtsTracker(minStepNs = 1_000_000L)
        org.junit.Assert.assertFalse(tracker.hasAnchor())
        val p1 = tracker.nextPtsNs(rawTimestampNs = 100_000_000L, fallbackNowNs = 0L)
        org.junit.Assert.assertTrue(tracker.hasAnchor())
        val p2 = tracker.nextPtsNs(rawTimestampNs = 100_000_000L, fallbackNowNs = 0L) // duplicate
        val p3 = tracker.nextPtsNs(rawTimestampNs = 90_000_000L, fallbackNowNs = 0L) // backward
        val p4 = tracker.nextPtsNs(rawTimestampNs = 0L, fallbackNowNs = 150_000_000L) // zero uses fallback

        org.junit.Assert.assertEquals(0L, p1)
        org.junit.Assert.assertTrue(p2 > p1)
        org.junit.Assert.assertTrue(p3 > p2)
        org.junit.Assert.assertTrue(p4 > p3)
    }

    @Test
    fun monotonicPtsTracker_epochGuardReanchorsContinuouslyAcrossLensSwitches() {
        val frameStepNs = 33_333_333L
        val tracker = MonotonicPtsTracker(minStepNs = 1_000_000L)
        val p1 = tracker.nextPtsNs(rawTimestampNs = 10_000_000_000L, fallbackNowNs = 0L)
        val p2 = tracker.nextPtsNs(rawTimestampNs = 10_033_333_333L, fallbackNowNs = 0L)
        org.junit.Assert.assertEquals(0L, p1)
        org.junit.Assert.assertEquals(frameStepNs, p2)

        // Forward clock-epoch jump (e.g. UNKNOWN -> REALTIME) of +50s
        val p3 = tracker.nextPtsNsWithEpochGuard(
            rawTimestampNs = 60_066_666_666L,
            fallbackNowNs = 0L,
            fallbackStepNs = frameStepNs
        )
        org.junit.Assert.assertEquals(p2 + frameStepNs, p3)
        // Subsequent frames from the new lens advance normally from the new anchor
        val p4 = tracker.nextPtsNs(rawTimestampNs = 60_099_999_999L, fallbackNowNs = 0L)
        org.junit.Assert.assertEquals(p3 + frameStepNs, p4)

        // Backward clock-epoch jump (e.g. REALTIME -> UNKNOWN) of -55s
        val p5 = tracker.nextPtsNsWithEpochGuard(
            rawTimestampNs = 5_000_000_000L,
            fallbackNowNs = 0L,
            fallbackStepNs = frameStepNs
        )
        org.junit.Assert.assertEquals(p4 + frameStepNs, p5)
        val p6 = tracker.nextPtsNs(rawTimestampNs = 5_033_333_333L, fallbackNowNs = 0L)
        org.junit.Assert.assertEquals(p5 + frameStepNs, p6)
    }

    @Test
    fun pipelineStatsSummary_reportsMismatchAndMp4MetadataHonestly() {
        val stats = YuvPipelineStats(
            formatName = "YUV_420_888",
            actualInputWidth = 1280,
            actualInputHeight = 720,
            encoderWidth = 1920,
            encoderHeight = 1080,
            targetFps = 30,
            yRowStride = 1280,
            uRowStride = 1280,
            uPixelStride = 2,
            vRowStride = 1280,
            vPixelStride = 2,
            rotationDegrees = 90,
            codecName = "c2.qti.avc.encoder",
            processedFrames = 90L,
            droppedFrames = 2L,
            nativeResolutionMatch = false,
            encodedFrameCount = 88L,
            actualFps = 29.4f,
            gpuErrorCount = 1L,
            finalMp4Width = 1920,
            finalMp4Height = 1080,
            finalMp4DurationMs = 3010L
        )
        val line = stats.toSummaryLine()
        org.junit.Assert.assertTrue(line.contains("1280x720 -> 1920x1080"))
        org.junit.Assert.assertTrue(line.contains("scaled/mismatch"))
        org.junit.Assert.assertTrue(line.contains("88 enc"))
        org.junit.Assert.assertTrue(line.contains("glErr=1"))
        org.junit.Assert.assertTrue(line.contains("MP4:1920x1080(3010ms)"))
    }
}
