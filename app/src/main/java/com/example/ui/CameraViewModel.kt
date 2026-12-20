package com.example.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class CameraViewModel(application: Application) : AndroidViewModel(application) {

    private val settingsRepo = SettingsRepository(application.applicationContext)

    private val _uiState = MutableStateFlow(CameraUiState())
    val uiState: StateFlow<CameraUiState> = _uiState.asStateFlow()

    private var timerJob: Job? = null
    private var recordingTickerJob: Job? = null
    private var toastJob: Job? = null

    init {
        viewModelScope.launch {
            settingsRepo.settingsFlow.collect { saved ->
                _uiState.update { it.copy(settings = saved) }
            }
        }
    }

    fun selectPrimaryMode(mode: PrimaryMode) {
        if (_uiState.value.isRecording || _uiState.value.isProcessingCapture) return
        _uiState.update {
            it.copy(
                primaryMode = mode,
                activeMoreSubMode = null,
                activePanel = ActivePanel.NONE,
                zoomRatio = if (mode == PrimaryMode.VIDEO) 1.0f else it.zoomRatio
            )
        }
    }

    fun selectMoreSubMode(subMode: MoreSubMode) {
        _uiState.update {
            it.copy(
                primaryMode = PrimaryMode.MORE,
                activeMoreSubMode = subMode,
                activePanel = ActivePanel.NONE
            )
        }
        val notice = when (subMode) {
            MoreSubMode.PANO -> "Panorama ready — tap 3× while panning right"
            MoreSubMode.HI_RES -> "High-resolution sensor output enabled"
            MoreSubMode.NIGHT -> "Night multi-frame capture ready (${_uiState.value.nightBurstFrames} frames)"
            MoreSubMode.MACRO -> "Close macro focus locked where supported"
            MoreSubMode.SLO_MO -> "High-fps recording limited to device hardware"
            MoreSubMode.TIME_LAPSE -> "Time-lapse ready"
            MoreSubMode.TEXT -> "Document clarity enhancement active"
            MoreSubMode.TILT_SHIFT -> "Drag band to focus — blur applied on capture"
            MoreSubMode.PRO_VIDEO -> "PRO Video manual + GPU low-light pipeline active"
        }
        showToast(notice)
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
        val caps = _uiState.value.hardwareCaps
        val minZ = caps.minZoom.coerceAtLeast(0.4f)
        val maxZ = caps.maxZoom.coerceAtLeast(minZ.coerceAtLeast(1.0f))
        val clamped = zoom.coerceIn(minZ, maxZ)
        _uiState.update { it.copy(zoomRatio = clamped) }
    }

    fun selectRearLens(index: Int, targetZoom: Float) {
        if (_uiState.value.isRecording || _uiState.value.isProcessingCapture) return
        val caps = _uiState.value.hardwareCaps
        val targetOpt = caps.rearLensOptions.getOrNull(index)
        _uiState.update { state ->
            val clampedZoom = targetZoom.coerceIn(
                caps.minZoom.coerceAtLeast(0.4f),
                caps.maxZoom.coerceAtLeast(1.0f)
            )
            state.copy(
                isFrontCamera = false,
                selectedRearLensIndex = index,
                zoomRatio = clampedZoom
            )
        }
        if (targetOpt != null && targetOpt.isUltraWide && !targetOpt.accessNote.isNullOrBlank()) {
            showToast("Ultra-wide (${targetOpt.physicalId ?: targetOpt.cameraId})")
        }
    }

    fun switchCamera() {
        if (_uiState.value.isRecording || _uiState.value.isProcessingCapture) return
        _uiState.update {
            it.copy(
                isFrontCamera = !it.isFrontCamera,
                zoomRatio = 1.0f,
                flashMode = FlashMode.OFF,
                activePanel = ActivePanel.NONE
            )
        }
    }

    fun setAspectRatio(option: AspectRatioOption) {
        _uiState.update { it.copy(aspectRatio = option, activePanel = ActivePanel.NONE) }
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

    fun setTimerOption(option: TimerOption) {
        _uiState.update { it.copy(timerOption = option, activePanel = ActivePanel.NONE) }
    }

    fun cycleTimerOption() {
        val entries = TimerOption.entries
        _uiState.update { state ->
            val next = entries[(entries.indexOf(state.timerOption) + 1) % entries.size]
            state.copy(timerOption = next)
        }
    }

    fun setShootingMethod(method: ShootingMethod) {
        _uiState.update { it.copy(shootingMethod = method, activePanel = ActivePanel.NONE) }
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
        val supported = _uiState.value.hardwareCaps.supportedVideoResolutions
        if (!supported.contains(res)) {
            showToast("${res.label} is not supported on this lens")
            return
        }
        val fpsAllowed = _uiState.value.hardwareCaps.supportedFpsByRes[res].orEmpty().ifEmpty {
            listOf(VideoFrameRate.FPS_30)
        }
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
        _uiState.update { it.copy(videoFrameRate = fps) }
    }

    fun toggleLowLightVideoBoost() {
        _uiState.update {
            val next = !it.lowLightVideoBoost
            showToast(if (next) "Low-light GPU temporal boost on" else "Low-light GPU boost balanced")
            it.copy(lowLightVideoBoost = next)
        }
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
        _uiState.update { it.copy(portraitBlurLevel = level.coerceIn(0f, 1f), activePanel = ActivePanel.NONE) }
    }

    fun cyclePortraitBlurLevel() {
        val steps = listOf(0.0f, 0.35f, 0.65f, 1.0f)
        _uiState.update { state ->
            val idx = steps.indexOfFirst { kotlin.math.abs(it - state.portraitBlurLevel) < 0.16f }
            val next = steps[((if (idx >= 0) idx else 0) + 1) % steps.size]
            state.copy(portraitBlurLevel = next)
        }
    }

    fun setNightBurstFrames(frames: Int) {
        _uiState.update { it.copy(nightBurstFrames = frames.coerceIn(3, 7), activePanel = ActivePanel.NONE) }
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
        _uiState.update { it.copy(isProcessingCapture = processing) }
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
        viewModelScope.launch {
            settingsRepo.resetDefaults()
            showToast("Settings restored to defaults")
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
            val validRes = if (caps.supportedVideoResolutions.contains(state.videoResolution)) {
                state.videoResolution
            } else {
                caps.supportedVideoResolutions.lastOrNull() ?: VideoResolution.RES_1080P
            }
            val validFpsList = caps.supportedFpsByRes[validRes].orEmpty().ifEmpty { listOf(VideoFrameRate.FPS_30) }
            val validFps = if (validFpsList.contains(state.videoFrameRate)) state.videoFrameRate else validFpsList.first()

            state.copy(
                hardwareCaps = caps,
                videoResolution = validRes,
                videoFrameRate = validFps,
                zoomRatio = state.zoomRatio.coerceIn(caps.minZoom.coerceAtLeast(0.5f), caps.maxZoom.coerceAtLeast(2f))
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
}
