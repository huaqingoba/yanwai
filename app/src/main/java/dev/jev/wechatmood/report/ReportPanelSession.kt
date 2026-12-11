package dev.jev.wechatmood.report

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/** A disposable UI subscription. Submissions and module Workers never belong to this scope. */
internal class ReportPanelSession(parent: CoroutineScope, private val dismissControls: () -> Unit) {
    val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))

    fun close() {
        scope.cancel()
        dismissControls()
    }
}
