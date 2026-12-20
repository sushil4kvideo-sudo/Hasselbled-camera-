package com.example.ui.components

import android.graphics.Bitmap
import android.os.Build
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.example.ui.theme.GlassBorderBottom
import com.example.ui.theme.GlassBorderHighlight
import com.example.ui.theme.GlassBorderMid
import com.example.ui.theme.GlassPanelShadow
import com.example.ui.theme.GlassTintBottomDeep
import com.example.ui.theme.GlassTintMidDark
import com.example.ui.theme.GlassTintTopLight
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * Holds a live downsampled blurred snapshot of the CameraX PreviewView
 * so floating frosted glass panels reflect and blur the actual live camera feed
 * directly behind their screen coordinates.
 */
@Stable
class LiveBackdropState {
    var previewView: PreviewView? = null
    var previewBoundsInRoot by mutableStateOf(Rect.Zero)
    var blurredFrame by mutableStateOf<Bitmap?>(null)
    var frameVersion by mutableStateOf(0)

    private fun findTextureView(view: View?): TextureView? {
        if (view is TextureView) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                val found = findTextureView(view.getChildAt(i))
                if (found != null) return found
            }
        }
        return null
    }

    suspend fun captureAndBlurFrame() {
        val pv = previewView ?: return
        val tv = findTextureView(pv) ?: return
        if (!tv.isAvailable || tv.width <= 0 || tv.height <= 0) return

        // Downsample strongly (~1/9 scale) for real-time GPU/CPU-friendly optical blur
        val targetW = (tv.width / 8).coerceIn(96, 160)
        val targetH = (tv.height / 8).coerceIn(120, 220)
        val raw = try {
            tv.getBitmap(targetW, targetH)
        } catch (_: Throwable) {
            null
        } ?: return

        val processed = withContext(Dispatchers.Default) {
            // Multi-pass separable box blur produces silky Gaussian-like optical bokeh
            // directly on the tiny live frame with sub-millisecond cost on every Android API level.
            fastBoxBlur(raw, radius = 6, passes = 3)
        }
        blurredFrame = processed
        frameVersion++
    }
}

/**
 * Polls the live PreviewView frame ONLY while at least one frosted glass panel is open.
 * Zero GPU/CPU overhead when panels are closed.
 */
@Composable
fun LiveBackdropUpdater(
    backdropState: LiveBackdropState,
    active: Boolean,
    fps: Int = 18
) {
    LaunchedEffect(backdropState, active, fps) {
        if (!active) return@LaunchedEffect
        val intervalMs = (1000L / fps.coerceIn(6, 30))
        while (isActive) {
            backdropState.captureAndBlurFrame()
            delay(intervalMs)
        }
    }
}

/**
 * Real-time dynamic frosted glass panel with:
 * 1. Live blurred camera backdrop aligned to exact window coordinates
 * 2. Optical smoked glass gradient tint
 * 3. Specular top-to-bottom hairline border highlight
 * 4. Optional soft bottom fade into pure black (used by MORE & Quick Settings sheets)
 */
@Composable
fun FrostedGlassPanel(
    shape: Shape,
    backdropState: LiveBackdropState,
    modifier: Modifier = Modifier,
    topTint: Color = GlassTintTopLight,
    midTint: Color = GlassTintMidDark,
    bottomTint: Color = GlassTintBottomDeep,
    borderTopColor: Color = GlassBorderHighlight,
    borderBottomColor: Color = GlassBorderBottom,
    borderWidth: Dp = 0.85.dp,
    shadowElevation: Dp = 14.dp,
    darkOpacityBoost: Float = 1.0f,
    content: @Composable BoxScope.() -> Unit
) {
    var panelBounds by mutableStateOf(Rect.Zero)
    val frame = backdropState.blurredFrame
    val previewBounds = backdropState.previewBoundsInRoot

    val borderBrush = remember(borderTopColor, borderBottomColor) {
        Brush.verticalGradient(
            0.0f to borderTopColor,
            0.35f to GlassBorderMid,
            1.0f to borderBottomColor
        )
    }

    val tintBrush = remember(topTint, midTint, bottomTint, darkOpacityBoost) {
        Brush.verticalGradient(
            0.0f to topTint.copy(alpha = (topTint.alpha * darkOpacityBoost).coerceIn(0f, 1f)),
            0.48f to midTint.copy(alpha = (midTint.alpha * darkOpacityBoost).coerceIn(0f, 1f)),
            1.0f to bottomTint.copy(alpha = (bottomTint.alpha * darkOpacityBoost).coerceIn(0f, 1f))
        )
    }

    val specularSheen = remember {
        Brush.verticalGradient(
            0.0f to Color(0x28FFFFFF),
            0.18f to Color(0x0AFFFFFF),
            0.65f to Color.Transparent,
            1.0f to Color(0x14000000)
        )
    }

    Box(
        modifier = modifier
            .shadow(
                elevation = shadowElevation,
                shape = shape,
                ambientColor = GlassPanelShadow,
                spotColor = GlassPanelShadow
            )
            .clip(shape)
            .onGloballyPositioned { coords: LayoutCoordinates ->
                val pos = coords.positionInRoot()
                panelBounds = Rect(
                    offset = pos,
                    size = Size(coords.size.width.toFloat(), coords.size.height.toFloat())
                )
            }
    ) {
        // Layer 1: Real-time live camera blurred backdrop aligned accurately to screen coordinates
        Canvas(modifier = Modifier.matchParentSize()) {
            // Solid dark optical base so panels look authentic even before first camera frame arrives
            drawRect(color = Color(0xB826282C))

            if (frame != null && previewBounds.width > 1f && previewBounds.height > 1f && panelBounds.width > 1f) {
                val img = frame.asImageBitmap()
                val offsetX = previewBounds.left - panelBounds.left
                val offsetY = previewBounds.top - panelBounds.top
                clipRect {
                    translate(left = offsetX, top = offsetY) {
                        drawImage(
                            image = img,
                            dstOffset = IntOffset.Zero,
                            dstSize = IntSize(
                                previewBounds.width.roundToInt(),
                                previewBounds.height.roundToInt()
                            ),
                            alpha = 0.92f
                        )
                    }
                }
            }
        }

        // Layer 2: Smoked translucent glass tint gradient
        Box(
            modifier = Modifier
                .matchParentSize()
                .background(tintBrush)
        )

        // Layer 3: Subtle optical sheen on top curved surface
        Box(
            modifier = Modifier
                .matchParentSize()
                .background(specularSheen)
        )

        // Layer 4: Panel content
        content()

        // Layer 5: Specular thin glass border rim
        Box(
            modifier = Modifier
                .matchParentSize()
                .border(width = borderWidth, brush = borderBrush, shape = shape)
        )
    }
}

/**
 * Fast multi-pass separable box blur approximating a true Gaussian blur on a small live frame.
 * Avoids heavy RenderScript/allocation overhead while working reliably on API 24-37.
 */
private fun fastBoxBlur(source: Bitmap, radius: Int, passes: Int): Bitmap {
    val w = source.width
    val h = source.height
    if (w <= 2 || h <= 2 || radius < 1) return source

    val pixels = IntArray(w * h)
    val temp = IntArray(w * h)
    source.getPixels(pixels, 0, w, 0, 0, w, h)

    repeat(passes) {
        horizontalBlur(pixels, temp, w, h, radius)
        verticalBlur(temp, pixels, w, h, radius)
    }

    // Subtle frosted desaturation & luminance balance for authentic dark glass optical response
    for (i in pixels.indices) {
        val c = pixels[i]
        val r = (c shr 16) and 0xFF
        val g = (c shr 8) and 0xFF
        val b = c and 0xFF
        val luma = (r * 77 + g * 150 + b * 29) shr 8
        val nr = ((r * 72 + luma * 28) / 100).coerceIn(0, 255)
        val ng = ((g * 72 + luma * 28) / 100).coerceIn(0, 255)
        val nb = ((b * 72 + luma * 28) / 100).coerceIn(0, 255)
        pixels[i] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
    }

    val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    out.setPixels(pixels, 0, w, 0, 0, w, h)
    return out
}

private fun horizontalBlur(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int) {
    val window = r * 2 + 1
    for (y in 0 until h) {
        val row = y * w
        var sumR = 0
        var sumG = 0
        var sumB = 0
        for (i in -r..r) {
            val c = src[row + i.coerceIn(0, w - 1)]
            sumR += (c shr 16) and 0xFF
            sumG += (c shr 8) and 0xFF
            sumB += c and 0xFF
        }
        for (x in 0 until w) {
            dst[row + x] = (0xFF shl 24) or
                ((sumR / window) shl 16) or
                ((sumG / window) shl 8) or
                (sumB / window)

            val remove = src[row + (x - r).coerceIn(0, w - 1)]
            val add = src[row + (x + r + 1).coerceIn(0, w - 1)]
            sumR += ((add shr 16) and 0xFF) - ((remove shr 16) and 0xFF)
            sumG += ((add shr 8) and 0xFF) - ((remove shr 8) and 0xFF)
            sumB += (add and 0xFF) - (remove and 0xFF)
        }
    }
}

private fun verticalBlur(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int) {
    val window = r * 2 + 1
    for (x in 0 until w) {
        var sumR = 0
        var sumG = 0
        var sumB = 0
        for (i in -r..r) {
            val c = src[i.coerceIn(0, h - 1) * w + x]
            sumR += (c shr 16) and 0xFF
            sumG += (c shr 8) and 0xFF
            sumB += c and 0xFF
        }
        for (y in 0 until h) {
            dst[y * w + x] = (0xFF shl 24) or
                ((sumR / window) shl 16) or
                ((sumG / window) shl 8) or
                (sumB / window)

            val remove = src[(y - r).coerceIn(0, h - 1) * w + x]
            val add = src[(y + r + 1).coerceIn(0, h - 1) * w + x]
            sumR += ((add shr 16) and 0xFF) - ((remove shr 16) and 0xFF)
            sumG += ((add shr 8) and 0xFF) - ((remove shr 8) and 0xFF)
            sumB += (add and 0xFF) - (remove and 0xFF)
        }
    }
}

/**
 * Convenience helper for checking if API 31+ RenderEffect is available on the device.
 */
fun isHardwareRenderEffectSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
