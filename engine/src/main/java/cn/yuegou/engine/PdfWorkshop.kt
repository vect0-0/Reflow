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

/** One-based source page and additional clockwise rotation in multiples of 90 degrees. */
data class Sheet(val file: File, val page: Int, val rotation: Int = 0)

/** Blocking file operations. Publish to a separate output in an existing writable directory. */
object PdfWorkshop {
    fun validateSource(ctx: Context, input: File) = openWorkshopDocument(ctx, input).use(::checkWorkshopRewrite)

    fun assemble(ctx: Context, pages: List<Sheet>, output: File) {
        require(pages.isNotEmpty()) { "请至少保留一页" }
        val sheets = pages.map { it.copy(file = it.file.canonicalFile) }
        sheets.forEach { require(it.page >= 1 && it.rotation % 90 == 0) { "页码须从 1 开始，页面旋转须为 90 度的倍数" } }
        require(sheets.distinctBy { it.file to it.page }.size == sheets.size) { "同一来源页不能重复插入，请选择不同页面" }
        PDFBoxResourceLoader.init(ctx.applicationContext)
        publishCopy(output, sheets.map { it.file }.toSet()) { staged -> assembleWorkshop(ctx.cacheDir, sheets, staged) }
    }

}

internal fun openWorkshopDocument(ctx: Context, input: File): PDDocument {
    PDFBoxResourceLoader.init(ctx.applicationContext)
    return openWorkshopDocument(ctx.cacheDir, input)
}

internal fun openWorkshopDocument(cacheDir: File, input: File): PDDocument {
    return try {
        val memory = MemoryUsageSetting.setupMainMemoryOnly(16L * 1024 * 1024)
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
