package com.example.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

private val ProCameraColorScheme = darkColorScheme(
    primary = AccentOrange,
    onPrimary = PureBlack,
    secondary = SettingsSegmentedActive,
    onSecondary = PrimaryWhite,
    tertiary = RecordRed,
    onTertiary = PrimaryWhite,
    background = PureBlack,
    onBackground = PrimaryWhite,
    surface = SettingsCardBg,
    onSurface = PrimaryWhite,
    surfaceVariant = DarkButtonBg,
    onSurfaceVariant = MutedGrey,
    outline = SettingsDividerColor,
    error = RecordRed,
    onError = PrimaryWhite
)

@Composable
fun ProCameraTheme(
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = ProCameraColorScheme,
        typography = CameraTypography,
        content = content
    )
}
