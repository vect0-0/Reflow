package cn.yuegou.storage

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TextViewportTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun pastEndOnMissingIndexStillPublishesVerifiedCountForRepair() {
        val file = folder.newFile()
        file.writeText("first\nlast")
        assertThrows(IOException::class.java) {
            TextIndex.open(file,"UTF-8",folder.root,"stale",false,3,3).close()
        }
        assertFalse(TextIndex.matchesCount(file,"UTF-8",folder.root,"stale",false,3,allowMissing = true))
        TextIndex.open(file,"UTF-8",folder.root,"stale",false).use { doc ->
            assertTrue(doc.cacheHit)
            assertEquals(2,doc.size)
            assertEquals("last",doc[2].text)
        }
    }

    @Test fun stampRejectsReplacedFileAndCatalogOnlyRepairsVerifiedCounts() {
        val file = folder.newFile()
        file.writeText("1\n2\n3")
        fun trustedOrMissing() = TextIndex.matchesCount(file,"UTF-8",folder.root,"id",false,2,allowMissing = true)
        assertTrue(trustedOrMissing())
        TextIndex.open(file,"UTF-8",folder.root,"id",false).use { doc ->
            assertFalse(trustedOrMissing())
            val index = File(folder.root,"text-index").listFiles()!!.single()
            RandomAccessFile(index,"rw").use { it.seek(32); it.writeInt(8) }
            assertTrue(trustedOrMissing())
            val replacement = folder.newFile()
            replacement.writeText("a\nb\nc")
            java.nio.file.Files.setLastModifiedTime(replacement.toPath(),java.nio.file.Files.getLastModifiedTime(file.toPath()))
            java.nio.file.Files.move(replacement.toPath(),file.toPath(),java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            assertThrows(IOException::class.java) { doc.cursor().close() }
        }
    }

    @Test fun concurrentReadersPrioritizeCheckedWindowsAndRecoverCorruptSeekTable() {
        val file = folder.newFile()
        file.bufferedWriter().use { out ->
            out.write("# 开始\n~~~\n")
            repeat(120_000) { out.write("# fenced line $it\n") }
            out.write("~~~\n## 结束")
        }
        val pages = 120_004
        fun read(first: Int) = TextIndex.open(file,"UTF-8",folder.root,"source",true,pages,first)
        TextIndex.open(file,"UTF-8",folder.root,"source",true).use { assertEquals(pages,it.size) }
        val index = File(folder.root,"text-index").listFiles()!!.single()
        val seek = File(folder.root,"text-seek").listFiles()!!.single()
        val expected = index.readBytes()
        val expectedSeek = seek.readBytes()
        val pool = Executors.newFixedThreadPool(3)
        try {
            repeat(2) { round ->
                assertTrue(index.delete())
                if (round == 1) RandomAccessFile(seek,"rw").use { it.seek(64); it.writeInt(0) }
                val ready = CyclicBarrier(3)
                val tasks = listOf(1,60_000,pages).map { target ->
                    pool.submit {
                        ready.await()
                        read(target).use { doc ->
                            val row = doc[target]
                            assertEquals(when (target) {
                                1 -> "# 开始"
                                pages -> "## 结束"
                                else -> "# fenced line ${target-3}"
                            },row.text)
                            doc.cursor().use { cursor ->
                                assertEquals(TextKind.CODE,cursor[110_000].kind)
                                assertEquals(2,cursor[110_000].group)
                                assertEquals("# 开始",cursor[1].text)
                            }
                            doc.awaitComplete()
                            assertTrue(doc.complete)
                            assertEquals(listOf(1,pages),doc.headingPages().toList())
                            assertEquals(row,doc[target])
                        }
                    }
                }
                tasks.forEach { it.get() }
                assertArrayEquals(expected,index.readBytes())
                assertArrayEquals(expectedSeek,seek.readBytes())
            }
        } finally { pool.shutdownNow() }
    }

    @Test fun failedTailIsNeverPublishedAndCountMismatchNeverConfirmsAnchors() {
        val file = folder.newFile()
        file.writeText("a\n".repeat(100_000))
        file.appendBytes(byteArrayOf(-1))
        fun read() = TextIndex.open(file,"UTF-8",folder.root,"provisional",false,100_000,1)
        read().use { doc ->
            assertThrows(IOException::class.java) { doc.awaitComplete() }
            assertFalse(doc.complete)
        }
        assertTrue(File(folder.root,"text-index").listFiles().isNullOrEmpty())
        file.writeText("a\n".repeat(100_000) + "b")
        read().use { doc ->
            assertThrows(IOException::class.java) { doc.awaitComplete() }
            assertFalse(doc.complete)
        }
        TextIndex.open(file,"UTF-8",folder.root,"provisional",false).use {
            assertTrue(it.cacheHit)
            assertEquals(100_001,it.size)
            assertEquals("b",it[it.size].text)
        }
    }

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
