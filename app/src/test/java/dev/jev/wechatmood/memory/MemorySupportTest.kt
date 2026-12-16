package dev.jev.wechatmood.memory

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MemorySupportTest {
    private val old = MemoryFact("居住地", "现居杭州", "我住杭州", "对方", 3, 3000, support = 3, supportIds = setOf(1, 2, 3))
    private val newer = MemoryFact("居住地", "现居成都", "我搬到成都了", "对方", 4, 4000)

    @Test fun unclassifiedChangeKeepsTheExistingConclusionWithoutCreatingAConflict() {
        val book = MemoryBook(mutableMapOf(old.key to old))
        assertTrue(book.apply(listOf(MemoryChange(newer)), listOf(4)).isEmpty())
        val reopened = MemoryBook.read(book.json())
        assertEquals(old, reopened.facts[old.key])
        assertTrue(reopened.pending.isEmpty())
    }

    @Test fun newerConclusionWithMultipleSourcesReplacesTheEstablishedConclusion() {
        val book = MemoryBook(mutableMapOf(old.key to old))
        val supported = newer.copy(support = 3, supportIds = setOf(4, 5, 6), relation = FactRelation.STATE_UPDATE)
        book.apply(listOf(MemoryChange(supported)), listOf(4, 5, 6))
        assertEquals(supported.text, book.facts[old.key]?.text)
        assertEquals(supported.supportIds, book.facts[old.key]?.supportIds)
        assertEquals(old.text, book.facts[old.key]?.versions?.first()?.text)
        assertTrue(book.pending.isEmpty())
        book.apply(listOf(MemoryChange(old.copy(support = 100))), emptyList())
        assertEquals(supported.text, book.facts[old.key]?.text)
    }

    @Test fun manualConclusionWinsRegardlessOfNewSupport() {
        val manual = old.copy(manual = true, support = 1)
        val book = MemoryBook(mutableMapOf(old.key to manual))
        book.apply(listOf(MemoryChange(newer.copy(support = 20))), listOf(4))
        assertEquals(manual, book.facts[old.key])
        assertTrue(book.pending.isEmpty())
    }

    @Test fun repeatedSourcesAreCountedOnceAcrossReplayAndNewEvidenceReinforcesTheConclusion() {
        val book = MemoryBook(mutableMapOf(old.key to old))
        val extra = newer.copy(text = old.text, support = 2, supportIds = setOf(3, 4))
        book.apply(listOf(MemoryChange(extra)), listOf(4))
        assertEquals(4, book.facts[old.key]?.support)
        assertEquals(old.quote, book.facts[old.key]?.quote)
        book.apply(listOf(MemoryChange(extra)), listOf(4), fromStart = true)
        assertEquals(4, book.facts[old.key]?.support)
        assertEquals(setOf(1L, 2L, 3L, 4L), MemoryBook.read(book.json()).facts[old.key]?.supportIds)
    }

    @Test fun onlyANewerIndependentSameConclusionRenewsTheSourceTime() {
        val book = MemoryBook(mutableMapOf(old.key to old))
        val newerSource = old.copy(messageId = 4, time = 4_000, quote = "我還是住杭州")
        book.apply(listOf(MemoryChange(newerSource)), listOf(4), now = 5_000, batchId = "batch-4")
        val renewed = requireNotNull(book.facts[old.key])
        assertEquals(4_000L, renewed.time)
        assertEquals(FactReviewOrigin.RULE, renewed.lastReview?.origin)
        assertEquals(old.messageId, renewed.messageId)
        assertEquals(old.quote, renewed.quote)
        assertEquals("batch-4", renewed.lastReview?.batchId)
        assertEquals(listOf(4L), renewed.lastReview?.sources?.map { it.id })

        // Reprocessing the same source never renews its own evidence a second time.
        val replayAt = 9_000L
        book.apply(listOf(MemoryChange(newerSource)), listOf(4), fromStart = true, now = replayAt, batchId = "replay")
        val replayed = requireNotNull(book.facts[old.key])
        assertEquals(4_000L, replayed.time)
        assertEquals(1, replayed.reviews.size)
        assertEquals("batch-4", replayed.lastReview?.batchId)
    }

    @Test fun legacyFactsDefaultToOneSupportAndRoundTripNewSupport() {
        val legacy = newer.json().apply { remove("support"); remove("supportIds") }
        assertEquals(1, MemoryFact.read(legacy).support)
        assertEquals(old, MemoryFact.read(old.json()))
    }

    @Test fun independentMessagesReinforceOnlyAnExplicitContradictionCandidate() {
        val book = MemoryBook(mutableMapOf(old.key to old))
        val contradiction = newer.copy(relation = FactRelation.CONTRADICTION)
        book.apply(listOf(MemoryChange(contradiction)), listOf(4))
        assertEquals(old, book.facts[old.key])
        book.apply(listOf(MemoryChange(contradiction.copy(messageId = 5, time = 5000))), listOf(5))
        assertEquals(old.text, book.facts[old.key]?.text)
        assertEquals(2, book.pending[old.key]?.fact?.support)
        assertEquals("现居成都", book.pending[old.key]?.fact?.text)
    }

    @Test fun invalidManualCorrectionPreservesPendingEvidence() {
        val book = MemoryBook(mutableMapOf(old.key to old))
        book.apply(listOf(MemoryChange(newer)), listOf(4))
        val original = book.json()
        assertThrows(IllegalArgumentException::class.java) { book.correct(listOf(FactEdit(old, "  "))) }
        assertEquals(original, book.json())
        assertTrue(book.correct(listOf(FactEdit(old, "以用户纠正为准"))))
        assertTrue(book.pending.isEmpty())
        assertTrue(requireNotNull(book.facts[old.key]).manual)
    }

    @Test fun supportCountsDistinctValidatedSourceIdsAndRejectsForgedOrForeignSources() {
        val messages = (1L..3).map { MemoryMessage(it, it * 1000, "对方", "我现在住杭州$it") }
        val op = JSONObject().put("op", "keep").put("subject", "contact").put("topic", old.topic)
            .put("text", old.text).put("id", 3).put("quote", messages.last().text)
            .put("support", 1000).put("support_ids", JSONArray(listOf(1, 2, 2, 3)))
        val turn = MemoryTurn(emptyList(), messages, batch = true)
        turn.capture(JSONArray().put(op))
        assertEquals(3, turn.changes.single().fact.support)
        op.put("support_ids", JSONArray(listOf(1, 99)))
        turn.capture(JSONArray().put(op))
        assertTrue(turn.changes.isEmpty())
        op.put("support_ids", JSONArray(listOf(1, 3)))
        val foreign = MemoryTurn(emptyList(), listOf(messages.first().copy(speaker = "我")) + messages.drop(1), batch = true)
        foreign.capture(JSONArray().put(op))
        assertTrue(foreign.changes.isEmpty())
        op.remove("support_ids")
        turn.capture(JSONArray().put(op))
        assertEquals(1, turn.changes.single().fact.support)
    }

    @Test fun evidenceHistoryIsBoundedAndUserPrioritySurvivesAutomaticUpdates() {
        val evidence = (1L..40L).map { id -> FactEvidenceSource(id, id * 1000, "对方", "来源$id") }
        val original = old.copy(important = true, longTerm = false, evidenceSources = evidence.take(20))
        val offered = newer.copy(text = old.text, support = 2, supportIds = setOf(4, 5), important = false, longTerm = true,
            evidenceSources = evidence.drop(20))
        val book = MemoryBook(mutableMapOf(original.key to original))

        book.apply(listOf(MemoryChange(offered)), listOf(4, 5), now = 10_000)

        val saved = requireNotNull(book.facts[original.key])
        assertTrue(saved.important)
        assertEquals(false, saved.longTerm)
        assertEquals(FactEvidence.LIMIT, saved.evidenceSources.size)
        assertEquals(1L, saved.evidenceSources.first().id)
        assertEquals(40L, saved.evidenceSources.last().id)
        assertEquals(saved, MemoryBook.read(book.json()).facts[saved.key])
    }
}
