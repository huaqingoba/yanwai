package dev.jev.wechatmood.report

import android.content.Context
import android.os.Bundle
import android.app.PendingIntent
import dev.jev.wechatmood.core.SettingsTransport
import dev.jev.wechatmood.hook.ReplyDatabaseHistory
import dev.jev.wechatmood.memory.MemoryFact
import dev.jev.wechatmood.hook.MessageSniffer
import dev.jev.wechatmood.reply.ReplyContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import org.json.JSONArray
import org.json.JSONObject

internal object WrappedGeneration {
    /** Scans the verified open WeChat database and saves the finished card locally through the module store. */
    suspend fun create(context: Context, anchor: ReplyContext, account: String, talker: String,
        range: WrappedTimeRange, includeOriginal: Boolean): PendingIntent = withContext(Dispatchers.IO) {
        val history = ReplyDatabaseHistory.wrappedHistory(anchor, account, talker)
        val facts = runCatching {
            SettingsTransport.call(context, "wrapped_facts", account, Bundle().apply { putString("talker", talker) })
                ?.takeIf { it.getBoolean("enabled") }
                ?.getString("facts")?.let(::JSONArray)?.let { rows ->
                    (0 until rows.length()).mapNotNull { index ->
                        runCatching { MemoryFact.read(rows.getJSONObject(index)) }.getOrNull()
                    }
                }.orEmpty()
        }.getOrDefault(emptyList())
        val candidates = WrappedTopics.candidates(facts, range)
        val active = currentCoroutineContext()
        val snapshot = history.read(range, candidates, includeOriginal) { active.ensureActive() }
        active.ensureActive()
        val contact = ReplyDatabaseHistory.contactLabel(account, talker) ?: talker
        val data = WrappedReportData.create(contact, System.currentTimeMillis(), snapshot)
        ReportBridge.saveWrapped(context.applicationContext, talker, data)
    }
}
