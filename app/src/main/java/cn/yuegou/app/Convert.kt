package cn.yuegou.app

import android.content.Context
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import cn.yuegou.storage.*
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.node.AbstractVisitor
import org.commonmark.node.Code
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Link
import org.commonmark.node.LinkReferenceDefinition
import org.commonmark.node.Text as MarkdownText
import org.commonmark.parser.Parser
import org.commonmark.renderer.html.HtmlRenderer
import org.commonmark.renderer.markdown.MarkdownRenderer
import org.commonmark.renderer.text.TextContentRenderer
import org.jsoup.nodes.Entities
import java.io.File
import java.io.OutputStream

internal enum class Target(val ext: String, val mime: String) {
    PDF("pdf","application/pdf"), TXT("txt","text/plain"), Markdown("md","text/markdown"), HTML("html","text/html")
}

internal fun targets(format: BookFormat) = when (format) {
    BookFormat.PDF -> listOf(Target.TXT,Target.Markdown)
    BookFormat.TXT -> listOf(Target.PDF,Target.Markdown)
    BookFormat.MARKDOWN -> listOf(Target.PDF,Target.HTML,Target.TXT)
    BookFormat.WEB -> listOf(Target.PDF,Target.Markdown,Target.TXT)
    BookFormat.LINK -> emptyList()
}

@Composable internal fun ConvertDialog(book: Book, source: File, close: () -> Unit, label: String = "本地正文") {
    val ctx = LocalContext.current
    val choices = targets(book.format)
    if (book.encrypted || choices.isEmpty()) {
        LaunchedEffect(Unit) { close() }
        return
    }
    val work = rememberOutputWork()
    var selected by rememberSaveable { mutableStateOf(choices.first()) }
    var range by rememberSaveable { mutableStateOf("") }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) work.message = "已取消"
        else work.start { check -> withContext(Dispatchers.IO) {
            val name = safeOutputStem(book.name) + "." + selected.ext
            val actual = NewOutputDirectory(ctx.contentResolver,uri).write(name,selected.mime) { output ->
                convertDocument(ctx,book,source,selected,range,output,check)
            }
            "已转换：$actual"
        } }
    }
    AlertDialog({ if (!work.busy) close() },title={ Text("格式转换") },text={
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Text(book.name + " · " + label)
            if (book.format == BookFormat.PDF) {
                OutlinedTextField(range,{range=it},enabled=!work.busy,label={Text("页码范围 · 留空为全部")})
                Text("仅提取文字层，可能丢失表格、公式或阅读顺序。")
            } else Text("正文转换 · 全文，插图以替代文字表示")
            choices.forEach { value ->
                FilterChip(selected==value,{selected=value},{ Text(value.name) },enabled=!work.busy)
            }
            Text(work.message)
        }
    },confirmButton={ TextButton({ try { picker.launch(null) } catch (_: android.content.ActivityNotFoundException) { work.message="未找到文档选择器" } },enabled=!work.busy) { Text("选择保存目录") } },
        dismissButton={ TextButton({ if (work.busy) work.cancel() else close() }) { Text(if (work.busy) "取消转换" else "关闭") } })
}

private val urlPattern = Regex("""(?i)(?:https?:)?//[^\s<>"]+""")
internal fun cleanUrls(text: String) = urlPattern.replace(text) {
    val raw = it.value
    if (raw.startsWith("//")) {
        // A double slash can also be a code comment or a division operator.
        if (raw.none { ch -> ch == '@' || ch == '?' || ch == '#' }) raw
        else publicAddress("https:$raw")?.removePrefix("https:") ?: "[网址]"
    } else publicAddress(raw) ?: "[网址]"
}

private const val CHUNK_SIZE = 128 * 1024
private val urlDelimiter = Regex("""[\s<>"]""")
private val partialEntity = Regex("""&[#A-Za-z0-9]{0,31}$""")
private val markdownDestination = Regex("""\]\([^\s<>"]+""")

/** Hold a partial scheme or URL across writes; discard an oversized URL through its delimiter. */
internal class LineRedactor(private val markdown: Boolean = false) {
    private var pending = ""
    private var entity = ""
    private var skipping = false

    private fun decode(part: String, last: Boolean): String {
        if (!markdown) return part
        val raw = entity + part
        entity = if (last) "" else partialEntity.find(raw)?.value.orEmpty()
        return Entities.unescape(raw.dropLast(entity.length)).replace('\n', ' ').replace('\r', ' ')
    }

    private fun clean(text: String): String {
        val safe = cleanUrls(text)
        if (!markdown) return safe
        return markdownDestination.replace(safe) {
            if ('?' in it.value) it.value.substringBefore('?') + ")" else it.value
        }
    }

    fun append(part: String, last: Boolean): String {
        val fragment = decode(part, last)
        val text = if (skipping) {
            val end = urlDelimiter.find(fragment)?.range?.first ?: return ""
            skipping = false
            fragment.substring(end)
        } else pending + fragment
        if (last) return clean(text)
        val open = urlPattern.findAll(text).lastOrNull()?.range?.takeIf { it.last == text.lastIndex }
        val scheme = open?.first ?: text.lastIndexOf('h', ignoreCase = true).takeIf {
            it >= 0 && text.length - it <= "https://".length && text.substring(it).let { tail ->
                "https://".startsWith(tail, ignoreCase = true) || "http://".startsWith(tail, ignoreCase = true)
            }
        } ?: when {
            text.endsWith("//") -> text.length - 2
            text.endsWith('/') -> text.length - 1
            else -> text.length
        }
        val destination = when {
            !markdown -> text.length
            text.endsWith("](") -> text.length - 2
            text.endsWith(']') -> text.length - 1
            else -> markdownDestination.findAll(text).lastOrNull()?.range?.takeIf { it.last == text.lastIndex }?.first ?: text.length
        }
        val keep = minOf(scheme, destination)
        val result = clean(text.substring(0, keep))
        if (text.length - keep > CHUNK_SIZE) {
            pending = ""
            skipping = true
            return result + "[网址]"
        }
        pending = text.substring(keep)
        return result
    }
}

// CommonMark decodes escapes and entities in links. Redact the decoded values, not the delimiters.
private object RedactMarkdown : AbstractVisitor() {
    private fun destination(value: String) = cleanUrls(value).substringBefore('?')

    override fun visit(link: Link) {
        link.destination = destination(link.destination)
        link.title = link.title?.let(::cleanUrls)
        visitChildren(link)
    }

    override fun visit(image: Image) {
        image.destination = destination(image.destination)
        image.title = image.title?.let(::cleanUrls)
        visitChildren(image)
    }

    override fun visit(definition: LinkReferenceDefinition) {
        definition.destination = destination(definition.destination)
        definition.title = definition.title?.let(::cleanUrls)
    }

    override fun visit(text: MarkdownText) { text.literal = cleanUrls(text.literal) }
    override fun visit(code: Code) { code.literal = cleanUrls(code.literal) }
    override fun visit(code: IndentedCodeBlock) { code.literal = cleanUrls(code.literal) }
    override fun visit(code: FencedCodeBlock) {
        code.info = code.info?.let(::cleanUrls)
        code.literal = cleanUrls(code.literal)
    }
    override fun visit(html: HtmlInline) { html.literal = cleanUrls(html.literal) }
    override fun visit(html: HtmlBlock) { html.literal = cleanUrls(html.literal) }
}

internal class ProseRenderer {
    private val extensions = listOf(TablesExtension.create())
    private val parser = Parser.builder().extensions(extensions).build()
    private val html = HtmlRenderer.builder().extensions(extensions).escapeHtml(true).sanitizeUrls(true).build()
    private val markdown = MarkdownRenderer.builder().extensions(extensions).build()
    private val text = TextContentRenderer.builder().extensions(extensions).build()
    fun render(chunk: String, target: Target): String {
        val doc = parser.parse(chunk)
        doc.accept(RedactMarkdown)
        return when (target) {
            Target.HTML -> html.render(doc)
            Target.Markdown -> markdown.render(doc)
            else -> text.render(doc)
        }
    }
}

internal fun convertDocument(ctx: Context, book: Book, source: File, target: Target, range: String,
                             output: OutputStream, check: () -> Unit) {
    require(!book.encrypted && target in targets(book.format)) { "此资料不可转换" }
    check()
    val writer = output.bufferedWriter()
    if (book.format == BookFormat.PDF) {
        PDFBoxResourceLoader.init(ctx.applicationContext)
        PDDocument.load(source).use { pdf ->
            require(!pdf.isEncrypted && pdf.currentAccessPermission.canExtractContent()) { "禁止提取文字" }
            val pages = if (range.isBlank()) 1..pdf.numberOfPages else parseOutputPages(range,pdf.numberOfPages)
            val stripper = PDFTextStripper()
            for (page in pages) {
                check()
                stripper.startPage = page
                stripper.endPage = page
                val text = cleanUrls(stripper.getText(pdf))
                require(text.isNotBlank()) { "第 $page 页没有可提取的文字层，请调整页码范围" }
                if (target == Target.Markdown) {
                    writer.appendLine("## 第 $page 页")
                    text.lineSequence().forEach { writer.appendLine("    $it") }
                } else writer.appendLine(text)
            }
        }
        check()
        writer.flush()
        check()
        return
    }
    val library = Library(ctx)
    require(library.file(book) == source) { "资料已更新，请重新选择" }
    val pages = if (target == Target.PDF) Typesetter(check) else null
    try {
        if (target == Target.HTML) writer.appendLine("""<!doctype html><meta charset="UTF-8"><meta http-equiv="Content-Security-Policy" content="default-src 'none'"><title>阅构</title>""")
        val renderer = ProseRenderer()
        val chunk = StringBuilder()
        var longLine: LineRedactor? = null
        fun flush() {
            if (chunk.isEmpty()) return
            check()
            val raw = chunk.toString()
            chunk.clear()
            val value = if (book.format == BookFormat.TXT) cleanUrls(raw) else renderer.render(raw,target)
            if (pages!=null) pages.add(value)
            else if (book.format==BookFormat.TXT) value.reader().buffered().forEachLine { writer.appendLine("    $it") }
            else writer.append(value)
        }
        library.textIndex(book).use { index ->
            for (i in 1..index.size) {
                check()
                val block = index[i]
                // CommonMark needs an entire logical line. Stream oversized lines as literal text.
                if (longLine == null && block.continues && block.lineOffset + block.text.length >= CHUNK_SIZE) {
                    val start = chunk.length - block.lineOffset
                    val prefix = chunk.substring(start)
                    chunk.setLength(start)
                    flush()
                    chunk.append(prefix)
                    longLine = LineRedactor(markdown = book.format != BookFormat.TXT)
                    if (target == Target.HTML) writer.append("<pre>")
                    if (target == Target.Markdown) writer.append("    ")
                }
                chunk.append(block.text)
                val redactor = longLine
                if (redactor != null) {
                    if (block.continues && chunk.length < CHUNK_SIZE) continue
                    val value = redactor.append(chunk.toString(), last = !block.continues)
                    chunk.clear()
                    when {
                        pages != null -> pages.add(value)
                        target == Target.HTML -> writer.append(Entities.escape(value))
                        else -> writer.append(value)
                    }
                    if (!block.continues) {
                        if (target == Target.HTML) writer.append("</pre>")
                        if (pages == null) writer.appendLine()
                        longLine = null
                    }
                    continue
                }
                if (!block.continues) chunk.append('\n')
                if (!block.continues && (chunk.length >= CHUNK_SIZE || (block.text.isBlank() && chunk.length >= 8192))) flush()
            }
        }
        flush()
        check()
        if (pages != null) pages.finish(output) else writer.flush()
        check()
    } finally { pages?.close() }
}

private class Typesetter(val check: () -> Unit) : AutoCloseable {
    private val pdf = PdfDocument()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 12f }
    private var page: PdfDocument.Page? = null
    private var number = 0
    private var baseline = 0f
    fun add(value: String) {
        value.reader().buffered().forEachLine { line ->
            var offset = 0
            do {
                check()
                if (page == null || baseline > 800) {
                    page?.let(pdf::finishPage)
                    page = pdf.startPage(PdfDocument.PageInfo.Builder(595,842,++number).create())
                    baseline = 50f
                }
                if (line.isNotEmpty()) {
                    // Bound Android's shaping work even for an unbroken line.
                    var end = minOf(offset + 512, line.length)
                    if (end < line.length && line[end - 1].isHighSurrogate()) end--
                    var count = paint.breakText(line,offset,end,true,515f,null).coerceAtLeast(1)
                    if (offset + count < line.length && line[offset+count-1].isHighSurrogate())
                        count += if (count==1) 1 else -1
                    page!!.canvas.drawText(line,offset,offset+count,40f,baseline,paint)
                    offset += count
                }
                baseline += 18
            } while (offset < line.length)
        }
    }
    fun finish(output: OutputStream) {
        require(number > 0) { "没有可转换的正文" }
        page?.let(pdf::finishPage)
        page = null
        pdf.writeTo(output)
    }
    override fun close() {
        page?.let(pdf::finishPage)
        pdf.close()
    }
}
