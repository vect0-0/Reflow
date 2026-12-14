package cn.yuegou.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.color.PDDeviceRGB
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.util.Matrix
import java.io.File
import java.io.IOException
import java.io.OutputStream
import kotlin.math.roundToInt

object PdfConvert {
    private fun scratch(ctx: Context) = MemoryUsageSetting.setupTempFileOnly().setTempDir(ctx.cacheDir)

    fun <T> withRenderer(file: File, use: (PdfRenderer) -> T): T {
        val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        val renderer = try { PdfRenderer(fd) } catch (failure: Throwable) {
            fd.close(); throw failure
        }
        return renderer.use(use)
    }

    /** PdfRenderer differs between Android releases in its annotation support. Make the
     * selected appearances part of a private render-only page, then clear its /Annots. */
    fun <T> withRenderSource(ctx: Context, source: File, includeAnnotations: Boolean,
                             selected: (Int) -> Boolean, check: () -> Unit, printing: Boolean = false, use: (File) -> T): T {
        PDFBoxResourceLoader.init(ctx.applicationContext)
        var staged: File? = null
        try {
            PDDocument.load(source, scratch(ctx)).use { doc ->
                if (doc.isEncrypted) throw IOException("加密 PDF 不提供此转换")
                var changed = false
                doc.pages.forEachIndexed { index, page ->
                    check()
                    if (!selected(index) || page.annotations.isEmpty()) return@forEachIndexed
                    flattenVisible(doc, page, includeAnnotations, printing, check)
                    page.cosObject.removeItem(COSName.ANNOTS)
                    changed = true
                }
                if (changed) {
                    val file = File.createTempFile("raster-", ".pdf", ctx.cacheDir)
                    staged = file
                    doc.save(file)
                }
            }
            check()
            return use(staged ?: source)
        } finally { staged?.delete() }
    }

    internal fun flattenVisible(doc: PDDocument, page: PDPage, includeAnnotations: Boolean, printing: Boolean = false, check: () -> Unit) {
        PDPageContentStream(doc, page, PDPageContentStream.AppendMode.APPEND, true, true).use { canvas ->
            for (a in page.annotations) {
                check()
                if (!includeAnnotations && a.subtype != "Widget") continue
                if (if (printing) !a.isPrinted else a.isNoView) continue
                if (a.isHidden || a.isInvisible || a.subtype == "Popup" || a.cosObject.isTextReply()) continue
                val rect = a.rectangle ?: continue
                if (rect.width <= 0f || rect.height <= 0f) continue
                if (a.normalAppearanceStream == null) a.constructAppearances(doc)
                val appearance = a.normalAppearanceStream ?: continue
                val bounds = RectF()
                appearance.bBox?.transform(appearance.matrix)?.computeBounds(bounds, true) ?: continue
                if (bounds.width() <= 0 || bounds.height() <= 0) continue
                val matrix = Matrix.getTranslateInstance(rect.lowerLeftX, rect.lowerLeftY)
                matrix.concatenate(Matrix.getScaleInstance(rect.width / bounds.width(), rect.height / bounds.height()))
                matrix.concatenate(Matrix.getTranslateInstance(-bounds.left, -bounds.top))
                canvas.saveGraphicsState()
                canvas.transform(matrix)
                canvas.drawForm(appearance)
                canvas.restoreGraphicsState()
            }
        }
    }

    /** Caller owns storage for each image. The bitmap is recycled as soon as consume returns. */
    fun rasterPages(ctx: Context, file: File, pages: Set<Int>, longEdge: Int, annotations: Boolean,
                    check: () -> Unit, consume: (page: Int, bitmap: Bitmap) -> Unit) {
        require(pages.isNotEmpty() && longEdge in 256..3200)
        withRenderSource(ctx, file, annotations, { it + 1 in pages }, check) { renderFile ->
            withRenderer(renderFile) { renderer ->
                require(pages.all { it in 1..renderer.pageCount }) { "页码超出文档范围" }
                for (number in pages.sorted()) {
                    check()
                    renderer.openPage(number - 1).use { page ->
                        val scale = longEdge.toDouble() / maxOf(page.width, page.height)
                        val bitmap = Bitmap.createBitmap((page.width * scale).roundToInt().coerceAtLeast(1),
                            (page.height * scale).roundToInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                        try {
                            bitmap.eraseColor(Color.WHITE)
                            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            check()
                            consume(number, bitmap)
                        } finally { bitmap.recycle() }
                    }
                }
            }
        }
    }

    /** load returns an EXIF-oriented, bounded bitmap and transfers ownership to this call.
     * Image bytes go row-by-row to a disk-backed PDF stream. Transparency uses white paper. */
    fun photos(ctx: Context, count: Int, out: OutputStream, check: () -> Unit, load: (Int) -> Bitmap) {
        require(count > 0) { "至少选择一张图片" }
        PDFBoxResourceLoader.init(ctx.applicationContext)
        PDDocument(scratch(ctx)).use { doc ->
            repeat(count) { index ->
                check()
                val bitmap = load(index)
                try {
                    val w = bitmap.width; val h = bitmap.height
                    val image = PDImageXObject(doc).apply {
                        width = w; height = h; bitsPerComponent = 8; colorSpace = PDDeviceRGB.INSTANCE
                    }
                    image.cosObject.createOutputStream(COSName.FLATE_DECODE).buffered().use { pixels ->
                        val row = IntArray(w); val rgb = ByteArray(3 * w)
                        for (y in 0 until h) {
                            check()
                            bitmap.getPixels(row, 0, w, 0, y, w, 1)
                            for (x in row.indices) {
                                val color = row[x]; val a = Color.alpha(color)
                                fun white(c: Int) = ((c * a + 255 * (255 - a) + 127) / 255).toByte()
                                rgb[x * 3] = white(Color.red(color))
                                rgb[x * 3 + 1] = white(Color.green(color))
                                rgb[x * 3 + 2] = white(Color.blue(color))
                            }
                            pixels.write(rgb)
                        }
                    }
                    val scale = 792f / maxOf(w, h)
                    val box = PDRectangle(w * scale, h * scale)
                    val page = PDPage(box)
                    doc.addPage(page)
                    PDPageContentStream(doc, page).use { it.drawImage(image, 0f, 0f, box.width, box.height) }
                } finally { bitmap.recycle() }
            }
            check(); doc.save(out); check()
        }
    }
}
