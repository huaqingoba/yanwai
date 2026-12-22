package dev.jev.wechatmood.glass

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class LiveBackdropPollerTest {
    @Test fun startStopAndVisibilityUpdatesAreIdempotent() {
        val poller = LiveBackdropPoller(120)
        assertEquals(120L, poller.intervalMs)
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
        val poller = LiveBackdropPoller(120)
        poller.start()
        assertEquals(0L, poller.delay(1))
        val first = requireNotNull(poller.begin(1))
        assertNull(poller.delay(2))
        assertNull(poller.begin(1000))
        assertTrue(poller.complete(first))
        assertEquals(119L, poller.delay(2))
        assertNull(poller.begin(120))
        assertEquals(0L, poller.delay(121))
        val second = requireNotNull(poller.begin(121))
        assertTrue(poller.complete(second))
    }

    @Test fun stopAndReopenCannotPublishAnOldFrameAndReleaseInFlightOwnership() {
        val poller = LiveBackdropPoller(120)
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
        val poller = LiveBackdropPoller(120)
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
