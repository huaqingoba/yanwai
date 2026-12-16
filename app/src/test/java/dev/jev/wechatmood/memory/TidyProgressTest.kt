package dev.jev.wechatmood.memory

import dev.jev.wechatmood.reply.ReplyFailureKind
import dev.jev.wechatmood.reply.ReplyRequestFailure
import dev.jev.wechatmood.reply.ReplySettings
import dev.jev.wechatmood.reply.ReplyHttpClient
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

class TidyProgressTest {
    private val track = LearningTrack.PROFILE
    private val config = ReplySettings.fromInput("https://example.org", "test", "chat")
    private fun sample(id: Long) = ContactSample(MemoryMessage(id, id * 1000, "对方", "我计划去杭州看展$id"),
        false, null, null, "text", 100_000)
    private fun change(id: Long, topic: String, remove: Boolean = false) =
        MemoryChange(MemoryFact(topic, "记录$id", sample(id).sent.text, "对方", id, id * 1000,
            relation = if (remove) FactRelation.ENDED else FactRelation.STATE_UPDATE), remove)
    private fun request(work: ManualTidy) = ContactModelRequest.prepare(config, work.batch(20, track),
        emptyList(), "", track = track)

    @Test fun runningSnapshotIsReadOnlyAndRestoresBatchThreeOfTen() {
        val saved = TidyProgress("run", totalBatches = 10, totalMessages = 87,
            completedBatches = 2, processedMessages = 20, added = 3, updated = 2)
        val row = JSONObject().also { saved.save(it, track) }
        val reopened = JSONObject(row.toString())
        val before = reopened.toString()
        val result = requireNotNull(TidyProgress.snapshot(reopened, track, workerActive = true))
        assertEquals(saved, result)
        assertEquals("整理中 3/10", result.buttonText)
        assertEquals("正在整理档案 · 第 3/10 批 · 已处理 20/87 条", result.message(track))
        assertEquals(before, reopened.toString())
    }

    @Test fun interruptedSnapshotOffersFailureWithoutMutatingStoredProgress() {
        val row = JSONObject()
        TidyProgress.start(row, track, 2, 20)
        val before = row.toString()
        val result = requireNotNull(TidyProgress.snapshot(row, track, workerActive = false))
        assertFalse(result.busy)
        assertEquals(TidyPhase.FAILED, result.phase)
        assertEquals("整理已中断，请重试未完成部分", result.reason)
        assertEquals(before, row.toString())
    }

    @Test fun tenBatchesCommitProgressAndFactCountsTogetherAcrossReopen() {
        val rows = (1L..20L).map(::sample)
        var row = JSONObject()
        val plan = FullTidy.start(row, track, rows.chunked(2).map { TidyWindow.of(it.map { sample -> sample.sent.id }) },
            emptySet(), false, 0, 0, 1)
        for (index in 0 until 10) {
            val current = requireNotNull(FullTidy.read(row, track))
            val work = requireNotNull(current.selection(ConversationQueue(), rows))
            val submitted = request(work)
            val rest = work.finishProfile(row, submitted, BatchInsights(listOf(change((index + 1) * 2L, "城市")), ""),
                100_000, false)
            row.put(track.queueField, rest.queue.json())
            row = JSONObject(MemoryStorage.encodeRow(row, 1))
            val progress = requireNotNull(TidyProgress.snapshot(row, track, workerActive = true))
            assertEquals(plan.runId, progress.runId)
            assertEquals(index + 1, progress.completedBatches)
            assertEquals((index + 1) * 2, progress.processedMessages)
            assertEquals(10, progress.totalBatches)
            assertEquals(1, progress.added)
            assertEquals(index, progress.updated)
            assertEquals(0, progress.deleted)
            assertEquals(if (index == 9) TidyPhase.SUCCEEDED else TidyPhase.RUNNING, progress.phase)
        }
        val done = requireNotNull(TidyProgress.read(row, track))
        assertEquals("档案已整理：新增 1 条 / 更新 9 条 / 删除 0 条 / 共处理 20 条", done.message(track))
        assertEquals(20, MemoryStorage.processed(row, track).count)
        assertEquals(20L, MemoryStorage.book(row).facts.values.single().messageId)
        assertNull(FullTidy.read(row, track))
    }

    @Test fun ordinaryProfileCountsOnlyCommittedAddsUpdatesAndDeletes() {
        val row = JSONObject()
        MemoryStorage.storeBook(row, MemoryBook(listOf(change(1, "城市").fact, change(2, "工作").fact)
            .associateBy { it.key }.toMutableMap()))
        val rows = (10L..12L).map(::sample)
        val work = ManualTidy(ConversationQueue().append(12, rows).flush(0), emptyList())
        TidyProgress.start(row, track, work.estimate(track).windows.size, work.count)
        val rest = work.finishProfile(row, request(work), BatchInsights(listOf(
            change(10, "兴趣"), change(11, "城市"), change(12, "工作", remove = true)), ""), 100_000, false)
        assertEquals(0, rest.count)
        val progress = requireNotNull(TidyProgress.read(row, track))
        assertEquals(TidyChanges(1, 2, 0), TidyChanges(progress.added, progress.updated, progress.deleted))
        assertEquals(3, progress.processedMessages)
        assertEquals(TidyPhase.SUCCEEDED, progress.phase)
        assertEquals(setOf("兴趣", "城市", "工作"), MemoryStorage.book(row).facts.values.map { it.topic }.toSet())
        assertEquals(FactFreshness.ARCHIVED, MemoryFreshness.info(MemoryStorage.book(row).facts.values.single { it.topic == "工作" }, 200_000).state)
    }

    @Test fun replayReportsProcessedMessagesWithZeroNewChanges() {
        val row = JSONObject()
        MemoryStorage.applyProfileBatch(row, listOf(change(10, "城市")), listOf(10), 100_000, false)
        val work = ManualTidy(ConversationQueue(), listOf(sample(10)))
        TidyProgress.start(row, track, 1, 1)
        work.finishProfile(row, request(work), BatchInsights(listOf(change(10, "另一个主题")), ""), 100_000, false)
        val progress = requireNotNull(TidyProgress.read(row, track))
        assertEquals(1, progress.processedMessages)
        assertEquals(TidyChanges(), TidyChanges(progress.added, progress.updated, progress.deleted))
        assertEquals(setOf("城市"), MemoryStorage.book(row).facts.values.map { it.topic }.toSet())
    }

    @Test fun unselectedAutomaticQueueDoesNotKeepCompletedManualRunBusy() {
        val row = JSONObject()
        val rows = (1L..20L).map(::sample)
        val work = ManualTidy(ConversationQueue().append(20, rows).flush(10), emptyList())
        TidyProgress.start(row, track, work.estimate(track).windows.size, work.count)
        val rest = work.finishProfile(row, request(work), BatchInsights(emptyList(), ""), 100_000, false)
        assertEquals(10, rest.queue.pending.size)
        assertEquals(0, rest.count)
        assertTrue(rest.estimate(track).windows.isEmpty())
        val progress = requireNotNull(TidyProgress.read(row, track))
        assertEquals(TidyPhase.SUCCEEDED, progress.phase)
        assertEquals(10, progress.processedMessages)
    }

    @Test fun retryOfEarlierAutomaticWorkDoesNotAdvanceWaitingManualPlan() {
        val row = JSONObject()
        val rows = (10L..13L).map(::sample)
        val queue = ConversationQueue().append(12, rows.take(3)).pauseForRetry("自动批次失败", listOf(10, 11, 12))
        val plan = FullTidy.start(row, track, listOf(TidyWindow.of(listOf(13L))), setOf(10, 11, 12), false, 0, 0, 1)
        val waiting = TidyProgress.read(row, track)
        val work = ManualTidy(queue, emptyList()).retry(emptyList())
        val rest = work.finishProfile(row, request(work), BatchInsights(listOf(change(12, "城市")), ""), 100_000, false)
        assertEquals(waiting, TidyProgress.read(row, track))
        assertEquals(plan, FullTidy.read(row, track))
        val next = requireNotNull(plan.selection(rest.queue, rows))
        next.finishProfile(row, request(next), BatchInsights(listOf(change(13, "工作")), ""), 100_000, false)
        val progress = requireNotNull(TidyProgress.read(row, track))
        assertEquals(1, progress.processedMessages)
        assertEquals(1, progress.added)
        assertEquals(TidyPhase.SUCCEEDED, progress.phase)
    }

    @Test fun partialFailureAndRetryKeepCountsWithoutAcknowledgingUnfinishedSource() {
        val row = JSONObject()
        val work = ManualTidy(ConversationQueue(), listOf(sample(10), sample(11)))
        val initial = TidyProgress.start(row, track, 1, 2)
        val paused = work.finishProfile(row, request(work), BatchInsights(listOf(change(10, "城市")), "",
            unfinished = UnfinishedProfile(11, "模型输出被截断")), 100_000, false)
        val failed = requireNotNull(TidyProgress.read(row, track))
        assertEquals(TidyPhase.FAILED, failed.phase)
        assertEquals(1, failed.processedMessages)
        assertEquals(1, failed.completedBatches)
        assertEquals(2, failed.totalBatches)
        assertTrue(paused.canRetry)
        assertFalse(11L in MemoryStorage.processed(row, track))
        val remaining = paused.retry(emptyList())
        val retry = TidyProgress.retry(row, track, remaining.estimate(track).windows.size, remaining.count)
        assertEquals(initial.runId, retry.runId)
        assertEquals(2, retry.attempt)
        assertEquals(1, retry.added)
        remaining.finishProfile(row, request(remaining), BatchInsights(listOf(change(11, "工作")), ""), 100_000, false)
        val done = requireNotNull(TidyProgress.read(row, track))
        assertEquals(TidyPhase.SUCCEEDED, done.phase)
        assertEquals(2, done.processedMessages)
        assertEquals(2, done.added)
        assertEquals(2, done.totalMessages)
    }

    @Test fun fullCancellationRetainsFactsReceiptsCheckpointAndOtherTrack() {
        val row = JSONObject()
        val rows = (10L..12L).map(::sample)
        val queue = ConversationQueue().append(12, rows)
        val plan = FullTidy.start(row, track, listOf(TidyWindow.of(listOf(10L, 11L)), TidyWindow.of(listOf(12L))),
            emptySet(), false, 0, 0, 1)
        val first = requireNotNull(plan.selection(queue, emptyList()))
        val rest = first.finishProfile(row, request(first), BatchInsights(listOf(change(11, "城市")), ""), 100_000, false)
        val checkpoint = FullTidy.checkpoint(row, track)
        val book = row.getString("book")
        val style = TidyProgress.start(row, LearningTrack.STYLE, 2, 40)
        val next = requireNotNull(FullTidy.read(row, track)?.selection(rest.queue, emptyList()))
        val cancelled = requireNotNull(ManualTidy.cancel(row, track, next.queue, plan.runId))
        assertEquals(book, row.getString("book"))
        assertEquals(checkpoint, FullTidy.checkpoint(row, track))
        assertEquals(setOf(10L, 11L), cancelled.receipts.keys)
        assertEquals(listOf(12L), cancelled.pending.map { it.sent.id })
        assertTrue(cancelled.manualIds.isEmpty())
        assertFalse(row.has(track.historyField))
        assertNull(FullTidy.read(row, track))
        val progress = requireNotNull(TidyProgress.read(row, track))
        assertEquals(TidyPhase.CANCELLED, progress.phase)
        assertEquals(2, progress.processedMessages)
        assertTrue(progress.message(track).contains("已完成批次已保留"))
        assertEquals(style, TidyProgress.read(row, LearningTrack.STYLE))
    }

    @Test fun ordinaryCancellationReleasesSelectionAndPreservesQueuedText() {
        val row = JSONObject()
        val queue = ConversationQueue().append(10, listOf(sample(10))).flush(0)
        ManualTidy(queue, listOf(sample(11))).saveHistory(row, track)
        val progress = TidyProgress.start(row, track, 1, 2)
        val cancelled = requireNotNull(ManualTidy.cancel(row, track, queue, progress.runId))
        assertEquals(queue.pending, cancelled.pending)
        assertEquals(queue.receipts, cancelled.receipts)
        assertTrue(cancelled.manualIds.isEmpty())
        assertFalse(row.has(track.historyField))
        assertEquals(TidyPhase.CANCELLED, TidyProgress.read(row, track)?.phase)
    }

    @Test fun cancellingInFlightModelRequestDoesNotRetryOrCommitCurrentBatch() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val actual = ReplySettings.fromInput(server.url("/v1").toString(), "test", "chat")
            val row = JSONObject()
            MemoryStorage.applyProfileBatch(row, listOf(change(1, "城市")), listOf(1), 100_000, false)
            val book = row.getString("book")
            val work = ManualTidy(ConversationQueue().append(10, listOf(sample(10))).flush(0), emptyList())
            val progress = TidyProgress.start(row, track, 1, 1)
            val client = ReplyHttpClient(recordUsage = { _, _ -> })
            val model = launch(start = CoroutineStart.UNDISPATCHED) {
                val prepared = request(work)
                val insights = FullTidy.attempt(retry = true) {
                    ConversationBatchProtocol.extract(client, actual, prepared, emptyList(), track, singleAttempt = true)
                }
                work.finishProfile(row, prepared, insights, 100_000, false)
                fail("Cancelled request committed a result")
            }
            assertNotNull(withContext(Dispatchers.IO) { server.takeRequest(3, TimeUnit.SECONDS) })
            val remaining = requireNotNull(ManualTidy.cancel(row, track, work.queue, progress.runId))
            model.cancelAndJoin()
            assertEquals(1, server.requestCount)
            assertEquals(book, row.getString("book"))
            assertEquals(TidyPhase.CANCELLED, TidyProgress.read(row, track)?.phase)
            assertEquals(listOf(10L), remaining.pending.map { it.sent.id })
            assertFalse(10L in MemoryStorage.processed(row, track))
        }
    }

    @Test fun staleCancelCannotChangeLaterRunOrCompletedResult() {
        val row = JSONObject()
        val old = TidyProgress.start(row, track, 1, 1)
        val newer = TidyProgress.start(row, track, 1, 1)
        val before = row.toString()
        assertNull(ManualTidy.cancel(row, track, ConversationQueue(), old.runId))
        assertEquals(before, row.toString())
        TidyProgress.batchFinished(row, track, 1, 0)
        val done = row.toString()
        assertNull(ManualTidy.cancel(row, track, ConversationQueue(), newer.runId))
        assertEquals(done, row.toString())
    }

    @Test fun failedFullPlanKeepsItsNextWindowAndRetryDoesNotResetCommittedCounts() {
        val row = JSONObject()
        val rows = (10L..12L).map(::sample)
        val plan = FullTidy.start(row, track, listOf(TidyWindow.of(listOf(10L, 11L)), TidyWindow.of(listOf(12L))),
            emptySet(), false, 0, 0, 1)
        val work = requireNotNull(plan.selection(ConversationQueue(), rows))
        work.finishProfile(row, request(work), BatchInsights(listOf(change(11, "城市")), ""), 100_000, false)
        val remaining = requireNotNull(FullTidy.read(row, track))
        TidyProgress.fail(row, track, "API Key 或模型权限不可用，请检查模型配置")
        val saved = JSONObject(row.toString())
        assertEquals(remaining, FullTidy.read(saved, track))
        val retry = TidyProgress.retry(saved, track, remaining.windows.size, remaining.windows.sumOf { it.count }, remaining.runId)
        assertEquals(plan.runId, retry.runId)
        assertEquals(1, retry.completedBatches)
        assertEquals(2, retry.processedMessages)
        assertEquals(1, retry.added)
        assertEquals(2, retry.totalBatches)
        assertEquals(3, retry.totalMessages)
    }

    @Test fun styleCountsSavedSummaryAndExamplesWithoutCountingReplays() {
        assertEquals(TidyChanges(3), TidyChanges.style("", "短句，少用句号", emptyList(), listOf("今天去看展", "我先出门啦")))
        assertEquals(TidyChanges(updated = 1), TidyChanges.style("短句", "短句，少用句号", listOf("例句"), listOf("例句")))
        assertEquals(TidyChanges(), TidyChanges.style("短句", "短句", listOf("例句"), listOf("例句")))
        val done = TidyProgress("style", TidyPhase.SUCCEEDED, 1, 87, 1, 87, 3, 2)
        assertEquals("口吻已整理：新增 3 条 / 更新 2 条 / 共处理 87 条", done.message(LearningTrack.STYLE))
    }

    @Test fun clearingOneTrackLeavesOtherProgressIntact() {
        val row = JSONObject()
        TidyProgress.start(row, track, 2, 20)
        val style = TidyProgress.start(row, LearningTrack.STYLE, 3, 30)
        MemoryStorage.clearTrack(row, track)
        assertNull(TidyProgress.read(row, track))
        assertEquals(style, TidyProgress.read(row, LearningTrack.STYLE))
    }

    @Test fun failureReasonsExplainModelTimeoutPermissionAndNoContentSafely() {
        assertEquals(ReplyFailureKind.MODEL_OUTPUT.guidance,
            TidyProgress.failureReason(ReplyRequestFailure(ReplyFailureKind.MODEL_OUTPUT)))
        assertTrue(TidyProgress.failureReason(ReplyRequestFailure(ReplyFailureKind.AUTH, 403)).contains("模型权限"))
        assertEquals("整理超时，请重试未完成部分", TidyProgress.failureReason(SocketTimeoutException("secret")))
        assertTrue(TidyProgress.failureReason(SecurityException("secret")).startsWith("权限不足"))
        assertEquals(ReplyFailureKind.NETWORK.guidance, TidyProgress.failureReason(IOException("secret")))
        assertEquals("本批没有可整理的内容", TidyProgress.failureReason(MemoryRequestFailure("本批没有可整理的内容")))
        assertFalse(TidyProgress.failureReason(IllegalStateException("secret")).contains("secret"))
    }
}
