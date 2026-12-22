package dev.jev.wechatmood.hook

import dev.jev.wechatmood.reply.ReplyComposition
import dev.jev.wechatmood.reply.ReplyContext
import dev.jev.wechatmood.reply.ReplyIdentitySetting
import dev.jev.wechatmood.reply.ReplyMessage
import dev.jev.wechatmood.reply.ReplyRelationship
import dev.jev.wechatmood.reply.ReplySuggestion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ReplyDrawerSizingTest {
    @Test fun `drawer height animation is limited to pixel content changes`() {
        for (reason in listOf(ReplyDrawerHeightReason.RESULT, ReplyDrawerHeightReason.PAGE,
            ReplyDrawerHeightReason.CONTENT, ReplyDrawerHeightReason.OTHER)) {
            assertTrue("$reason should animate a changed pixel target",
                ReplyDrawerHeightTransition.shouldAnimate(520, 2857, reason, imeVisible = false,
                    detailFullscreen = false))
        }
        assertFalse(ReplyDrawerHeightTransition.shouldAnimate(520, 2857, ReplyDrawerHeightReason.OPEN, false, false))
        assertFalse(ReplyDrawerHeightTransition.shouldAnimate(520, 2857, ReplyDrawerHeightReason.IME, false, false))
        assertFalse(ReplyDrawerHeightTransition.shouldAnimate(520, 2857, ReplyDrawerHeightReason.CONTENT, true, false))
        assertFalse(ReplyDrawerHeightTransition.shouldAnimate(520, 2857, ReplyDrawerHeightReason.PAGE, false, true))
        assertFalse(ReplyDrawerHeightTransition.shouldAnimate(520, 2857, ReplyDrawerHeightReason.PAGE,
            false, false, homeTransitionSettling = true))
        assertFalse(ReplyDrawerHeightTransition.shouldAnimate(520, 520, ReplyDrawerHeightReason.CONTENT, false, false))
        assertFalse(ReplyDrawerHeightTransition.shouldAnimate(1490, 1489, ReplyDrawerHeightReason.PAGE, false, false))
        assertEquals(520, ReplyDrawerHeightTransition.fromHeight(-2, 520))
        assertEquals(1, ReplyDrawerHeightTransition.fromHeight(-2, 0))
        assertEquals(-2, ReplyDrawerHeightTransition.diagnosticHeight(-2, 520))
        assertEquals(2857, ReplyDrawerHeightTransition.diagnosticHeight(-1, 2857))
        assertEquals(180L, ReplyDrawerHeightTransition.DURATION_MS)
    }

    @Test fun `opening fit remains non animated until initial content has settled`() {
        val opening = ReplyDrawerOpeningFit()
        opening.begin(1_000)
        assertTrue(opening.pending)
        assertEquals(300L, opening.remainingDelay(1_000))
        opening.firstLayout()
        assertFalse(opening.finishIfStable(1_301, initialContentLoading = true, fitQueued = false))
        opening.contentChanged(1_500)
        assertEquals(32L, opening.remainingDelay(1_500))
        assertFalse(opening.finishIfStable(1_532, initialContentLoading = false, fitQueued = true))
        assertTrue(opening.finishIfStable(1_532, initialContentLoading = false, fitQueued = false))
        assertFalse(opening.pending)
    }

    @Test fun `opening period is left immediately after the user interacts`() {
        val opening = ReplyDrawerOpeningFit()
        opening.begin(0)
        opening.firstLayout()
        opening.end()
        assertFalse(opening.pending)
        assertTrue(ReplyDrawerHeightTransition.shouldAnimate(520, 900, ReplyDrawerHeightReason.CONTENT,
            imeVisible = false, detailFullscreen = false, openingFitPending = opening.pending))
    }

    @Test fun `content and window height measures synchronously follow content without starting a pager transition`() {
        assertEquals(ReplyHomeMeasureAction.SYNC_CONTENT,
            ReplyHomeMeasurePolicy.action(initializing = false, settling = false, preparing = false,
                touching = false, hasAnimator = false, windowHeightAnimating = false))
        assertEquals(ReplyHomeMeasureAction.SYNC_CONTENT,
            ReplyHomeMeasurePolicy.action(initializing = false, settling = true, preparing = false,
                touching = false, hasAnimator = false, windowHeightAnimating = true))
        assertEquals(ReplyHomeMeasureAction.START_PAGE_TRANSITION,
            ReplyHomeMeasurePolicy.action(initializing = false, settling = true, preparing = false,
                touching = false, hasAnimator = false, windowHeightAnimating = false))
        assertEquals(ReplyHomeMeasureAction.KEEP_VIEWPORT,
            ReplyHomeMeasurePolicy.action(initializing = false, settling = true, preparing = false,
                touching = true, hasAnimator = false, windowHeightAnimating = false))
        assertEquals(ReplyHomeMeasureAction.KEEP_VIEWPORT,
            ReplyHomeMeasurePolicy.action(initializing = false, settling = true, preparing = false,
                touching = false, hasAnimator = true, windowHeightAnimating = true,
                homeWindowHeightAnimating = true))
        assertEquals(ReplyHomeMeasureAction.START_PAGE_TRANSITION,
            ReplyHomeMeasurePolicy.action(initializing = false, settling = true, preparing = false,
                touching = false, hasAnimator = false, windowHeightAnimating = true,
                homeWindowHeightAnimating = true))
    }

    @Test fun `home page height transition targets the destination without a reserve or settle height`() {
        val main = ReplyDrawerSizing.homeTransitionFitMode(ReplyHomePage.MAIN,
            hasResult = true, hasTopicBatch = false)
        val tools = ReplyDrawerSizing.homeTransitionFitMode(ReplyHomePage.TOOLS,
            hasResult = true, hasTopicBatch = false)
        assertTrue(main.expandedResults)
        assertFalse(tools.expandedResults)
        for (transition in listOf(ReplyHomeWindowHeightTransition(2857, 2485),
            ReplyHomeWindowHeightTransition(2485, 2857))) {
            assertEquals(transition.from, transition.heightAt(0f))
            assertEquals(transition.target, transition.heightAt(1f))
            assertTrue(transition.needsAnimation)
            assertTrue(transition.isSettled(transition.heightAt(1f)))
        }
        assertEquals(240L, ReplyHomeWindowHeightTransition.DURATION_MS)
    }

    @Test fun `home transition envelope keeps body background clip and touch geometry aligned`() {
        for (transition in listOf(ReplyHomeWindowHeightTransition(1420, 2335),
            ReplyHomeWindowHeightTransition(2335, 1420))) {
            val envelope = transition.envelopeHeight
            for (index in 0..60) {
                val fraction = index / 60f
                val windowHeight = transition.heightAt(fraction)
                val frame = ReplyHomeWindowFrame.at(windowHeight, envelope)
                assertEquals(windowHeight, frame.windowHeight)
                assertEquals(windowHeight, frame.clipHeight)
                assertTrue(frame.backgroundHeight >= frame.windowHeight)
                assertEquals(frame.backgroundHeight.toFloat(), frame.visibleBottom, 0f)
                assertTrue(frame.containsTouch(frame.translationY + frame.clipHeight / 2f))
                assertFalse(frame.containsTouch(frame.translationY - 1f))
                assertFalse(frame.containsTouch(frame.visibleBottom))

                val chromeHeight = 608
                val visiblePageHeight = transition.viewportHeightAt(chromeHeight, fraction)
                val viewport = ReplyHomeViewportFrame.at(chromeHeight, visiblePageHeight,
                    visiblePageHeight, envelope)
                assertEquals(windowHeight, viewport.visibleBodyHeight)
                assertEquals(windowHeight, viewport.clipHeight)
                assertTrue(viewport.visibleBodyHeight <= envelope)
            }
        }
    }

    @Test fun `home transition changes the window once and keeps frame updates inside the root`() {
        val controller = source("ReplyDrawerController")
        val frame = controller.substringAfter("private fun applyHomeTransitionFrame(")
            .substringBefore("private fun refreshUsageEstimate()")
        assertFalse(frame.contains("panelWindow.setLayout("))
        val fit = controller.substringAfter("private fun fitWindow(")
            .substringBefore("private fun variantCount()")
        assertTrue(fit.contains("val windowTarget = if (animate) transition.envelopeHeight else plan.target"))
        assertTrue(fit.contains("panelWindow.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, windowTarget)"))
        val view = source("ReplyDrawerView")
        assertTrue(view.contains("val windowContent = object : FrameLayout(activity)"))
        assertTrue(view.contains("setBodyWindowHeight(transition.envelopeHeight)"))
        assertTrue(view.contains("setBodyMatchWindow()"))
        assertTrue(view.contains("frame.containsTouch(event.y - body.top)"))
    }

    @Test fun `home transitions start at the actual window before considering fit or body heights`() {
        fun transition(actual: Int, fit: Int?, body: Int) =
            ReplyHomeWindowHeightTransition.fromCurrent(actual, fit, body, 2515)
        assertEquals(1430, transition(1430, 2857, 2515).from)
        assertEquals(1912, transition(-2, 1912, 2857).from)
        assertEquals(1430, transition(-1, null, 1430).from)
        assertEquals(1430, transition(-2, 0, 1430).from)
        assertEquals(1, transition(-2, null, 0).from)
        assertEquals(2515, transition(1430, 2857, 2515).target)
    }

    @Test fun `main and tools window frames are monotonic and share the eased horizontal fraction`() {
        val chrome = 608
        for ((from, target) in listOf(1430 to 2515, 2515 to 1430, 2857 to 2515, 2515 to 2857)) {
            val transition = ReplyHomeWindowHeightTransition(from, target)
            val frames = (0..60).map { index ->
                val linear = index / 60f
                val eased = 1f - (1f - linear) * (1f - linear)
                val height = transition.heightAt(eased)
                assertEquals(ReplyHomePageTransitionFrame.heightAt(from, target, eased), height)
                assertEquals(height, chrome + transition.viewportHeightAt(chrome, eased))
                assertTrue(height in minOf(from, target)..maxOf(from, target))
                height
            }
            assertEquals(from, frames.first())
            assertEquals(target, frames.last())
            assertTrue(frames.zipWithNext().all { (first, second) ->
                if (target > from) second >= first else second <= first
            })
        }
    }

    @Test fun `rapid reversals continue from the real height and horizontal position of any interrupted frame`() {
        val chrome = 608
        for (fraction in listOf(0f, .01f, .25f, .5f, .95f, 1f)) {
            val outgoing = ReplyHomeWindowHeightTransition(1430, 2515)
            val currentHeight = outgoing.heightAt(fraction)
            val currentX = ReplyHomePageTransitionFrame.at(0, 1440, fraction)
            // Layout can lag the last applied attributes; the old endpoint is also deliberately wrong.
            val reverse = ReplyHomeWindowHeightTransition.fromCurrent(currentHeight, outgoing.target, 1430, 1430)
            assertEquals(currentHeight, reverse.heightAt(0f))
            assertEquals(currentX, ReplyHomePageTransitionFrame.at(currentX, 0, 0f))
            assertEquals(currentHeight - chrome, reverse.viewportHeightAt(chrome, 0f))
            assertEquals(1430, reverse.heightAt(1f))
            assertEquals(0, ReplyHomePageTransitionFrame.at(currentX, 0, 1f))
            val secondHeight = reverse.heightAt(.37f)
            val secondReverse = ReplyHomeWindowHeightTransition.fromCurrent(secondHeight, 1430, currentHeight, 2515)
            assertEquals(secondHeight, secondReverse.heightAt(0f))
            assertEquals(2515, secondReverse.heightAt(1f))
        }
    }

    @Test fun `home preparation keeps the start frame and settlement is a window layout no op`() {
        val mode = ReplyDrawerFitMode(detail = false, expandedResults = false, fullscreen = false)
        for ((from, target) in listOf(1430 to 2515, 2515 to 1430, 2515 to 2515)) {
            val transition = ReplyHomeWindowHeightTransition(from, target)
            val applied = ReplyDrawerAppliedFit(mode, testEnvironment(), surfaceHeight = 2857,
                windowWidth = -1, windowHeight = target, safeInsets = ReplyDrawerFitInsets(0, 0, 0, 72))
            assertFalse(ReplyDrawerFitPolicy.shouldSetLayout(-1, from, -1, transition.heightAt(0f)))
            val finalFrame = transition.heightAt(1f)
            val aligned = ReplyDrawerHeightTransition.alignedFit(applied, finalFrame, from)
            assertTrue(transition.isSettled(finalFrame))
            assertTrue(ReplyDrawerFitPolicy.isNoOp(aligned, mode, applied.environment, -1, finalFrame, -1, target))
            assertFalse(ReplyDrawerFitPolicy.shouldSetLayout(-1, finalFrame, -1, target))
            assertFalse(transition.isSettled(target + 1))
        }
    }

    @Test fun `home window interpolation clamps endpoints and retains the four pixel animation boundary`() {
        val transition = ReplyHomeWindowHeightTransition(1430, 2515)
        assertEquals(1430, transition.heightAt(-1f))
        assertEquals(2515, transition.heightAt(2f))
        for (delta in -3..3) assertFalse(ReplyHomeWindowHeightTransition(1430, 1430 + delta).needsAnimation)
        assertTrue(ReplyHomeWindowHeightTransition(1430, 1434).needsAnimation)
        assertTrue(ReplyHomeWindowHeightTransition(1430, 1426).needsAnimation)
    }

    @Test fun `home frame clips match the current window even when the previous body layout lags`() {
        for ((from, target) in listOf(1430 to 2515, 2515 to 1430)) {
            val transition = ReplyHomeWindowHeightTransition(from, target)
            var previousBodyHeight = from
            for (index in 0..60) {
                val windowHeight = transition.heightAt(index / 60f)
                val beforeLayout = ReplyHomeViewportFrame.at(0, windowHeight, windowHeight, previousBodyHeight)
                assertTrue(beforeLayout.clipHeight <= previousBodyHeight)
                assertEquals(previousBodyHeight, beforeLayout.clipHeight + beforeLayout.translationY.toInt())
                val afterLayout = ReplyHomeViewportFrame.at(0, windowHeight, windowHeight, windowHeight)
                assertEquals(windowHeight, afterLayout.clipHeight)
                assertEquals(0f, afterLayout.translationY, 0f)
                assertTrue(ReplyHomeViewportFrame.canClearAfterLayout(windowHeight, afterLayout.visibleBodyHeight))
                previousBodyHeight = windowHeight
            }
        }
    }

    @Test fun `home destination semantics preserve compact tools topics and expanded main results`() {
        for (hasResult in listOf(false, true)) for (hasTopics in listOf(false, true)) {
            assertFalse(ReplyDrawerSizing.homeTransitionFitMode(ReplyHomePage.TOOLS, hasResult, hasTopics).expandedResults)
            assertEquals(hasResult && !hasTopics,
                ReplyDrawerSizing.homeTransitionFitMode(ReplyHomePage.MAIN, hasResult, hasTopics).expandedResults)
        }
    }

    @Test fun `cancelled window animation aligns the fit record to the actual frame`() {
        val fit = ReplyDrawerAppliedFit(
            ReplyDrawerFitMode(detail = false, expandedResults = true, fullscreen = false),
            testEnvironment(), surfaceHeight = 2857, windowWidth = -1, windowHeight = 2857,
            safeInsets = ReplyDrawerFitInsets(0, 0, 0, 0))
        val aligned = ReplyDrawerHeightTransition.alignedFit(fit, layoutHeight = 1912, measuredHeight = 2857)
        assertEquals(1912, aligned.windowHeight)
        assertEquals(fit.surfaceHeight, aligned.surfaceHeight)
        assertEquals(fit.mode, aligned.mode)
    }

    @Test fun `fit requests coalesce and preserve the strongest reason without restoring animation`() {
        val queue = ReplyDrawerFitQueue()
        queue.request(ReplyDrawerHeightReason.CONTENT)
        queue.request(ReplyDrawerHeightReason.PAGE, animate = false)
        queue.request(ReplyDrawerHeightReason.OTHER)
        assertEquals(ReplyDrawerFitRequest(ReplyDrawerHeightReason.PAGE, animate = false), queue.take())
        assertEquals(null, queue.take())
        queue.request(ReplyDrawerHeightReason.RESULT)
        assertEquals(ReplyDrawerFitRequest(ReplyDrawerHeightReason.RESULT, animate = true), queue.take())
    }

    private fun testEnvironment() = ReplyDrawerFitEnvironment(
        hostWidth = 1440, hostHeight = 3168, orientation = 1, screenWidthDp = 480,
        screenHeightDp = 1056, densityDpi = 480, visibleFrameTop = 0, visibleFrameBottom = 0,
        hostSystemBars = ReplyDrawerFitInsets(0, 96, 0, 72),
        hostVisibleBars = ReplyDrawerFitInsets(0, 96, 0, 72),
        drawerSystemBars = ReplyDrawerFitInsets(0, 96, 0, 72),
        drawerVisibleBars = ReplyDrawerFitInsets(0, 96, 0, 72),
        drawerIme = ReplyDrawerFitInsets(0, 0, 0, 0),
        mandatoryGestures = ReplyDrawerFitInsets(0, 0, 0, 72))

    @Test fun `shown drawer prepares its measured state before the opening fit`() {
        val controller = source("ReplyDrawerController")
        val opening = controller.substringAfter("fun open(): Boolean").substringBefore("fun dismiss()")
        assertTrue(opening.indexOf("updateNotice()") in 0 until opening.indexOf("window.show()"))
        assertTrue(opening.indexOf("prepareHistory(composition.historyLimit)") in 0 until opening.indexOf("window.show()"))
        assertTrue(opening.indexOf("openFit = fitWindow(reason = ReplyDrawerHeightReason.OPEN)") in
            0 until opening.indexOf("window.show()"))
        assertTrue(opening.contains("openingFit.begin(SystemClock.uptimeMillis())"))
        assertTrue(opening.contains("openingFit.firstLayout()"))
        assertTrue(opening.contains("scheduleOpeningFitCheck()"))
        assertFalse(opening.contains("openingFit.end()"))
    }

    @Test fun `first attached fit and sub four pixel page changes snap without animation`() {
        val sizing = source("ReplyDrawerSizing")
        val transition = sizing.substringAfter("internal object ReplyDrawerHeightTransition")
            .substringBefore("internal object ReplyDrawerFitPolicy")
        assertTrue(transition.contains("openingFitPending"))
        assertTrue(transition.contains("MIN_ANIMATION_DELTA_PX"))
        assertFalse(ReplyDrawerHeightTransition.shouldAnimate(1396, 1490, ReplyDrawerHeightReason.OTHER,
            imeVisible = false, detailFullscreen = false, openingFitPending = true))
        assertFalse(ReplyDrawerHeightTransition.shouldAnimate(1490, 1489, ReplyDrawerHeightReason.PAGE,
            imeVisible = false, detailFullscreen = false))
        assertFalse(ReplyDrawerHeightTransition.shouldAnimate(1490, 1493, ReplyDrawerHeightReason.PAGE,
            imeVisible = false, detailFullscreen = false))
        assertTrue(ReplyDrawerHeightTransition.shouldAnimate(1490, 1494, ReplyDrawerHeightReason.PAGE,
            imeVisible = false, detailFullscreen = false))
    }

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

    @Test fun `unchanged fit mode environment and window attributes skip all fitting and relayout`() {
        val insets = ReplyDrawerFitInsets(0, 96, 0, 72)
        val environment = ReplyDrawerFitEnvironment(
            hostWidth = 1440, hostHeight = 3168, orientation = 1, screenWidthDp = 480,
            screenHeightDp = 1056, densityDpi = 480, visibleFrameTop = 0, visibleFrameBottom = 0,
            hostSystemBars = insets, hostVisibleBars = insets, drawerSystemBars = insets,
            drawerVisibleBars = insets, drawerIme = ReplyDrawerFitInsets(0, 0, 0, 0),
            mandatoryGestures = ReplyDrawerFitInsets(0, 0, 0, 72))
        val mode = ReplyDrawerFitMode(detail = false, expandedResults = true, fullscreen = false)
        val applied = ReplyDrawerAppliedFit(mode, environment, surfaceHeight = 2857,
            windowWidth = -1, windowHeight = 2857, safeInsets = insets)

        assertTrue(ReplyDrawerFitPolicy.isNoOp(applied, mode, environment, actualWidth = -1, actualHeight = 2857))
        assertFalse(ReplyDrawerFitPolicy.isNoOp(applied, mode, environment, actualWidth = -1, actualHeight = 2857,
            targetWidth = -1, targetHeight = 1700))
        assertFalse(ReplyDrawerFitPolicy.isNoOp(applied, mode.copy(expandedResults = false), environment, -1, 2857))
        assertFalse(ReplyDrawerFitPolicy.isNoOp(applied, mode, environment.copy(hostWidth = 1200), -1, 2857))
        assertFalse(ReplyDrawerFitPolicy.isNoOp(applied, mode, environment, -1, -2))
        assertFalse(ReplyDrawerFitPolicy.shouldSetLayout(-1, 2857, -1, 2857))
        assertTrue(ReplyDrawerFitPolicy.shouldSetLayout(-1, -2, -1, 2857))
    }

    @Test fun `only detail fills all available height regardless of content length`() {
        for (available in listOf(0, 300, 800, 1704, 3000)) {
            for (content in listOf(0, 360, 560, 4000)) {
                assertEquals(available, ReplyDrawerSizing.height(ReplyPage.DETAIL, available, content))
            }
        }
    }

    @Test fun `page fit mode targets the destination and preserves compact page sizing`() {
        val expandedHome = ReplyDrawerSizing.fitMode(ReplyPage.HOME, isMainHomePage = true,
            hasResult = true, hasTopicBatch = false, fullscreen = false)
        val toolsHome = ReplyDrawerSizing.fitMode(ReplyPage.HOME, isMainHomePage = false,
            hasResult = true, hasTopicBatch = false, fullscreen = false)
        val search = ReplyDrawerSizing.fitMode(ReplyPage.SEARCH, isMainHomePage = true,
            hasResult = true, hasTopicBatch = false, fullscreen = false)
        val detail = ReplyDrawerSizing.fitMode(ReplyPage.DETAIL, isMainHomePage = true,
            hasResult = false, hasTopicBatch = false, fullscreen = false)
        val fullscreenDetail = ReplyDrawerSizing.fitMode(ReplyPage.DETAIL, isMainHomePage = true,
            hasResult = false, hasTopicBatch = false, fullscreen = true)

        assertTrue(expandedHome.expandedResults)
        assertFalse(toolsHome.expandedResults)
        assertFalse(search.expandedResults)
        assertEquals(ReplyDrawerWindowHeightMode.FIXED, ReplyDrawerFitPolicy.windowHeightMode(expandedHome))
        assertEquals(ReplyDrawerWindowHeightMode.FIXED, ReplyDrawerFitPolicy.windowHeightMode(toolsHome))
        assertEquals(ReplyDrawerWindowHeightMode.FIXED, ReplyDrawerFitPolicy.windowHeightMode(search))
        assertEquals(ReplyDrawerWindowHeightMode.FIXED, ReplyDrawerFitPolicy.windowHeightMode(detail))
        assertEquals(ReplyDrawerWindowHeightMode.MATCH_PARENT, ReplyDrawerFitPolicy.windowHeightMode(fullscreenDetail))
        assertFalse(ReplyDrawerFitPolicy.shouldSetLayout(-1, -2, -1, -2))
        assertTrue(ReplyDrawerFitPolicy.shouldSetLayout(-1, -2, -1, 2200))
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
        val composition = ReplyComposition(identity = ReplyIdentitySetting(ReplyRelationship.FRIEND), preferredLimit = 30)
        val context = ReplyContext("alice", listOf(ReplyMessage(1, "对方", 1, "明天见"))).copy(requestedMessages = 30)
        val fiveCandidates = ReplySuggestion((1..5).map { "第 $it 条建议" }, "回应约定")
        assertTrue(composition.accept(context, fiveCandidates, "", null, composition.relationship))
        assertEquals(5, composition.result?.suggestion?.parts?.size)
        val fiveExpanded = ReplyDrawerSizing.expandsResults(composition.result != null, composition.result?.topics != null)
        assertEquals(880, ReplyDrawerSizing.height(ReplyPage.HOME, 1000, 560, expandResults = fiveExpanded))
        composition.clearResult()
        assertFalse(ReplyDrawerSizing.expandsResults(composition.result != null, composition.result?.topics != null))
        assertEquals(560, ReplyDrawerSizing.height(ReplyPage.HOME, 1000, 560,
            expandResults = ReplyDrawerSizing.expandsResults(composition.result != null, composition.result?.topics != null)))
        val view = source("ReplyDrawerView")
        assertTrue(view.contains("singlePageMode = momentsOnly"))
        assertTrue(view.contains("homePageDots.visibility = View.GONE"))
        assertTrue(view.contains("if (!momentsOnly) homePager.addPage(toolsPage)"))
        val controller = source("ReplyDrawerController")
        assertTrue(controller.contains("ReplyDrawerSizing.fitMode("))
        assertTrue(controller.contains("ReplyDrawerSizing.windowHeight(page, screenHeight, bars.top, bars.bottom, fullscreen, expandedResults)"))
    }

    @Test fun resultHeightIsScopedToTheVisibleReplyPageAndRetainedPagesCollapseAfterDisplay() {
        assertTrue(ReplyDrawerSizing.expandsHomeResults(isHomePage = true, isMainHomePage = true,
            hasResult = true, hasTopicBatch = false))
        assertFalse(ReplyDrawerSizing.expandsHomeResults(isHomePage = false, isMainHomePage = true,
            hasResult = true, hasTopicBatch = false))
        assertFalse(ReplyDrawerSizing.expandsHomeResults(isHomePage = true, isMainHomePage = false,
            hasResult = true, hasTopicBatch = false))
        assertFalse(ReplyDrawerSizing.expandsHomeResults(isHomePage = true, isMainHomePage = true,
            hasResult = true, hasTopicBatch = true))

        val host = source("ReplyPageHost")
        val show = host.substringAfter("fun show(").substringBefore("private fun display(")
        assertTrue(show.indexOf("beforeDisplay()") < show.indexOf("display(page)"))
        assertTrue(show.indexOf("display(page)") < show.indexOf("afterDisplay()"))

        val view = source("ReplyDrawerView")
        val navigation = view.substringAfter("fun showPage(page: ReplyPage)").substringBefore("fun secondaryPage(")
        assertTrue(navigation.contains("fitPageWindow(fromPage, page)"))
        assertTrue(navigation.contains("pageHost.show(page, beforeDisplay ="))
        assertTrue(navigation.contains("afterDisplay ="))
        assertFalse(navigation.contains("deferWindowFit()"))

        val controller = source("ReplyDrawerController")
        val fit = controller.substringAfter("private fun fitWindow(").substringBefore("private fun fitPageWindow(")
        assertTrue(fit.contains("ReplyDrawerSizing.fitMode("))
        assertTrue(fit.contains("ReplyDrawerFitPolicy.windowHeightMode(mode)"))
        assertFalse(controller.contains("deferredPageFit"))
        val pageFit = controller.substringAfter("private fun fitPageWindow(").substringBefore("private fun logOpenFitAfterInsets(")
        assertTrue(pageFit.indexOf("preparePage()") < pageFit.indexOf("fitWindow(reason = ReplyDrawerHeightReason.PAGE)"))
        assertTrue(pageFit.contains("REPLY_DRAWER_PAGE_FIT page="))
    }

    @Test fun `candidate and action labels draw above opaque fills with readable foreground colors`() {
        fun contrast(first: Int, second: Int): Double {
            fun luminance(color: Int): Double {
                fun channel(shift: Int): Double {
                    val value = (color ushr shift and 255) / 255.0
                    return if (value <= .04045) value / 12.92 else Math.pow((value + .055) / 1.055, 2.4)
                }
                return .2126 * channel(16) + .7152 * channel(8) + .0722 * channel(0)
            }
            val values = listOf(luminance(first), luminance(second)).sortedDescending()
            return (values[0] + .05) / (values[1] + .05)
        }
        for (palette in listOf(ReplyPalette(0x10), ReplyPalette(0x20))) {
            assertTrue(contrast(palette.ink, palette.card) >= 4.5)
            assertTrue(contrast(palette.ink, palette.soft) >= 4.5)
            assertTrue(contrast(palette.muted, palette.card) >= 4.5)
            assertTrue(contrast(palette.onAccent, palette.accent) >= 4.5)
        }
        val view = source("ReplyDrawerView")
        val candidate = view.substringAfter("result?.suggestion?.parts?.forEachIndexed")
            .substringBefore("val coach =")
        assertTrue(candidate.indexOf("background = theme.shape") < candidate.indexOf("addView(theme.label(text"))
        assertTrue(candidate.contains("addView(theme.label(text"))
        assertFalse(candidate.contains("bringToFront()") || candidate.contains("LiquidGlass"))
        val theme = File("src/main/java/dev/jev/wechatmood/hook/ReplyTheme.kt").readText()
        assertTrue(theme.contains("background = RippleDrawable("))
        assertTrue(theme.contains("if (primary) onAccent else accent"))
        assertTrue(theme.indexOf("background = RippleDrawable(") < theme.indexOf("setOnClickListener { onClick() }"))
        assertTrue(view.contains("val copy = action(\"复制这条\", primary = true)"))
    }

    @Test fun `async render progress coalesces content fitting after one body relayout`() {
        val controller = source("ReplyDrawerController")
        val controls = controller.substringAfter("private fun ReplyDrawerView.controls(")
            .substringBefore("private fun ReplyDrawerView.revealReply()")
        assertTrue(controls.contains("progress.showLoading("))
        assertTrue(controls.contains("body.requestLayout()"))
        assertFalse("content changes fit after layout instead of measuring stale body height", controls.contains("fitWindow()"))
        assertTrue(controls.contains("requestWindowFit(reason = reason)"))
        assertTrue(controls.contains("openingFit.contentChanged(SystemClock.uptimeMillis())"))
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
        assertTrue(fit.contains("drawer.setWindowHeightLimit(if (windowHeight > 0) windowHeight else surfaceHeight)"))
        assertTrue(fit.contains("val windowHeight = when (ReplyDrawerFitPolicy.windowHeightMode(mode))"))
        assertTrue(fit.contains("ReplyDrawerWindowHeightMode.MATCH_PARENT -> ViewGroup.LayoutParams.MATCH_PARENT"))
        assertFalse(fit.contains("ReplyDrawerWindowHeightMode.WRAP_CONTENT"))
        assertTrue(fit.contains("ReplyDrawerWindowHeightMode.FIXED -> if (expandedResults || mode.detail) surfaceHeight"))
        assertTrue(fit.contains("drawer.measureWindowHeight(width, surfaceHeight, targetHomePage)"))
        assertTrue(fit.contains("panelWindow.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, windowHeight)"))
        assertTrue(fit.contains("maxOf(bars.bottom, imeBottom, gestureBottom)"))
        assertTrue(controller.contains("drawerScope, ::ownsDrawer, openSettings, showEvidence,"))
        assertTrue(controller.contains("::fitPageWindow, ::setReportFullscreen"))
        assertTrue(controller.contains("live.momentsVisibleComments,"))
        val opening = controller.substringAfter("fun open(): Boolean")
        assertTrue(opening.indexOf("openFit = fitWindow(reason = ReplyDrawerHeightReason.OPEN)") in 0 until opening.indexOf("window.show()"))
        assertTrue(opening.contains("PendingOpenFitDiagnostic(attrsBeforeOpen, openFit)"))
        assertTrue(opening.contains("requestWindowFit(reason = ReplyDrawerHeightReason.OPEN, animate = false)"))
        assertTrue(controller.contains("REPLY_DRAWER_OPEN_FIT windowHeight="))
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
        assertTrue(measure.contains("super.onMeasure(widthMeasureSpec, pageMeasureSpec)"))
        assertTrue(measure.contains("MeasureSpec.makeMeasureSpec(windowTransitionPageLimit, MeasureSpec.AT_MOST)"))
        assertTrue(measure.contains("contentHeight = measuredPageHeight(navigation.current)"))
        val pageHeight = pager.substringAfter("private fun measuredPageHeight(").substringBefore("private var transitionSource")
        assertTrue(pageHeight.contains("pages.getOrNull(page.index)?.measuredHeight"))
        assertTrue(pageHeight.contains("ReplyHomePageTransitionFrame.viewportHeight(naturalHeight, heightLimit,"))
        assertTrue(pageHeight.contains("isPageExpanded?.invoke(page) == true"))
        assertTrue(measure.contains("val heightLimit = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) 0"))
        assertTrue(measure.contains("ReplyHomeMeasurePolicy.action("))
        assertTrue(measure.contains("ReplyHomeMeasureAction.SYNC_CONTENT"))
        assertTrue(measure.contains("ReplyHomeMeasureAction.START_PAGE_TRANSITION"))
        assertTrue(measure.contains("postOnAnimation(transition)"))
        assertFalse(measure.contains("navigation.pageAt") || measure.contains("scrollTo("))
        assertTrue(measure.contains("val layoutHeight = if (windowHeightTransition != null"))
        assertTrue(measure.contains("setMeasuredDimension(measuredWidth, resolveSize(layoutHeight, heightMeasureSpec))"))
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
        assertTrue(show.contains("pageHost.show(page, beforeDisplay ="))
        assertTrue(show.contains("afterDisplay ="))
        assertTrue(show.contains("fitPageWindow(fromPage, page)"))
        assertFalse(show.contains("deferWindowFit()"))
        assertTrue(show.contains("updatePageWidth()"))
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
            ReplyHomeControl.ANALYSIS_IMAGE, ReplyHomeControl.ANALYSIS_EMOJI, ReplyHomeControl.ANALYSIS_CONTEXT,
            ReplyHomeControl.ANALYSIS_CONTEXT_BEFORE, ReplyHomeControl.ANALYSIS_CONTEXT_AFTER,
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
            listOf("analysisContextBefore", "analysisContextAfter"),
            listOf("knowledgePicker", "variantButton"),
            listOf("analysisEffortButton", "memoryEffortButton"),
            listOf("phraseLibraryButton", "savePhraseButton"),
            listOf("groupRolesEntry")), toolRows)
        assertEquals(listOf(2, 2, 2, 2, 2, 1), toolRows.map(List<String>::size))
        val tools = toolRows.flatten() + listOf("analysisImageSwitch", "analysisEmojiSwitch", "analysisContextSwitch")
        assertEquals(ReplyHomeControlPlacement.tools.size, tools.size)
        assertEquals("every tool is mounted once", tools.size, tools.toSet().size)
        for (title in listOf("找聊天内容", "回复设置", "话术库")) {
            assertTrue("$title stays on the tools page", toolsPage.contains("toolSection(\"$title\")"))
        }
        for (control in listOf("analysisImageSwitch", "analysisEmojiSwitch", "analysisContextSwitch")) {
            assertTrue("$control stays on the tools page", toolsPage.contains("toolsResults.addView($control"))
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
        assertTrue(scroll.contains("if (touching)"))
        assertTrue(scroll.contains("if (page != previewPage)"))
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

    @Test fun `home transition drives viewport and window with the single horizontal release animator`() {
        val startX = 0
        val endX = 360
        for ((fraction, expected) in listOf(0f to 0, .25f to 90, .5f to 180, .75f to 270, 1f to 360)) {
            assertEquals("slide fraction=$fraction", expected,
                ReplyHomePageTransitionFrame.at(startX, endX, fraction))
        }
        for ((fraction, expected) in listOf(0f to 560, .25f to 600, .5f to 640, .75f to 680, 1f to 720)) {
            assertEquals("visible sheet height fraction=$fraction", expected,
                ReplyHomePageTransitionFrame.at(560, 720, fraction))
        }
        for ((fraction, expected) in listOf(0f to 720, .25f to 680, .5f to 640, .75f to 600, 1f to 560)) {
            assertEquals("reverse visible sheet height fraction=$fraction", expected,
                ReplyHomePageTransitionFrame.at(720, 560, fraction))
        }
        val pager = source("ReplyHomePager")
        val end = pager.substringAfter("override fun onSizeChanged(").substringBefore("private fun animationsAvailable()")
        assertFalse("a height-only frame cannot reset the scroll position", end.contains("showPage(navigation.current, smooth = false)"))
        assertTrue(end.contains("if (width != oldWidth) super.onSizeChanged(width, height, oldWidth, oldHeight)"))
        val frame = pager.substringAfter("internal object ReplyHomePageTransitionFrame").substringBefore("/** Stateless-per-drawer")
        assertTrue(frame.contains("(start + (end - start) * fraction).roundToInt()"))
        val transition = pager.substringAfter("private fun startTransition()").substringBefore("private fun stopTransition()")
        assertTrue(transition.contains("val reservedHeight = maxOf(fromHeight, contentHeight, otherHeight)"))
        assertTrue(transition.contains("transitionReservedHeight = reservedHeight"))
        assertFalse("the visible viewport must never jump to a reserved maximum", transition.contains("viewportHeight = reservedHeight"))
        assertTrue(transition.contains("viewportHeight = fromHeight"))
        assertTrue(transition.contains("requestLayout()"))
        val frameUpdate = transition.substringAfter("addUpdateListener {").substringBefore("addListener(")
        assertTrue(frameUpdate.contains("scrollTo(frameX, 0)"))
        assertTrue(frameUpdate.contains("viewportHeight = frameHeight"))
        assertTrue(frameUpdate.contains("onTransitionFrame?.invoke(fraction)"))
        assertTrue(frameUpdate.indexOf("onTransitionFrame?.invoke(fraction)") < frameUpdate.indexOf("onViewportFrame?.invoke("))
        assertFalse("the fixed envelope removes per-frame parent relayout", frameUpdate.contains("requestLayout()"))
        assertFalse(frameUpdate.contains("fitWindow") || frameUpdate.contains("MoodLog") ||
            frameUpdate.contains("GlassBackdrop") || frameUpdate.contains("capture("))
        assertTrue(pager.contains("super.onMeasure(widthMeasureSpec, pageMeasureSpec)"))
        assertTrue(pager.contains("settling || preparingTransition || animator != null || transitionPosted"))
        assertTrue(pager.contains("val isTransitionActive get() = settling || preparingTransition || animator != null || transitionPosted"))
        assertTrue(pager.contains("onTransitionSettled: (() -> Unit)?") || pager.contains("var onTransitionSettled: (() -> Unit)?"))
        assertTrue(pager.contains("onTransitionDiagnostic?.invoke(\"start\""))
        assertTrue(pager.contains("onTransitionDiagnostic?.invoke(\"settle\""))
        assertTrue(transition.contains("duration = ReplyHomeWindowHeightTransition.DURATION_MS"))
    }

    @Test fun `home viewport height is monotonic in both directions and never exceeds either page`() {
        val baseHeight = 200
        val mainPageHeight = 560
        val toolsPageHeight = 720
        val up = listOf(560, 600, 640, 680, 720)
        val down = up.reversed()

        fun assertMonotonic(heights: List<Int>, increasing: Boolean, bodyHeight: (Int) -> Int) {
            var previous = heights.first()
            for ((index, height) in heights.withIndex()) {
                val frame = ReplyHomeViewportFrame.at(baseHeight, height, toolsPageHeight, bodyHeight(height))
                val visiblePageHeight = frame.visibleBodyHeight - baseHeight
                assertEquals(height, visiblePageHeight)
                assertTrue(visiblePageHeight in mainPageHeight..toolsPageHeight)
                assertEquals(baseHeight + height, frame.clipHeight)
                assertTrue(frame.translationY >= 0f)
                if (index > 0 && increasing) assertTrue("height should strictly rise: $previous -> $height", height > previous)
                else if (index > 0) assertTrue("height should strictly fall: $previous -> $height", height < previous)
                previous = height
            }
        }

        // The home viewport follows each page frame directly in both transition directions.
        assertMonotonic(up, increasing = true) { baseHeight + it }
        assertMonotonic(down, increasing = false) { baseHeight + it }

        // EXACTLY mode can leave flex space under pageHost. The viewport stays bottom-aligned
        // inside that fixed surface while its clipped visible height remains monotonic.
        val exactBodyHeight = 1000
        for (height in up) {
            val frame = ReplyHomeViewportFrame.at(baseHeight, height, toolsPageHeight, exactBodyHeight)
            assertEquals(baseHeight + height, frame.clipHeight)
            assertEquals(exactBodyHeight, frame.clipHeight + frame.translationY.toInt())
            assertEquals(exactBodyHeight - (baseHeight + height), frame.translationY.toInt())
        }
        for (height in down) {
            val frame = ReplyHomeViewportFrame.at(baseHeight, height, toolsPageHeight, exactBodyHeight)
            assertEquals(baseHeight + height, frame.clipHeight)
            assertEquals(exactBodyHeight, frame.clipHeight + frame.translationY.toInt())
        }

        assertEquals(608, ReplyHomeViewportFrame.chromeHeight(bodyHeight = 2857, pageHostHeight = 2357, pageDotsHeight = 108))
        assertEquals(308, ReplyHomeViewportFrame.chromeHeight(bodyHeight = 1800, pageHostHeight = 1600, pageDotsHeight = 108))
    }

    @Test fun `animated visible height stays strictly monotonic without endpoint overshoot`() {
        val shortHeight = 820
        val tallHeight = 2249
        val baseHeight = 608
        val exactBodyHeight = 2857
        val fractions = (0..15).map { index ->
            val linear = index / 15f
            1f - (1f - linear) * (1f - linear)
        }
        val forward = fractions.map { ReplyHomePageTransitionFrame.at(shortHeight, tallHeight, it) }
        val reverse = fractions.map { ReplyHomePageTransitionFrame.at(tallHeight, shortHeight, it) }
        assertEquals(shortHeight, forward.first())
        assertEquals(tallHeight, forward.last())
        assertEquals(tallHeight, reverse.first())
        assertEquals(shortHeight, reverse.last())
        assertTrue(forward.zipWithNext().all { (from, to) -> to > from })
        assertTrue(reverse.zipWithNext().all { (from, to) -> to < from })
        for (height in forward + reverse) {
            assertTrue(height in shortHeight..tallHeight)
            val frame = ReplyHomeViewportFrame.at(baseHeight, height, tallHeight, exactBodyHeight)
            assertEquals(baseHeight + height, frame.clipHeight)
            assertEquals(exactBodyHeight, frame.clipHeight + frame.translationY.toInt())
        }
    }

    @Test fun `expanded main endpoint fills its reserved window even when natural replies are shorter`() {
        val bodyHeight = 2857
        val chromeHeight = 608
        val pageLimit = bodyHeight - chromeHeight
        val naturalMainHeight = 1600
        val toolsHeight = 820
        val mainHeight = ReplyHomePageTransitionFrame.viewportHeight(naturalMainHeight, pageLimit, expanded = true)
        assertEquals(pageLimit, mainHeight)
        assertEquals(toolsHeight, ReplyHomePageTransitionFrame.viewportHeight(toolsHeight, pageLimit, expanded = false))
        assertEquals(naturalMainHeight, ReplyHomePageTransitionFrame.viewportHeight(naturalMainHeight, pageLimit, expanded = false))
        assertEquals(naturalMainHeight, ReplyHomePageTransitionFrame.viewportHeight(naturalMainHeight, 0, expanded = true))
        val mainFrame = ReplyHomeViewportFrame.at(chromeHeight, mainHeight, mainHeight, bodyHeight)
        assertEquals(bodyHeight, mainFrame.visibleBodyHeight)
        assertEquals(bodyHeight, mainFrame.clipHeight)
        assertEquals(0f, mainFrame.translationY, 0f)
        val pager = source("ReplyHomePager")
        assertTrue(pager.contains("contentHeight = measuredPageHeight(navigation.current)"))
        assertTrue(source("ReplyDrawerView").contains("ReplyDrawerSizing.expandsResults(composition.result != null, composition.result?.topics != null)"))
    }

    @Test fun `window reservation preserves the compact visible height and settles only after layout`() {
        val chromeHeight = 608
        val toolsHeight = 820
        val mainHeight = 2249
        val compactBodyHeight = chromeHeight + toolsHeight
        val expandedBodyHeight = chromeHeight + mainHeight
        val beforeReservation = ReplyHomeViewportFrame.at(chromeHeight, toolsHeight, mainHeight, compactBodyHeight)
        val afterReservation = ReplyHomeViewportFrame.at(chromeHeight, toolsHeight, mainHeight, expandedBodyHeight)
        assertEquals(beforeReservation.visibleBodyHeight, afterReservation.visibleBodyHeight)
        assertEquals(beforeReservation.clipHeight, afterReservation.clipHeight)
        assertEquals(expandedBodyHeight, afterReservation.clipHeight + afterReservation.translationY.toInt())
        assertFalse(ReplyHomeViewportFrame.canClearAfterLayout(expandedBodyHeight, compactBodyHeight))
        assertFalse(ReplyHomeViewportFrame.canClearAfterLayout(compactBodyHeight + 1, compactBodyHeight))
        assertFalse(ReplyHomeViewportFrame.canClearAfterLayout(0, 0))
        val afterLayout = ReplyHomeViewportFrame.at(chromeHeight, toolsHeight, mainHeight, compactBodyHeight)
        assertTrue(ReplyHomeViewportFrame.canClearAfterLayout(compactBodyHeight, afterLayout.visibleBodyHeight))
        assertEquals(afterReservation.visibleBodyHeight, afterLayout.clipHeight)
        assertEquals(compactBodyHeight, afterLayout.clipHeight)
        assertEquals(0f, afterLayout.translationY, 0f)
    }

    @Test fun `window fitting is deferred through a home animation and fit logs key only real state`() {
        val controller = source("ReplyDrawerController")
        val listener = controller.substringAfter("private val hostLayoutListener").substringBefore("private fun ownerTalker()")
        assertTrue(listener.contains("if (!drawer.homePager.isViewportInteractionActive && !drawer.isWindowHeightAnimating"))
        assertTrue(listener.contains("drawer.homePager.cancelPageTransition()"))
        assertTrue(listener.contains("requestWindowFit()"))
        val fit = controller.substringAfter("private fun fitWindow(").substringBefore("private fun variantCount()")
        assertTrue(fit.contains("if (drawer.homePager.isViewportInteractionActive && homeTransitionPages == null)"))
        assertTrue(fit.contains("requestWindowFit(insets, reason, allowAnimation)"))
        assertTrue(fit.contains("ReplyDrawerFitPolicy.isNoOp(lastAppliedFit, mode, environment"))
        assertTrue(fit.contains("ReplyDrawerFitPolicy.shouldSetLayout("))
        assertTrue(fit.indexOf("val windowHeight = when (ReplyDrawerFitPolicy.windowHeightMode(mode))") in
            0 until fit.lastIndexOf("ReplyDrawerFitPolicy.isNoOp("))
        assertTrue(fit.contains("attributeWidth, attributeHeight"))
        assertTrue(fit.contains("ViewGroup.LayoutParams.MATCH_PARENT, windowHeight)) return result"))
        assertTrue(fit.contains("ReplyDrawerHeightTransition.shouldAnimate("))
        assertTrue(fit.indexOf("val imeVisible =") < fit.indexOf("reason == ReplyDrawerHeightReason.OTHER && !imeVisible"))
        assertFalse(fit.contains("drawer.setWindowHeightLimit(surfaceHeight)"))
        assertTrue(fit.contains("ReplyHomeWindowHeightTransition.fromCurrent("))
        assertTrue(fit.contains("drawer.prepareHomeWindowTransition(transition, homeChromeHeight, surfaceHeight)"))
        assertFalse(controller.contains("phase=reserve") || controller.contains("phase=settle"))
        assertFalse(controller.contains("reserveHomeViewport("))
        assertTrue(fit.contains("this.homeTransitionSettling = false"))
        assertFalse(controller.contains("pendingHeightFit"))
        assertTrue(controller.contains("fitRequests.request(reason, animate)"))
        val onSettled = controller.substringAfter("drawer.homePager.onTransitionSettled = {")
            .substringBefore("drawer.homePager.onTransitionFrame")
        assertTrue(onSettled.contains("requestWindowFit(reason = ReplyDrawerHeightReason.PAGE)"))
        assertFalse(onSettled.contains("animate = false"))
        assertTrue(controller.contains("animated=true reason=\${reason.diagnostic}"))
        assertTrue(controller.contains("animated=false reason=\${reason.diagnostic}"))
        assertTrue(fit.contains("ReplyDrawerSizing.homeTransitionFitMode(homeTransitionPages.second"))
        assertTrue(fit.contains("if (heightAnimator == null && windowHeight != 0) lastAppliedFit"))
        assertTrue(controller.contains("onTransitionPreparing = ::prepareHomeTransition"))
        assertTrue(controller.contains("fitWindow(homeTransitionPages = fromPage to toPage, reason = ReplyDrawerHeightReason.PAGE)"))
        val preparation = controller.substringAfter("private fun prepareHomeTransition(").substringBefore("private fun refreshUsageEstimate()")
        assertTrue(preparation.contains("clearQueuedWindowFits()"))
        assertTrue(preparation.contains("drawer.prepareHomeViewportTransition(fromHeight, reservedHeight)"))
        assertTrue(preparation.contains("OneShotPreDrawListener.add(body)"))
        assertTrue(preparation.contains("homeTransitionPreparation?.removeListener()"))
        assertFalse(preparation.contains("expectedBodyHeight"))
        assertTrue(preparation.indexOf("fitWindow(homeTransitionPages") < preparation.indexOf("OneShotPreDrawListener.add(body)"))
        assertFalse(fit.contains("WindowManager.updateViewLayout"))
        assertFalse(fit.contains("val diagnosticKey = \"\$page/\$homePage/"))
        assertTrue(fit.contains("val diagnosticKey = \"\$mode/\$resultCount/\$windowHeight/"))
        assertFalse(fit.contains("body=\${drawer.body.measuredWidth}x\${drawer.body.measuredHeight}"))
        assertTrue(controller.contains("drawer.homePager.onTransitionSettled ="))
        assertTrue(controller.contains("REPLY_DRAWER_WINDOW_FIT page=\$page home=\$homePage resultCount=\$resultCount"))

        val pager = source("ReplyHomePager")
        val update = pager.substringAfter("addUpdateListener {").substringBefore("addListener(")
        assertFalse(update.contains("requestLayout()"))
        assertTrue(update.contains("onTransitionFrame?.invoke(fraction)"))
        assertFalse(update.contains("fitWindow") || update.contains("setLayout("))
        val view = source("ReplyDrawerView")
        assertTrue(view.contains("REPLY_HOME_TRANSITION phase="))
        assertTrue(view.contains("fromHeight="))
        assertTrue(view.contains("targetHeight="))
        assertTrue(view.contains("viewportHeight="))
        assertTrue(view.contains("body.height="))
        assertTrue(view.contains("homePager.measuredHeight="))
        assertTrue(view.contains("clipHeight="))
        assertTrue(view.contains("translationY="))
        assertTrue(view.contains("MoodLog.d(message.toString())"))
        assertTrue(view.contains("ReplyHomeViewportFrame.chromeHeight("))
        assertTrue(view.contains("body.measuredHeight, pageHost.measuredHeight, homePageDots.measuredHeight"))
        assertTrue(view.contains("onViewportFrame = ::updateHomeViewport"))
        assertTrue(view.contains("updateHomeViewport(visiblePageHeight, reservedPageHeight)"))
        assertTrue(view.contains("onViewportWillSettle = ::prepareHomeViewportSettlement"))
        assertTrue(view.contains("outline.setRoundRect(0, 0, view.width, clipHeight, dp(24).toFloat())"))
        assertTrue(view.contains("outlineProvider = homeViewportOutlineProvider"))
        assertTrue(view.contains("clipToOutline = true"))
        assertTrue(view.contains("elevation = dp(12).toFloat()"))
        assertFalse(view.contains("canvas.clipPath") || view.contains("homeViewportClipPath"))
        assertTrue(view.contains("nextTranslationY: Float"))
        assertTrue(view.contains("body.translationY = nextTranslationY"))
        assertTrue(view.contains("override fun dispatchTouchEvent(event: android.view.MotionEvent)"))
        assertFalse(view.contains("setClipBounds("))

        val frame = view.substringAfter("private fun updateHomeViewport(").substringBefore("private fun prepareHomeViewportSettlement(")
        assertTrue(frame.contains("ReplyHomeViewportFrame.at(baseHeight, visiblePageHeight, reservedPageHeight, body.height)"))
        assertTrue(frame.contains("body.invalidateOutline()"))
        assertFalse(frame.contains("body.elevation") || frame.contains("body.invalidate()") || frame.contains("requestLayout()") ||
            frame.contains("GlassBackdrop.capture"))
        val layoutListener = view.substringAfter("private val homeViewportLayoutListener").substringBefore("private fun updateHomeViewport(")
        assertTrue(layoutListener.contains("homeViewportSettlementPending"))
        assertTrue(layoutListener.contains("clearHomeViewportTransition()"))
        assertTrue(layoutListener.contains("updateHomeViewport(homeViewportVisiblePageHeight, homeViewportReservedPageHeight"))
        assertTrue(layoutListener.contains("ReplyHomeViewportFrame.canClearAfterLayout(body.height, homeViewportTargetHeight)"))
        assertFalse(layoutListener.contains("post("))
        val settlement = view.substringAfter("private fun prepareHomeViewportSettlement(")
            .substringBefore("private fun clearHomeViewportTransition(")
        assertTrue(settlement.contains("homeViewportSettlementPending = true"))
        assertFalse(settlement.contains("body.postOnAnimation"))
        val clear = view.substringAfter("private fun clearHomeViewportTransition(")
            .substringBefore("private val contentPaddingLeft")
        assertFalse(clear.contains("body.elevation"))
        assertTrue(clear.indexOf("homeViewportClipHeight = null") in 0 until clear.indexOf("diagnostic?.invoke()"))
        assertTrue(clear.indexOf("body.translationY = 0f") in 0 until clear.indexOf("diagnostic?.invoke()"))
        val diagnostic = view.substringAfter("private fun logHomeViewportTransition(").substringBefore("private fun toolSection(")
        assertTrue(diagnostic.contains("phase ==") && diagnostic.contains("homeViewportCleanupPending"))
        assertTrue(diagnostic.contains("homeViewportSettlementDiagnostic = { logHomeViewportTransition("))
        val enable = pager.substringAfter("private fun enableTransitionLayers()").substringBefore("private fun clearTransitionLayers()")
        val release = pager.substringAfter("private fun clearTransitionLayers()").substringBefore("private fun resetTransition()")
        assertTrue(enable.contains("View.LAYER_TYPE_HARDWARE"))
        assertTrue(release.contains("View.LAYER_TYPE_NONE"))
        val finish = pager.substringAfter("private fun finishTransition()").substringBefore("private fun stopTransition()")
        assertTrue(finish.contains("releaseTransitionLayersAfterFrame()"))
        assertFalse(finish.contains("heightChanged"))
        assertFalse(finish.contains("post {"))
        assertTrue(finish.contains("onTransitionSettled?.invoke()"))
        assertTrue(pager.contains("private val releaseTransitionLayers = Runnable"))
        assertTrue(pager.contains("postOnAnimation(releaseTransitionLayers)"))
        assertTrue(release.contains("setLayerType(View.LAYER_TYPE_NONE, null)"))
        assertTrue(pager.substringAfter("private fun stopTransition()").substringBefore("private fun enableTransitionLayers()")
            .contains("releaseTransitionLayersAfterFrame()"))
        assertTrue(pager.substringAfter("private fun resetTransition()").substringBefore("override fun onVisibilityChanged")
            .contains("clearTransitionLayers()"))
        assertTrue(pager.substringAfter("override fun onDetachedFromWindow()")
            .substringBefore("private fun dp(").contains("resetTransition()"))
    }

    @Test fun `gesture settlement is the only swipe target commit and cancels competing native flings`() {
        val pager = source("ReplyHomePager")
        val touch = pager.substringAfter("override fun dispatchTouchEvent(").substringBefore("override fun onInterceptTouchEvent(")
        assertTrue(touch.contains("touching = true"))
        assertTrue(touch.contains("cancelPageTransition()"))
        assertTrue(touch.contains("super.dispatchTouchEvent(event)"))
        assertTrue(touch.contains("touching = false"))
        assertTrue(touch.contains("showPage(target)"))
        assertTrue(touch.contains("if (horizontalGesture || needsSettlement)"))
        assertTrue(touch.contains("else if (settling || viewportHeight != contentHeight) requestLayout()"))
        assertFalse(touch.substringBefore("stopTransition()").contains("settling = false"))
        assertTrue(pager.contains("override fun fling(velocityX: Int) = Unit"))
        val intercept = pager.substringAfter("override fun onInterceptTouchEvent(").substringBefore("// The release animation")
        assertTrue(intercept.contains("if (event.actionMasked == MotionEvent.ACTION_MOVE && intercepted) horizontalGesture = true"))
        val preview = pager.substringAfter("fun pageAt(").substringBefore("fun pageForSwipe(")
        assertFalse("previewing a page must not trigger a height remeasure", preview.contains("current ="))
        val show = pager.substringAfter("fun showPage(").substringBefore("override fun onMeasure(")
        assertFalse(show.contains("viewportHeight = reservedHeight"))
        val commit = show.substringAfter("private fun commitPage(")
        assertTrue(commit.indexOf("navigation.show(page)") < commit.indexOf("requestLayout()"))
        assertTrue(show.contains("settling = smooth && animationsAvailable()"))
        assertFalse(show.contains("smoothScrollTo") || show.contains("scrollTo("))
    }

    @Test fun `home window frames update every owner without another height animator or fit`() {
        val controller = source("ReplyDrawerController")
        assertTrue(controller.contains("onTransitionFrame = ::applyHomeTransitionFrame"))
        val frame = controller.substringAfter("private fun applyHomeTransitionFrame(")
            .substringBefore("private fun refreshUsageEstimate()")
        assertTrue(frame.contains("transition.heightAt(fraction)"))
        assertTrue(frame.contains("drawer.applyHomeWindowHeightFrame(frameWindowHeight)"))
        assertFalse(frame.contains("panelWindow.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, frameWindowHeight)"))
        assertTrue(frame.contains("lastAppliedFit = ReplyDrawerHeightTransition.alignedFit(target, frameWindowHeight, frameWindowHeight)"))
        assertFalse(frame.contains("ValueAnimator") || frame.contains("fitWindow(") || frame.contains("requestWindowFit("))
        assertEquals(1, Regex("REPLY_DRAWER_HEIGHT").findAll(frame).count())
        assertTrue(frame.contains("!homeHeightDiagnosticLogged && transition.needsAnimation"))
        assertTrue(frame.contains("animated=true reason=page"))

        val view = source("ReplyDrawerView")
        val limit = view.substringAfter("fun applyHomeWindowHeightFrame(").substringBefore("fun releaseHomeViewportReservation()")
        assertTrue(limit.contains("setWindowHeightLimit(height.coerceAtLeast(1))"))
        val viewport = view.substringAfter("private fun updateHomeViewport(").substringBefore("private fun prepareHomeViewportSettlement()")
        assertTrue(viewport.contains("val activeFrameHeight = homeWindowFrameHeight"))
        assertTrue(viewport.contains("if (activeFrameHeight != null)"))
        assertTrue(viewport.contains("ReplyHomeWindowFrame.at(activeFrameHeight"))
        val cancel = source("ReplyHomePager").substringAfter("fun cancelPageTransition()").substringBefore("private fun enableTransitionLayers()")
        assertFalse(cancel.contains("alignOnLayout = true") || cancel.contains("viewportHeight = -1") ||
            cancel.contains("transitionFrameHeight = contentHeight") || cancel.contains("scrollTo("))
        val align = controller.substringAfter("private fun cancelHomeTransition()").substringBefore("private fun applyHomeTransitionFrame(")
        assertTrue(align.contains("window.window?.attributes?.height"))
        assertTrue(align.contains("drawer.applyHomeWindowHeightFrame(currentHeight)"))
        assertFalse(align.contains("setLayout(") || align.contains("animate = false"))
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
