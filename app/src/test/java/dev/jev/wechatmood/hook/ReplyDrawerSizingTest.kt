package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ReplyDrawerSizingTest {
    @Test fun `three compact home selectors fit a row on phone widths and degrade on narrow panels`() {
        assertEquals(3, ReplyDrawerSizing.columns(320f, 1f))
        assertEquals(3, ReplyDrawerSizing.columns(360f, 1f))
        assertEquals(3, ReplyDrawerSizing.columns(292f, 1f))
        assertEquals(2, ReplyDrawerSizing.columns(291f, 1f))
        assertEquals(2, ReplyDrawerSizing.columns(192f, 1f))
        assertEquals(1, ReplyDrawerSizing.columns(191f, 1f))
    }

    @Test fun `large fonts reserve readable width for each selector`() {
        assertEquals(2, ReplyDrawerSizing.columns(320f, 1.5f))
        assertEquals(2, ReplyDrawerSizing.columns(360f, 1.5f))
        assertEquals(3, ReplyDrawerSizing.columns(430f, 1.5f))
        assertEquals(1, ReplyDrawerSizing.columns(150f, 1.5f))
    }

    @Test fun `the three home selectors stay together when possible and wrap at narrow widths`() {
        val selectors = ReplyDrawerSizing.Selector.entries
        assertEquals(listOf(selectors), ReplyDrawerSizing.selectorRows(320f, 1f))
        assertEquals(listOf(selectors), ReplyDrawerSizing.selectorRows(360f, 1f))
        assertEquals(listOf(selectors.take(2), selectors.drop(2)), ReplyDrawerSizing.selectorRows(280f, 1f))
        assertEquals(selectors.map(::listOf), ReplyDrawerSizing.selectorRows(100f, 1f))
        assertEquals(listOf(selectors), ReplyDrawerSizing.selectorRows(430f, 1.5f))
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
        assertTrue(view.contains("mainPageContainer.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))"))
        assertTrue(view.contains("addView(region, LinearLayout.LayoutParams(-1, -2, 1f)"))
        assertEquals(3, Regex("isFillViewport = false").findAll(view).count())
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

    @Test fun `home swipe navigation starts on page one and switches both ways`() {
        val navigation = ReplyHomePageNavigation()
        assertEquals(ReplyHomePage.MAIN, navigation.current)
        assertEquals(ReplyHomePage.MAIN, navigation.pageAt(0, 360))
        assertEquals(ReplyHomePage.TOOLS, navigation.pageForSwipe(-14f))
        navigation.show(ReplyHomePage.TOOLS)
        assertEquals(ReplyHomePage.TOOLS, navigation.current)
        assertEquals(ReplyHomePage.TOOLS, navigation.pageAt(200, 360))
        assertEquals(ReplyHomePage.MAIN, navigation.pageForSwipe(14f))
        navigation.show(ReplyHomePage.MAIN)
        assertEquals(ReplyHomePage.MAIN, navigation.current)
        assertEquals(ReplyHomePage.MAIN, ReplyHomePageNavigation().current)
    }

    @Test fun `home placements contain each function once and keep requested controls on their page`() {
        assertTrue(ReplyHomeControlPlacement.main.intersect(ReplyHomeControlPlacement.tools).isEmpty())
        assertEquals(ReplyHomeControlPlacement.all,
            ReplyHomeControlPlacement.main + ReplyHomeControlPlacement.tools)
        assertTrue(ReplyHomeControlPlacement.main.containsAll(setOf(ReplyHomeControl.IDENTITY,
            ReplyHomeControl.THINKING, ReplyHomeControl.HISTORY, ReplyHomeControl.ROLE_BACKGROUND,
            ReplyHomeControl.INSTRUCTION, ReplyHomeControl.SAVE_ROLE, ReplyHomeControl.GENERATE_REPLY,
            ReplyHomeControl.FIND_TOPIC)))
        assertTrue(ReplyHomeControlPlacement.tools.containsAll(setOf(ReplyHomeControl.SEARCH,
            ReplyHomeControl.MEMORY_TIMELINE, ReplyHomeControl.KNOWLEDGE, ReplyHomeControl.VARIANTS,
            ReplyHomeControl.PHRASE_LIBRARY, ReplyHomeControl.SAVE_PHRASE)))

        val view = source("ReplyDrawerView")
        val selectors = view.substringAfter("val selectors =").substringBefore("val selectorGrid =")
        assertTrue(selectors.contains("listOf(rolePicker, effortButton, historyPicker)"))
        val toolsPage = view.substringAfter("toolsResults.addView(toolSection(\"找聊天内容\")")
            .substringBefore("scroll.addView(results)")
        for (control in listOf("conversationSearch", "memoryTimeline", "knowledgePicker", "variantButton", "phraseActions", "groupRolesEntry")) {
            assertTrue("$control belongs on the tools page", toolsPage.contains("toolsResults.addView($control"))
            assertEquals("$control occurs once on the tools page", 1,
                Regex("toolsResults\\.addView\\($control(?:[,\\)])").findAll(toolsPage).count())
        }
        for (control in listOf("conversationSearch", "memoryTimeline", "knowledgePicker", "variantButton", "phraseActions", "groupRolesEntry")) {
            assertFalse("$control must not also appear on the main page", view.contains("results.addView($control"))
        }
        for (control in listOf("rolePicker", "effortButton", "historyPicker")) {
            assertEquals("$control occurs once in the main selector grid", 1, Regex("listOf\\(rolePicker, effortButton, historyPicker\\)").findAll(selectors).count())
        }
        assertTrue(view.contains("listOf(roleToggle, instructionToggle)"))
        assertTrue(view.contains("listOf(saveIdentityButton, generateButton, topicButton)"))
        assertTrue(view.contains("buttonRow(phraseLibraryButton, savePhraseButton, height = 48, padding = 4)"))
        assertTrue(view.contains("mainPageContainer.addView(progress,"))
        assertTrue(view.contains("mainPageContainer.addView(footerActions,"))
        assertTrue(view.contains("mainPageContainer.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))"))
        assertTrue(view.contains("toolsPage.addView(toolsScroll, LinearLayout.LayoutParams(-1, -1))"))
        assertTrue(view.contains("mainPageTab.setOnClickListener { homePager.showPage(ReplyHomePage.MAIN) }"))
        assertTrue(view.contains("toolsPageTab.setOnClickListener { homePager.showPage(ReplyHomePage.TOOLS) }"))
    }

    @Test fun `three main selectors share one weighted row on a standard panel`() {
        val selectors = ReplyDrawerSizing.selectorRows(360f, 1f).single()
        assertEquals(listOf(ReplyDrawerSizing.Selector.IDENTITY, ReplyDrawerSizing.Selector.EFFORT,
            ReplyDrawerSizing.Selector.HISTORY), selectors)
        val view = source("ReplyDrawerView")
        val grid = view.substringAfter("val selectorGrid =").substringBefore("init { results.addView(selectorGrid")
        assertTrue(grid.contains("widthDp, resources.configuration.fontScale"))
        assertTrue(grid.contains("buttonRow(*row.map { selectors[it.ordinal] }.toTypedArray()"))
        val row = view.substringAfter("private fun buttonRow(").substringBefore("fun roleLabel()")
        assertTrue(row.contains("LinearLayout.LayoutParams(0, dp(height), 1f)"))
        val pager = source("ReplyHomePager")
        assertTrue(pager.contains("abs(distance) >= dp(14)"))
        assertTrue(pager.contains("override fun onInterceptTouchEvent(event: MotionEvent): Boolean"))
        assertTrue(pager.contains("if (event.actionMasked == MotionEvent.ACTION_DOWN) downX = event.x"))
    }

    @Test fun `both WeChat entry paths open the same drawer and the tool callbacks remain connected`() {
        val host = source("ReplyHostUi")
        val menu = source("HostUi")
        val row = source("ReplyPlusRow")
        val controller = source("ReplyDrawerController")
        assertTrue(host.contains("private val plusEntry = ReplyPlusRow(activity, createAnalysisControl) { open() }"))
        assertTrue(menu.contains("0 -> replyUi.open()"))
        assertTrue(host.contains("private fun openResolved("))
        assertTrue(host.contains("ReplyDrawerController(activity,"))
        assertTrue(controller.contains("conversationSearch.setOnClickListener"))
        assertTrue(controller.contains("memoryTimeline.setOnClickListener"))
        assertTrue(controller.contains("knowledgePicker.button.setOnClickListener"))
        assertTrue(controller.contains("phraseLibraryButton.setOnClickListener"))
        assertTrue(controller.contains("savePhraseButton.setOnClickListener"))
        assertTrue(row.contains("runCatching(open)"))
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
