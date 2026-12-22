package com.example.camera

import com.example.data.CameraHardwareCaps
import com.example.data.VideoFrameRate
import com.example.data.VideoResolution
import com.example.ui.selectDefaultNormalVideoConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class NormalVideoDefaultResolutionTest {

    @Test
    fun selects4k30fps_whenSupported() {
        val caps = CameraHardwareCaps(
            supportedVideoResolutions = listOf(
                VideoResolution.RES_720P,
                VideoResolution.RES_1080P,
                VideoResolution.RES_4K
            ),
            supportedFpsByRes = mapOf(
                VideoResolution.RES_720P to listOf(VideoFrameRate.FPS_24, VideoFrameRate.FPS_30, VideoFrameRate.FPS_60),
                VideoResolution.RES_1080P to listOf(VideoFrameRate.FPS_24, VideoFrameRate.FPS_30, VideoFrameRate.FPS_60),
                VideoResolution.RES_4K to listOf(VideoFrameRate.FPS_24, VideoFrameRate.FPS_30, VideoFrameRate.FPS_60)
            )
        )
        val (res, fps) = selectDefaultNormalVideoConfig(caps)
        assertEquals(VideoResolution.RES_4K, res)
        assertEquals(VideoFrameRate.FPS_30, fps)
    }

    @Test
    fun fallsBackTo1080p30fps_when4kUnsupported() {
        val caps = CameraHardwareCaps(
            supportedVideoResolutions = listOf(
                VideoResolution.RES_720P,
                VideoResolution.RES_1080P
            ),
            supportedFpsByRes = mapOf(
                VideoResolution.RES_720P to listOf(VideoFrameRate.FPS_30),
                VideoResolution.RES_1080P to listOf(VideoFrameRate.FPS_30, VideoFrameRate.FPS_60)
            )
        )
        val (res, fps) = selectDefaultNormalVideoConfig(caps)
        assertEquals(VideoResolution.RES_1080P, res)
        assertEquals(VideoFrameRate.FPS_30, fps)
    }

    @Test
    fun fallsBackTo720pOrFirstFps_whenOnlyLimitedConfigAvailable() {
        val caps = CameraHardwareCaps(
            supportedVideoResolutions = listOf(VideoResolution.RES_720P),
            supportedFpsByRes = mapOf(
                VideoResolution.RES_720P to listOf(VideoFrameRate.FPS_60)
            )
        )
        val (res, fps) = selectDefaultNormalVideoConfig(caps)
        assertEquals(VideoResolution.RES_720P, res)
        assertEquals(VideoFrameRate.FPS_60, fps)
    }

    @Test
    fun prefers4k30_evenWhenListOrderIsReversed() {
        val caps = CameraHardwareCaps(
            supportedVideoResolutions = listOf(
                VideoResolution.RES_4K,
                VideoResolution.RES_1080P,
                VideoResolution.RES_720P
            ),
            supportedFpsByRes = mapOf(
                VideoResolution.RES_4K to listOf(VideoFrameRate.FPS_60, VideoFrameRate.FPS_30)
            )
        )
        val (res, fps) = selectDefaultNormalVideoConfig(caps)
        assertEquals(VideoResolution.RES_4K, res)
        assertEquals(VideoFrameRate.FPS_30, fps)
    }

    @Test
    fun viewModel_respectsUserOverrideAndAppliesDefaultInNormalVideo() {
        val vmFile = listOf(
            File("app/src/main/java/com/example/ui/CameraViewModel.kt"),
            File("../app/src/main/java/com/example/ui/CameraViewModel.kt")
        ).first { it.exists() }.readText()

        assertTrue(vmFile.contains("private var userSelectedVideoResolution: Boolean = false"))
        assertTrue(vmFile.contains("private var userSelectedVideoFrameRate: Boolean = false"))
        assertTrue(vmFile.contains("selectDefaultNormalVideoConfig(state.hardwareCaps)"))
        assertTrue(vmFile.contains("selectDefaultNormalVideoConfig(caps)"))
    }
}
