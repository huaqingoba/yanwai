package dev.jev.wechatmood.hook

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

    @Test fun `heading shrinks all entry labels before replacing close with an icon`() {
        val widths = mapOf(ReportHeadingFormat.FULL to 336, ReportHeadingFormat.COMPACT to 316,
            ReportHeadingFormat.SMALL to 296, ReportHeadingFormat.ICON_CLOSE to 280)
        fun fit(innerWidth: Int) = ReportHeadingFormat.fitting(innerWidth, widths::getValue)
        assertEquals(ReportHeadingFormat.FULL, fit(360))
        assertEquals(ReportHeadingFormat.COMPACT, fit(320))
        assertEquals(ReportHeadingFormat.SMALL, fit(300))
        assertEquals("关闭", fit(300).close)
        assertEquals(ReportHeadingFormat.ICON_CLOSE, fit(280))
        assertEquals("×", fit(250).close)
        for (format in ReportHeadingFormat.entries) {
            org.junit.Assert.assertTrue(format.actionSp in 11f..13f)
        }
    }
}
