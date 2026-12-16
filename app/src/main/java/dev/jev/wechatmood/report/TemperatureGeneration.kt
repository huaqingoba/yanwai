package dev.jev.wechatmood.report

import android.app.PendingIntent
import android.content.Context
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.hook.ReplyDatabaseHistory
import dev.jev.wechatmood.reply.ChatHistoryUnavailable
import dev.jev.wechatmood.reply.ReplyContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import java.time.Instant
import java.time.ZoneId

internal object TemperatureGeneration {
    /** Scan only metadata from the verified open database and save one local, model-free comparison card. */
    suspend fun create(context: Context, anchor: ReplyContext, expectedAccount: String, talker: String): PendingIntent =
        withContext(Dispatchers.IO) {
            if (talker.endsWith("@chatroom")) throw ChatHistoryUnavailable("关系温度计目前只支持单聊")
            val history = ReplyDatabaseHistory.reportHistory(anchor)
            if (history.account != expectedAccount || history.talker != talker)
                throw ChatHistoryUnavailable("聊天账号或联系人已变化，请回到当前单聊重试")
            val zone = ZoneId.systemDefault()
            val now = System.currentTimeMillis()
            val periods = TemperaturePeriods(Instant.ofEpochMilli(now).atZone(zone).toLocalDate(), zone)
            val active = currentCoroutineContext()
            val snapshot = history.temperature(periods) { active.ensureActive() }
            val previous = ReportHistoryBridge.temperatureSnapshots(context, talker, snapshot.scope)
            val check = TemperatureHistoryCheck.compare(snapshot, previous)
            val comparison = RelationshipTemperature.compare(snapshot, check)
            val label = ReplyDatabaseHistory.contactLabel(expectedAccount, talker) ?: talker
            val report = TemperatureReport(snapshot, comparison, label.take(64), now, check)
            active.ensureActive()
            MoodLog.i("TEMPERATURE_SNAPSHOT talker=$talker rows=${snapshot.available} baseline=${snapshot.baseline.statistics.total} recent=${snapshot.recent.statistics.total} trend=${comparison.trend} history=${check.checked} reduced=${check.reducedDates.size}")
            ReportBridge.saveTemperature(context.applicationContext, talker, report.toJson())
        }
}
