package dev.jev.wechatmood.hook

import dev.jev.wechatmood.support.replyDrawerSources
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ReplyPageNavigationTest {
    @Test fun everySecondaryPageReturnsHomeAndOnlyHomeLetsBackCloseTheDrawer() {
        val navigation = ReplyPageNavigation()
        assertFalse(navigation.back())
        for (page in ReplyPage.entries.filter { it != ReplyPage.HOME }) {
            navigation.open(page)
            assertEquals(page, navigation.current)
            assertTrue(navigation.back())
            assertEquals(ReplyPage.HOME, navigation.current)
            assertFalse(navigation.back())
        }
    }

    @Test fun repeatedTopBarAndDetailNavigationNeverAccumulatesAStack() {
        val navigation = ReplyPageNavigation()
        repeat(50) {
            for (page in listOf(ReplyPage.STYLE, ReplyPage.PROFILE, ReplyPage.REPORT, ReplyPage.HISTORY,
                ReplyPage.SEARCH, ReplyPage.GROUP_ROLES, ReplyPage.MORE, ReplyPage.DETAIL)) {
                navigation.open(page)
                navigation.open(page)
            }
        }
        assertTrue(navigation.back())
        assertEquals(ReplyPage.HOME, navigation.current)
        assertFalse(navigation.back())
    }

    @Test fun retainedPagesShareOneWidthAndNavigationDoesNotDisposeWork() {
        val host = replyDrawerSources()
        for (page in ReplyPage.entries) assertEquals(1, Regex("addPage\\(ReplyPage\\.${page.name},").findAll(host).count())
        val navigation = host.substringAfter("fun showPage(").substringBefore("fun secondaryPage(")
        assertFalse(navigation.contains("cancel(") || navigation.contains("dismiss(") || navigation.contains("setLayout("))
        assertTrue(navigation.contains("pageHost.show(page, beforeDisplay ="))
        assertTrue(navigation.contains("afterDisplay ="))
        assertTrue(navigation.contains("fitPageWindow(fromPage, page)"))
        assertFalse(navigation.contains("deferWindowFit()"))
        assertTrue(host.contains("override fun onBackPressed() { if (!pageBack()) super.onBackPressed() }"))
        assertTrue(host.contains("ReplyPage.GROUP_ROLES, secondaryPage(\"群聊分工图\", groupRolesView.root)"))
        assertTrue(host.contains("groupRolesEntry.visibility = if (group) View.VISIBLE else View.GONE"))
        assertTrue(host.contains("history.groupRoles(range, includeTopics)"))
        val pages = source("hook/ReplyPageHost.kt")
        assertTrue(pages.contains("view.visibility = if (key == page)"))
        assertFalse(pages.substringAfter("fun show(").substringBefore("override fun onMeasure(").contains("removeView"))
        assertTrue(pages.contains(
            "addView(view, LayoutParams(-1, if (page == ReplyPage.DETAIL || page == ReplyPage.AGENT) -1 else -2))"))
        assertFalse(pages.contains("ValueAnimator") || pages.contains("setMeasuredDimension"))
        assertFalse(pages.contains("layoutParams.width"))
    }

    @Test fun pageNavigationAvoidsInputMethodServiceCallsWhenTheKeyboardIsHidden() {
        val host = replyDrawerSources()
        val show = host.substringAfter("fun showPage(page: ReplyPage)").substringBefore("fun secondaryPage(")
        assertTrue(show.contains("ViewCompat.getRootWindowInsets(body)?.isVisible(WindowInsetsCompat.Type.ime()) == true"))
        assertTrue(show.contains("if (imeVisible)"))
        assertTrue(show.contains("hideSoftInputFromWindow(focused?.windowToken ?: body.windowToken, 0)"))
        assertFalse(show.contains("hideSoftInputFromWindow(body.windowToken, 0)"))
    }

    @Test fun learningTracksKeepSeparateEditorsAndProgressMonitorsOutsideHome() {
        val host = replyDrawerSources()
        assertTrue(host.contains("mutableMapOf<LearningTrack, ManualTidyMenu>()"))
        assertTrue(host.contains("mutableMapOf<LearningTrack, ContactEditorUi>()"))
        assertTrue(host.contains("editor.show(track, title, embedded = content)"))
        assertFalse(host.contains("results.addView(learningSection"))
        val tidy = source("ui/ManualTidyMenu.kt")
        val watch = tidy.substringAfter("private fun watch(").substringBefore("private fun showNotice(")
        assertTrue(watch.contains("publish(status)"))
        assertTrue(watch.contains("run?.takeIf { onStatus == null }"))
        assertFalse(watch.contains("isShown"))
        val editor = source("ui/ContactEditorUi.kt")
        assertTrue(editor.contains("embedded != null && dialog?.hasChanges() == true"))
    }

    @Test fun analysisSwitchesAndContextRangesAreMountedOnMoreAndUseSharedSettings() {
        val view = source("hook/ReplyDrawerView.kt")
        val controller = source("hook/ReplyDrawerController.kt")
        val morePage = view.substringAfter("addSection(ReplyMorePageCatalog.Group.CHAT_ANALYSIS)")
            .substringBefore("addSection(ReplyMorePageCatalog.Group.REPLY_SETTINGS)")
        listOf("analysisImageSwitch", "analysisEmojiSwitch", "analysisContextSwitch").forEach { control ->
            assertTrue("$control is on More", morePage.contains("add($control"))
        }
        assertTrue(morePage.contains("add(toolRow(analysisContextBefore, analysisContextAfter))"))
        assertTrue(morePage.contains("add(toolRow(analysisEffortButton))"))
        assertTrue(morePage.contains("if (!momentsOnly) add(chatLocationSwitch, dp(2))"))
        assertTrue(view.contains("addSection(ReplyMorePageCatalog.Group.MOMENTS)"))
        assertTrue(view.contains("add(momentsLocationSwitch, dp(2))"))
        assertTrue(view.contains("analysisSwitch(\"分析图片\", \"analysis_image_enabled\")"))
        assertTrue(view.contains("analysisSwitch(\"分析表情\", \"analysis_emoji_enabled\")"))
        assertTrue(view.contains("analysisSwitch(\"结合聊天上下文\", \"analysis_context_enabled\")"))
        assertTrue(controller.contains("SettingsTransport.call(activity, \"analysis_setting_put\", key, extras)"))
        assertTrue(controller.contains("AnalysisContextSelectionUi.show(activity, analysisContextBefore"))
        assertTrue(controller.contains("AnalysisContextSelectionUi.show(activity, analysisContextAfter"))
    }

    @Test fun learningPagesShowEditorsDirectlyAndIncludeContextUsageControl() {
        val view = source("hook/ReplyDrawerView.kt")
        val controller = source("hook/ReplyDrawerLearningController.kt")
        for (track in listOf("style", "profile")) {
            val label = if (track == "style") "口吻" else "档案"
            assertFalse(view.contains("reply_${track}_view"))
            assertFalse(view.contains("${track}Button"))
            assertFalse(controller.contains("${track}Button"))
            assertTrue(view.contains("val ${track}Tidy = action(\"整理\", chevron = true)"))
            assertTrue(view.contains("val ${track}Clear = action(\"清空\")"))
            assertTrue(view.contains("val ${track}Threshold = thresholdButton(\"$label\")"))
            assertTrue(view.contains("usageSwitches(\"$track\", \"$label\""))
            assertTrue(view.contains("tag = \"reply_${'$'}{trackKey}_usage\""))
            assertTrue(view.contains("tag = \"reply_${'$'}{trackKey}_scope_${'$'}{scope.wire}\""))
            assertTrue(view.contains("${track}Capture, ${track}Tidy, ${track}Clear, ${track}Threshold"))
        }
        assertFalse(view.contains("action(\"查看\")"))
        val section = view.substringAfter("private fun learningSection(").substringBefore("val learningBodies =")
        assertTrue(section.contains("buttonRow(capture, tidy, clear, height = 48, weighted = true)"))
        assertTrue(section.contains("LinearLayout.LayoutParams(-1, dp(48))"))
        assertTrue(section.contains("column.addView(threshold, LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = gap })"))
        assertTrue(section.contains("LinearLayout.LayoutParams(dp(30), -1)"))
        assertTrue(section.contains("addView(column, LinearLayout.LayoutParams(0, -2, 1f)"))
        assertTrue(section.contains("column.addView(usage, LinearLayout.LayoutParams(-1, -2).apply { topMargin = gap })"))
        assertTrue(section.contains("listOf(capture, tidy, clear, threshold)"))
        assertTrue(section.contains("button.setHorizontallyScrolling(false)"))
        assertTrue(section.contains("button.setAutoSizeTextTypeUniformWithConfiguration(11, 13, 1, TypedValue.COMPLEX_UNIT_SP)"))
        assertFalse(section.contains("Space(") || section.contains("view: TextView"))
        val row = view.substringAfter("private fun buttonRow(").substringBefore("fun roleLabel()")
        assertTrue(row.contains("LinearLayout.LayoutParams(0, dp(height), 1f)"))
        assertTrue(row.contains("button.minHeight = dp(height)"))
        assertTrue(row.contains("button.setSingleLine(true)"))
        assertTrue(row.contains("button.setPadding(dp(padding), 0, dp(padding), 0)"))
        assertTrue(row.contains("if (index > 0) marginStart = gap"))
        assertTrue(source("hook/ReplyDrawerSizing.kt").contains("const val CONTROL_GAP_DP = 8"))
        val threshold = view.substringAfter("private fun thresholdButton(").substringBefore("val styleThreshold =")
        assertTrue(threshold.contains("minHeight = dp(48)"))
        assertTrue(threshold.contains("setSingleLine(true)"))
        val open = controller.substringAfter("fun open(track:").substringBefore("private fun ReplyDrawerView.bindCapture(")
        assertTrue(open.contains("refreshLearning(track)"))
        assertTrue(view.contains("addView(learningBodies.getValue(track), spacedRow())"))
    }

    @Test fun knowledgeSelectorSharesReplyCountRowAndUsesGlobalTransport() {
        val host = replyDrawerSources()
        val row = host.substringAfter("val selectors =").substringBefore("init { results.addView(selectorGrid")
        assertTrue(row.contains("listOf(rolePicker, effortButton, historyPicker)"))
        assertTrue(row.contains("ReplyDrawerSizing.selectorRows(widthDp, resources.configuration.fontScale)"))
        assertTrue(row.contains("height = 48, padding = 4"))
        assertTrue(host.contains("LinearLayout.LayoutParams(0, dp(height), 1f)"))
        assertTrue(host.contains("add(toolRow(knowledgePicker, variantButton))"))
        assertTrue(host.contains("KnowledgeModeProvider.putGlobal(activity, picked)"))
        val picker = source("hook/ReplyKnowledgePicker.kt")
        assertTrue(picker.contains("库：\$label ▾"))
        assertTrue(picker.contains("fits(full, 12f)"))
    }

    @Test fun momentsHomeKeepsKnowledgeAndVariantControlsAndAuthorPagesVisible() {
        val view = source("hook/ReplyDrawerView.kt")
        val controller = source("hook/ReplyDrawerController.kt")
        val heading = source("hook/ReplyReportHeading.kt")
        assertTrue(view.contains("if (momentsOnly) results.addView(toolRow(knowledgePicker, variantButton), spacedRow())"))
        assertTrue(view.contains("if (!momentsOnly) {\n                add(toolRow(knowledgePicker, variantButton))"))
        assertTrue(view.contains("homePager.addPage(mainPageContainer)"))
        assertTrue(controller.contains("pageHost.addPage(ReplyPage.MORE, secondaryPage(\"更多\", moreResults))"))
        assertTrue(controller.contains("historyPicker.visibility = if (momentsOnly) View.GONE else View.VISIBLE"))
        assertTrue(controller.contains("reports.mountPages(drawer, prefs)"))
        assertTrue(controller.contains("reports.watch(reportHeading)"))
        assertTrue(controller.contains("learning.bind()"))
        assertTrue(controller.contains("ReplyKnowledge.forChat(activity, current)"))
        assertTrue(heading.contains("title.text = \"帮我评论\""))
        assertFalse(heading.substringAfter("fun setMomentsOnly(").substringBefore("private fun button(").contains("View.GONE"))
        assertTrue(controller.contains("owner.talker"))
    }

    private fun source(path: String) = File("src/main/java/dev/jev/wechatmood/$path").readText()
}
