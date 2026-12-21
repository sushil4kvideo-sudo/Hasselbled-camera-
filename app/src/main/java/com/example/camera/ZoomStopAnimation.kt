package com.example.camera

import androidx.compose.animation.core.CubicBezierEasing
import kotlin.math.exp
import kotlin.math.ln

/** Camera Pro-style zoom-stop motion: 300 ms with a smooth cubic-bezier and log-space zoom. */
internal const val ZoomStopAnimationDurationMillis = 300
internal val ZoomStopAnimationEasing = CubicBezierEasing(0.4f, 0f, 0.6f, 1f)

internal fun interpolateZoomRatio(startZoom: Float, targetZoom: Float, progress: Float): Float {
    require(startZoom.isFinite() && startZoom > 0f) { "startZoom must be finite and positive" }
    require(targetZoom.isFinite() && targetZoom > 0f) { "targetZoom must be finite and positive" }

    val fraction = progress.coerceIn(0f, 1f).toDouble()
    val startLog = ln(startZoom.toDouble())
    val targetLog = ln(targetZoom.toDouble())
    return exp(startLog + (targetLog - startLog) * fraction).toFloat()
}

/**
 * Converts the current system-equivalent magnification to the target sensor's local
 * zoom ratio so a lens handoff begins at the same field of view instead of jumping.
 *
 * Examples: 2x tele -> 1x main starts the main sensor at 2x; 1x main -> 0.6x
 * ultra-wide starts the ultra-wide sensor at 1 / 0.6 = 1.667x.
 */
internal fun lensHandoffStartZoom(
    currentEquivalentZoom: Float,
    targetLensEquivalent: Float,
    minLocalZoom: Float = 1.0f,
    maxLocalZoom: Float = 30.0f
): Float {
    require(currentEquivalentZoom.isFinite() && currentEquivalentZoom > 0f) {
        "currentEquivalentZoom must be finite and positive"
    }
    require(targetLensEquivalent.isFinite() && targetLensEquivalent > 0f) {
        "targetLensEquivalent must be finite and positive"
    }
    val safeMin = minLocalZoom.takeIf { it.isFinite() && it > 0f } ?: 1.0f
    val safeMax = maxLocalZoom.takeIf { it.isFinite() && it >= safeMin } ?: safeMin
    return (currentEquivalentZoom / targetLensEquivalent).coerceIn(safeMin, safeMax)
}
