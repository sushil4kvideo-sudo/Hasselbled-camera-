package com.example.ui.components

import android.view.TextureView
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PictureInPictureAlt
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.camera.ZoomStopAnimationDurationMillis
import com.example.camera.ZoomStopAnimationEasing
import com.example.ui.theme.AccentOrange
import com.example.ui.theme.InterFontFamily
import com.example.ui.theme.PrimaryWhite

/**
 * Full-screen live dual-camera preview container for Special Video mode.
 *
 * Hosts both the 1× main TextureView and 0.5× ultra-wide TextureView simultaneously
 * so switching lenses during preview OR recording happens with zero session rebuild
 * and smooth Camera Pro-style zoom transition easing. Includes a PiP show/hide toggle
 * matching Camera Pro's `spatialVideoShowUltraWidePreview`.
 */
@Composable
fun SpecialVideoPreviewLayer(
    mainTextureView: TextureView,
    wideTextureView: TextureView,
    activeLensZoom: Float,
    showUltraWidePip: Boolean,
    isFinalizing: Boolean,
    statusMessage: String?,
    onToggleMainWide: () -> Unit,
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

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            .testTag("special_video_preview_layer"),
    ) {
        // Main 1x TextureView (scaled smoothly when viewing 3.5x virtual telephoto; sensor stream stays 1x)
        AndroidView(
            factory = {
                (mainTextureView.parent as? android.view.ViewGroup)?.removeView(mainTextureView)
                mainTextureView
            },
            modifier = Modifier
                .fillMaxSize()
                .alpha(if (showWideFullScreen) 0f else 1f)
                .graphicsLayer(
                    scaleX = if (!showWideFullScreen) animatedScale else 1f,
                    scaleY = if (!showWideFullScreen) animatedScale else 1f,
                ),
        )

        // Ultra-wide 0.5x TextureView (full screen when active, PiP thumbnail when visible, 1dp hidden otherwise to keep SurfaceTexture alive)
        AndroidView(
            factory = {
                (wideTextureView.parent as? android.view.ViewGroup)?.removeView(wideTextureView)
                wideTextureView
            },
            modifier = when {
                showWideFullScreen -> Modifier.fillMaxSize()
                showUltraWidePip -> Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 112.dp, end = 16.dp)
                    .size(width = 86.dp, height = 114.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .border(1.25.dp, Color.White.copy(alpha = 0.55f), RoundedCornerShape(12.dp))
                    .clickable(onClick = onToggleMainWide)
                    .testTag("special_video_pip_preview")
                else -> Modifier
                    .align(Alignment.TopEnd)
                    .size(1.dp)
                    .alpha(0f)
            },
        )

        // Status chip
        if (!statusMessage.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 112.dp)
                    .clip(CircleShape)
                    .background(Color(0xCC121216))
                    .border(0.75.dp, AccentOrange.copy(alpha = 0.5f), CircleShape)
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Text(
                    text = statusMessage,
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.Medium,
                    fontSize = 11.sp,
                    color = AccentOrange,
                )
            }
        }

        // Finalizing multi-track mux overlay
        if (isFinalizing) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.55f)),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    CircularProgressIndicator(color = AccentOrange)
                    Text(
                        text = "Muxing Special Video tracks…",
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp,
                        color = PrimaryWhite,
                    )
                }
            }
        }
    }
}

/**
 * Compact frosted lens-angle switcher strip for Special Video mode (0.5× / 1× / optional 3.5×)
 * plus Camera Pro-style 0.5× PiP visibility toggle.
 */
@Composable
fun SpecialVideoLensSwitcher(
    activeLensZoom: Float,
    virtualTelephotoEnabled: Boolean,
    showUltraWidePip: Boolean,
    onSelectLensZoom: (Float) -> Unit,
    onToggleUltraWidePip: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(Color(0xCC141418))
            .border(0.75.dp, Color.White.copy(alpha = 0.16f), CircleShape)
            .padding(horizontal = 6.dp, vertical = 4.dp)
            .testTag("special_video_lens_switcher"),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SpecialAngleChip("0.5×", activeLensZoom < 0.9f) { onSelectLensZoom(0.5f) }
        SpecialAngleChip("1×", activeLensZoom in 0.9f..2.5f) { onSelectLensZoom(1.0f) }
        if (virtualTelephotoEnabled) {
            SpecialAngleChip("3.5×", activeLensZoom >= 3.0f) { onSelectLensZoom(3.5f) }
        }
        Box(
            modifier = Modifier
                .clip(CircleShape)
                .background(if (showUltraWidePip) Color.White.copy(alpha = 0.16f) else Color.Transparent)
                .clickable(onClick = onToggleUltraWidePip)
                .padding(horizontal = 9.dp, vertical = 7.dp)
                .testTag("special_video_pip_toggle"),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Filled.PictureInPictureAlt,
                contentDescription = if (showUltraWidePip) "Hide 0.5x preview" else "Show 0.5x preview",
                tint = if (showUltraWidePip) AccentOrange else PrimaryWhite.copy(alpha = 0.7f),
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

@Composable
private fun SpecialAngleChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(if (selected) AccentOrange else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 13.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontFamily = InterFontFamily,
            fontWeight = FontWeight.Bold,
            fontSize = 12.sp,
            color = if (selected) Color.Black else PrimaryWhite,
        )
    }
}
