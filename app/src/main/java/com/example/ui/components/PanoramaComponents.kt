package com.example.ui.components

import android.graphics.Bitmap
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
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
import com.example.ui.theme.InterFontFamily
import com.example.ui.theme.PrimaryWhite
import kotlinx.coroutines.delay

/**
 * Pixel-accurate Panorama guide band matching reference screenshot:
 * - Full-width translucent dark horizontal band (~104.dp tall) positioned at upper-middle viewfinder.
 * - Live miniature strip preview anchored to the starting edge (left when panning right,
 *   right when panning left), showing captured panorama frame or live downsampled PreviewView frame.
 * - Bold solid white directional arrow inside a >=48.dp tap target; tapping flips direction.
 * - Crisp horizontal white dashed guide line extending to the opposite edge.
 * - Rounded translucent hint pill directly below the band.
 */
@Composable
fun PanoramaGuideOverlay(
    panRight: Boolean,
    capturedCount: Int,
    capturedPreview: Bitmap?,
    previewView: PreviewView,
    isActive: Boolean,
    onToggleDirection: () -> Unit,
    modifier: Modifier = Modifier
) {
    val haptics = LocalHapticFeedback.current
    val directionCd = stringResource(R.string.cd_pano_direction)
    var liveThumb by remember { mutableStateOf<Bitmap?>(null) }

    // Sample a lightweight miniature preview strip while in Pano mode before the first frame is captured.
    LaunchedEffect(isActive, capturedCount) {
        if (!isActive || capturedCount > 0) {
            liveThumb = null
            return@LaunchedEffect
        }
        while (true) {
            val sampled = runCatching {
                val srcW = previewView.width
                val srcH = previewView.height
                if (srcW <= 0 || srcH <= 0) return@runCatching null
                val targetW = 148
                val targetH = (targetW * (srcH.toFloat() / srcW)).toInt().coerceIn(80, 320)
                val tv = (0 until previewView.childCount)
                    .asSequence()
                    .mapNotNull { previewView.getChildAt(it) as? android.view.TextureView }
                    .firstOrNull { it.isAvailable }
                if (tv != null) {
                    tv.getBitmap(targetW, targetH)
                } else {
                    val bmp = previewView.bitmap ?: return@runCatching null
                    val scaled = Bitmap.createScaledBitmap(bmp, targetW, targetH, true)
                    if (scaled !== bmp) bmp.recycle()
                    scaled
                }
            }.getOrNull()
            if (sampled != null) {
                val previous = liveThumb
                liveThumb = sampled
                if (previous != null && previous !== sampled && !previous.isRecycled) {
                    previewView.post {
                        if (liveThumb !== previous && !previous.isRecycled) previous.recycle()
                    }
                }
            }
            delay(110L)
        }
    }

    val stripBitmap = capturedPreview?.takeIf { !it.isRecycled } ?: liveThumb?.takeIf { !it.isRecycled }
    val hintText = when {
        capturedCount <= 0 -> stringResource(R.string.pano_hint_tap_arrow)
        panRight -> stringResource(R.string.pano_hint_pan_right, capturedCount)
        else -> stringResource(R.string.pano_hint_pan_left, capturedCount)
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val topOffset = maxHeight * 0.305f
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .offset(y = topOffset),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Full-width horizontal dark translucent guide band
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(104.dp)
                    .background(Color(0x66000000))
                    .testTag("pano_guide_band")
            ) {
                // Dashed horizontal line + start-edge miniature strip + bold white arrow
                Row(
                    modifier = Modifier.fillMaxSize(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (panRight) {
                        PanoPreviewStrip(
                            bitmap = stripBitmap,
                            modifier = Modifier
                                .width(76.dp)
                                .fillMaxHeight()
                        )
                        DashedGuideLineSegment(
                            modifier = Modifier
                                .width(10.dp)
                                .fillMaxHeight()
                        )
                        PanoDirectionArrowButton(
                            pointRight = true,
                            enabled = capturedCount == 0,
                            contentDescription = directionCd,
                            onClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onToggleDirection()
                            }
                        )
                        DashedGuideLineSegment(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                        )
                    } else {
                        DashedGuideLineSegment(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                        )
                        PanoDirectionArrowButton(
                            pointRight = false,
                            enabled = capturedCount == 0,
                            contentDescription = directionCd,
                            onClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onToggleDirection()
                            }
                        )
                        DashedGuideLineSegment(
                            modifier = Modifier
                                .width(10.dp)
                                .fillMaxHeight()
                        )
                        PanoPreviewStrip(
                            bitmap = stripBitmap,
                            modifier = Modifier
                                .width(76.dp)
                                .fillMaxHeight()
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Translucent rounded hint pill right below the band
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0x66303032))
                    .padding(horizontal = 14.dp, vertical = 7.dp)
                    .testTag("pano_hint_pill")
            ) {
                Text(
                    text = hintText,
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.Normal,
                    fontSize = 14.sp,
                    color = PrimaryWhite,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun PanoPreviewStrip(
    bitmap: Bitmap?,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .background(Color(0x55101012)),
        contentAlignment = Alignment.Center
    ) {
        if (bitmap != null && !bitmap.isRecycled) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}

@Composable
private fun DashedGuideLineSegment(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val y = size.height / 2f
        val dash = 7.dp.toPx()
        val gap = 6.dp.toPx()
        drawLine(
            color = Color(0xE8FFFFFF),
            start = Offset(0f, y),
            end = Offset(size.width, y),
            strokeWidth = 1.6.dp.toPx(),
            cap = StrokeCap.Butt,
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(dash, gap), 0f)
        )
    }
}

@Composable
private fun PanoDirectionArrowButton(
    pointRight: Boolean,
    enabled: Boolean,
    contentDescription: String,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .size(width = 58.dp, height = 72.dp)
            .clickable(
                enabled = enabled,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            )
            .semantics { this.contentDescription = contentDescription }
            .testTag("pano_direction_arrow"),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.size(width = 50.dp, height = 46.dp)) {
            val w = size.width
            val h = size.height
            val shaftTop = h * 0.30f
            val shaftBot = h * 0.70f
            val headX = if (pointRight) w * 0.50f else w * 0.50f
            val path = Path().apply {
                if (pointRight) {
                    moveTo(2f, shaftTop)
                    lineTo(headX, shaftTop)
                    lineTo(headX, 2f)
                    lineTo(w - 2f, h / 2f)
                    lineTo(headX, h - 2f)
                    lineTo(headX, shaftBot)
                    lineTo(2f, shaftBot)
                    close()
                } else {
                    moveTo(w - 2f, shaftTop)
                    lineTo(headX, shaftTop)
                    lineTo(headX, 2f)
                    lineTo(2f, h / 2f)
                    lineTo(headX, h - 2f)
                    lineTo(headX, shaftBot)
                    lineTo(w - 2f, shaftBot)
                    close()
                }
            }
            drawPath(
                path = path,
                color = if (enabled) PrimaryWhite else PrimaryWhite.copy(alpha = 0.72f)
            )
        }
    }
}
