package com.example.ui.screens

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.camera.CameraEngine
import com.example.data.ActivePanel
import com.example.data.AspectRatioOption
import com.example.data.CameraUiState
import com.example.data.MoreSubMode
import com.example.data.PrimaryMode
import com.example.data.ShootingMethod
import com.example.data.TimerOption
import com.example.ui.CameraViewModel
import com.example.ui.components.CameraInfoOverlay
import com.example.ui.components.CompositionGridOverlay
import com.example.ui.components.ExposureSliderPanel
import com.example.ui.components.FrostedGlassPanel
import com.example.ui.components.GlassChipPickerPanel
import com.example.ui.components.InfoCircleIcon
import com.example.ui.components.LiveBackdropState
import com.example.ui.components.LiveBackdropUpdater
import com.example.ui.components.ModeSelectorRow
import com.example.ui.components.MoreModesPanel
import com.example.ui.components.ProControlStrip
import com.example.ui.components.ProValueSliderPanel
import com.example.ui.components.QuickSettingsPanel
import com.example.ui.components.ShutterDeck
import com.example.ui.components.TiltShiftOverlay
import com.example.ui.components.TopControlBar
import com.example.ui.components.VideoQualityPanel
import com.example.ui.components.ZoomArcDialPanel
import com.example.ui.components.ZoomSelectorRow
import com.example.ui.theme.AccentOrange
import com.example.ui.theme.InterFontFamily
import com.example.ui.theme.JakartaFontFamily
import com.example.ui.theme.MutedGrey
import com.example.ui.theme.PrimaryWhite
import com.example.ui.theme.PureBlack
import com.example.ui.theme.SettingsCardBg
import com.example.ui.theme.SubtleWhite

@Composable
fun CameraScreen(
    viewModel: CameraViewModel,
    onRegisterShutterTrigger: (() -> Unit) -> Unit
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val cameraEngine = remember { CameraEngine(context.applicationContext) }
    val backdropState = remember { LiveBackdropState() }
    val previewView = remember {
        PreviewView(context).apply {
            // COMPATIBLE uses TextureView so live frames can be sampled smoothly for dynamic frosted glass blur
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }

    LaunchedEffect(previewView) {
        backdropState.previewView = previewView
    }

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var hasAudioPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        hasCameraPermission = results[Manifest.permission.CAMERA] == true ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        hasAudioPermission = results[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    }

    // Zero-permission Photo Picker for viewing captured photos safely per Play Policy
    val galleryPickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { /* User viewed or picked an item */ }

    LaunchedEffect(Unit) {
        if (!hasCameraPermission) {
            permissionLauncher.launch(
                arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
            )
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            cameraEngine.release()
        }
    }

    // Bind camera whenever lens, mode family, aspect ratio, HI-RES, video resolution, or recording ends
    LaunchedEffect(
        hasCameraPermission,
        state.isFrontCamera,
        state.selectedRearLensIndex,
        state.isVideoActive,
        state.effectiveAspectRatio,
        state.videoResolution,
        state.activeMoreSubMode == MoreSubMode.HI_RES,
        state.isRecording
    ) {
        if (hasCameraPermission && !state.isRecording) {
            cameraEngine.bindCamera(
                lifecycleOwner = lifecycleOwner,
                previewView = previewView,
                state = state,
                onCapsDiscovered = viewModel::updateHardwareCaps,
                onError = viewModel::showToast
            )
        }
    }

    // Apply live camera controls whenever parameters change (without rebinding!)
    LaunchedEffect(
        hasCameraPermission,
        state.zoomRatio,
        state.flashMode,
        state.evValue,
        state.isoAuto,
        state.isoValue,
        state.shutterAuto,
        state.shutterSpeedDenom,
        state.focusAuto,
        state.focusValue,
        state.wbAuto,
        state.wbKelvin,
        state.videoFrameRate,
        state.settings.videoStabilization,
        state.settings.hdrEnabled,
        state.actionModeEnabled,
        state.activeMoreSubMode
    ) {
        if (hasCameraPermission) {
            cameraEngine.applyLiveControls(state)
        }
    }

    val latestState by rememberUpdatedState(state)
    val triggerCapture: () -> Unit = {
        val s = latestState
        if (!hasCameraPermission) {
            permissionLauncher.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
        } else if (s.countdownSec > 0) {
            viewModel.cancelCountdown()
        } else if (s.isVideoActive) {
            if (s.isRecording) {
                cameraEngine.stopVideoRecording(playSound = s.settings.shutterSound)
                viewModel.onRecordingStopped()
            } else {
                cameraEngine.startVideoRecording(
                    lifecycleOwner = lifecycleOwner,
                    state = s,
                    hasAudioPermission = hasAudioPermission,
                    onStarted = viewModel::onRecordingStarted,
                    onSaved = viewModel::onMediaSaved,
                    onError = { err ->
                        viewModel.onRecordingStopped()
                        viewModel.showToast(err)
                    }
                )
            }
        } else if (!s.isProcessingCapture) {
            viewModel.triggerCaptureFlash()
            viewModel.startCountdown(s.timerOption.seconds) {
                cameraEngine.captureForActiveMode(
                    state = latestState,
                    onProcessingChanged = viewModel::setProcessingCapture,
                    onSaved = viewModel::onMediaSaved,
                    onError = viewModel::showToast
                )
            }
        }
    }

    LaunchedEffect(Unit) {
        onRegisterShutterTrigger(triggerCapture)
    }

    // Poll real-time blurred backdrop ONLY when a frosted glass panel is open
    val glassPanelVisible = state.activePanel in setOf(
        ActivePanel.EV,
        ActivePanel.ZOOM_DIAL,
        ActivePanel.QUICK_SETTINGS,
        ActivePanel.VIDEO_QUALITY,
        ActivePanel.ASPECT_PICKER,
        ActivePanel.TIMER_PICKER,
        ActivePanel.SHOOTING_PICKER,
        ActivePanel.PORTRAIT_BLUR_PICKER,
        ActivePanel.NIGHT_FRAMES_PICKER,
        ActivePanel.PRO_SLIDER,
        ActivePanel.INFO_OVERLAY,
        ActivePanel.MODE_EDITOR
    ) || (state.primaryMode == PrimaryMode.MORE && state.activeMoreSubMode == null)

    LiveBackdropUpdater(
        backdropState = backdropState,
        active = hasCameraPermission && glassPanelVisible && !state.isSettingsOpen,
        fps = 18
    )

    // Back press closes active floating panel first
    BackHandler(enabled = !state.isSettingsOpen && state.activePanel != ActivePanel.NONE) {
        viewModel.closePanel()
    }

    // Full-screen Settings transition (Screenshot 1)
    AnimatedContent(
        targetState = state.isSettingsOpen,
        transitionSpec = {
            fadeIn(tween(200)) togetherWith fadeOut(tween(180))
        },
        label = "camera_settings_switch"
    ) { settingsOpen ->
        if (settingsOpen) {
            SettingsScreen(
                settings = state.settings,
                activeTab = state.activeSettingsTab,
                onTabSelected = viewModel::setSettingsTab,
                onUpdateSettings = viewModel::updateSettings,
                onResetDefaults = viewModel::resetSettingsDefaults,
                onBack = viewModel::closeSettings
            )
        } else {
            CameraMainViewport(
                state = state,
                hasCameraPermission = hasCameraPermission,
                previewView = previewView,
                backdropState = backdropState,
                viewModel = viewModel,
                onGrantPermission = {
                    permissionLauncher.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
                },
                onOpenAppSettings = {
                    runCatching {
                        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                            data = Uri.fromParts("package", context.packageName, null)
                        }
                        context.startActivity(intent)
                    }
                },
                onFocusTap = { x, y ->
                    if (hasCameraPermission) {
                        cameraEngine.focusAt(previewView, x, y)
                        viewModel.showFocusPoint(x, y)
                        if (state.settings.touchToCapture && !state.isVideoActive && state.activePanel == ActivePanel.NONE) {
                            triggerCapture()
                        }
                    }
                },
                onShutterClick = triggerCapture,
                onGalleryClick = {
                    val uri = state.lastCapturedUri
                    if (uri != null) {
                        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(uri, if (uri.toString().contains("video")) "video/*" else "image/*")
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        runCatching { context.startActivity(viewIntent) }.onFailure {
                            galleryPickerLauncher.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
                            )
                        }
                    } else {
                        galleryPickerLauncher.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
                        )
                    }
                }
            )
        }
    }
}

@Composable
private fun CameraMainViewport(
    state: CameraUiState,
    hasCameraPermission: Boolean,
    previewView: PreviewView,
    backdropState: LiveBackdropState,
    viewModel: CameraViewModel,
    onGrantPermission: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onFocusTap: (Float, Float) -> Unit,
    onShutterClick: () -> Unit,
    onGalleryClick: () -> Unit
) {
    val isVideo = state.isVideoActive
    val isPro = state.isProActive
    val isMoreSheet = state.primaryMode == PrimaryMode.MORE && state.activeMoreSubMode == null
    val infoCd = stringResource(R.string.cd_info)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(PureBlack)
            .windowInsetsPadding(WindowInsets.statusBars)
            .navigationBarsPadding()
            .testTag("camera_main_screen")
    ) {
        if (!isVideo) {
            // Pure black Top Bar above 4:3 preview (Screenshots 2, 4, 5, 6, 7, 8, 9)
            Spacer(modifier = Modifier.height(6.dp))
            TopControlBar(
                state = state,
                onFlashTogglePanel = { viewModel.togglePanel(ActivePanel.FLASH) },
                onFlashSelected = viewModel::setFlashMode,
                onEvTogglePanel = { viewModel.togglePanel(ActivePanel.EV) },
                onLensScanClick = {
                    viewModel.showToast("Point at text or QR code to scan")
                },
                onQuickSettingsToggle = { viewModel.togglePanel(ActivePanel.QUICK_SETTINGS) },
                onVideoQualityToggle = { viewModel.togglePanel(ActivePanel.VIDEO_QUALITY) }
            )
            Spacer(modifier = Modifier.height(6.dp))
        }

        // Main preview + floating frosted glass overlays region
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(PureBlack)
        ) {
            // Preview geometry: Video uses full available height (16:9 feel per Screenshots 3 & 10),
            // Photo/Pro/Portrait uses crisp 4:3 centered frame matching Screenshots 2, 4, 5, 7, 8, 9.
            val previewModifier = when {
                isVideo -> Modifier.fillMaxSize()
                state.effectiveAspectRatio == AspectRatioOption.FULL -> Modifier.fillMaxSize()
                else -> Modifier
                    .fillMaxWidth()
                    .aspectRatio(state.effectiveAspectRatio.ratio)
                    .align(Alignment.Center)
            }

            Box(
                modifier = previewModifier
                    .clip(RoundedCornerShape(if (isVideo) 0.dp else 0.dp))
                    .onGloballyPositioned { coords ->
                        backdropState.previewBoundsInRoot = Rect(
                            offset = coords.positionInRoot(),
                            size = Size(coords.size.width.toFloat(), coords.size.height.toFloat())
                        )
                    }
                    .pointerInput(state.activePanel, isMoreSheet) {
                        detectTapGestures { offset ->
                            if (state.activePanel != ActivePanel.NONE) {
                                viewModel.closePanel()
                            } else if (!isMoreSheet) {
                                onFocusTap(offset.x, offset.y)
                            }
                        }
                    }
                    .pointerInput(state.zoomRatio) {
                        detectTransformGestures { _, _, zoomChange, _ ->
                            if (zoomChange != 1f) {
                                viewModel.setZoomRatio(state.zoomRatio * zoomChange)
                            }
                        }
                    }
                    .pointerInput(state.activeMoreSubMode) {
                        if (state.activeMoreSubMode == MoreSubMode.TILT_SHIFT) {
                            detectVerticalDragGestures { change, _ ->
                                val pos = (change.position.y / size.height).coerceIn(0.2f, 0.8f)
                                viewModel.updateTiltShiftPos(pos)
                            }
                        }
                    }
            ) {
                if (hasCameraPermission) {
                    AndroidView(
                        factory = { previewView },
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    PermissionEmptyView(
                        onGrant = onGrantPermission,
                        onOpenSettings = onOpenAppSettings
                    )
                }

                // Composition assistance grid
                CompositionGridOverlay(grid = state.settings.compositionGrid)

                // Tilt-Shift band overlay
                if (state.activeMoreSubMode == MoreSubMode.TILT_SHIFT) {
                    TiltShiftOverlay(focusPos = state.tiltShiftPos)
                }

                // Watermark badge if enabled in Settings
                if (state.settings.watermarkEnabled && !isMoreSheet) {
                    Text(
                        text = state.settings.watermarkText,
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.Medium,
                        fontSize = 11.sp,
                        color = Color(0xCCFFFFFF),
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(start = 14.dp, bottom = if (isPro) 68.dp else 52.dp)
                    )
                }

                // Capture flash blink
                androidx.compose.animation.AnimatedVisibility(
                    visible = state.isCapturingFlash,
                    enter = fadeIn(tween(30)),
                    exit = fadeOut(tween(110))
                ) {
                    Box(modifier = Modifier.fillMaxSize().background(Color(0x55FFFFFF)))
                }

                // Focus reticle animation
                state.focusPoint?.let { fp ->
                    FocusReticle(x = fp.x, y = fp.y, triggerKey = fp.key)
                }

                // Timer countdown overlay
                if (state.countdownSec > 0) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = state.countdownSec.toString(),
                            fontFamily = JakartaFontFamily,
                            fontWeight = FontWeight.Bold,
                            fontSize = 76.sp,
                            color = PrimaryWhite
                        )
                    }
                }

                // PRO info icon (top-right inside preview, Screenshot 2 — hidden in PRO_VIDEO to avoid colliding with 1080·30 pill)
                if (isPro && !isVideo && !isMoreSheet) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(top = 12.dp, end = 12.dp)
                            .size(48.dp)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = { viewModel.togglePanel(ActivePanel.INFO_OVERLAY) }
                            )
                            .semantics { contentDescription = infoCd }
                            .testTag("pro_info_button"),
                        contentAlignment = Alignment.Center
                    ) {
                        InfoCircleIcon(color = PrimaryWhite, size = 25.dp)
                    }
                }

                // Video Top Bar / VideoQualityPanel overlays directly on the live 16:9 preview (Screenshots 3 & 10)
                if (isVideo) {
                    AnimatedContent(
                        targetState = state.activePanel == ActivePanel.VIDEO_QUALITY,
                        transitionSpec = {
                            (fadeIn(tween(180)) + scaleIn(
                                initialScale = 0.84f,
                                transformOrigin = TransformOrigin(0.5f, 0f),
                                animationSpec = spring(
                                    dampingRatio = Spring.DampingRatioMediumBouncy,
                                    stiffness = Spring.StiffnessMediumLow
                                )
                            ) + slideInVertically(
                                animationSpec = spring(
                                    dampingRatio = Spring.DampingRatioMediumBouncy,
                                    stiffness = Spring.StiffnessMediumLow
                                )
                            ) { -it / 4 }) togetherWith (fadeOut(tween(130)) + scaleOut(
                                targetScale = 0.88f,
                                transformOrigin = TransformOrigin(0.5f, 0f)
                            ))
                        },
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .fillMaxWidth()
                            .padding(top = 8.dp),
                        label = "video_top_overlay"
                    ) { qualityOpen ->
                        if (qualityOpen) {
                            VideoQualityPanel(
                                resolution = state.videoResolution,
                                frameRate = state.videoFrameRate,
                                caps = state.hardwareCaps,
                                backdropState = backdropState,
                                onSelectResolution = viewModel::setVideoResolution,
                                onSelectFrameRate = viewModel::setVideoFrameRate,
                                onSwipeUpDismiss = viewModel::closePanel
                            )
                        } else {
                            TopControlBar(
                                state = state,
                                onFlashTogglePanel = { viewModel.togglePanel(ActivePanel.FLASH) },
                                onFlashSelected = viewModel::setFlashMode,
                                onEvTogglePanel = { viewModel.togglePanel(ActivePanel.EV) },
                                onLensScanClick = { viewModel.showToast("Point at text or QR code") },
                                onQuickSettingsToggle = { viewModel.togglePanel(ActivePanel.QUICK_SETTINGS) },
                                onVideoQualityToggle = { viewModel.togglePanel(ActivePanel.VIDEO_QUALITY) }
                            )
                        }
                    }
                }

                // Hardware info popover (PRO mode) with bouncy pop-in
                androidx.compose.animation.AnimatedVisibility(
                    visible = state.activePanel == ActivePanel.INFO_OVERLAY,
                    enter = fadeIn(tween(160)) + scaleIn(
                        initialScale = 0.80f,
                        animationSpec = spring(
                            dampingRatio = Spring.DampingRatioMediumBouncy,
                            stiffness = Spring.StiffnessMediumLow
                        )
                    ),
                    exit = fadeOut(tween(120)) + scaleOut(targetScale = 0.85f),
                    modifier = Modifier.align(Alignment.Center)
                ) {
                    CameraInfoOverlay(
                        caps = state.hardwareCaps,
                        backdropState = backdropState,
                        onDismiss = viewModel::closePanel
                    )
                }

                // Subtle transient status toast pill
                androidx.compose.animation.AnimatedVisibility(
                    visible = state.statusToast != null,
                    enter = fadeIn(tween(160)),
                    exit = fadeOut(tween(180)),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = if (isVideo) 72.dp else 18.dp)
                ) {
                    state.statusToast?.let { msg ->
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(Color(0xB818181A))
                                .border(0.6.dp, Color(0x2AFFFFFF), CircleShape)
                                .padding(horizontal = 16.dp, vertical = 8.dp)
                        ) {
                            Text(
                                text = msg,
                                fontFamily = InterFontFamily,
                                fontWeight = FontWeight.Medium,
                                fontSize = 12.5.sp,
                                color = PrimaryWhite
                            )
                        }
                    }
                }

                // Multi-frame / computational capture processing indicator
                androidx.compose.animation.AnimatedVisibility(
                    visible = state.isProcessingCapture,
                    enter = fadeIn(tween(120)),
                    exit = fadeOut(tween(150)),
                    modifier = Modifier
                        .align(Alignment.Center)
                ) {
                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(Color(0xC8141518))
                            .border(0.75.dp, Color(0x30FFFFFF), CircleShape)
                            .padding(horizontal = 18.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        CircularProgressIndicator(
                            color = AccentOrange,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = if (state.activeMoreSubMode == MoreSubMode.NIGHT) "Processing Night burst…" else "Processing…",
                            fontFamily = InterFontFamily,
                            fontWeight = FontWeight.Medium,
                            fontSize = 13.sp,
                            color = PrimaryWhite
                        )
                    }
                }

                // Bottom preview controls when NOT showing Quick Settings / MORE / EV / Zoom Dial
                if (!isMoreSheet) {
                    Column(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        // Video mode overlays zoom + shutter right on top of the 16:9 preview (Screenshots 3 & 10)
                        val videoHideDeck = state.activePanel in setOf(
                            ActivePanel.QUICK_SETTINGS,
                            ActivePanel.ASPECT_PICKER,
                            ActivePanel.TIMER_PICKER,
                            ActivePanel.SHOOTING_PICKER,
                            ActivePanel.PORTRAIT_BLUR_PICKER,
                            ActivePanel.NIGHT_FRAMES_PICKER
                        )
                        if (isVideo && !videoHideDeck) {
                            AnimatedContent(
                                targetState = state.activePanel == ActivePanel.ZOOM_DIAL,
                                transitionSpec = {
                                    (fadeIn(tween(170)) + scaleIn(
                                        initialScale = 0.78f,
                                        transformOrigin = TransformOrigin(0.5f, 1f),
                                        animationSpec = spring(
                                            dampingRatio = Spring.DampingRatioMediumBouncy,
                                            stiffness = Spring.StiffnessMediumLow
                                        )
                                    )) togetherWith (fadeOut(tween(120)) + scaleOut(
                                        targetScale = 0.85f,
                                        transformOrigin = TransformOrigin(0.5f, 1f)
                                    ))
                                },
                                label = "video_zoom_transition"
                            ) { dialOpen ->
                                if (dialOpen) {
                                    ZoomArcDialPanel(
                                        zoomRatio = state.zoomRatio,
                                        minZoom = state.hardwareCaps.minZoom,
                                        maxZoom = state.hardwareCaps.maxZoom,
                                        backdropState = backdropState,
                                        onZoomChange = viewModel::setZoomRatio
                                    )
                                } else {
                                    ZoomSelectorRow(
                                        zoomRatio = state.zoomRatio,
                                        minZoom = state.hardwareCaps.minZoom,
                                        maxZoom = state.hardwareCaps.maxZoom,
                                        onSelectZoom = viewModel::setZoomRatio,
                                        onOpenDial = { viewModel.togglePanel(ActivePanel.ZOOM_DIAL) }
                                    )
                                }
                            }

                            if (state.activeMoreSubMode == MoreSubMode.PRO_VIDEO) {
                                androidx.compose.animation.AnimatedVisibility(
                                    visible = state.activePanel == ActivePanel.PRO_SLIDER,
                                    enter = fadeIn(tween(160)) + scaleIn(
                                        initialScale = 0.84f,
                                        transformOrigin = TransformOrigin(0.5f, 1f),
                                        animationSpec = spring(
                                            dampingRatio = Spring.DampingRatioMediumBouncy,
                                            stiffness = Spring.StiffnessMediumLow
                                        )
                                    ) + slideInVertically { it / 3 },
                                    exit = fadeOut(tween(120)) + slideOutVertically { it / 3 }
                                ) {
                                    ProValueSliderPanel(
                                        state = state,
                                        backdropState = backdropState,
                                        onToggleAuto = viewModel::toggleProAuto,
                                        onChangeIso = viewModel::setProIso,
                                        onChangeShutterDenom = viewModel::setProShutterDenom,
                                        onChangeEv = viewModel::setEvValue,
                                        onChangeFocus = viewModel::setProFocus,
                                        onChangeWb = viewModel::setProWb
                                    )
                                }
                                ProControlStrip(
                                    state = state,
                                    sliderOpen = state.activePanel == ActivePanel.PRO_SLIDER,
                                    onSelectParam = viewModel::selectProParam,
                                    onResetAll = viewModel::resetAllProParams
                                )
                            }

                            Spacer(modifier = Modifier.height(6.dp))
                            ShutterDeck(
                                state = state,
                                onGalleryClick = onGalleryClick,
                                onShutterClick = onShutterClick,
                                onSwitchCamera = viewModel::switchCamera
                            )
                            Spacer(modifier = Modifier.height(14.dp))
                        } else if (!isVideo) {
                            // PHOTO / PRO / PORTRAIT bottom overlays inside 4:3 preview with bouncy expand transitions
                            AnimatedContent(
                                targetState = state.activePanel,
                                transitionSpec = {
                                    (fadeIn(tween(170)) + scaleIn(
                                        initialScale = 0.80f,
                                        transformOrigin = TransformOrigin(0.5f, 1f),
                                        animationSpec = spring(
                                            dampingRatio = Spring.DampingRatioMediumBouncy,
                                            stiffness = Spring.StiffnessMediumLow
                                        )
                                    ) + slideInVertically(
                                        animationSpec = spring(
                                            dampingRatio = Spring.DampingRatioMediumBouncy,
                                            stiffness = Spring.StiffnessMediumLow
                                        )
                                    ) { it / 4 }) togetherWith (fadeOut(tween(115)) + scaleOut(
                                        targetScale = 0.86f,
                                        transformOrigin = TransformOrigin(0.5f, 1f)
                                    ))
                                },
                                label = "bottom_preview_control_transition"
                            ) { panel ->
                                when (panel) {
                                    ActivePanel.EV -> {
                                        val minEv = state.hardwareCaps.evMinIndex * state.hardwareCaps.evStep
                                        val maxEv = state.hardwareCaps.evMaxIndex * state.hardwareCaps.evStep
                                        ExposureSliderPanel(
                                            evValue = state.evValue,
                                            minEv = minEv,
                                            maxEv = maxEv,
                                            backdropState = backdropState,
                                            onEvChange = viewModel::setEvValue,
                                            onReset = viewModel::resetEv,
                                            modifier = Modifier.padding(bottom = 12.dp)
                                        )
                                    }

                                    ActivePanel.ZOOM_DIAL -> {
                                        ZoomArcDialPanel(
                                            zoomRatio = state.zoomRatio,
                                            minZoom = state.hardwareCaps.minZoom,
                                            maxZoom = state.hardwareCaps.maxZoom,
                                            backdropState = backdropState,
                                            onZoomChange = viewModel::setZoomRatio
                                        )
                                    }

                                    ActivePanel.PRO_SLIDER -> {
                                        ProValueSliderPanel(
                                            state = state,
                                            backdropState = backdropState,
                                            onToggleAuto = viewModel::toggleProAuto,
                                            onChangeIso = viewModel::setProIso,
                                            onChangeShutterDenom = viewModel::setProShutterDenom,
                                            onChangeEv = viewModel::setEvValue,
                                            onChangeFocus = viewModel::setProFocus,
                                            onChangeWb = viewModel::setProWb,
                                            modifier = Modifier.padding(bottom = 6.dp)
                                        )
                                    }

                                    ActivePanel.NONE, ActivePanel.FLASH -> {
                                        ZoomSelectorRow(
                                            zoomRatio = state.zoomRatio,
                                            minZoom = state.hardwareCaps.minZoom,
                                            maxZoom = state.hardwareCaps.maxZoom,
                                            onSelectZoom = viewModel::setZoomRatio,
                                            onOpenDial = { viewModel.togglePanel(ActivePanel.ZOOM_DIAL) },
                                            modifier = Modifier.padding(bottom = if (isPro) 2.dp else 8.dp)
                                        )
                                    }

                                    else -> Spacer(modifier = Modifier.height(1.dp))
                                }
                            }

                            if (isPro) {
                                ProControlStrip(
                                    state = state,
                                    sliderOpen = state.activePanel == ActivePanel.PRO_SLIDER,
                                    onSelectParam = viewModel::selectProParam,
                                    onResetAll = viewModel::resetAllProParams
                                )
                            }
                        }
                    }
                }
            }

            // Floating Frosted Glass Overlays with bouncy expand animations anchored to bottom edge!
            val bouncyEnter = fadeIn(tween(180)) +
                scaleIn(
                    initialScale = 0.78f,
                    transformOrigin = TransformOrigin(0.5f, 1f),
                    animationSpec = spring(
                        dampingRatio = Spring.DampingRatioMediumBouncy,
                        stiffness = Spring.StiffnessMediumLow
                    )
                ) +
                slideInVertically(
                    animationSpec = spring(
                        dampingRatio = Spring.DampingRatioMediumBouncy,
                        stiffness = Spring.StiffnessMediumLow
                    )
                ) { it / 3 }
            val snappyExit = fadeOut(tween(130)) +
                scaleOut(targetScale = 0.84f, transformOrigin = TransformOrigin(0.5f, 1f)) +
                slideOutVertically { it / 4 }

            androidx.compose.animation.AnimatedVisibility(
                visible = isMoreSheet,
                enter = bouncyEnter,
                exit = snappyExit,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 4.dp)
            ) {
                MoreModesPanel(
                    backdropState = backdropState,
                    onSelectSubMode = viewModel::selectMoreSubMode
                )
            }

            androidx.compose.animation.AnimatedVisibility(
                visible = state.activePanel == ActivePanel.QUICK_SETTINGS,
                enter = bouncyEnter,
                exit = snappyExit,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 12.dp)
            ) {
                QuickSettingsPanel(
                    state = state,
                    backdropState = backdropState,
                    onAspectRatioClick = { viewModel.togglePanel(ActivePanel.ASPECT_PICKER) },
                    onHdrToggle = viewModel::toggleHdrEnabled,
                    onActionModeToggle = viewModel::toggleActionMode,
                    onTimerClick = { viewModel.togglePanel(ActivePanel.TIMER_PICKER) },
                    onShootingMethodsClick = { viewModel.togglePanel(ActivePanel.SHOOTING_PICKER) },
                    onStabilizationToggle = viewModel::toggleVideoStabilization,
                    onLowLightVideoToggle = viewModel::toggleLowLightVideoBoost,
                    onGridCycle = viewModel::cycleCompositionGrid,
                    onAudioToggle = viewModel::toggleRecordAudio,
                    onRawToggle = viewModel::toggleSaveRawInPro,
                    onPortraitBlurClick = { viewModel.togglePanel(ActivePanel.PORTRAIT_BLUR_PICKER) },
                    onNightFramesClick = { viewModel.togglePanel(ActivePanel.NIGHT_FRAMES_PICKER) },
                    onNightTripodToggle = viewModel::toggleNightTripodMode,
                    onSettingsClick = viewModel::openSettings,
                    onSwipeDownDismiss = viewModel::closePanel
                )
            }

            // Inline sub-pickers for Quick Settings options with bouncy pop-up
            androidx.compose.animation.AnimatedVisibility(
                visible = state.activePanel == ActivePanel.ASPECT_PICKER,
                enter = bouncyEnter,
                exit = snappyExit,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp)
            ) {
                GlassChipPickerPanel(
                    title = stringResource(R.string.quick_aspect_ratio),
                    options = AspectRatioOption.entries.map { it.label to (it == state.aspectRatio) },
                    backdropState = backdropState,
                    onSelect = { idx -> viewModel.setAspectRatio(AspectRatioOption.entries[idx]) }
                )
            }

            androidx.compose.animation.AnimatedVisibility(
                visible = state.activePanel == ActivePanel.TIMER_PICKER,
                enter = bouncyEnter,
                exit = snappyExit,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp)
            ) {
                GlassChipPickerPanel(
                    title = stringResource(R.string.quick_timer),
                    options = TimerOption.entries.map { it.label to (it == state.timerOption) },
                    backdropState = backdropState,
                    onSelect = { idx -> viewModel.setTimerOption(TimerOption.entries[idx]) }
                )
            }

            androidx.compose.animation.AnimatedVisibility(
                visible = state.activePanel == ActivePanel.SHOOTING_PICKER,
                enter = bouncyEnter,
                exit = snappyExit,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp)
            ) {
                GlassChipPickerPanel(
                    title = stringResource(R.string.quick_shooting_methods),
                    options = ShootingMethod.entries.map { it.label to (it == state.shootingMethod) },
                    backdropState = backdropState,
                    onSelect = { idx -> viewModel.setShootingMethod(ShootingMethod.entries[idx]) }
                )
            }

            androidx.compose.animation.AnimatedVisibility(
                visible = state.activePanel == ActivePanel.PORTRAIT_BLUR_PICKER,
                enter = bouncyEnter,
                exit = snappyExit,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp)
            ) {
                val levels = listOf("Off" to 0.0f, "Light" to 0.35f, "Medium" to 0.65f, "Strong" to 1.0f)
                GlassChipPickerPanel(
                    title = stringResource(R.string.quick_blur_level),
                    options = levels.map { (lbl, value) ->
                        lbl to (kotlin.math.abs(state.portraitBlurLevel - value) < 0.16f)
                    },
                    backdropState = backdropState,
                    onSelect = { idx -> viewModel.setPortraitBlurLevel(levels[idx].second) }
                )
            }

            androidx.compose.animation.AnimatedVisibility(
                visible = state.activePanel == ActivePanel.NIGHT_FRAMES_PICKER,
                enter = bouncyEnter,
                exit = snappyExit,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp)
            ) {
                val counts = listOf(3, 5, 7)
                GlassChipPickerPanel(
                    title = stringResource(R.string.quick_night_frames),
                    options = counts.map { c -> "$c frames" to (state.nightBurstFrames == c) },
                    backdropState = backdropState,
                    onSelect = { idx -> viewModel.setNightBurstFrames(counts[idx]) }
                )
            }

            // Mode Editor sheet opened by pencil icon on MORE (Screenshot 6)
            androidx.compose.animation.AnimatedVisibility(
                visible = state.activePanel == ActivePanel.MODE_EDITOR,
                enter = bouncyEnter,
                exit = snappyExit,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp)
            ) {
                ModeEditorPanel(
                    modes = state.primaryModeOrder,
                    backdropState = backdropState,
                    onMove = viewModel::reorderPrimaryMode,
                    onDone = viewModel::closePanel
                )
            }
        }

        // Bottom black Shutter Deck with smooth animated hide behind Quick Settings / sub-pickers
        val showBottomDeck = !isVideo && !isMoreSheet && state.activePanel !in setOf(
            ActivePanel.QUICK_SETTINGS,
            ActivePanel.ASPECT_PICKER,
            ActivePanel.TIMER_PICKER,
            ActivePanel.SHOOTING_PICKER,
            ActivePanel.PORTRAIT_BLUR_PICKER,
            ActivePanel.NIGHT_FRAMES_PICKER
        )
        AnimatedVisibility(
            visible = showBottomDeck,
            enter = fadeIn(tween(170)) + expandVertically(
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioLowBouncy,
                    stiffness = Spring.StiffnessMediumLow
                )
            ),
            exit = fadeOut(tween(120)) + shrinkVertically()
        ) {
            Column {
                Spacer(modifier = Modifier.height(14.dp))
                ShutterDeck(
                    state = state,
                    onGalleryClick = onGalleryClick,
                    onShutterClick = onShutterClick,
                    onSwitchCamera = viewModel::switchCamera
                )
                Spacer(modifier = Modifier.height(14.dp))
            }
        }

        // Bottom Mode Navigation Bar — swipe UP opens the 6-dot Quick Settings menu with bouncy expand!
        ModeSelectorRow(
            modes = state.primaryModeOrder,
            selectedMode = state.primaryMode,
            activeMoreSubMode = state.activeMoreSubMode,
            onSelectMode = viewModel::selectPrimaryMode,
            onEditModesClick = { viewModel.togglePanel(ActivePanel.MODE_EDITOR) },
            onSwipeUpOpenMenu = {
                if (state.activePanel != ActivePanel.QUICK_SETTINGS) {
                    viewModel.togglePanel(ActivePanel.QUICK_SETTINGS)
                }
            },
            onSwipeDownCloseMenu = {
                if (state.activePanel != ActivePanel.NONE) {
                    viewModel.closePanel()
                }
            }
        )
    }
}

@Composable
private fun FocusReticle(x: Float, y: Float, triggerKey: Long) {
    val scale = remember(triggerKey) { Animatable(1.52f) }
    LaunchedEffect(triggerKey) {
        scale.animateTo(
            targetValue = 1.0f,
            animationSpec = spring(
                dampingRatio = Spring.DampingRatioMediumBouncy,
                stiffness = Spring.StiffnessMedium
            )
        )
    }
    Canvas(modifier = Modifier.fillMaxSize()) {
        val r = 28.dp.toPx() * scale.value
        drawCircle(
            color = AccentOrange,
            radius = r,
            center = Offset(x, y),
            style = Stroke(width = 1.7.dp.toPx())
        )
        drawCircle(
            color = AccentOrange,
            radius = 2.6.dp.toPx(),
            center = Offset(x, y)
        )
    }
}

@Composable
private fun PermissionEmptyView(
    onGrant: () -> Unit,
    onOpenSettings: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0A0A0C))
            .padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier
                .size(64.dp)
                .clip(CircleShape)
                .background(Color(0xFF1C1C1E)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Rounded.CameraAlt,
                contentDescription = null,
                tint = AccentOrange,
                modifier = Modifier.size(30.dp)
            )
        }
        Spacer(modifier = Modifier.height(18.dp))
        Text(
            text = stringResource(R.string.permission_camera_title),
            fontFamily = JakartaFontFamily,
            fontWeight = FontWeight.SemiBold,
            fontSize = 18.sp,
            color = PrimaryWhite,
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.permission_camera_desc),
            fontFamily = InterFontFamily,
            fontSize = 13.5.sp,
            color = MutedGrey,
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(22.dp))
        Button(
            onClick = onGrant,
            colors = ButtonDefaults.buttonColors(containerColor = AccentOrange, contentColor = PureBlack),
            shape = CircleShape
        ) {
            Text(
                text = stringResource(R.string.permission_grant),
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.SemiBold
            )
        }
        Spacer(modifier = Modifier.height(10.dp))
        Text(
            text = stringResource(R.string.permission_open_settings),
            fontFamily = InterFontFamily,
            fontSize = 13.sp,
            color = SubtleWhite,
            modifier = Modifier
                .clip(CircleShape)
                .clickable(onClick = onOpenSettings)
                .padding(horizontal = 14.dp, vertical = 8.dp)
        )
    }
}

@Composable
private fun ModeEditorPanel(
    modes: List<PrimaryMode>,
    backdropState: LiveBackdropState,
    onMove: (Int, Int) -> Unit,
    onDone: () -> Unit
) {
    FrostedGlassPanel(
        shape = RoundedCornerShape(28.dp),
        backdropState = backdropState,
        topTint = Color(0x66585B60),
        midTint = Color(0x9E26282D),
        bottomTint = Color(0xE0121316),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp)
            .testTag("mode_editor_panel")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Reorder Modes",
                    fontFamily = JakartaFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 16.sp,
                    color = PrimaryWhite
                )
                Text(
                    text = "Done",
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp,
                    color = AccentOrange,
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable(onClick = onDone)
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                )
            }
            modes.forEachIndexed { idx, mode ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(SettingsCardBg.copy(alpha = 0.72f))
                        .padding(start = 16.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = stringResource(mode.labelRes),
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.Medium,
                        fontSize = 14.sp,
                        color = PrimaryWhite
                    )
                    Row {
                        IconButton(
                            onClick = { onMove(idx, idx - 1) },
                            enabled = idx > 0
                        ) {
                            Icon(
                                Icons.Rounded.ArrowUpward,
                                contentDescription = "Move up",
                                tint = if (idx > 0) PrimaryWhite else MutedGrey.copy(alpha = 0.4f),
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        IconButton(
                            onClick = { onMove(idx, idx + 1) },
                            enabled = idx < modes.lastIndex
                        ) {
                            Icon(
                                Icons.Rounded.ArrowDownward,
                                contentDescription = "Move down",
                                tint = if (idx < modes.lastIndex) PrimaryWhite else MutedGrey.copy(alpha = 0.4f),
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}
