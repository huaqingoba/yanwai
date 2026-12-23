package dev.jev.wechatmood.hook

/** Idle policy for other live CPU glass surfaces; analysis cards use a separate capture throttle. */
internal class ScrollIdleGate(val idleMs: Long = 250L) {
    init { require(idleMs >= 0L) }

    var lastScrollAt: Long? = null
        private set

    fun onScroll(now: Long) { lastScrollAt = now }

    fun isIdle(now: Long): Boolean = remaining(now) == 0L

    fun remaining(now: Long): Long {
        val last = lastScrollAt ?: return 0L
        // A clock rollback waits one full idle period, never a negative or unbounded delay.
        if (now < last) return idleMs
        val elapsed = now - last
        // A positive span overflowing Long is necessarily longer than the idle period.
        return if (elapsed < 0L || elapsed >= idleMs) 0L else idleMs - elapsed
    }
}
