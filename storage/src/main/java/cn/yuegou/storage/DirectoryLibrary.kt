package cn.yuegou.storage

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** authorized 表示系统仍有持久读授权，不保证提供方当前在线。 */
data class AuthorizedRoot(val uri: Uri, val name: String, val authorized: Boolean)

data class IndexedPdf(
    val id: String,
    val uri: Uri,
    val rootUri: Uri,
    val rootName: String,
    val name: String,
    /** 授权根内的父级显示路径；不是操作系统文件路径。 */
    val folder: String,
    val sizeBytes: Long?,
    val modifiedAt: Long?,
    val hidden: Boolean,
    val favorite: Boolean,
    val bookId: String? = null,
)

class DirectoryLibrary(context: Context) {
    private val app = context.applicationContext
    private val resolver = app.contentResolver
    private val db = LibraryCatalog.get(app)
    private val scanner = SafPdfScan(resolver)

    /** 传入 ACTION_OPEN_DOCUMENT_TREE 的返回 URI（可用 OpenDocumentTree contract）。不会扫描。 */
    suspend fun authorize(uri: Uri): AuthorizedRoot = withContext(Dispatchers.IO) {
        directoryChanges.withLock {
            require(uri.scheme == "content" && DocumentsContract.isTreeUri(uri) &&
                uri == DocumentsContract.buildTreeDocumentUri(requireNotNull(uri.authority), DocumentsContract.getTreeDocumentId(uri))) {
                "需要系统文档选择器返回的目录 URI"
            }
            val alreadyGranted = uri in readableGrants()
            if (!alreadyGranted) resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            try {
                val name = scanner.rootName(uri)
                ensureActive()
                val values = ContentValues().apply { put("uri", uri.toString()); put("name", name) }
                with(db.writableDatabase) {
                    if (update("roots", values, "uri=?", arrayOf(uri.toString())) == 0) insertOrThrow("roots", null, values)
                }
                AuthorizedRoot(uri, name, authorized = true)
            } catch (e: Exception) {
                if (!alreadyGranted) {
                    try {
                        resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    } catch (releaseFailure: Exception) {
                        e.addSuppressed(releaseFailure)
                    }
                }
                throw e
            }
        }
    }

    suspend fun roots(): List<AuthorizedRoot> = withContext(Dispatchers.IO) {
        val granted = readableGrants()
        db.readableDatabase.rawQuery("SELECT uri, name FROM roots ORDER BY name COLLATE NOCASE, uri", null).use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    val uri = Uri.parse(rows.getString(0))
                    add(AuthorizedRoot(uri, rows.getString(1), uri in granted))
                }
            }
        }
    }

    /** 撤销读授权并去掉该根的索引，不改原文件，不删除应用内副本、书签或收藏。 */
    suspend fun removeRoot(uri: Uri): Unit = withContext(Dispatchers.IO) {
        directoryChanges.withLock {
            val sql = db.writableDatabase
            if (!hasRoot(uri)) return@withLock
            if (uri in readableGrants()) {
                try {
                    resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (e: SecurityException) {
                    if (uri in readableGrants()) throw e // 同时被系统撤权时，仍可移除记录。
                }
            }
            sql.delete("roots", "uri=?", arrayOf(uri.toString()))
        }
    }

    /** 返回该根的 PDF、Markdown、TXT 候选数（含隐藏）。失败或取消不提交部分索引。 */
    suspend fun scan(uri: Uri): Int = withContext(Dispatchers.IO) {
        directoryChanges.withLock {
            if (!hasRoot(uri) || uri !in readableGrants()) throw IOException("请先授权此目录")
            val name = scanner.rootName(uri)
            val folders = mutableSetOf<String>()
            val found = scanner.scan(uri,{ folders.add(it) }) { ensureActive() }
            if (uri !in readableGrants()) throw IOException("目录读授权已撤销")
            val root = uri.toString()
            val sql = db.writableDatabase
            sql.transaction {
                ensureActive()
                sql.update("roots", ContentValues().apply { put("name", name) }, "uri=?", arrayOf(root))
                sql.delete("indexed_pdfs", "root=?", arrayOf(root))
                sql.delete("folders","root=?",arrayOf(root))
                for (folder in folders) {
                    ensureActive(); sql.execSQL("INSERT INTO folders(root,path) VALUES(?,?)",arrayOf(root,folder))
                }
                for ((entry, folder) in found) {
                    ensureActive()
                    val child = DocumentsContract.buildDocumentUriUsingTree(uri, entry.documentId)
                    val id = DocumentsContract.buildDocumentUri(requireNotNull(uri.authority), entry.documentId).toString()
                    invalidateUnverifiedSource(sql, id, entry.modified, entry.size)
                    sql.insertOrThrow("indexed_pdfs", null, ContentValues().apply {
                        put("root", root); put("id", id); put("uri", child.toString())
                        put("name", entry.name); put("folder", folder)
                        put("size", entry.size); put("modified", entry.modified)
                    })
                }
                ensureActive()
            }
            found.size
        }
    }

    /** Includes empty folders after a refresh; also handles legacy scan snapshots without a rescan. */
    suspend fun folders(rootUri: Uri): List<String> = withContext(Dispatchers.IO) {
        if(rootUri !in readableGrants()) return@withContext emptyList()
        val key = rootUri.toString()
        db.readableDatabase.rawQuery("SELECT path FROM folders WHERE root=? UNION SELECT folder FROM indexed_pdfs WHERE root=?",arrayOf(key,key)).use { c -> buildSet {
            while(c.moveToNext()) {
                ensureActive(); var path=c.getString(0)
                while(path.isNotEmpty()) { add(path); path=path.substringBeforeLast('/', "") }
            }
        }.sorted() }
    }

    /** 仅返回仍有持久授权的根。重叠根可能包含同一个 id，请使用 (rootUri, id) 作为列表项键。 */
    suspend fun list(query: String = "", includeHidden: Boolean = false, favoritesOnly: Boolean = false): List<IndexedPdf> =
        withContext(Dispatchers.IO) {
            val granted = readableGrants()
            val term = query.trim()
            db.readableDatabase.rawQuery("""SELECT p.id, p.uri, p.root, r.name, p.name, p.folder, p.size, p.modified,
                COALESCE(f.hidden, 0), COALESCE(content.favorite, f.favorite, 0), link.book_id
                FROM indexed_pdfs p JOIN roots r ON p.root=r.uri LEFT JOIN item_flags f ON p.id=f.id
                LEFT JOIN book_sources link ON link.id=p.id LEFT JOIN item_flags content ON content.id=link.book_id
                ORDER BY p.name COLLATE NOCASE, p.root, p.id""", null).use { rows ->
                buildList {
                    while (rows.moveToNext()) {
                        ensureActive()
                        val root = Uri.parse(rows.getString(2))
                        val hidden = rows.getInt(8) != 0
                        val favorite = rows.getInt(9) != 0
                        if (root !in granted || (hidden && !includeHidden) || (favoritesOnly && !favorite)) continue
                        val rootName = rows.getString(3)
                        val name = rows.getString(4)
                        val folder = rows.getString(5)
                        if (term.isNotEmpty() && !name.contains(term, true) && !"$rootName/$folder".contains(term, true)) continue
                        add(IndexedPdf(rows.getString(0), Uri.parse(rows.getString(1)), root, rootName, name, folder,
                            if (rows.isNull(6)) null else rows.getLong(6), if (rows.isNull(7)) null else rows.getLong(7), hidden, favorite, rows.getString(10)))
                    }
                }
            }
        }

    suspend fun setHidden(id: String, hidden: Boolean) = setFlag(id, "hidden", hidden)

    /** id 可传 IndexedPdf.id 或本地 Book.id；已验证的来源共享内容收藏。 */
    suspend fun setFavorite(id: String, favorite: Boolean) = setFlag(id, "favorite", favorite)

    suspend fun favoriteIds(): Set<String> = withContext(Dispatchers.IO) {
        db.readableDatabase.rawQuery("SELECT id FROM item_flags WHERE favorite=1", null).use { rows ->
            buildSet { while (rows.moveToNext()) add(rows.getString(0)) }
        }
    }

    private suspend fun setFlag(inputId: String, column: String, enabled: Boolean): Unit = withContext(Dispatchers.IO) {
        val sql = db.writableDatabase
        sql.transaction {
            val id = if (column == "favorite") sql.rawQuery("SELECT book_id FROM book_sources WHERE id=?",arrayOf(inputId)).use { if(it.moveToFirst()) it.getString(0) else inputId } else inputId
            if (sql.update("item_flags", ContentValues().apply { put(column, enabled) }, "id=?", arrayOf(id)) == 0 && enabled) {
                sql.insertOrThrow("item_flags", null, ContentValues().apply {
                    put("id", id); put("hidden", false); put("favorite", false); put(column, true)
                })
            }
            sql.delete("item_flags", "id=? AND hidden=0 AND favorite=0", arrayOf(id))
        }
    }

    private fun readableGrants(): Set<Uri> = resolver.persistedUriPermissions.filter { it.isReadPermission }.mapTo(mutableSetOf()) { it.uri }

    private fun hasRoot(uri: Uri): Boolean = db.readableDatabase.rawQuery("SELECT 1 FROM roots WHERE uri=?", arrayOf(uri.toString()))
        .use { it.moveToFirst() }

    private companion object {
        // 每次完整扫描、添加和撤权互斥；目录查询不持有 SQLite 写事务。
        val directoryChanges = Mutex()
    }
}

/** Missing metadata cannot prove the URI still names the same bytes. The next import rehashes it. */
internal fun invalidateUnverifiedSource(db: android.database.sqlite.SQLiteDatabase, id: String, modified: Long?, size: Long?) {
    if (modified == null || size == null) {
        db.delete("book_sources", "id=?", arrayOf(id))
    } else {
        db.execSQL("DELETE FROM book_sources WHERE id=? AND (modified IS NOT ? OR size IS NOT ?)", arrayOf(id,modified,size))
    }
}
