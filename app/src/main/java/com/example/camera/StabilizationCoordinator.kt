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
 * - Video stabilization requested: HAL EIS is enabled only as a fallback when gyro EIS is
 *   unavailable; OIS is explicitly requested OFF for every lens so incorrect/missing logical
 *   camera OIS metadata cannot leave the active sensor's OIS enabled.
 * - Video stabilization disabled: HAL EIS OFF and OIS restored to ON only when advertised.
 * - Photo / non-video:
 *   HAL EIS OFF, OIS ON when supported by the lens (device default behavior).
 * - Lenses without OIS (`!supportsOis`):
 *   Camera2 advertises OFF as the only supported mode; OFF is explicitly requested while
 *   video stabilization is enabled, and no OIS mode is written otherwise.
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
        val halEisActive = userStabilizationEnabled && !gyroEisActive && supportsHalEis
        return StabilizationRequestDecision(
            halVideoStabMode = if (halEisActive) {
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
            } else {
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            },
            // Always submit OFF while video stabilization is enabled. OFF is also the only
            // advertised OIS mode for lenses without an OIS actuator; this covers logical
            // cameras whose reported OIS capabilities do not match the active physical sensor.
            oisMode = when {
                userStabilizationEnabled -> CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF
                supportsOis -> CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
                else -> null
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

    /**
     * Result of checking actual CaptureResult stabilization state and OIS actuator telemetry
     * against the requested EIS+ policy.
     */
    data class OisConflictAssessment(
        val conflictDetected: Boolean,
        val reason: String?
    )

    /**
     * Detects double-stabilization conflicts:
     * - EIS+ requested OIS OFF, yet CaptureResult reports OIS ON.
     * - EIS+ requested OIS OFF, yet OIS sample telemetry shows active lens shift (> 1.5 um).
     * - EIS+ requested HAL EIS OFF, yet CaptureResult reports HAL EIS ON.
     */
    fun assessOisConflict(
        eisPlusActive: Boolean,
        requestedOisMode: Int?,
        actualOisMode: Int?,
        requestedHalEisMode: Int?,
        actualHalEisMode: Int?,
        oisSampleCount: Int,
        oisMaxShiftUm: Float
    ): OisConflictAssessment {
        if (!eisPlusActive) return OisConflictAssessment(false, null)
        val reasons = ArrayList<String>(3)
        if (requestedOisMode == CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF &&
            actualOisMode == CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
        ) {
            reasons.add("HAL reported OIS=ON despite OFF request")
        }
        if (requestedOisMode == CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF &&
            oisSampleCount > 0 && oisMaxShiftUm > 1.5f
        ) {
            reasons.add("OIS actuator moved (${String.format("%.2f", oisMaxShiftUm)}um across $oisSampleCount samples) while OFF requested")
        }
        if (requestedHalEisMode == CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF &&
            actualHalEisMode == CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
        ) {
            reasons.add("HAL EIS stayed ON alongside software EIS+")
        }
        return if (reasons.isEmpty()) {
            OisConflictAssessment(false, null)
        } else {
            OisConflictAssessment(true, reasons.joinToString("; "))
        }
    }
}
