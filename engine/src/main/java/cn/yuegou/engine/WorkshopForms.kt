package cn.yuegou.engine

import com.tom_roush.pdfbox.cos.*
import com.tom_roush.pdfbox.pdmodel.*
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.*
import com.tom_roush.pdfbox.pdmodel.interactive.form.*
import com.tom_roush.pdfbox.util.Matrix
import kotlin.math.min

internal data class WorkshopField(val field: PDTerminalField, val info: FormFieldInfo)

private fun PDField.inherited(key: COSName): COSBase? = generateSequence(this) { it.parent }
    .mapNotNull { it.cosObject.getDictionaryObject(key) }.firstOrNull()

/** Validate the graph before PDFBox resolves inheritable properties through /Parent. */
internal fun validateWorkshopForm(form: PDAcroForm) {
    val roots = form.cosObject.getCOSArray(COSName.FIELDS) ?: return
    val visited = mutableSetOf<COSDictionary>()
    fun visit(node: COSDictionary, parent: COSDictionary?, depth: Int) {
        require(depth < 100 && visited.add(node)) { "表单字段树重复、循环或过深" }
        val declaredParent = node.getDictionaryObject(COSName.PARENT)
        require(declaredParent == null || declaredParent === parent) { "表单字段的父子引用不一致" }
        node.getCOSArray(COSName.KIDS)?.let { kids ->
            for (i in 0 until kids.size()) visit(requireNotNull(kids.getObject(i) as? COSDictionary) { "表单控件无效" }, node, depth + 1)
        }
    }
    for (i in 0 until roots.size()) visit(requireNotNull(roots.getObject(i) as? COSDictionary) { "表单字段无效" }, null, 0)
}

internal fun workshopFields(doc: PDDocument): List<WorkshopField> {
    val form = doc.documentCatalog.getAcroForm(null) ?: return emptyList()
    validateWorkshopForm(form)
    require(!form.hasXFA()) { "不支持 XFA 动态表单" }
    val names = mutableSetOf<String>()
    return form.fieldTree.filterIsInstance<PDTerminalField>().mapNotNull { field ->
        val name = field.fullyQualifiedName
        require(!name.isNullOrBlank() && names.add(name)) { "表单字段名称为空或重复：$name" }
        val flags = (field.inherited(COSName.FF) as? COSNumber)?.intValue() ?: 0
        if (flags and 1 != 0 || field.widgets.none { !it.isHidden && !it.isInvisible && !it.isNoView }) return@mapNotNull null
        val options = if (field is PDChoice) field.optionsExportValues else emptyList()
        val kind: String
        val value: String
        when (field) {
            is PDTextField -> {
                // PDF flag bit numbers are one-based. These formats require special handling of the value/appearance.
                val specialText = (1 shl 13) or (1 shl 20) or (1 shl 24) or (1 shl 25)
                if (flags and specialText != 0) return@mapNotNull null
                kind = "text"; value = field.value
            }
            is PDCheckBox -> {
                if (flags and ((1 shl 15) or (1 shl 16)) != 0) return@mapNotNull null
                kind = "check"; value = ((field.inherited(COSName.V) as? COSName)?.name ?: "Off").let { (it != "Off").toString() }
            }
            is PDChoice -> {
                if (flags and (1 shl 21) != 0 || options.distinct().size != options.size) return@mapNotNull null
                kind = "choice"; value = field.value.firstOrNull().orEmpty()
            }
            else -> return@mapNotNull null
        }
        WorkshopField(field, FormFieldInfo(name, field.alternateFieldName?.takeIf { it.isNotBlank() } ?: name, value, options, kind,
            if (field is PDChoice) field.optionsDisplayValues else options))
    }
}

internal fun ensureWorkshopDefaults(form: PDAcroForm) {
    val resources = form.defaultResources ?: PDResources().also { form.defaultResources = it }
    val helv = COSName.getPDFName("Helv")
    if (!resources.fontNames.contains(helv)) resources.put(helv, PDType1Font.HELVETICA)
    if (form.defaultAppearance.isNullOrBlank()) form.defaultAppearance = "/Helv 0 Tf 0 g"
}

internal fun prepareWorkshopAppearances(doc: PDDocument) {
    val form = doc.documentCatalog.getAcroForm(null) ?: return
    if (form.needAppearances) { fillWorkshopFields(doc, emptyMap()); return }
    val missing = workshopFields(doc).filter { entry ->
        entry.field.widgets.any { it.normalAppearanceStream == null } &&
            (entry.field is PDCheckBox || entry.info.value.isNotEmpty())
    }.associate { it.info.name to it.info.value }
    if (missing.isNotEmpty()) fillWorkshopFields(doc, missing)
}

internal fun fillWorkshopFields(doc: PDDocument, values: Map<String, String>) {
    val form = requireNotNull(doc.documentCatalog.getAcroForm(null)) { "文档没有交互表单" }
    val entries = workshopFields(doc).associateBy { it.info.name }
    for (name in values.keys) require(name in entries) { "未知、只读或不支持的字段：$name" }
    require(!form.cosObject.containsKey(COSName.CO)) { "不支持带计算顺序的表单填写" }
    val edits = values.toMutableMap()
    if (form.needAppearances) {
        // Clearing NeedAppearances is a document-wide operation. Do not leave other values stale.
        for (field in form.fieldTree.filterIsInstance<PDTerminalField>()) {
            val entry = entries[field.fullyQualifiedName]
            if (entry != null) edits.putIfAbsent(entry.info.name, entry.info.value)
            else require(field.valueAsString.isNullOrBlank() || field.widgets.all { it.normalAppearanceStream != null }) {
                "无法生成其他字段的打印外观：${field.fullyQualifiedName}"
            }
        }
    }
    ensureWorkshopDefaults(form)
    val textAppearance by lazy {
        val strings = edits.mapNotNull { (name, value) ->
            when (val field = entries.getValue(name).field) {
                is PDTextField -> value
                is PDChoice -> field.optionsDisplayValues.getOrNull(field.optionsExportValues.indexOf(value)) ?: value
                else -> null
            }
        }
        WorkshopFieldText(doc, strings)
    }
    val attached = doc.pages.flatMap { page -> page.annotations.map { it.cosObject } }.toSet()
    for ((name, value) in edits) {
        val field = entries.getValue(name).field
        require(!field.cosObject.containsKey(COSName.AA) && field.widgets.all { it.cosObject in attached && !it.cosObject.containsKey(COSName.AA) }) {
            "字段缺少页面控件或依赖交互脚本：$name"
        }
        when (field) {
            is PDCheckBox -> setChecked(doc, field, value)
            is PDVariableText -> {
                val visible = when (field) {
                    is PDChoice -> {
                        val index = field.optionsExportValues.indexOf(value)
                        require(index >= 0 || (field is PDComboBox && field.isEdit) || value.isEmpty()) { "无效的选项：$value" }
                        field.cosObject.removeItem(COSName.I)
                        field.optionsDisplayValues.getOrNull(index) ?: value
                    }
                    is PDTextField -> {
                        val maxLen = (field.inherited(COSName.MAX_LEN) as? COSNumber)?.intValue() ?: 0
                        require(maxLen <= 0 || value.codePointCount(0, value.length) <= maxLen) { "字段文字超过长度限制：$name" }
                        require(field.fieldFlags and (1 shl 12) != 0 || ('\n' !in value && '\r' !in value)) { "单行字段不能输入换行：$name" }
                        value
                    }
                    else -> error("不支持的文本字段")
                }
                field.cosObject.setString(COSName.V, value)
                for (widget in field.widgets) {
                    val stream = widgetAppearance(doc, widget) { out, w, h ->
                        if (visible.isNotEmpty()) textAppearance.draw(out, visible, w, h, field.q, field.defaultAppearance)
                    }
                    if (visible.isNotEmpty()) textAppearance.attach(stream)
                    // Discard rollover/down states that could still display the old text.
                    widget.appearance = PDAppearanceDictionary().apply { setNormalAppearance(stream) }
                    widget.cosObject.removeItem(COSName.AS)
                }
            }
        }
        field.widgets.filterNot { it.isInvisible || it.isHidden || it.isNoView }.forEach { it.isPrinted = true }
    }
    form.needAppearances = false
}

private fun setChecked(doc: PDDocument, field: PDCheckBox, value: String) {
    require(field.exportValues.isEmpty()) { "不支持含独立导出值的复选框" }
    val widgets = field.widgets
    val existing = widgets.flatMap { widget ->
        val normal = widget.appearance?.normalAppearance
        if (normal?.isSubDictionary == true) normal.subDictionary.keys.map { it.name }.filter { it != "Off" } else emptyList()
    }.distinct()
    require(existing.size <= 1) { "不支持不同选中状态共用同一复选框" }
    val on = existing.singleOrNull() ?: field.cosObject.getNameAsString(COSName.V)?.takeIf { it != "Off" } ?: "Yes"
    val state = when {
        value.equals("false", true) || value == "Off" || value == "0" -> "Off"
        value.equals("true", true) || value == on || value == "1" -> on
        else -> throw IllegalArgumentException("无效的勾选值：$value")
    }
    for (widget in widgets) {
        val ap = widget.appearance ?: PDAppearanceDictionary().also { widget.appearance = it }
        val normal = ap.normalAppearance
        val states = if (normal?.isSubDictionary == true) normal.cosObject as COSDictionary else COSDictionary()
        for (s in listOf("Off", on)) if (states.getDictionaryObject(s) !is COSStream) {
            val stream = widgetAppearance(doc, widget) { out, w, h ->
                if (s != "Off") {
                    out.setStrokingColor(0f); out.setLineWidth(min(w, h) * .1f)
                    out.moveTo(w * .1f, h * .5f); out.lineTo(w * .37f, h * .19f); out.lineTo(w * .89f, h * .85f); out.stroke()
                }
            }
            states.setItem(s, stream)
        }
        ap.cosObject.setItem(COSName.N, states)
        widget.setAppearanceState(state)
    }
    field.cosObject.setName(COSName.V, state)
}

private fun widgetAppearance(doc: PDDocument, widget: PDAnnotationWidget, paint: (PDPageContentStream, Float, Float) -> Unit): PDAppearanceStream {
    val rect = requireNotNull(widget.rectangle) { "表单控件缺少矩形" }
    require(rect.width > 0 && rect.height > 0 && rect.width.isFinite() && rect.height.isFinite()) { "表单控件尺寸无效" }
    val mk = widget.appearanceCharacteristics
    val rotation = quarterTurn(mk?.rotation ?: 0)
    val w = if (rotation % 180 == 0) rect.width else rect.height
    val h = if (rotation % 180 == 0) rect.height else rect.width
    val stream = PDAppearanceStream(doc).apply {
        resources = PDResources(); bBox = PDRectangle(w, h)
        val matrix = when (rotation) {
            90 -> Matrix(0f, 1f, -1f, 0f, h, 0f)
            180 -> Matrix(-1f, 0f, 0f, -1f, w, h)
            270 -> Matrix(0f, -1f, 1f, 0f, 0f, w)
            else -> Matrix()
        }
        setMatrix(matrix.createAffineTransform())
    }
    PDPageContentStream(doc, stream).use { out ->
        mk?.background?.let { out.setNonStrokingColor(it); out.addRect(0f, 0f, w, h); out.fill() }
        mk?.borderColour?.let {
            val weight = (widget.borderStyle?.width ?: 1f).coerceIn(0f, min(w, h) / 2)
            if (weight > 0f) {
                out.setStrokingColor(it); out.setLineWidth(weight); out.addRect(weight / 2, weight / 2, w - weight, h - weight); out.stroke()
            }
        }
        out.beginMarkedContent(COSName.TX); paint(out, w, h); out.endMarkedContent()
    }
    return stream
}
