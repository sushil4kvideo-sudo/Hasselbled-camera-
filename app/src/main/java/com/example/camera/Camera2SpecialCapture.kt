package com.example.camera

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import com.example.data.FlashMode
import kotlinx.coroutines.suspendCancellableCoroutine
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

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
class Camera2SpecialCapture(private val context: Context) {

    private val hiResTag = "[HI_RES]"
    private val lensTag = "[LENS]"
    private val yuvTag = "[YUV_PIPELINE]"
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    // Active native Camera2 YUV session (used when recording directly from a hidden physical lens)
    private var yuvThread: HandlerThread? = null
    private var yuvDevice: CameraDevice? = null
    private var yuvSession: CameraCaptureSession? = null
    private var yuvReader: ImageReader? = null

    @SuppressLint("MissingPermission")
    suspend fun captureHiResPhoto(
        lens: DetectedLensInfo,
        flashMode: FlashMode,
        evIndex: Int,
        zoomRatio: Float,
        displayRotationDegrees: Int
    ): Result<HiResCaptureResult> {
        val useMaxResPixelMode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            lens.supportsUltraHighResSensor &&
            lens.maxResJpegSize != null

        val targetSize: Size = when {
            useMaxResPixelMode -> lens.maxResJpegSize!!
            lens.maxJpegSize != null -> lens.maxJpegSize
            else -> return Result.failure(IllegalStateException("No JPEG output size reported for camera ${lens.cameraId}"))
        }

        val pixelModeLabel = if (useMaxResPixelMode) "MAXIMUM_RESOLUTION" else "DEFAULT_MAX_JPEG"
        val usePhysicalRouting = lens.physicalId != null && !lens.isStandalonePublic &&
            lens.switchMethod == LensSwitchMethod.PHYSICAL_OUTPUT_CONFIG &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P

        // If standalone public ID exists, open that exact sensor directly
        val openCameraId = if (lens.physicalId != null && lens.isStandalonePublic) {
            lens.physicalId
        } else {
            lens.cameraId
        }

        Log.i(
            hiResTag,
            "Starting HI_RES capture: openCameraId=$openCameraId physicalId=${lens.physicalId} " +
                "pixelMode=$pixelModeLabel target=${targetSize.width}x${targetSize.height} " +
                "ultraHighResCap=${lens.supportsUltraHighResSensor} physicalRouting=$usePhysicalRouting"
        )

        val thread = HandlerThread("ProCamHiResCapture")
        thread.start()
        val handler = Handler(thread.looper)
        val executor = Executor { cmd -> handler.post(cmd) }

        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        var reader: ImageReader? = null

        return try {
            val chars = cameraManager.getCameraCharacteristics(
                if (usePhysicalRouting) lens.physicalId!! else openCameraId
            )
            val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val jpegOrientation = computeJpegOrientation(sensorOrientation, displayRotationDegrees, lens.isFront)

            device = openCameraSuspend(openCameraId, handler)
                ?: return Result.failure(IllegalStateException("Failed to open camera $openCameraId for HI_RES capture"))

            val imageReader = ImageReader.newInstance(
                targetSize.width,
                targetSize.height,
                ImageFormat.JPEG,
                2
            )
            reader = imageReader

            // Capture JPEG + verified CaptureResult metadata
            var capturedPhysicalId: String? = null
            val done = AtomicBoolean(false)

            val jpegResult = suspendCancellableCoroutine<Pair<ByteArray?, String?>> { cont ->
                imageReader.setOnImageAvailableListener({ rdr ->
                    val img = rdr.acquireLatestImage()
                    try {
                        if (img != null && done.compareAndSet(false, true)) {
                            val buf = img.planes[0].buffer
                            val bytes = ByteArray(buf.remaining())
                            buf.get(bytes)
                            if (cont.isActive) cont.resume(bytes to null)
                        }
                    } catch (t: Throwable) {
                        if (cont.isActive) cont.resume(null to (t.localizedMessage ?: "Failed reading JPEG buffer"))
                    } finally {
                        img?.close()
                    }
                }, handler)

                val createCallback = object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(cfgSession: CameraCaptureSession) {
                        session = cfgSession
                        try {
                            val req = device!!.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                                addTarget(imageReader.surface)
                                set(CaptureRequest.CONTROL_CAPTURE_INTENT, CaptureRequest.CONTROL_CAPTURE_INTENT_STILL_CAPTURE)
                                set(CaptureRequest.JPEG_QUALITY, 100.toByte())
                                set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                                set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                                set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)
                                set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_HIGH_QUALITY)
                                set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evIndex)
                                set(
                                    CaptureRequest.CONTROL_AE_MODE,
                                    when (flashMode) {
                                        FlashMode.ON -> CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH
                                        FlashMode.AUTO -> CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH
                                        else -> CaptureRequest.CONTROL_AE_MODE_ON
                                    }
                                )
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && useMaxResPixelMode) {
                                    set(
                                        CaptureRequest.SENSOR_PIXEL_MODE,
                                        CaptureRequest.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION
                                    )
                                }
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !usePhysicalRouting && lens.zoomRatioRange != null) {
                                    val clamped = zoomRatio.coerceIn(lens.zoomRatioRange.lower, lens.zoomRatioRange.upper)
                                    set(CaptureRequest.CONTROL_ZOOM_RATIO, clamped)
                                }
                            }
                            cfgSession.capture(
                                req.build(),
                                object : CameraCaptureSession.CaptureCallback() {
                                    override fun onCaptureCompleted(
                                        s: CameraCaptureSession,
                                        request: CaptureRequest,
                                        result: TotalCaptureResult
                                    ) {
                                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                            capturedPhysicalId = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
                                        }
                                        Log.i(
                                            hiResTag,
                                            "Capture completed: openId=$openCameraId activePhysicalId=${capturedPhysicalId ?: "none"} " +
                                                "pixelMode=$pixelModeLabel jpegOrient=$jpegOrientation"
                                        )
                                    }

                                    override fun onCaptureFailed(
                                        s: CameraCaptureSession,
                                        request: CaptureRequest,
                                        failure: android.hardware.camera2.CaptureFailure
                                    ) {
                                        if (done.compareAndSet(false, true) && cont.isActive) {
                                            cont.resume(null to "HI_RES capture failed (reason=${failure.reason})")
                                        }
                                    }
                                },
                                handler
                            )
                        } catch (t: Throwable) {
                            Log.e(hiResTag, "Failed building/submitting HI_RES request", t)
                            if (done.compareAndSet(false, true) && cont.isActive) {
                                cont.resume(null to (t.localizedMessage ?: "HI_RES request failed"))
                            }
                        }
                    }

                    override fun onConfigureFailed(cfgSession: CameraCaptureSession) {
                        Log.e(hiResTag, "HI_RES session configure failed for ${targetSize.width}x${targetSize.height} mode=$pixelModeLabel")
                        if (done.compareAndSet(false, true) && cont.isActive) {
                            cont.resume(null to "Camera2 rejected HI_RES ${targetSize.width}x${targetSize.height} ($pixelModeLabel)")
                        }
                    }
                }

                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        val outCfg = OutputConfiguration(imageReader.surface)
                        if (usePhysicalRouting && lens.physicalId != null) {
                            outCfg.setPhysicalCameraId(lens.physicalId)
                            Log.i(lensTag, "HI_RES OutputConfiguration.setPhysicalCameraId('${lens.physicalId}')")
                        }
                        val sessCfg = SessionConfiguration(
                            SessionConfiguration.SESSION_REGULAR,
                            listOf(outCfg),
                            executor,
                            createCallback
                        )
                        device!!.createCaptureSession(sessCfg)
                    } else {
                        @Suppress("DEPRECATION")
                        device!!.createCaptureSession(listOf(imageReader.surface), createCallback, handler)
                    }
                } catch (t: Throwable) {
                    Log.e(hiResTag, "createCaptureSession failed for HI_RES", t)
                    if (done.compareAndSet(false, true) && cont.isActive) {
                        cont.resume(null to (t.localizedMessage ?: "Failed creating HI_RES session"))
                    }
                }
            }

            val bytes = jpegResult.first
                ?: return Result.failure(IllegalStateException(jpegResult.second ?: "HI_RES JPEG empty"))

            // Save raw full-resolution JPEG bytes directly (NO Bitmap decode/re-encode downscaling!)
            val uri = saveRawJpegBytes(bytes, prefix = "HIRES_")
                ?: return Result.failure(IllegalStateException("Failed writing HI_RES JPEG to MediaStore"))

            // Verify actual saved JPEG dimensions on disk via bounds-only decode
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, bounds)
            }
            val savedW = bounds.outWidth.takeIf { it > 0 } ?: 0
            val savedH = bounds.outHeight.takeIf { it > 0 } ?: 0
            val mp = (savedW.toLong() * savedH.toLong()) / 1_000_000.0
            val mpStr = String.format(Locale.US, "%.1f", mp)

            val toastMsg = if (savedW > 0 && savedH > 0) {
                "Hi-Res saved: ${savedW}×${savedH} (${mpStr} MP)"
            } else {
                "Hi-Res saved (${bytes.size / 1024} KB)"
            }

            Log.i(
                hiResTag,
                "VERIFIED SAVED: cameraId=$openCameraId activePhysicalId=${capturedPhysicalId ?: lens.physicalId ?: "none"} " +
                    "pixelMode=$pixelModeLabel requested=${targetSize.width}x${targetSize.height} " +
                    "saved=${savedW}x${savedH} mp=$mpStr bytes=${bytes.size} uri=$uri"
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
                    pixelModeLabel = pixelModeLabel,
                    cameraId = openCameraId,
                    activePhysicalId = capturedPhysicalId ?: lens.physicalId,
                    toastMessage = toastMsg
                )
            )
        } catch (t: Throwable) {
            Log.e(hiResTag, "HI_RES capture exception", t)
            Result.failure(t)
        } finally {
            runCatching { session?.close() }
            runCatching { device?.close() }
            runCatching { reader?.close() }
            thread.quitSafely()
        }
    }

    /**
     * Captures [frameCount] separate un-recompressed YUV_420_888 sensor frames targeting ~12MP
     * (4000x3000 / 4032x3024 or the largest available full-FOV 4:3 YUV output size) for genuine
     * multi-frame ~50MP super-resolution fusion. Records exposure time & ISO metadata per frame.
     */
    @SuppressLint("MissingPermission")
    suspend fun captureBurstYuvFrames(
        lens: DetectedLensInfo,
        frameCount: Int = 4,
        flashMode: FlashMode,
        evIndex: Int,
        zoomRatio: Float,
        displayRotationDegrees: Int,
        onFrameCaptured: (Int, Int) -> Unit
    ): Result<List<YuvFrameBuffer>> {
        val targetSize = lens.supportedYuvSizes
            .filter { it.width.toLong() * it.height.toLong() in 8_000_000L..16_000_000L }
            .maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: lens.supportedYuvSizes.maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: return Result.failure(IllegalStateException("No YUV_420_888 output size available for Super-Resolution burst"))

        val usePhysicalRouting = lens.physicalId != null && !lens.isStandalonePublic &&
            lens.switchMethod == LensSwitchMethod.PHYSICAL_OUTPUT_CONFIG &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
        val openCameraId = if (lens.physicalId != null && lens.isStandalonePublic) {
            lens.physicalId
        } else {
            lens.cameraId
        }

        Log.i(
            "[SR_50MP]",
            "Starting ${frameCount}-frame YUV burst: openId=$openCameraId phys=${lens.physicalId} " +
                "size=${targetSize.width}x${targetSize.height}"
        )

        val thread = HandlerThread("ProCamSrBurstCapture")
        thread.start()
        val handler = Handler(thread.looper)
        val executor = Executor { cmd -> handler.post(cmd) }

        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        var reader: ImageReader? = null

        return try {
            val chars = cameraManager.getCameraCharacteristics(
                if (usePhysicalRouting) lens.physicalId!! else openCameraId
            )
            val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val rotDeg = computeJpegOrientation(sensorOrientation, displayRotationDegrees, lens.isFront)

            device = openCameraSuspend(openCameraId, handler)
                ?: return Result.failure(IllegalStateException("Failed to open camera $openCameraId for SR burst"))

            val imageReader = ImageReader.newInstance(
                targetSize.width,
                targetSize.height,
                ImageFormat.YUV_420_888,
                (frameCount + 2).coerceAtLeast(4)
            )
            reader = imageReader

            val captured = mutableListOf<YuvFrameBuffer>()
            val exposureMap = mutableMapOf<Long, Pair<Long, Int>>()
            val lock = Any()

            val burstResult = suspendCancellableCoroutine<String?> { cont ->
                imageReader.setOnImageAvailableListener({ rdr ->
                    val img = runCatching { rdr.acquireNextImage() }.getOrNull() ?: return@setOnImageAvailableListener
                    try {
                        val meta = synchronized(lock) { exposureMap[img.timestamp] }
                        val frame = YuvFrameBuffer.fromCamera2Image(
                            image = img,
                            rotationDegrees = rotDeg,
                            exposureTimeNs = meta?.first ?: 0L,
                            iso = meta?.second ?: 0
                        )
                        val countNow: Int
                        synchronized(lock) {
                            if (frame != null && captured.size < frameCount) {
                                captured.add(frame)
                            }
                            countNow = captured.size
                        }
                        onFrameCaptured(countNow, frameCount)
                        if (countNow >= frameCount && cont.isActive) {
                            cont.resume(null)
                        }
                    } catch (t: Throwable) {
                        Log.e("[SR_50MP]", "Error reading SR burst YUV image", t)
                    } finally {
                        img.close()
                    }
                }, handler)

                val createCallback = object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(cfgSession: CameraCaptureSession) {
                        session = cfgSession
                        try {
                            val requests = (0 until frameCount).map {
                                device!!.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                                    addTarget(imageReader.surface)
                                    set(CaptureRequest.CONTROL_CAPTURE_INTENT, CaptureRequest.CONTROL_CAPTURE_INTENT_STILL_CAPTURE)
                                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                                    set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                                    // Preserve natural sensor texture; avoid HAL double-sharpening before SR fusion
                                    set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL)
                                    set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
                                    set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evIndex)
                                    set(
                                        CaptureRequest.CONTROL_AE_MODE,
                                        when (flashMode) {
                                            FlashMode.ON -> CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH
                                            FlashMode.AUTO -> CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH
                                            else -> CaptureRequest.CONTROL_AE_MODE_ON
                                        }
                                    )
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !usePhysicalRouting && lens.zoomRatioRange != null) {
                                        val clamped = zoomRatio.coerceIn(lens.zoomRatioRange.lower, lens.zoomRatioRange.upper)
                                        set(CaptureRequest.CONTROL_ZOOM_RATIO, clamped)
                                    }
                                }.build()
                            }
                            cfgSession.captureBurst(
                                requests,
                                object : CameraCaptureSession.CaptureCallback() {
                                    override fun onCaptureCompleted(
                                        s: CameraCaptureSession,
                                        request: CaptureRequest,
                                        result: TotalCaptureResult
                                    ) {
                                        val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                                        val exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
                                        val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
                                        synchronized(lock) { exposureMap[ts] = exp to iso }
                                    }

                                    override fun onCaptureFailed(
                                        s: CameraCaptureSession,
                                        request: CaptureRequest,
                                        failure: android.hardware.camera2.CaptureFailure
                                    ) {
                                        Log.w("[SR_50MP]", "Burst frame failed reason=${failure.reason}")
                                    }
                                },
                                handler
                            )
                        } catch (t: Throwable) {
                            if (cont.isActive) cont.resume(t.localizedMessage ?: "Failed submitting SR burst")
                        }
                    }

                    override fun onConfigureFailed(cfgSession: CameraCaptureSession) {
                        if (cont.isActive) cont.resume("Camera2 rejected YUV SR burst configuration (${targetSize.width}x${targetSize.height})")
                    }
                }

                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        val outCfg = OutputConfiguration(imageReader.surface)
                        if (usePhysicalRouting && lens.physicalId != null) {
                            outCfg.setPhysicalCameraId(lens.physicalId)
                        }
                        val sessCfg = SessionConfiguration(
                            SessionConfiguration.SESSION_REGULAR,
                            listOf(outCfg),
                            executor,
                            createCallback
                        )
                        device!!.createCaptureSession(sessCfg)
                    } else {
                        @Suppress("DEPRECATION")
                        device!!.createCaptureSession(listOf(imageReader.surface), createCallback, handler)
                    }
                } catch (t: Throwable) {
                    if (cont.isActive) cont.resume(t.localizedMessage ?: "Failed creating SR burst session")
                }
            }

            if (burstResult != null && captured.size < 2) {
                Result.failure(IllegalStateException(burstResult))
            } else if (captured.size < 2) {
                Result.failure(IllegalStateException("Only ${captured.size} frame(s) captured for SR burst"))
            } else {
                Log.i("[SR_50MP]", "Captured ${captured.size}/${frameCount} un-recompressed YUV frames (${targetSize.width}x${targetSize.height})")
                Result.success(captured)
            }
        } catch (t: Throwable) {
            Log.e("[SR_50MP]", "SR burst capture failed", t)
            Result.failure(t)
        } finally {
            runCatching { session?.close() }
            runCatching { device?.close() }
            runCatching { reader?.close() }
            thread.quitSafely()
        }
    }

    /**
     * Opens a native Camera2 session streaming BOTH a live preview Surface AND a real
     * ImageFormat.YUV_420_888 ImageReader directly into [CustomVideoPipeline].
     * Supports OutputConfiguration.setPhysicalCameraId() (API 28+) for hidden physical lenses.
     */
    @SuppressLint("MissingPermission")
    fun startNativeYuvVideoSession(
        lens: DetectedLensInfo,
        previewSurface: Surface?,
        yuvWidth: Int,
        yuvHeight: Int,
        targetFps: Int,
        displayRotationDegrees: Int,
        pipeline: CustomVideoPipeline,
        onActivePhysicalId: (String) -> Unit,
        onStarted: () -> Unit,
        onError: (String) -> Unit
    ) {
        stopNativeYuvVideoSession()

        val usePhysicalRouting = lens.physicalId != null &&
            !lens.isStandalonePublic &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
        val openCameraId = if (lens.physicalId != null && lens.isStandalonePublic) {
            lens.physicalId
        } else {
            lens.cameraId
        }

        val thread = HandlerThread("ProCamCam2YuvVideo")
        thread.start()
        yuvThread = thread
        val handler = Handler(thread.looper)
        val executor = Executor { cmd -> handler.post(cmd) }

        val chars = runCatching {
            cameraManager.getCameraCharacteristics(if (usePhysicalRouting) lens.physicalId!! else openCameraId)
        }.getOrNull()
        val sensorOrientation = chars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val rotHint = computeJpegOrientation(sensorOrientation, displayRotationDegrees, lens.isFront)

        val reader = ImageReader.newInstance(yuvWidth, yuvHeight, ImageFormat.YUV_420_888, 3)
        yuvReader = reader
        reader.setOnImageAvailableListener({ rdr ->
            val img = rdr.acquireLatestImage() ?: return@setOnImageAvailableListener
            // submitYuvImage guarantees img.close() in finally
            pipeline.submitYuvImage(img, rotHint)
        }, handler)

        Log.i(
            yuvTag,
            "Opening native Camera2 YUV session: openId=$openCameraId physicalId=${lens.physicalId} " +
                "physicalRouting=$usePhysicalRouting yuv=${yuvWidth}x${yuvHeight} @ ${targetFps}fps rotHint=$rotHint"
        )

        try {
            cameraManager.openCamera(
                openCameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(device: CameraDevice) {
                        yuvDevice = device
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
                                outputConfigs.add(OutputConfiguration(reader.surface).apply {
                                    if (usePhysicalRouting && lens.physicalId != null) {
                                        setPhysicalCameraId(lens.physicalId)
                                    }
                                })
                                val sessCfg = SessionConfiguration(
                                    SessionConfiguration.SESSION_REGULAR,
                                    outputConfigs,
                                    executor,
                                    buildYuvSessionCallback(
                                        device = device,
                                        previewSurface = previewSurface,
                                        yuvSurface = reader.surface,
                                        targetFps = targetFps,
                                        handler = handler,
                                        onActivePhysicalId = onActivePhysicalId,
                                        onStarted = onStarted,
                                        onError = onError
                                    )
                                )
                                device.createCaptureSession(sessCfg)
                            } else {
                                val surfaces = buildList {
                                    if (previewSurface != null && previewSurface.isValid) add(previewSurface)
                                    add(reader.surface)
                                }
                                @Suppress("DEPRECATION")
                                device.createCaptureSession(
                                    surfaces,
                                    buildYuvSessionCallback(
                                        device = device,
                                        previewSurface = previewSurface,
                                        yuvSurface = reader.surface,
                                        targetFps = targetFps,
                                        handler = handler,
                                        onActivePhysicalId = onActivePhysicalId,
                                        onStarted = onStarted,
                                        onError = onError
                                    ),
                                    handler
                                )
                            }
                        } catch (t: Throwable) {
                            Log.e(lensTag, "OEM rejected native Camera2 physical YUV session (${lens.identityKey})", t)
                            stopNativeYuvVideoSession()
                            onError(t.localizedMessage ?: "Camera2 physical YUV session failed")
                        }
                    }

                    override fun onDisconnected(device: CameraDevice) {
                        Log.w(yuvTag, "Native Camera2 YUV device disconnected")
                        stopNativeYuvVideoSession()
                    }

                    override fun onError(device: CameraDevice, error: Int) {
                        Log.e(yuvTag, "Native Camera2 YUV device error=$error")
                        stopNativeYuvVideoSession()
                        onError("Camera2 error ($error) opening lens $openCameraId")
                    }
                },
                handler
            )
        } catch (t: Throwable) {
            Log.e(yuvTag, "openCamera failed for native YUV session", t)
            stopNativeYuvVideoSession()
            onError(t.localizedMessage ?: "Failed opening Camera2 device")
        }
    }

    private fun buildYuvSessionCallback(
        device: CameraDevice,
        previewSurface: Surface?,
        yuvSurface: Surface,
        targetFps: Int,
        handler: Handler,
        onActivePhysicalId: (String) -> Unit,
        onStarted: () -> Unit,
        onError: (String) -> Unit
    ) = object : CameraCaptureSession.StateCallback() {
        override fun onConfigured(session: CameraCaptureSession) {
            yuvSession = session
            try {
                var lastPhysReported: String? = null
                val req = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                    if (previewSurface != null && previewSurface.isValid) addTarget(previewSurface)
                    addTarget(yuvSurface)
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(targetFps.coerceAtMost(30), targetFps))
                    set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                }
                session.setRepeatingRequest(
                    req.build(),
                    object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureCompleted(
                            s: CameraCaptureSession,
                            request: CaptureRequest,
                            result: TotalCaptureResult
                        ) {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                val phys = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
                                if (phys != null && phys != lastPhysReported) {
                                    lastPhysReported = phys
                                    Log.i(lensTag, "Verified active physical ID (Camera2 YUV): $phys")
                                    onActivePhysicalId(phys)
                                }
                            }
                        }
                    },
                    handler
                )
                onStarted()
            } catch (t: Throwable) {
                Log.e(yuvTag, "setRepeatingRequest failed on native Camera2 YUV session", t)
                stopNativeYuvVideoSession()
                onError(t.localizedMessage ?: "Failed starting Camera2 YUV stream")
            }
        }

        override fun onConfigureFailed(session: CameraCaptureSession) {
            Log.e(yuvTag, "Native Camera2 YUV session configure failed")
            stopNativeYuvVideoSession()
            onError("Camera2 rejected YUV_420_888 physical stream configuration")
        }
    }

    fun stopNativeYuvVideoSession() {
        runCatching { yuvSession?.close() }; yuvSession = null
        runCatching { yuvDevice?.close() }; yuvDevice = null
        runCatching { yuvReader?.close() }; yuvReader = null
        runCatching { yuvThread?.quitSafely() }; yuvThread = null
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
