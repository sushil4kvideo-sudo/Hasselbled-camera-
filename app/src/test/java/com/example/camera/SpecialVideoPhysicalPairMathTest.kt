package com.example.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpecialVideoPhysicalPairMathTest {

    @Test
    fun acceptsMainOnlyWithinOneXCalibrationTolerance() {
        assertTrue(SpecialVideoPhysicalPairMath.isOneXMain(1.0f))
        assertTrue(SpecialVideoPhysicalPairMath.isOneXMain(0.9f))
        assertTrue(SpecialVideoPhysicalPairMath.isOneXMain(1.1f))
        assertFalse(SpecialVideoPhysicalPairMath.isOneXMain(0.7f))
        assertFalse(SpecialVideoPhysicalPairMath.isOneXMain(Float.NaN))
    }

    @Test
    fun acceptsOnlyMeaningfullyWiderUltraWidePhysicalSensors() {
        assertTrue(SpecialVideoPhysicalPairMath.isUltraWideCandidate(1.0f, 0.5f))
        assertTrue(SpecialVideoPhysicalPairMath.isUltraWideCandidate(1.0f, 0.85f))
        assertFalse(SpecialVideoPhysicalPairMath.isUltraWideCandidate(1.0f, 0.9f))
        assertFalse(SpecialVideoPhysicalPairMath.isUltraWideCandidate(1.0f, 0.1f))
        assertFalse(SpecialVideoPhysicalPairMath.isUltraWideCandidate(0.7f, 0.5f))
    }

    @Test
    fun selectsWidestVerifiedUltraWideCandidate() {
        assertEquals(
            0.5f,
            SpecialVideoPhysicalPairMath.selectWidestUltraWideRatio(
                1.0f,
                listOf(1.0f, 0.7f, 0.5f, 2.0f, Float.NaN)
            ) ?: -1f,
            0.0001f
        )
    }

    @Test
    fun rejectsPairWhenNoSafeUltraWideCandidateExists() {
        assertNull(
            SpecialVideoPhysicalPairMath.selectWidestUltraWideRatio(
                1.0f,
                listOf(0.9f, 1.5f, Float.POSITIVE_INFINITY)
            )
        )
    }
}
