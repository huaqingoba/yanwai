package dev.jev.wechatmood.core

/** Throttles successful and failed bridge reads alike. Only the worker performs blocking refreshes. */
internal class AnalysisCacheEpoch(private val now: () -> Long, private val read: () -> Long,
    private val invalidate: () -> Unit, private val intervalMillis: Long = 2000L) {
    @Volatile private var checkedAt: Long? = null
    @Volatile var value = 0L
        private set

    init { require(intervalMillis > 0) }

    fun needsRefresh(): Boolean {
        val last = checkedAt ?: return true
        val elapsed = now() - last
        return elapsed < 0 || elapsed >= intervalMillis
    }

    @Synchronized fun refresh() {
        if (!needsRefresh()) return
        checkedAt = now()
        val latest = read()
        require(latest >= 0) { "Invalid analysis cache epoch" }
        if (value != latest) {
            invalidate()
            value = latest
        }
    }
}
