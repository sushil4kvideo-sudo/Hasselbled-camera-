package com.example.camera

import com.example.data.CameraSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PortraitVideoBlurAndInstantSwitchTest {

    private fun readSource(relPath: String): String {
        val f = File(relPath)
        val alt = File("app/$relPath")
        val target = when {
            f.exists() -> f
            alt.exists() -> alt
            else -> throw AssertionError("Source file not found: $relPath")
        }
        return target.readText()
    }

    @Test
    fun instantSwitch_defaultsToOffAndPersistsUserPreference() {
        assertFalse("CameraSettings default must have Instant Switch OFF", CameraSettings().instantLensSwitchEnabled)

        val repoSrc = readSource("src/main/java/com/example/data/SettingsRepository.kt")
        val falseFallbackCount = repoSrc.split("prefs[Keys.VIDEO_INSTANT_LENS_SWITCH] ?: false").size - 1
        assertEquals(
            "Both SettingsRepository read paths must default Instant Switch to false",
            2,
            falseFallbackCount
        )
        assertFalse(
            "SettingsRepository must not fall back to true for Instant Switch",
            repoSrc.contains("prefs[Keys.VIDEO_INSTANT_LENS_SWITCH] ?: true")
        )
        assertTrue(
            "SettingsRepository must still persist user Instant Switch selection",
            repoSrc.contains("prefs[Keys.VIDEO_INSTANT_LENS_SWITCH] = next.instantLensSwitchEnabled")
        )

        val engineSrc = readSource("src/main/java/com/example/camera/CameraEngine.kt")
        assertTrue(
            "Instant lens handoff in bindCamera must respect instantLensSwitchEnabled and exclude PORTRAIT_VIDEO",
            engineSrc.contains("if (state.settings.instantLensSwitchEnabled &&\n            state.activeMoreSubMode != MoreSubMode.PORTRAIT_VIDEO &&")
        )
    }

    @Test
    fun portraitVideo_neverShowsRawInstantLensPreviewOverlay() {
        val engineSrc = readSource("src/main/java/com/example/camera/CameraEngine.kt")
        val screenSrc = readSource("src/main/java/com/example/ui/screens/CameraScreen.kt")

        assertTrue(
            "resolveInstantStandbyPair must return null in PORTRAIT_VIDEO",
            engineSrc.contains("state.activeMoreSubMode == MoreSubMode.PORTRAIT_VIDEO")
        )
        assertTrue(
            "onPreviewFrameAvailable must not show raw overlay during PORTRAIT_VIDEO",
            engineSrc.contains("latestCameraUiState?.activeMoreSubMode != MoreSubMode.PORTRAIT_VIDEO")
        )
        assertTrue(
            "bindYuvVideoPreview onStarted must only enable native preview source when standby pair is active outside PORTRAIT_VIDEO",
            engineSrc.contains("if (instantStandbyPair != null && state.activeMoreSubMode != MoreSubMode.PORTRAIT_VIDEO)")
        )
        assertTrue(
            "CameraScreen must not mount InstantLensPreviewView over Portrait Video or live EIS+ Video preview",
            screenSrc.contains("state.activeMoreSubMode != MoreSubMode.PORTRAIT_VIDEO &&") &&
                screenSrc.contains("!state.isVideoActive &&")
        )
    }

    @Test
    fun refineSelfieAlpha_sanitizesNonFiniteModelOutputs() {
        val raw = floatArrayOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, 0.0f, 0.5f, 1.0f)
        val out = FloatArray(raw.size)

        PortraitMaskMath.refineSelfieAlpha(raw, out, raw.size)

        for (i in out.indices) {
            assertTrue("Output[$i] must be finite", out[i].isFinite())
            assertTrue("Output[$i] must stay within [0, 1]", out[i] in 0f..1f)
        }
        assertEquals(0f, out[0], 0.0001f)
        assertEquals(0f, out[1], 0.0001f)
        assertEquals(0f, out[2], 0.0001f)
        assertEquals(0f, out[3], 0.0001f)
        assertTrue("Mid confidence must remain smooth for hair edges", out[4] in 0.1f..0.9f)
        assertEquals(1f, out[5], 0.0001f)
    }

    @Test
    fun portraitAiAndVideoPipeline_hardenStartupFallbackAndMaskRecovery() {
        val aiSrc = readSource("src/main/java/com/example/camera/PortraitAiEngine.kt")
        val pipelineSrc = readSource("src/main/java/com/example/camera/CustomVideoPipeline.kt")

        assertTrue(
            "PortraitAiEngine must ensure LiteRT session before popping frame slot",
            aiSrc.indexOf("val session = ensureRealtimeSession()") < aiSrc.indexOf("val slot: PendingYuvSlot")
        )
        assertTrue(
            "PortraitAiEngine must validate warm-up outputs for finiteness and fall back to uncached plain CPU",
            aiSrc.contains("isWarmupOutputFinite(") &&
                aiSrc.contains("uncached fallback") &&
                aiSrc.contains("realtimeInitFailCount")
        )
        assertTrue(
            "CustomVideoPipeline must recover hasUploadedMask after transient freshness dip",
            pipelineSrc.contains("else if (!hasUploadedMask && latestMask.lensKey == uploadedMaskLensKey)") &&
                pipelineSrc.contains("Mask rejected by freshness/lens check")
        )
    }
}
