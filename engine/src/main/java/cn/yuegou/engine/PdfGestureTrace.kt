package cn.yuegou.engine

/** A single opt-in ACTION_UP. All events and reads are on the view's UI thread. */
class PdfGestureTrace internal constructor(
    val id: Long, val upNs: Long, internal val canCommit: Boolean
) {
    enum class Status { PENDING, COMMITTED, DRAW_ONLY, CANCELLED, TIMEOUT }

    var status = Status.PENDING
        private set
    var stableNs: Long? = null
        private set
    var page: Int? = null
        private set
    var viewport: Long? = null
        private set
    var initialMissing: Int? = null
        private set
    var missing: Int? = null
        private set
    var drawNs: Long? = null
        private set
    var commitNs: Long? = null
        private set
    var sealNs: Long? = null
        private set

    private var frame = 0L
    private var coveredFrame: Long? = null

    internal fun beginFrame() = ++frame

    internal fun settle(version: Long, firstPage: Int, now: Long) {
        if (expire(now)) return
        if (viewport != null) {
            if (viewport != version) cancel(now)
            return
        }
        viewport = version
        page = firstPage
        stableNs = now
    }

    internal fun draw(version: Long, missingTiles: Int?, now: Long) {
        if (viewport != version || expire(now)) return
        if (initialMissing == null) initialMissing = missingTiles
        missing = missingTiles
        if (missingTiles != 0) {
            coveredFrame = null
            drawNs = null
        } else if (coveredFrame == null) {
            drawNs = now
            if (!canCommit) seal(Status.DRAW_ONLY, now)
            else if (frame != 0L) coveredFrame = frame
        }
    }

    internal fun commit(version: Long, frameId: Long, now: Long) {
        if (expire(now) || viewport != version || coveredFrame != frameId) return
        commitNs = now
        seal(Status.COMMITTED, now)
    }

    internal fun cancel(now: Long) {
        if (!expire(now)) seal(Status.CANCELLED, now)
    }

    internal fun expire(now: Long): Boolean {
        if (sealNs == null && now - upNs >= TIMEOUT_MS * 1_000_000L) seal(Status.TIMEOUT, now)
        return sealNs != null
    }

    private fun seal(result: Status, now: Long) {
        status = result
        sealNs = now
    }

    internal companion object {
        const val TIMEOUT_MS = 10_000L
    }
}
