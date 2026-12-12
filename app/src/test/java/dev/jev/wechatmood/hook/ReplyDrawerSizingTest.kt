package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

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

    @Test fun `content height excludes runtime status and navigation insets`() {
        assertEquals(3000, ReplyDrawerSizing.height(3168, 96, 72))
        assertEquals(1704, ReplyDrawerSizing.height(1920, 72, 144))
        assertEquals(800, ReplyDrawerSizing.height(800, 0, 0))
        assertEquals(0, ReplyDrawerSizing.height(100, 60, 60))
    }

    @Test fun `window is sized before first show and follows current bounds and insets`() {
        val controller = source("ReplyDrawerController")
        val fit = controller.substringAfter("private fun fitWindow(").substringBefore("private fun variantCount(")
        assertFalse(fit.contains("WRAP_CONTENT"))
        assertTrue(fit.contains("currentWindowMetrics"))
        assertTrue(fit.contains("getWindowVisibleDisplayFrame"))
        assertTrue(fit.contains("getInsetsIgnoringVisibility"))
        assertTrue(fit.contains("ReplyDrawerSizing.height(screenHeight, bars.top, bars.bottom)"))
        assertTrue(fit.contains("val windowHeight = contentHeight + bars.bottom"))
        assertTrue(fit.contains("panelWindow.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, windowHeight)"))
        assertTrue(fit.contains("maxOf(bars.bottom, imeBottom)"))
        val opening = controller.substringAfter("fun open(): Boolean")
        assertTrue(opening.indexOf("fitWindow()") in 0 until opening.indexOf("window.show()"))
        assertTrue(opening.contains("WindowCompat.setDecorFitsSystemWindows(this, false)"))
        assertTrue(opening.contains("show(WindowInsetsCompat.Type.systemBars())"))
        assertTrue(opening.contains("setOnApplyWindowInsetsListener(body)"))
        assertTrue(opening.contains("addOnLayoutChangeListener(hostLayoutListener)"))
        assertTrue(controller.substringAfter("private fun close()").contains("removeOnLayoutChangeListener(hostLayoutListener)"))
    }

    @Test fun `body and page viewports fill the window while widgets keep natural heights`() {
        val view = source("ReplyDrawerView")
        val body = view.substringAfter("val body =").substringBefore("private val contentPaddingLeft")
        assertTrue(body.contains("View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)"))
        assertFalse(body.contains("AT_MOST") || body.contains("ReplyDrawerSizing.height"))
        assertTrue(view.contains("body.addView(pageHost, LinearLayout.LayoutParams(-1, 0, 1f))"))
        assertTrue(view.contains("home.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))"))
        assertTrue(view.contains("addView(region, LinearLayout.LayoutParams(-1, 0, 1f)"))
        assertEquals(2, Regex("isFillViewport = false").findAll(view).count())
        assertTrue(view.contains("val safeBottom = contentPaddingBottom + bottom"))
        assertTrue(source("ReplyPageHost").contains("addView(view, LayoutParams(-1, -1))"))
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

    private fun source(name: String) = File("src/main/java/dev/jev/wechatmood/hook/$name.kt").readText()
}
