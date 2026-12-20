package com.example.ui.components

import android.net.Uri
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.example.R
import com.example.data.ActivePanel
import com.example.data.CameraUiState
import com.example.data.FlashMode
import com.example.data.PrimaryMode
import com.example.ui.theme.AccentOrange
import com.example.ui.theme.AccentOrangeBright
import com.example.ui.theme.AccentOrangeDeep
import com.example.ui.theme.DarkButtonBg
import com.example.ui.theme.DarkPillBg
import com.example.ui.theme.GalleryBorderColor
import com.example.ui.theme.InterFontFamily
import com.example.ui.theme.ModePillActiveBg
import com.example.ui.theme.PrimaryWhite
import com.example.ui.theme.PureBlack
import com.example.ui.theme.RecordRed
import com.example.ui.theme.RecordRedDeep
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
    modifier: Modifier = Modifier
) {
    val flashCd = stringResource(R.string.cd_flash)
    val quickCd = stringResource(R.string.cd_quick_settings)
    val scanCd = stringResource(R.string.cd_lens_scan)

    // Hide top controls when on the MORE sheet (Screenshot 6)
    if (state.primaryMode == PrimaryMode.MORE && state.activeMoreSubMode == null) {
        Spacer(modifier = modifier.fillMaxWidth().height(54.dp))
        return
    }

    val isVideo = state.isVideoActive
    val isPro = state.isProActive
    val isQuickOpen = state.activePanel == ActivePanel.QUICK_SETTINGS
    val isFlashExpanded = state.activePanel == ActivePanel.FLASH

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(54.dp)
            .padding(horizontal = 16.dp),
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
                    if (isPro || isVideo) {
                        // Circular Flash Button (Screenshots 2 & 10)
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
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
                                    color = if (state.flashMode != FlashMode.OFF) AccentOrange else PrimaryWhite,
                                    size = 21.dp
                                )
                            }
                        }
                    } else {
                        // PHOTO / PORTRAIT combined pill: [Flash icon | EV 0.0] (Screenshots 4, 5, 7, 8)
                        Row(
                            modifier = Modifier
                                .height(39.dp)
                                .clip(CircleShape)
                                .background(DarkPillBg)
                                .border(0.6.dp, Color(0x20FFFFFF), CircleShape)
                                .padding(start = 6.dp, end = 14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .clip(CircleShape)
                                    .clickable(onClick = onFlashTogglePanel)
                                    .semantics { contentDescription = flashCd }
                                    .testTag("flash_button"),
                                contentAlignment = Alignment.Center
                            ) {
                                FlashBurstIcon(
                                    mode = state.flashMode,
                                    color = if (state.flashMode != FlashMode.OFF) AccentOrange else PrimaryWhite,
                                    size = 21.dp
                                )
                            }
                            Spacer(modifier = Modifier.width(6.dp))
                            Row(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .clickable(onClick = onEvTogglePanel)
                                    .padding(horizontal = 4.dp, vertical = 4.dp)
                                    .testTag("ev_indicator_button"),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = stringResource(R.string.ev_label),
                                    fontFamily = InterFontFamily,
                                    fontWeight = FontWeight.Medium,
                                    fontSize = 11.sp,
                                    color = if (state.activePanel == ActivePanel.EV || abs(state.evValue) > 0.05f) AccentOrange else SubtleWhite,
                                    modifier = Modifier.padding(end = 4.dp, bottom = 3.dp)
                                )
                                Text(
                                    text = formatEv(state.evValue),
                                    fontFamily = InterFontFamily,
                                    fontWeight = FontWeight.Medium,
                                    fontSize = 14.sp,
                                    color = if (state.activePanel == ActivePanel.EV || abs(state.evValue) > 0.05f) AccentOrange else PrimaryWhite
                                )
                            }
                        }
                    }

                    // Center recording indicator when actively recording video
                    if (state.isRecording) {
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
                                    .clip(CircleShape)
                                    .background(RecordRed)
                            )
                            Text(
                                text = formatDuration(state.recordingDurationSec),
                                fontFamily = InterFontFamily,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 13.sp,
                                color = PrimaryWhite
                            )
                        }
                    }

                    // Right controls
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        if (isVideo) {
                            // Video resolution·FPS pill (Screenshot 10: "1080·30")
                            Box(
                                modifier = Modifier
                                    .height(39.dp)
                                    .clip(CircleShape)
                                    .background(
                                        if (state.activePanel == ActivePanel.VIDEO_QUALITY) PrimaryWhite
                                        else VideoGlassButtonBg
                                    )
                                    .border(0.6.dp, Color(0x28FFFFFF), CircleShape)
                                    .clickable(onClick = onVideoQualityToggle)
                                    .padding(horizontal = 14.dp)
                                    .testTag("video_quality_pill"),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "${state.videoResolution.shortLabel}·${state.videoFrameRate.value}",
                                    fontFamily = InterFontFamily,
                                    fontWeight = FontWeight.Medium,
                                    fontSize = 14.sp,
                                    letterSpacing = 0.2.sp,
                                    color = if (state.activePanel == ActivePanel.VIDEO_QUALITY) PureBlack else PrimaryWhite
                                )
                            }
                        } else if (!isPro) {
                            // Smart Scan / Lens button (Screenshots 4, 5, 7, 8)
                            Box(
                                modifier = Modifier
                                    .size(39.dp)
                                    .clip(CircleShape)
                                    .background(DarkButtonBg)
                                    .border(0.6.dp, Color(0x20FFFFFF), CircleShape)
                                    .clickable(onClick = onLensScanClick)
                                    .semantics { contentDescription = scanCd }
                                    .testTag("lens_scan_button"),
                                contentAlignment = Alignment.Center
                            ) {
                                LensScanIcon(color = PrimaryWhite, size = 20.dp)
                            }
                        }

                        // Six-dot Quick Settings button (turns solid white with black dots when open — Screenshot 8!)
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
                        Box(
                            modifier = Modifier
                                .size(39.dp)
                                .clip(CircleShape)
                                .background(dotsBg)
                                .border(0.6.dp, Color(0x26FFFFFF), CircleShape)
                                .clickable(onClick = onQuickSettingsToggle)
                                .semantics { contentDescription = quickCd }
                                .testTag("quick_settings_button"),
                            contentAlignment = Alignment.Center
                        ) {
                            SixDotMenuIcon(color = dotsColor, size = 19.dp)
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
    Text(
        text = label,
        fontFamily = InterFontFamily,
        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
        fontSize = 14.sp,
        color = if (selected) AccentOrange else PrimaryWhite,
        modifier = Modifier
            .clip(CircleShape)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 8.dp)
            .testTag(testTag)
    )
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
    modifier: Modifier = Modifier
) {
    val presets = remember(minZoom, maxZoom) {
        buildList {
            if (minZoom <= 0.72f) add(0.6f)
            add(1.0f)
            if (maxZoom >= 1.9f) add(2.0f)
        }
    }

    val activePreset = when {
        zoomRatio < 0.85f -> 0.6f
        zoomRatio < 1.65f -> 1.0f
        else -> 2.0f
    }

    Row(
        modifier = modifier
            .pointerInput(Unit) {
                var accum = 0f
                detectHorizontalDragGestures(
                    onDragStart = { accum = 0f },
                    onHorizontalDrag = { _, dragAmount ->
                        accum += abs(dragAmount)
                        if (accum > 24f) {
                            onOpenDial()
                        }
                    }
                )
            }
            .testTag("zoom_selector_row"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        presets.forEach { preset ->
            val isSelected = abs(preset - activePreset) < 0.05f
            val label = when {
                isSelected -> formatZoomPill(zoomRatio)
                preset == 0.6f -> "0.6"
                preset == 1.0f -> "1"
                else -> "2"
            }

            val sizeDp by animateDpAsState(
                targetValue = if (isSelected) 36.dp else 32.dp,
                animationSpec = spring(stiffness = Spring.StiffnessMedium),
                label = "zoom_pill_size"
            )

            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        if (isSelected) onOpenDial() else onSelectZoom(preset)
                    }
                    .testTag("zoom_preset_$preset"),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(sizeDp)
                        .clip(CircleShape)
                        .background(if (isSelected) ZoomSelectedBg else Color.Transparent),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = label,
                        fontFamily = InterFontFamily,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                        fontSize = if (isSelected) 13.sp else 13.sp,
                        color = if (isSelected) AccentOrange else PrimaryWhite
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

    val shutterInteraction = remember { MutableInteractionSource() }
    val isPressed by shutterInteraction.collectIsPressedAsState()
    val shutterScale by animateFloatAsState(
        targetValue = if (isPressed) 0.90f else 1.0f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessHigh),
        label = "shutter_scale"
    )

    val innerCorner by animateDpAsState(
        targetValue = if (state.isRecording) 8.dp else 32.dp,
        animationSpec = spring(stiffness = Spring.StiffnessMedium),
        label = "shutter_inner_corner"
    )
    val innerSize by animateDpAsState(
        targetValue = if (state.isRecording) 29.dp else 62.dp,
        animationSpec = spring(stiffness = Spring.StiffnessMedium),
        label = "shutter_inner_size"
    )

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 36.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        // Left: Gallery rounded-square thumbnail (Screenshot 3 shows photo, others show empty dark framed square)
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(if (state.isVideoActive && state.lastCapturedUri == null) Color(0xCC0A0A0C) else PureBlack)
                .border(
                    width = 1.dp,
                    color = if (state.lastCapturedUri != null) Color(0x44FFFFFF) else GalleryBorderColor,
                    shape = RoundedCornerShape(10.dp)
                )
                .clickable(onClick = onGalleryClick)
                .semantics { contentDescription = galleryCd }
                .testTag("gallery_thumbnail_button"),
            contentAlignment = Alignment.Center
        ) {
            if (state.lastCapturedUri != null) {
                AsyncImage(
                    model = state.lastCapturedUri,
                    contentDescription = galleryCd,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }

        // Center: Iconic Orange Photo Shutter or Red Video Shutter
        Box(
            modifier = Modifier
                .size(80.dp)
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
            // Outer halo ring
            Canvas(modifier = Modifier.fillMaxSize()) {
                val r = size.minDimension / 2f
                drawCircle(
                    color = if (state.isVideoActive) Color(0x66404246) else ShutterOuterRing,
                    radius = r
                )
                drawCircle(
                    color = ShutterOuterStroke,
                    radius = r - 1.dp.toPx(),
                    style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.3.dp.toPx())
                )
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

        // Right: Camera switch button (hidden in PRO mode per Screenshot 2!)
        if (state.primaryMode == PrimaryMode.PRO && state.activeMoreSubMode == null) {
            Spacer(modifier = Modifier.size(48.dp))
        } else {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(if (state.isVideoActive) VideoGlassButtonBg else DarkButtonBg)
                    .border(0.6.dp, Color(0x22FFFFFF), CircleShape)
                    .clickable(onClick = onSwitchCamera)
                    .semantics { contentDescription = switchCd }
                    .testTag("switch_camera_button"),
                contentAlignment = Alignment.Center
            ) {
                CameraSwitchIcon(color = PrimaryWhite, size = 24.dp)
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
    onSwipeUpOpenMenu: () -> Unit = {},
    onSwipeDownCloseMenu: () -> Unit = {}
) {
    val editCd = stringResource(R.string.cd_edit_modes)
    val haptics = LocalHapticFeedback.current

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(54.dp)
            .background(PureBlack)
            .pointerInput(Unit) {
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
                        if (accumY < -34f) {
                            triggered = true
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onSwipeUpOpenMenu()
                        } else if (accumY > 38f) {
                            triggered = true
                            onSwipeDownCloseMenu()
                        }
                    }
                )
            }
            .testTag("mode_selector_row"),
        contentAlignment = Alignment.Center
    ) {
        val selectedIndex = modes.indexOf(selectedMode).coerceAtLeast(0)
        // Fixed item slot width guarantees the active mode pill ALWAYS sits dead-center directly beneath the shutter!
        val slotWidth = 90.dp
        val offsetIndex by animateFloatAsState(
            targetValue = selectedIndex.toFloat(),
            animationSpec = spring(
                dampingRatio = Spring.DampingRatioLowBouncy,
                stiffness = Spring.StiffnessMediumLow
            ),
            label = "mode_carousel_center_offset"
        )

        BoxWithConstraints(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.CenterStart
        ) {
            val centerX = maxWidth / 2f
            val rowStartOffset = centerX - (slotWidth / 2f) - (slotWidth * offsetIndex)

            Row(
                modifier = Modifier.offset(x = rowStartOffset),
                verticalAlignment = Alignment.CenterVertically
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
                            else -> Color(0x6BFFFFFF)
                        },
                        label = "mode_label_color"
                    )

                    val bgColor by animateColorAsState(
                        targetValue = if (isSelected) ModePillActiveBg else Color.Transparent,
                        label = "mode_pill_bg"
                    )

                    Box(
                        modifier = Modifier
                            .width(slotWidth)
                            .height(54.dp)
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
                                .height(34.dp)
                                .clip(CircleShape)
                                .background(bgColor)
                                .padding(horizontal = if (isSelected) 16.dp else 8.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = label,
                                fontFamily = InterFontFamily,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                fontSize = 13.sp,
                                letterSpacing = 0.45.sp,
                                color = textColor,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
            }
        }

        // Edge subtle dark fade gradients to match the reference viewport carousel fade
        Box(
            modifier = Modifier
                .align(Alignment.CenterStart)
                .width(44.dp)
                .height(54.dp)
                .background(Brush.horizontalGradient(listOf(PureBlack, Color.Transparent)))
        )
        Box(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .width(56.dp)
                .height(54.dp)
                .background(Brush.horizontalGradient(listOf(Color.Transparent, PureBlack)))
        )

        // Screenshot 6: Edit pencil icon appears cleanly at bottom-right when MORE is active
        AnimatedVisibility(
            visible = selectedMode == PrimaryMode.MORE && activeMoreSubMode == null,
            enter = fadeIn(tween(180)) + scaleIn(initialScale = 0.85f),
            exit = fadeOut(tween(120)) + scaleOut(targetScale = 0.85f),
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .padding(end = 18.dp)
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
                EditPencilIcon(color = PrimaryWhite, size = 22.dp)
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
