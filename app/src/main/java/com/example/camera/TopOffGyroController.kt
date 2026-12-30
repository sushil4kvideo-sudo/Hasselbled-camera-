package com.example.camera

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.view.OrientationEventListener
import android.view.Surface
import android.view.WindowManager
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.sqrt
import kotlin.math.tan

data class TopOffGyroCorrection(
    val panX: Float,
    val panY: Float,
    val rollDegrees: Float = 0f
)

/**
 * Low-latency relative-orientation controller for Top-Off Gyro Position Lock.
 *
 * Both reference and live rotation matrices are remapped to Camera Pro's capture coordinate
 * frame before their relative rotation is calculated, preventing portrait/landscape axis swaps.
 */
/**
 * Camera Pro's display-space axis convention extracted as pure, testable math.
 * Rotation-vector X is pitch (up/down); Y is yaw (left/right). Keep the axes
 * independent so one physical movement cannot be accidentally discarded.
 */
internal object TopOffGyroMath {
    fun panFromRotationVector(
        rotationVector: FloatArray,
        basePanX: Float,
        basePanY: Float,
        horizontalFovDegrees: Float,
        verticalFovDegrees: Float,
        zoomRatio: Float
    ): Pair<Float, Float> {
        if (rotationVector.size < 3) return 0f to 0f
        val safeZoom = zoomRatio.takeIf { it.isFinite() }?.coerceIn(1f, 10f) ?: 1f
        val panX = basePanX.coerceIn(-1f, 1f) +
            normalizedPanForAngle(rotationVector[1], horizontalFovDegrees, safeZoom)
        val panY = basePanY.coerceIn(-1f, 1f) +
            normalizedPanForAngle(-rotationVector[0], verticalFovDegrees, safeZoom)
        return panX.coerceIn(-1f, 1f) to panY.coerceIn(-1f, 1f)
    }

    private fun normalizedPanForAngle(angleRadians: Float, fovDegrees: Float, zoomRatio: Float): Float {
        if (!angleRadians.isFinite()) return 0f
        val safeFov = fovDegrees.takeIf { it.isFinite() && it > 0f }?.coerceIn(1f, 179f) ?: return 0f
        val availableTravel = 1.0 - 1.0 / zoomRatio.coerceIn(1f, 10f).toDouble()
        if (availableTravel <= 1e-7) return 0f
        val halfFovTangent = tan(Math.toRadians(safeFov.toDouble() * 0.5))
        if (!halfFovTangent.isFinite() || halfFovTangent <= 1e-7) return 0f
        val safeAngle = angleRadians.toDouble().coerceIn(-PI * 0.5 + 1e-5, PI * 0.5 - 1e-5)
        val pan = tan(safeAngle) / (halfFovTangent * availableTravel)
        return if (pan.isFinite()) pan.toFloat().coerceIn(-1f, 1f) else 0f
    }
}

class TopOffGyroController(
    context: Context,
    private val onCorrection: (TopOffGyroCorrection) -> Unit
) : SensorEventListener {
    private val appContext = context.applicationContext
    private val sensorManager =
        appContext.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val orientationSensor =
        sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val windowManager =
        appContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
    @Volatile private var physicalCaptureRotationDegrees = Surface.ROTATION_0
    @Volatile private var hasPhysicalOrientationSample = false
    private val orientationEventListener = object : OrientationEventListener(
        appContext,
        SensorManager.SENSOR_DELAY_NORMAL
    ) {
        override fun onOrientationChanged(orientation: Int) {
            if (orientation == ORIENTATION_UNKNOWN) return
            physicalCaptureRotationDegrees = DeviceOrientationMath.sensorAngleToCaptureRotationDegrees(
                sensorAngleDeg = orientation,
                previousCaptureRotDeg = physicalCaptureRotationDegrees
            )
            hasPhysicalOrientationSample = true
        }
    }

    private val currentDeviceRotation = FloatArray(9)
    private val referenceDeviceRotation = FloatArray(9)
    private val currentScreenRotation = FloatArray(9)
    private val referenceScreenRotation = FloatArray(9)
    private val inverseReferenceScreenRotation = FloatArray(9)
    private val relativeScreenRotation = FloatArray(9)
    private val relativeRotationVector = FloatArray(3)

    @Volatile private var basePanX = 0f
    @Volatile private var basePanY = 0f
    @Volatile private var horizontalFovDegrees = DEFAULT_HORIZONTAL_FOV_DEGREES
    @Volatile private var verticalFovDegrees = DEFAULT_VERTICAL_FOV_DEGREES
    @Volatile private var zoomRatio = 2f
    @Volatile private var sensorThread: HandlerThread? = null
    @Volatile private var isRunning = false
    private val dispatchLock = Any()
    private var hasReference = false
    private var lastSensorTimestampNs = 0L
    private var lastPanX = Float.NaN
    private var lastPanY = Float.NaN

    fun updateOptics(
        basePanX: Float,
        basePanY: Float,
        horizontalFovDegrees: Float,
        verticalFovDegrees: Float,
        zoomRatio: Float
    ) {
        this.basePanX = basePanX.takeIf { it.isFinite() }?.coerceIn(-1f, 1f) ?: 0f
        this.basePanY = basePanY.takeIf { it.isFinite() }?.coerceIn(-1f, 1f) ?: 0f
        this.horizontalFovDegrees = horizontalFovDegrees
            .takeIf { it.isFinite() && it > 0f }?.coerceIn(1f, 179f) ?: DEFAULT_HORIZONTAL_FOV_DEGREES
        this.verticalFovDegrees = verticalFovDegrees
            .takeIf { it.isFinite() && it > 0f }?.coerceIn(1f, 179f) ?: DEFAULT_VERTICAL_FOV_DEGREES
        this.zoomRatio = zoomRatio.takeIf { it.isFinite() }?.coerceIn(1f, 10f) ?: 1f
    }

    fun start(): Boolean {
        stop()
        val sensor = orientationSensor ?: return false
        if (orientationEventListener.canDetectOrientation()) orientationEventListener.enable()
        val thread = HandlerThread("TopOffGyroPositionLock").apply { start() }
        val handler = Handler(thread.looper)
        synchronized(dispatchLock) { isRunning = true }
        val registered = runCatching {
            sensorManager.registerListener(
                this,
                sensor,
                POSITION_LOCK_SAMPLING_PERIOD_US,
                0,
                handler
            )
        }.getOrDefault(false)
        if (registered) {
            sensorThread = thread
            hasReference = false
            lastSensorTimestampNs = 0L
            lastPanX = Float.NaN
            lastPanY = Float.NaN
        } else {
            synchronized(dispatchLock) { isRunning = false }
            thread.quitSafely()
        }
        return registered
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (!isRunning) return
        val sample = event ?: return
        if (sample.sensor.type != Sensor.TYPE_GAME_ROTATION_VECTOR &&
            sample.sensor.type != Sensor.TYPE_ROTATION_VECTOR
        ) return
        if (sample.values.size < 3) return
        // A stale or repeated event must never pull the crop backward in time.
        if (sample.timestamp <= lastSensorTimestampNs) return
        lastSensorTimestampNs = sample.timestamp

        try {
            SensorManager.getRotationMatrixFromVector(currentDeviceRotation, sample.values)
            val axes = screenAxes(currentCaptureRotationDegrees())
            if (!SensorManager.remapCoordinateSystem(
                    currentDeviceRotation, axes.first, axes.second, currentScreenRotation
                )
            ) return

            if (!hasReference) {
                currentDeviceRotation.copyInto(referenceDeviceRotation)
                // The reference is kept in the native device frame. Each subsequent sample
                // remaps both matrices using the current display rotation.
                hasReference = true
                return
            }

            if (!SensorManager.remapCoordinateSystem(
                    referenceDeviceRotation, axes.first, axes.second, referenceScreenRotation
                )
            ) return

            transpose3x3(referenceScreenRotation, inverseReferenceScreenRotation)
            multiply3x3(
                inverseReferenceScreenRotation,
                currentScreenRotation,
                relativeScreenRotation
            )
            if (!rotationVectorFromMatrix(relativeScreenRotation, relativeRotationVector)) return

            val correction = TopOffGyroMath.panFromRotationVector(
                rotationVector = relativeRotationVector,
                basePanX = basePanX,
                basePanY = basePanY,
                horizontalFovDegrees = horizontalFovDegrees,
                verticalFovDegrees = verticalFovDegrees,
                zoomRatio = zoomRatio
            )
            val nextPanX = correction.first
            val nextPanY = correction.second

            synchronized(dispatchLock) {
                // stop() takes the same lock before unregistering, so no in-flight sample
                // can write a stale crop after the renderer has released realtime ownership.
                if (!isRunning) return
                if (!lastPanX.isFinite() || !lastPanY.isFinite() ||
                    kotlin.math.abs(nextPanX - lastPanX) >= POSITION_LOCK_UPDATE_EPSILON ||
                    kotlin.math.abs(nextPanY - lastPanY) >= POSITION_LOCK_UPDATE_EPSILON
                ) {
                    lastPanX = nextPanX
                    lastPanY = nextPanY
                    onCorrection(TopOffGyroCorrection(nextPanX, nextPanY, 0f))
                }
            }
        } catch (_: RuntimeException) {
            // An occasional invalid sensor matrix is ignored; the previous correction remains active.
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    fun stop() {
        synchronized(dispatchLock) { isRunning = false }
        runCatching { sensorManager.unregisterListener(this) }
        runCatching { orientationEventListener.disable() }
        sensorThread?.quitSafely()
        sensorThread = null
        hasReference = false
        lastSensorTimestampNs = 0L
    }

    /**
     * Camera Pro remaps orientation to the physical capture/display quadrant, not only
     * Display.rotation. On camera UIs that stay portrait-locked, WindowManager.rotation can
     * remain 0 while the phone is physically rotated; that silently swaps yaw/pitch axes.
     */
    private fun currentCaptureRotationDegrees(): Int {
        if (hasPhysicalOrientationSample) return physicalCaptureRotationDegrees
        @Suppress("DEPRECATION")
        val displayRotation = windowManager?.defaultDisplay?.rotation ?: Surface.ROTATION_0
        val displayDegrees = when (displayRotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        // WindowManager reports Android Display.rotation (opposite direction to
        // OrientationEventListener capture rotation). Convert to Camera Pro's capture frame.
        return DeviceOrientationMath.displayRotationToCaptureRotationDegrees(displayDegrees)
    }

    private fun screenAxes(rotation: Int): Pair<Int, Int> = when (rotation) {
        90 -> SensorManager.AXIS_Y to SensorManager.AXIS_MINUS_X
        180 -> SensorManager.AXIS_MINUS_X to SensorManager.AXIS_MINUS_Y
        270 -> SensorManager.AXIS_MINUS_Y to SensorManager.AXIS_X
        else -> SensorManager.AXIS_X to SensorManager.AXIS_Y
    }

    private fun rotationVectorFromMatrix(matrix: FloatArray, output: FloatArray): Boolean {
        if (matrix.size < 9 || output.size < 3 || (0 until 9).any { !matrix[it].isFinite() }) return false
        val trace = matrix[0] + matrix[4] + matrix[8]
        var qw: Float
        var qx: Float
        var qy: Float
        var qz: Float
        if (trace > 0f) {
            val scale = sqrt((trace + 1f).coerceAtLeast(0f)) * 2f
            if (scale <= ROTATION_EPSILON) return false
            qw = 0.25f * scale
            qx = (matrix[7] - matrix[5]) / scale
            qy = (matrix[2] - matrix[6]) / scale
            qz = (matrix[3] - matrix[1]) / scale
        } else if (matrix[0] > matrix[4] && matrix[0] > matrix[8]) {
            val scale = sqrt((1f + matrix[0] - matrix[4] - matrix[8]).coerceAtLeast(0f)) * 2f
            if (scale <= ROTATION_EPSILON) return false
            qw = (matrix[7] - matrix[5]) / scale
            qx = 0.25f * scale
            qy = (matrix[1] + matrix[3]) / scale
            qz = (matrix[2] + matrix[6]) / scale
        } else if (matrix[4] > matrix[8]) {
            val scale = sqrt((1f + matrix[4] - matrix[0] - matrix[8]).coerceAtLeast(0f)) * 2f
            if (scale <= ROTATION_EPSILON) return false
            qw = (matrix[2] - matrix[6]) / scale
            qx = (matrix[1] + matrix[3]) / scale
            qy = 0.25f * scale
            qz = (matrix[5] + matrix[7]) / scale
        } else {
            val scale = sqrt((1f + matrix[8] - matrix[0] - matrix[4]).coerceAtLeast(0f)) * 2f
            if (scale <= ROTATION_EPSILON) return false
            qw = (matrix[3] - matrix[1]) / scale
            qx = (matrix[2] + matrix[6]) / scale
            qy = (matrix[5] + matrix[7]) / scale
            qz = 0.25f * scale
        }
        val length = sqrt(qw * qw + qx * qx + qy * qy + qz * qz)
        if (!length.isFinite() || length <= ROTATION_EPSILON) return false
        val inv = 1f / length
        qw *= inv
        qx *= inv
        qy *= inv
        qz *= inv
        if (qw < 0f) {
            qw = -qw; qx = -qx; qy = -qy; qz = -qz
        }
        val vectorLength = sqrt(qx * qx + qy * qy + qz * qz)
        if (vectorLength <= ROTATION_EPSILON) {
            output[0] = 2f * qx
            output[1] = 2f * qy
            output[2] = 2f * qz
        } else {
            val angle = 2f * atan2(vectorLength, qw.coerceAtLeast(0f))
            val scale = angle / vectorLength
            output[0] = qx * scale
            output[1] = qy * scale
            output[2] = qz * scale
        }
        return output[0].isFinite() && output[1].isFinite() && output[2].isFinite()
    }

    private fun transpose3x3(input: FloatArray, output: FloatArray) {
        for (row in 0..2) for (column in 0..2) output[row * 3 + column] = input[column * 3 + row]
    }

    private fun multiply3x3(a: FloatArray, b: FloatArray, output: FloatArray) {
        for (row in 0..2) {
            for (column in 0..2) {
                var value = 0f
                for (index in 0..2) value += a[row * 3 + index] * b[index * 3 + column]
                output[row * 3 + column] = value
            }
        }
    }

    private companion object {
        const val DEFAULT_HORIZONTAL_FOV_DEGREES = 60f
        const val DEFAULT_VERTICAL_FOV_DEGREES = 45f
        const val POSITION_LOCK_SAMPLING_PERIOD_US = 5_000
        const val POSITION_LOCK_UPDATE_EPSILON = 0.000005f
        const val ROTATION_EPSILON = 1e-7f
    }
}
