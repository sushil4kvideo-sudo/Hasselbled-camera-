package com.example.camera

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import kotlin.math.abs

class DepthAnythingV2Test {

    private fun resolveProjectFile(vararg candidates: String): File {
        return candidates.map(::File).firstOrNull { it.exists() }
            ?: throw AssertionError("File not found in candidates: ${candidates.toList()}")
    }

    @Test
    fun bundledDepthAnythingV2Model_existsWithValidFlatBufferAndVerifiedSha256() {
        val modelFile = resolveProjectFile(
            "app/src/main/assets/models/depth_anything_v2_small_wi8.tflite",
            "src/main/assets/models/depth_anything_v2_small_wi8.tflite"
        )
        assertEquals(27_678_560L, modelFile.length())

        val header = ByteArray(8)
        modelFile.inputStream().use { assertEquals(8, it.read(header)) }
        assertEquals("TFL3", String(header, 4, 4, Charsets.US_ASCII))

        val md = MessageDigest.getInstance("SHA-256")
        modelFile.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        val sha = md.digest().joinToString("") { "%02x".format(it) }
        assertEquals("1aacd3b5ce1bcc31a4327df4785166f883e8a5b506d20774c61b0d47a69c1f62", sha)

        val license = resolveProjectFile(
            "app/src/main/assets/MODELS_LICENSE.txt",
            "src/main/assets/MODELS_LICENSE.txt"
        ).readText()
        assertTrue(license.contains("depth_anything_v2_small_wi8.tflite"))
        assertTrue(license.contains(sha))
        assertTrue(license.contains("Apache License, Version 2.0"))
    }

    @Test
    fun fillInputTensorFromYuv_matchesSemiPlanarAndSetsTransposeForPortrait() {
        val w = 16
        val h = 12
        val y = ByteArray(w * h) { i -> ((i * 29) and 0xFF).toByte() }
        val uvCount = (w / 2) * (h / 2)
        val u = ByteArray(uvCount) { i -> (70 + (i * 11) % 120).toByte() }
        val v = ByteArray(uvCount) { i -> (50 + (i * 19) % 150).toByte() }
        val nv12 = ByteArray(uvCount * 2)
        val nv21 = ByteArray(uvCount * 2)
        for (i in 0 until uvCount) {
            nv12[i * 2] = u[i]; nv12[i * 2 + 1] = v[i]
            nv21[i * 2] = v[i]; nv21[i * 2 + 1] = u[i]
        }

        val tPlanar = FloatArray(DepthAnythingV2Math.INPUT_FLOATS)
        val tNv12 = FloatArray(DepthAnythingV2Math.INPUT_FLOATS)
        val tNv21 = FloatArray(DepthAnythingV2Math.INPUT_FLOATS)
        val gPlanar = FloatArray(16 * 16)
        val gNv12 = FloatArray(16 * 16)

        // Landscape (rot=0 -> 16x12): transposed = false
        val specLand = DepthAnythingV2Math.fillInputTensorFromYuv(
            y, u, v, null, false, w, h, 0, false, tPlanar, gPlanar, 16, 16
        )
        assertFalse(specLand.transposed)

        // Portrait (rot=90 -> 12x16): transposed = true
        val specPort = DepthAnythingV2Math.fillInputTensorFromYuv(
            y, u, v, null, false, w, h, 90, false, tPlanar, gPlanar, 16, 16
        )
        assertTrue(specPort.transposed)
        DepthAnythingV2Math.fillInputTensorFromYuv(
            y, null, null, nv12, false, w, h, 90, false, tNv12, gNv12, 16, 16
        )
        DepthAnythingV2Math.fillInputTensorFromYuv(
            y, null, null, nv21, true, w, h, 90, false, tNv21, gNv12, 16, 16
        )
        assertArrayEquals(tPlanar, tNv12, 1e-5f)
        assertArrayEquals(tPlanar, tNv21, 1e-5f)
        assertArrayEquals(gPlanar, gNv12, 1e-5f)
    }

    @Test
    fun extractAndNormalizeDisparity_untransposesPortraitAndRejectsInvalidOutputs() {
        val raw = FloatArray(DepthAnythingV2Math.OUTPUT_FLOATS)
        // Create horizontal gradient in model landscape tensor (bigger x = nearer)
        for (y in 0 until DepthAnythingV2Math.OUTPUT_H) {
            val row = y * DepthAnythingV2Math.OUTPUT_W
            for (x in 0 until DepthAnythingV2Math.OUTPUT_W) {
                raw[row + x] = x.toFloat() / (DepthAnythingV2Math.OUTPUT_W - 1)
            }
        }
        assertTrue(DepthAnythingV2Math.isOutputValidAndNonDegenerate(raw))

        val specPortrait = DepthAnythingV2Math.DepthTransformSpec(
            uprightW = 1080, uprightH = 1440, transposed = true, rotationDegrees = 90, mirrorHorizontal = false
        )
        val outW = 32
        val outH = 32
        val outDisp = FloatArray(outW * outH)
        assertTrue(DepthAnythingV2Math.extractAndNormalizeDisparity(raw, specPortrait, outDisp, outW, outH))
        // After un-transposing, model X becomes upright Y -> bottom row must be much nearer than top row
        val topVal = outDisp[16]
        val botVal = outDisp[(outH - 1) * outW + 16]
        assertTrue("Expected bottom > top after un-transpose: top=$topVal bot=$botVal", botVal > topVal + 0.8f)

        // Reject NaN and flat degenerate GPU FP16 outputs
        val nanOut = raw.copyOf().also { it[0] = Float.NaN }
        assertFalse(DepthAnythingV2Math.isOutputValidAndNonDegenerate(nanOut))
        val flatOut = FloatArray(DepthAnythingV2Math.OUTPUT_FLOATS) { 1.0f }
        assertFalse(DepthAnythingV2Math.isOutputValidAndNonDegenerate(flatOut))
        assertFalse(DepthAnythingV2Math.extractAndNormalizeDisparity(flatOut, specPortrait, outDisp, outW, outH))
    }

    @Test
    fun computeFocusAndCoC_keepsSubjectSharpAndGraduallyBlursBackground() {
        val w = 32
        val h = 32
        val disp = FloatArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                // Center subject at disparity 0.90; mid wall at 0.55; far background at 0.12
                disp[y * w + x] = when {
                    x in 11..20 && y in 8..24 -> 0.90f
                    x in 5..26 -> 0.55f
                    else -> 0.12f
                }
            }
        }
        val autoFocus = DepthAnythingV2Math.computeFocusDisparity(disp, w, h)
        assertTrue("Auto focus should lock onto foreground subject (~0.90), got $autoFocus", autoFocus > 0.80f)

        val fg = FloatArray(w * h)
        val coc = FloatArray(w * h)
        DepthAnythingV2Math.computeCoCAndForegroundMask(disp, w, h, autoFocus, fg, coc)

        val subjectIdx = 16 * w + 16
        val midIdx = 16 * w + 7
        val farIdx = 16 * w + 1
        assertEquals("Subject must be 100% sharp", 1f, fg[subjectIdx], 1e-4f)
        assertEquals("Subject CoC must be 0", 0f, coc[subjectIdx], 1e-4f)
        assertTrue("Far background CoC must exceed mid-ground CoC: mid=${coc[midIdx]} far=${coc[farIdx]}", coc[farIdx] > coc[midIdx])
        assertTrue("Far background must be fully defocused", fg[farIdx] < 0.05f)

        // Tap-to-focus on far background switches focus plane smoothly
        val tappedFar = DepthAnythingV2Math.computeFocusDisparity(disp, w, h, focusNormX = 0.03f, focusNormY = 0.5f)
        assertTrue("Tap on background should focus near 0.12, got $tappedFar", abs(tappedFar - 0.15f) < 0.05f)
    }

    @Test
    fun stabilizeDisparityTemporally_dampsStaticJitterAndTracksPan() {
        val n = 256
        val prev = FloatArray(n) { 0.50f }
        val jitter = FloatArray(n) { 0.525f }
        val outJitter = FloatArray(n)
        DepthAnythingV2Math.stabilizeDisparityTemporally(prev, jitter, outJitter, n, true)
        assertTrue("Static jitter should stay tightly damped: ${outJitter[0]}", outJitter[0] - prev[0] < 0.01f)

        val pan = FloatArray(n) { 0.80f }
        val outPan = FloatArray(n)
        DepthAnythingV2Math.stabilizeDisparityTemporally(prev, pan, outPan, n, true)
        assertTrue("Camera pan should snap swiftly: ${outPan[0]}", outPan[0] > 0.75f)
    }

    @Test
    fun depthLatencyTracker_reportsAccuratePercentilesAndTargetFlag() {
        val tracker = DepthAnythingV2Math.DepthLatencyTracker(capacity = 50)
        for (i in 1..20) {
            tracker.record(preprocessMs = 4f, inferMs = (20 + i).toFloat(), postprocessMs = 5f)
        }
        val statsOk = tracker.snapshot("GPU-FP16A32")
        assertEquals(20, statsOk.sampleCount)
        assertEquals(4f, statsOk.preprocessP50Ms, 1e-4f)
        assertEquals(5f, statsOk.postprocessP50Ms, 1e-4f)
        assertEquals(40f, statsOk.inferMaxMs, 1e-4f)
        assertTrue(statsOk.meets50msTarget)

        tracker.record(preprocessMs = 4f, inferMs = 58f, postprocessMs = 5f)
        val statsSlow = tracker.snapshot("CPU/XNNPACK-4T")
        assertEquals(58f, statsSlow.inferMaxMs, 1e-4f)
        assertFalse("Must honestly report target not met when max > 50ms", statsSlow.meets50msTarget)
    }

    @Test
    fun cameraRoutingAndGlPreviewContracts_wireDepthV2WithoutRegressingFrontCamera() {
        val engineSrc = resolveProjectFile(
            "app/src/main/java/com/example/camera/CameraEngine.kt",
            "src/main/java/com/example/camera/CameraEngine.kt"
        ).readText()
        assertTrue(engineSrc.contains("depthAnythingV2Engine = DepthAnythingV2Engine(context)"))
        assertTrue(engineSrc.contains("depthAnythingV2Engine.submitPreviewImageProxy("))
        assertTrue(engineSrc.contains("depthAnythingV2Engine.submitYuvImage("))
        assertTrue(engineSrc.contains("depthAnythingV2Engine.processBackPortraitCaptureWithResult("))
        assertTrue(engineSrc.contains("portraitAiEngine.submitPreviewImageProxy("))
        assertTrue(engineSrc.contains("portraitAiEngine.processPortraitCaptureWithResult("))
        assertTrue(engineSrc.contains("depthAnythingV2Engine.resetTemporalState("))
        assertTrue(engineSrc.contains("depthAnythingV2Engine.setFocusPoint("))
        assertTrue(engineSrc.contains("includeYuvInRepeatingRequest = enableNativePortraitDepth"))

        val glSrc = resolveProjectFile(
            "app/src/main/java/com/example/camera/GlLutPreviewView.kt",
            "src/main/java/com/example/camera/GlLutPreviewView.kt"
        ).readText()
        assertTrue(glSrc.contains("GL_LUMINANCE_ALPHA"))
        assertTrue(glSrc.contains("depthCoc"))
        assertFalse("Must not use dynamic taps[ array in GLSL ES 1.00", glSrc.contains("taps["))
        assertFalse(
            "Must not use foggy cross-fade scaled by uBokehLevel",
            glSrc.contains("mix(workRgb, bokehRgb, clamp(bgMask * uBokehLevel")
        )
    }
}
