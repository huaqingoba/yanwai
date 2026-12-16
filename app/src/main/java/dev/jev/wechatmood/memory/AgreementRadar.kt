package dev.jev.wechatmood.memory

import dev.jev.wechatmood.core.AnalysisCacheKey
import org.json.JSONArray
import org.json.JSONObject
import java.time.ZoneId

internal enum class AgreementStatus(val label: String) {
    CANDIDATE("待确认"), TODO("待办"), DONE("完成"), IGNORED("忽略")
}

internal enum class AgreementKind(val label: String) { AGREEMENT("约定"), PLAN("计划"), DATE("重要日期") }

/** A user decision owns its own source snapshot; tidy never writes or reschedules a task. */
internal data class AgreementEntry(val id: String, val fact: MemoryFact, val kind: AgreementKind,
    val status: AgreementStatus = AgreementStatus.CANDIDATE, val dueAt: Long = 0, val allDay: Boolean = true,
    val updatedAt: Long = 0, val dueAtFromModel: Boolean = false) {
    fun json() = JSONObject().put("id", id).put("fact", fact.json()).put("kind", kind.name)
        .put("status", status.name).put("dueAt", dueAt).put("allDay", allDay).put("updatedAt", updatedAt)
        .put("dueAtFromModel", dueAtFromModel)

    companion object {
        fun read(row: JSONObject) = AgreementEntry(row.getString("id"), MemoryFact.read(row.getJSONObject("fact")),
            AgreementKind.valueOf(row.getString("kind")), AgreementStatus.valueOf(row.getString("status")),
            row.getLong("dueAt"), row.getBoolean("allDay"), row.getLong("updatedAt"),
            row.optBoolean("dueAtFromModel")).also {
                require(it.dueAt >= 0 && it.updatedAt > 0 && it.status != AgreementStatus.CANDIDATE)
            }
    }
}

internal data class AgreementItem(val contactKey: String, val contact: String, val account: String,
    val entry: AgreementEntry, val sourceChanged: Boolean)

internal object AgreementRadar {
    const val FIELD = "agreementRadar"
    private val dateTopic = Regex("生日|纪念日|周年|重要日期")
    private val legacyTopic = Regex("约定|计划|安排|打算|见面")
    private val uncertain = Regex("也许|可能|或许|有空再|改天再|看情况|再看看|随口|开玩笑|不一定|还没确定|尚未确定|未确认|没答应|如果|假如|要不要|想不想|可以吗|希望能")
    private val ended = Regex("已取消|取消了|已完成|已经完成|作废|已结束|已经结束|不再参加|不去了")

    fun saved(row: JSONObject): List<AgreementEntry> = row.optJSONArray(FIELD)?.objects().orEmpty().map(AgreementEntry::read)

    fun candidates(row: JSONObject, now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): List<AgreementEntry> {
        val book = MemoryStorage.book(row)
        return book.facts.values.mapNotNull { fact ->
            if (fact.key in book.pending || fact.time > now || !MemoryFreshness.usable(fact, now) ||
                fact.relation == FactRelation.ENDED ||
                fact.lastReview?.state in setOf(FactReviewState.STALE, FactReviewState.ARCHIVED)) return@mapNotNull null
            val primary = FactEvidence.recorded(fact).firstOrNull { it.id == fact.messageId && it.quote.isNotBlank() }
                ?: return@mapNotNull null
            val statement = fact.text + "\n" + primary.quote
            if (uncertain.containsMatchIn(statement) || ended.containsMatchIn(statement) ||
                MemoryTurn.sensitiveText(statement)) return@mapNotNull null
            val proposal = fact.proposal
            if (proposal != null && (proposal.id <= 0 || proposal.time <= 0 || proposal.text.isBlank() ||
                    proposal.speaker == fact.speaker || proposal.time > primary.time)) return@mapNotNull null
            // A bare question or invitation has not become a commitment.
            if (primary.quote.contains('？') || primary.quote.contains('?')) return@mapNotNull null
            val kind = when {
                proposal != null -> AgreementKind.AGREEMENT
                dateTopic.containsMatchIn(fact.topic) -> AgreementKind.DATE
                fact.validity == FactValidity.AGREEMENT -> AgreementKind.AGREEMENT
                fact.validity == FactValidity.PLAN -> AgreementKind.PLAN
                fact.validity == null && legacyTopic.containsMatchIn(fact.topic) -> AgreementKind.PLAN
                else -> return@mapNotNull null
            }
            val due = AgreementDates.suggest(fact, kind, now, zone) ?: fact.dueAt.takeIf {
                it > 0 && fact.dueAtFromModel
            }?.let { AgreementDue(it, fact.dueAllDay ?: true, model = true) }
            val checkedDue = due?.takeIf {
                val localDate = java.time.Instant.ofEpochMilli(it.at).atZone(zone).toLocalDate()
                val today = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
                !localDate.isBefore(today) && (it.allDay || it.at >= now)
            }
            // Support renewals and priority edits do not create a second candidate.
            val id = AnalysisCacheKey.digest("agreement-radar", fact.key, fact.text, primary.quote,
                fact.messageId.toString(), primary.time.toString(), proposal?.id.toString(), proposal?.text.orEmpty(),
                fact.question?.id.toString(), fact.question?.text.orEmpty())
            AgreementEntry(id, fact, kind, dueAt = checkedDue?.at ?: 0, allDay = checkedDue?.allDay ?: true,
                dueAtFromModel = checkedDue?.model == true)
        }
    }

    fun items(row: JSONObject, now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): List<Pair<AgreementEntry, Boolean>> {
        val candidates = candidates(row, now, zone).associateBy { it.id }
        val saved = saved(row)
        val ids = saved.mapTo(hashSetOf()) { it.id }
        return saved.map { it to (it.id !in candidates) } + candidates.values.filter { it.id !in ids }.map { it to false }
    }

    /** Optimistic comparison is performed under MemoryStorage's contact-document lock. */
    fun decide(row: JSONObject, expected: AgreementEntry, status: AgreementStatus,
        dueAt: Long = expected.dueAt, allDay: Boolean = expected.allDay,
        now: Long = System.currentTimeMillis()): AgreementEntry {
        require(dueAt >= 0 && now > 0)
        val records = saved(row).toMutableList()
        val index = records.indexOfFirst { it.id == expected.id }
        if (index >= 0) check(records[index] == expected) { "待办已更新，请刷新后重试" }
        else {
            val candidate = candidates(row, now).firstOrNull { it.id == expected.id }
            check(expected.status == AgreementStatus.CANDIDATE && candidate != null &&
                expected.kind == candidate.kind && expected.fact == candidate.fact) {
                "约定来源已变化，请刷新后重新核对"
            }
        }
        require(when (status) {
            AgreementStatus.TODO -> true // Explicit confirmation is also required when reopening an archive.
            AgreementStatus.DONE -> expected.status == AgreementStatus.TODO
            AgreementStatus.IGNORED -> expected.status in setOf(AgreementStatus.CANDIDATE, AgreementStatus.TODO)
            AgreementStatus.CANDIDATE -> false
        })
        val result = expected.copy(status = status, dueAt = dueAt, allDay = allDay,
            updatedAt = maxOf(now, expected.updatedAt + 1))
        if (index < 0) records += result else records[index] = result
        row.put(FIELD, JSONArray(records.map { it.json() }))
        return result
    }
}
