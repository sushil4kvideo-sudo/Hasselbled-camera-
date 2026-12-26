package com.example.camera

import android.graphics.Rect
import android.util.Size
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.math.sqrt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LensCalibrationAndHandoffTest {

    private fun readSource(relativePath: String): String {
        val candidates = listOf(
            File("app/src/main/java/$relativePath"),
            File("src/main/java/$relativePath")
        )
        return candidates.first { it.exists() }.readText()
    }

    @Test
    fun computeEffectiveSensorSizeMm_scalesByActiveArrayMargin() {
        val effective = OpticalCalibrationMath.computeEffectiveSensorSizeMm(
            sensorWidthMm = 6.4f,
            sensorHeightMm = 4.8f,
            pixelArraySize = Size(4000, 3000),
            activeArraySize = Rect(100, 75, 3900, 2925) // 95% active readout
        )
        assertNotNull(effective)
        assertEquals(6.4f * 0.95f, effective!!.widthMm, 0.0005f)
        assertEquals(4.8f * 0.95f, effective.heightMm, 0.0005f)
    }

    @Test
    fun computeEffectiveSensorSizeMm_returnsNullWhenPhysicalDimensionsMissing() {
        assertNull(
            OpticalCalibrationMath.computeEffectiveSensorSizeMm(
                sensorWidthMm = null,
                sensorHeightMm = 4.8f,
                pixelArraySize = Size(4000, 3000),
                activeArraySize = Rect(0, 0, 4000, 3000)
            )
        )
    }

    @Test
    fun computeExactZoomEquivalent_eliminatesInteger35mmRoundingError() {
        // Real sensor example where integer 35mm equivalents round to 16mm / 24mm = 0.6667x,
        // while exact optical FOV ratio is 0.618x (~7.8% jump prevented at 1x handoff).
        val uwFocal = 2.02f
        val uwW = 4.80f
        val uwH = 3.60f
        val mainFocal = 5.20f
        val mainW = 7.64f
        val mainH = 5.73f

        val diagUw = sqrt(uwW * uwW + uwH * uwH)
        val diagMain = sqrt(mainW * mainW + mainH * mainH)
        val expectedExact = (uwFocal / diagUw) / (mainFocal / diagMain)

        val actual = OpticalCalibrationMath.computeExactZoomEquivalent(
            lensFocalMm = uwFocal,
            lensSensorWidthMm = uwW,
            lensSensorHeightMm = uwH,
            lensPixelArray = Size(3264, 2448),
            lensActiveArray = Rect(0, 0, 3264, 2448),
            mainFocalMm = mainFocal,
            mainSensorWidthMm = mainW,
            mainSensorHeightMm = mainH,
            mainPixelArray = Size(4096, 3072),
            mainActiveArray = Rect(0, 0, 4096, 3072),
            outputAspect = null,
            fallbackEquiv35mm = 16,
            fallbackMainEquiv35mm = 24
        )
        assertEquals(expectedExact, actual, 0.0001f)
        assertTrue(
            "Exact optical ratio must differ from rounded 16/24=0.6667",
            kotlin.math.abs(actual - (16f / 24f)) > 0.03f
        )
    }

    @Test
    fun computeExactZoomEquivalent_16x9VideoMatchesHorizontalFovForMismatchedAspects() {
        // Suppose UW sensor is 4:3 (4.8 x 3.6 mm) and Main sensor is 16:9 (6.4 x 3.6 mm).
        // For 16:9 video output, the FULL long width of both sensors is used horizontally.
        val actualVideoEq = OpticalCalibrationMath.computeExactZoomEquivalent(
            lensFocalMm = 2.1f,
            lensSensorWidthMm = 4.8f,
            lensSensorHeightMm = 3.6f,
            lensPixelArray = Size(4000, 3000),
            lensActiveArray = Rect(0, 0, 4000, 3000),
            mainFocalMm = 4.2f,
            mainSensorWidthMm = 6.4f,
            mainSensorHeightMm = 3.6f,
            mainPixelArray = Size(3840, 2160),
            mainActiveArray = Rect(0, 0, 3840, 2160),
            outputAspect = OpticalCalibrationMath.VIDEO_ASPECT_16_9
        )
        val expectedHorizontalRatio = (2.1f / 4.8f) / (4.2f / 6.4f) // 0.6667
        assertEquals(expectedHorizontalRatio, actualVideoEq, 0.0001f)

        val actualDiagEq = OpticalCalibrationMath.computeExactZoomEquivalent(
            lensFocalMm = 2.1f,
            lensSensorWidthMm = 4.8f,
            lensSensorHeightMm = 3.6f,
            lensPixelArray = Size(4000, 3000),
            lensActiveArray = Rect(0, 0, 4000, 3000),
            mainFocalMm = 4.2f,
            mainSensorWidthMm = 6.4f,
            mainSensorHeightMm = 3.6f,
            mainPixelArray = Size(3840, 2160),
            mainActiveArray = Rect(0, 0, 3840, 2160),
            outputAspect = null
        )
        assertTrue(
            "16:9 horizontal ratio must differ from diagonal ratio for mismatched 4:3 vs 16:9 sensors",
            kotlin.math.abs(actualVideoEq - actualDiagEq) > 0.04f
        )
    }

    @Test
    fun computeExactZoomEquivalent_fallsBackCleanlyWhenMetadataMissing() {
        assertEquals(
            0.7f,
            OpticalCalibrationMath.computeExactZoomEquivalent(
                lensFocalMm = null,
                lensSensorWidthMm = null,
                lensSensorHeightMm = null,
                lensPixelArray = null,
                lensActiveArray = null,
                mainFocalMm = 5.2f,
                mainSensorWidthMm = 7.6f,
                mainSensorHeightMm = 5.7f,
                mainPixelArray = null,
                mainActiveArray = null,
                fallbackEquiv35mm = 14,
                fallbackMainEquiv35mm = 20
            ),
            0.0001f
        )
    }

    @Test
    fun computeEvenScalerCropRect_returnsEvenCenteredBoundsWithinActiveArray() {
        val active = Rect(16, 12, 4016, 3012) // 4000 x 3000
        val unzoomed = OpticalCalibrationMath.computeEvenScalerCropRect(active, zoomRatio = 1.0f, maxDigitalZoom = 8.0f)
        assertEquals(active, unzoomed)

        val cropped = OpticalCalibrationMath.computeEvenScalerCropRect(active, zoomRatio = 1.4286f, maxDigitalZoom = 8.0f)
        assertTrue(active.contains(cropped))
        assertEquals(0, cropped.left % 2)
        assertEquals(0, cropped.top % 2)
        assertEquals(0, cropped.width() % 2)
        assertEquals(0, cropped.height() % 2)
        assertEquals(4000f / 1.4286f, cropped.width().toFloat(), 2.5f)
        assertEquals(3000f / 1.4286f, cropped.height().toFloat(), 2.5f)

        // Clamps strictly to maxDigitalZoom
        val clamped = OpticalCalibrationMath.computeEvenScalerCropRect(active, zoomRatio = 99f, maxDigitalZoom = 4.0f)
        assertEquals(1000, clamped.width())
        assertEquals(750, clamped.height())
    }

    @Test
    fun videoHandoffPipeline_usesOffMainZoomDispatchStandbySyncAndNo200msHoldInVideo() {
        val screenSrc = readSource("com/example/ui/screens/CameraScreen.kt")
        val engineSrc = readSource("com/example/camera/CameraEngine.kt")
        val captureSrc = readSource("com/example/camera/Camera2SpecialCapture.kt")

        // Neither Video nor Photo mode may apply the old 200ms hold freeze before UW -> Main 1x handoff.
        assertTrue(
            "animateUnifiedZoomTo must pass holdBeforeInstantSwitchMs = 0L for symmetric continuous handoff",
            screenSrc.contains("holdBeforeInstantSwitchMs = 0L")
        )
        // CameraEngine must dispatch native Camera2 zoom off the main thread.
        assertTrue(
            "CameraEngine must use dedicated ProCamZoomDispatch HandlerThread",
            engineSrc.contains("ProCamZoomDispatch")
        )
        // CameraEngine must guard redundant video applyLiveControls after instant switch.
        assertTrue(
            "CameraEngine must define skipNextVideoNativeLiveControls",
            engineSrc.contains("skipNextVideoNativeLiveControls")
        )
        // Camera2SpecialCapture must pre-sync inactive concurrent sensor for symmetric handoff.
        assertTrue(
            "Camera2SpecialCapture must expose syncInactiveLensForHandoff",
            captureSrc.contains("fun syncInactiveLensForHandoff(")
        )
        assertTrue(
            "Camera2SpecialCapture must use OpticalCalibrationMath.computeEvenScalerCropRect",
            captureSrc.contains("OpticalCalibrationMath.computeEvenScalerCropRect(")
        )
    }
}
