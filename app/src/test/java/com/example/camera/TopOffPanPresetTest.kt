package com.example.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TopOffPanPresetTest {

    @Test
    fun importsAllTenCameraProBuiltInPresets() {
        val presets = TopOffPanPreset.builtInPresets()
        assertEquals(10, presets.size)
        assertEquals(
            listOf(
                "builtin_left_right",
                "builtin_up_down",
                "builtin_gyro_position_lock",
                "builtin_ai_subject_tracking",
                "builtin_inception_roll_360",
                "builtin_cinematic_slow_pan",
                "builtin_cinematic_tilt_reveal",
                "builtin_cinematic_diagonal_reveal",
                "builtin_cinematic_dutch_sweep",
                "builtin_cinematic_drift"
            ),
            presets.map { it.id }
        )
    }

    @Test
    fun builtInPresetTrajectoriesMatchCameraProDefinitions() {
        val presets = TopOffPanPreset.builtInPresets()
        assertEquals(
            listOf(
                "Left ↔ Right",
                "Up ↕ Down",
                "Gyro Position Lock",
                "AI Subject Tracking",
                "Inception · 360° Roll",
                "Cinematic Slow Pan",
                "Slow Tilt Reveal",
                "Diagonal Hero Reveal",
                "Dutch Angle Sweep",
                "Cinematic Drift"
            ),
            presets.map { it.name }
        )
        assertEquals(
            listOf(1_500L, 1_500L, 0L, 0L, 7_000L, 7_000L, 6_500L, 8_000L, 7_500L, 3_500L),
            presets.map { it.segmentDurationMs }
        )
        assertEquals(
            listOf(
                TopOffPanWaypoint(-0.85f, 0f, 2f),
                TopOffPanWaypoint(0f, -0.85f, 2f),
                TopOffPanWaypoint(0f, 0f, 2f),
                TopOffPanWaypoint(0f, 0f, 3f),
                TopOffPanWaypoint(0f, 0f, 2f, 0f),
                TopOffPanWaypoint(-0.72f, 0.08f, 2f),
                TopOffPanWaypoint(0.05f, 0.72f, 2f),
                TopOffPanWaypoint(-0.55f, 0.48f, 2f),
                TopOffPanWaypoint(-0.34f, 0.14f, 2f, -8f),
                TopOffPanWaypoint(-0.58f, 0.16f, 2f)
            ),
            presets.map { it.points.first() }
        )
        assertEquals(
            listOf(
                TopOffPanWaypoint(0.85f, 0f, 2f),
                TopOffPanWaypoint(0f, 0.85f, 2f),
                TopOffPanWaypoint(0f, 0f, 2f),
                TopOffPanWaypoint(0f, 0f, 3f),
                TopOffPanWaypoint(0f, 0f, 2f, 360f),
                TopOffPanWaypoint(0.72f, -0.04f, 2f),
                TopOffPanWaypoint(-0.04f, -0.68f, 2f),
                TopOffPanWaypoint(0.52f, -0.42f, 2f),
                TopOffPanWaypoint(0.34f, -0.12f, 2f, 8f),
                TopOffPanWaypoint(0.58f, 0.12f, 2f)
            ),
            presets.map { it.points.last() }
        )
        assertEquals(GyroPanMode.POSITION_LOCK, presets[2].gyroMode)
        assertTrue(presets[3].aiSubjectTracking)
    }

    @Test
    fun roundTripsCustomWaypointsAndGyroMetadata() {
        val preset = TopOffPanPreset(
            id = "custom-orbit",
            name = "Custom Orbit",
            points = listOf(
                TopOffPanWaypoint(-0.4f, 0.2f, 2.5f, -4f),
                TopOffPanWaypoint(0.6f, -0.3f, 4f, 12f)
            ),
            segmentDurationMs = 2_250L,
            gyroMode = GyroPanMode.POSITION_LOCK
        )
        val decoded = TopOffPanPresetCodec.decode(TopOffPanPresetCodec.encode(listOf(preset)))
        assertEquals(1, decoded.size)
        assertEquals(preset.id, decoded.single().id)
        assertEquals(preset.name, decoded.single().name)
        assertEquals(preset.segmentDurationMs, decoded.single().segmentDurationMs)
        assertEquals(preset.gyroMode, decoded.single().gyroMode)
        assertEquals(2, decoded.single().points.size)
        assertEquals(-0.4f, decoded.single().points[0].panX, 0.0001f)
        assertEquals(4f, decoded.single().points[1].zoomRatio, 0.0001f)
    }

    @Test
    fun normalizationBoundsUntrustedImportedValues() {
        val normalized = TopOffPanPreset(
            id = "  ",
            name = "",
            points = listOf(TopOffPanWaypoint(5f, -5f, 100f, 900f)),
            segmentDurationMs = 99_000L
        ).normalized()
        assertEquals("custom-pan", normalized.id)
        assertEquals("Custom pan", normalized.name)
        assertEquals(10_000L, normalized.segmentDurationMs)
        assertEquals(1f, normalized.points.single().panX, 0f)
        assertEquals(-1f, normalized.points.single().panY, 0f)
        assertEquals(10f, normalized.points.single().zoomRatio, 0f)
        assertEquals(360f, normalized.points.single().rollDegrees, 0f)
    }

    @Test
    fun mergesCustomPresetsWithoutDroppingBuiltIns() {
        val custom = TopOffPanPreset(
            id = "my-pan",
            name = "My Pan",
            points = listOf(TopOffPanWaypoint(0f, 0f, 2f), TopOffPanWaypoint(1f, 0f, 2f))
        )
        val merged = TopOffPanPresetCodec.mergeWithBuiltIns(listOf(custom))
        assertEquals(11, merged.size)
        assertTrue(merged.any { it.id == custom.id })
        assertTrue(merged.any { it.id == TopOffPanPreset.BUILTIN_CINEMATIC_DRIFT_ID })
    }
}
