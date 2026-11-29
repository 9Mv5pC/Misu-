package com.example.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

private val SolidDarkColorScheme = darkColorScheme(
    primary = MisuPrimaryDark,
    onPrimary = MisuOnPrimaryDark,
    primaryContainer = MisuPrimaryContainerDark,
    onPrimaryContainer = MisuOnPrimaryContainerDark,
    secondary = MisuSecondaryDark,
    onSecondary = MisuOnSecondaryDark,
    secondaryContainer = MisuSecondaryContainerDark,
    onSecondaryContainer = MisuOnSecondaryContainerDark,
    background = MisuBackgroundDark,
    onBackground = MisuOnBackgroundDark,
    surface = MisuSurfaceDark,
    onSurface = MisuOnSurfaceDark,
    surfaceVariant = MisuSurfaceVariantDark,
    onSurfaceVariant = MisuOnSurfaceVariantDark
)

private val SolidLightColorScheme = lightColorScheme(
    primary = MisuPrimaryLight,
    onPrimary = MisuOnPrimaryLight,
    primaryContainer = MisuPrimaryContainerLight,
    onPrimaryContainer = MisuOnPrimaryContainerLight,
    secondary = MisuSecondaryLight,
    onSecondary = MisuOnSecondaryLight,
    secondaryContainer = MisuSecondaryContainerLight,
    onSecondaryContainer = MisuOnSecondaryContainerLight,
    background = MisuBackgroundLight,
    onBackground = MisuOnBackgroundLight,
    surface = MisuSurfaceLight,
    onSurface = MisuOnSurfaceLight,
    surfaceVariant = MisuSurfaceVariantLight,
    onSurfaceVariant = MisuOnSurfaceVariantLight
)

val MisuShapes = Shapes(
    extraSmall = RoundedCornerShape(12.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun MyApplicationTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> SolidDarkColorScheme
        else -> SolidLightColorScheme
    }

    MaterialTheme(
        colorScheme = colorScheme,
        typography = Typography(),
        shapes = MisuShapes,
        content = content
    )
}
