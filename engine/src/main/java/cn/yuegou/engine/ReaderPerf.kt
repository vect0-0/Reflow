package cn.yuegou.engine

import android.os.Trace

/** Opt-in, single foreground probe. Labels are fixed stage names, never document data. */
object ReaderPerf {
    private class Run(val start: Long, val values: MutableMap<String, Long> = linkedMapOf())
    @Volatile private var run: Run? = null

    @Synchronized fun begin(): Long {
        check(run == null)
        return System.nanoTime().also { run = Run(it) }
    }

    @Synchronized fun finish(id: Long): String {
        val current = checkNotNull(run)
        check(current.start == id)
        run = null
        return current.values.entries.joinToString(" ") { (key,value) ->
            "$key=" + if (key.endsWith("_us")) value / 1000 else value
        }
    }

    val active get() = run != null
    private val label = Regex("[a-z][a-z0-9_]{0,47}")
    private fun record(name: String, value: Long, first: Boolean = false, id: Long? = run?.start) {
        val current = run ?: return
        if (id != current.start) return
        require(label.matches(name))
        synchronized(this) {
            if (current === run && (!first || name !in current.values))
                current.values[name] = (current.values[name] ?: 0L) + value
        }
    }

    fun mark(name: String) {
        val id = run?.start ?: return
        record("${name}_us", System.nanoTime() - id, first = true, id = id)
    }

    fun markImage(copyDone: Long) {
        val id = run?.start ?: return
        if (copyDone >= id) record("image_return_us", copyDone - id, first = true, id = id)
    }

    fun count(name: String) { if (active) record("${name}_count", 1) }
    fun total(name: String, value: Long) { if (active) record(name, value) }
    fun add(name: String, nanos: Long) { if (active) record("${name}_us", nanos) }

    @Synchronized fun latest(name: String, nanos: Long?) {
        val current = run ?: return
        require(label.matches(name))
        val key = "${name}_us"
        if (nanos == null) current.values.remove(key) else current.values[key] = nanos
    }

    fun start(name: String): Long {
        val id = run?.start ?: return 0
        require(label.matches(name))
        Trace.beginSection("yg:$id:$name")
        return System.nanoTime()
    }

    fun end(name: String, start: Long) {
        if (start == 0L) return
        Trace.endSection()
        val id = run?.start ?: return
        if (start >= id) record("${name}_us", System.nanoTime() - start, id = id)
    }

    /** Synchronous sections only, never span a dispatcher switch. */
    inline fun <T> stage(name: String, block: () -> T): T {
        val start = start(name)
        try { return block() } finally { end(name, start) }
    }
}
