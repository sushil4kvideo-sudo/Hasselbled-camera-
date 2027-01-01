package com.example.ui.gallery

import android.app.Application
import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import android.util.LruCache
import android.util.Size
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.camera.SpatialVideoStore
import com.example.camera.SpecialVideoCompanionMatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * In-app Gallery ViewModel backed by MediaStore (DCIM/ProCamera + recent camera captures).
 * Automatically detects Special Videos containing multi-lens tracks, caches thumbnails,
 * probes rich video metadata, and supports delete & share without requiring broad storage permissions.
 */
class GalleryViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext: Context = application.applicationContext
    private val _uiState = MutableStateFlow(GalleryUiState())
    val uiState: StateFlow<GalleryUiState> = _uiState.asStateFlow()

    // Key: "uri|size|modified" -> track count (0 = normal video, >=2 = Special Video)
    private val specialTrackCountCache = mutableMapOf<String, Int>()
    private val thumbCache = object : LruCache<String, Bitmap>(64) {}

    fun refresh(isPullRefresh: Boolean = false, priorityUri: Uri? = null) {
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isLoading = it.allItems.isEmpty() && !isPullRefresh,
                    isRefreshing = isPullRefresh,
                    errorMessage = null,
                )
            }
            val loaded = withContext(Dispatchers.IO) {
                runCatching { loadMediaItems(priorityUri) }
                    .onFailure { Log.e(TAG, "Failed to load gallery media", it) }
                    .getOrDefault(emptyList())
            }
            applyItems(loaded, isLoading = false, isRefreshing = false)
            // Detect Special Video tracks lazily in background so grid renders immediately.
            launch(Dispatchers.IO) {
                val updated = loaded.map { item ->
                    if (!item.isVideo) item
                    else {
                        val cacheKey = "${item.uri}|${item.sizeBytes}|${item.dateModifiedSec}"
                        val cachedCount = specialTrackCountCache[cacheKey]
                        val count = cachedCount ?: probeVideoTrackCount(item.uri).also {
                            specialTrackCountCache[cacheKey] = it
                        }
                        val companionCount = 1 +
                            (if (item.companionWideUri != null) 1 else 0) +
                            (if (item.companionTeleUri != null) 1 else 0)
                        val totalCount = maxOf(count, if (companionCount >= 2) companionCount else 0)
                        if (totalCount >= 2) item.copy(isSpecialVideo = true, specialTrackCount = totalCount)
                        else item.copy(isSpecialVideo = false, specialTrackCount = 0)
                    }
                }
                if (updated != loaded) {
                    applyItems(updated, isLoading = false, isRefreshing = false)
                }
            }
        }
    }

    private fun applyItems(items: List<GalleryMediaItem>, isLoading: Boolean, isRefreshing: Boolean) {
        _uiState.update { state ->
            val filtered = filterForTab(items, state.activeTab)
            val sections = GalleryDateGrouping.groupByDate(filtered)
            val validSelected = state.selectedIds.filterTo(mutableSetOf()) { id ->
                items.any { it.stableKey == id }
            }
            state.copy(
                isLoading = isLoading,
                isRefreshing = isRefreshing,
                allItems = items,
                filteredItems = filtered,
                sections = sections,
                selectedIds = validSelected,
                isSelectionMode = state.isSelectionMode && validSelected.isNotEmpty(),
            )
        }
    }

    fun selectTab(tab: GalleryTab) {
        _uiState.update { state ->
            val filtered = filterForTab(state.allItems, tab)
            state.copy(
                activeTab = tab,
                filteredItems = filtered,
                sections = GalleryDateGrouping.groupByDate(filtered),
            )
        }
    }

    fun openDetail(item: GalleryMediaItem) {
        _uiState.update { it.copy(openDetailKey = item.stableKey) }
    }

    fun closeDetail() {
        _uiState.update { it.copy(openDetailKey = null) }
    }

    fun toggleSelectionMode(initialKey: String? = null) {
        _uiState.update { state ->
            if (state.isSelectionMode) {
                state.copy(isSelectionMode = false, selectedIds = emptySet())
            } else {
                state.copy(
                    isSelectionMode = true,
                    selectedIds = initialKey?.let { setOf(it) } ?: emptySet(),
                )
            }
        }
    }

    fun toggleItemSelected(key: String) {
        _uiState.update { state ->
            val next = if (key in state.selectedIds) state.selectedIds - key else state.selectedIds + key
            state.copy(selectedIds = next, isSelectionMode = next.isNotEmpty())
        }
    }

    fun selectAllVisible() {
        _uiState.update { state ->
            val allKeys = state.filteredItems.mapTo(mutableSetOf()) { it.stableKey }
            if (allKeys.isEmpty()) return@update state
            val next = if (state.selectedIds.size >= allKeys.size && state.selectedIds.containsAll(allKeys)) {
                emptySet()
            } else {
                allKeys
            }
            state.copy(selectedIds = next, isSelectionMode = true)
        }
    }

    fun importUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            val imported = withContext(Dispatchers.IO) {
                uris.mapNotNull { uri ->
                    runCatching {
                        appContext.contentResolver.takePersistableUriPermission(
                            uri,
                            android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION,
                        )
                    }
                    probeSingleUri(uri)?.let { item ->
                        if (item.isVideo) {
                            val count = probeVideoTrackCount(item.uri)
                            if (count >= 2) item.copy(isSpecialVideo = true, specialTrackCount = count)
                            else item
                        } else item
                    }
                }
            }
            if (imported.isNotEmpty()) {
                val existingUris = _uiState.value.allItems.mapTo(mutableSetOf()) { it.uri }
                val merged = (imported.filterNot { it.uri in existingUris } + _uiState.value.allItems)
                    .sortedByDescending { maxOf(it.dateAddedSec, it.dateModifiedSec) }
                applyItems(merged, isLoading = false, isRefreshing = false)
            }
        }
    }

    fun clearSelection() {
        _uiState.update { it.copy(isSelectionMode = false, selectedIds = emptySet()) }
    }

    fun removeItemsLocally(keys: Set<String>) {
        val remaining = _uiState.value.allItems.filterNot { it.stableKey in keys }
        applyItems(remaining, isLoading = false, isRefreshing = false)
        _uiState.update { state ->
            val nextDetail = if (state.openDetailKey in keys) null else state.openDetailKey
            state.copy(openDetailKey = nextDetail, isSelectionMode = false, selectedIds = emptySet())
        }
    }

    suspend fun loadThumbnail(item: GalleryMediaItem): Bitmap? {
        thumbCache.get(item.stableKey)?.let { return it }
        return withContext(Dispatchers.IO) {
            val bmp = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    appContext.contentResolver.loadThumbnail(item.uri, Size(420, 420), null)
                } else {
                    if (item.isVideo) {
                        MediaMetadataRetriever().run {
                            try {
                                setDataSource(appContext, item.uri)
                                getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                            } finally {
                                release()
                            }
                        }
                    } else null
                }
            }.getOrNull() ?: if (item.isVideo) {
                runCatching {
                    MediaMetadataRetriever().run {
                        try {
                            setDataSource(appContext, item.uri)
                            getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        } finally {
                            release()
                        }
                    }
                }.getOrNull()
            } else null

            if (bmp != null) thumbCache.put(item.stableKey, bmp)
            bmp
        }
    }

    suspend fun loadVideoMetadata(item: GalleryMediaItem): GalleryVideoMetadata = withContext(Dispatchers.IO) {
        val retriever = MediaMetadataRetriever()
        var width = item.width
        var height = item.height
        var durationMs = item.durationMs
        var rotation = 0
        var bitrate = 0L
        var fps = 0
        var mime = item.mimeType
        var hasAudio = false

        try {
            retriever.setDataSource(appContext, item.uri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()?.let { width = it }
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()?.let { height = it }
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.let { durationMs = it }
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull()?.let { rotation = it }
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull()?.let { bitrate = it }
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE)?.let { mime = it }
            hasAudio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
        } catch (_: Exception) {
        } finally {
            runCatching { retriever.release() }
        }

        val extractor = MediaExtractor()
        try {
            appContext.contentResolver.openFileDescriptor(item.uri, "r")?.use { pfd ->
                extractor.setDataSource(pfd.fileDescriptor)
                for (i in 0 until extractor.trackCount) {
                    val fmt = extractor.getTrackFormat(i)
                    val trackMime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                    if (trackMime.startsWith("video/") && fps == 0 && fmt.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                        fps = runCatching { fmt.getInteger(MediaFormat.KEY_FRAME_RATE) }.getOrDefault(0)
                    }
                    if (trackMime.startsWith("audio/")) hasAudio = true
                }
            }
        } catch (_: Exception) {
        } finally {
            runCatching { extractor.release() }
        }

        val embeddedTracks = SpatialVideoStore.inspectSpecialVideoTracks(appContext, item.uri)
        val specialTracks = if (embeddedTracks.isNotEmpty()) {
            embeddedTracks
        } else if (item.companionWideUri != null || item.companionTeleUri != null) {
            buildList {
                add(
                    SpatialVideoStore.SpecialVideoTrackSummary(
                        label = "1× Main",
                        zoomRatio = 1f,
                        width = width,
                        height = height,
                        durationMs = durationMs,
                        mimeType = mime,
                        fps = if (fps > 0) fps else 30,
                    )
                )
                item.companionWideUri?.let {
                    add(probeCompanionSummary(it, "0.5× Ultra-Wide", 0.5f))
                }
                item.companionTeleUri?.let {
                    add(probeCompanionSummary(it, "3.5× Telephoto", 3.5f))
                }
            }
        } else emptyList()
        GalleryVideoMetadata(
            width = width,
            height = height,
            durationMs = durationMs,
            rotationDegrees = rotation,
            bitrateBps = bitrate,
            fps = fps,
            mimeType = mime,
            hasAudio = hasAudio,
            specialTracks = specialTracks,
        )
    }

    private fun probeCompanionSummary(
        uri: Uri,
        label: String,
        zoomRatio: Float,
    ): SpatialVideoStore.SpecialVideoTrackSummary {
        val r = MediaMetadataRetriever()
        var w = 0; var h = 0; var dur = 0L; var mime = "video/mp4"
        try {
            r.setDataSource(appContext, uri)
            w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            mime = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE) ?: "video/mp4"
        } catch (_: Exception) {
        } finally {
            runCatching { r.release() }
        }
        return SpatialVideoStore.SpecialVideoTrackSummary(label, zoomRatio, w, h, dur, mime, 30)
    }

    private fun filterForTab(items: List<GalleryMediaItem>, tab: GalleryTab): List<GalleryMediaItem> =
        when (tab) {
            GalleryTab.ALL -> items
            GalleryTab.PHOTOS -> items.filter { !it.isVideo }
            GalleryTab.VIDEOS -> items.filter { it.isVideo }
            GalleryTab.SPECIAL -> items.filter { it.isVideo && it.isSpecialVideo }
        }

    private fun loadMediaItems(priorityUri: Uri?): List<GalleryMediaItem> {
        val out = mutableListOf<GalleryMediaItem>()
        out += queryCollection(
            collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            isVideo = false,
        )
        out += queryCollection(
            collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            isVideo = true,
        )
        // Ensure a freshly captured URI is present even before MediaStore indexes finishes.
        if (priorityUri != null && out.none { it.uri == priorityUri }) {
            probeSingleUri(priorityUri)?.let { out += it }
        }
        return groupCompanionSpecialVideos(out)
            .sortedByDescending { maxOf(it.dateAddedSec, it.dateModifiedSec) }
    }

    /**
     * Pairs old Hasselbled, Camera Pro, or external multi-lens companion videos (`_0_5x`, `_wide`,
     * `_4x`, `_3_5x`, `_tele`) onto their primary 1× video item and hides duplicate sidecars from
     * crowding the grid.
     */
    private fun groupCompanionSpecialVideos(items: List<GalleryMediaItem>): List<GalleryMediaItem> {
        val photos = items.filter { !it.isVideo }
        val videos = items.filter { it.isVideo }
        if (videos.isEmpty()) return items

        val grouped = videos.groupBy { video ->
            SpecialVideoCompanionMatcher.classify(video.relativePath, video.displayName).groupKey
        }
        val mergedVideos = mutableListOf<GalleryMediaItem>()
        for ((_, group) in grouped) {
            if (group.size == 1) {
                mergedVideos += group.first()
                continue
            }
            val classified = group.map { v ->
                v to SpecialVideoCompanionMatcher.classify(v.relativePath, v.displayName)
            }
            val mainEntry = classified.firstOrNull { it.second.role == SpecialVideoCompanionMatcher.LensRole.MAIN }
            val wideEntry = classified.firstOrNull { it.second.role == SpecialVideoCompanionMatcher.LensRole.ULTRA_WIDE }
            val teleEntry = classified.firstOrNull { it.second.role == SpecialVideoCompanionMatcher.LensRole.TELEPHOTO }
            if (mainEntry != null && (wideEntry != null || teleEntry != null)) {
                val trackCount = 1 + (if (wideEntry != null) 1 else 0) + (if (teleEntry != null) 1 else 0)
                mergedVideos += mainEntry.first.copy(
                    isSpecialVideo = true,
                    specialTrackCount = maxOf(mainEntry.first.specialTrackCount, trackCount),
                    companionWideUri = wideEntry?.first?.uri,
                    companionTeleUri = teleEntry?.first?.uri,
                )
            } else {
                mergedVideos += group
            }
        }
        return photos + mergedVideos
    }

    private fun queryCollection(collection: Uri, isVideo: Boolean): List<GalleryMediaItem> {
        val items = mutableListOf<GalleryMediaItem>()
        val projection = buildList {
            add(MediaStore.MediaColumns._ID)
            add(MediaStore.MediaColumns.DISPLAY_NAME)
            add(MediaStore.MediaColumns.MIME_TYPE)
            add(MediaStore.MediaColumns.DATE_ADDED)
            add(MediaStore.MediaColumns.DATE_MODIFIED)
            add(MediaStore.MediaColumns.SIZE)
            add(MediaStore.MediaColumns.WIDTH)
            add(MediaStore.MediaColumns.HEIGHT)
            if (isVideo) add(MediaStore.Video.VideoColumns.DURATION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(MediaStore.MediaColumns.RELATIVE_PATH)
                add(MediaStore.MediaColumns.IS_PENDING)
            }
        }.toTypedArray()

        val sortOrder = "${MediaStore.MediaColumns.DATE_ADDED} DESC"
        runCatching {
            appContext.contentResolver.query(collection, projection, null, null, sortOrder)?.use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
                val addedIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_ADDED)
                val modIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                val sizeIdx = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                val wIdx = cursor.getColumnIndex(MediaStore.MediaColumns.WIDTH)
                val hIdx = cursor.getColumnIndex(MediaStore.MediaColumns.HEIGHT)
                val durIdx = if (isVideo) cursor.getColumnIndex(MediaStore.Video.VideoColumns.DURATION) else -1
                val relIdx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                } else -1
                val pendingIdx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.MediaColumns.IS_PENDING)
                } else -1

                while (cursor.moveToNext() && items.size < 1000) {
                    if (pendingIdx >= 0 && cursor.getInt(pendingIdx) == 1) continue
                    val size = if (sizeIdx >= 0) cursor.getLong(sizeIdx) else 0L
                    if (size <= 0L) continue
                    val id = cursor.getLong(idIdx)
                    val contentUri = ContentUris.withAppendedId(collection, id)
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx).orEmpty() else "media_$id"
                    val relPath = if (relIdx >= 0) cursor.getString(relIdx).orEmpty() else ""
                    val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx).orEmpty()
                    else if (isVideo) "video/mp4" else "image/jpeg"
                    val dateAdded = if (addedIdx >= 0) cursor.getLong(addedIdx) else 0L
                    val dateMod = if (modIdx >= 0) cursor.getLong(modIdx) else dateAdded
                    val w = if (wIdx >= 0) cursor.getInt(wIdx) else 0
                    val h = if (hIdx >= 0) cursor.getInt(hIdx) else 0
                    val dur = if (durIdx >= 0) cursor.getLong(durIdx) else 0L
                    val isLikelySpecialName = isVideo && SpecialVideoCompanionMatcher.isLikelySpecialFilename(name)

                    items += GalleryMediaItem(
                        id = id,
                        uri = contentUri,
                        displayName = name,
                        mimeType = mime,
                        isVideo = isVideo,
                        dateAddedSec = dateAdded,
                        dateModifiedSec = dateMod,
                        sizeBytes = size,
                        width = w,
                        height = h,
                        durationMs = dur,
                        isSpecialVideo = isLikelySpecialName,
                        specialTrackCount = if (isLikelySpecialName) 2 else 0,
                        relativePath = relPath,
                    )
                }
            }
        }.onFailure {
            Log.w(TAG, "Query failed for $collection: ${it.message}")
        }
        return items
    }

    private fun probeSingleUri(uri: Uri): GalleryMediaItem? = runCatching {
        val type = appContext.contentResolver.getType(uri).orEmpty()
        val isVideo = type.startsWith("video/") || uri.toString().contains("video")
        val nowSec = System.currentTimeMillis() / 1000L
        GalleryMediaItem(
            id = uri.lastPathSegment?.toLongOrNull() ?: uri.hashCode().toLong(),
            uri = uri,
            displayName = uri.lastPathSegment ?: "capture",
            mimeType = type.ifBlank { if (isVideo) "video/mp4" else "image/jpeg" },
            isVideo = isVideo,
            dateAddedSec = nowSec,
            dateModifiedSec = nowSec,
            sizeBytes = 0L,
            width = 0,
            height = 0,
            isSpecialVideo = isVideo && SpatialVideoStore.hasSpecialVideoTracks(appContext, uri),
        )
    }.getOrNull()

    private fun probeVideoTrackCount(uri: Uri): Int {
        val extractor = MediaExtractor()
        return try {
            appContext.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                extractor.setDataSource(pfd.fileDescriptor)
                val map = SpatialVideoStore.resolveLensTrackMap(extractor)
                if (map != null) {
                    if (map.telephoto >= 0) 3 else 2
                } else {
                    (0 until extractor.trackCount).count { idx ->
                        extractor.getTrackFormat(idx).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
                    }
                }
            } ?: 0
        } catch (_: Exception) {
            0
        } finally {
            runCatching { extractor.release() }
        }
    }

    companion object {
        private const val TAG = "GalleryViewModel"
    }
}
