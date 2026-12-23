package dev.jev.wechatmood.glass

/** Main-thread policy only. A stopped generation can finish, but can never publish or overlap a new one. */
internal class LiveBackdropPoller(val intervalMs: Long = 300L) {
    init { require(intervalMs > 0) }

    var running = false
        private set
    val inFlight get() = request != null
    private var generation = 0L
    private var serial = 0L
    private var request: Long? = null
    private var requestGeneration = 0L
    private var nextAt: Long? = null

    fun start(): Boolean {
        if (running) return false
        running = true
        generation++
        nextAt = null
        return true
    }

    fun stop(): Boolean {
        if (!running) return false
        running = false
        generation++
        nextAt = null
        // Keep ownership of any old request until it releases its bitmap/worker.
        return true
    }

    /** Clear the cadence deadline without ever starting a second request beside an in-flight one. */
    fun refresh() {
        if (running && !inFlight) nextAt = null
    }

    fun updateVisibility(attached: Boolean, shown: Boolean, windowVisible: Boolean): Boolean =
        if (attached && shown && windowVisible) start() else stop()

    fun delay(now: Long): Long? {
        if (!running || inFlight) return null
        return nextAt?.let { (it - now).coerceAtLeast(0L) } ?: 0L
    }

    fun begin(now: Long): Long? {
        if (delay(now) != 0L) return null
        val ticket = ++serial
        request = ticket
        requestGeneration = generation
        nextAt = now + intervalMs
        return ticket
    }

    /** False also releases obsolete work; the binding can then schedule the reopened drawer. */
    fun complete(ticket: Long): Boolean {
        if (request != ticket) return false
        request = null
        return running && requestGeneration == generation
    }
}
