package dev.jev.wechatmood.report

import android.app.Activity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal object ReportViewerFallback {
    const val MESSAGE = "微信内无法初始化网页视图，请在言外 App 内查看报告"
    const val ACTION = "在言外 App 内查看报告"
    const val OPEN_FAILED = "暂时无法打开言外 App，请进入言外 App 的历史报告查看"

    suspend fun open(activity: Activity, talker: String, id: ReportId, fromAll: Boolean, visible: () -> Boolean) {
        // ReportViewActivity is not exported. The module must create its explicit Intent/PendingIntent.
        val pending = withContext(Dispatchers.IO) { ReportHistoryBridge.viewerIntent(activity, talker, id, fromAll) }
        if (visible()) ReportBridge.open(activity, pending)
    }
}
