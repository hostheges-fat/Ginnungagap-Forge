package com.hoeteam.opendroidchat.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * Asitdo's visual language pairs quiet blue with warm neutral surfaces.
 * Blue remains the interaction color; muted clay is reserved for secondary
 * semantic emphasis rather than being used as decoration everywhere.
 */
private val LightColorScheme = lightColorScheme(
    primary = Color(0xFF4968A8),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFE8EEF9),
    onPrimaryContainer = Color(0xFF263D67),
    secondary = Color(0xFF657286),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFEFF4FD),
    onSecondaryContainer = Color(0xFF26364D),
    tertiary = Color(0xFF66758A),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFEEF1F5),
    onTertiaryContainer = Color(0xFF344252),
    error = Color(0xFFBA1A1A),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFEDEA),
    onErrorContainer = Color(0xFF7A1E18),
    background = Color(0xFFFFFFFF),
    onBackground = Color(0xFF222833),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF222833),
    surfaceVariant = Color(0xFFF1F4F8),
    onSurfaceVariant = Color(0xFF616B79),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF8FAFC),
    surfaceContainer = Color(0xFFF3F5F8),
    surfaceContainerHigh = Color(0xFFEAEFF5),
    surfaceContainerHighest = Color(0xFFE1E7EF),
    outline = Color(0xFF909BAA),
    outlineVariant = Color(0xFFDDE2E8)
)

private val DarkColorScheme = darkColorScheme(
    primary = Color(0xFFA9BFE9),
    onPrimary = Color(0xFF1C345D),
    primaryContainer = Color(0xFF2C4267),
    onPrimaryContainer = Color(0xFFDCE6FA),
    secondary = Color(0xFFBBC5D2),
    onSecondary = Color(0xFF2B3542),
    secondaryContainer = Color(0xFF333333),
    onSecondaryContainer = Color(0xFFF1F1F1),
    tertiary = Color(0xFFBBC6D4),
    onTertiary = Color(0xFF253141),
    tertiaryContainer = Color(0xFF2B323B),
    onTertiaryContainer = Color(0xFFE3E9F0),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF0F0F0F),
    onBackground = Color(0xFFECECEC),
    surface = Color(0xFF242424),
    onSurface = Color(0xFFF0F0F0),
    surfaceVariant = Color(0xFF2A2A2A),
    onSurfaceVariant = Color(0xFFBDBDBD),
    surfaceContainerLowest = Color(0xFF1A1A1A),
    surfaceContainerLow = Color(0xFF282828),
    surfaceContainer = Color(0xFF2C2C2C),
    surfaceContainerHigh = Color(0xFF353535),
    surfaceContainerHighest = Color(0xFF3D3D3D),
    outline = Color(0xFF858585),
    outlineVariant = Color(0xFF414141)
)

@Composable
fun OpenDroidChatTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit
) {
    // Keep Asitdo's palette consistent between devices. Wallpaper-derived colors
    // remain opt-in future work rather than silently replacing the product identity.
    val colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme
    MaterialTheme(colorScheme = colorScheme, typography = Typography, content = content)
}
