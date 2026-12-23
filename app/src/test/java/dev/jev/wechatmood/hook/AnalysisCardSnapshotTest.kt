package dev.jev.wechatmood.hook

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class AnalysisCardSnapshotTest {
    @Test fun visibleCardsCaptureOnDemandAndRemainQuietUntilAnotherEvent() {
        val state = AnalysisCardRefreshState()
        assertEquals(250L, AnalysisCardBackdrop.SCROLL_IDLE_MS)
        assertFalse(state.running)
        assertTrue(state.updateVisibility(attached = true, shown = true, windowVisible = true))
        assertEquals(0L, state.delay(10))
        val first = requireNotNull(state.begin(10))
        assertNull(state.delay(11))
        assertTrue(state.complete(first, 10))
        assertNull("a quiet visible card has no timer", state.delay(60_000))
        state.refresh()
        assertEquals(0L, state.delay(60_001))
        val second = requireNotNull(state.begin(60_001))
        assertTrue(state.complete(second, 60_001))
        assertNull(state.delay(120_000))
    }

    @Test fun scrollGateBlocksCaptureAndDiscardsAnOlderInFlightFrame() {
        val gate = ScrollIdleGate(AnalysisCardBackdrop.SCROLL_IDLE_MS)
        val state = AnalysisCardRefreshState().also { it.attachScrollGate(gate) }
        state.updateVisibility(true, true, true)
        gate.onScroll(100)
        assertNull(state.begin(100))
        assertEquals(51L, state.delay(299))
        assertNull(state.begin(300))
        val ticket = requireNotNull(state.begin(350))
        gate.onScroll(350)
        assertFalse(state.complete(ticket, 500))
        assertEquals(100L, gate.remaining(500))
        assertEquals(100L, state.delay(500))
        val afterScroll = requireNotNull(state.begin(600))
        assertTrue(state.complete(afterScroll, 600))
        assertNull(state.delay(700))
    }

    @Test fun offscreenDetachAndHiddenWindowStopAndRejectLateRootFrames() {
        for ((attached, shown, visible) in listOf(
            Triple(false, true, true), Triple(true, false, true), Triple(true, true, false),
        )) {
            val state = AnalysisCardRefreshState()
            assertFalse(state.updateVisibility(attached, shown, visible))
            assertFalse(state.running)
            assertNull(state.begin(0))
        }
        val state = AnalysisCardRefreshState()
        state.updateVisibility(true, true, true)
        val obsolete = requireNotNull(state.begin(1))
        assertTrue(state.updateVisibility(true, false, true))
        assertFalse(state.complete(obsolete, 2))
        assertFalse(state.running)
    }

    @Test fun explicitRefreshInvalidatesOldPixelsAndCapturesAsSoonAsTheWorkerReleases() {
        val state = AnalysisCardRefreshState()
        state.updateVisibility(true, true, true)
        val old = requireNotNull(state.begin(4))
        state.refresh()
        assertTrue(state.running)
        assertTrue(state.inFlight)
        assertFalse(state.complete(old, 5))
        assertEquals(0L, state.delay(5))
        val current = requireNotNull(state.begin(5))
        assertTrue(state.complete(current, 5))
    }

    @Test fun oneRootCoordinatorSharesOneCaptureAndOneBoundedWorkerAcrossVisibleCards() {
        val source = File("src/main/java/dev/jev/wechatmood/hook/AnalysisCardBackdropCapture.kt").readText()
        assertTrue(source.contains("private val members = WeakHashMap<AnalysisCardBackdropCapture, Boolean>()"))
        assertTrue(source.contains("val coordinators = WeakHashMap<View, RootBackdropCoordinator>()"))
        assertTrue(source.contains("ThreadPoolExecutor(0, 1"))
        assertTrue(source.contains("ArrayBlockingQueue<Runnable>(1)"))
        assertTrue(source.contains("AnalysisCardBackdrop.captureSize(root.width, root.height)"))
        assertTrue(source.contains("GlassBackdrop.snapshotAnalysisRoot(root, size.width, size.height)"))
        assertTrue(source.contains("val shared = SharedAnalysisBackdrop(frame)"))
        assertTrue(source.contains("it.deliver(shared, root)"))
        assertTrue(source.contains("members.keys.filterNot(visible::contains).forEach { it.releaseBackdropForTrim() }"))
        assertTrue(source.contains("it.removeOnGlobalLayoutListener(layoutListener)"))
        assertFalse(source.contains("GlassBackdrop.snapshot(root, card"))

        val view = File("src/main/java/dev/jev/wechatmood/hook/FrostedAnalysisView.kt").readText()
        assertTrue(view.contains("previous?.release?.invoke()"))
        assertTrue(view.contains("internal fun acceptSharedBackdrop("))
        assertTrue(view.contains("if (capturing) return"))
    }

    @Test fun gpuGuardIsRetainedAndCpuSnapshotsExcludeEveryAnalysisCardFromItsRoot() {
        val source = File("src/main/java/dev/jev/wechatmood/hook/AnalysisCardBackdropCapture.kt").readText()
        assertTrue(source.contains("isDescendant(target, root)"))
        assertTrue(source.contains("ANALYSIS_CARD_GPU mode=cpu reason=target-in-source"))
        assertTrue(source.contains("if (gpuBackdrop == null) startCpuCapture()"))
        val backdrop = File("src/main/java/dev/jev/wechatmood/glass/GlassBackdrop.kt").readText()
        assertTrue(backdrop.contains("fun snapshotAnalysisRoot(source: View, width: Int, height: Int)"))
        assertTrue(backdrop.contains("source.draw(canvas)"))
        assertTrue(backdrop.contains("FrostedAnalysisView.withGpuCaptureExcluded(source)"))
    }

    @Test fun coordinatorIsEventDrivenAndItsScrollListenerDoesNotTraverseCardVisibility() {
        val source = File("src/main/java/dev/jev/wechatmood/hook/AnalysisCardBackdropCapture.kt").readText()
        val scroll = source.substringAfter("private val scrollListener =")
            .substringBefore("private val layoutListener")
        assertTrue(scroll.contains("gate.onScroll(SystemClock.uptimeMillis())"))
        assertTrue(scroll.contains("schedule()"))
        assertFalse(scroll.contains("updateVisibility()"))
        assertFalse(source.contains("REFRESH_INTERVAL_MS"))
        val state = File("src/main/java/dev/jev/wechatmood/hook/AnalysisCardRefreshState.kt").readText()
        assertFalse(state.contains("LiveBackdropPoller"))
        assertFalse(state.contains("intervalMs"))
        assertTrue(state.contains("if (!running || inFlight || (!dirty && gate.lastScrollAt == lastCapturedScroll)) return null"))
        assertTrue(source.contains("private val targetLayoutListener"))
        assertTrue(source.contains("if (left != oldLeft || top != oldTop || right != oldRight || bottom != oldBottom)"))
        assertTrue(source.contains("fun layoutChanged()"))
    }
}
