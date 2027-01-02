package com.example.ui.screens

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.view.Display
import android.view.Surface
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import android.util.Log
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.withFrameNanos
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
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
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
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import android.view.TextureView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.example.R
import com.example.camera.CameraEngine
import com.example.camera.GlLutPreviewView
import com.example.camera.InstantLensPreviewView
import com.example.camera.LogProfile
import com.example.camera.StartupProfiler
import com.example.camera.YuvPreviewView
import com.example.camera.MasterControlMode
import com.example.camera.UnifiedZoomController
import com.example.camera.UnifiedZoomMath
import com.example.camera.ZoomApplyThrottler
import com.example.camera.ZoomLensDescriptor
import com.example.camera.ZoomStopAnimationDurationMillis
import com.example.camera.ZoomStopAnimationEasing
import com.example.camera.ZoomTransitionFrame
import com.example.camera.interpolateZoomRatio
import com.example.camera.ultraWideMaxLocalZoom
import com.example.data.ActivePanel
import com.example.data.AspectRatioOption
import com.example.data.CameraUiState
import com.example.data.MoreSubMode
import com.example.data.PrimaryMode
import com.example.data.RearLensUiOption
import com.example.data.QuickMenuSource
import com.example.ui.CameraViewModel
import com.example.ui.components.AiExposureTeachingPanel
import com.example.ui.components.AiExposureViewfinderButton
import com.example.ui.components.CameraInfoOverlay
import com.example.ui.components.CompositionGridOverlay
import com.example.ui.components.ExposureSliderPanel
import com.example.ui.components.FaceBeautyPanel
import com.example.ui.components.FloatingPanelMotion
import com.example.ui.components.FrostedGlassPanel
import com.example.ui.components.HiResModeTogglePill
import com.example.ui.components.InfoCircleIcon
import com.example.ui.components.LiveBackdropState
import com.example.ui.components.LiveBackdropUpdater
import com.example.ui.components.LogProfilePanel
import com.example.ui.components.LutPickerPanel
import com.example.ui.components.MasterBottomPreviewRow
import com.example.ui.components.MasterFormatPickerPanel
import com.example.ui.components.MasterManualStrip
import com.example.ui.components.MasterShutterDeck
import com.example.ui.components.MasterStylePickerPanel
import com.example.ui.components.MasterTopBar
import com.example.ui.components.ModeSelectorRow
import com.example.ui.components.MoreModesPanelContent
import com.example.ui.components.MorphingGlassOverlay
import com.example.ui.components.PanoramaGuideOverlay
import com.example.ui.components.PortraitAperturePanel
import com.example.ui.components.PortraitBottomPreviewRow
import com.example.ui.components.PortraitShutterDeck
import com.example.ui.components.PortraitTopBar
import com.example.ui.components.ProControlStrip
import com.example.ui.components.ProValueSliderPanel
import com.example.ui.components.ProVideoModeControlStrip
import com.example.ui.components.QuickSettingsPanelContent
import com.example.ui.components.ShutterDeck
import com.example.ui.components.SixDotMenuIcon
import com.example.ui.components.TiltShiftOverlay
import com.example.ui.components.TopControlBar
import com.example.ui.components.VideoQualityPanelContent
import com.example.ui.components.ZoomArcDialPanel
import com.example.ui.components.ZoomSelectorRow
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.camera.GyroPanMode
import com.example.camera.POSITION_LOCK_CROP_ZOOM
import com.example.camera.SpecialVideoSessionEngine
import com.example.camera.TopOffPanPreset
import com.example.camera.TopOffPanPresetCodec
import com.example.camera.TopOffPresetController
import com.example.data.FlashMode
import com.example.data.VideoResolution
import com.example.ui.components.PositionLockShortcutButton
import com.example.ui.components.SpecialVideoLensSwitcher
import com.example.ui.components.SpecialVideoPreviewLayer
import com.example.ui.components.TopOffZoomOverlay
import com.example.ui.gallery.GalleryScreen
import com.example.ui.gallery.GalleryViewModel
import com.example.ui.theme.AccentOrange
import com.example.ui.theme.InterFontFamily
import com.example.ui.theme.JakartaFontFamily
import com.example.ui.theme.MutedGrey
import com.example.ui.theme.PrimaryWhite
import com.example.ui.theme.PureBlack
import com.example.ui.theme.SettingsCardBg
import com.example.ui.theme.SubtleWhite
import com.example.ui.theme.VideoGlassButtonBg

@Composable
fun CameraScreen(
    viewModel: CameraViewModel,
    onRegisterShutterTrigger: (() -> Unit) -> Unit
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val learnedAiProfiles by viewModel.learnedAiProfiles.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val cameraEngine = remember { CameraEngine(context.applicationContext) }
    val specialVideoEngine = remember { SpecialVideoSessionEngine(context.applicationContext) }
    val topOffController = remember { TopOffPresetController(context.applicationContext) }
    val galleryViewModel: GalleryViewModel = viewModel()
    var specialSurfaceReady by remember { mutableStateOf(false) }
    var specialWideFrameAvailable by remember { mutableStateOf(false) }
    var specialWideAvailable by remember { mutableStateOf(true) }
    var specialTeleAvailable by remember { mutableStateOf(state.settings.specialVideoVirtualTelephoto) }
    var specialPreviewScale by remember { mutableFloatStateOf(1.0f) }
    var specialLastStateSeq by remember { mutableLongStateOf(0L) }
    var specialSessionReleased by remember { mutableStateOf(true) }
    val specialMainTextureView = remember {
        TextureView(context).apply {
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surface: android.graphics.SurfaceTexture, width: Int, height: Int) {
                    specialSurfaceReady = true
                }
                override fun onSurfaceTextureSizeChanged(surface: android.graphics.SurfaceTexture, width: Int, height: Int) {
                    specialVideoEngine.onPreviewSurfaceSizeChanged(this@apply, isMain = true)
                }
                override fun onSurfaceTextureDestroyed(surface: android.graphics.SurfaceTexture): Boolean {
                    specialSurfaceReady = false
                    // Stop Camera2 before returning true so the HAL never writes into an abandoned BufferQueue.
                    specialVideoEngine.stopPreview()
                    return true
                }
                override fun onSurfaceTextureUpdated(surface: android.graphics.SurfaceTexture) = Unit
            }
        }
    }
    val specialWideTextureView = remember {
        TextureView(context).apply {
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surface: android.graphics.SurfaceTexture, width: Int, height: Int) {
                    specialVideoEngine.onWideSurfaceAvailable(this@apply)
                }
                override fun onSurfaceTextureSizeChanged(surface: android.graphics.SurfaceTexture, width: Int, height: Int) {
                    specialVideoEngine.onPreviewSurfaceSizeChanged(this@apply, isMain = false)
                }
                override fun onSurfaceTextureDestroyed(surface: android.graphics.SurfaceTexture): Boolean {
                    specialWideFrameAvailable = false
                    specialVideoEngine.onWideSurfaceDestroyed()
                    return true
                }
                override fun onSurfaceTextureUpdated(surface: android.graphics.SurfaceTexture) = Unit
            }
        }
    }
    val instantPhotoPreviewActive by cameraEngine.instantPhotoPreviewActive.collectAsStateWithLifecycle()
    val instantNativePreviewVisible by cameraEngine.instantNativePreviewVisible.collectAsStateWithLifecycle()
    val instantNativePreviewIsUltraWide by cameraEngine.instantNativePreviewIsUltraWide.collectAsStateWithLifecycle()
    val aiZoomDiagnostics by cameraEngine.aiZoomDiagnostics.collectAsStateWithLifecycle()
    val eisDiagnostics by cameraEngine.eisDiagnostics.collectAsStateWithLifecycle()
    val backdropState = remember { LiveBackdropState() }
    val previewView = remember {
        PreviewView(context).apply {
            // COMPATIBLE uses TextureView so live frames can be sampled smoothly for dynamic frosted glass blur
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }
    val glLutPreviewViewRef = remember { arrayOfNulls<GlLutPreviewView>(1) }
    val yuvPreviewViewRef = remember { arrayOfNulls<YuvPreviewView>(1) }
    val instantLensPreviewViewRef = remember { arrayOfNulls<InstantLensPreviewView>(1) }

    val needGlLutView = state.useGlLutPreview
    val needYuvView = state.isVideoActive || instantPhotoPreviewActive || state.settings.instantLensSwitchEnabled
    val needInstantLensView = (!state.isVideoActive && instantPhotoPreviewActive) || state.settings.instantLensSwitchEnabled

    val glLutPreviewView = if (needGlLutView || glLutPreviewViewRef[0] != null) {
        glLutPreviewViewRef[0] ?: GlLutPreviewView(context).also { glLutPreviewViewRef[0] = it }
    } else null
    val yuvPreviewView = if (needYuvView || yuvPreviewViewRef[0] != null) {
        yuvPreviewViewRef[0] ?: YuvPreviewView(context).also { yuvPreviewViewRef[0] = it }
    } else null
    val instantLensPreviewView = if (needInstantLensView || instantLensPreviewViewRef[0] != null) {
        instantLensPreviewViewRef[0] ?: InstantLensPreviewView(context).also { instantLensPreviewViewRef[0] = it }
    } else null
    LaunchedEffect(cameraEngine, yuvPreviewView, instantLensPreviewView) {
        if (yuvPreviewView != null) {
            cameraEngine.setYuvPreviewView(yuvPreviewView)
        }
        if (instantLensPreviewView != null) {
            cameraEngine.setInstantLensPreviewView(instantLensPreviewView)
        }
    }
    var cameraReadyEpoch by remember { mutableStateOf(0) }
    var panoStripBitmap by remember { mutableStateOf<Bitmap?>(null) }
    val latestState by rememberUpdatedState(state)

    LaunchedEffect(state.settings.aiZoomEnhanceEnabled, cameraReadyEpoch) {
        // Defer optional Real-ESRGAN warm-up until after the first live camera frame is ready.
        if (state.settings.aiZoomEnhanceEnabled && cameraReadyEpoch > 0) {
            cameraEngine.warmUpAiZoomEnhance()
        }
    }
    LaunchedEffect(aiZoomDiagnostics) {
        viewModel.updateAiZoomDiagnostics(aiZoomDiagnostics)
    }

    LaunchedEffect(
        state.isVideoActive,
        state.isRecording,
        state.zoomRatio,
        state.selectedRearLensIndex,
        state.isFrontCamera,
        state.evValue,
        state.flashMode,
        state.hardwareCaps,
        state.settings.aiAutoExposureEnabled
    ) {
        cameraEngine.updateLatestCameraUiState(state)
    }

    LaunchedEffect(learnedAiProfiles) {
        cameraEngine.aiAeController.loadProfiles(learnedAiProfiles)
    }

    LaunchedEffect(
        previewView, glLutPreviewView, yuvPreviewView, instantLensPreviewView,
        state.useGlLutPreview, state.isVideoActive, instantPhotoPreviewActive,
        instantNativePreviewVisible, instantNativePreviewIsUltraWide
    ) {
        backdropState.previewView = previewView
        backdropState.directTextureView = when {
            (state.isVideoActive || instantPhotoPreviewActive) && instantNativePreviewVisible ->
                instantLensPreviewView?.activeTextureView
            state.isVideoActive || instantPhotoPreviewActive -> yuvPreviewView
            state.useGlLutPreview -> glLutPreviewView
            else -> null
        }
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

    var requestedAudioThisSession by remember { mutableStateOf(false) }

    val startRecordingWithAudioState: (Boolean) -> Unit = { audioGranted ->
        val s = latestState
        if (s.specialVideoEnabled) {
            specialVideoEngine.startRecording(
                recordAudio = s.settings.recordAudio,
                hasAudioPermission = audioGranted,
                onStarted = { viewModel.onRecordingStarted() },
                onError = { err ->
                    viewModel.onRecordingStopped()
                    viewModel.showToast(err)
                }
            )
        } else {
            cameraEngine.startVideoRecording(
                lifecycleOwner = lifecycleOwner,
                state = s,
                hasAudioPermission = audioGranted,
                onStarted = viewModel::onRecordingStarted,
                onSaved = viewModel::onMediaSaved,
                onError = { err ->
                    viewModel.onRecordingStopped()
                    viewModel.showToast(err)
                }
            )
        }
    }

    val requiredGalleryPermissions = remember {
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
            )
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO
            )
            else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }
    val startupPermissions = remember(requiredGalleryPermissions) {
        arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO) + requiredGalleryPermissions
    }

    val startupPermissionsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        val camNow = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        val audNow = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val mediaGranted = requiredGalleryPermissions.any {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
        hasCameraPermission = camNow
        hasAudioPermission = audNow
        if (camNow) {
            cameraEngine.prewarmAsync()
        }
        if (mediaGranted) {
            galleryViewModel.refresh()
        }
    }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPermission = granted ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        if (hasCameraPermission) {
            cameraEngine.prewarmAsync()
        }
    }

    val audioPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasAudioPermission = granted ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (latestState.isVideoActive && !latestState.isRecording) {
            startRecordingWithAudioState(hasAudioPermission)
        }
    }

    // Refresh permissions on warm resume (e.g. after returning from Android Settings).
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val camNow = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                    PackageManager.PERMISSION_GRANTED
                val audNow = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
                if (camNow != hasCameraPermission) hasCameraPermission = camNow
                if (audNow != hasAudioPermission) hasAudioPermission = audNow
                if (camNow && cameraReadyEpoch > 0) {
                    StartupProfiler.markWarmResumeReady()
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Zero-permission Photo Picker for viewing captured photos safely per Play Policy
    val galleryPickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { /* User viewed or picked an item */ }

    // Zero-permission Document Picker for importing custom .cube 3D LUT files
    val cubeLutPickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val displayName = runCatching {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            }.getOrNull()
            viewModel.importCubeLut(uri, displayName)
        }
    }

    LaunchedEffect(Unit) {
        // Kick off background lens discovery + CameraX initialization immediately in parallel with frame 1.
        cameraEngine.prewarmAsync()
        // Wait until the camera home UI draws its very first frame before triggering any native dialog.
        withFrameNanos { }
        StartupProfiler.markFirstComposeFrame()
        val missingStartup = startupPermissions.filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missingStartup.isNotEmpty()) {
            startupPermissionsLauncher.launch(missingStartup.toTypedArray())
        }
    }

    LaunchedEffect(state.activeMoreSubMode) {
        if (state.activeMoreSubMode != MoreSubMode.PANO) {
            cameraEngine.clearPanoramaFrames()
            panoStripBitmap?.let { if (!it.isRecycled) it.recycle() }
            panoStripBitmap = null
        }
    }

    LaunchedEffect(state.settings.mirrorSelfie, state.isFrontCamera) {
        cameraEngine.updateMirrorPreference(state)
    }

    // Track live display rotation (including 90° <-> 270° flips where Configuration.orientation doesn't change)
    DisposableEffect(context) {
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                val rot = dm?.getDisplay(displayId)?.rotation ?: Surface.ROTATION_0
                if (displayId == Display.DEFAULT_DISPLAY) {
                    cameraEngine.updateDisplayRotation(rot, latestState)
                }
            }
        }
        dm?.registerDisplayListener(listener, null)
        cameraEngine.setDeviceOrientationTrackingEnabled(true)
        onDispose {
            cameraEngine.setDeviceOrientationTrackingEnabled(false)
            dm?.unregisterDisplayListener(listener)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            topOffController.stop()
            specialVideoEngine.release()
            panoStripBitmap?.let { if (!it.isRecycled) it.recycle() }
            panoStripBitmap = null
            glLutPreviewViewRef[0]?.release()
            cameraEngine.release()
        }
    }

    // Track active joystick drag so Compose state echoes never fight the live vsync pan loop.
    var isTopOffJoystickDragging by remember { mutableStateOf(false) }

    // Live Top-Off Zoom GPU uniforms (lock-free update for both preview and recorded MP4)
    LaunchedEffect(
        state.topOffZoomEnabled,
        state.topOffZoomFactor,
        state.topOffPanX,
        state.topOffPanY,
        state.topOffRollDegrees,
        state.isVideoActive,
        state.specialVideoEnabled,
        isTopOffJoystickDragging
    ) {
        val active = state.topOffZoomEnabled && state.isVideoActive && !state.specialVideoEnabled
        if (!active) {
            topOffController.stop()
        }
        // When Position Lock or manual joystick drag is active, high-frequency loops write panX/panY
        // directly to the GPU pipeline; skip re-pushing throttled Compose values to avoid jitter.
        if (!active || (!state.topOffPositionLockActive && !isTopOffJoystickDragging)) {
            cameraEngine.updateTopOffZoom(
                enabled = active && !state.topOffPositionLockActive,
                zoomRatio = state.topOffZoomFactor,
                panX = state.topOffPanX,
                panY = state.topOffPanY,
                rollDegrees = state.topOffRollDegrees
            )
        }
    }

    // Keep Special Video disabled if leaving Video mode or switching to front camera
    LaunchedEffect(state.isVideoActive, state.isFrontCamera) {
        if (state.specialVideoEnabled && (!state.isVideoActive || state.isFrontCamera)) {
            viewModel.setSpecialVideoEnabled(false)
        }
        if (state.topOffZoomEnabled && !state.isVideoActive) {
            viewModel.setTopOffZoomEnabled(false)
        }
    }

    LaunchedEffect(state.settings.specialVideoVirtualTelephoto) {
        specialVideoEngine.updateVirtualTelephoto(state.settings.specialVideoVirtualTelephoto)
    }

    // Bind Special Video multi-lens Camera2 session exclusively when enabled.
    // IMPORTANT: Never include state.isRecording or state.specialVideoFinalizing as keys here,
    // otherwise starting recording immediately restarts startPreview() and kills the encoders!
    LaunchedEffect(
        hasCameraPermission,
        state.specialVideoEnabled,
        state.isVideoActive,
        state.isFrontCamera,
        state.videoResolution,
        state.videoFrameRate,
        specialSurfaceReady,
        state.isGalleryOpen,
        state.isSettingsOpen
    ) {
        val wantSpecial = hasCameraPermission &&
            state.specialVideoEnabled &&
            state.isVideoActive &&
            !state.isFrontCamera &&
            !state.isGalleryOpen &&
            !state.isSettingsOpen
        if (wantSpecial) {
            if (specialVideoEngine.isRecording || specialVideoEngine.isFinalizing) {
                return@LaunchedEffect
            }
            if (!specialSurfaceReady || !specialMainTextureView.isAvailable) {
                return@LaunchedEffect
            }
            val pair = cameraEngine.resolveSpecialVideoPair(state.isFrontCamera)
            if (pair == null) {
                viewModel.setSpecialVideoEnabled(false)
                viewModel.showToast("Special Video requires rear 1× + 0.5× camera pair.")
                return@LaunchedEffect
            }
            specialSessionReleased = false
            cameraEngine.pauseForExternalSession()
            // Allow strict Camera2 HALs a short settle window after releasing the main device.
            kotlinx.coroutines.delay(50L)
            val preferredSize = when (state.videoResolution) {
                VideoResolution.RES_4K -> android.util.Size(1920, 1080)
                VideoResolution.RES_1080P -> android.util.Size(1920, 1080)
                VideoResolution.RES_720P -> android.util.Size(1280, 720)
            }
            val fps = state.videoFrameRate.value.coerceIn(24, 30)
            specialVideoEngine.startPreview(
                pair = pair,
                mainTextureView = specialMainTextureView,
                wideTextureView = specialWideTextureView,
                preferredSize = preferredSize,
                fps = fps,
                virtualTelephoto = state.settings.specialVideoVirtualTelephoto,
                stateListener = { sessionState ->
                    if (sessionState.stateSequence < specialLastStateSeq) return@startPreview
                    specialLastStateSeq = sessionState.stateSequence
                    specialWideAvailable = sessionState.wideAvailable
                    specialTeleAvailable = sessionState.teleAvailable
                    specialWideFrameAvailable = sessionState.wideHasLiveFrame
                    specialPreviewScale = sessionState.mainPreviewScale
                    viewModel.setSpecialVideoStatus(null)
                    viewModel.setSpecialVideoActiveLensZoom(sessionState.activeLens.zoomRatio)
                    viewModel.setSpecialVideoFinalizing(sessionState.isFinalizing, null)
                },
                errorListener = { err ->
                    viewModel.showToast(err)
                }
            )
        } else if (!specialVideoEngine.isRecording && !specialVideoEngine.isFinalizing &&
            !state.isRecording && !state.specialVideoFinalizing
        ) {
            specialVideoEngine.stopPreviewAndAwait()
            specialWideFrameAvailable = false
            specialPreviewScale = 1.0f
            viewModel.setSpecialVideoStatus(null)
            specialSessionReleased = true
        }
    }

    // Bind camera whenever lens, mode family, aspect ratio, HI-RES, video resolution, GL LUT routing, or recording ends
    LaunchedEffect(
        hasCameraPermission,
        state.isFrontCamera,
        state.selectedRearLensIndex,
        state.isVideoActive,
        state.effectiveAspectRatio,
        state.videoResolution,
        state.videoFrameRate,
        state.settings.videoStabilization,
        state.settings.instantLensSwitchEnabled,
        state.activeLogProfile,
        state.activeLutPreset?.id,
        state.settings.proVideoLutEnabled,
        state.settings.proVideoLutIntensity,
        state.settings.proVideoMonitoringLut,
        state.settings.proVideoBakedLut,
        state.settings.proVideo10BitHevc,
        state.activeMoreSubMode,
        state.timeLapseIntervalSec,
        state.isPortraitActive,
        state.useGlLutPreview,
        state.settings.mirrorSelfie,
        state.isRecording,
        state.specialVideoEnabled,
        specialSessionReleased,
        state.isGalleryOpen
    ) {
        if (hasCameraPermission && !state.isRecording && !state.specialVideoEnabled &&
            specialSessionReleased && !state.isGalleryOpen
        ) {
            cameraEngine.bindCamera(
                lifecycleOwner = lifecycleOwner,
                previewView = previewView,
                state = state,
                onCapsDiscovered = viewModel::updateHardwareCaps,
                onError = viewModel::showToast,
                glLutPreviewView = glLutPreviewView,
                yuvPreviewView = yuvPreviewView,
                onFacesDetected = viewModel::updateTrackedFaces,
                onLensSwitchFallback = viewModel::onLensSwitchFallback,
                onCameraReady = {
                    StartupProfiler.markFirstCameraReady()
                    StartupProfiler.markWarmResumeReady()
                    cameraReadyEpoch += 1
                }
            )
        }
    }

    // Zoom ratio is a live Camera2 control, not a camera-binding key. Keep it separate so
    // every animation/pinch frame reaches CameraX or the native hidden-lens repeating request
    // without tearing down and reopening the preview session.
    // Lens lifecycle is handled here; continuous zoom frames use the dedicated coalesced
    // Camera2/CameraX command below instead of replaying the whole control set twice.
    val unifiedZoomController = remember { UnifiedZoomController() }
    val zoomFrameScratch = remember { ZoomTransitionFrame() }
    var lastDirectDispatchedZoom by remember { mutableStateOf<Float?>(null) }

    LaunchedEffect(
        hasCameraPermission,
        state.selectedRearLensIndex,
        state.isFrontCamera,
        state.isRecording,
        state.specialVideoEnabled
    ) {
        if (hasCameraPermission && !state.specialVideoEnabled && !unifiedZoomController.isAnimating) {
            cameraEngine.applyLiveControls(state)
        }
    }

    LaunchedEffect(hasCameraPermission, state.zoomRatio, state.specialVideoEnabled) {
        if (!hasCameraPermission || state.specialVideoEnabled) return@LaunchedEffect
        // Skip duplicate dispatch when the unified zoom timeline or drag handler already sent
        // this exact zoom frame directly to CameraEngine.
        val lastDirect = lastDirectDispatchedZoom
        if (unifiedZoomController.isAnimating) return@LaunchedEffect
        if (lastDirect != null && UnifiedZoomMath.isApproximatelyEqual(lastDirect, state.zoomRatio)) {
            return@LaunchedEffect
        }
        lastDirectDispatchedZoom = state.zoomRatio
        cameraEngine.applyLiveZoom(state.zoomRatio)
    }

    // Experimental ~15 FPS on-device AI Auto Exposure & ground-consistent AWB loop (Video modes only).
    LaunchedEffect(
        hasCameraPermission,
        state.settings.aiAutoExposureEnabled,
        state.isVideoActive,
        cameraReadyEpoch
    ) {
        cameraEngine.configureAiAutoExposure(
            enabled = hasCameraPermission && state.settings.aiAutoExposureEnabled,
            state = latestState,
            onDecision = viewModel::onAiExposureDecision
        )
        if (!state.settings.aiAutoExposureEnabled || !state.isVideoActive) {
            if (latestState.aiAeTeachingActive) {
                viewModel.cancelAiExposureTeaching()
            }
        }
    }

    var wasTeachingAiAe by remember { mutableStateOf(false) }
    LaunchedEffect(state.aiAeTeachingActive, state.aiAeTeachingTargetEv) {
        if (state.aiAeTeachingActive) {
            wasTeachingAiAe = true
            cameraEngine.setAiExposureTeachingOverride(state.aiAeTeachingTargetEv, latestState)
        } else if (wasTeachingAiAe) {
            wasTeachingAiAe = false
            cameraEngine.setAiExposureTeachingOverride(null, latestState)
        }
    }

    // Push live LOG / LUT / Master Style / Portrait Face Beauty, Bokeh & Style updates with zero rebind
    LaunchedEffect(
        hasCameraPermission,
        state.isMasterMode,
        state.settings.masterStyleId,
        state.isPortraitActive,
        state.settings.portraitFaceBeautyLevel,
        state.portraitBlurLevel,
        state.settings.portraitBokehStyle,
        state.trackedFaces,
        state.activeLogProfile,
        state.settings.proVideo10BitHevc,
        state.settings.proVideoLutEnabled,
        state.settings.proVideoLutId,
        state.settings.proVideoLutIntensity,
        state.settings.proVideoMonitoringLut,
        state.settings.proVideoBakedLut,
        state.lutPresets,
        state.isYuvVideoActive,
        state.videoEdit
    ) {
        if (hasCameraPermission) {
            if (state.isYuvVideoActive) {
                cameraEngine.updateVideoEdit(state)
            }
            if (state.isPortraitActive) {
                cameraEngine.updatePortraitEffects(state)
            }
            if (state.useGlLutPreview && glLutPreviewView != null) {
                cameraEngine.updateGlLutPreview(glLutPreviewView, state)
            }
        }
    }

    // Apply live camera controls whenever parameters change (without rebinding!)
    LaunchedEffect(
        hasCameraPermission,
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
        state.apertureAuto,
        state.apertureValue,
        state.settings.masterControlMode,
        state.settings.masterAutoNight,
        state.videoFrameRate,
        state.settings.videoStabilization,
        state.settings.hdrEnabled,
        state.actionModeEnabled,
        state.activeMoreSubMode,
        state.specialVideoEnabled
    ) {
        if (hasCameraPermission && !state.specialVideoEnabled) {
            cameraEngine.applyLiveControls(state)
        }
    }

    LaunchedEffect(
        state.specialVideoEnabled,
        state.settings.videoStabilization,
        state.evValue,
        state.flashMode,
    ) {
        if (state.specialVideoEnabled) {
            specialVideoEngine.setStabilizationEnabled(state.settings.videoStabilization)
            specialVideoEngine.setExposureCompensation(state.evValue)
            specialVideoEngine.setTorchEnabled(
                state.flashMode == FlashMode.ALWAYS_ON || state.flashMode == FlashMode.ON
            )
        }
    }

    val triggerCapture: () -> Unit = {
        val s = latestState
        if (!hasCameraPermission) {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        } else if (s.countdownSec > 0) {
            viewModel.cancelCountdown()
        } else if (s.isVideoActive) {
            if (s.isRecording) {
                if (s.specialVideoEnabled) {
                    viewModel.onRecordingStopped()
                    viewModel.setSpecialVideoFinalizing(true, null)
                    specialVideoEngine.stopRecording(
                        onSaved = { uri, msg ->
                            viewModel.setSpecialVideoFinalizing(false, null)
                            viewModel.onMediaSaved(uri, msg)
                        },
                        onError = { err ->
                            viewModel.setSpecialVideoFinalizing(false, null)
                            viewModel.showToast(err)
                        }
                    )
                } else {
                    cameraEngine.stopVideoRecording(playSound = s.settings.shutterSound)
                    viewModel.onRecordingStopped()
                }
            } else if (s.settings.recordAudio && !hasAudioPermission && !requestedAudioThisSession) {
                requestedAudioThisSession = true
                audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            } else {
                startRecordingWithAudioState(hasAudioPermission)
            }
        } else if (!s.isProcessingCapture) {
            viewModel.triggerCaptureFlash()
            viewModel.startCountdown(s.timerOption.seconds) {
                cameraEngine.captureForActiveMode(
                    state = latestState,
                    onProcessingChanged = viewModel::setProcessingCapture,
                    onSaved = viewModel::onMediaSaved,
                    onError = viewModel::showToast,
                    onProcessingStatus = viewModel::setProcessingStatus,
                    onPanoProgress = { count, thumb ->
                        viewModel.setPanoCapturedCount(count)
                        val prev = panoStripBitmap
                        panoStripBitmap = thumb
                        if (prev != null && prev !== thumb && !prev.isRecycled) {
                            prev.recycle()
                        }
                    }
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
        ActivePanel.MODE_EDITOR,
        ActivePanel.LOG_PANEL,
        ActivePanel.LUT_PANEL,
        ActivePanel.MASTER_STYLE_PICKER,
        ActivePanel.MASTER_FORMAT_PICKER,
        ActivePanel.FACE_BEAUTY_PANEL,
        ActivePanel.PORTRAIT_STYLE_PICKER
    ) || (state.primaryMode == PrimaryMode.MORE && state.activeMoreSubMode == null)

    LiveBackdropUpdater(
        backdropState = backdropState,
        active = hasCameraPermission && glassPanelVisible && !state.isSettingsOpen,
        fps = 30
    )

    // Coordinate Back press so an expanded inline quick-setting pill collapses before the sheet closes.
    var isQuickInlinePickerOpen by remember { mutableStateOf(false) }
    var quickInlinePickerResetToken by remember { mutableStateOf(0) }
    LaunchedEffect(state.activePanel) {
        if (state.activePanel != ActivePanel.QUICK_SETTINGS) {
            isQuickInlinePickerOpen = false
        }
    }

    // Back press closes Gallery or active inline pill / floating panel first
    BackHandler(enabled = state.isGalleryOpen) {
        viewModel.closeGallery()
    }
    BackHandler(enabled = !state.isSettingsOpen && !state.isGalleryOpen && state.activePanel != ActivePanel.NONE) {
        if (state.activePanel == ActivePanel.QUICK_SETTINGS && isQuickInlinePickerOpen) {
            quickInlinePickerResetToken++
            isQuickInlinePickerOpen = false
        } else {
            viewModel.closePanel()
        }
    }

    // Full-screen UI scaling (50% to 150%, default 100%) applied across the entire app
    val baseDensity = LocalDensity.current
    val uiScale = (state.settings.uiScalePercent / 100f).coerceIn(0.5f, 1.5f)
    val scaledDensity = remember(baseDensity, uiScale) {
        Density(
            density = baseDensity.density * uiScale,
            fontScale = baseDensity.fontScale * uiScale
        )
    }

    CompositionLocalProvider(LocalDensity provides scaledDensity) {
        val screenTarget = when {
            state.isGalleryOpen -> 2
            state.isSettingsOpen -> 1
            else -> 0
        }
        AnimatedContent(
            targetState = screenTarget,
            transitionSpec = {
                fadeIn(tween(200)) togetherWith fadeOut(tween(180))
            },
            label = "camera_settings_gallery_switch"
        ) { target ->
            if (target == 2) {
                GalleryScreen(
                    viewModel = galleryViewModel,
                    initialPriorityUri = state.lastCapturedUri,
                    onClose = viewModel::closeGallery
                )
            } else if (target == 1) {
                SettingsScreen(
                    settings = state.settings,
                    activeTab = state.activeSettingsTab,
                    onTabSelected = viewModel::setSettingsTab,
                    onUpdateSettings = viewModel::updateSettings,
                    onCommitUiScale = viewModel::commitUiScalePercent,
                    onResetDefaults = viewModel::resetSettingsDefaults,
                    onBack = viewModel::closeSettings,
                    lensDiagnosticReport = state.lastLensSwitchDiagnostic,
                    learnedAiExposureCount = state.aiAeLearnedCount,
                    onClearLearnedAiExposures = viewModel::clearLearnedAiExposures,
                    aiZoomDiagnostics = aiZoomDiagnostics,
                    eisDiagnostics = eisDiagnostics,
                    onWarmUpAiZoom = cameraEngine::warmUpAiZoomEnhance,
                    videoEdit = state.videoEdit,
                    onVideoEditParamChange = viewModel::setVideoEditParam,
                    topOffPanLatencyMs = state.topOffPanLatencyMs,
                    onSaveTopOffPanPreset = viewModel::saveTopOffPanPreset,
                    onDeleteTopOffPanPreset = viewModel::deleteTopOffPanPreset
                )
            } else {
                CameraMainViewport(
                    state = state,
                    hasCameraPermission = hasCameraPermission,
                    cameraEngine = cameraEngine,
                    specialVideoEngine = specialVideoEngine,
                    specialMainTextureView = specialMainTextureView,
                    specialWideTextureView = specialWideTextureView,
                    topOffController = topOffController,
                    cameraReadyEpoch = cameraReadyEpoch,
                    onRecordingPreviewFrameRendered = { cameraReadyEpoch += 1 },
                    previewView = previewView,
                    glLutPreviewView = glLutPreviewView,
                    yuvPreviewView = yuvPreviewView,
                    instantPhotoPreviewActive = instantPhotoPreviewActive,
                    instantLensPreviewView = instantLensPreviewView,
                    instantNativePreviewVisible = instantNativePreviewVisible,
                    panoStripBitmap = panoStripBitmap,
                    backdropState = backdropState,
                    viewModel = viewModel,
                    unifiedZoomController = unifiedZoomController,
                    zoomFrameScratch = zoomFrameScratch,
                    onDirectZoomDispatched = { lastDirectDispatchedZoom = it },
                    onImportCubeLut = {
                        cubeLutPickerLauncher.launch(arrayOf("*/*"))
                    },
                    onFocusTap = { x, y ->
                        if (hasCameraPermission) {
                            if (state.specialVideoEnabled) {
                                val vw = specialMainTextureView.width.coerceAtLeast(1).toFloat()
                                val vh = specialMainTextureView.height.coerceAtLeast(1).toFloat()
                                specialVideoEngine.focusAt(x / vw, y / vh)
                                viewModel.showFocusPoint(x, y)
                            } else {
                                cameraEngine.focusAt(
                                    previewView = previewView,
                                    x = x,
                                    y = y,
                                    activeView = if (state.useGlLutPreview) glLutPreviewView else null
                                )
                                viewModel.showFocusPoint(x, y)
                                if (state.settings.touchToCapture && !state.isVideoActive && state.activePanel == ActivePanel.NONE) {
                                    triggerCapture()
                                }
                            }
                        }
                    },
                    specialWideFrameAvailable = specialWideFrameAvailable,
                    specialWideAvailable = specialWideAvailable,
                    specialTeleAvailable = specialTeleAvailable,
                    specialPreviewScale = specialPreviewScale,
                    onShutterClick = triggerCapture,
                    onGalleryClick = {
                        if (!state.isRecording && !state.specialVideoFinalizing) {
                            viewModel.openGallery()
                        }
                    },
                    quickInlinePickerResetToken = quickInlinePickerResetToken,
                    onQuickInlinePickerExpandedChanged = { isQuickInlinePickerOpen = it },
                    onTopOffJoystickDragStateChanged = { isTopOffJoystickDragging = it }
                )
            }
        }
    }
}

private data class PendingLensZoomTransition(
    val targetLensIndex: Int,
    val requestedAtReadyEpoch: Int,
    val startZoom: Float,
    val targetZoom: Float,
    val minZoom: Float,
    val maxZoom: Float
)

@Composable
private fun CameraMainViewport(
    state: CameraUiState,
    hasCameraPermission: Boolean,
    cameraEngine: CameraEngine,
    specialVideoEngine: SpecialVideoSessionEngine,
    specialMainTextureView: TextureView,
    specialWideTextureView: TextureView,
    topOffController: TopOffPresetController,
    cameraReadyEpoch: Int,
    onRecordingPreviewFrameRendered: () -> Unit = {},
    previewView: PreviewView,
    glLutPreviewView: GlLutPreviewView?,
    yuvPreviewView: YuvPreviewView?,
    instantPhotoPreviewActive: Boolean,
    instantLensPreviewView: InstantLensPreviewView?,
    instantNativePreviewVisible: Boolean,
    panoStripBitmap: Bitmap?,
    backdropState: LiveBackdropState,
    viewModel: CameraViewModel,
    unifiedZoomController: UnifiedZoomController,
    zoomFrameScratch: ZoomTransitionFrame,
    onDirectZoomDispatched: (Float) -> Unit,
    onImportCubeLut: () -> Unit,
    onFocusTap: (Float, Float) -> Unit,
    onShutterClick: () -> Unit,
    onGalleryClick: () -> Unit,
    quickInlinePickerResetToken: Int = 0,
    onQuickInlinePickerExpandedChanged: (Boolean) -> Unit = {},
    onTopOffJoystickDragStateChanged: (Boolean) -> Unit = {},
    specialWideFrameAvailable: Boolean = true,
    specialWideAvailable: Boolean = true,
    specialTeleAvailable: Boolean = true,
    specialPreviewScale: Float = 1.0f,
) {
    val isVideo = state.isVideoActive
    val isPano = state.activeMoreSubMode == MoreSubMode.PANO
    val isProVideo = state.activeMoreSubMode == MoreSubMode.PRO_VIDEO
    val isOverlayChrome = isVideo || isPano
    val isPro = state.isProActive
    val isMoreSheet = state.primaryMode == PrimaryMode.MORE && state.activeMoreSubMode == null
    val hideViewfinderStatusText = state.isMasterMode ||
        state.activeMoreSubMode == MoreSubMode.NIGHT ||
        state.activeMoreSubMode == MoreSubMode.HI_RES
    val rearZoomOptions = state.hardwareCaps.rearLensOptions
    val selectedZoomLens = rearZoomOptions.getOrNull(state.selectedRearLensIndex)
    val ultraWideZoomLens = rearZoomOptions.firstOrNull { it.isUltraWide }
    val mainZoomLens = rearZoomOptions.firstOrNull { !it.isUltraWide && !it.isTelephoto }

    // Camera Pro Top-Off Zoom live state for frame-accurate withFrameNanos preset playback
    var runningTopOffPreset by remember { mutableStateOf<TopOffPanPreset?>(null) }
    val liveJoystickPanRef = remember { FloatArray(2) }
    val liveJoystickUiPushRef = remember { LongArray(1) }
    val latestTopOffZoomFactor by rememberUpdatedState(state.topOffZoomFactor)
    val latestTopOffJoystickSpeed by rememberUpdatedState(state.settings.topOffJoystickSpeed)

    LaunchedEffect(state.topOffZoomEnabled, state.isVideoActive, state.specialVideoEnabled) {
        if (!state.topOffZoomEnabled || !state.isVideoActive || state.specialVideoEnabled) {
            runningTopOffPreset = null
            topOffController.stop()
        }
    }

    // Drive Camera Pro-style 3D-pose Position Lock inside the frame-synchronized EIS pipeline
    // (locks yaw, pitch, and roll onto a fixed 3D reference pose for both preview and recorded MP4).
    LaunchedEffect(
        state.topOffPositionLockActive,
        state.isVideoActive,
        state.specialVideoEnabled,
        state.isFrontCamera,
        state.isNativeSurfaceVideoActive,
        cameraReadyEpoch
    ) {
        val wantLock = state.topOffPositionLockActive &&
            state.isVideoActive &&
            !state.specialVideoEnabled &&
            !state.isFrontCamera &&
            !state.isNativeSurfaceVideoActive
        if (!wantLock) {
            cameraEngine.setPositionLock(false, latestTopOffZoomFactor)
            if (runningTopOffPreset?.gyroMode == GyroPanMode.POSITION_LOCK) {
                runningTopOffPreset = null
            }
            return@LaunchedEffect
        }
        topOffController.stop()
        val started = cameraEngine.setPositionLock(true, latestTopOffZoomFactor)
        if (!started) {
            viewModel.setTopOffPositionLockActive(false)
            viewModel.showToast("Gyroscope sensor unavailable for Position Lock.")
        }
    }

    LaunchedEffect(
        state.topOffZoomFactor,
        state.topOffPositionLockActive,
        state.isVideoActive,
        state.specialVideoEnabled,
        state.isFrontCamera
    ) {
        if (state.topOffPositionLockActive &&
            state.isVideoActive &&
            !state.specialVideoEnabled &&
            !state.isFrontCamera
        ) {
            cameraEngine.setPositionLock(true, state.topOffZoomFactor)
        }
    }

    LaunchedEffect(runningTopOffPreset) {
        val preset = runningTopOffPreset ?: return@LaunchedEffect
        if (preset.gyroMode == GyroPanMode.POSITION_LOCK) {
            val cropZoom = if (state.topOffZoomEnabled && state.topOffZoomFactor >= 1.35f) {
                state.topOffZoomFactor
            } else {
                POSITION_LOCK_CROP_ZOOM
            }
            val started = viewModel.setTopOffPositionLockActive(enabled = true, cropZoom = cropZoom)
            if (!started) {
                runningTopOffPreset = null
                viewModel.setTopOffActivePresetId(null)
            }
            return@LaunchedEffect
        }

        // Camera Pro withFrameNanos waypoint interpolation: preserves live zoom slider on every frame
        // and locks Inception 360° Roll to exact 7 seconds regardless of joystick speed.
        val pts = preset.points
        if (pts.isEmpty()) {
            runningTopOffPreset = null
            viewModel.setTopOffActivePresetId(null)
            return@LaunchedEffect
        }
        val segmentCount = (pts.size - 1).coerceAtLeast(1)
        val baseSegMs = preset.segmentDurationMs.coerceIn(0L, 10_000L)
        if (pts.size == 1 || baseSegMs == 0L) {
            val last = pts.last().normalized()
            val z = latestTopOffZoomFactor.coerceIn(1f, 10f)
            val t0 = System.nanoTime()
            cameraEngine.updateTopOffZoom(true, z, last.panX, last.panY, last.rollDegrees)
            val latency = ((System.nanoTime() - t0) / 1_000_000f).coerceAtLeast(0.1f)
            viewModel.setTopOffFrameState(last.panX, last.panY, z, last.rollDegrees, latency)
            runningTopOffPreset = null
            viewModel.setTopOffActivePresetId(null)
            return@LaunchedEffect
        }

        var elapsedMs = 0.0
        var lastFrameNs = withFrameNanos { it }
        val totalMs = (segmentCount * baseSegMs).toDouble()
        while (runningTopOffPreset?.id == preset.id) {
            val nowNs = withFrameNanos { it }
            val dtMs = ((nowNs - lastFrameNs) / 1_000_000.0).coerceIn(0.0, 100.0)
            lastFrameNs = nowNs

            val playbackSpeed = if (preset.id == TopOffPanPreset.BUILTIN_INCEPTION_ROLL_ID) {
                1f
            } else {
                latestTopOffJoystickSpeed.coerceIn(0.25f, 4.0f)
            }
            elapsedMs += dtMs * playbackSpeed
            val clampedElapsed = elapsedMs.coerceIn(0.0, totalMs)
            val segIdx = (clampedElapsed / baseSegMs).toInt().coerceIn(0, segmentCount - 1)
            val rawT = ((clampedElapsed - segIdx * baseSegMs) / baseSegMs).toFloat().coerceIn(0f, 1f)
            val eased = rawT * rawT * (3f - 2f * rawT)
            val a = pts[segIdx].normalized()
            val b = pts[segIdx + 1].normalized()
            val px = a.panX + (b.panX - a.panX) * eased
            val py = a.panY + (b.panY - a.panY) * eased
            val roll = a.rollDegrees + (b.rollDegrees - a.rollDegrees) * eased
            val z = latestTopOffZoomFactor.coerceIn(1f, 10f)

            val t0 = System.nanoTime()
            cameraEngine.updateTopOffZoom(
                enabled = true,
                zoomRatio = z,
                panX = px,
                panY = py,
                rollDegrees = roll,
            )
            val latency = ((System.nanoTime() - t0) / 1_000_000f).coerceAtLeast(0.1f)
            viewModel.setTopOffFrameState(px, py, z, roll, latency)

            if (elapsedMs >= totalMs) {
                runningTopOffPreset = null
                viewModel.setTopOffActivePresetId(null)
                break
            }
        }
    }

    // CameraX/Camera2 report sensor-local zoom. Convert it to system-equivalent
    // magnification so every zoom control has one consistent 0.6x–10x coordinate space.
    fun zoomEquivalent(option: RearLensUiOption?): Float =
        cameraEngine.calibratedZoomEquivalent(option, state.isVideoActive)

    val effectiveZoomMin = if (!state.isFrontCamera) {
        minOf(
            state.hardwareCaps.minZoom.coerceAtLeast(0.4f),
            ultraWideZoomLens?.takeIf { it.switchMethodLabel != "LOGICAL_ZOOM_RATIO" }
                ?.let { zoomEquivalent(it) }?.coerceAtLeast(0.4f)
                ?: state.hardwareCaps.minZoom.coerceAtLeast(0.4f)
        )
    } else state.hardwareCaps.minZoom.coerceAtLeast(0.4f)

    val mainLensMaxZoom = mainZoomLens?.let { option ->
        if (option.switchMethodLabel == "LOGICAL_ZOOM_RATIO") {
            maxOf(state.hardwareCaps.maxZoom, option.maxZoomRatio)
        } else option.maxZoomRatio
    } ?: state.hardwareCaps.maxZoom
    val computedZoomMax = if (state.isFrontCamera) {
        state.hardwareCaps.maxZoom.coerceAtLeast(effectiveZoomMin)
    } else {
        maxOf(state.hardwareCaps.maxZoom, mainLensMaxZoom).coerceAtLeast(effectiveZoomMin)
    }
    val effectiveZoomMax = computedZoomMax.coerceAtMost(10.0f)
    val displayZoomRatio = if (state.isFrontCamera) state.zoomRatio
        else state.zoomRatio * zoomEquivalent(selectedZoomLens)

    var zoomInputValue by remember { mutableStateOf(displayZoomRatio) }
    LaunchedEffect(displayZoomRatio, state.selectedRearLensIndex, state.isFrontCamera) {
        if (!unifiedZoomController.isAnimating) {
            zoomInputValue = displayZoomRatio
        }
    }
    LaunchedEffect(zoomInputValue, ultraWideZoomLens?.zoomEquivalent, state.isVideoActive, instantLensPreviewView) {
        instantLensPreviewView?.updateHandoffZoomRatio(
            globalZoom = zoomInputValue,
            ultraWideEquivalent = ultraWideZoomLens?.let { zoomEquivalent(it) } ?: 0.7f
        )
    }
    val latestZoomBounds = rememberUpdatedState(effectiveZoomMin to effectiveZoomMax)
    val isQuickOpen = state.activePanel == ActivePanel.QUICK_SETTINGS
    val isVideoQualityOpen = isVideo && state.activePanel == ActivePanel.VIDEO_QUALITY
    val infoCd = stringResource(R.string.cd_info)

    // Camera Pro-style 300 ms log-space zoom-stop animation. Dedicated sensor changes also
    // receive a short viewfinder handoff pulse while Camera2 rebinds the selected lens.
    val lensTransitionScope = rememberCoroutineScope()
    val zoomStopProgress = remember { Animatable(0f) }
    val previewHandoffProgress = remember { Animatable(0f) }
    var zoomStopJob by remember { mutableStateOf<Job?>(null) }
    var previewHandoffJob by remember { mutableStateOf<Job?>(null) }

    // TextureView can snapshot the outgoing preview. Keep that frame over the brief
    // CameraX/Camera2 sensor rebind so the user never sees the black surface gap.
    var lensHandoffSnapshot by remember { mutableStateOf<ImageBitmap?>(null) }
    var lensHandoffSnapshotVisible by remember { mutableStateOf(false) }
    var lensHandoffSnapshotRequestedEpoch by remember { mutableStateOf<Int?>(null) }

    LaunchedEffect(cameraReadyEpoch, lensHandoffSnapshot, lensHandoffSnapshotRequestedEpoch) {
        val requestedEpoch = lensHandoffSnapshotRequestedEpoch ?: return@LaunchedEffect
        if (lensHandoffSnapshot != null && cameraReadyEpoch > requestedEpoch) {
            delay(90L)
            if (lensHandoffSnapshotRequestedEpoch == requestedEpoch) {
                lensHandoffSnapshotVisible = false
                delay(180L)
                if (lensHandoffSnapshotRequestedEpoch == requestedEpoch) {
                    lensHandoffSnapshot = null
                    lensHandoffSnapshotRequestedEpoch = null
                }
            }
        }
    }
    LaunchedEffect(lensHandoffSnapshotRequestedEpoch) {
        val requestedEpoch = lensHandoffSnapshotRequestedEpoch ?: return@LaunchedEffect
        // Release the overlay even if the new sensor fails before reporting CameraReady.
        delay(2200L)
        if (lensHandoffSnapshotRequestedEpoch == requestedEpoch) {
            lensHandoffSnapshotVisible = false
            delay(180L)
            if (lensHandoffSnapshotRequestedEpoch == requestedEpoch) {
                lensHandoffSnapshot = null
                lensHandoffSnapshotRequestedEpoch = null
            }
        }
    }

    fun retainCurrentPreviewFrame() {
        val textureView: TextureView? = when {
            (state.isVideoActive || instantPhotoPreviewActive) && instantNativePreviewVisible ->
                instantLensPreviewView?.activeTextureView
            state.isVideoActive || instantPhotoPreviewActive -> yuvPreviewView
            state.useGlLutPreview -> glLutPreviewView
            else -> (0 until previewView.childCount)
                .mapNotNull { index -> previewView.getChildAt(index) as? TextureView }
                .firstOrNull { it.isAttachedToWindow && it.isAvailable }
        }
        val bitmap = runCatching { textureView?.bitmap }.getOrNull()
        if (bitmap != null) {
            lensHandoffSnapshot = bitmap.asImageBitmap()
            lensHandoffSnapshotRequestedEpoch = cameraReadyEpoch
            lensHandoffSnapshotVisible = true
        }
    }

    fun zoomDescriptorFor(option: RearLensUiOption): ZoomLensDescriptor =
        ZoomLensDescriptor.fromRearLensOption(
            option.copy(
                zoomEquivalent = zoomEquivalent(option),
                maxZoomRatio = cameraEngine.calibratedMaxLocalZoom(option, state.isVideoActive)
            )
        )

    fun buildZoomDescriptors(options: List<RearLensUiOption>): List<ZoomLensDescriptor> =
        options.map { zoomDescriptorFor(it) }

    fun applyZoomFrame(
        localZoom: Float,
        immediate: Boolean = false,
        syncViewModel: Boolean = true,
        cachedLens: ZoomLensDescriptor? = null,
        cachedMainEq: Float? = null,
        cachedUwEq: Float? = null
    ) {
        val latestState = viewModel.uiState.value
        val activeDesc = cachedLens ?: latestState.hardwareCaps.rearLensOptions
            .getOrNull(latestState.selectedRearLensIndex)
            ?.let { zoomDescriptorFor(it) }
        val mainEq = cachedMainEq ?: latestState.hardwareCaps.rearLensOptions
            .firstOrNull { !it.isUltraWide && !it.isTelephoto }
            ?.let { zoomEquivalent(it) } ?: 1.0f
        val safeLocal = UnifiedZoomMath.clampLocalZoomForLens(
            localZoom = localZoom,
            lens = activeDesc,
            globalMin = effectiveZoomMin,
            globalMax = effectiveZoomMax,
            isFrontCamera = latestState.isFrontCamera,
            mainEquivalent = mainEq
        )
        val eqFactor = when {
            latestState.isFrontCamera || activeDesc == null || activeDesc.isLogicalMultiCam -> 1.0f
            else -> activeDesc.minEquivalentZoom
        }
        val nextGlobal = safeLocal * eqFactor
        zoomInputValue = nextGlobal
        if (cachedUwEq != null) {
            instantLensPreviewView?.updateHandoffZoomRatio(nextGlobal, cachedUwEq)
        }
        onDirectZoomDispatched(safeLocal)
        if (syncViewModel) {
            viewModel.setZoomRatio(safeLocal)
        }
        cameraEngine.applyLiveZoom(safeLocal, immediate = immediate)
    }

    var pendingLensZoomTransition by remember { mutableStateOf<PendingLensZoomTransition?>(null) }
    var photoSwitchInFlightGeneration by remember { mutableStateOf<Long?>(null) }
    var recordingSwitchInFlightGeneration by remember { mutableStateOf<Long?>(null) }
    var lensSwitchHoldGeneration by remember { mutableStateOf<Long?>(null) }
    var lensSwitchHoldJob by remember { mutableStateOf<Job?>(null) }
    var gpuZoomClearJob by remember { mutableStateOf<Job?>(null) }

    fun runZoomStopAnimation(startZoom: Float, targetZoom: Float, minZoom: Float, maxZoom: Float) {
        val safeMin = minZoom.coerceAtLeast(0.4f)
        val safeMax = maxZoom.coerceAtLeast(safeMin)
        val safeStart = (startZoom.takeIf { it.isFinite() && it > 0f } ?: 1f)
            .coerceIn(safeMin, safeMax)
        val safeTarget = targetZoom.coerceIn(safeMin, safeMax)
        val latestState = viewModel.uiState.value
        val activeOption = latestState.hardwareCaps.rearLensOptions.getOrNull(latestState.selectedRearLensIndex)
        val eqFactor = if (latestState.isFrontCamera) 1f else zoomEquivalent(activeOption)
        if (kotlin.math.abs(kotlin.math.ln(safeTarget / safeStart)) <= 0.0008f) {
            unifiedZoomController.snapTo(safeTarget * eqFactor)
            applyZoomFrame(safeTarget)
            return
        }
        zoomStopJob?.cancel()
        previewHandoffJob?.cancel()
        cameraEngine.isUnifiedZoomAnimating = false
        val gen = unifiedZoomController.startTransition(
            fromGlobalZoom = safeStart * eqFactor,
            toGlobalZoom = safeTarget * eqFactor
        )
        zoomStopJob = lensTransitionScope.launch {
            zoomStopProgress.snapTo(0f)
            zoomStopProgress.animateTo(
                targetValue = 1f,
                animationSpec = tween(
                    durationMillis = ZoomStopAnimationDurationMillis,
                    easing = ZoomStopAnimationEasing
                )
            ) {
                if (unifiedZoomController.generation != gen) return@animateTo
                val frameLocal = interpolateZoomRatio(safeStart, safeTarget, value)
                unifiedZoomController.syncLogicalZoom(gen, frameLocal * eqFactor)
                applyZoomFrame(frameLocal)
            }
            if (unifiedZoomController.generation == gen) {
                unifiedZoomController.snapTo(safeTarget * eqFactor)
                applyZoomFrame(safeTarget)
            }
        }
    }

    fun startPreviewHandoffPulse() {
        previewHandoffJob = lensTransitionScope.launch {
            previewHandoffProgress.snapTo(0f)
            previewHandoffProgress.animateTo(
                targetValue = 1f,
                animationSpec = tween(ZoomStopAnimationDurationMillis, easing = ZoomStopAnimationEasing)
            )
        }
    }

    /**
     * Switches physical rear sensors cleanly inside the single unified zoom timeline.
     * Enforces:
     * - Ultra-Wide NEVER initializes above 1.0x system-equivalent crop.
     * - Instant Switch pipeline is always preserved when ready.
     * - Stale callbacks from superseded transitions (rapid taps) never reset or jump zoom.
     */
    fun performLensHandoff(
        index: Int,
        switchLocalZoom: Float,
        targetLocalFinal: Float,
        animationMin: Float,
        animationMax: Float,
        timelineGen: Long,
        animateAfterNonInstantReady: Boolean,
        continueTimelineOnInstant: Boolean,
        isInteractiveDrag: Boolean,
        holdBeforeInstantSwitchMs: Long = 0L
    ): Boolean {
        val latestState = viewModel.uiState.value
        val options = latestState.hardwareCaps.rearLensOptions
        val option = options.getOrNull(index) ?: return false
        val isLogicalTarget = option.switchMethodLabel == "LOGICAL_ZOOM_RATIO"
        val isPhysicalUwTarget = option.isUltraWide && !isLogicalTarget
        val targetEq = zoomEquivalent(option)
        val mainEq = options.firstOrNull { !it.isUltraWide && !it.isTelephoto }
            ?.let { zoomEquivalent(it) } ?: 1.0f
        val safeMaxLocal = if (isPhysicalUwTarget) {
            cameraEngine.calibratedMaxLocalZoom(option, latestState.isVideoActive)
        } else {
            animationMax.coerceAtLeast(1.0f)
        }
        val safeSwitchZoom = switchLocalZoom.coerceIn(animationMin, safeMaxLocal)
        val safeTargetFinal = targetLocalFinal.coerceIn(animationMin, safeMaxLocal)

        fun bindLensWithHandoff(startZoom: Float, animateAfterReady: Boolean) {
            retainCurrentPreviewFrame()
            viewModel.selectRearLens(index, safeTargetFinal, initialZoomRatio = startZoom)
            pendingLensZoomTransition = if (animateAfterReady &&
                kotlin.math.abs(kotlin.math.ln(safeTargetFinal / startZoom)) > 0.0008f
            ) {
                PendingLensZoomTransition(
                    targetLensIndex = index,
                    requestedAtReadyEpoch = cameraReadyEpoch,
                    startZoom = startZoom,
                    targetZoom = safeTargetFinal,
                    minZoom = animationMin,
                    maxZoom = safeMaxLocal
                )
            } else null
            startPreviewHandoffPulse()
        }

        fun completeInstantSwitch(
            switched: Boolean,
            targetStartZoom: Float,
            animateTargetAfterSwitch: Boolean,
            fallbackStartZoom: Float,
            animateFallbackAfterReady: Boolean
        ) {
            if (photoSwitchInFlightGeneration == timelineGen) {
                photoSwitchInFlightGeneration = null
            }
            if (lensSwitchHoldGeneration == timelineGen) {
                lensSwitchHoldGeneration = null
            }
            unifiedZoomController.resumeTimeline(timelineGen, System.nanoTime())
            if (switched) {
                pendingLensZoomTransition = null
                val superseded = unifiedZoomController.generation != timelineGen
                val postSwitchLocal = if (continueTimelineOnInstant || isInteractiveDrag || superseded) {
                    val liveGlobal = unifiedZoomController.currentLogicalZoom
                    val desc = zoomDescriptorFor(option)
                    desc.localZoomFor(liveGlobal, effectiveZoomMin, mainEq)
                } else {
                    targetStartZoom
                }
                viewModel.selectRearLens(
                    index,
                    safeTargetFinal,
                    initialZoomRatio = postSwitchLocal,
                    allowWhileRecording = true
                )
                onDirectZoomDispatched(postSwitchLocal)
                zoomInputValue = if (viewModel.uiState.value.isFrontCamera) postSwitchLocal
                    else postSwitchLocal * targetEq
                // Apply the exact instantaneous zoom on frame 0 only when the continuous
                // timeline has moved past targetStartZoom (avoids redundant IPC right after
                // switchRearLensInstantly already queued the exact target zoom on IO).
                if (!(latestState.isVideoActive && continueTimelineOnInstant &&
                        UnifiedZoomMath.isApproximatelyEqual(postSwitchLocal, targetStartZoom))
                ) {
                    cameraEngine.applyLiveZoom(postSwitchLocal, immediate = true)
                }
                if (!superseded && !continueTimelineOnInstant && !isInteractiveDrag &&
                    animateTargetAfterSwitch &&
                    kotlin.math.abs(kotlin.math.ln(safeTargetFinal / postSwitchLocal)) > 0.0008f
                ) {
                    runZoomStopAnimation(
                        postSwitchLocal,
                        safeTargetFinal,
                        animationMin,
                        safeMaxLocal
                    )
                }
            } else if (!viewModel.uiState.value.isRecording &&
                unifiedZoomController.generation == timelineGen
            ) {
                bindLensWithHandoff(fallbackStartZoom, animateFallbackAfterReady)
            }
        }

        fun attemptInstantSwitch(
            switchZoom: Float,
            targetStartZoom: Float,
            animateTargetAfterSwitch: Boolean,
            fallbackStartZoom: Float,
            animateFallbackAfterReady: Boolean
        ): Boolean {
            // Hold the unified zoom curve for EVERY instant handoff, including while the
            // video encoder is actively recording. The timeline loop pauses while this generation
            // is set; otherwise it keeps dispatching source-lens/local zoom after the target
            // sensor is selected, briefly reapplying the 1x crop on Ultra-Wide before the final
            // UW zoom step arrives.
            photoSwitchInFlightGeneration = timelineGen
            if (holdBeforeInstantSwitchMs > 0L) {
                lensSwitchHoldGeneration = timelineGen
                lensSwitchHoldJob?.cancel()
                lensSwitchHoldJob = lensTransitionScope.launch {
                    delay(holdBeforeInstantSwitchMs.coerceIn(0L, 120L))
                    if (unifiedZoomController.generation != timelineGen) {
                        if (photoSwitchInFlightGeneration == timelineGen) {
                            photoSwitchInFlightGeneration = null
                        }
                        if (lensSwitchHoldGeneration == timelineGen) {
                            lensSwitchHoldGeneration = null
                        }
                        return@launch
                    }
                    lensSwitchHoldGeneration = null
                    val started = cameraEngine.switchRearLensInstantly(
                        index = index,
                        targetZoomRatio = switchZoom,
                        onComplete = { switched ->
                            completeInstantSwitch(
                                switched, targetStartZoom, animateTargetAfterSwitch,
                                fallbackStartZoom, animateFallbackAfterReady
                            )
                        },
                        frameBasedPhotoHandoff = true
                    )
                    if (!started) {
                        completeInstantSwitch(
                            false, targetStartZoom, animateTargetAfterSwitch,
                            fallbackStartZoom, animateFallbackAfterReady
                        )
                    }
                }
                return true
            }
            // Symmetric, continuous, frame-based handoff in EVERY direction (1x <-> UW, UW <-> 2x, etc.).
            // Both Photo and Video dispatch Camera2 repeating-request updates off-main (or commit
            // synchronously on frame 0 when pre-synced) so the UI thread never stalls.
            return cameraEngine.switchRearLensInstantly(
                index = index,
                targetZoomRatio = switchZoom,
                onComplete = { switched ->
                    completeInstantSwitch(
                        switched, targetStartZoom, animateTargetAfterSwitch,
                        fallbackStartZoom, animateFallbackAfterReady
                    )
                },
                frameBasedPhotoHandoff = true
            )
        }

        fun handleRecordingLensSwitch() {
            val currentOption = options.getOrNull(latestState.selectedRearLensIndex)
            val staysInSameLogicalSession = isLogicalTarget &&
                currentOption?.switchMethodLabel == "LOGICAL_ZOOM_RATIO" &&
                currentOption.cameraId == option.cameraId
            if (staysInSameLogicalSession) {
                viewModel.selectRearLens(
                    index,
                    safeTargetFinal,
                    initialZoomRatio = safeSwitchZoom,
                    allowWhileRecording = true
                )
                if (!continueTimelineOnInstant) {
                    runZoomStopAnimation(safeSwitchZoom, safeTargetFinal, animationMin, safeMaxLocal)
                }
                return
            }

            // Pause the unified zoom timeline cleanly while the target lens initializes on IO
            // so we never spam destination-lens zoom onto the live outgoing sensor.
            recordingSwitchInFlightGeneration = timelineGen
            // Keep the outgoing lens's LIVE preview completely uninterrupted while the target lens
            // initializes and produces its first valid frame (no frozen bitmap overlay).
            // The GPU SeamlessLensTransitionEngine performs the frame-synchronized handoff when
            // frame #1 arrives, keeping the live encoder and MP4 muxer active with zero interruption.
            cameraEngine.setOnNextPreviewFrameRendered {
                cameraEngine.setOnNextPreviewFrameRendered(null)
                lensTransitionScope.launch {
                    onRecordingPreviewFrameRendered()
                }
            }
            val handoffAccepted = cameraEngine.switchRearLensWhileRecording(
                index = index,
                initialZoomRatio = safeSwitchZoom
            ) { switched ->
                if (recordingSwitchInFlightGeneration == timelineGen) {
                    recordingSwitchInFlightGeneration = null
                }
                unifiedZoomController.resumeTimeline(timelineGen, System.nanoTime())
                if (switched) {
                    val liveGlobal = unifiedZoomController.currentLogicalZoom
                    val desc = zoomDescriptorFor(option)
                    val postZoom = if (unifiedZoomController.generation == timelineGen && continueTimelineOnInstant) {
                        desc.localZoomFor(liveGlobal, effectiveZoomMin, mainEq)
                    } else safeSwitchZoom
                    viewModel.selectRearLens(
                        index,
                        safeTargetFinal,
                        initialZoomRatio = postZoom,
                        allowWhileRecording = true,
                        maxLocalZoomOverride = desc.maxLocalZoom(mainEq)
                    )
                    pendingLensZoomTransition = null
                    if (unifiedZoomController.generation == timelineGen && !continueTimelineOnInstant &&
                        !isInteractiveDrag &&
                        kotlin.math.abs(kotlin.math.ln(safeTargetFinal / postZoom)) > 0.0008f
                    ) {
                        runZoomStopAnimation(postZoom, safeTargetFinal, animationMin, safeMaxLocal)
                    }
                    startPreviewHandoffPulse()
                } else {
                    cameraEngine.setOnNextPreviewFrameRendered(null)
                    viewModel.showToast(
                        "Lens switch failed — recording continued on the previous camera"
                    )
                }
            }
            if (!handoffAccepted) {
                cameraEngine.setOnNextPreviewFrameRendered(null)
                if (recordingSwitchInFlightGeneration == timelineGen) {
                    recordingSwitchInFlightGeneration = null
                }
                unifiedZoomController.resumeTimeline(timelineGen, System.nanoTime())
                viewModel.showToast(
                    "Lens switching is unavailable for this recording mode or video format"
                )
            }
        }

        fun handleVideoPreviewOverlappedSwitch(): Boolean {
            recordingSwitchInFlightGeneration = timelineGen
            cameraEngine.setOnNextPreviewFrameRendered {
                cameraEngine.setOnNextPreviewFrameRendered(null)
                lensTransitionScope.launch {
                    onRecordingPreviewFrameRendered()
                }
            }
            val accepted = cameraEngine.switchRearLensVideoPreviewOverlapped(
                index = index,
                initialZoomRatio = safeSwitchZoom
            ) { switched ->
                if (recordingSwitchInFlightGeneration == timelineGen) {
                    recordingSwitchInFlightGeneration = null
                }
                unifiedZoomController.resumeTimeline(timelineGen, System.nanoTime())
                if (switched) {
                    val liveGlobal = unifiedZoomController.currentLogicalZoom
                    val desc = ZoomLensDescriptor.fromRearLensOption(option)
                    val postZoom = if (unifiedZoomController.generation == timelineGen && continueTimelineOnInstant) {
                        desc.localZoomFor(liveGlobal, effectiveZoomMin, mainEq)
                    } else safeSwitchZoom
                    viewModel.selectRearLens(
                        index,
                        safeTargetFinal,
                        initialZoomRatio = postZoom
                    )
                    pendingLensZoomTransition = null
                    if (unifiedZoomController.generation == timelineGen && !continueTimelineOnInstant &&
                        !isInteractiveDrag &&
                        kotlin.math.abs(kotlin.math.ln(safeTargetFinal / postZoom)) > 0.0008f
                    ) {
                        runZoomStopAnimation(postZoom, safeTargetFinal, animationMin, safeMaxLocal)
                    }
                    startPreviewHandoffPulse()
                } else {
                    cameraEngine.setOnNextPreviewFrameRendered(null)
                    if (!viewModel.uiState.value.isRecording &&
                        unifiedZoomController.generation == timelineGen
                    ) {
                        bindLensWithHandoff(safeSwitchZoom, animateAfterReady = animateAfterNonInstantReady)
                    }
                }
            }
            if (!accepted) {
                cameraEngine.setOnNextPreviewFrameRendered(null)
                if (recordingSwitchInFlightGeneration == timelineGen) {
                    recordingSwitchInFlightGeneration = null
                }
            }
            return accepted
        }

        val instantSessionReady = latestState.settings.instantLensSwitchEnabled &&
            cameraEngine.isInstantLensSessionReady()
        if (latestState.isRecording && (!instantSessionReady || isLogicalTarget)) {
            handleRecordingLensSwitch()
            return true
        }
        val animateFallback = animateAfterNonInstantReady || (continueTimelineOnInstant && !isInteractiveDrag)
        if (instantSessionReady) {
            val started = attemptInstantSwitch(
                switchZoom = safeSwitchZoom,
                targetStartZoom = safeSwitchZoom,
                animateTargetAfterSwitch = !continueTimelineOnInstant && !isInteractiveDrag,
                fallbackStartZoom = safeSwitchZoom,
                animateFallbackAfterReady = animateFallback
            )
            if (started) return true
            if (photoSwitchInFlightGeneration == timelineGen) {
                photoSwitchInFlightGeneration = null
            }
        }
        if (latestState.isRecording) {
            handleRecordingLensSwitch()
            return true
        }
        if (latestState.isVideoActive && !latestState.isFrontCamera && !isLogicalTarget &&
            handleVideoPreviewOverlappedSwitch()
        ) {
            return true
        }
        bindLensWithHandoff(safeSwitchZoom, animateAfterReady = animateFallback)
        return true
    }

    /**
     * Single unified entry point for all animated zoom preset taps (0.7x <-> 1x, 1x <-> 2x,
     * 2x -> 0.7x, 0.7x -> 2x, 0.7x -> 10x, 10x -> 0.7x).
     *
     * Drives ONE continuous 500 ms monotonic log-space ease-out curve and triggers the physical
     * Instant Switch right at the exact visual-equivalence crossing (1.0x for UW <-> Main).
     * Ultra-Wide is NEVER initialized above 1.0x equivalent crop.
     */
    fun animateUnifiedZoomTo(targetGlobalZoom: Float, explicitLensIndex: Int? = null) {
        val latestState = viewModel.uiState.value
        val targetGlobal = targetGlobalZoom.coerceIn(effectiveZoomMin, effectiveZoomMax)

        if (latestState.isFrontCamera) {
            val frontMin = latestState.hardwareCaps.minZoom.coerceAtLeast(0.4f)
            val frontMax = latestState.hardwareCaps.maxZoom.coerceAtLeast(frontMin)
            val startLocal = if (unifiedZoomController.isAnimating) {
                unifiedZoomController.currentLogicalZoom.coerceIn(frontMin, frontMax)
            } else latestState.zoomRatio.coerceIn(frontMin, frontMax)
            runZoomStopAnimation(startLocal, targetGlobal.coerceIn(frontMin, frontMax), frontMin, frontMax)
            return
        }

        val options = latestState.hardwareCaps.rearLensOptions
        if (options.isEmpty()) {
            val startLocal = latestState.zoomRatio.coerceIn(effectiveZoomMin, effectiveZoomMax)
            runZoomStopAnimation(startLocal, targetGlobal, effectiveZoomMin, effectiveZoomMax)
            return
        }

        val descriptors = buildZoomDescriptors(options)
        val currentIdx = latestState.selectedRearLensIndex
        val currentOption = options.getOrNull(currentIdx)
        val currentDesc = descriptors.firstOrNull { it.index == currentIdx }
            ?: currentOption?.let { zoomDescriptorFor(it) }
        val mainEq = descriptors.firstOrNull { !it.isUltraWide && !it.isTelephoto }?.minEquivalentZoom ?: 1.0f

        val startGlobal = if (unifiedZoomController.isAnimating) {
            unifiedZoomController.currentLogicalZoom.coerceIn(effectiveZoomMin, effectiveZoomMax)
        } else {
            UnifiedZoomMath.toGlobalZoom(latestState.zoomRatio, currentDesc, isFrontCamera = false)
                .coerceIn(effectiveZoomMin, effectiveZoomMax)
        }

        zoomStopJob?.cancel()
        previewHandoffJob?.cancel()
        lensSwitchHoldJob?.cancel()
        lensSwitchHoldJob = null
        lensSwitchHoldGeneration = null
        gpuZoomClearJob?.cancel()
        gpuZoomClearJob = null
        pendingLensZoomTransition = null
        photoSwitchInFlightGeneration = null
        recordingSwitchInFlightGeneration = null

        val gen = unifiedZoomController.startTransition(startGlobal, targetGlobal, anchorOnFirstFrame = true)
        if (latestState.settings.instantLensSwitchEnabled &&
            (startGlobal < mainEq + 0.6f || targetGlobal < mainEq + 0.6f)
        ) {
            // Start matching the inactive destination sensor to 1.0x equivalence at t = 0 ms
            // so its Camera2 buffers are already framed before the physical handoff point.
            cameraEngine.preSyncStandbyLensForTransition(mainEq, latestState.isVideoActive)
        }
        if (!unifiedZoomController.isAnimating) {
            // Already at target zoom — ensure lens matches cleanly without redundant animation.
            val targetDesc = explicitLensIndex?.let { idx -> descriptors.firstOrNull { it.index == idx } }
                ?: UnifiedZoomMath.resolveLensForTransition(
                    globalZoom = targetGlobal,
                    targetGlobalZoom = targetGlobal,
                    currentLens = currentDesc,
                    lenses = descriptors,
                    isInteractiveDrag = false
                )
            if (targetDesc != null && targetDesc.index != currentIdx) {
                val targetOpt = options.getOrNull(targetDesc.index)
                val targetLocal = targetDesc.localZoomFor(targetGlobal, effectiveZoomMin, mainEq)
                val animMin = if (targetDesc.isLogicalMultiCam) effectiveZoomMin else 1.0f
                val animMax = if (targetDesc.isLogicalMultiCam) {
                    maxOf(latestState.hardwareCaps.maxZoom, targetDesc.hardwareMaxLocalZoom)
                } else targetDesc.maxLocalZoom(mainEq)
                if (targetOpt != null) {
                    performLensHandoff(
                        index = targetDesc.index,
                        switchLocalZoom = targetLocal,
                        targetLocalFinal = targetLocal,
                        animationMin = animMin,
                        animationMax = animMax,
                        timelineGen = gen,
                        animateAfterNonInstantReady = false,
                        continueTimelineOnInstant = true,
                        isInteractiveDrag = false
                    )
                }
            } else if (currentDesc != null) {
                applyZoomFrame(currentDesc.localZoomFor(targetGlobal, effectiveZoomMin, mainEq))
            }
            return
        }

        val instantSessionReady = latestState.settings.instantLensSwitchEnabled &&
            cameraEngine.isInstantLensSessionReady()

        // Non-instant fallback for moving from wider -> narrower (e.g. 0.7x -> 1x/2x without warm standby):
        // smoothly pre-zoom on UW up to 1.0x equivalence first, then reopen Camera2 on Main at target!
        val explicitDesc = explicitLensIndex?.let { idx -> descriptors.firstOrNull { it.index == idx } }
        val overlappedVideoReady = latestState.isVideoActive &&
            !latestState.isFrontCamera &&
            !instantSessionReady &&
            explicitDesc?.isLogicalMultiCam != true &&
            currentDesc?.isLogicalMultiCam != true &&
            (latestState.isRecording || cameraEngine.canSwitchVideoPreviewOverlapped())
        val gpuBridgeActive = overlappedVideoReady && cameraEngine.isUsingYuvGpuZoomBridge()
        val crossesUpFromUw = currentDesc?.isUltraWide == true &&
            !currentDesc.isLogicalMultiCam &&
            targetGlobal >= mainEq - UnifiedZoomMath.LOG_EQUALITY_EPSILON
        val canPreZoomOnSource = crossesUpFromUw && !latestState.isRecording && !overlappedVideoReady
        if (canPreZoomOnSource && !instantSessionReady) {
            val destDesc = explicitDesc ?: descriptors.firstOrNull { !it.isUltraWide && !it.isTelephoto }
            if (destDesc != null && destDesc.index != currentIdx) {
                val uwCapLocal = currentDesc.maxLocalZoom(mainEq)
                val startLocal = currentDesc.localZoomFor(startGlobal, effectiveZoomMin, mainEq)
                val sourceTargetLocal = minOf(targetGlobal / currentDesc.minEquivalentZoom, uwCapLocal)
                zoomStopJob = lensTransitionScope.launch {
                    zoomStopProgress.snapTo(0f)
                    zoomStopProgress.animateTo(
                        targetValue = 1f,
                        animationSpec = tween(
                            durationMillis = ZoomStopAnimationDurationMillis,
                            easing = ZoomStopAnimationEasing
                        )
                    ) {
                        if (unifiedZoomController.generation != gen) return@animateTo
                        val z = interpolateZoomRatio(startLocal, sourceTargetLocal, value)
                        unifiedZoomController.syncLogicalZoom(gen, z * currentDesc.minEquivalentZoom)
                        applyZoomFrame(z)
                    }
                    if (unifiedZoomController.generation != gen) return@launch
                    applyZoomFrame(sourceTargetLocal)
                    val targetLocalFinal = destDesc.localZoomFor(targetGlobal, effectiveZoomMin, mainEq)
                    val targetStartLocal = destDesc.localZoomFor(maxOf(mainEq, sourceTargetLocal * currentDesc.minEquivalentZoom), effectiveZoomMin, mainEq)
                    performLensHandoff(
                        index = destDesc.index,
                        switchLocalZoom = targetStartLocal,
                        targetLocalFinal = targetLocalFinal,
                        animationMin = 1.0f,
                        animationMax = destDesc.maxLocalZoom(mainEq),
                        timelineGen = gen,
                        animateAfterNonInstantReady = targetLocalFinal > targetStartLocal + 0.01f,
                        continueTimelineOnInstant = false,
                        isInteractiveDrag = false
                    )
                }
                return
            }
        }

        // Single authoritative 500 ms frame-synchronized timeline driven by Choreographer withFrameNanos!
        // Pre-compute lens descriptors once before the loop so ZERO heap allocations happen per frame.
        // - Zero 200 ms hold freeze and zero hard cut on UW -> 1x.
        // - Zero premature switch to a paused cropped-1x UW frame on 1x -> UW.
        // - Zero intermediate pause at 1x on direct UW <-> 2x / 10x transitions.
        // - Zero wall-clock teleport if a cold Photo Camera2 IO request temporarily pauses the handoff.
        // When overlapped video switching is available, pre-open the crossing destination lens at
        // t = 0 so UW -> 1x / UW -> 2x / 2x -> UW animate along ONE unbroken continuous curve with
        // ZERO pause at 1x and ZERO two-part animation!
        val preWarmCrossingDesc = if (overlappedVideoReady) {
            val mainDesc = descriptors.firstOrNull { !it.isUltraWide && !it.isTelephoto }
            val uwDesc = descriptors.firstOrNull { it.isUltraWide }
            when {
                crossesUpFromUw && mainDesc != null && mainDesc.index != currentIdx -> mainDesc
                currentDesc?.isUltraWide != true &&
                    targetGlobal < mainEq - UnifiedZoomMath.LOG_EQUALITY_EPSILON &&
                    uwDesc != null && uwDesc.index != currentIdx -> uwDesc
                else -> null
            }
        } else null
        val crossingReached = java.util.concurrent.atomic.AtomicBoolean(false)
        val preWarmActive = java.util.concurrent.atomic.AtomicBoolean(false)
        val preWarmCommitted = java.util.concurrent.atomic.AtomicBoolean(false)
        val preWarmFailed = java.util.concurrent.atomic.AtomicBoolean(false)
        if (preWarmCrossingDesc != null) {
            val preWarmOpt = options.getOrNull(preWarmCrossingDesc.index)
            if (preWarmOpt != null) {
                // With the GPU optical zoom bridge active, keep the candidate sensor locked at
                // 1.0x HAL zoom for fastest first-frame settle and zero HAL zoom lag; the GPU
                // shader renders the exact crossing/live local zoom on frame #1 atomically.
                val preWarmStartZoom = if (gpuBridgeActive) {
                    1.0f
                } else {
                    preWarmCrossingDesc.localZoomFor(mainEq, effectiveZoomMin, mainEq)
                }
                val destFinalForVm = preWarmCrossingDesc.localZoomFor(targetGlobal, effectiveZoomMin, mainEq)
                val onPreWarmComplete: (Boolean) -> Unit = { switched ->
                    if (switched) {
                        preWarmCommitted.set(true)
                        val liveG = unifiedZoomController.currentLogicalZoom
                        val postZoom = preWarmCrossingDesc.localZoomFor(liveG, effectiveZoomMin, mainEq)
                        if (gpuBridgeActive) {
                            cameraEngine.setRealtimeGpuTargetLocalZoom(postZoom, preWarmCrossingDesc.index)
                        }
                        viewModel.selectRearLens(
                            preWarmCrossingDesc.index,
                            destFinalForVm,
                            initialZoomRatio = postZoom,
                            allowWhileRecording = latestState.isRecording,
                            maxLocalZoomOverride = preWarmCrossingDesc.maxLocalZoom(mainEq)
                        )
                        pendingLensZoomTransition = null
                    } else {
                        preWarmFailed.set(true)
                    }
                    if (recordingSwitchInFlightGeneration == gen) {
                        recordingSwitchInFlightGeneration = null
                    }
                    unifiedZoomController.resumeTimeline(gen, System.nanoTime())
                }
                val accepted = if (latestState.isRecording) {
                    cameraEngine.switchRearLensWhileRecording(
                        index = preWarmCrossingDesc.index,
                        initialZoomRatio = preWarmStartZoom,
                        readyToCommitGate = { crossingReached.get() },
                        targetZoomProvider = {
                            preWarmCrossingDesc.localZoomFor(
                                unifiedZoomController.currentLogicalZoom,
                                effectiveZoomMin,
                                mainEq
                            )
                        },
                        useGpuZoomBridge = gpuBridgeActive,
                        onComplete = onPreWarmComplete
                    )
                } else {
                    cameraEngine.switchRearLensVideoPreviewOverlapped(
                        index = preWarmCrossingDesc.index,
                        initialZoomRatio = preWarmStartZoom,
                        readyToCommitGate = { crossingReached.get() },
                        targetZoomProvider = {
                            preWarmCrossingDesc.localZoomFor(
                                unifiedZoomController.currentLogicalZoom,
                                effectiveZoomMin,
                                mainEq
                            )
                        },
                        useGpuZoomBridge = gpuBridgeActive,
                        onComplete = onPreWarmComplete
                    )
                }
                if (accepted) {
                    preWarmActive.set(true)
                    // On direct 1x -> UW tap, Main cannot zoom below 1.0x: open the crossing gate at
                    // t=0ms (saves a full Choreographer frame) and keep the unanchored timeline held at
                    // 1.0x until UW commits so the full smooth 500ms zoom-out plays on live UW frames.
                    if (preWarmCrossingDesc.isUltraWide && startGlobal <= mainEq + 0.01f) {
                        crossingReached.set(true)
                        recordingSwitchInFlightGeneration = gen
                    }
                }
            }
        }

        val uwEqSnapshot = descriptors.firstOrNull { it.isUltraWide }?.minEquivalentZoom ?: 0.7f
        val videoModeSnapshot = latestState.isVideoActive
        val startWallNs = System.nanoTime()
        Log.i(
            "ZoomTransition",
            "[ZOOM_TX] START gen=$gen from=${"%.3f".format(startGlobal)}x to=${"%.3f".format(targetGlobal)}x " +
                "lens=$currentIdx video=$videoModeSnapshot instantReady=$instantSessionReady " +
                "preWarm=${preWarmActive.get()} gpuBridge=$gpuBridgeActive"
        )
        cameraEngine.isUnifiedZoomAnimating = true
        val liveZoomThrottler = ZoomApplyThrottler()
        zoomStopJob = lensTransitionScope.launch {
            var activeIdx = currentIdx
            var activeSwitchRequestedForIdx: Int? = null
            var awaitingMainSettleForUw = false
            var mainSettleHoldStartNs = 0L
            var mainSettleDone = false
            try {
                while (unifiedZoomController.generation == gen) {
                    val frameTimeNs = withFrameNanos { it }
                    val preWarmWaitingAtCrossing = preWarmActive.get() &&
                        crossingReached.get() &&
                        !preWarmCommitted.get() &&
                        !preWarmFailed.get()
                    val inFlight = photoSwitchInFlightGeneration == gen ||
                        (recordingSwitchInFlightGeneration == gen && (!preWarmActive.get() || preWarmWaitingAtCrossing)) ||
                        preWarmWaitingAtCrossing ||
                        lensSwitchHoldGeneration == gen
                    if (inFlight) {
                        // Pause curve progression ONLY while awaiting a cold switch or if the curve
                        // already hit 1.0x before the pre-opened target finished its first valid frame.
                        unifiedZoomController.holdTimeline(gen, frameTimeNs)
                        continue
                    } else if (awaitingMainSettleForUw) {
                        val timedOut = frameTimeNs - mainSettleHoldStartNs >= UnifiedZoomController.MAX_TIMELINE_HOLD_NS
                        if (!cameraEngine.isMainReadyForUltraWideHandoff(mainEq) && !timedOut) {
                            unifiedZoomController.holdTimeline(gen, frameTimeNs)
                            continue
                        }
                        awaitingMainSettleForUw = false
                        mainSettleDone = true
                        unifiedZoomController.resumeTimeline(gen, frameTimeNs)
                    } else {
                        unifiedZoomController.resumeTimeline(gen, frameTimeNs)
                    }

                    // Keep activeIdx synced with actual committed rear lens after an async handoff.
                    val committedIdx = viewModel.uiState.value.selectedRearLensIndex
                    if (preWarmCommitted.get() && preWarmCrossingDesc != null) {
                        activeIdx = preWarmCrossingDesc.index
                        activeSwitchRequestedForIdx = preWarmCrossingDesc.index
                    } else if (activeSwitchRequestedForIdx != null && committedIdx == activeSwitchRequestedForIdx) {
                        activeIdx = committedIdx
                    }

                    val activeDesc = descriptors.firstOrNull { it.index == activeIdx }
                        ?: descriptors.firstOrNull { it.index == committedIdx }
                    val sampled = unifiedZoomController.sample(
                        expectedGeneration = gen,
                        nowNs = frameTimeNs,
                        currentLens = activeDesc,
                        lenses = descriptors,
                        globalMin = effectiveZoomMin,
                        outFrame = zoomFrameScratch
                    )
                    if (!sampled) break

                    val nextGlobal = zoomFrameScratch.logicalGlobalZoom
                    zoomInputValue = nextGlobal
                    instantLensPreviewView?.updateHandoffZoomRatio(nextGlobal, uwEqSnapshot)

                    if (zoomFrameScratch.requiresLensSwitch &&
                        activeSwitchRequestedForIdx != zoomFrameScratch.targetLensIndex
                    ) {
                        val destIdx = zoomFrameScratch.targetLensIndex
                        val destDesc = descriptors.firstOrNull { it.index == destIdx } ?: continue
                        // Pre-opened overlapped target: simply open the crossing gate and wait only
                        // if its first valid frame isn't ready yet — zero zoom reset, zero 1x pause!
                        if (preWarmActive.get() &&
                            preWarmCrossingDesc != null &&
                            destIdx == preWarmCrossingDesc.index &&
                            !preWarmFailed.get()
                        ) {
                            crossingReached.set(true)
                            if (preWarmCommitted.get()) {
                                activeIdx = destIdx
                                activeSwitchRequestedForIdx = destIdx
                            } else {
                                recordingSwitchInFlightGeneration = gen
                                unifiedZoomController.holdTimeline(gen, frameTimeNs)
                                continue
                            }
                        } else {
                        val curState = viewModel.uiState.value
                        val destMax = if (destDesc.isLogicalMultiCam) {
                            maxOf(curState.hardwareCaps.maxZoom, destDesc.hardwareMaxLocalZoom)
                        } else destDesc.maxLocalZoom(mainEq)
                        val destMin = if (destDesc.isLogicalMultiCam) effectiveZoomMin else 1.0f
                        val destFinal = destDesc.localZoomFor(targetGlobal, effectiveZoomMin, mainEq)

                        val instantReadyNow = curState.settings.instantLensSwitchEnabled &&
                            cameraEngine.isInstantLensSessionReady()
                        if (!mainSettleDone &&
                            instantReadyNow &&
                            !curState.isRecording &&
                            destDesc.isUltraWide &&
                            !destDesc.isLogicalMultiCam &&
                            activeDesc != null &&
                            !activeDesc.isUltraWide &&
                            !cameraEngine.isMainReadyForUltraWideHandoff(mainEq)
                        ) {
                            // Hold briefly at 1.0x until Camera2's rendered Main frame settles near
                            // 1.0x equivalence while pre-aiming standby UW at the exact crossing FOV.
                            awaitingMainSettleForUw = true
                            mainSettleHoldStartNs = frameTimeNs
                            unifiedZoomController.holdTimeline(gen, frameTimeNs)
                            zoomInputValue = mainEq
                            instantLensPreviewView?.updateHandoffZoomRatio(mainEq, uwEqSnapshot)
                            applyZoomFrame(
                                localZoom = 1.0f,
                                immediate = true,
                                syncViewModel = false,
                                cachedLens = activeDesc,
                                cachedMainEq = mainEq,
                                cachedUwEq = uwEqSnapshot
                            )
                            cameraEngine.preSyncStandbyLensForTransition(
                                targetGlobalZoom = nextGlobal.coerceAtMost(mainEq),
                                isVideo = videoModeSnapshot
                            )
                            continue
                        }

                        activeSwitchRequestedForIdx = destIdx
                        Log.i(
                            "ZoomTransition",
                            "[ZOOM_TX] HANDOFF gen=$gen fromLens=$activeIdx toLens=$destIdx " +
                                "global=${"%.3f".format(nextGlobal)}x local=${"%.3f".format(zoomFrameScratch.targetLocalZoom)}x " +
                                "elapsedMs=${(System.nanoTime() - startWallNs) / 1_000_000L} instantReady=$instantReadyNow"
                        )
                        if (!instantReadyNow && !curState.isRecording && !overlappedVideoReady) {
                            // Non-instant Camera2 reopen fallback: hand off cleanly at matched FOV
                            // and animate the remaining curve once CameraReady fires.
                            performLensHandoff(
                                index = destIdx,
                                switchLocalZoom = zoomFrameScratch.targetLocalZoom,
                                targetLocalFinal = destFinal,
                                animationMin = destMin,
                                animationMax = destMax,
                                timelineGen = gen,
                                animateAfterNonInstantReady = true,
                                continueTimelineOnInstant = false,
                                isInteractiveDrag = false
                            )
                            return@launch
                        }
                        val handoffAccepted = performLensHandoff(
                            index = destIdx,
                            switchLocalZoom = zoomFrameScratch.targetLocalZoom,
                            targetLocalFinal = destFinal,
                            animationMin = destMin,
                            animationMax = destMax,
                            timelineGen = gen,
                            animateAfterNonInstantReady = false,
                            continueTimelineOnInstant = true,
                            isInteractiveDrag = false,
                            // Symmetric continuous handoff in BOTH Photo and Video modes — zero
                            // 200 ms hold freeze on UW -> 1x!
                            holdBeforeInstantSwitchMs = 0L
                        )
                        if (pendingLensZoomTransition != null) {
                            return@launch
                        }
                        if (handoffAccepted && photoSwitchInFlightGeneration != gen &&
                            recordingSwitchInFlightGeneration != gen
                        ) {
                            // Committed synchronously (Video Instant Switch or pre-matched Photo fast-path).
                            activeIdx = destIdx
                        } else if (!handoffAccepted && activeDesc != null) {
                            applyZoomFrame(
                                localZoom = activeDesc.localZoomFor(nextGlobal, effectiveZoomMin, mainEq),
                                immediate = true,
                                syncViewModel = false,
                                cachedLens = activeDesc,
                                cachedMainEq = mainEq,
                                cachedUwEq = uwEqSnapshot
                            )
                        }
                        }
                    } else if (zoomFrameScratch.requiresLensSwitch && activeDesc != null) {
                        val srcLocal = activeDesc.localZoomFor(nextGlobal, effectiveZoomMin, mainEq)
                        if (gpuBridgeActive) {
                            val safeSrc = UnifiedZoomMath.clampLocalZoomForLens(
                                localZoom = srcLocal,
                                lens = activeDesc,
                                globalMin = effectiveZoomMin,
                                globalMax = effectiveZoomMax,
                                isFrontCamera = false,
                                mainEquivalent = mainEq
                            )
                            onDirectZoomDispatched(safeSrc)
                            cameraEngine.setRealtimeGpuTargetLocalZoom(safeSrc, activeDesc.index)
                            if (targetGlobal < startGlobal && !activeDesc.isUltraWide &&
                                liveZoomThrottler.shouldDispatch(safeSrc, frameTimeNs)
                            ) {
                                cameraEngine.applyLiveZoom(safeSrc, immediate = true)
                            }
                        } else {
                            applyZoomFrame(
                                localZoom = srcLocal,
                                immediate = true,
                                syncViewModel = false,
                                cachedLens = activeDesc,
                                cachedMainEq = mainEq,
                                cachedUwEq = uwEqSnapshot
                            )
                        }
                    } else {
                        val targetLensDesc = descriptors.firstOrNull { it.index == zoomFrameScratch.targetLensIndex } ?: activeDesc
                        if (gpuBridgeActive) {
                            val safeLocal = UnifiedZoomMath.clampLocalZoomForLens(
                                localZoom = zoomFrameScratch.targetLocalZoom,
                                lens = targetLensDesc,
                                globalMin = effectiveZoomMin,
                                globalMax = effectiveZoomMax,
                                isFrontCamera = false,
                                mainEquivalent = mainEq
                            )
                            onDirectZoomDispatched(safeLocal)
                            cameraEngine.setRealtimeGpuTargetLocalZoom(safeLocal, targetLensDesc?.index)
                            if (zoomFrameScratch.finished) {
                                viewModel.setZoomRatio(safeLocal)
                                // Commit final zoom to Camera2 HAL while GPU bridge stays armed so the
                                // exact SENSOR_TIMESTAMP-matched frame drops GPU scale -> 1.0x seamlessly.
                                liveZoomThrottler.shouldDispatch(safeLocal, frameTimeNs, isFinal = true)
                                cameraEngine.applyLiveZoom(safeLocal, immediate = true)
                                gpuZoomClearJob = lensTransitionScope.launch {
                                    delay(600L)
                                    if (unifiedZoomController.generation == gen) {
                                        cameraEngine.clearRealtimeGpuTargetLocalZoom()
                                    }
                                }
                            } else if (targetGlobal < startGlobal && targetLensDesc?.isUltraWide != true &&
                                liveZoomThrottler.shouldDispatch(safeLocal, frameTimeNs)
                            ) {
                                cameraEngine.applyLiveZoom(safeLocal, immediate = true)
                            }
                        } else {
                            applyZoomFrame(
                                localZoom = zoomFrameScratch.targetLocalZoom,
                                immediate = true,
                                syncViewModel = zoomFrameScratch.finished,
                                cachedLens = targetLensDesc,
                                cachedMainEq = mainEq,
                                cachedUwEq = uwEqSnapshot
                            )
                        }
                    }

                    if (zoomFrameScratch.finished) {
                        val endElapsedMs = (System.nanoTime() - startWallNs) / 1_000_000L
                        Log.i(
                            "ZoomTransition",
                            "[ZOOM_TX] DONE gen=$gen final=${"%.3f".format(nextGlobal)}x " +
                                "elapsedMs=$endElapsedMs frames=${unifiedZoomController.lastFrameCount} " +
                                "handoffs=${unifiedZoomController.lastHandoffCount} " +
                                "maxLogStep=${"%.4f".format(unifiedZoomController.lastMaxLogStep)} " +
                                "pausedMs=${unifiedZoomController.lastPausedTotalNs / 1_000_000L}"
                        )
                        break
                    }
                }
            } finally {
                if (unifiedZoomController.generation == gen) {
                    cameraEngine.isUnifiedZoomAnimating = false
                }
            }
        }
    }

    fun selectRearLensWithTransition(index: Int, targetGlobalZoom: Float) {
        animateUnifiedZoomTo(targetGlobalZoom, explicitLensIndex = index)
    }

    fun applyZoomFromUser(globalZoom: Float) {
        zoomStopJob?.cancel()
        previewHandoffJob?.cancel()
        gpuZoomClearJob?.cancel()
        gpuZoomClearJob = null
        cameraEngine.clearRealtimeGpuTargetLocalZoom()
        cameraEngine.isUnifiedZoomAnimating = false
        pendingLensZoomTransition = null
        photoSwitchInFlightGeneration = null
        recordingSwitchInFlightGeneration = null
        val latestState = viewModel.uiState.value
        val targetGlobal = globalZoom.coerceIn(effectiveZoomMin, effectiveZoomMax)
        val gen = unifiedZoomController.snapTo(targetGlobal)
        if (latestState.isFrontCamera) {
            val local = targetGlobal.coerceIn(
                latestState.hardwareCaps.minZoom,
                latestState.hardwareCaps.maxZoom.coerceAtLeast(latestState.hardwareCaps.minZoom)
            )
            applyZoomFrame(local)
            return
        }

        val options = latestState.hardwareCaps.rearLensOptions
        val descriptors = buildZoomDescriptors(options)
        val currentDesc = descriptors.firstOrNull { it.index == latestState.selectedRearLensIndex }
        val mainEq = descriptors.firstOrNull { !it.isUltraWide && !it.isTelephoto }?.minEquivalentZoom ?: 1.0f
        if (latestState.settings.instantLensSwitchEnabled &&
            (targetGlobal <= mainEq + 0.6f || currentDesc?.isUltraWide == true)
        ) {
            cameraEngine.preSyncStandbyLensForTransition(mainEq, latestState.isVideoActive)
        }
        val targetDesc = UnifiedZoomMath.resolveLensForTransition(
            globalZoom = targetGlobal,
            targetGlobalZoom = targetGlobal,
            currentLens = currentDesc,
            lenses = descriptors,
            isInteractiveDrag = true
        )
        if (targetDesc != null && targetDesc.index != latestState.selectedRearLensIndex) {
            val localOnTarget = targetDesc.localZoomFor(targetGlobal, effectiveZoomMin, mainEq)
            val animMin = if (targetDesc.isLogicalMultiCam) effectiveZoomMin else 1.0f
            val animMax = if (targetDesc.isLogicalMultiCam) {
                maxOf(latestState.hardwareCaps.maxZoom, targetDesc.hardwareMaxLocalZoom)
            } else targetDesc.maxLocalZoom(mainEq)
            // Switch directly at exact matched FOV during drag — NEVER launch a 500 ms animation!
            performLensHandoff(
                index = targetDesc.index,
                switchLocalZoom = localOnTarget,
                targetLocalFinal = localOnTarget,
                animationMin = animMin,
                animationMax = animMax,
                timelineGen = gen,
                animateAfterNonInstantReady = false,
                continueTimelineOnInstant = true,
                isInteractiveDrag = true
            )
            return
        }

        val activeDesc = targetDesc ?: currentDesc
        val localZoom = activeDesc?.localZoomFor(targetGlobal, effectiveZoomMin, mainEq)
            ?: targetGlobal.coerceIn(effectiveZoomMin, effectiveZoomMax)
        applyZoomFrame(localZoom)
    }

    fun animateZoomStopTo(targetGlobalZoom: Float) {
        animateUnifiedZoomTo(targetGlobalZoom)
    }

    val latestZoomInput = rememberUpdatedState<(Float) -> Unit> { ratio ->
        applyZoomFromUser(ratio)
    }

    LaunchedEffect(cameraReadyEpoch, state.selectedRearLensIndex, pendingLensZoomTransition) {
        val pending = pendingLensZoomTransition ?: return@LaunchedEffect
        if (state.selectedRearLensIndex != pending.targetLensIndex) {
            pendingLensZoomTransition = null
            return@LaunchedEffect
        }
        if (cameraReadyEpoch > pending.requestedAtReadyEpoch) {
            pendingLensZoomTransition = null
            runZoomStopAnimation(
                pending.startZoom,
                pending.targetZoom,
                pending.minZoom,
                pending.maxZoom
            )
        }
    }

    // Keep the preview at full native scale and opacity during lens handoff —
    // no dimming dip or redundant scale pulse fighting the shader transition.
    val previewHandoffScale = 1f
    val previewHandoffAlpha = 1f

    // Measured root bounds for continuous liquid-glass pill-to-menu morph animations
    var containerOriginInRoot by remember { mutableStateOf(Offset.Zero) }
    var quickButtonBounds by remember { mutableStateOf(Rect.Zero) }
    var videoQualityPillBounds by remember { mutableStateOf(Rect.Zero) }
    var activeModePillBounds by remember { mutableStateOf(Rect.Zero) }

    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val isVideoFramed = isVideo && state.effectiveAspectRatio != AspectRatioOption.FULL
    val isStandardFramed = !isOverlayChrome && state.effectiveAspectRatio != AspectRatioOption.FULL

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(PureBlack)
            .onGloballyPositioned { coords ->
                containerOriginInRoot = coords.positionInRoot()
            }
            .testTag("camera_main_screen")
    ) {
    // Capture exact root-level bottom offset so floating MorphingGlassOverlay panels stay right above ModeSelectorRow
    val desiredBottom = maxOf(navBottom, 45.dp)
    var resolvedBottomPad by remember { mutableStateOf(desiredBottom) }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.statusBars)
    ) {
        val baselineTopBarH = 48.dp
        val baselineShutterH = 68.dp
        val baselineModeH = 42.dp
        val baselineOverhead = baselineTopBarH + baselineShutterH + baselineModeH
        val maxPreviewH = (maxHeight - baselineOverhead - desiredBottom).coerceAtLeast(0.dp)
        val videoMaxPreviewH = (maxHeight - baselineModeH - desiredBottom).coerceAtLeast(0.dp)
        val previewTargetHeight = when {
            isStandardFramed -> minOf(maxWidth / state.effectiveAspectRatio.ratio, maxPreviewH)
            isVideoFramed -> minOf(maxWidth / state.effectiveAspectRatio.ratio, videoMaxPreviewH)
            else -> maxHeight
        }
        val baseNonBottomGaps = 11.dp + 17.dp + 18.dp + 35.dp // 81dp -> matches 1080x2400 daytime reference exactly
        val remainingSpace = (maxHeight - previewTargetHeight - baselineOverhead).coerceAtLeast(0.dp)
        val nonBottomPool = (remainingSpace - desiredBottom).coerceAtLeast(0.dp)
        val shrinkScale = if (isStandardFramed && nonBottomPool < baseNonBottomGaps) {
            (nonBottomPool / baseNonBottomGaps).coerceIn(0f, 1f)
        } else {
            1f
        }
        val extraSpace = if (isStandardFramed) (nonBottomPool - baseNonBottomGaps).coerceAtLeast(0.dp) else 0.dp

        val topBarTopSpacer = if (isStandardFramed) 11.dp * shrinkScale else 6.dp
        val topBarBottomSpacer = if (isStandardFramed) 17.dp * shrinkScale else 6.dp
        val previewToShutterSpacer = if (isStandardFramed) 18.dp * shrinkScale + extraSpace * 0.28f else 14.dp
        val shutterToModeSpacer = if (isStandardFramed) 35.dp * shrinkScale + extraSpace * 0.38f else 14.dp
        val bottomSpacer = desiredBottom + extraSpace * 0.34f
        LaunchedEffect(bottomSpacer) {
            resolvedBottomPad = bottomSpacer
        }

        Column(modifier = Modifier.fillMaxSize()) {
        if (!isOverlayChrome) {
            // Pure black Top Bar above 4:3 preview (exact daytime reference vertical rhythm)
            Spacer(modifier = Modifier.height(topBarTopSpacer))
            when {
                state.isMasterMode && state.activePanel != ActivePanel.FLASH -> {
                    MasterTopBar(
                        state = state,
                        onFlashClick = { viewModel.togglePanel(ActivePanel.FLASH) },
                        onAutoNightToggle = viewModel::toggleMasterAutoNight,
                        onEvClick = { viewModel.togglePanel(ActivePanel.EV) },
                        onFormatClick = { viewModel.togglePanel(ActivePanel.MASTER_FORMAT_PICKER) },
                        onQuickSettingsClick = { viewModel.togglePanel(ActivePanel.QUICK_SETTINGS) },
                        onQuickButtonBounds = { quickButtonBounds = it }
                    )
                }
                state.primaryMode == PrimaryMode.PORTRAIT && state.activeMoreSubMode == null && state.activePanel != ActivePanel.FLASH -> {
                    PortraitTopBar(
                        state = state,
                        onFlashClick = { viewModel.togglePanel(ActivePanel.FLASH) },
                        onApertureClick = { viewModel.togglePanel(ActivePanel.PORTRAIT_STYLE_PICKER) },
                        onEvClick = { viewModel.togglePanel(ActivePanel.EV) },
                        onQuickSettingsClick = { viewModel.togglePanel(ActivePanel.QUICK_SETTINGS) },
                        onQuickButtonBounds = { quickButtonBounds = it }
                    )
                }
                else -> {
                    TopControlBar(
                        state = state,
                        onFlashTogglePanel = { viewModel.togglePanel(ActivePanel.FLASH) },
                        onFlashSelected = viewModel::setFlashMode,
                        onEvTogglePanel = { viewModel.togglePanel(ActivePanel.EV) },
                        onLensScanClick = {
                            viewModel.showToast("Point at text or QR code to scan")
                        },
                        onQuickSettingsToggle = { viewModel.togglePanel(ActivePanel.QUICK_SETTINGS) },
                        onVideoQualityToggle = { viewModel.togglePanel(ActivePanel.VIDEO_QUALITY) },
                        onQuickButtonBounds = { quickButtonBounds = it },
                        onVideoQualityPillBounds = { videoQualityPillBounds = it }
                    )
                }
            }
            Spacer(modifier = Modifier.height(topBarBottomSpacer))
        }

        if (isVideoFramed) {
            // Keep Video viewfinder strictly 9:16 (no vertical stretch on tall screens);
            // place any extra height above as clean black so the viewfinder rests flush above the mode bar.
            Spacer(modifier = Modifier.weight(1f))
        }

        // Main preview + floating frosted glass overlays region
        val previewContainerModifier = if (isStandardFramed || isVideoFramed) {
            Modifier
                .fillMaxWidth()
                .height(previewTargetHeight)
                .background(PureBlack)
        } else {
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(PureBlack)
        }
        BoxWithConstraints(modifier = previewContainerModifier) {
            // Preview geometry: previewContainerModifier already enforces exact aspect height for framed modes.
            val previewModifier = Modifier.fillMaxSize()

            Box(
                modifier = previewModifier
                    .clip(RoundedCornerShape(if (isVideo) 0.dp else 0.dp))
                    .onGloballyPositioned { coords ->
                        backdropState.previewCoords = coords
                        val nextBounds = Rect(
                            offset = coords.positionInRoot(),
                            size = Size(coords.size.width.toFloat(), coords.size.height.toFloat())
                        )
                        if (backdropState.previewBoundsInRoot != nextBounds) {
                            backdropState.previewBoundsInRoot = nextBounds
                        }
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
                    .pointerInput(Unit) {
                        detectTransformGestures { _, _, zoomChange, _ ->
                            if (zoomChange != 1f) {
                                val (minZoom, reportedMaxZoom) = latestZoomBounds.value
                                val nextZoom = (zoomInputValue * zoomChange).coerceIn(
                                    minZoom,
                                    reportedMaxZoom.coerceAtLeast(minZoom)
                                )
                                zoomInputValue = nextZoom
                                latestZoomInput.value(nextZoom)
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
                    if (state.specialVideoEnabled && isVideo) {
                        SpecialVideoPreviewLayer(
                            mainTextureView = specialMainTextureView,
                            wideTextureView = specialWideTextureView,
                            activeLensZoom = state.specialVideoActiveLensZoom,
                            wideFrameAvailable = specialWideFrameAvailable,
                            previewScaleOverride = specialPreviewScale,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else if ((state.isVideoActive || instantPhotoPreviewActive) && yuvPreviewView != null) {
                        Box(Modifier.fillMaxSize()) {
                            AndroidView(
                                factory = {
                                    (yuvPreviewView.parent as? android.view.ViewGroup)?.removeView(yuvPreviewView)
                                    yuvPreviewView
                                },
                                modifier = Modifier.fillMaxSize().graphicsLayer {
                                    scaleX = previewHandoffScale
                                    scaleY = previewHandoffScale
                                    alpha = previewHandoffAlpha
                                }
                            )
                            // Video mode ALWAYS shows the GPU EIS+-stabilized yuvPreviewView directly
                            // (matching the recorded MP4 framing, crop, gyro stabilization, and 500 ms
                            // optical transition on both Main and Ultra-Wide lenses). Raw TextureViews
                            // are mounted only for instant Photo preview outside Portrait Video.
                            if (state.activeMoreSubMode != MoreSubMode.PORTRAIT_VIDEO &&
                                !state.isVideoActive &&
                                instantPhotoPreviewActive &&
                                instantLensPreviewView != null
                            ) {
                                AndroidView(
                                    factory = {
                                        (instantLensPreviewView.parent as? android.view.ViewGroup)?.removeView(instantLensPreviewView)
                                        instantLensPreviewView
                                    },
                                    modifier = Modifier.fillMaxSize()
                                )
                            }
                        }
                    } else if (state.useGlLutPreview && glLutPreviewView != null) {
                        AndroidView(
                            factory = {
                                (glLutPreviewView.parent as? android.view.ViewGroup)?.removeView(glLutPreviewView)
                                glLutPreviewView
                            },
                            modifier = Modifier.fillMaxSize().graphicsLayer {
                                scaleX = previewHandoffScale
                                scaleY = previewHandoffScale
                                alpha = previewHandoffAlpha
                            }
                        )
                    } else {
                        AndroidView(
                            factory = {
                                (previewView.parent as? android.view.ViewGroup)?.removeView(previewView)
                                previewView
                            },
                            modifier = Modifier.fillMaxSize().graphicsLayer {
                                scaleX = previewHandoffScale
                                scaleY = previewHandoffScale
                                alpha = previewHandoffAlpha
                            }
                        )
                    }
                }

                androidx.compose.animation.AnimatedVisibility(
                    visible = lensHandoffSnapshotVisible,
                    modifier = Modifier.fillMaxSize(),
                    enter = EnterTransition.None,
                    exit = fadeOut(tween(160))
                ) {
                    lensHandoffSnapshot?.let { frame ->
                        Image(
                            bitmap = frame,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }

                // Composition assistance grid
                CompositionGridOverlay(grid = state.settings.compositionGrid)

                // Tilt-Shift band overlay
                if (state.activeMoreSubMode == MoreSubMode.TILT_SHIFT) {
                    TiltShiftOverlay(focusPos = state.tiltShiftPos)
                }

                // Panorama horizontal guide band, live start-edge preview strip, directional arrow toggle & hint pill
                if (isPano && !isMoreSheet && state.activePanel == ActivePanel.NONE) {
                    PanoramaGuideOverlay(
                        panRight = state.panoPanRight,
                        capturedCount = state.panoCapturedCount,
                        capturedPreview = panoStripBitmap,
                        previewView = previewView,
                        isActive = hasCameraPermission && isPano,
                        onToggleDirection = viewModel::togglePanoDirection
                    )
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

                // PRO info icon (hidden in MASTER mode so top-right matches Reference Screenshot 1)
                if (isPro && !state.isMasterMode && !isVideo && !isMoreSheet) {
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

                // Video & Panorama Top Bar stays mounted over full-bleed viewfinder
                if (isOverlayChrome) {
                    val topBarAlpha by animateFloatAsState(
                        targetValue = if (isVideoQualityOpen) 0f else 1f,
                        animationSpec = tween(160),
                        label = "video_topbar_alpha"
                    )
                    if (state.activeMoreSubMode == MoreSubMode.PORTRAIT_VIDEO && state.activePanel != ActivePanel.FLASH) {
                        PortraitTopBar(
                            state = state,
                            onFlashClick = { viewModel.togglePanel(ActivePanel.FLASH) },
                            onApertureClick = { viewModel.togglePanel(ActivePanel.PORTRAIT_STYLE_PICKER) },
                            onEvClick = { viewModel.togglePanel(ActivePanel.EV) },
                            onQuickSettingsClick = { viewModel.togglePanel(ActivePanel.QUICK_SETTINGS) },
                            onQuickButtonBounds = { quickButtonBounds = it },
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .fillMaxWidth()
                                .padding(top = 8.dp)
                                .graphicsLayer { alpha = topBarAlpha }
                        )
                    } else {
                        TopControlBar(
                            state = state,
                            onFlashTogglePanel = { viewModel.togglePanel(ActivePanel.FLASH) },
                            onFlashSelected = viewModel::setFlashMode,
                            onEvTogglePanel = { viewModel.togglePanel(ActivePanel.EV) },
                            onLensScanClick = { viewModel.showToast("Point at text or QR code") },
                            onQuickSettingsToggle = { viewModel.togglePanel(ActivePanel.QUICK_SETTINGS) },
                            onVideoQualityToggle = { viewModel.togglePanel(ActivePanel.VIDEO_QUALITY) },
                            onQuickButtonBounds = { quickButtonBounds = it },
                            onVideoQualityPillBounds = { videoQualityPillBounds = it },
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .fillMaxWidth()
                                .padding(top = 8.dp)
                                .graphicsLayer { alpha = topBarAlpha }
                        )
                    }

                    // Pro Video clean top-right eye icon matching reference screenshot; toggles LOG/LUT control strip
                    if (isProVideo && !isVideoQualityOpen && !state.isRecording) {
                        val proVideoToolsCd = stringResource(R.string.cd_pro_video_tools)
                        val toolsActive = state.proVideoToolsVisible ||
                            state.activeLogProfile.isLog ||
                            state.settings.proVideoLutEnabled
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(top = 56.dp, end = 10.dp)
                                .size(48.dp)
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                    onClick = viewModel::toggleProVideoTools
                                )
                                .semantics { contentDescription = proVideoToolsCd }
                                .testTag("pro_video_eye_button"),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Visibility,
                                contentDescription = null,
                                tint = if (toolsActive) AccentOrange else PrimaryWhite,
                                modifier = Modifier.size(24.dp)
                            )
                        }

                        androidx.compose.animation.AnimatedVisibility(
                            visible = state.proVideoToolsVisible,
                            enter = fadeIn(tween(150)) + scaleIn(initialScale = 0.92f),
                            exit = fadeOut(tween(120)) + scaleOut(targetScale = 0.92f),
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = 62.dp, end = 52.dp)
                        ) {
                            ProVideoModeControlStrip(
                                state = state,
                                onOpenLogPanel = { viewModel.togglePanel(ActivePanel.LOG_PANEL) },
                                onOpenLutPanel = { viewModel.togglePanel(ActivePanel.LUT_PANEL) }
                            )
                        }
                    }

                    // Small unobtrusive AI Auto Exposure teaching button in video viewfinder
                    if (state.settings.aiAutoExposureEnabled && state.isVideoActive && !isVideoQualityOpen) {
                        AiExposureViewfinderButton(
                            isCorrectionActive = kotlin.math.abs(state.aiAeDeltaEv) >= 0.08f,
                            isLearnedMatch = state.aiAeMatchedConfidence >= 0.72f,
                            isTeachingActive = state.aiAeTeachingActive,
                            onClick = {
                                if (state.aiAeTeachingActive) {
                                    viewModel.cancelAiExposureTeaching()
                                } else {
                                    viewModel.startAiExposureTeaching()
                                }
                            },
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(
                                    top = if (isProVideo && !state.isRecording) 106.dp else 56.dp,
                                    end = 10.dp
                                )
                        )

                        val evStep = state.hardwareCaps.evStep.takeIf { it > 0f } ?: 0.33f
                        val minEv = state.hardwareCaps.evMinIndex * evStep
                        val maxEv = state.hardwareCaps.evMaxIndex * evStep
                        AiExposureTeachingPanel(
                            visible = state.aiAeTeachingActive,
                            sceneLabel = state.aiAeSceneLabel,
                            originalEv = state.aiAeTeachingOriginalEv,
                            targetEv = state.aiAeTeachingTargetEv,
                            minEv = minEv,
                            maxEv = maxEv,
                            onTargetEvChanged = viewModel::updateAiExposureTeachingTarget,
                            onSave = {
                                viewModel.saveAiExposureTeaching(
                                    controller = cameraEngine.aiAeController,
                                    lensKey = cameraEngine.activeLensKeyForAiAe(state)
                                )
                            },
                            onCancel = viewModel::cancelAiExposureTeaching,
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(horizontal = 16.dp, vertical = 78.dp)
                        )
                    }
                }

                // Compact HI-RES toggle pill (50MP 4-Frame SR vs Sensor Max)
                if (state.activeMoreSubMode == MoreSubMode.HI_RES && !isMoreSheet && state.activePanel == ActivePanel.NONE) {
                    HiResModeTogglePill(
                        multiFrameEnabled = state.settings.hiResMultiFrameEnabled,
                        onToggle = viewModel::toggleHiResMultiFrame,
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 12.dp)
                    )
                }

                // Special Video keeps the normal Hasselbled bottom lens selector (no side rail).

                // Hardware info popover (PRO mode) matching reference open/close curves
                androidx.compose.animation.AnimatedVisibility(
                    visible = state.activePanel == ActivePanel.INFO_OVERLAY,
                    enter = fadeIn(tween(150)) + scaleIn(
                        initialScale = 0.84f,
                        animationSpec = FloatingPanelMotion.OpenSpring
                    ),
                    exit = fadeOut(
                        tween(FloatingPanelMotion.CLOSE_DURATION_MS, easing = FloatingPanelMotion.CloseEasing)
                    ) + scaleOut(
                        targetScale = 0.84f,
                        animationSpec = FloatingPanelMotion.CloseTween
                    ),
                    modifier = Modifier.align(Alignment.Center)
                ) {
                    CameraInfoOverlay(
                        caps = state.hardwareCaps,
                        backdropState = backdropState,
                        onDismiss = viewModel::closePanel
                    )
                }

                // Lens diagnostics are intentionally not shown over the viewfinder.
                // Open Settings > Diagnostics > Lens diagnostics to review the latest report.

                // Subtle transient status toast pill
                androidx.compose.animation.AnimatedVisibility(
                    visible = state.statusToast != null && !hideViewfinderStatusText,
                    enter = fadeIn(tween(160)),
                    exit = fadeOut(tween(180)),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(
                            top = when {
                                state.activeMoreSubMode == MoreSubMode.PRO_VIDEO -> 114.dp
                                isVideo -> 72.dp
                                state.activeMoreSubMode == MoreSubMode.HI_RES -> 64.dp
                                else -> 18.dp
                            }
                        )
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

                // Optional top-center subject guidance hint pill (matches "Move further away" in Reference Screenshots)
                androidx.compose.animation.AnimatedVisibility(
                    visible = state.subjectHint != null && state.statusToast == null &&
                        !isMoreSheet && !hideViewfinderStatusText,
                    enter = fadeIn(tween(180)),
                    exit = fadeOut(tween(180)),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = if (isVideo) 72.dp else 18.dp)
                ) {
                    state.subjectHint?.let { hint ->
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0x991E1E24))
                                .padding(horizontal = 14.dp, vertical = 6.dp)
                                .testTag("subject_hint_pill")
                        ) {
                            Text(
                                text = hint,
                                fontFamily = InterFontFamily,
                                fontWeight = FontWeight.Medium,
                                fontSize = 13.sp,
                                color = PrimaryWhite
                            )
                        }
                    }
                }

                // Multi-frame / computational capture processing indicator
                androidx.compose.animation.AnimatedVisibility(
                    visible = state.isProcessingCapture && !hideViewfinderStatusText,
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
                            text = state.processingLabel ?: when (state.activeMoreSubMode) {
                                MoreSubMode.NIGHT -> "Processing Night burst…"
                                MoreSubMode.HI_RES -> "Processing Hi-Res…"
                                else -> "Processing…"
                            },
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
                        if (isOverlayChrome && !videoHideDeck) {
                            val videoShutterDeck: @Composable () -> Unit = {
                                if (state.activeMoreSubMode == MoreSubMode.PORTRAIT_VIDEO) {
                                    PortraitShutterDeck(
                                        isVideoMode = true,
                                        isRecording = state.isRecording,
                                        lastCapturedUri = state.lastCapturedUri,
                                        onGalleryClick = onGalleryClick,
                                        onShutterClick = onShutterClick,
                                        onSwitchCamera = viewModel::switchCamera
                                    )
                                } else {
                                    ShutterDeck(
                                        state = state,
                                        onGalleryClick = onGalleryClick,
                                        onShutterClick = onShutterClick,
                                        onSwitchCamera = viewModel::switchCamera
                                    )
                                }
                            }
                            AnimatedContent(
                                targetState = state.activePanel == ActivePanel.ZOOM_DIAL,
                                modifier = Modifier.fillMaxWidth(),
                                transitionSpec = {
                                    (fadeIn(tween(150)) + scaleIn(
                                        initialScale = 0.88f,
                                        transformOrigin = TransformOrigin(0.5f, 1f),
                                        animationSpec = FloatingPanelMotion.OpenSpring
                                    )) togetherWith (fadeOut(
                                        tween(FloatingPanelMotion.CLOSE_DURATION_MS, easing = FloatingPanelMotion.CloseEasing)
                                    ) + scaleOut(
                                        targetScale = 0.88f,
                                        transformOrigin = TransformOrigin(0.5f, 1f),
                                        animationSpec = FloatingPanelMotion.CloseTween
                                    ))
                                },
                                label = "video_zoom_transition"
                            ) { dialOpen ->
                                if (dialOpen) {
                                    val mainFocalMm = remember(state.hardwareCaps.focalLengthMm, state.selectedRearLensIndex, state.hardwareCaps.rearLensOptions) {
                                        val activeMm = state.hardwareCaps.focalLengthMm.filter { it.isDigit() }.toIntOrNull() ?: 24
                                        val activeOpt = state.hardwareCaps.rearLensOptions.getOrNull(state.selectedRearLensIndex)
                                        if (activeOpt != null && (activeOpt.isUltraWide || activeOpt.isTelephoto) && activeOpt.zoomEquivalent > 0.1f) {
                                            (activeMm / activeOpt.zoomEquivalent).toInt().coerceIn(18, 35)
                                        } else activeMm
                                    }
                                    val uwFocalMm = remember(state.hardwareCaps.rearLensOptions, mainFocalMm) {
                                        state.hardwareCaps.rearLensOptions.firstOrNull { it.isUltraWide }
                                            ?.let { (mainFocalMm * it.zoomEquivalent).toInt().coerceAtLeast(12) }
                                    }
                                    // Flush to bottom viewfinder edge enclosing the shutter deck (matches screenshot)
                                    ZoomArcDialPanel(
                                        zoomRatio = displayZoomRatio,
                                        minZoom = effectiveZoomMin,
                                        maxZoom = effectiveZoomMax,
                                        backdropState = backdropState,
                                        onZoomChange = ::applyZoomFromUser,
                                        mainFocalMm = mainFocalMm,
                                        ultraWideFocalMm = uwFocalMm,
                                        onSwipeDownDismiss = viewModel::closePanel,
                                        bottomDeck = { videoShutterDeck() }
                                    )
                                } else {
                                    Column(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalAlignment = Alignment.CenterHorizontally
                                    ) {
                                        // Video mode EV slider overlay (triggered from top-left Flash + EV pill)
                                        androidx.compose.animation.AnimatedVisibility(
                                            visible = state.activePanel == ActivePanel.EV,
                                            enter = fadeIn(tween(150)) + scaleIn(
                                                initialScale = 0.84f,
                                                transformOrigin = TransformOrigin(0.5f, 1f),
                                                animationSpec = FloatingPanelMotion.OpenSpring
                                            ) + slideInVertically(
                                                animationSpec = spring(
                                                    dampingRatio = 0.78f,
                                                    stiffness = 360f
                                                )
                                            ) { it / 4 },
                                            exit = fadeOut(
                                                tween(FloatingPanelMotion.CLOSE_DURATION_MS, easing = FloatingPanelMotion.CloseEasing)
                                            ) + scaleOut(
                                                targetScale = 0.84f,
                                                transformOrigin = TransformOrigin(0.5f, 1f),
                                                animationSpec = FloatingPanelMotion.CloseTween
                                            ) + slideOutVertically(
                                                animationSpec = tween<IntOffset>(
                                                    durationMillis = FloatingPanelMotion.CLOSE_DURATION_MS,
                                                    easing = FloatingPanelMotion.CloseEasing
                                                )
                                            ) { it / 4 }
                                        ) {
                                            val minEv = state.hardwareCaps.evMinIndex * state.hardwareCaps.evStep
                                            val maxEv = state.hardwareCaps.evMaxIndex * state.hardwareCaps.evStep
                                            ExposureSliderPanel(
                                                evValue = state.evValue,
                                                minEv = minEv,
                                                maxEv = maxEv,
                                                backdropState = backdropState,
                                                onEvChange = viewModel::setEvValue,
                                                onReset = viewModel::resetEv,
                                                modifier = Modifier.padding(bottom = 10.dp)
                                            )
                                        }

                                        if (state.specialVideoEnabled && isVideo) {
                                            Box(modifier = Modifier.fillMaxWidth()) {
                                                SpecialVideoLensSwitcher(
                                                    activeLensZoom = state.specialVideoActiveLensZoom,
                                                    virtualTelephotoEnabled = specialTeleAvailable,
                                                    onSelectLensZoom = { zoom ->
                                                        val lens = when {
                                                            zoom < 0.9f -> SpecialVideoSessionEngine.ActiveLens.ULTRA_WIDE
                                                            zoom >= 2.5f -> SpecialVideoSessionEngine.ActiveLens.TELEPHOTO
                                                            else -> SpecialVideoSessionEngine.ActiveLens.MAIN
                                                        }
                                                        specialVideoEngine.setActiveLens(lens)
                                                        viewModel.setSpecialVideoActiveLensZoom(lens.zoomRatio)
                                                    },
                                                    modifier = Modifier.align(Alignment.Center),
                                                )
                                            }
                                        } else {
                                            if (
                                                state.topOffZoomEnabled &&
                                                !state.topOffImplicitFromPositionLock &&
                                                isVideo &&
                                                state.activePanel == ActivePanel.NONE
                                            ) {
                                                val customPresets = remember(state.settings.topOffCustomPresetsJson) {
                                                    TopOffPanPresetCodec.decode(state.settings.topOffCustomPresetsJson)
                                                }
                                                val allPresets = remember(customPresets) {
                                                    TopOffPanPreset.builtInPresets() + customPresets
                                                }
                                                TopOffZoomOverlay(
                                                    zoomFactor = state.topOffZoomFactor,
                                                    rollDegrees = state.topOffRollDegrees,
                                                    joystickSpeed = state.settings.topOffJoystickSpeed,
                                                    showLatency = state.settings.topOffShowLatency,
                                                    latencyMs = state.topOffPanLatencyMs,
                                                    presets = allPresets,
                                                    activePresetId = state.topOffActivePresetId,
                                                    onJoystickDragStateChanged = { dragging ->
                                                        onTopOffJoystickDragStateChanged(dragging)
                                                        if (dragging) {
                                                            val cur = viewModel.uiState.value
                                                            liveJoystickPanRef[0] = cur.topOffPanX
                                                            liveJoystickPanRef[1] = cur.topOffPanY
                                                            liveJoystickUiPushRef[0] = 0L
                                                        } else {
                                                            viewModel.setTopOffPan(
                                                                liveJoystickPanRef[0],
                                                                liveJoystickPanRef[1],
                                                                null,
                                                            )
                                                        }
                                                    },
                                                    onPanBy = { dx, dy ->
                                                        if (runningTopOffPreset != null || state.topOffPositionLockActive) {
                                                            runningTopOffPreset = null
                                                            topOffController.stop()
                                                            viewModel.setTopOffActivePresetId(null)
                                                            if (state.topOffPositionLockActive) {
                                                                cameraEngine.setPositionLock(false, latestTopOffZoomFactor)
                                                                viewModel.setTopOffPositionLockActive(false)
                                                            }
                                                        }
                                                        val nextX = (liveJoystickPanRef[0] + dx).coerceIn(-1f, 1f)
                                                        val nextY = (liveJoystickPanRef[1] + dy).coerceIn(-1f, 1f)
                                                        liveJoystickPanRef[0] = nextX
                                                        liveJoystickPanRef[1] = nextY
                                                        val z = latestTopOffZoomFactor.coerceIn(1f, 10f)
                                                        val requestedAtNs = System.nanoTime()
                                                        cameraEngine.updateTopOffZoom(
                                                            enabled = true,
                                                            zoomRatio = z,
                                                            panX = nextX,
                                                            panY = nextY,
                                                            rollDegrees = 0f,
                                                        )
                                                        val nowNs = System.nanoTime()
                                                        if (nowNs - liveJoystickUiPushRef[0] >= 33_000_000L) {
                                                            liveJoystickUiPushRef[0] = nowNs
                                                            val latency = ((nowNs - requestedAtNs) / 1_000_000f).coerceAtLeast(0.1f)
                                                            viewModel.setTopOffPan(nextX, nextY, latency)
                                                        }
                                                    },
                                                    onCenterReset = {
                                                        runningTopOffPreset = null
                                                        topOffController.stop()
                                                        liveJoystickPanRef[0] = 0f
                                                        liveJoystickPanRef[1] = 0f
                                                        viewModel.setTopOffActivePresetId(null)
                                                        if (state.topOffPositionLockActive) {
                                                            cameraEngine.setPositionLock(false, latestTopOffZoomFactor)
                                                            viewModel.setTopOffPositionLockActive(false)
                                                        }
                                                        viewModel.resetTopOffPan()
                                                        cameraEngine.updateTopOffZoom(
                                                            enabled = true,
                                                            zoomRatio = latestTopOffZoomFactor.coerceIn(1f, 10f),
                                                            panX = 0f,
                                                            panY = 0f,
                                                            rollDegrees = 0f,
                                                        )
                                                    },
                                                    onStartPreset = { preset ->
                                                        topOffController.stop()
                                                        if (preset.gyroMode != GyroPanMode.POSITION_LOCK && state.topOffPositionLockActive) {
                                                            cameraEngine.setPositionLock(false, latestTopOffZoomFactor)
                                                            viewModel.setTopOffActivePresetId(null)
                                                            viewModel.setTopOffPositionLockActive(false)
                                                        }
                                                        viewModel.setTopOffActivePresetId(preset.id)
                                                        runningTopOffPreset = preset
                                                    },
                                                    onStopPreset = {
                                                        runningTopOffPreset = null
                                                        topOffController.stop()
                                                        if (state.topOffPositionLockActive) {
                                                            cameraEngine.setPositionLock(false, latestTopOffZoomFactor)
                                                            viewModel.setTopOffPositionLockActive(false)
                                                        } else {
                                                            viewModel.setTopOffActivePresetId(null)
                                                        }
                                                    },
                                                    onDisableTopOff = {
                                                        runningTopOffPreset = null
                                                        topOffController.stop()
                                                        if (state.topOffPositionLockActive) {
                                                            cameraEngine.setPositionLock(false, latestTopOffZoomFactor)
                                                        }
                                                        onTopOffJoystickDragStateChanged(false)
                                                        viewModel.setTopOffZoomEnabled(false)
                                                    },
                                                    modifier = Modifier.padding(bottom = 8.dp)
                                                )
                                            }
                                            if (state.activeMoreSubMode == MoreSubMode.PORTRAIT_VIDEO) {
                                                PortraitBottomPreviewRow(
                                                    state = state,
                                                    onOpenFaceBeauty = { viewModel.togglePanel(ActivePanel.FACE_BEAUTY_PANEL) },
                                                    onOpenBokehPanel = { viewModel.togglePanel(ActivePanel.PORTRAIT_STYLE_PICKER) },
                                                    onSelectZoom = { zoom -> animateZoomStopTo(zoom) },
                                                    onSelectRearLens = { index, zoom -> selectRearLensWithTransition(index, zoom) },
                                                    onOpenZoomDial = { viewModel.openPanel(ActivePanel.ZOOM_DIAL) },
                                                    displayZoomRatio = zoomInputValue,
                                                    onDragZoomChange = ::applyZoomFromUser
                                                )
                                            } else {
                                                val showPositionLockShortcut = isVideo &&
                                                    !state.specialVideoEnabled &&
                                                    !state.isFrontCamera &&
                                                    state.activePanel == ActivePanel.NONE &&
                                                    (!state.topOffZoomEnabled || state.topOffPositionLockActive)
                                                Box(modifier = Modifier.fillMaxWidth()) {
                                                    ZoomSelectorRow(
                                                        zoomRatio = zoomInputValue,
                                                        minZoom = effectiveZoomMin,
                                                        maxZoom = effectiveZoomMax,
                                                        onSelectZoom = { zoom -> animateZoomStopTo(zoom) },
                                                        onOpenDial = { viewModel.openPanel(ActivePanel.ZOOM_DIAL) },
                                                        onDragZoomChange = ::applyZoomFromUser,
                                                        rearLensOptions = state.hardwareCaps.rearLensOptions,
                                                        selectedRearLensIndex = state.selectedRearLensIndex,
                                                        onSelectRearLens = { index, zoom -> selectRearLensWithTransition(index, zoom) },
                                                        modifier = Modifier.align(Alignment.Center)
                                                    )
                                                    if (showPositionLockShortcut) {
                                                        PositionLockShortcutButton(
                                                            active = state.topOffPositionLockActive,
                                                            enabled = !state.isNativeSurfaceVideoActive && !state.specialVideoFinalizing,
                                                            onClick = {
                                                                if (state.topOffPositionLockActive) {
                                                                    runningTopOffPreset = null
                                                                    topOffController.stop()
                                                                    cameraEngine.setPositionLock(false, latestTopOffZoomFactor)
                                                                    viewModel.setTopOffPositionLockActive(false)
                                                                } else {
                                                                    val cropZoom = if (state.topOffZoomEnabled && state.topOffZoomFactor >= 1.35f) {
                                                                        state.topOffZoomFactor
                                                                    } else {
                                                                        POSITION_LOCK_CROP_ZOOM
                                                                    }
                                                                    viewModel.setTopOffPositionLockActive(
                                                                        enabled = true,
                                                                        cropZoom = cropZoom,
                                                                    )
                                                                }
                                                            },
                                                            modifier = Modifier
                                                                .align(Alignment.CenterEnd)
                                                                .padding(end = 12.dp)
                                                        )
                                                    }
                                                }
                                            }
                                        }

                                        if (isProVideo) {
                                            androidx.compose.animation.AnimatedVisibility(
                                                visible = state.activePanel == ActivePanel.PRO_SLIDER,
                                                enter = fadeIn(tween(150)) + scaleIn(
                                                    initialScale = 0.84f,
                                                    transformOrigin = TransformOrigin(0.5f, 1f),
                                                    animationSpec = FloatingPanelMotion.OpenSpring
                                                ) + slideInVertically(
                                                    animationSpec = spring(
                                                        dampingRatio = 0.78f,
                                                        stiffness = 360f
                                                    )
                                                ) { it / 4 },
                                                exit = fadeOut(
                                                    tween(FloatingPanelMotion.CLOSE_DURATION_MS, easing = FloatingPanelMotion.CloseEasing)
                                                ) + scaleOut(
                                                    targetScale = 0.84f,
                                                    transformOrigin = TransformOrigin(0.5f, 1f),
                                                    animationSpec = FloatingPanelMotion.CloseTween
                                                ) + slideOutVertically(
                                                    animationSpec = tween<IntOffset>(
                                                        durationMillis = FloatingPanelMotion.CLOSE_DURATION_MS,
                                                        easing = FloatingPanelMotion.CloseEasing
                                                    )
                                                ) { it / 4 }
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
                                        videoShutterDeck()
                                        Spacer(modifier = Modifier.height(14.dp))
                                    }
                                }
                            }
                        } else if (!isOverlayChrome) {
                            // PHOTO / PRO / PORTRAIT bottom overlays inside 4:3 preview with bouncy expand transitions
                            AnimatedContent(
                                targetState = state.activePanel,
                                transitionSpec = {
                                    (fadeIn(tween(150)) + scaleIn(
                                        initialScale = 0.84f,
                                        transformOrigin = TransformOrigin(0.5f, 1f),
                                        animationSpec = FloatingPanelMotion.OpenSpring
                                    ) + slideInVertically(
                                        animationSpec = spring(
                                            dampingRatio = 0.78f,
                                            stiffness = 360f
                                        )
                                    ) { it / 4 }) togetherWith (fadeOut(
                                        tween(FloatingPanelMotion.CLOSE_DURATION_MS, easing = FloatingPanelMotion.CloseEasing)
                                    ) + scaleOut(
                                        targetScale = 0.84f,
                                        transformOrigin = TransformOrigin(0.5f, 1f),
                                        animationSpec = FloatingPanelMotion.CloseTween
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
                                        val mainFocalMm = remember(state.hardwareCaps.focalLengthMm, state.selectedRearLensIndex, state.hardwareCaps.rearLensOptions) {
                                            val activeMm = state.hardwareCaps.focalLengthMm.filter { it.isDigit() }.toIntOrNull() ?: 24
                                            val activeOpt = state.hardwareCaps.rearLensOptions.getOrNull(state.selectedRearLensIndex)
                                            if (activeOpt != null && (activeOpt.isUltraWide || activeOpt.isTelephoto) && activeOpt.zoomEquivalent > 0.1f) {
                                                (activeMm / activeOpt.zoomEquivalent).toInt().coerceIn(18, 35)
                                            } else activeMm
                                        }
                                        val uwFocalMm = remember(state.hardwareCaps.rearLensOptions, mainFocalMm) {
                                            state.hardwareCaps.rearLensOptions.firstOrNull { it.isUltraWide }
                                                ?.let { (mainFocalMm * it.zoomEquivalent).toInt().coerceAtLeast(12) }
                                        }
                                        ZoomArcDialPanel(
                                            zoomRatio = displayZoomRatio,
                                            minZoom = effectiveZoomMin,
                                            maxZoom = effectiveZoomMax,
                                            backdropState = backdropState,
                                            onZoomChange = ::applyZoomFromUser,
                                            mainFocalMm = mainFocalMm,
                                            ultraWideFocalMm = uwFocalMm,
                                            onSwipeDownDismiss = viewModel::closePanel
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
                                            onChangeAperture = viewModel::setProAperture,
                                            modifier = Modifier.padding(bottom = 6.dp)
                                        )
                                    }

                                    ActivePanel.NONE, ActivePanel.FLASH -> {
                                        when {
                                            state.isMasterMode -> {
                                                MasterBottomPreviewRow(
                                                    state = state,
                                                    onSelectControlMode = viewModel::setMasterControlMode,
                                                    onToggleAutoNight = viewModel::toggleMasterAutoNight,
                                                    onSelectZoom = { zoom -> animateZoomStopTo(zoom) },
                                                    onSelectRearLens = { index, zoom -> selectRearLensWithTransition(index, zoom) },
                                                    onOpenZoomDial = { viewModel.openPanel(ActivePanel.ZOOM_DIAL) },
                                                    onOpenStylePicker = { viewModel.togglePanel(ActivePanel.MASTER_STYLE_PICKER) },
                                                    displayZoomRatio = zoomInputValue,
                                                    onDragZoomChange = ::applyZoomFromUser
                                                )
                                            }
                                            state.primaryMode == PrimaryMode.PORTRAIT && state.activeMoreSubMode == null -> {
                                                PortraitBottomPreviewRow(
                                                    state = state,
                                                    onOpenFaceBeauty = { viewModel.togglePanel(ActivePanel.FACE_BEAUTY_PANEL) },
                                                    onOpenBokehPanel = { viewModel.togglePanel(ActivePanel.PORTRAIT_STYLE_PICKER) },
                                                    onSelectZoom = { zoom -> animateZoomStopTo(zoom) },
                                                    onSelectRearLens = { index, zoom -> selectRearLensWithTransition(index, zoom) },
                                                    onOpenZoomDial = { viewModel.openPanel(ActivePanel.ZOOM_DIAL) },
                                                    displayZoomRatio = zoomInputValue,
                                                    onDragZoomChange = ::applyZoomFromUser
                                                )
                                            }
                                            else -> {
                                                ZoomSelectorRow(
                                                    zoomRatio = zoomInputValue,
                                                    minZoom = effectiveZoomMin,
                                                    maxZoom = effectiveZoomMax,
                                                    onSelectZoom = { zoom -> animateZoomStopTo(zoom) },
                                                    onOpenDial = { viewModel.openPanel(ActivePanel.ZOOM_DIAL) },
                                        onDragZoomChange = ::applyZoomFromUser,
                                                    rearLensOptions = state.hardwareCaps.rearLensOptions,
                                                    selectedRearLensIndex = state.selectedRearLensIndex,
                                                    onSelectRearLens = { index, zoom -> selectRearLensWithTransition(index, zoom) },
                                                    bottomAligned = !isPro,
                                                    modifier = Modifier.padding(bottom = if (isPro) 2.dp else 0.dp)
                                                )
                                            }
                                        }
                                    }

                                    else -> Spacer(modifier = Modifier.height(1.dp))
                                }
                            }

                            if (state.isMasterMode && state.activeMasterControlMode == MasterControlMode.MANUAL) {
                                MasterManualStrip(
                                    state = state,
                                    sliderOpen = state.activePanel == ActivePanel.PRO_SLIDER,
                                    onSelectParam = viewModel::selectProParam,
                                    onResetAll = viewModel::resetAllProParams,
                                    modifier = Modifier.padding(bottom = 6.dp)
                                )
                            } else if (isPro && !state.isMasterMode) {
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

            // Mode Editor & floating glass sheets sharing exact reference open/close curves
            val bouncyEnter = fadeIn(tween(150)) +
                scaleIn(
                    initialScale = 0.84f,
                    transformOrigin = TransformOrigin(0.5f, 1f),
                    animationSpec = FloatingPanelMotion.OpenSpring
                ) +
                slideInVertically(
                    animationSpec = spring(
                        dampingRatio = 0.78f,
                        stiffness = 360f
                    )
                ) { it / 4 }
            val snappyExit = fadeOut(
                tween(FloatingPanelMotion.CLOSE_DURATION_MS, easing = FloatingPanelMotion.CloseEasing)
            ) +
                scaleOut(
                    targetScale = 0.84f,
                    transformOrigin = TransformOrigin(0.5f, 1f),
                    animationSpec = FloatingPanelMotion.CloseTween
                ) +
                slideOutVertically(
                    animationSpec = tween<IntOffset>(
                        durationMillis = FloatingPanelMotion.CLOSE_DURATION_MS,
                        easing = FloatingPanelMotion.CloseEasing
                    )
                ) { it / 4 }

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

            // PRO VIDEO LOG / O-Log frosted glass panel
            androidx.compose.animation.AnimatedVisibility(
                visible = state.activePanel == ActivePanel.LOG_PANEL && state.activeMoreSubMode == MoreSubMode.PRO_VIDEO,
                enter = bouncyEnter,
                exit = snappyExit,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 176.dp)
            ) {
                LogProfilePanel(
                    state = state,
                    backdropState = backdropState,
                    onSelectProfile = viewModel::setLogProfile,
                    onToggle10BitHevc = viewModel::toggle10BitHevc,
                    onDismiss = viewModel::closePanel
                )
            }

            // PRO VIDEO 3D LUT frosted glass panel
            androidx.compose.animation.AnimatedVisibility(
                visible = state.activePanel == ActivePanel.LUT_PANEL && state.activeMoreSubMode == MoreSubMode.PRO_VIDEO,
                enter = bouncyEnter,
                exit = snappyExit,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 176.dp)
            ) {
                LutPickerPanel(
                    state = state,
                    backdropState = backdropState,
                    onToggleEnabled = viewModel::toggleLutEnabled,
                    onSelectLut = viewModel::selectLut,
                    onIntensityChange = viewModel::setLutIntensity,
                    onToggleMonitoring = viewModel::toggleMonitoringLut,
                    onToggleBaked = viewModel::toggleBakedLut,
                    onImportCube = onImportCubeLut,
                    onDeleteCustom = viewModel::deleteCustomLut,
                    onDismiss = viewModel::closePanel
                )
            }

            // MASTER JPG / RAW (DNG) format picker
            androidx.compose.animation.AnimatedVisibility(
                visible = state.activePanel == ActivePanel.MASTER_FORMAT_PICKER && state.isMasterMode,
                enter = bouncyEnter,
                exit = snappyExit,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 12.dp)
            ) {
                MasterFormatPickerPanel(
                    selectedFormat = state.activeMasterFormat,
                    supportsRaw = state.hardwareCaps.supportsRawSensor,
                    backdropState = backdropState,
                    onSelectFormat = viewModel::setMasterFormat,
                    onDismiss = viewModel::closePanel
                )
            }

            // MASTER Rendering Style picker
            androidx.compose.animation.AnimatedVisibility(
                visible = state.activePanel == ActivePanel.MASTER_STYLE_PICKER && state.isMasterMode,
                enter = bouncyEnter,
                exit = snappyExit,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 74.dp)
            ) {
                MasterStylePickerPanel(
                    selectedStyleId = state.settings.masterStyleId,
                    backdropState = backdropState,
                    onSelectStyle = viewModel::selectMasterStyle,
                    onDismiss = viewModel::closePanel
                )
            }

            // PORTRAIT / PORTRAIT VIDEO Face Beauty panel
            androidx.compose.animation.AnimatedVisibility(
                visible = state.activePanel == ActivePanel.FACE_BEAUTY_PANEL && state.isPortraitActive,
                enter = bouncyEnter,
                exit = snappyExit,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = if (isVideo) 174.dp else 72.dp)
            ) {
                FaceBeautyPanel(
                    level = state.settings.portraitFaceBeautyLevel,
                    detectedFaceCount = state.trackedFaces.size,
                    backdropState = backdropState,
                    onLevelChange = viewModel::setPortraitFaceBeauty,
                    onDismiss = viewModel::closePanel
                )
            }

            // PORTRAIT / PORTRAIT VIDEO Aperture / Bokeh & Photo-Video switch panel
            androidx.compose.animation.AnimatedVisibility(
                visible = (state.activePanel == ActivePanel.PORTRAIT_STYLE_PICKER ||
                    state.activePanel == ActivePanel.PORTRAIT_BLUR_PICKER) && state.isPortraitActive,
                enter = bouncyEnter,
                exit = snappyExit,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = if (isVideo) 174.dp else 72.dp)
            ) {
                PortraitAperturePanel(
                    blurLevel = state.portraitBlurLevel,
                    isPortraitVideo = state.activeMoreSubMode == MoreSubMode.PORTRAIT_VIDEO,
                    backdropState = backdropState,
                    onBlurChange = viewModel::setPortraitBlurLevel,
                    onSwitchToPhoto = viewModel::switchPortraitToPhoto,
                    onSwitchToVideo = viewModel::switchPortraitToVideo,
                    onDismiss = viewModel::closePanel,
                    bokehStyle = state.activePortraitBokehStyle,
                    onBokehStyleChange = viewModel::setPortraitBokehStyle
                )
            }
        }

        // Keep ShutterDeck mounted so the 4:3 viewfinder NEVER jumps vertically when menus expand/collapse!
        if (!isOverlayChrome) {
            val shutterAlpha by animateFloatAsState(
                targetValue = if (isMoreSheet || isQuickOpen) 0f else 1f,
                animationSpec = tween(160),
                label = "shutter_deck_alpha"
            )
            Column(
                modifier = Modifier.graphicsLayer { alpha = shutterAlpha }
            ) {
                Spacer(modifier = Modifier.height(previewToShutterSpacer))
                when {
                    state.isMasterMode -> {
                        MasterShutterDeck(
                            onShutterClick = onShutterClick
                        )
                    }
                    state.primaryMode == PrimaryMode.PORTRAIT && state.activeMoreSubMode == null -> {
                        PortraitShutterDeck(
                            isVideoMode = false,
                            isRecording = false,
                            lastCapturedUri = state.lastCapturedUri,
                            onGalleryClick = onGalleryClick,
                            onShutterClick = onShutterClick,
                            onSwitchCamera = viewModel::switchCamera
                        )
                    }
                    else -> {
                        ShutterDeck(
                            state = state,
                            onGalleryClick = onGalleryClick,
                            onShutterClick = onShutterClick,
                            onSwitchCamera = viewModel::switchCamera
                        )
                    }
                }
                Spacer(modifier = Modifier.height(shutterToModeSpacer))
            }
        }

        // Bottom Mode Navigation Bar — swipe UP morphs the active mode pill into the Quick Settings menu!
        ModeSelectorRow(
            modes = state.primaryModeOrder,
            selectedMode = state.primaryMode,
            activeMoreSubMode = state.activeMoreSubMode,
            onSelectMode = viewModel::selectPrimaryMode,
            onEditModesClick = { viewModel.togglePanel(ActivePanel.MODE_EDITOR) },
            onExitSubMode = {
                cameraEngine.clearPanoramaFrames()
                viewModel.exitMoreSubMode()
            },
            onActiveModePillBounds = { activeModePillBounds = it },
            onSwipeUpOpenMenu = {
                viewModel.openQuickSettingsFrom(QuickMenuSource.MODE_SELECTOR)
            },
            onSwipeDownCloseMenu = {
                if (state.activePanel != ActivePanel.NONE) {
                    viewModel.closePanel()
                }
            }
        )
        Spacer(modifier = Modifier.height(bottomSpacer))
        }
    }

    // Transparent tap-outside scrim when Quick Settings or Video Quality morph overlay is open
    if (isQuickOpen || isVideoQualityOpen) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = viewModel::closePanel
                )
        )
    }

    // 1. Continuous pill-to-menu morph: MORE tab pill -> MoreModesPanel
    MorphingGlassOverlay(
        expanded = isMoreSheet,
        sourceRectInRoot = activeModePillBounds,
        backdropState = backdropState,
        containerOriginInRoot = containerOriginInRoot,
        targetAlignment = Alignment.BottomCenter,
        targetModifier = Modifier
            .fillMaxWidth()
            .padding(start = 10.dp, end = 10.dp, bottom = resolvedBottomPad + 48.dp),
        sourceCornerRadius = 18.dp,
        targetCornerRadius = 32.dp,
        topTint = Color(0x784E5156),
        midTint = Color(0xB4202227),
        bottomTint = Color(0xEE08080A),
        shadowElevation = 22.dp,
        modifier = Modifier.fillMaxSize(),
        expandedContent = {
            MoreModesPanelContent(onSelectSubMode = viewModel::selectMoreSubMode)
        }
    )

    // 2. Continuous pill-to-menu morph: ALWAYS emerges from bottom-center above active mode pill
    // (matches reference video even when tapped from the top-right 6-dot button).
    val quickSourceRect = activeModePillBounds
    MorphingGlassOverlay(
        expanded = isQuickOpen,
        sourceRectInRoot = quickSourceRect,
        backdropState = backdropState,
        containerOriginInRoot = containerOriginInRoot,
        targetAlignment = Alignment.BottomCenter,
        targetModifier = Modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, bottom = resolvedBottomPad + 50.dp),
        sourceCornerRadius = 20.dp,
        targetCornerRadius = 32.dp,
        topTint = Color(0x74494C52),
        midTint = Color(0xAC1E2025),
        bottomTint = Color(0xE60B0C0F),
        shadowElevation = 20.dp,
        modifier = Modifier.fillMaxSize(),
        collapsedContent = {
            if (state.quickMenuSource == QuickMenuSource.MODE_SELECTOR) {
                Text(
                    text = stringResource(state.primaryMode.labelRes),
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp,
                    color = AccentOrange,
                    maxLines = 1
                )
            }
        },
        expandedContent = {
            val specialSupportedInQuick = remember(state.isFrontCamera, state.hardwareCaps.rearLensOptions) {
                cameraEngine.resolveSpecialVideoPair(state.isFrontCamera) != null
            }
            QuickSettingsPanelContent(
                state = state,
                onAspectRatioClick = viewModel::cycleAspectRatio,
                onHdrToggle = viewModel::toggleHdrEnabled,
                onActionModeToggle = viewModel::toggleActionMode,
                onTimerClick = viewModel::cycleTimerOption,
                onShootingMethodsClick = viewModel::cycleShootingMethod,
                onStabilizationToggle = viewModel::toggleVideoStabilization,
                onGridCycle = viewModel::cycleCompositionGrid,
                onAudioToggle = viewModel::toggleRecordAudio,
                onRawToggle = viewModel::toggleSaveRawInPro,
                onPortraitBlurClick = viewModel::cyclePortraitBlurLevel,
                onNightFramesClick = viewModel::cycleNightBurstFrames,
                onNightTripodToggle = viewModel::toggleNightTripodMode,
                onSettingsClick = viewModel::openSettings,
                onSwipeDownDismiss = viewModel::closePanel,
                onLogClick = { viewModel.togglePanel(ActivePanel.LOG_PANEL) },
                onLutClick = { viewModel.togglePanel(ActivePanel.LUT_PANEL) },
                onHiResSrToggle = viewModel::toggleHiResMultiFrame,
                onFaceBeautyClick = { viewModel.togglePanel(ActivePanel.FACE_BEAUTY_PANEL) },
                onSwitchCamera = viewModel::switchCamera,
                inlinePickerResetKey = isQuickOpen to quickInlinePickerResetToken,
                onInlinePickerExpandedChanged = onQuickInlinePickerExpandedChanged,
                onSelectAspectRatio = { viewModel.setAspectRatio(it, closePanel = false) },
                onSelectTimer = { viewModel.setTimerOption(it, closePanel = false) },
                onSelectShootingMethod = { viewModel.setShootingMethod(it, closePanel = false) },
                onSelectNightFrames = { viewModel.setNightBurstFrames(it, closePanel = false) },
                onSelectPortraitBlur = viewModel::setPortraitBlurLevel,
                onVideoEditParamChange = viewModel::setVideoEditParam,
                onVideoEditResetParam = viewModel::resetVideoEditParam,
                onVideoEditResetAll = viewModel::resetAllVideoEdit,
                specialVideoSupported = specialSupportedInQuick,
                onToggleSpecialVideo = {
                    val enable = !state.specialVideoEnabled
                    if (enable && state.topOffZoomEnabled) {
                        runningTopOffPreset = null
                        topOffController.stop()
                        viewModel.setTopOffZoomEnabled(false)
                    }
                    viewModel.setSpecialVideoEnabled(enable)
                }
            )
        }
    )

    // 3. Continuous pill-to-menu morph: Video resolution pill ("1080·30") -> VideoQualityPanel
    MorphingGlassOverlay(
        expanded = isVideoQualityOpen,
        sourceRectInRoot = videoQualityPillBounds,
        backdropState = backdropState,
        containerOriginInRoot = containerOriginInRoot,
        targetAlignment = Alignment.TopCenter,
        targetModifier = Modifier
            .fillMaxWidth()
            .windowInsetsPadding(WindowInsets.statusBars)
            .padding(start = 14.dp, end = 14.dp, top = 12.dp),
        sourceCornerRadius = 20.dp,
        targetCornerRadius = 28.dp,
        topTint = Color(0x6E42464D),
        midTint = Color(0xA424282E),
        bottomTint = Color(0xC61A1C21),
        sourceTint = VideoGlassButtonBg,
        shadowElevation = 18.dp,
        modifier = Modifier.fillMaxSize(),
        collapsedContent = {
            val pillLabel = when {
                isProVideo -> {
                    val fmt = when (state.activeLogProfile) {
                        LogProfile.OFF -> stringResource(R.string.format_sdr)
                        LogProfile.O_LOG_SW -> "O-LOG"
                        LogProfile.PRO_LOG -> "LOG"
                    }
                    "${state.videoResolution.shortLabel}·${state.videoFrameRate.value}·$fmt"
                }
                state.isSlowMoActive -> {
                    val factor = (state.videoFrameRate.value / 30).coerceAtLeast(1)
                    "${state.videoResolution.shortLabel}·${state.videoFrameRate.value}·${factor}×"
                }
                state.isTimeLapseActive -> {
                    val interval = com.example.camera.TimeLapseScheduleMath.formatIntervalShort(state.timeLapseIntervalSec)
                    "${state.videoResolution.shortLabel}·$interval"
                }
                else -> "${state.videoResolution.shortLabel}·${state.videoFrameRate.value}"
            }
            Text(
                text = pillLabel,
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.Medium,
                fontSize = 14.sp,
                color = PrimaryWhite,
                maxLines = 1
            )
        },
        expandedContent = {
            val specialSupported = remember(state.isFrontCamera, state.hardwareCaps.rearLensOptions) {
                cameraEngine.resolveSpecialVideoPair(state.isFrontCamera) != null
            }
            VideoQualityPanelContent(
                resolution = state.videoResolution,
                frameRate = state.videoFrameRate,
                caps = state.hardwareCaps,
                onSelectResolution = viewModel::setVideoResolution,
                onSelectFrameRate = viewModel::setVideoFrameRate,
                isProVideo = isProVideo,
                isPortraitVideo = state.activeMoreSubMode == MoreSubMode.PORTRAIT_VIDEO,
                isSlowMo = state.isSlowMoActive,
                isTimeLapse = state.isTimeLapseActive,
                timeLapseIntervalSec = state.timeLapseIntervalSec,
                onSelectTimeLapseInterval = viewModel::setTimeLapseInterval,
                logProfile = state.activeLogProfile,
                onSelectLogProfile = viewModel::setLogProfile,
                specialVideoSupported = specialSupported,
                specialVideoEnabled = state.specialVideoEnabled,
                specialVideoVirtualTelephoto = state.settings.specialVideoVirtualTelephoto,
                onToggleSpecialVideo = { enabled ->
                    if (enabled && state.topOffZoomEnabled) {
                        topOffController.stop()
                        viewModel.setTopOffZoomEnabled(false)
                    }
                    viewModel.setSpecialVideoEnabled(enabled)
                },
                onToggleSpecialVideoVirtualTelephoto = viewModel::setSpecialVideoVirtualTelephoto,
                topOffZoomAvailable = !state.specialVideoEnabled,
                topOffZoomEnabled = state.topOffZoomEnabled,
                topOffZoomFactor = state.topOffZoomFactor,
                topOffJoystickSpeed = state.settings.topOffJoystickSpeed,
                topOffShowLatency = state.settings.topOffShowLatency,
                onToggleTopOffZoom = { enabled ->
                    if (!enabled) {
                        runningTopOffPreset = null
                        topOffController.stop()
                    }
                    viewModel.setTopOffZoomEnabled(enabled)
                },
                onTopOffZoomFactorChange = viewModel::setTopOffZoomFactor,
                onTopOffJoystickSpeedChange = viewModel::setTopOffJoystickSpeed,
                onToggleTopOffLatency = viewModel::toggleTopOffShowLatency,
                onSwipeUpDismiss = viewModel::closePanel
            )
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
private fun ModeEditorPanel(
    modes: List<PrimaryMode>,
    backdropState: LiveBackdropState,
    onMove: (Int, Int) -> Unit,
    onDone: () -> Unit
) {
    FrostedGlassPanel(
        shape = RoundedCornerShape(28.dp),
        backdropState = backdropState,
        topTint = Color(0x7C474A50),
        midTint = Color(0xB61D1F24),
        bottomTint = Color(0xEC0C0D10),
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
