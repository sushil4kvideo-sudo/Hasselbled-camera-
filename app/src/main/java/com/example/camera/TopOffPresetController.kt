package com.example.camera

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.HandlerThread
import android.view.Display
import android.view.Surface
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.sqrt
import kotlin.math.tan

/** Optical parameters fed into Camera Pro-style Position Lock math. */
data class TopOffGyroOptics(
    val horizontalFovDegrees: Float = 60f,
    val verticalFovDegrees: Float = 45f,
    val zoomRatio: Float = POSITION_LOCK_CROP_ZOOM,
)

/**
 * Pure, testable FOV-aware rotation math ported directly from Camera Pro's `GyroPanFilterMath`.
 */
object GyroPanFilterMath {

    data class GyroPanFieldOfView(
        val horizontalDegrees: Float,
        val verticalDegrees: Float,
    )

    fun fieldOfViewDegrees(
        activeSensorWidthMm: Float,
        activeSensorHeightMm: Float,
        sensorCoordinateAspectRatio: Float,
        focalLengthMm: Float,
        sensorOrientationDegrees: Int,
    ): GyroPanFieldOfView? {
        val width = activeSensorWidthMm.takeIf { it.isFinite() && it > 0f }?.toDouble() ?: return null
        val height = activeSensorHeightMm.takeIf { it.isFinite() && it > 0f }?.toDouble() ?: return null
        val aspect = sensorCoordinateAspectRatio.takeIf { it.isFinite() && it > 0f }?.toDouble() ?: return null
        val focalLength = focalLengthMm.takeIf { it.isFinite() && it > 0f }?.toDouble() ?: return null

        val cropWidth: Double
        val cropHeight: Double
        if (width / height > aspect) {
            cropHeight = height
            cropWidth = height * aspect
        } else {
            cropWidth = width
            cropHeight = width / aspect
        }
        val sensorHorizontalFov = Math.toDegrees(2.0 * atan(cropWidth / (2.0 * focalLength))).toFloat()
        val sensorVerticalFov = Math.toDegrees(2.0 * atan(cropHeight / (2.0 * focalLength))).toFloat()
        if (!sensorHorizontalFov.isFinite() || !sensorVerticalFov.isFinite()) return null
        return if (Math.floorMod(sensorOrientationDegrees, 180) == 90) {
            GyroPanFieldOfView(horizontalDegrees = sensorVerticalFov, verticalDegrees = sensorHorizontalFov)
        } else {
            GyroPanFieldOfView(horizontalDegrees = sensorHorizontalFov, verticalDegrees = sensorVerticalFov)
        }
    }

    /**
     * Exact Camera Pro tangent mapping from angular displacement to normalized crop pan (-1..1).
     * Available travel is (1 - 1 / zoom). At zoom=1x there is 0 travel, so Position Lock requires
     * crop zoom > 1x (default 2.5x matching Camera Pro).
     */
    fun normalizedPanForAngle(
        angleRadians: Float,
        fieldOfViewDegrees: Float,
        zoomRatio: Float,
    ): Float {
        if (!angleRadians.isFinite()) return 0f
        val safeFov = fieldOfViewDegrees.takeIf { it.isFinite() && it > 0f }
            ?.coerceIn(1f, 179f) ?: return 0f
        val zoom = zoomRatio.takeIf { it.isFinite() }?.coerceAtLeast(1f) ?: 1f
        val availableTravel = 1.0 - 1.0 / zoom.toDouble()
        if (availableTravel <= PAN_EPSILON) return 0f
        val halfFovTangent = tan(Math.toRadians(safeFov.toDouble() * 0.5))
        if (!halfFovTangent.isFinite() || halfFovTangent <= PAN_EPSILON) return 0f
        val safeAngle = angleRadians.toDouble().coerceIn(
            -PI * 0.5 + ANGLE_EPSILON,
            PI * 0.5 - ANGLE_EPSILON,
        )
        val pan = tan(safeAngle) / (halfFovTangent * availableTravel)
        return if (pan.isFinite()) pan.toFloat().coerceIn(-1f, 1f) else 0f
    }

    /** Shortest axis-angle rotation vector extracted from a row-major 3x3 matrix (no Euler gimbal coupling). */
    fun rotationVectorFromMatrix(matrix: FloatArray, output: FloatArray): Boolean {
        if (matrix.size < 9 || output.size < 3) return false
        for (i in 0 until 9) if (!matrix[i].isFinite()) return false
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
        val len = sqrt(qw * qw + qx * qx + qy * qy + qz * qz)
        if (!len.isFinite() || len <= ROTATION_EPSILON) return false
        val inv = 1f / len
        qw *= inv; qx *= inv; qy *= inv; qz *= inv
        if (qw < 0f) {
            qw = -qw; qx = -qx; qy = -qy; qz = -qz
        }
        val vLen = sqrt(qx * qx + qy * qy + qz * qz)
        if (vLen <= ROTATION_EPSILON) {
            output[0] = 2f * qx
            output[1] = 2f * qy
            output[2] = 2f * qz
        } else {
            val angle = 2f * atan2(vLen, qw.coerceAtLeast(0f))
            val scale = angle / vLen
            output[0] = qx * scale
            output[1] = qy * scale
            output[2] = qz * scale
        }
        return output[0].isFinite() && output[1].isFinite() && output[2].isFinite()
    }

    private const val ROTATION_EPSILON = 1e-7f
    private const val PAN_EPSILON = 1e-7
    private const val ANGLE_EPSILON = 1e-5
}

const val POSITION_LOCK_CROP_ZOOM = 2.5f

/**
 * Drives Top-Off Zoom Gyro Position Lock matching Camera Pro's exact `GyroPanPresetController`:
 * - Uses `TYPE_GAME_ROTATION_VECTOR` (fallback `TYPE_ROTATION_VECTOR`) on a dedicated `HandlerThread`
 * - Samples at 200Hz (`5_000us`) with zero batching latency
 * - Remaps BOTH reference and live rotation matrices into the current display frame via `DisplayManager`
 * - Extracts shortest axis-angle rotation vector (no Euler gimbal coupling)
 * - Maps angles via FOV-aware tangent projection `tan(angle) / (tan(fov / 2) * (1 - 1 / zoom))`
 */
class TopOffPresetController(private val context: Context) {

    private val appContext = context.applicationContext
    private val sensorManager = appContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val displayManager = appContext.getSystemService(DisplayManager::class.java)

    private var sensorThread: HandlerThread? = null
    private var sensorListener: SensorEventListener? = null
    private var activePresetId: String? = null

    @Volatile private var horizontalFovDeg: Float = DEFAULT_HORIZONTAL_FOV_DEGREES
    @Volatile private var verticalFovDeg: Float = DEFAULT_VERTICAL_FOV_DEGREES
    @Volatile private var lockZoomRatio: Float = POSITION_LOCK_CROP_ZOOM

    fun currentPresetId(): String? = activePresetId

    /** Update FOV / crop zoom live without re-anchoring the reference pose. */
    fun updateOptics(optics: TopOffGyroOptics) {
        horizontalFovDeg = optics.horizontalFovDegrees.takeIf { it.isFinite() && it > 0f }?.coerceIn(1f, 179f)
            ?: DEFAULT_HORIZONTAL_FOV_DEGREES
        verticalFovDeg = optics.verticalFovDegrees.takeIf { it.isFinite() && it > 0f }?.coerceIn(1f, 179f)
            ?: DEFAULT_VERTICAL_FOV_DEGREES
        lockZoomRatio = optics.zoomRatio.takeIf { it.isFinite() }?.coerceIn(1f, 20f) ?: POSITION_LOCK_CROP_ZOOM
    }

    /**
     * Starts Camera Pro-style Position Lock immediately, returning `true` if a rotation sensor
     * was registered successfully.
     */
    fun startPositionLock(
        presetId: String = TopOffPanPreset.BUILTIN_GYRO_POSITION_LOCK_ID,
        basePanX: Float = 0f,
        basePanY: Float = 0f,
        optics: TopOffGyroOptics = TopOffGyroOptics(),
        onCorrection: (panX: Float, panY: Float, zoomRatio: Float, rollDegrees: Float) -> Unit,
    ): Boolean {
        stop()
        val sm = sensorManager ?: return false
        val sensor = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            ?: return false

        updateOptics(optics)
        val anchorPanX = basePanX.takeIf { it.isFinite() }?.coerceIn(-1f, 1f) ?: 0f
        val anchorPanY = basePanY.takeIf { it.isFinite() }?.coerceIn(-1f, 1f) ?: 0f

        val deviceRotation = FloatArray(9)
        val referenceRotation = FloatArray(9)
        val referenceScreenRotation = FloatArray(9)
        val inverseReferenceScreenRotation = FloatArray(9)
        val relativeScreenRotation = FloatArray(9)
        val screenRotation = FloatArray(9)
        val relativeRotationVector = FloatArray(3)
        var hasReference = false
        var lastPanX = anchorPanX
        var lastPanY = anchorPanY
        var lastRollDegrees = 0f

        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                if (event.sensor.type != Sensor.TYPE_GAME_ROTATION_VECTOR &&
                    event.sensor.type != Sensor.TYPE_ROTATION_VECTOR
                ) return
                if (event.values.size < 3) return
                try {
                    SensorManager.getRotationMatrixFromVector(deviceRotation, event.values)
                    if (!hasReference) {
                        deviceRotation.copyInto(referenceRotation)
                        hasReference = true
                        onCorrection(anchorPanX, anchorPanY, lockZoomRatio, 0f)
                        return
                    }
                    val rot = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
                    val (axisX, axisY) = when (rot) {
                        Surface.ROTATION_90 -> SensorManager.AXIS_Y to SensorManager.AXIS_MINUS_X
                        Surface.ROTATION_180 -> SensorManager.AXIS_MINUS_X to SensorManager.AXIS_MINUS_Y
                        Surface.ROTATION_270 -> SensorManager.AXIS_MINUS_Y to SensorManager.AXIS_X
                        else -> SensorManager.AXIS_X to SensorManager.AXIS_Y
                    }
                    if (!SensorManager.remapCoordinateSystem(deviceRotation, axisX, axisY, screenRotation)) return
                    if (!SensorManager.remapCoordinateSystem(referenceRotation, axisX, axisY, referenceScreenRotation)) return

                    transpose3x3(referenceScreenRotation, inverseReferenceScreenRotation)
                    multiply3x3(inverseReferenceScreenRotation, screenRotation, relativeScreenRotation)

                    if (!GyroPanFilterMath.rotationVectorFromMatrix(relativeScreenRotation, relativeRotationVector)) return

                    // Exact Camera Pro axis sign conventions (no dead-zone for sub-pixel Position Lock).
                    val verticalAngle = -relativeRotationVector[0]
                    val horizontalAngle = relativeRotationVector[1]
                    val currentZoom = lockZoomRatio

                    val nextPanX = (
                        anchorPanX + GyroPanFilterMath.normalizedPanForAngle(
                            angleRadians = horizontalAngle,
                            fieldOfViewDegrees = horizontalFovDeg,
                            zoomRatio = currentZoom,
                        )
                    ).coerceIn(-1f, 1f)
                    val nextPanY = (
                        anchorPanY + GyroPanFilterMath.normalizedPanForAngle(
                            angleRadians = verticalAngle,
                            fieldOfViewDegrees = verticalFovDeg,
                            zoomRatio = currentZoom,
                        )
                    ).coerceIn(-1f, 1f)

                    val rollAngleDegrees = -Math.toDegrees(relativeRotationVector[2].toDouble()).toFloat()

                    if (abs(nextPanX - lastPanX) >= POSITION_LOCK_UPDATE_EPSILON ||
                        abs(nextPanY - lastPanY) >= POSITION_LOCK_UPDATE_EPSILON ||
                        abs(rollAngleDegrees - lastRollDegrees) >= POSITION_LOCK_ROLL_EPSILON_DEG
                    ) {
                        lastPanX = nextPanX
                        lastPanY = nextPanY
                        lastRollDegrees = rollAngleDegrees
                        onCorrection(nextPanX, nextPanY, currentZoom, rollAngleDegrees)
                    }
                } catch (_: Exception) {
                    // Ignore rare malformed sensor matrix frames safely
                }
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }

        val thread = HandlerThread("GyroPanSensor-POSITION_LOCK").apply { start() }
        val registered = runCatching {
            sm.registerListener(
                listener,
                sensor,
                POSITION_LOCK_SAMPLING_PERIOD_US,
                0,
                Handler(thread.looper),
            )
        }.getOrDefault(false)

        if (!registered) {
            thread.quitSafely()
            return false
        }
        sensorThread = thread
        sensorListener = listener
        activePresetId = presetId
        return true
    }

    fun stop() {
        val sm = sensorManager
        sensorListener?.let { listener ->
            runCatching { sm?.unregisterListener(listener) }
        }
        sensorListener = null
        sensorThread?.quitSafely()
        sensorThread = null
        activePresetId = null
    }

    private fun transpose3x3(input: FloatArray, output: FloatArray) {
        for (row in 0..2) {
            for (col in 0..2) output[row * 3 + col] = input[col * 3 + row]
        }
    }

    private fun multiply3x3(a: FloatArray, b: FloatArray, output: FloatArray) {
        for (row in 0..2) {
            for (col in 0..2) {
                var sum = 0f
                for (k in 0..2) sum += a[row * 3 + k] * b[k * 3 + col]
                output[row * 3 + col] = sum
            }
        }
    }

    private companion object {
        const val DEFAULT_HORIZONTAL_FOV_DEGREES = 60f
        const val DEFAULT_VERTICAL_FOV_DEGREES = 45f
        const val POSITION_LOCK_SAMPLING_PERIOD_US = 5_000
        const val POSITION_LOCK_UPDATE_EPSILON = 0.000005f
        const val POSITION_LOCK_ROLL_EPSILON_DEG = 0.02f
    }
}
