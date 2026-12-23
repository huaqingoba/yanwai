package dev.jev.wechatmood.glass

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class LiveBackdropPollerTest {
    @Test fun startStopAndVisibilityUpdatesAreIdempotent() {
        val poller = LiveBackdropPoller()
        assertEquals(600L, poller.intervalMs)
        assertFalse(poller.running)
        assertTrue(poller.start())
        assertFalse(poller.start())
        assertFalse(poller.updateVisibility(attached = true, shown = true, windowVisible = true))
        assertTrue(poller.running)
        assertTrue(poller.updateVisibility(attached = true, shown = false, windowVisible = true))
        assertFalse(poller.running)
        assertFalse(poller.stop())
        assertTrue(poller.updateVisibility(attached = true, shown = true, windowVisible = true))
    }

    @Test fun cadenceSkipsInFlightAndWaitsAtLeastOneIntervalBetweenFrames() {
        val poller = LiveBackdropPoller(intervalMs = 300L)
        poller.start()
        assertEquals(0L, poller.delay(1))
        val first = requireNotNull(poller.begin(1))
        assertNull(poller.delay(2))
        assertNull(poller.begin(1000))
        assertTrue(poller.complete(first))
        assertEquals(299L, poller.delay(2))
        assertNull(poller.begin(300))
        assertEquals(0L, poller.delay(301))
        val second = requireNotNull(poller.begin(301))
        assertTrue(poller.complete(second))
    }

    @Test fun stopAndReopenCannotPublishAnOldFrameAndReleaseInFlightOwnership() {
        val poller = LiveBackdropPoller()
        poller.start()
        val old = requireNotNull(poller.begin(5))
        assertTrue(poller.stop())
        assertFalse(poller.running)
        assertTrue(poller.inFlight)
        assertNull(poller.delay(6))
        assertTrue(poller.start())
        assertFalse(poller.complete(old))
        assertFalse(poller.inFlight)
        val current = requireNotNull(poller.begin(7))
        assertTrue(poller.complete(current))
        assertFalse(poller.complete(old))
    }

    @Test fun visibilityRequiresAttachShownAndVisibleWindowAtEveryTransition() {
        val poller = LiveBackdropPoller()
        val states = listOf(
            Triple(false, true, true), Triple(true, false, true), Triple(true, true, false),
        )
        for ((attached, shown, visible) in states) {
            assertFalse(poller.updateVisibility(attached, shown, visible))
            assertFalse(poller.running)
        }
        assertTrue(poller.updateVisibility(true, true, true))
        assertFalse(poller.updateVisibility(true, true, true))
        assertTrue(poller.updateVisibility(true, false, true))
    }

    @Test fun bindingHasNoPermanentOwnerAndDetachesItsUiCallbacks() {
        val source = File("src/main/java/dev/jev/wechatmood/glass/LiveGlassBackdropBinding.kt").readText()
        assertTrue(source.contains("WeakReference(target)"))
        assertTrue(source.contains("WeakReference(source)"))
        assertTrue(source.contains("WeakReference(drawable)"))
        assertTrue(source.contains("override fun onViewDetachedFromWindow(v: View)"))
        assertTrue(source.contains("handler.removeCallbacks(capture)"))
        assertTrue(source.contains("removeOnGlobalLayoutListener(layoutListener)"))
        assertTrue(source.contains("ScrollIdleGate(CPU_SCROLL_IDLE_MS)"))
        assertTrue(source.contains("private const val CPU_SCROLL_IDLE_MS = 250L"))
        assertTrue(source.contains("scrollGate.onScroll(SystemClock.uptimeMillis())"))
        assertTrue(source.contains("maxOf(delay, scrollGate.remaining"))
    }

    @Test fun suspensionReleasesOldWorkAndReopeningWaitsForItsOwnershipBeforeCapturing() {
        val poller = LiveBackdropPoller()
        poller.start()
        val old = requireNotNull(poller.begin(10))
        poller.stop()
        repeat(3) { assertFalse(poller.updateVisibility(false, true, true)) }
        assertFalse(poller.complete(old))
        assertNull(poller.begin(500))
        assertTrue(poller.updateVisibility(true, true, true))
        val fresh = requireNotNull(poller.begin(501))
        assertTrue(poller.complete(fresh))

        val source = File("src/main/java/dev/jev/wechatmood/glass/LiveGlassBackdropBinding.kt").readText()
        val suspend = source.substringAfter("fun setSuspended(suspended: Boolean)")
            .substringBefore("fun updateVisibility()")
        assertTrue(suspend.contains("this.suspended = suspended"))
        assertTrue(suspend.contains("stop()"))
        assertTrue(suspend.contains("drawableReference.get()?.setBackdrop(null)"))
        assertTrue(suspend.contains("else updateVisibility()"))
        val visibility = source.substringAfter("fun updateVisibility()").substringBefore("private fun schedule()")
        assertTrue(visibility.indexOf("if (suspended)") in 0 until visibility.indexOf("poller.updateVisibility"))
        assertTrue(visibility.substringBefore("val target =").contains("stop()"))
        assertTrue(visibility.substringBefore("val target =").contains("return"))
        val stop = source.substringAfter("private fun stop()").substringBefore("private fun unlisten()")
        assertTrue(stop.contains("poller.stop()"))
        assertTrue(stop.contains("handler.removeCallbacks(capture)"))
        assertTrue(stop.contains("worker?.shutdown()"))
        assertTrue(stop.contains("worker = null"))
        assertTrue(source.contains("reference.get()?.accept(ticket, frame) ?: frame?.recycle()"))
    }

    @Test fun popupCloseDetachesTheLiveBindingAndDiscardsLateFrames() {
        val source = File("src/main/java/dev/jev/wechatmood/glass/LiveGlassBackdropBinding.kt").readText()
        val close = source.substringAfter("override fun close()")
            .substringBefore("private fun captureFrame()")
        val accept = source.substringAfter("private fun accept(")
        assertTrue(close.contains("if (closed) return"))
        assertTrue(close.contains("closed = true"))
        assertTrue(close.contains("stop()"))
        assertTrue(close.contains("unlisten()"))
        assertTrue(close.contains("removeOnAttachStateChangeListener(this)"))
        assertTrue(close.contains("drawableReference.get()?.setBackdrop(null)"))
        assertTrue(accept.contains("if (closed)"))
        assertTrue(accept.contains("frame?.recycle()"))
    }

    @Test fun firstPublishedFrameLogsActualBlurRadiusAndNullSnapshotsAreThrottled() {
        val source = File("src/main/java/dev/jev/wechatmood/glass/LiveGlassBackdropBinding.kt").readText()
        val accept = source.substringAfter("private fun accept(")
        assertTrue(accept.contains("if (!frameLogged)"))
        assertTrue(accept.contains("frameLogged = true"))
        assertTrue(accept.contains("MoodLog.i(\"GLASS_LIVE_FRAME w="))
        assertTrue(accept.contains("frame.image.width"))
        assertTrue(accept.contains("frame.image.height"))
        assertTrue(accept.contains("frame.area.width()"))
        assertTrue(accept.contains("frame.area.height()"))
        assertTrue(accept.contains("frame.blurRadius"))
        assertTrue(accept.indexOf("drawable.setBackdrop(frame)") < accept.indexOf("GLASS_LIVE_FRAME"))
        assertTrue(source.contains("SNAPSHOT_NULL_LOG_INTERVAL_MS = 10_000L"))
        assertTrue(source.contains("if (now - lastSnapshotNullLogAt >= SNAPSHOT_NULL_LOG_INTERVAL_MS)"))
        assertTrue(source.contains("MoodLog.w(\"GLASS_LIVE_SNAPSHOT_NULL\")"))
    }
}
