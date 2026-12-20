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
}
