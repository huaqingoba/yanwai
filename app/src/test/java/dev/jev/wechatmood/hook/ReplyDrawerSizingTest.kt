package dev.jev.wechatmood.hook

import dev.jev.wechatmood.report.ReportRange
import org.junit.Assert.assertEquals
import org.junit.Test

class ReplyDrawerSizingTest {
    @Test fun `compact content keeps its natural height without adding empty space`() {
        assertEquals(360, ReplyDrawerSizing.height(1000, 360))
        assertEquals(560, ReplyDrawerSizing.height(1000, 560))
    }

    @Test fun `short window retains room above drawer`() {
        assertEquals(475, ReplyDrawerSizing.height(500, 560))
        assertEquals(285, ReplyDrawerSizing.height(300, 360))
        assertEquals(190, ReplyDrawerSizing.height(200, 560))
    }

    @Test fun `folding content shrinks a tall drawer while overflow remains capped`() {
        assertEquals(1900, ReplyDrawerSizing.height(2000, 2400))
        assertEquals(720, ReplyDrawerSizing.height(2000, 720))
    }

    @Test fun `report heading keeps the longest fitting labels and always offers close`() {
        // Supply measured row widths independent of any particular Android font.
        val widths = mapOf(ReportHeadingFormat.FULL to 336, ReportHeadingFormat.NARROW to 328,
            ReportHeadingFormat.ICON_CLOSE to 316, ReportHeadingFormat.SHORT to 252)
        fun fit(screenWidth: Int) = ReportHeadingFormat.fitting(screenWidth - 2 * 16, widths::getValue)

        val custom = requireNotNull(ReportRange.custom("5000"))
        assertEquals(ReportHeadingFormat.FULL, fit(400))
        val narrow = fit(360)
        assertEquals(16f, narrow.titleSp, 0f)
        assertEquals(listOf("生成报告", "范围:5000条▾", "关闭"), listOf(narrow.generate, narrow.rangeLabel(custom), narrow.close))
        assertEquals(ReportHeadingFormat.ICON_CLOSE, fit(359))
        for (screenWidth in listOf(320, 260)) {
            val short = fit(screenWidth)
            assertEquals(listOf("生成", "5000条▾", "×"), listOf(short.generate, short.rangeLabel(custom), short.close))
            assertEquals("全部▾", short.rangeLabel(ReportRange.restore("all", 100)))
        }
    }
}
