package com.example.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

class AdaptiveVideoSharpnessEngineTest {

    private fun readSource(relativePath: String): String {
        val candidates = listOf(
            File(relativePath),
            File("app/$relativePath"),
            File("../$relativePath")
        )
        return candidates.firstOrNull { it.exists() }?.readText()
            ?: error("Could not locate $relativePath from ${File(".").absolutePath}")
    }

    @Test
    fun zoomCurve_hitsReferenceTargetsAndIsContinuouslyMonotonic() {
        assertEquals(1.00f, AdaptiveVideoSharpnessMath.computeZoomSharpnessCurve(1.0f), 0.005f)
        assertEquals(0.68f, AdaptiveVideoSharpnessMath.computeZoomSharpnessCurve(2.0f), 0.015f)
        assertEquals(0.36f, AdaptiveVideoSharpnessMath.computeZoomSharpnessCurve(3.0f), 0.015f)
        assertEquals(0.12f, AdaptiveVideoSharpnessMath.computeZoomSharpnessCurve(4.0f), 0.015f)
        assertEquals(0.0f, AdaptiveVideoSharpnessMath.computeZoomSharpnessCurve(5.0f), 0.0001f)
        assertEquals(0.0f, AdaptiveVideoSharpnessMath.computeZoomSharpnessCurve(6.0f), 0.0001f)
        assertEquals(0.0f, AdaptiveVideoSharpnessMath.computeZoomSharpnessCurve(10.0f), 0.0001f)

        // Check intermediate zoom values are strictly ordered and smooth (no jumps/reversals).
        var prev = AdaptiveVideoSharpnessMath.computeZoomSharpnessCurve(1.0f)
        var step = 1.05f
        while (step <= 6.5f) {
            val curr = AdaptiveVideoSharpnessMath.computeZoomSharpnessCurve(step)
            assertTrue("Curve must be non-increasing at ${step}x ($prev -> $curr)", curr <= prev + 1e-6f)
            assertTrue("Curve must not jump sharply at ${step}x (delta=${abs(prev - curr)})", abs(prev - curr) < 0.03f)
            prev = curr
            step += 0.05f
        }

        // Spot-check requested intermediate zoom points.
        val z15 = AdaptiveVideoSharpnessMath.computeZoomSharpnessCurve(1.5f)
        val z27 = AdaptiveVideoSharpnessMath.computeZoomSharpnessCurve(2.7f)
        val z35 = AdaptiveVideoSharpnessMath.computeZoomSharpnessCurve(3.5f)
        assertTrue("1.5x should sit smoothly between 1x and 2x (got $z15)", z15 in 0.80f..0.92f)
        assertTrue("2.7x should sit smoothly between 2x and 3x (got $z27)", z27 in 0.44f..0.56f)
        assertTrue("3.5x should sit smoothly between 3x and 4x (got $z35)", z35 in 0.22f..0.33f)
    }

    @Test
    fun resolutionProfiles_differentiate1080pAnd4kProperly() {
        val hd = AdaptiveVideoSharpnessMath.resolveParams(width = 1920, height = 1080, zoomRatio = 1.0f)
        val uhd = AdaptiveVideoSharpnessMath.resolveParams(width = 3840, height = 2160, zoomRatio = 1.0f)

        assertEquals(VideoSharpnessProfile.HD_1080P, hd.profile)
        assertEquals(VideoSharpnessProfile.UHD_4K, uhd.profile)

        // 1080p must significantly reduce excessive artificial edge sharpening compared to 4K.
        assertTrue(
            "1080p edgeScale (${hd.edgeScale}) should be substantially lower than 4K (${uhd.edgeScale})",
            hd.edgeScale < uhd.edgeScale * 0.72f
        )
        // 1080p emphasizes clean fine micro-texture and tighter NR texture guard for crisp natural detail.
        assertTrue("1080p microTextureGain should be higher than 4K", hd.microTextureGain > uhd.microTextureGain)
        assertTrue("1080p nrTextureGuard should protect fine hair/skin/fabric texture", hd.nrTextureGuard > uhd.nrTextureGuard)

        // 4K uses tighter sub-pixel sampling radii to avoid coarse halos and preserve genuine fine detail.
        assertTrue("4K card radius should be tighter than 1080p", uhd.cardRadiusPx < hd.cardRadiusPx)
        assertTrue("4K diag radius should be tighter than 1080p", uhd.diagRadiusPx < hd.diagRadiusPx)
        assertTrue("4K base halo limit should be stricter than 1080p", uhd.haloLimit < hd.haloLimit)
    }

    @Test
    fun lensOpticsAndIsoNoiseAdaptation_protectNaturalTextureAndAvoidAmplifyingNoise() {
        val main = AdaptiveVideoSharpnessMath.resolveParams(
            width = 3840, height = 2160, zoomRatio = 1.0f,
            lensOptics = AdaptiveLensOptics.DEFAULT_MAIN, noiseFactor = 0f
        )
        val uw = AdaptiveVideoSharpnessMath.resolveParams(
            width = 3840, height = 2160, zoomRatio = 1.0f,
            lensOptics = AdaptiveLensOptics.fromFocalLength(14, isFrontCamera = false, isUltraWideHint = true),
            noiseFactor = 0f
        )
        val front = AdaptiveVideoSharpnessMath.resolveParams(
            width = 3840, height = 2160, zoomRatio = 1.0f,
            lensOptics = AdaptiveLensOptics.fromFocalLength(26, isFrontCamera = true),
            noiseFactor = 0f
        )
        val lowLightNoise = AdaptiveVideoSharpnessMath.computeNoiseFactor(iso = 3200, exposureTimeNs = 33_000_000L)
        val brightNoise = AdaptiveVideoSharpnessMath.computeNoiseFactor(iso = 100, exposureTimeNs = 4_000_000L)
        assertEquals(0f, brightNoise, 0.001f)
        assertTrue("High ISO should increase noise pressure", lowLightNoise > 0.65f)

        val dim4k = AdaptiveVideoSharpnessMath.resolveParams(
            width = 3840, height = 2160, zoomRatio = 1.0f,
            lensOptics = AdaptiveLensOptics.DEFAULT_MAIN, noiseFactor = lowLightNoise
        )
        assertTrue("UW edge scale should be gentler than Main", uw.edgeScale < main.edgeScale)
        assertTrue("Front camera should apply skin-safe gentler sharpening", front.edgeScale < main.edgeScale)
        assertTrue("High ISO must raise noise coring threshold", dim4k.coringThreshold > main.coringThreshold)
        assertTrue("High ISO must soften artificial edge boost", dim4k.edgeScale < main.edgeScale)
        assertTrue("High ISO must keep NR texture guard active without disabling NR", dim4k.nrTextureGuard > 0.2f)
    }

    @Test
    fun microDetailResolve_coresFlatNoiseAndPreventsHalos() {
        val params1080 = AdaptiveVideoSharpnessMath.resolveParams(1920, 1080, zoomRatio = 1.0f)
        val params5x = AdaptiveVideoSharpnessMath.resolveParams(1920, 1080, zoomRatio = 5.0f)

        // Flat grain smaller than coring threshold should remain virtually untouched.
        val flatOut = AdaptiveVideoSharpnessMath.applyMicroDetailPreviewCpu(
            centerLuma = 0.502f, avgLuma = 0.500f, minLuma = 0.498f, maxLuma = 0.503f,
            params = params1080
        )
        assertTrue("Tiny flat noise must be cored out", abs(flatOut - 0.502f) < 0.0005f)

        // Genuine mid-contrast texture should receive clean, restrained lift.
        val texOut = AdaptiveVideoSharpnessMath.applyMicroDetailPreviewCpu(
            centerLuma = 0.56f, avgLuma = 0.50f, minLuma = 0.44f, maxLuma = 0.60f,
            params = params1080
        )
        assertTrue("Genuine texture at 1x should gain subtle definition", texOut > 0.56f)
        assertTrue("Halo clamp must bound output tightly", texOut <= 0.60f + params1080.haloLimit + 1e-5f)

        // High-contrast silhouette must not overshoot aggressively.
        val edgeOut = AdaptiveVideoSharpnessMath.applyMicroDetailPreviewCpu(
            centerLuma = 0.85f, avgLuma = 0.45f, minLuma = 0.10f, maxLuma = 0.85f,
            params = params1080
        )
        assertTrue("High-contrast silhouette overshoot must be tightly clamped", edgeOut - 0.85f <= params1080.haloLimit + 1e-5f)

        // At 5x zoom, all GPU sharpening & micro-detail must be exact 0.0 in both 1080p and 4K.
        val params5x4k = AdaptiveVideoSharpnessMath.resolveParams(3840, 2160, zoomRatio = 5.0f, userSharpness = 1.0f)
        assertEquals(0.0f, params5x.edgeScale, 0.0f)
        assertEquals(0.0f, params5x.microTextureGain, 0.0f)
        assertEquals(0.0f, params5x.sliderHaloExtra, 0.0f)
        assertEquals(0.0f, params5x4k.edgeScale, 0.0f)
        assertEquals(0.0f, params5x4k.microTextureGain, 0.0f)
        assertEquals(0.0f, params5x4k.sliderHaloExtra, 0.0f)
        val zoom5xOut = AdaptiveVideoSharpnessMath.applyMicroDetailPreviewCpu(
            centerLuma = 0.56f, avgLuma = 0.50f, minLuma = 0.44f, maxLuma = 0.60f,
            params = params5x
        )
        assertEquals("5x zoom micro-detail boost must be exact 0", 0.56f, zoom5xOut, 0.0f)
    }

    @Test
    fun controller_tracksZoomRapidlyAndSnapsOnLensSwitch() {
        val ctrl = AdaptiveSharpnessController()
        ctrl.updateResolution(3840, 2160)
        ctrl.snapForLensSwitch(AdaptiveLensOptics.DEFAULT_MAIN, zoomRatio = 1.0f, width = 3840, height = 2160)
        val initialEdge = ctrl.currentParams.edgeScale

        // Step zoom to 4.0x across ~10 frames (167 ms) -> should converge cleanly and smoothly.
        ctrl.updateZoom(4.0f)
        var tNs = 1_000_000_000L
        var prev = initialEdge
        repeat(10) {
            tNs += 16_666_667L
            val next = ctrl.step(tNs).edgeScale
            assertTrue("Edge scale must decrease smoothly toward 4x target", next <= prev + 1e-5f)
            prev = next
        }
        val expected4x = AdaptiveVideoSharpnessMath.resolveParams(3840, 2160, 4.0f).edgeScale
        assertTrue("Controller should converge near 4x rapidly (got $prev vs $expected4x)", abs(prev - expected4x) < 0.03f)

        // Lens switch to front camera at 1x should take effect immediately on frame 1.
        val snapped = ctrl.snapForLensSwitch(
            optics = AdaptiveLensOptics.fromFocalLength(26, isFrontCamera = true),
            zoomRatio = 1.0f,
            width = 1920,
            height = 1080
        )
        assertEquals(VideoSharpnessProfile.HD_1080P, snapped.profile)
        assertEquals(1.0f, snapped.zoomMultiplier, 0.001f)
    }

    @Test
    fun pipelineAndCameraEngine_wireAdaptiveSharpnessUniformsWithoutTouchingPhotoPipelines() {
        val pipelineSrc = readSource("src/main/java/com/example/camera/CustomVideoPipeline.kt")
        val engineSrc = readSource("src/main/java/com/example/camera/CameraEngine.kt")
        val photoPreviewSrc = readSource("src/main/java/com/example/camera/GlLutPreviewView.kt")
        val masterSrc = readSource("src/main/java/com/example/camera/MasterPipeline.kt")

        // All new uniforms must be declared, resolved for both shader programs, and uploaded.
        val uniforms = listOf(
            "uAdaptEdgeScale",
            "uAdaptMicroGain",
            "uAdaptCardRadius",
            "uAdaptDiagRadius",
            "uAdaptCoring",
            "uAdaptHaloLimit",
            "uAdaptSliderHaloExtra",
            "uAdaptNrTextureGuard"
        )
        for (u in uniforms) {
            assertTrue("Missing uniform declaration for $u", pipelineSrc.contains("uniform float $u;"))
            val lookups = pipelineSrc.lines().count { it.contains("glGetUniformLocation(") && it.contains("\"$u\"") }
            assertTrue("Expected >= 2 uniform lookups for $u (found $lookups)", lookups >= 2)
        }

        // Preserve user sharpness and NR sliders intact.
        assertTrue(pipelineSrc.contains("uEditSharpness * uAdaptEdgeScale"))
        assertTrue(pipelineSrc.contains("uEditNoiseReduction > 0.005"))
        assertTrue(pipelineSrc.contains("resolveAdaptiveMicroDetail("))
        assertTrue(pipelineSrc.contains("adaptiveSharpnessController.updateZoom("))

        // Unconditional 4-tap micro-detail pass, PDR, and AdaptiveShadow must NOT run on default 4K frames.
        assertFalse("Unconditional micro-detail pass must not force 4K FBO overhead", pipelineSrc.contains("adaptiveDetailAppliedF"))
        assertFalse("Unconditional micro-detail pass must not force 4K FBO overhead", pipelineSrc.contains("adaptiveDetailAppliedB"))
        assertFalse("PDR contrast-compensation layer must be removed from hot path", pipelineSrc.contains("uPdrStrength"))
        assertFalse("Adaptive shadow pass must be removed from hot path", pipelineSrc.contains("uAutoShadowRecovery"))
        assertTrue("heavySpatialShaderActive must only reflect user NR/Sharpness", pipelineSrc.contains("val heavySpatialShaderActive = editSpatialActive"))
        assertTrue("Stage 1 chroma NR must reuse d0..d7 instead of fetching uYTex 8 extra times", pipelineSrc.contains("d0 * d0 * negInv2CL"))
        assertTrue("Standby texture prewarm must not stall active 4K recording", pipelineSrc.contains("videoEncoder == null &&"))

        // CameraEngine must forward exact lens optics metadata.
        assertTrue(engineSrc.contains("AdaptiveLensOptics.fromFocalLength("))
        assertTrue(engineSrc.contains("yuvVideoPipeline.updateAdaptiveLensOptics("))

        // Photo pipelines must remain completely untouched.
        assertFalse("Photo preview shader must not reference adaptive video sharpness uniforms", photoPreviewSrc.contains("uAdaptEdgeScale"))
        assertFalse("Master photo pipeline must not reference AdaptiveSharpnessController", masterSrc.contains("AdaptiveSharpnessController"))
    }
}
