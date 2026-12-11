package cn.yuegou.app

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.Role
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
    ReadTheme.entries.find { it.name == this[themeKey] } ?: ReadTheme.ORIGINAL,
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
        pageTones = if (theme.dark) cn.yuegou.engine.PdfPageTones(theme.scheme.surface.toArgb(), theme.scheme.onSurface.toArgb()) else null,
    )
    fun applyTo(view: PdfView) = view.setDisplayStyle(displayStyle)
}

internal val LocalReadAppearance = staticCompositionLocalOf { ReadAppearance(ReadTheme.ORIGINAL, false) }
private val LocalOpenAppearance = staticCompositionLocalOf<() -> Unit> { {} }

@Composable
internal fun AppearanceButton() {
    TextButton(onClick = LocalOpenAppearance.current) { Text("外观") }
}

@Composable
internal fun AppearanceHost(activity: ComponentActivity, appearance: ReadAppearance, setTheme: (ReadTheme) -> Unit,
                            setWarm: (Boolean) -> Unit, content: @Composable () -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    val theme = appearance.theme
    SideEffect {
        WindowCompat.getInsetsController(activity.window, activity.window.decorView).apply {
            isAppearanceLightStatusBars = !theme.dark
            isAppearanceLightNavigationBars = !theme.dark
        }
    }
    CompositionLocalProvider(LocalReadAppearance provides appearance, LocalOpenAppearance provides { open = true }) {
        MaterialTheme(colorScheme = theme.scheme) {
            content()
            if (open) AlertDialog(onDismissRequest = { open = false }, title = { Text("阅读外观") }, text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Column(Modifier.selectableGroup()) {
                        for (option in ReadTheme.entries) Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(option == theme, role = Role.RadioButton,
                                onClick = { setTheme(option) }), verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = option == theme, onClick = null)
                            Text(option.label, Modifier.padding(start = 12.dp))
                        }
                    }
                    HorizontalDivider()
                    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).toggleable(appearance.warm, role = Role.Switch,
                        onValueChange = setWarm), verticalAlignment = Alignment.CenterVertically) {
                        Text("暖色护眼", Modifier.weight(1f)); Switch(appearance.warm, onCheckedChange = null)
                    }
                    Text("校色时请选择原色并关闭护眼。导出和打印始终保留原色。", style = MaterialTheme.typography.bodySmall)
                }
            }, confirmButton = { TextButton(onClick = { open = false }) { Text("完成") } })
        }
    }
}
