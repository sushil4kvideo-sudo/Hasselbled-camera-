package com.example.ui.gallery

import android.net.Uri
import com.example.camera.SpatialVideoStore

enum class GalleryTab(val label: String) {
    ALL("All"),
    PHOTOS("Photos"),
    VIDEOS("Videos"),
    SPECIAL("Special"),
}

data class GalleryMediaItem(
    val id: Long,
    val uri: Uri,
    val displayName: String,
    val mimeType: String,
    val isVideo: Boolean,
    val dateAddedSec: Long,
    val dateModifiedSec: Long,
    val sizeBytes: Long,
    val width: Int,
    val height: Int,
    val durationMs: Long = 0L,
    val isSpecialVideo: Boolean = false,
    val specialTrackCount: Int = 0,
    val relativePath: String = "",
    val companionWideUri: Uri? = null,
    val companionTeleUri: Uri? = null,
) {
    val stableKey: String get() = "${if (isVideo) "v" else "i"}_$id"

    fun formattedDuration(): String {
        val totalSec = (durationMs / 1000L).coerceAtLeast(0L)
        val hours = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        return if (hours > 0L) {
            String.format(java.util.Locale.US, "%d:%02d:%02d", hours, mins, secs)
        } else {
            String.format(java.util.Locale.US, "%d:%02d", mins, secs)
        }
    }

    fun formattedResolution(): String =
        if (width > 0 && height > 0) "${width} × ${height}" else "Unknown"

    fun formattedSize(): String {
        val bytes = sizeBytes.coerceAtLeast(0L)
        return when {
            bytes >= 1024L * 1024L * 1024L ->
                String.format(java.util.Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
            bytes >= 1024L * 1024L ->
                String.format(java.util.Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
            bytes >= 1024L ->
                String.format(java.util.Locale.US, "%.0f KB", bytes / 1024.0)
            else -> "$bytes B"
        }
    }
}

data class GalleryDateSection(
    val key: String,
    val label: String,
    val items: List<GalleryMediaItem>,
)

data class GalleryVideoMetadata(
    val width: Int = 0,
    val height: Int = 0,
    val durationMs: Long = 0L,
    val rotationDegrees: Int = 0,
    val bitrateBps: Long = 0L,
    val fps: Int = 0,
    val mimeType: String = "",
    val hasAudio: Boolean = false,
    val specialTracks: List<SpatialVideoStore.SpecialVideoTrackSummary> = emptyList(),
)

data class GalleryUiState(
    val isLoading: Boolean = true,
    val isRefreshing: Boolean = false,
    val activeTab: GalleryTab = GalleryTab.ALL,
    val allItems: List<GalleryMediaItem> = emptyList(),
    val filteredItems: List<GalleryMediaItem> = emptyList(),
    val sections: List<GalleryDateSection> = emptyList(),
    val selectedIds: Set<String> = emptySet(),
    val isSelectionMode: Boolean = false,
    val openDetailKey: String? = null,
    val errorMessage: String? = null,
)
