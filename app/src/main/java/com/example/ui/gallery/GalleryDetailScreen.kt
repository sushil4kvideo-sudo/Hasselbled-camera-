package com.example.ui.gallery

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.LayoutInflater
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Forward5
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay5
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import com.example.R
import androidx.compose.ui.draw.clipToBounds
import com.example.camera.SpatialVideoStore
import com.example.ui.components.HasselbladGalleryZoomBar
import com.example.ui.theme.AccentOrange
import com.example.ui.theme.InterFontFamily
import com.example.ui.theme.PrimaryWhite
import com.example.ui.theme.SubtleWhite
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Full-screen Gallery Detail viewer matching Camera Pro:
 * - Horizontal swipe pager across photos, normal videos, and Special Videos
 * - Pinch/double-tap zoom on photos
 * - Real Media3 ExoPlayer video playback with Play/Pause, ±5s skip, scrubbable seekbar,
 *   Mute/Unmute, and Playback Speed toggle
 * - Seamless Special Video multi-lens angle switcher (0.5× / 1× / 3.5×) backed by
 *   SpatialVideoStore track extraction & synchronized timestamp handoff
 * - Info bottom sheet displaying video resolution, FPS, bitrate, codec, and Special Video tracks
 * - Share sheet supporting single-angle or all-lenses Special Video sharing via FileProvider
 */
@kotlin.OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GalleryDetailScreen(
    items: List<GalleryMediaItem>,
    initialIndex: Int,
    viewModel: GalleryViewModel,
    onBack: () -> Unit,
    onRequestDelete: (GalleryMediaItem) -> Unit,
) {
    val context = LocalContext.current
    val pagerState = rememberPagerState(
        initialPage = initialIndex.coerceIn(0, (items.size - 1).coerceAtLeast(0)),
        pageCount = { items.size },
    )
    var chromeVisible by remember { mutableStateOf(true) }
    var showInfoSheet by remember { mutableStateOf(false) }
    var showSpecialShareSheet by remember { mutableStateOf(false) }
    var activeSpatialZoom by remember { mutableFloatStateOf(1f) }
    var hasWideTrack by remember { mutableStateOf(false) }
    var hasTeleTrack by remember { mutableStateOf(false) }
    var currentMeta by remember { mutableStateOf<GalleryVideoMetadata?>(null) }

    val currentItem = items.getOrNull(pagerState.currentPage)
    val isCurrentSpecial = currentItem?.isVideo == true && (hasWideTrack || hasTeleTrack || currentItem.isSpecialVideo)

    // Reset lens selection & load fresh metadata on page change
    LaunchedEffect(currentItem?.stableKey) {
        activeSpatialZoom = 1f
        hasWideTrack = false
        hasTeleTrack = false
        currentMeta = if (currentItem?.isVideo == true) {
            viewModel.loadVideoMetadata(currentItem)
        } else null
    }

    BackHandler {
        when {
            showInfoSheet -> showInfoSheet = false
            showSpecialShareSheet -> showSpecialShareSheet = false
            else -> onBack()
        }
    }

    fun shareSingleLens(item: GalleryMediaItem, lensZoom: Float) {
        runCatching {
            val companionUri: Uri? = when {
                lensZoom < 0.9f -> item.companionWideUri
                lensZoom >= 3.0f -> item.companionTeleUri
                else -> null
            }
            val file: File? = if (companionUri == null) when {
                lensZoom < 0.9f -> SpatialVideoStore.ultraWideFile(context, item.uri).takeIf { it.isFile && it.length() > 0L }
                lensZoom >= 3.0f -> SpatialVideoStore.telephotoFile(context, item.uri).takeIf { it.isFile && it.length() > 0L }
                else -> null
            } else null
            val uri: Uri = companionUri ?: if (file != null) {
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            } else item.uri
            val label = when {
                lensZoom < 0.9f -> "0.5× ultra-wide"
                lensZoom >= 3.0f -> "3.5× telephoto"
                else -> "1× main"
            }
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "video/mp4"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, "Share $label video"))
        }.onFailure {
            Toast.makeText(context, "Unable to share video", Toast.LENGTH_SHORT).show()
        }
    }

    fun shareAllLenses(item: GalleryMediaItem) {
        runCatching {
            val authority = "${context.packageName}.fileprovider"
            val uris = arrayListOf<Uri>()
            val mainCache = SpatialVideoStore.mainPlaybackFile(context, item.uri).takeIf { it.isFile && it.length() > 0L }
            uris += if (mainCache != null) FileProvider.getUriForFile(context, authority, mainCache) else item.uri
            when {
                item.companionWideUri != null -> uris += item.companionWideUri
                else -> SpatialVideoStore.ultraWideFile(context, item.uri).takeIf { it.isFile && it.length() > 0L }?.let {
                    uris += FileProvider.getUriForFile(context, authority, it)
                }
            }
            when {
                item.companionTeleUri != null -> uris += item.companionTeleUri
                else -> SpatialVideoStore.telephotoFile(context, item.uri).takeIf { it.isFile && it.length() > 0L }?.let {
                    uris += FileProvider.getUriForFile(context, authority, it)
                }
            }
            val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "video/mp4"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, "Share all Special Video lenses"))
        }.onFailure {
            Toast.makeText(context, "Unable to share Special Video files", Toast.LENGTH_SHORT).show()
        }
    }

    Surface(
        modifier = Modifier
            .fillMaxSize()
            .testTag("gallery_detail_screen"),
        color = Color.Black,
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize(),
            ) { page ->
                val item = items[page]
                val isActive = page == pagerState.currentPage
                if (item.isVideo) {
                    GalleryVideoPlayerPage(
                        item = item,
                        isActive = isActive,
                        controlsVisible = chromeVisible,
                        activeLensZoom = if (isActive) activeSpatialZoom else 1f,
                        onLensZoomSelected = { ratio -> if (isActive) activeSpatialZoom = ratio },
                        onTrackAvailability = { wide, tele ->
                            if (isActive) {
                                hasWideTrack = wide
                                hasTeleTrack = tele
                            }
                        },
                        onToggleChrome = { chromeVisible = !chromeVisible },
                    )
                } else {
                    ZoomablePhotoPage(
                        item = item,
                        onTap = { chromeVisible = !chromeVisible },
                    )
                }
            }

            // Top bar
            AnimatedVisibility(
                visible = chromeVisible,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.align(Alignment.TopCenter),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            Brush.verticalGradient(
                                listOf(Color.Black.copy(alpha = 0.72f), Color.Transparent)
                            )
                        )
                        .statusBarsPadding()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.testTag("gallery_detail_back"),
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = PrimaryWhite)
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = currentItem?.displayName.orEmpty(),
                            fontFamily = InterFontFamily,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 14.sp,
                            color = PrimaryWhite,
                            maxLines = 1,
                        )
                        if (isCurrentSpecial) {
                            Text(
                                text = buildString {
                                    append("Special Video · ")
                                    val count = 1 + (if (hasWideTrack) 1 else 0) + (if (hasTeleTrack) 1 else 0)
                                    append("$count ${if (count == 1) "track" else "lenses"}")
                                },
                                fontFamily = InterFontFamily,
                                fontSize = 11.sp,
                                color = AccentOrange,
                            )
                        } else if (currentItem != null) {
                            Text(
                                text = "${pagerState.currentPage + 1} / ${items.size}",
                                fontFamily = InterFontFamily,
                                fontSize = 11.sp,
                                color = SubtleWhite,
                            )
                        }
                    }
                    IconButton(
                        onClick = { showInfoSheet = true },
                        modifier = Modifier.testTag("gallery_detail_info"),
                    ) {
                        Icon(Icons.Filled.Info, contentDescription = "Media info", tint = PrimaryWhite)
                    }
                    IconButton(
                        onClick = {
                            val item = currentItem ?: return@IconButton
                            if (item.isVideo && (hasWideTrack || hasTeleTrack)) {
                                showSpecialShareSheet = true
                            } else {
                                runCatching {
                                    val share = Intent(Intent.ACTION_SEND).apply {
                                        type = if (item.isVideo) "video/*" else "image/*"
                                        putExtra(Intent.EXTRA_STREAM, item.uri)
                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    }
                                    context.startActivity(Intent.createChooser(share, "Share"))
                                }
                            }
                        },
                        modifier = Modifier.testTag("gallery_detail_share"),
                    ) {
                        Icon(Icons.Filled.Share, contentDescription = "Share", tint = PrimaryWhite)
                    }
                    IconButton(
                        onClick = { currentItem?.let(onRequestDelete) },
                        modifier = Modifier.testTag("gallery_detail_delete"),
                    ) {
                        Icon(Icons.Filled.Delete, contentDescription = "Delete", tint = Color(0xFFFF7A7A))
                    }
                }
            }
        }
    }

    // Info bottom sheet
    if (showInfoSheet && currentItem != null) {
        val dateText = remember(currentItem.dateAddedSec, currentItem.dateModifiedSec) {
            val ms = (if (currentItem.dateAddedSec > 0L) currentItem.dateAddedSec else currentItem.dateModifiedSec) * 1000L
            SimpleDateFormat("MMM d, yyyy · h:mm a", Locale.getDefault()).format(Date(ms))
        }
        ModalBottomSheet(
            onDismissRequest = { showInfoSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = Color(0xFF141417),
            contentColor = PrimaryWhite,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 8.dp)
                    .navigationBarsPadding(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "Media details",
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 18.sp,
                    color = PrimaryWhite,
                )
                DetailInfoRow("File", currentItem.displayName)
                DetailInfoRow("Date", dateText)
                DetailInfoRow("Size", currentItem.formattedSize())
                DetailInfoRow("Format", currentMeta?.mimeType?.ifBlank { currentItem.mimeType } ?: currentItem.mimeType)
                if (currentItem.isVideo) {
                    val m = currentMeta
                    val res = if (m != null && m.width > 0 && m.height > 0) "${m.width} × ${m.height}" else currentItem.formattedResolution()
                    DetailInfoRow("Resolution", res)
                    DetailInfoRow("Duration", formatDurationMs(m?.durationMs?.takeIf { it > 0L } ?: currentItem.durationMs))
                    if (m != null && m.fps > 0) DetailInfoRow("Frame rate", "${m.fps} fps")
                    if (m != null && m.bitrateBps > 0L) {
                        DetailInfoRow("Bitrate", String.format(Locale.US, "%.1f Mbps", m.bitrateBps / 1_000_000.0))
                    }
                    DetailInfoRow("Audio", if (m?.hasAudio == true) "AAC / Included" else "None")
                    if (m != null && m.rotationDegrees != 0) DetailInfoRow("Rotation", "${m.rotationDegrees}°")
                    if (m != null && m.specialTracks.isNotEmpty()) {
                        HorizontalDivider(color = Color.White.copy(alpha = 0.12f), modifier = Modifier.padding(vertical = 4.dp))
                        Text(
                            text = "Special Video tracks",
                            fontFamily = InterFontFamily,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 14.sp,
                            color = AccentOrange,
                        )
                        m.specialTracks.forEach { tr ->
                            DetailInfoRow(
                                label = tr.label,
                                value = "${tr.width}×${tr.height} · ${tr.fps}fps · ${formatDurationMs(tr.durationMs)}",
                            )
                        }
                    }
                } else {
                    DetailInfoRow("Dimensions", currentItem.formattedResolution())
                }
                Spacer(Modifier.height(12.dp))
            }
        }
    }

    // Special Video Share Sheet (matches Camera Pro)
    if (showSpecialShareSheet && currentItem != null) {
        ModalBottomSheet(
            onDismissRequest = { showSpecialShareSheet = false },
            containerColor = Color(0xFF141417),
            contentColor = PrimaryWhite,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 12.dp)
                    .navigationBarsPadding(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "Share Special Video",
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 19.sp,
                    color = PrimaryWhite,
                )
                Text(
                    text = "Share the active lens angle or export all recorded camera angles together.",
                    fontFamily = InterFontFamily,
                    fontSize = 13.sp,
                    color = SubtleWhite,
                )
                Spacer(Modifier.height(4.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color.White.copy(alpha = 0.08f))
                        .clickable {
                            showSpecialShareSheet = false
                            shareSingleLens(currentItem, activeSpatialZoom)
                        }
                        .padding(16.dp),
                ) {
                    Column {
                        Text("Active lens video", fontWeight = FontWeight.SemiBold, color = PrimaryWhite, fontSize = 15.sp)
                        val desc = when {
                            activeSpatialZoom < 0.9f -> "Share the 0.5× ultra-wide recording"
                            activeSpatialZoom >= 3.0f -> "Share the 3.5× telephoto recording"
                            else -> "Share the 1× main camera recording"
                        }
                        Text(desc, color = SubtleWhite, fontSize = 12.sp)
                    }
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(AccentOrange.copy(alpha = 0.16f))
                        .border(1.dp, AccentOrange.copy(alpha = 0.5f), RoundedCornerShape(14.dp))
                        .clickable {
                            showSpecialShareSheet = false
                            shareAllLenses(currentItem)
                        }
                        .padding(16.dp),
                ) {
                    Column {
                        Text("All lenses", fontWeight = FontWeight.SemiBold, color = AccentOrange, fontSize = 15.sp)
                        Text("Share every recorded Special Video track together", color = SubtleWhite, fontSize = 12.sp)
                    }
                }
                Spacer(Modifier.height(10.dp))
            }
        }
    }
}

@Composable
private fun ZoomablePhotoPage(
    item: GalleryMediaItem,
    onTap: () -> Unit,
) {
    var scale by remember(item.stableKey) { mutableFloatStateOf(1f) }
    var offsetX by remember(item.stableKey) { mutableFloatStateOf(0f) }
    var offsetY by remember(item.stableKey) { mutableFloatStateOf(0f) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(item.stableKey) {
                detectTapGestures(
                    onTap = { onTap() },
                    onDoubleTap = {
                        if (scale > 1.2f) {
                            scale = 1f; offsetX = 0f; offsetY = 0f
                        } else {
                            scale = 2.5f
                        }
                    },
                )
            }
            .pointerInput(item.stableKey) {
                detectTransformGestures { _, pan, zoom, _ ->
                    val newScale = (scale * zoom).coerceIn(1f, 5f)
                    scale = newScale
                    if (newScale > 1.01f) {
                        offsetX += pan.x
                        offsetY += pan.y
                    } else {
                        offsetX = 0f; offsetY = 0f
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        AsyncImage(
            model = item.uri,
            contentDescription = item.displayName,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer(
                    scaleX = scale,
                    scaleY = scale,
                    translationX = offsetX,
                    translationY = offsetY,
                ),
        )
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun rememberGalleryPlayerView(context: Context): PlayerView {
    return remember(context) {
        (LayoutInflater.from(context).inflate(R.layout.view_gallery_video_player, null) as PlayerView).apply {
            useController = false
            controllerAutoShow = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            setKeepContentOnPlayerReset(true)
            setShutterBackgroundColor(android.graphics.Color.TRANSPARENT)
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
            findViewById<android.view.View>(androidx.media3.ui.R.id.exo_shutter)?.visibility = android.view.View.GONE
            isClickable = false
        }
    }
}

private suspend fun awaitVideoSeekFrame(
    player: ExoPlayer,
    targetPositionMs: Long,
    timeoutMs: Long = 1_500L,
): Boolean {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        if (player.playbackState == Player.STATE_IDLE || player.playerError != null) {
            return false
        }
        val positionDelta = kotlin.math.abs(player.currentPosition - targetPositionMs)
        if (player.playbackState == Player.STATE_READY && positionDelta <= 100L) {
            delay(40L)
            return player.playbackState == Player.STATE_READY &&
                kotlin.math.abs(player.currentPosition - targetPositionMs) <= 160L
        }
        delay(16L)
    }
    return player.playbackState == Player.STATE_READY &&
        kotlin.math.abs(player.currentPosition - targetPositionMs) <= 160L
}

private suspend fun alignCompanionToPrimary(
    primary: ExoPlayer,
    companion: ExoPlayer,
): Boolean {
    var targetPosition = primary.currentPosition.coerceAtLeast(0L)
    if (kotlin.math.abs(companion.currentPosition - targetPosition) > 80L) {
        companion.seekTo(targetPosition)
    }
    if (!awaitVideoSeekFrame(companion, targetPosition)) return false
    targetPosition = primary.currentPosition.coerceAtLeast(0L)
    if (kotlin.math.abs(companion.currentPosition - targetPosition) > 80L) {
        companion.seekTo(targetPosition)
        if (!awaitVideoSeekFrame(companion, targetPosition)) return false
    }
    return true
}

@OptIn(UnstableApi::class)
@Composable
private fun GalleryVideoPlayerPage(
    item: GalleryMediaItem,
    isActive: Boolean,
    controlsVisible: Boolean,
    activeLensZoom: Float,
    onLensZoomSelected: (Float) -> Unit,
    onTrackAvailability: (hasWide: Boolean, hasTele: Boolean) -> Unit,
    onToggleChrome: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle

    var isExtractingTracks by remember(item.stableKey, isActive) { mutableStateOf(false) }
    var isMainPlaybackReady by remember(item.stableKey, isActive) { mutableStateOf(false) }
    var mainUri by remember(item.stableKey) { mutableStateOf(item.uri) }
    var wideUri by remember(item.stableKey) { mutableStateOf(item.companionWideUri) }
    var teleUri by remember(item.stableKey) { mutableStateOf(item.companionTeleUri) }
    var playbackError by remember(item.stableKey) { mutableStateOf<String?>(null) }

    var isPlaying by remember(item.stableKey) { mutableStateOf(false) }
    var isMuted by remember(item.stableKey) { mutableStateOf(false) }
    var playbackSpeed by remember(item.stableKey) { mutableFloatStateOf(1f) }
    var currentPosMs by remember(item.stableKey) { mutableLongStateOf(0L) }
    var durationMs by remember(item.stableKey) { mutableLongStateOf(item.durationMs) }
    var isScrubbing by remember(item.stableKey) { mutableStateOf(false) }
    var scrubValueMs by remember(item.stableKey) { mutableFloatStateOf(0f) }

    var hasWideTrack by remember(item.stableKey) { mutableStateOf(item.companionWideUri != null) }
    var hasTeleTrack by remember(item.stableKey) { mutableStateOf(item.companionTeleUri != null) }
    var isWidePlayerReady by remember(item.stableKey, isActive) { mutableStateOf(false) }
    var isTelePlayerReady by remember(item.stableKey, isActive) { mutableStateOf(false) }
    var isWideFeedSynced by remember(item.stableKey, isActive) { mutableStateOf(false) }
    var isTeleFeedSynced by remember(item.stableKey, isActive) { mutableStateOf(false) }
    var isCompanionPrewarmComplete by remember(item.stableKey, isActive) { mutableStateOf(false) }
    var wideAspect by remember(item.stableKey) { mutableFloatStateOf(0f) }
    var teleAspect by remember(item.stableKey) { mutableFloatStateOf(0f) }
    var mainAspect by remember(item.stableKey) { mutableFloatStateOf(0f) }
    var hasRenderedPrimaryFrame by remember(item.stableKey, isActive) { mutableStateOf(false) }
    var hasRetriedOriginalMain by remember(item.stableKey, isActive) { mutableStateOf(false) }

    val latestMainUri by androidx.compose.runtime.rememberUpdatedState(mainUri)
    val shouldAllocateCompanions = isActive &&
        (item.isSpecialVideo || item.companionWideUri != null || item.companionTeleUri != null || hasWideTrack || hasTeleTrack)

    val mainPlayer = remember(item.stableKey, isActive) {
        if (!isActive) return@remember null
        ExoPlayer.Builder(context).build().apply {
            repeatMode = Player.REPEAT_MODE_OFF
            addListener(object : Player.Listener {
                override fun onIsPlayingChanged(playing: Boolean) {
                    isPlaying = playing
                }

                override fun onRenderedFirstFrame() {
                    hasRenderedPrimaryFrame = true
                }

                override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                    if (videoSize.width > 0 && videoSize.height > 0) {
                        val ratio = (videoSize.width * videoSize.pixelWidthHeightRatio) / videoSize.height.toFloat()
                        if (ratio.isFinite() && ratio > 0f) mainAspect = ratio
                    }
                }

                override fun onPlaybackStateChanged(state: Int) {
                    if (state == Player.STATE_READY && duration > 0L) {
                        durationMs = duration
                        playbackError = null
                    }
                    if (state == Player.STATE_ENDED) {
                        isPlaying = false
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (latestMainUri != item.uri && !hasRetriedOriginalMain) {
                        hasRetriedOriginalMain = true
                        mainUri = item.uri
                        runCatching {
                            setMediaItem(MediaItem.fromUri(item.uri))
                            prepare()
                            playWhenReady = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
                        }.onFailure {
                            playbackError = "Playback error: ${error.localizedMessage ?: "Unsupported video format"}"
                        }
                    } else {
                        playbackError = "Playback error: ${error.localizedMessage ?: "Unsupported video format"}"
                    }
                }
            })
        }
    }
    // Keep both muted companion decoders allocated up front for Special Videos so their
    // TextureViews are attached before Media3 creates hardware decoders (exact Camera Pro flow).
    val widePlayer = remember(item.stableKey, shouldAllocateCompanions) {
        if (!shouldAllocateCompanions) return@remember null
        ExoPlayer.Builder(context).build().apply {
            repeatMode = Player.REPEAT_MODE_OFF
            volume = 0f
            addListener(object : Player.Listener {
                override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                    if (videoSize.width > 0 && videoSize.height > 0) {
                        val ratio = (videoSize.width * videoSize.pixelWidthHeightRatio) / videoSize.height.toFloat()
                        if (ratio.isFinite() && ratio > 0f) wideAspect = ratio
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    isWidePlayerReady = false
                    isWideFeedSynced = false
                }
            })
        }
    }
    val telePlayer = remember(item.stableKey, shouldAllocateCompanions) {
        if (!shouldAllocateCompanions) return@remember null
        ExoPlayer.Builder(context).build().apply {
            repeatMode = Player.REPEAT_MODE_OFF
            volume = 0f
            addListener(object : Player.Listener {
                override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                    if (videoSize.width > 0 && videoSize.height > 0) {
                        val ratio = (videoSize.width * videoSize.pixelWidthHeightRatio) / videoSize.height.toFloat()
                        if (ratio.isFinite() && ratio > 0f) teleAspect = ratio
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    isTelePlayerReady = false
                    isTeleFeedSynced = false
                }
            })
        }
    }

    val mainPlayerView = rememberGalleryPlayerView(context)
    val widePlayerView = rememberGalleryPlayerView(context)
    val telePlayerView = rememberGalleryPlayerView(context)
    val exoPlayer = mainPlayer

    val isUltraWideFeedRequested = activeLensZoom < 1f && hasWideTrack
    val isTelephotoFeedRequested = activeLensZoom >= 3.35f && hasTeleTrack

    // Resolve isolated 1x / 0.5x / 3.5x tracks once per Special Video item (Camera Pro workflow).
    LaunchedEffect(item.stableKey, isActive) {
        if (!isActive) return@LaunchedEffect
        playbackError = null
        isMainPlaybackReady = false
        mainUri = item.uri
        val isCompanionPair = item.companionWideUri != null || item.companionTeleUri != null
        if (isCompanionPair) {
            wideUri = item.companionWideUri
            teleUri = item.companionTeleUri
            hasWideTrack = wideUri != null
            hasTeleTrack = teleUri != null
            onTrackAvailability(hasWideTrack, hasTeleTrack)
            isMainPlaybackReady = true
            return@LaunchedEffect
        }
        if (!item.isSpecialVideo) {
            isMainPlaybackReady = true
        }
        isExtractingTracks = item.isSpecialVideo
        try {
            val (resolvedMain, restoredCompanions) = withContext(Dispatchers.IO) {
                val mainFile = SpatialVideoStore.restoreMainPlaybackFile(context, item.uri)
                val companions = SpatialVideoStore.restoreCompanionFiles(context, item.uri)
                (mainFile?.takeIf { it.isFile && it.length() > 0L }?.let(Uri::fromFile) ?: item.uri) to companions
            }
            val foundWide = restoredCompanions.ultraWide?.takeIf { it.isFile && it.length() > 0L }?.let(Uri::fromFile)
            val foundTele = restoredCompanions.telephoto?.takeIf { it.isFile && it.length() > 0L }?.let(Uri::fromFile)
            mainUri = resolvedMain
            if (foundWide != null || foundTele != null) {
                wideUri = foundWide
                teleUri = foundTele
                hasWideTrack = foundWide != null
                hasTeleTrack = foundTele != null
                onTrackAvailability(hasWideTrack, hasTeleTrack)
            }
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            mainUri = item.uri
        } finally {
            isExtractingTracks = false
            isMainPlaybackReady = true
        }
    }

    // Prepare the primary stream once with TextureView attach delay + 2500ms no-frame fallback
    // to the original multi-track container (exact Camera Pro safeguard).
    LaunchedEffect(mainPlayer, isActive, isMainPlaybackReady, mainUri) {
        val primary = mainPlayer ?: return@LaunchedEffect
        if (!isActive || !isMainPlaybackReady) return@LaunchedEffect
        delay(150L)
        hasRetriedOriginalMain = false
        hasRenderedPrimaryFrame = false
        primary.setMediaItem(MediaItem.fromUri(mainUri))
        primary.prepare()
        primary.playWhenReady = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

        delay(2_500L)
        if (
            isActive &&
            mainUri != item.uri &&
            !hasRenderedPrimaryFrame &&
            !hasRetriedOriginalMain &&
            primary.playWhenReady &&
            (primary.playbackState == Player.STATE_READY || primary.playbackState == Player.STATE_BUFFERING)
        ) {
            hasRetriedOriginalMain = true
            mainUri = item.uri
            runCatching {
                primary.setMediaItem(MediaItem.fromUri(item.uri))
                primary.prepare()
                primary.playWhenReady = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            }
        }
    }

    // Prewarm ALL available companion decoders before the user taps a lens (exact Camera Pro flow).
    LaunchedEffect(mainPlayer, widePlayer, telePlayer, wideUri, teleUri, hasWideTrack, hasTeleTrack, isActive) {
        val primary = mainPlayer ?: return@LaunchedEffect
        if (!isActive) return@LaunchedEffect
        isCompanionPrewarmComplete = false
        val companions = listOfNotNull(
            if (hasWideTrack && wideUri != null) widePlayer?.let { Triple(it, wideUri!!, true) } else null,
            if (hasTeleTrack && teleUri != null) telePlayer?.let { Triple(it, teleUri!!, false) } else null,
        )
        if (companions.isEmpty()) {
            isCompanionPrewarmComplete = true
            return@LaunchedEffect
        }
        // Let AndroidView attach companion TextureViews before Media3 instantiates hardware decoders.
        delay(150L)
        companions.forEach { (companion, uri, isWide) ->
            val alreadyPrepared =
                companion.currentMediaItem?.localConfiguration?.uri == uri &&
                    companion.playbackState == Player.STATE_READY &&
                    companion.playerError == null
            if (!alreadyPrepared) {
                if (isWide) {
                    isWidePlayerReady = false
                    isWideFeedSynced = false
                } else {
                    isTelePlayerReady = false
                    isTeleFeedSynced = false
                }
                try {
                    companion.pause()
                    companion.playWhenReady = false
                    companion.playbackParameters = PlaybackParameters(playbackSpeed)
                    val currentUri = companion.currentMediaItem?.localConfiguration?.uri
                    if (currentUri != uri || companion.playerError != null) {
                        runCatching {
                            companion.stop()
                            companion.clearMediaItems()
                        }
                        companion.setMediaItem(MediaItem.fromUri(uri))
                    }
                    companion.prepare()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
        }
        // Issue both prepare calls first, then poll until all decoders & primary are STATE_READY.
        var attempts = 0
        while (
            companions.any { (p, _, _) ->
                p.playbackState != Player.STATE_READY &&
                    p.playerError == null &&
                    p.playbackState != Player.STATE_ENDED
            } && attempts < 160
        ) {
            delay(25L)
            attempts++
        }
        var primaryAttempts = 0
        while (
            primary.playbackState != Player.STATE_READY &&
                primary.playerError == null &&
                primaryAttempts < 160
        ) {
            delay(25L)
            primaryAttempts++
        }
        if (primary.playbackState != Player.STATE_READY || primary.playerError != null) {
            isCompanionPrewarmComplete = true
            return@LaunchedEffect
        }
        val readyCompanions = companions.filter { (p, _, _) ->
            p.playbackState == Player.STATE_READY && p.playerError == null
        }
        companions.forEach { (p, _, isWide) ->
            val ready = readyCompanions.any { it.first === p }
            if (isWide) {
                isWidePlayerReady = ready
                if (!ready) isWideFeedSynced = false
            } else {
                isTelePlayerReady = ready
                if (!ready) isTeleFeedSynced = false
            }
        }
        // Initialization seek/frame verification only — normal lens switches NEVER seek.
        readyCompanions.forEach { (companion, _, isWide) ->
            val aligned = alignCompanionToPrimary(primary, companion)
            if (isWide) isWideFeedSynced = aligned else isTeleFeedSynced = aligned
        }
        readyCompanions.forEach { (companion, _, isWide) ->
            val aligned = if (isWide) isWideFeedSynced else isTeleFeedSynced
            if (aligned && primary.isPlaying) companion.play() else companion.pause()
        }
        isCompanionPrewarmComplete = true
    }

    // Single-companion decoder fallback for hardware limited to 2 simultaneous video decoders.
    LaunchedEffect(isCompanionPrewarmComplete, isUltraWideFeedRequested, isTelephotoFeedRequested, wideUri, teleUri) {
        val primary = mainPlayer ?: return@LaunchedEffect
        if (!isActive || !isCompanionPrewarmComplete) return@LaunchedEffect
        val requested = when {
            isUltraWideFeedRequested && (!isWidePlayerReady || !isWideFeedSynced) ->
                if (widePlayer != null && wideUri != null) Triple(widePlayer, wideUri!!, true) else null
            isTelephotoFeedRequested && (!isTelePlayerReady || !isTeleFeedSynced) ->
                if (telePlayer != null && teleUri != null) Triple(telePlayer, teleUri!!, false) else null
            else -> null
        } ?: return@LaunchedEffect
        val (target, targetUri, isWide) = requested
        val other = if (isWide) telePlayer else widePlayer
        if (other != null) {
            other.pause()
            runCatching {
                other.stop()
                other.clearMediaItems()
            }
            if (isWide) {
                isTelePlayerReady = false
                isTeleFeedSynced = false
            } else {
                isWidePlayerReady = false
                isWideFeedSynced = false
            }
        }
        try {
            target.pause()
            target.playWhenReady = false
            target.playbackParameters = PlaybackParameters(playbackSpeed)
            if (target.currentMediaItem?.localConfiguration?.uri != targetUri || target.playerError != null) {
                runCatching {
                    target.stop()
                    target.clearMediaItems()
                }
                target.setMediaItem(MediaItem.fromUri(targetUri))
            }
            target.prepare()
            var prepareAttempts = 0
            while (
                target.playbackState != Player.STATE_READY &&
                    target.playbackState != Player.STATE_ENDED &&
                    target.playerError == null &&
                    prepareAttempts < 160
            ) {
                delay(25L)
                prepareAttempts++
            }
            val ready = target.playbackState == Player.STATE_READY && target.playerError == null
            if (isWide) isWidePlayerReady = ready else isTelePlayerReady = ready
            if (ready) {
                val aligned = alignCompanionToPrimary(primary, target)
                if (isWide) isWideFeedSynced = aligned else isTeleFeedSynced = aligned
                if (aligned && primary.isPlaying) target.play() else target.pause()
            } else {
                if (isWide) isWideFeedSynced = false else isTeleFeedSynced = false
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            if (isWide) {
                isWidePlayerReady = false
                isWideFeedSynced = false
            } else {
                isTelePlayerReady = false
                isTeleFeedSynced = false
            }
        }
    }

    // Audio routing & speed only — lens switches NEVER seek decoders or cut audio.
    LaunchedEffect(activeLensZoom, isMuted, playbackSpeed, mainPlayer, widePlayer, telePlayer) {
        val mp = mainPlayer ?: return@LaunchedEffect
        mp.volume = if (!isMuted) 1f else 0f
        widePlayer?.volume = 0f
        telePlayer?.volume = 0f

        val params = PlaybackParameters(playbackSpeed)
        mp.playbackParameters = params
        widePlayer?.playbackParameters = params
        telePlayer?.playbackParameters = params
    }

    // Mirror primary play/pause, EOS rewind (once), and seek discontinuities onto synced companions.
    DisposableEffect(mainPlayer, widePlayer, telePlayer, isWidePlayerReady, isTelePlayerReady, isWideFeedSynced, isTeleFeedSynced) {
        val primary = mainPlayer ?: return@DisposableEffect onDispose { }
        val companions = listOfNotNull(
            widePlayer?.takeIf { isWidePlayerReady && isWideFeedSynced },
            telePlayer?.takeIf { isTelePlayerReady && isTeleFeedSynced },
        )
        var eosHandled = false
        fun mirrorPlayback(playing: Boolean) {
            companions.forEach { companion ->
                if (playing) {
                    if (companion.playbackState == Player.STATE_ENDED ||
                        kotlin.math.abs(companion.currentPosition - primary.currentPosition) > 250L
                    ) {
                        companion.seekTo(primary.currentPosition.coerceAtLeast(0L))
                    }
                    companion.play()
                } else {
                    companion.pause()
                }
            }
        }
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                if (playing) eosHandled = false
                mirrorPlayback(playing)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState != Player.STATE_ENDED || eosHandled) return
                val dur = primary.duration
                if (dur <= 0L || primary.mediaItemCount == 0) {
                    eosHandled = true
                    return
                }
                eosHandled = true
                primary.pause()
                companions.forEach { c ->
                    c.pause()
                    if (c.mediaItemCount > 0) c.seekTo(0L)
                }
                primary.seekTo(0L)
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) {
                val target = primary.currentPosition.coerceAtLeast(0L)
                companions.forEach { c ->
                    if (c.mediaItemCount > 0 && kotlin.math.abs(c.currentPosition - target) > 100L) {
                        c.seekTo(target)
                    }
                }
            }
        }
        primary.addListener(listener)
        mirrorPlayback(primary.isPlaying)
        onDispose { primary.removeListener(listener) }
    }

    // UI seekbar poll.
    LaunchedEffect(mainPlayer, isActive, isScrubbing) {
        while (isActive && mainPlayer != null) {
            if (!isScrubbing) {
                currentPosMs = mainPlayer.currentPosition.coerceAtLeast(0L)
                if (mainPlayer.duration > 0L) durationMs = mainPlayer.duration
            }
            delay(120L)
        }
    }

    // Exact Camera Pro drift correction (>750ms): pause -> alignCompanionToPrimary -> resume.
    LaunchedEffect(mainPlayer, widePlayer, telePlayer, isWidePlayerReady, isTelePlayerReady, isWideFeedSynced, isTeleFeedSynced, isActive) {
        val primary = mainPlayer ?: return@LaunchedEffect
        if (!isActive) return@LaunchedEffect
        val companions = listOfNotNull(
            widePlayer?.takeIf { isWidePlayerReady && isWideFeedSynced },
            telePlayer?.takeIf { isTelePlayerReady && isTeleFeedSynced },
        )
        if (companions.isEmpty()) return@LaunchedEffect
        while (true) {
            delay(2_500L)
            if (!primary.isPlaying || primary.playbackState != Player.STATE_READY) continue
            companions.forEach { companion ->
                if (companion.isPlaying && companion.playbackState == Player.STATE_READY) {
                    val driftMs = primary.currentPosition - companion.currentPosition
                    if (kotlin.math.abs(driftMs) > 750L) {
                        companion.pause()
                        val aligned = alignCompanionToPrimary(primary, companion)
                        if (aligned && primary.isPlaying) companion.play()
                    }
                }
            }
        }
    }

    // Lifecycle pause/resume & safe teardown: detach every TextureView BEFORE releasing decoders.
    DisposableEffect(mainPlayer, widePlayer, telePlayer, mainPlayerView, widePlayerView, telePlayerView, lifecycle, isActive) {
        var shouldResumeAfterPause = false
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> {
                    if (mainPlayer?.playWhenReady == true || mainPlayer?.isPlaying == true) {
                        shouldResumeAfterPause = true
                    }
                    mainPlayer?.pause()
                    widePlayer?.pause()
                    telePlayer?.pause()
                }
                Lifecycle.Event.ON_RESUME -> {
                    if (isActive && shouldResumeAfterPause) {
                        mainPlayer?.play()
                        shouldResumeAfterPause = false
                    }
                }
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            listOf(mainPlayerView, widePlayerView, telePlayerView).forEach { view ->
                runCatching {
                    view.keepScreenOn = false
                    view.player = null
                }
            }
            mainPlayer?.release()
            widePlayer?.release()
            telePlayer?.release()
        }
    }

    // Exact Camera Pro smooth optical transition curves across the 3 stacked TextureViews.
    val animatedZoomRatio by animateFloatAsState(
        targetValue = activeLensZoom.coerceIn(0.5f, 3.5f),
        animationSpec = tween(durationMillis = 200, easing = FastOutSlowInEasing),
        label = "gallerySpatialZoom",
    )
    val showWideFeed = hasWideTrack && isWidePlayerReady && widePlayer != null
    val showTeleFeed = hasTeleTrack && isTelePlayerReady && telePlayer != null
    val keepWideSurfaceAttached = hasWideTrack && widePlayer != null
    val keepTeleSurfaceAttached = hasTeleTrack && telePlayer != null
    val wideHandoffAlpha by animateFloatAsState(
        targetValue = if (isUltraWideFeedRequested && isWideFeedSynced) 1f else 0f,
        animationSpec = tween(durationMillis = 190, easing = FastOutSlowInEasing),
        label = "wideLensFrameReady",
    )
    val teleHandoffAlpha by animateFloatAsState(
        targetValue = if (isTelephotoFeedRequested && isTeleFeedSynced) 1f else 0f,
        animationSpec = tween(durationMillis = 190, easing = FastOutSlowInEasing),
        label = "telephotoLensFrameReady",
    )
    val wideZoomAlpha = if (showWideFeed) {
        1f - ((animatedZoomRatio - 0.94f) / 0.06f).coerceIn(0f, 1f)
    } else 0f
    val wideAlpha = wideZoomAlpha * wideHandoffAlpha
    val teleZoomAlpha = if (showTeleFeed) {
        ((animatedZoomRatio - 3.35f) / 0.15f).coerceIn(0f, 1f)
    } else 0f
    val teleAlpha = teleZoomAlpha * teleHandoffAlpha
    val mainAlpha = (1f - wideAlpha) * (1f - teleAlpha)
    val wideScale = (animatedZoomRatio / 0.5f).coerceIn(1f, 2f)
    val mainScale = if (hasWideTrack || hasTeleTrack) animatedZoomRatio.coerceIn(1f, 3.5f) else 1f
    val teleScale = 1f

    fun applyLayerTransform(view: PlayerView, alpha: Float, scale: Float, aspect: Float) {
        view.findViewById<android.view.View>(androidx.media3.ui.R.id.exo_shutter)?.visibility = android.view.View.GONE
        view.findViewById<AspectRatioFrameLayout>(androidx.media3.ui.R.id.exo_content_frame)?.let { frame ->
            frame.alpha = alpha.coerceIn(0f, 1f)
            frame.scaleX = scale
            frame.scaleY = scale
            if (view.width > 0 && view.height > 0) {
                frame.pivotX = view.width / 2f
                frame.pivotY = view.height / 2f
            }
            if (aspect > 0f) frame.setAspectRatio(aspect)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .clipToBounds()
            .background(Color.Black)
            .clickable(onClick = onToggleChrome),
        contentAlignment = Alignment.Center,
    ) {
        if (keepWideSurfaceAttached) {
            AndroidView(
                factory = {
                    (widePlayerView.parent as? android.view.ViewGroup)?.removeView(widePlayerView)
                    widePlayerView
                },
                update = { view ->
                    if (view.player !== widePlayer) view.player = widePlayer
                    applyLayerTransform(view, wideAlpha, wideScale, wideAspect)
                },
                modifier = Modifier.fillMaxSize(),
            )
        }
        if (keepTeleSurfaceAttached) {
            AndroidView(
                factory = {
                    (telePlayerView.parent as? android.view.ViewGroup)?.removeView(telePlayerView)
                    telePlayerView
                },
                update = { view ->
                    if (view.player !== telePlayer) view.player = telePlayer
                    applyLayerTransform(view, teleAlpha, teleScale, teleAspect)
                },
                modifier = Modifier.fillMaxSize(),
            )
        }
        if (mainPlayer != null) {
            AndroidView(
                factory = {
                    (mainPlayerView.parent as? android.view.ViewGroup)?.removeView(mainPlayerView)
                    mainPlayerView
                },
                update = { view ->
                    if (view.player !== mainPlayer) view.player = mainPlayer
                    view.keepScreenOn = isActive && isPlaying
                    applyLayerTransform(view, mainAlpha, mainScale, mainAspect)
                },
                modifier = Modifier.fillMaxSize(),
            )
        }

        if (isExtractingTracks) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CircularProgressIndicator(color = AccentOrange)
                Text("Loading video tracks…", color = SubtleWhite, fontSize = 12.sp)
            }
        }

        playbackError?.let { err ->
            Box(
                modifier = Modifier
                    .padding(24.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xDD1C1C1F))
                    .padding(16.dp),
            ) {
                Text(err, color = Color(0xFFFF7A7A), fontSize = 13.sp)
            }
        }

        // Bottom frosted-glass playback controls + Hasselbled-style Special Video lens bar
        AnimatedVisibility(
            visible = controlsVisible && exoPlayer != null,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            listOf(Color.Transparent, Color.Black.copy(alpha = 0.82f))
                        )
                    )
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Hasselblad-styled Camera Pro Special Video lens bar (0.5 / 1 / 2 / 3.5 + continuous drag ruler)
                if (hasWideTrack || hasTeleTrack || wideUri != null || teleUri != null) {
                    HasselbladGalleryZoomBar(
                        zoomRatio = activeLensZoom,
                        showWide = hasWideTrack || wideUri != null,
                        showTelephoto = hasTeleTrack || teleUri != null,
                        onZoomChange = onLensZoomSelected,
                        testTag = "gallery_special_lens_switcher",
                        modifier = Modifier.align(Alignment.CenterHorizontally),
                    )
                }

                // Scrubbable timeline
                val safeDur = durationMs.coerceAtLeast(1L).toFloat()
                val shownPos = if (isScrubbing) scrubValueMs else currentPosMs.toFloat().coerceIn(0f, safeDur)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = formatDurationMs(shownPos.toLong()),
                        fontFamily = InterFontFamily,
                        fontSize = 11.sp,
                        color = PrimaryWhite,
                        modifier = Modifier.width(42.dp),
                    )
                    Slider(
                        value = shownPos,
                        onValueChange = {
                            isScrubbing = true
                            scrubValueMs = it
                        },
                        onValueChangeFinished = {
                            val targetMs = scrubValueMs.toLong()
                            mainPlayer?.seekTo(targetMs)
                            widePlayer?.seekTo(targetMs)
                            telePlayer?.seekTo(targetMs)
                            currentPosMs = targetMs
                            isScrubbing = false
                        },
                        valueRange = 0f..safeDur,
                        colors = SliderDefaults.colors(
                            thumbColor = AccentOrange,
                            activeTrackColor = AccentOrange,
                            inactiveTrackColor = Color.White.copy(alpha = 0.28f),
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("gallery_video_seekbar"),
                    )
                    Text(
                        text = formatDurationMs(durationMs),
                        fontFamily = InterFontFamily,
                        fontSize = 11.sp,
                        color = SubtleWhite,
                        modifier = Modifier.width(42.dp),
                    )
                }

                // Transport buttons
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = { isMuted = !isMuted }) {
                        Icon(
                            imageVector = if (isMuted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
                            contentDescription = if (isMuted) "Unmute" else "Mute",
                            tint = PrimaryWhite,
                        )
                    }
                    IconButton(
                        onClick = {
                            mainPlayer?.let { p ->
                                val targetMs = (p.currentPosition - 5_000L).coerceAtLeast(0L)
                                p.seekTo(targetMs)
                                widePlayer?.seekTo(targetMs)
                                telePlayer?.seekTo(targetMs)
                                currentPosMs = targetMs
                            }
                        },
                    ) {
                        Icon(Icons.Filled.Replay5, contentDescription = "Back 5 seconds", tint = PrimaryWhite)
                    }
                    Box(
                        modifier = Modifier
                            .size(54.dp)
                            .clip(CircleShape)
                            .background(AccentOrange)
                            .clickable {
                                mainPlayer?.let { p ->
                                    if (p.playbackState == Player.STATE_ENDED) {
                                        p.seekTo(0L)
                                        widePlayer?.seekTo(0L)
                                        telePlayer?.seekTo(0L)
                                        p.playWhenReady = true
                                        widePlayer?.playWhenReady = true
                                        telePlayer?.playWhenReady = true
                                    } else if (p.isPlaying) {
                                        p.pause()
                                        widePlayer?.pause()
                                        telePlayer?.pause()
                                    } else {
                                        val masterPos = p.currentPosition.coerceAtLeast(0L)
                                        widePlayer?.seekTo(masterPos)
                                        telePlayer?.seekTo(masterPos)
                                        p.play()
                                        widePlayer?.playWhenReady = true
                                        telePlayer?.playWhenReady = true
                                    }
                                }
                            }
                            .testTag("gallery_video_play_pause"),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                            contentDescription = if (isPlaying) "Pause" else "Play",
                            tint = Color.Black,
                            modifier = Modifier.size(30.dp),
                        )
                    }
                    IconButton(
                        onClick = {
                            mainPlayer?.let { p ->
                                val maxDur = p.duration.takeIf { it > 0L } ?: durationMs
                                val targetMs = (p.currentPosition + 5_000L).coerceAtMost(maxDur)
                                p.seekTo(targetMs)
                                widePlayer?.seekTo(targetMs)
                                telePlayer?.seekTo(targetMs)
                                currentPosMs = targetMs
                            }
                        },
                    ) {
                        Icon(Icons.Filled.Forward5, contentDescription = "Forward 5 seconds", tint = PrimaryWhite)
                    }
                    Text(
                        text = when (playbackSpeed) {
                            0.5f -> "0.5×"
                            1.5f -> "1.5×"
                            2f -> "2×"
                            else -> "1×"
                        },
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp,
                        color = if (playbackSpeed != 1f) AccentOrange else PrimaryWhite,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable {
                                playbackSpeed = when (playbackSpeed) {
                                    0.5f -> 1f
                                    1f -> 1.5f
                                    1.5f -> 2f
                                    else -> 0.5f
                                }
                            }
                            .padding(horizontal = 10.dp, vertical = 12.dp)
                            .testTag("gallery_video_speed"),
                    )
                }
            }
        }
    }
}

@Composable
private fun DetailInfoRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, fontFamily = InterFontFamily, fontSize = 13.sp, color = SubtleWhite)
        Spacer(Modifier.width(12.dp))
        Text(value, fontFamily = InterFontFamily, fontSize = 13.sp, color = PrimaryWhite, fontWeight = FontWeight.Medium)
    }
}

private fun formatDurationMs(durationMs: Long): String {
    val totalSec = (durationMs / 1000L).coerceAtLeast(0L)
    val mins = totalSec / 60L
    val secs = totalSec % 60L
    return String.format(Locale.US, "%d:%02d", mins, secs)
}
