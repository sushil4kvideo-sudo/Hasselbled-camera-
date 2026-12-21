package com.example.camera

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.CamcorderProfile
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Result metadata returned after stopping a native Camera2 Surface-based video recording.
 */
data class NativeVideoResult(
    val uri: Uri,
    val width: Int,
    val height: Int,
    val captureFps: Double,
    val playbackFps: Int,
    val durationMs: Long,
    val modeLabel: String,
    val isConstrainedHighSpeed: Boolean,
    val toastMessage: String
)

/**
 * Dedicated **Native Camera2 Surface -> Hardware MediaRecorder** engine used EXCLUSIVELY for:
 * - **Slow Motion (`SLO_MO`)**: Uses `CameraConstrainedHighSpeedCaptureSession` + `setRepeatingBurst`
 *   where supported (falling back to regular high-FPS Camera2 Surface session when supported by AE ranges).
 *   Sets `setVideoFrameRate(30)` + `setCaptureRate(captureFps)` for genuine slow-motion playback timestamps.
 * - **Time-Lapse (`TIME_LAPSE`)**: Uses regular Camera2 Surface session + `MediaRecorder` with
 *   `CamcorderProfile.QUALITY_TIME_LAPSE_*` (or explicit H.264), `setVideoFrameRate(outputFps)`,
 *   and `setCaptureRate(1.0 / intervalSec)`. Locks AE/AWB after convergence to prevent flicker.
 *
 * STRICTLY ZERO YUV ImageReader, ZERO YUV-to-RGB conversion, ZERO OpenGL frame processing!
 */
class NativeCamera2VideoRecorder(private val context: Context) {

    private val tag = "[NATIVE_CAM2_VIDEO]"
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private val lock = Any()
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var mediaRecorder: MediaRecorder? = null
    private var outputUri: Uri? = null
    private var outputPfd: ParcelFileDescriptor? = null

    private var activeLens: DetectedLensInfo? = null
    private var activeMode: Mode = Mode.IDLE
    private var activeSlowMoOption: SlowMoOption? = null
    private var activeTimeLapseOption: TimeLapseResolutionOption? = null
    private var activeTimeLapseIntervalSec: Double = 1.0
    private var activeTimeLapseOutputFps: Int = 30
    private var activePreviewSize: Size = Size(1920, 1080)
    private var activeSensorOrientation: Int = 90
    private var activeDisplayRotationDeg: Int = 0
    private var activeZoomRatio: Float = 1.0f
    private var activeEvIndex: Int = 0
    private var activeTorchOn: Boolean = false
    private var recordingStartUptimeMs: Long = 0L
    private var timeLapseAeLocked: Boolean = false
    private val recordingActive = AtomicBoolean(false)
    private val stopping = AtomicBoolean(false)

    private enum class Mode {
        IDLE,
        SLO_MO_PREVIEW,
        SLO_MO_RECORDING,
        TIME_LAPSE_PREVIEW,
        TIME_LAPSE_RECORDING
    }

    val isActive: Boolean
        get() = synchronized(lock) { device != null && activeMode != Mode.IDLE }

    val isRecording: Boolean
        get() = recordingActive.get()

    val isPreviewing: Boolean
        get() = synchronized(lock) {
            device != null && (activeMode == Mode.SLO_MO_PREVIEW || activeMode == Mode.TIME_LAPSE_PREVIEW)
        }

    /**
     * Opens a live native Camera2 Surface preview matching the exact Slow-Mo or Time-Lapse stream aspect.
     */
    @SuppressLint("MissingPermission")
    fun startPreview(
        lens: DetectedLensInfo,
        previewSurface: Surface,
        streamSize: Size,
        isSlowMo: Boolean,
        slowMoOption: SlowMoOption?,
        timeLapseOption: TimeLapseResolutionOption?,
        timeLapseIntervalSec: Double,
        timeLapseOutputFps: Int,
        displayRotationDeg: Int,
        initialZoomRatio: Float,
        onPreviewConfigured: (sensorOrientation: Int, previewStreamSize: Size) -> Unit,
        onError: (String) -> Unit
    ) {
        release()
        val t = HandlerThread("ProCamNativeSurfaceVideo").apply { start() }
        val h = Handler(t.looper)

        val metaId = lens.physicalId ?: lens.cameraId
        val chars = runCatching { cameraManager.getCameraCharacteristics(metaId) }.getOrNull()
            ?: runCatching { cameraManager.getCameraCharacteristics(lens.cameraId) }.getOrNull()
        val sensorOrient = chars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: if (lens.isFront) 270 else 90

        synchronized(lock) {
            thread = t
            handler = h
            activeLens = lens
            activeMode = if (isSlowMo) Mode.SLO_MO_PREVIEW else Mode.TIME_LAPSE_PREVIEW
            activeSlowMoOption = slowMoOption
            activeTimeLapseOption = timeLapseOption
            activeTimeLapseIntervalSec = timeLapseIntervalSec.coerceAtLeast(0.2)
            activeTimeLapseOutputFps = timeLapseOutputFps.coerceIn(24, 60)
            activePreviewSize = streamSize
            activeSensorOrientation = sensorOrient
            activeDisplayRotationDeg = displayRotationDeg
            activeZoomRatio = initialZoomRatio
            this.previewSurface = previewSurface
            timeLapseAeLocked = false
        }

        val openCameraId = if (lens.physicalId != null && lens.isStandalonePublic) lens.physicalId else lens.cameraId
        Log.i(
            tag,
            "Opening native preview: mode=${if (isSlowMo) "SLO_MO" else "TIME_LAPSE"} " +
                "openId=$openCameraId phys=${lens.physicalId} size=${streamSize.width}x${streamSize.height} " +
                "chs=${slowMoOption?.isConstrainedHighSpeed == true} fps=${slowMoOption?.captureFps ?: timeLapseOutputFps}"
        )

        try {
            cameraManager.openCamera(
                openCameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(cam: CameraDevice) {
                        synchronized(lock) {
                            if (thread !== t) {
                                cam.close()
                                return
                            }
                            device = cam
                        }
                        configurePreviewSession(
                            cam = cam,
                            lens = lens,
                            surface = previewSurface,
                            isSlowMo = isSlowMo,
                            slowMoOption = slowMoOption,
                            h = h,
                            onConfigured = { onPreviewConfigured(sensorOrient, streamSize) },
                            onError = onError
                        )
                    }

                    override fun onDisconnected(cam: CameraDevice) {
                        Log.w(tag, "Camera disconnected ($openCameraId)")
                        release()
                        onError("Camera disconnected")
                    }

                    override fun onError(cam: CameraDevice, error: Int) {
                        Log.e(tag, "Camera error=$error ($openCameraId)")
                        release()
                        onError("Camera2 error ($error) on native video session")
                    }
                },
                h
            )
        } catch (ex: Throwable) {
            Log.e(tag, "openCamera failed for native surface video", ex)
            release()
            onError("Failed opening camera: ${ex.localizedMessage ?: ex.javaClass.simpleName}")
        }
    }

    /**
     * Begins hardware Surface-based Slow Motion or Time-Lapse recording.
     */
    fun startRecording(
        onStarted: () -> Unit,
        onError: (String) -> Unit
    ) {
        if (recordingActive.get() || stopping.get()) return

        val cam: CameraDevice
        val h: Handler
        val pSurf: Surface
        val lens: DetectedLensInfo
        val isSlowMo: Boolean
        val slowMo: SlowMoOption?
        val tlOpt: TimeLapseResolutionOption?
        val tlIntervalSec: Double
        val tlOutFps: Int
        val sensorOrient: Int
        val displayRot: Int
        val zoom: Float
        val ev: Int
        val torch: Boolean

        synchronized(lock) {
            cam = device ?: return onError("Native camera is not ready")
            h = handler ?: return onError("Native camera handler unavailable")
            pSurf = previewSurface?.takeIf { it.isValid } ?: return onError("Preview surface unavailable")
            lens = activeLens ?: return onError("No active lens")
            isSlowMo = activeMode == Mode.SLO_MO_PREVIEW
            slowMo = activeSlowMoOption
            tlOpt = activeTimeLapseOption
            tlIntervalSec = activeTimeLapseIntervalSec
            tlOutFps = activeTimeLapseOutputFps
            sensorOrient = activeSensorOrientation
            displayRot = activeDisplayRotationDeg
            zoom = activeZoomRatio
            ev = activeEvIndex
            torch = activeTorchOn
        }

        if (isSlowMo && slowMo == null) {
            onError("Slow-motion is not supported on this lens")
            return
        }
        if (!isSlowMo && tlOpt == null) {
            onError("Time-lapse resolution is not supported on this lens")
            return
        }

        // Release old preview-only session before attaching the fresh MediaRecorder surface
        val prevSession = synchronized(lock) { session.also { session = null } }
        runCatching { prevSession?.stopRepeating() }
        runCatching { prevSession?.close() }

        val orientationHint = computeVideoOrientationHint(sensorOrient, displayRot, lens.isFront)
        val prefix = if (isSlowMo) "SLOMO_${slowMo!!.captureFps}FPS_" else "TL_"
        val created = createMediaStoreVideoOutput(prefix) ?: run {
            onError("Failed creating MediaStore output file")
            return
        }
        val uri = created.first
        val pfd = created.second

        val recorder = buildConfiguredRecorder(
            pfd = pfd,
            isSlowMo = isSlowMo,
            slowMo = slowMo,
            timeLapse = tlOpt,
            timeLapseIntervalSec = tlIntervalSec,
            timeLapseOutputFps = tlOutFps,
            orientationHint = orientationHint
        ) ?: run {
            runCatching { pfd.close() }
            runCatching { context.contentResolver.delete(uri, null, null) }
            onError("Failed configuring hardware MediaRecorder")
            return
        }

        val recSurface = runCatching { recorder.surface }.getOrNull() ?: run {
            runCatching { recorder.release() }
            runCatching { pfd.close() }
            runCatching { context.contentResolver.delete(uri, null, null) }
            onError("MediaRecorder surface unavailable")
            return
        }

        synchronized(lock) {
            mediaRecorder = recorder
            outputUri = uri
            outputPfd = pfd
            activeMode = if (isSlowMo) Mode.SLO_MO_RECORDING else Mode.TIME_LAPSE_RECORDING
            timeLapseAeLocked = false
        }

        val useConstrainedHighSpeed = isSlowMo &&
            slowMo!!.isConstrainedHighSpeed &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
        val usePhysicalRouting = lens.physicalId != null &&
            !lens.isStandalonePublic &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P

        val stateCallback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                synchronized(lock) {
                    if (device !== cam) {
                        runCatching { s.close() }
                        return
                    }
                    session = s
                }
                try {
                    val reqBuilder = cam.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                        addTarget(pSurf)
                        addTarget(recSurface)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                        set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO)
                        set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                        set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, ev)
                        set(
                            CaptureRequest.FLASH_MODE,
                            if (torch) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
                        )
                        if (isSlowMo && slowMo != null) {
                            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, slowMo.fpsRange)
                            // Optical/video EIS is often incompatible with constrained high-speed sessions
                            set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                        } else {
                            // Standard smooth 30fps preview feeding hardware time-lapse frame-rate decimation
                            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(30, 30))
                        }
                        applyZoom(this, lens, zoom)
                    }

                    if (useConstrainedHighSpeed && s is CameraConstrainedHighSpeedCaptureSession) {
                        val burst = s.createHighSpeedRequestList(reqBuilder.build())
                        s.setRepeatingBurst(burst, null, h)
                    } else {
                        var frameCount = 0
                        val tlCallback = if (!isSlowMo) {
                            object : CameraCaptureSession.CaptureCallback() {
                                override fun onCaptureCompleted(
                                    cs: CameraCaptureSession,
                                    request: CaptureRequest,
                                    result: TotalCaptureResult
                                ) {
                                    frameCount++
                                    // Lock AE + AWB after ~1.5s convergence so long time-lapse videos
                                    // do not pump brightness or shift white balance between frames!
                                    if (!timeLapseAeLocked && frameCount >= 45) {
                                        val aeState = result.get(CaptureResult.CONTROL_AE_STATE)
                                        val awbState = result.get(CaptureResult.CONTROL_AWB_STATE)
                                        val settled = (aeState == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                                            aeState == CaptureResult.CONTROL_AE_STATE_LOCKED) &&
                                            (awbState == CaptureResult.CONTROL_AWB_STATE_CONVERGED ||
                                                awbState == CaptureResult.CONTROL_AWB_STATE_LOCKED)
                                        if (settled || frameCount >= 90) {
                                            timeLapseAeLocked = true
                                            runCatching {
                                                val lockReq = cam.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                                                    addTarget(pSurf)
                                                    addTarget(recSurface)
                                                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                                                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                                                    set(CaptureRequest.CONTROL_AE_LOCK, true)
                                                    set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                                                    set(CaptureRequest.CONTROL_AWB_LOCK, true)
                                                    set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO)
                                                    set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, ev)
                                                    set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(30, 30))
                                                    set(
                                                        CaptureRequest.FLASH_MODE,
                                                        if (torch) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
                                                    )
                                                    applyZoom(this, lens, activeZoomRatio)
                                                }.build()
                                                cs.setRepeatingRequest(lockReq, null, h)
                                                Log.i(tag, "Time-lapse AE/AWB locked at frame #$frameCount for flicker-free stability")
                                            }
                                        }
                                    }
                                }
                            }
                        } else null
                        s.setRepeatingRequest(reqBuilder.build(), tlCallback, h)
                    }

                    recorder.start()
                    recordingStartUptimeMs = SystemClock.uptimeMillis()
                    recordingActive.set(true)
                    Log.i(
                        tag,
                        "Started native recording: mode=${if (isSlowMo) "SLO_MO(${slowMo!!.captureFps}fps->${slowMo.playbackFps}fps,CHS=$useConstrainedHighSpeed)" else "TIME_LAPSE(interval=${tlIntervalSec}s,out=${tlOutFps}fps)"}"
                    )
                    onStarted()
                } catch (ex: Throwable) {
                    Log.e(tag, "Failed starting native MediaRecorder session", ex)
                    cleanupFailedRecording()
                    onError("Recording failed: ${ex.localizedMessage ?: ex.javaClass.simpleName}")
                }
            }

            override fun onConfigureFailed(s: CameraCaptureSession) {
                Log.e(tag, "Native Camera2 recording session configureFailed (chs=$useConstrainedHighSpeed)")
                cleanupFailedRecording()
                onError(
                    if (isSlowMo) {
                        "Hardware rejected ${slowMo!!.resolution.label} @ ${slowMo.captureFps}fps high-speed session"
                    } else {
                        "Hardware rejected time-lapse session configuration"
                    }
                )
            }
        }

        try {
            val targets = listOf(pSurf, recSurface)
            if (useConstrainedHighSpeed && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                @Suppress("DEPRECATION")
                cam.createConstrainedHighSpeedCaptureSession(targets, stateCallback, h)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val exec = Executor { cmd -> h.post(cmd) }
                val configs = targets.map { surf ->
                    OutputConfiguration(surf).apply {
                        if (usePhysicalRouting && lens.physicalId != null) {
                            setPhysicalCameraId(lens.physicalId)
                        }
                    }
                }
                cam.createCaptureSession(
                    SessionConfiguration(SessionConfiguration.SESSION_REGULAR, configs, exec, stateCallback)
                )
            } else {
                @Suppress("DEPRECATION")
                cam.createCaptureSession(targets, stateCallback, h)
            }
        } catch (ex: Throwable) {
            Log.e(tag, "createCaptureSession threw during native recording start", ex)
            cleanupFailedRecording()
            onError("Unable to start recording session: ${ex.localizedMessage ?: ex.javaClass.simpleName}")
        }
    }

    /**
     * Stops hardware recording cleanly, verifies the saved MP4, and restores the live preview session.
     */
    suspend fun stopRecording(): Result<NativeVideoResult> = withContext(Dispatchers.IO) {
        if (!recordingActive.get()) {
            return@withContext Result.failure(IllegalStateException("Not recording"))
        }
        if (!stopping.compareAndSet(false, true)) {
            return@withContext Result.failure(IllegalStateException("Already stopping"))
        }

        val oldSession: CameraCaptureSession?
        val rec: MediaRecorder?
        val uri: Uri?
        val pfd: ParcelFileDescriptor?
        val wasSlowMo: Boolean
        val slowMo: SlowMoOption?
        val tlOpt: TimeLapseResolutionOption?
        val tlIntervalSec: Double
        val tlOutFps: Int
        val elapsedMs: Long
        val cam: CameraDevice?
        val lens: DetectedLensInfo?
        val pSurf: Surface?
        val h: Handler?

        synchronized(lock) {
            oldSession = session; session = null
            rec = mediaRecorder; mediaRecorder = null
            uri = outputUri; outputUri = null
            pfd = outputPfd; outputPfd = null
            wasSlowMo = activeMode == Mode.SLO_MO_RECORDING
            slowMo = activeSlowMoOption
            tlOpt = activeTimeLapseOption
            tlIntervalSec = activeTimeLapseIntervalSec
            tlOutFps = activeTimeLapseOutputFps
            elapsedMs = (SystemClock.uptimeMillis() - recordingStartUptimeMs).coerceAtLeast(0L)
            activeMode = if (wasSlowMo) Mode.SLO_MO_PREVIEW else Mode.TIME_LAPSE_PREVIEW
            cam = device
            lens = activeLens
            pSurf = previewSurface?.takeIf { it.isValid }
            h = handler
        }

        recordingActive.set(false)

        try {
            // Ensure minimum frames flushed for valid MP4 moov atom
            if (elapsedMs < 350L) {
                runCatching { Thread.sleep(350L - elapsedMs) }
            }
            runCatching { oldSession?.stopRepeating() }
            runCatching { oldSession?.abortCaptures() }
            runCatching { oldSession?.close() }

            var stopOk = false
            try {
                rec?.stop()
                stopOk = true
            } catch (ex: RuntimeException) {
                Log.w(tag, "MediaRecorder.stop failed (too short or no frames): ${ex.message}")
            } finally {
                runCatching { rec?.reset() }
                runCatching { rec?.release() }
                runCatching { pfd?.close() }
            }

            if (!stopOk || uri == null) {
                if (uri != null) runCatching { context.contentResolver.delete(uri, null, null) }
                return@withContext Result.failure(IllegalStateException("Recording stopped before enough frames were captured"))
            }

            // Probe actual finalized MP4 duration and dimensions
            val meta = probeSavedVideo(uri)
            val w = meta.first ?: if (wasSlowMo) slowMo?.width ?: 0 else tlOpt?.width ?: 0
            val hPx = meta.second ?: if (wasSlowMo) slowMo?.height ?: 0 else tlOpt?.height ?: 0
            val durationMs = meta.third ?: elapsedMs

            val capFps = if (wasSlowMo) (slowMo?.captureFps?.toDouble() ?: 120.0) else HighSpeedMatrixMath.computeTimeLapseCaptureFps(tlIntervalSec)
            val pbFps = if (wasSlowMo) (slowMo?.playbackFps ?: 30) else tlOutFps
            val modeLabel = if (wasSlowMo) {
                val factor = slowMo?.slowFactor?.let { String.format(Locale.US, "%.0f×", it) } ?: "Slo-Mo"
                "Slow-Mo ${slowMo?.captureFps}→${pbFps}fps ($factor)"
            } else {
                val speed = (tlIntervalSec * pbFps).let { if (it >= 10.0) "${it.toInt()}×" else String.format(Locale.US, "%.1f×", it) }
                "Time-Lapse ${formatInterval(tlIntervalSec)} ($speed)"
            }
            val toast = if (w > 0 && hPx > 0) {
                "$modeLabel saved · ${w}×${hPx}"
            } else {
                "$modeLabel saved"
            }

            Log.i(tag, "VERIFIED SAVED: $toast uri=$uri dur=${durationMs}ms chs=${slowMo?.isConstrainedHighSpeed == true}")
            Result.success(
                NativeVideoResult(
                    uri = uri,
                    width = w,
                    height = hPx,
                    captureFps = capFps,
                    playbackFps = pbFps,
                    durationMs = durationMs,
                    modeLabel = modeLabel,
                    isConstrainedHighSpeed = wasSlowMo && (slowMo?.isConstrainedHighSpeed == true),
                    toastMessage = toast
                )
            )
        } finally {
            stopping.set(false)
            // Restore live Camera2 preview cleanly for the next take
            if (cam != null && lens != null && pSurf != null && h != null) {
                configurePreviewSession(
                    cam = cam,
                    lens = lens,
                    surface = pSurf,
                    isSlowMo = wasSlowMo,
                    slowMoOption = slowMo,
                    h = h,
                    onConfigured = {},
                    onError = { Log.w(tag, "Failed restoring native preview after stop: $it") }
                )
            }
        }
    }

    /**
     * Applies live zoom / EV / torch updates onto the active native preview or recording request.
     */
    fun applyControls(evIndex: Int, torchOn: Boolean, zoomRatio: Float) {
        val cam: CameraDevice
        val s: CameraCaptureSession
        val pSurf: Surface
        val lens: DetectedLensInfo
        val h: Handler
        val isSlowMo: Boolean
        val isRec: Boolean
        val slowMo: SlowMoOption?
        val recSurf: Surface?
        synchronized(lock) {
            activeEvIndex = evIndex
            activeTorchOn = torchOn
            activeZoomRatio = zoomRatio
            cam = device ?: return
            s = session ?: return
            pSurf = previewSurface?.takeIf { it.isValid } ?: return
            lens = activeLens ?: return
            h = handler ?: return
            isSlowMo = activeMode == Mode.SLO_MO_PREVIEW || activeMode == Mode.SLO_MO_RECORDING
            isRec = activeMode == Mode.SLO_MO_RECORDING || activeMode == Mode.TIME_LAPSE_RECORDING
            slowMo = activeSlowMoOption
            recSurf = if (isRec) runCatching { mediaRecorder?.surface?.takeIf { it.isValid } }.getOrNull() else null
        }

        runCatching {
            val tmpl = if (isRec || (isSlowMo && slowMo?.isConstrainedHighSpeed == true)) {
                CameraDevice.TEMPLATE_RECORD
            } else {
                CameraDevice.TEMPLATE_PREVIEW
            }
            val req = cam.createCaptureRequest(tmpl).apply {
                addTarget(pSurf)
                recSurf?.let { addTarget(it) }
                set(
                    CaptureRequest.CONTROL_AF_MODE,
                    if (isRec) CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                    else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                )
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO)
                set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evIndex)
                set(
                    CaptureRequest.FLASH_MODE,
                    if (torchOn) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
                )
                if (isSlowMo && slowMo != null) {
                    set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, slowMo.fpsRange)
                }
                if (isRec && !isSlowMo && timeLapseAeLocked) {
                    set(CaptureRequest.CONTROL_AE_LOCK, true)
                    set(CaptureRequest.CONTROL_AWB_LOCK, true)
                }
                applyZoom(this, lens, zoomRatio)
            }
            if (isSlowMo && slowMo?.isConstrainedHighSpeed == true && s is CameraConstrainedHighSpeedCaptureSession) {
                s.setRepeatingBurst(s.createHighSpeedRequestList(req.build()), null, h)
            } else {
                s.setRepeatingRequest(req.build(), null, h)
            }
        }.onFailure {
            Log.w(tag, "Failed applying live native controls: ${it.message}")
        }
    }

    fun release() {
        recordingActive.set(false)
        stopping.set(false)
        val oldSession: CameraCaptureSession?
        val oldDevice: CameraDevice?
        val oldRec: MediaRecorder?
        val oldPfd: ParcelFileDescriptor?
        val oldUri: Uri?
        val oldThread: HandlerThread?
        synchronized(lock) {
            oldSession = session; session = null
            oldDevice = device; device = null
            oldRec = mediaRecorder; mediaRecorder = null
            oldPfd = outputPfd; outputPfd = null
            oldUri = outputUri; outputUri = null
            oldThread = thread; thread = null
            handler = null
            previewSurface = null
            activeLens = null
            activeMode = Mode.IDLE
            activeSlowMoOption = null
            activeTimeLapseOption = null
            timeLapseAeLocked = false
        }
        runCatching { oldSession?.stopRepeating() }
        runCatching { oldSession?.close() }
        runCatching { oldDevice?.close() }
        runCatching { oldRec?.reset() }
        runCatching { oldRec?.release() }
        runCatching { oldPfd?.close() }
        if (oldUri != null) runCatching { context.contentResolver.delete(oldUri, null, null) }
        runCatching { oldThread?.quitSafely() }
    }

    private fun configurePreviewSession(
        cam: CameraDevice,
        lens: DetectedLensInfo,
        surface: Surface,
        isSlowMo: Boolean,
        slowMoOption: SlowMoOption?,
        h: Handler,
        onConfigured: () -> Unit,
        onError: (String) -> Unit
    ) {
        if (!surface.isValid) {
            onError("Preview surface invalidated")
            return
        }
        val useChsPreview = isSlowMo &&
            slowMoOption?.isConstrainedHighSpeed == true &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
        val usePhysicalRouting = lens.physicalId != null &&
            !lens.isStandalonePublic &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P

        val cb = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                synchronized(lock) {
                    if (device !== cam) {
                        runCatching { s.close() }
                        return
                    }
                    session = s
                }
                try {
                    val req = cam.createCaptureRequest(
                        if (useChsPreview) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW
                    ).apply {
                        addTarget(surface)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                        set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO)
                        set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                        if (isSlowMo && slowMoOption != null) {
                            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, slowMoOption.fpsRange)
                        }
                        applyZoom(this, lens, activeZoomRatio)
                    }
                    if (useChsPreview && s is CameraConstrainedHighSpeedCaptureSession) {
                        s.setRepeatingBurst(s.createHighSpeedRequestList(req.build()), null, h)
                    } else {
                        s.setRepeatingRequest(req.build(), null, h)
                    }
                    onConfigured()
                } catch (ex: Throwable) {
                    Log.e(tag, "Preview repeating request failed", ex)
                    // Some OEM HALs reject constrained high-speed session with preview-only surface;
                    // retry gracefully with a regular preview session (recording itself still uses CHS!).
                    if (useChsPreview) {
                        runCatching { s.close() }
                        configureRegularPreviewFallback(cam, lens, surface, h, onConfigured, onError)
                    } else {
                        onError("Native video preview failed: ${ex.localizedMessage ?: ex.javaClass.simpleName}")
                    }
                }
            }

            override fun onConfigureFailed(s: CameraCaptureSession) {
                if (useChsPreview) {
                    configureRegularPreviewFallback(cam, lens, surface, h, onConfigured, onError)
                } else {
                    onError("Failed configuring native video preview")
                }
            }
        }

        try {
            if (useChsPreview && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                @Suppress("DEPRECATION")
                cam.createConstrainedHighSpeedCaptureSession(listOf(surface), cb, h)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val exec = Executor { cmd -> h.post(cmd) }
                val cfg = OutputConfiguration(surface).apply {
                    if (usePhysicalRouting && lens.physicalId != null) {
                        setPhysicalCameraId(lens.physicalId)
                    }
                }
                cam.createCaptureSession(
                    SessionConfiguration(SessionConfiguration.SESSION_REGULAR, listOf(cfg), exec, cb)
                )
            } else {
                @Suppress("DEPRECATION")
                cam.createCaptureSession(listOf(surface), cb, h)
            }
        } catch (ex: Throwable) {
            if (useChsPreview) {
                configureRegularPreviewFallback(cam, lens, surface, h, onConfigured, onError)
            } else {
                onError("Unable to open native preview session: ${ex.localizedMessage ?: ex.javaClass.simpleName}")
            }
        }
    }

    private fun configureRegularPreviewFallback(
        cam: CameraDevice,
        lens: DetectedLensInfo,
        surface: Surface,
        h: Handler,
        onConfigured: () -> Unit,
        onError: (String) -> Unit
    ) {
        val cb = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                synchronized(lock) {
                    if (device !== cam) {
                        runCatching { s.close() }
                        return
                    }
                    session = s
                }
                runCatching {
                    val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(surface)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                        set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO)
                        set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                        applyZoom(this, lens, activeZoomRatio)
                    }.build()
                    s.setRepeatingRequest(req, null, h)
                    onConfigured()
                }.onFailure {
                    onError("Native preview fallback failed: ${it.localizedMessage ?: it.javaClass.simpleName}")
                }
            }

            override fun onConfigureFailed(s: CameraCaptureSession) {
                onError("Unable to configure camera preview")
            }
        }
        runCatching {
            @Suppress("DEPRECATION")
            cam.createCaptureSession(listOf(surface), cb, h)
        }.onFailure {
            onError("Unable to open preview fallback: ${it.localizedMessage ?: it.javaClass.simpleName}")
        }
    }

    private fun buildConfiguredRecorder(
        pfd: ParcelFileDescriptor,
        isSlowMo: Boolean,
        slowMo: SlowMoOption?,
        timeLapse: TimeLapseResolutionOption?,
        timeLapseIntervalSec: Double,
        timeLapseOutputFps: Int,
        orientationHint: Int
    ): MediaRecorder? {
        return runCatching {
            val rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(context)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            if (isSlowMo && slowMo != null) {
                // Genuine slow-motion: record at real high captureFps, tag output container at playbackFps (30fps)
                // NO audio source (CameraConstrainedHighSpeedCaptureSession forbids audio).
                rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                rec.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                rec.setVideoSize(slowMo.width, slowMo.height)
                rec.setVideoEncodingBitRate(slowMo.bitrateBps)
                rec.setVideoFrameRate(slowMo.playbackFps)
                rec.setCaptureRate(slowMo.captureFps.toDouble())
                rec.setOrientationHint(orientationHint)
                rec.setOutputFile(pfd.fileDescriptor)
                rec.prepare()
            } else if (timeLapse != null) {
                val camIdInt = activeLens?.cameraId?.toIntOrNull()
                val profile = if (camIdInt != null && timeLapse.camcorderProfileQuality != null) {
                    runCatching { CamcorderProfile.get(camIdInt, timeLapse.camcorderProfileQuality) }.getOrNull()
                } else null

                if (profile != null) {
                    // Use OEM-tuned time-lapse profile when available, then explicitly enforce output FPS & interval
                    rec.setProfile(profile)
                    rec.setVideoSize(timeLapse.width, timeLapse.height)
                    rec.setVideoEncodingBitRate(timeLapse.bitrateBps)
                    rec.setVideoFrameRate(timeLapseOutputFps)
                } else {
                    rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                    rec.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                    rec.setVideoSize(timeLapse.width, timeLapse.height)
                    rec.setVideoEncodingBitRate(timeLapse.bitrateBps)
                    rec.setVideoFrameRate(timeLapseOutputFps)
                }
                // Time-lapse capture rate = 1 / intervalSeconds (completely distinct from output playback FPS!)
                val captureFps = HighSpeedMatrixMath.computeTimeLapseCaptureFps(timeLapseIntervalSec)
                rec.setCaptureRate(captureFps)
                rec.setOrientationHint(orientationHint)
                rec.setOutputFile(pfd.fileDescriptor)
                rec.prepare()
            } else {
                rec.release()
                return null
            }
            rec
        }.onFailure {
            Log.e(tag, "buildConfiguredRecorder failed", it)
        }.getOrNull()
    }

    private fun cleanupFailedRecording() {
        recordingActive.set(false)
        val rec: MediaRecorder?
        val pfd: ParcelFileDescriptor?
        val uri: Uri?
        val cam: CameraDevice?
        val lens: DetectedLensInfo?
        val pSurf: Surface?
        val h: Handler?
        val isSlowMo: Boolean
        val slowMo: SlowMoOption?
        synchronized(lock) {
            rec = mediaRecorder; mediaRecorder = null
            pfd = outputPfd; outputPfd = null
            uri = outputUri; outputUri = null
            isSlowMo = activeMode == Mode.SLO_MO_RECORDING
            activeMode = if (isSlowMo) Mode.SLO_MO_PREVIEW else Mode.TIME_LAPSE_PREVIEW
            cam = device
            lens = activeLens
            pSurf = previewSurface?.takeIf { it.isValid }
            h = handler
            slowMo = activeSlowMoOption
        }
        runCatching { rec?.reset() }
        runCatching { rec?.release() }
        runCatching { pfd?.close() }
        if (uri != null) runCatching { context.contentResolver.delete(uri, null, null) }
        if (cam != null && lens != null && pSurf != null && h != null) {
            configurePreviewSession(cam, lens, pSurf, isSlowMo, slowMo, h, {}, {})
        }
    }

    private fun applyZoom(builder: CaptureRequest.Builder, lens: DetectedLensInfo, requestedZoom: Float) {
        val zoom = requestedZoom.takeIf { it.isFinite() && it > 0f } ?: 1.0f
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val range = lens.zoomRatioRange ?: runCatching {
                cameraManager.getCameraCharacteristics(lens.cameraId)
                    .get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            }.getOrNull()
            if (range != null) {
                builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom.coerceIn(range.lower, range.upper))
                return
            }
        }
        if (zoom <= 1.001f) return
        val activeArray = runCatching {
            cameraManager.getCameraCharacteristics(lens.cameraId)
                .get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        }.getOrNull() ?: return
        val cw = (activeArray.width() / zoom).toInt().coerceAtLeast(1)
        val ch = (activeArray.height() / zoom).toInt().coerceAtLeast(1)
        val left = (activeArray.centerX() - cw / 2).coerceAtLeast(activeArray.left)
        val top = (activeArray.centerY() - ch / 2).coerceAtLeast(activeArray.top)
        builder.set(
            CaptureRequest.SCALER_CROP_REGION,
            Rect(left, top, (left + cw).coerceAtMost(activeArray.right), (top + ch).coerceAtMost(activeArray.bottom))
        )
    }

    private fun createMediaStoreVideoOutput(prefix: String): Pair<Uri, ParcelFileDescriptor>? {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "$prefix$ts")
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/ProCamera")
            }
        }
        val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv)
            ?: return null
        val pfd = runCatching { context.contentResolver.openFileDescriptor(uri, "rw") }.getOrNull()
        if (pfd == null) {
            runCatching { context.contentResolver.delete(uri, null, null) }
            return null
        }
        return uri to pfd
    }

    private fun probeSavedVideo(uri: Uri): Triple<Int?, Int?, Long?> {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
            val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
            val d = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
            Triple(w, h, d)
        } catch (_: Throwable) {
            Triple(null, null, null)
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun computeVideoOrientationHint(sensorOrient: Int, displayRotDeg: Int, isFront: Boolean): Int {
        return if (isFront) {
            (sensorOrient + displayRotDeg) % 360
        } else {
            (sensorOrient - displayRotDeg + 360) % 360
        }
    }

    private fun formatInterval(sec: Double): String =
        if (sec < 1.0) String.format(Locale.US, "%.1fs", sec)
        else "${sec.toInt()}s"

    companion object {
        /**
         * Applies a clean center-crop + orientation matrix onto a TextureView receiving raw Camera2 frames
         * (zero OpenGL / zero YUV conversion). Pass [streamSize] == null to reset transform back to identity.
         */
        fun applyPreviewTransform(
            textureView: TextureView,
            streamSize: Size?,
            sensorOrientation: Int,
            displayRotationEnum: Int,
            isFront: Boolean
        ) {
            if (streamSize == null) {
                textureView.setTransform(null)
                return
            }
            val viewW = textureView.width.toFloat()
            val viewH = textureView.height.toFloat()
            if (viewW <= 1f || viewH <= 1f) return

            val displayDeg = when (displayRotationEnum) {
                Surface.ROTATION_90 -> 90
                Surface.ROTATION_180 -> 180
                Surface.ROTATION_270 -> 270
                else -> 0
            }
            val relRot = if (isFront) {
                (sensorOrientation + displayDeg) % 360
            } else {
                (sensorOrientation - displayDeg + 360) % 360
            }
            val rotated90 = (relRot == 90 || relRot == 270)
            val contentW = (if (rotated90) streamSize.height else streamSize.width).toFloat()
            val contentH = (if (rotated90) streamSize.width else streamSize.height).toFloat()

            val matrix = Matrix()
            val viewRect = RectF(0f, 0f, viewW, viewH)
            val bufferRect = RectF(0f, 0f, streamSize.width.toFloat(), streamSize.height.toFloat())
            val centerX = viewRect.centerX()
            val centerY = viewRect.centerY()

            // First map buffer dimensions to view center, then rotate upright & center-crop to fill cleanly
            bufferRect.offset(centerX - bufferRect.centerX(), centerY - bufferRect.centerY())
            matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)

            val scale = maxOf(viewW / contentW, viewH / contentH)
            matrix.postScale(scale, scale, centerX, centerY)
            when (displayRotationEnum) {
                Surface.ROTATION_90 -> matrix.postRotate(270f, centerX, centerY)
                Surface.ROTATION_180 -> matrix.postRotate(180f, centerX, centerY)
                Surface.ROTATION_270 -> matrix.postRotate(90f, centerX, centerY)
            }
            if (rotated90 && displayRotationEnum == Surface.ROTATION_0) {
                // On portrait handheld phones where sensor is mounted 90/270 degrees, Android TextureView
                // already rotates the SurfaceTexture buffer via BufferQueue transform; keep upright scaling clean.
                val portraitMatrix = Matrix()
                val sx = (contentW / viewW) * scale
                val sy = (contentH / viewH) * scale
                portraitMatrix.setScale(sx, sy, centerX, centerY)
                textureView.setTransform(portraitMatrix)
                return
            }
            textureView.setTransform(matrix)
        }
    }
}
