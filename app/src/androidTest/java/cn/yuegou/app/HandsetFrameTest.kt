package cn.yuegou.app

import android.graphics.Bitmap
import android.graphics.Color
import cn.yuegou.storage.Book
import org.junit.Assert.*
import org.junit.Test

class HandsetFrameTest {
    @Test fun identicalPixelsAndLiveIdentityAreBothRequired() {
        val image = Bitmap.createBitmap(306,396,Bitmap.Config.ARGB_8888)
        val pixels = IntArray(image.width * image.height)
        val expected = Book("id","A00",1,48,revision=3)
        fun accepted(book: Book = expected, first: Int = 1, line: String? = "target"): Boolean {
            val reference = rasterCounts(image::getPixel)
            val bulk = image.bulkCounts(pixels)
            assertEquals(reference, bulk)
            return bulk.first > 40 && book.matchesFrame(expected,1,first,line,"target")
        }
        try {
            image.eraseColor(Color.WHITE)
            assertFalse(accepted())
            repeat(64) { image.setPixel(6 + 4 * it, 8, Color.BLACK) }
            assertTrue(accepted())
            assertFalse(accepted(expected.copy(revision=2)))
            assertFalse(accepted(expected.copy(digest="other")))
            assertFalse(accepted(first=2))
            assertFalse(accepted(line="wrong"))
            assertFalse(accepted(line=null))
        } finally { image.recycle() }
    }
}
