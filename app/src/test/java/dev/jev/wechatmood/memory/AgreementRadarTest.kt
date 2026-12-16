package dev.jev.wechatmood.memory

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.Instant
import java.time.ZoneId

class AgreementRadarTest {
    private val zone = ZoneId.of("UTC")
    private val today = Instant.parse("2025-12-16T12:00:00Z").toEpochMilli()
    private val monday = Instant.parse("2025-12-15T12:00:00Z").toEpochMilli()

    private fun fact(topic: String, text: String, quote: String = text, validity: FactValidity? = FactValidity.PLAN,
        id: Long = 20, time: Long = monday, proposal: MemoryMessage? = null,
        relation: FactRelation? = null): MemoryFact = MemoryFact(topic, text, quote, "对方", id, time,
        proposal = proposal, validity = validity, relation = relation,
        evidenceSources = listOf(FactEvidenceSource(id, time, "对方", quote)))

    private fun row(facts: List<MemoryFact>) = MemoryStorage.storeBook(JSONObject().put("account", "local-test"),
        MemoryBook(facts.associateBy { it.key }.toMutableMap()))

    @Test fun confirmedAgreementPlanAndImportantDateBecomeCandidatesWithTheirSource() {
        val proposal = MemoryMessage(10, monday - 60_000, "我", "周五我帮你搬箱子")
        val agreement = fact("搬家约定", "周五帮忙搬箱子", "周五我也可以帮你搬箱子", FactValidity.AGREEMENT,
            proposal = proposal)
        val plan = fact("近期计划", "周五去买车票", "我周五去买车票")
        val birthday = fact("生日", "生日是4月12日", "我生日是4月12日", FactValidity.PERMANENT)

        val entries = AgreementRadar.candidates(row(listOf(agreement, plan, birthday)), today, zone)

        assertEquals(3, entries.size)
        val byText = entries.associateBy { it.fact.text }
        assertEquals(AgreementKind.AGREEMENT, byText.getValue(agreement.text).kind)
        assertEquals(AgreementKind.PLAN, byText.getValue(plan.text).kind)
        assertEquals(AgreementKind.DATE, byText.getValue(birthday.text).kind)
        assertEquals("2025-12-19", Instant.ofEpochMilli(byText.getValue(plan.text).dueAt).atZone(zone).toLocalDate().toString())
        assertEquals("2026-04-12", Instant.ofEpochMilli(byText.getValue(birthday.text).dueAt).atZone(zone).toLocalDate().toString())
        assertEquals("周五我帮你搬箱子", byText.getValue(agreement.text).fact.proposal?.text)
        assertEquals("周五我也可以帮你搬箱子", FactEvidence.recorded(byText.getValue(agreement.text).fact).last().quote)
    }

    @Test fun questionsUncertainDatesEndedItemsPendingFactsAndOrdinaryProfileAreExcluded() {
        val question = fact("见面计划", "问下周要不要见面", "下周要不要见面？")
        val uncertain = fact("共同计划", "可能下周去旅行", "可能下周去旅行")
        val ended = fact("近期安排", "已取消见面", "已取消见面", relation = FactRelation.ENDED)
        val pending = fact("近期计划", "下周准备报名")
        val ordinary = fact("工作", "在杭州工作", validity = FactValidity.CURRENT)
        val book = MemoryBook(mutableMapOf(pending.key to pending)).apply {
            this.pending[pending.key] = MemoryChange(pending.copy(text = "等待确认的新计划"))
        }
        val candidates = AgreementRadar.candidates(MemoryStorage.storeBook(JSONObject(), book.copyFacts(
            listOf(question, uncertain, ended, ordinary))))

        assertTrue(candidates.isEmpty())
    }

    @Test fun ambiguousDatesStayUnscheduledAndRecurringDatesUseTheNextOccurrence() {
        val vague = fact("近期计划", "过几天约周末", "过几天再找个周末约")
        val conflicting = fact("近期计划", "周五或周六搬家", "周五或周六搬家")
        val birthday = fact("纪念日", "纪念日是4月12日", "我们的纪念日是4月12日", FactValidity.PERMANENT)

        assertEquals(0L, AgreementRadar.candidates(row(listOf(vague)), today, zone).single().dueAt)
        assertEquals(0L, AgreementRadar.candidates(row(listOf(conflicting)), today, zone).single().dueAt)
        assertEquals("2026-04-12", Instant.ofEpochMilli(
            AgreementRadar.candidates(row(listOf(birthday)), today, zone).single().dueAt).atZone(zone).toLocalDate().toString())
        val historicalBirthday = fact("生日", "生日是1990年4月12日", "我的生日是1990年4月12日", FactValidity.PERMANENT)
        assertEquals("2026-04-12", Instant.ofEpochMilli(
            AgreementRadar.candidates(row(listOf(historicalBirthday)), today, zone).single().dueAt).atZone(zone).toLocalDate().toString())
        val numericDate = fact("近期计划", "12/19去搬家", "12/19我去帮忙搬家")
        assertEquals("2025-12-19", Instant.ofEpochMilli(
            AgreementRadar.candidates(row(listOf(numericDate)), today, zone).single().dueAt).atZone(zone).toLocalDate().toString())
    }

    @Test fun userDecisionIsRequiredAndStatusTransitionsPersistWithoutDuplicatingCandidate() {
        val source = fact("搬家计划", "下周搬家", "我下周会搬家")
        val document = row(listOf(source))
        val candidate = AgreementRadar.candidates(document, today, zone).single()

        assertEquals(AgreementStatus.CANDIDATE, candidate.status)
        assertEquals(emptyList<AgreementEntry>(), AgreementRadar.saved(document))
        val todo = AgreementRadar.decide(document, candidate, AgreementStatus.TODO, now = today)
        assertEquals(AgreementStatus.TODO, AgreementRadar.saved(document).single().status)
        assertTrue(AgreementRadar.items(document, today, zone).none { it.first.status == AgreementStatus.CANDIDATE })
        val completed = AgreementRadar.decide(document, todo, AgreementStatus.DONE, now = today + 1000)
        assertEquals(AgreementStatus.DONE, AgreementRadar.saved(document).single().status)
        val restored = AgreementRadar.decide(document, completed, AgreementStatus.TODO, now = today + 2000)
        assertEquals(AgreementStatus.TODO, restored.status)
        val ignored = AgreementRadar.decide(document, restored, AgreementStatus.IGNORED, now = today + 3000)
        assertEquals(AgreementStatus.IGNORED, AgreementRadar.saved(document).single().status)
        val reconfirmed = AgreementRadar.decide(document, ignored, AgreementStatus.TODO, now = today + 4000)
        assertEquals(AgreementStatus.TODO, reconfirmed.status)
    }

    @Test fun staleCandidatesCannotBeConfirmedAndArchivedTasksKeepTheUserSnapshot() {
        val source = fact("搬家计划", "下周搬家", "我下周会搬家")
        val document = row(listOf(source))
        val candidate = AgreementRadar.candidates(document, today, zone).single()
        assertThrows(IllegalStateException::class.java) {
            AgreementRadar.decide(document, candidate.copy(fact = textFact("另一件事")), AgreementStatus.TODO, now = today)
        }

        val saved = AgreementRadar.decide(document, candidate, AgreementStatus.TODO, now = today)
        val changed = source.copy(text = "搬家已取消", quote = "我搬家计划取消了", relation = FactRelation.ENDED)
        MemoryStorage.storeBook(document, MemoryBook(mutableMapOf(changed.key to changed)))
        val item = AgreementRadar.items(document, today, zone).single()
        assertEquals(saved, item.first)
        assertTrue(item.second)
        assertEquals("下周搬家", item.first.fact.text)
    }

    @Test fun confirmedDecisionRoundTripsAsJsonWithDateAndAllDayChoice() {
        val source = fact("近期计划", "周五见面", "我们周五见面", time = monday)
        val document = row(listOf(source))
        val candidate = AgreementRadar.candidates(document, today, zone).single()
        val dueAt = Instant.parse("2025-12-19T14:30:00Z").toEpochMilli()
        val todo = AgreementRadar.decide(document, candidate, AgreementStatus.TODO, dueAt, allDay = false, now = today)
        val restored = AgreementRadar.saved(JSONObject(document.toString())).single()
        assertEquals(todo, restored)
        assertFalse(restored.allDay)
        assertEquals(dueAt, restored.dueAt)
        assertEquals(todo, AgreementEntry.read(todo.json()))
    }

    @Test fun tidyModelDateIsStoredOnlyForAmbiguousSourceAndStillWaitsForConfirmation() {
        val now = System.currentTimeMillis()
        val today = LocalDate.now(zone)
        val dueDate = today.plusDays(3)
        val message = MemoryMessage(910, now, "对方", "过几天我帮你搬箱子")
        val operation = JSONObject().put("op", "keep").put("subject", "contact").put("topic", "搬家计划")
            .put("text", message.text).put("fact_id", "moving-boxes").put("relation", "补充")
            .put("validity", "plan").put("id", message.id).put("quote", message.text)
            .put("due_at", dueDate.toString()).put("due_all_day", true)
        val content = JSONObject().put("memory_changes_count", 1).put("memory_changes", org.json.JSONArray().put(operation))
        val body = JSONObject().put("choices", org.json.JSONArray().put(JSONObject().put("finish_reason", "stop")
            .put("message", JSONObject().put("content", content.toString())))).toString()

        val parsed = ConversationBatchProtocol.parse(body, listOf(message), emptySet(), emptyList(), LearningTrack.PROFILE)
        val fact = parsed.changes.single().fact
        assertEquals(dueDate.atStartOfDay(zone).toInstant().toEpochMilli(), fact.dueAt)
        assertTrue(fact.dueAtFromModel)
        assertEquals(true, fact.dueAllDay)
        assertEquals(fact, MemoryFact.read(fact.json()))
        val candidate = AgreementRadar.candidates(row(listOf(fact)), now, zone).single()
        assertEquals(AgreementStatus.CANDIDATE, candidate.status)
        assertTrue(candidate.dueAtFromModel)
        assertEquals(dueDate.atStartOfDay(zone).toInstant().toEpochMilli(), candidate.dueAt)
        assertTrue(AgreementRadar.saved(row(listOf(fact))).isEmpty())
    }

    @Test fun modelCannotOverrideAExplicitDateOrSuggestAnAlreadyPastDate() {
        val now = System.currentTimeMillis()
        val sources = listOf(MemoryMessage(920, now, "对方", "周五我帮你搬家"))
        val futureDate = LocalDate.now(zone).plusDays(3).toString()
        assertNull(AgreementDates.modelSuggestion(futureDate, true, sources, now, zone))
        val vague = sources.single().copy(text = "过几天我帮你搬家")
        assertNull(AgreementDates.modelSuggestion(LocalDate.now(zone).minusDays(1).toString(), true,
            listOf(vague), now, zone))
        assertNull(AgreementDates.modelSuggestion(futureDate, "true", listOf(vague), now, zone))
    }

    private fun textFact(value: String) = fact("近期计划", value, value)

    private fun MemoryBook.copyFacts(values: List<MemoryFact>) = MemoryBook(
        mutableMapOf<String, MemoryFact>().apply { putAll(facts); values.forEach { put(it.key, it) } },
        pending = mutableMapOf<String, MemoryChange>().apply { putAll(pending) })
}
