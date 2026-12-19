package dev.ambience.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object Palette {
    val total = Color(0xFF4FC3F7)
    val correction = Color(0xFFFFB74D)
    val style = Color(0xFFBA68C8)
    val protection = Color(0xFF90A4AE)
    val measured = Color(0xFFE57373)
    val target = Color(0xFFB0BEC5)
    val predicted = Color(0xFF4FC3F7)
}

@Composable
fun AmbienceTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val scheme = if (dark) {
        darkColorScheme(primary = Color(0xFF4FC3F7), secondary = Color(0xFFFFB74D), background = Color(0xFF0F1A22),
            surface = Color(0xFF14212B), surfaceVariant = Color(0xFF1C2C38))
    } else {
        lightColorScheme(primary = Color(0xFF0277BD), secondary = Color(0xFFEF6C00))
    }
    MaterialTheme(colorScheme = scheme, content = content)
}
