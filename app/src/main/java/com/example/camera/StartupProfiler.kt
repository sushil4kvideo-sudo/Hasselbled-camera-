package com.example.camera

import android.os.SystemClock
import android.os.Trace
import android.util.Log

/**
 * Lightweight, zero-overhead startup timing profiler using monotonic elapsedRealtime
 * and Systrace/Perfetto sections so cold-start and warm-start bottlenecks are directly
 * measurable in Logcat (`[STARTUP]`) and Android Studio Startup Profiler.
 */
object StartupProfiler {
    private const val TAG = "[STARTUP]"

    @Volatile
    private var coldStartOriginMs: Long = 0L

    @Volatile
    private var firstFrameLogged: Boolean = false

    @Volatile
    private var firstCameraReadyLogged: Boolean = false

    @Volatile
    private var warmStartOriginMs: Long = 0L

    fun markAppCreateStart() {
        val now = SystemClock.elapsedRealtime()
        if (coldStartOriginMs == 0L) {
            coldStartOriginMs = now
        }
        Trace.beginSection("ProCam:ActivityCreate")
        Log.i(TAG, "Cold start began (t=0ms)")
    }

    fun markAppCreateEnd() {
        Trace.endSection()
        logDelta("Activity.onCreate complete", coldStartOriginMs)
    }

    fun markFirstComposeFrame() {
        if (firstFrameLogged) return
        firstFrameLogged = true
        Trace.beginSection("ProCam:FirstFrame")
        Trace.endSection()
        logDelta("First Compose frame rendered (TTID)", coldStartOriginMs)
    }

    fun markMilestone(name: String, durationMs: Long? = null) {
        if (coldStartOriginMs == 0L) return
        val extra = if (durationMs != null) " (${durationMs}ms)" else ""
        val delta = SystemClock.elapsedRealtime() - coldStartOriginMs
        Log.i(TAG, "$name$extra [t+${delta}ms]")
    }

    fun markFirstCameraReady() {
        if (firstCameraReadyLogged) return
        firstCameraReadyLogged = true
        logDelta("First camera session ready", coldStartOriginMs)
    }

    fun markWarmResume() {
        warmStartOriginMs = SystemClock.elapsedRealtime()
        Trace.beginSection("ProCam:WarmResume")
        Trace.endSection()
        Log.i(TAG, "Warm resume started")
    }

    fun markWarmResumeReady() {
        val origin = warmStartOriginMs
        if (origin == 0L) return
        warmStartOriginMs = 0L
        Log.i(TAG, "Warm resume interactive (${SystemClock.elapsedRealtime() - origin}ms)")
    }

    private fun logDelta(label: String, originMs: Long) {
        val base = if (originMs == 0L) SystemClock.elapsedRealtime() else originMs
        Log.i(TAG, "$label [t+${SystemClock.elapsedRealtime() - base}ms]")
    }
}
