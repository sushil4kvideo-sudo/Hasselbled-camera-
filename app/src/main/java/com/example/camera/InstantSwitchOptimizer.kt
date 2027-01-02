package com.example.camera

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln

/**
 * Isolated, zero-allocation per-lens Camera2 CaptureResult timing ring buffer.
 *
 * Fixes cross-sensor corruption when Main and Ultra-Wide stream simultaneously:
 * each physical/logical lens tracks its own SENSOR_TIMESTAMP -> (exposureTimeNs,
 * rollingShutterSkewNs, iso, wb gains) mapping so standby bursts can never evict
 * or overwrite the primary lens's rolling-shutter skew or exposure metadata.
 */
internal class PerLensTimingRing(
    private val capacity: Int = 16
) {
    private val lock = Any()
    private val timestamps = LongArray(capacity)
    private val exposureNs = LongArray(capacity)
    private val skewNs = LongArray(capacity)
    private val isoValues = IntArray(capacity)
    private val wbR = FloatArray(capacity) { 1f }
    private val wbG = FloatArray(capacity) { 1f }
    private val wbB = FloatArray(capacity) { 1f }
    private val zoomRatios = FloatArray(capacity) { 0f }
    // Camera2 repeating-request tag observed for each exact SENSOR_TIMESTAMP.
    private val captureRequestGenerations = LongArray(capacity)
    private var writeIdx = 0

    @Volatile var lastExposureTimeNs: Long = 0L
        private set
    @Volatile var lastRollingShutterSkewNs: Long = 0L
        private set
    @Volatile var lastIso: Int = 0
        private set
    @Volatile var lastSensorTimestampNs: Long = 0L
        private set
    @Volatile var lastExposureProduct: Double = 0.0
        private set
    @Volatile var lastWbRed: Float = 1f
        private set
    @Volatile var lastWbGreen: Float = 1f
        private set
    @Volatile var lastWbBlue: Float = 1f
        private set
    @Volatile var lastRenderedZoomRatio: Float = 1f
        private set
    @Volatile var renderedZoomSampleCount: Long = 0L
        private set
    @Volatile var matchCount: Long = 0L
        private set
    @Volatile var fallbackCount: Long = 0L
        private set

    fun record(
        sensorTsNs: Long,
        expNs: Long,
        rollingShutterSkewNs: Long,
        iso: Int = 0,
        redGain: Float = 0f,
        greenGain: Float = 0f,
        blueGain: Float = 0f,
        renderedZoomRatio: Float = 0f,
        captureRequestGeneration: Long = 0L
    ) {
        if (expNs > 0L) lastExposureTimeNs = expNs
        if (rollingShutterSkewNs > 0L) lastRollingShutterSkewNs = rollingShutterSkewNs
        if (iso > 0) lastIso = iso
        if (sensorTsNs > 0L) lastSensorTimestampNs = sensorTsNs

        val effIso = if (iso > 0) iso else lastIso
        val effExp = if (expNs > 0L) expNs else lastExposureTimeNs
        if (effIso > 0 && effExp > 0L) {
            val product = effIso.toDouble() * (effExp.toDouble() / 1_000_000_000.0)
            lastExposureProduct = if (lastExposureProduct <= 0.0) {
                product
            } else {
                lastExposureProduct + (product - lastExposureProduct) * 0.2
            }
        }

        val validWb = redGain > 0.1f && greenGain > 0.1f && blueGain > 0.1f &&
            redGain.isFinite() && greenGain.isFinite() && blueGain.isFinite()
        if (validWb) {
            lastWbRed += (redGain - lastWbRed) * 0.2f
            lastWbGreen += (greenGain - lastWbGreen) * 0.2f
            lastWbBlue += (blueGain - lastWbBlue) * 0.2f
        }

        val validZoom = renderedZoomRatio.isFinite() && renderedZoomRatio >= 1.0f
        if (validZoom) {
            lastRenderedZoomRatio = renderedZoomRatio
        }

        if (sensorTsNs > 0L && (expNs > 0L || rollingShutterSkewNs > 0L || validZoom || captureRequestGeneration > 0L)) {
            synchronized(lock) {
                val idx = writeIdx
                timestamps[idx] = sensorTsNs
                exposureNs[idx] = expNs
                skewNs[idx] = rollingShutterSkewNs
                isoValues[idx] = iso
                if (validWb) {
                    wbR[idx] = redGain
                    wbG[idx] = greenGain
                    wbB[idx] = blueGain
                } else {
                    wbR[idx] = 1f
                    wbG[idx] = 1f
                    wbB[idx] = 1f
                }
                zoomRatios[idx] = if (validZoom) renderedZoomRatio else 0f
                captureRequestGenerations[idx] = captureRequestGeneration
                if (validZoom) renderedZoomSampleCount++
                writeIdx = (idx + 1) % capacity
            }
        }
    }

    fun lookupExposureTimeNs(imageTimestampNs: Long): Long {
        if (imageTimestampNs > 0L) {
            synchronized(lock) {
                for (i in 0 until capacity) {
                    if (timestamps[i] == imageTimestampNs && exposureNs[i] > 0L) {
                        matchCount++
                        return exposureNs[i]
                    }
                }
            }
        }
        fallbackCount++
        return lastExposureTimeNs
    }

    fun lookupRollingShutterSkewNs(imageTimestampNs: Long): Long {
        if (imageTimestampNs > 0L) {
            synchronized(lock) {
                for (i in 0 until capacity) {
                    if (timestamps[i] == imageTimestampNs && skewNs[i] > 0L) {
                        return skewNs[i]
                    }
                }
            }
        }
        return lastRollingShutterSkewNs
    }

    /** Returns true only when Camera2 supplied a CaptureResult for this exact image timestamp. */
    fun hasCaptureResultForTimestamp(imageTimestampNs: Long): Boolean {
        if (imageTimestampNs <= 0L) return false
        synchronized(lock) {
            return timestamps.any { it == imageTimestampNs }
        }
    }

    /** Returns the exact repeating-request generation associated with this capture-result timestamp. */
    fun lookupCaptureRequestGenerationExact(imageTimestampNs: Long): Long {
        if (imageTimestampNs <= 0L) return 0L
        synchronized(lock) {
            for (i in 0 until capacity) {
                if (timestamps[i] == imageTimestampNs) return captureRequestGenerations[i]
            }
        }
        return 0L
    }

    /** Returns the exact rendered zoom for this frame, or 0 when no matching result exists. */
    fun lookupRenderedZoomRatioExact(imageTimestampNs: Long): Float {
        if (imageTimestampNs <= 0L) return 0f
        synchronized(lock) {
            for (i in 0 until capacity) {
                if (timestamps[i] == imageTimestampNs && zoomRatios[i] >= 1.0f) {
                    return zoomRatios[i]
                }
            }
        }
        return 0f
    }

    /** Returns the hardware zoom ratio rendered for [imageTimestampNs], or [lastRenderedZoomRatio]. */
    fun lookupRenderedZoomRatio(imageTimestampNs: Long): Float {
        if (imageTimestampNs > 0L) {
            synchronized(lock) {
                for (i in 0 until capacity) {
                    if (timestamps[i] == imageTimestampNs && zoomRatios[i] >= 1.0f) {
                        return zoomRatios[i]
                    }
                }
            }
        }
        return lastRenderedZoomRatio
    }

    /** Atomically replaces this ring's entries and latest metadata with [other]'s warmed state. */
    fun replaceFrom(other: PerLensTimingRing) {
        val copyCap = minOf(capacity, other.capacity)
        synchronized(other.lock) {
            synchronized(lock) {
                timestamps.fill(0L)
                exposureNs.fill(0L)
                skewNs.fill(0L)
                isoValues.fill(0)
                wbR.fill(1f)
                wbG.fill(1f)
                wbB.fill(1f)
                zoomRatios.fill(0f)
                captureRequestGenerations.fill(0L)
                System.arraycopy(other.timestamps, 0, timestamps, 0, copyCap)
                System.arraycopy(other.exposureNs, 0, exposureNs, 0, copyCap)
                System.arraycopy(other.skewNs, 0, skewNs, 0, copyCap)
                System.arraycopy(other.isoValues, 0, isoValues, 0, copyCap)
                System.arraycopy(other.wbR, 0, wbR, 0, copyCap)
                System.arraycopy(other.wbG, 0, wbG, 0, copyCap)
                System.arraycopy(other.wbB, 0, wbB, 0, copyCap)
                System.arraycopy(other.zoomRatios, 0, zoomRatios, 0, copyCap)
                System.arraycopy(other.captureRequestGenerations, 0, captureRequestGenerations, 0, copyCap)
                writeIdx = other.writeIdx % capacity
                lastExposureTimeNs = other.lastExposureTimeNs
                lastRollingShutterSkewNs = other.lastRollingShutterSkewNs
                lastIso = other.lastIso
                lastSensorTimestampNs = other.lastSensorTimestampNs
                lastExposureProduct = other.lastExposureProduct
                lastWbRed = other.lastWbRed
                lastWbGreen = other.lastWbGreen
                lastWbBlue = other.lastWbBlue
                lastRenderedZoomRatio = other.lastRenderedZoomRatio
                renderedZoomSampleCount = other.renderedZoomSampleCount
                matchCount = other.matchCount
                fallbackCount = other.fallbackCount
            }
        }
    }

    fun clear() {
        lastExposureTimeNs = 0L
        lastRollingShutterSkewNs = 0L
        lastIso = 0
        lastSensorTimestampNs = 0L
        lastExposureProduct = 0.0
        lastWbRed = 1f
        lastWbGreen = 1f
        lastWbBlue = 1f
        lastRenderedZoomRatio = 1f
        renderedZoomSampleCount = 0L
        matchCount = 0L
        fallbackCount = 0L
        synchronized(lock) {
            timestamps.fill(0L)
            exposureNs.fill(0L)
            skewNs.fill(0L)
            isoValues.fill(0)
            wbR.fill(1f)
            wbG.fill(1f)
            wbB.fill(1f)
            zoomRatios.fill(0f)
            captureRequestGenerations.fill(0L)
            writeIdx = 0
        }
    }
}

/**
 * Holds the first frame of an instant video lens handoff until Camera2 confirms that a
 * post-request frame has the destination lens identity and requested local zoom. The outgoing
 * preview remains on screen while unverified target frames are discarded.
 */
internal class InstantLensFrameHandoffGate(
    private val targetLensKey: String,
    private val expectedZoomRatio: Float,
    private val baselineSensorTimestampNs: Long,
    private val expectedCaptureRequestGeneration: Long,
    private val toleranceLog: Float = 0.02f
) {
    private var committed = false
    private var completed = false

    @Synchronized
    fun markCommitted() {
        committed = true
    }

    @Synchronized
    fun shouldAcceptFrame(
        lensKey: String,
        imageTimestampNs: Long,
        exactRenderedZoomRatio: Float,
        hasCaptureResultForTimestamp: Boolean,
        captureRequestGeneration: Long,
        zoomMetadataAvailable: Boolean,
        appliedZoomRatio: Float
    ): Boolean {
        if (completed || lensKey != targetLensKey) return true
        if (!committed || imageTimestampNs <= baselineSensorTimestampNs ||
            !hasCaptureResultForTimestamp ||
            expectedCaptureRequestGeneration <= 0L ||
            captureRequestGeneration != expectedCaptureRequestGeneration
        ) return false

        // A matching timestamp is not enough: Camera2 may still deliver buffers queued by the
        // previous repeating request after setRepeatingRequest() has returned. Require the exact
        // request tag attached to this handoff before allowing the first target frame through.
        // Prefer zoom metadata from this same result. Applied zoom is only a fallback when the
        // HAL never reports rendered zoom, and only after the request-tag fence has matched.
        val renderedZoom = when {
            exactRenderedZoomRatio.isFinite() && exactRenderedZoomRatio >= 1.0f ->
                exactRenderedZoomRatio
            !zoomMetadataAvailable -> appliedZoomRatio
            else -> return false
        }
        if (!renderedZoom.isFinite() || renderedZoom < 1.0f ||
            !expectedZoomRatio.isFinite() || expectedZoomRatio < 1.0f
        ) return false

        val logError = abs(ln(renderedZoom.toDouble() / expectedZoomRatio.toDouble()))
        if (logError > toleranceLog.toDouble()) return false
        completed = true
        return true
    }

    @Synchronized
    fun isCompleted(): Boolean = completed
}

/**
 * Calibration snapshot for a single physical/logical camera lens.
 */
internal data class PerLensEisCalibration(
    val lensKey: String,
    val focalLengthPx: Float,
    val sensorOrientationDeg: Int,
    val isFrontCamera: Boolean,
    val isTimestampSourceRealtime: Boolean,
    val width: Int = 1920,
    val height: Int = 1080,
    val zoomRatio: Float = 1.0f,
    val baseCropZoom: Float = 1.25f,
    val maxCropZoom: Float = 1.25f,
    val positionLockEnabled: Boolean = false,
    val maxRollRadians: Float = Math.toRadians(3.8).toFloat()
) {
    fun toEisConfig(
        overrideWidth: Int = width,
        overrideHeight: Int = height,
        overrideZoom: Float = zoomRatio
    ): EisConfig = EisConfig(
        width = overrideWidth.coerceAtLeast(16),
        height = overrideHeight.coerceAtLeast(16),
        sensorOrientationDegrees = sensorOrientationDeg,
        isFrontCamera = isFrontCamera,
        focalLengthPx = focalLengthPx.coerceAtLeast(1f),
        zoomRatio = overrideZoom.coerceAtLeast(1.0f),
        baseCropZoom = baseCropZoom,
        maxCropZoom = maxCropZoom.coerceAtLeast(baseCropZoom),
        positionLockEnabled = positionLockEnabled,
        maxRollRadians = maxRollRadians
    )
}

/**
 * Independent EIS+ stabilization context owned by a single lens (Main OR Ultra-Wide).
 *
 * Each context keeps its own:
 * - [EisClockSynchronizer] (timestamp domain bridge)
 * - [EisLookaheadStabilizer] (pose history, rolling-shutter deltas, Gaussian smoothing, crop)
 * - [EisStabilizerEngine] (fallback when disabled/flushing)
 * - Sequence counter and rolling-shutter skew tracking
 * - Pre-warmed frame count so Instant Switch knows stabilization is hot on frame 0
 */
internal class PerLensEisState(
    val lookaheadDepth: Int = EisLookaheadStabilizer.DEFAULT_LOOKAHEAD_FRAMES
) {
    val clockSync = EisClockSynchronizer(timestampSourceRealtime = false)
    val lookahead = EisLookaheadStabilizer(lookaheadDepth)
    val fallbackEngine = EisStabilizerEngine()

    @Volatile var calibration: PerLensEisCalibration? = null
    @Volatile var sequenceCounter: Long = 0L
    @Volatile var prewarmedFrames: Long = 0L
    @Volatile var isPrewarmed: Boolean = false
    @Volatile var lastTransform: EisFrameTransform = EisFrameTransform()
    @Volatile var lastRollingShutterSkewNs: Long = 0L
    @Volatile var lastMotionTimestampNs: Long = 0L
    @Volatile var lastExposureTimeNs: Long = 0L
    @Volatile var lastMatchedFrameOk: Boolean = true
    @Volatile var transformMismatchCount: Long = 0L
    @Volatile var activeFrames: Long = 0L
    @Volatile var rejectedFrames: Long = 0L
    @Volatile var lastFailureReason: String? = null
    @Volatile var lastClockRealtime: Boolean = false

    fun updateCalibration(next: PerLensEisCalibration) {
        val prev = calibration
        calibration = next
        lastClockRealtime = next.isTimestampSourceRealtime
        if (prev == null || prev.isTimestampSourceRealtime != next.isTimestampSourceRealtime) {
            clockSync.setTimestampSourceRealtime(next.isTimestampSourceRealtime)
        }
        // Only reset if the sensor orientation or clock source genuinely changed for the SAME key.
        if (prev != null &&
            prev.lensKey == next.lensKey &&
            (prev.sensorOrientationDeg != next.sensorOrientationDeg ||
                prev.isFrontCamera != next.isFrontCamera ||
                prev.isTimestampSourceRealtime != next.isTimestampSourceRealtime)
        ) {
            reset()
        }
    }

    fun reset() {
        clockSync.reset()
        lookahead.reset()
        fallbackEngine.reset()
        sequenceCounter = 0L
        prewarmedFrames = 0L
        isPrewarmed = false
        lastTransform.setIdentity()
        lastRollingShutterSkewNs = 0L
        lastMotionTimestampNs = 0L
        lastExposureTimeNs = 0L
        lastMatchedFrameOk = true
        transformMismatchCount = 0L
        activeFrames = 0L
        rejectedFrames = 0L
        lastFailureReason = null
    }
}

/**
 * Coordinates independent continuous EIS+ stabilization across TWO lenses simultaneously
 * (e.g., Main 1x and Ultra-Wide 0.7x) so switching lenses never resets stabilization or
 * introduces the 7-frame lookahead delay.
 *
 * Key design (zero extra 4K pixel copies for the standby lens):
 * - While the standby lens streams in the background, lightweight CaptureResult metadata
 *   (SENSOR_TIMESTAMP, exposureTimeNs, rollingShutterSkewNs) continuously feeds
 *   [ingestBackgroundFrameMetadata].
 * - That integrates REAL gyro motion quaternions, rolling-shutter 12-row deltas, smoothed
 *   poses, and crop envelope inside the standby lens's independent [EisLookaheadStabilizer]
 *   and its own isolated [EisClockSynchronizer].
 * - Active rendered frames ALWAYS map timestamps through the active lens's OWN [PerLensEisState.clockSync]
 *   and evaluate through [emitForActiveLens] / [emitImmediateForPrewarmedFrame], eliminating
 *   cross-lens timestamp epoch corruption and split-brain EIS+ state.
 * - When [switchActiveLens] is called, the coordinator performs an O(1) active-pointer swap
 *   with ZERO reset and ZERO lookahead flush on the incoming lens — so frame 0 after switch
 *   is already stabilized with full motion history!
 */
internal class DualLensEisCoordinator(
    private val defaultLookaheadDepth: Int = EisLookaheadStabilizer.DEFAULT_LOOKAHEAD_FRAMES
) {
    private val statesLock = Any()
    private val states = LinkedHashMap<String, PerLensEisState>(4)

    @Volatile var activeLensKey: String = ""
        private set

    @Volatile var lastSwitchElapsedNs: Long = 0L
        private set

    @Volatile var seamlessSwitchCount: Long = 0L
        private set

    @Volatile var coldSwitchCount: Long = 0L
        private set

    fun getOrCreateState(lensKey: String): PerLensEisState {
        synchronized(statesLock) {
            return states.getOrPut(lensKey) {
                // Keep at most 2-3 lens states to stay strictly bounded in memory.
                if (states.size >= 3) {
                    val evictKey = states.keys.firstOrNull { it != activeLensKey && it != lensKey }
                    if (evictKey != null) states.remove(evictKey)
                }
                PerLensEisState(defaultLookaheadDepth)
            }
        }
    }

    fun registerLens(calibration: PerLensEisCalibration) {
        val state = getOrCreateState(calibration.lensKey)
        state.updateCalibration(calibration)
        if (activeLensKey.isEmpty()) {
            activeLensKey = calibration.lensKey
        }
    }

    fun setActiveLens(calibration: PerLensEisCalibration): PerLensEisState {
        val state = getOrCreateState(calibration.lensKey)
        state.updateCalibration(calibration)
        activeLensKey = calibration.lensKey
        return state
    }

    fun activeState(): PerLensEisState? {
        val key = activeLensKey
        return if (key.isNotEmpty()) getOrCreateState(key) else null
    }

    fun standbyState(): Pair<String, PerLensEisState>? = synchronized(statesLock) {
        val active = activeLensKey
        val entry = states.entries.firstOrNull { it.key != active }
        if (entry != null) entry.key to entry.value else null
    }

    fun stateFor(lensKey: String): PerLensEisState? = synchronized(statesLock) { states[lensKey] }

    /**
     * Continuously pre-warms the background (standby) lens's EIS+ stabilizer using lightweight
     * CaptureResult metadata and live gyro samples — zero 4K pixel copies required.
     *
     * Maintains a rolling pre-warmed window of real gyro-integrated poses so that the very
     * first frame delivered after switching to this lens is immediately stabilized.
     */
    fun ingestBackgroundFrameMetadata(
        lensKey: String,
        frameTimestampNs: Long,
        exposureTimeNs: Long,
        rollingShutterSkewNs: Long,
        sensorElapsedRealtimeNs: Long,
        integrateSignedFn: (fromNs: Long, toNs: Long, outDeltaRad: DoubleArray) -> Boolean,
        targetDepth: Int = defaultLookaheadDepth
    ): Boolean {
        if (lensKey.isBlank() || frameTimestampNs <= 0L) return false
        val state = synchronized(statesLock) { states[lensKey] } ?: return false
        val cal = state.calibration ?: return false

        val motionTsNs = state.clockSync.mapToMotionTimestampNs(
            imageTimestampNs = frameTimestampNs,
            realtimeAtIngestNs = sensorElapsedRealtimeNs,
            exposureTimeNs = exposureTimeNs,
            rollingShutterSkewNs = rollingShutterSkewNs
        )
        synchronized(state) {
            val seq = ++state.sequenceCounter
            val accepted = state.lookahead.enqueueFrame(
                sequenceId = seq,
                frameTimestampNs = frameTimestampNs,
                motionTimestampNs = motionTsNs,
                exposureTimeNs = exposureTimeNs,
                rollingShutterSkewNs = rollingShutterSkewNs
            )
            if (!accepted) {
                state.rejectedFrames++
                state.lastFailureReason = "OUT_OF_ORDER_OR_DUPLICATE_BG_FRAME"
                return false
            }

            state.lastMotionTimestampNs = motionTsNs
            state.lastExposureTimeNs = exposureTimeNs
            state.lastRollingShutterSkewNs = rollingShutterSkewNs
            state.prewarmedFrames++

            // Keep the lookahead queue perpetually warm at targetDepth by continuously solving
            // and advancing older metadata entries with real gyro integration!
            val keepWarm = targetDepth.coerceAtLeast(1)
            while (state.lookahead.pendingEmitCount >= keepWarm) {
                val tx = state.lookahead.emitNext(
                    config = cal.toEisConfig(),
                    flushing = false,
                    integrateSignedFn = integrateSignedFn
                )
                state.lastTransform = tx
                state.isPrewarmed = true
                if (tx.active && !tx.holding) {
                    state.lastFailureReason = null
                }
            }
            if (!state.isPrewarmed && state.lookahead.pendingEmitCount >= (keepWarm - 1).coerceAtLeast(1)) {
                state.isPrewarmed = true
            }
            return true
        }
    }

    /**
     * Switches the active EIS+ context in O(1) without resetting either lens.
     *
     * Returns `true` if the target lens was already pre-warmed (zero stabilization delay!),
     * `false` if it was cold (first frame on an unwarmed lens).
     */
    fun switchActiveLens(targetCalibration: PerLensEisCalibration): Boolean {
        val startNs = System.nanoTime()
        val prevKey = activeLensKey
        val targetState = getOrCreateState(targetCalibration.lensKey)
        targetState.updateCalibration(targetCalibration)
        val warm = targetState.isPrewarmed ||
            targetState.lookahead.pendingEmitCount >= (defaultLookaheadDepth - 2).coerceAtLeast(2)
        activeLensKey = targetCalibration.lensKey
        if (prevKey != targetCalibration.lensKey) {
            if (warm) {
                seamlessSwitchCount++
                targetState.lastFailureReason = null
            } else {
                coldSwitchCount++
                targetState.lastFailureReason = "COLD_WARMING"
            }
        }
        lastSwitchElapsedNs = (System.nanoTime() - startNs).coerceAtLeast(0L)
        return warm
    }

    /**
     * Unified per-lens EIS+ evaluation for a real rendered frame on the active lens.
     * ALWAYS maps [frameTimestampNs] through the target lens's OWN isolated [PerLensEisState.clockSync]
     * so switching between sensors with different timestamp epochs or clock sources can NEVER
     * corrupt or freeze either lens's stabilization state.
     */
    fun emitForActiveLens(
        calibration: PerLensEisCalibration,
        frameTimestampNs: Long,
        realtimeAtIngestNs: Long,
        exposureTimeNs: Long,
        rollingShutterSkewNs: Long,
        integrateSignedFn: (fromNs: Long, toNs: Long, outDeltaRad: DoubleArray) -> Boolean
    ): Pair<PerLensEisState, EisFrameTransform> {
        val state = setActiveLens(calibration)
        val motionTsNs = state.clockSync.mapToMotionTimestampNs(
            imageTimestampNs = frameTimestampNs,
            realtimeAtIngestNs = realtimeAtIngestNs,
            exposureTimeNs = exposureTimeNs,
            rollingShutterSkewNs = rollingShutterSkewNs
        )
        val tx = emitImmediateForPrewarmedFrame(
            state = state,
            config = calibration.toEisConfig(),
            frameTimestampNs = frameTimestampNs,
            motionTimestampNs = motionTsNs,
            exposureTimeNs = exposureTimeNs,
            rollingShutterSkewNs = rollingShutterSkewNs,
            integrateSignedFn = integrateSignedFn
        )
        return state to tx
    }

    /**
     * Evaluates the stabilized transform for a real rendered frame on the active lens.
     * When the lens was pre-warmed in the background, [EisLookaheadStabilizer] already has
     * full past+future gyro history so stabilization begins on frame 0 without waiting 7 frames!
     */
    fun emitImmediateForPrewarmedFrame(
        state: PerLensEisState,
        config: EisConfig,
        frameTimestampNs: Long,
        motionTimestampNs: Long,
        exposureTimeNs: Long,
        rollingShutterSkewNs: Long,
        integrateSignedFn: (fromNs: Long, toNs: Long, outDeltaRad: DoubleArray) -> Boolean
    ): EisFrameTransform {
        synchronized(state) {
            val seq = ++state.sequenceCounter
            val accepted = state.lookahead.enqueueFrame(
                sequenceId = seq,
                frameTimestampNs = frameTimestampNs,
                motionTimestampNs = motionTimestampNs,
                exposureTimeNs = exposureTimeNs,
                rollingShutterSkewNs = rollingShutterSkewNs
            )
            if (!accepted) {
                state.rejectedFrames++
                state.lastFailureReason = "OUT_OF_ORDER_OR_DUPLICATE_FRAME"
                return state.lastTransform
            }
            state.lastMotionTimestampNs = motionTimestampNs
            state.lastExposureTimeNs = exposureTimeNs
            state.lastRollingShutterSkewNs = rollingShutterSkewNs

            // Emit the exact newly enqueued frame using the lens's isolated gyro pose history so
            // there is NO 7-frame stall, NO 87 MB 4K backlog, and NO latency jump across lens switches!
            val tx = state.lookahead.emitLatestExact(
                config = config,
                integrateSignedFn = integrateSignedFn
            )
            val exactMatch = tx.matchedFrameTimestampNs == frameTimestampNs
            state.lastMatchedFrameOk = exactMatch
            if (!exactMatch) {
                state.transformMismatchCount++
                state.lastFailureReason = "FRAME_TIMESTAMP_MISMATCH"
            } else if (tx.holding) {
                state.lastFailureReason = "GYRO_GAP_HOLD"
            } else if (!tx.active) {
                state.lastFailureReason = "WARMING_POSE_HISTORY"
            } else {
                state.activeFrames++
                state.lastFailureReason = null
            }
            state.lastTransform = tx
            state.isPrewarmed = true
            return tx
        }
    }

    /**
     * Honest runtime status string + optional failure reason for a lens.
     * Never reports ACTIVE unless transforms were genuinely computed and applied.
     */
    fun statusForLens(
        state: PerLensEisState?,
        eisEnabled: Boolean,
        gyroActive: Boolean,
        focalLengthPx: Float
    ): Pair<String, String?> {
        if (!eisEnabled) return "DISABLED" to null
        if (!gyroActive) return "FAILED" to "NO_GYRO"
        if (focalLengthPx <= 1f) return "FAILED" to "LOW_FOCAL_LENGTH"
        if (state == null) return "FAILED" to "LENS_UNREGISTERED"
        val tx = state.lastTransform
        return when {
            tx.active && !tx.holding -> "ACTIVE" to null
            tx.holding -> "HOLDING" to (state.lastFailureReason ?: "GYRO_GAP_HOLD")
            state.activeFrames > 0L -> "HOLDING" to (state.lastFailureReason ?: "STALE_TRANSFORM")
            state.isPrewarmed || state.prewarmedFrames > 0L -> "WARMING" to (state.lastFailureReason ?: "AWAITING_FRAME")
            state.rejectedFrames > 0L -> "FAILED" to (state.lastFailureReason ?: "FRAMES_REJECTED")
            else -> "WARMING" to "COLD_WARMING"
        }
    }

    fun resetAll() {
        synchronized(statesLock) {
            states.values.forEach { it.reset() }
        }
    }

    fun clearAll() {
        synchronized(statesLock) {
            states.values.forEach { it.reset() }
            states.clear()
            activeLensKey = ""
        }
    }
}

/**
 * Matches exposure brightness and white-balance smoothly across a physical lens handoff so
 * switching between Main (e.g., f/1.8) and Ultra-Wide (e.g., f/2.2) does not flash brighter,
 * darker, warmer, or cooler in preview or encoded video.
 */
internal class LensExposureAndColorMatcher {
    @Volatile private var gainOffset: Float = 1.0f
    @Volatile private var redTrim: Float = 1.0f
    @Volatile private var greenTrim: Float = 1.0f
    @Volatile private var blueTrim: Float = 1.0f

    fun captureTransitionTrim(
        fromTiming: PerLensTimingRing?,
        toTiming: PerLensTimingRing?
    ) {
        if (fromTiming == null || toTiming == null) {
            reset()
            return
        }
        val fromProd = fromTiming.lastExposureProduct
        val toProd = toTiming.lastExposureProduct
        if (fromProd > 1e-7 && toProd > 1e-7) {
            // Gentle EV trim (clamped strictly to +-0.35 stops so noise never explodes).
            val ratio = (fromProd / toProd).toFloat().coerceIn(0.78f, 1.28f)
            // Soften toward unity to keep natural camera science intact.
            gainOffset = (1.0f + (ratio - 1.0f) * 0.55f).coerceIn(0.85f, 1.18f)
        } else {
            gainOffset = 1.0f
        }

        val fr = fromTiming.lastWbRed; val fg = fromTiming.lastWbGreen; val fb = fromTiming.lastWbBlue
        val tr = toTiming.lastWbRed; val tg = toTiming.lastWbGreen; val tb = toTiming.lastWbBlue
        if (fr > 0.2f && fg > 0.2f && fb > 0.2f && tr > 0.2f && tg > 0.2f && tb > 0.2f) {
            redTrim = (1.0f + ((fr / tr) - 1.0f) * 0.40f).coerceIn(0.90f, 1.12f)
            greenTrim = (1.0f + ((fg / tg) - 1.0f) * 0.40f).coerceIn(0.94f, 1.06f)
            blueTrim = (1.0f + ((fb / tb) - 1.0f) * 0.40f).coerceIn(0.90f, 1.12f)
        } else {
            redTrim = 1.0f; greenTrim = 1.0f; blueTrim = 1.0f
        }
    }

    /**
     * Prefers aperture-normalized EV100 and temperature/tint-normalized RGGB WB matching from
     * prewarmed [Prewarmed3AState] snapshots (with conservative CCM diagonal bias when available),
     * falling back cleanly to [captureTransitionTrim] when prewarmed 3A states are absent.
     */
    fun captureTransitionTrimFrom3A(
        from3A: Prewarmed3AState?,
        to3A: Prewarmed3AState?,
        fromTiming: PerLensTimingRing? = null,
        toTiming: PerLensTimingRing? = null
    ): CrossLens3ATrim {
        if (from3A == null || to3A == null ||
            from3A.rawExposureProduct <= 1e-7 || to3A.rawExposureProduct <= 1e-7
        ) {
            captureTransitionTrim(fromTiming, toTiming)
            return CrossLens3ATrim(
                gainOffset = gainOffset,
                redTrim = redTrim,
                greenTrim = greenTrim,
                blueTrim = blueTrim,
                evDeltaStops = 0f,
                usedPrewarmed3A = false,
                usedApertureNormalization = false
            )
        }
        val trim = CrossLens3AMatcher.computeTransitionTrim(from3A, to3A)
        val ccmBias = CrossLens3AMatcher.computeCcmDiagonalRatio(
            from3A.colorTransformMatrix,
            to3A.colorTransformMatrix
        )
        gainOffset = trim.gainOffset
        if (ccmBias != null) {
            // Apply subtle 30% CCM diagonal alignment so differing sensor color filters match gently.
            val rBias = 1.0f + (ccmBias[0] - 1.0f) * 0.30f
            val gBias = 1.0f + (ccmBias[1] - 1.0f) * 0.30f
            val bBias = 1.0f + (ccmBias[2] - 1.0f) * 0.30f
            redTrim = (trim.redTrim * rBias).coerceIn(0.84f, 1.19f)
            greenTrim = (trim.greenTrim * gBias).coerceIn(0.92f, 1.09f)
            blueTrim = (trim.blueTrim * bBias).coerceIn(0.84f, 1.19f)
        } else {
            redTrim = trim.redTrim
            greenTrim = trim.greenTrim
            blueTrim = trim.blueTrim
        }
        return trim
    }

    /** Returns smoothly decaying exposure gain trim for normalized transition progress [0..1]. */
    fun gainAt(progress: Float): Float {
        val p = progress.coerceIn(0f, 1f)
        // Smooth ease-out decay toward 1.0 as the target sensor's own AE settles.
        val remain = (1f - p) * (1f - p)
        return 1.0f + (gainOffset - 1.0f) * remain
    }

    fun rgbGainAt(progress: Float, outRgb: FloatArray) {
        val p = progress.coerceIn(0f, 1f)
        val remain = (1f - p) * (1f - p)
        outRgb[0] = 1.0f + (redTrim - 1.0f) * remain
        outRgb[1] = 1.0f + (greenTrim - 1.0f) * remain
        outRgb[2] = 1.0f + (blueTrim - 1.0f) * remain
    }

    val currentGainOffset: Float get() = gainOffset
    val currentRedTrim: Float get() = redTrim
    val currentGreenTrim: Float get() = greenTrim
    val currentBlueTrim: Float get() = blueTrim

    fun reset() {
        gainOffset = 1.0f
        redTrim = 1.0f
        greenTrim = 1.0f
        blueTrim = 1.0f
    }
}

/**
 * Shared state snapshot for GPU preview + encoder seamless lens transition rendering.
 */
internal class SeamlessTransitionState(
    @JvmField var active: Boolean = false,
    @JvmField var scale: Float = 1.0f,
    @JvmField var exposureGain: Float = 1.0f,
    @JvmField var rgbR: Float = 1.0f,
    @JvmField var rgbG: Float = 1.0f,
    @JvmField var rgbB: Float = 1.0f
)

/**
 * OPPO-style 500 ms frame-based optical handoff interpolator shared by both the live preview
 * and the encoded MP4 shader pipeline so 0.7x <-> 1x feels like a single continuous zoom lens.
 *
 * Stages:
 * 1. [TransitionStage.AWAITING_FIRST_FRAME]: holds matched gain/WB/scale at t = 0 until the
 *    first valid frame from the incoming physical sensor arrives (with a bounded safety timeout
 *    so a stalled sensor never freezes the preview).
 * 2. [TransitionStage.SETTLING]: advances strictly monotonically over [durationMs] (500 ms)
 *    using actual sensor frame timestamps when available, falling back to monotonic `nowNs`.
 * 3. [TransitionStage.IDLE]: restores exact unity uniforms (1.0f).
 *
 * Uses zero per-frame allocations and log-space zoom settling with exposure/WB matching.
 */
internal class SeamlessLensTransitionEngine(
    private val durationMs: Long = ZoomStopAnimationDurationMillis.toLong()
) {
    enum class TransitionStage { IDLE, AWAITING_FIRST_FRAME, SETTLING }

    private val matcher = LensExposureAndColorMatcher()
    private val rgbScratch = FloatArray(3)

    @Volatile private var startTimeNs: Long = 0L
    @Volatile private var triggerTimeNs: Long = 0L
    @Volatile private var startFrameTimestampNs: Long = 0L
    @Volatile private var startScale: Float = 1.0f
    @Volatile private var stage: TransitionStage = TransitionStage.IDLE
    @Volatile private var lastDirectionZoomIn: Boolean = true

    val isActive: Boolean get() = stage != TransitionStage.IDLE
    val currentStage: TransitionStage get() = stage
    val isAwaitingFirstFrame: Boolean get() = stage == TransitionStage.AWAITING_FIRST_FRAME
    val appliedGainOffset: Float get() = matcher.currentGainOffset
    val appliedRedTrim: Float get() = matcher.currentRedTrim
    val appliedGreenTrim: Float get() = matcher.currentGreenTrim
    val appliedBlueTrim: Float get() = matcher.currentBlueTrim

    fun trigger(
        fromEquivalentZoom: Float,
        toEquivalentZoom: Float,
        fromTiming: PerLensTimingRing? = null,
        toTiming: PerLensTimingRing? = null,
        nowNs: Long = System.nanoTime(),
        animateScale: Boolean = true,
        awaitFirstFrame: Boolean = false,
        startScaleOverride: Float? = null,
        from3A: Prewarmed3AState? = null,
        to3A: Prewarmed3AState? = null
    ) {
        val zoomingIn = toEquivalentZoom >= fromEquivalentZoom
        lastDirectionZoomIn = zoomingIn
        // When the unified zoom timeline already drives continuous FOV-matched Camera2 zoom,
        // keep shader scale locked at 1.0 (or apply exact live-zoom compensation when a pre-warmed
        // candidate commits mid-curve) while retaining smooth exposure/WB gain matching across sensors.
        startScale = when {
            startScaleOverride != null && startScaleOverride.isFinite() && startScaleOverride > 0f ->
                startScaleOverride.coerceIn(0.90f, 1.12f)
            !animateScale -> 1.0f
            zoomingIn -> 1.032f
            else -> 0.972f
        }
        if (from3A != null && to3A != null) {
            matcher.captureTransitionTrimFrom3A(from3A, to3A, fromTiming, toTiming)
        } else {
            matcher.captureTransitionTrim(fromTiming, toTiming)
        }
        triggerTimeNs = nowNs
        startTimeNs = nowNs
        startFrameTimestampNs = 0L
        stage = if (awaitFirstFrame) TransitionStage.AWAITING_FIRST_FRAME else TransitionStage.SETTLING
    }

    /**
     * Anchors the transition timeline to the exact first valid frame delivered by the incoming
     * physical sensor so pipeline latency never eats into the 500 ms curve.
     */
    fun onIncomingFramePresented(
        frameTimestampNs: Long,
        nowNs: Long = System.nanoTime()
    ): Boolean {
        if (stage != TransitionStage.AWAITING_FIRST_FRAME) return false
        startTimeNs = nowNs
        startFrameTimestampNs = if (frameTimestampNs > 0L) frameTimestampNs else 0L
        stage = TransitionStage.SETTLING
        return true
    }

    /**
     * Evaluates current transition uniforms into [outState] with zero heap allocations.
     * Pass [frameTimestampNs] from the rendered sensor frame to drive timing directly from
     * hardware frame timestamps (30 fps / 60 fps lockstep) rather than arbitrary delays.
     */
    fun sample(
        outState: SeamlessTransitionState,
        nowNs: Long = System.nanoTime(),
        frameTimestampNs: Long = 0L
    ): SeamlessTransitionState {
        val curStage = stage
        if (curStage == TransitionStage.IDLE) {
            return writeIdentity(outState)
        }

        if (curStage == TransitionStage.AWAITING_FIRST_FRAME) {
            if (frameTimestampNs > 0L) {
                onIncomingFramePresented(frameTimestampNs, nowNs)
            } else if ((nowNs - triggerTimeNs).coerceAtLeast(0L) >= MAX_FRAME_HOLD_NS) {
                // Bounded safety release so preview never freezes if the incoming sensor stalls.
                startTimeNs = nowNs
                startFrameTimestampNs = 0L
                stage = TransitionStage.SETTLING
            } else {
                // Hold matched t = 0 state cleanly until the first valid incoming frame arrives.
                return writeAtEased(outState, 0f)
            }
        }

        val durationNs = durationMs.coerceAtLeast(1L) * 1_000_000L
        val wallElapsedNs = (nowNs - startTimeNs).coerceAtLeast(0L)
        val sensorElapsedNs = if (startFrameTimestampNs > 0L && frameTimestampNs >= startFrameTimestampNs) {
            frameTimestampNs - startFrameTimestampNs
        } else {
            -1L
        }
        // Guard against cross-lens clock epoch mismatches snapping the 500 ms curve straight to unity.
        val elapsedNs = if (sensorElapsedNs in 0L..(durationNs * 4L)) {
            sensorElapsedNs
        } else {
            wallElapsedNs
        }
        val linearT = (elapsedNs.toDouble() / durationNs.toDouble()).toFloat().coerceIn(0f, 1f)
        if (linearT >= 1f) {
            stage = TransitionStage.IDLE
            return writeIdentity(outState)
        }
        // Smooth flagship ease-out cubic curve matching PathInterpolator(0.22, 0, 0, 1).
        val eased = easeOutFlagship(linearT)
        return writeAtEased(outState, eased)
    }

    private fun writeIdentity(outState: SeamlessTransitionState): SeamlessTransitionState {
        outState.active = false
        outState.scale = 1.0f
        outState.exposureGain = 1.0f
        outState.rgbR = 1.0f
        outState.rgbG = 1.0f
        outState.rgbB = 1.0f
        return outState
    }

    private fun writeAtEased(outState: SeamlessTransitionState, eased: Float): SeamlessTransitionState {
        outState.active = true
        outState.scale = exp(ln(startScale.toDouble()) * (1.0 - eased)).toFloat()
            .coerceIn(0.95f, 1.06f)
        outState.exposureGain = matcher.gainAt(eased)
        matcher.rgbGainAt(eased, rgbScratch)
        outState.rgbR = rgbScratch[0]
        outState.rgbG = rgbScratch[1]
        outState.rgbB = rgbScratch[2]
        return outState
    }

    fun cancel() {
        stage = TransitionStage.IDLE
        startFrameTimestampNs = 0L
        matcher.reset()
    }

    companion object {
        /** Maximum time to hold the outgoing frame waiting for the incoming sensor's first valid frame. */
        const val MAX_FRAME_HOLD_NS: Long = 160_000_000L

        /** Exact monotonic ease-out curve matching cubic-bezier(0.22, 0.0, 0.0, 1.0). */
        fun easeOutFlagship(t: Float): Float = evaluateZoomBezier(t)
    }
}

/**
 * Monitors thermal status, JVM/native memory pressure, and rolling GPU frame time
 * to shed non-destructive overhead during 4K dual-lens recording — NEVER disables the
 * standby lens and NEVER lowers 4K recording resolution.
 */
internal class ThermalAndMemoryAdaptiveGovernor {
    enum class PressureTier { NORMAL, ELEVATED, CRITICAL }

    @Volatile private var thermalStatus: Int = 0 // PowerManager.THERMAL_STATUS_NONE
    @Volatile private var avgGpuMs: Float = 0f
    @Volatile private var maxHeapRatio: Float = 0f
    @Volatile var currentTier: PressureTier = PressureTier.NORMAL
        private set

    fun updateThermalStatus(status: Int) {
        thermalStatus = status.coerceAtLeast(0)
        recomputeTier()
    }

    fun recordGpuFrameTimeMs(frameMs: Float) {
        if (!frameMs.isFinite() || frameMs < 0f) return
        avgGpuMs = if (avgGpuMs <= 0f) frameMs else avgGpuMs + (frameMs - avgGpuMs) * 0.12f
        recomputeTier()
    }

    fun updateMemoryUsage(usedBytes: Long, maxBytes: Long) {
        if (maxBytes <= 0L) return
        maxHeapRatio = (usedBytes.toFloat() / maxBytes.toFloat()).coerceIn(0f, 1f)
        recomputeTier()
    }

    private fun recomputeTier() {
        currentTier = when {
            thermalStatus >= 3 || avgGpuMs > 29f || maxHeapRatio > 0.88f -> PressureTier.CRITICAL
            thermalStatus >= 2 || avgGpuMs > 24f || maxHeapRatio > 0.76f -> PressureTier.ELEVATED
            else -> PressureTier.NORMAL
        }
    }

    /**
     * Maximum idle 4K YuvFrameSlots retained in pool.
     * Drops excess spare memory under pressure without affecting active lookahead or standby lens.
     */
    fun maxRecycledSlots(isUhd: Boolean): Int = when (currentTier) {
        PressureTier.NORMAL -> if (isUhd) 9 else 12
        PressureTier.ELEVATED -> if (isUhd) 6 else 9
        PressureTier.CRITICAL -> if (isUhd) 4 else 6
    }

    /**
     * Decimation interval for background EIS+ metadata updates:
     * 1 = every frame (30 Hz full rate), 2 = every 2nd frame (15 Hz) only under critical thermal load.
     */
    fun standbyEisMetadataStride(): Int = when (currentTier) {
        PressureTier.CRITICAL -> 2
        else -> 1
    }

    /** Keep GL error polling strictly off hot path when elevated or critical. */
    fun glErrorCheckInterval(): Long = when (currentTier) {
        PressureTier.NORMAL -> 60L
        PressureTier.ELEVATED -> 240L
        PressureTier.CRITICAL -> 600L
    }

    /** Adaptive local shadow sampling cadence (lower CPU cost under thermal load). */
    fun spatialAnalysisIntervalMs(): Long = when (currentTier) {
        PressureTier.NORMAL -> 100L
        PressureTier.ELEVATED -> 200L
        PressureTier.CRITICAL -> 350L
    }

    /** Never disables the standby lens or lowers 4K resolution. */
    val shouldKeepStandbyLensWarm: Boolean get() = true
    val shouldPreserveFullResolution: Boolean get() = true
}
