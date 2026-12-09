package cn.yuegou.app

import androidx.compose.material3.*
import androidx.compose.ui.graphics.Color

internal fun reflowPalette(dark: Boolean) = if (dark) darkColorScheme(
    primary = Color(0xFFB0C7FF), onPrimary = Color(0xFF112F62),
    primaryContainer = Color(0xFF293F67), onPrimaryContainer = Color(0xFFDFE8FF),
    secondaryContainer = Color(0xFF343F54), onSecondaryContainer = Color(0xFFDCE4F7),
    surface = Color(0xFF141A24), background = Color(0xFF141A24), onSurface = Color(0xFFE3E8F2),
    surfaceContainer = Color(0xFF202937), surfaceContainerHigh = Color(0xFF293343),
    onSurfaceVariant = Color(0xFFBEC8D9), outlineVariant = Color(0xFF445063),
) else lightColorScheme(
    primary = Color(0xFF405D98), onPrimary = Color.White,
    primaryContainer = Color(0xFFDCE5FA), onPrimaryContainer = Color(0xFF20365E),
    secondaryContainer = Color(0xFFE3E9F6), onSecondaryContainer = Color(0xFF344D78),
    surface = Color(0xFFF8F9FD), background = Color(0xFFF8F9FD), onSurface = Color(0xFF202B40),
    surfaceContainer = Color(0xFFEDF1F9), surfaceContainerHigh = Color(0xFFE4EAF6),
    onSurfaceVariant = Color(0xFF515F75), outlineVariant = Color(0xFFCED6E3),
)
