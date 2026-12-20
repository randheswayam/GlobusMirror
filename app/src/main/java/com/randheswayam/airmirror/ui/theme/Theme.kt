// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 TAN GLOBUS AI

package com.randheswayam.airmirror.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// One dark, high-contrast look for every phone (no wallpaper-based colours), made for gaming.
private val GamingColorScheme = darkColorScheme(
    primary = Accent,
    onPrimary = Color(0xFF00222F),
    primaryContainer = AccentDim,
    onPrimaryContainer = Color(0xFFCFF1FF),
    secondary = Live,
    onSecondary = Color(0xFF00210F),
    secondaryContainer = Color(0xFF1F3A2A),
    onSecondaryContainer = Color(0xFFCFF5DC),
    tertiary = Warn,
    background = Background,
    onBackground = OnSurface,
    surface = Surface,
    onSurface = OnSurface,
    surfaceVariant = SurfaceHigh,
    onSurfaceVariant = OnSurfaceMuted,
    surfaceContainer = Surface,
    surfaceContainerHigh = SurfaceHigh,
    surfaceContainerHighest = SurfaceHigh,
    error = Danger,
    onError = Color(0xFF2D0000),
    errorContainer = Color(0xFF4A1C1C),
    onErrorContainer = Color(0xFFFFDAD6),
    outline = Color(0xFF3A4252),
)

@Composable
fun AirMirrorTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = GamingColorScheme,
        typography = Typography,
        content = content,
    )
}
