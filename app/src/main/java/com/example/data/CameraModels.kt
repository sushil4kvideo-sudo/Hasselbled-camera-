package com.example.data

import android.net.Uri
import androidx.annotation.StringRes
import com.example.R
import com.example.camera.LogProfile
import com.example.camera.LutPreset
import com.example.camera.LutRepository
import com.example.camera.MasterControlMode
import com.example.camera.MasterFormat
import com.example.camera.MasterStylePreset
import com.example.camera.MasterStyleRegistry
import com.example.camera.NormalizedFaceRect
import com.example.camera.VideoColorCaps

enum class PrimaryMode(@StringRes val labelRes: Int) {
    PRO(R.string.mode_pro),
    VIDEO(R.string.mode_video),
    PHOTO(R.string.mode_photo),
    PORTRAIT(R.string.mode_portrait),
    MORE(R.string.mode_more)
}

enum class MoreSubMode(@StringRes val labelRes: Int, val isVideoMode: Boolean = false) {
    NIGHT(R.string.mode_night),
    HI_RES(R.string.mode_hi_res),
    PANO(R.string.mode_pano),
    MACRO(R.string.mode_macro),
    PRO_VIDEO(R.string.mode_pro_video, isVideoMode = true),
    PORTRAIT_VIDEO(R.string.mode_portrait_video, isVideoMode = true),
    SLO_MO(R.string.mode_slo_mo, isVideoMode = true),
    TIME_LAPSE(R.string.mode_time_lapse, isVideoMode = true),
    TEXT(R.string.mode_text),
    TILT_SHIFT(R.string.mode_tilt_shift)
}

enum class FlashMode(val label: String) {
    OFF("Off"),
    ON("On"),
    AUTO("Auto"),
    ALWAYS_ON("Always on")
}

enum class AspectRatioOption(val label: String, val ratio: Float) {
    RATIO_4_3("4:3", 3f / 4f),
    RATIO_16_9("16:9", 9f / 16f),
    RATIO_1_1("1:1", 1f),
    FULL("Full", 9f / 19.5f)
}

enum class VideoResolution(val label: String, val shortLabel: String) {
    RES_720P("720p", "720"),
    RES_1080P("1080p", "1080"),
    RES_4K("4K", "4K")
}

enum class VideoFrameRate(val label: String, val value: Int) {
    FPS_24("24fps", 24),
    FPS_30("30fps", 30),
    FPS_60("60fps", 60),
    FPS_90("90fps", 90),
    FPS_120("120fps", 120),
    FPS_180("180fps", 180),
    FPS_240("240fps", 240),
    FPS_480("480fps", 480),
    FPS_960("960fps", 960);

    companion object {
        fun fromValue(fps: Int): VideoFrameRate? = entries.firstOrNull { it.value == fps }
    }
}

data class SlowMoCapabilityInfo(
    val width: Int,
    val height: Int,
    val resolution: VideoResolution,
    val captureFps: Int,
    val playbackFps: Int = 30,
    val isConstrainedHighSpeed: Boolean,
    val codecName: String? = null
) {
    val slowFactor: Float
        get() = (captureFps.toFloat() / playbackFps.coerceAtLeast(1).toFloat())
}

data class TimeLapseIntervalOption(
    val id: String,
    val label: String,
    val intervalSeconds: Double,
    val defaultOutputFps: Int = 30
) {
    val captureFps: Double
        get() = 1.0 / intervalSeconds.coerceAtLeast(0.05)

    fun speedupFactor(outputFps: Int = defaultOutputFps): Double =
        intervalSeconds.coerceAtLeast(0.05) * outputFps.coerceAtLeast(1)
}

enum class TimerOption(val label: String, val seconds: Int) {
    OFF("Off", 0),
    SEC_3("3s", 3),
    SEC_10("10s", 10)
}

enum class ShootingMethod(val label: String) {
    TAP("Tap"),
    PALM("Palm"),
    VOICE("Voice")
}

enum class ProParam(val label: String, val hasAuto: Boolean) {
    ISO("ISO", true),
    SHUTTER("S", true),
    EV("EV", false),
    FOCUS("MF", true),
    WB("WB", true),
    APERTURE("F", true)
}

enum class ActivePanel {
    NONE,
    FLASH,
    EV,
    ZOOM_DIAL,
    QUICK_SETTINGS,
    VIDEO_QUALITY,
    ASPECT_PICKER,
    TIMER_PICKER,
    SHOOTING_PICKER,
    PORTRAIT_BLUR_PICKER,
    NIGHT_FRAMES_PICKER,
    PRO_SLIDER,
    INFO_OVERLAY,
    MODE_EDITOR,
    LOG_PANEL,
    LUT_PANEL,
    MASTER_STYLE_PICKER,
    MASTER_FORMAT_PICKER,
    FACE_BEAUTY_PANEL,
    PORTRAIT_STYLE_PICKER
}

enum class CompositionGrid(val label: String) {
    OFF("Off"),
    GRID_3X3("3×3 Grid"),
    GOLDEN_RATIO("Golden ratio"),
    DIAGONAL("Diagonal")
}

enum class VolumeAction(val label: String) {
    SHUTTER("Shutter"),
    ZOOM("Zoom"),
    VOLUME("Volume")
}

enum class PhotoOrientation(val label: String) {
    FOLLOW_SYSTEM("Follow system"),
    PORTRAIT("Portrait"),
    LANDSCAPE("Landscape")
}

enum class PhotoFormat(val label: String) {
    JPEG("JPEG"),
    HEIF("HEIF (where supported)")
}

enum class SettingsTab {
    GENERAL,
    PHOTO
}

enum class QuickMenuSource {
    SIX_DOT,
    MODE_SELECTOR
}

data class CameraSettings(
    val watermarkEnabled: Boolean = false,
    val watermarkText: String = "Shot on Pro Camera",
    val compositionGrid: CompositionGrid = CompositionGrid.OFF,
    val showLevelIndicator: Boolean = false,
    val shutterSound: Boolean = true,
    val mirrorSelfie: Boolean = true,
    val locationTags: Boolean = true,
    val photoFormat: PhotoFormat = PhotoFormat.JPEG,
    val preserveSettings: Boolean = false,
    val volumeButtonAction: VolumeAction = VolumeAction.SHUTTER,
    val photoOrientation: PhotoOrientation = PhotoOrientation.FOLLOW_SYSTEM,
    val quickLaunch: Boolean = false,
    val hdrEnabled: Boolean = true,
    val touchToCapture: Boolean = false,
    val saveRawInPro: Boolean = false,
    val videoStabilization: Boolean = true,
    val recordAudio: Boolean = true,
    val hapticFeedback: Boolean = true,
    // Keep the alternate rear ultra-wide/main sensor streaming for instant Photo and Video handoff when hardware permits.
    val instantLensSwitchEnabled: Boolean = false,
    val uiScalePercent: Int = 100,
    // Pro Video LOG / 10-bit HEVC / BT.2020 settings
    val proVideoLogProfile: String = LogProfile.OFF.name,
    val proVideo10BitHevc: Boolean = true,
    // Pro Video LUT settings
    val proVideoLutEnabled: Boolean = false,
    val proVideoLutId: String = LutRepository.ID_OLOG_TO_709,
    val proVideoLutIntensity: Float = 1.0f,
    val proVideoMonitoringLut: Boolean = true,
    val proVideoBakedLut: Boolean = false,
    // High Resolution 50MP multi-frame super-resolution setting
    val hiResMultiFrameEnabled: Boolean = true,
    // MASTER mode dedicated settings
    val masterControlMode: String = MasterControlMode.AUTO.name,
    val masterFormat: String = MasterFormat.JPEG.name,
    val masterStyleId: String = MasterStyleRegistry.ID_NATURAL,
    val masterAutoNight: Boolean = false,
    // Portrait & Portrait Video Face Beauty (0.0 = OFF, 0.01..1.0 = adjustable natural smoothing)
    val portraitFaceBeautyLevel: Float = 0.0f,
    // Optical bokeh character (NATURAL or CREAMY)
    val portraitBokehStyle: String = com.example.camera.PortraitBokehStyle.NATURAL.name,
    // Experimental on-device ~5 FPS intelligent auto exposure correction
    val aiAutoExposureEnabled: Boolean = false,
    // Real-ESRGAN General-x4v3 4x AI super-resolution for zoomed photos
    val aiZoomEnhanceEnabled: Boolean = false,
    // Special Video (multi-lens simultaneous capture) virtual telephoto track setting
    val specialVideoVirtualTelephoto: Boolean = false,
    // Top-Off Zoom persisted defaults matching Camera Pro
    val topOffZoomFactor: Float = 2.0f,
    val topOffJoystickSpeed: Float = 1.0f,
    val topOffShowLatency: Boolean = false,
    val topOffCustomPresetsJson: String = ""
)

data class RearLensUiOption(
    val index: Int,
    val cameraId: String,
    val physicalId: String?,
    val label: String,
    val zoomEquivalent: Float,
    val isUltraWide: Boolean,
    val isTelephoto: Boolean,
    val switchMethodLabel: String,
    val accessNote: String? = null,
    /** Upper bound of this sensor's local digital zoom ratio. */
    val maxZoomRatio: Float = 10f
)

data class CameraHardwareCaps(
    val sensorName: String = "Primary Camera",
    val activeCameraId: String = "0",
    val activePhysicalId: String? = null,
    val activePhysicalIdVerified: String? = null,
    val minZoom: Float = 1.0f,
    val maxZoom: Float = 10f,
    val hasUltraWide: Boolean = false,
    val hasTelephoto: Boolean = false,
    val hasFlash: Boolean = true,
    val evMinIndex: Int = -6,
    val evMaxIndex: Int = 6,
    val evStep: Float = 0.33f,
    val isoMin: Int = 100,
    val isoMax: Int = 3200,
    val minExposureTimeNs: Long = 250_000L,
    val maxExposureTimeNs: Long = 1_000_000_000L,
    val minFocusDistance: Float = 10f,
    val supportsManualSensor: Boolean = false,
    val supportsManualFocus: Boolean = false,
    val supportsRawSensor: Boolean = false,
    val supportsSustainedRawVideo: Boolean = false,
    val supportsVideoStabilization: Boolean = false,
    val supportsGyroEis: Boolean = false,
    val supportsOis: Boolean = false,
    val ultraHighResSupported: Boolean = false,
    val maxJpegLabel: String? = null,
    val supports4kVideo: Boolean = false,
    val supports60fps: Boolean = false,
    val supportedVideoResolutions: List<VideoResolution> = listOf(VideoResolution.RES_720P, VideoResolution.RES_1080P),
    val supportedFpsByRes: Map<VideoResolution, List<VideoFrameRate>> = mapOf(
        VideoResolution.RES_720P to listOf(VideoFrameRate.FPS_30),
        VideoResolution.RES_1080P to listOf(VideoFrameRate.FPS_30)
    ),
    val availableLensCount: Int = 2,
    val rearLensLabels: List<String> = listOf("1×"),
    val rearLensOptions: List<RearLensUiOption> = emptyList(),
    val auxiliaryNote: String? = null,
    val publicCameraIds: List<String> = emptyList(),
    val logicalPhysicalMap: Map<String, Set<String>> = emptyMap(),
    val apertureLabel: String = "f/1.8",
    val focalLengthMm: String = "24 mm",
    val lastVideoPipelineStatus: String? = null,
    val lastPhotoCaptureInfo: String? = null,
    val videoColorCaps: VideoColorCaps = VideoColorCaps(),
    val availableApertures: List<Float> = emptyList(),
    val activeLensRoute: String = "CameraX",
    val physicalIdErrors: Map<String, String> = emptyMap(),
    val lastLensSwitchError: String? = null,
    val lastYuvStageLabel: String? = null,
    val requestedVsActualVideoSummary: String? = null,
    val slowMoCapabilities: List<SlowMoCapabilityInfo> = emptyList(),
    val supportedTimeLapseResolutions: List<VideoResolution> = emptyList(),
    val supportedTimeLapsePlaybackFps: List<VideoFrameRate> = listOf(VideoFrameRate.FPS_24, VideoFrameRate.FPS_30),
    val supportedTimeLapseIntervals: List<TimeLapseIntervalOption> = emptyList(),
    val lastNightCaptureSummary: String? = null,
    val lastSuperResSummary: String? = null
)

data class FocusPointUi(
    val x: Float,
    val y: Float,
    val key: Long
)

data class CameraUiState(
    val primaryMode: PrimaryMode = PrimaryMode.PHOTO,
    val activeMoreSubMode: MoreSubMode? = null,
    val isFrontCamera: Boolean = false,
    val selectedRearLensIndex: Int = 0,
    val flashMode: FlashMode = FlashMode.OFF,
    val evValue: Float = 0.0f,
    val zoomRatio: Float = 1.0f,
    val aspectRatio: AspectRatioOption = AspectRatioOption.RATIO_4_3,
    val actionModeEnabled: Boolean = false,
    val timerOption: TimerOption = TimerOption.OFF,
    val shootingMethod: ShootingMethod = ShootingMethod.TAP,
    val videoResolution: VideoResolution = VideoResolution.RES_1080P,
    val videoFrameRate: VideoFrameRate = VideoFrameRate.FPS_30,
    val timeLapseIntervalSec: Double = 1.0,
    val portraitBlurLevel: Float = 0.55f,
    val nightBurstFrames: Int = 5,
    val nightTripodMode: Boolean = false,
    val isProcessingCapture: Boolean = false,
    val panoCapturedCount: Int = 0,
    val panoPanRight: Boolean = true,
    val proVideoToolsVisible: Boolean = false,
    val activePanel: ActivePanel = ActivePanel.NONE,
    val quickMenuSource: QuickMenuSource = QuickMenuSource.SIX_DOT,
    val isSettingsOpen: Boolean = false,
    val activeSettingsTab: SettingsTab = SettingsTab.GENERAL,
    val isRecording: Boolean = false,
    val recordingDurationSec: Long = 0L,
    val countdownSec: Int = 0,
    val lastCapturedUri: Uri? = null,
    val isCapturingFlash: Boolean = false,
    val focusPoint: FocusPointUi? = null,
    // PRO manual parameters
    val selectedProParam: ProParam = ProParam.ISO,
    val isoAuto: Boolean = true,
    val isoValue: Int = 100,
    val shutterAuto: Boolean = true,
    val shutterSpeedDenom: Int = 50,
    val focusAuto: Boolean = true,
    val focusValue: Float = 0.0f,
    val wbAuto: Boolean = true,
    val wbKelvin: Int = 2000,
    val apertureAuto: Boolean = true,
    val apertureValue: Float? = null,
    // Live tracked faces for Portrait / Portrait Video Face Beauty + proximity hint
    val trackedFaces: List<NormalizedFaceRect> = emptyList(),
    val subjectHint: String? = null,
    // Extra mode visual state
    val tiltShiftPos: Float = 0.5f,
    val scanOverlayText: String? = null,
    val statusToast: String? = null,
    val lastLensSwitchDiagnostic: String? = null,
    // Hardware & settings
    val hardwareCaps: CameraHardwareCaps = CameraHardwareCaps(),
    val settings: CameraSettings = CameraSettings(),
    val lutPresets: List<LutPreset> = emptyList(),
    val processingLabel: String? = null,
    // Experimental AI Auto Exposure & manual exposure teaching live state
    val aiAeSceneLabel: String = "Normal AE",
    val aiAeDeltaEv: Float = 0f,
    val aiAeMatchedConfidence: Float = 0f,
    val aiAeHighlightRisk: Float = 0f,
    val aiAeShadowRisk: Float = 0f,
    val aiAeTeachingActive: Boolean = false,
    val aiAeTeachingOriginalEv: Float = 0f,
    val aiAeTeachingTargetEv: Float = 0f,
    val aiAeLearnedCount: Int = 0,
    val videoEdit: com.example.camera.VideoEditParams = com.example.camera.VideoEditParams.DEFAULT,
    val aiZoomDiagnostics: com.example.camera.AiZoomDiagnostics = com.example.camera.AiZoomDiagnostics(),
    // Special Video (simultaneous 0.5x + 1x + optional 3.5x multi-lens recording)
    val specialVideoEnabled: Boolean = false,
    val specialVideoActiveLensZoom: Float = 1.0f,
    val specialVideoShowUltraWidePreview: Boolean = true,
    val resolutionBeforeSpecialVideo: VideoResolution? = null,
    val specialVideoFinalizing: Boolean = false,
    val specialVideoStatus: String? = null,
    // Top-Off Zoom (real-time GPU crop + pan + roll + presets)
    val topOffZoomEnabled: Boolean = false,
    val topOffZoomFactor: Float = 2.0f,
    val topOffZoomLockedRatio: Float = Float.NaN,
    val topOffPanX: Float = 0.0f,
    val topOffPanY: Float = 0.0f,
    val topOffRollDegrees: Float = 0.0f,
    val topOffPanLatencyMs: Float = 0.0f,
    val topOffActivePresetId: String? = null,
    val topOffPositionLockActive: Boolean = false,
    val topOffImplicitFromPositionLock: Boolean = false,
    // In-app Gallery overlay state
    val isGalleryOpen: Boolean = false,
    val primaryModeOrder: List<PrimaryMode> = listOf(
        PrimaryMode.PRO,
        PrimaryMode.VIDEO,
        PrimaryMode.PHOTO,
        PrimaryMode.PORTRAIT,
        PrimaryMode.MORE
    )
) {
    val isVideoActive: Boolean
        get() = primaryMode == PrimaryMode.VIDEO || (activeMoreSubMode?.isVideoMode == true)

    val isSlowMoActive: Boolean
        get() = activeMoreSubMode == MoreSubMode.SLO_MO

    val isTimeLapseActive: Boolean
        get() = activeMoreSubMode == MoreSubMode.TIME_LAPSE

    val isNativeSurfaceVideoActive: Boolean
        get() = isSlowMoActive || isTimeLapseActive

    val isYuvVideoActive: Boolean
        get() = isVideoActive && !isNativeSurfaceVideoActive

    val isProActive: Boolean
        get() = primaryMode == PrimaryMode.PRO || activeMoreSubMode == MoreSubMode.PRO_VIDEO

    val isPortraitActive: Boolean
        get() = primaryMode == PrimaryMode.PORTRAIT || activeMoreSubMode == MoreSubMode.PORTRAIT_VIDEO

    val isMasterMode: Boolean
        get() = primaryMode == PrimaryMode.PRO && activeMoreSubMode == null

    val activeMasterControlMode: MasterControlMode
        get() = MasterControlMode.fromStorage(settings.masterControlMode)

    val activeMasterFormat: MasterFormat
        get() = MasterFormat.fromStorage(settings.masterFormat)

    val activeMasterStyle: MasterStylePreset
        get() = MasterStyleRegistry.getById(settings.masterStyleId)

    val effectiveAspectRatio: AspectRatioOption
        get() = when {
            isVideoActive -> AspectRatioOption.RATIO_16_9
            else -> aspectRatio
        }

    val activeLogProfile: LogProfile
        get() = if (activeMoreSubMode == MoreSubMode.PRO_VIDEO) {
            LogProfile.fromStorage(settings.proVideoLogProfile)
        } else {
            LogProfile.OFF
        }

    val activeLutPreset: LutPreset?
        get() = lutPresets.firstOrNull { it.id == settings.proVideoLutId }
            ?: lutPresets.firstOrNull()

    val activePortraitBokehStyle: com.example.camera.PortraitBokehStyle
        get() = com.example.camera.PortraitBokehStyle.fromStorage(settings.portraitBokehStyle)

    val useGlLutPreview: Boolean
        get() = (activeMoreSubMode == MoreSubMode.PRO_VIDEO &&
            (activeLogProfile.isLog || (settings.proVideoLutEnabled && (settings.proVideoMonitoringLut || settings.proVideoBakedLut)))) ||
            (!isVideoActive && !isNativeSurfaceVideoActive)
}
