package com.example.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class SpecialVideoMathTest {

    @Test
    fun recordingOrientationHint_overridesPortraitLockedDisplay() {
        // Rear 90-degree sensor while Activity display rotation is locked at 0 (portrait)
        assertEquals(
            90,
            SpecialVideoMath.computeRecordingOrientationHint(
                sensorOrientationDeg = 90,
                physicalDeviceRotationDeg = 0,
                hasPhysicalOrientation = true,
                fallbackDisplayRotationDeg = 0,
            ),
        )
        // Physical landscape-left (90 deg) -> MP4 hint must be 0 deg (not stuck at 90!)
        assertEquals(
            0,
            SpecialVideoMath.computeRecordingOrientationHint(
                sensorOrientationDeg = 90,
                physicalDeviceRotationDeg = 90,
                hasPhysicalOrientation = true,
                fallbackDisplayRotationDeg = 0,
            ),
        )
        // Physical landscape-right (270 deg) -> MP4 hint must be 180 deg
        assertEquals(
            180,
            SpecialVideoMath.computeRecordingOrientationHint(
                sensorOrientationDeg = 90,
                physicalDeviceRotationDeg = 270,
                hasPhysicalOrientation = true,
                fallbackDisplayRotationDeg = 0,
            ),
        )
        // Physical upside-down portrait (180 deg) -> MP4 hint must be 270 deg
        assertEquals(
            270,
            SpecialVideoMath.computeRecordingOrientationHint(
                sensorOrientationDeg = 90,
                physicalDeviceRotationDeg = 180,
                hasPhysicalOrientation = true,
                fallbackDisplayRotationDeg = 0,
            ),
        )
    }

    @Test
    fun relativeSensorRotation_handlesMismatchedUltraWideSensor() {
        assertEquals(0, SpecialVideoMath.computeRelativeSensorRotationDeg(90, 90))
        assertEquals(180, SpecialVideoMath.computeRelativeSensorRotationDeg(90, 270))
        assertEquals(270, SpecialVideoMath.computeRelativeSensorRotationDeg(90, 0))
        assertEquals(90, SpecialVideoMath.computeRelativeSensorRotationDeg(0, 90))
    }

    @Test
    fun detectQuarterTurnFromTexMatrix_distinguishesIdentityFlipAndRotated() {
        val identity = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f,
        )
        val verticalFlip = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, -1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 1f, 0f, 1f,
        )
        val rotated90 = floatArrayOf(
            0f, -1f, 0f, 0f,
            1f, 0f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 1f, 0f, 1f,
        )
        assertFalse(SpecialVideoMath.detectQuarterTurnFromTexMatrix(identity))
        assertFalse(SpecialVideoMath.detectQuarterTurnFromTexMatrix(verticalFlip))
        assertTrue(SpecialVideoMath.detectQuarterTurnFromTexMatrix(rotated90))
    }

    @Test
    fun fillCenterCropScale_preservesExactAspectRatioWithoutStretch() {
        // Raw 1920x1080 buffer rotated 90 deg into tall 1080x2400 portrait view:
        // Effective source aspect after rotation is 1080/1920 = 0.5625; target is 1080/2400 = 0.45.
        val crop = SpecialVideoMath.computeFillCenterCropScale(
            srcWidth = 1920,
            srcHeight = 1080,
            dstWidth = 1080,
            dstHeight = 2400,
            rotationDeg = 90,
            cropZoom = 1.0f,
        )
        // Display-space X corresponds to source Y when quarter-turned:
        val sampledSourceWidthPx = 1920f * crop.scaleX
        val sampledSourceHeightPx = 1080f * crop.scaleY
        val sampledDisplayAspect = sampledSourceHeightPx / sampledSourceWidthPx
        assertTrue("Expected zero stretch, got $sampledDisplayAspect", abs(sampledDisplayAspect - (1080f / 2400f)) < 0.002f)

        // 3.5x zoom on matched 1080p -> 1080p should crop both axes symmetrically to 1/3.5
        val teleCrop = SpecialVideoMath.computeFillCenterCropScale(
            srcWidth = 1920,
            srcHeight = 1080,
            dstWidth = 1920,
            dstHeight = 1080,
            rotationDeg = 0,
            cropZoom = 3.5f,
        )
        assertEquals(1f / 3.5f, teleCrop.scaleX, 0.002f)
        assertEquals(1f / 3.5f, teleCrop.scaleY, 0.002f)
    }

    @Test
    fun mirrorPreviewTransform_rotatesOnlyWhenTexMatrixIsUnrotated() {
        val unrotated = SpecialVideoMath.computeMirrorPreviewTransform(
            srcWidth = 1920,
            srcHeight = 1080,
            viewWidth = 1080,
            viewHeight = 1920,
            sensorOrientationDeg = 90,
            displayRotationDeg = 0,
            texMatrixHasQuarterTurn = false,
        )
        assertEquals(90, unrotated.rotationDeg)
        assertEquals(1f, unrotated.cropScaleX, 0.01f)
        assertEquals(1f, unrotated.cropScaleY, 0.01f)

        val preRotated = SpecialVideoMath.computeMirrorPreviewTransform(
            srcWidth = 1920,
            srcHeight = 1080,
            viewWidth = 1080,
            viewHeight = 1920,
            sensorOrientationDeg = 90,
            displayRotationDeg = 0,
            texMatrixHasQuarterTurn = true,
        )
        assertEquals(0, preRotated.rotationDeg)
    }

    @Test
    fun intersectAeFpsRanges_picksSharedFixedRange() {
        val main = listOf(
            SpecialVideoMath.FpsRange(15, 30),
            SpecialVideoMath.FpsRange(24, 24),
            SpecialVideoMath.FpsRange(30, 30),
        )
        val wide = listOf(
            SpecialVideoMath.FpsRange(15, 30),
            SpecialVideoMath.FpsRange(24, 24),
        )
        val chosen = SpecialVideoMath.intersectAeFpsRanges(main, wide, desiredFps = 30)
        assertEquals(SpecialVideoMath.FpsRange(15, 30), chosen)
    }

    @Test
    fun selectCommonVideoSize_prefersCommon1080p() {
        val main = listOf(
            SpecialVideoMath.VideoDims(1920, 1080),
            SpecialVideoMath.VideoDims(1280, 720),
            SpecialVideoMath.VideoDims(1440, 1080),
        )
        val wide = listOf(
            SpecialVideoMath.VideoDims(1920, 1080),
            SpecialVideoMath.VideoDims(1280, 720),
        )
        val picked = SpecialVideoMath.selectCommonVideoSize(
            mainSizes = main,
            wideSizes = wide,
            preferred = SpecialVideoMath.VideoDims(1920, 1080),
        )
        assertEquals(SpecialVideoMath.VideoDims(1920, 1080), picked)
    }

    @Test
    fun resolveLensRouting_neverExposesBlackWideLayer() {
        // Wide stream NOT live + no logical zoom-out -> stay safely on 1x (never black!)
        val noWide = SpecialVideoMath.resolveLensRouting(
            requestedZoom = 0.5f,
            hasLiveWideStream = false,
            mainMinZoomRatio = 1.0f,
            mainMaxZoomRatio = 8.0f,
            isRecording = false,
        )
        assertFalse(noWide.showWideLayer)
        assertEquals(1.0f, noWide.mainDigitalZoomRatio, 0.001f)

        // Wide stream NOT live during preview, logical camera supports 0.5x -> zoom out via main sensor
        val logicalZoomOut = SpecialVideoMath.resolveLensRouting(
            requestedZoom = 0.5f,
            hasLiveWideStream = false,
            mainMinZoomRatio = 0.5f,
            mainMaxZoomRatio = 8.0f,
            isRecording = false,
        )
        assertFalse(logicalZoomOut.showWideLayer)
        assertEquals(0.5f, logicalZoomOut.mainDigitalZoomRatio, 0.001f)

        // Live wide stream available -> crossfade cleanly to wide layer
        val liveWide = SpecialVideoMath.resolveLensRouting(
            requestedZoom = 0.5f,
            hasLiveWideStream = true,
            mainMinZoomRatio = 1.0f,
            mainMaxZoomRatio = 8.0f,
            isRecording = true,
        )
        assertTrue(liveWide.showWideLayer)
        assertEquals(1.0f, liveWide.mainDigitalZoomRatio, 0.001f)

        // 3.5x telephoto during recording keeps physical 1x sensor uncropped and scales preview 3.5x
        val tele = SpecialVideoMath.resolveLensRouting(
            requestedZoom = 3.5f,
            hasLiveWideStream = true,
            mainMinZoomRatio = 0.5f,
            mainMaxZoomRatio = 8.0f,
            isRecording = true,
        )
        assertFalse(tele.showWideLayer)
        assertEquals(1.0f, tele.mainDigitalZoomRatio, 0.001f)
        assertEquals(3.5f, tele.mainPreviewScale, 0.001f)
    }

    @Test
    fun timeline_tracksSeparateClockOffsetsPerStream() {
        val timeline = SpecialVideoRecordingTimeline()
        timeline.reset(includeTelephoto = true)

        val mainOff = timeline.resolveStreamTimestampOffsetNs(
            SpecialVideoRecordingTimeline.StreamId.MAIN,
            1_000_000_000L,
        )
        val wideOff = timeline.resolveStreamTimestampOffsetNs(
            SpecialVideoRecordingTimeline.StreamId.ULTRA_WIDE,
            5_000_000_000L,
        )
        // Subsequent queries must stay pinned to each stream's own clock domain
        assertEquals(
            1_000_000_000L,
            timeline.resolveStreamTimestampOffsetNs(SpecialVideoRecordingTimeline.StreamId.MAIN, 2_000_000_000L),
        )
        assertEquals(
            5_000_000_000L,
            timeline.resolveStreamTimestampOffsetNs(SpecialVideoRecordingTimeline.StreamId.ULTRA_WIDE, 9_000_000_000L),
        )
        assertEquals(1_000_000_000L, mainOff)
        assertEquals(5_000_000_000L, wideOff)
    }

    @Test
    fun encoderOutputGeometry_bakesUprightOrientationWithZeroMetadata() {
        val portrait = SpecialVideoMath.computeEncoderOutputGeometry(
            cameraWidth = 1920,
            cameraHeight = 1080,
            orientationHintDeg = 90,
            bakeUpright = true,
        )
        assertEquals(1080, portrait.outWidth)
        assertEquals(1920, portrait.outHeight)
        assertEquals(90, portrait.glRotationDeg)
        assertEquals(0, portrait.muxerOrientationHint)

        val portraitInverted = SpecialVideoMath.computeEncoderOutputGeometry(
            cameraWidth = 1920,
            cameraHeight = 1080,
            orientationHintDeg = 270,
            bakeUpright = true,
        )
        assertEquals(1080, portraitInverted.outWidth)
        assertEquals(1920, portraitInverted.outHeight)
        assertEquals(270, portraitInverted.glRotationDeg)
        assertEquals(0, portraitInverted.muxerOrientationHint)

        val landscape = SpecialVideoMath.computeEncoderOutputGeometry(
            cameraWidth = 1920,
            cameraHeight = 1080,
            orientationHintDeg = 0,
            bakeUpright = true,
        )
        assertEquals(1920, landscape.outWidth)
        assertEquals(1080, landscape.outHeight)
        assertEquals(0, landscape.glRotationDeg)
        assertEquals(0, landscape.muxerOrientationHint)

        val landscapeFlipped = SpecialVideoMath.computeEncoderOutputGeometry(
            cameraWidth = 1920,
            cameraHeight = 1080,
            orientationHintDeg = 180,
            bakeUpright = true,
        )
        assertEquals(1920, landscapeFlipped.outWidth)
        assertEquals(1080, landscapeFlipped.outHeight)
        assertEquals(180, landscapeFlipped.glRotationDeg)
        assertEquals(0, landscapeFlipped.muxerOrientationHint)

        val fallback = SpecialVideoMath.computeEncoderOutputGeometry(
            cameraWidth = 1920,
            cameraHeight = 1080,
            orientationHintDeg = 90,
            bakeUpright = false,
        )
        assertEquals(1920, fallback.outWidth)
        assertEquals(1080, fallback.outHeight)
        assertEquals(0, fallback.glRotationDeg)
        assertEquals(90, fallback.muxerOrientationHint)
    }

    @Test
    fun shaderCropScale_preventsDoubleRotationAndStretchAcrossQuarterTurns() {
        // Baked portrait 1080x1920 from landscape 1920x1080 buffer (standard unrotated texMatrix)
        val portrait = SpecialVideoMath.computeShaderCropScale(
            srcWidth = 1920,
            srcHeight = 1080,
            dstWidth = 1080,
            dstHeight = 1920,
            rotationDeg = 90,
            texMatrixHasQuarterTurn = false,
            cropZoom = 1f,
        )
        assertEquals(90, portrait.rotationDeg)
        assertEquals(1f, portrait.cropScaleX, 0.002f)
        assertEquals(1f, portrait.cropScaleY, 0.002f)

        // When uTexMatrix already applies a 90 deg turn, suppress second rotation and keep 1:1 crop
        val preRotated = SpecialVideoMath.computeShaderCropScale(
            srcWidth = 1920,
            srcHeight = 1080,
            dstWidth = 1080,
            dstHeight = 1920,
            rotationDeg = 90,
            texMatrixHasQuarterTurn = true,
            cropZoom = 1f,
        )
        assertEquals(0, preRotated.rotationDeg)
        assertEquals(1f, preRotated.cropScaleX, 0.002f)
        assertEquals(1f, preRotated.cropScaleY, 0.002f)

        // 4:3 buffer (1440x1080) rotated 90 deg into portrait 16:9 (1080x1920):
        // effective upright source is 1080x1440 (0.75), target is 0.5625 -> display X cropped to 0.75
        val crop4x3 = SpecialVideoMath.computeShaderCropScale(
            srcWidth = 1440,
            srcHeight = 1080,
            dstWidth = 1080,
            dstHeight = 1920,
            rotationDeg = 90,
            texMatrixHasQuarterTurn = false,
            cropZoom = 1f,
        )
        assertEquals(90, crop4x3.rotationDeg)
        assertEquals(0.75f, crop4x3.cropScaleX, 0.002f)
        assertEquals(1f, crop4x3.cropScaleY, 0.002f)

        // Tall 20:9 preview (1080x2400) from 1920x1080 buffer with quarter-turned texMatrix
        val tallMirror = SpecialVideoMath.computeMirrorPreviewTransform(
            srcWidth = 1920,
            srcHeight = 1080,
            viewWidth = 1080,
            viewHeight = 2400,
            sensorOrientationDeg = 90,
            displayRotationDeg = 0,
            texMatrixHasQuarterTurn = true,
        )
        assertEquals(0, tallMirror.rotationDeg)
        assertEquals(0.8f, tallMirror.cropScaleX, 0.002f)
        assertEquals(1f, tallMirror.cropScaleY, 0.002f)
    }
}
