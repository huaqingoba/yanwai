package dev.jev.wechatmood.memory

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.max
import org.json.JSONArray
import org.json.JSONObject

enum class FactReviewState { CONFIRMED, STALE, ARCHIVED }
enum class FactReviewOrigin { RULE, MODEL, USER }

/** Append-only decisions retain the actual source excerpt even after the tidy queue is drained. */
data class FactReview(val state: FactReviewState, val origin: FactReviewOrigin, val reviewedAt: Long,
    val evidenceAt: Long, val batchId: String, val reason: String, val sources: List<MemoryMessage>) {
    fun json() = JSONObject().put("state", state.name).put("origin", origin.name).put("reviewedAt", reviewedAt)
        .put("evidenceAt", evidenceAt).put("batchId", batchId).put("reason", reason)
        .put("sources", JSONArray(sources.map { JSONObject().put("id", it.id).put("time", it.time)
            .put("speaker", it.speaker).put("quote", it.text) }))

    companion object {
        fun read(row: JSONObject) = FactReview(FactReviewState.valueOf(row.getString("state")),
            FactReviewOrigin.valueOf(row.getString("origin")), row.getLong("reviewedAt"), row.getLong("evidenceAt"),
            row.optString("batchId"), row.getString("reason"), row.getJSONArray("sources").objects().map {
                MemoryMessage(it.getLong("id"), it.getLong("time"), it.getString("speaker"), it.getString("quote"))
            })
    }
}

internal data class FactReviewDecision(val expected: MemoryFact, val state: FactReviewState,
    val evidenceAt: Long, val batchId: String, val reason: String, val sources: List<MemoryMessage>)

/** The display and reply policy for a verified profile fact. */
internal enum class FactFreshness { FRESH, EXPIRED, CONFIRMED, STALE, ARCHIVED }

internal data class FactFreshnessInfo(
    val state: FactFreshness,
    val ttlDays: Int?,
    val ageDays: Long,
    val label: String,
) {
    val expired get() = state == FactFreshness.EXPIRED
    val requiresConfirmation get() = state in setOf(FactFreshness.EXPIRED, FactFreshness.STALE, FactFreshness.ARCHIVED)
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
        if (fact.isLongTerm) return null
        if (fact.manual || fact.validUntil == Long.MAX_VALUE) return null
        fact.validity?.let { return it.ttlDays }
        return classify(fact).ttlDays
    }

    /** Preserve the former topic/text rules while assigning a per-fact class to migrated data. */
    fun classify(fact: MemoryFact): FactValidity {
        val topic = fact.topic.trim()
        val text = fact.text.trim()
        if (permanentTopics.any(topic::contains)) return FactValidity.PERMANENT
        if (shortTopics.any(topic::contains) || temporaryText.any(text::contains))
            return if (listOf("约定", "见面", "改期", "周五", "周末").any(topic::contains)) FactValidity.AGREEMENT else FactValidity.PLAN
        if (mediumTopics.any(topic::contains)) return FactValidity.CURRENT
        if (preferenceTopics.any(topic::contains)) return FactValidity.PREFERENCE
        return FactValidity.DEFAULT
    }

    fun info(fact: MemoryFact, now: Long = System.currentTimeMillis()): FactFreshnessInfo {
        val review = fact.lastReview
        val evidenceAt = maxOf(fact.time, review?.evidenceAt ?: 0)
        val ageDays = if (evidenceAt <= 0 || now <= evidenceAt) 0 else (now - evidenceAt) / DAY_MS
        fun detail(label: String) = listOf(label, reviewLabel(fact)).filter { it.isNotBlank() }.joinToString("\n")
        if (fact.isLongTerm) {
            return FactFreshnessInfo(FactFreshness.CONFIRMED, null, ageDays,
                detail(if (fact.longTerm == true) "长期有效 · 用户设置" else "仍有效 · 用户确认"))
        }
        val ttl = ttlDays(fact)
        if (review?.state == FactReviewState.STALE || review?.state == FactReviewState.ARCHIVED) {
            val state = if (review.state == FactReviewState.STALE) FactFreshness.STALE else FactFreshness.ARCHIVED
            val label = if (state == FactFreshness.STALE) "已变化 · 待核对" else "已结束 · 保留原文"
            return FactFreshnessInfo(state, ttl, ageDays, detail("$label · 暂不用于回复"))
        }
        val expired = ttl != null && evidenceAt > 0 && now >= evidenceAt && (now - evidenceAt) / DAY_MS >= ttl
        val state = when {
            expired -> FactFreshness.EXPIRED
            review?.state == FactReviewState.CONFIRMED -> FactFreshness.CONFIRMED
            else -> FactFreshness.FRESH
        }
        val label = if (expired) "已过期 · ${ageLabel(evidenceAt, now)} · 建议复核"
        else "${if (state == FactFreshness.CONFIRMED) "仍有效 · " else ""}${ageLabel(evidenceAt, now)} · ${ttl?.let { "${it}天复核" } ?: "长期"}"
        return FactFreshnessInfo(state, ttl, ageDays, detail(label))
    }

    fun isExpired(fact: MemoryFact, now: Long = System.currentTimeMillis()) = info(fact, now).expired
    fun usable(fact: MemoryFact, now: Long = System.currentTimeMillis()) = !info(fact, now).requiresConfirmation
    fun needsReview(fact: MemoryFact, now: Long = System.currentTimeMillis()) =
        info(fact, now).requiresConfirmation && fact.lastReview?.origin != FactReviewOrigin.USER

    fun reviewableCount(facts: Collection<MemoryFact>, now: Long = System.currentTimeMillis()) =
        facts.count { needsReview(it, now) }.coerceAtMost(5)

    fun reviewLabel(fact: MemoryFact): String = fact.lastReview?.let { review ->
        val origin = when (review.origin) {
            FactReviewOrigin.RULE -> "规则续期"
            FactReviewOrigin.MODEL -> "整理时自动复核"
            FactReviewOrigin.USER -> "人工确认"
        }
        val source = review.sources.joinToString("、") { "${it.id}（${dateLabel(it.time)}）" }
        listOf("$origin · ${dateLabel(review.reviewedAt)}：${review.reason}",
            source.takeIf { it.isNotBlank() }?.let { "依据消息 $it" }.orEmpty(),
            review.batchId.takeIf { it.isNotBlank() }?.let { "批次 $it" }.orEmpty()).filter { it.isNotBlank() }.joinToString("\n")
    }.orEmpty()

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
