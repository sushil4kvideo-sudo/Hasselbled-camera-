package com.example.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.exponentialDecay
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredWidth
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
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.VideoStable
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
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
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.lerp
import com.example.R
import com.example.camera.LogProfile
import com.example.data.AspectRatioOption
import com.example.data.CameraHardwareCaps
import com.example.data.CameraUiState
import com.example.data.CompositionGrid
import com.example.data.MoreSubMode
import com.example.data.PrimaryMode
import com.example.data.ProParam
import com.example.data.RearLensUiOption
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlin.math.atan2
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
import kotlin.math.sqrt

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
        topTint = Color(0x6E494C52),
        midTint = Color(0x9622252A),
        bottomTint = Color(0xB816181C),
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

/**
 * Pure, testable math for the rotating logarithmic circular camera lens dial.
 * - Matches the reference screenshot curvature (width : height ≈ 3.2 : 1, rise == height so
 *   arc corners meet the bottom edge of the camera preview cleanly).
 * - Uses DEG_PER_LOG = 32° (~22.2° per 2× doubling) so when centered on 2.5×:
 *   0.6 ≈ -45.7°, 1 ≈ -29.3°, 2 ≈ -7.1°, 2.5× = 0°, 5 ≈ +22.2°, 10 ≈ +44.4°.
 */
object RotatingZoomDialMath {
    const val DEG_PER_LOG: Float = 32f
    const val SNAP_THRESHOLD_LOG: Float = 0.036f // ~1.15° magnetic detent at major stops

    fun angleDegForZoom(zoom: Float, centerLogZoom: Float): Float {
        return (ln(zoom.coerceAtLeast(0.1f)) - centerLogZoom) * DEG_PER_LOG
    }

    fun zoomForAngleDeg(angleDeg: Float, centerLogZoom: Float, minZoom: Float, maxZoom: Float): Float {
        val rawLog = centerLogZoom + (angleDeg / DEG_PER_LOG)
        return exp(rawLog.coerceIn(ln(minZoom), ln(maxZoom)))
    }

    fun logZoomDeltaFromArcDrag(dragDxPx: Float, tickRadiusPx: Float): Float {
        if (tickRadiusPx <= 1f) return 0f
        val deltaAngleDeg = (dragDxPx / tickRadiusPx) * (180.0 / PI).toFloat()
        return -deltaAngleDeg / DEG_PER_LOG
    }

    fun computeSnapTargetLog(
        currentLogZoom: Float,
        majorZoomStops: List<Float>,
        minZoom: Float,
        maxZoom: Float
    ): Float {
        val logMin = ln(minZoom)
        val logMax = ln(maxZoom)
        val clamped = currentLogZoom.coerceIn(logMin, logMax)
        val nearest = majorZoomStops.minByOrNull { abs(ln(it) - clamped) }
        return if (nearest != null && abs(ln(nearest) - clamped) <= SNAP_THRESHOLD_LOG) {
            ln(nearest).coerceIn(logMin, logMax)
        } else {
            clamped
        }
    }

    fun formatActiveZoom(zoom: Float): String {
        val rounded = (zoom * 10f).roundToInt() / 10f
        return if (abs(rounded - rounded.roundToInt()) < 0.04f) {
            "${rounded.roundToInt()}×"
        } else {
            String.format(Locale.US, "%.1f×", rounded)
        }
    }

    fun formatStopLabel(zoom: Float): String {
        return if (abs(zoom - zoom.roundToInt()) < 0.06f) {
            "${zoom.roundToInt()}"
        } else {
            String.format(Locale.US, "%.1f", zoom)
        }
    }
}

private data class ZoomDialTick(
    val zoom: Float,
    val isMajor: Boolean
)

private data class ZoomDialStop(
    val zoom: Float,
    val label: String,
    val mmLabel: String?
)

private fun computeZoomArcGeometry(width: Float, height: Float): ZoomArcGeometry {
    // Arc rises from bottom-left/bottom-right flush against the bottom edge; clamp rise so taller
    // Video domes (which enclose the ShutterDeck) keep a smooth, wide semicircle without pinching.
    val chordHalf = (width / 2f).coerceAtLeast(1f)
    val rise = height.coerceAtLeast(1f).coerceAtMost(chordHalf * 0.96f)
    val radius = (chordHalf * chordHalf + rise * rise) / (2f * rise)
    val pivotY = radius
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
        val arcEndY = (geom.pivotY - sqrt((geom.radius * geom.radius - geom.cx * geom.cx).coerceAtLeast(0f)))
            .coerceIn(0f, size.height)
        val path = Path().apply {
            moveTo(0f, size.height)
            if (size.height - arcEndY > 0.5f) {
                lineTo(0f, arcEndY)
            }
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
 * Pixel-accurate rotating circular frosted-glass Zoom Dial matching the reference screenshot:
 * - Stationary vertical orange indicator fixed at dead center (NEVER moves or rotates).
 * - Entire circular scale (major/minor ticks, upright zoom labels, white dots, focal lengths)
 *   rotates smoothly underneath the fixed orange indicator.
 * - Selected zoom value always remains upright and centered directly beneath the orange indicator.
 * - Subtle translucent smoky glass finish letting the real camera preview show clearly underneath.
 * - When [bottomDeck] is provided (Video mode), the dome's base sits flush against the bottom edge
 *   of the viewfinder and encloses the shutter deck inside its lower cavity.
 */
@Composable
fun ZoomArcDialPanel(
    zoomRatio: Float,
    minZoom: Float,
    maxZoom: Float,
    backdropState: LiveBackdropState,
    onZoomChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    mainFocalMm: Int = 24,
    ultraWideFocalMm: Int? = null,
    onSwipeDownDismiss: () -> Unit = {},
    bottomDeck: (@Composable BoxScope.() -> Unit)? = null
) {
    val hasBottomDeck = bottomDeck != null
    val panelSizing = if (hasBottomDeck) {
        modifier
            .fillMaxWidth()
            .aspectRatio(1f / 0.56f)
            .heightIn(min = 212.dp, max = 250.dp)
            .testTag("zoom_arc_dial_panel")
    } else {
        modifier
            .fillMaxWidth()
            .aspectRatio(1f / 0.312f)
            .heightIn(min = 112.dp, max = 160.dp)
            .testTag("zoom_arc_dial_panel")
    }
    FrostedGlassPanel(
        shape = ZoomArcDomeShape,
        backdropState = backdropState,
        // Subtle darker smoky translucent glass matching the reference screenshot
        baseColor = if (hasBottomDeck) Color(0x78121316) else Color(0x6E16181C),
        backdropAlpha = if (hasBottomDeck) 0.56f else 0.54f,
        topTint = Color(0x46303338),
        midTint = Color(0x5E17191C),
        bottomTint = Color(0x880B0C0E),
        borderTopColor = Color(0x36FFFFFF),
        borderBottomColor = Color(0x14FFFFFF),
        borderWidth = 0.75.dp,
        sheenAlpha = 0.14f,
        shadowElevation = 0.dp,
        modifier = panelSizing
    ) {
        ZoomArcDialContent(
            zoomRatio = zoomRatio,
            minZoom = minZoom,
            maxZoom = maxZoom,
            mainFocalMm = mainFocalMm,
            ultraWideFocalMm = ultraWideFocalMm,
            onZoomChange = onZoomChange,
            onSwipeDownDismiss = onSwipeDownDismiss,
            bottomReserveDp = if (hasBottomDeck) 88.dp else 0.dp
        )
        if (bottomDeck != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(bottom = 14.dp),
                content = bottomDeck
            )
        }
    }
}

private enum class DialDragAxis { UNDECIDED, HORIZONTAL, VERTICAL }

@Composable
fun ZoomArcDialContent(
    zoomRatio: Float,
    minZoom: Float,
    maxZoom: Float,
    onZoomChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    mainFocalMm: Int = 24,
    ultraWideFocalMm: Int? = null,
    onSwipeDownDismiss: () -> Unit = {},
    bottomReserveDp: Dp = 0.dp
) {
    val haptics = LocalHapticFeedback.current
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val scope = rememberCoroutineScope()

    val safeMin = minZoom.coerceAtLeast(0.4f)
    val safeMax = maxZoom.coerceAtLeast(safeMin + 0.5f).coerceAtMost(30.0f)
    val logMin = remember(safeMin) { ln(safeMin) }
    val logMax = remember(safeMax) { ln(safeMax) }

    val latestOnZoomChange by rememberUpdatedState(onZoomChange)
    val latestOnDismiss by rememberUpdatedState(onSwipeDownDismiss)

    // Smooth Animatable driving the rotating circular scale in log-zoom space
    val dialLogZoom = remember { Animatable(ln(zoomRatio.coerceIn(safeMin, safeMax))) }
    var isUserDragging by remember { mutableStateOf(false) }
    var lastEmittedZoom by remember { mutableFloatStateOf(zoomRatio) }
    var lastHapticStop by remember { mutableFloatStateOf(-1f) }

    // Keep Animatable strictly clamped to hardware zoom bounds so flings never overshoot
    LaunchedEffect(logMin, logMax) {
        dialLogZoom.updateBounds(lowerBound = logMin, upperBound = logMax)
    }

    // Keep dial in sync with external zoom updates (e.g., pinch-to-zoom) when user isn't dragging
    LaunchedEffect(zoomRatio, safeMin, safeMax) {
        val targetLog = ln(zoomRatio.coerceIn(safeMin, safeMax))
        val previousLog = ln(lastEmittedZoom.coerceIn(safeMin, safeMax))
        if (!isUserDragging && abs(targetLog - previousLog) > 0.0005f && !dialLogZoom.isRunning) {
            lastEmittedZoom = zoomRatio.coerceIn(safeMin, safeMax)
            dialLogZoom.snapTo(targetLog)
        }
    }

    // Build real hardware-backed major stops matching reference screenshot density (0.6, 1, 2, 5, 10, ...)
    val stops = remember(safeMin, safeMax, mainFocalMm, ultraWideFocalMm) {
        val list = mutableListOf<ZoomDialStop>()
        val candidates = mutableListOf<Float>()
        candidates.add(safeMin)
        val canonical = listOf(1.0f, 2.0f, 5.0f, 10.0f, 15.0f, 20.0f)
        for (c in canonical) {
            if (c > safeMin * 1.18f && c < safeMax * 0.88f) {
                candidates.add(c)
            }
        }
        if (safeMax > safeMin * 1.15f) candidates.add(safeMax)

        // Filter out stops that would sit too close in angular space (< ~12°)
        val filtered = mutableListOf<Float>()
        candidates.forEachIndexed { idx, z ->
            val isEdge = idx == 0 || idx == candidates.lastIndex
            if (isEdge || filtered.all { abs(ln(z) - ln(it)) * RotatingZoomDialMath.DEG_PER_LOG >= 12f }) {
                if (idx == candidates.lastIndex && filtered.size >= 2) {
                    val prev = filtered.last()
                    if (abs(ln(z) - ln(prev)) * RotatingZoomDialMath.DEG_PER_LOG < 11f) {
                        filtered.removeAt(filtered.lastIndex)
                    }
                }
                filtered.add(z)
            }
        }

        filtered.forEach { z ->
            val mm = when {
                z < 0.85f -> "${ultraWideFocalMm ?: (mainFocalMm * z).roundToInt().coerceAtLeast(12)} mm"
                abs(z - 1.0f) < 0.08f -> "$mainFocalMm mm"
                abs(z - 2.0f) < 0.08f -> "${mainFocalMm * 2} mm"
                else -> null // Keep 5, 10, etc. crisp & uncluttered just like the reference screenshot
            }
            list.add(ZoomDialStop(z, RotatingZoomDialMath.formatStopLabel(z), mm))
        }
        list
    }

    val majorZoomValues = remember(stops) { stops.map { it.zoom } }

    // Subtle white indicator dots between major stops on the same circular label band (1 • • 2 • 5)
    val dotZooms = remember(safeMin, safeMax, stops) {
        buildList {
            // Two evenly spaced log dots between 1× and 2× (exact match to screenshot)
            if (safeMin <= 1.05f && safeMax >= 1.95f) {
                add(exp(ln(1.0f) + (ln(2.0f) - ln(1.0f)) / 3f))
                add(exp(ln(1.0f) + 2f * (ln(2.0f) - ln(1.0f)) / 3f))
            }
            // Single dot midway in log space between 2× and 5× (exact match to screenshot)
            if (safeMax >= 4.7f && safeMin <= 2.1f) {
                add(exp((ln(2.0f) + ln(5.0f)) / 2f))
            }
        }
    }

    // Complete tick ring: tall major ticks at labeled stops + integer ticks above 5 (6,7,8,9) + crisp dense minor ticks
    val ticks = remember(safeMin, safeMax, stops) {
        val majorSet = sortedSetOf<Float>()
        stops.forEach { majorSet.add(it.zoom) }
        // Add tall ticks at 3 and integers 6..9 when supported (matches the bright right-side ruler in reference)
        listOf(3f, 6f, 7f, 8f, 9f).forEach { z ->
            if (z > safeMin * 1.08f && z < safeMax * 0.94f) {
                majorSet.add(z)
            }
        }
        val majors = majorSet.toList().sorted()
        val result = mutableListOf<ZoomDialTick>()
        for (i in majors.indices) {
            val a = majors[i]
            result.add(ZoomDialTick(a, isMajor = true))
            if (i < majors.lastIndex) {
                val b = majors[i + 1]
                val gapDeg = (ln(b) - ln(a)) * RotatingZoomDialMath.DEG_PER_LOG
                val subdivisions = (gapDeg / 1.35f).roundToInt().coerceIn(2, 22)
                val logA = ln(a)
                val logB = ln(b)
                for (s in 1 until subdivisions) {
                    val z = exp(logA + (s.toFloat() / subdivisions) * (logB - logA))
                    result.add(ZoomDialTick(z, isMajor = false))
                }
            }
        }
        result
    }

    // Pre-cache static label styles once (avoid allocations on every drag frame)
    val whiteLabelStyle = remember {
        TextStyle(
            fontFamily = InterFontFamily,
            fontWeight = FontWeight.SemiBold,
            fontSize = 14.5.sp,
            color = PrimaryWhite
        )
    }
    val activeOrangeStyle = remember {
        TextStyle(
            fontFamily = InterFontFamily,
            fontWeight = FontWeight.Bold,
            fontSize = 16.5.sp,
            color = AccentOrange
        )
    }
    val mmLabelStyle = remember {
        TextStyle(
            fontFamily = InterFontFamily,
            fontWeight = FontWeight.Normal,
            fontSize = 9.5.sp,
            color = Color(0xFFD2D5DA)
        )
    }

    val touchSlopPx = with(density) { 6.dp.toPx() }
    val dismissThresholdPx = with(density) { 30.dp.toPx() }
    val decaySpec = remember { exponentialDecay<Float>(frictionMultiplier = 2.6f) }

    fun emitZoomFromLog(logVal: Float) {
        val z = exp(logVal.coerceIn(logMin, logMax))
        if (abs(z - lastEmittedZoom) >= 0.003f) {
            lastEmittedZoom = z
            latestOnZoomChange(z)
        }
        val crossedMajor = majorZoomValues.firstOrNull { abs(ln(it) - logVal) < 0.022f }
        if (crossedMajor != null && crossedMajor != lastHapticStop) {
            lastHapticStop = crossedMajor
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        } else if (crossedMajor == null) {
            lastHapticStop = -1f
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .pointerInput(logMin, logMax, majorZoomValues) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    // One conflated worker handles all pointer deltas. It always snaps to the
                    // newest dial position and cannot accumulate one coroutine per touch event.
                    val dragUpdateChannel = Channel<Float>(Channel.CONFLATED)
                    scope.launch {
                        dialLogZoom.stop()
                        for (targetLog in dragUpdateChannel) {
                            dialLogZoom.snapTo(targetLog)
                        }
                    }
                    val velocityTracker = VelocityTracker()
                    velocityTracker.addPosition(down.uptimeMillis, down.position)

                    var prevPos = down.position
                    val startPos = down.position
                    var axis = DialDragAxis.UNDECIDED
                    var dismissed = false
                    var movedTotal = 0f

                    val geom = computeZoomArcGeometry(size.width.toFloat(), size.height.toFloat())
                    val tickRadiusPx = geom.radius - 9.dp.toPx()
                    var localLogZoom = dialLogZoom.value

                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                velocityTracker.addPosition(change.uptimeMillis, change.position)
                                break
                            }

                            val dx = change.position.x - prevPos.x
                            val dy = change.position.y - prevPos.y
                            val totalDx = change.position.x - startPos.x
                            val totalDy = change.position.y - startPos.y
                            movedTotal += kotlin.math.hypot(dx, dy)
                            prevPos = change.position
                            velocityTracker.addPosition(change.uptimeMillis, change.position)

                            if (axis == DialDragAxis.UNDECIDED) {
                                if (abs(totalDy) > touchSlopPx && totalDy > abs(totalDx) * 1.35f) {
                                    axis = DialDragAxis.VERTICAL
                                } else if (abs(totalDx) > touchSlopPx) {
                                    axis = DialDragAxis.HORIZONTAL
                                    isUserDragging = true
                                    localLogZoom = dialLogZoom.value
                                }
                            }

                            if (axis == DialDragAxis.VERTICAL) {
                                change.consume()
                                if (!dismissed && totalDy > dismissThresholdPx) {
                                    dismissed = true
                                    latestOnDismiss()
                                }
                            } else if (axis == DialDragAxis.HORIZONTAL) {
                                change.consume()
                                val deltaLog = RotatingZoomDialMath.logZoomDeltaFromArcDrag(dx, tickRadiusPx)
                                localLogZoom = (localLogZoom + deltaLog).coerceIn(logMin, logMax)
                                val targetSnap = localLogZoom
                                dragUpdateChannel.trySend(targetSnap)
                                emitZoomFromLog(targetSnap)
                            }
                        }

                        if (!dismissed && axis == DialDragAxis.UNDECIDED && movedTotal < touchSlopPx * 1.4f) {
                            // Tap anywhere along the circular dial rotates that exact point under the fixed orange bar
                            val tapAngleDeg = (atan2(
                                startPos.x - geom.cx,
                                geom.pivotY - startPos.y
                            ) * 180.0 / PI).toFloat()
                            val targetZoom = RotatingZoomDialMath.zoomForAngleDeg(
                                angleDeg = tapAngleDeg,
                                centerLogZoom = dialLogZoom.value,
                                minZoom = safeMin,
                                maxZoom = safeMax
                            )
                            val snappedLog = RotatingZoomDialMath.computeSnapTargetLog(
                                currentLogZoom = ln(targetZoom),
                                majorZoomStops = majorZoomValues,
                                minZoom = safeMin,
                                maxZoom = safeMax
                            )
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            scope.launch {
                                dialLogZoom.animateTo(
                                    targetValue = snappedLog,
                                    animationSpec = tween(durationMillis = 240)
                                ) {
                                    emitZoomFromLog(value)
                                }
                            }
                        } else if (axis == DialDragAxis.HORIZONTAL) {
                            val velPxPerSec = velocityTracker.calculateVelocity().x
                            val velLogPerSec = RotatingZoomDialMath.logZoomDeltaFromArcDrag(velPxPerSec, tickRadiusPx)
                            scope.launch {
                                if (abs(velLogPerSec) > 0.18f) {
                                    dialLogZoom.animateDecay(velLogPerSec, decaySpec) {
                                        emitZoomFromLog(value)
                                    }
                                }
                                val snapLog = RotatingZoomDialMath.computeSnapTargetLog(
                                    currentLogZoom = dialLogZoom.value,
                                    majorZoomStops = majorZoomValues,
                                    minZoom = safeMin,
                                    maxZoom = safeMax
                                )
                                if (abs(snapLog - dialLogZoom.value) > 0.001f) {
                                    dialLogZoom.animateTo(
                                        targetValue = snapLog,
                                        animationSpec = spring(
                                            dampingRatio = 0.88f,
                                            stiffness = Spring.StiffnessMedium
                                        )
                                    ) {
                                        emitZoomFromLog(value)
                                    }
                                } else {
                                    emitZoomFromLog(dialLogZoom.value)
                                }
                            }
                        }
                    } finally {
                        dragUpdateChannel.close()
                        isUserDragging = false
                    }
                }
            }
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val geom = computeZoomArcGeometry(w, h)
            val cx = geom.cx
            val pivotY = geom.pivotY
            val arcRadius = geom.radius
            val halfSweep = geom.halfSweepDeg

            val currentLogZoom = dialLogZoom.value.coerceIn(logMin, logMax)
            val activeZoom = exp(currentLogZoom)

            val tickOuterR = arcRadius - 8.5.dp.toPx()
            val majorTickLen = 13.5.dp.toPx()
            val minorTickLen = 8.5.dp.toPx()
            val labelBandR = arcRadius - 42.dp.toPx()
            val mmBandR = arcRadius - 61.5.dp.toPx()
            val majorStrokePx = 1.5.dp.toPx()
            val minorStrokePx = 0.85.dp.toPx()

            // Subtle crisp concentric arc hairline near top rim
            val rimRadius = arcRadius - 0.5.dp.toPx()
            drawArc(
                color = Color(0x28FFFFFF),
                startAngle = -90f - halfSweep,
                sweepAngle = halfSweep * 2f,
                useCenter = false,
                topLeft = Offset(cx - rimRadius, pivotY - rimRadius),
                size = Size(rimRadius * 2f, rimRadius * 2f),
                style = Stroke(width = 0.8.dp.toPx())
            )

            // 1. Rotating circular tick ruler (rotates underneath the stationary orange indicator!)
            for (tick in ticks) {
                val angleDeg = RotatingZoomDialMath.angleDegForZoom(tick.zoom, currentLogZoom)
                if (abs(angleDeg) > halfSweep - 1.0f) continue

                val edgeFade = ((halfSweep - abs(angleDeg)) / 6.5f).coerceIn(0f, 1f)
                // Fade ticks softly directly behind the fixed orange bar (0°) so bar stays razor clean
                val centerFade = ((abs(angleDeg) - 1.25f) / 0.9f).coerceIn(0f, 1f)
                val baseAlpha = if (tick.isMajor) 0.92f else 0.54f
                val alpha = baseAlpha * edgeFade * centerFade
                if (alpha <= 0.02f) continue

                val len = if (tick.isMajor) majorTickLen else minorTickLen
                rotate(angleDeg, pivot = Offset(cx, pivotY)) {
                    drawLine(
                        color = PrimaryWhite.copy(alpha = alpha),
                        start = Offset(cx, pivotY - tickOuterR),
                        end = Offset(cx, pivotY - (tickOuterR - len)),
                        strokeWidth = if (tick.isMajor) majorStrokePx else minorStrokePx,
                        cap = StrokeCap.Butt
                    )
                }
            }

            // Measure the stationary centered orange zoom readout FIRST for exact collision avoidance
            val activeText = RotatingZoomDialMath.formatActiveZoom(activeZoom)
            val activeLayout = measurer.measure(text = activeText, style = activeOrangeStyle)
            val activeCenterY = pivotY - labelBandR
            val activeHalfW = activeLayout.size.width / 2f
            val activeHalfH = activeLayout.size.height / 2f
            val collisionPadPx = 3.5.dp.toPx()

            // 2. Rotating white dots along the circular label band (1 • • 2 • 5)
            val dotRadius = 2.0.dp.toPx()
            for (dz in dotZooms) {
                val angleDeg = RotatingZoomDialMath.angleDegForZoom(dz, currentLogZoom)
                if (abs(angleDeg) > halfSweep - 4f) continue
                val rad = (angleDeg - 90f) * PI / 180.0
                val dx = cx + cos(rad).toFloat() * labelBandR
                val dy = pivotY + sin(rad).toFloat() * labelBandR
                val edgeFade = ((halfSweep - abs(angleDeg)) / 8f).coerceIn(0f, 1f)
                val clearDist = abs(dx - cx) - (activeHalfW + dotRadius + collisionPadPx)
                val centerFade = (clearDist / 6.dp.toPx()).coerceIn(0f, 1f)
                val alpha = 0.90f * edgeFade * centerFade
                if (alpha <= 0.02f) continue

                drawCircle(
                    color = PrimaryWhite.copy(alpha = alpha),
                    radius = dotRadius,
                    center = Offset(dx, dy)
                )
            }

            // 3. Rotating major zoom labels & focal-length mm labels (STRICTLY UPRIGHT 0°!)
            for (stop in stops) {
                val angleDeg = RotatingZoomDialMath.angleDegForZoom(stop.zoom, currentLogZoom)
                if (abs(angleDeg) > halfSweep - 3f) continue
                val rad = (angleDeg - 90f) * PI / 180.0
                val cosA = cos(rad).toFloat()
                val sinA = sin(rad).toFloat()
                val lx = cx + cosA * labelBandR
                val ly = pivotY + sinA * labelBandR
                val edgeFade = ((halfSweep - abs(angleDeg)) / 8f).coerceIn(0f, 1f)

                val labelLayout = measurer.measure(text = stop.label, style = whiteLabelStyle)
                val labelHalfW = labelLayout.size.width / 2f
                val clearDist = abs(lx - cx) - (activeHalfW + labelHalfW + collisionPadPx)
                val labelAlpha = edgeFade * (clearDist / 5.dp.toPx()).coerceIn(0f, 1f)

                if (labelAlpha > 0.03f) {
                    drawText(
                        textLayoutResult = labelLayout,
                        color = PrimaryWhite.copy(alpha = 0.94f * labelAlpha),
                        topLeft = Offset(lx - labelHalfW, ly - labelLayout.size.height / 2f)
                    )
                }

                // Focal length rides smoothly beneath its zoom stop (strictly upright 0°)
                if (stop.mmLabel != null) {
                    val mx = cx + cosA * mmBandR
                    val my = pivotY + sinA * mmBandR
                    val bottomLimit = h - bottomReserveDp.toPx() - 2.dp.toPx()
                    if (my < bottomLimit) {
                        val mmLayout = measurer.measure(text = stop.mmLabel, style = mmLabelStyle)
                        val isAlignedUnderActive = abs(angleDeg) < 2.2f
                        val mmColor = if (isAlignedUnderActive) {
                            AccentOrange.copy(alpha = 0.85f * edgeFade)
                        } else {
                            Color(0xFFD2D5DA).copy(alpha = 0.72f * edgeFade)
                        }
                        drawText(
                            textLayoutResult = mmLayout,
                            color = mmColor,
                            topLeft = Offset(mx - mmLayout.size.width / 2f, my - mmLayout.size.height / 2f)
                        )
                    }
                }
            }

            // 4. STATIONARY centered orange zoom readout (ALWAYS fixed at horizontal center!)
            drawText(
                textLayoutResult = activeLayout,
                topLeft = Offset(cx - activeHalfW, activeCenterY - activeHalfH)
            )

            // 5. STATIONARY fixed orange vertical indicator bar (ALWAYS fixed at exact center x = cx!)
            val barWidth = 3.0.dp.toPx()
            val barHeight = 14.5.dp.toPx()
            drawRoundRect(
                color = AccentOrange,
                topLeft = Offset(cx - barWidth / 2f, pivotY - tickOuterR),
                size = Size(barWidth, barHeight),
                cornerRadius = CornerRadius(0.6.dp.toPx(), 0.6.dp.toPx())
            )
        }
    }
}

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
        topTint = Color(0x6E42464D),
        midTint = Color(0xA424282E),
        bottomTint = Color(0xC61A1C21),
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
    isProVideo: Boolean = false,
    isPortraitVideo: Boolean = false,
    isSlowMo: Boolean = false,
    isTimeLapse: Boolean = false,
    timeLapseIntervalSec: Double = 1.0,
    onSelectTimeLapseInterval: ((Double) -> Unit)? = null,
    logProfile: LogProfile = LogProfile.OFF,
    onSelectLogProfile: ((LogProfile) -> Unit)? = null,
    specialVideoSupported: Boolean = false,
    specialVideoEnabled: Boolean = false,
    specialVideoVirtualTelephoto: Boolean = false,
    onToggleSpecialVideo: ((Boolean) -> Unit)? = null,
    onToggleSpecialVideoVirtualTelephoto: ((Boolean) -> Unit)? = null,
    topOffZoomAvailable: Boolean = false,
    topOffZoomEnabled: Boolean = false,
    topOffZoomFactor: Float = 2f,
    topOffJoystickSpeed: Float = 1f,
    topOffShowLatency: Boolean = false,
    onToggleTopOffZoom: ((Boolean) -> Unit)? = null,
    onTopOffZoomFactorChange: ((Float) -> Unit)? = null,
    onTopOffJoystickSpeedChange: ((Float) -> Unit)? = null,
    onToggleTopOffLatency: (() -> Unit)? = null,
    onOpenTopOffPresetEditor: (() -> Unit)? = null,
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
            .padding(horizontal = 24.dp, vertical = 18.dp)
            .testTag("video_quality_panel_content"),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Row 1: Device-verified Resolution list only (Portrait Video strictly locked to 1080p)
        val slowMoUnsupported = isSlowMo && caps.slowMoCapabilities.isEmpty()
        val availableRes = when {
            isPortraitVideo -> listOf(VideoResolution.RES_1080P)
            slowMoUnsupported -> emptyList()
            else -> caps.supportedVideoResolutions.ifEmpty {
                listOf(VideoResolution.RES_720P, VideoResolution.RES_1080P)
            }
        }
        if (slowMoUnsupported) {
            Text(
                text = "High-speed slow motion is not supported on this lens",
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.Medium,
                fontSize = 13.sp,
                color = SubtleWhite,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp)
                    .testTag("slow_mo_unsupported_notice")
            )
        } else {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.label_resolution),
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.Normal,
                fontSize = 14.sp,
                color = SubtleWhite,
                modifier = Modifier.width(96.dp),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
            Row(
                modifier = Modifier.weight(1f),
                horizontalArrangement = if (availableRes.size >= 3) Arrangement.SpaceBetween else Arrangement.spacedBy(28.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                availableRes.forEach { res ->
                    val selected = res == resolution
                    Box(
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .clip(CircleShape)
                            .clickable { onSelectResolution(res) }
                            .padding(horizontal = 10.dp)
                            .testTag("video_res_${res.name.lowercase(Locale.US)}"),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = res.label,
                            fontFamily = InterFontFamily,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            fontSize = 15.sp,
                            color = if (selected) AccentOrange else PrimaryWhite,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }
        }

        // Row 2: Device-verified Frame rate list for the active resolution only
        val availableFps = caps.supportedFpsByRes[resolution].orEmpty().ifEmpty {
            listOf(VideoFrameRate.FPS_30)
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.label_frame_rate),
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.Normal,
                fontSize = 14.sp,
                color = SubtleWhite,
                modifier = Modifier.width(96.dp),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(18.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                availableFps.forEach { fps ->
                    val selected = fps == frameRate
                    val fpsLabel = if (isSlowMo) {
                        val factor = (fps.value / 30).coerceAtLeast(1)
                        "${fps.value} · ${factor}×"
                    } else {
                        fps.label
                    }
                    Box(
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .clip(CircleShape)
                            .clickable { onSelectFrameRate(fps) }
                            .padding(horizontal = 10.dp)
                            .testTag("video_fps_${fps.value}"),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = fpsLabel,
                            fontFamily = InterFontFamily,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            fontSize = 15.sp,
                            color = if (selected) AccentOrange else PrimaryWhite,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }
        }
        }

        // Row 3 (Time-Lapse): Interval picker matching the exact Resolution/FPS row styling
        if (isTimeLapse && onSelectTimeLapseInterval != null) {
            val intervals = caps.supportedTimeLapseIntervals.ifEmpty {
                com.example.camera.HighSpeedMatrixMath.DEFAULT_TIME_LAPSE_INTERVALS
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Interval",
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.Normal,
                    fontSize = 14.sp,
                    color = SubtleWhite,
                    modifier = Modifier.width(96.dp),
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                )
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    intervals.forEach { opt ->
                        val selected = kotlin.math.abs(opt.intervalSeconds - timeLapseIntervalSec) < 0.05
                        Box(
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .clip(CircleShape)
                                .clickable { onSelectTimeLapseInterval(opt.intervalSeconds) }
                                .padding(horizontal = 10.dp)
                                .testTag("timelapse_interval_${opt.id}"),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = opt.label,
                                fontFamily = InterFontFamily,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                fontSize = 15.sp,
                                color = if (selected) AccentOrange else PrimaryWhite,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
            }
        }

        // Row 3 (Pro Video): Format row (SDR / O-Log / Pro Log) matching reference screenshot
        if (isProVideo && onSelectLogProfile != null) {
            val formatOptions = listOf(
                LogProfile.OFF to stringResource(R.string.format_sdr),
                LogProfile.O_LOG_SW to stringResource(R.string.format_olog),
                LogProfile.PRO_LOG to stringResource(R.string.format_pro_log)
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.label_format),
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.Normal,
                    fontSize = 14.sp,
                    color = SubtleWhite,
                    modifier = Modifier.width(96.dp),
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                )
                Row(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    formatOptions.forEach { (profile, label) ->
                        val selected = profile == logProfile
                        Box(
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .clip(CircleShape)
                                .clickable { onSelectLogProfile(profile) }
                                .padding(horizontal = 10.dp)
                                .testTag("video_format_${profile.name.lowercase(Locale.US)}"),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = label,
                                fontFamily = InterFontFamily,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                fontSize = 15.sp,
                                color = if (selected) AccentOrange else PrimaryWhite,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
            }
        }

        // Camera Pro-style Special Video & Top Off Zoom controls (normal/Pro video modes)
        if (!isSlowMo && !isTimeLapse && !isPortraitVideo &&
            (onToggleSpecialVideo != null || onToggleTopOffZoom != null)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp)
                    .height(0.75.dp)
                    .background(Color.White.copy(alpha = 0.12f))
            )

            if (onToggleSpecialVideo != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("special_video_row"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(
                            text = "Special Video",
                            fontFamily = InterFontFamily,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 14.sp,
                            color = PrimaryWhite
                        )
                        Text(
                            text = if (specialVideoSupported) {
                                "Record synchronized 0.5× + 1× lenses"
                            } else {
                                "Requires rear 1× + 0.5× camera pair"
                            },
                            fontFamily = InterFontFamily,
                            fontSize = 11.sp,
                            color = SubtleWhite
                        )
                    }
                    Switch(
                        checked = specialVideoEnabled,
                        onCheckedChange = onToggleSpecialVideo,
                        enabled = specialVideoSupported || specialVideoEnabled,
                        modifier = Modifier.testTag("special_video_toggle"),
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = AccentOrange,
                            checkedTrackColor = AccentOrange.copy(alpha = 0.34f),
                            uncheckedThumbColor = PrimaryWhite.copy(alpha = 0.8f),
                            uncheckedTrackColor = Color.White.copy(alpha = 0.18f)
                        )
                    )
                }

                if (specialVideoEnabled && onToggleSpecialVideoVirtualTelephoto != null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("special_video_virtual_telephoto_row"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                            Text(
                                text = "Virtual Telephoto (3.5×)",
                                fontFamily = InterFontFamily,
                                fontWeight = FontWeight.Medium,
                                fontSize = 13.sp,
                                color = PrimaryWhite
                            )
                            Text(
                                text = "Also encode a 3.5× lens track",
                                fontFamily = InterFontFamily,
                                fontSize = 11.sp,
                                color = SubtleWhite
                            )
                        }
                        Switch(
                            checked = specialVideoVirtualTelephoto,
                            onCheckedChange = onToggleSpecialVideoVirtualTelephoto,
                            modifier = Modifier.testTag("special_video_virtual_telephoto_toggle"),
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = AccentOrange,
                                checkedTrackColor = AccentOrange.copy(alpha = 0.34f),
                                uncheckedThumbColor = PrimaryWhite.copy(alpha = 0.8f),
                                uncheckedTrackColor = Color.White.copy(alpha = 0.18f)
                            )
                        )
                    }
                }
            }

            if (onToggleTopOffZoom != null) {
                if (topOffZoomAvailable) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("top_off_zoom_row"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                            Text(
                                text = "Top Off Zoom",
                                fontFamily = InterFontFamily,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 14.sp,
                                color = PrimaryWhite
                            )
                            Text(
                                text = "Live crop, joystick pan & roll presets",
                                fontFamily = InterFontFamily,
                                fontSize = 11.sp,
                                color = SubtleWhite
                            )
                        }
                        Switch(
                            checked = topOffZoomEnabled,
                            onCheckedChange = onToggleTopOffZoom,
                            modifier = Modifier.testTag("top_off_zoom_toggle"),
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = AccentOrange,
                                checkedTrackColor = AccentOrange.copy(alpha = 0.34f),
                                uncheckedThumbColor = PrimaryWhite.copy(alpha = 0.8f),
                                uncheckedTrackColor = Color.White.copy(alpha = 0.18f)
                            )
                        )
                    }
                    if (topOffZoomEnabled && onTopOffZoomFactorChange != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Zoom value", fontFamily = InterFontFamily, fontSize = 12.sp, color = SubtleWhite)
                            Text(
                                text = String.format(Locale.US, "%.1f×", topOffZoomFactor),
                                fontFamily = InterFontFamily,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 12.sp,
                                color = AccentOrange
                            )
                        }
                        Slider(
                            value = topOffZoomFactor.coerceIn(1f, 10f),
                            onValueChange = onTopOffZoomFactorChange,
                            valueRange = 1f..10f,
                            steps = 17,
                            colors = SliderDefaults.colors(
                                thumbColor = AccentOrange,
                                activeTrackColor = AccentOrange,
                                inactiveTrackColor = Color.White.copy(alpha = 0.25f)
                            ),
                            modifier = Modifier.testTag("top_off_zoom_factor_slider")
                        )
                        if (onTopOffJoystickSpeedChange != null) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Joystick speed", fontFamily = InterFontFamily, fontSize = 12.sp, color = SubtleWhite)
                                Text(
                                    text = String.format(Locale.US, "%.1f×", topOffJoystickSpeed),
                                    fontFamily = InterFontFamily,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 12.sp,
                                    color = AccentOrange
                                )
                            }
                            Slider(
                                value = topOffJoystickSpeed.coerceIn(0.25f, 4f),
                                onValueChange = onTopOffJoystickSpeedChange,
                                valueRange = 0.25f..4f,
                                colors = SliderDefaults.colors(
                                    thumbColor = AccentOrange,
                                    activeTrackColor = AccentOrange,
                                    inactiveTrackColor = Color.White.copy(alpha = 0.25f)
                                ),
                                modifier = Modifier.testTag("top_off_joystick_speed_slider")
                            )
                        }
                        if (onToggleTopOffLatency != null) {
                            Row(
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Show pan latency", fontFamily = InterFontFamily, fontSize = 12.sp, color = SubtleWhite)
                                Switch(
                                    checked = topOffShowLatency,
                                    onCheckedChange = { onToggleTopOffLatency() },
                                    colors = SwitchDefaults.colors(
                                        checkedThumbColor = AccentOrange,
                                        checkedTrackColor = AccentOrange.copy(alpha = 0.34f),
                                        uncheckedThumbColor = PrimaryWhite.copy(alpha = 0.8f),
                                        uncheckedTrackColor = Color.White.copy(alpha = 0.18f)
                                    )
                                )
                            }
                        }
                        if (onOpenTopOffPresetEditor != null) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color.White.copy(alpha = 0.08f))
                                    .clickable(onClick = onOpenTopOffPresetEditor)
                                    .padding(horizontal = 12.dp, vertical = 10.dp)
                                    .testTag("video_panel_edit_top_off_presets"),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Custom pan presets & path editor",
                                    fontFamily = InterFontFamily,
                                    fontWeight = FontWeight.Medium,
                                    fontSize = 12.sp,
                                    color = PrimaryWhite
                                )
                                Text(
                                    text = "Edit ›",
                                    fontFamily = InterFontFamily,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 12.sp,
                                    color = AccentOrange
                                )
                            }
                        }
                    }
                } else {
                    Text(
                        text = "Top Off Zoom is unavailable while Special Video is active.",
                        fontFamily = InterFontFamily,
                        fontSize = 11.sp,
                        color = SubtleWhite,
                        modifier = Modifier
                            .padding(vertical = 4.dp)
                            .testTag("top_off_zoom_unavailable")
                    )
                }
            }
        }
    }
}

private data class InlineQuickOption(
    val label: String,
    val selected: Boolean,
    val testTag: String,
    val onSelect: () -> Unit
)

private data class InlinePickerSpec(
    val itemTestTag: String,
    val title: String,
    val options: List<InlineQuickOption>
)

private data class QuickSettingEntry(
    val label: String,
    val active: Boolean,
    val enabled: Boolean = true,
    val testTag: String,
    val onClick: () -> Unit,
    val inlinePicker: InlinePickerSpec? = null,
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
        topTint = Color(0x74494C52),
        midTint = Color(0xAC1E2025),
        bottomTint = Color(0xE60B0C0F),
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
    onGridCycle: () -> Unit,
    onAudioToggle: () -> Unit,
    onRawToggle: () -> Unit,
    onPortraitBlurClick: () -> Unit,
    onNightFramesClick: () -> Unit,
    onNightTripodToggle: () -> Unit,
    onSettingsClick: () -> Unit,
    modifier: Modifier = Modifier,
    onSwipeDownDismiss: () -> Unit = {},
    onLogClick: () -> Unit = {},
    onLutClick: () -> Unit = {},
    onHiResSrToggle: () -> Unit = {},
    onFaceBeautyClick: () -> Unit = {},
    onSwitchCamera: () -> Unit = {},
    inlinePickerResetKey: Any? = null,
    onInlinePickerExpandedChanged: ((Boolean) -> Unit)? = null,
    onSelectAspectRatio: ((AspectRatioOption) -> Unit)? = null,
    onSelectTimer: ((TimerOption) -> Unit)? = null,
    onSelectShootingMethod: ((ShootingMethod) -> Unit)? = null,
    onSelectNightFrames: ((Int) -> Unit)? = null,
    onSelectPortraitBlur: ((Float) -> Unit)? = null,
    onVideoEditParamChange: (com.example.camera.VideoEditParam, Float) -> Unit = { _, _ -> },
    onVideoEditResetParam: (com.example.camera.VideoEditParam) -> Unit = {},
    onVideoEditResetAll: () -> Unit = {},
    specialVideoSupported: Boolean = false,
    onToggleSpecialVideo: (() -> Unit)? = null
) {
    var expandedItemKey by remember { mutableStateOf<String?>(null) }
    var showVideoEditControls by remember { mutableStateOf(false) }

    LaunchedEffect(inlinePickerResetKey, state.primaryMode, state.activeMoreSubMode) {
        expandedItemKey = null
        showVideoEditControls = false
    }

    LaunchedEffect(expandedItemKey, showVideoEditControls) {
        onInlinePickerExpandedChanged?.invoke(expandedItemKey != null || showVideoEditControls)
    }

    val aspectLabel = stringResource(R.string.quick_aspect_ratio)
    val aspectItem = QuickSettingEntry(
        label = aspectLabel,
        active = state.aspectRatio != AspectRatioOption.RATIO_4_3,
        testTag = "quick_aspect_ratio",
        onClick = onAspectRatioClick,
        inlinePicker = onSelectAspectRatio?.let { select ->
            InlinePickerSpec(
                itemTestTag = "quick_aspect_ratio",
                title = aspectLabel,
                options = listOf(
                    InlineQuickOption("1:1", state.aspectRatio == AspectRatioOption.RATIO_1_1, "quick_aspect_option_ratio_1_1") {
                        select(AspectRatioOption.RATIO_1_1)
                    },
                    InlineQuickOption("4:3", state.aspectRatio == AspectRatioOption.RATIO_4_3, "quick_aspect_option_ratio_4_3") {
                        select(AspectRatioOption.RATIO_4_3)
                    },
                    InlineQuickOption("16:9", state.aspectRatio == AspectRatioOption.RATIO_16_9, "quick_aspect_option_ratio_16_9") {
                        select(AspectRatioOption.RATIO_16_9)
                    },
                    InlineQuickOption("Full", state.aspectRatio == AspectRatioOption.FULL, "quick_aspect_option_full") {
                        select(AspectRatioOption.FULL)
                    }
                )
            )
        }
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

    val timerLabel = stringResource(R.string.quick_timer)
    val timerItem = QuickSettingEntry(
        label = timerLabel,
        active = state.timerOption != TimerOption.OFF,
        testTag = "quick_timer",
        onClick = onTimerClick,
        inlinePicker = onSelectTimer?.let { select ->
            InlinePickerSpec(
                itemTestTag = "quick_timer",
                title = timerLabel,
                options = listOf(
                    InlineQuickOption("Off", state.timerOption == TimerOption.OFF, "quick_timer_option_off") {
                        select(TimerOption.OFF)
                    },
                    InlineQuickOption("3 s", state.timerOption == TimerOption.SEC_3, "quick_timer_option_sec_3") {
                        select(TimerOption.SEC_3)
                    },
                    InlineQuickOption("10 s", state.timerOption == TimerOption.SEC_10, "quick_timer_option_sec_10") {
                        select(TimerOption.SEC_10)
                    }
                )
            )
        }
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

    val shootingLabel = stringResource(R.string.quick_shooting_methods)
    val shootingItem = QuickSettingEntry(
        label = shootingLabel,
        active = state.shootingMethod != ShootingMethod.TAP,
        testTag = "quick_shooting_methods",
        onClick = onShootingMethodsClick,
        inlinePicker = onSelectShootingMethod?.let { select ->
            InlinePickerSpec(
                itemTestTag = "quick_shooting_methods",
                title = shootingLabel,
                options = listOf(
                    InlineQuickOption("Tap", state.shootingMethod == ShootingMethod.TAP, "quick_shooting_option_tap") {
                        select(ShootingMethod.TAP)
                    },
                    InlineQuickOption("Palm", state.shootingMethod == ShootingMethod.PALM, "quick_shooting_option_palm") {
                        select(ShootingMethod.PALM)
                    },
                    InlineQuickOption("Voice", state.shootingMethod == ShootingMethod.VOICE, "quick_shooting_option_voice") {
                        select(ShootingMethod.VOICE)
                    }
                )
            )
        }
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
        active = state.settings.videoStabilization &&
            (state.hardwareCaps.supportsVideoStabilization || state.hardwareCaps.supportsGyroEis),
        enabled = state.hardwareCaps.supportsVideoStabilization || state.hardwareCaps.supportsGyroEis,
        testTag = "quick_stabilization",
        onClick = onStabilizationToggle
    ) { tint -> Icon(Icons.Rounded.VideoStable, contentDescription = null, tint = tint, modifier = Modifier.size(24.dp)) }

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

    val blurLabel = stringResource(R.string.quick_blur_level)
    val blurItem = QuickSettingEntry(
        label = blurLabel,
        active = state.portraitBlurLevel > 0.05f,
        testTag = "quick_blur_level",
        onClick = onPortraitBlurClick,
        inlinePicker = onSelectPortraitBlur?.let { select ->
            InlinePickerSpec(
                itemTestTag = "quick_blur_level",
                title = blurLabel,
                options = listOf(
                    InlineQuickOption("Off", state.portraitBlurLevel < 0.05f, "quick_blur_option_off") {
                        select(0f)
                    },
                    InlineQuickOption("Low", state.portraitBlurLevel >= 0.05f && state.portraitBlurLevel < 0.45f, "quick_blur_option_low") {
                        select(0.33f)
                    },
                    InlineQuickOption("Med", state.portraitBlurLevel >= 0.45f && state.portraitBlurLevel < 0.8f, "quick_blur_option_med") {
                        select(0.66f)
                    },
                    InlineQuickOption("High", state.portraitBlurLevel >= 0.8f, "quick_blur_option_high") {
                        select(1f)
                    }
                )
            )
        }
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

    val nightFramesLabel = stringResource(R.string.quick_night_frames)
    val nightFramesItem = QuickSettingEntry(
        label = nightFramesLabel,
        active = true,
        testTag = "quick_night_frames",
        onClick = onNightFramesClick,
        inlinePicker = onSelectNightFrames?.let { select ->
            InlinePickerSpec(
                itemTestTag = "quick_night_frames",
                title = nightFramesLabel,
                options = listOf(
                    InlineQuickOption("3f", state.nightBurstFrames == 3, "quick_night_frames_option_3") {
                        select(3)
                    },
                    InlineQuickOption("5f", state.nightBurstFrames == 5, "quick_night_frames_option_5") {
                        select(5)
                    },
                    InlineQuickOption("7f", state.nightBurstFrames == 7, "quick_night_frames_option_7") {
                        select(7)
                    }
                )
            )
        }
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

    val logItem = QuickSettingEntry(
        label = stringResource(R.string.quick_log_profile),
        active = state.activeLogProfile.isLog,
        testTag = "quick_log_profile",
        onClick = onLogClick
    ) { tint ->
        Text(
            text = if (state.activeLogProfile.isLog) "LOG" else "709",
            fontFamily = InterFontFamily,
            fontWeight = FontWeight.ExtraBold,
            fontSize = 12.5.sp,
            color = tint,
            maxLines = 1
        )
    }

    val lutItem = QuickSettingEntry(
        label = stringResource(R.string.quick_lut),
        active = state.settings.proVideoLutEnabled,
        testTag = "quick_lut",
        onClick = onLutClick
    ) { tint ->
        Text(
            text = "LUT",
            fontFamily = InterFontFamily,
            fontWeight = FontWeight.ExtraBold,
            fontSize = 12.5.sp,
            color = tint,
            maxLines = 1
        )
    }

    val hiResSrItem = QuickSettingEntry(
        label = stringResource(R.string.quick_sr_50mp),
        active = state.settings.hiResMultiFrameEnabled,
        testTag = "quick_hi_res_sr",
        onClick = onHiResSrToggle
    ) { tint ->
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = if (state.settings.hiResMultiFrameEnabled) "50MP" else "MAX",
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.ExtraBold,
                fontSize = 11.5.sp,
                lineHeight = 12.sp,
                color = tint
            )
            Text(
                text = if (state.settings.hiResMultiFrameEnabled) "4-FRM" else "1-FRM",
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.Bold,
                fontSize = 8.sp,
                lineHeight = 9.sp,
                color = tint.copy(alpha = 0.88f)
            )
        }
    }

    val settingsItem = QuickSettingEntry(
        label = stringResource(R.string.quick_settings),
        active = false,
        testTag = "quick_open_settings",
        onClick = onSettingsClick
    ) { tint -> SettingsGearIcon(color = tint, size = 24.dp) }

    val beautyItem = QuickSettingEntry(
        label = stringResource(R.string.face_beauty_title),
        active = state.settings.portraitFaceBeautyLevel > 0.01f,
        testTag = "quick_face_beauty",
        onClick = onFaceBeautyClick
    ) { tint -> PortraitBeautyFaceIcon(color = tint, size = 23.dp) }

    val switchCamItem = QuickSettingEntry(
        label = stringResource(R.string.cd_switch_camera),
        active = false,
        testTag = "quick_switch_camera",
        onClick = onSwitchCamera
    ) { tint -> CameraSwitchIcon(color = tint, size = 22.dp) }

    val videoEditItem = QuickSettingEntry(
        label = stringResource(R.string.video_edit_button),
        active = state.videoEdit.isActive,
        testTag = "quick_video_edit",
        onClick = {
            expandedItemKey = null
            showVideoEditControls = true
        }
    ) { tint ->
        Icon(
            imageVector = Icons.Rounded.Tune,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(24.dp)
        )
    }

    val items: List<QuickSettingEntry> = when {
        state.activeMoreSubMode == MoreSubMode.NIGHT -> listOf(
            nightFramesItem, tripodItem, aspectItem, timerItem, gridItem, settingsItem
        )
        state.activeMoreSubMode == MoreSubMode.PORTRAIT_VIDEO -> listOf(
            beautyItem, blurItem, stabItem, gridItem, audioItem, videoEditItem, timerItem, settingsItem
        )
        state.activeMoreSubMode == MoreSubMode.PRO_VIDEO -> listOf(
            logItem, lutItem, stabItem, gridItem, audioItem, videoEditItem, timerItem, settingsItem
        )
        state.activeMoreSubMode == MoreSubMode.SLO_MO || state.activeMoreSubMode == MoreSubMode.TIME_LAPSE -> listOf(
            stabItem, gridItem, timerItem, settingsItem
        )
        state.activeMoreSubMode == MoreSubMode.HI_RES -> listOf(
            hiResSrItem, aspectItem, gridItem, timerItem, settingsItem
        )
        state.activeMoreSubMode == MoreSubMode.MACRO ||
            state.activeMoreSubMode == MoreSubMode.TEXT ||
            state.activeMoreSubMode == MoreSubMode.TILT_SHIFT ||
            state.activeMoreSubMode == MoreSubMode.PANO -> listOf(
            aspectItem, gridItem, timerItem, settingsItem
        )
        state.primaryMode == PrimaryMode.VIDEO -> buildList {
            if (onToggleSpecialVideo != null) {
                add(
                    QuickSettingEntry(
                        label = "Special",
                        active = state.specialVideoEnabled,
                        enabled = specialVideoSupported || state.specialVideoEnabled,
                        testTag = "quick_special_video",
                        onClick = onToggleSpecialVideo
                    ) { tint ->
                        Text(
                            text = "0.5·1×",
                            fontFamily = InterFontFamily,
                            fontWeight = FontWeight.Bold,
                            fontSize = 10.sp,
                            color = tint,
                            maxLines = 1
                        )
                    }
                )
            }
            addAll(listOf(stabItem, gridItem, audioItem, videoEditItem, timerItem, settingsItem))
        }
        state.primaryMode == PrimaryMode.PORTRAIT -> listOf(
            beautyItem, blurItem, aspectItem, hdrItem, timerItem, gridItem, settingsItem
        )
        state.primaryMode == PrimaryMode.PRO -> listOf(
            rawItem, switchCamItem, gridItem, aspectItem, timerItem, settingsItem
        )
        else -> listOf(
            aspectItem, actionItem, hdrItem, timerItem, shootingItem, settingsItem
        )
    }

    AnimatedContent(
        targetState = showVideoEditControls && state.isYuvVideoActive,
        transitionSpec = {
            fadeIn(tween(180)) togetherWith fadeOut(tween(130))
        },
        modifier = modifier
            .fillMaxWidth()
            .animateContentSize(
                animationSpec = spring(
                    dampingRatio = 0.84f,
                    stiffness = Spring.StiffnessMediumLow
                )
            ),
        label = "quick_settings_video_edit_morph"
    ) { showingEdit ->
        if (showingEdit) {
            VideoEditControlsContent(
                params = state.videoEdit,
                onParamChange = onVideoEditParamChange,
                onResetParam = onVideoEditResetParam,
                onResetAll = onVideoEditResetAll,
                onBack = { showVideoEditControls = false },
                onDismiss = onSwipeDownDismiss
            )
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        enabled = expandedItemKey != null,
                        onClick = { expandedItemKey = null }
                    )
                    .pointerInput(Unit) {
                        var accumY = 0f
                        detectVerticalDragGestures(
                            onDragStart = { accumY = 0f },
                            onVerticalDrag = { _, dragAmount ->
                                accumY += dragAmount
                                if (accumY > 56f) {
                                    accumY = 0f
                                    if (expandedItemKey != null) {
                                        expandedItemKey = null
                                    } else {
                                        onSwipeDownDismiss()
                                    }
                                }
                            }
                        )
                    }
                    .padding(horizontal = 16.dp, vertical = 22.dp)
                    .testTag("quick_settings_panel_content"),
                verticalArrangement = Arrangement.spacedBy(20.dp)
            ) {
                items.chunked(4).forEach { rowItems ->
                    QuickSettingsRowWithInlinePicker(
                        rowItems = rowItems,
                        expandedItemKey = expandedItemKey,
                        onRequestExpand = { key ->
                            expandedItemKey = if (expandedItemKey == key) null else key
                        },
                        onCollapse = { expandedItemKey = null }
                    )
                }
            }
        }
    }
}

@Composable
private fun QuickSettingsRowWithInlinePicker(
    rowItems: List<QuickSettingEntry>,
    expandedItemKey: String?,
    onRequestExpand: (String) -> Unit,
    onCollapse: () -> Unit
) {
    val activeColInRow = rowItems.indexOfFirst {
        it.testTag == expandedItemKey && it.inlinePicker != null
    }
    val activeSpecInRow = if (activeColInRow >= 0) rowItems[activeColInRow].inlinePicker else null

    var retainedCol by remember { mutableStateOf(0) }
    var retainedSpec by remember { mutableStateOf<InlinePickerSpec?>(null) }
    val expandAnim = remember { Animatable(0f) }

    if (activeColInRow >= 0 && activeSpecInRow != null) {
        retainedCol = activeColInRow
        retainedSpec = activeSpecInRow
    }

    val isRowExpanded = activeSpecInRow != null
    LaunchedEffect(isRowExpanded, expandedItemKey) {
        if (isRowExpanded) {
            expandAnim.animateTo(
                targetValue = 1f,
                animationSpec = FloatingPanelMotion.OptionPillOpenSpring
            )
        } else {
            expandAnim.animateTo(
                targetValue = 0f,
                animationSpec = FloatingPanelMotion.OptionPillCloseTween
            )
            retainedSpec = null
        }
    }

    val currentSpec = activeSpecInRow ?: retainedSpec
    val currentCol = if (activeColInRow >= 0) activeColInRow else retainedCol
    val showPillLayer = currentSpec != null
    val hasAnyExpanded = expandedItemKey != null
    val density = LocalDensity.current

    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val rowWidthPx = with(density) { maxWidth.toPx() }.coerceAtLeast(1f)
        val cellWidthPx = rowWidthPx / 4f
        val circleRadiusPx = with(density) { 28.dp.toPx() }
        val pillTopPx = with(density) { 8.dp.toPx() }
        val pillHeightPx = with(density) { 56.dp.toPx() }
        val pillInsetPx = with(density) { 4.dp.toPx() }
        val expandedLeftPx = pillInsetPx
        val expandedRightPx = (rowWidthPx - pillInsetPx).coerceAtLeast(expandedLeftPx + 1f)
        val expandedWidthPx = expandedRightPx - expandedLeftPx
        val expandedWidthDp = with(density) { expandedWidthPx.toDp() }
        val circleCenterXPx = cellWidthPx * (currentCol + 0.5f)
        val circleLeftPx = (circleCenterXPx - circleRadiusPx).coerceAtLeast(0f)
        val circleRightPx = (circleCenterXPx + circleRadiusPx).coerceAtMost(rowWidthPx)

        // Base 4-column circle row (stays measured at fixed height — zero layout jump!)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Start
        ) {
            rowItems.forEachIndexed { colIndex, entry ->
                val isOrigin = currentSpec != null && colIndex == currentCol
                QuickSettingCircleItem(
                    label = entry.label,
                    active = entry.active,
                    enabled = entry.enabled,
                    onClick = {
                        when {
                            isRowExpanded -> {
                                if (entry.inlinePicker != null && entry.testTag != expandedItemKey) {
                                    onRequestExpand(entry.testTag)
                                } else {
                                    onCollapse()
                                }
                            }
                            hasAnyExpanded && entry.testTag != expandedItemKey -> {
                                if (entry.inlinePicker != null) {
                                    onRequestExpand(entry.testTag)
                                } else {
                                    onCollapse()
                                }
                            }
                            entry.inlinePicker != null -> onRequestExpand(entry.testTag)
                            else -> {
                                onCollapse()
                                entry.onClick()
                            }
                        }
                    },
                    testTag = entry.testTag,
                    circleAlphaProvider = {
                        val p = expandAnim.value.coerceIn(0f, 1f)
                        if (currentSpec == null || p <= 0.001f) {
                            1f
                        } else if (isOrigin) {
                            (1f - p * 1.4f).coerceIn(0f, 1f)
                        } else {
                            (1f - p * 2.2f).coerceIn(0f, 1f)
                        }
                    },
                    contentAlphaProvider = {
                        val p = expandAnim.value.coerceIn(0f, 1f)
                        if (currentSpec == null || p <= 0.001f) {
                            1f
                        } else if (isOrigin) {
                            (1f - p * 3.5f).coerceIn(0f, 1f)
                        } else {
                            (1f - p * 2.2f).coerceIn(0f, 1f)
                        }
                    },
                    labelAlphaProvider = {
                        val p = expandAnim.value.coerceIn(0f, 1f)
                        if (currentSpec == null || p <= 0.001f) {
                            1f
                        } else if (isOrigin) {
                            (1f - p * 2.8f).coerceIn(0f, 1f)
                        } else {
                            (1f - p * 2.4f).coerceIn(0f, 1f)
                        }
                    },
                    scaleProvider = {
                        val p = expandAnim.value.coerceIn(0f, 1f)
                        if (currentSpec == null || isOrigin || p <= 0.001f) 1f else lerp(1f, 0.90f, p)
                    },
                    clickableEnabled = entry.enabled && !isRowExpanded,
                    modifier = Modifier.weight(1f),
                    content = entry.content
                )
            }
            repeat(4 - rowItems.size) {
                Spacer(modifier = Modifier.weight(1f))
            }
        }

        // Expanding frosted stadium pill anchored directly on the tapped circle's column
        if (showPillLayer && currentSpec != null) {
            Box(
                modifier = Modifier
                    .offset { IntOffset(0, pillTopPx.roundToInt()) }
                    .layout { measurable, _ ->
                        val p = expandAnim.value
                        val pClamped = p.coerceIn(0f, 1.03f)
                        val curLeft = lerp(circleLeftPx, expandedLeftPx, pClamped).coerceIn(0f, rowWidthPx - 1f)
                        val curRight = lerp(circleRightPx, expandedRightPx, pClamped).coerceIn(curLeft + 1f, rowWidthPx)
                        val curW = (curRight - curLeft).roundToInt().coerceAtLeast(1)
                        val curH = pillHeightPx.roundToInt().coerceAtLeast(1)
                        val placeable = measurable.measure(Constraints.fixed(curW, curH))
                        layout(rowWidthPx.roundToInt(), curH) {
                            placeable.place(curLeft.roundToInt(), 0)
                        }
                    }
                    .graphicsLayer {
                        val p = expandAnim.value.coerceIn(0f, 1f)
                        alpha = (p / 0.16f).coerceIn(0f, 1f)
                    }
                    .clip(CircleShape)
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(Color(0x46FFFFFF), Color(0x30FFFFFF))
                        )
                    )
                    .border(width = 0.8.dp, color = Color(0x42FFFFFF), shape = CircleShape)
                    .testTag("quick_inline_pill_${currentSpec.itemTestTag}"),
                contentAlignment = Alignment.CenterStart
            ) {
                // Full-width option row stays stationary in card space as the pill wipes across it
                Row(
                    modifier = Modifier
                        .requiredWidth(expandedWidthDp)
                        .fillMaxHeight()
                        .graphicsLayer {
                            val p = expandAnim.value
                            val pClamped = p.coerceIn(0f, 1.03f)
                            val curLeft = lerp(circleLeftPx, expandedLeftPx, pClamped).coerceIn(0f, rowWidthPx - 1f)
                            translationX = expandedLeftPx - curLeft
                            alpha = ((p.coerceIn(0f, 1f) - 0.14f) / 0.45f).coerceIn(0f, 1f)
                        },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    currentSpec.options.forEach { option ->
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .clip(CircleShape)
                                .clickable(
                                    enabled = isRowExpanded,
                                    onClick = {
                                        option.onSelect()
                                        onCollapse()
                                    }
                                )
                                .testTag(option.testTag),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = option.label,
                                fontFamily = InterFontFamily,
                                fontWeight = if (option.selected) FontWeight.SemiBold else FontWeight.Medium,
                                fontSize = 14.sp,
                                color = if (option.selected) AccentOrange else PrimaryWhite,
                                maxLines = 1,
                                softWrap = false,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }
            }

            // Category title fades in centered directly below the expanded pill (same label band)
            Text(
                text = currentSpec.title,
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.Medium,
                fontSize = 11.sp,
                lineHeight = 13.sp,
                color = PrimaryWhite,
                maxLines = 1,
                softWrap = false,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 74.dp)
                    .graphicsLayer {
                        val p = expandAnim.value.coerceIn(0f, 1f)
                        alpha = ((p - 0.20f) / 0.45f).coerceIn(0f, 1f)
                    }
            )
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
    clickableEnabled: Boolean = enabled,
    circleAlphaProvider: () -> Float = { 1f },
    contentAlphaProvider: () -> Float = { 1f },
    labelAlphaProvider: () -> Float = { 1f },
    scaleProvider: () -> Float = { 1f },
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
            .clickable(enabled = clickableEnabled, onClick = onClick)
            .padding(vertical = 4.dp)
            .testTag(testTag),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier
                .size(64.dp)
                .graphicsLayer {
                    val s = scaleProvider()
                    scaleX = s
                    scaleY = s
                    alpha = circleAlphaProvider()
                },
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
                Box(
                    modifier = Modifier.graphicsLayer {
                        alpha = contentAlphaProvider()
                    },
                    contentAlignment = Alignment.Center
                ) {
                    content(contentTint)
                }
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
            maxLines = 1,
            softWrap = false,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 2.dp)
                .graphicsLayer { alpha = labelAlphaProvider() }
                .basicMarquee(
                    iterations = Int.MAX_VALUE,
                    initialDelayMillis = 700,
                    repeatDelayMillis = 1200,
                    velocity = 28.dp
                )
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
        topTint = Color(0x74494C52),
        midTint = Color(0xAC1E2025),
        bottomTint = Color(0xDE0D0E11),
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
        topTint = Color(0x784E5156),
        midTint = Color(0xB4202227),
        bottomTint = Color(0xEE08080A),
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
            listOf(MoreSubMode.TILT_SHIFT, MoreSubMode.PORTRAIT_VIDEO, null, null)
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
    modifier: Modifier = Modifier,
    onChangeAperture: (Float) -> Unit = {}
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
        ProParam.APERTURE -> {
            val list = caps.availableApertures
            if (list.size > 1) {
                val cur = state.apertureValue ?: list.first()
                val idx = list.indexOfFirst { abs(it - cur) < 0.05f }.takeIf { it >= 0 } ?: 0
                Triple(String.format(Locale.US, "ƒ/%.1f", list[idx]), idx.toFloat() / (list.size - 1), state.apertureAuto)
            } else {
                Triple(caps.apertureLabel, 0f, true)
            }
        }
    }

    FrostedGlassPanel(
        shape = RoundedCornerShape(26.dp),
        backdropState = backdropState,
        topTint = Color(0x6E45484E),
        midTint = Color(0xA41D1F23),
        bottomTint = Color(0xCC101114),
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
            val latestOnAperture by rememberUpdatedState(onChangeAperture)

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
                                ProParam.APERTURE -> {
                                    val list = curCaps.availableApertures
                                    if (list.size > 1) {
                                        val idx = (next * (list.size - 1)).roundToInt().coerceIn(0, list.lastIndex)
                                        latestOnAperture(list[idx])
                                    }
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
            InfoRow("Route", caps.activeLensRoute)
            InfoRow("Camera ID", caps.activeCameraId)
            if (!caps.activePhysicalId.isNullOrBlank()) {
                InfoRow("Requested phys ID", caps.activePhysicalId)
            }
            if (!caps.activePhysicalIdVerified.isNullOrBlank()) {
                InfoRow("Verified phys ID", caps.activePhysicalIdVerified)
            } else if (!caps.activePhysicalId.isNullOrBlank()) {
                InfoRow("Verified phys ID", "Unverified by HAL")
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
            if (caps.physicalIdErrors.isNotEmpty()) {
                val errSummary = caps.physicalIdErrors.entries.joinToString("; ") { "${it.key}: ${it.value}" }
                InfoRow("Phys errors", errSummary)
            }
            if (!caps.lastLensSwitchError.isNullOrBlank()) {
                InfoRow("Lens switch err", caps.lastLensSwitchError)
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
            val colorCaps = caps.videoColorCaps
            InfoRow("10-bit HEVC", if (colorCaps.supports10BitHevcEncoder) "Main10 supported" else "8-bit AVC fallback")
            InfoRow("BT.2020 gamut", if (colorCaps.cameraSupportsBt2020 || colorCaps.supports10BitHevcEncoder) "Available" else "Rec.709 only")
            InfoRow("O-Log / LOG", if (colorCaps.hardwareOLogAvailable) "Vendor key detected" else "Software curve (GPU)")
            if (!caps.lastYuvStageLabel.isNullOrBlank()) {
                InfoRow("YUV stage", caps.lastYuvStageLabel)
            }
            if (!caps.requestedVsActualVideoSummary.isNullOrBlank()) {
                InfoRow("YUV req/actual", caps.requestedVsActualVideoSummary)
            }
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
