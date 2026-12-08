package cn.yuegou.app

import org.junit.Assert.assertEquals
import org.junit.Test

class SpreadPagesTest {
    @Test fun referenceNavigationDoesNotReportReadingProgress() {
        val resumeWrites = mutableListOf<Int>()
        val pages = SpreadPages(47) { resumeWrites += it }
        pages.primaryChanged(12)
        pages.referenceChanged(47, 60); pages.referenceChanged(48, 60)
        assertEquals(listOf(12), resumeWrites)
        assertEquals(48, pages.reference); assertEquals(60, pages.referenceCount)
        pages.primaryChanged(13)
        assertEquals(listOf(12, 13), resumeWrites)
    }
}
