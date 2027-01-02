package com.example.camera

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.RggbChannelVector
import android.media.AudioManager
import android.media.MediaActionSound
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.provider.MediaStore
import java.util.concurrent.ConcurrentHashMap
import android.util.Log
import android.util.Range
import android.util.Rational
import android.util.Size
import android.view.OrientationEventListener
import android.view.Surface
import android.view.TextureView
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraFilter
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.MirrorMode
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.example.data.AspectRatioOption
import com.example.data.CameraHardwareCaps
import com.example.data.CameraUiState
import com.example.data.FlashMode
import com.example.data.MoreSubMode
import com.example.data.PrimaryMode
import com.example.data.RearLensUiOption
import com.example.data.VideoFrameRate
import com.example.data.VideoResolution
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Rebuilt Camera Engine:
 * - REAL YUV_420_888 video pipeline via CameraX ImageAnalysis (or native Camera2 ImageReader for
 *   hidden physical cameras) -> OpenGL ES Y/U/V shaders -> MediaCodec AVC -> MediaMuxer MP4.
 *   NO SurfaceTexture / GL_TEXTURE_EXTERNAL_OES input and NO silent fallback to unprocessed Recorder!
 * - TRUE HI_RES capture via native Camera2 ImageReader(JPEG) with API 31+
 *   SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION + SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION
 *   and on-disk JPEG dimension verification.
 * - Real auxiliary & hidden physical lens discovery and optical switching verified against
 *   CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID.
 */
class CameraEngine(private val context: Context) {

    private val tag = "CameraEngine"
    private val lensTag = "[LENS]"
    private val yuvTag = "[YUV_PIPELINE]"
    private val hiResTag = "[HI_RES]"

    private val scopeJob = SupervisorJob()
    private val scope = CoroutineScope(scopeJob + Dispatchers.Main.immediate)
    private val zoomDispatchHandler = Handler(Looper.getMainLooper())
    private val zoomDispatchLock = Any()
    private var pendingZoomRatio: Float? = null
    private var zoomDispatchScheduled = false
    private var lastZoomDispatchUptimeMs = 0L
    private val nativeZoomThreadDelegate = lazy {
        HandlerThread("ProCamZoomDispatch", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    }
    private val nativeZoomThread get() = nativeZoomThreadDelegate.value
    private val nativeZoomHandler by lazy { Handler(nativeZoomThread.looper) }
    private val nativeZoomLock = Any()
    private var pendingNativeZoomRatio: Float? = null
    private var pendingNativeZoomLensKey: String = ""
    private var pendingNativeZoomGen: Long = 0L
    private var nativeZoomScheduled = false
    private var lastAppliedZoomRatio: Float? = null
    @Volatile private var instantSwitchZoomGeneration: Long = 0L
    @Volatile private var lastAppliedZoomLensKey: String = ""
    @Volatile private var bindRequestGeneration: Long = 0L
    /** True while UnifiedZoomController is driving a live transition so applyLiveControls never snaps back to stale state.zoomRatio. */
    @Volatile var isUnifiedZoomAnimating: Boolean = false
    private val lensDetector = CameraLensDetector(context)
    private val yuvVideoPipeline = CustomVideoPipeline(context)
    private val nativeVideoRecorder = NativeCamera2VideoRecorder(context)
    private val highSpeedDetector by lazy {
        HighSpeedCapabilityDetector(context.getSystemService(Context.CAMERA_SERVICE) as CameraManager)
    }
    private val portraitAiEngine = PortraitAiEngine(context)
    private val depthAnythingV2Engine = DepthAnythingV2Engine(context)
    private val aiZoomEngine = RealEsrganZoomEngine(context)
    private val specialCapture = Camera2SpecialCapture(context).apply {
        onOisTelemetryUpdated = { telemetry ->
            yuvVideoPipeline.updateOisTelemetry(telemetry)
        }
    }
    private val masterRawCapture = MasterRawCapture(context)
    private val nativeHardwareCapsCache = ConcurrentHashMap<String, CameraHardwareCaps>()
    private val powerManager: PowerManager? by lazy {
        runCatching { context.getSystemService(Context.POWER_SERVICE) as? PowerManager }.getOrNull()
    }
    @Volatile private var thermalStatusListener: Any? = null
    @Volatile private var thermalListenerRegistered = false
    private val lutRepository = LutRepository(context)
    private val gyroTracker by lazy { GyroMotionTracker(context) }
    val aiAeController = AiAutoExposureController()
    @Volatile private var aiAeEnabled = false
    @Volatile private var activeAiEvDelta = 0f
    @Volatile private var teachingOverrideEv: Float? = null
    @Volatile private var lastAppliedEvIdx: Int? = null
    @Volatile private var lastAppliedAwbLock: Boolean = false
    @Volatile private var devicePitchDownDeg: Float = 0f
    private val sensorManagerForTilt: android.hardware.SensorManager? by lazy {
        runCatching { context.getSystemService(Context.SENSOR_SERVICE) as? android.hardware.SensorManager }.getOrNull()
    }
    private val tiltSensorListener = object : android.hardware.SensorEventListener {
        override fun onSensorChanged(event: android.hardware.SensorEvent?) {
            val v = event?.values ?: return
            if (v.size < 3) return
            val gx = v[0]
            val gy = v[1]
            val gz = v[2]
            val norm = kotlin.math.sqrt(gx * gx + gy * gy + gz * gz).coerceAtLeast(1e-4f)
            // Rear camera optical axis points along -Z. When pointing straight down at the ground,
            // gravity pulls along -Z so -gz/norm -> +1.0 (pitchDown = 90 deg).
            // When held upright facing the horizon, gz ≈ 0 (pitchDown ≈ 0 deg).
            val cosFromDown = (-gz / norm).coerceIn(-1f, 1f)
            val degFromStraightDown = Math.toDegrees(kotlin.math.acos(cosFromDown).toDouble()).toFloat()
            val rawPitchDown = (90f - degFromStraightDown).coerceIn(-90f, 90f)
            devicePitchDownDeg += (rawPitchDown - devicePitchDownDeg) * 0.25f
        }
        override fun onAccuracyChanged(sensor: android.hardware.Sensor?, accuracy: Int) {}
    }
    @Volatile private var tiltListenerRegistered = false
    @Volatile private var physicalDeviceRotationDegrees: Int = 0
    @Volatile private var hasPhysicalDeviceRotation: Boolean = false
    private val deviceOrientationListenerDelegate = lazy {
        object : OrientationEventListener(
            context.applicationContext,
            android.hardware.SensorManager.SENSOR_DELAY_NORMAL
        ) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                val next = DeviceOrientationMath.sensorAngleToDisplayRotationDegrees(
                    sensorAngleDeg = orientation,
                    previousDisplayRotDeg = physicalDeviceRotationDegrees
                )
                physicalDeviceRotationDegrees = next
                hasPhysicalDeviceRotation = true
            }
        }
    }
    @Volatile private var deviceOrientationTrackingEnabled = false
    @Volatile private var aiAeDecisionCallback: ((AiExposureDecision) -> Unit)? = null
    private val yuvAnalyzerExecutorDelegate = lazy {
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "ProCamYuvAnalyzer").apply { priority = Thread.NORM_PRIORITY + 1 }
        }
    }
    private val yuvAnalyzerExecutor get() = yuvAnalyzerExecutorDelegate.value
    private val portraitAnalyzerExecutorDelegate = lazy {
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "ProCamPortraitAnalyzer").apply { priority = Thread.NORM_PRIORITY }
        }
    }
    private val portraitAnalyzerExecutor get() = portraitAnalyzerExecutorDelegate.value
    private val audioManager by lazy { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager }

    @Volatile
    var discoveryReport: AuxiliaryDiscoveryReport = AuxiliaryDiscoveryReport(
        allPublicCameraIds = emptyList(),
        allDiscoveredRearLenses = emptyList(),
        rearLenses = emptyList(),
        frontLens = null,
        logicalMultiCamPhysicalIds = emptyMap(),
        physicalIdErrors = emptyMap(),
        accessibleVendorTagsSample = emptyList(),
        inaccessibleNote = null
    )
        private set

    @Volatile var isLensDiscoveryReady: Boolean = false
        private set
    private val discoveryLock = Any()
    private var discoveryDeferred: CompletableDeferred<AuxiliaryDiscoveryReport>? = null

    private fun ensureThermalListenerRegistered() {
        if (thermalListenerRegistered || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val pm = powerManager ?: return
        synchronized(this) {
            if (thermalListenerRegistered) return
            thermalListenerRegistered = true
            val listener = PowerManager.OnThermalStatusChangedListener { status ->
                yuvVideoPipeline.updateThermalStatus(status)
                if (status >= PowerManager.THERMAL_STATUS_SEVERE) {
                    specialCapture.stopBackground3APrewarm("thermal_severe_$status")
                } else {
                    syncBackground3APrewarm(latestCameraUiState)
                }
            }
            thermalStatusListener = listener
            runCatching { pm.addThermalStatusListener(listener) }
        }
    }

    /**
     * Runs Camera2 lens enumeration once on Dispatchers.Default so cold start never stalls
     * the main UI thread on Binder IPC or MediaCodecList queries.
     */
    suspend fun ensureLensDiscovery(): AuxiliaryDiscoveryReport {
        if (isLensDiscoveryReady) return discoveryReport
        val deferred = synchronized(discoveryLock) {
            discoveryDeferred?.let { return@synchronized it }
            CompletableDeferred<AuxiliaryDiscoveryReport>().also { newDef ->
                discoveryDeferred = newDef
                scope.launch(Dispatchers.Default) {
                    val t0 = SystemClock.elapsedRealtime()
                    val report = runCatching { lensDetector.discoverAll() }.getOrElse { err ->
                        Log.w(lensTag, "Background lens discovery failed: ${err.message}")
                        discoveryReport
                    }
                    discoveryReport = report
                    isLensDiscoveryReady = true
                    StartupProfiler.markMilestone(
                        "Background lens discovery (${report.rearLenses.size} rear)",
                        durationMs = SystemClock.elapsedRealtime() - t0
                    )
                    newDef.complete(report)
                }
            }
        }
        return deferred.await()
    }

    /**
     * Warms up lens discovery, CameraX ProcessCameraProvider, and thermal monitoring
     * asynchronously without blocking the first rendered frame.
     */
    fun prewarmAsync() {
        scope.launch(Dispatchers.Default) {
            ensureThermalListenerRegistered()
            ensureLensDiscovery()
        }
        runCatching { ProcessCameraProvider.getInstance(context) }
    }

    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var preview: Preview? = null
    private var imageCapture: ImageCapture? = null
    private var yuvImageAnalysis: ImageAnalysis? = null
    private var portraitImageAnalysis: ImageAnalysis? = null

    private var usingYuvVideoRecording = false
    private var usingNativeCam2Session = false
    private var isCapturingHiRes = false
    private var isCapturingAiZoom = false
    val aiZoomDiagnostics: StateFlow<AiZoomDiagnostics> = aiZoomEngine.diagnostics
    val eisDiagnostics: StateFlow<EisDiagnosticsSnapshot> = yuvVideoPipeline.eisDiagnostics.snapshot

    fun warmUpAiZoomEnhance() {
        aiZoomEngine.warmUpAsync()
    }
    private var lensSwitchGen = 0L
    private var activePhysicalIdVerified: String? = null
    private var activeLensRouteLabel: String = "CameraX"
    private var lastLensSwitchError: String? = null
    private var lastCameraXReleaseSummary: String = "Not attempted"
    private var lastYuvStageLabel: String? = null
    private var requestedVsActualVideoSummary: String? = null
    private var lastVideoPipelineStatus: String? = null
    private var lastPhotoCaptureInfo: String? = null
    private var lastNightCaptureSummary: String? = null
    private var lastSuperResSummary: String? = null
    private var nativeVideoOnSaved: ((Uri, String) -> Unit)? = null
    private var nativeVideoOnError: ((String) -> Unit)? = null
    private var cachedSlowMoOptions: Pair<String, List<SlowMoOption>>? = null
    private var cachedTimeLapseOptions: Pair<String, List<TimeLapseResolutionOption>>? = null
    private var tempNativePreviewSurface: Surface? = null
    private var latestLifecycleOwner: LifecycleOwner? = null
    private var latestPreviewView: PreviewView? = null
    private var latestGlLutPreviewView: GlLutPreviewView? = null
    private var latestYuvPreviewView: YuvPreviewView? = null
    private var latestYuvPreviewSurface: Surface? = null
    private var latestYuvPreviewWidth: Int = 0
    private var latestYuvPreviewHeight: Int = 0
    private var latestYuvPreviewState: CameraUiState? = null
    private var latestCameraUiState: CameraUiState? = null
    private var boundYuvPreviewProcessingKey: String? = null
    private var latestYuvPreviewLens: DetectedLensInfo? = null
    private var latestYuvPreviewConfig: SupportedVideoConfig? = null
    private var latestYuvPreviewFps: Int = 30
    private var latestYuvPreviewOrientationHint: Int = 0
    private var latestYuvPreviewDisplayRotation: Int = 0
    private var isSwitchingYuvPreviewToRecord = false
    private var onCapsCallback: ((CameraHardwareCaps) -> Unit)? = null
    private var onFacesDetectedCallback: ((List<NormalizedFaceRect>) -> Unit)? = null
    private var lastFaceDispatchMs: Long = 0L
    private var activeSensorArrayRect: android.graphics.Rect? = null
    private var activeSensorOrientation: Int = 90
    private var activeNativeRearLens: DetectedLensInfo? = null
    private var latestInstantLensPreviewView: InstantLensPreviewView? = null
    private val _instantPhotoPreviewActive = MutableStateFlow(false)
    val instantPhotoPreviewActive: StateFlow<Boolean> = _instantPhotoPreviewActive.asStateFlow()
    private val _instantNativePreviewVisible = MutableStateFlow(false)
    val instantNativePreviewVisible: StateFlow<Boolean> = _instantNativePreviewVisible.asStateFlow()
    private val _instantNativePreviewIsUltraWide = MutableStateFlow(false)
    val instantNativePreviewIsUltraWide: StateFlow<Boolean> = _instantNativePreviewIsUltraWide.asStateFlow()
    @Volatile private var instantPhotoLensSwitchPending = false
    @Volatile private var instantVideoLensSwitchPending = false
    @Volatile private var skipNextPhotoNativeLiveControls = false
    @Volatile private var skipNextVideoNativeLiveControls = false
    private var boundInstantVideoSwitchEnabled: Boolean? = null
    private val instantPhotoUnavailableKeys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    @Volatile private var recordingLensSwitchPending = false
    @Volatile private var recordingLensSwitchGeneration = 0L
    private var activeYuvRecordingFps: Int = 30
    private var activeYuvRecordingOutputWidth: Int = 0
    private var activeYuvRecordingOutputHeight: Int = 0
    private var activeYuvRecordingResolution: VideoResolution? = null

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
    private var boundVideoFps: VideoFrameRate? = null
    private var boundVideoStabilization: Boolean? = null
    private var boundHiRes: Boolean? = null
    private var boundUseGlLut: Boolean? = null
    private var boundPortraitActive: Boolean? = null
    private var boundNativeSurfaceMode: MoreSubMode? = null
    private var boundTimeLapseIntervalSec: Double? = null
    private var boundMirrorSelfie: Boolean? = null

    fun setYuvPreviewView(view: YuvPreviewView) {
        latestYuvPreviewView = view
        view.onSurfaceSizeChanged = { width, height ->
            latestYuvPreviewWidth = width
            latestYuvPreviewHeight = height
            if (nativeVideoRecorder.isActive) {
                nativeVideoRecorder.reapplyPreviewTransform(view)
            } else {
                yuvVideoPipeline.updatePreviewSize(width, height)
            }
        }
    }

    /**
     * Two independent TextureViews stay attached for the complete native Camera2 session.
     * Their SurfaceTextures are never reused for the other sensor, so a lens handoff only
     * changes alpha/visibility and never changes the buffer geometry underneath a live view.
     */
    fun setInstantLensPreviewView(view: InstantLensPreviewView) {
        // CameraScreen is recomposed for every zoom/frame-state update. Register the native
        // preview view only when the actual View instance changes; re-applying its selected
        // lens on every composition can race and cancel an in-flight awaitFreshFrame handoff.
        if (latestInstantLensPreviewView === view) return
        latestInstantLensPreviewView = view
        view.onPreviewFrameAvailable = { isUltraWide ->
            if (isUltraWide == _instantNativePreviewIsUltraWide.value &&
                latestCameraUiState?.activeMoreSubMode != MoreSubMode.PORTRAIT_VIDEO
            ) {
                _instantNativePreviewVisible.value = true
            }
        }
        view.onPreviewSurfaceDestroyed = { isUltraWide ->
            if (isUltraWide == _instantNativePreviewIsUltraWide.value) {
                _instantNativePreviewVisible.value = false
            }
        }
        view.setActiveUltraWide(_instantNativePreviewIsUltraWide.value, animate = false)
    }

    private fun prepareInstantLensPreviewSurfaces(
        primaryLens: DetectedLensInfo,
        standbyLens: DetectedLensInfo,
        state: CameraUiState,
        displayRotationEnum: Int,
        onReady: (primarySurface: Surface?, standbySurface: Surface?) -> Unit
    ) {
        val view = latestInstantLensPreviewView ?: run {
            Log.w(lensTag, "Dual native preview view is not attached; using YUV-only preview fallback")
            _instantNativePreviewVisible.value = false
            onReady(null, null)
            return
        }
        val posted = view.post {
            if (latestInstantLensPreviewView !== view) {
                _instantNativePreviewVisible.value = false
                onReady(null, null)
                return@post
            }
            val mainLens: DetectedLensInfo
            val ultraWideLens: DetectedLensInfo
            when {
                primaryLens.lensType == LensType.ULTRA_WIDE -> {
                    ultraWideLens = primaryLens
                    mainLens = standbyLens
                }
                standbyLens.lensType == LensType.ULTRA_WIDE -> {
                    mainLens = primaryLens
                    ultraWideLens = standbyLens
                }
                else -> {
                    Log.w(lensTag, "Instant preview pair does not contain a verified ultra-wide lens; YUV-only fallback")
                    _instantNativePreviewVisible.value = false
                    onReady(null, null)
                    return@post
                }
            }
            val ratio = state.effectiveAspectRatio.ratio
            val mainSize = resolveNativePreviewSize(mainLens, ratio)
            val ultraSize = resolveNativePreviewSize(ultraWideLens, ratio)
            fun sensorOrientation(lens: DetectedLensInfo): Int = runCatching {
                val id = lens.physicalId ?: lens.cameraId
                val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
                manager.getCameraCharacteristics(id).get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            }.getOrDefault(90)

            _instantNativePreviewVisible.value = false
            _instantNativePreviewIsUltraWide.value = primaryLens.lensType == LensType.ULTRA_WIDE
            // A new Camera2 session is setup, not a user lens switch: don't animate stale frames.
            view.setActiveUltraWide(_instantNativePreviewIsUltraWide.value, animate = false)
            view.providePreviewSurfaces(
                mainSize = mainSize,
                ultraWideSize = ultraSize,
                mainSensorOrientation = sensorOrientation(mainLens),
                ultraWideSensorOrientation = sensorOrientation(ultraWideLens),
                displayRotation = displayRotationEnum
            ) { mainSurface, ultraWideSurface ->
                val primarySurface = if (primaryLens.lensType == LensType.ULTRA_WIDE) ultraWideSurface else mainSurface
                val standbySurface = if (standbyLens.lensType == LensType.ULTRA_WIDE) ultraWideSurface else mainSurface
                if (!primarySurface.isValid || !standbySurface.isValid) {
                    Log.w(lensTag, "Dual native preview supplied an invalid Surface; keep YUV preview fallback")
                    _instantNativePreviewVisible.value = false
                    onReady(null, null)
                    return@providePreviewSurfaces
                }
                onReady(primarySurface, standbySurface)
            }
        }
        if (!posted) {
            _instantNativePreviewVisible.value = false
            onReady(null, null)
        }
    }

    private fun setInstantNativePreviewSource(
        lens: DetectedLensInfo,
        awaitFreshFrame: Boolean = false,
        frameBasedHandoff: Boolean = true,
        skipWarmupIfPrewarmed: Boolean = true
    ) {
        val isUltraWide = lens.lensType == LensType.ULTRA_WIDE
        val view = latestInstantLensPreviewView

        // The TextureView transition is the source of truth. Start/arm its handoff BEFORE
        // publishing the selected-lens StateFlow value, otherwise Compose can recompose in
        // between and issue a second default setActiveUltraWide() call without awaitFreshFrame.
        fun applyPreviewSelectionOnMain() {
            val liveState = latestCameraUiState
            if (view != null && latestInstantLensPreviewView === view && liveState?.isVideoActive != true) {
                view.setActiveUltraWide(
                    isUltraWide,
                    animate = true,
                    awaitFreshFrame = awaitFreshFrame,
                    frameBasedHandoff = frameBasedHandoff,
                    skipWarmupIfPrewarmed = skipWarmupIfPrewarmed
                )
            }
            _instantNativePreviewIsUltraWide.value = isUltraWide
            _instantNativePreviewVisible.value =
                liveState?.isVideoActive != true &&
                    liveState?.activeMoreSubMode != MoreSubMode.PORTRAIT_VIDEO &&
                    view?.isFrameReady(isUltraWide) == true
        }

        if (view != null && android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            val posted = view.post {
                if (latestInstantLensPreviewView === view) {
                    applyPreviewSelectionOnMain()
                }
            }
            if (!posted) {
                _instantNativePreviewIsUltraWide.value = isUltraWide
                _instantNativePreviewVisible.value = false
            }
        } else {
            applyPreviewSelectionOnMain()
        }
    }

    fun updateLatestCameraUiState(state: CameraUiState) {
        latestCameraUiState = state
    }

    fun currentYuvPreviewView(): YuvPreviewView? = latestYuvPreviewView

    /**
     * Coalesces high-frequency touch events to one Camera2/CameraX zoom command per display
     * frame. The latest value wins, so a slow camera-control future cannot build a backlog.
     * Pass [immediate] = true when handing off physical lenses so frame 0 starts at the exact
     * visually equivalent zoom without waiting up to 16 ms.
     */
    fun applyLiveZoom(requestedZoom: Float, immediate: Boolean = false) {
        if (!requestedZoom.isFinite() || requestedZoom <= 0f) return
        if (immediate) {
            synchronized(zoomDispatchLock) {
                pendingZoomRatio = null
                zoomDispatchScheduled = false
                lastZoomDispatchUptimeMs = SystemClock.uptimeMillis()
            }
            dispatchLiveZoom(requestedZoom, forceSubmit = true)
            return
        }
        synchronized(zoomDispatchLock) {
            pendingZoomRatio = requestedZoom
            if (zoomDispatchScheduled) return
            val now = SystemClock.uptimeMillis()
            val delayMs = if (lastZoomDispatchUptimeMs == 0L) 0L
            else (16L - (now - lastZoomDispatchUptimeMs)).coerceAtLeast(0L)
            zoomDispatchScheduled = true
            val dispatch = Runnable {
                val latest = synchronized(zoomDispatchLock) {
                    zoomDispatchScheduled = false
                    lastZoomDispatchUptimeMs = SystemClock.uptimeMillis()
                    val value = pendingZoomRatio
                    pendingZoomRatio = null
                    value
                }
                if (latest != null) dispatchLiveZoom(latest, forceSubmit = false)
            }
            zoomDispatchHandler.postDelayed(dispatch, delayMs)
        }
    }

    fun calibratedZoomEquivalent(lens: DetectedLensInfo?, isVideo: Boolean): Float {
        if (lens == null) return 1.0f
        val raw = if (isVideo) lens.videoZoomEquivalent else lens.zoomEquivalent
        return raw.takeIf { it.isFinite() && it > 0.05f } ?: lens.zoomEquivalent.coerceAtLeast(0.4f)
    }

    fun calibratedZoomEquivalent(option: RearLensUiOption?, isVideo: Boolean): Float {
        if (option == null || option.switchMethodLabel == "LOGICAL_ZOOM_RATIO") return 1.0f
        val match = discoveryReport.rearLenses.firstOrNull {
            it.cameraId == option.cameraId && it.physicalId == option.physicalId
        }
        return if (match != null) {
            calibratedZoomEquivalent(match, isVideo)
        } else {
            option.zoomEquivalent.coerceAtLeast(0.4f)
        }
    }

    fun calibratedMaxLocalZoom(option: RearLensUiOption, isVideo: Boolean): Float {
        if (option.switchMethodLabel == "LOGICAL_ZOOM_RATIO" || !option.isUltraWide) {
            return option.maxZoomRatio.coerceAtLeast(1.0f)
        }
        val match = discoveryReport.rearLenses.firstOrNull {
            it.cameraId == option.cameraId && it.physicalId == option.physicalId
        } ?: return option.maxZoomRatio.coerceAtLeast(1.0f)
        val hwMax = match.zoomRatioRange?.upper?.coerceAtLeast(1.0f) ?: option.maxZoomRatio.coerceAtLeast(1.0f)
        val eq = calibratedZoomEquivalent(match, isVideo)
        return ultraWideMaxLocalZoom(eq, hwMax, mainEquivalent = mainRearZoomEquivalent(isVideo))
    }

    private fun mainRearZoomEquivalent(isVideo: Boolean): Float {
        val main = discoveryReport.rearLenses.firstOrNull { it.lensType == LensType.WIDE_MAIN }
        return if (main != null) calibratedZoomEquivalent(main, isVideo) else 1.0f
    }

    /**
     * Non-blocking pre-sync of the inactive concurrent rear camera sensor so its Camera2 buffers
     * are already cropped to [targetGlobalZoom] (typically 1.0x equivalence) before physical handoff.
     */
    fun preSyncStandbyLensForTransition(targetGlobalZoom: Float, isVideo: Boolean) {
        if (!usingNativeCam2Session || !specialCapture.isInstantYuvInputReady()) return
        val mainEq = mainRearZoomEquivalent(isVideo)
        specialCapture.syncInactiveLensForHandoff(targetGlobalZoom, mainEq)
    }

    /**
     * Returns `true` when the active Main lens's latest Camera2-rendered frame is close enough
     * to [mainEq] for a seamless handoff to Ultra-Wide without exposing a jump from a higher zoom
     * (e.g. 2x / 3x / 10x pipeline lag). Returns `true` when hardware does not report zoom ratios.
     */
    fun isMainReadyForUltraWideHandoff(mainEq: Float, toleranceRatio: Float = 1.06f): Boolean {
        if (!usingNativeCam2Session || !specialCapture.isInstantYuvInputReady()) return true
        if (activeNativeRearLens?.lensType == LensType.ULTRA_WIDE) return true
        val isVideo = latestCameraUiState?.isVideoActive == true
        val renderedGlobal = specialCapture.renderedGlobalZoomForActiveLens(isVideo)
        if (renderedGlobal <= 0f) return true
        return renderedGlobal <= mainEq * toleranceRatio
    }

    private fun scheduleNativeZoomDispatch(
        safeZoom: Float,
        lensKey: String,
        submittedGen: Long,
        forceSubmit: Boolean
    ) {
        synchronized(nativeZoomLock) {
            pendingNativeZoomRatio = safeZoom
            pendingNativeZoomLensKey = lensKey
            pendingNativeZoomGen = submittedGen
            if (!forceSubmit && nativeZoomScheduled) return
            nativeZoomScheduled = true
        }
        nativeZoomHandler.post {
            val z: Float?
            val key: String
            val gen: Long
            synchronized(nativeZoomLock) {
                nativeZoomScheduled = false
                z = pendingNativeZoomRatio
                key = pendingNativeZoomLensKey
                gen = pendingNativeZoomGen
                pendingNativeZoomRatio = null
            }
            if (z == null || key != boundLensKey || gen != instantSwitchZoomGeneration) return@post
            val accepted = runCatching { specialCapture.applyNativeZoom(z) }.getOrDefault(false)
            if (!accepted && gen == instantSwitchZoomGeneration && lastAppliedZoomLensKey == key) {
                Log.w(lensTag, "Native off-main zoom dispatch rejected for $key zoom=$z")
            }
        }
    }

    private fun dispatchLiveZoom(requestedZoom: Float, forceSubmit: Boolean = false) {
        if (!requestedZoom.isFinite() || requestedZoom <= 0f) return
        // During a sensor handoff the Compose state changes before the old camera is released.
        // Never send the new sensor's local zoom ratio to the previously bound physical camera.
        val requestedState = latestCameraUiState
        if (requestedState != null && boundLensKey.isNotBlank()) {
            val requestedLens = resolveActiveRearLens(requestedState.selectedRearLensIndex)
            val expectedLensKey = if (requestedState.isFrontCamera) {
                "front_${discoveryReport.frontLens?.identityKey ?: "1"}"
            } else {
                "rear_${requestedLens?.identityKey ?: "0"}"
            }
            val bypassStaleUiCheck = isUnifiedZoomAnimating &&
                usingNativeCam2Session &&
                !requestedState.isFrontCamera &&
                activeNativeRearLens != null &&
                boundLensKey == "rear_${activeNativeRearLens?.identityKey}"
            if (!bypassStaleUiCheck && expectedLensKey != boundLensKey) return
        }
        val currentLensKey = boundLensKey
        val activeRearLens = activeNativeRearLens
        val isVideo = requestedState?.isVideoActive == true
        val posLockActive = isPositionLockActiveForVideo(requestedState)
        val effectiveRequestedZoom = if (posLockActive) 1.0f else requestedZoom
        val mainEq = mainRearZoomEquivalent(isVideo)
        val activeEq = calibratedZoomEquivalent(activeRearLens, isVideo)
        val safeZoom = if (!usingNativeCam2Session || activeRearLens == null) {
            effectiveRequestedZoom
        } else if (activeRearLens.lensType == LensType.ULTRA_WIDE &&
            activeRearLens.switchMethod != LensSwitchMethod.LOGICAL_ZOOM_RATIO
        ) {
            val hwMax = activeRearLens.zoomRatioRange?.upper?.coerceAtLeast(1.0f) ?: 10.0f
            effectiveRequestedZoom.coerceIn(
                1.0f,
                ultraWideMaxLocalZoom(activeEq, hwMax, mainEquivalent = mainEq)
            )
        } else {
            effectiveRequestedZoom
        }
        if (nativeVideoRecorder.isActive) {
            val st = latestCameraUiState
            val evStep = st?.hardwareCaps?.evStep?.takeIf { it > 0f } ?: 0.33f
            val evIdx = if (st != null) {
                (st.evValue / evStep).roundToInt().coerceIn(st.hardwareCaps.evMinIndex, st.hardwareCaps.evMaxIndex)
            } else 0
            val torchOn = st != null && (st.flashMode == FlashMode.ALWAYS_ON || (st.isVideoActive && st.flashMode == FlashMode.ON))
            val prev = lastAppliedZoomRatio
            if (!forceSubmit && prev != null && lastAppliedZoomLensKey == currentLensKey &&
                kotlin.math.abs(ln(prev / safeZoom)) < 0.0008f
            ) return
            instantSwitchZoomGeneration++
            nativeVideoRecorder.applyControls(evIdx, torchOn, safeZoom)
            lastAppliedZoomRatio = safeZoom
            lastAppliedZoomLensKey = currentLensKey
            return
        }
        if (usingNativeCam2Session) {
            if (recordingLensSwitchPending && !overlappedCandidatePreWarming && !postCommitZoomAllowed) return
            val prev = lastAppliedZoomRatio
            val isUhdStream = isVideo && (latestYuvPreviewConfig?.let {
                it.width >= 3200 || it.height >= 1800
            } == true)
            // Coalesce sub-0.3% zoom micro-steps on 4K streams so 120 Hz display frames
            // never saturate Camera2 setRepeatingRequest IPC during continuous transitions.
            val minLogDelta = if (isUhdStream) 0.003f else 0.0008f
            if (!forceSubmit && prev != null && lastAppliedZoomLensKey == currentLensKey &&
                kotlin.math.abs(ln(prev / safeZoom)) < minLogDelta
            ) return
            val submittedGen = ++instantSwitchZoomGeneration
            lastAppliedZoomRatio = safeZoom
            lastAppliedZoomLensKey = currentLensKey
            if (isVideo) {
                yuvVideoPipeline.updateEisZoomRatio(safeZoom)
                val globalZoom = if (activeRearLens != null &&
                    activeRearLens.switchMethod != LensSwitchMethod.LOGICAL_ZOOM_RATIO
                ) safeZoom * activeEq else safeZoom
                if (!posLockActive &&
                    !isUnifiedZoomAnimating &&
                    (globalZoom <= mainEq + 1.5f || activeRearLens?.lensType == LensType.ULTRA_WIDE)
                ) {
                    specialCapture.syncInactiveLensForHandoff(targetGlobalZoom = mainEq, mainEquivalent = mainEq)
                }
            }
            scheduleNativeZoomDispatch(
                safeZoom = safeZoom,
                lensKey = currentLensKey,
                submittedGen = submittedGen,
                forceSubmit = forceSubmit
            )
            return
        }

        val activeCamera = camera ?: return
        val zoomState = activeCamera.cameraInfo.zoomState.value
        val minZoom = zoomState?.minZoomRatio ?: 1.0f
        val maxZoom = zoomState?.maxZoomRatio ?: effectiveRequestedZoom.coerceAtLeast(minZoom)
        val target = effectiveRequestedZoom.coerceIn(minZoom, maxZoom.coerceAtLeast(minZoom))
        yuvVideoPipeline.updateEisZoomRatio(target)
        val previous = lastAppliedZoomRatio
        if (previous != null && previous > 0f &&
            kotlin.math.abs(ln(previous / target)) < 0.0008f
        ) return

        runCatching {
            val future = activeCamera.cameraControl.setZoomRatio(target)
            lastAppliedZoomRatio = target
            future.addListener({
                runCatching { future.get() }.onFailure {
                    if (lastAppliedZoomRatio?.let { applied ->
                            kotlin.math.abs(ln(applied / target)) < 0.0008f
                        } == true
                    ) {
                        lastAppliedZoomRatio = null
                    }
                    Log.w(tag, "Live zoom request was rejected by CameraX", it)
                }
            }, ContextCompat.getMainExecutor(context))
        }.onFailure {
            lastAppliedZoomRatio = null
            Log.w(tag, "Unable to submit live CameraX zoom request", it)
        }
    }

    /** Returns a stable per-lens identifier for learned AI Auto Exposure profiles. */
    fun activeLensKeyForAiAe(state: CameraUiState? = latestCameraUiState): String {
        val s = state ?: return "rear_main"
        if (s.isFrontCamera) return "front"
        val opt = s.hardwareCaps.rearLensOptions.getOrNull(s.selectedRearLensIndex)
        return when {
            opt?.isUltraWide == true -> "rear_ultrawide"
            opt?.isTelephoto == true -> "rear_tele"
            else -> "rear_main"
        }
    }

    /** Enables or disables the on-device ~15 FPS AI Auto Exposure & Ground-Consistent AWB loop. */
    fun configureAiAutoExposure(
        enabled: Boolean,
        state: CameraUiState,
        onDecision: ((AiExposureDecision) -> Unit)?
    ) {
        val wasEnabled = aiAeEnabled
        aiAeEnabled = enabled && state.isVideoActive
        aiAeDecisionCallback = onDecision
        yuvVideoPipeline.aiSceneSamplingEnabled = aiAeEnabled

        if (aiAeEnabled) {
            registerTiltSensorIfNeeded()
            yuvVideoPipeline.onSceneFeaturesSampled = { features ->
                handleAiAeSceneSample(features)
            }
        } else {
            unregisterTiltSensor()
            yuvVideoPipeline.onSceneFeaturesSampled = null
            yuvVideoPipeline.setAiWhiteBalanceTrim(1f, 1f, 1f)
            if (wasEnabled || activeAiEvDelta != 0f || teachingOverrideEv != null || lastAppliedAwbLock) {
                aiAeController.resetState()
                activeAiEvDelta = 0f
                teachingOverrideEv = null
                lastAppliedEvIdx = null
                if (lastAppliedAwbLock) {
                    lastAppliedAwbLock = false
                    applyExposureAndAwbOnly(state, evIdx = (state.evValue / (state.hardwareCaps.evStep.takeIf { it > 0f } ?: 0.33f)).roundToInt(), awbLock = false)
                }
                applyLiveControls(state)
                onDecision?.invoke(AiExposureDecision(sceneLabel = "Normal AE"))
            }
        }
    }

    private fun registerTiltSensorIfNeeded() {
        if (tiltListenerRegistered) return
        val sm = sensorManagerForTilt ?: return
        val sensor = sm.getDefaultSensor(android.hardware.Sensor.TYPE_GRAVITY)
            ?: sm.getDefaultSensor(android.hardware.Sensor.TYPE_ACCELEROMETER)
            ?: return
        tiltListenerRegistered = runCatching {
            sm.registerListener(tiltSensorListener, sensor, android.hardware.SensorManager.SENSOR_DELAY_NORMAL)
        }.getOrDefault(false)
    }

    private fun unregisterTiltSensor() {
        if (!tiltListenerRegistered) return
        tiltListenerRegistered = false
        runCatching { sensorManagerForTilt?.unregisterListener(tiltSensorListener) }
        devicePitchDownDeg = 0f
    }

    /** Temporarily overrides hardware EV while the user previews their manual teaching choice live. */
    fun setAiExposureTeachingOverride(targetEv: Float?, state: CameraUiState) {
        teachingOverrideEv = targetEv
        lastAppliedEvIdx = null
        applyLiveControls(state)
    }

    private fun effectiveEvValue(state: CameraUiState): Float {
        teachingOverrideEv?.let { return it }
        return if (aiAeEnabled && state.isVideoActive) {
            state.evValue + activeAiEvDelta
        } else {
            state.evValue
        }
    }

    private fun handleAiAeSceneSample(features: SceneLightingFeatures) {
        if (!aiAeEnabled || teachingOverrideEv != null) return
        val state = latestCameraUiState ?: return
        if (!state.isVideoActive) return
        val caps = state.hardwareCaps
        val evStep = caps.evStep.takeIf { it > 0f } ?: 0.33f
        val minEv = caps.evMinIndex * evStep
        val maxEv = caps.evMaxIndex * evStep
        val lensKey = activeLensKeyForAiAe(state)
        val (wbR, wbG, wbB) = specialCapture.activeLensWbGains()

        val decision = aiAeController.analyze(
            features = features,
            lensKey = lensKey,
            baseManualEv = state.evValue,
            minEv = minEv,
            maxEv = maxEv,
            liveWbRedGain = wbR,
            liveWbGreenGain = wbG,
            liveWbBlueGain = wbB,
            pitchDownDeg = devicePitchDownDeg,
            nowMs = SystemClock.uptimeMillis()
        )
        activeAiEvDelta = decision.smoothedDeltaEv

        val allowAiAwb = state.wbAuto || !state.isProActive
        val awb = if (allowAiAwb) decision.awbDecision else null
        if (awb != null) {
            yuvVideoPipeline.setAiWhiteBalanceTrim(awb.trimRed, awb.trimGreen, awb.trimBlue)
        } else {
            yuvVideoPipeline.setAiWhiteBalanceTrim(1f, 1f, 1f)
        }

        val targetEv = (state.evValue + decision.smoothedDeltaEv).coerceIn(minEv, maxEv)
        val evIdx = if (caps.evMaxIndex > caps.evMinIndex) {
            (targetEv / evStep).roundToInt().coerceIn(caps.evMinIndex, caps.evMaxIndex)
        } else {
            0
        }

        val wantAwbLock = awb?.shouldLockHardwareAwb == true
        val awbLockChanged = usingNativeCam2Session && wantAwbLock != lastAppliedAwbLock
        val shouldApplyHw = (caps.evMaxIndex > caps.evMinIndex && evIdx != lastAppliedEvIdx) || awbLockChanged
        val cb = aiAeDecisionCallback
        zoomDispatchHandler.post {
            if (!aiAeEnabled || teachingOverrideEv != null) return@post
            if (shouldApplyHw) {
                lastAppliedEvIdx = evIdx
                lastAppliedAwbLock = wantAwbLock
                val liveState = latestCameraUiState ?: state
                applyExposureAndAwbOnly(liveState, evIdx, if (usingNativeCam2Session) wantAwbLock else null)
            }
            cb?.invoke(decision)
        }
    }

    private fun applyExposureAndAwbOnly(state: CameraUiState, evIdx: Int, awbLock: Boolean? = null) {
        val torchOn = state.flashMode == FlashMode.ALWAYS_ON ||
            (state.isVideoActive && state.flashMode == FlashMode.ON)
        when {
            nativeVideoRecorder.isActive -> {
                nativeVideoRecorder.applyControls(evIdx, torchOn, state.zoomRatio)
            }
            usingNativeCam2Session -> {
                specialCapture.applyNativeControls(
                    evIndex = evIdx,
                    torchOn = torchOn,
                    zoomRatio = state.zoomRatio,
                    awbLock = awbLock
                )
            }
            else -> {
                val cam = camera ?: return
                val evState = cam.cameraInfo.exposureState
                if (evState.isExposureCompensationSupported) {
                    val clamped = evIdx.coerceIn(
                        evState.exposureCompensationRange.lower,
                        evState.exposureCompensationRange.upper
                    )
                    runCatching { cam.cameraControl.setExposureCompensationIndex(clamped) }
                }
            }
        }
    }

    fun refreshLensReport() {
        discoveryReport = lensDetector.discoverAll()
        isLensDiscoveryReady = true
    }

    private fun resolveMainRearIndex(): Int {
        val list = discoveryReport.rearLenses
        val mainIdx = list.indexOfFirst { it.lensType == LensType.WIDE_MAIN && it.physicalId == null }
            .takeIf { it >= 0 }
            ?: list.indexOfFirst { it.lensType == LensType.WIDE_MAIN }.takeIf { it >= 0 }
            ?: 0
        return mainIdx
    }

    private fun resolveActiveRearLens(selectedIndex: Int): DetectedLensInfo? {
        val list = discoveryReport.rearLenses
        return list.getOrNull(selectedIndex)
            ?: list.firstOrNull { it.lensType == LensType.WIDE_MAIN }
            ?: list.firstOrNull()
    }

    /**
     * Returns the main/ultra-wide YUV pair only when Android confirms that both sensor routes
     * can remain active concurrently: shared logical physical outputs or CameraManager's
     * concurrent public-camera set. This is the same hardware gate used for Photo and Video.
     */
    private fun resolveInstantStandbyPair(
        selectedLens: DetectedLensInfo,
        state: CameraUiState,
        primaryConfig: SupportedVideoConfig
    ): Pair<DetectedLensInfo, SupportedVideoConfig>? {
        if (!state.settings.instantLensSwitchEnabled ||
            state.isFrontCamera ||
            state.activeMoreSubMode == MoreSubMode.PORTRAIT_VIDEO
        ) return null
        val standbyType = when (selectedLens.lensType) {
            LensType.ULTRA_WIDE -> LensType.WIDE_MAIN
            LensType.WIDE_MAIN -> LensType.ULTRA_WIDE
            else -> return null
        }
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        fun openId(lens: DetectedLensInfo): String =
            if (lens.physicalId != null && lens.isStandalonePublic) lens.physicalId else lens.cameraId

        fun canRunTogether(candidate: DetectedLensInfo): Boolean {
            val sameLogicalPhysicalPair =
                selectedLens.cameraId == candidate.cameraId &&
                    (selectedLens.physicalId != null || candidate.physicalId != null) &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                    runCatching {
                        val parent = manager.getCameraCharacteristics(selectedLens.cameraId)
                        val physicalIds = parent.physicalCameraIds
                        parent.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                            ?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA) == true &&
                            (selectedLens.physicalId == null || selectedLens.physicalId in physicalIds) &&
                            (candidate.physicalId == null || candidate.physicalId in physicalIds)
                    }.getOrDefault(false)
            if (sameLogicalPhysicalPair) return true
            // Attempt Oppo-style persistent dual sessions for independently addressable rear
            // sensors even when the OEM omits the pair from concurrentCameraIds. The standby
            // open/configure operation is isolated and may fail without interrupting primary.
            val firstId = openId(selectedLens)
            val secondId = openId(candidate)
            // The separate-device opener can open a public camera ID. A hidden physical child
            // belonging to a different logical parent needs SessionConfiguration physical routing;
            // never label that parent-default stream as the requested ultra-wide lens.
            return firstId != secondId &&
                (candidate.physicalId == null || candidate.isStandalonePublic)
        }

        val standby = discoveryReport.rearLenses
            .filter { it.lensType == standbyType && it.identityKey != selectedLens.identityKey }
            .sortedByDescending { candidate ->
                when {
                    candidate.cameraId == selectedLens.cameraId && candidate.physicalId != null -> 4
                    candidate.physicalId != null -> 3
                    candidate.isStandalonePublic -> 2
                    else -> 1
                }
            }
            .firstOrNull(::canRunTogether) ?: return null
        val standbyConfig = resolveVerifiedVideoConfig(standby, primaryConfig.resolution)
            ?.takeIf { it.verifiedYuvStream } ?: return null
        // The native TextureViews use independent buffer sizes and transforms. The YUV
        // ingest keeps each Image's own row stride/dimensions, so the two sensors need not
        // advertise identical input sizes; both must merely support the active frame rate.
        val chosenFps = primaryConfig.supportedFps.firstOrNull { it.value == state.videoFrameRate.value }
            ?: primaryConfig.supportedFps.firstOrNull() ?: return null
        if (chosenFps !in standbyConfig.supportedFps) return null
        return standby to standbyConfig
    }

    private fun resolveInstantPhotoYuvConfig(lens: DetectedLensInfo): SupportedVideoConfig? {
        val candidates = lens.supportedVideoConfigs.filter { it.verifiedYuvStream }
        return candidates.firstOrNull { it.resolution == VideoResolution.RES_1080P &&
            VideoFrameRate.FPS_30 in it.supportedFps
        } ?: candidates
            .filter { VideoFrameRate.FPS_30 in it.supportedFps }
            .filter { it.width <= 1920 && it.height <= 1080 }
            .maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: candidates.minByOrNull { it.width.toLong() * it.height.toLong() }
    }

    /**
     * Hidden physical sub-cameras must be routed through OutputConfiguration, while OEM-probed
     * numeric IDs must be opened directly through Camera2 (they are not present in CameraX's
     * public camera list). Both use the native Camera2 preview/capture session.
     */
    private fun requiresNativeCamera2LensSession(lens: DetectedLensInfo?): Boolean {
        lens ?: return false
        if (lens.isStandalonePublic) return false
        return when (lens.switchMethod) {
            LensSwitchMethod.PHYSICAL_OUTPUT_CONFIG ->
                lens.physicalId != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
            LensSwitchMethod.PROBED_CAMERA_ID ->
                lens.physicalId == null
            else -> false
        }
    }

    /**
     * Select a PRIVATE/SurfaceTexture output supported by the physical sensor.
     * A YUV-supported size is not proof that the same size is legal for TextureView preview.
     */
    private fun resolveNativePreviewSize(lens: DetectedLensInfo, heightOverWidth: Float): Size {
        val id = lens.physicalId ?: lens.cameraId
        val sizes = runCatching {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            manager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(android.graphics.SurfaceTexture::class.java)
                ?.toList()
                .orEmpty()
        }.getOrDefault(emptyList())
        if (sizes.isEmpty()) return Size(1280, 720)
        val desiredAspect = 1f / heightOverWidth.coerceIn(0.25f, 1f)
        val preferredArea = 1920L * 1080L
        return sizes.filter { it.width <= 1920 && it.height <= 1080 }
            .ifEmpty { sizes }
            .minByOrNull { size ->
                val aspectError = kotlin.math.abs(size.width.toFloat() / size.height.coerceAtLeast(1) - desiredAspect)
                val areaError = kotlin.math.abs(size.width.toLong() * size.height - preferredArea).toDouble() / preferredArea
                aspectError * 1_000_000f + areaError.toFloat()
            } ?: Size(1280, 720)
    }
    private fun buildLensSwitchDiagnosticReport(
        lens: DetectedLensInfo,
        state: CameraUiState,
        reason: String,
        previewSize: Size,
        yuvWidth: Int,
        yuvHeight: Int,
        targetFps: Int,
        useGlPreview: Boolean
    ): String {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val publicIds = runCatching { manager.cameraIdList.toList() }
            .getOrElse { listOf("QUERY_FAILED: ${it.javaClass.simpleName}: ${it.message}") }
        val concurrentCameraSets = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { manager.concurrentCameraIds.map { it.toList().sorted() } }.getOrDefault(emptyList())
        } else emptyList()
        val openedId = if (lens.physicalId != null && lens.isStandalonePublic) lens.physicalId else lens.cameraId
        val physicalRouting = lens.physicalId != null && !lens.isStandalonePublic &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P

        fun describeCamera(id: String): String {
            return runCatching {
                val chars = manager.getCameraCharacteristics(id)
                val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val privateSizes = map?.getOutputSizes(android.graphics.SurfaceTexture::class.java)
                val yuvSizes = map?.getOutputSizes(ImageFormat.YUV_420_888)
                val jpegSizes = map?.getOutputSizes(ImageFormat.JPEG)
                val physicalIds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    runCatching { chars.physicalCameraIds.toList().sorted() }.getOrDefault(emptyList())
                } else emptyList()
                buildString {
                    appendLine("Camera ID: $id")
                    appendLine("  facing=${chars.get(CameraCharacteristics.LENS_FACING)} hardwareLevel=${chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)}")
                    val availableCapabilities = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                    appendLine("  capabilities=${availableCapabilities?.contentToString() ?: "null"}")
                    appendLine("  logicalMultiCameraCapability=${if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) availableCapabilities?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA) == true else false}")
                    appendLine("  physicalCameraIds=$physicalIds")
                    appendLine("  focalLengthsMm=${chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.contentToString() ?: "null"}")
                    appendLine("  sensorPhysicalSize=${chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)}")
                    appendLine("  pixelArray=${chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)} activeArray=${chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)}")
                    appendLine("  zoomRatioRange=${if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) else "API<30"}")
                    appendLine("  SurfaceTexture outputs=${privateSizes?.take(24)?.joinToString { "${it.width}x${it.height}" } ?: "none"}")
                    appendLine("  YUV_420_888 outputs=${yuvSizes?.take(24)?.joinToString { "${it.width}x${it.height}" } ?: "none"}")
                    appendLine("  JPEG outputs=${jpegSizes?.take(24)?.joinToString { "${it.width}x${it.height}" } ?: "none"}")
                }
            }.getOrElse { error ->
                "Camera ID: $id\n  CHARACTERISTICS QUERY FAILED: ${error.javaClass.name}: ${error.message}\n${error.stackTraceToString()}"
            }
        }

        val cameraIdsToInspect = listOfNotNull(lens.cameraId, lens.physicalId).distinct()
        val discovered = discoveryReport.allDiscoveredRearLenses.joinToString("\n") { candidate ->
            "  ${candidate.identityKey} type=${candidate.lensType} confidence=${candidate.discoveryConfidence} " +
                "switch=${candidate.switchMethod} focal=${candidate.focalLengthMm}mm eq35=${candidate.focalLength35mmEquiv}mm " +
                "zoomEquivalent=${candidate.zoomEquivalent} zoomRange=${candidate.zoomRatioRange} " +
                "standalone=${candidate.isStandalonePublic} backwardCompatible=${candidate.isBackwardCompatible} " +
                "YUV=${candidate.supportedYuvSizes.joinToString { "${it.width}x${it.height}" }}"
        }.ifEmpty { "  none" }

        return buildString {
            appendLine("ULTRA-WIDE / CAMERA2 LENS SWITCH DIAGNOSTIC")
            appendLine("Captured: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US).format(Date())}")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (device=${Build.DEVICE}, product=${Build.PRODUCT})")
            appendLine("Android: ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT}")
            appendLine("--------------------------------------------------")
            appendLine("FAILURE")
            appendLine(reason)
            appendLine("Low-level Camera2 callback detail:")
            appendLine(specialCapture.lastNativeSessionFailureDetails ?: "  No low-level Camera2 detail was recorded.")
            appendLine("--------------------------------------------------")
            appendLine("REQUESTED LENS")
            appendLine("identityKey=${lens.identityKey}")
            appendLine("label=${lens.label} type=${lens.lensType} confidence=${lens.discoveryConfidence}")
            appendLine("logicalCameraId=${lens.cameraId}")
            appendLine("physicalCameraId=${lens.physicalId ?: "none"}")
            appendLine("openedCameraId=$openedId")
            appendLine("isStandalonePublic=${lens.isStandalonePublic}")
            appendLine("isLogicalMultiCamera=${lens.isLogicalMultiCamera}")
            appendLine("switchMethod=${lens.switchMethod}")
            appendLine("accessNote=${lens.accessNote ?: "none"}")
            appendLine("physicalOutputRouting=$physicalRouting")
            appendLine("--------------------------------------------------")
            appendLine("REQUESTED SESSION")
            appendLine("mode=${state.primaryMode} moreMode=${state.activeMoreSubMode}")
            appendLine("aspectRatio=${state.effectiveAspectRatio} PRIVATE preview target=${previewSize.width}x${previewSize.height}")
            appendLine("previewSurface=${if (useGlPreview) "GL-provided Surface" else "TextureView SurfaceTexture"}")
            appendLine("YUV session output=${if (!state.isVideoActive) "registered beside preview at ${previewSize.width}x${previewSize.height}; not a repeating target" else "OFF in idle preview; recording target ${yuvWidth}x${yuvHeight} @ ${targetFps}fps"}")
            appendLine("JPEG output=OFF in preview")
            appendLine("physical OutputConfiguration ID=${if (physicalRouting) lens.physicalId else "not set"}")
            appendLine("--------------------------------------------------")
            appendLine("CAMERA MANAGER")
            appendLine("cameraIdList=$publicIds")
            appendLine("concurrentCameraIdSets=$concurrentCameraSets")
            appendLine("priorCameraXRelease=$lastCameraXReleaseSummary")
            appendLine("physicalIdErrors=${discoveryReport.physicalIdErrors}")
            appendLine("logicalMultiCamPhysicalIds=${discoveryReport.logicalMultiCamPhysicalIds}")
            appendLine("detectorNote=${discoveryReport.inaccessibleNote ?: "none"}")
            appendLine("--------------------------------------------------")
            appendLine("CAMERA CHARACTERISTICS / OUTPUT STREAM MAPS")
            cameraIdsToInspect.forEach { id -> appendLine(describeCamera(id)) }
            appendLine("--------------------------------------------------")
            appendLine("ALL DISCOVERED REAR CANDIDATES")
            appendLine(discovered)
            appendLine("--------------------------------------------------")
            appendLine("DIAGNOSIS NOTES")
            appendLine("- onConfigureFailed does not expose the HAL vendor error code or Throwable cause.")
            appendLine("- Compare logical and physical SurfaceTexture/YUV/JPEG output maps above.")
            appendLine("- A physical ID listed by a logical camera does not prove third-party physical OutputConfiguration is allowed.")
        }
    }

    /**
     * CameraX unbindAll() returns before CameraService necessarily releases its device.
     * Wait for the prior public Camera2 ID to become available before opening a probed
     * hidden camera, avoiding an overlapping CameraX/native Camera2 session handoff.
     */
    private suspend fun unbindCameraXAndAwaitRelease(provider: ProcessCameraProvider): String {
        val previousId = camera?.let { cam ->
            runCatching { Camera2CameraInfo.from(cam.cameraInfo).cameraId }.getOrNull()
        }
        if (previousId.isNullOrBlank()) {
            provider.unbindAll()
            return "No active CameraX Camera instance to await"
        }

        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val released = CompletableDeferred<Unit>()
        val callback = object : CameraManager.AvailabilityCallback() {
            override fun onCameraAvailable(cameraId: String) {
                if (cameraId == previousId) released.complete(Unit)
            }
        }
        manager.registerAvailabilityCallback(callback, Handler(Looper.getMainLooper()))
        return try {
            provider.unbindAll()
            val confirmed = withTimeoutOrNull(1500L) {
                released.await()
                true
            } ?: false
            if (confirmed) {
                "CameraX camera $previousId reported available after unbind"
            } else {
                "CameraX camera $previousId release was not confirmed within 1500ms"
            }
        } finally {
            manager.unregisterAvailabilityCallback(callback)
        }
    }

    /**
     * Fast-path main/ultra-wide selection used by both the regular selector and the active
     * recorder. Returns true only after a continuously running standby stream was selected.
     */
    fun isInstantLensSessionReady(): Boolean =
        !((latestCameraUiState?.isFrontCamera) ?: true) &&
            usingNativeCam2Session &&
            specialCapture.isInstantYuvInputReady()

    fun switchRearLensInstantly(
        index: Int,
        targetZoomRatio: Float,
        onComplete: ((Boolean) -> Unit)? = null,
        frameBasedPhotoHandoff: Boolean = true
    ): Boolean {
        val state = latestCameraUiState ?: return false
        if (instantPhotoLensSwitchPending || instantVideoLensSwitchPending ||
            !state.settings.instantLensSwitchEnabled || state.isFrontCamera ||
            !usingNativeCam2Session || !specialCapture.isInstantYuvInputReady()
        ) return false
        val target = resolveActiveRearLens(index) ?: return false
        if (activeNativeRearLens?.identityKey == target.identityKey) return false
        val previousLens = activeNativeRearLens ?: return false
        val targetIsUltraWide = target.lensType == LensType.ULTRA_WIDE
        if (!state.isVideoActive && latestInstantLensPreviewView?.isFrameReady(targetIsUltraWide) != true) return false

        val evStep = state.hardwareCaps.evStep.takeIf { it > 0f } ?: 0.33f
        val evIndex = (state.evValue / evStep).roundToInt()
            .coerceIn(state.hardwareCaps.evMinIndex, state.hardwareCaps.evMaxIndex)
        val torchOn = state.flashMode == FlashMode.ALWAYS_ON ||
            (state.isVideoActive && state.flashMode == FlashMode.ON)
        val mainEq = mainRearZoomEquivalent(state.isVideoActive)
        val targetEq = calibratedZoomEquivalent(target, state.isVideoActive)
        val previousEq = calibratedZoomEquivalent(previousLens, state.isVideoActive)
        val rawZoom = targetZoomRatio.coerceAtLeast(1.0f)
        val zoom = if (target.lensType == LensType.ULTRA_WIDE &&
            target.switchMethod != LensSwitchMethod.LOGICAL_ZOOM_RATIO
        ) {
            val hwMax = target.zoomRatioRange?.upper?.coerceAtLeast(1.0f) ?: 10.0f
            rawZoom.coerceIn(1.0f, ultraWideMaxLocalZoom(targetEq, hwMax, mainEquivalent = mainEq))
        } else {
            rawZoom
        }

        val prevVideoZoom = lastAppliedZoomRatio ?: state.zoomRatio
        val isVideoInstantHandoff = onComplete != null && state.isVideoActive && zoom >= 1.0f
        val videoHandoffCompletionDelivered = java.util.concurrent.atomic.AtomicBoolean(false)
        val videoHandoffCallback = onComplete
        fun completeVideoInstantHandoff(success: Boolean) {
            if (!videoHandoffCompletionDelivered.compareAndSet(false, true)) return
            scope.launch {
                instantVideoLensSwitchPending = false
                runCatching { videoHandoffCallback?.invoke(success) }
            }
        }
        var videoHandoffGateGeneration = 0L
        if (isVideoInstantHandoff) {
            instantVideoLensSwitchPending = true
            videoHandoffGateGeneration = specialCapture.armInstantVideoHandoffFrameGate(target, zoom) {
                completeVideoInstantHandoff(true)
            }
            if (videoHandoffGateGeneration == 0L) {
                instantVideoLensSwitchPending = false
                Log.w(lensTag, "Instant Video handoff has no timestamped target stream; use safe fallback")
                return false
            }
        }
        if (!specialCapture.switchActiveYuvInput(target)) {
            if (videoHandoffGateGeneration != 0L) {
                specialCapture.cancelInstantVideoHandoffFrameGate(videoHandoffGateGeneration, "target_input_unavailable")
            }
            instantVideoLensSwitchPending = false
            return false
        }

        fun restorePreviousLens() {
            specialCapture.switchActiveYuvInput(previousLens)
            activeNativeRearLens = previousLens
            latestYuvPreviewLens = previousLens
            setInstantNativePreviewSource(previousLens)
            boundLensKey = "rear_${previousLens.identityKey}"
            lastAppliedZoomRatio = prevVideoZoom
            lastAppliedZoomLensKey = boundLensKey
            if (state.isVideoActive) {
                val prevCfg = resolveVerifiedVideoConfig(previousLens, state.videoResolution)
                val prevFocalPx = OpticalCalibrationMath.computeFocalLengthPx(
                    previousLens,
                    prevCfg?.width ?: latestYuvPreviewConfig?.width ?: 1920,
                    prevCfg?.height ?: latestYuvPreviewConfig?.height ?: 1080
                )
                yuvVideoPipeline.switchToPrewarmedLens(
                    cameraId = previousLens.cameraId,
                    physicalId = previousLens.physicalId,
                    isFrontCamera = false,
                    focalLengthPx = prevFocalPx,
                    sensorOrientationDegrees = previousLens.sensorOrientation,
                    isTimestampSourceRealtime = previousLens.isTimestampSourceRealtime,
                    zoomRatio = prevVideoZoom,
                    fromEquivalentZoom = (targetEq * zoom).coerceAtLeast(0.5f),
                    toEquivalentZoom = (previousEq * prevVideoZoom).coerceAtLeast(0.5f),
                    fromTiming = specialCapture.timingRingForLens(target.identityKey),
                    toTiming = specialCapture.timingRingForLens(previousLens.identityKey),
                    lensOptics = AdaptiveLensOptics.fromFocalLength(
                        eqFocalLength35mm = previousLens.focalLength35mmEquiv,
                        isFrontCamera = false,
                        isUltraWideHint = previousLens.lensType == LensType.ULTRA_WIDE,
                        isTelephotoHint = previousLens.lensType == LensType.TELEPHOTO
                    )
                )
            }
        }

        fun commitTargetLens(skipWarmupIfPrewarmed: Boolean = true) {
            activeNativeRearLens = target
            latestYuvPreviewLens = target
            setInstantNativePreviewSource(
                target,
                awaitFreshFrame = !state.isVideoActive,
                frameBasedHandoff = frameBasedPhotoHandoff,
                skipWarmupIfPrewarmed = skipWarmupIfPrewarmed
            )
            activeLensRouteLabel = "Camera2-Instant (${target.physicalId ?: target.cameraId})"
            boundLensKey = "rear_${target.identityKey}"
            boundInstantVideoSwitchEnabled = state.settings.instantLensSwitchEnabled
            activePhysicalIdVerified = target.physicalId
            if (!state.isVideoActive) {
                skipNextPhotoNativeLiveControls = true
            } else {
                skipNextVideoNativeLiveControls = true
            }
            val previousZoomRatio = lastAppliedZoomRatio ?: state.zoomRatio
            lastLensSwitchError = null
            lastAppliedZoomRatio = zoom
            lastAppliedZoomLensKey = boundLensKey
            if (state.isVideoActive) {
                val cfg = resolveVerifiedVideoConfig(target, state.videoResolution)
                val targetFocalPx = OpticalCalibrationMath.computeFocalLengthPx(
                    target,
                    cfg?.width ?: latestYuvPreviewConfig?.width ?: 1920,
                    cfg?.height ?: latestYuvPreviewConfig?.height ?: 1080
                )
                val fromEq = previousEq * previousZoomRatio
                val toEq = targetEq * zoom
                yuvVideoPipeline.switchToPrewarmedLens(
                    cameraId = target.cameraId,
                    physicalId = target.physicalId,
                    isFrontCamera = false,
                    focalLengthPx = targetFocalPx,
                    sensorOrientationDegrees = target.sensorOrientation,
                    isTimestampSourceRealtime = target.isTimestampSourceRealtime,
                    zoomRatio = zoom,
                    fromEquivalentZoom = fromEq.coerceAtLeast(0.5f),
                    toEquivalentZoom = toEq.coerceAtLeast(0.5f),
                    fromTiming = specialCapture.timingRingForLens(previousLens.identityKey),
                    toTiming = specialCapture.timingRingForLens(target.identityKey),
                    lensOptics = AdaptiveLensOptics.fromFocalLength(
                        eqFocalLength35mm = target.focalLength35mmEquiv,
                        isFrontCamera = false,
                        isUltraWideHint = target.lensType == LensType.ULTRA_WIDE,
                        isTelephotoHint = target.lensType == LensType.TELEPHOTO
                    )
                )
            }
        }

        fun dispatchCachedOrQueriedCaps() {
            val cachedCaps = nativeHardwareCapsCache[target.identityKey]
            if (cachedCaps != null) {
                runCatching { onCapsCallback?.invoke(cachedCaps) }
            } else {
                scope.launch {
                    val caps = runCatching {
                        withContext(Dispatchers.Default) {
                            queryHardwareCapsNative(target).also {
                                nativeHardwareCapsCache[target.identityKey] = it
                            }
                        }
                    }.getOrNull()
                    if (caps != null) runCatching { onCapsCallback?.invoke(caps) }
                }
            }
        }

        // Video path: request and validate the destination crop before any target frame is
        // allowed into the GPU/EIS pipeline. The outgoing rendered preview remains visible until
        // a fresh, timestamp-matched frame proves that Camera2 has applied this exact local zoom.
        if (isVideoInstantHandoff) {
            val submittedGen = ++instantSwitchZoomGeneration
            val targetKey = "rear_${target.identityKey}"
            nativeZoomHandler.post {
                val effectiveZoom = if (instantSwitchZoomGeneration != submittedGen &&
                    lastAppliedZoomLensKey == targetKey
                ) {
                    lastAppliedZoomRatio ?: zoom
                } else zoom
                // Always submit one explicitly tagged repeating request for this handoff,
                // even when the standby sensor appears pre-synced. A fresh ImageReader timestamp
                // alone can still belong to an older in-flight request; the frame gate must wait
                // for a CaptureResult carrying this exact request generation before revealing it.
                val requestAccepted = runCatching {
                    specialCapture.applyNativeControls(
                        evIndex = evIndex,
                        torchOn = torchOn,
                        zoomRatio = effectiveZoom,
                        handoffRequestGeneration = videoHandoffGateGeneration
                    )
                }.getOrDefault(false)

                if (!requestAccepted || activeNativeRearLens?.identityKey != previousLens.identityKey) {
                    specialCapture.cancelInstantVideoHandoffFrameGate(
                        videoHandoffGateGeneration,
                        "target_request_rejected_or_superseded"
                    )
                    specialCapture.switchActiveYuvInput(previousLens)
                    runCatching {
                        specialCapture.applyNativeControls(
                            evIndex = evIndex,
                            torchOn = torchOn,
                            zoomRatio = prevVideoZoom
                        )
                    }
                    Log.w(lensTag, "Instant Video repeating request rejected; preserved ${previousLens.identityKey}")
                    completeVideoInstantHandoff(false)
                    return@post
                }

                commitTargetLens()
                if (!specialCapture.commitInstantVideoHandoffFrameGate(videoHandoffGateGeneration)) {
                    specialCapture.cancelInstantVideoHandoffFrameGate(
                        videoHandoffGateGeneration,
                        "commit_generation_mismatch"
                    )
                    restorePreviousLens()
                    completeVideoInstantHandoff(false)
                    return@post
                }
                dispatchCachedOrQueriedCaps()
                specialCapture.syncInactiveLensForHandoff(
                    targetGlobalZoom = mainEq,
                    mainEquivalent = mainEq
                )

                // A stalled/unverifiable destination must not leave preview or recording frozen.
                scope.launch {
                    delay(1_200L)
                    if (specialCapture.isInstantVideoHandoffFrameGatePending(videoHandoffGateGeneration) &&
                        !videoHandoffCompletionDelivered.get()
                    ) {
                        specialCapture.cancelInstantVideoHandoffFrameGate(
                            videoHandoffGateGeneration,
                            "fresh_zoom_matched_frame_timeout"
                        )
                        if (activeNativeRearLens?.identityKey == target.identityKey) {
                            restorePreviousLens()
                        }
                        completeVideoInstantHandoff(false)
                    }
                }
            }
            return true
        }

        // Keep the immediate route for sub-1x/logical zooms whose Camera2 zoom coordinate is
        // not the physical sensor's local crop coordinate.
        if (onComplete != null && state.isVideoActive) {
            commitTargetLens()
            val submittedGen = ++instantSwitchZoomGeneration
            val targetKey = "rear_${target.identityKey}"
            dispatchCachedOrQueriedCaps()
            runCatching { onComplete(true) }
            nativeZoomHandler.post {
                val effectiveZoom = if (instantSwitchZoomGeneration != submittedGen &&
                    lastAppliedZoomLensKey == targetKey
                ) lastAppliedZoomRatio ?: zoom else zoom
                val requestAccepted = if (
                    specialCapture.isLensZoomMatchedForHandoff(
                        lens = target,
                        expectedLocalZoom = effectiveZoom,
                        evIndex = evIndex,
                        torchOn = torchOn,
                        toleranceLog = 0.008f
                    )
                ) true else runCatching {
                    specialCapture.applyNativeControls(
                        evIndex = evIndex,
                        torchOn = torchOn,
                        zoomRatio = effectiveZoom
                    )
                }.getOrDefault(false)
                if (!requestAccepted && activeNativeRearLens?.identityKey == target.identityKey) {
                    restorePreviousLens()
                    Log.w(lensTag, "Legacy logical Video switch request rejected for ${target.identityKey}")
                } else if (activeNativeRearLens?.identityKey == target.identityKey) {
                    specialCapture.syncInactiveLensForHandoff(
                        targetGlobalZoom = mainEq,
                        mainEquivalent = mainEq
                    )
                }
            }
            return true
        }

        // Photo preview fast-path: if the standby sensor is ALREADY matched to the exact handoff
        // FOV/EV/torch from preSyncStandbyLensForTransition, commit synchronously on Frame 0 with
        // zero IO stall and zero mid-transition pause!
        if (onComplete != null &&
            specialCapture.isLensZoomMatchedForHandoff(
                lens = target,
                expectedLocalZoom = zoom,
                evIndex = evIndex,
                torchOn = torchOn,
                toleranceLog = 0.015f
            )
        ) {
            val renderedMatched = specialCapture.isLensRenderedZoomMatchedForHandoff(
                lens = target,
                expectedLocalZoom = zoom,
                toleranceLog = 0.025f
            )
            commitTargetLens(skipWarmupIfPrewarmed = renderedMatched)
            val submittedPhotoGen = ++instantSwitchZoomGeneration
            dispatchCachedOrQueriedCaps()
            runCatching { onComplete(true) }
            // Keep the now-inactive sensor pre-aimed at 1.0x equivalence for rapid reverse switching.
            nativeZoomHandler.post {
                if (activeNativeRearLens?.identityKey == target.identityKey &&
                    instantSwitchZoomGeneration == submittedPhotoGen
                ) {
                    specialCapture.syncInactiveLensForHandoff(
                        targetGlobalZoom = mainEq,
                        mainEquivalent = mainEq
                    )
                }
            }
            return true
        }

        // Photo preview cold-handoff fallback: dispatch Camera2 repeating-request updates off-main
        // so the UI thread never stalls and swap the visible TextureView only after acceptance.
        if (onComplete != null) {
            instantPhotoLensSwitchPending = true
            val submittedPhotoGen = ++instantSwitchZoomGeneration
            scope.launch {
                var requestAccepted = false
                try {
                    requestAccepted = withContext(Dispatchers.IO) {
                        val effectiveZoom = if (instantSwitchZoomGeneration != submittedPhotoGen &&
                            lastAppliedZoomLensKey == "rear_${target.identityKey}"
                        ) {
                            lastAppliedZoomRatio ?: zoom
                        } else zoom
                        runCatching {
                            specialCapture.applyNativeControls(
                                evIndex = evIndex,
                                torchOn = torchOn,
                                zoomRatio = effectiveZoom
                            )
                        }.getOrDefault(false)
                    }
                    if (!requestAccepted) {
                        restorePreviousLens()
                        runCatching { onComplete(false) }
                        return@launch
                    }

                    commitTargetLens(skipWarmupIfPrewarmed = false)
                    dispatchCachedOrQueriedCaps()
                    runCatching { onComplete(true) }
                } catch (error: Throwable) {
                    if (requestAccepted) {
                        commitTargetLens(skipWarmupIfPrewarmed = false)
                        runCatching { onComplete(true) }
                    } else {
                        restorePreviousLens()
                        Log.w(lensTag, "Instant lens handoff failed before request acceptance", error)
                        runCatching { onComplete(false) }
                    }
                } finally {
                    instantPhotoLensSwitchPending = false
                }
            }
            return true
        }

        if (!specialCapture.applyNativeControls(
                evIndex = evIndex,
                torchOn = torchOn,
                zoomRatio = zoom
            )
        ) {
            // Do not show a destination TextureView if its active Camera2 request was rejected.
            restorePreviousLens()
            onComplete?.invoke(false)
            return false
        }

        commitTargetLens()
        val caps = nativeHardwareCapsCache.getOrPut(target.identityKey) { queryHardwareCapsNative(target) }
        runCatching { onCapsCallback?.invoke(caps) }
        onComplete?.invoke(true)
        return true
    }

    /**
     * Registers a lightweight one-shot/active callback invoked right after a post-switch frame
     * has actually been swapped onto the visible `yuvPreviewView` EGL surface.
     */
    fun setOnNextPreviewFrameRendered(callback: (() -> Unit)?) {
        yuvVideoPipeline.onNextPreviewFrameRendered = callback
    }

    @Volatile private var overlappedCandidatePreWarming: Boolean = false
    @Volatile private var postCommitZoomAllowed: Boolean = false

    fun isUsingYuvGpuZoomBridge(): Boolean {
        val state = latestCameraUiState ?: return false
        return usingNativeCam2Session &&
            yuvVideoPipeline.isActive &&
            !state.isFrontCamera &&
            !isPositionLockActiveForVideo(state)
    }

    fun setRealtimeGpuTargetLocalZoom(localZoom: Float, lensIndex: Int? = null) {
        val lensKey = lensIndex?.let { resolveActiveRearLens(it) }?.let {
            PortraitMaskMath.videoLensKey(it.cameraId, it.physicalId, it.isFront)
        } ?: ""
        yuvVideoPipeline.setRealtimeTargetLocalZoom(localZoom, lensKey)
    }

    fun clearRealtimeGpuTargetLocalZoom() {
        yuvVideoPipeline.clearRealtimeTargetLocalZoom()
    }

    internal fun getBackground3APrewarmTelemetry(): Prewarm3ATelemetry =
        specialCapture.getPrewarm3ATelemetry()

    private fun resolve3APrewarmSecondaryLens(
        activeLens: DetectedLensInfo,
        state: CameraUiState
    ): DetectedLensInfo? {
        if (!state.isVideoActive ||
            state.isFrontCamera ||
            state.settings.instantLensSwitchEnabled ||
            isCapturingHiRes ||
            state.activeMoreSubMode == MoreSubMode.SLO_MO ||
            state.activeMoreSubMode == MoreSubMode.TIME_LAPSE
        ) return null
        val targetType = when (activeLens.lensType) {
            LensType.ULTRA_WIDE -> LensType.WIDE_MAIN
            LensType.WIDE_MAIN, LensType.TELEPHOTO -> LensType.ULTRA_WIDE
            else -> return null
        }
        return discoveryReport.rearLenses
            .filter { it.lensType == targetType && it.identityKey != activeLens.identityKey }
            .sortedByDescending { candidate ->
                when {
                    candidate.cameraId == activeLens.cameraId && candidate.physicalId != null -> 4
                    candidate.isStandalonePublic -> 3
                    candidate.physicalId != null -> 2
                    else -> 1
                }
            }
            .firstOrNull()
    }

    @Volatile private var deferredPrewarmJob: Job? = null

    private fun scheduleDeferredBackground3APrewarm(delayMs: Long = 650L) {
        deferredPrewarmJob?.cancel()
        deferredPrewarmJob = scope.launch(Dispatchers.IO) {
            delay(delayMs)
            var retries = 0
            while ((recordingLensSwitchPending || isUnifiedZoomAnimating) && retries < 4) {
                delay(200L)
                retries++
            }
            if (!recordingLensSwitchPending && !isUnifiedZoomAnimating) {
                syncBackground3APrewarm(latestCameraUiState)
            }
        }
    }

    /**
     * Keeps an ultra-low-resolution background AE/AWB metering stream running for the secondary
     * rear lens (preferring Ultra-Wide when Main is active, and Main when Ultra-Wide is active)
     * so exposure and white balance are pre-converged before switching without hurting 4K 30 FPS.
     * Automatically releases the background stream whenever it is no longer needed.
     */
    fun syncBackground3APrewarm(state: CameraUiState? = latestCameraUiState) {
        val activeLens = activeNativeRearLens ?: latestYuvPreviewLens
        if (state == null ||
            activeLens == null ||
            !usingNativeCam2Session ||
            !yuvVideoPipeline.isActive
        ) {
            deferredPrewarmJob?.cancel()
            specialCapture.stopBackground3APrewarm("not_eligible")
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val status = runCatching { powerManager?.currentThermalStatus ?: 0 }.getOrDefault(0)
            if (status >= PowerManager.THERMAL_STATUS_SEVERE) {
                specialCapture.stopBackground3APrewarm("thermal_severe_$status")
                return
            }
        }
        val secondary = resolve3APrewarmSecondaryLens(activeLens, state)
        if (secondary == null) {
            specialCapture.stopBackground3APrewarm("no_eligible_secondary")
            return
        }
        specialCapture.startBackground3APrewarm(
            activeLens = activeLens,
            targetLens = secondary
        )
    }

    fun canSwitchVideoPreviewOverlapped(): Boolean {
        val state = latestCameraUiState ?: return false
        return state.isVideoActive &&
            !state.isRecording &&
            !state.isFrontCamera &&
            !state.settings.instantLensSwitchEnabled &&
            usingNativeCam2Session &&
            specialCapture.isNativePhysicalSessionActive() &&
            yuvVideoPipeline.isActive &&
            !isCapturingHiRes &&
            state.activeMoreSubMode != MoreSubMode.SLO_MO &&
            state.activeMoreSubMode != MoreSubMode.TIME_LAPSE
    }

    /**
     * Reopens only the Camera2 sensor input while keeping the existing GPU encoder and MP4
     * muxer alive. This is the non-instant fallback for rear optical lens changes during
     * ordinary video recording when a pre-warmed standby sensor is not available.
     */
    fun switchRearLensWhileRecording(
        index: Int,
        initialZoomRatio: Float,
        readyToCommitGate: (() -> Boolean)? = null,
        targetZoomProvider: (() -> Float)? = null,
        useGpuZoomBridge: Boolean = false,
        onCandidateWarmed: (() -> Unit)? = null,
        onCommittedZoom: ((Float) -> Unit)? = null,
        onComplete: (Boolean) -> Unit
    ): Boolean {
        val state = latestCameraUiState ?: return false
        if (!state.isVideoActive || !state.isRecording || state.isFrontCamera ||
            !usingYuvVideoRecording || !yuvVideoPipeline.isActive ||
            isCapturingHiRes || recordingLensSwitchPending
        ) return false

        val currentLens = activeNativeRearLens
            ?: latestYuvPreviewLens
            ?: resolveActiveRearLens(state.selectedRearLensIndex)
            ?: return false
        val targetLens = resolveActiveRearLens(index) ?: return false
        if (targetLens.identityKey == currentLens.identityKey) return false

        val recordingResolution = activeYuvRecordingResolution ?: state.videoResolution
        val recordingFps = activeYuvRecordingFps.takeIf { it > 0 } ?: state.videoFrameRate.value
        val targetConfig = resolveVerifiedVideoConfig(targetLens, recordingResolution) ?: return false
        val currentConfig = resolveVerifiedVideoConfig(currentLens, recordingResolution)
            ?: latestYuvPreviewConfig
            ?: return false

        // The source YUV size may differ between sensors; the live encoder canvas and cadence
        // cannot. Reject an incompatible target before disconnecting the currently recording lens.
        val outputWidth = activeYuvRecordingOutputWidth.takeIf { it > 0 }
            ?: currentConfig.outputWidth
        val outputHeight = activeYuvRecordingOutputHeight.takeIf { it > 0 }
            ?: currentConfig.outputHeight
        if (!targetConfig.supportedFps.any { it.value == recordingFps } ||
            targetConfig.outputWidth != outputWidth ||
            targetConfig.outputHeight != outputHeight
        ) {
            Log.w(
                lensTag,
                "Recording lens handoff rejected: target=${targetLens.identityKey} " +
                    "resolution=${recordingResolution.label} output=${targetConfig.outputWidth}x${targetConfig.outputHeight} " +
                    "fps=${targetConfig.supportedFps.joinToString { it.value.toString() }} " +
                    "required=${outputWidth}x${outputHeight}@${recordingFps}"
            )
            return false
        }

        val posLockActive = isPositionLockActiveForVideo(state)
        val startZoom = if (posLockActive) 1.0f else {
            initialZoomRatio.takeIf { it.isFinite() && it > 0f }?.coerceAtLeast(1.0f) ?: 1.0f
        }
        val eisPlusActive = (state.settings.videoStabilization || posLockActive) && gyroTracker.isActive
        val halStabForLens: (DetectedLensInfo) -> Boolean = { l ->
            !posLockActive && state.settings.videoStabilization && !gyroTracker.isActive && l.supportsVideoStabilization
        }
        val evStep = state.hardwareCaps.evStep.takeIf { it > 0f } ?: 0.33f
        val initialEvIndex = (effectiveEvValue(state) / evStep).roundToInt()
            .coerceIn(state.hardwareCaps.evMinIndex, state.hardwareCaps.evMaxIndex)
        val initialTorchOn = state.flashMode == FlashMode.ALWAYS_ON ||
            (state.isVideoActive && state.flashMode == FlashMode.ON)
        val initialAwbLock = lastAppliedAwbLock
        val previousZoomRatio = (lastAppliedZoomRatio ?: state.zoomRatio).coerceAtLeast(1.0f)
        deferredPrewarmJob?.cancel()
        val generation = recordingLensSwitchGeneration + 1L
        recordingLensSwitchGeneration = generation
        recordingLensSwitchPending = true
        postCommitZoomAllowed = false
        overlappedCandidatePreWarming = readyToCommitGate != null
        // Pre-warm target resolution texture storage before handoff to avoid mid-switch 4K glTexImage2D stalls.
        yuvVideoPipeline.prewarmStandbyYuvDimensions(targetConfig.width, targetConfig.height)

        // Run Camera2 close/reconfigure/open strictly on Dispatchers.IO so the UI thread NEVER freezes!
        scope.launch(Dispatchers.IO) {
            var switched = false
            var rollbackSucceeded = false
            var committedZoomValue = startZoom
            val displayRotation = latestYuvPreviewDisplayRotation

            fun switchPipelineForLens(
                lens: DetectedLensInfo,
                config: SupportedVideoConfig,
                zoomRatio: Float,
                fromLens: DetectedLensInfo,
                fromZoom: Float,
                fromTiming: PerLensTimingRing? = null,
                toTiming: PerLensTimingRing? = null,
                scaleComp: Float = 1.0f,
                from3A: Prewarmed3AState? = null,
                to3A: Prewarmed3AState? = null
            ) {
                overlappedCandidatePreWarming = false
                postCommitZoomAllowed = true
                val halZoom = if (useGpuZoomBridge) startZoom else zoomRatio
                val bridgeTarget = if (useGpuZoomBridge) zoomRatio else 0f
                committedZoomValue = halZoom
                onCommittedZoom?.invoke(if (useGpuZoomBridge) zoomRatio else halZoom)
                val focalLengthPx = OpticalCalibrationMath.computeFocalLengthPx(
                    lens,
                    config.width,
                    config.height
                )
                val fromEq = (fromLens.videoZoomEquivalent.takeIf { it.isFinite() && it > 0.05f }
                    ?: fromLens.zoomEquivalent).coerceAtLeast(0.4f) * fromZoom.coerceAtLeast(1.0f)
                val toEq = (lens.videoZoomEquivalent.takeIf { it.isFinite() && it > 0.05f }
                    ?: lens.zoomEquivalent).coerceAtLeast(0.4f) * zoomRatio.coerceAtLeast(1.0f)
                yuvVideoPipeline.switchRecordingLensSmooth(
                    cameraId = lens.cameraId,
                    physicalId = lens.physicalId,
                    isFrontCamera = false,
                    focalLengthPx = focalLengthPx,
                    sensorOrientationDegrees = lens.sensorOrientation,
                    isTimestampSourceRealtime = lens.isTimestampSourceRealtime,
                    zoomRatio = halZoom,
                    fromEquivalentZoom = fromEq,
                    toEquivalentZoom = toEq,
                    lensOptics = AdaptiveLensOptics.fromFocalLength(
                        eqFocalLength35mm = lens.focalLength35mmEquiv,
                        isFrontCamera = false,
                        isUltraWideHint = lens.lensType == LensType.ULTRA_WIDE,
                        isTelephotoHint = lens.lensType == LensType.TELEPHOTO
                    ),
                    fromTiming = fromTiming,
                    toTiming = toTiming,
                    initialScaleCompensation = scaleComp,
                    gpuZoomBridgeTarget = bridgeTarget,
                    from3A = from3A,
                    to3A = to3A
                )
            }

            suspend fun tryReconfigureInPlace(
                lens: DetectedLensInfo,
                config: SupportedVideoConfig,
                zoomRatio: Float,
                fromLens: DetectedLensInfo,
                fromZoom: Float
            ): Boolean {
                val targetOpenId = if (lens.physicalId != null && lens.isStandalonePublic) {
                    lens.physicalId
                } else {
                    lens.cameraId
                }
                if (!usingNativeCam2Session || specialCapture.getActiveOpenCameraId() != targetOpenId) {
                    return false
                }
                val firstFrame = CompletableDeferred<Boolean>()
                val accepted = specialCapture.reconfigureActiveYuvRecordingLens(
                    lens = lens,
                    yuvWidth = config.width,
                    yuvHeight = config.height,
                    targetFps = recordingFps,
                    displayRotationDegrees = displayRotation,
                    pipeline = yuvVideoPipeline,
                    videoStabilizationEnabled = halStabForLens(lens),
                    eisPlusActive = eisPlusActive,
                    initialZoomRatio = zoomRatio,
                    initialEvIndex = initialEvIndex,
                    initialTorchOn = initialTorchOn,
                    initialAwbLock = initialAwbLock,
                    onSessionReadyBeforeFirstFrame = {
                        switchPipelineForLens(lens, config, zoomRatio, fromLens, fromZoom)
                    },
                    onActivePhysicalId = { physicalId ->
                        if (recordingLensSwitchGeneration == generation) {
                            activePhysicalIdVerified = physicalId
                        }
                    },
                    onFirstFrame = {
                        if (!firstFrame.isCompleted) firstFrame.complete(true)
                    },
                    onStarted = {
                        Log.i(
                            lensTag,
                            "In-place recording lens reconfigure started: ${lens.identityKey} " +
                                "YUV=${config.width}x${config.height} output=${outputWidth}x${outputHeight}"
                        )
                    },
                    onError = { error ->
                        Log.w(lensTag, "In-place recording lens reconfigure failed (${lens.identityKey}): $error")
                        if (!firstFrame.isCompleted) firstFrame.complete(false)
                    }
                )
                if (!accepted) return false
                return withTimeoutOrNull(3_000L) { firstFrame.await() } == true
            }

            suspend fun tryMakeBeforeBreak(
                lens: DetectedLensInfo,
                config: SupportedVideoConfig,
                zoomRatio: Float,
                fromLens: DetectedLensInfo,
                fromZoom: Float
            ): Boolean {
                if (!usingNativeCam2Session || !specialCapture.isNativePhysicalSessionActive()) {
                    return false
                }
                val firstFrame = CompletableDeferred<Boolean>()
                var errCode = 0
                specialCapture.switchNativeYuvDeviceMakeBeforeBreak(
                    lens = lens,
                    yuvWidth = config.width,
                    yuvHeight = config.height,
                    targetFps = recordingFps,
                    displayRotationDegrees = displayRotation,
                    pipeline = yuvVideoPipeline,
                    videoStabilizationEnabled = halStabForLens(lens),
                    eisPlusActive = eisPlusActive,
                    initialZoomRatio = zoomRatio,
                    initialEvIndex = initialEvIndex,
                    initialTorchOn = initialTorchOn,
                    initialAwbLock = initialAwbLock,
                    readyToCommitGate = readyToCommitGate,
                    targetZoomProvider = targetZoomProvider,
                    useGpuZoomBridge = useGpuZoomBridge,
                    onCandidateWarmed = onCandidateWarmed,
                    onCommitWith3AMetadata = { fromTiming, toTiming, committedZoom, scaleComp, from3A, to3A ->
                        switchPipelineForLens(
                            lens = lens,
                            config = config,
                            zoomRatio = committedZoom,
                            fromLens = fromLens,
                            fromZoom = fromZoom,
                            fromTiming = fromTiming,
                            toTiming = toTiming,
                            scaleComp = scaleComp,
                            from3A = from3A,
                            to3A = to3A
                        )
                    },
                    onSessionReadyBeforeFirstFrame = {
                        switchPipelineForLens(lens, config, zoomRatio, fromLens, fromZoom)
                    },
                    onActivePhysicalId = { physicalId ->
                        if (recordingLensSwitchGeneration == generation) {
                            activePhysicalIdVerified = physicalId
                        }
                    },
                    onFirstFrame = {
                        if (!firstFrame.isCompleted) firstFrame.complete(true)
                    },
                    onStarted = {
                        Log.i(
                            lensTag,
                            "Make-before-break recording lens started: ${lens.identityKey} " +
                                "YUV=${config.width}x${config.height} output=${outputWidth}x${outputHeight}"
                        )
                    },
                    onError = { error, code ->
                        errCode = code
                        Log.w(lensTag, "Make-before-break lens switch unavailable (${lens.identityKey}, err=$code): $error")
                        if (!firstFrame.isCompleted) firstFrame.complete(false)
                    }
                )
                val waitMs = if (readyToCommitGate != null) {
                    OverlappedLensSwitchCoordinator.OVERLAPPED_FIRST_FRAME_TIMEOUT_MS + 1_500L
                } else {
                    OverlappedLensSwitchCoordinator.OVERLAPPED_FIRST_FRAME_TIMEOUT_MS + 700L
                }
                val ok = withTimeoutOrNull(waitMs) {
                    firstFrame.await()
                } == true
                if (!ok) {
                    specialCapture.cancelPendingOverlappedSwitch("caller_timeout_or_failed")
                    if (errCode != 0) {
                        Log.i(lensTag, "Falling back to close-then-open for ${lens.identityKey} after errCode=$errCode")
                    }
                }
                return ok
            }

            suspend fun openRecordingInput(
                lens: DetectedLensInfo,
                config: SupportedVideoConfig,
                zoomRatio: Float,
                fromLens: DetectedLensInfo,
                fromZoom: Float,
                allowInPlace: Boolean = true,
                allowMakeBeforeBreak: Boolean = true
            ): Boolean {
                if (allowInPlace && tryReconfigureInPlace(lens, config, zoomRatio, fromLens, fromZoom)) {
                    return true
                }
                if (allowMakeBeforeBreak && tryMakeBeforeBreak(lens, config, zoomRatio, fromLens, fromZoom)) {
                    return true
                }
                // Wait for the previous CameraDevice to fully finish onClosed() on IO before opening
                // the next device — eliminates ERROR_CAMERA_IN_USE stalls on Qualcomm/MTK/Exynos/Oppo.
                specialCapture.stopNativeYuvVideoSessionAndAwaitClose(timeoutMs = 800L)

                repeat(2) { attempt ->
                    if (generation != recordingLensSwitchGeneration || !yuvVideoPipeline.isActive) {
                        return false
                    }
                    val firstFrame = CompletableDeferred<Boolean>()
                    specialCapture.startNativeYuvVideoSession(
                        lens = lens,
                        previewSurface = null,
                        yuvWidth = config.width,
                        yuvHeight = config.height,
                        targetFps = recordingFps,
                        displayRotationDegrees = displayRotation,
                        pipeline = yuvVideoPipeline,
                        includeYuvOutput = true,
                        includeStandbyYuvOutput = false,
                        includeJpegOutput = false,
                        includeYuvInRepeatingRequest = true,
                        useRecordTemplate = true,
                        videoStabilizationEnabled = halStabForLens(lens),
                        eisPlusActive = eisPlusActive,
                        initialZoomRatio = zoomRatio,
                        initialEvIndex = initialEvIndex,
                        initialTorchOn = initialTorchOn,
                        initialAwbLock = initialAwbLock,
                        onSessionReadyBeforeFirstFrame = {
                            switchPipelineForLens(lens, config, zoomRatio, fromLens, fromZoom)
                        },
                        onActivePhysicalId = { physicalId ->
                            if (recordingLensSwitchGeneration == generation) {
                                activePhysicalIdVerified = physicalId
                            }
                        },
                        onFirstFrame = {
                            if (!firstFrame.isCompleted) firstFrame.complete(true)
                        },
                        onStarted = {
                            Log.i(
                                lensTag,
                                "Recording lens session configured: ${lens.identityKey} " +
                                    "YUV=${config.width}x${config.height} output=${outputWidth}x${outputHeight}"
                            )
                        },
                        onError = { error ->
                            Log.e(lensTag, "Recording lens session failed for ${lens.identityKey}: $error")
                            if (!firstFrame.isCompleted) firstFrame.complete(false)
                        }
                    )
                    val ok = withTimeoutOrNull(4_500L) { firstFrame.await() } == true
                    if (ok) return true
                    val errCode = specialCapture.lastNativeOpenErrorCode
                    val transientRetryable = attempt == 0 && (
                        errCode == android.hardware.camera2.CameraDevice.StateCallback.ERROR_CAMERA_IN_USE ||
                            errCode == android.hardware.camera2.CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE ||
                            errCode == 0
                        )
                    if (transientRetryable) {
                        Log.w(lensTag, "Retrying recording lens open (${lens.identityKey}) after errCode=$errCode")
                        specialCapture.stopNativeYuvVideoSessionAndAwaitClose(timeoutMs = 800L)
                        kotlinx.coroutines.delay(120L)
                    } else {
                        return false
                    }
                }
                return false
            }

            fun commitRecordingLens(lens: DetectedLensInfo, config: SupportedVideoConfig, zoom: Float) {
                val sensorId = lens.physicalId ?: lens.cameraId
                val orientation = computeOrientationHint(sensorId, false, displayRotation)
                usingNativeCam2Session = true
                activeNativeRearLens = lens
                latestYuvPreviewLens = lens
                latestYuvPreviewConfig = config
                latestYuvPreviewFps = recordingFps
                latestYuvPreviewOrientationHint = orientation
                latestYuvPreviewDisplayRotation = displayRotation
                activeLensRouteLabel = "Camera2-Recording-Handoff ($sensorId)"
                activePhysicalIdVerified = lens.physicalId
                boundLensKey = "rear_${lens.identityKey}"
                boundInstantVideoSwitchEnabled = state.settings.instantLensSwitchEnabled
                lastLensSwitchError = null
                lastAppliedZoomRatio = zoom
                lastAppliedZoomLensKey = boundLensKey
                lastAppliedEvIdx = initialEvIndex
                // Initial EV/torch/AWB-lock/zoom were already embedded in the session's very first
                // repeating CaptureRequest. Suppress Compose's immediate echo so no redundant
                // second setRepeatingRequest stalls the HAL.
                skipNextVideoNativeLiveControls = true
                Log.i(
                    lensTag,
                    "Recording lens handoff committed: ${lens.identityKey}; " +
                        "encoder remains ${outputWidth}x${outputHeight}@${recordingFps}fps"
                )
            }

            try {
                if (generation != recordingLensSwitchGeneration ||
                    !yuvVideoPipeline.isActive
                ) return@launch

                // CameraX cannot be retargeted to a different physical camera while its
                // ImageAnalysis use case is feeding the encoder. Release it on Main first,
                // then open a native Camera2 YUV input; MediaCodec/MediaMuxer stay untouched.
                if (!usingNativeCam2Session || !specialCapture.isNativePhysicalSessionActive()) {
                    val provider = cameraProvider
                    if (provider != null) {
                        val releaseSummary = withContext(Dispatchers.Main) {
                            yuvImageAnalysis?.clearAnalyzer()
                            val summary = unbindCameraXAndAwaitRelease(provider)
                            camera = null
                            preview = null
                            imageCapture = null
                            yuvImageAnalysis = null
                            usingNativeCam2Session = false
                            activeNativeRearLens = null
                            summary
                        }
                        Log.i(lensTag, "CameraX release before recording lens handoff: $releaseSummary")
                    } else {
                        usingNativeCam2Session = false
                        activeNativeRearLens = null
                    }
                }

                if (generation != recordingLensSwitchGeneration ||
                    !yuvVideoPipeline.isActive
                ) return@launch

                switched = openRecordingInput(
                    lens = targetLens,
                    config = targetConfig,
                    zoomRatio = startZoom,
                    fromLens = currentLens,
                    fromZoom = previousZoomRatio
                )
                if (!switched) {
                    // A rejected destination must never leave the muxer attached to a dead
                    // sensor. Reopen the original source and continue the same recording.
                    specialCapture.stopNativeYuvVideoSessionAndAwaitClose(timeoutMs = 800L)
                    usingNativeCam2Session = false
                    activeNativeRearLens = null
                    rollbackSucceeded = openRecordingInput(
                        lens = currentLens,
                        config = currentConfig,
                        zoomRatio = previousZoomRatio,
                        fromLens = currentLens,
                        fromZoom = previousZoomRatio,
                        allowInPlace = false,
                        allowMakeBeforeBreak = false
                    )
                    if (rollbackSucceeded) {
                        commitRecordingLens(currentLens, currentConfig, previousZoomRatio)
                        lastLensSwitchError = "Target lens unavailable; restored ${currentLens.identityKey}"
                    } else {
                        lastLensSwitchError =
                            "Target ${targetLens.identityKey} and original ${currentLens.identityKey} could not be reopened"
                        usingNativeCam2Session = false
                        activeNativeRearLens = null
                    }
                } else {
                    commitRecordingLens(targetLens, targetConfig, committedZoomValue)
                    lastVideoPipelineStatus =
                        "Recording lens changed · ${targetLens.identityKey} · encoder ${outputWidth}x${outputHeight}@${recordingFps}fps"
                    // Use cached caps immediately so zero Binder IPC blocks onComplete(true).
                    val cachedCaps = nativeHardwareCapsCache[targetLens.identityKey]
                    if (cachedCaps != null) {
                        withContext(Dispatchers.Main) {
                            runCatching { onCapsCallback?.invoke(cachedCaps) }
                        }
                    } else {
                        scope.launch(Dispatchers.IO) {
                            val newCaps = queryHardwareCapsNative(targetLens)
                            nativeHardwareCapsCache[targetLens.identityKey] = newCaps
                            if (activeNativeRearLens?.identityKey == targetLens.identityKey) {
                                withContext(Dispatchers.Main) {
                                    runCatching { onCapsCallback?.invoke(newCaps) }
                                }
                            }
                        }
                    }
                }
            } catch (error: Throwable) {
                Log.e(lensTag, "Recording lens handoff crashed; restoring previous sensor", error)
                specialCapture.stopNativeYuvVideoSessionAndAwaitClose(timeoutMs = 800L)
                usingNativeCam2Session = false
                activeNativeRearLens = null
                rollbackSucceeded = runCatching {
                    openRecordingInput(
                        lens = currentLens,
                        config = currentConfig,
                        zoomRatio = previousZoomRatio,
                        fromLens = currentLens,
                        fromZoom = previousZoomRatio,
                        allowInPlace = false,
                        allowMakeBeforeBreak = false
                    )
                }.getOrDefault(false)
                if (rollbackSucceeded) {
                    commitRecordingLens(currentLens, currentConfig, previousZoomRatio)
                } else {
                    lastLensSwitchError = error.localizedMessage ?: "Recording lens handoff failed"
                }
            } finally {
                if (recordingLensSwitchGeneration == generation) {
                    overlappedCandidatePreWarming = false
                    postCommitZoomAllowed = false
                    recordingLensSwitchPending = false
                    withContext(Dispatchers.Main) {
                        runCatching { onComplete(switched) }
                    }
                    if (switched) {
                        scheduleDeferredBackground3APrewarm()
                    }
                }
            }
        }
        return true
    }

    /**
     * On-demand overlapped rear lens switch for NON-RECORDING Video preview (Ultra-wide, Main,
     * Telephoto) when Instant Switch is OFF.
     *
     * Never keeps a permanent background camera session: the target lens opens strictly on tap,
     * the outgoing lens keeps streaming live preview frames until the target delivers its first
     * valid frame, then handoff commits atomically and the previous lens closes immediately.
     */
    fun switchRearLensVideoPreviewOverlapped(
        index: Int,
        initialZoomRatio: Float,
        readyToCommitGate: (() -> Boolean)? = null,
        targetZoomProvider: (() -> Float)? = null,
        useGpuZoomBridge: Boolean = false,
        onCandidateWarmed: (() -> Unit)? = null,
        onCommittedZoom: ((Float) -> Unit)? = null,
        onComplete: (Boolean) -> Unit
    ): Boolean {
        val state = latestCameraUiState ?: return false
        if (!canSwitchVideoPreviewOverlapped()) return false

        val currentLens = activeNativeRearLens
            ?: latestYuvPreviewLens
            ?: resolveActiveRearLens(state.selectedRearLensIndex)
            ?: return false
        val targetLens = resolveActiveRearLens(index) ?: return false
        if (targetLens.identityKey == currentLens.identityKey) return false

        val effectiveVideoRes = if (state.activeMoreSubMode == MoreSubMode.PORTRAIT_VIDEO &&
            targetLens.supportedVideoConfigs.any { it.resolution == VideoResolution.RES_1080P && it.verifiedYuvStream }
        ) {
            VideoResolution.RES_1080P
        } else {
            state.videoResolution
        }
        val targetConfig = resolveVerifiedVideoConfig(targetLens, effectiveVideoRes) ?: return false
        if (!targetConfig.verifiedYuvStream) return false
        val previewFps = if (targetConfig.supportedFps.contains(state.videoFrameRate)) {
            state.videoFrameRate.value
        } else {
            targetConfig.supportedFps.firstOrNull()?.value ?: return false
        }

        val posLockActive = isPositionLockActiveForVideo(state)
        val startZoom = if (posLockActive) 1.0f else {
            initialZoomRatio.takeIf { it.isFinite() && it > 0f }?.coerceAtLeast(1.0f) ?: 1.0f
        }
        val eisPlusActive = (state.settings.videoStabilization || posLockActive) && gyroTracker.isActive
        val halStab = !posLockActive && state.settings.videoStabilization && !gyroTracker.isActive &&
            targetLens.supportsVideoStabilization
        val evStep = state.hardwareCaps.evStep.takeIf { it > 0f } ?: 0.33f
        val initialEvIndex = (effectiveEvValue(state) / evStep).roundToInt()
            .coerceIn(state.hardwareCaps.evMinIndex, state.hardwareCaps.evMaxIndex)
        val initialTorchOn = state.flashMode == FlashMode.ALWAYS_ON ||
            (state.isVideoActive && state.flashMode == FlashMode.ON)
        val initialAwbLock = lastAppliedAwbLock
        val previousZoomRatio = (lastAppliedZoomRatio ?: state.zoomRatio).coerceAtLeast(1.0f)
        val displayRotation = latestYuvPreviewDisplayRotation

        // Supersede any earlier uncommitted overlapped preview tap cleanly without stopping the live lens.
        deferredPrewarmJob?.cancel()
        specialCapture.cancelPendingOverlappedSwitch("superseded_by_preview_tap_${targetLens.identityKey}")
        val generation = recordingLensSwitchGeneration + 1L
        recordingLensSwitchGeneration = generation
        recordingLensSwitchPending = true
        postCommitZoomAllowed = false
        overlappedCandidatePreWarming = readyToCommitGate != null
        // Pre-warm target resolution texture storage before handoff to avoid mid-switch 4K glTexImage2D stalls.
        yuvVideoPipeline.prewarmStandbyYuvDimensions(targetConfig.width, targetConfig.height)

        scope.launch(Dispatchers.IO) {
            var switched = false
            var committedZoomValue = startZoom
            try {
                if (generation != recordingLensSwitchGeneration || !yuvVideoPipeline.isActive) {
                    return@launch
                }
                val fromEq = (currentLens.videoZoomEquivalent.takeIf { it.isFinite() && it > 0.05f }
                    ?: currentLens.zoomEquivalent).coerceAtLeast(0.4f) * previousZoomRatio.coerceAtLeast(1.0f)

                fun switchPipeline(
                    committedZoom: Float,
                    fromTiming: PerLensTimingRing? = null,
                    toTiming: PerLensTimingRing? = null,
                    scaleComp: Float = 1.0f,
                    from3A: Prewarmed3AState? = null,
                    to3A: Prewarmed3AState? = null
                ) {
                    overlappedCandidatePreWarming = false
                    postCommitZoomAllowed = true
                    val halZoom = if (useGpuZoomBridge) startZoom else committedZoom
                    val bridgeTarget = if (useGpuZoomBridge) committedZoom else 0f
                    committedZoomValue = halZoom
                    onCommittedZoom?.invoke(if (useGpuZoomBridge) committedZoom else halZoom)
                    val toEq = (targetLens.videoZoomEquivalent.takeIf { it.isFinite() && it > 0.05f }
                        ?: targetLens.zoomEquivalent).coerceAtLeast(0.4f) * committedZoom.coerceAtLeast(1.0f)
                    val focalLengthPx = OpticalCalibrationMath.computeFocalLengthPx(
                        targetLens,
                        targetConfig.width,
                        targetConfig.height
                    )
                    yuvVideoPipeline.switchRecordingLensSmooth(
                        cameraId = targetLens.cameraId,
                        physicalId = targetLens.physicalId,
                        isFrontCamera = false,
                        focalLengthPx = focalLengthPx,
                        sensorOrientationDegrees = targetLens.sensorOrientation,
                        isTimestampSourceRealtime = targetLens.isTimestampSourceRealtime,
                        zoomRatio = halZoom,
                        fromEquivalentZoom = fromEq,
                        toEquivalentZoom = toEq,
                        lensOptics = AdaptiveLensOptics.fromFocalLength(
                            eqFocalLength35mm = targetLens.focalLength35mmEquiv,
                            isFrontCamera = false,
                            isUltraWideHint = targetLens.lensType == LensType.ULTRA_WIDE,
                            isTelephotoHint = targetLens.lensType == LensType.TELEPHOTO
                        ),
                        fromTiming = fromTiming,
                        toTiming = toTiming,
                        initialScaleCompensation = scaleComp,
                        gpuZoomBridgeTarget = bridgeTarget,
                        from3A = from3A,
                        to3A = to3A
                    )
                }

                val targetOpenId = if (targetLens.physicalId != null && targetLens.isStandalonePublic) {
                    targetLens.physicalId
                } else {
                    targetLens.cameraId
                }
                val firstFrame = CompletableDeferred<Boolean>()
                if (specialCapture.getActiveOpenCameraId() == targetOpenId) {
                    val accepted = specialCapture.reconfigureActiveYuvRecordingLens(
                        lens = targetLens,
                        yuvWidth = targetConfig.width,
                        yuvHeight = targetConfig.height,
                        targetFps = previewFps,
                        displayRotationDegrees = displayRotation,
                        pipeline = yuvVideoPipeline,
                        videoStabilizationEnabled = halStab,
                        eisPlusActive = eisPlusActive,
                        initialZoomRatio = startZoom,
                        initialEvIndex = initialEvIndex,
                        initialTorchOn = initialTorchOn,
                        initialAwbLock = initialAwbLock,
                        onSessionReadyBeforeFirstFrame = { switchPipeline(startZoom) },
                        onActivePhysicalId = { physicalId ->
                            if (recordingLensSwitchGeneration == generation) {
                                activePhysicalIdVerified = physicalId
                            }
                        },
                        onFirstFrame = {
                            if (!firstFrame.isCompleted) firstFrame.complete(true)
                        },
                        onStarted = {
                            Log.i(lensTag, "Overlapped preview in-place reconfigure started: ${targetLens.identityKey}")
                        },
                        onError = { error ->
                            Log.w(lensTag, "Overlapped preview in-place reconfigure failed: $error")
                            if (!firstFrame.isCompleted) firstFrame.complete(false)
                        }
                    )
                    switched = accepted && withTimeoutOrNull(
                        OverlappedLensSwitchCoordinator.OVERLAPPED_FIRST_FRAME_TIMEOUT_MS + 700L
                    ) { firstFrame.await() } == true
                } else {
                    specialCapture.switchNativeYuvDeviceMakeBeforeBreak(
                        lens = targetLens,
                        yuvWidth = targetConfig.width,
                        yuvHeight = targetConfig.height,
                        targetFps = previewFps,
                        displayRotationDegrees = displayRotation,
                        pipeline = yuvVideoPipeline,
                        videoStabilizationEnabled = halStab,
                        eisPlusActive = eisPlusActive,
                        initialZoomRatio = startZoom,
                        initialEvIndex = initialEvIndex,
                        initialTorchOn = initialTorchOn,
                        initialAwbLock = initialAwbLock,
                        readyToCommitGate = readyToCommitGate,
                        targetZoomProvider = targetZoomProvider,
                        useGpuZoomBridge = useGpuZoomBridge,
                        onCandidateWarmed = onCandidateWarmed,
                        onCommitWith3AMetadata = { fromTiming, toTiming, committedZoom, scaleComp, from3A, to3A ->
                            switchPipeline(committedZoom, fromTiming, toTiming, scaleComp, from3A, to3A)
                        },
                        onSessionReadyBeforeFirstFrame = { switchPipeline(startZoom) },
                        onActivePhysicalId = { physicalId ->
                            if (recordingLensSwitchGeneration == generation) {
                                activePhysicalIdVerified = physicalId
                            }
                        },
                        onFirstFrame = {
                            if (!firstFrame.isCompleted) firstFrame.complete(true)
                        },
                        onStarted = {
                            Log.i(lensTag, "Overlapped preview lens warming up: ${targetLens.identityKey}")
                        },
                        onError = { error, code ->
                            Log.w(lensTag, "Overlapped preview lens unavailable (${targetLens.identityKey}, err=$code): $error")
                            if (!firstFrame.isCompleted) firstFrame.complete(false)
                        }
                    )
                    val waitMs = if (readyToCommitGate != null) {
                        OverlappedLensSwitchCoordinator.OVERLAPPED_FIRST_FRAME_TIMEOUT_MS + 1_500L
                    } else {
                        OverlappedLensSwitchCoordinator.OVERLAPPED_FIRST_FRAME_TIMEOUT_MS + 700L
                    }
                    switched = withTimeoutOrNull(waitMs) { firstFrame.await() } == true
                    if (!switched && recordingLensSwitchGeneration == generation) {
                        specialCapture.cancelPendingOverlappedSwitch("preview_timeout_or_failed")
                    }
                }

                if (switched && recordingLensSwitchGeneration == generation) {
                    val sensorId = targetLens.physicalId ?: targetLens.cameraId
                    val orientation = computeOrientationHint(sensorId, false, displayRotation)
                    usingNativeCam2Session = true
                    activeNativeRearLens = targetLens
                    latestYuvPreviewLens = targetLens
                    latestYuvPreviewConfig = targetConfig
                    latestYuvPreviewFps = previewFps
                    latestYuvPreviewOrientationHint = orientation
                    latestYuvPreviewDisplayRotation = displayRotation
                    activeLensRouteLabel = "Camera2-Overlapped-Preview ($sensorId)"
                    activePhysicalIdVerified = targetLens.physicalId
                    boundLensKey = "rear_${targetLens.identityKey}"
                    boundInstantVideoSwitchEnabled = state.settings.instantLensSwitchEnabled
                    lastLensSwitchError = null
                    lastAppliedZoomRatio = committedZoomValue
                    lastAppliedZoomLensKey = boundLensKey
                    lastAppliedEvIdx = initialEvIndex
                    skipNextVideoNativeLiveControls = true
                    val cachedCaps = nativeHardwareCapsCache[targetLens.identityKey]
                    if (cachedCaps != null) {
                        withContext(Dispatchers.Main) {
                            runCatching { onCapsCallback?.invoke(cachedCaps) }
                        }
                    } else {
                        scope.launch(Dispatchers.IO) {
                            val newCaps = queryHardwareCapsNative(targetLens)
                            nativeHardwareCapsCache[targetLens.identityKey] = newCaps
                            if (activeNativeRearLens?.identityKey == targetLens.identityKey) {
                                withContext(Dispatchers.Main) {
                                    runCatching { onCapsCallback?.invoke(newCaps) }
                                }
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.w(lensTag, "Overlapped preview switch threw for ${targetLens.identityKey}: ${t.message}")
                switched = false
            } finally {
                if (recordingLensSwitchGeneration == generation) {
                    overlappedCandidatePreWarming = false
                    postCommitZoomAllowed = false
                    recordingLensSwitchPending = false
                    withContext(Dispatchers.Main) {
                        runCatching { onComplete(switched) }
                    }
                    if (switched) {
                        scheduleDeferredBackground3APrewarm()
                    }
                }
            }
        }
        return true
    }

    @OptIn(ExperimentalCamera2Interop::class)
    suspend fun bindCamera(
        lifecycleOwner: LifecycleOwner,
        previewView: PreviewView,
        state: CameraUiState,
        onCapsDiscovered: (CameraHardwareCaps) -> Unit,
        onError: (String) -> Unit,
        glLutPreviewView: GlLutPreviewView? = null,
        yuvPreviewView: YuvPreviewView? = null,
        onFacesDetected: ((List<NormalizedFaceRect>) -> Unit)? = null,
        onLensSwitchFallback: ((Int, String, String) -> Unit)? = null,
        onCameraReady: (() -> Unit)? = null
    ) {
        latestLifecycleOwner = lifecycleOwner
        latestPreviewView = previewView
        latestGlLutPreviewView = glLutPreviewView
        latestYuvPreviewView = yuvPreviewView
        latestCameraUiState = state
        onCapsCallback = onCapsDiscovered
        onFacesDetectedCallback = onFacesDetected
        val myBindGen = ++bindRequestGeneration

        if (usingYuvVideoRecording ||
            nativeVideoRecorder.isRecording ||
            (yuvVideoPipeline.isBusy && !yuvVideoPipeline.isPreviewing) ||
            isCapturingHiRes
        ) return

        val bindStartMs = SystemClock.elapsedRealtime()
        ensureThermalListenerRegistered()
        // Run background Camera2 lens discovery and CameraX provider init in parallel.
        val discoveryTask = if (!isLensDiscoveryReady) scope.launch(Dispatchers.Default) { ensureLensDiscovery() } else null
        val provider = cameraProvider ?: getCameraProvider(context).also { cameraProvider = it }
        if (discoveryTask != null) {
            ensureLensDiscovery()
        }
        if (myBindGen != bindRequestGeneration) return
        StartupProfiler.markMilestone("bindCamera prerequisites ready", durationMs = SystemClock.elapsedRealtime() - bindStartMs)
        val activeRearLens = resolveActiveRearLens(state.selectedRearLensIndex)
        val activeLens = if (state.isFrontCamera) discoveryReport.frontLens else activeRearLens
        val targetLensKey = if (state.isFrontCamera) {
            "front_${discoveryReport.frontLens?.identityKey ?: "1"}"
        } else {
            "rear_${activeRearLens?.identityKey ?: "0"}"
        }
        if (boundLensKey != targetLensKey) {
            lastAppliedZoomRatio = null
        }

        val isVideo = state.isVideoActive
        val nativeSurfaceMode = state.activeMoreSubMode.takeIf { state.isNativeSurfaceVideoActive }
        val yuvProcessingKey = buildYuvPreviewProcessingKey(state)
        val ratio = state.effectiveAspectRatio
        val videoRes = state.videoResolution
        val videoFps = state.videoFrameRate
        val isHiRes = state.activeMoreSubMode == MoreSubMode.HI_RES
        val useGlLut = state.useGlLutPreview && glLutPreviewView != null
        val isPortraitActive = state.isPortraitActive

        if (!isPortraitActive || boundLensKey != targetLensKey) {
            glLutPreviewView?.clearPortraitMask()
            val temporalKey = if (state.activeMoreSubMode == MoreSubMode.PORTRAIT_VIDEO && activeLens != null) {
                PortraitMaskMath.videoLensKey(activeLens.cameraId, activeLens.physicalId, state.isFrontCamera)
            } else {
                targetLensKey
            }
            portraitAiEngine.resetTemporalState(temporalKey)
            if (state.activeMoreSubMode != MoreSubMode.PORTRAIT_VIDEO) {
                depthAnythingV2Engine.resetTemporalState(temporalKey)
            }
        }
        if (isPortraitActive && state.portraitBlurLevel > 0.05f) {
            if (state.activeMoreSubMode == MoreSubMode.PORTRAIT_VIDEO) {
                portraitAiEngine.warmUpAsync()
            } else if (state.isFrontCamera) {
                portraitAiEngine.warmUpAsync()
            } else {
                depthAnythingV2Engine.warmUpAsync()
            }
        }

        val alreadyBound = (camera != null || usingNativeCam2Session || nativeVideoRecorder.isActive) &&
            boundLensKey == targetLensKey &&
            boundIsVideo == isVideo &&
            boundNativeSurfaceMode == nativeSurfaceMode &&
            boundAspectRatio == ratio &&
            boundVideoRes == videoRes &&
            boundVideoFps == videoFps &&
            boundVideoStabilization == state.settings.videoStabilization &&
            boundHiRes == isHiRes &&
            boundUseGlLut == useGlLut &&
            boundPortraitActive == isPortraitActive &&
            boundYuvPreviewProcessingKey == yuvProcessingKey &&
            boundMirrorSelfie == state.settings.mirrorSelfie &&
            boundInstantVideoSwitchEnabled == state.settings.instantLensSwitchEnabled
        if (alreadyBound) {
            if (nativeSurfaceMode == MoreSubMode.TIME_LAPSE &&
                boundTimeLapseIntervalSec != state.timeLapseIntervalSec
            ) {
                nativeVideoRecorder.updateTimeLapseInterval(state.timeLapseIntervalSec)
                boundTimeLapseIntervalSec = state.timeLapseIntervalSec
                val tlFps = state.videoFrameRate.value.coerceIn(24, 60)
                val speed = TimeLapseScheduleMath.computeSpeedupFactor(state.timeLapseIntervalSec, tlFps)
                val intervalStr = TimeLapseScheduleMath.formatIntervalShort(state.timeLapseIntervalSec)
                activeLensRouteLabel = "Camera2-Surface-TimeLapse ($intervalStr->${tlFps}fps)"
                lastVideoPipelineStatus = "Time-Lapse ${state.videoResolution.label} · $intervalStr interval (${speed.toInt()}×)"
                requestedVsActualVideoSummary = lastVideoPipelineStatus
            }
            if (nativeVideoRecorder.isActive && yuvPreviewView != null) {
                nativeVideoRecorder.reapplyPreviewTransform(yuvPreviewView)
            }
            applyLiveControls(state)
            updateGlLutPreview(glLutPreviewView, state)
            onCameraReady?.invoke()
            return
        }

        // Oppo-style handoff: when both YUV readers are already receiving frames, switch the
        // active source/device/session pointers before any teardown or CameraX rebind can run.
        if (state.settings.instantLensSwitchEnabled &&
            state.activeMoreSubMode != MoreSubMode.PORTRAIT_VIDEO &&
            !state.isFrontCamera &&
            usingNativeCam2Session &&
            activeNativeRearLens?.identityKey != activeRearLens?.identityKey &&
            activeRearLens != null &&
            (state.isVideoActive || latestInstantLensPreviewView?.isFrameReady(activeRearLens.lensType == LensType.ULTRA_WIDE) == true) &&
            specialCapture.isInstantYuvInputReady() &&
            specialCapture.switchActiveYuvInput(activeRearLens)
        ) {
            val previousInstantLens = activeNativeRearLens
            activeNativeRearLens = activeRearLens
            latestYuvPreviewLens = activeRearLens
            setInstantNativePreviewSource(activeRearLens, awaitFreshFrame = !state.isVideoActive)
            activeLensRouteLabel = "Camera2-Instant (${activeRearLens.physicalId ?: activeRearLens.cameraId})"
            boundLensKey = targetLensKey
            boundInstantVideoSwitchEnabled = state.settings.instantLensSwitchEnabled
            lastLensSwitchError = null
            val liveState = latestCameraUiState ?: state
            val switchedCfg = resolveVerifiedVideoConfig(activeRearLens, liveState.videoResolution)
            val switchedFocalPx = OpticalCalibrationMath.computeFocalLengthPx(
                activeRearLens,
                switchedCfg?.width ?: latestYuvPreviewConfig?.width ?: 1920,
                switchedCfg?.height ?: latestYuvPreviewConfig?.height ?: 1080
            )
            // Zero-delay handoff: swap to the pre-warmed per-lens EIS+ context without resetting!
            val mainEq = mainRearZoomEquivalent(liveState.isVideoActive)
            val prevEq = calibratedZoomEquivalent(previousInstantLens, liveState.isVideoActive)
            val targetEq = calibratedZoomEquivalent(activeRearLens, liveState.isVideoActive)
            val clampedZoom = if (activeRearLens.lensType == LensType.ULTRA_WIDE &&
                activeRearLens.switchMethod != LensSwitchMethod.LOGICAL_ZOOM_RATIO
            ) {
                val hwMax = activeRearLens.zoomRatioRange?.upper?.coerceAtLeast(1.0f) ?: 10.0f
                liveState.zoomRatio.coerceIn(1.0f, ultraWideMaxLocalZoom(targetEq, hwMax, mainEquivalent = mainEq))
            } else {
                liveState.zoomRatio.coerceAtLeast(1.0f)
            }
            val fromEq = prevEq * (lastAppliedZoomRatio ?: 1.0f)
            val toEq = targetEq * clampedZoom
            yuvVideoPipeline.switchToPrewarmedLens(
                cameraId = activeRearLens.cameraId,
                physicalId = activeRearLens.physicalId,
                isFrontCamera = false,
                focalLengthPx = switchedFocalPx,
                sensorOrientationDegrees = activeRearLens.sensorOrientation,
                isTimestampSourceRealtime = activeRearLens.isTimestampSourceRealtime,
                zoomRatio = clampedZoom,
                fromEquivalentZoom = fromEq.coerceAtLeast(0.5f),
                toEquivalentZoom = toEq.coerceAtLeast(0.5f),
                fromTiming = specialCapture.timingRingForLens(previousInstantLens?.identityKey),
                toTiming = specialCapture.timingRingForLens(activeRearLens.identityKey),
                lensOptics = AdaptiveLensOptics.fromFocalLength(
                    eqFocalLength35mm = activeRearLens.focalLength35mmEquiv,
                    isFrontCamera = false,
                    isUltraWideHint = activeRearLens.lensType == LensType.ULTRA_WIDE,
                    isTelephotoHint = activeRearLens.lensType == LensType.TELEPHOTO
                )
            )
            applyLiveControls(liveState)
            val cachedCaps = nativeHardwareCapsCache.getOrPut(activeRearLens.identityKey) {
                queryHardwareCapsNative(activeRearLens)
            }
            onCapsDiscovered(cachedCaps)
            updateGlLutPreview(glLutPreviewView, liveState)
            onCameraReady?.invoke()
            return
        }

        // Leave previous native Surface Slow-Mo / Time-Lapse session cleanly before switching modes.
        if (nativeVideoRecorder.isActive && nativeSurfaceMode == null) {
            nativeVideoRecorder.release()
            yuvPreviewView?.let {
                it.clearNativeBufferSize()
                NativeCamera2VideoRecorder.applyPreviewTransform(it, null, 0, Surface.ROTATION_0, false)
                it.scaleX = 1f
            }
            boundNativeSurfaceMode = null
            boundTimeLapseIntervalSec = null
        }

        // Leave the previous processed preview cleanly before switching lens/mode/quality.
        if (yuvVideoPipeline.isPreviewing) {
            yuvVideoPipeline.clearRealtimeTargetLocalZoom()
            specialCapture.stopBackground3APrewarm("preview_rebind")
            yuvVideoPipeline.stopPreview {
                scope.launch {
                    if (specialCapture.isNativePhysicalSessionActive()) {
                        specialCapture.stopNativeYuvVideoSession()
                    }
                    usingNativeCam2Session = false
                    activeNativeRearLens = null
                    releaseYuvPreviewSurface()
                    bindCamera(
                        lifecycleOwner, previewView, state, onCapsDiscovered, onError,
                        glLutPreviewView, yuvPreviewView, onFacesDetected, onLensSwitchFallback, onCameraReady
                    )
                }
            }
            return
        }

        // Strict architecture split: Slow Motion & Time-Lapse ALWAYS use native Camera2 Surface -> MediaRecorder.
        // Zero YUV ImageReader, zero OpenGL frame processing, zero YUV-to-RGB conversion!
        if (nativeSurfaceMode != null) {
            _instantPhotoPreviewActive.value = false
            _instantNativePreviewVisible.value = false
            if (yuvPreviewView == null) {
                onError("Native video preview surface is unavailable")
                return
            }
            bindNativeSurfaceVideoPreview(
                provider = provider,
                previewView = yuvPreviewView,
                state = state,
                activeLens = activeLens,
                targetLensKey = targetLensKey,
                nativeMode = nativeSurfaceMode,
                onCapsDiscovered = onCapsDiscovered,
                onError = onError,
                onCameraReady = onCameraReady
            )
            return
        }

        if (isVideo) {
            _instantPhotoPreviewActive.value = false
            _instantNativePreviewVisible.value = false
            if (yuvPreviewView == null) {
                onError("Processed YUV preview view is unavailable")
                return
            }
            bindYuvVideoPreview(
                provider = provider,
                previewView = yuvPreviewView,
                state = state,
                activeLens = activeLens,
                targetLensKey = targetLensKey,
                useGlLut = useGlLut,
                isPortraitActive = isPortraitActive,
                onCapsDiscovered = onCapsDiscovered,
                onError = onError,
                onCameraReady = onCameraReady
            )
            return
        }

        // Standard Rear Photo uses persistent dual native previews when Instant Switch is ON,
        // falling back cleanly to CameraX once if the OEM HAL rejects concurrent dual previews.
        val instantPhotoPairKey = activeRearLens?.let { "${it.identityKey}_${state.effectiveAspectRatio}" }
        val useInstantPhotoPreview = state.settings.instantLensSwitchEnabled &&
            state.primaryMode == PrimaryMode.PHOTO &&
            !state.isFrontCamera &&
            !useGlLut &&
            !isPortraitActive &&
            !isHiRes &&
            instantPhotoPairKey != null &&
            instantPhotoPairKey !in instantPhotoUnavailableKeys
        if (useInstantPhotoPreview && activeRearLens != null && yuvPreviewView != null) {
            val photoState = state.copy(
                videoResolution = VideoResolution.RES_1080P,
                videoFrameRate = VideoFrameRate.FPS_30
            )
            val primaryConfig = resolveInstantPhotoYuvConfig(activeRearLens)
            val standbyPair = primaryConfig?.let {
                resolveInstantStandbyPair(activeRearLens, photoState, it)
            }
            if (primaryConfig != null && standbyPair != null &&
                activeRearLens.maxJpegSize != null &&
                standbyPair.first.maxJpegSize != null
            ) {
                bindInstantPhotoYuvPreview(
                    provider = provider,
                    previewView = yuvPreviewView,
                    state = state,
                    lens = activeRearLens,
                    targetLensKey = targetLensKey,
                    primaryConfig = primaryConfig,
                    standbyPair = standbyPair,
                    onCapsDiscovered = onCapsDiscovered,
                    onError = onError,
                    onCameraReady = onCameraReady
                )
                return
            }
        }
        _instantPhotoPreviewActive.value = false
        _instantNativePreviewVisible.value = false

        val myGen = ++lensSwitchGen

        // UHD uses a verified Camera2 YUV source stream. The source may be a genuine
        // ~8 MP 4:3 sensor stream; the GPU encoder crops/scales it to the separate 4K output canvas.
        // Avoid CameraX multi-use-case negotiation for rear UHD recording.
        val needsNative4kVideoSession = isVideo && videoRes == VideoResolution.RES_4K
        val needNativePhysicalSession = !state.isFrontCamera && activeRearLens != null &&
            (requiresNativeCamera2LensSession(activeRearLens) || needsNative4kVideoSession)

        if (needNativePhysicalSession && activeRearLens != null) {
            // Resolve sizes first, then stop a previous native owner and retain the currently
            // attached PreviewView TextureView surface BEFORE CameraX unbinds its preview.
            // Looking up PreviewView.getChildAt(0) after unbindAll can return no TextureView or
            // a surface that is already being torn down, which produced an empty repeating request.
            val matchedCfg = resolveVerifiedVideoConfig(activeRearLens, videoRes)
            val streamW = matchedCfg?.width ?: 1280
            val streamH = matchedCfg?.height ?: 720
            val previewSize = resolveNativePreviewSize(activeRearLens, ratio.ratio)
            val targetFps = if (matchedCfg?.supportedFps?.contains(videoFps) == true) {
                videoFps.value
            } else {
                matchedCfg?.supportedFps?.firstOrNull()?.value ?: 30
            }
            val displayRotDeg = rotationEnumToDegrees(previewView.display?.rotation ?: Surface.ROTATION_0)

            specialCapture.stopNativeYuvVideoSession()
            releaseTempNativeSurface()
            val retainedTexturePreviewSurface = if (!useGlLut || glLutPreviewView == null) {
                createNativePreviewSurface(previewView, previewSize.width, previewSize.height)
            } else null
            Log.i(
                lensTag,
                "Native preview surface retained before CameraX release: " +
                    "available=${retainedTexturePreviewSurface?.isValid == true}"
            )

            val cameraReleaseSummary = unbindCameraXAndAwaitRelease(provider)
            lastCameraXReleaseSummary = cameraReleaseSummary
            Log.i(lensTag, "Native hidden-lens handoff: $cameraReleaseSummary")
            camera = null
            preview = null
            imageCapture = null
            yuvImageAnalysis = null

            val launchNative: (Surface?) -> Unit = { previewSurface ->
                if (myGen != lensSwitchGen) {
                    // Stale switch cancelled by newer lens selection
                } else {
                    activePhysicalIdVerified = null
                    // Publish the selected route only after Camera2 has a valid repeating request.
                    // This prevents UI state from claiming a successful switch before preview starts.
                    val enableNativePortraitDepth = !isVideo && isPortraitActive && useGlLut && glLutPreviewView != null
                    specialCapture.startNativeYuvVideoSession(
                        lens = activeRearLens,
                        previewSurface = previewSurface,
                        // Match Camera Pro's Photo session: register a supported YUV output
                        // next to preview, and enable repeating YUV when Back Camera Portrait Depth is active.
                        yuvWidth = if (!isVideo) previewSize.width else streamW,
                        yuvHeight = if (!isVideo) previewSize.height else streamH,
                        targetFps = targetFps,
                        displayRotationDegrees = displayRotDeg,
                        pipeline = null,
                        videoStabilizationEnabled = isVideo &&
                            state.settings.videoStabilization &&
                            !gyroTracker.isActive &&
                            activeRearLens.supportsVideoStabilization,
                        eisPlusActive = isVideo &&
                            state.settings.videoStabilization &&
                            gyroTracker.isActive,
                        initialZoomRatio = (latestCameraUiState ?: state).zoomRatio,
                        includeYuvOutput = !isVideo,
                        includeJpegOutput = false,
                        includeYuvInRepeatingRequest = enableNativePortraitDepth,
                        useRecordTemplate = isVideo,
                        onYuvImage = if (enableNativePortraitDepth) { img, rotDeg ->
                            val liveState = latestCameraUiState ?: state
                            val activeBlur = liveState.portraitBlurLevel
                            if (activeBlur <= 0.05f || liveState.isFrontCamera || boundLensKey != targetLensKey) {
                                img.close()
                            } else {
                                depthAnythingV2Engine.submitYuvImage(
                                    image = img,
                                    rotationDegrees = rotDeg,
                                    mirrorHorizontal = false,
                                    lensKey = targetLensKey
                                ) { depthFrame ->
                                    if (boundLensKey == targetLensKey && depthFrame.lensKey == targetLensKey) {
                                        glLutPreviewView?.updatePortraitMask(depthFrame)
                                    }
                                }
                            }
                        } else null,
                        onActivePhysicalId = { physId ->
                            if (myGen == lensSwitchGen && physId != activePhysicalIdVerified) {
                                activePhysicalIdVerified = physId
                                scope.launch {
                                    onCapsCallback?.invoke(queryHardwareCapsNative(activeRearLens))
                                }
                            }
                        },
                        onStarted = {
                            scope.launch {
                                if (myGen != lensSwitchGen) return@launch
                                usingNativeCam2Session = true
                                activeNativeRearLens = activeRearLens
                                activeLensRouteLabel = if (activeRearLens.physicalId != null) {
                                    "Camera2-Physical (${activeRearLens.physicalId})"
                                } else {
                                    "Camera2-Probed-ID (${activeRearLens.cameraId})"
                                }
                                lastLensSwitchError = null
                                boundLensKey = targetLensKey
                                boundIsVideo = isVideo
                                boundAspectRatio = ratio
                                boundVideoRes = videoRes
                                boundVideoFps = videoFps
                                boundVideoStabilization = state.settings.videoStabilization
                                boundHiRes = isHiRes
                                boundUseGlLut = useGlLut
                                boundPortraitActive = isPortraitActive
                                boundNativeSurfaceMode = null
                                boundTimeLapseIntervalSec = null
                                boundYuvPreviewProcessingKey = yuvProcessingKey
                                boundMirrorSelfie = state.settings.mirrorSelfie
                                boundInstantVideoSwitchEnabled = state.settings.instantLensSwitchEnabled
                                onCapsDiscovered(queryHardwareCapsNative(activeRearLens))
                                val liveState = latestCameraUiState ?: state
                                applyLiveControls(liveState)
                                updateGlLutPreview(glLutPreviewView, liveState)
                                onCameraReady?.invoke()
                            }
                        },
                        onError = { err ->
                            scope.launch {
                                if (myGen != lensSwitchGen) return@launch
                                Log.e(lensTag, "Native physical lens switch failed ($targetLensKey): $err")
                                usingNativeCam2Session = false
                                activeNativeRearLens = null
                                activeLensRouteLabel = "CameraX (fallback)"
                                activePhysicalIdVerified = null
                                boundLensKey = ""
                                lastLensSwitchError = err
                                releaseTempNativeSurface()
                                val fallbackIdx = resolveMainRearIndex()
                                val failureReason = "Ultra-wide (${activeRearLens.physicalId ?: activeRearLens.cameraId}) unavailable: $err"
                                val diagnosticReport = buildLensSwitchDiagnosticReport(
                                    lens = activeRearLens,
                                    state = state,
                                    reason = failureReason,
                                    previewSize = previewSize,
                                    yuvWidth = streamW,
                                    yuvHeight = streamH,
                                    targetFps = targetFps,
                                    useGlPreview = useGlLut
                                )
                                Log.e(lensTag, diagnosticReport)
                                onLensSwitchFallback?.invoke(fallbackIdx, failureReason, diagnosticReport)
                                    ?: onError(failureReason)
                            }
                        }
                    )
                }
            }

            if (useGlLut && glLutPreviewView != null) {
                glLutPreviewView.provideNativeCameraSurface(previewSize.width, previewSize.height) { surf ->
                    launchNative(surf)
                }
            } else {
                Log.i(
                    lensTag,
                    "Physical lens preview PRIVATE=${previewSize.width}x${previewSize.height}; " +
                        "YUV=${streamW}x${streamH} deferred until recording"
                )
                launchNative(retainedTexturePreviewSurface)
            }
            return
        }

        // Standard CameraX path: cleanly stop any active native Camera2 physical session first
        if (usingNativeCam2Session || specialCapture.isNativePhysicalSessionActive()) {
            specialCapture.stopNativeYuvVideoSession()
            releaseTempNativeSurface()
            usingNativeCam2Session = false
            activeNativeRearLens = null
        }

        val selector = buildCameraSelector(state.isFrontCamera, activeRearLens)
        val aspectInt = when (ratio) {
            AspectRatioOption.RATIO_16_9, AspectRatioOption.FULL -> AspectRatio.RATIO_16_9
            else -> AspectRatio.RATIO_4_3
        }
        val previewResSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(
                AspectRatioStrategy(aspectInt, AspectRatioStrategy.FALLBACK_RULE_AUTO)
            )
            .build()

        val displayRotEnum = previewView.display?.rotation ?: Surface.ROTATION_0
        val previewBuilder = Preview.Builder()
            .setResolutionSelector(previewResSelector)
            .setTargetRotation(displayRotEnum)
            .setMirrorMode(
                // Keep the front-camera live viewfinder in the same mirror orientation
                // as the saved selfie photos and videos in both Photo and Video modes.
                if (state.isFrontCamera && state.settings.mirrorSelfie) {
                    MirrorMode.MIRROR_MODE_ON_FRONT_ONLY
                } else {
                    MirrorMode.MIRROR_MODE_OFF
                }
            )

        // Refresh sensor active array & orientation for real-time normalized face rect projection
        val targetLensForMeta = if (state.isFrontCamera) discoveryReport.frontLens else activeRearLens
        runCatching {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val charId = targetLensForMeta?.physicalId ?: targetLensForMeta?.cameraId ?: (if (state.isFrontCamera) "1" else "0")
            val chars = cm.getCameraCharacteristics(charId)
            activeSensorArrayRect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            activeSensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: if (state.isFrontCamera) 270 else 90
        }

        // Monitor real CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID and live Portrait face tracking
        val previewExtender = Camera2Interop.Extender(previewBuilder)
        if (isPortraitActive) {
            previewExtender.setCaptureRequestOption(
                CaptureRequest.STATISTICS_FACE_DETECT_MODE,
                CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE
            )
        }
        previewExtender.setSessionCaptureCallback(
            object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val phys = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
                        if (phys != null && phys != activePhysicalIdVerified) {
                            activePhysicalIdVerified = phys
                            Log.i(lensTag, "Verified live active physical ID: '$phys' (bound=$targetLensKey)")
                            camera?.let { cam ->
                                scope.launch {
                                    onCapsCallback?.invoke(queryHardwareCaps(cam, state.isFrontCamera, activeRearLens))
                                }
                            }
                        }
                    }

                    if (isPortraitActive && onFacesDetectedCallback != null) {
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (now - lastFaceDispatchMs >= 120L) {
                            lastFaceDispatchMs = now
                            val faces = result.get(CaptureResult.STATISTICS_FACES)
                            val activeRect = activeSensorArrayRect
                            val normalized = if (faces != null && activeRect != null && activeRect.width() > 0 && activeRect.height() > 0) {
                                val sw = activeRect.width().toFloat()
                                val sh = activeRect.height().toFloat()
                                val isFront = state.isFrontCamera
                                val rot = activeSensorOrientation
                                faces.map { f ->
                                    val b = f.bounds
                                    val cxRaw = (b.centerX() - activeRect.left) / sw
                                    val cyRaw = (b.centerY() - activeRect.top) / sh
                                    val wRaw = b.width() / sw
                                    val hRaw = b.height() / sh
                                    val (nx, ny, nw, nh) = when (rot) {
                                        90 -> floatArrayOf(1f - cyRaw, cxRaw, hRaw, wRaw)
                                        270 -> floatArrayOf(
                                            if (isFront) 1f - cyRaw else cyRaw,
                                            1f - cxRaw,
                                            hRaw,
                                            wRaw
                                        )
                                        180 -> floatArrayOf(1f - cxRaw, 1f - cyRaw, wRaw, hRaw)
                                        else -> floatArrayOf(
                                            if (isFront) 1f - cxRaw else cxRaw,
                                            cyRaw,
                                            wRaw,
                                            hRaw
                                        )
                                    }.let { arr -> arrayOf(arr[0], arr[1], arr[2], arr[3]) }
                                    NormalizedFaceRect(
                                        left = (nx - nw * 0.5f).coerceIn(0f, 1f),
                                        top = (ny - nh * 0.5f).coerceIn(0f, 1f),
                                        right = (nx + nw * 0.5f).coerceIn(0f, 1f),
                                        bottom = (ny + nh * 0.5f).coerceIn(0f, 1f)
                                    )
                                }
                            } else emptyList()
                            scope.launch { onFacesDetectedCallback?.invoke(normalized) }
                        }
                    }
                }
            }
        )

        val previewUseCase = previewBuilder.build().also { pv ->
            if (useGlLut && glLutPreviewView != null) {
                pv.setSurfaceProvider(glLutPreviewView.createSurfaceProvider())
            } else {
                pv.setSurfaceProvider(previewView.surfaceProvider)
            }
        }

        val targetLens = if (state.isFrontCamera) discoveryReport.frontLens else activeRearLens

        // Photo ImageCapture (note: HI_RES capture itself executes through native Camera2 for SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
        val photoResSelector = if (isHiRes && targetLens?.maxJpegSize != null) {
            ResolutionSelector.Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(targetLens.maxJpegSize, ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
                )
                .build()
        } else previewResSelector

        val imageCap = ImageCapture.Builder()
            .setResolutionSelector(photoResSelector)
            .setTargetRotation(displayRotEnum)
            .setCaptureMode(
                when {
                    state.actionModeEnabled -> ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY
                    else -> ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY
                }
            )
            .setFlashMode(mapImageFlashMode(state.flashMode))
            .build()

        // REAL YUV_420_888 ImageAnalysis configured with exact verified YUV output size (NO competing Preview!)
        val matchedVideoCfg = resolveVerifiedVideoConfig(targetLens, videoRes)
        val targetYuvSize = matchedVideoCfg?.let { Size(it.width, it.height) } ?: Size(1920, 1080)
        val targetYuvAspect = targetYuvSize.width.toFloat() / targetYuvSize.height.coerceAtLeast(1)
        val targetYuvAspectRatio = if (kotlin.math.abs(targetYuvAspect - (4f / 3f)) <= 0.08f) {
            AspectRatio.RATIO_4_3
        } else {
            AspectRatio.RATIO_16_9
        }
        val yuvResSelector = ResolutionSelector.Builder()
            // Match the real sensor input aspect ratio. An 8 MP 4:3 YUV source is
            // intentionally accepted for UHD; the GPU performs a centered 16:9 crop.
            .setAspectRatioStrategy(
                AspectRatioStrategy(targetYuvAspectRatio, AspectRatioStrategy.FALLBACK_RULE_NONE)
            )
            .setResolutionStrategy(
                ResolutionStrategy(targetYuvSize, ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
            )
            .build()

        val analysisBuilder = ImageAnalysis.Builder()
            .setTargetRotation(displayRotEnum)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setResolutionSelector(yuvResSelector)
            .setImageQueueDepth(2)

        Camera2Interop.Extender(analysisBuilder).apply {
            val fps = videoFps.value
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val aeRanges = targetLens?.let { l ->
                val lookupId = l.physicalId ?: l.cameraId
                runCatching {
                    cm.getCameraCharacteristics(lookupId)
                        .get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                }.getOrNull() ?: runCatching {
                    cm.getCameraCharacteristics(l.cameraId)
                        .get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                }.getOrNull()
            }
            val selectedRange = AeFpsRangeSelector.selectAndroidRange(aeRanges, fps)
                ?: Range(fps, fps)
            Log.i(
                "[YUV_FPS]",
                "CameraX bind lens=${targetLens?.identityKey ?: "default"} target=${fps}fps selectedAeRange=$selectedRange"
            )
            setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, selectedRange)
            setCaptureRequestOption(
                CaptureRequest.CONTROL_CAPTURE_INTENT,
                CaptureRequest.CONTROL_CAPTURE_INTENT_VIDEO_RECORD
            )
            setCaptureRequestOption(
                CaptureRequest.CONTROL_AE_ANTIBANDING_MODE,
                CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO
            )
        }
        val analysisUseCase = analysisBuilder.build()

        // Lightweight YUV_420_888 stream dedicated to non-blocking AI Portrait segmentation in live preview
        val wantPortraitAnalysis = !isVideo && isPortraitActive && useGlLut && glLutPreviewView != null
        val portraitAnalysis: ImageAnalysis? = if (wantPortraitAnalysis) {
            val portraitResSelector = ResolutionSelector.Builder()
                .setAspectRatioStrategy(
                    AspectRatioStrategy(aspectInt, AspectRatioStrategy.FALLBACK_RULE_AUTO)
                )
                .setResolutionStrategy(
                    ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
                )
                .build()
            ImageAnalysis.Builder()
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setResolutionSelector(portraitResSelector)
                .setImageQueueDepth(1)
                .build()
                .also { pa ->
                    pa.setAnalyzer(portraitAnalyzerExecutor) { image ->
                        val liveState = latestCameraUiState ?: state
                        val activeBlur = liveState.portraitBlurLevel
                        if (activeBlur <= 0.05f || boundLensKey != targetLensKey) {
                            image.close()
                            return@setAnalyzer
                        }
                        if (state.isFrontCamera) {
                            // Preserve existing working Front Camera portrait pipeline unchanged.
                            portraitAiEngine.submitPreviewImageProxy(
                                image = image,
                                mirrorHorizontal = state.isFrontCamera && state.settings.mirrorSelfie,
                                lensKey = targetLensKey
                            ) { maskFrame ->
                                if (boundLensKey == targetLensKey && maskFrame.lensKey == targetLensKey) {
                                    glLutPreviewView?.updatePortraitMask(maskFrame)
                                }
                            }
                        } else {
                            // Back Camera Portrait Mode uses real on-device Depth Anything V2 Small.
                            depthAnythingV2Engine.submitPreviewImageProxy(
                                image = image,
                                mirrorHorizontal = false,
                                lensKey = targetLensKey
                            ) { depthFrame ->
                                if (boundLensKey == targetLensKey && depthFrame.lensKey == targetLensKey) {
                                    glLutPreviewView?.updatePortraitMask(depthFrame)
                                }
                            }
                        }
                    }
                }
        } else {
            null
        }

        try {
            portraitImageAnalysis?.clearAnalyzer()
            portraitImageAnalysis = null
            provider.unbindAll()
            var attachedPortraitAnalysis: ImageAnalysis? = null
            val bound = if (isVideo) {
                if (state.settings.videoStabilization) {
                    val started = gyroTracker.start()
                    Log.i("[EIS+]", "CameraX video route gyro start=$started (${gyroTracker.status})")
                } else {
                    gyroTracker.stop()
                }
                Log.i(
                    yuvTag,
                    "Binding CameraX Preview + YUV_420_888 ImageAnalysis (no competing Preview/Recorder): " +
                        "lens=$targetLensKey targetYuv=${targetYuvSize.width}x${targetYuvSize.height} " +
                        "verified=${matchedVideoCfg?.verifiedYuvStream == true} fps=${videoFps.value}"
                )
                provider.bindToLifecycle(lifecycleOwner, selector, previewUseCase, analysisUseCase)
            } else if (portraitAnalysis != null) {
                try {
                    provider.bindToLifecycle(lifecycleOwner, selector, previewUseCase, imageCap, portraitAnalysis)
                        .also { attachedPortraitAnalysis = portraitAnalysis }
                } catch (e: Throwable) {
                    Log.w(tag, "Portrait 3-stream bind unavailable on $targetLensKey; falling back to Preview+ImageCapture: ${e.message}")
                    portraitAnalysis.clearAnalyzer()
                    provider.unbindAll()
                    provider.bindToLifecycle(lifecycleOwner, selector, previewUseCase, imageCap)
                }
            } else {
                provider.bindToLifecycle(lifecycleOwner, selector, previewUseCase, imageCap)
            }
            camera = bound
            preview = previewUseCase
            imageCapture = imageCap
            yuvImageAnalysis = analysisUseCase
            portraitImageAnalysis = attachedPortraitAnalysis
            activePhysicalIdVerified = null
            boundLensKey = targetLensKey
            boundIsVideo = isVideo
            boundAspectRatio = ratio
            boundVideoRes = videoRes
            boundVideoFps = videoFps
            boundVideoStabilization = state.settings.videoStabilization
            boundHiRes = isHiRes
            boundUseGlLut = useGlLut
            boundPortraitActive = isPortraitActive
            boundNativeSurfaceMode = null
            boundTimeLapseIntervalSec = null
            boundYuvPreviewProcessingKey = yuvProcessingKey
            boundMirrorSelfie = state.settings.mirrorSelfie
                                boundInstantVideoSwitchEnabled = state.settings.instantLensSwitchEnabled
            activeLensRouteLabel = when {
                state.isFrontCamera -> "CameraX-Front (${discoveryReport.frontLens?.cameraId ?: "1"})"
                activeRearLens?.switchMethod == LensSwitchMethod.LOGICAL_ZOOM_RATIO ->
                    "CameraX-LogicalZoom (${activeRearLens.cameraId})"
                activeRearLens?.switchMethod == LensSwitchMethod.STANDALONE_CAMERA_ID ->
                    "CameraX-Standalone (${activeRearLens.physicalId ?: activeRearLens.cameraId})"
                else -> "CameraX"
            }

            val caps = queryHardwareCaps(bound, state.isFrontCamera, activeRearLens)
            onCapsDiscovered(caps)
            val liveState = latestCameraUiState ?: state
            applyLiveControls(liveState)
            updateGlLutPreview(glLutPreviewView, liveState)
            onCameraReady?.invoke()
        } catch (t: Throwable) {
            Log.e(tag, "Failed to bind camera use cases for $targetLensKey (isVideo=$isVideo)", t)
            onError(t.localizedMessage ?: "Unable to start camera")
        }
    }

    /**
     * Photo-mode counterpart of bindYuvVideoPreview. Both rear YUV streams and both JPEG
     * outputs stay attached to live Camera2 sessions. Only the selected stream is sent to the
     * shared preview renderer; changing lenses is an in-memory source/session pointer swap.
     */
    private fun bindInstantPhotoYuvPreview(
        provider: ProcessCameraProvider,
        previewView: YuvPreviewView,
        state: CameraUiState,
        lens: DetectedLensInfo,
        targetLensKey: String,
        primaryConfig: SupportedVideoConfig,
        standbyPair: Pair<DetectedLensInfo, SupportedVideoConfig>,
        onCapsDiscovered: (CameraHardwareCaps) -> Unit,
        onError: (String) -> Unit,
        onCameraReady: (() -> Unit)? = null
    ) {
        _instantPhotoPreviewActive.value = true
        _instantNativePreviewVisible.value = false

        fun fallbackToCameraX(detail: String) {
            Log.w(lensTag, "Instant Photo dual-preview unavailable; falling back to CameraX Photo: $detail")
            instantPhotoUnavailableKeys.add("${lens.identityKey}_${state.effectiveAspectRatio}")
            _instantPhotoPreviewActive.value = false
            _instantNativePreviewVisible.value = false
            scope.launch {
                runCatching { specialCapture.stopNativeYuvVideoSession() }
                usingNativeCam2Session = false
                activeNativeRearLens = null
                bindCamera(
                    lifecycleOwner = latestLifecycleOwner ?: return@launch,
                    previewView = latestPreviewView ?: return@launch,
                    state = state.copy(
                        settings = state.settings.copy(instantLensSwitchEnabled = false)
                    ),
                    onCapsDiscovered = onCapsCallback ?: return@launch,
                    onError = onError,
                    glLutPreviewView = latestGlLutPreviewView,
                    yuvPreviewView = latestYuvPreviewView,
                    onFacesDetected = onFacesDetectedCallback,
                    onCameraReady = onCameraReady
                )
            }
        }

        scope.launch {
            runCatching { unbindCameraXAndAwaitRelease(provider) }
                .onFailure { Log.w(lensTag, "CameraX release before instant Photo surfaces: ${it.message}") }
            camera = null
            preview = null
            imageCapture = null
            yuvImageAnalysis = null
            portraitImageAnalysis?.clearAnalyzer()
            portraitImageAnalysis = null
            if (usingNativeCam2Session || specialCapture.isNativePhysicalSessionActive()) {
                specialCapture.stopNativeYuvVideoSession()
            }
            usingNativeCam2Session = false
            activeNativeRearLens = null
            releaseTempNativeSurface()
            releaseYuvPreviewSurface()
            gyroTracker.stop()

            val displayRot = rotationEnumToDegrees(
                latestPreviewView?.display?.rotation
                    ?: previewView.display?.rotation
                    ?: Surface.ROTATION_0
            )
            prepareInstantLensPreviewSurfaces(
                primaryLens = lens,
                standbyLens = standbyPair.first,
                state = state,
                displayRotationEnum = latestPreviewView?.display?.rotation
                    ?: previewView.display?.rotation
                    ?: Surface.ROTATION_0
            ) { primaryPreviewSurface, standbyPreviewSurface ->
                if (primaryPreviewSurface?.isValid != true || standbyPreviewSurface?.isValid != true) {
                    fallbackToCameraX("One or both native preview SurfaceTextures are unavailable")
                    return@prepareInstantLensPreviewSurfaces
                }

                // Photo mode uses two independent PRIVATE preview outputs and two JPEG readers.
                // There is no reason to run a standby YUV stream while the user is taking photos.
                // Video mode keeps both YUV readers because its active sensor is also the encoder input.
                specialCapture.startNativeYuvVideoSession(
                    lens = lens,
                    previewSurface = primaryPreviewSurface,
                    standbyPreviewSurface = standbyPreviewSurface,
                    yuvWidth = primaryConfig.width,
                    yuvHeight = primaryConfig.height,
                    targetFps = 30,
                    displayRotationDegrees = displayRot,
                    pipeline = null,
                    includeYuvOutput = false,
                    includeStandbyYuvOutput = false,
                    includeJpegOutput = true,
                    includeYuvInRepeatingRequest = false,
                    useRecordTemplate = false,
                    videoStabilizationEnabled = false,
                    eisPlusActive = false,
                    initialZoomRatio = (latestCameraUiState ?: state).zoomRatio,
                    standbyLens = standbyPair.first,
                    standbyYuvWidth = standbyPair.second.width,
                    standbyYuvHeight = standbyPair.second.height,
                    onStandbyReady = {
                        if (specialCapture.isInstantYuvInputReady()) {
                            Log.i(lensTag, "Oppo-style Photo dual preview ready: main + ultra-wide + JPEG")
                            lastPhotoCaptureInfo =
                                "Instant Photo · main + ultra-wide preview and JPEG streams ready"
                            onCapsDiscovered(queryHardwareCapsNative(activeNativeRearLens ?: lens))
                            onCameraReady?.invoke()
                        }
                    },
                    onStandbyError = { detail -> fallbackToCameraX(detail) },
                    onActivePhysicalId = { physicalId -> activePhysicalIdVerified = physicalId },
                    onStarted = {
                        usingNativeCam2Session = true
                        activeNativeRearLens = lens
                        setInstantNativePreviewSource(lens)
                        activeLensRouteLabel = "Camera2-DualPreview-Photo (${lens.physicalId ?: lens.cameraId})"
                        lastLensSwitchError = null
                        boundLensKey = targetLensKey
                        boundIsVideo = false
                        boundAspectRatio = state.effectiveAspectRatio
                        boundVideoRes = state.videoResolution
                        boundVideoFps = state.videoFrameRate
                        boundVideoStabilization = state.settings.videoStabilization
                        boundHiRes = false
                        boundUseGlLut = false
                        boundPortraitActive = false
                        boundNativeSurfaceMode = null
                        boundTimeLapseIntervalSec = null
                        boundMirrorSelfie = state.settings.mirrorSelfie
                        boundInstantVideoSwitchEnabled = state.settings.instantLensSwitchEnabled
                        lastYuvStageLabel = "Native dual TextureView Photo preview active"
                        lastPhotoCaptureInfo = "Photo preview active · warming ultra-wide JPEG session"
                        applyLiveControls(latestCameraUiState ?: state)
                    },
                    onError = { detail -> fallbackToCameraX(detail) }
                )
            }
        }
    }

    private fun bindYuvVideoPreview(
        provider: ProcessCameraProvider,
        previewView: YuvPreviewView,
        state: CameraUiState,
        activeLens: DetectedLensInfo?,
        targetLensKey: String,
        useGlLut: Boolean,
        isPortraitActive: Boolean,
        onCapsDiscovered: (CameraHardwareCaps) -> Unit,
        onError: (String) -> Unit,
        onCameraReady: (() -> Unit)? = null
    ) {
        val lens = activeLens
        _instantNativePreviewVisible.value = false
        if (lens == null) {
            onError("No camera lens is available for processed YUV video preview")
            return
        }

        val effectiveVideoRes = if (state.activeMoreSubMode == MoreSubMode.PORTRAIT_VIDEO &&
            lens.supportedVideoConfigs.any { it.resolution == VideoResolution.RES_1080P && it.verifiedYuvStream }
        ) {
            VideoResolution.RES_1080P
        } else {
            state.videoResolution
        }
        val config = resolveVerifiedVideoConfig(lens, effectiveVideoRes)
        if (config == null || !config.verifiedYuvStream) {
            val available = lens.supportedVideoConfigs
                .filter { it.verifiedYuvStream }
                .maxByOrNull { it.width.toLong() * it.height.toLong() }
            val detail = available?.let { "highest verified YUV mode is ${it.width}x${it.height}" }
                ?: "this lens exposes no verified YUV_420_888 video stream"
            onError("${state.videoResolution.label} YUV preview is unavailable on this lens; $detail")
            return
        }

        val fps = if (config.supportedFps.contains(state.videoFrameRate)) {
            state.videoFrameRate.value
        } else {
            config.supportedFps.firstOrNull()?.value ?: 30
        }
        val displayRot = rotationEnumToDegrees(previewView.display?.rotation ?: Surface.ROTATION_0)
        val cameraId = lens.physicalId ?: lens.cameraId
        val orientationHint = computeOrientationHint(cameraId, state.isFrontCamera, displayRot)
        val instantStandbyPair = resolveInstantStandbyPair(lens, state, config)
        val focalLengthPx = OpticalCalibrationMath.computeFocalLengthPx(lens, config.width, config.height)
        // The GL shader owns mirroring in the processed YUV path; clear any TextureView
        // transform left by a previous direct-Surface Slow-Mo/Time-Lapse session.
        previewView.scaleX = 1f

        // This viewfinder is sourced exclusively by the selected camera's YUV_420_888 stream.
        // Stop PRIVATE Preview/CameraX use cases so the viewfinder cannot bypass the GPU pipeline.
        scope.launch {
            runCatching { unbindCameraXAndAwaitRelease(provider) }
                .onFailure { Log.w(tag, "CameraX release before YUV preview: ${it.message}") }
            camera = null
            preview = null
            imageCapture = null
            yuvImageAnalysis = null
            portraitImageAnalysis?.clearAnalyzer()
            portraitImageAnalysis = null
            if (usingNativeCam2Session || specialCapture.isNativePhysicalSessionActive()) {
                specialCapture.stopNativeYuvVideoSession()
            }
            usingNativeCam2Session = false
            activeNativeRearLens = null
            releaseTempNativeSurface()
            releaseYuvPreviewSurface()

            val posLockActive = isPositionLockActiveForVideo(state)
            yuvVideoPipeline.setPositionLockState(posLockActive, state.topOffZoomFactor)
            if (state.settings.videoStabilization || posLockActive) {
                val gyroStarted = gyroTracker.start()
                if (!gyroStarted) {
                    Log.w(
                        "[EIS+]",
                        "Gyro EIS unavailable (" + gyroTracker.status +
                            "); using Camera2 HAL EIS when this lens supports it"
                    )
                } else {
                    Log.i("[EIS+]", "Software gyro EIS active (posLock=$posLockActive): " + gyroTracker.status)
                }
            } else {
                gyroTracker.stop()
                Log.i("[EIS+]", "Video stabilization disabled by user")
            }

            previewView.provideOutputSurface { surface, outWidth, outHeight ->
                latestYuvPreviewSurface = surface
                latestYuvPreviewWidth = outWidth
                latestYuvPreviewHeight = outHeight
                latestYuvPreviewState = state
                latestYuvPreviewLens = lens
                boundYuvPreviewProcessingKey = buildYuvPreviewProcessingKey(state)
                latestYuvPreviewConfig = config
                latestYuvPreviewFps = fps
                latestYuvPreviewOrientationHint = orientationHint
                latestYuvPreviewDisplayRotation = displayRot

                yuvVideoPipeline.prewarmStandbyYuvDimensions(
                    width = instantStandbyPair?.second?.width ?: 0,
                    height = instantStandbyPair?.second?.height ?: 0
                )
                startYuvPreviewPipeline(
                    state = state,
                    lens = lens,
                    config = config,
                    fps = fps,
                    orientationHint = orientationHint,
                    surface = surface,
                    outWidth = outWidth,
                    outHeight = outHeight,
                    onReady = {
                        activeLensRouteLabel = "Camera2-YUV-Preview (${lens.physicalId ?: lens.cameraId})"
                        val startNativeSession: (Surface?, Surface?) -> Unit = { primaryPreviewSurface, standbyPreviewSurface ->
                            val livePosLock = isPositionLockActiveForVideo(latestCameraUiState ?: state)
                            val initialZoom = if (livePosLock) 1.0f else (latestCameraUiState ?: state).zoomRatio
                            specialCapture.startNativeYuvVideoSession(
                            lens = lens,
                            previewSurface = primaryPreviewSurface,
                            standbyPreviewSurface = standbyPreviewSurface,
                            yuvWidth = config.width,
                            yuvHeight = config.height,
                            targetFps = fps,
                            displayRotationDegrees = displayRot,
                            pipeline = yuvVideoPipeline,
                            initialZoomRatio = initialZoom,
                            standbyLens = instantStandbyPair?.first,
                            standbyYuvWidth = instantStandbyPair?.second?.width,
                            standbyYuvHeight = instantStandbyPair?.second?.height,
                            onStandbyReady = {
                                if (boundLensKey == targetLensKey && specialCapture.isInstantYuvInputReady()) {
                                    lastVideoPipelineStatus =
                                        "Instant lens switching ready · ${instantStandbyPair?.first?.identityKey}"
                                    onCapsDiscovered(enrichCapsForActiveMode(
                                        buildCapsFromLensConfigs(state.hardwareCaps, activeNativeRearLens ?: lens),
                                        activeNativeRearLens ?: lens,
                                        latestCameraUiState ?: state
                                    ))
                                }
                            },
                            onStandbyError = { detail ->
                                Log.w(lensTag, "Standby lens stream unavailable; standard lens switching remains available: $detail")
                            },
                            // Prefer the gyro-driven GPU path. Use HAL EIS only if sensor sampling
                            // could not be registered; never stack both crops on the same frame.
                            // Position Lock forces HAL EIS OFF and OIS OFF whenever gyro is active.
                            videoStabilizationEnabled = !livePosLock &&
                                state.settings.videoStabilization &&
                                !gyroTracker.isActive && lens.supportsVideoStabilization,
                            eisPlusActive = (livePosLock || state.settings.videoStabilization) && gyroTracker.isActive,
                            includeYuvOutput = true,
                            includeJpegOutput = false,
                            includeYuvInRepeatingRequest = true,
                            useRecordTemplate = true,
                            onActivePhysicalId = { physId ->
                                activePhysicalIdVerified = physId
                            },
                            onStarted = {
                                usingNativeCam2Session = true
                                activeNativeRearLens = lens
                                if (instantStandbyPair != null && state.activeMoreSubMode != MoreSubMode.PORTRAIT_VIDEO) {
                                    // Keep standby metadata warm; Video preview always uses GPU EIS+ YuvPreviewView.
                                    _instantNativePreviewVisible.value = false
                                    _instantNativePreviewIsUltraWide.value = lens.lensType == LensType.ULTRA_WIDE
                                } else {
                                    _instantNativePreviewVisible.value = false
                                }
                                lastLensSwitchError = null
                                boundLensKey = targetLensKey
                                boundIsVideo = true
                                boundAspectRatio = state.effectiveAspectRatio
                                boundVideoRes = state.videoResolution
                                boundVideoFps = state.videoFrameRate
                                boundVideoStabilization = state.settings.videoStabilization
                                boundHiRes = state.activeMoreSubMode == MoreSubMode.HI_RES
                                boundUseGlLut = useGlLut
                                boundPortraitActive = isPortraitActive
                                boundNativeSurfaceMode = null
                                boundTimeLapseIntervalSec = null
                                boundMirrorSelfie = state.settings.mirrorSelfie
                                boundInstantVideoSwitchEnabled = state.settings.instantLensSwitchEnabled
                                lastYuvStageLabel = "YUV GPU viewfinder active"
                                lastVideoPipelineStatus =
                                    if (specialCapture.isInstantYuvInputReady()) {
                                        "Live YUV instant lens switch ready · EIS+ live · input ${config.width}x${config.height} -> preview ${config.outputWidth}x${config.outputHeight} @ ${fps}fps"
                                    } else {
                                        "Live YUV input ${config.width}x${config.height} -> preview ${config.outputWidth}x${config.outputHeight} @ ${fps}fps · lens handoff"
                                    }
                                // The YUV video route bypasses CameraX's normal bind completion.
                                // Reapply the latest zoom/EV/torch to the now-active native session
                                // before notifying Compose that the destination lens is ready.
                                val liveState = latestCameraUiState ?: state
                                applyLiveControls(liveState)
                                updatePortraitEffects(liveState)
                                updateGlLutPreview(latestGlLutPreviewView, liveState)
                                syncBackground3APrewarm(liveState)
                                onCapsDiscovered(enrichCapsForActiveMode(buildCapsFromLensConfigs(state.hardwareCaps, lens), lens, liveState))
                                onCameraReady?.invoke()
                            },
                            onError = { err ->
                                usingNativeCam2Session = false
                                activeNativeRearLens = null
                                lastVideoPipelineStatus = "ERROR: $err"
                                yuvVideoPipeline.stopPreview()
                                Log.e(yuvTag, "Native YUV preview session failed: $err")
                                onError(err)
                            }
                        )
                        }
                        // Video mode renders exclusively through GPU YuvPreviewView so EIS+
                        // stabilization is visible live on both Main and Ultra-Wide lenses and
                        // eliminates two redundant 1080p raw TextureView streams during 4K Instant Switch.
                        startNativeSession(null, null)
                    },
                    onError = { err ->
                        usingNativeCam2Session = false
                        lastVideoPipelineStatus = "ERROR: $err"
                        onError(err)
                    }
                )
            }
        }
    }

    /**
     * Binds **Slow Motion (`SLO_MO`)** or **Time-Lapse (`TIME_LAPSE`)** strictly through the
     * native Camera2 Surface -> hardware `MediaRecorder` pipeline (zero YUV ImageReader, zero OpenGL).
     */
    private fun bindNativeSurfaceVideoPreview(
        provider: ProcessCameraProvider,
        previewView: YuvPreviewView,
        state: CameraUiState,
        activeLens: DetectedLensInfo?,
        targetLensKey: String,
        nativeMode: MoreSubMode,
        onCapsDiscovered: (CameraHardwareCaps) -> Unit,
        onError: (String) -> Unit,
        onCameraReady: (() -> Unit)?
    ) {
        val lens = activeLens ?: run {
            onError("No camera lens available for ${nativeMode.name}")
            return
        }
        val isSlowMo = nativeMode == MoreSubMode.SLO_MO

        // Release any previous CameraX / YUV / native owner before opening the dedicated Surface session.
        runCatching {
            portraitImageAnalysis?.clearAnalyzer()
            portraitImageAnalysis = null
            yuvImageAnalysis?.clearAnalyzer()
            yuvImageAnalysis = null
            provider.unbindAll()
            camera = null
            preview = null
            imageCapture = null
        }
        if (specialCapture.isNativePhysicalSessionActive()) {
            specialCapture.stopNativeYuvVideoSession()
        }
        usingNativeCam2Session = false
        activeNativeRearLens = null
        releaseTempNativeSurface()
        releaseYuvPreviewSurface()
        gyroTracker.stop()

        val slowMoOpts = getSlowMoOptions(lens)
        val tlOpts = getTimeLapseOptions(lens)

        val selectedSlowMo: SlowMoOption?
        val selectedTl: TimeLapseResolutionOption?
        val streamSize: Size
        val tlPlaybackFps: Int

        if (isSlowMo) {
            if (slowMoOpts.isEmpty()) {
                val enriched = enrichCapsForActiveMode(buildCapsFromLensConfigs(state.hardwareCaps, lens), lens, state)
                onCapsDiscovered(enriched)
                lastVideoPipelineStatus = "Slow-Mo unsupported on ${lens.identityKey}"
                onError("Hardware slow-motion recording is not supported on this lens")
                return
            }
            selectedSlowMo = slowMoOpts.firstOrNull {
                it.resolution == state.videoResolution && it.captureFps == state.videoFrameRate.value
            } ?: slowMoOpts.firstOrNull {
                it.resolution == state.videoResolution
            } ?: slowMoOpts.first()
            selectedTl = null
            streamSize = Size(selectedSlowMo.width, selectedSlowMo.height)
            tlPlaybackFps = selectedSlowMo.playbackFps
        } else {
            selectedSlowMo = null
            selectedTl = tlOpts.firstOrNull { it.resolution == state.videoResolution }
                ?: tlOpts.firstOrNull()
                ?: run {
                    onError("No supported Time-Lapse video resolution found on this lens")
                    return
                }
            streamSize = Size(selectedTl.width, selectedTl.height)
            tlPlaybackFps = selectedTl.supportedPlaybackFps
                .firstOrNull { it == state.videoFrameRate }?.value
                ?: selectedTl.supportedPlaybackFps.firstOrNull()?.value
                ?: 30
        }

        val displayRotEnum = previewView.display?.rotation ?: Surface.ROTATION_0
        val displayRotDeg = rotationEnumToDegrees(displayRotEnum)
        val myGen = ++lensSwitchGen

        previewView.provideNativeOutputSurface(streamSize.width, streamSize.height) { surface ->
            if (myGen != lensSwitchGen) return@provideNativeOutputSurface
            latestYuvPreviewSurface = surface
            nativeVideoRecorder.startPreview(
                lens = lens,
                previewSurface = surface,
                streamSize = streamSize,
                isSlowMo = isSlowMo,
                slowMoOption = selectedSlowMo,
                timeLapseOption = selectedTl,
                timeLapseIntervalSec = state.timeLapseIntervalSec,
                timeLapseOutputFps = tlPlaybackFps,
                displayRotationDeg = displayRotDeg,
                initialZoomRatio = (latestCameraUiState ?: state).zoomRatio,
                displayRotationEnum = displayRotEnum,
                onPreviewConfigured = { sensorOrient, configuredSize ->
                    scope.launch {
                        if (myGen != lensSwitchGen) return@launch
                        val liveRotEnum = previewView.display?.rotation ?: displayRotEnum
                        NativeCamera2VideoRecorder.applyPreviewTransform(
                            textureView = previewView,
                            streamSize = configuredSize,
                            sensorOrientation = sensorOrient,
                            displayRotationEnum = liveRotEnum,
                            isFront = state.isFrontCamera
                        )
                        // This direct Surface path bypasses the YUV/GL preview shader.
                        // Apply only a view-space X flip so the live selfie view remains mirrored.
                        previewView.scaleX = if (state.isFrontCamera && state.settings.mirrorSelfie) -1f else 1f
                        activeNativeRearLens = lens
                        activeLensRouteLabel = if (isSlowMo) {
                            "Camera2-Surface-ConstrainedHS (${selectedSlowMo?.captureFps}fps)"
                        } else {
                            "Camera2-Surface-TimeLapse (${TimeLapseScheduleMath.formatIntervalShort(state.timeLapseIntervalSec)}->${tlPlaybackFps}fps)"
                        }
                        lastLensSwitchError = null
                        boundLensKey = targetLensKey
                        boundIsVideo = true
                        boundNativeSurfaceMode = nativeMode
                        boundTimeLapseIntervalSec = if (isSlowMo) null else state.timeLapseIntervalSec
                        boundAspectRatio = state.effectiveAspectRatio
                        boundVideoRes = selectedSlowMo?.resolution ?: selectedTl?.resolution ?: state.videoResolution
                        boundVideoFps = if (isSlowMo) {
                            VideoFrameRate.fromValue(selectedSlowMo?.captureFps ?: 120) ?: state.videoFrameRate
                        } else {
                            VideoFrameRate.fromValue(tlPlaybackFps) ?: VideoFrameRate.FPS_30
                        }
                        boundVideoStabilization = state.settings.videoStabilization
                        boundHiRes = false
                        boundUseGlLut = false
                        boundPortraitActive = false
                        boundYuvPreviewProcessingKey = ""
                        boundMirrorSelfie = state.settings.mirrorSelfie
                        boundInstantVideoSwitchEnabled = state.settings.instantLensSwitchEnabled
                        lastYuvStageLabel = if (isSlowMo) "Native Surface Slow-Mo (zero YUV/GL)" else "Native Surface Time-Lapse (zero YUV/GL)"
                        lastVideoPipelineStatus = if (isSlowMo && selectedSlowMo != null) {
                            "Slow-Mo ${selectedSlowMo.width}x${selectedSlowMo.height} @ ${selectedSlowMo.captureFps}fps -> ${selectedSlowMo.playbackFps}fps (${String.format(Locale.US, "%.0f×", selectedSlowMo.slowFactor)})"
                        } else {
                            val speed = TimeLapseScheduleMath.computeSpeedupFactor(state.timeLapseIntervalSec, tlPlaybackFps)
                            "Time-Lapse ${streamSize.width}x${streamSize.height} · ${TimeLapseScheduleMath.formatIntervalShort(state.timeLapseIntervalSec)} (${speed.toInt()}×) -> ${tlPlaybackFps}fps"
                        }
                        requestedVsActualVideoSummary = lastVideoPipelineStatus
                        val liveState = latestCameraUiState ?: state
                        val enriched = enrichCapsForActiveMode(buildCapsFromLensConfigs(liveState.hardwareCaps, lens), lens, liveState)
                        onCapsDiscovered(enriched)
                        applyLiveControls(liveState)
                        onCameraReady?.invoke()
                    }
                },
                onError = { err ->
                    scope.launch {
                        if (myGen != lensSwitchGen) return@launch
                        lastVideoPipelineStatus = "ERROR: $err"
                        Log.e(lensTag, "Native Surface ${nativeMode.name} preview failed: $err")
                        onError(err)
                    }
                }
            )
        }
    }

    private fun getSlowMoOptions(lens: DetectedLensInfo?): List<SlowMoOption> {
        if (lens == null) return emptyList()
        val cached = cachedSlowMoOptions
        if (cached != null && cached.first == lens.identityKey) return cached.second
        val probed = highSpeedDetector.probeSlowMoOptions(lens)
        cachedSlowMoOptions = lens.identityKey to probed
        return probed
    }

    private fun getTimeLapseOptions(lens: DetectedLensInfo?): List<TimeLapseResolutionOption> {
        if (lens == null) return emptyList()
        val cached = cachedTimeLapseOptions
        if (cached != null && cached.first == lens.identityKey) return cached.second
        val probed = highSpeedDetector.probeTimeLapseOptions(lens)
        cachedTimeLapseOptions = lens.identityKey to probed
        return probed
    }

    private fun buildCapsFromLensConfigs(
        base: CameraHardwareCaps,
        lens: DetectedLensInfo?
    ): CameraHardwareCaps {
        val configs = lens?.supportedVideoConfigs.orEmpty()
        if (configs.isEmpty()) return base
        val resList = configs.map { it.resolution }
        val fpsMap = configs.associate { it.resolution to it.supportedFps }
        return base.copy(
            supportedVideoResolutions = resList,
            supportedFpsByRes = fpsMap,
            supports4kVideo = configs.any { it.resolution == VideoResolution.RES_4K && it.verifiedYuvStream },
            supports60fps = configs.any { it.supportedFps.contains(VideoFrameRate.FPS_60) && it.verifiedYuvStream }
        )
    }

    private fun enrichCapsForActiveMode(
        base: CameraHardwareCaps,
        lens: DetectedLensInfo?,
        state: CameraUiState?
    ): CameraHardwareCaps {
        val slowMoOpts = getSlowMoOptions(lens)
        val tlOpts = getTimeLapseOptions(lens)
        val slowMoInfos = slowMoOpts.map { it.toInfo() }
        val tlResList = tlOpts.map { it.resolution }
        val tlPlaybackFps = tlOpts.flatMap { it.supportedPlaybackFps }.distinct().ifEmpty { listOf(VideoFrameRate.FPS_30) }

        val updated = base.copy(
            slowMoCapabilities = slowMoInfos,
            supportedTimeLapseResolutions = tlResList,
            supportedTimeLapsePlaybackFps = tlPlaybackFps,
            supportedTimeLapseIntervals = HighSpeedMatrixMath.DEFAULT_TIME_LAPSE_INTERVALS,
            lastNightCaptureSummary = lastNightCaptureSummary,
            lastSuperResSummary = lastSuperResSummary
        )

        return when {
            state?.isSlowMoActive == true -> {
                val resList = slowMoOpts.map { it.resolution }.distinct()
                val fpsMap = slowMoOpts.groupBy { it.resolution }.mapValues { (_, list) ->
                    list.mapNotNull { VideoFrameRate.fromValue(it.captureFps) }.distinct().sortedBy { it.value }
                }
                updated.copy(
                    supportedVideoResolutions = resList,
                    supportedFpsByRes = fpsMap,
                    supports4kVideo = resList.contains(VideoResolution.RES_4K),
                    supports60fps = slowMoOpts.any { it.captureFps >= 60 }
                )
            }
            state?.isTimeLapseActive == true -> {
                val fpsMap = tlOpts.associate { it.resolution to it.supportedPlaybackFps }
                updated.copy(
                    supportedVideoResolutions = tlResList.ifEmpty { updated.supportedVideoResolutions },
                    supportedFpsByRes = fpsMap.ifEmpty { updated.supportedFpsByRes },
                    supports4kVideo = tlResList.contains(VideoResolution.RES_4K),
                    supports60fps = false
                )
            }
            state?.activeMoreSubMode == MoreSubMode.PORTRAIT_VIDEO -> {
                val has1080 = updated.supportedVideoResolutions.contains(VideoResolution.RES_1080P)
                val portraitRes = if (has1080) {
                    listOf(VideoResolution.RES_1080P)
                } else {
                    updated.supportedVideoResolutions.filter { it == VideoResolution.RES_1080P }
                        .ifEmpty { listOfNotNull(updated.supportedVideoResolutions.firstOrNull { it != VideoResolution.RES_4K }) }
                }
                val portraitFps = updated.supportedFpsByRes.filterKeys { it in portraitRes }
                updated.copy(
                    supportedVideoResolutions = portraitRes,
                    supportedFpsByRes = portraitFps.ifEmpty { updated.supportedFpsByRes },
                    supports4kVideo = false
                )
            }
            else -> updated
        }
    }

    private fun startYuvPreviewPipeline(
        state: CameraUiState,
        lens: DetectedLensInfo,
        config: SupportedVideoConfig,
        fps: Int,
        orientationHint: Int,
        surface: Surface,
        outWidth: Int,
        outHeight: Int,
        onReady: () -> Unit,
        onError: (String) -> Unit
    ) {
        val profile = state.activeLogProfile
        val preset = state.activeLutPreset
        val (_, applyToEncoder) = BuiltInLuts.resolveLutRouting(
            lutEnabled = state.settings.proVideoLutEnabled,
            lutPreset = preset,
            monitoringLutEnabled = state.settings.proVideoMonitoringLut,
            bakedLutEnabled = state.settings.proVideoBakedLut,
            activeLogProfile = profile
        )
        val lutData = if (applyToEncoder && preset != null) {
            runCatching { lutRepository.loadLutSync(preset.id) }.getOrNull()
        } else null
        val isPortraitVideo = state.activeMoreSubMode == MoreSubMode.PORTRAIT_VIDEO
        val beauty = if (isPortraitVideo) state.settings.portraitFaceBeautyLevel.coerceIn(0f, 1f) else 0f
        val bokeh = if (isPortraitVideo) state.portraitBlurLevel.coerceIn(0f, 1f) else 0f

        specialCapture.setNativeVideoHdrEnabled(state.settings.hdrEnabled)
        yuvVideoPipeline.setAdaptiveShadowConfig(enabled = false, hardwareHdrActive = false)
        yuvVideoPipeline.onAutoMeteringRegionsChanged = null
        yuvVideoPipeline.maxAeRegionsForAutoMetering = 0
        yuvVideoPipeline.updateAdaptiveLensOptics(
            AdaptiveLensOptics.fromFocalLength(
                eqFocalLength35mm = lens.focalLength35mmEquiv,
                isFrontCamera = state.isFrontCamera,
                isUltraWideHint = !state.isFrontCamera && lens.lensType == LensType.ULTRA_WIDE,
                isTelephotoHint = !state.isFrontCamera && lens.lensType == LensType.TELEPHOTO
            )
        )

        val liveStateForPreview = latestCameraUiState ?: state
        val posLockActive = isPositionLockActiveForVideo(liveStateForPreview)
        yuvVideoPipeline.setPositionLockState(posLockActive, liveStateForPreview.topOffZoomFactor)
        yuvVideoPipeline.startPreview(
            // Render the viewfinder with the same crop/aspect as the selected recording output.
            // The Camera2 ImageReader below still receives the verified native YUV input size.
            width = config.outputWidth,
            height = config.outputHeight,
            fps = fps,
            previewSurface = surface,
            previewWidth = outWidth,
            previewHeight = outHeight,
            previewRotationDegrees = orientationHint,
            isFrontCamera = state.isFrontCamera,
            // Match the front-camera viewfinder to the saved mirror-style selfie output.
            mirrorPreview = state.isFrontCamera && state.settings.mirrorSelfie,
            logProfile = profile,
            bakedLutData = lutData,
            bakedLutName = if (lutData != null) preset?.name else null,
            bakedLutIntensity = state.settings.proVideoLutIntensity,
            beautyLevel = beauty,
            bokehLevel = bokeh,
            cameraId = lens.cameraId,
            physicalId = lens.physicalId,
            gyroTracker = gyroTracker,
            enableGyroEis = (state.settings.videoStabilization || posLockActive) && gyroTracker.isActive,
            focalLengthPx = OpticalCalibrationMath.computeFocalLengthPx(lens, config.width, config.height),
            sensorOrientationDegrees = lens.sensorOrientation,
            isTimestampSourceRealtime = lens.isTimestampSourceRealtime,
            initialZoomRatio = if (posLockActive) 1.0f else liveStateForPreview.zoomRatio,
            portraitEngine = if (isPortraitVideo) portraitAiEngine else null,
            bokehStyle = state.activePortraitBokehStyle,
            videoEdit = if (state.isYuvVideoActive) state.videoEdit else VideoEditParams.NEUTRAL,
            onReady = onReady,
            onError = onError
        )
    }

    private fun restartYuvPreviewAfterRecording() {
        val state = latestCameraUiState ?: latestYuvPreviewState ?: return
        if (!state.isVideoActive) {
            gyroTracker.stop()
            if (specialCapture.isNativePhysicalSessionActive()) {
                specialCapture.stopNativeYuvVideoSession()
            }
            usingNativeCam2Session = false
            activeNativeRearLens = null
            releaseYuvPreviewSurface()
            val owner = latestLifecycleOwner
            val pv = latestPreviewView
            val caps = onCapsCallback
            if (owner != null && pv != null && caps != null) {
                scope.launch {
                    bindCamera(
                        lifecycleOwner = owner,
                        previewView = pv,
                        state = state,
                        onCapsDiscovered = caps,
                        onError = { err -> Log.e(yuvTag, "Failed restoring photo camera after recording: $err") },
                        glLutPreviewView = latestGlLutPreviewView,
                        yuvPreviewView = latestYuvPreviewView,
                        onFacesDetected = onFacesDetectedCallback
                    )
                }
            }
            return
        }
        val lens = latestYuvPreviewLens ?: return
        val config = latestYuvPreviewConfig ?: return
        val surface = latestYuvPreviewSurface?.takeIf { it.isValid } ?: return
        val width = latestYuvPreviewWidth
        val height = latestYuvPreviewHeight
        val fps = latestYuvPreviewFps
        val posLockActive = isPositionLockActiveForVideo(state)
        yuvVideoPipeline.setPositionLockState(posLockActive, state.topOffZoomFactor)
        if (state.settings.videoStabilization || posLockActive) {
            gyroTracker.start()
        } else {
            gyroTracker.stop()
        }
        startYuvPreviewPipeline(
            state = state,
            lens = lens,
            config = config,
            fps = fps,
            orientationHint = latestYuvPreviewOrientationHint,
            surface = surface,
            outWidth = width,
            outHeight = height,
            onReady = {
                val liveState = latestCameraUiState ?: state
                yuvVideoPipeline.updateVideoEdit(
                    if (liveState.isYuvVideoActive) liveState.videoEdit else VideoEditParams.NEUTRAL
                )
                val eisActiveNow = (liveState.settings.videoStabilization || isPositionLockActiveForVideo(liveState)) &&
                    gyroTracker.isActive
                specialCapture.attachYuvPipelineToActiveSession(
                    yuvVideoPipeline,
                    latestYuvPreviewOrientationHint,
                    eisPlusActive = eisActiveNow
                )
                usingNativeCam2Session = true
                activeNativeRearLens = lens
                lastYuvStageLabel = "YUV GPU viewfinder active"
            },
            onError = { err ->
                lastVideoPipelineStatus = "ERROR: $err"
                Log.e(yuvTag, "Could not restore processed YUV viewfinder: $err")
            }
        )
    }

    private fun releaseYuvPreviewSurface() {
        runCatching { latestYuvPreviewSurface?.release() }
        latestYuvPreviewSurface = null
        latestYuvPreviewWidth = 0
        latestYuvPreviewHeight = 0
    }

    /**
     * Pushes current LOG curve + Monitoring/Baked LUT state directly to the GPU preview shader
     * without rebinding CameraX. Strictly enforces [BuiltInLuts.resolveLutRouting] to prevent
     * double LUT application or CST LUT misuse on Rec.709 footage.
     */
    fun updateGlLutPreview(glLutPreviewView: GlLutPreviewView?, state: CameraUiState) {
        if (glLutPreviewView == null) return
        if (state.isMasterMode) {
            glLutPreviewView.updateMasterStyle(state.activeMasterStyle)
            return
        }
        if (state.isPortraitActive) {
            if (state.portraitBlurLevel <= 0.05f) {
                glLutPreviewView.clearPortraitMask()
            } else if (state.isFrontCamera) {
                portraitAiEngine.warmUpAsync()
            } else {
                depthAnythingV2Engine.warmUpAsync()
            }
            glLutPreviewView.updatePortraitEffects(
                beautyLevel = state.settings.portraitFaceBeautyLevel,
                bokehLevel = state.portraitBlurLevel,
                trackedFaces = state.trackedFaces,
                bokehStyle = state.activePortraitBokehStyle
            )
            return
        }
        val logProfile = state.activeLogProfile
        val preset = state.activeLutPreset
        val (applyToPreview, _) = BuiltInLuts.resolveLutRouting(
            lutEnabled = state.settings.proVideoLutEnabled,
            lutPreset = preset,
            monitoringLutEnabled = state.settings.proVideoMonitoringLut,
            bakedLutEnabled = state.settings.proVideoBakedLut,
            activeLogProfile = logProfile
        )
        val useBt2020 = state.settings.proVideo10BitHevc &&
            state.hardwareCaps.videoColorCaps.supports10BitHevcEncoder &&
            logProfile.isLog
        if (!applyToPreview || preset == null) {
            glLutPreviewView.updateColorState(
                logProfile = logProfile,
                applyLutToPreview = false,
                lutKey = null,
                lutData = null,
                lutIntensity = state.settings.proVideoLutIntensity,
                useBt2020 = useBt2020
            )
            return
        }
        scope.launch {
            val lutData = withContext(Dispatchers.IO) {
                lutRepository.loadLutSync(preset.id)
            }
            glLutPreviewView.updateColorState(
                logProfile = logProfile,
                applyLutToPreview = lutData != null,
                lutKey = preset.id,
                lutData = lutData,
                lutIntensity = state.settings.proVideoLutIntensity,
                useBt2020 = useBt2020
            )
        }
    }

    /**
     * Pushes live Video Edit slider adjustments (contrast, shadow contrast, tonality, shadows,
     * highlights, sharpness, saturation, warmth) to the shared GPU video pipeline with zero rebind.
     */
    fun updateVideoEdit(state: CameraUiState) {
        yuvVideoPipeline.updateVideoEdit(
            if (state.isYuvVideoActive) state.videoEdit else VideoEditParams.NEUTRAL
        )
    }

    /**
     * Lock-free live update for Camera Pro-style Top-Off Zoom crop, pan, and roll.
     * Applies directly inside CustomVideoPipeline GPU vertex shaders for both live preview
     * and recorded MP4 with zero Camera2 session restarts.
     */
    fun updateTopOffZoom(
        enabled: Boolean,
        zoomRatio: Float,
        panX: Float,
        panY: Float,
        rollDegrees: Float = 0f,
    ) {
        yuvVideoPipeline.updateTopOffZoom(
            enabled = enabled,
            zoomRatio = zoomRatio,
            panX = panX,
            panY = panY,
            rollDegrees = rollDegrees,
        )
    }

    private fun isPositionLockActiveForVideo(state: CameraUiState?): Boolean =
        state != null &&
            state.isVideoActive &&
            !state.isNativeSurfaceVideoActive &&
            !state.specialVideoEnabled &&
            !state.isFrontCamera &&
            state.topOffPositionLockActive

    /**
     * Toggles Camera Pro-style 3D-pose Position Lock directly inside the frame-synchronized
     * DualLensEisCoordinator -> EisLookaheadStabilizer pipeline.
     * Locks horizontal X, vertical Y, and roll onto a fixed 3D pose on both preview and MP4,
     * while pinning Camera2 hardware zoom at 1x and forcing OIS + HAL-EIS OFF.
     */
    fun setPositionLock(
        enabled: Boolean,
        cropZoom: Float = POSITION_LOCK_CROP_ZOOM,
    ): Boolean {
        val safeZoom = cropZoom.takeIf { it.isFinite() }?.coerceIn(1.35f, 10f) ?: POSITION_LOCK_CROP_ZOOM
        if (enabled) {
            val gyroStarted = gyroTracker.start()
            if (!gyroStarted) {
                yuvVideoPipeline.setPositionLockState(false, safeZoom)
                return false
            }
            yuvVideoPipeline.setPositionLockState(true, safeZoom)
            yuvVideoPipeline.updateEisEnabled(true, gyroTracker)
        } else {
            yuvVideoPipeline.setPositionLockState(false, safeZoom)
        }
        latestCameraUiState?.let { liveState ->
            val updated = liveState.copy(
                topOffPositionLockActive = enabled,
                topOffZoomFactor = safeZoom
            )
            latestCameraUiState = updated
            applyLiveControls(updated)
        }
        return true
    }

    /**
     * Returns Camera Pro-style display-space horizontal/vertical FOV and crop zoom for Position Lock.
     */
    fun getTopOffGyroPanOptics(zoomRatio: Float): TopOffGyroOptics {
        val safeZoom = zoomRatio.takeIf { it.isFinite() }?.coerceIn(1f, 20f) ?: POSITION_LOCK_CROP_ZOOM
        val state = latestCameraUiState
        val lens = if (state?.isFrontCamera == true) {
            null
        } else {
            activeNativeRearLens ?: resolveActiveRearLens(state?.selectedRearLensIndex ?: 0)
        }
        val cfg = latestYuvPreviewConfig
        val sensorCoordAspect = if (cfg != null && cfg.height > 0) {
            cfg.width.toFloat() / cfg.height.toFloat()
        } else {
            16f / 9f
        }
        val fov = if (lens != null && lens.focalLengthMm != null && lens.sensorWidthMm != null && lens.sensorHeightMm != null) {
            GyroPanFilterMath.fieldOfViewDegrees(
                activeSensorWidthMm = lens.sensorWidthMm,
                activeSensorHeightMm = lens.sensorHeightMm,
                sensorCoordinateAspectRatio = sensorCoordAspect,
                focalLengthMm = lens.focalLengthMm,
                sensorOrientationDegrees = lens.sensorOrientation,
            )
        } else null
        return TopOffGyroOptics(
            horizontalFovDegrees = fov?.horizontalDegrees ?: 60f,
            verticalFovDegrees = fov?.verticalDegrees ?: 45f,
            zoomRatio = safeZoom,
        )
    }

    /** Resolves a compatible rear 1× + 0.5× camera pair for Special Video multi-lens capture. */
    fun resolveSpecialVideoPair(isFrontCamera: Boolean): SpatialVideoPhysicalCameraPair? =
        SpatialVideoPhysicalCameraPairResolver.resolveFromDetectedLenses(
            selectedIsFront = isFrontCamera,
            allRearLenses = discoveryReport.allDiscoveredRearLenses.ifEmpty { discoveryReport.rearLenses },
        )

    /**
     * Temporarily releases active CameraX / native Camera2 sessions and waits for CameraService
     * to report the device available so Special Video never hits CAMERA_IN_USE crashes.
     */
    suspend fun pauseForExternalSession() {
        bindRequestGeneration++
        val nativeIdsToAwait = buildSet {
            activeNativeRearLens?.cameraId?.takeIf { it.isNotBlank() }?.let(::add)
        }
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val nativeReleased = if (nativeIdsToAwait.isNotEmpty() && (usingNativeCam2Session || specialCapture.isNativePhysicalSessionActive())) {
            CompletableDeferred<Unit>()
        } else null
        val pendingIds = nativeIdsToAwait.toMutableSet()
        val nativeCallback = nativeReleased?.let { deferred ->
            object : CameraManager.AvailabilityCallback() {
                override fun onCameraAvailable(cameraId: String) {
                    if (pendingIds.remove(cameraId) && pendingIds.isEmpty()) {
                        deferred.complete(Unit)
                    }
                }
            }
        }
        if (nativeCallback != null) {
            runCatching { manager.registerAvailabilityCallback(nativeCallback, Handler(Looper.getMainLooper())) }
        }
        try {
            runCatching {
                yuvImageAnalysis?.clearAnalyzer()
                portraitImageAnalysis?.clearAnalyzer()
                if (usingNativeCam2Session || specialCapture.isNativePhysicalSessionActive()) {
                    specialCapture.stopNativeYuvVideoSession()
                }
                usingNativeCam2Session = false
                activeNativeRearLens = null
                boundNativeSurfaceMode = null
                boundTimeLapseIntervalSec = null
            }
            if (nativeReleased != null) {
                withTimeoutOrNull(1200L) { nativeReleased.await() }
            }
        } finally {
            if (nativeCallback != null) {
                runCatching { manager.unregisterAvailabilityCallback(nativeCallback) }
            }
        }
        val provider = cameraProvider ?: return
        runCatching { unbindCameraXAndAwaitRelease(provider) }
        camera = null
    }

    /**
     * Pushes Portrait Face Beauty, bokeh strength, and bokeh style live to both the shared
     * YUV video pipeline and the GL preview shader without rebinding Camera2/CameraX.
     */
    fun updatePortraitEffects(state: CameraUiState) {
        val isPortraitVideo = state.activeMoreSubMode == MoreSubMode.PORTRAIT_VIDEO
        val beauty = if (state.isPortraitActive) state.settings.portraitFaceBeautyLevel.coerceIn(0f, 1f) else 0f
        val bokeh = if (state.isPortraitActive) state.portraitBlurLevel.coerceIn(0f, 1f) else 0f
        val style = state.activePortraitBokehStyle
        if (isPortraitVideo) {
            yuvVideoPipeline.updatePortraitEffects(
                beautyLevel = beauty,
                bokehLevel = bokeh,
                bokehStyle = style,
                portraitEngine = portraitAiEngine
            )
        }
        latestGlLutPreviewView?.let { glView ->
            if (state.isPortraitActive && !isPortraitVideo) {
                if (bokeh <= 0.05f) {
                    glView.clearPortraitMask()
                } else if (state.isFrontCamera) {
                    portraitAiEngine.warmUpAsync()
                } else {
                    depthAnythingV2Engine.warmUpAsync()
                }
                glView.updatePortraitEffects(
                    beautyLevel = beauty,
                    bokehLevel = bokeh,
                    trackedFaces = state.trackedFaces,
                    bokehStyle = style
                )
            }
        }
    }

    private fun buildYuvPreviewProcessingKey(state: CameraUiState): String = listOf(
        state.activeLogProfile.name,
        state.activeLutPreset?.id.orEmpty(),
        state.settings.proVideoLutEnabled,
        state.settings.proVideoLutIntensity,
        state.settings.proVideoMonitoringLut,
        state.settings.proVideoBakedLut,
        state.settings.proVideo10BitHevc
    ).joinToString("|")

    private fun resolveVerifiedVideoConfig(
        lens: DetectedLensInfo?,
        requestedRes: VideoResolution
    ): SupportedVideoConfig? {
        val configs = lens?.supportedVideoConfigs.orEmpty()
        // Never silently substitute a smaller/larger mode for the resolution explicitly selected.
        return configs.firstOrNull {
            it.resolution == requestedRes && it.verifiedYuvStream
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun buildCameraSelector(isFront: Boolean, rearLens: DetectedLensInfo?): CameraSelector {
        if (isFront) {
            val frontId = discoveryReport.frontLens?.cameraId
            return if (frontId != null) {
                CameraSelector.Builder()
                    .addCameraFilter(CameraFilter { infos ->
                        infos.filter { info ->
                            runCatching { Camera2CameraInfo.from(info).cameraId == frontId }.getOrDefault(false)
                        }.ifEmpty { infos }
                    })
                    .requireLensFacing(CameraSelector.LENS_FACING_FRONT)
                    .build()
            } else CameraSelector.DEFAULT_FRONT_CAMERA
        }

        // If a physical sub-camera is ALSO exposed as a standalone public ID, bind that exact sensor directly!
        val targetId = when {
            rearLens?.physicalId != null && rearLens.isStandalonePublic -> rearLens.physicalId
            rearLens != null -> rearLens.cameraId
            else -> null
        }

        Log.i(
            lensTag,
            "buildCameraSelector: targetPublicId='$targetId' lens=${rearLens?.identityKey} switch=${rearLens?.switchMethod}"
        )

        return if (targetId != null) {
            CameraSelector.Builder()
                .addCameraFilter(CameraFilter { infos ->
                    val matched = infos.filter { info ->
                        runCatching { Camera2CameraInfo.from(info).cameraId == targetId }.getOrDefault(false)
                    }
                    if (matched.isEmpty()) {
                        Log.w(lensTag, "CameraX did not expose ID '$targetId' in available camera list; keeping default")
                        infos
                    } else matched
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
        val supports4k = supportedConfigs.any { it.resolution == VideoResolution.RES_4K && it.verifiedYuvStream }
        val supports60 = supportedConfigs.any { it.supportedFps.contains(VideoFrameRate.FPS_60) && it.verifiedYuvStream }

        val realZoomMin = (zoomState?.minZoomRatio ?: 1.0f)
        val realZoomMax = (zoomState?.maxZoomRatio ?: 10.0f)

        // Strict hardware-based ultra-wide / tele detection from real verified metadata (never guessed)
        val hasUltra = discoveryReport.rearLenses.any {
            it.lensType == LensType.ULTRA_WIDE && it.discoveryConfidence == DiscoveryConfidence.HIGH_METADATA
        }
        val hasTele = discoveryReport.rearLenses.any {
            it.lensType == LensType.TELEPHOTO && it.discoveryConfidence == DiscoveryConfidence.HIGH_METADATA
        }

        val mainEqPhoto = mainRearZoomEquivalent(isVideo = false)
        val rearOptions = discoveryReport.rearLenses.mapIndexed { idx, lens ->
            RearLensUiOption(
                index = idx,
                cameraId = lens.cameraId,
                physicalId = lens.physicalId,
                label = lens.label,
                zoomEquivalent = lens.zoomEquivalent,
                isUltraWide = lens.lensType == LensType.ULTRA_WIDE,
                isTelephoto = lens.lensType == LensType.TELEPHOTO,
                switchMethodLabel = lens.switchMethod.name,
                accessNote = lens.accessNote,
                maxZoomRatio = if (lens.lensType == LensType.ULTRA_WIDE &&
                    lens.switchMethod != LensSwitchMethod.LOGICAL_ZOOM_RATIO
                ) {
                    ultraWideMaxLocalZoom(
                        ultraWideEquivalent = lens.zoomEquivalent,
                        hardwareMaxZoom = lens.zoomRatioRange?.upper?.coerceAtLeast(1.0f) ?: 10.0f,
                        mainEquivalent = mainEqPhoto
                    )
                } else {
                    lens.zoomRatioRange?.upper?.coerceAtLeast(1.0f) ?: 10.0f
                }
            )
        }

        val rearLabels = buildList {
            rearOptions.forEach { opt -> add(opt.label) }
            if (none { it == "1×" }) add("1×")
            if (realZoomMax >= 2.0f && none { it == "2" }) add("2")
        }

        val bestMaxJpeg = targetLens?.maxResJpegSize ?: targetLens?.maxJpegSize
        val maxJpegLabel = bestMaxJpeg?.let {
            val mp = (it.width.toLong() * it.height.toLong()) / 1_000_000.0
            String.format(Locale.US, "%d×%d (%.1f MP)", it.width, it.height, mp)
        }

        return CameraHardwareCaps(
            sensorName = if (isFront) "Front Camera (ID $camId)" else when (targetLens?.lensType) {
                LensType.ULTRA_WIDE -> "Ultra-Wide (ID ${targetLens.physicalId ?: camId})"
                LensType.TELEPHOTO -> "Telephoto (ID ${targetLens.physicalId ?: camId})"
                else -> "Main Wide (ID $camId)"
            },
            activeCameraId = camId,
            activePhysicalId = targetLens?.physicalId,
            activePhysicalIdVerified = activePhysicalIdVerified,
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
            supportsGyroEis = gyroTracker.isAvailable,
            supportsOis = targetLens?.supportsOis == true,
            ultraHighResSupported = targetLens?.supportsUltraHighResSensor == true,
            maxJpegLabel = maxJpegLabel,
            supports4kVideo = supports4k,
            supports60fps = supports60,
            supportedVideoResolutions = resList,
            supportedFpsByRes = fpsMap,
            availableLensCount = discoveryReport.rearLenses.size + if (discoveryReport.frontLens != null) 1 else 0,
            rearLensLabels = rearLabels,
            rearLensOptions = rearOptions,
            auxiliaryNote = discoveryReport.inaccessibleNote,
            publicCameraIds = discoveryReport.allPublicCameraIds,
            logicalPhysicalMap = discoveryReport.logicalMultiCamPhysicalIds,
            apertureLabel = String.format(Locale.US, "f/%.1f", targetLens?.aperture ?: 1.8f),
            availableApertures = targetLens?.availableApertures.orEmpty(),
            focalLengthMm = targetLens?.focalLength35mmEquiv?.let { "$it mm" } ?: "Unknown",
            lastVideoPipelineStatus = lastVideoPipelineStatus,
            lastPhotoCaptureInfo = lastPhotoCaptureInfo,
            videoColorCaps = targetLens?.videoColorCaps ?: VideoColorCapabilityProbe.probe(null),
            activeLensRoute = activeLensRouteLabel,
            physicalIdErrors = discoveryReport.physicalIdErrors,
            lastLensSwitchError = lastLensSwitchError,
            lastYuvStageLabel = lastYuvStageLabel,
            requestedVsActualVideoSummary = requestedVsActualVideoSummary
        ).let { enrichCapsForActiveMode(it, targetLens, latestCameraUiState) }
    }

    private fun queryHardwareCapsNative(activeRear: DetectedLensInfo): CameraHardwareCaps {
        val supportedConfigs = activeRear.supportedVideoConfigs
        val resList = supportedConfigs.map { it.resolution }.ifEmpty {
            listOf(VideoResolution.RES_720P, VideoResolution.RES_1080P)
        }
        val fpsMap = supportedConfigs.associate { it.resolution to it.supportedFps }
        val supports4k = supportedConfigs.any { it.resolution == VideoResolution.RES_4K && it.verifiedYuvStream }
        val supports60 = supportedConfigs.any { it.supportedFps.contains(VideoFrameRate.FPS_60) && it.verifiedYuvStream }

        val hasUltra = discoveryReport.rearLenses.any {
            it.lensType == LensType.ULTRA_WIDE && it.discoveryConfidence == DiscoveryConfidence.HIGH_METADATA
        }
        val hasTele = discoveryReport.rearLenses.any {
            it.lensType == LensType.TELEPHOTO && it.discoveryConfidence == DiscoveryConfidence.HIGH_METADATA
        }
        val mainEqNative = mainRearZoomEquivalent(isVideo = false)
        val rearOptions = discoveryReport.rearLenses.mapIndexed { idx, lens ->
            RearLensUiOption(
                index = idx,
                cameraId = lens.cameraId,
                physicalId = lens.physicalId,
                label = lens.label,
                zoomEquivalent = lens.zoomEquivalent,
                isUltraWide = lens.lensType == LensType.ULTRA_WIDE,
                isTelephoto = lens.lensType == LensType.TELEPHOTO,
                switchMethodLabel = lens.switchMethod.name,
                accessNote = lens.accessNote,
                maxZoomRatio = if (lens.lensType == LensType.ULTRA_WIDE &&
                    lens.switchMethod != LensSwitchMethod.LOGICAL_ZOOM_RATIO
                ) {
                    ultraWideMaxLocalZoom(
                        ultraWideEquivalent = lens.zoomEquivalent,
                        hardwareMaxZoom = lens.zoomRatioRange?.upper?.coerceAtLeast(1.0f) ?: 10.0f,
                        mainEquivalent = mainEqNative
                    )
                } else {
                    lens.zoomRatioRange?.upper?.coerceAtLeast(1.0f) ?: 10.0f
                }
            )
        }
        val bestMaxJpeg = activeRear.maxResJpegSize ?: activeRear.maxJpegSize
        val maxJpegLabel = bestMaxJpeg?.let {
            val mp = (it.width.toLong() * it.height.toLong()) / 1_000_000.0
            String.format(Locale.US, "%d×%d (%.1f MP)", it.width, it.height, mp)
        }
        return CameraHardwareCaps(
            sensorName = when (activeRear.lensType) {
                LensType.ULTRA_WIDE -> "Ultra-Wide (ID ${activeRear.physicalId ?: activeRear.cameraId})"
                LensType.TELEPHOTO -> "Telephoto (ID ${activeRear.physicalId ?: activeRear.cameraId})"
                else -> "Rear Lens (${activeRear.physicalId ?: activeRear.cameraId})"
            },
            activeCameraId = activeRear.cameraId,
            activePhysicalId = activeRear.physicalId,
            activePhysicalIdVerified = activePhysicalIdVerified,
            minZoom = 1.0f,
            maxZoom = activeRear.zoomRatioRange?.upper ?: 4.0f,
            hasUltraWide = hasUltra,
            hasTelephoto = hasTele,
            hasFlash = activeRear.hasFlash,
            isoMin = activeRear.isoRange.lower,
            isoMax = activeRear.isoRange.upper,
            minExposureTimeNs = activeRear.exposureTimeRangeNs.lower,
            maxExposureTimeNs = activeRear.exposureTimeRangeNs.upper,
            minFocusDistance = activeRear.minFocusDistance,
            supportsManualSensor = activeRear.supportsManualSensor,
            supportsManualFocus = activeRear.supportsManualFocus,
            supportsRawSensor = activeRear.supportsRawSensor,
            supportsSustainedRawVideo = activeRear.supportsSustainedRawVideo,
            supportsVideoStabilization = activeRear.supportsVideoStabilization,
            supportsGyroEis = gyroTracker.isAvailable,
            supportsOis = activeRear.supportsOis,
            ultraHighResSupported = activeRear.supportsUltraHighResSensor,
            maxJpegLabel = maxJpegLabel,
            supports4kVideo = supports4k,
            supports60fps = supports60,
            supportedVideoResolutions = resList,
            supportedFpsByRes = fpsMap,
            availableLensCount = discoveryReport.rearLenses.size + if (discoveryReport.frontLens != null) 1 else 0,
            rearLensLabels = rearOptions.map { it.label }.ifEmpty { listOf("1×") },
            rearLensOptions = rearOptions,
            auxiliaryNote = activeRear.accessNote ?: discoveryReport.inaccessibleNote,
            publicCameraIds = discoveryReport.allPublicCameraIds,
            logicalPhysicalMap = discoveryReport.logicalMultiCamPhysicalIds,
            apertureLabel = String.format(Locale.US, "f/%.1f", activeRear.aperture),
            availableApertures = activeRear.availableApertures,
            focalLengthMm = activeRear.focalLength35mmEquiv?.let { "$it mm" } ?: "Unknown",
            lastVideoPipelineStatus = lastVideoPipelineStatus,
            lastPhotoCaptureInfo = lastPhotoCaptureInfo,
            videoColorCaps = activeRear.videoColorCaps,
            activeLensRoute = activeLensRouteLabel,
            physicalIdErrors = discoveryReport.physicalIdErrors,
            lastLensSwitchError = lastLensSwitchError,
            lastYuvStageLabel = lastYuvStageLabel,
            requestedVsActualVideoSummary = requestedVsActualVideoSummary
        ).let { enrichCapsForActiveMode(it, activeRear, latestCameraUiState) }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun applyLiveControls(state: CameraUiState) {
        // Compose can publish the new lens selection a frame before the previous camera is
        // released. Never apply the destination lens's local zoom/controls to the old sensor.
        val requestedLens = if (state.isFrontCamera) {
            discoveryReport.frontLens
        } else {
            resolveActiveRearLens(state.selectedRearLensIndex)
        }
        val requestedLensKey = if (state.isFrontCamera) {
            "front_${requestedLens?.identityKey ?: "1"}"
        } else {
            "rear_${requestedLens?.identityKey ?: "0"}"
        }
        if (boundLensKey.isNotBlank() && requestedLensKey != boundLensKey) {
            Log.d(lensTag, "Skip live controls during lens handoff: requested=$requestedLensKey bound=$boundLensKey")
            return
        }

        if (nativeVideoRecorder.isActive) {
            val evStep = state.hardwareCaps.evStep.takeIf { it > 0f } ?: 0.33f
            val evIdx = (effectiveEvValue(state) / evStep).roundToInt()
                .coerceIn(state.hardwareCaps.evMinIndex, state.hardwareCaps.evMaxIndex)
            lastAppliedEvIdx = evIdx
            val torchOn = state.flashMode == FlashMode.ALWAYS_ON ||
                (state.isVideoActive && state.flashMode == FlashMode.ON)
            nativeVideoRecorder.applyControls(evIdx, torchOn, state.zoomRatio)
            return
        }

        val posLockActive = isPositionLockActiveForVideo(state)
        if (state.isVideoActive) {
            yuvVideoPipeline.setPositionLockState(posLockActive, state.topOffZoomFactor)
        }

        if (usingNativeCam2Session) {
            // The Photo handoff already submitted these exact controls on Dispatchers.IO.
            // Consume this one state-driven callback rather than replacing the same repeating
            // request again on the UI thread.
            if (!state.isVideoActive && skipNextPhotoNativeLiveControls) {
                skipNextPhotoNativeLiveControls = false
                lastAppliedZoomRatio = state.zoomRatio
                return
            }
            if (state.isVideoActive && skipNextVideoNativeLiveControls) {
                skipNextVideoNativeLiveControls = false
                val z = if (posLockActive) 1.0f else state.zoomRatio
                lastAppliedZoomRatio = z
                yuvVideoPipeline.updateEisZoomRatio(z)
                return
            }
            val evStep = state.hardwareCaps.evStep.takeIf { it > 0f } ?: 0.33f
            val evIdx = (effectiveEvValue(state) / evStep).roundToInt()
                .coerceIn(state.hardwareCaps.evMinIndex, state.hardwareCaps.evMaxIndex)
            lastAppliedEvIdx = evIdx
            val torchOn = state.flashMode == FlashMode.ALWAYS_ON ||
                (state.isVideoActive && state.flashMode == FlashMode.ON)
            // Never let a stale state.zoomRatio (e.g. 1.0f) overwrite an active unified zoom transition.
            val effectiveZoomRatio = if (posLockActive) {
                1.0f
            } else if (isUnifiedZoomAnimating &&
                lastAppliedZoomLensKey == requestedLensKey &&
                lastAppliedZoomRatio != null
            ) {
                lastAppliedZoomRatio!!
            } else {
                state.zoomRatio
            }
            val eisPlusActive = if (state.isVideoActive) {
                yuvVideoPipeline.updateEisZoomRatio(effectiveZoomRatio)
                if (state.settings.videoStabilization || posLockActive) {
                    val active = gyroTracker.start()
                    yuvVideoPipeline.updateEisEnabled(active, gyroTracker)
                    active
                } else {
                    gyroTracker.stop()
                    yuvVideoPipeline.updateEisEnabled(false, gyroTracker)
                    false
                }
            } else {
                false
            }
            if (specialCapture.applyNativeControls(
                    evIndex = evIdx,
                    torchOn = torchOn,
                    zoomRatio = effectiveZoomRatio,
                    videoStabilizationEnabled = state.isVideoActive && !posLockActive && state.settings.videoStabilization,
                    eisPlusActive = eisPlusActive
                )
            ) {
                lastAppliedZoomRatio = effectiveZoomRatio
            } else {
                lastAppliedZoomRatio = null
            }
            return
        }

        val cam = camera ?: return
        val caps = state.hardwareCaps

        val liveZoomRange = cam.cameraInfo.zoomState.value
        val minZ = liveZoomRange?.minZoomRatio ?: caps.minZoom
        val maxZ = liveZoomRange?.maxZoomRatio ?: caps.maxZoom
        val targetZoom = if (posLockActive) 1.0f else state.zoomRatio.coerceIn(minZ, maxZ.coerceAtLeast(minZ))
        dispatchLiveZoom(targetZoom)

        imageCapture?.flashMode = mapImageFlashMode(state.flashMode)
        if (cam.cameraInfo.hasFlashUnit()) {
            val torchOn = state.flashMode == FlashMode.ALWAYS_ON ||
                (state.isVideoActive && state.flashMode == FlashMode.ON)
            runCatching { cam.cameraControl.enableTorch(torchOn) }
        }

        val evState = cam.cameraInfo.exposureState
        if (evState.isExposureCompensationSupported) {
            val step = evState.exposureCompensationStep.toFloat().takeIf { it > 0f } ?: 0.33f
            val idx = (effectiveEvValue(state) / step).roundToInt()
                .coerceIn(evState.exposureCompensationRange.lower, evState.exposureCompensationRange.upper)
            lastAppliedEvIdx = idx
            runCatching { cam.cameraControl.setExposureCompensationIndex(idx) }
        }

        val c2Control = runCatching { Camera2CameraControl.from(cam.cameraControl) }.getOrNull() ?: return
        val builder = CaptureRequestOptions.Builder()

        val eisPlusActive = if (state.isVideoActive) {
            yuvVideoPipeline.updateEisZoomRatio(targetZoom)
            if (state.settings.videoStabilization || posLockActive) {
                val gyroActive = gyroTracker.start()
                yuvVideoPipeline.updateEisEnabled(gyroActive, gyroTracker)
                gyroActive
            } else {
                gyroTracker.stop()
                yuvVideoPipeline.updateEisEnabled(false, gyroTracker)
                false
            }
        } else {
            false
        }
        val stabDecision = VideoStabilizationCoordinator.resolve(
            isVideoMode = state.isVideoActive,
            userStabilizationEnabled = state.settings.videoStabilization || posLockActive,
            gyroEisActive = eisPlusActive,
            supportsHalEis = !posLockActive && caps.supportsVideoStabilization,
            supportsOis = caps.supportsOis
        )
        if (state.isVideoActive) {
            builder.setCaptureRequestOption(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                stabDecision.halVideoStabMode
            )
            stabDecision.oisMode?.let { oisMode ->
                builder.setCaptureRequestOption(
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                    oisMode
                )
            }
            Log.i(
                "[EIS+]",
                "CameraX video request eisPlus=$eisPlusActive " +
                    "halEis=${VideoStabilizationCoordinator.formatVideoStabMode(stabDecision.halVideoStabMode)} " +
                    "ois=${VideoStabilizationCoordinator.formatOisMode(stabDecision.oisMode)}"
            )
        }

        when {
            state.activeMoreSubMode == MoreSubMode.MACRO && caps.supportsManualFocus -> {
                builder.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                builder.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, caps.minFocusDistance * 0.85f)
            }
            state.isMasterMode -> {
                // Separate natural MASTER pipeline: minimal sharpening/NR, zero aggressive computational HDR
                builder.setCaptureRequestOption(
                    CaptureRequest.CONTROL_SCENE_MODE,
                    CaptureRequest.CONTROL_SCENE_MODE_DISABLED
                )
                builder.setCaptureRequestOption(
                    CaptureRequest.NOISE_REDUCTION_MODE,
                    CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL
                )
                builder.setCaptureRequestOption(
                    CaptureRequest.EDGE_MODE,
                    CaptureRequest.EDGE_MODE_OFF
                )

                val isManualMode = state.activeMasterControlMode == MasterControlMode.MANUAL
                if (isManualMode && (!state.isoAuto || !state.shutterAuto) && caps.supportsManualSensor) {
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

                if (isManualMode && caps.availableApertures.size > 1 && !state.apertureAuto && state.apertureValue != null) {
                    val nearestAperture = caps.availableApertures.minByOrNull { kotlin.math.abs(it - state.apertureValue) }
                    if (nearestAperture != null) {
                        builder.setCaptureRequestOption(CaptureRequest.LENS_APERTURE, nearestAperture)
                    }
                }

                if (isManualMode && !state.focusAuto && caps.supportsManualFocus) {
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

                if (isManualMode && !state.wbAuto) {
                    builder.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
                    builder.setCaptureRequestOption(
                        CaptureRequest.COLOR_CORRECTION_MODE,
                        CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX
                    )
                    builder.setCaptureRequestOption(
                        CaptureRequest.COLOR_CORRECTION_TRANSFORM,
                        resolveManualColorTransform()
                    )
                    builder.setCaptureRequestOption(
                        CaptureRequest.COLOR_CORRECTION_GAINS,
                        kelvinToRggbGains(state.wbKelvin)
                    )
                } else {
                    builder.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                }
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
                        CaptureRequest.COLOR_CORRECTION_TRANSFORM,
                        resolveManualColorTransform()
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

        if (state.isVideoActive) {
            val fps = state.videoFrameRate.value
            val activeLens = if (state.isFrontCamera) {
                discoveryReport.frontLens
            } else {
                resolveActiveRearLens(state.selectedRearLensIndex)
            }
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val aeRanges = activeLens?.let { l ->
                val lookupId = l.physicalId ?: l.cameraId
                runCatching {
                    cm.getCameraCharacteristics(lookupId)
                        .get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                }.getOrNull() ?: runCatching {
                    cm.getCameraCharacteristics(l.cameraId)
                        .get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                }.getOrNull()
            }
            val selectedRange = AeFpsRangeSelector.selectAndroidRange(aeRanges, fps)
                ?: Range(fps, fps)
            builder.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, selectedRange)
            builder.setCaptureRequestOption(
                CaptureRequest.CONTROL_CAPTURE_INTENT,
                CaptureRequest.CONTROL_CAPTURE_INTENT_VIDEO_RECORD
            )
            builder.setCaptureRequestOption(
                CaptureRequest.CONTROL_AE_ANTIBANDING_MODE,
                CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO
            )
            val lensChars = activeLens?.let { l ->
                val lookupId = l.physicalId ?: l.cameraId
                runCatching { cm.getCameraCharacteristics(lookupId) }.getOrNull()
                    ?: runCatching { cm.getCameraCharacteristics(l.cameraId) }.getOrNull()
            }
            val isHighResVideo = state.videoResolution == VideoResolution.RES_4K
            AeFpsRangeSelector.chooseBestVideoNoiseReductionMode(
                lensChars?.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES),
                targetFps = fps,
                isHighRes = isHighResVideo
            )?.let { builder.setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, it) }
            AeFpsRangeSelector.chooseBestVideoEdgeMode(
                lensChars?.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
            )?.let { builder.setCaptureRequestOption(CaptureRequest.EDGE_MODE, it) }
            val hwLevel = lensChars?.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
            val supportsManualCc = hwLevel == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL ||
                hwLevel == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3
            AeFpsRangeSelector.chooseBestVideoColorCorrectionMode(
                if (supportsManualCc) {
                    intArrayOf(
                        CaptureRequest.COLOR_CORRECTION_MODE_HIGH_QUALITY,
                        CaptureRequest.COLOR_CORRECTION_MODE_FAST
                    )
                } else {
                    intArrayOf(CaptureRequest.COLOR_CORRECTION_MODE_FAST)
                },
                targetFps = fps
            )?.let { builder.setCaptureRequestOption(CaptureRequest.COLOR_CORRECTION_MODE, it) }
            AeFpsRangeSelector.chooseBestVideoTonemapMode(
                lensChars?.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES),
                targetFps = fps
            )?.let { builder.setCaptureRequestOption(CaptureRequest.TONEMAP_MODE, it) }
            AeFpsRangeSelector.chooseBestVideoShadingMode(
                lensChars?.get(CameraCharacteristics.SHADING_AVAILABLE_MODES),
                targetFps = fps
            )?.let { builder.setCaptureRequestOption(CaptureRequest.SHADING_MODE, it) }
        }

        runCatching { c2Control.setCaptureRequestOptions(builder.build()) }
    }

    fun focusAt(previewView: PreviewView, x: Float, y: Float, activeView: android.view.View? = null) {
        val currentState = latestCameraUiState
        if (currentState != null &&
            currentState.isPortraitActive &&
            !currentState.isFrontCamera &&
            currentState.activeMoreSubMode != MoreSubMode.PORTRAIT_VIDEO
        ) {
            val fw = activeView?.width?.takeIf { it > 0 } ?: previewView.width
            val fh = activeView?.height?.takeIf { it > 0 } ?: previewView.height
            if (fw > 0 && fh > 0) {
                depthAnythingV2Engine.setFocusPoint(
                    (x / fw.toFloat()).coerceIn(0f, 1f),
                    (y / fh.toFloat()).coerceIn(0f, 1f)
                )
            }
        }
        if (usingNativeCam2Session) {
            val yuvView = latestYuvPreviewView
            val width = activeView?.width?.takeIf { it > 0 }
                ?: yuvView?.width?.takeIf { it > 0 }
                ?: previewView.width
            val height = activeView?.height?.takeIf { it > 0 }
                ?: yuvView?.height?.takeIf { it > 0 }
                ?: previewView.height
            if (width > 0 && height > 0) {
                val displayRotation = rotationEnumToDegrees(
                    activeView?.display?.rotation ?: yuvView?.display?.rotation ?: previewView.display?.rotation ?: Surface.ROTATION_0
                )
                val state = latestCameraUiState
                if (specialCapture.focusAt(
                        normalizedX = (x / width.toFloat()).coerceIn(0f, 1f),
                        normalizedY = (y / height.toFloat()).coerceIn(0f, 1f),
                        displayRotationDegrees = displayRotation,
                        zoomRatio = state?.zoomRatio ?: 1.0f
                    )
                ) return
            }
        }
        val cam = camera ?: return
        val factory = if (activeView != null && activeView.width > 0 && activeView.height > 0) {
            androidx.camera.core.SurfaceOrientedMeteringPointFactory(
                activeView.width.toFloat(),
                activeView.height.toFloat()
            )
        } else {
            previewView.meteringPointFactory
        }
        val point = factory.createPoint(x, y)
        val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
            .setAutoCancelDuration(3, TimeUnit.SECONDS)
            .build()
        runCatching { cam.cameraControl.startFocusAndMetering(action) }
    }

    private fun playShutterSuccessSound(soundEnabled: Boolean) {
        if (!soundEnabled) return
        if (audioManager.ringerMode == AudioManager.RINGER_MODE_SILENT) return
        runCatching { mediaActionSound?.play(MediaActionSound.SHUTTER_CLICK) }
    }

    /**
     * Captures a normal still from a hidden/probed Camera2 lens through a dedicated
     * JPEG-only session. The preview+JPEG stream combination is not supported by every
     * OEM HAL, so the live preview device is closed before the single-output still session.
     * The selected lens preview is rebound afterwards, including on capture failure.
     */
    private fun captureNativeLensPhoto(
        state: CameraUiState,
        onProcessingChanged: (Boolean) -> Unit,
        onProcessingStatus: ((Boolean, String?) -> Unit)? = null,
        onSaved: (Uri, String) -> Unit,
        onError: (String) -> Unit
    ) {
        if (isCapturingHiRes || isCapturingAiZoom) return
        val lens = activeNativeRearLens ?: resolveActiveRearLens(state.selectedRearLensIndex)
        if (lens == null) {
            onError("No active native Camera2 lens for still capture")
            return
        }
        if (_instantPhotoPreviewActive.value && specialCapture.isNativePhysicalSessionActive()) {
            val evStep = state.hardwareCaps.evStep.takeIf { it > 0f } ?: 0.33f
            val evIndex = (state.evValue / evStep).roundToInt()
                .coerceIn(state.hardwareCaps.evMinIndex, state.hardwareCaps.evMaxIndex)
            val displayRotation = rotationEnumToDegrees(
                latestPreviewView?.display?.rotation ?: Surface.ROTATION_0
            )
            isCapturingHiRes = true
            onProcessingChanged(true)
            specialCapture.capturePhotoFromActiveNativeSession(
                flashMode = state.flashMode,
                evIndex = evIndex,
                displayRotationDegrees = displayRotation,
                zoomRatio = state.zoomRatio
            ) { result ->
                scope.launch {
                    result.onSuccess { uri ->
                        val size = lens.maxJpegSize
                        val width = size?.width ?: 0
                        val height = size?.height ?: 0
                        val wantsPortrait = state.primaryMode == PrimaryMode.PORTRAIT &&
                            (state.portraitBlurLevel > 0.05f || state.settings.portraitFaceBeautyLevel > 0.01f)
                        val aiZoomRatio = effectiveDigitalZoomForAiEnhance(state)
                        val wantsAiZoom = state.primaryMode == PrimaryMode.PHOTO &&
                            state.settings.aiZoomEnhanceEnabled &&
                            RealEsrganZoomMath.isEligibleZoom(aiZoomRatio)
                        val toast = when {
                            wantsPortrait -> postProcessSavedPortraitUri(uri, state)
                                ?: "Saved original (portrait blur unavailable)"
                            wantsAiZoom -> enhanceSavedPhotoUriIfEligible(
                                uri = uri,
                                digitalZoomRatio = aiZoomRatio,
                                onProcessingStatus = onProcessingStatus
                            ) ?: "Photo saved"
                            width > 0 && height > 0 -> "Photo saved · ${width}×${height}"
                            else -> "Photo saved"
                        }
                        val finalDims = if (wantsAiZoom) readSavedJpegBounds(uri) else (if (width > 0 && height > 0) width to height else null)
                        if (finalDims != null) {
                            val mp = (finalDims.first.toLong() * finalDims.second.toLong()) / 1_000_000.0
                            lastPhotoCaptureInfo = "Camera2 ${lens.physicalId ?: lens.cameraId} · ${finalDims.first}×${finalDims.second} (${String.format(Locale.US, "%.1f", mp)} MP)"
                        }
                        playShutterSuccessSound(state.settings.shutterSound)
                        onSaved(uri, toast)
                    }.onFailure { error ->
                        Log.e(lensTag, "Warm-session JPEG capture failed for ${lens.identityKey}", error)
                        onError(error.localizedMessage ?: "Camera2 still capture failed")
                    }
                    isCapturingHiRes = false
                    onProcessingChanged(false)
                }
            }
            return
        }
        val evStep = state.hardwareCaps.evStep.takeIf { it > 0f } ?: 0.33f
        val evIndex = (state.evValue / evStep).roundToInt()
            .coerceIn(state.hardwareCaps.evMinIndex, state.hardwareCaps.evMaxIndex)
        val displayRotation = rotationEnumToDegrees(
            latestPreviewView?.display?.rotation ?: Surface.ROTATION_0
        )

        isCapturingHiRes = true
        onProcessingChanged(true)
        scope.launch {
            try {
                // A camera ID cannot be opened by a second CameraDevice while the preview
                // device is active. Release preview and configure a one-JPEG-output session.
                specialCapture.stopNativeYuvVideoSession()
                releaseTempNativeSurface()
                usingNativeCam2Session = false
                activeNativeRearLens = null
                activePhysicalIdVerified = null

                val result = specialCapture.captureHiResPhoto(
                    lens = lens,
                    flashMode = state.flashMode,
                    evIndex = evIndex,
                    zoomRatio = state.zoomRatio,
                    displayRotationDegrees = displayRotation,
                    useMaximumResolution = false,
                    filePrefix = "IMG_"
                )
                result.onSuccess { photo ->
                    val width = photo.savedWidth
                    val height = photo.savedHeight
                    val wantsPortrait = state.primaryMode == PrimaryMode.PORTRAIT &&
                        (state.portraitBlurLevel > 0.05f || state.settings.portraitFaceBeautyLevel > 0.01f)
                    val aiZoomRatio = effectiveDigitalZoomForAiEnhance(state)
                    val wantsAiZoom = state.primaryMode == PrimaryMode.PHOTO &&
                        state.settings.aiZoomEnhanceEnabled &&
                        RealEsrganZoomMath.isEligibleZoom(aiZoomRatio)
                    val toast = when {
                        wantsPortrait -> postProcessSavedPortraitUri(photo.uri, state)
                            ?: "Saved original (portrait blur unavailable)"
                        wantsAiZoom -> enhanceSavedPhotoUriIfEligible(
                            uri = photo.uri,
                            digitalZoomRatio = aiZoomRatio,
                            onProcessingStatus = onProcessingStatus
                        ) ?: "Photo saved · ${width}×${height}"
                        else -> "Photo saved · ${width}×${height}"
                    }
                    val finalDims = if (wantsAiZoom) readSavedJpegBounds(photo.uri) ?: (width to height) else (width to height)
                    val mp = (finalDims.first.toLong() * finalDims.second.toLong()) / 1_000_000.0
                    lastPhotoCaptureInfo = "Camera2 ${lens.physicalId ?: lens.cameraId} · ${finalDims.first}×${finalDims.second} (${String.format(Locale.US, "%.1f", mp)} MP)"
                    playShutterSuccessSound(state.settings.shutterSound)
                    onSaved(photo.uri, toast)
                }.onFailure { error ->
                    Log.e(lensTag, "Dedicated JPEG-only still capture failed for ${lens.identityKey}", error)
                    onError(error.localizedMessage ?: "Native Camera2 photo capture failed")
                }
            } finally {
                isCapturingHiRes = false
                onProcessingChanged(false)
                val owner = latestLifecycleOwner
                val previewView = latestPreviewView
                val capsCallback = onCapsCallback
                if (owner != null && previewView != null && capsCallback != null) {
                    bindCamera(
                        lifecycleOwner = owner,
                        previewView = previewView,
                        state = state,
                        onCapsDiscovered = capsCallback,
                        onError = { error ->
                            Log.e(lensTag, "Failed restoring selected lens after photo capture: $error")
                        },
                        glLutPreviewView = latestGlLutPreviewView,
                        onFacesDetected = onFacesDetectedCallback
                    )
                }
            }
        }
    }

    fun captureForActiveMode(
        state: CameraUiState,
        onProcessingChanged: (Boolean) -> Unit,
        onSaved: (Uri, String) -> Unit,
        onError: (String) -> Unit,
        onProcessingStatus: ((Boolean, String?) -> Unit)? = null,
        onPanoProgress: ((Int, Bitmap?) -> Unit)? = null
    ) {
        if (state.isMasterMode) {
            captureMasterPhoto(state, onProcessingChanged, onSaved, onError)
            return
        }

        if (state.activeMoreSubMode == MoreSubMode.HI_RES) {
            if (state.settings.hiResMultiFrameEnabled) {
                captureMultiFrame50Mp(state, onProcessingChanged, onProcessingStatus, onSaved, onError)
            } else {
                captureTrueHiRes(state, onProcessingChanged, onSaved, onError)
            }
            return
        }

        if (usingNativeCam2Session && specialCapture.isNativePhysicalSessionActive()) {
            captureNativeLensPhoto(
                state = state,
                onProcessingChanged = onProcessingChanged,
                onProcessingStatus = onProcessingStatus,
                onSaved = onSaved,
                onError = onError
            )
            return
        }

        val cap = imageCapture ?: run {
            onError("Camera not ready")
            return
        }

        when {
            state.activeMoreSubMode == MoreSubMode.NIGHT -> {
                captureNightBurst(cap, state, onProcessingChanged, onProcessingStatus, onSaved, onError)
            }
            state.primaryMode == PrimaryMode.PORTRAIT && (state.portraitBlurLevel > 0.05f || state.settings.portraitFaceBeautyLevel > 0.01f) -> {
                capturePortraitWithExif(
                    cap = cap,
                    state = state,
                    onProcessingChanged = onProcessingChanged,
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
                capturePanoramaStep(cap, state, onProcessingChanged, onSaved, onError, onPanoProgress)
            }
            state.primaryMode == PrimaryMode.PHOTO &&
                state.settings.aiZoomEnhanceEnabled &&
                RealEsrganZoomMath.isEligibleZoom(effectiveDigitalZoomForAiEnhance(state)) -> {
                captureAiZoomEnhancedPhoto(
                    cap = cap,
                    state = state,
                    digitalZoomRatio = effectiveDigitalZoomForAiEnhance(state),
                    onProcessingChanged = onProcessingChanged,
                    onProcessingStatus = onProcessingStatus,
                    onSaved = onSaved,
                    onError = onError
                )
            }
            else -> {
                takeStandardPhoto(cap, state, onSaved, onError)
            }
        }
    }

    /**
     * Dedicated MASTER capture path completely separate from standard Photo mode.
     * Supports genuine `RAW_SENSOR` -> Adobe DNG via [DngCreator] and minimally processed natural JPEG
     * with the selected [MasterStylePreset].
     */
    private fun captureMasterPhoto(
        state: CameraUiState,
        onProcessingChanged: (Boolean) -> Unit,
        onSaved: (Uri, String) -> Unit,
        onError: (String) -> Unit
    ) {
        if (isCapturingHiRes) return
        val lens = if (state.isFrontCamera) discoveryReport.frontLens else resolveActiveRearLens(state.selectedRearLensIndex)
        if (lens == null) {
            onError("No active camera available for MASTER capture")
            return
        }

        val evStep = state.hardwareCaps.evStep.takeIf { it > 0f } ?: 0.33f
        val evIndex = (state.evValue / evStep).roundToInt()
            .coerceIn(state.hardwareCaps.evMinIndex, state.hardwareCaps.evMaxIndex)
        val displayRotDeg = rotationEnumToDegrees(latestPreviewView?.display?.rotation ?: Surface.ROTATION_0)
        val isManual = state.activeMasterControlMode == MasterControlMode.MANUAL

        val params = MasterCaptureParams(
            controlMode = state.activeMasterControlMode,
            format = state.activeMasterFormat,
            style = state.activeMasterStyle,
            flashMode = state.flashMode,
            evIndex = evIndex,
            zoomRatio = state.zoomRatio,
            isoAuto = !isManual || state.isoAuto,
            isoValue = state.isoValue.coerceIn(state.hardwareCaps.isoMin, state.hardwareCaps.isoMax),
            shutterAuto = !isManual || state.shutterAuto,
            shutterSpeedDenom = state.shutterSpeedDenom.coerceAtLeast(1),
            focusAuto = !isManual || state.focusAuto,
            focusValue = state.focusValue.coerceIn(0f, 1f),
            wbAuto = !isManual || state.wbAuto,
            wbKelvin = state.wbKelvin,
            manualWbGains = if (isManual && !state.wbAuto) kelvinToRggbGains(state.wbKelvin) else null,
            apertureAuto = !isManual || state.apertureAuto,
            apertureValue = if (isManual && !state.apertureAuto) state.apertureValue else null,
            mirrorFront = state.isFrontCamera && state.settings.mirrorSelfie,
            displayRotationDegrees = displayRotDeg
        )

        isCapturingHiRes = true
        onProcessingChanged(true)

        scope.launch {
            try {
                if (usingNativeCam2Session) {
                    specialCapture.stopNativeYuvVideoSession()
                    releaseTempNativeSurface()
                    usingNativeCam2Session = false
                }
                cameraProvider?.unbindAll()
                camera = null
                boundLensKey = ""

                val result = masterRawCapture.capture(lens = lens, params = params)
                result.onSuccess { mr ->
                    val mp = (mr.savedWidth.toLong() * mr.savedHeight.toLong()) / 1_000_000.0
                    lastPhotoCaptureInfo = "MASTER ${mr.format.shortLabel} · ${mr.savedWidth}×${mr.savedHeight} (${String.format(Locale.US, "%.1f", mp)} MP · ${mr.styleName})"
                    playShutterSuccessSound(state.settings.shutterSound)
                    onSaved(mr.uri, mr.toastMessage)
                }.onFailure { err ->
                    Log.e("[MASTER_PIPE]", "MASTER capture failed", err)
                    onError(err.localizedMessage ?: "MASTER capture failed")
                }
            } finally {
                isCapturingHiRes = false
                onProcessingChanged(false)
                val owner = latestLifecycleOwner
                val pv = latestPreviewView
                val cb = onCapsCallback
                if (owner != null && pv != null && cb != null) {
                    bindCamera(
                        lifecycleOwner = owner,
                        previewView = pv,
                        state = state,
                        onCapsDiscovered = cb,
                        onError = { err -> Log.e("[MASTER_PIPE]", "Failed rebinding CameraX after MASTER capture: $err") },
                        glLutPreviewView = latestGlLutPreviewView,
                        onFacesDetected = onFacesDetectedCallback
                    )
                }
            }
        }
    }

    /**
     * TRUE HI_RES capture path: unbinds CameraX, executes native Camera2 still capture using
     * API 31+ SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION + MAXIMUM_RESOLUTION JPEG (or largest normal
     * JPEG size if ultra-high-res capability is absent), verifies saved JPEG dimensions on disk,
     * and cleanly rebinds CameraX.
     */
    private fun captureTrueHiRes(
        state: CameraUiState,
        onProcessingChanged: (Boolean) -> Unit,
        onSaved: (Uri, String) -> Unit,
        onError: (String) -> Unit
    ) {
        if (isCapturingHiRes) return
        val lens = if (state.isFrontCamera) discoveryReport.frontLens else resolveActiveRearLens(state.selectedRearLensIndex)
        if (lens == null) {
            onError("No active camera available for Hi-Res capture")
            return
        }

        val evStep = state.hardwareCaps.evStep.takeIf { it > 0f } ?: 0.33f
        val evIndex = (state.evValue / evStep).roundToInt()
            .coerceIn(state.hardwareCaps.evMinIndex, state.hardwareCaps.evMaxIndex)
        val displayRotDeg = rotationEnumToDegrees(latestPreviewView?.display?.rotation ?: Surface.ROTATION_0)

        isCapturingHiRes = true
        onProcessingChanged(true)

        scope.launch {
            try {
                // Release CameraX or native preview session lock before opening dedicated Hi-Res Camera2 device
                if (usingNativeCam2Session) {
                    specialCapture.stopNativeYuvVideoSession()
                    releaseTempNativeSurface()
                    usingNativeCam2Session = false
                }
                cameraProvider?.unbindAll()
                camera = null
                boundLensKey = ""

                val result = specialCapture.captureHiResPhoto(
                    lens = lens,
                    flashMode = state.flashMode,
                    evIndex = evIndex,
                    zoomRatio = state.zoomRatio,
                    displayRotationDegrees = displayRotDeg
                )

                val hr = result.getOrNull()
                if (hr != null) {
                    if (state.isFrontCamera) {
                        val normalized = normalizeSavedJpegMirror(hr.uri, state.settings.mirrorSelfie)
                        if (!normalized) Log.w(hiResTag, "Hi-Res selfie normalization failed; original JPEG retained")
                    }
                    lastPhotoCaptureInfo = "${hr.savedWidth}×${hr.savedHeight} (${String.format(Locale.US, "%.1f", hr.megapixels)} MP · ${hr.pixelModeLabel})"
                    playShutterSuccessSound(state.settings.shutterSound)
                    onSaved(hr.uri, hr.toastMessage)
                } else {
                    val err = result.exceptionOrNull() ?: IllegalStateException("Hi-Res capture failed")
                    Log.e(hiResTag, "True HI_RES capture failed", err)
                    onError(err.localizedMessage ?: "Hi-Res capture failed")
                }
            } finally {
                isCapturingHiRes = false
                onProcessingChanged(false)
                // Cleanly restore CameraX preview session
                val owner = latestLifecycleOwner
                val pv = latestPreviewView
                val cb = onCapsCallback
                if (owner != null && pv != null && cb != null) {
                    bindCamera(owner, pv, state, cb, { err ->
                        Log.e(hiResTag, "Failed rebinding CameraX after HI_RES capture: $err")
                    }, latestGlLutPreviewView)
                }
            }
        }
    }

    /**
     * Genuine 4-frame ~12MP -> targeting ~50MP Multi-Frame Super-Resolution capture:
     * 1. Records gyroscope angular velocity while capturing 4 un-recompressed YUV_420_888 frames.
     * 2. Immediately rebinds CameraX preview so the viewfinder stays responsive.
     * 3. Runs gyro-seeded subpixel optical flow alignment, normalized Gaussian drizzle splatting,
     *    motion deghosting, and edge-preserving noise reduction in the background.
     * 4. Falls back cleanly to single-frame [captureTrueHiRes] if YUV burst is unsupported.
     */
    private fun captureMultiFrame50Mp(
        state: CameraUiState,
        onProcessingChanged: (Boolean) -> Unit,
        onProcessingStatus: ((Boolean, String?) -> Unit)?,
        onSaved: (Uri, String) -> Unit,
        onError: (String) -> Unit
    ) {
        if (isCapturingHiRes) return
        val lens = if (state.isFrontCamera) discoveryReport.frontLens else resolveActiveRearLens(state.selectedRearLensIndex)
        if (lens == null) {
            onError("No active camera available for 50MP SR capture")
            return
        }

        val evStep = state.hardwareCaps.evStep.takeIf { it > 0f } ?: 0.33f
        val evIndex = (state.evValue / evStep).roundToInt()
            .coerceIn(state.hardwareCaps.evMinIndex, state.hardwareCaps.evMaxIndex)
        val displayRotDeg = rotationEnumToDegrees(latestPreviewView?.display?.rotation ?: Surface.ROTATION_0)

        fun reportProgress(active: Boolean, msg: String?) {
            onProcessingStatus?.invoke(active, msg) ?: onProcessingChanged(active)
        }

        isCapturingHiRes = true
        reportProgress(true, "Capturing 0/4 frames…")

        scope.launch {
            var burstFrames: List<YuvFrameBuffer> = emptyList()
            var needsFallbackSingle = false
            try {
                if (usingNativeCam2Session) {
                    specialCapture.stopNativeYuvVideoSession()
                    releaseTempNativeSurface()
                    usingNativeCam2Session = false
                }
                cameraProvider?.unbindAll()
                camera = null
                boundLensKey = ""

                gyroTracker.start()
                val burstRes = specialCapture.captureBurstYuvFrames(
                    lens = lens,
                    frameCount = 4,
                    flashMode = state.flashMode,
                    evIndex = evIndex,
                    zoomRatio = state.zoomRatio,
                    displayRotationDegrees = displayRotDeg,
                    onFrameCaptured = { done, total ->
                        scope.launch {
                            reportProgress(true, "Capturing $done/$total frames…")
                        }
                    }
                )
                gyroTracker.stop()

                burstRes.onSuccess { frames ->
                    burstFrames = frames
                }.onFailure { err ->
                    Log.w("[SR_50MP]", "YUV burst unavailable (${err.message}); falling back to single-frame Hi-Res")
                    needsFallbackSingle = true
                }
            } finally {
                gyroTracker.stop()
                isCapturingHiRes = false
                // Immediately restore live viewfinder preview while heavy SR fusion runs in background
                val owner = latestLifecycleOwner
                val pv = latestPreviewView
                val cb = onCapsCallback
                if (owner != null && pv != null && cb != null) {
                    bindCamera(owner, pv, state, cb, { err ->
                        Log.e("[SR_50MP]", "Failed rebinding CameraX after SR burst: $err")
                    }, latestGlLutPreviewView)
                }
            }

            if (needsFallbackSingle || burstFrames.size < 2) {
                reportProgress(false, null)
                captureTrueHiRes(state, onProcessingChanged, onSaved, onError)
                return@launch
            }

            // Estimate focal length in pixels for gyro angular-to-pixel shift projection
            val refW = burstFrames[0].width.toFloat()
            val equivMm = (lens.focalLength35mmEquiv ?: 24).coerceIn(12, 200).toFloat()
            val focalLengthPx = (refW * equivMm / 36f).coerceAtLeast(800f)

            reportProgress(true, "Fusing ${burstFrames.size} frames (SR)…")
            val srResult = SuperResolutionProcessor.fuseAndSave(
                context = context,
                frames = burstFrames,
                gyroTracker = gyroTracker,
                focalLengthPx = focalLengthPx,
                mirrorDisplayHorizontal = state.isFrontCamera && state.settings.mirrorSelfie,
                onProgress = { msg ->
                    scope.launch { reportProgress(true, msg) }
                }
            )
            reportProgress(false, null)

            val sr = srResult.getOrNull()
            if (sr != null) {
                val detailFlag = if (sr.hasGenuineSubpixelDiversity) "subpx" else "low-shift"
                lastSuperResSummary = "${sr.timings.toSummary()} | ${sr.alignedFrameCount}/${sr.inputFrameCount}f"
                lastPhotoCaptureInfo = "${sr.savedWidth}×${sr.savedHeight} (${String.format(Locale.US, "%.1f", sr.megapixels)} MP · ${sr.alignedFrameCount}/${sr.inputFrameCount}f SR · $detailFlag · ${sr.timings.totalMs}ms)"
                playShutterSuccessSound(state.settings.shutterSound)
                onSaved(sr.uri, sr.toastMessage)
            } else {
                val err = srResult.exceptionOrNull() ?: IllegalStateException("50MP SR fusion failed")
                Log.e("[SR_50MP]", "Super-resolution fusion failed", err)
                onError(err.localizedMessage ?: "50MP SR fusion failed")
            }
        }
    }

    private fun captureNightBurst(
        cap: ImageCapture,
        state: CameraUiState,
        onProcessingChanged: (Boolean) -> Unit,
        onProcessingStatus: ((Boolean, String?) -> Unit)?,
        onSaved: (Uri, String) -> Unit,
        onError: (String) -> Unit
    ) {
        if (isCapturingHiRes) return
        val lens = if (state.isFrontCamera) discoveryReport.frontLens else resolveActiveRearLens(state.selectedRearLensIndex)
        val displayRotDeg = rotationEnumToDegrees(latestPreviewView?.display?.rotation ?: Surface.ROTATION_0)

        fun reportProgress(active: Boolean, msg: String?) {
            onProcessingStatus?.invoke(active, msg) ?: onProcessingChanged(active)
        }

        // Estimate live scene luminance from viewfinder frame without blocking UI
        val previewStats: Triple<Float, Float, Float> = runCatching {
            val bmp = latestPreviewView?.bitmap ?: latestGlLutPreviewView?.bitmap
            if (bmp != null && bmp.width > 8 && bmp.height > 8) {
                val sw = 48
                val sh = 36
                val tiny = Bitmap.createScaledBitmap(bmp, sw, sh, false)
                val px = IntArray(sw * sh)
                tiny.getPixels(px, 0, sw, 0, 0, sw, sh)
                if (tiny !== bmp) tiny.recycle()
                val luma = ByteArray(px.size) { i ->
                    val c = px[i]
                    val y = (((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) shr 8
                    y.coerceIn(0, 255).toByte()
                }
                NightScenePlanner.analyzeLuminanceHistogram(luma, step = 1)
            } else {
                Triple(38f, 12f, 200f)
            }
        }.getOrDefault(Triple(38f, 12f, 200f))

        // Prefer uncompressed Camera2 YUV_420_888 manual-exposure burst + HDR highlight recovery bracket
        if (lens != null && lens.supportedYuvSizes.isNotEmpty()) {
            isCapturingHiRes = true
            reportProgress(true, "Analyzing night scene…")
            scope.launch {
                val motion = gyroTracker.recentAngularSpeedRadPerSec()
                val plan = NightScenePlanner.plan(
                    avgLuma = previewStats.first,
                    shadowP10 = previewStats.second,
                    highlightP99 = previewStats.third,
                    cameraMotionRadPerSec = motion,
                    tripodMode = state.nightTripodMode,
                    supportsManualSensor = lens.supportsManualSensor,
                    minExposureNs = lens.exposureTimeRangeNs.lower,
                    maxExposureNs = lens.exposureTimeRangeNs.upper,
                    minIso = lens.isoRange.lower,
                    maxIso = lens.isoRange.upper
                )
                var burstResult: Camera2SpecialCapture.NightBurstResult? = null
                var needsJpegFallback = false
                try {
                    if (usingNativeCam2Session) {
                        specialCapture.stopNativeYuvVideoSession()
                        releaseTempNativeSurface()
                        usingNativeCam2Session = false
                    }
                    cameraProvider?.unbindAll()
                    camera = null
                    boundLensKey = ""

                    gyroTracker.start()
                    reportProgress(true, "Capturing 0/${plan.frameCount} (${plan.sceneClass.label})…")
                    val res = specialCapture.captureNightBurstYuvFrames(
                        lens = lens,
                        plan = plan,
                        zoomRatio = state.zoomRatio,
                        displayRotationDegrees = displayRotDeg,
                        onFrameCaptured = { done, total ->
                            scope.launch { reportProgress(true, "Capturing $done/$total frames…") }
                        }
                    )
                    gyroTracker.stop()
                    res.onSuccess { burstResult = it }
                        .onFailure { err ->
                            Log.w("[NIGHT_MODE]", "Camera2 YUV night burst unavailable (${err.message}); falling back to JPEG burst")
                            needsJpegFallback = true
                        }
                } finally {
                    gyroTracker.stop()
                    isCapturingHiRes = false
                    val owner = latestLifecycleOwner
                    val pv = latestPreviewView
                    val cb = onCapsCallback
                    if (owner != null && pv != null && cb != null) {
                        bindCamera(owner, pv, state, cb, { err ->
                            Log.e("[NIGHT_MODE]", "Failed rebinding CameraX after night burst: $err")
                        }, latestGlLutPreviewView)
                    }
                }

                val captured = burstResult
                if (needsJpegFallback || captured == null || captured.frames.size < 2) {
                    val fallbackCap = imageCapture ?: cap
                    captureNightJpegFallback(fallbackCap, state, plan.frameCount.coerceIn(4, 10), onProcessingChanged, onProcessingStatus, onSaved, onError)
                    return@launch
                }

                try {
                    val refW = captured.frames[0].width.toFloat()
                    val equivMm = (lens.focalLength35mmEquiv ?: 24).coerceIn(12, 200).toFloat()
                    val focalLengthPx = (refW * equivMm / 36f).coerceAtLeast(800f)

                    reportProgress(true, "Aligning & merging ${captured.frames.size} frames…")
                    val result = NightModeProcessor.processNightYuvBurst(
                        frames = captured.frames,
                        highlightFrame = captured.highlightBracket,
                        tripodMode = state.nightTripodMode,
                        gyroTracker = gyroTracker,
                        focalLengthPx = focalLengthPx,
                        onProgress = { msg -> scope.launch { reportProgress(true, msg) } }
                    )
                    if (state.isFrontCamera && state.settings.mirrorSelfie) {
                        mirrorBitmapHorizontallyInPlace(result.bitmap)
                    }
                    val uri = saveBitmapToMediaStore(result.bitmap, prefix = "NIGHT_")
                    result.bitmap.recycle()
                    reportProgress(false, null)
                    if (uri != null) {
                        playShutterSuccessSound(state.settings.shutterSound)
                        val hdrNote = if (result.stats.hdrBracketUsed) " + HDR" else ""
                        val expStr = if (result.stats.exposureTimeMs >= 100f) {
                            String.format(Locale.US, "%.2fs", result.stats.exposureTimeMs / 1000f)
                        } else if (result.stats.exposureTimeMs > 0f) {
                            String.format(Locale.US, "1/%.0fs", 1000f / result.stats.exposureTimeMs)
                        } else "AE"
                        val summary = "${plan.sceneClass.label} · ${result.stats.alignedFrames}/${result.stats.inputFrames}f$hdrNote · $expStr ISO${result.stats.iso} · ${result.stats.processingMs}ms"
                        lastNightCaptureSummary = summary
                        lastPhotoCaptureInfo = "Night: $summary"
                        onSaved(uri, "Night saved ($summary)")
                    } else {
                        onError("Failed to save night photo")
                    }
                } catch (t: Throwable) {
                    reportProgress(false, null)
                    onError(t.localizedMessage ?: "Night processing failed")
                }
            }
            return
        }

        captureNightJpegFallback(cap, state, state.nightBurstFrames.coerceIn(4, 10), onProcessingChanged, onProcessingStatus, onSaved, onError)
    }

    private fun captureNightJpegFallback(
        cap: ImageCapture,
        state: CameraUiState,
        targetFrames: Int,
        onProcessingChanged: (Boolean) -> Unit,
        onProcessingStatus: ((Boolean, String?) -> Unit)?,
        onSaved: (Uri, String) -> Unit,
        onError: (String) -> Unit
    ) {
        fun reportProgress(active: Boolean, msg: String?) {
            onProcessingStatus?.invoke(active, msg) ?: onProcessingChanged(active)
        }
        reportProgress(true, "Capturing night burst…")
        scope.launch {
            val frames = mutableListOf<Bitmap>()
            try {
                for (i in 0 until targetFrames) {
                    reportProgress(true, "Capturing ${i + 1}/$targetFrames frames…")
                    val bmp = captureSingleBitmap(cap, mirror = state.isFrontCamera && state.settings.mirrorSelfie)
                    if (bmp != null) frames.add(bmp)
                }
                if (frames.isEmpty()) {
                    reportProgress(false, null)
                    onError("Night burst capture failed")
                    return@launch
                }
                reportProgress(true, "Aligning ${frames.size} night frames…")
                val result = NightModeProcessor.processNightBurst(
                    frames = frames,
                    tripodMode = state.nightTripodMode
                )
                val uri = saveBitmapToMediaStore(result.bitmap, prefix = "NIGHT_")
                frames.forEach { it.recycle() }
                result.bitmap.recycle()
                reportProgress(false, null)
                if (uri != null) {
                    playShutterSuccessSound(state.settings.shutterSound)
                    val summary = "${result.stats.alignedFrames}/${result.stats.inputFrames}f (JPEG fallback)"
                    lastNightCaptureSummary = summary
                    lastPhotoCaptureInfo = "Night: $summary"
                    val tagMsg = if (result.stats.lowLightDetected) {
                        "Night saved ($summary)"
                    } else {
                        "Saved (bright scene · ${result.stats.alignedFrames} frames)"
                    }
                    onSaved(uri, tagMsg)
                } else {
                    onError("Failed to save night photo")
                }
            } catch (t: Throwable) {
                frames.forEach { runCatching { it.recycle() } }
                reportProgress(false, null)
                onError(t.localizedMessage ?: "Night processing failed")
            }
        }
    }

    fun clearPanoramaFrames() {
        panoFrames.forEach { runCatching { it.recycle() } }
        panoFrames.clear()
    }

    private fun capturePanoramaStep(
        cap: ImageCapture,
        state: CameraUiState,
        onProcessingChanged: (Boolean) -> Unit,
        onSaved: (Uri, String) -> Unit,
        onError: (String) -> Unit,
        onPanoProgress: ((Int, Bitmap?) -> Unit)? = null
    ) {
        scope.launch {
            val bmp = captureSingleBitmap(cap, mirror = state.isFrontCamera && state.settings.mirrorSelfie)
            if (bmp == null) {
                onError("Panorama frame failed")
                return@launch
            }
            panoFrames.add(bmp)
            if (panoFrames.size < 3) {
                playShutterSuccessSound(state.settings.shutterSound)
                val thumb = runCatching {
                    val maxSide = 256
                    val scale = maxSide.toFloat() / maxOf(bmp.width, bmp.height).coerceAtLeast(1)
                    val tw = (bmp.width * scale).roundToInt().coerceAtLeast(1)
                    val th = (bmp.height * scale).roundToInt().coerceAtLeast(1)
                    Bitmap.createScaledBitmap(bmp, tw, th, true)
                }.getOrNull()
                onPanoProgress?.invoke(panoFrames.size, thumb)
            } else {
                onProcessingChanged(true)
                val ordered = if (state.panoPanRight) panoFrames.toList() else panoFrames.asReversed().toList()
                val stitched = NightModeProcessor.stitchPanorama(ordered)
                val uri = saveBitmapToMediaStore(stitched, prefix = "PANO_")
                panoFrames.forEach { it.recycle() }
                panoFrames.clear()
                stitched.recycle()
                onPanoProgress?.invoke(0, null)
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
                    playShutterSuccessSound(state.settings.shutterSound)
                    val uri = outputFileResults.savedUri ?: return
                    scope.launch {
                        if (state.isFrontCamera) {
                            val normalized = normalizeSavedJpegMirror(
                                uri = uri,
                                desiredMirror = state.settings.mirrorSelfie
                            )
                            if (!normalized) {
                                Log.w(hiResTag, "Could not bake front selfie transform into JPEG; original EXIF retained")
                            }
                        }
                        val dims = readSavedJpegBounds(uri)
                        if (dims != null) {
                            val mp = (dims.first.toLong() * dims.second.toLong()) / 1_000_000.0
                            lastPhotoCaptureInfo = "${dims.first}×${dims.second} (${String.format(Locale.US, "%.1f", mp)} MP)"
                            Log.i(hiResTag, "Standard photo saved: ${dims.first}x${dims.second} (${String.format(Locale.US, "%.1f", mp)} MP)")
                        }
                        onSaved(uri, "Photo saved")
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    Log.e(tag, "Photo capture failed", exception)
                    onError(exception.localizedMessage ?: "Photo capture failed")
                }
            }
        )
    }

    private fun effectiveDigitalZoomForAiEnhance(state: CameraUiState): Float {
        val opt = state.hardwareCaps.rearLensOptions.getOrNull(state.selectedRearLensIndex)
        if (state.isFrontCamera || opt == null) return state.zoomRatio
        return if (opt.switchMethodLabel == "LOGICAL_ZOOM_RATIO") {
            val base = opt.zoomEquivalent.coerceAtLeast(1.0f)
            (state.zoomRatio / base).coerceAtLeast(1.0f)
        } else {
            state.zoomRatio.coerceAtLeast(1.0f)
        }
    }

    /**
     * Captures a zoomed Photo using CameraX `OnImageCapturedCallback` so ONLY the final
     * Real-ESRGAN General-x4v3 enhanced JPEG is written to MediaStore (no duplicate unenhanced file).
     * Falls back safely to saving the original JPEG bytes if decoding, inference, or OOM fails.
     */
    private fun captureAiZoomEnhancedPhoto(
        cap: ImageCapture,
        state: CameraUiState,
        digitalZoomRatio: Float,
        onProcessingChanged: (Boolean) -> Unit,
        onProcessingStatus: ((Boolean, String?) -> Unit)?,
        onSaved: (Uri, String) -> Unit,
        onError: (String) -> Unit
    ) {
        if (isCapturingAiZoom) return
        isCapturingAiZoom = true
        onProcessingChanged(true)
        onProcessingStatus?.invoke(true, "AI Zoom Enhance…")
        val mirror = state.isFrontCamera && state.settings.mirrorSelfie
        cap.takePicture(
            ContextCompat.getMainExecutor(context),
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val imgW = image.width
                    val imgH = image.height
                    val imgFmt = image.format
                    val rotDeg = image.imageInfo.rotationDegrees
                    val rawJpeg: ByteArray? = try {
                        when (imgFmt) {
                            ImageFormat.JPEG -> {
                                val buf = image.planes[0].buffer.duplicate()
                                buf.rewind()
                                if (buf.remaining() > 0) ByteArray(buf.remaining()).also { buf.get(it) } else null
                            }
                            ImageFormat.YUV_420_888 -> yuvImageProxyToJpegBytes(image)
                            else -> null
                        }
                    } catch (t: Throwable) {
                        Log.e(tag, "AI Zoom buffer acquire failed (fmt=$imgFmt ${imgW}x${imgH})", t)
                        null
                    } finally {
                        image.close()
                    }

                    scope.launch {
                        var bmp: Bitmap? = null
                        var enhancedResult: AiZoomEnhanceResult? = null
                        var exifTags: Map<String, String> = emptyMap()
                        try {
                            if (rawJpeg == null || rawJpeg.isEmpty()) {
                                onError("AI Zoom capture failed: empty image buffer")
                                return@launch
                            }
                            exifTags = extractExifTags(rawJpeg)
                            bmp = withContext(Dispatchers.Default) {
                                decodeAndOrientBitmap(rawJpeg, rotDeg, mirror, stageTag = "AiZoom[decode]")
                            }
                            if (bmp == null) {
                                val fallbackUri = saveJpegBytesToMediaStore(rawJpeg, prefix = "IMG_")
                                if (fallbackUri != null) {
                                    if (exifTags.isNotEmpty()) applyExifTagsToUri(fallbackUri, exifTags, normalizeOrientation = false)
                                    playShutterSuccessSound(state.settings.shutterSound)
                                    onSaved(fallbackUri, "Saved original (AI Zoom decode failed)")
                                } else {
                                    onError("Failed to decode or save zoomed photo")
                                }
                                return@launch
                            }

                            enhancedResult = aiZoomEngine.enhanceZoomedCapture(
                                source = bmp!!,
                                digitalZoomRatio = digitalZoomRatio,
                                alreadyHalZoomed = true,
                                onTileProgress = { done, total ->
                                    onProcessingStatus?.invoke(true, "AI Zoom $done/$total")
                                }
                            )

                            val outRes = enhancedResult
                            if (outRes != null && outRes.applied) {
                                onProcessingStatus?.invoke(true, "Saving enhanced photo…")
                                val uri = saveBitmapToMediaStore(outRes.bitmap, prefix = "IMG_AIZOOM_")
                                if (uri != null) {
                                    if (exifTags.isNotEmpty()) applyExifTagsToUri(uri, exifTags, normalizeOrientation = true)
                                    val mp = (outRes.outputWidth.toLong() * outRes.outputHeight.toLong()) / 1_000_000.0
                                    lastPhotoCaptureInfo = "AI Zoom ${outRes.outputWidth}×${outRes.outputHeight} (${String.format(Locale.US, "%.1f", mp)} MP · ${outRes.acceleratorLabel})"
                                    playShutterSuccessSound(state.settings.shutterSound)
                                    onSaved(uri, outRes.statusMessage)
                                    return@launch
                                }
                            }

                            // Safe fallback: preserve original photo when model is unavailable, canceled, or save fails.
                            val reason = aiZoomEngine.diagnostics.value.lastError?.takeIf { it.isNotBlank() }
                            val fallbackUri = saveJpegBytesToMediaStore(rawJpeg, prefix = "IMG_")
                            if (fallbackUri != null) {
                                if (exifTags.isNotEmpty()) applyExifTagsToUri(fallbackUri, exifTags, normalizeOrientation = false)
                                val dims = readSavedJpegBounds(fallbackUri)
                                if (dims != null) {
                                    val mp = (dims.first.toLong() * dims.second.toLong()) / 1_000_000.0
                                    lastPhotoCaptureInfo = "${dims.first}×${dims.second} (${String.format(Locale.US, "%.1f", mp)} MP)"
                                }
                                playShutterSuccessSound(state.settings.shutterSound)
                                onSaved(
                                    fallbackUri,
                                    if (reason != null) "Saved original (AI Zoom skipped)" else "Saved original photo"
                                )
                            } else {
                                onError("Failed to save photo")
                            }
                        } catch (t: Throwable) {
                            Log.e(tag, "AI Zoom Enhance failed; saving original JPEG fallback", t)
                            val fallbackUri = rawJpeg?.takeIf { it.isNotEmpty() }?.let {
                                saveJpegBytesToMediaStore(it, prefix = "IMG_")
                            }
                            if (fallbackUri != null) {
                                if (exifTags.isNotEmpty()) applyExifTagsToUri(fallbackUri, exifTags, normalizeOrientation = false)
                                playShutterSuccessSound(state.settings.shutterSound)
                                onSaved(fallbackUri, "Saved original (AI Zoom failed)")
                            } else {
                                onError("AI Zoom failed: ${t.localizedMessage ?: t.javaClass.simpleName}")
                            }
                        } finally {
                            val outBmp = enhancedResult?.bitmap
                            if (outBmp != null && outBmp !== bmp && !outBmp.isRecycled) outBmp.recycle()
                            if (bmp != null && !bmp!!.isRecycled) bmp!!.recycle()
                            isCapturingAiZoom = false
                            onProcessingStatus?.invoke(false, null)
                            onProcessingChanged(false)
                        }
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    isCapturingAiZoom = false
                    onProcessingStatus?.invoke(false, null)
                    onProcessingChanged(false)
                    Log.e(tag, "AI Zoom capture failed in CameraX", exception)
                    onError(exception.localizedMessage ?: "Photo capture failed")
                }
            }
        )
    }

    /**
     * Enhances a native Camera2 saved JPEG in-place so only the single final enhanced image
     * exists in MediaStore (preserving EXIF and falling back safely on error/OOM).
     */
    private suspend fun enhanceSavedPhotoUriIfEligible(
        uri: Uri,
        digitalZoomRatio: Float,
        onProcessingStatus: ((Boolean, String?) -> Unit)?
    ): String? = withContext(Dispatchers.Default) {
        var decoded: Bitmap? = null
        var upright: Bitmap? = null
        var enhancedResult: AiZoomEnhanceResult? = null
        try {
            onProcessingStatus?.invoke(true, "AI Zoom Enhance…")
            val rawBytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: return@withContext "Saved original (AI Zoom input empty)"
            val exifTags = extractExifTags(rawBytes)
            val orientation = runCatching {
                android.media.ExifInterface(java.io.ByteArrayInputStream(rawBytes))
                    .getAttributeInt(
                        android.media.ExifInterface.TAG_ORIENTATION,
                        android.media.ExifInterface.ORIENTATION_NORMAL
                    )
            }.getOrDefault(android.media.ExifInterface.ORIENTATION_NORMAL)

            decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size)
                ?: return@withContext "Saved original (AI Zoom decode failed)"
            upright = rotateBitmapForExifOrientation(decoded!!, orientation)
            if (upright !== decoded) decoded!!.recycle()

            enhancedResult = aiZoomEngine.enhanceZoomedCapture(
                source = upright!!,
                digitalZoomRatio = digitalZoomRatio,
                alreadyHalZoomed = true,
                onTileProgress = { done, total ->
                    onProcessingStatus?.invoke(true, "AI Zoom $done/$total")
                }
            )
            val outRes = enhancedResult
            if (outRes != null && outRes.applied) {
                onProcessingStatus?.invoke(true, "Saving enhanced photo…")
                val written = context.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                    outRes.bitmap.compress(Bitmap.CompressFormat.JPEG, 94, out)
                } ?: false
                if (written) {
                    if (exifTags.isNotEmpty()) applyExifTagsToUri(uri, exifTags, normalizeOrientation = true)
                    return@withContext outRes.statusMessage
                }
            }
            "Saved original (AI Zoom skipped)"
        } catch (t: Throwable) {
            Log.e(tag, "Native Camera2 AI Zoom Enhance failed; keeping original JPEG", t)
            "Saved original (AI Zoom failed)"
        } finally {
            val outBmp = enhancedResult?.bitmap
            if (outBmp != null && outBmp !== upright && !outBmp.isRecycled) outBmp.recycle()
            if (upright != null && !upright!!.isRecycled) upright!!.recycle()
            if (decoded != null && decoded !== upright && !decoded!!.isRecycled) decoded!!.recycle()
            onProcessingStatus?.invoke(false, null)
        }
    }

    private fun readSavedJpegBounds(uri: Uri): Pair<Int, Int>? {
        return runCatching {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            if (opts.outWidth > 0 && opts.outHeight > 0) opts.outWidth to opts.outHeight else null
        }.getOrNull()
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
        val rot = image.imageInfo.rotationDegrees
        val bytes = when (image.format) {
            ImageFormat.JPEG -> {
                val buf: ByteBuffer = image.planes[0].buffer.duplicate()
                buf.rewind()
                if (buf.remaining() <= 0) {
                    Log.e(tag, "imageProxyToBitmap: JPEG buffer empty (${image.width}x${image.height}, rot=$rot)")
                    return null
                }
                ByteArray(buf.remaining()).also { buf.get(it) }
            }
            ImageFormat.YUV_420_888 -> {
                yuvImageProxyToJpegBytes(image)
            }
            else -> {
                Log.e(tag, "imageProxyToBitmap: unsupported image format=${image.format} (${image.width}x${image.height})")
                null
            }
        } ?: return null
        return decodeAndOrientBitmap(bytes, rot, mirror, stageTag = "imageProxyToBitmap")
    }

    private fun decodeAndOrientBitmap(
        jpegBytes: ByteArray,
        rotationDegrees: Int,
        mirror: Boolean,
        stageTag: String
    ): Bitmap? {
        if (jpegBytes.isEmpty()) {
            Log.e(tag, "$stageTag: empty JPEG byte array (size=0)")
            return null
        }
        val raw = try {
            BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
        } catch (t: Throwable) {
            Log.e(tag, "$stageTag: JPEG decode failed (bytes=${jpegBytes.size})", t)
            return null
        }
        if (raw == null) {
            Log.e(tag, "$stageTag: BitmapFactory.decodeByteArray returned null (bytes=${jpegBytes.size})")
            return null
        }
        if (rotationDegrees == 0 && !mirror) return raw
        return try {
            val matrix = Matrix().apply {
                if (rotationDegrees != 0) postRotate(rotationDegrees.toFloat())
                if (mirror) postScale(-1f, 1f)
            }
            val out = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
            if (out !== raw) raw.recycle()
            out
        } catch (t: Throwable) {
            Log.e(tag, "$stageTag: rotate/mirror bitmap failed (${raw.width}x${raw.height}, rot=$rotationDegrees, mirror=$mirror)", t)
            raw
        }
    }

    private fun yuvImageProxyToJpegBytes(image: ImageProxy): ByteArray? = try {
        val yBuf = image.planes[0].buffer.duplicate()
        val uBuf = image.planes[1].buffer.duplicate()
        val vBuf = image.planes[2].buffer.duplicate()
        val ySize = yBuf.remaining()
        val uSize = uBuf.remaining()
        val vSize = vBuf.remaining()
        val nv21 = ByteArray(ySize + uSize + vSize)
        yBuf.get(nv21, 0, ySize)
        vBuf.get(nv21, ySize, vSize)
        uBuf.get(nv21, ySize + vSize, uSize)
        val yuvImage = android.graphics.YuvImage(nv21, ImageFormat.NV21, image.width, image.height, null)
        java.io.ByteArrayOutputStream().use { out ->
            yuvImage.compressToJpeg(android.graphics.Rect(0, 0, image.width, image.height), 95, out)
            out.toByteArray()
        }
    } catch (t: Throwable) {
        Log.e(tag, "yuvImageProxyToJpegBytes failed (${image.width}x${image.height})", t)
        null
    }

    private data class PortraitRunOutcome(
        val bitmap: Bitmap,
        val blurApplied: Boolean,
        val statusToast: String
    )

    private suspend fun applyPortraitPostProcessing(
        source: Bitmap,
        state: CameraUiState
    ): PortraitRunOutcome {
        val beauty = state.settings.portraitFaceBeautyLevel.coerceIn(0f, 1f)
        val blur = state.portraitBlurLevel.coerceIn(0f, 1f)
        val style = state.activePortraitBokehStyle
        val facesSnapshot = state.trackedFaces
        var current = source
        var beautyApplied = false
        var beautyFailed = false
        if (beauty > 0.01f) {
            try {
                val beautyBmp = FaceBeautyProcessor.applyFaceBeauty(
                    source = current,
                    level = beauty,
                    trackedFaces = facesSnapshot
                )
                if (beautyBmp !== current && current !== source) current.recycle()
                current = beautyBmp
                beautyApplied = true
            } catch (t: Throwable) {
                beautyFailed = true
                Log.e(
                    tag,
                    "Portrait stage=face_beauty failed (${current.width}x${current.height}, level=$beauty) — continuing without beauty",
                    t
                )
            }
        }
        var blurApplied = false
        var blurStatus = ""
        if (blur > 0.05f) {
            try {
                val res = if (state.isFrontCamera) {
                    // Keep Front Camera portrait capture pipeline untouched.
                    portraitAiEngine.processPortraitCaptureWithResult(
                        source = current,
                        blurLevel = blur,
                        bokehStyle = style
                    )
                } else {
                    // Back Camera uses fresh full-capture Depth Anything V2 Small inference.
                    depthAnythingV2Engine.processBackPortraitCaptureWithResult(
                        source = current,
                        blurLevel = blur,
                        bokehStyle = style
                    )
                }
                blurApplied = res.applied
                blurStatus = res.statusMessage
                if (res.bitmap !== current && current !== source) current.recycle()
                current = res.bitmap
            } catch (t: Throwable) {
                blurApplied = false
                blurStatus = "Portrait blur failed — saved original"
                Log.e(
                    tag,
                    "Portrait stage=bokeh_processing failed (front=${state.isFrontCamera}, ${current.width}x${current.height}, blur=$blur, style=${style.label})",
                    t
                )
            }
        }
        val toast = when {
            blur > 0.05f && !blurApplied && beautyApplied ->
                "Beauty saved (portrait blur unavailable)"
            blur > 0.05f && !blurApplied ->
                blurStatus.ifBlank { "Saved original (portrait blur unavailable)" }
            beautyFailed && blurApplied ->
                "Portrait saved · ${style.label} (beauty skipped)"
            else -> buildString {
                append("Portrait saved")
                if (blurApplied) append(" · ${style.label}")
                if (beautyApplied) append(" · Beauty ${(beauty * 100f).roundToInt()}%")
            }
        }
        return PortraitRunOutcome(current, blurApplied, toast)
    }

    private fun capturePortraitWithExif(
        cap: ImageCapture,
        state: CameraUiState,
        onProcessingChanged: (Boolean) -> Unit,
        onSaved: (Uri, String) -> Unit,
        onError: (String) -> Unit
    ) {
        onProcessingChanged(true)
        val mirror = state.isFrontCamera && state.settings.mirrorSelfie
        cap.takePicture(
            ContextCompat.getMainExecutor(context),
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val imgW = image.width
                    val imgH = image.height
                    val imgFmt = image.format
                    val rotDeg = image.imageInfo.rotationDegrees
                    val rawJpeg: ByteArray? = try {
                        when (imgFmt) {
                            ImageFormat.JPEG -> {
                                // Duplicate buffer so we never drain the ImageProxy buffer before decoding.
                                val buf = image.planes[0].buffer.duplicate()
                                buf.rewind()
                                if (buf.remaining() > 0) {
                                    ByteArray(buf.remaining()).also { buf.get(it) }
                                } else {
                                    Log.e(tag, "Portrait stage=buffer_acquire: JPEG buffer empty (${imgW}x${imgH}, rot=$rotDeg)")
                                    null
                                }
                            }
                            ImageFormat.YUV_420_888 -> yuvImageProxyToJpegBytes(image)
                            else -> {
                                Log.e(tag, "Portrait stage=buffer_acquire: unexpected format=$imgFmt (${imgW}x${imgH})")
                                null
                            }
                        }
                    } catch (t: Throwable) {
                        Log.e(tag, "Portrait stage=buffer_acquire failed (fmt=$imgFmt, ${imgW}x${imgH}, rot=$rotDeg)", t)
                        null
                    } finally {
                        image.close()
                    }
                    Log.i(
                        tag,
                        "Portrait capture acquired: fmt=$imgFmt ${imgW}x${imgH} rot=$rotDeg mirror=$mirror bytes=${rawJpeg?.size ?: 0}"
                    )

                    scope.launch {
                        var bmp: Bitmap? = null
                        var outcome: PortraitRunOutcome? = null
                        var exifTags: Map<String, String> = emptyMap()
                        var stage = "extract_exif"
                        try {
                            if (rawJpeg == null || rawJpeg.isEmpty()) {
                                Log.e(tag, "Portrait stage=buffer_acquire: no captured bytes available")
                                onError("Portrait capture failed: empty image buffer")
                                return@launch
                            }
                            exifTags = extractExifTags(rawJpeg)

                            stage = "decode_bitmap"
                            bmp = withContext(Dispatchers.Default) {
                                decodeAndOrientBitmap(rawJpeg, rotDeg, mirror, stageTag = "Portrait[decode_bitmap]")
                            }
                            if (bmp == null) {
                                // Safe fallback: preserve original JPEG bytes even if Bitmap decode/OOM fails!
                                val fallbackUri = saveJpegBytesToMediaStore(rawJpeg, prefix = "IMG_")
                                if (fallbackUri != null) {
                                    if (exifTags.isNotEmpty()) applyExifTagsToUri(fallbackUri, exifTags, normalizeOrientation = false)
                                    playShutterSuccessSound(state.settings.shutterSound)
                                    onSaved(fallbackUri, "Saved original photo (portrait decode failed)")
                                } else {
                                    onError("Portrait capture failed: could not decode or save original photo")
                                }
                                return@launch
                            }

                            stage = "post_process"
                            outcome = applyPortraitPostProcessing(bmp!!, state)

                            stage = "save_processed"
                            val finalBmp = outcome!!.bitmap
                            val w = finalBmp.width
                            val h = finalBmp.height
                            val uri = saveBitmapToMediaStore(finalBmp, prefix = "IMG_")
                            if (uri != null) {
                                if (exifTags.isNotEmpty()) {
                                    applyExifTagsToUri(uri, exifTags)
                                }
                                val mp = (w.toLong() * h.toLong()) / 1_000_000.0
                                lastPhotoCaptureInfo = "${w}×${h} (${String.format(Locale.US, "%.1f", mp)} MP)"
                                playShutterSuccessSound(state.settings.shutterSound)
                                onSaved(uri, outcome!!.statusToast)
                            } else {
                                Log.e(tag, "Portrait stage=save_processed returned null uri — falling back to original JPEG")
                                val fallbackUri = saveJpegBytesToMediaStore(rawJpeg, prefix = "IMG_")
                                if (fallbackUri != null) {
                                    if (exifTags.isNotEmpty()) applyExifTagsToUri(fallbackUri, exifTags, normalizeOrientation = false)
                                    playShutterSuccessSound(state.settings.shutterSound)
                                    onSaved(fallbackUri, "Saved original photo (processed save failed)")
                                } else {
                                    onError("Failed to save portrait photo")
                                }
                            }
                        } catch (t: Throwable) {
                            Log.e(tag, "Portrait capture failed at stage=$stage (fmt=$imgFmt, ${imgW}x${imgH}, rot=$rotDeg)", t)
                            // Safe fallback: NEVER lose the user's captured photo if post-processing fails or OOMs.
                            val fallbackUri = rawJpeg?.takeIf { it.isNotEmpty() }?.let {
                                saveJpegBytesToMediaStore(it, prefix = "IMG_")
                            }
                            if (fallbackUri != null) {
                                if (exifTags.isNotEmpty()) applyExifTagsToUri(fallbackUri, exifTags, normalizeOrientation = false)
                                playShutterSuccessSound(state.settings.shutterSound)
                                onSaved(fallbackUri, "Saved original photo (portrait processing failed)")
                            } else {
                                onError("Portrait failed at $stage: ${t.localizedMessage ?: t.javaClass.simpleName}")
                            }
                        } finally {
                            val outBmp = outcome?.bitmap
                            if (outBmp != null && outBmp !== bmp && !outBmp.isRecycled) outBmp.recycle()
                            if (bmp != null && !bmp!!.isRecycled) bmp!!.recycle()
                            onProcessingChanged(false)
                        }
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    onProcessingChanged(false)
                    Log.e(tag, "Portrait photo capture failed in CameraX (code=${exception.imageCaptureError})", exception)
                    onError(exception.localizedMessage ?: "Portrait capture failed")
                }
            }
        )
    }

    private suspend fun postProcessSavedPortraitUri(uri: Uri, state: CameraUiState): String? =
        withContext(Dispatchers.Default) {
            var stage = "read_saved_jpeg"
            var decoded: Bitmap? = null
            var upright: Bitmap? = null
            var outcome: PortraitRunOutcome? = null
            try {
                val rawBytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                if (rawBytes == null || rawBytes.isEmpty()) {
                    Log.e(tag, "Native portrait post-process stage=$stage: empty stream for uri=$uri")
                    return@withContext "Saved original photo (portrait input empty)"
                }
                val exifTags = extractExifTags(rawBytes)
                val orientation = runCatching {
                    android.media.ExifInterface(java.io.ByteArrayInputStream(rawBytes))
                        .getAttributeInt(
                            android.media.ExifInterface.TAG_ORIENTATION,
                            android.media.ExifInterface.ORIENTATION_NORMAL
                        )
                }.getOrDefault(android.media.ExifInterface.ORIENTATION_NORMAL)

                stage = "decode_bitmap"
                decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size)
                if (decoded == null) {
                    Log.e(tag, "Native portrait post-process stage=$stage: decode returned null (bytes=${rawBytes.size})")
                    return@withContext "Saved original photo (portrait decode failed)"
                }
                stage = "orient_bitmap"
                upright = rotateBitmapForExifOrientation(decoded!!, orientation)
                if (upright !== decoded) decoded!!.recycle()

                stage = "post_process"
                outcome = applyPortraitPostProcessing(upright!!, state)
                val beauty = state.settings.portraitFaceBeautyLevel.coerceIn(0f, 1f)
                if (outcome!!.blurApplied || beauty > 0.01f) {
                    stage = "overwrite_jpeg"
                    val written = context.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                        outcome!!.bitmap.compress(Bitmap.CompressFormat.JPEG, 94, out)
                    } ?: false
                    if (!written) {
                        Log.e(tag, "Native portrait post-process stage=$stage: compress returned false for uri=$uri")
                    } else if (exifTags.isNotEmpty()) {
                        applyExifTagsToUri(uri, exifTags)
                    }
                }
                outcome!!.statusToast
            } catch (t: Throwable) {
                Log.e(tag, "Native Camera2 portrait post-process failed at stage=$stage; keeping original JPEG", t)
                "Saved original photo (portrait processing failed)"
            } finally {
                val outBmp = outcome?.bitmap
                if (outBmp != null && outBmp !== upright && !outBmp.isRecycled) outBmp.recycle()
                if (upright != null && !upright!!.isRecycled) upright!!.recycle()
                if (decoded != null && decoded !== upright && !decoded!!.isRecycled) decoded!!.recycle()
            }
        }

    private fun extractExifTags(jpegBytes: ByteArray): Map<String, String> = runCatching {
        val exif = android.media.ExifInterface(java.io.ByteArrayInputStream(jpegBytes))
        val out = LinkedHashMap<String, String>()
        for (tag in PRESERVED_EXIF_TAGS) {
            val value = exif.getAttribute(tag)
            if (!value.isNullOrEmpty()) {
                out[tag] = value
            }
        }
        out
    }.getOrDefault(emptyMap())

    private fun applyExifTagsToUri(
        uri: Uri,
        tags: Map<String, String>,
        normalizeOrientation: Boolean = true
    ) {
        try {
            context.contentResolver.openFileDescriptor(uri, "rw")?.use { pfd ->
                val exif = android.media.ExifInterface(pfd.fileDescriptor)
                for ((k, v) in tags) {
                    exif.setAttribute(k, v)
                }
                if (normalizeOrientation) {
                    exif.setAttribute(
                        android.media.ExifInterface.TAG_ORIENTATION,
                        android.media.ExifInterface.ORIENTATION_NORMAL.toString()
                    )
                }
                exif.saveAttributes()
            }
        } catch (err: Throwable) {
            Log.w(tag, "Could not preserve EXIF tags on portrait output uri=$uri", err)
        }
    }

    private fun rotateBitmapForExifOrientation(src: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            android.media.ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            android.media.ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            android.media.ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            android.media.ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            android.media.ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            android.media.ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postScale(-1f, 1f)
                matrix.postRotate(270f)
            }
            android.media.ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postScale(-1f, 1f)
                matrix.postRotate(90f)
            }
            else -> return src
        }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
    }

    /**
     * Normalizes a saved JPEG to upright pixels and enforces the requested selfie mirror state.
     * CameraX/Camera2 may encode reflection only in EXIF; this bakes that transform into pixels
     * so apps that ignore EXIF still display the same final image as the mirrored viewfinder.
     */
    private suspend fun normalizeSavedJpegMirror(uri: Uri, desiredMirror: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            var decoded: Bitmap? = null
            var upright: Bitmap? = null
            var output: Bitmap? = null
            try {
                val rawBytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: return@withContext false
                val exifTags = extractExifTags(rawBytes)
                val orientation = runCatching {
                    android.media.ExifInterface(java.io.ByteArrayInputStream(rawBytes))
                        .getAttributeInt(
                            android.media.ExifInterface.TAG_ORIENTATION,
                            android.media.ExifInterface.ORIENTATION_NORMAL
                        )
                }.getOrDefault(android.media.ExifInterface.ORIENTATION_NORMAL)
                val alreadyMirrored = orientation == android.media.ExifInterface.ORIENTATION_FLIP_HORIZONTAL ||
                    orientation == android.media.ExifInterface.ORIENTATION_FLIP_VERTICAL ||
                    orientation == android.media.ExifInterface.ORIENTATION_TRANSPOSE ||
                    orientation == android.media.ExifInterface.ORIENTATION_TRANSVERSE

                decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size)
                    ?: return@withContext false
                upright = rotateBitmapForExifOrientation(decoded!!, orientation)
                val needsPixelFlip = alreadyMirrored != desiredMirror
                output = if (needsPixelFlip) {
                    val mirror = Matrix().apply { postScale(-1f, 1f) }
                    Bitmap.createBitmap(upright!!, 0, 0, upright!!.width, upright!!.height, mirror, true)
                } else {
                    upright
                }

                val written = context.contentResolver.openOutputStream(uri, "wt")?.use { stream ->
                    output!!.compress(Bitmap.CompressFormat.JPEG, 98, stream)
                } ?: false
                if (written) applyExifTagsToUri(uri, exifTags)
                Log.i(
                    hiResTag,
                    "JPEG output normalized: mirror=$desiredMirror exifMirror=$alreadyMirrored " +
                        "size=${output?.width}x${output?.height} uri=$uri"
                )
                written
            } catch (t: Throwable) {
                Log.e(hiResTag, "Failed normalizing saved JPEG mirror state", t)
                false
            } finally {
                if (output != null && output !== upright) output?.recycle()
                if (upright != null) upright?.recycle()
                if (decoded != null && decoded !== upright) decoded?.recycle()
            }
        }

    private fun mirrorBitmapHorizontallyInPlace(bitmap: Bitmap) {
        check(bitmap.isMutable) { "Night-mode output bitmap must be mutable for in-place mirroring" }
        val row = IntArray(bitmap.width)
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
            var left = 0
            var right = row.lastIndex
            while (left < right) {
                val tmp = row[left]
                row[left] = row[right]
                row[right] = tmp
                left++
                right--
            }
            bitmap.setPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
        }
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
            val uri = try {
                context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)
            } catch (t: Throwable) {
                Log.e(tag, "MediaStore insert failed for bitmap ${bitmap.width}x${bitmap.height}", t)
                null
            } ?: return@withContext null
            val ok = try {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 94, out)
                } ?: run {
                    Log.e(tag, "MediaStore openOutputStream returned null for uri=$uri")
                    false
                }
            } catch (t: Throwable) {
                Log.e(tag, "MediaStore JPEG encode/write failed for uri=$uri (${bitmap.width}x${bitmap.height})", t)
                false
            }
            if (ok) uri else {
                runCatching { context.contentResolver.delete(uri, null, null) }
                null
            }
        }

    private suspend fun saveJpegBytesToMediaStore(bytes: ByteArray, prefix: String): Uri? =
        withContext(Dispatchers.IO) {
            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val cv = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "$prefix$timestamp")
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/ProCamera")
                }
            }
            val uri = try {
                context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)
            } catch (t: Throwable) {
                Log.e(tag, "MediaStore insert failed for original JPEG fallback (${bytes.size} bytes)", t)
                null
            } ?: return@withContext null
            val ok = try {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(bytes)
                    out.flush()
                    true
                } ?: run {
                    Log.e(tag, "MediaStore openOutputStream returned null for fallback uri=$uri")
                    false
                }
            } catch (t: Throwable) {
                Log.e(tag, "MediaStore original JPEG fallback write failed for uri=$uri (${bytes.size} bytes)", t)
                false
            }
            if (ok) uri else {
                runCatching { context.contentResolver.delete(uri, null, null) }
                null
            }
        }

    /**
     * Starts video recording through the REAL YUV_420_888 -> GPU GLSL -> MediaCodec AVC -> MediaMuxer pipeline.
     * - For standalone or logical-zoom-ratio cameras: attaches analyzer directly to CameraX YUV_420_888 ImageAnalysis
     *   (zero competing Preview use cases, live PreviewView stays uninterrupted).
     * - For hidden physical cameras requiring OutputConfiguration.setPhysicalCameraId(): opens native Camera2
     *   ImageReader(YUV_420_888) session feeding the exact same GPU pipeline.
     * - NEVER silently falls back to unprocessed CameraX Recorder!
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
        latestCameraUiState = state
        // Strict native Camera2 Surface -> MediaRecorder path for Slow Motion & Time-Lapse
        if (state.isNativeSurfaceVideoActive || nativeVideoRecorder.isPreviewing) {
            if (nativeVideoRecorder.isRecording || isCapturingHiRes) return
            nativeVideoOnSaved = onSaved
            nativeVideoOnError = onError
            if (state.settings.shutterSound && audioManager.ringerMode != AudioManager.RINGER_MODE_SILENT) {
                runCatching { mediaActionSound?.play(MediaActionSound.START_VIDEO_RECORDING) }
            }
            val fallbackDisplayRotDeg = rotationEnumToDegrees(
                latestYuvPreviewView?.display?.rotation
                    ?: latestPreviewView?.display?.rotation
                    ?: Surface.ROTATION_0
            )
            val recordingDisplayRotDeg = resolveRecordingDisplayRotationDegrees(fallbackDisplayRotDeg)
            nativeVideoRecorder.startRecording(
                onStarted = {
                    scope.launch {
                        onStarted()
                    }
                },
                onError = { err ->
                    scope.launch {
                        nativeVideoOnSaved = null
                        nativeVideoOnError = null
                        onError(err)
                    }
                },
                displayRotationDegOverride = recordingDisplayRotDeg
            )
            return
        }

        val hotSwapFromPreview = yuvVideoPipeline.isPreviewing
        if (hotSwapFromPreview && (usingYuvVideoRecording || isCapturingHiRes || isSwitchingYuvPreviewToRecord)) return
        if (!hotSwapFromPreview && (usingYuvVideoRecording || yuvVideoPipeline.isBusy || isCapturingHiRes)) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            onError("YUV GPU video pipeline requires Android 8.0+ (API 26)")
            return
        }

        val activeRear = resolveActiveRearLens(state.selectedRearLensIndex)
        val targetLens = if (state.isFrontCamera) discoveryReport.frontLens else activeRear
        val effectiveVideoRes = if (state.activeMoreSubMode == MoreSubMode.PORTRAIT_VIDEO &&
            targetLens?.supportedVideoConfigs?.any { it.resolution == VideoResolution.RES_1080P && it.verifiedYuvStream } == true
        ) {
            VideoResolution.RES_1080P
        } else {
            state.videoResolution
        }
        val matchedConfig = resolveVerifiedVideoConfig(targetLens, effectiveVideoRes)

        if (matchedConfig == null || !matchedConfig.verifiedYuvStream) {
            val msg = "No verified YUV_420_888 stream available for ${effectiveVideoRes.label} on this lens"
            Log.e(yuvTag, msg)
            onError(msg)
            return
        }

        val alreadyNativeYuvSession = usingNativeCam2Session && specialCapture.isNativePhysicalSessionActive()
        val requiresPhysicalIdSession = !state.isFrontCamera &&
            requiresNativeCamera2LensSession(targetLens)

        // CameraX may silently negotiate a smaller YUV stream than the one requested by its
        // ResolutionSelector. Compare the actual sensor input against the verified YUV source,
        // never against the encoded 4K output canvas.
        val cameraXAnalysisSize = if (!requiresPhysicalIdSession) {
            yuvImageAnalysis?.resolutionInfo?.resolution
        } else null
        val cameraXMatchesRequested = cameraXAnalysisSize?.let {
            it.width == matchedConfig.width && it.height == matchedConfig.height
        } == true

        // If CameraX cannot deliver the exact YUV dimensions, reopen the rear sensor through
        // Camera2 ImageReader at the exact verified stream size instead of exporting 1080p/4:3.
        val needNativePhysicalSession = alreadyNativeYuvSession || requiresPhysicalIdSession ||
            (!state.isFrontCamera && targetLens != null && !cameraXMatchesRequested)

        if (state.isFrontCamera && !alreadyNativeYuvSession && !cameraXMatchesRequested) {
            val actual = cameraXAnalysisSize?.let { "${it.width}x${it.height}" } ?: "unavailable"
            val msg = "Front camera YUV stream is ${actual}; exact ${matchedConfig.width}x${matchedConfig.height} is required. No lower-resolution MP4 was created."
            Log.e(yuvTag, msg)
            onError(msg)
            return
        }

        val negotiatedCamXSize = if (!needNativePhysicalSession) cameraXAnalysisSize else null
        val inputW = matchedConfig.width
        val inputH = matchedConfig.height
        // The sensor input and MP4 output are deliberately separate for Camera Pro-style
        // 8 MP 4:3 -> UHD recording. The YUV stream stays at its real sensor dimensions.
        val targetW = matchedConfig.outputWidth
        val targetH = matchedConfig.outputHeight
        val requestedResLabel = "${state.videoResolution.label} (YUV ${inputW}x${inputH} -> MP4 ${targetW}x${targetH})"
        requestedVsActualVideoSummary = when {
            needNativePhysicalSession ->
                "YUV=${inputW}x${inputH} -> Camera2 exact; MP4=${targetW}x${targetH}"
            negotiatedCamXSize != null &&
                (negotiatedCamXSize.width != inputW || negotiatedCamXSize.height != inputH) ->
                "YUV req=${inputW}x${inputH} -> camx=${negotiatedCamXSize.width}x${negotiatedCamXSize.height}; MP4=${targetW}x${targetH}"
            else -> "YUV input=${inputW}x${inputH} -> MP4=${targetW}x${targetH}"
        }

        val targetFps = if (matchedConfig.supportedFps.contains(state.videoFrameRate)) {
            state.videoFrameRate.value
        } else {
            matchedConfig.supportedFps.firstOrNull()?.value ?: 30
        }
        val bitrate = matchedConfig.maxBitrateBps
        val displayRotDeg = rotationEnumToDegrees(
            latestYuvPreviewView?.display?.rotation
                ?: latestPreviewView?.display?.rotation
                ?: Surface.ROTATION_0
        )
        val recordingDisplayRotDeg = resolveRecordingDisplayRotationDegrees(displayRotDeg)
        val metaCamId = targetLens?.physicalId ?: targetLens?.cameraId
        val orientationHint = computeOrientationHint(
            cameraId = metaCamId,
            isFront = state.isFrontCamera,
            displayRotDeg = recordingDisplayRotDeg
        )
        val previewOrientationHint = computeOrientationHint(
            cameraId = metaCamId,
            isFront = state.isFrontCamera,
            displayRotDeg = displayRotDeg
        )
        latestYuvPreviewDisplayRotation = displayRotDeg
        latestYuvPreviewOrientationHint = previewOrientationHint
        val probeChars = metaCamId?.let { id ->
            runCatching {
                (context.getSystemService(Context.CAMERA_SERVICE) as CameraManager).getCameraCharacteristics(id)
            }.getOrNull()
        }

        usingYuvVideoRecording = true
        activeYuvRecordingFps = targetFps
        activeYuvRecordingOutputWidth = targetW
        activeYuvRecordingOutputHeight = targetH
        activeYuvRecordingResolution = state.videoResolution
        lastYuvStageLabel = "Preparing"
        lastVideoPipelineStatus = "Starting YUV_420_888 input ${inputW}x${inputH} -> MP4 ${targetW}x${targetH} @ ${targetFps}fps"

        if (state.settings.shutterSound && audioManager.ringerMode != AudioManager.RINGER_MODE_SILENT) {
            runCatching { mediaActionSound?.play(MediaActionSound.START_VIDEO_RECORDING) }
        }

        // Resolve LOG profile + 10-bit HEVC + strict non-double-LUT routing
        val logProfile = state.activeLogProfile
        val prefer10BitHevc = state.activeMoreSubMode == MoreSubMode.PRO_VIDEO && state.settings.proVideo10BitHevc
        val preset = state.activeLutPreset
        val (_, applyToEncoder) = BuiltInLuts.resolveLutRouting(
            lutEnabled = state.settings.proVideoLutEnabled,
            lutPreset = preset,
            monitoringLutEnabled = state.settings.proVideoMonitoringLut,
            bakedLutEnabled = state.settings.proVideoBakedLut,
            activeLogProfile = logProfile
        )
        val bakedLutData = if (applyToEncoder && preset != null) {
            runCatching { lutRepository.loadLutSync(preset.id) }.getOrNull()
        } else null
        val bakedLutName = if (bakedLutData != null) preset?.name else null

        Log.i(
            yuvTag,
            "Requesting YUV recording: lens=${targetLens?.identityKey} route=$activeLensRouteLabel " +
                "nativeLensRoute=$needNativePhysicalSession yuvInput=${inputW}x${inputH} " +
                "mp4Output=${targetW}x${targetH}@${targetFps}fps bitrate=$bitrate " +
                "deviceRot=$recordingDisplayRotDeg displayRot=$displayRotDeg " +
                "orientationHint=$orientationHint previewOrientHint=$previewOrientationHint " +
                "log=${logProfile.shortLabel} prefer10b=$prefer10BitHevc bakedLut=${bakedLutName ?: "none"} " +
                "encoder=${matchedConfig.encoderName}"
        )

        val isPortraitVideo = state.activeMoreSubMode == MoreSubMode.PORTRAIT_VIDEO
        val beautyForVideo = if (isPortraitVideo) state.settings.portraitFaceBeautyLevel.coerceIn(0f, 1f) else 0f
        val bokehForVideo = if (isPortraitVideo) state.portraitBlurLevel.coerceIn(0f, 1f) else 0f

        val dispatchCapsUpdate = {
            scope.launch {
                val activeCam = camera
                val activeNat = activeNativeRearLens
                when {
                    usingNativeCam2Session && activeNat != null -> onCapsCallback?.invoke(queryHardwareCapsNative(activeNat))
                    activeCam != null -> onCapsCallback?.invoke(queryHardwareCaps(activeCam, state.isFrontCamera, activeRear))
                }
            }
        }

        val posLockActive = isPositionLockActiveForVideo(state)
        yuvVideoPipeline.setPositionLockState(posLockActive, state.topOffZoomFactor)
        val gyroActiveForRecording = if (state.settings.videoStabilization || posLockActive) {
            val ok = gyroTracker.start()
            Log.i(
                "[EIS+]",
                "Recording start EIS+: enabled=true posLock=$posLockActive gyroActive=$ok " +
                    "tsSrc=${if (targetLens?.isTimestampSourceRealtime == true) "REALTIME" else "UNKNOWN"} " +
                    "sensorOrient=${targetLens?.sensorOrientation ?: if (state.isFrontCamera) 270 else 90} " +
                    "zoom=${"%.2f".format(Locale.US, state.zoomRatio)}x (${gyroTracker.status})"
            )
            ok
        } else {
            gyroTracker.stop()
            Log.i("[EIS+]", "Recording start EIS+: disabled by user")
            false
        }

        specialCapture.setNativeVideoHdrEnabled(state.settings.hdrEnabled)
        yuvVideoPipeline.setAdaptiveShadowConfig(enabled = false, hardwareHdrActive = false)
        yuvVideoPipeline.onAutoMeteringRegionsChanged = null
        yuvVideoPipeline.maxAeRegionsForAutoMetering = 0

        val onStageChangedLambda: (YuvPipelineStage, String) -> Unit = { stage, _ ->
            lastYuvStageLabel = "${stage.stepNumber}/6: ${stage.label}"
            dispatchCapsUpdate()
        }
        val onReadyLambda: () -> Unit = {
            scope.launch {
                val liveState = latestCameraUiState ?: state
                yuvVideoPipeline.updateVideoEdit(
                    if (liveState.isYuvVideoActive) liveState.videoEdit else VideoEditParams.NEUTRAL
                )
                if (needNativePhysicalSession && targetLens != null && specialCapture.isNativePhysicalSessionActive()) {
                    // The live YUV session already targets the processed viewfinder. Re-attach
                    // immediately (zero Camera2 reopen and zero EGL teardown on hot-swap!).
                    specialCapture.attachYuvPipelineToActiveSession(
                        yuvVideoPipeline,
                        orientationHint,
                        eisPlusActive = gyroActiveForRecording
                    )
                    usingNativeCam2Session = true
                    activeNativeRearLens = targetLens
                    onStarted()
                } else if (needNativePhysicalSession && targetLens != null) {
                    specialCapture.stopNativeYuvVideoSession()
                    releaseTempNativeSurface()
                    usingNativeCam2Session = false
                    activeNativeRearLens = null
                    cameraProvider?.unbindAll()
                    camera = null
                    boundLensKey = ""

                    // The processed YUV EGL output supplies the visible preview; no PRIVATE surface
                    // is attached to the sensor session.
                    val previewSurface: Surface? = null

                    val startNative: (Surface?) -> Unit = { surf ->
                        specialCapture.startNativeYuvVideoSession(
                            lens = targetLens,
                            previewSurface = surf,
                            yuvWidth = inputW,
                            yuvHeight = inputH,
                            targetFps = targetFps,
                            displayRotationDegrees = displayRotDeg,
                            pipeline = yuvVideoPipeline,
                            // If software gyro sampling failed, let Camera2 stabilize the
                            // recording stream; never enable HAL and GPU EIS simultaneously.
                            videoStabilizationEnabled = !posLockActive &&
                                state.settings.videoStabilization &&
                                !gyroActiveForRecording && targetLens.supportsVideoStabilization,
                            eisPlusActive = gyroActiveForRecording,
                            initialZoomRatio = if (posLockActive) 1.0f else state.zoomRatio,
                            includeYuvOutput = true,
                            includeJpegOutput = false,
                            includeYuvInRepeatingRequest = true,
                            useRecordTemplate = true,
                            onActivePhysicalId = { physId ->
                                activePhysicalIdVerified = physId
                                dispatchCapsUpdate()
                            },
                            onStarted = {
                                usingNativeCam2Session = true
                                activeNativeRearLens = targetLens
                                yuvVideoPipeline.maxAeRegionsForAutoMetering = specialCapture.getActiveMaxAeRegions()
                                onStarted()
                            },
                            onError = { err ->
                                Log.e(yuvTag, "Native physical YUV session failed: $err")
                                usingYuvVideoRecording = false
                                usingNativeCam2Session = false
                                lastLensSwitchError = err
                                lastVideoPipelineStatus = "ERROR: $err"
                                yuvVideoPipeline.abort()
                                releaseTempNativeSurface()
                                dispatchCapsUpdate()
                                onError(err)
                            }
                        )
                    }

                    startNative(previewSurface)
                } else {
                    val analysis = yuvImageAnalysis
                    if (analysis == null) {
                        usingYuvVideoRecording = false
                        lastVideoPipelineStatus = "ERROR: YUV ImageAnalysis not bound"
                        yuvVideoPipeline.abort()
                        dispatchCapsUpdate()
                        onError("YUV ImageAnalysis not ready — please retry")
                        return@launch
                    }
                    analysis.setAnalyzer(yuvAnalyzerExecutor) { imageProxy ->
                        // Guarantees imageProxy.close() inside finally
                        yuvVideoPipeline.submitYuvFrame(imageProxy)
                    }
                    onStarted()
                }
            }
        }
        val onSavedLambda: (Uri, YuvPipelineStats?) -> Unit = { uri, stats ->
            usingYuvVideoRecording = false
            if (stats != null) {
                lastVideoPipelineStatus = stats.toSummaryLine()
                requestedVsActualVideoSummary =
                    "yuv=${inputW}x${inputH} actualIn=${stats.actualInputWidth}x${stats.actualInputHeight} " +
                        "configuredMp4=${targetW}x${targetH} enc=${stats.encoderWidth}x${stats.encoderHeight} " +
                        "finalMp4=${stats.finalMp4Width}x${stats.finalMp4Height}"
                Log.i(yuvTag, "Saved clip summary: ${stats.toSummaryLine()}")
            }
            dispatchCapsUpdate()
            val toast = if (stats != null) {
                val logBadge = if (stats.logProfileLabel != "Off") " · ${stats.logProfileLabel}" else ""
                val lutBadge = if (!stats.bakedLutName.isNullOrBlank()) " · Baked LUT" else ""
                val outW = if (stats.finalMp4Width > 0) stats.finalMp4Width else stats.encoderWidth
                val outH = if (stats.finalMp4Height > 0) stats.finalMp4Height else stats.encoderHeight
                "Saved ${outW}×${outH} ${stats.colorSpaceLabel} ${stats.bitDepth}b$logBadge$lutBadge"
            } else {
                "YUV video saved"
            }
            onSaved(uri, toast)
        }
        val onErrorLambda: (String) -> Unit = { err ->
            usingYuvVideoRecording = false
            lastVideoPipelineStatus = "ERROR: $err"
            Log.e(yuvTag, "YUV video recording failed: $err")
            dispatchCapsUpdate()
            onError(err)
        }

        yuvVideoPipeline.updateAdaptiveLensOptics(
            AdaptiveLensOptics.fromFocalLength(
                eqFocalLength35mm = targetLens?.focalLength35mmEquiv,
                isFrontCamera = state.isFrontCamera,
                isUltraWideHint = !state.isFrontCamera && targetLens?.lensType == LensType.ULTRA_WIDE,
                isTelephotoHint = !state.isFrontCamera && targetLens?.lensType == LensType.TELEPHOTO
            )
        )
        if (hotSwapFromPreview) {
            val startedHotSwap = yuvVideoPipeline.transitionPreviewToRecording(
                width = targetW,
                height = targetH,
                fps = targetFps,
                bitrateBps = bitrate,
                orientationHint = orientationHint,
                previewRotationDegrees = previewOrientationHint,
                recordAudio = hasAudioPermission && state.settings.recordAudio,
                logProfile = logProfile,
                prefer10BitHevc = prefer10BitHevc,
                bakedLutData = bakedLutData,
                bakedLutName = bakedLutName,
                bakedLutIntensity = state.settings.proVideoLutIntensity,
                beautyLevel = beautyForVideo,
                bokehLevel = bokehForVideo,
                cameraId = targetLens?.cameraId ?: "",
                physicalId = targetLens?.physicalId,
                requestedResolutionLabel = requestedResLabel,
                cameraCharacteristics = probeChars,
                previewWidth = latestYuvPreviewWidth,
                previewHeight = latestYuvPreviewHeight,
                isFrontCamera = state.isFrontCamera,
                mirrorPreview = state.isFrontCamera && state.settings.mirrorSelfie,
                gyroTracker = gyroTracker,
                enableGyroEis = gyroActiveForRecording,
                focalLengthPx = OpticalCalibrationMath.computeFocalLengthPx(targetLens, inputW, inputH),
                sensorOrientationDegrees = targetLens?.sensorOrientation ?: if (state.isFrontCamera) 270 else 90,
                isTimestampSourceRealtime = targetLens?.isTimestampSourceRealtime == true,
                initialZoomRatio = if (posLockActive) 1.0f else state.zoomRatio,
                portraitEngine = if (isPortraitVideo) portraitAiEngine else null,
                bokehStyle = state.activePortraitBokehStyle,
                videoEdit = state.videoEdit,
                onStageChanged = onStageChangedLambda,
                onReady = onReadyLambda,
                onSaved = onSavedLambda,
                onError = onErrorLambda
            )
            if (startedHotSwap) {
                return
            }
            // Rare fallback if live preview EGL context was not yet ready
            usingYuvVideoRecording = false
            isSwitchingYuvPreviewToRecord = true
            yuvVideoPipeline.stopPreview {
                scope.launch {
                    isSwitchingYuvPreviewToRecord = false
                    startVideoRecording(lifecycleOwner, state, hasAudioPermission, onStarted, onSaved, onError)
                }
            }
            return
        }

        yuvVideoPipeline.prepareAndStart(
            width = targetW,
            height = targetH,
            fps = targetFps,
            bitrateBps = bitrate,
            orientationHint = orientationHint,
            previewRotationDegrees = previewOrientationHint,
            recordAudio = hasAudioPermission && state.settings.recordAudio,
            logProfile = logProfile,
            prefer10BitHevc = prefer10BitHevc,
            bakedLutData = bakedLutData,
            bakedLutName = bakedLutName,
            bakedLutIntensity = state.settings.proVideoLutIntensity,
            beautyLevel = beautyForVideo,
            bokehLevel = bokehForVideo,
            cameraId = targetLens?.cameraId ?: "",
            physicalId = targetLens?.physicalId,
            requestedResolutionLabel = requestedResLabel,
            cameraCharacteristics = probeChars,
            previewSurface = latestYuvPreviewSurface?.takeIf { it.isValid },
            previewWidth = latestYuvPreviewWidth,
            previewHeight = latestYuvPreviewHeight,
            isFrontCamera = state.isFrontCamera,
            // Match the front-camera viewfinder to the saved mirror-style selfie output.
            mirrorPreview = state.isFrontCamera && state.settings.mirrorSelfie,
            gyroTracker = gyroTracker,
            enableGyroEis = gyroActiveForRecording,
            focalLengthPx = OpticalCalibrationMath.computeFocalLengthPx(targetLens, inputW, inputH),
            sensorOrientationDegrees = targetLens?.sensorOrientation ?: if (state.isFrontCamera) 270 else 90,
            isTimestampSourceRealtime = targetLens?.isTimestampSourceRealtime == true,
            initialZoomRatio = if (posLockActive) 1.0f else state.zoomRatio,
            portraitEngine = if (isPortraitVideo) portraitAiEngine else null,
            bokehStyle = state.activePortraitBokehStyle,
            videoEdit = if (state.isYuvVideoActive) state.videoEdit else VideoEditParams.NEUTRAL,
            onStageChanged = onStageChangedLambda,
            onReady = onReadyLambda,
            onSaved = onSavedLambda,
            onError = onErrorLambda
        )
    }

    fun stopVideoRecording(playSound: Boolean) {
        if (nativeVideoRecorder.isRecording) {
            val savedCb = nativeVideoOnSaved
            val errorCb = nativeVideoOnError
            nativeVideoOnSaved = null
            nativeVideoOnError = null
            if (playSound && audioManager.ringerMode != AudioManager.RINGER_MODE_SILENT) {
                runCatching { mediaActionSound?.play(MediaActionSound.STOP_VIDEO_RECORDING) }
            }
            scope.launch {
                val res = nativeVideoRecorder.stopRecording()
                res.onSuccess { video ->
                    lastVideoPipelineStatus = video.toastMessage
                    requestedVsActualVideoSummary =
                        "${video.modeLabel} ${video.width}x${video.height} " +
                            "(${String.format(Locale.US, "%.1f", video.captureFps)} -> ${video.playbackFps}fps, " +
                            "frames=${video.encodedFrames}, drop=${video.droppedFrames}, dur=${video.durationMs}ms)"
                    savedCb?.invoke(video.uri, video.toastMessage)
                }.onFailure { err ->
                    lastVideoPipelineStatus = "ERROR: ${err.message}"
                    errorCb?.invoke(err.localizedMessage ?: "Failed to finalize native video recording")
                }
            }
            return
        }

        if (usingYuvVideoRecording || yuvVideoPipeline.isBusy) {
            yuvImageAnalysis?.clearAnalyzer()
            if (usingNativeCam2Session) {
                specialCapture.attachYuvPipelineToActiveSession(null, 0)
            }
            val liveStateForStop = latestCameraUiState ?: latestYuvPreviewState
            val canKeepPreviewAlive = liveStateForStop?.isVideoActive == true &&
                specialCapture.isNativePhysicalSessionActive() &&
                latestYuvPreviewSurface?.isValid == true
            // Keep usingYuvVideoRecording = true until async muxer finalization finishes
            yuvVideoPipeline.stop(keepPreviewAlive = canKeepPreviewAlive) {
                scope.launch {
                    usingYuvVideoRecording = false
                    if (canKeepPreviewAlive && yuvVideoPipeline.isPreviewing) {
                        val liveState = latestCameraUiState ?: liveStateForStop
                        if (liveState != null) {
                            yuvVideoPipeline.updateVideoEdit(
                                if (liveState.isYuvVideoActive) liveState.videoEdit else VideoEditParams.NEUTRAL
                            )
                            val eisActiveNow = (liveState.settings.videoStabilization || isPositionLockActiveForVideo(liveState)) &&
                                gyroTracker.isActive
                            specialCapture.attachYuvPipelineToActiveSession(
                                yuvVideoPipeline,
                                latestYuvPreviewOrientationHint,
                                eisPlusActive = eisActiveNow
                            )
                            usingNativeCam2Session = true
                            latestYuvPreviewLens?.let { activeNativeRearLens = it }
                            lastYuvStageLabel = "YUV GPU viewfinder active"
                        }
                    } else if (specialCapture.isNativePhysicalSessionActive()) {
                        restartYuvPreviewAfterRecording()
                    }
                }
            }
        }
        if (playSound && audioManager.ringerMode != AudioManager.RINGER_MODE_SILENT) {
            runCatching { mediaActionSound?.play(MediaActionSound.STOP_VIDEO_RECORDING) }
        }
    }

    /**
     * Retain a private Camera2 preview Surface while the CameraX provider is still bound.
     * PreviewView uses TextureView in COMPATIBLE mode; CameraX unbind can tear down the child
     * before a subsequent getChildAt(0), so the Surface must be created before unbindAll().
     */
    private fun createNativePreviewSurface(
        previewView: PreviewView,
        width: Int,
        height: Int
    ): Surface? {
        val textureView = (0 until previewView.childCount)
            .mapNotNull { index -> previewView.getChildAt(index) as? TextureView }
            .firstOrNull { it.isAttachedToWindow && it.isAvailable && it.surfaceTexture != null }
            ?: run {
                Log.w(lensTag, "No live PreviewView TextureView available before CameraX unbind")
                return null
            }
        val texture = textureView.surfaceTexture ?: return null
        return runCatching {
            texture.setDefaultBufferSize(width, height)
            Surface(texture).also { surface ->
                tempNativePreviewSurface = surface
                Log.i(
                    lensTag,
                    "Retained TextureView Surface before unbind: valid=${surface.isValid}, " +
                        "viewAttached=${textureView.isAttachedToWindow}"
                )
            }
        }.onFailure {
            Log.e(lensTag, "Unable to retain PreviewView TextureView surface", it)
        }.getOrNull()
    }

    private fun releaseTempNativeSurface() {
        runCatching { tempNativePreviewSurface?.release() }
        tempNativePreviewSurface = null
    }

    fun release() {
        _instantPhotoPreviewActive.value = false
        _instantNativePreviewVisible.value = false
        _instantNativePreviewIsUltraWide.value = false
        latestInstantLensPreviewView?.setActiveUltraWide(false)
        runCatching { latestInstantLensPreviewView?.releasePreviewSurfaces() }
        val thermalListener = thermalStatusListener
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && thermalListener is PowerManager.OnThermalStatusChangedListener) {
            runCatching { powerManager?.removeThermalStatusListener(thermalListener) }
        }
        setDeviceOrientationTrackingEnabled(false)
        unregisterTiltSensor()
        runCatching { gyroTracker.close() }
        runCatching {
            yuvImageAnalysis?.clearAnalyzer()
            portraitImageAnalysis?.clearAnalyzer()
            portraitImageAnalysis = null
            specialCapture.stopBackground3APrewarm("engine_release")
            if (usingNativeCam2Session || specialCapture.isNativePhysicalSessionActive()) {
                specialCapture.stopNativeYuvVideoSession()
            }
            releaseTempNativeSurface()
            releaseYuvPreviewSurface()
            if (usingYuvVideoRecording || yuvVideoPipeline.isBusy) {
                yuvVideoPipeline.abort()
            }
            nativeVideoRecorder.release()
        }
        synchronized(zoomDispatchLock) {
            pendingZoomRatio = null
            zoomDispatchScheduled = false
        }
        synchronized(nativeZoomLock) {
            pendingNativeZoomRatio = null
            nativeZoomScheduled = false
        }
        scopeJob.cancel()
        if (nativeZoomThreadDelegate.isInitialized()) {
            runCatching { nativeZoomThread.quitSafely() }
        }
        lastAppliedZoomRatio = null
        usingYuvVideoRecording = false
        usingNativeCam2Session = false
        activeNativeRearLens = null
        boundNativeSurfaceMode = null
        boundTimeLapseIntervalSec = null
        panoFrames.forEach { runCatching { it.recycle() } }
        panoFrames.clear()
        if (yuvAnalyzerExecutorDelegate.isInitialized()) {
            runCatching { yuvAnalyzerExecutor.shutdown() }
        }
        if (portraitAnalyzerExecutorDelegate.isInitialized()) {
            runCatching { portraitAnalyzerExecutor.shutdown() }
        }
        runCatching { portraitAiEngine.close() }
        runCatching { depthAnythingV2Engine.close() }
        runCatching { aiZoomEngine.close() }
        runCatching { mediaActionSound?.release() }
        runCatching { cameraProvider?.unbindAll() }
    }

    private fun mapImageFlashMode(mode: FlashMode): Int = when (mode) {
        FlashMode.OFF -> ImageCapture.FLASH_MODE_OFF
        FlashMode.ON -> ImageCapture.FLASH_MODE_ON
        FlashMode.AUTO -> ImageCapture.FLASH_MODE_AUTO
        FlashMode.ALWAYS_ON -> ImageCapture.FLASH_MODE_OFF
    }

    fun updateDisplayRotation(displayRotEnum: Int, state: CameraUiState) {
        preview?.targetRotation = displayRotEnum
        imageCapture?.targetRotation = displayRotEnum
        // Keep CameraX YUV frame metadata in the same display-orientation domain as Preview
        // and the MP4 orientation hint, including rotations that happen after binding.
        yuvImageAnalysis?.targetRotation = displayRotEnum
        val displayRotDeg = rotationEnumToDegrees(displayRotEnum)
        latestInstantLensPreviewView?.let { view ->
            view.post { if (latestInstantLensPreviewView === view) view.updateDisplayRotation(displayRotEnum) }
        }
        val activeLens = if (state.isFrontCamera) {
            discoveryReport.frontLens
        } else {
            latestYuvPreviewLens ?: activeNativeRearLens ?: resolveActiveRearLens(state.selectedRearLensIndex)
        }
        val camId = activeLens?.physicalId ?: activeLens?.cameraId
        val hint = computeOrientationHint(camId, state.isFrontCamera, displayRotDeg)
        latestYuvPreviewDisplayRotation = displayRotDeg
        latestYuvPreviewOrientationHint = hint
        yuvVideoPipeline.updatePreviewOrientation(
            orientationHint = hint,
            mirrorPreview = state.isFrontCamera && state.settings.mirrorSelfie
        )
    }

    fun updateMirrorPreference(state: CameraUiState) {
        yuvVideoPipeline.updatePreviewOrientation(
            orientationHint = latestYuvPreviewOrientationHint,
            mirrorPreview = state.isFrontCamera && state.settings.mirrorSelfie
        )
    }

    fun setDeviceOrientationTrackingEnabled(enabled: Boolean) {
        if (enabled == deviceOrientationTrackingEnabled) return
        deviceOrientationTrackingEnabled = enabled
        if (enabled) {
            runCatching {
                val listener = deviceOrientationListenerDelegate.value
                if (listener.canDetectOrientation()) {
                    listener.enable()
                }
            }
        } else if (deviceOrientationListenerDelegate.isInitialized()) {
            runCatching { deviceOrientationListenerDelegate.value.disable() }
        }
    }

    private fun resolveRecordingDisplayRotationDegrees(fallbackDisplayRotDeg: Int): Int {
        return if (hasPhysicalDeviceRotation) {
            physicalDeviceRotationDegrees
        } else {
            fallbackDisplayRotDeg
        }
    }

    private fun rotationEnumToDegrees(rotation: Int): Int = when (rotation) {
        Surface.ROTATION_90 -> 90
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 270
        else -> 0
    }

    private fun computeOrientationHint(cameraId: String?, isFront: Boolean, displayRotDeg: Int): Int {
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val sensorOrient = (if (cameraId != null) {
            runCatching {
                cm.getCameraCharacteristics(cameraId).get(CameraCharacteristics.SENSOR_ORIENTATION)
            }.getOrNull()
        } else null) ?: if (isFront) 270 else 90
        return PreviewTransformMath.computeOrientationHint(
            sensorOrientation = sensorOrient,
            displayRotationDegrees = displayRotDeg,
            isFront = isFront
        )
    }

    private fun resolveManualColorTransform(): ColorSpaceTransform {
        specialCapture.activeLensColorTransform()?.let { return it }
        val one = Rational(1, 1)
        val zero = Rational(0, 1)
        return ColorSpaceTransform(
            arrayOf(one, zero, zero, zero, one, zero, zero, zero, one)
        )
    }

    private fun kelvinToRggbGains(kelvin: Int): RggbChannelVector {
        val g = ColorScience.kelvinToLinearRggbGains(kelvin)
        return RggbChannelVector(g[0], g[1], g[2], g[3])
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

    companion object {
        // Explicit EXIF tag names supported on minSdk 24+ without API-28 constant errors.
        private val PRESERVED_EXIF_TAGS = listOf(
            android.media.ExifInterface.TAG_MAKE,
            android.media.ExifInterface.TAG_MODEL,
            android.media.ExifInterface.TAG_DATETIME,
            "DateTimeOriginal",
            "DateTimeDigitized",
            android.media.ExifInterface.TAG_SUBSEC_TIME,
            "SubSecTimeOriginal",
            "SubSecTimeDigitized",
            android.media.ExifInterface.TAG_EXPOSURE_TIME,
            android.media.ExifInterface.TAG_F_NUMBER,
            "ISOSpeedRatings",
            "PhotographicSensitivity",
            android.media.ExifInterface.TAG_FOCAL_LENGTH,
            "FocalLengthIn35mmFilm",
            android.media.ExifInterface.TAG_FLASH,
            android.media.ExifInterface.TAG_WHITE_BALANCE,
            "ColorSpace",
            android.media.ExifInterface.TAG_GPS_LATITUDE,
            android.media.ExifInterface.TAG_GPS_LATITUDE_REF,
            android.media.ExifInterface.TAG_GPS_LONGITUDE,
            android.media.ExifInterface.TAG_GPS_LONGITUDE_REF,
            android.media.ExifInterface.TAG_GPS_ALTITUDE,
            android.media.ExifInterface.TAG_GPS_ALTITUDE_REF,
            android.media.ExifInterface.TAG_GPS_TIMESTAMP,
            android.media.ExifInterface.TAG_GPS_DATESTAMP,
            "ExposureBiasValue",
            "MeteringMode",
            "SceneCaptureType",
            "Software"
        )
    }
}
