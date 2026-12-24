package com.example.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.abs

class AdaptiveShadowAndMeteringTest {

    private fun makeSkyShadowFrame(
        w: Int = 64,
        h: Int = 48,
        skyLuma: Int = 235,
        subjectLuma: Int = 34,
        lowerLuma: Int = 52
    ): ByteArray = ByteArray(w * h) { idx ->
        val y = idx / w
        when {
            y < h / 3 -> skyLuma.toByte()
            y < (h * 2) / 3 -> subjectLuma.toByte()
            else -> lowerLuma.toByte()
        }
    }

    private fun makeUniformFrame(w: Int = 64, h: Int = 48, luma: Int): ByteArray =
        ByteArray(w * h) { luma.toByte() }

    private fun makeRotatedSkyShadowFrame(
        w: Int = 64,
        h: Int = 48,
        sensorRotDeg: Int,
        skyLuma: Int = 235,
        subjectLuma: Int = 34
    ): ByteArray {
        val out = ByteArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val sx = (x + 0.5f) / w
                val sy = (y + 0.5f) / h
                // Match SpatialSceneAnalyzer upright mapping inverse
                val uy = when (((sensorRotDeg % 360) + 360) % 360) {
                    90 -> sx
                    180 -> 1f - sy
                    270 -> 1f - sx
                    else -> sy
                }
                out[y * w + x] = (if (uy < 0.33f) skyLuma else subjectLuma).toByte()
            }
        }
        return out
    }

    @Test
    fun spatialAnalyzer_detectsOutdoorSkyShadowAcrossOrientations_andIndoorLowLight() {
        val analyzer = SpatialSceneAnalyzer()
        val w = 64
        val h = 48

        for (rot in listOf(0, 90, 180, 270)) {
            val bytes = makeRotatedSkyShadowFrame(w, h, sensorRotDeg = rot)
            val grid = analyzer.extractFromByteArray(bytes, w, h, rotationDegrees = rot)
            assertNotNull("Expected grid for rot=$rot", grid)
            assertTrue("Expected outdoor sky-shadow detection for rot=$rot", grid!!.isOutdoorSkyShadow)
            assertTrue("Expected large skyShadowGap for rot=$rot (got ${grid.skyShadowGap})", grid.skyShadowGap > 0.60f)
            assertTrue("Expected upperMeanLuma > 0.85 for rot=$rot", grid.upperMeanLuma > 0.85f)
            assertTrue("Expected subjectMeanLuma < 0.25 for rot=$rot", grid.subjectMeanLuma < 0.25f)
        }

        // Direct ByteBuffer parity
        val skyBytes = makeSkyShadowFrame(w, h)
        val buf = ByteBuffer.allocateDirect(skyBytes.size).apply { put(skyBytes); rewind() }
        val bufGrid = analyzer.extractFromPackedYBuffer(buf, w, h, rotationDegrees = 0)
        val arrGrid = analyzer.extractFromByteArray(skyBytes, w, h, rotationDegrees = 0)
        assertEquals(arrGrid, bufGrid)

        // Indoor low-light detection
        val indoorGrid = analyzer.extractFromByteArray(makeUniformFrame(w, h, luma = 42), w, h)!!
        assertTrue("Expected indoor low light", indoorGrid.isIndoorLowLight)
        assertFalse("Uniform dark room is not sky-shadow", indoorGrid.isOutdoorSkyShadow)

        // Balanced scene is neither sky-shadow nor indoor low-light
        val balancedGrid = analyzer.extractFromByteArray(makeUniformFrame(w, h, luma = 126), w, h)!!
        assertFalse(balancedGrid.isOutdoorSkyShadow)
        assertFalse(balancedGrid.isIndoorLowLight)
    }

    @Test
    fun multiRegionMetering_prioritizesShadowedSubject_protectsSkyWithoutDominating_andHandlesFallbacks() {
        val analyzer = SpatialSceneAnalyzer()
        val skyShadowGrid = analyzer.extractFromByteArray(makeSkyShadowFrame(), 64, 48)!!

        // maxAeRegions == 0 -> empty
        assertTrue(MultiRegionAeMeteringPlanner.planRegions(skyShadowGrid, maxAeRegions = 0).isEmpty())

        // maxAeRegions == 1 -> single subject-shifted region below sky
        val single = MultiRegionAeMeteringPlanner.planRegions(skyShadowGrid, maxAeRegions = 1)
        assertEquals(1, single.size)
        assertTrue("Single fallback must meter subject zone below sky", single.first().centerY > 0.45f)

        // maxAeRegions == 4 -> subject zones high weight, bright sky low protective weight
        val multi = MultiRegionAeMeteringPlanner.planRegions(skyShadowGrid, maxAeRegions = 4)
        assertTrue("Expected >= 2 regions", multi.size >= 2)
        val subjectRegions = multi.filter { it.centerY >= 0.34f }
        val skyRegions = multi.filter { it.centerY < 0.34f }
        assertTrue("Expected high-weight subject regions", subjectRegions.isNotEmpty())
        assertTrue("Expected low-weight sky highlight guard", skyRegions.isNotEmpty())
        assertTrue("Subject weight must strongly outweigh sky", subjectRegions.first().weight > skyRegions.first().weight * 3)
        assertTrue("Sky guard weight stays conservative", skyRegions.first().weight in 150..240)

        // Balanced scene -> restore default HAL metering (empty list)
        val balancedGrid = analyzer.extractFromByteArray(makeUniformFrame(luma = 128), 64, 48)!!
        assertTrue(MultiRegionAeMeteringPlanner.planRegions(balancedGrid, maxAeRegions = 4).isEmpty())

        // Hysteresis prevents redundant Camera2 repeating-request updates
        val planner = MultiRegionAeMeteringPlanner()
        val first = planner.planIfChanged(skyShadowGrid, maxAeRegions = 4, nowMs = 1000L)
        assertNotNull(first)
        val tooSoon = planner.planIfChanged(skyShadowGrid, maxAeRegions = 4, nowMs = 1200L)
        assertEquals(null, tooSoon)
        val identicalLater = planner.planIfChanged(skyShadowGrid, maxAeRegions = 4, nowMs = 2000L)
        assertEquals(null, identicalLater)
    }

    @Test
    fun adaptiveShadowTone_recoversTreeShadows_preservesMidtonesHighlightsAndChroma() {
        val analyzer = SpatialSceneAnalyzer()
        val skyShadowGrid = analyzer.extractFromByteArray(makeSkyShadowFrame(skyLuma = 248, subjectLuma = 32), 64, 48)!!

        // Outdoor daylight ISO 100
        val outdoorTarget = AdaptiveShadowToneController.computeTargetParams(
            grid = skyShadowGrid,
            iso = 100,
            exposureTimeNs = 4_000_000L,
            aeState = 2,
            hardwareHdrActive = false
        )
        assertTrue("Expected strong shadow recovery outdoors", outdoorTarget.shadowRecovery > 0.35f)
        assertTrue("Expected gentle highlight guard for bright sky", outdoorTarget.highlightGuard > 0.05f)
        assertTrue("Outdoor ISO 100 should have near-zero noise guard", outdoorTarget.noiseGuard < 0.05f)

        // Dark foliage shadow pixel (tinted green) surrounded by shadow
        val shR = 0.09f
        val shG = 0.14f
        val shB = 0.08f
        val shLuma = 0.2126f * shR + 0.7152f * shG + 0.0722f * shB
        val shOut = AdaptiveShadowToneParams.applyToRgb(shR, shG, shB, shLuma, outdoorTarget)
        val shOutLuma = 0.2126f * shOut[0] + 0.7152f * shOut[1] + 0.0722f * shOut[2]
        assertTrue("Tree shadow detail must lift significantly (+${shOutLuma - shLuma})", shOutLuma - shLuma > 0.05f)
        assertEquals("Foliage R/G chroma ratio must be preserved", shR / shG, shOut[0] / shOut[1], 0.005f)
        assertEquals("Foliage B/G chroma ratio must be preserved", shB / shG, shOut[2] / shOut[1], 0.005f)

        // Midtone pixel (0.55) stays completely untouched (no global contrast/tonality change!)
        val midOut = AdaptiveShadowToneParams.applyToRgb(0.55f, 0.55f, 0.55f, 0.55f, outdoorTarget)
        assertEquals("Midtone must remain untouched", 0.55f, midOut[0], 1e-4f)

        // Bright sky highlight (0.95) stays preserved without clipping or global darkening
        val skyOut = AdaptiveShadowToneParams.applyToRgb(0.95f, 0.95f, 0.95f, 0.95f, outdoorTarget)
        assertTrue("Sky highlight stays bright & detailed", skyOut[0] in 0.91f..0.951f)

        // Balanced scene is EXACT identity passthrough
        val balancedGrid = analyzer.extractFromByteArray(makeUniformFrame(luma = 128), 64, 48)!!
        val balancedTarget = AdaptiveShadowToneController.computeTargetParams(
            grid = balancedGrid,
            iso = 100,
            exposureTimeNs = 8_000_000L,
            aeState = 2,
            hardwareHdrActive = false
        )
        assertEquals(0f, balancedTarget.shadowRecovery, 0f)
        assertEquals(0f, balancedTarget.highlightGuard, 0f)
        assertFalse(balancedTarget.isActive)
    }

    @Test
    fun highIsoNoiseGuard_attenuatesDeepShadowNoiseFloorIndoors() {
        val analyzer = SpatialSceneAnalyzer()
        val indoorGrid = analyzer.extractFromByteArray(makeUniformFrame(luma = 38), 64, 48)!!

        val lowIsoParams = AdaptiveShadowToneController.computeTargetParams(
            grid = indoorGrid, iso = 100, exposureTimeNs = 8_000_000L, aeState = 2, hardwareHdrActive = false
        )
        val highIsoParams = AdaptiveShadowToneController.computeTargetParams(
            grid = indoorGrid, iso = 2400, exposureTimeNs = 33_000_000L, aeState = 2, hardwareHdrActive = false
        )
        assertTrue("High ISO noiseGuard must exceed low ISO", highIsoParams.noiseGuard > 0.70f)
        assertTrue(
            "High ISO must attenuate max recovery to avoid amplifying grain",
            highIsoParams.shadowRecovery < lowIsoParams.shadowRecovery
        )

        val deepNoiseOutLow = AdaptiveShadowToneParams.applyToRgb(0.025f, 0.025f, 0.025f, 0.025f, lowIsoParams)[0]
        val deepNoiseOutHigh = AdaptiveShadowToneParams.applyToRgb(0.025f, 0.025f, 0.025f, 0.025f, highIsoParams)[0]
        assertTrue(
            "Deep noise floor lift must be smaller at ISO 2400 than ISO 100",
            deepNoiseOutHigh < deepNoiseOutLow
        )
    }

    @Test
    fun outdoorToIndoorTransition_convergesSmoothlyWithoutFlickerOrPumping() {
        val analyzer = SpatialSceneAnalyzer()
        val controller = AdaptiveShadowToneController()
        val outdoorBalanced = analyzer.extractFromByteArray(makeUniformFrame(luma = 148), 64, 48)!!
        val indoorDark = analyzer.extractFromByteArray(makeUniformFrame(luma = 36), 64, 48)!!
        val outdoorSkyShadow = analyzer.extractFromByteArray(makeSkyShadowFrame(skyLuma = 244, subjectLuma = 34), 64, 48)!!

        var nowMs = 1_000L
        controller.updateSensorMetadata(iso = 80, exposureTimeNs = 4_000_000L, aeState = 2)
        repeat(10) {
            val p = controller.update(outdoorBalanced, nowMs)
            assertEquals("Balanced outdoor frame stays at zero lift", 0f, p.shadowRecovery, 1e-4f)
            nowMs += 100L
        }

        // Step suddenly from bright outdoors into dim indoors (AE searching -> converging)
        var prev = controller.currentParams.shadowRecovery
        var maxStep = 0f
        controller.updateSensorMetadata(iso = 1200, exposureTimeNs = 30_000_000L, aeState = AdaptiveShadowToneController.AE_STATE_SEARCHING)
        for (i in 0 until 35) {
            if (i == 8) {
                controller.updateSensorMetadata(iso = 1600, exposureTimeNs = 33_000_000L, aeState = 2)
            }
            val p = controller.update(indoorDark, nowMs)
            val delta = p.shadowRecovery - prev
            assertTrue("Transition into indoors must rise monotonically without pumping (step=$delta at i=$i)", delta >= -0.0001f)
            if (abs(delta) > maxStep) maxStep = abs(delta)
            prev = p.shadowRecovery
            nowMs += 100L
        }
        assertTrue("Per-tick recovery step must stay smooth (max=$maxStep)", maxStep <= 0.045f)
        assertTrue("Indoor shadows must recover smoothly after settling ($prev)", prev > 0.25f)

        // Step back outside into bright sky + tree shadows: highlight guard engages promptly
        controller.updateSensorMetadata(iso = 100, exposureTimeNs = 4_000_000L, aeState = 2)
        val afterOut = controller.update(outdoorSkyShadow, nowMs)
        assertTrue("Highlight guard begins protecting sky immediately", afterOut.highlightGuard > 0f)
    }

    @Test
    fun aiAutoExposure_doesNotCrushShadowedSubjectWhenSkyIsPresent() {
        val controller = AiAutoExposureController()
        val features = SceneFeatureExtractor.extractFromPackedYuv(makeSkyShadowFrame(skyLuma = 240, subjectLuma = 42, lowerLuma = 48), 64, 48)!!
        val decision = controller.analyze(features, "rear_main", 0f, -2f, 2f)
        assertTrue(
            "Outdoor tree-shadow with bright sky must not drive negative EV (got ${decision.targetDeltaEv}, label=${decision.sceneLabel})",
            decision.targetDeltaEv >= 0f
        )
    }

    @Test
    fun hardwareHdrHelper_neverForcesUnsupportedOrConflictingModes() {
        assertFalse(Camera2HdrDynamicRangeHelper.supportsHardwareHlg10(hasHlg10Profile = true, sdkInt = 31))
        assertTrue(Camera2HdrDynamicRangeHelper.supportsHardwareHlg10(hasHlg10Profile = true, sdkInt = 33))
        assertEquals(
            2, // TONEMAP_MODE_HIGH_QUALITY
            Camera2HdrDynamicRangeHelper.chooseDynamicRangeTonemapMode(intArrayOf(1, 2), targetFps = 60, hdrEnabled = true)
        )
        assertFalse(
            "Must not enable SCENE_MODE_HDR when EIS+/stabilization is active",
            Camera2HdrDynamicRangeHelper.canSafelyUseSceneModeHdr(
                availableSceneModes = intArrayOf(18),
                useSceneModeHdrConstant = 18,
                eisPlusOrStabilizationActive = true,
                multiRegionAeActive = false
            )
        )
        assertFalse(
            "Must not enable SCENE_MODE_HDR when multi-region AE is active",
            Camera2HdrDynamicRangeHelper.canSafelyUseSceneModeHdr(
                availableSceneModes = intArrayOf(18),
                useSceneModeHdrConstant = 18,
                eisPlusOrStabilizationActive = false,
                multiRegionAeActive = true
            )
        )
    }

    @Test
    fun previewAndEncoderSharedPipeline_andCamera2Hooks_areWiredIdentically() {
        // Default contrast/tonality MUST stay neutral (0f)
        assertEquals(0f, VideoEditParams.DEFAULT.contrast, 0f)
        assertEquals(0f, VideoEditParams.DEFAULT.tonality, 0f)
        assertFalse(VideoEditParams.DEFAULT.isActive)

        val pipelineSrc = readProjectFile("app/src/main/java/com/example/camera/CustomVideoPipeline.kt")
        assertTrue(pipelineSrc.contains("private const val GLSL_ADAPTIVE_LOCAL_SHADOW_FUNCTIONS"))
        val shadowCalls = Regex("workRgb = applyAdaptiveLocalShadowRecovery\\(workRgb,").findAll(pipelineSrc).count()
        assertEquals("Both 1-pass fused and 2-pass blit shaders must run adaptive local shadow recovery", 2, shadowCalls)
        val uniformUploads = Regex("uploadAdaptiveShadowUniforms\\(").findAll(pipelineSrc).count()
        assertTrue("Expected uploadAdaptiveShadowUniforms called in both draw passes", uniformUploads >= 3)
        assertTrue("CameraX submitYuvFrame must read API 33+ dataSpace", pipelineSrc.contains("val rawImg = image.image"))

        val cap2Src = readProjectFile("app/src/main/java/com/example/camera/Camera2SpecialCapture.kt")
        assertTrue(cap2Src.contains("updateSensorExposureMetadata("))
        assertTrue(cap2Src.contains("fun applyAutoAeMeteringRegions("))
        assertTrue(cap2Src.contains("if (lastNativeAeRegion != null || lastNativeAfRegion != null) return false"))
        assertTrue(cap2Src.contains("Camera2HdrDynamicRangeHelper.chooseDynamicRangeTonemapMode("))
    }

    private fun readProjectFile(relativePath: String): String {
        val candidates = listOf(File(relativePath), File("..", relativePath))
        return candidates.firstOrNull { it.exists() }?.readText()
            ?: error("Could not locate $relativePath from ${File(".").absolutePath}")
    }
}
