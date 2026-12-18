package cn.yuegou.app

import org.junit.Assert.assertEquals
import org.junit.Test

class PdfToolSelectionTest {
    @Test fun protectedAndReadOnlyOnlyOfferTheOriginal() {
        assertEquals(listOf(PdfSource.ORIGINAL), pdfSources(true, true, true))
        assertEquals(listOf(PdfSource.ORIGINAL), pdfSources(false, false, false))
    }

    @Test fun draftIsNotAStoredFile() {
        assertEquals(listOf(PdfSource.ORIGINAL, PdfSource.SAVE), pdfSources(false, false, true))
        assertEquals(listOf(PdfSource.ORIGINAL, PdfSource.SAVED), pdfSources(false, true, false))
        assertEquals(PdfSource.entries.toList(), pdfSources(false, true, true))
    }
}
