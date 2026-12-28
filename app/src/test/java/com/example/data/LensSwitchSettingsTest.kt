package com.example.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LensSwitchSettingsTest {
    @Test
    fun defaultsMatchOppoLensHandoffSettings() {
        val settings = CameraSettings()
        assertEquals(20, settings.lensSwitchHoldDurationMs)
        assertEquals(300, settings.lensSwitchOverlapDurationMs)
        assertTrue(settings.frameBasedLensHandoffEnabled)
    }

    @Test
    fun holdDurationIsClampedToOppoRange() {
        assertEquals(0, LensSwitchSettings.clampHoldDurationMs(-50))
        assertEquals(20, LensSwitchSettings.clampHoldDurationMs(20))
        assertEquals(300, LensSwitchSettings.clampHoldDurationMs(500))
    }

    @Test
    fun overlapDurationIsClampedAndSnappedTo100ms() {
        assertEquals(100, LensSwitchSettings.clampOverlapDurationMs(0))
        assertEquals(300, LensSwitchSettings.clampOverlapDurationMs(300))
        assertEquals(500, LensSwitchSettings.clampOverlapDurationMs(451))
        assertEquals(1000, LensSwitchSettings.clampOverlapDurationMs(1500))
    }
}
