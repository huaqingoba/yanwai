package dev.jev.wechatmood.hook

/** Main-thread, Android-free event policy; idle cards never have a periodic capture deadline. */
internal class AnalysisCardRefreshState {
    private var gate = ScrollIdleGate()
    private var scrollAtCapture: Long? = null
    private var lastCapturedScroll: Long? = null
    private var generation = 0L
    private var serial = 0L
    private var request: Long? = null
    private var requestGeneration = 0L
    private var dirty = true
    var running = false
        private set
    val inFlight get() = request != null

    fun updateVisibility(attached: Boolean, shown: Boolean, windowVisible: Boolean): Boolean {
        val visible = attached && shown && windowVisible
        if (visible == running) return false
        running = visible
        generation++
        if (visible) dirty = true
        return true
    }

    fun stop(): Boolean {
        if (!running) return false
        running = false
        generation++
        dirty = true
        return true
    }

    internal fun attachScrollGate(value: ScrollIdleGate) { gate = value }

    fun delay(now: Long): Long? {
        if (!running || inFlight || (!dirty && gate.lastScrollAt == lastCapturedScroll)) return null
        return gate.remaining(now)
    }

    fun begin(now: Long): Long? {
        if (delay(now) != 0L) return null
        val ticket = ++serial
        request = ticket
        requestGeneration = generation
        dirty = false
        scrollAtCapture = gate.lastScrollAt
        return ticket
    }

    // A worker can finish after another event; obsolete pixels never replace the current frame.
    fun complete(ticket: Long, now: Long): Boolean {
        if (request != ticket) return false
        request = null
        val current = running && generation == requestGeneration && gate.isIdle(now) &&
            scrollAtCapture == gate.lastScrollAt
        if (current) lastCapturedScroll = scrollAtCapture else if (running) dirty = true
        return current
    }

    /** Coalesce material, layout and data requests into one capture after in-flight work releases. */
    fun refresh() {
        if (!running) return
        generation++
        dirty = true
    }
}
