package dev.jev.wechatmood.report

internal enum class ReportHeadingAction { OPEN_RANGE, SHOW_PROGRESS, RETRY, OPEN_REPORT }

internal fun reportHeadingAction(phase: String?, unread: Boolean): ReportHeadingAction = when {
    phase == ReportPhase.ACTIVE.name -> ReportHeadingAction.SHOW_PROGRESS
    phase == ReportPhase.FAILED.name || phase == ReportPhase.CANCELLED.name -> ReportHeadingAction.RETRY
    unread -> ReportHeadingAction.OPEN_REPORT
    else -> ReportHeadingAction.OPEN_RANGE
}

internal fun reportHeadingLabel(phase: String?, unread: Boolean, short: Boolean, detail: String?): String {
    val progress = Regex("正在生成关系报告 (\\d+/\\d+)").find(detail.orEmpty())?.groupValues?.get(1)
    return when {
        phase == ReportPhase.ACTIVE.name -> progress?.let { "生成中 $it" }
            ?: if (short) "进度" else "报告进度"
        phase == ReportPhase.FAILED.name || phase == ReportPhase.CANCELLED.name -> "重试"
        unread -> "报告"
        else -> if (short) "生成" else "生成报告"
    }
}
