package com.example.camera.stabilization

internal const val MGC_EIS_DEFAULT_INTENSITY = 1.0f
internal const val MGC_EIS_MIN_AHEAD_FRAMES = 0
internal const val MGC_EIS_DEFAULT_AHEAD_FRAMES = 7
internal const val MGC_EIS_MAX_AHEAD_FRAMES = 10

internal fun normalizeMgcEisIntensity(value: Float): Float =
    if (value.isFinite()) value.coerceIn(0.0f, 1.0f) else MGC_EIS_DEFAULT_INTENSITY

internal fun normalizeMgcEisAheadFrames(value: Int): Int =
    value.coerceIn(MGC_EIS_MIN_AHEAD_FRAMES, MGC_EIS_MAX_AHEAD_FRAMES)
