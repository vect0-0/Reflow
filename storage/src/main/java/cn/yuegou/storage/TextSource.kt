package cn.yuegou.storage

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.CharBuffer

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

internal fun InputStream.documentPreview(encoding: String): String {
    val buffer = ByteArray(8192)
    var size = 0
    while (size < buffer.size) {
        val n = read(buffer, size, buffer.size - size)
        if (n < 0) break
        size += n
    }
    val sample = decodeDocument(buffer.copyOf(size), encoding, size == buffer.size).text.take(1024)
    return if (sample.lastOrNull()?.isHighSurrogate() == true) sample.dropLast(1) else sample
}

internal fun encodings(bytes: ByteArray, encoding: String?): List<Pair<String, Int>> {
    val choices = when {
        bytes.size >= 2 && bytes[0] == (-1).toByte() && bytes[1] == (-2).toByte() -> listOf("UTF-16LE" to 2)
        bytes.size >= 2 && bytes[0] == (-2).toByte() && bytes[1] == (-1).toByte() -> listOf("UTF-16BE" to 2)
        bytes.size >= 3 && bytes[0] == (-17).toByte() && bytes[1] == (-69).toByte() &&
            bytes[2] == (-65).toByte() -> listOf("UTF-8" to 3)
        else -> listOf("UTF-8" to 0, "GB18030" to 0)
    }
    return choices.filter { encoding == null || encoding.equals(it.first,true) }
}

internal const val INVALID_ENCODING = "文本编码不匹配，请检查 UTF-8、GB18030 或带字节序标记的 UTF-16"

internal fun decodeDocument(bytes: ByteArray, encoding: String?, partial: Boolean = false): DecodedDocument {
    for ((candidate, skip) in encodings(bytes, encoding)) {
        val text = try {
            val result = CharBuffer.allocate(bytes.size)
            val input = ByteBuffer.wrap(bytes,skip,bytes.size-skip)
            val status = charset(candidate).newDecoder().decode(input,result,!partial)
            if (status.isError) status.throwException()
            result.flip()
            result.toString()
        } catch (_: CharacterCodingException) { continue }
        val normalized = text.replace("\r\n","\n").replace('\r','\n')
        if (normalized.isEmpty() || '\u0000' in text) throw IOException("文件为空或不是有效文本")
        return DecodedDocument(candidate,normalized)
    }
    throw IOException(INVALID_ENCODING)
}
