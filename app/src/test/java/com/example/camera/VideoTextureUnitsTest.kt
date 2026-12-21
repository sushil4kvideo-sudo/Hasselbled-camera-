package com.example.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class VideoTextureUnitsTest {

    @Test
    fun verifyNoCollisions_andDedicatedUnitsWithinGles20Guarantees() {
        assertTrue("VideoTextureUnits must have zero collisions", VideoTextureUnits.verifyNoCollisions())
        assertEquals(0, VideoTextureUnits.Y_PLANE)
        assertEquals(1, VideoTextureUnits.U_PLANE)
        assertEquals(2, VideoTextureUnits.V_PLANE)
        assertEquals(3, VideoTextureUnits.UV_PACKED)
        assertEquals(4, VideoTextureUnits.PORTRAIT_MASK)
        assertEquals(5, VideoTextureUnits.LUT_3D)
        assertEquals(6, VideoTextureUnits.SCENE_COLOR)
        assertEquals(7, VideoTextureUnits.BOKEH_BLUR)

        assertNotEquals(VideoTextureUnits.V_PLANE, VideoTextureUnits.PORTRAIT_MASK)
        assertEquals(0x84C0 + 2, VideoTextureUnits.glTextureEnum(VideoTextureUnits.V_PLANE))
        assertEquals(0x84C0 + 4, VideoTextureUnits.glTextureEnum(VideoTextureUnits.PORTRAIT_MASK))
    }

    @Test
    fun pipelineAndPreviewSources_neverBindPortraitMaskToTextureUnit2() {
        val candidates = listOf(
            File("src/main/java/com/example/camera/CustomVideoPipeline.kt"),
            File("app/src/main/java/com/example/camera/CustomVideoPipeline.kt")
        )
        val pipelineFile = candidates.firstOrNull { it.exists() }
            ?: error("Could not locate CustomVideoPipeline.kt from ${File(".").absolutePath}")
        val pipelineText = pipelineFile.readText()

        assertFalse(
            "CustomVideoPipeline must not contain hardcoded glActiveTexture(GLES20.GL_TEXTURE2)",
            pipelineText.contains("glActiveTexture(GLES20.GL_TEXTURE2)")
        )
        assertTrue(
            "CustomVideoPipeline must bind portrait mask via VideoTextureUnits.PORTRAIT_MASK",
            pipelineText.contains("VideoTextureUnits.PORTRAIT_MASK")
        )
        assertTrue(
            "CustomVideoPipeline must bind V plane via VideoTextureUnits.V_PLANE",
            pipelineText.contains("VideoTextureUnits.V_PLANE")
        )

        val glLutCandidates = listOf(
            File("src/main/java/com/example/camera/GlLutPreviewView.kt"),
            File("app/src/main/java/com/example/camera/GlLutPreviewView.kt")
        )
        val glLutFile = glLutCandidates.firstOrNull { it.exists() }
            ?: error("Could not locate GlLutPreviewView.kt from ${File(".").absolutePath}")
        val glLutText = glLutFile.readText()

        assertFalse(
            "GlLutPreviewView must not contain hardcoded glActiveTexture(GLES20.GL_TEXTURE2)",
            glLutText.contains("glActiveTexture(GLES20.GL_TEXTURE2)")
        )
        assertTrue(
            "GlLutPreviewView must bind portrait mask via VideoTextureUnits.PORTRAIT_MASK",
            glLutText.contains("VideoTextureUnits.PORTRAIT_MASK")
        )
    }

    @Test
    fun computeSharedFrameTransforms_isolatesEncoderPreviewAndMaskAcrossRotations() {
        val rotations = listOf(0, 90, 180, 270)
        for (rot in rotations) {
            for (isFront in listOf(false, true)) {
                for (mirrorPreview in listOf(false, true)) {
                    val shared = YuvAspectCropCalculator.computeSharedFrameTransforms(
                        inputWidth = 3840,
                        inputHeight = 2160,
                        encoderWidth = 3840,
                        encoderHeight = 2160,
                        previewWidth = 1080,
                        previewHeight = 2400,
                        previewRotationDegrees = rot,
                        isFrontCamera = isFront,
                        mirrorPreview = mirrorPreview
                    )

                    // The muxer owns rotation metadata. A selfie mirror is therefore
                    // applied on the matching source axis for the encoded display orientation.
                    assertEquals(0, shared.encoder.rotationDegrees)
                    val shouldMirror = isFront && mirrorPreview
                    val quarterTurn = rot == 90 || rot == 270
                    assertEquals(shouldMirror && !quarterTurn, shared.encoder.mirrorHorizontal)
                    assertEquals(shouldMirror && quarterTurn, shared.encoder.mirrorVertical)
                    assertEquals(1f, shared.encoder.cropScaleX, 1e-5f)
                    assertEquals(1f, shared.encoder.cropScaleY, 1e-5f)

                    // Preview rotates independently and mirrors only for front camera when requested.
                    assertEquals(rot, shared.preview.rotationDegrees)
                    assertEquals(isFront && mirrorPreview, shared.preview.mirrorHorizontal)

                    // AI mask stays unmirrored in upright sensor space.
                    assertEquals(rot, shared.maskRotationDegrees)
                    assertFalse(shared.maskMirrorHorizontal)

                    // Visible source aspect after preview crop must match preview aspect (no stretching).
                    val visibleAspect = shared.preview.visibleSourceWidth / shared.preview.visibleSourceHeight
                    val previewAspect = shared.preview.outputAspect
                    assertEquals("rot=$rot front=$isFront", previewAspect, visibleAspect, 0.01f)
                }
            }
        }
    }
}
