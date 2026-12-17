package cn.yuegou.engine

import cn.yuegou.engine.PdfGestureTrace.Status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PdfGestureTraceTest {
    @Test fun onlyFullyDrawnStableFrameCanCommitAndElapsedIncludesFling() {
        val trace = PdfGestureTrace(1, 100, true)
        val moving = trace.beginFrame()
        trace.draw(12, 0, 250)
        trace.commit(12, moving, 260)
        assertNull(trace.drawNs)
        val partial = trace.beginFrame()
        trace.settle(13, 42, 300)
        trace.draw(13, 2, 310)
        trace.commit(13, partial, 320)
        assertNull(trace.commitNs)

        val ready = trace.beginFrame()
        trace.draw(13, 0, 340)
        trace.commit(13, partial, 350)
        trace.commit(14, ready, 360)
        assertNull(trace.commitNs)
        trace.commit(13, ready, 370)
        trace.cancel(380)
        assertEquals(Status.COMMITTED, trace.status)
        assertEquals(42, trace.page)
        assertEquals(13L, trace.viewport)
        assertEquals(2, trace.initialMissing)
        assertEquals(0, trace.missing)
        assertEquals(300L, trace.stableNs)
        assertEquals(240L, checkNotNull(trace.drawNs) - trace.upNs)
        assertEquals(270L, checkNotNull(trace.commitNs) - trace.upNs)
        assertEquals(trace.commitNs, trace.sealNs)
    }

    @Test fun programmaticRestoreCannotCompleteInFlightFlingOrPendingCommit() {
        for (flinging in listOf(true, false)) {
            val trace = PdfGestureTrace(2, 10, true)
            val frame = trace.beginFrame()
            if (flinging) trace.cancel(15) else {
                trace.settle(3, 7, 20)
                trace.draw(3, 0, 25)
            }
            trace.settle(4, 1, 30)
            trace.draw(4, 0, 35)
            trace.commit(4, frame, 40)
            trace.commit(3, frame, 45)
            assertEquals(Status.CANCELLED, trace.status)
            assertNull(trace.commitNs)
        }
    }

    @Test fun timeoutWinsOverLateFrameEvenIfTimerCallbackIsDelayed() {
        val trace = PdfGestureTrace(3, 10, true)
        val frame = trace.beginFrame()
        trace.settle(7, 30, 30)
        trace.draw(7, 0, 50)
        val deadline = trace.upNs + PdfGestureTrace.TIMEOUT_MS * 1_000_000
        trace.commit(7, frame, deadline)
        trace.cancel(deadline + 1)
        assertEquals(Status.TIMEOUT, trace.status)
        assertEquals(deadline, trace.sealNs)
        assertNull(trace.commitNs)
    }

    @Test fun missingTargetsAndUnsupportedCommitCannotBeReportedAsHdSubmission() {
        val trace = PdfGestureTrace(4, 10, false)
        trace.settle(8, 2, 20)
        trace.draw(8, null, 30)
        assertNull(trace.drawNs)
        trace.draw(8, 0, 40)
        assertEquals(Status.DRAW_ONLY, trace.status)
        assertEquals(40L, trace.drawNs)
        assertNull(trace.commitNs)
    }
}
