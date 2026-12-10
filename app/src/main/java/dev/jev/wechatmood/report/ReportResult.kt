package dev.jev.wechatmood.report

import dev.jev.wechatmood.reply.ReplyContext
import dev.jev.wechatmood.reply.ReplyMessage
import dev.jev.wechatmood.reply.parseMessageCount
import org.json.JSONObject

internal class ReportRange private constructor(val key: String, val requested: Int?) {
    val title: String get() = when (key) {
        "all" -> "全部本屏"
        "custom" -> "自定义 $requested 条"
        else -> "最近 $requested 条"
    }
    val shortLabel: String get() = requested?.let { "${it}条" } ?: "全部"

    fun actual(available: Int) = minOf(requested ?: available, available)

    fun optionLabel(available: Int): String {
        val name = if (key == "custom") "自定义…（1–5000） · $requested 条" else title
        val detail = if (requested != null && requested > available) "本屏只有 $available 条" else "可用 ${actual(available)} 条"
        return "$name（$detail）"
    }

    companion object {
        val fixed = listOf(100, 300, 1000).map { ReportRange(it.toString(), it) } + ReportRange("all", null)
        fun restore(key: String?, customCount: Int): ReportRange =
            (if (key == "custom") custom(customCount.toString()) else fixed.find { it.key == key })
                ?: fixed.first { it.requested == 300 }

        fun custom(text: String): ReportRange? = runCatching { parseMessageCount(text, 5000) }.getOrNull()
            ?.let { ReportRange("custom", it) }
    }
}

internal data class ReportSample(val talker: String, val range: ReportRange, val available: Int, val messages: List<ReplyMessage>) {
    companion object {
        fun select(page: ReplyContext, range: ReportRange) = ReportSample(page.talker, range, page.messages.size,
            page.messages.takeLast(range.actual(page.messages.size)))
    }
}

internal val reportIndices = linkedMapOf("initiative" to "我方主动指数", "beloved" to "被爱指数", "cold" to "对方冷淡指数")
internal val sternbergAxes = linkedMapOf("passion" to "激情", "intimacy" to "亲密", "commitment" to "承诺")
internal val adviceActions = linkedMapOf("stop" to "停止做", "start" to "开始做", "red_line" to "止损红线")

internal data class ReportResult(
    val talker: String, val contact: String, val createdAt: Long, val range: ReportRange,
    val available: Int, val count: Int, val model: String?, val findings: JSONObject, val insufficientReason: String? = null,
) {
    val insufficient get() = insufficientReason != null

    fun toJson() = JSONObject().apply {
        put("schema_version", 1)
        put("contact", contact)
        put("created_at", createdAt)
        put("range", range.key)
        put("range_label", range.title)
        put("requested_count", range.requested ?: JSONObject.NULL)
        put("available_count", available)
        put("actual_count", count)
        put("model", model ?: JSONObject.NULL)
        put("insufficient", insufficient)
        put("insufficient_reason", insufficientReason ?: JSONObject.NULL)
        findings.keys().forEach { put(it, findings.get(it)) }
    }
}
