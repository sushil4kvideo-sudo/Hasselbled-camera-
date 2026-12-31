package com.example.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.camera.MasterControlMode
import com.example.camera.MasterFormat
import com.example.camera.MasterStylePreset
import com.example.camera.MasterStyleRegistry
import com.example.data.ActivePanel
import com.example.data.CameraUiState
import com.example.data.FlashMode
import com.example.data.ProParam
import com.example.ui.theme.AccentOrange
import com.example.ui.theme.AccentOrangeBright
import com.example.ui.theme.AccentOrangeDeep
import com.example.ui.theme.InterFontFamily
import com.example.ui.theme.MutedGrey
import com.example.ui.theme.PrimaryWhite
import com.example.ui.theme.PureBlack
import com.example.ui.theme.SubtleWhite
import java.util.Locale
import kotlin.math.abs

/**
 * Pixel-accurate MASTER mode top control bar matching Reference Screenshot 1:
 *   [ (⚡A)  (slashed-night)  EV 0.0        JPG   ⋮⋮⋮ ]
 */
@Composable
fun MasterTopBar(
    state: CameraUiState,
    onFlashClick: () -> Unit,
    onAutoNightToggle: () -> Unit,
    onEvClick: () -> Unit,
    onFormatClick: () -> Unit,
    onQuickSettingsClick: () -> Unit,
    onQuickButtonBounds: (Rect) -> Unit,
    modifier: Modifier = Modifier
) {
    val flashCd = stringResource(R.string.cd_flash)
    val autoNightCd = stringResource(R.string.cd_master_auto_night)
    val formatCd = stringResource(R.string.cd_master_format)
    val quickCd = stringResource(R.string.cd_quick_settings)

    val evActive = state.activePanel == ActivePanel.EV || abs(state.evValue) > 0.05f
    val format = state.activeMasterFormat
    val isQuickOpen = state.activePanel == ActivePanel.QUICK_SETTINGS

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(48.dp)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        // Left cluster: Flash, Auto-Night slashed circle, EV readout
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
                    .testTag("master_flash_button"),
                contentAlignment = Alignment.Center
            ) {
                FlashBurstIcon(
                    mode = state.flashMode,
                    color = if (state.flashMode != FlashMode.OFF) AccentOrange else PrimaryWhite,
                    size = 24.dp
                )
            }

            Box(
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .size(48.dp)
                    .clip(CircleShape)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onAutoNightToggle
                    )
                    .semantics { contentDescription = autoNightCd }
                    .testTag("master_auto_night_button"),
                contentAlignment = Alignment.Center
            ) {
                SlashedNightCircleIcon(
                    enabled = state.settings.masterAutoNight,
                    color = if (state.settings.masterAutoNight) AccentOrange else PrimaryWhite,
                    size = 23.dp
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
                    .testTag("master_ev_button"),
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

        // Right cluster: JPG/RAW format selector + 6-dot grid
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Box(
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .heightIn(min = 48.dp)
                    .clip(CircleShape)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onFormatClick
                    )
                    .padding(horizontal = 10.dp)
                    .semantics { contentDescription = formatCd }
                    .testTag("master_format_button"),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = format.shortLabel,
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.5.sp,
                    letterSpacing = 0.4.sp,
                    color = when {
                        format == MasterFormat.RAW_DNG -> AccentOrange
                        state.activePanel == ActivePanel.MASTER_FORMAT_PICKER -> AccentOrange
                        else -> PrimaryWhite
                    }
                )
            }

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
                    .testTag("master_quick_settings_button"),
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
}

/**
 * Pixel-accurate lower-preview bar for MASTER mode matching Reference Screenshot 1:
 *   (optional orange night badge above Auto pill)
 *   [ (Auto | Manual)      0.5  (1×)  2  3      (Style Stack) ]
 */
@Composable
fun MasterBottomPreviewRow(
    state: CameraUiState,
    onSelectControlMode: (MasterControlMode) -> Unit,
    onToggleAutoNight: () -> Unit,
    onSelectZoom: (Float) -> Unit,
    onSelectRearLens: (Int, Float) -> Unit,
    onOpenZoomDial: () -> Unit,
    onOpenStylePicker: () -> Unit,
    modifier: Modifier = Modifier,
    displayZoomRatio: Float = state.zoomRatio,
    onDragZoomChange: (Float) -> Unit = onSelectZoom
) {
    val styleCd = stringResource(R.string.cd_master_style)
    val controlMode = state.activeMasterControlMode
    val styleActive = state.activePanel == ActivePanel.MASTER_STYLE_PICKER || !state.activeMasterStyle.isIdentityNeutral

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.Start
    ) {
        // Optional floating orange low-light exposure pill matching Reference Screenshot 1 "(🌙 1s)"
        if (state.settings.masterAutoNight && controlMode == MasterControlMode.AUTO) {
            Row(
                modifier = Modifier
                    .padding(start = 2.dp, bottom = 10.dp)
                    .minimumInteractiveComponentSize()
                    .height(34.dp)
                    .clip(CircleShape)
                    .background(AccentOrange)
                    .clickable(onClick = onToggleAutoNight)
                    .padding(horizontal = 11.dp)
                    .testTag("master_night_pill"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                NightMoonBadgeIcon(color = PureBlack, size = 15.dp)
                Text(
                    text = "1s",
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp,
                    color = PureBlack
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            // Left: Auto | Manual pill toggle matching Screenshot 1
            Row(
                modifier = Modifier
                    .height(38.dp)
                    .clip(CircleShape)
                    .background(Color(0x9A16171A))
                    .border(0.6.dp, Color(0x28FFFFFF), CircleShape)
                    .padding(horizontal = 3.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val autoSelected = controlMode == MasterControlMode.AUTO
                Box(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .height(32.dp)
                        .clip(CircleShape)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) { onSelectControlMode(MasterControlMode.AUTO) }
                        .padding(horizontal = 9.dp)
                        .testTag("master_mode_auto"),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.master_auto),
                        fontFamily = InterFontFamily,
                        fontWeight = if (autoSelected) FontWeight.SemiBold else FontWeight.Medium,
                        fontSize = 12.5.sp,
                        color = if (autoSelected) AccentOrange else PrimaryWhite
                    )
                }
                Box(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .height(32.dp)
                        .clip(CircleShape)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) { onSelectControlMode(MasterControlMode.MANUAL) }
                        .padding(horizontal = 9.dp)
                        .testTag("master_mode_manual"),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.master_manual),
                        fontFamily = InterFontFamily,
                        fontWeight = if (!autoSelected) FontWeight.SemiBold else FontWeight.Medium,
                        fontSize = 12.5.sp,
                        color = if (!autoSelected) AccentOrange else PrimaryWhite
                    )
                }
            }

            // Center: Zoom preset selector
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

            // Right: Circular floating Style selection button matching Screenshot 1
            Box(
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .size(48.dp)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onOpenStylePicker
                    )
                    .semantics { contentDescription = styleCd }
                    .testTag("master_style_button"),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(if (styleActive) Color(0xCC2C231A) else Color(0x9A16171A))
                        .border(
                            width = if (styleActive) 1.dp else 0.6.dp,
                            color = if (styleActive) AccentOrange.copy(alpha = 0.75f) else Color(0x28FFFFFF),
                            shape = CircleShape
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    MasterStyleStackIcon(
                        color = if (styleActive) AccentOrange else PrimaryWhite,
                        size = 21.dp
                    )
                }
            }
        }
    }
}

/**
 * Clean centered orange shutter button matching Reference Screenshot 1 (pure black flanks).
 */
@Composable
fun MasterShutterDeck(
    onShutterClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val shutterCd = stringResource(R.string.cd_shutter_photo)
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.91f else 1.0f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessHigh),
        label = "master_shutter_scale"
    )

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(68.dp),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(62.dp)
                .scale(scale)
                .clip(CircleShape)
                .background(
                    Brush.verticalGradient(listOf(AccentOrangeBright, AccentOrange, AccentOrangeDeep))
                )
                .border(1.2.dp, Color(0x38FFFFFF), CircleShape)
                .clickable(
                    interactionSource = interaction,
                    indication = null,
                    onClick = onShutterClick
                )
                .semantics { contentDescription = shutterCd }
                .testTag("master_shutter_button")
        )
    }
}

/**
 * Real manual parameter strip shown cleanly in MASTER Manual mode.
 * Includes physical Aperture (f/) ONLY when the selected camera genuinely exposes multiple apertures.
 */
@Composable
fun MasterManualStrip(
    state: CameraUiState,
    sliderOpen: Boolean,
    onSelectParam: (ProParam) -> Unit,
    onResetAll: () -> Unit,
    modifier: Modifier = Modifier
) {
    val hasVariableAperture = state.hardwareCaps.availableApertures.size > 1
    val params = remember(hasVariableAperture) {
        buildList {
            add(ProParam.ISO)
            add(ProParam.SHUTTER)
            add(ProParam.EV)
            add(ProParam.FOCUS)
            add(ProParam.WB)
            if (hasVariableAperture) add(ProParam.APERTURE)
        }
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xA6141518))
            .border(0.6.dp, Color(0x26FFFFFF), RoundedCornerShape(16.dp))
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        params.forEach { param ->
            val selected = sliderOpen && state.selectedProParam == param
            val isManual = when (param) {
                ProParam.ISO -> !state.isoAuto
                ProParam.SHUTTER -> !state.shutterAuto
                ProParam.EV -> abs(state.evValue) > 0.05f
                ProParam.FOCUS -> !state.focusAuto
                ProParam.WB -> !state.wbAuto
                ProParam.APERTURE -> !state.apertureAuto
            }
            val valueText = when (param) {
                ProParam.ISO -> if (state.isoAuto) "AUTO" else state.isoValue.toString()
                ProParam.SHUTTER -> if (state.shutterAuto) "AUTO" else "1/${state.shutterSpeedDenom}"
                ProParam.EV -> formatEv(state.evValue)
                ProParam.FOCUS -> if (state.focusAuto) "AF" else String.format(Locale.US, "%.2f", state.focusValue)
                ProParam.WB -> if (state.wbAuto) "AWB" else "${state.wbKelvin}K"
                ProParam.APERTURE -> if (state.apertureAuto || state.apertureValue == null) state.hardwareCaps.apertureLabel else String.format(Locale.US, "f/%.1f", state.apertureValue)
            }
            val labelColor = if (selected || isManual) AccentOrange else SubtleWhite
            val valColor = if (selected || isManual) AccentOrange else PrimaryWhite

            Column(
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .clickable { onSelectParam(param) }
                    .padding(horizontal = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Text(
                    text = param.label,
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.Medium,
                    fontSize = 10.sp,
                    color = labelColor
                )
                Text(
                    text = valueText,
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 12.sp,
                    maxLines = 1,
                    color = valColor
                )
            }
        }

        Box(
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .size(48.dp)
                .clip(CircleShape)
                .clickable(onClick = onResetAll)
                .testTag("master_reset_manual_button"),
            contentAlignment = Alignment.Center
        ) {
            ResetArrowIcon(color = SubtleWhite, size = 18.dp)
        }
    }
}

/**
 * Floating frosted-glass MASTER Format Selector (JPG vs genuine RAW DNG).
 */
@Composable
fun MasterFormatPickerPanel(
    selectedFormat: MasterFormat,
    supportsRaw: Boolean,
    backdropState: LiveBackdropState,
    onSelectFormat: (MasterFormat) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    FrostedGlassPanel(
        shape = RoundedCornerShape(22.dp),
        backdropState = backdropState,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp)
            .testTag("master_format_panel")
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = stringResource(R.string.master_format_title),
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp,
                    color = PrimaryWhite
                )
                Box(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onDismiss)
                        .testTag("master_format_close"),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.cd_back), tint = SubtleWhite, modifier = Modifier.size(18.dp))
                }
            }

            MasterFormat.entries.forEach { fmt ->
                val isRaw = fmt == MasterFormat.RAW_DNG
                val enabled = !isRaw || supportsRaw
                val active = fmt == selectedFormat
                val bg by animateColorAsState(
                    targetValue = if (active) AccentOrange.copy(alpha = 0.22f) else Color(0x30FFFFFF),
                    label = "master_fmt_bg"
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(bg)
                        .border(
                            width = if (active) 1.dp else 0.5.dp,
                            color = if (active) AccentOrange else Color(0x28FFFFFF),
                            shape = RoundedCornerShape(14.dp)
                        )
                        .clickable(enabled = enabled) { onSelectFormat(fmt) }
                        .padding(horizontal = 14.dp, vertical = 10.dp)
                        .testTag("master_format_option_${fmt.id}"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (isRaw && !supportsRaw) "${fmt.fullLabel} (Unsupported)" else fmt.fullLabel,
                            fontFamily = InterFontFamily,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 13.5.sp,
                            color = when {
                                !enabled -> MutedGrey
                                active -> AccentOrange
                                else -> PrimaryWhite
                            }
                        )
                        Text(
                            text = if (isRaw && !supportsRaw) {
                                "This camera sensor does not expose Camera2 RAW_SENSOR output."
                            } else fmt.description,
                            fontFamily = InterFontFamily,
                            fontSize = 11.5.sp,
                            color = if (enabled) SubtleWhite else MutedGrey
                        )
                    }
                    if (active) {
                        Spacer(modifier = Modifier.width(8.dp))
                        Icon(Icons.Rounded.Check, contentDescription = null, tint = AccentOrange, modifier = Modifier.size(20.dp))
                    }
                }
            }
        }
    }
}

/**
 * Floating frosted-glass MASTER Rendering Style Selector (extensible presets).
 */
@Composable
fun MasterStylePickerPanel(
    selectedStyleId: String,
    backdropState: LiveBackdropState,
    onSelectStyle: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val styles = remember { MasterStyleRegistry.allStyles() }
    val activeStyle = MasterStyleRegistry.getById(selectedStyleId)

    FrostedGlassPanel(
        shape = RoundedCornerShape(22.dp),
        backdropState = backdropState,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp)
            .testTag("master_style_panel")
    ) {
        Column(
            modifier = Modifier.padding(vertical = 12.dp, horizontal = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column {
                    Text(
                        text = stringResource(R.string.master_styles_title),
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp,
                        color = PrimaryWhite
                    )
                    Text(
                        text = "${activeStyle.name} · ${activeStyle.subtitle}",
                        fontFamily = InterFontFamily,
                        fontSize = 11.5.sp,
                        color = AccentOrange
                    )
                }
                Box(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onDismiss)
                        .testTag("master_style_close"),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.cd_back), tint = SubtleWhite, modifier = Modifier.size(18.dp))
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                styles.forEach { style ->
                    MasterStyleCard(
                        style = style,
                        selected = style.id == selectedStyleId,
                        onClick = { onSelectStyle(style.id) }
                    )
                }
            }
        }
    }
}

@Composable
private fun MasterStyleCard(
    style: MasterStylePreset,
    selected: Boolean,
    onClick: () -> Unit
) {
    Column(
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .width(82.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected) Color(0x3D2E2115) else Color(0x28FFFFFF))
            .border(
                width = if (selected) 1.5.dp else 0.6.dp,
                color = if (selected) AccentOrange else Color(0x28FFFFFF),
                shape = RoundedCornerShape(14.dp)
            )
            .clickable(onClick = onClick)
            .padding(8.dp)
            .testTag("master_style_${style.id}"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(34.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(
                    Brush.linearGradient(
                        listOf(Color(style.swatchStartArgb), Color(style.swatchEndArgb))
                    )
                ),
            contentAlignment = Alignment.Center
        ) {
            if (selected) {
                Icon(Icons.Rounded.Check, contentDescription = null, tint = PrimaryWhite, modifier = Modifier.size(16.dp))
            }
        }
        Text(
            text = style.name,
            fontFamily = InterFontFamily,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            fontSize = 11.5.sp,
            color = if (selected) AccentOrange else PrimaryWhite,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
