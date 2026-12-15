package cn.yuegou.storage

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import java.util.Random

class PrivatePdfBufferTest {
    @Test fun pageEvictionAndInterleavedWritesStayInsideTheirOwnSession() {
        val folder = Files.createTempDirectory("private-session").toFile()
        try {
            val random = Random(42)
            val bytes = ByteArray(6 * 1024 * 1024 + 13).also(random::nextBytes)
            val original = bytes.clone()
            PrivatePdfBuffer(folder).use { scratch ->
                val first = scratch.createBuffer(bytes.inputStream())
                val second = scratch.createBuffer(bytes.inputStream())
                repeat(170) {
                    val offset = random.nextInt(bytes.size - 30000)
                    val patch = ByteArray(random.nextInt(30000) + 1).also(random::nextBytes)
                    first.seek(offset.toLong())
                    first.write(patch)
                    patch.copyInto(bytes, offset)
                    second.seek(offset.toLong())
                    assertArrayEquals(original.copyOfRange(offset, offset + patch.size), second.readFully(patch.size))
                }
                first.seek(0)
                assertArrayEquals(bytes, first.readFully(bytes.size))
                assertEquals(-1, first.read())
                assertEquals(0, folder.listFiles()!!.size)
                first.close()
                assertThrows(IOException::class.java) { first.seek(0) }
                second.seek(0)
                assertArrayEquals(original, second.readFully(original.size))
            }
        } finally { folder.deleteRecursively() }
    }

    @Test fun rotatedPositionUsesOriginalPageAndRejectsInvalidViewport() {
        val start = PdfPosition(42, 2.5f, .75f, .25f, 0f, .125f, .875f, 1f, "free")
        assertEquals(start.copy(x = .75f, y = .75f, top = 0f, right = .875f, bottom = .875f), start.rotated(90))
        assertEquals(start, start.rotated(90).rotated(-90))
        assertEquals(start, start.rotated(360))
        assertThrows(IllegalArgumentException::class.java) { start.copy(gapAfterPagePx = -1f) }
        assertThrows(IllegalArgumentException::class.java) { start.copy(right = .001f) }
        assertThrows(IllegalArgumentException::class.java) { start.copy(y = Float.NaN) }
    }
}
