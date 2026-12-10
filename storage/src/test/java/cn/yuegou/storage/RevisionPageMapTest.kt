package cn.yuegou.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RevisionPageMapTest {
    @Test fun reorderAndDuplicateSelectFirstSurvivingInstance() {
        val map = RevisionPageMap(4, 5, listOf(null, 3, 2, 3, 1))
        assertFalse(map.identity)
        assertEquals(2, map.progress(3))
        assertEquals(3, map.progress(2))
        assertEquals(5, map.progress(1))
        assertEquals(2, map.progress(4))
    }

    @Test fun deletingTheCurrentPageFollowsNearestOldNeighborOrRestarts() {
        assertEquals(4, RevisionPageMap(4, 4, listOf(1, null, 1, 3)).progress(2))
        assertEquals(1, RevisionPageMap(4, 2, listOf(null, null)).progress(4))
        assertTrue(RevisionPageMap(3, 3, listOf(1,2,3)).identity)
        assertFalse(RevisionPageMap(3, 3, listOf(1,null,3)).identity)
    }

    @Test fun mapsMustDescribeEveryNewPageAndReferOnlyToExistingPages() {
        for (invalid in listOf(listOf(0), listOf(-1), listOf(4), emptyList(), listOf(2,1))) {
            assertThrows(IllegalArgumentException::class.java) { RevisionPageMap(3, 1, invalid) }
        }
        assertThrows(IllegalArgumentException::class.java) { RevisionPageMap(3, 0, emptyList()) }
    }
}
