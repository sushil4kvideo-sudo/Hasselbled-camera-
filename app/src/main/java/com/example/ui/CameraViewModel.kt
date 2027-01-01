package com.example.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.camera.AiAutoExposureController
import com.example.camera.AiExposureDecision
import com.example.camera.AiExposureProfileCodec
import com.example.camera.AiZoomDiagnostics
import com.example.camera.LearnedExposureProfile
import com.example.camera.LogProfile
import com.example.camera.LutRepository
import com.example.camera.MasterControlMode
import com.example.camera.MasterFormat
import com.example.camera.MasterStyleRegistry
import com.example.camera.NormalizedFaceRect
import com.example.camera.SceneLightingFeatures
import com.example.data.ActivePanel
import com.example.data.AspectRatioOption
import com.example.data.CameraHardwareCaps
import com.example.data.CameraSettings
import com.example.data.CameraUiState
import com.example.data.CompositionGrid
import com.example.data.FlashMode
import com.example.data.FocusPointUi
import com.example.data.MoreSubMode
import com.example.data.PrimaryMode
import com.example.data.ProParam
import com.example.data.QuickMenuSource
import com.example.data.SettingsRepository
import com.example.data.SettingsTab
import com.example.data.ShootingMethod
import com.example.data.TimerOption
import com.example.data.VideoFrameRate
import com.example.data.VideoResolution
import com.example.data.VolumeAction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class CameraViewModel(application: Application) : AndroidViewModel(application) {

    private val settingsRepo = SettingsRepository(application.applicationContext)
    val lutRepository = LutRepository(application.applicationContext)

    private val _uiState = MutableStateFlow(CameraUiState(lutPresets = lutRepository.builtInPresets))
    val uiState: StateFlow<CameraUiState> = _uiState.asStateFlow()

    private val _learnedAiProfiles = MutableStateFlow<List<LearnedExposureProfile>>(emptyList())
    val learnedAiProfiles: StateFlow<List<LearnedExposureProfile>> = _learnedAiProfiles.asStateFlow()

    @Volatile private var latestAiFeatures: SceneLightingFeatures? = null
    @Volatile private var teachingFeaturesSnapshot: SceneLightingFeatures? = null
    private var savedNormalVideoResolution: VideoResolution? = null
    private var videoEditUserModifiedSinceLaunch: Boolean = false
    private var userSelectedVideoResolution: Boolean = false
    private var userSelectedVideoFrameRate: Boolean = false

    private var timerJob: Job? = null
    private var recordingTickerJob: Job? = null
    private var toastJob: Job? = null

    init {
        viewModelScope.launch(Dispatchers.IO) {
            var loggedFirstSettings = false
            settingsRepo.settingsFlow.collect { saved ->
                if (!loggedFirstSettings) {
                    loggedFirstSettings = true
                    com.example.camera.StartupProfiler.markMilestone("Settings DataStore loaded")
                }
                _uiState.update { it.copy(settings = saved) }
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            settingsRepo.videoEditFlow.collect { saved ->
                if (!videoEditUserModifiedSinceLaunch) {
                    _uiState.update { it.copy(videoEdit = saved) }
                }
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            settingsRepo.aiExposureProfilesFlow.collect { encoded ->
                val decoded = AiExposureProfileCodec.decode(encoded)
                _learnedAiProfiles.value = decoded
                _uiState.update { it.copy(aiAeLearnedCount = decoded.size) }
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            // Delay custom .cube directory scan slightly so cold-start I/O serves camera & settings first.
            delay(150L)
            refreshLutPresets()
        }
    }

    fun refreshLutPresets() {
        viewModelScope.launch {
            val all = withContext(Dispatchers.IO) { lutRepository.listAllPresets() }
            _uiState.update { state ->
                val stillExists = all.any { it.id == state.settings.proVideoLutId }
                state.copy(
                    lutPresets = all,
                    settings = if (stillExists) state.settings else state.settings.copy(proVideoLutId = LutRepository.ID_OLOG_TO_709)
                )
            }
        }
    }

    fun selectPrimaryMode(mode: PrimaryMode) {
        if (_uiState.value.isRecording || _uiState.value.isProcessingCapture) return
        _uiState.update { state ->
            val leavingPortraitVideo = state.activeMoreSubMode == MoreSubMode.PORTRAIT_VIDEO
            val (nextRes, nextFps) = when {
                mode == PrimaryMode.VIDEO && !userSelectedVideoResolution -> {
                    if (leavingPortraitVideo) savedNormalVideoResolution = null
                    val (defaultRes, defaultFps) = selectDefaultNormalVideoConfig(state.hardwareCaps)
                    val fpsAllowed = state.hardwareCaps.supportedFpsByRes[defaultRes].orEmpty()
                    val resolvedFps = if (userSelectedVideoFrameRate && fpsAllowed.contains(state.videoFrameRate)) {
                        state.videoFrameRate
                    } else defaultFps
                    defaultRes to resolvedFps
                }
                leavingPortraitVideo -> {
                    val restored = (savedNormalVideoResolution?.also { savedNormalVideoResolution = null }) ?: state.videoResolution
                    val fpsAllowed = state.hardwareCaps.supportedFpsByRes[restored].orEmpty()
                    val resolvedFps = if (fpsAllowed.isNotEmpty() && !fpsAllowed.contains(state.videoFrameRate)) {
                        if (fpsAllowed.contains(VideoFrameRate.FPS_30)) VideoFrameRate.FPS_30 else fpsAllowed.first()
                    } else state.videoFrameRate
                    restored to resolvedFps
                }
                else -> state.videoResolution to state.videoFrameRate
            }
            state.copy(
                primaryMode = mode,
                activeMoreSubMode = null,
                activePanel = ActivePanel.NONE,
                panoCapturedCount = 0,
                proVideoToolsVisible = false,
                videoResolution = nextRes,
                videoFrameRate = nextFps,
                zoomRatio = if (mode == PrimaryMode.VIDEO) 1.0f else state.zoomRatio,
                topOffPositionLockActive = if (mode == PrimaryMode.VIDEO) state.topOffPositionLockActive else false,
                topOffImplicitFromPositionLock = if (mode == PrimaryMode.VIDEO) state.topOffImplicitFromPositionLock else false,
                topOffZoomEnabled = if (mode == PrimaryMode.VIDEO) state.topOffZoomEnabled else false,
                topOffActivePresetId = if (mode == PrimaryMode.VIDEO) state.topOffActivePresetId else null,
                specialVideoEnabled = if (mode == PrimaryMode.VIDEO) state.specialVideoEnabled else false,
            )
        }
    }

    fun exitMoreSubMode() {
        if (_uiState.value.isRecording || _uiState.value.isProcessingCapture) return
        _uiState.update { state ->
            val leavingPortraitVideo = state.activeMoreSubMode == MoreSubMode.PORTRAIT_VIDEO
            val restoredRes = if (leavingPortraitVideo) {
                (savedNormalVideoResolution?.also { savedNormalVideoResolution = null }) ?: state.videoResolution
            } else state.videoResolution
            state.copy(
                primaryMode = PrimaryMode.PHOTO,
                activeMoreSubMode = null,
                activePanel = ActivePanel.NONE,
                panoCapturedCount = 0,
                proVideoToolsVisible = false,
                videoResolution = restoredRes,
                topOffPositionLockActive = false,
                topOffImplicitFromPositionLock = false,
                topOffZoomEnabled = false,
                topOffActivePresetId = null,
                specialVideoEnabled = false,
            )
        }
    }

    fun togglePanoDirection() {
        if (_uiState.value.isProcessingCapture || _uiState.value.panoCapturedCount > 0) return
        _uiState.update { it.copy(panoPanRight = !it.panoPanRight) }
    }

    fun setPanoCapturedCount(count: Int) {
        _uiState.update { it.copy(panoCapturedCount = count.coerceIn(0, 3)) }
    }

    fun toggleProVideoTools() {
        _uiState.update { it.copy(proVideoToolsVisible = !it.proVideoToolsVisible) }
    }

    fun selectMoreSubMode(subMode: MoreSubMode) {
        _uiState.update { state ->
            val enteringPortraitVideo = subMode == MoreSubMode.PORTRAIT_VIDEO &&
                state.activeMoreSubMode != MoreSubMode.PORTRAIT_VIDEO
            val leavingPortraitVideo = state.activeMoreSubMode == MoreSubMode.PORTRAIT_VIDEO &&
                subMode != MoreSubMode.PORTRAIT_VIDEO
            val nextRes = when {
                enteringPortraitVideo -> {
                    savedNormalVideoResolution = state.videoResolution
                    VideoResolution.RES_1080P
                }
                subMode == MoreSubMode.PORTRAIT_VIDEO -> VideoResolution.RES_1080P
                leavingPortraitVideo -> (savedNormalVideoResolution?.also { savedNormalVideoResolution = null }) ?: state.videoResolution
                else -> state.videoResolution
            }
            val fpsAllowed = state.hardwareCaps.supportedFpsByRes[nextRes].orEmpty()
            val nextFps = if (fpsAllowed.isNotEmpty() && !fpsAllowed.contains(state.videoFrameRate)) {
                if (fpsAllowed.contains(VideoFrameRate.FPS_30)) VideoFrameRate.FPS_30 else fpsAllowed.first()
            } else state.videoFrameRate
            val supportsTopOffAndPosLock = subMode == MoreSubMode.PRO_VIDEO || subMode == MoreSubMode.PORTRAIT_VIDEO
            state.copy(
                primaryMode = PrimaryMode.MORE,
                activeMoreSubMode = subMode,
                activePanel = ActivePanel.NONE,
                panoCapturedCount = 0,
                proVideoToolsVisible = false,
                videoResolution = nextRes,
                videoFrameRate = nextFps,
                topOffPositionLockActive = if (supportsTopOffAndPosLock) state.topOffPositionLockActive else false,
                topOffImplicitFromPositionLock = if (supportsTopOffAndPosLock) state.topOffImplicitFromPositionLock else false,
                topOffZoomEnabled = if (supportsTopOffAndPosLock) state.topOffZoomEnabled else false,
                topOffActivePresetId = if (supportsTopOffAndPosLock) state.topOffActivePresetId else null,
                specialVideoEnabled = false,
            )
        }
        val notice = when (subMode) {
            MoreSubMode.PANO -> null
            MoreSubMode.HI_RES -> if (_uiState.value.settings.hiResMultiFrameEnabled) {
                "50MP 4-Frame Super Resolution active"
            } else {
                "High-resolution sensor output enabled"
            }
            MoreSubMode.NIGHT -> "Night multi-frame capture ready (${_uiState.value.nightBurstFrames} frames)"
            MoreSubMode.MACRO -> "Close macro focus locked where supported"
            MoreSubMode.SLO_MO -> "High-fps recording limited to device hardware"
            MoreSubMode.TIME_LAPSE -> "Time-lapse ready"
            MoreSubMode.TEXT -> "Document clarity enhancement active"
            MoreSubMode.TILT_SHIFT -> "Drag band to focus — blur applied on capture"
            MoreSubMode.PRO_VIDEO -> null
            MoreSubMode.PORTRAIT_VIDEO -> "Portrait Video — 1080p live bokeh & Face Beauty ready"
        }
        if (notice != null) showToast(notice)
    }

    fun togglePanel(panel: ActivePanel) {
        _uiState.update {
            val opening = it.activePanel != panel
            it.copy(
                activePanel = if (opening) panel else ActivePanel.NONE,
                quickMenuSource = if (panel == ActivePanel.QUICK_SETTINGS && opening) QuickMenuSource.SIX_DOT else it.quickMenuSource
            )
        }
    }

    fun openQuickSettingsFrom(source: QuickMenuSource) {
        _uiState.update {
            it.copy(
                activePanel = ActivePanel.QUICK_SETTINGS,
                quickMenuSource = source
            )
        }
    }

    fun openPanel(panel: ActivePanel) {
        _uiState.update { state ->
            state.copy(
                activePanel = panel,
                quickMenuSource = if (panel == ActivePanel.QUICK_SETTINGS) QuickMenuSource.SIX_DOT else state.quickMenuSource
            )
        }
    }

    fun closePanel() {
        _uiState.update { it.copy(activePanel = ActivePanel.NONE) }
    }

    fun setFlashMode(mode: FlashMode) {
        val caps = _uiState.value.hardwareCaps
        if (!caps.hasFlash && mode != FlashMode.OFF) {
            showToast("Flash unit not available on this camera")
            _uiState.update { it.copy(activePanel = ActivePanel.NONE) }
            return
        }
        _uiState.update { it.copy(flashMode = mode, activePanel = ActivePanel.NONE) }
    }

    fun setEvValue(value: Float) {
        val caps = _uiState.value.hardwareCaps
        val minEv = caps.evMinIndex * caps.evStep
        val maxEv = caps.evMaxIndex * caps.evStep
        _uiState.update { it.copy(evValue = value.coerceIn(minEv, maxEv)) }
    }

    fun resetEv() {
        _uiState.update { it.copy(evValue = 0.0f) }
    }

    fun setZoomRatio(zoom: Float) {
        val state = _uiState.value
        val caps = state.hardwareCaps
        val selectedOpt = caps.rearLensOptions.getOrNull(state.selectedRearLensIndex)
        val isLogical = selectedOpt?.switchMethodLabel == "LOGICAL_ZOOM_RATIO"
        val isPhysicalUw = !state.isFrontCamera && selectedOpt?.isUltraWide == true && !isLogical
        val minZ = when {
            !state.isFrontCamera && isLogical ->
                minOf(caps.minZoom, selectedOpt!!.zoomEquivalent).coerceAtLeast(0.4f)
            !state.isFrontCamera && selectedOpt != null -> 1.0f
            else -> caps.minZoom.coerceAtLeast(0.4f)
        }
        val maxZ = when {
            isPhysicalUw -> com.example.camera.ultraWideMaxLocalZoom(
                ultraWideEquivalent = selectedOpt!!.zoomEquivalent,
                hardwareMaxZoom = selectedOpt.maxZoomRatio.coerceAtLeast(1.0f)
            )
            !state.isFrontCamera && selectedOpt != null && !isLogical ->
                selectedOpt.maxZoomRatio.coerceAtLeast(minZ)
            else -> caps.maxZoom.coerceAtLeast(minZ)
        }
        val clamped = zoom.coerceIn(minZ, maxZ.coerceAtLeast(minZ))
        _uiState.update { it.copy(zoomRatio = clamped) }
    }

    fun selectRearLens(
        index: Int,
        targetZoom: Float,
        initialZoomRatio: Float? = null,
        allowWhileRecording: Boolean = false
    ) {
        if ((_uiState.value.isRecording && !allowWhileRecording) || _uiState.value.isProcessingCapture) return
        val caps = _uiState.value.hardwareCaps
        val targetOpt = caps.rearLensOptions.getOrNull(index)
        val isLogicalSwitch = targetOpt?.switchMethodLabel == "LOGICAL_ZOOM_RATIO"
        val isStandaloneOrPhysical = targetOpt != null && !isLogicalSwitch
        _uiState.update { state ->
            val resolvedZoom = when {
                // Dedicated sensors use their own local zoom space (minimum 1x).
                // Physical Ultra-Wide sensors are STRICTLY capped at 1.0x equivalent crop
                // (never 2x or higher, regardless of the previous lens zoom!).
                isStandaloneOrPhysical -> {
                    val rawMax = targetOpt?.maxZoomRatio?.coerceAtLeast(1.0f)
                        ?: caps.maxZoom.coerceAtLeast(1.0f)
                    val safeMax = if (targetOpt?.isUltraWide == true) {
                        com.example.camera.ultraWideMaxLocalZoom(
                            ultraWideEquivalent = targetOpt.zoomEquivalent,
                            hardwareMaxZoom = rawMax
                        )
                    } else rawMax
                    (initialZoomRatio ?: 1.0f).coerceIn(1.0f, safeMax)
                }
                // Logical zoom-ratio switching must NOT clamp against stale minZoom from a different camera ID
                isLogicalSwitch -> (initialZoomRatio ?: targetZoom).coerceIn(0.4f, caps.maxZoom.coerceAtLeast(2.0f))
                else -> targetZoom.coerceIn(
                    caps.minZoom.coerceAtLeast(0.4f),
                    caps.maxZoom.coerceAtLeast(1.0f)
                )
            }
            state.copy(
                isFrontCamera = false,
                selectedRearLensIndex = index,
                zoomRatio = resolvedZoom
            )
        }
        if (targetOpt != null && targetOpt.isUltraWide && !targetOpt.accessNote.isNullOrBlank()) {
            showToast("Requesting ultra-wide (${targetOpt.physicalId ?: targetOpt.cameraId})")
        }
    }

    fun onLensSwitchFallback(fallbackIndex: Int, reason: String, diagnosticReport: String) {
        _uiState.update { state ->
            state.copy(
                isFrontCamera = false,
                selectedRearLensIndex = fallbackIndex.coerceAtLeast(0),
                zoomRatio = 1.0f,
                lastLensSwitchDiagnostic = diagnosticReport
            )
        }
        showToast("Lens switch diagnostic saved in Settings → Diagnostics")
    }

    fun dismissLensSwitchDiagnostics() {
        _uiState.update { it.copy(lastLensSwitchDiagnostic = null) }
    }

    fun switchCamera() {
        if (_uiState.value.isRecording || _uiState.value.isProcessingCapture) return
        _uiState.update {
            val nextIsFront = !it.isFrontCamera
            val clearPosLock = nextIsFront && it.topOffPositionLockActive
            val clearSpecial = nextIsFront && it.specialVideoEnabled
            it.copy(
                isFrontCamera = nextIsFront,
                zoomRatio = 1.0f,
                flashMode = FlashMode.OFF,
                activePanel = ActivePanel.NONE,
                specialVideoEnabled = if (clearSpecial) false else it.specialVideoEnabled,
                topOffPositionLockActive = if (clearPosLock) false else it.topOffPositionLockActive,
                topOffImplicitFromPositionLock = if (clearPosLock) false else it.topOffImplicitFromPositionLock,
                topOffZoomEnabled = if (clearPosLock && it.topOffImplicitFromPositionLock) false else it.topOffZoomEnabled,
                topOffZoomLockedRatio = if (clearPosLock && it.topOffImplicitFromPositionLock) Float.NaN else it.topOffZoomLockedRatio,
                topOffActivePresetId = if (clearPosLock && it.topOffActivePresetId == com.example.camera.TopOffPanPreset.BUILTIN_GYRO_POSITION_LOCK_ID) null else it.topOffActivePresetId,
            )
        }
    }

    fun setAspectRatio(option: AspectRatioOption, closePanel: Boolean = true) {
        _uiState.update {
            it.copy(
                aspectRatio = option,
                activePanel = if (closePanel) ActivePanel.NONE else it.activePanel
            )
        }
    }

    fun cycleAspectRatio() {
        val entries = AspectRatioOption.entries
        _uiState.update { state ->
            val next = entries[(entries.indexOf(state.aspectRatio) + 1) % entries.size]
            state.copy(aspectRatio = next)
        }
    }

    fun toggleActionMode() {
        _uiState.update {
            val next = !it.actionModeEnabled
            showToast(if (next) "Action mode on — faster shutter priority" else "Action mode off")
            it.copy(actionModeEnabled = next)
        }
    }

    fun setTimerOption(option: TimerOption, closePanel: Boolean = true) {
        _uiState.update {
            it.copy(
                timerOption = option,
                activePanel = if (closePanel) ActivePanel.NONE else it.activePanel
            )
        }
    }

    fun cycleTimerOption() {
        val entries = TimerOption.entries
        _uiState.update { state ->
            val next = entries[(entries.indexOf(state.timerOption) + 1) % entries.size]
            state.copy(timerOption = next)
        }
    }

    fun setShootingMethod(method: ShootingMethod, closePanel: Boolean = true) {
        _uiState.update {
            it.copy(
                shootingMethod = method,
                activePanel = if (closePanel) ActivePanel.NONE else it.activePanel
            )
        }
        if (method != ShootingMethod.TAP) {
            showToast("${method.label} capture indicator enabled")
        }
    }

    fun cycleShootingMethod() {
        val entries = ShootingMethod.entries
        _uiState.update { state ->
            val next = entries[(entries.indexOf(state.shootingMethod) + 1) % entries.size]
            state.copy(shootingMethod = next)
        }
    }

    fun setVideoResolution(res: VideoResolution) {
        val state = _uiState.value
        if (state.activeMoreSubMode == MoreSubMode.PORTRAIT_VIDEO && res != VideoResolution.RES_1080P) {
            showToast("Portrait Video supports 1080p only")
            return
        }
        val supported = state.hardwareCaps.supportedVideoResolutions
        if (!supported.contains(res)) {
            showToast("${res.label} is not supported on this lens")
            return
        }
        val fpsAllowed = state.hardwareCaps.supportedFpsByRes[res].orEmpty().ifEmpty {
            listOf(VideoFrameRate.FPS_30)
        }
        userSelectedVideoResolution = true
        _uiState.update {
            val validFps = if (fpsAllowed.contains(it.videoFrameRate)) it.videoFrameRate else fpsAllowed.first()
            it.copy(videoResolution = res, videoFrameRate = validFps)
        }
    }

    fun setVideoFrameRate(fps: VideoFrameRate) {
        val curRes = _uiState.value.videoResolution
        val fpsAllowed = _uiState.value.hardwareCaps.supportedFpsByRes[curRes].orEmpty()
        if (fpsAllowed.isNotEmpty() && !fpsAllowed.contains(fps)) {
            showToast("${fps.label} not supported at ${curRes.label} on this device")
            return
        }
        userSelectedVideoFrameRate = true
        _uiState.update { it.copy(videoFrameRate = fps) }
    }

    fun setTimeLapseInterval(intervalSec: Double) {
        val state = _uiState.value
        val allowed = state.hardwareCaps.supportedTimeLapseIntervals
            .ifEmpty { com.example.camera.HighSpeedMatrixMath.DEFAULT_TIME_LAPSE_INTERVALS }
        val chosen = allowed.minByOrNull { kotlin.math.abs(it.intervalSeconds - intervalSec) } ?: return
        val speed = com.example.camera.TimeLapseScheduleMath.computeSpeedupFactor(
            chosen.intervalSeconds,
            state.videoFrameRate.value.coerceIn(24, 60)
        )
        _uiState.update { it.copy(timeLapseIntervalSec = chosen.intervalSeconds) }
        showToast("Time-Lapse: ${chosen.label} interval (${speed.toInt()}×)")
    }

    fun toggleVideoStabilization() {
        updateSettings { it.copy(videoStabilization = !it.videoStabilization) }
    }

    fun toggleRecordAudio() {
        updateSettings { it.copy(recordAudio = !it.recordAudio) }
    }

    fun toggleHdrEnabled() {
        updateSettings { it.copy(hdrEnabled = !it.hdrEnabled) }
    }

    fun toggleSaveRawInPro() {
        if (!_uiState.value.hardwareCaps.supportsRawSensor) {
            showToast("RAW sensor output not supported on this lens")
            return
        }
        updateSettings { it.copy(saveRawInPro = !it.saveRawInPro) }
    }

    fun cycleCompositionGrid() {
        val entries = CompositionGrid.entries
        val cur = _uiState.value.settings.compositionGrid
        val next = entries[(entries.indexOf(cur) + 1) % entries.size]
        updateSettings { it.copy(compositionGrid = next) }
        showToast("Grid: ${next.label}")
    }

    fun setPortraitBlurLevel(level: Float) {
        // Keep the aperture slider panel open while dragging so users can adjust continuously.
        _uiState.update { it.copy(portraitBlurLevel = level.coerceIn(0f, 1f)) }
    }

    fun setPortraitBokehStyle(style: com.example.camera.PortraitBokehStyle) {
        _uiState.update { it.copy(settings = it.settings.copy(portraitBokehStyle = style.name)) }
        viewModelScope.launch {
            settingsRepo.update { it.copy(portraitBokehStyle = style.name) }
        }
    }

    fun cyclePortraitBlurLevel() {
        val steps = listOf(0.0f, 0.35f, 0.65f, 1.0f)
        _uiState.update { state ->
            val idx = steps.indexOfFirst { kotlin.math.abs(it - state.portraitBlurLevel) < 0.16f }
            val next = steps[((if (idx >= 0) idx else 0) + 1) % steps.size]
            state.copy(portraitBlurLevel = next)
        }
    }

    fun setNightBurstFrames(frames: Int, closePanel: Boolean = true) {
        _uiState.update {
            it.copy(
                nightBurstFrames = frames.coerceIn(3, 7),
                activePanel = if (closePanel) ActivePanel.NONE else it.activePanel
            )
        }
        showToast("Night capture: $frames frames")
    }

    fun cycleNightBurstFrames() {
        val counts = listOf(3, 5, 7)
        _uiState.update { state ->
            val idx = counts.indexOf(state.nightBurstFrames)
            val next = counts[((if (idx >= 0) idx else 1) + 1) % counts.size]
            state.copy(nightBurstFrames = next)
        }
    }

    fun toggleNightTripodMode() {
        _uiState.update {
            val next = !it.nightTripodMode
            showToast(if (next) "Tripod mode on — skips motion rejection" else "Handheld alignment on")
            it.copy(nightTripodMode = next)
        }
    }

    fun setProcessingCapture(processing: Boolean) {
        _uiState.update { it.copy(isProcessingCapture = processing, processingLabel = if (processing) it.processingLabel else null) }
    }

    fun setProcessingStatus(processing: Boolean, label: String?) {
        _uiState.update { it.copy(isProcessingCapture = processing, processingLabel = if (processing) label else null) }
    }

    // --- PRO VIDEO LOG / O-LOG & 10-bit HEVC Controls ---

    fun setLogProfile(profile: LogProfile) {
        if (_uiState.value.isRecording) {
            showToast("Stop recording to switch LOG profile")
            return
        }
        updateSettings { cur ->
            // Automatically pair matching CST conversion LUT if currently pointing at the other CST
            val suggestedLut = when {
                profile == LogProfile.O_LOG_SW && cur.proVideoLutId == LutRepository.ID_PROLOG_TO_709 -> LutRepository.ID_OLOG_TO_709
                profile == LogProfile.PRO_LOG && cur.proVideoLutId == LutRepository.ID_OLOG_TO_709 -> LutRepository.ID_PROLOG_TO_709
                else -> cur.proVideoLutId
            }
            cur.copy(proVideoLogProfile = profile.name, proVideoLutId = suggestedLut)
        }
        val msg = when (profile) {
            LogProfile.OFF -> "Standard Rec.709 color profile"
            LogProfile.O_LOG_SW -> "O-Log (SW Curve) enabled — log encoding active"
            LogProfile.PRO_LOG -> "Pro Log (SW Curve) enabled — wide latitude"
        }
        showToast(msg)
    }

    fun toggle10BitHevc() {
        if (_uiState.value.isRecording) {
            showToast("Stop recording to change bit depth")
            return
        }
        val caps = _uiState.value.hardwareCaps.videoColorCaps
        val cur = _uiState.value.settings.proVideo10BitHevc
        val next = !cur
        if (next && !caps.supports10BitHevcEncoder) {
            showToast("10-bit HEVC Main10 not supported — will record 8-bit Rec.709")
        } else {
            showToast(if (next) "10-bit HEVC BT.2020 enabled (when codec accepts)" else "8-bit AVC Rec.709 selected")
        }
        updateSettings { it.copy(proVideo10BitHevc = next) }
    }

    // --- PRO VIDEO 3D LUT Controls ---

    fun toggleLutEnabled() {
        val next = !_uiState.value.settings.proVideoLutEnabled
        updateSettings { it.copy(proVideoLutEnabled = next) }
        val activePreset = _uiState.value.activeLutPreset
        val log = _uiState.value.activeLogProfile
        if (next && activePreset?.isConversionLut == true && !log.isLog) {
            showToast("${activePreset.name} requires LOG mode — bypassed on Rec.709")
        } else {
            showToast(if (next) "LUT enabled: ${activePreset?.name ?: "3D LUT"}" else "LUT bypassed")
        }
    }

    fun selectLut(lutId: String) {
        val preset = _uiState.value.lutPresets.firstOrNull { it.id == lutId }
        val log = _uiState.value.activeLogProfile
        updateSettings { it.copy(proVideoLutId = lutId, proVideoLutEnabled = true) }
        if (preset != null) {
            if (preset.isConversionLut && !log.isLog) {
                showToast("${preset.name} needs LOG mode active — enable O-Log or Pro Log")
            } else {
                showToast("LUT: ${preset.name}")
            }
        }
    }

    fun setLutIntensity(intensity: Float) {
        val clamped = intensity.coerceIn(0f, 1f)
        _uiState.update { it.copy(settings = it.settings.copy(proVideoLutIntensity = clamped)) }
        viewModelScope.launch {
            settingsRepo.update { it.copy(proVideoLutIntensity = clamped) }
        }
    }

    fun toggleMonitoringLut() {
        val cur = _uiState.value.settings
        val next = !cur.proVideoMonitoringLut
        updateSettings { it.copy(proVideoMonitoringLut = next) }
        showToast(
            if (next) "Monitoring LUT ON — preview only, file stays LOG"
            else "Monitoring LUT OFF"
        )
    }

    fun toggleBakedLut() {
        if (_uiState.value.isRecording) {
            showToast("Stop recording to toggle Baked LUT")
            return
        }
        val cur = _uiState.value.settings
        val next = !cur.proVideoBakedLut
        updateSettings { it.copy(proVideoBakedLut = next) }
        showToast(
            if (next) "Baked LUT ON — grade written into recorded video"
            else "Baked LUT OFF — raw LOG preserved in recording"
        )
    }

    fun importCubeLut(uri: Uri, displayName: String?) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                lutRepository.importCubeLut(uri, displayName)
            }
            result.onSuccess { preset ->
                val all = withContext(Dispatchers.IO) { lutRepository.listAllPresets() }
                _uiState.update { it.copy(lutPresets = all) }
                updateSettings { it.copy(proVideoLutId = preset.id, proVideoLutEnabled = true) }
                showToast("Imported ${preset.name} (${preset.size}³)")
            }.onFailure { err ->
                showToast(err.localizedMessage ?: "Invalid .cube LUT file")
            }
        }
    }

    fun deleteCustomLut(lutId: String) {
        viewModelScope.launch {
            val deleted = withContext(Dispatchers.IO) { lutRepository.deleteCustomLut(lutId) }
            if (deleted) {
                val all = withContext(Dispatchers.IO) { lutRepository.listAllPresets() }
                val wasSelected = _uiState.value.settings.proVideoLutId == lutId
                _uiState.update { state ->
                    val fallbackId = if (wasSelected) {
                        LutRepository.ID_OLOG_TO_709
                    } else state.settings.proVideoLutId
                    state.copy(lutPresets = all, settings = state.settings.copy(proVideoLutId = fallbackId))
                }
                if (wasSelected) {
                    updateSettings { it.copy(proVideoLutId = LutRepository.ID_OLOG_TO_709) }
                }
                showToast("Custom LUT removed")
            }
        }
    }

    // --- HIGH RESOLUTION 50MP MULTI-FRAME SR Toggle ---

    fun toggleHiResMultiFrame() {
        val next = !_uiState.value.settings.hiResMultiFrameEnabled
        updateSettings { it.copy(hiResMultiFrameEnabled = next) }
        showToast(
            if (next) "50MP 4-Frame Super Resolution enabled"
            else "Single-frame Sensor Max JPEG enabled"
        )
    }

    fun selectProParam(param: ProParam) {
        _uiState.update {
            val sameAndOpen = it.activePanel == ActivePanel.PRO_SLIDER && it.selectedProParam == param
            it.copy(
                selectedProParam = param,
                activePanel = if (sameAndOpen) ActivePanel.NONE else ActivePanel.PRO_SLIDER
            )
        }
    }

    fun toggleProAuto(param: ProParam) {
        _uiState.update {
            when (param) {
                ProParam.ISO -> it.copy(isoAuto = !it.isoAuto)
                ProParam.SHUTTER -> it.copy(shutterAuto = !it.shutterAuto)
                ProParam.FOCUS -> it.copy(focusAuto = !it.focusAuto)
                ProParam.WB -> it.copy(wbAuto = !it.wbAuto)
                ProParam.APERTURE -> it.copy(apertureAuto = !it.apertureAuto)
                ProParam.EV -> it
            }
        }
    }

    fun setProIso(value: Int) {
        _uiState.update { it.copy(isoAuto = false, isoValue = value) }
    }

    fun setProShutterDenom(denom: Int) {
        _uiState.update { it.copy(shutterAuto = false, shutterSpeedDenom = denom) }
    }

    fun setProFocus(value: Float) {
        _uiState.update { it.copy(focusAuto = false, focusValue = value.coerceIn(0f, 1f)) }
    }

    fun setProWb(kelvin: Int) {
        _uiState.update { it.copy(wbAuto = false, wbKelvin = kelvin.coerceIn(2000, 8000)) }
    }

    fun setProAperture(value: Float) {
        val supported = _uiState.value.hardwareCaps.availableApertures
        if (supported.size <= 1) {
            showToast("Fixed physical aperture on this camera")
            return
        }
        val snapped = supported.minByOrNull { kotlin.math.abs(it - value) } ?: value
        _uiState.update { it.copy(apertureAuto = false, apertureValue = snapped) }
    }

    // --- MASTER Mode Controls ---

    fun setMasterControlMode(mode: MasterControlMode) {
        if (_uiState.value.isRecording) return
        updateSettings { it.copy(masterControlMode = mode.name) }
        if (mode == MasterControlMode.AUTO) {
            _uiState.update {
                it.copy(
                    isoAuto = true,
                    shutterAuto = true,
                    focusAuto = true,
                    wbAuto = true,
                    apertureAuto = true,
                    activePanel = if (it.activePanel == ActivePanel.PRO_SLIDER) ActivePanel.NONE else it.activePanel
                )
            }
            showToast("MASTER Auto — natural sensor metering")
        } else {
            showToast("MASTER Manual — direct ISO, shutter, focus & WB")
        }
    }

    fun setMasterFormat(format: MasterFormat) {
        if (_uiState.value.isRecording) return
        if (format == MasterFormat.RAW_DNG && !_uiState.value.hardwareCaps.supportsRawSensor) {
            showToast("RAW (DNG) is not supported by this camera sensor")
            _uiState.update { it.copy(activePanel = ActivePanel.NONE) }
            return
        }
        updateSettings { it.copy(masterFormat = format.name) }
        _uiState.update { it.copy(activePanel = ActivePanel.NONE) }
        showToast(
            if (format == MasterFormat.RAW_DNG) "RAW DNG capture active (unprocessed sensor data)"
            else "JPEG active (dedicated Master pipeline)"
        )
    }

    fun selectMasterStyle(styleId: String) {
        val style = MasterStyleRegistry.getById(styleId)
        updateSettings { it.copy(masterStyleId = style.id) }
        showToast("Style: ${style.name}")
    }

    fun toggleMasterAutoNight() {
        val next = !_uiState.value.settings.masterAutoNight
        updateSettings { it.copy(masterAutoNight = next) }
        showToast(if (next) "Master low-light boost on" else "Master low-light boost off (pure natural)")
    }

    // --- Portrait Face Beauty & Portrait Video Controls ---

    fun setPortraitFaceBeauty(level: Float) {
        val clamped = level.coerceIn(0f, 1f)
        _uiState.update { it.copy(settings = it.settings.copy(portraitFaceBeautyLevel = clamped)) }
        viewModelScope.launch {
            settingsRepo.update { it.copy(portraitFaceBeautyLevel = clamped) }
        }
    }

    fun updateTrackedFaces(faces: List<NormalizedFaceRect>) {
        val tooClose = faces.any { it.height > 0.62f }
        _uiState.update {
            it.copy(
                trackedFaces = faces,
                subjectHint = if (it.isPortraitActive && tooClose) "Move further away" else null
            )
        }
    }

    fun switchPortraitToPhoto() {
        if (_uiState.value.isRecording || _uiState.value.isProcessingCapture) return
        _uiState.update {
            it.copy(
                primaryMode = PrimaryMode.PORTRAIT,
                activeMoreSubMode = null,
                activePanel = ActivePanel.NONE
            )
        }
    }

    fun switchPortraitToVideo() {
        if (_uiState.value.isRecording || _uiState.value.isProcessingCapture) return
        _uiState.update { state ->
            if (state.activeMoreSubMode != MoreSubMode.PORTRAIT_VIDEO) {
                savedNormalVideoResolution = state.videoResolution
            }
            val fpsAllowed = state.hardwareCaps.supportedFpsByRes[VideoResolution.RES_1080P].orEmpty()
            val nextFps = if (fpsAllowed.isNotEmpty() && !fpsAllowed.contains(state.videoFrameRate)) {
                if (fpsAllowed.contains(VideoFrameRate.FPS_30)) VideoFrameRate.FPS_30 else fpsAllowed.first()
            } else state.videoFrameRate
            state.copy(
                primaryMode = PrimaryMode.MORE,
                activeMoreSubMode = MoreSubMode.PORTRAIT_VIDEO,
                activePanel = ActivePanel.NONE,
                videoResolution = VideoResolution.RES_1080P,
                videoFrameRate = nextFps
            )
        }
        showToast("Portrait Video — 1080p live bokeh & Face Beauty")
    }

    fun resetAllProParams() {
        _uiState.update {
            it.copy(
                isoAuto = true,
                isoValue = 100,
                shutterAuto = true,
                shutterSpeedDenom = 50,
                evValue = 0.0f,
                focusAuto = true,
                focusValue = 0.0f,
                wbAuto = true,
                wbKelvin = 2000,
                apertureAuto = true,
                apertureValue = null,
                activePanel = ActivePanel.NONE
            )
        }
        showToast("Manual parameters reset to Auto")
    }

    fun openSettings() {
        _uiState.update { it.copy(isSettingsOpen = true, activePanel = ActivePanel.NONE) }
    }

    fun closeSettings() {
        _uiState.update { it.copy(isSettingsOpen = false) }
    }

    fun setSettingsTab(tab: SettingsTab) {
        _uiState.update { it.copy(activeSettingsTab = tab) }
    }

    fun updateSettings(transform: (CameraSettings) -> CameraSettings) {
        viewModelScope.launch {
            settingsRepo.update(transform)
        }
    }

    fun setUiScalePercentPreview(percent: Int) {
        val clamped = percent.coerceIn(50, 150)
        _uiState.update { it.copy(settings = it.settings.copy(uiScalePercent = clamped)) }
    }

    fun commitUiScalePercent(percent: Int) {
        val clamped = percent.coerceIn(50, 150)
        _uiState.update { it.copy(settings = it.settings.copy(uiScalePercent = clamped)) }
        viewModelScope.launch {
            settingsRepo.update { it.copy(uiScalePercent = clamped) }
        }
    }

    fun resetSettingsDefaults() {
        videoEditUserModifiedSinceLaunch = false
        viewModelScope.launch {
            settingsRepo.resetDefaults()
            showToast("Settings restored to defaults")
        }
    }

    // --- Experimental AI Auto Exposure & Manual Teaching ---

    fun onAiExposureDecision(decision: AiExposureDecision) {
        if (decision.features != null) {
            latestAiFeatures = decision.features
        }
        _uiState.update { state ->
            if (state.aiAeSceneLabel == decision.sceneLabel &&
                kotlin.math.abs(state.aiAeDeltaEv - decision.smoothedDeltaEv) < 0.02f &&
                kotlin.math.abs(state.aiAeMatchedConfidence - decision.matchedConfidence) < 0.02f
            ) {
                state
            } else {
                state.copy(
                    aiAeSceneLabel = decision.sceneLabel,
                    aiAeDeltaEv = decision.smoothedDeltaEv,
                    aiAeMatchedConfidence = decision.matchedConfidence,
                    aiAeHighlightRisk = decision.highlightRisk,
                    aiAeShadowRisk = decision.shadowRisk
                )
            }
        }
    }

    fun startAiExposureTeaching() {
        val state = _uiState.value
        val caps = state.hardwareCaps
        if (caps.evMaxIndex <= caps.evMinIndex) {
            showToast("Manual EV control is not supported on this lens")
            return
        }
        val minEv = caps.evMinIndex * caps.evStep
        val maxEv = caps.evMaxIndex * caps.evStep
        val snapshot = latestAiFeatures
        if (snapshot == null) {
            showToast("Analyzing scene lighting… try again in a moment")
            return
        }
        teachingFeaturesSnapshot = snapshot
        val originalEv = state.evValue
        val startingTarget = (originalEv + state.aiAeDeltaEv).coerceIn(minEv, maxEv)
        _uiState.update {
            it.copy(
                activePanel = ActivePanel.NONE,
                aiAeTeachingActive = true,
                aiAeTeachingOriginalEv = originalEv,
                aiAeTeachingTargetEv = startingTarget
            )
        }
    }

    fun updateAiExposureTeachingTarget(targetEv: Float) {
        val caps = _uiState.value.hardwareCaps
        val minEv = caps.evMinIndex * caps.evStep
        val maxEv = caps.evMaxIndex * caps.evStep
        _uiState.update {
            it.copy(aiAeTeachingTargetEv = targetEv.coerceIn(minEv, maxEv))
        }
    }

    fun cancelAiExposureTeaching() {
        teachingFeaturesSnapshot = null
        _uiState.update { it.copy(aiAeTeachingActive = false) }
    }

    fun saveAiExposureTeaching(controller: AiAutoExposureController, lensKey: String) {
        val state = _uiState.value
        val features = teachingFeaturesSnapshot ?: latestAiFeatures
        if (features == null) {
            cancelAiExposureTeaching()
            return
        }
        val saved = controller.recordTeaching(
            lensKey = lensKey,
            features = features,
            originalEv = state.aiAeTeachingOriginalEv,
            targetEv = state.aiAeTeachingTargetEv,
            nowMs = System.currentTimeMillis()
        )
        val all = controller.getProfiles()
        _learnedAiProfiles.value = all
        teachingFeaturesSnapshot = null
        _uiState.update {
            it.copy(
                aiAeTeachingActive = false,
                aiAeLearnedCount = all.size,
                aiAeDeltaEv = saved.learnedDeltaEv,
                aiAeSceneLabel = "Learned (100%)"
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            settingsRepo.saveAiExposureProfiles(AiExposureProfileCodec.encode(all))
        }
        showToast("Saved exposure preference for similar lighting")
    }

    fun clearLearnedAiExposures() {
        _learnedAiProfiles.value = emptyList()
        _uiState.update {
            it.copy(
                aiAeLearnedCount = 0,
                aiAeMatchedConfidence = 0f
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            settingsRepo.clearAiExposureProfiles()
        }
        showToast("Cleared learned exposure preferences")
    }

    fun updateAiZoomDiagnostics(diag: AiZoomDiagnostics) {
        _uiState.update { state ->
            if (state.aiZoomDiagnostics == diag) state else state.copy(aiZoomDiagnostics = diag)
        }
    }

    fun reorderPrimaryMode(fromIndex: Int, toIndex: Int) {
        _uiState.update { state ->
            val mutable = state.primaryModeOrder.toMutableList()
            if (fromIndex in mutable.indices && toIndex in mutable.indices && fromIndex != toIndex) {
                val item = mutable.removeAt(fromIndex)
                mutable.add(toIndex, item)
            }
            state.copy(primaryModeOrder = mutable)
        }
    }

    fun updateHardwareCaps(caps: CameraHardwareCaps) {
        _uiState.update { state ->
            val isNormalVideo = state.primaryMode == PrimaryMode.VIDEO && state.activeMoreSubMode == null
            val defaultNormalConfig = if (isNormalVideo && !userSelectedVideoResolution) {
                selectDefaultNormalVideoConfig(caps)
            } else null
            val validRes = when {
                state.activeMoreSubMode == MoreSubMode.PORTRAIT_VIDEO -> {
                    if (caps.supportedVideoResolutions.contains(VideoResolution.RES_1080P)) {
                        VideoResolution.RES_1080P
                    } else {
                        caps.supportedVideoResolutions.firstOrNull { it != VideoResolution.RES_4K }
                            ?: VideoResolution.RES_1080P
                    }
                }
                defaultNormalConfig != null -> defaultNormalConfig.first
                caps.supportedVideoResolutions.contains(state.videoResolution) -> state.videoResolution
                else -> caps.supportedVideoResolutions.lastOrNull() ?: VideoResolution.RES_1080P
            }
            val validFpsList = caps.supportedFpsByRes[validRes].orEmpty().ifEmpty { listOf(VideoFrameRate.FPS_30) }
            val validFps = when {
                defaultNormalConfig != null && !userSelectedVideoFrameRate -> defaultNormalConfig.second
                validFpsList.contains(state.videoFrameRate) -> state.videoFrameRate
                validFpsList.contains(VideoFrameRate.FPS_30) -> VideoFrameRate.FPS_30
                else -> validFpsList.first()
            }

            // Lens options are sorted by optical focal length (ultra-wide first). On first
            // discovery, default to the real 1x main sensor instead of accidentally launching
            // straight into the first/ultra-wide entry.
            val isFirstLensDiscovery = state.hardwareCaps.rearLensOptions.isEmpty()
            val discoveredMainIndex = caps.rearLensOptions.indexOfFirst {
                !it.isUltraWide && !it.isTelephoto
            }
            val selectedLensIndex = when {
                isFirstLensDiscovery && discoveredMainIndex >= 0 -> discoveredMainIndex
                caps.rearLensOptions.isNotEmpty() ->
                    state.selectedRearLensIndex.coerceIn(caps.rearLensOptions.indices)
                else -> state.selectedRearLensIndex
            }
            val selectedOpt = caps.rearLensOptions.getOrNull(selectedLensIndex)
            val isLogicalSelected = selectedOpt?.switchMethodLabel == "LOGICAL_ZOOM_RATIO"
            val effectiveMin = when {
                isLogicalSelected -> minOf(caps.minZoom, selectedOpt!!.zoomEquivalent).coerceAtLeast(0.4f)
                !state.isFrontCamera && selectedOpt != null -> 1.0f
                else -> caps.minZoom.coerceAtLeast(0.4f)
            }
            val effectiveMax = when {
                !state.isFrontCamera && selectedOpt?.isUltraWide == true && !isLogicalSelected ->
                    com.example.camera.ultraWideMaxLocalZoom(
                        ultraWideEquivalent = selectedOpt.zoomEquivalent,
                        hardwareMaxZoom = selectedOpt.maxZoomRatio.coerceAtLeast(1.0f)
                    )
                else -> caps.maxZoom.coerceAtLeast(maxOf(2f, effectiveMin))
            }
            state.copy(
                hardwareCaps = caps,
                selectedRearLensIndex = selectedLensIndex,
                videoResolution = validRes,
                videoFrameRate = validFps,
                zoomRatio = state.zoomRatio.coerceIn(effectiveMin, effectiveMax.coerceAtLeast(effectiveMin))
            )
        }
    }

    fun onMediaSaved(uri: Uri, message: String) {
        _uiState.update { it.copy(lastCapturedUri = uri) }
        showToast(message)
    }

    fun triggerCaptureFlash() {
        viewModelScope.launch {
            _uiState.update { it.copy(isCapturingFlash = true) }
            delay(110)
            _uiState.update { it.copy(isCapturingFlash = false) }
        }
    }

    fun showFocusPoint(x: Float, y: Float) {
        val key = System.currentTimeMillis()
        _uiState.update { it.copy(focusPoint = FocusPointUi(x, y, key)) }
        viewModelScope.launch {
            delay(1400)
            _uiState.update { if (it.focusPoint?.key == key) it.copy(focusPoint = null) else it }
        }
    }

    fun startCountdown(seconds: Int, onComplete: () -> Unit) {
        timerJob?.cancel()
        if (seconds <= 0) {
            onComplete()
            return
        }
        timerJob = viewModelScope.launch {
            for (s in seconds downTo 1) {
                _uiState.update { it.copy(countdownSec = s) }
                delay(1000)
            }
            _uiState.update { it.copy(countdownSec = 0) }
            onComplete()
        }
    }

    fun cancelCountdown() {
        timerJob?.cancel()
        _uiState.update { it.copy(countdownSec = 0) }
    }

    fun onRecordingStarted() {
        recordingTickerJob?.cancel()
        _uiState.update { it.copy(isRecording = true, recordingDurationSec = 0L, activePanel = ActivePanel.NONE) }
        recordingTickerJob = viewModelScope.launch {
            while (true) {
                delay(1000)
                _uiState.update { it.copy(recordingDurationSec = it.recordingDurationSec + 1) }
            }
        }
    }

    fun onRecordingStopped() {
        recordingTickerJob?.cancel()
        _uiState.update { it.copy(isRecording = false, recordingDurationSec = 0L) }
    }

    fun updateTiltShiftPos(pos: Float) {
        _uiState.update { it.copy(tiltShiftPos = pos.coerceIn(0.2f, 0.8f)) }
    }

    fun showToast(message: String) {
        toastJob?.cancel()
        _uiState.update { it.copy(statusToast = message) }
        toastJob = viewModelScope.launch {
            delay(2400)
            _uiState.update { it.copy(statusToast = null) }
        }
    }

    // ---- Gallery ----
    fun openGallery() {
        _uiState.update { it.copy(isGalleryOpen = true, activePanel = ActivePanel.NONE) }
    }

    fun closeGallery() {
        _uiState.update { it.copy(isGalleryOpen = false) }
    }

    // ---- Special Video (multi-lens synchronized capture) ----
    fun setSpecialVideoEnabled(enabled: Boolean) {
        val current = _uiState.value
        if (current.isRecording || current.specialVideoFinalizing) {
            showToast("Stop recording before changing Special Video.")
            return
        }
        if (enabled && (!current.isVideoActive || current.isNativeSurfaceVideoActive || current.isFrontCamera)) {
            showToast("Special Video requires rear Video mode.")
            return
        }
        if (current.specialVideoEnabled == enabled) return
        _uiState.update {
            if (enabled) {
                val defaultRes = if (it.settings.specialVideoVirtualTelephoto) {
                    VideoResolution.RES_720P
                } else {
                    VideoResolution.RES_1080P
                }
                it.copy(
                    specialVideoEnabled = true,
                    specialVideoActiveLensZoom = 1.0f,
                    resolutionBeforeSpecialVideo = it.videoResolution,
                    videoResolution = defaultRes,
                    topOffZoomEnabled = false,
                    topOffActivePresetId = null,
                    topOffPositionLockActive = false,
                    topOffImplicitFromPositionLock = false,
                    topOffPanX = 0f,
                    topOffPanY = 0f,
                    topOffRollDegrees = 0f,
                    topOffZoomLockedRatio = Float.NaN,
                    specialVideoStatus = "Starting Special Video…",
                )
            } else {
                val restoredRes = it.resolutionBeforeSpecialVideo ?: it.videoResolution
                it.copy(
                    specialVideoEnabled = false,
                    videoResolution = restoredRes,
                    resolutionBeforeSpecialVideo = null,
                    specialVideoStatus = null,
                )
            }
        }
    }

    fun setSpecialVideoVirtualTelephoto(enabled: Boolean) {
        val current = _uiState.value
        if (current.isRecording || current.specialVideoFinalizing) {
            showToast("Stop recording before changing 3.5× virtual lens.")
            return
        }
        updateSettings { it.copy(specialVideoVirtualTelephoto = enabled) }
        if (current.specialVideoEnabled) {
            val defaultRes = if (enabled) VideoResolution.RES_720P else VideoResolution.RES_1080P
            _uiState.update {
                it.copy(
                    videoResolution = defaultRes,
                    specialVideoActiveLensZoom = if (!enabled && it.specialVideoActiveLensZoom >= 3.0f) {
                        1.0f
                    } else {
                        it.specialVideoActiveLensZoom
                    },
                )
            }
        }
    }

    fun toggleSpecialVideoShowUltraWidePreview() {
        _uiState.update {
            it.copy(specialVideoShowUltraWidePreview = !it.specialVideoShowUltraWidePreview)
        }
    }

    fun setSpecialVideoActiveLensZoom(zoom: Float) {
        _uiState.update { it.copy(specialVideoActiveLensZoom = zoom.coerceIn(0.5f, 3.5f)) }
    }

    fun setSpecialVideoFinalizing(finalizing: Boolean, status: String? = null) {
        _uiState.update {
            it.copy(specialVideoFinalizing = finalizing, specialVideoStatus = status)
        }
    }

    fun setSpecialVideoStatus(status: String?) {
        _uiState.update { it.copy(specialVideoStatus = status) }
    }

    // ---- Top-Off Zoom (real-time GPU crop + pan + roll + presets) ----
    fun setTopOffZoomEnabled(enabled: Boolean) {
        val current = _uiState.value
        if (current.isRecording || current.specialVideoFinalizing) {
            showToast("Stop recording before changing Top Off Zoom.")
            return
        }
        if (enabled && (!current.isVideoActive || current.isNativeSurfaceVideoActive || current.specialVideoEnabled)) {
            showToast("Top Off Zoom is unavailable in this mode.")
            return
        }
        val persistedFactor = current.settings.topOffZoomFactor.coerceIn(1f, 10f)
        val lockedRatio = if (enabled) {
            (current.zoomRatio.coerceAtLeast(1f) * persistedFactor).coerceIn(1f, 10f)
        } else {
            Float.NaN
        }
        _uiState.update {
            it.copy(
                topOffZoomEnabled = enabled,
                topOffZoomFactor = if (enabled) persistedFactor else it.topOffZoomFactor,
                topOffZoomLockedRatio = lockedRatio,
                topOffPanX = if (enabled) it.topOffPanX else 0f,
                topOffPanY = if (enabled) it.topOffPanY else 0f,
                topOffRollDegrees = if (enabled) it.topOffRollDegrees else 0f,
                topOffActivePresetId = if (enabled) it.topOffActivePresetId else null,
                topOffPositionLockActive = if (enabled) it.topOffPositionLockActive else false,
                topOffImplicitFromPositionLock = false,
            )
        }
    }

    fun setTopOffPositionLockActive(enabled: Boolean, cropZoom: Float? = null): Boolean {
        val current = _uiState.value
        if (current.specialVideoFinalizing) {
            showToast("Finish saving Special Video before changing Position Lock.")
            return false
        }
        if (enabled && (!current.isVideoActive || current.isNativeSurfaceVideoActive || current.specialVideoEnabled || current.isFrontCamera)) {
            showToast("Position Lock is unavailable in this mode.")
            return false
        }
        if (!enabled) {
            _uiState.update {
                val restoreTopOff = it.topOffImplicitFromPositionLock
                it.copy(
                    topOffPositionLockActive = false,
                    topOffImplicitFromPositionLock = false,
                    topOffActivePresetId = if (it.topOffActivePresetId == com.example.camera.TopOffPanPreset.BUILTIN_GYRO_POSITION_LOCK_ID) null else it.topOffActivePresetId,
                    topOffPanX = 0f,
                    topOffPanY = 0f,
                    topOffRollDegrees = 0f,
                    // If Top-Off was only turned on implicitly by the shortcut button, restore cleanly without UI flash.
                    topOffZoomEnabled = if (restoreTopOff) false else it.topOffZoomEnabled,
                    topOffZoomLockedRatio = if (restoreTopOff) Float.NaN else it.topOffZoomLockedRatio,
                )
            }
            return true
        }
        val wasExplicitlyEnabled = current.topOffZoomEnabled && !current.topOffImplicitFromPositionLock
        val targetCropZoom = (cropZoom ?: current.topOffZoomFactor)
            .takeIf { it.isFinite() && it >= 1.35f }
            ?.coerceIn(1.35f, 10f)
            ?: com.example.camera.POSITION_LOCK_CROP_ZOOM
        val lockedRatio = (current.zoomRatio.coerceAtLeast(1f) * targetCropZoom).coerceIn(1f, 10f)
        _uiState.update {
            it.copy(
                topOffZoomEnabled = true,
                topOffPositionLockActive = true,
                topOffImplicitFromPositionLock = !wasExplicitlyEnabled,
                topOffZoomFactor = targetCropZoom,
                topOffZoomLockedRatio = lockedRatio,
                topOffPanX = 0f,
                topOffPanY = 0f,
                topOffRollDegrees = 0f,
                topOffActivePresetId = com.example.camera.TopOffPanPreset.BUILTIN_GYRO_POSITION_LOCK_ID,
            )
        }
        return true
    }

    fun setTopOffZoomFactor(factor: Float) {
        val safe = factor.takeIf { it.isFinite() }?.coerceIn(1f, 10f) ?: 2f
        val current = _uiState.value
        val lockedRatio = (current.zoomRatio.coerceAtLeast(1f) * safe).coerceIn(1f, 10f)
        _uiState.update {
            it.copy(topOffZoomFactor = safe, topOffZoomLockedRatio = lockedRatio)
        }
        updateSettings { it.copy(topOffZoomFactor = safe) }
    }

    fun setTopOffPan(panX: Float, panY: Float, latencyMs: Float? = null) {
        val sx = panX.takeIf { it.isFinite() }?.coerceIn(-1f, 1f) ?: 0f
        val sy = panY.takeIf { it.isFinite() }?.coerceIn(-1f, 1f) ?: 0f
        _uiState.update {
            it.copy(
                topOffPanX = sx,
                topOffPanY = sy,
                // Manual joystick drag clears any active roll angle, matching Camera Pro
                topOffRollDegrees = 0f,
                topOffPanLatencyMs = latencyMs ?: it.topOffPanLatencyMs,
            )
        }
    }

    fun setTopOffFrameState(
        panX: Float,
        panY: Float,
        zoomFactor: Float,
        rollDegrees: Float,
        latencyMs: Float? = null,
    ) {
        _uiState.update {
            it.copy(
                topOffPanX = panX.coerceIn(-1f, 1f),
                topOffPanY = panY.coerceIn(-1f, 1f),
                topOffZoomFactor = zoomFactor.coerceIn(1f, 10f),
                topOffRollDegrees = rollDegrees.coerceIn(-360f, 360f),
                topOffPanLatencyMs = latencyMs ?: it.topOffPanLatencyMs,
            )
        }
    }

    fun resetTopOffPan() {
        _uiState.update {
            it.copy(topOffPanX = 0f, topOffPanY = 0f, topOffRollDegrees = 0f, topOffActivePresetId = null)
        }
    }

    fun setTopOffActivePresetId(presetId: String?) {
        _uiState.update { it.copy(topOffActivePresetId = presetId) }
    }

    fun setTopOffJoystickSpeed(speed: Float) {
        val safe = speed.takeIf { it.isFinite() }?.coerceIn(0.25f, 4.0f) ?: 1f
        updateSettings { it.copy(topOffJoystickSpeed = safe) }
    }

    fun setTopOffShowLatency(show: Boolean) {
        updateSettings { it.copy(topOffShowLatency = show) }
    }

    fun toggleTopOffShowLatency() {
        updateSettings { it.copy(topOffShowLatency = !it.topOffShowLatency) }
    }

    fun saveTopOffPanPreset(preset: com.example.camera.TopOffPanPreset) {
        val normalized = preset.normalized()
        updateSettings { current ->
            val existing = com.example.camera.TopOffPanPresetCodec.decode(current.topOffCustomPresetsJson)
            val updated = existing.filterNot { it.id == normalized.id } + normalized
            current.copy(
                topOffCustomPresetsJson = com.example.camera.TopOffPanPresetCodec.encode(updated)
            )
        }
        showToast("Saved preset \"${normalized.name}\"")
    }

    fun deleteTopOffPanPreset(presetId: String) {
        updateSettings { current ->
            val existing = com.example.camera.TopOffPanPresetCodec.decode(current.topOffCustomPresetsJson)
            val updated = existing.filterNot { it.id == presetId }
            current.copy(
                topOffCustomPresetsJson = com.example.camera.TopOffPanPresetCodec.encode(updated)
            )
        }
        _uiState.update { state ->
            if (state.topOffActivePresetId == presetId) state.copy(topOffActivePresetId = null) else state
        }
        showToast("Deleted preset")
    }

    fun onHardwareVolumeKey(isUp: Boolean, onShutter: () -> Unit): Boolean {
        return when (_uiState.value.settings.volumeButtonAction) {
            VolumeAction.SHUTTER -> {
                onShutter()
                true
            }
            VolumeAction.ZOOM -> {
                val delta = if (isUp) 0.35f else -0.35f
                setZoomRatio(_uiState.value.zoomRatio + delta)
                true
            }
            VolumeAction.VOLUME -> false
        }
    }

    fun setVideoEditParam(param: com.example.camera.VideoEditParam, value: Float) {
        videoEditUserModifiedSinceLaunch = true
        val updated = _uiState.value.videoEdit.withParam(param, value)
        _uiState.update { it.copy(videoEdit = updated) }
        viewModelScope.launch {
            settingsRepo.saveVideoEditParams(updated)
        }
    }

    fun resetVideoEditParam(param: com.example.camera.VideoEditParam) {
        videoEditUserModifiedSinceLaunch = true
        val updated = _uiState.value.videoEdit.resetParam(param)
        _uiState.update { it.copy(videoEdit = updated) }
        viewModelScope.launch {
            settingsRepo.saveVideoEditParams(updated)
        }
    }

    fun resetAllVideoEdit() {
        videoEditUserModifiedSinceLaunch = true
        val defaults = com.example.camera.VideoEditParams.DEFAULT
        _uiState.update { it.copy(videoEdit = defaults) }
        viewModelScope.launch {
            settingsRepo.saveVideoEditParams(defaults)
        }
    }
}

/**
 * Selects the default normal Video configuration: maximum supported resolution
 * up to 4K, preferring 30 FPS when available.
 */
internal fun selectDefaultNormalVideoConfig(
    caps: CameraHardwareCaps
): Pair<VideoResolution, VideoFrameRate> {
    val supported = caps.supportedVideoResolutions
    val bestRes = when {
        supported.contains(VideoResolution.RES_4K) -> VideoResolution.RES_4K
        supported.contains(VideoResolution.RES_1080P) -> VideoResolution.RES_1080P
        supported.contains(VideoResolution.RES_720P) -> VideoResolution.RES_720P
        else -> supported.lastOrNull() ?: VideoResolution.RES_1080P
    }
    val fpsList = caps.supportedFpsByRes[bestRes].orEmpty().ifEmpty { listOf(VideoFrameRate.FPS_30) }
    val bestFps = when {
        fpsList.contains(VideoFrameRate.FPS_30) -> VideoFrameRate.FPS_30
        fpsList.contains(VideoFrameRate.FPS_24) -> VideoFrameRate.FPS_24
        else -> fpsList.first()
    }
    return bestRes to bestFps
}
