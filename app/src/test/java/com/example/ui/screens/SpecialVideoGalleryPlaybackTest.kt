package com.example.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Test

class SpecialVideoGalleryPlaybackTest {

    @Test
    fun lensSwitchKeepsPausedVideoPaused() {
        val handoff = resolveLensPlaybackHandoff(
            sourcePositionMs = 12_345L,
            sourceIsPlaying = false,
            sourcePlayWhenReady = false
        )

        assertEquals(LensPlaybackHandoff(12_345L, shouldResume = false), handoff)
    }

    @Test
    fun lensSwitchResumesVideoThatWasPlaying() {
        val handoff = resolveLensPlaybackHandoff(
            sourcePositionMs = 4_200L,
            sourceIsPlaying = true,
            sourcePlayWhenReady = true
        )

        assertEquals(LensPlaybackHandoff(4_200L, shouldResume = true), handoff)
    }

    @Test
    fun lensSwitchKeepsBufferingPlaybackIntent() {
        val handoff = resolveLensPlaybackHandoff(
            sourcePositionMs = 800L,
            sourceIsPlaying = false,
            sourcePlayWhenReady = true
        )

        assertEquals(LensPlaybackHandoff(800L, shouldResume = true), handoff)
    }

    @Test
    fun lensSwitchClampsInvalidNegativePosition() {
        val handoff = resolveLensPlaybackHandoff(
            sourcePositionMs = -1L,
            sourceIsPlaying = false,
            sourcePlayWhenReady = false
        )

        assertEquals(LensPlaybackHandoff(0L, shouldResume = false), handoff)
    }
}
