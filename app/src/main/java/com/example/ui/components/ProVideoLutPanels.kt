package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.MovieFilter
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.camera.BuiltInLuts
import com.example.camera.LogProfile
import com.example.camera.LutPreset
import com.example.data.CameraUiState
import com.example.ui.theme.AccentOrange
import com.example.ui.theme.InterFontFamily
import com.example.ui.theme.JakartaFontFamily
import com.example.ui.theme.MutedGrey
import com.example.ui.theme.PrimaryWhite
import com.example.ui.theme.PureBlack
import com.example.ui.theme.SubtleWhite
import kotlin.math.roundToInt

/**
 * Compact frosted pill controls shown inside PRO VIDEO and HI-RES viewfinders
 * matching the existing translucent glass design language.
 */
@Composable
fun ProVideoModeControlStrip(
    state: CameraUiState,
    onOpenLogPanel: () -> Unit,
    onOpenLutPanel: () -> Unit,
    modifier: Modifier = Modifier
) {
    val logProfile = state.activeLogProfile
    val lutEnabled = state.settings.proVideoLutEnabled
    val (applyPreview, applyEncoder) = BuiltInLuts.resolveLutRouting(
        lutEnabled = lutEnabled,
        lutPreset = state.activeLutPreset,
        monitoringLutEnabled = state.settings.proVideoMonitoringLut,
        bakedLutEnabled = state.settings.proVideoBakedLut,
        activeLogProfile = logProfile
    )
    val uses10Bit = state.settings.proVideo10BitHevc && state.hardwareCaps.videoColorCaps.supports10BitHevcEncoder

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // LOG Profile Pill
        val logActive = logProfile.isLog
        val logText = buildString {
            append(logProfile.shortLabel)
            if (logActive && uses10Bit) append(" · 10b")
        }
        CompactGlassActionPill(
            label = logText,
            active = logActive,
            testTag = "pro_video_log_pill",
            onClick = onOpenLogPanel
        )

        // LUT Pill
        val lutTag = when {
            !lutEnabled -> "LUT"
            applyEncoder -> "LUT · BAKED"
            applyPreview -> "LUT · MON"
            else -> "LUT · OFF"
        }
        CompactGlassActionPill(
            label = lutTag,
            active = applyPreview || applyEncoder,
            testTag = "pro_video_lut_pill",
            onClick = onOpenLutPanel
        )
    }
}

@Composable
fun HiResModeTogglePill(
    multiFrameEnabled: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier
) {
    CompactGlassActionPill(
        label = if (multiFrameEnabled) stringResource(R.string.sr_mode_50mp) else stringResource(R.string.sr_mode_single),
        active = multiFrameEnabled,
        testTag = "hi_res_sr_mode_pill",
        onClick = onToggle,
        modifier = modifier
    )
}

@Composable
private fun CompactGlassActionPill(
    label: String,
    active: Boolean,
    testTag: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .clip(CircleShape)
            .background(if (active) AccentOrange.copy(alpha = 0.26f) else Color(0x88141619))
            .border(
                width = if (active) 1.dp else 0.7.dp,
                color = if (active) AccentOrange else Color(0x38FFFFFF),
                shape = CircleShape
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 7.dp)
            .testTag(testTag),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            fontFamily = InterFontFamily,
            fontWeight = FontWeight.SemiBold,
            fontSize = 11.5.sp,
            letterSpacing = 0.3.sp,
            color = if (active) AccentOrange else PrimaryWhite,
            maxLines = 1,
            softWrap = false
        )
    }
}

/**
 * Frosted glass panel for Pro Video genuine LOG / OPPO O-Log (software curve) & 10-bit HEVC BT.2020.
 */
@Composable
fun LogProfilePanel(
    state: CameraUiState,
    backdropState: LiveBackdropState,
    onSelectProfile: (LogProfile) -> Unit,
    onToggle10BitHevc: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val activeProfile = state.activeLogProfile
    val colorCaps = state.hardwareCaps.videoColorCaps
    val prefer10Bit = state.settings.proVideo10BitHevc
    val hevcSupported = colorCaps.supports10BitHevcEncoder

    FrostedGlassPanel(
        shape = RoundedCornerShape(28.dp),
        backdropState = backdropState,
        topTint = Color(0x76474A50),
        midTint = Color(0xB01F2126),
        bottomTint = Color(0xE80C0E12),
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .testTag("log_profile_panel")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.log_panel_title),
                        fontFamily = JakartaFontFamily,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 15.5.sp,
                        color = PrimaryWhite
                    )
                    Text(
                        text = colorCaps.summaryLabel,
                        fontFamily = InterFontFamily,
                        fontSize = 11.sp,
                        color = SubtleWhite,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.testTag("log_panel_close")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Close LOG panel",
                        tint = PrimaryWhite,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }

            // Profile selector pills
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                LogProfile.entries.forEach { profile ->
                    val selected = profile == activeProfile
                    val title = when (profile) {
                        LogProfile.OFF -> stringResource(R.string.log_off)
                        LogProfile.O_LOG_SW -> stringResource(R.string.log_olog_sw)
                        LogProfile.PRO_LOG -> stringResource(R.string.log_pro_log)
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (selected) AccentOrange.copy(alpha = 0.24f) else Color(0x26FFFFFF))
                            .border(
                                width = if (selected) 1.1.dp else 0.7.dp,
                                color = if (selected) AccentOrange else Color(0x32FFFFFF),
                                shape = RoundedCornerShape(14.dp)
                            )
                            .clickable { onSelectProfile(profile) }
                            .padding(horizontal = 8.dp, vertical = 10.dp)
                            .testTag("log_option_${profile.name.lowercase()}"),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = title,
                            fontFamily = InterFontFamily,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                            fontSize = 12.sp,
                            color = if (selected) AccentOrange else PrimaryWhite,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            // 10-bit HEVC BT.2020 toggle row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(if (prefer10Bit && hevcSupported) AccentOrange.copy(alpha = 0.16f) else Color(0x1EFFFFFF))
                    .border(
                        width = 0.75.dp,
                        color = if (prefer10Bit && hevcSupported) AccentOrange.copy(alpha = 0.75f) else Color(0x28FFFFFF),
                        shape = RoundedCornerShape(14.dp)
                    )
                    .clickable(onClick = onToggle10BitHevc)
                    .padding(horizontal = 14.dp, vertical = 10.dp)
                    .testTag("log_10bit_toggle"),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.log_10bit_hevc),
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp,
                        color = PrimaryWhite
                    )
                    Text(
                        text = if (hevcSupported) {
                            if (prefer10Bit) "Hardware HEVC Main10 encoder ready" else "8-bit AVC Rec.709 selected"
                        } else {
                            "Unavailable on this device — uses 8-bit Rec.709"
                        },
                        fontFamily = InterFontFamily,
                        fontSize = 11.sp,
                        color = if (hevcSupported) SubtleWhite else MutedGrey,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(
                            when {
                                !hevcSupported -> Color(0x2EFFFFFF)
                                prefer10Bit -> AccentOrange
                                else -> Color(0x36FFFFFF)
                            }
                        )
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = when {
                            !hevcSupported -> "8-BIT"
                            prefer10Bit -> "10-BIT"
                            else -> "OFF"
                        },
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.Bold,
                        fontSize = 10.5.sp,
                        color = if (prefer10Bit && hevcSupported) PureBlack else PrimaryWhite
                    )
                }
            }

            // Honest technical note about transfer curve
            Text(
                text = when (activeProfile) {
                    LogProfile.OFF -> "Standard Rec.709 display-referred encoding with full GPU low-light noise reduction."
                    LogProfile.O_LOG_SW -> "Verified OPPO O-Log curve P = 0.139·ln(16R+0.019)+0.614 applied in GPU shader (software ISP encoding; native vendor O-Log HAL is not exposed)."
                    LogProfile.PRO_LOG -> "Wide-latitude Pro Log software curve preserving highlight shoulder & shadow detail. Disable low-light lift automatically active."
                },
                fontFamily = InterFontFamily,
                fontSize = 10.5.sp,
                lineHeight = 14.sp,
                color = MutedGrey
            )
        }
    }
}

/**
 * Frosted glass 3D LUT management panel:
 * - Enable / Bypass toggle
 * - Import custom `.cube` file button (uses zero-permission OpenDocument picker)
 * - Horizontal preset strip (built-in + custom `.cube` with delete)
 * - Intensity slider (0–100%)
 * - Separate Monitoring LUT (preview only) and Baked LUT (written to video) toggles
 * - Explicit routing warning preventing double-LUT or CST misuse
 */
@Composable
fun LutPickerPanel(
    state: CameraUiState,
    backdropState: LiveBackdropState,
    onToggleEnabled: () -> Unit,
    onSelectLut: (String) -> Unit,
    onIntensityChange: (Float) -> Unit,
    onToggleMonitoring: () -> Unit,
    onToggleBaked: () -> Unit,
    onImportCube: () -> Unit,
    onDeleteCustom: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val logProfile = state.activeLogProfile
    val lutEnabled = state.settings.proVideoLutEnabled
    val selectedId = state.settings.proVideoLutId
    val activePreset = state.activeLutPreset
    val intensity = state.settings.proVideoLutIntensity
    val monitoring = state.settings.proVideoMonitoringLut
    val baked = state.settings.proVideoBakedLut
    val (applyPreview, applyEncoder) = BuiltInLuts.resolveLutRouting(
        lutEnabled = lutEnabled,
        lutPreset = activePreset,
        monitoringLutEnabled = monitoring,
        bakedLutEnabled = baked,
        activeLogProfile = logProfile
    )
    val cstMismatch = lutEnabled && activePreset?.isConversionLut == true && !logProfile.isLog

    FrostedGlassPanel(
        shape = RoundedCornerShape(28.dp),
        backdropState = backdropState,
        topTint = Color(0x76474A50),
        midTint = Color(0xB01F2126),
        bottomTint = Color(0xEA0C0D11),
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .testTag("lut_picker_panel")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Header + Enable toggle + Import .cube + Close
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = stringResource(R.string.lut_panel_title),
                    fontFamily = JakartaFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 15.sp,
                    color = PrimaryWhite,
                    modifier = Modifier.weight(1f)
                )

                // Enable / Off pill
                Box(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(CircleShape)
                        .background(if (lutEnabled) AccentOrange else Color(0x2EFFFFFF))
                        .clickable(onClick = onToggleEnabled)
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                        .testTag("lut_enable_toggle"),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (lutEnabled) "ON" else "OFF",
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.Bold,
                        fontSize = 11.sp,
                        color = if (lutEnabled) PureBlack else PrimaryWhite
                    )
                }

                // Import .cube button
                Row(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(CircleShape)
                        .background(Color(0x2CFFFFFF))
                        .border(0.7.dp, Color(0x40FFFFFF), CircleShape)
                        .clickable(onClick = onImportCube)
                        .padding(horizontal = 11.dp, vertical = 6.dp)
                        .testTag("lut_import_cube_button"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Add,
                        contentDescription = null,
                        tint = PrimaryWhite,
                        modifier = Modifier.size(15.dp)
                    )
                    Text(
                        text = ".cube",
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 11.sp,
                        color = PrimaryWhite
                    )
                }

                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.testTag("lut_panel_close")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Close LUT panel",
                        tint = PrimaryWhite,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }

            // Preset horizontal strip
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                state.lutPresets.forEach { preset ->
                    LutPresetChip(
                        preset = preset,
                        selected = preset.id == selectedId,
                        onSelect = { onSelectLut(preset.id) },
                        onDelete = if (preset.isCustom) { { onDeleteCustom(preset.id) } } else null
                    )
                }
            }

            // Intensity slider
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = stringResource(R.string.lut_intensity),
                    fontFamily = InterFontFamily,
                    fontSize = 12.sp,
                    color = SubtleWhite
                )
                Slider(
                    value = intensity,
                    onValueChange = onIntensityChange,
                    valueRange = 0f..1f,
                    colors = SliderDefaults.colors(
                        thumbColor = AccentOrange,
                        activeTrackColor = AccentOrange,
                        inactiveTrackColor = Color(0x40FFFFFF)
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("lut_intensity_slider")
                )
                Text(
                    text = "${(intensity * 100f).roundToInt()}%",
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 12.sp,
                    color = PrimaryWhite,
                    modifier = Modifier.width(38.dp)
                )
            }

            // Separate Monitoring vs Baked LUT toggle pills
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                LutRoutingTogglePill(
                    label = stringResource(R.string.lut_monitoring),
                    subtitle = "Preview only",
                    active = monitoring,
                    icon = Icons.Rounded.Visibility,
                    testTag = "lut_monitoring_toggle",
                    onClick = onToggleMonitoring,
                    modifier = Modifier.weight(1f)
                )
                LutRoutingTogglePill(
                    label = stringResource(R.string.lut_baked),
                    subtitle = "Write into file",
                    active = baked,
                    icon = Icons.Rounded.MovieFilter,
                    testTag = "lut_baked_toggle",
                    onClick = onToggleBaked,
                    modifier = Modifier.weight(1f)
                )
            }

            // Clear routing status / warning preventing double-LUT errors
            val statusText = when {
                cstMismatch -> "Conversion LUT paused: enable O-Log or Pro Log first to prevent color errors."
                !lutEnabled -> "LUT bypassed — viewfinder & file reflect raw ${logProfile.shortLabel}."
                applyEncoder -> "Recording & preview both show ${activePreset?.name ?: "LUT"} (applied once, zero double-LUT)."
                applyPreview -> "Monitoring active: preview graded with ${activePreset?.name ?: "LUT"}, file stays clean ${logProfile.shortLabel}."
                else -> "Enable Monitoring LUT or Baked LUT to apply ${activePreset?.name ?: "selected LUT"}."
            }
            Text(
                text = statusText,
                fontFamily = InterFontFamily,
                fontSize = 10.5.sp,
                lineHeight = 14.sp,
                color = if (cstMismatch) AccentOrange else MutedGrey
            )
        }
    }
}

@Composable
private fun LutPresetChip(
    preset: LutPreset,
    selected: Boolean,
    onSelect: () -> Unit,
    onDelete: (() -> Unit)?
) {
    Row(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected) AccentOrange.copy(alpha = 0.24f) else Color(0x22FFFFFF))
            .border(
                width = if (selected) 1.dp else 0.65.dp,
                color = if (selected) AccentOrange else Color(0x30FFFFFF),
                shape = RoundedCornerShape(14.dp)
            )
            .clickable(onClick = onSelect)
            .padding(start = 12.dp, end = if (onDelete != null) 2.dp else 12.dp, top = 6.dp, bottom = 6.dp)
            .testTag("lut_chip_${preset.id.replace(':', '_')}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Column {
            Text(
                text = preset.name,
                fontFamily = InterFontFamily,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                fontSize = 11.5.sp,
                color = if (selected) AccentOrange else PrimaryWhite,
                maxLines = 1
            )
            Text(
                text = preset.category,
                fontFamily = InterFontFamily,
                fontSize = 9.5.sp,
                color = if (selected) AccentOrange.copy(alpha = 0.85f) else MutedGrey,
                maxLines = 1
            )
        }
        if (onDelete != null) {
            IconButton(
                onClick = onDelete,
                modifier = Modifier
                    .semantics { contentDescription = "Delete ${preset.name}" }
                    .testTag("lut_delete_${preset.id.replace(':', '_')}")
            ) {
                Icon(
                    imageVector = Icons.Rounded.DeleteOutline,
                    contentDescription = null,
                    tint = SubtleWhite,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}

@Composable
private fun LutRoutingTogglePill(
    label: String,
    subtitle: String,
    active: Boolean,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    testTag: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(if (active) AccentOrange.copy(alpha = 0.20f) else Color(0x20FFFFFF))
            .border(
                width = if (active) 1.dp else 0.7.dp,
                color = if (active) AccentOrange else Color(0x2EFFFFFF),
                shape = RoundedCornerShape(14.dp)
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Icon(
            imageVector = if (active) Icons.Rounded.Check else icon,
            contentDescription = null,
            tint = if (active) AccentOrange else SubtleWhite,
            modifier = Modifier.size(16.dp)
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = 11.sp,
                color = if (active) AccentOrange else PrimaryWhite,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = subtitle,
                fontFamily = InterFontFamily,
                fontSize = 9.5.sp,
                color = MutedGrey,
                maxLines = 1
            )
        }
    }
}
