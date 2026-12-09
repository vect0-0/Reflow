package cn.yuegou.storage

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.IOException

internal data class SafEntry(
    val documentId: String,
    val name: String,
    val mime: String?,
    val size: Long?,
    val modified: Long?,
    val virtual: Boolean = false,
)

internal data class FoundPdf(val entry: SafEntry, val folder: String)

/** 只遍历授权根的子文档；同一文档 ID 可能重复出现，也可能形成环。 */
internal fun findPdfs(rootId: String, checkActive: () -> Unit, onFolder: (String) -> Unit = {}, children: (String) -> Sequence<SafEntry>): List<FoundPdf> {
    val pending = ArrayDeque<Pair<String, String>>().apply { add(rootId to "") }
    val visited = mutableSetOf(rootId)
    val result = mutableListOf<FoundPdf>()
    while (pending.isNotEmpty()) {
        checkActive()
        val (id, folder) = pending.removeFirst()
        for (entry in children(id)) {
            checkActive()
            if (!visited.add(entry.documentId)) continue
            if (entry.mime == Document.MIME_TYPE_DIR) {
                val path = if (folder.isEmpty()) entry.name else "$folder/${entry.name}"
                onFolder(path)
                pending.addLast(entry.documentId to path)
            } else if (!entry.virtual && (entry.mime.equals("application/pdf", ignoreCase = true) || entry.name.endsWith(".pdf", ignoreCase = true))) {
                result += FoundPdf(entry, folder)
            }
        }
    }
    return result
}

internal class SafPdfScan(private val resolver: ContentResolver) {
    fun rootName(tree: Uri): String {
        val id = DocumentsContract.getTreeDocumentId(tree)
        val doc = DocumentsContract.buildDocumentUriUsingTree(tree, id)
        return resolver.query(doc, arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE), null, null, null)
            ?.use { row ->
                if (!row.moveToFirst() || row.getString(1) != Document.MIME_TYPE_DIR) throw IOException("授权目录不可用")
                row.getString(0)?.takeIf { it.isNotBlank() } ?: id
            } ?: throw IOException("无法读取授权目录")
    }

    fun scan(tree: Uri, onFolder: (String) -> Unit, checkActive: () -> Unit): List<FoundPdf> =
        findPdfs(DocumentsContract.getTreeDocumentId(tree), checkActive, onFolder) { id -> children(tree, id, checkActive).asSequence() }

    private fun children(tree: Uri, id: String, checkActive: () -> Unit): List<SafEntry> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
        return resolver.query(uri, columns, null, null, null)?.use { rows ->
            val idIndex = rows.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID)
            val name = rows.getColumnIndex(Document.COLUMN_DISPLAY_NAME)
            val mime = rows.getColumnIndex(Document.COLUMN_MIME_TYPE)
            val size = rows.getColumnIndex(Document.COLUMN_SIZE)
            val modified = rows.getColumnIndex(Document.COLUMN_LAST_MODIFIED)
            val flags = rows.getColumnIndex(Document.COLUMN_FLAGS)
            buildList {
                if (rows.extras.getBoolean(DocumentsContract.EXTRA_LOADING)) throw IOException("来源仍在加载，请稍后刷新")
                while (rows.moveToNext()) {
                    checkActive()
                    val childId = rows.getString(idIndex)?.takeIf { it.isNotEmpty() } ?: continue
                    add(SafEntry(
                        childId, (if (name < 0) null else rows.getString(name))?.takeIf { it.isNotBlank() } ?: childId,
                        if (mime < 0) null else rows.getString(mime),
                        if (size < 0 || rows.isNull(size)) null else rows.getLong(size).takeIf { it >= 0 },
                        if (modified < 0 || rows.isNull(modified)) null else rows.getLong(modified).takeIf { it > 0 },
                        flags >= 0 && rows.getInt(flags) and Document.FLAG_VIRTUAL_DOCUMENT != 0,
                    ))
                }
            }
        } ?: throw IOException("无法读取授权目录")
    }

    private companion object {
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS)
    }
}
