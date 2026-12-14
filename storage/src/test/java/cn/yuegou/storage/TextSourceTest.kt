package cn.yuegou.storage

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class TextSourceTest {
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
