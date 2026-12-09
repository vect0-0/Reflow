package cn.yuegou.storage

import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LibraryBackupTest {
    @Test fun truncatedRestoreDoesNotTouchExistingLibraryAndValidRestoreMerges() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val lib = Library(ctx); val backups = LibraryBackup(ctx); val marks=ReadingMarks(ctx); val highlights=HighlightStore(ctx)
        val tmp = Files.createTempDirectory(ctx.cacheDir.toPath(),"backup-test").toFile(); val created = mutableListOf<String>()
        fun pdf(name:String, color:Int): File = File(tmp,name).also { f -> val d=PdfDocument(); try {
            repeat(2) { val p=d.startPage(PdfDocument.PageInfo.Builder(40,40,it+1).create()); p.canvas.drawColor(color); d.finishPage(p) }; f.outputStream().use(d::writeTo)
        } finally { d.close() } }
        try {
            val src=pdf("archive.pdf",android.graphics.Color.BLUE); val a=lib.importPdf(Uri.fromFile(src)); created+=a.id
            lib.progress(a.id,2); marks.setBookmark(a.id,1,true); marks.setNote(a.id,2,"备份便签"); highlights.add(a.id,1,listOf(RectF(.1f,.2f,.3f,.4f)))
            val annotations=AnnotationStore(ctx); val annotation=annotations.add(a.id,2,0,2,"正文",listOf(RectF(.1f,.2f,.3f,.4f)),"正文批注",0x80402010.toInt())
            val output=File(tmp,"shelf.rfb"); backups.write(Uri.fromFile(output)); lib.remove(a.id)
            val old=lib.importPdf(Uri.fromFile(pdf("old.pdf",android.graphics.Color.RED))); created+=old.id
            marks.setNote(old.id,1,"保持原样"); val before=lib.list(); val original=lib.file(old.id).readBytes()
            val truncated=File(tmp,"broken.rfb").also { it.writeBytes(output.readBytes().dropLast(12).toByteArray()) }
            var failed=false; try { backups.restore(Uri.fromFile(truncated)) } catch(_:Exception) { failed=true }
            assertTrue(failed); assertEquals(before,lib.list()); assertArrayEquals(original,lib.file(old.id).readBytes()); assertEquals("保持原样",marks.notes(old.id).single().text)
            assertEquals(1,backups.restore(Uri.fromFile(output))); assertArrayEquals(src.readBytes(),lib.file(a.id).readBytes()); assertEquals(2,lib.list().single { it.id==a.id }.page)
            assertEquals(listOf(1),marks.bookmarks(a.id)); assertEquals("备份便签",marks.notes(a.id).single().text); assertEquals(listOf(RectF(.1f,.2f,.3f,.4f)),highlights.page(a.id,1))
            assertEquals(annotation,annotations.page(a.id,2).single().id); assertEquals("正文批注",annotations.page(a.id,2).single().body); assertEquals(0x80402010.toInt(),annotations.page(a.id,2).single().color)
            marks.setNote(a.id,2,"更新后"); assertEquals(0,backups.restore(Uri.fromFile(output))); assertEquals("更新后",marks.notes(a.id).single().text)

            val records = Uri.fromFile(File(tmp,"records.rfb")); backups.write(records,includeOriginals=false)
            annotations.edit(a.id,annotation,"修改"); annotations.setColor(a.id,annotation,0); lib.remove(old.id); marks.setNote(a.id,2,"本机便签"); marks.setBookmark(a.id,1,false); lib.progress(a.id,1)
            val db = LibraryCatalog.get(ctx).writableDatabase
            // Fail after deleting local rows, not just before the transaction during decoding.
            db.execSQL("CREATE TRIGGER fail_restore BEFORE INSERT ON page_notes WHEN NEW.book_id='${a.id}' BEGIN SELECT RAISE(ABORT,'injected failure'); END")
            try {
                var rejected=false; try { backups.restoreDetailed(records) } catch (_:android.database.sqlite.SQLiteException) { rejected=true }
                assertTrue(rejected); assertEquals("本机便签",marks.notes(a.id).single().text); assertTrue(marks.bookmarks(a.id).isEmpty()); assertEquals(1,lib.list().single { it.id==a.id }.page)
                assertArrayEquals(src.readBytes(),lib.file(a.id).readBytes())
            } finally { db.execSQL("DROP TRIGGER fail_restore") }
            // Same display name is not identity: another PDF must not receive old's annotations.
            val namesake = lib.importPdf(Uri.fromFile(pdf("old.pdf",android.graphics.Color.GREEN))); created += namesake.id
            assertNotEquals(old.id,namesake.id); marks.setNote(namesake.id,1,"不同原件")
            val restored = backups.restoreDetailed(records)
            assertEquals("正文批注",annotations.page(a.id,2).single().body); assertEquals(0x80402010.toInt(),annotations.page(a.id,2).single().color)
            assertEquals("不同原件",marks.notes(namesake.id).single().text)
            assertEquals(0,restored.added); assertTrue(restored.matched >= 1); assertTrue(old.name in restored.missing)
            assertFalse(lib.file(old.id).exists()); assertFalse(lib.list().any { it.id==old.id }); assertEquals("更新后",marks.notes(a.id).single().text)
            assertEquals(2,lib.list().single { it.id==a.id }.page); assertEquals(listOf(1),marks.bookmarks(a.id)); assertArrayEquals(src.readBytes(),lib.file(a.id).readBytes())
        } finally { created.forEach(lib::remove); tmp.deleteRecursively() }
        Unit
    }
}
