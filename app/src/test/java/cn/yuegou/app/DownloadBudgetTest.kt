package cn.yuegou.app

import java.io.IOException
import org.junit.Assert.assertThrows
import org.junit.Test

class DownloadBudgetTest {
    @Test fun failedDownloadReleasesOnlyItsOwnSpaceOnce() {
        val budget = DownloadBudget(100)
        val retained = budget.Reservation()
        val failed = budget.Reservation()
        retained.reserve(60)
        failed.reserve(40)
        assertThrows(IOException::class.java) { failed.reserve(1) }
        failed.discard()
        failed.discard()
        retained.reserve(40)
        assertThrows(IOException::class.java) { retained.reserve(1) }
    }
}
