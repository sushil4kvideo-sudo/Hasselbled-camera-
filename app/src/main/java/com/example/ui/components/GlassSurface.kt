package com.example.ui.components

import android.graphics.Bitmap
import android.os.Build
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import androidx.camera.view.PreviewView
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.util.lerp
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.requiredSize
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
    var directTextureView: TextureView? = null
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
        val tv = directTextureView ?: findTextureView(previewView) ?: return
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
    baseColor: Color = Color(0xB826282C),
    backdropAlpha: Float = 0.92f,
    sheenAlpha: Float = 1.0f,
    content: @Composable BoxScope.() -> Unit
) {
    var panelBounds by remember { mutableStateOf(Rect.Zero) }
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

    val specularSheen = remember(sheenAlpha) {
        Brush.verticalGradient(
            0.0f to Color(0x28FFFFFF).copy(alpha = 0.16f * sheenAlpha),
            0.18f to Color(0x0AFFFFFF).copy(alpha = 0.04f * sheenAlpha),
            0.65f to Color.Transparent,
            1.0f to Color(0x14000000).copy(alpha = 0.08f * sheenAlpha)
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
            // Optical base matching requested panel translucency
            drawRect(color = baseColor)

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
                            alpha = backdropAlpha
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
        if (sheenAlpha > 0.01f) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(specularSheen)
            )
        }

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

/**
 * Single continuous liquid-glass morph surface that expands seamlessly from any pill's exact
 * screen Rect into the full expanded menu Rect (and shrinks right back into the pill on close)
 * with zero pop, flicker, or break in between.
 */
@Composable
fun MorphingGlassOverlay(
    expanded: Boolean,
    sourceRectInRoot: Rect,
    backdropState: LiveBackdropState,
    containerOriginInRoot: Offset,
    targetAlignment: Alignment,
    targetModifier: Modifier = Modifier,
    sourceCornerRadius: Dp = 24.dp,
    targetCornerRadius: Dp = 32.dp,
    topTint: Color = GlassTintTopLight,
    midTint: Color = GlassTintMidDark,
    bottomTint: Color = GlassTintBottomDeep,
    sourceTint: Color? = null,
    shadowElevation: Dp = 20.dp,
    modifier: Modifier = Modifier,
    collapsedContent: @Composable (BoxScope.() -> Unit)? = null,
    expandedContent: @Composable BoxScope.() -> Unit
) {
    val progress by animateFloatAsState(
        targetValue = if (expanded) 1f else 0f,
        animationSpec = spring(
            dampingRatio = 0.86f,
            stiffness = 380f
        ),
        label = "glass_morph_progress"
    )

    if (!expanded && progress < 0.005f) return

    val density = LocalDensity.current
    var targetRectInRoot by remember { mutableStateOf(Rect.Zero) }

    Box(modifier = modifier) {
        // Hidden measurement ghost keeps target layout size exact & non-reflowing during morph
        Box(
            modifier = Modifier
                .align(targetAlignment)
                .then(targetModifier)
                .onGloballyPositioned { coords ->
                    val pos = coords.positionInRoot()
                    val size = Size(coords.size.width.toFloat(), coords.size.height.toFloat())
                    if (size.width > 1f && size.height > 1f) {
                        targetRectInRoot = Rect(pos, size)
                    }
                }
                .graphicsLayer { alpha = 0f }
        ) {
            expandedContent()
        }

        if (targetRectInRoot.width > 1f && targetRectInRoot.height > 1f) {
            val effectiveSource = if (sourceRectInRoot.width > 1f && sourceRectInRoot.height > 1f) {
                sourceRectInRoot
            } else {
                // Graceful fallback: centered collapsed pill along the bottom/top edge of target
                val fallbackW = (targetRectInRoot.width * 0.28f).coerceAtLeast(80f)
                val fallbackH = (targetRectInRoot.height * 0.22f).coerceAtLeast(48f)
                val fx = targetRectInRoot.center.x - fallbackW / 2f
                val fy = targetRectInRoot.bottom - fallbackH
                Rect(Offset(fx, fy), Size(fallbackW, fallbackH))
            }

            val p = progress.coerceIn(0f, 1f)
            val rawLeft = lerp(effectiveSource.left, targetRectInRoot.left, p) - containerOriginInRoot.x
            val rawTop = lerp(effectiveSource.top, targetRectInRoot.top, p) - containerOriginInRoot.y
            val rawW = lerp(effectiveSource.width, targetRectInRoot.width, p).coerceAtLeast(1f)
            val rawH = lerp(effectiveSource.height, targetRectInRoot.height, p).coerceAtLeast(1f)

            val cornerDp = lerp(sourceCornerRadius, targetCornerRadius, p)
            val shape = RoundedCornerShape(cornerDp)

            val widthDp = with(density) { rawW.toDp() }
            val heightDp = with(density) { rawH.toDp() }
            val targetWidthDp = with(density) { targetRectInRoot.width.toDp() }
            val targetHeightDp = with(density) { targetRectInRoot.height.toDp() }

            val contentAlpha = ((p - 0.16f) / 0.50f).coerceIn(0f, 1f)
            val contentScale = lerp(0.92f, 1f, p)
            val pillAlpha = (1f - p * 3.4f).coerceIn(0f, 1f)
            val sourceBlend = (1f - p * 2.1f).coerceIn(0f, 1f)

            val morphedTopTint = if (sourceTint != null) androidx.compose.ui.graphics.lerp(topTint, sourceTint, sourceBlend) else topTint
            val morphedMidTint = if (sourceTint != null) androidx.compose.ui.graphics.lerp(midTint, sourceTint, sourceBlend) else midTint
            val morphedBottomTint = if (sourceTint != null) androidx.compose.ui.graphics.lerp(bottomTint, sourceTint, sourceBlend) else bottomTint

            FrostedGlassPanel(
                shape = shape,
                backdropState = backdropState,
                topTint = morphedTopTint,
                midTint = morphedMidTint,
                bottomTint = morphedBottomTint,
                shadowElevation = shadowElevation * p,
                modifier = Modifier
                    .offset { IntOffset(rawLeft.roundToInt(), rawTop.roundToInt()) }
                    .size(widthDp, heightDp)
                    .graphicsLayer {
                        // Subtle opacity ramp only at the very tail of collapse so pill swaps seamlessly
                        alpha = if (expanded) 1f else (p * 5f).coerceIn(0f, 1f)
                    }
            ) {
                // Expanded content stays pinned at its full measured dimensions and clips cleanly inside morphing glass
                Box(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .requiredSize(targetWidthDp, targetHeightDp)
                        .graphicsLayer {
                            alpha = contentAlpha
                            scaleX = contentScale
                            scaleY = contentScale
                        }
                ) {
                    expandedContent()
                }

                // Optional collapsed pill label/icon smoothly dissolves out at start of morph
                if (collapsedContent != null && pillAlpha > 0.01f) {
                    Box(
                        modifier = Modifier
                            .matchParentSize()
                            .graphicsLayer { alpha = pillAlpha },
                        contentAlignment = Alignment.Center
                    ) {
                        collapsedContent()
                    }
                }
            }
        }
    }
}

