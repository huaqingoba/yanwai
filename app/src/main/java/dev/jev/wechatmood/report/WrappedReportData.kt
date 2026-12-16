package dev.jev.wechatmood.report

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal object WrappedReportData {
    const val KIND = "yearly_wrapped"
    private val date = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ROOT)

    fun create(contact: String, stamp: Long, snapshot: WrappedSnapshot): JSONObject {
        val stats = snapshot.statistics
        val rangeText = snapshot.range.year?.let { "$it 年" } ?: run {
            val start = stats.firstAt?.let { date.format(Instant.ofEpochMilli(it).atZone(stats.zone)) }
            val end = stats.lastAt?.let { date.format(Instant.ofEpochMilli(it).atZone(stats.zone)) }
            if (start != null && end != null) "全部历史 · $start 至 $end" else "全部保留历史"
        }
        val hour = stats.hourly.indices.maxByOrNull { stats.hourly[it] }?.takeIf { stats.hourly[it] > 0 }
        val summary = buildString {
            append("${rangeText}共核对 ${stats.total} 条聊天记录")
            if (hour != null) append("，最活跃时段为 ${hour} 时")
            snapshot.mostUsedEmoji?.let { append("，最常见表情是 ${it.value}") }
            append("。")
        }
        return JSONObject().apply {
            put("schema_version", 1)
            put("report_kind", KIND)
            put("created_at", stamp)
            put("contact", contact)
            put("range", snapshot.range.year?.toString() ?: "all")
            put("range_label", rangeText)
            put("requested_count", JSONObject.NULL)
            put("available_count", snapshot.totalAvailable)
            put("actual_count", stats.total)
            put("model", JSONObject.NULL)
            put("insufficient", false)
            put("insufficient_reason", JSONObject.NULL)
            put("local_statistics", stats.toJson())
            put("summary", JSONObject().put("text", summary))
            put("wrapped_range", JSONObject().apply {
                put("year", snapshot.range.year ?: JSONObject.NULL)
                put("zone", snapshot.range.zone.id)
                put("label", rangeText)
                put("first_at", stats.firstAt ?: JSONObject.NULL)
                put("last_at", stats.lastAt ?: JSONObject.NULL)
                put("timestamped", stats.timestamped)
            })
            put("wrapped_monthly", JSONArray(snapshot.monthly.map { (month, count) ->
                JSONObject().put("month", month.toString()).put("count", count)
            }))
            put("wrapped_peak_hour", if (hour == null) JSONObject.NULL else JSONObject()
                .put("hour", hour).put("count", stats.hourly[hour]).put("zone", stats.zone.id))
            put("wrapped_emoji", snapshot.mostUsedEmoji?.let {
                JSONObject().put("value", it.value).put("count", it.count).apply {
                    if (it.quote != null) put("quote", it.quote)
                }
            } ?: JSONObject.NULL)
            put("wrapped_first_topic", snapshot.firstTopic?.let {
                JSONObject().put("topic", it.topic).put("time", it.time).put("speaker", it.speaker)
                    .put("source_id", it.sourceId.toString()).apply { if (it.quote != null) put("quote", it.quote) }
            } ?: JSONObject.NULL)
            put("wrapped_latest_chat", snapshot.latestMessage?.let {
                JSONObject().put("time", it.time).put("speaker", it.speaker)
            } ?: JSONObject.NULL)
            put("originals_requested", snapshot.includeOriginal)
            put("originals_included", snapshot.includeOriginal &&
                (snapshot.mostUsedEmoji?.quote != null || snapshot.firstTopic?.quote != null))
            put("privacy_warning", true)
        }
    }

    fun isWrapped(data: JSONObject) = data.optString("report_kind") == KIND

    fun rangeLabel(data: JSONObject) = data.optJSONObject("wrapped_range")?.optString("label")
        ?.takeIf(String::isNotBlank) ?: data.optString("range_label", "年度 Wrapped")

}
