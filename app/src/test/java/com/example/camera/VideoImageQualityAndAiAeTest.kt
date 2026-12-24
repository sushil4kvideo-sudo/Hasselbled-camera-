package com.example.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class VideoImageQualityAndAiAeTest {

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
    fun aiAutoExposureController_correctsScenesSmoothlyAndRespects15FpsCadence() {
        val controller = AiAutoExposureController()
        assertEquals(67L, AiAutoExposureController.ANALYSIS_INTERVAL_MS)
        assertTrue(controller.shouldSample(1000L))
        assertTrue("must throttle within 67ms", !controller.shouldSample(1030L))
        assertTrue("must allow next tick at 67ms (~15 FPS)", controller.shouldSample(1067L))

        val w = 64
        val h = 48
        val brightF = SceneFeatureExtractor.extractFromPackedYuv(ByteArray(w * h) { 246.toByte() }, w, h)!!
        val darkF = SceneFeatureExtractor.extractFromPackedYuv(ByteArray(w * h) { 30.toByte() }, w, h)!!
        val balancedF = SceneFeatureExtractor.extractFromPackedYuv(ByteArray(w * h) { 124.toByte() }, w, h)!!

        val dBright = controller.analyze(brightF, "rear_main", 0f, -2f, 2f)
        assertTrue("bright scene should recommend negative EV", dBright.targetDeltaEv < -0.4f)
        assertTrue("single 15 FPS tick must be smoothly rate-limited", abs(dBright.smoothedDeltaEv) <= 0.061f)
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
    fun aiWhiteBalanceController_locksFarmSoilAndCropsAndReleasesOnHorizonOrIndoorShift() {
        val w = 64
        val h = 48
        val uvLen = (w / 2) * (h / 2)

        // 1. Balanced horizon scene with neutral sky highlights (Y=205, U=0, V=0)
        val horizonY = ByteArray(w * h) { 185.toByte() }
        val horizonU = ByteArray(uvLen) { 128.toByte() }
        val horizonV = ByteArray(uvLen) { 128.toByte() }
        val horizonF = SceneFeatureExtractor.extractFromPackedYuv(
            yData = horizonY, width = w, height = h, uData = horizonU, vData = horizonV
        )!!
        assertTrue("Neutral sky/horizon must NOT trigger gray-world trap", !horizonF.isGrayWorldTrap)

        // 2. Warm brown farm soil scene filling the frame (Y=110, U=110 [-0.07], V=152 [+0.094])
        val soilY = ByteArray(w * h) { 110.toByte() }
        val soilU = ByteArray(uvLen) { 110.toByte() }
        val soilV = ByteArray(uvLen) { 152.toByte() }
        val soilF = SceneFeatureExtractor.extractFromPackedYuv(
            yData = soilY, width = w, height = h, uData = soilU, vData = soilV
        )!!
        assertTrue("Warm farm soil must raise warmEarthRatio", soilF.warmEarthRatio > 0.8f)
        assertTrue("Soil-only frame without neutral highlights must trigger gray-world trap", soilF.isGrayWorldTrap)

        // 3. Green farm crops scene (Y=115, U=112 [-0.06], V=116 [-0.047])
        val cropY = ByteArray(w * h) { 115.toByte() }
        val cropU = ByteArray(uvLen) { 112.toByte() }
        val cropV = ByteArray(uvLen) { 116.toByte() }
        val cropF = SceneFeatureExtractor.extractFromPackedYuv(
            yData = cropY, width = w, height = h, uData = cropU, vData = cropV
        )!!
        assertTrue("Green crop frame must raise greenFoliageRatio", cropF.greenFoliageRatio > 0.8f)
        assertTrue("Crop-only frame must trigger gray-world trap", cropF.isGrayWorldTrap)

        val awb = AiWhiteBalanceController()
        // Anchor true daylight WB on horizon view
        var d = awb.update(horizonF, liveRedGain = 1.90f, liveGreenGain = 1.00f, liveBlueGain = 1.50f, pitchDownDeg = 5f)
        assertEquals(AiWhiteBalanceMode.TRACKING, d.mode)
        assertTrue(!d.shouldLockHardwareAwb)
        assertEquals(1.90f, d.anchorRedGain, 0.01f)
        assertEquals(1.50f, d.anchorBlueGain, 0.01f)

        // Tilt phone down onto brown farm soil while Camera2 AWB drifts cool/white (1.55 R, 1.85 B)
        awb.update(soilF, liveRedGain = 1.65f, liveGreenGain = 1.00f, liveBlueGain = 1.75f, pitchDownDeg = 55f)
        d = awb.update(soilF, liveRedGain = 1.55f, liveGreenGain = 1.00f, liveBlueGain = 1.85f, pitchDownDeg = 60f)
        assertEquals(AiWhiteBalanceMode.GROUND_LOCKED, d.mode)
        assertTrue("Hardware CONTROL_AWB_LOCK must engage on ground", d.shouldLockHardwareAwb)
        assertTrue("Residual GPU trim must restore warmth (R > 1.0)", d.trimRed > 1.02f)
        assertTrue("Residual GPU trim must counter blue bleaching (B < 1.0)", d.trimBlue < 0.98f)

        // Tilt phone back upright to horizon -> smoothly unlocks after confirmation ticks
        repeat(5) {
            d = awb.update(horizonF, liveRedGain = 1.90f, liveGreenGain = 1.00f, liveBlueGain = 1.50f, pitchDownDeg = 4f)
        }
        assertEquals(AiWhiteBalanceMode.TRACKING, d.mode)
        assertTrue(!d.shouldLockHardwareAwb)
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
