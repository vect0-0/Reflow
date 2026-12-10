package cn.yuegou.app

import org.junit.Assert.*
import org.junit.Test

class OutputSelectionTest {
    @Test fun parsesAndDeduplicatesNonconsecutivePages() {
        assertEquals(listOf(1, 3, 4, 5, 8), parseOutputPages(" 8，3-5,1、4 ", 9).toList())
    }
    @Test fun rejectsInvalidOrOutOfRangeSelections() {
        listOf("", "2-1", "0", "3-11", "5,", "1.5", "2147483648").forEach { bad ->
            assertThrows(IllegalArgumentException::class.java) { parseOutputPages(bad, 10) }
        }
    }
    @Test fun outputNamesAreSafeBasenames() {
        assertEquals("费用_清单", safeOutputStem("dir/sub/费用:清单.PDF"))
        assertEquals("文档", safeOutputStem("..."))
        assertEquals("name", safeOutputStem("sub\\name.pdf"))
    }
}
