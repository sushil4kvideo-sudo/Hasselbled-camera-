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
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.camera.VideoEditParam
import com.example.camera.VideoEditParams
import com.example.ui.theme.AccentOrange
import com.example.ui.theme.InterFontFamily
import com.example.ui.theme.JakartaFontFamily
import com.example.ui.theme.PrimaryWhite
import com.example.ui.theme.SubtleWhite
import kotlin.math.abs

/**
 * Floating translucent glass pill in Video mode that toggles the live Video Edit panel.
 * Styled to match the existing frosted dark camera controls.
 */
@Composable
fun VideoEditFloatingButton(
    isOpen: Boolean,
    hasActiveEdits: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val active = isOpen || hasActiveEdits
    val cd = stringResource(R.string.cd_video_edit_button)
    Box(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .clip(CircleShape)
            .background(if (active) AccentOrange.copy(alpha = 0.28f) else Color(0x88141619))
            .border(
                width = if (active) 1.dp else 0.75.dp,
                color = if (active) AccentOrange else Color(0x3DFFFFFF),
                shape = CircleShape
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .semantics { contentDescription = cd }
            .testTag("video_edit_button"),
        contentAlignment = Alignment.Center
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.Tune,
                contentDescription = null,
                tint = if (active) AccentOrange else PrimaryWhite,
                modifier = Modifier.size(16.dp)
            )
            Text(
                text = stringResource(R.string.video_edit_button),
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = 11.5.sp,
                letterSpacing = 0.25.sp,
                color = if (active) AccentOrange else PrimaryWhite,
                maxLines = 1,
                softWrap = false
            )
            if (hasActiveEdits) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(AccentOrange)
                )
            }
        }
    }
}

/**
 * Floating frosted-glass Video Edit window sharing the exact visual style of
 * [LogProfilePanel] and [LutPickerPanel]. Every slider updates the shared GPU
 * video pipeline live so preview and recorded MP4 output reflect identical changes.
 */
@Composable
fun VideoEditFloatingPanel(
    params: VideoEditParams,
    backdropState: LiveBackdropState,
    onParamChange: (VideoEditParam, Float) -> Unit,
    onResetParam: (VideoEditParam) -> Unit,
    onResetAll: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    var selectedParam by remember { mutableStateOf(VideoEditParam.CONTRAST) }
    val haptic = LocalHapticFeedback.current
    val currentValue = params.valueOf(selectedParam)
    var lastSnappedZero by remember(selectedParam) { mutableStateOf(abs(currentValue) <= VideoEditParams.EPSILON) }
    var sliderDragPreview by remember(selectedParam, currentValue) { mutableFloatStateOf(currentValue) }
    val adjustedCount = params.adjustedCount

    FrostedGlassPanel(
        shape = RoundedCornerShape(28.dp),
        backdropState = backdropState,
        topTint = Color(0x76474A50),
        midTint = Color(0xB01F2126),
        bottomTint = Color(0xE80C0E12),
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .testTag("video_edit_panel")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Header: title, live badge / adjusted count, Reset All, Close
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.video_edit_title),
                        fontFamily = JakartaFontFamily,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 15.sp,
                        color = PrimaryWhite,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = if (adjustedCount > 0) {
                            "${stringResource(R.string.video_edit_live_badge)} · ${stringResource(R.string.video_edit_adjusted_count, adjustedCount)}"
                        } else {
                            stringResource(R.string.video_edit_live_badge)
                        },
                        fontFamily = InterFontFamily,
                        fontSize = 11.sp,
                        color = SubtleWhite,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    val resetEnabled = params.isActive
                    Box(
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .clip(CircleShape)
                            .background(if (resetEnabled) Color(0x2BFFFFFF) else Color(0x14FFFFFF))
                            .border(
                                width = 0.7.dp,
                                color = if (resetEnabled) Color(0x40FFFFFF) else Color(0x1CFFFFFF),
                                shape = CircleShape
                            )
                            .clickable(enabled = resetEnabled, onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                onResetAll()
                            })
                            .padding(horizontal = 12.dp, vertical = 7.dp)
                            .testTag("video_edit_reset"),
                        contentAlignment = Alignment.Center
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = null,
                                tint = if (resetEnabled) PrimaryWhite else SubtleWhite.copy(alpha = 0.45f),
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = stringResource(R.string.video_edit_reset_all),
                                fontFamily = InterFontFamily,
                                fontWeight = FontWeight.Medium,
                                fontSize = 11.5.sp,
                                color = if (resetEnabled) PrimaryWhite else SubtleWhite.copy(alpha = 0.45f),
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }

                    Spacer(modifier = Modifier.width(4.dp))

                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.testTag("video_edit_close")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = stringResource(R.string.cd_video_edit_close),
                            tint = PrimaryWhite,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }

            // Selected parameter label + live readout + quick single-parameter reset
            val selectedLabel = videoEditParamLabel(selectedParam)
            val isParamAdjusted = abs(currentValue) > VideoEditParams.EPSILON
            val resetParamCd = stringResource(R.string.video_edit_reset_param, selectedLabel)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = selectedLabel,
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp,
                    color = PrimaryWhite
                )

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = params.withParam(selectedParam, sliderDragPreview).formatValue(selectedParam),
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp,
                        color = if (isParamAdjusted) AccentOrange else SubtleWhite,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .clip(CircleShape)
                            .background(Color(0x26FFFFFF))
                            .clickable(enabled = isParamAdjusted) {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onResetParam(selectedParam)
                            }
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                            .semantics {
                                if (isParamAdjusted) contentDescription = resetParamCd
                            }
                            .testTag("video_edit_value_readout")
                    )
                }
            }

            // Precision live slider
            Slider(
                value = sliderDragPreview,
                onValueChange = { raw ->
                    val snapped = if (selectedParam.isBipolar && abs(raw) < 0.03f) 0f else raw
                    val nowZero = snapped == 0f
                    if (nowZero && !lastSnappedZero) {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    }
                    lastSnappedZero = nowZero
                    sliderDragPreview = snapped
                    onParamChange(selectedParam, snapped)
                },
                valueRange = selectedParam.min..selectedParam.max,
                colors = SliderDefaults.colors(
                    thumbColor = PrimaryWhite,
                    activeTrackColor = AccentOrange,
                    inactiveTrackColor = Color(0x42FFFFFF)
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("video_edit_slider")
            )

            // Horizontally scrollable parameter chips
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                VideoEditParam.entries.forEach { param ->
                    val isSelected = param == selectedParam
                    val hasValue = abs(params.valueOf(param)) > VideoEditParams.EPSILON
                    Box(
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(
                                when {
                                    isSelected -> AccentOrange.copy(alpha = 0.26f)
                                    hasValue -> Color(0x34FFFFFF)
                                    else -> Color(0x1EFFFFFF)
                                }
                            )
                            .border(
                                width = if (isSelected) 1.1.dp else 0.7.dp,
                                color = when {
                                    isSelected -> AccentOrange
                                    hasValue -> AccentOrange.copy(alpha = 0.55f)
                                    else -> Color(0x2EFFFFFF)
                                },
                                shape = RoundedCornerShape(14.dp)
                            )
                            .clickable {
                                selectedParam = param
                            }
                            .padding(horizontal = 13.dp, vertical = 8.dp)
                            .testTag("video_edit_chip_${param.id}"),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Text(
                                text = videoEditParamLabel(param),
                                fontFamily = InterFontFamily,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                fontSize = 11.5.sp,
                                color = if (isSelected) AccentOrange else PrimaryWhite,
                                maxLines = 1,
                                softWrap = false
                            )
                            if (hasValue) {
                                Text(
                                    text = params.formatValue(param),
                                    fontFamily = InterFontFamily,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 10.sp,
                                    color = AccentOrange,
                                    maxLines = 1,
                                    softWrap = false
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
private fun videoEditParamLabel(param: VideoEditParam): String = when (param) {
    VideoEditParam.CONTRAST -> stringResource(R.string.video_edit_param_contrast)
    VideoEditParam.SHADOW_CONTRAST -> stringResource(R.string.video_edit_param_shadow_contrast)
    VideoEditParam.TONALITY -> stringResource(R.string.video_edit_param_tonality)
    VideoEditParam.SHADOWS -> stringResource(R.string.video_edit_param_shadows)
    VideoEditParam.SHARPNESS -> stringResource(R.string.video_edit_param_sharpness)
    VideoEditParam.HIGHLIGHTS -> stringResource(R.string.video_edit_param_highlights)
    VideoEditParam.SATURATION -> stringResource(R.string.video_edit_param_saturation)
    VideoEditParam.WARMTH -> stringResource(R.string.video_edit_param_warmth)
}
