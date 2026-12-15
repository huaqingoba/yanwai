package dev.jev.wechatmood.memory

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.max

/** The display and reply policy for a verified profile fact. */
internal enum class FactFreshness { FRESH, EXPIRED, CONFIRMED }

internal data class FactFreshnessInfo(
    val state: FactFreshness,
    val ttlDays: Int?,
    val ageDays: Long,
    val label: String,
) {
    val expired get() = state == FactFreshness.EXPIRED
}

/**
 * Freshness is derived from the source message, never from the time a tidy run finishes.
 * The default is deliberately conservative: a fact remains visible in the editor after expiry,
 * where the user can confirm or remove it, while expired facts are left out of reply context.
 */
internal object MemoryFreshness {
    const val SHORT_TTL_DAYS = 30
    const val MEDIUM_TTL_DAYS = 60
    const val DEFAULT_TTL_DAYS = 90
    const val PREFERENCE_TTL_DAYS = 180

    private val permanentTopics = listOf("生日", "称呼", "名字", "过敏", "忌口", "血型", "边界", "禁忌")
    private val shortTopics = listOf("近期", "打算", "安排", "计划", "搬家", "居住", "借款", "借钱", "旅行", "旅游", "出差", "约定", "见面", "改期")
    private val mediumTopics = listOf("作息", "感情", "压力", "近况")
    private val preferenceTopics = listOf("兴趣", "爱好", "饮食偏好", "购物习惯", "工作单位", "工作内容", "同事关系")
    private val temporaryText = listOf("近期", "目前", "正在", "打算", "计划", "下个月", "这周", "本周", "明天", "后天", "最近", "已经", "搬家", "减肥", "考试", "面试", "借")
    private const val DAY_MS = 24L * 60 * 60 * 1000
    private val dateFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")

    /** Null means that this category has no automatic expiry. */
    fun ttlDays(fact: MemoryFact): Int? {
        if (fact.manual || fact.validUntil == Long.MAX_VALUE) return null
        val topic = fact.topic.trim()
        val text = fact.text.trim()
        if (permanentTopics.any(topic::contains)) return null
        if (shortTopics.any(topic::contains) || temporaryText.any(text::contains)) return SHORT_TTL_DAYS
        if (mediumTopics.any(topic::contains)) return MEDIUM_TTL_DAYS
        if (preferenceTopics.any(topic::contains)) return PREFERENCE_TTL_DAYS
        return DEFAULT_TTL_DAYS
    }

    fun info(fact: MemoryFact, now: Long = System.currentTimeMillis()): FactFreshnessInfo {
        val ageDays = if (fact.time <= 0 || now <= fact.time) 0 else (now - fact.time) / DAY_MS
        if (fact.manual || fact.validUntil == Long.MAX_VALUE) {
            return FactFreshnessInfo(FactFreshness.CONFIRMED, null, ageDays, "仍有效 · ${ageLabel(fact.time, now)}")
        }
        val ttl = ttlDays(fact)
        val expired = ttl != null && fact.time > 0 && now >= fact.time + ttl * DAY_MS
        val state = if (expired) FactFreshness.EXPIRED else FactFreshness.FRESH
        val label = if (expired) "已过期 · ${ageLabel(fact.time, now)} · 建议复核"
        else "${ageLabel(fact.time, now)} · ${ttl?.let { "${it}天复核" } ?: "长期"}"
        return FactFreshnessInfo(state, ttl, ageDays, label)
    }

    fun isExpired(fact: MemoryFact, now: Long = System.currentTimeMillis()) = info(fact, now).expired

    fun ageLabel(time: Long, now: Long = System.currentTimeMillis()): String {
        if (time <= 0 || now <= time) return "刚刚"
        val days = max(0L, (now - time) / DAY_MS)
        return when {
            days == 0L -> "今天"
            days < 7L -> "${days}天前"
            days < 60L -> "约${days / 7}周前"
            else -> "约${days / 30}个月前"
        }
    }

    fun dateLabel(time: Long): String = if (time <= 0) "未知日期" else
        dateFormatter.withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(time))
}
