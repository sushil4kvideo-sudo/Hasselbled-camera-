package com.example.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SpecialVideoAndStoreTest {

    @Test
    fun resolvePairPrefersSharedLogicalMultiCameraParent() {
        val candidates = listOf(
            SpatialVideoPhysicalCameraCandidate("0", "2", isBackFacing = true, intrinsicZoomRatio = 1.0f),
            SpatialVideoPhysicalCameraCandidate("0", "3", isBackFacing = true, intrinsicZoomRatio = 0.55f),
            SpatialVideoPhysicalCameraCandidate("1", null, isBackFacing = false, intrinsicZoomRatio = 1.0f),
            SpatialVideoPhysicalCameraCandidate("4", null, isBackFacing = true, intrinsicZoomRatio = 0.6f),
        )
        val pair = SpatialVideoPhysicalCameraPairResolver.resolveFromCandidates(
            selectedCameraIsBackFacing = true,
            candidates = candidates,
        )
        assertNotNull(pair)
        assertTrue(pair!!.isLogicalMultiCamera)
        assertEquals("0", pair.mainCameraId)
        assertEquals("2", pair.mainPhysicalId)
        assertEquals("0", pair.ultraWideCameraId)
        assertEquals("3", pair.ultraWidePhysicalId)
    }

    @Test
    fun resolvePairFallsBackToSeparateRearDevices() {
        val candidates = listOf(
            SpatialVideoPhysicalCameraCandidate("0", null, isBackFacing = true, intrinsicZoomRatio = 1.0f),
            SpatialVideoPhysicalCameraCandidate("2", null, isBackFacing = true, intrinsicZoomRatio = 0.5f),
        )
        val pair = SpatialVideoPhysicalCameraPairResolver.resolveFromCandidates(
            selectedCameraIsBackFacing = true,
            candidates = candidates,
        )
        assertNotNull(pair)
        assertFalse(pair!!.isLogicalMultiCamera)
        assertEquals("0", pair.mainCameraId)
        assertEquals("2", pair.ultraWideCameraId)
    }

    @Test
    fun resolvePairReturnsNullForFrontCameraOrMissingUltraWide() {
        val candidates = listOf(
            SpatialVideoPhysicalCameraCandidate("0", null, isBackFacing = true, intrinsicZoomRatio = 1.0f),
        )
        assertNull(
            SpatialVideoPhysicalCameraPairResolver.resolveFromCandidates(
                selectedCameraIsBackFacing = false,
                candidates = candidates,
            )
        )
        assertNull(
            SpatialVideoPhysicalCameraPairResolver.resolveFromCandidates(
                selectedCameraIsBackFacing = true,
                candidates = candidates,
            )
        )
    }

    @Test
    fun parseLensTrackMapTextReadsValidV1Payload() {
        val payload = """
            magic=${SpatialVideoStore.LENS_MAP_MAGIC}
            main=0
            ultraWide=1
            telephoto=2
        """.trimIndent()
        val parsed = SpatialVideoStore.parseLensTrackMapText(payload)
        assertNotNull(parsed)
        assertEquals(0, parsed!!.main)
        assertEquals(1, parsed.ultraWide)
        assertEquals(2, parsed.telephoto)
    }

    @Test
    fun parseLensTrackMapTextRejectsInvalidMagic() {
        val parsed = SpatialVideoStore.parseLensTrackMapText("magic=WRONG\nmain=0\nultraWide=1")
        assertNull(parsed)
    }

    @Test
    fun recordingTimelineSelectsMaxOriginAcrossStreams() {
        val timeline = SpecialVideoRecordingTimeline()
        timeline.reset(includeTelephoto = true)
        timeline.reportFirstAcceptedFrame(SpecialVideoRecordingTimeline.StreamId.MAIN, 1_000L)
        assertNull(timeline.currentOriginUs())
        timeline.reportFirstAcceptedFrame(SpecialVideoRecordingTimeline.StreamId.ULTRA_WIDE, 1_400L)
        assertNull(timeline.currentOriginUs())
        timeline.reportFirstAcceptedFrame(SpecialVideoRecordingTimeline.StreamId.TELEPHOTO, 1_250L)
        assertEquals(1_400L, timeline.currentOriginUs())
    }

    @Test
    fun companionMatcherGroupsMainWideAndTelephotoVariants() {
        val main = SpecialVideoCompanionMatcher.classify("DCIM/ProCamera/", "VID_20260101_120000.mp4")
        val wide = SpecialVideoCompanionMatcher.classify("DCIM/ProCamera", "VID_20260101_120000_0_5x.mp4")
        val tele = SpecialVideoCompanionMatcher.classify("DCIM/ProCamera/", "VID_20260101_120000_3_5x.mp4")
        val legacyTele = SpecialVideoCompanionMatcher.classify("DCIM/ProCamera/", "VID_20260101_120000_4x.mp4")
        val altWide = SpecialVideoCompanionMatcher.classify("DCIM/ProCamera/", "VID_20260101_120000_ultrawide.mp4")

        assertEquals(SpecialVideoCompanionMatcher.LensRole.MAIN, main.role)
        assertEquals(SpecialVideoCompanionMatcher.LensRole.ULTRA_WIDE, wide.role)
        assertEquals(SpecialVideoCompanionMatcher.LensRole.TELEPHOTO, tele.role)
        assertEquals(SpecialVideoCompanionMatcher.LensRole.TELEPHOTO, legacyTele.role)
        assertEquals(SpecialVideoCompanionMatcher.LensRole.ULTRA_WIDE, altWide.role)

        assertEquals(main.groupKey, wide.groupKey)
        assertEquals(main.groupKey, tele.groupKey)
        assertEquals(main.groupKey, legacyTele.groupKey)
        assertEquals(main.groupKey, altWide.groupKey)
    }

    @Test
    fun companionMatcherRecognizesExternalSpecialVideoNames() {
        assertTrue(SpecialVideoCompanionMatcher.isLikelySpecialFilename("VID_SP_1700000000.mp4"))
        assertTrue(SpecialVideoCompanionMatcher.isLikelySpecialFilename("trip_spatial_video.mp4"))
        assertTrue(SpecialVideoCompanionMatcher.isLikelySpecialFilename("concert_multilens.mp4"))
        assertFalse(SpecialVideoCompanionMatcher.isLikelySpecialFilename("VID_20260101_120000.mp4"))
    }
}
