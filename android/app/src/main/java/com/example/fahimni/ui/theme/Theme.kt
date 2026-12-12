package com.example.fahimni.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable

// One look for everyone: cream background, near-black text. No dark theme, no dynamic color.
private val FahimniColors = lightColorScheme(
    primary = AccentRed,
    onPrimary = Cream,
    background = Cream,
    onBackground = Ink,
    surface = Cream,
    onSurface = Ink,
    outline = Ink,
)

@Composable
fun FahimniTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = FahimniColors,
        typography = FahimniTypography,
        content = content,
    )
}
