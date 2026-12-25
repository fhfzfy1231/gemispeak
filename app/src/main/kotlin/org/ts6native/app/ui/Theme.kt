package org.ts6native.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/** DeepSeek 品牌蓝色板 */
val DeepSeekBlue = Color(0xFF4D6BFE)
val DeepSeekBlueLight = Color(0xFF5B7BFF)
val TalkingTeal = Color(0xFF16B8A6)

private val Ts6LightColors = lightColorScheme(
    primary = DeepSeekBlue,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE6ECFF),
    onPrimaryContainer = Color(0xFF142868),
    secondary = TalkingTeal,
    onSecondary = Color.White,
    background = Color(0xFFF6F8FC),
    onBackground = Color(0xFF121826),
    surface = Color.White,
    onSurface = Color(0xFF121826),
    surfaceVariant = Color(0xFFEBF0FA),
    onSurfaceVariant = Color(0xFF5A6B84),
    outline = Color(0xFFD5DDEF),
    error = Color(0xFFE5484D),
)

private val Ts6DarkColors = darkColorScheme(
    primary = DeepSeekBlueLight,
    onPrimary = Color.White,
    primaryContainer = Color(0xFF1F2F63),
    onPrimaryContainer = Color(0xFFDCE4FF),
    secondary = Color(0xFF2EC4B6),
    onSecondary = Color(0xFF06201D),
    background = Color(0xFF0D111A),
    onBackground = Color(0xFFEDF2FA),
    surface = Color(0xFF151C29),
    onSurface = Color(0xFFEDF2FA),
    surfaceVariant = Color(0xFF1F2A3E),
    onSurfaceVariant = Color(0xFF9EB0CC),
    outline = Color(0xFF2D3B54),
    error = Color(0xFFFF5C77),
)

@Composable
fun Ts6Theme(
    darkTheme: Boolean = false,
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) Ts6DarkColors else Ts6LightColors,
        content = content,
    )
}
