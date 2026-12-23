package dev.jev.wechatmood.hook

import dev.jev.wechatmood.glass.LiveBackdropPoller

/** Main-thread, Android-free cadence and generation policy for a card's local backdrop. */
internal class AnalysisCardRefreshState(val intervalMs: Long = AnalysisCardBackdrop.REFRESH_INTERVAL_MS) {
    private val poller = LiveBackdropPoller(intervalMs)
    private var gate = ScrollIdleGate()
    private var scrollAtCapture: Long? = null
    val running get() = poller.running
    val inFlight get() = poller.inFlight

    fun updateVisibility(attached: Boolean, shown: Boolean, windowVisible: Boolean): Boolean =
        poller.updateVisibility(attached, shown, windowVisible)

    fun stop() = poller.stop()

    internal fun attachScrollGate(value: ScrollIdleGate) { gate = value }

    fun delay(now: Long): Long? = poller.delay(now)?.let { maxOf(it, gate.remaining(now)) }

    fun begin(now: Long): Long? {
        if (!gate.isIdle(now)) return null
        return poller.begin(now)?.also { scrollAtCapture = gate.lastScrollAt }
    }

    // A worker can finish after the next idle period; its pixels still predate that scroll.
    fun complete(ticket: Long, now: Long): Boolean =
        poller.complete(ticket) && gate.isIdle(now) && scrollAtCapture == gate.lastScrollAt

    /** Coalesce requests, invalidate old pixels, and wake immediately after any old worker finishes. */
    fun refresh() {
        if (poller.running) {
            poller.stop()
            poller.start()
        }
    }
}
