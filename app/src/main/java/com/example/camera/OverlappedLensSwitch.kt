package com.example.camera

/**
 * Explicit lifecycle state machine for On-Demand Overlapped Lens Switching.
 *
 * Guarantees that:
 * 1. Only ONE lens is active at rest (no permanent background camera session).
 * 2. When a switch begins, the outgoing lens remains active until the target lens
 *    produces a validated first frame (non-zero dimensions, positive timestamp, YUV planes).
 * 3. Only ONE candidate lens can commit for a given generation; rapid taps safely cancel
 *    older candidates without disturbing the currently active lens.
 * 4. Releasing the outgoing lens is signalled strictly AFTER commit on the first valid frame.
 */
enum class OverlappedSwitchPhase {
    IDLE,
    INITIALIZING_TARGET,
    AWAITING_VALID_FRAME,
    COMMITTING_HANDOFF,
    RELEASING_OLD,
    FAILED_KEEP_OLD,
    CANCELLED
}

data class OverlappedFrameCandidate(
    val width: Int,
    val height: Int,
    val timestampNs: Long,
    val planeCount: Int
)

sealed interface OverlappedCommitDecision {
    data class Commit(
        val generation: Long,
        val previousLensKey: String?,
        val targetLensKey: String
    ) : OverlappedCommitDecision

    data object IgnoreInvalidFrame : OverlappedCommitDecision
    data object DropStale : OverlappedCommitDecision
}

data class OverlappedSwitchSnapshot(
    val phase: OverlappedSwitchPhase,
    val generation: Long,
    val activeLensKey: String?,
    val candidateLensKey: String?,
    val lastFailureReason: String?
)

class OverlappedLensSwitchCoordinator(
    initialActiveLensKey: String? = null
) {
    private val lock = Any()

    private var phase: OverlappedSwitchPhase = OverlappedSwitchPhase.IDLE
    private var generation: Long = 0L
    private var activeLensKey: String? = initialActiveLensKey
    private var candidateLensKey: String? = null
    private var lastFailureReason: String? = null

    /** Always false at rest because secondary lenses are opened strictly on demand. */
    val hasActiveBackgroundSession: Boolean
        get() = synchronized(lock) {
            phase == OverlappedSwitchPhase.INITIALIZING_TARGET ||
                phase == OverlappedSwitchPhase.AWAITING_VALID_FRAME ||
                phase == OverlappedSwitchPhase.COMMITTING_HANDOFF ||
                phase == OverlappedSwitchPhase.RELEASING_OLD
        }

    fun snapshot(): OverlappedSwitchSnapshot = synchronized(lock) {
        OverlappedSwitchSnapshot(
            phase = phase,
            generation = generation,
            activeLensKey = activeLensKey,
            candidateLensKey = candidateLensKey,
            lastFailureReason = lastFailureReason
        )
    }

    /** Syncs the active lens when changed outside overlapped switching (initial bind / fallback). */
    fun syncActiveLens(lensKey: String?) {
        synchronized(lock) {
            activeLensKey = lensKey
            candidateLensKey = null
            phase = OverlappedSwitchPhase.IDLE
            lastFailureReason = null
        }
    }

    /**
     * Begins an on-demand overlapped switch to [targetLensKey].
     * Any previous uncommitted candidate is superseded by incrementing [generation], while
     * [activeLensKey] remains alive and unchanged until a valid frame arrives from the target.
     *
     * Returns the assigned generation ID, or `null` if [targetLensKey] matches the active lens.
     */
    fun beginSwitch(fromLensKey: String?, targetLensKey: String): Long? {
        synchronized(lock) {
            val current = fromLensKey ?: activeLensKey
            if (current == targetLensKey) return null
            if (fromLensKey != null && activeLensKey != fromLensKey) {
                activeLensKey = fromLensKey
            }
            generation += 1L
            candidateLensKey = targetLensKey
            lastFailureReason = null
            phase = OverlappedSwitchPhase.INITIALIZING_TARGET
            return generation
        }
    }

    /**
     * Advances [gen] from [OverlappedSwitchPhase.INITIALIZING_TARGET] to
     * [OverlappedSwitchPhase.AWAITING_VALID_FRAME] after the target Camera2 session
     * is configured and its repeating request has started.
     */
    fun markTargetSessionConfigured(gen: Long): Boolean {
        synchronized(lock) {
            if (gen != generation || phase != OverlappedSwitchPhase.INITIALIZING_TARGET) {
                return false
            }
            phase = OverlappedSwitchPhase.AWAITING_VALID_FRAME
            return true
        }
    }

    /**
     * Validates an incoming candidate frame and atomically commits the handoff ONCE when the
     * target lens delivers its first valid frame.
     *
     * - Invalid frames (zero size, non-positive timestamp, fewer than 3 YUV planes) return
     *   [OverlappedCommitDecision.IgnoreInvalidFrame] so the outgoing lens stays live.
     * - Stale or superseded generations return [OverlappedCommitDecision.DropStale].
     * - The first valid frame advances through [OverlappedSwitchPhase.COMMITTING_HANDOFF] to
     *   [OverlappedSwitchPhase.RELEASING_OLD] and returns [OverlappedCommitDecision.Commit].
     */
    fun tryCommitOnValidFrame(
        gen: Long,
        frame: OverlappedFrameCandidate
    ): OverlappedCommitDecision {
        synchronized(lock) {
            if (gen != generation) return OverlappedCommitDecision.DropStale
            if (phase != OverlappedSwitchPhase.INITIALIZING_TARGET &&
                phase != OverlappedSwitchPhase.AWAITING_VALID_FRAME
            ) {
                return OverlappedCommitDecision.DropStale
            }
            if (!isValidFrame(frame)) {
                return OverlappedCommitDecision.IgnoreInvalidFrame
            }
            val target = candidateLensKey ?: return OverlappedCommitDecision.DropStale
            val previous = activeLensKey
            phase = OverlappedSwitchPhase.COMMITTING_HANDOFF
            activeLensKey = target
            phase = OverlappedSwitchPhase.RELEASING_OLD
            return OverlappedCommitDecision.Commit(
                generation = gen,
                previousLensKey = previous,
                targetLensKey = target
            )
        }
    }

    /** Completes the overlapped lifecycle immediately after the previous lens is closed/released. */
    fun markOldLensReleased(gen: Long): Boolean {
        synchronized(lock) {
            if (gen != generation || phase != OverlappedSwitchPhase.RELEASING_OLD) {
                return false
            }
            candidateLensKey = null
            phase = OverlappedSwitchPhase.IDLE
            return true
        }
    }

    /**
     * Cancels or fails an uncommitted candidate without touching [activeLensKey].
     * Returns `true` if the active lens was preserved and no handoff had committed yet.
     */
    fun cancelOrFail(
        gen: Long,
        reason: String,
        cancelled: Boolean = false
    ): Boolean {
        synchronized(lock) {
            if (gen != generation) return false
            if (phase == OverlappedSwitchPhase.COMMITTING_HANDOFF ||
                phase == OverlappedSwitchPhase.RELEASING_OLD
            ) {
                return false
            }
            candidateLensKey = null
            lastFailureReason = reason
            phase = if (cancelled) {
                OverlappedSwitchPhase.CANCELLED
            } else {
                OverlappedSwitchPhase.FAILED_KEEP_OLD
            }
            return true
        }
    }

    /** Invalidates any in-flight candidate (e.g. when stopping preview or recording). */
    fun cancelAnyPending(reason: String = "cancelled") {
        synchronized(lock) {
            if (phase == OverlappedSwitchPhase.INITIALIZING_TARGET ||
                phase == OverlappedSwitchPhase.AWAITING_VALID_FRAME
            ) {
                generation += 1L
                candidateLensKey = null
                lastFailureReason = reason
                phase = OverlappedSwitchPhase.CANCELLED
            }
        }
    }

    companion object {
        const val OVERLAPPED_FIRST_FRAME_TIMEOUT_MS = 2_800L
        const val MIN_YUV_PLANES = 3

        fun isValidFrame(frame: OverlappedFrameCandidate): Boolean =
            frame.width > 0 &&
                frame.height > 0 &&
                frame.timestampNs > 0L &&
                frame.planeCount >= MIN_YUV_PLANES
    }
}
