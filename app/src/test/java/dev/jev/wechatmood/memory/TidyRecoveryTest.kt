package dev.jev.wechatmood.memory

import dev.jev.wechatmood.hook.MessageMetadata
import dev.jev.wechatmood.reply.ReplyHttpClient
import dev.jev.wechatmood.reply.ReplySettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TidyRecoveryTest {
    private val track = LearningTrack.PROFILE
    private val config = ReplySettings.fromInput("https://example.org", "test", "chat")

    private fun sample(id: Long, speaker: String = "对方") = ContactSample(
        MemoryMessage(id, 100_000 - id, speaker, "我计划去杭州看展$id"), false, null, null, "text", 100_000)

    private fun op(msg: MemoryMessage, topic: String = "计划${msg.id}") = JSONObject()
        .put("op", "keep").put("subject", "contact").put("topic", topic)
        .put("text", "计划去杭州看展").put("id", msg.id).put("quote", msg.text)

    private fun response(ops: List<JSONObject>, claimed: Int = ops.size): String {
        val content = JSONObject().put("memory_changes_count", claimed).put("memory_changes", JSONArray(ops))
        return JSONObject().put("choices", JSONArray().put(JSONObject().put("finish_reason", "stop")
            .put("message", JSONObject().put("content", content.toString())))).toString()
    }

    private fun prepare(work: ManualTidy) = ContactModelRequest.prepare(config, work.batch(20, track), emptyList(), "", track = track)
    private fun finish(work: ManualTidy, row: JSONObject, request: ContactModelRequest,
        body: String = response(request.messages.map { op(it) }), group: Boolean = false): ManualTidy {
        val insights = ConversationBatchProtocol.parse(body, request.messages, request.batch.authoredOwn,
            MemoryStorage.book(row).facts.values.toList(), track)
        return work.finishProfile(row, request, insights, 1000, group)
    }

    private fun reopen(row: JSONObject, work: ManualTidy): Pair<JSONObject, ManualTidy> {
        val saved = JSONObject(MemoryStorage.encodeRow(row.put(track.queueField, work.queue.json()), 1))
        return saved to ManualTidy.read(ConversationQueue.read(saved.getJSONObject(track.queueField)), saved, track)
    }

    @Test fun resumeProcessesLate101After100And102() {
        for (lateInQueue in listOf(true, false)) {
            var row = JSONObject()
            val initial = listOf(sample(100), sample(102), sample(103))
            var queue = ConversationQueue().append(100, initial.take(1))
            val plan = FullTidy.start(row, track, listOf(TidyWindow.of(listOf(100L, 102L)), TidyWindow.of(listOf(103L))),
                emptySet(), false, 0, 0, 10)
            val first = requireNotNull(plan.selection(queue, initial))
            val done = finish(first, row, prepare(first))
            queue = FullTidy.interrupt(row, track, done.queue)
            val saved = requireNotNull(FullTidy.checkpoint(row, track))
            assertEquals(102L, saved.lastBatchUpTo)
            row = JSONObject(row.toString())
            val late = sample(101)
            if (lateInQueue) queue = queue.append(101, listOf(late))
            val history = if (lateInQueue) initial else initial + late
            val choices = TidyChoices(queue.pending.map { TidySize.of(it.sent, track) },
                history.map { TidySize.of(it.sent, track) }, track)
            val seen = FullTidy.seenAtCheckpoint(row, track, saved)
            val estimate = choices.full(seen)
            assertEquals(2, estimate.count)
            val resume = FullTidy.start(row, track, estimate.windows, emptySet(), true,
                saved.lastBatchUpTo, saved.lastBatchAt, 1100, TidyWindow.membership(seen), estimate.skipped)
            val window = requireNotNull(resume.selection(queue, history))
            val request = prepare(window)
            assertEquals(setOf(101L, 103L), request.messages.map { it.id }.toSet())
            // Stop again immediately after the late row. The old high water mark remains usable.
            val lower = ContactModelRequest.prepare(config, request.batch.copy(samples = request.batch.samples.take(1)),
                emptyList(), "", track = track)
            val rest = finish(window, row, lower)
            assertEquals(102L, FullTidy.checkpoint(row, track)?.lastBatchUpTo)
            assertEquals(listOf(103L), prepare(rest).messages.map { it.id })
            finish(rest, row, prepare(rest))
            assertEquals(setOf(100L, 101L, 102L, 103L), MemoryStorage.book(row).facts.values.map { it.messageId }.toSet())
            assertNull(FullTidy.checkpoint(row, track))
            assertEquals("本次跳过了 2 条可能已处理的消息，如需覆盖请选『全部聊天记录』从头重跑", FullTidy.notice(row, track))
        }
    }

    @Test fun resumeSkipsSeen101And102AndReportsZeroRemaining() {
        val row = JSONObject()
        val ids = listOf(101L, 102L)
        MemoryStorage.applyProfileBatch(row, emptyList(), ids, 10, false)
        val checkpoint = BatchCheckpoint(102, 10, 1, 2, 2)
        row.put(track.checkpointField, checkpoint.json())
        val history = ids.map { sample(it) }
        val choices = TidyChoices(emptyList(), history.map { TidySize.of(it.sent, track) }, track)
        val seen = FullTidy.seenAtCheckpoint(row, track, checkpoint)
        val remaining = choices.full(seen)
        assertEquals(0, remaining.count)
        FullTidy.start(row, track, remaining.windows, emptySet(), true, 102, 10, 20, TidyWindow.membership(seen), remaining.skipped)
        assertNull(FullTidy.read(row, track))
        row.put(track.noticeField, "后续自动批次的提示")
        assertTrue(FullTidy.notice(row, track).startsWith("本次跳过了 2 条"))
        // Explicit from-start can repair a false positive written by the old version.
        val full = FullTidy.start(row, track, choices.full().windows, emptySet(), false, 0, 0, 30)
        val all = requireNotNull(full.selection(ConversationQueue(), history))
        finish(all, row, prepare(all))
        assertEquals(ids.toSet(), MemoryStorage.book(row).facts.values.map { it.messageId }.toSet())
    }

    @Test fun sparseGap103After100And105IsProcessedOnce() {
        val row = JSONObject().put("processedUpTo", 105).put("seenRecent", JSONArray(listOf(100, 105)))
        val message = sample(103)
        val work = ManualTidy(ConversationQueue().append(103, listOf(message)).flush(0), emptyList())
        finish(work, row, prepare(work))
        val book = MemoryStorage.book(JSONObject(row.toString()))
        assertEquals(105L, book.processed.processedUpTo)
        assertEquals(103L, book.facts.values.single().messageId)
        assertTrue(103L in book.processed)
        val anotherTopic = response(listOf(op(message.sent, "新主题")))
        finish(work, row, prepare(work), anotherTopic)
        assertEquals(book.facts, MemoryStorage.book(row).facts)
    }

    @Test fun visibleCaptureQueuesOnlyUnseen101BelowCursor102() {
        for (track in LearningTrack.entries) {
            val document = JSONObject().put(track.captureField, 10).put(track.queueField, ConversationQueue(cursor = 102).json())
            val processed = ProcessedMessages().apply { record(listOf(100L, 102L)) }
            if (track == LearningTrack.PROFILE) processed.write(document)
            else document.put("styleProcessed", JSONObject().also(processed::write))
            val visible = (100L..102L).map { id ->
                VisibleChatCapture.Row(id.toInt(), MessageMetadata(1, if (track == LearningTrack.STYLE) 1 else 0,
                    "我计划去杭州看展$id", "chat", id, 10, serverId = id))
            }
            val payload = VisibleChatCapture.encodeTrack("chat", "", track, visible, 10, 20, emptyMap()).toString()
            fun collect() = requireNotNull(ContactLearning.collectRows(track, 1, document, "chat", 10, 102, payload) {
                error("text only")
            })
            val first = collect()
            assertEquals(listOf(101L), first.queue.pending.map { it.sent.id })
            assertEquals(102L, first.queue.cursor)
            document.put(track.queueField, first.queue.json())
            assertFalse(collect().changed)
        }
    }

    @Test fun sparseArchiveRetainsExactPositiveIdsAcrossReopen() {
        val ids = (1L..19_999 step 2).map { Long.MAX_VALUE - 20_000 + it }
        val gaps = JSONArray().apply { for (id in ids.dropLast(1)) put(id + 1).put(id + 1) }
        val row = JSONObject().put("unprocessedRanges", gaps)
        val processed = ProcessedMessages.read(row)
        processed.record(ids)
        processed.write(row)
        assertFalse(row.has("unprocessedRanges"))
        assertEquals(ids.takeLast(2048), row.getJSONArray("seenRecent").ids())
        assertTrue(row.toString().toByteArray().size < 60_000)
        val restored = ProcessedMessages.read(JSONObject(row.toString()))
        assertFalse(ids.first() + 1 in restored)
        assertTrue(ids.first() in restored)
        assertEquals(ids.size, restored.count)
        assertTrue(ids.last() in restored)
        restored.record(listOf(ids.first() + 1))
        assertTrue(ids.first() + 1 in restored)
    }

    @Test fun lengthResponseLeaves41QueuedUntilCompleteRetry() = runBlocking {
        MockWebServer().use { server ->
            val actualConfig = ReplySettings.fromInput(server.url("/v1").toString(), "test", "chat")
            var row = JSONObject()
            MemoryStorage.applyProfileBatch(row, emptyList(), listOf(40L), 10, false)
            val sample = sample(41)
            val queue = ConversationQueue().append(41, listOf(sample)).flush(0)
            val plan = FullTidy.start(row, track, listOf(TidyWindow.of(listOf(41L))), emptySet(), false, 0, 0, 10)
            val work = requireNotNull(plan.selection(queue, emptyList()))
            val request = prepare(work)
            val client = ReplyHttpClient(recordUsage = { _, _ -> })
            val truncated = """{"choices":[{"finish_reason":"length","message":{"content":"{\"memory_changes\":["}}]}"""
            server.enqueue(MockResponse().setBody(truncated))
            val insight = ConversationBatchProtocol.extract(client, actualConfig, request, emptyList(), track)
            assertEquals(UnfinishedProfile(41L, "模型输出被截断"), insight.unfinished)
            val partial = work.finishProfile(row, request, insight, 20, false)
            val (saved, paused) = reopen(row, partial)
            row = saved
            assertEquals(40L, row.getLong("processedUpTo"))
            assertNull(FullTidy.checkpoint(row, track))
            assertNotNull(FullTidy.read(row, track))
            assertTrue(paused.canRetry && paused.queue.paused)
            assertFalse(41L in paused.queue.receipts)
            val retry = paused.retry(emptyList())
            val again = prepare(retry)
            assertEquals(listOf(41L), again.messages.map { it.id })
            server.enqueue(MockResponse().setBody(response(listOf(op(sample.sent)))))
            val complete = ConversationBatchProtocol.extract(client, actualConfig, again, emptyList(), track)
            val done = retry.finishProfile(row, again, complete, 30, false)
            assertEquals(2, server.requestCount)
            assertEquals(41L, MemoryStorage.book(row).facts.values.single().messageId)
            assertEquals(41L, row.getLong("processedUpTo"))
            assertEquals(setOf(41L), done.queue.receipts.keys)
            assertNull(FullTidy.read(row, track))
        }
    }

    @Test fun incomplete41AcceptsNewEvidenceFromCaptureOrHistory() {
        val whole = sample(41)
        val partial = whole.copy(sent = whole.sent.copy(text = "我计划", complete = false))
        for (local in listOf(true, false)) {
            val row = JSONObject()
            val queue = if (local) ConversationQueue().append(41, listOf(partial)).flush(0) else ConversationQueue()
            val work = ManualTidy(queue, if (local) emptyList() else listOf(partial))
            val failed = finish(work, row, prepare(work), response(emptyList()))
            assertEquals(0, row.optLong("processedUpTo"))
            assertEquals(listOf(41L), failed.incompleteIds())
            val (saved, paused) = reopen(row, failed)
            val retry = if (local) paused.copy(queue = paused.queue.append(41, listOf(whole))).retry(emptyList())
                else paused.retry(listOf(whole))
            assertEquals(whole.sent, prepare(retry).messages.single())
            assertEquals(0, finish(retry, saved, prepare(retry)).count)
            assertEquals(whole.sent.text, MemoryStorage.book(saved).facts.values.single().quote)
        }
    }

    @Test fun twentyFirstFactRetriesAloneAfterConsumedPrefix() {
        val all = (1L..21L).map { sample(it, "群成员 · 成员${it % 3}") }
        val row = JSONObject()
        val queue = ConversationQueue().append(21, all.filter { it.sent.id % 2 == 1L })
        val plan = FullTidy.start(row, track, listOf(TidyWindow.of(all.map { it.sent.id })), emptySet(), false, 0, 0, 10)
        val work = requireNotNull(plan.selection(queue, all))
        val request = prepare(work)
        // The model can list operations in a different order from the evidence timestamps.
        val partial = finish(work, row, request, response(all.map { op(it.sent) }), group = true)
        val (saved, paused) = reopen(row, partial)
        assertEquals(20L, saved.getLong("processedUpTo"))
        assertEquals(20L, FullTidy.checkpoint(saved, track)?.lastBatchUpTo)
        assertEquals((1L..20).toSet(), MemoryStorage.book(saved).facts.values.map { it.messageId }.toSet())
        assertFalse(21L in paused.queue.receipts)
        val retry = paused.retry(emptyList())
        val again = prepare(retry)
        assertEquals(listOf(21L), again.messages.map { it.id })
        assertEquals(0, finish(retry, saved, again, group = true).count)
        assertEquals(all.map { it.sent.id }.toSet(), MemoryStorage.book(saved).facts.values.map { it.messageId }.toSet())
        assertEquals(21L, saved.getLong("processedUpTo"))
        assertNull(FullTidy.checkpoint(saved, track))
    }

    @Test fun declaredCountMismatchLeavesUnknownSourcesUnacknowledged() {
        val rows = listOf(sample(41), sample(42))
        val row = JSONObject()
        val work = ManualTidy(ConversationQueue(), rows)
        val paused = finish(work, row, prepare(work), response(listOf(op(rows.first().sent)), claimed = 2))
        assertEquals(0L, row.optLong("processedUpTo"))
        assertTrue(paused.canRetry)
        var rest = paused.retry(emptyList())
        while (rest.count > 0) rest = finish(rest, row, prepare(rest))
        assertEquals(setOf(41L, 42L), MemoryStorage.book(row).facts.values.map { it.messageId }.toSet())
    }

    @Test fun aMessageWithBothAcceptedAndOverflowOperationsRetainsItsReceiptForRetry() {
        val rows = listOf(sample(40), sample(41))
        val row = JSONObject()
        val work = ManualTidy(ConversationQueue().append(41, rows).flush(0), emptyList())
        val ops = listOf(op(rows.first().sent)) + List(19) { op(rows.last().sent, "看展计划") } + op(rows.last().sent, "城市")
        val rest = finish(work, row, prepare(work), response(ops))
        assertEquals(setOf(40L), rest.queue.receipts.keys)
        assertEquals(setOf(41L), rest.queue.manualIds)
        assertEquals(40L, row.optLong("processedUpTo"))
        assertEquals(setOf("计划40", "看展计划"), MemoryStorage.book(row).facts.values.map { it.topic }.toSet())
        val retry = rest.retry(emptyList())
        assertEquals(listOf(41L), prepare(retry).messages.map { it.id })
        finish(retry, row, prepare(retry), response(listOf(ops.last())))
        assertEquals(setOf("计划40", "看展计划", "城市"), MemoryStorage.book(row).facts.values.map { it.topic }.toSet())
    }

    @Test fun privateFact21RetriesAloneAndUpdatesTheRightTopic() {
        val all = (1L..21).map { id -> sample(id).let { it.copy(sent = it.sent.copy(time = id)) } }
        val ops = all.dropLast(1).map { op(it.sent) } + op(all.last().sent, "计划1").put("text", "已订好去杭州的车票")
        val row = JSONObject()
        val work = ManualTidy(ConversationQueue().append(21, all).flush(0), emptyList())
        val paused = finish(work, row, prepare(work), response(ops))
        assertEquals(20L, row.getLong("processedUpTo"))
        assertEquals((1L..20).toSet(), paused.queue.receipts.keys)
        val retry = paused.retry(emptyList())
        assertEquals(listOf(21L), prepare(retry).messages.map { it.id })
        val done = finish(retry, row, prepare(retry), response(listOf(ops.last())))
        val facts = MemoryStorage.book(row).facts.values
        assertEquals((2L..21).toSet(), facts.map { it.messageId }.toSet())
        assertEquals("已订好去杭州的车票", facts.single { it.topic == "计划1" }.text)
        assertEquals((1L..21).toSet(), done.queue.receipts.keys)
    }

    @Test fun retryOfReservedAutomaticBatchPreservesWaitingFullHistoryWindow() {
        val rows = (40L..43).map { sample(it) }
        val queue = ConversationQueue().append(42, rows.take(3)).started(3)
        val candidates = queue.batch(3)
        val request = ContactModelRequest.prepare(config, candidates.copy(samples = candidates.samples.take(2)),
            emptyList(), "", track = track)
        val row = JSONObject()
        val reserved = candidates.messages().map { it.id }.toSet()
        val plan = FullTidy.start(row, track, listOf(TidyWindow.of(listOf(43L))), reserved, false, 0, 0, 10)
        val work = ManualTidy(queue, emptyList())
        val insights = ConversationBatchProtocol.parse(response(listOf(op(rows.first().sent)), claimed = 2),
            request.messages, emptySet(), emptyList(), track)
        val paused = work.finishProfile(row, request, insights, 10, false, candidates)
        assertEquals(setOf(40L, 41L, 42L), paused.queue.manualIds)
        var retry = paused.retry(emptyList())
        while (retry.count > 0) {
            retry = finish(retry, row, prepare(retry))
            assertEquals(plan, FullTidy.read(row, track))
            assertNull(FullTidy.checkpoint(row, track))
        }
        val window = requireNotNull(plan.selection(retry.queue, rows))
        assertEquals(listOf(43L), prepare(window).messages.map { it.id })
        finish(window, row, prepare(window))
        assertNull(FullTidy.read(row, track))
        assertEquals((40L..43).toSet(), MemoryStorage.book(row).facts.values.map { it.messageId }.toSet())
    }

    @Test fun aFailedSeventhWindowHasTwoHttpAttemptsAndKeepsSixCommittedWindows() = runBlocking {
        val row = JSONObject()
        val ids = (1L..10L).toList()
        FullTidy.start(row, track, ids.map { TidyWindow.of(listOf(it)) }, emptySet(), false, 0, 0, 1)
        for (id in ids.take(6)) {
            val plan = requireNotNull(FullTidy.read(row, track))
            val work = requireNotNull(plan.selection(ConversationQueue(), listOf(sample(id))))
            finish(work, row, prepare(work))
        }
        val plan = requireNotNull(FullTidy.read(row, track))
        assertEquals("第 7/10 批", plan.progress(row, track))
        val work = requireNotNull(plan.selection(ConversationQueue(), listOf(sample(7))))
        val request = prepare(work)
        val before = row.toString()
        MockWebServer().use { server ->
            val actual = ReplySettings.fromInput(server.url("/v1").toString(), "test", "chat")
            repeat(2) { server.enqueue(MockResponse().setResponseCode(503).addHeader("Retry-After", "0")) }
            val client = ReplyHttpClient(recordUsage = { _, _ -> })
            val error = runCatching { FullTidy.attempt(true) {
                ConversationBatchProtocol.extract(client, actual, request, emptyList(), track, singleAttempt = true)
            } }.exceptionOrNull()
            assertNotNull(error)
            assertEquals(2, server.requestCount)
            assertEquals(before, row.toString())
            val failure = plan.failure(row, track, "服务暂不可用")
            assertEquals("已完成 6/10 批，第 7 批失败（服务暂不可用）", failure)
            plan.recordResult(row, track, failure)
            FullTidy.interrupt(row, track, work.queue)
            assertEquals((1L..6L).toSet(), MemoryStorage.processed(JSONObject(row.toString()), track).through(10))
            assertNull(FullTidy.read(row, track))
        }
    }

    @Test fun aRetryCanSucceedAndCancellationDoesNotRetryOrCommit() = runBlocking {
        var attempts = 0
        val result = FullTidy.attempt(true) {
            if (++attempts == 1) error("第一次失败")
            "成功"
        }
        assertEquals("成功", result)
        assertEquals(2, attempts)
        attempts = 0
        val cancellation = runCatching { FullTidy.attempt(true) {
            attempts++
            throw CancellationException("用户取消")
        } }.exceptionOrNull()
        assertTrue(cancellation is CancellationException)
        assertEquals(1, attempts)
    }

    @Test fun completeWindowValidatesEveryReturnedFactBeforeTopicRetention() {
        for (speaker in listOf("对方", "群成员 · 小林")) {
            val messages = (1L..25L).map { sample(it, speaker).sent }
            val body = response(messages.map { op(it) })
            val insights = ConversationBatchProtocol.parse(body, messages, emptySet(), emptyList(), track, wholeWindow = true)
            assertNull(insights.unfinished)
            assertEquals(messages.map { it.id }.toSet(), insights.changes.map { it.fact.messageId }.toSet())
            val incomplete = ConversationBatchProtocol.parse(response(messages.map { op(it) }, claimed = 26),
                messages, emptySet(), emptyList(), track, wholeWindow = true)
            assertNotNull(incomplete.unfinished)
        }
    }
}
