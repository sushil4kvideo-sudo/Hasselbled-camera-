package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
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
        val UI_SCALE_PERCENT = intPreferencesKey("ui_scale_percent")
    }

    val settingsFlow: Flow<CameraSettings> = context.cameraSettingsDataStore.data.map { prefs ->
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
            uiScalePercent = (prefs[Keys.UI_SCALE_PERCENT] ?: 100).coerceIn(50, 150)
        )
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
                uiScalePercent = (prefs[Keys.UI_SCALE_PERCENT] ?: 100).coerceIn(50, 150)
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
            prefs[Keys.UI_SCALE_PERCENT] = next.uiScalePercent.coerceIn(50, 150)
        }
    }

    suspend fun resetDefaults() {
        context.cameraSettingsDataStore.edit { it.clear() }
    }
}
