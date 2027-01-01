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
) {
    val showWideFullScreen = activeLensZoom < 0.9f
    val digitalScaleTarget = if (activeLensZoom >= 3.0f) 3.5f else 1.0f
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
 * Gallery multi-lens zoom bar combining Camera Pro's `SpatialVideoZoomControl` behavior
 * (`0.5 / 1 / 2 / 3.5` presets + smooth horizontal drag zoom with auto-hiding ruler) with
 * Hasselblad's exact `ZoomSelectorRow` glass circle + orange readout styling.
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
        label = "gallery_hasselblad_zoom",
    )

    LaunchedEffect(showRuler, lastInteractionMs, isDragging) {
        if (showRuler && !isDragging) {
            delay(2_000L)
            if (!isDragging && System.currentTimeMillis() - lastInteractionMs >= 1_900L) {
                showRuler = false
            }
        }
    }

    val activePreset = remember(zoomRatio, presets) {
        presets.minByOrNull { abs(it - zoomRatio) } ?: 1.0f
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(52.dp)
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
        AnimatedContent(
            targetState = isDragging || showRuler,
            transitionSpec = { fadeIn(tween(150)) togetherWith fadeOut(tween(150)) },
            label = "gallery_zoom_ruler_switch",
        ) { rulerVisible ->
            if (rulerVisible) {
                // Minimalist Hasselblad-style continuous zoom ruler (auto-hides 2s after drag)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = formatGalleryZoomReadout(displayedZoom),
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 12.sp,
                        color = AccentOrange,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(bottom = 4.dp),
                    )
                    Canvas(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(22.dp)
                            .clip(RoundedCornerShape(11.dp)),
                    ) {
                        val w = size.width
                        val h = size.height
                        val cx = w / 2f
                        val logMin = ln(minZoom)
                        val logMax = ln(maxZoom)
                        val logCur = ln(displayedZoom.coerceIn(minZoom, maxZoom))
                        val span = (logMax - logMin).coerceAtLeast(0.01f)
                        val pxPerUnit = w * 0.52f / (span * 0.5f)

                        val tickCount = 36
                        for (i in 0..tickCount) {
                            val frac = i / tickCount.toFloat()
                            val tLog = logMin + frac * span
                            val x = cx + (tLog - logCur) * pxPerUnit
                            if (x < 0f || x > w) continue
                            val distFrac = (abs(x - cx) / (w / 2f)).coerceIn(0f, 1f)
                            val alpha = (1f - distFrac * distFrac).coerceIn(0.1f, 0.85f)
                            val isMajor = (i % 6 == 0)
                            val tickTop = if (isMajor) h * 0.22f else h * 0.44f
                            drawLine(
                                color = Color.White.copy(alpha = alpha),
                                start = Offset(x, tickTop),
                                end = Offset(x, h * 0.85f),
                                strokeWidth = if (isMajor) 2.2f else 1.2f,
                                cap = StrokeCap.Round,
                            )
                        }
                        // Active orange center needle
                        drawLine(
                            color = AccentOrange,
                            start = Offset(cx, 0f),
                            end = Offset(cx, h),
                            strokeWidth = 3.2f,
                            cap = StrokeCap.Round,
                        )
                    }
                }
            } else {
                Row(
                    modifier = Modifier.wrapContentWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy((-12).dp),
                ) {
                    presets.forEach { preset ->
                        val isSelected = abs(preset - activePreset) < 0.02f
                        val idleLabel = when {
                            abs(preset - 0.5f) < 0.05f -> "0.5"
                            abs(preset - 3.5f) < 0.05f -> "3.5"
                            else -> preset.roundToInt().toString()
                        }
                        val shownLabel = if (isSelected) formatGalleryZoomReadout(zoomRatio) else idleLabel
                        val sizeDp by animateDpAsState(
                            targetValue = if (isSelected) 33.dp else 28.dp,
                            animationSpec = spring(stiffness = Spring.StiffnessMedium),
                            label = "gallery_hasselblad_pill_size",
                        )
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                    role = Role.Button,
                                    onClickLabel = "Switch to ${idleLabel}× lens",
                                ) {
                                    showRuler = false
                                    onZoomChange(preset)
                                }
                                .testTag("${testTag}_$idleLabel"),
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(sizeDp)
                                    .clip(CircleShape)
                                    .background(if (isSelected) Color(0xB8565A62) else Color.Transparent)
                                    .border(
                                        width = if (isSelected) 0.5.dp else 0.dp,
                                        color = if (isSelected) Color(0x28FFFFFF) else Color.Transparent,
                                        shape = CircleShape,
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = shownLabel,
                                    fontFamily = InterFontFamily,
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                    fontSize = 11.5.sp,
                                    maxLines = 1,
                                    softWrap = false,
                                    color = if (isSelected) AccentOrange else PrimaryWhite,
                                    style = TextStyle(
                                        shadow = if (!isSelected) {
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
        }
    }
}

private fun formatGalleryZoomReadout(zoom: Float): String {
    val clamped = zoom.coerceIn(0.5f, 3.5f)
    val rounded = (clamped * 10f).roundToInt() / 10f
    return if (abs(rounded - rounded.roundToInt()) < 0.05f) {
        "${rounded.roundToInt()}×"
    } else {
        String.format(Locale.US, "%.1f×", rounded)
    }
}
