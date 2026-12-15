package dev.jev.wechatmood.memory

import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject

class ProfileFactReviewTest {
    private fun candidate() = UnconfirmedProfileFact("candidate-key", "居住地", "现居杭州", setOf(10586560L),
        ProfileEvidence.INVALID_EVIDENCE)

    @Test fun confirmWritesManualFactAndRemovesCandidate() {
        val row = JSONObject().put("account", "test")
        val pending = candidate()
        ProfileEvidenceReview.record(row, listOf(pending))
        val source = ProfileSource(10586560L, "对方", 1234L, "我现在住杭州", complete = true)
        val fact = requireNotNull(ProfileFactReview.resolve(row, pending, true, listOf(source)))

        assertTrue(fact.manual)
        assertEquals(1, fact.support)
        assertEquals(10586560L, fact.messageId)
        assertEquals("我现在住杭州", fact.quote)
        assertEquals(fact, MemoryStorage.book(row).facts[fact.key])
        assertTrue(ProfileFactReview.candidates(row).isEmpty())
        assertEquals("confirmed", row.getJSONObject(ProfileFactReview.DECISIONS).getString(pending.key))
    }

    @Test fun ignorePersistsDecisionWithoutAddingFact() {
        val row = JSONObject().put("account", "test")
        val pending = candidate()
        ProfileEvidenceReview.record(row, listOf(pending))
        assertNull(ProfileFactReview.resolve(row, pending, false))

        assertTrue(MemoryStorage.book(row).facts.isEmpty())
        assertTrue(ProfileFactReview.candidates(row).isEmpty())
        assertEquals("ignored", row.getJSONObject(ProfileFactReview.DECISIONS).getString(pending.key))
    }

    @Test fun evidenceKeepsInvalidReasonAndShowsSavedQuoteWhenOriginalIsMissing() {
        val row = JSONObject().put("account", "test")
        val pending = candidate()
        ProfileEvidenceReview.record(row, listOf(pending))
        val evidence = ProfileFactReview.evidence(row, candidate = pending)

        assertEquals(ProfileEvidence.INVALID_EVIDENCE, evidence.reason)
        assertEquals(10586560L, evidence.sources.single().id)
        assertNull(evidence.sources.single().text)
    }
}
