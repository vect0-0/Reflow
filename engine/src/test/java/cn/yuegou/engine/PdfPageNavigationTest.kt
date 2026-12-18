package cn.yuegou.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PdfPageNavigationTest {
    @Test fun returnRestoresDeparturePageOnceRegardlessOfScrolling() {
        val navigation = PdfPageNavigation()
        assertEquals(47, navigation.jump(12, 47, 50))
        // Continuous scroll changes the reader's current page, not navigation state.
        assertEquals(12, navigation.returnPage)
        assertEquals(12, navigation.takeReturnPage())
        assertNull(navigation.returnPage)
        assertNull(navigation.takeReturnPage())
    }

    @Test fun invalidAndNoOpJumpsDoNotOverwriteReturnPoint() {
        val navigation = PdfPageNavigation()
        assertNull(navigation.jump(1, 1, 0))
        assertEquals(50, navigation.jump(1, 50, 50))
        assertNull(navigation.jump(50, 50, 50))
        assertNull(navigation.jump(50, 0, 50))
        assertNull(navigation.jump(50, 51, 50))
        assertNull(navigation.jump(0, 6, 50))
        assertEquals(1, navigation.returnPage)
    }

    @Test fun nextExplicitJumpReplacesReturnPointAndSessionExitClearsIt() {
        val navigation = PdfPageNavigation()
        assertEquals(47, navigation.jump(12, 47, 50))
        assertEquals(1, navigation.jump(48, 1, 50))
        assertEquals(48, navigation.returnPage)
        navigation.clear()
        assertNull(navigation.takeReturnPage())
    }

    @Test fun returnPointFollowsEditedPageOrderAndDropsWhenRemoved() {
        val navigation = PdfPageNavigation()
        navigation.jump(3, 7, 10)
        // New page 4 holds old page 3; new page 2 was deleted (null).
        navigation.remapReturnPage(listOf(1, null, 2, 3, 4, 5, 6, 7, 8, 9))
        assertEquals(4, navigation.returnPage)
        // The old return page 4 disappeared, so the stale return target is dropped.
        navigation.remapReturnPage(listOf(1, null, 2, 3, 5, 6, 7, 8, 9, 10))
        assertNull(navigation.returnPage)
        assertNull(navigation.takeReturnPage())
    }
}
