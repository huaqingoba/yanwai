package dev.jev.wechatmood.memory

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ProfileTidyPreviewRebaseTest {
    private val track = LearningTrack.PROFILE
    private val tidyIds = (11L..14L).toList()
    private fun fact(id: Long) = MemoryFact("合成主题$id", "合成事实$id", "合成依据$id", "对方", id, id * 1000)
    private fun sample(id: Long) = ContactSample(MemoryMessage(id, id * 1000, "对方", "合成消息$id"),
        false, null, null, "text", id * 1000)
    private fun candidate(key: String = "synthetic-review", topic: String = "合成主题10") =
        UnconfirmedProfileFact(key, topic, "用户审阅的合成结论", setOf(20L), speaker = "对方")

    private fun document(candidates: List<UnconfirmedProfileFact> = emptyList()) = JSONObject().apply {
        put("account", "synthetic-account").put("talker", "synthetic_contact_p143")
        val old = fact(10)
        MemoryStorage.storeBook(this, MemoryBook(linkedMapOf(old.key to old),
            processed = ProcessedMessages().apply { record(listOf(10L)) }))
        put(track.queueField, ConversationQueue().append(14, tidyIds.map(::sample)).flush(0).json())
        ProfileEvidenceReview.record(this, candidates)
    }

    private fun stage(row: JSONObject) {
        val work = ProfileTidyPreview.working(row)
        MemoryStorage.applyProfileBatch(work, tidyIds.map { MemoryChange(fact(it)) }, tidyIds, 100_000, false)
        val queue = ConversationQueue.read(work.getJSONObject(track.queueField))
        work.put(track.queueField, queue.finished(queue.batch(20)).json())
        ProfileTidyPreview.saveWorking(row, work)
    }

    private fun ready(row: JSONObject): String {
        ProfileTidyPreview.begin(row, true)
        stage(row)
        ProfileTidyPreview.finish(row)
        return requireNotNull(ProfileTidyPreview.result(row)).id
    }

    @Test fun reviewAfterReadySurvivesStorageNormalizationAndConfirmsFourTidyFacts() {
        val candidate = candidate()
        val row = document(listOf(candidate))
        val id = ready(row)
        // The backend binds legacy private facts after the preview captured its book string.
        MemoryStorage.normalizeRow(row, 1)
        val reviewed = requireNotNull(ProfileFactReview.resolve(row, candidate, true))
        assertTrue(reviewed.manual)
        assertEquals(4, requireNotNull(ProfileTidyPreview.result(row)).added)

        ProfileTidyPreview.confirm(row, id, emptySet())
        val saved = MemoryStorage.book(row)
        assertEquals(reviewed, saved.facts[reviewed.key])
        assertTrue(tidyIds.all { fact(it).key in saved.facts })
        assertTrue(ProfileFactReview.candidates(row).isEmpty())
        assertTrue(saved.pending.isEmpty())
        assertEquals("confirmed", row.getJSONObject(ProfileFactReview.DECISIONS).getString(candidate.key))
    }

    @Test fun batchReviewBeforeReadyMirrorsFactsAndDecisionsIntoTheRunningWorkspace() {
        val candidates = listOf(candidate(), candidate("synthetic-second", "合成审阅新主题"))
        val row = document(candidates)
        ProfileTidyPreview.begin(row, true)
        stage(row)
        val batch = ProfileFactReview.confirmAll("local", row, emptyList(), candidates.map(ProfileFactReview::Confirmation))
        val reviewed = batch.rows.getValue("local")
        assertEquals(candidates.map { it.key }, batch.confirmed)
        assertTrue(batch.failures.isEmpty())
        assertFalse(ProfileTidyPreview.ready(reviewed))
        assertTrue(ProfileEvidenceReview.read(ProfileTidyPreview.working(reviewed)).isEmpty())
        assertEquals(2, MemoryStorage.book(ProfileTidyPreview.working(reviewed)).facts.values.count { it.manual })
        // Later worker saves must continue from the workspace containing the review.
        stage(reviewed)
        ProfileTidyPreview.finish(reviewed)
        val preview = requireNotNull(ProfileTidyPreview.result(reviewed))
        assertEquals(4, preview.added)
        val base = reviewed.getJSONObject(ProfileTidyPreview.FIELD).getJSONObject("base")
        val guardDiffs = listOf("book", "processedUpTo", "seenRecent", "olderProcessedIds", "processedCountLowerBound")
            .filter { name -> if (name == "book") base.optString(name) != reviewed.optString(name) else
                base.opt(name)?.toString() != reviewed.opt(name)?.toString() }
        assertTrue("unexpected guard differences: $guardDiffs; review mismatch=${ProfileTidyPreview.reviewMismatch(reviewed)}", runCatching {
            ProfileTidyPreview.confirm(reviewed, preview.id, emptySet())
        }.isSuccess)
        assertEquals(6, MemoryStorage.book(reviewed).facts.size)
        assertEquals(2, MemoryStorage.book(reviewed).facts.values.count { it.manual })
        assertTrue(ProfileFactReview.candidates(reviewed).isEmpty())
        assertEquals(2, reviewed.getJSONObject(ProfileFactReview.DECISIONS).length())
    }

    @Test fun ignoreBeforeReadyCannotResurrectTheCandidateOnConfirmOrDiscard() {
        for (confirm in listOf(true, false)) {
            val candidate = candidate()
            val row = document(listOf(candidate))
            ProfileTidyPreview.begin(row, true)
            stage(row)
            ProfileFactReview.resolve(row, candidate, false)
            ProfileTidyPreview.finish(row)
            val id = requireNotNull(ProfileTidyPreview.result(row)).id
            assertTrue(ProfileFactReview.candidates(row).isEmpty())
            if (confirm) ProfileTidyPreview.confirm(row, id, emptySet()) else ProfileTidyPreview.discard(row, id)
            assertTrue(ProfileEvidenceReview.read(row).isEmpty())
            assertEquals("ignored", row.getJSONObject(ProfileFactReview.DECISIONS).getString(candidate.key))
        }
    }

    @Test fun newQueueEntriesReceiptsAndProcessedStateSurviveConfirmation() {
        val row = document()
        val id = ready(row)
        val current = MemoryStorage.book(row)
        current.processed.record(listOf(99L))
        MemoryStorage.storeBook(row, current)
        row.put("olderProcessedIds", ProcessedMessages.encodeIds(setOf(7L, 8L)))
        row.put("processedCountLowerBound", true)
        val captured = ConversationQueue.read(row.getJSONObject(track.queueField)).append(100, listOf(sample(100)))
        row.put(track.queueField, captured.copy(receipts = captured.receipts + (98L to 0L)).json())
        val newCandidate = candidate("synthetic-late-review", "合成新候选")
        ProfileEvidenceReview.record(row, listOf(newCandidate))
        row.put("updated", 200_000L)

        ProfileTidyPreview.confirm(row, id, emptySet())
        val saved = MemoryStorage.book(row)
        assertEquals(setOf(7L, 8L, 10L, 11L, 12L, 13L, 14L, 99L), saved.processed.through(Long.MAX_VALUE))
        assertEquals(99L, saved.processed.processedUpTo)
        assertTrue(saved.processed.lowerBound)
        val queue = ConversationQueue.read(row.getJSONObject(track.queueField))
        assertEquals(listOf(100L), queue.pending.map { it.sent.id })
        assertEquals(100L, queue.cursor)
        assertEquals((tidyIds + 98L).toSet(), queue.receipts.keys)
        assertEquals(listOf(newCandidate), ProfileFactReview.candidates(row))
        assertEquals(200_000L, row.getLong("updated"))
        assertEquals(5, saved.facts.size)
    }

    @Test fun processedUnionRetainsIdsEvictedFromEitherRecentCache() {
        val row = document()
        val id = ready(row)
        val current = MemoryStorage.book(row)
        current.processed.record((100L..2300L).toList())
        MemoryStorage.storeBook(row, current)
        ProfileTidyPreview.confirm(row, id, emptySet())
        val processed = MemoryStorage.processed(row, track)
        assertEquals((setOf(10L) + tidyIds + (100L..2300L)).toSet(), processed.through(Long.MAX_VALUE))
        assertEquals(2300L, processed.processedUpTo)
        assertTrue(processed.seenRecent.size <= 2048)
    }

    @Test fun replayIsANoOpAfterReloadAndCannotResolveANewerPreview() {
        val row = document()
        val id = ready(row)
        assertTrue(ProfileTidyPreview.confirm(row, id, emptySet()))
        val reopened = JSONObject(row.toString())
        val once = reopened.toString()
        assertFalse(ProfileTidyPreview.confirm(reopened, id, emptySet()))
        assertEquals(once, reopened.toString())
        ProfileTidyPreview.begin(reopened, true)
        ProfileTidyPreview.finish(reopened)
        val newer = reopened.toString()
        assertFalse(ProfileTidyPreview.confirm(reopened, id, emptySet()))
        assertEquals(newer, reopened.toString())
    }

    @Test fun legacyPreviewCanRecoverOnlyReviewWritesAlreadyMirroredIntoWorking() {
        val candidate = candidate()
        val row = document(listOf(candidate))
        val id = ready(row)
        val draft = row.getJSONObject(ProfileTidyPreview.FIELD)
        val legacyBase = JSONObject(draft.getJSONObject("base").toString())
        MemoryStorage.normalizeRow(row, 1)
        val reviewed = requireNotNull(ProfileFactReview.resolve(row, candidate, true))
        // Persisted pre-fix previews mirror ready reviews but leave their old base unchanged.
        row.getJSONObject(ProfileTidyPreview.FIELD).put("base", legacyBase)
        ProfileTidyPreview.confirm(row, id, emptySet())
        assertEquals(reviewed, MemoryStorage.book(row).facts[reviewed.key])
        assertEquals(5, MemoryStorage.book(row).facts.size)
    }

    @Test fun reviewDoesNotRebaseAnUnrelatedManualCorrectionForNewOrLegacyDrafts() {
        for (legacy in listOf(false, true)) {
            val candidate = candidate(topic = "合成审阅新主题")
            val row = document(listOf(candidate))
            val id = ready(row)
            val base = row.getJSONObject(ProfileTidyPreview.FIELD).getJSONObject("base").toString()
            val book = MemoryStorage.book(row)
            val old = book.facts.values.single()
            assertTrue(book.correct(listOf(FactEdit(old, "用户刚纠正的独立内容"))))
            MemoryStorage.storeBook(row, book)
            ProfileFactReview.resolve(row, candidate, true)
            assertEquals(base, row.getJSONObject(ProfileTidyPreview.FIELD).getJSONObject("base").toString())
            assertThrows(IllegalStateException::class.java) { ProfileTidyPreview.confirm(row, id, emptySet()) }
            assertEquals("用户刚纠正的独立内容", MemoryStorage.book(row).facts.getValue(old.key).text)
            assertTrue(ProfileTidyPreview.ready(row))
        }
    }

    @Test fun reviewMirrorsAndRebasesRelatedDocumentsBeforeAndAfterReady() {
        for (ready in listOf(false, true)) {
            val candidate = candidate()
            val row = document(listOf(candidate))
            val group = JSONObject().put("account", row.getString("account")).put("talker", "synthetic_room@chatroom")
            val memberFact = fact(10).copy(speaker = "$GROUP_MEMBER_PREFIX${row.getString("talker")}")
            MemoryStorage.storeBook(group, MemoryBook(linkedMapOf(memberFact.key to memberFact)))
            for (value in listOf(row, group)) {
                ProfileTidyPreview.begin(value, true)
                if (ready) ProfileTidyPreview.finish(value)
            }
            val changes = ProfileFactReview.change("local", row, listOf(ProfileDocument("group", group)), candidate, true)
            assertEquals(setOf("local", "group"), changes.rows.keys)
            for (value in changes.rows.values) {
                if (!ready) ProfileTidyPreview.finish(value)
                val id = requireNotNull(ProfileTidyPreview.result(value)).id
                ProfileTidyPreview.confirm(value, id, emptySet())
                assertTrue(MemoryStorage.book(value).facts.values.single().manual)
                assertEquals(candidate.text, MemoryStorage.book(value).facts.values.single().text)
            }
        }
    }
}
