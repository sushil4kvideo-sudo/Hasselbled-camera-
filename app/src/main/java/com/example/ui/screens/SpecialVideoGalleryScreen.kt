package com.example.ui.screens

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.text.format.DateUtils
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import com.example.camera.SpecialVideoStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Locale

private data class GalleryMediaItem(
    val id: Long,
    val uri: Uri,
    val displayName: String,
    val dateAddedMs: Long,
    val sizeBytes: Long,
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val isVideo: Boolean
)

private sealed interface GalleryGridEntry {
    data class Header(val key: String, val title: String) : GalleryGridEntry
    data class Media(val item: GalleryMediaItem) : GalleryGridEntry
}

private fun buildGalleryGridEntries(
    context: Context,
    media: List<GalleryMediaItem>
): List<GalleryGridEntry> {
    if (media.isEmpty()) return emptyList()
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now(zone)
    return buildList {
        media.groupBy { Instant.ofEpochMilli(it.dateAddedMs).atZone(zone).toLocalDate() }
            .toSortedMap(compareByDescending { it })
            .forEach { (date, items) ->
                add(
                    GalleryGridEntry.Header(
                        key = "header_$date",
                        title = when (ChronoUnit.DAYS.between(date, today)) {
                            0L -> "Today"
                            1L -> "Yesterday"
                            else -> {
                                val target = date.atStartOfDay(zone)
                                val flags = if (date.year == today.year) {
                                    DateUtils.FORMAT_SHOW_DATE or
                                        DateUtils.FORMAT_SHOW_WEEKDAY or
                                        DateUtils.FORMAT_NO_YEAR
                                } else {
                                    DateUtils.FORMAT_SHOW_DATE or
                                        DateUtils.FORMAT_SHOW_WEEKDAY or
                                        DateUtils.FORMAT_SHOW_YEAR
                                }
                                DateUtils.formatDateTime(context, target.toInstant().toEpochMilli(), flags)
                            }
                        }
                    )
                )
                items.forEach { add(GalleryGridEntry.Media(it)) }
            }
    }
}

private data class SpecialVideoPlaybackFiles(
    val isSpecial: Boolean,
    val main: java.io.File?,
    val ultraWide: java.io.File?,
    val telephoto: java.io.File?
)

internal data class LensPlaybackHandoff(
    val targetPositionMs: Long,
    val shouldResume: Boolean
)

internal fun resolveLensPlaybackHandoff(
    sourcePositionMs: Long,
    sourceIsPlaying: Boolean,
    sourcePlayWhenReady: Boolean
): LensPlaybackHandoff = LensPlaybackHandoff(
    targetPositionMs = sourcePositionMs.coerceAtLeast(0L),
    shouldResume = sourceIsPlaying || sourcePlayWhenReady
)

@Composable
fun SpecialVideoGalleryScreen(onClose: () -> Unit) {
    val context = LocalContext.current
    var mediaItems by remember { mutableStateOf<List<GalleryMediaItem>>(emptyList()) }
    var selectedMedia by remember { mutableStateOf<GalleryMediaItem?>(null) }
    var loading by remember { mutableStateOf(true) }
    var hasMediaAccess by remember { mutableStateOf(hasGalleryMediaPermission(context)) }
    var reloadKey by remember { mutableStateOf(0) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        hasMediaAccess = result.values.any { it } || hasGalleryMediaPermission(context)
        reloadKey++
    }

    fun requestGalleryAccess() {
        val permissions = when {
            Build.VERSION.SDK_INT >= 34 -> arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
            )
            Build.VERSION.SDK_INT >= 33 -> arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO
            )
            else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        permissionLauncher.launch(permissions)
    }

    LaunchedEffect(reloadKey) {
        loading = true
        mediaItems = withContext(Dispatchers.IO) { queryGalleryMedia(context) }
        hasMediaAccess = hasGalleryMediaPermission(context)
        loading = false
    }

    Surface(modifier = Modifier.fillMaxSize(), color = Color(0xFF151515)) {
        val selected = selectedMedia
        if (selected != null) {
            if (selected.isVideo) {
                SpecialVideoDetailScreen(
                    item = selected,
                    onBack = { selectedMedia = null }
                )
            } else {
                GalleryImageDetailScreen(
                    item = selected,
                    onBack = { selectedMedia = null }
                )
            }
        } else {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 8.dp, end = 16.dp, top = 12.dp, bottom = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onClose) {
                        Icon(
                            Icons.Filled.ArrowBack,
                            contentDescription = "Close gallery",
                            tint = Color.White
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "Gallery",
                            color = Color.White,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            if (hasMediaAccess) "${mediaItems.size} items" else "Your captures",
                            color = Color(0xFF9CA3AA),
                            fontSize = 12.sp
                        )
                    }
                    TextButton(onClick = { reloadKey++ }) {
                        Text("Refresh", color = Color(0xFFFFC36C))
                    }
                }

                when {
                    loading -> {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text("Loading gallery…", color = Color(0xFFB7BBC1))
                        }
                    }
                    mediaItems.isEmpty() -> {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(28.dp),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Icon(
                                Icons.Filled.VideoLibrary,
                                contentDescription = null,
                                tint = Color(0xFFFFC36C),
                                modifier = Modifier.size(52.dp)
                            )
                            Spacer(Modifier.height(16.dp))
                            Text(
                                "No media found",
                                color = Color.White,
                                fontSize = 18.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                "Allow media access to browse photos and videos on this device.",
                                color = Color(0xFF9299A1),
                                fontSize = 12.sp,
                                lineHeight = 18.sp
                            )
                            Spacer(Modifier.height(16.dp))
                            Button(onClick = ::requestGalleryAccess) {
                                Text("Allow gallery access")
                            }
                        }
                    }
                    else -> {
                        val groupedEntries = remember(mediaItems) {
                            buildGalleryGridEntries(context, mediaItems)
                        }
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(4),
                            contentPadding = PaddingValues(
                                start = 2.dp,
                                end = 2.dp,
                                top = 2.dp,
                                bottom = 24.dp
                            ),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            groupedEntries.forEach { entry ->
                                when (entry) {
                                    is GalleryGridEntry.Header -> item(
                                        key = entry.key,
                                        span = { GridItemSpan(maxLineSpan) }
                                    ) {
                                        Text(
                                            entry.title,
                                            color = Color.White,
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(start = 6.dp, top = 12.dp, bottom = 4.dp)
                                        )
                                    }
                                    is GalleryGridEntry.Media -> item(
                                        key = "${if (entry.item.isVideo) "video" else "image"}_${entry.item.id}"
                                    ) {
                                        GalleryMediaTile(
                                            item = entry.item,
                                            onClick = { selectedMedia = entry.item }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GalleryMediaTile(
    item: GalleryMediaItem,
    onClick: () -> Unit
) {
    val context = LocalContext.current
    var thumbnail by remember(item.uri) { mutableStateOf<Bitmap?>(null) }
    var isSpecialVideo by remember(item.uri) { mutableStateOf(false) }

    LaunchedEffect(item.uri, item.isVideo) {
        thumbnail = withContext(Dispatchers.IO) {
            loadMediaThumbnail(context, item.uri, item.isVideo, Size(420, 560))
        }
        isSpecialVideo = item.isVideo && withContext(Dispatchers.IO) {
            SpecialVideoStore.isSpecialVideo(context, item.uri)
        }
    }

    DisposableEffect(item.uri) {
        onDispose {
            thumbnail?.let { bitmap ->
                if (!bitmap.isRecycled) bitmap.recycle()
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(0.76f)
            .background(Color(0xFF171A1F))
            .clickable(onClick = onClick)
    ) {
        thumbnail?.let { bitmap ->
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = item.displayName,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        }

        if (isSpecialVideo) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(6.dp)
                    .clip(RoundedCornerShape(5.dp))
                    .background(Color(0xD92B8E68))
                    .padding(horizontal = 6.dp, vertical = 3.dp)
            ) {
                Text(
                    "SPECIAL",
                    color = Color.White,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        Box(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(5.dp)
                .clip(RoundedCornerShape(5.dp))
                .background(Color(0xB8000000))
                .padding(horizontal = 6.dp, vertical = 3.dp)
        ) {
            Text(
                if (item.isVideo) formatDuration(item.durationMs) else "PHOTO",
                color = Color.White,
                fontSize = 10.sp,
                fontWeight = FontWeight.Medium
            )
        }

        if (item.isVideo) {
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(30.dp)
                    .clip(CircleShape)
                    .background(Color(0x80000000)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    Icons.Filled.PlayArrow,
                    contentDescription = "Play video",
                    tint = Color.White,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

@Composable
private fun GalleryImageDetailScreen(
    item: GalleryMediaItem,
    onBack: () -> Unit
) {
    var scale by remember(item.uri) { mutableFloatStateOf(1f) }
    var offsetX by remember(item.uri) { mutableFloatStateOf(0f) }
    var offsetY by remember(item.uri) { mutableFloatStateOf(0f) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 8.dp, end = 16.dp, top = 12.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    Icons.Filled.ArrowBack,
                    contentDescription = "Back to gallery",
                    tint = Color.White
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    item.displayName,
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    "${item.width}×${item.height}",
                    color = Color(0xFF9CA3AA),
                    fontSize = 11.sp
                )
            }
            TextButton(onClick = {
                scale = 1f
                offsetX = 0f
                offsetY = 0f
            }) {
                Text("Reset", color = Color(0xFFFFC36C))
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(item.uri) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        scale = (scale * zoom).coerceIn(1f, 6f)
                        offsetX += pan.x
                        offsetY += pan.y
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            AsyncImage(
                model = item.uri,
                contentDescription = item.displayName,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = offsetX
                        translationY = offsetY
                    }
            )
        }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
private fun SpecialVideoDetailScreen(
    item: GalleryMediaItem,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    var playbackFiles by remember(item.uri) {
        mutableStateOf<SpecialVideoPlaybackFiles?>(null)
    }
    var restoreError by remember(item.uri) { mutableStateOf<String?>(null) }
    var activeLens by remember(item.uri) { mutableStateOf("1x") }

    val mainPlayer = remember(item.uri) {
        ExoPlayer.Builder(context).build().apply {
            repeatMode = Player.REPEAT_MODE_OFF
        }
    }
    val widePlayer = remember(item.uri) {
        ExoPlayer.Builder(context).build().apply {
            repeatMode = Player.REPEAT_MODE_OFF
            volume = 0f // The 1x primary track owns audio for every lens view.
        }
    }
    val telephotoPlayer = remember(item.uri) {
        ExoPlayer.Builder(context).build().apply {
            repeatMode = Player.REPEAT_MODE_OFF
            volume = 0f
        }
    }
    var isMainReady by remember(item.uri) { mutableStateOf(false) }
    var isWidePlayerReady by remember(item.uri) { mutableStateOf(false) }
    var isTelephotoPlayerReady by remember(item.uri) { mutableStateOf(false) }
    var isPlaying by remember(item.uri) { mutableStateOf(false) }
    var positionMs by remember(item.uri) { mutableFloatStateOf(0f) }
    var durationMs by remember(item.uri) {
        mutableFloatStateOf(item.durationMs.toFloat().coerceAtLeast(1f))
    }
    var isSeeking by remember(item.uri) { mutableStateOf(false) }

    LaunchedEffect(item.uri) {
        val files = withContext(Dispatchers.IO) {
            val special = SpecialVideoStore.isSpecialVideo(context, item.uri)
            if (!special) {
                SpecialVideoPlaybackFiles(false, null, null, null)
            } else {
                val main = SpecialVideoStore.restoreMainPlaybackFile(context, item.uri)
                val companions = SpecialVideoStore.restoreCompanionFiles(context, item.uri)
                SpecialVideoPlaybackFiles(
                    isSpecial = true,
                    main = main,
                    ultraWide = companions.ultraWide,
                    telephoto = companions.telephoto
                )
            }
        }
        playbackFiles = files
        if (files.isSpecial && files.ultraWide == null) {
            restoreError = "The ultra-wide track could not be restored. The main video is still playable."
        }
    }

    LaunchedEffect(playbackFiles, item.uri) {
        val files = playbackFiles
        isMainReady = false
        isWidePlayerReady = false
        isTelephotoPlayerReady = false
        val mainUri = files?.main
            ?.takeIf { it.isFile && it.length() > 0L }
            ?.let(Uri::fromFile) ?: item.uri

        mainPlayer.setMediaItem(MediaItem.fromUri(mainUri))
        mainPlayer.prepare()
        mainPlayer.playWhenReady = true

        val wideFile = files?.ultraWide?.takeIf { it.isFile && it.length() > 0L }
        if (files?.isSpecial == true && wideFile != null) {
            widePlayer.setMediaItem(MediaItem.fromUri(Uri.fromFile(wideFile)))
            widePlayer.prepare()
            // Leave the companion paused and muted until the user selects it. The lens handoff
            // waits for STATE_READY before moving the visible player, avoiding a black decoder
            // surface when a large 4K sidecar is still preparing.
            widePlayer.playWhenReady = false
        } else {
            widePlayer.stop()
            widePlayer.clearMediaItems()
        }

        val telephotoFile = files?.telephoto?.takeIf { it.isFile && it.length() > 0L }
        if (files?.isSpecial == true && telephotoFile != null) {
            telephotoPlayer.setMediaItem(MediaItem.fromUri(Uri.fromFile(telephotoFile)))
            telephotoPlayer.prepare()
            telephotoPlayer.playWhenReady = false
        } else {
            telephotoPlayer.stop()
            telephotoPlayer.clearMediaItems()
        }
    }

    DisposableEffect(mainPlayer, widePlayer, telephotoPlayer, activeLens) {
        val mainListener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
                when {
                    !playing || activeLens == "1x" -> {
                        widePlayer.pause()
                        telephotoPlayer.pause()
                    }
                    activeLens == "0.5x" && isWidePlayerReady -> {
                        widePlayer.seekTo(mainPlayer.currentPosition)
                        widePlayer.play()
                        telephotoPlayer.pause()
                    }
                    activeLens == "3.5x" && isTelephotoPlayerReady -> {
                        telephotoPlayer.seekTo(mainPlayer.currentPosition)
                        telephotoPlayer.play()
                        widePlayer.pause()
                    }
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                isMainReady = playbackState == Player.STATE_READY
                if (playbackState == Player.STATE_READY && mainPlayer.duration > 0L) {
                    durationMs = mainPlayer.duration.toFloat()
                }
                if (playbackState == Player.STATE_ENDED) {
                    widePlayer.pause()
                    telephotoPlayer.pause()
                    if (widePlayer.mediaItemCount > 0) widePlayer.seekTo(0L)
                    if (telephotoPlayer.mediaItemCount > 0) telephotoPlayer.seekTo(0L)
                }
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                isMainReady = false
                restoreError = "The 1x Special Video track could not be decoded: ${error.errorCodeName}"
            }
        }
        val wideListener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                isWidePlayerReady = playbackState == Player.STATE_READY
                if (playbackState == Player.STATE_READY && mainPlayer.isPlaying && activeLens == "0.5x") {
                    widePlayer.seekTo(mainPlayer.currentPosition)
                    widePlayer.play()
                }
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                isWidePlayerReady = false
                restoreError = "The 0.5x companion track could not be decoded: ${error.errorCodeName}"
                if (activeLens == "0.5x") activeLens = "1x"
            }
        }
        val telephotoListener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                isTelephotoPlayerReady = playbackState == Player.STATE_READY
                if (playbackState == Player.STATE_READY && mainPlayer.isPlaying && activeLens == "3.5x") {
                    telephotoPlayer.seekTo(mainPlayer.currentPosition)
                    telephotoPlayer.play()
                }
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                isTelephotoPlayerReady = false
                restoreError = "The 3.5x companion track could not be decoded: ${error.errorCodeName}"
                if (activeLens == "3.5x") activeLens = "1x"
            }
        }
        mainPlayer.addListener(mainListener)
        widePlayer.addListener(wideListener)
        telephotoPlayer.addListener(telephotoListener)
        onDispose {
            mainPlayer.removeListener(mainListener)
            widePlayer.removeListener(wideListener)
            telephotoPlayer.removeListener(telephotoListener)
            mainPlayer.release()
            widePlayer.release()
            telephotoPlayer.release()
        }
    }

    var previousLens by remember(item.uri) { mutableStateOf("1x") }

    LaunchedEffect(activeLens, playbackFiles) {
        val fromLens = previousLens
        previousLens = activeLens
        // The initial 1x player is already configured to autoplay. Only hand off when
        // the user actually changes lenses; do not let the initial effect reset playWhenReady.
        if (fromLens == activeLens) return@LaunchedEffect

        fun playerForLens(lens: String): ExoPlayer = when (lens) {
            "0.5x" -> widePlayer
            "3.5x" -> telephotoPlayer
            else -> mainPlayer
        }
        val targetPlayer = playerForLens(activeLens)
        val targetReady = when (activeLens) {
            "0.5x" -> isWidePlayerReady
            "3.5x" -> isTelephotoPlayerReady
            else -> isMainReady
        }
        val targetFileExists = when (activeLens) {
            "0.5x" -> playbackFiles?.ultraWide?.isFile == true
            "3.5x" -> playbackFiles?.telephoto?.isFile == true
            else -> true
        }
        if (!targetReady || !targetFileExists) {
            restoreError = "${activeLens} track is not ready yet. The current lens remains selected."
            activeLens = fromLens
            return@LaunchedEffect
        }
        if (activeLens == "1x") {
            widePlayer.pause()
            telephotoPlayer.pause()
            return@LaunchedEffect
        }
        // Keep 1x as the master clock/audio track. Each companion is muted and follows
        // the exact primary position; switching among 0.5x/1x/3.5x never resets playback.
        val shouldResume = mainPlayer.isPlaying || mainPlayer.playWhenReady
        targetPlayer.seekTo(mainPlayer.currentPosition.coerceAtLeast(0L))
        targetPlayer.playWhenReady = shouldResume
        if (shouldResume) targetPlayer.play()
        if (activeLens == "0.5x") telephotoPlayer.pause() else widePlayer.pause()
    }

    val displayedPlayer = when (activeLens) {
        "0.5x" -> widePlayer
        "3.5x" -> telephotoPlayer
        else -> mainPlayer
    }
    LaunchedEffect(displayedPlayer, durationMs) {
        while (isActive) {
            if (!isSeeking) {
                positionMs = displayedPlayer.currentPosition.coerceAtLeast(0L).toFloat()
                val actualDuration = displayedPlayer.duration
                if (actualDuration > 0L) durationMs = actualDuration.toFloat()
                isPlaying = displayedPlayer.isPlaying
            }
            delay(200L)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF08090B))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 8.dp, end = 16.dp, top = 12.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    Icons.Filled.ArrowBack,
                    contentDescription = "Back to gallery",
                    tint = Color.White
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    item.displayName,
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    if (playbackFiles?.isSpecial == true) "Special Video · multi-lens" else "Video",
                    color = Color(0xFF9CA3AA),
                    fontSize = 11.sp
                )
            }
            if (playbackFiles?.isSpecial == true) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(7.dp))
                        .background(Color(0x332E9B70))
                        .padding(horizontal = 8.dp, vertical = 5.dp)
                ) {
                    Text(
                        "SPECIAL",
                        color = Color(0xFF73D4A8),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(Color.Black),
            contentAlignment = Alignment.Center
        ) {
            AndroidView(
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        useController = false
                        controllerAutoShow = false
                        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                        setShutterBackgroundColor(android.graphics.Color.BLACK)
                        setBackgroundColor(android.graphics.Color.BLACK)
                        player = displayedPlayer
                    }
                },
                update = { it.player = displayedPlayer },
                modifier = Modifier.fillMaxSize()
            )
            if (playbackFiles == null) {
                Text("Preparing video…", color = Color.White.copy(alpha = 0.8f))
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (playbackFiles?.isSpecial == true) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    LensPlaybackButton(
                        label = "0.5x",
                        selected = activeLens == "0.5x",
                        enabled = isWidePlayerReady,
                        onClick = { activeLens = "0.5x" }
                    )
                    LensPlaybackButton(
                        label = "1x",
                        selected = activeLens == "1x",
                        onClick = { activeLens = "1x" }
                    )
                    LensPlaybackButton(
                        label = "3.5x",
                        selected = activeLens == "3.5x",
                        enabled = isTelephotoPlayerReady,
                        onClick = { activeLens = "3.5x" }
                    )
                }
                val waitingForAlternateTrack =
                    (playbackFiles?.ultraWide != null && !isWidePlayerReady) ||
                        (playbackFiles?.telephoto != null && !isTelephotoPlayerReady)
                if (waitingForAlternateTrack) {
                    Text(
                        "Preparing alternate lens tracks…",
                        color = Color(0xFF9CA3AA),
                        fontSize = 10.sp,
                        modifier = Modifier.align(Alignment.CenterHorizontally)
                    )
                } else if (playbackFiles?.ultraWide == null || playbackFiles?.telephoto == null) {
                    val unavailable = buildList {
                        if (playbackFiles?.ultraWide == null) add("0.5x")
                        if (playbackFiles?.telephoto == null) add("3.5x")
                    }
                    Text(
                        "${unavailable.joinToString(" / ")} track not recorded in this clip",
                        color = Color(0xFF9CA3AA),
                        fontSize = 10.sp,
                        modifier = Modifier.align(Alignment.CenterHorizontally)
                    )
                }
            }

            Slider(
                value = positionMs.coerceIn(0f, durationMs.coerceAtLeast(1f)),
                onValueChange = {
                    isSeeking = true
                    positionMs = it
                },
                onValueChangeFinished = {
                    displayedPlayer.seekTo(positionMs.toLong())
                    mainPlayer.seekTo(positionMs.toLong())
                    if (playbackFiles?.ultraWide?.isFile == true) widePlayer.seekTo(positionMs.toLong())
                    if (playbackFiles?.telephoto?.isFile == true) telephotoPlayer.seekTo(positionMs.toLong())
                    isSeeking = false
                },
                valueRange = 0f..durationMs.coerceAtLeast(1f)
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    formatDuration(positionMs.toLong()),
                    color = Color(0xFFB7BBC1),
                    fontSize = 11.sp
                )
                IconButton(
                    onClick = {
                        val next = !(mainPlayer.isPlaying || mainPlayer.playWhenReady)
                        mainPlayer.playWhenReady = next
                        if (next) {
                            when (activeLens) {
                                "0.5x" -> {
                                    widePlayer.seekTo(mainPlayer.currentPosition)
                                    widePlayer.playWhenReady = true
                                    telephotoPlayer.pause()
                                }
                                "3.5x" -> {
                                    telephotoPlayer.seekTo(mainPlayer.currentPosition)
                                    telephotoPlayer.playWhenReady = true
                                    widePlayer.pause()
                                }
                                else -> {
                                    widePlayer.pause()
                                    telephotoPlayer.pause()
                                }
                            }
                        } else {
                            widePlayer.pause()
                            telephotoPlayer.pause()
                        }
                    },
                    modifier = Modifier.size(48.dp)
                ) {
                    Icon(
                        if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        contentDescription = if (isPlaying) "Pause" else "Play",
                        tint = Color.White,
                        modifier = Modifier.size(31.dp)
                    )
                }
                Text(
                    "${item.width}×${item.height}",
                    color = Color(0xFFB7BBC1),
                    fontSize = 11.sp
                )
            }
            restoreError?.let {
                Text(it, color = Color(0xFFFFC36C), fontSize = 11.sp)
            }
        }
    }
}

@Composable
private fun LensPlaybackButton(
    label: String,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = CircleShape,
        color = when {
            !enabled -> Color(0xFF1B1F24)
            selected -> Color(0xFFFFC36C)
            else -> Color(0xFF252A30)
        },
        contentColor = if (selected) Color(0xFF17191D) else Color.White.copy(alpha = if (enabled) 1f else 0.38f)
    ) {
        Text(
            label,
            modifier = Modifier.padding(horizontal = 23.dp, vertical = 9.dp),
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

private fun hasGalleryMediaPermission(context: Context): Boolean {
    val permissions = when {
        Build.VERSION.SDK_INT >= 34 -> listOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
        )
        Build.VERSION.SDK_INT >= 33 -> listOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO
        )
        else -> listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }
    return permissions.any {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }
}

private fun queryGalleryMedia(context: Context): List<GalleryMediaItem> {
    return (queryVideoItems(context) + queryImageItems(context))
        .sortedByDescending { it.dateAddedMs }
        .take(200)
}

private fun queryVideoItems(context: Context): List<GalleryMediaItem> {
    val collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
    val projection = arrayOf(
        MediaStore.Video.Media._ID,
        MediaStore.Video.Media.DISPLAY_NAME,
        MediaStore.Video.Media.DATE_ADDED,
        MediaStore.Video.Media.SIZE,
        MediaStore.Video.Media.DURATION,
        MediaStore.Video.Media.WIDTH,
        MediaStore.Video.Media.HEIGHT
    )
    val items = mutableListOf<GalleryMediaItem>()
    runCatching {
        context.contentResolver.query(
            collection,
            projection,
            null,
            null,
            "${MediaStore.Video.Media.DATE_ADDED} DESC"
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
            val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_ADDED)
            val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
            val durationCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
            val widthCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.WIDTH)
            val heightCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.HEIGHT)
            while (cursor.moveToNext() && items.size < 120) {
                val id = cursor.getLong(idCol)
                items += GalleryMediaItem(
                    id = id,
                    uri = ContentUris.withAppendedId(collection, id),
                    displayName = cursor.getString(nameCol) ?: "Video",
                    dateAddedMs = cursor.getLong(dateCol) * 1_000L,
                    sizeBytes = cursor.getLong(sizeCol),
                    durationMs = cursor.getLong(durationCol),
                    width = cursor.getInt(widthCol),
                    height = cursor.getInt(heightCol),
                    isVideo = true
                )
            }
        }
    }.onFailure {
        android.util.Log.e("SpecialVideoGallery", "Unable to query MediaStore videos", it)
    }
    return items
}

private fun queryImageItems(context: Context): List<GalleryMediaItem> {
    val collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
    val projection = arrayOf(
        MediaStore.Images.Media._ID,
        MediaStore.Images.Media.DISPLAY_NAME,
        MediaStore.Images.Media.DATE_ADDED,
        MediaStore.Images.Media.SIZE,
        MediaStore.Images.Media.WIDTH,
        MediaStore.Images.Media.HEIGHT
    )
    val items = mutableListOf<GalleryMediaItem>()
    runCatching {
        context.contentResolver.query(
            collection,
            projection,
            null,
            null,
            "${MediaStore.Images.Media.DATE_ADDED} DESC"
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
            val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
            val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)
            val widthCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.WIDTH)
            val heightCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.HEIGHT)
            while (cursor.moveToNext() && items.size < 120) {
                val id = cursor.getLong(idCol)
                items += GalleryMediaItem(
                    id = id,
                    uri = ContentUris.withAppendedId(collection, id),
                    displayName = cursor.getString(nameCol) ?: "Photo",
                    dateAddedMs = cursor.getLong(dateCol) * 1_000L,
                    sizeBytes = cursor.getLong(sizeCol),
                    durationMs = 0L,
                    width = cursor.getInt(widthCol),
                    height = cursor.getInt(heightCol),
                    isVideo = false
                )
            }
        }
    }.onFailure {
        android.util.Log.e("SpecialVideoGallery", "Unable to query MediaStore images", it)
    }
    return items
}

private fun loadMediaThumbnail(
    context: Context,
    uri: Uri,
    isVideo: Boolean,
    size: Size
): Bitmap? = runCatching {
    if (Build.VERSION.SDK_INT >= 29) {
        return@runCatching context.contentResolver.loadThumbnail(uri, size, null)
    }
    if (isVideo) {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        } finally {
            retriever.release()
        }
    } else {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, bounds)
        }
        val sample = maxOf(
            1,
            maxOf(
                bounds.outWidth / size.width.coerceAtLeast(1),
                bounds.outHeight / size.height.coerceAtLeast(1)
            )
        )
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, options)
        }
    }
}.getOrNull()

private fun formatDuration(durationMs: Long): String {
    val totalSeconds = (durationMs / 1_000L).coerceAtLeast(0L)
    val hours = totalSeconds / 3_600L
    val minutes = (totalSeconds % 3_600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0L) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }
}
