package cn.yuegou.engine

import android.content.Context
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Full PDF field name, accessible label, current value and (for choices) export values. */
data class FormFieldInfo(val name: String, val label: String, val value: String, val options: List<String>, val kind: String,
                         val labels: List<String> = options)

/** One-based source page and additional clockwise rotation in multiples of 90 degrees. */
data class Sheet(val file: File, val page: Int, val rotation: Int = 0)

/** Displayed CropBox coordinates, (0,0) at top left. Rotation is clockwise about the box center.
 * Stroke coordinates are fractions of this object's unrotated width and height. */
data class PageAddition(
    val page: Int, val kind: String, val x: Float, val y: Float, val width: Float, val height: Float,
    val rotation: Int = 0, val text: String = "", val image: File? = null,
    val lines: List<List<Pair<Float, Float>>> = emptyList()
)

/** Blocking file operations. Publish to a separate output in an existing writable directory. */
object PdfWorkshop {
    fun fields(ctx: Context, input: File): List<FormFieldInfo> = openWorkshopDocument(ctx, input).use { document ->
        require(!document.isEncrypted || document.currentAccessPermission.canExtractContent()) { "加密 PDF 不允许读取字段" }
        workshopFields(document).map { it.info }
    }

    fun assemble(ctx: Context, pages: List<Sheet>, output: File) {
        require(pages.isNotEmpty()) { "请至少保留一页" }
        val sheets = pages.map { it.copy(file = it.file.canonicalFile) }
        sheets.forEach { require(it.page >= 1 && it.rotation % 90 == 0) { "页码须从 1 开始，页面旋转须为 90 度的倍数" } }
        require(sheets.distinctBy { it.file to it.page }.size == sheets.size) { "同一来源页不能重复插入，请选择不同页面" }
        PDFBoxResourceLoader.init(ctx.applicationContext)
        publishCopy(output, sheets.map { it.file }.toSet()) { staged -> assembleWorkshop(ctx.cacheDir, sheets, staged) }
    }

    fun decorate(ctx: Context, input: File, output: File, fieldValues: Map<String, String>, objects: List<PageAddition>) {
        val sources = buildSet { add(input); objects.mapNotNullTo(this) { it.image } }
        publishCopy(output, sources) { staged ->
            openWorkshopDocument(ctx, input).use { doc ->
                checkWorkshopRewrite(doc)
                if (fieldValues.isNotEmpty()) fillWorkshopFields(doc, fieldValues)
                prepareWorkshopAppearances(doc)
                for ((pageNumber, additions) in objects.groupBy { it.page }) {
                    require(pageNumber in 1..doc.numberOfPages) { "添加对象的页码越界：$pageNumber" }
                    appendWorkshopObjects(doc, doc.getPage(pageNumber - 1), additions)
                }
                doc.save(staged)
            }
        }
    }
}

internal fun openWorkshopDocument(ctx: Context, input: File): PDDocument {
    PDFBoxResourceLoader.init(ctx.applicationContext)
    return openWorkshopDocument(ctx.cacheDir, input)
}

internal fun openWorkshopDocument(cacheDir: File, input: File): PDDocument {
    return try {
        val memory = MemoryUsageSetting.setupMixed(16L * 1024 * 1024).setTempDir(cacheDir)
        PDDocument.load(input, memory)
    } catch (e: InvalidPasswordException) {
        throw IllegalArgumentException("无法打开需要密码的加密 PDF", e)
    }
}

internal fun checkWorkshopRewrite(doc: PDDocument) {
    require(!doc.isEncrypted) { "无法安全重写加密 PDF，仅可导出未修改的原件" }
    val form = doc.documentCatalog.getAcroForm(null)
    require(form?.hasXFA() != true) { "不支持重写 XFA 动态表单" }
    form?.let(::validateWorkshopForm)
    require(!doc.documentCatalog.cosObject.containsKey(COSName.PERMS) && doc.signatureDictionaries.isEmpty()) {
        "无法重写带有数字签名或认证的 PDF"
    }
}

private fun publishCopy(output: File, sources: Set<File>, write: (File) -> Unit) {
    val target = output.canonicalFile
    require(sources.none { source -> source.canonicalFile == target ||
        (target.exists() && source.exists() && Files.isSameFile(source.toPath(), target.toPath())) }) { "输出不能覆盖原件" }
    val directory = requireNotNull(target.parentFile)
    val staged = File.createTempFile(".pdf-workshop-", ".tmp", directory)
    try {
        write(staged)
        Files.move(staged.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        staged.delete()
    }
}

internal fun quarterTurn(rotation: Int): Int {
    require(rotation % 90 == 0) { "不支持非直角 PDF 页面或控件旋转" }
    return Math.floorMod(rotation, 360)
}
