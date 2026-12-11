package dev.jev.wechatmood.usage

/** At most one queued worker; newer requests and page summaries revoke older publication. */
internal class BudgetRefreshState {
    private var generation = 0L
    private var running = false
    @Synchronized fun request(): Boolean { generation++; return if (running) false else { running = true; true } }
    @Synchronized fun ticket(): Long = generation
    @Synchronized fun publish(ticket: Long, update: () -> Unit): Boolean {
        if (ticket != generation) return false
        update()
        return true
    }
    @Synchronized fun finish(ticket: Long): Boolean {
        if (ticket != generation) return false
        running = false
        return true
    }
    @Synchronized fun accept(update: () -> Unit) { generation++; update() }
}
