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
    @Test fun preUpgradeRecordsManifestCanStillBeRead() {
        // Frozen v2 wire layout; do not generate the fixture through the current writer.
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).apply {
            writeInt(0x52465232); writeInt(1); writeUTF(id); val name="old.pdf".toByteArray(); writeInt(name.size); write(name)
            writeInt(9); writeInt(3); writeBoolean(false); writeBoolean(true); writeBoolean(false)
            writeInt(1); writeInt(5); writeInt(1); writeInt(3); writeInt(4); writeBytes("note"); writeInt(0); flush()
        }
        val payload=bytes.toByteArray(); val archive=payload+MessageDigest.getInstance("SHA-256").digest(payload)
        val restored=ShelfArchive.read(archive.inputStream(),tmp.newFolder()) {}.single()
        assertEquals(3,restored.page); assertEquals(listOf(5),restored.bookmarks); assertEquals("note",restored.notes[3])
        assertFalse(restored.extended); assertTrue(restored.annotations.isEmpty()); assertNull(restored.openedAt)
    }

    @Test fun annotationColorsRoundTripWithoutChangingUncoloredArchiveFormat() {
        val pdf = tmp.newFile().apply { writeBytes(original) }
        val boxes = java.nio.ByteBuffer.allocate(16).apply { putFloat(0f); putFloat(0f); putFloat(.5f); putFloat(1f) }.array()
        for (full in listOf(false,true)) for (colors in listOf(listOf(null),listOf(null,0,0x80402010.toInt(),Int.MAX_VALUE))) {
            val items = colors.mapIndexed { i, color -> ArchivedAnnotation("a$i",1,i,i+1,"x",boxes,null,3,4,color) }
            val bytes = ByteArrayOutputStream().also { ShelfArchive.write(it,listOf(book.copy(annotations=items)),{pdf},{},full) }.toByteArray()
            val magic = if(colors.size==1) { if(full) 0x52464233 else 0x52465233 } else { if(full) 0x52464234 else 0x52465234 }
            assertEquals(magic,DataInputStream(bytes.inputStream()).readInt())
            val stage = tmp.newFolder(); val restored = ShelfArchive.read(bytes.inputStream(),stage) {}.single()
            assertEquals(colors,restored.annotations.map { it.color }); assertEquals(items.map { it.id },restored.annotations.map { it.id })
            if(full) assertArrayEquals(original,File(stage,"$id.pdf").readBytes()) else assertTrue(stage.listFiles()!!.isEmpty())
        }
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
