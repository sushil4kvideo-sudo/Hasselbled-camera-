package com.example.camera

import java.util.concurrent.atomic.AtomicLong

/**
 * Shared timestamp origin and stop cutoff for the primary and companion Special Video streams.
 *
 * Camera2 timestamps are converted to the pipeline's monotonic motion clock before reaching this
 * coordinator. The first frame from each stream is collected, then both encoders use the later
 * first-frame timestamp as their common zero point. Frames before that point are discarded.
 */
class SpecialVideoRecordingTimeline {
    enum class Stream {
        PRIMARY,
        COMPANION
    }

    private val primaryFirstFrameNs = AtomicLong(0L)
    private val companionFirstFrameNs = AtomicLong(0L)
    private val commonOriginNs = AtomicLong(0L)
    private val primaryLatestFrameNs = AtomicLong(0L)
    private val companionLatestFrameNs = AtomicLong(0L)
    private val stopCutoffNs = AtomicLong(0L)
    private val companionDisabled = java.util.concurrent.atomic.AtomicBoolean(false)
    private val sharedCameraClockOffsetNs = AtomicLong(Long.MIN_VALUE)

    fun reset() {
        primaryFirstFrameNs.set(0L)
        companionFirstFrameNs.set(0L)
        commonOriginNs.set(0L)
        primaryLatestFrameNs.set(0L)
        companionLatestFrameNs.set(0L)
        stopCutoffNs.set(0L)
        companionDisabled.set(false)
        sharedCameraClockOffsetNs.set(Long.MIN_VALUE)
    }

    /**
     * Maps unknown-source sensor timestamps into elapsed-realtime using the first unknown-source
     * stream's offset, then applies that same offset to the other camera. REALTIME streams already
     * share the elapsed-realtime domain and are left untouched.
     */
    fun mapCameraTimestampToCommonClock(
        stream: Stream,
        cameraTimestampNs: Long,
        realtimeAtIngestNs: Long,
        timestampSourceRealtime: Boolean
    ): Long {
        if (cameraTimestampNs <= 0L || timestampSourceRealtime) return cameraTimestampNs
        if (realtimeAtIngestNs <= 0L) return cameraTimestampNs
        val candidateOffsetNs = realtimeAtIngestNs - cameraTimestampNs
        sharedCameraClockOffsetNs.compareAndSet(Long.MIN_VALUE, candidateOffsetNs)
        val sharedOffsetNs = sharedCameraClockOffsetNs.get()
        return if (sharedOffsetNs == Long.MIN_VALUE) cameraTimestampNs
            else cameraTimestampNs + sharedOffsetNs
    }

    /**
     * Returns the common origin when both streams have supplied their first valid frame and
     * [timestampNs] is at or after it. A null result means the frame must not be encoded yet.
     */
    fun originFor(stream: Stream, timestampNs: Long): Long? {
        if (timestampNs <= 0L) return null
        val stopAt = stopCutoffNs.get()
        if (stopAt > 0L && timestampNs > stopAt) return null

        if (stream == Stream.COMPANION && companionDisabled.get()) return null
        val streamFirst = when (stream) {
            Stream.PRIMARY -> primaryFirstFrameNs
            Stream.COMPANION -> companionFirstFrameNs
        }
        val streamLatest = when (stream) {
            Stream.PRIMARY -> primaryLatestFrameNs
            Stream.COMPANION -> companionLatestFrameNs
        }
        streamFirst.compareAndSet(0L, timestampNs)
        streamLatest.updateMaximum(timestampNs)

        var origin = commonOriginNs.get()
        if (origin <= 0L) {
            val primary = primaryFirstFrameNs.get()
            val companion = companionFirstFrameNs.get()
            if (primary > 0L && (companion > 0L || companionDisabled.get())) {
                val selectedOrigin = if (companionDisabled.get()) primary else maxOf(primary, companion)
                commonOriginNs.compareAndSet(0L, selectedOrigin)
                origin = commonOriginNs.get()
            }
        }
        return origin.takeIf { it > 0L && timestampNs >= it }
    }

    /** Select one monotonic cutoff before both encoders begin asynchronous shutdown. */
    fun requestStopAt(timestampNs: Long) {
        if (timestampNs > 0L) stopCutoffNs.compareAndSet(0L, timestampNs)
    }

    /**
     * Keep the primary recording usable if the optional ultra-wide companion cannot start or
     * disconnects. If the common origin has not been selected yet, fall back to the main stream's
     * first accepted frame; an already-selected common origin is left untouched.
     */
    fun disableCompanion() {
        companionDisabled.set(true)
        val primary = primaryFirstFrameNs.get()
        if (primary > 0L) commonOriginNs.compareAndSet(0L, primary)
    }

    /** Selects the latest common observed frame time before asynchronous encoder shutdown. */
    fun requestStop() {
        val primary = primaryLatestFrameNs.get()
        val companion = companionLatestFrameNs.get()
        if (companionDisabled.get()) {
            if (primary > 0L) stopCutoffNs.compareAndSet(0L, primary)
        } else if (primary > 0L && companion > 0L) {
            stopCutoffNs.compareAndSet(0L, minOf(primary, companion))
        } else {
            val latest = maxOf(primary, companion)
            if (latest > 0L) stopCutoffNs.compareAndSet(0L, latest)
        }
    }

    private fun AtomicLong.updateMaximum(value: Long) {
        while (true) {
            val prior = get()
            if (value <= prior || compareAndSet(prior, value)) return
        }
    }

    fun commonOriginNs(): Long? = commonOriginNs.get().takeIf { it > 0L }

    fun stopCutoffNs(): Long? = stopCutoffNs.get().takeIf { it > 0L }
}
