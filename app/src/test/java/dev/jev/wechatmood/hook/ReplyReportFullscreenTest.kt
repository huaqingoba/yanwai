package dev.jev.wechatmood.hook

import dev.jev.wechatmood.support.ReportFullscreenHarness
import dev.jev.wechatmood.support.FullscreenInsets
import dev.jev.wechatmood.support.FullscreenInsetsCompat
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ReplyReportFullscreenTest {
    @Test fun enteringHidesHeadersAndTheEntireToolbarLeavingOnlyTheWebView() {
        val h = ReportFullscreenHarness()
        repeat(20) {
            assertFalse(h.fullscreen)
            assertEquals("全屏", h.action.text)
            assertTrue(h.headers.all { it.visibility == 0 })
            assertEquals(0, h.toolbar.visibility)
            h.click()
            assertTrue(h.fullscreen)
            assertEquals("退出全屏", h.action.text)
            assertEquals(h.label, h.action.text)
            assertTrue(h.headers.all { it.visibility == 8 })
            assertEquals(8, h.toolbar.visibility)
            assertEquals(0, h.web.visibility)
            h.click()
            assertFalse(h.fullscreen)
            assertEquals("全屏", h.action.text)
            assertTrue(h.headers.all { it.visibility == 0 })
            assertEquals(0, h.toolbar.visibility)
        }
        assertEquals(List(40) { it % 2 == 0 }, h.changes)
    }

    @Test fun everyOtherPageExitsAndReturningToDetailStartsWithTheHeaderVisible() {
        val h = ReportFullscreenHarness()
        for (page in ReplyPage.entries.filter { it != ReplyPage.DETAIL }) {
            h.changePage(ReplyPage.DETAIL)
            h.click()
            h.changePage(page)
            assertFalse(page.name, h.fullscreen)
            assertEquals(0, h.toolbar.visibility)
            assertTrue(h.headers.all { it.visibility == 0 })
            assertEquals("全屏", h.action.text)
            h.changePage(ReplyPage.DETAIL)
            assertFalse(h.fullscreen)
        }
    }

    @Test fun hiddenPagesAndAnInvalidDrawerCannotEnterFullscreen() {
        val h = ReportFullscreenHarness()
        for (page in ReplyPage.entries.filter { it != ReplyPage.DETAIL }) {
            h.changePage(page)
            h.click()
            assertFalse(h.fullscreen)
        }
        h.changePage(ReplyPage.DETAIL)
        h.ownsDrawer = false
        h.click()
        assertFalse(h.fullscreen)
        assertTrue(h.changes.isEmpty())
    }

    @Test fun closeRestoresEvenAfterOwnershipWasLostAndCannotReenter() {
        val h = ReportFullscreenHarness()
        val color = h.window.statusBarColor
        h.click()
        h.ownsDrawer = false
        h.close()
        h.close()
        h.ownsDrawer = true
        h.toggle()
        h.click()
        assertFalse(h.fullscreen)
        assertEquals(color, h.window.statusBarColor)
        assertEquals(listOf(true, false), h.changes)
        assertTrue(h.headers.all { it.visibility == 0 })
        assertEquals(0, h.toolbar.visibility)
        assertEquals("全屏", ReportFullscreenHarness().label)
    }

    @Test fun releasingAReportResetsStateAndUnbindsTheDiscardedAction() {
        val h = ReportFullscreenHarness()
        val oldToolbar = h.toolbar
        h.click()
        h.release()
        assertFalse(h.fullscreen)
        assertEquals(0, oldToolbar.visibility)
        val previous = h.bindNewAction()
        previous.performClick()
        assertFalse(h.fullscreen)
        assertEquals("全屏", h.action.text)
        h.click()
        assertTrue(h.fullscreen)
        assertEquals("退出全屏", h.action.text)
    }

    @Test fun bothSystemBarsColorsContrastFlagsAndDecorPolicyRestoreOnEveryExit() {
        for (sdk in listOf(28, 29, 32, 33, 35)) for (dark in listOf(false, true)) for (decorFits in listOf(false, true)) {
            val h = ReportFullscreenHarness(dark, sdk, decorFits)
            val window = h.window
            val color = window.statusBarColor
            val navigation = window.navigationBarColor
            val flags = window.attributes.flags
            val systemUi = window.decorView.systemUiVisibility
            val lightStatus = window.bars.isAppearanceLightStatusBars
            val lightNavigation = window.bars.isAppearanceLightNavigationBars
            repeat(3) {
                h.click()
                assertEquals(0, window.statusBarColor)
                assertEquals(0, window.navigationBarColor)
                assertFalse(window.decorFitsSystemWindows)
                assertEquals(!dark, window.bars.isAppearanceLightStatusBars)
                assertEquals(!dark, window.bars.isAppearanceLightNavigationBars)
                assertEquals(3, window.bars.shown.last())
                assertEquals(0, window.attributes.flags and 0x0c000400)
                if (sdk >= 29) {
                    assertFalse(window.isStatusBarContrastEnforced)
                    assertFalse(window.isNavigationBarContrastEnforced)
                }
                h.restore()
                assertEquals(color, window.statusBarColor)
                assertEquals(navigation, window.navigationBarColor)
                assertEquals(flags, window.attributes.flags)
                assertEquals(systemUi, window.decorView.systemUiVisibility)
                assertEquals(lightStatus, window.bars.isAppearanceLightStatusBars)
                assertEquals(lightNavigation, window.bars.isAppearanceLightNavigationBars)
                assertTrue(window.isStatusBarContrastEnforced)
                assertTrue(window.isNavigationBarContrastEnforced)
                assertEquals(decorFits, window.decorFitsSystemWindows)
            }
            assertEquals(List(6) { it % 2 != 0 && decorFits }, window.decorPolicies)
        }
    }

    @Test fun partialEntryFailureRestoresHeaderLabelAndWindow() {
        val h = ReportFullscreenHarness()
        val color = h.window.statusBarColor
        h.failEntry = true
        assertThrows(IllegalStateException::class.java) { h.click() }
        assertFalse(h.fullscreen)
        assertTrue(h.headers.all { it.visibility == 0 })
        assertEquals(0, h.toolbar.visibility)
        assertEquals("全屏", h.action.text)
        assertEquals(color, h.window.statusBarColor)
        assertEquals(listOf(true, false), h.changes)
    }

    @Test fun fullscreenExpandsTheWindowWithoutLimitsAndRestoresDimensionsDimAndCutoutPolicy() {
        for (sdk in listOf(28, 29, 30, 33, 35)) {
            val h = ReportFullscreenHarness(sdk = sdk)
            val window = h.window
            val layout = window.attributes
            val flags = layout.flags
            val size = layout.width to layout.height
            val dim = layout.dimAmount
            val cutout = layout.layoutInDisplayCutoutMode
            val fitTypes = layout.fitInsetsTypes
            repeat(3) {
                h.click()
                assertEquals(-1 to -1, layout.width to layout.height)
                assertEquals(0x10100, layout.flags and 0x10100)
                assertEquals(0, layout.flags and (0x200 or 0x2))
                assertEquals(0f, layout.dimAmount, 0f)
                assertEquals(if (sdk >= 30) 3 else 1, layout.layoutInDisplayCutoutMode)
                assertEquals(if (sdk >= 30) 0 else fitTypes, layout.fitInsetsTypes)
                h.restore()
                assertEquals(size, layout.width to layout.height)
                assertEquals(flags, layout.flags)
                assertEquals(dim, layout.dimAmount, 0f)
                assertEquals(cutout, layout.layoutInDisplayCutoutMode)
                assertEquals(fitTypes, layout.fitInsetsTypes)
            }
            assertEquals(List(6) { if (it % 2 == 0) -1 to -1 else size }, window.layouts)
        }
    }

    @Test fun htmlPaddingUsesStatusNavigationAndCutoutInsetsWithoutNativeVerticalPaddingOrAccumulation() {
        val h = ReportFullscreenHarness()
        val original = h.content.background
        val originalColor = original?.color
        // The normal reader has already applied system insets before fullscreen starts.
        h.content.setPadding(20, 112, 20, 88)
        h.click()
        assertEquals(h.background, h.content.background?.color)
        assertFalse(h.content.fitsSystemWindows)
        assertFalse(h.content.clipToOutline)
        assertEquals(listOf(48, 0, 48, 0), with(h.reader) { listOf(paddingLeft, paddingTop, paddingRight, paddingBottom) })
        val portrait = FullscreenInsetsCompat(mapOf(
            1 to FullscreenInsets(0, 96, 0, 0), 2 to FullscreenInsets(0, 0, 0, 72),
            128 to FullscreenInsets(0, 120, 0, 0), 32 to FullscreenInsets(0, 0, 0, 80)))
        repeat(10) {
            assertEquals(FullscreenInsets(0, 120, 0, 80), h.applyInsets(portrait))
            assertEquals(listOf(20, 0, 20, 0), padding(h))
            assertHtmlInsets(h, 120, 80)
        }
        val landscape = FullscreenInsetsCompat(mapOf(
            1 to FullscreenInsets(0, 48, 0, 0), 2 to FullscreenInsets(0, 0, 72, 0),
            128 to FullscreenInsets(120, 0, 0, 0)))
        h.applyInsets(landscape)
        assertEquals(listOf(140, 0, 92, 0), padding(h))
        assertHtmlInsets(h, 48, 0)
        h.applyInsets(FullscreenInsetsCompat(emptyMap()))
        assertEquals(listOf(20, 0, 20, 0), padding(h))
        assertHtmlInsets(h, 0, 0)
        h.restore()
        assertSame(original, h.content.background)
        assertEquals(originalColor, h.content.background?.color)
        assertTrue(h.content.fitsSystemWindows)
        assertTrue(h.content.clipToOutline)
        assertEquals(listOf(20, 112, 20, 88), padding(h))
        assertEquals(listOf(48, 36, 48, 36), with(h.reader) { listOf(paddingLeft, paddingTop, paddingRight, paddingBottom) })
        h.applyInsets(portrait)
        assertEquals(listOf(20, 112, 20, 88), padding(h))
    }

    @Test fun safeInsetsKeepHiddenBarsAndUseTheMaximumOfHostCutoutImeAndGestures() {
        val h = ReportFullscreenHarness()
        h.click()
        val insets = FullscreenInsetsCompat(mapOf(
            1 to FullscreenInsets(0, 96, 0, 0), 2 to FullscreenInsets(0, 0, 0, 72),
            8 to FullscreenInsets(0, 0, 0, 800), 128 to FullscreenInsets(40, 120, 0, 0)), hiddenTypes = 3)
        assertEquals(FullscreenInsets(40, 140, 60, 800),
            h.applyInsets(insets, FullscreenInsets(0, 140, 60, 24)))
        assertEquals(listOf(60, 0, 80, 0), padding(h))
        assertHtmlInsets(h, 140, 800)
        assertEquals(listOf(135), insets.ignoringVisibility)
        h.restore()
    }

    @Test fun changingTheReportSkinUpdatesBarIconsAndBackgroundWithoutReplacingTheOriginalSnapshot() {
        val h = ReportFullscreenHarness(dark = false)
        val original = h.content.background
        val status = h.window.statusBarColor
        val flags = h.window.attributes.flags
        h.click()
        assertTrue(h.window.bars.isAppearanceLightStatusBars)
        h.dark = true
        h.background = 0xff0a0a0f.toInt()
        repeat(3) { h.refreshSkin() }
        assertFalse(h.window.bars.isAppearanceLightStatusBars)
        assertFalse(h.window.bars.isAppearanceLightNavigationBars)
        assertEquals(h.background, h.content.background?.color)
        h.dark = false
        h.background = -1
        h.refreshSkin()
        assertTrue(h.window.bars.isAppearanceLightStatusBars)
        assertTrue(h.window.bars.isAppearanceLightNavigationBars)
        h.restore()
        assertSame(original, h.content.background)
        assertEquals(status, h.window.statusBarColor)
        assertEquals(flags, h.window.attributes.flags)
        assertEquals(listOf(-1 to -1, 1080 to 2800), h.window.layouts)
    }

    @Test fun backExitsFullscreenWithoutNavigatingAndNormalBackUsesTheOriginalDestination() {
        val h = ReportFullscreenHarness()
        var backToList = 0
        fun back() { if (!h.back()) { backToList++; h.changePage(ReplyPage.HISTORY) } }
        repeat(20) {
            h.changePage(ReplyPage.DETAIL)
            h.click()
            back()
            assertFalse(h.fullscreen)
            assertEquals(ReplyPage.DETAIL, h.page)
            assertEquals(it, backToList)
            assertEquals(0, h.toolbar.visibility)
            assertTrue(h.headers.all { view -> view.visibility == 0 })
            back()
            assertEquals(it + 1, backToList)
            assertEquals(ReplyPage.HISTORY, h.page)
        }
    }

    @Test fun backKeyConsumesDownRepeatsAndUpOnlyWhileFullscreen() {
        val h = ReportFullscreenHarness()
        assertFalse(h.key(0))
        assertFalse(h.key(1))
        h.click()
        assertFalse(h.key(0, keyCode = 66))
        assertTrue(h.fullscreen)
        repeat(3) { assertTrue(h.key(0)) }
        assertTrue(h.fullscreen)
        assertTrue(h.key(1))
        assertFalse(h.fullscreen)
        assertEquals(ReplyPage.DETAIL, h.page)
        assertEquals(listOf(true, false), h.changes)
        assertFalse(h.key(0))
        assertFalse(h.key(1))
    }

    @Test fun canceledBackKeepsFullscreenAndAConsumedDownNeverLeaksItsUpAfterPageSwitch() {
        val h = ReportFullscreenHarness()
        h.click()
        assertTrue(h.key(0))
        assertTrue(h.key(1, canceled = true))
        assertTrue(h.fullscreen)
        assertTrue(h.key(0))
        h.changePage(ReplyPage.HISTORY)
        assertTrue(h.key(1))
        assertFalse(h.key(1))
        assertEquals(ReplyPage.HISTORY, h.page)
    }

    @Test fun gestureCallbacksExistOnlyDuringFullscreenAndAreRemovedOnEveryExit() {
        for (sdk in listOf(28, 32, 33, 35)) {
            val h = ReportFullscreenHarness(sdk = sdk)
            val dispatcher = h.window.onBackInvokedDispatcher
            repeat(3) {
                h.click()
                h.bindGesture()
                h.bindGesture()
                assertEquals(if (sdk >= 33) 1 else 0, dispatcher.callbacks.size)
                if (sdk >= 33) dispatcher.gesture() else assertTrue(h.back())
                assertFalse(h.fullscreen)
                assertEquals(ReplyPage.DETAIL, h.page)
                assertTrue(dispatcher.callbacks.isEmpty())
            }
            for (exit in listOf<() -> Unit>({ h.changePage(ReplyPage.HISTORY) }, { h.release() }, { h.close() })) {
                h.changePage(ReplyPage.DETAIL)
                h.bindNewAction()
                h.click()
                h.bindGesture()
                exit()
                assertFalse(h.fullscreen)
                assertTrue(dispatcher.callbacks.isEmpty())
            }
            assertEquals(if (sdk >= 33) 6 else 0, dispatcher.registrations)
            assertEquals(dispatcher.registrations, dispatcher.removals)
        }
    }

    @Test fun drawerBindsTheWholeToolbarAndBothKeyAndGestureBackBeforeNormalPageBack() {
        val history = File("src/main/java/dev/jev/wechatmood/report/ReportHistoryDialog.kt").readText()
        assertTrue(history.contains("onDetailToolbar(heading)"))
        val navigation = source("ReplyDrawerReportNavigation")
        assertTrue(navigation.contains("onDetailToolbar = { bindToolbar(it) }"))
        assertTrue(navigation.contains("bindToolbar = ::bindReportToolbar"))
        assertTrue(source("ReplyDrawerView").contains("reportFullscreen.bindToolbar(toolbar)"))
        val controller = source("ReplyDrawerController")
        assertTrue(controller.contains("window.setOnKeyListener { _, keyCode, event -> reportFullscreen.onBackKey(keyCode, event) }"))
        assertTrue(controller.contains("policy.bindBack { drawer.reportFullscreen.onBackPressed() }"))
        val back = controller.substringAfter("pageBack = {").substringBefore("drawerScope.launch")
        assertTrue(back.indexOf("reportFullscreen.onBackPressed()") in 0 until back.indexOf("ReplyPage.HOME"))
        assertTrue(back.contains("ReplyPage.DETAIL) { showPage(ReplyPage.HISTORY); true }"))
    }

    @Test fun appBackCallbackIsEnabledOnlyInFullscreenAndCleanupRestoresItsToolbarAndWindow() {
        val app = File("src/main/java/dev/jev/wechatmood/ui/ReportViewActivity.kt").readText()
        assertTrue(app.contains("OnBackPressedCallback(false)"))
        assertTrue(app.contains("override fun handleOnBackPressed() { reportFullscreen.onBackPressed() }"))
        assertTrue(app.contains("onBackPressedDispatcher.addCallback(this, exitFullscreen)"))
        assertTrue(app.contains("exitFullscreen.isEnabled = fullscreen"))
        assertTrue(app.contains("reportFullscreen.bindToolbar(binding.toolbar)"))
        assertTrue(app.contains("fullscreenContent.applyInsets(ReplyReportFullscreenInsets.resolve(insets))"))
        assertTrue(app.substringAfter("override fun onStop()").substringBefore("private fun showDownloadMessage").contains("reportFullscreen.restore()"))
        val close = app.substringAfter("override fun onDestroy()")
        assertTrue(close.indexOf("reportFullscreen.close()") in 0 until close.indexOf("web?.let"))
    }

    @Test fun pageAndWindowCleanupAreWiredBeforeDisplayAndBeforeDrawerTaskCancellation() {
        val view = source("ReplyDrawerView")
        val show = view.substringAfter("fun showPage(").substringBefore("fun secondaryPage(")
        assertTrue(show.indexOf("fitPageWindow(fromPage, page)") in 0 until show.indexOf("pageHost.show(page"))
        assertTrue(show.indexOf("reportFullscreen.onPageChanged(page)") > show.indexOf("pageHost.show(page"))
        val controller = source("ReplyDrawerController")
        val close = controller.substringAfter("private fun close()")
        assertTrue(close.indexOf("reportFullscreen.close()") in 0 until close.indexOf("tasks.close()"))
        assertTrue(close.indexOf("fullscreenWindow?.restore()") < close.indexOf("reports.close()"))
        val history = File("src/main/java/dev/jev/wechatmood/report/ReportHistoryDialog.kt").readText()
        val release = history.substringAfter("private fun releasePage()")
        assertTrue(release.indexOf("onReleaseDetail()") in 0 until release.indexOf("detail.removeAllViews()"))
    }

    @Test fun topInsetsUseAuthoredPaddingAndReturnToZeroWithoutChangingWidthRules() {
        val fit = source("ReplyDrawerController").substringAfter("private fun fitWindow(").substringBefore("private fun variantCount(")
        assertTrue(fit.contains("val statusTop = if (fullscreen)"))
        assertTrue(fit.contains("val safe = ReplyReportFullscreenInsets.resolve(resolvedInsets, bars)"))
        assertTrue(fit.contains("if (fullscreen) safe.top else 0"))
        assertTrue(fit.contains("if (fullscreen) drawer.setSafeInsets(safe.left, safe.right, safe.bottom, statusTop)"))
        assertTrue(fit.contains("drawer.setSafeInsets(bars.left, bars.right, maxOf(bars.bottom, imeBottom, gestureBottom), statusTop)"))
        assertTrue(fit.contains("WindowInsetsCompat.Type.navigationBars() or"))
        assertTrue(fit.contains("WindowInsetsCompat.Type.mandatorySystemGestures()"))
        val padding = source("ReplyDrawerView").substringAfter("fun setSafeInsets(").substringBefore("val pageHost =")
        assertTrue(padding.contains("val safeTop = contentPaddingTop + top"))
        assertTrue(padding.contains("body.setPadding(safeLeft, safeTop, safeRight, safeBottom)"))
        assertFalse(padding.contains("body.paddingTop + top"))
        val policy = source("ReplyReportFullscreen")
        assertFalse(policy.contains("hide(") || policy.contains("activity.window"))
    }

    @Test fun bothReadersBindContentBackgroundAndInsetsToTheSameReversibleWindowPolicy() {
        val controller = source("ReplyDrawerController")
        val entry = controller.substringAfter("private fun setReportFullscreen(").substringBefore("private fun fitWindow(")
        assertTrue(entry.contains("drawer.setReportFullscreenContent(fullscreen)"))
        assertTrue(entry.contains("policy.enter(dark = drawer.reportUsesDarkBackground)"))
        assertTrue(entry.contains("else policy.restore()"))
        val view = source("ReplyDrawerView")
        assertTrue(view.contains("skin == ReportSkin.WRAPPED || theme.dark"))
        assertTrue(view.contains("if (fullscreen) {") && view.contains("fullscreenContent.enter(reportBackground)"))
        assertTrue(view.contains("fullscreenContent.restore()"))
        assertTrue(view.contains("ReplyReportFullscreenContent(body) { reportSafeInsets(it) }"))
        assertTrue(source("ReplyDrawerReportNavigation").contains("bindReportSafeInsets(reportHistory::setSafeInsets)"))
        assertTrue(source("ReplyDrawerReportNavigation").contains("detailPresentation = ::setReportPresentation"))
        val history = File("src/main/java/dev/jev/wechatmood/report/ReportHistoryDialog.kt").readText()
        assertTrue(history.contains("onDetailPresentation(selected, background)"))
        assertTrue(history.contains("htmlSafeArea.applyInsets(safe.top, safe.bottom)"))
        val app = File("src/main/java/dev/jev/wechatmood/ui/ReportViewActivity.kt").readText()
        val binding = app.substringAfter("private fun bindFullscreen()").substringBefore("private fun updateSaveActions()")
        assertTrue(binding.contains("displayedSkin == ReportSkin.WRAPPED ||"))
        assertTrue(binding.contains("fullscreenContent.enter(imageBackground)"))
        assertTrue(binding.contains("fullscreenWindow.enter(dark)"))
        assertTrue(binding.contains("fullscreenWindow.restore()"))
        assertTrue(binding.contains("fullscreenContent.restore()"))
        assertTrue(binding.contains("ReplyReportFullscreenInsets.resolve(insets)"))
        assertTrue(binding.contains("ReplyReportFullscreenContent(binding.root, binding.contentArea)"))
        assertTrue(binding.contains("htmlSafeArea.applyInsets(safe.top, safe.bottom)"))
    }

    @Test fun exitingBeforePageFinishedClearsHtmlInsetsAndRepeatedSessionsRestoreEveryNativePadding() {
        val h = ReportFullscreenHarness()
        val insets = FullscreenInsetsCompat(mapOf(1 to FullscreenInsets(0, 130, 0, 0),
            2 to FullscreenInsets(0, 0, 0, 72)))
        repeat(20) {
            h.click()
            h.applyInsets(insets)
            val html = h.prepareHtml("<html><head></head><body><header class=\"hero\"></header></body></html>")
            assertTrue(html.contains("data-report-safe-area"))
            assertTrue(html.contains("'wrapped'"))
            h.pageFinished()
            assertHtmlInsets(h, 130, 72)
            h.back()
            h.pageFinished()
            assertHtmlInsets(h, 0, 0)
            assertEquals(listOf(20, 16, 20, 16), padding(h))
            assertEquals(36, h.reader.paddingTop)
            assertEquals(36, h.reader.paddingBottom)
            h.applyInsets(insets)
            h.pageFinished()
            assertHtmlInsets(h, 0, 0)
        }
    }

    @Test fun skinReloadReusesLatestInsetsAndZeroInsetsDropTheFullscreenCssOverrides() {
        val h = ReportFullscreenHarness()
        h.click()
        h.applyInsets(FullscreenInsetsCompat(mapOf(128 to FullscreenInsets(0, 140, 0, 0),
            32 to FullscreenInsets(0, 0, 0, 96))))
        val wrapped = h.prepareHtml("<html><head></head><body><header class=\"hero\"></header></body></html>")
        assertTrue(wrapped.indexOf("<style>") < wrapped.indexOf("</head>"))
        assertTrue(wrapped.indexOf("<script>") < wrapped.indexOf("</head>"))
        h.pageFinished()
        assertTrue(h.web.scripts.last().contains("'wrapped'"))
        assertHtmlInsets(h, 140, 96)
        h.prepareHtml("<html><head></head><body><main></main></body></html>")
        h.pageFinished()
        assertTrue(h.web.scripts.last().contains("'classic'"))
        assertHtmlInsets(h, 140, 96)
        h.restore()
        h.pageFinished()
        assertHtmlInsets(h, 0, 0)
        assertTrue(h.web.scripts.last().contains("else root.removeAttribute('data-report-safe-area')"))
    }

    private fun assertHtmlInsets(h: ReportFullscreenHarness, top: Int, bottom: Int) {
        assertEquals(0, h.web.paddingTop)
        assertEquals(0, h.web.paddingBottom)
        val script = h.web.scripts.last()
        assertTrue(script, script.contains("'--report-safe-top', ($top / scale)"))
        assertTrue(script, script.contains("'--report-safe-bottom', ($bottom / scale)"))
    }

    private fun padding(h: ReportFullscreenHarness) = with(h.content) { listOf(paddingLeft, paddingTop, paddingRight, paddingBottom) }

    private fun source(name: String) = File("src/main/java/dev/jev/wechatmood/hook/$name.kt").readText()
}
