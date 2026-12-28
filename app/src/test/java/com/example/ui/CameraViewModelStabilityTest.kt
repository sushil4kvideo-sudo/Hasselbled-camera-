package com.example.ui

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.data.CameraHardwareCaps
import com.example.data.MoreSubMode
import com.example.data.PrimaryMode
import com.example.data.VideoFrameRate
import com.example.data.VideoResolution
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CameraViewModelStabilityTest {

    private lateinit var viewModel: CameraViewModel

    @Before
    fun setUp() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        viewModel = CameraViewModel(app)
    }

    @Test
    fun rapidFocusPoints_generateUniqueMonotonicKeys() {
        viewModel.showFocusPoint(100f, 200f)
        val firstKey = viewModel.uiState.value.focusPoint?.key
        viewModel.showFocusPoint(120f, 220f)
        val secondKey = viewModel.uiState.value.focusPoint?.key

        assertNotNull(firstKey)
        assertNotNull(secondKey)
        assertNotEquals(firstKey, secondKey)
        assertTrue(secondKey!! > firstKey!!)
    }

    @Test
    fun selectMoreSubMode_isBlockedWhileRecordingOrProcessing() {
        viewModel.selectPrimaryMode(PrimaryMode.VIDEO)
        viewModel.onRecordingStarted()
        viewModel.selectMoreSubMode(MoreSubMode.NIGHT)

        assertEquals(PrimaryMode.VIDEO, viewModel.uiState.value.primaryMode)
        assertNull(viewModel.uiState.value.activeMoreSubMode)

        viewModel.onRecordingStopped()
        viewModel.setProcessingCapture(true)
        viewModel.selectMoreSubMode(MoreSubMode.PANO)

        assertEquals(PrimaryMode.VIDEO, viewModel.uiState.value.primaryMode)
        assertNull(viewModel.uiState.value.activeMoreSubMode)
    }

    @Test
    fun exitMoreSubMode_fromPortraitVideo_validatesRestoredFps() {
        val caps = CameraHardwareCaps(
            supportedVideoResolutions = listOf(VideoResolution.RES_1080P, VideoResolution.RES_4K),
            supportedFpsByRes = mapOf(
                VideoResolution.RES_1080P to listOf(VideoFrameRate.FPS_30, VideoFrameRate.FPS_60),
                VideoResolution.RES_4K to listOf(VideoFrameRate.FPS_30)
            )
        )
        viewModel.updateHardwareCaps(caps)
        viewModel.setVideoResolution(VideoResolution.RES_4K)
        viewModel.selectMoreSubMode(MoreSubMode.PORTRAIT_VIDEO)
        viewModel.setVideoFrameRate(VideoFrameRate.FPS_60)
        viewModel.exitMoreSubMode()

        assertEquals(VideoResolution.RES_4K, viewModel.uiState.value.videoResolution)
        assertEquals(VideoFrameRate.FPS_30, viewModel.uiState.value.videoFrameRate)
    }

    @Test
    fun toggleActionAndTripodModes_updateStateAndEmitToast() {
        viewModel.toggleActionMode()
        assertTrue(viewModel.uiState.value.actionModeEnabled)
        assertNotNull(viewModel.uiState.value.statusToast)

        viewModel.toggleNightTripodMode()
        assertTrue(viewModel.uiState.value.nightTripodMode)
        assertNotNull(viewModel.uiState.value.statusToast)
    }

    @Test
    fun rapidCaptureFlash_keepsFlashActiveImmediately() {
        viewModel.triggerCaptureFlash()
        viewModel.triggerCaptureFlash()
        assertTrue(viewModel.uiState.value.isCapturingFlash)
    }
}
