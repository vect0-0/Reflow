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
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role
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

internal data class LibraryStyle(val name: String = "研码文库", val skin: Skin = Skin.PINE)
private val skinKey = stringPreferencesKey("librarySkin")
private val titleKey = stringPreferencesKey("libraryTitle")
internal fun Preferences.libraryStyle(): LibraryStyle {
    val id = this[skinKey]
    val skin = Skin.entries.find { it.name == id } ?: Skin.PINE
    return LibraryStyle(this[titleKey] ?: "研码文库", skin)
}
internal fun validTitle(raw: String) = titleLength(raw) in 1..12
private fun titleLength(raw: String): Int {
    val value = raw.trim()
    if (value.length > 512 || value.any { it.isISOControl() }) return -1

    val it = BreakIterator.getCharacterInstance()
    it.setText(value)
    var start = it.first()
    var count = 0
    while (true) {
        val end = it.next()
        if (end == BreakIterator.DONE) return count
        if (value.substring(start,end).any { ch -> !ch.isWhitespace() && ch.category !in
                setOf(CharCategory.FORMAT, CharCategory.NON_SPACING_MARK, CharCategory.ENCLOSING_MARK) }) count++
        start = end
    }
}

@Composable internal fun LibraryTheme(style: LibraryStyle, content: @Composable () -> Unit) {
    val skin = style.skin
    val scheme = remember(skin) {
        val base = if (skin == Skin.STARS) darkColorScheme() else lightColorScheme()
        base.copy(primary = skin.accent, onPrimary = if (skin == Skin.STARS) skin.paper else Color.White,
            secondaryContainer = skin.soft, onSecondaryContainer = skin.accent, primaryContainer = skin.soft,
            onPrimaryContainer = skin.accent, background = skin.paper, surface = skin.paper,
            outlineVariant = lerp(skin.paper, skin.ink, .14f), outline = lerp(skin.paper, skin.ink, .52f),
            surfaceContainer = lerp(skin.paper, skin.ink, .035f),
            surfaceContainerHigh = lerp(skin.paper, skin.ink, .075f),
            surfaceContainerHighest = lerp(skin.paper, skin.ink, .10f),
            surfaceTint = skin.accent,
            onSurface = if (skin == Skin.STARS) Color(0xffeef2f5) else if (skin == Skin.CITY) Color(0xff352526) else Color(0xff1c2925),
            onSurfaceVariant = when (skin) {
                Skin.PINE -> Color(0xff54655f)
                Skin.STARS -> Color(0xffbac4ce)
                Skin.CITY -> Color(0xff725b53)
            })
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

@Composable internal fun Glyph(id: Int, label: String? = null) = Icon(painterResource(id), label, Modifier.size(21.dp))
@Composable internal fun Action(id: Int, label: String, click: () -> Unit) {
    IconButton(click) { Glyph(id, label) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun DecorSheet(style: LibraryStyle, change: (LibraryStyle) -> Unit, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val length = remember(style.name) { titleLength(style.name) }
    val valid = length in 1..12
    UiSheet("装扮文库", close, closeLabel = "取消试用", dismissible = !saving, footer = {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            FilledTonalButton(close, Modifier.weight(1f).heightIn(min = 48.dp), enabled = !saving,
                shape = RoundedCornerShape(8.dp), contentPadding = PaddingValues(8.dp)) { Text("取消") }
            Button({

                saving = true
                scope.launch {
                    try {
                        context.settings.edit {
                            it[titleKey] = style.name.trim()
                            it[skinKey] = style.skin.name
                        }
                        close()
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { failed = true }
                    finally { saving = false }
                }
            }, Modifier.weight(1.85f).heightIn(min = 48.dp), enabled = valid && !saving,
                shape = RoundedCornerShape(8.dp)) { Text(if (failed) "重试" else "应用") }
        }
    }) {
        val colors = MaterialTheme.colorScheme
        OutlinedTextField(style.name, { change(style.copy(name = it)) }, Modifier.fillMaxWidth(),
            enabled = !saving, singleLine = true, label = { Text("馆名") }, isError = !valid,
            shape = RoundedCornerShape(8.dp), trailingIcon = {
                Text(if (length < 0) "过长" else "$length / 12", Modifier.padding(horizontal = 10.dp),
                    color = if (valid) colors.onSurfaceVariant else colors.error, fontSize = 13.sp)
            })
        if (!valid) Text("请输入 1 至 12 个可见字符", color = colors.error, fontSize = 13.sp)
        Text("书架皮肤", Modifier.padding(top = 16.dp, bottom = 6.dp), color = colors.onSurfaceVariant, fontSize = 14.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Skin.entries.forEach { skin ->
                val active = style.skin == skin
                val shape = RoundedCornerShape(8.dp)
                Column(Modifier.weight(1f).selectable(active, enabled = !saving, role = Role.RadioButton) {
                    change(style.copy(skin = skin))
                }, horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(Modifier.fillMaxWidth().height(86.dp).border(2.dp,
                        if (active) colors.primary else Color.Transparent, shape).padding(4.dp).clip(shape)) {
                        Image(painterResource(skin.art), null, Modifier.matchParentSize(), contentScale = ContentScale.Crop)
                        if (active) Icon(painterResource(R.drawable.lc_check), null, Modifier.align(Alignment.TopEnd)
                            .padding(6.dp).size(22.dp).background(colors.primary, androidx.compose.foundation.shape.CircleShape)
                            .padding(3.dp), tint = colors.onPrimary)
                    }
                    Text(skin.title, color = if (active) colors.primary else colors.onSurface,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Normal)
                }
            }
        }
        if (failed) Text("未能保存，请重试", color = colors.error)
    }
}


internal val PlankHeight = 11.dp

@Composable internal fun Plank(style: LibraryStyle) {
    val skin = style.skin
    Box(Modifier.fillMaxWidth().height(PlankHeight).shadow(3.dp)
        .background(Brush.verticalGradient(0f to skin.edge, .3f to skin.edge, .33f to skin.wood, 1f to skin.wood.copy(alpha=.8f))))
}

@Composable internal fun Binding(name: String, detail: String, seed: String, modifier: Modifier, pattern: Int? = null) {
    val palette = listOf(0xff075653,0xff214291,0xffa13724,0xff602a80,0xff653125,0xff216b58)
    val index = pattern ?: Math.floorMod(seed.hashCode(),palette.size)
    Box(modifier.shadow(5.dp, RoundedCornerShape(2.dp)).background(Color(palette[index]))) {
        Canvas(Modifier.matchParentSize()) {
            val w = size.width
            val h = size.height
            drawLine(Color.White.copy(alpha=.25f),Offset(w*.06f,0f),Offset(w*.06f,h),2f)
            when (index % 3) {
                1 -> repeat(4) { layer ->
                    val mid = h * (.86f - layer * .102f)
                    val face = Path().apply {
                        moveTo(.12f*w, mid); lineTo(.52f*w, mid-.125f*h)
                        lineTo(.92f*w, mid); lineTo(.52f*w, mid+.14f*h); close()
                    }
                    drawPath(face, listOf(Color(0xff95bbed), Color(0xffffe9aa),
                        Color(0xffe85032), Color(0xfffff6db))[layer])
                    drawCircle(Color(0xff192752), w*.115f, Offset(.52f*w, mid))
                    drawCircle(Color(0xfff5b135), w*.064f, Offset(.52f*w, mid))
                }
                2 -> {
                    val nodes = List(16) { i ->
                        val angle = i * PI / 8
                        Offset(w * (.52f + .405f * cos(angle).toFloat()), h * (.73f + .25f * sin(angle).toFloat()))
                    }
                    nodes.forEachIndexed { i, pt ->
                        for (jump in listOf(1, 4, 6)) drawLine(Color(0x55fff2d6), pt, nodes[(i+jump)%16], w*.004f)
                        drawCircle(Color(0xffffd699), w*.012f, pt)
                    }
                }
                else -> repeat(21) { i ->
                    val line = Path()
                    for (j in 0..40) {
                        val t = j / 40f
                        val y = .73f + .17f * sin(t*5f+i*.13f) + .05f * cos(i*.3f+t*8f)
                        if (j == 0) line.moveTo(0f,h*y) else line.lineTo(w*t,h*y)
                    }
                    drawPath(line,Color(0x80bce8cf),style = androidx.compose.ui.graphics.drawscope.Stroke(w*.004f))
                }
            }
        }
        Column(Modifier.fillMaxHeight(.58f).fillMaxWidth()

            .padding(start = 8.dp, end = 3.dp, top = 8.dp)) {
            Text(name, Modifier.weight(1f, fill = false), color=Color.White, fontWeight=FontWeight.Bold,
                fontSize=15.sp, lineHeight=18.sp, maxLines=2, overflow=TextOverflow.Ellipsis)
            Text(detail, color=Color(0xffffe19a), fontSize=11.sp,lineHeight=14.sp,maxLines=1,overflow=TextOverflow.Ellipsis)
        }
    }
}
