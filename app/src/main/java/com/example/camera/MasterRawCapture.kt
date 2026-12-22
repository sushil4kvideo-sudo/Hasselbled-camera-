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
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import com.example.data.FlashMode
import kotlinx.coroutines.suspendCancellableCoroutine
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

data class MasterCaptureParams(
    val controlMode: MasterControlMode,
    val format: MasterFormat,
    val style: MasterStylePreset,
    val flashMode: FlashMode,
    val evIndex: Int,
    val zoomRatio: Float,
    val isoAuto: Boolean,
    val isoValue: Int,
    val shutterAuto: Boolean,
    val shutterSpeedDenom: Int,
    val focusAuto: Boolean,
    val focusValue: Float,
    val wbAuto: Boolean,
    val wbKelvin: Int,
    val manualWbGains: RggbChannelVector?,
    val apertureAuto: Boolean,
    val apertureValue: Float?,
    val mirrorFront: Boolean,
    val displayRotationDegrees: Int
)

data class MasterCaptureResult(
    val uri: Uri,
    val format: MasterFormat,
    val savedWidth: Int,
    val savedHeight: Int,
    val fileBytes: Long,
    val isoActual: Int?,
    val exposureNsActual: Long?,
    val apertureActual: Float?,
    val styleName: String,
    val toastMessage: String
)

/**
 * Dedicated Camera2 capture engine exclusively for MASTER mode.
 * Completely separate from normal Photo mode's computational HDR / AI / beauty pipeline:
 *
 * 1. [MasterFormat.RAW_DNG]: Captures genuine `ImageFormat.RAW_SENSOR` buffer and writes a
 *    spec-compliant Adobe DNG via [DngCreator] with full `TotalCaptureResult` sensor metadata,
 *    orientation, and zero destructive JPEG processing.
 * 2. [MasterFormat.JPEG]: Captures a minimally processed still frame (`NOISE_REDUCTION_MODE_MINIMAL`,
 *    `EDGE_MODE_OFF`, linear/natural tone path, no AI/beauty/HDR), then runs the dedicated
 *    [MasterImageProcessor] with the selected [MasterStylePreset].
 */
class MasterRawCapture(private val context: Context) {

    private val tag = "[MASTER_PIPE]"
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    @SuppressLint("MissingPermission")
    suspend fun capture(
        lens: DetectedLensInfo,
        params: MasterCaptureParams
    ): Result<MasterCaptureResult> {
        val wantRaw = params.format == MasterFormat.RAW_DNG
        if (wantRaw && !lens.supportsRawSensor) {
            return Result.failure(
                IllegalStateException("RAW (DNG) is not supported by ${lens.label} sensor (${lens.physicalId ?: lens.cameraId})")
            )
        }

        val usePhysicalRouting = lens.physicalId != null && !lens.isStandalonePublic &&
            lens.switchMethod == LensSwitchMethod.PHYSICAL_OUTPUT_CONFIG &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
        val openCameraId = if (lens.physicalId != null && lens.isStandalonePublic) {
            lens.physicalId
        } else {
            lens.cameraId
        }

        val thread = HandlerThread("ProCamMasterCapture")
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
            val availableAfModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
                ?.toSet()
                .orEmpty()
            val autofocusMode = when {
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE in availableAfModes ->
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                CaptureRequest.CONTROL_AF_MODE_AUTO in availableAfModes ->
                    CaptureRequest.CONTROL_AF_MODE_AUTO
                CaptureRequest.CONTROL_AF_MODE_MACRO in availableAfModes ->
                    CaptureRequest.CONTROL_AF_MODE_MACRO
                else -> CaptureRequest.CONTROL_AF_MODE_OFF
            }
            val isManualFocusSelected = params.controlMode == MasterControlMode.MANUAL &&
                !params.focusAuto && lens.supportsManualFocus
            val runAutofocusBeforeStill = !isManualFocusSelected &&
                autofocusMode != CaptureRequest.CONTROL_AF_MODE_OFF

            val streamMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?: return Result.failure(IllegalStateException("No stream configuration map for camera $openCameraId"))

            val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val orientationDeg = computeOrientation(sensorOrientation, params.displayRotationDegrees, lens.isFront)

            val targetSize: Size = if (wantRaw) {
                streamMap.getOutputSizes(ImageFormat.RAW_SENSOR)
                    ?.maxByOrNull { it.width.toLong() * it.height.toLong() }
                    ?: return Result.failure(IllegalStateException("No RAW_SENSOR output size exposed on this camera"))
            } else {
                streamMap.getOutputSizes(ImageFormat.JPEG)
                    ?.maxByOrNull { it.width.toLong() * it.height.toLong() }
                    ?: lens.maxJpegSize
                    ?: return Result.failure(IllegalStateException("No JPEG output size exposed on this camera"))
            }

            device = openCameraSuspend(openCameraId, handler)
                ?: return Result.failure(IllegalStateException("Failed to open camera $openCameraId for MASTER capture"))

            val imgFormat = if (wantRaw) ImageFormat.RAW_SENSOR else ImageFormat.JPEG
            val imageReader = ImageReader.newInstance(targetSize.width, targetSize.height, imgFormat, 2)
            reader = imageReader

            Log.i(
                tag,
                "MASTER capture start: format=${params.format} mode=${params.controlMode} " +
                    "style=${params.style.id} size=${targetSize.width}x${targetSize.height} " +
                    "isoAuto=${params.isoAuto} shutterAuto=${params.shutterAuto} wbAuto=${params.wbAuto}"
            )

            val capturedResult = suspendCancellableCoroutine<Triple<Image?, TotalCaptureResult?, String?>> { cont ->
                var pendingImage: Image? = null
                var pendingMeta: TotalCaptureResult? = null
                val resumed = AtomicBoolean(false)
                val lock = Any()
                var finalCaptureTimestampNs = Long.MIN_VALUE

                fun tryFinish() {
                    val img: Image?
                    val meta: TotalCaptureResult?
                    synchronized(lock) {
                        img = pendingImage
                        meta = pendingMeta
                    }
                    // For RAW_DNG we MUST have both the raw Image AND TotalCaptureResult for DngCreator
                    val ready = if (wantRaw) (img != null && meta != null) else (img != null && (meta != null || !wantRaw))
                    if (ready && resumed.compareAndSet(false, true) && cont.isActive) {
                        cont.resume(Triple(img, meta, null))
                    }
                }

                imageReader.setOnImageAvailableListener({ rdr ->
                    val img = runCatching { rdr.acquireNextImage() }.getOrNull() ?: return@setOnImageAvailableListener
                    val finalTimestamp = synchronized(lock) { finalCaptureTimestampNs }
                    if (finalTimestamp == Long.MIN_VALUE || img.timestamp < finalTimestamp) {
                        img.close()
                        return@setOnImageAvailableListener
                    }
                    synchronized(lock) {
                        if (pendingImage == null) {
                            pendingImage = img
                        } else {
                            img.close()
                        }
                    }
                    if (wantRaw) {
                        tryFinish()
                    } else {
                        // Give capture metadata a tiny window to arrive for accurate toast/EXIF reporting
                        handler.postDelayed({ tryFinish() }, 180L)
                    }
                }, handler)

                val stateCb = object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(cfgSession: CameraCaptureSession) {
                        session = cfgSession
                        try {
                            val finalCaptureSubmitted = AtomicBoolean(false)

                            fun submitFinalCapture() {
                                if (!finalCaptureSubmitted.compareAndSet(false, true)) return
                                try {
                                    val finalRequest = buildMasterCaptureRequest(
                                        device = device!!,
                                        targetSurface = imageReader.surface,
                                        lens = lens,
                                        params = params,
                                        usePhysicalRouting = usePhysicalRouting,
                                        jpegOrientation = orientationDeg,
                                        isRaw = wantRaw,
                                        autofocusMode = autofocusMode,
                                        afTrigger = CaptureRequest.CONTROL_AF_TRIGGER_IDLE
                                    )
                                    cfgSession.capture(
                                        finalRequest,
                                        object : CameraCaptureSession.CaptureCallback() {
                                            override fun onCaptureStarted(
                                                s: CameraCaptureSession,
                                                request: CaptureRequest,
                                                timestamp: Long,
                                                frameNumber: Long
                                            ) {
                                                synchronized(lock) {
                                                    finalCaptureTimestampNs = timestamp
                                                }
                                            }

                                            override fun onCaptureCompleted(
                                                s: CameraCaptureSession,
                                                request: CaptureRequest,
                                                result: TotalCaptureResult
                                            ) {
                                                synchronized(lock) { pendingMeta = result }
                                                tryFinish()
                                            }

                                            override fun onCaptureFailed(
                                                s: CameraCaptureSession,
                                                request: CaptureRequest,
                                                failure: CaptureFailure
                                            ) {
                                                if (resumed.compareAndSet(false, true) && cont.isActive) {
                                                    cont.resume(
                                                        Triple(
                                                            null,
                                                            null,
                                                            "MASTER capture failed (reason=${failure.reason})"
                                                        )
                                                    )
                                                }
                                            }
                                        },
                                        handler
                                    )
                                } catch (t: Throwable) {
                                    Log.e(tag, "Failed submitting final MASTER still capture", t)
                                    if (resumed.compareAndSet(false, true) && cont.isActive) {
                                        cont.resume(
                                            Triple(null, null, t.localizedMessage ?: "MASTER final capture failed")
                                        )
                                    }
                                }
                            }

                            if (runAutofocusBeforeStill) {
                                val focusRequest = buildMasterCaptureRequest(
                                    device = device!!,
                                    targetSurface = imageReader.surface,
                                    lens = lens,
                                    params = params,
                                    usePhysicalRouting = usePhysicalRouting,
                                    jpegOrientation = orientationDeg,
                                    isRaw = wantRaw,
                                    autofocusMode = autofocusMode,
                                    afTrigger = CaptureRequest.CONTROL_AF_TRIGGER_START,
                                    forFocusProbe = true
                                )
                                val focusPollRequest = buildMasterCaptureRequest(
                                    device = device!!,
                                    targetSurface = imageReader.surface,
                                    lens = lens,
                                    params = params,
                                    usePhysicalRouting = usePhysicalRouting,
                                    jpegOrientation = orientationDeg,
                                    isRaw = wantRaw,
                                    autofocusMode = autofocusMode,
                                    afTrigger = CaptureRequest.CONTROL_AF_TRIGGER_IDLE,
                                    forFocusProbe = true
                                )
                                var afPollCount = 0
                                val afCallback = object : CameraCaptureSession.CaptureCallback() {
                                    override fun onCaptureCompleted(
                                        s: CameraCaptureSession,
                                        request: CaptureRequest,
                                        result: TotalCaptureResult
                                    ) {
                                        afPollCount++
                                        val afState = result.get(CaptureResult.CONTROL_AF_STATE)
                                        val focusSettled = afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                                            afState == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED ||
                                            afState == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED
                                        if (focusSettled || afPollCount >= 14) {
                                            Log.i(
                                                tag,
                                                "MASTER autofocus settled state=$afState polls=$afPollCount"
                                            )
                                            submitFinalCapture()
                                        } else {
                                            handler.postDelayed({
                                                if (!finalCaptureSubmitted.get()) {
                                                    runCatching {
                                                        cfgSession.capture(focusPollRequest, this, handler)
                                                    }.onFailure {
                                                        Log.w(tag, "MASTER AF polling failed; taking still anyway", it)
                                                        submitFinalCapture()
                                                    }
                                                }
                                            }, 90L)
                                        }
                                    }

                                    override fun onCaptureFailed(
                                        s: CameraCaptureSession,
                                        request: CaptureRequest,
                                        failure: CaptureFailure
                                    ) {
                                        Log.w(
                                            tag,
                                            "MASTER AF probe failed (reason=${failure.reason}); taking still anyway"
                                        )
                                        submitFinalCapture()
                                    }
                                }
                                cfgSession.capture(focusRequest, afCallback, handler)
                            } else {
                                submitFinalCapture()
                            }
                        } catch (t: Throwable) {
                            Log.e(tag, "Failed building MASTER capture request", t)
                            if (resumed.compareAndSet(false, true) && cont.isActive) {
                                cont.resume(Triple(null, null, t.localizedMessage ?: "MASTER request failed"))
                            }
                        }
                    }

                    override fun onConfigureFailed(cfgSession: CameraCaptureSession) {
                        if (resumed.compareAndSet(false, true) && cont.isActive) {
                            cont.resume(
                                Triple(
                                    null,
                                    null,
                                    "Camera2 rejected MASTER ${params.format.shortLabel} stream (${targetSize.width}×${targetSize.height})"
                                )
                            )
                        }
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
                            stateCb
                        )
                        device!!.createCaptureSession(sessCfg)
                    } else {
                        @Suppress("DEPRECATION")
                        device!!.createCaptureSession(listOf(imageReader.surface), stateCb, handler)
                    }
                } catch (t: Throwable) {
                    if (resumed.compareAndSet(false, true) && cont.isActive) {
                        cont.resume(Triple(null, null, t.localizedMessage ?: "Failed creating MASTER capture session"))
                    }
                }
            }

            val img = capturedResult.first
                ?: return Result.failure(IllegalStateException(capturedResult.third ?: "MASTER capture returned no image"))
            val meta = capturedResult.second

            try {
                val actualIso = meta?.get(CaptureResult.SENSOR_SENSITIVITY)
                val actualExp = meta?.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                val actualAp = meta?.get(CaptureResult.LENS_APERTURE)

                if (wantRaw) {
                    if (meta == null) {
                        return Result.failure(IllegalStateException("Missing CaptureResult metadata required for valid DNG"))
                    }
                    val saved = saveGenuineDng(
                        img,
                        meta,
                        chars,
                        orientationDeg,
                        mirrorHorizontal = lens.isFront && params.mirrorFront
                    )
                        ?: return Result.failure(IllegalStateException("Failed writing genuine DNG file"))

                    val sizeMb = String.format(Locale.US, "%.1f MB", saved.second / (1024f * 1024f))
                    val isoStr = actualIso?.let { " · ISO $it" } ?: ""
                    val msg = "RAW DNG saved (${img.width}×${img.height} · $sizeMb$isoStr)"
                    Log.i(tag, "VERIFIED DNG SAVED: ${img.width}x${img.height} bytes=${saved.second} uri=${saved.first}")
                    Result.success(
                        MasterCaptureResult(
                            uri = saved.first,
                            format = MasterFormat.RAW_DNG,
                            savedWidth = img.width,
                            savedHeight = img.height,
                            fileBytes = saved.second,
                            isoActual = actualIso,
                            exposureNsActual = actualExp,
                            apertureActual = actualAp,
                            styleName = "RAW Linear",
                            toastMessage = msg
                        )
                    )
                } else {
                    val buf = img.planes[0].buffer
                    val rawJpeg = ByteArray(buf.remaining())
                    buf.get(rawJpeg)

                    val saved = saveProcessedMasterJpeg(
                        rawJpeg = rawJpeg,
                        style = params.style,
                        mirrorFront = lens.isFront && params.mirrorFront
                    ) ?: return Result.failure(IllegalStateException("Failed saving MASTER JPEG"))

                    val styleTag = if (params.style.isIdentityNeutral) "Natural" else params.style.name
                    val modeTag = if (params.controlMode == MasterControlMode.MANUAL) "Manual" else "Auto"
                    val msg = "MASTER $modeTag · $styleTag (${saved.second}×${saved.third})"
                    Log.i(
                        tag,
                        "VERIFIED MASTER JPEG SAVED: ${saved.second}x${saved.third} mode=$modeTag style=$styleTag " +
                            "iso=$actualIso expNs=$actualExp ap=$actualAp uri=${saved.first}"
                    )
                    Result.success(
                        MasterCaptureResult(
                            uri = saved.first,
                            format = MasterFormat.JPEG,
                            savedWidth = saved.second,
                            savedHeight = saved.third,
                            fileBytes = saved.fourth,
                            isoActual = actualIso,
                            exposureNsActual = actualExp,
                            apertureActual = actualAp,
                            styleName = styleTag,
                            toastMessage = msg
                        )
                    )
                }
            } finally {
                runCatching { img.close() }
            }
        } catch (t: Throwable) {
            Log.e(tag, "MASTER capture exception", t)
            Result.failure(t)
        } finally {
            runCatching { session?.close() }
            runCatching { device?.close() }
            runCatching { reader?.close() }
            thread.quitSafely()
        }
    }

    private fun buildMasterCaptureRequest(
        device: CameraDevice,
        targetSurface: android.view.Surface,
        lens: DetectedLensInfo,
        params: MasterCaptureParams,
        usePhysicalRouting: Boolean,
        jpegOrientation: Int,
        isRaw: Boolean,
        autofocusMode: Int,
        afTrigger: Int = CaptureRequest.CONTROL_AF_TRIGGER_IDLE,
        forFocusProbe: Boolean = false
    ): CaptureRequest {
        val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
        builder.addTarget(targetSurface)
        builder.set(CaptureRequest.CONTROL_CAPTURE_INTENT, CaptureRequest.CONTROL_CAPTURE_INTENT_STILL_CAPTURE)
        if (!isRaw) {
            builder.set(CaptureRequest.JPEG_QUALITY, 98.toByte())
            builder.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
        }

        // Core MASTER principle: minimal ISP intervention (NO artificial edge halos or aggressive NR)
        builder.set(
            CaptureRequest.NOISE_REDUCTION_MODE,
            if (isRaw) CaptureRequest.NOISE_REDUCTION_MODE_OFF else CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL
        )
        builder.set(
            CaptureRequest.EDGE_MODE,
            if (isRaw) CaptureRequest.EDGE_MODE_OFF else CaptureRequest.EDGE_MODE_OFF
        )
        runCatching {
            builder.set(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_FAST)
        }

        // Disable automatic HDR scene enhancements where exposed
        builder.set(CaptureRequest.CONTROL_SCENE_MODE, CaptureRequest.CONTROL_SCENE_MODE_DISABLED)
        builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)

        val isManual = params.controlMode == MasterControlMode.MANUAL
        if (isManual && (!params.isoAuto || !params.shutterAuto) && lens.supportsManualSensor) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            val safeIso = params.isoValue.coerceIn(lens.isoRange.lower, lens.isoRange.upper)
            val safeExpNs = (1_000_000_000L / params.shutterSpeedDenom.coerceAtLeast(1))
                .coerceIn(lens.exposureTimeRangeNs.lower, lens.exposureTimeRangeNs.upper)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, safeIso)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, safeExpNs)
        } else {
            builder.set(
                CaptureRequest.CONTROL_AE_MODE,
                if (forFocusProbe) {
                    CaptureRequest.CONTROL_AE_MODE_ON
                } else {
                    when (params.flashMode) {
                        FlashMode.ON -> CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH
                        FlashMode.AUTO -> CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH
                        else -> CaptureRequest.CONTROL_AE_MODE_ON
                    }
                }
            )
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, params.evIndex)
        }

        if (isManual && !params.focusAuto && lens.supportsManualFocus) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            builder.set(
                CaptureRequest.LENS_FOCUS_DISTANCE,
                (params.focusValue * lens.minFocusDistance).coerceIn(0f, lens.minFocusDistance)
            )
        } else {
            builder.set(CaptureRequest.CONTROL_AF_MODE, autofocusMode)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, afTrigger)
        }

        if (isManual && !params.wbAuto && params.manualWbGains != null) {
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
            builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
            builder.set(CaptureRequest.COLOR_CORRECTION_GAINS, params.manualWbGains)
            // Keep neutral identity CCM when overriding gains directly if hardware expects it
            runCatching {
                builder.set(
                    CaptureRequest.COLOR_CORRECTION_TRANSFORM,
                    ColorSpaceTransform(intArrayOf(1, 1, 0, 1, 0, 1, 0, 1, 1, 1, 0, 1, 0, 1, 0, 1, 1, 1))
                )
            }
        } else {
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
        }

        // Physical aperture control ONLY when the selected physical camera genuinely exposes >1 aperture
        if (isManual && !params.apertureAuto && params.apertureValue != null && lens.availableApertures.size > 1) {
            val closest = lens.availableApertures.minByOrNull { kotlin.math.abs(it - params.apertureValue) }
            if (closest != null) {
                builder.set(CaptureRequest.LENS_APERTURE, closest)
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !usePhysicalRouting && lens.zoomRatioRange != null) {
            val clamped = params.zoomRatio.coerceIn(lens.zoomRatioRange.lower, lens.zoomRatioRange.upper)
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, clamped)
        }

        return builder.build()
    }

    private fun saveGenuineDng(
        image: Image,
        result: TotalCaptureResult,
        chars: CameraCharacteristics,
        orientationDeg: Int,
        mirrorHorizontal: Boolean
    ): Pair<Uri, Long>? {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "MASTER_$ts.dng")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/x-adobe-dng")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/ProCamera")
            }
        }
        val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)
            ?: return null

        val exifOrientation = PreviewTransformMath.exifOrientationForDisplayTransform(
            rotationDegrees = orientationDeg,
            mirrorHorizontal = mirrorHorizontal
        )

        val ok = runCatching {
            DngCreator(chars, result).use { creator ->
                creator.setOrientation(exifOrientation)
                creator.setDescription("Pro Camera MASTER Genuine Sensor DNG")
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    creator.writeImage(out, image)
                    out.flush()
                } ?: false
                true
            }
        }.onFailure { err ->
            Log.e(tag, "DngCreator failed writing DNG", err)
        }.getOrDefault(false)

        if (!ok) {
            runCatching { context.contentResolver.delete(uri, null, null) }
            return null
        }

        val bytes = runCatching {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: 0L
        }.getOrDefault(0L)
        return uri to bytes
    }

    private data class SavedJpegMeta(
        val first: Uri,
        val second: Int,
        val third: Int,
        val fourth: Long
    )

    private fun saveProcessedMasterJpeg(
        rawJpeg: ByteArray,
        style: MasterStylePreset,
        mirrorFront: Boolean
    ): SavedJpegMeta? {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "MASTER_${ts}_${style.id.uppercase(Locale.US)}")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/ProCamera")
            }
        }
        val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)
            ?: return null

        // If baseline Natural style and no front mirror needed, save raw sensor JPEG bytes directly
        if (style.isIdentityNeutral && !mirrorFront) {
            val ok = runCatching {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(rawJpeg)
                    out.flush()
                } != null
            }.getOrDefault(false)
            if (!ok) {
                runCatching { context.contentResolver.delete(uri, null, null) }
                return null
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(rawJpeg, 0, rawJpeg.size, bounds)
            return SavedJpegMeta(uri, bounds.outWidth.coerceAtLeast(0), bounds.outHeight.coerceAtLeast(0), rawJpeg.size.toLong())
        }

        val decoded = BitmapFactory.decodeByteArray(rawJpeg, 0, rawJpeg.size) ?: run {
            runCatching { context.contentResolver.delete(uri, null, null) }
            return null
        }
        val exifOrientation = runCatching {
            android.media.ExifInterface(java.io.ByteArrayInputStream(rawJpeg)).getAttributeInt(
                android.media.ExifInterface.TAG_ORIENTATION,
                android.media.ExifInterface.ORIENTATION_NORMAL
            )
        }.getOrDefault(android.media.ExifInterface.ORIENTATION_NORMAL)
        val orientationMatrix = Matrix()
        when (exifOrientation) {
            android.media.ExifInterface.ORIENTATION_ROTATE_90 -> orientationMatrix.postRotate(90f)
            android.media.ExifInterface.ORIENTATION_ROTATE_180 -> orientationMatrix.postRotate(180f)
            android.media.ExifInterface.ORIENTATION_ROTATE_270 -> orientationMatrix.postRotate(270f)
            android.media.ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> orientationMatrix.postScale(-1f, 1f)
            android.media.ExifInterface.ORIENTATION_FLIP_VERTICAL -> orientationMatrix.postScale(1f, -1f)
            android.media.ExifInterface.ORIENTATION_TRANSPOSE -> {
                orientationMatrix.postScale(-1f, 1f)
                orientationMatrix.postRotate(270f)
            }
            android.media.ExifInterface.ORIENTATION_TRANSVERSE -> {
                orientationMatrix.postScale(-1f, 1f)
                orientationMatrix.postRotate(90f)
            }
        }
        val upright = if (exifOrientation == android.media.ExifInterface.ORIENTATION_NORMAL) {
            decoded
        } else {
            Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, orientationMatrix, true)
                .also { if (it !== decoded) decoded.recycle() }
        }
        val exifAlreadyMirrored = exifOrientation == android.media.ExifInterface.ORIENTATION_FLIP_HORIZONTAL ||
            exifOrientation == android.media.ExifInterface.ORIENTATION_FLIP_VERTICAL ||
            exifOrientation == android.media.ExifInterface.ORIENTATION_TRANSPOSE ||
            exifOrientation == android.media.ExifInterface.ORIENTATION_TRANSVERSE
        val oriented = if (exifAlreadyMirrored != mirrorFront) {
            val m = Matrix().apply { postScale(-1f, 1f) }
            Bitmap.createBitmap(upright, 0, 0, upright.width, upright.height, m, true)
                .also { if (it !== upright) upright.recycle() }
        } else upright

        val styled = MasterImageProcessor.process(oriented, style)
        if (styled !== oriented) oriented.recycle()

        val savedW = styled.width
        val savedH = styled.height
        val ok = runCatching {
            context.contentResolver.openOutputStream(uri)?.use { out ->
                styled.compress(Bitmap.CompressFormat.JPEG, 96, out)
            } ?: false
        }.getOrDefault(false)
        styled.recycle()

        if (!ok) {
            runCatching { context.contentResolver.delete(uri, null, null) }
            return null
        }

        val bytes = runCatching {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: 0L
        }.getOrDefault(0L)
        return SavedJpegMeta(uri, savedW, savedH, bytes)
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
                            camera.close()
                            if (cont.isActive) cont.resume(null)
                        }
                    },
                    handler
                )
            } catch (t: Throwable) {
                if (cont.isActive) cont.resume(null)
            }
        }

    private fun computeOrientation(
        sensorOrientation: Int,
        displayRotationDegrees: Int,
        isFront: Boolean
    ): Int = if (isFront) {
        (sensorOrientation + displayRotationDegrees) % 360
    } else {
        (sensorOrientation - displayRotationDegrees + 360) % 360
    }
}
