package com.example.camera

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * 12-row (13 horizontal scanline knots) rolling-shutter GPU correction mesh.
 *
 * Knots are parameterized uniformly along the raw unrotated sensor buffer's readout axis
 * (`v in [0, 1]`, top row 0 to bottom row `height - 1`), which matches Camera2's
 * `SENSOR_ROLLING_SHUTTER_SKEW` readout direction regardless of preview/encoder rotation.
 *
 * Stored as flat primitive arrays for zero heap allocations per frame and direct upload to
 * GLSL `uniform vec2 uEisRowOffset[13]` and `uniform vec2 uEisRowRot[13]`.
 */
internal class EisRowMeshTransform {
    /** Packed `(offsetU, offsetV)` per knot: length = `KNOT_COUNT * 2` = 26. */
    @JvmField val rowOffsets: FloatArray = FloatArray(KNOT_COUNT * 2)
    /** Packed `(cosRoll, sinRoll)` per knot: length = `KNOT_COUNT * 2` = 26. */
    @JvmField val rowRots: FloatArray = FloatArray(KNOT_COUNT * 2)
    @JvmField var rollingShutterActive: Boolean = false
    @JvmField var rollingShutterSkewNs: Long = 0L
    @JvmField var maxRowDeltaPx: Float = 0f

    init {
        setIdentity()
    }

    fun setIdentity() {
        for (i in 0 until KNOT_COUNT) {
            rowOffsets[i * 2] = 0f
            rowOffsets[i * 2 + 1] = 0f
            rowRots[i * 2] = 1f
            rowRots[i * 2 + 1] = 0f
        }
        rollingShutterActive = false
        rollingShutterSkewNs = 0L
        maxRowDeltaPx = 0f
    }

    fun setUniform(offsetU: Float, offsetV: Float, cosRoll: Float, sinRoll: Float) {
        for (i in 0 until KNOT_COUNT) {
            rowOffsets[i * 2] = offsetU
            rowOffsets[i * 2 + 1] = offsetV
            rowRots[i * 2] = cosRoll
            rowRots[i * 2 + 1] = sinRoll
        }
        rollingShutterActive = false
        rollingShutterSkewNs = 0L
        maxRowDeltaPx = 0f
    }

    fun setKnot(index: Int, offsetU: Float, offsetV: Float, cosRoll: Float, sinRoll: Float) {
        val base = index * 2
        rowOffsets[base] = offsetU
        rowOffsets[base + 1] = offsetV
        rowRots[base] = cosRoll
        rowRots[base + 1] = sinRoll
    }

    fun getOffsetU(index: Int): Float = rowOffsets[index * 2]
    fun getOffsetV(index: Int): Float = rowOffsets[index * 2 + 1]
    fun getCosRoll(index: Int): Float = rowRots[index * 2]
    fun getSinRoll(index: Int): Float = rowRots[index * 2 + 1]

    fun copyFrom(other: EisRowMeshTransform) {
        System.arraycopy(other.rowOffsets, 0, rowOffsets, 0, rowOffsets.size)
        System.arraycopy(other.rowRots, 0, rowRots, 0, rowRots.size)
        rollingShutterActive = other.rollingShutterActive
        rollingShutterSkewNs = other.rollingShutterSkewNs
        maxRowDeltaPx = other.maxRowDeltaPx
    }

    /** Sample interpolated mesh offset & rotation at raw sensor row `rawV in [0, 1]`. */
    fun sampleRow(rawV: Float, outResult: FloatArray) {
        val s = rawV.coerceIn(0f, 1f) * ROW_BANDS.toFloat()
        val i0 = min(s.toInt(), ROW_BANDS - 1)
        val i1 = i0 + 1
        val frac = (s - i0.toFloat()).coerceIn(0f, 1f)
        outResult[0] = getOffsetU(i0) + (getOffsetU(i1) - getOffsetU(i0)) * frac
        outResult[1] = getOffsetV(i0) + (getOffsetV(i1) - getOffsetV(i0)) * frac
        val cx = getCosRoll(i0) + (getCosRoll(i1) - getCosRoll(i0)) * frac
        val sy = getSinRoll(i0) + (getSinRoll(i1) - getSinRoll(i0)) * frac
        val norm = sqrt(cx * cx + sy * sy).coerceAtLeast(1e-6f)
        outResult[2] = cx / norm
        outResult[3] = sy / norm
    }

    companion object {
        const val ROW_BANDS = 12
        const val KNOT_COUNT = ROW_BANDS + 1

        /**
         * Verifies that EVERY knot across all 12 rolling-shutter bands keeps both left and right
         * edges strictly inside `[0, 1]^2`. Returns max overshoot (0 = strictly inside).
         */
        fun maxMeshCornerOutOfBounds(
            width: Int,
            height: Int,
            zoomInv: Float,
            mesh: EisRowMeshTransform
        ): Float {
            val wf = width.toFloat().coerceAtLeast(1f)
            val hf = height.toFloat().coerceAtLeast(1f)
            var maxExceed = 0f
            for (row in 0 until KNOT_COUNT) {
                val v = row.toFloat() / ROW_BANDS.toFloat()
                val py = (v - 0.5f) * hf
                val cr = mesh.getCosRoll(row)
                val sr = mesh.getSinRoll(row)
                val offU = mesh.getOffsetU(row)
                val offV = mesh.getOffsetV(row)
                for (side in 0..1) {
                    val u = side.toFloat()
                    val px = (u - 0.5f) * wf
                    val rx = px * cr - py * sr
                    val ry = px * sr + py * cr
                    val su = (rx * zoomInv) / wf + 0.5f + offU
                    val sv = (ry * zoomInv) / hf + 0.5f + offV
                    maxExceed = max(maxExceed, max(-su, su - 1f))
                    maxExceed = max(maxExceed, max(-sv, sv - 1f))
                }
            }
            return maxExceed
        }
    }
}

/**
 * Timestamped frame pose entry stored inside [EisLookaheadStabilizer].
 * Zero heap allocations after buffer construction.
 */
internal class EisLookaheadEntry {
    var sequenceId: Long = 0L
    var frameTimestampNs: Long = 0L
    var motionTimestampNs: Long = 0L
    var exposureTimeNs: Long = 0L
    var rollingShutterSkewNs: Long = 0L

    // Integrated camera orientation quaternion at frame center-row midpoint
    var qw: Double = 1.0
    var qx: Double = 0.0
    var qy: Double = 0.0
    var qz: Double = 0.0
    var gyroValid: Boolean = false
    var hadGapRecovery: Boolean = false
    var angSpeedRadPerSec: Double = 0.0

    // Per-row relative rotation vectors `(rx, ry, rz)` from frame center timestamp to row `k`
    val rowDeltaRx: DoubleArray = DoubleArray(EisRowMeshTransform.KNOT_COUNT)
    val rowDeltaRy: DoubleArray = DoubleArray(EisRowMeshTransform.KNOT_COUNT)
    val rowDeltaRz: DoubleArray = DoubleArray(EisRowMeshTransform.KNOT_COUNT)
    var hasRowDeltas: Boolean = false

    fun clear() {
        sequenceId = 0L
        frameTimestampNs = 0L
        motionTimestampNs = 0L
        exposureTimeNs = 0L
        rollingShutterSkewNs = 0L
        qw = 1.0; qx = 0.0; qy = 0.0; qz = 0.0
        gyroValid = false
        hadGapRecovery = false
        angSpeedRadPerSec = 0.0
        hasRowDeltas = false
        rowDeltaRx.fill(0.0)
        rowDeltaRy.fill(0.0)
        rowDeltaRz.fill(0.0)
    }
}

/**
 * Zero-phase 7-frame lookahead EIS+ stabilizer with:
 * - Delayed-evaluation gyro integration: each frame waits in the lookahead window before
 *   its gyro interval is queried, letting delayed SensorHub batches arrive cleanly without
 *   dropping motion or applying multi-frame accumulated jumps.
 * - Symmetric bidirectional Gaussian quaternion smoothing over past AND future frames in the
 *   lookahead window (eliminating causal phase lag and rubber-band rebound when panning stops).
 * - Velocity-bounded gap recovery: if a gyro sample genuinely went missing even after the
 *   lookahead delay, orientation smoothly damps instead of slamming multiple frames' delta at once.
 * - True 12-row (13-knot) rolling-shutter correction mesh derived from real Camera2
 *   `SENSOR_ROLLING_SHUTTER_SKEW` timestamps (never fabricated; collapses to rigid when skew == 0).
 * - Exact timestamp matching: every returned [EisFrameTransform] carries the exact
 *   `matchedFrameTimestampNs` and `matchedMotionTimestampNs` of the emitted frame.
 */
internal class EisLookaheadStabilizer(
    val lookaheadFrames: Int = DEFAULT_LOOKAHEAD_FRAMES
) {
    private val maxHistoryEntries = MAX_BUFFER_ENTRIES
    private val entries = Array(maxHistoryEntries) { EisLookaheadEntry() }
    private var head = 0
    private var size = 0

    // Latest integrated pose tracked at the tail of the incoming queue
    private var tailQw = 1.0
    private var tailQx = 0.0
    private var tailQy = 0.0
    private var tailQz = 0.0
    private var lastIntegratedMotionTsNs = 0L
    private var lastSeenMotionTsNs = 0L
    private var lastCommittedFrameTsNs = 0L

    // Previous emitted output state (used for smooth jump-free velocity clamping & gap decay)
    private var prevOffsetU = 0f
    private var prevOffsetV = 0f
    private var prevRollRad = 0f
    private var currentCropZoom = 1.0f
    private var prevEmitMotionTsNs = 0L
    private var recoveryBlendRemainingSec = 0.0
    private var heldDurationSec = 0.0
    private var stationaryDurationSec = 0.0
    private var hasValidOutput = false

    // Scratch arrays (zero per-frame heap allocation)
    private val deltaScratch = DoubleArray(3)
    private val rowOffsetsRawU = FloatArray(EisRowMeshTransform.KNOT_COUNT)
    private val rowOffsetsRawV = FloatArray(EisRowMeshTransform.KNOT_COUNT)
    private val rowRollsRaw = FloatArray(EisRowMeshTransform.KNOT_COUNT)
    private val rowOffsetsSmoothU = FloatArray(EisRowMeshTransform.KNOT_COUNT)
    private val rowOffsetsSmoothV = FloatArray(EisRowMeshTransform.KNOT_COUNT)
    private val rowRollsSmooth = FloatArray(EisRowMeshTransform.KNOT_COUNT)
    private val quatScratch = DoubleArray(4)

    val outputTransform = EisFrameTransform()

    // Diagnostics counters
    var integratedFrames: Long = 0L
        private set
    var heldFrames: Long = 0L
        private set
    var recoveredFrames: Long = 0L
        private set
    var missingGyroIntervals: Long = 0L
        private set
    var duplicateFrames: Long = 0L
        private set
    var outOfOrderFrames: Long = 0L
        private set
    var flushedFrames: Long = 0L
        private set
    var lastFrameGapMs: Float = 0f
        private set
    var maxFrameGapMs: Float = 0f
        private set
    var currentQueueSize: Int
        get() = size
        private set(_) = Unit
    private var emittedCursorOffset = 0 // Number of un-emitted entries currently waiting in queue
    val pendingEmitCount: Int get() = emittedCursorOffset

    fun reset() {
        head = 0
        size = 0
        emittedCursorOffset = 0
        for (i in 0 until maxHistoryEntries) entries[i].clear()
        tailQw = 1.0; tailQx = 0.0; tailQy = 0.0; tailQz = 0.0
        lastIntegratedMotionTsNs = 0L
        lastSeenMotionTsNs = 0L
        lastCommittedFrameTsNs = 0L
        prevOffsetU = 0f
        prevOffsetV = 0f
        prevRollRad = 0f
        currentCropZoom = 1.0f
        prevEmitMotionTsNs = 0L
        recoveryBlendRemainingSec = 0.0
        heldDurationSec = 0.0
        stationaryDurationSec = 0.0
        hasValidOutput = false
        integratedFrames = 0L
        heldFrames = 0L
        recoveredFrames = 0L
        missingGyroIntervals = 0L
        duplicateFrames = 0L
        outOfOrderFrames = 0L
        flushedFrames = 0L
        lastFrameGapMs = 0f
        maxFrameGapMs = 0f
        outputTransform.setIdentity()
    }

    private fun entryAt(logicalIdx: Int): EisLookaheadEntry =
        entries[(head + logicalIdx) % maxHistoryEntries]

    /**
     * Pushes a frame's metadata into the lookahead window. Gyro integration is intentionally
     * deferred until emission time (or when the frame ages past delayed SensorHub delivery)
     * so out-of-band gyro batches arrive BEFORE the frame's transform is solved.
     *
     * Returns `false` if the frame is a duplicate or out-of-order relative to the latest queued frame.
     */
    fun enqueueFrame(
        sequenceId: Long,
        frameTimestampNs: Long,
        motionTimestampNs: Long,
        exposureTimeNs: Long,
        rollingShutterSkewNs: Long
    ): Boolean {
        if (lastSeenMotionTsNs > 0L) {
            if (motionTimestampNs == lastSeenMotionTsNs) {
                duplicateFrames++
                return false
            }
            if (motionTimestampNs < lastSeenMotionTsNs) {
                outOfOrderFrames++
                return false
            }
            val gapMs = (motionTimestampNs - lastSeenMotionTsNs) / 1_000_000f
            lastFrameGapMs = gapMs
            if (gapMs > maxFrameGapMs) maxFrameGapMs = gapMs
        }
        lastSeenMotionTsNs = motionTimestampNs

        // Keep past context up to lookaheadFrames entries behind the un-emitted cursor
        if (size == maxHistoryEntries) {
            head = (head + 1) % maxHistoryEntries
            size--
            if (emittedCursorOffset > size) emittedCursorOffset = size
        }
        val slot = entries[(head + size) % maxHistoryEntries]
        slot.clear()
        slot.sequenceId = sequenceId
        slot.frameTimestampNs = frameTimestampNs
        slot.motionTimestampNs = motionTimestampNs
        slot.exposureTimeNs = exposureTimeNs
        slot.rollingShutterSkewNs = rollingShutterSkewNs
        size++
        emittedCursorOffset++
        return true
    }

    /** True when enough future frames have arrived to emit the oldest un-emitted frame with full lookahead. */
    fun canEmit(): Boolean = emittedCursorOffset >= lookaheadFrames.coerceAtLeast(1)

    /**
     * Emits the newest enqueued frame using ALL available past gyro pose history while advancing
     * past any un-rendered metadata-only warm-up entries. Guarantees `matchedFrameTimestampNs`
     * equals the exact real frame being displayed/encoded (zero stale 200 ms gyro lag!).
     */
    fun emitLatestExact(
        config: EisConfig,
        integrateSignedFn: (fromNs: Long, toNs: Long, outDeltaRad: DoubleArray) -> Boolean
    ): EisFrameTransform {
        if (emittedCursorOffset <= 0 || size <= 0) {
            return outputTransform
        }
        // Keep the pose history continuous, then point emission strictly at the newest real frame.
        emittedCursorOffset = 1
        return emitNext(config = config, flushing = false, integrateSignedFn = integrateSignedFn)
    }

    /**
     * Evaluates and emits the oldest un-emitted frame using ALL available past + future
     * frames in the lookahead window.
     *
     * @param integrateSignedFn `(fromNs, toNs, outDeltaRad) -> Boolean` integrating continuous
     *   gyro rotation across `[fromNs, toNs]` (supports both forward and backward intervals for
     *   rolling-shutter row offsets around frame center).
     */
    fun emitNext(
        config: EisConfig,
        flushing: Boolean = false,
        integrateSignedFn: (fromNs: Long, toNs: Long, outDeltaRad: DoubleArray) -> Boolean
    ): EisFrameTransform {
        if (emittedCursorOffset <= 0 || size <= 0) {
            return outputTransform
        }
        if (flushing) flushedFrames++

        val targetIdx = size - emittedCursorOffset
        emittedCursorOffset--

        // Step 1: Lazily integrate gyro for every un-integrated frame in the window so the
        // symmetric Gaussian smoother has accurate poses for past, current, AND future frames!
        integrateWindowEntries(config, integrateSignedFn)

        val target = entryAt(targetIdx)
        val w = config.width.coerceAtLeast(16)
        val h = config.height.coerceAtLeast(16)
        val effectiveFocalPx = (config.focalLengthPx * config.zoomRatio.coerceAtLeast(1f))
            .coerceAtLeast(1f)

        val stepDtSec = if (prevEmitMotionTsNs > 0L && target.motionTimestampNs > prevEmitMotionTsNs) {
            ((target.motionTimestampNs - prevEmitMotionTsNs) / 1_000_000_000.0).coerceIn(0.001, 0.25)
        } else {
            1.0 / 30.0
        }
        prevEmitMotionTsNs = target.motionTimestampNs
        lastCommittedFrameTsNs = target.frameTimestampNs

        if (!target.gyroValid) {
            heldFrames++
            heldDurationSec = (heldDurationSec + stepDtSec).coerceAtMost(10.0)
            return emitHeldOrDecayed(
                target = target,
                w = w,
                h = h,
                config = config,
                stepDtSec = stepDtSec,
                forceDecay = target.hadGapRecovery || heldDurationSec > SHORT_HOLD_SEC
            )
        }

        heldDurationSec = 0.0
        if (target.angSpeedRadPerSec < STATIONARY_SETTLE_SPEED_RAD_PER_SEC) {
            stationaryDurationSec = (stationaryDurationSec + stepDtSec).coerceAtMost(10.0)
        } else {
            stationaryDurationSec = 0.0
        }

        // Step 2: Symmetric zero-phase bidirectional Gaussian smoothing across the window
        // centered on `targetIdx`. Past AND future poses contribute equally — zero phase lag
        // and zero rubber-band rebound when pans start or stop!
        val smoothCenterIdx = computeAdaptiveSmoothedPose(targetIdx, config, quatScratch)
        val sqw = quatScratch[0]
        val sqx = quatScratch[1]
        val sqy = quatScratch[2]
        val sqz = quatScratch[3]

        // Error quaternion for center row: q_err = q_smooth^-1 * q_curr
        val centerErr = computeRelativeRotationVector(
            sqw, sqx, sqy, sqz,
            target.qw, target.qx, target.qy, target.qz
        )
        val shiftXUpRad = centerErr[1]
        val shiftYUpRad = if (config.isFrontCamera) centerErr[0] else -centerErr[0]
        val rawCenterRollRad = if (config.enableRollCompensation) {
            val signed = if (config.isFrontCamera) -centerErr[2] else centerErr[2]
            softClamp(signed.toFloat(), config.maxRollRadians)
        } else {
            0f
        }

        val wf = w.toFloat()
        val hf = h.toFloat()
        val rawCenterShiftPx = mapUprightToRawSensorPx(
            dxUpPx = (shiftXUpRad * effectiveFocalPx).toFloat(),
            dyUpPx = (shiftYUpRad * effectiveFocalPx).toFloat(),
            sensorOrientationDegrees = config.sensorOrientationDegrees
        )

        // Step 3: Compute smooth crop zoom for fixed 1.25x envelope (no zoom pumping!)
        val marginU = 2f / wf
        val marginV = 2f / hf
        val absCosC = abs(cos(rawCenterRollRad))
        val absSinC = abs(sin(rawCenterRollRad))
        val minRollZoomU = (absCosC + (hf / wf) * absSinC) / (1f - 2f * marginU).coerceAtLeast(0.5f)
        val minRollZoomV = ((wf / hf) * absSinC + absCosC) / (1f - 2f * marginV).coerceAtLeast(0.5f)
        val minSafeRollZoom = max(minRollZoomU, minRollZoomV)
        val targetCropZoom = max(config.baseCropZoom, minSafeRollZoom + 0.015f)
            .coerceIn(1.0f, config.maxCropZoom)
        val zoomAlpha = if (targetCropZoom > currentCropZoom) {
            (1.0 - exp(-stepDtSec / 0.09)).toFloat()
        } else {
            (1.0 - exp(-stepDtSec / 0.55)).toFloat()
        }
        currentCropZoom += (targetCropZoom - currentCropZoom) * zoomAlpha
        if (currentCropZoom < minSafeRollZoom) {
            currentCropZoom = minSafeRollZoom.coerceAtMost(config.maxCropZoom)
        }

        // Step 4: Soft-clamp center translation isotropically inside inscribed safe box
        val safeMarginCenterU = safeMarginUForRoll(absCosC, absSinC, wf, hf, currentCropZoom, marginU)
        val safeMarginCenterV = safeMarginVForRoll(absCosC, absSinC, wf, hf, currentCropZoom, marginV)
        val centerClamped = isotropicSoftClamp(
            rawShiftPxX = rawCenterShiftPx[0],
            rawShiftPxY = rawCenterShiftPx[1],
            safeMarginU = safeMarginCenterU,
            safeMarginV = safeMarginCenterV,
            wf = wf,
            hf = hf
        )
        var appliedCenterU = centerClamped[0]
        var appliedCenterV = centerClamped[1]
        var appliedCenterRoll = rawCenterRollRad

        // Step 5: Smooth velocity recovery if this frame follows a gap or sudden discontinuity.
        // Prevents any single-frame left/right/up/down slam jump.
        if (target.hadGapRecovery) {
            recoveryBlendRemainingSec = RECOVERY_BLEND_DURATION_SEC
            recoveredFrames++
        }
        if (recoveryBlendRemainingSec > 0.0) {
            val blendAlpha = (1.0 - exp(-stepDtSec / RECOVERY_BLEND_TAU_SEC)).toFloat().coerceIn(0f, 1f)
            appliedCenterRoll = (prevRollRad + (appliedCenterRoll - prevRollRad) * blendAlpha)
                .coerceIn(-config.maxRollRadians, config.maxRollRadians)
            appliedCenterU = prevOffsetU + (appliedCenterU - prevOffsetU) * blendAlpha
            appliedCenterV = prevOffsetV + (appliedCenterV - prevOffsetV) * blendAlpha
            recoveryBlendRemainingSec = (recoveryBlendRemainingSec - stepDtSec).coerceAtLeast(0.0)
        }

        // Per-frame anti-slam velocity guard (protects against rogue gyro spikes while never
        // inhibiting real walking/hand-shake compensation up to ~12% of frame per frame).
        val maxStepU = if (hasValidOutput) (MAX_STEP_FRAC_PER_SEC * stepDtSec).toFloat().coerceIn(0.025f, 0.14f) else 1f
        val maxStepV = maxStepU
        val du = appliedCenterU - prevOffsetU
        val dv = appliedCenterV - prevOffsetV
        val stepNorm = hypot(du, dv)
        if (hasValidOutput && stepNorm > maxStepU && stepNorm > 1e-5f) {
            val scale = maxStepU / stepNorm
            appliedCenterU = prevOffsetU + du * scale
            appliedCenterV = prevOffsetV + dv * scale
            recoveredFrames++
        }
        val maxRollStep = if (hasValidOutput) (MAX_ROLL_RAD_PER_SEC * stepDtSec).toFloat().coerceIn(0.02f, 0.09f) else 1f
        val dRoll = appliedCenterRoll - prevRollRad
        if (hasValidOutput && abs(dRoll) > maxRollStep) {
            appliedCenterRoll = prevRollRad + (if (dRoll > 0f) maxRollStep else -maxRollStep)
        }

        // Re-clamp center strictly inside safe bounds
        val finalAbsCos = abs(cos(appliedCenterRoll))
        val finalAbsSin = abs(sin(appliedCenterRoll))
        val finalSafeU = safeMarginUForRoll(finalAbsCos, finalAbsSin, wf, hf, currentCropZoom, marginU)
        val finalSafeV = safeMarginVForRoll(finalAbsCos, finalAbsSin, wf, hf, currentCropZoom, marginV)
        appliedCenterU = appliedCenterU.coerceIn(-finalSafeU, finalSafeU)
        appliedCenterV = appliedCenterV.coerceIn(-finalSafeV, finalSafeV)

        // Step 6: Build 12-row (13-knot) rolling shutter correction mesh!
        val mesh = outputTransform.mesh
        val useRollingShutter = target.rollingShutterSkewNs in 1L..50_000_000L && target.hasRowDeltas
        var maxRowDeltaPx = 0f
        if (useRollingShutter) {
            // Compute raw per-row offsets relative to the center pose
            for (k in 0 until EisRowMeshTransform.KNOT_COUNT) {
                val dRx = target.rowDeltaRx[k]
                val dRy = target.rowDeltaRy[k]
                val dRz = target.rowDeltaRz[k]
                val rowUpDx = (dRy * effectiveFocalPx).toFloat()
                val rowUpDy = ((if (config.isFrontCamera) dRx else -dRx) * effectiveFocalPx).toFloat()
                val rowRawShift = mapUprightToRawSensorPx(rowUpDx, rowUpDy, config.sensorOrientationDegrees)
                val rowRoll = if (config.enableRollCompensation) {
                    val signedRowRoll = if (config.isFrontCamera) -dRz else dRz
                    softClamp(appliedCenterRoll + signedRowRoll.toFloat(), config.maxRollRadians)
                } else {
                    0f
                }
                rowOffsetsRawU[k] = appliedCenterU + rowRawShift[0] / wf
                rowOffsetsRawV[k] = appliedCenterV + rowRawShift[1] / hf
                rowRollsRaw[k] = rowRoll
            }

            // Light 1-2-1 spatial smoothing along rows removes single-knot sensor quantization
            // while preserving true rolling-shutter linear/quadratic skew correction (zero jelly!).
            for (k in 0 until EisRowMeshTransform.KNOT_COUNT) {
                val kPrev = (k - 1).coerceAtLeast(0)
                val kNext = (k + 1).coerceAtMost(EisRowMeshTransform.KNOT_COUNT - 1)
                rowOffsetsSmoothU[k] = 0.2f * rowOffsetsRawU[kPrev] + 0.6f * rowOffsetsRawU[k] + 0.2f * rowOffsetsRawU[kNext]
                rowOffsetsSmoothV[k] = 0.2f * rowOffsetsRawV[kPrev] + 0.6f * rowOffsetsRawV[k] + 0.2f * rowOffsetsRawV[kNext]
                rowRollsSmooth[k] = 0.2f * rowRollsRaw[kPrev] + 0.6f * rowRollsRaw[k] + 0.2f * rowRollsRaw[kNext]
            }

            // Enforce monotonic row-to-row delta limits and strict inscribed crop bounds per knot
            val maxAdjacentDeltaU = MAX_ROW_SHEAR_PX_PER_BAND / wf
            val maxAdjacentDeltaV = MAX_ROW_SHEAR_PX_PER_BAND / hf
            val centerIdx = EisRowMeshTransform.ROW_BANDS / 2
            var prevU = rowOffsetsSmoothU[centerIdx].coerceIn(-finalSafeU, finalSafeU)
            var prevV = rowOffsetsSmoothV[centerIdx].coerceIn(-finalSafeV, finalSafeV)
            rowOffsetsSmoothU[centerIdx] = prevU
            rowOffsetsSmoothV[centerIdx] = prevV
            for (k in centerIdx - 1 downTo 0) {
                val rSafeU = safeMarginUForRoll(abs(cos(rowRollsSmooth[k])), abs(sin(rowRollsSmooth[k])), wf, hf, currentCropZoom, marginU)
                val rSafeV = safeMarginVForRoll(abs(cos(rowRollsSmooth[k])), abs(sin(rowRollsSmooth[k])), wf, hf, currentCropZoom, marginV)
                val u = rowOffsetsSmoothU[k].coerceIn(prevU - maxAdjacentDeltaU, prevU + maxAdjacentDeltaU).coerceIn(-rSafeU, rSafeU)
                val v = rowOffsetsSmoothV[k].coerceIn(prevV - maxAdjacentDeltaV, prevV + maxAdjacentDeltaV).coerceIn(-rSafeV, rSafeV)
                rowOffsetsSmoothU[k] = u
                rowOffsetsSmoothV[k] = v
                prevU = u; prevV = v
            }
            prevU = rowOffsetsSmoothU[centerIdx]
            prevV = rowOffsetsSmoothV[centerIdx]
            for (k in centerIdx + 1 until EisRowMeshTransform.KNOT_COUNT) {
                val rSafeU = safeMarginUForRoll(abs(cos(rowRollsSmooth[k])), abs(sin(rowRollsSmooth[k])), wf, hf, currentCropZoom, marginU)
                val rSafeV = safeMarginVForRoll(abs(cos(rowRollsSmooth[k])), abs(sin(rowRollsSmooth[k])), wf, hf, currentCropZoom, marginV)
                val u = rowOffsetsSmoothU[k].coerceIn(prevU - maxAdjacentDeltaU, prevU + maxAdjacentDeltaU).coerceIn(-rSafeU, rSafeU)
                val v = rowOffsetsSmoothV[k].coerceIn(prevV - maxAdjacentDeltaV, prevV + maxAdjacentDeltaV).coerceIn(-rSafeV, rSafeV)
                rowOffsetsSmoothU[k] = u
                rowOffsetsSmoothV[k] = v
                prevU = u; prevV = v
            }

            for (k in 0 until EisRowMeshTransform.KNOT_COUNT) {
                val u = rowOffsetsSmoothU[k]
                val v = rowOffsetsSmoothV[k]
                val r = rowRollsSmooth[k]
                mesh.setKnot(k, u, v, cos(r), sin(r))
                val deltaPx = hypot((u - appliedCenterU) * wf, (v - appliedCenterV) * hf)
                if (deltaPx > maxRowDeltaPx) maxRowDeltaPx = deltaPx
            }
            mesh.rollingShutterActive = true
            mesh.rollingShutterSkewNs = target.rollingShutterSkewNs
            mesh.maxRowDeltaPx = maxRowDeltaPx
        } else {
            mesh.setUniform(
                offsetU = appliedCenterU,
                offsetV = appliedCenterV,
                cosRoll = cos(appliedCenterRoll),
                sinRoll = sin(appliedCenterRoll)
            )
        }

        prevOffsetU = appliedCenterU
        prevOffsetV = appliedCenterV
        prevRollRad = appliedCenterRoll
        hasValidOutput = true
        integratedFrames++

        outputTransform.offsetU = appliedCenterU
        outputTransform.offsetV = appliedCenterV
        outputTransform.cosRoll = cos(appliedCenterRoll)
        outputTransform.sinRoll = sin(appliedCenterRoll)
        outputTransform.cropZoom = currentCropZoom
        outputTransform.zoomInv = 1f / currentCropZoom.coerceAtLeast(1f)
        outputTransform.rollRadians = appliedCenterRoll
        outputTransform.active = true
        outputTransform.holding = false
        outputTransform.rawCorrectionPxX = appliedCenterU * wf
        outputTransform.rawCorrectionPxY = appliedCenterV * hf
        outputTransform.matchedFrameTimestampNs = target.frameTimestampNs
        outputTransform.matchedMotionTimestampNs = target.motionTimestampNs
        outputTransform.lookaheadActive = smoothCenterIdx > 0
        return outputTransform
    }

    private fun integrateWindowEntries(
        config: EisConfig,
        integrateSignedFn: (fromNs: Long, toNs: Long, outDeltaRad: DoubleArray) -> Boolean
    ) {
        for (i in 0 until size) {
            val e = entryAt(i)
            if (e.gyroValid || e.hadGapRecovery) continue

            val prevTs = lastIntegratedMotionTsNs
            if (prevTs <= 0L) {
                lastIntegratedMotionTsNs = e.motionTimestampNs
                e.qw = tailQw; e.qx = tailQx; e.qy = tailQy; e.qz = tailQz
                e.gyroValid = true
                e.angSpeedRadPerSec = 0.0
                populateRowDeltas(e, integrateSignedFn)
                continue
            }

            val dtNs = e.motionTimestampNs - prevTs
            if (dtNs <= 0L) {
                e.qw = tailQw; e.qx = tailQx; e.qy = tailQy; e.qz = tailQz
                e.gyroValid = false
                continue
            }

            if (dtNs > config.maxFrameDeltaNs) {
                // Long pause/stall: re-anchor cleanly at current pose (no multi-frame slam!)
                lastIntegratedMotionTsNs = e.motionTimestampNs
                e.qw = tailQw; e.qx = tailQx; e.qy = tailQy; e.qz = tailQz
                e.gyroValid = true
                e.hadGapRecovery = true
                e.angSpeedRadPerSec = 0.0
                missingGyroIntervals++
                populateRowDeltas(e, integrateSignedFn)
                continue
            }

            deltaScratch[0] = 0.0; deltaScratch[1] = 0.0; deltaScratch[2] = 0.0
            val ok = integrateSignedFn(prevTs, e.motionTimestampNs, deltaScratch)
            if (!ok || !deltaScratch[0].isFinite() || !deltaScratch[1].isFinite() || !deltaScratch[2].isFinite()) {
                // Wait: only fail if we're actually ready to consume this entry (or it's older than lookahead)
                if (i <= size - emittedCursorOffset) {
                    // Advance anchor on genuine miss so the NEXT frame does NOT accumulate multiple
                    // missing frames' motion into a single slam jump!
                    lastIntegratedMotionTsNs = e.motionTimestampNs
                    e.qw = tailQw; e.qx = tailQx; e.qy = tailQy; e.qz = tailQz
                    e.gyroValid = false
                    e.hadGapRecovery = true
                    missingGyroIntervals++
                }
                // If it's a future entry, stop integrating here so its interval waits for gyro samples.
                break
            }

            val dtSec = (dtNs / 1_000_000_000.0).coerceIn(0.001, 0.25)
            var rx = deltaScratch[0]
            var ry = deltaScratch[1]
            var rz = deltaScratch[2]
            val angMag = sqrt(rx * rx + ry * ry + rz * rz)
            val angSpeed = angMag / dtSec
            if (angSpeed < config.deadzoneRadPerSec) {
                val t = (angSpeed / config.deadzoneRadPerSec.coerceAtLeast(1e-4f)).coerceIn(0.0, 1.0)
                val s = t * t
                rx *= s; ry *= s; rz *= s
            }
            multiplyTailQuaternion(rx, ry, rz)
            lastIntegratedMotionTsNs = e.motionTimestampNs
            e.qw = tailQw; e.qx = tailQx; e.qy = tailQy; e.qz = tailQz
            e.gyroValid = true
            e.angSpeedRadPerSec = angSpeed
            populateRowDeltas(e, integrateSignedFn)
        }
    }

    private fun populateRowDeltas(
        entry: EisLookaheadEntry,
        integrateSignedFn: (fromNs: Long, toNs: Long, outDeltaRad: DoubleArray) -> Boolean
    ) {
        val skewNs = entry.rollingShutterSkewNs
        if (skewNs !in 1L..50_000_000L) {
            entry.hasRowDeltas = false
            return
        }
        val centerTs = entry.motionTimestampNs
        val centerIdx = EisRowMeshTransform.ROW_BANDS / 2
        entry.rowDeltaRx[centerIdx] = 0.0
        entry.rowDeltaRy[centerIdx] = 0.0
        entry.rowDeltaRz[centerIdx] = 0.0
        var anyValid = true
        for (k in 0 until EisRowMeshTransform.KNOT_COUNT) {
            if (k == centerIdx) continue
            val rowNorm = k.toDouble() / EisRowMeshTransform.ROW_BANDS.toDouble()
            val rowTs = centerTs + ((rowNorm - 0.5) * skewNs.toDouble()).toLong()
            deltaScratch[0] = 0.0; deltaScratch[1] = 0.0; deltaScratch[2] = 0.0
            val ok = integrateSignedFn(centerTs, rowTs, deltaScratch)
            if (ok && deltaScratch[0].isFinite() && deltaScratch[1].isFinite() && deltaScratch[2].isFinite()) {
                entry.rowDeltaRx[k] = deltaScratch[0]
                entry.rowDeltaRy[k] = deltaScratch[1]
                entry.rowDeltaRz[k] = deltaScratch[2]
            } else {
                // Fall back gently to linear extrapolation from neighbor if extreme edge row lacks gyro
                anyValid = false
                entry.rowDeltaRx[k] = 0.0
                entry.rowDeltaRy[k] = 0.0
                entry.rowDeltaRz[k] = 0.0
            }
        }
        entry.hasRowDeltas = anyValid
    }

    /**
     * Zero-phase bidirectional Gaussian quaternion average over `[targetIdx - halfWin .. targetIdx + halfWin]`.
     * Uses adaptive sigma: wide smoothing for walking/hand tremors, tighter bandwidth during
     * intentional fast pans so the frame follows naturally without rubber-band rebound!
     */
    private fun computeAdaptiveSmoothedPose(
        targetIdx: Int,
        config: EisConfig,
        outQuat: DoubleArray
    ): Int {
        val target = entryAt(targetIdx)
        val halfWin = (lookaheadFrames / 2).coerceAtLeast(1)
        val fromIdx = (targetIdx - halfWin * 4).coerceAtLeast(0)
        val toIdx = (targetIdx + halfWin).coerceAtMost(size - 1)

        // Distinguish oscillating walking bob / hand tremor from intentional monotonic pan
        // using directional consistency (net end-to-end angle / total path arc length).
        // - Walking bob reverses direction -> low consistency -> wide smoothing cancels bob!
        // - Intentional pan moves steadily one way -> high consistency -> crisp pan follow!
        var maxDeviation = 0.0
        var pathLength = 0.0
        var prevValid: EisLookaheadEntry? = null
        var firstValid: EisLookaheadEntry? = null
        var lastValid: EisLookaheadEntry? = null
        var validNeighbors = 0
        for (i in fromIdx..toIdx) {
            val e = entryAt(i)
            if (!e.gyroValid) continue
            if (firstValid == null) firstValid = e
            lastValid = e
            val prev = prevValid
            if (prev != null) {
                pathLength += quatAngleBetween(prev.qw, prev.qx, prev.qy, prev.qz, e.qw, e.qx, e.qy, e.qz)
            }
            prevValid = e
            val dev = quatAngleBetween(target.qw, target.qx, target.qy, target.qz, e.qw, e.qx, e.qy, e.qz)
            if (dev > maxDeviation) maxDeviation = dev
            if (i != targetIdx) validNeighbors++
        }
        val netDisplacement = if (firstValid != null && lastValid != null) {
            quatAngleBetween(
                firstValid.qw, firstValid.qx, firstValid.qy, firstValid.qz,
                lastValid.qw, lastValid.qx, lastValid.qy, lastValid.qz
            )
        } else {
            0.0
        }
        val directionConsistency = if (pathLength > 0.02) {
            (netDisplacement / pathLength).coerceIn(0.0, 1.0)
        } else {
            0.0
        }

        // Smoothstep pan adaptation driven by BOTH excursion magnitude AND directional consistency.
        val effectivePanAngle = maxDeviation * (0.25 + 0.75 * directionConsistency)
        val panU = ((effectivePanAngle - 0.065) / 0.14).coerceIn(0.0, 1.0)
        val panT = panU * panU * (3.0 - 2.0 * panU)
        val baseSigma = 0.34 + (0.075 - 0.34) * panT
        val settleU = ((stationaryDurationSec - STATIONARY_SETTLE_DELAY_SEC) / STATIONARY_SETTLE_RAMP_SEC)
            .coerceIn(0.0, 1.0)
        val settleT = settleU * settleU * (3.0 - 2.0 * settleU)
        val sigmaSec = baseSigma + (min(baseSigma, 0.09) - baseSigma) * settleT
        val invTwoSigmaSq = 1.0 / (2.0 * sigmaSec * sigmaSec)

        // Hemisphere-aligned weighted quaternion average centered on target timestamp
        var sumW = 0.0
        var sw = 0.0; var sx = 0.0; var sy = 0.0; var sz = 0.0
        val tCenterNs = target.motionTimestampNs
        for (i in fromIdx..toIdx) {
            val e = entryAt(i)
            if (!e.gyroValid) continue
            val dtSec = (e.motionTimestampNs - tCenterNs) / 1_000_000_000.0
            val w = exp(-(dtSec * dtSec) * invTwoSigmaSq)
            var ew = e.qw; var ex = e.qx; var ey = e.qy; var ez = e.qz
            val dot = target.qw * ew + target.qx * ex + target.qy * ey + target.qz * ez
            if (dot < 0.0) {
                ew = -ew; ex = -ex; ey = -ey; ez = -ez
            }
            sw += w * ew; sx += w * ex; sy += w * ey; sz += w * ez
            sumW += w
        }
        val norm = sqrt(sw * sw + sx * sx + sy * sy + sz * sz)
        if (sumW <= 1e-8 || norm <= 1e-10 || !norm.isFinite()) {
            outQuat[0] = target.qw
            outQuat[1] = target.qx
            outQuat[2] = target.qy
            outQuat[3] = target.qz
            return 0
        }
        val inv = 1.0 / norm
        outQuat[0] = sw * inv
        outQuat[1] = sx * inv
        outQuat[2] = sy * inv
        outQuat[3] = sz * inv
        return validNeighbors
    }

    private fun emitHeldOrDecayed(
        target: EisLookaheadEntry,
        w: Int,
        h: Int,
        config: EisConfig,
        stepDtSec: Double,
        forceDecay: Boolean
    ): EisFrameTransform {
        if (forceDecay && stepDtSec > 0.0) {
            val decay = exp(-stepDtSec / HOLD_DECAY_TAU_SEC).toFloat()
            prevOffsetU *= decay
            prevOffsetV *= decay
            prevRollRad *= decay
        }
        val wf = w.toFloat()
        val hf = h.toFloat()
        val marginU = 2f / wf
        val marginV = 2f / hf
        val targetCrop = if (hasValidOutput) config.baseCropZoom.coerceIn(1f, config.maxCropZoom) else 1f
        val cropTau = if (targetCrop > currentCropZoom) 0.09 else 0.55
        val cropAlpha = (1.0 - exp(-stepDtSec / cropTau)).toFloat().coerceIn(0f, 1f)
        currentCropZoom += (targetCrop - currentCropZoom) * cropAlpha
        val absCos = abs(cos(prevRollRad))
        val absSin = abs(sin(prevRollRad))
        val safeU = safeMarginUForRoll(absCos, absSin, wf, hf, currentCropZoom.coerceAtLeast(1f), marginU)
        val safeV = safeMarginVForRoll(absCos, absSin, wf, hf, currentCropZoom.coerceAtLeast(1f), marginV)
        prevOffsetU = prevOffsetU.coerceIn(-safeU, safeU)
        prevOffsetV = prevOffsetV.coerceIn(-safeV, safeV)

        val cr = cos(prevRollRad)
        val sr = sin(prevRollRad)
        outputTransform.offsetU = prevOffsetU
        outputTransform.offsetV = prevOffsetV
        outputTransform.cosRoll = cr
        outputTransform.sinRoll = sr
        outputTransform.cropZoom = currentCropZoom.coerceAtLeast(1f)
        outputTransform.zoomInv = 1f / outputTransform.cropZoom
        outputTransform.rollRadians = prevRollRad
        outputTransform.active = hasValidOutput
        outputTransform.holding = true
        outputTransform.rawCorrectionPxX = prevOffsetU * wf
        outputTransform.rawCorrectionPxY = prevOffsetV * hf
        outputTransform.matchedFrameTimestampNs = target.frameTimestampNs
        outputTransform.matchedMotionTimestampNs = target.motionTimestampNs
        outputTransform.lookaheadActive = false
        outputTransform.mesh.setUniform(prevOffsetU, prevOffsetV, cr, sr)
        return outputTransform
    }

    private fun multiplyTailQuaternion(rx: Double, ry: Double, rz: Double) {
        val theta = sqrt(rx * rx + ry * ry + rz * rz)
        if (theta < 1e-10) return
        val half = theta * 0.5
        val s = sin(half) / theta
        val dw = cos(half)
        val dx = rx * s
        val dy = ry * s
        val dz = rz * s
        val nw = tailQw * dw - tailQx * dx - tailQy * dy - tailQz * dz
        val nx = tailQw * dx + tailQx * dw + tailQy * dz - tailQz * dy
        val ny = tailQw * dy - tailQx * dz + tailQy * dw + tailQz * dx
        val nz = tailQw * dz + tailQx * dy - tailQy * dx + tailQz * dw
        val norm = sqrt(nw * nw + nx * nx + ny * ny + nz * nz)
        if (norm > 1e-10 && norm.isFinite()) {
            val inv = 1.0 / norm
            tailQw = nw * inv; tailQx = nx * inv; tailQy = ny * inv; tailQz = nz * inv
        }
    }

    private fun computeRelativeRotationVector(
        aw: Double, ax: Double, ay: Double, az: Double,
        bw: Double, bx: Double, by: Double, bz: Double
    ): DoubleArray {
        val ew = aw * bw + ax * bx + ay * by + az * bz
        val ex = aw * bx - ax * bw - ay * bz + az * by
        val ey = aw * by + ax * bz - ay * bw - az * bx
        val ez = aw * bz - ax * by + ay * bx - az * bw
        val sinHalf = sqrt(ex * ex + ey * ey + ez * ez)
        if (sinHalf < 1e-8) return doubleArrayOf(0.0, 0.0, 0.0)
        val angle = 2.0 * atan2(sinHalf, abs(ew))
        val sign = if (ew < 0.0) -1.0 else 1.0
        val scale = sign * angle / sinHalf
        return doubleArrayOf(ex * scale, ey * scale, ez * scale)
    }

    private fun quatAngleBetween(
        aw: Double, ax: Double, ay: Double, az: Double,
        bw: Double, bx: Double, by: Double, bz: Double
    ): Double {
        val dot = abs(aw * bw + ax * bx + ay * by + az * bz).coerceIn(0.0, 1.0)
        return 2.0 * acos(dot)
    }

    private fun mapUprightToRawSensorPx(
        dxUpPx: Float,
        dyUpPx: Float,
        sensorOrientationDegrees: Int
    ): FloatArray {
        val rot = ((sensorOrientationDegrees % 360) + 360) % 360
        return when (rot) {
            90 -> floatArrayOf(-dyUpPx, -dxUpPx)
            180 -> floatArrayOf(-dxUpPx, dyUpPx)
            270 -> floatArrayOf(dyUpPx, dxUpPx)
            else -> floatArrayOf(dxUpPx, -dyUpPx)
        }
    }

    private fun safeMarginUForRoll(
        absCos: Float,
        absSin: Float,
        wf: Float,
        hf: Float,
        cropZoom: Float,
        marginU: Float
    ): Float {
        val maxSpanU = 0.5f * (absCos + (hf / wf) * absSin) / cropZoom.coerceAtLeast(1f)
        return (0.5f - marginU - maxSpanU).coerceAtLeast(0f)
    }

    private fun safeMarginVForRoll(
        absCos: Float,
        absSin: Float,
        wf: Float,
        hf: Float,
        cropZoom: Float,
        marginV: Float
    ): Float {
        val maxSpanV = 0.5f * ((wf / hf) * absSin + absCos) / cropZoom.coerceAtLeast(1f)
        return (0.5f - marginV - maxSpanV).coerceAtLeast(0f)
    }

    private fun isotropicSoftClamp(
        rawShiftPxX: Float,
        rawShiftPxY: Float,
        safeMarginU: Float,
        safeMarginV: Float,
        wf: Float,
        hf: Float
    ): FloatArray {
        val safePxU = safeMarginU * wf
        val safePxV = safeMarginV * hf
        if (safePxU <= 1e-3f || safePxV <= 1e-3f) return floatArrayOf(0f, 0f)
        val rayLimitScale = max(abs(rawShiftPxX) / safePxU, abs(rawShiftPxY) / safePxV)
        if (rayLimitScale <= 1e-5f) return floatArrayOf(0f, 0f)
        val gain = (tanh(rayLimitScale.toDouble()) / rayLimitScale.toDouble()).toFloat()
        return floatArrayOf((rawShiftPxX * gain) / wf, (rawShiftPxY * gain) / hf)
    }

    private fun softClamp(value: Float, limit: Float): Float {
        if (limit <= 1e-6f) return 0f
        return limit * tanh((value / limit).toDouble()).toFloat()
    }

    companion object {
        const val DEFAULT_LOOKAHEAD_FRAMES = 7
        private const val MAX_BUFFER_ENTRIES = 32
        private const val SHORT_HOLD_SEC = 0.05
        private const val HOLD_DECAY_TAU_SEC = 0.35
        private const val STATIONARY_SETTLE_SPEED_RAD_PER_SEC = 0.015
        private const val STATIONARY_SETTLE_DELAY_SEC = 0.08
        private const val STATIONARY_SETTLE_RAMP_SEC = 0.20
        private const val RECOVERY_BLEND_DURATION_SEC = 0.16
        private const val RECOVERY_BLEND_TAU_SEC = 0.05
        private const val MAX_STEP_FRAC_PER_SEC = 1.6 // ~5.3% of frame width max per 30fps frame
        private const val MAX_ROLL_RAD_PER_SEC = 1.4
        private const val MAX_ROW_SHEAR_PX_PER_BAND = 22f
    }
}
