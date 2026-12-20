package com.example.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.BlurOn
import androidx.compose.material.icons.rounded.GridOn
import androidx.compose.material.icons.rounded.HdrOn
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.NightlightRound
import androidx.compose.material.icons.rounded.RawOn
import androidx.compose.material.icons.rounded.TripOrigin
import androidx.compose.material.icons.rounded.VideoStable
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.data.AspectRatioOption
import com.example.data.CameraHardwareCaps
import com.example.data.CameraUiState
import com.example.data.CompositionGrid
import com.example.data.MoreSubMode
import com.example.data.PrimaryMode
import com.example.data.ProParam
import com.example.data.ShootingMethod
import com.example.data.TimerOption
import com.example.data.VideoFrameRate
import com.example.data.VideoResolution
import com.example.ui.theme.AccentOrange
import com.example.ui.theme.GlassCircleFill
import com.example.ui.theme.GlassCircleStroke
import com.example.ui.theme.InterFontFamily
import com.example.ui.theme.MutedGrey
import com.example.ui.theme.PrimaryWhite
import com.example.ui.theme.ProDividerColor
import com.example.ui.theme.PureBlack
import com.example.ui.theme.SubtleWhite
import com.example.ui.theme.TickMajorColor
import com.example.ui.theme.TickMinorColor
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Screenshot 4: Frosted glass EV exposure pill slider with reset button left,
 * live numeric EV readout center-top, vertical ticks and fixed orange needle.
 */
@Composable
fun ExposureSliderPanel(
    evValue: Float,
    minEv: Float,
    maxEv: Float,
    backdropState: LiveBackdropState,
    onEvChange: (Float) -> Unit,
    onReset: () -> Unit,
    modifier: Modifier = Modifier
) {
    val haptics = LocalHapticFeedback.current
    val resetCd = stringResource(R.string.cd_reset)
    val isAdjusted = abs(evValue) > 0.05f
    var lastDetent by remember { mutableFloatStateOf(evValue) }
    val latestEv by rememberUpdatedState(evValue)
    val latestMinEv by rememberUpdatedState(minEv)
    val latestMaxEv by rememberUpdatedState(maxEv)
    val latestOnEvChange by rememberUpdatedState(onEvChange)

    FrostedGlassPanel(
        shape = CircleShape,
        backdropState = backdropState,
        topTint = Color(0x52606368),
        midTint = Color(0x7A2D3035),
        bottomTint = Color(0x9C1F2126),
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp)
            .height(78.dp)
            .testTag("exposure_slider_panel")
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(start = 18.dp, end = 24.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Left circular reset icon
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clickable(enabled = isAdjusted, onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onReset()
                    })
                    .semantics { contentDescription = resetCd }
                    .testTag("ev_reset_button"),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(if (isAdjusted) Color(0x38FFFFFF) else Color(0x1CFFFFFF))
                        .border(0.6.dp, Color(0x28FFFFFF), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    ResetArrowIcon(
                        color = if (isAdjusted) PrimaryWhite else Color(0x88FFFFFF),
                        size = 20.dp
                    )
                }
            }

            Spacer(modifier = Modifier.width(8.dp))

            // Right/Center EV value + draggable tick mark ruler
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        detectHorizontalDragGestures { _, dragAmount ->
                            val minE = latestMinEv
                            val maxE = latestMaxEv
                            val range = (maxE - minE).coerceAtLeast(1f)
                            val delta = -(dragAmount / (size.width * 0.72f)) * range
                            val next = (latestEv + delta).coerceIn(minE, maxE)
                            if (abs((next * 3f).roundToInt() - (lastDetent * 3f).roundToInt()) >= 1) {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                lastDetent = next
                            }
                            latestOnEvChange(next)
                        }
                    },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Text(
                    text = formatEv(evValue),
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.Medium,
                    fontSize = 16.sp,
                    color = PrimaryWhite
                )
                Spacer(modifier = Modifier.height(6.dp))
                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(24.dp)
                ) {
                    val w = size.width
                    val h = size.height
                    val centerX = w / 2f
                    val totalTicks = 24
                    val spacing = w / 16f
                    val evRange = (maxEv - minEv).coerceAtLeast(1f)
                    val evFraction = (evValue - minEv) / evRange - 0.5f
                    val shift = -evFraction * (spacing * 12f)

                    for (i in -totalTicks / 2..totalTicks / 2) {
                        val x = centerX + i * spacing + shift
                        if (x in 0f..w) {
                            val isMajor = i % 3 == 0
                            val edgeAlpha = (1f - abs(x - centerX) / (w * 0.55f)).coerceIn(0.15f, 1f)
                            val tickTop = if (isMajor) h * 0.16f else h * 0.28f
                            val tickBot = if (isMajor) h * 0.88f else h * 0.82f
                            drawLine(
                                color = (if (isMajor) TickMajorColor else TickMinorColor).copy(alpha = edgeAlpha),
                                start = Offset(x, tickTop),
                                end = Offset(x, tickBot),
                                strokeWidth = if (isMajor) 2.dp.toPx() else 1.3.dp.toPx(),
                                cap = StrokeCap.Round
                            )
                        }
                    }

                    // Fixed vibrant orange center indicator needle
                    drawLine(
                        color = AccentOrange,
                        start = Offset(centerX, 0f),
                        end = Offset(centerX, h),
                        strokeWidth = 2.4.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                }
            }
        }
    }
}

/**
 * Shared exact circular arc geometry between [ZoomArcDomeShape] and [ZoomArcDialPanel]
 * so the frosted dome clip edge, inner rim highlight, tick ruler, and curved focal labels
 * all lie concentrically on the same circle (Reference Screenshot 7).
 */
private data class ZoomArcGeometry(
    val cx: Float,
    val pivotY: Float,
    val radius: Float,
    val halfSweepDeg: Float
)

private fun computeZoomArcGeometry(width: Float, height: Float): ZoomArcGeometry {
    // Wide, flatter circular dome emerging cleanly from bottom corners (0, h) and (w, h)
    val rise = (height * 0.80f).coerceAtLeast(1f)
    val chordHalf = width / 2f
    val radius = (chordHalf * chordHalf + rise * rise) / (2f * rise)
    val pivotY = (height - rise) + radius
    val sinHalf = (chordHalf / radius).coerceIn(0f, 1f)
    val halfSweepDeg = (asin(sinHalf) * 180.0 / PI).toFloat()
    return ZoomArcGeometry(
        cx = chordHalf,
        pivotY = pivotY,
        radius = radius,
        halfSweepDeg = halfSweepDeg
    )
}

private val ZoomArcDomeShape = object : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val geom = computeZoomArcGeometry(size.width, size.height)
        val rect = Rect(
            left = geom.cx - geom.radius,
            top = geom.pivotY - geom.radius,
            right = geom.cx + geom.radius,
            bottom = geom.pivotY + geom.radius
        )
        val path = Path().apply {
            moveTo(0f, size.height)
            arcTo(
                rect = rect,
                startAngleDegrees = -90f - geom.halfSweepDeg,
                sweepAngleDegrees = geom.halfSweepDeg * 2f,
                forceMoveTo = false
            )
            lineTo(size.width, size.height)
            close()
        }
        return Outline.Generic(path)
    }
}

/**
 * Expanded circular-arc frosted glass Zoom Arc Dial whose ticks, dots, and focal labels span
 * 100% of the arc cleanly from start edge (minZoom) to end edge (maxZoom) — zero empty ends!
 * A glowing orange needle glides smoothly along the arc; supports both horizontal drag and tap.
 */
@Composable
fun ZoomArcDialPanel(
    zoomRatio: Float,
    minZoom: Float,
    maxZoom: Float,
    backdropState: LiveBackdropState,
    onZoomChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    onSwipeDownDismiss: () -> Unit = {}
) {
    FrostedGlassPanel(
        shape = ZoomArcDomeShape,
        backdropState = backdropState,
        topTint = Color(0x5252555A),
        midTint = Color(0x8824272B),
        bottomTint = Color(0xC2121316),
        shadowElevation = 18.dp,
        modifier = modifier
            .fillMaxWidth()
            .height(136.dp)
            .testTag("zoom_arc_dial_panel")
    ) {
        ZoomArcDialContent(
            zoomRatio = zoomRatio,
            minZoom = minZoom,
            maxZoom = maxZoom,
            onZoomChange = onZoomChange,
            onSwipeDownDismiss = onSwipeDownDismiss
        )
    }
}

@Composable
fun ZoomArcDialContent(
    zoomRatio: Float,
    minZoom: Float,
    maxZoom: Float,
    onZoomChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    onSwipeDownDismiss: () -> Unit = {}
) {
    val haptics = LocalHapticFeedback.current
    val measurer = rememberTextMeasurer()
    val safeMin = minZoom.coerceAtLeast(0.5f)
    val safeMax = maxZoom.coerceAtLeast(safeMin + 1.0f).coerceAtMost(20.0f)
    var lastMajor by remember { mutableFloatStateOf(zoomRatio) }
    val latestOnZoomChange by rememberUpdatedState(onZoomChange)
    val latestOnDismiss by rememberUpdatedState(onSwipeDownDismiss)

    // Always populate start (safeMin), balanced intermediates, and end (safeMax) so ZERO ends are empty
    val stops = remember(safeMin, safeMax) {
        val candidates = buildList {
            add(safeMin)
            val standard = if (safeMax <= 3.2f) {
                listOf(1.0f, 1.5f, 2.0f, 2.5f)
            } else {
                listOf(1.0f, 2.0f, 3.0f, 5.0f, 10.0f, 15.0f)
            }
            standard.forEach { z ->
                if (z > safeMin * 1.18f && z < safeMax * 0.84f) add(z)
            }
            add(safeMax)
        }
        val logMin = ln(safeMin)
        val logMax = ln(safeMax)
        val logRange = (logMax - logMin).coerceAtLeast(0.01f)
        // Filter out stops that would overlap too closely in log-space while preserving start & end
        val filtered = mutableListOf<Float>()
        candidates.forEachIndexed { idx, z ->
            val isEdge = idx == 0 || idx == candidates.lastIndex
            if (isEdge || filtered.all { abs(ln(z) - ln(it)) / logRange >= 0.16f }) {
                if (idx == candidates.lastIndex && filtered.size >= 2) {
                    val lastNonEdge = filtered.last()
                    if (abs(ln(z) - ln(lastNonEdge)) / logRange < 0.14f) {
                        filtered.removeAt(filtered.lastIndex)
                    }
                }
                filtered.add(z)
            }
        }
        filtered.map { z ->
            val rounded = if (abs(z - z.roundToInt()) < 0.08f) {
                "${z.roundToInt()}"
            } else {
                String.format(Locale.US, "%.1f", z)
            }
            val mm = when {
                abs(z - 0.6f) < 0.08f -> "16mm"
                abs(z - 1.0f) < 0.08f -> "24mm"
                abs(z - 2.0f) < 0.08f -> "48mm"
                abs(z - 5.0f) < 0.15f -> "120mm"
                else -> null
            }
            ZoomStop(z, rounded, mm)
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .pointerInput(safeMin, safeMax) {
                val logMin = ln(safeMin)
                val logMax = ln(safeMax)
                detectTapGestures { offset ->
                    val frac = ((offset.x - size.width * 0.06f) / (size.width * 0.88f)).coerceIn(0f, 1f)
                    val next = exp(logMin + frac * (logMax - logMin))
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    lastMajor = next
                    latestOnZoomChange(next)
                }
            }
            .pointerInput(safeMin, safeMax) {
                val logMin = ln(safeMin)
                val logMax = ln(safeMax)
                detectHorizontalDragGestures(
                    onDragStart = { startOffset ->
                        val frac = ((startOffset.x - size.width * 0.06f) / (size.width * 0.88f)).coerceIn(0f, 1f)
                        val next = exp(logMin + frac * (logMax - logMin))
                        lastMajor = next
                        latestOnZoomChange(next)
                    },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        val frac = ((change.position.x - size.width * 0.06f) / (size.width * 0.88f)).coerceIn(0f, 1f)
                        val next = exp(logMin + frac * (logMax - logMin))
                        if (abs(next - lastMajor) >= 0.08f) {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            lastMajor = next
                        }
                        latestOnZoomChange(next)
                    }
                )
            }
            .pointerInput(Unit) {
                var accumY = 0f
                detectVerticalDragGestures(
                    onDragStart = { accumY = 0f },
                    onVerticalDrag = { _, dragAmount ->
                        accumY += dragAmount
                        if (accumY > 72f) {
                            accumY = 0f
                            latestOnDismiss()
                        }
                    }
                )
            }
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val geom = computeZoomArcGeometry(w, h)
            val cx = geom.cx
            val pivotY = geom.pivotY
            val arcRadius = geom.radius
            val edgePadDeg = 4.2f
            val usableHalfDeg = (geom.halfSweepDeg - edgePadDeg).coerceAtLeast(18f)
            val logMin = ln(safeMin)
            val logMax = ln(safeMax)
            val logRange = (logMax - logMin).coerceAtLeast(0.01f)

            fun zoomToAngle(z: Float): Float {
                val frac = ((ln(z.coerceIn(safeMin, safeMax)) - logMin) / logRange).coerceIn(0f, 1f)
                return -usableHalfDeg + frac * (usableHalfDeg * 2f)
            }

            // Crisp concentric inner glass rim highlight along top circular edge
            val rimRadius = arcRadius - 0.8.dp.toPx()
            val innerArcRect = Rect(
                left = cx - rimRadius,
                top = pivotY - rimRadius,
                right = cx + rimRadius,
                bottom = pivotY + rimRadius
            )
            drawArc(
                color = Color(0x42FFFFFF),
                startAngle = -90f - geom.halfSweepDeg,
                sweepAngle = geom.halfSweepDeg * 2f,
                useCenter = false,
                topLeft = innerArcRect.topLeft,
                size = innerArcRect.size,
                style = Stroke(width = 1.dp.toPx())
            )

            // Full edge-to-edge tick ruler spanning 100% of the arc (start to end!)
            val totalTicks = 56
            val outerR = arcRadius - 8.dp.toPx()
            for (i in 0..totalTicks) {
                val frac = i.toFloat() / totalTicks
                val angleDeg = -usableHalfDeg + frac * (usableHalfDeg * 2f)
                val zVal = exp(logMin + frac * logRange)
                val isStopTick = i == 0 || i == totalTicks || stops.any { abs(ln(it.zoom) - ln(zVal)) / logRange < 0.022f }
                val isMidTick = !isStopTick && i % 4 == 0
                val innerR = when {
                    isStopTick -> outerR - 17.dp.toPx()
                    isMidTick -> outerR - 12.dp.toPx()
                    else -> outerR - 8.dp.toPx()
                }
                val nearNeedle = abs(angleDeg - zoomToAngle(zoomRatio)) < 2.2f
                val alpha = if (nearNeedle) 0.25f else if (isStopTick) 0.95f else if (isMidTick) 0.72f else 0.45f

                rotate(angleDeg, pivot = Offset(cx, pivotY)) {
                    drawLine(
                        color = (if (isStopTick) TickMajorColor else TickMinorColor).copy(alpha = alpha),
                        start = Offset(cx, pivotY - outerR),
                        end = Offset(cx, pivotY - innerR),
                        strokeWidth = if (isStopTick) 2.dp.toPx() else if (isMidTick) 1.3.dp.toPx() else 1.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                }
            }

            // Focal stop labels distributed evenly from VERY START (left edge) to VERY END (right edge)
            val labelBandRadius = arcRadius - 42.dp.toPx()
            val mmBandRadius = arcRadius - 56.dp.toPx()
            stops.forEachIndexed { idx, stop ->
                val angleDeg = zoomToAngle(stop.zoom)
                val rad = (angleDeg - 90f) * PI / 180.0
                val lx = cx + cos(rad).toFloat() * labelBandRadius
                val ly = pivotY + sin(rad).toFloat() * labelBandRadius
                val isActiveStop = abs(ln(stop.zoom) - ln(zoomRatio.coerceIn(safeMin, safeMax))) / logRange < 0.055f

                val mainLayout = measurer.measure(
                    text = stop.label,
                    style = TextStyle(
                        fontFamily = InterFontFamily,
                        fontWeight = if (isActiveStop) FontWeight.Bold else FontWeight.SemiBold,
                        fontSize = if (isActiveStop) 14.5.sp else 13.5.sp,
                        color = if (isActiveStop) AccentOrange else PrimaryWhite.copy(alpha = 0.92f)
                    )
                )
                rotate(angleDeg * 0.55f, pivot = Offset(lx, ly)) {
                    drawText(
                        textLayoutResult = mainLayout,
                        topLeft = Offset(lx - mainLayout.size.width / 2f, ly - mainLayout.size.height / 2f)
                    )
                }

                if (stop.mmLabel != null && idx > 0 && idx < stops.lastIndex) {
                    val mx = cx + cos(rad).toFloat() * mmBandRadius
                    val my = pivotY + sin(rad).toFloat() * mmBandRadius
                    val mmLayout = measurer.measure(
                        text = stop.mmLabel,
                        style = TextStyle(
                            fontFamily = InterFontFamily,
                            fontWeight = FontWeight.Medium,
                            fontSize = 9.5.sp,
                            color = if (isActiveStop) AccentOrange.copy(alpha = 0.85f) else Color(0xFFC2C6CC).copy(alpha = 0.78f)
                        )
                    )
                    rotate(angleDeg * 0.55f, pivot = Offset(mx, my)) {
                        drawText(
                            textLayoutResult = mmLayout,
                            topLeft = Offset(mx - mmLayout.size.width / 2f, my - mmLayout.size.height / 2f)
                        )
                    }
                }
            }

            // Sliding glowing orange indicator needle along the exact arc
            val needleAngle = zoomToAngle(zoomRatio)
            rotate(needleAngle, pivot = Offset(cx, pivotY)) {
                drawLine(
                    color = AccentOrange.copy(alpha = 0.42f),
                    start = Offset(cx, pivotY - (arcRadius - 3.dp.toPx())),
                    end = Offset(cx, pivotY - (arcRadius - 31.dp.toPx())),
                    strokeWidth = 6.dp.toPx(),
                    cap = StrokeCap.Round
                )
                drawLine(
                    color = AccentOrange,
                    start = Offset(cx, pivotY - (arcRadius - 4.dp.toPx())),
                    end = Offset(cx, pivotY - (arcRadius - 30.dp.toPx())),
                    strokeWidth = 2.8.dp.toPx(),
                    cap = StrokeCap.Round
                )
                drawCircle(
                    color = AccentOrange,
                    radius = 3.2.dp.toPx(),
                    center = Offset(cx, pivotY - (arcRadius - 30.dp.toPx()))
                )
            }

            // Bold active live orange zoom readout cleanly centered in the lower dome (never overlaps labels!)
            val activeText = formatZoomPill(zoomRatio)
            val activeLayout = measurer.measure(
                text = activeText,
                style = TextStyle(
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.Bold,
                    fontSize = 19.sp,
                    color = AccentOrange
                )
            )
            drawText(
                textLayoutResult = activeLayout,
                topLeft = Offset(
                    cx - activeLayout.size.width / 2f,
                    h - activeLayout.size.height - 14.dp.toPx()
                )
            )
        }
    }
}

private data class ZoomStop(val zoom: Float, val label: String, val mmLabel: String?)

/**
 * Screenshot 3: Video Resolution & Frame Rate frosted glass popover at top of preview.
 */
@Composable
fun VideoQualityPanel(
    resolution: VideoResolution,
    frameRate: VideoFrameRate,
    caps: CameraHardwareCaps,
    backdropState: LiveBackdropState,
    onSelectResolution: (VideoResolution) -> Unit,
    onSelectFrameRate: (VideoFrameRate) -> Unit,
    modifier: Modifier = Modifier,
    onSwipeUpDismiss: () -> Unit = {}
) {
    FrostedGlassPanel(
        shape = RoundedCornerShape(26.dp),
        backdropState = backdropState,
        topTint = Color(0x5252565E),
        midTint = Color(0x8830343B),
        bottomTint = Color(0xAA26292E),
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp)
            .testTag("video_quality_panel")
    ) {
        VideoQualityPanelContent(
            resolution = resolution,
            frameRate = frameRate,
            caps = caps,
            onSelectResolution = onSelectResolution,
            onSelectFrameRate = onSelectFrameRate,
            onSwipeUpDismiss = onSwipeUpDismiss
        )
    }
}

@Composable
fun VideoQualityPanelContent(
    resolution: VideoResolution,
    frameRate: VideoFrameRate,
    caps: CameraHardwareCaps,
    onSelectResolution: (VideoResolution) -> Unit,
    onSelectFrameRate: (VideoFrameRate) -> Unit,
    modifier: Modifier = Modifier,
    onSwipeUpDismiss: () -> Unit = {}
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .pointerInput(Unit) {
                var accumY = 0f
                detectVerticalDragGestures(
                    onDragStart = { accumY = 0f },
                    onVerticalDrag = { _, dragAmount ->
                        accumY += dragAmount
                        if (accumY < -52f) {
                            accumY = 0f
                            onSwipeUpDismiss()
                        }
                    }
                )
            }
            .padding(horizontal = 24.dp, vertical = 22.dp)
            .testTag("video_quality_panel_content"),
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        // Row 1: Device-verified Resolution list only (never show unsupported 4K)
        val availableRes = caps.supportedVideoResolutions.ifEmpty {
            listOf(VideoResolution.RES_720P, VideoResolution.RES_1080P)
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.label_resolution),
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.Normal,
                fontSize = 14.sp,
                color = SubtleWhite,
                modifier = Modifier.width(92.dp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Row(
                modifier = Modifier.weight(1f),
                horizontalArrangement = if (availableRes.size >= 3) Arrangement.SpaceBetween else Arrangement.spacedBy(28.dp)
            ) {
                availableRes.forEach { res ->
                    val selected = res == resolution
                    Text(
                        text = res.label,
                        fontFamily = InterFontFamily,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        fontSize = 15.sp,
                        color = if (selected) AccentOrange else PrimaryWhite,
                        modifier = Modifier
                            .clip(CircleShape)
                            .clickable { onSelectResolution(res) }
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                            .testTag("video_res_${res.name.lowercase(Locale.US)}")
                    )
                }
            }
        }

        // Row 2: Device-verified Frame rate list for the active resolution only
        val availableFps = caps.supportedFpsByRes[resolution].orEmpty().ifEmpty {
            listOf(VideoFrameRate.FPS_30)
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.label_frame_rate),
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.Normal,
                fontSize = 14.sp,
                color = SubtleWhite,
                modifier = Modifier.width(92.dp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Row(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(28.dp)
            ) {
                availableFps.forEach { fps ->
                    val selected = fps == frameRate
                    Text(
                        text = fps.label,
                        fontFamily = InterFontFamily,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        fontSize = 15.sp,
                        color = if (selected) AccentOrange else PrimaryWhite,
                        modifier = Modifier
                            .clip(CircleShape)
                            .clickable { onSelectFrameRate(fps) }
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                            .testTag("video_fps_${fps.value}")
                    )
                }
            }
        }
    }
}

private data class QuickSettingEntry(
    val label: String,
    val active: Boolean,
    val enabled: Boolean = true,
    val testTag: String,
    val onClick: () -> Unit,
    val content: @Composable (Color) -> Unit
)

/**
 * Mode-specific Six-dot Quick Settings frosted glass panel matching the user's screenshot:
 * - Selected options feature a solid glowing orange orb with soft radial halo + dark crisp icon/text!
 * - Zero extra little floating black badges or sub-picker popups — current value (e.g. 4:3, 16:9,
 *   HDR AUTO, 3s, PALM, 3×3) displays directly inside the circle itself.
 */
@Composable
fun QuickSettingsPanel(
    state: CameraUiState,
    backdropState: LiveBackdropState,
    onAspectRatioClick: () -> Unit,
    onHdrToggle: () -> Unit,
    onActionModeToggle: () -> Unit,
    onTimerClick: () -> Unit,
    onShootingMethodsClick: () -> Unit,
    onStabilizationToggle: () -> Unit,
    onLowLightVideoToggle: () -> Unit,
    onGridCycle: () -> Unit,
    onAudioToggle: () -> Unit,
    onRawToggle: () -> Unit,
    onPortraitBlurClick: () -> Unit,
    onNightFramesClick: () -> Unit,
    onNightTripodToggle: () -> Unit,
    onSettingsClick: () -> Unit,
    modifier: Modifier = Modifier,
    onSwipeDownDismiss: () -> Unit = {}
) {
    FrostedGlassPanel(
        shape = RoundedCornerShape(32.dp),
        backdropState = backdropState,
        topTint = Color(0x585E6166),
        midTint = Color(0x90282A2E),
        bottomTint = Color(0xD9101114),
        shadowElevation = 20.dp,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .testTag("quick_settings_panel")
    ) {
        QuickSettingsPanelContent(
            state = state,
            onAspectRatioClick = onAspectRatioClick,
            onHdrToggle = onHdrToggle,
            onActionModeToggle = onActionModeToggle,
            onTimerClick = onTimerClick,
            onShootingMethodsClick = onShootingMethodsClick,
            onStabilizationToggle = onStabilizationToggle,
            onLowLightVideoToggle = onLowLightVideoToggle,
            onGridCycle = onGridCycle,
            onAudioToggle = onAudioToggle,
            onRawToggle = onRawToggle,
            onPortraitBlurClick = onPortraitBlurClick,
            onNightFramesClick = onNightFramesClick,
            onNightTripodToggle = onNightTripodToggle,
            onSettingsClick = onSettingsClick,
            onSwipeDownDismiss = onSwipeDownDismiss
        )
    }
}

@Composable
fun QuickSettingsPanelContent(
    state: CameraUiState,
    onAspectRatioClick: () -> Unit,
    onHdrToggle: () -> Unit,
    onActionModeToggle: () -> Unit,
    onTimerClick: () -> Unit,
    onShootingMethodsClick: () -> Unit,
    onStabilizationToggle: () -> Unit,
    onLowLightVideoToggle: () -> Unit,
    onGridCycle: () -> Unit,
    onAudioToggle: () -> Unit,
    onRawToggle: () -> Unit,
    onPortraitBlurClick: () -> Unit,
    onNightFramesClick: () -> Unit,
    onNightTripodToggle: () -> Unit,
    onSettingsClick: () -> Unit,
    modifier: Modifier = Modifier,
    onSwipeDownDismiss: () -> Unit = {}
) {
    val aspectItem = QuickSettingEntry(
        label = stringResource(R.string.quick_aspect_ratio),
        active = state.aspectRatio != AspectRatioOption.RATIO_4_3,
        testTag = "quick_aspect_ratio",
        onClick = onAspectRatioClick
    ) { tint ->
        Text(
            text = if (state.aspectRatio == AspectRatioOption.FULL) "FULL" else state.aspectRatio.label,
            fontFamily = InterFontFamily,
            fontWeight = FontWeight.Bold,
            fontSize = if (state.aspectRatio == AspectRatioOption.FULL) 11.5.sp else 14.sp,
            letterSpacing = 0.2.sp,
            color = tint,
            maxLines = 1,
            softWrap = false
        )
    }

    val hdrItem = QuickSettingEntry(
        label = stringResource(R.string.quick_hdr),
        active = state.settings.hdrEnabled,
        testTag = "quick_hdr",
        onClick = onHdrToggle
    ) { tint ->
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = "HDR",
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.ExtraBold,
                fontSize = 12.sp,
                lineHeight = 12.sp,
                letterSpacing = 0.3.sp,
                color = tint,
                maxLines = 1
            )
            Text(
                text = if (state.settings.hdrEnabled) "AUTO" else "OFF",
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.Bold,
                fontSize = 8.sp,
                lineHeight = 9.sp,
                letterSpacing = 0.3.sp,
                color = tint.copy(alpha = 0.9f),
                maxLines = 1
            )
        }
    }

    val actionItem = QuickSettingEntry(
        label = stringResource(R.string.quick_action_mode),
        active = state.actionModeEnabled,
        testTag = "quick_action_mode",
        onClick = onActionModeToggle
    ) { tint -> ActionModeRunnerIcon(color = tint, size = 25.dp) }

    val timerItem = QuickSettingEntry(
        label = stringResource(R.string.quick_timer),
        active = state.timerOption != TimerOption.OFF,
        testTag = "quick_timer",
        onClick = onTimerClick
    ) { tint ->
        if (state.timerOption == TimerOption.OFF) {
            StopwatchTimerIcon(color = tint, size = 24.dp)
        } else {
            Text(
                text = state.timerOption.label,
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.Bold,
                fontSize = 15.sp,
                color = tint,
                maxLines = 1
            )
        }
    }

    val shootingItem = QuickSettingEntry(
        label = stringResource(R.string.quick_shooting_methods),
        active = state.shootingMethod != ShootingMethod.TAP,
        testTag = "quick_shooting_methods",
        onClick = onShootingMethodsClick
    ) { tint ->
        if (state.shootingMethod == ShootingMethod.TAP) {
            ShootingMethodsIcon(color = tint, size = 24.dp)
        } else {
            Text(
                text = state.shootingMethod.label.uppercase(Locale.US),
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.Bold,
                fontSize = 10.5.sp,
                letterSpacing = 0.3.sp,
                color = tint,
                maxLines = 1
            )
        }
    }

    val stabItem = QuickSettingEntry(
        label = stringResource(R.string.quick_stabilization),
        active = state.settings.videoStabilization && state.hardwareCaps.supportsVideoStabilization,
        enabled = state.hardwareCaps.supportsVideoStabilization,
        testTag = "quick_stabilization",
        onClick = onStabilizationToggle
    ) { tint -> Icon(Icons.Rounded.VideoStable, contentDescription = null, tint = tint, modifier = Modifier.size(24.dp)) }

    val lowLightItem = QuickSettingEntry(
        label = stringResource(R.string.quick_low_light),
        active = state.lowLightVideoBoost,
        testTag = "quick_low_light_video",
        onClick = onLowLightVideoToggle
    ) { tint -> Icon(Icons.Rounded.NightlightRound, contentDescription = null, tint = tint, modifier = Modifier.size(23.dp)) }

    val gridItem = QuickSettingEntry(
        label = stringResource(R.string.quick_grid),
        active = state.settings.compositionGrid != CompositionGrid.OFF,
        testTag = "quick_grid",
        onClick = onGridCycle
    ) { tint ->
        when (state.settings.compositionGrid) {
            CompositionGrid.OFF -> Icon(Icons.Rounded.GridOn, contentDescription = null, tint = tint, modifier = Modifier.size(23.dp))
            CompositionGrid.GRID_3X3 -> Text("3×3", fontFamily = InterFontFamily, fontWeight = FontWeight.Bold, fontSize = 13.5.sp, color = tint, maxLines = 1)
            CompositionGrid.GOLDEN_RATIO -> Text("PHI", fontFamily = InterFontFamily, fontWeight = FontWeight.Bold, fontSize = 12.5.sp, color = tint, maxLines = 1)
            CompositionGrid.DIAGONAL -> Text("DIAG", fontFamily = InterFontFamily, fontWeight = FontWeight.Bold, fontSize = 11.5.sp, color = tint, maxLines = 1)
        }
    }

    val audioItem = QuickSettingEntry(
        label = stringResource(R.string.quick_audio),
        active = state.settings.recordAudio,
        testTag = "quick_audio",
        onClick = onAudioToggle
    ) { tint ->
        Icon(
            if (state.settings.recordAudio) Icons.Rounded.Mic else Icons.Rounded.MicOff,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(24.dp)
        )
    }

    val rawItem = QuickSettingEntry(
        label = stringResource(R.string.quick_raw),
        active = state.settings.saveRawInPro && state.hardwareCaps.supportsRawSensor,
        enabled = state.hardwareCaps.supportsRawSensor,
        testTag = "quick_raw",
        onClick = onRawToggle
    ) { tint ->
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text("RAW", fontFamily = InterFontFamily, fontWeight = FontWeight.ExtraBold, fontSize = 11.5.sp, lineHeight = 12.sp, color = tint)
            Text(
                if (!state.hardwareCaps.supportsRawSensor) "N/A" else if (state.settings.saveRawInPro) "DNG" else "JPG",
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.Bold,
                fontSize = 8.sp,
                lineHeight = 9.sp,
                color = tint.copy(alpha = 0.88f)
            )
        }
    }

    val blurItem = QuickSettingEntry(
        label = stringResource(R.string.quick_blur_level),
        active = state.portraitBlurLevel > 0.05f,
        testTag = "quick_blur_level",
        onClick = onPortraitBlurClick
    ) { tint ->
        val label = when {
            state.portraitBlurLevel < 0.05f -> null
            state.portraitBlurLevel < 0.45f -> "LOW"
            state.portraitBlurLevel < 0.8f -> "MED"
            else -> "HIGH"
        }
        if (label == null) {
            Icon(Icons.Rounded.BlurOn, contentDescription = null, tint = tint, modifier = Modifier.size(24.dp))
        } else {
            Text(label, fontFamily = InterFontFamily, fontWeight = FontWeight.Bold, fontSize = 12.sp, color = tint, maxLines = 1)
        }
    }

    val nightFramesItem = QuickSettingEntry(
        label = stringResource(R.string.quick_night_frames),
        active = true,
        testTag = "quick_night_frames",
        onClick = onNightFramesClick
    ) { tint ->
        Text(
            text = "${state.nightBurstFrames}f",
            fontFamily = InterFontFamily,
            fontWeight = FontWeight.Bold,
            fontSize = 15.sp,
            color = tint,
            maxLines = 1
        )
    }

    val tripodItem = QuickSettingEntry(
        label = stringResource(R.string.quick_tripod),
        active = state.nightTripodMode,
        testTag = "quick_tripod",
        onClick = onNightTripodToggle
    ) { tint -> Icon(Icons.Rounded.TripOrigin, contentDescription = null, tint = tint, modifier = Modifier.size(23.dp)) }

    val settingsItem = QuickSettingEntry(
        label = stringResource(R.string.quick_settings),
        active = false,
        testTag = "quick_open_settings",
        onClick = onSettingsClick
    ) { tint -> SettingsGearIcon(color = tint, size = 24.dp) }

    val items: List<QuickSettingEntry> = when {
        state.activeMoreSubMode == MoreSubMode.NIGHT -> listOf(
            nightFramesItem, tripodItem, aspectItem, timerItem, gridItem, settingsItem
        )
        state.activeMoreSubMode == MoreSubMode.PRO_VIDEO -> listOf(
            stabItem, lowLightItem, gridItem, audioItem, timerItem, settingsItem
        )
        state.activeMoreSubMode == MoreSubMode.SLO_MO || state.activeMoreSubMode == MoreSubMode.TIME_LAPSE -> listOf(
            stabItem, gridItem, timerItem, settingsItem
        )
        state.activeMoreSubMode == MoreSubMode.HI_RES ||
            state.activeMoreSubMode == MoreSubMode.MACRO ||
            state.activeMoreSubMode == MoreSubMode.TEXT ||
            state.activeMoreSubMode == MoreSubMode.TILT_SHIFT ||
            state.activeMoreSubMode == MoreSubMode.PANO -> listOf(
            aspectItem, gridItem, timerItem, settingsItem
        )
        state.primaryMode == PrimaryMode.VIDEO -> listOf(
            stabItem, lowLightItem, gridItem, audioItem, timerItem, settingsItem
        )
        state.primaryMode == PrimaryMode.PORTRAIT -> listOf(
            blurItem, aspectItem, hdrItem, timerItem, gridItem, settingsItem
        )
        state.primaryMode == PrimaryMode.PRO -> listOf(
            rawItem, gridItem, aspectItem, timerItem, settingsItem
        )
        else -> listOf(
            aspectItem, actionItem, hdrItem, timerItem, shootingItem, settingsItem
        )
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .pointerInput(Unit) {
                var accumY = 0f
                detectVerticalDragGestures(
                    onDragStart = { accumY = 0f },
                    onVerticalDrag = { _, dragAmount ->
                        accumY += dragAmount
                        if (accumY > 56f) {
                            accumY = 0f
                            onSwipeDownDismiss()
                        }
                    }
                )
            }
            .padding(horizontal = 16.dp, vertical = 22.dp)
            .testTag("quick_settings_panel_content"),
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        items.chunked(4).forEach { rowItems ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Start
            ) {
                rowItems.forEach { entry ->
                    QuickSettingCircleItem(
                        label = entry.label,
                        active = entry.active,
                        enabled = entry.enabled,
                        onClick = entry.onClick,
                        testTag = entry.testTag,
                        modifier = Modifier.weight(1f),
                        content = entry.content
                    )
                }
                repeat(4 - rowItems.size) {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

/**
 * Matches the user's screenshot 1:1:
 * When selected/active, renders a vibrant glowing orange orb with soft radial halo glow
 * and crisp dark icon/text inside. No extra little badge pills underneath or on top.
 */
@Composable
private fun QuickSettingCircleItem(
    label: String,
    active: Boolean,
    onClick: () -> Unit,
    testTag: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable (Color) -> Unit
) {
    val contentTint by animateColorAsState(
        targetValue = when {
            !enabled -> PrimaryWhite.copy(alpha = 0.36f)
            active -> Color(0xFF1A0D02)
            else -> PrimaryWhite
        },
        label = "quick_circle_tint"
    )

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 4.dp)
            .testTag(testTag),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier.size(64.dp),
            contentAlignment = Alignment.Center
        ) {
            if (active && enabled) {
                // Soft orange radial halo matching screenshot glow
                Canvas(modifier = Modifier.fillMaxSize()) {
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(
                                Color(0x99FF7E15),
                                Color(0x38FF7E15),
                                Color.Transparent
                            ),
                            radius = size.minDimension * 0.56f
                        )
                    )
                }
            }

            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(CircleShape)
                    .background(
                        brush = if (active && enabled) {
                            Brush.radialGradient(
                                colors = listOf(
                                    Color(0xFFFFA542),
                                    Color(0xFFFF7E15),
                                    Color(0xFFE65C00)
                                )
                            )
                        } else {
                            Brush.verticalGradient(
                                colors = if (!enabled) {
                                    listOf(GlassCircleFill.copy(alpha = 0.25f), GlassCircleFill.copy(alpha = 0.20f))
                                } else {
                                    listOf(Color(0x40FFFFFF), Color(0x2AFFFFFF))
                                }
                            )
                        }
                    )
                    .border(
                        width = if (active && enabled) 1.dp else 0.75.dp,
                        color = if (active && enabled) Color(0x88FFC98A) else GlassCircleStroke,
                        shape = CircleShape
                    ),
                contentAlignment = Alignment.Center
            ) {
                content(contentTint)
            }
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = label,
            fontFamily = InterFontFamily,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
            fontSize = 11.sp,
            lineHeight = 13.sp,
            color = PrimaryWhite,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 2.dp)
        )
    }
}

/**
 * Compact frosted sub-picker for Aspect ratio / Timer / Shooting methods.
 */
@Composable
fun GlassChipPickerPanel(
    title: String,
    options: List<Pair<String, Boolean>>,
    backdropState: LiveBackdropState,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    FrostedGlassPanel(
        shape = RoundedCornerShape(28.dp),
        backdropState = backdropState,
        topTint = Color(0x585E6166),
        midTint = Color(0x90282A2E),
        bottomTint = Color(0xCC121316),
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                text = title,
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.Medium,
                fontSize = 13.sp,
                color = SubtleWhite
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                options.forEachIndexed { index, (label, selected) ->
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(if (selected) AccentOrange.copy(alpha = 0.22f) else Color(0x22FFFFFF))
                            .border(
                                0.7.dp,
                                if (selected) AccentOrange else Color(0x30FFFFFF),
                                CircleShape
                            )
                            .clickable { onSelect(index) }
                            .padding(horizontal = 18.dp, vertical = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = label,
                            fontFamily = InterFontFamily,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            fontSize = 14.sp,
                            color = if (selected) AccentOrange else PrimaryWhite
                        )
                    }
                }
            }
        }
    }
}

/**
 * Screenshot 6: Large frosted glass MORE panel with exact 4-column grid:
 *   NIGHT      HI-RES     PANO        MACRO
 *   PRO VIDEO  SLO-MO     TIME-LAPSE  TEXT
 *   TILT-SHIFT
 */
@Composable
fun MoreModesPanel(
    backdropState: LiveBackdropState,
    onSelectSubMode: (MoreSubMode) -> Unit,
    modifier: Modifier = Modifier
) {
    FrostedGlassPanel(
        shape = RoundedCornerShape(32.dp),
        backdropState = backdropState,
        topTint = Color(0x5E62656A),
        midTint = Color(0x9C2B2D32),
        bottomTint = Color(0xE80A0A0C),
        shadowElevation = 22.dp,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp)
            .testTag("more_modes_panel")
    ) {
        MoreModesPanelContent(onSelectSubMode = onSelectSubMode)
    }
}

@Composable
fun MoreModesPanelContent(
    onSelectSubMode: (MoreSubMode) -> Unit,
    modifier: Modifier = Modifier
) {
    val rows = remember {
        listOf(
            listOf(MoreSubMode.NIGHT, MoreSubMode.HI_RES, MoreSubMode.PANO, MoreSubMode.MACRO),
            listOf(MoreSubMode.PRO_VIDEO, MoreSubMode.SLO_MO, MoreSubMode.TIME_LAPSE, MoreSubMode.TEXT),
            listOf(MoreSubMode.TILT_SHIFT, null, null, null)
        )
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 28.dp)
            .testTag("more_modes_panel_content"),
        verticalArrangement = Arrangement.spacedBy(34.dp)
    ) {
        rows.forEach { rowItems ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                rowItems.forEach { mode ->
                    if (mode == null) {
                        Spacer(modifier = Modifier.weight(1f))
                    } else {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(16.dp))
                                .clickable { onSelectSubMode(mode) }
                                .padding(vertical = 6.dp)
                                .testTag("more_mode_${mode.name.lowercase(Locale.US)}"),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            MoreModeIcon(mode = mode, color = PrimaryWhite, size = 34.dp)
                            Spacer(modifier = Modifier.height(10.dp))
                            Text(
                                text = stringResource(mode.labelRes),
                                fontFamily = InterFontFamily,
                                fontWeight = FontWeight.Medium,
                                fontSize = 11.5.sp,
                                letterSpacing = 0.2.sp,
                                color = PrimaryWhite,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Visible,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }
            }
        }
        Spacer(modifier = Modifier.height(36.dp))
    }
}

/**
 * Screenshot 2: PRO manual control strip at bottom of preview:
 *   (↻) | (A) ISO 100 | (A) Shutter 1/50 | EV 0.0 | (A) Focus 0.00 | (A) WB 2000
 */
@Composable
fun ProControlStrip(
    state: CameraUiState,
    sliderOpen: Boolean,
    onSelectParam: (ProParam) -> Unit,
    onResetAll: () -> Unit,
    modifier: Modifier = Modifier
) {
    val resetCd = stringResource(R.string.cd_reset)
    val anyManual = !state.isoAuto || !state.shutterAuto || abs(state.evValue) > 0.05f ||
        !state.focusAuto || !state.wbAuto

    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    listOf(Color.Transparent, Color(0x99000000), Color(0xCC000000))
                )
            )
            .padding(start = 14.dp, end = 10.dp, top = 8.dp, bottom = 10.dp)
            .testTag("pro_control_strip"),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Left circular Reset button
        Box(
            modifier = Modifier
                .size(44.dp)
                .clickable(onClick = onResetAll)
                .semantics { contentDescription = resetCd }
                .testTag("pro_reset_button"),
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(if (anyManual) Color(0x553A3C40) else Color(0x382A2C30)),
                contentAlignment = Alignment.Center
            ) {
                ResetArrowIcon(
                    color = if (anyManual) PrimaryWhite else Color(0x70FFFFFF),
                    size = 18.dp
                )
            }
        }

        val items = listOf(
            ProStripItem(ProParam.ISO, state.isoAuto, state.isoValue.toString()),
            ProStripItem(ProParam.SHUTTER, state.shutterAuto, "1/${state.shutterSpeedDenom}"),
            ProStripItem(ProParam.EV, true, formatEv(state.evValue)),
            ProStripItem(ProParam.FOCUS, state.focusAuto, String.format(Locale.US, "%.2f", state.focusValue)),
            ProStripItem(ProParam.WB, state.wbAuto, state.wbKelvin.toString())
        )

        items.forEachIndexed { idx, item ->
            // Subtle vertical hairline divider matching Screenshot 2
            Box(
                modifier = Modifier
                    .width(0.8.dp)
                    .height(16.dp)
                    .background(ProDividerColor)
            )

            val isSelected = sliderOpen && state.selectedProParam == item.param
            val isManualOrActive = when (item.param) {
                ProParam.EV -> abs(state.evValue) > 0.05f
                else -> !item.isAuto
            }
            val accent = isSelected || isManualOrActive

            Column(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { onSelectParam(item.param) }
                    .padding(vertical = 4.dp)
                    .testTag("pro_param_${item.param.name.lowercase(Locale.US)}"),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    if (item.param.hasAuto) {
                        Box(
                            modifier = Modifier
                                .size(13.dp)
                                .clip(CircleShape)
                                .background(
                                    if (item.isAuto) PrimaryWhite else AccentOrange
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = if (item.isAuto) "A" else "M",
                                fontFamily = InterFontFamily,
                                fontWeight = FontWeight.Bold,
                                fontSize = 8.5.sp,
                                lineHeight = 9.sp,
                                color = PureBlack
                            )
                        }
                    }
                    Text(
                        text = item.param.label,
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.Medium,
                        fontSize = 10.sp,
                        color = if (accent) AccentOrange else PrimaryWhite,
                        maxLines = 1
                    )
                }
                Text(
                    text = item.valueText,
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp,
                    color = if (accent) AccentOrange else PrimaryWhite,
                    maxLines = 1
                )
            }
        }
    }
}

private data class ProStripItem(val param: ProParam, val isAuto: Boolean, val valueText: String)

/**
 * Interactive frosted glass slider for adjusting the active PRO parameter (ISO/Shutter/EV/Focus/WB).
 */
@Composable
fun ProValueSliderPanel(
    state: CameraUiState,
    backdropState: LiveBackdropState,
    onToggleAuto: (ProParam) -> Unit,
    onChangeIso: (Int) -> Unit,
    onChangeShutterDenom: (Int) -> Unit,
    onChangeEv: (Float) -> Unit,
    onChangeFocus: (Float) -> Unit,
    onChangeWb: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val haptics = LocalHapticFeedback.current
    val param = state.selectedProParam
    val caps = state.hardwareCaps

    val (valueLabel, fraction, isAuto) = when (param) {
        ProParam.ISO -> {
            val f = ((state.isoValue - caps.isoMin).toFloat() / (caps.isoMax - caps.isoMin).coerceAtLeast(1))
                .coerceIn(0f, 1f)
            Triple("ISO ${state.isoValue}", f, state.isoAuto)
        }
        ProParam.SHUTTER -> {
            val denoms = listOf(4, 8, 15, 30, 50, 60, 100, 125, 250, 500, 1000, 2000, 4000)
            val idx = denoms.indexOfFirst { it >= state.shutterSpeedDenom }.takeIf { it >= 0 } ?: 4
            Triple("1/${state.shutterSpeedDenom}s", idx.toFloat() / (denoms.size - 1), state.shutterAuto)
        }
        ProParam.EV -> {
            val minEv = caps.evMinIndex * caps.evStep
            val maxEv = caps.evMaxIndex * caps.evStep
            val f = ((state.evValue - minEv) / (maxEv - minEv).coerceAtLeast(0.5f)).coerceIn(0f, 1f)
            Triple("EV ${formatEv(state.evValue)}", f, false)
        }
        ProParam.FOCUS -> Triple(
            String.format(Locale.US, "Focus %.2f", state.focusValue),
            state.focusValue.coerceIn(0f, 1f),
            state.focusAuto
        )
        ProParam.WB -> Triple(
            "${state.wbKelvin}K",
            ((state.wbKelvin - 2000f) / 6000f).coerceIn(0f, 1f),
            state.wbAuto
        )
    }

    FrostedGlassPanel(
        shape = RoundedCornerShape(26.dp),
        backdropState = backdropState,
        topTint = Color(0x5256595E),
        midTint = Color(0x8824262A),
        bottomTint = Color(0xB816171A),
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .height(74.dp)
            .testTag("pro_value_slider_panel")
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (param.hasAuto) {
                Box(
                    modifier = Modifier
                        .height(34.dp)
                        .clip(CircleShape)
                        .background(if (isAuto) AccentOrange else Color(0x2EFFFFFF))
                        .clickable {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onToggleAuto(param)
                        }
                        .padding(horizontal = 14.dp)
                        .testTag("pro_auto_toggle"),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "AUTO",
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.Bold,
                        fontSize = 11.sp,
                        color = if (isAuto) PureBlack else PrimaryWhite
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
            }

            val latestFraction by rememberUpdatedState(fraction)
            val latestParam by rememberUpdatedState(param)
            val latestCaps by rememberUpdatedState(caps)
            val latestOnIso by rememberUpdatedState(onChangeIso)
            val latestOnShutter by rememberUpdatedState(onChangeShutterDenom)
            val latestOnEv by rememberUpdatedState(onChangeEv)
            val latestOnFocus by rememberUpdatedState(onChangeFocus)
            val latestOnWb by rememberUpdatedState(onChangeWb)

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        detectHorizontalDragGestures { _, dragAmount ->
                            val curParam = latestParam
                            val curCaps = latestCaps
                            val delta = dragAmount / (size.width * 0.9f)
                            val next = (latestFraction + delta).coerceIn(0f, 1f)
                            when (curParam) {
                                ProParam.ISO -> {
                                    val iso = (curCaps.isoMin + next * (curCaps.isoMax - curCaps.isoMin)).roundToInt()
                                    val stepped = (iso / 50).coerceAtLeast(1) * 50
                                    latestOnIso(stepped.coerceIn(curCaps.isoMin, curCaps.isoMax))
                                }
                                ProParam.SHUTTER -> {
                                    val denoms = listOf(4, 8, 15, 30, 50, 60, 100, 125, 250, 500, 1000, 2000, 4000)
                                    val idx = (next * (denoms.size - 1)).roundToInt().coerceIn(0, denoms.lastIndex)
                                    latestOnShutter(denoms[idx])
                                }
                                ProParam.EV -> {
                                    val minEv = curCaps.evMinIndex * curCaps.evStep
                                    val maxEv = curCaps.evMaxIndex * curCaps.evStep
                                    latestOnEv(minEv + next * (maxEv - minEv))
                                }
                                ProParam.FOCUS -> latestOnFocus(next)
                                ProParam.WB -> {
                                    val k = (2000 + next * 6000).roundToInt()
                                    latestOnWb((k / 100) * 100)
                                }
                            }
                        }
                    },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Text(
                    text = valueLabel,
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp,
                    color = PrimaryWhite
                )
                Spacer(modifier = Modifier.height(6.dp))
                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(22.dp)
                ) {
                    val w = size.width
                    val h = size.height
                    val centerX = w / 2f
                    val ticks = 28
                    val spacing = w / 18f
                    val shift = -(fraction - 0.5f) * (spacing * 18f)
                    for (i in -ticks / 2..ticks / 2) {
                        val x = centerX + i * spacing + shift
                        if (x in 0f..w) {
                            val major = i % 4 == 0
                            drawLine(
                                color = if (major) TickMajorColor else TickMinorColor,
                                start = Offset(x, if (major) h * 0.14f else h * 0.30f),
                                end = Offset(x, h * 0.88f),
                                strokeWidth = if (major) 1.9.dp.toPx() else 1.1.dp.toPx(),
                                cap = StrokeCap.Round
                            )
                        }
                    }
                    drawLine(
                        color = AccentOrange,
                        start = Offset(centerX, 0f),
                        end = Offset(centerX, h),
                        strokeWidth = 2.4.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                }
            }
        }
    }
}

/**
 * Hardware capability info overlay triggered by (i) icon in PRO mode (Screenshot 2).
 */
@Composable
fun CameraInfoOverlay(
    caps: CameraHardwareCaps,
    backdropState: LiveBackdropState,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    FrostedGlassPanel(
        shape = RoundedCornerShape(22.dp),
        backdropState = backdropState,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp)
            .clickable(onClick = onDismiss)
            .testTag("camera_info_overlay")
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = caps.sensorName,
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = 15.sp,
                color = PrimaryWhite
            )
            InfoRow("Optics", "${caps.focalLengthMm} · ${caps.apertureLabel}")
            InfoRow("Camera ID", caps.activeCameraId + (caps.activePhysicalId?.let { " (phys $it)" } ?: ""))
            if (!caps.activePhysicalIdVerified.isNullOrBlank()) {
                InfoRow("Verified phys ID", caps.activePhysicalIdVerified)
            }
            if (caps.publicCameraIds.isNotEmpty()) {
                InfoRow("Public IDs", caps.publicCameraIds.joinToString(", "))
            }
            if (caps.logicalPhysicalMap.isNotEmpty()) {
                val physSummary = caps.logicalPhysicalMap.entries.joinToString("; ") {
                    "${it.key}->${it.value.joinToString(",")}"
                }
                InfoRow("Physical IDs", physSummary)
            }
            InfoRow("Zoom range", String.format(Locale.US, "%.1f× – %.1f×", caps.minZoom, caps.maxZoom))
            InfoRow("ISO range", "${caps.isoMin} – ${caps.isoMax}")
            InfoRow("Manual sensor", if (caps.supportsManualSensor) "Supported" else "Hardware limited")
            InfoRow("Manual focus", if (caps.supportsManualFocus) "Supported" else "Auto only")
            InfoRow("RAW sensor", if (caps.supportsRawSensor) "Supported (DNG)" else "Not exposed")
            InfoRow("RAW video", if (caps.supportsSustainedRawVideo) "Supported (30fps)" else "Not sustained")
            InfoRow("Video stab", if (caps.supportsVideoStabilization) "Supported" else "Unavailable")
            InfoRow("Ultra-Hi-Res", if (caps.ultraHighResSupported) "SENSOR_PIXEL_MODE MAX" else "Normal max JPEG")
            if (!caps.maxJpegLabel.isNullOrBlank()) {
                InfoRow("Max JPEG", caps.maxJpegLabel)
            }
            val videoSummary = caps.supportedVideoResolutions.maxByOrNull { it.ordinal }?.let { maxRes ->
                val maxFps = caps.supportedFpsByRes[maxRes]?.maxOfOrNull { it.value } ?: 30
                "${maxRes.label} · ${maxFps}fps (YUV)"
            } ?: "Unverified"
            InfoRow("Video max", videoSummary)
            if (!caps.lastVideoPipelineStatus.isNullOrBlank()) {
                InfoRow("Last YUV clip", caps.lastVideoPipelineStatus)
            }
            if (!caps.lastPhotoCaptureInfo.isNullOrBlank()) {
                InfoRow("Last photo", caps.lastPhotoCaptureInfo)
            }
            if (!caps.auxiliaryNote.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = caps.auxiliaryNote,
                    fontFamily = InterFontFamily,
                    fontSize = 11.5.sp,
                    color = SubtleWhite,
                    lineHeight = 15.sp
                )
            }
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(text = label, fontFamily = InterFontFamily, fontSize = 13.sp, color = MutedGrey)
        Text(text = value, fontFamily = InterFontFamily, fontWeight = FontWeight.Medium, fontSize = 13.sp, color = PrimaryWhite)
    }
}

/**
 * Composition assistance grid overlay controlled by Settings screen.
 */
@Composable
fun CompositionGridOverlay(
    grid: CompositionGrid,
    modifier: Modifier = Modifier
) {
    if (grid == CompositionGrid.OFF) return
    Canvas(modifier = modifier.fillMaxSize()) {
        val lineColor = Color(0x66FFFFFF)
        val stroke = 0.75.dp.toPx()
        when (grid) {
            CompositionGrid.GRID_3X3 -> {
                for (i in 1..2) {
                    val x = size.width * i / 3f
                    val y = size.height * i / 3f
                    drawLine(lineColor, Offset(x, 0f), Offset(x, size.height), strokeWidth = stroke)
                    drawLine(lineColor, Offset(0f, y), Offset(size.width, y), strokeWidth = stroke)
                }
            }
            CompositionGrid.GOLDEN_RATIO -> {
                val p1 = 0.382f
                val p2 = 0.618f
                drawLine(lineColor, Offset(size.width * p1, 0f), Offset(size.width * p1, size.height), strokeWidth = stroke)
                drawLine(lineColor, Offset(size.width * p2, 0f), Offset(size.width * p2, size.height), strokeWidth = stroke)
                drawLine(lineColor, Offset(0f, size.height * p1), Offset(size.width, size.height * p1), strokeWidth = stroke)
                drawLine(lineColor, Offset(0f, size.height * p2), Offset(size.width, size.height * p2), strokeWidth = stroke)
            }
            CompositionGrid.DIAGONAL -> {
                drawLine(lineColor, Offset(0f, 0f), Offset(size.width, size.height), strokeWidth = stroke)
                drawLine(lineColor, Offset(size.width, 0f), Offset(0f, size.height), strokeWidth = stroke)
            }
            CompositionGrid.OFF -> Unit
        }
    }
}

/**
 * Visual tilt-shift selective focus band overlay when TILT-SHIFT mode is active.
 */
@Composable
fun TiltShiftOverlay(
    focusPos: Float,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.fillMaxSize()) {
        val cy = size.height * focusPos.coerceIn(0.2f, 0.8f)
        val bandH = size.height * 0.24f
        drawRect(
            brush = Brush.verticalGradient(
                0f to Color(0x55000000),
                1f to Color.Transparent
            ),
            topLeft = Offset.Zero,
            size = Size(size.width, (cy - bandH / 2f).coerceAtLeast(0f))
        )
        drawRect(
            brush = Brush.verticalGradient(
                0f to Color.Transparent,
                1f to Color(0x55000000)
            ),
            topLeft = Offset(0f, cy + bandH / 2f),
            size = Size(size.width, (size.height - cy - bandH / 2f).coerceAtLeast(0f))
        )
        drawLine(Color(0x88FF7E15), Offset(24.dp.toPx(), cy - bandH / 2f), Offset(size.width - 24.dp.toPx(), cy - bandH / 2f), strokeWidth = 1.dp.toPx())
        drawLine(Color(0x88FF7E15), Offset(24.dp.toPx(), cy + bandH / 2f), Offset(size.width - 24.dp.toPx(), cy + bandH / 2f), strokeWidth = 1.dp.toPx())
    }
}
