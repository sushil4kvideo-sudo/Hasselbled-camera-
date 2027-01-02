package com.example.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.display.DisplayManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.Image
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Display
import android.view.OrientationEventListener
import android.view.Surface
import android.view.TextureView
import android.view.View
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * Multi-lens Special Video engine matching Camera Pro's architecture.
 *
 * Simultaneously previews and records:
 * - 1× Main sensor (with synchronized BOOTTIME AAC audio when permitted)
 * - 0.5× Ultra-Wide sensor (logical physical -> 3-stream logical fallback -> dual CameraDevice fallback -> main-only fallback)
 * - Optional 3.5× Virtual Telephoto track center-cropped and encoded on a dedicated thread from the 1× YUV stream
 *
 * Every sensor enforces <= 2 concurrent Camera2 surfaces (Preview + YUV ImageReader), shares a
 * single CLOCK_BOOTTIME [SpecialVideoRecordingTimeline], drains pre-cutoff frames before stopping
 * repeating requests, and muxes all tracks with [SpatialVideoStore.muxSpecialVideoIntoPrimary].
 */
class SpecialVideoSessionEngine(private val context: Context) {

    enum class ActiveLens(val zoomRatio: Float, val label: String) {
        ULTRA_WIDE(0.5f, "0.5×"),
        MAIN(1.0f, "1×"),
        TELEPHOTO(3.5f, "3.5×"),
    }

    data class SessionState(
        val isActive: Boolean = false,
        val isRecording: Boolean = false,
        val isFinalizing: Boolean = false,
        val activeLens: ActiveLens = ActiveLens.MAIN,
        val isLogicalMultiCamera: Boolean = false,
        val virtualTelephotoEnabled: Boolean = false,
        val resolutionLabel: String = "1080p",
        val statusMessage: String? = null,
        val pair: SpatialVideoPhysicalCameraPair? = null,
        val wideAvailable: Boolean = false,
        val teleAvailable: Boolean = false,
        val wideHasLiveFrame: Boolean = false,
        val mainPreviewScale: Float = 1.0f,
        val fps: Int = 30,
        val stabilizationActive: Boolean = false,
        val recordedLensCount: Int = 0,
        val stateSequence: Long = 0L,
    )

    private data class CopiedYuvFrame(
        val i420: ByteArray,
        val width: Int,
        val height: Int,
        val boottimeUs: Long,
    )

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
    private val timeline = SpecialVideoRecordingTimeline()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var handlerThread: HandlerThread? = null
    private var handler: Handler? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var sessionExecutor: Executor = Executors.newSingleThreadExecutor()

    private var mainDevice: CameraDevice? = null
    private var wideDevice: CameraDevice? = null
    private var mainSession: CameraCaptureSession? = null
    private var wideSession: CameraCaptureSession? = null
    private var mainRequestBuilder: CaptureRequest.Builder? = null
    private var wideRequestBuilder: CaptureRequest.Builder? = null

    private var mainPreviewView: TextureView? = null
    private var widePreviewView: TextureView? = null
    private var mainLayoutListener: View.OnLayoutChangeListener? = null
    private var wideLayoutListener: View.OnLayoutChangeListener? = null
    private var displayListener: DisplayManager.DisplayListener? = null

    private var mainPreviewSurface: Surface? = null
    private var widePreviewSurface: Surface? = null
    private var mainPreviewTexture: SurfaceTexture? = null
    private var widePreviewTexture: SurfaceTexture? = null

    private var mainGlEncoder: SpecialVideoGlEncoder? = null
    private var wideGlEncoder: SpecialVideoGlEncoder? = null
    private var audioPipeline: SyncedAudioPipeline? = null

    private var mainTempFile: File? = null
    private var wideTempFile: File? = null
    private var teleTempFile: File? = null

    private var activePair: SpatialVideoPhysicalCameraPair? = null
    private var fallbackPublicWideCameraId: String? = null
    private var recordSize: Size = Size(1920, 1080)
    private var targetFps: Int = 30
    private var mainAeFpsRange: Range<Int> = Range(24, 30)
    private var wideAeFpsRange: Range<Int> = Range(24, 30)
    private var mainSensorOrientation: Int = 90
    private var wideSensorOrientation: Int = 90
    private var mainTimestampRealtime: Boolean = false
    private var wideTimestampRealtime: Boolean = false
    private var virtualTeleEnabled: Boolean = false
    private var recordAudioEnabled: Boolean = true
    private var currentZoomRatio: Float = 1f
    private var currentOrientationHint: Int = 90
    private var activeLens: ActiveLens = ActiveLens.MAIN
    private var mainActiveArray: Rect? = null
    private var mainMinZoomRatio: Float = 1f
    private var mainMaxDigitalZoom: Float = 8f
    private var mainSupportsEis: Boolean = false
    private var mainSupportsOis: Boolean = false
    private var wideSupportsEis: Boolean = false
    private var wideSupportsOis: Boolean = false
    private var mainAeCompRange: Range<Int>? = null
    private var mainAeCompStep: Float = 1f / 3f
    private var wideAeCompRange: Range<Int>? = null
    private var stabilizationEnabled: Boolean = true
    private var evCompensationStops: Float = 0f
    private var torchEnabled: Boolean = false
    private var usingLogicalPhysicalMode: Boolean = false
    private var usingThreeStreamLogicalFallback: Boolean = false
    private var isMainOnlyFallback: Boolean = false
    private var wideHasLiveFrame: Boolean = false
    @Volatile private var mainMirrorActive: Boolean = false
    @Volatile private var wideMirrorActive: Boolean = false
    private var activeRecordingDisplayRotDeg: Int = 0
    private var activeRecordSize: Size = Size(1920, 1080)
    private var currentPreviewScale: Float = 1.0f
    private var lastRecordedLensCount: Int = 0
    private var orientationListener: OrientationEventListener? = null
    @Volatile private var hasPhysicalOrientation: Boolean = false
    @Volatile private var physicalDeviceRotationDeg: Int = 0

    private val isRecordingFlag = AtomicBoolean(false)
    private val isFinalizingFlag = AtomicBoolean(false)
    private val isStartedFlag = AtomicBoolean(false)
    private val sessionEpoch = AtomicLong(0L)
    private val stateSequenceCounter = AtomicLong(0L)
    private val firstAcceptedFrameWallMs = AtomicLong(0L)
    private val lastWideBlitTimeMs = AtomicLong(0L)
    private var wideBlitBitmap: Bitmap? = null
    private var wideBlitPixels: IntArray? = null

    private var onStateChanged: ((SessionState) -> Unit)? = null
    private var onErrorCallback: ((String) -> Unit)? = null

    val isActive: Boolean get() = isStartedFlag.get()
    val isRecording: Boolean get() = isRecordingFlag.get()
    val isFinalizing: Boolean get() = isFinalizingFlag.get()

    private fun ensureHandler(): Handler {
        handler?.let { return it }
        val thread = HandlerThread("SpecialVideoCam2").apply { start() }
        handlerThread = thread
        val h = Handler(thread.looper)
        handler = h
        sessionExecutor = Executor { cmd -> h.post(cmd) }
        return h
    }

    private fun emitState(message: String? = null) {
        val wideAvail = !isMainOnlyFallback && (
            usingLogicalPhysicalMode ||
                wideDevice != null ||
                fallbackPublicWideCameraId != null ||
                mainMinZoomRatio < 0.92f
            )
        val seq = stateSequenceCounter.incrementAndGet()
        val snapshot = SessionState(
            isActive = isStartedFlag.get(),
            isRecording = isRecordingFlag.get(),
            isFinalizing = isFinalizingFlag.get(),
            activeLens = activeLens,
            isLogicalMultiCamera = usingLogicalPhysicalMode,
            virtualTelephotoEnabled = virtualTeleEnabled,
            resolutionLabel = "${recordSize.height}p",
            statusMessage = message,
            pair = activePair,
            wideAvailable = wideAvail,
            teleAvailable = virtualTeleEnabled,
            wideHasLiveFrame = wideHasLiveFrame || (usingLogicalPhysicalMode && widePreviewSurface?.isValid == true),
            mainPreviewScale = currentPreviewScale,
            fps = targetFps,
            stabilizationActive = stabilizationEnabled && (mainSupportsEis || mainSupportsOis),
            recordedLensCount = lastRecordedLensCount,
            stateSequence = seq,
        )
        val listener = onStateChanged ?: return
        mainHandler.post { listener(snapshot) }
    }

    @SuppressLint("MissingPermission")
    fun startPreview(
        pair: SpatialVideoPhysicalCameraPair,
        mainTextureView: TextureView,
        wideTextureView: TextureView?,
        preferredSize: Size,
        fps: Int,
        virtualTelephoto: Boolean,
        stateListener: (SessionState) -> Unit,
        errorListener: (String) -> Unit,
    ) {
        val h = ensureHandler()
        onStateChanged = stateListener
        onErrorCallback = errorListener
        val epoch = sessionEpoch.incrementAndGet()

        h.post {
            if (epoch != sessionEpoch.get()) return@post
            if (isRecordingFlag.get() || isFinalizingFlag.get()) {
                Log.w(TAG, "Ignoring startPreview while recording or finalizing")
                return@post
            }
            try {
                closeDevicesAndSessions()
                val availableIds = runCatching { cameraManager.cameraIdList.toSet() }.getOrDefault(emptySet())
                if (pair.mainCameraId !in availableIds) {
                    handleError("Main camera (${pair.mainCameraId}) is unavailable.")
                    return@post
                }

                activePair = pair
                fallbackPublicWideCameraId = resolvePublicWideCameraId(pair, availableIds)
                virtualTeleEnabled = virtualTelephoto
                targetFps = fps.coerceIn(24, 30)
                activeLens = ActiveLens.MAIN
                currentZoomRatio = 1f
                currentPreviewScale = 1f
                usingThreeStreamLogicalFallback = false
                isMainOnlyFallback = false
                wideHasLiveFrame = false
                lastRecordedLensCount = 0

                val parentChars = runCatching {
                    cameraManager.getCameraCharacteristics(pair.mainCameraId)
                }.getOrNull()
                val parentPhysicalIds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    runCatching { parentChars?.physicalCameraIds }.getOrNull().orEmpty()
                } else emptySet()
                val hasLogicalCap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    parentChars?.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                        ?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA) == true
                } else false

                // Prefer Logical Multi-Camera only when the parent exposes both physical IDs cleanly.
                usingLogicalPhysicalMode = pair.isLogicalMultiCamera &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                    hasLogicalCap &&
                    !pair.mainPhysicalId.isNullOrBlank() &&
                    !pair.ultraWidePhysicalId.isNullOrBlank() &&
                    pair.mainPhysicalId in parentPhysicalIds &&
                    pair.ultraWidePhysicalId in parentPhysicalIds

                val mainChars = runCatching {
                    cameraManager.getCameraCharacteristics(pair.mainPhysicalId ?: pair.mainCameraId)
                }.getOrNull() ?: parentChars
                val wideChars = runCatching {
                    cameraManager.getCameraCharacteristics(
                        pair.ultraWidePhysicalId
                            ?: pair.ultraWideCameraId.takeIf { it in availableIds }
                            ?: fallbackPublicWideCameraId
                            ?: pair.mainCameraId
                    )
                }.getOrNull() ?: mainChars

                mainActiveArray = mainChars?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                mainMinZoomRatio = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    (parentChars?.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.lower
                        ?: mainChars?.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.lower
                        ?: 1f).coerceIn(0.4f, 1f)
                } else 1f
                mainMaxDigitalZoom = (mainChars?.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 8f)
                    .coerceAtLeast(1f)
                mainSupportsEis = mainChars?.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
                    ?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true
                mainSupportsOis = mainChars?.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                    ?.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
                wideSupportsEis = wideChars?.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
                    ?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true
                wideSupportsOis = wideChars?.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                    ?.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
                mainAeCompRange = mainChars?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
                mainAeCompStep = mainChars?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat()
                    ?.takeIf { it > 0f } ?: (1f / 3f)
                wideAeCompRange = wideChars?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
                mainSensorOrientation = mainChars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                wideSensorOrientation = wideChars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: mainSensorOrientation
                mainTimestampRealtime = mainChars?.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
                    CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
                wideTimestampRealtime = wideChars?.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
                    CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
                val mainRawRanges = mainChars?.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                    ?.map { SpecialVideoMath.FpsRange(it.lower, it.upper) }.orEmpty()
                val wideRawRanges = wideChars?.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                    ?.map { SpecialVideoMath.FpsRange(it.lower, it.upper) }.orEmpty()
                val commonRange = SpecialVideoMath.intersectAeFpsRanges(mainRawRanges, wideRawRanges, targetFps)
                mainAeFpsRange = Range(commonRange.lower, commonRange.upper)
                wideAeFpsRange = Range(commonRange.lower, commonRange.upper)
                recordSize = resolveCompatibleVideoSize(pair, preferredSize)
                startOrientationListener()

                val mainTex = mainTextureView.surfaceTexture
                if (mainTex == null) {
                    mainHandler.post { errorListener("Main preview surface is unavailable for Special Video.") }
                    return@post
                }
                mainTex.setDefaultBufferSize(recordSize.width, recordSize.height)
                mainPreviewTexture = mainTex
                mainPreviewSurface = runCatching { Surface(mainTex) }.getOrNull()?.takeIf { it.isValid }
                if (mainPreviewSurface == null) {
                    mainHandler.post { errorListener("Could not create main Special Video preview surface.") }
                    return@post
                }

                mainPreviewView = mainTextureView
                widePreviewView = wideTextureView
                attachPreviewLayoutAndDisplayListeners(mainTextureView, wideTextureView)

                val wideTex = wideTextureView?.surfaceTexture
                if (wideTex != null && wideTextureView != null) {
                    runCatching {
                        wideTex.setDefaultBufferSize(recordSize.width, recordSize.height)
                        widePreviewTexture = wideTex
                        widePreviewSurface = Surface(wideTex).takeIf { it.isValid }
                    }.onFailure {
                        widePreviewTexture = null
                        widePreviewSurface = null
                    }
                } else {
                    widePreviewTexture = null
                    widePreviewSurface = null
                }

                isStartedFlag.set(true)
                emitState("Opening Special Video cameras…")

                openMainCameraWithRetry(pair, availableIds, h, epoch, attempt = 0)
            } catch (t: Throwable) {
                Log.e(TAG, "Unexpected error starting Special Video preview", t)
                handleError("Could not start Special Video: ${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    private fun attachPreviewLayoutAndDisplayListeners(
        mainView: TextureView,
        wideView: TextureView?,
    ) {
        mainHandler.post {
            detachPreviewLayoutAndDisplayListeners()
            val ml = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                applyTextureTransform(mainView, recordSize, mainSensorOrientation)
            }
            mainView.addOnLayoutChangeListener(ml)
            mainLayoutListener = ml
            applyTextureTransform(mainView, recordSize, mainSensorOrientation)

            if (wideView != null) {
                val wl = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                    applyTextureTransform(wideView, recordSize, wideSensorOrientation)
                }
                wideView.addOnLayoutChangeListener(wl)
                wideLayoutListener = wl
                applyTextureTransform(wideView, recordSize, wideSensorOrientation)
            }

            val dl = object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(displayId: Int) = Unit
                override fun onDisplayRemoved(displayId: Int) = Unit
                override fun onDisplayChanged(displayId: Int) {
                    if (displayId == Display.DEFAULT_DISPLAY) {
                        applyTextureTransform(mainView, recordSize, mainSensorOrientation)
                        if (wideView != null) {
                            applyTextureTransform(wideView, recordSize, wideSensorOrientation)
                        }
                    }
                }
            }
            displayManager?.registerDisplayListener(dl, mainHandler)
            displayListener = dl
        }
    }

    private fun detachPreviewLayoutAndDisplayListeners() {
        mainLayoutListener?.let { listener ->
            mainHandler.post { mainPreviewView?.removeOnLayoutChangeListener(listener) }
        }
        mainLayoutListener = null
        wideLayoutListener?.let { listener ->
            mainHandler.post { widePreviewView?.removeOnLayoutChangeListener(listener) }
        }
        wideLayoutListener = null
        displayListener?.let { dl ->
            runCatching { displayManager?.unregisterDisplayListener(dl) }
        }
        displayListener = null
    }

    private fun startOrientationListener() {
        mainHandler.post {
            if (orientationListener != null) return@post
            val listener = object : OrientationEventListener(context) {
                override fun onOrientationChanged(orientation: Int) {
                    if (orientation == OrientationEventListener.ORIENTATION_UNKNOWN) return
                    val deg = DeviceOrientationMath.sensorAngleToDisplayRotationDegrees(
                        sensorAngleDeg = orientation,
                        previousDisplayRotDeg = physicalDeviceRotationDeg,
                    )
                    physicalDeviceRotationDeg = deg
                    hasPhysicalOrientation = true
                }
            }
            if (listener.canDetectOrientation()) {
                runCatching { listener.enable() }
                orientationListener = listener
            }
        }
    }

    private fun stopOrientationListener() {
        val listener = orientationListener ?: return
        orientationListener = null
        mainHandler.post { runCatching { listener.disable() } }
    }

    private fun currentDisplayRotationDegrees(): Int {
        if (hasPhysicalOrientation) return physicalDeviceRotationDeg
        val rot = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
        return when (rot) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    /** Called by Compose when the 0.5× TextureView SurfaceTexture becomes available after startPreview(). */
    fun onWideSurfaceAvailable(wideView: TextureView) {
        val h = handler ?: return
        h.post {
            if (!isStartedFlag.get()) return@post
            val tex = wideView.surfaceTexture ?: return@post
            if (widePreviewTexture === tex && widePreviewSurface?.isValid == true) {
                mainHandler.post { applyTextureTransform(wideView, recordSize, wideSensorOrientation) }
                return@post
            }
            runCatching {
                tex.setDefaultBufferSize(recordSize.width, recordSize.height)
                widePreviewSurface?.release()
                widePreviewTexture = tex
                widePreviewView = wideView
                val surf = Surface(tex).takeIf { it.isValid }
                widePreviewSurface = surf
                mainHandler.post { applyTextureTransform(wideView, recordSize, wideSensorOrientation) }
                if (surf != null) {
                    if (wideMirrorActive) {
                        mainHandler.post { wideView.setTransform(Matrix()) }
                        wideGlEncoder?.attachMirrorPreviewSurface(surf)
                    } else if (usingThreeStreamLogicalFallback) {
                        mainHandler.post { wideView.setTransform(Matrix()) }
                        wideGlEncoder?.attachMirrorPreviewSurface(surf)
                    } else if (!isRecordingFlag.get() && !isFinalizingFlag.get()) {
                        val pair = activePair
                        val mDev = mainDevice
                        val wDev = wideDevice
                        if (usingLogicalPhysicalMode && pair != null && mDev != null) {
                            configureLogicalPreviewSession(mDev, pair)
                        } else if (wDev != null) {
                            configureSinglePreviewSession(wDev, isMain = false, targetSurface = surf)
                        }
                    }
                }
            }.onFailure { err ->
                Log.w(TAG, "onWideSurfaceAvailable failed: ${err.message}")
            }
        }
    }

    fun onPreviewSurfaceSizeChanged(view: TextureView, isMain: Boolean) {
        val orient = if (isMain) mainSensorOrientation else wideSensorOrientation
        mainHandler.post { applyTextureTransform(view, recordSize, orient) }
    }

    fun onWideSurfaceDestroyed() {
        val h = handler ?: return
        h.post {
            wideGlEncoder?.detachMirrorPreviewSurface()
            wideHasLiveFrame = false
            runCatching { widePreviewSurface?.release() }
            widePreviewSurface = null
            widePreviewTexture = null
            emitState()
        }
    }

    /**
     * Finds a separate public rear ultra-wide Camera2 device when a device cannot run
     * concurrent physical streams inside a single logical parent.
     */
    private fun resolvePublicWideCameraId(
        pair: SpatialVideoPhysicalCameraPair,
        availableIds: Set<String>,
    ): String? {
        if (!pair.isLogicalMultiCamera && pair.ultraWideCameraId in availableIds && pair.ultraWideCameraId != pair.mainCameraId) {
            return pair.ultraWideCameraId
        }
        val concurrentSet = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                cameraManager.concurrentCameraIds.firstOrNull { set -> pair.mainCameraId in set }
            }.getOrNull()
        } else null

        val candidates = availableIds.filter { id ->
            id != pair.mainCameraId &&
                runCatching {
                    val c = cameraManager.getCameraCharacteristics(id)
                    c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
                }.getOrDefault(false)
        }
        // Check concurrent match first, then focal-length ultra-wide.
        val prioritized = if (concurrentSet != null) {
            candidates.filter { it in concurrentSet }.ifEmpty { candidates }
        } else candidates

        return prioritized.firstOrNull { id ->
            id == pair.ultraWidePhysicalId || runCatching {
                val c = cameraManager.getCameraCharacteristics(id)
                val focals = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                val mainFocals = runCatching {
                    cameraManager.getCameraCharacteristics(pair.mainCameraId)
                        .get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                }.getOrNull()
                val fWide = focals?.firstOrNull() ?: return@runCatching false
                val fMain = mainFocals?.firstOrNull() ?: 4.5f
                fWide < fMain * 0.78f
            }.getOrDefault(false)
        }
    }

    @SuppressLint("MissingPermission")
    private fun openMainCameraWithRetry(
        pair: SpatialVideoPhysicalCameraPair,
        availableIds: Set<String>,
        h: Handler,
        epoch: Long,
        attempt: Int,
    ) {
        if (!isStartedFlag.get() || epoch != sessionEpoch.get()) return
        try {
            cameraManager.openCamera(pair.mainCameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (!isStartedFlag.get() || epoch != sessionEpoch.get()) {
                        runCatching { camera.close() }
                        return
                    }
                    mainDevice = camera
                    try {
                        if (usingLogicalPhysicalMode) {
                            configureLogicalPreviewSession(camera, pair)
                        } else {
                            configureSinglePreviewSession(camera, isMain = true, targetSurface = mainPreviewSurface)
                            val wideId = fallbackPublicWideCameraId
                            if (wideId != null && wideId in availableIds && wideId != pair.mainCameraId) {
                                openSecondaryWideDevice(wideId, epoch)
                            }
                        }
                    } catch (t: Throwable) {
                        Log.e(TAG, "Preview session setup failed after open", t)
                        fallbackToDualDeviceMode(pair, epoch)
                    }
                }

                override fun onDisconnected(camera: CameraDevice) {
                    runCatching { camera.close() }
                    if (mainDevice === camera) mainDevice = null
                    if (isRecordingFlag.get()) {
                        handleError("Main camera disconnected during Special Video.")
                    }
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    runCatching { camera.close() }
                    if (mainDevice === camera) mainDevice = null
                    if (error == CameraDevice.StateCallback.ERROR_CAMERA_IN_USE &&
                        attempt < 3 &&
                        isStartedFlag.get() &&
                        epoch == sessionEpoch.get()
                    ) {
                        h.postDelayed({ openMainCameraWithRetry(pair, availableIds, h, epoch, attempt + 1) }, 250L)
                        return
                    }
                    handleError("Main camera error ($error) in Special Video.")
                }
            }, h)
        } catch (e: android.hardware.camera2.CameraAccessException) {
            if (e.reason == android.hardware.camera2.CameraAccessException.CAMERA_IN_USE &&
                attempt < 3 &&
                isStartedFlag.get() &&
                epoch == sessionEpoch.get()
            ) {
                h.postDelayed({ openMainCameraWithRetry(pair, availableIds, h, epoch, attempt + 1) }, 250L)
                return
            }
            Log.e(TAG, "CameraAccessException opening main Special Video camera", e)
            handleError("Could not open Special Video camera: ${e.message}")
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to open main Special Video camera", t)
            handleError("Could not open Special Video camera: ${t.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun openSecondaryWideDevice(
        wideId: String,
        epoch: Long,
        onOpenedAndReady: ((CameraDevice) -> Unit)? = null,
        onOpenFailed: (() -> Unit)? = null,
    ) {
        val h = ensureHandler()
        val pair = activePair
        if (wideId == pair?.mainCameraId) {
            onOpenFailed?.invoke()
            return
        }
        try {
            cameraManager.openCamera(wideId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (!isStartedFlag.get() || epoch != sessionEpoch.get()) {
                        runCatching { camera.close() }
                        return
                    }
                    wideDevice = camera
                    if (onOpenedAndReady != null) {
                        onOpenedAndReady(camera)
                    } else {
                        configureSinglePreviewSession(camera, isMain = false, targetSurface = widePreviewSurface)
                    }
                }

                override fun onDisconnected(camera: CameraDevice) {
                    runCatching { camera.close() }
                    if (wideDevice === camera) wideDevice = null
                    onOpenFailed?.invoke()
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    runCatching { camera.close() }
                    if (wideDevice === camera) wideDevice = null
                    Log.w(TAG, "Secondary 0.5x camera failed ($error)")
                    onOpenFailed?.invoke()
                }
            }, h)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to open secondary 0.5x camera: ${e.message}")
            onOpenFailed?.invoke()
        }
    }

    private fun configureLogicalPreviewSession(device: CameraDevice, pair: SpatialVideoPhysicalCameraPair) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            configureSinglePreviewSession(device, isMain = true, targetSurface = mainPreviewSurface)
            return
        }
        val mainSurf = mainPreviewSurface?.takeIf { it.isValid } ?: return
        val sessionConfig = try {
            val configs = mutableListOf<OutputConfiguration>()
            configs += OutputConfiguration(mainSurf).apply {
                pair.mainPhysicalId?.let { setPhysicalCameraId(it) }
            }
            widePreviewSurface?.takeIf { it.isValid }?.let { ws ->
                configs += OutputConfiguration(ws).apply {
                    pair.ultraWidePhysicalId?.let { setPhysicalCameraId(it) }
                }
            }
            SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                configs,
                sessionExecutor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (!isStartedFlag.get() || mainDevice !== device) {
                            runCatching { session.close() }
                            return
                        }
                        mainSession = session
                        runCatching {
                            val req = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                addTarget(mainSurf)
                                widePreviewSurface?.takeIf { it.isValid }?.let { addTarget(it) }
                                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                                set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, mainAeFpsRange)
                                applyLiveControlsToBuilder(this, isMain = true)
                                applyDigitalZoom(this, currentZoomRatio)
                            }
                            mainRequestBuilder = req
                            session.setRepeatingRequest(req.build(), null, handler)
                            if (widePreviewSurface?.isValid == true) {
                                wideHasLiveFrame = true
                            }
                            emitState("Special Video ready (0.5× + 1×${if (virtualTeleEnabled) " + 3.5×" else ""})")
                        }.onFailure { err ->
                            Log.e(TAG, "Logical preview request failed", err)
                            fallbackToDualDeviceMode(pair, sessionEpoch.get())
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        Log.w(TAG, "Logical multi-camera physical preview failed; falling back to dual CameraDevice mode")
                        runCatching { session.close() }
                        fallbackToDualDeviceMode(pair, sessionEpoch.get())
                    }
                }
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Could not build logical preview session config", t)
            fallbackToDualDeviceMode(pair, sessionEpoch.get())
            return
        }
        runCatching { device.createCaptureSession(sessionConfig) }.onFailure {
            fallbackToDualDeviceMode(pair, sessionEpoch.get())
        }
    }

    private fun fallbackToDualDeviceMode(pair: SpatialVideoPhysicalCameraPair, epoch: Long) {
        usingLogicalPhysicalMode = false
        val main = mainDevice ?: return
        configureSinglePreviewSession(main, isMain = true, targetSurface = mainPreviewSurface)
        val wideId = fallbackPublicWideCameraId
        if (wideId != null && wideId != pair.mainCameraId) {
            openSecondaryWideDevice(wideId, epoch)
        } else {
            isMainOnlyFallback = true
            emitState("Special Video active (1×${if (virtualTeleEnabled) " + 3.5×" else ""})")
        }
    }

    private fun pickSupportedFpsRange(chars: CameraCharacteristics?, desiredFps: Int): Range<Int> {
        val ranges = chars?.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty()
        if (ranges.isEmpty()) return Range(desiredFps.coerceIn(24, 30), desiredFps.coerceIn(24, 30))
        ranges.firstOrNull { it.lower == desiredFps && it.upper == desiredFps }?.let { return it }
        ranges.filter { it.upper == desiredFps }.maxByOrNull { it.lower }?.let { return it }
        ranges.filter { it.upper <= desiredFps }.maxByOrNull { it.upper * 100 + it.lower }?.let { return it }
        return ranges.minByOrNull { abs(it.upper - desiredFps) } ?: Range(24, 30)
    }

    @Suppress("DEPRECATION")
    private fun configureSinglePreviewSession(
        device: CameraDevice,
        isMain: Boolean,
        targetSurface: Surface?,
    ) {
        val surf = targetSurface?.takeIf { it.isValid } ?: return
        runCatching {
            device.createCaptureSession(
                listOf(surf),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        val expectedDevice = if (isMain) mainDevice else wideDevice
                        if (!isStartedFlag.get() || expectedDevice !== device || !surf.isValid) {
                            runCatching { session.close() }
                            return
                        }
                        runCatching {
                            val req = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                addTarget(surf)
                                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                                set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, if (isMain) mainAeFpsRange else wideAeFpsRange)
                                applyLiveControlsToBuilder(this, isMain = isMain)
                                if (isMain) applyDigitalZoom(this, currentZoomRatio)
                            }
                            if (isMain) {
                                mainSession = session
                                mainRequestBuilder = req
                                emitState("Special Video ready")
                            } else {
                                wideSession = session
                                wideRequestBuilder = req
                                wideHasLiveFrame = true
                                emitState("Special Video ready (0.5× + 1×${if (virtualTeleEnabled) " + 3.5×" else ""})")
                            }
                            session.setRepeatingRequest(req.build(), null, handler)
                        }.onFailure { err ->
                            Log.w(TAG, "Single preview request failed (isMain=$isMain)", err)
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        Log.w(TAG, "Preview session configure failed (isMain=$isMain)")
                        runCatching { session.close() }
                    }
                },
                handler,
            )
        }
    }

    fun updateVirtualTelephoto(enabled: Boolean) {
        if (isRecordingFlag.get() || isFinalizingFlag.get()) return
        virtualTeleEnabled = enabled
        if (isStartedFlag.get()) {
            emitState("Special Video ready (0.5× + 1×${if (enabled) " + 3.5×" else ""})")
        }
    }

    fun setActiveLens(lens: ActiveLens) {
        val h = handler
        val hasLiveWide = wideHasLiveFrame ||
            (usingLogicalPhysicalMode && widePreviewSurface?.isValid == true) ||
            (wideSession != null && widePreviewSurface?.isValid == true)
        val decision = SpecialVideoMath.resolveLensRouting(
            requestedZoom = lens.zoomRatio,
            hasLiveWideStream = hasLiveWide,
            mainMinZoomRatio = mainMinZoomRatio,
            mainMaxZoomRatio = mainMaxDigitalZoom,
            isRecording = isRecordingFlag.get(),
        )
        activeLens = lens
        currentZoomRatio = decision.mainDigitalZoomRatio
        currentPreviewScale = decision.mainPreviewScale
        if (h != null) {
            h.post { applyZoomInternal(decision.mainDigitalZoomRatio) }
        } else {
            applyZoomInternal(decision.mainDigitalZoomRatio)
        }
        emitState()
    }

    fun setStabilizationEnabled(enabled: Boolean) {
        stabilizationEnabled = enabled
        reapplyLiveControls()
        emitState()
    }

    fun setExposureCompensation(evStops: Float) {
        evCompensationStops = evStops.coerceIn(-3f, 3f)
        reapplyLiveControls()
    }

    fun setTorchEnabled(enabled: Boolean) {
        torchEnabled = enabled
        reapplyLiveControls()
    }

    fun focusAt(normX: Float, normY: Float) {
        val h = handler ?: return
        val nx = normX.coerceIn(0.05f, 0.95f)
        val ny = normY.coerceIn(0.05f, 0.95f)
        h.post {
            val session = mainSession ?: return@post
            val builder = mainRequestBuilder ?: return@post
            val active = mainActiveArray ?: return@post
            val rx = (active.width() * 0.14f).toInt().coerceAtLeast(32)
            val ry = (active.height() * 0.14f).toInt().coerceAtLeast(32)
            val cx = active.left + (active.width() * ny).toInt()
            val cy = active.top + (active.height() * (1f - nx)).toInt()
            val rect = Rect(
                (cx - rx / 2).coerceIn(active.left, active.right - 2),
                (cy - ry / 2).coerceIn(active.top, active.bottom - 2),
                (cx + rx / 2).coerceIn(active.left + 2, active.right),
                (cy + ry / 2).coerceIn(active.top + 2, active.bottom),
            )
            runCatching {
                val meter = arrayOf(android.hardware.camera2.params.MeteringRectangle(rect, 900))
                builder.set(CaptureRequest.CONTROL_AF_REGIONS, meter)
                builder.set(CaptureRequest.CONTROL_AE_REGIONS, meter)
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                session.capture(builder.build(), null, h)
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                session.setRepeatingRequest(builder.build(), null, h)
            }
        }
    }

    private fun reapplyLiveControls() {
        val h = handler ?: return
        h.post {
            mainSession?.let { sess ->
                mainRequestBuilder?.let { b ->
                    applyLiveControlsToBuilder(b, isMain = true)
                    runCatching { sess.setRepeatingRequest(b.build(), null, h) }
                }
            }
            wideSession?.let { sess ->
                wideRequestBuilder?.let { b ->
                    applyLiveControlsToBuilder(b, isMain = false)
                    runCatching { sess.setRepeatingRequest(b.build(), null, h) }
                }
            }
        }
    }

    private fun applyLiveControlsToBuilder(builder: CaptureRequest.Builder, isMain: Boolean) {
        val eisSupported = if (isMain) mainSupportsEis else wideSupportsEis
        val oisSupported = if (isMain) mainSupportsOis else wideSupportsOis
        if (eisSupported) {
            builder.set(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                if (stabilizationEnabled) CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
                else CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
            )
        }
        if (oisSupported) {
            builder.set(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                if (stabilizationEnabled) CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
                else CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF,
            )
        }
        val range = if (isMain) mainAeCompRange else wideAeCompRange
        if (range != null && mainAeCompStep > 0f) {
            val steps = (evCompensationStops / mainAeCompStep).toInt().coerceIn(range.lower, range.upper)
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, steps)
        }
        if (isMain) {
            builder.set(
                CaptureRequest.FLASH_MODE,
                if (torchEnabled) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF,
            )
        }
    }

    /**
     * Exact Camera2 TextureView fill-center + display rotation matrix across all 4 display orientations
     * (0°/90°/180°/270°) and any TextureView size (both PiP 86×114dp and full-screen).
     */
    private fun applyTextureTransform(view: TextureView, bufferSize: Size, sensorOrientationDegrees: Int) {
        runCatching {
            if (!view.isAvailable || !view.isAttachedToWindow) return
            // When SpecialVideoGlEncoder renders directly into this TextureView via EGL mirror,
            // it is already rotated upright and fill-center cropped — keep View transform identity
            // so Android never double-rotates or stretches the live preview.
            if ((view === mainPreviewView && mainMirrorActive) || (view === widePreviewView && wideMirrorActive)) {
                view.setTransform(Matrix())
                return
            }
            val vw = view.width.toFloat()
            val vh = view.height.toFloat()
            if (vw <= 0f || vh <= 0f) return

            val rot = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
            val rot90or270 = rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270
            val sensorSwapped = (sensorOrientationDegrees % 180) != 0
            val uprightW = if (sensorSwapped xor rot90or270) bufferSize.height.toFloat() else bufferSize.width.toFloat()
            val uprightH = if (sensorSwapped xor rot90or270) bufferSize.width.toFloat() else bufferSize.height.toFloat()
            if (uprightW <= 0f || uprightH <= 0f) return

            val scale = maxOf(vw / uprightW, vh / uprightH)
            val drawW = uprightW * scale
            val drawH = uprightH * scale

            val matrix = Matrix()
            val cx = vw / 2f
            val cy = vh / 2f
            if (rot90or270) {
                matrix.setScale(drawH / vw, drawW / vh, cx, cy)
                val angle = if (rot == Surface.ROTATION_90) -90f else 90f
                matrix.postRotate(angle, cx, cy)
            } else {
                matrix.setScale(drawW / vw, drawH / vh, cx, cy)
                if (rot == Surface.ROTATION_180) {
                    matrix.postRotate(180f, cx, cy)
                }
            }
            view.setTransform(matrix)
        }
    }

    fun setDigitalZoom(zoomRatio: Float) {
        val safe = zoomRatio.takeIf { it.isFinite() }?.coerceIn(1f, mainMaxDigitalZoom) ?: 1f
        currentZoomRatio = safe
        applyZoomInternal(safe)
    }

    private fun applyZoomInternal(zoomRatio: Float) {
        val h = handler ?: return
        h.post {
            val session = mainSession ?: return@post
            val builder = mainRequestBuilder ?: return@post
            applyDigitalZoom(builder, zoomRatio)
            runCatching { session.setRepeatingRequest(builder.build(), null, h) }
        }
    }

    private fun applyDigitalZoom(builder: CaptureRequest.Builder, zoom: Float) {
        val ratio = zoom.coerceIn(mainMinZoomRatio, mainMaxDigitalZoom)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, ratio)
        } else {
            val active = mainActiveArray ?: return
            val cropRatio = ratio.coerceAtLeast(1f)
            val cropW = (active.width() / cropRatio).toInt().coerceAtLeast(2)
            val cropH = (active.height() / cropRatio).toInt().coerceAtLeast(2)
            val left = active.left + (active.width() - cropW) / 2
            val top = active.top + (active.height() - cropH) / 2
            builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(left, top, left + cropW, top + cropH))
        }
    }

    @SuppressLint("MissingPermission")
    fun startRecording(
        recordAudio: Boolean,
        hasAudioPermission: Boolean,
        onStarted: () -> Unit,
        onError: (String) -> Unit,
    ) {
        val h = ensureHandler()
        h.post {
            if (isRecordingFlag.get() || isFinalizingFlag.get()) return@post
            val pair = activePair
            val mDevice = mainDevice
            if (pair == null || mDevice == null) {
                mainHandler.post { onError("Special Video cameras are not ready yet.") }
                return@post
            }

            recordAudioEnabled = recordAudio && hasAudioPermission
            timeline.reset(includeTelephoto = virtualTeleEnabled)
            firstAcceptedFrameWallMs.set(0L)
            activeRecordingDisplayRotDeg = currentDisplayRotationDegrees()
            activeRecordSize = recordSize
            currentOrientationHint = computeOrientationHint(pair.mainPhysicalId ?: pair.mainCameraId)
            usingThreeStreamLogicalFallback = false

            val stamp = System.currentTimeMillis()
            val cacheDir = File(context.cacheDir, "special_video_tmp").apply { mkdirs() }
            val mFile = File(cacheDir, "sp_main_$stamp.mp4")
            val wFile = File(cacheDir, "sp_wide_$stamp.mp4")
            val tFile = if (virtualTeleEnabled) File(cacheDir, "sp_tele_$stamp.mp4") else null
            mainTempFile = mFile
            wideTempFile = wFile
            teleTempFile = tFile

            try {
                // Start synchronized AAC audio pipeline (shares timeline origin & cutoff with 1x Main video).
                // Never let an audio init failure abort Special Video recording.
                val audio = if (recordAudioEnabled) {
                    runCatching {
                        SyncedAudioPipeline(timeline = timeline).also { it.start() }
                    }.onFailure { err ->
                        Log.w(TAG, "Audio pipeline unavailable; continuing video-only: ${err.message}")
                    }.getOrNull()
                } else null
                audioPipeline = audio

                val hasWideSource = usingLogicalPhysicalMode || wideDevice != null || fallbackPublicWideCameraId != null
                isMainOnlyFallback = !hasWideSource

                // Disconnect preview CameraCaptureSessions BEFORE attaching EGL mirror surfaces to
                // the preview TextureViews — Android's BufferQueue forbids two concurrent producers
                // (Camera2 + EGL) on the same Surface.
                runCatching { mainSession?.stopRepeating() }
                runCatching { wideSession?.stopRepeating() }
                runCatching { mainSession?.close() }
                runCatching { wideSession?.close() }
                mainSession = null
                wideSession = null
                mainRequestBuilder = null
                wideRequestBuilder = null
                mainPreviewTexture?.let { tex ->
                    runCatching {
                        mainPreviewSurface?.release()
                        mainPreviewSurface = Surface(tex).takeIf { it.isValid }
                    }
                }
                widePreviewTexture?.let { tex ->
                    runCatching {
                        widePreviewSurface?.release()
                        widePreviewSurface = Surface(tex).takeIf { it.isValid }
                    }
                }

                // Always route recording through GL encoders with EGL mirror previews:
                // - Uses ONLY 1 Camera2 surface per sensor (2 surfaces total for logical multi-cam!)
                // - Bakes upright orientation (0° metadata) directly into pixels when supported
                // - Guarantees 100% WYSIWYG parity between preview and exported MP4
                val surfaces = createRecordingGlEncoders(
                    captureSize = recordSize,
                    mFile = mFile,
                    wFile = wFile,
                    tFile = tFile,
                    audio = audio,
                    includeWide = hasWideSource,
                    mirrorMainPreview = true,
                    mirrorWidePreview = hasWideSource,
                )
                val mainInputSurface = surfaces.first
                val wideInputSurface = surfaces.second

                if (usingLogicalPhysicalMode && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && wideInputSurface != null) {
                    configureLogicalRecordSession(
                        device = mDevice,
                        pair = pair,
                        mainEncSurface = mainInputSurface,
                        wideEncSurface = wideInputSurface,
                        captureSize = recordSize,
                        hasRetried720p = false,
                        mFile = mFile,
                        wFile = wFile,
                        tFile = tFile,
                        audio = audio,
                        onStarted = onStarted,
                        onError = onError,
                    )
                } else if (wideDevice == null && fallbackPublicWideCameraId != null && wideInputSurface != null) {
                    val wideId = fallbackPublicWideCameraId!!
                    openSecondaryWideDevice(
                        wideId = wideId,
                        epoch = sessionEpoch.get(),
                        onOpenedAndReady = { openedWide ->
                            configureDualRecordSessions(
                                mDevice = mDevice,
                                wDevice = openedWide,
                                mainYuvSurface = mainInputSurface,
                                wideYuvSurface = wideInputSurface,
                                onStarted = onStarted,
                                onError = onError,
                            )
                        },
                        onOpenFailed = {
                            disableWideTrackForSingleFallback()
                            configureDualRecordSessions(
                                mDevice = mDevice,
                                wDevice = null,
                                mainYuvSurface = mainInputSurface,
                                wideYuvSurface = null,
                                onStarted = onStarted,
                                onError = onError,
                            )
                        },
                    )
                } else {
                    configureDualRecordSessions(
                        mDevice = mDevice,
                        wDevice = wideDevice,
                        mainYuvSurface = mainInputSurface,
                        wideYuvSurface = wideInputSurface,
                        onStarted = onStarted,
                        onError = onError,
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start Special Video recording", e)
                cleanupRecorders()
                mainHandler.post { onError("Special Video recording failed to start: ${e.message}") }
            }
        }
    }

    /**
     * Builds main (`1×` + optional `3.5×`) and ultra-wide (`0.5×`) hardware GL encoders at
     * [captureSize], baking exact upright orientation into the pixels (`orientationHint = 0`)
     * whenever the device H.264 encoder supports the upright dimensions.
     */
    private fun createRecordingGlEncoders(
        captureSize: Size,
        mFile: File,
        wFile: File,
        tFile: File?,
        audio: SyncedAudioPipeline?,
        includeWide: Boolean,
        mirrorMainPreview: Boolean,
        mirrorWidePreview: Boolean,
    ): Pair<Surface, Surface?> {
        // Release any previous encoders cleanly when retrying at 720p.
        mainGlEncoder?.stopAndRelease()
        wideGlEncoder?.stopAndRelease()
        mainGlEncoder = null
        wideGlEncoder = null
        timeline.reset(includeTelephoto = virtualTeleEnabled)
        firstAcceptedFrameWallMs.set(0L)
        activeRecordSize = captureSize

        val mainRawRot = PreviewTransformMath.computeOrientationHint(
            sensorOrientation = mainSensorOrientation,
            displayRotationDegrees = activeRecordingDisplayRotDeg,
            isFront = false,
        )
        val wideRawRot = PreviewTransformMath.computeOrientationHint(
            sensorOrientation = wideSensorOrientation,
            displayRotationDegrees = activeRecordingDisplayRotDeg,
            isFront = false,
        )

        val bakedGeomCandidate = SpecialVideoMath.computeEncoderOutputGeometry(
            cameraWidth = captureSize.width,
            cameraHeight = captureSize.height,
            orientationHintDeg = mainRawRot,
            bakeUpright = true,
        )
        val canBakeUpright = SpecialVideoGlEncoder.supportsAvcSize(
            bakedGeomCandidate.outWidth,
            bakedGeomCandidate.outHeight,
        )
        val mainGeom = SpecialVideoMath.computeEncoderOutputGeometry(
            cameraWidth = captureSize.width,
            cameraHeight = captureSize.height,
            orientationHintDeg = mainRawRot,
            bakeUpright = canBakeUpright,
        )
        currentOrientationHint = mainGeom.muxerOrientationHint
        val wideGlRotDeg = if (canBakeUpright) {
            wideRawRot
        } else {
            SpecialVideoMath.computeRelativeSensorRotationDeg(mainSensorOrientation, wideSensorOrientation)
        }

        val mainMirrorSurf = if (mirrorMainPreview) mainPreviewSurface?.takeIf { it.isValid } else null
        val wideMirrorSurf = if (mirrorWidePreview) widePreviewSurface?.takeIf { it.isValid } else null
        mainMirrorActive = mainMirrorSurf != null
        wideMirrorActive = wideMirrorSurf != null
        if (mainMirrorActive) {
            mainHandler.post { mainPreviewView?.setTransform(Matrix()) }
        }
        if (wideMirrorActive) {
            mainHandler.post { widePreviewView?.setTransform(Matrix()) }
        }

        val acceptGate: () -> Boolean = {
            isRecordingFlag.get() || (isFinalizingFlag.get() && !timeline.isCameraDrainCompleted())
        }

        val teleOutW = minOf(mainGeom.outWidth, if (mainGeom.outHeight > mainGeom.outWidth) 1080 else 1920)
        val teleOutH = minOf(mainGeom.outHeight, if (mainGeom.outHeight > mainGeom.outWidth) 1920 else 1080)
        Log.i(
            TAG,
            "Creating Special Video GL encoders: cam=${captureSize.width}x${captureSize.height} " +
                "enc=${mainGeom.outWidth}x${mainGeom.outHeight} bakeUpright=$canBakeUpright " +
                "mainRot=${mainGeom.glRotationDeg} wideRot=$wideGlRotDeg muxHint=${mainGeom.muxerOrientationHint} " +
                "includeWide=$includeWide mirrorMain=$mainMirrorActive mirrorWide=$wideMirrorActive"
        )

        val mGl = SpecialVideoGlEncoder(
            streamId = SpecialVideoRecordingTimeline.StreamId.MAIN,
            outputFile = mFile,
            width = mainGeom.outWidth,
            height = mainGeom.outHeight,
            cameraWidth = captureSize.width,
            cameraHeight = captureSize.height,
            fps = targetFps,
            bitrate = resolveBitrate(Size(mainGeom.outWidth, mainGeom.outHeight), targetFps),
            orientationHint = mainGeom.muxerOrientationHint,
            timeline = timeline,
            timestampToBoottimeUs = { rawNs ->
                mapToBoottimeUs(rawNs, mainTimestampRealtime, SpecialVideoRecordingTimeline.StreamId.MAIN)
            },
            resolveOriginUs = { isMain -> resolveOrUnlockOriginUs(isMain) },
            isPrimaryMainStream = true,
            isSingleFallbackActive = { isMainOnlyFallback },
            isDrainCompleted = { timeline.isCameraDrainCompleted() },
            isAcceptingRecordingFrames = acceptGate,
            audioCallbackBinder = if (audio != null) {
                { onFmt, onSample ->
                    audio.attachMuxerCallbacks(
                        onFormat = onFmt,
                        onSample = { s -> onSample(s.data, s.info) },
                    )
                }
            } else null,
            audioIsActive = { audio?.isActive == true },
            teleOutputFile = if (virtualTeleEnabled) tFile else null,
            teleWidth = teleOutW,
            teleHeight = teleOutH,
            teleBitrate = resolveBitrate(Size(teleOutW, teleOutH), targetFps),
            teleCropZoom = 3.5f,
            mirrorPreviewSurface = mainMirrorSurf,
            extraRotationDeg = mainGeom.glRotationDeg,
            mirrorSensorOrientationDeg = mainSensorOrientation,
            mirrorDisplayRotationProvider = { currentDisplayRotationDegrees() },
        )
        val mainInputSurface = mGl.start()
        mainGlEncoder = mGl

        val wGl = if (includeWide) {
            runCatching {
                SpecialVideoGlEncoder(
                    streamId = SpecialVideoRecordingTimeline.StreamId.ULTRA_WIDE,
                    outputFile = wFile,
                    width = mainGeom.outWidth,
                    height = mainGeom.outHeight,
                    cameraWidth = captureSize.width,
                    cameraHeight = captureSize.height,
                    fps = targetFps,
                    bitrate = resolveBitrate(Size(mainGeom.outWidth, mainGeom.outHeight), targetFps),
                    orientationHint = mainGeom.muxerOrientationHint,
                    timeline = timeline,
                    timestampToBoottimeUs = { rawNs ->
                        mapToBoottimeUs(
                            rawNs,
                            wideTimestampRealtime,
                            SpecialVideoRecordingTimeline.StreamId.ULTRA_WIDE,
                        )
                    },
                    resolveOriginUs = { isMain -> resolveOrUnlockOriginUs(isMain) },
                    isPrimaryMainStream = false,
                    isSingleFallbackActive = { isMainOnlyFallback },
                    isDrainCompleted = { timeline.isCameraDrainCompleted() },
                    isAcceptingRecordingFrames = acceptGate,
                    mirrorPreviewSurface = wideMirrorSurf,
                    extraRotationDeg = wideGlRotDeg,
                    mirrorSensorOrientationDeg = wideSensorOrientation,
                    mirrorDisplayRotationProvider = { currentDisplayRotationDegrees() },
                    onFirstFrameRendered = {
                        if (!wideHasLiveFrame) {
                            wideHasLiveFrame = true
                            emitState()
                        }
                    },
                ).also { it.start() }
            }.onFailure { err ->
                Log.w(TAG, "Ultra-wide GL encoder unavailable; continuing 1x only: ${err.message}")
                isMainOnlyFallback = true
                wideMirrorActive = false
            }.getOrNull()
        } else null
        wideGlEncoder = wGl
        return mainInputSurface to wGl?.cameraInputSurface
    }

    private fun mapToBoottimeUs(
        rawTimestampNs: Long,
        isRealtime: Boolean,
        streamId: SpecialVideoRecordingTimeline.StreamId = SpecialVideoRecordingTimeline.StreamId.MAIN,
    ): Long {
        val nowBootNs = SystemClock.elapsedRealtimeNanos()
        val boottimeNs = if (isRealtime) {
            rawTimestampNs
        } else {
            rawTimestampNs + timeline.resolveStreamTimestampOffsetNs(streamId, nowBootNs - rawTimestampNs)
        }
        return boottimeNs / 1_000L
    }

    private fun handleMainYuvFrame(
        image: Image,
        mEnc: SyncedTrackEncoder,
        tEnc: SyncedTrackEncoder?,
    ) {
        if (!isRecordingFlag.get() && (!isFinalizingFlag.get() || timeline.isCameraDrainCompleted())) return
        val ptsUs = mapToBoottimeUs(image.timestamp, mainTimestampRealtime)
        val stopUs = timeline.currentStopTimeUs()
        if (stopUs != null && ptsUs > stopUs) {
            mEnc.markCutoffReached()
            tEnc?.markCutoffReached()
            return
        }

        timeline.reportFirstAcceptedFrame(SpecialVideoRecordingTimeline.StreamId.MAIN, ptsUs)
        if (tEnc != null) {
            timeline.reportFirstAcceptedFrame(SpecialVideoRecordingTimeline.StreamId.TELEPHOTO, ptsUs)
        }
        if (isMainOnlyFallback) {
            // Keep timeline origin unblocked when ultra-wide hardware stream is unavailable.
            timeline.reportFirstAcceptedFrame(SpecialVideoRecordingTimeline.StreamId.ULTRA_WIDE, ptsUs)
        }

        val originUs = resolveOrUnlockOriginUs(isMainFrame = true) ?: return
        if (ptsUs < originUs) return

        val i420 = packImageToI420(image)
        mEnc.enqueueCopiedFrame(
            CopiedYuvFrame(i420 = i420, width = image.width, height = image.height, boottimeUs = ptsUs)
        )
        tEnc?.enqueueCopiedFrame(
            CopiedYuvFrame(i420 = i420, width = image.width, height = image.height, boottimeUs = ptsUs)
        )
    }

    private fun handleWideYuvFrame(
        image: Image,
        wEnc: SyncedTrackEncoder,
    ) {
        if (!isRecordingFlag.get() && (!isFinalizingFlag.get() || timeline.isCameraDrainCompleted())) return
        val ptsUs = mapToBoottimeUs(image.timestamp, wideTimestampRealtime)
        val stopUs = timeline.currentStopTimeUs()
        if (stopUs != null && ptsUs > stopUs) {
            wEnc.markCutoffReached()
            return
        }

        timeline.reportFirstAcceptedFrame(SpecialVideoRecordingTimeline.StreamId.ULTRA_WIDE, ptsUs)

        val originUs = resolveOrUnlockOriginUs(isMainFrame = false) ?: return
        if (ptsUs < originUs) return

        val i420 = packImageToI420(image)
        wEnc.enqueueCopiedFrame(
            CopiedYuvFrame(i420 = i420, width = image.width, height = image.height, boottimeUs = ptsUs)
        )

        // When hardware dropped widePreviewSurface (3-stream logical fallback), still render a live
        // ~15fps scaled preview frame onto wideTextureView so the 0.5× angle stays live.
        if (usingThreeStreamLogicalFallback) {
            val nowMs = SystemClock.elapsedRealtime()
            val prevMs = lastWideBlitTimeMs.get()
            if (nowMs - prevMs >= 65L && lastWideBlitTimeMs.compareAndSet(prevMs, nowMs)) {
                val view = widePreviewView
                if (view != null && view.isAvailable && view.isAttachedToWindow) {
                    blitPreviewFromI420(view, i420, image.width, image.height, wideSensorOrientation)
                }
            }
        }
    }

    /**
     * Returns the shared BOOTTIME origin once all active streams report their first frame,
     * or forces origin from available streams after [ORIGIN_WAIT_TIMEOUT_MS] so a stalled
     * secondary sensor can never cause 100% of frames to be dropped (0-byte output).
     */
    private fun resolveOrUnlockOriginUs(isMainFrame: Boolean): Long? {
        timeline.currentOriginUs()?.let { return it }
        val nowMs = SystemClock.elapsedRealtime()
        firstAcceptedFrameWallMs.compareAndSet(0L, nowMs)
        val firstMs = firstAcceptedFrameWallMs.get()
        if (firstMs > 0L && nowMs - firstMs >= ORIGIN_WAIT_TIMEOUT_MS) {
            // Never prematurely mark isMainOnlyFallback while wideGlEncoder is still live;
            // wide's secondary anchor will align cleanly if its first frame arrives slightly later.
            return timeline.forceOriginWithAvailableStreams()
        }
        return null
    }

    /**
     * Configures the logical multi-camera recording session using the absolute minimum stream
     * count (ONLY 2 Camera2 surfaces total: 1 on physical `1×` + 1 on physical `0.5×`) with live
     * EGL preview mirroring so preview and exported MP4 are 100% identical.
     *
     * Fallback ladder:
     * 1. 2-surface logical physical at `recordSize` (e.g. `1920×1080`)
     * 2. 2-surface logical physical at `1280×720` (for ISP bandwidth-limited multi-cam HALs)
     * 3. Dual `CameraDevice` (`mainDevice` + `wideDevice`, 1 surface per device + EGL mirror)
     * 4. Main-only `1×` (+ optional `3.5×`) as absolute last resort
     */
    private fun configureLogicalRecordSession(
        device: CameraDevice,
        pair: SpatialVideoPhysicalCameraPair,
        mainEncSurface: Surface,
        wideEncSurface: Surface,
        captureSize: Size,
        hasRetried720p: Boolean,
        mFile: File,
        wFile: File,
        tFile: File?,
        audio: SyncedAudioPipeline?,
        onStarted: () -> Unit,
        onError: (String) -> Unit,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        usingThreeStreamLogicalFallback = true

        val configs = mutableListOf<OutputConfiguration>()
        configs += OutputConfiguration(mainEncSurface).apply { pair.mainPhysicalId?.let { setPhysicalCameraId(it) } }
        configs += OutputConfiguration(wideEncSurface).apply { pair.ultraWidePhysicalId?.let { setPhysicalCameraId(it) } }

        val sessionConfig = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            configs,
            sessionExecutor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (mainDevice !== device || !isStartedFlag.get()) {
                        runCatching { session.close() }
                        return
                    }
                    mainSession = session
                    try {
                        val req = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                            addTarget(mainEncSurface)
                            addTarget(wideEncSurface)
                            set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                            set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, mainAeFpsRange)
                            applyLiveControlsToBuilder(this, isMain = true)
                            // Always keep logical zoom locked at 1.0× when binding physical 1× + 0.5× streams.
                            applyDigitalZoom(this, 1.0f)
                        }
                        mainRequestBuilder = req
                        isRecordingFlag.set(true)
                        mainGlEncoder?.setRecordingActive(true)
                        wideGlEncoder?.setRecordingActive(true)
                        session.setRepeatingRequest(req.build(), null, handler)
                        emitState(null)
                        mainHandler.post { onStarted() }
                    } catch (e: Exception) {
                        Log.e(TAG, "Logical 2-surface record start failed (${captureSize.width}x${captureSize.height})", e)
                        tryLogicalRecordFallback(
                            device, pair, mainEncSurface, wideEncSurface, captureSize, hasRetried720p,
                            mFile, wFile, tFile, audio, onStarted, onError,
                        )
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    Log.w(TAG, "Logical 2-surface record configure failed (${captureSize.width}x${captureSize.height}, hasRetried720p=$hasRetried720p)")
                    runCatching { session.close() }
                    tryLogicalRecordFallback(
                        device, pair, mainEncSurface, wideEncSurface, captureSize, hasRetried720p,
                        mFile, wFile, tFile, audio, onStarted, onError,
                    )
                }
            }
        )
        runCatching { device.createCaptureSession(sessionConfig) }.onFailure {
            tryLogicalRecordFallback(
                device, pair, mainEncSurface, wideEncSurface, captureSize, hasRetried720p,
                mFile, wFile, tFile, audio, onStarted, onError,
            )
        }
    }

    private fun tryLogicalRecordFallback(
        device: CameraDevice,
        pair: SpatialVideoPhysicalCameraPair,
        mainEncSurface: Surface,
        wideEncSurface: Surface,
        captureSize: Size,
        hasRetried720p: Boolean,
        mFile: File,
        wFile: File,
        tFile: File?,
        audio: SyncedAudioPipeline?,
        onStarted: () -> Unit,
        onError: (String) -> Unit,
    ) {
        if (!hasRetried720p && (captureSize.width > 1280 || captureSize.height > 720)) {
            val size720p = Size(1280, 720)
            Log.i(TAG, "Retrying logical 2-surface Special Video at 1280x720 for multi-cam ISP compatibility")
            val retried = runCatching {
                createRecordingGlEncoders(
                    captureSize = size720p,
                    mFile = mFile,
                    wFile = wFile,
                    tFile = tFile,
                    audio = audio,
                    includeWide = true,
                    mirrorMainPreview = true,
                    mirrorWidePreview = true,
                )
            }.getOrNull()
            if (retried != null && retried.second != null) {
                configureLogicalRecordSession(
                    device = device,
                    pair = pair,
                    mainEncSurface = retried.first,
                    wideEncSurface = retried.second!!,
                    captureSize = size720p,
                    hasRetried720p = true,
                    mFile = mFile,
                    wFile = wFile,
                    tFile = tFile,
                    audio = audio,
                    onStarted = onStarted,
                    onError = onError,
                )
                return
            }
        }

        usingThreeStreamLogicalFallback = false
        val wideId = fallbackPublicWideCameraId
        if (wideId != null && wideId != pair.mainCameraId) {
            usingLogicalPhysicalMode = false
            val curWide = wideDevice
            if (curWide != null) {
                configureDualRecordSessions(device, curWide, mainEncSurface, wideEncSurface, onStarted, onError)
            } else {
                openSecondaryWideDevice(
                    wideId = wideId,
                    epoch = sessionEpoch.get(),
                    onOpenedAndReady = { openedWide ->
                        configureDualRecordSessions(device, openedWide, mainEncSurface, wideEncSurface, onStarted, onError)
                    },
                    onOpenFailed = {
                        disableWideTrackForSingleFallback()
                        configureDualRecordSessions(device, null, mainEncSurface, null, onStarted, onError)
                    }
                )
            }
            return
        }

        // Last resort: single-sensor 1x (+ optional 3.5x) recording instead of aborting
        disableWideTrackForSingleFallback()
        configureDualRecordSessions(device, null, mainEncSurface, null, onStarted, onError)
    }

    private fun disableWideTrackForSingleFallback() {
        isMainOnlyFallback = true
        wideHasLiveFrame = false
        wideMirrorActive = false
        val enc = wideGlEncoder
        val file = wideTempFile
        wideGlEncoder = null
        wideTempFile = null
        scope.launch(Dispatchers.IO) {
            runCatching { enc?.stopAndRelease() }
            file?.let { runCatching { it.delete() } }
        }
        emitState()
    }

    @Suppress("DEPRECATION")
    private fun configureDualRecordSessions(
        mDevice: CameraDevice,
        wDevice: CameraDevice?,
        mainYuvSurface: Surface,
        wideYuvSurface: Surface?,
        onStarted: () -> Unit,
        onError: (String) -> Unit,
    ) {
        // 1 surface on main device when EGL mirror is active (guarantees lowest HAL load + 100% WYSIWYG)
        val mainTargets = buildList {
            if (!mainMirrorActive) {
                mainPreviewSurface?.takeIf { it.isValid }?.let { add(it) }
            }
            add(mainYuvSurface)
        }
        runCatching {
            mDevice.createCaptureSession(
                mainTargets,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (mainDevice !== mDevice || !isStartedFlag.get()) {
                            runCatching { session.close() }
                            return
                        }
                        mainSession = session
                        try {
                            val req = mDevice.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                                mainTargets.forEach { addTarget(it) }
                                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                                set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, mainAeFpsRange)
                                applyLiveControlsToBuilder(this, isMain = true)
                                applyDigitalZoom(this, 1.0f)
                            }
                            mainRequestBuilder = req
                            isRecordingFlag.set(true)
                            mainGlEncoder?.setRecordingActive(true)
                            session.setRepeatingRequest(req.build(), null, handler)

                            if (wDevice != null && wideYuvSurface != null) {
                                startSecondaryWideRecordSession(wDevice, wideYuvSurface)
                            } else {
                                isMainOnlyFallback = true
                            }
                            emitState(null)
                            mainHandler.post { onStarted() }
                        } catch (e: Exception) {
                            Log.e(TAG, "Dual record main start failed", e)
                            cleanupRecorders()
                            mainHandler.post { onError("Special Video failed to start: ${e.message}") }
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        runCatching { session.close() }
                        cleanupRecorders()
                        mainHandler.post { onError("Failed to configure main Special Video session.") }
                    }
                },
                handler,
            )
        }.onFailure { e ->
            cleanupRecorders()
            mainHandler.post { onError("Failed to create main Special Video session: ${e.message}") }
        }
    }

    @Suppress("DEPRECATION")
    private fun startSecondaryWideRecordSession(wDevice: CameraDevice, wideYuvSurface: Surface) {
        // 1 surface on secondary ultra-wide device when EGL mirror is active
        val targets = buildList {
            if (!wideMirrorActive) {
                widePreviewSurface?.takeIf { it.isValid }?.let { add(it) }
            }
            add(wideYuvSurface)
        }
        runCatching {
            wDevice.createCaptureSession(
                targets,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (wideDevice !== wDevice || !isRecordingFlag.get()) {
                            runCatching { session.close() }
                            return
                        }
                        wideSession = session
                        runCatching {
                            val req = wDevice.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                                targets.forEach { addTarget(it) }
                                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                                set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, wideAeFpsRange)
                                applyLiveControlsToBuilder(this, isMain = false)
                            }
                            wideRequestBuilder = req
                            wideGlEncoder?.setRecordingActive(true)
                            session.setRepeatingRequest(req.build(), null, handler)
                            emitState()
                        }.onFailure { err ->
                            Log.w(TAG, "Secondary 0.5x record start failed; continuing on 1x", err)
                            disableWideTrackForSingleFallback()
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        Log.w(TAG, "Secondary 0.5x record session configure failed; continuing on 1x")
                        runCatching { session.close() }
                        disableWideTrackForSingleFallback()
                    }
                },
                handler,
            )
        }.onFailure {
            disableWideTrackForSingleFallback()
        }
    }

    fun stopRecording(
        onSaved: (Uri, String) -> Unit,
        onError: (String) -> Unit,
    ) {
        val h = handler ?: run {
            mainHandler.post { onError("Special Video session was not active.") }
            return
        }
        h.post {
            if (!isRecordingFlag.getAndSet(false)) {
                mainHandler.post { onError("Special Video recording was not active.") }
                return@post
            }
            isFinalizingFlag.set(true)
            timeline.requestStop()
            audioPipeline?.stopAt(timeline.currentStopTimeUs())
            emitState(null)

            val mFile = mainTempFile
            val wFile = wideTempFile
            val tFile = teleTempFile
            val mGl = mainGlEncoder
            val wGl = wideGlEncoder
            val aud = audioPipeline
            val singleFallback = isMainOnlyFallback

            mainGlEncoder = null
            wideGlEncoder = null
            audioPipeline = null
            mainTempFile = null
            wideTempFile = null
            teleTempFile = null

            scope.launch {
                // Keep repeating requests alive briefly (~160ms) so in-flight pre-cutoff frames from
                // BOTH main and ultra-wide sensors finish arriving before Camera2 stops repeating.
                delay(160L)
                timeline.completeCameraDrain()

                val stopDone = CompletableDeferred<Unit>()
                h.post {
                    runCatching { mainSession?.stopRepeating() }
                    runCatching { wideSession?.stopRepeating() }
                    stopDone.complete(Unit)
                }
                withTimeoutOrNull(500L) { stopDone.await() }

                val audFuture = aud?.let { launch(Dispatchers.IO) { it.stopAndDrain() } }
                audFuture?.join()

                val mainDeferred = mGl?.let { enc -> async(Dispatchers.IO) { enc.stopAndRelease() } }
                val wideDeferred = wGl?.let { enc -> async(Dispatchers.IO) { enc.stopAndRelease() } }
                val mainRes = mainDeferred?.await()
                val wideRes = wideDeferred?.await()
                val mainOk = mainRes?.primaryOk == true
                val wideOk = wideRes?.primaryOk == true
                val teleOk = mainRes?.teleOk == true
                Log.i(
                    TAG,
                    "Special Video GL encode finished: 1x=${mainRes?.primaryFrames ?: 0} ($mainOk), " +
                        "0.5x=${wideRes?.primaryFrames ?: 0} ($wideOk), " +
                        "3.5x=${mainRes?.teleFrames ?: 0} ($teleOk), " +
                        "singleFallback=$singleFallback"
                )

                if (singleFallback || wGl == null) {
                    timeline.reportVideoEnd(SpecialVideoRecordingTimeline.StreamId.ULTRA_WIDE, mainRes?.primaryLastPtsUs)
                }

                val commonEndUs = withTimeoutOrNull(1_500L) { timeline.awaitCommonVideoEndUs() }

                // Restore live preview immediately while final MP4 mux runs in background
                h.post {
                    usingThreeStreamLogicalFallback = false
                    mainMirrorActive = false
                    wideMirrorActive = false
                    mainPreviewTexture?.let { tex ->
                        runCatching {
                            mainPreviewSurface?.release()
                            mainPreviewSurface = Surface(tex).takeIf { it.isValid }
                        }
                    }
                    widePreviewTexture?.let { tex ->
                        runCatching {
                            widePreviewSurface?.release()
                            widePreviewSurface = Surface(tex).takeIf { it.isValid }
                        }
                    }
                    mainHandler.post {
                        mainPreviewView?.let { applyTextureTransform(it, recordSize, mainSensorOrientation) }
                        widePreviewView?.let { applyTextureTransform(it, recordSize, wideSensorOrientation) }
                    }
                    val pair = activePair
                    val dev = mainDevice
                    if (isStartedFlag.get() && pair != null && dev != null) {
                        if (usingLogicalPhysicalMode) configureLogicalPreviewSession(dev, pair)
                        else {
                            configureSinglePreviewSession(dev, isMain = true, targetSurface = mainPreviewSurface)
                            val wSurf = widePreviewSurface?.takeIf { it.isValid }
                            wideDevice?.let { wDev ->
                                if (wSurf != null) configureSinglePreviewSession(wDev, isMain = false, targetSurface = wSurf)
                            }
                        }
                    }
                }

                // Mux local temp files FIRST into a single validated MP4, then publish ONCE to MediaStore.
                // This avoids Android 10-15 double-write IS_PENDING/"rwt" corruption.
                var muxedFile: File? = null
                var recordedCount = 0
                val savedUri = try {
                    if (mainOk && mFile != null && SpatialVideoStore.isUsableVideoFile(mFile)) {
                        val wideUsable = wideOk && wFile != null && SpatialVideoStore.isUsableVideoFile(wFile)
                        val teleUsable = teleOk && tFile != null && SpatialVideoStore.isUsableVideoFile(tFile)
                        recordedCount = 1 + (if (wideUsable) 1 else 0) + (if (teleUsable) 1 else 0)

                        var fileToPublish: File = mFile
                        var muxSucceeded = false
                        if (wideUsable || teleUsable) {
                            val candidate = File(mFile.parentFile, "sp_mux_${System.currentTimeMillis()}.mp4")
                            muxedFile = candidate
                            muxSucceeded = SpatialVideoStore.muxSpecialVideoToFile(
                                primaryFile = mFile,
                                ultraWideFile = wFile?.takeIf { wideUsable },
                                telephotoFile = tFile?.takeIf { teleUsable },
                                outputFile = candidate,
                                maxEndPtsUs = commonEndUs,
                            )
                            if (muxSucceeded && SpatialVideoStore.isUsableVideoFile(candidate)) {
                                fileToPublish = candidate
                            } else {
                                Log.w(TAG, "Local multi-track mux failed; publishing 1x main with companion fallbacks")
                            }
                        }

                        val entry = SpatialVideoStore.createPrimaryVideoEntry(context, "VID_SP")
                        if (entry != null) {
                            val published = SpatialVideoStore.publishFileToMediaStore(context, fileToPublish, entry)
                            if (published) {
                                if (!muxSucceeded) {
                                    if (wideUsable && wFile != null) {
                                        SpatialVideoStore.saveFallbackCompanion(context, entry, wFile, isTelephoto = false)
                                    }
                                    if (teleUsable && tFile != null) {
                                        SpatialVideoStore.saveFallbackCompanion(context, entry, tFile, isTelephoto = true)
                                    }
                                }
                                entry
                            } else {
                                runCatching { context.contentResolver.delete(entry, null, null) }
                                null
                            }
                        } else null
                    } else null
                } finally {
                    runCatching { mFile?.delete() }
                    runCatching { wFile?.delete() }
                    runCatching { tFile?.delete() }
                    runCatching { muxedFile?.delete() }
                }

                lastRecordedLensCount = recordedCount

                isFinalizingFlag.set(false)
                withContext(Dispatchers.Main) {
                    if (savedUri != null) {
                        val label = when (recordedCount) {
                            3 -> "Special Video saved (3 lenses)"
                            2 -> "Special Video saved (2 lenses)"
                            else -> "Special Video saved (1×)"
                        }
                        emitState(null)
                        onSaved(savedUri, label)
                    } else {
                        emitState(null)
                        onError("Could not finalize Special Video recording.")
                    }
                }
            }
        }
    }

    private fun resolveBitrate(size: Size, fps: Int): Int {
        val px = size.width.toLong() * size.height.toLong()
        return when {
            px >= 3840L * 2160L -> if (fps >= 60) 60_000_000 else 40_000_000
            px >= 1920L * 1080L -> if (fps >= 60) 24_000_000 else 16_000_000
            else -> 10_000_000
        }
    }

    private fun resolveCompatibleVideoSize(
        pair: SpatialVideoPhysicalCameraPair,
        preferred: Size,
    ): Size {
        val mainSizes = queryStreamSizes(pair.mainPhysicalId ?: pair.mainCameraId)
            .map { SpecialVideoMath.VideoDims(it.width, it.height) }
        val wideSizes = queryStreamSizes(
            pair.ultraWidePhysicalId ?: fallbackPublicWideCameraId ?: pair.ultraWideCameraId
        ).map { SpecialVideoMath.VideoDims(it.width, it.height) }
        val selected = SpecialVideoMath.selectCommonVideoSize(
            mainSizes = mainSizes,
            wideSizes = wideSizes,
            preferred = SpecialVideoMath.VideoDims(preferred.width, preferred.height),
        )
        return Size(selected.width, selected.height)
    }

    private fun queryStreamSizes(cameraId: String): List<Size> = runCatching {
        val chars = cameraManager.getCameraCharacteristics(cameraId)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val surf = map?.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
        val rec = map?.getOutputSizes(MediaRecorder::class.java)?.toList().orEmpty()
        if (surf.isNotEmpty() && rec.isNotEmpty()) {
            surf.filter { s -> rec.any { it.width == s.width && it.height == s.height } }.ifEmpty { surf }
        } else {
            surf.ifEmpty { rec }
        }
    }.getOrDefault(emptyList())

    private fun computeOrientationHint(cameraId: String): Int {
        val sensorOrient = runCatching {
            cameraManager.getCameraCharacteristics(cameraId)
                .get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        }.getOrDefault(90)
        val displayRot = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
        val fallbackDisplayDeg = when (displayRot) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        return SpecialVideoMath.computeRecordingOrientationHint(
            sensorOrientationDeg = sensorOrient,
            physicalDeviceRotationDeg = physicalDeviceRotationDeg,
            hasPhysicalOrientation = hasPhysicalOrientation,
            fallbackDisplayRotationDeg = fallbackDisplayDeg,
            isFront = false,
        )
    }

    private fun cleanupRecorders() {
        audioPipeline?.stopAndDrain()
        audioPipeline = null
        mainGlEncoder?.stopAndRelease()
        wideGlEncoder?.stopAndRelease()
        mainGlEncoder = null
        wideGlEncoder = null
        mainMirrorActive = false
        wideMirrorActive = false
        isRecordingFlag.set(false)
    }

    private fun handleError(message: String) {
        Log.e(TAG, message)
        cleanupRecorders()
        val errCb = onErrorCallback
        if (errCb != null) {
            mainHandler.post { errCb(message) }
        }
        emitState(message)
    }

    private fun closeDevicesAndSessions() {
        cleanupRecorders()
        stopOrientationListener()
        detachPreviewLayoutAndDisplayListeners()
        runCatching { mainSession?.stopRepeating() }
        runCatching { wideSession?.stopRepeating() }
        runCatching { mainSession?.close() }
        runCatching { wideSession?.close() }
        mainSession = null
        wideSession = null
        runCatching { mainDevice?.close() }
        runCatching { wideDevice?.close() }
        mainDevice = null
        wideDevice = null
        runCatching { mainPreviewSurface?.release() }
        runCatching { widePreviewSurface?.release() }
        mainPreviewSurface = null
        widePreviewSurface = null
        mainPreviewTexture = null
        widePreviewTexture = null
        mainRequestBuilder = null
        wideRequestBuilder = null
        wideBlitBitmap?.let { if (!it.isRecycled) it.recycle() }
        wideBlitBitmap = null
        wideBlitPixels = null
    }

    fun stopPreview() {
        val h = handler
        sessionEpoch.incrementAndGet()
        isStartedFlag.set(false)
        if (h != null) {
            h.post {
                if (!isRecordingFlag.get() && !isFinalizingFlag.get()) {
                    closeDevicesAndSessions()
                    emitState(null)
                }
            }
        } else {
            closeDevicesAndSessions()
        }
    }

    /** Stops the Special Video preview and suspends until all CameraDevice instances are closed. */
    suspend fun stopPreviewAndAwait(timeoutMs: Long = 1000L) {
        val h = handler ?: run {
            closeDevicesAndSessions()
            return
        }
        sessionEpoch.incrementAndGet()
        isStartedFlag.set(false)
        val latch = CountDownLatch(1)
        h.post {
            if (!isRecordingFlag.get() && !isFinalizingFlag.get()) {
                closeDevicesAndSessions()
                emitState(null)
            }
            latch.countDown()
        }
        withContext(Dispatchers.IO) {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        }
    }

    fun release() {
        val h = handler
        sessionEpoch.incrementAndGet()
        isStartedFlag.set(false)
        if (h != null) {
            h.post {
                closeDevicesAndSessions()
                emitState(null)
            }
            h.postDelayed({
                handlerThread?.quitSafely()
                handlerThread = null
                handler = null
            }, 150L)
        } else {
            closeDevicesAndSessions()
        }
    }

    /** Lightweight 4x downsampled preview blit used ONLY when 3-stream HAL fallback omits widePreviewSurface. */
    private fun blitPreviewFromI420(
        view: TextureView,
        i420: ByteArray,
        w: Int,
        h: Int,
        sensorOrient: Int,
    ) {
        val dw = (w / 4).coerceAtLeast(16)
        val dh = (h / 4).coerceAtLeast(16)
        val needed = dw * dh
        val pixels = wideBlitPixels?.takeIf { it.size == needed }
            ?: IntArray(needed).also { wideBlitPixels = it }
        val ySize = w * h
        val cSize = (w / 2) * (h / 2)
        val uOff = ySize
        val vOff = ySize + cSize
        val cw = w / 2

        var idx = 0
        for (dy in 0 until dh) {
            val sy = (dy * 4).coerceAtMost(h - 1)
            val yRow = sy * w
            val cRow = (sy shr 1) * cw
            for (dx in 0 until dw) {
                val sx = (dx * 4).coerceAtMost(w - 1)
                val y = (i420[yRow + sx].toInt() and 0xFF) - 16
                val u = (i420[uOff + cRow + (sx shr 1)].toInt() and 0xFF) - 128
                val v = (i420[vOff + cRow + (sx shr 1)].toInt() and 0xFF) - 128
                val y1192 = 1192 * y.coerceAtLeast(0)
                val r = ((y1192 + 1634 * v) shr 10).coerceIn(0, 255)
                val g = ((y1192 - 833 * v - 400 * u) shr 10).coerceIn(0, 255)
                val b = ((y1192 + 2066 * u) shr 10).coerceIn(0, 255)
                pixels[idx++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        val bmp = wideBlitBitmap?.takeIf { !it.isRecycled && it.width == dw && it.height == dh }
            ?: Bitmap.createBitmap(dw, dh, Bitmap.Config.ARGB_8888).also {
                wideBlitBitmap?.recycle()
                wideBlitBitmap = it
            }
        bmp.setPixels(pixels, 0, dw, 0, 0, dw, dh)
        mainHandler.post {
            if (!view.isAvailable || !view.isAttachedToWindow) return@post
            val canvas: Canvas = view.lockCanvas() ?: return@post
            try {
                canvas.save()
                canvas.translate(canvas.width / 2f, canvas.height / 2f)
                canvas.rotate(sensorOrient.toFloat())
                val srcRect = Rect(0, 0, dw, dh)
                val halfW = if (sensorOrient % 180 != 0) canvas.height / 2f else canvas.width / 2f
                val halfH = if (sensorOrient % 180 != 0) canvas.width / 2f else canvas.height / 2f
                canvas.drawBitmap(bmp, srcRect, android.graphics.RectF(-halfW, -halfH, halfW, halfH), null)
                canvas.restore()
            } finally {
                view.unlockCanvasAndPost(canvas)
            }
        }
    }

    /**
     * Synchronized AAC audio capture + encoder attached exclusively to the 1× Main MP4 muxer.
     * Drops pre-origin and post-stop samples using the exact same BOOTTIME clock as video.
     */
    private class SyncedAudioPipeline(
        private val timeline: SpecialVideoRecordingTimeline,
    ) {
        @Suppress("ArrayInDataClass")
        data class EncodedSample(val data: ByteArray, val info: MediaCodec.BufferInfo)

        private var audioRecord: AudioRecord? = null
        private var codec: MediaCodec? = null
        private var thread: Thread? = null
        private val running = AtomicBoolean(false)
        @Volatile private var stopTimeUs: Long? = null

        val isActive: Boolean get() = running.get()

        var outputFormat: MediaFormat? = null
            private set
        private val pendingSamples = ArrayDeque<EncodedSample>()
        private var onSampleListener: ((EncodedSample) -> Unit)? = null
        private var onFormatListener: ((MediaFormat) -> Unit)? = null
        private var lastWrittenPtsUs = -1L
        private val sampleLock = Any()

        fun attachMuxerCallbacks(
            onFormat: (MediaFormat) -> Unit,
            onSample: (EncodedSample) -> Unit,
        ) {
            synchronized(sampleLock) {
                onFormatListener = onFormat
                onSampleListener = onSample
                outputFormat?.let(onFormat)
                while (pendingSamples.isNotEmpty()) {
                    onSample(pendingSamples.removeFirst())
                }
            }
        }

        @SuppressLint("MissingPermission")
        fun start() {
            val sampleRate = 48_000
            val channelConfig = AudioFormat.CHANNEL_IN_STEREO
            val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig, AudioFormat.ENCODING_PCM_16BIT)
            val bufBytes = maxOf(minBuf * 2, 16_384)
            val record = AudioRecord(
                MediaRecorder.AudioSource.CAMCORDER,
                sampleRate,
                channelConfig,
                AudioFormat.ENCODING_PCM_16BIT,
                bufBytes,
            )
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                runCatching { record.release() }
                return
            }

            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 2).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 192_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
            }
            val mc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            mc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            mc.start()

            audioRecord = record
            codec = mc
            running.set(true)
            record.startRecording()

            thread = Thread({
                val pcm = ByteArray(4096)
                val info = MediaCodec.BufferInfo()
                while (running.get()) {
                    val read = record.read(pcm, 0, pcm.size)
                    if (read <= 0) continue
                    val readEndBootUs = SystemClock.elapsedRealtimeNanos() / 1_000L
                    val batchDurationUs = (read / 4L) * 1_000_000L / sampleRate
                    val batchStartBootUs = readEndBootUs - batchDurationUs

                    val originUs = timeline.currentOriginUs() ?: continue
                    val cutoffUs = stopTimeUs ?: timeline.currentStopTimeUs()
                    if (batchEndBeforeOrigin(batchStartBootUs, originUs)) continue
                    if (cutoffUs != null && batchStartBootUs > cutoffUs) {
                        running.set(false)
                        break
                    }

                    var ptsUs = (batchStartBootUs - originUs).coerceAtLeast(0L)
                    if (ptsUs <= lastWrittenPtsUs) ptsUs = lastWrittenPtsUs + 1L
                    lastWrittenPtsUs = ptsUs

                    val inIdx = runCatching { mc.dequeueInputBuffer(5_000L) }.getOrDefault(-1)
                    if (inIdx >= 0) {
                        val inBuf = mc.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            inBuf.clear()
                            val count = minOf(read, inBuf.remaining())
                            inBuf.put(pcm, 0, count)
                            mc.queueInputBuffer(inIdx, 0, count, ptsUs, 0)
                        }
                    }
                    drainAudioOutput(mc, info, endOfStream = false)
                }
            }, "SpecialVidAudio").apply { start() }
        }

        private fun batchEndBeforeOrigin(batchStartUs: Long, originUs: Long): Boolean =
            batchStartUs < originUs - 20_000L

        fun stopAt(cutoffUs: Long?) {
            stopTimeUs = cutoffUs
        }

        fun stopAndDrain() {
            running.set(false)
            runCatching { thread?.join(600L) }
            thread = null

            val mc = codec
            val rec = audioRecord
            codec = null
            audioRecord = null

            runCatching { rec?.stop() }
            runCatching { rec?.release() }
            if (mc != null) {
                runCatching {
                    val idx = mc.dequeueInputBuffer(10_000L)
                    if (idx >= 0) {
                        mc.queueInputBuffer(
                            idx,
                            0,
                            0,
                            lastWrittenPtsUs.coerceAtLeast(0L),
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                        )
                    }
                    drainAudioOutput(mc, MediaCodec.BufferInfo(), endOfStream = true)
                }
                runCatching { mc.stop() }
                runCatching { mc.release() }
            }
        }

        private fun drainAudioOutput(mc: MediaCodec, info: MediaCodec.BufferInfo, endOfStream: Boolean) {
            var guard = 0
            while (guard++ < 64) {
                val idx = runCatching {
                    mc.dequeueOutputBuffer(info, if (endOfStream) 8_000L else 0L)
                }.getOrDefault(-1)
                when {
                    idx == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!endOfStream) break
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val fmt = mc.outputFormat
                        synchronized(sampleLock) {
                            outputFormat = fmt
                            onFormatListener?.invoke(fmt)
                        }
                    }
                    idx >= 0 -> {
                        val outBuf = mc.getOutputBuffer(idx)
                        if (outBuf != null && info.size > 0 &&
                            (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                        ) {
                            val bytes = ByteArray(info.size)
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            outBuf.get(bytes)
                            val copyInfo = MediaCodec.BufferInfo().apply {
                                set(0, bytes.size, info.presentationTimeUs, info.flags)
                            }
                            val sample = EncodedSample(bytes, copyInfo)
                            synchronized(sampleLock) {
                                val cb = onSampleListener
                                if (cb != null) cb(sample)
                                else if (pendingSamples.size < 256) pendingSamples += sample
                            }
                        }
                        runCatching { mc.releaseOutputBuffer(idx, false) }
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    }
                    else -> break
                }
            }
        }
    }

    /**
     * Dedicated-thread H.264 encoder writing synchronized tracks (`1×`, `0.5×`, or `3.5×` crop).
     * Never blocks Camera2 callbacks and preserves exact BOOTTIME-relative PTS + orientation hint.
     */
    private class SyncedTrackEncoder(
        private val streamId: SpecialVideoRecordingTimeline.StreamId,
        private val outputFile: File,
        private val srcWidth: Int,
        private val srcHeight: Int,
        outWidth: Int,
        outHeight: Int,
        private val cropZoom: Float,
        private val fps: Int,
        private val bitrate: Int,
        private val orientationHint: Int,
        private val timeline: SpecialVideoRecordingTimeline,
        private val audioPipeline: SyncedAudioPipeline?,
    ) {
        private val dstW = (outWidth / 2) * 2
        private val dstH = (outHeight / 2) * 2

        private var encThread: HandlerThread? = null
        private var encHandler: Handler? = null
        private var codec: MediaCodec? = null
        private var muxer: MediaMuxer? = null
        private var videoTrackIndex = -1
        private var audioTrackIndex = -1
        private var videoFormat: MediaFormat? = null
        private var audioFormat: MediaFormat? = null
        private var muxerStarted = false
        private var useSemiPlanarNv12 = false
        private var useFlexibleInputImage = false

        private val pendingVideoSamples = ArrayDeque<Pair<ByteArray, MediaCodec.BufferInfo>>()
        private var packScratch = ByteArray(dstW * dstH * 3 / 2)
        private val lock = Any()
        private var started = false
        @Volatile private var cutoffReached = false

        @Volatile var lastNormalizedPtsUs: Long? = null
            private set
        @Volatile var encodedFrameCount: Int = 0
            private set
        private var muxedVideoSampleCount: Int = 0
        private var lastVideoMuxPtsUs = -1L

        // Precomputed lookup tables for fast center-crop scaling (1× pass-through OR 3.5× telephoto)
        private val xLut = IntArray(dstW)
        private val yLut = IntArray(dstH)
        private val cxLut = IntArray(dstW / 2)
        private val cyLut = IntArray(dstH / 2)

        init {
            val cropW = (srcWidth / cropZoom).toInt().coerceIn(2, srcWidth)
            val cropH = (srcHeight / cropZoom).toInt().coerceIn(2, srcHeight)
            val startX = ((srcWidth - cropW) / 2) and 1.inv()
            val startY = ((srcHeight - cropH) / 2) and 1.inv()
            for (dx in 0 until dstW) {
                xLut[dx] = (startX + (dx * cropW) / dstW).coerceIn(0, srcWidth - 1)
            }
            for (dy in 0 until dstH) {
                yLut[dy] = (startY + (dy * cropH) / dstH).coerceIn(0, srcHeight - 1)
            }
            val startCX = startX / 2
            val startCY = startY / 2
            val srcCW = cropW / 2
            val srcCH = cropH / 2
            for (cx in 0 until dstW / 2) {
                cxLut[cx] = (startCX + (cx * srcCW) / (dstW / 2)).coerceIn(0, srcWidth / 2 - 1)
            }
            for (cy in 0 until dstH / 2) {
                cyLut[cy] = (startCY + (cy * srcCH) / (dstH / 2)).coerceIn(0, srcHeight / 2 - 1)
            }
        }

        fun start() {
            val t = HandlerThread("SpecialEnc_${streamId.logName}").apply { start() }
            encThread = t
            encHandler = Handler(t.looper)

            // Create the actual AVC encoder FIRST so color-format selection matches this exact codec.
            val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            val chosenColorFormat = pickColorFormatForCodec(c)
            useFlexibleInputImage = (chosenColorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            useSemiPlanarNv12 = (chosenColorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar)

            // Do NOT force KEY_STRIDE / KEY_SLICE_HEIGHT — let the hardware encoder choose native
            // alignment and respect Image.Plane strides (or codec.inputFormat strides on fallback).
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, dstW, dstH).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, chosenColorFormat)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            try {
                c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (e: Exception) {
                Log.w(TAG, "Encoder configure failed with colorFormat=$chosenColorFormat (${streamId.logName}), retrying fallback: ${e.message}")
                val fallbackFmt = pickFallbackColorFormat(c, chosenColorFormat)
                useFlexibleInputImage = (fallbackFmt == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                useSemiPlanarNv12 = (fallbackFmt == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar)
                format.setInteger(MediaFormat.KEY_COLOR_FORMAT, fallbackFmt)
                c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
            c.start()

            val m = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            m.setOrientationHint(orientationHint)

            synchronized(lock) {
                codec = c
                muxer = m
                started = true
            }

            audioPipeline?.attachMuxerCallbacks(
                onFormat = { aFmt ->
                    encHandler?.post {
                        synchronized(lock) {
                            if (!started) return@synchronized
                            audioFormat = aFmt
                            maybeStartMuxerLocked()
                        }
                    }
                },
                onSample = { sample ->
                    synchronized(lock) {
                        if (!started || !muxerStarted || audioTrackIndex < 0) return@synchronized
                        val mActive = muxer ?: return@synchronized
                        val buf = ByteBuffer.wrap(sample.data)
                        runCatching { mActive.writeSampleData(audioTrackIndex, buf, sample.info) }
                    }
                },
            )
        }

        private fun pickColorFormatForCodec(c: MediaCodec): Int {
            val formats = runCatching {
                c.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).colorFormats
            }.getOrNull() ?: return MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
            if (MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible in formats) {
                return MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
            }
            if (MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar in formats) {
                return MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
            }
            if (MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar in formats) {
                return MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar
            }
            return MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
        }

        private fun pickFallbackColorFormat(c: MediaCodec, rejected: Int): Int {
            val formats = runCatching {
                c.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).colorFormats
            }.getOrNull() ?: IntArray(0)
            val candidates = intArrayOf(
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
            )
            return candidates.firstOrNull { it != rejected && it in formats }
                ?: MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
        }

        fun markCutoffReached() {
            cutoffReached = true
        }

        fun enqueueCopiedFrame(frame: CopiedYuvFrame) {
            if (cutoffReached || !started) return
            encHandler?.post {
                encodeFrameOnWorker(frame)
            }
        }

        private fun encodeFrameOnWorker(frame: CopiedYuvFrame) {
            synchronized(lock) {
                val c = codec ?: return
                if (!started || cutoffReached) return

                val originUs = timeline.currentOriginUs() ?: return
                val stopUs = timeline.currentStopTimeUs()
                if (stopUs != null && frame.boottimeUs > stopUs) {
                    cutoffReached = true
                    return
                }
                var relPtsUs = (frame.boottimeUs - originUs).coerceAtLeast(0L)
                if (relPtsUs <= lastVideoMuxPtsUs) {
                    relPtsUs = lastVideoMuxPtsUs + (1_000_000L / fps.coerceAtLeast(1))
                }

                var inputIndex = runCatching { c.dequeueInputBuffer(5_000L) }.getOrDefault(-1)
                if (inputIndex < 0) {
                    drainOutputLocked(c, endOfStream = false)
                    inputIndex = runCatching { c.dequeueInputBuffer(15_000L) }.getOrDefault(-1)
                    if (inputIndex < 0) return
                }

                val bytesToPut = prepareInputBuffer(c, inputIndex, frame)
                if (bytesToPut <= 0) {
                    Log.w(TAG, "Skipping empty encoder input buffer (${streamId.logName})")
                    return
                }

                lastVideoMuxPtsUs = relPtsUs
                lastNormalizedPtsUs = relPtsUs
                encodedFrameCount++
                runCatching {
                    c.queueInputBuffer(inputIndex, 0, bytesToPut, relPtsUs, 0)
                }.onFailure { err ->
                    Log.w(TAG, "queueInputBuffer failed (${streamId.logName}): ${err.message}")
                }
                drainOutputLocked(c, endOfStream = false)
            }
        }

        private fun prepareInputBuffer(c: MediaCodec, inputIndex: Int, frame: CopiedYuvFrame): Int {
            val ySrcSize = frame.width * frame.height
            val cSrcSize = (frame.width / 2) * (frame.height / 2)
            val src = frame.i420
            val directCopy = cropZoom == 1.0f && frame.width == dstW && frame.height == dstH
            val activeXLut = if (directCopy) null else xLut
            val activeYLut = if (directCopy) null else yLut
            val activeCXLut = if (directCopy) null else cxLut
            val activeCYLut = if (directCopy) null else cyLut

            if (useFlexibleInputImage) {
                val inputImage = runCatching { c.getInputImage(inputIndex) }.getOrNull()
                if (inputImage != null && inputImage.planes.size >= 3) {
                    val srcCW = frame.width / 2
                    writePlaneFromI420(inputImage.planes[0], src, 0, frame.width, dstW, dstH, activeXLut, activeYLut)
                    writePlaneFromI420(inputImage.planes[1], src, ySrcSize, srcCW, dstW / 2, dstH / 2, activeCXLut, activeCYLut)
                    writePlaneFromI420(inputImage.planes[2], src, ySrcSize + cSrcSize, srcCW, dstW / 2, dstH / 2, activeCXLut, activeCYLut)
                    return dstW * dstH * 3 / 2
                }
            }

            // Fallback: ByteBuffer input respecting the encoder's actual KEY_STRIDE / KEY_SLICE_HEIGHT.
            val inBuf = runCatching { c.getInputBuffer(inputIndex) }.getOrNull() ?: return 0
            inBuf.clear()
            val inFmt = runCatching { c.inputFormat }.getOrNull()
            val stride = (inFmt?.takeIf { it.containsKey(MediaFormat.KEY_STRIDE) }?.getInteger(MediaFormat.KEY_STRIDE) ?: dstW)
                .coerceAtLeast(dstW)
            val sliceHeight = (inFmt?.takeIf { it.containsKey(MediaFormat.KEY_SLICE_HEIGHT) }?.getInteger(MediaFormat.KEY_SLICE_HEIGHT) ?: dstH)
                .coerceAtLeast(dstH)
            val fmtColor = inFmt?.takeIf { it.containsKey(MediaFormat.KEY_COLOR_FORMAT) }?.getInteger(MediaFormat.KEY_COLOR_FORMAT)
            val semiPlanar = when (fmtColor) {
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar -> true
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar -> false
                else -> useSemiPlanarNv12
            }

            val yPlaneBytes = stride * sliceHeight
            val chromaHeight = dstH / 2
            val required = yPlaneBytes + (stride * (sliceHeight / 2)).coerceAtLeast(dstW * chromaHeight)
            if (packScratch.size < required) packScratch = ByteArray(required)
            val dst = packScratch

            // Y plane
            for (dy in 0 until dstH) {
                val sRow = (activeYLut?.get(dy) ?: dy) * frame.width
                val dRow = dy * stride
                if (activeXLut == null) {
                    System.arraycopy(src, sRow, dst, dRow, dstW)
                } else {
                    for (dx in 0 until dstW) {
                        dst[dRow + dx] = src[sRow + activeXLut[dx]]
                    }
                }
            }

            val srcCW = frame.width / 2
            val uOff = ySrcSize
            val vOff = ySrcSize + cSrcSize
            if (semiPlanar) {
                // NV12 interleaved UV with row stride = stride
                for (cy in 0 until chromaHeight) {
                    val cRow = (activeCYLut?.get(cy) ?: cy) * srcCW
                    var dIdx = yPlaneBytes + cy * stride
                    for (cx in 0 until dstW / 2) {
                        val sx = activeCXLut?.get(cx) ?: cx
                        val idx = cRow + sx
                        dst[dIdx++] = src[uOff + idx]
                        dst[dIdx++] = src[vOff + idx]
                    }
                }
            } else {
                // I420 planar U then V with row stride = stride / 2
                val cStride = (stride / 2).coerceAtLeast(dstW / 2)
                val vPlaneStart = yPlaneBytes + cStride * (sliceHeight / 2)
                for (cy in 0 until chromaHeight) {
                    val cRow = (activeCYLut?.get(cy) ?: cy) * srcCW
                    val uRow = yPlaneBytes + cy * cStride
                    val vRow = vPlaneStart + cy * cStride
                    if (activeCXLut == null) {
                        System.arraycopy(src, uOff + cRow, dst, uRow, dstW / 2)
                        System.arraycopy(src, vOff + cRow, dst, vRow, dstW / 2)
                    } else {
                        for (cx in 0 until dstW / 2) {
                            val sx = activeCXLut[cx]
                            dst[uRow + cx] = src[uOff + cRow + sx]
                            dst[vRow + cx] = src[vOff + cRow + sx]
                        }
                    }
                }
            }

            val count = minOf(required, inBuf.remaining())
            inBuf.put(dst, 0, count)
            return count
        }

        private fun writePlaneFromI420(
            plane: Image.Plane,
            src: ByteArray,
            srcOffset: Int,
            srcRowWidth: Int,
            width: Int,
            height: Int,
            xLut: IntArray?,
            yLut: IntArray?,
        ) {
            val dst = plane.buffer
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            val limit = dst.limit()
            if (pixelStride == 1 && xLut == null && yLut == null && rowStride == width && srcRowWidth == width) {
                val bytes = width * height
                if (limit >= bytes && srcOffset + bytes <= src.size) {
                    dst.position(0)
                    dst.put(src, srcOffset, bytes)
                    return
                }
            }
            if (pixelStride == 1) {
                for (dy in 0 until height) {
                    val dstRow = dy * rowStride
                    if (dstRow >= limit) break
                    val sy = yLut?.get(dy) ?: dy
                    val srcRow = srcOffset + sy * srcRowWidth
                    if (xLut == null) {
                        val count = minOf(width, limit - dstRow, src.size - srcRow)
                        if (count > 0) {
                            dst.position(dstRow)
                            dst.put(src, srcRow, count)
                        }
                    } else {
                        val maxCol = minOf(width, limit - dstRow)
                        dst.position(dstRow)
                        for (dx in 0 until maxCol) {
                            dst.put(src[srcRow + xLut[dx]])
                        }
                    }
                }
                return
            }
            for (dy in 0 until height) {
                val dstRow = dy * rowStride
                if (dstRow >= limit) break
                val sy = yLut?.get(dy) ?: dy
                val srcRow = srcOffset + sy * srcRowWidth
                for (dx in 0 until width) {
                    val dstPos = dstRow + dx * pixelStride
                    if (dstPos >= limit) break
                    val sx = xLut?.get(dx) ?: dx
                    dst.put(dstPos, src[srcRow + sx])
                }
            }
        }

        private fun maybeStartMuxerLocked() {
            if (muxerStarted) return
            val m = muxer ?: return
            val vFmt = videoFormat ?: return
            if (audioPipeline?.isActive == true && audioFormat == null) return

            videoTrackIndex = m.addTrack(vFmt)
            audioFormat?.let { aFmt ->
                audioTrackIndex = m.addTrack(aFmt)
            }
            m.start()
            muxerStarted = true

            val vInfo = MediaCodec.BufferInfo()
            while (pendingVideoSamples.isNotEmpty()) {
                val (bytes, origInfo) = pendingVideoSamples.removeFirst()
                vInfo.set(0, bytes.size, origInfo.presentationTimeUs, origInfo.flags)
                val ok = runCatching { m.writeSampleData(videoTrackIndex, ByteBuffer.wrap(bytes), vInfo) }.isSuccess
                if (ok) muxedVideoSampleCount++
            }
        }

        private fun drainOutputLocked(c: MediaCodec, endOfStream: Boolean) {
            val info = MediaCodec.BufferInfo()
            var guard = 0
            while (guard++ < 64) {
                val idx = runCatching {
                    c.dequeueOutputBuffer(info, if (endOfStream) 10_000L else 0L)
                }.getOrDefault(-1)
                when {
                    idx == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!endOfStream) break
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        videoFormat = c.outputFormat
                        maybeStartMuxerLocked()
                    }
                    idx >= 0 -> {
                        val outBuf = c.getOutputBuffer(idx)
                        if (outBuf != null && info.size > 0 &&
                            (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                        ) {
                            if (muxerStarted && videoTrackIndex >= 0) {
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                val ok = runCatching { muxer?.writeSampleData(videoTrackIndex, outBuf, info) }.isSuccess
                                if (ok) muxedVideoSampleCount++
                            } else {
                                val copy = ByteArray(info.size)
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                outBuf.get(copy)
                                val copyInfo = MediaCodec.BufferInfo().apply {
                                    set(0, copy.size, info.presentationTimeUs, info.flags)
                                }
                                if (pendingVideoSamples.size < 120) {
                                    pendingVideoSamples += copy to copyInfo
                                }
                            }
                        }
                        runCatching { c.releaseOutputBuffer(idx, false) }
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    }
                    else -> break
                }
            }
        }

        fun stopAndRelease(): Boolean {
            val h = encHandler
            val done = CountDownLatch(1)
            var result = false

            val finalizeBlock = Runnable {
                synchronized(lock) {
                    if (!started) {
                        done.countDown()
                        return@Runnable
                    }
                    started = false
                    val c = codec
                    val m = muxer
                    codec = null
                    muxer = null
                    result = try {
                        if (c != null) {
                            val inIdx = runCatching { c.dequeueInputBuffer(10_000L) }.getOrDefault(-1)
                            if (inIdx >= 0) {
                                c.queueInputBuffer(
                                    inIdx,
                                    0,
                                    0,
                                    (lastNormalizedPtsUs ?: 0L).coerceAtLeast(0L),
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                )
                            }
                            drainOutputLocked(c, endOfStream = true)
                        }
                        // If audio format never arrived, still start muxer for video-only output
                        if (!muxerStarted && m != null && videoFormat != null) {
                            videoTrackIndex = m.addTrack(videoFormat!!)
                            m.start()
                            muxerStarted = true
                            val vInfo = MediaCodec.BufferInfo()
                            while (pendingVideoSamples.isNotEmpty()) {
                                val (bytes, origInfo) = pendingVideoSamples.removeFirst()
                                vInfo.set(0, bytes.size, origInfo.presentationTimeUs, origInfo.flags)
                                val ok = runCatching { m.writeSampleData(videoTrackIndex, ByteBuffer.wrap(bytes), vInfo) }.isSuccess
                                if (ok) muxedVideoSampleCount++
                            }
                        }
                        if (muxerStarted) {
                            m?.stop()
                        }
                        encodedFrameCount > 0 && muxedVideoSampleCount > 0 && lastNormalizedPtsUs != null
                    } catch (e: Exception) {
                        Log.w(TAG, "SyncedTrackEncoder stop error (${streamId.logName}): ${e.message}")
                        false
                    } finally {
                        runCatching { c?.stop() }
                        runCatching { c?.release() }
                        runCatching { m?.release() }
                        muxerStarted = false
                        pendingVideoSamples.clear()
                        timeline.reportVideoEnd(streamId, lastNormalizedPtsUs)
                    }
                }
                done.countDown()
            }

            if (h != null && encThread?.isAlive == true) {
                h.post(finalizeBlock)
                runCatching { done.await(3_000L, TimeUnit.MILLISECONDS) }
            } else {
                finalizeBlock.run()
            }
            encThread?.quitSafely()
            encThread = null
            encHandler = null
            return result
        }
    }

    companion object {
        private const val TAG = "SpecialVideoEngine"
        private const val ORIGIN_WAIT_TIMEOUT_MS = 2_500L

        /**
         * Fast bulk row copy from any Android Camera2 `YUV_420_888` Image into tightly packed I420.
         * Correctly preserves U/V chroma regardless of NV12 vs NV21 vs I420 plane strides.
         */
        internal fun packImageToI420(image: Image): ByteArray {
            val w = image.width
            val h = image.height
            val ySize = w * h
            val cw = w / 2
            val ch = h / 2
            val cSize = cw * ch
            val out = ByteArray(ySize + cSize * 2)

            val yPlane = image.planes[0]
            val uPlane = image.planes[1]
            val vPlane = image.planes[2]

            copyPlane(yPlane.buffer, yPlane.rowStride, yPlane.pixelStride, w, h, out, 0)
            copyPlane(uPlane.buffer, uPlane.rowStride, uPlane.pixelStride, cw, ch, out, ySize)
            copyPlane(vPlane.buffer, vPlane.rowStride, vPlane.pixelStride, cw, ch, out, ySize + cSize)
            return out
        }

        private fun copyPlane(
            buf: ByteBuffer,
            rowStride: Int,
            pixelStride: Int,
            width: Int,
            height: Int,
            dst: ByteArray,
            dstOffset: Int,
        ) {
            val dup = buf.duplicate()
            val limit = dup.limit()
            if (pixelStride == 1 && rowStride == width && limit >= width * height) {
                dup.position(0)
                dup.get(dst, dstOffset, width * height)
                return
            }
            if (pixelStride == 1) {
                var outIdx = dstOffset
                for (row in 0 until height) {
                    val pos = row * rowStride
                    if (pos + width <= limit) {
                        dup.position(pos)
                        dup.get(dst, outIdx, width)
                    } else if (pos < limit) {
                        val avail = (limit - pos).coerceAtMost(width)
                        dup.position(pos)
                        dup.get(dst, outIdx, avail)
                    }
                    outIdx += width
                }
                return
            }
            // Interleaved chroma (NV12/NV21: pixelStride == 2)
            var outIdx = dstOffset
            for (row in 0 until height) {
                val rowStart = row * rowStride
                for (col in 0 until width) {
                    val pos = rowStart + col * pixelStride
                    dst[outIdx++] = if (pos < limit) dup.get(pos) else 0
                }
            }
        }
    }
}
