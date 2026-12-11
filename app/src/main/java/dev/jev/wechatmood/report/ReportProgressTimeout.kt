package dev.jev.wechatmood.report

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal class ReportProgressTimeout : Exception(ReportLifecycle.TIMEOUT_REASON)

/** A checkpoint extends the deadline; attempts, UI reads and notification updates do not. */
internal suspend fun <T> withReportProgressTimeout(remaining: () -> Long, block: suspend () -> T): T = coroutineScope {
    val watchdog = launch {
        while (true) {
            val millis = remaining()
            if (millis <= 0) throw ReportProgressTimeout()
            delay(millis)
        }
    }
    try { block() } finally { watchdog.cancel() }
}
