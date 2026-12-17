package cn.yuegou.storage

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class TextSourceTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun batchedDecodingPreservesSplitOffsetsMarkdownAndStrictErrors() {
        for (name in listOf("UTF-8","GB18030","UTF-16LE","UTF-16BE")) {
            val utf16 = name.startsWith("UTF-16")
            val bom = if (utf16) "\uFEFF" else ""
            val charset = charset(name)
            val line = "语𠀀".repeat(3_000)
            val content = "# 题\r\n" + "\n".repeat(if (utf16) 8100 else 16300) +
                "  ~~~~\r\n$line\n### 原样\r~~~~\n|王|三|\n|:-|--:|\r\n|甲|乙|\n## 末"
            val file = folder.newFile()
            file.writeBytes((bom + content).toByteArray(charset))
            TextIndex.open(file,name,folder.root,name,true).use { index ->
                val end = index.size
                assertEquals(listOf(1,end),index.headingPages().toList())
                assertEquals(TextKind.TABLE,index[end - 1].kind)
                assertEquals(TextKind.CODE,index[end - 5].kind)
                val start = index[end - 5].group + 1
                var offset = (bom + content.substringBefore(line)).toByteArray(charset).size.toLong()
                val value = StringBuilder()
                for (page in start until end - 5) {
                    val block = index[page]
                    assertEquals(offset,block.byteOffset)
                    assertEquals(value.length,block.lineOffset)
                    assertEquals(page < end - 6,block.continues)
                    value.append(block.text)
                    offset += block.text.toByteArray(charset).size
                }
                assertEquals(line,value.toString())
            }
            file.appendBytes(byteArrayOf(-1))
            assertThrows(IOException::class.java) {
                TextIndex.open(file,name,folder.root,"bad-$name",true).close()
            }
        }
    }

    @Test fun independentCursorAndWarmIndexStillDetectSameSizeCorruption() {
        val file = folder.newFile()
        file.writeText("原文🙂\n".repeat(10_000)+"末段")
        fun open() = TextIndex.open(file,"UTF-8",folder.root,"digest",false)
        open().use { assertEquals(false,it.cacheHit) }
        open().use { reader ->
            assertEquals(true,reader.cacheHit)
            val first = reader[1]
            reader.cursor().use { search ->
                assertEquals("末段",search[search.size].text)
                assertEquals("原文🙂",search[1].text)
            }
            assertEquals(true,first === reader[1])
            val cached = File(folder.root,"text-index").listFiles()!!.single()
            val time = cached.lastModified()
            RandomAccessFile(cached,"rw").use { it.seek(64); it.writeByte(37) }
            cached.setLastModified(time)
            open().use { assertEquals(false,it.cacheHit) }
            open().use { assertEquals(true,it.cacheHit) }
            TextIndex.trimStructures()
            assertEquals("末段",reader[reader.size].text)
        }
    }

    @Test fun tenMegabyteLineRoundTripsWithMixedWidthCharacters() {
        val file = folder.newFile()
        val pattern = "文𠀀0123456789".toByteArray()
        val target = 10_000_000
        val expected = java.security.MessageDigest.getInstance("SHA-256")
        java.security.DigestOutputStream(file.outputStream().buffered(),expected).use { stream ->
            repeat(target / pattern.size) { stream.write(pattern) }
            stream.write(ByteArray(target % pattern.size) { 65 })
        }
        val digest = expected.digest().toList()
        repeat(2) { run ->
            TextIndex.open(file,"UTF-8",folder.root,"long",false).use { reader ->
                assertEquals(run == 1,reader.cacheHit)
                val actual = java.security.MessageDigest.getInstance("SHA-256")
                var offset = 0
                for (page in 1..reader.size) {
                    val block = reader[page]
                    assertEquals(offset,block.lineOffset)
                    assertEquals(page < reader.size,block.continues)
                    offset += block.text.length
                    actual.update(block.text.toByteArray())
                }
                assertEquals(digest,actual.digest().toList())
            }
        }
    }

    @Test fun completeLargeInput() {
        val sample = kotlin.io.path.createTempFile().toFile()
        try {
            sample.bufferedWriter().use { out ->
                repeat(110_000) { out.write("a".repeat(80) + "\r\n") }
                out.write("末尾")
            }
            TextIndex.open(sample,null,folder.root,"test",false).use {
                assertEquals(110_001,it.size)
                assertEquals("末尾",it[110_001].text)
                assertEquals(9_020_000L,it[110_001].byteOffset)
            }
        } finally { sample.delete() }
    }

    @Test fun streamsLongLinesAndSplitMultibyteCharacters() {
        for (name in listOf("UTF-8","GB18030","UTF-16LE","UTF-16BE")) {
            val sample = folder.newFile(name)
            val input = "a".repeat(4095) + "𠀀汉\r\n" + "x".repeat(2047) + "𠀀" + "文".repeat(100_000) + "\r最后\n"
            sample.writeBytes(((if (name.startsWith("UTF-16")) "\uFEFF" else "") + input).toByteArray(charset(name)))
            repeat(2) {
                TextIndex.open(sample,null,folder.root,name,false).use { doc ->
                    assertEquals(name, doc.encoding)
                    val result = buildString {
                        for (p in 1..doc.size) {
                            val b = doc[p]
                            append(b.text)
                            if (!b.continues && p != doc.size) append('\n')
                        }
                    }
                    assertEquals(input.replace("\r\n","\n").replace('\r','\n'), result)
                    assertEquals("",doc[doc.size].text)
                }
            }
        }
        val cut = ("x".repeat(8191)+"汉字").byteInputStream()
        assertEquals("x".repeat(1024),cut.documentPreview("UTF-8"))
        assertEquals(5,cut.available())
        val boundary = ("a".repeat(1023) + "𠀀").byteInputStream()
        assertEquals("a".repeat(1023),boundary.documentPreview("UTF-8"))
    }

    @Test fun pipelineIsNotATableAndMathCanStartWithContent() {
        val file = folder.newFile()
        file.writeText("a || b\nhello | world\n\$\$a +\n# x\ny\$\$\n# title\n")
        TextIndex.open(file,null,folder.root,"math",true).use {
            assertEquals(TextKind.BODY,it[1].kind)
            assertEquals(TextKind.BODY,it[2].kind)
            assertEquals(3,it[4].group)
            assertEquals(TextKind.MATH,it[5].kind)
            assertEquals(listOf(6),it.headingPages().toList())
        }
    }

    @Test fun cachedMarkdownContextSurvivesReopenAndCorruption() {
        val source = folder.newFile()
        source.writeText("# Title\n~~~kt\n" + "# code\n".repeat(12000) + "~~~\n## End\n$$\n" +
            "y=2\n".repeat(10000) + "$$\n|a|b|\n|--|--|\n" + "|1|2|\n".repeat(3000) + "> last")
        repeat(4) { run ->
            TextIndex.open(source,"UTF-8",folder.root,"md",true).use { index ->
                assertEquals(listOf(1,12004), index.headingPages().toList())
                assertEquals(TextKind.CODE, index[6500].kind)
                assertEquals(2, index[6500].group)
                assertEquals(TextKind.MATH, index[21000].kind)
                assertEquals(TextKind.TABLE, index[index.size-1].kind)
                assertEquals(TextKind.QUOTE, index[index.size].kind)
            }
            val cache = File(folder.root,"text-index").listFiles()!!.single()
            if (run == 1) RandomAccessFile(cache,"rw").use { it.seek(70); it.writeInt(9999) }
            if (run == 2) cache.delete()
        }
        assertEquals(true,source.isFile)
    }

    @Test fun stableSourceLinesAndStrictCharsetSelection() {
        val text = "第一段\r\n  代码\r第二段\n"
        for (charset in listOf("GB18030", "UTF-8")) {
            val bytes = text.toByteArray(charset(charset))
            val decoded = decodeDocument(bytes,null)
            assertEquals(charset, decoded.encoding)
            assertEquals(4, decoded.lines)
            assertEquals("第一段\n  代码\n第二段\n", decoded.text)
            assertEquals(decoded,decodeDocument(bytes,charset))
        }
        assertEquals("a", decodeDocument("\uFEFFa".toByteArray(),null).text)
        assertThrows(IOException::class.java) { decodeDocument(byteArrayOf(-1),"UTF-8") }
        assertThrows(IOException::class.java) { decodeDocument(byteArrayOf(0,1),null) }
        assertThrows(IOException::class.java) { decodeDocument(byteArrayOf(),null) }
    }
}
