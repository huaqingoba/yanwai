package dev.jev.wechatmood.report

import dev.jev.wechatmood.hook.MessageMetadata
import dev.jev.wechatmood.reply.ChatHistoryUnavailable
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.CancellationException

/** Streams metadata only. The existing verified report handle freezes the account, contact and upper ID. */
internal class TemperatureHistory(private val account: String, private val talker: String, private val total: Int,
    private val through: Long, private val scan: (String, Array<String>, (MessageMetadata) -> Unit) -> Unit) {
    fun read(periods: TemperaturePeriods, checkActive: () -> Unit = {}): TemperatureSnapshot {
        val scope = TemperatureSnapshot.scope(account, talker)
        val baseline = WindowAccumulator(periods.baseline)
        val recent = WindowAccumulator(periods.recent)
        var firstDate: LocalDate? = null
        var invalidTimes = 0
        var rows = 0
        var previousTime = Long.MAX_VALUE
        var previousId = Long.MAX_VALUE
        try {
            checkActive()
            scan(ROWS_SQL, arrayOf(talker, through.toString())) { row ->
                checkActive()
                check(row.talker == talker && row.messageId in 1..through)
                check(row.createdAt < previousTime || row.createdAt == previousTime && row.messageId < previousId)
                previousTime = row.createdAt; previousId = row.messageId
                rows++
                if (row.createdAt <= 0) invalidTimes++ else {
                    val date = Instant.ofEpochMilli(row.createdAt).atZone(periods.zone).toLocalDate()
                    firstDate = minOf(firstDate ?: date, date)
                    when {
                        periods.recent.contains(row.createdAt) -> recent.add(row.createdAt, row.isSend, date)
                        periods.baseline.contains(row.createdAt) -> baseline.add(row.createdAt, row.isSend, date)
                    }
                }
            }
            checkActive()
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { throw ChatHistoryUnavailable.readFailure(e) }
        if (rows != total) throw ChatHistoryUnavailable("聊天记录已变化，请重新生成关系温度计")
        return TemperatureSnapshot(scope, periods, total, through, firstDate, invalidTimes, baseline.finish(), recent.finish())
    }

    private class WindowAccumulator(private val period: TemperaturePeriod) {
        private val statistics = ReportStatistics.Accumulator(period.zone)
        private val counts = period.dates.associateWith { IntArray(3) }
        fun add(time: Long, sender: Int, date: LocalDate) {
            statistics.addDescending(time, sender)
            counts.getValue(date)[when (sender) { 1 -> 0; 0 -> 1; else -> 2 }]++
        }
        fun finish() = TemperatureWindow(period, statistics.finish(), counts.map { (date, split) ->
            ReportDayCount(date, split.sum(), split[0], split[1], split[2])
        })
    }

    companion object {
        // No LIMIT, content, transcript, media path, or message body is read, retained or sent.
        const val ROWS_SQL = "SELECT msgId, type, isSend, talker, createTime, msgSvrId, NULL AS content, NULL AS imgPath " +
            "FROM message WHERE talker = ? AND msgId <= ? ORDER BY createTime DESC, msgId DESC"
    }
}
