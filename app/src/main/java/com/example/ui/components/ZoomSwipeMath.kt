package com.example.ui.components

import kotlin.math.exp
import kotlin.math.ln

/**
 * Horizontal drag zoom mapping: dragging left zooms in; dragging right zooms out.
 * One [pixelsPerDoubling] horizontal drag doubles or halves the zoom factor.
 */
internal fun zoomAfterHorizontalSwipe(
    startZoom: Float,
    dragDeltaPx: Float,
    pixelsPerDoubling: Float,
    minZoom: Float,
    maxZoom: Float
): Float {
    val safeStart = startZoom.takeIf { it.isFinite() && it > 0f } ?: 1f
    val safeMin = minZoom.coerceAtLeast(0.01f)
    val safeMax = maxZoom.coerceAtLeast(safeMin)
    val sensitivity = pixelsPerDoubling.coerceAtLeast(1f)
    val logDelta = -(dragDeltaPx / sensitivity) * ln(2f)
    return exp(ln(safeStart.coerceIn(safeMin, safeMax)) + logDelta)
        .coerceIn(safeMin, safeMax)
}
