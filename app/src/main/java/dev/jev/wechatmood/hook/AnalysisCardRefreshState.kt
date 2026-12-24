package dev.jev.wechatmood.hook

/** Main-thread event policy: coalesce motion into one trailing capture and sleep when clean. */
internal class AnalysisCardRefreshState(
    private val minCaptureIntervalMs: Long = AnalysisCardBackdrop.CAPTURE_THROTTLE_MS,
) {
    init { require(minCaptureIntervalMs >= 0L) }

    private var lastCaptureAt: Long? = null
    private var generation = 0L
    private var serial = 0L
    private var request: Long? = null
    private var requestGeneration = 0L
    private var dirty = true
    private var scrollReadyAt: Long? = null
    var running = false
        private set
    val inFlight get() = request != null

    fun updateVisibility(attached: Boolean, shown: Boolean, windowVisible: Boolean): Boolean {
        val visible = attached && shown && windowVisible
        if (visible == running) return false
        running = visible
        generation++
        dirty = true
        return true
    }

    fun stop(): Boolean {
        if (!running) return false
        running = false
        generation++
        dirty = true
        return true
    }

    /** Layout events merge into the next capture without rejecting the frame being blurred. */
    fun requestFrame() {
        if (running) dirty = true
    }

    fun requestScrollFrame(now: Long) {
        if (!running) return
        dirty = true
        scrollReadyAt = if (now > Long.MAX_VALUE - AnalysisCardBackdrop.SCROLL_SETTLE_MS) Long.MAX_VALUE
            else now + AnalysisCardBackdrop.SCROLL_SETTLE_MS
    }

    fun delay(now: Long): Long? {
        if (!running || inFlight || !dirty) return null
        val last = lastCaptureAt ?: return 0L
        // Changes never move this deadline: it is anchored to the last capture start, not a scroll.
        val elapsed = now - last
        val throttleRemaining = when {
            now < last -> minCaptureIntervalMs
            elapsed < 0L || elapsed >= minCaptureIntervalMs -> 0L
            else -> minCaptureIntervalMs - elapsed
        }
        val readyAt = scrollReadyAt
        val scrollRemaining = if (readyAt == null || now >= readyAt) 0L else
            (readyAt - now).takeIf { it >= 0L } ?: Long.MAX_VALUE
        return maxOf(throttleRemaining, scrollRemaining)
    }

    fun begin(now: Long): Long? {
        if (delay(now) != 0L) return null
        val ticket = ++serial
        request = ticket
        requestGeneration = generation
        dirty = false
        lastCaptureAt = now
        return ticket
    }

    // Motion queues a newer capture, but must not starve publication of useful in-flight pixels.
    // Visibility, trim and explicit material/data refreshes still invalidate obsolete work.
    fun complete(ticket: Long): Boolean {
        if (request != ticket) return false
        request = null
        val current = running && generation == requestGeneration
        if (!current && running) dirty = true
        return current
    }

    /** Explicit material/data changes reject old pixels and coalesce into the next throttle window. */
    fun refresh() {
        if (!running) return
        generation++
        dirty = true
    }
}
