package cn.yuegou.storage

import java.io.*
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ShelfArchiveTest {
    @get:Rule val tmp = TemporaryFolder()
    private val original = ByteArray(140000) { (it%251).toByte() }
    private val id = MessageDigest.getInstance("SHA-256").digest(original).joinToString("") { "%02x".format(it) }
    private val book = ArchivedBook(id,"../中文文档.pdf",3,2,true,true,false,listOf(2),mapOf(1 to "章首"),listOf(ArchivedRect(3,"mark",0,listOf(0f,0f,.5f,.5f))))
    private fun archive(): ByteArray {
        val data = tmp.newFile(); data.writeBytes(original); val out = ByteArrayOutputStream(); ShelfArchive.write(out,listOf(book),{data},{})
        assertArrayEquals(original,data.readBytes()); return out.toByteArray()
    }
    @Test fun roundTripKeepsBytesAndReadingDataAndTreatsDisplayNameAsText() {
        val stage = tmp.newFolder(); assertEquals(listOf(book),ShelfArchive.read(archive().inputStream(),stage) {})
        assertArrayEquals(original, File(stage,"$id.pdf").readBytes()); assertEquals(listOf("$id.pdf"),stage.list()!!.toList())
    }
    @Test fun recordsOnlyRoundTripNeverReadsOrStagesOriginal() {
        val out = ByteArrayOutputStream()
        ShelfArchive.write(out,listOf(book),{ error("records-only writer opened original") },{},false)
        val stage = tmp.newFolder()
        assertEquals(listOf(book.copy(hasOriginal=false)),ShelfArchive.read(out.toByteArray().inputStream(),stage) {})
        assertTrue(stage.listFiles()!!.isEmpty())
        val bytes = out.toByteArray(); bytes[bytes.lastIndex] = bytes.last().inc()
        assertThrows(IllegalArgumentException::class.java) { ShelfArchive.read(bytes.inputStream(),stage) {} }
    }
    @Test fun incompleteCorruptOrExtendedArchivesNeverReachPublish() {
        val bytes = archive(); val changed=bytes.clone().also { it[it.lastIndex-33]=(it[it.lastIndex-33]+1).toByte() }
        val badName=bytes.clone().also {it[78]=(it[78]+1).toByte()}
        for(invalid in listOf(bytes.copyOf(60),bytes.copyOf(bytes.size-5),bytes+1.toByte(),changed,badName)) {
            val stage=tmp.newFolder(); var published=false
            try { ShelfArchive.read(invalid.inputStream(),stage) {}; published=true } catch (_:Exception) {}
            assertFalse(published)
        }
    }
    @Test fun cancellationDuringLargeFileAborts() {
        val bytes=archive(); var checks=0; val stage=tmp.newFolder()
        assertThrows(InterruptedIOException::class.java) { ShelfArchive.read(bytes.inputStream(),stage) { if(++checks==3) throw InterruptedIOException() } }
        assertTrue(File(stage,"$id.pdf").length() < original.size)
    }
    @Test fun cannotArchiveChangedLocalOriginal() {
        val f=tmp.newFile();f.writeBytes(byteArrayOf(1,2));assertThrows(IllegalArgumentException::class.java) { ShelfArchive.write(ByteArrayOutputStream(), listOf(book),{f},{}) }
    }
}
