package com.example.camera.stabilization

import android.content.Context
import android.graphics.Rect
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log

/** Timestamp-locked MGC EIS+ input feeder for Camera2 and CameraX Camera2Interop results. */
internal class MgcEisStabilizer(
    context: Context,
    private val characteristics: CameraCharacteristics,
    private val frontFacing: Boolean,
    private val frameWidth: Int,
    private val frameHeight: Int,
    private val intensity: Float = MGC_EIS_DEFAULT_INTENSITY,
    private val aheadFrames: Int = MGC_EIS_DEFAULT_AHEAD_FRAMES,
) : SensorEventListener, AutoCloseable {
    data class Transform(
        val sourceTimestampNs: Long,
        val rowHomographies: FloatArray,
        val appliedStrength: Float,
        val tripodMode: Boolean,
    )

    private val sensorManager = context.applicationContext
        .getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gyro = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private var sensorThread: HandlerThread? = null
    private val native = MgcEisNativeEngine()
    private val activeArray = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
    private val preCorrectionArray =
        characteristics.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE) ?: activeArray
    private val sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
    private val staticFocalLength = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
        ?.firstOrNull()?.takeIf { it > 0f } ?: 0f
    private val physicalSensorWidthMm =
        characteristics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.width ?: 0f
    private val nominalIntrinsics = characteristics.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)
        ?.takeIf { it.size >= 5 && it[0] > 0f && it[1] > 0f && it.all(Float::isFinite) }?.copyOf(5)
    @Volatile private var started = false
    private var captureCount = 0L

    @Synchronized
    fun start(): Boolean {
        if (started) return true
        val unavailableReason = when {
            !MgcEisNativeBridge.isAvailable() -> "native MGC library is unavailable"
            gyro == null -> "calibrated gyroscope is not present"
            activeArray == null || activeArray.width() <= 0 || activeArray.height() <= 0 -> "active sensor array is unavailable"
            staticFocalLength <= 0f -> "lens focal length is unavailable"
            physicalSensorWidthMm <= 0f -> "physical sensor size is unavailable"
            characteristics.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) !=
                CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME -> "camera timestamps are not in the realtime/BOOTTIME domain"
            frameWidth < 16 || frameHeight < 16 -> "input YUV frame dimensions are invalid"
            else -> null
        }
        if (unavailableReason != null) {
            Log.w(TAG, "MGC EIS+ unavailable: $unavailableReason")
            return false
        }
        val selectedIntensity = normalizeMgcEisIntensity(intensity)
        val selectedAheadFrames = normalizeMgcEisAheadFrames(aheadFrames)
        if (!native.start(frameWidth, frameHeight, frontFacing, selectedIntensity, selectedAheadFrames)) {
            Log.e(TAG, "MGC EIS+ native engine failed to start (strength=$selectedIntensity ahead=$selectedAheadFrames)")
            return false
        }
        val handlerThread = HandlerThread("MgcEisGyro", Process.THREAD_PRIORITY_URGENT_DISPLAY)
        handlerThread.start()
        val registered = runCatching {
            sensorManager.registerListener(
                this,
                gyro,
                SensorManager.SENSOR_DELAY_FASTEST,
                Handler(handlerThread.looper),
            )
        }.getOrDefault(false)
        if (!registered) {
            handlerThread.quitSafely()
            native.stop()
            return false
        }
        sensorThread = handlerThread
        started = true
        Log.i(TAG, "MGC EIS+ active " + frameWidth + "x" + frameHeight +
            " · 12 strips · strength=" + (selectedIntensity * 100f).toInt() +
            "% · ahead=" + selectedAheadFrames + " frames")
        return true
    }

    /** Every completed sensor frame must be submitted; output timestamp is the delayed source frame. */
    @Synchronized
    fun onCaptureResult(
        result: TotalCaptureResult,
        request: CaptureRequest,
        physicalCameraId: String? = null,
    ): Transform? {
        if (!started) return null
        val selectedPhysicalId = physicalCameraId ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
        } else null
        val physicalResult = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && !selectedPhysicalId.isNullOrBlank()) {
            runCatching { result.physicalCameraResults?.get(selectedPhysicalId) }.getOrNull()
        } else null
        fun <T> value(key: CaptureResult.Key<T>): T? = physicalResult?.get(key) ?: result.get(key)

        val timestamp = value(CaptureResult.SENSOR_TIMESTAMP) ?: return null
        if (timestamp <= 0L) return null
        val active = activeArray ?: return null
        val crop = request.get(CaptureRequest.SCALER_CROP_REGION)
            ?: value(CaptureResult.SCALER_CROP_REGION) ?: Rect(active)
        val focal = value(CaptureResult.LENS_FOCAL_LENGTH)?.takeIf { it > 0f } ?: staticFocalLength
        val output = native.processFrame(
            MgcEisNativeEngine.FrameInput(
                sensorTimestampNs = timestamp,
                exposureTimeNs = value(CaptureResult.SENSOR_EXPOSURE_TIME)?.coerceAtLeast(0L) ?: 0L,
                frameDurationNs = value(CaptureResult.SENSOR_FRAME_DURATION)?.coerceAtLeast(0L) ?: 0L,
                rollingShutterSkewNs = value(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW)?.coerceAtLeast(0L) ?: 0L,
                cropRegion = Rect(crop),
                activeArray = Rect(active),
                preCorrectionActiveArray = Rect(preCorrectionArray ?: active),
                nominalLensIntrinsics = nominalIntrinsics,
                physicalSensorWidthMm = physicalSensorWidthMm,
                focalLengthMm = focal,
            )
        )
        captureCount += 1L
        if (captureCount <= 2L || captureCount % 120L == 0L) {
            Log.d(TAG, "MGC metadata frames=" + captureCount + " inputTs=" + timestamp +
                " outputTs=" + (output?.sourceTimestampNs ?: 0L))
        }
        return output?.let {
            Transform(it.sourceTimestampNs, it.rowHomographies, it.appliedStrength, it.tripodMode)
        }
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (!started || event?.sensor?.type != Sensor.TYPE_GYROSCOPE || event.values.size < 3) return
        val mapped = remapGyro(event.values[0], event.values[1], event.values[2], sensorOrientation, frontFacing)
        native.processGyro(mapped.first, mapped.second, mapped.third, event.timestamp)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    @Synchronized
    override fun close() {
        if (started) runCatching { sensorManager.unregisterListener(this) }
        started = false
        native.stop()
        sensorThread?.quitSafely()
        sensorThread = null
    }

    private fun remapGyro(x: Float, y: Float, z: Float, orientation: Int, front: Boolean): Triple<Float, Float, Float> =
        when {
            (front && orientation == 90) || (!front && orientation == 270) -> Triple(-x, -y, z)
            front && orientation == 0 -> Triple(y, -x, z)
            else -> Triple(x, y, z)
        }

    private companion object { const val TAG = "MgcEisPlus" }
}

/** Small, thread-safe lifecycle wrapper around the native 12-strip reconstruction. */
internal class MgcEisNativeEngine {
    data class FrameInput(
        val sensorTimestampNs: Long, val exposureTimeNs: Long, val frameDurationNs: Long,
        val rollingShutterSkewNs: Long, val cropRegion: Rect, val activeArray: Rect,
        val preCorrectionActiveArray: Rect, val nominalLensIntrinsics: FloatArray?,
        val physicalSensorWidthMm: Float, val focalLengthMm: Float,
    )
    data class FrameOutput(
        val sourceTimestampNs: Long, val rowHomographies: FloatArray,
        val appliedStrength: Float, val tripodMode: Boolean,
    )

    private var handle = 0L
    private var firstGyroTimestampNs = 0L

    @Synchronized
    fun start(width: Int, height: Int, frontFacing: Boolean, strength: Float, lookaheadFrames: Int): Boolean {
        if (handle != 0L) return true
        if (!MgcEisNativeBridge.isAvailable()) return false
        return runCatching {
            handle = MgcEisNativeBridge.create(width, height, frontFacing, strength,
                lookaheadFrames, false, 2.5f, 1.1111111f)
            handle != 0L
        }.onFailure { Log.e("MgcEisPlus", "Native start failed", it) }.getOrDefault(false)
    }

    @Synchronized
    fun processGyro(x: Float, y: Float, z: Float, timestampNs: Long) {
        val current = handle
        if (current == 0L || timestampNs <= 0L) return
        if (MgcEisNativeBridge.processGyro(current, x, y, z, timestampNs) && firstGyroTimestampNs == 0L) {
            firstGyroTimestampNs = timestampNs
        }
    }

    @Synchronized
    fun processFrame(input: FrameInput): FrameOutput? {
        val current = handle
        if (current == 0L) return null
        val activeWidth = input.activeArray.width().coerceAtLeast(1)
        val activeHeight = input.activeArray.height().coerceAtLeast(1)
        val crop = input.cropRegion
        if (crop.width() <= 0 || crop.height() <= 0 || input.focalLengthMm <= 0f ||
            input.physicalSensorWidthMm <= 0f || firstGyroTimestampNs == 0L) return null
        val firstRowCenter = input.sensorTimestampNs + input.exposureTimeNs / 2L +
            input.rollingShutterSkewNs * crop.top.toLong() / activeHeight.toLong()
        if (firstGyroTimestampNs > firstRowCenter) return null
        val croppedSkew = input.rollingShutterSkewNs * crop.height().toLong() / activeHeight.toLong()
        val inverseFocal = crop.width().toFloat() / activeWidth.toFloat() *
            (input.physicalSensorWidthMm / input.focalLengthMm)
        val matrices = FloatArray(12 * 9)
        val state = FloatArray(2)
        val timestamp = MgcEisNativeBridge.processFrame(
            current, input.sensorTimestampNs, firstRowCenter, input.exposureTimeNs,
            input.frameDurationNs, croppedSkew, inverseFocal, activeWidth, activeHeight,
            crop.width(), crop.height(),
            input.preCorrectionActiveArray.width().coerceAtLeast(1),
            input.preCorrectionActiveArray.height().coerceAtLeast(1),
            input.nominalLensIntrinsics, matrices, state
        )
        if (timestamp <= 0L) return null
        return FrameOutput(timestamp, matrices, state[0], state[1] != 0f)
    }

    @Synchronized
    fun stop() {
        val current = handle
        handle = 0L
        firstGyroTimestampNs = 0L
        if (current != 0L && MgcEisNativeBridge.isAvailable()) {
            runCatching { MgcEisNativeBridge.release(current) }
                .onFailure { Log.w("MgcEisPlus", "Native release failed", it) }
        }
    }
}
