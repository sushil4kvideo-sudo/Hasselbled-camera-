package com.example.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SpecialVideoRecordingTimelineTest {

    @Test
    fun waitsForBothStreamsAndUsesLaterFirstFrameAsCommonOrigin() {
        val timeline = SpecialVideoRecordingTimeline()
        assertNull(timeline.originFor(SpecialVideoRecordingTimeline.Stream.PRIMARY, 1_000_000_000L))
        assertEquals(
            1_025_000_000L,
            timeline.originFor(SpecialVideoRecordingTimeline.Stream.COMPANION, 1_025_000_000L)
        )
        assertEquals(
            1_025_000_000L,
            timeline.originFor(SpecialVideoRecordingTimeline.Stream.PRIMARY, 1_040_000_000L)
        )
    }

    @Test
    fun mapsUnknownTimestampSourcesUsingOneSharedOffset() {
        val timeline = SpecialVideoRecordingTimeline()
        val primaryMapped = timeline.mapCameraTimestampToCommonClock(
            SpecialVideoRecordingTimeline.Stream.PRIMARY,
            cameraTimestampNs = 2_000_000_000L,
            realtimeAtIngestNs = 8_000_000_000L,
            timestampSourceRealtime = false
        )
        val companionMapped = timeline.mapCameraTimestampToCommonClock(
            SpecialVideoRecordingTimeline.Stream.COMPANION,
            cameraTimestampNs = 2_018_000_000L,
            realtimeAtIngestNs = 8_020_000_000L,
            timestampSourceRealtime = false
        )
        assertEquals(8_000_000_000L, primaryMapped)
        assertEquals(8_018_000_000L, companionMapped)
    }

    @Test
    fun leavesRealtimeTimestampSourceUnchanged() {
        val timeline = SpecialVideoRecordingTimeline()
        val timestamp = 4_321_000_000L
        assertEquals(
            timestamp,
            timeline.mapCameraTimestampToCommonClock(
                SpecialVideoRecordingTimeline.Stream.PRIMARY,
                cameraTimestampNs = timestamp,
                realtimeAtIngestNs = 9_000_000_000L,
                timestampSourceRealtime = true
            )
        )
    }

    @Test
    fun stopUsesLatestCommonObservedFrameAndRejectsLaterFrames() {
        val timeline = SpecialVideoRecordingTimeline()
        timeline.originFor(SpecialVideoRecordingTimeline.Stream.PRIMARY, 100L)
        timeline.originFor(SpecialVideoRecordingTimeline.Stream.COMPANION, 110L)
        timeline.originFor(SpecialVideoRecordingTimeline.Stream.PRIMARY, 140L)
        timeline.originFor(SpecialVideoRecordingTimeline.Stream.COMPANION, 135L)
        timeline.requestStop()
        assertEquals(135L, timeline.stopCutoffNs())
        assertNull(timeline.originFor(SpecialVideoRecordingTimeline.Stream.PRIMARY, 136L))
    }

    @Test
    fun disablingFailedCompanionAllowsPrimaryFramesToContinue() {
        val timeline = SpecialVideoRecordingTimeline()
        assertNull(timeline.originFor(SpecialVideoRecordingTimeline.Stream.PRIMARY, 100L))
        timeline.disableCompanion()
        assertEquals(
            100L,
            timeline.originFor(SpecialVideoRecordingTimeline.Stream.PRIMARY, 110L)
        )
        assertNull(timeline.originFor(SpecialVideoRecordingTimeline.Stream.COMPANION, 120L))
    }

    @Test
    fun disablingCompanionAfterCommonOriginDoesNotResetPrimaryTimeline() {
        val timeline = SpecialVideoRecordingTimeline()
        timeline.originFor(SpecialVideoRecordingTimeline.Stream.PRIMARY, 100L)
        timeline.originFor(SpecialVideoRecordingTimeline.Stream.COMPANION, 105L)
        assertEquals(105L, timeline.commonOriginNs())
        timeline.disableCompanion()
        assertEquals(
            105L,
            timeline.originFor(SpecialVideoRecordingTimeline.Stream.PRIMARY, 120L)
        )
    }

    @Test
    fun waitsForAllThreeStreamsAndUsesLatestFirstFrameAsCommonOrigin() {
        val timeline = SpecialVideoRecordingTimeline()
        timeline.reset(includeTelephoto = true)
        assertNull(timeline.originFor(SpecialVideoRecordingTimeline.Stream.PRIMARY, 1_000L))
        assertNull(timeline.originFor(SpecialVideoRecordingTimeline.Stream.COMPANION, 1_015L))
        assertEquals(
            1_030L,
            timeline.originFor(SpecialVideoRecordingTimeline.Stream.TELEPHOTO, 1_030L)
        )
        assertEquals(
            1_030L,
            timeline.originFor(SpecialVideoRecordingTimeline.Stream.PRIMARY, 1_040L)
        )
    }

    @Test
    fun disablingMissingTelephotoLetsPrimaryAndUltraWideContinue() {
        val timeline = SpecialVideoRecordingTimeline()
        timeline.reset(includeTelephoto = true)
        assertNull(timeline.originFor(SpecialVideoRecordingTimeline.Stream.PRIMARY, 100L))
        assertNull(timeline.originFor(SpecialVideoRecordingTimeline.Stream.COMPANION, 105L))
        timeline.disableTelephoto()
        assertEquals(
            105L,
            timeline.originFor(SpecialVideoRecordingTimeline.Stream.PRIMARY, 110L)
        )
        assertNull(timeline.originFor(SpecialVideoRecordingTimeline.Stream.TELEPHOTO, 120L))
    }

    @Test
    fun stopUsesEarliestLatestTimestampAcrossAllEnabledStreams() {
        val timeline = SpecialVideoRecordingTimeline()
        timeline.reset(includeTelephoto = true)
        timeline.originFor(SpecialVideoRecordingTimeline.Stream.PRIMARY, 100L)
        timeline.originFor(SpecialVideoRecordingTimeline.Stream.COMPANION, 110L)
        timeline.originFor(SpecialVideoRecordingTimeline.Stream.TELEPHOTO, 115L)
        timeline.originFor(SpecialVideoRecordingTimeline.Stream.PRIMARY, 150L)
        timeline.originFor(SpecialVideoRecordingTimeline.Stream.COMPANION, 140L)
        timeline.originFor(SpecialVideoRecordingTimeline.Stream.TELEPHOTO, 135L)
        timeline.requestStop()
        assertEquals(135L, timeline.stopCutoffNs())
    }

    @Test
    fun stopDisablesOptionalTelephotoThatNeverDeliveredAFrame() {
        val timeline = SpecialVideoRecordingTimeline()
        timeline.reset(includeTelephoto = true)
        timeline.originFor(SpecialVideoRecordingTimeline.Stream.PRIMARY, 100L)
        timeline.originFor(SpecialVideoRecordingTimeline.Stream.COMPANION, 105L)

        // No TELEPHOTO frame ever arrives. Stop must still allow the two valid tracks to close.
        timeline.requestStop()

        assertEquals(105L, timeline.commonOriginNs())
        assertEquals(100L, timeline.stopCutoffNs())
    }

    @Test
    fun resetClearsOriginOffsetAndStopCutoff() {
        val timeline = SpecialVideoRecordingTimeline()
        timeline.mapCameraTimestampToCommonClock(
            SpecialVideoRecordingTimeline.Stream.PRIMARY, 100L, 1_000L, false
        )
        timeline.originFor(SpecialVideoRecordingTimeline.Stream.PRIMARY, 1_000L)
        timeline.originFor(SpecialVideoRecordingTimeline.Stream.COMPANION, 1_010L)
        timeline.requestStop()
        timeline.reset()
        assertNull(timeline.commonOriginNs())
        assertNull(timeline.stopCutoffNs())
        assertNull(timeline.originFor(SpecialVideoRecordingTimeline.Stream.PRIMARY, 1_100L))
    }
}
