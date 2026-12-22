package com.example.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class VideoImageQualityAndAiAeTest {

    @Test
    fun videoImageQualityCurves_offIsZero_andLevelsIncreaseMonotonically() {
        val off = VideoImageQualityCurves.resolve(0, 0)
        assertEquals(0f, off.lumaDenoiseStrength, 1e-5f)
        assertEquals(0f, off.chromaDenoiseStrength, 1e-5f)
        assertEquals(0f, off.sharpenAmount, 1e-5f)
        assertEquals(0f, off.sharpenClamp, 1e-5f)

        var prev = off
        for (lvl in 1..4) {
            val cur = VideoImageQualityCurves.resolve(lvl, lvl)
            assertTrue("luma strength must rise at $lvl", cur.lumaDenoiseStrength > prev.lumaDenoiseStrength)
            assertTrue("luma sigma must rise at $lvl", cur.lumaRangeSigma > prev.lumaRangeSigma)
            assertTrue("luma radius must rise at $lvl", cur.lumaRadiusPx > prev.lumaRadiusPx)
            assertTrue("chroma strength must rise at $lvl", cur.chromaDenoiseStrength > prev.chromaDenoiseStrength)
            assertTrue("chroma sigma must rise at $lvl", cur.chromaRangeSigma > prev.chromaRangeSigma)
            assertTrue("chroma >= luma NR at $lvl", cur.chromaDenoiseStrength >= cur.lumaDenoiseStrength)
            assertTrue("sharpen amount must rise at $lvl", cur.sharpenAmount > prev.sharpenAmount)
            assertTrue("sharpen clamp must rise at $lvl", cur.sharpenClamp > prev.sharpenClamp)
            prev = cur
        }
    }

    @Test
    fun haloClampedSharpen_suppressesFlatNoise_enhancesEdges_andBoundsOvershoot() {
        val maxSharp = VideoImageQualityCurves.resolve(2, 4)
        val flatNoisy = VideoImageQualityCurves.applyHaloClampedSharpen(
            centerLuma = 0.504f,
            blurLuma = 0.500f,
            localMin = 0.495f,
            localMax = 0.505f,
            params = maxSharp
        )
        assertEquals("flat noise below coring must not be amplified", 0.504f, flatNoisy, 1e-4f)

        // Genuine edge enhances monotonically across levels 0..4 while remaining halo-bounded.
        var lastEdgeVal = 0f
        for (lvl in 0..4) {
            val p = VideoImageQualityCurves.resolve(2, lvl)
            val v = VideoImageQualityCurves.applyHaloClampedSharpen(
                centerLuma = 0.60f,
                blurLuma = 0.42f,
                localMin = 0.35f,
                localMax = 0.62f,
                params = p
            )
            val maxAllowed = (0.62f + p.sharpenClamp * 0.45f).coerceAtMost(1f)
            assertTrue("overshoot must stay clamped at level $lvl", v <= maxAllowed + 1e-5f)
            assertTrue("edge contrast must grow at level $lvl", v >= lastEdgeVal)
            lastEdgeVal = v
        }
        assertTrue("maximum sharpness must visibly boost real edge", lastEdgeVal > 0.65f)
    }

    @Test
    fun resolveForFrame_scales4kAnd8MpAppropriately_andPreserves1080pAndOff() {
        val base1080 = VideoImageQualityCurves.resolve(noiseReductionLevel = 2, sharpnessLevel = 2)
        val p1080 = VideoImageQualityCurves.resolveForFrame(2, 2, 1920, 1080)
        assertEquals("1080p must match baseline exactly", base1080, p1080)

        val p720 = VideoImageQualityCurves.resolveForFrame(2, 2, 1280, 720)
        assertEquals("720p must stay at baseline", base1080, p720)

        val p8mp = VideoImageQualityCurves.resolveForFrame(2, 2, 3264, 2448)
        val p4k = VideoImageQualityCurves.resolveForFrame(2, 2, 3840, 2160)

        assertTrue("8MP luma radius must exceed 1080p", p8mp.lumaRadiusPx > p1080.lumaRadiusPx)
        assertTrue("4K luma radius must exceed 8MP", p4k.lumaRadiusPx > p8mp.lumaRadiusPx)
        assertTrue("4K luma sigma must exceed 1080p", p4k.lumaRangeSigma > p1080.lumaRangeSigma)
        assertTrue("4K chroma sigma must exceed 1080p", p4k.chromaRangeSigma > p1080.chromaRangeSigma)
        assertTrue("4K sharpen coring must rise to suppress residual grain", p4k.sharpenCoring > p1080.sharpenCoring)
        assertTrue("4K luma strength stays bounded", p4k.lumaDenoiseStrength in p1080.lumaDenoiseStrength..1.0f)
        assertTrue("4K chroma strength stays bounded", p4k.chromaDenoiseStrength in p1080.chromaDenoiseStrength..1.0f)

        // Level 0 remains strictly disabled even at 4K.
        val off4k = VideoImageQualityCurves.resolveForFrame(0, 0, 3840, 2160)
        assertEquals(0f, off4k.lumaDenoiseStrength, 1e-5f)
        assertEquals(0f, off4k.chromaDenoiseStrength, 1e-5f)
        assertEquals(0f, off4k.sharpenAmount, 1e-5f)

        // Overshoot bound stays respected at 4K max sharpness.
        val maxSharp4k = VideoImageQualityCurves.resolveForFrame(2, 4, 3840, 2160)
        val sharpened = VideoImageQualityCurves.applyHaloClampedSharpen(
            centerLuma = 0.60f,
            blurLuma = 0.40f,
            localMin = 0.35f,
            localMax = 0.62f,
            params = maxSharp4k
        )
        assertTrue(sharpened <= (0.62f + maxSharp4k.sharpenClamp * 0.45f).coerceAtMost(1f) + 1e-5f)
    }

    @Test
    fun sceneFeatureExtractor_identifiesBrightDarkBacklitAndBalancedFrames() {
        val w = 64
        val h = 48

        val brightY = ByteArray(w * h) { 248.toByte() }
        val brightF = SceneFeatureExtractor.extractFromPackedYuv(brightY, w, h)
        assertNotNull(brightF)
        assertTrue(brightF!!.meanLuma > 0.95f)
        assertTrue(brightF.highlightClipRatio > 0.95f)
        assertEquals(1f, brightF.histogram8.sum(), 1e-3f)

        val darkY = ByteArray(w * h) { 28.toByte() }
        val darkF = SceneFeatureExtractor.extractFromPackedYuv(darkY, w, h)
        assertNotNull(darkF)
        assertTrue(darkF!!.meanLuma < 0.15f)
        assertTrue(darkF.darkRatio > 0.95f)

        val backlitY = ByteArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            if (x in (w / 4)..(w * 3 / 4) && y in (h / 4)..(h * 3 / 4)) 45.toByte() else 210.toByte()
        }
        val backlitF = SceneFeatureExtractor.extractFromPackedYuv(backlitY, w, h)
        assertNotNull(backlitF)
        assertTrue("backlight ratio should detect bright surround", backlitF!!.backlightRatio > 2.5f)

        val buf = java.nio.ByteBuffer.allocateDirect(backlitY.size).apply {
            put(backlitY)
            rewind()
        }
        val bufF = SceneFeatureExtractor.extractFromPackedYuvBuffers(buf, w, h)
        assertEquals(backlitF, bufF)
    }

    @Test
    fun aiAutoExposureController_correctsScenesSmoothlyAndRespects5FpsCadence() {
        val controller = AiAutoExposureController()
        assertTrue(controller.shouldSample(1000L))
        assertTrue("must throttle within 200ms", !controller.shouldSample(1100L))
        assertTrue("must allow next tick at 200ms", controller.shouldSample(1200L))

        val w = 64
        val h = 48
        val brightF = SceneFeatureExtractor.extractFromPackedYuv(ByteArray(w * h) { 246.toByte() }, w, h)!!
        val darkF = SceneFeatureExtractor.extractFromPackedYuv(ByteArray(w * h) { 30.toByte() }, w, h)!!
        val balancedF = SceneFeatureExtractor.extractFromPackedYuv(ByteArray(w * h) { 124.toByte() }, w, h)!!

        val dBright = controller.analyze(brightF, "rear_main", 0f, -2f, 2f)
        assertTrue("bright scene should recommend negative EV", dBright.targetDeltaEv < -0.4f)
        assertTrue("single 200ms tick must be rate-limited", abs(dBright.smoothedDeltaEv) <= 0.161f)
        assertEquals("Highlight recovery", dBright.sceneLabel)

        val dDark = controller.analyze(darkF, "rear_main", 0f, -2f, 2f)
        assertTrue("dark scene should recommend positive EV", dDark.targetDeltaEv > 0.35f)
        assertEquals("Shadow lift", dDark.sceneLabel)

        val balancedCtrl = AiAutoExposureController()
        val dBalanced = balancedCtrl.analyze(balancedF, "rear_main", 0f, -2f, 2f)
        assertEquals(0f, dBalanced.targetDeltaEv, 1e-4f)
        assertEquals("Balanced", dBalanced.sceneLabel)

        val unsupported = balancedCtrl.analyze(brightF, "rear_main", 0f, 0f, 0f)
        assertEquals(0f, unsupported.smoothedDeltaEv, 1e-4f)
        assertEquals("EV unsupported", unsupported.sceneLabel)
    }

    @Test
    fun manualTeaching_matchesSimilarScenes_rejectsDifferentScenes_andSerializes() {
        val controller = AiAutoExposureController()
        val w = 64
        val h = 48
        val taughtScene = SceneFeatureExtractor.extractFromPackedYuv(ByteArray(w * h) { 195.toByte() }, w, h)!!
        val similarScene = SceneFeatureExtractor.extractFromPackedYuv(ByteArray(w * h) { 200.toByte() }, w, h)!!
        val differentScene = SceneFeatureExtractor.extractFromPackedYuv(ByteArray(w * h) { 35.toByte() }, w, h)!!

        controller.recordTeaching(
            lensKey = "rear_main",
            features = taughtScene,
            originalEv = 0f,
            targetEv = -1.2f,
            nowMs = 10_000L
        )
        assertEquals(1, controller.getProfiles().size)

        // Similar lighting on same lens should match with high confidence and apply learned delta.
        val matchDecision = controller.analyze(similarScene, "rear_main", 0f, -2f, 2f)
        assertTrue("similar scene must match learned preference", matchDecision.matchedConfidence >= 0.72f)
        assertNotNull(matchDecision.matchedProfileId)
        assertTrue("target must steer toward taught -1.2 EV", matchDecision.targetDeltaEv < -0.5f)

        // Very different lighting must NOT blindly reuse the learned preference.
        val diffDecision = controller.analyze(differentScene, "rear_main", 0f, -2f, 2f)
        assertEquals(0f, diffDecision.matchedConfidence, 1e-4f)
        assertNull(diffDecision.matchedProfileId)

        // Separate lens key stays isolated.
        val otherLensDecision = controller.analyze(similarScene, "front", 0f, -2f, 2f)
        assertNull(otherLensDecision.matchedProfileId)

        // Re-teaching same scene merges/updates rather than duplicating.
        controller.recordTeaching(
            lensKey = "rear_main",
            features = similarScene,
            originalEv = 0f,
            targetEv = -0.6f,
            nowMs = 20_000L
        )
        assertEquals(1, controller.getProfiles().size)
        assertEquals(2, controller.getProfiles().first().sampleCount)

        // Serialization round-trip preserves learned profile accurately.
        val encoded = AiExposureProfileCodec.encode(controller.getProfiles())
        val decoded = AiExposureProfileCodec.decode(encoded)
        assertEquals(1, decoded.size)
        assertEquals("rear_main", decoded.first().lensKey)
        assertEquals(controller.getProfiles().first().learnedDeltaEv, decoded.first().learnedDeltaEv, 1e-4f)
        assertTrue(AiExposureProfileCodec.decode("corrupt_data").isEmpty())
    }
}
