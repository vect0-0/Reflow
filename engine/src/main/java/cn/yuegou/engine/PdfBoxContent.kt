package cn.yuegou.engine

import android.content.Context
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.cos.COSDictionary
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

internal fun PDPage.cropGeometry() = cropBox.let { CropGeometry(it.lowerLeftX, it.lowerLeftY, it.width, it.height, rotation) }

/** Blocking, caller-owned session; use on an IO dispatcher, then close. All public page numbers are one-based. */
class PdfBoxContent internal constructor(private val doc: PDDocument) : Closeable {
    companion object {
        fun open(context: Context, file: File, password: String = ""): PdfBoxContent {
            PDFBoxResourceLoader.init(context.applicationContext)
            return PdfBoxContent(PdfBoxSource.open(file, password))
        }
    }
    val pageCount = doc.numberOfPages
    val permissions = doc.currentAccessPermission.let { ContentPermissions(it.canExtractContent(), it.canModifyAnnotations() && !doc.documentCatalog.cosObject.containsKey(com.tom_roush.pdfbox.cos.COSName.PERMS) && doc.signatureDictionaries.isEmpty()) }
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
        return indexedSearch(query, checkActive, null, null)
    }

    internal fun indexedSearch(query: String, checkActive: () -> Unit, cache: PdfDiskCache?,
                               progress: ((BookSearchResult, Int) -> Unit)?): BookSearchResult {
        check(permissions.extract) { "文档不允许提取文字" }
        val index = cache?.takeUnless { doc.isEncrypted }
        return searchPages(doc.pages, query, checkActive, progress) { p, n ->
            val text = index?.text(n)
            val known = text?.let { ContentPage(n, it, emptyList(), emptyList()) }
            if (known != null && known.search(query, 1).isEmpty()) known
            else extractText(p, n, emptyList()).also { if (text == null) index?.saveText(n, it.text) }
        }
    }

    @Synchronized fun page(number: Int): ContentPage {
        require(number in 1..pageCount)
        val p = doc.getPage(number-1); val geometry = p.cropGeometry()
        val links = p.annotations.filterIsInstance<PDAnnotationLink>().mapNotNull { link ->
            val r = link.rectangle ?: return@mapNotNull null
            val box = geometry.rect(r.lowerLeftX,r.lowerLeftY,r.upperRightX,r.upperRightY) ?: return@mapNotNull null
            val t = try { target(link.action,link.destination) } catch (_: java.io.IOException) { null }
            t?.let { ContentLink(box,it) }
        }
        if (!permissions.extract) return ContentPage(number,"",emptyList(),links)
        return extractText(p, number, links)
    }
    private fun extractText(p: PDPage, number: Int, links: List<ContentLink>): ContentPage {
        val crop = p.cropBox
        // PDFTextStripper already subtracts the CropBox origin from text matrices.
        val geom = CropGeometry(0f, 0f, crop.width, crop.height, p.rotation)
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
                    val box = geom.rect(minOf(x,ex)+minOf(0f,dx),minOf(y,ey)+minOf(0f,dy),maxOf(x,ex)+maxOf(0f,dx),maxOf(y,ey)+maxOf(0f,dy))
                    if (box != null) {
                        // PDFBox estimates pos.height from cap height or half a font bounding box.
                        // Ascender and descender in em units give the full editable line at any zoom.
                        val fd = pos.font.fontDescriptor
                        val topEm = ((fd?.ascent ?: 0f) / 1000f).takeIf { it in .45f..1.6f } ?: .85f
                        val bottomEm = ((fd?.descent ?: 0f) / 1000f).takeIf { it in -.65f..-.03f } ?: -.18f
                        val top = maxOf(h,scale * topEm)
                        val bottom = scale * bottomEm
                        val xs = listOf(x,ex).flatMap { base -> listOf(base+m.shearX/scale*bottom,base+m.shearX/scale*top) }
                        val ys = listOf(y,ey).flatMap { base -> listOf(base+m.scaleY/scale*bottom,base+m.scaleY/scale*top) }
                        val band = geom.rect(xs.min(),ys.min(),xs.max(),ys.max()) ?: box
                        val (ax,ay) = geom.display(x,y); val (bx,by) = geom.display(ex,ey)
                        glyphs += Glyph(start,text.length,box,band,kotlin.math.abs(by-ay)>kotlin.math.abs(bx-ax))
                    }
                }
            }
        }.writeText(doc,StringWriter())
        return ContentPage(number,text.toString(),glyphs,links)
    }
    @Synchronized override fun close() = doc.close()
}
