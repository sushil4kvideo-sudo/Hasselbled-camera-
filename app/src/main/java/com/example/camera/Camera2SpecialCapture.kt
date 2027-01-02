package com.example.camera

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.provider.MediaStore
import android.util.Log
import android.util.Range
import android.util.Rational
import android.util.Size
import android.view.Surface
import com.example.data.FlashMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln

data class HiResCaptureResult(
    val uri: Uri,
    val requestedWidth: Int,
    val requestedHeight: Int,
    val savedWidth: Int,
    val savedHeight: Int,
    val megapixels: Double,
    val fileBytes: Int,
    val pixelModeLabel: String,
    val cameraId: String,
    val activePhysicalId: String?,
    val toastMessage: String
)

/**
 * Native Camera2 helper for capabilities that CameraX often hides or restricts:
 * 1. True HI_RES still capture using API 31+ SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION +
 *    SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION JPEG (falling back honestly
 *    to the highest normal JPEG size when ultra-high-res sensor mode is unavailable).
 * 2. Physical sub-camera YUV_420_888 streaming via OutputConfiguration.setPhysicalCameraId()
 *    for hidden ultra-wide / telephoto lenses inside logical multi-cameras.
 */
/**
 * Pure Kotlin selector for Camera2 video AE target FPS ranges and consistent HAL NR/edge modes.
 * Kept pure so JVM unit tests can verify exact selection and honest hardware fallback behavior.
 */
object AeFpsRangeSelector {
    /**
     * Picks the best supported AE target FPS range for video recording at [targetFps].
     * Priority:
     * 1. Exact fixed range `[targetFps, targetFps]` (prevents AE dropping 30 -> 24 in low light).
     * 2. Highest `lower` among ranges with `upper == targetFps`.
     * 3. Smallest `upper >= targetFps` (tie-break highest `lower`).
     * 4. Highest available `upper` (tie-break highest `lower`) as honest hardware fallback.
     */
    fun chooseBestVideoFpsRange(
        availableRanges: List<Pair<Int, Int>>,
        targetFps: Int
    ): Pair<Int, Int>? {
        if (availableRanges.isEmpty() || targetFps <= 0) return null
        val valid = availableRanges.filter { (lo, hi) -> lo > 0 && hi >= lo }
        if (valid.isEmpty()) return null

        valid.firstOrNull { (lo, hi) -> lo == targetFps && hi == targetFps }?.let { return it }

        valid.filter { (_, hi) -> hi == targetFps }
            .maxWithOrNull(compareBy<Pair<Int, Int>> { it.first }.thenBy { it.second })
            ?.let { return it }

        valid.filter { (_, hi) -> hi > targetFps }
            .minWithOrNull(compareBy<Pair<Int, Int>> { it.second }.thenByDescending { it.first })
            ?.let { return it }

        return valid.maxWithOrNull(compareBy<Pair<Int, Int>> { it.second }.thenBy { it.first })
    }

    fun selectAndroidRange(availableRanges: Array<Range<Int>>?, targetFps: Int): Range<Int>? {
        if (availableRanges.isNullOrEmpty()) return null
        val best = chooseBestVideoFpsRange(availableRanges.map { it.lower to it.upper }, targetFps)
            ?: return null
        return Range(best.first, best.second)
    }

    /**
     * Prefers HIGH_QUALITY ISP noise reduction for 4K/high-res video at <= 30fps (where 4x less
     * spatial downscaling makes sensor noise more visible than 1080p), while keeping FAST at
     * 1080p and 60fps to preserve natural 1080p look and real-time frame pacing.
     */
    fun chooseBestVideoNoiseReductionMode(
        availableModes: IntArray?,
        targetFps: Int = 30,
        isHighRes: Boolean = false
    ): Int? {
        if (availableModes == null || availableModes.isEmpty()) return null
        val preferHighQuality = isHighRes && targetFps <= 30
        return if (preferHighQuality) {
            when {
                CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY in availableModes ->
                    CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
                CaptureRequest.NOISE_REDUCTION_MODE_FAST in availableModes ->
                    CaptureRequest.NOISE_REDUCTION_MODE_FAST
                CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL in availableModes ->
                    CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL
                CaptureRequest.NOISE_REDUCTION_MODE_OFF in availableModes ->
                    CaptureRequest.NOISE_REDUCTION_MODE_OFF
                else -> availableModes.first()
            }
        } else {
            when {
                CaptureRequest.NOISE_REDUCTION_MODE_FAST in availableModes ->
                    CaptureRequest.NOISE_REDUCTION_MODE_FAST
                CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY in availableModes ->
                    CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
                CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL in availableModes ->
                    CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL
                CaptureRequest.NOISE_REDUCTION_MODE_OFF in availableModes ->
                    CaptureRequest.NOISE_REDUCTION_MODE_OFF
                else -> availableModes.first()
            }
        }
    }

    /**
     * Prefers [CaptureRequest.EDGE_MODE_OFF] for video across both 4K and 1080p (and all frame
     * rates) so the Camera2 ISP does not bake oversharpened ringing halos into the YUV frames.
     * Any sharpening is handled cleanly by the natural GPU sharpness path, which also scales down
     * smoothly to 0.0 at 5.0x zoom.
     */
    fun chooseBestVideoEdgeMode(
        availableModes: IntArray?,
        targetFps: Int = 30,
        isHighRes: Boolean = false
    ): Int? {
        if (availableModes == null || availableModes.isEmpty()) return null
        return when {
            CaptureRequest.EDGE_MODE_OFF in availableModes -> CaptureRequest.EDGE_MODE_OFF
            CaptureRequest.EDGE_MODE_FAST in availableModes -> CaptureRequest.EDGE_MODE_FAST
            CaptureRequest.EDGE_MODE_HIGH_QUALITY in availableModes -> CaptureRequest.EDGE_MODE_HIGH_QUALITY
            else -> availableModes.first()
        }
    }

    /** Locks consistent ISP color correction across 1080p and 4K stream modes. */
    fun chooseBestVideoColorCorrectionMode(availableModes: IntArray?, targetFps: Int = 30): Int? {
        if (availableModes == null || availableModes.isEmpty()) return null
        val preferHq = targetFps <= 30
        return if (preferHq) {
            when {
                CaptureRequest.COLOR_CORRECTION_MODE_HIGH_QUALITY in availableModes ->
                    CaptureRequest.COLOR_CORRECTION_MODE_HIGH_QUALITY
                CaptureRequest.COLOR_CORRECTION_MODE_FAST in availableModes ->
                    CaptureRequest.COLOR_CORRECTION_MODE_FAST
                else -> null
            }
        } else {
            when {
                CaptureRequest.COLOR_CORRECTION_MODE_FAST in availableModes ->
                    CaptureRequest.COLOR_CORRECTION_MODE_FAST
                CaptureRequest.COLOR_CORRECTION_MODE_HIGH_QUALITY in availableModes ->
                    CaptureRequest.COLOR_CORRECTION_MODE_HIGH_QUALITY
                else -> null
            }
        }
    }

    /** Locks consistent ISP tonemap curve across 1080p and 4K stream modes. */
    fun chooseBestVideoTonemapMode(availableModes: IntArray?, targetFps: Int = 30): Int? {
        if (availableModes == null || availableModes.isEmpty()) return null
        val preferHq = targetFps <= 30
        return if (preferHq) {
            when {
                CaptureRequest.TONEMAP_MODE_HIGH_QUALITY in availableModes ->
                    CaptureRequest.TONEMAP_MODE_HIGH_QUALITY
                CaptureRequest.TONEMAP_MODE_FAST in availableModes ->
                    CaptureRequest.TONEMAP_MODE_FAST
                else -> null
            }
        } else {
            when {
                CaptureRequest.TONEMAP_MODE_FAST in availableModes ->
                    CaptureRequest.TONEMAP_MODE_FAST
                CaptureRequest.TONEMAP_MODE_HIGH_QUALITY in availableModes ->
                    CaptureRequest.TONEMAP_MODE_HIGH_QUALITY
                else -> null
            }
        }
    }

    /** Locks consistent lens shading correction across 1080p and 4K stream modes. */
    fun chooseBestVideoShadingMode(availableModes: IntArray?, targetFps: Int = 30): Int? {
        if (availableModes == null || availableModes.isEmpty()) return null
        val preferHq = targetFps <= 30
        return if (preferHq) {
            when {
                CaptureRequest.SHADING_MODE_HIGH_QUALITY in availableModes ->
                    CaptureRequest.SHADING_MODE_HIGH_QUALITY
                CaptureRequest.SHADING_MODE_FAST in availableModes ->
                    CaptureRequest.SHADING_MODE_FAST
                else -> null
            }
        } else {
            when {
                CaptureRequest.SHADING_MODE_FAST in availableModes ->
                    CaptureRequest.SHADING_MODE_FAST
                CaptureRequest.SHADING_MODE_HIGH_QUALITY in availableModes ->
                    CaptureRequest.SHADING_MODE_HIGH_QUALITY
                else -> null
            }
        }
    }
}

class Camera2SpecialCapture(private val context: Context) {

    private val hiResTag = "[HI_RES]"
    private val lensTag = "[LENS]"
    private val yuvTag = "[YUV_PIPELINE]"
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private val characteristicsCache = java.util.concurrent.ConcurrentHashMap<String, CameraCharacteristics>()

    private fun getCharacteristicsForLens(lens: DetectedLensInfo): CameraCharacteristics? {
        val primaryId = lens.physicalId ?: lens.cameraId
        characteristicsCache[primaryId]?.let { return it }
        val resolved = runCatching { cameraManager.getCameraCharacteristics(primaryId) }.getOrNull()
            ?: if (lens.physicalId != null) {
                characteristicsCache[lens.cameraId]?.let { return it }
                runCatching { cameraManager.getCameraCharacteristics(lens.cameraId) }.getOrNull()
            } else null
        if (resolved != null) {
            characteristicsCache[primaryId] = resolved
        }
        return resolved
    }

    /**
     * Create a Camera2 request scoped to the selected physical camera when streaming from
     * a physical output of a logical multi-camera.
     */
    private fun createCaptureRequestForLens(
        device: CameraDevice,
        lens: DetectedLensInfo,
        template: Int
    ): CaptureRequest.Builder {
        val physicalId = lens.physicalId
        return if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            physicalId != null &&
            device.id == lens.cameraId
        ) {
            device.createCaptureRequest(template, setOf(physicalId))
        } else {
            device.createCaptureRequest(template)
        }
    }

    private fun isLogicalPhysicalRequest(device: CameraDevice, lens: DetectedLensInfo): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            lens.physicalId != null && device.id == lens.cameraId

    private fun getDeviceCharacteristics(cameraId: String): CameraCharacteristics? {
        characteristicsCache[cameraId]?.let { return it }
        return runCatching { cameraManager.getCameraCharacteristics(cameraId) }
            .getOrNull()
            ?.also { characteristicsCache[cameraId] = it }
    }

    private fun hasPhysicalRequestKey(device: CameraDevice, keyName: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
        return getDeviceCharacteristics(device.id)
            ?.availablePhysicalCameraRequestKeys
            ?.any { it.name == keyName } == true
    }

    /**
     * Mirrors Camera Pro's EIS+ request policy and additionally targets the selected physical
     * sensor on logical-camera sessions. The active physical result is checked after submission
     * because some HALs silently retain OIS even after accepting the OFF request.
     */
    private fun applyStabilizationToRequest(
        builder: CaptureRequest.Builder,
        device: CameraDevice,
        lens: DetectedLensInfo,
        isVideoMode: Boolean,
        stabilizationEnabled: Boolean,
        eisPlusActive: Boolean
    ): StabilizationRequestDecision {
        val effectiveEisPlus = isVideoMode && stabilizationEnabled && eisPlusActive
        val decision = VideoStabilizationCoordinator.resolve(
            isVideoMode = isVideoMode,
            userStabilizationEnabled = stabilizationEnabled || effectiveEisPlus,
            gyroEisActive = effectiveEisPlus,
            supportsHalEis = lens.supportsVideoStabilization,
            supportsOis = lens.supportsOis
        )
        builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, decision.halVideoStabMode)

        val deviceChars = getDeviceCharacteristics(device.id)
        val oisKeyName = CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE.name
        val logicalOisKeyAvailable = deviceChars?.availableCaptureRequestKeys
            ?.any { it.name == oisKeyName } == true
        val physicalOisKeyAvailable = isLogicalPhysicalRequest(device, lens) &&
            hasPhysicalRequestKey(device, oisKeyName)
        val oisMode = decision.oisMode
        if (oisMode != null && logicalOisKeyAvailable) {
            builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, oisMode)
        }
        if (oisMode != null && physicalOisKeyAvailable) {
            runCatching {
                builder.setPhysicalCameraKey(
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                    oisMode,
                    requireNotNull(lens.physicalId)
                )
            }.onFailure {
                lastOisRejectionDetail = "Physical sensor rejected OIS OFF request: ${it.localizedMessage ?: it.javaClass.simpleName}"
                Log.e(yuvTag, "Physical sensor rejected OIS OFF request", it)
            }
        }
        if (oisMode != null && !logicalOisKeyAvailable && !physicalOisKeyAvailable) {
            lastOisRejectionDetail = "No request key available to force OIS OFF for ${lens.identityKey}"
            Log.e(yuvTag, "No request key available to force OIS OFF for the active sensor")
        }

        // Camera Pro also requests OIS position samples during EIS+ so the HAL's actual
        // optical state can be observed rather than assuming the OFF request was honored.
        if (effectiveEisPlus) {
            val sensorChars = getCharacteristicsForLens(lens)
            val sensorSupportsSamples = sensorChars != null &&
                sensorChars.availableCaptureRequestKeys.any {
                    it.name == CaptureRequest.STATISTICS_OIS_DATA_MODE.name
                } &&
                sensorChars.availableCaptureResultKeys.any {
                    it.name == CaptureResult.STATISTICS_OIS_SAMPLES.name
                } &&
                (sensorChars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_OIS_DATA_MODES)
                    ?: intArrayOf()).contains(CaptureRequest.STATISTICS_OIS_DATA_MODE_ON)
            val sampleKeyName = CaptureRequest.STATISTICS_OIS_DATA_MODE.name
            val logicalSampleKeyAvailable = deviceChars?.availableCaptureRequestKeys
                ?.any { it.name == sampleKeyName } == true
            val physicalSampleKeyAvailable = isLogicalPhysicalRequest(device, lens) &&
                hasPhysicalRequestKey(device, sampleKeyName)
            if (sensorSupportsSamples && logicalSampleKeyAvailable) {
                builder.set(
                    CaptureRequest.STATISTICS_OIS_DATA_MODE,
                    CaptureRequest.STATISTICS_OIS_DATA_MODE_ON
                )
            }
            if (sensorSupportsSamples && physicalSampleKeyAvailable) {
                runCatching {
                    builder.setPhysicalCameraKey(
                        CaptureRequest.STATISTICS_OIS_DATA_MODE,
                        CaptureRequest.STATISTICS_OIS_DATA_MODE_ON,
                        requireNotNull(lens.physicalId)
                    )
                }.onFailure {
                    Log.w(yuvTag, "Physical OIS telemetry request was rejected", it)
                }
            }
            if (sensorSupportsSamples && !logicalSampleKeyAvailable && !physicalSampleKeyAvailable) {
                Log.w(yuvTag, "OIS samples are supported by sensor but not requestable on this Camera2 route")
            }
        }
        return decision
    }

    /**
     * Applies consistent video recording AE target FPS range, capture intent, antibanding,
     * and natural hardware ISP NR/edge modes for 4K/1080p Camera2 video sessions.
     */
    private fun applyVideoRecordRequestOptions(
        builder: CaptureRequest.Builder,
        lens: DetectedLensInfo,
        targetFps: Int,
        isHighRes: Boolean = false,
        logMismatch: Boolean
    ) {
        val chars = getCharacteristicsForLens(lens)
        val aeRanges = chars?.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        val chosenRange = AeFpsRangeSelector.selectAndroidRange(aeRanges, targetFps)
            ?: Range(targetFps, targetFps)
        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, chosenRange)
        builder.set(
            CaptureRequest.CONTROL_CAPTURE_INTENT,
            CaptureRequest.CONTROL_CAPTURE_INTENT_VIDEO_RECORD
        )
        builder.set(
            CaptureRequest.CONTROL_AE_ANTIBANDING_MODE,
            CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO
        )
        val nrMode = AeFpsRangeSelector.chooseBestVideoNoiseReductionMode(
            chars?.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES),
            targetFps = targetFps,
            isHighRes = isHighRes
        )
        nrMode?.let { builder.set(CaptureRequest.NOISE_REDUCTION_MODE, it) }
        val edgeMode = AeFpsRangeSelector.chooseBestVideoEdgeMode(
            chars?.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES),
            targetFps = targetFps,
            isHighRes = isHighRes
        )
        edgeMode?.let { builder.set(CaptureRequest.EDGE_MODE, it) }
        val hwLevel = chars?.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
        val supportsManualCc = hwLevel == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL ||
            hwLevel == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3
        val ccMode = AeFpsRangeSelector.chooseBestVideoColorCorrectionMode(
            if (supportsManualCc) {
                intArrayOf(
                    CaptureRequest.COLOR_CORRECTION_MODE_HIGH_QUALITY,
                    CaptureRequest.COLOR_CORRECTION_MODE_FAST
                )
            } else {
                intArrayOf(CaptureRequest.COLOR_CORRECTION_MODE_FAST)
            },
            targetFps = targetFps
        )
        ccMode?.let { builder.set(CaptureRequest.COLOR_CORRECTION_MODE, it) }
        val tonemapMode = Camera2HdrDynamicRangeHelper.chooseDynamicRangeTonemapMode(
            availableModes = chars?.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES),
            targetFps = targetFps,
            hdrEnabled = nativeYuvHdrEnabled
        )
        tonemapMode?.let { builder.set(CaptureRequest.TONEMAP_MODE, it) }
        val shadingMode = AeFpsRangeSelector.chooseBestVideoShadingMode(
            chars?.get(CameraCharacteristics.SHADING_AVAILABLE_MODES),
            targetFps = targetFps
        )
        shadingMode?.let { builder.set(CaptureRequest.SHADING_MODE, it) }
        if (logMismatch) {
            val sceneModes = chars?.get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES)
            val safeSceneHdr = nativeYuvHdrEnabled && Camera2HdrDynamicRangeHelper.canSafelyUseSceneModeHdr(
                availableSceneModes = sceneModes,
                useSceneModeHdrConstant = CaptureRequest.CONTROL_SCENE_MODE_HDR,
                eisPlusOrStabilizationActive = nativeYuvVideoStabilizationEnabled || nativeYuvEisPlusActive,
                multiRegionAeActive = lastAutoAeRegions != null || lastNativeAeRegion != null
            )
            val hasHlg10 = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                chars?.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)
                    ?.supportedProfiles
                    ?.contains(android.hardware.camera2.params.DynamicRangeProfiles.HLG10) == true
            } else false
            Log.i(
                yuvTag,
                "[HDR_DR] lens=${lens.identityKey} hdrPref=$nativeYuvHdrEnabled " +
                    "hlg10Supported=${Camera2HdrDynamicRangeHelper.supportsHardwareHlg10(hasHlg10, Build.VERSION.SDK_INT)} " +
                    "sceneHdrSafe=$safeSceneHdr tonemapMode=$tonemapMode"
            )
        }

        if (logMismatch) {
            val isExactFixed = chosenRange.lower == targetFps && chosenRange.upper == targetFps
            val supportedText = aeRanges?.joinToString(",") { "[${it.lower},${it.upper}]" } ?: "none"
            if (!isExactFixed) {
                Log.w(
                    yuvTag,
                    "[YUV_FPS] lens=${lens.identityKey} highRes=$isHighRes exact [$targetFps,$targetFps] unsupported; " +
                        "selected=$chosenRange supported=$supportedText nrMode=$nrMode edgeMode=$edgeMode " +
                        "ccMode=$ccMode tonemapMode=$tonemapMode shadingMode=$shadingMode"
                )
            } else {
                Log.i(
                    yuvTag,
                    "[YUV_FPS] lens=${lens.identityKey} highRes=$isHighRes locked AE range=$chosenRange " +
                        "nrMode=$nrMode edgeMode=$edgeMode ccMode=$ccMode tonemapMode=$tonemapMode shadingMode=$shadingMode"
                )
            }
        }
    }

    // Active native Camera2 physical session (shared by preview + YUV video + still JPEG)
    private val sessionLock = Any()
    @Volatile private var activeYuvPipeline: CustomVideoPipeline? = null
    @Volatile private var activeYuvFrameConsumer: ((Image, Int) -> Unit)? = null
    @Volatile private var activeYuvRotHint: Int = 0
    @Volatile private var activeJpegCallback: ((Result<Uri>) -> Unit)? = null
    private var yuvThread: HandlerThread? = null
    private var yuvHandler: Handler? = null
    private var yuvImageThread: HandlerThread? = null
    private var yuvImageHandler: Handler? = null
    private var yuvStandbyImageThread: HandlerThread? = null
    private var yuvStandbyImageHandler: Handler? = null
    @Volatile private var yuvImageThreadTid: Int = -1
    @Volatile private var yuvStandbyImageThreadTid: Int = -1
    @Volatile private var yuvStandbyThreadTid: Int = -1
    @Volatile private var yuvPrimaryMaxAeRegions: Int = 0
    @Volatile private var yuvStandbyMaxAeRegions: Int = 0
    @Volatile private var yuvPrimaryVideoLensKey: String = ""
    @Volatile private var yuvStandbyVideoLensKey: String = ""
    @Volatile private var yuvPrimaryHwMaxZoom: Float = 10.0f
    @Volatile private var yuvStandbyHwMaxZoom: Float = 10.0f
    private var yuvDevice: CameraDevice? = null
    private var yuvActiveDevice: CameraDevice? = null
    private var yuvOpenCameraId: String? = null
    private var yuvDeviceClosedSignal: CompletableDeferred<Unit>? = null
    @Volatile var lastNativeOpenErrorCode: Int = 0
        private set
    private var yuvSession: CameraCaptureSession? = null
    private var yuvPrimarySession: CameraCaptureSession? = null
    private var yuvStandbyDevice: CameraDevice? = null
    private var yuvStandbySession: CameraCaptureSession? = null
    private var yuvStandbyThread: HandlerThread? = null
    private var yuvStandbyHandler: Handler? = null
    private var yuvStandbyUsesSeparateDevice: Boolean = false
    private var yuvReader: ImageReader? = null
    private var yuvStandbyReader: ImageReader? = null
    private var yuvJpegReader: ImageReader? = null
    private var yuvStandbyJpegReader: ImageReader? = null
    private var yuvPreviewSurface: Surface? = null
    private var yuvStandbyPreviewSurface: Surface? = null
    private var yuvTargetFps: Int = 30
    private var yuvLens: DetectedLensInfo? = null
    private var yuvStandbyLens: DetectedLensInfo? = null
    @Volatile private var activeYuvInputIdentity: String? = null
    private var yuvPrimaryRotHint: Int = 0
    private var yuvStandbyRotHint: Int = 0
    private var yuvStandbyFirstFrameReceived: Boolean = false
    private var lastNativeAfRegion: android.hardware.camera2.params.MeteringRectangle? = null
    private var lastNativeAeRegion: android.hardware.camera2.params.MeteringRectangle? = null
    private var lastAutoAeRegions: Array<android.hardware.camera2.params.MeteringRectangle>? = null
    @Volatile private var nativeYuvHdrEnabled: Boolean = true
    private var lastNativeDisplayRotationDegrees: Int = 0
    private var yuvFirstFrameNotified: Boolean = false
    // Preserve the exact session request topology when applying live zoom/EV/torch updates.
    // A session-only YUV output in Photo preview must not silently become a repeating target.
    private var nativeYuvIncludeYuvInRepeatingRequest: Boolean = true
    private var nativeYuvUseRecordTemplate: Boolean = true
    private var nativeYuvVideoStabilizationEnabled: Boolean = false
    private var nativeYuvEisPlusActive: Boolean = false
    private var lastLoggedStabKey: String = ""
    private var lastNativeEvIndex: Int = 0
    private var lastNativeTorchOn: Boolean = false
    private var lastNativeAwbLock: Boolean = false
    private var lastNativeZoomRatio: Float = 1.0f
    // Exact per-sensor last-applied state so switching between Main and Ultra-Wide NEVER sends
    // stale pre-switch zoom ratios or redundant setRepeatingRequest calls.
    @Volatile private var lastPrimaryAppliedZoomRatio: Float = 1.0f
    @Volatile private var lastStandbyAppliedZoomRatio: Float = 1.0f
    // Actual zoom ratios reported back by Camera2 CaptureResult for the latest delivered frame.
    // 0f means hardware did not report a zoom ratio for this session yet.
    @Volatile private var lastPrimaryRenderedZoomRatio: Float = 0f
    @Volatile private var lastStandbyRenderedZoomRatio: Float = 0f
    @Volatile private var lastPrimaryAppliedEvIndex: Int = 0
    @Volatile private var lastStandbyAppliedEvIndex: Int = 0
    @Volatile private var lastPrimaryAppliedTorch: Boolean = false
    @Volatile private var lastStandbyAppliedTorch: Boolean = false
    @Volatile private var lastPrimaryAppliedStabEnabled: Boolean = false
    @Volatile private var lastStandbyAppliedStabEnabled: Boolean = false
    @Volatile private var lastPrimaryAppliedEisPlusActive: Boolean = false
    @Volatile private var lastStandbyAppliedEisPlusActive: Boolean = false
    @Volatile private var inactiveSyncScheduled: Boolean = false
    @Volatile private var pendingInactiveTargetGlobalZoom: Float? = null
    @Volatile private var primaryRepeatingCallback: CameraCaptureSession.CaptureCallback? = null
    @Volatile private var standbyRepeatingCallback: CameraCaptureSession.CaptureCallback? = null
    @Volatile private var lastCapturedExposureTimeNs: Long = 0L
    @Volatile private var lastCapturedRollingShutterSkewNs: Long = 0L
    // Isolated per-lens zero-alloc ring buffers matching CaptureResult timing by SENSOR_TIMESTAMP.
    // Prevents standby 30fps bursts from evicting or overwriting the primary lens's rolling-shutter skew.
    private val primaryTimingRing = PerLensTimingRing(16)
    private val standbyTimingRing = PerLensTimingRing(16)
    private data class InstantVideoHandoffCaptureTag(val generation: Long)

    private data class PendingInstantVideoHandoffGate(
        val generation: Long,
        val lensIdentityKey: String,
        val timingRing: PerLensTimingRing,
        val frameGate: InstantLensFrameHandoffGate,
        val onFirstMatchingFrame: () -> Unit
    )
    private val instantVideoHandoffGateLock = Any()
    private var instantVideoHandoffGateGeneration = 0L
    @Volatile private var pendingInstantVideoHandoffGate: PendingInstantVideoHandoffGate? = null
    private val overlappedSwitchCoordinator = OverlappedLensSwitchCoordinator()
    private val overlappedSwitchGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var candidateAbortAction: (() -> Unit)? = null
    @Volatile private var timingMatchCount: Long = 0L
    @Volatile private var timingFallbackCount: Long = 0L
    @Volatile private var lastOisRejectionDetail: String? = null
    @Volatile private var activeRepeatingCaptureCallback: CameraCaptureSession.CaptureCallback? = null
    @Volatile private var standbyMetadataFrameCounter: Long = 0L
    @Volatile var onOisTelemetryUpdated: ((OisRuntimeTelemetry) -> Unit)? = null
    @Volatile var lastOisTelemetry: OisRuntimeTelemetry = OisRuntimeTelemetry()
        private set

    private fun effectiveZoomEquivalent(lens: DetectedLensInfo, useVideoAspect: Boolean): Float {
        val raw = if (useVideoAspect) lens.videoZoomEquivalent else lens.zoomEquivalent
        return raw.takeIf { it.isFinite() && it > 0.05f } ?: lens.zoomEquivalent.coerceAtLeast(0.1f)
    }

    private fun computeMaxLocalZoomForLens(
        lens: DetectedLensInfo,
        hwMaxZoom: Float,
        useVideoAspect: Boolean,
        mainEquivalent: Float = 1.0f
    ): Float {
        val safeHwMax = hwMaxZoom.takeIf { it.isFinite() && it >= 1.0f } ?: 1.0f
        return if (lens.lensType == LensType.ULTRA_WIDE &&
            lens.switchMethod != LensSwitchMethod.LOGICAL_ZOOM_RATIO
        ) {
            ultraWideMaxLocalZoom(
                ultraWideEquivalent = effectiveZoomEquivalent(lens, useVideoAspect),
                hardwareMaxZoom = safeHwMax,
                mainEquivalent = mainEquivalent
            )
        } else {
            safeHwMax
        }
    }

    private fun findMainLensEquivalentLocked(useVideoAspect: Boolean): Float {
        val p = yuvLens
        val s = yuvStandbyLens
        val main = when {
            p?.lensType == LensType.WIDE_MAIN -> p
            s?.lensType == LensType.WIDE_MAIN -> s
            else -> null
        }
        return if (main != null) effectiveZoomEquivalent(main, useVideoAspect) else 1.0f
    }

    /** Returns the last zoom ratio actually applied to [lens]'s Camera2 session. */
    fun lastAppliedZoomForLens(lens: DetectedLensInfo): Float = synchronized(sessionLock) {
        when (lens.identityKey) {
            yuvStandbyLens?.identityKey -> lastStandbyAppliedZoomRatio
            else -> lastPrimaryAppliedZoomRatio
        }
    }

    /**
     * Returns the latest system-equivalent zoom ratio actually delivered by Camera2
     * [CaptureResult] for the currently active lens, or `0f` if unreported.
     */
    fun renderedGlobalZoomForActiveLens(useVideoAspect: Boolean): Float = synchronized(sessionLock) {
        val isStandby = yuvStandbyLens != null && activeYuvInputIdentity == yuvStandbyLens?.identityKey
        val activeLens = if (isStandby) yuvStandbyLens else yuvLens
        val renderedLocal = if (isStandby) lastStandbyRenderedZoomRatio else lastPrimaryRenderedZoomRatio
        if (activeLens == null || !renderedLocal.isFinite() || renderedLocal <= 0f) return@synchronized 0f
        if (activeLens.switchMethod == LensSwitchMethod.LOGICAL_ZOOM_RATIO) {
            renderedLocal
        } else {
            renderedLocal * effectiveZoomEquivalent(activeLens, useVideoAspect)
        }
    }

    /** True if [lens] is already streaming near [expectedLocalZoom] (within log tolerance). */
    fun isLensZoomMatchedForHandoff(
        lens: DetectedLensInfo,
        expectedLocalZoom: Float,
        evIndex: Int? = null,
        torchOn: Boolean? = null,
        toleranceLog: Float = 0.015f
    ): Boolean = synchronized(sessionLock) {
        val safeExpected = expectedLocalZoom.takeIf { it.isFinite() && it > 0f } ?: return false
        val isStandby = yuvStandbyLens?.identityKey == lens.identityKey
        val appliedZoom = if (isStandby) lastStandbyAppliedZoomRatio else lastPrimaryAppliedZoomRatio
        val appliedEv = if (isStandby) lastStandbyAppliedEvIndex else lastPrimaryAppliedEvIndex
        val appliedTorch = if (isStandby) lastStandbyAppliedTorch else lastPrimaryAppliedTorch
        if (!appliedZoom.isFinite() || appliedZoom <= 0f) return false
        val zoomOk = abs(ln(appliedZoom.toDouble() / safeExpected.toDouble())) <= toleranceLog.toDouble()
        val evOk = evIndex == null || appliedEv == evIndex
        val torchOk = torchOn == null || appliedTorch == torchOn
        zoomOk && evOk && torchOk
    }

    /**
     * Checks whether the latest actual [CaptureResult]-delivered frame for [lens] is already
     * framed near [expectedLocalZoom]. Returns `true` when hardware does not report rendered zoom
     * (so callers fall back to applied-zoom tracking without stalling).
     */
    fun isLensRenderedZoomMatchedForHandoff(
        lens: DetectedLensInfo,
        expectedLocalZoom: Float,
        toleranceLog: Float = 0.025f
    ): Boolean = synchronized(sessionLock) {
        val safeExpected = expectedLocalZoom.takeIf { it.isFinite() && it > 0f } ?: return@synchronized true
        val isStandby = yuvStandbyLens?.identityKey == lens.identityKey
        val renderedZoom = if (isStandby) lastStandbyRenderedZoomRatio else lastPrimaryRenderedZoomRatio
        if (!renderedZoom.isFinite() || renderedZoom <= 0f) return@synchronized true
        abs(ln(renderedZoom.toDouble() / safeExpected.toDouble())) <= toleranceLog.toDouble()
    }

    /**
     * Arms a per-frame guard before an instant Video lens input is selected. The baseline
     * timestamp prevents already-buffered standby frames from being mistaken for post-switch data.
     */
    fun armInstantVideoHandoffFrameGate(
        lens: DetectedLensInfo,
        expectedLocalZoom: Float,
        onFirstMatchingFrame: () -> Unit
    ): Long {
        if (!expectedLocalZoom.isFinite() || expectedLocalZoom < 1.0f) return 0L
        val target = synchronized(sessionLock) {
            when (lens.identityKey) {
                yuvLens?.identityKey -> primaryTimingRing
                yuvStandbyLens?.identityKey -> standbyTimingRing
                else -> null
            }
        } ?: return 0L
        val generation = synchronized(instantVideoHandoffGateLock) {
            instantVideoHandoffGateGeneration += 1L
            val token = instantVideoHandoffGateGeneration
            val frameGate = InstantLensFrameHandoffGate(
                targetLensKey = lens.identityKey,
                expectedZoomRatio = expectedLocalZoom,
                baselineSensorTimestampNs = target.lastSensorTimestampNs,
                expectedCaptureRequestGeneration = token
            )
            pendingInstantVideoHandoffGate = PendingInstantVideoHandoffGate(
                generation = token,
                lensIdentityKey = lens.identityKey,
                timingRing = target,
                frameGate = frameGate,
                onFirstMatchingFrame = onFirstMatchingFrame
            )
            token
        }
        Log.i(
            "[LENS_HANDOFF]",
            "ARMED gen=$generation lens=${lens.identityKey} expectedZoom=${"%.3f".format(Locale.US, expectedLocalZoom)}x " +
                "baselineTs=${target.lastSensorTimestampNs}"
        )
        return generation
    }

    fun commitInstantVideoHandoffFrameGate(generation: Long): Boolean =
        synchronized(instantVideoHandoffGateLock) {
            val pending = pendingInstantVideoHandoffGate ?: return@synchronized false
            if (pending.generation != generation) return@synchronized false
            pending.frameGate.markCommitted()
            true
        }

    fun cancelInstantVideoHandoffFrameGate(generation: Long, reason: String): Boolean {
        val cancelled = synchronized(instantVideoHandoffGateLock) {
            val pending = pendingInstantVideoHandoffGate ?: return@synchronized false
            if (pending.generation != generation) return@synchronized false
            pendingInstantVideoHandoffGate = null
            true
        }
        if (cancelled) {
            Log.w("[LENS_HANDOFF]", "CANCELLED gen=$generation reason=$reason")
        }
        return cancelled
    }

    fun isInstantVideoHandoffFrameGatePending(generation: Long): Boolean =
        synchronized(instantVideoHandoffGateLock) {
            pendingInstantVideoHandoffGate?.generation == generation
        }

    private fun shouldSubmitInstantVideoHandoffFrame(
        lensIdentityKey: String,
        imageTimestampNs: Long,
        isStandby: Boolean
    ): Boolean {
        val pending = pendingInstantVideoHandoffGate ?: return true
        if (pending.lensIdentityKey != lensIdentityKey) return true
        val ring = pending.timingRing
        val appliedZoom = if (isStandby) lastStandbyAppliedZoomRatio else lastPrimaryAppliedZoomRatio
        val exactRenderedZoom = ring.lookupRenderedZoomRatioExact(imageTimestampNs)
        val captureRequestGeneration = ring.lookupCaptureRequestGenerationExact(imageTimestampNs)
        val accepted = pending.frameGate.shouldAcceptFrame(
            lensKey = lensIdentityKey,
            imageTimestampNs = imageTimestampNs,
            exactRenderedZoomRatio = exactRenderedZoom,
            hasCaptureResultForTimestamp = ring.hasCaptureResultForTimestamp(imageTimestampNs),
            captureRequestGeneration = captureRequestGeneration,
            zoomMetadataAvailable = ring.renderedZoomSampleCount > 0L,
            appliedZoomRatio = appliedZoom
        )
        if (!accepted) return false

        val cleared = synchronized(instantVideoHandoffGateLock) {
            if (pendingInstantVideoHandoffGate === pending &&
                pending.frameGate.isCompleted()
            ) {
                pendingInstantVideoHandoffGate = null
                true
            } else false
        }
        if (cleared) {
            Log.i(
                "[LENS_HANDOFF]",
                "FRAME_READY gen=${pending.generation} lens=$lensIdentityKey ts=$imageTimestampNs " +
                    "renderedZoom=${"%.3f".format(Locale.US, exactRenderedZoom)}x appliedZoom=${"%.3f".format(Locale.US, appliedZoom)}x " +
                    "requestGen=$captureRequestGeneration"
            )
            runCatching { pending.onFirstMatchingFrame() }
        }
        return true
    }

    /**
     * Coalesced, non-blocking pre-synchronization of the INACTIVE concurrent rear camera sensor
     * (works symmetrically for BOTH `Main -> UW` and `UW -> Main`).
     *
     * Runs strictly on the inactive camera's own dedicated [Handler] thread so the UI thread
     * and active 4K recording pipeline experience ZERO stalls. Ensures the incoming sensor's
     * Camera2 buffers are already cropped to the exact matching 1x FOV, EV, and torch BEFORE
     * the frame-based physical handoff swaps `activeYuvInputIdentity`.
     */
    fun syncInactiveLensForHandoff(
        targetGlobalZoom: Float,
        mainEquivalent: Float = 1.0f
    ) {
        if (!targetGlobalZoom.isFinite() || targetGlobalZoom <= 0f) return
        val device: CameraDevice
        val session: CameraCaptureSession
        val handler: Handler
        val lens: DetectedLensInfo
        val isStandbyTarget: Boolean
        val previewSurface: Surface?
        val yuvSurface: Surface?
        val useRecordTemplate: Boolean
        val fps: Int
        val evIdx: Int
        val torchOn: Boolean
        val awbLock: Boolean
        val stabEnabled: Boolean
        val eisPlusActive: Boolean
        val autoAeRegions: Array<android.hardware.camera2.params.MeteringRectangle>?
        val matchedZoom: Float
        val isHighRes: Boolean
        synchronized(sessionLock) {
            if (!yuvStandbyUsesSeparateDevice) return
            val primary = yuvLens ?: return
            val standby = yuvStandbyLens ?: return
            val activeIsStandby = activeYuvInputIdentity == standby.identityKey
            isStandbyTarget = !activeIsStandby
            if (isStandbyTarget) {
                device = yuvStandbyDevice ?: return
                session = yuvStandbySession ?: return
                handler = yuvStandbyHandler ?: return
                lens = standby
                previewSurface = yuvStandbyPreviewSurface?.takeIf { it.isValid }
                yuvSurface = if (nativeYuvIncludeYuvInRepeatingRequest) {
                    yuvStandbyReader?.surface?.takeIf { it.isValid }
                } else null
                isHighRes = yuvStandbyReader?.let { it.width >= 3200 || it.height >= 1800 } == true
            } else {
                device = yuvDevice ?: return
                session = yuvPrimarySession ?: return
                handler = yuvHandler ?: return
                lens = primary
                previewSurface = yuvPreviewSurface?.takeIf { it.isValid }
                yuvSurface = if (nativeYuvIncludeYuvInRepeatingRequest) {
                    yuvReader?.surface?.takeIf { it.isValid }
                } else null
                isHighRes = yuvReader?.let { it.width >= 3200 || it.height >= 1800 } == true
            }
            if (previewSurface == null && yuvSurface == null) return
            useRecordTemplate = nativeYuvUseRecordTemplate
            fps = yuvTargetFps
            evIdx = lastNativeEvIndex
            torchOn = lastNativeTorchOn
            awbLock = lastNativeAwbLock
            stabEnabled = nativeYuvVideoStabilizationEnabled
            eisPlusActive = nativeYuvEisPlusActive
            autoAeRegions = lastAutoAeRegions
            val chars = getCharacteristicsForLens(lens)
            val hwMax = chars?.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)
                ?.coerceAtLeast(1.0f) ?: 10.0f
            val lensEq = effectiveZoomEquivalent(lens, useRecordTemplate)
            val effMainEq = mainEquivalent.takeIf { it.isFinite() && it > 0f }
                ?: findMainLensEquivalentLocked(useRecordTemplate)
            val maxLocal = computeMaxLocalZoomForLens(lens, hwMax, useRecordTemplate, effMainEq)
            matchedZoom = lensHandoffStartZoom(
                currentEquivalentZoom = targetGlobalZoom.coerceAtLeast(0.4f),
                targetLensEquivalent = lensEq,
                minLocalZoom = 1.0f,
                maxLocalZoom = maxLocal
            )
            val prevZoom = if (isStandbyTarget) lastStandbyAppliedZoomRatio else lastPrimaryAppliedZoomRatio
            val prevEv = if (isStandbyTarget) lastStandbyAppliedEvIndex else lastPrimaryAppliedEvIndex
            val prevTorch = if (isStandbyTarget) lastStandbyAppliedTorch else lastPrimaryAppliedTorch
            val prevStab = if (isStandbyTarget) lastStandbyAppliedStabEnabled else lastPrimaryAppliedStabEnabled
            val prevEisPlus = if (isStandbyTarget) lastStandbyAppliedEisPlusActive else lastPrimaryAppliedEisPlusActive
            val alreadyMatched = prevZoom > 0f &&
                abs(ln(prevZoom.toDouble() / matchedZoom.toDouble())) <= 0.004 &&
                prevEv == evIdx &&
                prevTorch == torchOn &&
                prevStab == stabEnabled &&
                prevEisPlus == eisPlusActive
            if (alreadyMatched) return
            pendingInactiveTargetGlobalZoom = targetGlobalZoom
            if (inactiveSyncScheduled) return
            inactiveSyncScheduled = true
        }

        val posted = handler.post {
            val submittedZoom: Float
            val latestTargetGlobalZoom: Float
            synchronized(sessionLock) {
                inactiveSyncScheduled = false
                latestTargetGlobalZoom = pendingInactiveTargetGlobalZoom ?: targetGlobalZoom
                pendingInactiveTargetGlobalZoom = null
                val chars = getCharacteristicsForLens(lens)
                val hwMax = chars?.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)
                    ?.coerceAtLeast(1.0f) ?: 10.0f
                val lensEq = effectiveZoomEquivalent(lens, useRecordTemplate)
                val effMainEq = mainEquivalent.takeIf { it.isFinite() && it > 0f }
                    ?: findMainLensEquivalentLocked(useRecordTemplate)
                val maxLocal = computeMaxLocalZoomForLens(lens, hwMax, useRecordTemplate, effMainEq)
                submittedZoom = lensHandoffStartZoom(
                    currentEquivalentZoom = latestTargetGlobalZoom.coerceAtLeast(0.4f),
                    targetLensEquivalent = lensEq,
                    minLocalZoom = 1.0f,
                    maxLocalZoom = maxLocal
                )
            }
            runCatching {
                val req = createCaptureRequestForLens(
                    device,
                    lens,
                    if (useRecordTemplate) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW
                ).apply {
                    previewSurface?.takeIf { it.isValid }?.let { addTarget(it) }
                    yuvSurface?.takeIf { it.isValid }?.let { addTarget(it) }
                    set(
                        CaptureRequest.CONTROL_AF_MODE,
                        if (useRecordTemplate) CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                        else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                    )
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evIdx)
                    if (autoAeRegions != null && autoAeRegions.isNotEmpty()) {
                        val maxAe = getCharacteristicsForLens(lens)
                            ?.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
                        if (maxAe > 0) {
                            set(CaptureRequest.CONTROL_AE_REGIONS, autoAeRegions.take(maxAe).toTypedArray())
                        }
                    }
                    if (useRecordTemplate) {
                        applyVideoRecordRequestOptions(this, lens, fps, isHighRes = isHighRes, logMismatch = false)
                    }
                    set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AWB_LOCK, awbLock)
                    applyStabilizationToRequest(
                        builder = this,
                        device = device,
                        lens = lens,
                        isVideoMode = useRecordTemplate,
                        stabilizationEnabled = stabEnabled || eisPlusActive,
                        eisPlusActive = eisPlusActive
                    )
                    val hasFlash = getCharacteristicsForLens(lens)
                        ?.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                    set(
                        CaptureRequest.FLASH_MODE,
                        if (torchOn && hasFlash) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
                    )
                    applyZoomToRequest(this, lens, submittedZoom)
                }.build()
                val cb = if (isStandbyTarget) standbyRepeatingCallback else primaryRepeatingCallback
                session.setRepeatingRequest(req, cb, handler)
                synchronized(sessionLock) {
                    if (isStandbyTarget) {
                        lastStandbyAppliedZoomRatio = submittedZoom
                        lastStandbyAppliedEvIndex = evIdx
                        lastStandbyAppliedTorch = torchOn
                        lastStandbyAppliedStabEnabled = stabEnabled
                        lastStandbyAppliedEisPlusActive = eisPlusActive
                    } else {
                        lastPrimaryAppliedZoomRatio = submittedZoom
                        lastPrimaryAppliedEvIndex = evIdx
                        lastPrimaryAppliedTorch = torchOn
                        lastPrimaryAppliedStabEnabled = stabEnabled
                        lastPrimaryAppliedEisPlusActive = eisPlusActive
                    }
                }
                Log.d(
                    yuvTag,
                    "[LENS_HANDOFF] Pre-synced inactive ${lens.identityKey} to zoom=${"%.4f".format(submittedZoom)} " +
                        "(targetGlobal=${"%.4f".format(latestTargetGlobalZoom)}, ev=$evIdx)"
                )
            }.onFailure { err ->
                Log.d(yuvTag, "[LENS_HANDOFF] Inactive pre-sync skipped for ${lens.identityKey}: ${err.message}")
            }
        }
        if (!posted) {
            synchronized(sessionLock) { inactiveSyncScheduled = false }
        }
    }

    @Volatile private var lastPrimaryColorTransform: ColorSpaceTransform? = null
    @Volatile private var lastStandbyColorTransform: ColorSpaceTransform? = null
    @Volatile private var lastPrimaryAperture: Float = 0f
    @Volatile private var lastPrimaryAeState: Int = 0
    @Volatile private var lastPrimaryAwbState: Int = 0
    @Volatile private var lastPrimaryCaptureWallNs: Long = 0L

    // Ultra-low-resolution background AE/AWB prewarming controller (minimal ISP/CPU/RAM/bandwidth).
    private val prewarmLock = Any()
    @Volatile private var prewarmDevice: CameraDevice? = null
    @Volatile private var prewarmSession: CameraCaptureSession? = null
    @Volatile private var prewarmReader: ImageReader? = null
    @Volatile private var prewarmThread: HandlerThread? = null
    @Volatile private var prewarmHandler: Handler? = null
    @Volatile private var prewarmLens: DetectedLensInfo? = null
    @Volatile private var prewarmOpenCameraId: String? = null
    @Volatile private var prewarmWidth: Int = 0
    @Volatile private var prewarmHeight: Int = 0
    @Volatile private var prewarmFpsRange: Range<Int>? = null
    @Volatile private var prewarmGeneration: Long = 0L
    @Volatile private var prewarmSampleCount: Long = 0L
    @Volatile private var prewarmDiscardedFrames: Long = 0L
    @Volatile private var prewarmLatest3A: Prewarmed3AState? = null
    @Volatile private var prewarmLastRoute: PrewarmRoute = PrewarmRoute.UNAVAILABLE
    @Volatile private var prewarmLastStopReason: String? = null
    @Volatile private var prewarmPromotedCount: Long = 0L
    @Volatile private var prewarmLastOpenLatencyMs: Long = 0L
    @Volatile private var prewarmLoggedConvergenceKey: String = ""
    @Volatile private var prewarmUnavailablePairKey: String? = null

    /** Returns the lowest aperture f-number advertised by [lens], or 0f if unavailable. */
    private fun queryDefaultAperture(lens: DetectedLensInfo): Float =
        getCharacteristicsForLens(lens)
            ?.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)
            ?.firstOrNull { it.isFinite() && it > 0.5f }
            ?: 0f

    internal fun getPrewarm3ATelemetry(): Prewarm3ATelemetry {
        val latest = prewarmLatest3A
        val range = prewarmFpsRange
        val running = synchronized(prewarmLock) { prewarmDevice != null && prewarmSession != null }
        return Prewarm3ATelemetry(
            active = running,
            route = prewarmLastRoute,
            targetLensKey = prewarmLens?.identityKey ?: latest?.lensKey.orEmpty(),
            width = prewarmWidth,
            height = prewarmHeight,
            fpsMin = range?.lower ?: 0,
            fpsMax = range?.upper ?: 0,
            sampleCount = prewarmSampleCount,
            discardedFrames = prewarmDiscardedFrames,
            aeState = latest?.aeState ?: 0,
            awbState = latest?.awbState ?: 0,
            isAeConverged = latest?.isAeConverged == true,
            isAwbConverged = latest?.isAwbConverged == true,
            lastEv100 = latest?.ev100 ?: Double.NaN,
            lastEvDeltaStops = CrossLens3AMatcher.evDeltaStops(snapshotActive3AState(), latest),
            lastGainTrim = CrossLens3AMatcher.computeTransitionTrim(snapshotActive3AState(), latest).gainOffset,
            promotedCount = prewarmPromotedCount,
            lastOpenLatencyMs = prewarmLastOpenLatencyMs,
            lastStopReason = prewarmLastStopReason
        )
    }

    internal fun snapshotActive3AState(): Prewarmed3AState? {
        val (lens, ring, ccm) = synchronized(sessionLock) {
            val activeLens = if (yuvStandbyLens != null && activeYuvInputIdentity == yuvStandbyLens?.identityKey) {
                yuvStandbyLens
            } else {
                yuvLens
            }
            val activeRing = if (activeLens?.identityKey == yuvStandbyLens?.identityKey) {
                standbyTimingRing
            } else {
                primaryTimingRing
            }
            val activeCcm = if (activeLens?.identityKey == yuvStandbyLens?.identityKey) {
                lastStandbyColorTransform
            } else {
                lastPrimaryColorTransform
            }
            Triple(activeLens, activeRing, activeCcm)
        }
        if (lens == null || ring.lastExposureTimeNs <= 0L || ring.lastIso <= 0) return null
        val aperture = lastPrimaryAperture.takeIf { it > 0.5f } ?: queryDefaultAperture(lens)
        return Prewarmed3AState(
            lensKey = lens.identityKey,
            cameraId = lens.cameraId,
            physicalId = lens.physicalId,
            sensorTimestampNs = ring.lastSensorTimestampNs,
            captureWallNs = lastPrimaryCaptureWallNs.takeIf { it > 0L } ?: System.nanoTime(),
            exposureTimeNs = ring.lastExposureTimeNs,
            rollingShutterSkewNs = ring.lastRollingShutterSkewNs,
            iso = ring.lastIso,
            aperture = aperture,
            aeState = lastPrimaryAeState,
            awbState = lastPrimaryAwbState,
            wbRedGain = ring.lastWbRed,
            wbGreenGain = ring.lastWbGreen,
            wbBlueGain = ring.lastWbBlue,
            colorTransformMatrix = Prewarmed3AState.extractMatrix(ccm),
            sampleCount = ring.matchCount.coerceAtLeast(1L)
        )
    }

    internal fun snapshotPrewarmed3AState(targetLensKey: String?): Prewarmed3AState? {
        if (targetLensKey.isNullOrBlank()) return null
        val latest = prewarmLatest3A ?: return null
        return if (latest.lensKey == targetLensKey && latest.isFresh(System.nanoTime())) latest else null
    }

    /**
     * Starts an ultra-low-resolution background YUV stream solely for AE/AWB/CCM metering on
     * [targetLens] while [activeLens] runs full-resolution preview or 4K recording.
     *
     * Every YUV frame is closed immediately with ZERO CPU copy, ZERO GPU upload, ZERO EIS,
     * and ZERO encoding. Gracefully no-ops on logical multi-cam or devices that disallow
     * concurrent camera access without ever disturbing the active recording session.
     */
    @SuppressLint("MissingPermission")
    internal fun startBackground3APrewarm(
        activeLens: DetectedLensInfo,
        targetLens: DetectedLensInfo,
        onStateChanged: ((Prewarm3ATelemetry) -> Unit)? = null
    ): Boolean {
        if (activeLens.identityKey == targetLens.identityKey) return false
        val activeOpenId = synchronized(sessionLock) {
            yuvOpenCameraId ?: if (activeLens.physicalId != null && activeLens.isStandalonePublic) {
                activeLens.physicalId
            } else {
                activeLens.cameraId
            }
        }
        val activeIsLogical = getDeviceCharacteristics(activeLens.cameraId)
            ?.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            ?.let { caps ->
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                    caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)
            } == true
        val concurrentSets: List<Set<String>> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { cameraManager.concurrentCameraIds }.getOrDefault(emptySet()).toList()
        } else emptyList()

        val route = Prewarm3ASelector.resolvePrewarmRoute(
            activeOpenId = activeOpenId,
            activeCameraId = activeLens.cameraId,
            activeIsLogicalMultiCam = activeIsLogical,
            targetCameraId = targetLens.cameraId,
            targetPhysicalId = targetLens.physicalId,
            targetIsStandalonePublic = targetLens.isStandalonePublic,
            concurrentCameraPairs = concurrentSets,
            sdkInt = Build.VERSION.SDK_INT
        )
        prewarmLastRoute = route
        val pairKey = "${activeLens.identityKey}->${targetLens.identityKey}"
        if (route == PrewarmRoute.LOGICAL_PHYSICAL_STREAM) {
            // Logical multi-cam shares one CameraDevice; do not open a duplicate handle.
            prewarmLastStopReason = "logical_shared_device"
            Log.i(yuvTag, "[3A_PREWARM] Skipping extra open for $pairKey (logical multi-cam shared device)")
            onStateChanged?.invoke(getPrewarm3ATelemetry())
            return false
        }
        if (route == PrewarmRoute.UNAVAILABLE || prewarmUnavailablePairKey == pairKey) {
            prewarmLastStopReason = if (route == PrewarmRoute.UNAVAILABLE) "route_unavailable" else "hal_concurrent_rejected"
            return false
        }

        val alreadyRunningSame = synchronized(prewarmLock) {
            prewarmLens?.identityKey == targetLens.identityKey && prewarmDevice != null
        }
        if (alreadyRunningSame) return true

        stopBackground3APrewarm("switching_target")

        val targetOpenId = if (targetLens.physicalId != null && targetLens.isStandalonePublic) {
            targetLens.physicalId
        } else {
            targetLens.cameraId
        }
        val chars = getCharacteristicsForLens(targetLens) ?: return false
        val streamMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return false
        val yuvSizes = streamMap.getOutputSizes(ImageFormat.YUV_420_888)
            ?.map { it.width to it.height }
            ?: emptyList()
        val chosenSize = Prewarm3ASelector.chooseLowestPracticalYuvSize(yuvSizes) ?: return false
        val fpsPairs = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?.map { it.lower to it.upper }
            ?: emptyList()
        val chosenFps = Prewarm3ASelector.chooseLowestPracticalFpsRange(fpsPairs)
        val fpsRangeObj = chosenFps?.let { Range(it.first, it.second) }
        val defaultAperture = queryDefaultAperture(targetLens)
        val availableNr = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
        val availableEdge = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)

        val token = synchronized(prewarmLock) {
            prewarmGeneration += 1L
            prewarmLens = targetLens
            prewarmOpenCameraId = targetOpenId
            prewarmWidth = chosenSize.first
            prewarmHeight = chosenSize.second
            prewarmFpsRange = fpsRangeObj
            prewarmSampleCount = 0L
            prewarmDiscardedFrames = 0L
            prewarmLatest3A = null
            prewarmLoggedConvergenceKey = ""
            prewarmLastStopReason = null
            prewarmGeneration
        }

        val thread = HandlerThread("ProCam3APrewarm", Process.THREAD_PRIORITY_BACKGROUND).apply { start() }
        val handler = Handler(thread.looper)
        val reader = try {
            ImageReader.newInstance(chosenSize.first, chosenSize.second, ImageFormat.YUV_420_888, 2)
        } catch (t: Throwable) {
            thread.quitSafely()
            prewarmLastStopReason = "reader_alloc_failed"
            return false
        }
        synchronized(prewarmLock) {
            if (prewarmGeneration != token) {
                runCatching { reader.close() }
                thread.quitSafely()
                return false
            }
            prewarmThread = thread
            prewarmHandler = handler
            prewarmReader = reader
        }
        // Immediately release every tiny YUV buffer — ZERO CPU copy, ZERO GPU upload, ZERO EIS!
        reader.setOnImageAvailableListener({ rdr ->
            val img = rdr.acquireLatestImage() ?: return@setOnImageAvailableListener
            img.close()
            prewarmDiscardedFrames++
        }, handler)

        val openStartWallMs = android.os.SystemClock.elapsedRealtime()
        fun isTokenCurrent(): Boolean = synchronized(prewarmLock) { prewarmGeneration == token }
        fun abortPrewarm(reason: String, markPairUnavailable: Boolean = false) {
            if (markPairUnavailable) {
                prewarmUnavailablePairKey = pairKey
            }
            if (isTokenCurrent()) {
                Log.i(yuvTag, "[3A_PREWARM] Stopped $pairKey reason=$reason")
                stopBackground3APrewarm(reason)
                onStateChanged?.invoke(getPrewarm3ATelemetry())
            }
        }

        try {
            Log.i(
                yuvTag,
                "[3A_PREWARM] START $pairKey openId=$targetOpenId route=$route " +
                    "size=${chosenSize.first}x${chosenSize.second} fps=${fpsRangeObj ?: "default"}"
            )
            cameraManager.openCamera(
                targetOpenId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(device: CameraDevice) {
                        if (!isTokenCurrent()) {
                            runCatching { device.close() }
                            return
                        }
                        prewarmLastOpenLatencyMs = (android.os.SystemClock.elapsedRealtime() - openStartWallMs).coerceAtLeast(0L)
                        synchronized(prewarmLock) { prewarmDevice = device }
                        val cb = object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(session: CameraCaptureSession) {
                                if (!isTokenCurrent()) {
                                    runCatching { session.close() }
                                    return
                                }
                                synchronized(prewarmLock) { prewarmSession = session }
                                try {
                                    val req = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                        addTarget(reader.surface)
                                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                                        set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                                        set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                                        set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF)
                                        fpsRangeObj?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
                                        if (availableNr != null) {
                                            when {
                                                CaptureRequest.NOISE_REDUCTION_MODE_OFF in availableNr ->
                                                    set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
                                                CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL in availableNr ->
                                                    set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL)
                                                CaptureRequest.NOISE_REDUCTION_MODE_FAST in availableNr ->
                                                    set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST)
                                            }
                                        }
                                        if (availableEdge != null) {
                                            when {
                                                CaptureRequest.EDGE_MODE_OFF in availableEdge ->
                                                    set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
                                                CaptureRequest.EDGE_MODE_FAST in availableEdge ->
                                                    set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_FAST)
                                            }
                                        }
                                    }
                                    val meteringCb = object : CameraCaptureSession.CaptureCallback() {
                                        override fun onCaptureCompleted(
                                            s: CameraCaptureSession,
                                            request: CaptureRequest,
                                            result: TotalCaptureResult
                                        ) {
                                            if (!isTokenCurrent()) return
                                            val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L
                                            val exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
                                            val skew = result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW) ?: 0L
                                            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
                                            val aperture = result.get(CaptureResult.LENS_APERTURE)
                                                ?.takeIf { it.isFinite() && it > 0.5f } ?: defaultAperture
                                            val aeState = result.get(CaptureResult.CONTROL_AE_STATE) ?: 0
                                            val awbState = result.get(CaptureResult.CONTROL_AWB_STATE) ?: 0
                                            val wb = result.get(CaptureResult.COLOR_CORRECTION_GAINS)
                                            val wbR = wb?.red ?: 1f
                                            val wbG = wb?.let { (it.greenEven + it.greenOdd) * 0.5f } ?: 1f
                                            val wbB = wb?.blue ?: 1f
                                            val ccm = result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)
                                            val count = ++prewarmSampleCount
                                            val snap = Prewarmed3AState(
                                                lensKey = targetLens.identityKey,
                                                cameraId = targetLens.cameraId,
                                                physicalId = targetLens.physicalId,
                                                sensorTimestampNs = ts,
                                                captureWallNs = System.nanoTime(),
                                                exposureTimeNs = exp,
                                                rollingShutterSkewNs = skew,
                                                iso = iso,
                                                aperture = aperture,
                                                aeState = aeState,
                                                awbState = awbState,
                                                wbRedGain = wbR,
                                                wbGreenGain = wbG,
                                                wbBlueGain = wbB,
                                                colorTransformMatrix = Prewarmed3AState.extractMatrix(ccm),
                                                sampleCount = count
                                            )
                                            prewarmLatest3A = snap
                                            if ((snap.isAeConverged && snap.isAwbConverged && prewarmLoggedConvergenceKey != targetLens.identityKey) ||
                                                count == 1L
                                            ) {
                                                if (snap.isAeConverged && snap.isAwbConverged) {
                                                    prewarmLoggedConvergenceKey = targetLens.identityKey
                                                }
                                                val tel = getPrewarm3ATelemetry()
                                                Log.i(
                                                    yuvTag,
                                                    "[3A_PREWARM] ${if (count == 1L) "FIRST_RESULT" else "CONVERGED"} " +
                                                        "lens=${targetLens.identityKey} samples=$count iso=$iso " +
                                                        "expMs=${"%.2f".format(Locale.US, exp / 1_000_000.0)} " +
                                                        "f/${"%.1f".format(Locale.US, aperture)} " +
                                                        "ev100=${"%.2f".format(Locale.US, snap.ev100)} " +
                                                        "wb=(${"%.2f".format(Locale.US, wbR)},${"%.2f".format(Locale.US, wbG)},${"%.2f".format(Locale.US, wbB)}) " +
                                                        "bw=~${tel.estimatedBandwidthKBps}KB/s"
                                                )
                                                onStateChanged?.invoke(tel)
                                            }
                                        }
                                    }
                                    session.setRepeatingRequest(req.build(), meteringCb, handler)
                                    onStateChanged?.invoke(getPrewarm3ATelemetry())
                                } catch (t: Throwable) {
                                    abortPrewarm("repeating_failed_${t.javaClass.simpleName}")
                                }
                            }

                            override fun onConfigureFailed(session: CameraCaptureSession) {
                                abortPrewarm("configure_failed", markPairUnavailable = true)
                            }
                        }
                        try {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                                val outCfg = OutputConfiguration(reader.surface)
                                device.createCaptureSession(
                                    SessionConfiguration(
                                        SessionConfiguration.SESSION_REGULAR,
                                        listOf(outCfg),
                                        Executor { cmd -> handler.post(cmd) },
                                        cb
                                    )
                                )
                            } else {
                                @Suppress("DEPRECATION")
                                device.createCaptureSession(listOf(reader.surface), cb, handler)
                            }
                        } catch (t: Throwable) {
                            abortPrewarm("session_create_failed_${t.javaClass.simpleName}", markPairUnavailable = true)
                        }
                    }

                    override fun onDisconnected(device: CameraDevice) {
                        abortPrewarm("disconnected")
                        runCatching { device.close() }
                    }

                    override fun onError(device: CameraDevice, error: Int) {
                        val isConcurrencyLimit =
                            error == CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE ||
                                error == CameraDevice.StateCallback.ERROR_CAMERA_IN_USE
                        abortPrewarm("open_error_$error", markPairUnavailable = isConcurrencyLimit)
                        runCatching { device.close() }
                    }
                },
                handler
            )
            return true
        } catch (t: Throwable) {
            abortPrewarm("open_exception_${t.javaClass.simpleName}", markPairUnavailable = true)
            return false
        }
    }

    /**
     * Releases the lightweight background AE/AWB prewarm session cleanly without ever
     * disturbing the active camera device or recording pipeline.
     */
    internal fun stopBackground3APrewarm(reason: String = "stopped", keepState: Boolean = false) {
        val oldSession: CameraCaptureSession?
        val oldDevice: CameraDevice?
        val oldReader: ImageReader?
        val oldThread: HandlerThread?
        val oldHandler: Handler?
        synchronized(prewarmLock) {
            prewarmGeneration += 1L
            oldSession = prewarmSession; prewarmSession = null
            oldDevice = prewarmDevice; prewarmDevice = null
            oldReader = prewarmReader; prewarmReader = null
            oldThread = prewarmThread; prewarmThread = null
            oldHandler = prewarmHandler; prewarmHandler = null
            if (!keepState) {
                prewarmLatest3A = null
                prewarmLens = null
                prewarmOpenCameraId = null
                prewarmWidth = 0
                prewarmHeight = 0
                prewarmFpsRange = null
                prewarmSampleCount = 0L
                prewarmDiscardedFrames = 0L
            }
            prewarmLastStopReason = reason
        }
        oldReader?.setOnImageAvailableListener(null, oldHandler)
        runCatching { oldSession?.stopRepeating() }
        runCatching { oldSession?.close() }
        runCatching { oldReader?.close() }
        runCatching { oldDevice?.close() }
        runCatching { oldThread?.quitSafely() }
    }

    private data class DeferredPrewarmCleanup(
        val oldSession: CameraCaptureSession?,
        val oldReader: ImageReader?,
        val oldThread: HandlerThread?,
        val oldHandler: Handler?
    ) {
        private val cleaned = java.util.concurrent.atomic.AtomicBoolean(false)

        fun closeAsync() {
            if (!cleaned.compareAndSet(false, true)) return
            oldReader?.setOnImageAvailableListener(null, oldHandler)
            Thread({
                runCatching { oldSession?.stopRepeating() }
                runCatching { oldSession?.close() }
                runCatching { oldReader?.close() }
                runCatching { oldThread?.quitSafely() }
            }, "ProCam3APrewarmClose").apply {
                isDaemon = true
                start()
            }
        }
    }

    private data class PrewarmedPromotionResult(
        val device: CameraDevice,
        val stateSnapshot: Prewarmed3AState?,
        val cleanup: DeferredPrewarmCleanup
    )

    /**
     * Zero-reopen promotion: detaches an already-open prewarmed [CameraDevice] for [targetLens]
     * and returns a [DeferredPrewarmCleanup] so full-res `createCaptureSession` starts immediately
     * without blocking on a synchronous `oldSession.stopRepeating()`/`close()` binder roundtrip.
     */
    internal fun takePrewarmedDeviceForPromotion(
        targetLens: DetectedLensInfo
    ): Pair<CameraDevice, Prewarmed3AState?>? {
        val result = takePrewarmedDeviceForPromotionDeferred(targetLens) ?: return null
        result.cleanup.closeAsync()
        return result.device to result.stateSnapshot
    }

    private fun takePrewarmedDeviceForPromotionDeferred(
        targetLens: DetectedLensInfo
    ): PrewarmedPromotionResult? {
        val device: CameraDevice?
        val oldSession: CameraCaptureSession?
        val oldReader: ImageReader?
        val oldThread: HandlerThread?
        val oldHandler: Handler?
        val stateSnapshot: Prewarmed3AState?
        synchronized(prewarmLock) {
            if (prewarmLens?.identityKey != targetLens.identityKey || prewarmDevice == null) {
                return null
            }
            prewarmGeneration += 1L
            device = prewarmDevice; prewarmDevice = null
            oldSession = prewarmSession; prewarmSession = null
            oldReader = prewarmReader; prewarmReader = null
            oldThread = prewarmThread; prewarmThread = null
            oldHandler = prewarmHandler; prewarmHandler = null
            stateSnapshot = prewarmLatest3A
            prewarmPromotedCount += 1L
            prewarmLastStopReason = "promoted_to_active"
        }
        oldReader?.setOnImageAvailableListener(null, oldHandler)
        val cleanup = DeferredPrewarmCleanup(oldSession, oldReader, oldThread, oldHandler)
        return if (device != null) {
            PrewarmedPromotionResult(device, stateSnapshot, cleanup)
        } else {
            cleanup.closeAsync()
            null
        }
    }

    internal fun activeLensWbGains(): Triple<Float, Float, Float> = synchronized(sessionLock) {
        val ring = when (activeYuvInputIdentity) {
            yuvStandbyLens?.identityKey -> standbyTimingRing
            else -> primaryTimingRing
        }
        Triple(ring.lastWbRed, ring.lastWbGreen, ring.lastWbBlue)
    }

    internal fun activeLensColorTransform(): ColorSpaceTransform? = synchronized(sessionLock) {
        when (activeYuvInputIdentity) {
            yuvStandbyLens?.identityKey -> lastStandbyColorTransform ?: lastPrimaryColorTransform
            else -> lastPrimaryColorTransform ?: lastStandbyColorTransform
        }
    }

    internal fun timingRingForLens(lensKey: String?): PerLensTimingRing? {
        if (lensKey.isNullOrBlank()) return null
        return synchronized(sessionLock) {
            when (lensKey) {
                yuvLens?.identityKey -> primaryTimingRing
                yuvStandbyLens?.identityKey -> standbyTimingRing
                else -> null
            }
        }
    }

    private fun recordFrameTimingForLens(
        isStandby: Boolean,
        sensorTs: Long,
        exposureNs: Long,
        skewNs: Long,
        iso: Int = 0,
        wbR: Float = 0f,
        wbG: Float = 0f,
        wbB: Float = 0f,
        renderedZoomRatio: Float = 0f,
        captureRequestGeneration: Long = 0L
    ) {
        val ring = if (isStandby) standbyTimingRing else primaryTimingRing
        ring.record(sensorTs, exposureNs, skewNs, iso, wbR, wbG, wbB, renderedZoomRatio, captureRequestGeneration)
    }

    private fun lookupExposureTimeNs(imageTimestampNs: Long, isStandby: Boolean = false): Long {
        val ring = if (isStandby) standbyTimingRing else primaryTimingRing
        val exp = ring.lookupExposureTimeNs(imageTimestampNs)
        timingMatchCount = primaryTimingRing.matchCount + standbyTimingRing.matchCount
        timingFallbackCount = primaryTimingRing.fallbackCount + standbyTimingRing.fallbackCount
        return if (exp > 0L) exp else lastCapturedExposureTimeNs
    }

    private fun lookupRollingShutterSkewNs(imageTimestampNs: Long, isStandby: Boolean = false): Long {
        val ring = if (isStandby) standbyTimingRing else primaryTimingRing
        val skew = ring.lookupRollingShutterSkewNs(imageTimestampNs)
        return if (skew > 0L) skew else 0L
    }

    private fun lookupRenderedZoomRatio(imageTimestampNs: Long, isStandby: Boolean = false): Float {
        val ring = if (isStandby) standbyTimingRing else primaryTimingRing
        val matched = ring.lookupRenderedZoomRatio(imageTimestampNs)
        if (matched.isFinite() && matched >= 1.0f) return matched
        val fallback = if (isStandby) lastStandbyRenderedZoomRatio else lastPrimaryRenderedZoomRatio
        return fallback.takeIf { it.isFinite() && it >= 1.0f } ?: 1.0f
    }

    private fun clearFrameTiming() {
        lastCapturedExposureTimeNs = 0L
        lastCapturedRollingShutterSkewNs = 0L
        standbyMetadataFrameCounter = 0L
        lastOisRejectionDetail = null
        lastOisTelemetry = OisRuntimeTelemetry()
        primaryTimingRing.clear()
        standbyTimingRing.clear()
        timingMatchCount = 0L
        timingFallbackCount = 0L
        onOisTelemetryUpdated?.invoke(lastOisTelemetry)
    }

    /** Cancels any uncommitted on-demand overlapped switch candidate without touching the active lens. */
    fun cancelPendingOverlappedSwitch(reason: String = "cancelled") {
        overlappedSwitchGeneration.incrementAndGet()
        overlappedSwitchCoordinator.cancelAnyPending(reason)
        val abort = synchronized(sessionLock) {
            val a = candidateAbortAction
            candidateAbortAction = null
            a
        }
        abort?.invoke()
    }

    private fun buildRepeatingCaptureCallback(
        lens: DetectedLensInfo,
        useRecordTemplate: Boolean,
        targetFps: Int,
        requestedPhysicalId: String?,
        eisPlusActiveProvider: () -> Boolean,
        onActivePhysicalId: ((String) -> Unit)? = null,
        candidateTimingRing: PerLensTimingRing? = null,
        isCandidateCommitted: (() -> Boolean)? = null,
        onCandidateColorTransform: ((ColorSpaceTransform) -> Unit)? = null,
        candidateDefaultAperture: Float = 0f,
        onCandidate3AResult: ((Prewarmed3AState) -> Unit)? = null
    ): CameraCaptureSession.CaptureCallback = object : CameraCaptureSession.CaptureCallback() {
        private var candidateSampleSeq = 0L
        private var sensorFrames = 0L
        private var windowStartNs = 0L
        private var windowFrames = 0L
        private var loggedAeMismatch = false
        private var lastPhysReported: String? = null
        private var lastConflictState = false

        override fun onCaptureCompleted(
            s: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            val resultTs = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L
            val handoffRequestGeneration =
                (request.tag as? InstantVideoHandoffCaptureTag)?.generation ?: 0L
            val resultExpNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
            val resultSkewNs = result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW) ?: 0L
            val resultIso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
            val wbGains = result.get(CaptureResult.COLOR_CORRECTION_GAINS)
            val wbR = wbGains?.red ?: 0f
            val wbG = wbGains?.let { (it.greenEven + it.greenOdd) * 0.5f } ?: 0f
            val wbB = wbGains?.blue ?: 0f
            val ccm = result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)
            val isStandbyLens = synchronized(sessionLock) {
                yuvStandbyLens?.identityKey == lens.identityKey
            }
            val isUncommittedCandidate = isCandidateCommitted != null && !isCandidateCommitted()
            if (ccm != null) {
                if (isUncommittedCandidate) {
                    onCandidateColorTransform?.invoke(ccm)
                } else if (isStandbyLens) {
                    lastStandbyColorTransform = ccm
                } else {
                    lastPrimaryColorTransform = ccm
                }
            }
            sensorFrames++
            if (sensorFrames == 1L || sensorFrames % 120L == 0L) {
                val awbState = result.get(CaptureResult.CONTROL_AWB_STATE) ?: -1
                val ccModeActual = result.get(CaptureResult.COLOR_CORRECTION_MODE) ?: -1
                val tmModeActual = result.get(CaptureResult.TONEMAP_MODE) ?: -1
                val diagStr = ccm?.let { t ->
                    "diag=(${"%.2f".format(Locale.US, t.getElement(0, 0).toFloat())}," +
                        "${"%.2f".format(Locale.US, t.getElement(1, 1).toFloat())}," +
                        "${"%.2f".format(Locale.US, t.getElement(2, 2).toFloat())})"
                } ?: "null"
                Log.i(
                    yuvTag,
                    "[COLOR_SCIENCE] lens=${lens.identityKey} frame=$sensorFrames awbState=$awbState " +
                        "wb=(${"%.3f".format(Locale.US, wbR)},${"%.3f".format(Locale.US, wbG)},${"%.3f".format(Locale.US, wbB)}) " +
                        "ccm=$diagStr ccMode=$ccModeActual tonemap=$tmModeActual"
                )
            }
            val renderedZoom = extractRenderedZoomRatio(lens, result)
            if (renderedZoom > 0f && !isUncommittedCandidate) {
                if (isStandbyLens) {
                    lastStandbyRenderedZoomRatio = renderedZoom
                } else {
                    lastPrimaryRenderedZoomRatio = renderedZoom
                }
            }
            val isActiveLens = !isUncommittedCandidate && activeYuvInputIdentity == lens.identityKey
            if (isActiveLens) {
                if (resultExpNs > 0L) lastCapturedExposureTimeNs = resultExpNs
                if (resultSkewNs > 0L) lastCapturedRollingShutterSkewNs = resultSkewNs
                result.get(CaptureResult.LENS_APERTURE)
                    ?.takeIf { it.isFinite() && it > 0.5f }
                    ?.let { lastPrimaryAperture = it }
                lastPrimaryAeState = result.get(CaptureResult.CONTROL_AE_STATE) ?: 0
                lastPrimaryAwbState = result.get(CaptureResult.CONTROL_AWB_STATE) ?: 0
                lastPrimaryCaptureWallNs = System.nanoTime()
            }
            if (resultTs > 0L && (resultExpNs > 0L || resultSkewNs > 0L || resultIso > 0 || renderedZoom > 0f ||
                    handoffRequestGeneration > 0L)) {
                if (candidateTimingRing != null && isUncommittedCandidate) {
                    candidateTimingRing.record(
                        resultTs,
                        resultExpNs,
                        resultSkewNs,
                        resultIso,
                        wbR,
                        wbG,
                        wbB,
                        renderedZoom,
                        handoffRequestGeneration
                    )
                } else {
                    recordFrameTimingForLens(
                        isStandby = isStandbyLens,
                        sensorTs = resultTs,
                        exposureNs = resultExpNs,
                        skewNs = resultSkewNs,
                        iso = resultIso,
                        wbR = wbR,
                        wbG = wbG,
                        wbB = wbB,
                        renderedZoomRatio = renderedZoom,
                        captureRequestGeneration = handoffRequestGeneration
                    )
                }
            }
            if (isUncommittedCandidate) {
                if (onCandidate3AResult != null) {
                    val aeSt = result.get(CaptureResult.CONTROL_AE_STATE) ?: 0
                    val awbSt = result.get(CaptureResult.CONTROL_AWB_STATE) ?: 0
                    val ap = result.get(CaptureResult.LENS_APERTURE)
                        ?.takeIf { it.isFinite() && it > 0.5f } ?: candidateDefaultAperture
                    candidateSampleSeq++
                    onCandidate3AResult.invoke(
                        Prewarmed3AState(
                            lensKey = lens.identityKey,
                            cameraId = lens.cameraId,
                            physicalId = lens.physicalId,
                            sensorTimestampNs = resultTs,
                            captureWallNs = System.nanoTime(),
                            exposureTimeNs = resultExpNs,
                            rollingShutterSkewNs = resultSkewNs,
                            iso = resultIso,
                            aperture = ap,
                            aeState = aeSt,
                            awbState = awbSt,
                            wbRedGain = wbR,
                            wbGreenGain = wbG,
                            wbBlueGain = wbB,
                            colorTransformMatrix = Prewarmed3AState.extractMatrix(ccm),
                            sampleCount = candidateSampleSeq
                        )
                    )
                }
                return
            }
            if (useRecordTemplate) {
                val pipe = activeYuvPipeline
                val standbyLensNow = synchronized(sessionLock) {
                    yuvStandbyLens to yuvStandbyUsesSeparateDevice
                }
                val activeZoomNow = synchronized(sessionLock) { lastNativeZoomRatio }
                val activeLensNow = synchronized(sessionLock) {
                    if (standbyLensNow.first != null && activeYuvInputIdentity == standbyLensNow.first?.identityKey) {
                        standbyLensNow.first
                    } else {
                        yuvLens
                    }
                }
                fun computeStandbyMatchedZoom(targetStandby: DetectedLensInfo): Float {
                    val activeEqFactor = activeLensNow?.let { effectiveZoomEquivalent(it, useRecordTemplate) } ?: 1.0f
                    val primaryEq = activeEqFactor * activeZoomNow
                    val hwMaxZoom = if (yuvStandbyLens?.identityKey == targetStandby.identityKey) {
                        yuvStandbyHwMaxZoom
                    } else if (yuvLens?.identityKey == targetStandby.identityKey) {
                        yuvPrimaryHwMaxZoom
                    } else {
                        getCharacteristicsForLens(targetStandby)
                            ?.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)
                            ?.coerceAtLeast(1.0f) ?: 10.0f
                    }
                    val effMainEq = synchronized(sessionLock) { findMainLensEquivalentLocked(useRecordTemplate) }
                    val standbyMaxZoom = computeMaxLocalZoomForLens(
                        lens = targetStandby,
                        hwMaxZoom = hwMaxZoom,
                        useVideoAspect = useRecordTemplate,
                        mainEquivalent = effMainEq
                    )
                    return lensHandoffStartZoom(
                        currentEquivalentZoom = primaryEq.coerceAtLeast(0.4f),
                        targetLensEquivalent = effectiveZoomEquivalent(targetStandby, useRecordTemplate),
                        minLocalZoom = 1.0f,
                        maxLocalZoom = standbyMaxZoom
                    )
                }
                if (isActiveLens) {
                    val resultAeState = result.get(CaptureResult.CONTROL_AE_STATE) ?: 0
                    if (resultIso > 0 || resultExpNs > 0L) {
                        pipe?.updateSensorExposureMetadata(
                            iso = resultIso,
                            exposureTimeNs = resultExpNs,
                            aeState = resultAeState
                        )
                    }
                    // On same-logical-device multi-cam sessions, extract the standby physical
                    // sensor's metadata from physicalCameraResults so its EIS+ stays warm too.
                    val logicalStandby = standbyLensNow.first
                    val standbyPhysId = logicalStandby?.physicalId
                    if (pipe != null && logicalStandby != null && !standbyLensNow.second &&
                        standbyPhysId != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                    ) {
                        val physRes = result.physicalCameraResults[standbyPhysId]
                        if (physRes != null) {
                            val pTs = physRes.get(CaptureResult.SENSOR_TIMESTAMP) ?: resultTs
                            val pExp = physRes.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: resultExpNs
                            val pSkew = physRes.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW) ?: resultSkewNs
                            val pIso = physRes.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
                            val pWb = physRes.get(CaptureResult.COLOR_CORRECTION_GAINS)
                            val pZoom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                physRes.get(CaptureResult.CONTROL_ZOOM_RATIO) ?: 0f
                            } else 0f
                            if (pTs > 0L && (pExp > 0L || pSkew > 0L || pIso > 0 || pZoom > 0f)) {
                                recordFrameTimingForLens(
                                    isStandby = true,
                                    sensorTs = pTs,
                                    exposureNs = pExp,
                                    skewNs = pSkew,
                                    iso = pIso,
                                    wbR = pWb?.red ?: 0f,
                                    wbG = pWb?.let { (it.greenEven + it.greenOdd) * 0.5f } ?: 0f,
                                    wbB = pWb?.blue ?: 0f,
                                    renderedZoomRatio = pZoom
                                )
                            }
                            val stride = pipe.standbyEisMetadataStride()
                            val count = ++standbyMetadataFrameCounter
                            if (pTs > 0L && (stride <= 1 || (count % stride == 0L))) {
                                val bgLensKey = yuvStandbyVideoLensKey.ifEmpty {
                                    PortraitMaskMath.videoLensKey(
                                        logicalStandby.cameraId,
                                        logicalStandby.physicalId,
                                        logicalStandby.isFront
                                    )
                                }
                                pipe.ingestBackgroundLensMetadata(
                                    lensKey = bgLensKey,
                                    frameTimestampNs = pTs,
                                    exposureTimeNs = pExp,
                                    rollingShutterSkewNs = pSkew,
                                    sensorOrientationDeg = logicalStandby.sensorOrientation,
                                    isFrontCamera = logicalStandby.isFront,
                                    isTimestampSourceRealtime = logicalStandby.isTimestampSourceRealtime,
                                    focalLength35mmEquiv = logicalStandby.focalLength35mmEquiv ?: 24,
                                    standbyZoomRatio = computeStandbyMatchedZoom(logicalStandby),
                                    lensInfo = logicalStandby
                                )
                            }
                        }
                    }
                } else if (pipe != null && resultTs > 0L) {
                    // Continuously pre-warm background lens EIS+ stabilization with lightweight
                    // CaptureResult metadata + live gyro integration (ZERO 4K pixel copies!).
                    val stride = pipe.standbyEisMetadataStride()
                    val count = ++standbyMetadataFrameCounter
                    if (stride <= 1 || (count % stride == 0L)) {
                        val cachedKey = if (isStandbyLens) yuvStandbyVideoLensKey else yuvPrimaryVideoLensKey
                        val bgLensKey = cachedKey.ifEmpty {
                            PortraitMaskMath.videoLensKey(
                                lens.cameraId,
                                lens.physicalId,
                                lens.isFront
                            )
                        }
                        pipe.ingestBackgroundLensMetadata(
                            lensKey = bgLensKey,
                            frameTimestampNs = resultTs,
                            exposureTimeNs = resultExpNs,
                            rollingShutterSkewNs = resultSkewNs,
                            sensorOrientationDeg = lens.sensorOrientation,
                            isFrontCamera = lens.isFront,
                            isTimestampSourceRealtime = lens.isTimestampSourceRealtime,
                            focalLength35mmEquiv = lens.focalLength35mmEquiv ?: 24,
                            standbyZoomRatio = computeStandbyMatchedZoom(lens),
                            lensInfo = lens
                        )
                    }
                }
            }
            if (useRecordTemplate) {
                val eisPlusNow = eisPlusActiveProvider()
                val ts = resultTs
                sensorFrames++
                if (windowStartNs == 0L && ts > 0L) {
                    windowStartNs = ts
                    windowFrames = 0L
                } else if (ts > windowStartNs) {
                    windowFrames++
                }
                val actualRange = result.get(CaptureResult.CONTROL_AE_TARGET_FPS_RANGE)
                if (!loggedAeMismatch && actualRange != null && actualRange.upper < targetFps) {
                    loggedAeMismatch = true
                    Log.w(
                        yuvTag,
                        "[YUV_FPS] Hardware AE range $actualRange is below requested targetFps=$targetFps on lens=${lens.identityKey}"
                    )
                }
                val physicalResult = requestedPhysicalId?.let {
                    result.physicalCameraResults[it]
                }
                val stabilizationResult = physicalResult ?: result
                val actualStabResult = stabilizationResult.get(CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE)
                val requestedStabResult = request.get(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE)
                val actualOisResult = stabilizationResult.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE)
                val requestedOisResult = request.get(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE)
                val requestedOisDataMode = request.get(CaptureRequest.STATISTICS_OIS_DATA_MODE)
                val oisSamples = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    stabilizationResult.get(CaptureResult.STATISTICS_OIS_SAMPLES)
                } else null
                val oisSampleCount = oisSamples?.size ?: 0
                var oisMaxShiftUm = 0f
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && oisSamples != null) {
                    for (sample in oisSamples) {
                        val shift = hypot(sample.xshift.toDouble(), sample.yshift.toDouble()).toFloat()
                        if (shift.isFinite() && shift > oisMaxShiftUm) {
                            oisMaxShiftUm = shift
                        }
                    }
                }
                val conflict = VideoStabilizationCoordinator.assessOisConflict(
                    eisPlusActive = eisPlusNow,
                    requestedOisMode = requestedOisResult,
                    actualOisMode = actualOisResult,
                    requestedHalEisMode = requestedStabResult,
                    actualHalEisMode = actualStabResult,
                    oisSampleCount = oisSampleCount,
                    oisMaxShiftUm = oisMaxShiftUm
                )
                val conflictChanged = conflict.conflictDetected != lastConflictState
                lastConflictState = conflict.conflictDetected
                if (sensorFrames == 1L || conflictChanged || sensorFrames % 30L == 0L) {
                    val telemetry = OisRuntimeTelemetry(
                        oisRequestedState = VideoStabilizationCoordinator.formatOisMode(requestedOisResult),
                        oisActualState = VideoStabilizationCoordinator.formatOisMode(actualOisResult),
                        oisConflictDetected = conflict.conflictDetected,
                        oisRejectionDetail = conflict.reason ?: lastOisRejectionDetail,
                        oisSampleCount = oisSampleCount,
                        oisMaxShiftUm = oisMaxShiftUm,
                        physicalResultPresent = physicalResult != null,
                        halEisRequestedState = VideoStabilizationCoordinator.formatVideoStabMode(requestedStabResult),
                        halEisActualState = VideoStabilizationCoordinator.formatVideoStabMode(actualStabResult),
                        timingMatchCount = timingMatchCount,
                        timingFallbackCount = timingFallbackCount
                    )
                    lastOisTelemetry = telemetry
                    onOisTelemetryUpdated?.invoke(telemetry)
                    if (conflict.conflictDetected && (conflictChanged || sensorFrames % 90L == 0L)) {
                        Log.w(
                            "[EIS+]",
                            "OIS/HAL EIS conflict detected on lens=${lens.identityKey}: ${conflict.reason}"
                        )
                    }
                }
                if (sensorFrames == 1L || sensorFrames % 90L == 0L) {
                    val spanSec = (ts - windowStartNs) / 1_000_000_000.0
                    val sensorFps = if (spanSec > 0.1 && windowFrames > 0L) windowFrames / spanSec else 0.0
                    val frameDurMs = (result.get(CaptureResult.SENSOR_FRAME_DURATION) ?: 0L) / 1_000_000.0
                    Log.i(
                        yuvTag,
                        "[YUV_FPS] lens=${lens.identityKey} target=${targetFps}fps " +
                            "actualSensor=${String.format(Locale.US, "%.2f", sensorFps)}fps " +
                            "aeRange=$actualRange frameDur=${String.format(Locale.US, "%.1f", frameDurMs)}ms " +
                            "nr=${result.get(CaptureResult.NOISE_REDUCTION_MODE)} edge=${result.get(CaptureResult.EDGE_MODE)}"
                    )
                    Log.i(
                        "[EIS+]",
                        "CaptureResult lens=${lens.identityKey} " +
                            "halEis=${VideoStabilizationCoordinator.formatVideoStabMode(actualStabResult)} " +
                            "oisRequested=${VideoStabilizationCoordinator.formatOisMode(requestedOisResult)} " +
                            "oisActual=${VideoStabilizationCoordinator.formatOisMode(actualOisResult)} " +
                            "oisDataMode=$requestedOisDataMode oisSamples=$oisSampleCount " +
                            "oisMaxShiftUm=${String.format(Locale.US, "%.2f", oisMaxShiftUm)} " +
                            "physicalResult=" + (physicalResult != null) + " physicalId=$requestedPhysicalId " +
                            "eisPlus=$eisPlusNow conflict=${conflict.conflictDetected}"
                    )
                    windowStartNs = ts
                    windowFrames = 0L
                }
            }
            if (onActivePhysicalId != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val phys = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
                if (phys != null && phys != lastPhysReported) {
                    lastPhysReported = phys
                    Log.i(
                        lensTag,
                        "Verified active physical ID (Camera2): '$phys' (requested='${requestedPhysicalId ?: "none"}')"
                    )
                    onActivePhysicalId(phys)
                }
            }
        }
    }

    @Volatile var lastNativeSessionFailureDetails: String? = null
        private set

    fun isNativePhysicalSessionActive(): Boolean = synchronized(sessionLock) {
        yuvDevice != null && yuvPrimarySession != null
    }

    fun attachYuvPipelineToActiveSession(
        pipeline: CustomVideoPipeline?,
        rotationDegrees: Int,
        eisPlusActive: Boolean? = null
    ) {
        val shouldRefresh = synchronized(sessionLock) {
            activeYuvRotHint = rotationDegrees
            activeYuvPipeline = pipeline
            if (eisPlusActive != null && nativeYuvEisPlusActive != eisPlusActive) {
                nativeYuvEisPlusActive = eisPlusActive
                true
            } else {
                false
            }
        }
        if (shouldRefresh) {
            data class NativeControlSnapshot(
                val evIndex: Int,
                val torchOn: Boolean,
                val stabEnabled: Boolean,
                val zoomRatio: Float
            )
            val controls = synchronized(sessionLock) {
                if (yuvActiveDevice == null || yuvSession == null) null
                else NativeControlSnapshot(
                    evIndex = lastNativeEvIndex,
                    torchOn = lastNativeTorchOn,
                    stabEnabled = nativeYuvVideoStabilizationEnabled,
                    zoomRatio = lastNativeZoomRatio
                )
            }
            if (controls != null) {
                applyNativeControls(
                    evIndex = controls.evIndex,
                    torchOn = controls.torchOn,
                    zoomRatio = controls.zoomRatio,
                    videoStabilizationEnabled = controls.stabEnabled,
                    eisPlusActive = eisPlusActive
                )
            }
        }
    }

    /**
     * Selects an already-running main/ultra-wide YUV input. The alternate input can be a
     * physical output on the same logical Camera2 device or a concurrently opened public camera.
     * No close/open or capture-session reconfiguration occurs during the handoff.
     */
    private fun updateIngestThreadPrioritiesLocked(activeIsStandby: Boolean) {
        val primaryTid = yuvImageThreadTid
        val standbyTid = yuvStandbyImageThreadTid
        val standbyCtrlTid = yuvStandbyThreadTid
        val activePriority = Process.THREAD_PRIORITY_URGENT_DISPLAY
        val idlePriority = Process.THREAD_PRIORITY_DEFAULT
        if (activeIsStandby) {
            // Promote the newly active sensor BEFORE demoting the old one so 4K frame packing
            // never stalls behind background threads during a Main -> Ultra-Wide handoff.
            if (standbyTid > 0) runCatching { Process.setThreadPriority(standbyTid, activePriority) }
            if (standbyCtrlTid > 0) runCatching { Process.setThreadPriority(standbyCtrlTid, Process.THREAD_PRIORITY_DISPLAY) }
            if (primaryTid > 0) runCatching { Process.setThreadPriority(primaryTid, idlePriority) }
        } else {
            if (primaryTid > 0) runCatching { Process.setThreadPriority(primaryTid, activePriority) }
            if (standbyTid > 0) runCatching { Process.setThreadPriority(standbyTid, idlePriority) }
            if (standbyCtrlTid > 0) runCatching { Process.setThreadPriority(standbyCtrlTid, idlePriority) }
        }
    }

    fun switchActiveYuvInput(lens: DetectedLensInfo): Boolean = synchronized(sessionLock) {
        if (yuvDevice == null || yuvPrimarySession == null) return@synchronized false
        val primary = yuvLens ?: return@synchronized false
        val standby = yuvStandbyLens
        when {
            lens.identityKey == primary.identityKey -> {
                yuvActiveDevice = yuvDevice
                yuvSession = yuvPrimarySession
                activeYuvInputIdentity = primary.identityKey
                activeYuvRotHint = yuvPrimaryRotHint
                lastNativeAfRegion = null
                lastNativeAeRegion = null
                lastAutoAeRegions = null
                activeYuvPipeline?.maxAeRegionsForAutoMetering = yuvPrimaryMaxAeRegions
                updateIngestThreadPrioritiesLocked(activeIsStandby = false)
                true
            }
            standby != null && lens.identityKey == standby.identityKey &&
                ((yuvStandbyReader != null && yuvStandbyFirstFrameReceived) ||
                    (yuvPreviewSurface?.isValid == true && yuvStandbyPreviewSurface?.isValid == true)) &&
                (yuvStandbyReader == null || yuvStandbyFirstFrameReceived) &&
                (!yuvStandbyUsesSeparateDevice || (yuvStandbyDevice != null && yuvStandbySession != null)) -> {
                if (yuvStandbyUsesSeparateDevice) {
                    yuvActiveDevice = yuvStandbyDevice
                    yuvSession = yuvStandbySession
                }
                activeYuvInputIdentity = standby.identityKey
                activeYuvRotHint = yuvStandbyRotHint
                lastNativeAfRegion = null
                lastNativeAeRegion = null
                lastAutoAeRegions = null
                activeYuvPipeline?.maxAeRegionsForAutoMetering = yuvStandbyMaxAeRegions
                updateIngestThreadPrioritiesLocked(activeIsStandby = true)
                true
            }
            else -> false
        }
    }

    fun isInstantYuvInputReady(): Boolean = synchronized(sessionLock) {
        val standbyStreamReady = if (yuvStandbyReader != null) {
            yuvStandbyFirstFrameReceived &&
                (!yuvStandbyUsesSeparateDevice || (yuvStandbyDevice != null && yuvStandbySession != null))
        } else {
            yuvStandbyFirstFrameReceived &&
                yuvPreviewSurface?.isValid == true && yuvStandbyPreviewSurface?.isValid == true &&
                (!yuvStandbyUsesSeparateDevice || (yuvStandbyDevice != null && yuvStandbySession != null))
        }
        val primarySurfaceOrYuvReady = yuvReader != null || yuvPreviewSurface?.isValid == true
        yuvStandbyLens != null && yuvPrimarySession != null &&
            primarySurfaceOrYuvReady &&
            standbyStreamReady
    }

    private fun getSensorOrientation(lens: DetectedLensInfo): Int {
        val id = lens.physicalId ?: lens.cameraId
        return runCatching {
            cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        }.getOrDefault(90)
    }

    /**
     * Opens a native Camera2 session streaming a live preview Surface AND a real
     * ImageFormat.YUV_420_888 ImageReader AND an optional JPEG ImageReader ALL routed
     * to the exact same physical sub-camera via OutputConfiguration.setPhysicalCameraId() (API 28+).
     * Guarantees preview, video recording, and still capture ALWAYS match the selected physical lens.
     */
    @SuppressLint("MissingPermission")
    fun getActiveOpenCameraId(): String? = synchronized(sessionLock) {
        if (yuvActiveDevice != null) yuvOpenCameraId else null
    }

    /**
     * Fast in-place CameraCaptureSession reconfigure for non-instant recording lens switches when
     * the target lens shares the SAME already-open [CameraDevice] (e.g. logical multi-cam `"0"`
     * switching physical sub-cameras `0.5×` <-> `1×` <-> `3.5×`).
     *
     * Avoids `CameraDevice.close()` + `CameraManager.openCamera()` completely, cutting switch time
     * from ~1–3 s down to ~120–250 ms with zero `ERROR_CAMERA_IN_USE` stalls.
     *
     * Returns `false` synchronously if the active session cannot be reconfigured in place (caller
     * should fall back to [stopNativeYuvVideoSessionAndAwaitClose] + [startNativeYuvVideoSession]).
     */
    private fun drainReaderBuffers(reader: ImageReader) {
        runCatching {
            while (true) {
                val stale = reader.acquireNextImage() ?: break
                stale.close()
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun reconfigureActiveYuvRecordingLens(
        lens: DetectedLensInfo,
        yuvWidth: Int,
        yuvHeight: Int,
        targetFps: Int,
        displayRotationDegrees: Int,
        pipeline: CustomVideoPipeline,
        videoStabilizationEnabled: Boolean,
        eisPlusActive: Boolean,
        initialZoomRatio: Float,
        initialEvIndex: Int? = null,
        initialTorchOn: Boolean? = null,
        initialAwbLock: Boolean? = null,
        onSessionReadyBeforeFirstFrame: (() -> Unit)? = null,
        onActivePhysicalId: (String) -> Unit,
        onFirstFrame: () -> Unit,
        onStarted: () -> Unit,
        onError: (String) -> Unit
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false

        val targetOpenCameraId = if (lens.physicalId != null && lens.isStandalonePublic) {
            lens.physicalId
        } else {
            lens.cameraId
        }
        val usePhysicalRouting = lens.physicalId != null && !lens.isStandalonePublic

        val device: CameraDevice
        val thread: HandlerThread
        val handler: Handler
        val imageHandler: Handler
        val existingReader: ImageReader?
        val chars: CameraCharacteristics?
        val rotHint: Int
        val lensVideoKey: String
        val maxAe: Int
        val maxZoom: Float
        val reuseReader: Boolean
        val targetReader: ImageReader
        val evIndex: Int
        val torchOn: Boolean
        val awbLock: Boolean
        val afRegion: android.hardware.camera2.params.MeteringRectangle?
        val aeRegion: android.hardware.camera2.params.MeteringRectangle?
        val autoAeRegions: Array<android.hardware.camera2.params.MeteringRectangle>?

        synchronized(sessionLock) {
            if (yuvStandbyLens != null) return false
            val activeDev = yuvActiveDevice ?: return false
            if (yuvOpenCameraId != targetOpenCameraId) return false
            val activeThread = yuvThread ?: return false
            val activeHandler = yuvHandler ?: return false
            val activeImgHandler = yuvImageHandler ?: activeHandler
            device = activeDev
            thread = activeThread
            handler = activeHandler
            imageHandler = activeImgHandler
            existingReader = yuvReader
            evIndex = initialEvIndex ?: lastNativeEvIndex
            torchOn = initialTorchOn ?: lastNativeTorchOn
            awbLock = initialAwbLock ?: lastNativeAwbLock
            afRegion = lastNativeAfRegion
            aeRegion = lastNativeAeRegion
            autoAeRegions = lastAutoAeRegions
            chars = runCatching {
                cameraManager.getCameraCharacteristics(if (usePhysicalRouting) lens.physicalId!! else targetOpenCameraId)
            }.getOrNull()
            val sensorOrientation = chars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            rotHint = computeJpegOrientation(sensorOrientation, displayRotationDegrees, lens.isFront)
            lensVideoKey = PortraitMaskMath.videoLensKey(lens.cameraId, lens.physicalId, lens.isFront)
            maxAe = chars?.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
            maxZoom = chars?.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)
                ?.coerceAtLeast(1.0f) ?: 10.0f

            reuseReader = existingReader != null &&
                existingReader.width == yuvWidth &&
                existingReader.height == yuvHeight
            targetReader = if (reuseReader) {
                existingReader!!
            } else {
                val maxImages = if (yuvWidth >= 3200 || yuvHeight >= 1800) 6 else 5
                ImageReader.newInstance(yuvWidth, yuvHeight, ImageFormat.YUV_420_888, maxImages)
            }
        }

        // Keep outgoing session & metadata intact while createCaptureSession negotiates with HAL
        // so frames keep flowing smoothly and onConfigureFailed never leaves corrupted state.
        val firstFrameFlag = java.util.concurrent.atomic.AtomicBoolean(false)
        val executor = Executor { cmd -> handler.post(cmd) }
        val outputConfigs = listOf(
            OutputConfiguration(targetReader.surface).apply {
                if (usePhysicalRouting && lens.physicalId != null) {
                    setPhysicalCameraId(lens.physicalId)
                }
            }
        )
        return try {
            val sessCfg = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                outputConfigs,
                executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        val stale = synchronized(sessionLock) {
                            yuvThread !== thread || yuvActiveDevice !== device
                        }
                        if (stale) {
                            runCatching { session.close() }
                            if (!reuseReader) runCatching { targetReader.close() }
                            return
                        }
                        if (reuseReader) {
                            drainReaderBuffers(targetReader)
                        } else {
                            existingReader?.setOnImageAvailableListener(null, imageHandler)
                            runCatching { existingReader?.close() }
                        }
                        clearFrameTiming()
                        // Switch pipeline lens/EIS+/calibration atomically ONCE right before the new
                        // sensor begins emitting frames (no premature frame drops during configure).
                        onSessionReadyBeforeFirstFrame?.invoke()
                        synchronized(sessionLock) {
                            yuvReader = targetReader
                            yuvSession = session
                            yuvPrimarySession = session
                            yuvLens = lens
                            activeYuvInputIdentity = lens.identityKey
                            yuvPrimaryRotHint = rotHint
                            activeYuvRotHint = rotHint
                            yuvPrimaryVideoLensKey = lensVideoKey
                            yuvPrimaryMaxAeRegions = maxAe
                            yuvPrimaryHwMaxZoom = maxZoom
                            yuvTargetFps = targetFps
                            yuvFirstFrameNotified = false
                            nativeYuvIncludeYuvInRepeatingRequest = true
                            nativeYuvUseRecordTemplate = true
                            nativeYuvVideoStabilizationEnabled = videoStabilizationEnabled
                            nativeYuvEisPlusActive = eisPlusActive
                            lastNativeDisplayRotationDegrees = displayRotationDegrees
                            lastLoggedStabKey = ""
                            lastNativeEvIndex = evIndex
                            lastNativeTorchOn = torchOn
                            lastNativeAwbLock = awbLock
                            lastNativeZoomRatio = initialZoomRatio
                            lastPrimaryAppliedZoomRatio = initialZoomRatio
                            lastPrimaryAppliedEvIndex = evIndex
                            lastPrimaryAppliedTorch = torchOn
                            lastPrimaryAppliedStabEnabled = videoStabilizationEnabled
                            lastPrimaryAppliedEisPlusActive = eisPlusActive
                            lastPrimaryRenderedZoomRatio = 0f
                            activeYuvPipeline = pipeline
                        }
                        targetReader.setOnImageAvailableListener({ rdr ->
                            val img = rdr.acquireLatestImage() ?: return@setOnImageAvailableListener
                            val selected = activeYuvInputIdentity == lens.identityKey
                            val pipe = activeYuvPipeline
                            if (selected && pipe != null) {
                                val candidateValid = OverlappedLensSwitchCoordinator.isValidFrame(
                                    OverlappedFrameCandidate(
                                        width = img.width,
                                        height = img.height,
                                        timestampNs = img.timestamp,
                                        planeCount = img.planes.size
                                    )
                                )
                                if (!candidateValid) {
                                    img.close()
                                    return@setOnImageAvailableListener
                                }
                                val notifyFirst = firstFrameFlag.compareAndSet(false, true)
                                if (notifyFirst) {
                                    synchronized(sessionLock) { yuvFirstFrameNotified = true }
                                }
                                val imgTs = img.timestamp
                                pipe.submitYuvImage(
                                    img,
                                    rotHint,
                                    exposureTimeNs = lookupExposureTimeNs(imgTs, isStandby = false),
                                    rollingShutterSkewNs = lookupRollingShutterSkewNs(imgTs, isStandby = false),
                                    sourceLensKey = lensVideoKey,
                                    renderedZoomRatio = lookupRenderedZoomRatio(imgTs, isStandby = false)
                                )
                                if (notifyFirst) onFirstFrame()
                            } else {
                                img.close()
                            }
                        }, imageHandler)
                        try {
                            val req = createCaptureRequestForLens(
                                device,
                                lens,
                                CameraDevice.TEMPLATE_RECORD
                            ).apply {
                                addTarget(targetReader.surface)
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                                set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evIndex)
                                afRegion?.let { set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(it)) }
                                when {
                                    aeRegion != null -> set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(aeRegion))
                                    autoAeRegions != null && autoAeRegions.isNotEmpty() ->
                                        set(CaptureRequest.CONTROL_AE_REGIONS, autoAeRegions)
                                }
                                applyVideoRecordRequestOptions(
                                    this,
                                    lens,
                                    targetFps,
                                    isHighRes = yuvWidth >= 3200 || yuvHeight >= 1800,
                                    logMismatch = true
                                )
                                set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                                set(CaptureRequest.CONTROL_AWB_LOCK, awbLock)
                                applyStabilizationToRequest(
                                    builder = this,
                                    device = device,
                                    lens = lens,
                                    isVideoMode = true,
                                    stabilizationEnabled = videoStabilizationEnabled || eisPlusActive,
                                    eisPlusActive = eisPlusActive
                                )
                                applyZoomToRequest(this, lens, initialZoomRatio)
                                set(
                                    CaptureRequest.FLASH_MODE,
                                    if (torchOn) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
                                )
                            }
                            val repeatingCallback = buildRepeatingCaptureCallback(
                                lens = lens,
                                useRecordTemplate = true,
                                targetFps = targetFps,
                                requestedPhysicalId = if (usePhysicalRouting) lens.physicalId else null,
                                eisPlusActiveProvider = { synchronized(sessionLock) { nativeYuvEisPlusActive } },
                                onActivePhysicalId = onActivePhysicalId
                            )
                            activeRepeatingCaptureCallback = repeatingCallback
                            primaryRepeatingCallback = repeatingCallback
                            onStarted()
                            session.setRepeatingRequest(req.build(), repeatingCallback, handler)
                            activeYuvPipeline?.maxAeRegionsForAutoMetering = maxAe
                        } catch (t: Throwable) {
                            Log.e(yuvTag, "In-place reconfigure repeating request failed (${lens.identityKey})", t)
                            onError(t.localizedMessage ?: "In-place reconfigure repeating request failed")
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        val stale = synchronized(sessionLock) {
                            yuvThread !== thread || yuvActiveDevice !== device
                        }
                        if (stale) return
                        Log.w(yuvTag, "In-place reconfigure configureFailed (${lens.identityKey}); caller may reopen")
                        if (!reuseReader) runCatching { targetReader.close() }
                        onError("In-place reconfigure rejected by HAL for ${lens.identityKey}")
                    }
                }
            )
            Log.i(
                yuvTag,
                "Fast in-place Camera2 reconfigure: openId=$targetOpenCameraId phys=${lens.physicalId} " +
                    "reuseReader=$reuseReader yuv=${yuvWidth}x${yuvHeight}@${targetFps}fps"
            )
            device.createCaptureSession(sessCfg)
            true
        } catch (t: Throwable) {
            Log.w(yuvTag, "In-place Camera2 reconfigure threw for ${lens.identityKey}: ${t.message}")
            if (!reuseReader) runCatching { targetReader.close() }
            false
        }
    }

    /**
     * Make-before-break Camera2 device switch for non-instant recording lens changes when the
     * destination lens uses a DIFFERENT [CameraDevice] ID (e.g. standalone public `"2"` <-> `"0"`).
     *
     * Keeps the outgoing session actively streaming into [pipeline] while the destination device
     * opens and configures its session, then swaps atomically on `onConfigured` and tears down the
     * old device asynchronously. If the HAL refuses concurrent opening (`ERROR_MAX_CAMERAS_IN_USE`
     * / `ERROR_CAMERA_IN_USE` / `onConfigureFailed`), only the failed candidate is cleaned up and
     * the outgoing session remains untouched so the caller can fall back cleanly.
     */
    @SuppressLint("MissingPermission")
    internal fun switchNativeYuvDeviceMakeBeforeBreak(
        lens: DetectedLensInfo,
        yuvWidth: Int,
        yuvHeight: Int,
        targetFps: Int,
        displayRotationDegrees: Int,
        pipeline: CustomVideoPipeline,
        videoStabilizationEnabled: Boolean,
        eisPlusActive: Boolean,
        initialZoomRatio: Float,
        initialEvIndex: Int? = null,
        initialTorchOn: Boolean? = null,
        initialAwbLock: Boolean? = null,
        readyToCommitGate: (() -> Boolean)? = null,
        targetZoomProvider: (() -> Float)? = null,
        useGpuZoomBridge: Boolean = false,
        onCandidateWarmed: (() -> Unit)? = null,
        onCommitWithMetadata: ((fromTiming: PerLensTimingRing?, toTiming: PerLensTimingRing?, committedZoomRatio: Float, scaleComp: Float) -> Unit)? = null,
        onCommitWith3AMetadata: ((
            fromTiming: PerLensTimingRing?,
            toTiming: PerLensTimingRing?,
            committedZoomRatio: Float,
            scaleComp: Float,
            from3A: Prewarmed3AState?,
            to3A: Prewarmed3AState?
        ) -> Unit)? = null,
        onSessionReadyBeforeFirstFrame: (() -> Unit)? = null,
        onActivePhysicalId: (String) -> Unit,
        onFirstFrame: () -> Unit,
        onStarted: () -> Unit,
        onError: (error: String, errorCode: Int) -> Unit
    ) {
        val openCameraId = if (lens.physicalId != null && lens.isStandalonePublic) {
            lens.physicalId
        } else {
            lens.cameraId
        }
        val usePhysicalRouting = lens.physicalId != null &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            !lens.isStandalonePublic

        val chars = runCatching {
            cameraManager.getCameraCharacteristics(if (usePhysicalRouting) lens.physicalId!! else openCameraId)
        }.getOrNull()
        val sensorOrientation = chars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val rotHint = computeJpegOrientation(sensorOrientation, displayRotationDegrees, lens.isFront)
        val lensVideoKey = PortraitMaskMath.videoLensKey(lens.cameraId, lens.physicalId, lens.isFront)
        val maxAe = chars?.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
        val maxZoom = chars?.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)
            ?.coerceAtLeast(1.0f) ?: 10.0f

        val (currentIdentity, evIndex, torchOn, awbLock, afRegion, aeRegion, autoAeRegions) = synchronized(sessionLock) {
            val ev = initialEvIndex ?: lastNativeEvIndex
            val torch = initialTorchOn ?: lastNativeTorchOn
            val awb = initialAwbLock ?: lastNativeAwbLock
            arrayOf<Any?>(activeYuvInputIdentity, ev, torch, awb, lastNativeAfRegion, lastNativeAeRegion, lastAutoAeRegions)
        }.let { arr ->
            @Suppress("UNCHECKED_CAST")
            Tuple7(
                arr[0] as String?,
                arr[1] as Int,
                arr[2] as Boolean,
                arr[3] as Boolean,
                arr[4] as android.hardware.camera2.params.MeteringRectangle?,
                arr[5] as android.hardware.camera2.params.MeteringRectangle?,
                arr[6] as Array<android.hardware.camera2.params.MeteringRectangle>?
            )
        }

        // Cancel any previous uncommitted overlapped candidate so only ONE target initializes at a time.
        cancelPendingOverlappedSwitch("superseded_by_${lens.identityKey}")
        val promotedBundle = takePrewarmedDeviceForPromotionDeferred(lens)
        val promotedDevice = promotedBundle?.device
        val promoted3A = promotedBundle?.stateSnapshot ?: snapshotPrewarmed3AState(lens.identityKey)
        val promotedCleanup = promotedBundle?.cleanup
        val switchToken = overlappedSwitchGeneration.incrementAndGet()
        val coordGen = overlappedSwitchCoordinator.beginSwitch(currentIdentity, lens.identityKey)
        if (coordGen == null) {
            promotedCleanup?.closeAsync()
            runCatching { promotedDevice?.close() }
            onError("Target lens ${lens.identityKey} is already active", 0)
            return
        }

        val maxImages = DualCameraBufferPolicy.candidateMaxImages(
            width = yuvWidth,
            height = yuvHeight,
            isConcurrentOverlap = true,
            isPromotedFromPrewarm = promotedDevice != null
        )
        val switchTrace = SwitchTraceSession(
            switchId = SwitchTraceSession.nextId(),
            fromLensKey = currentIdentity ?: "unknown",
            toLensKey = lens.identityKey,
            width = yuvWidth,
            height = yuvHeight,
            fps = targetFps,
            promotedFromPrewarm = promotedDevice != null
        ).also { it.markSwitchRequested() }
        val candidateDefaultAperture = queryDefaultAperture(lens)
        val readinessGate = CandidateReadinessGate(
            targetLensKey = lens.identityKey,
            prewarmedSeed = promoted3A
        )
        val newReader = ImageReader.newInstance(yuvWidth, yuvHeight, ImageFormat.YUV_420_888, maxImages)
        val newThread = HandlerThread("ProCamCam2YuvVideo", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
        val newHandler = Handler(newThread.looper)
        val newExecutor = Executor { cmd -> newHandler.post(cmd) }
        val newImageThread = HandlerThread("ProCamCam2YuvIngest", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
        val newImageHandler = Handler(newImageThread.looper)
        val newClosedSignal = CompletableDeferred<Unit>()
        val candidateTimingRing = PerLensTimingRing(16)
        val candidateColorTransform = java.util.concurrent.atomic.AtomicReference<ColorSpaceTransform?>(null)
        promoted3A?.let { s ->
            candidateTimingRing.record(
                sensorTsNs = s.sensorTimestampNs,
                expNs = s.exposureTimeNs,
                rollingShutterSkewNs = s.rollingShutterSkewNs,
                iso = s.iso,
                redGain = s.wbRedGain,
                greenGain = s.wbGreenGain,
                blueGain = s.wbBlueGain
            )
        }

        val committed = java.util.concurrent.atomic.AtomicBoolean(false)
        val failed = java.util.concurrent.atomic.AtomicBoolean(false)
        val firstFrameFlag = java.util.concurrent.atomic.AtomicBoolean(false)
        val candidateWarmed = java.util.concurrent.atomic.AtomicBoolean(false)
        val candidateDevice = java.util.concurrent.atomic.AtomicReference<CameraDevice?>(null)
        val candidateSession = java.util.concurrent.atomic.AtomicReference<CameraCaptureSession?>(null)
        val candidateCallbackRef = java.util.concurrent.atomic.AtomicReference<CameraCaptureSession.CaptureCallback?>(null)
        val watchdogRunnable = java.util.concurrent.atomic.AtomicReference<Runnable?>(null)

        fun isCandidateStillCurrent(): Boolean =
            !failed.get() && overlappedSwitchGeneration.get() == switchToken

        fun clearWatchdog() {
            watchdogRunnable.getAndSet(null)?.let { newHandler.removeCallbacks(it) }
        }

        fun cleanupCandidate(closeDevice: Boolean = true) {
            clearWatchdog()
            synchronized(sessionLock) {
                if (candidateAbortAction != null && overlappedSwitchGeneration.get() == switchToken) {
                    candidateAbortAction = null
                }
            }
            newReader.setOnImageAvailableListener(null, newImageHandler)
            runCatching {
                candidateSession.getAndSet(null)?.let { s ->
                    runCatching { s.stopRepeating() }
                    runCatching { s.close() }
                }
            }
            runCatching { newReader.close() }
            if (closeDevice) {
                runCatching { candidateDevice.getAndSet(null)?.close() }
            }
            promotedCleanup?.closeAsync()
            runCatching { newImageThread.quitSafely() }
            runCatching { newThread.quitSafely() }
        }

        fun failCandidate(message: String, code: Int, cancelled: Boolean = false) {
            if (committed.get() || !failed.compareAndSet(false, true)) return
            switchTrace.markFailed(message)
            overlappedSwitchCoordinator.cancelOrFail(coordGen, message, cancelled = cancelled)
            cleanupCandidate(closeDevice = true)
            onError(message, code)
        }

        val abortFn: () -> Unit = {
            failCandidate("Overlapped switch cancelled for ${lens.identityKey}", 0, cancelled = true)
        }
        synchronized(sessionLock) {
            candidateAbortAction = abortFn
        }

        fun releasePreviousResourcesAsync(
            oldSessions: List<CameraCaptureSession>,
            oldDevice: CameraDevice?,
            oldStandbyDevice: CameraDevice?,
            oldReader: ImageReader?,
            oldStandbyReader: ImageReader?,
            oldJpegReader: ImageReader?,
            oldStandbyJpegReader: ImageReader?,
            oldThread: HandlerThread?,
            oldStandbyThread: HandlerThread?,
            oldImageThread: HandlerThread?,
            oldStandbyImageThread: HandlerThread?
        ) {
            Thread({
                oldSessions.forEach { s ->
                    runCatching { s.stopRepeating() }
                    runCatching { s.close() }
                }
                runCatching { oldDevice?.close() }
                runCatching { oldStandbyDevice?.close() }
                runCatching { oldReader?.close() }
                runCatching { oldStandbyReader?.close() }
                runCatching { oldJpegReader?.close() }
                runCatching { oldStandbyJpegReader?.close() }
                runCatching { oldStandbyImageThread?.quitSafely() }
                runCatching { oldImageThread?.quitSafely() }
                runCatching { oldStandbyThread?.quitSafely() }
                runCatching { oldThread?.quitSafely() }
                overlappedSwitchCoordinator.markOldLensReleased(coordGen)
                switchTrace.markOutgoingReleased()
                Log.i(yuvTag, "Overlapped switch released previous camera after handoff -> ${lens.identityKey}")
            }, "ProCamCam2OldClose").apply {
                isDaemon = true
                start()
            }
        }

        newReader.setOnImageAvailableListener({ rdr ->
            val img = rdr.acquireLatestImage() ?: return@setOnImageAvailableListener
            if (!committed.get()) {
                if (!isCandidateStillCurrent()) {
                    img.close()
                    return@setOnImageAvailableListener
                }
                val frameCandidate = OverlappedFrameCandidate(
                    width = img.width,
                    height = img.height,
                    timestampNs = img.timestamp,
                    planeCount = img.planes.size
                )
                if (!OverlappedLensSwitchCoordinator.isValidFrame(frameCandidate)) {
                    img.close()
                    return@setOnImageAvailableListener
                }
                val nowEvalNs = System.nanoTime()
                if (readinessGate.onValidYuvFrame(nowEvalNs)) {
                    switchTrace.markFirstValidYuvFrame(frameCandidate.width, frameCandidate.height, frameCandidate.timestampNs)
                }
                if (candidateWarmed.compareAndSet(false, true)) {
                    onCandidateWarmed?.invoke()
                }
                // Stage B readiness gate: keep the outgoing preview uninterrupted until BOTH
                // (1) the unified zoom curve reaches the handoff crossing AND
                // (2) consecutive candidate CaptureResult + YUV frames satisfy AE/AWB readiness
                //     (or the bounded fallback timeout completes cleanly).
                if (readyToCommitGate != null && !readyToCommitGate()) {
                    img.close()
                    return@setOnImageAvailableListener
                }
                val readinessDecision = readinessGate.evaluate(nowEvalNs)
                if (!readinessDecision.isReady) {
                    img.close()
                    return@setOnImageAvailableListener
                }
                when (overlappedSwitchCoordinator.tryCommitOnValidFrame(coordGen, frameCandidate)) {
                    OverlappedCommitDecision.IgnoreInvalidFrame -> {
                        img.close()
                        return@setOnImageAvailableListener
                    }
                    OverlappedCommitDecision.DropStale -> {
                        img.close()
                        failCandidate("Stale overlapped frame for ${lens.identityKey}", 0, cancelled = true)
                        return@setOnImageAvailableListener
                    }
                    is OverlappedCommitDecision.Commit -> {
                        val readyDevice = candidateDevice.get()
                        val readySession = candidateSession.get()
                        if (readyDevice == null || readySession == null || !isCandidateStillCurrent()) {
                            img.close()
                            failCandidate("Overlapped candidate vanished before commit (${lens.identityKey})", 0)
                            return@setOnImageAvailableListener
                        }
                        if (!committed.compareAndSet(false, true)) {
                            img.close()
                            return@setOnImageAvailableListener
                        }
                        clearWatchdog()
                        synchronized(sessionLock) {
                            if (candidateAbortAction === abortFn) candidateAbortAction = null
                        }

                        val oldSessions: List<CameraCaptureSession>
                        val oldDevice: CameraDevice?
                        val oldStandbyDevice: CameraDevice?
                        val oldReader: ImageReader?
                        val oldStandbyReader: ImageReader?
                        val oldJpegReader: ImageReader?
                        val oldStandbyJpegReader: ImageReader?
                        val oldThread: HandlerThread?
                        val oldStandbyThread: HandlerThread?
                        val oldImageThread: HandlerThread?
                        val oldStandbyImageThread: HandlerThread?
                        val safeWarmZoom = initialZoomRatio.takeIf { it.isFinite() && it >= 1.0f } ?: 1.0f
                        val desiredZoom = targetZoomProvider?.invoke()
                            ?.takeIf { it.isFinite() && it >= 1.0f }
                            ?: safeWarmZoom
                        val scaleComp = if (useGpuZoomBridge) 1.0f else (desiredZoom / safeWarmZoom).coerceIn(0.90f, 1.12f)
                        val fromTimingSnapshot = PerLensTimingRing(16)
                        // Snapshot outgoing lens 3A state BEFORE sessionLock swaps yuvLens & timing ring.
                        val from3ASnapshot = snapshotActive3AState()

                        synchronized(sessionLock) {
                            oldSessions = listOfNotNull(yuvSession, yuvPrimarySession, yuvStandbySession).distinct()
                            oldDevice = yuvDevice
                            oldStandbyDevice = yuvStandbyDevice
                            oldReader = yuvReader
                            oldStandbyReader = yuvStandbyReader
                            oldJpegReader = yuvJpegReader
                            oldStandbyJpegReader = yuvStandbyJpegReader
                            oldThread = yuvThread
                            oldStandbyThread = yuvStandbyThread
                            oldImageThread = yuvImageThread
                            oldStandbyImageThread = yuvStandbyImageThread

                            // Snapshot outgoing lens exposure & WB BEFORE swapping so the GPU
                            // shader eliminates brightness/color flash across UW <-> Main.
                            fromTimingSnapshot.replaceFrom(primaryTimingRing)
                            // Swap timing ring contents to the candidate's already-warmed metadata.
                            primaryTimingRing.replaceFrom(candidateTimingRing)
                            standbyTimingRing.clear()
                            lastCapturedExposureTimeNs = candidateTimingRing.lastExposureTimeNs
                            lastCapturedRollingShutterSkewNs = candidateTimingRing.lastRollingShutterSkewNs
                            candidateColorTransform.get()?.let { lastPrimaryColorTransform = it }
                            standbyMetadataFrameCounter = 0L
                            lastOisRejectionDetail = null
                            lastOisTelemetry = OisRuntimeTelemetry()
                            timingMatchCount = candidateTimingRing.matchCount
                            timingFallbackCount = candidateTimingRing.fallbackCount

                            yuvThread = newThread
                            yuvHandler = newHandler
                            yuvImageThread = newImageThread
                            yuvImageHandler = newImageHandler
                            yuvStandbyImageThread = null
                            yuvStandbyImageHandler = null
                            yuvImageThreadTid = -1
                            yuvStandbyImageThreadTid = -1
                            yuvStandbyThreadTid = -1
                            yuvDevice = readyDevice
                            yuvActiveDevice = readyDevice
                            yuvStandbyDevice = null
                            yuvSession = readySession
                            yuvPrimarySession = readySession
                            yuvStandbySession = null
                            yuvOpenCameraId = openCameraId
                            yuvDeviceClosedSignal = newClosedSignal
                            yuvReader = newReader
                            yuvStandbyReader = null
                            yuvJpegReader = null
                            yuvStandbyJpegReader = null
                            yuvPreviewSurface = null
                            yuvStandbyPreviewSurface = null
                            yuvLens = lens
                            yuvStandbyLens = null
                            yuvStandbyUsesSeparateDevice = false
                            yuvStandbyFirstFrameReceived = false
                            activeYuvInputIdentity = lens.identityKey
                            yuvPrimaryRotHint = rotHint
                            activeYuvRotHint = rotHint
                            yuvPrimaryVideoLensKey = lensVideoKey
                            yuvPrimaryMaxAeRegions = maxAe
                            yuvPrimaryHwMaxZoom = maxZoom
                            yuvTargetFps = targetFps
                            yuvFirstFrameNotified = true
                            nativeYuvIncludeYuvInRepeatingRequest = true
                            nativeYuvUseRecordTemplate = true
                            nativeYuvVideoStabilizationEnabled = videoStabilizationEnabled
                            nativeYuvEisPlusActive = eisPlusActive
                            lastNativeDisplayRotationDegrees = displayRotationDegrees
                            lastLoggedStabKey = ""
                            lastNativeEvIndex = evIndex
                            lastNativeTorchOn = torchOn
                            lastNativeAwbLock = awbLock
                            lastNativeZoomRatio = if (useGpuZoomBridge) safeWarmZoom else desiredZoom
                            lastPrimaryAppliedZoomRatio = safeWarmZoom
                            lastPrimaryAppliedEvIndex = evIndex
                            lastPrimaryAppliedTorch = torchOn
                            lastPrimaryAppliedStabEnabled = videoStabilizationEnabled
                            lastPrimaryAppliedEisPlusActive = eisPlusActive
                            lastPrimaryRenderedZoomRatio = safeWarmZoom
                            candidateCallbackRef.get()?.let { cb ->
                                activeRepeatingCaptureCallback = cb
                                primaryRepeatingCallback = cb
                            }
                            activeYuvPipeline = pipeline
                        }
                        onOisTelemetryUpdated?.invoke(lastOisTelemetry)
                        pipeline.maxAeRegionsForAutoMetering = maxAe
                        // Atomically switch pipeline identity, calibration, exposure/WB trim,
                        // and frame-1 FOV compensation right before submitting frame #1.
                        val to3ASnapshot = readinessDecision.latest3A?.takeIf {
                            it.rawExposureProduct > 1e-7
                        } ?: promoted3A?.takeIf { it.isFresh(System.nanoTime()) } ?: run {
                            if (candidateTimingRing.lastExposureTimeNs > 0L && candidateTimingRing.lastIso > 0) {
                                Prewarmed3AState(
                                    lensKey = lens.identityKey,
                                    cameraId = lens.cameraId,
                                    physicalId = lens.physicalId,
                                    sensorTimestampNs = candidateTimingRing.lastSensorTimestampNs,
                                    captureWallNs = System.nanoTime(),
                                    exposureTimeNs = candidateTimingRing.lastExposureTimeNs,
                                    rollingShutterSkewNs = candidateTimingRing.lastRollingShutterSkewNs,
                                    iso = candidateTimingRing.lastIso,
                                    aperture = candidateDefaultAperture,
                                    aeState = readinessDecision.aeState,
                                    awbState = readinessDecision.awbState,
                                    wbRedGain = candidateTimingRing.lastWbRed,
                                    wbGreenGain = candidateTimingRing.lastWbGreen,
                                    wbBlueGain = candidateTimingRing.lastWbBlue,
                                    colorTransformMatrix = Prewarmed3AState.extractMatrix(candidateColorTransform.get()),
                                    sampleCount = candidateTimingRing.matchCount.coerceAtLeast(1L)
                                )
                            } else null
                        }
                        val evDeltaForTrace = CrossLens3AMatcher.evDeltaStops(from3ASnapshot, to3ASnapshot)
                        switchTrace.markStableReady(readinessDecision, evDeltaForTrace)
                        pipeline.attachSwitchTrace(switchTrace)
                        if (from3ASnapshot != null && to3ASnapshot != null) {
                            val trim = CrossLens3AMatcher.computeTransitionTrim(from3ASnapshot, to3ASnapshot)
                            Log.i(
                                yuvTag,
                                "[3A_PREWARM] HANDOFF promoted=${promotedDevice != null} ready=${readinessDecision.status.label} " +
                                    "evDelta=${"%.2f".format(Locale.US, trim.evDeltaStops)}st " +
                                    "gainTrim=${"%.3f".format(Locale.US, trim.gainOffset)} " +
                                    "rgbTrim=(${"%.3f".format(Locale.US, trim.redTrim)},${"%.3f".format(Locale.US, trim.greenTrim)},${"%.3f".format(Locale.US, trim.blueTrim)}) " +
                                    "apNorm=${trim.usedApertureNormalization}"
                            )
                        }
                        if (onCommitWith3AMetadata != null) {
                            onCommitWith3AMetadata.invoke(
                                fromTimingSnapshot,
                                candidateTimingRing,
                                desiredZoom,
                                scaleComp,
                                from3ASnapshot,
                                to3ASnapshot
                            )
                        } else if (onCommitWithMetadata != null) {
                            onCommitWithMetadata.invoke(
                                fromTimingSnapshot,
                                candidateTimingRing,
                                desiredZoom,
                                scaleComp
                            )
                        } else {
                            onSessionReadyBeforeFirstFrame?.invoke()
                        }
                        if (!useGpuZoomBridge && kotlin.math.abs(desiredZoom - safeWarmZoom) > 0.004f) {
                            newHandler.post { runCatching { applyNativeZoom(desiredZoom) } }
                        }
                        firstFrameFlag.set(true)
                        val imgTs = img.timestamp
                        val expNs = candidateTimingRing.lookupExposureTimeNs(imgTs)
                            .takeIf { it > 0L } ?: candidateTimingRing.lastExposureTimeNs
                        val skewNs = candidateTimingRing.lookupRollingShutterSkewNs(imgTs)
                            .takeIf { it > 0L } ?: 0L
                        val hwZoom = candidateTimingRing.lookupRenderedZoomRatio(imgTs)
                            .takeIf { it >= 1.0f } ?: safeWarmZoom
                        pipeline.submitYuvImage(
                            img,
                            rotHint,
                            exposureTimeNs = expNs,
                            rollingShutterSkewNs = skewNs,
                            sourceLensKey = lensVideoKey,
                            renderedZoomRatio = hwZoom
                        )
                        onFirstFrame()
                        // Immediately release the previous lens strictly after valid handoff.
                        releasePreviousResourcesAsync(
                            oldSessions = oldSessions,
                            oldDevice = oldDevice,
                            oldStandbyDevice = oldStandbyDevice,
                            oldReader = oldReader,
                            oldStandbyReader = oldStandbyReader,
                            oldJpegReader = oldJpegReader,
                            oldStandbyJpegReader = oldStandbyJpegReader,
                            oldThread = oldThread,
                            oldStandbyThread = oldStandbyThread,
                            oldImageThread = oldImageThread,
                            oldStandbyImageThread = oldStandbyImageThread
                        )
                        return@setOnImageAvailableListener
                    }
                }
            }

            val isActive = committed.get() && activeYuvInputIdentity == lens.identityKey
            val pipe = activeYuvPipeline
            if (isActive && pipe != null) {
                val imgTs = img.timestamp
                pipe.submitYuvImage(
                    img,
                    rotHint,
                    exposureTimeNs = lookupExposureTimeNs(imgTs, isStandby = false),
                    rollingShutterSkewNs = lookupRollingShutterSkewNs(imgTs, isStandby = false),
                    sourceLensKey = lensVideoKey,
                    renderedZoomRatio = lookupRenderedZoomRatio(imgTs, isStandby = false)
                )
            } else {
                img.close()
            }
        }, newImageHandler)

        try {
            Log.i(
                yuvTag,
                "On-demand overlapped Camera2 open: targetOpenId=$openCameraId phys=${lens.physicalId} " +
                    "yuv=${yuvWidth}x${yuvHeight}@${targetFps}fps (keeping outgoing lens live until frame #1)"
            )
            val openCallback = object : CameraDevice.StateCallback() {
                    override fun onClosed(device: CameraDevice) {
                        newClosedSignal.complete(Unit)
                    }

                    override fun onOpened(device: CameraDevice) {
                        candidateDevice.set(device)
                        if (!isCandidateStillCurrent()) {
                            runCatching { device.close() }
                            newClosedSignal.complete(Unit)
                            return
                        }
                        switchTrace.markCandidateOpened(reusedPrewarmedDevice = promotedDevice != null)
                        val sessionCb = object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(session: CameraCaptureSession) {
                                candidateSession.set(session)
                                if (!isCandidateStillCurrent()) {
                                    failCandidate("Overlapped switch superseded during configure (${lens.identityKey})", 0, cancelled = true)
                                    return
                                }
                                switchTrace.markSessionConfigured(maxImages)
                                overlappedSwitchCoordinator.markTargetSessionConfigured(coordGen)
                                try {
                                    val req = createCaptureRequestForLens(
                                        device,
                                        lens,
                                        CameraDevice.TEMPLATE_RECORD
                                    ).apply {
                                        addTarget(newReader.surface)
                                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                                        set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evIndex)
                                        afRegion?.let { set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(it)) }
                                        when {
                                            aeRegion != null -> set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(aeRegion))
                                            autoAeRegions != null && autoAeRegions.isNotEmpty() ->
                                                set(CaptureRequest.CONTROL_AE_REGIONS, autoAeRegions)
                                        }
                                        applyVideoRecordRequestOptions(
                                            this,
                                            lens,
                                            targetFps,
                                            isHighRes = yuvWidth >= 3200 || yuvHeight >= 1800,
                                            logMismatch = true
                                        )
                                        set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                                        set(CaptureRequest.CONTROL_AWB_LOCK, awbLock)
                                        applyStabilizationToRequest(
                                            builder = this,
                                            device = device,
                                            lens = lens,
                                            isVideoMode = true,
                                            stabilizationEnabled = videoStabilizationEnabled || eisPlusActive,
                                            eisPlusActive = eisPlusActive
                                        )
                                        applyZoomToRequest(this, lens, initialZoomRatio)
                                        set(
                                            CaptureRequest.FLASH_MODE,
                                            if (torchOn) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
                                        )
                                    }
                                    val repeatingCallback = buildRepeatingCaptureCallback(
                                        lens = lens,
                                        useRecordTemplate = true,
                                        targetFps = targetFps,
                                        requestedPhysicalId = if (usePhysicalRouting) lens.physicalId else null,
                                        eisPlusActiveProvider = {
                                            if (committed.get()) {
                                                synchronized(sessionLock) { nativeYuvEisPlusActive }
                                            } else {
                                                eisPlusActive
                                            }
                                        },
                                        onActivePhysicalId = { physicalId ->
                                            if (committed.get()) onActivePhysicalId(physicalId)
                                        },
                                        candidateTimingRing = candidateTimingRing,
                                        isCandidateCommitted = { committed.get() },
                                        onCandidateColorTransform = { ccm -> candidateColorTransform.set(ccm) },
                                        candidateDefaultAperture = candidateDefaultAperture,
                                        onCandidate3AResult = { snap3A ->
                                            val (isFirst, newlyAe, newlyAwb) = readinessGate.onCaptureResult(snap3A)
                                            if (isFirst) {
                                                switchTrace.markFirstCaptureResult(
                                                    aeState = snap3A.aeState,
                                                    awbState = snap3A.awbState,
                                                    expNs = snap3A.exposureTimeNs,
                                                    iso = snap3A.iso
                                                )
                                            }
                                            if (newlyAe) {
                                                switchTrace.markAeConverged(snap3A.aeState, snap3A.sampleCount.toInt())
                                            }
                                            if (newlyAwb) {
                                                switchTrace.markAwbConverged(snap3A.awbState, snap3A.sampleCount.toInt())
                                            }
                                        }
                                    )
                                    candidateCallbackRef.set(repeatingCallback)
                                    val timeoutTask = Runnable {
                                        failCandidate(
                                            "Overlapped target ${lens.identityKey} timed out waiting for first valid frame",
                                            0
                                        )
                                    }
                                    watchdogRunnable.set(timeoutTask)
                                    newHandler.postDelayed(
                                        timeoutTask,
                                        OverlappedLensSwitchCoordinator.OVERLAPPED_FIRST_FRAME_TIMEOUT_MS
                                    )
                                    session.setRepeatingRequest(req.build(), repeatingCallback, newHandler)
                                    promotedCleanup?.closeAsync()
                                    onStarted()
                                } catch (t: Throwable) {
                                    Log.e(yuvTag, "Overlapped repeating request failed (${lens.identityKey})", t)
                                    failCandidate(t.localizedMessage ?: "Overlapped repeating request failed", 0)
                                }
                            }

                            override fun onConfigureFailed(session: CameraCaptureSession) {
                                failCandidate("Overlapped configureFailed for ${lens.identityKey}", 0)
                            }
                        }

                        try {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                                val outputCfg = OutputConfiguration(newReader.surface).apply {
                                    if (usePhysicalRouting && lens.physicalId != null) {
                                        setPhysicalCameraId(lens.physicalId)
                                    }
                                }
                                device.createCaptureSession(
                                    SessionConfiguration(
                                        SessionConfiguration.SESSION_REGULAR,
                                        listOf(outputCfg),
                                        newExecutor,
                                        sessionCb
                                    )
                                )
                            } else {
                                @Suppress("DEPRECATION")
                                device.createCaptureSession(listOf(newReader.surface), sessionCb, newHandler)
                            }
                        } catch (t: Throwable) {
                            failCandidate(t.localizedMessage ?: "Overlapped createCaptureSession failed", 0)
                        }
                    }

                    override fun onDisconnected(device: CameraDevice) {
                        candidateDevice.set(device)
                        if (!committed.get()) {
                            failCandidate("Overlapped device disconnected ($openCameraId)", 0)
                            newClosedSignal.complete(Unit)
                        } else {
                            val isCurrent = synchronized(sessionLock) { yuvThread === newThread }
                            if (isCurrent) {
                                stopNativeYuvVideoSession()
                            } else {
                                runCatching { device.close() }
                                newClosedSignal.complete(Unit)
                            }
                        }
                    }

                    override fun onError(device: CameraDevice, error: Int) {
                        candidateDevice.set(device)
                        if (!committed.get()) {
                            failCandidate("Overlapped openCamera error=$error ($openCameraId)", error)
                            newClosedSignal.complete(Unit)
                        } else {
                            val isCurrent = synchronized(sessionLock) { yuvThread === newThread }
                            if (isCurrent) {
                                lastNativeOpenErrorCode = error
                                stopNativeYuvVideoSession()
                            } else {
                                runCatching { device.close() }
                                newClosedSignal.complete(Unit)
                            }
                        }
                    }
                }
            if (promotedDevice != null) {
                Log.i(
                    yuvTag,
                    "[3A_PREWARM] PROMOTE openId=$openCameraId lens=${lens.identityKey} " +
                        "samples=${promoted3A?.sampleCount ?: 0} ev100=${"%.2f".format(Locale.US, promoted3A?.ev100 ?: Double.NaN)}"
                )
                newHandler.post { openCallback.onOpened(promotedDevice) }
            } else {
                cameraManager.openCamera(openCameraId, openCallback, newHandler)
            }
        } catch (t: Throwable) {
            failCandidate(t.localizedMessage ?: "Overlapped openCamera threw", 0)
        }
    }

    private data class Tuple7<A, B, C, D, E, F, G>(
        val first: A,
        val second: B,
        val third: C,
        val fourth: D,
        val fifth: E,
        val sixth: F,
        val seventh: G
    )

    /**
     * Stops any active native Camera2 YUV session and awaits [CameraDevice.StateCallback.onClosed]
     * (bounded by [timeoutMs]) so a subsequent `openCamera` on the same ID won't hit
     * `ERROR_CAMERA_IN_USE` or stall the HAL. Must NOT be called on the main UI thread.
     */
    suspend fun stopNativeYuvVideoSessionAndAwaitClose(timeoutMs: Long = 800L) {
        val pendingClose = synchronized(sessionLock) {
            if (yuvDevice != null) yuvDeviceClosedSignal else null
        }
        stopNativeYuvVideoSession()
        if (pendingClose != null) {
            withTimeoutOrNull(timeoutMs) {
                pendingClose.await()
            }
        }
    }

    fun startNativeYuvVideoSession(
        lens: DetectedLensInfo,
        previewSurface: Surface?,
        standbyPreviewSurface: Surface? = null,
        yuvWidth: Int,
        yuvHeight: Int,
        targetFps: Int,
        displayRotationDegrees: Int,
        pipeline: CustomVideoPipeline?,
        includeYuvOutput: Boolean = true,
        includeStandbyYuvOutput: Boolean = includeYuvOutput,
        includeJpegOutput: Boolean = true,
        includeYuvInRepeatingRequest: Boolean = true,
        useRecordTemplate: Boolean = true,
        videoStabilizationEnabled: Boolean = false,
        eisPlusActive: Boolean = false,
        initialZoomRatio: Float = 1.0f,
        initialEvIndex: Int = 0,
        initialTorchOn: Boolean = false,
        initialAwbLock: Boolean = false,
        onSessionReadyBeforeFirstFrame: (() -> Unit)? = null,
        standbyLens: DetectedLensInfo? = null,
        standbyYuvWidth: Int? = null,
        standbyYuvHeight: Int? = null,
        onStandbyReady: (() -> Unit)? = null,
        onStandbyError: ((String) -> Unit)? = null,
        onActivePhysicalId: (String) -> Unit,
        onFirstFrame: (() -> Unit)? = null,
        onYuvImage: ((Image, Int) -> Unit)? = null,
        onStarted: () -> Unit,
        onError: (String) -> Unit
    ) {
        stopNativeYuvVideoSession()
        lastNativeSessionFailureDetails = null
        lastNativeOpenErrorCode = 0

        val standbyOpenId = standbyLens?.let { candidate ->
            if (candidate.physicalId != null && candidate.isStandalonePublic) candidate.physicalId
            else candidate.cameraId
        }
        val sameLogicalPhysicalPair = standbyLens?.let { candidate ->
            candidate.cameraId == lens.cameraId &&
                (lens.physicalId != null || candidate.physicalId != null) &&
                candidate.identityKey != lens.identityKey &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                runCatching {
                    val parent = cameraManager.getCameraCharacteristics(lens.cameraId)
                    val physicalIds = parent.physicalCameraIds
                    parent.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                        ?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA) == true &&
                        (lens.physicalId == null || lens.physicalId in physicalIds) &&
                        (candidate.physicalId == null || candidate.physicalId in physicalIds)
                }.getOrDefault(false)
        } == true
        // When both sensors are children of the same logical camera, keep the logical parent
        // device open and route each preview/YUV/JPEG output to its physical camera ID.
        val openCameraId = if (sameLogicalPhysicalPair) lens.cameraId
            else if (lens.physicalId != null && lens.isStandalonePublic) lens.physicalId
            else lens.cameraId
        val usePhysicalRouting = lens.physicalId != null &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            (!lens.isStandalonePublic || sameLogicalPhysicalPair)
        // Oppo-style persistent dual-device mode: try any independently addressable rear
        // camera pair. CameraManager's concurrent list is advisory; vendor HALs may still
        // support a pair omitted from that list. A rejected standby open never tears down primary.
        val distinctPublicPair = standbyLens != null && standbyOpenId != null &&
            standbyOpenId != openCameraId && !sameLogicalPhysicalPair
        val hasStandbyOutputTarget = (includeYuvOutput && includeStandbyYuvOutput) ||
            standbyPreviewSurface?.isValid == true
        val requestedStandby = standbyLens?.takeIf { candidate ->
            (sameLogicalPhysicalPair ||
                (distinctPublicPair && (candidate.physicalId == null || candidate.isStandalonePublic))) &&
                candidate.identityKey != lens.identityKey &&
                !candidate.isFront &&
                (standbyYuvWidth ?: 0) >= 2 &&
                (standbyYuvHeight ?: 0) >= 2 &&
                hasStandbyOutputTarget
        }
        val standbyUsesSeparateDevice = requestedStandby != null && !sameLogicalPhysicalPair
        if (standbyLens != null && requestedStandby == null) {
            Log.i(yuvTag, "Instant YUV input unavailable for " + lens.identityKey + " + " + standbyLens.identityKey)
        }

        val thread = HandlerThread("ProCamCam2YuvVideo", Process.THREAD_PRIORITY_DISPLAY)
        thread.start()
        val handler = Handler(thread.looper)
        val executor = Executor { cmd -> handler.post(cmd) }

        val chars = runCatching {
            cameraManager.getCameraCharacteristics(if (usePhysicalRouting) lens.physicalId!! else openCameraId)
        }.getOrNull()
        val sensorOrientation = chars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val rotHint = computeJpegOrientation(sensorOrientation, displayRotationDegrees, lens.isFront)
        lastNativeDisplayRotationDegrees = displayRotationDegrees
        val standbyOrientation = requestedStandby?.let(::getSensorOrientation)
        val standbyRotation = standbyOrientation?.let { orientation ->
            computeJpegOrientation(orientation, displayRotationDegrees, requireNotNull(requestedStandby).isFront)
        } ?: 0
        // Each native preview surface has its own sensor transform; YUV frames keep their
        // own rotation hint. Different rear sensor mounting orientations are supported.
        val effectiveStandby = requestedStandby

        val reader = if (includeYuvOutput) {
            val maxImages = if (yuvWidth >= 3200 || yuvHeight >= 1800) 6 else 5
            ImageReader.newInstance(yuvWidth, yuvHeight, ImageFormat.YUV_420_888, maxImages)
        } else null
        val standbyReader = if (includeYuvOutput && includeStandbyYuvOutput && effectiveStandby != null) {
            val sw = requireNotNull(standbyYuvWidth)
            val sh = requireNotNull(standbyYuvHeight)
            // Match primary 4K buffer depth (6) so switching onto the standby 4K sensor never
            // starves HAL/plane-packing/GPU under load; keep 1080p compact at 4.
            val standbyMaxImages = if (sw >= 3200 || sh >= 1800) 6 else 4
            ImageReader.newInstance(sw, sh, ImageFormat.YUV_420_888, standbyMaxImages)
        } else null
        val jpegReader = if (includeJpegOutput) {
            val jSize = lens.maxJpegSize ?: Size(yuvWidth, yuvHeight)
            ImageReader.newInstance(jSize.width, jSize.height, ImageFormat.JPEG, 2)
        } else null
        val standbyJpegReader = if (includeJpegOutput && effectiveStandby != null) {
            val size = effectiveStandby.maxJpegSize ?: Size(
                requireNotNull(standbyYuvWidth),
                requireNotNull(standbyYuvHeight)
            )
            ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2)
        } else null
        // Plane packing copies several megabytes per frame. Keep it off the Camera2
        // session Handler and dynamically swap URGENT_DISPLAY priority onto whichever
        // sensor is actively feeding the 4K pipeline.
        val imageThread = if (reader != null) {
            HandlerThread("ProCamCam2YuvIngest", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
        } else null
        val imageHandler = imageThread?.let { Handler(it.looper) }
        // Isolate standby ImageReader & JPEG wakeups onto a default-priority thread while idle;
        // switchActiveYuvInput promotes it to URGENT_DISPLAY the instant it becomes active.
        val standbyImageThread = if (standbyReader != null || standbyJpegReader != null) {
            HandlerThread("ProCamCam2StandbyIngest", Process.THREAD_PRIORITY_DEFAULT).apply { start() }
        } else null
        val standbyImageHandler = standbyImageThread?.let { Handler(it.looper) }

        val primaryLensVideoKey = PortraitMaskMath.videoLensKey(lens.cameraId, lens.physicalId, lens.isFront)
        val standbyLensVideoKey = effectiveStandby?.let {
            PortraitMaskMath.videoLensKey(it.cameraId, it.physicalId, it.isFront)
        } ?: ""
        val standbyChars = effectiveStandby?.let(::getCharacteristicsForLens)
        val primaryMaxAe = chars?.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
        val standbyMaxAe = standbyChars?.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
        val primaryMaxZoom = chars?.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)
            ?.coerceAtLeast(1.0f) ?: 10.0f
        val standbyMaxZoom = standbyChars?.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)
            ?.coerceAtLeast(1.0f) ?: 10.0f

        synchronized(sessionLock) {
            yuvThread = thread
            yuvHandler = handler
            yuvImageThread = imageThread
            yuvImageHandler = imageHandler
            yuvStandbyImageThread = standbyImageThread
            yuvStandbyImageHandler = standbyImageHandler
            yuvImageThreadTid = -1
            yuvStandbyImageThreadTid = -1
            yuvPrimaryMaxAeRegions = primaryMaxAe
            yuvStandbyMaxAeRegions = standbyMaxAe
            yuvPrimaryVideoLensKey = primaryLensVideoKey
            yuvStandbyVideoLensKey = standbyLensVideoKey
            yuvPrimaryHwMaxZoom = primaryMaxZoom
            yuvStandbyHwMaxZoom = standbyMaxZoom
            yuvReader = reader
            yuvStandbyReader = standbyReader
            yuvJpegReader = jpegReader
            yuvStandbyJpegReader = standbyJpegReader
            yuvStandbyUsesSeparateDevice = standbyUsesSeparateDevice && effectiveStandby != null
            yuvStandbyFirstFrameReceived = false
            yuvStandbyDevice = null
            yuvStandbySession = null
            yuvPrimarySession = null
            yuvOpenCameraId = openCameraId
            yuvDeviceClosedSignal = CompletableDeferred()
            yuvPreviewSurface = previewSurface
            yuvStandbyPreviewSurface = standbyPreviewSurface?.takeIf { it.isValid }
            yuvTargetFps = targetFps
            yuvLens = lens
            yuvStandbyLens = effectiveStandby
            activeYuvInputIdentity = lens.identityKey
            yuvPrimaryRotHint = rotHint
            yuvStandbyRotHint = standbyRotation
            yuvFirstFrameNotified = false
            nativeYuvIncludeYuvInRepeatingRequest = includeYuvInRepeatingRequest
            nativeYuvUseRecordTemplate = useRecordTemplate
            nativeYuvVideoStabilizationEnabled = videoStabilizationEnabled
            nativeYuvEisPlusActive = eisPlusActive
            lastLoggedStabKey = ""
            lastNativeEvIndex = initialEvIndex
            lastNativeTorchOn = initialTorchOn
            lastNativeAwbLock = initialAwbLock
            lastNativeZoomRatio = initialZoomRatio
            lastPrimaryAppliedZoomRatio = initialZoomRatio
            lastStandbyAppliedZoomRatio = 1.0f
            lastPrimaryAppliedEvIndex = initialEvIndex
            lastStandbyAppliedEvIndex = 0
            lastPrimaryAppliedTorch = initialTorchOn
            lastStandbyAppliedTorch = false
            inactiveSyncScheduled = false
            pendingInactiveTargetGlobalZoom = null
            primaryRepeatingCallback = null
            standbyRepeatingCallback = null
            activeYuvRotHint = rotHint
            activeYuvPipeline = pipeline
            activeYuvFrameConsumer = onYuvImage
        }

        // Record exact Linux TIDs once each Looper is live so switchActiveYuvInput can swap
        // URGENT_DISPLAY priority between Main and Ultra-Wide ingest threads in microseconds.
        imageHandler?.post {
            val tid = Process.myTid()
            synchronized(sessionLock) {
                if (yuvImageThread === imageThread) {
                    yuvImageThreadTid = tid
                    val isStandbyActive = yuvStandbyLens != null &&
                        activeYuvInputIdentity == yuvStandbyLens?.identityKey
                    updateIngestThreadPrioritiesLocked(isStandbyActive)
                }
            }
        }
        standbyImageHandler?.post {
            val tid = Process.myTid()
            synchronized(sessionLock) {
                if (yuvStandbyImageThread === standbyImageThread) {
                    yuvStandbyImageThreadTid = tid
                    val isStandbyActive = yuvStandbyLens != null &&
                        activeYuvInputIdentity == yuvStandbyLens?.identityKey
                    updateIngestThreadPrioritiesLocked(isStandbyActive)
                }
            }
        }

        reader?.setOnImageAvailableListener({ rdr ->
            val img = rdr.acquireLatestImage() ?: return@setOnImageAvailableListener
            val selected = activeYuvInputIdentity == lens.identityKey
            val pipe = activeYuvPipeline
            if (selected) {
                val notifyFirst = synchronized(sessionLock) {
                    if (!yuvFirstFrameNotified) {
                        yuvFirstFrameNotified = true
                        true
                    } else false
                }
                if (notifyFirst) onFirstFrame?.invoke()
            }
            val yuvConsumer = activeYuvFrameConsumer
            if (selected && pipe != null) {
                val imgTs = img.timestamp
                if (!shouldSubmitInstantVideoHandoffFrame(lens.identityKey, imgTs, isStandby = false)) {
                    img.close()
                    return@setOnImageAvailableListener
                }
                pipe.submitYuvImage(
                    img,
                    rotHint,
                    exposureTimeNs = lookupExposureTimeNs(imgTs, isStandby = false),
                    rollingShutterSkewNs = lookupRollingShutterSkewNs(imgTs, isStandby = false),
                    sourceLensKey = primaryLensVideoKey,
                    renderedZoomRatio = lookupRenderedZoomRatio(imgTs, isStandby = false)
                )
            } else if (selected && yuvConsumer != null) {
                yuvConsumer(img, rotHint)
            } else {
                img.close()
            }
        }, imageHandler ?: handler)

        standbyReader?.setOnImageAvailableListener({ rdr ->
            val img = rdr.acquireLatestImage() ?: return@setOnImageAvailableListener
            val notifyReady = synchronized(sessionLock) {
                if (yuvStandbyReader === rdr && !yuvStandbyFirstFrameReceived) {
                    yuvStandbyFirstFrameReceived = true
                    true
                } else false
            }
            if (notifyReady) {
                Log.i(yuvTag, "Standby YUV first frame received: ${effectiveStandby?.identityKey}")
                onStandbyReady?.invoke()
            }
            val selected = effectiveStandby?.let { activeYuvInputIdentity == it.identityKey } == true
            val pipe = activeYuvPipeline
            if (selected && pipe != null) {
                val imgTs = img.timestamp
                if (!shouldSubmitInstantVideoHandoffFrame(effectiveStandby?.identityKey.orEmpty(), imgTs, isStandby = true)) {
                    img.close()
                    return@setOnImageAvailableListener
                }
                pipe.submitYuvImage(
                    img,
                    standbyRotation,
                    exposureTimeNs = lookupExposureTimeNs(imgTs, isStandby = true),
                    rollingShutterSkewNs = lookupRollingShutterSkewNs(imgTs, isStandby = true),
                    sourceLensKey = standbyLensVideoKey,
                    renderedZoomRatio = lookupRenderedZoomRatio(imgTs, isStandby = true)
                )
            } else {
                // Close immediately with zero 4K CPU copy; standby EIS+ stays warm via CaptureResult metadata!
                img.close()
            }
        }, standbyImageHandler ?: imageHandler ?: handler)

        fun consumeJpeg(rdr: ImageReader) {
            val img = rdr.acquireLatestImage() ?: return
            val cb = activeJpegCallback
            activeJpegCallback = null
            try {
                val buf = img.planes[0].buffer
                val bytes = ByteArray(buf.remaining())
                buf.get(bytes)
                val uri = saveRawJpegBytes(bytes, prefix = "IMG_")
                if (uri != null) cb?.invoke(Result.success(uri))
                else cb?.invoke(Result.failure(IllegalStateException("Failed saving photo to MediaStore")))
            } catch (t: Throwable) {
                cb?.invoke(Result.failure(t))
            } finally {
                img.close()
            }
        }
        jpegReader?.setOnImageAvailableListener({ rdr -> consumeJpeg(rdr) }, handler)
        standbyJpegReader?.setOnImageAvailableListener({ rdr -> consumeJpeg(rdr) }, standbyImageHandler ?: handler)

        val primarySessionStarted: () -> Unit = {
            onStarted()
            val standby = effectiveStandby
            val standbyYuv = standbyReader
            if (standby != null) {
                if (standbyUsesSeparateDevice) {
                    openConcurrentStandbySession(
                        lens = standby,
                        reader = standbyYuv,
                        jpegReader = standbyJpegReader,
                        previewSurface = standbyPreviewSurface,
                        targetFps = targetFps,
                        initialZoomRatio = initialZoomRatio,
                        useRecordTemplate = useRecordTemplate,
                        onReady = {
                            if (standbyYuv == null) {
                                synchronized(sessionLock) { yuvStandbyFirstFrameReceived = true }
                                onStandbyReady?.invoke()
                            }
                            Log.i(yuvTag, "Concurrent standby preview session is continuously streaming")
                        },
                        onError = { detail ->
                            Log.w(yuvTag, "Concurrent standby ${standby.identityKey} unavailable: $detail")
                            onStandbyError?.invoke(detail)
                        }
                    )
                } else if (standbyReader == null) {
                    synchronized(sessionLock) { yuvStandbyFirstFrameReceived = true }
                    onStandbyReady?.invoke()
                    Log.i(yuvTag, "Logical dual TextureView standby preview configured")
                } else {
                    Log.i(yuvTag, "Logical standby output configured; waiting for its first YUV frame")
                }
            }
        }

        val retryWithoutLogicalStandby: ((String) -> Unit)? =
            if (effectiveStandby != null && !standbyUsesSeparateDevice) {
                { reason ->
                    Log.w(yuvTag, "Retrying primary-only Camera2 session after dual logical standby rejected: $reason")
                    onStandbyError?.invoke(reason)
                    startNativeYuvVideoSession(
                        lens = lens,
                        previewSurface = previewSurface,
                        standbyPreviewSurface = null,
                        yuvWidth = yuvWidth,
                        yuvHeight = yuvHeight,
                        targetFps = targetFps,
                        displayRotationDegrees = displayRotationDegrees,
                        pipeline = pipeline,
                        includeYuvOutput = includeYuvOutput,
                        includeStandbyYuvOutput = false,
                        includeJpegOutput = includeJpegOutput,
                        includeYuvInRepeatingRequest = includeYuvInRepeatingRequest,
                        useRecordTemplate = useRecordTemplate,
                        videoStabilizationEnabled = videoStabilizationEnabled,
                        eisPlusActive = eisPlusActive,
                        initialZoomRatio = initialZoomRatio,
                        initialEvIndex = initialEvIndex,
                        initialTorchOn = initialTorchOn,
                        initialAwbLock = initialAwbLock,
                        onSessionReadyBeforeFirstFrame = onSessionReadyBeforeFirstFrame,
                        standbyLens = null,
                        standbyYuvWidth = null,
                        standbyYuvHeight = null,
                        onStandbyReady = null,
                        onStandbyError = null,
                        onActivePhysicalId = onActivePhysicalId,
                        onFirstFrame = onFirstFrame,
                        onYuvImage = onYuvImage,
                        onStarted = onStarted,
                        onError = onError
                    )
                }
            } else null

        Log.i(
            yuvTag,
            "Opening native Camera2 session: openId=$openCameraId physicalId=${lens.physicalId} " +
                "physicalRouting=$usePhysicalRouting preview=${previewSurface != null && previewSurface.isValid} " +
                "standby=${effectiveStandby?.identityKey ?: "none"} standbySeparate=$standbyUsesSeparateDevice " +
                "yuvEnabled=$includeYuvOutput yuv=${yuvWidth}x${yuvHeight} @ ${targetFps}fps " +
                "standbyYuv=${standbyReader?.let { "${it.width}x${it.height}" } ?: "off"} " +
                "yuvRepeating=$includeYuvInRepeatingRequest recordTemplate=$useRecordTemplate " +
                "initialZoom=$initialZoomRatio jpeg=${jpegReader != null} rotHint=$rotHint"
        )

        try {
            cameraManager.openCamera(
                openCameraId,
                object : CameraDevice.StateCallback() {
                    val closedSignal = synchronized(sessionLock) { yuvDeviceClosedSignal }

                    override fun onClosed(device: CameraDevice) {
                        closedSignal?.complete(Unit)
                    }

                    override fun onOpened(device: CameraDevice) {
                        synchronized(sessionLock) {
                            if (yuvThread !== thread) {
                                device.close()
                                closedSignal?.complete(Unit)
                                return
                            }
                            yuvDevice = device
                            yuvActiveDevice = device
                        }
                        try {
                            val outputConfigs = mutableListOf<OutputConfiguration>()
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                                if (previewSurface != null && previewSurface.isValid) {
                                    outputConfigs.add(OutputConfiguration(previewSurface).apply {
                                        if (usePhysicalRouting && lens.physicalId != null) {
                                            setPhysicalCameraId(lens.physicalId)
                                        }
                                    })
                                }
                                if (!standbyUsesSeparateDevice && standbyPreviewSurface?.isValid == true) {
                                    outputConfigs.add(OutputConfiguration(standbyPreviewSurface).apply {
                                        effectiveStandby?.physicalId?.let { physicalId -> setPhysicalCameraId(physicalId) }
                                    })
                                }
                                reader?.let { yuvReader ->
                                    outputConfigs.add(OutputConfiguration(yuvReader.surface).apply {
                                        if (usePhysicalRouting && lens.physicalId != null) {
                                            setPhysicalCameraId(lens.physicalId)
                                        }
                                    })
                                }
                                if (!standbyUsesSeparateDevice) {
                                    standbyReader?.let { secondaryYuvReader ->
                                        outputConfigs.add(OutputConfiguration(secondaryYuvReader.surface).apply {
                                            effectiveStandby?.physicalId?.let { physicalId -> setPhysicalCameraId(physicalId) }
                                        })
                                    }
                                    standbyJpegReader?.let { secondaryJpegReader ->
                                        outputConfigs.add(OutputConfiguration(secondaryJpegReader.surface).apply {
                                            effectiveStandby?.physicalId?.let { physicalId -> setPhysicalCameraId(physicalId) }
                                        })
                                    }
                                }
                                if (jpegReader != null) {
                                    outputConfigs.add(OutputConfiguration(jpegReader.surface).apply {
                                        if (usePhysicalRouting && lens.physicalId != null) {
                                            setPhysicalCameraId(lens.physicalId)
                                        }
                                    })
                                }
                                val sessCfg = SessionConfiguration(
                                    SessionConfiguration.SESSION_REGULAR,
                                    outputConfigs,
                                    executor,
                                    buildYuvSessionCallback(
                                        device = device,
                                        lens = lens,
                                        initialZoomRatio = initialZoomRatio,
                                        previewSurface = previewSurface,
                                        standbyPreviewSurface = standbyPreviewSurface?.takeUnless { standbyUsesSeparateDevice },
                                        yuvSurface = reader?.surface,
                                        standbyYuvSurface = standbyReader?.surface?.takeUnless { standbyUsesSeparateDevice },
                                        includeYuvInRepeatingRequest = includeYuvInRepeatingRequest,
                                        useRecordTemplate = useRecordTemplate,
                                        videoStabilizationEnabled = videoStabilizationEnabled,
                                        eisPlusActive = eisPlusActive,
                                        targetFps = targetFps,
                                        handler = handler,
                                        requestedPhysicalId = if (usePhysicalRouting) lens.physicalId else null,
                                        onActivePhysicalId = onActivePhysicalId,
                                        onStarted = primarySessionStarted,
                                        onError = onError,
                                        onDualLogicalConfigureFailed = retryWithoutLogicalStandby,
                                        initialEvIndex = initialEvIndex,
                                        initialTorchOn = initialTorchOn,
                                        initialAwbLock = initialAwbLock,
                                        onSessionReadyBeforeFirstFrame = onSessionReadyBeforeFirstFrame
                                    )
                                )
                                device.createCaptureSession(sessCfg)
                            } else {
                                val surfaces = buildList {
                                    if (previewSurface != null && previewSurface.isValid) add(previewSurface)
                                    if (!standbyUsesSeparateDevice) standbyPreviewSurface?.takeIf { it.isValid }?.let { add(it) }
                                    reader?.let { add(it.surface) }
                                    if (!standbyUsesSeparateDevice) standbyReader?.let { add(it.surface) }
                                    if (!standbyUsesSeparateDevice) standbyJpegReader?.let { add(it.surface) }
                                    if (jpegReader != null) add(jpegReader.surface)
                                }
                                @Suppress("DEPRECATION")
                                device.createCaptureSession(
                                    surfaces,
                                    buildYuvSessionCallback(
                                        device = device,
                                        lens = lens,
                                        initialZoomRatio = initialZoomRatio,
                                        previewSurface = previewSurface,
                                        standbyPreviewSurface = standbyPreviewSurface?.takeUnless { standbyUsesSeparateDevice },
                                        yuvSurface = reader?.surface,
                                        standbyYuvSurface = standbyReader?.surface?.takeUnless { standbyUsesSeparateDevice },
                                        includeYuvInRepeatingRequest = includeYuvInRepeatingRequest,
                                        useRecordTemplate = useRecordTemplate,
                                        videoStabilizationEnabled = videoStabilizationEnabled,
                                        eisPlusActive = eisPlusActive,
                                        targetFps = targetFps,
                                        handler = handler,
                                        requestedPhysicalId = null,
                                        onActivePhysicalId = onActivePhysicalId,
                                        onStarted = primarySessionStarted,
                                        onError = onError,
                                        onDualLogicalConfigureFailed = retryWithoutLogicalStandby,
                                        initialEvIndex = initialEvIndex,
                                        initialTorchOn = initialTorchOn,
                                        initialAwbLock = initialAwbLock,
                                        onSessionReadyBeforeFirstFrame = onSessionReadyBeforeFirstFrame
                                    ),
                                    handler
                                )
                            }
                        } catch (t: Throwable) {
                            lastNativeSessionFailureDetails = buildString {
                                appendLine("Failure stage: CameraDevice.createCaptureSession")
                                appendLine("lensIdentity=${lens.identityKey}")
                                appendLine("logicalCameraId=$openCameraId")
                                appendLine("requestedPhysicalId=${lens.physicalId ?: "none"}")
                                appendLine("previewSurfaceValid=${previewSurface?.isValid == true}")
                                appendLine("YUV output=${reader?.let { "${it.width}x${it.height}" } ?: "off"}")
                                appendLine("JPEG output=${jpegReader?.let { "${it.width}x${it.height}" } ?: "off"}")
                                appendLine("exception=${t.javaClass.name}: ${t.localizedMessage}")
                                appendLine(t.stackTraceToString())
                            }
                            Log.e(lensTag, "OEM rejected native Camera2 physical session (${lens.identityKey}): ${t.message}", t)
                            val isCurrent = synchronized(sessionLock) { yuvThread === thread }
                            if (isCurrent) {
                                stopNativeYuvVideoSession()
                                onError("Physical lens ${lens.physicalId ?: openCameraId} session rejected: ${t.localizedMessage ?: t.javaClass.simpleName}")
                            }
                        }
                    }

                    override fun onDisconnected(device: CameraDevice) {
                        val isCurrent = synchronized(sessionLock) { yuvThread === thread }
                        if (!isCurrent) {
                            runCatching { device.close() }
                            closedSignal?.complete(Unit)
                            return
                        }
                        lastNativeSessionFailureDetails = buildString {
                            appendLine("Failure stage: CameraDevice.StateCallback.onDisconnected")
                            appendLine("openCameraId=$openCameraId")
                            appendLine("requestedPhysicalId=${lens.physicalId ?: "none"}")
                            appendLine("lensIdentity=${lens.identityKey}")
                            appendLine("Android API=${Build.VERSION.SDK_INT}")
                            appendLine("The camera service disconnected the selected device before a usable preview session was confirmed.")
                        }
                        Log.w(yuvTag, "Native Camera2 device disconnected ($openCameraId)")
                        stopNativeYuvVideoSession()
                        onError("Camera2 disconnected while opening lens ${lens.physicalId ?: openCameraId}")
                    }

                    override fun onError(device: CameraDevice, error: Int) {
                        val isCurrent = synchronized(sessionLock) { yuvThread === thread }
                        if (!isCurrent) {
                            runCatching { device.close() }
                            closedSignal?.complete(Unit)
                            return
                        }
                        lastNativeOpenErrorCode = error
                        lastNativeSessionFailureDetails = buildString {
                            appendLine("Failure stage: CameraDevice.StateCallback.onError")
                            appendLine("CameraDevice.errorCode=$error")
                            appendLine("openCameraId=$openCameraId")
                            appendLine("requestedPhysicalId=${lens.physicalId ?: "none"}")
                            appendLine("lensIdentity=${lens.identityKey}")
                            appendLine("Android API=${Build.VERSION.SDK_INT}")
                        }
                        Log.e(yuvTag, "Native Camera2 device error=$error ($openCameraId)")
                        stopNativeYuvVideoSession()
                        onError("Camera2 error ($error) opening lens ${lens.physicalId ?: openCameraId}")
                    }
                },
                handler
            )
        } catch (t: Throwable) {
            val isCurrent = synchronized(sessionLock) { yuvThread === thread }
            if (!isCurrent) return
            lastNativeSessionFailureDetails = buildString {
                appendLine("Failure stage: CameraManager.openCamera")
                appendLine("openCameraId=$openCameraId")
                appendLine("requestedPhysicalId=${lens.physicalId ?: "none"}")
                appendLine("lensIdentity=${lens.identityKey}")
                appendLine("exception=${t.javaClass.name}: ${t.localizedMessage}")
                appendLine(t.stackTraceToString())
            }
            Log.e(yuvTag, "openCamera failed for native Camera2 session ($openCameraId)", t)
            stopNativeYuvVideoSession()
            onError("Failed opening lens ${lens.physicalId ?: openCameraId}: ${t.localizedMessage ?: t.javaClass.simpleName}")
        }
    }

    /**
     * Captures a still JPEG photo through the currently active native physical Camera2 session
     * so Photo capture always matches the live physical ultra-wide/telephoto preview.
     */
    fun capturePhotoFromActiveNativeSession(
        flashMode: FlashMode,
        evIndex: Int,
        displayRotationDegrees: Int,
        zoomRatio: Float = 1.0f,
        onResult: (Result<Uri>) -> Unit
    ) {
        val device: CameraDevice
        val session: CameraCaptureSession
        val jpegReader: ImageReader
        val handler: Handler
        val lens: DetectedLensInfo
        val afRegion: android.hardware.camera2.params.MeteringRectangle?
        val aeRegion: android.hardware.camera2.params.MeteringRectangle?
        synchronized(sessionLock) {
            device = yuvActiveDevice ?: return onResult(Result.failure(IllegalStateException("Native session not open")))
            session = yuvSession ?: return onResult(Result.failure(IllegalStateException("Native session not configured")))
            val standbyActive = yuvStandbyLens != null &&
                activeYuvInputIdentity == yuvStandbyLens?.identityKey
            jpegReader = (if (standbyActive) yuvStandbyJpegReader else yuvJpegReader)
                ?: return onResult(Result.failure(IllegalStateException("JPEG output unavailable on active native lens")))
            handler = (if (standbyActive && yuvStandbyUsesSeparateDevice) yuvStandbyHandler else yuvHandler)
                ?: return onResult(Result.failure(IllegalStateException("Native handler unavailable")))
            lens = if (standbyActive) {
                yuvStandbyLens ?: return onResult(Result.failure(IllegalStateException("Standby lens missing")))
            } else {
                yuvLens ?: return onResult(Result.failure(IllegalStateException("Native lens missing")))
            }
            afRegion = lastNativeAfRegion
            aeRegion = lastNativeAeRegion
        }

        val chars = runCatching {
            cameraManager.getCameraCharacteristics(lens.physicalId ?: lens.cameraId)
        }.getOrNull()
        val sensorOrientation = chars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val jpegOrient = computeJpegOrientation(sensorOrientation, displayRotationDegrees, lens.isFront)
        activeJpegCallback = onResult
        runCatching {
            val req = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(jpegReader.surface)
                set(CaptureRequest.JPEG_QUALITY, 96.toByte())
                set(CaptureRequest.JPEG_ORIENTATION, jpegOrient)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                afRegion?.let { set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(it)) }
                aeRegion?.let { set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(it)) }
                set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evIndex)
                applyZoomToRequest(this, lens, zoomRatio)
                set(
                    CaptureRequest.CONTROL_AE_MODE,
                    when (flashMode) {
                        FlashMode.ON -> CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH
                        FlashMode.AUTO -> CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH
                        else -> CaptureRequest.CONTROL_AE_MODE_ON
                    }
                )
            }
            session.capture(req.build(), null, handler)
        }.onFailure { error ->
            activeJpegCallback = null
            onResult(Result.failure(error))
        }
    }

    /**
     * Native tap-to-focus for the shared Photo/Video YUV preview. Coordinates are normalized
     * in the visible preview, then rotated into sensor space and clipped to the active zoom crop.
     */
    fun focusAt(
        normalizedX: Float,
        normalizedY: Float,
        displayRotationDegrees: Int,
        zoomRatio: Float = 1.0f
    ): Boolean {
        val device: CameraDevice
        val session: CameraCaptureSession
        val handler: Handler
        val lens: DetectedLensInfo
        val yuvSurface: Surface?
        val standbyYuvSurface: Surface?
        val previewSurface: Surface?
        val standbyPreviewSurface: Surface?
        val useRecordTemplate: Boolean
        val videoStabilizationEnabled: Boolean
        val eisPlusActive: Boolean
        val fps: Int
        val isHighRes: Boolean
        synchronized(sessionLock) {
            val selectedStandby = yuvStandbyLens != null &&
                activeYuvInputIdentity == yuvStandbyLens?.identityKey
            val separateStandbyActive = selectedStandby && yuvStandbyUsesSeparateDevice
            device = yuvActiveDevice ?: return false
            session = yuvSession ?: return false
            handler = if (separateStandbyActive) yuvStandbyHandler ?: return false
                else yuvHandler ?: return false
            lens = if (selectedStandby) yuvStandbyLens ?: return false else yuvLens ?: return false
            val activeReader = if (separateStandbyActive) yuvStandbyReader else yuvReader
            isHighRes = activeReader != null && (activeReader.width >= 3200 || activeReader.height >= 1800)
            yuvSurface = activeReader?.surface?.takeIf { it.isValid }
            standbyYuvSurface = if (!yuvStandbyUsesSeparateDevice) {
                yuvStandbyReader?.surface?.takeIf { it.isValid }
            } else null
            previewSurface = if (separateStandbyActive) yuvStandbyPreviewSurface else yuvPreviewSurface
            standbyPreviewSurface = yuvStandbyPreviewSurface?.takeUnless { yuvStandbyUsesSeparateDevice }
            useRecordTemplate = nativeYuvUseRecordTemplate
            videoStabilizationEnabled = nativeYuvVideoStabilizationEnabled
            eisPlusActive = nativeYuvEisPlusActive
            fps = yuvTargetFps
        }

        val characteristics = runCatching {
            cameraManager.getCameraCharacteristics(lens.physicalId ?: lens.cameraId)
        }.getOrElse {
            runCatching { cameraManager.getCameraCharacteristics(lens.cameraId) }.getOrNull()
        }
        val activeArray = lens.activeArraySize
            ?: characteristics?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            ?: return false
        val sensorOrientation = characteristics?.get(CameraCharacteristics.SENSOR_ORIENTATION)
            ?: getSensorOrientation(lens)
        val rotation = ((sensorOrientation - displayRotationDegrees) % 360 + 360) % 360
        val x = normalizedX.coerceIn(0f, 1f)
        val y = normalizedY.coerceIn(0f, 1f)
        val (sensorX, sensorY) = when (rotation) {
            90 -> y to (1f - x)
            180 -> (1f - x) to (1f - y)
            270 -> (1f - y) to x
            else -> x to y
        }

        val zoom = zoomRatio.takeIf { it.isFinite() && it > 1f } ?: 1f
        val cropWidth = (activeArray.width() / zoom).toInt().coerceAtLeast(1)
        val cropHeight = (activeArray.height() / zoom).toInt().coerceAtLeast(1)
        val cropLeft = activeArray.centerX() - cropWidth / 2
        val cropTop = activeArray.centerY() - cropHeight / 2
        val crop = Rect(
            cropLeft.coerceAtLeast(activeArray.left),
            cropTop.coerceAtLeast(activeArray.top),
            (cropLeft + cropWidth).coerceAtMost(activeArray.right),
            (cropTop + cropHeight).coerceAtMost(activeArray.bottom)
        )
        val regionWidth = (crop.width() / 10).coerceAtLeast(1)
        val regionHeight = (crop.height() / 10).coerceAtLeast(1)
        val centerX = (crop.left + sensorX * crop.width()).toInt()
        val centerY = (crop.top + sensorY * crop.height()).toInt()
        val left = (centerX - regionWidth / 2).coerceIn(crop.left, (crop.right - regionWidth).coerceAtLeast(crop.left))
        val top = (centerY - regionHeight / 2).coerceIn(crop.top, (crop.bottom - regionHeight).coerceAtLeast(crop.top))
        val rect = Rect(left, top, (left + regionWidth).coerceAtMost(crop.right), (top + regionHeight).coerceAtMost(crop.bottom))
        val region = android.hardware.camera2.params.MeteringRectangle(
            rect,
            android.hardware.camera2.params.MeteringRectangle.METERING_WEIGHT_MAX
        )
        val maxAfRegions = characteristics?.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
        val maxAeRegions = characteristics?.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
        val afRegion = region.takeIf { maxAfRegions > 0 }
        val aeRegion = region.takeIf { maxAeRegions > 0 }
        synchronized(sessionLock) {
            if (yuvActiveDevice !== device || yuvSession !== session) return false
            lastNativeAfRegion = afRegion
            lastNativeAeRegion = aeRegion
            lastAutoAeRegions = null
        }

        return runCatching {
            val request = createCaptureRequestForLens(
                device,
                lens,
                if (useRecordTemplate) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW
            ).apply {
                previewSurface?.takeIf { it.isValid }?.let { addTarget(it) }
                standbyPreviewSurface?.takeIf { it.isValid }?.let { addTarget(it) }
                yuvSurface?.let { addTarget(it) }
                standbyYuvSurface?.let { addTarget(it) }
                set(
                    CaptureRequest.CONTROL_AF_MODE,
                    if (useRecordTemplate) CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                    else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                )
                set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                afRegion?.let { set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(it)) }
                aeRegion?.let { set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(it)) }
                set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, lastNativeEvIndex)
                if (useRecordTemplate) {
                    applyVideoRecordRequestOptions(this, lens, fps, isHighRes = isHighRes, logMismatch = false)
                }
                set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                applyStabilizationToRequest(
                    builder = this,
                    device = device,
                    lens = lens,
                    isVideoMode = useRecordTemplate,
                    stabilizationEnabled = videoStabilizationEnabled || eisPlusActive,
                    eisPlusActive = eisPlusActive
                )
                set(
                    CaptureRequest.FLASH_MODE,
                    if (lastNativeTorchOn) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
                )
                applyZoomToRequest(this, lens, zoomRatio)
            }.build()
            session.capture(request, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    val controls = synchronized(sessionLock) {
                        lastNativeEvIndex to lastNativeTorchOn
                    }
                    applyNativeControls(controls.first, controls.second, zoomRatio)
                }

            }, handler)
            true
        }.onFailure {
            Log.w(yuvTag, "Native tap-to-focus failed for ${lens.identityKey}", it)
        }.getOrDefault(false)
    }

    fun applyNativeControls(
        evIndex: Int,
        torchOn: Boolean,
        zoomRatio: Float = 1.0f,
        videoStabilizationEnabled: Boolean? = null,
        eisPlusActive: Boolean? = null,
        awbLock: Boolean? = null,
        handoffRequestGeneration: Long? = null
    ): Boolean {
        val device: CameraDevice
        val session: CameraCaptureSession
        val yuvSurface: Surface?
        val standbyYuvSurface: Surface?
        val previewSurface: Surface?
        val standbyPreviewSurface: Surface?
        val handler: Handler
        val fps: Int
        val lens: DetectedLensInfo
        val useRecordTemplate: Boolean
        val effectiveStabEnabled: Boolean
        val effectiveEisPlusActive: Boolean
        val afRegion: android.hardware.camera2.params.MeteringRectangle?
        val aeRegion: android.hardware.camera2.params.MeteringRectangle?
        val autoAeRegions: Array<android.hardware.camera2.params.MeteringRectangle>?
        val isHighRes: Boolean
        synchronized(sessionLock) {
            val selectedStandby = yuvStandbyLens != null &&
                activeYuvInputIdentity == yuvStandbyLens?.identityKey
            val separateStandbyActive = selectedStandby && yuvStandbyUsesSeparateDevice
            device = yuvActiveDevice ?: return false
            session = yuvSession ?: return false
            useRecordTemplate = nativeYuvUseRecordTemplate
            if (videoStabilizationEnabled != null) {
                nativeYuvVideoStabilizationEnabled = videoStabilizationEnabled
            }
            if (eisPlusActive != null) {
                nativeYuvEisPlusActive = eisPlusActive
            }
            effectiveStabEnabled = nativeYuvVideoStabilizationEnabled
            effectiveEisPlusActive = nativeYuvEisPlusActive
            val activeReader = if (separateStandbyActive) yuvStandbyReader else yuvReader
            isHighRes = activeReader != null && (activeReader.width >= 3200 || activeReader.height >= 1800)
            yuvSurface = if (nativeYuvIncludeYuvInRepeatingRequest) {
                activeReader?.surface?.takeIf { it.isValid }
            } else null
            // Logical multi-camera sessions must keep BOTH physical ImageReaders in the
            // repeating request after selection changes; only the ingest identity is swapped.
            standbyYuvSurface = if (nativeYuvIncludeYuvInRepeatingRequest &&
                !yuvStandbyUsesSeparateDevice
            ) yuvStandbyReader?.surface?.takeIf { it.isValid } else null
            previewSurface = if (separateStandbyActive) yuvStandbyPreviewSurface else yuvPreviewSurface
            standbyPreviewSurface = yuvStandbyPreviewSurface?.takeUnless { yuvStandbyUsesSeparateDevice }
            if (yuvSurface == null && standbyYuvSurface == null &&
                (previewSurface == null || !previewSurface.isValid)
            ) return false
            handler = if (separateStandbyActive) yuvStandbyHandler ?: return false
                else yuvHandler ?: return false
            fps = yuvTargetFps
            lens = if (selectedStandby) yuvStandbyLens ?: return false else yuvLens ?: return false
            lastNativeEvIndex = evIndex
            lastNativeTorchOn = torchOn
            if (awbLock != null) {
                lastNativeAwbLock = awbLock
            }
            lastNativeZoomRatio = zoomRatio
            afRegion = lastNativeAfRegion
            aeRegion = lastNativeAeRegion
            autoAeRegions = lastAutoAeRegions
        }
        return runCatching {
            val req = createCaptureRequestForLens(
                device,
                lens,
                if (useRecordTemplate) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW
            ).apply {
                handoffRequestGeneration?.takeIf { it > 0L }?.let {
                    setTag(InstantVideoHandoffCaptureTag(it))
                }
                if (previewSurface != null && previewSurface.isValid) addTarget(previewSurface)
                standbyPreviewSurface?.takeIf { it.isValid }?.let { addTarget(it) }
                yuvSurface?.takeIf { it.isValid }?.let { addTarget(it) }
                standbyYuvSurface?.takeIf { it.isValid }?.let { addTarget(it) }
                set(
                    CaptureRequest.CONTROL_AF_MODE,
                    if (useRecordTemplate) CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                    else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                )
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evIndex)
                afRegion?.let { set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(it)) }
                when {
                    aeRegion != null -> set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(aeRegion))
                    autoAeRegions != null && autoAeRegions.isNotEmpty() ->
                        set(CaptureRequest.CONTROL_AE_REGIONS, autoAeRegions)
                }
                if (useRecordTemplate) {
                    applyVideoRecordRequestOptions(this, lens, fps, isHighRes = isHighRes, logMismatch = false)
                }
                set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                val lockAwbNow = synchronized(sessionLock) { lastNativeAwbLock }
                set(CaptureRequest.CONTROL_AWB_LOCK, lockAwbNow)
                val stabDecision = applyStabilizationToRequest(
                    builder = this,
                    device = device,
                    lens = lens,
                    isVideoMode = useRecordTemplate,
                    stabilizationEnabled = effectiveStabEnabled || effectiveEisPlusActive,
                    eisPlusActive = effectiveEisPlusActive
                )
                val stabKey = "${lens.identityKey}|${useRecordTemplate}|${effectiveEisPlusActive}|" +
                    "${stabDecision.halVideoStabMode}|${stabDecision.oisMode}"
                if (stabKey != lastLoggedStabKey) {
                    lastLoggedStabKey = stabKey
                    Log.i(
                        "[EIS+]",
                        "Camera2 repeating request lens=${lens.identityKey} video=$useRecordTemplate " +
                            "eisPlus=$effectiveEisPlusActive halEis=${VideoStabilizationCoordinator.formatVideoStabMode(stabDecision.halVideoStabMode)} " +
                            "ois=${VideoStabilizationCoordinator.formatOisMode(stabDecision.oisMode)}"
                    )
                }
                applyZoomToRequest(this, lens, zoomRatio)
                set(
                    CaptureRequest.FLASH_MODE,
                    if (torchOn) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
                )
            }
            val selectedStandbyNow = synchronized(sessionLock) {
                yuvStandbyLens != null && activeYuvInputIdentity == yuvStandbyLens?.identityKey
            }
            val callback = if (selectedStandbyNow) {
                standbyRepeatingCallback ?: activeRepeatingCaptureCallback
            } else {
                primaryRepeatingCallback ?: activeRepeatingCaptureCallback
            } ?: buildRepeatingCaptureCallback(
                lens = lens,
                useRecordTemplate = useRecordTemplate,
                targetFps = fps,
                requestedPhysicalId = lens.physicalId,
                eisPlusActiveProvider = { synchronized(sessionLock) { nativeYuvEisPlusActive } }
            ).also {
                activeRepeatingCaptureCallback = it
                if (selectedStandbyNow) standbyRepeatingCallback = it else primaryRepeatingCallback = it
            }
            session.setRepeatingRequest(req.build(), callback, handler)
            var syncInactiveForStab = false
            var inactiveSyncGlobalZoom = 1.0f
            var inactiveSyncMainEq = 1.0f
            synchronized(sessionLock) {
                if (selectedStandbyNow) {
                    lastStandbyAppliedZoomRatio = zoomRatio
                    lastStandbyAppliedEvIndex = evIndex
                    lastStandbyAppliedTorch = torchOn
                    lastStandbyAppliedStabEnabled = effectiveStabEnabled
                    lastStandbyAppliedEisPlusActive = effectiveEisPlusActive
                } else {
                    lastPrimaryAppliedZoomRatio = zoomRatio
                    lastPrimaryAppliedEvIndex = evIndex
                    lastPrimaryAppliedTorch = torchOn
                    lastPrimaryAppliedStabEnabled = effectiveStabEnabled
                    lastPrimaryAppliedEisPlusActive = effectiveEisPlusActive
                }
                if (yuvStandbyUsesSeparateDevice && (videoStabilizationEnabled != null || eisPlusActive != null)) {
                    val inactiveStab = if (selectedStandbyNow) lastPrimaryAppliedStabEnabled else lastStandbyAppliedStabEnabled
                    val inactiveEis = if (selectedStandbyNow) lastPrimaryAppliedEisPlusActive else lastStandbyAppliedEisPlusActive
                    if (inactiveStab != effectiveStabEnabled || inactiveEis != effectiveEisPlusActive) {
                        syncInactiveForStab = true
                        inactiveSyncMainEq = findMainLensEquivalentLocked(useRecordTemplate)
                        inactiveSyncGlobalZoom = inactiveSyncMainEq
                    }
                }
            }
            if (syncInactiveForStab) {
                syncInactiveLensForHandoff(
                    targetGlobalZoom = inactiveSyncGlobalZoom,
                    mainEquivalent = inactiveSyncMainEq
                )
            }
            true
        }.onFailure {
            Log.w(yuvTag, "Failed applying live Camera2 controls", it)
        }.getOrDefault(false)
    }

    fun applyNativeZoom(zoomRatio: Float): Boolean {
        val controls = synchronized(sessionLock) {
            if (yuvActiveDevice == null || yuvSession == null) return false
            lastNativeEvIndex to lastNativeTorchOn
        }
        return applyNativeControls(controls.first, controls.second, zoomRatio)
    }

    /** Updates the user's HDR video preference for safe Camera2 dynamic-range tonemap selection. */
    fun setNativeVideoHdrEnabled(enabled: Boolean) {
        nativeYuvHdrEnabled = enabled
    }

    /** Maximum hardware AE metering regions supported by the currently active native lens. */
    fun getActiveMaxAeRegions(): Int {
        val lens = synchronized(sessionLock) {
            val standbyActive = yuvStandbyLens != null && activeYuvInputIdentity == yuvStandbyLens?.identityKey
            if (standbyActive) yuvStandbyLens else yuvLens
        } ?: return 0
        return getCharacteristicsForLens(lens)?.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
    }

    /**
     * Applies intelligent multi-region AE metering onto the active repeating video request
     * ONLY when no manual tap-to-focus/AE region is active. Passing an empty list restores
     * the Camera2 HAL's default metering cleanly.
     */
    fun applyAutoAeMeteringRegions(regions: List<NormalizedMeteringRegion>): Boolean {
        val lens: DetectedLensInfo
        val zoomRatio: Float
        val evIdx: Int
        val torchOn: Boolean
        synchronized(sessionLock) {
            if (yuvActiveDevice == null || yuvSession == null || !nativeYuvUseRecordTemplate) return false
            // Never override an explicit user tap-to-focus / tap-to-meter region.
            if (lastNativeAeRegion != null || lastNativeAfRegion != null) return false
            val standbyActive = yuvStandbyLens != null && activeYuvInputIdentity == yuvStandbyLens?.identityKey
            lens = (if (standbyActive) yuvStandbyLens else yuvLens) ?: return false
            zoomRatio = lastNativeZoomRatio
            evIdx = lastNativeEvIndex
            torchOn = lastNativeTorchOn
        }

        val chars = getCharacteristicsForLens(lens) ?: return false
        val maxAeRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
        if (maxAeRegions <= 0) return false

        val converted: Array<android.hardware.camera2.params.MeteringRectangle>? = if (regions.isEmpty()) {
            null
        } else {
            val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return false
            val zoom = zoomRatio.takeIf { it.isFinite() && it > 1f } ?: 1f
            val cropW = (activeArray.width() / zoom).toInt().coerceAtLeast(1)
            val cropH = (activeArray.height() / zoom).toInt().coerceAtLeast(1)
            val cropL = (activeArray.centerX() - cropW / 2).coerceAtLeast(activeArray.left)
            val cropT = (activeArray.centerY() - cropH / 2).coerceAtLeast(activeArray.top)
            val cropR = (cropL + cropW).coerceAtMost(activeArray.right)
            val cropB = (cropT + cropH).coerceAtMost(activeArray.bottom)
            val sensorOrient = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val isFront = lens.isFront

            regions.take(maxAeRegions).mapNotNull { nr ->
                val p0 = MultiRegionAeMeteringPlanner.mapUprightToSensor(nr.left, nr.top, sensorOrient, isFront)
                val p1 = MultiRegionAeMeteringPlanner.mapUprightToSensor(nr.right, nr.bottom, sensorOrient, isFront)
                val minX = minOf(p0.first, p1.first).coerceIn(0f, 1f)
                val maxX = maxOf(p0.first, p1.first).coerceIn(0f, 1f)
                val minY = minOf(p0.second, p1.second).coerceIn(0f, 1f)
                val maxY = maxOf(p0.second, p1.second).coerceIn(0f, 1f)
                val rl = (cropL + minX * (cropR - cropL)).toInt().coerceIn(cropL, (cropR - 2).coerceAtLeast(cropL))
                val rt = (cropT + minY * (cropB - cropT)).toInt().coerceIn(cropT, (cropB - 2).coerceAtLeast(cropT))
                val rr = (cropL + maxX * (cropR - cropL)).toInt().coerceIn(rl + 1, cropR)
                val rb = (cropT + maxY * (cropB - cropT)).toInt().coerceIn(rt + 1, cropB)
                val weight = nr.weight.coerceIn(
                    android.hardware.camera2.params.MeteringRectangle.METERING_WEIGHT_MIN,
                    android.hardware.camera2.params.MeteringRectangle.METERING_WEIGHT_MAX
                )
                if (rr - rl < 2 || rb - rt < 2) null
                else android.hardware.camera2.params.MeteringRectangle(Rect(rl, rt, rr, rb), weight)
            }.takeIf { it.isNotEmpty() }?.toTypedArray()
        }

        synchronized(sessionLock) {
            if (lastNativeAeRegion != null || lastNativeAfRegion != null) return false
            lastAutoAeRegions = converted
        }
        return applyNativeControls(evIdx, torchOn, zoomRatio)
    }

    private fun extractRenderedZoomRatio(lens: DetectedLensInfo, result: TotalCaptureResult): Float {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val reported = result.get(CaptureResult.CONTROL_ZOOM_RATIO)
            if (reported != null && reported.isFinite() && reported > 0f) {
                return reported
            }
        }
        val cropRect = result.get(CaptureResult.SCALER_CROP_REGION) ?: return 0f
        if (cropRect.width() <= 0 || cropRect.height() <= 0) return 0f
        val activeArray = getCharacteristicsForLens(lens)
            ?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            ?: return 0f
        if (activeArray.width() <= 0 || activeArray.height() <= 0) return 0f
        val wRatio = activeArray.width().toFloat() / cropRect.width().toFloat()
        val hRatio = activeArray.height().toFloat() / cropRect.height().toFloat()
        val ratio = minOf(wRatio, hRatio)
        return if (ratio.isFinite() && ratio > 0f) ratio else 0f
    }

    /**
     * Applies the same zoom control to native Camera2 preview, YUV recording and still requests.
     * API 30+ uses CONTROL_ZOOM_RATIO; older devices use a centered SCALER_CROP_REGION.
     */
    private fun applyZoomToRequest(
        request: CaptureRequest.Builder,
        lens: DetectedLensInfo,
        requestedZoom: Float
    ) {
        val rawZoom = requestedZoom.takeIf { it.isFinite() && it > 0f } ?: 1.0f
        val chars = getCharacteristicsForLens(lens)
        val useVideoAspect = synchronized(sessionLock) { nativeYuvUseRecordTemplate }
        val mainEq = synchronized(sessionLock) { findMainLensEquivalentLocked(useVideoAspect) }
        val lensEq = effectiveZoomEquivalent(lens, useVideoAspect)
        val isPhysicalUltraWide = lens.lensType == LensType.ULTRA_WIDE &&
            lens.switchMethod != LensSwitchMethod.LOGICAL_ZOOM_RATIO
        val hwMax = chars?.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)
            ?.coerceAtLeast(1.0f) ?: 10.0f
        // Hard HAL safety guard: a physical/standalone Ultra-Wide sensor must NEVER exceed
        // 1.0x system-equivalent crop regardless of any upstream state or previous lens zoom.
        val zoom = if (isPhysicalUltraWide) {
            rawZoom.coerceIn(1.0f, ultraWideMaxLocalZoom(lensEq, hwMax, mainEq))
        } else {
            rawZoom
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val range = if (isPhysicalUltraWide) {
                chars?.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            } else {
                lens.zoomRatioRange ?: chars?.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            }
            if (range != null) {
                val safeUpper = if (isPhysicalUltraWide) {
                    minOf(range.upper, ultraWideMaxLocalZoom(lensEq, range.upper, mainEq))
                } else {
                    range.upper
                }.coerceAtLeast(range.lower)
                request.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom.coerceIn(range.lower, safeUpper))
                return
            }
        }

        val activeArray = chars?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        val cropRect = OpticalCalibrationMath.computeEvenScalerCropRect(
            activeArray = activeArray,
            zoomRatio = zoom,
            maxDigitalZoom = hwMax
        )
        request.set(CaptureRequest.SCALER_CROP_REGION, cropRect)
    }

    /**
     * Keeps an independently-addressable public lens open beside the active camera.
     * This path is used only for pairs explicitly listed by CameraManager.concurrentCameraIds.
     * The background YUV reader is continuously fed; JPEG remains attached for Photo mode.
     */
    @SuppressLint("MissingPermission")
    private fun openConcurrentStandbySession(
        lens: DetectedLensInfo,
        reader: ImageReader?,
        jpegReader: ImageReader?,
        previewSurface: Surface?,
        targetFps: Int,
        initialZoomRatio: Float,
        useRecordTemplate: Boolean,
        onReady: () -> Unit,
        onError: (String) -> Unit
    ) {
        val openId = if (lens.physicalId != null && lens.isStandalonePublic) lens.physicalId else lens.cameraId
        val thread = HandlerThread("ProCamInstantStandby", Process.THREAD_PRIORITY_DEFAULT).apply { start() }
        val handler = Handler(thread.looper)
        synchronized(sessionLock) {
            if (yuvStandbyReader !== reader || yuvStandbyLens?.identityKey != lens.identityKey || yuvDevice == null) {
                thread.quitSafely()
                return
            }
            yuvStandbyThread?.quitSafely()
            yuvStandbyThread = thread
            yuvStandbyHandler = handler
            yuvStandbyThreadTid = -1
        }
        handler.post {
            val tid = Process.myTid()
            synchronized(sessionLock) {
                if (yuvStandbyThread === thread) {
                    yuvStandbyThreadTid = tid
                    val isStandbyActive = yuvStandbyLens != null &&
                        activeYuvInputIdentity == yuvStandbyLens?.identityKey
                    updateIngestThreadPrioritiesLocked(isStandbyActive)
                }
            }
        }
        try {
            cameraManager.openCamera(openId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    val accepted = synchronized(sessionLock) {
                        yuvStandbyReader === reader &&
                            yuvStandbyLens?.identityKey == lens.identityKey &&
                            yuvDevice != null
                    }
                    if (!accepted) {
                        device.close()
                        thread.quitSafely()
                        return
                    }
                    synchronized(sessionLock) { yuvStandbyDevice = device }
                    try {
                        val surfaces = buildList {
                            previewSurface?.takeIf { it.isValid }?.let { add(it) }
                            reader?.let { add(it.surface) }
                            // Omit unused JPEG surface during video recording to save ISP stream bandwidth.
                            if (!useRecordTemplate) {
                                jpegReader?.let { add(it.surface) }
                            }
                        }
                        if (surfaces.isEmpty()) {
                            throw IllegalStateException("Concurrent standby has no valid output surface")
                        }
                        @Suppress("DEPRECATION")
                        device.createCaptureSession(
                            surfaces,
                            object : CameraCaptureSession.StateCallback() {
                                override fun onConfigured(session: CameraCaptureSession) {
                                    val current = synchronized(sessionLock) {
                                        if (yuvStandbyReader !== reader ||
                                            yuvStandbyDevice !== device ||
                                            yuvStandbyLens?.identityKey != lens.identityKey
                                        ) false else {
                                            yuvStandbySession = session
                                            true
                                        }
                                    }
                                    if (!current) {
                                        runCatching { session.close() }
                                        return
                                    }
                                    try {
                                        val standbyChars = runCatching {
                                            cameraManager.getCameraCharacteristics(openId)
                                        }.getOrNull()
                                        val standbyFpsRange = AeFpsRangeSelector.selectAndroidRange(
                                            standbyChars?.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES),
                                            targetFps
                                        )
                                        val request = createCaptureRequestForLens(
                                            device,
                                            lens,
                                            if (useRecordTemplate) CameraDevice.TEMPLATE_RECORD
                                            else CameraDevice.TEMPLATE_PREVIEW
                                        ).apply {
                                            previewSurface?.takeIf { it.isValid }?.let { addTarget(it) }
                                            reader?.let { addTarget(it.surface) }
                                            standbyFpsRange?.let {
                                                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it)
                                            }
                                            // Match standby zoom to the exact calibrated equivalent FOV so switching never snaps framing.
                                            val (primaryEquivZoom, standbyMainEq) = synchronized(sessionLock) {
                                                val pEq = yuvLens?.let { effectiveZoomEquivalent(it, useRecordTemplate) } ?: 1.0f
                                                (pEq * initialZoomRatio) to findMainLensEquivalentLocked(useRecordTemplate)
                                            }
                                            val hwStandbyMaxZoom = standbyChars
                                                ?.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)
                                                ?.coerceAtLeast(1.0f) ?: 1.0f
                                            val standbyLensEq = effectiveZoomEquivalent(lens, useRecordTemplate)
                                            val standbyMaxZoom = computeMaxLocalZoomForLens(
                                                lens = lens,
                                                hwMaxZoom = hwStandbyMaxZoom,
                                                useVideoAspect = useRecordTemplate,
                                                mainEquivalent = standbyMainEq
                                            )
                                            val standbyMatchedZoom = lensHandoffStartZoom(
                                                currentEquivalentZoom = primaryEquivZoom.coerceAtLeast(0.4f),
                                                targetLensEquivalent = standbyLensEq,
                                                minLocalZoom = 1.0f,
                                                maxLocalZoom = standbyMaxZoom
                                            )
                                            applyZoomToRequest(this, lens, standbyMatchedZoom)
                                            synchronized(sessionLock) {
                                                lastStandbyAppliedZoomRatio = standbyMatchedZoom
                                            }
                                            set(
                                                CaptureRequest.CONTROL_AF_MODE,
                                                if (useRecordTemplate) CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                                                else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                                            )
                                            if (useRecordTemplate) {
                                                set(CaptureRequest.CONTROL_CAPTURE_INTENT,
                                                    CaptureRequest.CONTROL_CAPTURE_INTENT_VIDEO_RECORD)
                                                set(
                                                    CaptureRequest.CONTROL_AE_ANTIBANDING_MODE,
                                                    CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO
                                                )
                                                val standbyIsHighRes = reader != null &&
                                                    (reader.width >= 3200 || reader.height >= 1800)
                                                AeFpsRangeSelector.chooseBestVideoNoiseReductionMode(
                                                    standbyChars?.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES),
                                                    targetFps = targetFps,
                                                    isHighRes = standbyIsHighRes
                                                )?.let { set(CaptureRequest.NOISE_REDUCTION_MODE, it) }
                                                AeFpsRangeSelector.chooseBestVideoEdgeMode(
                                                    standbyChars?.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES),
                                                    targetFps = targetFps,
                                                    isHighRes = standbyIsHighRes
                                                )?.let { set(CaptureRequest.EDGE_MODE, it) }
                                                val standbyHwLevel = standbyChars?.get(
                                                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL
                                                )
                                                val standbySupportsManualCc =
                                                    standbyHwLevel == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL ||
                                                    standbyHwLevel == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3
                                                AeFpsRangeSelector.chooseBestVideoColorCorrectionMode(
                                                    if (standbySupportsManualCc) {
                                                        intArrayOf(
                                                            CaptureRequest.COLOR_CORRECTION_MODE_HIGH_QUALITY,
                                                            CaptureRequest.COLOR_CORRECTION_MODE_FAST
                                                        )
                                                    } else {
                                                        intArrayOf(CaptureRequest.COLOR_CORRECTION_MODE_FAST)
                                                    },
                                                    targetFps = targetFps
                                                )?.let { set(CaptureRequest.COLOR_CORRECTION_MODE, it) }
                                                Camera2HdrDynamicRangeHelper.chooseDynamicRangeTonemapMode(
                                                    standbyChars?.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES),
                                                    targetFps = targetFps,
                                                    hdrEnabled = nativeYuvHdrEnabled
                                                )?.let { set(CaptureRequest.TONEMAP_MODE, it) }
                                                AeFpsRangeSelector.chooseBestVideoShadingMode(
                                                    standbyChars?.get(CameraCharacteristics.SHADING_AVAILABLE_MODES),
                                                    targetFps = targetFps
                                                )?.let { set(CaptureRequest.SHADING_MODE, it) }
                                            }
                                            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                                            set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                                            val (standbyEvIndex, standbyTorchOn, standbyAutoAe) = synchronized(sessionLock) {
                                                Triple(lastNativeEvIndex, lastNativeTorchOn, lastAutoAeRegions)
                                            }
                                            set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, standbyEvIndex)
                                            val standbyHasFlash =
                                                standbyChars?.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                                            if (standbyTorchOn && standbyHasFlash) {
                                                set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
                                            }
                                            if (standbyAutoAe != null && standbyAutoAe.isNotEmpty()) {
                                                val maxAe = standbyChars?.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
                                                if (maxAe > 0) {
                                                    set(CaptureRequest.CONTROL_AE_REGIONS, standbyAutoAe.take(maxAe).toTypedArray())
                                                }
                                            }
                                            val (standbyStabEnabled, standbyEisPlusActive) = synchronized(sessionLock) {
                                                nativeYuvVideoStabilizationEnabled to nativeYuvEisPlusActive
                                            }
                                            val standbyStab = applyStabilizationToRequest(
                                                builder = this,
                                                device = device,
                                                lens = lens,
                                                isVideoMode = useRecordTemplate,
                                                stabilizationEnabled = standbyStabEnabled || standbyEisPlusActive,
                                                eisPlusActive = standbyEisPlusActive
                                            )
                                        }.build()
                                        val standbyCallback = buildRepeatingCaptureCallback(
                                            lens = lens,
                                            useRecordTemplate = useRecordTemplate,
                                            targetFps = targetFps,
                                            requestedPhysicalId = lens.physicalId,
                                            eisPlusActiveProvider = { synchronized(sessionLock) { nativeYuvEisPlusActive } }
                                        )
                                        standbyRepeatingCallback = standbyCallback
                                        session.setRepeatingRequest(request, standbyCallback, handler)
                                        if (reader == null) {
                                            synchronized(sessionLock) {
                                                if (yuvStandbyDevice === device && yuvStandbySession === session) {
                                                    yuvStandbyFirstFrameReceived = true
                                                }
                                            }
                                        }
                                        Log.i(
                                            yuvTag,
                                            "Concurrent standby ready: camera=$openId lens=${lens.identityKey} " +
                                                "preview=${previewSurface?.isValid == true} yuv=${reader?.width ?: 0}x${reader?.height ?: 0} " +
                                                "jpeg=${jpegReader != null} fps=$targetFps"
                                        )
                                        onReady()
                                    } catch (t: Throwable) {
                                        synchronized(sessionLock) {
                                            if (yuvStandbySession === session) yuvStandbySession = null
                                        }
                                        runCatching { session.close() }
                                        runCatching { device.close() }
                                        onError("Standby repeating request failed: ${t.localizedMessage ?: t.javaClass.simpleName}")
                                    }
                                }

                                override fun onConfigureFailed(session: CameraCaptureSession) {
                                    synchronized(sessionLock) {
                                        if (yuvStandbySession === session) yuvStandbySession = null
                                    }
                                    runCatching { session.close() }
                                    runCatching { device.close() }
                                    onError("Camera2 HAL rejected concurrent standby session for $openId")
                                }
                            },
                            handler
                        )
                    } catch (t: Throwable) {
                        synchronized(sessionLock) {
                            if (yuvStandbyDevice === device) yuvStandbyDevice = null
                        }
                        runCatching { device.close() }
                        onError("Could not configure standby camera $openId: ${t.localizedMessage ?: t.javaClass.simpleName}")
                    }
                }

                override fun onDisconnected(device: CameraDevice) {
                    synchronized(sessionLock) {
                        if (yuvStandbyDevice === device) {
                            yuvStandbyDevice = null
                            yuvStandbySession = null
                            yuvStandbyFirstFrameReceived = false
                            if (yuvActiveDevice === device) {
                                yuvActiveDevice = yuvDevice
                                yuvSession = yuvPrimarySession
                                activeYuvInputIdentity = yuvLens?.identityKey
                                activeYuvRotHint = yuvPrimaryRotHint
                            }
                        }
                    }
                    runCatching { device.close() }
                    onError("Concurrent standby camera $openId disconnected")
                }

                override fun onError(device: CameraDevice, error: Int) {
                    synchronized(sessionLock) {
                        if (yuvStandbyDevice === device) {
                            yuvStandbyDevice = null
                            yuvStandbySession = null
                            yuvStandbyFirstFrameReceived = false
                            if (yuvActiveDevice === device) {
                                yuvActiveDevice = yuvDevice
                                yuvSession = yuvPrimarySession
                                activeYuvInputIdentity = yuvLens?.identityKey
                                activeYuvRotHint = yuvPrimaryRotHint
                            }
                        }
                    }
                    runCatching { device.close() }
                    onError("Concurrent standby camera $openId Camera2 error=$error")
                }
            }, handler)
        } catch (t: Throwable) {
            synchronized(sessionLock) {
                yuvStandbyDevice = null
                yuvStandbySession = null
            }
            runCatching { thread.quitSafely() }
            onError("Unable to open concurrent standby $openId: ${t.localizedMessage ?: t.javaClass.simpleName}")
        }
    }

    private fun buildYuvSessionCallback(
        device: CameraDevice,
        lens: DetectedLensInfo,
        initialZoomRatio: Float,
        previewSurface: Surface?,
        standbyPreviewSurface: Surface?,
        yuvSurface: Surface?,
        standbyYuvSurface: Surface?,
        includeYuvInRepeatingRequest: Boolean,
        useRecordTemplate: Boolean,
        videoStabilizationEnabled: Boolean,
        eisPlusActive: Boolean = false,
        targetFps: Int,
        handler: Handler,
        requestedPhysicalId: String?,
        onActivePhysicalId: (String) -> Unit,
        onStarted: () -> Unit,
        onError: (String) -> Unit,
        onDualLogicalConfigureFailed: ((String) -> Unit)? = null,
        initialEvIndex: Int = 0,
        initialTorchOn: Boolean = false,
        initialAwbLock: Boolean = false,
        onSessionReadyBeforeFirstFrame: (() -> Unit)? = null
    ) = object : CameraCaptureSession.StateCallback() {
        override fun onConfigured(session: CameraCaptureSession) {
            synchronized(sessionLock) {
                if (yuvActiveDevice !== device) {
                    runCatching { session.close() }
                    return
                }
                yuvSession = session
                yuvPrimarySession = session
                yuvActiveDevice = device
            }
            try {
                var lastPhysReported: String? = null
                // A repeating request must contain at least one valid output target. In Photo
                // preview the YUV ImageReader is a session-only compatibility output, so the
                // TextureView surface is the sole repeating target. Re-check it here because
                // PreviewView can invalidate its TextureView while CameraX is being unbound.
                val validPreviewTarget = previewSurface?.takeIf { it.isValid }
                val validStandbyPreviewTarget = standbyPreviewSurface?.takeIf { it.isValid }
                val validYuvTarget = if (includeYuvInRepeatingRequest) {
                    yuvSurface?.takeIf { it.isValid }
                } else null
                val validStandbyYuvTarget = if (includeYuvInRepeatingRequest) {
                    standbyYuvSurface?.takeIf { it.isValid }
                } else null
                if (validPreviewTarget == null && validStandbyPreviewTarget == null &&
                    validYuvTarget == null && validStandbyYuvTarget == null
                ) {
                    lastNativeSessionFailureDetails = buildString {
                        appendLine("Failure stage: CameraCaptureSession.onConfigured/no-valid-repeating-target")
                        appendLine("previewSurfacePresent=${previewSurface != null}")
                        appendLine("previewSurfaceValid=${previewSurface?.isValid == true}")
                        appendLine("YUV surface present=${yuvSurface != null}")
                        appendLine("YUV surface valid=${yuvSurface?.isValid == true}")
                        appendLine("YUV in repeating request=$includeYuvInRepeatingRequest")
                        appendLine("The session configured, but no valid Surface remained for a repeating request.")
                    }
                    runCatching { session.close() }
                    stopNativeYuvVideoSession()
                    onError("Preview Surface became unavailable before Camera2 repeating request")
                    return
                }
                val req = createCaptureRequestForLens(
                    device,
                    lens,
                    if (useRecordTemplate) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW
                ).apply {
                    validPreviewTarget?.let { addTarget(it) }
                    validStandbyPreviewTarget?.let { addTarget(it) }
                    validYuvTarget?.let { addTarget(it) }
                    validStandbyYuvTarget?.let { addTarget(it) }
                    set(
                        CaptureRequest.CONTROL_AF_MODE,
                        if (useRecordTemplate) CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                        else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                    )
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    if (initialEvIndex != 0) {
                        set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, initialEvIndex)
                    }
                    if (useRecordTemplate) {
                        val sessionIsHighRes = synchronized(sessionLock) {
                            yuvReader?.let { it.width >= 3200 || it.height >= 1800 } == true
                        }
                        applyVideoRecordRequestOptions(
                            this,
                            lens,
                            targetFps,
                            isHighRes = sessionIsHighRes,
                            logMismatch = true
                        )
                    }
                    set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                    if (initialAwbLock) {
                        set(CaptureRequest.CONTROL_AWB_LOCK, true)
                    }
                    val initialStab = applyStabilizationToRequest(
                        builder = this,
                        device = device,
                        lens = lens,
                        isVideoMode = useRecordTemplate,
                        stabilizationEnabled = videoStabilizationEnabled || eisPlusActive,
                        eisPlusActive = eisPlusActive
                    )
                    Log.i(
                        "[EIS+]",
                        "Camera2 session initial request lens=${lens.identityKey} video=$useRecordTemplate " +
                            "eisPlus=$eisPlusActive halEis=${VideoStabilizationCoordinator.formatVideoStabMode(initialStab.halVideoStabMode)} " +
                            "ois=${VideoStabilizationCoordinator.formatOisMode(initialStab.oisMode)}"
                    )
                    // Start the first repeating request at the requested zoom. This matters
                    // during handoff: the destination sensor must hold the old field of view
                    // until Compose starts the post-ready zoom animation.
                    applyZoomToRequest(this, lens, initialZoomRatio)
                    if (initialTorchOn) {
                        set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
                    }
                }
                onSessionReadyBeforeFirstFrame?.invoke()
                val repeatingCallback = buildRepeatingCaptureCallback(
                    lens = lens,
                    useRecordTemplate = useRecordTemplate,
                    targetFps = targetFps,
                    requestedPhysicalId = requestedPhysicalId,
                    eisPlusActiveProvider = { synchronized(sessionLock) { nativeYuvEisPlusActive } },
                    onActivePhysicalId = onActivePhysicalId
                )
                activeRepeatingCaptureCallback = repeatingCallback
                primaryRepeatingCallback = repeatingCallback
                synchronized(sessionLock) {
                    lastPrimaryAppliedZoomRatio = initialZoomRatio
                }
                session.setRepeatingRequest(
                    req.build(),
                    repeatingCallback,
                    handler
                )
                activeYuvPipeline?.maxAeRegionsForAutoMetering =
                    getCharacteristicsForLens(lens)?.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
                onStarted()
            } catch (t: Throwable) {
                lastNativeSessionFailureDetails = buildString {
                    appendLine("Failure stage: CameraCaptureSession.setRepeatingRequest")
                    appendLine("exception=${t.javaClass.name}: ${t.localizedMessage}")
                    appendLine(t.stackTraceToString())
                }
                Log.e(yuvTag, "setRepeatingRequest failed on native Camera2 session", t)
                stopNativeYuvVideoSession()
                onError(t.localizedMessage ?: "Failed starting Camera2 physical stream")
            }
        }

        override fun onConfigureFailed(session: CameraCaptureSession) {
            val isCurrent = synchronized(sessionLock) { yuvActiveDevice === device }
            if (!isCurrent) return
            val previewState = if (previewSurface?.isValid == true) "on" else "off"
            val yuvState = yuvSurface?.let { "${yuvReader?.width}x${yuvReader?.height}" } ?: "off"
            val jpegState = yuvJpegReader?.let { "${it.width}x${it.height}" } ?: "off"
            val logicalId = runCatching { device.id }.getOrDefault("unknown")
            lastNativeSessionFailureDetails = buildString {
                appendLine("Failure stage: CameraCaptureSession.StateCallback.onConfigureFailed")
                appendLine("HAL callback does not expose a vendor error code or Throwable cause.")
                appendLine("logicalCameraId=$logicalId")
                appendLine("requestedPhysicalId=${requestedPhysicalId ?: "none"}")
                appendLine("preview=$previewState")
                appendLine("previewSurfaceValid=${previewSurface?.isValid == true}")
                appendLine("YUV=$yuvState; YUV output attached=${yuvSurface != null}")
                appendLine("YUV in repeating request=$includeYuvInRepeatingRequest")
                appendLine("record template=$useRecordTemplate")
                appendLine("JPEG=$jpegState")
                appendLine("Android API=${Build.VERSION.SDK_INT}")
                appendLine("sessionClass=${session.javaClass.name}")
            }
            Log.e(
                yuvTag,
                "Camera2 HAL configureFailed: logical=$logicalId physical=${requestedPhysicalId ?: "none"} " +
                    "preview=$previewState yuv=$yuvState jpeg=$jpegState"
            )
            val detail = "Camera2 HAL rejected physical stream configuration " +
                "(logical=$logicalId physical=${requestedPhysicalId ?: "default"} preview=$previewState yuv=$yuvState jpeg=$jpegState)"
            if (onDualLogicalConfigureFailed != null) {
                stopNativeYuvVideoSession()
                onDualLogicalConfigureFailed.invoke(detail)
                return
            }
            stopNativeYuvVideoSession()
            onError(detail)
        }
    }

    fun stopNativeYuvVideoSession() {
        val sessions: List<CameraCaptureSession>
        val oldDevice: CameraDevice?
        val oldStandbyDevice: CameraDevice?
        val oldReader: ImageReader?
        val oldStandbyReader: ImageReader?
        val oldJpegReader: ImageReader?
        val oldStandbyJpegReader: ImageReader?
        val oldThread: HandlerThread?
        val oldStandbyThread: HandlerThread?
        val oldImageThread: HandlerThread?
        val oldStandbyImageThread: HandlerThread?
        cancelPendingOverlappedSwitch("session_stopped")
        stopBackground3APrewarm("session_stopped")
        prewarmUnavailablePairKey = null
        synchronized(sessionLock) {
            activeYuvPipeline = null
            activeYuvFrameConsumer = null
            activeJpegCallback = null
            sessions = listOfNotNull(yuvSession, yuvPrimarySession, yuvStandbySession).distinct()
            yuvSession = null
            yuvPrimarySession = null
            yuvStandbySession = null
            oldDevice = yuvDevice
            oldStandbyDevice = yuvStandbyDevice
            yuvDevice = null
            yuvActiveDevice = null
            yuvOpenCameraId = null
            yuvStandbyDevice = null
            oldReader = yuvReader; yuvReader = null
            oldStandbyReader = yuvStandbyReader; yuvStandbyReader = null
            oldJpegReader = yuvJpegReader; yuvJpegReader = null
            oldStandbyJpegReader = yuvStandbyJpegReader; yuvStandbyJpegReader = null
            oldThread = yuvThread; yuvThread = null
            yuvHandler = null
            oldStandbyThread = yuvStandbyThread; yuvStandbyThread = null
            yuvStandbyHandler = null
            oldImageThread = yuvImageThread; yuvImageThread = null
            yuvImageHandler = null
            oldStandbyImageThread = yuvStandbyImageThread; yuvStandbyImageThread = null
            yuvStandbyImageHandler = null
            yuvImageThreadTid = -1
            yuvStandbyImageThreadTid = -1
            yuvStandbyThreadTid = -1
            yuvPrimaryMaxAeRegions = 0
            yuvStandbyMaxAeRegions = 0
            yuvPrimaryVideoLensKey = ""
            yuvStandbyVideoLensKey = ""
            yuvPrimaryHwMaxZoom = 10.0f
            yuvStandbyHwMaxZoom = 10.0f
            yuvPreviewSurface = null
            yuvStandbyPreviewSurface = null
            yuvLens = null
            yuvStandbyLens = null
            yuvStandbyUsesSeparateDevice = false
            yuvStandbyFirstFrameReceived = false
            activeYuvInputIdentity = null
            yuvPrimaryRotHint = 0
            yuvStandbyRotHint = 0
            lastNativeAfRegion = null
            lastNativeAeRegion = null
            lastAutoAeRegions = null
            lastPrimaryAppliedZoomRatio = 1.0f
            lastStandbyAppliedZoomRatio = 1.0f
            lastPrimaryAppliedEvIndex = 0
            lastStandbyAppliedEvIndex = 0
            lastPrimaryAppliedTorch = false
            lastStandbyAppliedTorch = false
            inactiveSyncScheduled = false
            pendingInactiveTargetGlobalZoom = null
            primaryRepeatingCallback = null
            standbyRepeatingCallback = null
            yuvFirstFrameNotified = false
            nativeYuvIncludeYuvInRepeatingRequest = true
            nativeYuvUseRecordTemplate = true
            nativeYuvVideoStabilizationEnabled = false
            nativeYuvEisPlusActive = false
            lastLoggedStabKey = ""
            activeRepeatingCaptureCallback = null
            lastNativeEvIndex = 0
            lastNativeTorchOn = false
            lastNativeAwbLock = false
            lastNativeZoomRatio = 1.0f
            lastPrimaryRenderedZoomRatio = 0f
            lastStandbyRenderedZoomRatio = 0f
        }
        clearFrameTiming()
        sessions.forEach { session ->
            runCatching { session.stopRepeating() }
            runCatching { session.close() }
        }
        runCatching { oldDevice?.close() }
        runCatching { oldStandbyDevice?.close() }
        runCatching { oldReader?.close() }
        runCatching { oldStandbyReader?.close() }
        runCatching { oldJpegReader?.close() }
        runCatching { oldStandbyJpegReader?.close() }
        val closedSig = synchronized(sessionLock) {
            val s = yuvDeviceClosedSignal
            if (oldDevice == null) {
                yuvDeviceClosedSignal = null
            }
            s
        }
        if (oldDevice == null) closedSig?.complete(Unit)
        runCatching { oldStandbyImageThread?.quitSafely() }
        runCatching { oldImageThread?.quitSafely() }
        runCatching { oldStandbyThread?.quitSafely() }
        runCatching { oldThread?.quitSafely() }
    }

    /**
     * Executes a genuine high-resolution JPEG still capture through native Camera2.
     * On API 31+ devices exposing [CameraCharacteristics.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION]
     * and [CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION],
     * requests the full un-binned sensor output; otherwise falls back honestly to the
     * largest normal JPEG stream size.
     */
    @SuppressLint("MissingPermission")
    suspend fun captureHiResPhoto(
        lens: DetectedLensInfo,
        flashMode: FlashMode,
        evIndex: Int,
        zoomRatio: Float,
        displayRotationDegrees: Int,
        useMaximumResolution: Boolean = true,
        filePrefix: String = "HIRES_"
    ): Result<HiResCaptureResult> {
        val useMaxRes = useMaximumResolution &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            lens.supportsUltraHighResSensor &&
            lens.maxResJpegSize != null
        val targetSize = if (useMaxRes) lens.maxResJpegSize!! else lens.maxJpegSize
            ?: return Result.failure(IllegalStateException("No JPEG output size available on lens ${lens.identityKey}"))

        val usePhysicalRouting = lens.physicalId != null &&
            !lens.isStandalonePublic &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
        val openCameraId = if (lens.physicalId != null && lens.isStandalonePublic) {
            lens.physicalId
        } else {
            lens.cameraId
        }
        val metaId = if (usePhysicalRouting) lens.physicalId!! else openCameraId

        val thread = HandlerThread("ProCamCam2HiRes")
        thread.start()
        val handler = Handler(thread.looper)
        val executor = Executor { cmd -> handler.post(cmd) }
        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        var reader: ImageReader? = null

        return try {
            val chars = runCatching { cameraManager.getCameraCharacteristics(metaId) }.getOrNull()
            val sensorOrientation = chars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val jpegOrient = computeJpegOrientation(sensorOrientation, displayRotationDegrees, lens.isFront)
            val zoomRange = chars?.let {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    it.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                } else null
            }

            device = openCameraSuspend(openCameraId, handler)
                ?: return Result.failure(IllegalStateException("Unable to open Camera2 device '$openCameraId' for Hi-Res"))

            val imgReader = ImageReader.newInstance(targetSize.width, targetSize.height, ImageFormat.JPEG, 2)
            reader = imgReader

            val jpegResult = suspendCancellableCoroutine<Pair<ByteArray?, String?>> { cont ->
                val done = AtomicBoolean(false)
                var activePhys: String? = null

                imgReader.setOnImageAvailableListener({ rdr ->
                    val img = rdr.acquireLatestImage() ?: return@setOnImageAvailableListener
                    try {
                        val buf = img.planes[0].buffer
                        val bytes = ByteArray(buf.remaining())
                        buf.get(bytes)
                        if (done.compareAndSet(false, true) && cont.isActive) {
                            cont.resume(bytes to activePhys)
                        }
                    } catch (t: Throwable) {
                        Log.e(hiResTag, "Failed reading Hi-Res JPEG buffer", t)
                        if (done.compareAndSet(false, true) && cont.isActive) {
                            cont.resume(null to activePhys)
                        }
                    } finally {
                        img.close()
                    }
                }, handler)

                val stateCallback = object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        session = s
                        try {
                            val req = device!!.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                                addTarget(imgReader.surface)
                                set(CaptureRequest.JPEG_QUALITY, 98.toByte())
                                set(CaptureRequest.JPEG_ORIENTATION, jpegOrient)
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                                set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                                set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evIndex)
                                set(
                                    CaptureRequest.CONTROL_AE_MODE,
                                    when (flashMode) {
                                        FlashMode.ON -> CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH
                                        FlashMode.AUTO -> CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH
                                        else -> CaptureRequest.CONTROL_AE_MODE_ON
                                    }
                                )
                                if (useMaxRes && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                    set(CaptureRequest.SENSOR_PIXEL_MODE, CaptureRequest.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
                                }
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && zoomRange != null && !usePhysicalRouting) {
                                    set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatio.coerceIn(zoomRange.lower, zoomRange.upper))
                                }
                            }
                            s.capture(
                                req.build(),
                                object : CameraCaptureSession.CaptureCallback() {
                                    override fun onCaptureCompleted(
                                        s2: CameraCaptureSession,
                                        request: CaptureRequest,
                                        result: TotalCaptureResult
                                    ) {
                                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                            activePhys = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
                                        }
                                    }
                                },
                                handler
                            )
                        } catch (t: Throwable) {
                            Log.e(hiResTag, "Hi-Res capture request failed", t)
                            if (done.compareAndSet(false, true) && cont.isActive) cont.resume(null to null)
                        }
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        Log.e(hiResTag, "Hi-Res Camera2 session configure failed (${targetSize.width}x${targetSize.height})")
                        if (done.compareAndSet(false, true) && cont.isActive) cont.resume(null to null)
                    }
                }

                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        val outCfg = OutputConfiguration(imgReader.surface).apply {
                            if (usePhysicalRouting && lens.physicalId != null) {
                                setPhysicalCameraId(lens.physicalId)
                            }
                        }
                        val sessCfg = SessionConfiguration(
                            SessionConfiguration.SESSION_REGULAR,
                            listOf(outCfg),
                            executor,
                            stateCallback
                        )
                        device!!.createCaptureSession(sessCfg)
                    } else {
                        @Suppress("DEPRECATION")
                        device!!.createCaptureSession(listOf(imgReader.surface), stateCallback, handler)
                    }
                } catch (t: Throwable) {
                    Log.e(hiResTag, "createCaptureSession failed for Hi-Res", t)
                    if (done.compareAndSet(false, true) && cont.isActive) cont.resume(null to null)
                }
            }

            val bytes = jpegResult.first
                ?: return Result.failure(IllegalStateException("Hi-Res capture returned no JPEG data"))
            val activePhys = jpegResult.second

            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            val savedW = opts.outWidth.coerceAtLeast(targetSize.width)
            val savedH = opts.outHeight.coerceAtLeast(targetSize.height)
            val mp = (savedW.toLong() * savedH.toLong()) / 1_000_000.0
            val modeLabel = if (useMaxRes) "SENSOR_PIXEL_MODE MAX" else "Normal Max JPEG"

            val uri = saveRawJpegBytes(bytes, prefix = filePrefix)
                ?: return Result.failure(IllegalStateException("Failed saving Hi-Res JPEG to MediaStore"))

            Log.i(
                hiResTag,
                "Saved Hi-Res: req=${targetSize.width}x${targetSize.height} saved=${savedW}x${savedH} " +
                    "(${String.format(Locale.US, "%.1f", mp)} MP) bytes=${bytes.size} mode=$modeLabel " +
                    "camId=$openCameraId physId=$activePhys"
            )

            Result.success(
                HiResCaptureResult(
                    uri = uri,
                    requestedWidth = targetSize.width,
                    requestedHeight = targetSize.height,
                    savedWidth = savedW,
                    savedHeight = savedH,
                    megapixels = mp,
                    fileBytes = bytes.size,
                    pixelModeLabel = modeLabel,
                    cameraId = openCameraId,
                    activePhysicalId = activePhys,
                    toastMessage = String.format(Locale.US, "Hi-Res saved: %d×%d (%.1f MP)", savedW, savedH, mp)
                )
            )
        } catch (t: Throwable) {
            Log.e(hiResTag, "captureHiResPhoto failed", t)
            Result.failure(t)
        } finally {
            runCatching { session?.close() }
            runCatching { device?.close() }
            runCatching { reader?.close() }
            runCatching { thread.quitSafely() }
        }
    }

    /**
     * Captures a burst of un-recompressed YUV_420_888 frames for Multi-Frame Super-Resolution.
     */
    @SuppressLint("MissingPermission")
    suspend fun captureBurstYuvFrames(
        lens: DetectedLensInfo,
        frameCount: Int,
        flashMode: FlashMode,
        evIndex: Int,
        zoomRatio: Float,
        displayRotationDegrees: Int,
        onFrameCaptured: ((Int, Int) -> Unit)? = null
    ): Result<List<YuvFrameBuffer>> {
        val targetCount = frameCount.coerceIn(2, 6)
        val yuvSize = lens.supportedYuvSizes
            .filter { it.width.toLong() * it.height.toLong() <= 16_000_000L }
            .maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: return Result.failure(IllegalStateException("No suitable YUV burst size available on lens ${lens.identityKey}"))

        val usePhysicalRouting = lens.physicalId != null &&
            !lens.isStandalonePublic &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
        val openCameraId = if (lens.physicalId != null && lens.isStandalonePublic) {
            lens.physicalId
        } else {
            lens.cameraId
        }
        val metaId = if (usePhysicalRouting) lens.physicalId!! else openCameraId

        val thread = HandlerThread("ProCamCam2YuvBurst")
        thread.start()
        val handler = Handler(thread.looper)
        val executor = Executor { cmd -> handler.post(cmd) }
        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        var reader: ImageReader? = null

        return try {
            val chars = runCatching { cameraManager.getCameraCharacteristics(metaId) }.getOrNull()
            val sensorOrientation = chars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val rotDeg = computeJpegOrientation(sensorOrientation, displayRotationDegrees, lens.isFront)
            val zoomRange = chars?.let {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    it.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                } else null
            }

            device = openCameraSuspend(openCameraId, handler)
                ?: return Result.failure(IllegalStateException("Unable to open Camera2 device '$openCameraId' for SR burst"))

            val imgReader = ImageReader.newInstance(
                yuvSize.width,
                yuvSize.height,
                ImageFormat.YUV_420_888,
                (targetCount + 2).coerceAtMost(8)
            )
            reader = imgReader

            val frames = suspendCancellableCoroutine<List<YuvFrameBuffer>> { cont ->
                val collected = mutableListOf<YuvFrameBuffer>()
                val done = AtomicBoolean(false)
                var lastExpNs = 0L
                var lastIso = 0

                imgReader.setOnImageAvailableListener({ rdr ->
                    val img = rdr.acquireNextImage() ?: return@setOnImageAvailableListener
                    try {
                        val fb = YuvFrameBuffer.fromCamera2Image(
                            image = img,
                            rotationDegrees = rotDeg,
                            exposureTimeNs = lastExpNs,
                            iso = lastIso
                        )
                        if (fb != null) {
                            collected.add(fb)
                            onFrameCaptured?.invoke(collected.size, targetCount)
                        }
                        if (collected.size >= targetCount && done.compareAndSet(false, true) && cont.isActive) {
                            cont.resume(collected.toList())
                        }
                    } catch (t: Throwable) {
                        Log.e("[SR_50MP]", "Failed reading YUV burst frame", t)
                    } finally {
                        img.close()
                    }
                }, handler)

                val stateCallback = object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        session = s
                        try {
                            val reqs = List(targetCount) {
                                device!!.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                                    addTarget(imgReader.surface)
                                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                                    set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                                    set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evIndex)
                                    set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL)
                                    set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
                                    set(
                                        CaptureRequest.CONTROL_AE_MODE,
                                        when (flashMode) {
                                            FlashMode.ON -> CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH
                                            FlashMode.AUTO -> CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH
                                            else -> CaptureRequest.CONTROL_AE_MODE_ON
                                        }
                                    )
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && zoomRange != null && !usePhysicalRouting) {
                                        set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatio.coerceIn(zoomRange.lower, zoomRange.upper))
                                    }
                                }.build()
                            }
                            s.captureBurst(
                                reqs,
                                object : CameraCaptureSession.CaptureCallback() {
                                    override fun onCaptureCompleted(
                                        s2: CameraCaptureSession,
                                        request: CaptureRequest,
                                        result: TotalCaptureResult
                                    ) {
                                        result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { lastExpNs = it }
                                        result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { lastIso = it }
                                    }
                                },
                                handler
                            )
                        } catch (t: Throwable) {
                            Log.e("[SR_50MP]", "captureBurst failed", t)
                            if (done.compareAndSet(false, true) && cont.isActive) cont.resume(collected.toList())
                        }
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        Log.e("[SR_50MP]", "SR YUV burst session configure failed")
                        if (done.compareAndSet(false, true) && cont.isActive) cont.resume(emptyList())
                    }
                }

                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        val outCfg = OutputConfiguration(imgReader.surface).apply {
                            if (usePhysicalRouting && lens.physicalId != null) {
                                setPhysicalCameraId(lens.physicalId)
                            }
                        }
                        val sessCfg = SessionConfiguration(
                            SessionConfiguration.SESSION_REGULAR,
                            listOf(outCfg),
                            executor,
                            stateCallback
                        )
                        device!!.createCaptureSession(sessCfg)
                    } else {
                        @Suppress("DEPRECATION")
                        device!!.createCaptureSession(listOf(imgReader.surface), stateCallback, handler)
                    }
                } catch (t: Throwable) {
                    Log.e("[SR_50MP]", "createCaptureSession failed for SR burst", t)
                    if (done.compareAndSet(false, true) && cont.isActive) cont.resume(emptyList())
                }
            }

            if (frames.size < 2) {
                Result.failure(IllegalStateException("Insufficient YUV burst frames captured (${frames.size}/$targetCount)"))
            } else {
                Result.success(frames)
            }
        } catch (t: Throwable) {
            Log.e("[SR_50MP]", "captureBurstYuvFrames failed", t)
            Result.failure(t)
        } finally {
            runCatching { session?.close() }
            runCatching { device?.close() }
            runCatching { reader?.close() }
            runCatching { thread.quitSafely() }
        }
    }

    data class NightBurstResult(
        val frames: List<YuvFrameBuffer>,
        val highlightBracket: YuvFrameBuffer?,
        val planUsed: NightScenePlanner.NightCapturePlan
    )

    /**
     * Captures an adaptive multi-frame uncompressed `YUV_420_888` Night Mode burst using native
     * Camera2 manual sensor exposure controls (slowest practical shutter speed balanced against
     * motion/ISO/highlight protection) plus an optional short-exposure highlight bracket frame
     * for HDR exposure fusion.
     */
    @SuppressLint("MissingPermission")
    suspend fun captureNightBurstYuvFrames(
        lens: DetectedLensInfo,
        plan: NightScenePlanner.NightCapturePlan,
        zoomRatio: Float,
        displayRotationDegrees: Int,
        onFrameCaptured: ((Int, Int) -> Unit)? = null
    ): Result<NightBurstResult> {
        val targetCount = plan.frameCount.coerceIn(4, 24)
        val totalExpected = targetCount + if (plan.captureHighlightBracket) 1 else 0
        val yuvSize = lens.supportedYuvSizes
            .filter { it.width.toLong() * it.height.toLong() <= 13_000_000L }
            .maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: return Result.failure(IllegalStateException("No suitable YUV night capture size on lens ${lens.identityKey}"))

        val usePhysicalRouting = lens.physicalId != null &&
            !lens.isStandalonePublic &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
        val openCameraId = if (lens.physicalId != null && lens.isStandalonePublic) {
            lens.physicalId
        } else {
            lens.cameraId
        }
        val metaId = if (usePhysicalRouting) lens.physicalId!! else openCameraId

        val thread = HandlerThread("ProCamCam2NightBurst").apply { start() }
        val handler = Handler(thread.looper)
        val executor = Executor { cmd -> handler.post(cmd) }
        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        var reader: ImageReader? = null

        return try {
            val chars = runCatching { cameraManager.getCameraCharacteristics(metaId) }.getOrNull()
            val sensorOrientation = chars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val rotDeg = computeJpegOrientation(sensorOrientation, displayRotationDegrees, lens.isFront)
            val zoomRange = chars?.let {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    it.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                } else null
            }

            device = openCameraSuspend(openCameraId, handler)
                ?: return Result.failure(IllegalStateException("Unable to open Camera2 device '$openCameraId' for Night Mode"))

            val imgReader = ImageReader.newInstance(
                yuvSize.width,
                yuvSize.height,
                ImageFormat.YUV_420_888,
                6
            )
            reader = imgReader

            val captured = suspendCancellableCoroutine<Pair<List<YuvFrameBuffer>, YuvFrameBuffer?>> { cont ->
                val mainFrames = mutableListOf<YuvFrameBuffer>()
                var highlightFrame: YuvFrameBuffer? = null
                val done = AtomicBoolean(false)
                var receivedCount = 0
                var lastExpNs = plan.exposureTimeNs
                var lastIso = plan.iso

                imgReader.setOnImageAvailableListener({ rdr ->
                    val img = rdr.acquireNextImage() ?: return@setOnImageAvailableListener
                    try {
                        val fb = YuvFrameBuffer.fromCamera2Image(
                            image = img,
                            rotationDegrees = rotDeg,
                            exposureTimeNs = lastExpNs,
                            iso = lastIso
                        )
                        if (fb != null) {
                            receivedCount++
                            if (plan.captureHighlightBracket && receivedCount == totalExpected) {
                                highlightFrame = fb
                            } else {
                                mainFrames.add(fb)
                            }
                            onFrameCaptured?.invoke(receivedCount, totalExpected)
                        }
                        if (receivedCount >= totalExpected && done.compareAndSet(false, true) && cont.isActive) {
                            cont.resume(mainFrames.toList() to highlightFrame)
                        }
                    } catch (t: Throwable) {
                        Log.e("[NIGHT_MODE]", "Failed reading night YUV frame", t)
                    } finally {
                        img.close()
                    }
                }, handler)

                val stateCallback = object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        session = s
                        try {
                            val requests = mutableListOf<CaptureRequest>()
                            repeat(targetCount) {
                                requests.add(
                                    device!!.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                                        addTarget(imgReader.surface)
                                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                                        set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                                        set(CaptureRequest.CONTROL_AWB_LOCK, it > 0)
                                        set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL)
                                        set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
                                        if (plan.useManualExposure) {
                                            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                                            set(CaptureRequest.SENSOR_EXPOSURE_TIME, plan.exposureTimeNs)
                                            set(CaptureRequest.SENSOR_SENSITIVITY, plan.iso)
                                        } else {
                                            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                                            set(CaptureRequest.CONTROL_AE_LOCK, it > 0)
                                        }
                                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && zoomRange != null && !usePhysicalRouting) {
                                            set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatio.coerceIn(zoomRange.lower, zoomRange.upper))
                                        }
                                    }.build()
                                )
                            }
                            if (plan.captureHighlightBracket) {
                                requests.add(
                                    device!!.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                                        addTarget(imgReader.surface)
                                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                                        set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                                        set(CaptureRequest.CONTROL_AWB_LOCK, true)
                                        set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL)
                                        set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
                                        if (plan.useManualExposure) {
                                            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                                            set(CaptureRequest.SENSOR_EXPOSURE_TIME, plan.highlightExposureTimeNs)
                                            set(CaptureRequest.SENSOR_SENSITIVITY, plan.iso)
                                        } else {
                                            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                                            set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, -4)
                                        }
                                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && zoomRange != null && !usePhysicalRouting) {
                                            set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatio.coerceIn(zoomRange.lower, zoomRange.upper))
                                        }
                                    }.build()
                                )
                            }

                            s.captureBurst(
                                requests,
                                object : CameraCaptureSession.CaptureCallback() {
                                    override fun onCaptureCompleted(
                                        s2: CameraCaptureSession,
                                        request: CaptureRequest,
                                        result: TotalCaptureResult
                                    ) {
                                        result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { lastExpNs = it }
                                        result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { lastIso = it }
                                    }
                                },
                                handler
                            )
                        } catch (t: Throwable) {
                            Log.e("[NIGHT_MODE]", "Night captureBurst failed", t)
                            if (done.compareAndSet(false, true) && cont.isActive) {
                                cont.resume(mainFrames.toList() to highlightFrame)
                            }
                        }
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        Log.e("[NIGHT_MODE]", "Night YUV burst session configure failed")
                        if (done.compareAndSet(false, true) && cont.isActive) {
                            cont.resume(emptyList<YuvFrameBuffer>() to null)
                        }
                    }
                }

                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        val outCfg = OutputConfiguration(imgReader.surface).apply {
                            if (usePhysicalRouting && lens.physicalId != null) {
                                setPhysicalCameraId(lens.physicalId)
                            }
                        }
                        device!!.createCaptureSession(
                            SessionConfiguration(SessionConfiguration.SESSION_REGULAR, listOf(outCfg), executor, stateCallback)
                        )
                    } else {
                        @Suppress("DEPRECATION")
                        device!!.createCaptureSession(listOf(imgReader.surface), stateCallback, handler)
                    }
                } catch (t: Throwable) {
                    Log.e("[NIGHT_MODE]", "createCaptureSession failed for Night burst", t)
                    if (done.compareAndSet(false, true) && cont.isActive) {
                        cont.resume(emptyList<YuvFrameBuffer>() to null)
                    }
                }
            }

            if (captured.first.size < 2) {
                Result.failure(IllegalStateException("Insufficient night YUV frames captured (${captured.first.size}/$targetCount)"))
            } else {
                Result.success(NightBurstResult(captured.first, captured.second, plan))
            }
        } catch (t: Throwable) {
            Log.e("[NIGHT_MODE]", "captureNightBurstYuvFrames failed", t)
            Result.failure(t)
        } finally {
            runCatching { session?.close() }
            runCatching { device?.close() }
            runCatching { reader?.close() }
            runCatching { thread.quitSafely() }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun openCameraSuspend(cameraId: String, handler: Handler): CameraDevice? =
        suspendCancellableCoroutine { cont ->
            try {
                cameraManager.openCamera(
                    cameraId,
                    object : CameraDevice.StateCallback() {
                        override fun onOpened(camera: CameraDevice) {
                            if (cont.isActive) cont.resume(camera) else camera.close()
                        }

                        override fun onDisconnected(camera: CameraDevice) {
                            camera.close()
                            if (cont.isActive) cont.resume(null)
                        }

                        override fun onError(camera: CameraDevice, error: Int) {
                            Log.e(hiResTag, "openCamera('$cameraId') error=$error")
                            camera.close()
                            if (cont.isActive) cont.resume(null)
                        }
                    },
                    handler
                )
            } catch (t: Throwable) {
                Log.e(hiResTag, "openCamera('$cameraId') threw", t)
                if (cont.isActive) cont.resume(null)
            }
        }

    private fun saveRawJpegBytes(bytes: ByteArray, prefix: String): Uri? {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "$prefix$ts")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/ProCamera")
            }
        }
        val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)
            ?: return null
        val ok = runCatching {
            context.contentResolver.openOutputStream(uri)?.use { out ->
                out.write(bytes)
                out.flush()
            } != null
        }.getOrDefault(false)
        if (!ok) {
            runCatching { context.contentResolver.delete(uri, null, null) }
            return null
        }
        return uri
    }

    private fun computeJpegOrientation(
        sensorOrientation: Int,
        displayRotationDegrees: Int,
        isFront: Boolean
    ): Int {
        return if (isFront) {
            (sensorOrientation + displayRotationDegrees) % 360
        } else {
            (sensorOrientation - displayRotationDegrees + 360) % 360
        }
    }
}
