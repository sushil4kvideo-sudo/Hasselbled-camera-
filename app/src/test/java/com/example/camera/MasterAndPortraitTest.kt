package com.example.camera

import android.graphics.Bitmap
import android.graphics.Color
import com.example.ui.components.portraitBlurToFStop
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs
import kotlin.math.sqrt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MasterAndPortraitTest {

    @Test
    fun masterStyles_produceDistinctOutputs_andMonoIsAchromatic() {
        val natural = MasterStyleRegistry.getById(MasterStyleRegistry.ID_NATURAL)
        val radiance = MasterStyleRegistry.getById(MasterStyleRegistry.ID_RADIANCE)
        val serenity = MasterStyleRegistry.getById(MasterStyleRegistry.ID_SERENITY)
        val emerald = MasterStyleRegistry.getById(MasterStyleRegistry.ID_EMERALD)
        val mono = MasterStyleRegistry.getById(MasterStyleRegistry.ID_CLASSIC_MONO)
        val warmFilm = MasterStyleRegistry.getById(MasterStyleRegistry.ID_WARM_FILM)

        // Test rich mid-tone sample color (warm leafy/skin region)
        val r = 0.62f
        val g = 0.48f
        val b = 0.36f
        val pNat = MasterStyleRegistry.transformPixel(r, g, b, natural, 0.5f, 0.5f)
        val pRad = MasterStyleRegistry.transformPixel(r, g, b, radiance, 0.5f, 0.5f)
        val pSer = MasterStyleRegistry.transformPixel(r, g, b, serenity, 0.5f, 0.5f)
        val pEme = MasterStyleRegistry.transformPixel(r, g, b, emerald, 0.5f, 0.5f)
        val pMon = MasterStyleRegistry.transformPixel(r, g, b, mono, 0.5f, 0.5f)
        val pWrm = MasterStyleRegistry.transformPixel(r, g, b, warmFilm, 0.5f, 0.5f)

        // Natural baseline stays close to linear input
        assertTrue("Natural R should remain close to input", abs(pNat[0] - r) < 0.05f)
        assertTrue("Natural G should remain close to input", abs(pNat[1] - g) < 0.05f)
        assertTrue("Natural B should remain close to input", abs(pNat[2] - b) < 0.05f)

        // Classic Mono outputs strictly equal R, G, B channels
        assertTrue("Mono R==G", abs(pMon[0] - pMon[1]) < 0.002f)
        assertTrue("Mono G==B", abs(pMon[1] - pMon[2]) < 0.002f)

        // Every non-neutral preset differs measurably from Natural
        fun diff(a: FloatArray, c: FloatArray) = abs(a[0] - c[0]) + abs(a[1] - c[1]) + abs(a[2] - c[2])
        assertTrue("Radiance differs from Natural", diff(pRad, pNat) > 0.03f)
        assertTrue("Serenity differs from Natural", diff(pSer, pNat) > 0.03f)
        assertTrue("Emerald differs from Natural", diff(pEme, pNat) > 0.03f)
        assertTrue("Mono differs from Natural", diff(pMon, pNat) > 0.05f)
        assertTrue("Warm Film differs from Natural", diff(pWrm, pNat) > 0.03f)
    }

    @Test
    fun masterStyleRegistry_supportsExtensibleCustomStyle() {
        val customId = "test_extensible_amber"
        val custom = MasterStylePreset(
            id = customId,
            name = "Test Amber",
            subtitle = "Unit test preset",
            warmth = 0.25f,
            saturation = 1.08f
        )
        MasterStyleRegistry.registerStyle(custom)
        assertEquals(customId, MasterStyleRegistry.getById(customId).id)
        assertTrue(MasterStyleRegistry.allStyles().any { it.id == customId })
    }

    @Test
    fun faceBeauty_skinToneMask_acceptsDiverseTonesAndRejectsNonSkin() {
        // Light, medium/tan, olive, brown, deep skin tones
        assertTrue("Light skin", FaceBeautyProcessor.skinToneWeight(232, 190, 166) > 0.5f)
        assertTrue("Tan skin", FaceBeautyProcessor.skinToneWeight(198, 148, 114) > 0.5f)
        assertTrue("Brown skin", FaceBeautyProcessor.skinToneWeight(150, 102, 74) > 0.5f)
        assertTrue("Deep skin", FaceBeautyProcessor.skinToneWeight(98, 66, 48) > 0.4f)

        // Non-skin colors must be rejected
        assertEquals(0f, FaceBeautyProcessor.skinToneWeight(70, 140, 225), 0.02f) // Blue sky
        assertEquals(0f, FaceBeautyProcessor.skinToneWeight(55, 160, 65), 0.02f)  // Green grass
        assertEquals(0f, FaceBeautyProcessor.skinToneWeight(128, 128, 128), 0.02f) // Neutral grey
    }

    @Test
    fun faceBeauty_offReturnsUntouched_andOnSmoothsSkinWhileProtectingEdges() {
        val w = 64
        val h = 64
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        // Fill background with crisp blue sky
        for (y in 0 until h) {
            for (x in 0 until w) {
                bmp.setPixel(x, y, Color.rgb(65, 130, 220))
            }
        }
        // Paint synthetic face patch with slight natural skin grain + crisp dark eye line
        for (y in 16 until 48) {
            for (x in 16 until 48) {
                val grain = if ((x + y) % 2 == 0) 6 else -6
                bmp.setPixel(x, y, Color.rgb(198 + grain, 148 + grain / 2, 118 + grain / 2))
            }
        }
        // Crisp dark eyebrow/eye bar at y = 26, x = 22..42
        for (x in 22 until 42) {
            bmp.setPixel(x, 26, Color.rgb(22, 18, 16))
        }

        val faces = listOf(NormalizedFaceRect(0.20f, 0.20f, 0.80f, 0.80f))

        // OFF level returns an untouched pixel-identical copy
        val offResult = FaceBeautyProcessor.applyFaceBeauty(bmp, level = 0f, trackedFaces = faces)
        assertEquals(bmp.getPixel(32, 36), offResult.getPixel(32, 36))
        assertEquals(bmp.getPixel(32, 26), offResult.getPixel(32, 26))
        assertEquals(bmp.getPixel(4, 4), offResult.getPixel(4, 4))

        // ON level reduces skin cheek noise variance while protecting eye contrast & blue sky
        val onResult = FaceBeautyProcessor.applyFaceBeauty(bmp, level = 0.75f, trackedFaces = faces)

        fun patchStd(target: Bitmap): Double {
            val vals = mutableListOf<Double>()
            for (y in 34..42) {
                for (x in 24..40) {
                    val c = target.getPixel(x, y)
                    vals.add(0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c))
                }
            }
            val mean = vals.average()
            return sqrt(vals.sumOf { (it - mean) * (it - mean) } / vals.size)
        }

        val beforeStd = patchStd(bmp)
        val afterStd = patchStd(onResult)
        assertTrue("Expected skin texture variance reduction: before=$beforeStd after=$afterStd", afterStd < beforeStd * 0.78)

        // Eye edge stays dark and sharp (not smeared into skin!)
        val eyeLuma = Color.red(onResult.getPixel(32, 26))
        assertTrue("Expected dark eye pixel preserved, got R=$eyeLuma", eyeLuma < 45)

        // Background sky pixel stays untouched
        assertEquals(bmp.getPixel(4, 4), onResult.getPixel(4, 4))

        bmp.recycle()
        if (onResult !== bmp) onResult.recycle()
    }

    @Test
    fun masterEnums_andPortraitFStop_roundTripCorrectly() {
        assertEquals(MasterControlMode.AUTO, MasterControlMode.fromStorage("unknown"))
        assertEquals(MasterControlMode.MANUAL, MasterControlMode.fromStorage("manual"))
        assertEquals(MasterFormat.JPEG, MasterFormat.fromStorage("unknown"))
        assertEquals(MasterFormat.RAW_DNG, MasterFormat.fromStorage("raw"))

        // Optical f-stop mapping: 0 -> f/16 (small blur), 1 -> f/1.4 (max bokeh)
        assertEquals("16", portraitBlurToFStop(0.0f))
        assertEquals("1.4", portraitBlurToFStop(1.0f))
        val midF = portraitBlurToFStop(0.6f).toFloat()
        assertTrue("Mid portrait f-stop should fall near f/3.5–f/4.0, got $midF", midF in 2.5f..5.0f)
    }
}
