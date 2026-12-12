package dev.jev.wechatmood.report

import java.util.PriorityQueue

/** Manual monotonic clock; actions run outside the queue lock, just like the real timer. */
internal class FakeReportTimer : ReportTimer {
    private class Entry(val at: Long, val order: Int, val action: () -> Unit) {
        var cancelled = false
    }
    private val entries = PriorityQueue(compareBy<Entry> { it.at }.thenBy { it.order })
    private var millis = 0L
    private var sequence = 0
    @Synchronized override fun now() = millis
    @Synchronized override fun after(millis: Long, action: () -> Unit): ReportTimer.Task {
        val entry = Entry(this.millis + millis, sequence++, action)
        entries += entry
        return ReportTimer.Task { synchronized(this) { entry.cancelled = true } }
    }
    @Synchronized fun pending() = entries.count { !it.cancelled }
    fun advanceBy(millis: Long) {
        val target = now() + millis
        while (true) {
            val next = synchronized(this) {
                if (entries.peek()?.at?.let { it <= target } == true) {
                    entries.remove().also { this.millis = it.at }
                } else {
                    this.millis = target
                    null
                }
            } ?: return
            if (!next.cancelled) next.action()
        }
    }
}
