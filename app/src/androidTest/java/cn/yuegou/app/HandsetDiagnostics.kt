package cn.yuegou.app

import android.app.Instrumentation
import android.os.Build
import android.os.Debug
import android.os.StrictMode
import android.os.strictmode.DiskReadViolation
import android.os.strictmode.DiskWriteViolation
import cn.yuegou.engine.ReaderPerf
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Probe-only diagnostics. Keep StrictMode out of acceptance runs; never log stack traces or paths. */
internal class HandsetDiagnostics(
    private val inst: Instrumentation,
    private val strict: Boolean,
    private val log: (String) -> Unit
) {
    private val sampler = Executors.newSingleThreadScheduledExecutor()
    private val pss = mutableListOf<Pair<Long, Long>>()
    private val reads = AtomicInteger()
    private val writes = AtomicInteger()
    private var original: StrictMode.ThreadPolicy? = null
    private val counters = listOf("gc-count", "gc-time", "bytes-allocated")
    private var current = -1
    var phase = "click"
        set(value) {
            field = value
            log("stage=$value iteration=$current device_ns=${System.nanoTime()}")
        }

    fun samples(): List<Pair<Long,Long>> = synchronized(pss) { pss.toList() }

    private fun stats() = counters.associateWith { Debug.getRuntimeStat("art.gc.$it")?.toLongOrNull() }

    fun record(run: Int, action: () -> Unit) {
        current = run
        phase = "click"
        if (strict) {
            check(Build.VERSION.SDK_INT >= 28)
            inst.runOnMainSync {
                original = StrictMode.getThreadPolicy()
                StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.Builder()
                    .detectDiskReads().detectDiskWrites().penaltyListener({ it.run() }) {
                        when (it) {
                            is DiskReadViolation -> reads.incrementAndGet()
                            is DiskWriteViolation -> writes.incrementAndGet()
                        }
                        val site = it.stackTrace.firstOrNull { frame -> frame.className.startsWith("cn.yuegou.") }
                        val owner = when {
                            site == null -> "framework"
                            site.className.startsWith("cn.yuegou.app.Handset") -> "test"
                            else -> "app"
                        }
                        val method = site?.let { frame -> frame.className + "." + frame.methodName } ?: "unknown"
                        log("disk=${it.javaClass.simpleName} stage=$phase owner=$owner method=$method iteration=$current")
                    }.build())
            }
        }
        val before = stats()
        val id = ReaderPerf.begin()
        log("run=$run open_id=$id")
        var outcome = "ok"
        try {
            sampler.scheduleAtFixedRate({
                val sample = System.nanoTime() to Debug.getPss()
                synchronized(pss) { pss += sample }
                if (pss.size % 10 == 1) log("heartbeat_ns=${sample.first} pss_kb=${sample.second} iteration=$run")
            }, 0, 200, TimeUnit.MILLISECONDS)
            action()
        } catch (e: Throwable) {
            outcome = if (e is CancellationException) "cancelled" else "failed"
            log("run=$run open_id=$id phase=$phase reason=${e.javaClass.simpleName}")
            throw e
        } finally {
            val report = ReaderPerf.finish(id)
            sampler.shutdown()
            original?.let { inst.runOnMainSync { StrictMode.setThreadPolicy(it) } }
            log("run=$run open_id=$id outcome=$outcome $report")
            check(sampler.awaitTermination(5, TimeUnit.SECONDS))
            val after = stats()
            val runtime = Runtime.getRuntime()
            val memory = buildString {
                append("run=$run open_id=$id heap_bytes=${runtime.totalMemory() - runtime.freeMemory()}")
                append(" native_bytes=${Debug.getNativeHeapAllocatedSize()}")
                File("/proc/self/fd").list()?.let { append(" fds=${it.size}") }
                File("/proc/self/task").list()?.let { append(" threads=${it.size}") }
                for (key in counters) {
                    val delta = (after[key] ?: continue) - (before[key] ?: continue)
                    if (delta >= 0) append(" ${key.replace('-', '_')}=$delta")
                }
                if (strict) append(" main_disk_reads=$reads main_disk_writes=$writes")
                append(" settled_pss_kb=${Debug.getPss()} pss_count=${pss.size}")
                pss.maxOfOrNull { it.second }?.let { append(" sampled_peak_pss_kb=$it") }
            }
            log(memory)
            pss.chunked(40).forEach { batch ->
                log("run=$run open_id=$id pss_ms_kb=" + batch.joinToString(",") { "${(it.first-id)/1_000_000}:${it.second}" })
            }
            check(pss.isNotEmpty() && pss.all { it.second > 0 })
        }
    }
}
