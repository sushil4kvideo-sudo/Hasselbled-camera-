package com.example.camera

import kotlin.math.abs

/**
 * Pure, JVM-testable helper that maps raw [android.view.OrientationEventListener] sensor
 * angles (0..359 or -1 for unknown/flat) into Android `Display.rotation` degrees
 * (`0`, `90`, `180`, `270`) with symmetric hysteresis around the 45° diagonals.
 *
 * Android `OrientationEventListener` convention:
 * - `0°`   -> upright portrait                -> `Display.ROTATION_0`   (`0°`)
 * - `90°`  -> left edge on top (rotated CW)   -> `Display.ROTATION_270` (`270°`)
 * - `180°` -> upside-down portrait            -> `Display.ROTATION_180` (`180°`)
 * - `270°` -> right edge on top (rotated CCW) -> `Display.ROTATION_90`  (`90°`)
 */
object DeviceOrientationMath {
    const val ORIENTATION_UNKNOWN = -1
    const val DEFAULT_HYSTERESIS_DEG = 15

    fun sensorAngleToDisplayRotationDegrees(
        sensorAngleDeg: Int,
        previousDisplayRotDeg: Int,
        hysteresisDeg: Int = DEFAULT_HYSTERESIS_DEG
    ): Int {
        val prevDisplay = normalizeQuarterTurn(previousDisplayRotDeg)
        if (sensorAngleDeg == ORIENTATION_UNKNOWN || sensorAngleDeg < 0) {
            return prevDisplay
        }
        val angle = ((sensorAngleDeg % 360) + 360) % 360
        val safeHyst = hysteresisDeg.coerceIn(0, 30)

        // Stay on the previous bucket until the device tilts past (45 + hysteresis) degrees away.
        val prevSensorCenter = (360 - prevDisplay) % 360
        if (shortestAngularDistanceDeg(angle, prevSensorCenter) <= 45 + safeHyst) {
            return prevDisplay
        }

        val bucketSensorDeg = when {
            angle >= 315 || angle < 45 -> 0
            angle in 45 until 135 -> 90
            angle in 135 until 225 -> 180
            else -> 270
        }
        return (360 - bucketSensorDeg) % 360
    }

    /**
     * Camera Pro's capture-frame bucket used by its gyro controllers.
     *
     * Unlike Android Display.rotation, this intentionally preserves the raw
     * OrientationEventListener direction: sensor 90° -> capture 90°, 270° -> 270°.
     * Gyro sensor axes are remapped in this capture frame before extracting pitch/yaw.
     */
    fun sensorAngleToCaptureRotationDegrees(
        sensorAngleDeg: Int,
        previousCaptureRotDeg: Int,
        hysteresisDeg: Int = DEFAULT_HYSTERESIS_DEG
    ): Int {
        val previous = normalizeQuarterTurn(previousCaptureRotDeg)
        if (sensorAngleDeg == ORIENTATION_UNKNOWN || sensorAngleDeg < 0) return previous
        val angle = ((sensorAngleDeg % 360) + 360) % 360
        val safeHyst = hysteresisDeg.coerceIn(0, 30)
        if (shortestAngularDistanceDeg(angle, previous) <= 45 + safeHyst) return previous
        return when {
            angle >= 315 || angle < 45 -> 0
            angle in 45 until 135 -> 90
            angle in 135 until 225 -> 180
            else -> 270
        }
    }

    fun displayRotationToCaptureRotationDegrees(displayRotationDegrees: Int): Int =
        Math.floorMod(360 - normalizeQuarterTurn(displayRotationDegrees), 360)

    fun normalizeQuarterTurn(degrees: Int): Int {
        val norm = ((degrees % 360) + 360) % 360
        return when {
            norm >= 315 || norm < 45 -> 0
            norm in 45 until 135 -> 90
            norm in 135 until 225 -> 180
            else -> 270
        }
    }

    fun shortestAngularDistanceDeg(aDeg: Int, bDeg: Int): Int {
        val diff = abs(((aDeg - bDeg) % 360 + 540) % 360 - 180)
        return diff
    }
}
