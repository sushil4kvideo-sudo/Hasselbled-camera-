package com.example.camera

import android.hardware.camera2.CaptureRequest

/**
 * Resolved Camera2 stabilization settings for a single capture request.
 *
 * When [oisMode] is `null`, the active lens does not advertise optical stabilization
 * and `CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE` must not be written.
 */
data class StabilizationRequestDecision(
    val halVideoStabMode: Int,
    val oisMode: Int?
) {
    val halVideoStabOn: Boolean
        get() = halVideoStabMode == CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
}

/**
 * Single source of truth for coordinating hardware OIS, Camera2 HAL EIS, and software
 * GPU EIS+ so two stabilizers never fight on the same lens.
 *
 * Rules:
 * - Video + EIS+ active (`userStabilizationEnabled && gyroEisActive`):
 *   HAL EIS OFF, OIS explicitly OFF (prevents double stabilization on the main lens).
 * - Video + HAL EIS fallback (`userStabilizationEnabled && !gyroEisActive && supportsHalEis`):
 *   HAL EIS ON, OIS explicitly OFF (prevents double stabilization).
 * - Video + EIS+ OFF (`!userStabilizationEnabled` or no EIS available):
 *   HAL EIS OFF, OIS restored to ON when supported by the lens.
 * - Photo / non-video:
 *   HAL EIS OFF, OIS ON when supported by the lens (device default behavior).
 * - Lenses without OIS (`!supportsOis`):
 *   `oisMode = null` so non-OIS lenses (e.g. ultra-wide) are never passed an unsupported key.
 */
object VideoStabilizationCoordinator {
    fun resolve(
        isVideoMode: Boolean,
        userStabilizationEnabled: Boolean,
        gyroEisActive: Boolean,
        supportsHalEis: Boolean,
        supportsOis: Boolean
    ): StabilizationRequestDecision {
        if (!isVideoMode) {
            return StabilizationRequestDecision(
                halVideoStabMode = CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
                oisMode = if (supportsOis) CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON else null
            )
        }
        val eisPlusActive = userStabilizationEnabled && gyroEisActive
        val halEisActive = userStabilizationEnabled && !gyroEisActive && supportsHalEis
        val anyEisActive = eisPlusActive || halEisActive
        return StabilizationRequestDecision(
            halVideoStabMode = if (halEisActive) {
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
            } else {
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            },
            oisMode = when {
                !supportsOis -> null
                anyEisActive -> CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF
                else -> CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
            }
        )
    }

    /** Formats a Camera2 OIS mode constant for diagnostics. */
    fun formatOisMode(mode: Int?): String = when (mode) {
        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF -> "OFF"
        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON -> "ON"
        null -> "UNSUPPORTED"
        else -> "UNKNOWN($mode)"
    }

    /** Formats a Camera2 video stabilization mode constant for diagnostics. */
    fun formatVideoStabMode(mode: Int?): String = when (mode) {
        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF -> "OFF"
        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON -> "ON"
        null -> "UNSET"
        else -> "MODE($mode)"
    }
}
