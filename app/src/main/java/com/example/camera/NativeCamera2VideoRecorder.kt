package com.example.camera

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.Matrix
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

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
    val encodedFrames: Long,
    val droppedFrames: Long,
    val modeLabel: String,
    val isConstrainedHighSpeed: Boolean,
    val toastMessage: String
)

/**
 * Dedicated zero-copy **Native Camera2 Surface -> Hardware MediaCodec -> MediaMuxer** engine
 * used EXCLUSIVELY for:
 * - **Slow Motion (`SLO_MO`)**: Uses genuine `CameraConstrainedHighSpeedCaptureSession` +
 *   `setRepeatingBurst(createHighSpeedRequestList(...))` targeting `[previewSurface, codecInputSurface]`.
 *   No audio track is attached (disallowed by constrained high-speed sessions). Encoded H.264
 *   frames receive **explicitly rewritten strictly monotonic slow-motion PTS**
 *   (`ptsUs = encodedIdx * 1_000_000 / playbackFps`) so final exported MP4 files are permanently
 *   slow motion across ALL players (`120->30=4x`, `240->30=8x`, `480->30=16x`).
 * - **Time-Lapse (`TIME_LAPSE`)**: Uses `SESSION_REGULAR` with a smooth 30 FPS repeating preview
 *   targeting **`previewSurface` ONLY** and a dedicated interval scheduler firing single
 *   `session.capture(...)` frames into **`codecInputSurface`** at the exact user-selected interval
 *   (`0.5s .. 60s`). Zero continuous encoding of discarded frames, zero frame duplication,
 *   low thermal load for long recordings, AE/AWB lock after convergence, and exact monotonic
 *   accelerated PTS (`ptsUs = encodedIdx * 1_000_000 / outputFps`).
 *
 * STRICTLY ZERO YUV ImageReader, ZERO YUV-to-RGB conversion, ZERO OpenGL frame processing!
 */
class NativeCamera2VideoRecorder(private val context: Context) {

    private val tag = "[NATIVE_CAM2_VIDEO]"
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private val lock = Any()
    private val muxerLock = Any()

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var drainThread: HandlerThread? = null
    private var drainHandler: Handler? = null

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var sessionClosedLatch: CountDownLatch? = null
    private var previewSurface: Surface? = null

    private var codec: MediaCodec? = null
    private var codecInputSurface: Surface? = null
    private var muxer: MediaMuxer? = null
    private var videoTrackIndex: Int = -1
    private var muxerStarted: Boolean = false
    private var outputUri: Uri? = null
    private var outputPfd: ParcelFileDescriptor? = null
    private var drainDoneLatch: CountDownLatch? = null
    private var stopDrainRequested = AtomicBoolean(false)

    private var activeLens: DetectedLensInfo? = null
    private var activeMode: Mode = Mode.IDLE
    private var activeSlowMoOption: SlowMoOption? = null
    private var activeTimeLapseOption: TimeLapseResolutionOption? = null
    private var activeTimeLapseIntervalSec: Double = 1.0
    private var activeTimeLapseOutputFps: Int = 30
    private var activePreviewSize: Size = Size(1920, 1080)
    private var activeSensorOrientation: Int = 90
    private var activeDisplayRotationEnum: Int = Surface.ROTATION_0
    private var activeDisplayRotationDeg: Int = 0
    private var activeZoomRatio: Float = 1.0f
    private var activeEvIndex: Int = 0
    private var activeTorchOn: Boolean = false
    private var recordingStartUptimeMs: Long = 0L
    private var timeLapseAeLocked: Boolean = false

    // Zero-allocation telemetry counters for real hardware FPS verification
    private val capturedFrameCount = AtomicLong(0L)
    private val firstSensorTimestampNs = AtomicLong(0L)
    private val lastSensorTimestampNs = AtomicLong(0L)
    private val encodedFrameCount = AtomicLong(0L)
    private val lastWrittenPtsUs = AtomicLong(-1L)

    private val recordingActive = AtomicBoolean(false)
    private val stopping = AtomicBoolean(false)
    private val tlCaptureInFlight = AtomicBoolean(false)
    private var tlCaptureDispatchedAtMs = AtomicLong(0L)
    private var tlNextCaptureAtUptimeMs: Long = 0L
    private var tlSchedulerRunnable: Runnable? = null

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
     * Updates the Time-Lapse interval without tearing down the live Camera2 preview session.
     */
    fun updateTimeLapseInterval(intervalSec: Double) {
        synchronized(lock) {
            activeTimeLapseIntervalSec = intervalSec.coerceAtLeast(0.2)
        }
    }

    /**
     * Re-applies exact center-crop + rotation transform when TextureView resizes or rotates.
     */
    fun reapplyPreviewTransform(textureView: TextureView) {
        val streamSize: Size
        val sensorOrient: Int
        val displayRotEnum: Int
        val isFront: Boolean
        synchronized(lock) {
            if (device == null || activeMode == Mode.IDLE) return
            streamSize = activePreviewSize
            sensorOrient = activeSensorOrientation
            displayRotEnum = textureView.display?.rotation ?: activeDisplayRotationEnum
            activeDisplayRotationEnum = displayRotEnum
            activeDisplayRotationDeg = rotationEnumToDegrees(displayRotEnum)
            isFront = activeLens?.isFront == true
        }
        applyPreviewTransform(
            textureView = textureView,
            streamSize = streamSize,
            sensorOrientation = sensorOrient,
            displayRotationEnum = displayRotEnum,
            isFront = isFront
        )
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
        displayRotationEnum: Int = degreesToRotationEnum(displayRotationDeg),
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
            activeDisplayRotationEnum = displayRotationEnum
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
     * Begins zero-copy hardware MediaCodec + MediaMuxer Slow Motion or Time-Lapse recording.
     * Runs teardown/configuration on the dedicated camera handler thread to keep preview/UI responsive.
     */
    fun startRecording(
        onStarted: () -> Unit,
        onError: (String) -> Unit,
        displayRotationDegOverride: Int? = null
    ) {
        if (recordingActive.get() || stopping.get()) return
        val h = synchronized(lock) { handler } ?: run {
            onError("Native camera handler unavailable")
            return
        }
        h.post { startRecordingOnHandler(onStarted, onError, displayRotationDegOverride) }
    }

    private fun startRecordingOnHandler(
        onStarted: () -> Unit,
        onError: (String) -> Unit,
        displayRotationDegOverride: Int? = null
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
        val prevSession: CameraCaptureSession?
        val prevCloseLatch: CountDownLatch?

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
            displayRot = displayRotationDegOverride ?: activeDisplayRotationDeg
            zoom = activeZoomRatio
            ev = activeEvIndex
            torch = activeTorchOn
            prevSession = session; session = null
            prevCloseLatch = sessionClosedLatch
        }

        if (isSlowMo && (slowMo == null || !slowMo.isConstrainedHighSpeed)) {
            onError("Genuine hardware high-speed slow-motion is not supported on this lens")
            return
        }
        if (!isSlowMo && tlOpt == null) {
            onError("Time-lapse resolution is not supported on this lens")
            return
        }

        // Wait cleanly for preview session closure before attaching codec Surface
        runCatching { prevSession?.stopRepeating() }
        runCatching { prevSession?.close() }
        prevCloseLatch?.let { latch ->
            runCatching { latch.await(350L, TimeUnit.MILLISECONDS) }
        }

        val width = if (isSlowMo) slowMo!!.width else tlOpt!!.width
        val height = if (isSlowMo) slowMo!!.height else tlOpt!!.height
        val bitrateBps = if (isSlowMo) slowMo!!.bitrateBps else tlOpt!!.bitrateBps
        val outputFps = if (isSlowMo) slowMo!!.playbackFps else tlOutFps
        val operatingRate = if (isSlowMo) slowMo!!.captureFps else null
        val preferredCodecName = if (isSlowMo) slowMo!!.codecName else tlOpt!!.codecName
        val orientationHint = computeVideoOrientationHint(sensorOrient, displayRot, lens.isFront)
        val prefix = if (isSlowMo) "SLOMO_${slowMo!!.captureFps}FPS_" else "TL_${TimeLapseScheduleMath.formatIntervalShort(tlIntervalSec)}_"

        val created = createMediaStoreVideoOutput(prefix) ?: run {
            onError("Failed creating MediaStore output file")
            return
        }
        val uri = created.first
        val pfd = created.second

        val setup = prepareCodecAndMuxer(
            pfd = pfd,
            width = width,
            height = height,
            bitrateBps = bitrateBps,
            outputFps = outputFps,
            operatingRateFps = operatingRate,
            preferredCodecName = preferredCodecName,
            orientationHint = orientationHint
        ) ?: run {
            runCatching { pfd.close() }
            runCatching { context.contentResolver.delete(uri, null, null) }
            onError("Failed configuring hardware video encoder")
            return
        }

        // Reset counters before opening camera session so frame #0 is tracked accurately
        capturedFrameCount.set(0L)
        firstSensorTimestampNs.set(0L)
        lastSensorTimestampNs.set(0L)
        encodedFrameCount.set(0L)
        lastWrittenPtsUs.set(-1L)
        stopDrainRequested.set(false)
        tlCaptureInFlight.set(false)
        tlCaptureDispatchedAtMs.set(0L)

        val dThread = HandlerThread("ProCamNativeCodecDrain").apply { start() }
        val dHandler = Handler(dThread.looper)
        val doneLatch = CountDownLatch(1)

        synchronized(lock) {
            codec = setup.codec
            codecInputSurface = setup.inputSurface
            muxer = setup.muxer
            videoTrackIndex = -1
            muxerStarted = false
            outputUri = uri
            outputPfd = pfd
            drainThread = dThread
            drainHandler = dHandler
            drainDoneLatch = doneLatch
            activeMode = if (isSlowMo) Mode.SLO_MO_RECORDING else Mode.TIME_LAPSE_RECORDING
            timeLapseAeLocked = false
        }

        // Start encoder drain loop BEFORE capture session starts so inputSurface never backs up
        dHandler.post {
            drainCodecLoop(
                mc = setup.codec,
                mx = setup.muxer,
                outputFps = outputFps,
                isSlowMo = isSlowMo,
                doneLatch = doneLatch
            )
        }

        val encSurface = setup.inputSurface
        val useConstrainedHighSpeed = isSlowMo && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
        val usePhysicalRouting = lens.physicalId != null &&
            !lens.isStandalonePublic &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
        val newCloseLatch = CountDownLatch(1)
        synchronized(lock) { sessionClosedLatch = newCloseLatch }

        val stateCallback = object : CameraCaptureSession.StateCallback() {
            override fun onClosed(s: CameraCaptureSession) {
                newCloseLatch.countDown()
            }

            override fun onConfigured(s: CameraCaptureSession) {
                synchronized(lock) {
                    if (device !== cam) {
                        runCatching { s.close() }
                        return
                    }
                    session = s
                }
                try {
                    if (isSlowMo && useConstrainedHighSpeed && s is CameraConstrainedHighSpeedCaptureSession) {
                        val reqBuilder = buildSlowMoRequest(cam, pSurf, encSurface, lens, slowMo!!, ev, torch, zoom)
                        val burst = s.createHighSpeedRequestList(reqBuilder.build())
                        val hsCallback = object : CameraCaptureSession.CaptureCallback() {
                            override fun onCaptureCompleted(
                                cs: CameraCaptureSession,
                                request: CaptureRequest,
                                result: TotalCaptureResult
                            ) {
                                val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                                val count = capturedFrameCount.incrementAndGet()
                                if (count == 1L) {
                                    firstSensorTimestampNs.compareAndSet(0L, ts)
                                }
                                lastSensorTimestampNs.set(ts)
                            }
                        }
                        s.setRepeatingBurst(burst, hsCallback, h)
                        recordingStartUptimeMs = SystemClock.uptimeMillis()
                        recordingActive.set(true)
                        Log.i(
                            tag,
                            "Started CHS Slow-Mo: ${width}x${height} @ ${slowMo.captureFps}fps[${slowMo.fpsRange.lower}-${slowMo.fpsRange.upper}] -> ${outputFps}fps (${slowMo.slowFactor}x) codec=${setup.codecName}"
                        )
                        onStarted()
                    } else {
                        // Time-Lapse: previewSurface gets smooth 30fps repeating stream ONLY.
                        // encoderSurface receives ONLY interval-gated single session.capture(...) frames!
                        val previewReq = buildTimeLapsePreviewRequest(
                            cam, pSurf, lens, ev, torch, zoom, locked = false
                        ).build()
                        var previewFrameCount = 0
                        val previewCallback = object : CameraCaptureSession.CaptureCallback() {
                            override fun onCaptureCompleted(
                                cs: CameraCaptureSession,
                                request: CaptureRequest,
                                result: TotalCaptureResult
                            ) {
                                previewFrameCount++
                                if (!timeLapseAeLocked && previewFrameCount >= 45) {
                                    val aeState = result.get(CaptureResult.CONTROL_AE_STATE)
                                    val awbState = result.get(CaptureResult.CONTROL_AWB_STATE)
                                    val settled = (aeState == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                                        aeState == CaptureResult.CONTROL_AE_STATE_LOCKED) &&
                                        (awbState == CaptureResult.CONTROL_AWB_STATE_CONVERGED ||
                                            awbState == CaptureResult.CONTROL_AWB_STATE_LOCKED)
                                    if (settled || previewFrameCount >= 90) {
                                        synchronized(lock) { timeLapseAeLocked = true }
                                        runCatching {
                                            val lockReq = buildTimeLapsePreviewRequest(
                                                cam, pSurf, lens, activeEvIndex, activeTorchOn, activeZoomRatio, locked = true
                                            ).build()
                                            cs.setRepeatingRequest(lockReq, null, h)
                                            Log.i(tag, "Time-lapse AE/AWB locked at preview frame #$previewFrameCount")
                                        }
                                    }
                                }
                            }
                        }
                        s.setRepeatingRequest(previewReq, previewCallback, h)
                        recordingStartUptimeMs = SystemClock.uptimeMillis()
                        recordingActive.set(true)
                        startTimeLapseScheduler(
                            cam = cam,
                            cs = s,
                            pSurf = pSurf,
                            encSurface = encSurface,
                            lens = lens,
                            intervalSec = tlIntervalSec,
                            h = h
                        )
                        val speed = TimeLapseScheduleMath.computeSpeedupFactor(tlIntervalSec, outputFps)
                        Log.i(
                            tag,
                            "Started interval Time-Lapse: ${width}x${height} interval=${TimeLapseScheduleMath.formatIntervalShort(tlIntervalSec)} -> ${outputFps}fps (${speed}x) codec=${setup.codecName}"
                        )
                        onStarted()
                    }
                } catch (ex: Throwable) {
                    Log.e(tag, "Failed starting native MediaCodec session", ex)
                    cleanupFailedRecording()
                    onError("Recording failed: ${ex.localizedMessage ?: ex.javaClass.simpleName}")
                }
            }

            override fun onConfigureFailed(s: CameraCaptureSession) {
                newCloseLatch.countDown()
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
            val targets = listOf(pSurf, encSurface)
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

    private fun startTimeLapseScheduler(
        cam: CameraDevice,
        cs: CameraCaptureSession,
        pSurf: Surface,
        encSurface: Surface,
        lens: DetectedLensInfo,
        intervalSec: Double,
        h: Handler
    ) {
        stopTimeLapseScheduler(h)
        val intervalMs = TimeLapseScheduleMath.intervalSecondsToMs(intervalSec)
        tlNextCaptureAtUptimeMs = SystemClock.uptimeMillis()

        val runnable = object : Runnable {
            override fun run() {
                if (!recordingActive.get()) return
                val now = SystemClock.uptimeMillis()
                // Guard against overlapping capture requests (prevents queue pile-up & memory growth)
                val dispatchedAt = tlCaptureDispatchedAtMs.get()
                val staleInFlight = tlCaptureInFlight.get() && dispatchedAt > 0L && (now - dispatchedAt) > maxOf(intervalMs, 5_000L)
                if (staleInFlight) {
                    Log.w(tag, "Resetting stale Time-Lapse in-flight flag after ${now - dispatchedAt}ms")
                    tlCaptureInFlight.set(false)
                }

                if (tlCaptureInFlight.compareAndSet(false, true)) {
                    tlCaptureDispatchedAtMs.set(now)
                    try {
                        val locked: Boolean
                        val ev: Int
                        val torch: Boolean
                        val zoom: Float
                        synchronized(lock) {
                            locked = timeLapseAeLocked
                            ev = activeEvIndex
                            torch = activeTorchOn
                            zoom = activeZoomRatio
                        }
                        val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                            addTarget(pSurf)
                            addTarget(encSurface)
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                            set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO)
                            set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                            set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, ev)
                            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(30, 30))
                            if (locked) {
                                set(CaptureRequest.CONTROL_AE_LOCK, true)
                                set(CaptureRequest.CONTROL_AWB_LOCK, true)
                            }
                            set(
                                CaptureRequest.FLASH_MODE,
                                if (torch) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
                            )
                            applyZoom(this, lens, zoom)
                        }.build()

                        cs.capture(
                            req,
                            object : CameraCaptureSession.CaptureCallback() {
                                override fun onCaptureCompleted(
                                    session: CameraCaptureSession,
                                    request: CaptureRequest,
                                    result: TotalCaptureResult
                                ) {
                                    tlCaptureInFlight.set(false)
                                    val ts = result.get(CaptureResult.SENSOR_TIMESTAMP)
                                    val c = capturedFrameCount.incrementAndGet()
                                    if (ts != null) {
                                        if (c == 1L) firstSensorTimestampNs.compareAndSet(0L, ts)
                                        lastSensorTimestampNs.set(ts)
                                    }
                                }

                                override fun onCaptureFailed(
                                    session: CameraCaptureSession,
                                    request: CaptureRequest,
                                    failure: CaptureFailure
                                ) {
                                    tlCaptureInFlight.set(false)
                                    Log.w(tag, "Time-Lapse frame capture failed reason=${failure.reason}")
                                }

                                override fun onCaptureSequenceAborted(session: CameraCaptureSession, sequenceId: Int) {
                                    tlCaptureInFlight.set(false)
                                }
                            },
                            h
                        )
                    } catch (ex: Throwable) {
                        tlCaptureInFlight.set(false)
                        Log.w(tag, "Time-Lapse single capture threw: ${ex.message}")
                    }
                }

                // Drift-free interval scheduling relative to previous deadline
                val nextTarget = tlNextCaptureAtUptimeMs + intervalMs
                val after = SystemClock.uptimeMillis()
                tlNextCaptureAtUptimeMs = if (nextTarget < after) after + intervalMs else nextTarget
                if (recordingActive.get()) {
                    h.postAtTime(this, tlNextCaptureAtUptimeMs)
                }
            }
        }
        synchronized(lock) { tlSchedulerRunnable = runnable }
        // Fire frame #0 immediately after session start so short clips always have real frames
        h.post(runnable)
    }

    private fun stopTimeLapseScheduler(h: Handler?) {
        val r = synchronized(lock) { tlSchedulerRunnable.also { tlSchedulerRunnable = null } }
        if (r != null) {
            h?.removeCallbacks(r)
        }
        tlCaptureInFlight.set(false)
    }

    /**
     * Stops hardware recording cleanly, flushes EOS through MediaCodec, verifies saved MP4,
     * logs honest measured FPS / dropped frames, and restores the live preview session.
     */
    suspend fun stopRecording(): Result<NativeVideoResult> = withContext(Dispatchers.IO) {
        if (!recordingActive.get()) {
            return@withContext Result.failure(IllegalStateException("Not recording"))
        }
        if (!stopping.compareAndSet(false, true)) {
            return@withContext Result.failure(IllegalStateException("Already stopping"))
        }

        val oldSession: CameraCaptureSession?
        val oldCloseLatch: CountDownLatch?
        val mc: MediaCodec?
        val inSurf: Surface?
        val mx: MediaMuxer?
        val dThread: HandlerThread?
        val dLatch: CountDownLatch?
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
            oldCloseLatch = sessionClosedLatch; sessionClosedLatch = null
            mc = codec; codec = null
            inSurf = codecInputSurface; codecInputSurface = null
            mx = muxer; muxer = null
            dThread = drainThread; drainThread = null
            drainHandler = null
            dLatch = drainDoneLatch; drainDoneLatch = null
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
        stopTimeLapseScheduler(h)

        try {
            // Ensure minimum real capture time for Slow-Mo so at least a brief burst reaches encoder
            if (wasSlowMo && elapsedMs < 250L) {
                runCatching { Thread.sleep(250L - elapsedMs) }
            }

            runCatching { oldSession?.stopRepeating() }
            runCatching { oldSession?.abortCaptures() }
            runCatching { oldSession?.close() }
            oldCloseLatch?.let { latch ->
                runCatching { latch.await(350L, TimeUnit.MILLISECONDS) }
            }

            // Flush EOS cleanly to MediaCodec and wait for drain thread to finish writing muxer samples
            stopDrainRequested.set(true)
            runCatching { mc?.signalEndOfInputStream() }
            dLatch?.let { latch ->
                runCatching { latch.await(2500L, TimeUnit.MILLISECONDS) }
            }

            val finalEncodedFrames = encodedFrameCount.get()
            var muxerStopOk = false
            synchronized(muxerLock) {
                if (muxerStarted && finalEncodedFrames > 0L) {
                    runCatching {
                        mx?.stop()
                        muxerStopOk = true
                    }.onFailure {
                        Log.w(tag, "MediaMuxer.stop failed: ${it.message}")
                    }
                }
                muxerStarted = false
                videoTrackIndex = -1
                runCatching { mx?.release() }
            }

            runCatching { mc?.stop() }
            runCatching { mc?.release() }
            runCatching { inSurf?.release() }
            runCatching { dThread?.quitSafely() }
            runCatching { pfd?.close() }

            if (!muxerStopOk || uri == null || finalEncodedFrames <= 0L) {
                if (uri != null) runCatching { context.contentResolver.delete(uri, null, null) }
                return@withContext Result.failure(
                    IllegalStateException(
                        if (!wasSlowMo && finalEncodedFrames == 0L) {
                            "Stopped before any time-lapse frame was captured"
                        } else {
                            "Recording stopped before enough frames were captured"
                        }
                    )
                )
            }

            // Probe actual finalized MP4 metadata
            val meta = probeSavedVideo(uri)
            val w = meta.width ?: if (wasSlowMo) slowMo?.width ?: 0 else tlOpt?.width ?: 0
            val hPx = meta.height ?: if (wasSlowMo) slowMo?.height ?: 0 else tlOpt?.height ?: 0
            val durationMs = meta.durationMs ?: if (wasSlowMo) {
                SlowMoTimestampMath.computeExpectedOutputDurationMs(finalEncodedFrames, slowMo?.playbackFps ?: 30)
            } else {
                TimeLapseScheduleMath.computeExpectedOutputDurationMs(finalEncodedFrames, tlOutFps)
            }

            val capFrames = capturedFrameCount.get()
            val firstTs = firstSensorTimestampNs.get()
            val lastTs = lastSensorTimestampNs.get()
            val pbFps = if (wasSlowMo) (slowMo?.playbackFps ?: 30) else tlOutFps

            val measuredCapFps = if (wasSlowMo) {
                SlowMoTimestampMath.computeMeasuredCaptureFps(capFrames, firstTs, lastTs)
            } else {
                HighSpeedMatrixMath.computeTimeLapseCaptureFps(tlIntervalSec)
            }
            val droppedFrames = if (wasSlowMo && slowMo != null) {
                SlowMoTimestampMath.estimateDroppedFrames(capFrames, firstTs, lastTs, slowMo.captureFps)
            } else {
                0L
            }

            val modeLabel = if (wasSlowMo && slowMo != null) {
                val factor = slowMo.slowFactor.let { String.format(Locale.US, "%.0f×", it) }
                "Slow-Mo ${slowMo.captureFps}→${pbFps}fps ($factor)"
            } else {
                val speed = TimeLapseScheduleMath.computeSpeedupFactor(tlIntervalSec, pbFps)
                val speedStr = if (speed >= 10.0) "${speed.toInt()}×" else String.format(Locale.US, "%.1f×", speed)
                "Time-Lapse ${TimeLapseScheduleMath.formatIntervalShort(tlIntervalSec)} ($speedStr)"
            }
            val toast = if (w > 0 && hPx > 0) {
                "$modeLabel saved · ${w}×${hPx}"
            } else {
                "$modeLabel saved"
            }

            Log.i(
                tag,
                "VERIFIED SAVED: $toast uri=$uri mp4Dur=${durationMs}ms wallDur=${elapsedMs}ms " +
                    "frames=$finalEncodedFrames capFrames=$capFrames dropped=$droppedFrames " +
                    "measuredCapFps=${String.format(Locale.US, "%.1f", measuredCapFps)} " +
                    "chs=${wasSlowMo && slowMo?.isConstrainedHighSpeed == true}"
            )
            Result.success(
                NativeVideoResult(
                    uri = uri,
                    width = w,
                    height = hPx,
                    captureFps = if (measuredCapFps > 1.0) measuredCapFps else (slowMo?.captureFps?.toDouble() ?: HighSpeedMatrixMath.computeTimeLapseCaptureFps(tlIntervalSec)),
                    playbackFps = pbFps,
                    durationMs = durationMs,
                    encodedFrames = finalEncodedFrames,
                    droppedFrames = droppedFrames,
                    modeLabel = modeLabel,
                    isConstrainedHighSpeed = wasSlowMo && (slowMo?.isConstrainedHighSpeed == true),
                    toastMessage = toast
                )
            )
        } finally {
            stopping.set(false)
            if (cam != null && lens != null && pSurf != null && h != null) {
                h.post {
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
        val encSurf: Surface?
        val locked: Boolean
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
            encSurf = if (isSlowMo && isRec) codecInputSurface?.takeIf { it.isValid } else null
            locked = isRec && !isSlowMo && timeLapseAeLocked
        }

        h.post {
            runCatching {
                val req = if (isSlowMo && slowMo != null && encSurf != null) {
                    buildSlowMoRequest(cam, pSurf, encSurf, lens, slowMo, evIndex, torchOn, zoomRatio)
                } else if (!isSlowMo && isRec) {
                    buildTimeLapsePreviewRequest(cam, pSurf, lens, evIndex, torchOn, zoomRatio, locked = locked)
                } else {
                    val tmpl = if (isSlowMo && slowMo?.isConstrainedHighSpeed == true) {
                        CameraDevice.TEMPLATE_RECORD
                    } else {
                        CameraDevice.TEMPLATE_PREVIEW
                    }
                    cam.createCaptureRequest(tmpl).apply {
                        addTarget(pSurf)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                        set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO)
                        set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                        set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evIndex)
                        set(
                            CaptureRequest.FLASH_MODE,
                            if (torchOn) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
                        )
                        if (isSlowMo && slowMo != null) {
                            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, slowMo.fpsRange)
                            set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                        }
                        applyZoom(this, lens, zoomRatio)
                    }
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
    }

    fun release() {
        recordingActive.set(false)
        stopping.set(false)
        stopDrainRequested.set(true)

        val oldSession: CameraCaptureSession?
        val oldDevice: CameraDevice?
        val oldCodec: MediaCodec?
        val oldSurf: Surface?
        val oldMuxer: MediaMuxer?
        val oldPfd: ParcelFileDescriptor?
        val oldUri: Uri?
        val oldThread: HandlerThread?
        val oldDrainThread: HandlerThread?
        val oldHandler: Handler?
        val oldSched: Runnable?

        synchronized(lock) {
            oldSession = session; session = null
            sessionClosedLatch = null
            oldDevice = device; device = null
            oldCodec = codec; codec = null
            oldSurf = codecInputSurface; codecInputSurface = null
            oldMuxer = muxer; muxer = null
            oldPfd = outputPfd; outputPfd = null
            oldUri = outputUri; outputUri = null
            oldHandler = handler; handler = null
            oldThread = thread; thread = null
            oldDrainThread = drainThread; drainThread = null
            drainHandler = null
            drainDoneLatch = null
            oldSched = tlSchedulerRunnable; tlSchedulerRunnable = null
            previewSurface = null
            activeLens = null
            activeMode = Mode.IDLE
            activeSlowMoOption = null
            activeTimeLapseOption = null
            timeLapseAeLocked = false
        }

        if (oldSched != null) oldHandler?.removeCallbacks(oldSched)
        tlCaptureInFlight.set(false)
        runCatching { oldSession?.stopRepeating() }
        runCatching { oldSession?.close() }
        runCatching { oldDevice?.close() }
        runCatching { oldCodec?.stop() }
        runCatching { oldCodec?.release() }
        runCatching { oldSurf?.release() }
        synchronized(muxerLock) {
            if (muxerStarted) {
                runCatching { oldMuxer?.stop() }
            }
            muxerStarted = false
            videoTrackIndex = -1
            runCatching { oldMuxer?.release() }
        }
        runCatching { oldPfd?.close() }
        if (oldUri != null) runCatching { context.contentResolver.delete(oldUri, null, null) }
        runCatching { oldDrainThread?.quitSafely() }
        runCatching { oldThread?.quitSafely() }
    }

    private fun buildSlowMoRequest(
        cam: CameraDevice,
        pSurf: Surface,
        encSurf: Surface,
        lens: DetectedLensInfo,
        slowMo: SlowMoOption,
        ev: Int,
        torch: Boolean,
        zoom: Float
    ): CaptureRequest.Builder =
        cam.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
            addTarget(pSurf)
            addTarget(encSurf)
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO)
            set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
            set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, ev)
            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, slowMo.fpsRange)
            // Disable HAL EIS inside constrained high-speed sessions to prevent drop/rejection
            set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
            set(
                CaptureRequest.FLASH_MODE,
                if (torch) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
            )
            applyZoom(this, lens, zoom)
        }

    private fun buildTimeLapsePreviewRequest(
        cam: CameraDevice,
        pSurf: Surface,
        lens: DetectedLensInfo,
        ev: Int,
        torch: Boolean,
        zoom: Float,
        locked: Boolean
    ): CaptureRequest.Builder =
        cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(pSurf)
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO)
            set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
            set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, ev)
            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(30, 30))
            if (locked) {
                set(CaptureRequest.CONTROL_AE_LOCK, true)
                set(CaptureRequest.CONTROL_AWB_LOCK, true)
            }
            set(
                CaptureRequest.FLASH_MODE,
                if (torch) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
            )
            applyZoom(this, lens, zoom)
        }

    private data class CodecMuxerSetup(
        val codec: MediaCodec,
        val inputSurface: Surface,
        val muxer: MediaMuxer,
        val codecName: String
    )

    private fun prepareCodecAndMuxer(
        pfd: ParcelFileDescriptor,
        width: Int,
        height: Int,
        bitrateBps: Int,
        outputFps: Int,
        operatingRateFps: Int?,
        preferredCodecName: String?,
        orientationHint: Int
    ): CodecMuxerSetup? {
        var createdCodec: MediaCodec? = null
        var inputSurf: Surface? = null
        var createdMuxer: MediaMuxer? = null

        return try {
            val mc = if (!preferredCodecName.isNullOrBlank()) {
                runCatching { MediaCodec.createByCodecName(preferredCodecName) }.getOrNull()
                    ?: MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            } else {
                MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            }
            createdCodec = mc

            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
                setInteger(MediaFormat.KEY_FRAME_RATE, outputFps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && operatingRateFps != null) {
                    setInteger(MediaFormat.KEY_OPERATING_RATE, operatingRateFps)
                }
            }

            try {
                mc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (ex: Throwable) {
                // Retry without KEY_OPERATING_RATE on strict OEM AVC codecs
                Log.w(tag, "Codec rejected KEY_OPERATING_RATE=$operatingRateFps, retrying baseline format: ${ex.message}")
                val fallbackFmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
                    setInteger(MediaFormat.KEY_FRAME_RATE, outputFps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                    setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                    setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                    }
                }
                mc.configure(fallbackFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }

            val surf = mc.createInputSurface()
            inputSurf = surf
            mc.start()

            val mx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            } else {
                throw IllegalStateException("MediaMuxer FileDescriptor requires API 26+")
            }
            mx.setOrientationHint(orientationHint)
            createdMuxer = mx

            CodecMuxerSetup(
                codec = mc,
                inputSurface = surf,
                muxer = mx,
                codecName = runCatching { mc.name }.getOrDefault("video/avc")
            )
        } catch (ex: Throwable) {
            Log.e(tag, "prepareCodecAndMuxer failed (${width}x${height} out=${outputFps}fps op=${operatingRateFps})", ex)
            runCatching { createdCodec?.stop() }
            runCatching { createdCodec?.release() }
            runCatching { inputSurf?.release() }
            runCatching { createdMuxer?.release() }
            null
        }
    }

    private fun drainCodecLoop(
        mc: MediaCodec,
        mx: MediaMuxer,
        outputFps: Int,
        isSlowMo: Boolean,
        doneLatch: CountDownLatch
    ) {
        val info = MediaCodec.BufferInfo()
        try {
            while (true) {
                val idx = try {
                    mc.dequeueOutputBuffer(info, 10_000L)
                } catch (ex: IllegalStateException) {
                    Log.w(tag, "Codec dequeue stopped: ${ex.message}")
                    break
                }

                when {
                    idx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (stopDrainRequested.get()) {
                            // Allow brief extra retries after signalEndOfInputStream()
                            continue
                        }
                    }
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        synchronized(muxerLock) {
                            if (!muxerStarted) {
                                val fmt = mc.outputFormat
                                videoTrackIndex = mx.addTrack(fmt)
                                mx.start()
                                muxerStarted = true
                                Log.i(
                                    tag,
                                    "[COLOR_SCIENCE] NativeCamera2 MediaMuxer started: track=$videoTrackIndex " +
                                        "outFps=$outputFps slowMo=$isSlowMo fmt=$fmt"
                                )
                            }
                        }
                    }
                    idx >= 0 -> {
                        val outBuf = runCatching { mc.getOutputBuffer(idx) }.getOrNull()
                        val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        val isEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0

                        if (!isConfig && info.size > 0 && outBuf != null) {
                            synchronized(muxerLock) {
                                if (muxerStarted && videoTrackIndex >= 0) {
                                    val frameIdx = encodedFrameCount.get()
                                    val rawPtsUs = if (isSlowMo) {
                                        SlowMoTimestampMath.computePlaybackPtsUs(frameIdx, outputFps)
                                    } else {
                                        TimeLapseScheduleMath.computePlaybackPtsUs(frameIdx, outputFps)
                                    }
                                    val prevPts = lastWrittenPtsUs.get()
                                    val safePts = if (rawPtsUs <= prevPts) prevPts + 1L else rawPtsUs
                                    info.presentationTimeUs = safePts
                                    outBuf.position(info.offset)
                                    outBuf.limit(info.offset + info.size)
                                    runCatching {
                                        mx.writeSampleData(videoTrackIndex, outBuf, info)
                                        lastWrittenPtsUs.set(safePts)
                                        encodedFrameCount.incrementAndGet()
                                    }.onFailure {
                                        Log.w(tag, "writeSampleData failed: ${it.message}")
                                    }
                                }
                            }
                        }
                        runCatching { mc.releaseOutputBuffer(idx, false) }
                        if (isEos) break
                    }
                }
            }
        } finally {
            doneLatch.countDown()
        }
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
        val closeLatch = CountDownLatch(1)
        synchronized(lock) { sessionClosedLatch = closeLatch }

        val cb = object : CameraCaptureSession.StateCallback() {
            override fun onClosed(s: CameraCaptureSession) {
                closeLatch.countDown()
            }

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
                            set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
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
                    if (useChsPreview) {
                        runCatching { s.close() }
                        configureRegularPreviewFallback(cam, lens, surface, h, onConfigured, onError)
                    } else {
                        onError("Native video preview failed: ${ex.localizedMessage ?: ex.javaClass.simpleName}")
                    }
                }
            }

            override fun onConfigureFailed(s: CameraCaptureSession) {
                closeLatch.countDown()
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
            closeLatch.countDown()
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
        val closeLatch = CountDownLatch(1)
        synchronized(lock) { sessionClosedLatch = closeLatch }
        val cb = object : CameraCaptureSession.StateCallback() {
            override fun onClosed(s: CameraCaptureSession) {
                closeLatch.countDown()
            }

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
                closeLatch.countDown()
                onError("Unable to configure camera preview")
            }
        }
        runCatching {
            @Suppress("DEPRECATION")
            cam.createCaptureSession(listOf(surface), cb, h)
        }.onFailure {
            closeLatch.countDown()
            onError("Unable to open preview fallback: ${it.localizedMessage ?: it.javaClass.simpleName}")
        }
    }

    private fun cleanupFailedRecording() {
        recordingActive.set(false)
        stopDrainRequested.set(true)
        val mc: MediaCodec?
        val surf: Surface?
        val mx: MediaMuxer?
        val pfd: ParcelFileDescriptor?
        val uri: Uri?
        val dThread: HandlerThread?
        val cam: CameraDevice?
        val lens: DetectedLensInfo?
        val pSurf: Surface?
        val h: Handler?
        val isSlowMo: Boolean
        val slowMo: SlowMoOption?
        synchronized(lock) {
            mc = codec; codec = null
            surf = codecInputSurface; codecInputSurface = null
            mx = muxer; muxer = null
            pfd = outputPfd; outputPfd = null
            uri = outputUri; outputUri = null
            dThread = drainThread; drainThread = null
            drainHandler = null
            drainDoneLatch = null
            isSlowMo = activeMode == Mode.SLO_MO_RECORDING
            activeMode = if (isSlowMo) Mode.SLO_MO_PREVIEW else Mode.TIME_LAPSE_PREVIEW
            cam = device
            lens = activeLens
            pSurf = previewSurface?.takeIf { it.isValid }
            h = handler
            slowMo = activeSlowMoOption
        }
        stopTimeLapseScheduler(h)
        runCatching { mc?.stop() }
        runCatching { mc?.release() }
        runCatching { surf?.release() }
        synchronized(muxerLock) {
            if (muxerStarted) {
                runCatching { mx?.stop() }
            }
            muxerStarted = false
            videoTrackIndex = -1
            runCatching { mx?.release() }
        }
        runCatching { dThread?.quitSafely() }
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

    private data class ProbedVideoMeta(
        val width: Int?,
        val height: Int?,
        val durationMs: Long?
    )

    private fun probeSavedVideo(uri: Uri): ProbedVideoMeta {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
            val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
            val d = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
            ProbedVideoMeta(w, h, d)
        } catch (_: Throwable) {
            ProbedVideoMeta(null, null, null)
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

    companion object {
        private fun rotationEnumToDegrees(rot: Int): Int = when (rot) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }

        private fun degreesToRotationEnum(deg: Int): Int = when (((deg % 360) + 360) % 360) {
            90 -> Surface.ROTATION_90
            180 -> Surface.ROTATION_180
            270 -> Surface.ROTATION_270
            else -> Surface.ROTATION_0
        }

        /**
         * Applies a mathematically exact center-crop + orientation matrix onto a TextureView
         * receiving raw Camera2 frames (zero OpenGL / zero YUV conversion).
         * Pass [streamSize] == null to reset transform back to identity.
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

            val params = NativePreviewTransformMath.computeTransform(
                viewWidth = viewW,
                viewHeight = viewH,
                streamWidth = streamSize.width,
                streamHeight = streamSize.height,
                sensorOrientation = sensorOrientation,
                displayRotationEnum = displayRotationEnum
            ) ?: return

            val matrix = Matrix()
            matrix.setScale(params.preScaleX, params.preScaleY, params.pivotX, params.pivotY)
            matrix.postScale(params.postScale, params.postScale, params.pivotX, params.pivotY)
            if (params.rotateDegrees != 0f) {
                matrix.postRotate(params.rotateDegrees, params.pivotX, params.pivotY)
            }
            textureView.setTransform(matrix)
        }
    }
}
