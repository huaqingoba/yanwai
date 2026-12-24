package dev.jev.wechatmood.hook

import org.junit.Assert.*
import org.junit.Test

class AnalysisCardRefreshStateTest {
    private fun visible(interval: Long = AnalysisCardBackdrop.CAPTURE_THROTTLE_MS) =
        AnalysisCardRefreshState(interval).also { it.updateVisibility(true, true, true) }

    @Test fun continuousScrollDefersCaptureUntilOneHundredFortyMillisecondsAfterTheLastEvent() {
        val state = visible()
        assertTrue(state.complete(requireNotNull(state.begin(0))))
        for (now in 16L..1_008L step 16) {
            state.requestScrollFrame(now)
            assertEquals(140L, state.delay(now))
            assertNull(state.begin(now + 1))
        }
        assertEquals(140L, state.delay(1_008))
        assertTrue(state.complete(requireNotNull(state.begin(1_148))))
        assertNull("the last event at 992ms was included in the final 1000ms frame", state.delay(60_000))
    }

    @Test fun lastScrollSchedulesOneTrailingFrameAfterTheIdleWindow() {
        val state = visible()
        assertTrue(state.complete(requireNotNull(state.begin(1_000))))
        for (now in 1_016L..1_096L step 16) {
            state.requestScrollFrame(now)
            assertEquals(140L, state.delay(now))
        }
        assertEquals(1L, state.delay(1_235))
        val final = requireNotNull(state.begin(1_236))
        assertTrue(state.complete(final))
        assertNull(state.begin(1_336))
        assertNull(state.delay(Long.MAX_VALUE))
    }

    @Test fun scrollDuringBlurPublishesTheUsefulFrameAndCoalescesOnlyOneFollowUp() {
        val state = visible()
        val first = requireNotNull(state.begin(0))
        for (now in 1L..350L) {
            state.requestScrollFrame(now)
            assertNull(state.begin(now))
            assertNull(state.delay(now))
        }
        assertTrue("motion must not invalidate every in-flight frame", state.complete(first))
        assertEquals(140L, state.delay(350))
        val next = requireNotNull(state.begin(490))
        assertNull(state.begin(450))
        assertTrue(state.complete(next))
        assertNull("missed windows are not queued or replayed", state.delay(590))
    }

    @Test fun lastScrollDuringTheFinalBlurStillGetsItsOwnTrailingFrame() {
        val state = visible()
        val first = requireNotNull(state.begin(0))
        state.requestScrollFrame(16)
        assertTrue(state.complete(first))
        val second = requireNotNull(state.begin(156))
        state.requestScrollFrame(200) // The last scroll happens after the snapshot, before blur completes.
        assertTrue(state.complete(second))
        assertEquals(140L, state.delay(200))
        assertTrue(state.complete(requireNotNull(state.begin(340))))
        assertNull(state.delay(440))
    }

    @Test fun multipleChangesAtTheSameUptimeAreNotLost() {
        val state = visible()
        val first = requireNotNull(state.begin(0))
        repeat(5) { state.requestFrame() }
        assertTrue(state.complete(first))
        assertEquals(100L, state.delay(0))
        assertTrue(state.complete(requireNotNull(state.begin(100))))
        assertNull(state.delay(200))
    }

    @Test fun explicitMaterialOrDataRefreshRejectsOldPixelsAndMergesRequestsWithinTheThrottle() {
        val state = visible()
        val old = requireNotNull(state.begin(4))
        repeat(10) { state.refresh() }
        assertTrue(state.inFlight)
        assertNull(state.begin(5))
        assertFalse(state.complete(old))
        assertEquals(99L, state.delay(5))
        assertNull(state.begin(103))
        assertTrue(state.complete(requireNotNull(state.begin(104))))
        assertNull(state.delay(10_000))
    }

    @Test fun detachedOffscreenOrHiddenWindowStopsEvenWhenScrollEventsContinue() {
        for ((attached, shown, windowVisible) in listOf(
            Triple(false, true, true), Triple(true, false, true), Triple(true, true, false),
        )) {
            val state = visible()
            val ticket = requireNotNull(state.begin(0))
            state.requestFrame()
            assertTrue(state.updateVisibility(attached, shown, windowVisible))
            repeat(10) { state.requestFrame(); state.refresh() }
            assertFalse(state.running)
            assertNull(state.delay(1_000))
            assertFalse(state.complete(ticket))
            assertNull(state.begin(2_000))
        }
    }

    @Test fun becomingVisibleAgainWaitsForOldWorkerAndRejectsItsFrame() {
        val state = visible()
        val old = requireNotNull(state.begin(0))
        state.updateVisibility(true, false, true)
        state.updateVisibility(true, true, true)
        assertNull(state.begin(1_000))
        assertFalse(state.complete(old))
        assertEquals(0L, state.delay(1_000))
        assertTrue(state.complete(requireNotNull(state.begin(1_000))))
        assertNull(state.delay(2_000))
    }

    @Test fun memoryTrimCancelsPendingAndInFlightWorkUntilVisibilityResumesIt() {
        val state = visible()
        val old = requireNotNull(state.begin(0))
        state.requestFrame()
        assertTrue(state.stop())
        assertFalse(state.stop())
        state.requestFrame()
        state.refresh()
        assertNull(state.delay(1_000))
        assertFalse(state.complete(old))
        assertNull(state.begin(2_000))
        assertTrue(state.updateVisibility(true, true, true))
        assertTrue(state.complete(requireNotNull(state.begin(2_000))))
        assertNull(state.delay(3_000))
    }

    @Test fun wrongOrDuplicateTicketsNeverReleaseAnotherWorkersOwnership() {
        val state = visible()
        val first = requireNotNull(state.begin(0))
        assertFalse(state.complete(first + 1))
        assertTrue(state.inFlight)
        assertNull(state.begin(1_000))
        state.requestFrame()
        assertTrue(state.complete(first))
        val second = requireNotNull(state.begin(1_000))
        assertFalse(state.complete(first))
        assertTrue(state.inFlight)
        assertTrue(state.complete(second))
        assertFalse(state.complete(second))
    }

    @Test fun customIntervalsAndZeroIntervalAreValidatedAndUsed() {
        for (interval in listOf(0L, 80L, 100L, 120L)) {
            val state = visible(interval)
            assertTrue(state.complete(requireNotNull(state.begin(0))))
            state.requestFrame()
            assertEquals(interval, state.delay(0))
            if (interval > 0) assertNull(state.begin(interval - 1))
            assertTrue(state.complete(requireNotNull(state.begin(interval))))
        }
        assertThrows(IllegalArgumentException::class.java) { AnalysisCardRefreshState(-1) }
    }

    @Test fun monotonicTimeRollbackAndOverflowNeverProduceUnboundedOrNegativeDelays() {
        val state = visible()
        assertTrue(state.complete(requireNotNull(state.begin(1_000))))
        state.requestFrame()
        assertEquals(100L, state.delay(900))
        assertEquals(100L, state.delay(Long.MIN_VALUE))
        assertEquals(1L, state.delay(1_099))
        assertTrue(state.complete(requireNotNull(state.begin(1_100))))

        val ancient = visible()
        assertTrue(ancient.complete(requireNotNull(ancient.begin(Long.MIN_VALUE))))
        ancient.requestFrame()
        assertEquals(0L, ancient.delay(Long.MAX_VALUE))
    }
}
