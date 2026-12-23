package com.example.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import com.example.domain.ThemeMode

private val CadenceDarkColorScheme = darkColorScheme(
    primary = LavenderDarkPrimary,
    onPrimary = LavenderDarkOnPrimary,
    primaryContainer = LavenderDarkPrimaryContainer,
    onPrimaryContainer = LavenderDarkOnPrimaryContainer,
    secondary = RestSlateDarkSecondary,
    onSecondary = RestSlateDarkOnSecondary,
    secondaryContainer = RestSlateDarkSecondaryContainer,
    onSecondaryContainer = RestSlateDarkOnSecondaryContainer,
    tertiary = RestSlateDarkSecondary,
    background = SlateDarkBackground,
    onBackground = SlateDarkTextPrimary,
    surface = SlateDarkSurface,
    onSurface = SlateDarkTextPrimary,
    surfaceVariant = SlateDarkSurfaceVariant,
    onSurfaceVariant = SlateDarkTextSecondary,
    surfaceContainerLowest = SlateDarkBackground,
    surfaceContainerLow = SlateDarkSurfaceContainerLow,
    surfaceContainer = SlateDarkSurfaceContainer,
    surfaceContainerHigh = SlateDarkSurfaceContainerHigh,
    surfaceContainerHighest = SlateDarkSurfaceContainerHighest,
    outline = SlateDarkOutline,
    outlineVariant = SlateDarkOutlineVariant,
    error = CalmErrorDark,
    onError = CalmOnErrorDark,
    errorContainer = CalmErrorContainerDark,
    onErrorContainer = CalmOnErrorContainerDark
)

private val CadenceLightColorScheme = lightColorScheme(
    primary = LavenderLightPrimary,
    onPrimary = LavenderLightOnPrimary,
    primaryContainer = LavenderLightPrimaryContainer,
    onPrimaryContainer = LavenderLightOnPrimaryContainer,
    secondary = RestSlateLightSecondary,
    onSecondary = RestSlateLightOnSecondary,
    secondaryContainer = RestSlateLightSecondaryContainer,
    onSecondaryContainer = RestSlateLightOnSecondaryContainer,
    tertiary = RestSlateLightSecondary,
    background = SlateLightBackground,
    onBackground = SlateLightTextPrimary,
    surface = SlateLightSurface,
    onSurface = SlateLightTextPrimary,
    surfaceVariant = SlateLightSurfaceVariant,
    onSurfaceVariant = SlateLightTextSecondary,
    surfaceContainerLowest = SlateLightSurfaceContainer,
    surfaceContainerLow = SlateLightSurfaceContainerLow,
    surfaceContainer = SlateLightSurfaceContainer,
    surfaceContainerHigh = SlateLightSurfaceContainerHigh,
    surfaceContainerHighest = SlateLightSurfaceContainerHighest,
    outline = SlateLightOutline,
    outlineVariant = SlateLightOutlineVariant,
    error = CalmErrorLight,
    onError = CalmOnErrorLight,
    errorContainer = CalmErrorContainerLight,
    onErrorContainer = CalmOnErrorContainerLight
)

val CadenceShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun CadenceTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    content: @Composable () -> Unit
) {
    val darkTheme = when (themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.DARK -> true
        ThemeMode.LIGHT -> false
    }

    val colorScheme = if (darkTheme) CadenceDarkColorScheme else CadenceLightColorScheme

    MaterialTheme(
        colorScheme = colorScheme,
        typography = CadenceTypography,
        shapes = CadenceShapes,
        content = content
    )
}
