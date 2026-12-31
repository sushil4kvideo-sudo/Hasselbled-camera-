package com.example.camera

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.util.Log
import android.util.Range
import android.util.Size
import com.example.data.VideoFrameRate
import com.example.data.VideoResolution
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Confidence level of optical lens classification based on real Camera2 metadata.
 */
enum class DiscoveryConfidence {
    HIGH_METADATA,
    LOW_INCOMPLETE_METADATA,
    UNKNOWN
}

/**
 * Pure, testable optical focal-length classifier.
 * Never fabricates a focal length or sensor crop factor when metadata is missing.
 */
object OpticalClassifier {
    data class OpticalClassification(
        val equiv35mm: Int?,
        val confidence: DiscoveryConfidence,
        val lensType: LensType
    )

    fun compute35mmEquivalent(
        focalLengthMm: Float?,
        sensorWidthMm: Float?,
        sensorHeightMm: Float?
    ): Pair<Int?, DiscoveryConfidence> {
        if (focalLengthMm == null || focalLengthMm <= 0f) {
            return null to DiscoveryConfidence.UNKNOWN
        }
        if (sensorWidthMm == null || sensorHeightMm == null || sensorWidthMm <= 0f || sensorHeightMm <= 0f) {
            return null to DiscoveryConfidence.LOW_INCOMPLETE_METADATA
        }
        val diag = sqrt(sensorWidthMm * sensorWidthMm + sensorHeightMm * sensorHeightMm)
        if (diag <= 0f || diag.isNaN() || diag.isInfinite()) {
            return null to DiscoveryConfidence.UNKNOWN
        }
        val eq = ((focalLengthMm * 43.2666f) / diag).roundToInt()
        if (eq !in 8..400) {
            return null to DiscoveryConfidence.UNKNOWN
        }
        return eq to DiscoveryConfidence.HIGH_METADATA
    }

    fun classifyRearLens(
        equiv35mm: Int?,
        confidence: DiscoveryConfidence
    ): LensType {
        if (equiv35mm == null || confidence != DiscoveryConfidence.HIGH_METADATA) {
            return LensType.UNKNOWN
        }
        return when {
            equiv35mm < 20 -> LensType.ULTRA_WIDE
            equiv35mm > 40 -> LensType.TELEPHOTO
            else -> LensType.WIDE_MAIN
        }
    }
}

/**
 * Pure, JVM-testable optical framing calibration derived strictly from real Camera2 metadata:
 * - `LENS_INFO_AVAILABLE_FOCAL_LENGTHS`
 * - `SENSOR_INFO_PHYSICAL_SIZE`
 * - `SENSOR_INFO_PIXEL_ARRAY_SIZE`
 * - `SENSOR_INFO_ACTIVE_ARRAY_SIZE`
 *
 * Eliminates the ±4–7% FOV mismatch introduced by dividing rounded integer 35mm-equivalent
 * focal lengths, and accounts for active-array crop margins (e.g. EIS/readout borders) plus
 * aspect-ratio center cropping (e.g. 4:3 sensor cropped to 16:9 video).
 */
object OpticalCalibrationMath {
    const val VIDEO_ASPECT_16_9 = 16f / 9f

    data class EffectiveSensorMm(val widthMm: Float, val heightMm: Float)

    /**
     * Scales physical sensor dimensions by the active-array / pixel-array ratio when both are
     * valid. Returns null if physical dimensions are missing or invalid.
     */
    fun computeEffectiveSensorSizeMm(
        sensorWidthMm: Float?,
        sensorHeightMm: Float?,
        pixelArraySize: Size?,
        activeArraySize: Rect?
    ): EffectiveSensorMm? {
        val sw = sensorWidthMm?.takeIf { it.isFinite() && it > 0f } ?: return null
        val sh = sensorHeightMm?.takeIf { it.isFinite() && it > 0f } ?: return null
        val pw = pixelArraySize?.width?.takeIf { it > 0 }
        val ph = pixelArraySize?.height?.takeIf { it > 0 }
        val aw = activeArraySize?.width()?.takeIf { it > 0 }
        val ah = activeArraySize?.height()?.takeIf { it > 0 }
        val scaleX = if (pw != null && aw != null) (aw.toFloat() / pw.toFloat()).coerceIn(0.25f, 1.0f) else 1.0f
        val scaleY = if (ph != null && ah != null) (ah.toFloat() / ph.toFloat()).coerceIn(0.25f, 1.0f) else 1.0f
        return EffectiveSensorMm(
            widthMm = sw * scaleX,
            heightMm = sh * scaleY
        )
    }

    /**
     * Computes the physical sensor width (mm) visible after center-cropping to [outputAspect]
     * (landscape `long / short`, e.g., `16/9 = 1.7778` or `4/3 = 1.3333`).
     */
    fun computeAspectCroppedWidthMm(
        effective: EffectiveSensorMm,
        outputAspect: Float
    ): Float {
        val safeAspect = outputAspect.takeIf { it.isFinite() && it > 0.1f } ?: return effective.widthMm
        val longMm = maxOf(effective.widthMm, effective.heightMm)
        val shortMm = minOf(effective.widthMm, effective.heightMm)
        val targetAspect = if (safeAspect >= 1f) safeAspect else (1f / safeAspect)
        val sensorAspect = if (shortMm > 0f) longMm / shortMm else targetAspect
        return if (sensorAspect >= targetAspect) {
            // Sensor is wider than output -> horizontal sides cropped
            shortMm * targetAspect
        } else {
            // Sensor is taller than output (e.g. 4:3 -> 16:9) -> full long width visible
            longMm
        }
    }

    /**
     * Exact unrounded focal/FOV ratio `lens / main` in system-equivalent magnification space.
     *
     * When [outputAspect] is provided (e.g. `16f / 9f` for video), matches true horizontal FOV
     * (`tan(hFov/2) = croppedWidth / (2 * focalLengthMm)`) so a lens zoomed to `1 / zoomEq`
     * matches the main camera's exact framing. When [outputAspect] is null, uses effective
     * sensor diagonal ratio.
     *
     * Falls back cleanly to rounded 35mm-equivalent ratio or `1.0f` if raw metadata is missing.
     */
    fun computeExactZoomEquivalent(
        lensFocalMm: Float?,
        lensSensorWidthMm: Float?,
        lensSensorHeightMm: Float?,
        lensPixelArray: Size?,
        lensActiveArray: Rect?,
        mainFocalMm: Float?,
        mainSensorWidthMm: Float?,
        mainSensorHeightMm: Float?,
        mainPixelArray: Size?,
        mainActiveArray: Rect?,
        outputAspect: Float? = null,
        fallbackEquiv35mm: Int? = null,
        fallbackMainEquiv35mm: Int? = null
    ): Float {
        val lf = lensFocalMm?.takeIf { it.isFinite() && it > 0f }
        val mf = mainFocalMm?.takeIf { it.isFinite() && it > 0f }
        val lensEff = computeEffectiveSensorSizeMm(lensSensorWidthMm, lensSensorHeightMm, lensPixelArray, lensActiveArray)
        val mainEff = computeEffectiveSensorSizeMm(mainSensorWidthMm, mainSensorHeightMm, mainPixelArray, mainActiveArray)
        if (lf != null && mf != null && lensEff != null && mainEff != null) {
            val ratio = if (outputAspect != null && outputAspect.isFinite() && outputAspect > 0.1f) {
                val lensSpan = computeAspectCroppedWidthMm(lensEff, outputAspect)
                val mainSpan = computeAspectCroppedWidthMm(mainEff, outputAspect)
                if (lensSpan > 0f && mainSpan > 0f) {
                    (lf / lensSpan) / (mf / mainSpan)
                } else 0f
            } else {
                val lensDiag = sqrt(lensEff.widthMm * lensEff.widthMm + lensEff.heightMm * lensEff.heightMm)
                val mainDiag = sqrt(mainEff.widthMm * mainEff.widthMm + mainEff.heightMm * mainEff.heightMm)
                if (lensDiag > 0f && mainDiag > 0f) {
                    (lf / lensDiag) / (mf / mainDiag)
                } else 0f
            }
            if (ratio.isFinite() && ratio in 0.25f..15.0f) {
                return ratio
            }
        }
        return if (fallbackEquiv35mm != null && fallbackMainEquiv35mm != null && fallbackMainEquiv35mm > 0) {
            (fallbackEquiv35mm.toFloat() / fallbackMainEquiv35mm.toFloat()).coerceIn(0.25f, 15.0f)
        } else {
            1.0f
        }
    }

    /**
     * Exact horizontal focal length in pixels for a given output frame size, using physical
     * Camera2 `SENSOR_INFO_PHYSICAL_SIZE`, `LENS_INFO_AVAILABLE_FOCAL_LENGTHS`, active-array
     * crop, and aspect-ratio crop (e.g., 4:3 sensor -> 16:9 video).
     *
     * Avoids the 8%-22% FOV error introduced by rounding to 35mm-equivalent integers, which
     * otherwise makes EIS background motion swim during pans.
     */
    fun computeFocalLengthPx(
        lens: DetectedLensInfo?,
        frameWidth: Int,
        frameHeight: Int
    ): Float {
        val longPx = maxOf(frameWidth, frameHeight).coerceAtLeast(16).toFloat()
        val shortPx = minOf(frameWidth, frameHeight).coerceAtLeast(16).toFloat()
        val outputAspect = (longPx / shortPx).coerceIn(1.0f, 3.0f)
        if (lens != null) {
            val focalMm = lens.focalLengthMm?.takeIf { it.isFinite() && it > 0.1f }
            val eff = computeEffectiveSensorSizeMm(
                sensorWidthMm = lens.sensorWidthMm,
                sensorHeightMm = lens.sensorHeightMm,
                pixelArraySize = lens.pixelArraySize,
                activeArraySize = lens.activeArraySize
            )
            if (focalMm != null && eff != null) {
                val croppedWidthMm = computeAspectCroppedWidthMm(eff, outputAspect)
                if (croppedWidthMm.isFinite() && croppedWidthMm > 0.5f) {
                    val computed = longPx * (focalMm / croppedWidthMm)
                    if (computed.isFinite() && computed in (longPx * 0.2f)..(longPx * 8.0f)) {
                        return computed
                    }
                }
            }
            val eq35 = (lens.focalLength35mmEquiv ?: 24).coerceIn(12, 200)
            return (longPx * eq35 / 36f).coerceAtLeast(1f)
        }
        return (longPx * 24f / 36f).coerceAtLeast(1f)
    }

    /**
     * Convenience helper deriving exact optical equivalence between two [DetectedLensInfo]
     * entries using actual Camera2 metadata.
     */
    fun computeCalibratedRatio(
        lens: DetectedLensInfo,
        mainLens: DetectedLensInfo?,
        outputAspect: Float? = null
    ): Float {
        if (mainLens == null) return lens.zoomEquivalent.takeIf { it.isFinite() && it > 0f } ?: 1.0f
        if (lens.identityKey == mainLens.identityKey) return 1.0f
        return computeExactZoomEquivalent(
            lensFocalMm = lens.focalLengthMm,
            lensSensorWidthMm = lens.sensorWidthMm,
            lensSensorHeightMm = lens.sensorHeightMm,
            lensPixelArray = lens.pixelArraySize,
            lensActiveArray = lens.activeArraySize,
            mainFocalMm = mainLens.focalLengthMm,
            mainSensorWidthMm = mainLens.sensorWidthMm,
            mainSensorHeightMm = mainLens.sensorHeightMm,
            mainPixelArray = mainLens.pixelArraySize,
            mainActiveArray = mainLens.activeArraySize,
            outputAspect = outputAspect,
            fallbackEquiv35mm = lens.focalLength35mmEquiv,
            fallbackMainEquiv35mm = mainLens.focalLength35mmEquiv
        )
    }

    /**
     * Computes an even-aligned, centered `SCALER_CROP_REGION` inside [activeArray] for a given
     * local [zoomRatio] (API < 30 fallback or HALs without `CONTROL_ZOOM_RATIO_RANGE`).
     * Enforcing even coordinates prevents 1-pixel chroma misalignment and framing jitter.
     */
    fun computeEvenScalerCropRect(
        activeArray: Rect,
        zoomRatio: Float,
        maxDigitalZoom: Float = 10.0f
    ): Rect {
        val safeMax = maxDigitalZoom.takeIf { it.isFinite() && it >= 1.0f } ?: 10.0f
        val z = zoomRatio.takeIf { it.isFinite() && it > 0f }?.coerceIn(1.0f, safeMax) ?: 1.0f
        if (z <= 1.0005f) return Rect(activeArray)
        val aw = activeArray.width()
        val ah = activeArray.height()
        if (aw < 4 || ah < 4) return Rect(activeArray)
        val rawW = (aw / z).roundToInt().coerceIn(2, aw)
        val rawH = (ah / z).roundToInt().coerceIn(2, ah)
        val cropW = (rawW and -2).coerceIn(2, aw)
        val cropH = (rawH and -2).coerceIn(2, ah)
        val left = (activeArray.left + ((aw - cropW) / 2 and -2)).coerceIn(activeArray.left, activeArray.right - cropW)
        val top = (activeArray.top + ((ah - cropH) / 2 and -2)).coerceIn(activeArray.top, activeArray.bottom - cropH)
        return Rect(left, top, left + cropW, top + cropH)
    }
}

/**
 * Represents a genuine physical, logical, or standalone lens discovered via Camera2 APIs.
 * Never fabricates camera IDs, focal lengths, or claims OEM-gated cameras are accessible.
 */
data class DetectedLensInfo(
    val cameraId: String,
    val physicalId: String?, // non-null when exposed as a physical sub-camera inside a logical camera
    val isStandalonePublic: Boolean, // true if this exact sensor ID appears in cameraIdList
    val isLogicalMultiCamera: Boolean,
    val isFront: Boolean,
    val focalLengthMm: Float?,
    val focalLength35mmEquiv: Int?,
    val sensorWidthMm: Float? = null,
    val sensorHeightMm: Float? = null,
    val discoveryConfidence: DiscoveryConfidence = DiscoveryConfidence.UNKNOWN,
    val aperture: Float,
    val label: String, // e.g. "0.6", "1×", "2", "Front"
    val zoomEquivalent: Float,
    val zoomRatioRange: Range<Float>?,
    val lensType: LensType,
    val hasFlash: Boolean,
    val supportsManualSensor: Boolean,
    val supportsManualFocus: Boolean,
    val supportsRawSensor: Boolean,
    val supportsSustainedRawVideo: Boolean,
    val supportsVideoStabilization: Boolean,
    val supportsUltraHighResSensor: Boolean,
    val maxJpegSize: Size?,
    val maxResJpegSize: Size?, // API 31+ SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION
    val pixelArraySize: Size?,
    val activeArraySize: Rect?,
    val minFocusDistance: Float,
    val isoRange: Range<Int>,
    val exposureTimeRangeNs: Range<Long>,
    val supportedYuvSizes: List<Size>,
    val supportedVideoConfigs: List<SupportedVideoConfig>,
    val switchMethod: LensSwitchMethod,
    val accessNote: String? = null,
    val videoColorCaps: VideoColorCaps = VideoColorCaps(),
    val availableApertures: List<Float> = emptyList(),
    val isBackwardCompatible: Boolean = true,
    val sensorOrientation: Int = if (isFront) 270 else 90,
    val supportsOis: Boolean = false,
    val isTimestampSourceRealtime: Boolean = false,
    /** Exact aspect-calibrated equivalent zoom for 16:9 video framing (falls back to [zoomEquivalent]). */
    val videoZoomEquivalent: Float = zoomEquivalent
) {
    /** Unique identity key preserving logical parent + physical sub-camera distinction. */
    val identityKey: String
        get() = when {
            physicalId != null -> "${cameraId}:phys:$physicalId"
            isStandalonePublic -> "${cameraId}:pub"
            else -> "${cameraId}:probed"
        }

    val parentLogicalCameraId: String?
        get() = if (physicalId != null) cameraId else null
}

enum class LensType {
    ULTRA_WIDE,
    WIDE_MAIN,
    TELEPHOTO,
    FRONT,
    UNKNOWN
}

enum class LensSwitchMethod {
    STANDALONE_CAMERA_ID,
    PROBED_CAMERA_ID,
    LOGICAL_ZOOM_RATIO,
    PHYSICAL_OUTPUT_CONFIG,
    DEFAULT_ONLY
}

data class SupportedVideoConfig(
    val resolution: VideoResolution,
    // Actual YUV_420_888 sensor input dimensions. These must match Camera2/CameraX exactly.
    val width: Int,
    val height: Int,
    val supportedFps: List<VideoFrameRate>,
    val maxBitrateBps: Int,
    val minFrameDurationNs: Long,
    val verifiedYuvStream: Boolean,
    val encoderName: String? = null,
    // Encoded MP4 dimensions can differ from the sensor input for Camera Pro-style 8 MP UHD.
    val outputWidth: Int = width,
    val outputHeight: Int = height
)

/**
 * Camera Pro-compatible eligibility for treating a real 8 MP-class 4:3 YUV stream as
 * the source for a UHD 3840x2160 encoded output. The output is cropped and scaled by
 * the GPU; this does not claim that the sensor natively outputs 3840x2160 pixels.
 */
internal object CameraVideoInputPolicy {
    fun isEightMpFourThreeSource(width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0) return false
        val pixels = width.toLong() * height.toLong()
        val aspect = minOf(width, height).toFloat() / maxOf(width, height).toFloat()
        return pixels >= 7_500_000L &&
            pixels < 12_000_000L &&
            abs(aspect - (3f / 4f)) <= 0.04f
    }
}

data class AuxiliaryDiscoveryReport(
    val allPublicCameraIds: List<String>,
    val allDiscoveredRearLenses: List<DetectedLensInfo>,
    val rearLenses: List<DetectedLensInfo>, // selectable rear lenses (distinct optical presets)
    val frontLens: DetectedLensInfo?,
    val logicalMultiCamPhysicalIds: Map<String, Set<String>>,
    val physicalIdErrors: Map<String, String> = emptyMap(),
    val accessibleVendorTagsSample: List<String>,
    val inaccessibleNote: String?
)

/**
 * Legitimate Camera2 multi-camera, high-resolution sensor, and YUV_420_888 stream enumerator.
 * - Inspects all public camera IDs AND all physical sub-camera IDs (API 28+)
 * - Does not silently deduplicate distinct physical/public identities
 * - Queries real SCALER_STREAM_CONFIGURATION_MAP YUV_420_888 sizes, min frame durations,
 *   AE FPS ranges, and MediaCodec AVC encoder capabilities
 * - Queries API 31+ ULTRA_HIGH_RESOLUTION_SENSOR + MAXIMUM_RESOLUTION JPEG sizes
 * - Logs structured [LENS] and [YUV_PIPELINE] diagnostics honestly
 */
class CameraLensDetector(private val context: Context) {

    private val lensTag = "[LENS]"
    private val yuvTag = "[YUV_PIPELINE]"
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    /**
     * Some OEM Camera2 HALs accept additional numeric camera IDs that are omitted from
     * CameraManager.cameraIdList. Probe the same conservative 0..5 range used by Camera Pro,
     * but only keep IDs that return a real backward-compatible rear camera with JPEG output.
     * Failed probes are expected on most devices and are never treated as fatal errors.
     */
    private fun probeAdditionalRearCameraIds(publicIds: Set<String>): List<String> {
        val manufacturer = Build.MANUFACTURER.orEmpty().lowercase()
        if (manufacturer in setOf("google", "huawei", "honor")) return emptyList()

        val candidates = buildList {
            addAll((0..5).map { it.toString() })
            if (manufacturer.contains("samsung")) addAll(listOf("52", "54", "56", "58"))
        }

        return candidates.asSequence()
            .filterNot(publicIds::contains)
            .mapNotNull { id ->
                val chars = runCatching { cameraManager.getCameraCharacteristics(id) }
                    .getOrElse { error ->
                        Log.d(lensTag, "Hidden camera ID probe '$id' unavailable: ${error.javaClass.simpleName}")
                        return@mapNotNull null
                    }
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val usable = facing == CameraCharacteristics.LENS_FACING_BACK &&
                    caps?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE) == true &&
                    !map?.getOutputSizes(ImageFormat.JPEG).isNullOrEmpty()
                if (!usable) {
                    Log.d(lensTag, "Hidden camera ID probe '$id' rejected: facing=$facing backwardCompatible=${caps?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE)} jpeg=${!map?.getOutputSizes(ImageFormat.JPEG).isNullOrEmpty()}")
                    null
                } else {
                    Log.i(lensTag, "Hidden rear camera ID probe succeeded: id=$id")
                    id
                }
            }
            .distinct()
            .toList()
    }

    fun discoverAll(): AuxiliaryDiscoveryReport {
        val publicIds = runCatching { cameraManager.cameraIdList.toList() }.getOrDefault(emptyList())
        val publicIdSet = publicIds.toSet()
        // Physical IDs reported by logical cameras are queryable through getCameraCharacteristics(),
        // but are not standalone IDs that can be passed to openCamera(). Exclude them from numeric probing.
        val logicalPhysicalIdsForProbe = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            publicIds.flatMap { id ->
                runCatching { cameraManager.getCameraCharacteristics(id).physicalCameraIds }
                    .getOrDefault(emptySet())
            }.toSet()
        } else emptySet()
        val probedIds = probeAdditionalRearCameraIds(publicIdSet + logicalPhysicalIdsForProbe)
        val enumerationIds = (publicIds + probedIds).distinct()
        val logicalPhysicalMap = mutableMapOf<String, Set<String>>()
        val physicalIdErrors = mutableMapOf<String, String>()
        val vendorKeysFound = mutableSetOf<String>()
        val allRearCandidates = mutableListOf<DetectedLensInfo>()
        var frontCandidate: DetectedLensInfo? = null

        val avcEncoder = findHardwareAvcEncoder()
        Log.i(
            lensTag,
            "=== Camera2 Enumeration Start (SDK=${Build.VERSION.SDK_INT}) publicIds=$publicIds probedIds=$probedIds avcEncoder=${avcEncoder?.name ?: "none"} ==="
        )

        for (id in enumerationIds) {
            val chars = runCatching { cameraManager.getCameraCharacteristics(id) }.getOrElse { err ->
                val reason = "${err.javaClass.simpleName}: ${err.message}"
                physicalIdErrors["pub:$id"] = reason
                Log.w(lensTag, "Cannot query CameraCharacteristics for public ID '$id': $reason")
                null
            } ?: continue

            val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: continue
            val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
            val isLogical = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)
            val zoomRatioRange = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching { chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) }.getOrNull()
            } else null

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching {
                    chars.keys.forEach { key ->
                        val name = key.name
                        if (!name.startsWith("android.")) vendorKeysFound.add(name)
                    }
                }
            }

            if (facing == CameraCharacteristics.LENS_FACING_FRONT) {
                if (frontCandidate == null) {
                    frontCandidate = buildLensInfo(
                        cameraId = id,
                        physicalId = null,
                        isStandalonePublic = id in publicIdSet,
                        isLogicalMultiCamera = isLogical,
                        parentZoomRange = zoomRatioRange,
                        chars = chars,
                        isFront = true,
                        avcEncoder = avcEncoder
                    )
                }
                continue
            }

            if (facing != CameraCharacteristics.LENS_FACING_BACK) continue

            // Always record standalone / logical public rear camera
            val publicInfo = buildLensInfo(
                cameraId = id,
                physicalId = null,
                isStandalonePublic = id in publicIdSet,
                isLogicalMultiCamera = isLogical,
                parentZoomRange = zoomRatioRange,
                chars = chars,
                isFront = false,
                avcEncoder = avcEncoder
            )
            allRearCandidates.add(publicInfo)

            // Enumerate physical sub-cameras inside logical multi-cameras (API 28+)
            if (isLogical && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val physIds = runCatching { chars.physicalCameraIds }.getOrElse { err ->
                    physicalIdErrors["logical:$id:list"] = "${err.javaClass.simpleName}: ${err.message}"
                    Log.w(lensTag, "Logical camera '$id' failed reading physicalCameraIds: ${err.message}")
                    emptySet()
                }
                if (physIds.isNotEmpty()) {
                    logicalPhysicalMap[id] = physIds
                    Log.i(lensTag, "Logical camera '$id' exposes physicalCameraIds=$physIds zoomRange=$zoomRatioRange")
                    for (physId in physIds) {
                        val physChars = runCatching {
                            cameraManager.getCameraCharacteristics(physId)
                        }.getOrElse { err ->
                            val reason = "${err.javaClass.simpleName}: ${err.message}"
                            physicalIdErrors["$id:phys:$physId"] = reason
                            Log.w(
                                lensTag,
                                "Physical ID '$physId' inside logical '$id' failed getCameraCharacteristics: $reason"
                            )
                            null
                        } ?: continue

                        val physFacing = physChars.get(CameraCharacteristics.LENS_FACING)
                        if (physFacing != null && physFacing != CameraCharacteristics.LENS_FACING_BACK) {
                            Log.i(lensTag, "Skipping non-rear physical ID '$physId' (facing=$physFacing) inside logical '$id'")
                            continue
                        }

                        val physInfo = buildLensInfo(
                            cameraId = id,
                            physicalId = physId,
                            isStandalonePublic = physId in publicIdSet,
                            isLogicalMultiCamera = false,
                            parentZoomRange = zoomRatioRange,
                            chars = physChars,
                            isFront = false,
                            avcEncoder = avcEncoder
                        )
                        allRearCandidates.add(physInfo)
                    }
                } else {
                    Log.i(lensTag, "Logical camera '$id' reports empty physicalCameraIds")
                }
            }
        }

        // Determine reference main wide focal length (~20–34mm eq) strictly from verified metadata
        val mainRear = allRearCandidates.firstOrNull {
            it.isBackwardCompatible && it.focalLength35mmEquiv != null && it.focalLength35mmEquiv in 20..34 && it.physicalId == null
        } ?: allRearCandidates.firstOrNull {
            it.isBackwardCompatible && it.focalLength35mmEquiv != null && it.focalLength35mmEquiv in 20..34
        } ?: allRearCandidates.firstOrNull { it.isBackwardCompatible && it.physicalId == null }
            ?: allRearCandidates.firstOrNull()
        val mainEquiv = mainRear?.focalLength35mmEquiv

        // Classify ALL discovered rear candidates without dropping distinct cameraId/physicalId pairs
        val classifiedAll = allRearCandidates
            .distinctBy { it.identityKey }
            .map { lens ->
                val equiv = lens.focalLength35mmEquiv
                val type = when {
                    !lens.isBackwardCompatible -> LensType.UNKNOWN
                    else -> OpticalClassifier.classifyRearLens(equiv, lens.discoveryConfidence)
                }
                val zoomEq = OpticalCalibrationMath.computeCalibratedRatio(
                    lens = lens,
                    mainLens = mainRear,
                    outputAspect = null
                )
                val videoZoomEq = OpticalCalibrationMath.computeCalibratedRatio(
                    lens = lens,
                    mainLens = mainRear,
                    outputAspect = OpticalCalibrationMath.VIDEO_ASPECT_16_9
                )
                val label = when (type) {
                    LensType.ULTRA_WIDE -> {
                        val rounded = (zoomEq * 10f).roundToInt() / 10f
                        "${rounded.coerceIn(0.4f, 0.8f)}"
                    }
                    LensType.WIDE_MAIN -> "1×"
                    LensType.TELEPHOTO -> {
                        val r = zoomEq.roundToInt().coerceAtLeast(2)
                        "$r"
                    }
                    LensType.FRONT -> "Front"
                    LensType.UNKNOWN -> if (equiv != null) "${equiv}mm?" else "ID ${lens.physicalId ?: lens.cameraId}"
                }

                // Determine honest switch mechanism for this specific lens
                val switchMethod: LensSwitchMethod
                val accessNote: String?
                when {
                    !lens.isBackwardCompatible -> {
                        switchMethod = LensSwitchMethod.DEFAULT_ONLY
                        accessNote = "Non-backward-compatible sensor (depth/IR/aux)"
                    }
                    lens.physicalId == null && !lens.isStandalonePublic -> {
                        switchMethod = LensSwitchMethod.PROBED_CAMERA_ID
                        accessNote = "Hidden numeric Camera2 ID '${lens.cameraId}' discovered outside cameraIdList"
                    }
                    lens.physicalId == null -> {
                        switchMethod = LensSwitchMethod.STANDALONE_CAMERA_ID
                        accessNote = if (lens.discoveryConfidence != DiscoveryConfidence.HIGH_METADATA) {
                            "Incomplete optical metadata (focal=${lens.focalLengthMm}mm, sensor=${lens.sensorWidthMm}x${lens.sensorHeightMm}mm)"
                        } else null
                    }
                    lens.isStandalonePublic -> {
                        switchMethod = LensSwitchMethod.STANDALONE_CAMERA_ID
                        accessNote = "Also exposed standalone as public ID '${lens.physicalId}'"
                    }
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.P -> {
                        val zRange = lens.zoomRatioRange
                        val canReachViaLogicalZoom = zRange != null &&
                            ((type == LensType.ULTRA_WIDE && zRange.lower <= 0.85f) ||
                                (type == LensType.TELEPHOTO && zRange.upper >= zoomEq * 0.9f))
                        if (canReachViaLogicalZoom) {
                            switchMethod = LensSwitchMethod.LOGICAL_ZOOM_RATIO
                            accessNote = "Logical zoomRatio switch on parent '${lens.cameraId}' (range $zRange); physical ID '${lens.physicalId}' must be verified in CaptureResult"
                        } else {
                            switchMethod = LensSwitchMethod.PHYSICAL_OUTPUT_CONFIG
                            accessNote = "Hidden physical ID '${lens.physicalId}' in logical '${lens.cameraId}'; requires OutputConfiguration.setPhysicalCameraId"
                        }
                    }
                    else -> {
                        switchMethod = LensSwitchMethod.DEFAULT_ONLY
                        accessNote = "Physical camera routing requires API 28+ (current SDK=${Build.VERSION.SDK_INT})"
                    }
                }

                lens.copy(
                    lensType = type,
                    zoomEquivalent = zoomEq,
                    videoZoomEquivalent = videoZoomEq,
                    label = label,
                    switchMethod = switchMethod,
                    accessNote = accessNote ?: lens.accessNote
                )
            }
            .sortedWith(
                compareBy(
                    { it.focalLength35mmEquiv ?: Int.MAX_VALUE },
                    { if (it.physicalId == null) 0 else 1 }
                )
            )

        // Selectable rear lenses: exclude UNKNOWN/non-compatible entries so we never show fake optical buttons
        val selectableRear = buildSelectableRearLenses(classifiedAll)

        val verifiedUltraWide = classifiedAll.any {
            it.lensType == LensType.ULTRA_WIDE && it.discoveryConfidence == DiscoveryConfidence.HIGH_METADATA
        }
        val note = when {
            !verifiedUltraWide && logicalPhysicalMap.isEmpty() && physicalIdErrors.isEmpty() -> {
                "Outcome A (HAL-hidden): No verified ultra-wide camera in public IDs ($publicIds) or additional probed IDs ($probedIds), and no logical multi-camera physical IDs reported. " +
                    "On Motorola/Qualcomm devices, OEM-restricted auxiliary sensors cannot be opened by third-party Camera2 apps."
            }
            !verifiedUltraWide && physicalIdErrors.isNotEmpty() -> {
                "Outcome B/E (Query error): Physical camera queries failed (${physicalIdErrors.entries.joinToString("; ") { "${it.key}=${it.value}" }})."
            }
            !verifiedUltraWide -> {
                "Outcome C (Metadata/non-UW): Logical physical IDs checked ($logicalPhysicalMap), but none have verified ultra-wide (<20mm eq) metadata."
            }
            else -> {
                val uw = selectableRear.firstOrNull { it.lensType == LensType.ULTRA_WIDE }
                uw?.accessNote
            }
        }

        // Structured diagnostic dump
        classifiedAll.forEach { l ->
            val yuvSummary = l.supportedVideoConfigs.joinToString(",") {
                "${it.resolution.shortLabel}@${it.supportedFps.joinToString("/") { f -> f.value.toString() }}(yuv=${it.verifiedYuvStream},in=${it.width}x${it.height},minDurNs=${it.minFrameDurationNs})"
            }.ifEmpty { "none-verified" }
            Log.i(
                lensTag,
                "Candidate [${l.identityKey}] type=${l.lensType} conf=${l.discoveryConfidence} compat=${l.isBackwardCompatible} " +
                    "standalone=${l.isStandalonePublic} logical=${l.isLogicalMultiCamera} " +
                    "focal=${l.focalLengthMm ?: "null"}mm sensor=${l.sensorWidthMm ?: "null"}x${l.sensorHeightMm ?: "null"}mm " +
                    "equiv35=${l.focalLength35mmEquiv ?: "null"}mm zoomEq=${"%.4f".format(l.zoomEquivalent)} " +
                    "videoZoomEq=${"%.4f".format(l.videoZoomEquivalent)} " +
                    "zoomRange=${l.zoomRatioRange} switch=${l.switchMethod} " +
                    "jpeg=${l.maxJpegSize?.let { "${it.width}x${it.height}" }} " +
                    "ultraHighRes=${l.supportsUltraHighResSensor} maxResJpeg=${l.maxResJpegSize?.let { "${it.width}x${it.height}" }} " +
                    "pixelArray=${l.pixelArraySize?.let { "${it.width}x${it.height}" }} " +
                    "activeArray=${l.activeArraySize?.let { "${it.width()}x${it.height()}" }} " +
                    "yuvConfigs=[$yuvSummary] note=${l.accessNote ?: "ok"}"
            )
        }
        if (physicalIdErrors.isNotEmpty()) {
            Log.w(lensTag, "Physical/public query errors: $physicalIdErrors")
        }
        Log.i(
            lensTag,
            "Selectable rear lenses: ${selectableRear.map { "${it.label}[${it.identityKey}|${it.switchMethod}|${it.discoveryConfidence}]" }}"
        )
        if (note != null) Log.i(lensTag, "Note: $note")

        return AuxiliaryDiscoveryReport(
            allPublicCameraIds = publicIds,
            allDiscoveredRearLenses = classifiedAll,
            rearLenses = selectableRear,
            frontLens = frontCandidate,
            logicalMultiCamPhysicalIds = logicalPhysicalMap,
            physicalIdErrors = physicalIdErrors,
            accessibleVendorTagsSample = vendorKeysFound.take(16),
            inaccessibleNote = note
        )
    }

    /**
     * Produces selectable rear lenses while preserving distinct focal lengths (e.g., 14mm vs 16mm UW,
     * 24mm wide, 50mm/75mm tele) and preferring the most reliable switch route when two entries
     * refer to the exact same physical sensor.
     * Excludes non-compatible or UNKNOWN-classification entries from fake optical zoom presets.
     */
    private fun buildSelectableRearLenses(all: List<DetectedLensInfo>): List<DetectedLensInfo> {
        val candidates = all.filter { l ->
            l.isBackwardCompatible && l.lensType != LensType.UNKNOWN
        }.ifEmpty {
            // Always keep at least one primary backward-compatible rear camera even if metadata was incomplete
            all.filter { it.isBackwardCompatible && it.physicalId == null }.ifEmpty { all.take(1) }
        }

        val result = mutableListOf<DetectedLensInfo>()
        val sorted = candidates.sortedBy { it.focalLength35mmEquiv ?: 24 }
        for (lens in sorted) {
            val existingIdx = result.indexOfFirst { existing ->
                val a = existing.focalLength35mmEquiv
                val b = lens.focalLength35mmEquiv
                a != null && b != null && abs(a - b) <= 3 && existing.lensType == lens.lensType
            }
            if (existingIdx < 0) {
                result.add(lens)
            } else {
                val existing = result[existingIdx]
                val preferNew = when (lens.lensType) {
                    LensType.WIDE_MAIN -> {
                        (lens.isLogicalMultiCamera && !existing.isLogicalMultiCamera) ||
                            (lens.physicalId == null && existing.physicalId != null && !existing.isLogicalMultiCamera)
                    }
                    else -> {
                        // Prefer a directly public sensor, then logical zoom, then the documented
                        // physical-output route over a numeric probe that may only be queryable metadata.
                        (lens.isStandalonePublic && lens.physicalId == null && existing.physicalId != null) ||
                            (lens.switchMethod == LensSwitchMethod.LOGICAL_ZOOM_RATIO && existing.switchMethod == LensSwitchMethod.PHYSICAL_OUTPUT_CONFIG) ||
                            (lens.switchMethod == LensSwitchMethod.PHYSICAL_OUTPUT_CONFIG && existing.switchMethod == LensSwitchMethod.PROBED_CAMERA_ID)
                    }
                }
                if (preferNew) {
                    result[existingIdx] = lens
                }
            }
        }
        return result
    }

    private fun buildLensInfo(
        cameraId: String,
        physicalId: String?,
        isStandalonePublic: Boolean,
        isLogicalMultiCamera: Boolean,
        parentZoomRange: Range<Float>?,
        chars: CameraCharacteristics,
        isFront: Boolean,
        avcEncoder: MediaCodecInfo?
    ): DetectedLensInfo {
        val focalLengths = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
        val focalMm = focalLengths?.firstOrNull()?.takeIf { it > 0f && !it.isNaN() }
        val sensorSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val sensorW = sensorSize?.width?.takeIf { it > 0f && !it.isNaN() }
        val sensorH = sensorSize?.height?.takeIf { it > 0f && !it.isNaN() }
        val pixelArray = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)

        val (equiv35, confidence) = OpticalClassifier.compute35mmEquivalent(
            focalLengthMm = focalMm,
            sensorWidthMm = sensorW,
            sensorHeightMm = sensorH
        )

        val apertures = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)
        val aperture = apertures?.firstOrNull() ?: 1.8f
        val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        val isBackwardCompatible = caps.isEmpty() ||
            caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE)
        val manualSensor = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
        val supportsRaw = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)
        val minFocus = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val manualFocus = minFocus > 0f
        val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: Range(100, 1600)
        val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: Range(250_000L, 500_000_000L)

        val stabModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: IntArray(0)
        val hasStab = stabModes.contains(CameraCharacteristics.CONTROL_VIDEO_STABILIZATION_MODE_ON)
        val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: IntArray(0)
        val hasOis = oisModes.contains(CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_ON)
        val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: if (isFront) 270 else 90
        val tsSource = chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)
        val isRealtimeTs = tsSource == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
        Log.i(
            "[EIS+]",
            "Lens ${physicalId ?: cameraId} (front=$isFront): sensorOrient=${sensorOrientation}deg " +
                "tsSource=${if (isRealtimeTs) "REALTIME" else "UNKNOWN"} halEis=$hasStab ois=$hasOis"
        )

        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val jpegSizes = map?.getOutputSizes(ImageFormat.JPEG).orEmpty()
        val maxJpeg = jpegSizes.maxByOrNull { it.width.toLong() * it.height.toLong() }

        // API 31+ Ultra-High Resolution Sensor inspection
        val supportsUltraHighRes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR)
        } else false

        val maxResJpeg = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && supportsUltraHighRes) {
            val maxMap = runCatching {
                chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION)
            }.getOrNull()
            maxMap?.getOutputSizes(ImageFormat.JPEG)
                ?.maxByOrNull { it.width.toLong() * it.height.toLong() }
        } else null

        if (supportsUltraHighRes || maxResJpeg != null) {
            Log.i(
                "[HI_RES]",
                "Lens ${physicalId ?: cameraId}: ultraHighResCap=$supportsUltraHighRes normalMaxJpeg=$maxJpeg maxResJpeg=$maxResJpeg pixelArray=$pixelArray"
            )
        }

        // Honest check: sustained 30fps RAW_SENSOR video support requires outputMinFrameDuration <= 34ms
        val rawSustained = if (supportsRaw && map != null) {
            val rawSizes = map.getOutputSizes(ImageFormat.RAW_SENSOR).orEmpty()
            rawSizes.any { sz ->
                val minDurNs = runCatching {
                    map.getOutputMinFrameDuration(ImageFormat.RAW_SENSOR, sz)
                }.getOrDefault(Long.MAX_VALUE)
                minDurNs in 1L..34_000_000L
            }
        } else false

        val yuvSizes = map?.getOutputSizes(ImageFormat.YUV_420_888)
            ?.sortedByDescending { it.width.toLong() * it.height.toLong() }
            .orEmpty()

        val videoConfigs = probeYuvVideoConfigs(
            cameraId = physicalId ?: cameraId,
            chars = chars,
            yuvSizes = yuvSizes,
            avcEncoder = avcEncoder
        )

        return DetectedLensInfo(
            cameraId = cameraId,
            physicalId = physicalId,
            isStandalonePublic = isStandalonePublic,
            isLogicalMultiCamera = isLogicalMultiCamera,
            isFront = isFront,
            focalLengthMm = focalMm,
            focalLength35mmEquiv = equiv35,
            sensorWidthMm = sensorW,
            sensorHeightMm = sensorH,
            discoveryConfidence = confidence,
            aperture = aperture,
            label = if (isFront) "Front" else (equiv35?.let { "${it}mm" } ?: "ID ${physicalId ?: cameraId}"),
            zoomEquivalent = 1f,
            zoomRatioRange = parentZoomRange,
            lensType = if (isFront) LensType.FRONT else LensType.UNKNOWN,
            hasFlash = hasFlash,
            supportsManualSensor = manualSensor,
            supportsManualFocus = manualFocus,
            supportsRawSensor = supportsRaw,
            supportsSustainedRawVideo = rawSustained,
            supportsVideoStabilization = hasStab,
            supportsUltraHighResSensor = supportsUltraHighRes,
            maxJpegSize = maxJpeg,
            maxResJpegSize = maxResJpeg,
            pixelArraySize = pixelArray,
            activeArraySize = activeArray,
            minFocusDistance = minFocus,
            isoRange = isoRange,
            exposureTimeRangeNs = expRange,
            supportedYuvSizes = yuvSizes,
            supportedVideoConfigs = videoConfigs,
            switchMethod = LensSwitchMethod.STANDALONE_CAMERA_ID,
            videoColorCaps = VideoColorCapabilityProbe.probe(chars),
            availableApertures = apertures?.toList()?.distinct()?.sorted().orEmpty(),
            isBackwardCompatible = isBackwardCompatible,
            sensorOrientation = sensorOrientation,
            supportsOis = hasOis,
            isTimestampSourceRealtime = isRealtimeTs
        )
    }

    /**
     * Queries ACTUAL ImageFormat.YUV_420_888 stream sizes, output minimum frame durations,
     * AE FPS ranges, AND MediaCodec AVC encoder capabilities.
     * Never trusts MediaRecorder sizes as proof that YUV_420_888 supports that resolution/FPS!
     */
    private fun probeYuvVideoConfigs(
        cameraId: String,
        chars: CameraCharacteristics,
        yuvSizes: List<Size>,
        avcEncoder: MediaCodecInfo?
    ): List<SupportedVideoConfig> {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return emptyList()
        val aeFpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty()
        val aeSupports30 = aeFpsRanges.isEmpty() || aeFpsRanges.any { it.upper >= 30 }
        val aeSupports60 = aeFpsRanges.any { it.upper >= 60 }
        val avcCaps = runCatching {
            avcEncoder?.getCapabilitiesForType("video/avc")?.videoCapabilities
        }.getOrNull()

        val targets = listOf(
            VideoResolution.RES_720P to (1280 to 720),
            VideoResolution.RES_1080P to (1920 to 1080),
            VideoResolution.RES_4K to (3840 to 2160)
        )

        val results = mutableListOf<SupportedVideoConfig>()
        for ((res, dims) in targets) {
            val (w, h) = dims
            // Exact match required for genuine native YUV input (never upscale smaller stream!)
            val yuvMatch = yuvSizes.firstOrNull { it.width == w && it.height == h }
            if (yuvMatch == null) {
                Log.d(yuvTag, "cam=$cameraId ${res.label} (${w}x${h}) NOT present in YUV_420_888 output sizes")
                continue
            }

            val minDurNs = runCatching {
                map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, yuvMatch)
            }.getOrDefault(0L)

            val fps30AllowedBySensor = aeSupports30 && (minDurNs == 0L || minDurNs <= 34_500_000L)
            val codec30 = avcCaps?.areSizeAndRateSupported(w, h, 30.0) == true
            if (!fps30AllowedBySensor || !codec30) {
                Log.d(
                    yuvTag,
                    "cam=$cameraId ${res.label} (${w}x${h}) YUV rejected at 30fps: minDurNs=$minDurNs ae30=$aeSupports30 codec30=$codec30"
                )
                continue
            }

            val fpsList = mutableListOf(VideoFrameRate.FPS_30)
            val fps60AllowedBySensor = aeSupports60 && (minDurNs in 1L..17_500_000L)
            val codec60 = avcCaps?.areSizeAndRateSupported(w, h, 60.0) ?: false
            if (fps60AllowedBySensor && codec60) {
                fpsList.add(VideoFrameRate.FPS_60)
            } else if (aeSupports60 || minDurNs in 1L..17_500_000L) {
                Log.d(
                    yuvTag,
                    "cam=$cameraId ${res.label} (${w}x${h}) YUV 60fps unsupported: minDurNs=$minDurNs ae60=$aeSupports60 codec60=$codec60"
                )
            }

            val bitrate = when (res) {
                VideoResolution.RES_720P -> 10_000_000
                VideoResolution.RES_1080P -> 20_000_000
                VideoResolution.RES_4K -> 45_000_000
            }
            results.add(
                SupportedVideoConfig(
                    resolution = res,
                    width = yuvMatch.width,
                    height = yuvMatch.height,
                    supportedFps = fpsList,
                    maxBitrateBps = bitrate,
                    minFrameDurationNs = minDurNs,
                    verifiedYuvStream = true,
                    encoderName = avcEncoder?.name
                )
            )
        }

        // Camera Pro rule: an approximately 8 MP 4:3 YUV source can feed a UHD
        // encoder canvas. Keep the real sensor input dimensions separate from the MP4
        // output dimensions; the GPU renderer performs the center crop and scale.
        if (results.none { it.resolution == VideoResolution.RES_4K }) {
            val eightMpSource = yuvSizes
                .filter { CameraVideoInputPolicy.isEightMpFourThreeSource(it.width, it.height) }
                .maxByOrNull { it.width.toLong() * it.height.toLong() }
            if (eightMpSource != null) {
                val minDurNs = runCatching {
                    map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, eightMpSource)
                }.getOrDefault(0L)
                val sensor30 = aeSupports30 && (minDurNs == 0L || minDurNs <= 34_500_000L)
                val encoder30 = runCatching {
                    avcCaps?.areSizeAndRateSupported(3840, 2160, 30.0) == true
                }.getOrDefault(false)
                if (sensor30 && encoder30) {
                    val fpsList = mutableListOf(VideoFrameRate.FPS_30)
                    val sensor60 = aeSupports60 && minDurNs in 1L..17_500_000L
                    val encoder60 = runCatching {
                        avcCaps?.areSizeAndRateSupported(3840, 2160, 60.0) == true
                    }.getOrDefault(false)
                    if (sensor60 && encoder60) fpsList.add(VideoFrameRate.FPS_60)

                    results.add(
                        SupportedVideoConfig(
                            resolution = VideoResolution.RES_4K,
                            width = eightMpSource.width,
                            height = eightMpSource.height,
                            supportedFps = fpsList,
                            maxBitrateBps = 45_000_000,
                            minFrameDurationNs = minDurNs,
                            verifiedYuvStream = true,
                            encoderName = avcEncoder?.name,
                            outputWidth = 3840,
                            outputHeight = 2160
                        )
                    )
                    Log.i(
                        yuvTag,
                        "cam=$cameraId UHD enabled via 8 MP 4:3 YUV input " +
                            "${eightMpSource.width}x${eightMpSource.height} -> 3840x2160@30 " +
                            "(GPU crop/scale; not native 4K sensor output)"
                    )
                } else {
                    Log.d(
                        yuvTag,
                        "cam=$cameraId 8 MP input ${eightMpSource.width}x${eightMpSource.height} " +
                            "cannot feed UHD@30: minDurNs=$minDurNs sensor30=$sensor30 encoder30=$encoder30"
                    )
                }
            }
        }

        // If there is no canonical size, only expose a fallback YUV stream when it is
        // genuinely 16:9. A large 4:3 still/binned stream such as 4032x3024 must NEVER be
        // relabelled as 4K video: muxer rotation would turn it into the reported 3:4 output.
        if (results.isEmpty() && yuvSizes.isNotEmpty()) {
            val best = yuvSizes
                .filter { size ->
                    size.width >= 1280 && size.height >= 720 &&
                        abs(size.width.toFloat() / size.height.toFloat() - (16f / 9f)) <= 0.02f
                }
                .maxByOrNull { it.width.toLong() * it.height.toLong() }

            if (best == null) {
                Log.w(
                    yuvTag,
                    "cam=$cameraId has no genuine 16:9 YUV_420_888 video stream; refusing to advertise a 4:3 stream as 4K"
                )
            } else {
                val minDurNs = runCatching {
                    map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, best)
                }.getOrDefault(0L)
                val mappedRes = when {
                    best.width >= 3200 && best.height >= 1800 -> VideoResolution.RES_4K
                    best.width >= 1920 && best.height >= 1080 -> VideoResolution.RES_1080P
                    else -> VideoResolution.RES_720P
                }
                val fallbackBitrate = when (mappedRes) {
                    VideoResolution.RES_4K -> 45_000_000
                    VideoResolution.RES_1080P -> 16_000_000
                    VideoResolution.RES_720P -> 8_000_000
                }
                Log.w(
                    yuvTag,
                    "cam=$cameraId had no exact canonical YUV size; exposing 16:9 stream " +
                        "${best.width}x${best.height} as ${mappedRes.label}"
                )
                results.add(
                    SupportedVideoConfig(
                        resolution = mappedRes,
                        width = best.width,
                        height = best.height,
                        supportedFps = listOf(VideoFrameRate.FPS_30),
                        maxBitrateBps = fallbackBitrate,
                        minFrameDurationNs = minDurNs,
                        verifiedYuvStream = true,
                        encoderName = avcEncoder?.name
                    )
                )
            }
        }

        return results
    }

    private fun findHardwareAvcEncoder(): MediaCodecInfo? {
        return runCatching {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            val encoders = list.codecInfos.filter {
                it.isEncoder && it.supportedTypes.any { t -> t.equals("video/avc", ignoreCase = true) }
            }
            // This app feeds frames into a MediaCodec input Surface; size support without
            // COLOR_FormatSurface is not sufficient for this recording pipeline.
            val surfaceEncoders = encoders.filter { info ->
                runCatching {
                    info.getCapabilitiesForType("video/avc").colorFormats.contains(
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                    )
                }.getOrDefault(false)
            }
            fun supportsSurfaceUhd30(info: MediaCodecInfo): Boolean = runCatching {
                info.getCapabilitiesForType("video/avc").videoCapabilities
                    ?.areSizeAndRateSupported(3840, 2160, 30.0) == true
            }.getOrDefault(false)

            // Choose a hardware surface encoder that supports UHD when available. Otherwise
            // use another surface encoder, but never a codec the GPU pipeline cannot feed.
            surfaceEncoders.firstOrNull {
                supportsSurfaceUhd30(it) &&
                    (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
                        (it.isHardwareAccelerated && !it.isSoftwareOnly))
            } ?: surfaceEncoders.firstOrNull(::supportsSurfaceUhd30)
                ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    surfaceEncoders.firstOrNull { it.isHardwareAccelerated && !it.isSoftwareOnly }
                        ?: surfaceEncoders.firstOrNull()
                } else {
                    surfaceEncoders.firstOrNull { !it.name.contains("OMX.google", ignoreCase = true) }
                        ?: surfaceEncoders.firstOrNull()
                }
        }.getOrNull()
    }
}
