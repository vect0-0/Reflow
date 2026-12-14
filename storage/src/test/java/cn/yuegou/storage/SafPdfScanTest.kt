package cn.yuegou.storage

import android.provider.DocumentsContract.Document
import java.io.IOException
import java.util.concurrent.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SafPdfScanTest {
    @Test fun findsCandidatesOnlyUnderTreeAndDeduplicatesProviderIds() {
        val first = entry("file-a", "Same.PDF", "application/octet-stream", size = 42)
        val second = entry("file-b", "Same.PDF", null)
        val noExtension = entry("mime", "Manual", "APPLICATION/PDF")
        val children = mapOf(
            "root" to listOf(dir("sub", "文档"), dir("empty", "空目录"), first, entry("txt", "text.txt", "text/plain")),
            "sub" to listOf(dir("root", "cycle"), second, noExtension, first, dir("deep", "子目录"),
                entry("virtual", "Virtual.pdf", "application/pdf", virtual = true)),
            "empty" to emptyList(),
            "deep" to listOf(entry("file-c", "Third.pdf", "application/pdf"),
                entry("md", "README.MD", null), entry("bin", "file.zip", null)),
            "outside" to listOf(entry("ungranted", "Outside.pdf", "application/pdf")),
        )
        val queried = mutableListOf<String>()
        val folders=mutableListOf<String>()
        val found = findPdfs("root", {}, { folders.add(it) }) { id -> queried.add(id); children.getValue(id).asSequence() }
        assertEquals(listOf("root", "sub", "empty", "deep"), queried)
        assertEquals(listOf("file-a", "txt", "file-b", "mime", "file-c", "md"), found.map { it.entry.documentId })
        assertEquals(listOf("", "", "文档", "文档", "文档/子目录", "文档/子目录"), found.map { it.folder })
        assertEquals(listOf("文档","空目录","文档/子目录"),folders)
        assertEquals(42L, found.first().entry.size)
    }

    @Test fun providerFailureAndCancellationDoNotReturnPartialResults() {
        val attempt: ((() -> Unit) -> List<FoundPdf>) = { checkActive ->
            findPdfs("root", checkActive) { id ->
                if (id == "root") sequenceOf(entry("a", "A.pdf", null), dir("bad", "Broken"))
                else throw IOException("provider disconnected")
            }
        }
        assertThrows(IOException::class.java) { attempt {} }
        var checks = 0
        assertThrows(CancellationException::class.java) { attempt { if (++checks == 4) throw CancellationException() } }
    }

    private fun dir(id: String, name: String) = entry(id, name, Document.MIME_TYPE_DIR)
    private fun entry(id: String, name: String, mime: String?, size: Long? = null, virtual: Boolean = false) =
        SafEntry(id, name, mime, size, null, virtual)
}
