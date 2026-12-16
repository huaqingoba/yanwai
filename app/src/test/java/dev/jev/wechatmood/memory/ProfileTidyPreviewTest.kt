package dev.jev.wechatmood.memory

import dev.jev.wechatmood.reply.ReplySettings
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ProfileTidyPreviewTest {
    private val track = LearningTrack.PROFILE
    private val config = ReplySettings.fromInput("https://example.org", "test", "chat")
    private fun sample(id: Long) = ContactSample(MemoryMessage(id, id * 1000, "对方", "我住在城市$id"),
        false, null, null, "text", id * 1000)
    private fun fact(id: Long, topic: String = "城市$id") = MemoryFact(topic, "现居城市$id", "我住在城市$id", "对方", id, id * 1000)

    private fun document(ids: List<Long> = listOf(11L)) = JSONObject().apply {
        val previous = fact(10)
        MemoryStorage.storeBook(this, MemoryBook(mutableMapOf(previous.key to previous),
            processed = ProcessedMessages().apply { record(listOf(10L)) }))
        put(track.queueField, ConversationQueue().append(ids.max(), ids.map(::sample)).flush(0).json())
        put(track.captureField, 1L)
    }

    private fun finish(row: JSONObject, changes: List<MemoryChange>, history: List<ContactSample> = emptyList()) {
        val working = ProfileTidyPreview.working(row)
        val queue = ConversationQueue.read(working.optJSONObject(track.queueField))
        val work = if (history.isEmpty()) ManualTidy.read(queue, working, track) else ManualTidy(queue, history)
        val request = ContactModelRequest.prepare(config, work.batch(20, track), MemoryStorage.book(working).facts.values.toList(), "", track = track)
        val rest = work.finishProfile(working, request, BatchInsights(changes, ""), 100_000, false)
        working.put(track.queueField, rest.queue.json())
        if (ProfileTidyPreview.isWorking(working)) ProfileTidyPreview.saveWorking(row, working)
    }

    @Test fun unconfirmedResultDoesNotPublishFactsReceiptsOrWatermark() {
        val row = document()
        val original = MemoryStorage.book(row).json()
        val queue = row.getJSONObject(track.queueField).toString()
        ProfileTidyPreview.begin(row, enabled = true)
        finish(row, listOf(MemoryChange(fact(11))))
        ProfileTidyPreview.finish(row)
        assertEquals(original, MemoryStorage.book(row).json())
        assertEquals(queue, row.getJSONObject(track.queueField).toString())
        assertEquals(10L, row.getLong("processedUpTo"))
        assertEquals(setOf(10L), MemoryStorage.processed(row, track).through(100))
        assertEquals(setOf(10L, 11L), MemoryStorage.processed(ProfileTidyPreview.working(row), track).through(100))
        val preview = requireNotNull(ProfileTidyPreview.result(row))
        assertEquals("新增 1 条 / 更新 0 条 / 删除 0 条", preview.summary)
        assertNull(preview.entries.single().before)
        assertEquals("城市11", preview.entries.single().topic)
    }

    @Test fun discardLeavesWatermarkCheckpointAndSourcesAvailableForRerun() {
        val row = document(listOf(11L, 12L))
        val checkpoint = BatchCheckpoint(10, 1000, 1, 3, 1)
        row.put(track.checkpointField, checkpoint.json())
        ProfileTidyPreview.begin(row, enabled = true)
        finish(row, listOf(MemoryChange(fact(11)), MemoryChange(fact(12))))
        ProfileTidyPreview.finish(row)
        ProfileTidyPreview.discard(row, requireNotNull(ProfileTidyPreview.result(row)).id)
        assertFalse(ProfileTidyPreview.exists(row))
        assertEquals(10L, row.getLong("processedUpTo"))
        assertEquals(checkpoint, FullTidy.checkpoint(row, track))
        assertEquals(setOf(10L), MemoryStorage.processed(row, track).through(100))
        val queued = ConversationQueue.read(row.getJSONObject(track.queueField))
        assertEquals(listOf(11L, 12L), queued.pending.map { it.sent.id })
        assertTrue(queued.receipts.isEmpty())
        val retry = ManualTidy.read(queued, row, track).retry(emptyList())
        assertEquals(setOf(11L, 12L), retry.batch(20, track).messages().map { it.id }.toSet())
        assertFalse(ContactLearning.hasWork(track, 1, row, queued, 10))
    }

    @Test fun previewDisabledUsesTheExistingDirectWritePath() {
        val row = document()
        ProfileTidyPreview.begin(row, enabled = false)
        finish(row, listOf(MemoryChange(fact(11))))
        assertFalse(ProfileTidyPreview.exists(row))
        assertEquals(11L, row.getLong("processedUpTo"))
        assertEquals(setOf(10L, 11L), MemoryStorage.book(row).facts.values.map { it.messageId }.toSet())
        assertEquals(setOf(11L), ConversationQueue.read(row.getJSONObject(track.queueField)).receipts.keys)
    }

    @Test fun confirmPublishesDiffAndPreservesConcurrentCaptureStyleAndAlias() {
        val row = document()
        ProfileTidyPreview.begin(row, enabled = true)
        finish(row, listOf(MemoryChange(fact(11))))
        ProfileTidyPreview.finish(row)
        row.put("ownStyle", "刚刚手动修改的口吻").put("alias", "新称呼")
        val captured = ConversationQueue.read(row.getJSONObject(track.queueField)).append(12, listOf(sample(12)))
        row.put(track.queueField, captured.json())
        val reopened = JSONObject(row.toString())
        val preview = requireNotNull(ProfileTidyPreview.result(reopened))
        ProfileTidyPreview.confirm(reopened, preview.id, emptySet())
        assertEquals(11L, reopened.getLong("processedUpTo"))
        assertEquals("新称呼", reopened.getString("alias"))
        assertEquals("刚刚手动修改的口吻", reopened.getString("ownStyle"))
        val queued = ConversationQueue.read(reopened.getJSONObject(track.queueField))
        assertEquals(listOf(12L), queued.pending.map { it.sent.id })
        assertEquals(setOf(11L), queued.receipts.keys)
        assertEquals(12L, queued.cursor)
        assertFalse(ProfileTidyPreview.exists(reopened))
    }

    @Test fun multiBatchRunPreviewsAllChangesWithoutAdvancingTheCommittedCheckpoint() {
        val row = document(listOf(11L, 12L))
        val plan = FullTidy.start(row, track, listOf(TidyWindow.of(listOf(11L)), TidyWindow.of(listOf(12L))),
            emptySet(), false, 0, 0, 100)
        val first = requireNotNull(plan.selection(ConversationQueue.read(row.getJSONObject(track.queueField)), emptyList()))
        first.saveHistory(row, track)
        row.put(track.queueField, first.queue.json())
        ProfileTidyPreview.begin(row, enabled = true)
        finish(row, listOf(MemoryChange(fact(11))))
        val next = ProfileTidyPreview.working(row)
        assertEquals(11L, FullTidy.checkpoint(next, track)?.lastBatchUpTo)
        assertNull(FullTidy.checkpoint(row, track))
        assertEquals(10L, row.getLong("processedUpTo"))
        val second = requireNotNull(FullTidy.read(next, track)?.selection(
            ConversationQueue.read(next.getJSONObject(track.queueField)), emptyList()))
        second.saveHistory(next, track)
        next.put(track.queueField, second.queue.json())
        ProfileTidyPreview.saveWorking(row, next)
        finish(row, listOf(MemoryChange(fact(12))))
        ProfileTidyPreview.finish(row)
        val preview = requireNotNull(ProfileTidyPreview.result(row))
        assertEquals(2, preview.added)
        assertEquals(10L, row.getLong("processedUpTo"))
        assertFalse(ContactLearning.hasWork(track, 1, row, ConversationQueue.read(row.getJSONObject(track.queueField)), 10))
        ProfileTidyPreview.confirm(row, preview.id, emptySet())
        assertEquals(12L, row.getLong("processedUpTo"))
        assertNull(FullTidy.read(row, track))
        assertEquals(TidyPhase.SUCCEEDED, TidyProgress.read(row, track)?.phase)
        assertEquals(2, TidyProgress.read(row, track)?.added)
    }

    @Test fun diffIncludesUpdatesDeletionsAndFlaggedContradictions() {
        val row = document()
        val old = fact(10).copy(support = 3)
        val removed = fact(8, "旧计划")
        val updated = fact(9, "工作")
        MemoryStorage.storeBook(row, MemoryBook(mutableMapOf(old.key to old, removed.key to removed, updated.key to updated)))
        ProfileTidyPreview.begin(row, enabled = true)
        finish(row, listOf(MemoryChange(fact(11, old.topic).copy(relation = FactRelation.CONTRADICTION)),
            MemoryChange(removed.copy(messageId = 11, time = 11_000, relation = FactRelation.ENDED), true),
            MemoryChange(updated.copy(text = "已经入职", messageId = 11, time = 11_000, relation = FactRelation.STATE_UPDATE))))
        ProfileTidyPreview.finish(row)
        val preview = requireNotNull(ProfileTidyPreview.result(row))
        assertEquals("新增 0 条 / 更新 2 条 / 删除 0 条", preview.summary)
        val pending = preview.entries.single { it.pending }
        assertEquals(old, pending.before)
        assertEquals("现居城市11", pending.after?.text)
        val reopened = JSONObject(row.toString())
        ProfileTidyPreview.confirm(row, preview.id, emptySet())
        assertEquals(old, MemoryStorage.book(row).facts[old.key])
        assertEquals(FactFreshness.ARCHIVED, MemoryFreshness.info(MemoryStorage.book(row).facts.getValue(removed.key), 200_000).state)
        ProfileTidyPreview.confirm(reopened, preview.id, setOf(old.key))
        assertEquals("现居城市11", MemoryStorage.book(reopened).facts[old.key]?.text)
        assertTrue(requireNotNull(MemoryStorage.book(reopened).facts[old.key]).manual)
    }

    @Test fun interruptedDraftKeepsCompletedResultsReviewableAndPausesUnfinishedPaidWork() {
        val row = document(listOf(11L, 12L))
        TidyProgress.start(row, track, 2, 2)
        ProfileTidyPreview.begin(row, enabled = true)
        val working = ProfileTidyPreview.working(row)
        val queue = ConversationQueue.read(working.getJSONObject(track.queueField))
        val work = ManualTidy(queue, emptyList())
        val batch = work.batch(20).copy(samples = work.batch(20).samples.take(1))
        val request = ContactModelRequest.prepare(config, batch, emptyList(), "", track = track)
        val rest = work.finishProfile(working, request, BatchInsights(listOf(MemoryChange(fact(11))), ""), 100_000, false)
        working.put(track.queueField, rest.queue.started().json())
        ProfileTidyPreview.saveWorking(row, working)
        val reopened = JSONObject(row.toString())
        ProfileTidyPreview.finish(reopened, interrupted = true)
        val preview = requireNotNull(ProfileTidyPreview.result(reopened))
        assertEquals(1, preview.added)
        assertTrue(preview.notice.contains("已中断"))
        assertEquals(10L, reopened.getLong("processedUpTo"))
        ProfileTidyPreview.confirm(reopened, preview.id, emptySet())
        val remaining = ConversationQueue.read(reopened.getJSONObject(track.queueField))
        assertEquals(11L, reopened.getLong("processedUpTo"))
        assertEquals(listOf(12L), remaining.pending.map { it.sent.id })
        assertTrue(remaining.paused)
        assertFalse(ContactLearning.hasWork(track, 1, reopened, remaining, 0))
    }

    @Test fun staleCancelCannotDiscardANewerRunOrAnAwaitingPreview() {
        val row = document()
        val current = TidyProgress.start(row, track, 1, 1)
        ProfileTidyPreview.begin(row, enabled = true)
        val original = row.toString()
        assertFalse(ProfileTidyPreview.cancel(row, "an-older-run"))
        assertEquals(original, row.toString())
        val running = JSONObject(row.toString())
        assertTrue(ProfileTidyPreview.cancel(running, current.runId))
        assertFalse(ProfileTidyPreview.exists(running))
        assertEquals(10L, running.getLong("processedUpTo"))
        ProfileTidyPreview.finish(row)
        assertFalse(ProfileTidyPreview.cancel(row, current.runId))
        assertTrue(ProfileTidyPreview.exists(row))
    }

    @Test fun concurrentManualCorrectionAndStalePreviewCannotBeOverwritten() {
        val row = document()
        ProfileTidyPreview.begin(row, enabled = true)
        finish(row, listOf(MemoryChange(fact(11))))
        ProfileTidyPreview.finish(row)
        val preview = requireNotNull(ProfileTidyPreview.result(row))
        val book = MemoryStorage.book(row)
        val existing = book.facts.values.single()
        assertTrue(book.correct(listOf(FactEdit(existing, "用户刚刚纠正的档案"))))
        MemoryStorage.storeBook(row, book)
        assertTrue(runCatching { ProfileTidyPreview.confirm(row, preview.id, emptySet()) }.isFailure)
        assertEquals("用户刚刚纠正的档案", MemoryStorage.book(row).facts.values.single().text)
        assertEquals(10L, row.getLong("processedUpTo"))
        ProfileTidyPreview.discard(row, preview.id)
        assertTrue(runCatching { ProfileTidyPreview.confirm(row, preview.id, emptySet()) }.isFailure)
    }

    @Test fun compositeFactIsArchivedOnlyWhenTheCompleteSplitPreviewIsConfirmed() {
        val row = document()
        val original = MemoryStorage.book(row).facts.values.single()
            .copy(factId = "legacy-composite", text = "喜欢甜水果，近期在减肥")
        MemoryStorage.storeBook(row, MemoryBook(mutableMapOf(original.key to original)))
        ProfileTidyPreview.begin(row, enabled = true)
        val draft = ProfileTidyPreview.working(row)
        val first = fact(11, "水果偏好").copy(text = "喜欢甜水果", factId = "fruit-preference",
            validity = FactValidity.PREFERENCE, splitFrom = original.identity, splitCount = 2)
        val second = fact(11, "近期计划").copy(text = "近期在减肥", factId = "weight-plan",
            validity = FactValidity.PLAN, splitFrom = original.identity, splitCount = 2)
        val staged = MemoryBook(mutableMapOf(original.key to original, first.key to first, second.key to second),
            processed = MemoryStorage.book(draft).processed,
            splits = mutableMapOf(original.key to setOf(first.key, second.key)))
        MemoryStorage.storeBook(draft, staged)
        ProfileTidyPreview.saveWorking(row, draft)
        ProfileTidyPreview.finish(row)
        val preview = requireNotNull(ProfileTidyPreview.result(row))
        assertTrue(preview.entries.any { it.splitTargets.size == 2 })
        assertEquals("喜欢甜水果，近期在减肥", MemoryStorage.book(row).facts.getValue(original.key).text)
        ProfileTidyPreview.confirm(row, preview.id, emptySet())
        val published = MemoryStorage.book(row)
        assertEquals("喜欢甜水果，近期在减肥", published.facts.getValue(original.key).text)
        assertEquals(FactFreshness.ARCHIVED, MemoryFreshness.info(published.facts.getValue(original.key), 200_000).state)
        assertEquals(FactValidity.PREFERENCE, published.facts.getValue(first.key).validity)
        assertEquals(FactValidity.PLAN, published.facts.getValue(second.key).validity)
    }
}
