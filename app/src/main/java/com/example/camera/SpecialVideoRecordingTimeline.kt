package com.example.camera

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Shared timestamp origin and stop cutoff for the primary, ultra-wide and optional virtual
 * telephoto Special Video streams. The telephoto stream is generated from the same main-sensor
 * frame, but owns a separate encoder and presentation track.
 */
class SpecialVideoRecordingTimeline {
    enum class Stream {
        PRIMARY,
        COMPANION,
        TELEPHOTO
    }

    private val primaryFirstFrameNs = AtomicLong(0L)
    private val companionFirstFrameNs = AtomicLong(0L)
    private val telephotoFirstFrameNs = AtomicLong(0L)
    private val commonOriginNs = AtomicLong(0L)
    private val primaryLatestFrameNs = AtomicLong(0L)
    private val companionLatestFrameNs = AtomicLong(0L)
    private val telephotoLatestFrameNs = AtomicLong(0L)
    private val stopCutoffNs = AtomicLong(0L)
    private val companionDisabled = AtomicBoolean(false)
    private val telephotoDisabled = AtomicBoolean(true)
    private val sharedCameraClockOffsetNs = AtomicLong(Long.MIN_VALUE)

    fun reset(includeTelephoto: Boolean = false) {
        primaryFirstFrameNs.set(0L)
        companionFirstFrameNs.set(0L)
        telephotoFirstFrameNs.set(0L)
        commonOriginNs.set(0L)
        primaryLatestFrameNs.set(0L)
        companionLatestFrameNs.set(0L)
        telephotoLatestFrameNs.set(0L)
        stopCutoffNs.set(0L)
        companionDisabled.set(false)
        telephotoDisabled.set(!includeTelephoto)
        sharedCameraClockOffsetNs.set(Long.MIN_VALUE)
    }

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

    /** Frames wait until every enabled stream has supplied its first timestamp. */
    fun originFor(stream: Stream, timestampNs: Long): Long? {
        if (timestampNs <= 0L) return null
        val stopAt = stopCutoffNs.get()
        if (stopAt > 0L && timestampNs > stopAt) return null
        if (stream == Stream.COMPANION && companionDisabled.get()) return null
        if (stream == Stream.TELEPHOTO && telephotoDisabled.get()) return null

        firstFrame(stream).compareAndSet(0L, timestampNs)
        latestFrame(stream).updateMaximum(timestampNs)
        updateCommonOrigin()

        val origin = commonOriginNs.get()
        return origin.takeIf { it > 0L && timestampNs >= it }
    }

    private fun updateCommonOrigin() {
        if (commonOriginNs.get() > 0L) return
        val primary = primaryFirstFrameNs.get()
        val companion = companionFirstFrameNs.get()
        val telephoto = telephotoFirstFrameNs.get()
        if (primary <= 0L) return
        if (!companionDisabled.get() && companion <= 0L) return
        if (!telephotoDisabled.get() && telephoto <= 0L) return

        val origin = maxOf(
            primary,
            if (companionDisabled.get()) 0L else companion,
            if (telephotoDisabled.get()) 0L else telephoto
        )
        if (origin > 0L) commonOriginNs.compareAndSet(0L, origin)
    }

    private fun firstFrame(stream: Stream): AtomicLong = when (stream) {
        Stream.PRIMARY -> primaryFirstFrameNs
        Stream.COMPANION -> companionFirstFrameNs
        Stream.TELEPHOTO -> telephotoFirstFrameNs
    }

    private fun latestFrame(stream: Stream): AtomicLong = when (stream) {
        Stream.PRIMARY -> primaryLatestFrameNs
        Stream.COMPANION -> companionLatestFrameNs
        Stream.TELEPHOTO -> telephotoLatestFrameNs
    }

    fun requestStopAt(timestampNs: Long) {
        if (timestampNs > 0L) stopCutoffNs.compareAndSet(0L, timestampNs)
    }

    fun disableCompanion() {
        companionDisabled.set(true)
        updateCommonOrigin()
    }

    fun disableTelephoto() {
        telephotoDisabled.set(true)
        updateCommonOrigin()
    }

    /**
     * Select the latest timestamp common to every enabled stream.
     *
     * An optional stream that never delivered even one frame is not allowed to hold back
     * finalization of otherwise valid main/ultra-wide footage.
     */
    fun requestStop() {
        if (!companionDisabled.get() && companionFirstFrameNs.get() <= 0L) {
            companionDisabled.set(true)
        }
        if (!telephotoDisabled.get() && telephotoFirstFrameNs.get() <= 0L) {
            telephotoDisabled.set(true)
        }
        updateCommonOrigin()
        val latest = ArrayList<Long>(3)
        primaryLatestFrameNs.get().takeIf { it > 0L }?.let { latest.add(it) }
        if (!companionDisabled.get()) {
            companionLatestFrameNs.get().takeIf { it > 0L }?.let { latest.add(it) }
        }
        if (!telephotoDisabled.get()) {
            telephotoLatestFrameNs.get().takeIf { it > 0L }?.let { latest.add(it) }
        }
        if (latest.isNotEmpty()) stopCutoffNs.compareAndSet(0L, latest.minOrNull() ?: return)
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
