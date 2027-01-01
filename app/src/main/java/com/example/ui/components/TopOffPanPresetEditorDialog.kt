package com.example.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.camera.GyroPanMode
import com.example.camera.TopOffPanPreset
import com.example.camera.TopOffPanWaypoint
import com.example.ui.theme.AccentOrange
import com.example.ui.theme.InterFontFamily
import com.example.ui.theme.PrimaryWhite
import com.example.ui.theme.SubtleWhite
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

/**
 * Full Camera Pro-style Top-Off Zoom & Pan Preset Editor dialog
 * (ported directly from Camera Pro's `TopOffPanPresetSettings.kt`).
 *
 * Includes:
 * - Joystick speed slider (0.25× – 4.00×)
 * - Show control latency toggle + live ms readout
 * - Gyro Position Lock info
 * - Interactive sensor-aspect waypoint canvas (tap to add up to 32 points)
 * - Per-point crop zoom (1× – 10×), roll (-360° – 360°), and remove point
 * - Segment duration slider (0 – 10,000 ms; 0 jumps instantly)
 * - Save / Update / New / Edit / Delete custom presets persisted to DataStore
 */
@Composable
fun TopOffPanPresetEditorDialog(
    joystickSpeed: Float,
    showLatency: Boolean,
    latencyMs: Float,
    savedPresets: List<TopOffPanPreset>,
    onJoystickSpeedChange: (Float) -> Unit,
    onShowLatencyChange: (Boolean) -> Unit,
    onSavePreset: (TopOffPanPreset) -> Unit,
    onDeletePreset: (String) -> Unit,
    onDismiss: () -> Unit,
    activeArrayWidth: Int = 4000,
    activeArrayHeight: Int = 3000,
    sensorOrientationDegrees: Int = 90,
    initialEditingPresetId: String? = null,
) {
    val initialPreset = remember(initialEditingPresetId, savedPresets) {
        initialEditingPresetId?.let { id -> savedPresets.firstOrNull { it.id == id } }
    }
    var speedUi by remember(joystickSpeed) { mutableFloatStateOf(joystickSpeed.coerceIn(0.25f, 4f)) }
    var presetName by remember(initialPreset?.id) { mutableStateOf(initialPreset?.name.orEmpty()) }
    var points by remember(initialPreset?.id) { mutableStateOf(initialPreset?.points.orEmpty()) }
    var selectedPointIndex by remember(initialPreset?.id) {
        mutableIntStateOf(if (initialPreset?.points?.isNotEmpty() == true) 0 else -1)
    }
    var segmentDurationMs by remember(initialPreset?.id) {
        mutableFloatStateOf(initialPreset?.segmentDurationMs?.toFloat() ?: 1_500f)
    }
    var editingPresetId by remember(initialPreset?.id) { mutableStateOf(initialPreset?.id) }

    val sensorWidth = activeArrayWidth.takeIf { it > 0 } ?: 4_000
    val sensorHeight = activeArrayHeight.takeIf { it > 0 } ?: 3_000
    val axesSwapped = Math.floorMod(sensorOrientationDegrees, 180) == 90
    val displayWidth = if (axesSwapped) sensorHeight else sensorWidth
    val displayHeight = if (axesSwapped) sensorWidth else sensorHeight
    val displayAspect = (displayWidth.toFloat() / displayHeight.toFloat()).coerceIn(0.55f, 1.85f)

    fun updateSelectedPoint(transform: (TopOffPanWaypoint) -> TopOffPanWaypoint) {
        val index = selectedPointIndex
        if (index !in points.indices) return
        points = points.toMutableList().also { list ->
            list[index] = transform(list[index]).normalized()
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 24.dp)
                .heightIn(max = 760.dp)
                .testTag("top_off_preset_editor_dialog"),
            shape = RoundedCornerShape(24.dp),
            color = Color(0xFF14161A),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 14.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "Top Off Zoom & Presets",
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 18.sp,
                        color = PrimaryWhite,
                    )
                    IconButton(onClick = onDismiss, modifier = Modifier.testTag("top_off_editor_close")) {
                        Icon(Icons.Filled.Close, contentDescription = "Close", tint = PrimaryWhite)
                    }
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Text(
                        text = String.format(Locale.US, "Joystick speed · %.2f×", speedUi),
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp,
                        color = PrimaryWhite,
                    )
                    Slider(
                        value = speedUi,
                        onValueChange = { speedUi = it },
                        onValueChangeFinished = { onJoystickSpeedChange(speedUi) },
                        valueRange = 0.25f..4f,
                        colors = SliderDefaults.colors(
                            thumbColor = AccentOrange,
                            activeTrackColor = AccentOrange,
                            inactiveTrackColor = Color.White.copy(alpha = 0.22f),
                        ),
                        modifier = Modifier.testTag("top_off_editor_speed_slider"),
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                            Text(
                                "Show control latency",
                                fontFamily = InterFontFamily,
                                fontWeight = FontWeight.Medium,
                                fontSize = 13.sp,
                                color = PrimaryWhite,
                            )
                            Text(
                                "Displays latest input-to-camera processing time.",
                                fontFamily = InterFontFamily,
                                fontSize = 11.sp,
                                color = SubtleWhite,
                            )
                        }
                        Switch(
                            checked = showLatency,
                            onCheckedChange = onShowLatencyChange,
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = AccentOrange,
                                checkedTrackColor = AccentOrange.copy(alpha = 0.34f),
                            ),
                        )
                    }
                    Text(
                        text = String.format(Locale.US, "Last control latency: %.1f ms", latencyMs),
                        fontFamily = InterFontFamily,
                        fontSize = 12.sp,
                        color = Color.White.copy(alpha = 0.82f),
                    )

                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 12.dp),
                        color = Color.White.copy(alpha = 0.12f),
                    )

                    Text(
                        "Built-in gyroscope presets",
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp,
                        color = PrimaryWhite,
                    )
                    Text(
                        text = "Gyro Position Lock — ${GyroPanMode.POSITION_LOCK.description}",
                        fontFamily = InterFontFamily,
                        fontSize = 11.sp,
                        color = SubtleWhite,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                    Text(
                        text = "Inception 360° Roll always runs at a fixed 7-second signature speed. Long-press the joystick in Video mode to pick any preset, then tap Run beside the shutter.",
                        fontFamily = InterFontFamily,
                        fontSize = 11.sp,
                        color = Color.White.copy(alpha = 0.65f),
                        modifier = Modifier.padding(top = 6.dp, bottom = 10.dp),
                    )

                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 10.dp),
                        color = Color.White.copy(alpha = 0.12f),
                    )

                    Text(
                        "Custom pan path",
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp,
                        color = PrimaryWhite,
                    )
                    Text(
                        text = "Tap inside the sensor box to add waypoints (minimum 2 points).",
                        fontFamily = InterFontFamily,
                        fontSize = 11.sp,
                        color = SubtleWhite,
                        modifier = Modifier.padding(top = 2.dp, bottom = 8.dp),
                    )

                    Canvas(
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(displayAspect)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color(0xFF101B22))
                            .border(1.dp, Color.White.copy(alpha = 0.44f), RoundedCornerShape(14.dp))
                            .pointerInput(displayWidth, displayHeight, points.size) {
                                detectTapGestures { position ->
                                    if (points.size >= TopOffPanPreset.MAX_POINTS) return@detectTapGestures
                                    val x = (position.x / size.width).coerceIn(0f, 1f)
                                    val y = (position.y / size.height).coerceIn(0f, 1f)
                                    points = points + TopOffPanWaypoint(
                                        panX = x * 2f - 1f,
                                        panY = y * 2f - 1f,
                                        zoomRatio = 2f,
                                    )
                                    selectedPointIndex = points.lastIndex
                                }
                            }
                            .testTag("top_off_waypoint_canvas"),
                    ) {
                        val gridColor = Color.White.copy(alpha = 0.16f)
                        for (index in 1..3) {
                            val x = size.width * index / 4f
                            val y = size.height * index / 4f
                            drawLine(gridColor, Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
                            drawLine(gridColor, Offset(0f, y), Offset(size.width, y), 1.dp.toPx())
                        }
                        val centers = points.map { point ->
                            Offset(
                                x = ((point.panX + 1f) * 0.5f) * size.width,
                                y = ((point.panY + 1f) * 0.5f) * size.height,
                            )
                        }
                        centers.zipWithNext().forEach { (start, end) ->
                            drawLine(
                                color = Color(0xFFFFC46B),
                                start = start,
                                end = end,
                                strokeWidth = 3.dp.toPx(),
                            )
                        }
                        centers.forEachIndexed { index, center ->
                            drawCircle(
                                color = if (index == selectedPointIndex) Color(0xFFFFC46B) else Color.White,
                                radius = if (index == selectedPointIndex) 10.dp.toPx() else 7.dp.toPx(),
                                center = center,
                            )
                            drawCircle(
                                color = Color(0xFF182129),
                                radius = 3.dp.toPx(),
                                center = center,
                            )
                        }
                    }

                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "${points.size} / ${TopOffPanPreset.MAX_POINTS} points",
                            fontFamily = InterFontFamily,
                            fontSize = 12.sp,
                            color = PrimaryWhite,
                        )
                        TextButton(onClick = {
                            points = emptyList()
                            selectedPointIndex = -1
                        }) {
                            Text("Clear points", color = AccentOrange)
                        }
                    }

                    if (points.isNotEmpty()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            points.forEachIndexed { index, _ ->
                                TextButton(onClick = { selectedPointIndex = index }) {
                                    Text(
                                        text = if (index == selectedPointIndex) "● ${index + 1}" else "${index + 1}",
                                        color = if (index == selectedPointIndex) Color(0xFFFFC46B) else PrimaryWhite,
                                    )
                                }
                            }
                        }
                    }

                    if (selectedPointIndex in points.indices) {
                        val point = points[selectedPointIndex]
                        Text(
                            text = String.format(
                                Locale.US,
                                "Point %d · pan (%.2f, %.2f)",
                                selectedPointIndex + 1,
                                point.panX,
                                point.panY,
                            ),
                            fontFamily = InterFontFamily,
                            fontSize = 11.sp,
                            color = Color.White.copy(alpha = 0.82f),
                        )
                        Text(
                            text = String.format(Locale.US, "Crop zoom · %.1f×", point.zoomRatio),
                            fontFamily = InterFontFamily,
                            fontWeight = FontWeight.Medium,
                            fontSize = 12.sp,
                            color = PrimaryWhite,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                        Slider(
                            value = point.zoomRatio,
                            onValueChange = { z -> updateSelectedPoint { it.copy(zoomRatio = z) } },
                            valueRange = 1f..TopOffPanPreset.MAX_ZOOM_RATIO,
                            colors = SliderDefaults.colors(
                                thumbColor = AccentOrange,
                                activeTrackColor = AccentOrange,
                            ),
                        )
                        Text(
                            text = "Roll · ${point.rollDegrees.roundToInt()}°",
                            fontFamily = InterFontFamily,
                            fontWeight = FontWeight.Medium,
                            fontSize = 12.sp,
                            color = PrimaryWhite,
                        )
                        Slider(
                            value = point.rollDegrees,
                            onValueChange = { r -> updateSelectedPoint { it.copy(rollDegrees = r) } },
                            valueRange = -360f..360f,
                            colors = SliderDefaults.colors(
                                thumbColor = AccentOrange,
                                activeTrackColor = AccentOrange,
                            ),
                        )
                        TextButton(onClick = {
                            points = points.filterIndexed { i, _ -> i != selectedPointIndex }
                            selectedPointIndex = (selectedPointIndex - 1).coerceAtLeast(0)
                        }) {
                            Text("Remove selected point", color = Color(0xFFFF7A7A))
                        }
                    }

                    Text(
                        text = "Time between points · ${segmentDurationMs.roundToInt()} ms",
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.Medium,
                        fontSize = 12.sp,
                        color = PrimaryWhite,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                    Slider(
                        value = segmentDurationMs,
                        onValueChange = { segmentDurationMs = it },
                        valueRange = 0f..10_000f,
                        colors = SliderDefaults.colors(
                            thumbColor = AccentOrange,
                            activeTrackColor = AccentOrange,
                        ),
                    )
                    Text(
                        text = "0 ms jumps instantly. Higher values create slower camera movement.",
                        fontFamily = InterFontFamily,
                        fontSize = 11.sp,
                        color = SubtleWhite,
                    )

                    OutlinedTextField(
                        value = presetName,
                        onValueChange = { presetName = it.take(48) },
                        label = { Text("Preset name") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = AccentOrange,
                            unfocusedBorderColor = Color.White.copy(alpha = 0.28f),
                            focusedTextColor = PrimaryWhite,
                            unfocusedTextColor = PrimaryWhite,
                            focusedLabelColor = AccentOrange,
                            unfocusedLabelColor = SubtleWhite,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp)
                            .testTag("top_off_preset_name_input"),
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Button(
                            onClick = {
                                val preset = TopOffPanPreset(
                                    id = editingPresetId ?: UUID.randomUUID().toString(),
                                    name = presetName.trim().ifBlank { "Custom pan" },
                                    points = points,
                                    segmentDurationMs = segmentDurationMs.roundToInt().toLong(),
                                ).normalized()
                                onSavePreset(preset)
                                editingPresetId = preset.id
                                presetName = preset.name
                            },
                            enabled = points.size >= 2 && presetName.length <= 48,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = AccentOrange,
                                contentColor = Color.Black,
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("top_off_save_preset_button"),
                        ) {
                            Text(if (editingPresetId == null) "Save preset" else "Update preset")
                        }
                        TextButton(onClick = {
                            editingPresetId = null
                            presetName = ""
                            points = emptyList()
                            selectedPointIndex = -1
                            segmentDurationMs = 1_500f
                        }) {
                            Text("New", color = PrimaryWhite)
                        }
                    }

                    if (savedPresets.isNotEmpty()) {
                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 12.dp),
                            color = Color.White.copy(alpha = 0.12f),
                        )
                        Text(
                            "Saved custom presets",
                            fontFamily = InterFontFamily,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 13.sp,
                            color = PrimaryWhite,
                        )
                        savedPresets.forEach { preset ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 6.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        preset.name,
                                        fontFamily = InterFontFamily,
                                        fontWeight = FontWeight.Medium,
                                        fontSize = 13.sp,
                                        color = PrimaryWhite,
                                    )
                                    Text(
                                        "${preset.points.size} points · ${preset.segmentDurationMs} ms / segment",
                                        fontFamily = InterFontFamily,
                                        fontSize = 11.sp,
                                        color = SubtleWhite,
                                    )
                                }
                                TextButton(onClick = {
                                    editingPresetId = preset.id
                                    presetName = preset.name
                                    points = preset.points
                                    selectedPointIndex = 0
                                    segmentDurationMs = preset.segmentDurationMs.toFloat()
                                }) {
                                    Text("Edit", color = AccentOrange)
                                }
                                TextButton(onClick = { onDeletePreset(preset.id) }) {
                                    Text("Delete", color = Color(0xFFFF7A7A))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
