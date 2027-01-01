package com.example.camera

import kotlin.math.abs

/** A physical or public rear-camera output that can participate in Special Video. */
data class SpatialVideoPhysicalCameraCandidate(
    val cameraId: String,
    val physicalId: String?,
    val isBackFacing: Boolean,
    val intrinsicZoomRatio: Float,
)

data class SpatialVideoPhysicalCameraPair(
    val mainCameraId: String,
    val mainPhysicalId: String?,
    val ultraWideCameraId: String,
    val ultraWidePhysicalId: String?,
    val isLogicalMultiCamera: Boolean,
)

/**
 * Resolves the rear outputs used by Special Video.
 *
 * Mirrors Camera Pro's resolver: always picks the 1× main lens and the widest rear
 * ultra-wide lens (0.2×..0.85×), preferring a shared logical multi-camera parent when
 * both sensors are exposed as physical IDs under it.
 */
object SpatialVideoPhysicalCameraPairResolver {

    fun resolveFromCandidates(
        selectedCameraIsBackFacing: Boolean,
        candidates: List<SpatialVideoPhysicalCameraCandidate>,
    ): SpatialVideoPhysicalCameraPair? {
        if (!selectedCameraIsBackFacing) return null

        val valid = candidates
            .asSequence()
            .filter { it.cameraId.isNotBlank() && it.isBackFacing }
            .filter { it.intrinsicZoomRatio.isFinite() && it.intrinsicZoomRatio > 0f }
            .distinctBy { "${it.cameraId}:${it.physicalId ?: "-"}" }
            .toList()

        // 1. Prefer a logical multi-camera parent exposing BOTH 1x main and ultra-wide physical IDs.
        val byParent = valid.filter { !it.physicalId.isNullOrBlank() }.groupBy { it.cameraId }
        for ((parentId, members) in byParent) {
            val main = members.minByOrNull { abs(it.intrinsicZoomRatio - 1f) }
                ?.takeIf { abs(it.intrinsicZoomRatio - 1f) <= 0.18f }
                ?: continue
            val widestAllowed = minOf(0.85f, main.intrinsicZoomRatio - 0.15f)
            if (widestAllowed < 0.2f) continue
            val ultraWide = members
                .filter { it.physicalId != main.physicalId && it.intrinsicZoomRatio in 0.2f..widestAllowed }
                .minByOrNull { it.intrinsicZoomRatio }
                ?: continue
            return SpatialVideoPhysicalCameraPair(
                mainCameraId = parentId,
                mainPhysicalId = main.physicalId,
                ultraWideCameraId = parentId,
                ultraWidePhysicalId = ultraWide.physicalId,
                isLogicalMultiCamera = true,
            )
        }

        // 2. Fallback: separate public/auxiliary rear Camera2 devices (dual CameraDevice mode).
        val main = valid.minByOrNull { abs(it.intrinsicZoomRatio - 1f) }
            ?.takeIf { abs(it.intrinsicZoomRatio - 1f) <= 0.18f }
            ?: return null
        val widestAllowed = minOf(0.85f, main.intrinsicZoomRatio - 0.15f)
        if (widestAllowed < 0.2f) return null
        val ultraWide = valid
            .filter { it.cameraId != main.cameraId && it.intrinsicZoomRatio in 0.2f..widestAllowed }
            .minByOrNull { it.intrinsicZoomRatio }
            ?: return null

        return SpatialVideoPhysicalCameraPair(
            mainCameraId = main.cameraId,
            mainPhysicalId = main.physicalId,
            ultraWideCameraId = ultraWide.cameraId,
            ultraWidePhysicalId = ultraWide.physicalId,
            isLogicalMultiCamera = false,
        )
    }

    /** Convenience adapter for Hasselbled's [DetectedLensInfo] discovery list. */
    fun resolveFromDetectedLenses(
        selectedIsFront: Boolean,
        allRearLenses: List<DetectedLensInfo>,
    ): SpatialVideoPhysicalCameraPair? {
        if (selectedIsFront) return null
        val candidates = allRearLenses.map { lens ->
            SpatialVideoPhysicalCameraCandidate(
                cameraId = lens.cameraId,
                physicalId = lens.physicalId,
                isBackFacing = true,
                intrinsicZoomRatio = lens.zoomEquivalent,
            )
        }
        return resolveFromCandidates(
            selectedCameraIsBackFacing = true,
            candidates = candidates,
        )
    }
}
