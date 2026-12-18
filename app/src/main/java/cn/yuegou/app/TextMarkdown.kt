package cn.yuegou.app

import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.yuegou.engine.InlineMark
import cn.yuegou.engine.ReadLine
import cn.yuegou.engine.ReaderMemory
import cn.yuegou.engine.ReaderPerf
import cn.yuegou.engine.TextDocument
import cn.yuegou.engine.TextLocation
import cn.yuegou.storage.BookFormat
import cn.yuegou.storage.ReadingMarks
import cn.yuegou.storage.TextBlock
import cn.yuegou.storage.TextKind
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlinx.coroutines.*
import ru.noties.jlatexmath.JLatexMathDrawable

@Composable
internal fun TextContents(s: ReadingText, doc: TextDocument, bookmarks: List<Int>, close: () -> Unit) {
    val context = LocalContext.current.applicationContext
    var unmapped by remember { mutableStateOf(emptyList<Pair<Long,Int>>()) }
    LaunchedEffect(s) {
        if (s.book.format == BookFormat.WEB) s.attempt {
            unmapped = withContext(Dispatchers.IO) { ReadingMarks(context).unmappedBookmarks(s.book.id) }
        }
    }
    var offset by remember { mutableIntStateOf(1) }
    var offsets by remember { mutableStateOf(listOf<Int>()) }
    val headings by produceState<List<Pair<Int,ReadLine>>?>(null,offset) {
        value = null
        value = withContext(Dispatchers.IO) {
            s.source.headingPages().filter { ensureActive(); it >= offset }.take(201).map { it to doc[it] }.toList()
        }
    }
    val current = s.list.firstVisibleItemIndex + 1
    var page by remember { mutableStateOf(current.toString()) }
    var tab by remember { mutableIntStateOf(if (s.book.format == BookFormat.TXT) 1 else 0) }
    fun navigate(p: Int) {
        s.jump(TextLocation(p))
        close()
    }
    UiSheet("文档导航", close, scroll = false, footer = {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Glyph(R.drawable.lc_book_open)
            Text("跳转到段落", Modifier.weight(1f).padding(horizontal = 10.dp), style = MaterialTheme.typography.bodyMedium)
            OutlinedTextField(page,{ page = it.filter(Char::isDigit).take(10) },
                Modifier.widthIn(min = 66.dp, max = 92.dp), singleLine = true,
                isError = page.isNotEmpty() && (page.toIntOrNull() ?: 0) !in 1..doc.size,
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    keyboardType = androidx.compose.ui.text.input.KeyboardType.Number,
                    imeAction = androidx.compose.ui.text.input.ImeAction.Go),
                keyboardActions = androidx.compose.foundation.text.KeyboardActions(onGo = {
                    page.toIntOrNull()?.takeIf { it in 1..doc.size }?.let(::navigate)
                }))
            Text(" / ${doc.size}", Modifier.widthIn(max = 94.dp), style = MaterialTheme.typography.bodySmall)
            ReaderIcon(R.drawable.lc_chevron_right, "前往", { navigate(page.toInt()) },
                enabled = (page.toIntOrNull() ?: 0) in 1..doc.size)
        }
    }) {
        UiSegments(listOf("目录", "书签"), tab) { tab = it }
        Spacer(Modifier.height(10.dp))
        val rows = headings
        if (tab == 1) LazyColumn(Modifier.heightIn(max = 408.dp)) {
            if (bookmarks.isEmpty() && unmapped.isEmpty()) item { Text("尚无书签", Modifier.padding(vertical = 18.dp)) }
            items(bookmarks.size) { index ->
                val p = bookmarks[index]
                val snippet by produceState("", p) {
                    s.attempt { value = withContext(Dispatchers.IO) { doc[p].text.take(90) } }
                }
                UiActionRow(R.drawable.lc_bookmark, "第 $p 段", snippet, chevron = true) { navigate(p) }
            }
            if (unmapped.isNotEmpty()) {
                item { Text("原文已更新，以下书签无法准确定位",style=MaterialTheme.typography.titleSmall) }
                items(unmapped.size) { i ->
                    val (revision,number) = unmapped[i]
                    Text("版本 $revision · 原第 $number 段", Modifier.padding(vertical=6.dp),
                        color=MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        } else if (rows == null) CircularProgressIndicator()
        else if (rows.isEmpty()) Text("未找到标题", Modifier.padding(vertical = 18.dp))
        else key(offset) {
            val active = rows.indexOfLast { it.first <= current }
            val folded = remember { mutableStateMapOf<Int, Boolean>() }
            val shown = buildList {
                var hiddenDepth = Int.MAX_VALUE
                for (i in 0 until minOf(200,rows.size)) {
                    val depth = rows[i].second.heading
                    if (depth > hiddenDepth) continue
                    hiddenDepth = if (folded[i] == true) depth else Int.MAX_VALUE
                    add(i)
                }
            }
            LazyColumn(Modifier.heightIn(max = 408.dp)) {
                items(shown.size) { rowIndex ->
                    val i = shown[rowIndex]
                    val (p,line) = rows[i]
                    val colors = MaterialTheme.colorScheme
                    val expanded = folded[i] != true
                    val children = i + 1 < rows.size && rows[i+1].second.heading > line.heading
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .background(if (i == active) colors.primaryContainer else Color.Transparent)
                        .clickable { navigate(p) }.padding(start = (14 * (line.heading - 1).coerceIn(0,5)).dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        if (children) IconButton({ folded[i] = expanded },
                            Modifier.rotate(if (expanded) 90f else 0f)) {
                            Glyph(R.drawable.lc_chevron_right, if (expanded) "折叠" else "展开")
                        } else Spacer(Modifier.width(14.dp))
                        Text(line.text, Modifier.weight(1f).padding(vertical=8.dp),
                            fontWeight = if (i == active) FontWeight.Bold else FontWeight.Normal,
                            color = if (i == active) colors.primary else colors.onSurface,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(p.toString(), Modifier.padding(horizontal = 8.dp), style = MaterialTheme.typography.bodySmall)
                    }
                }
                item {
                    Row {
                        if (offsets.isNotEmpty()) TextButton(onClick = {
                            offset = offsets.last()
                            offsets = offsets.dropLast(1)
                        }) { Text("上一组") }
                        if (rows.size > 200) TextButton(onClick = {
                            offsets = offsets + offset
                            offset = rows[200].first
                        }) { Text("下一组") }
                    }
                }
            }
        }
    }
}

@Composable
internal fun TextLink(s: ReadingText, url: String) {
    val context = LocalContext.current
    if (url.startsWith('#')) {
        LaunchedEffect(url) {
            try {
                s.attempt {
                    val target = Uri.decode(url.drop(1)).lowercase()
                    val results = withContext(Dispatchers.IO) {
                        val footnote = target.startsWith('^')
                        val pages = if (footnote) (1..s.source.size).asSequence() else s.source.headingPages()
                        pages.filter { n ->
                            ensureActive()
                            if (footnote) s.source[n].text.startsWith("[$target]:",ignoreCase=true)
                            else {
                                val title = requireNotNull(s.document)[n].text.trim().lowercase()
                                title == target || title.replace(' ','-') == target
                            }
                        }.take(2).toList()
                    }
                    val page = requireNotNull(results.singleOrNull()) { "锚点不存在或不唯一" }
                    s.jump(TextLocation(page))
                }
            } finally { s.link = null }
        }
    } else {
        val uri = runCatching { URI(url) }.getOrNull()
        if (uri?.scheme?.lowercase() !in setOf("http","https") || uri?.host == null || uri.userInfo != null) {
            LaunchedEffect(url) { s.error = "不支持打开此链接"; s.link = null }
            return
        }
        AlertDialog(onDismissRequest = { s.link = null }, title = { Text("打开外部链接？") },
            text = { Text(uri.host) },
            confirmButton = { TextButton(onClick = {
                s.link = null
                try { context.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)) }
                catch (_: Exception) { s.error = "没有可打开该网址的应用" }
            }) { Text("打开") } },
            dismissButton = { TextButton(onClick = { s.link = null }) { Text("取消") } })
    }
}

@Composable
internal fun CodeCopy(s: ReadingText, page: Int) {
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    TextButton(onClick = {
        scope.launch {
            s.attempt {
                val code = withContext(Dispatchers.IO) {
                    buildString {
                        for (i in page+1..s.source.size) {
                            ensureActive()
                            val b = s.source[i]
                            if (b.kind != TextKind.CODE) break
                            append(b.text)
                            if (!b.continues && i != s.source.size) append('\n')
                            require(length < 400_000) { "代码超出系统剪贴板容量，请分段复制" }
                        }
                    }
                }
                clipboard.setText(AnnotatedString(code))
            }
        }
    }) { Text("复制代码") }
}

@Composable
internal fun TableRow(s: ReadingText, page: Int, model: ParagraphModel, text: AnnotatedString, style: TextStyle,
                      selection: TextRange, select: (Int,Int) -> Unit) {
    val block = model.block
    val line = model.line
    if (block.text.all { it in "-:| \t" }) {
        HorizontalDivider()
        return
    }
    val scroll = rememberScrollState()
    val shared = s.tables.getOrPut(block.group) { mutableIntStateOf(0) }
    LaunchedEffect(shared.intValue) { if (!scroll.isScrollInProgress) scroll.scrollTo(shared.intValue) }
    LaunchedEffect(scroll) { snapshotFlow { scroll.value }.collect { if (scroll.isScrollInProgress) shared.intValue = it } }
    val header = page == block.group
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().horizontalScroll(scroll)) {
        val pieces = text.text.indices.filter { text[it] == '|' && (it == 0 || text[it-1] != '\\') }
        val edges = listOf(-1) + pieces + text.length
        var column = 0
        for (cell in 1 until edges.size) {
            val start = edges[cell-1]+1
            val end = edges[cell]
            if ((start == 0 || end == text.length) && text.text.substring(start,end).isBlank()) continue
            val align = when (model.tableAlign.getOrNull(column)) { 1 -> TextAlign.Center; 2 -> TextAlign.End; else -> TextAlign.Start }
            val cellStyle = style.copy(
                fontWeight = if (header) FontWeight.Bold else style.fontWeight,
                textAlign = align
            )
            val cellText = text.subSequence(start,end)
            val modifier = Modifier.width(148.dp)
                .background(if (header) colors.surfaceVariant.copy(alpha = .55f) else Color.Transparent)
                .border(1.dp,colors.outlineVariant).padding(8.dp)
            val math = line.marks.filter { it.kind == InlineMark.Kind.MATH && it.start >= start && it.end <= end }
            if (math.isNotEmpty() && FormulaCell(s,page,cellText,math.map { it.copy(start = it.start - start, end = it.end - start) },
                    cellStyle, modifier)) {
                column++
                continue
            }
            val range = TextRange(selection.min.coerceIn(start,end)-start,selection.max.coerceIn(start,end)-start)
            SelectableLine(s,cellText,modifier,cellStyle,range,{ from,to -> select(start+from,start+to) }, fillWidth = true)
            column++
        }
    }
}

/** Language strip above a fenced code block; the whole block stays copyable from here. */
@Composable
internal fun CodeBlockHeader(s: ReadingText, page: Int, language: String) {
    Row(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(language.ifBlank { "代码" }, Modifier.weight(1f),
            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        CodeCopy(s, page)
    }
}

private fun copyPlain(text: String, clipboard: androidx.compose.ui.platform.ClipboardManager, scope: kotlinx.coroutines.CoroutineScope) {
    scope.launch { runCatching { clipboard.setText(AnnotatedString(text)) } }
}

/**
 * Mermaid fences are drawn as diagrams when the flowchart parser understands them. Any syntax the
 * renderer does not support falls back to the complete fence source instead of hiding content.
 */
@Composable
internal fun MermaidBlock(s: ReadingText, page: Int, model: ParagraphModel) {
    val source = model.mermaid.orEmpty()
    val flow = remember(source) { parseMermaid(source) }
    val colors = MaterialTheme.colorScheme
    if (flow != null) {
        MermaidDiagram(flow, Modifier.fillMaxWidth().padding(vertical = 6.dp))
        return
    }
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(model.fenceLanguage.ifBlank { "mermaid" }, Modifier.weight(1f),
            style = MaterialTheme.typography.labelLarge, color = colors.primary)
        TextButton(onClick = { copyPlain(source, clipboard, scope) }) { Text("复制代码") }
    }
    Box(Modifier.fillMaxWidth().background(colors.surfaceVariant)
        .horizontalScroll(rememberScrollState()).padding(8.dp)) {
        Text(source, style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 14.sp,
            lineHeight = 22.sp, color = colors.onSurface))
    }
}

/** Renders a table cell whose inline `$...$` spans become bitmaps instead of raw source. */
@Composable
private fun FormulaCell(s: ReadingText, page: Int, text: AnnotatedString, math: List<InlineMark>,
                        style: TextStyle, modifier: Modifier = Modifier): Boolean {
    if (math.isEmpty()) return false
    val density = LocalDensity.current
    val px = with(density) { style.fontSize.toPx() }
    val width = LocalConfiguration.current.screenWidthDp
    val drawables by key(text, math, style, px, width) {
        produceState<List<android.graphics.Bitmap>?>(null) {
            value = withContext(mathWorker) {
                var remaining = ReaderMemory.FORMULA_BYTES
                math.map { mark ->
                    ensureActive()
                    val formula = text.text.substring(mark.start, mark.end).trim().trim('$')
                    val bitmap = s.pages.formulas.render(FormulaKey(formula, px, width, style), remaining)
                        ?: return@withContext emptyList()
                    remaining -= bitmap.allocationByteCount
                    bitmap
                }
            }
        }
    }
    val images = drawables ?: return false
    if (images.isEmpty()) return false
    val inline = mutableMapOf<String,InlineTextContent>()
    val result = buildAnnotatedString {
        var start = 0
        for ((i, span) in math.withIndex()) {
            append(text.subSequence(start, span.start))
            val id = i.toString()
            appendInlineContent(id, text.text.substring(span.start, span.end))
            val drawable = images[i]
            val placeholder = with(density) {
                Placeholder(drawable.width.toSp(), drawable.height.toSp(), PlaceholderVerticalAlign.TextCenter)
            }
            inline[id] = InlineTextContent(placeholder) {
                Image(drawable.asImageBitmap(), null, Modifier.fillMaxSize())
            }
            start = span.end
        }
        append(text.subSequence(start, text.length))
    }
    Box(modifier) {
        Text(result, Modifier.fillMaxWidth(), style = style, inlineContent = inline,
            onTextLayout = { ReaderPerf.mark("layout") })
    }
    return true
}

private val texCommand = Regex("""\\[a-zA-Z]+""")
private val tagCommand = Regex("""\\tag\*?\{([^{}]*)\}""")
private val ignoredFormulaCommand = Regex("""\\(?:nonumber|notag|label\*?\{[^{}]*\})""")

/**
 * JLaTeXMath 0.2.0 does not implement `\tag`. Move any tag to the end of the formula as
 * ordinary text so the equation number stays visible instead of the whole formula failing.
 */
internal fun prepareFormula(source: String): String {
    val tags = mutableListOf<String>()
    var formula = tagCommand.replace(source) { match ->
        tags += match.groupValues[1]
        ""
    }
    formula = ignoredFormulaCommand.replace(formula, "")
    if (tags.isNotEmpty())
        formula = formula.trimEnd() + tags.joinToString(prefix = "\\qquad ", separator = "\\qquad ") { "($it)" }
    return formula
}

private val mathWorker = Dispatchers.Default.limitedParallelism(1)
private val imageWorkers = Dispatchers.IO.limitedParallelism(2)

internal data class FormulaKey(val source: String, val px: Float, val width: Int, val style: TextStyle)
internal fun formulaFits(width: Int, height: Int, remaining: Int) =
    width in 1..4096 && height in 1..2048 && width * height * 4 <= remaining

internal class FormulaCache : android.util.LruCache<FormulaKey,android.graphics.Bitmap>(ReaderMemory.FORMULA_BYTES) {
    override fun sizeOf(key: FormulaKey, value: android.graphics.Bitmap): Int {
        TextPages.observer?.bitmap(value)
        return value.allocationByteCount + key.source.length * 2 + 128
    }

    fun render(key: FormulaKey, remaining: Int): android.graphics.Bitmap? {
        get(key)?.let { return it.takeIf { bmp -> bmp.allocationByteCount <= remaining } }
        val source = key.source
        if (source.isBlank() || source.length > 1024 || source.count { it == '{' } > 64 || '\u0000' in source) return null
        val formula = prepareFormula(source)
        if (formula.isBlank() || formula.length > 1200 || formula.count { it == '{' } > 64 || '\u0000' in formula ||
            texCommand.findAll(formula).any { it.value.drop(1) !in allowedFormulaCommands }) return null
        return try {
            var size = key.px
            var drawable = JLatexMathDrawable.builder(formula).textSize(size).color(key.style.color.toArgb()).build()
            var w = drawable.intrinsicWidth
            var h = drawable.intrinsicHeight
            if (w <= 0 || h <= 0) return null
            if (!formulaFits(w,h,remaining)) {
                // Large font settings can push a tall formula past the per-formula memory budget.
                // Shrink the bitmap just enough to fit instead of dropping the formula to source.
                val area = minOf(remaining, ReaderMemory.FORMULA_BYTES).toDouble() / 4.0
                val scale = minOf(4096f / w, 2048f / h, kotlin.math.sqrt(area / (w.toDouble() * h)).toFloat()) * 0.98f
                if (scale < 0.25f) return null
                size = (key.px * scale).coerceAtLeast(8f)
                drawable = JLatexMathDrawable.builder(formula).textSize(size).color(key.style.color.toArgb()).build()
                w = drawable.intrinsicWidth
                h = drawable.intrinsicHeight
            }
            if (!formulaFits(w,h,remaining)) return null
            android.graphics.Bitmap.createBitmap(w,h,android.graphics.Bitmap.Config.ARGB_8888).also {
                drawable.setBounds(0,0,w,h)
                drawable.draw(android.graphics.Canvas(it))
                put(key,it)
            }
        } catch (_: Exception) { null }
        catch (_: StackOverflowError) { null }
        catch (_: OutOfMemoryError) { evictAll(); null }
    }
}

@Composable
internal fun FormulaLine(s: ReadingText, page: Int, styled: AnnotatedString, model: ParagraphModel, style: TextStyle): Boolean {
    val line = model.line
    val group = model.block.group
    val id = if (group > 0) group else page
    if (s.rawFormula == id) return false
    val body = model.mathGroup ?: line.text
    if (group > 0 && (body.length < 5 || !body.endsWith("$$") || line.text.isEmpty())) return false
    val spans = if (group > 0) listOf(InlineMark(0,line.text.length,InlineMark.Kind.MATH))
        else line.marks.filter { it.kind == InlineMark.Kind.MATH }
    val density = LocalDensity.current
    val px = with(density) { style.fontSize.toPx() }
    val width = LocalConfiguration.current.screenWidthDp
    val drawables by key(model,style,px,width) {
        val cached = remember {
            if (group > 0) s.pages.formulas.get(FormulaKey(body.trim().trim('$'),px,width,style)) else null
        }
        produceState<List<android.graphics.Bitmap>?>(cached?.let { listOf(it) }) {
            if (value != null) return@produceState
            value = withContext(mathWorker) {
                var remaining = ReaderMemory.FORMULA_BYTES
                spans.map { mark ->
                    ensureActive()
                    val formula = (if (group > 0) body else line.text.substring(mark.start,mark.end)).trim().trim('$')
                    val bitmap = s.pages.formulas.render(FormulaKey(formula,px,width,style),remaining)
                        ?: return@withContext emptyList()
                    remaining -= bitmap.allocationByteCount
                    bitmap
                }
            }
        }
    }
    // A temporary source row above the viewport would consume a short backward
    // scroll and collapse on the next frame. Only expand the group on failure.
    val images = drawables ?: return group > 0 && page != group
    if (images.isEmpty()) return false
    if (group > 0 && page != group) return true
    if (group > 0) {
        // Block formulas are drawn as a single image inside a scroll container. Going through
        // inline placeholders constrains wide formulas to the viewport width and clips them.
        val bitmap = images.first()
        Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
            Image(bitmap.asImageBitmap(), null,
                Modifier.size(with(density) { bitmap.width.toDp() }, with(density) { bitmap.height.toDp() })
                    .clickable(interactionSource = null, indication = null, onClickLabel = "查看公式源码") { s.rawFormula = id })
        }
        return true
    }
    val inline = mutableMapOf<String,InlineTextContent>()
    val result = buildAnnotatedString {
        var start = 0
        for ((i,span) in spans.withIndex()) {
            val drawable = images[i]
            append(styled.subSequence(start,span.start))
            val id = i.toString()
            appendInlineContent(id,line.text.substring(span.start,span.end))
            val placeholder = with(density) {
                Placeholder(drawable.width.toSp(),drawable.height.toSp(),PlaceholderVerticalAlign.TextCenter)
            }
            inline[id] = InlineTextContent(placeholder) {
                Image(drawable.asImageBitmap(),null,Modifier.fillMaxSize())
            }
            start = span.end
        }
        append(styled.subSequence(start,styled.length))
    }
    Text(result,Modifier.clickable(interactionSource = null, indication = null, onClickLabel="查看公式源码") { s.rawFormula = id },style=style,inlineContent=inline,
        onTextLayout = { ReaderPerf.mark("layout") })
    return true
}

private fun readBitmap(file: File, target: Int, local: LocalPicture? = null): android.graphics.Bitmap? {
    // Immutable snapshot resources already had their bounds decoded by TextPages.load.
    val width: Int
    val height: Int
    if (local != null && local.file == file && local.width > 0 && local.height > 0) {
        width = local.width
        height = local.height
    } else {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path,bounds)
        width = bounds.outWidth
        height = bounds.outHeight
        if (width <= 0 || height <= 0) return null
    }
    val opts = BitmapFactory.Options().apply {
        inSampleSize = 1
        while (maxOf(width,height)/inSampleSize > target ||
            (width.toLong() / inSampleSize) * (height / inSampleSize) > 2_000_000)
            inSampleSize *= 2
    }
    return BitmapFactory.decodeFile(file.path,opts)
}

@Composable
internal fun TextPicture(s: ReadingText, url: String, alt: String, local: LocalPicture?) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var revision by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    val resolved by produceState<File?>(local?.file,url) {
        if (local == null) value = withContext(Dispatchers.IO) {
            val key = MessageDigest.getInstance("SHA-256").digest((s.book.id + ":" + s.book.revision + ":" + s.book.digest + ":" + url).toByteArray())
            File(context.cacheDir,"text-images/" + key.joinToString("") { "%02x".format(it) })
        }
    }
    val path = resolved ?: return
    val width = (LocalConfiguration.current.screenWidthDp - 44).coerceAtLeast(1)
    val height = if (local != null && local.width > 0 && local.height > 0)
        (width.toFloat() * local.height / local.width).coerceIn(1f,500f).dp else null
    val target = with(LocalDensity.current) { maxOf(width.dp,height ?: 500.dp).roundToPx().coerceAtLeast(1) }
    val cache = s.pages.images
    var complete by remember(revision,path,target) { mutableStateOf(false) }
    val bitmap by key(revision,path,target) {
        produceState(cache.get(path to target)) {
            if (value == null) value = withContext(imageWorkers) {
                try {
                    if (!path.isFile) null else readBitmap(path,target,local)?.also { cache.put(path to target,it) }
                } catch (_: OutOfMemoryError) { cache.evictAll(); null }
            }
            complete = true
        }
    }
    if (local != null || bitmap != null) {
        val modifier = Modifier.fillMaxWidth().then(if (height != null) Modifier.height(height) else Modifier.heightIn(max=500.dp))
        bitmap?.let { Image(it.asImageBitmap(),alt,modifier) } ?: if (complete) {
            Text(if (alt.isBlank()) "离线图片不可用" else "离线图片不可用：$alt", modifier,
                maxLines=2,overflow=TextOverflow.Ellipsis)
        } else Spacer(modifier)
        return
    }
    val remote = url.startsWith("https://",true) || url.startsWith("http://",true)
    fun load(write: suspend () -> Unit) {
        scope.launch {
            busy = true
            try {
                s.attempt {
                    withContext(Dispatchers.IO) {
                        write()
                        val files = path.parentFile?.listFiles()?.filter { !it.name.endsWith(".part") }.orEmpty()
                        var used = 0L
                        files.sortedByDescending { it.lastModified() }.forEach {
                            used += it.length()
                            if (used > 64L*1024*1024 && it != path) it.delete()
                        }
                    }
                    revision++
                }
            } finally { busy = false }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) load {
            path.parentFile?.mkdirs()
            val part = File.createTempFile("img-",".part",path.parentFile)
            try {
                requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
                    part.outputStream().use { output ->
                        val buffer = ByteArray(32768)
                        var size = 0
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buffer)
                            if (n < 0) break
                            size += n
                            require(size <= 32*1024*1024) { "图片超出缓存预算" }
                            output.write(buffer,0,n)
                        }
                    }
                }
                withContext(imageWorkers) {
                    requireNotNull(readBitmap(part,target)) { "图片无法显示" }.recycle()
                }
                Files.move(part.toPath(),path.toPath(),StandardCopyOption.REPLACE_EXISTING)
            } finally { part.delete() }
        }
    }
    TextButton(enabled = !busy,onClick = {
        if (remote) load { downloadImage(url,path) } else picker.launch(arrayOf("image/*"))
    }) { Text(if (busy) "正在读取" else if (remote) "下载图片" else "选取图片") }
}
