package cn.yuegou.storage

import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.CancellationException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PrivatePdfBufferTest {
    @get:Rule val folder = TemporaryFolder()
    private val block = 16 * 1024

    @Test fun sequentialWriterRechecksAccessAndCannotFollowRecycledArrays() {
        var checks = 0
        var revoked = false
        PrivatePdfBuffer(folder.root) {
            checks++
            if (revoked) throw CancellationException()
        }.use { scratch ->
            val first = scratch.createBuffer()
            val second = scratch.createBuffer()
            repeat(4096) { first.write(17) }
            assertEquals(1, checks)
            revoked = true
            assertThrows(CancellationException::class.java) { first.write(18) }
            assertEquals(4096L, first.position)
            revoked = false
            first.write(19)
            second.write(ByteArray(130 * block) { 20 })
            first.write(21)
            first.seek(4095)
            assertArrayEquals(byteArrayOf(17,19,21), first.readFully(3))
            second.seek(0)
            assertTrue(second.readFully(130 * block).all { it == 20.toByte() })
            second.seek(block.toLong())
            second.write(30)
            second.seek(0)
            second.write(40)
            second.seek(0)
            assertEquals(40, second.read())
            second.seek(block.toLong())
            assertEquals(30, second.read())
        }
    }

    @Test fun dirtyEvictionsAndSingleBytesRoundTripAcrossBatchBoundaries() {
        val stats = PdfBufferStats()
        PrivatePdfBuffer(folder.root, stats).use { scratch ->
            val stream = scratch.createBuffer()
            val data = ByteArray(271 * block + 17) { (it * 31 + it / block).toByte() }
            stream.write(data)
            for (offset in listOf(block - 1, 129 * block - 1, data.size - 2, 0)) {
                stream.seek(offset.toLong())
                stream.write(255)
                stream.write(17)
                data[offset] = -1
                data[offset + 1] = 17
                stream.rewind(2)
                assertEquals(255, stream.read())
                assertEquals(17, stream.read())
            }
            scratch.finishWriting()
            stream.seek(0)
            assertArrayEquals(data, stream.readFully(data.size))
            assertEquals(-1, stream.read())
            assertEquals(8L, stats.singleReads)
            assertEquals(8L, stats.singleWrites)
            assertTrue(stats.evictions > 128 && stats.loads > 128)
            assertEquals(0, folder.root.listFiles()!!.size)
        }
    }

    @Test fun corruptCiphertextNeverBecomesAHotPage() {
        PrivatePdfBuffer(folder.root).use { scratch ->
            val stream = scratch.createBuffer()
            stream.write(ByteArray(133 * block) { 0x53 })
            scratch.finishWriting()
            val file = PrivatePdfBuffer::class.java.getDeclaredField("spill")
                .apply { isAccessible = true }.get(scratch) as RandomAccessFile
            file.seek(0)
            val byte = file.read()
            file.seek(0)
            file.write(byte xor 1)
            stream.seek(0)
            repeat(2) {
                assertThrows(IOException::class.java) { stream.read() }
                assertEquals(0L, stream.position)
            }
        }
    }

    @Test fun cancelledWriterStopsAtNextBlockAndCloseRevokesEveryHandle() {
        var checks = 0
        val scratch = PrivatePdfBuffer(folder.root) {
            if (++checks > 2) throw CancellationException()
        }
        val first = scratch.createBuffer()
        val second = scratch.createBuffer()
        scratch.use {
            assertThrows(CancellationException::class.java) { first.write(ByteArray(10 * block)) }
            assertEquals((2 * block).toLong(), first.position)
        }
        assertThrows(IOException::class.java) { first.read() }
        assertThrows(IOException::class.java) { second.write(1) }
        assertEquals(0, folder.root.listFiles()!!.size)
    }
}
