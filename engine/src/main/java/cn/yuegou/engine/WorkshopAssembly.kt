package cn.yuegou.engine

import com.tom_roush.pdfbox.contentstream.operator.Operator
import com.tom_roush.pdfbox.cos.*
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.multipdf.PDFCloneUtility
import com.tom_roush.pdfbox.pdfparser.PDFStreamParser
import com.tom_roush.pdfbox.pdfwriter.ContentStreamWriter
import com.tom_roush.pdfbox.pdmodel.*
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationWidget
import com.tom_roush.pdfbox.pdmodel.interactive.action.PDActionGoTo
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.*
import com.tom_roush.pdfbox.pdmodel.interactive.form.PDAcroForm
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Collections
import java.util.IdentityHashMap

internal fun assembleWorkshop(cacheDir: File, sheets: List<Sheet>, staged: File) {
    val sources = sheets.groupBy { it.file }
    val outputPages = mutableMapOf<Sheet, PDPage>()
    val labels = mutableMapOf<Sheet, String>()
    PDDocument(MemoryUsageSetting.setupMixed(16L * 1024 * 1024).setTempDir(cacheDir)).use { output ->
        val mergedForm = PDAcroForm(output)
        val roots = COSArray()
        val rootNames = mutableSetOf<String>()
        mergedForm.cosObject.setItem(COSName.FIELDS, roots)
        mergedForm.defaultResources = PDResources()
        for ((sourceIndex, group) in sources.entries.withIndex()) {
            openWorkshopDocument(cacheDir, group.key).use { source ->
                checkWorkshopRewrite(source)
                val catalog = source.documentCatalog
                val byNumber = group.value.associateBy { it.page }
                require(byNumber.keys.all { it in 1..source.numberOfPages }) { "来源页码越界" }
                val selected = LinkedHashMap<Sheet, PDPage>()
                for ((index, page) in source.pages.withIndex()) byNumber[index + 1]?.let { selected[it] = page }
                require(selected.size == group.value.size) { "来源页树与标称页数不一致" }
                val originalLabels = catalog.pageLabels?.labelsByPageIndices
                originalLabels?.let { for (sheet in selected.keys) labels[sheet] = it[sheet.page - 1] }
                val form = catalog.getAcroForm(null)
                if (form != null) prepareWorkshopAppearances(source)
                if (sources.size == 1 && selected.size == source.numberOfPages) {
                    // Keep the entire catalog (bookmarks, tagging, named destinations, etc.).
                    // Materialize inherited objects while the original page tree still exists.
                    selected.forEach { (sheet, page) -> preparePage(page, sheet.rotation) }
                    val tree = PDPageTree()
                    sheets.forEach { tree.add(selected.getValue(it)) }
                    catalog.cosObject.setItem(COSName.PAGES, tree)
                    if (labels.isNotEmpty()) installLabels(source, sheets, labels)
                    source.save(staged)
                    return
                }
                // These structures bind to document-wide indexes, names or rendering settings.
                for (key in listOf("StructTreeRoot", "OCProperties", "OutputIntents", "Threads", "Collection", "AA", "OpenAction", "Outlines")) {
                    require(!catalog.cosObject.containsKey(key)) { "此文档含不支持跨文档重组的结构：$key" }
                }
                catalog.cosObject.getCOSDictionary(COSName.NAMES)?.let { names ->
                    require(names.keySet().all { it == COSName.DESTS }) { "不支持拆分或合并含附件或脚本的文档" }
                }
                val pagesKept = selected.values.map { it.cosObject }.toSet()
                val widgets = mutableSetOf<COSDictionary>()
                selected.forEach { (_, page) ->
                    for (annotation in page.annotations) {
                        if (annotation is PDAnnotationLink) localizeLink(source, annotation, pagesKept)
                        if (annotation is PDAnnotationWidget) {
                            require(widgets.add(annotation.cosObject)) { "控件被挂在多页上" }
                            annotation.page = page
                        }
                    }
                }
                val cloner = PDFCloneUtility(output)
                val keptRoots = mutableListOf<COSDictionary>()
                if (form != null) {
                    require(!form.cosObject.containsKey(COSName.CO)) { "不支持跨页拆分或合并计算表单" }
                    val seen = mutableSetOf<COSDictionary>()
                    val keptWidgets = mutableSetOf<COSDictionary>()
                    val fields = form.cosObject.getCOSArray(COSName.FIELDS) ?: COSArray()
                    for (i in 0 until fields.size()) {
                        val root = fields.getObject(i) as? COSDictionary ?: error("表单字段结构无效")
                        if (pruneField(root, widgets, keptWidgets, seen, 0)) keptRoots += root
                    }
                    require(keptWidgets == widgets) { "存在未登记在表单内的控件" }
                    if (keptRoots.isNotEmpty()) {
                        ensureWorkshopDefaults(form)
                        val fontNames = mergeResources(form, mergedForm, cloner, sourceIndex + 1)
                        for (root in keptRoots) {
                            val name = requireNotNull(root.getString(COSName.T)) { "表单字段缺少名称" }
                            require(name.isNotBlank() && '.' !in name) { "表单字段名称无效：$name" }
                            var unique = name
                            var attempt = 1
                            while (!rootNames.add(unique)) unique = "s${sourceIndex + 1}_${attempt++}_$name"
                            root.setString(COSName.T, unique)
                            if (!root.containsKey(COSName.DA)) root.setString(COSName.DA, form.defaultAppearance)
                            if (!root.containsKey(COSName.Q)) root.setInt(COSName.Q, form.q)
                            renameFonts(root, fontNames)
                        }
                    }
                } else require(widgets.isEmpty()) { "页面有控件，但文档缺少交互表单" }
                selected.forEach { (sheet, page) -> preparePage(page, sheet.rotation) }
                checkSelectedGraph(selected.values.map { it.cosObject } + keptRoots, pagesKept)
                selected.forEach { (sheet, page) -> outputPages[sheet] = PDPage(cloner.cloneForNewDocument(page) as COSDictionary) }
                keptRoots.forEach { roots.add(cloner.cloneForNewDocument(it)) }
                output.version = maxOf(output.version, source.version)
            }
        }
        if (roots.size() > 0) {
            ensureWorkshopDefaults(mergedForm)
            mergedForm.needAppearances = false
            output.documentCatalog.acroForm = mergedForm
        }
        sheets.forEach { output.addPage(outputPages.getValue(it)) }
        if (labels.isNotEmpty()) installLabels(output, sheets, labels)
        output.save(staged)
    }
}

private fun installLabels(doc: PDDocument, sheets: List<Sheet>, labels: Map<Sheet, String>) {
    val nums = COSArray()
    sheets.forEachIndexed { index, sheet ->
        nums.add(COSInteger.get(index.toLong()))
        nums.add(COSDictionary().apply { setString(COSName.P, labels[sheet] ?: (index + 1).toString()) })
    }
    doc.documentCatalog.cosObject.setItem(COSName.PAGE_LABELS, COSDictionary().apply { setItem(COSName.NUMS, nums) })
}

private fun preparePage(page: PDPage, rotation: Int) {
    page.resources = page.resources ?: PDResources()
    page.mediaBox = page.mediaBox
    page.cropBox = page.cropBox
    page.rotation = quarterTurn(page.rotation + rotation % 360)
    for (annotation in page.annotations.filterIsInstance<PDAnnotationWidget>()) {
        if (!annotation.isInvisible && !annotation.isHidden && !annotation.isNoView) annotation.isPrinted = true
    }
    page.cosObject.removeItem(COSName.PARENT)
}

private fun localizeLink(source: PDDocument, link: PDAnnotationLink, selected: Set<COSDictionary>) {
    val action = link.action
    val destination = if (action is PDActionGoTo) action.destination else link.destination
    val resolved = when (destination) {
        null -> return
        is PDNamedDestination -> requireNotNull(source.documentCatalog.findNamedDestinationPage(destination)) { "命名链接目标不存在" }
        is PDPageDestination -> destination
        else -> throw IllegalArgumentException("无法解析页面链接")
    }
    val target = resolved.page ?: resolved.retrievePageNumber().takeIf { it in 0 until source.numberOfPages }?.let(source::getPage)
    require(target != null && target.cosObject in selected) { "所选页面的链接指向未选页面" }
    resolved.page = target
    if (action is PDActionGoTo) action.destination = resolved else link.destination = resolved
}

/** Prune both directions of the widget tree before cloning. Merged field/widget dictionaries
 * have no Kids; separate widgets can share one field across multiple selected pages. */
private fun pruneField(node: COSDictionary, widgets: Set<COSDictionary>, kept: MutableSet<COSDictionary>, seen: MutableSet<COSDictionary>, depth: Int): Boolean {
    require(depth < 100 && seen.add(node)) { "表单字段树循环或过深" }
    if (node in widgets) {
        require(!node.containsKey(COSName.KIDS)) { "不支持带子字段的页面控件" }
        kept += node
        return true
    }
    val kids = node.getCOSArray(COSName.KIDS) ?: return false
    val remaining = COSArray()
    for (i in 0 until kids.size()) {
        val child = kids.getObject(i) as? COSDictionary ?: error("表单子字段无效")
        if (pruneField(child, widgets, kept, seen, depth + 1)) {
            child.setItem(COSName.PARENT, node)
            remaining.add(child)
        }
    }
    if (remaining.size() == 0) return false
    // Radio/button export arrays index into Kids. A partial group would change their meaning.
    require(remaining.size() == kids.size() || !node.containsKey(COSName.OPT) || node.getNameAsString(COSName.FT) != "Btn") { "不能拆开具有导出值的按钮组" }
    node.setItem(COSName.KIDS, remaining)
    return true
}

private fun mergeResources(source: PDAcroForm, dest: PDAcroForm, cloner: PDFCloneUtility, index: Int): Map<COSName, COSName> {
    val renamed = mutableMapOf<COSName, COSName>()
    val target = dest.defaultResources.cosObject
    val incoming = source.defaultResources.cosObject
    for (kind in incoming.keySet()) {
        if (kind == COSName.PROC_SET) continue // obsolete resource hint
        val group = requireNotNull(incoming.getCOSDictionary(kind)) { "无法合并表单资源：${kind.name}" }
        val into = target.getCOSDictionary(kind) ?: COSDictionary().also { target.setItem(kind, it) }
        for (key in group.keySet()) {
            var unique = key
            if (into.containsKey(key)) {
                require(kind == COSName.FONT) { "不同来源的表单资源重名：${key.name}" }
                var attempt = 1
                do { unique = COSName.getPDFName("W${index}_${attempt++}_${key.name}") } while (into.containsKey(unique))
                renamed[key] = unique
            }
            into.setItem(unique, cloner.cloneForNewDocument(group.getItem(key)))
        }
    }
    return renamed
}

private fun renameFonts(node: COSDictionary, names: Map<COSName, COSName>) {
    if (names.isEmpty()) return
    val da = node.getDictionaryObject(COSName.DA) as? COSString
    if (da != null) {
        val parser = PDFStreamParser(da.bytes)
        parser.parse()
        val tokens = parser.tokens.toMutableList()
        for (i in 2 until tokens.size) {
            if ((tokens[i] as? Operator)?.name == "Tf") names[tokens[i - 2]]?.let { tokens[i - 2] = it }
        }
        val bytes = ByteArrayOutputStream()
        ContentStreamWriter(bytes).writeTokens(tokens)
        node.setItem(COSName.DA, COSString(bytes.toByteArray()))
    }
    node.getCOSArray(COSName.KIDS)?.let { kids -> for (i in 0 until kids.size()) renameFonts(kids.getObject(i) as COSDictionary, names) }
}

private val nonPortableActions = setOf("JavaScript", "ResetForm", "SubmitForm", "ImportData", "Hide", "GoToE", "SetOCGState")

/** Prevent reachable references through links, popups or custom dictionaries from importing
 * the discarded page tree behind the caller's back. Scripted/field-name actions cannot be relocated. */
private fun checkSelectedGraph(roots: List<COSDictionary>, selected: Set<COSDictionary>) {
    val seen = Collections.newSetFromMap(IdentityHashMap<COSBase, Boolean>())
    val work = ArrayDeque<COSBase>().apply { addAll(roots) }
    while (work.isNotEmpty()) {
        val value = work.removeLast()
        if (!seen.add(value)) continue
        when (value) {
            is COSObject -> value.`object`?.let(work::add)
            is COSDictionary -> {
                val type = value.getNameAsString(COSName.TYPE)
                require(type != "Pages" && (type != "Page" || value in selected)) { "所选内容仍引用未选页面" }
                if (value.getNameAsString(COSName.S) == "GoTo") {
                    val target = value.getCOSArray(COSName.D)
                    require(target != null && target.size() > 0 && target.getObject(0) in selected) { "无法迁移指向未选页面或未解析名称的跳转" }
                }
                require(value.getNameAsString(COSName.S) !in nonPortableActions) { "不支持跨文档迁移此交互动作" }
                value.values.forEach(work::add)
            }
            is COSArray -> value.forEach(work::add)
        }
    }
}
