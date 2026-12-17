package cn.yuegou.storage

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.security.MessageDigest
import org.json.JSONArray
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.UUID

private fun snapshotRoot(app: Context, id: String): File {
    require(Regex("[a-f0-9]{64}").matches(id))
    val root = File(app.filesDir.canonicalFile, "snapshots/$id")
    check(root == root.canonicalFile) { "快照目录无效" }
    return root
}

internal fun snapshotBody(app: Context, id: String, folder: String): File {
    require(UUID.fromString(folder).toString() == folder)
    val file = File(snapshotRoot(app, id), "$folder/body.md")
    check(file == file.canonicalFile) { "快照路径无效" }
    return file
}

internal fun removeSnapshotFiles(app: Context, id: String): Boolean {
    val root = snapshotRoot(app, id)
    if (!root.exists()) return true
    Files.walk(root.toPath()).use { paths ->
        paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
    }
    return !root.exists()
}

internal fun missingItems(json: String): List<String> = JSONArray(json).let { array ->
    List(array.length()) { array.getString(it) }
}

/** 发布前拷贝私有副本，防止来源暂存目录被取消回调、旧文件描述符或清缓存改写。 */
internal class SnapshotCandidate(app: Context, link: Book, staged: File) {
    private val source = File(staged, "body.md")
    val digest = source.sha256()
    val id = if (link.format == BookFormat.WEB) link.id else
        MessageDigest.getInstance("SHA-256").apply { update("${link.itemId}:$digest".toByteArray()) }.hex()
    val folder = UUID.randomUUID().toString()
    val body = snapshotBody(app, id, folder)
    private val root = requireNotNull(body.parentFile)

    fun prepare(staged: File) {
        Files.createDirectories(root.toPath())
        copy(source, body)
        if (body.sha256() != digest) throw IOException("快照正文回读失败")
        val assets = File(staged, "assets")
        if (assets.exists()) {
            require(Files.isDirectory(assets.toPath(), LinkOption.NOFOLLOW_LINKS))
            val target = File(root, "assets")
            Files.createDirectory(target.toPath())
            Files.newDirectoryStream(assets.toPath()).use { entries ->
                for (entry in entries) {
                    val from = entry.toFile()
                    val to = File(target, from.name)
                    val hash = copy(from, to)
                    if (to.sha256() != hash) throw IOException("快照资源回读失败")
                }
            }
        }
    }

    private fun copy(from: File, to: File): String {
        if (!Files.isRegularFile(from.toPath(), LinkOption.NOFOLLOW_LINKS) || from.length() == 0L)
            throw IOException("快照文件无效或内容为空")
        val hash = MessageDigest.getInstance("SHA-256")
        from.inputStream().use { input ->
            to.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    checkInterrupted()
                    val length = input.read(buffer)
                    if (length == -1) break
                    output.write(buffer, 0, length)
                    hash.update(buffer, 0, length)
                }
                output.fd.sync()
            }
        }
        return hash.hex()
    }

    fun discard() { root.deleteRecursively() }
}

private fun SQLiteDatabase.savedBookmarks(id: String) =
    rawQuery("SELECT page FROM bookmarks WHERE book_id=? ORDER BY page", arrayOf(id)).use { c ->
        buildList { while (c.moveToNext()) add(c.getInt(0)) }
    }

internal data class SnapshotAnchors(val page: Int, val offset: Int, val notes: List<NoteAnchor>, val bookmarks: List<Int>)
internal data class NoteAnchor(val id: String, val version: Long, val page: Int?, val endPage: Int?)
internal fun SQLiteDatabase.anchors(book: Book) = SnapshotAnchors(book.page, book.offset,
    rawQuery("""SELECT id,version,page,end_page FROM personal_notes
        WHERE book_id=? AND revision=? ORDER BY id""", arrayOf(book.id, book.revision.toString())).use { c ->
        buildList {
            while (c.moveToNext()) add(NoteAnchor(c.getString(0), c.getLong(1),
                if (c.isNull(2)) null else c.getInt(2), if (c.isNull(3)) null else c.getInt(3)))
        }
    }, savedBookmarks(book.id))

internal data class AnchorPlan(val source: SnapshotAnchors, val matched: Map<Int, Int>, val destinations: Map<String, Int?>)

/** 仅接受新旧版本均唯一的原文块。跨段笔记必须完整连续，重复内容不能兜底到第一处。 */
internal fun SnapshotAnchors.plan(before: TextIndex, after: TextIndex): AnchorPlan {
    val wanted = buildSet {
        add(page)
        addAll(bookmarks)
        for (note in notes) note.page?.let { add(it) }
    }
    val matched = uniqueBlocks(before, after, wanted)
    val destinations = notes.associate { note ->
        checkInterrupted()
        val start = note.page
        val last = note.endPage ?: start
        var dest = matched[start]
        if (start != null && last != null && dest != null) {
            val first = dest
            if (last > before.size || first + last - start > after.size ||
                (start..last).any { before[it].text != after[first + it - start].text }) dest = null
        }
        note.id to dest
    }
    return AnchorPlan(this, matched, destinations)
}

internal fun SQLiteDatabase.remapText(old: Book, plan: AnchorPlan, revision: Long): Pair<Int, Int> {
    val matched = plan.matched
    for (note in plan.source.notes) {
        val dest = plan.destinations[note.id]
        val end = if (dest != null && note.page != null && note.endPage != null) dest + note.endPage - note.page else null
        execSQL("""UPDATE personal_notes SET page=?,end_page=?,revision=?,version=version+1
            WHERE book_id=? AND id=?""", arrayOf<Any?>(dest, end, revision, old.id, note.id))
    }
    delete("bookmarks", "book_id=?", arrayOf(old.id))
    for (page in plan.source.bookmarks) {
        val dest = matched[page]
        if (dest != null) execSQL("INSERT OR IGNORE INTO bookmarks(book_id,page) VALUES(?,?)", arrayOf<Any>(old.id, dest))
        else execSQL("INSERT OR IGNORE INTO unmapped_bookmarks(book_id,revision,page) VALUES(?,?,?)",
            arrayOf<Any>(old.id, old.revision, page))
    }
    return matched[old.page]?.let { it to old.offset } ?: (1 to 0)
}

/** 只处理之前进程已成功切换的版本，当前进程的图片/正文句柄仍可继续读取。 */
internal fun SQLiteDatabase.reclaimReplacedSnapshots(app: Context) {
    val retired = rawQuery("""SELECT r.book_id,r.folder FROM retired_snapshots r
        JOIN snapshots s ON s.book_id=r.book_id AND s.folder<>r.folder""", null).use { c ->
        buildList { while (c.moveToNext()) add(c.getString(0) to c.getString(1)) }
    }
    for ((id, folder) in retired) {
        try {
            val root = requireNotNull(snapshotBody(app, id, folder).parentFile)
            if (root.exists()) Files.walk(root.toPath()).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
            delete("retired_snapshots", "book_id=? AND folder=?", arrayOf(id, folder))
        } catch (_: IOException) { /* 保留日志，下次重试。 */ }
    }
}

internal fun uniqueBlocks(before: TextIndex, after: TextIndex, wanted: Set<Int>): Map<Int, Int> {
    val selected = wanted.filter { it in 1..before.size }.associateWith { before[it].text }
    val candidates = selected.values.toHashSet()
    fun matches(index: TextIndex): Map<String, Int> {
        val result = mutableMapOf<String, Int>()
        for (page in 1..index.size) {
            checkInterrupted()
            val text = index[page].text
            if (text in candidates) result[text] = if (text in result) 0 else page
        }
        return result
    }
    val previous = matches(before)
    val next = matches(after)
    return buildMap {
        for ((page, text) in selected) {
            val dest = next[text] ?: continue
            if (previous[text] == page && dest > 0) put(page, dest)
        }
    }
}
