package com.nexus.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

private val NexusDarkColorScheme = darkColorScheme(
    primary = NexusCyan,
    onPrimary = NexusBlack,
    primaryContainer = NexusSurfaceVariant,
    onPrimaryContainer = NexusTextPrimary,
    secondary = NexusElectricBlue,
    onSecondary = NexusTextPrimary,
    background = NexusBlack,
    onBackground = NexusTextPrimary,
    surface = NexusNavy,
    onSurface = NexusTextPrimary,
    surfaceVariant = NexusSurface,
    onSurfaceVariant = NexusTextSecondary,
    outline = NexusSurfaceVariant,
)

@Composable
fun NexusTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = NexusDarkColorScheme,
        typography = NexusTypography,
        shapes = NexusShapes,
        content = content,
    )
}
