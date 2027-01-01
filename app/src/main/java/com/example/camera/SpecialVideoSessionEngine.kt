package com.example.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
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
import android.media.Image
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecInfo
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
import android.view.Surface
import android.view.TextureView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Real multi-lens Special Video engine matching Camera Pro's architecture.
 *
 * Simultaneously previews and records:
 * - 1× Main sensor (with AAC audio when permitted)
 * - 0.5× Ultra-Wide sensor (via logical multi-camera physical outputs, with automatic
 *   dual-CameraDevice fallback on devices that disallow concurrent physical streams)
 * - Optional 3.5× Virtual Telephoto track center-cropped and encoded from the 1× stream
 *
 * On stop, all tracks are muxed via [SpatialVideoStore.muxSpecialVideoIntoPrimary] into ONE
 * self-contained MediaStore MP4 containing the `PHOTON_SPECIAL_VIDEO_V1` lens track map,
 * allowing the in-app Gallery to switch camera angles seamlessly at any playback timestamp.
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
    )

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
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

    private var mainPreviewSurface: Surface? = null
    private var widePreviewSurface: Surface? = null
    private var mainPreviewTexture: SurfaceTexture? = null
    private var widePreviewTexture: SurfaceTexture? = null

    private var mainRecorder: MediaRecorder? = null
    private var wideRecorder: MediaRecorder? = null
    private var mainTempFile: File? = null
    private var wideTempFile: File? = null
    private var teleTempFile: File? = null

    private var teleReader: ImageReader? = null
    private var teleEncoder: VirtualTelephotoEncoder? = null

    private var activePair: SpatialVideoPhysicalCameraPair? = null
    private var recordSize: Size = Size(1920, 1080)
    private var targetFps: Int = 30
    private var mainAeFpsRange: Range<Int> = Range(24, 30)
    private var wideAeFpsRange: Range<Int> = Range(24, 30)
    private var virtualTeleEnabled: Boolean = false
    private var recordAudioEnabled: Boolean = true
    private var currentZoomRatio: Float = 1f
    private var currentOrientationHint: Int = 90
    private var activeLens: ActiveLens = ActiveLens.MAIN
    private var mainActiveArray: Rect? = null
    private var mainMaxDigitalZoom: Float = 8f
    private var usingLogicalPhysicalMode: Boolean = false
    private val isRecordingFlag = AtomicBoolean(false)
    private val isFinalizingFlag = AtomicBoolean(false)
    private val isStartedFlag = AtomicBoolean(false)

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

        h.post {
            try {
                closeDevicesAndSessions()
                val availableIds = runCatching { cameraManager.cameraIdList.toSet() }.getOrDefault(emptySet())
                if (pair.mainCameraId !in availableIds) {
                    handleError("Main camera (${pair.mainCameraId}) is unavailable.")
                    return@post
                }
                activePair = pair
                virtualTeleEnabled = virtualTelephoto
                targetFps = fps.coerceIn(24, 30)
                activeLens = ActiveLens.MAIN
                currentZoomRatio = 1f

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

                // Only use logical physical outputs when the parent truly exposes BOTH physical IDs.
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
                    cameraManager.getCameraCharacteristics(pair.ultraWidePhysicalId ?: pair.ultraWideCameraId)
                }.getOrNull() ?: mainChars

                mainActiveArray = mainChars?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                mainMaxDigitalZoom = (mainChars?.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 8f)
                    .coerceAtLeast(1f)
                mainAeFpsRange = pickSupportedFpsRange(mainChars, targetFps)
                wideAeFpsRange = pickSupportedFpsRange(wideChars, targetFps)
                recordSize = resolveCompatibleVideoSize(pair, preferredSize)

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
                val mainOrientation = mainChars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                mainTextureView.post {
                    applyTextureTransform(mainTextureView, recordSize, mainOrientation)
                }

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
                    val wideOrientation = wideChars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: mainOrientation
                    wideTextureView.post {
                        applyTextureTransform(wideTextureView, recordSize, wideOrientation)
                    }
                } else {
                    widePreviewTexture = null
                    widePreviewSurface = null
                }

                isStartedFlag.set(true)
                emitState("Opening Special Video cameras…")

                openMainCameraWithRetry(pair, availableIds, h, attempt = 0)
            } catch (t: Throwable) {
                Log.e(TAG, "Unexpected error starting Special Video preview", t)
                handleError("Could not start Special Video: ${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openMainCameraWithRetry(
        pair: SpatialVideoPhysicalCameraPair,
        availableIds: Set<String>,
        h: Handler,
        attempt: Int,
    ) {
        if (!isStartedFlag.get()) return
        try {
            cameraManager.openCamera(pair.mainCameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (!isStartedFlag.get()) {
                        runCatching { camera.close() }
                        return
                    }
                    mainDevice = camera
                    try {
                        if (usingLogicalPhysicalMode) {
                            configureLogicalPreviewSession(camera, pair)
                        } else {
                            configureSinglePreviewSession(camera, isMain = true, targetSurface = mainPreviewSurface)
                            if (pair.ultraWideCameraId in availableIds) {
                                openSecondaryWideDevice(pair)
                            }
                        }
                    } catch (t: Throwable) {
                        Log.e(TAG, "Preview session setup failed after open", t)
                        fallbackToDualDeviceMode(pair)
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
                    if (error == CameraDevice.StateCallback.ERROR_CAMERA_IN_USE && attempt < 2 && isStartedFlag.get()) {
                        h.postDelayed({ openMainCameraWithRetry(pair, availableIds, h, attempt + 1) }, 350L)
                        return
                    }
                    handleError("Main camera error ($error) in Special Video.")
                }
            }, h)
        } catch (e: android.hardware.camera2.CameraAccessException) {
            if (e.reason == android.hardware.camera2.CameraAccessException.CAMERA_IN_USE && attempt < 2 && isStartedFlag.get()) {
                h.postDelayed({ openMainCameraWithRetry(pair, availableIds, h, attempt + 1) }, 350L)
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
    private fun openSecondaryWideDevice(pair: SpatialVideoPhysicalCameraPair) {
        val h = ensureHandler()
        val wideId = pair.ultraWideCameraId
        if (wideId == pair.mainCameraId) return
        try {
            cameraManager.openCamera(wideId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    wideDevice = camera
                    configureSinglePreviewSession(camera, isMain = false, targetSurface = widePreviewSurface)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (wideDevice === camera) wideDevice = null
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (wideDevice === camera) wideDevice = null
                    Log.w(TAG, "Secondary 0.5x camera failed ($error)")
                }
            }, h)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to open secondary 0.5x camera: ${e.message}")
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
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, mainAeFpsRange)
                                applyDigitalZoom(this, currentZoomRatio)
                            }
                            mainRequestBuilder = req
                            session.setRepeatingRequest(req.build(), null, handler)
                            emitState("Special Video ready (0.5× + 1×${if (virtualTeleEnabled) " + 3.5×" else ""})")
                        }.onFailure { err ->
                            Log.e(TAG, "Logical preview request failed", err)
                            fallbackToDualDeviceMode(pair)
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        Log.w(TAG, "Logical multi-camera physical preview failed; falling back to dual CameraDevice mode")
                        fallbackToDualDeviceMode(pair)
                    }
                }
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Could not build logical preview session config", t)
            fallbackToDualDeviceMode(pair)
            return
        }
        runCatching { device.createCaptureSession(sessionConfig) }.onFailure {
            fallbackToDualDeviceMode(pair)
        }
    }

    private fun fallbackToDualDeviceMode(pair: SpatialVideoPhysicalCameraPair) {
        usingLogicalPhysicalMode = false
        val main = mainDevice ?: return
        configureSinglePreviewSession(main, isMain = true, targetSurface = mainPreviewSurface)
        if (pair.ultraWideCameraId != pair.mainCameraId) {
            openSecondaryWideDevice(pair)
        } else {
            emitState("Special Video active (single physical stream fallback)")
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
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, if (isMain) mainAeFpsRange else wideAeFpsRange)
                                if (isMain) applyDigitalZoom(this, currentZoomRatio)
                            }
                            if (isMain) {
                                mainSession = session
                                mainRequestBuilder = req
                                emitState("Special Video ready")
                            } else {
                                wideSession = session
                                wideRequestBuilder = req
                            }
                            session.setRepeatingRequest(req.build(), null, handler)
                        }.onFailure { err ->
                            Log.w(TAG, "Single preview request failed (isMain=$isMain)", err)
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        Log.w(TAG, "Preview session configure failed (isMain=$isMain)")
                    }
                },
                handler,
            )
        }
    }

    fun updateVirtualTelephoto(enabled: Boolean) {
        if (isRecordingFlag.get() || isFinalizingFlag.get()) return
        virtualTeleEnabled = enabled
        emitState("Special Video ready (0.5× + 1×${if (enabled) " + 3.5×" else ""})")
    }

    fun setActiveLens(lens: ActiveLens) {
        activeLens = lens
        // Keep the physical 1× sensor stream uncropped (1.0f) so both the saved 1× MP4 track
        // and the 3.5× virtual telephoto center-crop encoder stay undistorted while the UI
        // preview smoothly animates to 3.5×. Matches Camera Pro's exact Special Video behavior.
        currentZoomRatio = 1f
        applyZoomInternal(1f)
        emitState()
    }

    private fun applyTextureTransform(view: TextureView, bufferSize: Size, sensorOrientationDegrees: Int) {
        runCatching {
            if (!view.isAvailable || !view.isAttachedToWindow) return
            val vw = view.width.toFloat()
            val vh = view.height.toFloat()
            if (vw <= 0f || vh <= 0f) return
            val swapped = (sensorOrientationDegrees % 180) != 0
            val contentW = (if (swapped) bufferSize.height else bufferSize.width).toFloat()
            val contentH = (if (swapped) bufferSize.width else bufferSize.height).toFloat()
            if (contentW <= 0f || contentH <= 0f) return
            val scale = maxOf(vw / contentW, vh / contentH)
            val matrix = android.graphics.Matrix()
            val cx = vw / 2f
            val cy = vh / 2f
            matrix.setScale((contentW * scale) / vw, (contentH * scale) / vh, cx, cy)
            val rot = context.getSystemService(DisplayManager::class.java)
                ?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
            val displayRotDeg = when (rot) {
                Surface.ROTATION_90 -> 90f
                Surface.ROTATION_180 -> 180f
                Surface.ROTATION_270 -> 270f
                else -> 0f
            }
            if (displayRotDeg != 0f) {
                matrix.postRotate(-displayRotDeg, cx, cy)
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
        val ratio = zoom.coerceIn(1f, mainMaxDigitalZoom)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, ratio)
        } else {
            val active = mainActiveArray ?: return
            val cropW = (active.width() / ratio).toInt().coerceAtLeast(2)
            val cropH = (active.height() / ratio).toInt().coerceAtLeast(2)
            val left = (active.left + (active.width() - cropW) / 2)
            val top = (active.top + (active.height() - cropH) / 2)
            builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(left, top, left + cropW, top + cropH))
        }
    }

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
                onError("Special Video cameras are not ready yet.")
                return@post
            }

            recordAudioEnabled = recordAudio && hasAudioPermission
            timeline.reset(includeTelephoto = virtualTeleEnabled)
            currentOrientationHint = computeOrientationHint(pair.mainPhysicalId ?: pair.mainCameraId)

            val stamp = System.currentTimeMillis()
            val cacheDir = File(context.cacheDir, "special_video_tmp").apply { mkdirs() }
            val mFile = File(cacheDir, "sp_main_$stamp.mp4")
            val wFile = File(cacheDir, "sp_wide_$stamp.mp4")
            val tFile = if (virtualTeleEnabled) File(cacheDir, "sp_tele_$stamp.mp4") else null
            mainTempFile = mFile
            wideTempFile = wFile
            teleTempFile = tFile

            try {
                mainRecorder = buildMediaRecorder(mFile, includeAudio = recordAudioEnabled)
                val mainRecSurface = mainRecorder!!.surface

                val hasDualWideTarget = usingLogicalPhysicalMode || wideDevice != null
                val wideRecSurface = if (hasDualWideTarget) {
                    wideRecorder = buildMediaRecorder(wFile, includeAudio = false)
                    wideRecorder!!.surface
                } else null

                if (virtualTeleEnabled && tFile != null) {
                    val reader = ImageReader.newInstance(
                        recordSize.width,
                        recordSize.height,
                        ImageFormat.YUV_420_888,
                        3,
                    )
                    val encoder = VirtualTelephotoEncoder(
                        outputFile = tFile,
                        srcWidth = recordSize.width,
                        srcHeight = recordSize.height,
                        outWidth = minOf(recordSize.width, 1920),
                        outHeight = minOf(recordSize.height, 1080),
                        fps = targetFps,
                        orientationHint = currentOrientationHint,
                        timeline = timeline,
                    )
                    encoder.start()
                    reader.setOnImageAvailableListener({ r ->
                        val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                        try {
                            encoder.submitFrame(img)
                        } finally {
                            img.close()
                        }
                    }, h)
                    teleReader = reader
                    teleEncoder = encoder
                }

                if (usingLogicalPhysicalMode && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && wideRecSurface != null) {
                    configureLogicalRecordSession(mDevice, pair, mainRecSurface, wideRecSurface, onStarted, onError)
                } else {
                    configureDualRecordSessions(mDevice, wideDevice, mainRecSurface, wideRecSurface, onStarted, onError)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start Special Video recording", e)
                cleanupRecorders()
                onError("Special Video recording failed to start: ${e.message}")
            }
        }
    }

    private fun configureLogicalRecordSession(
        device: CameraDevice,
        pair: SpatialVideoPhysicalCameraPair,
        mainRecSurface: Surface,
        wideRecSurface: Surface,
        onStarted: () -> Unit,
        onError: (String) -> Unit,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        val mainPreview = mainPreviewSurface?.takeIf { it.isValid }
        val widePreview = widePreviewSurface?.takeIf { it.isValid }
        val configs = mutableListOf<OutputConfiguration>()
        if (mainPreview != null) {
            configs += OutputConfiguration(mainPreview).apply { pair.mainPhysicalId?.let { setPhysicalCameraId(it) } }
        }
        configs += OutputConfiguration(mainRecSurface).apply { pair.mainPhysicalId?.let { setPhysicalCameraId(it) } }
        if (widePreview != null) {
            configs += OutputConfiguration(widePreview).apply { pair.ultraWidePhysicalId?.let { setPhysicalCameraId(it) } }
        }
        configs += OutputConfiguration(wideRecSurface).apply { pair.ultraWidePhysicalId?.let { setPhysicalCameraId(it) } }
        teleReader?.surface?.let { tSurf ->
            configs += OutputConfiguration(tSurf).apply { pair.mainPhysicalId?.let { setPhysicalCameraId(it) } }
        }

        val sessionConfig = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            configs,
            sessionExecutor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    mainSession = session
                    try {
                        val req = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                            if (mainPreview != null) addTarget(mainPreview)
                            addTarget(mainRecSurface)
                            if (widePreview != null) addTarget(widePreview)
                            addTarget(wideRecSurface)
                            teleReader?.surface?.let { addTarget(it) }
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, mainAeFpsRange)
                            applyDigitalZoom(this, currentZoomRatio)
                        }
                        mainRequestBuilder = req
                        session.setRepeatingRequest(req.build(), null, handler)
                        val startUs = SystemClock.elapsedRealtimeNanos() / 1_000L
                        mainRecorder?.start()
                        timeline.reportFirstAcceptedFrame(SpecialVideoRecordingTimeline.StreamId.MAIN, startUs)
                        wideRecorder?.start()
                        timeline.reportFirstAcceptedFrame(SpecialVideoRecordingTimeline.StreamId.ULTRA_WIDE, startUs)
                        isRecordingFlag.set(true)
                        emitState("Recording Special Video")
                        onStarted()
                    } catch (e: Exception) {
                        Log.e(TAG, "Logical record session start failed", e)
                        cleanupRecorders()
                        onError("Special Video capture failed: ${e.message}")
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    Log.w(TAG, "Logical record session configure failed; trying dual-device fallback")
                    cleanupRecorders()
                    onError("Device rejected simultaneous multi-lens recording stream.")
                }
            }
        )
        device.createCaptureSession(sessionConfig)
    }

    @Suppress("DEPRECATION")
    private fun configureDualRecordSessions(
        mDevice: CameraDevice,
        wDevice: CameraDevice?,
        mainRecSurface: Surface,
        wideRecSurface: Surface?,
        onStarted: () -> Unit,
        onError: (String) -> Unit,
    ) {
        val mainPreview = mainPreviewSurface?.takeIf { it.isValid }
        val mainTargets = buildList {
            if (mainPreview != null) add(mainPreview)
            add(mainRecSurface)
            teleReader?.surface?.let { add(it) }
        }
        mDevice.createCaptureSession(
            mainTargets,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    mainSession = session
                    try {
                        val req = mDevice.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                            mainTargets.forEach { addTarget(it) }
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, mainAeFpsRange)
                            applyDigitalZoom(this, currentZoomRatio)
                        }
                        mainRequestBuilder = req
                        session.setRepeatingRequest(req.build(), null, handler)
                        val startUs = SystemClock.elapsedRealtimeNanos() / 1_000L
                        mainRecorder?.start()
                        timeline.reportFirstAcceptedFrame(SpecialVideoRecordingTimeline.StreamId.MAIN, startUs)

                        if (wDevice != null && wideRecSurface != null) {
                            startSecondaryWideRecordSession(wDevice, wideRecSurface)
                        } else {
                            timeline.reportFirstAcceptedFrame(SpecialVideoRecordingTimeline.StreamId.ULTRA_WIDE, startUs)
                        }
                        isRecordingFlag.set(true)
                        emitState("Recording Special Video")
                        onStarted()
                    } catch (e: Exception) {
                        Log.e(TAG, "Dual record main start failed", e)
                        cleanupRecorders()
                        onError("Special Video failed to start: ${e.message}")
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    cleanupRecorders()
                    onError("Failed to configure main Special Video session.")
                }
            },
            handler,
        )
    }

    @Suppress("DEPRECATION")
    private fun startSecondaryWideRecordSession(wDevice: CameraDevice, wideRecSurface: Surface) {
        val widePreview = widePreviewSurface?.takeIf { it.isValid }
        val targets = buildList {
            if (widePreview != null) add(widePreview)
            add(wideRecSurface)
        }
        runCatching {
            wDevice.createCaptureSession(
                targets,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        wideSession = session
                        runCatching {
                            val req = wDevice.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                                targets.forEach { addTarget(it) }
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, wideAeFpsRange)
                            }
                            wideRequestBuilder = req
                            session.setRepeatingRequest(req.build(), null, handler)
                            wideRecorder?.start()
                            timeline.reportFirstAcceptedFrame(
                                SpecialVideoRecordingTimeline.StreamId.ULTRA_WIDE,
                                SystemClock.elapsedRealtimeNanos() / 1_000L,
                            )
                        }.onFailure { err ->
                            Log.w(TAG, "Secondary 0.5x record start failed: ${err.message}")
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        Log.w(TAG, "Secondary 0.5x record session configure failed")
                    }
                },
                handler,
            )
        }
    }

    fun stopRecording(
        onSaved: (Uri, String) -> Unit,
        onError: (String) -> Unit,
    ) {
        val h = handler ?: run {
            onError("Special Video session was not active.")
            return
        }
        h.post {
            if (!isRecordingFlag.getAndSet(false)) return@post
            isFinalizingFlag.set(true)
            timeline.requestStop()
            emitState("Saving Special Video…")

            val mFile = mainTempFile
            val wFile = wideTempFile
            val tFile = teleTempFile
            val mRec = mainRecorder
            val wRec = wideRecorder
            val tEnc = teleEncoder
            val tRdr = teleReader
            mainRecorder = null
            wideRecorder = null
            teleEncoder = null
            teleReader = null
            mainTempFile = null
            wideTempFile = null
            teleTempFile = null

            runCatching { mainSession?.stopRepeating() }
            runCatching { wideSession?.stopRepeating() }
            runCatching { tRdr?.close() }

            scope.launch {
                val mainOk = stopRecorderSafely(mRec, "1x")
                val wideOk = stopRecorderSafely(wRec, "0.5x")
                val teleOk = tEnc?.stopAndRelease() ?: false

                // Restore preview immediately while muxing runs in background
                h.post {
                    val pair = activePair
                    val dev = mainDevice
                    if (isStartedFlag.get() && pair != null && dev != null) {
                        if (usingLogicalPhysicalMode) configureLogicalPreviewSession(dev, pair)
                        else {
                            configureSinglePreviewSession(dev, isMain = true, targetSurface = mainPreviewSurface)
                            wideDevice?.let { configureSinglePreviewSession(it, isMain = false, targetSurface = widePreviewSurface) }
                        }
                    }
                }

                val savedUri = if (mainOk && mFile != null && SpatialVideoStore.isUsableVideoFile(mFile)) {
                    val entry = SpatialVideoStore.createPrimaryVideoEntry(context, "VID_SP")
                    if (entry != null) {
                        val published = SpatialVideoStore.publishFileToMediaStore(context, mFile, entry)
                        if (published) {
                            val wideUsable = wideOk && wFile != null && SpatialVideoStore.isUsableVideoFile(wFile)
                            val teleUsable = teleOk && tFile != null && SpatialVideoStore.isUsableVideoFile(tFile)
                            if (wideUsable && wFile != null) {
                                val muxed = SpatialVideoStore.muxSpecialVideoIntoPrimary(
                                    context = context,
                                    primaryVideoUri = entry,
                                    ultraWideFile = wFile,
                                    telephotoFile = tFile?.takeIf { teleUsable },
                                )
                                if (!muxed) {
                                    SpatialVideoStore.saveFallbackCompanion(context, entry, wFile, isTelephoto = false)
                                    if (teleUsable && tFile != null) {
                                        SpatialVideoStore.saveFallbackCompanion(context, entry, tFile, isTelephoto = true)
                                    }
                                }
                            }
                            entry
                        } else null
                    } else null
                } else null

                runCatching { mFile?.delete() }
                runCatching { wFile?.delete() }
                runCatching { tFile?.delete() }

                isFinalizingFlag.set(false)
                withContext(Dispatchers.Main) {
                    if (savedUri != null) {
                        emitState("Special Video ready")
                        onSaved(savedUri, "Special Video saved")
                    } else {
                        emitState("Save failed")
                        onError("Could not finalize Special Video recording.")
                    }
                }
            }
        }
    }

    private fun stopRecorderSafely(recorder: MediaRecorder?, label: String): Boolean {
        if (recorder == null) return false
        return try {
            recorder.stop()
            true
        } catch (e: Exception) {
            Log.w(TAG, "MediaRecorder stop failed ($label): ${e.message}")
            false
        } finally {
            runCatching { recorder.reset() }
            runCatching { recorder.release() }
        }
    }

    @Suppress("DEPRECATION")
    private fun buildMediaRecorder(outputFile: File, includeAudio: Boolean): MediaRecorder {
        val rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            MediaRecorder()
        }
        rec.apply {
            if (includeAudio) setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
            setVideoSource(MediaRecorder.VideoSource.SURFACE)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setOutputFile(outputFile.absolutePath)
            setVideoEncodingBitRate(resolveBitrate(recordSize, targetFps))
            setVideoFrameRate(targetFps)
            setVideoSize(recordSize.width, recordSize.height)
            setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            if (includeAudio) {
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioSamplingRate(48_000)
                setAudioEncodingBitRate(192_000)
                setAudioChannels(2)
            }
            setOrientationHint(currentOrientationHint)
            prepare()
        }
        return rec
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
        val wideSizes = queryStreamSizes(pair.ultraWidePhysicalId ?: pair.ultraWideCameraId)
        val common = if (wideSizes.isNotEmpty()) {
            mainSizes.filter { ms -> wideSizes.any { it.width == ms.width && it.height == ms.height } }
        } else mainSizes
        val pool = common.ifEmpty { mainSizes }.ifEmpty { listOf(Size(1920, 1080)) }
        val targetRatio = preferred.width.toFloat() / preferred.height.coerceAtLeast(1)
        // Prefer 1080p 16:9 for reliable simultaneous dual encoding across Android hardware.
        return pool
            .filter { it.width in 1280..1920 && it.height in 720..1080 }
            .minByOrNull { s ->
                val ratioErr = abs(s.width.toFloat() / s.height.coerceAtLeast(1) - targetRatio)
                ratioErr * 10_000f - (s.width * s.height) / 1000f
            }
            ?: pool.minByOrNull { s ->
                abs(s.width - preferred.width) + abs(s.height - preferred.height)
            }
            ?: Size(1920, 1080)
    }

    private fun queryStreamSizes(cameraId: String): List<Size> = runCatching {
        val chars = cameraManager.getCameraCharacteristics(cameraId)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        map?.getOutputSizes(MediaRecorder::class.java)?.toList().orEmpty()
    }.getOrDefault(emptyList())

    private fun computeOrientationHint(cameraId: String): Int {
        val sensorOrient = runCatching {
            cameraManager.getCameraCharacteristics(cameraId)
                .get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        }.getOrDefault(90)
        val displayRot = context.getSystemService(DisplayManager::class.java)
            ?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
        val displayDeg = when (displayRot) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        return (sensorOrient - displayDeg + 360) % 360
    }

    private fun cleanupRecorders() {
        runCatching { mainRecorder?.release() }
        runCatching { wideRecorder?.release() }
        mainRecorder = null
        wideRecorder = null
        runCatching { teleReader?.close() }
        teleReader = null
        teleEncoder?.stopAndRelease()
        teleEncoder = null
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
    }

    fun stopPreview() {
        val h = handler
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

    fun release() {
        val h = handler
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

    /**
     * Real software-cropped 3.5× virtual telephoto encoder consuming YUV_420_888 frames
     * from the 1× main sensor stream and outputting a synchronized H.264 MP4 track.
     */
    private class VirtualTelephotoEncoder(
        private val outputFile: File,
        private val srcWidth: Int,
        private val srcHeight: Int,
        private val outWidth: Int,
        private val outHeight: Int,
        private val fps: Int,
        private val orientationHint: Int,
        private val timeline: SpecialVideoRecordingTimeline,
    ) {
        private var codec: MediaCodec? = null
        private var muxer: MediaMuxer? = null
        private var trackIndex = -1
        private var muxerStarted = false
        private var firstPtsNs = -1L
        private var lastPtsUs = -1L
        private val bufferInfo = MediaCodec.BufferInfo()
        private var yuvBuf = ByteArray(outWidth * outHeight * 3 / 2)
        private val lock = Any()
        private var started = false

        fun start() {
            val w = (outWidth / 2) * 2
            val h = (outHeight / 2) * 2
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                setInteger(MediaFormat.KEY_BIT_RATE, if (w >= 1920) 14_000_000 else 8_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            c.start()
            val m = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            m.setOrientationHint(orientationHint)
            codec = c
            muxer = m
            started = true
        }

        fun submitFrame(image: Image) {
            synchronized(lock) {
                val c = codec ?: return
                if (!started) return
                val inputIndex = c.dequeueInputBuffer(0L)
                if (inputIndex < 0) {
                    drainOutput(c, endOfStream = false)
                    return
                }
                val cropZoom = 3.5f
                val w = (outWidth / 2) * 2
                val h = (outHeight / 2) * 2
                val required = w * h * 3 / 2

                val inputImage = runCatching { c.getInputImage(inputIndex) }.getOrNull()
                val bytesToPut = if (inputImage != null) {
                    cropScaleYuv420IntoImage(image, cropZoom, w, h, inputImage)
                    required
                } else {
                    val inBuf = c.getInputBuffer(inputIndex) ?: return
                    inBuf.clear()
                    if (yuvBuf.size < required) yuvBuf = ByteArray(required)
                    cropScaleYuv420ToI420(image, cropZoom, w, h, yuvBuf)
                    val count = minOf(required, inBuf.remaining())
                    inBuf.put(yuvBuf, 0, count)
                    count
                }

                val tsNs = image.timestamp
                if (firstPtsNs < 0L) {
                    firstPtsNs = tsNs
                    timeline.reportFirstAcceptedFrame(
                        SpecialVideoRecordingTimeline.StreamId.TELEPHOTO,
                        tsNs / 1_000L,
                    )
                }
                var ptsUs = ((tsNs - firstPtsNs) / 1_000L).coerceAtLeast(0L)
                if (ptsUs <= lastPtsUs) ptsUs = lastPtsUs + (1_000_000L / fps.coerceAtLeast(1))
                lastPtsUs = ptsUs

                c.queueInputBuffer(inputIndex, 0, bytesToPut, ptsUs, 0)
                drainOutput(c, endOfStream = false)
            }
        }

        /** Writes cropped YUV directly into MediaCodec's native input Image planes (handles NV12 & I420). */
        private fun cropScaleYuv420IntoImage(
            src: Image,
            zoom: Float,
            dstW: Int,
            dstH: Int,
            dst: Image,
        ) {
            val cropW = (srcWidth / zoom).toInt().coerceIn(2, srcWidth)
            val cropH = (srcHeight / zoom).toInt().coerceIn(2, srcHeight)
            val startX = ((srcWidth - cropW) / 2) and 1.inv()
            val startY = ((srcHeight - cropH) / 2) and 1.inv()

            val srcY = src.planes[0]
            val srcU = src.planes[1]
            val srcV = src.planes[2]
            val dstY = dst.planes[0]
            val dstU = dst.planes[1]
            val dstV = dst.planes[2]

            val syBuf = srcY.buffer
            val dyBuf = dstY.buffer
            for (dy in 0 until dstH.coerceAtMost(dst.height)) {
                val sy = (startY + (dy * cropH) / dstH).coerceIn(0, src.height - 1)
                val sRow = sy * srcY.rowStride
                val dRow = dy * dstY.rowStride
                for (dx in 0 until dstW.coerceAtMost(dst.width)) {
                    val sx = (startX + (dx * cropW) / dstW).coerceIn(0, src.width - 1)
                    val sPos = (sRow + sx * srcY.pixelStride).coerceIn(0, syBuf.limit() - 1)
                    val dPos = dRow + dx * dstY.pixelStride
                    if (dPos in 0 until dyBuf.limit()) dyBuf.put(dPos, syBuf.get(sPos))
                }
            }

            val dstChromaW = (dstW / 2).coerceAtMost(dst.width / 2)
            val dstChromaH = (dstH / 2).coerceAtMost(dst.height / 2)
            val srcChromaW = cropW / 2
            val srcChromaH = cropH / 2
            val startCX = startX / 2
            val startCY = startY / 2

            val suBuf = srcU.buffer
            val svBuf = srcV.buffer
            val duBuf = dstU.buffer
            val dvBuf = dstV.buffer
            for (cy in 0 until dstChromaH) {
                val scy = (startCY + (cy * srcChromaH) / dstChromaH).coerceIn(0, src.height / 2 - 1)
                val suRow = scy * srcU.rowStride
                val svRow = scy * srcV.rowStride
                val duRow = cy * dstU.rowStride
                val dvRow = cy * dstV.rowStride
                for (cx in 0 until dstChromaW) {
                    val scx = (startCX + (cx * srcChromaW) / dstChromaW).coerceIn(0, src.width / 2 - 1)
                    val suPos = (suRow + scx * srcU.pixelStride).coerceIn(0, suBuf.limit() - 1)
                    val svPos = (svRow + scx * srcV.pixelStride).coerceIn(0, svBuf.limit() - 1)
                    val duPos = duRow + cx * dstU.pixelStride
                    val dvPos = dvRow + cx * dstV.pixelStride
                    if (duPos in 0 until duBuf.limit()) duBuf.put(duPos, suBuf.get(suPos))
                    if (dvPos in 0 until dvBuf.limit()) dvBuf.put(dvPos, svBuf.get(svPos))
                }
            }
        }

        private fun cropScaleYuv420ToI420(
            image: Image,
            zoom: Float,
            dstW: Int,
            dstH: Int,
            out: ByteArray,
        ) {
            val cropW = (srcWidth / zoom).toInt().coerceIn(2, srcWidth)
            val cropH = (srcHeight / zoom).toInt().coerceIn(2, srcHeight)
            val startX = ((srcWidth - cropW) / 2) and 1.inv()
            val startY = ((srcHeight - cropH) / 2) and 1.inv()

            val yPlane = image.planes[0]
            val uPlane = image.planes[1]
            val vPlane = image.planes[2]
            val yBuf = yPlane.buffer
            val uBuf = uPlane.buffer
            val vBuf = vPlane.buffer

            val yRowStride = yPlane.rowStride
            val yPixStride = yPlane.pixelStride
            var outIdx = 0
            for (dy in 0 until dstH) {
                val sy = (startY + (dy * cropH) / dstH).coerceIn(0, image.height - 1)
                val rowOff = sy * yRowStride
                for (dx in 0 until dstW) {
                    val sx = (startX + (dx * cropW) / dstW).coerceIn(0, image.width - 1)
                    out[outIdx++] = yBuf.get((rowOff + sx * yPixStride).coerceIn(0, yBuf.limit() - 1))
                }
            }
            val dstChromaW = dstW / 2
            val dstChromaH = dstH / 2
            val srcChromaW = cropW / 2
            val srcChromaH = cropH / 2
            val startCX = startX / 2
            val startCY = startY / 2
            val uRowStride = uPlane.rowStride
            val uPixStride = uPlane.pixelStride
            val vRowStride = vPlane.rowStride
            val vPixStride = vPlane.pixelStride
            for (cy in 0 until dstChromaH) {
                val scy = (startCY + (cy * srcChromaH) / dstChromaH).coerceIn(0, image.height / 2 - 1)
                val uRow = scy * uRowStride
                for (cx in 0 until dstChromaW) {
                    val scx = (startCX + (cx * srcChromaW) / dstChromaW).coerceIn(0, image.width / 2 - 1)
                    out[outIdx++] = uBuf.get((uRow + scx * uPixStride).coerceIn(0, uBuf.limit() - 1))
                }
            }
            for (cy in 0 until dstChromaH) {
                val scy = (startCY + (cy * srcChromaH) / dstChromaH).coerceIn(0, image.height / 2 - 1)
                val vRow = scy * vRowStride
                for (cx in 0 until dstChromaW) {
                    val scx = (startCX + (cx * srcChromaW) / dstChromaW).coerceIn(0, image.width / 2 - 1)
                    out[outIdx++] = vBuf.get((vRow + scx * vPixStride).coerceIn(0, vBuf.limit() - 1))
                }
            }
        }

        private fun drainOutput(c: MediaCodec, endOfStream: Boolean) {
            var guard = 0
            while (guard++ < 64) {
                val idx = c.dequeueOutputBuffer(bufferInfo, if (endOfStream) 10_000L else 0L)
                when {
                    idx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (!endOfStream) break
                    }
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val m = muxer ?: return
                        if (!muxerStarted) {
                            trackIndex = m.addTrack(c.outputFormat)
                            m.start()
                            muxerStarted = true
                        }
                    }
                    idx >= 0 -> {
                        val outBuf = c.getOutputBuffer(idx)
                        if (outBuf != null && muxerStarted && bufferInfo.size > 0 &&
                            (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                        ) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            muxer?.writeSampleData(trackIndex, outBuf, bufferInfo)
                        }
                        c.releaseOutputBuffer(idx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    }
                    else -> break
                }
            }
        }

        fun stopAndRelease(): Boolean {
            synchronized(lock) {
                if (!started) return false
                started = false
                val c = codec
                val m = muxer
                codec = null
                muxer = null
                return try {
                    if (c != null) {
                        val inIdx = c.dequeueInputBuffer(10_000L)
                        if (inIdx >= 0) {
                            c.queueInputBuffer(inIdx, 0, 0, lastPtsUs.coerceAtLeast(0L), MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        }
                        drainOutput(c, endOfStream = true)
                    }
                    if (muxerStarted) m?.stop()
                    true
                } catch (e: Exception) {
                    Log.w(TAG, "VirtualTelephotoEncoder stop error: ${e.message}")
                    false
                } finally {
                    runCatching { c?.stop() }
                    runCatching { c?.release() }
                    runCatching { m?.release() }
                    muxerStarted = false
                }
            }
        }
    }

    companion object {
        private const val TAG = "SpecialVideoEngine"
    }
}
