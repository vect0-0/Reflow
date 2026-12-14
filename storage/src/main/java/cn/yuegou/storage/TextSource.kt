package cn.yuegou.storage

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset

private const val MAX_TEXT_BYTES = 8 * 1024 * 1024

internal fun candidateFormat(name: String, mime: String?): BookFormat? {
    val type = mime?.substringBefore(';')?.trim()?.lowercase()
    return when (name.substringAfterLast('.', "").lowercase()) {
        "pdf" -> BookFormat.PDF
        "md", "markdown" -> BookFormat.MARKDOWN
        "txt" -> BookFormat.TXT
        else -> when (type) {
            "application/pdf" -> BookFormat.PDF
            "text/markdown", "text/x-markdown" -> BookFormat.MARKDOWN
            "text/plain" -> BookFormat.TXT
            else -> null
        }
    }
}

internal fun File.hasPdfHeader(): Boolean = inputStream().use {
    val header = ByteArray(1024)
    val count = it.read(header)
    count > 0 && String(header, 0, count, Charsets.ISO_8859_1).contains("%PDF-")
}

internal data class DecodedDocument(val encoding: String, val text: String) {
    val lines: Int get() = 1 + text.count { it == '\n' }
}

internal fun InputStream.readDocumentBytes(): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val bytes = read(buffer)
        if (bytes < 0) break
        if (bytes > MAX_TEXT_BYTES - output.size()) throw IOException("文本超过 8 MiB，无法完整读取")
        output.write(buffer,0,bytes)
    }
    return output.toByteArray()
}

internal fun File.readDocument(encoding: String?): DecodedDocument {
    if (length() > MAX_TEXT_BYTES) throw IOException("文本超过 8 MiB，无法完整读取")
    return decodeDocument(readBytes(),encoding)
}

internal fun decodeDocument(bytes: ByteArray, encoding: String?): DecodedDocument {
    val options = listOf("UTF-8","GB18030")
    require(encoding == null || encoding.uppercase() in options) { "不支持此编码" }
    if (bytes.isEmpty() || bytes.any { it == 0.toByte() }) throw IOException("文件为空或不是有效文本")
    for (candidate in options) {
        if (encoding != null && !candidate.equals(encoding,true)) continue
        val text = try {
            Charset.forName(candidate).newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) { continue }
        val normalized = text.removePrefix("\uFEFF").replace("\r\n","\n").replace('\r','\n')
        if (normalized.isEmpty()) throw IOException("文件为空")
        return DecodedDocument(candidate,normalized)
    }
    throw IOException("文本编码不匹配，请检查 UTF-8 或 GB18030 预览")
}
