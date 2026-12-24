package dev.jev.wechatmood.hook

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class AnalysisCardSnapshotTest {
    @Test fun visibleCardsCaptureOnDemandAndRemainQuietUntilAnotherEvent() {
        val state = AnalysisCardRefreshState()
        assertEquals(100L, AnalysisCardBackdrop.CAPTURE_THROTTLE_MS)
        assertFalse(state.running)
        assertTrue(state.updateVisibility(attached = true, shown = true, windowVisible = true))
        assertEquals(0L, state.delay(10))
        val first = requireNotNull(state.begin(10))
        assertNull(state.delay(11))
        assertTrue(state.complete(first))
        assertNull("a quiet visible card has no timer", state.delay(60_000))
        state.refresh()
        assertEquals(0L, state.delay(60_001))
        val second = requireNotNull(state.begin(60_001))
        assertTrue(state.complete(second))
        assertNull(state.delay(120_000))
    }

    @Test fun scrollingKeepsPublishingAndQueuesTheFinalFrameAtTheThrottleDeadline() {
        val state = AnalysisCardRefreshState()
        state.updateVisibility(true, true, true)
        val ticket = requireNotNull(state.begin(100))
        state.requestFrame() // Scroll while the first frame is being prepared.
        assertTrue("scrolling must not starve publication", state.complete(ticket))
        assertEquals(1L, state.delay(199))
        assertNull(state.begin(199))
        val afterScroll = requireNotNull(state.begin(200))
        assertTrue(state.complete(afterScroll))
        assertNull("the final frame needs no further scroll callback", state.delay(201))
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
        assertFalse(state.complete(obsolete))
        assertFalse(state.running)
    }

    @Test fun explicitRefreshInvalidatesOldPixelsAndRespectsTheMinimumInterval() {
        val state = AnalysisCardRefreshState()
        state.updateVisibility(true, true, true)
        val old = requireNotNull(state.begin(4))
        state.refresh()
        assertTrue(state.running)
        assertTrue(state.inFlight)
        assertFalse(state.complete(old))
        assertEquals(99L, state.delay(5))
        val current = requireNotNull(state.begin(104))
        assertTrue(state.complete(current))
    }

    @Test fun oneRootCoordinatorSharesOneCaptureAndOneBoundedWorkerAcrossVisibleCards() {
        val source = File("src/main/java/dev/jev/wechatmood/hook/AnalysisCardBackdropCapture.kt").readText()
        assertTrue(source.contains("private val members = WeakHashMap<AnalysisCardBackdropCapture, Boolean>()"))
        assertTrue(source.contains("val coordinators = WeakHashMap<View, RootBackdropCoordinator>()"))
        assertTrue(source.contains("ThreadPoolExecutor(0, 1"))
        assertTrue(source.contains("ArrayBlockingQueue<Runnable>(1)"))
        assertTrue(source.contains("AnalysisCardBackdrop.captureSize(root.width, root.height)"))
        assertTrue(source.contains("GlassBackdrop.snapshotAnalysisRoot(root, size.width, size.height, captureBuffer)"))
        assertTrue(source.contains("val shared = SharedAnalysisBackdrop(frame)"))
        assertTrue(source.contains("member.deliver(shared, root, it)"))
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
        assertTrue(backdrop.contains("fun snapshotAnalysisRoot(source: View, width: Int, height: Int,"))
        assertTrue(backdrop.contains("source.draw(canvas)"))
        assertTrue(backdrop.contains("FrostedAnalysisView.withGpuCaptureExcluded(source)"))
        val view = File("src/main/java/dev/jev/wechatmood/hook/FrostedAnalysisView.kt").readText()
        val capture = view.substringAfter("internal fun withGpuCaptureExcluded(source: View, block: () -> Unit) {")
            .substringBefore("        internal fun refreshAttachedMaterials()")
        assertFalse(capture.contains("visibility ="))
        assertTrue(view.contains("if (capturing) return"))
    }

    @Test fun coordinatorIsEventDrivenAndItsScrollListenerDoesNotTraverseCardVisibility() {
        val source = File("src/main/java/dev/jev/wechatmood/hook/AnalysisCardBackdropCapture.kt").readText()
        val scroll = source.substringAfter("private val scrollListener =")
            .substringBefore("private val layoutListener")
        assertTrue(scroll.contains("state.requestScrollFrame(SystemClock.uptimeMillis())"))
        assertTrue(scroll.contains("schedule(restartDeadline = true)"))
        assertFalse(scroll.contains("updateVisibility()"))
        assertFalse(source.contains("ScrollIdleGate"))
        assertFalse(source.contains("gate.isIdle"))
        assertTrue(source.contains("val delay = state.delay(now)"))
        assertTrue(source.contains("if (!restartDeadline && scheduledAt?.let { it <= dueAt } == true) return"))
        assertTrue(source.contains("main.postAtTime(capture, dueAt)"))
        val state = File("src/main/java/dev/jev/wechatmood/hook/AnalysisCardRefreshState.kt").readText()
        assertFalse(state.contains("LiveBackdropPoller"))
        assertFalse(state.contains("ScrollIdleGate"))
        assertTrue(state.contains("if (!running || inFlight || !dirty) return null"))
        assertTrue(source.contains("private val targetLayoutListener"))
        assertTrue(source.contains("if (left != oldLeft || top != oldTop || right != oldRight || bottom != oldBottom)"))
        assertTrue(source.contains("fun layoutChanged()"))
    }

    @Test fun trimCancelsPendingCapturesReleasesFramesAndRetainsTheExistingResumePolicy() {
        val source = File("src/main/java/dev/jev/wechatmood/hook/AnalysisCardBackdropCapture.kt").readText()
        val trim = source.substringAfter("    fun trimMemory() {").substringBefore("    private fun listen(")
        assertTrue(trim.contains("state.stop()"))
        assertTrue(trim.contains("cancelCapture()"))
        assertTrue(trim.contains("captureBuffer.clear()"))
        assertTrue(trim.contains("it.releaseBackdropForTrim()"))
        val stop = source.substringAfter("    fun stopForTrim() {").substringBefore("    fun trimMemory() =")
        assertTrue(stop.contains("memoryTrimmed = true"))
        assertTrue(stop.contains("coordinator?.trimMemory()"))
        assertTrue(stop.contains("handler?.postDelayed(resumeAfterTrim, 1_000L)"))
        assertTrue(source.contains("if (closed || memoryTrimmed) return false"))
        val accept = source.substringAfter("    private fun accept(ticket:")
        assertTrue(accept.indexOf("updateVisibility()") < accept.indexOf("state.complete(ticket)",
            accept.indexOf("updateVisibility()")))
        assertFalse(accept.contains("gate"))
    }
}
