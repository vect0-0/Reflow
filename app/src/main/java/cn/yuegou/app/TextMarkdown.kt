package cn.yuegou.app

import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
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
    var page by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest=close,title={ Text("目录与位置") },text={
        val rows = headings
        LazyColumn {
                item {
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        OutlinedTextField(page,{ page = it.filter(Char::isDigit).take(10) },
                            Modifier.weight(1f), label = { Text("段落 1–${doc.size}") }, singleLine = true,
                            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                                keyboardType = androidx.compose.ui.text.input.KeyboardType.Number))
                        TextButton(enabled = (page.toIntOrNull() ?: 0) in 1..doc.size,
                            onClick = { s.jump(TextLocation(page.toInt())); close() }) { Text("前往") }
                    }
                }
                if (offset == 1 && bookmarks.isNotEmpty()) {
                    item { Text("书签", Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleSmall) }
                    items(bookmarks.size) { index ->
                        val number = bookmarks[index]
                        TextButton(onClick = { s.jump(TextLocation(number)); close() }) { Text("第 ${number} 段") }
                    }
                    item { HorizontalDivider() }
                }
                if (offset == 1 && unmapped.isNotEmpty()) {
                    item { Text("原文已更新，以下书签无法准确定位",style=MaterialTheme.typography.titleSmall) }
                    items(unmapped.size) { i ->
                        val (revision,page) = unmapped[i]
                        Text("版本 $revision · 原第 $page 段", Modifier.padding(vertical=6.dp),
                            color=MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    item { HorizontalDivider() }
                }
                if (rows == null) item { CircularProgressIndicator() }
                else if (rows.isEmpty() && s.book.format != BookFormat.TXT) item { Text("未找到标题") }
                else items(minOf(200,rows.size)) { i ->
                    val (p,line) = rows[i]
                    Text(line.text, Modifier.fillMaxWidth().clickable { s.jump(TextLocation(p)); close() }
                        .padding(start=(12 * (line.heading-1).coerceAtLeast(0)).dp,top=12.dp,bottom=12.dp),
                        maxLines=2,overflow=TextOverflow.Ellipsis)
                }
        }
    }, dismissButton={
        if (offsets.isNotEmpty()) TextButton(onClick={ offset=offsets.last(); offsets=offsets.dropLast(1) }) { Text("上一组") }
        if ((headings?.size ?: 0) > 200) TextButton(onClick={
            offsets = offsets + offset
            offset = requireNotNull(headings)[200].first
        }) { Text("下一组") }
    },confirmButton={ TextButton(onClick=close) { Text("关闭") } })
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
internal fun TableRow(s: ReadingText, block: TextBlock, text: AnnotatedString, style: TextStyle,
                      selection: TextRange, select: (Int,Int) -> Unit) {
    if (block.text.all { it in "-:| \t" }) {
        HorizontalDivider()
        return
    }
    val scroll = rememberScrollState()
    val shared = s.tables.getOrPut(block.group) { mutableIntStateOf(0) }
    LaunchedEffect(shared.intValue) { if (!scroll.isScrollInProgress) scroll.scrollTo(shared.intValue) }
    LaunchedEffect(scroll) { snapshotFlow { scroll.value }.collect { if (scroll.isScrollInProgress) shared.intValue = it } }
    Row(Modifier.fillMaxWidth().horizontalScroll(scroll)) {
        val pieces = text.text.indices.filter { text[it] == '|' && (it == 0 || text[it-1] != '\\') }
        val edges = listOf(-1) + pieces + text.length
        for (cell in 1 until edges.size) {
            val start = edges[cell-1]+1
            val end = edges[cell]
            if ((start == 0 || end == text.length) && text.text.substring(start,end).isBlank()) continue
            val range = TextRange(selection.min.coerceIn(start,end)-start,selection.max.coerceIn(start,end)-start)
            val cellText = text.subSequence(start,end)
            val modifier = Modifier.width(148.dp).border(1.dp,MaterialTheme.colorScheme.outlineVariant).padding(8.dp)
            SelectableLine(s,cellText,modifier,style,range,{ from,to -> select(start+from,start+to) })
        }
    }
}

private val texCommand = Regex("""\\[a-zA-Z]+""")
private val allowedCommands = """
    alpha beta gamma delta epsilon varepsilon zeta eta theta vartheta iota kappa lambda mu nu xi pi rho sigma
    tau upsilon phi varphi chi psi omega Gamma Delta Theta Lambda Xi Pi Sigma Upsilon Phi Psi Omega frac tfrac
    dfrac sqrt sum prod int iint oint lim min max sup inf log ln exp sin cos tan sininfty infty times cdot
    div pm mp le ge leq geq neq approx equiv propto sim partial nabla to rightarrow leftarrow Rightarrow
    Leftarrow leftrightarrow forall exists in notin subset supset subseteq supseteq cup cap emptyset
    left right langle rangle lvert rvert vert Vert text mathrm mathbf mathit mathcal mathbb operatorname
    vec bar overline underline hat tilde dot ddot begin end cdots ldots dots quad qquad big Big displaystyle
""".trim().split(Regex("""\s+""")).toSet()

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
        val formula = key.source
        if (formula.isBlank() || formula.length > 1024 || formula.count { it == '{' } > 64 ||
            '\u0000' in formula || texCommand.findAll(formula).any { it.value.drop(1) !in allowedCommands }) return null
        return try {
            val drawable = JLatexMathDrawable.builder(formula).textSize(key.px).color(key.style.color.toArgb()).build()
            val w = drawable.intrinsicWidth
            val h = drawable.intrinsicHeight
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
        produceState<List<android.graphics.Bitmap?>?>(null) {
            value = withContext(mathWorker) {
                var remaining = ReaderMemory.FORMULA_BYTES
                spans.map { mark ->
                    ensureActive()
                    val formula = (if (group > 0) body else line.text.substring(mark.start,mark.end)).trim().trim('$')
                    val bitmap = s.pages.formulas.render(FormulaKey(formula,px,width,style),remaining)
                        ?: return@withContext null
                    remaining -= bitmap.allocationByteCount
                    bitmap
                }
            }
        }
    }
    val images = drawables ?: return false
    if (images.any { it == null }) return false
    if (group > 0 && page != group) return true
    val inline = mutableMapOf<String,InlineTextContent>()
    val result = buildAnnotatedString {
        var start = 0
        for ((i,span) in spans.withIndex()) {
            val drawable = requireNotNull(images[i])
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
    Text(result,Modifier.then(if (group > 0) Modifier.horizontalScroll(rememberScrollState()) else Modifier)
        .clickable(onClickLabel="查看公式源码") { s.rawFormula = id },style=style,inlineContent=inline,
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
    val width = (LocalConfiguration.current.screenWidthDp - 32).coerceAtLeast(1)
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
