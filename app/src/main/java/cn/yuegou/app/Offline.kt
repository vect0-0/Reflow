package cn.yuegou.app

import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import cn.yuegou.storage.*
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.*
import okhttp3.*
import org.commonmark.node.AbstractVisitor
import org.commonmark.node.Image
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode

private open class OfflineFailure(message: String) : IOException(message)
private class InsufficientSpace : OfflineFailure("可用空间不足，未保存离线资料")
private val http by lazy {
    OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).cookieJar(CookieJar.NO_COOKIES)
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                val addresses = Dns.SYSTEM.lookup(hostname)
                // Validate the address actually used for the connection (DNS rebinding included).
                if (addresses.any(::forbiddenAddress)) throw UnknownHostException("address is not public")
                return addresses
            }
        }).build()
}

// User-initiated downloads must not be able to probe the device, its LAN or metadata services.
private fun forbiddenAddress(address: InetAddress): Boolean {
    if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
        address.isSiteLocalAddress || address.isMulticastAddress) return true
    val bytes = address.address
    if (bytes.size == 4) {
        val a = bytes[0].toInt() and 0xff
        val b = bytes[1].toInt() and 0xff
        if (a == 100 && b in 64..127) return true                      // carrier-grade NAT
        if (a == 198 && (b == 18 || b == 19)) return true               // benchmarking
        if (a == 192 && b == 0 && (bytes[2].toInt() and 0xff) == 0) return true // protocol assignments
        if (a == 0) return true                                         // "this network"
    } else if (bytes.size == 16 && (bytes[0].toInt() and 0xfe) == 0xfc) return true // IPv6 unique local
    return false
}

/** Reject literal loopback/private hosts without a DNS lookup; hostnames are checked by [http]'s Dns. */
private fun forbiddenHostLiteral(host: String): Boolean {
    val name = host.trimEnd('.').lowercase()
    if (name == "localhost" || name.endsWith(".localhost")) return true
    val candidate = name.removeSurrounding("[", "]")
    val looksLikeIp = candidate.contains(':') || candidate.all { it.isDigit() || it == '.' }
    if (!looksLikeIp) return false
    val parsed = runCatching { InetAddress.getByName(candidate) }.getOrNull() ?: return true
    return forbiddenAddress(parsed)
}

internal fun checkedAddress(address: String, base: URI? = null): URI {
    val url = try { base?.resolve(address) ?: URI(address) }
        catch (_: Exception) { throw OfflineFailure("网址无效") }
    val host = url.host
    if (host.isNullOrBlank() || url.rawUserInfo != null || url.port !in -1..65535 ||
        url.scheme?.lowercase() !in listOf("http","https") ||
        base?.scheme.equals("https",true) && !url.scheme.equals("https",true) ||
        forbiddenHostLiteral(host))
        throw OfflineFailure("网址或重定向不安全")
    return url
}

internal fun publicAddress(raw: String): String? = runCatching {
    val u = checkedAddress(raw)
    u.scheme + "://" + u.rawAuthority + u.rawPath
}.getOrNull()

private data class ResponseInfo(val url: URI, val type: String, val charset: String?)

internal class DownloadBudget(private var free: Long) {
    inner class Reservation {
        private var taken = 0L
        fun reserve(bytes: Int) = synchronized(this@DownloadBudget) {
            require(bytes >= 0)
            if (bytes > free) throw InsufficientSpace()
            free -= bytes
            taken += bytes
        }
        fun discard() = synchronized(this@DownloadBudget) {
            free += taken
            taken = 0
        }
    }
}

private suspend fun Call.writeBody(body: ResponseBody, target: File, limit: Long, shared: DownloadBudget.Reservation?, progress: (Long) -> Unit) =
    coroutineScope {
        // 发布时需另写私有副本。分块传输没有 Content-Length，也要在写入前检查空间。
        val budget = requireNotNull(target.parentFile).usableSpace / 2
        val length = body.contentLength()
        if (length > budget) throw InsufficientSpace()
        if (length > limit) throw OfflineFailure("单项资源超出可解析大小")
        val writer = async(Dispatchers.IO) {
            var count = 0L
            val buffer = ByteArray(65536)
            body.byteStream().use { input ->
                target.outputStream().use { output ->
                    while (true) {
                        ensureActive()
                        val n = try {
                            input.read(buffer)
                        } catch (e: IOException) {
                            // Call.cancel() 唤醒阻塞读取时，不能让 SocketException 覆盖协程取消。
                            ensureActive()
                            throw e
                        }
                        ensureActive()
                        if (n < 0) break
                        count += n
                        if (count > budget) throw InsufficientSpace()
                        if (count > limit) throw OfflineFailure("单项资源超出可解析大小")
                        shared?.reserve(n)
                        output.write(buffer,0,n)
                        progress(count)
                    }
                }
            }
            if (count == 0L || (length >= 0 && length != count)) throw OfflineFailure("下载内容不完整")
        }
        try {
            writer.await()
        } catch (e: CancellationException) {
            // 线程中断无法可靠唤醒阻塞的 socket 读取，先关闭请求再等待写入任务退出。
            this@writeBody.cancel()
            throw e
        }
    }

private suspend fun fetch(url: String, target: File, image: Boolean, shared: DownloadBudget.Reservation? = null,
                          progress: (Long) -> Unit): ResponseInfo {
    var address = checkedAddress(url)
    repeat(6) {
        val context = currentCoroutineContext()
        context.ensureActive()
        val call = http.newCall(Request.Builder().url(address.toASCIIString()).build())
        val response = suspendCancellableCoroutine<Response> { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWith(Result.failure(OfflineFailure("网络不可用或连接中断")))
                }
                override fun onResponse(call: Call, response: Response) {
                    continuation.resume(response) { _, value, _ -> value.close() }
                }
            })
        }
        response.use { r ->
            if (r.isRedirect) {
                address = checkedAddress(r.header("Location") ?: throw OfflineFailure("重定向缺少地址"), address)
                return@repeat
            }
            if (r.code != 200) throw OfflineFailure("无法访问（HTTP " + r.code + "），请检查访问权限")
            val body = r.body ?: throw OfflineFailure("响应缺少内容")
            val media = body.contentType()
            val type = media?.let { it.type + "/" + it.subtype }.orEmpty()
            if (image && type !in setOf("image/png","image/jpeg","image/webp","image/gif"))
                throw OfflineFailure("图片类型不受支持")
            if (!image && type !in setOf("text/html","application/xhtml+xml","application/pdf","application/octet-stream","text/markdown","text/plain"))
                throw OfflineFailure("不支持的网页类型")
            val limit = if (type.startsWith("text/") || type == "application/xhtml+xml") 12L shl 20 else Long.MAX_VALUE
            call.writeBody(body,target,limit,shared,progress)
            return ResponseInfo(address,type,media?.charset()?.name())
        }
    }
    throw OfflineFailure("重定向次数过多")
}

internal suspend fun downloadImage(url: String, dest: File, shared: DownloadBudget? = null): Unit = withContext(Dispatchers.IO) {
    val dir = requireNotNull(dest.parentFile)
    dir.mkdirs()
    val part = File.createTempFile("img-", ".part",dir)
    val reservation = shared?.Reservation()
    try {
        val info = fetch(url,part,true,reservation) {}
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(part.path,bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || bounds.outMimeType != info.type)
            throw OfflineFailure("图片内容或格式无效")
        val opts = BitmapFactory.Options().apply { inSampleSize = maxOf(1,maxOf(bounds.outWidth,bounds.outHeight)/512) }
        (BitmapFactory.decodeFile(part.path,opts) ?: throw OfflineFailure("图片无法读取")).recycle()
        ensureActive()
        Files.move(part.toPath(),dest.toPath(),StandardCopyOption.REPLACE_EXISTING)
        Unit
    } finally { if (part.delete()) reservation?.discard() }
}

internal data class Article(val markdown: String, val images: Map<String,String>)

private const val NO_ARTICLE = "未提取到正文，页面可能需要登录、订阅或执行脚本"
private val accessPrompt = Regex(
    """请.{0,6}登录|登录后|付费阅读|订阅后|(?:please |must )(?:sign in|log in)|(?:sign in|log in|subscribe) to (?:continue|read|view)|enable javascript|javascript (?:is )?required|启用.{0,8}脚本""",
    RegexOption.IGNORE_CASE
)
private val placeholder = Regex(
    """(?:loading|(?:正在)?加载中?|登录|login|sign in|access denied)[.…。!！\s]*|https?://\S+""",
    RegexOption.IGNORE_CASE
)

private fun hasContent(line: String) = line.isNotBlank() && !placeholder.matches(line.trim())

private fun requireReadable(text: String) {
    if (!hasContent(text) || (text.length <= 1024 && accessPrompt.containsMatchIn(text))) throw OfflineFailure(NO_ARTICLE)
}

internal fun extractArticle(doc: org.jsoup.nodes.Document): Article {
    doc.select("script,style,nav,footer,aside,iframe,object,embed,button,template,noscript,svg,[hidden],.ad,.ads,.advertisement,.sidebar").remove()
    val root = doc.selectFirst("article, .markdown-body") ?: doc.selectFirst("main") ?: doc.body()
    if (doc.selectFirst(".paywall, .login-required, [data-paywall]") != null ||
        root.selectFirst("input[type=password]") != null) throw OfflineFailure(NO_ARTICLE)
    root.select("form").remove()
    val visible = root.text()
    requireReadable(visible)
    // 标题和一个加载提示不能替换已有正文。
    val paragraphs = root.select("p,pre,table,li")
    if (paragraphs.isEmpty() && visible.length < 40 ||
        paragraphs.isNotEmpty() && paragraphs.none { hasContent(it.text()) }) throw OfflineFailure(NO_ARTICLE)
    val images = linkedMapOf<String,String>()
    val md = StringBuilder()
    fun visit(node: Node, depth: Int) {
        if (depth > 128) throw OfflineFailure("页面层级过深")
        if (node is TextNode) { md.append(node.text()); return }
        if (node !is Element) return
        val tag = node.normalName()
        when (tag) {
            "img" -> {
                val url = node.absUrl(if (node.hasAttr("data-src")) "data-src" else "src")
                val asset = images.getOrPut(url) { "assets/" + images.size + ".img" }
                md.append("\n![").append(node.attr("alt").replace("]","")).append("](").append(asset).append(")\n")
                return
            }
            "table" -> {
                node.select("tr").forEachIndexed { i,row ->
                    val cells = row.select("td,th")
                    md.append("\n|").append(cells.joinToString("|") { it.text().replace("|","\\|") }).append("|")
                    if (i==0) md.append("\n|").append("---|".repeat(cells.size))
                }
                md.append("\n")
                return
            }
            "pre" -> { md.append("\n~~~\n").append(node.wholeText()).append("\n~~~\n"); return }
            "math" -> { md.append("$").append(node.selectFirst("annotation")?.text() ?: node.text()).append("$"); return }
            "h1","h2","h3","h4","h5","h6" -> md.append("\n").append("#".repeat(tag.last().digitToInt())).append(" ")
            "li" -> md.append("\n- ")
            "blockquote" -> md.append("\n> ")
            "br","p","div" -> md.append("\n")
        }
        node.childNodes().forEach { visit(it,depth+1) }
        if (node.isBlock) md.append("\n")
    }
    visit(root,0)
    val title = doc.title().trim()
    val text = md.toString().trim()
    if (text.isBlank()) throw OfflineFailure("未找到可读正文")
    return Article((if (title.isNotEmpty() && !text.startsWith("# ")) "# $title\n\n" else "") + text,images)
}

internal fun markdownArticle(body: String, base: URI, plainText: Boolean = false): Article {
    requireReadable(body)
    if (body.lineSequence().none { line -> !line.trimStart().startsWith("# ") && hasContent(line) })
        throw OfflineFailure(NO_ARTICLE)
    if (plainText || "![" !in body) return Article(body,emptyMap())

    // 只替换实际图片节点，保留代码和其余 Markdown 的原始字节对应关系。
    val assets = linkedMapOf<String,String>()
    val result = StringBuilder()
    var start = 0
    val parser = Parser.builder().includeSourceSpans(IncludeSourceSpans.BLOCKS_AND_INLINES).build()
    parser.parse(body).accept(object : AbstractVisitor() {
        override fun visit(image: Image) {
            val spans = image.sourceSpans
            val destination = image.destination
            val url = if (destination.isBlank()) "" else runCatching {
                checkedAddress(destination,base).toASCIIString()
            }.getOrDefault("")
            val asset = assets.getOrPut(url) { "assets/" + assets.size + ".img" }
            result.append(body,start,spans.first().inputIndex).append("![")
            image.accept(object : AbstractVisitor() {
                override fun visit(text: org.commonmark.node.Text) { result.append(text.literal.replace("]","")) }
                override fun visit(code: org.commonmark.node.Code) { result.append(code.literal.replace("]","")) }
            })
            result.append("](").append(asset).append(")")
            start = spans.last().inputIndex + spans.last().length
        }
    })
    return Article(result.append(body,start,body.length).toString(),assets)
}

internal suspend fun saveOffline(library: Library, book: Book, cache: File, mergeId: String?,
    progress: (String) -> Unit): Book = withContext(Dispatchers.IO) {
    val stage = Files.createTempDirectory(cache.toPath(),"offline-").toFile()
    try {
        var lastUpdate = System.nanoTime() - 150_000_000L
        fun report(message: () -> String) = synchronized(stage) {
            val now = System.nanoTime()
            if (now - lastUpdate >= 150_000_000L) {
                lastUpdate = now
                progress(message())
            }
        }
        val input = File(stage,"response.pdf")
        val info = fetch(requireNotNull(book.url),input,false) { report { "已下载 " + it / 1024 + " KB" } }
        ensureActive()
        val header = ByteArray(5)
        input.inputStream().use { it.read(header) }
        if (header.decodeToString() == "%PDF-") {
            if (book.format != BookFormat.LINK) throw OfflineFailure("网页已变成 PDF，已保留原快照")
            return@withContext library.collect(Uri.fromFile(input),linkItemId=book.itemId,merge=mergeId!=null,expectedMergeId=mergeId,title=book.name)
        }
        if (info.type !in setOf("text/html","application/xhtml+xml","text/markdown","text/plain"))
            throw OfflineFailure("内容不是有效 PDF 或网页")
        val article = if (info.type in setOf("text/markdown","text/plain")) {
            val body = input.readText(charset(info.charset ?: "UTF-8"))
            val markdown = info.type == "text/markdown" || info.url.path.endsWith(".md",ignoreCase=true)
            markdownArticle(body,info.url,plainText=!markdown)
        } else extractArticle(Jsoup.parse(input,info.charset,info.url.toASCIIString()))
        val body = File(stage, "body.md")
        body.writeText(article.markdown)
        val free = stage.usableSpace - body.length()
        if (free < 0) throw InsufficientSpace()
        val budget = DownloadBudget(free / 2)
        val images = article.images.entries.toList()
        val next = java.util.concurrent.atomic.AtomicInteger()
        val completed = java.util.concurrent.atomic.AtomicInteger()
        val failed = BooleanArray(images.size)
        // Join all workers before discarding the staging tree, including cancellation.
        coroutineScope {
            repeat(minOf(3, images.size)) {
                launch {
                    while (true) {
                        ensureActive()
                        val index = next.getAndIncrement()
                        if (index >= images.size) break
                        val (address, asset) = images[index]
                        try {
                            if (address.isBlank()) throw OfflineFailure("缺少地址")
                            val target = checkedAddress(address,info.url)
                            downloadImage(target.toASCIIString(), File(stage,asset), budget)
                        } catch (e: CancellationException) { throw e }
                        catch (e: InsufficientSpace) { throw e }
                        catch (_: Exception) { failed[index] = true }
                        completed.incrementAndGet()
                        report { "插图 ${completed.get()} / ${images.size}" }
                    }
                }
            }
        }
        val missing = failed.indices.filter { failed[it] }.map { "插图 " + (it+1) }
        if (book.format == BookFormat.WEB && missing.isNotEmpty())
            throw OfflineFailure("刷新时有资源缺失，已保留原快照")
        report { "正在校验本地快照" }
        ensureActive()
        runInterruptible { library.publishSnapshot(book,stage,missing) }
    } finally { stage.deleteRecursively() }
}

@Composable internal fun OfflineDialog(book: Book, library: Library, close: () -> Unit, done: (Book) -> Unit) {
    val cache = LocalContext.current.cacheDir
    var attempt by remember { mutableIntStateOf(0) }
    var merge by remember { mutableStateOf<String?>(null) }
    var conflict by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf("连接中") }
    LaunchedEffect(attempt) {
        error = null
        try { done(saveOffline(library,book,cache,merge) { status = it }) }
        catch (e: CancellationException) { throw e }
        catch (e: LinkConflictException) { conflict=e.existing.id; error="文件已在书架，合并会保留进度、笔记和双方分类。" }
        catch (e: PdfPasswordException) { error="此 PDF 需要密码，请通过本地文件关联" }
        catch (e: OfflineFailure) { error=e.message }
        catch (_: Exception) { error="下载或本地写入失败，请检查网络、权限及可用空间" }
    }
    AlertDialog(close, title={ Text(if (error==null) "保存离线" else "尚未更新") },
        text={ Column { Text(error ?: status); if (error==null) LinearProgressIndicator() } },
        confirmButton={ if (error!=null) TextButton({ merge=conflict;attempt++ }) { Text(if (conflict != null) "合并" else "重试") } },
        dismissButton={ TextButton(close) { Text("取消") } })
}
