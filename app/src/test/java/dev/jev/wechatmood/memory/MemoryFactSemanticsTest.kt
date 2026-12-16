package dev.jev.wechatmood.memory

import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class MemoryFactSemanticsTest {
    private fun fact(text: String, id: Long, factId: String = "home", relation: FactRelation? = null) =
        MemoryFact("居住地", text, "原话 $id", "对方", id, id * 1_000, support = 5,
            supportIds = setOf(id), factId = factId, validity = FactValidity.CURRENT, relation = relation)

    @Test fun validityIsPerAtomicFactAndLegacyFactsKeepThePreviousMapping() {
        val values = listOf(
            fact("喜欢甜水果", 1, "fruit").copy(topic = "饮食偏好", factId = "fruit", validity = null),
            fact("准备减肥", 2, "plan").copy(topic = "近期计划", factId = "plan", validity = null),
            fact("对花生过敏", 3, "allergy").copy(topic = "过敏", factId = "allergy", validity = null),
            fact("压力较大", 4, "current").copy(topic = "近况", factId = "current", validity = null),
        )
        val facts = org.json.JSONArray(values.map { it.json() }).put(JSONObject().put("topic", "兴趣")
            .put("text", "喜欢散步").put("quote", "喜欢散步").put("speaker", "对方").put("id", 5).put("time", 5_000))
        val restored = MemoryBook.read(JSONObject().put("facts", facts).toString())
        val ttl = restored.facts.values.associate { it.topic to MemoryFreshness.ttlDays(it) }
        assertEquals(180, ttl["饮食偏好"])
        assertEquals(30, ttl["近期计划"])
        assertNull(ttl["过敏"])
        assertEquals(60, ttl["近况"])
        assertEquals(180, ttl["兴趣"])
    }

    @Test fun stateUpdatesKeepHistoryAndOnlyExplicitContradictionsBecomePending() {
        val old = fact("住在杭州", 1).copy(versions = emptyList())
        val updated = fact("搬到成都", 2, relation = FactRelation.STATE_UPDATE)
        val book = MemoryBook(mutableMapOf(old.key to old))
        book.apply(listOf(MemoryChange(updated)), listOf(2), now = 9_000)
        val current = requireNotNull(book.facts[old.key])
        assertEquals("搬到成都", current.text)
        assertEquals("住在杭州", current.versions.first().text)
        assertEquals(1_000L, current.versions.first().time)
        assertEquals(9_000L, current.versions.last().confirmedAt)
        assertTrue(book.pending.isEmpty())

        val contradiction = fact("仍住在杭州", 3, relation = FactRelation.CONTRADICTION)
        book.apply(listOf(MemoryChange(contradiction)), listOf(3), now = 10_000)
        assertEquals("搬到成都", book.facts[old.key]?.text)
        assertEquals("仍住在杭州", book.pending[old.key]?.fact?.text)
        val reopened = MemoryBook.read(book.json())
        assertEquals(book.facts, reopened.facts)
        assertEquals(book.pending, reopened.pending)
    }

    @Test fun supplementsMergeAndEndedPlansRemainRecoverableAsHistory() {
        val old = fact("住在杭州", 1)
        val supplement = fact("住在杭州并在滨江通勤", 2, relation = FactRelation.SUPPLEMENT)
        val book = MemoryBook(mutableMapOf(old.key to old))
        book.apply(listOf(MemoryChange(supplement)), listOf(2), now = 9_000)
        assertEquals("住在杭州并在滨江通勤", book.facts[old.key]?.text)
        assertTrue(book.pending.isEmpty())

        val plan = fact("准备周末搬家", 3, "weekend").copy(topic = "周末计划", validity = FactValidity.PLAN)
        book.facts[plan.key] = plan
        val ended = plan.copy(text = "搬家已完成", messageId = 4, time = 4_000, relation = FactRelation.ENDED)
        book.apply(listOf(MemoryChange(ended)), listOf(4), now = 10_000)
        val archived = requireNotNull(book.facts[plan.key])
        assertEquals("准备周末搬家", archived.text)
        assertEquals(FactFreshness.ARCHIVED, MemoryFreshness.info(archived, 11_000).state)
        assertTrue(archived.versions.any { it.text == "准备周末搬家" })
    }

    @Test fun restoringAnOlderVersionAddsARecoveryVersionAndMakesItManual() {
        val old = fact("住在杭州", 1)
        val current = fact("搬到成都", 2, relation = FactRelation.STATE_UPDATE).copy(
            versions = listOf(old.version(1_500), fact("搬到成都", 2).version(2_500, FactRelation.STATE_UPDATE)))
        val book = MemoryBook(mutableMapOf(current.key to current))
        val restored = requireNotNull(book.restoreVersion(current, current.versions.first().id, 4_000))
        assertEquals("住在杭州", restored.text)
        assertTrue(restored.manual)
        assertEquals(FactRelation.RESTORED, restored.relation)
        assertEquals(3, restored.versions.size)
        assertEquals(4_000L, restored.versions.last().confirmedAt)
        assertEquals(restored, MemoryBook.read(book.json()).facts[current.key])
    }

    @Test fun legacyFactKeyAndJsonRemainReadableWithoutChangingItsTopicIdentity() {
        val legacy = JSONObject().put("topic", "居住地").put("text", "住在杭州").put("quote", "我住杭州")
            .put("speaker", "对方").put("id", 1).put("time", 1_000)
        val fact = MemoryFact.read(legacy)
        val migrated = MemoryBook.read(JSONObject().put("facts", org.json.JSONArray().put(legacy)).toString())
            .facts.values.single()
        assertEquals(fact.key, migrated.key)
        assertEquals("住在杭州", migrated.text)
        assertEquals(FactValidity.PLAN, MemoryFreshness.classify(migrated))
        assertEquals("legacy:${fact.key}", migrated.identity)
    }

    @Test fun semanticUpdateFromTheTidyProtocolReusesIdentityAndKeepsThePriorVersion() {
        val old = fact("住在杭州", 1, "home").copy(topic = "居住地", validity = FactValidity.CURRENT)
        val source = MemoryMessage(2, 2_000, "对方", "我现在搬到成都了")
        fun parse(relation: String, evidence: MemoryMessage = source, text: String = "现居成都") = ConversationBatchProtocol.parse(
            JSONObject().put("memory_changes_count", 1).put("memory_changes", JSONArray().put(JSONObject()
                .put("op", "keep").put("subject", "contact").put("topic", "居住地")
                .put("text", text).put("id", evidence.id).put("quote", evidence.text)
                .put("fact_id", old.identity).put("relation", relation).put("validity", "current"))).let {
                JSONObject().put("choices", JSONArray().put(JSONObject().put("finish_reason", "stop")
                    .put("message", JSONObject().put("content", it.toString())))).toString()
            }, listOf(evidence), emptySet(), listOf(old), LearningTrack.PROFILE)

        val update = parse("状态更新").changes.single().fact
        assertEquals(old.key, update.key)
        assertEquals(old.identity, update.identity)
        assertEquals(FactRelation.STATE_UPDATE, update.relation)
        val book = MemoryBook(mutableMapOf(old.key to old))
        book.apply(listOf(MemoryChange(update)), listOf(source.id), now = 5_000)
        assertEquals("住在杭州", book.facts.getValue(old.key).versions.first().text)

        val contradictionSource = MemoryMessage(3, 3_000, "对方", "我其实还住在杭州")
        val contradiction = parse("明确矛盾", contradictionSource, "仍住在杭州").changes.single().fact
        book.apply(listOf(MemoryChange(contradiction)), listOf(contradictionSource.id), now = 6_000)
        assertEquals("现居成都", book.facts.getValue(old.key).text)
        assertEquals("仍住在杭州", book.pending.getValue(old.key).fact.text)
    }

    @Test fun missingRelationKeepsTheOldFactOutOfTheExplicitConflictQueue() {
        val old = fact("住在杭州", 1, "home").copy(topic = "居住地")
        val source = MemoryMessage(2, 2_000, "对方", "我住成都了")
        val op = JSONObject().put("op", "keep").put("subject", "contact").put("topic", "居住地")
            .put("text", "现居成都").put("id", source.id).put("quote", source.text)
        assertNull(ProfileEvidence.normalize(op, listOf(source), listOf(old)))
        assertEquals(ProfileEvidence.UNCLASSIFIED_RELATION,
            ProfileEvidence.candidate(op, listOf(source), listOf(old)).reason)
        val book = MemoryBook(mutableMapOf(old.key to old))
        book.apply(listOf(MemoryChange(old.copy(text = "现居成都", messageId = 2, time = 2_000))), listOf(2))
        assertEquals("住在杭州", book.facts.getValue(old.key).text)
        assertTrue(book.pending.isEmpty())
    }
}
