package dev.jev.wechatmood.memory

import dev.jev.wechatmood.reply.ReplySettings
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ProfileEvidenceTest {
    private val track = LearningTrack.PROFILE
    private val config = ReplySettings.fromInput("https://example.org", "test", "chat")
    private fun msg(id: Long, speaker: String = "对方") = MemoryMessage(id, id * 1000, speaker, "我现在住杭州$id")
    private fun op(id: Long) = JSONObject().put("op", "keep").put("subject", "contact").put("topic", "居住地$id")
        .put("text", "现居杭州$id").put("id", id).put("quote", msg(id).text)
    private fun ref(id: Long, speaker: String = "对方", quote: String = msg(id).text) =
        JSONObject().put("id", id).put("speaker", speaker).put("quote", quote)
    private fun parse(messages: List<MemoryMessage>, vararg ops: JSONObject): BatchInsights {
        val content = JSONObject().put("memory_changes_count", ops.size).put("memory_changes", JSONArray(ops.toList()))
        val body = JSONObject().put("choices", JSONArray().put(JSONObject().put("finish_reason", "stop")
            .put("message", JSONObject().put("content", content.toString())))).toString()
        return ConversationBatchProtocol.parse(body, messages, emptySet(), emptyList(), track)
    }

    @Test fun invalidEvidenceIsRemovedWhileAtLeastOneVerifiedReferenceAcceptsTheFact() {
        val candidate = op(999).put("evidence", JSONArray().put(ref(1)).put(ref(2, "我"))
            .put(ref(3, quote = "原文没有这句话")).put(ref(999)))
            .put("support_ids", JSONArray(listOf(1, 404, 2.5)))
        val result = parse(listOf(msg(1), msg(2), msg(3)), candidate)
        assertNull(result.unfinished)
        assertTrue(result.skipped.isEmpty())
        val fact = result.changes.single().fact
        assertEquals(1L, fact.messageId)
        assertEquals(msg(1).text, fact.quote)
        assertEquals(setOf(1L), fact.supportIds)
        assertEquals(1, fact.support)
    }

    @Test fun invalidLegacySupportIdsAreDroppedWithoutRejectingTheValidPrimaryEvidence() {
        val candidate = op(1).put("support_ids", JSONArray(listOf(1, 2, 3, 999, "bad")))
        val result = parse(listOf(msg(1), msg(2), msg(3, "我")), candidate)
        assertNull(result.unfinished)
        assertEquals(setOf(1L, 2L), result.changes.single().fact.supportIds)
    }

    @Test fun validSupportIdGroundsFactAfterInvalidPrimaryReferenceIsRemoved() {
        val result = parse(listOf(msg(1)), op(999).put("support_ids", JSONArray(listOf(404, 1))))
        assertNull(result.unfinished)
        assertTrue(result.skipped.isEmpty())
        assertEquals(1L, result.changes.single().fact.messageId)
        assertEquals(msg(1).text, result.changes.single().fact.quote)
        assertEquals(setOf(1L), result.changes.single().fact.supportIds)
    }

    @Test fun allInvalidEvidenceSkipsOnlyThatFactAndKeepsValidSiblings() {
        val result = parse(listOf(msg(1), msg(2)), op(1), op(999).put("evidence", JSONArray().put(ref(2, "我"))))
        assertNull(result.unfinished)
        assertEquals(listOf(1L), result.changes.map { it.fact.messageId })
        assertEquals(1, result.skipped.size)
        assertEquals(ProfileEvidence.INVALID_EVIDENCE, result.skipped.single().reason)
        assertEquals(setOf(1L, 2L), result.completed(listOf(msg(1), msg(2))))
    }

    @Test fun nonexistentQuoteAndInvalidAgreementAreSkippedWithoutInventingEvidence() {
        val shared = op(2).put("subject", "shared").put("proposal_id", 999).put("proposal_quote", "周五见？")
        val result = parse(listOf(msg(1), msg(2)), op(1).put("quote", "编造的原话"), shared)
        assertNull(result.unfinished)
        assertTrue(result.changes.isEmpty())
        assertEquals(2, result.skipped.size)
    }

    @Test fun lastSingleMessageCompletesFifteenBatchesAndPersistsSkippedCandidateWithoutReprocessing() {
        val row = JSONObject()
        MemoryStorage.applyProfileBatch(row, emptyList(), (1L..299L).toList(), 400_000, false)
        TidyProgress("run", totalBatches = 15, totalMessages = 300, completedBatches = 14,
            processedMessages = 299).save(row, track)
        FullTidy(listOf(TidyWindow.of(listOf(300L))), 299, emptySet(), "run", selectedIds = setOf(300L),
            recentBatches = 14).save(row, track)
        val sample = ContactSample(msg(300), false, null, null, "text", 400_000)
        val work = ManualTidy(ConversationQueue().append(300, listOf(sample)).flush(0), emptyList())
        val batch = work.batch(20, track)
        val request = ContactModelRequest.prepare(config, batch, emptyList(), "", track = track)
        val insights = parse(request.messages, op(999))
        val rest = work.finishProfile(row, request, insights, 400_000, false, continueUnfinished = true)
        assertEquals(0, rest.count)
        assertFalse(rest.canRetry)
        assertNull(FullTidy.read(row, track))
        val reopened = JSONObject(row.toString())
        val progress = requireNotNull(TidyProgress.read(reopened, track))
        assertEquals(TidyPhase.SUCCEEDED, progress.phase)
        assertEquals(15, progress.completedBatches)
        assertEquals(300, progress.processedMessages)
        assertEquals(1, progress.skippedFacts)
        assertTrue(progress.message(track).contains("已完成 15/15 批，跳过 1 条（证据引用无效）"))
        assertFalse(progress.message(track).contains("失败"))
        assertEquals(300L, MemoryStorage.processed(reopened, track).processedUpTo)
        assertTrue(300L in rest.queue.receipts)
        val waiting = ProfileEvidenceReview.read(reopened).single()
        assertEquals(setOf(300L), waiting.sourceIds)
        assertTrue(MemoryStorage.book(reopened).facts.isEmpty())
        assertTrue(FullTidy.notice(reopened, track).contains("待确认"))
        assertTrue(ProfileEvidenceReview.record(reopened, insights.skipped).isEmpty())
        assertEquals(1, ProfileEvidenceReview.read(reopened).size)
    }

    @Test fun pendingCandidatesAndReceiptsSurvivePreviewConfirmationTogether() {
        val row = JSONObject()
        ProfileTidyPreview.begin(row, true)
        val working = ProfileTidyPreview.working(row)
        val skipped = parse(listOf(msg(1)), op(999)).skipped
        TidyProgress.start(working, track, 1, 1)
        ProfileEvidenceReview.record(working, skipped)
        TidyProgress.addSkipped(working, track, skipped)
        MemoryStorage.applyProfileBatch(working, emptyList(), listOf(1), 100_000, false)
        TidyProgress.batchFinished(working, track, 1, 0)
        ProfileTidyPreview.saveWorking(row, working)
        ProfileTidyPreview.finish(row)
        val reopened = JSONObject(row.toString())
        assertTrue(ProfileEvidenceReview.read(reopened).isEmpty())
        val preview = requireNotNull(ProfileTidyPreview.result(reopened))
        assertTrue(preview.notice.contains("已完成 1/1 批，跳过 1 条（证据引用无效）"))
        ProfileTidyPreview.confirm(reopened, preview.id, emptySet())
        assertEquals(skipped, ProfileEvidenceReview.read(reopened))
        assertTrue(1L in MemoryStorage.processed(reopened, track))
    }
}
