package anyfree.tools.wlan.ui

import android.app.Activity
import android.graphics.drawable.ColorDrawable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowInsetsControllerCompat

/**
 * 一套语义色板，深浅两套值。界面只认语义（Ink 是主文字/主按钮底，
 * OnInk 是压在 Ink 上的字），不直接写死黑白，系统切深色整页跟着切。
 */
data class Palette(
    val ink: Color,
    val onInk: Color,
    val muted: Color,
    val background: Color,
    val card: Color,
    val line: Color,
    val chip: Color,
    val track: Color,
    val faint: Color,
    val primary: Color,
    val onPrimary: Color,
    val orange: Color,
    val warmText: Color,
    val danger: Color
)

private val LightPalette = Palette(
    ink = Color(0xFF111113),
    onInk = Color.White,
    muted = Color(0xFF626267),
    background = Color(0xFFF4F4F5),
    card = Color.White,
    line = Color(0xFFE6E6E9),
    chip = Color(0xFFEDEDF0),
    track = Color(0xFFC2C2C8),
    faint = Color(0xFF727278),
    primary = Color(0xFF19191C),
    onPrimary = Color.White,
    orange = Color(0xFFCB7711),
    warmText = Color(0xFF854700),
    danger = Color(0xFFB3261E)
)

private val DarkPalette = Palette(
    ink = Color(0xFFF7F7F8),
    onInk = Color(0xFF111113),
    muted = Color(0xFFBDBDC4),
    background = Color(0xFF101012),
    card = Color(0xFF1C1C1F),
    line = Color(0xFF343438),
    chip = Color(0xFF303034),
    track = Color(0xFF626269),
    faint = Color(0xFFA0A0A7),
    primary = Color(0xFFEDEDF0),
    onPrimary = Color(0xFF111113),
    orange = Color(0xFFFFC168),
    warmText = Color(0xFFFFCE89),
    danger = Color(0xFFF2B8B5)
)

val LocalPalette = staticCompositionLocalOf { LightPalette }

val Ink: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.ink
val OnInk: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.onInk
val Muted: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.muted
val Background: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.background
val Card: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.card
val Line: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.line
val Chip: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.chip
val Track: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.track
val Faint: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.faint
val Primary: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.primary
val OnPrimary: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.onPrimary
val Orange: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.orange
val WarmText: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.warmText
val Danger: Color @Composable @ReadOnlyComposable get() = LocalPalette.current.danger

@Composable
fun AnyFreeTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    val palette = if (dark) DarkPalette else LightPalette
    // Activity 接管 uiMode 变化不重建（见清单 configChanges），
    // values-night 主题不会重载：状态栏/导航栏图标明暗和窗口底色
    // 在这里跟着色板切，深色下不留深色图标压深底看不见。
    // 截图环境拿不到 Activity 就跳过，不冒充真机窗口。
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window
                ?: return@SideEffect
            val controller = WindowInsetsControllerCompat(window, view)
            controller.isAppearanceLightStatusBars = !dark
            controller.isAppearanceLightNavigationBars = !dark
            window.setBackgroundDrawable(
                ColorDrawable(palette.background.toArgb())
            )
        }
    }
    // Material 组件（输入框/开关/对话框）走 colorScheme，和语义色板对齐
    val scheme = (if (dark) darkColorScheme() else lightColorScheme()).copy(
        primary = palette.primary, onPrimary = palette.onPrimary,
        primaryContainer = palette.chip, onPrimaryContainer = palette.primary,
        secondary = palette.warmText, surfaceTint = palette.primary,
        background = palette.background, onBackground = palette.ink,
        surface = palette.card, onSurface = palette.ink,
        surfaceVariant = palette.chip, onSurfaceVariant = palette.muted,
        outline = palette.faint, outlineVariant = palette.line, error = palette.danger
    )
    val demand = rememberFrameDemand(view)
    CompositionLocalProvider(LocalPalette provides palette, LocalFrameDemand provides demand) {
        MaterialTheme(colorScheme = scheme, content = content)
    }
}
