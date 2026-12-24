package dev.jev.wechatmood.report

import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** Contracts for the drawer/app reader boundaries; device font rendering is checked separately. */
class ReportReaderLayoutTest {
    private fun source(path: String) = File("src/main/java/dev/jev/wechatmood/$path").readText()
    private fun drawer() = source("report/ReportHistoryDialog.kt")

    @Test fun readerContentAndItsAncestorsHaveNoHorizontalInsetsInXml() {
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File("src/main/res/layout/report_page.xml"))
        val elements = document.getElementsByTagName("*")
        val content = (0 until elements.length).map { elements.item(it) as Element }
            .single { it.getAttribute("android:id") == "@+id/contentArea" }
        assertEquals("0dp", content.getAttribute("android:paddingHorizontal"))
        var element: Element? = content
        while (element != null) {
            assertEquals("match_parent", element.getAttribute("android:layout_width"))
            for (attribute in listOf("padding", "paddingHorizontal", "paddingStart", "paddingEnd", "paddingLeft", "paddingRight",
                "layout_margin", "layout_marginHorizontal", "layout_marginStart", "layout_marginEnd", "layout_marginLeft", "layout_marginRight")) {
                val value = element.getAttribute("android:$attribute")
                assertTrue("$attribute=$value", value.isEmpty() || value == "0dp")
            }
            element = element.parentNode as? Element
        }
        val list = source("ui/ReportListActivity.kt")
        assertTrue(list.contains("val horizontal = (resources.displayMetrics.density * 16).toInt()"))
        assertTrue(list.contains("binding.contentArea.setPadding(horizontal, binding.contentArea.paddingTop, horizontal, binding.contentArea.paddingBottom)"))
    }

    @Test fun readerFullscreenUsesTheExistingDrawerAndNeverCreatesAnotherWindow() {
        val mode = "Full" + "screen"
        assertFalse(File("src/main/java/dev/jev/wechatmood/report/Report$mode.kt").exists())
        val sources = File("src/main/java/dev/jev/wechatmood/report").walkTopDown()
            .filter { it.extension == "kt" }.map { it.readText() }.toList() +
            listOf(source("hook/ReplyDrawerReportNavigation.kt"),
                File("src/main/res/layout/report_page.xml").readText())
        for (text in sources) {
            assertFalse(text.contains("decorFitsSystemWindows", ignoreCase = true))
            assertFalse(text.contains("ReportFullscreenWindow"))
        }
        assertFalse(drawer().contains("setContentView(") || drawer().contains("activity.window"))
        assertTrue(drawer().contains("onFullscreenAction(fullscreen)"))
        val fullscreen = source("hook/ReplyReportFullscreen.kt")
        assertFalse(fullscreen.contains("Dialog(") || fullscreen.contains("Activity"))
        assertTrue(source("hook/ReplyDrawerController.kt").contains("ReplyReportFullscreenWindow(panelWindow,"))
        val app = source("ui/ReportViewActivity.kt")
        assertTrue(app.contains("ReplyReportFullscreenWindow(window,"))
        assertTrue(app.contains("reportFullscreen.bindToolbar(binding.toolbar)"))
        assertFalse(app.contains("Dialog(this") || app.contains("WindowManager.LayoutParams"))
    }

    @Test fun drawerBarKeepsBackTitleStyleAndDownloadInOrderWithinItsMeasuredWidth() {
        val history = drawer()
        assertTrue(history.contains("ReportDetailToolbar(activity, theme, back, title, skin, save, fullscreen)"))
        val heading = source("report/ReportDetailToolbar.kt")
        assertTrue(heading.contains("listOf(skin, more, save, fullscreen)"))
        assertTrue(heading.contains("addView(title, LayoutParams(0, -2, 1f)"))
        assertTrue(heading.contains("skin.visibility = if (overflow) View.GONE else View.VISIBLE"))
        assertTrue(heading.contains("menu.add(\"样式\").isEnabled = skin.isEnabled"))
        assertFalse(heading.contains("save.visibility") || heading.contains("fullscreen.visibility"))
        assertTrue(history.contains("ellipsize = TextUtils.TruncateAt.END"))
        assertTrue(history.contains("detail.addView(heading, LinearLayout.LayoutParams(-1, -2))"))
        assertFalse(history.contains("HorizontalScrollView"))
        assertTrue(history.contains("minimumWidth = theme.dp(48)"))
        assertTrue(source("hook/ReplyTheme.kt").contains("minHeight = dp(48)"))
    }

    @Test fun commonHeadingVersionWeatherAndDividerAreMountedAboveTheCollapsibleReader() {
        val view = source("hook/ReplyDrawerView.kt")
        val heading = view.substringAfter("fun mountHeading(").substringBefore("val progress =")
        val markers = listOf("body.addView(reportHeading)", "BuildConfig.VERSION_NAME", "ReplyWeatherRow(",
            "body.addView(line().also { reportHeaderViews += it }", "body.addView(pageHost,")
        assertTrue(markers.all(heading::contains))
        assertEquals(markers, markers.sortedBy(heading::indexOf))
        assertFalse(heading.contains("visibility") || heading.contains("ReplyPage.DETAIL"))
        assertTrue(heading.contains("reportHeaderViews += reportHeading"))
        assertEquals(3, Regex(Regex.escape(".also { reportHeaderViews += it }")).findAll(heading).count())
        assertTrue(source("hook/ReplyDrawerReportNavigation.kt").contains("pageHost.addPage(ReplyPage.DETAIL, reportHistory.detail)"))
    }

    @Test fun readerFillsTheRemainingDrawerHeightWithoutMeasuringHomeContent() {
        val host = source("hook/ReplyPageHost.kt")
        assertTrue(host.contains(
            "addView(view, LayoutParams(-1, if (page == ReplyPage.DETAIL || page == ReplyPage.AGENT) -1 else -2))"))
        assertFalse(host.contains("measureChild(home,") || host.contains("home.measuredHeight"))
        assertTrue(source("hook/ReplyDrawerView.kt").contains("body.addView(pageHost, LinearLayout.LayoutParams(-1, -2, 1f))"))
        assertTrue(drawer().contains("detail.addView(area, LinearLayout.LayoutParams(-1, 0, 1f))"))
        assertFalse(drawer().contains("theme.dp(420)"))
    }

    @Test fun historyListMeasuresItsRowsWithoutAFixedEmptyViewport() {
        val history = drawer().substringAfter("private val listContent =").substringBefore("val content =")
        assertTrue(history.contains("addView(area, LinearLayout.LayoutParams(-1, -2, 1f)"))
        assertFalse(history.contains("theme.dp(320)"))
        assertTrue(history.contains("addView(list, FrameLayout.LayoutParams(-1, -1))"))
        assertTrue(history.contains("list.emptyView = status"))
    }

    @Test fun onlyWrappedDetailExtendsIntoTheDrawerSidePadding() {
        val history = drawer()
        assertTrue(history.contains("val wrapped = selected == ReportSkin.WRAPPED"))
        assertTrue(history.contains("onDetailWidth(wrapped)"))
        assertTrue(history.substringAfter("private fun releasePage()").contains("onDetailWidth(false)"))
        val navigation = source("hook/ReplyDrawerReportNavigation.kt")
        assertTrue(navigation.contains("onDetailWidth = { detailWidth(it) }"))
        assertTrue(navigation.contains("detailWidth = ::setReportDetailWidth"))
        val view = source("hook/ReplyDrawerView.kt")
        val width = view.substringAfter("private fun updatePageWidth()").substringBefore("fun showPage(")
        assertTrue(width.contains("pageHost.navigation.current == ReplyPage.DETAIL && reportDetailFullWidth"))
        assertTrue(width.contains("-contentPaddingLeft else 0"))
        assertTrue(width.contains("-contentPaddingRight else 0"))
        assertTrue(view.contains("val safeLeft = contentPaddingLeft + left"))
        assertTrue(view.contains("val safeRight = contentPaddingRight + right"))
        assertTrue(width.contains("body.clipToPadding = !fullWidth"))
        assertFalse(width.contains("body.setPadding(") || width.contains("height ="))
        assertTrue(view.substringAfter("fun showPage(").substringBefore("fun secondaryPage(").contains("updatePageWidth()"))
    }

    @Test fun appReaderRemovesWrappedInsetsAndRestoresClassicInsetsOnEverySkinChange() {
        val activity = source("ui/ReportViewActivity.kt")
        val display = activity.substringAfter("private fun showHtml(").substringBefore("override fun onDestroy()")
        assertTrue(display.contains("val horizontal = if (wrapped) 0 else (resources.displayMetrics.density * 16).toInt()"))
        assertTrue(display.contains("val vertical = if (wrapped) 0 else (resources.displayMetrics.density * 12).toInt()"))
        assertTrue(display.indexOf("binding.contentArea.setPadding(horizontal, vertical, horizontal, vertical)") <
            display.indexOf("web?.let { viewer ->"))
        assertFalse(display.contains("binding.toolbar") || display.contains("binding.root.setPadding"))
    }

    @Test fun bothWebViewsFillTheirParentWithNoPaddingOrScrollbarGutter() {
        for (text in listOf(drawer(), source("ui/ReportViewActivity.kt"))) {
            assertTrue(text.contains("setPadding(0, 0, 0, 0)"))
            assertTrue(text.contains("scrollBarStyle = View.SCROLLBARS_INSIDE_OVERLAY"))
            assertTrue(text.contains("FrameLayout.LayoutParams(-1, -1)"))
            assertFalse(text.contains("MarginLayoutParams"))
        }
    }

    @Test fun readAndWebViewFailuresKeepTheReturnActionInTheDrawer() {
        val history = drawer()
        for (failure in listOf(
            history.substringAfter("private fun showReadFailure(").substringBefore("private fun open("),
            history.substringAfter("private fun showWebViewFailure(").substringBefore("private fun confirmDelete("),
        )) {
            assertTrue(failure.indexOf("releasePage()") in 0 until failure.indexOf("addFailureHeading()"))
            assertTrue(failure.contains("onDetail()"))
        }
        val heading = history.substringAfter("private fun addFailureHeading()").substringBefore("private fun showError(")
        assertTrue(heading.contains("detailAction(\"‹ 返回\", click = ::backToList)"))
        assertTrue(heading.contains("LinearLayout.LayoutParams(-2, -2)"))
    }
}
