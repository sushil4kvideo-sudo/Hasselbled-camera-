package com.example.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CenterFocusStrong
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.camera.TopOffPanPreset
import com.example.ui.theme.AccentOrange
import com.example.ui.theme.InterFontFamily
import com.example.ui.theme.PrimaryWhite
import com.example.ui.theme.SubtleWhite
import java.util.Locale

/**
 * Exact Camera Pro Top-Off Zoom camera controls overlay:
 * - Left side beside shutter: circular Run/Stop preset button (`42.dp`) + recenter button
 * - Right side beside shutter: Camera Pro's `ZoomPanJoystick` (`76.dp` glass trackpad)
 *   with live latency readout & active preset name underneath
 * - Long-press joystick (or tap preset label) opens Camera Pro's "Select pan preset" dialog
 *   with checkmark selection, descriptions, and direct link to the custom preset editor.
 */
@Composable
fun TopOffZoomOverlay(
    zoomFactor: Float,
    rollDegrees: Float,
    joystickSpeed: Float,
    showLatency: Boolean,
    latencyMs: Float,
    presets: List<TopOffPanPreset>,
    customPresets: List<TopOffPanPreset>,
    activePresetId: String?,
    onPanBy: (deltaX: Float, deltaY: Float) -> Unit,
    onCenterReset: () -> Unit,
    onStartPreset: (TopOffPanPreset) -> Unit,
    onStopPreset: () -> Unit,
    onDisableTopOff: () -> Unit,
    onJoystickSpeedChange: (Float) -> Unit,
    onShowLatencyChange: (Boolean) -> Unit,
    onSavePreset: (TopOffPanPreset) -> Unit,
    onDeletePreset: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var selectedPresetId by rememberSaveable { mutableStateOf(TopOffPanPreset.BUILTIN_LEFT_RIGHT_ID) }
    var showPresetPicker by remember { mutableStateOf(false) }
    var showPresetEditor by remember { mutableStateOf(false) }

    val selectedPreset = remember(presets, selectedPresetId) {
        presets.firstOrNull { it.id == selectedPresetId } ?: presets.firstOrNull()
    }
    val isPresetRunning = activePresetId != null

    if (showPresetPicker) {
        AlertDialog(
            onDismissRequest = { showPresetPicker = false },
            containerColor = Color(0xFF191B20),
            titleContentColor = PrimaryWhite,
            title = { Text("Select pan preset", fontFamily = InterFontFamily, fontWeight = FontWeight.SemiBold) },
            text = {
                Column(
                    modifier = Modifier
                        .heightIn(max = 380.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    presets.forEach { preset ->
                        val isSelected = preset.id == selectedPreset?.id
                        TextButton(
                            onClick = {
                                selectedPresetId = preset.id
                                showPresetPicker = false
                                if (isPresetRunning) {
                                    onStartPreset(preset)
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("top_off_preset_${preset.id}"),
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalAlignment = Alignment.Start,
                            ) {
                                Text(
                                    text = if (isSelected) "✓ ${preset.name}" else preset.name,
                                    color = if (isSelected) AccentOrange else PrimaryWhite,
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                    fontFamily = InterFontFamily,
                                    fontSize = 14.sp,
                                )
                                Text(
                                    text = when {
                                        preset.gyroMode != null -> "Gyroscope · live orientation correction"
                                        preset.id == TopOffPanPreset.BUILTIN_INCEPTION_ROLL_ID -> "Signature 7s 360° roll · ignores speed"
                                        else -> "${preset.points.size} points · ${preset.segmentDurationMs} ms per segment"
                                    },
                                    fontSize = 11.sp,
                                    color = SubtleWhite,
                                    fontFamily = InterFontFamily,
                                )
                            }
                        }
                    }
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        showPresetPicker = false
                        showPresetEditor = true
                    },
                    modifier = Modifier.testTag("top_off_open_editor_from_picker"),
                ) {
                    Text("Custom presets", color = AccentOrange)
                }
            },
            confirmButton = {
                TextButton(onClick = { showPresetPicker = false }) {
                    Text("Done", color = PrimaryWhite)
                }
            },
        )
    }

    if (showPresetEditor) {
        TopOffPanPresetEditorDialog(
            joystickSpeed = joystickSpeed,
            showLatency = showLatency,
            latencyMs = latencyMs,
            savedPresets = customPresets,
            onJoystickSpeedChange = onJoystickSpeedChange,
            onShowLatencyChange = onShowLatencyChange,
            onSavePreset = onSavePreset,
            onDeletePreset = onDeletePreset,
            onDismiss = { showPresetEditor = false },
        )
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .testTag("top_off_zoom_overlay"),
    ) {
        // Left: Camera Pro Run / Stop preset circular button + quick actions
        Column(
            modifier = Modifier.align(Alignment.CenterStart),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            horizontalAlignment = Alignment.Start,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                IconButton(
                    onClick = {
                        if (isPresetRunning) {
                            onStopPreset()
                        } else {
                            selectedPreset?.let(onStartPreset)
                        }
                    },
                    modifier = Modifier.testTag("top_off_run_preset_button"),
                ) {
                    Box(
                        modifier = Modifier
                            .size(42.dp)
                            .clip(CircleShape)
                            .background(if (isPresetRunning) AccentOrange else Color.White.copy(alpha = 0.16f))
                            .border(
                                1.dp,
                                if (isPresetRunning) AccentOrange else Color.White.copy(alpha = 0.55f),
                                CircleShape,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = if (isPresetRunning) Icons.Filled.Close else Icons.Filled.PlayArrow,
                            contentDescription = if (isPresetRunning) "Stop pan preset" else "Run pan preset",
                            tint = if (isPresetRunning) Color.Black else PrimaryWhite,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
                IconButton(
                    onClick = onCenterReset,
                    modifier = Modifier.testTag("top_off_center_button"),
                ) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(Color(0xCC1A1A20)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Filled.CenterFocusStrong,
                            contentDescription = "Center pan",
                            tint = PrimaryWhite,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
                IconButton(
                    onClick = { showPresetEditor = true },
                    modifier = Modifier.testTag("top_off_editor_button"),
                ) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(Color(0xCC1A1A20)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Tune,
                            contentDescription = "Edit pan presets",
                            tint = AccentOrange,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
                IconButton(
                    onClick = onDisableTopOff,
                    modifier = Modifier.testTag("top_off_close_button"),
                ) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(Color(0xCC1A1A20)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = "Disable Top Off Zoom",
                            tint = Color(0xFFFF7A7A),
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }

            // Status pill showing zoom factor & active roll angle
            Row(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(Color(0xCC141418))
                    .border(0.75.dp, AccentOrange.copy(alpha = 0.5f), CircleShape)
                    .clickable { showPresetPicker = true }
                    .padding(horizontal = 10.dp, vertical = 5.dp)
                    .testTag("top_off_presets_toggle"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = String.format(Locale.US, "TOP OFF %.1f×", zoomFactor),
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.Bold,
                    fontSize = 10.sp,
                    color = AccentOrange,
                )
                if (rollDegrees != 0f) {
                    Text(
                        text = "${rollDegrees.toInt()}°",
                        fontFamily = InterFontFamily,
                        fontSize = 10.sp,
                        color = PrimaryWhite,
                    )
                }
            }
        }

        // Right: Camera Pro's exact ZoomPanJoystick + latency + preset name underneath
        Column(
            modifier = Modifier.align(Alignment.CenterEnd),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            ZoomPanJoystick(
                onPanBy = onPanBy,
                speedMultiplier = joystickSpeed,
                onLongPress = { showPresetPicker = true },
                onDoubleTap = onCenterReset,
            )
            if (showLatency) {
                Text(
                    text = String.format(Locale.US, "Latency %.1f ms", latencyMs),
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.Medium,
                    fontSize = 9.5.sp,
                    color = Color.White.copy(alpha = 0.9f),
                )
            }
            selectedPreset?.let { preset ->
                Text(
                    text = preset.name,
                    fontFamily = InterFontFamily,
                    fontSize = 9.sp,
                    color = Color.White.copy(alpha = 0.78f),
                    maxLines = 1,
                    modifier = Modifier.clickable { showPresetPicker = true },
                )
            }
        }
    }
}

/**
 * Exact Camera Pro Position Lock shortcut button positioned near the zoom selector row.
 * Renders a 32.dp circular glass button inside a 48.dp accessible touch target with four
 * corner brackets, center reticle, and a bottom-right padlock badge.
 */
@Composable
fun PositionLockShortcutButton(
    active: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val description = if (active) "Disable Position Lock" else "Enable Position Lock"
    Box(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .size(32.dp)
            .clip(CircleShape)
            .alpha(if (enabled) 1f else 0.45f)
            .background(
                color = if (active) AccentOrange else Color.White.copy(alpha = 0.14f),
                shape = CircleShape,
            )
            .border(
                width = 1.dp,
                color = if (active) AccentOrange else Color.White.copy(alpha = 0.55f),
                shape = CircleShape,
            )
            .clickable(
                enabled = enabled,
                role = Role.Button,
                onClickLabel = description,
                onClick = onClick,
            )
            .testTag("position_lock_shortcut_button"),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(
            modifier = Modifier
                .size(17.dp)
                .semantics { contentDescription = description },
        ) {
            val iconColor = if (active) Color.Black else Color.White
            val strokeWidth = 1.45.dp.toPx()
            val inset = size.minDimension * 0.08f
            val arm = size.minDimension * 0.22f
            val right = size.width - inset
            val bottom = size.height - inset

            // Four corner brackets frame the locked subject region
            drawLine(iconColor, Offset(inset, inset + arm), Offset(inset, inset), strokeWidth, StrokeCap.Round)
            drawLine(iconColor, Offset(inset, inset), Offset(inset + arm, inset), strokeWidth, StrokeCap.Round)
            drawLine(iconColor, Offset(right - arm, inset), Offset(right, inset), strokeWidth, StrokeCap.Round)
            drawLine(iconColor, Offset(right, inset), Offset(right, inset + arm), strokeWidth, StrokeCap.Round)
            drawLine(iconColor, Offset(inset, bottom - arm), Offset(inset, bottom), strokeWidth, StrokeCap.Round)
            drawLine(iconColor, Offset(inset, bottom), Offset(inset + arm, bottom), strokeWidth, StrokeCap.Round)
            drawLine(iconColor, Offset(right - arm, bottom), Offset(right, bottom), strokeWidth, StrokeCap.Round)
            drawLine(iconColor, Offset(right, bottom - arm), Offset(right, bottom), strokeWidth, StrokeCap.Round)

            // Center reticle ring + dot
            drawCircle(
                color = iconColor,
                radius = size.minDimension * 0.19f,
                style = Stroke(width = strokeWidth),
            )
            drawCircle(
                color = iconColor,
                radius = size.minDimension * 0.045f,
            )

            // Bottom-right padlock badge signaling framing lock
            val badgeWidth = size.width * 0.34f
            val badgeHeight = size.height * 0.30f
            val badgeLeft = size.width - badgeWidth - size.width * 0.015f
            val badgeTop = size.height - badgeHeight - size.height * 0.015f
            val badgeStroke = strokeWidth * 0.9f
            drawArc(
                color = iconColor,
                startAngle = 180f,
                sweepAngle = 180f,
                useCenter = false,
                topLeft = Offset(
                    badgeLeft + badgeWidth * 0.22f,
                    badgeTop - badgeHeight * 0.32f,
                ),
                size = Size(badgeWidth * 0.56f, badgeHeight * 0.72f),
                style = Stroke(width = badgeStroke, cap = StrokeCap.Round),
            )
            drawRoundRect(
                color = iconColor,
                topLeft = Offset(badgeLeft, badgeTop),
                size = Size(badgeWidth, badgeHeight),
                cornerRadius = CornerRadius(badgeWidth * 0.16f),
                style = Stroke(width = badgeStroke),
            )
            drawCircle(
                color = iconColor,
                radius = badgeStroke * 0.75f,
                center = Offset(
                    badgeLeft + badgeWidth * 0.5f,
                    badgeTop + badgeHeight * 0.42f,
                ),
            )
        }
    }
}

