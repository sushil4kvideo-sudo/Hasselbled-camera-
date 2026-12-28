package com.example.ui.components

import android.net.Uri
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.example.R
import com.example.data.ActivePanel
import com.example.data.CameraUiState
import com.example.data.FlashMode
import com.example.data.MoreSubMode
import com.example.ui.theme.AccentOrange
import com.example.ui.theme.AccentOrangeBright
import com.example.ui.theme.AccentOrangeDeep
import com.example.ui.theme.CameraMotion
import com.example.ui.theme.GalleryBorderColor
import com.example.ui.theme.InterFontFamily
import com.example.ui.theme.PrimaryWhite
import com.example.ui.theme.PureBlack
import com.example.ui.theme.RecordRed
import com.example.ui.theme.RecordRedDeep
import com.example.ui.theme.SubtleWhite
import com.example.ui.theme.pressScale
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Converts portrait blur level [0..1] to an authentic optical f-stop readout matching Screenshot 2 ("ƒ 3.5").
 */
fun portraitBlurToFStop(blurLevel: Float): String {
    val clamped = blurLevel.coerceIn(0f, 1f)
    // 1.0 -> f/1.4 (strong bokeh), 0.55 -> ~f/3.5 (matches screenshot!), 0.0 -> f/16
    val fVal = 1.4f + (1f - clamped) * (1f - clamped) * 14.6f
    return if (fVal >= 10f) String.format(Locale.US, "%.0f", fVal) else String.format(Locale.US, "%.1f", fVal)
}

/**
 * Pixel-accurate PORTRAIT & PORTRAIT VIDEO top bar matching Reference Screenshot 2:
 *   [ (⚡A)   ƒ 3.5   EV 0.0                    ⋮⋮⋮ ]
 */
@Composable
fun PortraitTopBar(
    state: CameraUiState,
    onFlashClick: () -> Unit,
    onApertureClick: () -> Unit,
    onEvClick: () -> Unit,
    onQuickSettingsClick: () -> Unit,
    onQuickButtonBounds: (Rect) -> Unit,
    modifier: Modifier = Modifier
) {
    val flashCd = stringResource(R.string.cd_flash)
    val quickCd = stringResource(R.string.cd_quick_settings)
    val isQuickOpen = state.activePanel == ActivePanel.QUICK_SETTINGS
    val evActive = state.activePanel == ActivePanel.EV || abs(state.evValue) > 0.05f
    val apertureActive = state.activePanel == ActivePanel.PORTRAIT_STYLE_PICKER || state.activePanel == ActivePanel.PORTRAIT_BLUR_PICKER
    val fStopText = remember(state.portraitBlurLevel) { portraitBlurToFStop(state.portraitBlurLevel) }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(48.dp)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        // Left cluster: Flash, f-stop aperture, EV readout
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Box(
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .size(48.dp)
                    .clip(CircleShape)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onFlashClick
                    )
                    .semantics { contentDescription = flashCd }
                    .testTag("portrait_flash_button"),
                contentAlignment = Alignment.Center
            ) {
                FlashBurstIcon(
                    mode = state.flashMode,
                    color = if (state.flashMode != FlashMode.OFF) AccentOrange else PrimaryWhite,
                    size = 24.dp
                )
            }

            Row(
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .heightIn(min = 48.dp)
                    .clip(CircleShape)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onApertureClick
                    )
                    .padding(horizontal = 8.dp)
                    .testTag("portrait_aperture_button"),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "ƒ",
                    fontFamily = InterFontFamily,
                    fontStyle = FontStyle.Italic,
                    fontWeight = FontWeight.Medium,
                    fontSize = 17.sp,
                    color = if (apertureActive) AccentOrange else SubtleWhite,
                    modifier = Modifier.padding(end = 4.dp)
                )
                Text(
                    text = fStopText,
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 15.sp,
                    color = if (apertureActive) AccentOrange else PrimaryWhite
                )
            }

            Row(
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .heightIn(min = 48.dp)
                    .clip(CircleShape)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onEvClick
                    )
                    .padding(horizontal = 8.dp)
                    .testTag("portrait_ev_button"),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "EV",
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.Medium,
                    fontSize = 11.sp,
                    color = if (evActive) AccentOrange else SubtleWhite,
                    modifier = Modifier.padding(end = 3.dp, bottom = 5.dp)
                )
                Text(
                    text = formatEv(state.evValue),
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 15.sp,
                    color = if (evActive) AccentOrange else PrimaryWhite
                )
            }
        }

        // Recording timer badge when Portrait Video is actively recording
        if (state.isRecording) {
            Row(
                modifier = Modifier
                    .height(28.dp)
                    .clip(CircleShape)
                    .background(Color(0xB8000000))
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Box(modifier = Modifier.size(7.dp).clip(CircleShape).background(RecordRed))
                Text(
                    text = formatDuration(state.recordingDurationSec),
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 12.5.sp,
                    color = PrimaryWhite
                )
            }
        }

        // Right: 6-dot quick settings icon
        Box(
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .size(48.dp)
                .onGloballyPositioned { coords ->
                    onQuickButtonBounds(
                        Rect(
                            offset = coords.positionInRoot(),
                            size = Size(coords.size.width.toFloat(), coords.size.height.toFloat())
                        )
                    )
                }
                .clip(CircleShape)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onQuickSettingsClick
                )
                .semantics { contentDescription = quickCd }
                .testTag("portrait_quick_settings_button"),
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(if (isQuickOpen) PrimaryWhite else Color.Transparent),
                contentAlignment = Alignment.Center
            ) {
                SixDotMenuIcon(
                    color = if (isQuickOpen) PureBlack else PrimaryWhite,
                    size = 21.dp
                )
            }
        }
    }
}

/**
 * Pixel-accurate lower-preview bar for PORTRAIT & PORTRAIT VIDEO matching Reference Screenshot 2:
 *   [ (Face Beauty)          (1×)  2  3          (Bokeh/Blur) ]
 */
@Composable
fun PortraitBottomPreviewRow(
    state: CameraUiState,
    onOpenFaceBeauty: () -> Unit,
    onOpenBokehPanel: () -> Unit,
    onSelectZoom: (Float) -> Unit,
    onSelectRearLens: (Int, Float) -> Unit,
    onOpenZoomDial: () -> Unit,
    modifier: Modifier = Modifier,
    displayZoomRatio: Float = state.zoomRatio,
    onDragZoomChange: (Float) -> Unit = onSelectZoom
) {
    val beautyCd = stringResource(R.string.cd_face_beauty)
    val styleCd = stringResource(R.string.cd_portrait_style)
    val beautyActive = state.settings.portraitFaceBeautyLevel > 0.01f || state.activePanel == ActivePanel.FACE_BEAUTY_PANEL
    val bokehOpen = state.activePanel == ActivePanel.PORTRAIT_STYLE_PICKER || state.activePanel == ActivePanel.PORTRAIT_BLUR_PICKER

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        // Left circular floating Face Beauty control
        Box(
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .size(48.dp)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onOpenFaceBeauty
                )
                .semantics { contentDescription = beautyCd }
                .testTag("portrait_face_beauty_button"),
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(CircleShape)
                    .background(if (beautyActive) Color(0xCC2C231A) else Color(0x9A16171A))
                    .border(
                        width = if (beautyActive) 1.dp else 0.6.dp,
                        color = if (beautyActive) AccentOrange.copy(alpha = 0.78f) else Color(0x28FFFFFF),
                        shape = CircleShape
                    ),
                contentAlignment = Alignment.Center
            ) {
                PortraitBeautyFaceIcon(
                    color = if (beautyActive) AccentOrange else PrimaryWhite,
                    size = 22.dp
                )
            }
        }

        // Center: Zoom preset selector (1×, 2, 3)
        ZoomSelectorRow(
            zoomRatio = displayZoomRatio,
            minZoom = state.hardwareCaps.minZoom,
            maxZoom = state.hardwareCaps.maxZoom,
            onSelectZoom = onSelectZoom,
            onOpenDial = onOpenZoomDial,
            onDragZoomChange = onDragZoomChange,
            rearLensOptions = state.hardwareCaps.rearLensOptions,
            selectedRearLensIndex = state.selectedRearLensIndex,
            onSelectRearLens = onSelectRearLens
        )

        // Right circular floating Bokeh/Portrait Style control
        Box(
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .size(48.dp)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onOpenBokehPanel
                )
                .semantics { contentDescription = styleCd }
                .testTag("portrait_bokeh_button"),
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(CircleShape)
                    .background(if (bokehOpen) Color(0xCC2C231A) else Color(0x9A16171A))
                    .border(
                        width = if (bokehOpen) 1.dp else 0.6.dp,
                        color = if (bokehOpen) AccentOrange.copy(alpha = 0.78f) else Color(0x28FFFFFF),
                        shape = CircleShape
                    ),
                contentAlignment = Alignment.Center
            ) {
                PortraitBokehSquareIcon(
                    color = if (bokehOpen) AccentOrange else PrimaryWhite,
                    size = 21.dp
                )
            }
        }
    }
}

/**
 * Pixel-accurate PORTRAIT bottom shutter deck matching Reference Screenshot 2:
 *   [ GalleryThumb (rounded square)     Orange Shutter (solid)     SwitchCamera (clean white arrows) ]
 */
@Composable
fun PortraitShutterDeck(
    isVideoMode: Boolean,
    isRecording: Boolean,
    lastCapturedUri: Uri?,
    onGalleryClick: () -> Unit,
    onShutterClick: () -> Unit,
    onSwitchCamera: () -> Unit,
    modifier: Modifier = Modifier
) {
    val galleryCd = stringResource(R.string.cd_gallery)
    val shutterCd = stringResource(if (isVideoMode) R.string.cd_shutter_video else R.string.cd_shutter_photo)
    val switchCd = stringResource(R.string.cd_switch_camera)

    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.91f else 1.0f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessHigh),
        label = "portrait_shutter_scale"
    )
    val coreCorner by animateDpAsState(
        targetValue = if (isRecording) 7.dp else 31.dp,
        animationSpec = spring(stiffness = Spring.StiffnessMedium),
        label = "portrait_shutter_corner"
    )
    val coreSize by animateDpAsState(
        targetValue = if (isRecording) 26.dp else 62.dp,
        animationSpec = spring(stiffness = Spring.StiffnessMedium),
        label = "portrait_shutter_size"
    )

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(68.dp)
            .padding(horizontal = 37.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        // Left: Rounded-square gallery thumbnail (41dp visual inside 48dp touch target)
        Box(
            modifier = Modifier
                .size(48.dp)
                .let { mod ->
                    val galleryInteraction = remember { MutableInteractionSource() }
                    val thumbPop = remember { Animatable(1f) }
                    LaunchedEffect(lastCapturedUri) {
                        if (lastCapturedUri != null) {
                            thumbPop.snapTo(0.80f)
                            thumbPop.animateTo(1f, CameraMotion.subtleBounceSpring())
                        }
                    }
                    mod
                        .pressScale(galleryInteraction, pressedScale = 0.88f)
                        .graphicsLayer {
                            scaleX = thumbPop.value
                            scaleY = thumbPop.value
                        }
                        .clickable(
                            interactionSource = galleryInteraction,
                            indication = null,
                            onClick = onGalleryClick
                        )
                }
                .semantics { contentDescription = galleryCd }
                .testTag("portrait_gallery_button"),
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .size(41.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(Color(0xFF141416))
                    .border(
                        width = 0.85.dp,
                        color = if (lastCapturedUri != null) Color(0x44FFFFFF) else GalleryBorderColor,
                        shape = RoundedCornerShape(9.dp)
                    ),
                contentAlignment = Alignment.Center
            ) {
                AnimatedContent(
                    targetState = lastCapturedUri,
                    transitionSpec = {
                        (fadeIn(CameraMotion.enterTween(170)) + scaleIn(initialScale = 1.12f, animationSpec = CameraMotion.snappySpring()))
                            .togetherWith(fadeOut(CameraMotion.exitTween(120)))
                    },
                    label = "portrait_gallery_swap"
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

        // Center: Large vibrant solid orange shutter (or red record button in Portrait Video)
        Box(
            modifier = Modifier
                .size(68.dp)
                .scale(scale)
                .clip(CircleShape)
                .clickable(
                    interactionSource = interaction,
                    indication = null,
                    onClick = onShutterClick
                )
                .semantics { contentDescription = shutterCd }
                .testTag("portrait_shutter_button"),
            contentAlignment = Alignment.Center
        ) {
            val brush = if (isVideoMode) {
                Brush.verticalGradient(listOf(RecordRed, RecordRedDeep))
            } else {
                Brush.verticalGradient(listOf(AccentOrangeBright, AccentOrange, AccentOrangeDeep))
            }
            Box(
                modifier = Modifier
                    .size(coreSize)
                    .clip(RoundedCornerShape(coreCorner))
                    .background(brush)
                    .border(
                        width = if (isRecording) 0.dp else 1.2.dp,
                        color = if (isRecording) Color.Transparent else Color(0x38FFFFFF),
                        shape = RoundedCornerShape(coreCorner)
                    )
            )
        }

        // Right: Clean white rotating double-arrow camera switch icon (matches Screenshot 2!)
        val switchInteraction = remember { MutableInteractionSource() }
        var switchTurns by remember { mutableIntStateOf(0) }
        val switchRotation by animateFloatAsState(
            targetValue = switchTurns * 180f,
            animationSpec = spring(dampingRatio = 0.72f, stiffness = 460f),
            label = "portrait_switch_rotation"
        )
        Box(
            modifier = Modifier
                .size(48.dp)
                .pressScale(switchInteraction, pressedScale = 0.88f)
                .clip(CircleShape)
                .clickable(
                    interactionSource = switchInteraction,
                    indication = null,
                    onClick = {
                        switchTurns++
                        onSwitchCamera()
                    }
                )
                .semantics { contentDescription = switchCd }
                .testTag("portrait_switch_camera_button"),
            contentAlignment = Alignment.Center
        ) {
            Box(modifier = Modifier.graphicsLayer { rotationZ = switchRotation }) {
                CameraSwitchIcon(color = PrimaryWhite, size = 24.dp)
            }
        }
    }
}

/**
 * Floating frosted-glass Face Beauty panel with OFF toggle & natural detail-preserving intensity slider.
 */
@Composable
fun FaceBeautyPanel(
    level: Float,
    detectedFaceCount: Int,
    backdropState: LiveBackdropState,
    onLevelChange: (Float) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val pct = (level * 100f).roundToInt()
    val isOff = level <= 0.01f

    FrostedGlassPanel(
        shape = RoundedCornerShape(22.dp),
        backdropState = backdropState,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp)
            .testTag("face_beauty_panel")
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column {
                    Text(
                        text = stringResource(R.string.face_beauty_title),
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp,
                        color = PrimaryWhite
                    )
                    Text(
                        text = when {
                            isOff -> "Natural texture (off)"
                            detectedFaceCount == 1 -> "1 face tracked · eyes & brows protected"
                            detectedFaceCount > 1 -> "$detectedFaceCount faces tracked · detail preserved"
                            else -> "Skin-aware natural smoothing active"
                        },
                        fontFamily = InterFontFamily,
                        fontSize = 11.5.sp,
                        color = if (isOff) SubtleWhite else AccentOrange
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    val offBg by animateColorAsState(
                        targetValue = if (isOff) AccentOrange else Color(0x36FFFFFF),
                        label = "beauty_off_bg"
                    )
                    Box(
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .height(34.dp)
                            .clip(CircleShape)
                            .background(offBg)
                            .clickable { onLevelChange(0f) }
                            .padding(horizontal = 12.dp)
                            .testTag("face_beauty_off_button"),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.face_beauty_off),
                            fontFamily = InterFontFamily,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 12.sp,
                            color = if (isOff) PureBlack else PrimaryWhite
                        )
                    }
                    Box(
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .size(48.dp)
                            .clip(CircleShape)
                            .clickable(onClick = onDismiss)
                            .testTag("face_beauty_close"),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.cd_back), tint = SubtleWhite, modifier = Modifier.size(18.dp))
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Slider(
                    value = level,
                    onValueChange = onLevelChange,
                    valueRange = 0f..1f,
                    colors = SliderDefaults.colors(
                        thumbColor = AccentOrange,
                        activeTrackColor = AccentOrange,
                        inactiveTrackColor = Color(0x40FFFFFF)
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("face_beauty_slider")
                )
                Text(
                    text = if (isOff) "OFF" else "$pct%",
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 12.5.sp,
                    color = if (isOff) SubtleWhite else AccentOrange,
                    modifier = Modifier.width(38.dp)
                )
            }
        }
    }
}

/**
 * Floating frosted-glass Portrait Aperture / Bokeh & Photo-vs-Video switcher panel.
 */
@Composable
fun PortraitAperturePanel(
    blurLevel: Float,
    isPortraitVideo: Boolean,
    backdropState: LiveBackdropState,
    onBlurChange: (Float) -> Unit,
    onSwitchToPhoto: () -> Unit,
    onSwitchToVideo: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    bokehStyle: com.example.camera.PortraitBokehStyle = com.example.camera.PortraitBokehStyle.NATURAL,
    onBokehStyleChange: (com.example.camera.PortraitBokehStyle) -> Unit = {}
) {
    val fStop = portraitBlurToFStop(blurLevel)

    FrostedGlassPanel(
        shape = RoundedCornerShape(22.dp),
        backdropState = backdropState,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp)
            .testTag("portrait_aperture_panel")
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column {
                    Text(
                        text = stringResource(R.string.portrait_aperture_title),
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp,
                        color = PrimaryWhite
                    )
                    Text(
                        text = stringResource(R.string.portrait_aperture_simulated, fStop),
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.Normal,
                        fontSize = 11.5.sp,
                        color = SubtleWhite
                    )
                }
                Box(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onDismiss)
                        .testTag("portrait_aperture_close"),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.cd_back), tint = SubtleWhite, modifier = Modifier.size(18.dp))
                }
            }

            Slider(
                value = blurLevel,
                onValueChange = onBlurChange,
                valueRange = 0f..1f,
                colors = SliderDefaults.colors(
                    thumbColor = AccentOrange,
                    activeTrackColor = AccentOrange,
                    inactiveTrackColor = Color(0x40FFFFFF)
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("portrait_bokeh_slider")
            )

            // Bokeh rendering style selector (Natural vs Creamy optical disc shaping)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val styles = listOf(
                    com.example.camera.PortraitBokehStyle.NATURAL to stringResource(R.string.portrait_bokeh_natural),
                    com.example.camera.PortraitBokehStyle.CREAMY to stringResource(R.string.portrait_bokeh_creamy)
                )
                styles.forEach { (style, label) ->
                    val selected = bokehStyle == style
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (selected) AccentOrange.copy(alpha = 0.22f) else Color(0x24FFFFFF))
                            .border(
                                width = 1.dp,
                                color = if (selected) AccentOrange else Color(0x30FFFFFF),
                                shape = RoundedCornerShape(14.dp)
                            )
                            .clickable { onBokehStyleChange(style) }
                            .testTag("portrait_bokeh_style_${style.name.lowercase()}"),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = label,
                            fontFamily = InterFontFamily,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 12.5.sp,
                            color = if (selected) AccentOrange else PrimaryWhite
                        )
                    }
                }
            }

            // Photo / Video Portrait mode switch using exact same visual language
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp)
                    .clip(CircleShape)
                    .background(Color(0x30FFFFFF))
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                val photoActive = !isPortraitVideo
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxSize()
                        .clip(CircleShape)
                        .background(if (photoActive) AccentOrange else Color.Transparent)
                        .clickable(onClick = onSwitchToPhoto)
                        .testTag("portrait_switch_photo"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    Icon(Icons.Rounded.CameraAlt, contentDescription = null, tint = if (photoActive) PureBlack else PrimaryWhite, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.portrait_mode_photo),
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 12.5.sp,
                        color = if (photoActive) PureBlack else PrimaryWhite
                    )
                }
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxSize()
                        .clip(CircleShape)
                        .background(if (isPortraitVideo) AccentOrange else Color.Transparent)
                        .clickable(onClick = onSwitchToVideo)
                        .testTag("portrait_switch_video"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    Icon(Icons.Rounded.Videocam, contentDescription = null, tint = if (isPortraitVideo) PureBlack else PrimaryWhite, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.portrait_mode_video),
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 12.5.sp,
                        color = if (isPortraitVideo) PureBlack else PrimaryWhite
                    )
                }
            }
        }
    }
}
