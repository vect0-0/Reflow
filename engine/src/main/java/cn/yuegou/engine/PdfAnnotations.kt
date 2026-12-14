package cn.yuegou.engine

import android.content.Context
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.cos.*
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.*
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.blend.BlendMode
import com.tom_roush.pdfbox.pdmodel.graphics.state.PDExtendedGraphicsState
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAppearanceDictionary
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAppearanceStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Geometry is relative to the displayed, rotated CropBox. Page numbers are one-based; color is ARGB. */
data class NativeMark(val id: String, val page: Int, val kind: String, val rects: List<ContentRect>,
    val body: String?, val color: Int, val lines: List<List<Pair<Float, Float>>> = emptyList(),
    val author: String? = null, val createdAt: Long? = null, val parentId: String? = null, val quote: String? = null, val locked: Boolean = false)

fun legacyDiscussionId(highlightId: String): String = "legacy-discussion:$highlightId"

private val IRT = COSName.getPDFName("IRT")
private val RT = COSName.getPDFName("RT")
private val POPUP = COSName.getPDFName("Popup")

internal fun COSDictionary.isTextReply() = getNameAsString(COSName.SUBTYPE) == "Text" &&
    containsKey(IRT) && getNameAsString(RT, "R") == "R"

private typealias XY = Pair<Float, Float>

object PdfAnnotations {
    // /NM belongs to the PDF producer and is only required to be unique within a page.
    // Remember our identity even when a full save or a page move renumbers PDF objects.
    private const val ID = "ReflowMarkID"
    private val subtypes = mapOf("highlight" to "Highlight", "discussion" to "Underline", "note" to "Text", "reply" to "Text", "ink" to "Ink")
    private fun kind(dict: COSDictionary): String? = when (dict.getNameAsString(COSName.SUBTYPE)) {
        "Highlight" -> "highlight"
        "Underline" -> "discussion".takeIf { !dict.getString("Contents").isNullOrBlank() && dict.containsKey(COSName.QUADPOINTS) }
        "Ink" -> "ink"
        "Text" -> when { dict.isTextReply() -> "reply"; dict.containsKey(IRT) -> null; else -> "note" }
        else -> null
    }

    fun read(context: Context, file: File, password: String = ""): List<NativeMark> {
        PDFBoxResourceLoader.init(context.applicationContext)
        return readFile(file, password)
    }

    internal fun readFile(file: File, password: String = ""): List<NativeMark> = open(file, password).use { doc ->
        if (!doc.currentAccessPermission.canExtractContent()) throw SecurityException("文档不允许提取批注")
        Catalog(doc).marks.values.toList()
    }

    /** Keep the extraction file separate from the display-only paper. PdfRenderer releases
     * disagree about annot rendering. Draw managed marks once in the UI and bake widget
     * appearances only into disposable paper. Never write decrypted paper to the cache. */
    fun reviewPaper(context: Context, file: File, password: String, temp: File,
                    check: () -> Unit): Pair<List<NativeMark>, File> {
        PDFBoxResourceLoader.init(context.applicationContext)
        return reviewFile(file,password,temp,check)
    }

    internal fun reviewFile(file: File, password: String, temp: File, check: () -> Unit): Pair<List<NativeMark>, File> {
        require(temp.canonicalFile != file.canonicalFile && (!temp.exists() || !Files.isSameFile(temp.toPath(), file.toPath())))
        return open(file,password).use { doc ->
            val catalog = if (doc.currentAccessPermission.canExtractContent()) Catalog(doc, check) else null
            val marks = catalog?.visibleMarks().orEmpty()
            val managed = catalog?.let { index -> index.sources.filter { it.id in index.marks }.mapTo(hashSetOf()) { it.dict } }.orEmpty()
            val popups = managed.mapNotNullTo(hashSetOf()) { it.getCOSDictionary(POPUP) }
            if(doc.isEncrypted) return@use marks to file
            var changed = false
            for(page in doc.pages) {
                check()
                val arr = page.cosObject.getCOSArray(COSName.ANNOTS) ?: continue
                if(arr.size()==0) continue
                // Link and other unsupported appearances remain the renderer's responsibility.
                if(page.annotations.any { it.subtype=="Widget" }) {
                    PdfConvert.flattenVisible(doc,page,false,check=check)
                }
                for(i in arr.size()-1 downTo 0) {
                    val dictionary = arr.getObject(i) as? COSDictionary ?: continue
                    val subtype = dictionary.getNameAsString(COSName.SUBTYPE)
                    if (dictionary in managed || dictionary in popups || dictionary.isTextReply() || subtype == "Widget" ||
                        (subtype == "Popup" && dictionary.getDictionaryObject(COSName.PARENT) in managed)) {
                        arr.remove(i); changed = true
                    }
                }
            }
            if(changed) { check(); doc.save(temp); check() }
            marks to if(changed) temp else file
        }
    }

    /** Transactional, blocking export into a distinct file. Only publish after the PDF has closed successfully. */
    fun apply(context: Context, input: File, output: File, upserts: List<NativeMark>, deletes: Set<String>, password: String = "") {
        PDFBoxResourceLoader.init(context.applicationContext)
        applyToFile(input, output, upserts, deletes, password)
    }

    internal fun applyToFile(input: File, output: File, upserts: List<NativeMark>, deletes: Set<String>, password: String = "") {
        val target = output.absoluteFile
        require(input.canonicalFile != target.canonicalFile && !(target.exists() && Files.isSameFile(input.toPath(), target.toPath()))) { "不能覆盖 PDF 原件" }
        var staging: File? = null
        try {
            open(input, password).use { doc ->
                if (!doc.currentAccessPermission.canModifyAnnotations()) throw SecurityException("文档不允许编辑批注")
                if (doc.isEncrypted) throw SecurityException("无法保留加密文档的保护设置，请分享加密原件")
                checkWorkshopRewrite(doc)
                val temporary = File.createTempFile(".reflow-annotations-", ".pdf", target.parentFile)
                staging = temporary
                edit(doc, upserts, deletes)
                doc.save(temporary)
            }
            Files.move(checkNotNull(staging).toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { staging?.delete() }
    }

    private fun open(file: File, password: String) = PDDocument.load(file, password,
        MemoryUsageSetting.setupMainMemoryOnly(32L * 1024 * 1024))

    private class Source(val id: String, val page: Int, val array: COSArray, val dict: COSDictionary,
        val kind: String, val geom: CropGeometry) {
        val raw by lazy { mark() }
        private fun mark(): NativeMark? {
            val rect = dict.numbers("Rect").takeIf { it.size == 4 }?.let { geom.rect(it[0], it[1], it[2], it[3]) }
            val rects = if (kind == "highlight" || kind == "discussion") {
                dict.numbers("QuadPoints").asList().chunked(8).mapNotNull { quad ->
                    if (quad.size != 8) return@mapNotNull null
                    val xs = listOf(quad[0],quad[2],quad[4],quad[6]); val ys = listOf(quad[1],quad[3],quad[5],quad[7])
                    geom.rect(xs.min(), ys.min(), xs.max(), ys.max())
                }.ifEmpty { listOfNotNull(rect) }
            } else listOfNotNull(rect)
            if (rects.isEmpty() && kind != "reply") return null
            val lines = if (kind == "ink") dict.getCOSArray(COSName.INKLIST)?.let { list ->
                (0 until list.size()).mapNotNull { index ->
                    val coordinates = (list.getObject(index) as? COSArray)?.numbers() ?: return@mapNotNull null
                    if (coordinates.isEmpty() || coordinates.size % 2 != 0) return@mapNotNull null
                    coordinates.indices.step(2).map { geom.display(coordinates[it], coordinates[it+1]) }
                }
            }.orEmpty() else emptyList()
            if (kind == "ink" && lines.isEmpty()) return null
            return NativeMark(id, page, kind, rects, dict.getString("Contents"), dict.argb(kind), lines,
                dict.getString("T"), dict.markCreationTime(), quote = dict.getString("ReflowQuote"),
                locked = dict.lockedMark() || dict.getCOSDictionary(POPUP)?.lockedMark() == true)
        }
    }

    /** Resolve /IRT by dictionary identity in a second pass. A reply may precede its parent,
     * and producer /NM values need not even be unique on a single page. */
    private class Catalog(doc: PDDocument, check: () -> Unit = {}) {
        val sources = mutableListOf<Source>()
        val all = mutableListOf<COSDictionary>()
        val legacy = linkedMapOf<Source, NativeMark>()
        val marks = linkedMapOf<String, NativeMark>()
        init {
            val used = hashSetOf<String>()
            for ((pageIndex, page) in doc.pages.withIndex()) {
                val array = page.cosObject.getCOSArray(COSName.ANNOTS) ?: continue
                val geom = page.cropGeometry()
                val lockedIds = page.lockedMarkIds()
                for (i in 0 until array.size()) {
                    check()
                    val dict = array.getObject(i) as? COSDictionary ?: continue
                    all += dict
                    val kind = kind(dict) ?: continue
                    val ref = array[i] as? COSObject
                    val fallback = ref?.let { "pdf:obj:${it.objectNumber}:${it.generationNumber}" } ?: "pdf:page:${pageIndex+1}:slot:$i"
                    var id = lockedIds[dict] ?: dict.getString(ID)?.takeUnless { it.isBlank() } ?: fallback
                    if (!used.add(id)) {
                        id = "$fallback:page:${pageIndex+1}:slot:$i"
                        while (!used.add(id)) id += ":dup"
                    }
                    sources += Source(id, pageIndex+1, array, dict, kind, geom)
                }
            }
            for (s in sources) {
                val raw = s.raw ?: continue
                if (s.kind == "highlight" && !raw.body.isNullOrBlank()) {
                    var id = legacyDiscussionId(s.id)
                    while (!used.add(id)) id += ":dup"
                    legacy[s] = raw.copy(id = id, kind = "discussion")
                }
            }
            val byDict = sources.associateBy { it.dict }
            for (s in sources) {
                val raw = s.raw ?: continue
                marks[s.id] = when (s.kind) {
                    "highlight" -> raw.copy(body = null)
                    "reply" -> {
                        val parent = byDict[s.dict.getDictionaryObject(IRT)] ?: continue
                        if (parent.raw == null || parent.page != s.page) continue
                        raw.copy(parentId = legacy[parent]?.id ?: parent.id)
                    }
                    else -> raw
                }
                legacy[s]?.let { marks[it.id] = it }
            }
            // Foreign orphan/cyclic reply dictionaries remain intact in the PDF. Do not surface
            // them as page notes or attach their descendants to an unrelated managed root.
            marks.keys.retainAll(rootedIds(marks.values))
        }

        fun visibleMarks(): List<NativeMark> {
            val ids = hashSetOf<String>()
            for (s in sources) {
                // A NoView reply suppresses its page icon but is still part of the comment thread.
                val invisible = if (s.kind == "reply") 1 or 2 else 1 or 2 or 32
                if (s.dict.getInt("F",0) and invisible == 0) {
                    ids.add(s.id); legacy[s]?.let { ids.add(it.id) }
                }
            }
            val visible = marks.values.filter { it.id in ids }
            val rooted = rootedIds(visible)
            return visible.filter { it.id in rooted }
        }

        private fun rootedIds(values: Collection<NativeMark>): Set<String> {
            val rooted = values.filter { it.kind != "reply" }.mapTo(hashSetOf()) { it.id }
            val children = values.filter { it.kind == "reply" }.groupBy { it.parentId }
            val queue = ArrayDeque(rooted)
            while (queue.isNotEmpty()) for (child in children[queue.removeFirst()].orEmpty()) {
                if (rooted.add(child.id)) queue.addLast(child.id)
            }
            return rooted
        }
    }

    private fun materializeLegacy(doc: PDDocument, catalog: Catalog) {
        val children = catalog.all.groupBy { it.getDictionaryObject(IRT) }
        val popups = catalog.all.filter { it.getNameAsString(COSName.SUBTYPE) == "Popup" }.groupBy { it.getDictionaryObject(COSName.PARENT) }
        for ((source, discussion) in catalog.legacy) {
            val highlight = source.dict
            val replies = children[highlight].orEmpty().filter { it.getNameAsString(RT,"R") == "R" }
            val companions = popups[highlight].orEmpty() + listOfNotNull(highlight.getCOSDictionary(POPUP))
            if (highlight.lockedMark() || replies.any { it.lockedMark() } || companions.any { it.lockedMark() }) continue
            val root = COSDictionary()
            for (key in listOf("QuadPoints", "F", "Contents", "RC", "Subj", "T", "M", "CreationDate", "ReflowDateMillis", "ReflowQuote", "Popup")) {
                highlight.getItem(key)?.let { root.setItem(key, it) }
            }
            // Preserve even oblique external QuadPoints, original text encoding and rich content.
            write(doc, doc.getPage(source.page-1), discussion, root, discussion)
            source.array.add(root)
            for (reply in replies) {
                reply.setItem(IRT, root)
                if (reply.isTextReply()) setReplyFlags(reply)
            }
            for (popup in companions) popup.setItem(COSName.PARENT, root)
            for (key in listOf("Contents", "RC", "Popup")) highlight.removeItem(COSName.getPDFName(key))
        }
    }

    private fun edit(doc: PDDocument, upserts: List<NativeMark>, deletes: Set<String>) {
        require(upserts.distinctBy { it.id }.size == upserts.size && upserts.none { it.id in deletes }) { "批注编号冲突" }
        val initial = Catalog(doc)
        for (s in initial.sources) {
            if (s.dict.getString(ID) != s.id) {
                if (s.dict.lockedMark()) doc.getPage(s.page-1).pinLockedMark(s.dict, s.id)
                else s.dict.setString(ID,s.id)
            }
        }
        materializeLegacy(doc, initial)
        val catalog = if (initial.legacy.isEmpty()) initial else Catalog(doc)
        val known = catalog.sources.associateBy { it.id }
        val remaining = catalog.marks.toMutableMap()
        val changed = upserts.filter { catalog.marks[it.id] != it }
        for (m in changed) {
            require(m.id.isNotBlank() && m.kind in subtypes && m.page in 1..doc.numberOfPages) { "无效批注或页码" }
            require(m.kind != "highlight" || m.body == null) { "高亮不含评论" }
            require(m.kind != "discussion" || !m.body.isNullOrBlank()) { "讨论缺少正文" }
            require((m.kind == "reply") == (m.parentId != null)) { "回复缺少父批注" }
            known[m.id]?.let { require(it.page == m.page && it.kind == m.kind && it.id in catalog.marks) { "批注页码或类型不匹配" } }
            remaining[m.id] = m
        }
        val removed = deletes.toMutableSet()
        val children = remaining.values.filter { it.kind == "reply" }.groupBy { it.parentId }
        val queue = ArrayDeque(removed)
        while (queue.isNotEmpty()) for (child in children[queue.removeFirst()].orEmpty()) {
            if (removed.add(child.id)) queue.addLast(child.id)
        }
        require(changed.none { it.id in removed }) { "父批注已删除" }
        remaining.keys.removeAll(removed)
        val touched = removed + changed.map { it.id }
        for ((source, discussion) in catalog.legacy) {
            if (source.id in touched || discussion.id in touched) throw SecurityException("此讨论或关联批注已锁定")
        }
        val dictionaries = known.mapValuesTo(mutableMapOf()) { it.value.dict }
        for (m in changed) {
            val old = known[m.id]
            if (old != null) requireEditable(old.dict)
            val page = doc.getPage(m.page-1)
            val dict = dictionaries.getOrPut(m.id) { COSDictionary() }
            write(doc,page,m,dict,catalog.marks[m.id])
            if (old == null) {
                val array = page.cosObject.getCOSArray(COSName.ANNOTS) ?: COSArray().also { page.cosObject.setItem(COSName.ANNOTS,it) }
                array.add(dict)
            }
        }
        for (m in changed.filter { it.kind == "reply" }) {
            val visited = hashSetOf(m.id)
            var cursor = m
            while (cursor.kind == "reply") {
                val parent = requireNotNull(remaining[cursor.parentId]) { "找不到回复的父批注" }
                require(parent.page == m.page && visited.add(parent.id)) { "回复关系循环或跨页" }
                require(parent.kind in setOf("discussion","note","reply") || catalog.marks[cursor.id]?.parentId == parent.id) { "回复的父批注类型无效" }
                cursor = parent
            }
            // If conversion was skipped for a locked legacy root, its original Highlight is
            // still the native reply target and the read projection maps it to the same ID.
            val target = dictionaries[m.parentId] ?: catalog.legacy.entries.single { it.value.id == m.parentId }.key.dict
            dictionaries.getValue(m.id).setItem(IRT,target)
        }
        val discard = removed.mapNotNullTo(hashSetOf()) { dictionaries[it] }
        discard += discard.mapNotNull { it.getCOSDictionary(POPUP) }
        discard += catalog.all.filter { it.getNameAsString(COSName.SUBTYPE) == "Popup" && it.getDictionaryObject(COSName.PARENT) in discard }
        for (dict in discard) requireEditable(dict)
        require(catalog.all.none { it !in discard && it.getDictionaryObject(IRT) in discard }) { "未支持的关联批注阻止删除" }
        if (discard.isNotEmpty()) for (page in doc.pages) {
            val arr = page.cosObject.getCOSArray(COSName.ANNOTS) ?: continue
            for (i in arr.size()-1 downTo 0) if (arr.getObject(i) in discard) arr.remove(i)
            page.removePinnedMarks(discard)
        }
    }

    private fun setReplyFlags(dict: COSDictionary) {
        dict.setName(RT,"R")
        dict.setInt("F", (dict.getInt("F",0) or 32) and 4.inv()) // NoView, not printable; keep the native comment thread.
    }

    private fun requireEditable(dict: COSDictionary) {
        if (dict.lockedMark()) throw SecurityException("此批注已锁定")
    }

    private fun COSArray.numbers() = FloatArray(size()) { index ->
        (getObject(index) as? COSNumber)?.floatValue()?.takeIf { it.isFinite() } ?: return floatArrayOf()
    }
    private fun COSDictionary.numbers(key: String) = (getDictionaryObject(key) as? COSArray)?.numbers() ?: floatArrayOf()
    private fun array(values: FloatArray) = COSArray().apply { setFloatArray(values) }
    private fun flatten(points: List<XY>) = FloatArray(points.size * 2) { i -> if (i % 2 == 0) points[i/2].first else points[i/2].second }
    private fun byte(value: Float) = (255 * value.coerceIn(0f,1f)).roundToInt()
    private fun COSDictionary.argb(kind: String): Int {
        val c = numbers("C")
        val (r,g,b) = when (c.size) {
            1 -> Triple(c[0],c[0],c[0]); 3 -> Triple(c[0],c[1],c[2])
            4 -> Triple(1f - minOf(1f,c[0]+c[3]), 1f - minOf(1f,c[1]+c[3]), 1f - minOf(1f,c[2]+c[3]))
            else -> if (kind == "ink") Triple(0f,0f,0f) else Triple(1f,1f,0f)
        }
        val a = getFloat("CA",1f).takeIf { it.isFinite() } ?: 1f
        return (byte(a) shl 24) or (byte(r) shl 16) or (byte(g) shl 8) or byte(b)
    }

    private fun write(doc: PDDocument, page: PDPage, mark: NativeMark, dict: COSDictionary, old: NativeMark?) {
        val geom = page.cropGeometry()
        require(geom.width > 0 && geom.height > 0) { "无效 PDF 裁框" }
        val rects = mark.rects.ifEmpty { if (mark.kind == "note") listOf(ContentRect(.02f,.02f,.06f,.06f)) else emptyList() }
        require(rects.all { it.left in 0f..1f && it.right in 0f..1f && it.top in 0f..1f && it.bottom in 0f..1f && it.left < it.right && it.top < it.bottom }) { "无效批注位置" }
        require(mark.kind in setOf("ink","reply") || rects.isNotEmpty()) { "缺少高亮位置" }
        // Readers (including Acrobat) expect Z-order: top-left, top-right, bottom-left, bottom-right.
        var quads = rects.flatMap { r -> listOf(geom.user(r.left,r.top), geom.user(r.right,r.top), geom.user(r.left,r.bottom), geom.user(r.right,r.bottom)) }
        val originalQuads = dict.numbers("QuadPoints")
        if (mark.kind in setOf("highlight","discussion") && old?.rects == mark.rects && originalQuads.isNotEmpty() && originalQuads.size % 8 == 0) {
            quads = originalQuads.indices.step(2).map { originalQuads[it] to originalQuads[it+1] }
        }
        val strokes = if (mark.kind == "ink") mark.lines.map { line ->
            require(line.isNotEmpty() && line.all { (x,y) -> x.isFinite() && y.isFinite() }) { "无效笔迹坐标" }
            line.map { (x,y) -> geom.user(x,y) }
        }.also { require(it.isNotEmpty()) { "缺少笔迹" } } else emptyList()
        val points = quads + strokes.flatten()
        val lineWidth = dict.getCOSDictionary(COSName.BS)?.getFloat("W",1.5f)?.takeIf { it.isFinite() && it > 0 } ?: 1.5f
        val pad = if (mark.kind == "ink") lineWidth/2 else 0f
        val bounds = if (points.isEmpty()) PDRectangle(0f,0f,0f,0f) else PDRectangle().apply {
            lowerLeftX = points.minOf { it.first } - pad; lowerLeftY = points.minOf { it.second } - pad
            upperRightX = points.maxOf { it.first } + pad; upperRightY = points.maxOf { it.second } + pad
        }
        // Preserve the prior ink bounds instead of repeatedly padding them on every recolor or comment edit.
        val rect = if (mark.kind == "ink" && old?.lines == mark.lines && old.rects == mark.rects)
            dict.getCOSArray(COSName.RECT)?.let(::PDRectangle) ?: bounds else bounds
        val rgb = floatArrayOf((mark.color ushr 16 and 255)/255f,(mark.color ushr 8 and 255)/255f,(mark.color and 255)/255f)
        val opacity = (mark.color ushr 24)/255f
        dict.setName("Type","Annot"); dict.setName("Subtype",subtypes.getValue(mark.kind))
        dict.setString(ID,mark.id)
        if (!dict.containsKey(COSName.NM)) dict.setString("NM",mark.id)
        dict.setItem("P",page)
        if (mark.kind == "reply") setReplyFlags(dict) else dict.setInt("F",dict.getInt("F",0) or 4)
        if (old == null || old.author != mark.author) dict.setUnicode("T",mark.author)
        if (old == null || old.quote != mark.quote) dict.setUnicode("ReflowQuote",mark.quote)
        if (old == null || old.createdAt != mark.createdAt) dict.setMarkCreationTime(mark.createdAt)
        if (old == null || old.body != mark.body) {
            dict.removeItem(COSName.RC)
            // Explicit BOM is needed for supplementary characters and for readers using PDFDocEncoding by default.
            dict.setUnicode("Contents",mark.body)
        }
        dict.setItem("C",array(rgb)); dict.setFloat("CA",opacity); dict.setItem("Rect",rect)
        if (mark.kind in setOf("highlight","discussion")) dict.setItem("QuadPoints", array(flatten(quads)))
        if (mark.kind == "ink") {
            dict.setItem("InkList", COSArray().apply { strokes.forEach { add(array(flatten(it))) } })
            if (!dict.containsKey(COSName.BS)) dict.setItem("BS",COSDictionary().apply { setFloat("W",lineWidth) })
        }
        if (mark.kind == "note" && !dict.containsKey(COSName.NAME)) dict.setName("Name","Comment")
        val appearance = PDAppearanceStream(doc).apply { bBox = rect; resources = PDResources() }
        PDAppearanceContentStream(appearance).use { cs ->
            cs.setGraphicsStateParameters(PDExtendedGraphicsState().apply {
                strokingAlphaConstant = opacity; nonStrokingAlphaConstant = opacity
                if (mark.kind == "highlight") blendMode = BlendMode.MULTIPLY
            })
            cs.setNonStrokingColor(rgb[0],rgb[1],rgb[2]); cs.setStrokingColor(rgb[0],rgb[1],rgb[2])
            when (mark.kind) {
                "highlight" -> {
                    for ((a,b,c,d) in quads.chunked(4)) {
                        cs.moveTo(a.first,a.second); cs.lineTo(b.first,b.second); cs.lineTo(d.first,d.second); cs.lineTo(c.first,c.second); cs.closePath()
                    }
                    cs.fill()
                }
                "discussion" -> for ((a,_,c,d) in quads.chunked(4)) {
                    val height = hypot(a.first-c.first, a.second-c.second)
                    val thickness = (height * .065f).coerceIn(.25f,2f)
                    val inset = if (height > 0f) minOf(.5f,thickness/(2*height)) else 0f
                    val dx = (a.first-c.first)*inset; val dy = (a.second-c.second)*inset
                    cs.setLineWidth(thickness); cs.moveTo(c.first+dx,c.second+dy); cs.lineTo(d.first+dx,d.second+dy); cs.stroke()
                }
                "ink" -> {
                    cs.setLineWidth(lineWidth); cs.setLineCapStyle(1); cs.setLineJoinStyle(1)
                    for (line in strokes) {
                        val (x,y) = line.first(); cs.moveTo(x,y)
                        if (line.size == 1) cs.lineTo(x,y) else for (i in 1 until line.size) cs.lineTo(line[i].first,line[i].second)
                        cs.stroke()
                    }
                }
                "note" -> {
                    val x = rect.lowerLeftX; val y = rect.lowerLeftY; val w = rect.width; val h = rect.height
                    cs.moveTo(x,y+h); cs.lineTo(x+w,y+h); cs.lineTo(x+w,y+h*.2f); cs.lineTo(x+w*.35f,y+h*.2f)
                    cs.lineTo(x+w*.1f,y); cs.lineTo(x+w*.1f,y+h*.2f); cs.lineTo(x,y+h*.2f); cs.closePath(); cs.fill()
                    cs.setStrokingColor(.2f); cs.setLineWidth(minOf(w,h)*.04f)
                    for (dy in listOf(.72f,.48f)) { cs.moveTo(x+w*.18f,y+h*dy); cs.lineTo(x+w*.82f,y+h*dy); cs.stroke() }
                }
            }
        }
        dict.setItem("AP", PDAppearanceDictionary().apply { setNormalAppearance(appearance) })
    }
}
