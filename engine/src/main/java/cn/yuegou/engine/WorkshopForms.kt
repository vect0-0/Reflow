package cn.yuegou.engine

import com.tom_roush.pdfbox.cos.*
import com.tom_roush.pdfbox.pdmodel.*
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.*
import com.tom_roush.pdfbox.pdmodel.interactive.form.*
import com.tom_roush.pdfbox.util.Matrix
import kotlin.math.min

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

internal fun ensureWorkshopDefaults(form: PDAcroForm) {
    val resources = form.defaultResources ?: PDResources().also { form.defaultResources = it }
    val helv = COSName.getPDFName("Helv")
    if (!resources.fontNames.contains(helv)) resources.put(helv, PDType1Font.HELVETICA)
    if (form.defaultAppearance.isNullOrBlank()) form.defaultAppearance = "/Helv 0 Tf 0 g"
}

/** Preserve existing widget values and appearance streams during assembly, without editing them. */
internal fun prepareWorkshopAppearances(doc: PDDocument) {
    val form = doc.documentCatalog.getAcroForm(null) ?: return
    if (!form.needAppearances) return
    require(form.fieldTree.filterIsInstance<PDTerminalField>().all { field ->
        field.valueAsString.isNullOrBlank() || field.widgets.all { it.normalAppearanceStream != null }
    }) { "该 PDF 的控件缺少外观，无法安全整理页面" }
}
