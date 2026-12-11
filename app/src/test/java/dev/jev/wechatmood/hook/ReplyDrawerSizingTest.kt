package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Test

class ReplyDrawerSizingTest {
    @Test fun `four readable selectors require 504dp before using a single row`() {
        assertEquals(2, ReplyDrawerSizing.columns(320f, 1f))
        assertEquals(2, ReplyDrawerSizing.columns(360f, 1f))
        assertEquals(2, ReplyDrawerSizing.columns(503f, 1f))
        assertEquals(1, ReplyDrawerSizing.columns(504f, 1f))
        assertEquals(1, ReplyDrawerSizing.columns(600f, 1f))
    }

    @Test fun `large fonts reserve readable width for each selector`() {
        assertEquals(2, ReplyDrawerSizing.columns(320f, 1.5f))
        assertEquals(2, ReplyDrawerSizing.columns(360f, 1.5f))
        assertEquals(2, ReplyDrawerSizing.columns(600f, 1.5f))
        assertEquals(1, ReplyDrawerSizing.columns(744f, 1.5f))
    }

    @Test fun `narrow rows pair identity with history and effort with variants`() {
        val selectors = ReplyDrawerSizing.Selector.entries
        for (width in listOf(320f, 360f)) {
            for (scale in listOf(1f, 1.5f)) {
                assertEquals(listOf(selectors.take(2), selectors.drop(2)), ReplyDrawerSizing.selectorRows(width, scale))
            }
        }
        assertEquals(listOf(selectors), ReplyDrawerSizing.selectorRows(600f, 1f))
    }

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
