package dev.jev.wechatmood.report

import dev.jev.wechatmood.reply.ReplyMessage
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit

internal data class ReportDayCount(val date: LocalDate, val count: Int,
    val self: Int? = null, val other: Int? = null, val unknownSender: Int? = null)

/** Counts belong to the selected database window, before media/text evidence is filtered. */
internal data class ReportStatistics(
    val source: String, val zone: ZoneId, val groupChat: Boolean,
    val total: Int, val self: Int, val other: Int, val unknownSender: Int,
    val timestamped: Int, val firstAt: Long?, val lastAt: Long?, val calendarDays: Long,
    val longestConversationMillis: Long?, val longestConversationMessages: Int,
    val replyMedianMillis: Double?, val replySamples: Int,
    val hourly: List<Int>, val daily: List<ReportDayCount>,
) {
    val dailyAverage: Double? get() = if (calendarDays > 0) timestamped.toDouble() / calendarDays else null

    fun toJson() = JSONObject().apply {
        put("source", source); put("zone", zone.id); put("group_chat", groupChat)
        put("total", total); put("self", self); put("other", other); put("unknown_sender", unknownSender)
        put("timestamped", timestamped); put("first_at", firstAt ?: JSONObject.NULL); put("last_at", lastAt ?: JSONObject.NULL)
        put("calendar_days", calendarDays); put("daily_average", dailyAverage ?: JSONObject.NULL)
        put("longest_conversation_ms", longestConversationMillis ?: JSONObject.NULL)
        put("longest_conversation_messages", longestConversationMessages)
        put("reply_median_ms", replyMedianMillis ?: JSONObject.NULL); put("reply_samples", replySamples)
        put("hourly", JSONArray(hourly))
        put("daily", JSONArray(daily.map {
            JSONObject().put("date", it.date.toString()).put("count", it.count)
                .put("self", it.self ?: JSONObject.NULL).put("other", it.other ?: JSONObject.NULL)
                .put("unknown_sender", it.unknownSender ?: JSONObject.NULL)
        }))
    }

    /** The SQL reader is descending by timestamp. This keeps raw media bodies out of the snapshot. */
    class Accumulator(private val zone: ZoneId = ZoneId.systemDefault(), private val groupChat: Boolean = false,
        private val source: String = "database") {
        private var total = 0
        private var self = 0
        private var other = 0
        private var unknown = 0
        private var timestamped = 0
        private var firstAt: Long? = null
        private var lastAt: Long? = null
        private val hourly = IntArray(24)
        private val days = mutableMapOf<LocalDate, IntArray>()
        private val replies = ArrayList<Long>()
        private var previousAt: Long? = null
        private var previousSender: Int? = null
        private var conversationEnd = 0L
        private var conversationMessages = 0
        private var conversationSelf = false
        private var conversationOther = false
        private var longestMillis: Long? = null
        private var longestMessages = 0

        fun addDescending(time: Long, sender: Int) {
            total++
            when (sender) { 1 -> self++; 0 -> other++; else -> unknown++ }
            if (time <= 0) {
                previousAt = null
                conversationMessages = 0
                return
            }
            val local = Instant.ofEpochMilli(time).atZone(zone)
            timestamped++
            hourly[local.hour]++
            val counts = days.getOrPut(local.toLocalDate()) { IntArray(3) }
            counts[when (sender) { 1 -> 0; 0 -> 1; else -> 2 }]++
            firstAt = minOf(firstAt ?: time, time)
            lastAt = maxOf(lastAt ?: time, time)
            val gap = previousAt?.let { newer ->
                require(newer >= time) { "统计消息必须按时间倒序" }
                newer - time
            }
            if (sender !in 0..1) {
                previousAt = null
                conversationMessages = 0
                return
            }
            if (!groupChat && gap != null && previousSender != sender && gap <= REPLY_WINDOW_MILLIS) replies.add(gap)
            if (gap == null || gap > CONVERSATION_GAP_MILLIS || conversationMessages == 0) {
                conversationEnd = time
                conversationMessages = 0
                conversationSelf = false
                conversationOther = false
            }
            conversationMessages++
            if (sender == 1) conversationSelf = true else conversationOther = true
            if (conversationSelf && conversationOther) {
                val duration = conversationEnd - time
                if (duration > (longestMillis ?: -1) || duration == longestMillis && conversationMessages > longestMessages) {
                    longestMillis = duration
                    longestMessages = conversationMessages
                }
            }
            previousAt = time
            previousSender = sender
        }

        fun finish(): ReportStatistics {
            val start = firstAt?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }
            val end = lastAt?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }
            val span = if (start != null && end != null) ChronoUnit.DAYS.between(start, end) + 1 else 0
            val daily = if (end == null) emptyList() else (13L downTo 0L).map {
                val day = end.minusDays(it)
                val counts = days[day] ?: IntArray(3)
                ReportDayCount(day, counts.sum(), counts[0], counts[1], counts[2])
            }
            replies.sort()
            val median = if (replies.isEmpty()) null else {
                val middle = replies.size / 2
                if (replies.size % 2 == 1) replies[middle].toDouble()
                else (replies[middle - 1].toDouble() + replies[middle]) / 2.0
            }
            return ReportStatistics(source, zone, groupChat, total, self, other, unknown, timestamped, firstAt, lastAt,
                span, longestMillis, longestMessages, median, replies.size, hourly.toList(), daily)
        }
    }

    companion object {
        const val CONVERSATION_GAP_MILLIS = 30 * 60 * 1000L
        const val REPLY_WINDOW_MILLIS = 24 * 60 * 60 * 1000L

        /** Older queued jobs only retained usable evidence. Never label that subset as all database rows. */
        fun fromMessages(messages: List<ReplyMessage>, groupChat: Boolean, zone: ZoneId = ZoneId.systemDefault()): ReportStatistics {
            val accumulator = Accumulator(zone, groupChat, "available_messages")
            messages.sortedWith(compareByDescending<ReplyMessage> { it.time }.thenByDescending { it.id }).forEach {
                accumulator.addDescending(it.time, if (it.speaker == "我") 1 else 0)
            }
            return accumulator.finish()
        }

        fun fromJson(json: JSONObject): ReportStatistics {
            fun nullableLong(key: String) = if (json.isNull(key)) null else json.getLong(key)
            val hours = json.getJSONArray("hourly")
            val days = json.getJSONArray("daily")
            val result = ReportStatistics(json.getString("source"), ZoneId.of(json.getString("zone")), json.getBoolean("group_chat"),
                json.getInt("total"), json.getInt("self"), json.getInt("other"), json.getInt("unknown_sender"),
                json.getInt("timestamped"), nullableLong("first_at"), nullableLong("last_at"), json.getLong("calendar_days"),
                nullableLong("longest_conversation_ms"), json.getInt("longest_conversation_messages"),
                if (json.isNull("reply_median_ms")) null else json.getDouble("reply_median_ms"), json.getInt("reply_samples"),
                (0 until hours.length()).map(hours::getInt), (0 until days.length()).map {
                    days.getJSONObject(it).let { day ->
                        fun sender(key: String) = if (day.isNull(key)) null else day.getInt(key)
                        ReportDayCount(LocalDate.parse(day.getString("date")), day.getInt("count"),
                            sender("self"), sender("other"), sender("unknown_sender"))
                    }
                })
            require(result.source in setOf("database", "available_messages"))
            require(listOf(result.total, result.self, result.other, result.unknownSender, result.timestamped, result.replySamples,
                result.longestConversationMessages).all { it >= 0 })
            require(result.self.toLong() + result.other + result.unknownSender == result.total.toLong())
            require(result.timestamped <= result.total && result.hourly.size == 24 && result.hourly.all { it >= 0 })
            require(result.hourly.sumOf { it.toLong() } == result.timestamped.toLong())
            require(result.daily.all { it.count >= 0 } && result.daily.sumOf { it.count.toLong() } <= result.timestamped.toLong())
            // Older snapshots only retained totals. Do not invent a sender split for them.
            require(result.daily.all { day ->
                val counts = listOf(day.self, day.other, day.unknownSender)
                counts.all { it == null } || counts.all { it != null && it >= 0 } &&
                    counts.sumOf { it!!.toLong() } == day.count.toLong()
            })
            require(result.daily.all { it.self == null } || result.daily.all { it.self != null })
            require(result.daily.sumOf { it.self?.toLong() ?: 0 } <= result.self.toLong())
            require(result.daily.sumOf { it.other?.toLong() ?: 0 } <= result.other.toLong())
            require(result.daily.sumOf { it.unknownSender?.toLong() ?: 0 } <= result.unknownSender.toLong())
            require(result.replySamples <= result.total && result.longestConversationMessages <= result.total)
            require((result.replyMedianMillis == null) == (result.replySamples == 0))
            require(result.replyMedianMillis?.let { it.isFinite() && it in 0.0..REPLY_WINDOW_MILLIS.toDouble() } != false)
            require(!result.groupChat || result.replyMedianMillis == null)
            require(result.longestConversationMillis?.let { it >= 0 && result.longestConversationMessages >= 2 } != false)
            if (result.timestamped == 0) {
                require(result.firstAt == null && result.lastAt == null && result.calendarDays == 0L && result.daily.isEmpty())
            } else {
                val first = requireNotNull(result.firstAt)
                val last = requireNotNull(result.lastAt)
                require(first > 0 && last >= first && result.daily.size == 14)
                val start = Instant.ofEpochMilli(first).atZone(result.zone).toLocalDate()
                val end = Instant.ofEpochMilli(last).atZone(result.zone).toLocalDate()
                require(result.calendarDays == ChronoUnit.DAYS.between(start, end) + 1)
                require(result.daily.map { it.date } == (13L downTo 0L).map(end::minusDays))
            }
            return result
        }
    }
}
