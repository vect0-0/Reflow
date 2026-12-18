package cn.yuegou.engine

/** One-based navigation state for a single reader session; ordinary scrolling does not use it. */
class PdfPageNavigation {
    var returnPage: Int? = null
        private set

    /** Records the departure page and returns the destination, or null for an invalid/no-op jump. */
    fun jump(currentPage: Int, targetPage: Int, pageCount: Int): Int? {
        if (currentPage !in 1..pageCount || targetPage !in 1..pageCount || currentPage == targetPage) {
            return null
        }
        returnPage = currentPage
        return targetPage
    }

    /** Consumes the return point without creating another one. */
    fun takeReturnPage(): Int? = returnPage.also { clear() }

    /**
     * Rewrites the return point after page editing. [mapping] maps each new page number
     * (index == new page - 1) to its old page number, or null when that slot has no old page.
     * A return point whose page was removed is dropped.
     */
    fun remapReturnPage(mapping: List<Int?>) {
        returnPage = returnPage?.let { old ->
            mapping.indexOfFirst { it == old }.takeIf { it >= 0 }?.plus(1)
        }
    }

    fun clear() { returnPage = null }
}
