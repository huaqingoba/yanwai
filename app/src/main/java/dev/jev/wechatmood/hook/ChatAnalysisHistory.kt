package dev.jev.wechatmood.hook

import android.content.Context
import dev.jev.wechatmood.report.AnalysisExportContent
import dev.jev.wechatmood.report.AnalysisExportMediaStore
import dev.jev.wechatmood.report.AnalysisExportOrigin
import dev.jev.wechatmood.report.AnalysisOriginStash
import dev.jev.wechatmood.core.AnalysisHistoryLimits
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.AnalysisCacheKey
import dev.jev.wechatmood.core.AnalysisInput
import dev.jev.wechatmood.core.Mood
import dev.jev.wechatmood.core.MoodLog

/** Pure, injectable storage. Signatures are bounded hashes, never retained result bodies or Views. */
internal class ChatAnalysisHistoryStore(
    read: () -> String?,
    write: (String) -> Boolean,
    maxEntriesPerPost: Int = 5,
    maxPosts: Int = 100,
    private val maxSignatures: Int = 200,
    limits: (() -> AnalysisHistoryLimits)? = null,
    onDropped: ((List<MomentsAnalysisHistoryStore.Record>) -> Unit)? = null,
) : AnalysisHistoryStore {
    private val records = MomentsAnalysisHistoryStore(read, write, maxEntriesPerPost, maxPosts, limits, onDropped)
    private val signatures = LinkedHashMap<String, String>(16, 0.75f, true)

    init { require(maxSignatures > 0) }

    @Synchronized fun save(key: String, result: String, scope: String, createdAt: Long, mood: Mood? = null,
        origin: String = "") =
        records.save(key, result, scope, createdAt, mood, origin)?.also { remember(key, signature(result, scope)) }

    /** Ordinary binds never recreate a just-deleted record. An explicit history action may save it again. */
    @Synchronized fun recordIfChanged(key: String, result: String, scope: String, createdAt: Long,
        mood: Mood? = null, ensureStored: Boolean = false, origin: String = "",
        originProvider: (() -> String)? = null): MomentsAnalysisHistoryStore.Record? {
        if (key.isBlank() || result.isBlank() || scope.isBlank() || createdAt <= 0 || mood?.intentFailed == true) return null
        val signature = signature(result, scope)
        if (signatures[key] == signature && (!ensureStored || records.load(key).isNotEmpty())) return null
        val latest = records.load(key).firstOrNull()
        if (latest?.result == result && latest.scope == scope) {
            remember(key, signature)
            return null
        }
        return save(key, result, scope, createdAt, mood, originProvider?.invoke() ?: origin)
    }

    private fun signature(result: String, scope: String) = AnalysisCacheKey.digest(result, scope)
    private fun remember(key: String, signature: String) {
        signatures[key] = signature
        while (signatures.size > maxSignatures) signatures.remove(signatures.keys.first())
    }
    internal val signatureCount: Int @Synchronized get() = signatures.size

    @Synchronized override fun load(key: String) = records.load(key)
    @Synchronized override fun deleteEntry(key: String, id: String) = records.deleteEntry(key, id)
    @Synchronized override fun deletePost(key: String) = records.deletePost(key)
    @Synchronized override fun clearAll() = records.clearAll()
    @Synchronized override fun postCount() = records.postCount()
    @Synchronized fun stats() = records.stats()
}

/** A single app-context store serializes writes from different cards; apply() never waits for disk. */
internal object ChatAnalysisHistory {
    private var instance: ChatAnalysisHistoryStore? = null

    @Synchronized fun store(context: Context): ChatAnalysisHistoryStore = instance ?: run {
        val appContext = context.applicationContext ?: context
        val preferences = appContext.getSharedPreferences("yanwai_chat_analysis_history", Context.MODE_PRIVATE)
        ChatAnalysisHistoryStore(
            read = { preferences.getString("records_v1", null) },
            write = { preferences.edit().putString("records_v1", it).apply(); true },
            limits = { ModulePrefs.analysisHistoryLimits },
            onDropped = { dropped -> dropped.forEach { record ->
                AnalysisExportContent.fromJson(record.origin)?.let { AnalysisExportMediaStore.deleteFiles(appContext, it) }
            } },
        ).also { instance = it }
    }

    fun recordIfChanged(context: Context, message: AnalysisInput, mood: Mood, ensureStored: Boolean = false) {
        if (mood.intentFailed) return
        runCatching {
            store(context).recordIfChanged(message.key, ChatAnalysisPresentation.resultText(mood, message),
                ChatAnalysisPresentation.scope(message), System.currentTimeMillis(), mood, ensureStored,
                originProvider = {
                    val group = message.talker.endsWith("@chatroom")
                    val identity = if (group) null else runCatching {
                        ReplyDatabaseHistory.contactIdentity(message.talker, message.accountScope)
                    }.getOrNull()
                    val identities = if (group) ReplyDatabaseHistory.contactIdentities(
                        AnalysisExportOrigin.groupUsernames(message), message.accountScope) else emptyMap()
                    // Keep the heavier group-member reader on the export worker, never on a bubble bind.
                    val groupName = if (group) ReplyDatabaseHistory.groupDisplayName(
                        message.talker, message.accountScope).orEmpty() else ""
                    val origin = AnalysisExportOrigin.fromChat(message,
                        AnalysisOriginStash.get(message.key) ?: message.selectedImageDataUris,
                        speakerName = identity?.speakerName.orEmpty(), alias = identity?.alias.orEmpty(), identities = identities,
                        groupName = groupName)
                    AnalysisExportMediaStore.persist(context, origin).toJson()
                })
        }.onFailure { MoodLog.e("CHAT_ANALYSIS_HISTORY_FAILED 无法保存聊天分析历史", it) }
    }
}
