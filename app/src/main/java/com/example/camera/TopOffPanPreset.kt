package com.example.camera

import org.json.JSONArray
import org.json.JSONObject

/** Gyroscope-driven pan behaviours available from the Top-Off preset picker. */
enum class GyroPanMode(val description: String) {
    POSITION_LOCK("Compensates phone yaw and pitch to keep framing fixed."),
    ANTI_SHAKE("Rejects quick hand tremors while allowing slow intentional movement.")
}

/** A pan waypoint in viewfinder-normalized coordinates and its requested crop magnification. */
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
 * A user-defined Top-Off pan path. segmentDurationMs is the travel time from each
 * waypoint to the next; zero means jump immediately to the next waypoint.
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
        const val BUILTIN_AI_SUBJECT_TRACKING_ID = "builtin_ai_subject_tracking"
        const val BUILTIN_INCEPTION_ROLL_ID = "builtin_inception_roll_360"
        const val BUILTIN_CINEMATIC_PAN_ID = "builtin_cinematic_slow_pan"
        const val BUILTIN_CINEMATIC_TILT_ID = "builtin_cinematic_tilt_reveal"
        const val BUILTIN_CINEMATIC_DIAGONAL_ID = "builtin_cinematic_diagonal_reveal"
        const val BUILTIN_CINEMATIC_DUTCH_ID = "builtin_cinematic_dutch_sweep"
        const val BUILTIN_CINEMATIC_DRIFT_ID = "builtin_cinematic_drift"

        private fun gyroPreset(id: String, name: String, mode: GyroPanMode) = TopOffPanPreset(
            id = id,
            name = name,
            points = listOf(TopOffPanWaypoint(0f, 0f, 2f), TopOffPanWaypoint(0f, 0f, 2f)),
            segmentDurationMs = 0L,
            gyroMode = mode,
        )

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
            gyroPreset(BUILTIN_GYRO_POSITION_LOCK_ID, "Gyro Position Lock", GyroPanMode.POSITION_LOCK),
            TopOffPanPreset(
                id = BUILTIN_AI_SUBJECT_TRACKING_ID,
                name = "AI Subject Tracking",
                points = listOf(
                    TopOffPanWaypoint(0f, 0f, 3f),
                    TopOffPanWaypoint(0f, 0f, 3f),
                ),
                segmentDurationMs = 0L,
                aiSubjectTracking = true,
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

/** Bounded JSON codec for persisted Top-Off presets. */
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
                    // Ignore legacy removed presets from older Camera Pro packages.
                    if (presetId == "builtin_gyro_anti_shake" ||
                        item.optString("gyroMode", "").equals("ANTI_SHAKE", ignoreCase = true)
                    ) continue
                    if (presetId in setOf(
                            "builtin_gyro_horizon_lock",
                            "builtin_gyro_smooth_follow",
                            "builtin_gyro_axis_balance",
                        )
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

    fun mergeWithBuiltIns(custom: List<TopOffPanPreset>): List<TopOffPanPreset> {
        val builtIns = TopOffPanPreset.builtInPresets()
        val byId = custom.map { it.normalized() }.associateBy { it.id }
        return builtIns.map { byId[it.id] ?: it } +
            custom.map { it.normalized() }.filter { candidate -> builtIns.none { it.id == candidate.id } }
    }
}
