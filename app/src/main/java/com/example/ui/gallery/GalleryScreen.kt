package com.example.ui.gallery

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AddPhotoAlternate
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.TabRowDefaults
import androidx.compose.material3.TabRowDefaults.tabIndicatorOffset
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntOffset
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.example.ui.theme.AccentOrange
import com.example.ui.theme.InterFontFamily
import com.example.ui.theme.PrimaryWhite
import com.example.ui.theme.SubtleWhite

/**
 * Full in-app Gallery screen mirroring Camera Pro's date-grouped grid, tabs,
 * Special Video badges, video thumbnails, batch selection, share, and delete flows.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun GalleryScreen(
    viewModel: GalleryViewModel,
    initialPriorityUri: android.net.Uri? = null,
    onClose: () -> Unit,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var pendingDeleteKeys by remember { mutableStateOf<Set<String>>(emptySet()) }

    val deleteLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && pendingDeleteKeys.isNotEmpty()) {
            viewModel.removeItemsLocally(pendingDeleteKeys)
            Toast.makeText(context, "Deleted", Toast.LENGTH_SHORT).show()
        }
        pendingDeleteKeys = emptySet()
    }

    val importMediaLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(maxItems = 20)
    ) { uris ->
        if (uris.isNotEmpty()) {
            viewModel.importUris(uris)
            Toast.makeText(context, "Imported ${uris.size} item${if (uris.size == 1) "" else "s"}", Toast.LENGTH_SHORT).show()
        }
    }

    val gridState = rememberLazyGridState()
    val coroutineScope = rememberCoroutineScope()

    LaunchedEffect(initialPriorityUri) {
        viewModel.refresh(isPullRefresh = false, priorityUri = initialPriorityUri)
    }

    fun requestDeleteItems(items: List<GalleryMediaItem>) {
        if (items.isEmpty()) return
        val keys = items.map { it.stableKey }.toSet()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val pi = MediaStore.createDeleteRequest(
                    context.contentResolver,
                    items.map { it.uri },
                )
                pendingDeleteKeys = keys
                deleteLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build())
            }.onFailure {
                Toast.makeText(context, "Unable to delete selected media", Toast.LENGTH_SHORT).show()
            }
        } else {
            val deletedKeys = mutableSetOf<String>()
            items.forEach { item ->
                val count = runCatching { context.contentResolver.delete(item.uri, null, null) }.getOrDefault(0)
                if (count > 0) deletedKeys += item.stableKey
            }
            if (deletedKeys.isNotEmpty()) {
                viewModel.removeItemsLocally(deletedKeys)
                Toast.makeText(context, "Deleted", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun shareItems(items: List<GalleryMediaItem>) {
        if (items.isEmpty()) return
        runCatching {
            val intent = if (items.size == 1) {
                val item = items.first()
                Intent(Intent.ACTION_SEND).apply {
                    type = if (item.isVideo) "video/*" else "image/*"
                    putExtra(Intent.EXTRA_STREAM, item.uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            } else {
                val uris = ArrayList(items.map { it.uri })
                Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                    type = "*/*"
                    putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            context.startActivity(Intent.createChooser(intent, "Share"))
        }.onFailure {
            Toast.makeText(context, "Unable to share media", Toast.LENGTH_SHORT).show()
        }
    }

    // Detail overlay when an item is tapped
    val openKey = state.openDetailKey
    if (openKey != null) {
        val items = state.filteredItems.ifEmpty { state.allItems }
        val startIndex = items.indexOfFirst { it.stableKey == openKey }.coerceAtLeast(0)
        if (items.isNotEmpty()) {
            GalleryDetailScreen(
                items = items,
                initialIndex = startIndex,
                viewModel = viewModel,
                onBack = { viewModel.closeDetail() },
                onRequestDelete = { item -> requestDeleteItems(listOf(item)) },
            )
            return
        }
    }

    BackHandler {
        if (state.isSelectionMode) {
            viewModel.clearSelection()
        } else {
            onClose()
        }
    }

    Surface(
        modifier = Modifier
            .fillMaxSize()
            .testTag("gallery_screen"),
        color = Color(0xFF151515),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            // Top bar (Camera Pro layout: Import Media when browsing, Select All when selecting)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = {
                        if (state.isSelectionMode) viewModel.clearSelection() else onClose()
                    },
                    modifier = Modifier.testTag("gallery_back_button"),
                ) {
                    Icon(
                        imageVector = if (state.isSelectionMode) Icons.Filled.Close else Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = if (state.isSelectionMode) "Clear selection" else "Back to camera",
                        tint = PrimaryWhite,
                    )
                }
                Text(
                    text = if (state.isSelectionMode) "${state.selectedIds.size} selected" else "Gallery",
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 18.sp,
                    color = PrimaryWhite,
                    modifier = Modifier.weight(1f),
                )
                if (state.isSelectionMode) {
                    IconButton(
                        onClick = { viewModel.selectAllVisible() },
                        modifier = Modifier.testTag("gallery_select_all_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.SelectAll,
                            contentDescription = "Select all",
                            tint = PrimaryWhite,
                        )
                    }
                } else {
                    IconButton(
                        onClick = {
                            importMediaLauncher.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
                            )
                        },
                        modifier = Modifier.testTag("gallery_import_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.AddPhotoAlternate,
                            contentDescription = "Import media",
                            tint = PrimaryWhite.copy(alpha = 0.9f),
                        )
                    }
                    IconButton(
                        onClick = { viewModel.refresh(isPullRefresh = true) },
                        modifier = Modifier.testTag("gallery_refresh_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = "Refresh gallery",
                            tint = PrimaryWhite.copy(alpha = 0.85f),
                        )
                    }
                }
                if (state.filteredItems.isNotEmpty()) {
                    Text(
                        text = if (state.isSelectionMode) "Done" else "Select",
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.Medium,
                        fontSize = 14.sp,
                        color = AccentOrange,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { viewModel.toggleSelectionMode() }
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                            .testTag("gallery_select_toggle"),
                    )
                }
            }

            // Tabs: All / Photos / Videos / Special
            TabRow(
                selectedTabIndex = GalleryTab.entries.indexOf(state.activeTab),
                containerColor = Color(0xFF151515),
                contentColor = PrimaryWhite,
                indicator = { positions ->
                    val idx = GalleryTab.entries.indexOf(state.activeTab)
                    if (idx in positions.indices) {
                        TabRowDefaults.SecondaryIndicator(
                            modifier = Modifier.tabIndicatorOffset(positions[idx]),
                            height = 2.5.dp,
                            color = AccentOrange,
                        )
                    }
                },
                divider = {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(0.5.dp)
                            .background(Color.White.copy(alpha = 0.1f))
                    )
                },
            ) {
                GalleryTab.entries.forEach { tab ->
                    val selected = tab == state.activeTab
                    val count = when (tab) {
                        GalleryTab.ALL -> state.allItems.size
                        GalleryTab.PHOTOS -> state.allItems.count { !it.isVideo }
                        GalleryTab.VIDEOS -> state.allItems.count { it.isVideo }
                        GalleryTab.SPECIAL -> state.allItems.count { it.isVideo && it.isSpecialVideo }
                    }
                    Tab(
                        selected = selected,
                        onClick = { viewModel.selectTab(tab) },
                        modifier = Modifier.testTag("gallery_tab_${tab.name.lowercase()}"),
                        text = {
                            Text(
                                text = if (tab == GalleryTab.SPECIAL && count > 0) "${tab.label} ($count)" else tab.label,
                                fontFamily = InterFontFamily,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                fontSize = 13.sp,
                                color = if (selected) AccentOrange else SubtleWhite,
                                maxLines = 1,
                            )
                        },
                    )
                }
            }

            // Content grid
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                PullToRefreshBox(
                    isRefreshing = state.isRefreshing,
                    onRefresh = { viewModel.refresh(isPullRefresh = true) },
                    modifier = Modifier.fillMaxSize(),
                ) {
                    when {
                        state.isLoading -> {
                            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator(color = AccentOrange)
                            }
                        }
                        state.sections.isEmpty() -> {
                            GalleryEmptyState(activeTab = state.activeTab)
                        }
                        else -> {
                            // Map flat grid index to date section label for Camera Pro-style fast scroller
                            val sectionIndexLabels = remember(state.sections) {
                                buildList {
                                    state.sections.forEach { sec ->
                                        add(sec.label)
                                        repeat(sec.items.size) { add(sec.label) }
                                    }
                                }
                            }
                            val totalGridItems = sectionIndexLabels.size
                            var isFastScrolling by remember { mutableStateOf(false) }
                            var scrubFraction by remember { mutableFloatStateOf(0f) }
                            val currentDateLabel by remember(sectionIndexLabels, totalGridItems) {
                                derivedStateOf {
                                    val idx = if (isFastScrolling && totalGridItems > 0) {
                                        (scrubFraction * (totalGridItems - 1)).roundToInt()
                                    } else {
                                        gridState.firstVisibleItemIndex
                                    }.coerceIn(0, (totalGridItems - 1).coerceAtLeast(0))
                                    sectionIndexLabels.getOrNull(idx).orEmpty()
                                }
                            }
                            val scrollFraction by remember(totalGridItems) {
                                derivedStateOf {
                                    if (isFastScrolling) scrubFraction
                                    else if (totalGridItems <= 1) 0f
                                    else (gridState.firstVisibleItemIndex.toFloat() / (totalGridItems - 1).coerceAtLeast(1))
                                        .coerceIn(0f, 1f)
                                }
                            }

                            BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                                val containerHeightPx = constraints.maxHeight.toFloat().coerceAtLeast(1f)
                                val thumbHeightPx = 44f * context.resources.displayMetrics.density
                                val travelPx = (containerHeightPx - thumbHeightPx).coerceAtLeast(1f)

                                LazyVerticalGrid(
                                    state = gridState,
                                    columns = GridCells.Fixed(3),
                                    contentPadding = PaddingValues(start = 2.dp, end = 2.dp, top = 6.dp, bottom = 92.dp),
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .testTag("gallery_grid"),
                                ) {
                                    state.sections.forEach { section ->
                                        item(
                                            key = "hdr_${section.key}",
                                            span = { GridItemSpan(3) },
                                        ) {
                                            Text(
                                                text = section.label,
                                                fontFamily = InterFontFamily,
                                                fontWeight = FontWeight.SemiBold,
                                                fontSize = 13.sp,
                                                color = PrimaryWhite.copy(alpha = 0.85f),
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                            )
                                        }
                                        items(
                                            items = section.items,
                                            key = { it.stableKey },
                                        ) { item ->
                                            val isSelected = item.stableKey in state.selectedIds
                                            GalleryGridTile(
                                                item = item,
                                                isSelected = isSelected,
                                                selectionMode = state.isSelectionMode,
                                                viewModel = viewModel,
                                                onClick = {
                                                    if (state.isSelectionMode) {
                                                        viewModel.toggleItemSelected(item.stableKey)
                                                    } else {
                                                        viewModel.openDetail(item)
                                                    }
                                                },
                                                onLongClick = {
                                                    viewModel.toggleItemSelected(item.stableKey)
                                                },
                                            )
                                        }
                                    }
                                }

                                // Right-edge fast-scroll date scrubber (Camera Pro parity)
                                if (totalGridItems > 12) {
                                    val thumbOffsetY = (scrollFraction * travelPx).roundToInt()
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.CenterEnd)
                                            .fillMaxHeight()
                                            .width(28.dp)
                                            .pointerInput(totalGridItems, travelPx) {
                                                detectVerticalDragGestures(
                                                    onDragStart = { offset ->
                                                        isFastScrolling = true
                                                        val f = (offset.y / containerHeightPx).coerceIn(0f, 1f)
                                                        scrubFraction = f
                                                        val targetIdx = (f * (totalGridItems - 1)).roundToInt()
                                                        coroutineScope.launch { gridState.scrollToItem(targetIdx) }
                                                    },
                                                    onDragEnd = { isFastScrolling = false },
                                                    onDragCancel = { isFastScrolling = false },
                                                    onVerticalDrag = { change, _ ->
                                                        change.consume()
                                                        val f = (change.position.y / containerHeightPx).coerceIn(0f, 1f)
                                                        scrubFraction = f
                                                        val targetIdx = (f * (totalGridItems - 1)).roundToInt()
                                                        coroutineScope.launch { gridState.scrollToItem(targetIdx) }
                                                    },
                                                )
                                            }
                                            .testTag("gallery_fast_scroller"),
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .align(Alignment.TopEnd)
                                                .offset { IntOffset(-4, thumbOffsetY) }
                                                .size(width = if (isFastScrolling) 7.dp else 4.dp, height = 44.dp)
                                                .clip(CircleShape)
                                                .background(
                                                    if (isFastScrolling) AccentOrange
                                                    else Color.White.copy(alpha = 0.42f)
                                                ),
                                        )
                                    }

                                    // Floating date pill while dragging fast scroller
                                    androidx.compose.animation.AnimatedVisibility(
                                        visible = isFastScrolling && currentDateLabel.isNotBlank(),
                                        enter = fadeIn(),
                                        exit = fadeOut(),
                                        modifier = Modifier
                                            .align(Alignment.TopEnd)
                                            .offset { IntOffset(-48, thumbOffsetY) },
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(16.dp))
                                                .background(Color(0xEE222228))
                                                .border(0.75.dp, AccentOrange.copy(alpha = 0.5f), RoundedCornerShape(16.dp))
                                                .padding(horizontal = 12.dp, vertical = 6.dp),
                                        ) {
                                            Text(
                                                text = currentDateLabel,
                                                fontFamily = InterFontFamily,
                                                fontWeight = FontWeight.SemiBold,
                                                fontSize = 12.sp,
                                                color = PrimaryWhite,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Multi-select bottom action bar
                androidx.compose.animation.AnimatedVisibility(
                    visible = state.isSelectionMode && state.selectedIds.isNotEmpty(),
                    enter = fadeIn() + slideInVertically { it },
                    exit = fadeOut() + slideOutVertically { it },
                    modifier = Modifier.align(Alignment.BottomCenter),
                ) {
                    val selectedItems = state.allItems.filter { it.stableKey in state.selectedIds }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp, vertical = 16.dp)
                            .clip(RoundedCornerShape(28.dp))
                            .background(Color(0xE61C1C1F))
                            .border(0.75.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(28.dp))
                            .padding(horizontal = 16.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(18.dp))
                                .clickable { shareItems(selectedItems) }
                                .padding(horizontal = 20.dp, vertical = 12.dp)
                                .testTag("gallery_batch_share"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(Icons.Filled.Share, contentDescription = "Share selected", tint = PrimaryWhite, modifier = Modifier.size(20.dp))
                            Text("Share", color = PrimaryWhite, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                        }
                        Box(modifier = Modifier.width(1.dp).height(24.dp).background(Color.White.copy(alpha = 0.16f)))
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(18.dp))
                                .clickable { requestDeleteItems(selectedItems) }
                                .padding(horizontal = 20.dp, vertical = 12.dp)
                                .testTag("gallery_batch_delete"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(Icons.Filled.Delete, contentDescription = "Delete selected", tint = Color(0xFFFF6B6B), modifier = Modifier.size(20.dp))
                            Text("Delete", color = Color(0xFFFF6B6B), fontSize = 14.sp, fontWeight = FontWeight.Medium)
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GalleryGridTile(
    item: GalleryMediaItem,
    isSelected: Boolean,
    selectionMode: Boolean,
    viewModel: GalleryViewModel,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val context = LocalContext.current
    var videoThumb by remember(item.stableKey) { mutableStateOf<Bitmap?>(null) }

    LaunchedEffect(item.stableKey, item.isVideo) {
        if (item.isVideo) {
            videoThumb = viewModel.loadThumbnail(item)
        }
    }

    Box(
        modifier = Modifier
            .aspectRatio(1f)
            .background(Color(0xFF1A1A1E))
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .testTag("gallery_item_${item.stableKey}"),
    ) {
        if (item.isVideo) {
            val bmp = videoThumb
            if (bmp != null) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = item.displayName,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Videocam,
                        contentDescription = null,
                        tint = Color.White.copy(alpha = 0.25f),
                        modifier = Modifier.size(28.dp),
                    )
                }
            }
        } else {
            AsyncImage(
                model = ImageRequest.Builder(context)
                    .data(item.uri)
                    .crossfade(true)
                    .build(),
                contentDescription = item.displayName,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }

        // Bottom scrim for videos
        if (item.isVideo) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(34.dp)
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.65f))
                        )
                    )
            )
            // Special Video multi-lens badge (top-left)
            if (item.isSpecialVideo) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(5.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(AccentOrange.copy(alpha = 0.92f))
                        .padding(horizontal = 5.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = if (item.specialTrackCount >= 3) "3-LENS" else "0.5×·1×",
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.Bold,
                        fontSize = 9.sp,
                        color = Color.Black,
                    )
                }
            }
            // Play icon + duration (bottom-right)
            Row(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Icon(
                    imageVector = Icons.Filled.PlayArrow,
                    contentDescription = null,
                    tint = PrimaryWhite,
                    modifier = Modifier.size(13.dp),
                )
                Text(
                    text = item.formattedDuration(),
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.Medium,
                    fontSize = 10.sp,
                    color = PrimaryWhite,
                )
            }
        }

        // Selection overlay
        if (selectionMode) {
            if (isSelected) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(AccentOrange.copy(alpha = 0.22f))
                        .border(2.dp, AccentOrange)
                )
            }
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp)
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(if (isSelected) AccentOrange else Color.Black.copy(alpha = 0.45f))
                    .border(1.5.dp, if (isSelected) AccentOrange else Color.White.copy(alpha = 0.8f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                if (isSelected) {
                    Icon(
                        imageVector = Icons.Filled.Check,
                        contentDescription = "Selected",
                        tint = Color.Black,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun GalleryEmptyState(activeTab: GalleryTab) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = if (activeTab == GalleryTab.VIDEOS || activeTab == GalleryTab.SPECIAL) {
                Icons.Outlined.Videocam
            } else {
                Icons.Outlined.PhotoLibrary
            },
            contentDescription = null,
            tint = Color.White.copy(alpha = 0.35f),
            modifier = Modifier.size(56.dp),
        )
        Spacer(Modifier.height(14.dp))
        Text(
            text = when (activeTab) {
                GalleryTab.SPECIAL -> "No Special Videos yet"
                GalleryTab.VIDEOS -> "No videos found"
                GalleryTab.PHOTOS -> "No photos found"
                GalleryTab.ALL -> "No media yet"
            },
            fontFamily = InterFontFamily,
            fontWeight = FontWeight.SemiBold,
            fontSize = 17.sp,
            color = PrimaryWhite,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = when (activeTab) {
                GalleryTab.SPECIAL -> "Enable Special Video in Video Settings to capture synchronized 0.5× + 1× (+ 3.5×) multi-lens clips."
                else -> "Capture photos or videos with the camera to see them here."
            },
            fontFamily = InterFontFamily,
            fontSize = 13.sp,
            color = SubtleWhite,
            textAlign = TextAlign.Center,
        )
    }
}
