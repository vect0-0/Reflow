package cn.yuegou.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfThumbnailLoaderTest {
    @Test fun visiblePagesPrecedeNearbyPages() {
        assertEquals(listOf(12, 13, 11, 14, 10, 15), thumbnailWindow(12..13, 47))
    }

    @Test fun windowClipsToOneBasedDocumentBounds() {
        assertEquals(listOf(1, 2, 3, 4), thumbnailWindow(-4..2, 47))
        assertEquals(listOf(46, 47, 45, 44), thumbnailWindow(46..50, 47))
        assertEquals(listOf(1), thumbnailWindow(1..1, 1))
        assertEquals(listOf(Int.MAX_VALUE, Int.MAX_VALUE - 1, Int.MAX_VALUE - 2),
            thumbnailWindow(Int.MAX_VALUE..Int.MAX_VALUE, Int.MAX_VALUE))
    }

    @Test fun emptyOrOffDocumentViewportSchedulesNothing() {
        assertTrue(thumbnailWindow(IntRange.EMPTY, 47).isEmpty())
        assertTrue(thumbnailWindow(48..50, 47).isEmpty())
        assertTrue(thumbnailWindow(-5..0, 47).isEmpty())
        assertTrue(thumbnailWindow(1..1, 0).isEmpty())
    }

    @Test fun hugeWindowIsBoundedAndPrioritizesVisiblePages() {
        assertEquals((5 until 5 + MAX_THUMBNAIL_WINDOW).toList(),
            thumbnailWindow(5..Int.MAX_VALUE, Int.MAX_VALUE))
        val nearlyFull = thumbnailWindow(2 until MAX_THUMBNAIL_WINDOW, 1_000)
        assertEquals(MAX_THUMBNAIL_WINDOW, nearlyFull.size)
        assertEquals(listOf(1, MAX_THUMBNAIL_WINDOW), nearlyFull.takeLast(2))
    }

    @Test fun dimensionsRespectAspectAndStayBoundedForExtremePages() {
        assertEquals(ThumbnailSize(128, 256), thumbnailSize(500, 1000, 256))
        assertEquals(ThumbnailSize(256, 128), thumbnailSize(1000, 500, 256))
        assertEquals(ThumbnailSize(1, 256), thumbnailSize(1, Int.MAX_VALUE, 256))
        assertEquals(ThumbnailSize(256, 1), thumbnailSize(Int.MAX_VALUE, 1, 256))
    }
}
