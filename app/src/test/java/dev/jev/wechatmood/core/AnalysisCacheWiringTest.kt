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
        val bubble = source("hook/BubbleDecorator.kt")
        assertTrue(bubble.contains("ChatAnalysisHistory.recordIfChanged(row.context, message, cached)"))
        assertTrue(bubble.contains("!cached.intentFailed && !loading"))
        assertTrue(source("hook/ChatAnalysisHistory.kt").contains("apply(); true"))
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
        assertTrue(analyzer.contains("AnalysisOriginStash.put("))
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
        assertTrue(provider.contains("analysis_cache_clear_conversation"))
        assertTrue(provider.contains("analysis_cache_clear_older"))
        assertTrue(provider.contains("analysis_cache_clear_keep_newest"))
        assertTrue(provider.contains("analysis_cache_clear_newest"))
        assertTrue(provider.contains("analysis_cache_stats"))
        val cacheProvider = source("core/AnalysisCacheProvider.kt")
        assertTrue(cacheProvider.contains("KEY_ANALYSIS_CACHE_CAPACITY"))
        assertTrue(cacheProvider.contains("KEY_ANALYSIS_CACHE_MAX_MB"))
        assertTrue(cacheProvider.contains("KEY_ANALYSIS_CACHE_EPOCH"))
        val service = source("core/SettingsConnectionService.kt")
        assertTrue(service.contains("SettingsProvider.dispatch(this@SettingsConnectionService, Binder.getCallingUid()"))
        assertFalse(service.contains("clearCallingIdentity"))
    }

    @Test fun `chat and Moments history stores use the synced retention limits`() {
        val chat = source("hook/ChatAnalysisHistory.kt")
        val moments = source("hook/MomentsInlineAnalysisCard.kt")
        val history = source("hook/MomentsAnalysisHistory.kt")
        val settings = source("core/SettingsProvider.kt")
        val modulePrefs = source("core/ModulePrefs.kt")
        assertTrue(chat.contains("limits = { ModulePrefs.analysisHistoryLimits }"))
        assertTrue(moments.contains("limits = { ModulePrefs.analysisHistoryLimits }"))
        assertTrue(moments.contains("AnalysisExportOrigin.fromMoments("))
        assertTrue(moments.contains("lastOrigin"))
        assertTrue(moments.contains("AnalysisExportMediaStore.persist("))
        assertTrue(chat.contains("AnalysisExportOrigin.fromChat("))
        assertTrue(chat.contains("ReplyDatabaseHistory.contactIdentity(message.talker, message.accountScope)"))
        assertTrue(chat.contains("speakerName = identity?.speakerName.orEmpty(), alias = identity?.alias.orEmpty()"))
        assertTrue(chat.contains("AnalysisExportMediaStore.persist("))
        assertTrue(history.contains("limits: (() -> AnalysisHistoryLimits)? = null"))
        assertTrue(history.contains("trimToLimits(root, posts, record.id, activeLimits)"))
        assertTrue(history.contains("fun stats(): HistoryStats"))
        assertTrue(settings.contains("analysis_history_settings_get"))
        assertTrue(settings.contains("analysis_history_settings_put"))
        assertTrue(settings.contains("putLong(ModulePrefs.KEY_ANALYSIS_HISTORY_MAX_MB"))
        assertTrue(modulePrefs.contains("val analysisHistoryLimits get() = session.current?.historyLimits"))
        assertTrue(source("core/SettingsSync.kt").contains("historyLimits = AnalysisHistoryLimits.read"))
    }

    @Test fun `analysis exports read contact identity safely and backfill legacy snapshots`() {
        val history = source("hook/ReplyDatabaseHistory.kt")
        val identity = history.substringAfter("internal fun contactIdentity(").substringBefore("internal fun contactNames(")
        assertTrue(identity.contains("SELECT nickname, conRemark, alias FROM rcontact WHERE username = ? LIMIT 1"))
        assertTrue(identity.contains("databases.partition { database ->"))
        assertTrue(identity.contains("scope(database) == account"))
        assertTrue(identity.contains("preferred + others"))
        assertTrue(identity.contains("onFailure(::contactIdentityFailed)"))
        assertTrue(identity.contains("ContactIdentity.fromColumns"))
        assertTrue(identity.contains("REPLY_CONTACT_IDENTITY_FAILED"))
        val export = source("report/AnalysisCardExport.kt")
        assertTrue(export.contains("ReplyDatabaseHistory.contactIdentity(snapshot.talker)"))
        assertTrue(export.contains("AnalysisExportOrigin.enrichIdentity(snapshot"))
        assertTrue(export.indexOf("ReplyDatabaseHistory.contactIdentity(snapshot.talker)") <
            export.indexOf("AnalysisExportOrigin.enrichIdentity(snapshot"))
    }

    @Test fun `group export identity wiring covers new history live export saved snapshots and worker backfill`() {
        val chat = source("hook/ChatAnalysisHistory.kt")
        assertTrue(chat.contains("val group = message.talker.endsWith(\"@chatroom\")"))
        assertTrue(chat.contains("val identity = if (group) null else runCatching"))
        assertTrue(chat.contains("ReplyDatabaseHistory.contactIdentities("))
        assertTrue(chat.contains("AnalysisExportOrigin.groupUsernames(message), message.accountScope"))
        assertTrue(chat.contains("identities = identities"))
        assertTrue(chat.contains("ReplyDatabaseHistory.groupDisplayName("))
        assertTrue(chat.contains("groupName = groupName"))
        assertFalse(chat.contains("ReplyDatabaseHistory.groupMemberNames("))
        assertTrue(chat.indexOf("ReplyDatabaseHistory.contactIdentities(") < chat.indexOf("AnalysisExportOrigin.fromChat("))
        val export = source("report/AnalysisCardExport.kt")
        assertTrue(export.contains("val group = input.talker.endsWith(\"@chatroom\")"))
        assertTrue(export.contains("AnalysisExportOrigin.groupUsernames(input), input.accountScope"))
        assertTrue(export.contains("identities = identities"))
        assertTrue(export.contains("ReplyDatabaseHistory.groupDisplayName(input.talker, input.accountScope)"))
        assertTrue(export.contains("ReplyDatabaseHistory.groupMemberNames(account, talker, usernames)"))
        assertTrue(export.contains("AnalysisExportOrigin.enrichIdentity(it, speakerName, alias, identities,"))
        val worker = export.substringAfter("val origin = content()?.let { snapshot ->").substringBefore("if (image)")
        assertTrue(worker.contains("snapshot.kind == \"chat\" && snapshot.talker.endsWith(\"@chatroom\")"))
        assertTrue(worker.contains("val identity = if (group) null else runCatching"))
        assertTrue(worker.contains("ReplyDatabaseHistory.contactIdentities("))
        assertTrue(worker.contains("AnalysisExportOrigin.groupUsernames(snapshot)"))
        assertTrue(worker.contains("ReplyDatabaseHistory.groupDisplayName(snapshot.talker, account)"))
        assertTrue(worker.contains("memberGroupNames(account, snapshot.talker, missingNames, identities)"))
        assertTrue(worker.contains("identity?.alias.orEmpty(),\n                        identities, groupName, memberNames)"))
        assertTrue(worker.indexOf("ReplyDatabaseHistory.contactIdentities(") < worker.indexOf("AnalysisExportOrigin.enrichIdentity(snapshot"))
        val metadata = source("hook/MessageMetadata.kt").substringAfter("fun speaker(): String = when {").substringBefore("companion object")
        assertTrue(metadata.contains("isSend == 1 -> \"我\""))
        assertTrue(metadata.contains("talker.endsWith(\"@chatroom\") -> groupSender() ?: \"对方（群成员未知）\""))
        assertTrue(metadata.contains("else -> \"对方\""))
        assertFalse(metadata.contains("contactIdentit"))
    }

    @Test fun `newest purge rejects missing or invalid counts before the shared epoch invalidation path`() {
        val provider = source("core/AnalysisCacheProvider.kt")
        val purge = provider.substringAfter("\"analysis_cache_clear_newest\" -> {")
            .substringBefore("\n            }")
        assertTrue(purge.contains("requireNotNull(extras).getInt(\"count\", -1)"))
        assertTrue(purge.contains("require(count >= 0)"))
        assertTrue(purge.indexOf("require(count >= 0)") < purge.indexOf("purged(context)"))
        assertTrue(purge.contains("purged(context) { storage(context).clearNewest(count) }"))
        assertFalse(purge.contains("storage(context).clear()"))
        val sharedPurge = provider.substringAfter("private fun purged(").substringBefore("private fun statistics(")
        assertTrue(sharedPurge.indexOf("advanceEpoch(context)") < sharedPurge.indexOf("val deleted = delete()"))
        assertTrue(sharedPurge.contains("AnalysisResultCache.clearMemory()"))
        assertTrue(sharedPurge.contains("MoodStore.clear()"))
        assertTrue(sharedPurge.contains("statistics(context)"))
        assertTrue(sharedPurge.contains("putInt(\"deleted\", deleted)"))
    }

    @Test fun `host checks shared epoch before content memory and visible analysis cache hits`() {
        val resultCache = source("core/AnalysisResultCache.kt")
        assertTrue(resultCache.contains("SettingsTransport.call(requireNotNull(context), \"analysis_cache_epoch\""))
        assertTrue(resultCache.contains("if (context == null || !epoch.needsRefresh()) return"))
        assertTrue(resultCache.contains("clearMemory()"))
        assertTrue(resultCache.contains("MoodStore.clear()"))
        assertTrue(resultCache.contains("onInvalidated()"))
        assertTrue(resultCache.contains("Looper.getMainLooper()"))
        assertTrue(source("analysis/SignalAnalyzer.kt").contains("AnalysisResultCache.refreshEpoch()"))
        assertTrue(source("hook/MessageSniffer.kt").contains("AnalysisResultCache.refreshEpoch()"))
    }

    @Test fun `conversation metadata uses the canonical verified account and talker hash on each cache write`() {
        val key = source("core/SqliteAnalysisCache.kt")
        assertTrue(key.contains("fun conversationKey(input: AnalysisInput): String = conversationKey(input.accountScope, input.talker)"))
        val client = source("core/AnalysisResultCache.kt")
        assertTrue(client.contains("putString(\"conversation\", conversation)"))
        assertTrue(client.contains("AnalysisCacheKey.conversationKey(input)"))
        val drawer = source("hook/ReplyDrawerController.kt")
        assertTrue(drawer.contains("AnalysisCacheKey.conversationKey(account, selectedTalker)"))
        assertTrue(drawer.contains("ReplyDatabaseHistory.contactName(selectedTalker)"))
        assertTrue(drawer.contains("analysis_cache_clear_conversation"))
        assertTrue(drawer.contains("已清空本对话 ${'$'}deleted 条缓存"))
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
