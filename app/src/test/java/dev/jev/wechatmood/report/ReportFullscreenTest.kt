package dev.jev.wechatmood.report

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ReportFullscreenTest {
    @Test fun everyVisitStartsNormalAndDoesNotRestoreAStateFromAnotherVisit() {
        val calls = mutableListOf<String>()
        val first = ReportFullscreenState({ calls += "enter" }, { calls += "leave" })
        assertFalse(first.isFullscreen)
        assertEquals("全屏", first.label)
        first.toggle()
        assertTrue(first.isFullscreen)
        assertEquals("退出全屏", first.label)
        val next = ReportFullscreenState({ calls += "next enter" }, { calls += "next leave" })
        assertFalse(next.isFullscreen)
        assertEquals("全屏", next.label)
        next.close()
        first.close()
        assertEquals(listOf("enter", "leave"), calls)
    }

    @Test fun repeatedEntriesPairEveryEnterWithExactlyOneRestore() {
        val calls = mutableListOf<String>()
        val state = ReportFullscreenState({ calls += "enter" }, { calls += "leave" })
        repeat(20) {
            state.toggle()
            state.toggle()
            state.restore()
            assertFalse(state.isFullscreen)
            assertEquals("全屏", state.label)
        }
        assertEquals(List(20) { listOf("enter", "leave") }.flatten(), calls)
        state.close()
        assertEquals(40, calls.size)
    }

    @Test fun destroyOrDismissRestoresOnceAndRejectsLateClicks() {
        for (active in listOf(false, true)) {
            val calls = mutableListOf<String>()
            val state = ReportFullscreenState({ calls += "enter" }, { calls += "leave" })
            if (active) state.toggle()
            state.close()
            state.close()
            state.restore()
            state.toggle()
            assertFalse(state.isFullscreen)
            assertEquals(if (active) listOf("enter", "leave") else emptyList<String>(), calls)
        }
    }

    @Test fun failedPartialEntryRestoresAndAllowsRetry() {
        val calls = mutableListOf<String>()
        var fail = true
        val state = ReportFullscreenState({ calls += "enter"; if (fail) error("show failed") }, { calls += "leave" })
        assertThrows(IllegalStateException::class.java) { state.toggle() }
        assertFalse(state.isFullscreen)
        assertEquals("全屏", state.label)
        fail = false
        state.toggle()
        state.close()
        assertEquals(listOf("enter", "leave", "enter", "leave"), calls)
    }

    @Test fun callbacksCanReenterCleanupWithoutRestoringTwice() {
        var leaves = 0
        lateinit var state: ReportFullscreenState
        state = ReportFullscreenState({}, { leaves++; state.restore() })
        state.toggle()
        state.close()
        assertEquals(1, leaves)
        assertFalse(state.isFullscreen)
    }

    @Test fun windowUsesVisibleTransparentBarsAndRestoresEveryChangedWindowProperty() {
        val source = source("report/ReportFullscreen.kt")
        val enter = source.substringAfter("fun enter(skin:").substringBefore("fun updateSkin(")
        val restore = source.substringAfter("val saved = snapshot ?: return")
        assertTrue(enter.contains("WindowCompat.setDecorFitsSystemWindows(window, false)"))
        assertTrue(restore.contains("WindowCompat.setDecorFitsSystemWindows(window, normalDecorFitsSystemWindows)"))
        assertTrue(enter.contains("window.statusBarColor = Color.TRANSPARENT"))
        assertTrue(restore.contains("window.statusBarColor = saved.statusColor"))
        assertTrue(enter.contains("window.navigationBarColor = Color.TRANSPARENT"))
        assertTrue(restore.contains("window.navigationBarColor = saved.navigationColor"))
        assertTrue(enter.contains("bars.show(WindowInsetsCompat.Type.systemBars())"))
        assertFalse(source.contains(".hide(") || source.contains("FLAG_FULLSCREEN") || source.contains("requestedOrientation"))
        assertTrue(enter.contains("WindowInsetsCompat.Type.statusBars()"))
        assertTrue(enter.contains("WindowInsetsCompat.Type.navigationBars()"))
        assertTrue(enter.contains("WindowInsetsCompat.Type.displayCutout()"))
        assertTrue(enter.contains("padding.top + status.top"))
        assertTrue(enter.contains("content.fitsSystemWindows = false"))
        assertTrue(restore.contains("content.fitsSystemWindows = saved.fitsSystemWindows"))
        assertTrue(restore.contains("setOnApplyWindowInsetsListener(content, null)"))
        assertTrue(restore.contains("padding.restore(content)"))
        for (property in listOf("background", "toolbarBackground", "labelColors", "bodyPadding", "lightStatus", "lightNavigation",
            "statusContrast", "navigationContrast", "systemUi", "flags")) assertTrue(property, restore.contains("saved.$property"))
        assertTrue(source.contains("val classic = skin == ReportSkin.CLASSIC"))
        assertTrue(source.contains("bars.isAppearanceLightStatusBars = classic"))
        assertTrue(source.contains("content.background = ColorDrawable(if (classic) Color.WHITE else 0xff0a0a0f.toInt())"))
    }

    @Test fun bothEntrypointsRestoreOnDepartureAndRefreshIconContrastWhenSkinChanges() {
        val activity = source("ui/ReportViewActivity.kt")
        assertTrue(activity.contains("binding.fullscreen.setOnClickListener"))
        assertTrue(activity.contains("fullscreenState.toggle()"))
        assertTrue(activity.contains("binding.fullscreen.text = fullscreenState.label"))
        // enableEdgeToEdge already makes the Activity's normal decor policy false.
        assertTrue(activity.contains("normalDecorFitsSystemWindows = false"))
        assertTrue(activity.substringAfter("override fun onDestroy()").contains("fullscreenState.close()"))
        assertTrue(activity.contains("fullscreenWindow.updateSkin(skin)"))
        val dialog = source("report/ReportHistoryDialog.kt")
        assertTrue(dialog.contains("fullscreenState.toggle()"))
        assertTrue(dialog.contains("fullscreenButton?.text = fullscreenState.label"))
        assertTrue(dialog.contains("dialog.setOnDismissListener { exitFullscreen() }"))
        assertTrue(dialog.substringAfter("fun dismiss()").substringBefore("fun exitFullscreen()").contains("fullscreenState.close()"))
        assertTrue(dialog.substringAfter("private fun releasePage()").substringBefore("fun dismiss()").contains("exitFullscreen()"))
        assertTrue(dialog.contains("fullscreenWindow?.updateSkin(selected)"))
        assertTrue(dialog.contains("window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)"))
        assertTrue(dialog.contains("Theme_Material_Light_NoActionBar"))
        assertTrue(dialog.contains("window.decorView.setPadding(0, 0, 0, 0)"))
        assertTrue(dialog.contains("window.decorView.clipToOutline = false"))
        assertTrue(dialog.contains("parent.addView(detail, index, params)"))
        assertTrue(dialog.contains("try { fullscreenWindow?.restore() }"))
        assertTrue(dialog.contains("dialog?.setOnDismissListener(null)"))
        assertTrue(dialog.contains("dialog?.dismiss()"))
        assertFalse(dialog.contains("activity.window") || dialog.contains("requestedOrientation"))
        val navigation = source("hook/ReplyDrawerReportNavigation.kt")
        val regenerate = navigation.substringAfter("private fun regenerate(").substringBefore("private fun reportRange(")
        assertTrue(regenerate.indexOf("reportHistory.exitFullscreen()") < regenerate.indexOf("showPage(ReplyPage.REPORT)"))
    }

    @Test fun dialogToolbarKeepsBackTitleStyleFullscreenAndSaveInOrderOnNarrowScreens() {
        val dialog = source("report/ReportHistoryDialog.kt")
        val heading = dialog.substringAfter("val heading = LinearLayout(activity)").substringBefore("detailToolbar = heading")
        val actions = listOf("back", "title", "skin", "fullscreen", "save")
        assertEquals(actions, Regex("addView\\((\\w+),").findAll(heading).map { it.groupValues[1] }.toList())
        for (action in actions - "title") assertTrue(heading.contains("addView($action, LinearLayout.LayoutParams(-2, -2)"))
        val configure = dialog.substringAfter("private fun detailAction(").substringBefore("private fun addFailureHeading()")
        assertTrue(configure.contains("theme.action(label, primary = primary, onClick = click)"))
        assertTrue(configure.contains("minimumWidth = theme.dp(48)"))
        assertTrue(configure.contains("setSingleLine(true)"))
        assertFalse(configure.contains("quiet = true"))
        assertFalse(configure.contains("textSize =") || configure.contains("setPadding(") || configure.contains("minHeight ="))
        assertTrue(dialog.contains("detailLabels = listOf(loading)"))
        assertTrue(dialog.contains("HorizontalScrollView(activity)"))
        assertTrue(dialog.contains("isFillViewport = true"))
        assertTrue(dialog.contains("detailAction(\"保存到下载\", primary = true)"))
    }

    @Test fun readAndWebViewFailuresRetainTheirReturnActionWithNoFullscreenWindow() {
        val dialog = source("report/ReportHistoryDialog.kt")
        for (failure in listOf(
            dialog.substringAfter("private fun showReadFailure(").substringBefore("private fun open("),
            dialog.substringAfter("private fun showWebViewFailure(").substringBefore("private fun confirmDelete("),
        )) {
            assertTrue(failure.indexOf("releasePage()") < failure.indexOf("addFailureHeading()"))
            assertTrue(failure.contains("addFailureHeading()"))
        }
        val heading = dialog.substringAfter("private fun addFailureHeading()").substringBefore("private fun enterFullscreen()")
        assertTrue(heading.contains("detailAction(\"‹ 返回\", click = ::backToList)"))
        assertTrue(heading.contains("LinearLayout.LayoutParams(-2, -2)"))
    }

    private fun source(path: String) = File("src/main/java/dev/jev/wechatmood/$path").readText()
}
