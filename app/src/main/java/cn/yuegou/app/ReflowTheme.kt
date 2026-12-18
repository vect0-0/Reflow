package cn.yuegou.app

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance

internal enum class ReadTheme(
    val label: String, val dark: Boolean, paper: Int, desk: Int, ink: Int,
    accent: Int, wash: Int, secondaryInk: Int, line: Int,
) {
    ORIGINAL("原色", false, 0xffffff, 0xe5e8e3, 0x192d29, 0x13665b, 0xe2eee9, 0x515d56, 0xd8dedb),
    PROOF("暖白", false, 0xfcf8f0, 0xeeeae1, 0x1a2f2a, 0x13665b, 0xe2eee9, 0x57635f, 0xe1e0d7),
    QUEST("河谷远征", false, 0xfaf9ec, 0xdae2cc, 0x25392d, 0x355e48, 0xdfe8c9, 0x526452, 0xc1cbb5),
    PIXEL("浅绿", false, 0xe7f0e3, 0xd4ded9, 0x193a30, 0x13665b, 0xc3dfd0, 0x465e50, 0xb3c5ba),
    NIGHT("深灰", true, 0x192125, 0x222e31, 0xe9eeec, 0xffce88, 0x52422c, 0xc0ccc8, 0x354345);

    private fun rgb(value: Int) = Color(value or 0xff000000.toInt())
    val deskColor = rgb(desk)
    val accentColor = rgb(accent)
    val scheme = (if (dark) darkColorScheme() else lightColorScheme()).let { base ->
        val paperColor = rgb(paper)
        val foreground = rgb(ink)
        val container = rgb(wash)
        val onAccent = if (accentColor.luminance() > 0.179f) Color.Black else Color.White
        base.copy(
            primary = accentColor, onPrimary = onAccent, primaryContainer = container, onPrimaryContainer = foreground,
            secondary = accentColor, onSecondary = onAccent, secondaryContainer = container, onSecondaryContainer = foreground,
            tertiary = accentColor, onTertiary = onAccent, tertiaryContainer = container, onTertiaryContainer = foreground,
            background = paperColor, onBackground = foreground, surface = paperColor, onSurface = foreground,
            surfaceTint = accentColor, surfaceVariant = container, onSurfaceVariant = rgb(secondaryInk),
            surfaceContainerLowest = paperColor, surfaceContainerLow = lerp(paperColor, deskColor, .3f),
            surfaceContainer = lerp(paperColor, deskColor, .6f), surfaceContainerHigh = deskColor,
            surfaceContainerHighest = container, outline = rgb(secondaryInk), outlineVariant = rgb(line),
            inverseSurface = foreground, inverseOnSurface = paperColor, inversePrimary = container,
        )
    }
}
