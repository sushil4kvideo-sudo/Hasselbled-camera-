package com.example.camera

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PortraitAssetsTest {

    @Test
    fun bundledPortraitModelsAndLicenseExistAndHaveValidTfliteMagic() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val assets = context.assets

        val assetNames = assets.list("")?.toSet().orEmpty()
        assertTrue(
            "selfie_segmenter.tflite must be bundled for offline portrait segmentation",
            "selfie_segmenter.tflite" in assetNames
        )

        val realtimeBytes = assets.open("selfie_segmenter.tflite").use { it.readBytes() }
        assertTrue("selfie_segmenter.tflite missing or too small", realtimeBytes.size > 200_000)
        assertEquals('T'.code.toByte(), realtimeBytes[4])
        assertEquals('F'.code.toByte(), realtimeBytes[5])
        assertEquals('L'.code.toByte(), realtimeBytes[6])
        assertEquals('3'.code.toByte(), realtimeBytes[7])

        // Optional multiclass model: validate TFL3 header if present; do not fabricate missing weights.
        if ("selfie_multiclass_256x256.tflite" in assetNames) {
            val multiclassBytes = assets.open("selfie_multiclass_256x256.tflite").use { it.readBytes() }
            assertTrue("selfie_multiclass_256x256.tflite is unexpectedly small", multiclassBytes.size > 15_000_000)
            assertEquals('T'.code.toByte(), multiclassBytes[4])
            assertEquals('F'.code.toByte(), multiclassBytes[5])
            assertEquals('L'.code.toByte(), multiclassBytes[6])
            assertEquals('3'.code.toByte(), multiclassBytes[7])
        }

        val licenseText = assets.open("MODELS_LICENSE.txt").bufferedReader().use { it.readText() }
        assertTrue("MODELS_LICENSE.txt must document Apache 2.0", licenseText.contains("Apache", ignoreCase = true))
    }
}
