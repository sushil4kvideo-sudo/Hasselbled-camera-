package com.example.camera

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Pure Kotlin, zero-allocation real-time Electronic Image Stabilization (EIS+) core.
 *
 * Operates directly in raw unrotated sensor buffer UV space (`[0, 1]^2`, top-down rows)
 * so both the fused 1-pass renderer and multi-pass FBO renderer (plus preview and MP4 encoder)
 * receive identical, mathematically synchronized roll + pitch/yaw compensation with zero
 * black borders and smooth, zoom-pump-free crop control.
 */
internal data class EisConfig(
    val width: Int,
    val height: Int,
    val sensorOrientationDegrees: Int,
    val isFrontCamera: Boolean,
    val focalLengthPx: Float,
    val zoomRatio: Float = 1.0f,
    val baseCropZoom: Float = 1.25f,
    val maxCropZoom: Float = 1.25f,
    val enableRollCompensation: Boolean = true,
    val maxRollRadians: Float = Math.toRadians(3.8).toFloat(),
    /** Pan-follow time constant in seconds (frame-rate independent). */
    val panFollowTauSec: Float = 0.62f,
    /** Faster follow time constant during strong intentional pans so framing never hits the rail. */
    val fastPanTauSec: Float = 0.18f,
    /** Gyro angular speed (rad/s) below which residual noise is damped toward zero drift. */
    val deadzoneRadPerSec: Float = 0.008f,
    /** Maximum gap between consecutive frames before decaying smoothly instead of integrating. */
    val maxFrameDeltaNs: Long = 180_000_000L,
    /** Camera Pro Position Lock mode: locks pitch, yaw, and roll onto a fixed reference pose. */
    val positionLockEnabled: Boolean = false
) {
    companion object {
        const val DEFAULT_BASE_CROP_ZOOM = 1.25f
        const val DEFAULT_MAX_CROP_ZOOM = 1.25f
        val DEFAULT_MAX_ROLL_RADIANS = Math.toRadians(3.8).toFloat()
        val POSITION_LOCK_MAX_ROLL_RADIANS = Math.toRadians(15.0).toFloat()
    }
}

internal class EisFrameTransform {
    @JvmField var offsetU: Float = 0f
    @JvmField var offsetV: Float = 0f
    @JvmField var cosRoll: Float = 1f
    @JvmField var sinRoll: Float = 0f
    @JvmField var zoomInv: Float = 1f
    @JvmField var cropZoom: Float = 1f
    @JvmField var rollRadians: Float = 0f
    @JvmField var active: Boolean = false
    @JvmField var holding: Boolean = false
    @JvmField var rawCorrectionPxX: Float = 0f
    @JvmField var rawCorrectionPxY: Float = 0f
    @JvmField var matchedFrameTimestampNs: Long = 0L
    @JvmField var matchedMotionTimestampNs: Long = 0L
    @JvmField var lookaheadActive: Boolean = false
    @JvmField val mesh: EisRowMeshTransform = EisRowMeshTransform()

    fun setIdentity() {
        offsetU = 0f
        offsetV = 0f
        cosRoll = 1f
        sinRoll = 0f
        zoomInv = 1f
        cropZoom = 1f
        rollRadians = 0f
        active = false
        holding = false
        rawCorrectionPxX = 0f
        rawCorrectionPxY = 0f
        matchedFrameTimestampNs = 0L
        matchedMotionTimestampNs = 0L
        lookaheadActive = false
        mesh.setIdentity()
    }
}

/**
 * Synchronizes Camera2/CameraX frame timestamps onto the Android `elapsedRealtimeNanos()`
 * clock domain used by `SensorEvent.timestamp`.
 *
 * - When `SENSOR_INFO_TIMESTAMP_SOURCE == REALTIME`, image timestamps are ALREADY on the exact
 *   same monotonic clock as gyroscope events, so we apply zero offset (never injecting callback
 *   latency as a bogus constant phase lag).
 * - When `UNKNOWN`, we estimate a stable epoch bridge using the minimum observed arrival latency
 *   across a rolling window (ignoring upward HAL/IPC latency spikes) and rebase only on large
 *   discontinuities (e.g., lens handoff resetting sensor clock).
 * - Optional exposure midpoint shift (`exposureTimeNs / 2`) centers the integration window on
 *   the actual shutter exposure instead of start-of-exposure.
 */
internal class EisClockSynchronizer(
    @Volatile private var timestampSourceRealtime: Boolean = false
) {
    private val lock = Any()
    private var unknownEpochOffsetNs: Long? = null
    private var minLatencyAnchorNs: Long = Long.MAX_VALUE
    private var lastRawImageTimestampNs: Long = 0L
    private var framesSinceReset: Int = 0
    @Volatile var lastCameraGapMs: Float = 0f
        private set
    @Volatile var maxCameraGapMs: Float = 0f
        private set
    @Volatile var duplicateFrameCount: Long = 0L
        private set
    @Volatile var outOfOrderFrameCount: Long = 0L
        private set

    val isRealtimeSource: Boolean get() = timestampSourceRealtime

    fun setTimestampSourceRealtime(isRealtime: Boolean) {
        synchronized(lock) {
            if (timestampSourceRealtime != isRealtime) {
                timestampSourceRealtime = isRealtime
                unknownEpochOffsetNs = null
                minLatencyAnchorNs = Long.MAX_VALUE
                lastRawImageTimestampNs = 0L
                framesSinceReset = 0
                lastCameraGapMs = 0f
                maxCameraGapMs = 0f
                duplicateFrameCount = 0L
                outOfOrderFrameCount = 0L
            }
        }
    }

    fun reset() {
        synchronized(lock) {
            unknownEpochOffsetNs = null
            minLatencyAnchorNs = Long.MAX_VALUE
            lastRawImageTimestampNs = 0L
            framesSinceReset = 0
            lastCameraGapMs = 0f
            maxCameraGapMs = 0f
            duplicateFrameCount = 0L
            outOfOrderFrameCount = 0L
        }
    }

    /**
     * Maps raw camera image timestamp to `elapsedRealtimeNanos()` centered on exposure midpoint
     * (and center-row readout midpoint when real Camera2 `SENSOR_ROLLING_SHUTTER_SKEW` is reported).
     *
     * Never fabricates readout timing: when [rollingShutterSkewNs] is 0 or unavailable, zero
     * rolling-shutter shift is applied.
     */
    fun mapToMotionTimestampNs(
        imageTimestampNs: Long,
        realtimeAtIngestNs: Long,
        exposureTimeNs: Long = 0L,
        rollingShutterSkewNs: Long = 0L
    ): Long {
        if (imageTimestampNs <= 0L) return realtimeAtIngestNs
        val exposureHalfNs = if (exposureTimeNs in 1L..50_000_000L) exposureTimeNs / 2L else 0L
        val rollingHalfNs = if (rollingShutterSkewNs in 1L..50_000_000L) rollingShutterSkewNs / 2L else 0L
        val midpointShiftNs = exposureHalfNs + rollingHalfNs
        synchronized(lock) {
            val priorRaw = lastRawImageTimestampNs
            if (priorRaw > 0L) {
                when {
                    imageTimestampNs == priorRaw -> duplicateFrameCount++
                    imageTimestampNs < priorRaw -> outOfOrderFrameCount++
                    else -> {
                        val gapMs = (imageTimestampNs - priorRaw) / 1_000_000f
                        lastCameraGapMs = gapMs
                        if (gapMs > maxCameraGapMs) maxCameraGapMs = gapMs
                    }
                }
            }
            if (timestampSourceRealtime) {
                // Verify clock sanity: if a buggy HAL claims REALTIME but uses a totally unrelated
                // epoch (>5s away from elapsedRealtimeNanos), fall back cleanly to bridged mode.
                val diff = realtimeAtIngestNs - imageTimestampNs
                if (diff in -500_000_000L..5_000_000_000L) {
                    lastRawImageTimestampNs = max(lastRawImageTimestampNs, imageTimestampNs)
                    return imageTimestampNs + midpointShiftNs
                }
            }

            // Ignore out-of-order / duplicate timestamps for latency-envelope estimation so a stale
            // frame cannot corrupt the clock offset bridge.
            val prevRaw = lastRawImageTimestampNs
            val isStaleRaw = prevRaw > 0L && imageTimestampNs <= prevRaw &&
                (prevRaw - imageTimestampNs) < 250_000_000L
            if (isStaleRaw) {
                val offset = unknownEpochOffsetNs ?: (realtimeAtIngestNs - imageTimestampNs)
                return imageTimestampNs + offset + midpointShiftNs
            }
            lastRawImageTimestampNs = imageTimestampNs

            val candidateOffset = realtimeAtIngestNs - imageTimestampNs
            val currentOffset = unknownEpochOffsetNs
            val currentMapped = currentOffset?.let { imageTimestampNs + it }
            val needsRebase = currentMapped == null ||
                abs(currentMapped - realtimeAtIngestNs) > 250_000_000L

            val chosenOffset = if (needsRebase) {
                minLatencyAnchorNs = candidateOffset
                framesSinceReset = 1
                candidateOffset
            } else {
                framesSinceReset++
                // If an earlier frame arrived with unusually high callback latency, candidateOffset
                // is larger than the true clock offset. Tracking the lower envelope removes latency
                // bias without jumping on normal jitter spikes.
                val effective = if (candidateOffset < minLatencyAnchorNs) {
                    minLatencyAnchorNs = candidateOffset
                    candidateOffset
                } else if (framesSinceReset <= 30 && candidateOffset < currentOffset) {
                    candidateOffset
                } else {
                    currentOffset
                }
                effective
            }
            unknownEpochOffsetNs = chosenOffset
            return imageTimestampNs + chosenOffset + midpointShiftNs
        }
    }
}

/**
 * Real-time 3D quaternion gyro stabilizer with:
 * - Zero heap allocations per video frame.
 * - Continuous trapezoidal gyro integration across `[prevFrameNs, currFrameNs]`.
 * - Frame-rate-independent spherical linear interpolation (`slerp`) pan-following filter.
 * - Soft-knee saturation so fast pans never stick abruptly against the crop rail.
 * - Smooth crop zoom ramp and hold/decay behavior across brief dropped frames or gyro gaps.
 * - Exact device-gyro -> raw-sensor-UV axis mapping for rear and front cameras at 0/90/180/270 deg.
 */
internal class EisStabilizerEngine {
    // Current camera orientation quaternion (unit quaternion: w, x, y, z)
    private var qw = 1.0
    private var qx = 0.0
    private var qy = 0.0
    private var qz = 0.0

    // Smoothed camera orientation quaternion (follows intentional pans)
    private var sqw = 1.0
    private var sqx = 0.0
    private var sqy = 0.0
    private var sqz = 0.0

    // Last applied output state (used for graceful hold/decay on brief gaps)
    private var lastOffsetU = 0f
    private var lastOffsetV = 0f
    private var lastRollRad = 0f
    private var currentCropZoom = 1.0f

    private var lastTimestampNs = 0L
    private var lastSeenTimestampNs = 0L
    private var heldDurationSec = 0.0
    private var stationaryDurationSec = 0.0
    private var recoveryBlendRemainingSec = 0.0
    private var hasValidMotion = false

    // Scratch array for zero-alloc interval integration: [rx, ry, rz]
    private val deltaAngleScratch = DoubleArray(3)
    val outputTransform = EisFrameTransform()

    // Diagnostics counters
    var integratedFrames: Long = 0L
        private set
    var heldFrames: Long = 0L
        private set
    var lastFrameGapMs: Float = 0f
        private set

    fun reset() {
        qw = 1.0; qx = 0.0; qy = 0.0; qz = 0.0
        sqw = 1.0; sqx = 0.0; sqy = 0.0; sqz = 0.0
        lastOffsetU = 0f
        lastOffsetV = 0f
        lastRollRad = 0f
        currentCropZoom = 1.0f
        lastTimestampNs = 0L
        lastSeenTimestampNs = 0L
        heldDurationSec = 0.0
        stationaryDurationSec = 0.0
        recoveryBlendRemainingSec = 0.0
        hasValidMotion = false
        integratedFrames = 0L
        heldFrames = 0L
        lastFrameGapMs = 0f
        outputTransform.setIdentity()
    }

    /**
     * Smoothly updates EIS state when disabled (ramps crop & offset smoothly back to identity
     * or snaps instantly when [immediate] is true).
     */
    fun updateDisabled(immediate: Boolean = false): EisFrameTransform {
        if (immediate || (abs(lastOffsetU) < 1e-4f && abs(lastOffsetV) < 1e-4f &&
                abs(lastRollRad) < 1e-4f && currentCropZoom <= 1.001f)
        ) {
            reset()
            return outputTransform
        }
        // Smooth exit over ~6 frames so toggling EIS off never causes a jarring jump.
        lastOffsetU *= 0.65f
        lastOffsetV *= 0.65f
        lastRollRad *= 0.65f
        currentCropZoom += (1.0f - currentCropZoom) * 0.35f
        hasValidMotion = false
        lastTimestampNs = 0L
        lastSeenTimestampNs = 0L
        heldDurationSec = 0.0
        stationaryDurationSec = 0.0
        recoveryBlendRemainingSec = 0.0
        qw = 1.0; qx = 0.0; qy = 0.0; qz = 0.0
        sqw = 1.0; sqx = 0.0; sqy = 0.0; sqz = 0.0

        outputTransform.offsetU = lastOffsetU
        outputTransform.offsetV = lastOffsetV
        outputTransform.cosRoll = cos(lastRollRad)
        outputTransform.sinRoll = sin(lastRollRad)
        outputTransform.cropZoom = currentCropZoom
        outputTransform.zoomInv = 1f / currentCropZoom.coerceAtLeast(1f)
        outputTransform.rollRadians = lastRollRad
        outputTransform.active = false
        outputTransform.holding = false
        outputTransform.mesh.setUniform(lastOffsetU, lastOffsetV, outputTransform.cosRoll, outputTransform.sinRoll)
        return outputTransform
    }

    /**
     * Updates stabilization using a zero-alloc gyro integration callback.
     *
     * @param integrateFn `(fromNs, toNs, outDeltaRad) -> Boolean` returning true only when
     *   continuous, gap-free gyro samples bracket `[fromNs, toNs]`.
     */
    fun update(
        motionTimestampNs: Long,
        config: EisConfig,
        integrateFn: (fromNs: Long, toNs: Long, outDeltaRad: DoubleArray) -> Boolean
    ): EisFrameTransform {
        val w = config.width.coerceAtLeast(16)
        val h = config.height.coerceAtLeast(16)
        val effectiveFocalPx = (config.focalLengthPx * config.zoomRatio.coerceAtLeast(1f))
            .coerceAtLeast(1f)

        val prevNs = lastTimestampNs
        if (prevNs <= 0L) {
            lastTimestampNs = motionTimestampNs
            lastSeenTimestampNs = motionTimestampNs
            // First frame: stay smoothly at current crop/offset without jumping.
            return applyHeldTransform(
                w, h, config,
                stepDtSec = 0.0,
                rampTowardBaseCrop = false,
                advanceHold = false
            )
        }
        if (motionTimestampNs <= prevNs) {
            // Non-monotonic or duplicate timestamp: never move lastTimestampNs backward
            // (prevents double-integrating the same gyro interval on the next frame).
            return applyHeldTransform(
                w, h, config,
                stepDtSec = 0.0,
                rampTowardBaseCrop = hasValidMotion,
                advanceHold = false
            )
        }

        val prevSeenNs = lastSeenTimestampNs
        val stepDtSec = if (prevSeenNs > 0L && motionTimestampNs > prevSeenNs) {
            ((motionTimestampNs - prevSeenNs) / 1_000_000_000.0).coerceIn(0.001, 0.25)
        } else {
            0.0
        }
        if (motionTimestampNs > prevSeenNs) {
            lastSeenTimestampNs = motionTimestampNs
        }

        val dtNs = motionTimestampNs - prevNs
        lastFrameGapMs = dtNs / 1_000_000f
        if (dtNs > config.maxFrameDeltaNs) {
            // Long pause/stall: reset orientation accumulator gently, decay offset smoothly,
            // and arm a brief recovery blend so resuming motion never snaps.
            lastTimestampNs = motionTimestampNs
            qw = 1.0; qx = 0.0; qy = 0.0; qz = 0.0
            sqw = 1.0; sqx = 0.0; sqy = 0.0; sqz = 0.0
            stationaryDurationSec = 0.0
            if (hasValidMotion) {
                recoveryBlendRemainingSec = RECOVERY_BLEND_DURATION_SEC
            }
            return applyHeldTransform(
                w, h, config,
                stepDtSec = stepDtSec,
                rampTowardBaseCrop = hasValidMotion,
                advanceHold = true,
                forceDecay = true
            )
        }

        deltaAngleScratch[0] = 0.0
        deltaAngleScratch[1] = 0.0
        deltaAngleScratch[2] = 0.0
        val ok = integrateFn(prevNs, motionTimestampNs, deltaAngleScratch)

        if (!ok) {
            // Brief delayed gyro batch or dropped sensor sample: keep lastTimestampNs anchored
            // at prevNs so delayed SensorHub samples integrate without losing motion, and hold
            // steady before applying time-based synchronized decay.
            return applyHeldTransform(
                w, h, config,
                stepDtSec = stepDtSec,
                rampTowardBaseCrop = hasValidMotion,
                advanceHold = true,
                forceDecay = false
            )
        }

        lastTimestampNs = motionTimestampNs
        val dtSec = (dtNs / 1_000_000_000.0).coerceIn(0.001, 0.25)
        var rx = deltaAngleScratch[0]
        var ry = deltaAngleScratch[1]
        var rz = deltaAngleScratch[2]
        if (!rx.isFinite() || !ry.isFinite() || !rz.isFinite()) {
            return applyHeldTransform(
                w, h, config,
                stepDtSec = stepDtSec,
                rampTowardBaseCrop = hasValidMotion,
                advanceHold = true,
                forceDecay = false
            )
        }

        heldDurationSec = 0.0
        val angMag = sqrt(rx * rx + ry * ry + rz * rz)
        val angSpeedRadPerSec = angMag / dtSec

        // Suppress tiny sensor thermal bias when camera is stationary using C1 quadratic taper.
        if (angSpeedRadPerSec < config.deadzoneRadPerSec) {
            val t = (angSpeedRadPerSec / config.deadzoneRadPerSec.coerceAtLeast(1e-4f)).coerceIn(0.0, 1.0)
            val scale = t * t
            rx *= scale
            ry *= scale
            rz *= scale
        }

        // Track sustained stillness so pans settle crisply after stopping without rubber-band drift,
        // while keeping full walking lock during active motion.
        if (angSpeedRadPerSec < STATIONARY_SETTLE_SPEED_RAD_PER_SEC) {
            stationaryDurationSec = (stationaryDurationSec + dtSec).coerceAtMost(10.0)
        } else {
            stationaryDurationSec = 0.0
        }

        // Integrate incremental rotation vector into current unit quaternion: q_curr = q_curr * exp(r)
        integrateQuaternion(rx, ry, rz)

        // Compute angular deviation between current pose and smoothed pose to adapt pan speed.
        val errAngle = quaternionAngleBetween(sqw, sqx, sqy, sqz, qw, qx, qy, qz)
        // Small tremor/walking bob (< ~2.1 deg) stays firmly locked; larger intentional pan (> ~7.5 deg)
        // smoothly accelerates follow speed using a C1 smoothstep curve so there is no kink or rail hit.
        val panU = ((errAngle - 0.036) / 0.095).coerceIn(0.0, 1.0)
        val panT = panU * panU * (3.0 - 2.0 * panU)
        val baseTau = config.panFollowTauSec + (config.fastPanTauSec - config.panFollowTauSec) * panT
        val settleU = ((stationaryDurationSec - STATIONARY_SETTLE_DELAY_SEC) / STATIONARY_SETTLE_RAMP_SEC)
            .coerceIn(0.0, 1.0)
        val settleT = settleU * settleU * (3.0 - 2.0 * settleU)
        val settleTauTarget = min(baseTau, STATIONARY_SETTLE_TAU_SEC)
        val tau = baseTau + (settleTauTarget - baseTau) * settleT
        val alpha = (1.0 - kotlin.math.exp(-dtSec / tau.coerceAtLeast(0.02))).coerceIn(0.0, 1.0)

        slerpSmoothTowardCurrent(alpha)

        // Error quaternion representing high-frequency shake relative to the smooth path:
        // q_err = q_smooth^-1 * q_curr
        val ew = sqw * qw + sqx * qx + sqy * qy + sqz * qz
        val ex = sqw * qx - sqx * qw - sqy * qz + sqz * qy
        val ey = sqw * qy + sqx * qz - sqy * qw - sqz * qx
        val ez = sqw * qz - sqx * qy + sqy * qx - sqz * qw

        // Extract small-angle rotation vector (device frame: +X right, +Y up, +Z out of screen)
        val sinHalf = sqrt(ex * ex + ey * ey + ez * ez)
        val errRx: Double
        val errRy: Double
        val errRz: Double
        if (sinHalf < 1e-8) {
            errRx = 0.0; errRy = 0.0; errRz = 0.0
        } else {
            val angle = 2.0 * atan2(sinHalf, abs(ew))
            val sign = if (ew < 0.0) -1.0 else 1.0
            val scale = sign * angle / sinHalf
            errRx = ex * scale
            errRy = ey * scale
            errRz = ez * scale
        }

        // Map device-frame shake error into upright camera-image shift (x_up right, y_up up)
        // using standard right-handed OpenGL camera convention:
        // - Rear camera (optical axis -Z_dev): x' = x + ry_err, y' = y - rx_err, roll_px = +rz_err
        // - Front camera (optical axis +Z_dev, unmirrored): x' = x + ry_err, y' = y + rx_err, roll_px = -rz_err
        val shiftXUpRad = errRy
        val shiftYUpRad = if (config.isFrontCamera) errRx else -errRx
        val rawRollRad = if (config.enableRollCompensation) {
            val signed = if (config.isFrontCamera) -errRz else errRz
            softClamp(signed.toFloat(), config.maxRollRadians)
        } else {
            0f
        }

        // Map upright camera-image UV shift (ux = 0.5 + x_up, uy = 0.5 - y_up) directly into
        // raw unrotated Android sensor buffer UV (u, v) matching YUV_FUSED_VERTEX_SHADER.
        val sensorRot = ((config.sensorOrientationDegrees % 360) + 360) % 360
        val dxUpPx = (shiftXUpRad * effectiveFocalPx).toFloat()
        val dyUpPx = (shiftYUpRad * effectiveFocalPx).toFloat()
        val rawShiftPxX: Float
        val rawShiftPxY: Float
        when (sensorRot) {
            90 -> {
                rawShiftPxX = -dyUpPx
                rawShiftPxY = -dxUpPx
            }
            180 -> {
                rawShiftPxX = -dxUpPx
                rawShiftPxY = dyUpPx
            }
            270 -> {
                rawShiftPxX = dyUpPx
                rawShiftPxY = dxUpPx
            }
            else -> {
                rawShiftPxX = dxUpPx
                rawShiftPxY = -dyUpPx
            }
        }

        hasValidMotion = true
        integratedFrames++

        // Determine smooth crop zoom so rolled + translated corners never touch texture borders.
        val absCos = abs(cos(rawRollRad))
        val absSin = abs(sin(rawRollRad))
        val wf = w.toFloat()
        val hf = h.toFloat()
        val marginU = 2f / wf
        val marginV = 2f / hf
        val minRollZoomU = (absCos + (hf / wf) * absSin) / (1f - 2f * marginU).coerceAtLeast(0.5f)
        val minRollZoomV = ((wf / hf) * absSin + absCos) / (1f - 2f * marginV).coerceAtLeast(0.5f)
        val minSafeRollZoom = max(minRollZoomU, minRollZoomV)
        val targetCropZoom = max(config.baseCropZoom, minSafeRollZoom + 0.015f)
            .coerceIn(1.0f, config.maxCropZoom)

        // Smoothly ramp crop zoom (faster upward if safety needs margin, slow downward to avoid pumping).
        val zoomAlpha = if (targetCropZoom > currentCropZoom) {
            (1.0 - kotlin.math.exp(-dtSec / 0.09)).toFloat()
        } else {
            (1.0 - kotlin.math.exp(-dtSec / 0.55)).toFloat()
        }
        currentCropZoom += (targetCropZoom - currentCropZoom) * zoomAlpha
        if (currentCropZoom < minSafeRollZoom) {
            currentCropZoom = minSafeRollZoom.coerceAtMost(config.maxCropZoom)
        }

        // Exact inscribed safe translation bounds inside [marginU, 1 - marginU] x [marginV, 1 - marginV].
        val maxSpanU = 0.5f * (absCos + (hf / wf) * absSin) / currentCropZoom
        val maxSpanV = 0.5f * ((wf / hf) * absSin + absCos) / currentCropZoom
        val safeMarginU = (0.5f - marginU - maxSpanU).coerceAtLeast(0f)
        val safeMarginV = (0.5f - marginV - maxSpanV).coerceAtLeast(0f)

        // Isotropic radial pixel-space soft-clamp: preserves exact shake-cancellation angle
        // on diagonal motion while keeping the entire frame strictly inside the safe box.
        val safePxU = safeMarginU * wf
        val safePxV = safeMarginV * hf
        var clampedU: Float
        var clampedV: Float
        if (safePxU <= 1e-3f || safePxV <= 1e-3f) {
            clampedU = 0f
            clampedV = 0f
        } else {
            val rayLimitScale = max(abs(rawShiftPxX) / safePxU, abs(rawShiftPxY) / safePxV)
            if (rayLimitScale <= 1e-5f) {
                clampedU = 0f
                clampedV = 0f
            } else {
                val gain = (tanh(rayLimitScale.toDouble()) / rayLimitScale.toDouble()).toFloat()
                clampedU = (rawShiftPxX * gain) / wf
                clampedV = (rawShiftPxY * gain) / hf
            }
        }

        // Smoothly blend back from a decayed gap or long stall so valid gyro return never snaps.
        var appliedRollRad = rawRollRad
        if (recoveryBlendRemainingSec > 0.0) {
            val blendAlpha = (1.0 - kotlin.math.exp(-dtSec / RECOVERY_BLEND_TAU_SEC)).toFloat()
                .coerceIn(0f, 1f)
            appliedRollRad = (lastRollRad + (rawRollRad - lastRollRad) * blendAlpha)
                .coerceIn(-config.maxRollRadians, config.maxRollRadians)
            val bAbsCos = abs(cos(appliedRollRad))
            val bAbsSin = abs(sin(appliedRollRad))
            val bMinZoomU = (bAbsCos + (hf / wf) * bAbsSin) / (1f - 2f * marginU).coerceAtLeast(0.5f)
            val bMinZoomV = ((wf / hf) * bAbsSin + bAbsCos) / (1f - 2f * marginV).coerceAtLeast(0.5f)
            val bMinSafeZoom = max(bMinZoomU, bMinZoomV)
            if (currentCropZoom < bMinSafeZoom) {
                currentCropZoom = bMinSafeZoom.coerceAtMost(config.maxCropZoom)
            }
            val bMaxSpanU = 0.5f * (bAbsCos + (hf / wf) * bAbsSin) / currentCropZoom.coerceAtLeast(1f)
            val bMaxSpanV = 0.5f * ((wf / hf) * bAbsSin + bAbsCos) / currentCropZoom.coerceAtLeast(1f)
            val bSafeMarginU = (0.5f - marginU - bMaxSpanU).coerceAtLeast(0f)
            val bSafeMarginV = (0.5f - marginV - bMaxSpanV).coerceAtLeast(0f)
            clampedU = (lastOffsetU + (clampedU - lastOffsetU) * blendAlpha)
                .coerceIn(-bSafeMarginU, bSafeMarginU)
            clampedV = (lastOffsetV + (clampedV - lastOffsetV) * blendAlpha)
                .coerceIn(-bSafeMarginV, bSafeMarginV)
            recoveryBlendRemainingSec = (recoveryBlendRemainingSec - dtSec).coerceAtLeast(0.0)
        }

        lastOffsetU = clampedU
        lastOffsetV = clampedV
        lastRollRad = appliedRollRad

        outputTransform.offsetU = clampedU
        outputTransform.offsetV = clampedV
        outputTransform.cosRoll = cos(appliedRollRad)
        outputTransform.sinRoll = sin(appliedRollRad)
        outputTransform.cropZoom = currentCropZoom
        outputTransform.zoomInv = 1f / currentCropZoom.coerceAtLeast(1f)
        outputTransform.rollRadians = appliedRollRad
        outputTransform.active = true
        outputTransform.holding = false
        outputTransform.rawCorrectionPxX = clampedU * wf
        outputTransform.rawCorrectionPxY = clampedV * hf
        outputTransform.matchedMotionTimestampNs = motionTimestampNs
        outputTransform.lookaheadActive = false
        outputTransform.mesh.setUniform(clampedU, clampedV, outputTransform.cosRoll, outputTransform.sinRoll)
        return outputTransform
    }

    private fun applyHeldTransform(
        w: Int,
        h: Int,
        config: EisConfig,
        stepDtSec: Double,
        rampTowardBaseCrop: Boolean,
        advanceHold: Boolean = true,
        forceDecay: Boolean = false
    ): EisFrameTransform {
        heldFrames++
        if (advanceHold && stepDtSec > 0.0) {
            heldDurationSec = (heldDurationSec + stepDtSec).coerceAtMost(10.0)
        }
        // Hold steady across brief single-frame jitter; beyond SHORT_HOLD_SEC (or long stall),
        // decay with a frame-rate-independent time constant AND pull the smoothed quaternion toward
        // current so output and internal state never diverge on resume.
        val shouldDecay = stepDtSec > 0.0 && (forceDecay || heldDurationSec > SHORT_HOLD_SEC)
        if (shouldDecay) {
            val decay = kotlin.math.exp(-stepDtSec / HOLD_DECAY_TAU_SEC)
            val decayF = decay.toFloat()
            lastOffsetU *= decayF
            lastOffsetV *= decayF
            lastRollRad *= decayF
            if (hasValidMotion) {
                slerpSmoothTowardCurrent(1.0 - decay)
                recoveryBlendRemainingSec = RECOVERY_BLEND_DURATION_SEC
            }
        }

        val absCos = abs(cos(lastRollRad))
        val absSin = abs(sin(lastRollRad))
        val wf = w.toFloat()
        val hf = h.toFloat()
        val marginU = 2f / wf
        val marginV = 2f / hf
        val targetCrop = if (rampTowardBaseCrop) config.baseCropZoom.coerceIn(1f, config.maxCropZoom) else 1f
        if (stepDtSec > 0.0) {
            val cropTau = if (targetCrop > currentCropZoom) 0.09 else 0.55
            val cropAlpha = (1.0 - kotlin.math.exp(-stepDtSec / cropTau)).toFloat().coerceIn(0f, 1f)
            currentCropZoom += (targetCrop - currentCropZoom) * cropAlpha
        }

        val maxSpanU = 0.5f * (absCos + (hf / wf) * absSin) / currentCropZoom.coerceAtLeast(1f)
        val maxSpanV = 0.5f * ((wf / hf) * absSin + absCos) / currentCropZoom.coerceAtLeast(1f)
        val safeMarginU = (0.5f - marginU - maxSpanU).coerceAtLeast(0f)
        val safeMarginV = (0.5f - marginV - maxSpanV).coerceAtLeast(0f)
        lastOffsetU = lastOffsetU.coerceIn(-safeMarginU, safeMarginU)
        lastOffsetV = lastOffsetV.coerceIn(-safeMarginV, safeMarginV)

        outputTransform.offsetU = lastOffsetU
        outputTransform.offsetV = lastOffsetV
        outputTransform.cosRoll = cos(lastRollRad)
        outputTransform.sinRoll = sin(lastRollRad)
        outputTransform.cropZoom = currentCropZoom.coerceAtLeast(1f)
        outputTransform.zoomInv = 1f / outputTransform.cropZoom
        outputTransform.rollRadians = lastRollRad
        outputTransform.active = hasValidMotion
        outputTransform.holding = true
        outputTransform.rawCorrectionPxX = lastOffsetU * wf
        outputTransform.rawCorrectionPxY = lastOffsetV * hf
        outputTransform.mesh.setUniform(lastOffsetU, lastOffsetV, outputTransform.cosRoll, outputTransform.sinRoll)
        return outputTransform
    }

    private fun integrateQuaternion(rx: Double, ry: Double, rz: Double) {
        val theta = sqrt(rx * rx + ry * ry + rz * rz)
        if (theta < 1e-10) return
        val half = theta * 0.5
        val s = sin(half) / theta
        val dw = cos(half)
        val dx = rx * s
        val dy = ry * s
        val dz = rz * s

        val nw = qw * dw - qx * dx - qy * dy - qz * dz
        val nx = qw * dx + qx * dw + qy * dz - qz * dy
        val ny = qw * dy - qx * dz + qy * dw + qz * dx
        val nz = qw * dz + qx * dy - qy * dx + qz * dw
        val norm = sqrt(nw * nw + nx * nx + ny * ny + nz * nz)
        if (norm > 1e-10 && norm.isFinite()) {
            val inv = 1.0 / norm
            qw = nw * inv; qx = nx * inv; qy = ny * inv; qz = nz * inv
        }
    }

    private fun slerpSmoothTowardCurrent(alpha: Double) {
        var dot = sqw * qw + sqx * qx + sqy * qy + sqz * qz
        var tw = qw
        var tx = qx
        var ty = qy
        var tz = qz
        if (dot < 0.0) {
            dot = -dot
            tw = -tw; tx = -tx; ty = -ty; tz = -tz
        }
        val nw: Double
        val nx: Double
        val ny: Double
        val nz: Double
        if (dot > 0.9995) {
            nw = sqw + alpha * (tw - sqw)
            nx = sqx + alpha * (tx - sqx)
            ny = sqy + alpha * (ty - sqy)
            nz = sqz + alpha * (tz - sqz)
        } else {
            val theta0 = kotlin.math.acos(dot.coerceIn(-1.0, 1.0))
            val sinTheta0 = sin(theta0)
            val theta = theta0 * alpha
            val s0 = cos(theta) - dot * sin(theta) / sinTheta0
            val s1 = sin(theta) / sinTheta0
            nw = s0 * sqw + s1 * tw
            nx = s0 * sqx + s1 * tx
            ny = s0 * sqy + s1 * ty
            nz = s0 * sqz + s1 * tz
        }
        val norm = sqrt(nw * nw + nx * nx + ny * ny + nz * nz)
        if (norm > 1e-10 && norm.isFinite()) {
            val inv = 1.0 / norm
            sqw = nw * inv; sqx = nx * inv; sqy = ny * inv; sqz = nz * inv
        }
    }

    private fun quaternionAngleBetween(
        aw: Double, ax: Double, ay: Double, az: Double,
        bw: Double, bx: Double, by: Double, bz: Double
    ): Double {
        val dot = abs(aw * bw + ax * bx + ay * by + az * bz).coerceIn(0.0, 1.0)
        return 2.0 * kotlin.math.acos(dot)
    }

    /**
     * Smooth tanh saturation: behaves linearly near zero (exact shake cancellation!)
     * and smoothly approaches `±limit` during extreme jolts instead of snapping onto a rail.
     */
    private fun softClamp(value: Float, limit: Float): Float {
        if (limit <= 1e-6f) return 0f
        return limit * tanh((value / limit).toDouble()).toFloat()
    }

    companion object {
        private const val SHORT_HOLD_SEC = 0.05
        private const val HOLD_DECAY_TAU_SEC = 0.35
        private const val STATIONARY_SETTLE_SPEED_RAD_PER_SEC = 0.015
        private const val STATIONARY_SETTLE_DELAY_SEC = 0.08
        private const val STATIONARY_SETTLE_RAMP_SEC = 0.20
        private const val STATIONARY_SETTLE_TAU_SEC = 0.26
        private const val RECOVERY_BLEND_DURATION_SEC = 0.16
        private const val RECOVERY_BLEND_TAU_SEC = 0.05

        /**
         * Pure helper verifying whether every corner of the stabilized quad remains strictly
         * inside `[0, 1]^2` for given transform parameters (used by diagnostics & unit tests).
         */
        fun maxCornerOutOfBounds(
            width: Int,
            height: Int,
            transform: EisFrameTransform
        ): Float {
            val wf = width.toFloat()
            val hf = height.toFloat()
            var maxExceed = 0f
            for (cu in 0..1) {
                for (cv in 0..1) {
                    val px = (cu - 0.5f) * wf
                    val py = (cv - 0.5f) * hf
                    val rx = px * transform.cosRoll - py * transform.sinRoll
                    val ry = px * transform.sinRoll + py * transform.cosRoll
                    val su = (rx * transform.zoomInv) / wf + 0.5f + transform.offsetU
                    val sv = (ry * transform.zoomInv) / hf + 0.5f + transform.offsetV
                    maxExceed = max(maxExceed, max(-su, su - 1f))
                    maxExceed = max(maxExceed, max(-sv, sv - 1f))
                }
            }
            return maxExceed
        }

        /** Utility returning raw-pixel magnitude of applied correction. */
        fun correctionMagnitudePx(transform: EisFrameTransform): Float =
            hypot(transform.rawCorrectionPxX, transform.rawCorrectionPxY)
    }
}
