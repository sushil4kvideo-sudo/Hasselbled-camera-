package com.example.camera

import android.hardware.camera2.CaptureResult
import android.util.Log
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * Pure-Kotlin outcome of evaluating whether an overlapped candidate camera is visually stable
 * enough to replace the active live preview/recording stream.
 */
internal enum class CandidateReadinessStatus(val isReady: Boolean, val label: String) {
    WAIT_NO_VALID_FRAME(false, "WAIT_NO_VALID_FRAME"),
    WAIT_METADATA(false, "WAIT_METADATA"),
    WAIT_3A_CONVERGENCE(false, "WAIT_3A_CONVERGENCE"),
    READY_PREWARMED_FAST(true, "READY_PREWARMED_FAST"),
    READY_CONVERGED(true, "READY_CONVERGED"),
    READY_STABLE(true, "READY_STABLE"),
    READY_BOUNDED_FALLBACK(true, "READY_BOUNDED_FALLBACK")
}

internal data class CandidateReadinessDecision(
    val status: CandidateReadinessStatus,
    val validFrames: Int,
    val metadataSamples: Int,
    val aeState: Int,
    val awbState: Int,
    val waitedAfterFirstFrameMs: Long,
    val latest3A: Prewarmed3AState?
) {
    val isReady: Boolean get() = status.isReady
}

/**
 * Multi-sample AE/AWB/frame readiness gate for Stage B overlapped lens handoff.
 *
 * Prevents premature camera commits on Frame #1 before sensor exposure, ISO, white-balance gains,
 * and CCM metadata have stabilized — while bounding the wait strictly so devices whose HAL never
 * reports `CONTROL_AE_STATE_CONVERGED` / `CONTROL_AWB_STATE_CONVERGED` still switch deterministically.
 */
internal class CandidateReadinessGate(
    val targetLensKey: String,
    private val prewarmedSeed: Prewarmed3AState? = null,
    private val minValidFramesCold: Int = DEFAULT_MIN_VALID_FRAMES_COLD,
    private val minMetadataSamplesCold: Int = DEFAULT_MIN_METADATA_SAMPLES_COLD,
    private val minValidFramesPrewarmed: Int = DEFAULT_MIN_VALID_FRAMES_PREWARMED,
    private val minMetadataSamplesPrewarmed: Int = DEFAULT_MIN_METADATA_SAMPLES_PREWARMED,
    private val maxFallbackWaitAfterFirstFrameMs: Long = DEFAULT_MAX_FALLBACK_WAIT_MS,
    private val maxPrewarmedFallbackWaitMs: Long = DEFAULT_PREWARMED_FALLBACK_WAIT_MS,
    private val maxMetadataAgeNs: Long = DEFAULT_MAX_METADATA_AGE_NS,
    private val maxExposureDriftRatio: Double = DEFAULT_MAX_EXPOSURE_DRIFT_RATIO,
    private val maxWbChromaDriftRatio: Float = DEFAULT_MAX_WB_DRIFT_RATIO
) {
    private val lock = Any()

    private var validFrameCount: Int = 0
    private var firstValidFrameWallNs: Long = 0L
    private var metadataSampleCount: Int = 0
    private var previous3A: Prewarmed3AState? = prewarmedSeed
    private var latest3A: Prewarmed3AState? = prewarmedSeed
    private var consecutiveStablePairs: Int = 0
    private var sawAeConverged: Boolean = prewarmedSeed?.isAeConverged == true
    private var sawAwbConverged: Boolean = prewarmedSeed?.isAwbConverged == true
    private var prewarmedReadyAtStart: Boolean = prewarmedSeed?.let {
        it.rawExposureProduct > 1e-7 &&
            ((it.sampleCount >= 2L && it.isAeConverged && it.isAwbConverged) || it.sampleCount >= 4L)
    } == true

    /**
     * Records a fresh candidate [CaptureResult] snapshot.
     * Returns `(isFirstResult, newlyAeConverged, newlyAwbConverged)` for `[SWITCH_TRACE]` logging.
     */
    fun onCaptureResult(sample: Prewarmed3AState): Triple<Boolean, Boolean, Boolean> = synchronized(lock) {
        val isFirst = metadataSampleCount == 0
        metadataSampleCount++
        val prev = latest3A
        previous3A = prev
        latest3A = sample

        val aeNow = sample.aeState == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
            sample.aeState == CaptureResult.CONTROL_AE_STATE_LOCKED
        val awbNow = sample.awbState == CaptureResult.CONTROL_AWB_STATE_CONVERGED ||
            sample.awbState == CaptureResult.CONTROL_AWB_STATE_LOCKED

        val newlyAe = aeNow && !sawAeConverged
        val newlyAwb = awbNow && !sawAwbConverged
        if (aeNow) sawAeConverged = true
        if (awbNow) sawAwbConverged = true

        if (prev != null && isPairStable(prev, sample)) {
            consecutiveStablePairs++
        } else {
            consecutiveStablePairs = 0
        }
        Triple(isFirst, newlyAe, newlyAwb)
    }

    /** Records a valid incoming YUV frame (`width > 0`, `height > 0`, `ts > 0`, `planes >= 3`). */
    fun onValidYuvFrame(nowNs: Long): Boolean = synchronized(lock) {
        val isFirst = validFrameCount == 0
        if (isFirst) firstValidFrameWallNs = nowNs
        validFrameCount++
        isFirst
    }

    fun latestSnapshot(): Prewarmed3AState? = synchronized(lock) { latest3A }

    /**
     * Evaluates whether the candidate is ready to commit atomically.
     * Outgoing preview stays uninterrupted until this returns `isReady == true`.
     */
    fun evaluate(nowNs: Long): CandidateReadinessDecision = synchronized(lock) {
        val snap = latest3A
        val waitedMs = if (firstValidFrameWallNs > 0L) {
            ((nowNs - firstValidFrameWallNs).coerceAtLeast(0L)) / 1_000_000L
        } else 0L
        val aeState = snap?.aeState ?: 0
        val awbState = snap?.awbState ?: 0

        if (validFrameCount <= 0) {
            return CandidateReadinessDecision(
                status = CandidateReadinessStatus.WAIT_NO_VALID_FRAME,
                validFrames = validFrameCount,
                metadataSamples = metadataSampleCount,
                aeState = aeState,
                awbState = awbState,
                waitedAfterFirstFrameMs = waitedMs,
                latest3A = snap
            )
        }

        val hasFreshPrewarmedSeed = prewarmedReadyAtStart &&
            prewarmedSeed != null &&
            prewarmedSeed.isFresh(nowNs, Prewarmed3AState.DEFAULT_MAX_AGE_NS)

        val requiredFrames = if (hasFreshPrewarmedSeed) minValidFramesPrewarmed else minValidFramesCold
        val requiredMeta = if (hasFreshPrewarmedSeed) minMetadataSamplesPrewarmed else minMetadataSamplesCold
        val maxWaitMs = if (hasFreshPrewarmedSeed) maxPrewarmedFallbackWaitMs else maxFallbackWaitAfterFirstFrameMs

        val metadataFresh = snap != null && snap.isFresh(nowNs, maxMetadataAgeNs) && snap.rawExposureProduct > 1e-7

        // Fast path: promoted/prewarmed lens already had fresh converged Stage A 3A AND delivered live frame(s) + metadata.
        if (hasFreshPrewarmedSeed && validFrameCount >= requiredFrames && metadataSampleCount >= requiredMeta && metadataFresh) {
            return CandidateReadinessDecision(
                status = CandidateReadinessStatus.READY_PREWARMED_FAST,
                validFrames = validFrameCount,
                metadataSamples = metadataSampleCount,
                aeState = aeState,
                awbState = awbState,
                waitedAfterFirstFrameMs = waitedMs,
                latest3A = snap
            )
        }

        // Wait for minimum consecutive valid frames + fresh metadata unless bounded timeout elapsed.
        if (waitedMs < maxWaitMs) {
            if (validFrameCount < requiredFrames) {
                return CandidateReadinessDecision(
                    status = CandidateReadinessStatus.WAIT_3A_CONVERGENCE,
                    validFrames = validFrameCount,
                    metadataSamples = metadataSampleCount,
                    aeState = aeState,
                    awbState = awbState,
                    waitedAfterFirstFrameMs = waitedMs,
                    latest3A = snap
                )
            }
            if (metadataSampleCount < requiredMeta || !metadataFresh) {
                return CandidateReadinessDecision(
                    status = CandidateReadinessStatus.WAIT_METADATA,
                    validFrames = validFrameCount,
                    metadataSamples = metadataSampleCount,
                    aeState = aeState,
                    awbState = awbState,
                    waitedAfterFirstFrameMs = waitedMs,
                    latest3A = snap
                )
            }
        }

        val hardwareConverged = snap != null &&
            (snap.aeState == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                snap.aeState == CaptureResult.CONTROL_AE_STATE_LOCKED) &&
            (snap.awbState == CaptureResult.CONTROL_AWB_STATE_CONVERGED ||
                snap.awbState == CaptureResult.CONTROL_AWB_STATE_LOCKED)

        if (hardwareConverged && metadataFresh) {
            return CandidateReadinessDecision(
                status = CandidateReadinessStatus.READY_CONVERGED,
                validFrames = validFrameCount,
                metadataSamples = metadataSampleCount,
                aeState = aeState,
                awbState = awbState,
                waitedAfterFirstFrameMs = waitedMs,
                latest3A = snap
            )
        }

        // Stability gate: if consecutive CaptureResult exposure and WB chroma are steady, accept cleanly.
        val stableNow = metadataFresh && consecutiveStablePairs >= 1 && metadataSampleCount >= requiredMeta
        if (stableNow) {
            return CandidateReadinessDecision(
                status = CandidateReadinessStatus.READY_STABLE,
                validFrames = validFrameCount,
                metadataSamples = metadataSampleCount,
                aeState = aeState,
                awbState = awbState,
                waitedAfterFirstFrameMs = waitedMs,
                latest3A = snap
            )
        }

        if (waitedMs >= maxWaitMs) {
            return CandidateReadinessDecision(
                status = CandidateReadinessStatus.READY_BOUNDED_FALLBACK,
                validFrames = validFrameCount,
                metadataSamples = metadataSampleCount,
                aeState = aeState,
                awbState = awbState,
                waitedAfterFirstFrameMs = waitedMs,
                latest3A = snap
            )
        }

        return CandidateReadinessDecision(
            status = CandidateReadinessStatus.WAIT_3A_CONVERGENCE,
            validFrames = validFrameCount,
            metadataSamples = metadataSampleCount,
            aeState = aeState,
            awbState = awbState,
            waitedAfterFirstFrameMs = waitedMs,
            latest3A = snap
        )
    }

    private fun isPairStable(prev: Prewarmed3AState, curr: Prewarmed3AState): Boolean {
        val pExp = prev.rawExposureProduct
        val cExp = curr.rawExposureProduct
        if (pExp <= 1e-8 || cExp <= 1e-8) return false
        val expRatio = if (cExp > pExp) cExp / pExp else pExp / cExp
        if (expRatio > 1.0 + maxExposureDriftRatio) return false

        if (prev.hasValidWb && curr.hasValidWb) {
            val prevRG = prev.wbRedGain / prev.wbGreenGain
            val currRG = curr.wbRedGain / curr.wbGreenGain
            val prevBG = prev.wbBlueGain / prev.wbGreenGain
            val currBG = curr.wbBlueGain / curr.wbGreenGain
            if (abs(currRG - prevRG) / prevRG.coerceAtLeast(0.1f) > maxWbChromaDriftRatio) return false
            if (abs(currBG - prevBG) / prevBG.coerceAtLeast(0.1f) > maxWbChromaDriftRatio) return false
        }
        return true
    }

    companion object {
        const val DEFAULT_MIN_VALID_FRAMES_COLD = 2
        const val DEFAULT_MIN_METADATA_SAMPLES_COLD = 2
        const val DEFAULT_MIN_VALID_FRAMES_PREWARMED = 1
        const val DEFAULT_MIN_METADATA_SAMPLES_PREWARMED = 1
        const val DEFAULT_MAX_FALLBACK_WAIT_MS = 120L
        const val DEFAULT_PREWARMED_FALLBACK_WAIT_MS = 50L
        const val DEFAULT_MAX_METADATA_AGE_NS = 500_000_000L
        const val DEFAULT_MAX_EXPOSURE_DRIFT_RATIO = 0.12
        const val DEFAULT_MAX_WB_DRIFT_RATIO = 0.07f
    }
}

/**
 * Pure-Kotlin buffer sizing policy for Stage B overlapped camera ImageReaders.
 *
 * Cuts peak dual-4K DMA/gralloc pressure sharply during overlapped switches WITHOUT reducing
 * output resolution, bitrate, EIS+ quality, or recording frame rate.
 */
internal object DualCameraBufferPolicy {
    fun candidateMaxImages(
        width: Int,
        height: Int,
        isConcurrentOverlap: Boolean,
        isPromotedFromPrewarm: Boolean = false
    ): Int {
        val isUhd = width >= 3200 || height >= 1800
        return when {
            isUhd && isConcurrentOverlap -> if (isPromotedFromPrewarm) 4 else 4
            isUhd -> 6
            isConcurrentOverlap -> 5
            else -> 5
        }
    }
}

/**
 * Throttles intermediate Camera2 `setRepeatingRequest` zoom updates during animated curves so
 * Choreographer (60–120 Hz) never floods the HAL while recording 4K 30 FPS video.
 */
internal class ZoomApplyThrottler(
    private val minIntervalNs: Long = 33_000_000L,
    private val minZoomDelta: Float = 0.015f
) {
    private var lastAppliedZoom: Float = -1f
    private var lastAppliedWallNs: Long = 0L

    fun reset() {
        lastAppliedZoom = -1f
        lastAppliedWallNs = 0L
    }

    fun shouldDispatch(zoom: Float, nowNs: Long, isFinal: Boolean = false): Boolean {
        if (!zoom.isFinite() || zoom <= 0f) return false
        if (isFinal) {
            lastAppliedZoom = zoom
            lastAppliedWallNs = nowNs
            return true
        }
        val elapsed = nowNs - lastAppliedWallNs
        val delta = if (lastAppliedZoom > 0f) abs(zoom - lastAppliedZoom) else Float.POSITIVE_INFINITY
        if (delta >= minZoomDelta || elapsed >= minIntervalNs) {
            lastAppliedZoom = zoom
            lastAppliedWallNs = nowNs
            return true
        }
        return false
    }
}

/**
 * Lightweight structured milestone tracer emitting `[SWITCH_TRACE]` logs for every physical
 * lens switch so real Motorola device before/after timings can be captured cleanly via logcat.
 */
internal class SwitchTraceSession(
    val switchId: Long,
    val fromLensKey: String,
    val toLensKey: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val promotedFromPrewarm: Boolean,
    private val startWallNs: Long = System.nanoTime()
) {
    private val firstResultLogged = AtomicBoolean(false)
    private val aeConvLogged = AtomicBoolean(false)
    private val awbConvLogged = AtomicBoolean(false)
    private val firstValidYuvLogged = AtomicBoolean(false)
    private val stableReadyLogged = AtomicBoolean(false)
    private val gpuStartLogged = AtomicBoolean(false)
    private val gpuDoneLogged = AtomicBoolean(false)
    private val firstEncodedLogged = AtomicBoolean(false)
    private val oldReleasedLogged = AtomicBoolean(false)

    private fun elapsedMs(nowNs: Long = System.nanoTime()): Double =
        (nowNs - startWallNs).coerceAtLeast(0L) / 1_000_000.0

    private fun emit(stage: String, detail: String = "", nowNs: Long = System.nanoTime()) {
        val ms = "%.1f".format(Locale.US, elapsedMs(nowNs))
        val extra = if (detail.isNotEmpty()) " $detail" else ""
        Log.i(
            TAG,
            "[$TAG] id=$switchId t=+${ms}ms stage=$stage $fromLensKey->$toLensKey " +
                "res=${width}x${height}@${fps} promoted=$promotedFromPrewarm$extra"
        )
    }

    fun markSwitchRequested() {
        emit("SWITCH_REQUESTED", "wallNs=$startWallNs")
    }

    fun markCandidateOpened(reusedPrewarmedDevice: Boolean) {
        emit("CANDIDATE_OPEN_COMPLETED", "reusedDevice=$reusedPrewarmedDevice")
    }

    fun markSessionConfigured(maxImages: Int) {
        emit("SESSION_CONFIGURED", "maxImages=$maxImages")
    }

    fun markFirstCaptureResult(aeState: Int, awbState: Int, expNs: Long, iso: Int) {
        if (firstResultLogged.compareAndSet(false, true)) {
            emit(
                "FIRST_CANDIDATE_CAPTURE_RESULT",
                "ae=$aeState awb=$awbState expMs=${"%.2f".format(Locale.US, expNs / 1_000_000.0)} iso=$iso"
            )
        }
    }

    fun markAeConverged(aeState: Int, samples: Int) {
        if (aeConvLogged.compareAndSet(false, true)) {
            emit("AE_CONVERGED", "ae=$aeState samples=$samples")
        }
    }

    fun markAwbConverged(awbState: Int, samples: Int) {
        if (awbConvLogged.compareAndSet(false, true)) {
            emit("AWB_CONVERGED", "awb=$awbState samples=$samples")
        }
    }

    fun markFirstValidYuvFrame(frameW: Int, frameH: Int, tsNs: Long) {
        if (firstValidYuvLogged.compareAndSet(false, true)) {
            emit("FIRST_VALID_YUV_FRAME", "frame=${frameW}x${frameH} sensorTs=$tsNs")
        }
    }

    fun markStableReady(decision: CandidateReadinessDecision, evDeltaStops: Float) {
        if (stableReadyLogged.compareAndSet(false, true)) {
            emit(
                "STABLE_FRAME_READY",
                "reason=${decision.status.label} validFrames=${decision.validFrames} " +
                    "metaSamples=${decision.metadataSamples} waitAfterFirstMs=${decision.waitedAfterFirstFrameMs} " +
                    "ae=${decision.aeState} awb=${decision.awbState} evDelta=${"%.2f".format(Locale.US, evDeltaStops)}st"
            )
        }
    }

    fun markGpuHandoffStart(warmEis: Boolean, gainTrim: Float, rTrim: Float, gTrim: Float, bTrim: Float) {
        if (gpuStartLogged.compareAndSet(false, true)) {
            emit(
                "GPU_HANDOFF_START",
                "warmEis=$warmEis gain=${"%.3f".format(Locale.US, gainTrim)} " +
                    "rgb=(${"%.3f".format(Locale.US, rTrim)},${"%.3f".format(Locale.US, gTrim)},${"%.3f".format(Locale.US, bTrim)})"
            )
        }
    }

    fun markFirstIncomingEncodedFrame(
        frameIntervalMs: Float,
        gpuMs: Float,
        totalMs: Float,
        queueDepth: Int,
        droppedFrames: Long,
        ptsNs: Long
    ) {
        if (firstEncodedLogged.compareAndSet(false, true)) {
            emit(
                "FIRST_INCOMING_ENCODED_FRAME",
                "frameIntervalMs=${"%.1f".format(Locale.US, frameIntervalMs)} " +
                    "gpuMs=${"%.2f".format(Locale.US, gpuMs)} " +
                    "totalMs=${"%.2f".format(Locale.US, totalMs)} " +
                    "queueDepth=$queueDepth dropped=$droppedFrames ptsNs=$ptsNs"
            )
        }
    }

    fun markGpuHandoffComplete(peakGpuMs: Float, staleDrops: Long, windowDrops: Long) {
        if (gpuDoneLogged.compareAndSet(false, true)) {
            emit(
                "GPU_HANDOFF_COMPLETE",
                "peakGpuMs=${"%.2f".format(Locale.US, peakGpuMs)} staleDrops=$staleDrops windowDrops=$windowDrops"
            )
        }
    }

    fun markOutgoingReleased() {
        if (oldReleasedLogged.compareAndSet(false, true)) {
            emit("OUTGOING_SESSION_RELEASED")
        }
    }

    fun markFailed(reason: String) {
        emit("SWITCH_FAILED", "reason=$reason")
    }

    companion object {
        const val TAG = "SWITCH_TRACE"
        private val seq = AtomicLong(1L)
        fun nextId(): Long = seq.getAndIncrement()
    }
}
