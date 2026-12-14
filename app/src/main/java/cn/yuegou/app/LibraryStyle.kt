package cn.yuegou.app

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import cn.yuegou.storage.*
import kotlinx.coroutines.*
import android.icu.text.BreakIterator
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.draw.shadow
import androidx.datastore.preferences.core.*
import kotlin.math.*

internal enum class Skin(val title: String, val art: Int, val ink: Color, val accent: Color,
    val paper: Color, val soft: Color, val wood: Color, val edge: Color) {
    PINE("松间", R.drawable.pine, Color(0xff153e37), Color(0xff145f50),
        Color(0xfffdfcf8), Color(0xffdcece4), Color(0xffc69a68), Color(0xfff4d7ad)),
    STARS("星台", R.drawable.stars, Color(0xfff6e6bf), Color(0xffffce86),
        Color(0xff151f2d), Color(0xff443a32), Color(0xff4c5360), Color(0xff948875)),
    CITY("晴窗", R.drawable.city, Color(0xff772d20), Color(0xffad3824),
        Color(0xfffffaf0), Color(0xffffdfca), Color(0xffba6035), Color(0xffedaa63))
}

internal data class LibraryStyle(val name: String = "研码文库", val skin: Skin? = Skin.PINE, val simple: Boolean = false)
private val skinKey = stringPreferencesKey("librarySkin")
private val titleKey = stringPreferencesKey("libraryTitle")
private val simpleKey = booleanPreferencesKey("librarySimple")
internal fun Preferences.libraryStyle(): LibraryStyle {
    val id = this[skinKey]
    val skin = if (id == "LEGACY" || (id == null && this[themeKey] != null)) null
        else Skin.entries.find { it.name == id } ?: Skin.PINE
    return LibraryStyle(this[titleKey] ?: "研码文库", skin, this[simpleKey] ?: false)
}
internal fun validTitle(raw: String): Boolean {
    val value = raw.trim()
    if (value.isEmpty() || value.length > 512 || value.any { it.isISOControl() }) return false
    val it = BreakIterator.getCharacterInstance()
    it.setText(value)
    var start = it.first()
    var count = 0
    while (true) {
        val end = it.next()
        if (end == BreakIterator.DONE) return count in 1..12
        if (value.substring(start,end).any { ch -> !ch.isWhitespace() && ch.category !in
                setOf(CharCategory.FORMAT, CharCategory.NON_SPACING_MARK, CharCategory.ENCLOSING_MARK) }) count++
        start = end
    }
}

@Composable internal fun LibraryTheme(style: LibraryStyle, content: @Composable () -> Unit) {
    val skin = style.skin
    val scheme = if (skin == null) MaterialTheme.colorScheme else {
        val base = if (skin == Skin.STARS) darkColorScheme() else lightColorScheme()
        base.copy(primary = skin.accent, onPrimary = if (skin == Skin.STARS) skin.paper else Color.White,
            secondaryContainer = skin.soft, onSecondaryContainer = skin.accent, primaryContainer = skin.soft,
            onPrimaryContainer = skin.accent, background = skin.paper, surface = skin.paper,
            onSurface = if (skin == Skin.STARS) Color(0xffeef2f5) else if (skin == Skin.CITY) Color(0xff352526) else Color(0xff1c2925))
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

@Composable internal fun Glyph(id: Int, label: String? = null) = Icon(painterResource(id), label, Modifier.size(21.dp))
@Composable internal fun Action(id: Int, label: String, click: () -> Unit) {
    IconButton(click) { Glyph(id, label) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun DecorSheet(style: LibraryStyle, change: (LibraryStyle) -> Unit, close: () -> Unit, settings: () -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val valid = remember(style.name) { validTitle(style.name) }
    ModalBottomSheet({ if (!saving) close() }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.padding(horizontal = 20.dp).verticalScroll(rememberScrollState()).imePadding(),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("装扮文库", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                Action(R.drawable.lc_x, "取消试用") { if (!saving) close() }
            }
            OutlinedTextField(style.name, { change(style.copy(name = it)) }, Modifier.fillMaxWidth(),
                enabled = !saving, singleLine = true, label = { Text("馆名 · 1–12 个字") }, isError = !valid)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Skin.entries.forEach { skin ->
                    Column(Modifier.weight(1f).clickable(enabled = !saving) { change(style.copy(skin = skin)) },
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        Image(painterResource(skin.art), null, Modifier.fillMaxWidth().height(76.dp), contentScale = ContentScale.Crop)
                        Text(skin.title)
                        RadioButton(style.skin == skin, { change(style.copy(skin = skin)) }, enabled = !saving)
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("简洁模式", Modifier.weight(1f))
                Switch(style.simple, { change(style.copy(simple = it)) }, enabled = !saving)
            }
            TextButton({ change(style.copy(skin = null)) }, enabled = !saving) { Text("沿用阅读外观") }
            if (failed) Text("未能保存，请重试", color = MaterialTheme.colorScheme.error)
            Button({
                saving = true
                scope.launch {
                    try {
                        context.settings.edit {
                            it[titleKey] = style.name.trim()
                            it[skinKey] = style.skin?.name ?: "LEGACY"
                            it[simpleKey] = style.simple
                        }
                        close()
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { failed = true }
                    finally { saving = false }
                }
            }, Modifier.fillMaxWidth(), enabled = valid && !saving) { Text(if (failed) "重试" else "应用") }
            TextButton({ close(); settings() }, enabled = !saving) { Text("设置 · 来源目录与阅读偏好") }
        }
    }
}

@Composable internal fun Plank(style: LibraryStyle) {
    val skin = style.skin
    if (skin != null && !style.simple) Box(Modifier.fillMaxWidth().height(11.dp).shadow(3.dp)
        .background(Brush.verticalGradient(0f to skin.edge, .3f to skin.edge, .33f to skin.wood, 1f to skin.wood.copy(alpha=.8f))))
    else HorizontalDivider()
}

@Composable internal fun Binding(name: String, detail: String, seed: String, modifier: Modifier, ribbon: Boolean = false) {
    val palette = listOf(0xff075653,0xff214291,0xffa13724,0xff602a80,0xff653125,0xff216b58)
    val index = Math.floorMod(seed.hashCode(),palette.size)
    Box(modifier.shadow(5.dp, RoundedCornerShape(2.dp)).background(Color(palette[index]))) {
        Canvas(Modifier.matchParentSize()) {
            val w = size.width
            val h = size.height
            drawLine(Color.White.copy(alpha=.25f),Offset(w*.06f,0f),Offset(w*.06f,h),2f)
            for (i in 0..20) {
                val line = Path()
                for (j in 0..40) {
                    val t = j / 40f
                    val y = if (index % 2 == 0) .76f + .17f * sin(t*5f+i*.09f) else .62f + .28f * abs(t - i/20f)
                    if (j == 0) line.moveTo(0f,h*y) else line.lineTo(w*t,h*y)
                }
                drawPath(line,Color(0x9affdf9c),style = androidx.compose.ui.graphics.drawscope.Stroke(1.1f))
            }
            if (ribbon) drawPath(Path().apply {
                moveTo(.80f*w,0f); lineTo(.80f*w,.21f*h); lineTo(.86f*w,.16f*h)
                lineTo(.92f*w,.21f*h); lineTo(.92f*w,0f); close()
            },Color(0xffffca66))
        }
        Column(Modifier.padding(start=9.dp,end=if (ribbon) 19.dp else 5.dp,top=10.dp)) {
            Text(name, color=Color.White, fontWeight=FontWeight.Bold, fontSize=15.sp, lineHeight=18.sp, maxLines=2,overflow=TextOverflow.Ellipsis)
            Text(detail, color=Color(0xffffe19a), fontSize=11.sp,maxLines=1,overflow=TextOverflow.Ellipsis)
        }
    }
}
