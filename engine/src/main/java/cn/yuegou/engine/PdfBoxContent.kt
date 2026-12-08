package cn.yuegou.engine

import android.content.Context
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.*
import com.tom_roush.pdfbox.pdmodel.interactive.action.*
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.*
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import com.tom_roush.pdfbox.text.*
import java.io.Closeable
import java.io.File
import java.io.StringWriter
import kotlin.math.hypot

/** Blocking, caller-owned session; use on an IO dispatcher, then close. All public page numbers are one-based. */
class PdfBoxContent internal constructor(private val doc: PDDocument) : Closeable {
    companion object {
        fun open(context: Context, file: File, password: String = ""): PdfBoxContent {
            PDFBoxResourceLoader.init(context.applicationContext)
            return PdfBoxContent(PDDocument.load(file,password,MemoryUsageSetting.setupMainMemoryOnly(32L * 1024 * 1024)))
        }
    }
    val pageCount = doc.numberOfPages
    val permissions = doc.currentAccessPermission.let { ContentPermissions(it.canExtractContent(), it.canModifyAnnotations()) }
    @Synchronized fun labels(): List<String> {
        val labels = doc.documentCatalog.pageLabels?.labelsByPageIndices
        return List(pageCount) { labels?.getOrNull(it) ?: (it+1).toString() }
    }
    private fun target(action: PDAction?, dest: PDDestination?): ContentTarget? {
        if (action is PDActionURI) return webTarget(action.uri)
        if (action != null && action !is PDActionGoTo) return null
        val d = (action as? PDActionGoTo)?.destination ?: dest
        val resolved = when (d) { is PDNamedDestination -> doc.documentCatalog.findNamedDestinationPage(d); is PDPageDestination -> d; else -> null }
        return resolved?.retrievePageNumber()?.takeIf { it in 0 until pageCount }?.let { ContentTarget.Page(it+1) }
    }
    @Synchronized fun outline(): List<ContentOutline> = buildList {
        val pending = ArrayDeque<Pair<PDOutlineItem,Int>>()
        doc.documentCatalog.documentOutline?.firstChild?.let { pending.add(it to 0) }
        val seen = mutableSetOf<COSDictionary>()
        while (pending.isNotEmpty()) {
            val (item,depth) = pending.removeLast(); if (!seen.add(item.cosObject)) continue
            add(ContentOutline(item.title.orEmpty(),depth,try { target(item.action,item.destination) } catch (_: java.io.IOException) { null }))
            item.nextSibling?.let { pending.add(it to depth) }; item.firstChild?.let { pending.add(it to depth+1) }
        }
    }
    /** A page content failure is local; document/tree failures and cancellation propagate. */
    @Synchronized fun search(query: String, checkActive: () -> Unit = {}): BookSearchResult {
        check(permissions.extract) { "文档不允许提取文字" }
        checkActive()
        return searchPages(doc.pages, query, checkActive) { p, n -> extractText(p, n, emptyList()) }
    }

    @Synchronized fun page(number: Int): ContentPage {
        require(number in 1..pageCount)
        val p = doc.getPage(number-1); val crop = p.cropBox
        val links = p.annotations.filterIsInstance<PDAnnotationLink>().mapNotNull { link ->
            val r = link.rectangle ?: return@mapNotNull null
            val box = displayRect(r.lowerLeftX-crop.lowerLeftX,r.lowerLeftY-crop.lowerLeftY,r.upperRightX-crop.lowerLeftX,r.upperRightY-crop.lowerLeftY,crop.width,crop.height,p.rotation) ?: return@mapNotNull null
            val t = try { target(link.action,link.destination) } catch (_: java.io.IOException) { null }
            t?.let { ContentLink(box,it) }
        }
        if (!permissions.extract) return ContentPage(number,"",emptyList(),links)
        return extractText(p, number, links)
    }
    private fun extractText(p: PDPage, number: Int, links: List<ContentLink>): ContentPage {
        val crop = p.cropBox
        val text = StringBuilder(); val glyphs = mutableListOf<Glyph>()
        object : PDFTextStripper() {
            init { sortByPosition = true; startPage = 0 }
            // Fresh stripper, one page; avoid walking the page tree for every search step.
            override fun processPages(pages: PDPageTree) { if (p.hasContents()) processPage(p) }
            override fun writeWordSeparator() { text.append(' ') }
            override fun writeLineSeparator() { text.append('\n') }
            override fun writeString(word: String, positions: MutableList<TextPosition>) {
                for (pos in positions) {
                    val s = pos.unicode ?: continue; val start = text.length; text.append(s)
                    val m = pos.textMatrix; val x = m.translateX; val y = m.translateY
                    val h = pos.height; val scale = hypot(m.shearX,m.scaleY).coerceAtLeast(0.0001f)
                    val dx = m.shearX/scale*h; val dy = m.scaleY/scale*h; val ex = pos.endX; val ey = pos.endY
                    val box = displayRect(minOf(x,ex)+minOf(0f,dx),minOf(y,ey)+minOf(0f,dy),maxOf(x,ex)+maxOf(0f,dx),maxOf(y,ey)+maxOf(0f,dy),crop.width,crop.height,p.rotation)
                    if (box != null) glyphs += Glyph(start,text.length,box)
                }
            }
        }.writeText(doc,StringWriter())
        return ContentPage(number,text.toString(),glyphs,links)
    }
    @Synchronized override fun close() = doc.close()
}
