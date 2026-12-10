package cn.yuegou.engine

import android.media.ExifInterface
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Camera JPEGs use a TIFF orientation entry in APP1. Some Android 8 builds ignore that
 * entry in otherwise readable files. Only read the bounded APP1 payload, never image pixels. */
object PhotoOrientation {
    fun read(file: File): Int {
        val jpeg = try { RandomAccessFile(file, "r").use(::jpegOrientation) } catch (_: IOException) { null }
        if (jpeg != null) return jpeg
        return try { ExifInterface(file.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1).takeIf { it in 1..8 } ?: 1 }
        catch (_: IOException) { 1 }
    }

    private fun jpegOrientation(input: RandomAccessFile): Int? {
        if (input.length() < 4 || input.readUnsignedShort() != 0xffd8) return null
        while (input.filePointer < input.length()) {
            if (input.read() != 0xff) return null
            var marker = input.read()
            while (marker == 0xff) marker = input.read()
            if (marker < 0 || marker == 0xda || marker == 0xd9) break
            if (marker == 1 || marker in 0xd0..0xd7) continue
            val size = input.readUnsignedShort() - 2
            if (size < 0 || size > input.length() - input.filePointer) break
            if (marker == 0xe1 && size >= 14) {
                val bytes = ByteArray(size); input.readFully(bytes)
                orientationInExif(bytes)?.let { return it }
            } else input.seek(input.filePointer + size)
        }
        return null
    }

    internal fun orientationInExif(bytes: ByteArray): Int? {
        if (bytes.size < 14 || !bytes.copyOfRange(0,6).contentEquals(byteArrayOf(69,120,105,102,0,0))) return null
        val tiff = ByteBuffer.wrap(bytes,6,bytes.size-6).slice()
        val order = when(tiff.getShort(0).toInt()) { 0x4949 -> ByteOrder.LITTLE_ENDIAN; 0x4d4d -> ByteOrder.BIG_ENDIAN; else -> return null }
        tiff.order(order)
        if(tiff.getShort(2).toInt()!=42) return null
        val start=tiff.getInt(4)
        if(start !in 8..tiff.limit()-2) return null
        val count=tiff.getShort(start).toInt() and 0xffff
        if(count > (tiff.limit()-start-2)/12) return null
        repeat(count) { i ->
            val pos=start+2+i*12
            if(tiff.getShort(pos).toInt()==0x112 && tiff.getShort(pos+2).toInt()==3 && tiff.getInt(pos+4)==1)
                return tiff.getShort(pos+8).toInt().takeIf { it in 1..8 }
        }
        return null
    }
}
