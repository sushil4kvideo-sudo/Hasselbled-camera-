package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.UnfoldMore
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlin.math.roundToInt
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.example.R
import com.example.camera.AiZoomDiagnostics
import com.example.camera.AiZoomModelStatus
import com.example.camera.EisDiagnosticsSnapshot
import com.example.camera.TopOffPanPreset
import com.example.camera.TopOffPanPresetCodec
import com.example.camera.VideoEditParam
import com.example.camera.VideoEditParams
import com.example.data.CameraSettings
import com.example.data.CompositionGrid
import com.example.data.PhotoFormat
import com.example.data.PhotoOrientation
import com.example.data.SettingsTab
import com.example.data.VolumeAction
import com.example.ui.components.BackArrowIcon
import com.example.ui.components.CameraLensDiagnosticsDialog
import com.example.ui.components.TopOffPanPresetEditorDialog
import java.util.Locale
import com.example.ui.theme.AccentOrange
import com.example.ui.theme.DarkButtonBg
import com.example.ui.theme.InterFontFamily
import com.example.ui.theme.JakartaFontFamily
import com.example.ui.theme.MutedGrey
import com.example.ui.theme.PrimaryWhite
import com.example.ui.theme.PureBlack
import com.example.ui.theme.SettingsCardBg
import com.example.ui.theme.SettingsDividerColor
import com.example.ui.theme.SettingsSegmentedActive
import com.example.ui.theme.SettingsSegmentedTrack
import com.example.ui.theme.ToggleOffTrack

private enum class ActiveSettingsDialog {
    NONE,
    COMPOSITION_GRID,
    FORMATS,
    PRESERVE_SETTINGS,
    VOLUME_ACTION,
    PHOTO_ORIENTATION,
    LENS_DIAGNOSTICS,
    AI_ZOOM_DIAGNOSTICS,
    EIS_DIAGNOSTICS,
    TOP_OFF_PRESET_EDITOR
}

/**
 * Exact 1:1 recreation of Screenshot 1:
 * Pure black Settings screen with circular back button, segmented pill (General | Photo),
 * grouped #141416 cards with hairline dividers, orange ON toggles, and dark option dialogs.
 */
@Composable
fun SettingsScreen(
    settings: CameraSettings,
    activeTab: SettingsTab,
    onTabSelected: (SettingsTab) -> Unit,
    onUpdateSettings: ((CameraSettings) -> CameraSettings) -> Unit,
    onCommitUiScale: (Int) -> Unit = { percent -> onUpdateSettings { it.copy(uiScalePercent = percent) } },
    onResetDefaults: () -> Unit,
    onBack: () -> Unit,
    lensDiagnosticReport: String? = null,
    learnedAiExposureCount: Int = 0,
    onClearLearnedAiExposures: () -> Unit = {},
    aiZoomDiagnostics: AiZoomDiagnostics = AiZoomDiagnostics(),
    eisDiagnostics: EisDiagnosticsSnapshot = EisDiagnosticsSnapshot(),
    onWarmUpAiZoom: () -> Unit = {},
    videoEdit: VideoEditParams = VideoEditParams.NEUTRAL,
    onVideoEditParamChange: (VideoEditParam, Float) -> Unit = { _, _ -> },
    topOffPanLatencyMs: Float = 0f,
    onSaveTopOffPanPreset: (TopOffPanPreset) -> Unit = {},
    onDeleteTopOffPanPreset: (String) -> Unit = {},
    modifier: Modifier = Modifier
) {
    BackHandler(onBack = onBack)
    var activeDialog by remember { mutableStateOf(ActiveSettingsDialog.NONE) }
    var pendingEditPresetId by remember { mutableStateOf<String?>(null) }
    val backCd = stringResource(R.string.cd_back)

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(PureBlack)
            .windowInsetsPadding(WindowInsets.statusBars)
            .navigationBarsPadding()
            .testTag("settings_screen")
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 600.dp)
                .align(Alignment.TopCenter)
        ) {
            // Top bar: Circular back button + "Settings" title (Screenshot 1)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(64.dp)
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onBack
                        )
                        .semantics { contentDescription = backCd }
                        .testTag("settings_back_button"),
                    contentAlignment = Alignment.CenterStart
                ) {
                    Box(
                        modifier = Modifier
                            .size(42.dp)
                            .clip(CircleShape)
                            .background(DarkButtonBg),
                        contentAlignment = Alignment.Center
                    ) {
                        BackArrowIcon(color = PrimaryWhite, size = 20.dp)
                    }
                }
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = stringResource(R.string.settings_title),
                    fontFamily = JakartaFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 21.sp,
                    color = PrimaryWhite
                )
            }

            Spacer(modifier = Modifier.height(6.dp))

            // Segmented Pill Tabs: General | Photo (Screenshot 1)
            SettingsSegmentedTabs(
                activeTab = activeTab,
                onTabSelected = onTabSelected,
                modifier = Modifier.padding(horizontal = 16.dp)
            )

            Spacer(modifier = Modifier.height(14.dp))

            // Scrollable grouped cards
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp)
            ) {
                if (activeTab == SettingsTab.GENERAL) {
                    SettingsSectionHeader(stringResource(R.string.settings_section_general))
                    SettingsGroupCard {
                        SettingsUiSizeRow(
                            uiScalePercent = settings.uiScalePercent,
                            onCommitScale = onCommitUiScale
                        )
                        SettingsDivider()
                        SettingsRowValue(
                            title = stringResource(R.string.settings_watermark),
                            value = if (settings.watermarkEnabled) "On" else "Off",
                            onClick = { onUpdateSettings { it.copy(watermarkEnabled = !it.watermarkEnabled) } },
                            testTag = "setting_watermark"
                        )
                        SettingsDivider()
                        SettingsRowValue(
                            title = stringResource(R.string.settings_composition),
                            value = if (settings.compositionGrid == CompositionGrid.OFF) "" else settings.compositionGrid.label,
                            onClick = { activeDialog = ActiveSettingsDialog.COMPOSITION_GRID },
                            testTag = "setting_composition"
                        )
                        SettingsDivider()
                        SettingsRowToggle(
                            title = stringResource(R.string.settings_shutter_sound),
                            checked = settings.shutterSound,
                            onCheckedChange = { v -> onUpdateSettings { it.copy(shutterSound = v) } },
                            testTag = "setting_shutter_sound"
                        )
                        SettingsDivider()
                        SettingsRowToggle(
                            title = stringResource(R.string.settings_mirror_selfie),
                            checked = settings.mirrorSelfie,
                            onCheckedChange = { v -> onUpdateSettings { it.copy(mirrorSelfie = v) } },
                            testTag = "setting_mirror_selfie"
                        )
                        SettingsDivider()
                        SettingsRowToggle(
                            title = stringResource(R.string.settings_location_tags),
                            checked = settings.locationTags,
                            onCheckedChange = { v -> onUpdateSettings { it.copy(locationTags = v) } },
                            testTag = "setting_location_tags"
                        )
                        SettingsDivider()
                        SettingsRowValue(
                            title = stringResource(R.string.settings_formats),
                            value = if (settings.photoFormat == PhotoFormat.JPEG) "" else "HEIF",
                            onClick = { activeDialog = ActiveSettingsDialog.FORMATS },
                            testTag = "setting_formats"
                        )
                        SettingsDivider()
                        SettingsRowValue(
                            title = stringResource(R.string.settings_preserve_settings),
                            value = "",
                            onClick = { activeDialog = ActiveSettingsDialog.PRESERVE_SETTINGS },
                            testTag = "setting_preserve_settings"
                        )
                    }

                    Spacer(modifier = Modifier.height(22.dp))
                    SettingsSectionHeader(stringResource(R.string.settings_section_handy))
                    SettingsGroupCard {
                        SettingsRowValue(
                            title = stringResource(R.string.settings_volume_action),
                            value = settings.volumeButtonAction.label,
                            isDropdown = true,
                            onClick = { activeDialog = ActiveSettingsDialog.VOLUME_ACTION },
                            testTag = "setting_volume_action"
                        )
                        SettingsDivider()
                        SettingsRowValue(
                            title = stringResource(R.string.settings_photo_orientation),
                            value = settings.photoOrientation.label,
                            onClick = { activeDialog = ActiveSettingsDialog.PHOTO_ORIENTATION },
                            testTag = "setting_photo_orientation"
                        )
                        SettingsDivider()
                        SettingsRowToggle(
                            title = stringResource(R.string.settings_quick_launch),
                            subtitle = stringResource(R.string.settings_quick_launch_desc),
                            checked = settings.quickLaunch,
                            onCheckedChange = { v -> onUpdateSettings { it.copy(quickLaunch = v) } },
                            testTag = "setting_quick_launch"
                        )
                    }

                    Spacer(modifier = Modifier.height(22.dp))
                    SettingsSectionHeader("Diagnostics")
                    SettingsGroupCard {
                        SettingsRowValue(
                            title = "Lens diagnostics",
                            value = if (lensDiagnosticReport.isNullOrBlank()) "No report yet" else "View report",
                            onClick = { activeDialog = ActiveSettingsDialog.LENS_DIAGNOSTICS },
                            testTag = "setting_lens_diagnostics"
                        )
                    }
                } else {
                    SettingsSectionHeader(stringResource(R.string.settings_section_photo))
                    SettingsGroupCard {
                        SettingsRowToggle(
                            title = "Auto HDR",
                            subtitle = "Balance highlights and shadows automatically",
                            checked = settings.hdrEnabled,
                            onCheckedChange = { v -> onUpdateSettings { it.copy(hdrEnabled = v) } },
                            testTag = "setting_hdr"
                        )
                        SettingsDivider()
                        SettingsRowToggle(
                            title = "Touch to capture",
                            subtitle = "Tap anywhere on the viewfinder to shoot",
                            checked = settings.touchToCapture,
                            onCheckedChange = { v -> onUpdateSettings { it.copy(touchToCapture = v) } },
                            testTag = "setting_touch_capture"
                        )
                        SettingsDivider()
                        SettingsRowToggle(
                            title = "Save RAW in PRO mode",
                            subtitle = "Requires sensor RAW support",
                            checked = settings.saveRawInPro,
                            onCheckedChange = { v -> onUpdateSettings { it.copy(saveRawInPro = v) } },
                            testTag = "setting_save_raw"
                        )
                    }

                    Spacer(modifier = Modifier.height(22.dp))
                    SettingsSectionHeader(stringResource(R.string.settings_section_video))
                    SettingsGroupCard {
                        SettingsRowToggle(
                            title = "Video stabilization",
                            checked = settings.videoStabilization,
                            onCheckedChange = { v -> onUpdateSettings { it.copy(videoStabilization = v) } },
                            testTag = "setting_video_stab"
                        )
                        SettingsDivider()
                        SettingsRowToggle(
                            title = "Record audio",
                            checked = settings.recordAudio,
                            onCheckedChange = { v -> onUpdateSettings { it.copy(recordAudio = v) } },
                            testTag = "setting_record_audio"
                        )
                        SettingsDivider()
                        SettingsRowToggle(
                            title = "Haptic dial feedback",
                            checked = settings.hapticFeedback,
                            onCheckedChange = { v -> onUpdateSettings { it.copy(hapticFeedback = v) } },
                            testTag = "setting_haptics"
                        )
                        SettingsDivider()
                        SettingsRowToggle(
                            title = "Instant lens switching",
                            subtitle = "Keep the main and ultra-wide cameras ready in Photo and Video when supported.",
                            checked = settings.instantLensSwitchEnabled,
                            onCheckedChange = { v ->
                                onUpdateSettings { it.copy(instantLensSwitchEnabled = v) }
                            },
                            testTag = "setting_instant_lens_switch"
                        )
                        SettingsDivider()
                        SettingsVideoLevelRow(
                            title = stringResource(R.string.settings_video_sharpness),
                            subtitle = stringResource(R.string.settings_video_sharpness_desc),
                            value = videoEdit.sharpness,
                            onValueChange = { value ->
                                onVideoEditParamChange(VideoEditParam.SHARPNESS, value)
                            },
                            rowTestTag = "setting_video_sharpness",
                            sliderTestTag = "setting_video_sharpness_slider",
                            valueTestTag = "setting_video_sharpness_value",
                            resetTestTag = "setting_video_sharpness_reset"
                        )
                        SettingsDivider()
                        SettingsVideoLevelRow(
                            title = stringResource(R.string.settings_video_noise_reduction),
                            subtitle = stringResource(R.string.settings_video_noise_reduction_desc),
                            value = videoEdit.noiseReduction,
                            onValueChange = { value ->
                                onVideoEditParamChange(VideoEditParam.NOISE_REDUCTION, value)
                            },
                            rowTestTag = "setting_video_noise_reduction",
                            sliderTestTag = "setting_video_noise_reduction_slider",
                            valueTestTag = "setting_video_noise_reduction_value",
                            resetTestTag = "setting_video_noise_reduction_reset"
                        )
                        SettingsDivider()
                        SettingsRowValue(
                            title = "EIS+ diagnostics",
                            value = eisDiagnostics.toCompactStatus(),
                            onClick = { activeDialog = ActiveSettingsDialog.EIS_DIAGNOSTICS },
                            testTag = "setting_eis_diagnostics"
                        )
                    }

                    Spacer(modifier = Modifier.height(22.dp))
                    SettingsSectionHeader("Top-Off Zoom & Pan Presets")
                    val customTopOffPresets = remember(settings.topOffCustomPresetsJson) {
                        TopOffPanPresetCodec.decode(settings.topOffCustomPresetsJson)
                    }
                    SettingsGroupCard {
                        SettingsTopOffSpeedRow(
                            speed = settings.topOffJoystickSpeed,
                            onCommitSpeed = { value ->
                                val safe = value.coerceIn(0.25f, 4f)
                                onUpdateSettings { it.copy(topOffJoystickSpeed = safe) }
                            },
                        )
                        SettingsDivider()
                        SettingsRowToggle(
                            title = "Show control latency",
                            subtitle = "Display live input-to-camera processing time on the joystick",
                            checked = settings.topOffShowLatency,
                            onCheckedChange = { v -> onUpdateSettings { it.copy(topOffShowLatency = v) } },
                            testTag = "setting_top_off_show_latency",
                        )
                        SettingsDivider()
                        SettingsRowValue(
                            title = "Custom pan presets",
                            value = when (customTopOffPresets.size) {
                                0 -> "Create"
                                1 -> "1 saved"
                                else -> "${customTopOffPresets.size} saved"
                            },
                            onClick = {
                                pendingEditPresetId = null
                                activeDialog = ActiveSettingsDialog.TOP_OFF_PRESET_EDITOR
                            },
                            testTag = "setting_top_off_custom_presets",
                        )
                        if (customTopOffPresets.isNotEmpty()) {
                            SettingsDivider()
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 18.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                customTopOffPresets.forEach { preset ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                                            Text(
                                                text = preset.name,
                                                fontFamily = InterFontFamily,
                                                fontWeight = FontWeight.Medium,
                                                fontSize = 14.sp,
                                                color = PrimaryWhite,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                text = "${preset.points.size} points · ${preset.segmentDurationMs} ms / segment",
                                                fontFamily = InterFontFamily,
                                                fontSize = 12.sp,
                                                color = MutedGrey,
                                            )
                                        }
                                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                            Box(
                                                modifier = Modifier
                                                    .minimumInteractiveComponentSize()
                                                    .clip(CircleShape)
                                                    .background(Color(0xFF242428))
                                                    .clickable {
                                                        pendingEditPresetId = preset.id
                                                        activeDialog = ActiveSettingsDialog.TOP_OFF_PRESET_EDITOR
                                                    }
                                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Text("Edit", fontFamily = InterFontFamily, fontSize = 12.sp, color = AccentOrange)
                                            }
                                            Box(
                                                modifier = Modifier
                                                    .minimumInteractiveComponentSize()
                                                    .clip(CircleShape)
                                                    .background(Color(0xFF242428))
                                                    .clickable { onDeleteTopOffPanPreset(preset.id) }
                                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Text("Delete", fontFamily = InterFontFamily, fontSize = 12.sp, color = Color(0xFFFF7A7A))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(22.dp))
                SettingsSectionHeader(stringResource(R.string.settings_section_ai_processing))
                SettingsGroupCard {
                    SettingsRowToggle(
                        title = stringResource(R.string.settings_ai_zoom_enhance),
                        subtitle = stringResource(R.string.settings_ai_zoom_enhance_desc),
                        checked = settings.aiZoomEnhanceEnabled,
                        onCheckedChange = { v ->
                            onUpdateSettings { it.copy(aiZoomEnhanceEnabled = v) }
                            if (v) onWarmUpAiZoom()
                        },
                        testTag = "setting_ai_zoom_enhance"
                    )
                    SettingsDivider()
                    val statusText = when (aiZoomDiagnostics.modelStatus) {
                        AiZoomModelStatus.READY -> "Ready"
                        AiZoomModelStatus.LOADING -> "Loading…"
                        AiZoomModelStatus.UNAVAILABLE -> "Unavailable"
                        AiZoomModelStatus.UNINITIALIZED -> "Not loaded"
                    }
                    val gpuSummary = when {
                        aiZoomDiagnostics.modelStatus == AiZoomModelStatus.READY && aiZoomDiagnostics.isGpuAccelerated ->
                            aiZoomDiagnostics.acceleratorLabel
                        aiZoomDiagnostics.modelStatus == AiZoomModelStatus.READY ->
                            "${aiZoomDiagnostics.acceleratorLabel} (CPU)"
                        aiZoomDiagnostics.vulkanSupported ->
                            "Vulkan ${aiZoomDiagnostics.vulkanVersionLabel} · Standby"
                        else -> "Standby"
                    }
                    SettingsRowValue(
                        title = "Model status",
                        value = statusText,
                        onClick = { activeDialog = ActiveSettingsDialog.AI_ZOOM_DIAGNOSTICS },
                        testTag = "setting_ai_zoom_status"
                    )
                    SettingsDivider()
                    SettingsRowValue(
                        title = "GPU acceleration",
                        value = gpuSummary,
                        onClick = { activeDialog = ActiveSettingsDialog.AI_ZOOM_DIAGNOSTICS },
                        testTag = "setting_ai_zoom_gpu"
                    )
                    SettingsDivider()
                    SettingsRowValue(
                        title = "Processing diagnostics",
                        value = if (aiZoomDiagnostics.lastOutputWidth > 0) {
                            "${aiZoomDiagnostics.lastOutputWidth}×${aiZoomDiagnostics.lastOutputHeight}"
                        } else "View",
                        onClick = { activeDialog = ActiveSettingsDialog.AI_ZOOM_DIAGNOSTICS },
                        testTag = "setting_ai_zoom_diagnostics"
                    )
                }

                Spacer(modifier = Modifier.height(22.dp))
                SettingsSectionHeader(stringResource(R.string.settings_section_experimental))
                SettingsGroupCard {
                    SettingsRowToggle(
                        title = stringResource(R.string.settings_ai_auto_exposure),
                        subtitle = stringResource(R.string.settings_ai_auto_exposure_desc),
                        checked = settings.aiAutoExposureEnabled,
                        onCheckedChange = { v -> onUpdateSettings { it.copy(aiAutoExposureEnabled = v) } },
                        testTag = "setting_ai_auto_exposure"
                    )
                    if (settings.aiAutoExposureEnabled || learnedAiExposureCount > 0) {
                        SettingsDivider()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = learnedAiExposureCount > 0) { onClearLearnedAiExposures() }
                                .padding(horizontal = 18.dp, vertical = 14.dp)
                                .testTag("setting_ai_ae_learned_row"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                                Text(
                                    text = stringResource(R.string.settings_ai_ae_clear_learned),
                                    fontFamily = InterFontFamily,
                                    fontWeight = FontWeight.Normal,
                                    fontSize = 15.sp,
                                    color = if (learnedAiExposureCount > 0) PrimaryWhite else MutedGrey
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = if (learnedAiExposureCount == 0) {
                                        "No saved lighting preferences yet"
                                    } else if (learnedAiExposureCount == 1) {
                                        "1 saved lighting preference stored on device"
                                    } else {
                                        "$learnedAiExposureCount saved lighting preferences stored on device"
                                    },
                                    fontFamily = InterFontFamily,
                                    fontSize = 12.5.sp,
                                    color = MutedGrey
                                )
                            }
                            if (learnedAiExposureCount > 0) {
                                Text(
                                    text = "Clear",
                                    fontFamily = InterFontFamily,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 14.sp,
                                    color = AccentOrange,
                                    modifier = Modifier.testTag("setting_ai_ae_clear_button")
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(22.dp))
                SettingsGroupCard {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onResetDefaults)
                            .padding(horizontal = 18.dp, vertical = 16.dp)
                            .testTag("setting_restore_defaults"),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.settings_reset_defaults),
                            fontFamily = InterFontFamily,
                            fontWeight = FontWeight.Medium,
                            fontSize = 15.sp,
                            color = AccentOrange
                        )
                    }
                }
                Spacer(modifier = Modifier.height(28.dp))
            }
        }
    }

    // Sleek dark option selection dialogs matching reference styling
    when (activeDialog) {
        ActiveSettingsDialog.COMPOSITION_GRID -> {
            SettingsOptionDialog(
                title = stringResource(R.string.settings_composition),
                options = CompositionGrid.entries.map { it.label to (it == settings.compositionGrid) },
                onSelect = { idx ->
                    onUpdateSettings { it.copy(compositionGrid = CompositionGrid.entries[idx]) }
                    activeDialog = ActiveSettingsDialog.NONE
                },
                onDismiss = { activeDialog = ActiveSettingsDialog.NONE }
            )
        }
        ActiveSettingsDialog.FORMATS -> {
            SettingsOptionDialog(
                title = stringResource(R.string.settings_formats),
                options = PhotoFormat.entries.map { it.label to (it == settings.photoFormat) },
                onSelect = { idx ->
                    onUpdateSettings { it.copy(photoFormat = PhotoFormat.entries[idx]) }
                    activeDialog = ActiveSettingsDialog.NONE
                },
                onDismiss = { activeDialog = ActiveSettingsDialog.NONE }
            )
        }
        ActiveSettingsDialog.PRESERVE_SETTINGS -> {
            SettingsOptionDialog(
                title = stringResource(R.string.settings_preserve_settings),
                options = listOf(
                    "Remember last camera mode" to settings.preserveSettings,
                    "Reset to Photo on launch" to !settings.preserveSettings
                ),
                onSelect = { idx ->
                    onUpdateSettings { it.copy(preserveSettings = (idx == 0)) }
                    activeDialog = ActiveSettingsDialog.NONE
                },
                onDismiss = { activeDialog = ActiveSettingsDialog.NONE }
            )
        }
        ActiveSettingsDialog.VOLUME_ACTION -> {
            SettingsOptionDialog(
                title = stringResource(R.string.settings_volume_action),
                options = VolumeAction.entries.map { it.label to (it == settings.volumeButtonAction) },
                onSelect = { idx ->
                    onUpdateSettings { it.copy(volumeButtonAction = VolumeAction.entries[idx]) }
                    activeDialog = ActiveSettingsDialog.NONE
                },
                onDismiss = { activeDialog = ActiveSettingsDialog.NONE }
            )
        }
        ActiveSettingsDialog.PHOTO_ORIENTATION -> {
            SettingsOptionDialog(
                title = stringResource(R.string.settings_photo_orientation),
                options = PhotoOrientation.entries.map { it.label to (it == settings.photoOrientation) },
                onSelect = { idx ->
                    onUpdateSettings { it.copy(photoOrientation = PhotoOrientation.entries[idx]) }
                    activeDialog = ActiveSettingsDialog.NONE
                },
                onDismiss = { activeDialog = ActiveSettingsDialog.NONE }
            )
        }
        ActiveSettingsDialog.LENS_DIAGNOSTICS -> {
            CameraLensDiagnosticsDialog(
                report = lensDiagnosticReport?.takeIf { it.isNotBlank() }
                    ?: "No lens diagnostic report has been captured yet. The latest Camera2 lens-switch report will appear here after a diagnostic event.",
                onDismiss = { activeDialog = ActiveSettingsDialog.NONE }
            )
        }
        ActiveSettingsDialog.AI_ZOOM_DIAGNOSTICS -> {
            AiZoomDiagnosticsDialog(
                report = aiZoomDiagnostics.toDetailedReport(),
                onDismiss = { activeDialog = ActiveSettingsDialog.NONE }
            )
        }
        ActiveSettingsDialog.EIS_DIAGNOSTICS -> {
            EisDiagnosticsDialog(
                report = eisDiagnostics.toDetailedReport(),
                onDismiss = { activeDialog = ActiveSettingsDialog.NONE }
            )
        }
        ActiveSettingsDialog.TOP_OFF_PRESET_EDITOR -> {
            val savedPresets = remember(settings.topOffCustomPresetsJson) {
                TopOffPanPresetCodec.decode(settings.topOffCustomPresetsJson)
            }
            TopOffPanPresetEditorDialog(
                joystickSpeed = settings.topOffJoystickSpeed,
                showLatency = settings.topOffShowLatency,
                latencyMs = topOffPanLatencyMs,
                savedPresets = savedPresets,
                onJoystickSpeedChange = { speed ->
                    val safe = speed.coerceIn(0.25f, 4f)
                    onUpdateSettings { it.copy(topOffJoystickSpeed = safe) }
                },
                onShowLatencyChange = { show ->
                    onUpdateSettings { it.copy(topOffShowLatency = show) }
                },
                onSavePreset = onSaveTopOffPanPreset,
                onDeletePreset = onDeleteTopOffPanPreset,
                initialEditingPresetId = pendingEditPresetId,
                onDismiss = {
                    pendingEditPresetId = null
                    activeDialog = ActiveSettingsDialog.NONE
                },
            )
        }
        ActiveSettingsDialog.NONE -> Unit
    }
}

@Composable
private fun SettingsSegmentedTabs(
    activeTab: SettingsTab,
    onTabSelected: (SettingsTab) -> Unit,
    modifier: Modifier = Modifier
) {
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(44.dp)
            .clip(CircleShape)
            .background(SettingsSegmentedTrack)
            .padding(3.dp)
    ) {
        val halfWidth = maxWidth / 2f
        val offsetX by animateDpAsState(
            targetValue = if (activeTab == SettingsTab.GENERAL) 0.dp else halfWidth,
            animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
            label = "settings_tab_pill_offset"
        )

        Box(
            modifier = Modifier
                .offset(x = offsetX)
                .width(halfWidth)
                .fillMaxHeight()
                .clip(CircleShape)
                .background(SettingsSegmentedActive)
        )

        Row(modifier = Modifier.fillMaxSize()) {
            SettingsTabItem(
                label = stringResource(R.string.settings_tab_general),
                selected = activeTab == SettingsTab.GENERAL,
                onClick = { onTabSelected(SettingsTab.GENERAL) },
                modifier = Modifier.weight(1f),
                testTag = "settings_tab_general"
            )
            SettingsTabItem(
                label = stringResource(R.string.settings_tab_photo),
                selected = activeTab == SettingsTab.PHOTO,
                onClick = { onTabSelected(SettingsTab.PHOTO) },
                modifier = Modifier.weight(1f),
                testTag = "settings_tab_photo"
            )
        }
    }
}

@Composable
private fun SettingsTabItem(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    testTag: String,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .fillMaxHeight()
            .clip(CircleShape)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            )
            .testTag(testTag),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            fontFamily = InterFontFamily,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            fontSize = 15.sp,
            color = if (selected) PrimaryWhite else Color(0xCCFFFFFF)
        )
    }
}

@Composable
private fun SettingsSectionHeader(title: String) {
    Text(
        text = title,
        fontFamily = InterFontFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 13.sp,
        color = MutedGrey,
        modifier = Modifier.padding(start = 18.dp, bottom = 10.dp, top = 4.dp)
    )
}

@Composable
private fun SettingsGroupCard(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(SettingsCardBg)
    ) {
        content()
    }
}

@Composable
private fun SettingsDivider() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp)
            .height(0.6.dp)
            .background(SettingsDividerColor)
    )
}

@Composable
private fun SettingsRowValue(
    title: String,
    value: String,
    onClick: () -> Unit,
    testTag: String,
    isDropdown: Boolean = false
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 17.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = title,
            fontFamily = InterFontFamily,
            fontWeight = FontWeight.Normal,
            fontSize = 16.sp,
            color = PrimaryWhite,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (value.isNotEmpty()) {
                Text(
                    text = value,
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.Normal,
                    fontSize = 14.sp,
                    color = MutedGrey
                )
            }
            Icon(
                imageVector = if (isDropdown) Icons.Rounded.UnfoldMore else Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = null,
                tint = MutedGrey,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

@Composable
private fun SettingsRowToggle(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String,
    subtitle: String? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(horizontal = 18.dp, vertical = if (subtitle != null) 14.dp else 13.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 16.dp)
        ) {
            Text(
                text = title,
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.Normal,
                fontSize = 16.sp,
                color = PrimaryWhite
            )
            if (subtitle != null) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = subtitle,
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.Normal,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    color = MutedGrey,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        ReferenceOrangeSwitch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun SettingsUiSizeRow(
    uiScalePercent: Int,
    onCommitScale: (Int) -> Unit
) {
    var draftValue by remember { mutableFloatStateOf(uiScalePercent.toFloat()) }
    LaunchedEffect(uiScalePercent) {
        draftValue = uiScalePercent.toFloat()
    }
    val displayPercent = draftValue.roundToInt().coerceIn(50, 150)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp, vertical = 14.dp)
            .testTag("setting_ui_size")
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                Text(
                    text = stringResource(R.string.settings_ui_size),
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.Normal,
                    fontSize = 16.sp,
                    color = PrimaryWhite
                )
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = stringResource(R.string.settings_ui_size_desc),
                    fontFamily = InterFontFamily,
                    fontSize = 12.5.sp,
                    lineHeight = 16.sp,
                    color = MutedGrey
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (displayPercent != 100) {
                    Text(
                        text = "Reset",
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.Medium,
                        fontSize = 12.sp,
                        color = MutedGrey,
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(Color(0xFF242428))
                            .clickable {
                                draftValue = 100f
                                onCommitScale(100)
                            }
                            .padding(horizontal = 10.dp, vertical = 5.dp)
                            .testTag("setting_ui_size_reset")
                    )
                }
                Text(
                    text = "$displayPercent%",
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 15.sp,
                    color = if (displayPercent != 100) AccentOrange else PrimaryWhite,
                    modifier = Modifier.testTag("setting_ui_size_value")
                )
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        Slider(
            value = draftValue,
            onValueChange = { draftValue = it.coerceIn(50f, 150f) },
            onValueChangeFinished = {
                val finalPercent = draftValue.roundToInt().coerceIn(50, 150)
                draftValue = finalPercent.toFloat()
                onCommitScale(finalPercent)
            },
            valueRange = 50f..150f,
            colors = SliderDefaults.colors(
                thumbColor = PrimaryWhite,
                activeTrackColor = AccentOrange,
                inactiveTrackColor = ToggleOffTrack
            ),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("setting_ui_size_slider")
        )
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("50%", fontFamily = InterFontFamily, fontSize = 11.sp, color = MutedGrey)
            Text(
                text = "100% (Default)",
                fontFamily = InterFontFamily,
                fontSize = 11.sp,
                color = if (displayPercent == 100) AccentOrange else MutedGrey,
                modifier = Modifier.clickable {
                    draftValue = 100f
                    onCommitScale(100)
                }
            )
            Text("150%", fontFamily = InterFontFamily, fontSize = 11.sp, color = MutedGrey)
        }
    }
}

@Composable
private fun SettingsVideoLevelRow(
    title: String,
    subtitle: String,
    value: Float,
    onValueChange: (Float) -> Unit,
    rowTestTag: String,
    sliderTestTag: String,
    valueTestTag: String,
    resetTestTag: String
) {
    val clamped = value.coerceIn(0f, 1f)
    val displayLevel = (clamped * 100f).roundToInt().coerceIn(0, 100)
    val isActive = displayLevel > 0

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp, vertical = 14.dp)
            .testTag(rowTestTag)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                Text(
                    text = title,
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.Normal,
                    fontSize = 16.sp,
                    color = PrimaryWhite
                )
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = subtitle,
                    fontFamily = InterFontFamily,
                    fontSize = 12.5.sp,
                    lineHeight = 16.sp,
                    color = MutedGrey
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (isActive) {
                    Box(
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .clip(CircleShape)
                            .background(Color(0xFF242428))
                            .clickable { onValueChange(0f) }
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                            .testTag(resetTestTag),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "Reset",
                            fontFamily = InterFontFamily,
                            fontWeight = FontWeight.Medium,
                            fontSize = 12.sp,
                            color = MutedGrey
                        )
                    }
                }
                Text(
                    text = "$displayLevel",
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 15.sp,
                    color = if (isActive) AccentOrange else PrimaryWhite,
                    modifier = Modifier.testTag(valueTestTag)
                )
            }
        }
        Spacer(modifier = Modifier.height(6.dp))
        Slider(
            value = clamped,
            onValueChange = { next -> onValueChange(next.coerceIn(0f, 1f)) },
            valueRange = 0f..1f,
            colors = SliderDefaults.colors(
                thumbColor = PrimaryWhite,
                activeTrackColor = AccentOrange,
                inactiveTrackColor = ToggleOffTrack
            ),
            modifier = Modifier
                .fillMaxWidth()
                .testTag(sliderTestTag)
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("0", fontFamily = InterFontFamily, fontSize = 11.sp, color = MutedGrey)
            Text("50", fontFamily = InterFontFamily, fontSize = 11.sp, color = MutedGrey)
            Text("100", fontFamily = InterFontFamily, fontSize = 11.sp, color = MutedGrey)
        }
    }
}

@Composable
private fun SettingsTopOffSpeedRow(
    speed: Float,
    onCommitSpeed: (Float) -> Unit,
) {
    var draftSpeed by remember { mutableFloatStateOf(speed.coerceIn(0.25f, 4f)) }
    LaunchedEffect(speed) {
        draftSpeed = speed.coerceIn(0.25f, 4f)
    }
    val isDefault = kotlin.math.abs(draftSpeed - 1f) < 0.03f

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp, vertical = 14.dp)
            .testTag("setting_top_off_joystick_speed")
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                Text(
                    text = "Joystick speed",
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.Normal,
                    fontSize = 16.sp,
                    color = PrimaryWhite
                )
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = "Controls pan speed during Top-Off Zoom (0.25× – 4.00×)",
                    fontFamily = InterFontFamily,
                    fontSize = 12.5.sp,
                    lineHeight = 16.sp,
                    color = MutedGrey
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (!isDefault) {
                    Box(
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .clip(CircleShape)
                            .background(Color(0xFF242428))
                            .clickable {
                                draftSpeed = 1f
                                onCommitSpeed(1f)
                            }
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                            .testTag("setting_top_off_speed_reset"),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "Reset",
                            fontFamily = InterFontFamily,
                            fontWeight = FontWeight.Medium,
                            fontSize = 12.sp,
                            color = MutedGrey
                        )
                    }
                }
                Text(
                    text = String.format(Locale.US, "%.2f×", draftSpeed),
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 15.sp,
                    color = if (!isDefault) AccentOrange else PrimaryWhite,
                    modifier = Modifier.testTag("setting_top_off_speed_value")
                )
            }
        }
        Spacer(modifier = Modifier.height(6.dp))
        Slider(
            value = draftSpeed,
            onValueChange = { draftSpeed = it.coerceIn(0.25f, 4f) },
            onValueChangeFinished = { onCommitSpeed(draftSpeed) },
            valueRange = 0.25f..4f,
            colors = SliderDefaults.colors(
                thumbColor = PrimaryWhite,
                activeTrackColor = AccentOrange,
                inactiveTrackColor = ToggleOffTrack
            ),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("setting_top_off_speed_slider")
        )
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("0.25×", fontFamily = InterFontFamily, fontSize = 11.sp, color = MutedGrey)
            Text("1.00×", fontFamily = InterFontFamily, fontSize = 11.sp, color = MutedGrey)
            Text("4.00×", fontFamily = InterFontFamily, fontSize = 11.sp, color = MutedGrey)
        }
    }
}

/**
 * Exact pill switch matching Screenshot 1:
 * vibrant orange track (#FF7E15) with crisp white circular thumb when ON,
 * muted gray track (#48484A) with white thumb when OFF.
 */
@Composable
fun ReferenceOrangeSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val trackColor by animateColorAsState(
        targetValue = if (checked) AccentOrange else ToggleOffTrack,
        label = "switch_track"
    )
    val thumbOffset by animateDpAsState(
        targetValue = if (checked) 21.dp else 3.dp,
        animationSpec = spring(stiffness = Spring.StiffnessMedium),
        label = "switch_thumb"
    )

    Box(
        modifier = modifier
            .size(width = 48.dp, height = 28.dp)
            .clip(CircleShape)
            .background(trackColor)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = { onCheckedChange(!checked) }
            ),
        contentAlignment = Alignment.CenterStart
    ) {
        Box(
            modifier = Modifier
                .offset(x = thumbOffset)
                .size(22.dp)
                .clip(CircleShape)
                .background(PrimaryWhite)
                .border(0.4.dp, Color(0x22000000), CircleShape)
        )
    }
}

@Composable
private fun SettingsOptionDialog(
    title: String,
    options: List<Pair<String, Boolean>>,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(24.dp))
                .background(SettingsCardBg)
                .border(0.7.dp, Color(0x28FFFFFF), RoundedCornerShape(24.dp))
                .padding(vertical = 18.dp)
        ) {
            Text(
                text = title,
                fontFamily = JakartaFontFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = 17.sp,
                color = PrimaryWhite,
                modifier = Modifier.padding(horizontal = 22.dp, vertical = 6.dp)
            )
            Spacer(modifier = Modifier.height(6.dp))
            options.forEachIndexed { idx, (label, selected) ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onSelect(idx) }
                        .padding(horizontal = 22.dp, vertical = 14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = label,
                        fontFamily = InterFontFamily,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        fontSize = 15.sp,
                        color = if (selected) AccentOrange else PrimaryWhite
                    )
                    if (selected) {
                        Icon(
                            imageVector = Icons.Rounded.Check,
                            contentDescription = null,
                            tint = AccentOrange,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AiZoomDiagnosticsDialog(
    report: String,
    onDismiss: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(24.dp))
                .background(SettingsCardBg)
                .border(0.7.dp, Color(0x28FFFFFF), RoundedCornerShape(24.dp))
                .padding(horizontal = 20.dp, vertical = 18.dp)
                .testTag("ai_zoom_diagnostics_dialog")
        ) {
            Text(
                text = "AI Zoom Diagnostics",
                fontFamily = JakartaFontFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = 17.sp,
                color = PrimaryWhite
            )
            Spacer(modifier = Modifier.height(10.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xFF0D0D10))
                    .border(0.5.dp, Color(0x22FFFFFF), RoundedCornerShape(14.dp))
                    .padding(12.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                Text(
                    text = report,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                    color = Color(0xFFE5E5EA)
                )
            }
            Spacer(modifier = Modifier.height(14.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                Text(
                    text = "Close",
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp,
                    color = AccentOrange,
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable(onClick = onDismiss)
                        .padding(horizontal = 16.dp, vertical = 10.dp)
                        .testTag("ai_zoom_diagnostics_close")
                )
            }
        }
    }
}

@Composable
private fun EisDiagnosticsDialog(
    report: String,
    onDismiss: () -> Unit
) {
    val clipboard = LocalClipboardManager.current
    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(24.dp))
                .background(SettingsCardBg)
                .border(0.7.dp, Color(0x28FFFFFF), RoundedCornerShape(24.dp))
                .padding(horizontal = 20.dp, vertical = 18.dp)
                .testTag("eis_diagnostics_dialog")
        ) {
            Text(
                text = "EIS+ Stabilization Diagnostics",
                fontFamily = JakartaFontFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = 17.sp,
                color = PrimaryWhite
            )
            Spacer(modifier = Modifier.height(10.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 380.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xFF0D0D10))
                    .border(0.5.dp, Color(0x22FFFFFF), RoundedCornerShape(14.dp))
                    .padding(12.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                Text(
                    text = report,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                    color = Color(0xFFE5E5EA)
                )
            }
            Spacer(modifier = Modifier.height(14.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                Text(
                    text = "Copy full report",
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp,
                    color = PrimaryWhite,
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable { clipboard.setText(AnnotatedString(report)) }
                        .padding(horizontal = 14.dp, vertical = 12.dp)
                        .testTag("eis_diagnostics_copy")
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "Close",
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp,
                    color = AccentOrange,
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable(onClick = onDismiss)
                        .padding(horizontal = 14.dp, vertical = 12.dp)
                        .testTag("eis_diagnostics_close")
                )
            }
        }
    }
}

