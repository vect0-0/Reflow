package cn.yuegou.storage

import java.io.File
import java.security.DigestOutputStream
import java.security.MessageDigest

/** Optional host probe: pass the A00 directory; never substitute this for Android frame timing. */
object TextIndexProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        val dir = File(args.single())
        for (fileName in listOf("record.txt","readme.md","long.txt")) {
            val file = File(dir,fileName)
            val digest = MessageDigest.getInstance("SHA-256")
            val sink = DigestOutputStream(java.io.OutputStream.nullOutputStream(),digest)
            file.inputStream().use { it.copyTo(sink) }
            val bytes = digest.digest()
            val key = bytes.joinToString("") { "%02x".format(it) }
            repeat(6) { pass ->
                val start = System.nanoTime()
                TextIndex.open(file,"UTF-8",File(dir,"probe"),key,fileName.endsWith(".md")).use { index ->
                    val last = index[index.size]
                    val elapsed = (System.nanoTime()-start) / 1_000_000.0
                    if (pass == 0) {
                        for (p in 1..index.size) {
                            val block = index[p]
                            sink.write(block.text.toByteArray())
                            if (!block.continues && p != index.size) {
                                if (fileName == "record.txt") sink.write(13)
                                sink.write(10)
                            }
                        }
                        check(bytes.contentEquals(digest.digest())) { "$fileName 完整性校验不符" }
                    }
                    println("$fileName $pass bytes=${file.length()} blocks=${index.size} last=${last.byteOffset} sha256=$key openLastMs=$elapsed")
                }
            }
        }
    }
}
