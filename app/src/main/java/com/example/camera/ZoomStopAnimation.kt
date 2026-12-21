package com.example.camera

import androidx.compose.animation.core.CubicBezierEasing
import kotlin.math.exp
import kotlin.math.ln

/** Camera Pro-style zoom-stop motion: 400 ms with a smooth cubic-bezier and log-space zoom. */
internal const val ZoomStopAnimationDurationMillis = 400
internal val ZoomStopAnimationEasing = CubicBezierEasing(0.4f, 0f, 0.6f, 1f)

internal fun interpolateZoomRatio(startZoom: Float, targetZoom: Float, progress: Float): Float {
    require(startZoom.isFinite() && startZoom > 0f) { "startZoom must be finite and positive" }
    require(targetZoom.isFinite() && targetZoom > 0f) { "targetZoom must be finite and positive" }

    val fraction = progress.coerceIn(0f, 1f).toDouble()
    val startLog = ln(startZoom.toDouble())
    val targetLog = ln(targetZoom.toDouble())
    return exp(startLog + (targetLog - startLog) * fraction).toFloat()
}
