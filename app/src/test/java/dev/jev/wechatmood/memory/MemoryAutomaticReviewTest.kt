package dev.jev.wechatmood.memory

import dev.jev.wechatmood.reply.ReplySettings
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MemoryAutomaticReviewTest {
    private val day = 24L * 60 * 60 * 1000
    private val now = 100L * day
    private val expired = MemoryFact("近期打算", "准备搬家", "我打算搬家", "对方", 1, now - 31 * day)
    private val config = ReplySettings.fromInput("https://example.org", "test", "chat")

    private fun modelReply(vararg reviews: JSONObject) = JSONObject().put("choices", JSONArray().put(
        JSONObject().put("finish_reason", "stop").put("message", JSONObject().put("content",
            JSONObject().put("memory_changes_count", 0).put("memory_changes", JSONArray())
                .put("fact_reviews", JSONArray(reviews.toList())).toString())))).toString()

    private fun review(decision: String, id: Long = 2) = JSONObject().put("fact_id", expired.key)
        .put("decision", decision).put("evidence_ids", JSONArray(listOf(id)))
        .put("reason", "本轮聊天明确提到搬家情况")

    private fun parse(decision: String, source: MemoryMessage = MemoryMessage(2, now, "对方", "我还在准备搬家")) =
        ConversationBatchProtocol.parse(modelReply(review(decision, source.id)), listOf(source), emptySet(),
            listOf(expired), track = LearningTrack.PROFILE, wholeWindow = true, expiredFacts = listOf(expired))

    @Test fun modelConfirmedReviewRenewsFromItsCitedSourceAndRoundTrips() {
        val source = MemoryMessage(2, now, "对方", "我还在准备搬家")
        val decision = parse("confirmed", source).factReviews.single()
        val book = MemoryBook(mutableMapOf(expired.key to expired))
        book.applyReviews(listOf(decision), now)
        val saved = MemoryBook.read(book.json()).facts.getValue(expired.key)
        assertEquals(FactFreshness.CONFIRMED, MemoryFreshness.info(saved, now).state)
        assertEquals(source.time, saved.time)
        assertEquals(source.id, saved.messageId)
        assertEquals(FactReviewOrigin.MODEL, saved.lastReview?.origin)
        assertEquals(source.id, saved.lastReview?.sources?.single()?.id)
        assertTrue(saved.lastReview?.batchId.orEmpty().isNotBlank())
        assertTrue(MemoryFreshness.info(saved, now + 31 * day).expired)
    }

    @Test fun staleAndArchivedAreTraceableAndNeverDeleteTheFact() {
        for ((decisionName, expected) in listOf("stale" to FactFreshness.STALE, "archived" to FactFreshness.ARCHIVED)) {
            val decision = parse(decisionName, MemoryMessage(2, now, "对方", "搬家计划已经结束")).factReviews.single()
            val book = MemoryBook(mutableMapOf(expired.key to expired))
            book.applyReviews(listOf(decision), now)
            val restored = MemoryBook.read(book.json()).facts.getValue(expired.key)
            assertEquals(expected, MemoryFreshness.info(restored, now).state)
            assertFalse(MemoryFreshness.usable(restored, now))
            assertEquals("本轮聊天明确提到搬家情况", restored.lastReview?.reason)
            assertEquals(2L, restored.lastReview?.sources?.single()?.id)
        }
    }

    @Test fun invalidOrUnsupportedEvidenceCannotChangeFreshness() {
        val newerId = parse("stale", MemoryMessage(2, now, "对方", "搬家计划结束")).factReviews.single()
        val book = MemoryBook(mutableMapOf(expired.key to expired))
        book.applyReviews(listOf(newerId.copy(expected = expired.copy(text = "已被用户改过"))), now)
        assertEquals(expired, book.facts[expired.key])
        assertTrue(parse("confirmed", MemoryMessage(2, now, "我", "还在准备搬家")).factReviews.isEmpty())
        assertTrue(parse("confirmed", MemoryMessage(2, now, "对方", "验证码 123456")).factReviews.isEmpty())
        assertTrue(parse("unknown").factReviews.isEmpty())
    }

    @Test fun reviewPromptAndModelCallRequireBothASelectedChatBatchAndReviewableFacts() {
        val sample = ContactSample(MemoryMessage(2, now, "对方", "我还在准备搬家"), false, null, null)
        val manual = ContactBatch(listOf(sample), emptyList(), manualSelection = true, compact = true)
        val withoutCandidates = ContactModelRequest.prepare(config, manual, listOf(expired), "",
            track = LearningTrack.PROFILE)
        assertFalse(withoutCandidates.payload.getJSONArray("messages").getJSONObject(1).toString().contains("expired_facts"))
        val withCandidate = ContactModelRequest.prepare(config, manual, listOf(expired), "",
            track = LearningTrack.PROFILE, expiredFacts = listOf(expired))
        assertTrue(withCandidate.payload.getJSONArray("messages").getJSONObject(1).getString("content")
            .contains("expired_facts"))
        assertEquals(0, TidyEstimate.of(listOf(TidySize.of(sample.sent, LearningTrack.PROFILE)),
            LearningTrack.PROFILE, 0).outputTokens)
        assertTrue(TidyEstimate.of(listOf(TidySize.of(sample.sent, LearningTrack.PROFILE)),
            LearningTrack.PROFILE, 1).outputTokens > 0)

        val row = JSONObject()
        MemoryStorage.storeBook(row, MemoryBook(mutableMapOf(expired.key to expired)))
        assertEquals(1, MemoryFreshness.reviewableCount(MemoryStorage.book(row).facts.values, now))
        assertFalse(ContactLearning.hasWork(LearningTrack.PROFILE, 1, row, ConversationQueue(), 1))
    }

    @Test fun legacyFactJsonWithoutReviewHistoryRemainsReadable() {
        val legacy = expired.json().apply { remove("reviews") }
        val restored = MemoryFact.read(legacy)
        assertEquals(emptyList<FactReview>(), restored.reviews)
        assertEquals(expired.key, restored.key)
    }
}
