package com.example.camera

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** Gyroscope-driven pan behaviour available from the Top-Off preset picker. */
enum class GyroPanMode(val description: String) {
    POSITION_LOCK("Compensates phone yaw and pitch to keep framing fixed."),
}

/** A pan waypoint in viewfinder-normalized coordinates (-1..1) and crop magnification. */
data class TopOffPanWaypoint(
    val panX: Float,
    val panY: Float,
    val zoomRatio: Float,
    val rollDegrees: Float = 0f,
) {
    fun normalized(): TopOffPanWaypoint = copy(
        panX = panX.takeIf { it.isFinite() }?.coerceIn(-1f, 1f) ?: 0f,
        panY = panY.takeIf { it.isFinite() }?.coerceIn(-1f, 1f) ?: 0f,
        zoomRatio = zoomRatio.takeIf { it.isFinite() }?.coerceIn(1f, TopOffPanPreset.MAX_ZOOM_RATIO) ?: 2f,
        rollDegrees = rollDegrees.takeIf { it.isFinite() }?.coerceIn(-360f, 360f) ?: 0f,
    )
}

/**
 * A Top-Off Zoom pan path matching Camera Pro's exact preset schema.
 * [segmentDurationMs] is the travel time from each waypoint to the next; 0 jumps immediately.
 */
data class TopOffPanPreset(
    val id: String,
    val name: String,
    val points: List<TopOffPanWaypoint>,
    val segmentDurationMs: Long = 1_000L,
    val gyroMode: GyroPanMode? = null,
    val aiSubjectTracking: Boolean = false,
) {
    fun normalized(): TopOffPanPreset = copy(
        id = id.trim().ifBlank { "custom-pan" }.take(80),
        name = name.trim().ifBlank { "Custom pan" }.take(48),
        points = points.take(MAX_POINTS).map { it.normalized() },
        segmentDurationMs = segmentDurationMs.coerceIn(0L, 10_000L),
    )

    companion object {
        const val MAX_POINTS = 32
        const val MAX_ZOOM_RATIO = 10f
        const val BUILTIN_LEFT_RIGHT_ID = "builtin_left_right"
        const val BUILTIN_UP_DOWN_ID = "builtin_up_down"
        const val BUILTIN_GYRO_POSITION_LOCK_ID = "builtin_gyro_position_lock"
        const val BUILTIN_INCEPTION_ROLL_ID = "builtin_inception_roll_360"
        const val BUILTIN_CINEMATIC_PAN_ID = "builtin_cinematic_slow_pan"
        const val BUILTIN_CINEMATIC_TILT_ID = "builtin_cinematic_tilt_reveal"
        const val BUILTIN_CINEMATIC_DIAGONAL_ID = "builtin_cinematic_diagonal_reveal"
        const val BUILTIN_CINEMATIC_DUTCH_ID = "builtin_cinematic_dutch_sweep"
        const val BUILTIN_CINEMATIC_DRIFT_ID = "builtin_cinematic_drift"

        fun builtInPresets(): List<TopOffPanPreset> = listOf(
            TopOffPanPreset(
                id = BUILTIN_LEFT_RIGHT_ID,
                name = "Left ↔ Right",
                points = listOf(
                    TopOffPanWaypoint(-0.85f, 0f, 2f),
                    TopOffPanWaypoint(0.85f, 0f, 2f),
                ),
                segmentDurationMs = 1_500L,
            ),
            TopOffPanPreset(
                id = BUILTIN_UP_DOWN_ID,
                name = "Up ↕ Down",
                points = listOf(
                    TopOffPanWaypoint(0f, -0.85f, 2f),
                    TopOffPanWaypoint(0f, 0.85f, 2f),
                ),
                segmentDurationMs = 1_500L,
            ),
            TopOffPanPreset(
                id = BUILTIN_GYRO_POSITION_LOCK_ID,
                name = "Gyro Position Lock",
                points = listOf(
                    TopOffPanWaypoint(0f, 0f, 2f),
                    TopOffPanWaypoint(0f, 0f, 2f),
                ),
                segmentDurationMs = 0L,
                gyroMode = GyroPanMode.POSITION_LOCK,
            ),
            TopOffPanPreset(
                id = BUILTIN_INCEPTION_ROLL_ID,
                name = "Inception · 360° Roll",
                points = listOf(
                    TopOffPanWaypoint(0f, 0f, 2f, rollDegrees = 0f),
                    TopOffPanWaypoint(0f, 0f, 2f, rollDegrees = 360f),
                ),
                segmentDurationMs = 7_000L,
            ),
            TopOffPanPreset(
                id = BUILTIN_CINEMATIC_PAN_ID,
                name = "Cinematic Slow Pan",
                points = listOf(
                    TopOffPanWaypoint(-0.72f, 0.08f, 2f),
                    TopOffPanWaypoint(0.72f, -0.04f, 2f),
                ),
                segmentDurationMs = 7_000L,
            ),
            TopOffPanPreset(
                id = BUILTIN_CINEMATIC_TILT_ID,
                name = "Slow Tilt Reveal",
                points = listOf(
                    TopOffPanWaypoint(0.05f, 0.72f, 2f),
                    TopOffPanWaypoint(-0.04f, -0.68f, 2f),
                ),
                segmentDurationMs = 6_500L,
            ),
            TopOffPanPreset(
                id = BUILTIN_CINEMATIC_DIAGONAL_ID,
                name = "Diagonal Hero Reveal",
                points = listOf(
                    TopOffPanWaypoint(-0.55f, 0.48f, 2f),
                    TopOffPanWaypoint(0.52f, -0.42f, 2f),
                ),
                segmentDurationMs = 8_000L,
            ),
            TopOffPanPreset(
                id = BUILTIN_CINEMATIC_DUTCH_ID,
                name = "Dutch Angle Sweep",
                points = listOf(
                    TopOffPanWaypoint(-0.34f, 0.14f, 2f, rollDegrees = -8f),
                    TopOffPanWaypoint(0.34f, -0.12f, 2f, rollDegrees = 8f),
                ),
                segmentDurationMs = 7_500L,
            ),
            TopOffPanPreset(
                id = BUILTIN_CINEMATIC_DRIFT_ID,
                name = "Cinematic Drift",
                points = listOf(
                    TopOffPanWaypoint(-0.58f, 0.16f, 2f),
                    TopOffPanWaypoint(0f, -0.12f, 2f),
                    TopOffPanWaypoint(0.58f, 0.12f, 2f),
                ),
                segmentDurationMs = 3_500L,
            ),
        )
    }
}

object TopOffPanPresetCodec {
    fun encode(presets: List<TopOffPanPreset>): String {
        val array = JSONArray()
        presets.take(64).forEach { item ->
            val preset = item.normalized()
            val points = JSONArray()
            preset.points.forEach { point ->
                points.put(
                    JSONObject()
                        .put("panX", point.panX.toDouble())
                        .put("panY", point.panY.toDouble())
                        .put("zoomRatio", point.zoomRatio.toDouble())
                        .put("rollDegrees", point.rollDegrees.toDouble())
                )
            }
            array.put(
                JSONObject()
                    .put("id", preset.id)
                    .put("name", preset.name)
                    .put("segmentDurationMs", preset.segmentDurationMs)
                    .put("gyroMode", preset.gyroMode?.name ?: JSONObject.NULL)
                    .put("aiSubjectTracking", preset.aiSubjectTracking)
                    .put("points", points)
            )
        }
        return array.toString()
    }

    fun decode(value: String?): List<TopOffPanPreset> {
        if (value.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(value)
            buildList {
                for (index in 0 until array.length().coerceAtMost(64)) {
                    val item = array.optJSONObject(index) ?: continue
                    val presetId = item.optString("id", "custom-$index")
                    if (presetId == "builtin_gyro_anti_shake" ||
                        item.optString("gyroMode", "").equals("ANTI_SHAKE", ignoreCase = true)
                    ) continue
                    val pointsJson = item.optJSONArray("points") ?: JSONArray()
                    val points = buildList {
                        for (pointIndex in 0 until pointsJson.length().coerceAtMost(TopOffPanPreset.MAX_POINTS)) {
                            val point = pointsJson.optJSONObject(pointIndex) ?: continue
                            add(
                                TopOffPanWaypoint(
                                    panX = point.optDouble("panX", 0.0).toFloat(),
                                    panY = point.optDouble("panY", 0.0).toFloat(),
                                    zoomRatio = point.optDouble("zoomRatio", 2.0).toFloat(),
                                    rollDegrees = point.optDouble("rollDegrees", 0.0).toFloat(),
                                ).normalized()
                            )
                        }
                    }
                    val gyroMode = runCatching {
                        GyroPanMode.valueOf(item.optString("gyroMode", ""))
                    }.getOrNull()
                    if (points.size < 2 && gyroMode == null) continue
                    val safePoints = if (points.size >= 2) points else listOf(
                        TopOffPanWaypoint(0f, 0f, 2f),
                        TopOffPanWaypoint(0f, 0f, 2f),
                    )
                    add(
                        TopOffPanPreset(
                            id = presetId,
                            name = item.optString("name", "Custom pan"),
                            points = safePoints,
                            segmentDurationMs = item.optLong("segmentDurationMs", 1_000L),
                            gyroMode = gyroMode,
                            aiSubjectTracking = item.optBoolean("aiSubjectTracking", false),
                        ).normalized()
                    )
                }
            }.distinctBy { it.id }
        }.getOrDefault(emptyList())
    }
}

/**
 * Pure, testable Top-Off Zoom crop, roll, joystick, and preset interpolation math.
 * Ported directly from Camera Pro's `resolveRealtimeVideoZoomCropRect` and
 * `resolveTopOffZoomRollMvpMatrix`.
 */
object TopOffZoomMath {

    data class CropRect(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
    )

    data class RollParams(
        val cosAngle: Float,
        val sinAngle: Float,
        val coverScale: Float,
    )

    data class SampledPresetFrame(
        val panX: Float,
        val panY: Float,
        val zoomRatio: Float,
        val rollDegrees: Float,
        val completed: Boolean,
    )

    /**
     * Exact Camera Pro `resolveRealtimeVideoZoomCropRect` algorithm in output-quad coordinates.
     */
    fun resolveCropRect(
        sourceLeft: Float = 0f,
        sourceTop: Float = 0f,
        sourceRight: Float = 1f,
        sourceBottom: Float = 1f,
        zoomRatio: Float,
        panX: Float = 0f,
        panY: Float = 0f,
    ): CropRect {
        val zoom = zoomRatio.takeIf { it.isFinite() }?.coerceIn(1f, 20f) ?: 1f
        if (zoom <= 1.001f) return CropRect(sourceLeft, sourceTop, sourceRight, sourceBottom)

        val sourceWidth = (sourceRight - sourceLeft).coerceAtLeast(0f)
        val sourceHeight = (sourceBottom - sourceTop).coerceAtLeast(0f)
        if (sourceWidth <= 0f || sourceHeight <= 0f) {
            return CropRect(sourceLeft, sourceTop, sourceRight, sourceBottom)
        }

        val cropWidth = (sourceWidth / zoom).coerceAtLeast(0f)
        val cropHeight = (sourceHeight / zoom).coerceAtLeast(0f)
        val travelX = (sourceWidth - cropWidth).coerceAtLeast(0f)
        val travelY = (sourceHeight - cropHeight).coerceAtLeast(0f)
        val safePanX = panX.takeIf { it.isFinite() }?.coerceIn(-1f, 1f) ?: 0f
        val safePanY = panY.takeIf { it.isFinite() }?.coerceIn(-1f, 1f) ?: 0f

        val left = (sourceLeft + travelX * (0.5f + 0.5f * safePanX))
            .coerceIn(sourceLeft, sourceRight - cropWidth)
        val top = (sourceTop + travelY * (0.5f + 0.5f * safePanY))
            .coerceIn(sourceTop, sourceBottom - cropHeight)
        return CropRect(
            left = left,
            top = top,
            right = (left + cropWidth).coerceIn(sourceLeft, sourceRight),
            bottom = (top + cropHeight).coerceIn(sourceTop, sourceBottom),
        )
    }

    /**
     * Exact Camera Pro aspect-preserving roll rotation scale so no black corners ever appear
     * when rolling the cropped video frame.
     */
    fun resolveRollParams(rollDegrees: Float, aspect: Float): RollParams {
        val safeRoll = rollDegrees.takeIf { it.isFinite() } ?: 0f
        val angleRad = Math.toRadians(safeRoll.toDouble())
        if (abs(angleRad) < 0.0001) return RollParams(1f, 0f, 1f)
        val safeAspect = aspect.takeIf { it.isFinite() }?.coerceIn(0.1f, 10f) ?: 1f
        val c = cos(angleRad).toFloat()
        val s = sin(angleRad).toFloat()
        val coverScale = maxOf(
            abs(c) + abs(s) / safeAspect,
            abs(s) * safeAspect + abs(c),
        ).coerceAtLeast(1f)
        return RollParams(cosAngle = c, sinAngle = s, coverScale = coverScale)
    }

    /** Smoothly samples a preset waypoint path at [elapsedMs]. */
    fun samplePresetFrame(preset: TopOffPanPreset, elapsedMs: Long, loop: Boolean = false): SampledPresetFrame {
        val pts = preset.points
        if (pts.isEmpty()) return SampledPresetFrame(0f, 0f, 1f, 0f, completed = true)
        if (pts.size == 1) {
            val p = pts.first().normalized()
            return SampledPresetFrame(p.panX, p.panY, p.zoomRatio, p.rollDegrees, completed = true)
        }
        val segmentCount = pts.size - 1
        val segMs = preset.segmentDurationMs.coerceIn(0L, 10_000L)
        if (segMs == 0L) {
            val last = pts.last().normalized()
            return SampledPresetFrame(last.panX, last.panY, last.zoomRatio, last.rollDegrees, completed = true)
        }
        val totalMs = segmentCount * segMs
        if (!loop && elapsedMs >= totalMs) {
            val last = pts.last().normalized()
            return SampledPresetFrame(last.panX, last.panY, last.zoomRatio, last.rollDegrees, completed = true)
        }
        val tGlobal = if (loop && totalMs > 0L) {
            val cycle = (elapsedMs % (totalMs * 2L)).coerceAtLeast(0L)
            if (cycle <= totalMs) cycle else (totalMs * 2L - cycle)
        } else {
            elapsedMs.coerceIn(0L, totalMs)
        }
        val segIdx = (tGlobal / segMs).toInt().coerceIn(0, segmentCount - 1)
        val rawT = ((tGlobal - segIdx * segMs).toFloat() / segMs.toFloat()).coerceIn(0f, 1f)
        // Smooth ease-in-out cubic matching Camera Pro's cinematic pan feel
        val eased = rawT * rawT * (3f - 2f * rawT)
        val a = pts[segIdx].normalized()
        val b = pts[segIdx + 1].normalized()
        return SampledPresetFrame(
            panX = a.panX + (b.panX - a.panX) * eased,
            panY = a.panY + (b.panY - a.panY) * eased,
            zoomRatio = a.zoomRatio + (b.zoomRatio - a.zoomRatio) * eased,
            rollDegrees = a.rollDegrees + (b.rollDegrees - a.rollDegrees) * eased,
            completed = false,
        )
    }

    /** Integrates normalized joystick deflection [-1..1] into clamped pan coordinates. */
    fun stepJoystickPan(
        currentPanX: Float,
        currentPanY: Float,
        stickX: Float,
        stickY: Float,
        dtSeconds: Float,
        speed: Float,
    ): Pair<Float, Float> {
        val safeDt = dtSeconds.coerceIn(0f, 0.2f)
        val safeSpeed = speed.coerceIn(0.2f, 3.0f)
        val sx = stickX.takeIf { it.isFinite() }?.coerceIn(-1f, 1f) ?: 0f
        val sy = stickY.takeIf { it.isFinite() }?.coerceIn(-1f, 1f) ?: 0f
        val rate = 1.4f * safeSpeed
        val nx = (currentPanX + sx * rate * safeDt).coerceIn(-1f, 1f)
        val ny = (currentPanY + sy * rate * safeDt).coerceIn(-1f, 1f)
        return nx to ny
    }

    /**
     * Converts raw Compose joystick deflection [-1..1] (where Y < 0 is thumb UP) into a smooth
     * frame-rate-independent pan delta in Top-Off crop coordinates (where panY = -1 is TOP of frame).
     * Applies radial dead-zone remapping and a progressive curve for fine center control and
     * fluid high-speed panning toward the rim.
     */
    fun computeJoystickStep(
        rawStickX: Float,
        rawStickY: Float,
        dtSeconds: Float,
        speedMultiplier: Float,
        deadZone: Float = 0.04f,
    ): Pair<Float, Float> {
        val sx = rawStickX.takeIf { it.isFinite() }?.coerceIn(-1f, 1f) ?: 0f
        val sy = rawStickY.takeIf { it.isFinite() }?.coerceIn(-1f, 1f) ?: 0f
        val mag = kotlin.math.hypot(sx.toDouble(), sy.toDouble()).toFloat()
        if (mag <= deadZone || mag <= 1e-5f) return 0f to 0f
        val safeDt = dtSeconds.takeIf { it.isFinite() }?.coerceIn(0f, 0.05f) ?: 0f
        val safeSpeed = speedMultiplier.takeIf { it.isFinite() }?.coerceIn(0.25f, 4f) ?: 1f
        val remapped = ((mag.coerceAtMost(1f) - deadZone) / (1f - deadZone)).coerceIn(0f, 1f)
        // Blend linear precision with quadratic acceleration for silky control at every deflection.
        val curved = 0.30f * remapped + 0.70f * remapped * remapped
        val maxPanPerSec = 0.72f * safeSpeed
        val scale = (curved * maxPanPerSec * safeDt) / mag
        // Do NOT invert Y: in TopOffZoomMath.resolveCropRect & GL YUV quads, panY = -1 is TOP (outputUv.y = 0).
        return (sx * scale) to (sy * scale)
    }
}
