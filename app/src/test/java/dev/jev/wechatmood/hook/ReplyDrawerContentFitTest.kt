package dev.jev.wechatmood.hook

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ReplyDrawerContentFitTest {
    @Test fun onlySecondaryPagesRequestContentFitsOutsideImeAndFullscreen() {
        val secondary = setOf(ReplyPage.STYLE, ReplyPage.PROFILE, ReplyPage.REPORT, ReplyPage.HISTORY,
            ReplyPage.SEARCH, ReplyPage.GROUP_ROLES, ReplyPage.DATA_TOOLS, ReplyPage.MORE)
        for (page in ReplyPage.entries) {
            assertEquals(page.name, page in secondary, ReplyDrawerContentFit.isSecondary(page))
            for (ime in listOf(false, true)) for (fullscreen in listOf(false, true)) {
                assertEquals("$page ime=$ime fullscreen=$fullscreen", page in secondary && !ime && !fullscreen,
                    ReplyDrawerContentFit.shouldRequest(page, ime, fullscreen))
            }
        }
    }

    @Test fun contentGrowthStartsAtTheFourPixelThresholdAndNeverExceedsTheCap() {
        assertEquals(64L, ReplyDrawerContentFit.RECHECK_DELAY_MS)
        assertEquals(4, ReplyDrawerContentFit.MIN_CHANGE_PX)
        for (page in ReplyPage.entries.filter(ReplyDrawerContentFit::isSecondary)) {
            assertEquals(page.name, 600, height(page, 603, 600))
            assertEquals(page.name, 604, height(page, 604, 600))
            assertEquals(page.name, 950, height(page, 4000, 600))
            assertEquals(page.name, 950, height(page, 4000, 1000))
        }
    }

    @Test fun repeatedStreamingLayoutsOnlyGrowTheCurrentSecondaryPage() {
        var current = 360
        for ((measured, expected) in listOf(360 to 360, 361 to 360, 364 to 364, 720 to 720,
            700 to 720, 720 to 720, 4000 to 950, 800 to 950)) {
            current = height(ReplyPage.REPORT, measured, current)
            assertEquals("measured=$measured", expected, current)
        }
    }

    @Test fun pageOpenImeAndResultFitsCanShrinkToFreshNaturalContent() {
        for (reason in ReplyDrawerHeightReason.entries.filter { it != ReplyDrawerHeightReason.CONTENT }) {
            assertEquals(reason.name, 360, height(ReplyPage.PROFILE, 360, 950, reason = reason))
        }
    }

    @Test fun changedBoundsAndMissingPreviousMeasurementsUseFreshContent() {
        assertEquals(360, height(ReplyPage.HISTORY, 360, 950, environmentUnchanged = false))
        assertEquals(360, height(ReplyPage.HISTORY, 360, 0))
        assertEquals(360, height(ReplyPage.HISTORY, 360, -1))
    }

    @Test fun homeAndDetailKeepTheirExistingMeasurementForEveryFitReason() {
        for (page in listOf(ReplyPage.HOME, ReplyPage.DETAIL)) {
            for (reason in ReplyDrawerHeightReason.entries) {
                assertEquals("$page/$reason", 360, height(page, 360, 950, reason = reason))
                assertEquals("$page/$reason", 880, height(page, 880, 360, reason = reason))
            }
        }
    }

    @Test fun secondaryMeasurementsObserveAsyncRowsAndReleaseListenersWithTheDrawer() {
        val view = source("hook/ReplyDrawerView")
        assertTrue(view.contains("ViewTreeObserver.OnGlobalLayoutListener"))
        assertTrue(view.contains("secondaryContentSignature != signature"))
        assertTrue(view.contains("!measuringWindowHeight && !isWindowHeightAnimating && !isHomeWindowHeightAnimating"))
        assertTrue(view.contains("viewTreeObserver.addOnGlobalLayoutListener(secondaryContentLayoutListener)"))
        assertTrue(view.contains("viewTreeObserver.removeOnGlobalLayoutListener(secondaryContentLayoutListener)"))
        assertTrue(view.contains("if (view is AdapterView<*>) view.count"))
        val measure = view.substringAfter("fun measureWindowHeight(").substringBefore("fun setExpandedResults(")
        assertTrue(measure.contains("if (ReplyDrawerContentFit.isSecondary(pageHost.navigation.current))"))
        assertTrue(measure.contains("pageHost.measure("))
        assertTrue(measure.contains("chromeHeight + pageHost.measuredHeight"))
        assertTrue(measure.contains("View.MeasureSpec.UNSPECIFIED"))
        val controller = source("hook/ReplyDrawerController")
        assertTrue(controller.contains("drawer.onContentHeightChanged ="))
        assertTrue(controller.contains("ReplyDrawerContentFit.shouldRequest("))
        assertTrue(controller.contains("delayMillis = ReplyDrawerContentFit.RECHECK_DELAY_MS"))
        assertTrue(controller.contains("ReplyDrawerContentFit.isSecondary(page) && imeVisible"))
        assertTrue(controller.contains("ReplyDrawerContentFit.height(page,"))
        assertTrue(controller.substringAfter("private fun close()").contains("drawer.onContentHeightChanged = null"))
        val history = source("report/ReportHistoryDialog")
        val replace = history.substringAfter("fun replace(values: List<ReportHistoryEntry>)").substringBefore("override fun getCount()")
        assertTrue(replace.indexOf("notifyDataSetChanged()") in 0 until replace.indexOf("onContentHeightChanged?.invoke()"))
        assertTrue(history.contains("View.MeasureSpec.AT_MOST) else heightMeasureSpec"))
        assertTrue(history.substringAfter("fun dismiss()").contains("onContentHeightChanged = null"))
        val navigation = source("hook/ReplyDrawerReportNavigation")
        assertTrue(navigation.contains("reportHistory.onContentHeightChanged ="))
        assertTrue(navigation.contains("if (pageHost.navigation.current == ReplyPage.HISTORY) onContentHeightChanged?.invoke()"))
    }

    private fun height(page: ReplyPage, measured: Int, previous: Int,
        reason: ReplyDrawerHeightReason = ReplyDrawerHeightReason.CONTENT, environmentUnchanged: Boolean = true) =
        ReplyDrawerContentFit.height(page, measured, previous, 950, reason, environmentUnchanged)

    private fun source(name: String) = File("src/main/java/dev/jev/wechatmood/$name.kt").readText()
}
