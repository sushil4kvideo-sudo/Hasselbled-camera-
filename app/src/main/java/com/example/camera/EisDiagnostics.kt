package com.example.camera

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Real runtime diagnostics snapshot for the EIS+ stabilization pipeline.
 * Every field is measured from actual sensor callbacks, CaptureResult metadata,
 * lookahead queue state, and GPU frame timings — never fabricated.
 */
data class EisDiagnosticsSnapshot(
    val timestampMs: Long = 0L,
    val eisEnabled: Boolean = false,
    val activeLensLabel: String = "—",
    val resolutionLabel: String = "—",
    val targetFps: Int = 0,
    val isFrontCamera: Boolean = false,
    val sensorOrientationDeg: Int = 0,
    // Gyro health
    val actualGyroHz: Float = 0f,
    val gyroSensorType: String = "unavailable",
    val gyroSampleCount: Int = 0,
    val gyroGapCount: Long = 0L,
    val maxGyroGapMs: Float = 0f,
    val missingGyroIntervalCount: Long = 0L,
    val gyroDuplicateCount: Long = 0L,
    val gyroOutOfOrderCount: Long = 0L,
    // Camera timestamp health & sync
    val syncStatus: String = "OFF",
    val cameraTimestampGapLastMs: Float = 0f,
    val cameraTimestampGapMaxMs: Float = 0f,
    val cameraDuplicateCount: Long = 0L,
    val cameraOutOfOrderCount: Long = 0L,
    val timingMatchCount: Long = 0L,
    val timingFallbackCount: Long = 0L,
    val frameToTransformMatchOk: Boolean = true,
    val lastTransformMismatchCount: Long = 0L,
    // Lookahead queue
    val lookaheadDepth: Int = 0,
    val lookaheadQueueSize: Int = 0,
    val lookaheadCapacity: Int = 0,
    val lookaheadFlushedFrames: Long = 0L,
    // Transform & rolling shutter
    val transformActive: Boolean = false,
    val transformHolding: Boolean = false,
    val transformMagnitudePx: Float = 0f,
    val transformOffsetPxX: Float = 0f,
    val transformOffsetPxY: Float = 0f,
    val transformRollDeg: Float = 0f,
    val cropZoom: Float = 1.0f,
    val rollingShutterEnabled: Boolean = false,
    val rollingShutterSkewMs: Float = 0f,
    val rollingShutterRows: Int = EisRowMeshTransform.ROW_BANDS,
    val rollingShutterMaxRowDeltaPx: Float = 0f,
    // OIS / HAL EIS hardware state
    val oisRequestedState: String = "UNSET",
    val oisActualState: String = "UNSET",
    val oisConflictDetected: Boolean = false,
    val oisRejectionDetail: String? = null,
    val oisSampleCount: Int = 0,
    val oisMaxShiftUm: Float = 0f,
    val oisPhysicalResultPresent: Boolean = false,
    val halEisRequestedState: String = "UNSET",
    val halEisActualState: String = "UNSET",
    // Frame health & GPU timing
    val framesProcessed: Long = 0L,
    val framesDropped: Long = 0L,
    val framesHeld: Long = 0L,
    val framesRecovered: Long = 0L,
    val avgGpuProcessMs: Float = 0f,
    val peakGpuProcessMs: Float = 0f,
    val avgTotalFrameMs: Float = 0f,
    // Dual-lens EIS+ status & honest failure reporting
    val activeLensEisStatus: String = "DISABLED",
    val activeLensFailureReason: String? = null,
    val standbyLensLabel: String = "—",
    val standbyLensEisStatus: String = "UNAVAILABLE",
    val standbyLensWarmFrames: Long = 0L,
    val dualLensSwitchCount: Long = 0L,
    val dualLensColdSwitchCount: Long = 0L,
    val zeroDelay4kMode: Boolean = false
) {
    fun toCompactStatus(): String {
        if (!eisEnabled) return "Off"
        val statusTag = when (activeLensEisStatus) {
            "FAILED" -> if (!activeLensFailureReason.isNullOrBlank()) "FAIL($activeLensFailureReason)" else "FAILED"
            "ACTIVE", "HOLDING", "WARMING" -> activeLensEisStatus
            else -> syncStatus
        }
        val conflictTag = if (oisConflictDetected) " · OIS conflict" else ""
        val rsTag = if (rollingShutterEnabled) " · RS ${rollingShutterRows}r" else ""
        val sbTag = if (standbyLensLabel != "—") " · SB:$standbyLensEisStatus" else ""
        return "$statusTag · ${"%.0f".format(Locale.US, actualGyroHz)}Hz · LA $lookaheadQueueSize/$lookaheadDepth$sbTag$rsTag$conflictTag"
    }

    fun toDetailedReport(): String {
        val capturedAt = if (timestampMs > 0L) {
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US).format(Date(timestampMs))
        } else {
            "Not captured yet"
        }
        val headlineState = if (!eisEnabled) {
            "DISABLED"
        } else {
            activeLensEisStatus
        }
        return buildString {
            appendLine("EIS+ STABILIZATION DIAGNOSTICS")
            appendLine("Captured: $capturedAt")
            appendLine("State: $headlineState (mode=${if (zeroDelay4kMode) "ZERO_DELAY_4K" else "DUAL_LENS_CONTINUOUS"})")
            if (!activeLensFailureReason.isNullOrBlank()) {
                appendLine("FailureReason: $activeLensFailureReason")
            }
            appendLine("Lens: $activeLensLabel (front=$isFrontCamera, sensorOrient=${sensorOrientationDeg}deg)")
            appendLine("StandbyLens: $standbyLensLabel (status=$standbyLensEisStatus, warmFrames=$standbyLensWarmFrames)")
            appendLine("DualLensSwitches: seamless=$dualLensSwitchCount, cold=$dualLensColdSwitchCount")
            appendLine("Stream: $resolutionLabel @ ${targetFps}fps")
            appendLine("--------------------------------------------------")
            appendLine("GYROSCOPE")
            appendLine("sensor=$gyroSensorType")
            appendLine("actualRate=${String.format(Locale.US, "%.1f", actualGyroHz)} Hz")
            appendLine("bufferedSamples=$gyroSampleCount")
            appendLine("gyroTimestampGaps=$gyroGapCount (max=${String.format(Locale.US, "%.2f", maxGyroGapMs)} ms)")
            appendLine("missingGyroIntervals=$missingGyroIntervalCount")
            appendLine("gyroOutOfOrder=$gyroOutOfOrderCount, duplicates=$gyroDuplicateCount")
            appendLine("--------------------------------------------------")
            appendLine("CAMERA / SYNC")
            appendLine("syncStatus=$syncStatus")
            appendLine("cameraTimestampGap last=${String.format(Locale.US, "%.2f", cameraTimestampGapLastMs)} ms, max=${String.format(Locale.US, "%.2f", cameraTimestampGapMaxMs)} ms")
            appendLine("cameraOutOfOrder=$cameraOutOfOrderCount, duplicates=$cameraDuplicateCount")
            appendLine("exposureTimingMatches=$timingMatchCount, fallbacks=$timingFallbackCount")
            appendLine("frameToTransformMatch=${if (frameToTransformMatchOk) "EXACT_MATCH" else "MISMATCH"} (mismatches=$lastTransformMismatchCount)")
            appendLine("--------------------------------------------------")
            appendLine("LOOKAHEAD & TRANSFORM")
            appendLine("lookaheadQueue=$lookaheadQueueSize/$lookaheadCapacity (targetDepth=$lookaheadDepth, flushed=$lookaheadFlushedFrames)")
            appendLine("cropZoom=${String.format(Locale.US, "%.3f", cropZoom)}x")
            appendLine("correctionMag=${String.format(Locale.US, "%.2f", transformMagnitudePx)} px (x=${String.format(Locale.US, "%.2f", transformOffsetPxX)}, y=${String.format(Locale.US, "%.2f", transformOffsetPxY)})")
            appendLine("rollCorrection=${String.format(Locale.US, "%.3f", transformRollDeg)} deg")
            appendLine("rollingShutter=${if (rollingShutterEnabled) "ACTIVE (${rollingShutterRows}-row mesh)" else "INACTIVE (skew=0/unavailable)"}")
            appendLine("rollingShutterSkew=${String.format(Locale.US, "%.2f", rollingShutterSkewMs)} ms, maxRowDelta=${String.format(Locale.US, "%.2f", rollingShutterMaxRowDeltaPx)} px")
            appendLine("--------------------------------------------------")
            appendLine("OIS / HAL EIS COORDINATION")
            appendLine("oisRequested=$oisRequestedState")
            appendLine("oisActual=$oisActualState (physicalResult=$oisPhysicalResultPresent)")
            appendLine("oisTelemetrySamples=$oisSampleCount (maxShift=${String.format(Locale.US, "%.2f", oisMaxShiftUm)} um)")
            appendLine("oisConflict=${if (oisConflictDetected) "DETECTED" else "NONE"}")
            if (!oisRejectionDetail.isNullOrBlank()) {
                appendLine("oisDetail=$oisRejectionDetail")
            }
            appendLine("halEisRequested=$halEisRequestedState")
            appendLine("halEisActual=$halEisActualState")
            appendLine("--------------------------------------------------")
            appendLine("FRAMES & GPU PERFORMANCE")
            appendLine("processed=$framesProcessed, dropped=$framesDropped, held=$framesHeld, recovered=$framesRecovered")
            appendLine("gpuProcessAvg=${String.format(Locale.US, "%.2f", avgGpuProcessMs)} ms, peak=${String.format(Locale.US, "%.2f", peakGpuProcessMs)} ms")
            appendLine("totalFrameAvg=${String.format(Locale.US, "%.2f", avgTotalFrameMs)} ms")
        }
    }
}

/**
 * Runtime OIS / HAL EIS verification telemetry collected from Camera2 CaptureResult callbacks.
 */
data class OisRuntimeTelemetry(
    val oisRequestedState: String = "UNSET",
    val oisActualState: String = "UNSET",
    val oisConflictDetected: Boolean = false,
    val oisRejectionDetail: String? = null,
    val oisSampleCount: Int = 0,
    val oisMaxShiftUm: Float = 0f,
    val physicalResultPresent: Boolean = false,
    val halEisRequestedState: String = "UNSET",
    val halEisActualState: String = "UNSET",
    val timingMatchCount: Long = 0L,
    val timingFallbackCount: Long = 0L
)

/**
 * Shared thread-safe diagnostics publisher for EIS+ runtime telemetry.
 */
class EisDiagnosticsHolder {
    private val _snapshot = MutableStateFlow(EisDiagnosticsSnapshot())
    val snapshot: StateFlow<EisDiagnosticsSnapshot> = _snapshot.asStateFlow()

    @Volatile
    private var latestOisTelemetry = OisRuntimeTelemetry()

    fun updateOisTelemetry(telemetry: OisRuntimeTelemetry) {
        latestOisTelemetry = telemetry
        val current = _snapshot.value
        _snapshot.value = current.copy(
            oisRequestedState = telemetry.oisRequestedState,
            oisActualState = telemetry.oisActualState,
            oisConflictDetected = telemetry.oisConflictDetected,
            oisRejectionDetail = telemetry.oisRejectionDetail,
            oisSampleCount = telemetry.oisSampleCount,
            oisMaxShiftUm = telemetry.oisMaxShiftUm,
            oisPhysicalResultPresent = telemetry.physicalResultPresent,
            halEisRequestedState = telemetry.halEisRequestedState,
            halEisActualState = telemetry.halEisActualState,
            timingMatchCount = telemetry.timingMatchCount,
            timingFallbackCount = telemetry.timingFallbackCount
        )
    }

    fun getLatestOisTelemetry(): OisRuntimeTelemetry = latestOisTelemetry

    fun publish(snapshot: EisDiagnosticsSnapshot) {
        val ois = latestOisTelemetry
        _snapshot.value = snapshot.copy(
            oisRequestedState = if (snapshot.oisRequestedState == "UNSET") ois.oisRequestedState else snapshot.oisRequestedState,
            oisActualState = if (snapshot.oisActualState == "UNSET") ois.oisActualState else snapshot.oisActualState,
            oisConflictDetected = snapshot.oisConflictDetected || ois.oisConflictDetected,
            oisRejectionDetail = snapshot.oisRejectionDetail ?: ois.oisRejectionDetail,
            oisSampleCount = maxOf(snapshot.oisSampleCount, ois.oisSampleCount),
            oisMaxShiftUm = maxOf(snapshot.oisMaxShiftUm, ois.oisMaxShiftUm),
            oisPhysicalResultPresent = snapshot.oisPhysicalResultPresent || ois.physicalResultPresent,
            halEisRequestedState = if (snapshot.halEisRequestedState == "UNSET") ois.halEisRequestedState else snapshot.halEisRequestedState,
            halEisActualState = if (snapshot.halEisActualState == "UNSET") ois.halEisActualState else snapshot.halEisActualState,
            timingMatchCount = maxOf(snapshot.timingMatchCount, ois.timingMatchCount),
            timingFallbackCount = maxOf(snapshot.timingFallbackCount, ois.timingFallbackCount)
        )
    }
}
