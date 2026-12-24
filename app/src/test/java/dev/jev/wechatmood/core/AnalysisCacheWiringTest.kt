package dev.jev.wechatmood.core

import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Host entry points need Android/Xposed; protect their wiring alongside executable cache tests. */
class AnalysisCacheWiringTest {
    private fun source(path: String) = File("src/main/java/dev/jev/wechatmood/$path").readText()

    @Test fun `cards consult prefetched memory and wait for cache miss before attaching loading UI`() {
        val decorator = source("hook/BubbleDecorator.kt")
        assertTrue(decorator.indexOf("SignalAnalyzer.cachedMood(message)") < decorator.indexOf("state = attach("))
        assertTrue(decorator.contains("SignalAnalyzer.progress(key) == null"))
        val analyzer = source("analysis/SignalAnalyzer.kt")
        assertTrue(analyzer.indexOf("AnalysisResultCache.find(input, snapshot)") < analyzer.indexOf("Stage(\"正在分析…\")"))
        assertTrue(source("hook/MessageSniffer.kt").contains("latestIncoming(chatScope, records, talker)"))
        val prefetch = analyzer.substringAfter("fun prefetch(").substringBefore("fun progress(")
        assertFalse(prefetch.contains("AnalysisRouter.analyze"))
    }

    @Test fun `descriptive message cards remain manual and never become automatic prefetch targets`() {
        val sniffer = source("hook/MessageSniffer.kt")
        assertTrue(sniffer.contains("message.metadata?.isAutomaticAnalysisTarget() == true"))
        assertTrue(sniffer.contains("input?.let(ModulePrefs::isManuallySelected) == true"))
        val tail = sniffer.substringAfter("private fun latestIncoming(").substringBefore("private fun scan(")
        assertTrue(tail.contains("if (!message.isAutomaticAnalysisTarget()) return null"))
        assertTrue(source("core/ModulePrefs.kt").contains("fun isManuallySelected(input: AnalysisInput)"))
    }

    @Test fun `retry actions bypass cache and incomplete results are saved`() {
        val analyzer = source("analysis/SignalAnalyzer.kt")
        assertTrue(analyzer.contains("val bypassCache = forced.remove(input.key)"))
        assertTrue(analyzer.contains("verifiedAccount && !bypassCache"))
        assertTrue(source("hook/MessageMenu.kt").contains("\"重新分析\""))
        assertTrue(source("hook/BubbleDecorator.kt").contains("SignalAnalyzer.reanalyze(message)"))
        assertFalse(source("core/AnalysisResultCache.kt").contains("if (mood.intentFailed) return"))
    }

    @Test fun `turning a chat off must retain evidence used to find completed results`() {
        val prefs = source("core/ModulePrefs.kt")
        val switch = prefs.substringAfter("fun setChatEnabled(").substringBefore("fun report(")
        assertFalse("Closing the switch discards the cache lookup snapshot", switch.contains("analysisSnapshots.clearConversation"))
        assertTrue("Closing the switch must still revoke manual display choices", switch.contains("manualAnalysis.clearConversation"))
    }

    @Test fun `analysis checks persistent results before sending model requests`() {
        val analyzer = source("analysis/SignalAnalyzer.kt")
        val lookup = analyzer.indexOf("AnalysisResultCache.find(")
        assertTrue("No persistent lookup in the actual analysis path", lookup >= 0)
        assertTrue(lookup < analyzer.indexOf("AnalysisRouter.analyze(", lookup))
        assertTrue(analyzer.contains("AnalysisResultCache.save("))
    }

    @Test fun `only the module provider opens cache files and authorization precedes dispatch`() {
        val client = source("core/AnalysisResultCache.kt")
        assertFalse(client.contains("SQLiteDatabase"))
        assertFalse(client.contains("java.io.File"))
        assertTrue(client.contains("SettingsTransport.call"))
        val disk = source("core/AnalysisCacheProvider.kt")
        assertTrue(disk.contains("context.packageName == BuildConfig.APPLICATION_ID"))
        assertTrue(disk.contains("context.noBackupFilesDir"))
        assertTrue(disk.contains("storage(context).clear()"))
        val provider = source("core/SettingsProvider.kt")
        assertTrue(provider.indexOf("if (!own && !wechat)") < provider.indexOf("AnalysisCacheProvider.call"))
        assertTrue(provider.contains("AnalysisCacheProvider.clear(context)"))
        assertTrue(provider.contains("AnalysisResultCache.clearMemory()"))
        assertTrue(provider.contains("MoodStore.clear()"))
        val service = source("core/SettingsConnectionService.kt")
        assertTrue(service.contains("SettingsProvider.dispatch(this@SettingsConnectionService, Binder.getCallingUid()"))
        assertFalse(service.contains("clearCallingIdentity"))
    }

    @Test fun `disk cache cannot bypass account verification and cancellation checks`() {
        val analyzer = source("analysis/SignalAnalyzer.kt")
        assertTrue(analyzer.indexOf("matchesAnalysisAccount(input)") < analyzer.indexOf("AnalysisResultCache.find("))
        assertTrue(analyzer.substringAfter("AnalysisResultCache.find(").substringBefore("return@withContext cached")
            .contains("if (!active())"))
        val history = source("hook/ReplyDatabaseHistory.kt")
        assertTrue(history.contains("if (moduleQuery.get() == true) return"))
    }

    @Test fun `chat and Moments analysis use their own usage actions while reply actions stay unchanged`() {
        val analyzer = source("analysis/SignalAnalyzer.kt")
        assertTrue(analyzer.contains("UsageScope.host(analysisAccount,\n                input.talker, \"聊天分析\").recorder()"))
        assertTrue(analyzer.contains("if (verifiedAccount && !bypassCache && !input.hasFreshAmbient())"))
        val moments = source("hook/MomentsInlineAnalysisCard.kt")
        assertTrue(moments.contains("UsageScope.host(account, input.talker, \"朋友圈分析\").recorder()"))
        val replyDrawer = source("hook/ReplyDrawerController.kt")
        assertTrue(replyDrawer.contains("if (findTopics) \"找话题\" else \"帮我回\""))
        assertTrue(source("reply/ReplyHttpClient.kt").contains("UsageScope.app(\"模型检测\").recorder()"))
    }

    @Test fun `learned context uses distinct chat analysis Moments analysis and reply scopes`() {
        val prefs = source("core/ModulePrefs.kt")
        val enrich = prefs.substringAfter("private fun enrichAnalysis(").substringBefore("fun shouldDisplay(")
        assertTrue(enrich.contains("ReplyContextScope.CHAT_ANALYSIS"))
        val moments = source("hook/MomentsInlineAnalysisCard.kt")
        assertTrue(moments.contains("ReplyContextScope.MOMENTS_ANALYSIS"))
        val controller = source("hook/ReplyDrawerController.kt")
        assertTrue(controller.contains("ReplyContextScope.forReply(momentsOnly)"))
        assertTrue(controller.contains("ReplyContextSwitches.routeReply(styleUsage, profileUsage, replyScope"))
    }

    @Test fun `learned context refresh keeps message evidence frozen and prior values visible`() {
        val prefs = source("core/ModulePrefs.kt")
        val callback = prefs.substringAfter("private val learnedContexts =")
            .substringBefore("private val session:")
        val binding = prefs.substringAfter("fun analysisInput(")
            .substringBefore("private fun configuredAnalysisContext(")
        val learnedCache = source("core/AnalysisLearnedContextCache.kt")

        assertFalse(callback.contains("analysisSnapshots.clear()"))
        assertTrue(binding.indexOf("analysisSnapshots.resolve") < binding.indexOf("return enrichAnalysis(snapshot)"))
        assertTrue(learnedCache.contains("if (!loading.add(key)) return previous?.value"))
        assertTrue(learnedCache.contains("return previous?.value"))
    }
}
