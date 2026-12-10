package cn.yuegou.engine

import com.tom_roush.pdfbox.contentstream.operator.Operator
import com.tom_roush.pdfbox.cos.COSFloat
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSString
import com.tom_roush.pdfbox.pdfwriter.ContentStreamWriter
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.font.PDType0Font
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAppearanceStream
import com.tom_roush.pdfbox.util.Matrix
import java.io.ByteArrayOutputStream
import kotlin.math.min

/** Encode the displayed strings before PDFBox closes the original typeface during subsetting.
 * A completed subset is ready for cross-document cloning even before the source PDF is saved.
 * Keep /DA unchanged for subsequent editing in external readers. */
internal class WorkshopFieldText(doc: PDDocument, values: Collection<String>) {
    private val font = requireNotNull(javaClass.getResourceAsStream("fonts/DroidSansFallback.ttf")) { "缺少离线表单字体" }
        .use { PDType0Font.load(doc, it, true) }
    private data class Line(val encoded: COSString, val width: Float)
    private val lines = mutableMapOf<String, Line>()

    init {
        for (text in values) {
            require(text.length <= 16384) { "单个字段文字过长" }
            for (line in splitLines(text)) lines.getOrPut(line) {
                val encoded = try { font.encode(line) } catch (e: IllegalArgumentException) {
                    throw IllegalArgumentException("离线表单字体缺少输入文字的字形：${e.message}", e)
                }
                line.codePoints().forEach(font::addToSubset)
                Line(COSString(encoded), font.getStringWidth(line) / 1000f)
            }
        }
        font.subset()
    }

    fun attach(stream: PDAppearanceStream) = stream.resources.put(resourceName, font)

    fun draw(out: PDPageContentStream, value: String, w: Float, h: Float, align: Int, defaultAppearance: String?) {
        val displayed = splitLines(value).map(lines::getValue)
        val inset = min(2f, min(w, h) * .06f)
        val availableW = w - 2 * inset
        val availableH = h - 2 * inset
        val metrics = font.fontDescriptor
        val ascent = metrics.ascent / 1000f
        val descent = metrics.descent / 1000f
        val lineHeight = (ascent - descent).coerceAtLeast(1f)
        val requested = fontSize.findAll(defaultAppearance.orEmpty()).lastOrNull()?.groupValues?.get(1)?.toFloatOrNull()
        val size = minOf(requested?.takeIf { it > 0 } ?: Float.MAX_VALUE,
            availableH / (lineHeight * displayed.size), availableW / displayed.maxOf { it.width }.coerceAtLeast(.001f))
        val firstBaseline = h / 2 + (lineHeight * displayed.size / 2 - ascent) * size
        out.beginText()
        // setFont/showText would register this finished subset for a second subset on save.
        out.tokens(resourceName, COSFloat(size), Operator.getOperator("Tf"))
        out.setNonStrokingColor(0f)
        for ((i, line) in displayed.withIndex()) {
            val extra = (availableW - line.width * size).coerceAtLeast(0f)
            val x = inset + when (align) { 1 -> extra / 2; 2 -> extra; else -> 0f }
            out.setTextMatrix(Matrix.getTranslateInstance(x, firstBaseline - i * lineHeight * size))
            out.tokens(line.encoded, Operator.getOperator("Tj"))
        }
        out.endText()
    }

    @Suppress("DEPRECATION")
    private fun PDPageContentStream.tokens(vararg tokens: Any) {
        val encoded = ByteArrayOutputStream()
        ContentStreamWriter(encoded).writeTokens(*tokens)
        appendRawCommands(encoded.toByteArray())
    }

    private companion object {
        val resourceName: COSName = COSName.getPDFName("FieldFont")
        val fontSize = Regex("(?:^|\\s)([0-9]*\\.?[0-9]+)\\s+Tf(?:\\s|$)")
        fun splitLines(text: String) = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
    }
}
