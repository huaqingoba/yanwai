package dev.jev.wechatmood.hook

import dev.jev.wechatmood.glass.LiveBackdropPoller

/** Main-thread, Android-free cadence and generation policy for a card's local backdrop. */
internal class AnalysisCardRefreshState(val intervalMs: Long = 200L) {
    private val poller = LiveBackdropPoller(intervalMs)
    val running get() = poller.running
    val inFlight get() = poller.inFlight

    fun updateVisibility(attached: Boolean, shown: Boolean, windowVisible: Boolean): Boolean =
        poller.updateVisibility(attached, shown, windowVisible)

    fun stop() = poller.stop()
    fun delay(now: Long): Long? = poller.delay(now)
    fun begin(now: Long): Long? = poller.begin(now)
    fun complete(ticket: Long): Boolean = poller.complete(ticket)

    /** Coalesce requests, invalidate old pixels, and wake immediately after any old worker finishes. */
    fun refresh() {
        if (poller.running) {
            poller.stop()
            poller.start()
        }
    }
}
