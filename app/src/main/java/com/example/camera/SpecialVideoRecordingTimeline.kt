package com.example.camera

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CompletableDeferred

/**
 * Coordinates one shared BOOTTIME timeline across all simultaneous Special Video recorders
 * (1× main, 0.5× ultra-wide, and optional 3.5× virtual telephoto).
 *
 * Ported directly from Camera Pro's SpecialVideoRecordingTimeline so every encoded lens track
 * shares a common start origin and stop cutoff.
 */
class SpecialVideoRecordingTimeline {

    enum class StreamId(val logName: String) {
        MAIN("1x"),
        ULTRA_WIDE("0.5x"),
        TELEPHOTO("3.5x"),
        SECONDARY("secondary"),
    }

    private var originUs: Long = UNSET
    private var stopTimeUs: Long = UNSET
    private var firstMainFramePtsUs: Long = UNSET
    private var firstSecondaryFramePtsUs: Long = UNSET
    private var firstTelephotoFramePtsUs: Long = UNSET
    private var includeTelephoto: Boolean = false
    private var sharedCameraTimestampOffsetNs: Long = UNSET
    private var mainCameraTimestampOffsetNs: Long = UNSET
    private var wideCameraTimestampOffsetNs: Long = UNSET
    private var mainEndReported: Boolean = false
    private var ultraWideEndReported: Boolean = false
    private var telephotoEndReported: Boolean = false
    private var mainVideoEndPtsUs: Long? = null
    private var ultraWideVideoEndPtsUs: Long? = null
    private var telephotoVideoEndPtsUs: Long? = null
    private var mainTailOverflowed: Boolean = false
    private var ultraWideTailOverflowed: Boolean = false
    private var telephotoTailOverflowed: Boolean = false
    private var commonVideoEnd = CompletableDeferred<Long?>()
    private var cameraDrainCompleted = CompletableDeferred<Unit>()

    @Synchronized
    fun reportFirstAcceptedFrame(streamId: StreamId, ptsUs: Long) {
        when (streamId) {
            StreamId.MAIN -> {
                if (firstMainFramePtsUs != UNSET) return
                firstMainFramePtsUs = ptsUs
            }
            StreamId.ULTRA_WIDE, StreamId.SECONDARY -> {
                if (firstSecondaryFramePtsUs != UNSET) return
                firstSecondaryFramePtsUs = ptsUs
            }
            StreamId.TELEPHOTO -> {
                if (firstTelephotoFramePtsUs != UNSET) return
                firstTelephotoFramePtsUs = ptsUs
            }
        }
        Log.i(TAG, "First accepted video frame: stream=${streamId.logName}, ptsUs=$ptsUs")
        if (originUs == UNSET &&
            firstMainFramePtsUs != UNSET &&
            firstSecondaryFramePtsUs != UNSET &&
            (!includeTelephoto || firstTelephotoFramePtsUs != UNSET)
        ) {
            originUs = if (includeTelephoto) {
                maxOf(firstMainFramePtsUs, firstSecondaryFramePtsUs, firstTelephotoFramePtsUs)
            } else {
                maxOf(firstMainFramePtsUs, firstSecondaryFramePtsUs)
            }
            Log.i(
                TAG,
                "Shared video origin selected: main=$firstMainFramePtsUs, " +
                    "wide=$firstSecondaryFramePtsUs, tele=$firstTelephotoFramePtsUs, origin=$originUs"
            )
        }
    }

    @Synchronized
    fun currentOriginUs(): Long? = originUs.takeIf { it != UNSET }

    /**
     * Safety escape hatch when one physical stream never delivers its first frame after startup:
     * selects the earliest available accepted frame timestamp as origin so the primary recording
     * is never dropped down to 0 bytes.
     */
    @Synchronized
    fun forceOriginWithAvailableStreams(): Long? {
        if (originUs != UNSET) return originUs
        val candidates = buildList {
            if (firstMainFramePtsUs != UNSET) add(firstMainFramePtsUs)
            if (firstSecondaryFramePtsUs != UNSET) add(firstSecondaryFramePtsUs)
            if (firstTelephotoFramePtsUs != UNSET) add(firstTelephotoFramePtsUs)
        }
        val chosen = candidates.maxOrNull() ?: return null
        originUs = chosen
        Log.w(TAG, "Forced shared origin from available streams: origin=$originUs (main=$firstMainFramePtsUs, wide=$firstSecondaryFramePtsUs, tele=$firstTelephotoFramePtsUs)")
        return originUs
    }

    @Synchronized
    fun resolveCameraTimestampOffsetNs(candidateOffsetNs: Long): Long {
        if (sharedCameraTimestampOffsetNs == UNSET) {
            sharedCameraTimestampOffsetNs = candidateOffsetNs
        }
        return sharedCameraTimestampOffsetNs
    }

    /**
     * Resolves a BOOTTIME offset per sensor stream so heterogeneous multi-camera setups
     * (e.g. main = REALTIME, ultra-wide = UNKNOWN) stay aligned without cross-sensor drift.
     */
    @Synchronized
    fun resolveStreamTimestampOffsetNs(streamId: StreamId, candidateOffsetNs: Long): Long {
        return when (streamId) {
            StreamId.MAIN, StreamId.TELEPHOTO -> {
                if (mainCameraTimestampOffsetNs == UNSET) {
                    mainCameraTimestampOffsetNs = if (sharedCameraTimestampOffsetNs != UNSET) {
                        sharedCameraTimestampOffsetNs
                    } else {
                        candidateOffsetNs
                    }
                    if (sharedCameraTimestampOffsetNs == UNSET) {
                        sharedCameraTimestampOffsetNs = mainCameraTimestampOffsetNs
                    }
                }
                mainCameraTimestampOffsetNs
            }
            StreamId.ULTRA_WIDE, StreamId.SECONDARY -> {
                if (wideCameraTimestampOffsetNs == UNSET) {
                    wideCameraTimestampOffsetNs = candidateOffsetNs
                }
                wideCameraTimestampOffsetNs
            }
        }
    }

    @Synchronized
    fun requestStop(nowBoottimeUs: Long = SystemClock.elapsedRealtimeNanos() / 1_000L): Long {
        if (stopTimeUs == UNSET) {
            stopTimeUs = nowBoottimeUs
            Log.i(TAG, "Shared recording stop cutoff selected: stopTimeUs=$stopTimeUs")
        }
        return stopTimeUs
    }

    @Synchronized
    fun currentStopTimeUs(): Long? = stopTimeUs.takeIf { it != UNSET }

    @Synchronized
    fun reportVideoEnd(
        streamId: StreamId,
        videoEndPtsUs: Long?,
        tailOverflowed: Boolean = false,
    ) {
        when (streamId) {
            StreamId.MAIN -> {
                if (mainEndReported) return
                mainEndReported = true
                mainVideoEndPtsUs = videoEndPtsUs
                mainTailOverflowed = tailOverflowed
            }
            StreamId.ULTRA_WIDE -> {
                if (ultraWideEndReported) return
                ultraWideEndReported = true
                ultraWideVideoEndPtsUs = videoEndPtsUs
                ultraWideTailOverflowed = tailOverflowed
            }
            StreamId.TELEPHOTO -> {
                if (telephotoEndReported) return
                telephotoEndReported = true
                telephotoVideoEndPtsUs = videoEndPtsUs
                telephotoTailOverflowed = tailOverflowed
            }
            StreamId.SECONDARY -> return
        }

        if (!mainEndReported || !ultraWideEndReported || (includeTelephoto && !telephotoEndReported)) {
            return
        }

        val mainEnd = mainVideoEndPtsUs
        val wideEnd = ultraWideVideoEndPtsUs
        val teleEnd = telephotoVideoEndPtsUs
        if (mainEnd == null || wideEnd == null || (includeTelephoto && teleEnd == null)) {
            Log.w(TAG, "Missing video end PTS (1x=$mainEnd, 0.5x=$wideEnd, 3.5x=$teleEnd)")
            commonVideoEnd.complete(null)
            return
        }

        val endPoints = if (includeTelephoto) listOf(mainEnd, wideEnd, requireNotNull(teleEnd))
        else listOf(mainEnd, wideEnd)
        val diffUs = endPoints.maxOrNull()!! - endPoints.minOrNull()!!

        if (mainTailOverflowed || ultraWideTailOverflowed || (includeTelephoto && telephotoTailOverflowed)) {
            commonVideoEnd.complete(null)
            return
        }
        if (diffUs > MAX_SAFE_TRIM_DIFFERENCE_US) {
            Log.w(TAG, "Special Video end mismatch exceeds limit: deltaUs=$diffUs")
            commonVideoEnd.complete(null)
            return
        }
        commonVideoEnd.complete(endPoints.minOrNull()!!)
    }

    suspend fun awaitCommonVideoEndUs(): Long? = commonVideoEnd.await()

    fun completeCameraDrain() {
        cameraDrainCompleted.complete(Unit)
    }

    suspend fun awaitCameraDrain() {
        cameraDrainCompleted.await()
    }

    fun isCameraDrainCompleted(): Boolean = cameraDrainCompleted.isCompleted

    @Synchronized
    fun reset(includeTelephoto: Boolean = false) {
        originUs = UNSET
        stopTimeUs = UNSET
        firstMainFramePtsUs = UNSET
        firstSecondaryFramePtsUs = UNSET
        firstTelephotoFramePtsUs = UNSET
        this.includeTelephoto = includeTelephoto
        sharedCameraTimestampOffsetNs = UNSET
        mainCameraTimestampOffsetNs = UNSET
        wideCameraTimestampOffsetNs = UNSET
        mainEndReported = false
        ultraWideEndReported = false
        telephotoEndReported = false
        mainVideoEndPtsUs = null
        ultraWideVideoEndPtsUs = null
        telephotoVideoEndPtsUs = null
        mainTailOverflowed = false
        ultraWideTailOverflowed = false
        telephotoTailOverflowed = false
        commonVideoEnd = CompletableDeferred()
        cameraDrainCompleted = CompletableDeferred()
    }

    companion object {
        private const val TAG = "SpecialVideoTimeline"
        private const val UNSET = Long.MIN_VALUE
        const val MAX_SAFE_TRIM_DIFFERENCE_US = 2_000_000L
    }
}
