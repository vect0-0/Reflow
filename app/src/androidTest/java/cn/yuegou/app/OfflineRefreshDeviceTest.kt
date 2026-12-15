package cn.yuegou.app

import android.graphics.Bitmap
import androidx.test.platform.app.InstrumentationRegistry
import cn.yuegou.storage.Library
import cn.yuegou.storage.PersonalNote
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class OfflineRefreshDeviceTest {
    private enum class Reply { ARTICLE, LOGIN, SHELL, INVALID_IMAGE, INTERRUPTED, NO_SPACE, STALLED }

    @Test fun rejectedAndCancelledRefreshKeepBodyImageAndNote() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val library = Library(context)
        val cache = Files.createTempDirectory(context.cacheDir.toPath(),"refresh-").toFile()
        val image = ByteArrayOutputStream().apply {
            val bitmap = Bitmap.createBitmap(8,8,Bitmap.Config.ARGB_8888)
            try { check(bitmap.compress(Bitmap.CompressFormat.PNG,100,this)) } finally { bitmap.recycle() }
        }.toByteArray()
        val reply = AtomicReference(Reply.ARTICLE)
        val release = CountDownLatch(1)
        val server = ServerSocket(0,5,InetAddress.getByName("127.0.0.1"))
        val url = "http://127.0.0.1:" + server.localPort + "/" + UUID.randomUUID()
        val worker = thread(isDaemon=true) {
            try {
                while (!server.isClosed) server.accept().use { socket ->
                    val request = socket.getInputStream().bufferedReader()
                    val asset = request.readLine()?.startsWith("GET /figure ") == true
                    while (!request.readLine().isNullOrEmpty()) Unit
                    val mode = reply.get()
                    val type = when {
                        asset -> if (mode == Reply.INVALID_IMAGE) "image/jpeg" else "image/png"
                        mode == Reply.LOGIN -> "text/plain"
                        else -> "text/html"
                    }
                    val bytes = if (asset) image else when (mode) {
                        Reply.LOGIN -> "Please sign in to continue"
                        Reply.SHELL -> "<article><p>Loading...</p><script>run()</script></article>"
                        else -> "<article><p>Local copy: $mode</p><img src='/figure'></article>"
                    }.toByteArray()
                    val length = when (mode) {
                        Reply.NO_SPACE -> Long.MAX_VALUE
                        Reply.INTERRUPTED, Reply.STALLED -> bytes.size + 1024L
                        else -> bytes.size.toLong()
                    }
                    val output = socket.getOutputStream()
                    output.write(("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: $length\r\n" +
                        "Connection: close\r\n\r\n").toByteArray())
                    if (mode != Reply.NO_SPACE) output.write(bytes)
                    output.flush()
                    if (mode == Reply.STALLED) release.await(10,TimeUnit.SECONDS)
                }
            } catch (_: SocketException) { check(server.isClosed) }
        }
        try {
            val saved = saveOffline(library,library.addLink(url),cache,null) {}
            assertTrue(saved.missing.isEmpty())
            val original = library.file(saved).readBytes()
            library.saveNote(PersonalNote(saved.id,1,saved.revision,body="local note"))
            fun verifyOriginal() {
                val reopened = library.reopen(saved.id)
                assertEquals(saved.revision,reopened.revision)
                val body = library.file(reopened)
                assertArrayEquals(original,body.readBytes())
                assertArrayEquals(image,File(body.parentFile,"assets/0.img").readBytes())
                assertEquals("local note",library.notes(saved.id).single().body)
                assertTrue(cache.listFiles()!!.isEmpty())
            }
            for (mode in listOf(Reply.LOGIN,Reply.SHELL,Reply.INVALID_IMAGE,Reply.INTERRUPTED,Reply.NO_SPACE)) {
                reply.set(mode)
                val failure = runCatching { saveOffline(library,saved,cache,null) {} }.exceptionOrNull()
                assertTrue("$mode: $failure",failure is IOException)
                if (mode == Reply.NO_SPACE) assertTrue(failure?.message.orEmpty().contains("空间不足"))
                verifyOriginal()
            }
            reply.set(Reply.STALLED)
            val started = CompletableDeferred<Unit>()
            val refresh = launch { saveOffline(library,saved,cache,null) { started.complete(Unit) } }
            withTimeout(5000) { started.await() }
            withTimeout(5000) { refresh.cancelAndJoin() }
            assertTrue(refresh.isCancelled)
            verifyOriginal()
        } finally {
            release.countDown()
            server.close()
            worker.join(2000)
            library.list().singleOrNull { it.url == url }?.let { library.remove(it.id) }
            cache.deleteRecursively()
        }
    }
}
