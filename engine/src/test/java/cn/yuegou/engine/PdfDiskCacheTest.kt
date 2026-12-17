package cn.yuegou.engine

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PdfDiskCacheTest {
    @get:Rule val files = TemporaryFolder()
    private val id = "a".repeat(64)
    private fun cache(revision: Long = 0, digest: String = id) =
        PdfDiskCache(files.root, id, revision, digest)

    @Test fun dimensionsAreBoundToRevisionDigestAndPageCount() {
        val ratios = doubleArrayOf(1.3, .5, 2.01)
        cache().saveRatios(ratios)
        assertArrayEquals(ratios, cache().ratios(3), 0.0)
        assertNull(cache().ratios(2))
        assertNull(cache(1).ratios(3))
        assertNull(cache(digest="b".repeat(64)).ratios(3))
    }

    @Test fun corruptIndexIsAMissAndCanBeRebuilt() {
        val ratios = DoubleArray(10000) { (it + 1) / 7500.0 }
        cache().saveRatios(ratios)
        val index = files.root.walkTopDown().single { it.isFile }
        val bytes = index.readBytes()
        bytes[bytes.size / 2]++
        index.writeBytes(bytes)
        assertNull(cache().ratios(10000))
        cache().saveRatios(ratios)
        assertArrayEquals(ratios, cache().ratios(10000), 0.0)
        index.delete()
        assertNull(cache().ratios(10000))
    }

    @Test fun unfinishedSpreadCanResumeButCannotSubstituteForCompletedIndex() {
        val spread = doubleArrayOf(1.25, .87, 0.0, 0.0)
        cache().saveRatios(spread, partial = true)
        assertNull(cache().ratios(4))
        assertNull(cache(1).ratios(4, partial = true))
        assertNull(cache().ratios(5, partial = true))
        assertArrayEquals(spread, cache().ratios(4, partial = true), 0.0)
        val complete = doubleArrayOf(1.25, .87, 1.0, 1.25)
        cache().saveRatios(complete)
        assertArrayEquals(complete, cache().ratios(4), 0.0)
    }

    @Test fun cachedSearchTextIsNotSharedBetweenPagesOrRevisions() {
        cache().saveText(2, "引文，引文")
        assertNull(cache().text(1))
        assertNull(cache(1).text(2))
        assertEquals("引文，引文", cache().text(2))
    }

    @Test fun isolatedCacheExcludesProtectedAndUnsavedContent() {
        assertNull(PdfDiskCache.forReading(files.root, id, 0, id, encrypted=true, preview=false))
        assertNull(PdfDiskCache.forReading(files.root, id, 0, id, encrypted=false, preview=true))
        assertTrue(files.root.listFiles()!!.isEmpty())
    }

    @Test fun searchReadsOnlyHitsOnReopenAndRepairsOneDamagedSegment() {
        val parsed = mutableListOf<Int>()
        val resolved = mutableListOf<Int>()
        fun search() = cache().segments().use { segments ->
            searchPages(1..65,"引文",{},cache = segments) { _, n ->
                parsed += n
                val text = if (n == 33) "x引 \n文 引文" else "正文"
                ContentPage(n,text,emptyList(),emptyList()) {
                    resolved += n
                    listOf(Glyph(1,2,ContentRect(0f,.1f,.5f,.9f)))
                }
            }
        }
        val cold = search()
        assertEquals((1..65).toList(),parsed)
        assertEquals(listOf(33),resolved)
        assertEquals(listOf(1 to 5, 6 to 8),cold.hits.map { it.start to it.end })
        assertEquals(1,cold.hits.first().rects.size)
        assertEquals(3,files.root.walk().count { it.isFile })
        parsed.clear()
        assertEquals(cold,search())
        assertEquals(listOf(33),parsed)
        files.root.walk().single { it.name == "search-1" }.writeBytes(ByteArray(12))
        parsed.clear()
        assertEquals(cold,search())
        assertEquals((33..64).toList(),parsed)
        parsed.clear()
        assertEquals(cold,search())
        assertEquals(listOf(33),parsed)
    }

    @Test fun partialSegmentKeepsBlankTextDistinctFromMissingAndRejectsOverflow() {
        cache().segments().use { segment ->
            segment.put(1,"")
            segment.put(3,"保留")
            segment.put(4,"图".repeat(750_000))
        }
        cache().segments().use { segment ->
            assertEquals("",segment[1])
            assertNull(segment[2])
            assertEquals("保留",segment[3])
            assertNull(segment[4])
        }
    }
}
