package com.example.ui.theme

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp

/**
 * Shared flagship camera motion language — crisp, physically damped springs and
 * deceleration curves tuned for 60/90/120 Hz displays with zero sluggish wobble.
 */
object CameraMotion {
    val DecelEasing = CubicBezierEasing(0.20f, 0.0f, 0.0f, 1.0f)
    val StandardEasing = CubicBezierEasing(0.22f, 0.61f, 0.36f, 1.0f)
    val AccelEasing = CubicBezierEasing(0.40f, 0.0f, 1.0f, 1.0f)

    const val QuickFadeMs = 130
    const val StandardFadeMs = 190
    const val ScreenTransitionMs = 260
    const val ExitTransitionMs = 190

    fun <T> snappySpring() = spring<T>(
        dampingRatio = 0.86f,
        stiffness = Spring.StiffnessMedium
    )

    fun <T> crispSpring() = spring<T>(
        dampingRatio = 0.90f,
        stiffness = 620f
    )

    fun <T> layoutSpring() = spring<T>(
        dampingRatio = 0.92f,
        stiffness = 480f
    )

    fun <T> subtleBounceSpring() = spring<T>(
        dampingRatio = 0.72f,
        stiffness = 560f
    )

    fun dpLayoutSpring() = spring<Dp>(
        dampingRatio = 0.92f,
        stiffness = 480f
    )

    fun <T> enterTween(durationMs: Int = StandardFadeMs) = tween<T>(
        durationMillis = durationMs,
        easing = DecelEasing
    )

    fun <T> exitTween(durationMs: Int = QuickFadeMs) = tween<T>(
        durationMillis = durationMs,
        easing = AccelEasing
    )
}

/**
 * Subtle flagship tactile scale feedback driven solely by [interactionSource] so it
 * adds zero gesture interception and never affects touch targets or test tags.
 */
fun Modifier.pressScale(
    interactionSource: MutableInteractionSource,
    pressedScale: Float = 0.92f,
    enabled: Boolean = true
): Modifier = composed {
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (enabled && pressed) pressedScale else 1f,
        animationSpec = if (pressed) {
            spring(dampingRatio = 0.85f, stiffness = 950f)
        } else {
            spring(dampingRatio = 0.72f, stiffness = 620f)
        },
        label = "press_scale"
    )
    graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}
