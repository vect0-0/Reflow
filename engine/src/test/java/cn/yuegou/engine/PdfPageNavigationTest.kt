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
}
