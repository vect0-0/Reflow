package cn.yuegou.app

import cn.yuegou.storage.Book
import cn.yuegou.storage.BookFormat
import cn.yuegou.storage.PersonalNote
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException

class NotesTest {
    private val fresh = PersonalNote("paper",7,1,quote = "同文",start = 10,end = 12)

    @Test fun emptyDraftIsIgnoredAndExistingNoteCannotBeSilentlyErased() = runBlocking {
        val empty = NoteDraft(fresh,this) { fail("wrote empty draft"); it }
        empty.change("  ")
        empty.finish()
        assertTrue(empty.done)
        val original = fresh.copy(body = "原笔记",version = 3)
        val edit = NoteDraft(original,this) { fail("erased note"); it }
        edit.change("")
        edit.finish()
        assertFalse(edit.done)
        assertNotNull(edit.failure)
        edit.discard()
        assertTrue(edit.done)
        assertEquals(original,edit.saved)
    }

    @Test fun failedWriteCanRetrySameIdentity() = runBlocking {
        val attempts = mutableListOf<PersonalNote>()
        val draft = NoteDraft(fresh,this) {
            attempts.add(it)
            if (attempts.size == 1) throw IOException("full")
            it.copy(version = it.version + 1)
        }
        draft.change("thought")
        draft.finish()
        yield()
        assertEquals(0L,draft.saved.version)
        assertEquals("thought",draft.text)
        assertFalse(draft.done)
        assertNotNull(draft.failure)
        draft.finish()
        yield()
        assertEquals(1L,draft.saved.version)
        assertTrue(draft.done)
        assertEquals(attempts.first(),attempts.last())
    }

    @Test fun leavingDuringAutoSaveWaitsForLastInputInOrder() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val allowCommit = CompletableDeferred<Unit>()
        val attempts = mutableListOf<PersonalNote>()
        val draft = NoteDraft(fresh,this) {
            attempts.add(it)
            started.complete(Unit)
            allowCommit.await()
            it.copy(version = it.version + 1)
        }
        draft.change("draft")
        started.await()
        draft.change("final")
        draft.finish()
        assertFalse(draft.done)
        assertTrue(draft.writing)
        allowCommit.complete(Unit)
        yield()
        assertTrue(draft.done)
        assertEquals("final",draft.saved.body)
        assertEquals(listOf(0L,1L),attempts.map { it.version })
    }

    @Test fun exportDeduplicatesIdentityNotQuotesAndUsesOnlyAllowedData() {
        val paper = Book("paper","论文 https://example.org/title?token=key",1,10,url="https://example.org/?secret")
        val text = Book("text","文稿",1,1,format=BookFormat.TXT)
        val protected = Book("protected","机密",1,1,encrypted=true)
        val first = fresh.copy(version=1,body="第一条")
        val second = first.copy(id="second",body="第二条 ![image](https://example.org/image?token=key)")
        val preview = markdownNotes(listOf(first, first, second, first.copy(id="private",bookId=protected.id,body="机密"),
            first.copy(id="txt",bookId=text.id,page=1),fresh.copy(id="unsaved",body="草稿")),
            listOf(paper,text,protected))
        val output = ByteArrayOutputStream()
        writeMarkdown(output,preview)
        val actual = output.toString("UTF-8")
        assertEquals(3, preview.size)
        assertEquals("# 阅构个人笔记\n\n"+preview.joinToString(""),actual)
        assertTrue(actual.contains("PDF 第 7 页"))
        assertTrue(actual.contains("文稿 · 第 1 段"))
        assertTrue(actual.contains("> 同文"))
        assertTrue(actual.contains("第二条"))
        for (blocked in listOf("token","secret","机密","草稿","![image]")) assertFalse(actual.contains(blocked))
        assertThrows(IOException::class.java) {
            writeMarkdown(object : java.io.OutputStream() {
                override fun write(b: Int) { throw IOException("full") }
            },preview)
        }
    }
}
