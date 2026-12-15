package cn.yuegou.storage

import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TextViewportTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun a00LongTextRebuildsWithTheSameBytesAndAnchors() {
        val file = folder.newFile()
        val pattern = "跨界定位x".toByteArray()
        file.outputStream().buffered().use { out ->
            repeat(10_000_000 / pattern.size) { out.write(pattern) }
            repeat(10_000_000 % pattern.size) { out.write(32) }
        }
        val hash = "8231a124e56aabb5586068d826eba60da56b1a082eff0a7c31017dce8eb57522"
        repeat(2) { pass ->
            TextIndex.open(file, null, folder.root, hash, false).use { index ->
                assertEquals("UTF-8",index.encoding)
                assertEquals(2443,index.size)
                assertEquals(9,index[index.size].text.length)
                val actual = MessageDigest.getInstance("SHA-256")
                for (page in 1..index.size) actual.update(index[page].text.toByteArray())
                assertEquals(hash,actual.digest().joinToString("") { "%02x".format(it) })
                assertTrue(TextIndex.matchesCount(file,index.encoding,folder.root,hash,false,index.size))
            }
            if (pass == 0) {
                val cache = File(folder.root,"text-index").listFiles()!!.single()
                RandomAccessFile(cache,"rw").use { it.seek(32);it.writeInt(2442) }
                assertTrue(!TextIndex.matchesCount(file,"UTF-8",folder.root,hash,false,2443))
            }
        }
    }

    @Test fun firstViewportContinuesInsideAndAcrossCheckpointBatches() {
        val source = folder.newFile()
        val line = "x".repeat(127) + "\n"
        source.bufferedWriter().use { out ->
            repeat(128 * 514) { out.write(line) }
            out.write("end")
        }
        fun verify(first: Int) {
            TextIndex.open(source,"UTF-8",folder.root,"batch",false).use { index ->
                assertEquals(128 * 514 + 1,index.size)
                for (page in listOf(first,first+47,first+48,first+128,first,index.size)) {
                    assertEquals((page-1)*128L,index[page].byteOffset)
                    assertEquals(if (page == index.size) "end" else line.dropLast(1),index[page].text)
                }
            }
        }
        verify(1)
        verify(512 * 128 + 5)
        val cache = File(folder.root,"text-index").listFiles()!!.single()
        val original = cache.readBytes()
        val changed = 40L + 512 * 26 + 25
        assertTrue(cache.length() > changed)
        RandomAccessFile(cache,"rw").use { it.seek(changed); it.writeByte(1) }
        verify(7)
        assertArrayEquals(original,cache.readBytes())
    }
}
