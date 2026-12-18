package cn.yuegou.app

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import cn.yuegou.storage.*
import kotlinx.coroutines.*
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.core.content.IntentCompat
import java.net.URI

internal data class Intake(
    val uri: Uri? = null, val text: String = "", val direct: Boolean = false,
    val link: Book? = null, val topic: String? = null, val subject: String = "", val invalid: Boolean = false
)

// Retain requests across rotation, never serialize shared text, URIs or drafts into the bundle.
internal class Inbox : ViewModel() {
    val pending = mutableStateListOf<Intake>()
    var collecting by mutableStateOf<Intake?>(null)
    var saved by mutableStateOf<Book?>(null)
    var note by mutableStateOf<PersonalNote?>(null)
    var guarding by mutableStateOf(false)
    var editing by mutableStateOf(false)
    var target by mutableStateOf<Intake?>(null)
    fun receive(intent: Intent?) {
        if (intent == null) return
        val send = intent.action == Intent.ACTION_SEND
        if (!send && intent.action != Intent.ACTION_VIEW) return
        val stream = if (send) IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri else intent.data
        val uri = stream?.takeIf { it.scheme == "content" && it.authority != "cn.yuegou.app.originals" }
        val text = if (send) intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty() else ""
        pending.add(Intake(uri, text, direct = !send && uri != null,
            invalid = uri == null && (stream != null || !send || sharedLinks(text).isEmpty()), subject = intent.getStringExtra(Intent.EXTRA_SUBJECT).orEmpty()))
    }
}

internal fun sharedLinks(text: String): List<String> =
    Regex("""(?i)https?://[^\s<>"，。！？、【】]+""").findAll(text).mapNotNull {
        val url = it.value.trimEnd('.', ',', ';', '）')
        val parsed = runCatching { URI(url) }.getOrNull()
        url.takeIf { parsed?.host != null && parsed.rawUserInfo == null && parsed.port in -1..65535 }
    }.distinct().toList()

@Composable internal fun TopicChecks(topics: List<Topic>, ids: Set<String>, enabled: Boolean = true,
    change: (Set<String>) -> Unit) {
    topics.forEach { t ->
        val checked = t.id in ids
        Row(Modifier.fillMaxWidth().clickable(enabled = enabled) { change(if (checked) ids - t.id else ids + t.id) },
            verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked, { change(if (it) ids + t.id else ids - t.id) }, enabled = enabled)
            Text(t.name)
        }
    }
}

@Composable internal fun CollectDialog(request: Intake, library: Library, topics: List<Topic>,
    create: (String, (Topic) -> Unit) -> Unit, close: () -> Unit, done: (Book) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val uri = request.uri
    var title by remember { mutableStateOf(request.link?.name ?: request.subject) }
    var source by remember { mutableStateOf("") }
    var address by remember { mutableStateOf(request.text) }
    val links = remember(address) { sharedLinks(address) }
    var selected by remember(links) { mutableStateOf(links.singleOrNull()) }
    var ids by remember { mutableStateOf(setOfNotNull(request.topic)) }
    var newTopic by remember { mutableStateOf("") }
    var encoding by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var conflict by remember { mutableStateOf<Book?>(null) }
    var merging by remember { mutableStateOf<String?>(null) }
    var locked by remember { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    var job by remember { mutableStateOf<Job?>(null) }
    var offline by remember { mutableStateOf<Book?>(null) }
    var saveOffline by remember(request) { mutableStateOf(false) }
    val busy = job != null
    LaunchedEffect(uri) {
        if (uri == null) return@LaunchedEffect
        try {
            source = withContext(Dispatchers.IO) {
                ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                }.orEmpty()
            }
            if (title.isBlank()) title = source
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = "无法读取文件名，请检查授权" }
    }
    fun save(merge: Boolean, download: Boolean = false) {
        if (job != null) return
        error = null
        if (merge) merging = conflict?.id
        conflict = null
        val selectedTopics = ids
        val selectedUrl = selected
        val selectedTitle = title.trim()
        val selectedEncoding = encoding
        val sourceName = source
        val mergeId = merging
        job = scope.launch(start = CoroutineStart.LAZY) {
            val chars = if (locked) password.toCharArray() else null
            password = ""
            try {
                val result = withContext(Dispatchers.IO) {
                    if (uri == null) {
                        val url = requireNotNull(selectedUrl)
                        library.addLink(url, selectedTitle.ifEmpty { URI(url).host }, topicIds = selectedTopics)
                    } else library.collect(uri, chars, linkItemId = request.link?.itemId, merge = mergeId != null, expectedMergeId = mergeId,
                        encoding = selectedEncoding, title = selectedTitle.takeUnless { it.isBlank() || it == sourceName }, topicIds = selectedTopics)
                }
                if (download && result.format == BookFormat.LINK) offline = result else done(result)
            } catch (e: CancellationException) { throw e }
            catch (e: LinkConflictException) { conflict = e.existing }
            catch (e: PdfPasswordException) { locked = true; error = if (e.wrongPassword) "密码不正确" else "需要打开密码" }
            catch (e: Exception) { error = e.localizedMessage ?: "导入失败，请重新选择" }
            finally { chars?.fill(0.toChar()); job = null }
        }.also { it.start() }
    }
    offline?.let { link ->
        OfflineDialog(link, library, { done(link) }, done)
        return
    }
    if (locked && conflict == null) {
        AlertDialog(onDismissRequest = { if (!busy) close() },
            title = { Text(error ?: "输入 PDF 打开密码") },
            text = {
                OutlinedTextField(password, { password = it }, singleLine = true, enabled = !busy,
                    visualTransformation = PasswordVisualTransformation(), label = { Text("PDF 打开密码") })
            },
            confirmButton = { TextButton({ save(false) }, enabled = !busy) { Text("存到书架") } },
            dismissButton = { TextButton({ job?.cancel() ?: close() }) { Text("取消") } })
        return
    }
    AlertDialog(onDismissRequest = { if (!busy) close() }, modifier = Modifier.imePadding(),
        title = {
            val label = if (request.link != null) "关联本地文件" else if (uri == null) "添加网址" else "添加资料"
            if (uri == null && request.text.isNotBlank()) {
                // A shared URL is ready for review; don't let the IME cover the actions.
                val heading = remember { FocusRequester() }
                Text(label, Modifier.focusRequester(heading).focusable())
                LaunchedEffect(request) { heading.requestFocus() }
            } else Text(label)
        },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (uri == null) {
                OutlinedTextField(address, { address = it }, label = { Text("网址或分享文字") }, maxLines = 3, enabled = !busy)
                if (links.isEmpty()) Text("请输入有效的 HTTP(S) 网址")
                links.forEach { url ->
                    Row(Modifier.fillMaxWidth().clickable(enabled = !busy && links.size > 1) { selected = url },
                        verticalAlignment = Alignment.CenterVertically) {
                        if (links.size > 1) RadioButton(selected == url, { selected = url }, enabled = !busy)
                        Text(URI(url).host + (if (saveOffline) " · 离线保存" else " · 仅链接") + "\n" + url,
                            maxLines = 4, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            if (uri != null && source.isNotBlank()) Text("格式 · " + source.substringAfterLast('.', "自动识别").uppercase())
            OutlinedTextField(title, { title = it }, label = { Text("显示名") }, singleLine = true, enabled = !busy)
            if (uri != null && source.substringAfterLast('.').lowercase() in listOf("txt","md","markdown")) {
                Row(Modifier.horizontalScroll(rememberScrollState())) { listOf("UTF-8", "GB18030", "UTF-16LE", "UTF-16BE").forEach { name ->
                    FilterChip(encoding == name, { encoding = name }, { Text(name) }, enabled = !busy)
                } }
                val preview by produceState("自动识别编码", encoding) {
                    val charset = encoding ?: return@produceState
                    value = try { withContext(Dispatchers.IO) { library.previewText(uri, charset).take(320) } }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { "无法按此编码读取" }
                }
                Text(preview, maxLines = 5)
            }
            Text("分类", style = MaterialTheme.typography.titleSmall)
            TopicChecks(topics, ids, enabled = !busy) { ids = it }
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(newTopic, { newTopic = it }, Modifier.weight(1f), singleLine = true,
                    label = { Text("新分类") }, enabled = !busy)
                TextButton({ create(newTopic.trim()) { ids = ids + it.id; newTopic = "" } },
                    enabled = newTopic.isNotBlank() && !busy) { Text("新建") }
            }
            if (uri == null) {
                Text("保存方式", style = MaterialTheme.typography.titleSmall)
                listOf(false to "仅保存链接", true to "下载离线副本").forEach { (download, label) ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .clickable(enabled = !busy) { saveOffline = download },
                        verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(saveOffline == download, { saveOffline = download }, enabled = !busy)
                        Text(label)
                    }
                }
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (busy) LinearProgressIndicator()
        } },
        confirmButton = { Button({ save(false, uri == null && saveOffline) }, Modifier.semantics { contentDescription = "确认收集" }, enabled = !busy && (uri != null || selected != null)) {
            Text(when {
                request.link != null -> "确认关联"
                uri != null -> "存到书架"
                saveOffline -> "保存离线"
                else -> "保存链接"
            })
        } },
        dismissButton = { TextButton({ job?.cancel() ?: close() }) { Text("取消") } })
    conflict?.let { book ->
        AlertDialog({ conflict = null }, title = { Text("已有相同文件") },
            text = { Text("合并《"+book.name+"》的本地文件、分类、笔记和进度到此链接，保留原网址。") },
            confirmButton = { TextButton({ save(true) }) { Text("合并") } },
            dismissButton = { TextButton({ conflict = null }) { Text("取消") } })
    }
}
