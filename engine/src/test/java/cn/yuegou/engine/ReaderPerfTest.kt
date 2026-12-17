package cn.yuegou.engine

import org.junit.Assert.*
import org.junit.Test

class ReaderPerfTest {
    @Test fun observationsAreIsolatedAndMissingValuesAreNotZero() {
        ReaderPerf.count("off")
        val id = ReaderPerf.begin()
        try {
            ReaderPerf.count("hit")
            ReaderPerf.add("probe", 2700)
            ReaderPerf.add("probe", 1400)
            assertThrows(IllegalArgumentException::class.java) { ReaderPerf.count("https://private") }
            assertThrows(IllegalStateException::class.java) { ReaderPerf.finish(id + 1) }
        } finally { assertEquals("hit_count=1 probe_us=4", ReaderPerf.finish(id)) }
        assertEquals("", ReaderPerf.finish(ReaderPerf.begin()))
    }
}
