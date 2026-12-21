package com.example.camera

import org.junit.Assert.assertEquals
import org.junit.Test

class GyroMotionMathTest {

    @Test
    fun integratesOnlyTheRequestedIntervalWithInterpolatedEndpoints() {
        val samples = listOf(
            GyroSample(1_000_000_000L, 0f, 1f, 0f),
            GyroSample(1_010_000_000L, 0f, 1f, 0f),
            GyroSample(1_020_000_000L, 0f, 1f, 0f)
        )

        val shift = GyroMotionMath.estimatePixelShift(
            samples = samples,
            fromNs = 1_005_000_000L,
            toNs = 1_015_000_000L,
            focalLengthPx = 1_000f
        )

        assertEquals(10f, shift.first, 0.01f)
        assertEquals(0f, shift.second, 0.01f)
    }

    @Test
    fun rotatesMotionIntoUprightPortraitCoordinates() {
        val samples = listOf(
            GyroSample(1_000_000_000L, 1f, 0f, 0f),
            GyroSample(1_010_000_000L, 1f, 0f, 0f),
            GyroSample(1_020_000_000L, 1f, 0f, 0f)
        )

        val shift = GyroMotionMath.estimatePixelShift(
            samples = samples,
            fromNs = 1_005_000_000L,
            toNs = 1_015_000_000L,
            focalLengthPx = 1_000f,
            rotationDegrees = 90
        )

        assertEquals(10f, shift.first, 0.01f)
        assertEquals(0f, shift.second, 0.01f)
    }

    @Test
    fun rejectsIntervalsOutsideSensorHistory() {
        val samples = listOf(
            GyroSample(1_010_000_000L, 0f, 1f, 0f),
            GyroSample(1_020_000_000L, 0f, 1f, 0f)
        )

        val shift = GyroMotionMath.estimatePixelShift(
            samples = samples,
            fromNs = 1_000_000_000L,
            toNs = 1_015_000_000L,
            focalLengthPx = 1_000f
        )

        assertEquals(0f, shift.first, 0.001f)
        assertEquals(0f, shift.second, 0.001f)
    }

    @Test
    fun rejectsSensorHistoryWithLargeGaps() {
        val samples = listOf(
            GyroSample(1_000_000_000L, 0f, 1f, 0f),
            GyroSample(1_100_000_000L, 0f, 1f, 0f)
        )

        val shift = GyroMotionMath.estimatePixelShift(
            samples = samples,
            fromNs = 1_010_000_000L,
            toNs = 1_090_000_000L,
            focalLengthPx = 1_000f
        )

        assertEquals(0f, shift.first, 0.001f)
        assertEquals(0f, shift.second, 0.001f)
    }
}
