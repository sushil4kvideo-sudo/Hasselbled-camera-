package com.example.ui.components

import android.net.Uri
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.example.R
import com.example.camera.LogProfile
import com.example.data.ActivePanel
import com.example.data.CameraUiState
import com.example.data.FlashMode
import com.example.data.MoreSubMode
import com.example.data.PrimaryMode
import com.example.ui.theme.AccentOrange
import com.example.ui.theme.AccentOrangeBright
import com.example.ui.theme.AccentOrangeDeep
import com.example.ui.theme.CameraMotion
import com.example.ui.theme.DarkButtonBg
import com.example.ui.theme.DarkPillBg
import com.example.ui.theme.GalleryBorderColor
import com.example.ui.theme.InterFontFamily
import com.example.ui.theme.ModePillActiveBg
import com.example.ui.theme.PrimaryWhite
import com.example.ui.theme.PureBlack
import com.example.ui.theme.RecordRed
import com.example.ui.theme.RecordRedDeep
import com.example.ui.theme.pressScale
import com.example.ui.theme.ShutterOuterRing
import com.example.ui.theme.ShutterOuterStroke
import com.example.ui.theme.SubtleWhite
import com.example.ui.theme.VideoGlassButtonBg
import com.example.ui.theme.ZoomSelectedBg
import java.util.Locale
import kotlin.math.abs

/**
 * Top control bar faithful to Screenshots 2 (PRO), 4/5 (PHOTO), 6 (MORE), 8 (Quick Settings active),
 * 9 (expanded Flash pill), and 10 (VIDEO overlay on live preview).
 */
@Composable
fun TopControlBar(
    state: CameraUiState,
    onFlashTogglePanel: () -> Unit,
    onFlashSelected: (FlashMode) -> Unit,
    onEvTogglePanel: () -> Unit,
    onLensScanClick: () -> Unit,
    onQuickSettingsToggle: () -> Unit,
    onVideoQualityToggle: () -> Unit,
    modifier: Modifier = Modifier,
    onQuickButtonBounds: (Rect) -> Unit = {},
    onVideoQualityPillBounds: (Rect) -> Unit = {}
) {
    val flashCd = stringResource(R.string.cd_flash)
    val quickCd = stringResource(R.string.cd_quick_settings)
    val scanCd = stringResource(R.string.cd_lens_scan)

    // Hide top controls when on the MORE sheet (Screenshot 6)
    if (state.primaryMode == PrimaryMode.MORE && state.activeMoreSubMode == null) {
        Spacer(modifier = modifier.fillMaxWidth().height(48.dp))
        return
    }

    val isVideo = state.isVideoActive
    val isPro = state.isProActive
    val isPano = state.activeMoreSubMode == MoreSubMode.PANO
    val isProVideo = state.activeMoreSubMode == MoreSubMode.PRO_VIDEO
    val isQuickOpen = state.activePanel == ActivePanel.QUICK_SETTINGS
    val isFlashExpanded = state.activePanel == ActivePanel.FLASH

    if (isPano) {
        val dotsBg by animateColorAsState(
            targetValue = if (isQuickOpen) PrimaryWhite else VideoGlassButtonBg,
            label = "pano_quick_dots_bg"
        )
        val dotsColor by animateColorAsState(
            targetValue = if (isQuickOpen) PureBlack else PrimaryWhite,
            label = "pano_quick_dots_fg"
        )
        Box(
            modifier = modifier
                .fillMaxWidth()
                .height(48.dp)
                .padding(horizontal = 14.dp),
            contentAlignment = Alignment.CenterEnd
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .onGloballyPositioned { coords ->
                        onQuickButtonBounds(
                            Rect(
                                offset = coords.positionInRoot(),
                                size = Size(coords.size.width.toFloat(), coords.size.height.toFloat())
                            )
                        )
                    }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onQuickSettingsToggle
                    )
                    .semantics { contentDescription = quickCd }
                    .testTag("quick_settings_button"),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(39.dp)
                        .clip(CircleShape)
                        .background(dotsBg)
                        .border(0.55.dp, Color(0x20FFFFFF), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    SixDotMenuIcon(color = dotsColor, size = 19.dp)
                }
            }
        }
        return
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(48.dp)
            .padding(start = 14.dp, end = if (!isVideo && !isPro) 7.dp else 14.dp),
        contentAlignment = Alignment.Center
    ) {
        AnimatedContent(
            targetState = isFlashExpanded,
            transitionSpec = {
                (fadeIn(tween(170)) + scaleIn(
                    initialScale = 0.72f,
                    transformOrigin = TransformOrigin(0.08f, 0.5f),
                    animationSpec = spring(
                        dampingRatio = Spring.DampingRatioMediumBouncy,
                        stiffness = Spring.StiffnessMediumLow
                    )
                )) togetherWith (fadeOut(tween(120)) + scaleOut(
                    targetScale = 0.80f,
                    transformOrigin = TransformOrigin(0.08f, 0.5f)
                ))
            },
            label = "flash_bar_transition"
        ) { expanded ->
            if (expanded) {
                // Screenshot 9: Full-width expanded Flash pill
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(42.dp)
                        .clip(CircleShape)
                        .background(if (isVideo) Color(0xCC18181A) else DarkPillBg)
                        .border(0.75.dp, Color(0x28FFFFFF), CircleShape)
                        .padding(horizontal = 12.dp)
                        .padding(end = if (!isVideo && !isPro) 7.dp else 0.dp)
                        .testTag("flash_expanded_pill"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Box(
                        modifier = Modifier
                            .size(30.dp)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = onFlashTogglePanel
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        FlashBurstIcon(mode = state.flashMode, color = PrimaryWhite, size = 21.dp)
                    }

                    FlashOptionText(
                        label = stringResource(R.string.flash_off),
                        selected = state.flashMode == FlashMode.OFF,
                        onClick = { onFlashSelected(FlashMode.OFF) },
                        testTag = "flash_option_off"
                    )
                    FlashOptionText(
                        label = stringResource(R.string.flash_on),
                        selected = state.flashMode == FlashMode.ON,
                        onClick = { onFlashSelected(FlashMode.ON) },
                        testTag = "flash_option_on"
                    )
                    FlashOptionText(
                        label = stringResource(R.string.flash_auto),
                        selected = state.flashMode == FlashMode.AUTO,
                        onClick = { onFlashSelected(FlashMode.AUTO) },
                        testTag = "flash_option_auto"
                    )
                    FlashOptionText(
                        label = stringResource(R.string.flash_always_on),
                        selected = state.flashMode == FlashMode.ALWAYS_ON,
                        onClick = { onFlashSelected(FlashMode.ALWAYS_ON) },
                        testTag = "flash_option_always_on"
                    )
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    // Left control
                    val buttonBg = if (isVideo) VideoGlassButtonBg else DarkButtonBg
                    if (isPro) {
                        // Circular Flash Button (Pro / Pro Video)
                        val flashBtnInteraction = remember { MutableInteractionSource() }
                        val flashIconColor by animateColorAsState(
                            targetValue = if (state.flashMode != FlashMode.OFF) AccentOrange else PrimaryWhite,
                            animationSpec = CameraMotion.enterTween(140),
                            label = "pro_flash_icon_color"
                        )
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .pressScale(flashBtnInteraction, pressedScale = 0.88f)
                                .clickable(
                                    interactionSource = flashBtnInteraction,
                                    indication = null,
                                    onClick = onFlashTogglePanel
                                )
                                .semantics { contentDescription = flashCd }
                                .testTag("flash_button"),
                            contentAlignment = Alignment.CenterStart
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(39.dp)
                                    .clip(CircleShape)
                                    .background(buttonBg)
                                    .border(0.6.dp, Color(0x22FFFFFF), CircleShape),
                                contentAlignment = Alignment.Center
                            ) {
                                FlashBurstIcon(
                                    mode = state.flashMode,
                                    color = flashIconColor,
                                    size = 21.dp
                                )
                            }
                        }
                    } else {
                        // PHOTO / PORTRAIT combined pill: visual 33dp x ~86dp inside 48dp touch height
                        Box(
                            modifier = Modifier.height(48.dp),
                            contentAlignment = Alignment.CenterStart
                        ) {
                            Row(
                                modifier = Modifier
                                    .height(33.dp)
                                    .clip(CircleShape)
                                    .background(if (isVideo) VideoGlassButtonBg else DarkPillBg)
                                    .border(0.6.dp, Color(0x20FFFFFF), CircleShape)
                                    .padding(start = 6.dp, end = 11.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                val evHighlighted = state.activePanel == ActivePanel.EV || abs(state.evValue) > 0.05f
                                val flashPillColor by animateColorAsState(
                                    targetValue = if (state.flashMode != FlashMode.OFF) AccentOrange else PrimaryWhite,
                                    animationSpec = CameraMotion.enterTween(140),
                                    label = "pill_flash_color"
                                )
                                val evLabelColor by animateColorAsState(
                                    targetValue = if (evHighlighted) AccentOrange else SubtleWhite,
                                    animationSpec = CameraMotion.enterTween(140),
                                    label = "ev_label_color"
                                )
                                val evValueColor by animateColorAsState(
                                    targetValue = if (evHighlighted) AccentOrange else PrimaryWhite,
                                    animationSpec = CameraMotion.enterTween(140),
                                    label = "ev_value_color"
                                )
                                FlashBurstIcon(
                                    mode = state.flashMode,
                                    color = flashPillColor,
                                    size = 18.dp
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = stringResource(R.string.ev_label),
                                    fontFamily = InterFontFamily,
                                    fontWeight = FontWeight.Medium,
                                    fontSize = 9.5.sp,
                                    color = evLabelColor,
                                    modifier = Modifier.padding(end = 3.dp, bottom = 2.5.dp)
                                )
                                Text(
                                    text = formatEv(state.evValue),
                                    fontFamily = InterFontFamily,
                                    fontWeight = FontWeight.Medium,
                                    fontSize = 12.5.sp,
                                    color = evValueColor
                                )
                            }
                            Row(
                                modifier = Modifier.matchParentSize(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .width(34.dp)
                                        .height(48.dp)
                                        .clickable(
                                            interactionSource = remember { MutableInteractionSource() },
                                            indication = null,
                                            onClick = onFlashTogglePanel
                                        )
                                        .semantics { contentDescription = flashCd }
                                        .testTag("flash_button")
                                )
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .clickable(
                                            interactionSource = remember { MutableInteractionSource() },
                                            indication = null,
                                            onClick = onEvTogglePanel
                                        )
                                        .testTag("ev_indicator_button")
                                )
                            }
                        }
                    }

                    // Center recording indicator when actively recording video
                    AnimatedVisibility(
                        visible = state.isRecording,
                        enter = fadeIn(CameraMotion.enterTween(160)) + scaleIn(
                            initialScale = 0.88f,
                            animationSpec = CameraMotion.snappySpring()
                        ),
                        exit = fadeOut(CameraMotion.exitTween(130)) + scaleOut(
                            targetScale = 0.90f,
                            animationSpec = CameraMotion.exitTween(130)
                        )
                    ) {
                        RecordingTimerBadge(durationSec = state.recordingDurationSec)
                    }

                    // Right controls
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(if (!isVideo && !isPro) (-5).dp else 10.dp)
                    ) {
                        if (isVideo) {
                            // Video resolution·FPS pill (Screenshot 10: "1080·30")
                            val videoPillInteraction = remember { MutableInteractionSource() }
                            val videoPillBg by animateColorAsState(
                                targetValue = if (state.activePanel == ActivePanel.VIDEO_QUALITY) PrimaryWhite else VideoGlassButtonBg,
                                animationSpec = CameraMotion.enterTween(150),
                                label = "video_quality_pill_bg"
                            )
                            val videoPillFg by animateColorAsState(
                                targetValue = if (state.activePanel == ActivePanel.VIDEO_QUALITY) PureBlack else PrimaryWhite,
                                animationSpec = CameraMotion.enterTween(150),
                                label = "video_quality_pill_fg"
                            )
                            Box(
                                modifier = Modifier
                                    .height(39.dp)
                                    .pressScale(videoPillInteraction, pressedScale = 0.93f)
                                    .onGloballyPositioned { coords ->
                                        onVideoQualityPillBounds(
                                            Rect(
                                                offset = coords.positionInRoot(),
                                                size = Size(coords.size.width.toFloat(), coords.size.height.toFloat())
                                            )
                                        )
                                    }
                                    .clip(CircleShape)
                                    .background(videoPillBg)
                                    .border(0.6.dp, Color(0x28FFFFFF), CircleShape)
                                    .clickable(
                                        interactionSource = videoPillInteraction,
                                        indication = null,
                                        onClick = onVideoQualityToggle
                                    )
                                    .padding(horizontal = 14.dp)
                                    .testTag("video_quality_pill"),
                                contentAlignment = Alignment.Center
                            ) {
                                val videoPillText = when {
                                    isProVideo -> {
                                        val fmt = when (state.activeLogProfile) {
                                            LogProfile.OFF -> stringResource(R.string.format_sdr)
                                            LogProfile.O_LOG_SW -> "O-LOG"
                                            LogProfile.PRO_LOG -> "LOG"
                                        }
                                        "${state.videoResolution.shortLabel}·${state.videoFrameRate.value}·$fmt"
                                    }
                                    state.isSlowMoActive -> {
                                        val factor = (state.videoFrameRate.value / 30).coerceAtLeast(1)
                                        "${state.videoResolution.shortLabel}·${state.videoFrameRate.value}·${factor}×"
                                    }
                                    state.isTimeLapseActive -> {
                                        val interval = com.example.camera.TimeLapseScheduleMath.formatIntervalShort(state.timeLapseIntervalSec)
                                        "${state.videoResolution.shortLabel}·$interval"
                                    }
                                    else -> "${state.videoResolution.shortLabel}·${state.videoFrameRate.value}"
                                }
                                Text(
                                    text = videoPillText,
                                    fontFamily = InterFontFamily,
                                    fontWeight = FontWeight.Medium,
                                    fontSize = 14.sp,
                                    letterSpacing = 0.2.sp,
                                    color = videoPillFg
                                )
                            }
                        } else if (!isPro) {
                            // Smart Scan / Lens button (33dp visual inside 48dp touch target, spaced 43dp center-to-center)
                            val scanInteraction = remember { MutableInteractionSource() }
                            Box(
                                modifier = Modifier
                                    .size(48.dp)
                                    .pressScale(scanInteraction, pressedScale = 0.88f)
                                    .clickable(
                                        interactionSource = scanInteraction,
                                        indication = null,
                                        onClick = onLensScanClick
                                    )
                                    .semantics { contentDescription = scanCd }
                                    .testTag("lens_scan_button"),
                                contentAlignment = Alignment.Center
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(33.dp)
                                        .clip(CircleShape)
                                        .background(DarkButtonBg)
                                        .border(0.55.dp, Color(0x1CFFFFFF), CircleShape),
                                    contentAlignment = Alignment.Center
                                ) {
                                    LensScanIcon(color = PrimaryWhite, size = 17.dp)
                                }
                            }
                        }

                        // Six-dot Quick Settings button (33dp visual in Photo / 39dp in Video inside 48dp touch target)
                        val dotsBg by animateColorAsState(
                            targetValue = when {
                                isQuickOpen -> PrimaryWhite
                                isVideo -> VideoGlassButtonBg
                                else -> DarkButtonBg
                            },
                            label = "quick_dots_bg"
                        )
                        val dotsColor by animateColorAsState(
                            targetValue = if (isQuickOpen) PureBlack else PrimaryWhite,
                            label = "quick_dots_fg"
                        )
                        val dotsInteraction = remember { MutableInteractionSource() }
                        val dotsVisualSize = if (!isVideo && !isPro) 33.dp else 39.dp
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .pressScale(dotsInteraction, pressedScale = 0.88f)
                                .onGloballyPositioned { coords ->
                                    onQuickButtonBounds(
                                        Rect(
                                            offset = coords.positionInRoot(),
                                            size = Size(coords.size.width.toFloat(), coords.size.height.toFloat())
                                        )
                                    )
                                }
                                .clickable(
                                    interactionSource = dotsInteraction,
                                    indication = null,
                                    onClick = onQuickSettingsToggle
                                )
                                .semantics { contentDescription = quickCd }
                                .testTag("quick_settings_button"),
                            contentAlignment = Alignment.Center
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(dotsVisualSize)
                                    .clip(CircleShape)
                                    .background(dotsBg)
                                    .border(0.55.dp, Color(0x20FFFFFF), CircleShape),
                                contentAlignment = Alignment.Center
                            ) {
                                SixDotMenuIcon(
                                    color = dotsColor,
                                    size = if (!isVideo && !isPro) 16.dp else 19.dp
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FlashOptionText(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    testTag: String
) {
    val textColor by animateColorAsState(
        targetValue = if (selected) AccentOrange else PrimaryWhite,
        animationSpec = CameraMotion.enterTween(140),
        label = "flash_option_color"
    )
    Text(
        text = label,
        fontFamily = InterFontFamily,
        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
        fontSize = 14.sp,
        color = textColor,
        modifier = Modifier
            .clip(CircleShape)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 8.dp)
            .testTag(testTag)
    )
}

@Composable
private fun RecordingTimerBadge(durationSec: Long) {
    val pulseTransition = rememberInfiniteTransition(label = "rec_dot_pulse")
    val dotAlpha by pulseTransition.animateFloat(
        initialValue = 1.0f,
        targetValue = 0.28f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 650, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "rec_dot_alpha"
    )
    Row(
        modifier = Modifier
            .height(30.dp)
            .clip(CircleShape)
            .background(Color(0xB8000000))
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .graphicsLayer { alpha = dotAlpha }
                .clip(CircleShape)
                .background(RecordRed)
        )
        Text(
            text = formatDuration(durationSec),
            fontFamily = InterFontFamily,
            fontWeight = FontWeight.SemiBold,
            fontSize = 13.sp,
            color = PrimaryWhite
        )
    }
}

@Composable
private fun NightCaptureRingOverlay(modifier: Modifier = Modifier) {
    val nightRingTransition = rememberInfiniteTransition(label = "night_shutter_ring")
    val nightRingRotation by nightRingTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 950, easing = LinearEasing)
        ),
        label = "night_shutter_ring_rotation"
    )
    Canvas(modifier = modifier.fillMaxSize()) {
        val inset = 2.0.dp.toPx()
        drawArc(
            color = AccentOrangeBright,
            startAngle = nightRingRotation - 90f,
            sweepAngle = 265f,
            useCenter = false,
            topLeft = Offset(inset, inset),
            size = Size(size.width - inset * 2f, size.height - inset * 2f),
            style = androidx.compose.ui.graphics.drawscope.Stroke(
                width = 2.5.dp.toPx(),
                cap = androidx.compose.ui.graphics.StrokeCap.Round
            )
        )
    }
}

/**
 * Compact zoom pill selector matching Screenshots 2, 3, 5, 9, 10:
 *   0.6   ( 1× )   2
 * Tapping an inactive preset jumps smoothly; tapping the active pill or dragging opens the Zoom Arc Dial!
 */
@Composable
fun ZoomSelectorRow(
    zoomRatio: Float,
    minZoom: Float,
    maxZoom: Float,
    onSelectZoom: (Float) -> Unit,
    onOpenDial: () -> Unit,
    modifier: Modifier = Modifier,
    rearLensOptions: List<com.example.data.RearLensUiOption> = emptyList(),
    selectedRearLensIndex: Int = 0,
    onSelectRearLens: (Int, Float) -> Unit = { _, z -> onSelectZoom(z) },
    onBoundsChanged: (Rect) -> Unit = {},
    bottomAligned: Boolean = false,
    onDragZoomChange: (Float) -> Unit = onSelectZoom
) {
    val haptics = LocalHapticFeedback.current
    val density = LocalDensity.current
    val latestOnOpenDial by rememberUpdatedState(onOpenDial)
    val latestOnDragZoomChange by rememberUpdatedState(onDragZoomChange)
    val latestZoomRatio by rememberUpdatedState(zoomRatio)
    val dragOpenThresholdPx = with(density) { 12.dp.toPx() }
    val pixelsPerDoubling = with(density) { 180.dp.toPx() }

    data class ZoomBarItem(
        val zoomValue: Float,
        val idleLabel: String,
        val lensIndex: Int?, // non-null switches actual Camera2 lens/physical ID
        val isUltraWide: Boolean
    )

    val ultraWideOpt = rearLensOptions.firstOrNull { it.isUltraWide }
    val wideMainOpt = rearLensOptions.firstOrNull { !it.isUltraWide && !it.isTelephoto }
    val teleOpt = rearLensOptions.firstOrNull { it.isTelephoto }

    val items = remember(ultraWideOpt, wideMainOpt, teleOpt, maxZoom) {
        buildList {
            // ONLY show 0.6 ultra-wide option when a genuinely discovered ultra-wide lens exists!
            if (ultraWideOpt != null) {
                val uwZoom = ultraWideOpt.zoomEquivalent.coerceIn(0.5f, 0.8f)
                add(ZoomBarItem(uwZoom, ultraWideOpt.label, ultraWideOpt.index, isUltraWide = true))
            }
            add(ZoomBarItem(1.0f, "1", wideMainOpt?.index, isUltraWide = false))
            if (teleOpt != null) {
                val tZoom = teleOpt.zoomEquivalent.coerceAtLeast(2.0f)
                add(ZoomBarItem(tZoom, teleOpt.label, teleOpt.index, isUltraWide = false))
            } else if (maxZoom >= 1.9f) {
                add(ZoomBarItem(2.0f, "2", null, isUltraWide = false))
            }
        }
    }

    val selectedOpt = rearLensOptions.getOrNull(selectedRearLensIndex)
    // zoomRatio is the system-equivalent magnification. Select the pill by that value,
    // not only by the physical camera index, so 1x cannot be relabelled as 2x.
    val activeItem = when {
        zoomRatio < 0.85f && items.any { it.isUltraWide } -> items.firstOrNull { it.isUltraWide }
        selectedOpt?.isTelephoto == true && teleOpt != null ->
            items.firstOrNull { it.lensIndex == teleOpt.index }
        zoomRatio >= 1.65f -> items.lastOrNull()
        else -> items.firstOrNull { abs(it.zoomValue - 1.0f) < 0.05f }
    } ?: items.first()

    Row(
        modifier = modifier
            .onGloballyPositioned { coords ->
                onBoundsChanged(
                    Rect(
                        offset = coords.positionInRoot(),
                        size = Size(coords.size.width.toFloat(), coords.size.height.toFloat())
                    )
                )
            }
            // One horizontal swipe both scrubs zoom and opens the dial. Keep this Row
            // composed until pointer-up so the opening animation cannot cancel the gesture.
            .pointerInput(dragOpenThresholdPx, pixelsPerDoubling, minZoom, maxZoom) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    val startPos = down.position
                    val startZoom = latestZoomRatio.coerceIn(minZoom.coerceAtLeast(0.4f), maxZoom.coerceAtLeast(minZoom))
                    var horizontalDrag = false
                    var verticalOpen = false
                    var shouldOpenDial = false

                    while (true) {
                        val event = awaitPointerEvent(pass = PointerEventPass.Initial)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        val totalDx = change.position.x - startPos.x
                        val totalDy = change.position.y - startPos.y

                        if (!horizontalDrag && !verticalOpen) {
                            if (abs(totalDx) > dragOpenThresholdPx && abs(totalDx) > abs(totalDy) * 1.15f) {
                                horizontalDrag = true
                                shouldOpenDial = true
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            } else if (totalDy < -dragOpenThresholdPx && abs(totalDy) > abs(totalDx)) {
                                verticalOpen = true
                                shouldOpenDial = true
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                        }

                        if (horizontalDrag) {
                            change.consume()
                            val targetZoom = zoomAfterHorizontalSwipe(
                                startZoom = startZoom,
                                dragDeltaPx = totalDx,
                                pixelsPerDoubling = pixelsPerDoubling,
                                minZoom = minZoom.coerceAtLeast(0.4f),
                                maxZoom = maxZoom.coerceAtLeast(minZoom.coerceAtLeast(0.4f))
                            )
                            latestOnDragZoomChange(targetZoom)
                        } else if (verticalOpen) {
                            change.consume()
                        }

                        if (!change.pressed) break
                    }

                    if (shouldOpenDial) latestOnOpenDial()
                }
            }
            .testTag("zoom_selector_row"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy((-12).dp)
    ) {
        items.forEach { item ->
            val isSelected = item == activeItem
            // zoomRatio is the system-equivalent magnification supplied by CameraScreen.
            // Keep inactive preset labels stable; never relabel 1x as 2x.
            val label = if (isSelected) formatZoomPill(zoomRatio) else item.idleLabel

            val sizeDp by animateDpAsState(
                targetValue = if (isSelected) 33.dp else 28.dp,
                animationSpec = spring(stiffness = Spring.StiffnessMedium),
                label = "zoom_pill_size"
            )

            val pillBg by animateColorAsState(
                targetValue = if (isSelected) Color(0xB8565A62) else Color.Transparent,
                animationSpec = CameraMotion.enterTween(150),
                label = "zoom_pill_bg"
            )
            val pillBorder by animateColorAsState(
                targetValue = if (isSelected) Color(0x28FFFFFF) else Color.Transparent,
                animationSpec = CameraMotion.enterTween(150),
                label = "zoom_pill_border"
            )
            val pillTextColor by animateColorAsState(
                targetValue = if (isSelected) AccentOrange else PrimaryWhite,
                animationSpec = CameraMotion.enterTween(150),
                label = "zoom_pill_text"
            )
            val pillInteraction = remember { MutableInteractionSource() }

            Box(
                modifier = Modifier
                    .size(48.dp)
                    .pressScale(pillInteraction, pressedScale = 0.88f)
                    .clickable(
                        interactionSource = pillInteraction,
                        indication = null
                    ) {
                        if (isSelected) {
                            onOpenDial()
                        } else if (item.lensIndex != null) {
                            onSelectRearLens(item.lensIndex, item.zoomValue)
                        } else {
                            onSelectZoom(item.zoomValue)
                        }
                    }
                    .testTag("zoom_preset_${item.idleLabel}"),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .padding(top = if (bottomAligned) 9.dp else 0.dp)
                        .size(sizeDp)
                        .clip(CircleShape)
                        .background(pillBg)
                        .border(
                            width = if (isSelected) 0.5.dp else 0.dp,
                            color = pillBorder,
                            shape = CircleShape
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = label,
                        fontFamily = InterFontFamily,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                        fontSize = 11.5.sp,
                        maxLines = 1,
                        softWrap = false,
                        color = pillTextColor,
                        style = androidx.compose.ui.text.TextStyle(
                            shadow = if (!isSelected) {
                                androidx.compose.ui.graphics.Shadow(
                                    color = Color(0x99000000),
                                    offset = Offset(0f, 1f),
                                    blurRadius = 3f
                                )
                            } else null
                        )
                    )
                }
            }
        }
    }
}

/**
 * Main shutter deck matching Screenshots 2 (PRO, no right camera switch),
 * 3/10 (VIDEO red shutter + switch), 4/5/7/9 (PHOTO orange shutter + switch).
 */
@Composable
fun ShutterDeck(
    state: CameraUiState,
    onGalleryClick: () -> Unit,
    onShutterClick: () -> Unit,
    onSwitchCamera: () -> Unit,
    modifier: Modifier = Modifier
) {
    val galleryCd = stringResource(R.string.cd_gallery)
    val shutterCd = stringResource(if (state.isVideoActive) R.string.cd_shutter_video else R.string.cd_shutter_photo)
    val switchCd = stringResource(R.string.cd_switch_camera)
    val nightCaptureActive = state.activeMoreSubMode == MoreSubMode.NIGHT && state.isProcessingCapture

    val shutterInteraction = remember { MutableInteractionSource() }
    val isPressed by shutterInteraction.collectIsPressedAsState()
    val shutterScale by animateFloatAsState(
        targetValue = if (isPressed) 0.90f else 1.0f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessHigh),
        label = "shutter_scale"
    )

    val innerCorner by animateDpAsState(
        targetValue = if (state.isRecording) 7.dp else 28.dp,
        animationSpec = spring(stiffness = Spring.StiffnessMedium),
        label = "shutter_inner_corner"
    )
    val innerSize by animateDpAsState(
        targetValue = if (state.isRecording) 25.dp else 55.dp,
        animationSpec = spring(stiffness = Spring.StiffnessMedium),
        label = "shutter_inner_size"
    )

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(68.dp)
            .padding(horizontal = 37.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        // Left: Gallery rounded-square thumbnail (exact Original 41dp visual inside 48dp touch box)
        val galleryInteraction = remember { MutableInteractionSource() }
        val thumbPopScale = remember { Animatable(1f) }
        LaunchedEffect(state.lastCapturedUri) {
            if (state.lastCapturedUri != null) {
                thumbPopScale.snapTo(0.80f)
                thumbPopScale.animateTo(
                    targetValue = 1f,
                    animationSpec = CameraMotion.subtleBounceSpring()
                )
            }
        }
        Box(
            modifier = Modifier
                .size(48.dp)
                .pressScale(galleryInteraction, pressedScale = 0.88f)
                .graphicsLayer {
                    scaleX = thumbPopScale.value
                    scaleY = thumbPopScale.value
                }
                .clickable(
                    interactionSource = galleryInteraction,
                    indication = null,
                    onClick = onGalleryClick
                )
                .semantics { contentDescription = galleryCd }
                .testTag("gallery_thumbnail_button"),
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .size(41.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(if (state.isVideoActive && state.lastCapturedUri == null) Color(0xCC0A0A0C) else PureBlack)
                    .border(
                        width = 0.85.dp,
                        color = if (state.lastCapturedUri != null) Color(0x44FFFFFF) else Color(0xFF3A3B3E),
                        shape = RoundedCornerShape(9.dp)
                    ),
                contentAlignment = Alignment.Center
            ) {
                AnimatedContent(
                    targetState = state.lastCapturedUri,
                    transitionSpec = {
                        (fadeIn(CameraMotion.enterTween(170)) + scaleIn(initialScale = 1.12f, animationSpec = CameraMotion.snappySpring()))
                            .togetherWith(fadeOut(CameraMotion.exitTween(120)))
                    },
                    label = "gallery_thumb_swap"
                ) { uri ->
                    if (uri != null) {
                        AsyncImage(
                            model = uri,
                            contentDescription = galleryCd,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        Spacer(modifier = Modifier.fillMaxSize())
                    }
                }
            }
        }

        // Center: Iconic Orange Photo Shutter or Red Video Shutter (exact Original 68dp ring / 55dp core)
        Box(
            modifier = Modifier
                .size(68.dp)
                .scale(shutterScale)
                .clip(CircleShape)
                .clickable(
                    interactionSource = shutterInteraction,
                    indication = null,
                    onClick = onShutterClick
                )
                .semantics { contentDescription = shutterCd }
                .testTag("shutter_button"),
            contentAlignment = Alignment.Center
        ) {
            // Subtle warm halo + outer crisp ring matching Original screenshot
            Canvas(modifier = Modifier.fillMaxSize()) {
                val r = size.minDimension / 2f
                if (!state.isVideoActive) {
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(Color(0x55FF7E15), Color(0x18FF7E15), Color.Transparent),
                            radius = r * 1.18f
                        ),
                        radius = r
                    )
                }
                drawCircle(
                    color = if (state.isVideoActive) Color(0x66404246) else Color(0xFF313134),
                    radius = r
                )
                drawCircle(
                    color = Color(0x3DFFFFFF),
                    radius = r - 0.8.dp.toPx(),
                    style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.0.dp.toPx())
                )
            }
            if (nightCaptureActive) {
                NightCaptureRingOverlay()
            }

            // Inner radiant shutter core
            val coreBrush = if (state.isVideoActive) {
                Brush.verticalGradient(listOf(RecordRed, RecordRedDeep))
            } else {
                Brush.verticalGradient(listOf(AccentOrangeBright, AccentOrange, AccentOrangeDeep))
            }

            Box(
                modifier = Modifier
                    .size(innerSize)
                    .clip(RoundedCornerShape(innerCorner))
                    .background(coreBrush)
            )
        }

        // Right: Camera switch button (exact Original 41dp visual inside 48dp touch box)
        if (state.primaryMode == PrimaryMode.PRO && state.activeMoreSubMode == null) {
            Spacer(modifier = Modifier.size(48.dp))
        } else {
            val switchInteraction = remember { MutableInteractionSource() }
            var switchTurns by remember { mutableIntStateOf(0) }
            val switchRotation by animateFloatAsState(
                targetValue = switchTurns * 180f,
                animationSpec = spring(dampingRatio = 0.72f, stiffness = 460f),
                label = "switch_camera_rotation"
            )
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .pressScale(switchInteraction, pressedScale = 0.88f)
                    .clickable(
                        interactionSource = switchInteraction,
                        indication = null,
                        onClick = {
                            switchTurns++
                            onSwitchCamera()
                        }
                    )
                    .semantics { contentDescription = switchCd }
                    .testTag("switch_camera_button"),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(41.dp)
                        .clip(CircleShape)
                        .background(if (state.isVideoActive) VideoGlassButtonBg else DarkButtonBg)
                        .border(0.55.dp, Color(0x20FFFFFF), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Box(modifier = Modifier.graphicsLayer { rotationZ = switchRotation }) {
                        CameraSwitchIcon(color = PrimaryWhite, size = 20.dp)
                    }
                }
            }
        }
    }
}

/**
 * Horizontal bottom mode selector matching Screenshots 2, 3, 4, 5, 6, 7, 9, 10:
 * Centered pill on active mode (#1E1E20 with orange text), subtle edge fades,
 * and right-aligned edit pencil icon when on MORE (Screenshot 6).
 */
@Composable
fun ModeSelectorRow(
    modes: List<PrimaryMode>,
    selectedMode: PrimaryMode,
    activeMoreSubMode: com.example.data.MoreSubMode?,
    onSelectMode: (PrimaryMode) -> Unit,
    onEditModesClick: () -> Unit,
    modifier: Modifier = Modifier,
    onExitSubMode: (() -> Unit)? = null,
    onSwipeUpOpenMenu: () -> Unit = {},
    onSwipeDownCloseMenu: () -> Unit = {},
    onActiveModePillBounds: (Rect) -> Unit = {}
) {
    val editCd = stringResource(R.string.cd_edit_modes)
    val exitSubModeCd = stringResource(R.string.cd_exit_submode)
    val haptics = LocalHapticFeedback.current
    val density = LocalDensity.current
    val swipeUpThresholdPx = with(density) { 24.dp.toPx() }
    val swipeDownThresholdPx = with(density) { 28.dp.toPx() }
    val latestOnSwipeUp by rememberUpdatedState(onSwipeUpOpenMenu)
    val latestOnSwipeDown by rememberUpdatedState(onSwipeDownCloseMenu)
    val latestOnPillBounds by rememberUpdatedState(onActiveModePillBounds)

    val itemBounds = remember { mutableStateMapOf<Int, Pair<Float, Float>>() }
    var rowContainerWidthPx by remember { mutableFloatStateOf(0f) }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(42.dp)
            .background(PureBlack)
            .pointerInput(swipeUpThresholdPx, swipeDownThresholdPx) {
                var accumY = 0f
                var triggered = false
                detectVerticalDragGestures(
                    onDragStart = {
                        accumY = 0f
                        triggered = false
                    },
                    onVerticalDrag = { _, dragAmount ->
                        if (triggered) return@detectVerticalDragGestures
                        accumY += dragAmount
                        if (accumY < -swipeUpThresholdPx) {
                            triggered = true
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            latestOnSwipeUp()
                        } else if (accumY > swipeDownThresholdPx) {
                            triggered = true
                            latestOnSwipeDown()
                        }
                    }
                )
            }
            .testTag("mode_selector_row"),
        contentAlignment = Alignment.Center
    ) {
        if (selectedMode == PrimaryMode.MORE && activeMoreSubMode != null && onExitSubMode != null) {
            val subLabel = stringResource(activeMoreSubMode.labelRes)
            Box(
                modifier = Modifier
                    .height(48.dp)
                    .onGloballyPositioned { coords ->
                        val rootPos = coords.positionInRoot()
                        val pillH = with(density) { 36.dp.toPx() }
                        val topOffset = (coords.size.height - pillH) / 2f
                        latestOnPillBounds(
                            Rect(
                                offset = Offset(rootPos.x, rootPos.y + topOffset),
                                size = Size(coords.size.width.toFloat(), pillH)
                            )
                        )
                    }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onExitSubMode
                    )
                    .semantics { contentDescription = exitSubModeCd }
                    .testTag("exit_submode_button"),
                contentAlignment = Alignment.Center
            ) {
                Row(
                    modifier = Modifier
                        .height(36.dp)
                        .clip(CircleShape)
                        .background(ModePillActiveBg)
                        .padding(start = 18.dp, end = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = subLabel,
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp,
                        letterSpacing = 0.6.sp,
                        color = AccentOrange,
                        maxLines = 1,
                        softWrap = false
                    )
                    Canvas(modifier = Modifier.size(11.dp)) {
                        val stroke = 1.8.dp.toPx()
                        drawLine(
                            color = AccentOrange,
                            start = Offset(0f, 0f),
                            end = Offset(size.width, size.height),
                            strokeWidth = stroke,
                            cap = androidx.compose.ui.graphics.StrokeCap.Round
                        )
                        drawLine(
                            color = AccentOrange,
                            start = Offset(size.width, 0f),
                            end = Offset(0f, size.height),
                            strokeWidth = stroke,
                            cap = androidx.compose.ui.graphics.StrokeCap.Round
                        )
                    }
                }
            }
            return@Box
        }

        val selectedIndex = modes.indexOf(selectedMode).coerceAtLeast(0)
        val targetMetrics = itemBounds[selectedIndex]
        val hasValidTarget = rowContainerWidthPx > 1f && targetMetrics != null
        val targetTranslationX = if (hasValidTarget) {
            val itemCenter = targetMetrics!!.first + targetMetrics.second / 2f
            (rowContainerWidthPx / 2f) - itemCenter
        } else {
            0f
        }

        // Snap directly on the very first valid layout so the carousel never sweeps in from x=0 on launch.
        var hasSnappedInitial by remember { mutableStateOf(false) }
        val carouselTranslation = remember { Animatable(0f) }
        LaunchedEffect(targetTranslationX, hasValidTarget) {
            if (!hasValidTarget) return@LaunchedEffect
            if (!hasSnappedInitial) {
                hasSnappedInitial = true
                carouselTranslation.snapTo(targetTranslationX)
            } else {
                carouselTranslation.animateTo(
                    targetValue = targetTranslationX,
                    animationSpec = spring(
                        dampingRatio = 0.88f,
                        stiffness = Spring.StiffnessMedium
                    )
                )
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .onGloballyPositioned { coords ->
                    rowContainerWidthPx = coords.size.width.toFloat()
                },
            contentAlignment = Alignment.CenterStart
        ) {
            Row(
                modifier = Modifier
                    .wrapContentWidth(unbounded = true, align = Alignment.Start)
                    .graphicsLayer {
                        translationX = if (hasSnappedInitial) carouselTranslation.value else targetTranslationX
                        alpha = if (hasValidTarget) 1f else 0f
                    },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                modes.forEachIndexed { index, mode ->
                    val isSelected = mode == selectedMode
                    val distance = abs(index - selectedIndex)
                    val label = if (mode == PrimaryMode.MORE && activeMoreSubMode != null) {
                        stringResource(activeMoreSubMode.labelRes)
                    } else {
                        stringResource(mode.labelRes)
                    }

                    val textColor by animateColorAsState(
                        targetValue = when {
                            isSelected -> AccentOrange
                            distance == 1 -> PrimaryWhite
                            else -> Color(0x78FFFFFF)
                        },
                        label = "mode_label_color"
                    )

                    val cleanBg = selectedMode == PrimaryMode.PRO || selectedMode == PrimaryMode.PORTRAIT
                    val bgColor by animateColorAsState(
                        targetValue = if (isSelected && !cleanBg) ModePillActiveBg else Color.Transparent,
                        label = "mode_pill_bg"
                    )

                    Box(
                        modifier = Modifier
                            .height(42.dp)
                            .onGloballyPositioned { coords ->
                                itemBounds[index] = coords.positionInParent().x to coords.size.width.toFloat()
                                if (isSelected) {
                                    // Report the pill's approximate root bounds (centered height 32.dp)
                                    val rootPos = coords.positionInRoot()
                                    val pillH = with(density) { 32.dp.toPx() }
                                    val topOffset = (coords.size.height - pillH) / 2f
                                    latestOnPillBounds(
                                        Rect(
                                            offset = Offset(rootPos.x, rootPos.y + topOffset),
                                            size = Size(coords.size.width.toFloat(), pillH)
                                        )
                                    )
                                }
                            }
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = { onSelectMode(mode) }
                            )
                            .testTag("mode_tab_${mode.name.lowercase(Locale.US)}"),
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .height(32.dp)
                                .clip(CircleShape)
                                .background(bgColor)
                                .padding(horizontal = if (isSelected) 14.dp else 11.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = label,
                                fontFamily = InterFontFamily,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                fontSize = 12.sp,
                                letterSpacing = 0.5.sp,
                                color = textColor,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Visible
                            )
                        }
                    }
                }
            }
        }

        // Slim subtle edge fades that never clip or hide visible mode labels like MORE
        Box(
            modifier = Modifier
                .align(Alignment.CenterStart)
                .width(24.dp)
                .height(42.dp)
                .background(Brush.horizontalGradient(listOf(PureBlack, Color.Transparent)))
        )
        Box(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .width(32.dp)
                .height(42.dp)
                .background(Brush.horizontalGradient(listOf(Color.Transparent, PureBlack)))
        )

        // Screenshot 6: Edit pencil icon appears cleanly at bottom-right when MORE is active
        AnimatedVisibility(
            visible = selectedMode == PrimaryMode.MORE && activeMoreSubMode == null,
            enter = fadeIn(tween(180)) + scaleIn(initialScale = 0.85f),
            exit = fadeOut(tween(120)) + scaleOut(targetScale = 0.85f),
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .padding(end = 10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onEditModesClick
                    )
                    .semantics { contentDescription = editCd }
                    .testTag("edit_modes_button"),
                contentAlignment = Alignment.Center
            ) {
                EditPencilIcon(color = PrimaryWhite, size = 21.dp)
            }
        }
    }
}

fun formatEv(ev: Float): String {
    val rounded = kotlin.math.round(ev * 10f) / 10f
    return when {
        abs(rounded) < 0.05f -> "0.0"
        rounded > 0f -> String.format(Locale.US, "+%.1f", rounded)
        else -> String.format(Locale.US, "%.1f", rounded)
    }
}

fun formatZoomPill(zoom: Float): String {
    return when {
        abs(zoom - 0.6f) < 0.05f -> "0.6×"
        abs(zoom - kotlin.math.round(zoom)) < 0.06f -> "${kotlin.math.round(zoom).toInt()}×"
        else -> String.format(Locale.US, "%.1f×", zoom)
    }
}

fun formatDuration(seconds: Long): String {
    val mins = seconds / 60
    val secs = seconds % 60
    return String.format(Locale.US, "%02d:%02d", mins, secs)
}
