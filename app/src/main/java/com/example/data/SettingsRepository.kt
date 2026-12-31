package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.camera.LogProfile
import com.example.camera.LutRepository
import com.example.camera.MasterControlMode
import com.example.camera.MasterFormat
import com.example.camera.MasterStyleRegistry
import com.example.camera.VideoEditParams
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.cameraSettingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "pro_camera_settings"
)

class SettingsRepository(private val context: Context) {

    private object Keys {
        val WATERMARK_ENABLED = booleanPreferencesKey("watermark_enabled")
        val WATERMARK_TEXT = stringPreferencesKey("watermark_text")
        val COMPOSITION_GRID = stringPreferencesKey("composition_grid")
        val SHOW_LEVEL = booleanPreferencesKey("show_level")
        val SHUTTER_SOUND = booleanPreferencesKey("shutter_sound")
        val MIRROR_SELFIE = booleanPreferencesKey("mirror_selfie")
        val MIRROR_SELFIE_DEFAULT_MIGRATED = booleanPreferencesKey("mirror_selfie_default_migrated_v1")
        val LOCATION_TAGS = booleanPreferencesKey("location_tags")
        val PHOTO_FORMAT = stringPreferencesKey("photo_format")
        val PRESERVE_SETTINGS = booleanPreferencesKey("preserve_settings")
        val VOLUME_ACTION = stringPreferencesKey("volume_action")
        val PHOTO_ORIENTATION = stringPreferencesKey("photo_orientation")
        val QUICK_LAUNCH = booleanPreferencesKey("quick_launch")
        val HDR_ENABLED = booleanPreferencesKey("hdr_enabled")
        val TOUCH_CAPTURE = booleanPreferencesKey("touch_capture")
        val SAVE_RAW_PRO = booleanPreferencesKey("save_raw_pro")
        val VIDEO_STABILIZATION = booleanPreferencesKey("video_stabilization")
        val RECORD_AUDIO = booleanPreferencesKey("record_audio")
        val HAPTIC_FEEDBACK = booleanPreferencesKey("haptic_feedback")
        val VIDEO_INSTANT_LENS_SWITCH = booleanPreferencesKey("video_instant_lens_switch")
        val UI_SCALE_PERCENT = intPreferencesKey("ui_scale_percent")
        val PRO_VIDEO_LOG_PROFILE = stringPreferencesKey("pro_video_log_profile")
        val PRO_VIDEO_10BIT_HEVC = booleanPreferencesKey("pro_video_10bit_hevc")
        val PRO_VIDEO_LUT_ENABLED = booleanPreferencesKey("pro_video_lut_enabled")
        val PRO_VIDEO_LUT_ID = stringPreferencesKey("pro_video_lut_id")
        val PRO_VIDEO_LUT_INTENSITY = floatPreferencesKey("pro_video_lut_intensity")
        val PRO_VIDEO_MONITORING_LUT = booleanPreferencesKey("pro_video_monitoring_lut")
        val PRO_VIDEO_BAKED_LUT = booleanPreferencesKey("pro_video_baked_lut")
        val HIRES_MULTI_FRAME = booleanPreferencesKey("hires_multi_frame_enabled")
        val MASTER_CONTROL_MODE = stringPreferencesKey("master_control_mode")
        val MASTER_FORMAT = stringPreferencesKey("master_format")
        val MASTER_STYLE_ID = stringPreferencesKey("master_style_id")
        val MASTER_AUTO_NIGHT = booleanPreferencesKey("master_auto_night")
        val PORTRAIT_FACE_BEAUTY = floatPreferencesKey("portrait_face_beauty_level")
        val PORTRAIT_BOKEH_STYLE = stringPreferencesKey("portrait_bokeh_style")
        val AI_AUTO_EXPOSURE_ENABLED = booleanPreferencesKey("ai_auto_exposure_enabled")
        val AI_ZOOM_ENHANCE_ENABLED = booleanPreferencesKey("ai_zoom_enhance_enabled")
        val TOP_OFF_ZOOM_ENABLED = booleanPreferencesKey("top_off_zoom_enabled")
        val TOP_OFF_ZOOM_FACTOR = floatPreferencesKey("top_off_zoom_factor")
        val TOP_OFF_JOYSTICK_SPEED = floatPreferencesKey("top_off_joystick_speed")
        val TOP_OFF_PAN_PRESETS = stringPreferencesKey("top_off_pan_presets_v1")
        val SPECIAL_VIDEO_ENABLED = booleanPreferencesKey("special_video_enabled")
        val SPECIAL_VIDEO_TELEPHOTO_ENABLED = booleanPreferencesKey("special_video_telephoto_enabled")
        val AI_EXPOSURE_PROFILES_V1 = stringPreferencesKey("ai_exposure_profiles_v1")
        val VIDEO_EDIT_CONTRAST = floatPreferencesKey("video_edit_contrast")
        val VIDEO_EDIT_SHADOW_CONTRAST = floatPreferencesKey("video_edit_shadow_contrast")
        val VIDEO_EDIT_TONALITY = floatPreferencesKey("video_edit_tonality")
        val VIDEO_EDIT_SHADOWS = floatPreferencesKey("video_edit_shadows")
        val VIDEO_EDIT_SHARPNESS = floatPreferencesKey("video_edit_sharpness")
        val VIDEO_EDIT_NOISE_REDUCTION = floatPreferencesKey("video_edit_noise_reduction")
        val VIDEO_EDIT_HIGHLIGHTS = floatPreferencesKey("video_edit_highlights")
        val VIDEO_EDIT_SATURATION = floatPreferencesKey("video_edit_saturation")
        val VIDEO_EDIT_WARMTH = floatPreferencesKey("video_edit_warmth")
        val VIDEO_EDIT_NEUTRAL_DEFAULTS_MIGRATED =
            booleanPreferencesKey("video_edit_neutral_defaults_migrated_v1")
    }

    @Volatile private var mirrorSelfieMigrationChecked = false
    @Volatile private var videoEditMigrationChecked = false

    val settingsFlow: Flow<CameraSettings> = context.cameraSettingsDataStore.data
        .map { prefs ->
            if (!mirrorSelfieMigrationChecked && prefs[Keys.MIRROR_SELFIE_DEFAULT_MIGRATED] != true) {
                mirrorSelfieMigrationChecked = true
                // Existing installs previously defaulted this preference to false. Upgrade once
                // without forcing a disk write transaction on every subsequent cold start.
                context.cameraSettingsDataStore.edit { mutable ->
                    if (mutable[Keys.MIRROR_SELFIE_DEFAULT_MIGRATED] != true) {
                        mutable[Keys.MIRROR_SELFIE] = true
                        mutable[Keys.MIRROR_SELFIE_DEFAULT_MIGRATED] = true
                    }
                }
            } else {
                mirrorSelfieMigrationChecked = true
                prefs
            }
        }
        .map { prefs ->
        CameraSettings(
            watermarkEnabled = prefs[Keys.WATERMARK_ENABLED] ?: false,
            watermarkText = prefs[Keys.WATERMARK_TEXT] ?: "Shot on Pro Camera",
            compositionGrid = prefs[Keys.COMPOSITION_GRID]?.let {
                runCatching { CompositionGrid.valueOf(it) }.getOrNull()
            } ?: CompositionGrid.OFF,
            showLevelIndicator = prefs[Keys.SHOW_LEVEL] ?: false,
            shutterSound = prefs[Keys.SHUTTER_SOUND] ?: true,
            mirrorSelfie = prefs[Keys.MIRROR_SELFIE] ?: true,
            locationTags = prefs[Keys.LOCATION_TAGS] ?: true,
            photoFormat = prefs[Keys.PHOTO_FORMAT]?.let {
                runCatching { PhotoFormat.valueOf(it) }.getOrNull()
            } ?: PhotoFormat.JPEG,
            preserveSettings = prefs[Keys.PRESERVE_SETTINGS] ?: false,
            volumeButtonAction = prefs[Keys.VOLUME_ACTION]?.let {
                runCatching { VolumeAction.valueOf(it) }.getOrNull()
            } ?: VolumeAction.SHUTTER,
            photoOrientation = prefs[Keys.PHOTO_ORIENTATION]?.let {
                runCatching { PhotoOrientation.valueOf(it) }.getOrNull()
            } ?: PhotoOrientation.FOLLOW_SYSTEM,
            quickLaunch = prefs[Keys.QUICK_LAUNCH] ?: false,
            hdrEnabled = prefs[Keys.HDR_ENABLED] ?: true,
            touchToCapture = prefs[Keys.TOUCH_CAPTURE] ?: false,
            saveRawInPro = prefs[Keys.SAVE_RAW_PRO] ?: false,
            videoStabilization = prefs[Keys.VIDEO_STABILIZATION] ?: true,
            recordAudio = prefs[Keys.RECORD_AUDIO] ?: true,
            hapticFeedback = prefs[Keys.HAPTIC_FEEDBACK] ?: true,
            instantLensSwitchEnabled = prefs[Keys.VIDEO_INSTANT_LENS_SWITCH] ?: false,
            uiScalePercent = (prefs[Keys.UI_SCALE_PERCENT] ?: 100).coerceIn(50, 150),
            proVideoLogProfile = prefs[Keys.PRO_VIDEO_LOG_PROFILE] ?: LogProfile.OFF.name,
            proVideo10BitHevc = prefs[Keys.PRO_VIDEO_10BIT_HEVC] ?: true,
            proVideoLutEnabled = prefs[Keys.PRO_VIDEO_LUT_ENABLED] ?: false,
            proVideoLutId = prefs[Keys.PRO_VIDEO_LUT_ID] ?: LutRepository.ID_OLOG_TO_709,
            proVideoLutIntensity = (prefs[Keys.PRO_VIDEO_LUT_INTENSITY] ?: 1.0f).coerceIn(0f, 1f),
            proVideoMonitoringLut = prefs[Keys.PRO_VIDEO_MONITORING_LUT] ?: true,
            proVideoBakedLut = prefs[Keys.PRO_VIDEO_BAKED_LUT] ?: false,
            hiResMultiFrameEnabled = prefs[Keys.HIRES_MULTI_FRAME] ?: true,
            masterControlMode = prefs[Keys.MASTER_CONTROL_MODE] ?: MasterControlMode.AUTO.name,
            masterFormat = prefs[Keys.MASTER_FORMAT] ?: MasterFormat.JPEG.name,
            masterStyleId = prefs[Keys.MASTER_STYLE_ID] ?: MasterStyleRegistry.ID_NATURAL,
            masterAutoNight = prefs[Keys.MASTER_AUTO_NIGHT] ?: false,
            portraitFaceBeautyLevel = (prefs[Keys.PORTRAIT_FACE_BEAUTY] ?: 0.0f).coerceIn(0f, 1f),
            portraitBokehStyle = prefs[Keys.PORTRAIT_BOKEH_STYLE]
                ?: com.example.camera.PortraitBokehStyle.NATURAL.name,
            aiAutoExposureEnabled = prefs[Keys.AI_AUTO_EXPOSURE_ENABLED] ?: false,
            aiZoomEnhanceEnabled = prefs[Keys.AI_ZOOM_ENHANCE_ENABLED] ?: false,
            topOffZoomEnabled = prefs[Keys.TOP_OFF_ZOOM_ENABLED] ?: false,
            topOffZoomFactor = (prefs[Keys.TOP_OFF_ZOOM_FACTOR] ?: 2f).coerceIn(1f, 10f),
            topOffJoystickSpeed = (prefs[Keys.TOP_OFF_JOYSTICK_SPEED] ?: 1f).coerceIn(0.25f, 4f),
            topOffPanPresetsJson = prefs[Keys.TOP_OFF_PAN_PRESETS] ?: "",
            specialVideoEnabled = prefs[Keys.SPECIAL_VIDEO_ENABLED] ?: false,
            specialVideoTelephotoEnabled = prefs[Keys.SPECIAL_VIDEO_TELEPHOTO_ENABLED] ?: true
        )
    }

    /**
     * Video Edit adjustments are persisted independently from the screen lifecycle.
     * Missing values default to zero. Migrate only values matching the old built-in preset;
     * genuine user adjustments are preserved.
     */
    val videoEditFlow: Flow<VideoEditParams> = context.cameraSettingsDataStore.data
        .map { prefs ->
            if (!videoEditMigrationChecked && prefs[Keys.VIDEO_EDIT_NEUTRAL_DEFAULTS_MIGRATED] != true) {
                videoEditMigrationChecked = true
                context.cameraSettingsDataStore.edit { mutable ->
                    if (mutable[Keys.VIDEO_EDIT_NEUTRAL_DEFAULTS_MIGRATED] != true) {
                        if (mutable[Keys.VIDEO_EDIT_CONTRAST] == -0.30f) {
                            mutable[Keys.VIDEO_EDIT_CONTRAST] = 0f
                        }
                        if (mutable[Keys.VIDEO_EDIT_SHADOW_CONTRAST] == -0.20f) {
                            mutable[Keys.VIDEO_EDIT_SHADOW_CONTRAST] = 0f
                        }
                        if (mutable[Keys.VIDEO_EDIT_TONALITY] == 0.50f) {
                            mutable[Keys.VIDEO_EDIT_TONALITY] = 0f
                        }
                        if (mutable[Keys.VIDEO_EDIT_SHADOWS] == 0.19f) {
                            mutable[Keys.VIDEO_EDIT_SHADOWS] = 0f
                        }
                        mutable[Keys.VIDEO_EDIT_NEUTRAL_DEFAULTS_MIGRATED] = true
                    }
                }
            } else {
                videoEditMigrationChecked = true
                prefs
            }
        }
        .map { prefs ->
            val defaults = VideoEditParams.DEFAULT
            VideoEditParams(
                contrast = (prefs[Keys.VIDEO_EDIT_CONTRAST] ?: defaults.contrast).coerceIn(-1f, 1f),
                shadowContrast = (prefs[Keys.VIDEO_EDIT_SHADOW_CONTRAST] ?: defaults.shadowContrast).coerceIn(-1f, 1f),
                tonality = (prefs[Keys.VIDEO_EDIT_TONALITY] ?: defaults.tonality).coerceIn(-1f, 1f),
                shadows = (prefs[Keys.VIDEO_EDIT_SHADOWS] ?: defaults.shadows).coerceIn(-1f, 1f),
                sharpness = (prefs[Keys.VIDEO_EDIT_SHARPNESS] ?: defaults.sharpness).coerceIn(0f, 1f),
                noiseReduction = (prefs[Keys.VIDEO_EDIT_NOISE_REDUCTION] ?: defaults.noiseReduction).coerceIn(0f, 1f),
                highlights = (prefs[Keys.VIDEO_EDIT_HIGHLIGHTS] ?: defaults.highlights).coerceIn(-1f, 1f),
                saturation = (prefs[Keys.VIDEO_EDIT_SATURATION] ?: defaults.saturation).coerceIn(-1f, 1f),
                warmth = (prefs[Keys.VIDEO_EDIT_WARMTH] ?: defaults.warmth).coerceIn(-1f, 1f)
            )
        }

    suspend fun saveVideoEditParams(params: VideoEditParams) {
        context.cameraSettingsDataStore.edit { prefs ->
            prefs[Keys.VIDEO_EDIT_CONTRAST] = params.contrast.coerceIn(-1f, 1f)
            prefs[Keys.VIDEO_EDIT_SHADOW_CONTRAST] = params.shadowContrast.coerceIn(-1f, 1f)
            prefs[Keys.VIDEO_EDIT_TONALITY] = params.tonality.coerceIn(-1f, 1f)
            prefs[Keys.VIDEO_EDIT_SHADOWS] = params.shadows.coerceIn(-1f, 1f)
            prefs[Keys.VIDEO_EDIT_SHARPNESS] = params.sharpness.coerceIn(0f, 1f)
            prefs[Keys.VIDEO_EDIT_NOISE_REDUCTION] = params.noiseReduction.coerceIn(0f, 1f)
            prefs[Keys.VIDEO_EDIT_HIGHLIGHTS] = params.highlights.coerceIn(-1f, 1f)
            prefs[Keys.VIDEO_EDIT_SATURATION] = params.saturation.coerceIn(-1f, 1f)
            prefs[Keys.VIDEO_EDIT_WARMTH] = params.warmth.coerceIn(-1f, 1f)
        }
    }

    val aiExposureProfilesFlow: Flow<String> = context.cameraSettingsDataStore.data
        .map { prefs -> prefs[Keys.AI_EXPOSURE_PROFILES_V1] ?: "" }

    suspend fun saveAiExposureProfiles(encoded: String) {
        context.cameraSettingsDataStore.edit { prefs ->
            prefs[Keys.AI_EXPOSURE_PROFILES_V1] = encoded
        }
    }

    suspend fun clearAiExposureProfiles() {
        context.cameraSettingsDataStore.edit { prefs ->
            prefs.remove(Keys.AI_EXPOSURE_PROFILES_V1)
        }
    }

    suspend fun update(transform: (CameraSettings) -> CameraSettings) {
        context.cameraSettingsDataStore.edit { prefs ->
            val current = CameraSettings(
                watermarkEnabled = prefs[Keys.WATERMARK_ENABLED] ?: false,
                watermarkText = prefs[Keys.WATERMARK_TEXT] ?: "Shot on Pro Camera",
                compositionGrid = prefs[Keys.COMPOSITION_GRID]?.let {
                    runCatching { CompositionGrid.valueOf(it) }.getOrNull()
                } ?: CompositionGrid.OFF,
                showLevelIndicator = prefs[Keys.SHOW_LEVEL] ?: false,
                shutterSound = prefs[Keys.SHUTTER_SOUND] ?: true,
                mirrorSelfie = prefs[Keys.MIRROR_SELFIE] ?: true,
                locationTags = prefs[Keys.LOCATION_TAGS] ?: true,
                photoFormat = prefs[Keys.PHOTO_FORMAT]?.let {
                    runCatching { PhotoFormat.valueOf(it) }.getOrNull()
                } ?: PhotoFormat.JPEG,
                preserveSettings = prefs[Keys.PRESERVE_SETTINGS] ?: false,
                volumeButtonAction = prefs[Keys.VOLUME_ACTION]?.let {
                    runCatching { VolumeAction.valueOf(it) }.getOrNull()
                } ?: VolumeAction.SHUTTER,
                photoOrientation = prefs[Keys.PHOTO_ORIENTATION]?.let {
                    runCatching { PhotoOrientation.valueOf(it) }.getOrNull()
                } ?: PhotoOrientation.FOLLOW_SYSTEM,
                quickLaunch = prefs[Keys.QUICK_LAUNCH] ?: false,
                hdrEnabled = prefs[Keys.HDR_ENABLED] ?: true,
                touchToCapture = prefs[Keys.TOUCH_CAPTURE] ?: false,
                saveRawInPro = prefs[Keys.SAVE_RAW_PRO] ?: false,
                videoStabilization = prefs[Keys.VIDEO_STABILIZATION] ?: true,
                recordAudio = prefs[Keys.RECORD_AUDIO] ?: true,
                hapticFeedback = prefs[Keys.HAPTIC_FEEDBACK] ?: true,
                instantLensSwitchEnabled = prefs[Keys.VIDEO_INSTANT_LENS_SWITCH] ?: false,
                uiScalePercent = (prefs[Keys.UI_SCALE_PERCENT] ?: 100).coerceIn(50, 150),
                proVideoLogProfile = prefs[Keys.PRO_VIDEO_LOG_PROFILE] ?: LogProfile.OFF.name,
                proVideo10BitHevc = prefs[Keys.PRO_VIDEO_10BIT_HEVC] ?: true,
                proVideoLutEnabled = prefs[Keys.PRO_VIDEO_LUT_ENABLED] ?: false,
                proVideoLutId = prefs[Keys.PRO_VIDEO_LUT_ID] ?: LutRepository.ID_OLOG_TO_709,
                proVideoLutIntensity = (prefs[Keys.PRO_VIDEO_LUT_INTENSITY] ?: 1.0f).coerceIn(0f, 1f),
                proVideoMonitoringLut = prefs[Keys.PRO_VIDEO_MONITORING_LUT] ?: true,
                proVideoBakedLut = prefs[Keys.PRO_VIDEO_BAKED_LUT] ?: false,
                hiResMultiFrameEnabled = prefs[Keys.HIRES_MULTI_FRAME] ?: true,
                masterControlMode = prefs[Keys.MASTER_CONTROL_MODE] ?: MasterControlMode.AUTO.name,
                masterFormat = prefs[Keys.MASTER_FORMAT] ?: MasterFormat.JPEG.name,
                masterStyleId = prefs[Keys.MASTER_STYLE_ID] ?: MasterStyleRegistry.ID_NATURAL,
                masterAutoNight = prefs[Keys.MASTER_AUTO_NIGHT] ?: false,
                portraitFaceBeautyLevel = (prefs[Keys.PORTRAIT_FACE_BEAUTY] ?: 0.0f).coerceIn(0f, 1f),
                portraitBokehStyle = prefs[Keys.PORTRAIT_BOKEH_STYLE]
                    ?: com.example.camera.PortraitBokehStyle.NATURAL.name,
                aiAutoExposureEnabled = prefs[Keys.AI_AUTO_EXPOSURE_ENABLED] ?: false,
                aiZoomEnhanceEnabled = prefs[Keys.AI_ZOOM_ENHANCE_ENABLED] ?: false,
            topOffZoomEnabled = prefs[Keys.TOP_OFF_ZOOM_ENABLED] ?: false,
            topOffZoomFactor = (prefs[Keys.TOP_OFF_ZOOM_FACTOR] ?: 2f).coerceIn(1f, 10f),
            topOffJoystickSpeed = (prefs[Keys.TOP_OFF_JOYSTICK_SPEED] ?: 1f).coerceIn(0.25f, 4f),
            topOffPanPresetsJson = prefs[Keys.TOP_OFF_PAN_PRESETS] ?: "",
            specialVideoEnabled = prefs[Keys.SPECIAL_VIDEO_ENABLED] ?: false,
            specialVideoTelephotoEnabled = prefs[Keys.SPECIAL_VIDEO_TELEPHOTO_ENABLED] ?: true
            )
            val next = transform(current)
            prefs[Keys.WATERMARK_ENABLED] = next.watermarkEnabled
            prefs[Keys.WATERMARK_TEXT] = next.watermarkText
            prefs[Keys.COMPOSITION_GRID] = next.compositionGrid.name
            prefs[Keys.SHOW_LEVEL] = next.showLevelIndicator
            prefs[Keys.SHUTTER_SOUND] = next.shutterSound
            prefs[Keys.MIRROR_SELFIE] = next.mirrorSelfie
            prefs[Keys.LOCATION_TAGS] = next.locationTags
            prefs[Keys.PHOTO_FORMAT] = next.photoFormat.name
            prefs[Keys.PRESERVE_SETTINGS] = next.preserveSettings
            prefs[Keys.VOLUME_ACTION] = next.volumeButtonAction.name
            prefs[Keys.PHOTO_ORIENTATION] = next.photoOrientation.name
            prefs[Keys.QUICK_LAUNCH] = next.quickLaunch
            prefs[Keys.HDR_ENABLED] = next.hdrEnabled
            prefs[Keys.TOUCH_CAPTURE] = next.touchToCapture
            prefs[Keys.SAVE_RAW_PRO] = next.saveRawInPro
            prefs[Keys.VIDEO_STABILIZATION] = next.videoStabilization
            prefs[Keys.RECORD_AUDIO] = next.recordAudio
            prefs[Keys.HAPTIC_FEEDBACK] = next.hapticFeedback
            prefs[Keys.VIDEO_INSTANT_LENS_SWITCH] = next.instantLensSwitchEnabled
            prefs[Keys.UI_SCALE_PERCENT] = next.uiScalePercent.coerceIn(50, 150)
            prefs[Keys.PRO_VIDEO_LOG_PROFILE] = next.proVideoLogProfile
            prefs[Keys.PRO_VIDEO_10BIT_HEVC] = next.proVideo10BitHevc
            prefs[Keys.PRO_VIDEO_LUT_ENABLED] = next.proVideoLutEnabled
            prefs[Keys.PRO_VIDEO_LUT_ID] = next.proVideoLutId
            prefs[Keys.PRO_VIDEO_LUT_INTENSITY] = next.proVideoLutIntensity.coerceIn(0f, 1f)
            prefs[Keys.PRO_VIDEO_MONITORING_LUT] = next.proVideoMonitoringLut
            prefs[Keys.PRO_VIDEO_BAKED_LUT] = next.proVideoBakedLut
            prefs[Keys.HIRES_MULTI_FRAME] = next.hiResMultiFrameEnabled
            prefs[Keys.MASTER_CONTROL_MODE] = next.masterControlMode
            prefs[Keys.MASTER_FORMAT] = next.masterFormat
            prefs[Keys.MASTER_STYLE_ID] = next.masterStyleId
            prefs[Keys.MASTER_AUTO_NIGHT] = next.masterAutoNight
            prefs[Keys.PORTRAIT_FACE_BEAUTY] = next.portraitFaceBeautyLevel.coerceIn(0f, 1f)
            prefs[Keys.PORTRAIT_BOKEH_STYLE] = next.portraitBokehStyle
            prefs[Keys.AI_AUTO_EXPOSURE_ENABLED] = next.aiAutoExposureEnabled
            prefs[Keys.AI_ZOOM_ENHANCE_ENABLED] = next.aiZoomEnhanceEnabled
            prefs[Keys.TOP_OFF_ZOOM_ENABLED] = next.topOffZoomEnabled
            prefs[Keys.TOP_OFF_ZOOM_FACTOR] = next.topOffZoomFactor.coerceIn(1f, 10f)
            prefs[Keys.TOP_OFF_JOYSTICK_SPEED] = next.topOffJoystickSpeed.coerceIn(0.25f, 4f)
            prefs[Keys.TOP_OFF_PAN_PRESETS] = next.topOffPanPresetsJson.take(64_000)
            prefs[Keys.SPECIAL_VIDEO_ENABLED] = next.specialVideoEnabled
            prefs[Keys.SPECIAL_VIDEO_TELEPHOTO_ENABLED] = next.specialVideoTelephotoEnabled
        }
    }

    suspend fun resetDefaults() {
        context.cameraSettingsDataStore.edit { it.clear() }
    }
}
