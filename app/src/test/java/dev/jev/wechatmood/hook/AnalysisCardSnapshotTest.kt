package dev.jev.wechatmood.hook

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class AnalysisCardSnapshotTest {
    @Test fun attachedVisibleCardsCaptureImmediatelyThenRespectThe500msCadence() {
        val state = AnalysisCardRefreshState()
        assertEquals(500L, state.intervalMs)
        assertFalse(state.running)
        assertTrue(state.updateVisibility(attached = true, shown = true, windowVisible = true))
        assertEquals(0L, state.delay(10))
        val first = requireNotNull(state.begin(10))
        assertNull(state.delay(11))
        assertTrue(state.complete(first, 10))
        assertEquals(499L, state.delay(11))
        assertNull(state.begin(509))
        assertEquals(0L, state.delay(510))
        val second = requireNotNull(state.begin(510))
        assertTrue(state.complete(second, 510))
    }

    @Test fun hiddenDetachedAndWindowHiddenCardsStopAndRejectLateResults() {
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
        assertTrue(state.updateVisibility(true, true, true))
        assertFalse(state.complete(obsolete, 3))
        assertTrue(state.running)
    }

    @Test fun explicitRefreshInvalidatesAnInFlightGenerationAndRunsAsSoonAsItReleases() {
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

    @Test fun failedCapturesDoNotClearThePublishedFrameAndWorkerNeverOwnsViews() {
        val source = File("src/main/java/dev/jev/wechatmood/hook/AnalysisCardBackdropCapture.kt").readText()
        assertTrue(source.contains("GlassBackdrop.snapshot(root, card, excludeTarget = true)"))
        assertTrue(source.contains("ArrayBlockingQueue<Runnable>(1)"))
        assertTrue(source.contains("ThreadPoolExecutor(0, 1"))
        assertTrue(source.contains("image.use { it.prepare() }"))
        assertTrue(source.contains("WeakReference(target)"))
        assertTrue(source.contains("WeakReference(root)"))
        assertFalse(source.contains("private val card: FrostedAnalysisView"))
        assertTrue(source.contains("frame?.recycle()"))
        val view = File("src/main/java/dev/jev/wechatmood/hook/FrostedAnalysisView.kt").readText()
        assertTrue(view.contains("previous?.release?.invoke()"))
        assertFalse(view.contains("snapshotState.consume()"))
        assertTrue(view.contains("if (capturing) return"))
        assertTrue(view.contains("GlassBackdrop.capture" ).not())
    }

    @Test fun firstAcceptedBackdropLogsTextureGeometryAfterVisibilityValidation() {
        val view = File("src/main/java/dev/jev/wechatmood/hook/FrostedAnalysisView.kt").readText()
        val accept = view.substringAfter("internal fun acceptBackdrop(")
            .substringBefore("internal fun releaseBackdropForTrim()")
        assertTrue(accept.contains("if (momentsSurface || value == null"))
        assertTrue(accept.contains("if (!backdropLogged)"))
        assertTrue(accept.contains("backdropLogged = true"))
        assertTrue(accept.contains("MoodLog.i(\"ANALYSIS_CARD_BACKDROP w="))
        assertTrue(accept.contains("value.image.width"))
        assertTrue(accept.contains("value.image.height"))
        assertTrue(accept.contains("value.area.width()"))
        assertTrue(accept.indexOf("snapshot = Snapshot(") < accept.indexOf("ANALYSIS_CARD_BACKDROP"))
    }

    @Test fun scrollGateIsCheckedBeforeCaptureAndPublicationAndListenerClosesWithItsOwner() {
        val source = File("src/main/java/dev/jev/wechatmood/hook/AnalysisCardBackdropCapture.kt").readText()
        assertTrue(source.contains("AnalysisCardRefreshState(intervalMs = 500L)"))
        assertTrue(source.contains("scrollGates.getOrPut(root) { ScrollIdleGate() }"))
        assertTrue(source.contains("ViewTreeObserver.OnScrollChangedListener"))
        assertTrue(source.contains("gate.onScroll(SystemClock.uptimeMillis())"))
        assertTrue(source.contains("root.viewTreeObserver.addOnScrollChangedListener(scrollListener)"))
        assertTrue(source.contains("WeakReference<ViewTreeObserver>"))
        assertTrue(source.contains("maxOf(state.delay(now) ?: return, gate.remaining(now))"))
        val capture = source.substringAfter("private fun captureFrame()").substringBefore("private fun accept(")
        assertTrue(capture.indexOf("if (!gate.isIdle(now))") in 0 until capture.indexOf("state.begin(now)"))
        assertTrue(capture.substringAfter("if (!gate.isIdle(now))").substringBefore("val ticket").contains("schedule()"))
        val accept = source.substringAfter("private fun accept(").substringBefore("fun stopForTrim()")
        val idle = accept.indexOf("if (!gate.isIdle(now))")
        assertTrue(accept.indexOf("state.complete(ticket, now)") in 0 until idle)
        assertTrue(idle in 0 until accept.indexOf("card.acceptBackdrop(frame)"))
        val discard = accept.substringAfter("if (!gate.isIdle(now))").substringBefore("val card =")
        assertTrue(discard.contains("frame?.recycle()"))
        assertTrue(discard.contains("schedule()"))
        assertTrue(discard.contains("return"))
        val close = source.substringAfter("fun close()")
        assertTrue(close.contains("unlistenForScroll()"))
        val unlisten = source.substringAfter("private fun unlistenForScroll()").substringBefore("fun updateVisibility()")
        assertTrue(unlisten.contains("registered?.takeIf { it.isAlive }?.removeOnScrollChangedListener(scrollListener)"))
        assertTrue(unlisten.contains("rootReference.get()?.viewTreeObserver"))
        assertTrue(unlisten.contains("current.removeOnScrollChangedListener(scrollListener)"))
    }

    @Test fun aScrollBlocksCaptureAndInvalidatesAFrameThatStartedBeforeTheScroll() {
        val gate = ScrollIdleGate()
        val state = AnalysisCardRefreshState(intervalMs = 500L).also { it.attachScrollGate(gate) }
        state.updateVisibility(attached = true, shown = true, windowVisible = true)
        gate.onScroll(100)
        assertNull(state.begin(100))
        assertEquals(0L, state.delay(450))
        val ticket = requireNotNull(state.begin(450))
        gate.onScroll(500)
        assertFalse(state.complete(ticket, 850))
        assertTrue(state.running)
    }

    @Test fun sameWindowCardsUseCpuCadenceAndNeverAdvertiseAnAnalysisGpuMode() {
        val source = File("src/main/java/dev/jev/wechatmood/hook/AnalysisCardBackdropCapture.kt").readText()
        assertTrue(source.contains("GpuGlassBackdrop("))
        assertTrue(source.contains("isDescendant(target, root)"))
        assertTrue(source.contains("ANALYSIS_CARD_GPU mode=cpu reason=target-in-source"))
        assertFalse(source.contains("ANALYSIS_CARD_GPU mode=gpu"))
        assertTrue(source.contains("private fun startCpuCapture()"))
        assertTrue(source.contains("if (gpuBackdrop == null) startCpuCapture()"))
        val view = File("src/main/java/dev/jev/wechatmood/hook/FrostedAnalysisView.kt").readText()
        assertTrue(view.contains("backdropCapture?.drawGpu(canvas)"))
        assertTrue(view.contains("backdropCapture?.isGpuMode() == true"))
        assertTrue(view.contains("else if (!gpuMode && AnalysisCardBackdrop.drawsBackdrop"))
        assertTrue(view.contains("if (capturing) return"))
    }
}
