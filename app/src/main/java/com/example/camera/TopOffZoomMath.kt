package com.example.camera

/** Display-to-sensor crop offset used by the shared Top-Off preview/encoder shader. */
data class TopOffCropOffset(
    val x: Float,
    val y: Float,
)

/**
 * Camera Pro-compatible crop mapping. Positive pan selects a source region to the right/bottom;
 * the zoomed sampling window moves by half of the unused source span at either edge.
 */
object TopOffZoomMath {
    fun sensorPan(
        displayPanX: Float,
        displayPanY: Float,
        sensorOrientationDegrees: Int,
        isFrontCamera: Boolean = false,
    ): TopOffCropOffset {
        val x = displayPanX.takeIf { it.isFinite() }?.coerceIn(-1f, 1f) ?: 0f
        val y = displayPanY.takeIf { it.isFinite() }?.coerceIn(-1f, 1f) ?: 0f
        val mapped = when (Math.floorMod(sensorOrientationDegrees, 360)) {
            90 -> y to -x
            180 -> -x to -y
            270 -> -y to x
            else -> x to y
        }
        return TopOffCropOffset(
            x = (if (isFrontCamera) -mapped.first else mapped.first).coerceIn(-1f, 1f),
            y = mapped.second.coerceIn(-1f, 1f),
        )
    }

    fun samplingOffset(
        zoomRatio: Float,
        displayPanX: Float,
        displayPanY: Float,
        sensorOrientationDegrees: Int,
        isFrontCamera: Boolean = false,
    ): TopOffCropOffset {
        val zoom = zoomRatio.takeIf { it.isFinite() }?.coerceIn(1f, 10f) ?: 1f
        val pan = sensorPan(displayPanX, displayPanY, sensorOrientationDegrees, isFrontCamera)
        val availableTravel = (1f - 1f / zoom) * 0.5f
        if (availableTravel <= 1e-7f) return TopOffCropOffset(0f, 0f)
        return TopOffCropOffset(
            x = pan.x * availableTravel,
            y = pan.y * availableTravel,
        )
    }

    fun combineZoomInverse(eisZoomInverse: Float, topOffZoomRatio: Float): Float {
        val eis = eisZoomInverse.takeIf { it.isFinite() }?.coerceIn(0.01f, 1f) ?: 1f
        val topOff = topOffZoomRatio.takeIf { it.isFinite() }?.coerceIn(1f, 10f) ?: 1f
        return (eis / topOff).coerceIn(0.001f, 1f)
    }
}
