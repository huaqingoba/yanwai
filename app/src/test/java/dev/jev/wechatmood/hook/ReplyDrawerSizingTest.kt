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
        assertEquals(3000, ReplyDrawerSizing.availableHeight(3168, 96, 72))
        assertEquals(1704, ReplyDrawerSizing.availableHeight(1920, 72, 144))
        assertEquals(800, ReplyDrawerSizing.availableHeight(800, 0, 0))
        assertEquals(0, ReplyDrawerSizing.availableHeight(100, 60, 60))
    }

    @Test fun `only detail fills all available height regardless of content length`() {
        for (available in listOf(0, 300, 800, 1704, 3000)) {
            for (content in listOf(0, 360, 560, 4000)) {
                assertEquals(available, ReplyDrawerSizing.height(ReplyPage.DETAIL, available, content))
            }
        }
    }

    @Test fun `every other page keeps short content at its natural height`() {
        for (page in ReplyPage.entries.filter { it != ReplyPage.DETAIL }) {
            for (content in listOf(0, 1, 360, 560, 720, 950)) {
                assertEquals("$page content=$content", content, ReplyDrawerSizing.height(page, 1000, content))
            }
        }
    }

    @Test fun `every other page caps overflowing content at ninety five percent`() {
        for (page in ReplyPage.entries.filter { it != ReplyPage.DETAIL }) {
            for ((available, cap) in listOf(0 to 0, 1 to 0, 101 to 95, 200 to 190, 300 to 285,
                500 to 475, 1000 to 950, 3000 to 2850)) {
                assertEquals("$page available=$available", cap, ReplyDrawerSizing.height(page, available, 4000))
            }
        }
    }

    @Test fun `detail return and reopening restore the destination page height`() {
        val available = ReplyDrawerSizing.availableHeight(3168, 96, 72)
        val navigation = ReplyPageNavigation()
        fun height(content: Int) = ReplyDrawerSizing.height(navigation.current, available, content)
        repeat(20) {
            assertEquals(560, height(560))
            navigation.open(ReplyPage.DETAIL)
            assertEquals(3000, height(560))
            navigation.open(ReplyPage.HISTORY)
            assertEquals(360, height(360))
            navigation.open(ReplyPage.DETAIL)
            assertTrue(navigation.back())
            assertEquals(560, height(560))
        }
        navigation.open(ReplyPage.DETAIL)
        val reopened = ReplyPageNavigation()
        assertEquals(ReplyPage.HOME, reopened.current)
        assertEquals(560, ReplyDrawerSizing.height(reopened.current, available, 560))
    }

    @Test fun `window is sized before first show and follows current bounds and insets`() {
        val controller = source("ReplyDrawerController")
        val fit = controller.substringAfter("private fun fitWindow(").substringBefore("private fun variantCount(")
        assertTrue(fit.contains("currentWindowMetrics"))
        assertTrue(fit.contains("getWindowVisibleDisplayFrame"))
        assertTrue(fit.contains("getInsetsIgnoringVisibility"))
        assertTrue(fit.contains("val page = drawer.pageHost.navigation.current"))
        assertTrue(fit.contains("ReplyDrawerSizing.windowHeight(page, screenHeight, bars.top, bars.bottom, fullscreen)"))
        assertTrue(fit.contains("drawer.setWindowHeightLimit(surfaceHeight)"))
        assertTrue(fit.contains("val windowHeight = if (fullscreen) ViewGroup.LayoutParams.MATCH_PARENT"))
        assertTrue(fit.contains("else if (page == ReplyPage.DETAIL) surfaceHeight"))
        assertTrue(fit.contains("else ViewGroup.LayoutParams.WRAP_CONTENT"))
        assertTrue(fit.contains("panelWindow.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, windowHeight)"))
        assertTrue(fit.contains("maxOf(bars.bottom, imeBottom, gestureBottom)"))
        assertTrue(controller.contains("drawerScope, ::ownsDrawer, openSettings, showEvidence, { fitWindow() }, ::setReportFullscreen)"))
        val opening = controller.substringAfter("fun open(): Boolean")
        assertTrue(opening.indexOf("fitWindow()") in 0 until opening.indexOf("window.show()"))
        assertTrue(opening.contains("WindowCompat.setDecorFitsSystemWindows(this, false)"))
        assertTrue(opening.contains("show(WindowInsetsCompat.Type.systemBars())"))
        assertTrue(opening.contains("setOnApplyWindowInsetsListener(body)"))
        assertTrue(opening.contains("addOnLayoutChangeListener(hostLayoutListener)"))
        assertTrue(controller.substringAfter("private fun close()").contains("removeOnLayoutChangeListener(hostLayoutListener)"))
    }

    @Test fun fullscreenUsesCurrentScreenBoundsAndNormalDetailsKeepTheExistingStatusOffset() {
        for ((screen, status, navigation) in listOf(Triple(3168, 96, 72), Triple(1920, 72, 144),
            Triple(800, 0, 0), Triple(800, 48, 24), Triple(0, 0, 0))) {
            assertEquals(screen, ReplyDrawerSizing.windowHeight(ReplyPage.DETAIL, screen, status, navigation, true))
            assertEquals(screen - status, ReplyDrawerSizing.windowHeight(ReplyPage.DETAIL, screen, status, navigation, false))
            for (page in ReplyPage.entries.filter { it != ReplyPage.DETAIL }) {
                val normal = ReplyDrawerSizing.height(page, screen - status - navigation, screen) + navigation
                assertEquals(normal, ReplyDrawerSizing.windowHeight(page, screen, status, navigation, true))
                assertEquals(normal, ReplyDrawerSizing.windowHeight(page, screen, status, navigation, false))
            }
        }
    }

    @Test fun `body caps compact pages and only detail fills its viewport`() {
        val view = source("ReplyDrawerView")
        val body = view.substringAfter("val body =").substringBefore("private val contentPaddingLeft")
        assertTrue(body.contains("minOf(windowHeightLimit, View.MeasureSpec.getSize(heightMeasureSpec))"))
        assertTrue(body.contains("if (pageHost.navigation.current == ReplyPage.DETAIL) View.MeasureSpec.EXACTLY"))
        assertTrue(body.contains("else View.MeasureSpec.AT_MOST"))
        assertTrue(body.contains("View.MeasureSpec.makeMeasureSpec(limit, mode)"))
        assertTrue(view.contains("body.addView(pageHost, LinearLayout.LayoutParams(-1, -2, 1f))"))
        assertTrue(view.contains("home.addView(scroll, LinearLayout.LayoutParams(-1, -2, 1f))"))
        assertTrue(view.contains("addView(region, LinearLayout.LayoutParams(-1, -2, 1f)"))
        assertEquals(2, Regex("isFillViewport = false").findAll(view).count())
        assertTrue(view.contains("val safeBottom = contentPaddingBottom + bottom"))
        assertTrue(source("ReplyPageHost").contains("addView(view, LayoutParams(-1, if (page == ReplyPage.DETAIL) -1 else -2))"))
    }

    @Test fun `page switches resize synchronously before revealing retained content`() {
        val show = source("ReplyDrawerView").substringAfter("fun showPage(").substringBefore("fun secondaryPage(")
        assertTrue(show.contains("pageHost.show(page) {"))
        assertTrue(show.contains("fitWindow()"))
        assertTrue(show.indexOf("updatePageWidth()") < show.indexOf("fitWindow()"))
        assertFalse(show.contains("post") || show.contains("delay(") || show.contains("dismiss("))
        val hostShow = source("ReplyPageHost").substringAfter("fun show(").substringBefore("private fun display(")
        assertTrue(hostShow.indexOf("navigation.open(page)") in 0 until hostShow.indexOf("beforeDisplay()"))
        assertTrue(hostShow.indexOf("beforeDisplay()") in 0 until hostShow.indexOf("display(page)"))
        assertFalse(hostShow.contains("post") || hostShow.contains("removeView"))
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
