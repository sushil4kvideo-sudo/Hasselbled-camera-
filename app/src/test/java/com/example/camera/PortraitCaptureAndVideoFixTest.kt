package com.example.camera

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PortraitCaptureAndVideoFixTest {

    private fun readCameraSource(name: String): String {
        val f = File("src/main/java/com/example/camera/$name")
        val alt = File("app/src/main/java/com/example/camera/$name")
        return (if (f.exists()) f else alt).readText()
    }

    @Test
    fun portraitPhotoCapture_readsBufferSafelyAndHasOriginalJpegFallback() {
        val src = readCameraSource("CameraEngine.kt")
        assertTrue(
            "imageProxyToBitmap must duplicate and rewind JPEG ByteBuffer",
            src.contains("image.planes[0].buffer.duplicate()") && src.contains("buf.rewind()")
        )
        assertTrue(
            "capturePortraitWithExif must decode from rawJpeg instead of re-reading drained ImageProxy",
            src.contains("decodeAndOrientBitmap(rawJpeg, rotDeg, mirror")
        )
        assertTrue(
            "capturePortraitWithExif must fall back to saving raw original JPEG bytes on failure",
            src.contains("saveJpegBytesToMediaStore(rawJpeg")
        )
        assertTrue(
            "applyPortraitPostProcessing must guard face_beauty and bokeh_processing independently",
            src.contains("Portrait stage=face_beauty failed") &&
                src.contains("Portrait stage=bokeh_processing failed")
        )
    }

    @Test
    fun portraitVideo_usesSharedPortraitAiEngineWithoutDepthAnythingV2() {
        val engine = readCameraSource("CameraEngine.kt")
        val pipeline = readCameraSource("CustomVideoPipeline.kt")
        val ai = readCameraSource("PortraitAiEngine.kt")

        assertFalse(
            "CustomVideoPipeline must NOT reference DepthAnythingV2Engine in Portrait Video",
            pipeline.contains("DepthAnythingV2") || pipeline.contains("depthEngine")
        )
        assertFalse(
            "CameraEngine must NOT pass depthEngine into Portrait Video",
            engine.contains("depthEngine =")
        )
        assertTrue(
            "CameraEngine must pass shared portraitAiEngine into Portrait Video preview, live updates, and recording",
            engine.split("portraitEngine = if (isPortraitVideo) portraitAiEngine else null").size - 1 >= 2 &&
                engine.contains("portraitEngine = portraitAiEngine")
        )
        assertTrue(
            "Portrait Video must keep Back Portrait Photo depth engine untouched",
            engine.contains("depthAnythingV2Engine.processBackPortraitCaptureWithResult(") &&
                engine.contains("depthAnythingV2Engine.submitYuvImage(")
        )
        assertTrue(
            "PortraitAiEngine must share the bundled selfie_segmenter.tflite model and preserve mask across same-lens restarts",
            ai.contains("const val MODEL_REALTIME_ASSET = \"selfie_segmenter.tflite\"") &&
                ai.contains("fun resetTemporalStateIfLensChanged(")
        )
        assertTrue(
            "CustomVideoPipeline must dynamically allocate maskTexId and set GL_UNPACK_ALIGNMENT = 1",
            pipeline.contains("GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)") &&
                pipeline.contains("uploadedMaskTexW != latestMask.width || uploadedMaskTexH != latestMask.height")
        )
    }

    @Test
    fun portraitVideo_preservesOpticalBokehContractsAndLogsDiagnostics() {
        val pipeline = readCameraSource("CustomVideoPipeline.kt")
        assertTrue(pipeline.contains("[PORTRAIT_VIDEO]"))
        assertTrue(pipeline.contains("BOKEH_PREP_FRAGMENT_SHADER"))
        assertTrue(pipeline.contains("BOKEH_DISC_FRAGMENT_SHADER"))
        assertTrue(pipeline.contains("refineMaskJointBilateral"))
        assertFalse(pipeline.contains("mix(workRgb, bokehRgb, bgMask * uBokehLevel"))
        assertFalse(pipeline.contains("val useSemiPlanar = activeBokehLevel <= 0.05f"))
    }
}
