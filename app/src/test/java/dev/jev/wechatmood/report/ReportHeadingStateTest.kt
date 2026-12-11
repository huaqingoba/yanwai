package dev.jev.wechatmood.report

import org.junit.Assert.assertEquals
import org.junit.Test

class ReportHeadingStateTest {
    @Test fun idleShowsGenerateAndOpensRange() {
        assertEquals("生成报告", reportHeadingLabel(null, false, false, null))
        assertEquals(ReportHeadingAction.OPEN_RANGE, reportHeadingAction(null, false))
    }

    @Test fun activeShowsProgressAndOpensStatusControls() {
        assertEquals("生成中 3/10", reportHeadingLabel(ReportPhase.ACTIVE.name, false, false, "正在生成关系报告 3/10"))
        assertEquals(ReportHeadingAction.SHOW_PROGRESS, reportHeadingAction(ReportPhase.ACTIVE.name, false))
    }

    @Test fun failedAndCancelledShowRetry() {
        for (phase in listOf(ReportPhase.FAILED.name, ReportPhase.CANCELLED.name)) {
            assertEquals("重试", reportHeadingLabel(phase, false, false, "失败"))
            assertEquals(ReportHeadingAction.RETRY, reportHeadingAction(phase, false))
        }
    }

    @Test fun unreadCompletionShowsReportAndOpensIt() {
        assertEquals("报告", reportHeadingLabel(null, true, false, null))
        assertEquals(ReportHeadingAction.OPEN_REPORT, reportHeadingAction(null, true))
    }
}
