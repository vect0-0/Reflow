package cn.yuegou.storage

import java.io.*
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest

internal data class ArchivedRect(val page: Int, val mark: String, val seq: Int, val box: List<Float>)
internal data class ArchivedBook(val id: String, val name: String, val pages: Int, val page: Int,
    val encrypted: Boolean, val favorite: Boolean, val hidden: Boolean, val bookmarks: List<Int>, val notes: Map<Int,String>, val rects: List<ArchivedRect>, val hasOriginal: Boolean = true,
    val annotations: List<ArchivedAnnotation> = emptyList(), val openedAt: Long? = null, val extended: Boolean = false)

internal class ArchivedAnnotation(val id: String,val page: Int,val start: Int,val end: Int,val quote: String,val boxes: ByteArray,val body: String?,val created: Long,val updated: Long,val color: Int? = null) {
    fun validate(pages: Int) {
        require(id.isNotBlank() && id.toByteArray().size <= 128 && page in 1..pages && start >= 0 && end > start && quote.isNotEmpty())
        require(quote.toByteArray().size <= 1048576 && (body == null || body.isNotBlank() && body.toByteArray().size <= 1048576))
        require(boxes.size in 16..8192*16 && boxes.size % 16 == 0)
        val b = java.nio.ByteBuffer.wrap(boxes)
        while(b.hasRemaining()) {
            val l=b.float; val t=b.float; val r=b.float; val bottom=b.float
            require(l>=0 && t>=0 && r<=1 && bottom<=1 && l<r && t<bottom)
        }
    }
}

/** Versioned, length-framed stream. Names are metadata only, never paths. The trailer also protects metadata. */
internal object ShelfArchive {
    private const val COLOR_FULL = 0x52464234
    private const val COLOR_RECORDS = 0x52465234
    private const val EXT_FULL = 0x52464233
    private const val EXT_RECORDS = 0x52465233
    private const val RECORDS_MAGIC = 0x52465232
    private const val MAGIC = 0x52464231
    private const val MAX_BOOKS = 10000
    private const val MAX_ROWS = 100000
    private const val MAX_BYTES = 32L * 1024 * 1024 * 1024
    private val ids = Regex("[0-9a-f]{64}")
    private fun digest() = MessageDigest.getInstance("SHA-256")
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
    private fun DataInputStream.count(max: Int) = readInt().also { require(it in 0..max) { "无效的备份记录数" } }
    // Bound aggregate metadata as well as individual strings before allocating from an untrusted stream.
    private class Budget {
        var left = 16 * 1024 * 1024
        fun take(n: Int) { require(n in 0..left) { "备份元数据超过 16 MiB 上限" }; left -= n }
    }
    private fun DataInputStream.text(max: Int, budget: Budget): String { val n = count(max); budget.take(n); return ByteArray(n).also { readFully(it) }.toString(Charsets.UTF_8) }
    private fun DataOutputStream.text(value: String, max: Int) { val b = value.toByteArray(); require(b.size <= max); writeInt(b.size); write(b) }
    private fun transfer(input: InputStream, output: OutputStream, size: Long, check: () -> Unit): String {
        val hash = digest(); val buf = ByteArray(65536); var left = size
        while (left > 0) { check(); val n = input.read(buf,0,minOf(left,buf.size.toLong()).toInt()); if(n <= 0) throw EOFException("备份文件不完整"); output.write(buf,0,n); hash.update(buf,0,n); left -= n }
        return hash.digest().hex()
    }
    fun write(out: OutputStream, books: List<ArchivedBook>, file: (String)->File, check: ()->Unit, includeOriginals: Boolean = true) {
        val budget = Budget(); require(books.size <= MAX_BOOKS); val hash = digest(); val stream = DigestOutputStream(out,hash); val d = DataOutputStream(stream)
        val extended = books.any { it.extended || it.annotations.isNotEmpty() || it.openedAt != null }
        val colored = books.any { b -> b.annotations.any { it.color != null } }
        d.writeInt(if (colored) { if(includeOriginals) COLOR_FULL else COLOR_RECORDS } else if (extended) { if(includeOriginals) EXT_FULL else EXT_RECORDS } else if (includeOriginals) MAGIC else RECORDS_MAGIC); d.writeInt(books.size); var total = 0L
        for (b in books) {
            check(); require(ids.matches(b.id)); budget.take(256 + b.name.toByteArray().size); budget.take(b.bookmarks.size*16); budget.take(b.notes.size*64); budget.take(b.rects.size*160); b.notes.values.forEach { budget.take(it.toByteArray().size) }; b.rects.forEach { budget.take(it.mark.toByteArray().size) }; d.writeUTF(b.id); d.text(b.name,65536); d.writeInt(b.pages); d.writeInt(b.page); d.writeBoolean(b.encrypted); d.writeBoolean(b.favorite); d.writeBoolean(b.hidden)
            require(maxOf(b.bookmarks.size,b.notes.size,b.rects.size) <= MAX_ROWS)
            d.writeInt(b.bookmarks.size); b.bookmarks.forEach(d::writeInt); d.writeInt(b.notes.size); b.notes.forEach { (p,s) -> d.writeInt(p); d.text(s,1048576) }
            d.writeInt(b.rects.size); b.rects.forEach { d.writeInt(it.page); d.text(it.mark,128); d.writeInt(it.seq); it.box.forEach(d::writeFloat) }
            if (extended) {
                d.writeLong(b.openedAt ?: -1); require(b.annotations.size <= MAX_ROWS); budget.take(b.annotations.size*160)
                d.writeInt(b.annotations.size)
                for (a in b.annotations) {
                    check(); a.validate(b.pages); budget.take(a.id.toByteArray().size + a.quote.toByteArray().size + a.boxes.size + (a.body?.toByteArray()?.size ?: 0))
                    d.text(a.id,128); d.writeInt(a.page); d.writeInt(a.start); d.writeInt(a.end); d.text(a.quote,1048576)
                    d.writeInt(a.boxes.size); d.write(a.boxes); d.writeBoolean(a.body != null); a.body?.let { d.text(it,1048576) }
                    d.writeLong(a.created); d.writeLong(a.updated)
                    if (colored) { d.writeBoolean(a.color != null); a.color?.let(d::writeInt) }
                }
            }
            if (!includeOriginals) continue
            val f = file(b.id); val len = f.length(); require(len in 1..MAX_BYTES-total); total += len; d.writeLong(len)
            require(f.inputStream().use { transfer(it,d,len,check) } == b.id) { "本地原件摘要不匹配" }
        }
        stream.on(false); d.write(hash.digest()); d.flush()
    }
    /** Returns only after checking every file and the trailer. Caller owns a fresh staging directory. */
    fun read(input: InputStream, stage: File, check: ()->Unit): List<ArchivedBook> {
        val hash = digest(); val stream = DigestInputStream(input,hash); val d = DataInputStream(stream)
        val magic = d.readInt(); val colored = magic == COLOR_FULL || magic == COLOR_RECORDS
        val extended = colored || magic == EXT_FULL || magic == EXT_RECORDS
        val full = when (magic) { MAGIC, EXT_FULL, COLOR_FULL -> true; RECORDS_MAGIC, EXT_RECORDS, COLOR_RECORDS -> false; else -> throw IOException("不是支持的阅构备份") }; val seen = HashSet<String>(); var total = 0L
        val budget = Budget()
        fun text(max: Int) = d.text(max,budget)
        fun rows(bytesPerRow: Int) = d.count(MAX_ROWS).also { budget.take(it * bytesPerRow) }
        val books = buildList { repeat(d.count(MAX_BOOKS)) { budget.take(256)
            check(); val id = d.readUTF(); require(ids.matches(id) && seen.add(id)); val name = text(65536); require(name.isNotBlank()); val pages = d.readInt(); require(pages > 0)
            fun page() = d.readInt().also { require(it in 1..pages) }
            val pos = page(); val encrypted = d.readBoolean(); val favorite = d.readBoolean(); val hidden = d.readBoolean()
            val marks = List(rows(16)) { page() }; val notes = buildMap { repeat(rows(64)) { put(page(),text(1048576)) } }
            val rects = List(rows(160)) { val p = page(); val mark = text(128); val seq = d.count(8191); val box = List(4) { d.readFloat() }; require(box.all { it in 0f..1f } && box[0]<box[2] && box[1]<box[3]); ArchivedRect(p,mark,seq,box) }
            val openedAt = if(extended) d.readLong().takeUnless { it == -1L } else null
            val annotations = if(extended) List(rows(160)) {
                check(); val aid=text(128); val p=page(); val start=d.readInt(); val end=d.readInt(); val quote=text(1048576)
                val n=d.count(8192*16); budget.take(n); val boxes=ByteArray(n).also(d::readFully)
                ArchivedAnnotation(aid,p,start,end,quote,boxes,if(d.readBoolean()) text(1048576) else null,d.readLong(),d.readLong(),if (colored && d.readBoolean()) d.readInt() else null).also { it.validate(pages) }
            } else emptyList()
            if (full) {
                val len = d.readLong(); require(len in 1..MAX_BYTES-total); total += len
                val actual = File(stage,"$id.pdf").outputStream().use { out -> transfer(d,out,len,check).also { out.fd.sync() } }; require(actual == id) { "原件摘要校验失败" }
            }
            add(ArchivedBook(id,name,pages,pos,encrypted,favorite,hidden,marks,notes,rects,hasOriginal=full,annotations=annotations,openedAt=openedAt,extended=extended))
        } }; stream.on(false); val expected = ByteArray(32); d.readFully(expected); require(expected.contentEquals(hash.digest()) && d.read() == -1) { "备份完整性校验失败" }; return books
    }
}
