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

    @Test fun `compact tools keep two line height at normal and enlarged font sizes`() {
        assertEquals(44, ReplyDrawerSizing.toolControlHeight(.85f))
        assertEquals(44, ReplyDrawerSizing.toolControlHeight(1f))
        assertEquals(58, ReplyDrawerSizing.toolControlHeight(1.3f))
        assertEquals(66, ReplyDrawerSizing.toolControlHeight(1.5f))
        assertEquals(88, ReplyDrawerSizing.toolControlHeight(2f))
        assertTrue(ReplyDrawerSizing.TOOL_CONTROL_HEIGHT_DP < 48)
        assertTrue(ReplyDrawerSizing.TOOL_GAP_DP < ReplyDrawerSizing.CONTROL_GAP_DP)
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

    @Test fun `home grows for progress and results then shrinks after clearing without exceeding the cap`() {
        val available = 3000
        val contentAndExpectedHeights = listOf(560 to 560, 640 to 640, 1800 to 1800,
            4000 to 2850, 6000 to 2850, 560 to 560)
        for ((content, expected) in contentAndExpectedHeights) {
            assertEquals("HOME content=$content", expected,
                ReplyDrawerSizing.height(ReplyPage.HOME, available, content))
        }
    }

    @Test fun `short home content keeps the window at its natural height`() {
        val available = ReplyDrawerSizing.availableHeight(3168, 96, 72)
        val smallContent = 560
        assertTrue(smallContent < available)
        assertEquals(smallContent, ReplyDrawerSizing.height(ReplyPage.HOME, available, smallContent))
    }

    @Test fun `generated reply results expand the drawer and cap it near full height`() {
        assertEquals(880, ReplyDrawerSizing.height(ReplyPage.HOME, 1000, 560, expandResults = true))
        assertEquals(950, ReplyDrawerSizing.height(ReplyPage.HOME, 1000, 1200, expandResults = true))
        assertEquals(560, ReplyDrawerSizing.height(ReplyPage.HOME, 1000, 560))
        assertTrue(ReplyDrawerSizing.expandsResults(hasResult = true, hasTopicBatch = false))
        assertFalse(ReplyDrawerSizing.expandsResults(hasResult = true, hasTopicBatch = true))
        assertFalse(ReplyDrawerSizing.expandsResults(hasResult = false, hasTopicBatch = false))
        val view = source("ReplyDrawerView")
        assertTrue(view.contains("singlePageMode = momentsOnly"))
        assertTrue(view.contains("homePageDots.visibility = View.GONE"))
        assertTrue(view.contains("if (!momentsOnly) homePager.addPage(toolsPage)"))
        val controller = source("ReplyDrawerController")
        assertTrue(controller.contains("ReplyDrawerSizing.expandsResults(composition.result != null,"))
        assertTrue(controller.contains("ReplyDrawerSizing.windowHeight(page, screenHeight, bars.top, bars.bottom, fullscreen, expandedResults)"))
    }

    @Test fun `async render progress and clear request both window and body measurement`() {
        val controller = source("ReplyDrawerController")
        val controls = controller.substringAfter("private fun ReplyDrawerView.controls(")
            .substringBefore("private fun ReplyDrawerView.revealReply()")
        assertTrue(controls.contains("progress.showLoading("))
        assertTrue(controls.contains("body.requestLayout()"))
        assertTrue(controls.contains("fitWindow()"))
        assertTrue(controls.contains("body.postOnAnimation(fitAfterContentLayout)"))
        assertTrue(controller.contains("REPLY_DRAWER_WINDOW_FIT"))

        val generation = controller.substringAfter("private fun ReplyDrawerView.generate(")
            .substringBefore("fun open(): Boolean")
        val accepted = generation.indexOf("composition.accept(")
        val rendered = generation.indexOf("renderParts()", accepted)
        val revealed = generation.indexOf("revealReply()", rendered)
        val fitted = generation.indexOf("controls(false)", revealed)
        assertTrue(accepted >= 0 && rendered > accepted && revealed > rendered && fitted > revealed)

        val clear = controller.substringAfter("clearResults.setOnClickListener {")
            .substringBefore("saveIdentityButton.setOnClickListener")
        assertTrue(clear.indexOf("composition.clearResult()") < clear.indexOf("renderParts()"))
        assertTrue(clear.indexOf("renderParts()") < clear.indexOf("controls(false)"))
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
        assertTrue(fit.contains("ReplyDrawerSizing.windowHeight(page, screenHeight, bars.top, bars.bottom, fullscreen, expandedResults)"))
        assertTrue(fit.contains("drawer.setWindowHeightLimit(surfaceHeight)"))
        assertTrue(fit.contains("val windowHeight = if (fullscreen) ViewGroup.LayoutParams.MATCH_PARENT"))
        assertTrue(fit.contains("else if (page == ReplyPage.DETAIL) surfaceHeight"))
        assertTrue(fit.contains("else if (expandedResults) surfaceHeight"))
        assertTrue(fit.contains("else ViewGroup.LayoutParams.WRAP_CONTENT"))
        assertTrue(fit.contains("panelWindow.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, windowHeight)"))
        assertTrue(fit.contains("maxOf(bars.bottom, imeBottom, gestureBottom)"))
        assertTrue(controller.contains("drawerScope, ::ownsDrawer, openSettings, showEvidence, { fitWindow() }, ::setReportFullscreen, momentsOnly,"))
        assertTrue(controller.contains("live.momentsVisibleComments)"))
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
        assertTrue(body.contains("pageHost.navigation.current == ReplyPage.DETAIL || expandedResults"))
        assertTrue(body.contains("else View.MeasureSpec.AT_MOST"))
        assertTrue(body.contains("View.MeasureSpec.makeMeasureSpec(limit, mode)"))
        assertTrue(view.contains("body.addView(pageHost, LinearLayout.LayoutParams(-1, -2, 1f))"))
        assertTrue(view.contains("mainPageContainer.addView(scroll, LinearLayout.LayoutParams(-1, -2, 1f))"))
        assertTrue(view.contains("addView(region, LinearLayout.LayoutParams(-1, -2, 1f)"))
        assertEquals(3, Regex("isFillViewport = false").findAll(view).count())
        assertTrue(view.contains("val safeBottom = contentPaddingBottom + bottom"))
        assertTrue(source("ReplyPageHost").contains("addView(view, LayoutParams(-1, if (page == ReplyPage.DETAIL) -1 else -2))"))
    }

    @Test fun `home pager measures both natural pages and freezes the viewport while dragging`() {
        val pager = source("ReplyHomePager")
        assertTrue(pager.contains("orientation = LinearLayout.HORIZONTAL"))
        assertTrue(pager.contains("isFillViewport = false"))
        assertFalse(pager.contains("isFillViewport = true"))
        assertTrue(pager.contains("addView(rail, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))"))
        assertTrue(pager.contains("rail.addView(page, LinearLayout.LayoutParams(maxOf(width, 1), LayoutParams.WRAP_CONTENT))"))
        assertFalse(pager.contains("LayoutParams.MATCH_PARENT"))
        val measure = pager.substringAfter("override fun onMeasure(").substringBefore("override fun onSizeChanged(")
        assertTrue(measure.contains("super.onMeasure(widthMeasureSpec, heightMeasureSpec)"))
        assertTrue(measure.contains("pages.getOrNull(navigation.current.index)?.measuredHeight"))
        assertTrue(measure.contains("if (viewportHeight < 0 || alignOnLayout || !animationsAvailable())"))
        assertTrue(measure.contains("else if (!touching && (settling || viewportHeight != contentHeight))"))
        assertTrue(measure.contains("postOnAnimation(transition)"))
        assertFalse(measure.contains("navigation.pageAt") || measure.contains("scrollTo("))
        assertTrue(measure.contains("setMeasuredDimension(measuredWidth, resolveSize(viewportHeight, heightMeasureSpec))"))
        val showPage = pager.substringAfter("fun showPage(").substringBefore("override fun onMeasure(")
        assertTrue(showPage.contains("navigation.show(page)"))
        assertTrue(showPage.contains("requestLayout()"))
        assertFalse(showPage.contains("smoothScrollTo") || showPage.contains("scrollTo("))
        val view = source("ReplyDrawerView")
        assertTrue(view.contains("home.addView(homePager, LinearLayout.LayoutParams(-1, -2))"))
        assertFalse(view.contains("home.addView(homePager, LinearLayout.LayoutParams(-1, -2, 1f))"))
        assertTrue(view.contains("mainPageContainer.addView(scroll, LinearLayout.LayoutParams(-1, -2, 1f))"))
        assertTrue(view.contains("toolsPage.addView(toolsScroll, LinearLayout.LayoutParams(-1, -2))"))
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
            ReplyHomeControl.ANALYSIS_THINKING, ReplyHomeControl.MEMORY_THINKING,
            ReplyHomeControl.PHRASE_LIBRARY, ReplyHomeControl.SAVE_PHRASE, ReplyHomeControl.GROUP_ROLES)))

        val view = source("ReplyDrawerView")
        val selectors = view.substringAfter("val selectors =").substringBefore("val selectorGrid =")
        assertTrue(selectors.contains("listOf(rolePicker, effortButton, historyPicker)"))
        val toolsPage = view.substringAfter("val toolGap = dp(ReplyDrawerSizing.TOOL_GAP_DP)")
            .substringBefore("scroll.addView(results)")
        val phraseRow = view.substringAfter("val phraseActions = toolRow(").substringBefore(")")
            .split(", ")
        val toolRows = Regex("toolsResults\\.addView\\((?:toolRow\\(([^)]+)\\)|phraseActions),")
            .findAll(toolsPage).map { match ->
                match.groupValues[1].takeIf(String::isNotEmpty)?.split(", ") ?: phraseRow
            }.toList()
        assertEquals(listOf(
            listOf("conversationSearch", "memoryTimeline"),
            listOf("knowledgePicker", "variantButton"),
            listOf("analysisEffortButton", "memoryEffortButton"),
            listOf("phraseLibraryButton", "savePhraseButton"),
            listOf("groupRolesEntry")), toolRows)
        assertEquals(listOf(2, 2, 2, 2, 1), toolRows.map(List<String>::size))
        val tools = toolRows.flatten()
        assertEquals(ReplyHomeControlPlacement.tools.size, tools.size)
        assertEquals("every tool is mounted once", tools.size, tools.toSet().size)
        for (title in listOf("找聊天内容", "回复设置", "话术库")) {
            assertTrue("$title stays on the tools page", toolsPage.contains("toolSection(\"$title\")"))
        }
        for (control in tools + "phraseActions") {
            assertFalse("$control must not also appear on the main page", view.contains("results.addView($control"))
        }
        for (control in listOf("rolePicker", "effortButton", "historyPicker")) {
            assertEquals("$control occurs once in the main selector grid", 1, Regex("listOf\\(rolePicker, effortButton, historyPicker\\)").findAll(selectors).count())
        }
        assertTrue(view.contains("listOf(roleToggle, instructionToggle)"))
        assertTrue(view.contains("listOf(saveIdentityButton, generateButton, topicButton)"))
        assertTrue(view.contains("val phraseActions = toolRow(phraseLibraryButton, savePhraseButton)"))
        assertTrue(view.contains("mainPageContainer.addView(progress,"))
        assertTrue(view.contains("mainPageContainer.addView(footerActions,"))
        assertTrue(view.contains("mainPageContainer.addView(scroll, LinearLayout.LayoutParams(-1, -2, 1f))"))
        assertTrue(view.contains("toolsPage.addView(toolsScroll, LinearLayout.LayoutParams(-1, -2))"))
        assertTrue(view.contains("mainPageDot.setOnClickListener { homePager.showPage(ReplyHomePage.MAIN) }"))
        assertTrue(view.contains("toolsPageDot.setOnClickListener { homePager.showPage(ReplyHomePage.TOOLS) }"))
    }

    @Test fun `tool cells wrap and autosize complete labels including the clickable knowledge picker`() {
        val view = source("ReplyDrawerView")
        val row = view.substringAfter("private fun toolRow(").substringBefore("private fun homePageDot(")
        assertTrue(row.contains("isBaselineAligned = false"))
        assertTrue(row.contains("ReplyDrawerSizing.toolControlHeight(resources.configuration.fontScale)"))
        assertTrue(row.contains("if (control is ReplyKnowledgePicker) control.button else control as TextView"))
        assertTrue(row.contains("button.minHeight = height"))
        assertTrue(row.contains("button.includeFontPadding = false"))
        assertTrue(row.contains("button.setSingleLine(false)"))
        assertTrue(row.contains("button.maxLines = 2"))
        assertTrue(row.contains("button.ellipsize = null"))
        assertTrue(row.contains("button.setHorizontallyScrolling(false)"))
        assertTrue(row.contains("button.setPadding(dp(6), dp(3), dp(6), dp(3))"))
        assertTrue(row.contains("button.setAutoSizeTextTypeUniformWithConfiguration(10, 13, 1, TypedValue.COMPLEX_UNIT_SP)"))
        assertTrue(row.contains("button.layoutParams = FrameLayout.LayoutParams(-1, -1)"))
        assertTrue(row.contains("LinearLayout.LayoutParams(0, height, 1f)"))
        assertTrue(row.contains("if (index > 0) marginStart = dp(ReplyDrawerSizing.TOOL_GAP_DP)"))
        assertFalse(row.contains("setOnClickListener") || row.contains(".tag =") || row.contains(".text ="))
        for (tag in listOf("reply_conversation_search", "reply_memory_timeline", "reply_group_roles",
            "reply_effort", "reply_analysis_effort", "reply_memory_effort")) {
            assertEquals("$tag stays attached once", 1, Regex("\\.tag = \"$tag\"").findAll(view).count())
        }
    }

    @Test fun `home page dots replace text tabs with compact accessible touch targets`() {
        val view = source("ReplyDrawerView")
        assertFalse(Regex("(?:回复|工具) · [12] / 2").containsMatchIn(view))
        assertTrue(view.contains("val mainPageDot = homePageDot(\"reply_home_page_dot_1\", 12)"))
        assertTrue(view.contains("val toolsPageDot = homePageDot(\"reply_home_page_dot_2\", -12)"))
        assertEquals(2, Regex("val \\w+PageDot = homePageDot\\(").findAll(view).count())
        val dots = view.substringAfter("private fun homePageDot(").substringBefore("private fun updateHomePageDots(")
        assertTrue(dots.contains("isClickable = true"))
        assertTrue(dots.contains("isFocusable = true"))
        assertTrue(dots.contains("importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES"))
        assertTrue(dots.contains("importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO"))
        assertTrue(dots.contains("background = null"))
        assertTrue(dots.contains("gravity = Gravity.CENTER"))
        assertEquals(2, Regex("LinearLayout.LayoutParams\\(dp\\(40\\), dp\\(36\\)\\)").findAll(dots).count())
        assertFalse(dots.contains("action(") || dots.contains("TextView("))
        val placement = view.indexOf("home.addView(homePageDots, LinearLayout.LayoutParams(-1, dp(36)))")
        assertTrue(placement in 0 until view.indexOf("home.addView(homePager,"))
    }

    @Test fun `home page dots preview intermediate swipe positions without committing page height`() {
        val view = source("ReplyDrawerView")
        val update = view.substringAfter("private fun updateHomePageDots(").substringBefore("private fun toolSection(")
        assertTrue(update.contains("mainPageDot to ReplyHomePage.MAIN, toolsPageDot to ReplyHomePage.TOOLS"))
        assertTrue(update.contains("val selected = dotPage == page"))
        assertTrue(update.contains("dot.isSelected = selected"))
        assertTrue(update.contains("dot.contentDescription ="))
        assertTrue(update.contains("当前页") && update.contains("点击切换"))
        assertTrue(update.contains("dp(if (selected) 8 else 6)"))
        assertTrue(update.contains("shape = GradientDrawable.OVAL"))
        assertTrue(update.contains("setColor(if (selected) theme.accent else Color.TRANSPARENT)"))
        assertTrue(update.contains("if (!selected) setStroke(dp(1).coerceAtLeast(1), theme.muted)"))
        assertTrue(update.contains("ReplyHomePager(activity, ::updateHomePageDots, singlePageMode = momentsOnly)"))
        assertTrue(view.contains("homePager.showPage(ReplyHomePage.MAIN, smooth = false)"))
        val pager = source("ReplyHomePager")
        val click = pager.substringAfter("fun showPage(").substringBefore("override fun onMeasure(")
        assertTrue(click.indexOf("navigation.show(page)") in 0 until click.indexOf("onPageChanged(page)"))
        val scroll = pager.substringAfter("setOnScrollChangeListener").substringBefore("override fun onInterceptTouchEvent(")
        assertTrue(scroll.contains("if (touching) onPageChanged(navigation.pageAt(x, pageWidth))"))
        val navigation = ReplyHomePageNavigation()
        assertEquals(ReplyHomePage.TOOLS, navigation.pageAt(200, 360))
        assertEquals("the tools page is only previewed, so measured page remains main", ReplyHomePage.MAIN, navigation.current)
        navigation.show(ReplyHomePage.TOOLS)
        assertEquals(ReplyHomePage.TOOLS, navigation.current)
        navigation.show(ReplyHomePage.MAIN)
        for (width in listOf(180, 360, 640)) {
            for ((x, expected) in listOf(0 to ReplyHomePage.MAIN, (width / 2 - 1) to ReplyHomePage.MAIN,
                (width / 2) to ReplyHomePage.TOOLS, width to ReplyHomePage.TOOLS, 0 to ReplyHomePage.MAIN)) {
                assertEquals(expected, navigation.pageAt(x, width))
                assertEquals("preview does not commit $expected at x=$x", ReplyHomePage.MAIN, navigation.current)
            }
        }
    }

    @Test fun `transition expands before sliding and collapses after the destination is fully visible`() {
        val startX = 0
        val endX = 360
        val mainHeight = 560
        val toolsHeight = 720
        for ((fraction, expected) in listOf(0f to 560, .25f to 600, .5f to 640, .75f to 680, 1f to 720)) {
            assertEquals("expand fraction=$fraction", expected,
                ReplyHomePageTransitionFrame.at(mainHeight, toolsHeight, fraction))
        }
        for ((fraction, expected) in listOf(0f to 0, .25f to 90, .5f to 180, .75f to 270, 1f to 360)) {
            assertEquals("slide fraction=$fraction", expected,
                ReplyHomePageTransitionFrame.at(startX, endX, fraction))
        }
        for ((fraction, expected) in listOf(0f to 720, .25f to 680, .5f to 640, .75f to 600, 1f to 560)) {
            assertEquals("collapse fraction=$fraction", expected,
                ReplyHomePageTransitionFrame.at(toolsHeight, mainHeight, fraction))
        }
        val pager = source("ReplyHomePager")
        val end = pager.substringAfter("override fun onSizeChanged(").substringBefore("private fun animationsAvailable()")
        assertFalse("a height-only frame cannot reset the scroll position", end.contains("showPage(navigation.current, smooth = false)"))
        assertTrue(end.contains("if (width != oldWidth) super.onSizeChanged(width, height, oldWidth, oldHeight)"))
        val frame = pager.substringAfter("internal object ReplyHomePageTransitionFrame").substringBefore("/** Stateless-per-drawer")
        assertTrue(frame.contains("(start + (end - start) * fraction).roundToInt()"))
        val transition = pager.substringAfter("private fun startTransition()").substringBefore("private fun stopTransition()")
        assertTrue(transition.contains("val safeRailHeight = if (scrollX != targetX) maxOf(contentHeight, otherHeight) else contentHeight"))
        assertTrue(transition.contains("viewportHeight < safeRailHeight -> TransitionPhase.EXPAND"))
        assertTrue(transition.contains("scrollX != targetX -> TransitionPhase.SLIDE"))
        assertTrue(transition.contains("viewportHeight != contentHeight -> TransitionPhase.COLLAPSE"))
        assertTrue(transition.contains("if (phase == TransitionPhase.SLIDE) scrollTo(frameX, 0)"))
        assertTrue(transition.contains("viewportHeight = frameHeight"))
        assertTrue(transition.contains("duration = 240L"))
    }

    @Test fun `gesture settlement is the only swipe target commit and cancels competing native flings`() {
        val pager = source("ReplyHomePager")
        val touch = pager.substringAfter("override fun dispatchTouchEvent(").substringBefore("override fun onInterceptTouchEvent(")
        assertTrue(touch.contains("touching = true"))
        assertTrue(touch.contains("stopTransition()"))
        assertTrue(touch.contains("super.dispatchTouchEvent(event)"))
        assertTrue(touch.contains("touching = false"))
        assertTrue(touch.contains("showPage(target)"))
        assertTrue(touch.contains("if (horizontalGesture)"))
        assertTrue(touch.contains("else if (settling || viewportHeight != contentHeight) requestLayout()"))
        assertFalse(touch.substringBefore("stopTransition()").contains("settling = false"))
        assertTrue(pager.contains("override fun fling(velocityX: Int) = Unit"))
        val intercept = pager.substringAfter("override fun onInterceptTouchEvent(").substringBefore("// The release animation")
        assertTrue(intercept.contains("if (event.actionMasked == MotionEvent.ACTION_MOVE && intercepted) horizontalGesture = true"))
        val preview = pager.substringAfter("fun pageAt(").substringBefore("fun pageForSwipe(")
        assertFalse("previewing a page must not trigger a height remeasure", preview.contains("current ="))
        val show = pager.substringAfter("fun showPage(").substringBefore("override fun onMeasure(")
        assertTrue(show.indexOf("navigation.show(page)") < show.indexOf("requestLayout()"))
        assertTrue(show.contains("settling = smooth && animationsAvailable()"))
        assertFalse(show.contains("smoothScrollTo") || show.contains("scrollTo("))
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
