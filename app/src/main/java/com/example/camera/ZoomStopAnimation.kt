package com.example.camera

import androidx.compose.animation.core.CubicBezierEasing
import kotlin.math.exp
import kotlin.math.ln

/** Camera Pro / OPPO-style zoom-stop & lens-switch motion: exact 500 ms monotonic ease-out with log-space zoom. */
internal const val ZoomStopAnimationDurationMillis = 500
internal const val ZoomBezierX1 = 0.22f
internal const val ZoomBezierY1 = 0.0f
internal const val ZoomBezierX2 = 0.0f
internal const val ZoomBezierY2 = 1.0f
internal val ZoomStopAnimationEasing = CubicBezierEasing(
    ZoomBezierX1,
    ZoomBezierY1,
    ZoomBezierX2,
    ZoomBezierY2
)

/**
 * Exact zero-allocation solver for `cubic-bezier(0.22, 0.0, 0.0, 1.0)`.
 * Matches [ZoomStopAnimationEasing] and `PathInterpolator(0.22f, 0f, 0f, 1f)`:
 * normal start velocity, steady middle, very slow smooth settle, strictly monotonic, zero overshoot.
 */
internal fun evaluateZoomBezier(t: Float): Float {
    val x = t.coerceIn(0f, 1f).toDouble()
    if (x <= 0.0) return 0f
    if (x >= 1.0) return 1f
    val cx = 3.0 * ZoomBezierX1
    val bx = 3.0 * (ZoomBezierX2 - ZoomBezierX1) - cx
    val ax = 1.0 - cx - bx
    val cy = 3.0 * ZoomBezierY1
    val by = 3.0 * (ZoomBezierY2 - ZoomBezierY1) - cy
    val ay = 1.0 - cy - by

    var u = x
    var lo = 0.0
    var hi = 1.0
    for (i in 0 until 8) {
        val xVal = ((ax * u + bx) * u + cx) * u
        val err = xVal - x
        if (kotlin.math.abs(err) < 1e-6) break
        if (err < 0.0) lo = u else hi = u
        val dx = (3.0 * ax * u + 2.0 * bx) * u + cx
        u = if (kotlin.math.abs(dx) > 1e-6) {
            val next = u - err / dx
            if (next > lo && next < hi) next else 0.5 * (lo + hi)
        } else {
            0.5 * (lo + hi)
        }
    }
    return (((ay * u + by) * u + cy) * u).toFloat().coerceIn(0f, 1f)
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

