package dev.easytouch.rv.desktop

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val CoolCyan = Color(0xFF4CC9F0)
val CoolCyanDark = Color(0xFF0077B6)
val HeatAmber = Color(0xFFFF7B54)
val HeatAmberDark = Color(0xFFD64522)
val BleEmerald = Color(0xFF3DD598)
val CloudViolet = Color(0xFF9B8CFF)
val WarnGold = Color(0xFFF4C430)
val FaultRed = Color(0xFFFF5C72)

private val RvNightColorScheme = darkColorScheme(
    primary = CoolCyan,
    onPrimary = Color(0xFF06202C),
    primaryContainer = Color(0xFF14384B),
    onPrimaryContainer = Color(0xFFC9F1FF),
    secondary = HeatAmber,
    onSecondary = Color(0xFF2B0E05),
    secondaryContainer = Color(0xFF472014),
    onSecondaryContainer = Color(0xFFFFD8CC),
    tertiary = BleEmerald,
    onTertiary = Color(0xFF062417),
    background = Color(0xFF0D131A),
    onBackground = Color(0xFFF0F6FC),
    surface = Color(0xFF131C26),
    onSurface = Color(0xFFF0F6FC),
    surfaceVariant = Color(0xFF1B2735),
    onSurfaceVariant = Color(0xFF9DB2C7),
    outline = Color(0xFF2D3E52),
    error = FaultRed,
    onError = Color(0xFF3B050F),
    errorContainer = Color(0xFF4D1420),
    onErrorContainer = Color(0xFFFFD9DE),
)

private val RvDayColorScheme = lightColorScheme(
    primary = CoolCyanDark,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD6F3FF),
    onPrimaryContainer = Color(0xFF002638),
    secondary = HeatAmberDark,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFFFE0D6),
    onSecondaryContainer = Color(0xFF3E1004),
    tertiary = Color(0xFF0E8F5B),
    background = Color(0xFFF4F7FA),
    onBackground = Color(0xFF121B24),
    surface = Color.White,
    onSurface = Color(0xFF121B24),
    surfaceVariant = Color(0xFFE7EEF5),
    onSurfaceVariant = Color(0xFF4B5D70),
    outline = Color(0xFFC2D0DE),
    error = Color(0xFFC92A42),
)

@Composable
fun DesktopEasyTouchTheme(
    darkOverride: Boolean? = null,
    content: @Composable () -> Unit,
) {
    val useDark = darkOverride ?: isSystemInDarkTheme()
    MaterialTheme(
        colorScheme = if (useDark) RvNightColorScheme else RvDayColorScheme,
        content = content,
    )
}
