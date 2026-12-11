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
    ORIGINAL("原色", false, 0xfffefa, 0xe5e8e3, 0x242a28, 0x28598a, 0xdce9f2, 0x515d56, 0xc4cbc7),
    PROOF("校样", false, 0xfffcf7, 0xe7e4df, 0x302723, 0x993a32, 0xf3e4db, 0x68564e, 0xd1bfb5),
    QUEST("河谷远征", false, 0xfaf9ec, 0xdae2cc, 0x25392d, 0x355e48, 0xdfe8c9, 0x526452, 0xc1cbb5),
    PIXEL("掌机存档", false, 0xedf4e5, 0xd4ded9, 0x253e44, 0x344e6a, 0xccdfc0, 0x4d6364, 0xb3c5ba);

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
