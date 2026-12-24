package dev.jev.wechatmood.hook

import org.junit.Assert.*
import org.junit.Test

/** Other live CPU glass keeps its idle gate; analysis cards must keep updating during motion. */
class ScrollIdleGateTest {
    @Test fun neverScrolledIsImmediatelyIdle() {
        val gate = ScrollIdleGate()
        assertEquals(250L, gate.idleMs)
        for (now in listOf(Long.MIN_VALUE, 0L, 1_000L, Long.MAX_VALUE)) {
            assertTrue(gate.isIdle(now))
            assertEquals(0L, gate.remaining(now))
        }
    }

    @Test fun scrollingWaitsForTheFullIdlePeriodAndReportsTheExactRemainingTime() {
        val gate = ScrollIdleGate()
        gate.onScroll(1_000)
        assertFalse(gate.isIdle(1_000))
        assertEquals(250L, gate.remaining(1_000))
        assertEquals(125L, gate.remaining(1_125))
        assertFalse(gate.isIdle(1_249))
        assertEquals(1L, gate.remaining(1_249))
        assertTrue(gate.isIdle(1_250))
        assertEquals(0L, gate.remaining(1_250))
        assertTrue(gate.isIdle(20_000))
    }

    @Test fun eachScrollExtendsTheDeadlineAndCustomIntervalsAreRespected() {
        val gate = ScrollIdleGate(idleMs = 80)
        gate.onScroll(100)
        gate.onScroll(179)
        assertFalse(gate.isIdle(180))
        assertEquals(79L, gate.remaining(180))
        assertTrue(gate.isIdle(259))
        val immediate = ScrollIdleGate(idleMs = 0)
        immediate.onScroll(100)
        assertTrue(immediate.isIdle(100))
        assertThrows(IllegalArgumentException::class.java) { ScrollIdleGate(-1) }
    }

    @Test fun clockRollbackNeverCreatesNegativeOrUnboundedDelaysAndNewScrollRebasesIt() {
        val gate = ScrollIdleGate()
        gate.onScroll(1_000)
        assertFalse(gate.isIdle(900))
        assertEquals(250L, gate.remaining(900))
        assertEquals(250L, gate.remaining(Long.MIN_VALUE))
        gate.onScroll(900)
        assertEquals(1L, gate.remaining(1_149))
        assertTrue(gate.isIdle(1_150))
        gate.onScroll(Long.MIN_VALUE)
        assertTrue(gate.isIdle(Long.MAX_VALUE))
        assertEquals(0L, gate.remaining(Long.MAX_VALUE))
    }

    @Test fun analysisThrottleExpiresWhileTheSeparateLiveGlassIdleGateRemainsClosed() {
        val otherGlass = ScrollIdleGate()
        val analysis = AnalysisCardRefreshState()
        analysis.updateVisibility(true, true, true)
        assertTrue(analysis.complete(requireNotNull(analysis.begin(0))))
        for (now in 16L..96L step 16) {
            otherGlass.onScroll(now)
            analysis.requestScrollFrame(now)
            assertEquals(140L, analysis.delay(now))
        }
        assertFalse(otherGlass.isIdle(100))
        assertEquals(246L, otherGlass.remaining(100))
        assertTrue(analysis.complete(requireNotNull(analysis.begin(236))))
        assertNull(analysis.delay(10_000))
    }
}
