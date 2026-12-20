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
 * Represents a genuine physical, logical, or standalone lens discovered via Camera2 APIs.
 * Never fabricates camera IDs or claims OEM-gated cameras are accessible.
 */
data class DetectedLensInfo(
    val cameraId: String,
    val physicalId: String?, // non-null when exposed as a physical sub-camera inside a logical camera
    val isStandalonePublic: Boolean, // true if this exact sensor ID appears in cameraIdList
    val isLogicalMultiCamera: Boolean,
    val isFront: Boolean,
    val focalLengthMm: Float,
    val focalLength35mmEquiv: Int,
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
    val availableApertures: List<Float> = emptyList()
) {
    /** Unique identity key preserving logical parent + physical sub-camera distinction. */
    val identityKey: String
        get() = if (physicalId != null) "${cameraId}:phys:$physicalId" else "${cameraId}:pub"
}

enum class LensType {
    ULTRA_WIDE,
    WIDE_MAIN,
    TELEPHOTO,
    FRONT
}

enum class LensSwitchMethod {
    STANDALONE_CAMERA_ID,
    LOGICAL_ZOOM_RATIO,
    PHYSICAL_OUTPUT_CONFIG,
    DEFAULT_ONLY
}

data class SupportedVideoConfig(
    val resolution: VideoResolution,
    val width: Int,
    val height: Int,
    val supportedFps: List<VideoFrameRate>,
    val maxBitrateBps: Int,
    val minFrameDurationNs: Long,
    val verifiedYuvStream: Boolean,
    val encoderName: String? = null
)

data class AuxiliaryDiscoveryReport(
    val allPublicCameraIds: List<String>,
    val allDiscoveredRearLenses: List<DetectedLensInfo>,
    val rearLenses: List<DetectedLensInfo>, // selectable rear lenses (distinct optical presets)
    val frontLens: DetectedLensInfo?,
    val logicalMultiCamPhysicalIds: Map<String, Set<String>>,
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

    fun discoverAll(): AuxiliaryDiscoveryReport {
        val publicIds = runCatching { cameraManager.cameraIdList.toList() }.getOrDefault(emptyList())
        val publicIdSet = publicIds.toSet()
        val logicalPhysicalMap = mutableMapOf<String, Set<String>>()
        val vendorKeysFound = mutableSetOf<String>()
        val allRearCandidates = mutableListOf<DetectedLensInfo>()
        var frontCandidate: DetectedLensInfo? = null

        val avcEncoder = findHardwareAvcEncoder()
        Log.i(
            lensTag,
            "=== Camera2 Enumeration Start (SDK=${Build.VERSION.SDK_INT}) publicIds=$publicIds avcEncoder=${avcEncoder?.name ?: "none"} ==="
        )

        for (id in publicIds) {
            val chars = runCatching { cameraManager.getCameraCharacteristics(id) }.getOrElse { err ->
                Log.w(lensTag, "Cannot query CameraCharacteristics for public ID '$id': ${err.javaClass.simpleName}: ${err.message}")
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
                        isStandalonePublic = true,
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
                isStandalonePublic = true,
                isLogicalMultiCamera = isLogical,
                parentZoomRange = zoomRatioRange,
                chars = chars,
                isFront = false,
                avcEncoder = avcEncoder
            )
            allRearCandidates.add(publicInfo)

            // Enumerate physical sub-cameras inside logical multi-cameras (API 28+)
            if (isLogical && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val physIds = runCatching { chars.physicalCameraIds }.getOrDefault(emptySet())
                if (physIds.isNotEmpty()) {
                    logicalPhysicalMap[id] = physIds
                    Log.i(lensTag, "Logical camera '$id' exposes physicalCameraIds=$physIds zoomRange=$zoomRatioRange")
                    for (physId in physIds) {
                        val physChars = runCatching {
                            cameraManager.getCameraCharacteristics(physId)
                        }.getOrElse { err ->
                            Log.w(
                                lensTag,
                                "Physical ID '$physId' inside logical '$id' failed getCameraCharacteristics: ${err.javaClass.simpleName}: ${err.message}"
                            )
                            null
                        } ?: continue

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

        // Determine reference main wide focal length (~20–34mm eq) for zoom ratio calculations
        val mainRear = allRearCandidates.firstOrNull {
            it.focalLength35mmEquiv in 20..34 && it.physicalId == null
        } ?: allRearCandidates.firstOrNull { it.focalLength35mmEquiv in 20..34 }
            ?: allRearCandidates.firstOrNull()
        val mainEquiv = (mainRear?.focalLength35mmEquiv ?: 24).coerceAtLeast(18)

        // Classify ALL discovered rear candidates without dropping distinct cameraId/physicalId pairs
        val classifiedAll = allRearCandidates
            .distinctBy { it.identityKey }
            .map { lens ->
                val zoomEq = lens.focalLength35mmEquiv.toFloat() / mainEquiv.toFloat()
                val type = when {
                    lens.focalLength35mmEquiv < 20 -> LensType.ULTRA_WIDE
                    lens.focalLength35mmEquiv > 40 -> LensType.TELEPHOTO
                    else -> LensType.WIDE_MAIN
                }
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
                }

                // Determine honest switch mechanism for this specific lens
                val switchMethod: LensSwitchMethod
                val accessNote: String?
                when {
                    lens.physicalId == null -> {
                        switchMethod = LensSwitchMethod.STANDALONE_CAMERA_ID
                        accessNote = null
                    }
                    lens.isStandalonePublic -> {
                        // Exposed both inside logical camera and as a standalone ID
                        switchMethod = LensSwitchMethod.STANDALONE_CAMERA_ID
                        accessNote = "Also exposed standalone as ID '${lens.physicalId}'"
                    }
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.P -> {
                        val zRange = lens.zoomRatioRange
                        val canReachViaLogicalZoom = zRange != null &&
                            ((type == LensType.ULTRA_WIDE && zRange.lower <= 0.85f) ||
                                (type == LensType.TELEPHOTO && zRange.upper >= zoomEq * 0.9f))
                        if (canReachViaLogicalZoom) {
                            switchMethod = LensSwitchMethod.LOGICAL_ZOOM_RATIO
                            accessNote = "Logical zoomRatio switch on parent '${lens.cameraId}' (range $zRange) + physical fallback"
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
                    label = label,
                    switchMethod = switchMethod,
                    accessNote = accessNote ?: lens.accessNote
                )
            }
            .sortedWith(compareBy({ it.focalLength35mmEquiv }, { if (it.physicalId == null) 0 else 1 }))

        // Build selectable rear lenses: group by optical role/focal bucket so we don't hide extra distinct sensors,
        // while keeping the best switching representative for the zoom bar (prefer standalone/logical main over duplicate).
        val selectableRear = buildSelectableRearLenses(classifiedAll)

        val hasUltraWide = classifiedAll.any { it.lensType == LensType.ULTRA_WIDE }
        val note = when {
            !hasUltraWide && logicalPhysicalMap.isEmpty() -> {
                "No ultra-wide camera exposed by Camera2 public IDs ($publicIds) and no logical multi-camera physical IDs reported. " +
                    "OEM-restricted auxiliary cameras (common on Motorola/Qualcomm devices) cannot be accessed by third-party apps without OEM exposure."
            }
            !hasUltraWide -> {
                "Logical multi-camera physical IDs checked ($logicalPhysicalMap), but none have an ultra-wide (<20mm eq) focal length. " +
                    "If the device physically has an ultra-wide sensor, it is OEM-gated from Camera2 discovery."
            }
            else -> {
                val uw = selectableRear.firstOrNull { it.lensType == LensType.ULTRA_WIDE }
                uw?.accessNote
            }
        }

        // Structured diagnostic dump
        classifiedAll.forEach { l ->
            val yuvSummary = l.supportedVideoConfigs.joinToString(",") {
                "${it.resolution.shortLabel}@${it.supportedFps.joinToString("/") { f -> f.value.toString() }}(yuv=${it.verifiedYuvStream},in=${it.width}x${it.height})"
            }.ifEmpty { "none-verified" }
            Log.i(
                lensTag,
                "Candidate [${l.identityKey}] type=${l.lensType} standalone=${l.isStandalonePublic} logical=${l.isLogicalMultiCamera} " +
                    "focal=${l.focalLengthMm}mm(${l.focalLength35mmEquiv}mm eq) zoomEq=${"%.2f".format(l.zoomEquivalent)} " +
                    "zoomRange=${l.zoomRatioRange} switch=${l.switchMethod} " +
                    "jpeg=${l.maxJpegSize?.let { "${it.width}x${it.height}" }} " +
                    "ultraHighRes=${l.supportsUltraHighResSensor} maxResJpeg=${l.maxResJpegSize?.let { "${it.width}x${it.height}" }} " +
                    "pixelArray=${l.pixelArraySize?.let { "${it.width}x${it.height}" }} " +
                    "yuvConfigs=[$yuvSummary] note=${l.accessNote ?: "ok"}"
            )
        }
        Log.i(
            lensTag,
            "Selectable rear lenses: ${selectableRear.map { "${it.label}[${it.identityKey}|${it.switchMethod}]" }}"
        )
        if (note != null) Log.i(lensTag, "Note: $note")

        return AuxiliaryDiscoveryReport(
            allPublicCameraIds = publicIds,
            allDiscoveredRearLenses = classifiedAll,
            rearLenses = selectableRear,
            frontLens = frontCandidate,
            logicalMultiCamPhysicalIds = logicalPhysicalMap,
            accessibleVendorTagsSample = vendorKeysFound.take(12),
            inaccessibleNote = note
        )
    }

    /**
     * Produces selectable rear lenses while preserving distinct focal lengths (e.g., 14mm vs 16mm UW,
     * 24mm wide, 50mm/75mm tele) and preferring the most reliable switch route when two entries
     * refer to the exact same physical sensor.
     */
    private fun buildSelectableRearLenses(all: List<DetectedLensInfo>): List<DetectedLensInfo> {
        val result = mutableListOf<DetectedLensInfo>()
        // Group strictly by 35mm focal proximity (within 3mm) so distinct sensors are NOT collapsed by lensType alone
        val sorted = all.sortedBy { it.focalLength35mmEquiv }
        for (lens in sorted) {
            val existingIdx = result.indexOfFirst { existing ->
                abs(existing.focalLength35mmEquiv - lens.focalLength35mmEquiv) <= 3 &&
                    existing.lensType == lens.lensType
            }
            if (existingIdx < 0) {
                result.add(lens)
            } else {
                val existing = result[existingIdx]
                // Prefer logical/standalone public entry for WIDE_MAIN (so CameraX gets full multi-cam zoom range),
                // and prefer standalone public ID for UW/TELE if directly openable; otherwise prefer hidden physical entry with direct access.
                val preferNew = when (lens.lensType) {
                    LensType.WIDE_MAIN -> {
                        (lens.isLogicalMultiCamera && !existing.isLogicalMultiCamera) ||
                            (lens.physicalId == null && existing.physicalId != null && !existing.isLogicalMultiCamera)
                    }
                    else -> {
                        (lens.isStandalonePublic && lens.physicalId == null && existing.physicalId != null) ||
                            (lens.switchMethod == LensSwitchMethod.LOGICAL_ZOOM_RATIO && existing.switchMethod == LensSwitchMethod.PHYSICAL_OUTPUT_CONFIG)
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
        val focalMm = focalLengths?.firstOrNull() ?: if (isFront) 3.4f else 4.5f
        val sensorSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val pixelArray = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)

        val equiv35 = if (sensorSize != null && sensorSize.width > 0f && sensorSize.height > 0f) {
            val diag = sqrt(sensorSize.width * sensorSize.width + sensorSize.height * sensorSize.height)
            ((focalMm * 43.2666f) / diag).roundToInt().coerceIn(10, 250)
        } else {
            (focalMm * 5.4f).roundToInt().coerceIn(12, 200)
        }

        val apertures = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)
        val aperture = apertures?.firstOrNull() ?: 1.8f
        val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        val manualSensor = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
        val supportsRaw = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)
        val minFocus = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val manualFocus = minFocus > 0f
        val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: Range(100, 1600)
        val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: Range(250_000L, 500_000_000L)

        val stabModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: IntArray(0)
        val hasStab = stabModes.contains(CameraCharacteristics.CONTROL_VIDEO_STABILIZATION_MODE_ON)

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
            aperture = aperture,
            label = if (isFront) "Front" else "${equiv35}mm",
            zoomEquivalent = 1f,
            zoomRatioRange = parentZoomRange,
            lensType = if (isFront) LensType.FRONT else LensType.WIDE_MAIN,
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
            availableApertures = apertures?.toList()?.distinct()?.sorted().orEmpty()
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
            val codec30 = avcCaps?.areSizeAndRateSupported(w, h, 30.0) ?: (w <= 1920)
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

        // If none of the canonical 16:9 sizes exist in YUV_420_888, expose the highest genuine YUV size honestly
        if (results.isEmpty() && yuvSizes.isNotEmpty()) {
            val best = yuvSizes.firstOrNull { it.width <= 1920 && it.height <= 1080 } ?: yuvSizes.last()
            val minDurNs = runCatching {
                map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, best)
            }.getOrDefault(0L)
            val mappedRes = when {
                best.width >= 3200 -> VideoResolution.RES_4K
                best.width >= 1600 -> VideoResolution.RES_1080P
                else -> VideoResolution.RES_720P
            }
            Log.w(
                yuvTag,
                "cam=$cameraId had no exact 720p/1080p/4K YUV size; exposing genuine YUV size ${best.width}x${best.height} as ${mappedRes.label}"
            )
            results.add(
                SupportedVideoConfig(
                    resolution = mappedRes,
                    width = best.width,
                    height = best.height,
                    supportedFps = listOf(VideoFrameRate.FPS_30),
                    maxBitrateBps = if (best.width >= 1600) 16_000_000 else 8_000_000,
                    minFrameDurationNs = minDurNs,
                    verifiedYuvStream = true,
                    encoderName = avcEncoder?.name
                )
            )
        }

        return results
    }

    private fun findHardwareAvcEncoder(): MediaCodecInfo? {
        return runCatching {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            val encoders = list.codecInfos.filter {
                it.isEncoder && it.supportedTypes.any { t -> t.equals("video/avc", ignoreCase = true) }
            }
            // Prefer hardware-accelerated AVC encoder when available (API 29+)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                encoders.firstOrNull { it.isHardwareAccelerated && !it.isSoftwareOnly }
                    ?: encoders.firstOrNull()
            } else {
                encoders.firstOrNull { !it.name.contains("OMX.google", ignoreCase = true) }
                    ?: encoders.firstOrNull()
            }
        }.getOrNull()
    }
}
