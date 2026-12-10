package cn.yuegou.engine

import com.tom_roush.pdfbox.cos.*
import com.tom_roush.pdfbox.pdmodel.PDPage
import java.util.Calendar
import java.util.TimeZone

internal fun COSDictionary.lockedMark() = getInt("F", 0) and (64 or 128 or 512) != 0

// A full PDFBox save renumbers objects. Keep the imported ID for a locked annotation on its
// page, by reference, without modifying any keys in the protected annotation dictionary.
private const val LOCKED_IDS = "ReflowLockedMarkIDs"
internal fun PDPage.lockedMarkIds(): Map<COSDictionary,String> {
    val pins = cosObject.getDictionaryObject(LOCKED_IDS) as? COSArray ?: return emptyMap()
    return buildMap {
        for (i in 0 until pins.size()) {
            val pin = pins.getObject(i) as? COSDictionary ?: continue
            val annotation = pin.getCOSDictionary(COSName.ANNOT) ?: continue
            pin.getString("ID")?.takeUnless { it.isBlank() }?.let { put(annotation,it) }
        }
    }
}
internal fun PDPage.pinLockedMark(dict: COSDictionary, id: String) {
    val pins = cosObject.getDictionaryObject(LOCKED_IDS) as? COSArray ?: COSArray().also { cosObject.setItem(LOCKED_IDS,it) }
    for (i in 0 until pins.size()) {
        val pin = pins.getObject(i) as? COSDictionary ?: continue
        if (pin.getDictionaryObject(COSName.ANNOT) === dict) { pin.setString("ID",id); return }
    }
    pins.add(COSDictionary().apply { setItem(COSName.ANNOT,dict); setString("ID",id) })
}
internal fun PDPage.removePinnedMarks(removed: Set<COSDictionary>) {
    val pins = cosObject.getDictionaryObject(LOCKED_IDS) as? COSArray ?: return
    for (i in pins.size()-1 downTo 0) if ((pins.getObject(i) as? COSDictionary)?.getDictionaryObject(COSName.ANNOT) in removed) pins.remove(i)
    if (pins.size() == 0) cosObject.removeItem(COSName.getPDFName(LOCKED_IDS))
}

internal fun COSDictionary.markCreationTime(): Long? {
    val seconds = getDate("CreationDate")?.timeInMillis ?: return null
    val millis = getInt("ReflowDateMillis",0).takeIf { it in 0..999 } ?: 0
    return seconds + millis
}
internal fun COSDictionary.setMarkCreationTime(value: Long?) {
    setDate("CreationDate",value?.let { Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = it } })
    val fraction = value?.let { Math.floorMod(it, 1000L).toInt() } ?: 0
    if (fraction == 0) removeItem(COSName.getPDFName("ReflowDateMillis")) else setInt("ReflowDateMillis",fraction)
}
internal fun COSDictionary.setUnicode(key: String, value: String?) {
    if (value == null) removeItem(COSName.getPDFName(key))
    else setItem(key, COSString(byteArrayOf(0xfe.toByte(),0xff.toByte()) + value.toByteArray(Charsets.UTF_16BE)))
}
