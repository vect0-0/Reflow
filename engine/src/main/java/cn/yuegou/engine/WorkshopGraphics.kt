package cn.yuegou.engine

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint

import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.util.Matrix
import java.io.File
import java.io.IOException
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** Text is rasterized separately (never the page) to use the installed Android shaping and CJK fonts. */
internal fun workshopTextImage(doc: PDDocument, text: String, w: Float, h: Float, align: Int = 0): PDImageXObject {
    require(text.length <= 16384) { "单个文字对象过长" }
    require(w.isFinite() && h.isFinite() && w > 0 && h > 0) { "文字框尺寸无效" }
    val scale = min(4f, 2048f / max(w, h))
    val width = ceil(w * scale).toInt().coerceIn(1, 2048)
    val height = ceil(h * scale).toInt().coerceIn(1, 2048)
    val padding = (min(width, height) * .06f).toInt()
    val innerWidth = max(1, width - 2 * padding)
    val innerHeight = max(1, height - 2 * padding)
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    try {
        val canvas = Canvas(bitmap)
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply { color = Color.BLACK }
        val alignment = when (align) { 1 -> Layout.Alignment.ALIGN_CENTER; 2 -> Layout.Alignment.ALIGN_OPPOSITE; else -> Layout.Alignment.ALIGN_NORMAL }
        val display = text.replace("\r\n", "\n").replace('\r', '\n')
        fun layout(size: Float): StaticLayout {
            paint.textSize = size
            return StaticLayout.Builder.obtain(display, 0, display.length, paint, innerWidth)
                .setAlignment(alignment).setIncludePad(false).build()
        }
        var lo = .5f
        var hi = innerHeight.toFloat()
        repeat(12) {
            val mid = (lo + hi) / 2
            val candidate = layout(mid)
            if (candidate.height <= innerHeight && (0 until candidate.lineCount).all { candidate.getLineWidth(it) <= innerWidth + .01f }) lo = mid else hi = mid
        }
        val result = layout(lo)
        require(result.height <= innerHeight + 1) { "文字过多，无法放入该区域" }
        canvas.translate(padding.toFloat(), padding + (innerHeight - result.height) / 2f)
        result.draw(canvas)
        return LosslessFactory.createFromImage(doc, bitmap)
    } finally { bitmap.recycle() }
}

private fun readImage(file: File): Bitmap {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, bounds)
    require(bounds.outWidth > 0 && bounds.outHeight > 0) { "无法识别插入的图片" }
    var sample = 1
    while (max(bounds.outWidth, bounds.outHeight) / sample > 3072) sample *= 2
    val bitmap = requireNotNull(BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply {
        inSampleSize = sample
        inPreferredConfig = Bitmap.Config.ARGB_8888
    })) { "图片解码失败" }
    val orientation = PhotoOrientation.read(file)
    val transform = android.graphics.Matrix()
    when (orientation) {
        2 -> transform.setScale(-1f, 1f)
        3 -> transform.setRotate(180f)
        4 -> transform.setScale(1f, -1f)
        5 -> { transform.setRotate(90f); transform.postScale(-1f, 1f) }
        6 -> transform.setRotate(90f)
        7 -> { transform.setRotate(-90f); transform.postScale(-1f, 1f) }
        8 -> transform.setRotate(-90f)
        else -> return bitmap
    }
    val rotated = try { Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, transform, true) }
        catch (e: Throwable) { bitmap.recycle(); throw e }
    if (rotated !== bitmap) bitmap.recycle()
    return rotated
}

internal fun appendWorkshopObjects(doc: PDDocument, page: PDPage, additions: List<PageAddition>) {
    val b = page.cropBox
    require(listOf(b.lowerLeftX, b.lowerLeftY, b.upperRightX, b.upperRightY, b.width, b.height).all(Float::isFinite)
        && b.width > 0 && b.height > 0) { "页面 CropBox 无效" }
    val rotation = quarterTurn(page.rotation)
    val pageW = if (rotation % 180 == 0) b.width else b.height
    val pageH = if (rotation % 180 == 0) b.height else b.width
    val toUserSpace = when (rotation) {
        90 -> Matrix(0f, 1f, 1f, 0f, b.lowerLeftX, b.lowerLeftY)
        180 -> Matrix(-1f, 0f, 0f, 1f, b.upperRightX, b.lowerLeftY)
        270 -> Matrix(0f, -1f, -1f, 0f, b.upperRightX, b.upperRightY)
        else -> Matrix(1f, 0f, 0f, -1f, b.lowerLeftX, b.upperRightY)
    }
    PDPageContentStream(doc, page, PDPageContentStream.AppendMode.APPEND, true, true).use { out ->
        out.transform(toUserSpace)
        for (a in additions) {
            require(a.x in 0f..1f && a.y in 0f..1f && a.width > 0 && a.height > 0 && a.x + a.width <= 1.000001f && a.y + a.height <= 1.000001f) { "添加对象超出页面范围" }
            val w = a.width * pageW
            val h = a.height * pageH
            out.saveGraphicsState()
            out.transform(Matrix.getRotateInstance(Math.toRadians((a.rotation % 360).toDouble()), (a.x + a.width / 2) * pageW, (a.y + a.height / 2) * pageH))
            out.transform(Matrix.getTranslateInstance(-w / 2, -h / 2))
            when (a.kind) {
                "text" -> {
                    require(a.text.isNotBlank()) { "文字对象为空" }
                    out.drawImage(workshopTextImage(doc, a.text, w, h), Matrix(w, 0f, 0f, -h, 0f, h))
                }
                "image" -> {
                    val bitmap = readImage(requireNotNull(a.image) { "缺少图片" })
                    try {
                        val scale = min(w / bitmap.width, h / bitmap.height)
                        val iw = bitmap.width * scale
                        val ih = bitmap.height * scale
                        out.drawImage(LosslessFactory.createFromImage(doc, bitmap), Matrix(iw, 0f, 0f, -ih, (w - iw) / 2, (h + ih) / 2))
                    } finally { bitmap.recycle() }
                }
                "check" -> {
                    out.setStrokingColor(0f); out.setLineWidth(min(w, h) * .095f); out.setLineCapStyle(1); out.setLineJoinStyle(1)
                    out.moveTo(.1f * w, .53f * h); out.lineTo(.37f * w, .82f * h); out.lineTo(.90f * w, .16f * h); out.stroke()
                }
                "drawing", "signature" -> {
                    require(a.lines.isNotEmpty() && a.lines.all { it.isNotEmpty() }) { "缺少笔迹路径" }
                    out.setStrokingColor(0f); out.setLineWidth(min(w, h) * .026f); out.setLineCapStyle(1); out.setLineJoinStyle(1)
                    for (line in a.lines) {
                        for ((index, point) in line.withIndex()) {
                            require(point.first in 0f..1f && point.second in 0f..1f) { "笔迹点超出对象边界" }
                            if (index == 0) out.moveTo(point.first * w, point.second * h) else out.lineTo(point.first * w, point.second * h)
                        }
                        if (line.size == 1) out.lineTo(line[0].first * w, line[0].second * h)
                        out.stroke()
                    }
                }
                else -> throw IllegalArgumentException("不支持的页面对象：${a.kind}")
            }
            out.restoreGraphicsState()
        }
    }
}
