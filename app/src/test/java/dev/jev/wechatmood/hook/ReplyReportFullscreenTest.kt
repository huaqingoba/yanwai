package dev.jev.wechatmood.hook

import dev.jev.wechatmood.support.ReportFullscreenHarness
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
        assertTrue(app.contains("WindowInsetsCompat.Type.mandatorySystemGestures()"))
        assertTrue(app.substringAfter("override fun onStop()").substringBefore("private fun showDownloadMessage").contains("reportFullscreen.restore()"))
        val close = app.substringAfter("override fun onDestroy()")
        assertTrue(close.indexOf("reportFullscreen.close()") in 0 until close.indexOf("web?.let"))
    }

    @Test fun pageAndWindowCleanupAreWiredBeforeDisplayAndBeforeDrawerTaskCancellation() {
        val view = source("ReplyDrawerView")
        val show = view.substringAfter("fun showPage(").substringBefore("fun secondaryPage(")
        assertTrue(show.indexOf("reportFullscreen.onPageChanged(page)") in 0 until show.indexOf("fitWindow()"))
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
        assertTrue(fit.contains("getInsets(WindowInsetsCompat.Type.statusBars())?.top ?: 0) else 0"))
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

    private fun source(name: String) = File("src/main/java/dev/jev/wechatmood/hook/$name.kt").readText()
}
