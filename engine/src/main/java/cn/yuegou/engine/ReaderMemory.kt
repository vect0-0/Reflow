package cn.yuegou.engine

import java.io.Closeable
import java.util.concurrent.CopyOnWriteArrayList

/** Owners keep their visible models. Trim callbacks run on the main thread. */
object ReaderMemory {
    const val MODEL_BYTES = 4 * 1024 * 1024
    const val FORMULA_BYTES = 2 * 1024 * 1024
    const val IMAGE_BYTES = 12 * 1024 * 1024
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    val registeredOwners get() = listeners.size
    @Volatile private var suppressedUntil = 0L
    val prefetchAllowed get() = System.nanoTime() - suppressedUntil >= 0L

    fun register(trim: () -> Unit): Closeable {
        listeners.add(trim)
        return Closeable { listeners.remove(trim) }
    }

    fun trim() {
        suppressedUntil = System.nanoTime() + 30_000_000_000L
        listeners.forEach { it() }
    }
}
