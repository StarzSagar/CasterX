package com.casterx.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val CasterXColorScheme = darkColorScheme(
    primary = Primary,
    onPrimary = OnPrimary,
    background = Background,
    onBackground = OnBackground,
    surface = Surface,
    onSurface = OnBackground,
    surfaceVariant = SurfaceVariant,
    onSurfaceVariant = OnSurfaceVariant,
    outline = Color(0xFF3B4250),
)

@Composable
fun CasterXTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = CasterXColorScheme,
        typography = CasterXTypography,
        content = content,
    )
}
