package io.github.mans230.rdpmonitor.ui.theme

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontVariation
import io.github.mans230.rdpmonitor.R
import androidx.compose.ui.unit.sp

val Ground: Color @Composable get() = MaterialTheme.colorScheme.background
val Panel: Color @Composable get() = MaterialTheme.colorScheme.surface
val Rule: Color @Composable get() = MaterialTheme.colorScheme.outline
val Muted: Color @Composable get() = MaterialTheme.colorScheme.onSurfaceVariant
val Signal: Color @Composable get() = MaterialTheme.colorScheme.onSurface
val Accent = Color(0xFFE55228)
val Warning: Color @Composable get() = if (LocalDarkAppearance.current) Color(0xFFE0A052) else Color(0xFFB4691A)
val MonoFont = FontFamily(Font(R.font.geistmono))
val Tray: Color @Composable get() = MaterialTheme.colorScheme.surfaceContainer
val InputRule: Color @Composable get() = if (LocalDarkAppearance.current) Color(0xFF41423D) else Color(0xFFD6D8D3)
val LocalDarkAppearance = staticCompositionLocalOf { true }
val LocalToggleAppearance = staticCompositionLocalOf<() -> Unit> { {} }
@OptIn(androidx.compose.ui.text.ExperimentalTextApi::class)
val InterfaceFont = FontFamily(
    Font(R.font.geist, FontWeight.Normal, variationSettings = FontVariation.Settings(FontVariation.weight(400))),
    Font(R.font.geist, FontWeight.Medium, variationSettings = FontVariation.Settings(FontVariation.weight(500))),
    Font(R.font.geist, FontWeight.SemiBold, variationSettings = FontVariation.Settings(FontVariation.weight(600))),
    Font(R.font.geist, FontWeight.Bold, variationSettings = FontVariation.Settings(FontVariation.weight(700))))
val ReadingStyle = TextStyle(fontFamily = InterfaceFont, fontFeatureSettings = "tnum")

@Composable fun RdpTheme(content: @Composable () -> Unit) {
    val preferences = LocalContext.current.getSharedPreferences("appearance", android.content.Context.MODE_PRIVATE)
    var dark by remember { mutableStateOf(preferences.getBoolean("dark", true)) }
    val ground = if (dark) Color(0xFF121311) else Color(0xFFF1EFE9)
    val panel = if (dark) Color(0xFF252722) else Color(0xFFFCFBF8)
    val ink = if (dark) Color(0xFFF2F0EA) else Color(0xFF161A19)
    val muted = if (dark) Color(0xFF9A9C94) else Color(0xFF63675F)
    val tray = if (dark) Color(0xFF232520) else Color(0xFFE8E8E2)
    val rule = if (dark) Color(0xFF42443D) else Color(0xFFD2D4CC)
    val raised = if (dark) Color(0xFF33362F) else Color(0xFFE3E5DE)
    val scheme = (if (dark) darkColorScheme() else lightColorScheme()).copy(
        primary = Accent, onPrimary = Color(0xFFFFF6F2), background = ground, onBackground = ink,
        surface = panel, onSurface = ink, onSurfaceVariant = muted, surfaceVariant = tray,
        secondary = ink, onSecondary = ground, tertiary = ink, onTertiary = ground,
        primaryContainer = raised, onPrimaryContainer = ink, secondaryContainer = raised, onSecondaryContainer = ink,
        tertiaryContainer = raised, onTertiaryContainer = ink, outline = rule, outlineVariant = rule,
        surfaceTint = Color.Transparent, surfaceDim = ground, surfaceBright = raised,
        surfaceContainerLowest = panel, surfaceContainerLow = tray, surfaceContainer = tray,
        surfaceContainerHigh = tray, surfaceContainerHighest = raised,
        inverseSurface = ink, inverseOnSurface = ground, inversePrimary = ground,
        error = if (dark) Color(0xFFEE7B66) else Color(0xFFB3341E), onError = Color.White, errorContainer = tray, onErrorContainer = ink)
    val view = LocalView.current
    SideEffect {
        (view.context as? android.app.Activity)?.window?.let { window ->
            androidx.core.view.WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = !dark; isAppearanceLightNavigationBars = !dark
            }
        }
    }
    MaterialTheme(colorScheme = scheme,
        shapes = Shapes(extraSmall = RoundedCornerShape(6.dp), small = RoundedCornerShape(6.dp),
            medium = RoundedCornerShape(18.dp), large = RoundedCornerShape(28.dp), extraLarge = RoundedCornerShape(28.dp)),
        typography = Typography(titleLarge = TextStyle(fontFamily = InterfaceFont, fontSize = 23.sp, fontWeight = FontWeight.SemiBold),
            titleMedium = TextStyle(fontFamily = InterfaceFont, fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
            bodyLarge = TextStyle(fontFamily = InterfaceFont, fontSize = 14.sp, lineHeight = 21.sp), bodyMedium = TextStyle(fontFamily = InterfaceFont, fontSize = 13.sp, lineHeight = 19.sp),
            bodySmall = TextStyle(fontFamily = InterfaceFont, fontSize = 12.sp, lineHeight = 17.sp),
            labelLarge = TextStyle(fontFamily = InterfaceFont, fontSize = 14.sp, fontWeight = FontWeight.Medium)),
        content = { CompositionLocalProvider(LocalContentColor provides ink, LocalDarkAppearance provides dark,
            io.github.mans230.rdpmonitor.ui.components.LocalMotionEnabled provides io.github.mans230.rdpmonitor.ui.components.systemMotionEnabled(),
            LocalToggleAppearance provides { dark = !dark; preferences.edit().putBoolean("dark", dark).apply() }) { content() } })
}
