package com.example.camera

import androidx.compose.animation.core.Easing
import kotlin.math.exp
import kotlin.math.ln

/** Oppo photo-mode duration, shared identically by Photo, Video, Cinema and every resolution. */
internal const val ZoomStopAnimationDurationMillis = 400

/** Oppo's cubic zoom easing shared by Compose zoom stops and frame-driven lens transitions. */
internal val ZoomStopAnimationEasing = Easing { progress ->
    evaluateOppoZoomTransitionProgress(progress)
}

internal fun evaluateOppoZoomTransitionProgress(progress: Float): Float {
    val t = progress.coerceIn(0f, 1f)
    return (0.45f * t + 2.10f * t * t - 1.55f * t * t * t).coerceIn(0f, 1f)
}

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

/**
 * Computes the strict maximum local zoom ratio allowed on a standalone/physical Ultra-Wide sensor
 * so its framing NEVER exceeds the main wide lens's 1.0x field of view (e.g. 1.0 / 0.7 = 1.4286x
 * for a 0.7x ultra-wide, 1.0 / 0.6 = 1.6667x for a 0.6x ultra-wide).
 */
internal fun ultraWideMaxLocalZoom(
    ultraWideEquivalent: Float,
    hardwareMaxZoom: Float = 10.0f,
    mainEquivalent: Float = 1.0f
): Float {
    val safeUwEq = ultraWideEquivalent.takeIf { it.isFinite() && it > 0.05f } ?: 0.7f
    val safeMainEq = mainEquivalent.takeIf { it.isFinite() && it > 0f } ?: 1.0f
    val safeHwMax = hardwareMaxZoom.takeIf { it.isFinite() && it >= 1.0f } ?: 1.0f
    val equivalenceCap = (safeMainEq / safeUwEq).coerceAtLeast(1.0f)
    return minOf(equivalenceCap, safeHwMax).coerceAtLeast(1.0f)
}

