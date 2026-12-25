package dev.jev.wechatmood.hook

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ReplyMorePageLayoutTest {
    @Test fun renderedSectionsFollowTheCatalogIncludingAnalysisCacheBeforeLocalTools() {
        val view = source("ReplyDrawerView")
        val rendered = Regex("addSection\\(ReplyMorePageCatalog\\.Group\\.([A-Z_]+)\\)")
            .findAll(view).map { it.groupValues[1] }.toList()
        assertEquals(ReplyMorePageCatalog.Group.entries.map { it.name }, rendered)
        assertTrue(view.contains("spacedRow(if (moreResults.childCount == 0) toolGap else dp(8))"))
    }

    @Test fun analysisCacheShowsStatsAndEveryActionInItsOwnSectionUsingPlatformWidgets() {
        val view = source("ReplyDrawerView")
        val section = view.substringAfter("addSection(ReplyMorePageCatalog.Group.ANALYSIS_CACHE)")
            .substringBefore("addSection(ReplyMorePageCatalog.Group.LOCAL_TOOLS)")
        for ((button, label) in linkedMapOf("cacheCapacityButton" to "容量上限：5,000 条 / 32 MB",
            "historyCapacityButton" to "历史保留上限：32 MB · 3,200 条",
            "cacheClearOlderButton" to "清除早于…", "cacheKeepNewestButton" to "只保留最近…",
            "cacheClearNewestButton" to "清除最近…", "clearConversationAnalysisCacheButton" to "清空本对话",
            "clearAnalysisCacheButton" to "清空分析缓存")) {
            assertTrue("missing action $button", view.contains("val $button = action(\"$label\""))
            assertTrue("missing cache placement $button", section.contains(button))
        }
        assertTrue(section.contains("add(cacheStats, dp(2))"))
        assertTrue(section.contains("if (momentsOnly) add(toolRow(cacheClearNewestButton))"))
        assertTrue(section.contains("else add(toolRow(cacheClearNewestButton, clearConversationAnalysisCacheButton))"))
        assertTrue(section.contains("同一消息+同一模型设置不会重复调用模型"))
        assertTrue(section.contains("失败结果只保留 5 分钟"))
        assertTrue(section.contains("不影响聊天记忆、口吻、档案或话术库"))
        assertTrue(view.contains("val cacheStats = theme.label(\"当前缓存：读取中…\""))
        assertFalse(view.contains("import com.google.android.material"))
        assertFalse(view.contains("import androidx.appcompat"))
    }

    @Test fun allCacheButtonsAndRefreshAreBoundToTheExpectedTransportActions() {
        val controller = source("ReplyDrawerController")
        val callbacks = linkedMapOf("cacheStats" to "refreshAnalysisCache", "cacheCapacityButton" to "chooseCacheCapacity",
            "historyCapacityButton" to "chooseHistoryCapacity",
            "cacheClearOlderButton" to "chooseCacheClearOlder", "cacheKeepNewestButton" to "chooseCacheKeepNewest",
            "cacheClearNewestButton" to "chooseCacheClearNewest", "clearAnalysisCacheButton" to "confirmClearAnalysisCache",
            "clearConversationAnalysisCacheButton" to "confirmClearConversationAnalysisCache")
        for ((button, callback) in callbacks) {
            assertTrue(button, controller.contains("$button.setOnClickListener { $callback() }"))
        }
        for (route in listOf("analysis_cache_stats", "analysis_cache_settings_put", "analysis_history_settings_put", "analysis_cache_clear_older",
            "analysis_cache_clear_keep_newest", "analysis_cache_clear_newest", "analysis_cache_clear_conversation", "analysis_cache_clear")) {
            assertTrue("missing transport route $route", controller.contains("\"$route\""))
        }
        for (argument in listOf("days", "keep", "count")) {
            assertTrue(argument, controller.contains("putInt(\"$argument\""))
        }
        assertTrue(controller.contains("putLong(\"max_mb\""))
        assertTrue(controller.contains("RetentionPickerOptions"))
        assertTrue(controller.contains(".setSingleChoiceItems(options.labels.toTypedArray(), options.selectedIndex)"))
        assertTrue(controller.contains("ReplyAnalysisCacheOptions.days"))
        assertTrue(controller.contains("ReplyAnalysisCacheOptions.keepCounts"))
        assertTrue(controller.contains("ReplyAnalysisCacheOptions.clearCounts"))
        assertTrue(controller.contains("ReplyAnalysisCacheOptions.clearCount(input.text.toString())"))
        assertTrue(controller.contains("RetentionSizes.parseGb(input.text.toString())"))
        assertTrue(controller.contains("要清除的条数"))
        assertTrue(controller.contains("请输入 1～1,000,000 的整数"))
        assertTrue(controller.contains("inputType = InputType.TYPE_CLASS_NUMBER"))
        val confirmation = controller.substringAfter("private fun confirmCacheClear(")
            .substringBefore("private fun confirmClearAnalysisCache()")
        assertTrue(confirmation.contains("AppDialog.builder(activity, destructive = true)"))
        assertTrue(confirmation.contains("setNegativeButton(\"取消\", null).setPositiveButton(\"清除\")"))
        assertTrue(confirmation.contains("requestAnalysisCache(method, extras)"))
        val conversation = controller.substringAfter("private fun confirmClearConversationAnalysisCache()")
            .substringBefore("private fun copyDiagnostics()")
        assertTrue(conversation.contains("momentsOnly"))
        assertTrue(conversation.contains("verifyAccount()"))
        assertTrue(conversation.contains("putString(\"conversation\", conversation)"))
        assertFalse(controller.contains("import com.google.android.material"))
        assertFalse(controller.contains("import androidx.appcompat"))
    }

    @Test fun requestsUseDrawerLifetimeClearMemoryRefreshStatsAndLeaveFailuresRetryable() {
        val controller = source("ReplyDrawerController")
        val request = controller.substringAfter("private fun requestAnalysisCache(")
            .substringBefore("private fun renderAnalysisCache(")
        assertTrue(request.contains("if (!ownsDrawer() || cacheOperationBusy) return"))
        assertTrue(request.contains("drawerScope.launch"))
        assertTrue(request.contains("withContext(Dispatchers.IO)"))
        assertTrue(request.contains("SettingsTransport.call(activity, method, null, extras)"))
        assertTrue(request.contains("if (!ownsDrawer()) return@launch"))
        assertTrue(request.contains("response.getBoolean(\"cleared\")"))
        assertTrue(request.contains("response.getBoolean(\"saved\")"))
        assertTrue(request.contains("AnalysisResultCache.clearMemory()"))
        assertTrue(request.contains("MoodStore.clear()"))
        assertTrue(request.contains("SettingsTransport.call(activity, \"analysis_cache_stats\""))
        assertTrue(request.contains("renderAnalysisCache(response)"))
        assertTrue(request.contains("已清除"))
        assertTrue(request.contains("已保存，缓存上限"))
        assertTrue(request.contains("清理失败，请重试"))
        assertTrue(request.contains("当前缓存：读取失败，点击刷新重试"))
        assertTrue(request.contains("if (ownsDrawer()) enableCacheActions(true)"))
        val pageFit = controller.substringAfter("private fun fitPageWindow(")
            .substringBefore("private fun logOpenFitAfterInsets(")
        assertEquals(2, Regex("if \\(toPage == ReplyPage.MORE\\) refreshAnalysisCache\\(\\)").findAll(pageFit).count())
        assertTrue(controller.substringAfter("private fun close()").contains("cacheDialog?.dismiss(); cacheDialog = null"))
    }

    private fun source(name: String) = File("src/main/java/dev/jev/wechatmood/hook/$name.kt").readText()
}
