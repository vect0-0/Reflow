package cn.yuegou.storage

internal class StoredTextAnnotation(val id: String,val page: Int,val start: Int,val end: Int,val quote: String,val boxes: ByteArray,val body: String?,val created: Long,val updated: Long,val color: Int? = null,
    val kind: String = if (body == null) "highlight" else "discussion", val author: String? = null, val parentId: String? = null) {
    fun validate(pages: Int) {
        require(id.isNotBlank() && id.toByteArray().size <= 1024 && page in 1..pages)
        require(start >= 0 && (end > start && quote.isNotEmpty() || start == 0 && end == 0))
        require(quote.toByteArray().size <= 1048576 && (body == null || body.isNotBlank() && body.toByteArray().size <= 1048576))
        require(author == null || author.toByteArray().size <= 4096)
        require(kind in setOf("highlight", "discussion", "note", "reply"))
        require((kind == "highlight") == (body == null))
        require((kind == "reply") == (parentId != null) && parentId != id && parentId?.isBlank() != true)
        require((boxes.isNotEmpty() || kind == "reply") && boxes.size <= 8192*16 && boxes.size % 16 == 0)
        val b = java.nio.ByteBuffer.wrap(boxes)
        while(b.hasRemaining()) {
            val l=b.float; val t=b.float; val r=b.float; val bottom=b.float
            require(l>=0 && t>=0 && r<=1 && bottom<=1 && l<r && t<bottom)
        }
    }
}
