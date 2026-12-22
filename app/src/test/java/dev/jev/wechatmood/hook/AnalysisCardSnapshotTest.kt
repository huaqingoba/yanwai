package dev.jev.wechatmood.hook

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class AnalysisCardSnapshotTest {
    @Test fun attachedVisibleCardsCaptureImmediatelyThenRespectThe200msCadence() {
        val state = AnalysisCardRefreshState()
        assertEquals(200L, state.intervalMs)
        assertFalse(state.running)
        assertTrue(state.updateVisibility(attached = true, shown = true, windowVisible = true))
        assertEquals(0L, state.delay(10))
        val first = requireNotNull(state.begin(10))
        assertNull(state.delay(11))
        assertTrue(state.complete(first))
        assertEquals(199L, state.delay(11))
        assertNull(state.begin(209))
        assertEquals(0L, state.delay(210))
        val second = requireNotNull(state.begin(210))
        assertTrue(state.complete(second))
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
        assertFalse(state.complete(obsolete))
        assertFalse(state.running)
        assertTrue(state.updateVisibility(true, true, true))
        assertFalse(state.complete(obsolete))
        assertTrue(state.running)
    }

    @Test fun explicitRefreshInvalidatesAnInFlightGenerationAndRunsAsSoonAsItReleases() {
        val state = AnalysisCardRefreshState()
        state.updateVisibility(true, true, true)
        val old = requireNotNull(state.begin(4))
        state.refresh()
        assertTrue(state.running)
        assertTrue(state.inFlight)
        assertFalse(state.complete(old))
        assertEquals(0L, state.delay(5))
        val current = requireNotNull(state.begin(5))
        assertTrue(state.complete(current))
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
}
