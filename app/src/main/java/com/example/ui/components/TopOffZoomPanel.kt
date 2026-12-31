package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.camera.TopOffPanPreset
import com.example.camera.TopOffPanPresetCodec
import com.example.camera.TopOffPanWaypoint
import com.example.camera.GyroPanMode
import com.example.camera.NormalizedFaceRect
import com.example.camera.TopOffGyroController
import com.example.data.CameraSettings
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

private const val UI_POSE_PUBLISH_INTERVAL_NS = 33_000_000L

@Composable
fun TopOffZoomPanel(
    settings: CameraSettings,
    isRecording: Boolean,
    trackedFaces: List<NormalizedFaceRect>,
    gyroFieldOfView: Pair<Float, Float>,
    activeZoom: Float,
    panX: Float,
    panY: Float,
    rollDegrees: Float,
    onEnabledChange: (Boolean) -> Unit,
    onPoseChange: (Float, Float, Float, Float) -> Unit,
    onRealtimePoseChange: (Float, Float, Float, Float) -> Unit = { _, _, _, _ -> },
    onRealtimePoseEnd: (Float, Float, Float, Float) -> Unit = { _, _, _, _ -> },
    onJoystickSpeedChange: (Float) -> Unit,
    onZoomFactorCommit: (Float) -> Unit,
    onSavePreset: (TopOffPanPreset) -> Unit,
    onDeletePreset: (String) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val customPresets = remember(settings.topOffPanPresetsJson) {
        TopOffPanPresetCodec.decode(settings.topOffPanPresetsJson)
    }
    val builtInPresets = remember { TopOffPanPreset.builtInPresets() }
    val presets = remember(customPresets) { TopOffPanPresetCodec.mergeWithBuiltIns(customPresets) }
    val savedCustomPresets = remember(customPresets) {
        val builtInIds = builtInPresets.mapTo(HashSet()) { it.id }
        customPresets.filterNot { it.id in builtInIds }
    }
    var activePresetId by remember { mutableStateOf<String?>(null) }
    var customName by remember { mutableStateOf("My camera move") }
    val customPoints = remember { mutableStateListOf<TopOffPanWaypoint>() }
    var editingPresetId by remember { mutableStateOf<String?>(null) }
    var showCustomEditor by remember { mutableStateOf(false) }
    var gyroAvailable by remember { mutableStateOf(false) }
    // The thumb is transient UI; selected crop position is kept separately in the view model.
    var joystickThumbX by remember { mutableFloatStateOf(0f) }
    var joystickThumbY by remember { mutableFloatStateOf(0f) }
    var joystickSpeedUi by remember(settings.topOffJoystickSpeed) {
        mutableFloatStateOf(settings.topOffJoystickSpeed.coerceIn(0.25f, 4f))
    }
    val context = LocalContext.current
    val latestPoseChange by rememberUpdatedState(onPoseChange)
    val latestRealtimePoseChange by rememberUpdatedState(onRealtimePoseChange)
    val latestRealtimePoseEnd by rememberUpdatedState(onRealtimePoseEnd)
    val latestZoom by rememberUpdatedState(activeZoom)
    val latestRoll by rememberUpdatedState(rollDegrees)
    val lastUiPosePublishNanos = remember { AtomicLong(0L) }
    val latestPanX by rememberUpdatedState(panX)
    val latestPanY by rememberUpdatedState(panY)
    val latestJoystickSpeed by rememberUpdatedState(settings.topOffJoystickSpeed.coerceIn(0.25f, 4f))
    val gyroController = remember(context) {
        TopOffGyroController(context) { correction ->
            // First update the renderer directly on the sensor thread. Compose state is only
            // a readout/control surface and must not sit in the live stabilization loop.
            latestRealtimePoseChange(
                latestZoom,
                correction.panX,
                correction.panY,
                correction.rollDegrees
            )
            val nowNs = System.nanoTime()
            val previousNs = lastUiPosePublishNanos.get()
            if (nowNs - previousNs >= UI_POSE_PUBLISH_INTERVAL_NS &&
                lastUiPosePublishNanos.compareAndSet(previousNs, nowNs)
            ) {
                latestPoseChange(
                    correction.panX,
                    correction.panY,
                    latestZoom,
                    correction.rollDegrees
                )
            }
        }
    }
    val activePreset = remember(activePresetId, presets) {
        presets.firstOrNull { it.id == activePresetId }
    }

    DisposableEffect(activePresetId, settings.topOffZoomEnabled) {
        val gyroMode = activePreset?.gyroMode
        if (settings.topOffZoomEnabled && gyroMode == GyroPanMode.POSITION_LOCK) {
            gyroController.updateOptics(
                // The Gyro Position Lock preset starts centered. Keep this anchor fixed;
                // feeding each gyro correction back as a new base would accumulate drift.
                basePanX = 0f,
                basePanY = 0f,
                horizontalFovDegrees = gyroFieldOfView.first,
                verticalFovDegrees = gyroFieldOfView.second,
                zoomRatio = latestZoom
            )
            gyroAvailable = gyroController.start()
        } else {
            gyroAvailable = false
            gyroController.stop()
        }
        onDispose {
            gyroController.stop()
            if (gyroMode == GyroPanMode.POSITION_LOCK) {
                latestRealtimePoseEnd(latestZoom, latestPanX, latestPanY, latestRoll)
            }
        }
    }

    LaunchedEffect(activePresetId, activeZoom, gyroFieldOfView, settings.topOffZoomEnabled) {
        if (activePreset?.gyroMode == GyroPanMode.POSITION_LOCK && settings.topOffZoomEnabled) {
            gyroController.updateOptics(0f, 0f, gyroFieldOfView.first, gyroFieldOfView.second, activeZoom)
        }
    }

    // Camera Pro's Subject Tracking preset is backed by the existing live Camera2 face detector.
    // Follow the largest stable detected face with a damped pan update instead of animating a fake target.
    LaunchedEffect(activePresetId, trackedFaces, settings.topOffZoomEnabled) {
        if (activePreset?.aiSubjectTracking != true || !settings.topOffZoomEnabled) return@LaunchedEffect
        val face = trackedFaces
            .filter { it.left.isFinite() && it.top.isFinite() && it.right.isFinite() && it.bottom.isFinite() }
            .maxByOrNull { it.width * it.height }
            ?: return@LaunchedEffect
        val targetX = ((face.centerX - 0.5f) * 2f).coerceIn(-0.85f, 0.85f)
        val targetY = ((face.centerY - 0.5f) * 2f).coerceIn(-0.85f, 0.85f)
        val smoothX = panX + (targetX - panX) * 0.32f
        val smoothY = panY + (targetY - panY) * 0.32f
        onPoseChange(smoothX, smoothY, maxOf(activeZoom, 3f), 0f)
    }

    LaunchedEffect(activePresetId, presets, settings.topOffZoomEnabled) {
        if (!settings.topOffZoomEnabled) return@LaunchedEffect
        val preset = presets.firstOrNull { it.id == activePresetId } ?: return@LaunchedEffect
        if (preset.gyroMode != null || preset.aiSubjectTracking) return@LaunchedEffect
        val points = preset.points
        if (points.size < 2) return@LaunchedEffect
        for (segment in 0 until points.lastIndex) {
            val from = points[segment].normalized()
            val to = points[segment + 1].normalized()
            val durationNs = preset.segmentDurationMs.coerceIn(0L, 10_000L) * 1_000_000L
            if (durationNs <= 0L) {
                onPoseChange(to.panX, to.panY, to.zoomRatio, to.rollDegrees)
                continue
            }
            var startNs = 0L
            var t = 0f
            while (t < 1f) {
                val now = withFrameNanos { it }
                if (startNs == 0L) startNs = now
                t = ((now - startNs).toFloat() / durationNs.toFloat()).coerceIn(0f, 1f)
                val eased = t * t * (3f - 2f * t)
                onPoseChange(
                    from.panX + (to.panX - from.panX) * eased,
                    from.panY + (to.panY - from.panY) * eased,
                    from.zoomRatio + (to.zoomRatio - from.zoomRatio) * eased,
                    from.rollDegrees + (to.rollDegrees - from.rollDegrees) * eased
                )
            }
            onPoseChange(to.panX, to.panY, to.zoomRatio, to.rollDegrees)
        }
        activePresetId = null
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(max = 560.dp)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.weight(1f)) {
                Text("TOP-OFF ZOOM", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                Text("Live crop • joystick • cinematic camera moves", color = Color.White.copy(alpha = 0.62f), fontSize = 11.sp)
            }
            TextButton(onClick = onClose) { Text("Close", color = Color.White) }
        }

        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Enable Top-Off Zoom", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                Text("Adds a software crop on top of the selected lens zoom.", color = Color.White.copy(alpha = 0.62f), fontSize = 11.sp)
            }
            Switch(
                checked = settings.topOffZoomEnabled,
                onCheckedChange = onEnabledChange,
                enabled = (!settings.instantLensSwitchEnabled || settings.topOffZoomEnabled) &&
                    (!settings.specialVideoEnabled || settings.topOffZoomEnabled)
            )
        }
        if (settings.instantLensSwitchEnabled) {
            Text(
                "Disable Instant Lens Switching before using Top-Off Zoom.",
                color = Color.White.copy(alpha = 0.58f),
                fontSize = 10.sp
            )
        }

        if (isRecording) {
            Text(
                "Top-Off crop and pan can be adjusted live while recording.",
                color = Color.White.copy(alpha = 0.58f),
                fontSize = 10.sp
            )
        }

        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Text("Crop zoom", color = Color.White.copy(alpha = 0.76f), fontSize = 12.sp, modifier = Modifier.weight(1f))
            Text(String.format(java.util.Locale.US, "%.1fx", activeZoom), color = Color(0xFFFFC66D), fontWeight = FontWeight.Bold, fontSize = 13.sp)
        }
        Slider(
            value = activeZoom.coerceIn(1f, TopOffPanPreset.MAX_ZOOM_RATIO),
            onValueChange = { onPoseChange(panX, panY, it, rollDegrees) },
            onValueChangeFinished = { onZoomFactorCommit(activeZoom.coerceIn(1f, TopOffPanPreset.MAX_ZOOM_RATIO)) },
            valueRange = 1f..TopOffPanPreset.MAX_ZOOM_RATIO,
            steps = 17
        )

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Joystick speed",
                color = Color.White.copy(alpha = 0.76f),
                fontSize = 12.sp,
                modifier = Modifier.weight(1f)
            )
            Text(
                String.format(java.util.Locale.US, "%.2f×", joystickSpeedUi),
                color = Color(0xFFFFC66D),
                fontWeight = FontWeight.Bold,
                fontSize = 12.sp
            )
        }
        Slider(
            value = joystickSpeedUi,
            onValueChange = { joystickSpeedUi = it },
            onValueChangeFinished = { onJoystickSpeedChange(joystickSpeedUi) },
            valueRange = 0.25f..4f
        )

        Text("Pan joystick · hold direction to move", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
        Box(
            modifier = Modifier
                .align(Alignment.CenterHorizontally)
                .size(116.dp)
                .clip(CircleShape)
                .background(Color(0xFF24282D))
                .border(1.dp, Color.White.copy(alpha = 0.24f), CircleShape)
                .pointerInput(activeZoom, rollDegrees) {
                    var dragPanX = panX
                    var dragPanY = panY
                    var lastUptimeMillis = 0L
                    detectDragGestures(
                        onDragStart = {
                            dragPanX = latestPanX
                            dragPanY = latestPanY
                            lastUptimeMillis = 0L
                        },
                        onDragEnd = {
                            joystickThumbX = 0f
                            joystickThumbY = 0f
                        },
                        onDragCancel = {
                            joystickThumbX = 0f
                            joystickThumbY = 0f
                        },
                        onDrag = { change, _ ->
                            val x = (change.position.x / size.width * 2f - 1f).coerceIn(-1f, 1f)
                            val y = (change.position.y / size.height * 2f - 1f).coerceIn(-1f, 1f)
                            val now = change.uptimeMillis
                            val elapsedMs = if (lastUptimeMillis == 0L) 16L
                                else (now - lastUptimeMillis).coerceIn(1L, 50L)
                            lastUptimeMillis = now
                            val travel = elapsedMs.toFloat() / 1_000f *
                                latestJoystickSpeed * 0.70f
                            dragPanX = (dragPanX + x * travel).coerceIn(-1f, 1f)
                            dragPanY = (dragPanY + y * travel).coerceIn(-1f, 1f)
                            joystickThumbX = x
                            joystickThumbY = y
                            latestPoseChange(dragPanX, dragPanY, latestZoom, rollDegrees)
                            change.consume()
                        }
                    )
                }
                .pointerInput(activeZoom, rollDegrees) {
                    detectTapGestures { point ->
                        val x = (point.x / size.width * 2f - 1f).coerceIn(-1f, 1f)
                        val y = (point.y / size.height * 2f - 1f).coerceIn(-1f, 1f)
                        joystickThumbX = x
                        joystickThumbY = y
                        onPoseChange(x, y, activeZoom, rollDegrees)
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            Box(Modifier.fillMaxWidth().height(1.dp).background(Color.White.copy(alpha = 0.12f)))
            Box(Modifier.size(1.dp).background(Color.White.copy(alpha = 0.12f)))
            Box(
                Modifier
                    .offset(x = (joystickThumbX * 36f).dp, y = (joystickThumbY * 36f).dp)
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(Color(0xFFFFC66D))
                    .border(2.dp, Color.White, CircleShape)
            )
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Pan X ${String.format(java.util.Locale.US, "%.2f", panX)}", color = Color.White.copy(alpha = 0.62f), fontSize = 10.sp)
            Text("Pan Y ${String.format(java.util.Locale.US, "%.2f", panY)}", color = Color.White.copy(alpha = 0.62f), fontSize = 10.sp)
            TextButton(onClick = { onPoseChange(0f, 0f, activeZoom, 0f); activePresetId = null }) { Text("Center", color = Color.White) }
        }

        Text("Camera Pro · 10 built-in presets", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
        Text("AI tracking follows the largest detected face; Gyro Position Lock uses the orientation sensor.", color = Color.White.copy(alpha = 0.58f), fontSize = 10.sp)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(builtInPresets, key = { it.id }) { preset ->
                val isActive = activePresetId == preset.id
                Column(
                    modifier = Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .background(if (isActive) Color(0xFF6A4D2A) else Color(0xFF292D32))
                        .border(1.dp, if (isActive) Color(0xFFFFC66D) else Color.White.copy(alpha = 0.10f), RoundedCornerShape(14.dp))
                        .clickable {
                            activePresetId = preset.id
                            if (preset.aiSubjectTracking) onPoseChange(0f, 0f, 3f, 0f)
                            if (preset.gyroMode != null) onPoseChange(0f, 0f, activeZoom, 0f)
                        }
                        .padding(horizontal = 12.dp, vertical = 9.dp)
                ) {
                    Text(preset.name, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                    val subtitle = when {
                        preset.aiSubjectTracking -> "AI face tracking"
                        preset.gyroMode != null -> if (gyroAvailable) "Gyro Position Lock · Active" else "Gyro sensor unavailable"
                        else -> "${preset.points.size} waypoints · ${preset.segmentDurationMs} ms"
                    }
                    Text(subtitle, color = Color.White.copy(alpha = 0.58f), fontSize = 9.sp)
                }
            }
        }

        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = { showCustomEditor = !showCustomEditor; activePresetId = null }) {
                Text(if (showCustomEditor) "Hide custom path" else "Create custom path", color = Color(0xFFFFC66D))
            }
            TextButton(onClick = { activePresetId = null; onPoseChange(0f, 0f, settings.topOffZoomFactor.coerceIn(1f, 10f), 0f) }) {
                Text("Stop preset", color = Color.White)
            }
        }
        if (showCustomEditor) {
            OutlinedTextField(
                value = customName,
                onValueChange = { customName = it.take(48) },
                label = { Text("Preset name") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    if (customPoints.size < TopOffPanPreset.MAX_POINTS) {
                        customPoints.add(TopOffPanWaypoint(panX, panY, activeZoom, rollDegrees).normalized())
                    }
                }) { Text("Add waypoint") }
                Button(
                    enabled = customPoints.isNotEmpty(),
                    onClick = { customPoints.removeAt(customPoints.lastIndex) }
                ) { Text("Undo point") }
                Button(
                    enabled = customPoints.size >= 2 && customName.isNotBlank(),
                    onClick = {
                        val preset = TopOffPanPreset(
                            id = editingPresetId ?: "custom-${UUID.randomUUID()}",
                            name = customName,
                            points = customPoints.toList(),
                            segmentDurationMs = 1_500L
                        ).normalized()
                        onSavePreset(preset)
                        customPoints.clear()
                        editingPresetId = null
                    }
                ) { Text(if (editingPresetId == null) "Save path" else "Update preset") }
            }
            Text("${customPoints.size}/${TopOffPanPreset.MAX_POINTS} waypoints saved in draft", color = Color.White.copy(alpha = 0.58f), fontSize = 10.sp)
            savedCustomPresets.forEach { preset ->
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(preset.name, color = Color.White, modifier = Modifier.weight(1f), fontSize = 11.sp)
                    TextButton(onClick = {
                        activePresetId = preset.id
                        showCustomEditor = false
                    }) { Text("Run", color = Color.White) }
                    TextButton(onClick = {
                        customName = preset.name
                        customPoints.clear()
                        customPoints.addAll(preset.points)
                        editingPresetId = preset.id
                        showCustomEditor = true
                        activePresetId = null
                    }) { Text("Edit", color = Color(0xFFFFC66D)) }
                    TextButton(onClick = {
                        if (editingPresetId == preset.id) {
                            editingPresetId = null
                            customPoints.clear()
                        }
                        onDeletePreset(preset.id)
                    }) { Text("Delete", color = Color(0xFFFF9C7A)) }
                }
            }
        }
    }
}
