package cn.yuegou.app

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.datastore.core.DataMigration
import androidx.datastore.preferences.core.*
import cn.yuegou.engine.PdfDisplayStyle
import cn.yuegou.engine.PdfView

internal val themeKey = stringPreferencesKey("appearanceTheme")
internal val warmKey = booleanPreferencesKey("appearanceWarm")
internal val legacyDarkKey = booleanPreferencesKey("dark")

private val retiredThemes = setOf("DIM", "REVIEW")
internal fun Preferences.readAppearance() = ReadAppearance(
    if (this[themeKey] == null) ReadTheme.PROOF
    else ReadTheme.entries.find { it.name == this[themeKey] } ?: ReadTheme.ORIGINAL,
    this[warmKey] ?: false,
)

internal fun migrateAppearance(prefs: Preferences, legacyWarm: Boolean): Preferences = prefs.toMutablePreferences().apply {
    if (this[themeKey] in retiredThemes || (this[themeKey] == null && this[legacyDarkKey] != null)) {
        this[themeKey] = ReadTheme.ORIGINAL.name
    }
    remove(legacyDarkKey)
    if (this[warmKey] == null) this[warmKey] = legacyWarm
}

internal class AppearanceMigration(private val context: Context) : DataMigration<Preferences> {
    override suspend fun shouldMigrate(currentData: Preferences) = currentData[warmKey] == null || currentData[legacyDarkKey] != null || currentData[themeKey] in retiredThemes
    override suspend fun migrate(currentData: Preferences) = migrateAppearance(currentData,
        context.getSharedPreferences("reader_ink", Context.MODE_PRIVATE).getBoolean("warm", false))
    override suspend fun cleanUp() = Unit // Other ink settings share the legacy file.
}

internal data class ReadAppearance(val theme: ReadTheme, val warm: Boolean) {
    val displayStyle = PdfDisplayStyle(
        desk = theme.deskColor.toArgb(), loadingText = theme.scheme.onSurface.toArgb(),
        selectionHandle = theme.accentColor.toArgb(), pageOverlay = if (warm) 0x2effac48 else 0,
        pageTones = if (theme == ReadTheme.ORIGINAL) null
            else cn.yuegou.engine.PdfPageTones(theme.scheme.surface.toArgb(), theme.scheme.onSurface.toArgb()),
    )
    fun applyTo(view: PdfView) = view.setDisplayStyle(displayStyle)
}

internal val LocalReadAppearance = staticCompositionLocalOf { ReadAppearance(ReadTheme.ORIGINAL, false) }
private val LocalSetTheme = staticCompositionLocalOf<(ReadTheme) -> Unit> { {} }
private val LocalSetWarm = staticCompositionLocalOf<(Boolean) -> Unit> { {} }

@Composable
internal fun PaperOptions(pdf: Boolean) {
    val appearance = LocalReadAppearance.current
    val change = LocalSetTheme.current
    val colors = MaterialTheme.colorScheme
    Text(if (pdf) "显示颜色" else "纸张", style = MaterialTheme.typography.labelLarge,
        color = colors.onSurfaceVariant, modifier = Modifier.padding(vertical = 12.dp))
    Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        val green = if (appearance.theme == ReadTheme.QUEST) ReadTheme.QUEST else ReadTheme.PIXEL
        for (theme in listOf(ReadTheme.ORIGINAL, ReadTheme.PROOF, green, ReadTheme.NIGHT)) {
            val selected = appearance.theme == theme
            val shape = RoundedCornerShape(8.dp)
            Box(Modifier.weight(1f).height(48.dp)
                .selectable(selected, role = Role.RadioButton) { change(theme) }
                .semantics { contentDescription = theme.label }
                .border(if (selected) 2.dp else 1.dp, if (selected) colors.primary else colors.outlineVariant, shape)
                .padding(3.dp).background(theme.scheme.surface, RoundedCornerShape(6.dp)),
                contentAlignment = Alignment.Center) {
                if (selected) CompositionLocalProvider(LocalContentColor provides theme.accentColor) {
                    Glyph(R.drawable.lc_check)
                }
            }
        }
    }
    HorizontalDivider(Modifier.padding(top = 18.dp))
    if (pdf) {
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp)
            .toggleable(appearance.warm, role = Role.Switch, onValueChange = LocalSetWarm.current),
            verticalAlignment = Alignment.CenterVertically) {
            Text("暖色护眼", Modifier.weight(1f))
            Switch(appearance.warm, onCheckedChange = null)
        }
        Text("仅改变屏幕显示，不影响原件与导出。", style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant)
    }
}

@Composable
internal fun AppearanceHost(activity: ComponentActivity, appearance: ReadAppearance, setTheme: (ReadTheme) -> Unit,
                            setWarm: (Boolean) -> Unit, content: @Composable () -> Unit) {
    val theme = appearance.theme
    SideEffect {
        WindowCompat.getInsetsController(activity.window, activity.window.decorView).apply {
            isAppearanceLightStatusBars = !theme.dark
            isAppearanceLightNavigationBars = !theme.dark
        }
    }
    CompositionLocalProvider(LocalReadAppearance provides appearance, LocalSetTheme provides setTheme,
        LocalSetWarm provides setWarm) {
        MaterialTheme(colorScheme = theme.scheme, content = content)
    }
}
