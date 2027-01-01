package com.example.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.example.camera.TopOffZoomMath
import kotlinx.coroutines.launch
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Exact Camera Pro four-direction crop trackpad (`ZoomPanJoystick`) with:
 * - vsync-aligned `withFrameNanos` delta-time integration for silky-smooth 60/120Hz panning
 * - progressive radial response curve (fine micro-control near center, smooth glide at rim)
 * - natural display Y direction (pushing thumb UP moves the crop window UP)
 * - spring return-to-center thumb animation on release.
 */
@Composable
fun ZoomPanJoystick(
    modifier: Modifier = Modifier,
    onPanBy: (Float, Float) -> Unit,
    speedMultiplier: Float = 1f,
    onDragStateChanged: ((Boolean) -> Unit)? = null,
    onLongPress: (() -> Unit)? = null,
    onDoubleTap: (() -> Unit)? = null,
) {
    val density = LocalDensity.current
    val maxTravelPx = with(density) { 19.dp.toPx() }
    val cornerRadiusPx = with(density) { 17.dp.toPx() }
    val dotSpacingPx = with(density) { 8.5.dp.toPx() }
    val dotRadiusPx = with(density) { 0.75.dp.toPx() }
    val knobAnimatable = remember { Animatable(Offset.Zero, Offset.VectorConverter) }
    val scope = rememberCoroutineScope()
    var isDragging by remember { mutableStateOf(false) }
    val currentOnPanBy by rememberUpdatedState(onPanBy)
    val currentSpeedMultiplier by rememberUpdatedState(speedMultiplier.coerceIn(0.25f, 4f))
    val currentOnDragStateChanged by rememberUpdatedState(onDragStateChanged)
    val currentOnLongPress by rememberUpdatedState(onLongPress)
    val currentOnDoubleTap by rememberUpdatedState(onDoubleTap)

    DisposableEffect(Unit) {
        onDispose {
            if (isDragging) {
                currentOnDragStateChanged?.invoke(false)
            }
        }
    }

    // Frame-locked vsync loop so panning stays silky smooth with zero timer drift or stutter.
    LaunchedEffect(isDragging, maxTravelPx) {
        if (!isDragging) return@LaunchedEffect
        var lastFrameNs = 0L
        while (isDragging) {
            val frameNs = withFrameNanos { it }
            if (lastFrameNs != 0L) {
                val dtSeconds = ((frameNs - lastFrameNs) / 1_000_000_000f).coerceIn(0f, 0.05f)
                val offset = knobAnimatable.value
                val rawX = if (maxTravelPx > 0f) (offset.x / maxTravelPx).coerceIn(-1f, 1f) else 0f
                val rawY = if (maxTravelPx > 0f) (offset.y / maxTravelPx).coerceIn(-1f, 1f) else 0f
                val (dx, dy) = TopOffZoomMath.computeJoystickStep(
                    rawStickX = rawX,
                    rawStickY = rawY,
                    dtSeconds = dtSeconds,
                    speedMultiplier = currentSpeedMultiplier,
                )
                if (dx != 0f || dy != 0f) {
                    currentOnPanBy(dx, dy)
                }
            }
            lastFrameNs = frameNs
        }
    }

    fun springBackToCenter() {
        isDragging = false
        currentOnDragStateChanged?.invoke(false)
        scope.launch {
            knobAnimatable.animateTo(
                targetValue = Offset.Zero,
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioMediumBouncy,
                    stiffness = Spring.StiffnessMedium,
                ),
            )
        }
    }

    val padShape = RoundedCornerShape(17.dp)
    Box(
        modifier = modifier
            .size(76.dp)
            .clip(padShape)
            .drawBehind {
                drawRoundRect(
                    brush = Brush.linearGradient(
                        colors = listOf(
                            Color(0xFF1D4742),
                            Color(0xFF1B3036),
                            Color(0xFF512438),
                        ),
                        start = Offset(0f, size.height),
                        end = Offset(size.width, 0f),
                    ),
                    cornerRadius = CornerRadius(cornerRadiusPx),
                )
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            Color(0xFFFF3F60).copy(alpha = 0.58f),
                            Color(0xFFDD3455).copy(alpha = 0.16f),
                            Color.Transparent,
                        ),
                        center = Offset(size.width * 0.91f, size.height * 0.08f),
                        radius = size.width * 0.72f,
                    ),
                    radius = size.width * 0.72f,
                    center = Offset(size.width * 0.91f, size.height * 0.08f),
                )
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            Color(0xFF65C5A4).copy(alpha = 0.34f),
                            Color(0xFF2E776C).copy(alpha = 0.12f),
                            Color.Transparent,
                        ),
                        center = Offset(size.width * 0.08f, size.height * 0.88f),
                        radius = size.width * 0.76f,
                    ),
                    radius = size.width * 0.76f,
                    center = Offset(size.width * 0.08f, size.height * 0.88f),
                )

                var y = dotSpacingPx
                while (y < size.height - dotSpacingPx * 0.6f) {
                    var x = dotSpacingPx
                    while (x < size.width - dotSpacingPx * 0.6f) {
                        drawCircle(
                            color = Color.White.copy(alpha = 0.54f),
                            radius = dotRadiusPx,
                            center = Offset(x, y),
                        )
                        x += dotSpacingPx
                    }
                    y += dotSpacingPx
                }
            }
            .border(1.dp, Color.White.copy(alpha = 0.46f), padShape)
            .pointerInput(Unit) {
                detectTapGestures(
                    onLongPress = { currentOnLongPress?.invoke() },
                    onDoubleTap = { currentOnDoubleTap?.invoke() },
                )
            }
            .pointerInput(maxTravelPx) {
                fun clampOffset(offset: Offset): Offset {
                    val distance = hypot(offset.x, offset.y)
                    if (distance <= maxTravelPx || distance == 0f) return offset
                    val scale = maxTravelPx / distance
                    return Offset(offset.x * scale, offset.y * scale)
                }

                var dragOffset = Offset.Zero
                detectDragGestures(
                    onDragStart = { start ->
                        dragOffset = clampOffset(start - Offset(size.width / 2f, size.height / 2f))
                        isDragging = true
                        currentOnDragStateChanged?.invoke(true)
                        scope.launch { knobAnimatable.snapTo(dragOffset) }
                    },
                    onDragEnd = { springBackToCenter() },
                    onDragCancel = { springBackToCenter() },
                ) { change, dragAmount ->
                    change.consume()
                    dragOffset = clampOffset(dragOffset + dragAmount)
                    scope.launch { knobAnimatable.snapTo(dragOffset) }
                }
            }
            .testTag("top_off_joystick"),
        contentAlignment = Alignment.Center,
    ) {
        // Layered translucent rings matching Camera Pro's glass/metal thumbstick.
        val knobOffset = knobAnimatable.value
        Box(
            modifier = Modifier
                .size(35.dp)
                .offset { IntOffset(knobOffset.x.roundToInt(), knobOffset.y.roundToInt()) }
                .background(Color.White.copy(alpha = 0.16f), CircleShape)
                .border(1.dp, Color.White.copy(alpha = 0.48f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(26.dp)
                    .background(
                        Brush.radialGradient(
                            colors = listOf(
                                Color(0xFFF7FBFA),
                                Color(0xFFA9B6B6),
                                Color(0xFF556366),
                            ),
                        ),
                        CircleShape,
                    )
                    .border(1.dp, Color.White.copy(alpha = 0.86f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(14.dp)
                        .background(
                            Brush.radialGradient(
                                colors = listOf(Color.White, Color(0xFFE1E9E8), Color(0xFFB6C4C3)),
                            ),
                            CircleShape,
                        )
                        .border(0.8.dp, Color.White.copy(alpha = 0.92f), CircleShape),
                )
            }
        }
    }
}
