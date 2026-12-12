package dev.jev.wechatmood.hook

import dev.jev.wechatmood.support.ReportFullscreenHarness
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ReplyReportFullscreenTest {
    @Test fun enteringHidesEveryHeaderViewAndExitingRestoresViewsAndActionLabel() {
        val h = ReportFullscreenHarness()
        repeat(20) {
            assertFalse(h.fullscreen)
            assertEquals("全屏", h.action.text)
            assertTrue(h.headers.all { it.visibility == 0 })
            h.click()
            assertTrue(h.fullscreen)
            assertEquals("退出全屏", h.action.text)
            assertEquals(h.label, h.action.text)
            assertTrue(h.headers.all { it.visibility == 8 })
            assertEquals(0, h.action.visibility)
            h.click()
            assertFalse(h.fullscreen)
            assertEquals("全屏", h.action.text)
            assertTrue(h.headers.all { it.visibility == 0 })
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
        assertEquals("全屏", ReportFullscreenHarness().label)
    }

    @Test fun releasingAReportResetsStateAndUnbindsTheDiscardedAction() {
        val h = ReportFullscreenHarness()
        h.click()
        h.release()
        assertFalse(h.fullscreen)
        val previous = h.bindNewAction()
        previous.performClick()
        assertFalse(h.fullscreen)
        assertEquals("全屏", h.action.text)
        h.click()
        assertTrue(h.fullscreen)
        assertEquals("退出全屏", h.action.text)
    }

    @Test fun windowStatusColorContrastFlagsAndDecorPolicyRestoreOnEveryExit() {
        for (sdk in listOf(28, 29, 35)) for (dark in listOf(false, true)) {
            val h = ReportFullscreenHarness(dark, sdk)
            val window = h.window
            val color = window.statusBarColor
            val flags = window.attributes.flags
            val systemUi = window.decorView.systemUiVisibility
            val lightStatus = window.bars.isAppearanceLightStatusBars
            repeat(3) {
                h.click()
                assertEquals(0, window.statusBarColor)
                assertFalse(window.decorFitsSystemWindows)
                assertEquals(!dark, window.bars.isAppearanceLightStatusBars)
                assertEquals(1, window.bars.shown.last())
                assertEquals(0, window.attributes.flags and 0x400)
                if (sdk >= 29) assertFalse(window.isStatusBarContrastEnforced)
                h.restore()
                assertEquals(color, window.statusBarColor)
                assertEquals(flags, window.attributes.flags)
                assertEquals(systemUi, window.decorView.systemUiVisibility)
                assertEquals(lightStatus, window.bars.isAppearanceLightStatusBars)
                assertTrue(window.isStatusBarContrastEnforced)
            }
            assertEquals(List(6) { false }, window.decorPolicies)
        }
    }

    @Test fun partialEntryFailureRestoresHeaderLabelAndWindow() {
        val h = ReportFullscreenHarness()
        val color = h.window.statusBarColor
        h.failEntry = true
        assertThrows(IllegalStateException::class.java) { h.click() }
        assertFalse(h.fullscreen)
        assertTrue(h.headers.all { it.visibility == 0 })
        assertEquals("全屏", h.action.text)
        assertEquals(color, h.window.statusBarColor)
        assertEquals(listOf(true, false), h.changes)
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
        assertTrue(fit.contains("drawer.setSafeInsets(bars.left, bars.right, maxOf(bars.bottom, imeBottom), statusTop)"))
        val padding = source("ReplyDrawerView").substringAfter("fun setSafeInsets(").substringBefore("val pageHost =")
        assertTrue(padding.contains("val safeTop = contentPaddingTop + top"))
        assertTrue(padding.contains("body.setPadding(safeLeft, safeTop, safeRight, safeBottom)"))
        assertFalse(padding.contains("body.paddingTop + top"))
        val policy = source("ReplyReportFullscreen")
        assertFalse(policy.contains("hide(") || policy.contains("activity.window"))
    }

    private fun source(name: String) = File("src/main/java/dev/jev/wechatmood/hook/$name.kt").readText()
}
