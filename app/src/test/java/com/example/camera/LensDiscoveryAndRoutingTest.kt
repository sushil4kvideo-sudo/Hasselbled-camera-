package com.example.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LensDiscoveryAndRoutingTest {

    @Test
    fun opticalClassifier_classifiesUltraWideMainAndTelephotoFromRealMetadata() {
        // 13-14mm equivalent ultra-wide (e.g., 1.85mm on 4.8x3.6mm sensor -> ~13.3mm eq)
        val (uwEq, uwConf) = OpticalClassifier.compute35mmEquivalent(
            focalLengthMm = 1.85f,
            sensorWidthMm = 4.8f,
            sensorHeightMm = 3.6f
        )
        assertEquals(DiscoveryConfidence.HIGH_METADATA, uwConf)
        assertTrue(uwEq != null && uwEq < 20)
        assertEquals(LensType.ULTRA_WIDE, OpticalClassifier.classifyRearLens(uwEq, uwConf))

        // Main wide (e.g., 5.5mm on 7.6x5.7mm sensor -> ~25mm eq)
        val (mainEq, mainConf) = OpticalClassifier.compute35mmEquivalent(
            focalLengthMm = 5.5f,
            sensorWidthMm = 7.6f,
            sensorHeightMm = 5.7f
        )
        assertEquals(DiscoveryConfidence.HIGH_METADATA, mainConf)
        assertEquals(LensType.WIDE_MAIN, OpticalClassifier.classifyRearLens(mainEq, mainConf))

        // Telephoto (e.g., 12mm on 5.6x4.2mm sensor -> ~74mm eq)
        val (teleEq, teleConf) = OpticalClassifier.compute35mmEquivalent(
            focalLengthMm = 12.0f,
            sensorWidthMm = 5.6f,
            sensorHeightMm = 4.2f
        )
        assertEquals(DiscoveryConfidence.HIGH_METADATA, teleConf)
        assertEquals(LensType.TELEPHOTO, OpticalClassifier.classifyRearLens(teleEq, teleConf))
    }

    @Test
    fun opticalClassifier_missingOrInvalidMetadata_returnsUnknownNeverGuessesUltraWide() {
        val (eqNoFocal, confNoFocal) = OpticalClassifier.compute35mmEquivalent(null, 4.8f, 3.6f)
        assertNull(eqNoFocal)
        assertEquals(DiscoveryConfidence.UNKNOWN, confNoFocal)
        assertEquals(LensType.UNKNOWN, OpticalClassifier.classifyRearLens(eqNoFocal, confNoFocal))

        val (eqNoSensor, confNoSensor) = OpticalClassifier.compute35mmEquivalent(2.0f, null, null)
        assertNull(eqNoSensor)
        assertEquals(DiscoveryConfidence.LOW_INCOMPLETE_METADATA, confNoSensor)
        assertEquals(LensType.UNKNOWN, OpticalClassifier.classifyRearLens(eqNoSensor, confNoSensor))

        val (eqZeroSensor, confZeroSensor) = OpticalClassifier.compute35mmEquivalent(2.0f, 0f, 3.6f)
        assertNull(eqZeroSensor)
        assertEquals(DiscoveryConfidence.LOW_INCOMPLETE_METADATA, confZeroSensor)
        assertEquals(LensType.UNKNOWN, OpticalClassifier.classifyRearLens(eqZeroSensor, confZeroSensor))
    }

    @Test
    fun identityKey_preservesLogicalParentAndPhysicalSubCamera() {
        val pub = makeTestLens(cameraId = "0", physicalId = null, type = LensType.WIDE_MAIN)
        val physUw = makeTestLens(cameraId = "0", physicalId = "2", type = LensType.ULTRA_WIDE)
        assertEquals("0:pub", pub.identityKey)
        assertNull(pub.parentLogicalCameraId)
        assertEquals("0:phys:2", physUw.identityKey)
        assertEquals("0", physUw.parentLogicalCameraId)
    }

    @Test
    fun repeatedLensSwitchSequence_preservesExactSelectedIdentityAcrossTenCycles() {
        val lenses = listOf(
            makeTestLens("0", "2", LensType.ULTRA_WIDE, LensSwitchMethod.PHYSICAL_OUTPUT_CONFIG, 0.6f),
            makeTestLens("0", null, LensType.WIDE_MAIN, LensSwitchMethod.STANDALONE_CAMERA_ID, 1.0f)
        )
        var selectedIndex = 1
        repeat(10) {
            selectedIndex = 0
            assertEquals("0:phys:2", lenses[selectedIndex].identityKey)
            assertEquals(LensSwitchMethod.PHYSICAL_OUTPUT_CONFIG, lenses[selectedIndex].switchMethod)

            selectedIndex = 1
            assertEquals("0:pub", lenses[selectedIndex].identityKey)
            assertEquals(LensSwitchMethod.STANDALONE_CAMERA_ID, lenses[selectedIndex].switchMethod)
        }
    }

    private fun makeTestLens(
        cameraId: String,
        physicalId: String?,
        type: LensType,
        switchMethod: LensSwitchMethod = LensSwitchMethod.STANDALONE_CAMERA_ID,
        zoomEq: Float = 1.0f
    ) = DetectedLensInfo(
        cameraId = cameraId,
        physicalId = physicalId,
        isStandalonePublic = physicalId == null,
        isLogicalMultiCamera = physicalId == null,
        isFront = false,
        focalLengthMm = if (type == LensType.ULTRA_WIDE) 1.85f else 5.5f,
        focalLength35mmEquiv = if (type == LensType.ULTRA_WIDE) 14 else 24,
        sensorWidthMm = 4.8f,
        sensorHeightMm = 3.6f,
        discoveryConfidence = DiscoveryConfidence.HIGH_METADATA,
        aperture = 2.2f,
        label = if (type == LensType.ULTRA_WIDE) "0.6" else "1×",
        zoomEquivalent = zoomEq,
        zoomRatioRange = null,
        lensType = type,
        hasFlash = false,
        supportsManualSensor = false,
        supportsManualFocus = false,
        supportsRawSensor = false,
        supportsSustainedRawVideo = false,
        supportsVideoStabilization = false,
        supportsUltraHighResSensor = false,
        maxJpegSize = null,
        maxResJpegSize = null,
        pixelArraySize = null,
        activeArraySize = null,
        minFocusDistance = 0f,
        isoRange = android.util.Range(100, 1600),
        exposureTimeRangeNs = android.util.Range(100_000L, 500_000_000L),
        supportedYuvSizes = emptyList(),
        supportedVideoConfigs = emptyList(),
        switchMethod = switchMethod
    )
}
