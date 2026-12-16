package dev.jev.wechatmood.report

import dev.jev.wechatmood.core.AnalysisCacheKey
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlin.math.abs

/** Half-open calendar windows, frozen at generation time, with no shared messages. */
internal data class TemperaturePeriod(val start: LocalDate, val end: LocalDate, val zone: ZoneId) {
    init { require(start < end && ChronoUnit.DAYS.between(start, end) <= 31) }
    val days get() = ChronoUnit.DAYS.between(start, end).toInt()
    val startAt get() = start.atStartOfDay(zone).toInstant().toEpochMilli()
    val endAt get() = end.atStartOfDay(zone).toInstant().toEpochMilli()
    val dates get() = (0 until days).map { start.plusDays(it.toLong()) }
    val label get() = "$start 至 ${end.minusDays(1)}"
    fun contains(time: Long) = time >= startAt && time < endAt
}

internal data class TemperaturePeriods(val today: LocalDate, val zone: ZoneId) {
    val recent = TemperaturePeriod(today.minusDays(14), today, zone)
    private val monthStart = today.withDayOfMonth(1)
    val baseline = TemperaturePeriod(monthStart.minusMonths(1), minOf(monthStart, recent.start), zone)
    val baselineLabel = if (baseline.end == monthStart) "上个月" else "上个月（去除重叠日期）"
}

/** Full daily bins are separate from ReportStatistics' legacy last-14-days chart. */
internal data class TemperatureWindow(val period: TemperaturePeriod, val statistics: ReportStatistics,
    val daily: List<ReportDayCount>) {
    init {
        require(statistics.source == "database" && !statistics.groupChat && statistics.zone == period.zone)
        require(statistics.total == statistics.timestamped)
        require(daily.map { it.date } == period.dates)
        require(daily.all { day ->
            val split = listOf(day.self, day.other, day.unknownSender)
            split.all { it != null && it >= 0 } && split.sumOf { it!!.toLong() } == day.count.toLong()
        })
        require(daily.sumOf { it.count.toLong() } == statistics.total.toLong())
        require(daily.sumOf { it.self!!.toLong() } == statistics.self.toLong())
        require(daily.sumOf { it.other!!.toLong() } == statistics.other.toLong())
        require(daily.sumOf { it.unknownSender!!.toLong() } == statistics.unknownSender.toLong())
        require(statistics.firstAt?.let(period::contains) != false && statistics.lastAt?.let(period::contains) != false)
        require(statistics.daily.all { day ->
            day == (daily.firstOrNull { it.date == day.date } ?: ReportDayCount(day.date, 0, 0, 0, 0))
        })
    }
    val dailyAverage get() = statistics.total.toDouble() / period.days
    val activeDays get() = daily.count { it.count > 0 }
    val mutualDays get() = daily.count { it.self!! > 0 && it.other!! > 0 }
    val mutualShare get() = mutualDays * 100.0 / period.days

    fun toJson() = JSONObject().put("start", period.start.toString()).put("end", period.end.toString())
        .put("statistics", statistics.toJson()).put("days", JSONArray(daily.map {
            JSONObject().put("date", it.date.toString()).put("self", it.self).put("other", it.other)
                .put("unknown", it.unknownSender)
        }))

    companion object {
        fun read(data: JSONObject, period: TemperaturePeriod): TemperatureWindow {
            require(data.getString("start") == period.start.toString() && data.getString("end") == period.end.toString())
            val rows = data.getJSONArray("days")
            val daily = (0 until rows.length()).map { index -> rows.getJSONObject(index).let {
                val self = it.getInt("self"); val other = it.getInt("other"); val unknown = it.getInt("unknown")
                ReportDayCount(LocalDate.parse(it.getString("date")), Math.addExact(Math.addExact(self, other), unknown),
                    self, other, unknown)
            } }
            return TemperatureWindow(period, ReportStatistics.fromJson(data.getJSONObject("statistics")), daily)
        }
    }
}

internal data class TemperatureSnapshot(val scope: String, val periods: TemperaturePeriods,
    val available: Int, val through: Long, val retainedFirstDate: LocalDate?, val invalidTimes: Int,
    val baseline: TemperatureWindow, val recent: TemperatureWindow) {
    init {
        require(ReportId.hashPattern.matches(scope) && through >= 0 && available >= 0 && invalidTimes in 0..available)
        require(baseline.period == periods.baseline && recent.period == periods.recent)
        require(baseline.statistics.total.toLong() + recent.statistics.total + invalidTimes <= available.toLong())
        require((retainedFirstDate == null) == (invalidTimes == available))
        require(listOfNotNull(baseline.statistics.firstAt, recent.statistics.firstAt).all {
            retainedFirstDate != null && retainedFirstDate <= Instant.ofEpochMilli(it).atZone(periods.zone).toLocalDate()
        })
    }
    fun toJson() = JSONObject().put("format", 1).put("scope", scope).put("today", periods.today.toString())
        .put("zone", periods.zone.id).put("available", available).put("through", through.toString())
        .put("retained_first_date", retainedFirstDate?.toString() ?: JSONObject.NULL).put("invalid_times", invalidTimes)
        .put("baseline", baseline.toJson()).put("recent", recent.toJson())

    companion object {
        fun scope(account: String, talker: String): String {
            require(ReportId.hashPattern.matches(account) && talker.isNotBlank() && !talker.endsWith("@chatroom"))
            return AnalysisCacheKey.digest("temperature-v1", account, talker)
        }
        fun read(data: JSONObject): TemperatureSnapshot {
            require(data.getInt("format") == 1)
            val periods = TemperaturePeriods(LocalDate.parse(data.getString("today")), ZoneId.of(data.getString("zone")))
            return TemperatureSnapshot(data.getString("scope"), periods, data.getInt("available"), data.getString("through").toLong(),
                if (data.isNull("retained_first_date")) null else LocalDate.parse(data.getString("retained_first_date")),
                data.getInt("invalid_times"), TemperatureWindow.read(data.getJSONObject("baseline"), periods.baseline),
                TemperatureWindow.read(data.getJSONObject("recent"), periods.recent))
        }
    }
}

internal enum class TemperatureTrend(val label: String) {
    WARMING("升温"), STABLE("稳定"), COOLING("降温"), MIXED("变化不一致"), INSUFFICIENT("样本不足"),
}

internal data class TemperatureMetric(val key: String, val label: String, val before: Double?, val after: Double?,
    val unit: String, val vote: Int) {
    val delta get() = if (before == null || after == null) null else after - before
    val relative get() = if (before == null || after == null || before == 0.0) null else (after - before) / before * 100
}

internal data class TemperatureHistoryCheck(val checked: Int = 0, val reducedDates: Set<LocalDate> = emptySet(),
    val legacy: Int = 0, val unreadable: Int = 0) {
    companion object {
        /** Only matching account/contact/zone and fully elapsed shared dates can expose lost records. */
        fun compare(current: TemperatureSnapshot, previous: List<TemperatureSnapshot>): TemperatureHistoryCheck {
            val days = (current.baseline.daily + current.recent.daily).associateBy { it.date }
            val reduced = mutableSetOf<LocalDate>()
            var checked = 0
            previous.filter { it.scope == current.scope && it.periods.zone == current.periods.zone &&
                it.periods.today <= current.periods.today }.forEach { old ->
                val shared = (old.baseline.daily + old.recent.daily).filter { it.date in days }
                if (shared.isNotEmpty()) checked++
                for (day in shared) {
                    val now = days.getValue(day.date)
                    if (day.self!! > now.self!! || day.other!! > now.other!! || day.unknownSender!! > now.unknownSender!!)
                        reduced += day.date
                }
            }
            return TemperatureHistoryCheck(checked, reduced)
        }
    }
}

internal data class TemperatureComparison(val trend: TemperatureTrend, val metrics: List<TemperatureMetric>,
    val reasons: List<String>)

/** Fixed, disclosed thresholds describe recorded interaction. They are not a calibrated emotion score. */
internal object RelationshipTemperature {
    const val MIN_MESSAGES = 20
    const val MIN_ACTIVE_DAYS = 3
    const val MIN_PER_SENDER = 5
    const val MIN_REPLIES = 5
    const val METHOD = "每段至少 20 条消息、3 个活跃日、双方各 5 条、5 个交替发言样本；缺少时间、发言归属不明或记录覆盖不足时暂不判断。"
    const val THRESHOLDS = "日均消息变化至少 25% 且至少 1 条/日；双方发言日占比变化至少 15 个百分点；回复间隔与最长连续对话时长变化至少 25% 且至少 1 分钟。至少两项同向且没有反向项才显示升温或降温；全部未达阈值为稳定，其余为变化不一致。"
    const val CAUTION = "这些变化只描述本机保留记录中的互动，不能代表感情真相。聊天范围、节假日、工作安排和缺失消息都可能造成假变化；不发送关系变冷通知。"

    fun compare(snapshot: TemperatureSnapshot, history: TemperatureHistoryCheck = TemperatureHistoryCheck()): TemperatureComparison {
        val before = snapshot.baseline; val after = snapshot.recent
        fun vote(old: Double?, new: Double?, minimum: Double, relative: Boolean = true, invert: Boolean = false): Int {
            if (old == null || new == null) return 0
            val delta = new - old
            if (abs(delta) < minimum || relative && (old == 0.0 || abs(delta) < abs(old) * .25)) return 0
            return (if (delta > 0) 1 else -1) * if (invert) -1 else 1
        }
        val metrics = listOf(
            TemperatureMetric("daily", "日均消息", before.dailyAverage, after.dailyAverage, "条/日",
                vote(before.dailyAverage, after.dailyAverage, 1.0)),
            TemperatureMetric("mutual", "双方发言日占比", before.mutualShare, after.mutualShare, "%",
                vote(before.mutualShare, after.mutualShare, 15.0, relative = false)),
            TemperatureMetric("conversation", "最长连续对话", before.statistics.longestConversationMillis?.toDouble(),
                after.statistics.longestConversationMillis?.toDouble(), "ms",
                vote(before.statistics.longestConversationMillis?.toDouble(), after.statistics.longestConversationMillis?.toDouble(),
                    60_000.0)),
            TemperatureMetric("reply", "回复间隔中位数", before.statistics.replyMedianMillis, after.statistics.replyMedianMillis, "ms",
                vote(before.statistics.replyMedianMillis, after.statistics.replyMedianMillis, 60_000.0, invert = true)),
        )
        val reasons = buildList {
            for ((label, window) in listOf(snapshot.periods.baselineLabel to before, "最近两周" to after)) {
                val stats = window.statistics
                if (stats.total < MIN_MESSAGES) add("$label 只有 ${stats.total} 条消息，至少需要 $MIN_MESSAGES 条。")
                if (window.activeDays < MIN_ACTIVE_DAYS) add("$label 只有 ${window.activeDays} 个活跃日，至少需要 $MIN_ACTIVE_DAYS 天。")
                if (stats.self < MIN_PER_SENDER || stats.other < MIN_PER_SENDER) add("$label 需要双方各至少 $MIN_PER_SENDER 条消息。")
                if (stats.replySamples < MIN_REPLIES) add("$label 只有 ${stats.replySamples} 个交替发言样本，至少需要 $MIN_REPLIES 个。")
                if (stats.unknownSender > 0) add("$label 有 ${stats.unknownSender} 条消息无法确认发言归属。")
            }
            if (snapshot.retainedFirstDate == null || snapshot.retainedFirstDate > snapshot.periods.baseline.start)
                add("保留记录未覆盖上个月窗口的起点，可能是新聊天或历史缺失。")
            if (snapshot.invalidTimes > 0) add("有 ${snapshot.invalidTimes} 条记录缺少有效时间，无法确定所属周期。")
            if (history.reducedDates.isNotEmpty()) add("与同账号历史快照相比，${history.reducedDates.size} 天的记录减少或发言归属改变，聊天范围可能已变化。")
        }
        val up = metrics.count { it.vote > 0 }; val down = metrics.count { it.vote < 0 }
        val trend = when {
            reasons.isNotEmpty() -> TemperatureTrend.INSUFFICIENT
            up >= 2 && down == 0 -> TemperatureTrend.WARMING
            down >= 2 && up == 0 -> TemperatureTrend.COOLING
            up == 0 && down == 0 -> TemperatureTrend.STABLE
            else -> TemperatureTrend.MIXED
        }
        return TemperatureComparison(trend, metrics, reasons)
    }
}
