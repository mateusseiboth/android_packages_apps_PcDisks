package org.lineageos.pcdisks.ui

import android.content.Context
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext

/** The system's wallpaper colors, light or dark with the system setting (as Files). */
private val SCHEMES: Map<Boolean, (Context) -> ColorScheme> = mapOf(
    false to ::dynamicLightColorScheme,
    true to ::dynamicDarkColorScheme,
)

@Composable
fun DisksTheme(content: @Composable () -> Unit) {
    val scheme = SCHEMES.getValue(isSystemInDarkTheme())(LocalContext.current)
    // Text and icons outside a Surface take LocalContentColor, which is black by default: the scheme's
    // onSurface keeps them readable in the dark theme too.
    MaterialTheme(colorScheme = scheme) {
        CompositionLocalProvider(LocalContentColor provides scheme.onSurface, content = content)
    }
}
