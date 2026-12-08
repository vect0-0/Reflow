package cn.yuegou.app

import java.io.ByteArrayOutputStream
import java.io.InterruptedIOException
import org.junit.Test
import org.junit.Assert.*

class OriginalExportTest {
    @Test fun copyIsByteExactAndChecksForCancellationBetweenChunks() {
        val bytes=ByteArray(200000) { (it%256).toByte() }; val output=ByteArrayOutputStream()
        copyOriginal(bytes.inputStream(),output) {}; assertArrayEquals(bytes,output.toByteArray())
        output.reset(); var checks=0; assertThrows(InterruptedIOException::class.java) { copyOriginal(bytes.inputStream(),output) { if(++checks==3) throw InterruptedIOException() } }
        assertTrue(output.size() in 1 until bytes.size); assertArrayEquals(bytes.copyOf(output.size()),output.toByteArray())
    }
}
