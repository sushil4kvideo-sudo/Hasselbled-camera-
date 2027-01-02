package com.example.ui.components

import android.view.TextureView
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.camera.ZoomStopAnimationDurationMillis
import com.example.camera.ZoomStopAnimationEasing
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt
import com.example.ui.theme.AccentOrange
import com.example.ui.theme.InterFontFamily
import com.example.ui.theme.PrimaryWhite

/**
 * Clean full-screen live dual-camera preview container for Special Video mode.
 *
 * Hosts both full-size 1× main and 0.5× ultra-wide TextureViews simultaneously (no PiP window,
 * no extra status text, no extra controls) so switching lenses during preview or recording
 * crossfades instantaneously with zero session rebuild.
 */
@Composable
fun SpecialVideoPreviewLayer(
    mainTextureView: TextureView,
    wideTextureView: TextureView,
    activeLensZoom: Float,
    modifier: Modifier = Modifier,
    wideFrameAvailable: Boolean = true,
    previewScaleOverride: Float? = null,
) {
    // Never fade main to 0f unless the ultra-wide layer actually has live frames (prevents black screen).
    val showWideFullScreen = activeLensZoom < 0.9f && wideFrameAvailable
    val digitalScaleTarget = previewScaleOverride ?: if (activeLensZoom >= 2.5f) 3.5f else 1.0f
    val animatedScale by animateFloatAsState(
        targetValue = digitalScaleTarget,
        animationSpec = tween(
            durationMillis = ZoomStopAnimationDurationMillis,
            easing = ZoomStopAnimationEasing,
        ),
        label = "special_video_zoom_scale",
    )
    val wideFullAlpha by animateFloatAsState(
        targetValue = if (showWideFullScreen) 1f else 0f,
        animationSpec = tween(durationMillis = 190, easing = FastOutSlowInEasing),
        label = "special_video_wide_alpha",
    )
    val mainFullAlpha by animateFloatAsState(
        targetValue = if (showWideFullScreen) 0f else 1f,
        animationSpec = tween(durationMillis = 190, easing = FastOutSlowInEasing),
        label = "special_video_main_alpha",
    )

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            .testTag("special_video_preview_layer"),
    ) {
        // Ultra-wide 0.5× TextureView always stays full-size behind main so its SurfaceTexture
        // remains reliably allocated on every device without showing any extra PiP window.
        AndroidView(
            factory = {
                (wideTextureView.parent as? android.view.ViewGroup)?.removeView(wideTextureView)
                wideTextureView
            },
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer(alpha = wideFullAlpha),
        )

        // Main 1× TextureView (scaled smoothly when viewing 3.5× virtual telephoto; sensor stream stays 1×)
        AndroidView(
            factory = {
                (mainTextureView.parent as? android.view.ViewGroup)?.removeView(mainTextureView)
                mainTextureView
            },
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer(
                    alpha = mainFullAlpha,
                    scaleX = if (!showWideFullScreen) animatedScale else 1f,
                    scaleY = if (!showWideFullScreen) animatedScale else 1f,
                ),
        )
    }
}

/**
 * Unified Hasselbled-style circular lens selector bar matching `ZoomSelectorRow` verbatim:
 * - Active pill: `33.dp` translucent grey glass circle (`#B8565A62`), `0.5.dp` `#28FFFFFF` border,
 *   orange `11.5.sp` SemiBold readout with `×` suffix (e.g. `1×`, `0.5×`, `3.5×`).
 * - Inactive pills: `28.dp` transparent target, crisp white `11.5.sp` Medium label with drop shadow.
 * - Spring size animation identical to the normal Camera lens bar.
 *
 * Used in BOTH live Camera Special Video mode AND Gallery Special Video playback.
 */
@Composable
fun HasselbladSpecialLensBar(
    activeLensZoom: Float,
    showWide: Boolean,
    showTelephoto: Boolean,
    onSelectLensZoom: (Float) -> Unit,
    modifier: Modifier = Modifier,
    wideLabel: String = "0.5",
    mainLabel: String = "1",
    teleLabel: String = "3.5",
    testTag: String = "special_video_lens_switcher",
) {
    data class SpecialLensStop(
        val zoomRatio: Float,
        val idleLabel: String,
        val activeLabel: String,
        val isSelected: Boolean,
    )

    val stops = remember(activeLensZoom, showWide, showTelephoto, wideLabel, mainLabel, teleLabel) {
        buildList {
            if (showWide) {
                add(SpecialLensStop(0.5f, wideLabel, "${wideLabel}×", activeLensZoom < 0.9f))
            }
            add(SpecialLensStop(1.0f, mainLabel, "${mainLabel}×", activeLensZoom in 0.9f..2.5f))
            if (showTelephoto) {
                add(SpecialLensStop(3.5f, teleLabel, "${teleLabel}×", activeLensZoom >= 2.5f))
            }
        }
    }

    Row(
        modifier = modifier.testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy((-12).dp),
    ) {
        stops.forEach { stop ->
            val sizeDp by animateDpAsState(
                targetValue = if (stop.isSelected) 33.dp else 28.dp,
                animationSpec = spring(stiffness = Spring.StiffnessMedium),
                label = "hasselblad_special_pill_size",
            )
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        role = Role.Button,
                        onClickLabel = "Switch to ${stop.activeLabel} lens",
                    ) { onSelectLensZoom(stop.zoomRatio) }
                    .testTag("${testTag}_${stop.idleLabel}"),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(sizeDp)
                        .clip(CircleShape)
                        .background(if (stop.isSelected) Color(0xB8565A62) else Color.Transparent)
                        .border(
                            width = if (stop.isSelected) 0.5.dp else 0.dp,
                            color = if (stop.isSelected) Color(0x28FFFFFF) else Color.Transparent,
                            shape = CircleShape,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (stop.isSelected) stop.activeLabel else stop.idleLabel,
                        fontFamily = InterFontFamily,
                        fontWeight = if (stop.isSelected) FontWeight.SemiBold else FontWeight.Medium,
                        fontSize = 11.5.sp,
                        maxLines = 1,
                        softWrap = false,
                        color = if (stop.isSelected) AccentOrange else PrimaryWhite,
                        style = TextStyle(
                            shadow = if (!stop.isSelected) {
                                Shadow(
                                    color = Color(0x99000000),
                                    offset = Offset(0f, 1f),
                                    blurRadius = 3f,
                                )
                            } else null,
                        ),
                    )
                }
            }
        }
    }
}

/**
 * Live Camera Special Video lens bar preserving the original Hasselbled `ZoomSelectorRow`
 * appearance with no extra buttons, text, or PiP controls.
 */
@Composable
fun SpecialVideoLensSwitcher(
    activeLensZoom: Float,
    virtualTelephotoEnabled: Boolean,
    onSelectLensZoom: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    HasselbladSpecialLensBar(
        activeLensZoom = activeLensZoom,
        showWide = true,
        showTelephoto = virtualTelephotoEnabled,
        onSelectLensZoom = onSelectLensZoom,
        testTag = "special_video_lens_switcher",
        modifier = modifier,
    )
}

/**
 * Camera Pro-style vertical side lens selector for Special Video mode.
 *
 * Always remains visible during BOTH preview and active recording, displaying all three
 * lens stops (`0.5`, `1`, `3.5`) with clear active highlight, full `48.dp` touch targets,
 * and subtle availability dot when a secondary lens is running live or zoomed logically.
 */
@Composable
fun SpecialVideoSideLensRail(
    activeLensZoom: Float,
    wideAvailable: Boolean,
    teleAvailable: Boolean,
    isRecording: Boolean,
    onSelectLensZoom: (Float) -> Unit,
    modifier: Modifier = Modifier,
    wideLabel: String = "0.5",
    mainLabel: String = "1",
    teleLabel: String = "3.5",
    testTag: String = "special_video_side_lens_rail",
) {
    data class RailStop(
        val zoomRatio: Float,
        val idleLabel: String,
        val activeLabel: String,
        val isSelected: Boolean,
        val isLive: Boolean,
    )

    val stops = remember(activeLensZoom, wideAvailable, teleAvailable, wideLabel, mainLabel, teleLabel) {
        listOf(
            RailStop(
                zoomRatio = 3.5f,
                idleLabel = teleLabel,
                activeLabel = "${teleLabel}×",
                isSelected = activeLensZoom >= 2.5f,
                isLive = teleAvailable,
            ),
            RailStop(
                zoomRatio = 1.0f,
                idleLabel = mainLabel,
                activeLabel = "${mainLabel}×",
                isSelected = activeLensZoom in 0.9f..2.5f,
                isLive = true,
            ),
            RailStop(
                zoomRatio = 0.5f,
                idleLabel = wideLabel,
                activeLabel = "${wideLabel}×",
                isSelected = activeLensZoom < 0.9f,
                isLive = wideAvailable,
            ),
        )
    }

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(28.dp))
            .background(Color(0x8814161A))
            .border(width = 0.75.dp, color = Color(0x33FFFFFF), shape = RoundedCornerShape(28.dp))
            .padding(vertical = 4.dp, horizontal = 2.dp)
            .testTag(testTag),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        stops.forEach { stop ->
            val pillSize by animateDpAsState(
                targetValue = if (stop.isSelected) 38.dp else 32.dp,
                animationSpec = spring(stiffness = Spring.StiffnessMedium),
                label = "special_side_rail_pill_size",
            )
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        role = Role.Button,
                        onClickLabel = "Switch to ${stop.activeLabel} lens",
                    ) { onSelectLensZoom(stop.zoomRatio) }
                    .testTag("${testTag}_${stop.idleLabel}"),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(pillSize)
                        .clip(CircleShape)
                        .background(
                            if (stop.isSelected) Color(0xCC565A62)
                            else Color(0x33000000),
                        )
                        .border(
                            width = if (stop.isSelected) 1.dp else 0.5.dp,
                            color = if (stop.isSelected) AccentOrange else Color(0x28FFFFFF),
                            shape = CircleShape,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = if (stop.isSelected) stop.activeLabel else stop.idleLabel,
                            fontFamily = InterFontFamily,
                            fontWeight = if (stop.isSelected) FontWeight.Bold else FontWeight.Medium,
                            fontSize = if (stop.isSelected) 11.5.sp else 11.sp,
                            maxLines = 1,
                            softWrap = false,
                            color = when {
                                stop.isSelected -> AccentOrange
                                stop.isLive -> PrimaryWhite
                                else -> PrimaryWhite.copy(alpha = 0.72f)
                            },
                            style = TextStyle(
                                shadow = Shadow(
                                    color = Color(0x99000000),
                                    offset = Offset(0f, 1f),
                                    blurRadius = 3f,
                                ),
                            ),
                        )
                    }
                    if (isRecording && stop.isLive) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = 3.dp)
                                .size(3.5.dp)
                                .clip(CircleShape)
                                .background(if (stop.isSelected) AccentOrange else Color(0xFF4ADE80)),
                        )
                    }
                }
            }
        }
    }
}

/**
 * Gallery multi-lens zoom bar matching Camera Pro's `SpatialVideoZoomControl` + `ZoomContinuousRuler`
 * pixel-for-pixel:
 * - Presets: `0.5` / `1` / `2` / `3.5` (shows `0.5x` / `1x` / `2x` / `3.5x` when selected)
 * - Active pill: `29.dp` circle `#484651`, bold `14.sp` white text (`abs(zoom - preset) <= 0.045f`)
 * - Inactive pill: `43.dp` stop width, `13.sp` medium white text
 * - Horizontal drag switches smoothly (`exp(-dragAmount * 0.0027)`) to the exact logarithmic
 *   `ZoomContinuousRuler` with `#FFD52A` center needle, floating readout above the track
 *   (zero layout shift), close button, and 2-second auto-hide.
 */
@Composable
fun HasselbladGalleryZoomBar(
    zoomRatio: Float,
    showWide: Boolean,
    showTelephoto: Boolean,
    onZoomChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    testTag: String = "gallery_special_lens_switcher",
) {
    val minZoom = if (showWide) 0.5f else 1.0f
    val maxZoom = if (showTelephoto || showWide) 3.5f else 2.0f
    val presets = remember(showWide, showTelephoto) {
        buildList {
            if (showWide) add(0.5f)
            add(1.0f)
            add(2.0f)
            if (showTelephoto || showWide) add(3.5f)
        }
    }

    val currentZoom by rememberUpdatedState(zoomRatio.coerceIn(minZoom, maxZoom))
    val latestOnZoomChange by rememberUpdatedState(onZoomChange)
    val haptics = LocalHapticFeedback.current
    var isDragging by remember { mutableStateOf(false) }
    var showRuler by remember { mutableStateOf(false) }
    var dragZoom by remember { mutableFloatStateOf(zoomRatio.coerceIn(minZoom, maxZoom)) }
    var lastInteractionMs by remember { mutableLongStateOf(0L) }

    val displayedZoom by animateFloatAsState(
        targetValue = if (isDragging) dragZoom else zoomRatio.coerceIn(minZoom, maxZoom),
        animationSpec = tween(durationMillis = 130, easing = FastOutSlowInEasing),
        label = "gallerySpatialZoomControl",
    )

    LaunchedEffect(showRuler, lastInteractionMs, isDragging) {
        if (showRuler && !isDragging) {
            delay(2_000L)
            if (!isDragging && System.currentTimeMillis() - lastInteractionMs >= 1_900L) {
                showRuler = false
            }
        }
    }

    val rulerYellow = Color(0xFFFFD52A)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(48.dp)
            .pointerInput(minZoom, maxZoom) {
                detectHorizontalDragGestures(
                    onDragStart = {
                        dragZoom = currentZoom
                        isDragging = true
                        showRuler = true
                        lastInteractionMs = System.currentTimeMillis()
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    },
                    onHorizontalDrag = { change, dragAmount ->
                        change.consume()
                        dragZoom = (dragZoom * exp(-dragAmount.toDouble() * 0.0027).toFloat())
                            .coerceIn(minZoom, maxZoom)
                        lastInteractionMs = System.currentTimeMillis()
                        latestOnZoomChange(dragZoom)
                    },
                    onDragEnd = {
                        isDragging = false
                        lastInteractionMs = System.currentTimeMillis()
                    },
                    onDragCancel = {
                        isDragging = false
                        lastInteractionMs = System.currentTimeMillis()
                    },
                )
            }
            .testTag(testTag),
        contentAlignment = Alignment.Center,
    ) {
        if (isDragging || showRuler) {
            // Exact Camera Pro ZoomContinuousRuler (33.dp pill height, zero layout shift)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(33.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.4f)),
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val safeZoom = displayedZoom.coerceAtLeast(0.001f).toDouble()
                        val centerX = size.width / 2f
                        val centerY = size.height / 2f
                        val halfTickRange = (size.width / 2f - 48.dp.toPx()).coerceAtLeast(0f)
                        if (halfTickRange > 0f) {
                            val logRangePerPixel = ln(1.5) / (halfTickRange * 2.0)
                            val visibleMin = maxOf(
                                minZoom.toDouble(),
                                safeZoom * exp(-halfTickRange * logRangePerPixel),
                            )
                            val visibleMax = minOf(
                                maxZoom.toDouble(),
                                safeZoom * exp(halfTickRange * logRangePerPixel),
                            )
                            val tickLogStep = ln(1.01)
                            if (visibleMin > 0.0 && visibleMax >= visibleMin) {
                                val firstTick = kotlin.math.ceil(ln(visibleMin) / tickLogStep).toInt()
                                val lastTick = kotlin.math.floor(ln(visibleMax) / tickLogStep).toInt()
                                for (tickIndex in firstTick..lastTick) {
                                    val tickZoom = exp(tickIndex * tickLogStep)
                                    val x = centerX + (ln(tickZoom / safeZoom) / logRangePerPixel).toFloat()
                                    if (x < centerX - halfTickRange || x > centerX + halfTickRange) continue
                                    val majorTick = tickIndex % 5 == 0
                                    val tickHeight = if (majorTick) 17.dp.toPx() else 11.dp.toPx()
                                    drawLine(
                                        color = Color.White.copy(alpha = if (majorTick) 0.86f else 0.58f),
                                        start = Offset(x, centerY - tickHeight / 2f),
                                        end = Offset(x, centerY + tickHeight / 2f),
                                        strokeWidth = if (majorTick) 1.35.dp.toPx() else 1.dp.toPx(),
                                    )
                                }
                            }
                        }
                    }
                    // Fixed Camera Pro yellow center needle
                    Box(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .size(width = 2.5.dp, height = 22.dp)
                            .clip(CircleShape)
                            .background(rulerYellow),
                    )
                    // Close button with full 48.dp touch target
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .size(48.dp)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                role = Role.Button,
                                onClickLabel = "Close zoom ruler",
                            ) {
                                showRuler = false
                                isDragging = false
                            },
                        contentAlignment = Alignment.CenterEnd,
                    ) {
                        Box(
                            modifier = Modifier
                                .padding(end = 6.dp)
                                .size(25.dp)
                                .clip(CircleShape)
                                .background(Color.Black.copy(alpha = 0.4f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Canvas(modifier = Modifier.size(11.dp)) {
                                val stroke = 1.7.dp.toPx()
                                val inset = size.width * 0.22f
                                drawLine(
                                    color = Color.White.copy(alpha = 0.94f),
                                    start = Offset(inset, inset),
                                    end = Offset(size.width - inset, size.height - inset),
                                    strokeWidth = stroke,
                                )
                                drawLine(
                                    color = Color.White.copy(alpha = 0.94f),
                                    start = Offset(size.width - inset, inset),
                                    end = Offset(inset, size.height - inset),
                                    strokeWidth = stroke,
                                )
                            }
                        }
                    }
                }
                // Live zoom readout floating above the pill (zero layout jump)
                Text(
                    text = formatGalleryZoomReadout(displayedZoom),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(bottom = 0.dp)
                        .graphicsLayer { translationY = -20.dp.toPx() },
                    style = TextStyle(
                        fontFamily = InterFontFamily,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = rulerYellow,
                        shadow = Shadow(
                            color = Color(0xCC000000),
                            offset = Offset(0f, 1f),
                            blurRadius = 4f,
                        ),
                    ),
                    maxLines = 1,
                    softWrap = false,
                )
            }
        } else {
            // Exact Camera Pro preset pills (0.5 / 1 / 2 / 3.5)
            Row(
                modifier = Modifier
                    .wrapContentWidth()
                    .height(48.dp),
                horizontalArrangement = Arrangement.spacedBy(0.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                presets.forEach { preset ->
                    val selected = abs(zoomRatio - preset) <= 0.045f
                    val label = when {
                        abs(preset - 0.5f) < 0.05f -> "0.5"
                        abs(preset - 3.5f) < 0.05f -> "3.5"
                        else -> preset.roundToInt().toString()
                    }
                    Box(
                        modifier = Modifier
                            .size(width = 48.dp, height = 48.dp)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                role = Role.Button,
                                onClickLabel = "Switch to ${label}x lens",
                            ) {
                                showRuler = false
                                onZoomChange(preset)
                            }
                            .testTag("${testTag}_$label"),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (selected) {
                            Box(
                                modifier = Modifier
                                    .size(29.dp)
                                    .clip(CircleShape)
                                    .background(Color(0xFF484651)),
                            )
                        }
                        Text(
                            text = if (selected) "${label}x" else label,
                            style = TextStyle(
                                fontFamily = InterFontFamily,
                                fontSize = if (selected) 14.sp else 13.sp,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                color = Color.White,
                                shadow = if (!selected) {
                                    Shadow(
                                        color = Color(0xAA000000),
                                        offset = Offset(0f, 1f),
                                        blurRadius = 3f,
                                    )
                                } else null,
                            ),
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
        }
    }
}

private fun formatGalleryZoomReadout(zoom: Float): String {
    val clamped = zoom.coerceIn(0.5f, 3.5f)
    val rounded = (clamped * 10f).roundToInt() / 10f
    return if (abs(rounded - rounded.roundToInt()) < 0.05f) {
        "${rounded.roundToInt()}x"
    } else {
        String.format(Locale.US, "%.1fx", rounded)
    }
}
