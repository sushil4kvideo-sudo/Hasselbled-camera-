package com.example.camera

import com.example.data.RearLensUiOption
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln

/**
 * Pure snapshot of one frame along the single authoritative zoom timeline.
 * Zero-allocation when evaluated into a pre-allocated [MutableZoomFrame] via [sample].
 */
internal data class ZoomLensDescriptor(
    val index: Int,
    val isUltraWide: Boolean,
    val isTelephoto: Boolean,
    val isLogicalMultiCam: Boolean,
    /** System-equivalent magnification at this sensor's native 1.0x readout (e.g. 0.7 for UW, 1.0 for Main, 2.0/3.0 for Tele). */
    val zoomEquivalent: Float,
    /** Hardware maximum local zoom reported by Camera2 (e.g. 4.0f–10.0f). */
    val hardwareMaxLocalZoom: Float
) {
    /**
     * Effective minimum system-equivalent zoom achievable on this sensor.
     * For standalone/physical sensors this is their native [zoomEquivalent] (local 1.0x).
     */
    val minEquivalentZoom: Float
        get() = zoomEquivalent.coerceAtLeast(0.4f)

    /**
     * Strict local zoom ceiling for this sensor.
     * CRITICAL: A standalone/physical Ultra-Wide lens must NEVER exceed 1.0x system-equivalent
     * crop (e.g., 1.0 / 0.7 = 1.4286x local, 1.0 / 0.6 = 1.6667x local), regardless of the
     * previous zoom level (e.g., 2x -> 0.7x or 10x -> 0.7x).
     */
    fun maxLocalZoom(mainEquivalent: Float = 1.0f): Float {
        val hwMax = hardwareMaxLocalZoom.takeIf { it.isFinite() && it >= 1.0f } ?: 1.0f
        if (isLogicalMultiCam) return hwMax
        return if (isUltraWide) {
            ultraWideMaxLocalZoom(
                ultraWideEquivalent = zoomEquivalent,
                hardwareMaxZoom = hwMax,
                mainEquivalent = mainEquivalent
            )
        } else {
            hwMax
        }
    }

    /** Maximum system-equivalent zoom reachable on this physical lens. */
    fun maxEquivalentZoom(mainEquivalent: Float = 1.0f): Float {
        if (isLogicalMultiCam) return maxLocalZoom(mainEquivalent)
        return (zoomEquivalent * maxLocalZoom(mainEquivalent)).coerceAtLeast(minEquivalentZoom)
    }

    /** Converts a continuous system-equivalent zoom value to this sensor's strictly clamped local zoom. */
    fun localZoomFor(
        globalZoom: Float,
        globalMinZoom: Float = minEquivalentZoom,
        mainEquivalent: Float = 1.0f
    ): Float {
        val safeGlobal = if (globalZoom.isFinite() && globalZoom > 0f) globalZoom else mainEquivalent
        if (isLogicalMultiCam) {
            return safeGlobal.coerceIn(globalMinZoom.coerceAtLeast(0.4f), maxLocalZoom(mainEquivalent))
        }
        val eq = zoomEquivalent.takeIf { it.isFinite() && it > 0f } ?: 1.0f
        val maxLocal = maxLocalZoom(mainEquivalent)
        return (safeGlobal / eq).coerceIn(1.0f, maxLocal)
    }

    companion object {
        fun fromRearLensOption(option: RearLensUiOption): ZoomLensDescriptor = ZoomLensDescriptor(
            index = option.index,
            isUltraWide = option.isUltraWide,
            isTelephoto = option.isTelephoto,
            isLogicalMultiCam = option.switchMethodLabel == "LOGICAL_ZOOM_RATIO",
            zoomEquivalent = option.zoomEquivalent.takeIf { it.isFinite() && it > 0f } ?: 1.0f,
            hardwareMaxLocalZoom = option.maxZoomRatio.takeIf { it.isFinite() && it >= 1.0f } ?: 10.0f
        )
    }
}

/**
 * Reusable zero-allocation output holder for [UnifiedZoomTimeline.sample].
 */
internal class ZoomTransitionFrame(
    @JvmField var logicalGlobalZoom: Float = 1.0f,
    @JvmField var targetLensIndex: Int = 0,
    @JvmField var targetLocalZoom: Float = 1.0f,
    @JvmField var requiresLensSwitch: Boolean = false,
    @JvmField var finished: Boolean = false
)

/**
 * Single authoritative continuous zoom transition planner & timeline.
 *
 * Design principles:
 * - ONE logical zoom value (`globalZoom`) in system-equivalent coordinates (e.g. 0.7x..10x).
 * - Physical lens selection and per-sensor local crop are derived strictly from `globalZoom`.
 * - Ultra-Wide crop is ALWAYS strictly capped at 1.0x system-equivalent (`1.0 / uwEq`).
 * - Cross-lens transitions (0.7x <-> 1x, 0.7x <-> 2x, 2x -> 0.7x, 10x -> 0.7x, 0.7x -> 10x)
 *   animate smoothly along ONE continuous 500 ms monotonic log-space ease-out curve and hand off
 *   physical lenses AT the exact visual-equivalence crossing (never before!).
 * - Zero double animation, zero stale callbacks (via monotonic [generation] tokens), and full
 *   mid-transition retargeting from the exact instantaneous logical zoom position.
 */
internal object UnifiedZoomMath {

    /**
     * Epsilon around the 1.0x UW<->Main equivalence boundary used strictly when zooming IN
     * onto the Main lens so the final settle finishes cleanly on the higher-resolution main sensor.
     */
    const val UW_TO_MAIN_HANDOFF_EPSILON = 0.008f

    /**
     * Smooth physical-camera S-curve: `cubic-bezier(0.30, 0.0, 0.20, 1.0)`.
     * Produces gentle start acceleration, steady fluid movement through the middle
     * (including across the 1.0x lens boundary), and velvety deceleration without overshoot.
     * Much smoother than `cubic-bezier(0.22, 0.0, 0.0, 1.0)` which compressed ~80% of the
     * zoom into the first ~120 ms (only 3-4 frames on a 30 fps camera).
     */
    const val UNIFIED_CURVE_X1 = 0.30
    const val UNIFIED_CURVE_Y1 = 0.0
    const val UNIFIED_CURVE_X2 = 0.20
    const val UNIFIED_CURVE_Y2 = 1.0

    /**
     * Small drag dead-band for interactive pinch/dial scrubbing to prevent ping-ponging
     * right on the 1.0x lens boundary.
     */
    const val DRAG_HYSTERESIS_UP = 1.015f
    const val DRAG_HYSTERESIS_DOWN = 0.992f

    const val LOG_EQUALITY_EPSILON = 0.0008f

    /** Zero-allocation solver for [UNIFIED_CURVE_X1]/[UNIFIED_CURVE_Y1]/[UNIFIED_CURVE_X2]/[UNIFIED_CURVE_Y2]. */
    fun evaluateSmoothCurve(t: Float): Float {
        val x = t.coerceIn(0f, 1f).toDouble()
        if (x <= 0.0) return 0f
        if (x >= 1.0) return 1f
        val cx = 3.0 * UNIFIED_CURVE_X1
        val bx = 3.0 * (UNIFIED_CURVE_X2 - UNIFIED_CURVE_X1) - cx
        val ax = 1.0 - cx - bx
        val cy = 3.0 * UNIFIED_CURVE_Y1
        val by = 3.0 * (UNIFIED_CURVE_Y2 - UNIFIED_CURVE_Y1) - cy
        val ay = 1.0 - cy - by

        var u = x
        var lo = 0.0
        var hi = 1.0
        for (i in 0 until 8) {
            val xVal = ((ax * u + bx) * u + cx) * u
            val err = xVal - x
            if (abs(err) < 1e-6) break
            if (err < 0.0) lo = u else hi = u
            val dx = (3.0 * ax * u + 2.0 * bx) * u + cx
            u = if (abs(dx) > 1e-6) {
                val next = u - err / dx
                if (next > lo && next < hi) next else 0.5 * (lo + hi)
            } else {
                0.5 * (lo + hi)
            }
        }
        return (((ay * u + by) * u + cy) * u).toFloat().coerceIn(0f, 1f)
    }

    /**
     * Resolves the correct physical lens descriptor for a given [globalZoom] along an animated
     * transition or tap target.
     *
     * Rules:
     * - Logical multi-camera keeps ownership of its variable optical range.
     * - Above `mainEq` (e.g. > 1.0x), Ultra-Wide is NEVER selected — even when transitioning
     *   from 2x -> 0.7x or 10x -> 0.7x! Main handles 2x -> 1.0x (or 10x -> 1.0x) first, and
     *   Ultra-Wide only takes over once globalZoom drops below `mainEq` (strictly capped at
     *   1.0x equiv!).
     * - For 1.0x -> 0.7x, t = 0 stays on Main so we NEVER prematurely swap to a paused
     *   cropped-1x Ultra-Wide view before motion begins; handoff triggers on the first moving
     *   frame below `mainEq - LOG_EQUALITY_EPSILON` with matching FOV!
     * - When zooming IN from Ultra-Wide to Main (`targetGlobal >= mainEq`), Ultra-Wide runs
     *   smoothly from 0.7x up to `mainEq - UW_TO_MAIN_HANDOFF_EPSILON`, then hands off cleanly
     *   to Main with zero hold freeze.
     */
    fun resolveLensForTransition(
        globalZoom: Float,
        targetGlobalZoom: Float,
        currentLens: ZoomLensDescriptor?,
        lenses: List<ZoomLensDescriptor>,
        isInteractiveDrag: Boolean = false
    ): ZoomLensDescriptor? {
        if (lenses.isEmpty()) return currentLens
        if (currentLens?.isLogicalMultiCam == true) return currentLens

        val ultraWide = lenses.firstOrNull { it.isUltraWide }
        val main = lenses.firstOrNull { !it.isUltraWide && !it.isTelephoto } ?: currentLens ?: lenses.first()
        val tele = lenses.firstOrNull { it.isTelephoto }
        val mainEq = main.minEquivalentZoom

        // Interactive pinch/dial scrub: small hysteresis prevents sensor chatter right at 1.0x,
        // while strictly guaranteeing UW never renders above 1.0x equiv + tiny dead-band.
        if (isInteractiveDrag) {
            if (currentLens?.isUltraWide == true) {
                // Never allow UW to linger above 1.0x equiv; switch to Main immediately past 1.0x.
                if (globalZoom >= mainEq) return main
                return currentLens
            }
            if (currentLens?.isTelephoto == true && tele != null) {
                if (globalZoom >= tele.minEquivalentZoom * 0.96f) return currentLens
                return main
            }
            if (ultraWide != null && globalZoom < mainEq * DRAG_HYSTERESIS_DOWN) {
                return ultraWide
            }
            if (tele != null && globalZoom >= tele.minEquivalentZoom) {
                return tele
            }
            return main
        }

        // Animated zoom transition / tap stop: exact visual-equivalence handoff rules.
        if (ultraWide != null) {
            val zoomingOutTowardUw = targetGlobalZoom < mainEq - LOG_EQUALITY_EPSILON
            val zoomingInPastUw = targetGlobalZoom >= mainEq - LOG_EQUALITY_EPSILON

            if (zoomingOutTowardUw) {
                // 2x -> 0.7x, 10x -> 0.7x, 1x -> 0.7x:
                // Stay on Main/Tele strictly while globalZoom >= mainEq - LOG_EQUALITY_EPSILON.
                // This prevents swapping to a static cropped-1x UW frame at t = 0 before motion
                // starts, AND guarantees UW never receives > 1.0x equiv crop!
                if (currentLens?.isUltraWide == true || globalZoom < mainEq - LOG_EQUALITY_EPSILON) {
                    return ultraWide
                }
            } else if (zoomingInPastUw && currentLens?.isUltraWide == true) {
                // 0.7x -> 1x, 0.7x -> 2x, 0.7x -> 10x:
                // Stay on Ultra-Wide until globalZoom reaches the 1.0x equivalence handoff point!
                return if (globalZoom >= mainEq - UW_TO_MAIN_HANDOFF_EPSILON) {
                    if (tele != null && globalZoom >= tele.minEquivalentZoom) tele else main
                } else {
                    ultraWide
                }
            } else if (zoomingInPastUw && globalZoom >= mainEq - UW_TO_MAIN_HANDOFF_EPSILON) {
                // Already handed off to Main inside the settle band: NEVER bounce back to UW!
                return if (tele != null && globalZoom >= tele.minEquivalentZoom) tele else main
            } else if (globalZoom < mainEq - LOG_EQUALITY_EPSILON) {
                return ultraWide
            }
        }

        if (tele != null && globalZoom >= tele.minEquivalentZoom) {
            return tele
        }
        return main
    }

    /**
     * Exact equivalent zoom of a sensor+local-zoom state.
     */
    fun toGlobalZoom(localZoom: Float, lens: ZoomLensDescriptor?, isFrontCamera: Boolean): Float {
        val safeLocal = localZoom.takeIf { it.isFinite() && it > 0f } ?: 1.0f
        if (isFrontCamera || lens == null || lens.isLogicalMultiCam) return safeLocal
        return safeLocal * lens.minEquivalentZoom
    }

    /**
     * Strictly clamps a local zoom ratio for the specified lens so Ultra-Wide NEVER exceeds 1.0x
     * equivalent crop in ANY state (ViewModel, CameraScreen, CameraEngine, or Camera2 HAL).
     */
    fun clampLocalZoomForLens(
        localZoom: Float,
        lens: ZoomLensDescriptor?,
        globalMin: Float,
        globalMax: Float,
        isFrontCamera: Boolean,
        mainEquivalent: Float = 1.0f
    ): Float {
        val safeLocal = localZoom.takeIf { it.isFinite() && it > 0f } ?: 1.0f
        if (isFrontCamera || lens == null) {
            val minZ = globalMin.coerceAtLeast(0.4f)
            return safeLocal.coerceIn(minZ, globalMax.coerceAtLeast(minZ))
        }
        if (lens.isLogicalMultiCam) {
            val minZ = minOf(globalMin, lens.minEquivalentZoom).coerceAtLeast(0.4f)
            val maxZ = maxOf(globalMax, lens.maxLocalZoom(mainEquivalent)).coerceAtLeast(minZ)
            return safeLocal.coerceIn(minZ, maxZ)
        }
        val maxLocal = lens.maxLocalZoom(mainEquivalent)
        return safeLocal.coerceIn(1.0f, maxLocal)
    }

    /** Returns true when two positive zoom values are visually indistinguishable. */
    fun isApproximatelyEqual(a: Float, b: Float, epsilon: Float = LOG_EQUALITY_EPSILON): Boolean {
        if (!a.isFinite() || !b.isFinite() || a <= 0f || b <= 0f) return false
        return abs(ln(a.toDouble() / b.toDouble())) <= epsilon.toDouble()
    }
}

/**
 * Stateful, thread-safe single-timeline zoom controller.
 *
 * Tracks the active transition generation, instantaneous logical zoom, and retargeting.
 * Can be driven identically by Compose's `withFrameNanos`, `Animatable`, or deterministic unit tests!
 */
internal class UnifiedZoomController(
    private val durationMs: Long = ZoomStopAnimationDurationMillis.toLong()
) {
    private val lock = Any()

    @Volatile var generation: Long = 0L
        private set

    @Volatile var isAnimating: Boolean = false
        private set

    @Volatile var currentLogicalZoom: Float = 1.0f
        private set

    @Volatile var startGlobalZoom: Float = 1.0f
        private set

    @Volatile var targetGlobalZoom: Float = 1.0f
        private set

    @Volatile var lastFrameCount: Int = 0
        private set

    @Volatile var lastMaxLogStep: Float = 0f
        private set

    @Volatile var lastHandoffCount: Int = 0
        private set

    @Volatile var lastPausedTotalNs: Long = 0L
        private set

    @Volatile private var startTimeNs: Long = 0L
    @Volatile private var clockAnchored: Boolean = false
    @Volatile private var effectiveDurationNs: Long = durationMs * 1_000_000L
    @Volatile private var holdStartNs: Long = 0L
    @Volatile private var accumulatedHoldNs: Long = 0L
    @Volatile private var lastSampledGlobalZoom: Float = 1.0f
    @Volatile private var lastSampledLensIndex: Int = -1

    /** Synchronizes the controller's logical zoom with an immediate user gesture (pinch/drag). */
    fun snapTo(globalZoom: Float): Long = synchronized(lock) {
        val safe = globalZoom.takeIf { it.isFinite() && it > 0f } ?: 1.0f
        val nextGen = ++generation
        isAnimating = false
        clockAnchored = false
        holdStartNs = 0L
        accumulatedHoldNs = 0L
        startGlobalZoom = safe
        targetGlobalZoom = safe
        currentLogicalZoom = safe
        lastSampledGlobalZoom = safe
        return nextGen
    }

    /** Updates [currentLogicalZoom] for an active [expectedGeneration] without superseding it. */
    fun syncLogicalZoom(expectedGeneration: Long, globalZoom: Float) = synchronized(lock) {
        if (expectedGeneration != generation) return@synchronized
        val safe = globalZoom.takeIf { it.isFinite() && it > 0f } ?: return@synchronized
        currentLogicalZoom = safe
    }

    /**
     * Pauses the curve clock while awaiting async hardware acceptance (e.g. cold Photo Camera2 IO)
     * so the transition never skips ahead or teleports when the destination sensor reports ready.
     * Automatically releases after [MAX_TIMELINE_HOLD_NS] so the animation can never freeze.
     */
    fun holdTimeline(expectedGeneration: Long, nowNs: Long) = synchronized(lock) {
        if (expectedGeneration != generation || !isAnimating) return@synchronized
        // Before the first sample() anchors startTimeNs, do not accumulate hold time or the
        // animation will freeze at progress=0 for an extra paused duration after commit.
        if (!clockAnchored) return@synchronized
        if (holdStartNs == 0L) {
            holdStartNs = nowNs
        }
    }

    /** Resumes the curve clock seamlessly from the exact held zoom position. */
    fun resumeTimeline(expectedGeneration: Long, nowNs: Long) = synchronized(lock) {
        if (expectedGeneration != generation || holdStartNs == 0L) return@synchronized
        if (!clockAnchored) {
            holdStartNs = 0L
            return@synchronized
        }
        val paused = (nowNs - holdStartNs).coerceIn(0L, MAX_TIMELINE_HOLD_NS)
        accumulatedHoldNs += paused
        lastPausedTotalNs = accumulatedHoldNs
        holdStartNs = 0L
    }

    /** Cancels any active transition cleanly while holding the exact current logical zoom. */
    fun cancel(): Long = synchronized(lock) {
        val nextGen = ++generation
        isAnimating = false
        clockAnchored = false
        holdStartNs = 0L
        accumulatedHoldNs = 0L
        startGlobalZoom = currentLogicalZoom
        targetGlobalZoom = currentLogicalZoom
        return nextGen
    }

    /**
     * Begins or safely retargets the single authoritative zoom timeline.
     * Returns the new monotonic [generation] token; any older callbacks with a smaller token
     * MUST be ignored to guarantee zero overlapping/double animations.
     */
    fun startTransition(
        fromGlobalZoom: Float,
        toGlobalZoom: Float,
        nowNs: Long = System.nanoTime(),
        anchorOnFirstFrame: Boolean = false
    ): Long = synchronized(lock) {
        val safeStart = if (isAnimating && currentLogicalZoom.isFinite() && currentLogicalZoom > 0f) {
            // Safe retargeting: continue from the exact instantaneous zoom position.
            currentLogicalZoom
        } else {
            fromGlobalZoom.takeIf { it.isFinite() && it > 0f } ?: currentLogicalZoom
        }
        val safeTarget = toGlobalZoom.takeIf { it.isFinite() && it > 0f } ?: safeStart
        val nextGen = ++generation
        startGlobalZoom = safeStart
        targetGlobalZoom = safeTarget
        currentLogicalZoom = safeStart
        lastSampledGlobalZoom = safeStart
        lastSampledLensIndex = -1
        startTimeNs = nowNs
        clockAnchored = !anchorOnFirstFrame
        holdStartNs = 0L
        accumulatedHoldNs = 0L
        lastFrameCount = 0
        lastMaxLogStep = 0f
        lastHandoffCount = 0
        lastPausedTotalNs = 0L

        if (UnifiedZoomMath.isApproximatelyEqual(safeStart, safeTarget)) {
            isAnimating = false
            currentLogicalZoom = safeTarget
            effectiveDurationNs = 0L
        } else {
            isAnimating = true
            effectiveDurationNs = durationMs.coerceAtLeast(1L) * 1_000_000L
        }
        return nextGen
    }

    /**
     * Samples the active transition at [nowNs] (Choreographer `withFrameNanos`) into [outFrame]
     * with zero heap allocations.
     * Returns `false` if [expectedGeneration] has been superseded or no transition is active.
     */
    fun sample(
        expectedGeneration: Long,
        nowNs: Long,
        currentLens: ZoomLensDescriptor?,
        lenses: List<ZoomLensDescriptor>,
        globalMin: Float,
        outFrame: ZoomTransitionFrame
    ): Boolean = synchronized(lock) {
        if (expectedGeneration != generation) return false
        val mainEq = lenses.firstOrNull { !it.isUltraWide && !it.isTelephoto }?.minEquivalentZoom ?: 1.0f

        if (!clockAnchored) {
            startTimeNs = nowNs
            holdStartNs = 0L
            accumulatedHoldNs = 0L
            clockAnchored = true
        }

        // Enforce bounded hold safety timeout so a slow sensor can never freeze the transition.
        if (holdStartNs != 0L) {
            val heldFor = (nowNs - holdStartNs).coerceAtLeast(0L)
            if (heldFor >= MAX_TIMELINE_HOLD_NS) {
                accumulatedHoldNs += MAX_TIMELINE_HOLD_NS
                lastPausedTotalNs = accumulatedHoldNs
                holdStartNs = 0L
            }
        }

        val nextGlobal: Float
        val done: Boolean
        if (!isAnimating || effectiveDurationNs <= 0L) {
            nextGlobal = targetGlobalZoom
            done = true
        } else {
            val effectiveNow = if (holdStartNs != 0L) holdStartNs else nowNs
            val elapsedNs = (effectiveNow - startTimeNs - accumulatedHoldNs).coerceAtLeast(0L)
            val linearT = (elapsedNs.toDouble() / effectiveDurationNs.toDouble()).toFloat().coerceIn(0f, 1f)
            if (linearT >= 1f) {
                nextGlobal = targetGlobalZoom
                done = true
                isAnimating = false
            } else {
                val eased = UnifiedZoomMath.evaluateSmoothCurve(linearT)
                nextGlobal = interpolateZoomRatio(startGlobalZoom, targetGlobalZoom, eased)
                done = false
            }
        }
        return fillOutputFrame(
            nextGlobal = nextGlobal,
            done = done,
            currentLens = currentLens,
            lenses = lenses,
            globalMin = globalMin,
            mainEq = mainEq,
            outFrame = outFrame
        )
    }

    /**
     * Convenience helper for sampling by normalized progress [0f..1f] (matches deterministic
     * unit tests and progress-driven callers without needing wall-clock timestamps).
     */
    fun sampleProgress(
        expectedGeneration: Long,
        linearProgress: Float,
        currentLens: ZoomLensDescriptor?,
        lenses: List<ZoomLensDescriptor>,
        globalMin: Float,
        outFrame: ZoomTransitionFrame
    ): Boolean = synchronized(lock) {
        if (expectedGeneration != generation) return false
        val mainEq = lenses.firstOrNull { !it.isUltraWide && !it.isTelephoto }?.minEquivalentZoom ?: 1.0f
        val clamped = linearProgress.coerceIn(0f, 1f)
        val eased = UnifiedZoomMath.evaluateSmoothCurve(clamped)
        val nextGlobal = if (clamped >= 1f) {
            targetGlobalZoom
        } else {
            interpolateZoomRatio(startGlobalZoom, targetGlobalZoom, eased)
        }
        val done = clamped >= 1f
        if (done) isAnimating = false
        return fillOutputFrame(
            nextGlobal = nextGlobal,
            done = done,
            currentLens = currentLens,
            lenses = lenses,
            globalMin = globalMin,
            mainEq = mainEq,
            outFrame = outFrame
        )
    }

    private fun fillOutputFrame(
        nextGlobal: Float,
        done: Boolean,
        currentLens: ZoomLensDescriptor?,
        lenses: List<ZoomLensDescriptor>,
        globalMin: Float,
        mainEq: Float,
        outFrame: ZoomTransitionFrame
    ): Boolean {
        if (lastSampledGlobalZoom > 0f && nextGlobal > 0f) {
            val stepLog = abs(ln(nextGlobal.toDouble() / lastSampledGlobalZoom.toDouble())).toFloat()
            if (stepLog > lastMaxLogStep) lastMaxLogStep = stepLog
        }
        lastSampledGlobalZoom = nextGlobal
        lastFrameCount++
        currentLogicalZoom = nextGlobal

        val resolvedLens = UnifiedZoomMath.resolveLensForTransition(
            globalZoom = nextGlobal,
            targetGlobalZoom = targetGlobalZoom,
            currentLens = currentLens,
            lenses = lenses,
            isInteractiveDrag = false
        ) ?: currentLens

        val resolvedIdx = resolvedLens?.index ?: (currentLens?.index ?: 0)
        if (lastSampledLensIndex >= 0 && resolvedIdx != lastSampledLensIndex) {
            lastHandoffCount++
        }
        lastSampledLensIndex = resolvedIdx

        outFrame.logicalGlobalZoom = nextGlobal
        outFrame.targetLensIndex = resolvedIdx
        outFrame.targetLocalZoom = if (resolvedLens != null) {
            resolvedLens.localZoomFor(
                globalZoom = nextGlobal,
                globalMinZoom = globalMin,
                mainEquivalent = mainEq
            )
        } else {
            nextGlobal.coerceAtLeast(0.4f)
        }
        outFrame.requiresLensSwitch = resolvedLens != null &&
            currentLens != null &&
            resolvedLens.index != currentLens.index
        outFrame.finished = done
        return true
    }

    companion object {
        /** Safety bound so holding for cold camera IO never crushes a 500 ms zoom-out animation into a jump, yet never stalls indefinitely. */
        const val MAX_TIMELINE_HOLD_NS: Long = 1_500_000_000L
    }
}
