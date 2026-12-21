package com.example.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoMode
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.ui.theme.AccentOrange
import com.example.ui.theme.InterFontFamily
import com.example.ui.theme.JakartaFontFamily
import com.example.ui.theme.MutedGrey
import com.example.ui.theme.PrimaryWhite
import com.example.ui.theme.ToggleOffTrack
import java.util.Locale
import kotlin.math.abs

/**
 * Small, unobtrusive AI Auto Exposure viewfinder button shown only in Video mode when
 * the experimental AI Auto Exposure feature is enabled. Maintains a full 48.dp touch target
 * while drawing a compact 34.dp translucent badge so it never blocks preview framing.
 */
@Composable
fun AiExposureViewfinderButton(
    isCorrectionActive: Boolean,
    isLearnedMatch: Boolean,
    isTeachingActive: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cd = stringResource(R.string.cd_ai_auto_exposure_teach)
    val highlighted = isTeachingActive || isLearnedMatch || isCorrectionActive

    Box(
        modifier = modifier
            .size(48.dp)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            )
            .semantics { contentDescription = cd }
            .testTag("ai_ae_teach_button"),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(CircleShape)
                .background(
                    when {
                        isTeachingActive -> AccentOrange
                        highlighted -> Color(0xC01C1814)
                        else -> Color(0x88141416)
                    }
                )
                .border(
                    width = 0.9.dp,
                    color = when {
                        isTeachingActive -> AccentOrange
                        isLearnedMatch -> AccentOrange
                        isCorrectionActive -> Color(0xBBFF7E15)
                        else -> Color(0x55FFFFFF)
                    },
                    shape = CircleShape
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Rounded.AutoMode,
                contentDescription = null,
                tint = when {
                    isTeachingActive -> Color.Black
                    highlighted -> AccentOrange
                    else -> PrimaryWhite
                },
                modifier = Modifier.size(17.dp)
            )
        }
    }
}

/**
 * Compact floating teaching card allowing the user to preview and save their preferred
 * exposure for the current lighting condition directly over the live video viewfinder.
 */
@Composable
fun AiExposureTeachingPanel(
    visible: Boolean,
    sceneLabel: String,
    originalEv: Float,
    targetEv: Float,
    minEv: Float,
    maxEv: Float,
    onTargetEvChanged: (Float) -> Unit,
    onSave: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(150)) + scaleIn(initialScale = 0.92f, animationSpec = tween(170)),
        exit = fadeOut(tween(120)) + scaleOut(targetScale = 0.92f, animationSpec = tween(130)),
        modifier = modifier
    ) {
        val delta = targetEv - originalEv
        val safeMax = maxEv.coerceAtLeast(minEv + 0.1f)
        Column(
            modifier = Modifier
                .widthIn(max = 316.dp)
                .fillMaxWidth()
                .clip(RoundedCornerShape(22.dp))
                .background(Color(0xDC141416))
                .border(0.75.dp, Color(0x36FFFFFF), RoundedCornerShape(22.dp))
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .testTag("ai_ae_teaching_panel")
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.ai_ae_teach_title),
                        fontFamily = JakartaFontFamily,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp,
                        color = PrimaryWhite
                    )
                    Text(
                        text = "$sceneLabel · AE ${formatCompactEv(originalEv)}",
                        fontFamily = InterFontFamily,
                        fontSize = 11.5.sp,
                        color = MutedGrey
                    )
                }
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onCancel
                        )
                        .testTag("ai_ae_teach_close"),
                    contentAlignment = Alignment.CenterEnd
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = stringResource(R.string.ai_ae_teach_cancel),
                        tint = MutedGrey,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Target ${formatCompactEv(targetEv)}",
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp,
                    color = AccentOrange
                )
                Text(
                    text = "Bias ${formatCompactEv(delta)}",
                    fontFamily = InterFontFamily,
                    fontSize = 12.sp,
                    color = if (abs(delta) >= 0.05f) PrimaryWhite else MutedGrey
                )
            }

            Spacer(modifier = Modifier.height(2.dp))
            Slider(
                value = targetEv.coerceIn(minEv, safeMax),
                onValueChange = onTargetEvChanged,
                valueRange = minEv..safeMax,
                colors = SliderDefaults.colors(
                    thumbColor = PrimaryWhite,
                    activeTrackColor = AccentOrange,
                    inactiveTrackColor = ToggleOffTrack
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("ai_ae_teach_slider")
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF262629))
                        .clickable(onClick = onCancel)
                        .testTag("ai_ae_teach_cancel"),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.ai_ae_teach_cancel),
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.Medium,
                        fontSize = 13.5.sp,
                        color = PrimaryWhite
                    )
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .clip(CircleShape)
                        .background(AccentOrange)
                        .clickable(onClick = onSave)
                        .testTag("ai_ae_teach_save"),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.ai_ae_teach_save),
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.5.sp,
                        color = Color.Black
                    )
                }
            }
        }
    }
}

private fun formatCompactEv(ev: Float): String {
    val clean = if (abs(ev) < 0.025f) 0f else ev
    return String.format(Locale.US, "%+.1f EV", clean)
}
