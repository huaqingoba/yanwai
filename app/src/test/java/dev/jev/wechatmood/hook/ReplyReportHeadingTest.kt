package dev.jev.wechatmood.hook

import dev.jev.wechatmood.support.ReportHeadingHarness
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ReplyReportHeadingTest {
    @Test fun allSixActionsKeepIdenticalPaddingHeightAndBaselineInEveryStatusCombination() {
        val source = File("src/main/java/dev/jev/wechatmood/hook/ReplyReportHeading.kt").readText()
        assertTrue(source.contains("private val actions = listOf(style, profile, report, history, more, close)"))
        for (density in listOf(1f, 2.75f)) for (fontScale in listOf(1f, 1.3f)) for (width in listOf(280, 360, 480)) {
            val h = ReportHeadingHarness(density, fontScale)
            h.measure(width)
            val before = h.actions.map { listOf(it.paddingLeft, it.paddingTop, it.paddingRight, it.paddingBottom, it.height, it.baseline) }
            val paddingCalls = h.actions.map { it.paddingCalls }
            assertEquals(listOf("口吻", "档案", "报告", "历史", "更多"), h.actions.take(5).map { it.text })
            assertTrue(h.actions.last().text.toString() in setOf("关闭", "×"))
            assertEquals(1, before.distinct().size)
            repeat(2) {
                for (generating in listOf(false, true)) for (unread in listOf(false, true)) {
                    h.status(generating, unread)
                    h.measure(width)
                    assertEquals(before, h.actions.map { listOf(it.paddingLeft, it.paddingTop, it.paddingRight, it.paddingBottom, it.height, it.baseline) })
                    assertEquals(paddingCalls, h.actions.map { it.paddingCalls })
                    assertEquals(generating, h.report.contentDescription.toString().contains("生成中"))
                    assertEquals(unread, h.report.contentDescription.toString().contains("有未读报告"))
                }
            }
        }
    }

    @Test fun badgesAndUnreadDotsOnlyDrawAndNeverOverlapTheNormalLabel() {
        val h = ReportHeadingHarness()
        h.measure(400)
        val paddingCalls = h.report.paddingCalls
        for (generating in listOf(false, true)) for (unread in listOf(false, true)) {
            h.status(generating, unread)
            val canvas = h.draw()
            assertEquals(if (generating) 1 else 0, canvas.badges.size)
            assertEquals(if (generating) listOf("生成中") else emptyList<String>(), canvas.texts.map { it.value })
            assertEquals(if (unread) 1 else 0, canvas.dots.size)
            if (generating) {
                val badge = canvas.badges.single()
                assertEquals(h.report.bottom.toFloat(), badge.bottom)
                assertEquals(h.report.right.toFloat(), badge.right)
                assertTrue(badge.top >= h.report.top + h.report.baseline + h.report.paint.fontMetrics.descent)
            }
            if (unread) {
                val dot = canvas.dots.single()
                assertEquals(h.report.top.toFloat(), dot.y - dot.radius)
                assertEquals(h.report.right.toFloat(), dot.x + dot.radius)
            }
            assertEquals(paddingCalls, h.report.paddingCalls)
        }
    }

    @Test fun busySubmissionAlsoKeepsTheReportBaselineAndIndicatorsOutOfMeasurement() {
        val h = ReportHeadingHarness()
        h.measure(360)
        val baseline = h.report.baseline
        h.status(generating = false, unread = true, busy = true)
        h.measure(360)
        assertEquals(baseline, h.report.baseline)
        assertEquals(1, h.draw().badges.size)
        val source = File("src/main/java/dev/jev/wechatmood/hook/ReplyReportHeading.kt").readText()
        val measure = source.substringAfter("override fun onMeasure(")
        assertFalse(measure.contains("generating") || measure.contains("unread"))
        val update = source.substringAfter("fun showStatus(").substringBefore("override fun dispatchDraw(")
        assertFalse(update.contains("setPadding(") || update.contains("layoutParams") || update.contains("textSize"))
    }
}
