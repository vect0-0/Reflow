package cn.yuegou.app

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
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
    /** False until this ViewModel instance has taken the Activity's launch intent. */
    var launchConsumed = false
        private set

    /**
     * Called once per ViewModel (including after process death, where a new Inbox is created).
     * Configuration changes keep the same ViewModel, so the launch intent is not queued twice.
     */
    fun receiveLaunch(intent: Intent?) {
        if (launchConsumed) return
        launchConsumed = true
        receive(intent)
    }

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
        val url = trimSharedUrl(it.value)
        val parsed = runCatching { URI(url) }.getOrNull()
        url.takeIf { parsed?.host != null && parsed.rawUserInfo == null && parsed.port in -1..65535 }
    }.distinct().toList()

/** Trim sentence punctuation; a closing bracket is kept only when the URL opens a matching one. */
internal fun trimSharedUrl(value: String): String {
    var end = value.length
    fun unbalanced(open: Char, close: Char): Boolean {
        var balance = 0
        for (i in 0 until end) {
            if (value[i] == open) balance++
            else if (value[i] == close) balance--
        }
        return balance < 0
    }
    while (end > 0) {
        val c = value[end - 1]
        val cut = when (c) {
            '.', ',', ';', ':', '!', '?', '。', '，', '；', '：', '！', '？', '、', '）' -> true
            ')' -> unbalanced('(', ')')
            ']' -> unbalanced('[', ']')
            '}' -> unbalanced('{', '}')
            else -> false
        }
        if (!cut) break
        end--
    }
    return value.substring(0, end)
}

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
    var address by remember { mutableStateOf(sharedLinks(request.text).singleOrNull() ?: request.text) }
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
    @Composable fun topicsForm() {
        TopicChecks(topics, ids, enabled = !busy) { ids = it }
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(newTopic, { newTopic = it }, Modifier.weight(1f), singleLine = true,
                label = { Text("新分类") }, enabled = !busy)
            TextButton({ create(newTopic.trim()) { ids = ids + it.id; newTopic = "" } },
                enabled = newTopic.isNotBlank() && !busy) { Text("新建") }
        }
    }
    if (uri == null) {
        var choosing by remember { mutableStateOf(false) }
        val focus = LocalFocusManager.current
        UiSheet("添加网址",close, "取消添加网址", dismissible = !busy, footer = {
            Button({ save(false,saveOffline) }, Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .semantics { contentDescription = "确认收集" }, shape = RoundedCornerShape(8.dp),
                enabled = !busy && selected != null) {
                Text(if (saveOffline) "保存离线" else "保存链接")
            }
        }) {
            val colors = MaterialTheme.colorScheme
            val fieldColors = OutlinedTextFieldDefaults.colors(unfocusedContainerColor = colors.onSurface.copy(alpha = .025f),
                unfocusedBorderColor = colors.onSurface.copy(alpha = .15f))
            val finishInput = KeyboardActions(onDone = { focus.clearFocus() })
            Text("网址",Modifier.padding(vertical = 8.dp),style = MaterialTheme.typography.labelLarge,
                color = colors.onSurfaceVariant)
            OutlinedTextField(address, { address = it; error = null }, Modifier.fillMaxWidth(),
                maxLines = 3, enabled = !busy, shape = RoundedCornerShape(8.dp), colors = fieldColors,
                placeholder = { Text("网址或分享文字") }, leadingIcon = { Glyph(R.drawable.lc_link_2) },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = finishInput)
            if (links.isEmpty() && address.isNotBlank()) Text("请输入有效的 HTTP(S) 网址",color = colors.error)
            if (links.size > 1 || selected != address.trim()) {
                links.forEach { url ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(enabled = !busy) { selected = url },
                        verticalAlignment = Alignment.CenterVertically) {
                        if (links.size > 1) RadioButton(selected == url, { selected = url }, enabled = !busy)
                        Text(url,style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            Text("显示名",Modifier.padding(top = 16.dp,bottom = 8.dp),
                style = MaterialTheme.typography.labelLarge,color = colors.onSurfaceVariant)
            OutlinedTextField(title, { title = it; error = null }, Modifier.fillMaxWidth(), singleLine = true,
                enabled = !busy, shape = RoundedCornerShape(8.dp), colors = fieldColors,
                placeholder = { Text(selected?.let { URI(it).host } ?: "显示名") },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = finishInput)
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(enabled = !busy) {
                focus.clearFocus()
                choosing = !choosing
            }, verticalAlignment = Alignment.CenterVertically) {
                CompositionLocalProvider(LocalContentColor provides colors.primary) { Glyph(R.drawable.lc_folder_open) }
                Text("分类",Modifier.padding(horizontal = 12.dp))
                Text(topics.filter { it.id in ids }.joinToString("、") { it.name }.ifBlank { "未分类" },
                    Modifier.weight(1f), color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium,
                    textAlign = androidx.compose.ui.text.style.TextAlign.End)
                Glyph(if (choosing) R.drawable.lc_x else R.drawable.lc_chevron_right)
            }
            if (choosing) topicsForm()
            HorizontalDivider()
            Text("保存方式",Modifier.padding(top = 16.dp,bottom = 8.dp),
                style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
            UiSegments(listOf("仅保存链接","保存离线"), if (saveOffline) 1 else 0) {
                if (!busy) { saveOffline = it == 1; focus.clearFocus() }
            }
            Text(if (saveOffline) "确认后下载网页内容，下载失败仍保留链接。" else "仅记录网址，不下载网页内容。",
                Modifier.padding(top = 10.dp), style = MaterialTheme.typography.bodySmall,color = colors.onSurfaceVariant)
            error?.let { Text(it, color = colors.error) }
            if (busy) LinearProgressIndicator()
        }
        return
    }
    AlertDialog(onDismissRequest = { if (!busy) close() }, modifier = Modifier.imePadding(),
        title = { Text(if (request.link != null) "关联本地文件" else "添加资料") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (source.isNotBlank()) Text("格式 · " + source.substringAfterLast('.', "自动识别").uppercase())
            OutlinedTextField(title, { title = it }, label = { Text("显示名") }, singleLine = true, enabled = !busy)
            if (source.substringAfterLast('.').lowercase() in listOf("txt","md","markdown")) {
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
            topicsForm()
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (busy) LinearProgressIndicator()
        } },
        confirmButton = { Button({ save(false) }, Modifier.semantics { contentDescription = "确认收集" }, enabled = !busy) {
            Text(if (request.link != null) "确认关联" else "存到书架")
        } },
        dismissButton = { TextButton({ job?.cancel() ?: close() }) { Text("取消") } })
    conflict?.let { book ->
        AlertDialog({ conflict = null }, title = { Text("已有相同文件") },
            text = { Text("合并《"+book.name+"》的本地文件、分类、笔记和进度到此链接，保留原网址。") },
            confirmButton = { TextButton({ save(true) }) { Text("合并") } },
            dismissButton = { TextButton({ conflict = null }) { Text("取消") } })
    }
}
