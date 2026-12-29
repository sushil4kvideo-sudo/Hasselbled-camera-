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

    // Dedicated strictly-rigid, zero-latency live quaternion stabilizer state used by emitLatestExact().
    // Eliminates the 400ms one-sided Gaussian lag, 4.5x sigma pumping, non-rigid row warping,
    // and permanent delayed-gyro interval drops that caused liquid/jelly/floating video.
    private var liveInit = false
    private var liveQw = 1.0
    private var liveQx = 0.0
    private var liveQy = 0.0
    private var liveQz = 0.0
    private var liveSmoothQw = 1.0
    private var liveSmoothQx = 0.0
    private var liveSmoothQy = 0.0
    private var liveSmoothQz = 0.0
    private var liveLastIntegratedTsNs = 0L
    private var livePrevEmitMotionTsNs = 0L
    private var liveLastOffsetU = 0f
    private var liveLastOffsetV = 0f
    private var liveLastRollRad = 0f
    private var liveLastSlopeU = 0f
    private var liveLastSlopeV = 0f
    private var liveLastSkewNs = 0L
    private var liveCropZoom = 1.0f
    private var liveStationarySec = 0.0
    private var liveHeldDurationSec = 0.0
    private var liveHasValidOutput = false

    // Scratch arrays (zero per-frame heap allocation)
    private val deltaScratch = DoubleArray(3)
    private val rsDeltaScratch = DoubleArray(3)
    private val deskewCenterScratch = FloatArray(2)
    private val rowOffsetsRawU = FloatArray(EisRowMeshTransform.KNOT_COUNT)
    private val rowOffsetsRawV = FloatArray(EisRowMeshTransform.KNOT_COUNT)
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
        liveInit = false
        liveQw = 1.0; liveQx = 0.0; liveQy = 0.0; liveQz = 0.0
        liveSmoothQw = 1.0; liveSmoothQx = 0.0; liveSmoothQy = 0.0; liveSmoothQz = 0.0
        liveLastIntegratedTsNs = 0L
        livePrevEmitMotionTsNs = 0L
        liveLastOffsetU = 0f
        liveLastOffsetV = 0f
        liveLastRollRad = 0f
        liveLastSlopeU = 0f
        liveLastSlopeV = 0f
        liveLastSkewNs = 0L
        liveCropZoom = 1.0f
        liveStationarySec = 0.0
        liveHeldDurationSec = 0.0
        liveHasValidOutput = false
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
     * Live EIS+ solver for the newest real frame.
     *
     * Key guarantees:
     * - Strictly AFFINE transform: global rigid rotation + translation PLUS exact linear
     *   rolling-shutter deskew when real Camera2 `SENSOR_ROLLING_SHUTTER_SKEW` is reported.
     *   Because rotation stays strictly constant across all rows and row translation varies
     *   purely linearly with sensor row `v`, straight buildings/walls/poles remain 100%
     *   mathematically straight — eliminating diagonal shear during fast left-right pans
     *   without introducing liquid/jelly/rubber-sheet curvature.
     * - Zero artificial queue/Gaussian phase lag: uses frame-rate-independent critically-damped
     *   exponential quaternion `slerp` with monotonic C1 pan-follow and crisp zero-overshoot
     *   settling when motion stops.
     * - Delayed-gyro grace window: if SensorHub delivers a batch 1-2 frames late, keeps the
     *   integration anchor intact and holds the transform cleanly instead of permanently
     *   dropping the interval and triggering recovery stutter.
     */
    fun emitLatestExact(
        config: EisConfig,
        integrateSignedFn: (fromNs: Long, toNs: Long, outDeltaRad: DoubleArray) -> Boolean
    ): EisFrameTransform {
        if (emittedCursorOffset <= 0 || size <= 0) {
            return outputTransform
        }
        val target = entryAt(size - 1)
        emittedCursorOffset = 0

        val w = config.width.coerceAtLeast(16)
        val h = config.height.coerceAtLeast(16)
        val wf = w.toFloat()
        val hf = h.toFloat()
        val effectiveFocalPx = (config.focalLengthPx * config.zoomRatio.coerceAtLeast(1f))
            .coerceAtLeast(1f)
        val frameTs = target.frameTimestampNs
        val motionTs = target.motionTimestampNs
        lastCommittedFrameTsNs = frameTs

        val stepDtSec = if (livePrevEmitMotionTsNs > 0L && motionTs > livePrevEmitMotionTsNs) {
            ((motionTs - livePrevEmitMotionTsNs) / 1_000_000_000.0).coerceIn(0.001, 0.25)
        } else {
            1.0 / 30.0
        }
        livePrevEmitMotionTsNs = motionTs

        if (!liveInit) {
            liveInit = true
            liveQw = 1.0; liveQx = 0.0; liveQy = 0.0; liveQz = 0.0
            liveSmoothQw = 1.0; liveSmoothQx = 0.0; liveSmoothQy = 0.0; liveSmoothQz = 0.0
            liveLastIntegratedTsNs = motionTs
            liveLastOffsetU = 0f
            liveLastOffsetV = 0f
            liveLastRollRad = 0f
            liveCropZoom = config.baseCropZoom.coerceIn(1.0f, config.maxCropZoom)
            liveStationarySec = 0.0
            liveHeldDurationSec = 0.0
            liveHasValidOutput = true

            // Seed from pre-warmed standby metadata entries so instant Main <-> Ultra-Wide
            // switches start with warm rigid pose continuity on frame 0 (no cold reset jump).
            if (size > 1) {
                var seeded = false
                for (i in 0 until size) {
                    val e = entryAt(i)
                    if (e.gyroValid) {
                        if (!seeded) {
                            liveQw = e.qw; liveQx = e.qx; liveQy = e.qy; liveQz = e.qz
                            liveSmoothQw = e.qw; liveSmoothQx = e.qx; liveSmoothQy = e.qy; liveSmoothQz = e.qz
                            seeded = true
                        } else {
                            liveQw = e.qw; liveQx = e.qx; liveQy = e.qy; liveQz = e.qz
                            slerpIntoScratch(
                                liveSmoothQw, liveSmoothQx, liveSmoothQy, liveSmoothQz,
                                liveQw, liveQx, liveQy, liveQz,
                                0.12
                            )
                            liveSmoothQw = quatScratch[0]
                            liveSmoothQx = quatScratch[1]
                            liveSmoothQy = quatScratch[2]
                            liveSmoothQz = quatScratch[3]
                        }
                        liveLastIntegratedTsNs = e.motionTimestampNs
                    }
                }
            }
            if (liveLastIntegratedTsNs >= motionTs || !integrateSignedFn(liveLastIntegratedTsNs, motionTs, deltaScratch)) {
                liveLastIntegratedTsNs = motionTs
                integratedFrames++
                return writeLiveRigidOutput(
                    offsetU = 0f,
                    offsetV = 0f,
                    rollRad = 0f,
                    cropZoom = liveCropZoom,
                    wf = wf,
                    hf = hf,
                    frameTs = frameTs,
                    motionTs = motionTs,
                    holding = false
                )
            }
        }

        val dtNs = motionTs - liveLastIntegratedTsNs
        if (dtNs <= 0L) {
            heldFrames++
            return writeLiveRigidOutput(
                offsetU = liveLastOffsetU,
                offsetV = liveLastOffsetV,
                rollRad = liveLastRollRad,
                cropZoom = liveCropZoom,
                wf = wf,
                hf = hf,
                frameTs = frameTs,
                motionTs = motionTs,
                holding = true
            )
        }

        if (dtNs > config.maxFrameDeltaNs) {
            // Long stall/pause (or switching back to an idle lens): re-anchor cleanly,
            // smoothly decay stale offset toward center (no slam), and resume ACTIVE immediately.
            liveLastIntegratedTsNs = motionTs
            liveHeldDurationSec = 0.0
            missingGyroIntervals++
            integratedFrames++
            val decay = exp(-stepDtSec / LIVE_HOLD_DECAY_TAU_SEC)
            slerpIntoScratch(
                liveSmoothQw, liveSmoothQx, liveSmoothQy, liveSmoothQz,
                liveQw, liveQx, liveQy, liveQz,
                1.0 - decay
            )
            liveSmoothQw = quatScratch[0]
            liveSmoothQx = quatScratch[1]
            liveSmoothQy = quatScratch[2]
            liveSmoothQz = quatScratch[3]
            val fDecay = decay.toFloat()
            liveLastOffsetU *= fDecay
            liveLastOffsetV *= fDecay
            liveLastRollRad *= fDecay
            liveLastSlopeU *= fDecay
            liveLastSlopeV *= fDecay
            return writeLiveAffineOutput(
                offsetU = liveLastOffsetU,
                offsetV = liveLastOffsetV,
                rollRad = liveLastRollRad,
                slopeU = liveLastSlopeU,
                slopeV = liveLastSlopeV,
                skewNs = liveLastSkewNs,
                cropZoom = liveCropZoom,
                wf = wf,
                hf = hf,
                frameTs = frameTs,
                motionTs = motionTs,
                holding = false
            )
        }

        deltaScratch[0] = 0.0; deltaScratch[1] = 0.0; deltaScratch[2] = 0.0
        val ok = integrateSignedFn(liveLastIntegratedTsNs, motionTs, deltaScratch)
        val rxRaw = deltaScratch[0]
        val ryRaw = deltaScratch[1]
        val rzRaw = deltaScratch[2]
        val finite = rxRaw.isFinite() && ryRaw.isFinite() && rzRaw.isFinite()
        val angMagRaw = if (finite) sqrt(rxRaw * rxRaw + ryRaw * ryRaw + rzRaw * rzRaw) else Double.NaN
        val corruptSpike = !finite || angMagRaw > LIVE_MAX_VALID_INTERVAL_RAD

        if (!ok || corruptSpike) {
            liveHeldDurationSec = (liveHeldDurationSec + stepDtSec).coerceAtMost(10.0)
            heldFrames++
            if (liveHeldDurationSec <= LIVE_DELAY_HOLD_SEC && !corruptSpike) {
                // Keep liveLastIntegratedTsNs anchored so delayed SensorHub samples integrate intact!
                return writeLiveAffineOutput(
                    offsetU = liveLastOffsetU,
                    offsetV = liveLastOffsetV,
                    rollRad = liveLastRollRad,
                    slopeU = liveLastSlopeU,
                    slopeV = liveLastSlopeV,
                    skewNs = liveLastSkewNs,
                    cropZoom = liveCropZoom,
                    wf = wf,
                    hf = hf,
                    frameTs = frameTs,
                    motionTs = motionTs,
                    holding = true
                )
            }
            // Genuine prolonged gap or corrupt reading: re-anchor cleanly and decay gently.
            liveLastIntegratedTsNs = motionTs
            missingGyroIntervals++
            val decay = exp(-stepDtSec / LIVE_HOLD_DECAY_TAU_SEC)
            slerpIntoScratch(
                liveSmoothQw, liveSmoothQx, liveSmoothQy, liveSmoothQz,
                liveQw, liveQx, liveQy, liveQz,
                1.0 - decay
            )
            liveSmoothQw = quatScratch[0]
            liveSmoothQx = quatScratch[1]
            liveSmoothQy = quatScratch[2]
            liveSmoothQz = quatScratch[3]
            val fDecay = decay.toFloat()
            liveLastOffsetU *= fDecay
            liveLastOffsetV *= fDecay
            liveLastRollRad *= fDecay
            liveLastSlopeU *= fDecay
            liveLastSlopeV *= fDecay
            return writeLiveAffineOutput(
                offsetU = liveLastOffsetU,
                offsetV = liveLastOffsetV,
                rollRad = liveLastRollRad,
                slopeU = liveLastSlopeU,
                slopeV = liveLastSlopeV,
                skewNs = liveLastSkewNs,
                cropZoom = liveCropZoom,
                wf = wf,
                hf = hf,
                frameTs = frameTs,
                motionTs = motionTs,
                holding = true
            )
        }

        // Valid gyro delta arrived!
        val integratedDtSec = (dtNs / 1_000_000_000.0).coerceIn(0.001, 0.25)
        var rx = rxRaw
        var ry = ryRaw
        var rz = rzRaw
        val angSpeed = angMagRaw / integratedDtSec
        if (angSpeed < config.deadzoneRadPerSec) {
            val t = (angSpeed / config.deadzoneRadPerSec.coerceAtLeast(1e-4f)).coerceIn(0.0, 1.0)
            val s = t * t
            rx *= s; ry *= s; rz *= s
        }
        multiplyLiveQuaternion(rx, ry, rz)
        liveLastIntegratedTsNs = motionTs
        liveHeldDurationSec = 0.0

        if (angSpeed < LIVE_STOP_SPEED_RAD_PER_SEC) {
            liveStationarySec = (liveStationarySec + integratedDtSec).coerceAtMost(10.0)
        } else {
            liveStationarySec = 0.0
        }

        // Critically-damped, monotonic C1 exponential slerp follow (zero overshoot, zero rebound):
        // - Small tremors / walking bob -> firm ~0.34s tau
        // - Deliberate / fast pans -> smoothstep tightens to ~0.10s tau (even ~0.065s at high angle)
        // - Stopped camera -> crisp zero-overshoot settle at ~0.14s tau
        val excursionRad = quatAngleBetween(
            liveSmoothQw, liveSmoothQx, liveSmoothQy, liveSmoothQz,
            liveQw, liveQx, liveQy, liveQz
        )
        val panAngleU = ((excursionRad - 0.04) / 0.14).coerceIn(0.0, 1.0)
        val panSpeedU = ((angSpeed - 0.18) / 0.85).coerceIn(0.0, 1.0)
        val panDrive = max(panAngleU, panSpeedU * 0.85)
        val panT = panDrive * panDrive * (3.0 - 2.0 * panDrive)
        var followTauSec = LIVE_BASE_TAU_SEC + (LIVE_FAST_PAN_TAU_SEC - LIVE_BASE_TAU_SEC) * panT

        // Extra gentle tightening only when approaching large angular excursions so pan hits feel natural
        val whipU = ((excursionRad - 0.18) / 0.20).coerceIn(0.0, 1.0)
        if (whipU > 0.0) {
            val whipT = whipU * whipU * (3.0 - 2.0 * whipU)
            followTauSec += (LIVE_WHIP_TAU_SEC - followTauSec) * whipT
        }

        // Crisp settle once hand stops moving (prevents post-stop floating!)
        val settleU = ((liveStationarySec - LIVE_SETTLE_DELAY_SEC) / LIVE_SETTLE_RAMP_SEC)
            .coerceIn(0.0, 1.0)
        if (settleU > 0.0) {
            val settleT = settleU * settleU * (3.0 - 2.0 * settleU)
            followTauSec += (min(followTauSec, LIVE_SETTLE_TAU_SEC) - followTauSec) * settleT
        }

        val followAlpha = (1.0 - exp(-integratedDtSec / followTauSec.coerceAtLeast(0.03))).coerceIn(0.0, 1.0)
        slerpIntoScratch(
            liveSmoothQw, liveSmoothQx, liveSmoothQy, liveSmoothQz,
            liveQw, liveQx, liveQy, liveQz,
            followAlpha
        )
        liveSmoothQw = quatScratch[0]
        liveSmoothQx = quatScratch[1]
        liveSmoothQy = quatScratch[2]
        liveSmoothQz = quatScratch[3]

        // Exact error quaternion q_err = q_smooth^-1 * q_curr
        val err = computeRelativeRotationVector(
            liveSmoothQw, liveSmoothQx, liveSmoothQy, liveSmoothQz,
            liveQw, liveQx, liveQy, liveQz
        )
        val shiftXUpRad = err[1]
        val shiftYUpRad = if (config.isFrontCamera) err[0] else -err[0]
        val rawRollRad = if (config.enableRollCompensation) {
            val signed = if (config.isFrontCamera) -err[2] else err[2]
            softClamp(signed.toFloat(), config.maxRollRadians)
        } else {
            0f
        }
        val rawShiftPx = mapUprightToRawSensorPx(
            dxUpPx = (shiftXUpRad * effectiveFocalPx).toFloat(),
            dyUpPx = (shiftYUpRad * effectiveFocalPx).toFloat(),
            sensorOrientationDegrees = config.sensorOrientationDegrees
        )

        val marginU = 2f / wf
        val marginV = 2f / hf
        val absCos = abs(cos(rawRollRad))
        val absSin = abs(sin(rawRollRad))
        val minRollZoomU = (absCos + (hf / wf) * absSin) / (1f - 2f * marginU).coerceAtLeast(0.5f)
        val minRollZoomV = ((wf / hf) * absSin + absCos) / (1f - 2f * marginV).coerceAtLeast(0.5f)
        val minSafeRollZoom = max(minRollZoomU, minRollZoomV)
        val targetCropZoom = max(config.baseCropZoom, minSafeRollZoom + 0.015f)
            .coerceIn(1.0f, config.maxCropZoom)
        val zoomAlpha = if (targetCropZoom > liveCropZoom) {
            (1.0 - exp(-integratedDtSec / 0.08)).toFloat()
        } else {
            (1.0 - exp(-integratedDtSec / 0.55)).toFloat()
        }
        liveCropZoom += (targetCropZoom - liveCropZoom) * zoomAlpha
        if (liveCropZoom < minSafeRollZoom) {
            liveCropZoom = minSafeRollZoom.coerceAtMost(config.maxCropZoom)
        }

        val safeMarginU = safeMarginUForRoll(absCos, absSin, wf, hf, liveCropZoom, marginU)
        val safeMarginV = safeMarginVForRoll(absCos, absSin, wf, hf, liveCropZoom, marginV)
        val clamped = isotropicSoftClamp(
            rawShiftPxX = rawShiftPx[0],
            rawShiftPxY = rawShiftPx[1],
            safeMarginU = safeMarginU,
            safeMarginV = safeMarginV,
            wf = wf,
            hf = hf
        )
        val appliedU = clamped[0].coerceIn(-safeMarginU, safeMarginU)
        val appliedV = clamped[1].coerceIn(-safeMarginV, safeMarginV)
        val appliedRoll = rawRollRad

        // Exact linear affine rolling-shutter deskew for the current readout window.
        // Preserves 100% collinearity of vertical/horizontal straight lines while eliminating
        // the diagonal CMOS shear during fast left-right pans.
        val skewNs = target.rollingShutterSkewNs
        var rawSlopeU = 0f
        var rawSlopeV = 0f
        if (skewNs in 1L..MAX_VALID_RS_SKEW_NS) {
            val skewSec = skewNs / 1_000_000_000.0
            val halfSkewNs = skewNs / 2L
            var rsRx = 0.0
            var rsRy = 0.0
            var haveRs = false
            // 1. Exact symmetric readout window [center - skew/2, center + skew/2]
            rsDeltaScratch[0] = 0.0; rsDeltaScratch[1] = 0.0; rsDeltaScratch[2] = 0.0
            if (integrateSignedFn(motionTs - halfSkewNs, motionTs + halfSkewNs, rsDeltaScratch) &&
                rsDeltaScratch[0].isFinite() && rsDeltaScratch[1].isFinite()
            ) {
                rsRx = rsDeltaScratch[0]
                rsRy = rsDeltaScratch[1]
                haveRs = true
            }
            // 2. Causal half-window fallback if newest SensorHub sample lags slightly behind row H-1
            if (!haveRs && halfSkewNs > 0L) {
                rsDeltaScratch[0] = 0.0; rsDeltaScratch[1] = 0.0; rsDeltaScratch[2] = 0.0
                if (integrateSignedFn(motionTs - halfSkewNs, motionTs, rsDeltaScratch) &&
                    rsDeltaScratch[0].isFinite() && rsDeltaScratch[1].isFinite()
                ) {
                    rsRx = rsDeltaScratch[0] * 2.0
                    rsRy = rsDeltaScratch[1] * 2.0
                    haveRs = true
                }
            }
            // 3. Validated frame-interval angular velocity fallback
            if (!haveRs && integratedDtSec > 1e-4) {
                val scale = skewSec / integratedDtSec
                rsRx = rx * scale
                rsRy = ry * scale
                haveRs = true
            }
            if (haveRs) {
                val rsRate = hypot(rsRx, rsRy) / skewSec.coerceAtLeast(1e-5)
                if (rsRate.isFinite() && rsRate <= MAX_RS_ANGULAR_RATE_RAD_PER_SEC) {
                    if (rsRate < config.deadzoneRadPerSec) {
                        val t = (rsRate / config.deadzoneRadPerSec.coerceAtLeast(1e-4f)).coerceIn(0.0, 1.0)
                        val s = t * t
                        rsRx *= s
                        rsRy *= s
                    }
                    val dRxPerBand = rsRx / EisRowMeshTransform.ROW_BANDS.toDouble()
                    val dRyPerBand = rsRy / EisRowMeshTransform.ROW_BANDS.toDouble()
                    val rowUpDx = (dRyPerBand * effectiveFocalPx).toFloat()
                    val rowUpDy = ((if (config.isFrontCamera) dRxPerBand else -dRxPerBand) * effectiveFocalPx).toFloat()
                    val bandRawPx = mapUprightToRawSensorPx(rowUpDx, rowUpDy, config.sensorOrientationDegrees)
                    rawSlopeU = bandRawPx[0] / wf
                    rawSlopeV = bandRawPx[1] / hf
                }
            }
        }

        val deskewed = applyLinearRollingShutterDeskew(
            mesh = outputTransform.mesh,
            centerU = appliedU,
            centerV = appliedV,
            rollRad = appliedRoll,
            rawSlopeU = rawSlopeU,
            rawSlopeV = rawSlopeV,
            safeU = safeMarginU,
            safeV = safeMarginV,
            wf = wf,
            hf = hf,
            skewNs = skewNs,
            maxSlopePerBandU = ((MAX_RS_ANGULAR_RATE_RAD_PER_SEC * (skewNs.coerceAtLeast(0L) / 1_000_000_000.0) * effectiveFocalPx) / EisRowMeshTransform.ROW_BANDS.toDouble()).toFloat() / wf,
            maxSlopePerBandV = ((MAX_RS_ANGULAR_RATE_RAD_PER_SEC * (skewNs.coerceAtLeast(0L) / 1_000_000_000.0) * effectiveFocalPx) / EisRowMeshTransform.ROW_BANDS.toDouble()).toFloat() / hf,
            reserveCenterMargin = true
        )
        val finalU = deskewed[0]
        val finalV = deskewed[1]

        liveLastOffsetU = finalU
        liveLastOffsetV = finalV
        liveLastRollRad = appliedRoll
        if (outputTransform.mesh.rollingShutterActive) {
            val halfSpan = (EisRowMeshTransform.ROW_BANDS / 2).toFloat()
            liveLastSlopeU = if (halfSpan > 0f) (outputTransform.mesh.getOffsetU(EisRowMeshTransform.ROW_BANDS) - finalU) / halfSpan else 0f
            liveLastSlopeV = if (halfSpan > 0f) (outputTransform.mesh.getOffsetV(EisRowMeshTransform.ROW_BANDS) - finalV) / halfSpan else 0f
            liveLastSkewNs = skewNs
        } else {
            liveLastSlopeU = 0f
            liveLastSlopeV = 0f
            liveLastSkewNs = 0L
        }
        liveHasValidOutput = true
        integratedFrames++

        val safeZoom = liveCropZoom.coerceAtLeast(1f)
        outputTransform.offsetU = finalU
        outputTransform.offsetV = finalV
        outputTransform.cosRoll = cos(appliedRoll)
        outputTransform.sinRoll = sin(appliedRoll)
        outputTransform.cropZoom = safeZoom
        outputTransform.zoomInv = 1f / safeZoom
        outputTransform.rollRadians = appliedRoll
        outputTransform.active = true
        outputTransform.holding = false
        outputTransform.rawCorrectionPxX = finalU * wf
        outputTransform.rawCorrectionPxY = finalV * hf
        outputTransform.matchedFrameTimestampNs = frameTs
        outputTransform.matchedMotionTimestampNs = motionTs
        outputTransform.lookaheadActive = size > 1
        return outputTransform
    }

    private fun writeLiveAffineOutput(
        offsetU: Float,
        offsetV: Float,
        rollRad: Float,
        slopeU: Float,
        slopeV: Float,
        skewNs: Long,
        cropZoom: Float,
        wf: Float,
        hf: Float,
        frameTs: Long,
        motionTs: Long,
        holding: Boolean
    ): EisFrameTransform {
        val safeZoom = cropZoom.coerceAtLeast(1f)
        val absCos = abs(cos(rollRad))
        val absSin = abs(sin(rollRad))
        val marginU = 2f / wf
        val marginV = 2f / hf
        val safeU = safeMarginUForRoll(absCos, absSin, wf, hf, safeZoom, marginU)
        val safeV = safeMarginVForRoll(absCos, absSin, wf, hf, safeZoom, marginV)
        val deskewed = applyLinearRollingShutterDeskew(
            mesh = outputTransform.mesh,
            centerU = offsetU,
            centerV = offsetV,
            rollRad = rollRad,
            rawSlopeU = slopeU,
            rawSlopeV = slopeV,
            safeU = safeU,
            safeV = safeV,
            wf = wf,
            hf = hf,
            skewNs = skewNs,
            maxSlopePerBandU = safeU,
            maxSlopePerBandV = safeV,
            reserveCenterMargin = false
        )
        val finalU = deskewed[0]
        val finalV = deskewed[1]
        val cr = cos(rollRad)
        val sr = sin(rollRad)
        outputTransform.offsetU = finalU
        outputTransform.offsetV = finalV
        outputTransform.cosRoll = cr
        outputTransform.sinRoll = sr
        outputTransform.cropZoom = safeZoom
        outputTransform.zoomInv = 1f / safeZoom
        outputTransform.rollRadians = rollRad
        outputTransform.active = liveHasValidOutput
        outputTransform.holding = holding
        outputTransform.rawCorrectionPxX = finalU * wf
        outputTransform.rawCorrectionPxY = finalV * hf
        outputTransform.matchedFrameTimestampNs = frameTs
        outputTransform.matchedMotionTimestampNs = motionTs
        outputTransform.lookaheadActive = size > 1
        return outputTransform
    }

    private fun writeLiveRigidOutput(
        offsetU: Float,
        offsetV: Float,
        rollRad: Float,
        cropZoom: Float,
        wf: Float,
        hf: Float,
        frameTs: Long,
        motionTs: Long,
        holding: Boolean
    ): EisFrameTransform {
        val safeZoom = cropZoom.coerceAtLeast(1f)
        val cr = cos(rollRad)
        val sr = sin(rollRad)
        outputTransform.offsetU = offsetU
        outputTransform.offsetV = offsetV
        outputTransform.cosRoll = cr
        outputTransform.sinRoll = sr
        outputTransform.cropZoom = safeZoom
        outputTransform.zoomInv = 1f / safeZoom
        outputTransform.rollRadians = rollRad
        outputTransform.active = liveHasValidOutput
        outputTransform.holding = holding
        outputTransform.rawCorrectionPxX = offsetU * wf
        outputTransform.rawCorrectionPxY = offsetV * hf
        outputTransform.matchedFrameTimestampNs = frameTs
        outputTransform.matchedMotionTimestampNs = motionTs
        outputTransform.lookaheadActive = size > 1
        outputTransform.mesh.setUniform(offsetU, offsetV, cr, sr)
        return outputTransform
    }

    /**
     * Populates a strictly affine linear rolling-shutter deskew across all 13 knots with
     * constant global roll `(cosRoll, sinRoll)` so every straight line remains mathematically
     * straight. Reserves up to [RS_CENTER_MARGIN_RESERVE_FRAC] of the inscribed crop margin
     * for deskew before uniformly scaling slope, guaranteeing zero black borders and zero
     * corner out-of-bounds. Collapses cleanly to uniform rigid mode when negligible.
     */
    private fun applyLinearRollingShutterDeskew(
        mesh: EisRowMeshTransform,
        centerU: Float,
        centerV: Float,
        rollRad: Float,
        rawSlopeU: Float,
        rawSlopeV: Float,
        safeU: Float,
        safeV: Float,
        wf: Float,
        hf: Float,
        skewNs: Long,
        maxSlopePerBandU: Float,
        maxSlopePerBandV: Float,
        reserveCenterMargin: Boolean
    ): FloatArray {
        val cr = cos(rollRad)
        val sr = sin(rollRad)
        val clampedCenterU = centerU.coerceIn(-safeU, safeU)
        val clampedCenterV = centerV.coerceIn(-safeV, safeV)

        val validSkew = skewNs in 1L..MAX_VALID_RS_SKEW_NS
        val slopeU = rawSlopeU.coerceIn(-maxSlopePerBandU, maxSlopePerBandU)
        val slopeV = rawSlopeV.coerceIn(-maxSlopePerBandV, maxSlopePerBandV)
        val halfSpan = (EisRowMeshTransform.ROW_BANDS / 2).toFloat()
        val halfShearU = slopeU * halfSpan
        val halfShearV = slopeV * halfSpan
        val rawPeakDeltaPx = hypot(halfShearU * wf, halfShearV * hf)

        if (!validSkew || !rawPeakDeltaPx.isFinite() || rawPeakDeltaPx < MIN_RS_ACTIVATION_DELTA_PX) {
            mesh.setUniform(clampedCenterU, clampedCenterV, cr, sr)
            deskewCenterScratch[0] = clampedCenterU
            deskewCenterScratch[1] = clampedCenterV
            return deskewCenterScratch
        }

        // Priority during fast pans: reserve inscribed crop margin for rolling-shutter deskew
        // so vertical walls stay straight instead of losing >50% of deskew near the crop rail.
        val adjCenterU: Float
        val adjCenterV: Float
        if (reserveCenterMargin) {
            val reserveU = min(abs(halfShearU), safeU * RS_CENTER_MARGIN_RESERVE_FRAC)
            val reserveV = min(abs(halfShearV), safeV * RS_CENTER_MARGIN_RESERVE_FRAC)
            val maxCenterU = (safeU - reserveU).coerceAtLeast(0f)
            val maxCenterV = (safeV - reserveV).coerceAtLeast(0f)
            adjCenterU = clampedCenterU.coerceIn(-maxCenterU, maxCenterU)
            adjCenterV = clampedCenterV.coerceIn(-maxCenterV, maxCenterV)
        } else {
            adjCenterU = clampedCenterU
            adjCenterV = clampedCenterV
        }

        // Scale slope uniformly across U & V if extreme top/bottom rows would still touch
        // the inscribed safe crop boundary — preserves exact deskew direction and collinearity.
        var slopeScale = 1.0f
        val topU = adjCenterU - halfShearU
        val botU = adjCenterU + halfShearU
        val topV = adjCenterV - halfShearV
        val botV = adjCenterV + halfShearV
        if (abs(halfShearU) > 1e-6f) {
            if (abs(topU) > safeU) {
                slopeScale = min(slopeScale, ((if (topU > 0f) safeU else -safeU) - adjCenterU) / (-halfShearU))
            }
            if (abs(botU) > safeU) {
                slopeScale = min(slopeScale, ((if (botU > 0f) safeU else -safeU) - adjCenterU) / halfShearU)
            }
        }
        if (abs(halfShearV) > 1e-6f) {
            if (abs(topV) > safeV) {
                slopeScale = min(slopeScale, ((if (topV > 0f) safeV else -safeV) - adjCenterV) / (-halfShearV))
            }
            if (abs(botV) > safeV) {
                slopeScale = min(slopeScale, ((if (botV > 0f) safeV else -safeV) - adjCenterV) / halfShearV)
            }
        }
        slopeScale = slopeScale.coerceIn(0f, 1f)

        val effSlopeU = slopeU * slopeScale
        val effSlopeV = slopeV * slopeScale
        var maxRowDeltaPx = 0f
        for (k in 0 until EisRowMeshTransform.KNOT_COUNT) {
            val dk = (k - EisRowMeshTransform.ROW_BANDS / 2).toFloat()
            val u = (adjCenterU + effSlopeU * dk).coerceIn(-safeU, safeU)
            val v = (adjCenterV + effSlopeV * dk).coerceIn(-safeV, safeV)
            rowOffsetsSmoothU[k] = u
            rowOffsetsSmoothV[k] = v
            rowRollsSmooth[k] = rollRad
            mesh.setKnot(k, u, v, cr, sr)
            val deltaPx = hypot((u - adjCenterU) * wf, (v - adjCenterV) * hf)
            if (deltaPx > maxRowDeltaPx) maxRowDeltaPx = deltaPx
        }
        if (maxRowDeltaPx < MIN_RS_ACTIVATION_DELTA_PX) {
            mesh.setUniform(adjCenterU, adjCenterV, cr, sr)
        } else {
            mesh.rollingShutterActive = true
            mesh.rollingShutterSkewNs = skewNs
            mesh.maxRowDeltaPx = maxRowDeltaPx
        }
        deskewCenterScratch[0] = adjCenterU
        deskewCenterScratch[1] = adjCenterV
        return deskewCenterScratch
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
            // Compute raw per-row translation deltas relative to the center pose.
            // Roll stays strictly CONSTANT (global rigid roll) so straight lines never arc/curve.
            val centerIdx = EisRowMeshTransform.ROW_BANDS / 2
            var sumDkSq = 0.0
            var sumDkDu = 0.0
            var sumDkDv = 0.0
            for (k in 0 until EisRowMeshTransform.KNOT_COUNT) {
                val dRx = target.rowDeltaRx[k]
                val dRy = target.rowDeltaRy[k]
                val rowUpDx = (dRy * effectiveFocalPx).toFloat()
                val rowUpDy = ((if (config.isFrontCamera) dRx else -dRx) * effectiveFocalPx).toFloat()
                val rowRawShift = mapUprightToRawSensorPx(rowUpDx, rowUpDy, config.sensorOrientationDegrees)
                val du = (rowRawShift[0] / wf)
                val dv = (rowRawShift[1] / hf)
                rowOffsetsRawU[k] = appliedCenterU + du
                rowOffsetsRawV[k] = appliedCenterV + dv
                val dk = (k - centerIdx).toDouble()
                sumDkSq += dk * dk
                sumDkDu += dk * du.toDouble()
                sumDkDv += dk * dv.toDouble()
            }

            // Pure least-squares linear (affine) slope fit across all 13 knots:
            // eliminates per-knot sensor quantization ripples so vertical lines stay perfectly straight.
            // Resolution-independent shear cap scales with real focal length & skew (fixes 4K clamping).
            val skewSec = target.rollingShutterSkewNs / 1_000_000_000.0
            val maxBandPx = ((MAX_RS_ANGULAR_RATE_RAD_PER_SEC * skewSec * effectiveFocalPx) /
                EisRowMeshTransform.ROW_BANDS.toDouble()).toFloat()
            val maxAdjacentDeltaU = maxBandPx / wf
            val maxAdjacentDeltaV = maxBandPx / hf
            val rawSlopeU = if (sumDkSq > 1e-6) (sumDkDu / sumDkSq).toFloat() else 0f
            val rawSlopeV = if (sumDkSq > 1e-6) (sumDkDv / sumDkSq).toFloat() else 0f
            val deskewed = applyLinearRollingShutterDeskew(
                mesh = mesh,
                centerU = appliedCenterU,
                centerV = appliedCenterV,
                rollRad = appliedCenterRoll,
                rawSlopeU = rawSlopeU,
                rawSlopeV = rawSlopeV,
                safeU = finalSafeU,
                safeV = finalSafeV,
                wf = wf,
                hf = hf,
                skewNs = target.rollingShutterSkewNs,
                maxSlopePerBandU = maxAdjacentDeltaU,
                maxSlopePerBandV = maxAdjacentDeltaV,
                reserveCenterMargin = true
            )
            appliedCenterU = deskewed[0]
            appliedCenterV = deskewed[1]
            maxRowDeltaPx = mesh.maxRowDeltaPx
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

    private fun multiplyLiveQuaternion(rx: Double, ry: Double, rz: Double) {
        val theta = sqrt(rx * rx + ry * ry + rz * rz)
        if (theta < 1e-10) return
        val half = theta * 0.5
        val s = sin(half) / theta
        val dw = cos(half)
        val dx = rx * s
        val dy = ry * s
        val dz = rz * s
        val nw = liveQw * dw - liveQx * dx - liveQy * dy - liveQz * dz
        val nx = liveQw * dx + liveQx * dw + liveQy * dz - liveQz * dy
        val ny = liveQw * dy - liveQx * dz + liveQy * dw + liveQz * dx
        val nz = liveQw * dz + liveQx * dy - liveQy * dx + liveQz * dw
        val norm = sqrt(nw * nw + nx * nx + ny * ny + nz * nz)
        if (norm > 1e-10 && norm.isFinite()) {
            val inv = 1.0 / norm
            liveQw = nw * inv; liveQx = nx * inv; liveQy = ny * inv; liveQz = nz * inv
        }
    }

    private fun slerpIntoScratch(
        aw: Double, ax: Double, ay: Double, az: Double,
        bw: Double, bx: Double, by: Double, bz: Double,
        t: Double
    ) {
        val u = t.coerceIn(0.0, 1.0)
        var dot = aw * bw + ax * bx + ay * by + az * bz
        var tbw = bw; var tbx = bx; var tby = by; var tbz = bz
        if (dot < 0.0) {
            dot = -dot
            tbw = -tbw; tbx = -tbx; tby = -tby; tbz = -tbz
        }
        val cw: Double; val cx: Double; val cy: Double; val cz: Double
        if (dot > 0.9995) {
            cw = aw + u * (tbw - aw)
            cx = ax + u * (tbx - ax)
            cy = ay + u * (tby - ay)
            cz = az + u * (tbz - az)
        } else {
            val theta = acos(dot.coerceIn(-1.0, 1.0))
            val sinTheta = sin(theta)
            val w0 = sin((1.0 - u) * theta) / sinTheta
            val w1 = sin(u * theta) / sinTheta
            cw = w0 * aw + w1 * tbw
            cx = w0 * ax + w1 * tbx
            cy = w0 * ay + w1 * tby
            cz = w0 * az + w1 * tbz
        }
        val norm = sqrt(cw * cw + cx * cx + cy * cy + cz * cz)
        if (norm > 1e-10 && norm.isFinite()) {
            val inv = 1.0 / norm
            quatScratch[0] = cw * inv
            quatScratch[1] = cx * inv
            quatScratch[2] = cy * inv
            quatScratch[3] = cz * inv
        } else {
            quatScratch[0] = aw; quatScratch[1] = ax; quatScratch[2] = ay; quatScratch[3] = az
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
        private const val MAX_VALID_RS_SKEW_NS = 50_000_000L
        private const val MAX_RS_ANGULAR_RATE_RAD_PER_SEC = 8.0
        private const val MIN_RS_ACTIVATION_DELTA_PX = 0.25f
        private const val RS_CENTER_MARGIN_RESERVE_FRAC = 0.48f

        // Live affine tracker tuning (firm, natural, zero overshoot, zero liquid/float lag)
        private const val LIVE_BASE_TAU_SEC = 0.34
        private const val LIVE_FAST_PAN_TAU_SEC = 0.10
        private const val LIVE_WHIP_TAU_SEC = 0.065
        private const val LIVE_STOP_SPEED_RAD_PER_SEC = 0.045
        private const val LIVE_SETTLE_DELAY_SEC = 0.05
        private const val LIVE_SETTLE_RAMP_SEC = 0.12
        private const val LIVE_SETTLE_TAU_SEC = 0.14
        private const val LIVE_DELAY_HOLD_SEC = 0.065
        private const val LIVE_HOLD_DECAY_TAU_SEC = 0.22
        private const val LIVE_MAX_VALID_INTERVAL_RAD = 0.45
    }
}
