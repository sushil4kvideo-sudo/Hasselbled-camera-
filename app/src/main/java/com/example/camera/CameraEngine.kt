package com.example.camera

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.RggbChannelVector
import android.media.AudioManager
import android.media.MediaActionSound
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import android.util.Range
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraFilter
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.example.data.AspectRatioOption
import com.example.data.CameraHardwareCaps
import com.example.data.CameraUiState
import com.example.data.FlashMode
import com.example.data.MoreSubMode
import com.example.data.PrimaryMode
import com.example.data.VideoFrameRate
import com.example.data.VideoResolution
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Enhanced CameraX + Camera2 interop + GPU Low-Light Video + Computational Photography engine.
 * - Real auxiliary/hidden physical lens discovery via CameraLensDetector
 * - Encoder-verified device-specific Video Resolution & FPS configs
 * - Capture-synchronized shutter sound (plays ONLY on successful save!)
 * - Multi-frame Night Mode burst capture + alignment + temporal NR
 * - Real Portrait depth bokeh, Tilt-Shift selective blur, Text clarity, and Panorama stitching
 * - Custom GPU EGL/GLSL low-light video recording pipeline (with CameraX fallback)
 */
class CameraEngine(private val context: Context) {

    private val tag = "CameraEngine"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val lensDetector = CameraLensDetector(context)
    private val gpuVideoPipeline = CustomVideoPipeline(context)
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    var discoveryReport: AuxiliaryDiscoveryReport = lensDetector.discoverAll()
        private set

    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var preview: Preview? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var gpuPreviewUseCase: Preview? = null
    private var activeRecording: Recording? = null
    private var usingGpuVideoRecording = false
    private val panoFrames = mutableListOf<Bitmap>()

    private val mediaActionSound: MediaActionSound? = runCatching {
        MediaActionSound().apply {
            load(MediaActionSound.SHUTTER_CLICK)
            load(MediaActionSound.START_VIDEO_RECORDING)
            load(MediaActionSound.STOP_VIDEO_RECORDING)
        }
    }.getOrNull()

    private var boundLensKey: String = ""
    private var boundIsVideo: Boolean? = null
    private var boundAspectRatio: AspectRatioOption? = null
    private var boundVideoRes: VideoResolution? = null
    private var boundHiRes: Boolean? = null

    fun refreshLensReport() {
        discoveryReport = lensDetector.discoverAll()
    }

    @OptIn(ExperimentalCamera2Interop::class)
    suspend fun bindCamera(
        lifecycleOwner: LifecycleOwner,
        previewView: PreviewView,
        state: CameraUiState,
        onCapsDiscovered: (CameraHardwareCaps) -> Unit,
        onError: (String) -> Unit
    ) {
        if (usingGpuVideoRecording) return
        val provider = cameraProvider ?: getCameraProvider(context).also { cameraProvider = it }
        val activeRearLens = discoveryReport.rearLenses.getOrNull(state.selectedRearLensIndex)
            ?: discoveryReport.rearLenses.firstOrNull { it.lensType == LensType.WIDE_MAIN }
            ?: discoveryReport.rearLenses.firstOrNull()
        val targetLensKey = if (state.isFrontCamera) {
            "front_${discoveryReport.frontLens?.cameraId ?: "1"}"
        } else {
            "rear_${activeRearLens?.cameraId ?: "0"}_${activeRearLens?.physicalId ?: "pub"}"
        }

        val isVideo = state.isVideoActive
        val ratio = state.effectiveAspectRatio
        val videoRes = state.videoResolution
        val isHiRes = state.activeMoreSubMode == MoreSubMode.HI_RES

        if (camera != null &&
            boundLensKey == targetLensKey &&
            boundIsVideo == isVideo &&
            boundAspectRatio == ratio &&
            boundVideoRes == videoRes &&
            boundHiRes == isHiRes
        ) {
            applyLiveControls(state)
            return
        }

        val selector = buildCameraSelector(state.isFrontCamera, activeRearLens)
        val aspectInt = when (ratio) {
            AspectRatioOption.RATIO_16_9, AspectRatioOption.FULL -> AspectRatio.RATIO_16_9
            else -> AspectRatio.RATIO_4_3
        }
        val resolutionSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(
                AspectRatioStrategy(aspectInt, AspectRatioStrategy.FALLBACK_RULE_AUTO)
            )
            .build()

        val previewUseCase = Preview.Builder()
            .setResolutionSelector(resolutionSelector)
            .build()
            .also { it.setSurfaceProvider(previewView.surfaceProvider) }

        val imageCap = ImageCapture.Builder()
            .setResolutionSelector(resolutionSelector)
            .setCaptureMode(
                when {
                    state.actionModeEnabled -> ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY
                    isHiRes || state.activeMoreSubMode == MoreSubMode.NIGHT -> ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY
                    else -> ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY
                }
            )
            .setFlashMode(mapImageFlashMode(state.flashMode))
            .build()

        val quality = when (videoRes) {
            VideoResolution.RES_720P -> Quality.HD
            VideoResolution.RES_1080P -> Quality.FHD
            VideoResolution.RES_4K -> Quality.UHD
        }
        val recorder = Recorder.Builder()
            .setQualitySelector(
                QualitySelector.fromOrderedList(
                    listOf(quality, Quality.FHD, Quality.HD, Quality.SD)
                )
            )
            .build()
        val videoCap = VideoCapture.withOutput(recorder)

        try {
            provider.unbindAll()
            val bound = if (isVideo) {
                provider.bindToLifecycle(lifecycleOwner, selector, previewUseCase, videoCap)
            } else {
                provider.bindToLifecycle(lifecycleOwner, selector, previewUseCase, imageCap)
            }
            camera = bound
            preview = previewUseCase
            imageCapture = imageCap
            videoCapture = videoCap
            boundLensKey = targetLensKey
            boundIsVideo = isVideo
            boundAspectRatio = ratio
            boundVideoRes = videoRes
            boundHiRes = isHiRes

            val caps = queryHardwareCaps(bound, state.isFrontCamera, activeRearLens)
            onCapsDiscovered(caps)
            applyLiveControls(state)
        } catch (t: Throwable) {
            Log.e(tag, "Failed to bind camera use cases for $targetLensKey", t)
            onError(t.localizedMessage ?: "Unable to start camera")
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun buildCameraSelector(isFront: Boolean, rearLens: DetectedLensInfo?): CameraSelector {
        if (isFront) {
            return CameraSelector.DEFAULT_FRONT_CAMERA
        }
        val targetId = rearLens?.cameraId
        return if (targetId != null) {
            CameraSelector.Builder()
                .addCameraFilter(CameraFilter { infos ->
                    val matched = infos.filter { info ->
                        runCatching { Camera2CameraInfo.from(info).cameraId == targetId }.getOrDefault(false)
                    }
                    matched.ifEmpty { infos }
                })
                .requireLensFacing(CameraSelector.LENS_FACING_BACK)
                .build()
        } else {
            CameraSelector.DEFAULT_BACK_CAMERA
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun queryHardwareCaps(
        cam: Camera,
        isFront: Boolean,
        activeRear: DetectedLensInfo?
    ): CameraHardwareCaps {
        val zoomState = cam.cameraInfo.zoomState.value
        val expState = cam.cameraInfo.exposureState
        val evStep = expState.exposureCompensationStep.toFloat().takeIf { it > 0f } ?: 0.33f
        val evRange = expState.exposureCompensationRange

        val cam2Info = runCatching { Camera2CameraInfo.from(cam.cameraInfo) }.getOrNull()
        val camId = cam2Info?.cameraId ?: (if (isFront) "1" else "0")
        val targetLens = if (isFront) discoveryReport.frontLens else activeRear

        val supportedConfigs = targetLens?.supportedVideoConfigs.orEmpty()
        val resList = supportedConfigs.map { it.resolution }.ifEmpty {
            listOf(VideoResolution.RES_720P, VideoResolution.RES_1080P)
        }
        val fpsMap = supportedConfigs.associate { it.resolution to it.supportedFps }
        val supports4k = resList.contains(VideoResolution.RES_4K)
        val supports60 = supportedConfigs.any { it.supportedFps.contains(VideoFrameRate.FPS_60) }

        val hasUltra = discoveryReport.rearLenses.any { it.lensType == LensType.ULTRA_WIDE } ||
            (zoomState?.minZoomRatio ?: 1.0f) <= 0.7f
        val hasTele = discoveryReport.rearLenses.any { it.lensType == LensType.TELEPHOTO }

        val realZoomMin = (zoomState?.minZoomRatio ?: 1.0f)
        val realZoomMax = (zoomState?.maxZoomRatio ?: 10.0f)

        val rearLabels = buildList {
            if (hasUltra) add("0.6")
            add("1×")
            if (realZoomMax >= 2.0f) add("2")
        }

        return CameraHardwareCaps(
            sensorName = if (isFront) "Front Camera (ID $camId)" else when (targetLens?.lensType) {
                LensType.ULTRA_WIDE -> "Ultra-Wide (ID ${targetLens.physicalId ?: camId})"
                LensType.TELEPHOTO -> "Telephoto (ID ${targetLens.physicalId ?: camId})"
                else -> "Main Wide (ID $camId)"
            },
            activeCameraId = camId,
            activePhysicalId = targetLens?.physicalId,
            minZoom = realZoomMin,
            maxZoom = realZoomMax,
            hasUltraWide = hasUltra,
            hasTelephoto = hasTele,
            hasFlash = cam.cameraInfo.hasFlashUnit(),
            evMinIndex = evRange.lower,
            evMaxIndex = evRange.upper,
            evStep = evStep,
            isoMin = targetLens?.isoRange?.lower ?: 100,
            isoMax = targetLens?.isoRange?.upper ?: 3200,
            minExposureTimeNs = targetLens?.exposureTimeRangeNs?.lower ?: 250_000L,
            maxExposureTimeNs = targetLens?.exposureTimeRangeNs?.upper ?: 1_000_000_000L,
            minFocusDistance = targetLens?.minFocusDistance ?: 0f,
            supportsManualSensor = targetLens?.supportsManualSensor == true,
            supportsManualFocus = targetLens?.supportsManualFocus == true,
            supportsRawSensor = targetLens?.supportsRawSensor == true,
            supportsSustainedRawVideo = targetLens?.supportsSustainedRawVideo == true,
            supportsVideoStabilization = targetLens?.supportsVideoStabilization == true,
            supports4kVideo = supports4k,
            supports60fps = supports60,
            supportedVideoResolutions = resList,
            supportedFpsByRes = fpsMap,
            availableLensCount = discoveryReport.rearLenses.size + if (discoveryReport.frontLens != null) 1 else 0,
            rearLensLabels = rearLabels,
            auxiliaryNote = discoveryReport.inaccessibleNote,
            publicCameraIds = discoveryReport.allPublicCameraIds,
            logicalPhysicalMap = discoveryReport.logicalMultiCamPhysicalIds,
            apertureLabel = String.format(Locale.US, "f/%.1f", targetLens?.aperture ?: 1.8f),
            focalLengthMm = "${targetLens?.focalLength35mmEquiv ?: 24} mm"
        )
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun applyLiveControls(state: CameraUiState) {
        val cam = camera ?: return
        val caps = state.hardwareCaps

        val targetZoom = state.zoomRatio.coerceIn(caps.minZoom, caps.maxZoom)
        runCatching { cam.cameraControl.setZoomRatio(targetZoom) }

        imageCapture?.flashMode = mapImageFlashMode(state.flashMode)
        if (cam.cameraInfo.hasFlashUnit()) {
            val torchOn = state.flashMode == FlashMode.ALWAYS_ON ||
                (state.isVideoActive && state.flashMode == FlashMode.ON)
            runCatching { cam.cameraControl.enableTorch(torchOn) }
        }

        val evState = cam.cameraInfo.exposureState
        if (evState.isExposureCompensationSupported) {
            val step = evState.exposureCompensationStep.toFloat().takeIf { it > 0f } ?: 0.33f
            val idx = (state.evValue / step).roundToInt()
                .coerceIn(evState.exposureCompensationRange.lower, evState.exposureCompensationRange.upper)
            runCatching { cam.cameraControl.setExposureCompensationIndex(idx) }
        }

        val c2Control = runCatching { Camera2CameraControl.from(cam.cameraControl) }.getOrNull() ?: return
        val builder = CaptureRequestOptions.Builder()

        // Video stabilization wired directly to Camera2
        if (state.isVideoActive && state.settings.videoStabilization && caps.supportsVideoStabilization) {
            builder.setCaptureRequestOption(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
            )
        } else if (state.isVideoActive) {
            builder.setCaptureRequestOption(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            )
        }

        // Mode-specific Camera2 tuning
        when {
            state.activeMoreSubMode == MoreSubMode.MACRO && caps.supportsManualFocus -> {
                builder.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                builder.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, caps.minFocusDistance * 0.85f)
            }
            state.isProActive -> {
                if ((!state.isoAuto || !state.shutterAuto) && caps.supportsManualSensor) {
                    builder.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    if (!state.isoAuto) {
                        builder.setCaptureRequestOption(
                            CaptureRequest.SENSOR_SENSITIVITY,
                            state.isoValue.coerceIn(caps.isoMin, caps.isoMax)
                        )
                    }
                    if (!state.shutterAuto) {
                        val expNs = (1_000_000_000L / state.shutterSpeedDenom.coerceAtLeast(1))
                            .coerceIn(caps.minExposureTimeNs, caps.maxExposureTimeNs)
                        builder.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, expNs)
                    }
                } else {
                    builder.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                }

                if (!state.focusAuto && caps.supportsManualFocus) {
                    builder.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                    builder.setCaptureRequestOption(
                        CaptureRequest.LENS_FOCUS_DISTANCE,
                        (state.focusValue * caps.minFocusDistance).coerceIn(0f, caps.minFocusDistance)
                    )
                } else {
                    builder.setCaptureRequestOption(
                        CaptureRequest.CONTROL_AF_MODE,
                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                    )
                }

                if (!state.wbAuto) {
                    builder.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
                    builder.setCaptureRequestOption(
                        CaptureRequest.COLOR_CORRECTION_MODE,
                        CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX
                    )
                    builder.setCaptureRequestOption(
                        CaptureRequest.COLOR_CORRECTION_GAINS,
                        kelvinToRggbGains(state.wbKelvin)
                    )
                } else {
                    builder.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                }
            }
            else -> {
                builder.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                builder.setCaptureRequestOption(
                    CaptureRequest.CONTROL_AF_MODE,
                    if (state.isVideoActive) CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                    else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                )
                builder.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
            }
        }

        // Video target frame rate & low-light flicker reduction
        if (state.isVideoActive) {
            val fps = state.videoFrameRate.value
            val minFps = if (state.lowLightVideoBoost) fps.coerceAtMost(24) else fps.coerceAtMost(30)
            builder.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(minFps, fps))
            builder.setCaptureRequestOption(
                CaptureRequest.CONTROL_AE_ANTIBANDING_MODE,
                CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO
            )
            builder.setCaptureRequestOption(
                CaptureRequest.NOISE_REDUCTION_MODE,
                CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
            )
            builder.setCaptureRequestOption(
                CaptureRequest.EDGE_MODE,
                CaptureRequest.EDGE_MODE_HIGH_QUALITY
            )
        }

        runCatching { c2Control.setCaptureRequestOptions(builder.build()) }
    }

    fun focusAt(previewView: PreviewView, x: Float, y: Float) {
        val cam = camera ?: return
        val point = previewView.meteringPointFactory.createPoint(x, y)
        val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
            .setAutoCancelDuration(3, TimeUnit.SECONDS)
            .build()
        runCatching { cam.cameraControl.startFocusAndMetering(action) }
    }

    /**
     * Plays shutter click strictly on successful capture completion (never on tap or failure),
     * respecting user shutter sound toggle and device ringer policy.
     */
    private fun playShutterSuccessSound(soundEnabled: Boolean) {
        if (!soundEnabled) return
        val isSilent = audioManager.ringerMode == AudioManager.RINGER_MODE_SILENT
        if (isSilent) return
        runCatching { mediaActionSound?.play(MediaActionSound.SHUTTER_CLICK) }
    }

    /**
     * Unified capture entry point routing each mode to its REAL processing implementation:
     * - NIGHT: Multi-frame burst capture -> alignment -> temporal NR -> tone mapping
     * - PORTRAIT: Real background depth-blur bokeh according to portraitBlurLevel
     * - TILT-SHIFT: Real selective focus blur rendered directly into the saved JPEG
     * - TEXT: Document clarity enhancement
     * - PANO: Keyframe accumulation + horizontal stitching
     * - PHOTO / PRO / HI-RES / MACRO: Full-quality MediaStore capture
     */
    fun captureForActiveMode(
        state: CameraUiState,
        onProcessingChanged: (Boolean) -> Unit,
        onSaved: (Uri, String) -> Unit,
        onError: (String) -> Unit
    ) {
        val cap = imageCapture ?: run {
            onError("Camera not ready")
            return
        }

        when {
            state.activeMoreSubMode == MoreSubMode.NIGHT -> {
                captureNightBurst(cap, state, onProcessingChanged, onSaved, onError)
            }
            state.primaryMode == PrimaryMode.PORTRAIT && state.portraitBlurLevel > 0.05f -> {
                captureAndTransform(
                    cap = cap,
                    state = state,
                    label = "Portrait saved",
                    onProcessingChanged = onProcessingChanged,
                    transform = { bmp -> NightModeProcessor.processPortraitBokeh(bmp, state.portraitBlurLevel) },
                    onSaved = onSaved,
                    onError = onError
                )
            }
            state.activeMoreSubMode == MoreSubMode.TILT_SHIFT -> {
                captureAndTransform(
                    cap = cap,
                    state = state,
                    label = "Tilt-Shift saved",
                    onProcessingChanged = onProcessingChanged,
                    transform = { bmp -> NightModeProcessor.processTiltShift(bmp, state.tiltShiftPos) },
                    onSaved = onSaved,
                    onError = onError
                )
            }
            state.activeMoreSubMode == MoreSubMode.TEXT -> {
                captureAndTransform(
                    cap = cap,
                    state = state,
                    label = "Document scan saved",
                    onProcessingChanged = onProcessingChanged,
                    transform = { bmp -> NightModeProcessor.processTextClarity(bmp) },
                    onSaved = onSaved,
                    onError = onError
                )
            }
            state.activeMoreSubMode == MoreSubMode.PANO -> {
                capturePanoramaStep(cap, state, onProcessingChanged, onSaved, onError)
            }
            else -> {
                takeStandardPhoto(cap, state, onSaved, onError)
            }
        }
    }

    private fun captureNightBurst(
        cap: ImageCapture,
        state: CameraUiState,
        onProcessingChanged: (Boolean) -> Unit,
        onSaved: (Uri, String) -> Unit,
        onError: (String) -> Unit
    ) {
        val targetFrames = state.nightBurstFrames.coerceIn(3, 7)
        onProcessingChanged(true)
        scope.launch {
            val frames = mutableListOf<Bitmap>()
            try {
                for (i in 0 until targetFrames) {
                    val bmp = captureSingleBitmap(cap, mirror = state.isFrontCamera && state.settings.mirrorSelfie)
                    if (bmp != null) frames.add(bmp)
                }
                if (frames.isEmpty()) {
                    onProcessingChanged(false)
                    onError("Night burst capture failed")
                    return@launch
                }
                val result = NightModeProcessor.processNightBurst(
                    frames = frames,
                    tripodMode = state.nightTripodMode
                )
                val uri = saveBitmapToMediaStore(result.bitmap, prefix = "NIGHT_")
                frames.forEach { it.recycle() }
                result.bitmap.recycle()
                onProcessingChanged(false)
                if (uri != null) {
                    playShutterSuccessSound(state.settings.shutterSound)
                    val tagMsg = if (result.stats.lowLightDetected) {
                        "Night saved (${result.stats.alignedFrames}/${result.stats.inputFrames} frames aligned)"
                    } else {
                        "Saved (bright scene · ${result.stats.alignedFrames} frames)"
                    }
                    onSaved(uri, tagMsg)
                } else {
                    onError("Failed to save night photo")
                }
            } catch (t: Throwable) {
                frames.forEach { runCatching { it.recycle() } }
                onProcessingChanged(false)
                onError(t.localizedMessage ?: "Night processing failed")
            }
        }
    }

    private fun capturePanoramaStep(
        cap: ImageCapture,
        state: CameraUiState,
        onProcessingChanged: (Boolean) -> Unit,
        onSaved: (Uri, String) -> Unit,
        onError: (String) -> Unit
    ) {
        scope.launch {
            val bmp = captureSingleBitmap(cap, mirror = false)
            if (bmp == null) {
                onError("Panorama frame failed")
                return@launch
            }
            panoFrames.add(bmp)
            if (panoFrames.size < 3) {
                playShutterSuccessSound(state.settings.shutterSound)
                onError("Pano frame ${panoFrames.size}/3 captured — pan right & tap again")
            } else {
                onProcessingChanged(true)
                val stitched = NightModeProcessor.stitchPanorama(panoFrames.toList())
                val uri = saveBitmapToMediaStore(stitched, prefix = "PANO_")
                panoFrames.forEach { it.recycle() }
                panoFrames.clear()
                stitched.recycle()
                onProcessingChanged(false)
                if (uri != null) {
                    playShutterSuccessSound(state.settings.shutterSound)
                    onSaved(uri, "Panorama saved (3 frames stitched)")
                } else {
                    onError("Failed to save panorama")
                }
            }
        }
    }

    private fun captureAndTransform(
        cap: ImageCapture,
        state: CameraUiState,
        label: String,
        onProcessingChanged: (Boolean) -> Unit,
        transform: suspend (Bitmap) -> Bitmap,
        onSaved: (Uri, String) -> Unit,
        onError: (String) -> Unit
    ) {
        onProcessingChanged(true)
        scope.launch {
            try {
                val bmp = captureSingleBitmap(cap, mirror = state.isFrontCamera && state.settings.mirrorSelfie)
                if (bmp == null) {
                    onProcessingChanged(false)
                    onError("Capture failed")
                    return@launch
                }
                val processed = transform(bmp)
                val uri = saveBitmapToMediaStore(processed, prefix = "IMG_")
                if (processed !== bmp) bmp.recycle()
                processed.recycle()
                onProcessingChanged(false)
                if (uri != null) {
                    playShutterSuccessSound(state.settings.shutterSound)
                    onSaved(uri, label)
                } else {
                    onError("Failed to save photo")
                }
            } catch (t: Throwable) {
                onProcessingChanged(false)
                onError(t.localizedMessage ?: "Processing error")
            }
        }
    }

    private fun takeStandardPhoto(
        cap: ImageCapture,
        state: CameraUiState,
        onSaved: (Uri, String) -> Unit,
        onError: (String) -> Unit
    ) {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val contentValues = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "IMG_$timestamp")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/ProCamera")
            }
        }
        val metadata = ImageCapture.Metadata().apply {
            isReversedHorizontal = state.isFrontCamera && state.settings.mirrorSelfie
        }
        val outputOptions = ImageCapture.OutputFileOptions.Builder(
            context.contentResolver,
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            contentValues
        ).setMetadata(metadata).build()

        cap.takePicture(
            outputOptions,
            ContextCompat.getMainExecutor(context),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                    // Shutter click synchronized strictly with successful capture!
                    playShutterSuccessSound(state.settings.shutterSound)
                    val msg = if (state.activeMoreSubMode == MoreSubMode.HI_RES) "Hi-Res photo saved" else "Photo saved"
                    outputFileResults.savedUri?.let { onSaved(it, msg) }
                }

                override fun onError(exception: ImageCaptureException) {
                    Log.e(tag, "Photo capture failed", exception)
                    onError(exception.localizedMessage ?: "Photo capture failed")
                }
            }
        )
    }

    private suspend fun captureSingleBitmap(cap: ImageCapture, mirror: Boolean): Bitmap? =
        suspendCancellableCoroutine { cont ->
            cap.takePicture(
                ContextCompat.getMainExecutor(context),
                object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        val bmp = runCatching { imageProxyToBitmap(image, mirror) }.getOrNull()
                        image.close()
                        if (cont.isActive) cont.resume(bmp)
                    }

                    override fun onError(exception: ImageCaptureException) {
                        Log.e(tag, "Burst frame failed", exception)
                        if (cont.isActive) cont.resume(null)
                    }
                }
            )
        }

    private fun imageProxyToBitmap(image: ImageProxy, mirror: Boolean): Bitmap? {
        val bytes = when (image.format) {
            ImageFormat.JPEG -> {
                val buf: ByteBuffer = image.planes[0].buffer
                ByteArray(buf.remaining()).also { buf.get(it) }
            }
            else -> null
        } ?: return null
        val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        val rot = image.imageInfo.rotationDegrees
        if (rot == 0 && !mirror) return raw
        val matrix = Matrix().apply {
            if (rot != 0) postRotate(rot.toFloat())
            if (mirror) postScale(-1f, 1f)
        }
        val out = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
        if (out !== raw) raw.recycle()
        return out
    }

    private suspend fun saveBitmapToMediaStore(bitmap: Bitmap, prefix: String): Uri? =
        withContext(Dispatchers.IO) {
            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val cv = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "$prefix$timestamp")
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/ProCamera")
                }
            }
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv) ?: return@withContext null
            val ok = runCatching {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 94, out)
                } ?: false
            }.getOrDefault(false)
            if (ok) uri else {
                runCatching { context.contentResolver.delete(uri, null, null) }
                null
            }
        }

    /**
     * Starts video recording using our custom GPU Low-Light Processing Pipeline (EGL/GLSL -> MediaCodec -> MediaMuxer)
     * whenever API 26+ is available; gracefully falls back to CameraX Recorder if hardware EGL rejects config.
     */
    @SuppressLint("MissingPermission")
    fun startVideoRecording(
        lifecycleOwner: LifecycleOwner,
        state: CameraUiState,
        hasAudioPermission: Boolean,
        onStarted: () -> Unit,
        onSaved: (Uri, String) -> Unit,
        onError: (String) -> Unit
    ) {
        if (activeRecording != null || usingGpuVideoRecording) return
        val activeRear = discoveryReport.rearLenses.getOrNull(state.selectedRearLensIndex)
        val matchedConfig = (if (state.isFrontCamera) discoveryReport.frontLens else activeRear)
            ?.supportedVideoConfigs
            ?.firstOrNull { it.resolution == state.videoResolution }

        val targetW = matchedConfig?.width ?: when (state.videoResolution) {
            VideoResolution.RES_720P -> 1280
            VideoResolution.RES_1080P -> 1920
            VideoResolution.RES_4K -> 3840
        }
        val targetH = matchedConfig?.height ?: when (state.videoResolution) {
            VideoResolution.RES_720P -> 720
            VideoResolution.RES_1080P -> 1080
            VideoResolution.RES_4K -> 2160
        }
        val bitrate = matchedConfig?.maxBitrateBps ?: 16_000_000

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && cameraProvider != null && preview != null) {
            usingGpuVideoRecording = true
            if (state.settings.shutterSound && audioManager.ringerMode != AudioManager.RINGER_MODE_SILENT) {
                runCatching { mediaActionSound?.play(MediaActionSound.START_VIDEO_RECORDING) }
            }
            gpuVideoPipeline.prepareAndStart(
                width = targetW,
                height = targetH,
                fps = state.videoFrameRate.value,
                bitrateBps = bitrate,
                recordAudio = hasAudioPermission && state.settings.recordAudio,
                lowLightBoost = state.lowLightVideoBoost,
                onReadySurface = { gpuSurface ->
                    scope.launch {
                        runCatching {
                            val gpuUseCase = Preview.Builder()
                                .build()
                                .apply {
                                    setSurfaceProvider { req ->
                                        req.provideSurface(gpuSurface, ContextCompat.getMainExecutor(context)) {}
                                    }
                                }
                            gpuPreviewUseCase = gpuUseCase
                            val selector = buildCameraSelector(state.isFrontCamera, activeRear)
                            cameraProvider?.unbindAll()
                            camera = cameraProvider?.bindToLifecycle(lifecycleOwner, selector, preview, gpuUseCase)
                            onStarted()
                        }.onFailure { err ->
                            Log.e(tag, "GPU surface bind failed, falling back to CameraX Recorder", err)
                            usingGpuVideoRecording = false
                            gpuVideoPipeline.stop()
                            startFallbackCameraXVideo(state, hasAudioPermission, onStarted, onSaved, onError)
                        }
                    }
                },
                onSaved = { uri ->
                    usingGpuVideoRecording = false
                    onSaved(uri, "Low-light GPU video saved (${state.videoResolution.label}·${state.videoFrameRate.value})")
                },
                onError = { err ->
                    usingGpuVideoRecording = false
                    onError(err)
                }
            )
            return
        }

        startFallbackCameraXVideo(state, hasAudioPermission, onStarted, onSaved, onError)
    }

    @SuppressLint("MissingPermission")
    private fun startFallbackCameraXVideo(
        state: CameraUiState,
        hasAudioPermission: Boolean,
        onStarted: () -> Unit,
        onSaved: (Uri, String) -> Unit,
        onError: (String) -> Unit
    ) {
        val cap = videoCapture ?: run {
            onError("Video engine not ready")
            return
        }
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val contentValues = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "VID_$timestamp")
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/ProCamera")
            }
        }
        val mediaStoreOutput = MediaStoreOutputOptions.Builder(
            context.contentResolver,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        ).setContentValues(contentValues).build()

        val pending = cap.output.prepareRecording(context, mediaStoreOutput).apply {
            if (hasAudioPermission && state.settings.recordAudio) withAudioEnabled()
        }
        activeRecording = pending.start(ContextCompat.getMainExecutor(context)) { event ->
            when (event) {
                is VideoRecordEvent.Start -> {
                    if (state.settings.shutterSound && audioManager.ringerMode != AudioManager.RINGER_MODE_SILENT) {
                        runCatching { mediaActionSound?.play(MediaActionSound.START_VIDEO_RECORDING) }
                    }
                    onStarted()
                }
                is VideoRecordEvent.Finalize -> {
                    activeRecording = null
                    if (event.hasError()) {
                        onError("Recording error (${event.error})")
                    } else {
                        event.outputResults.outputUri.takeIf { it != Uri.EMPTY }?.let {
                            onSaved(it, "Video saved (${state.videoResolution.label})")
                        }
                    }
                }
            }
        }
    }

    fun stopVideoRecording(playSound: Boolean) {
        if (usingGpuVideoRecording) {
            gpuVideoPipeline.stop()
            usingGpuVideoRecording = false
            boundIsVideo = null // force clean rebind back to preview+recorder
        } else {
            activeRecording?.stop()
            activeRecording = null
        }
        if (playSound && audioManager.ringerMode != AudioManager.RINGER_MODE_SILENT) {
            runCatching { mediaActionSound?.play(MediaActionSound.STOP_VIDEO_RECORDING) }
        }
    }

    fun release() {
        runCatching { if (usingGpuVideoRecording) gpuVideoPipeline.stop() }
        runCatching { activeRecording?.stop() }
        activeRecording = null
        panoFrames.forEach { runCatching { it.recycle() } }
        panoFrames.clear()
        runCatching { mediaActionSound?.release() }
        runCatching { cameraProvider?.unbindAll() }
    }

    private fun mapImageFlashMode(mode: FlashMode): Int = when (mode) {
        FlashMode.OFF -> ImageCapture.FLASH_MODE_OFF
        FlashMode.ON -> ImageCapture.FLASH_MODE_ON
        FlashMode.AUTO -> ImageCapture.FLASH_MODE_AUTO
        FlashMode.ALWAYS_ON -> ImageCapture.FLASH_MODE_OFF
    }

    private fun kelvinToRggbGains(kelvin: Int): RggbChannelVector {
        val temp = kelvin.coerceIn(1800, 10000) / 100.0
        val red = if (temp <= 66.0) 255.0 else 329.698727446 * (temp - 60.0).pow(-0.1332047592)
        val green = if (temp <= 66.0) 99.4708025861 * ln(temp) - 161.1195681661
        else 288.1221695283 * (temp - 60.0).pow(-0.0755148492)
        val blue = when {
            temp >= 66.0 -> 255.0
            temp <= 19.0 -> 0.0
            else -> 138.5177312231 * ln(temp - 10.0) - 305.0447927307
        }
        val rNorm = (red.coerceIn(1.0, 255.0) / 255.0).toFloat()
        val gNorm = (green.coerceIn(1.0, 255.0) / 255.0).toFloat()
        val bNorm = (blue.coerceIn(1.0, 255.0) / 255.0).toFloat()
        return RggbChannelVector(
            (gNorm / rNorm).coerceIn(0.6f, 3.2f),
            1.0f,
            1.0f,
            (gNorm / bNorm).coerceIn(0.6f, 3.2f)
        )
    }

    private suspend fun getCameraProvider(context: Context): ProcessCameraProvider =
        suspendCancellableCoroutine { cont ->
            val future = ProcessCameraProvider.getInstance(context)
            future.addListener({
                try {
                    cont.resume(future.get())
                } catch (e: Throwable) {
                    cont.cancel(e)
                }
            }, ContextCompat.getMainExecutor(context))
        }
}
