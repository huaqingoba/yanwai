package dev.jev.wechatmood.memory

import dev.jev.wechatmood.reply.ReplyFailureKind
import dev.jev.wechatmood.reply.ReplyHttpClient
import dev.jev.wechatmood.reply.ReplyRequestFailure
import dev.jev.wechatmood.reply.ReplySettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Timeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.SocketTimeoutException

class TidyBatchRecoveryTest {
    private val track = LearningTrack.PROFILE
    private fun sample(id: Long) = ContactSample(MemoryMessage(id, id * 1000, "对方", "计划去杭州看展$id"),
        false, null, null, "text", 100_000)
    private fun settings(server: MockWebServer) = ReplySettings.fromInput(server.url("/v1").toString(), "test", "chat")
    private fun op(id: Long, topic: String = "计划$id") = JSONObject().put("op", "keep").put("subject", "contact")
        .put("topic", topic).put("text", "计划去杭州看展$id").put("id", id).put("quote", sample(id).sent.text)
    private fun envelope(content: String, finish: String = "stop") = JSONObject().put("choices", JSONArray().put(
        JSONObject().put("finish_reason", finish).put("message", JSONObject().put("content", content)))).toString()
    private fun response(vararg ids: Long) = envelope(JSONObject().put("memory_changes_count", ids.size)
        .put("memory_changes", JSONArray(ids.map { op(it) })).toString())
    private fun request(config: ReplySettings, rows: List<ContactSample>) = ContactModelRequest.prepare(config,
        ContactBatch(rows, emptyList(), manualSelection = true, compact = true), emptyList(), "", track = track)
    private val client get() = ReplyHttpClient(recordUsage = { _, _ -> })

    @Test fun lengthResponseAutomaticallySplitsIntoTwoOneShotRequests() = runBlocking {
        MockWebServer().use { server ->
            val cfg = settings(server)
            val request = request(cfg, (1L..4).map(::sample))
            server.enqueue(MockResponse().setBody(envelope("""{"memory_changes_count":4,"memory_changes":[${op(1)},{"op":"keep"""", "length")))
            server.enqueue(MockResponse().setBody(response(1, 2)))
            server.enqueue(MockResponse().setBody(response(3, 4)))
            val result = ConversationBatchProtocol.extract(client, cfg, request, emptyList(), track, wait = { fail("No network retry expected") })
            assertNull(result.unfinished)
            assertEquals((1L..4).toSet(), result.completedIds)
            assertEquals((1L..4).toSet(), result.changes.map { it.fact.messageId }.toSet())
            assertEquals(3, server.requestCount)
            val sizes = List(3) {
                val payload = JSONObject(server.takeRequest().body.readUtf8())
                assertTrue(payload.getInt("max_tokens") in 2000..8000)
                JSONObject(payload.getJSONArray("messages").getJSONObject(1).getString("content")).getJSONArray("messages").length()
            }
            assertEquals(listOf(4, 2, 2), sizes)
        }
    }

    @Test fun truncatedJsonRecoversCompleteFactsButDoesNotAcknowledgeUnknownSources() {
        val first = op(1).put("text", "计划 {杭州} 看展，喜欢说\"好呀\"")
        val body = envelope("""{"memory_changes_count":2,"memory_changes":[$first,{"op":"keep","text":"末尾""")
        val result = ConversationBatchProtocol.parse(body, listOf(sample(1).sent, sample(2).sent), emptySet(), emptyList(), track)
        assertEquals(1L, result.changes.single().fact.messageId)
        assertTrue(requireNotNull(result.unfinished).reason.contains("JSON 末尾不完整"))
        val row = JSONObject()
        val work = ManualTidy(ConversationQueue(), listOf(sample(1), sample(2)))
        val cfg = ReplySettings.fromInput("https://example.org", "test", "chat")
        val rest = work.finishProfile(row, request(cfg, work.history), result, 100_000, false)
        assertEquals(1L, MemoryStorage.book(row).facts.values.single().messageId)
        assertEquals(0, MemoryStorage.processed(row, track).count)
        assertEquals(2, rest.count)
        assertTrue(rest.canRetry)
    }

    @Test fun recoveryRejectsNestedArraysIncompleteObjectsAndInvalidEvidence() {
        assertEquals(0, ProfileModelOutput.completeOperations("""{"nested":{"memory_changes":[${op(1)}]},"broken":""").length())
        assertEquals(0, ProfileModelOutput.completeOperations("""{"memory_changes":[{"op":"keep","nested":[{"id":1}]""").length())
        val invalid = envelope("""{"memory_changes":[${op(999)},{"op":"keep""")
        val result = ConversationBatchProtocol.parse(invalid, listOf(sample(1).sent), emptySet(), emptyList(), track)
        assertTrue(result.changes.isEmpty())
        assertNotNull(result.unfinished)
    }

    @Test fun two503ResponsesAutomaticallyRetryAndFinishWithoutFailureFeedback() = runBlocking {
        MockWebServer().use { server ->
            val cfg = settings(server)
            repeat(2) { server.enqueue(MockResponse().setResponseCode(503).addHeader("Retry-After", "0")) }
            server.enqueue(MockResponse().setBody(response(1)))
            val row = JSONObject()
            TidyProgress.start(row, track, 3, 3)
            TidyProgress.batchFinished(row, track, 1, 2)
            val waits = mutableListOf<Long>()
            val progress = mutableListOf<String>()
            val result = ConversationBatchProtocol.extract(client, cfg, request(cfg, listOf(sample(1))), emptyList(), track,
                onRetry = { number ->
                    TidyProgress.retrying(row, track, number)
                    val status = requireNotNull(TidyProgress.read(row, track))
                    assertTrue(status.busy)
                    progress += status.message(track)
                }, wait = { waits += it })
            assertNull(result.unfinished)
            assertEquals(3, server.requestCount)
            assertEquals(listOf(5000L, 15000L), waits)
            assertEquals(listOf("第 2 批失败，正在重试（第 1/3 次）", "第 2 批失败，正在重试（第 2/3 次）"), progress)
        }
    }

    @Test fun threeFailed503RetriesStopWithExplicitRetryCount() = runBlocking {
        MockWebServer().use { server ->
            val cfg = settings(server)
            // One initial failure followed by all three failed retries.
            repeat(4) { server.enqueue(MockResponse().setResponseCode(503).addHeader("Retry-After", "0")) }
            val waits = mutableListOf<Long>()
            val error = runCatching { ConversationBatchProtocol.extract(client, cfg, request(cfg, listOf(sample(1))),
                emptyList(), track, wait = { waits += it }) }.exceptionOrNull() as ReplyRequestFailure
            assertEquals(4, server.requestCount)
            assertEquals(listOf(5000L, 15000L, 45000L), waits)
            assertEquals(3, error.retryCount)
            assertTrue(requireNotNull(error.message).contains("模型服务暂不可用，已重试 3 次"))
        }
    }

    @Test fun authQuotaAndParameterErrorsNeverRetryAndDoNotExposeServerSecrets() = runBlocking {
        for ((code, detail, kind) in listOf(Triple(401, "invalid_api_key", ReplyFailureKind.AUTH),
            Triple(403, "insufficient_quota", ReplyFailureKind.QUOTA), Triple(400, "invalid_argument", ReplyFailureKind.BAD_REQUEST))) {
            MockWebServer().use { server ->
                val cfg = settings(server)
                server.enqueue(MockResponse().setResponseCode(code).setBody("""{"error":{"code":"$detail","message":"secret-token"}}"""))
                val error = runCatching { ConversationBatchProtocol.extract(client, cfg, request(cfg, listOf(sample(1))),
                    emptyList(), track, wait = { fail("Configuration errors must not retry") }) }.exceptionOrNull() as ReplyRequestFailure
                assertEquals(1, server.requestCount)
                assertEquals(kind, error.kind)
                assertFalse(requireNotNull(error.message).contains("secret-token"))
            }
        }
    }

    @Test fun gatewayAndRateLimitErrorsRetryButQuotaOn429DoesNot() = runBlocking {
        for (code in listOf(502, 504, 429)) MockWebServer().use { server ->
            val cfg = settings(server)
            server.enqueue(MockResponse().setResponseCode(code))
            server.enqueue(MockResponse().setBody(response(1)))
            val waits = mutableListOf<Long>()
            assertNull(ConversationBatchProtocol.extract(client, cfg, request(cfg, listOf(sample(1))), emptyList(), track,
                wait = { waits += it }).unfinished)
            assertEquals(listOf(5000L), waits)
            assertEquals(2, server.requestCount)
        }
        assertFalse(ReplyRequestFailure.ofBody(429, """{"error":{"code":"insufficient_quota"}}""").retryable)
    }

    @Test fun connectionTimeoutUsesTheSameBoundedRetryPolicy() = runBlocking {
        var calls = 0
        val transport = Call.Factory { req -> object : Call {
            override fun request() = req
            override fun execute(): Response = error("Use enqueue")
            override fun enqueue(callback: Callback) { calls++; callback.onFailure(this, SocketTimeoutException("secret")) }
            override fun cancel() = Unit
            override fun isExecuted() = true
            override fun isCanceled() = false
            override fun timeout() = Timeout.NONE
            override fun clone(): Call = error("No clone")
        } }
        val cfg = ReplySettings.fromInput("https://example.org", "test", "chat")
        val waits = mutableListOf<Long>()
        val error = runCatching { ConversationBatchProtocol.extract(ReplyHttpClient(transport, recordUsage = { _, _ -> }), cfg,
            request(cfg, listOf(sample(1))), emptyList(), track, wait = { waits += it }) }.exceptionOrNull() as ReplyRequestFailure
        assertEquals(4, calls)
        assertEquals(3, waits.size)
        assertEquals(ReplyFailureKind.NETWORK, error.kind)
        assertTrue(requireNotNull(error.message).contains("已重试 3 次"))
    }

    @Test fun cancellationDuringBackoffDoesNotSendAnotherRequest() = runBlocking {
        val waiting = CompletableDeferred<Unit>()
        var calls = 0
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            TidyModelRetry.run(wait = { waiting.complete(Unit); CompletableDeferred<Unit>().await() }) {
                calls++
                throw ReplyRequestFailure(ReplyFailureKind.SERVICE, 503)
            }
        }
        waiting.await()
        job.cancelAndJoin()
        assertEquals(1, calls)
        assertTrue(job.isCancelled)
    }

    @Test fun failedMiddleBatchPreservesPartialFactsAndContinuesLaterWindowsAcrossReopen() {
        val cfg = ReplySettings.fromInput("https://example.org", "test", "chat")
        val rows = (1L..8).map(::sample)
        var row = JSONObject()
        var queue = ConversationQueue().append(8, rows).flush(0)
        FullTidy.start(row, track, rows.chunked(2).map { TidyWindow.of(it.map { s -> s.sent.id }) }, emptySet(), false, 0, 0, 1)
        for (number in 1..4) {
            val plan = requireNotNull(FullTidy.read(row, track))
            val work = requireNotNull(plan.selection(queue, rows))
            val req = request(cfg, work.batch(20).samples)
            val result = if (number == 2) ConversationBatchProtocol.parse(envelope("""{"memory_changes":[${op(3)},{"op":"keep"""),
                req.messages, emptySet(), emptyList(), track) else ConversationBatchProtocol.parse(response(*req.messages.map { it.id }.toLongArray()),
                req.messages, emptySet(), emptyList(), track)
            val rest = work.finishProfile(row, req, result, 100_000, false, continueUnfinished = true)
            queue = rest.queue
            row = JSONObject(MemoryStorage.encodeRow(row.put(track.queueField, queue.json()), 1))
            queue = ConversationQueue.read(row.getJSONObject(track.queueField))
            val progress = requireNotNull(TidyProgress.read(row, track))
            if (number < 4) assertTrue(progress.busy)
        }
        val progress = requireNotNull(TidyProgress.read(row, track))
        assertEquals(TidyPhase.FAILED, progress.phase)
        assertEquals(3, progress.completedBatches)
        assertTrue(progress.message(track).contains("第 2 批（2 条）失败（模型 JSON"))
        assertTrue(progress.message(track).contains("已完成批次已保留"))
        assertEquals(setOf(1L, 2L, 5L, 6L, 7L, 8L), MemoryStorage.processed(row, track).through(8))
        assertTrue(3L in MemoryStorage.book(row).facts.values.map { it.messageId })
        val remaining = requireNotNull(FullTidy.read(row, track))
        assertEquals(2, remaining.windows.single().count)
        val retry = requireNotNull(remaining.selection(queue.copy(failures = 0, retryAt = 0), rows))
        assertEquals(listOf(3L, 4L), retry.batch(20).samples.map { it.sent.id })
        TidyProgress.retry(row, track, 1, 2, remaining.runId)
        val req = request(cfg, retry.batch(20).samples)
        retry.finishProfile(row, req, ConversationBatchProtocol.parse(response(3, 4), req.messages, emptySet(), emptyList(), track), 200_000, false)
        assertEquals(TidyPhase.SUCCEEDED, TidyProgress.read(row, track)?.phase)
        assertEquals((1L..8).toSet(), MemoryStorage.processed(row, track).through(8))
        assertNull(FullTidy.read(row, track))
    }

    @Test fun nonAdjacentFailedWindowsRetryOnlyTheirOwnRanges() {
        val cfg = ReplySettings.fromInput("https://example.org", "test", "chat")
        val rows = (1L..10).map(::sample)
        var row = JSONObject()
        var queue = ConversationQueue()
        FullTidy.start(row, track, rows.chunked(2).map { TidyWindow.of(it.map { s -> s.sent.id }) }, emptySet(), false, 0, 0, 1)
        for (number in 1..5) {
            val plan = requireNotNull(FullTidy.read(row, track))
            val work = requireNotNull(plan.selection(queue, rows))
            val rest = if (number in listOf(2, 4)) plan.defer(row, track, work, emptySet(), "模型服务暂不可用，已重试 3 次") else {
                val req = request(cfg, work.history)
                work.finishProfile(row, req, BatchInsights(emptyList(), ""), 100_000, false)
            }
            queue = rest.queue
            row = JSONObject(row.toString())
        }
        var plan = requireNotNull(FullTidy.read(row, track))
        TidyProgress.retry(row, track, plan.windows.size, plan.windows.sumOf { it.count }, plan.runId)
        queue = queue.copy(failures = 0, retryAt = 0)
        for (expected in listOf(listOf(3L, 4L), listOf(7L, 8L))) {
            plan = requireNotNull(FullTidy.read(row, track))
            val work = requireNotNull(plan.selection(queue, rows))
            assertEquals(expected, work.history.map { it.sent.id })
            queue = work.finishProfile(row, request(cfg, work.history), BatchInsights(emptyList(), ""), 200_000, false).queue
            row = JSONObject(row.toString())
        }
        assertNull(FullTidy.read(row, track))
        assertEquals(10, MemoryStorage.processed(row, track).count)
        assertEquals(5, TidyProgress.read(row, track)?.completedBatches)
    }

    @Test fun budgetsScaleWithInputAndProfileWindowsStayWithinTwentyMessages() {
        assertEquals(2000, ConversationBatchProtocol.outputBudget(1, 1))
        assertEquals(4000, ConversationBatchProtocol.outputBudget(2000, 20))
        assertEquals(5500, ConversationBatchProtocol.outputBudget(10_001, 1))
        assertEquals(8000, ConversationBatchProtocol.outputBudget(Int.MAX_VALUE, Int.MAX_VALUE))
        val rows = (1L..65).map(::sample)
        val estimate = TidyEstimate.of(rows.map { TidySize.of(it.sent, track) }, track)
        assertEquals(listOf(20, 20, 20, 5), estimate.windows.map { it.count })
        val long = rows.take(10).map { it.copy(sent = it.sent.copy(text = "字".repeat(4000))) }
        assertTrue(TidyEstimate.of(long.map { TidySize.of(it.sent, track) }, track).windows.all { it.count < 20 })
    }

    @Test fun invalidEvidenceIsSkippedWithoutOutputRetryAndLaterBatchCompletes() = runBlocking {
        MockWebServer().use { server ->
            val cfg = settings(server)
            val rows = (1L..3).map(::sample)
            var row = JSONObject()
            FullTidy.start(row, track, rows.map { TidyWindow.of(listOf(it.sent.id)) }, emptySet(), false, 0, 0, 1)
            var queue = ConversationQueue()
            for (number in 1..3) {
                val plan = requireNotNull(FullTidy.read(row, track))
                val work = requireNotNull(plan.selection(queue, rows))
                val req = request(cfg, work.history)
                if (number == 2) server.enqueue(MockResponse().setBody(response(999)))
                else server.enqueue(MockResponse().setBody(response(number.toLong())))
                val insights = ConversationBatchProtocol.extract(client, cfg, req, MemoryStorage.book(row).facts.values.toList(), track,
                    wait = { fail("Output retry has no network backoff") })
                queue = work.finishProfile(row, req, insights, 100_000, false, continueUnfinished = true).queue
                row = JSONObject(row.toString())
            }
            assertEquals(3, server.requestCount)
            assertEquals(setOf(1L, 3L), MemoryStorage.book(row).facts.values.map { it.messageId }.toSet())
            assertEquals((1L..3L).toSet(), MemoryStorage.processed(row, track).through(3))
            assertNull(FullTidy.read(row, track))
            assertEquals(3, TidyProgress.read(row, track)?.completedBatches)
            assertEquals(1, TidyProgress.read(row, track)?.skippedFacts)
            assertEquals(1, ProfileEvidenceReview.read(row).size)
        }
    }

    @Test fun truncatedHalvesRetainRecoveredFactsWhenTheOtherHalfStillFails() = runBlocking {
        MockWebServer().use { server ->
            val cfg = settings(server)
            server.enqueue(MockResponse().setBody(envelope("""{"memory_changes":[${op(1)},{"op":"keep""", "length")))
            server.enqueue(MockResponse().setBody(envelope("""{"memory_changes":[${op(1)},{"op":"keep""", "length")))
            server.enqueue(MockResponse().setBody(response(3, 4)))
            val req = request(cfg, (1L..4).map(::sample))
            val insights = ConversationBatchProtocol.extract(client, cfg, req, emptyList(), track, wait = {})
            assertEquals(setOf(3L, 4L), insights.completedIds)
            assertEquals(setOf(1L, 3L, 4L), insights.changes.map { it.fact.messageId }.toSet())
            val row = JSONObject()
            FullTidy.start(row, track, listOf(TidyWindow.of(listOf(1L, 2L, 3L, 4L))), emptySet(), false, 0, 0, 1)
            val work = ManualTidy(ConversationQueue(), (1L..4).map(::sample))
            work.finishProfile(row, req, insights, 100_000, false, continueUnfinished = true)
            assertEquals(setOf(3L, 4L), MemoryStorage.processed(row, track).through(4))
            assertEquals(3, MemoryStorage.book(row).facts.size)
            assertEquals(listOf(1L, 2L), FullTidy.buffered(row, track).map { it.sent.id })
        }
    }

    @Test fun splitRetainsAnAdjacentProposalAsContextForItsAnswer() = runBlocking {
        MockWebServer().use { server ->
            val cfg = settings(server)
            val rows = (1L..4).map(::sample).map { s -> if (s.sent.id == 2L) s.copy(sent = s.sent.copy(speaker = "我", text = "周五见？"))
                else if (s.sent.id == 3L) s.copy(sent = s.sent.copy(previousId = 2, text = "周五见")) else s }
            val agreement = JSONObject().put("op", "keep").put("subject", "shared").put("topic", "周五见面")
                .put("text", "约定周五见面").put("id", 3).put("quote", "周五见").put("proposal_id", 2).put("proposal_quote", "周五见？")
            server.enqueue(MockResponse().setBody(envelope("""{"memory_changes":[""", "length")))
            server.enqueue(MockResponse().setBody(envelope("""{"memory_changes":[]}""")))
            server.enqueue(MockResponse().setBody(envelope(JSONObject().put("memory_changes", JSONArray().put(agreement)).toString())))
            val result = ConversationBatchProtocol.extract(client, cfg, request(cfg, rows), emptyList(), track, wait = {})
            assertNull(result.unfinished)
            assertEquals(2L, result.changes.single().fact.proposal?.id)
            assertEquals((1L..4).toSet(), result.completedIds)
            server.takeRequest(); server.takeRequest()
            val last = JSONObject(server.takeRequest().body.readUtf8())
            val evidence = JSONObject(last.getJSONArray("messages").getJSONObject(1).getString("content")).getJSONArray("messages")
            assertEquals(listOf(2L, 3L, 4L), (0 until evidence.length()).map { evidence.getJSONArray(it).getLong(0) })
        }
    }

    @Test fun skippedSplitHalfKeepsReviewEvenWhenItsAdjacentContextStillNeedsRetry() = runBlocking {
        MockWebServer().use { server ->
            val cfg = settings(server)
            val rows = (1L..4).map(::sample).map { row ->
                if (row.sent.id == 3L) row.copy(sent = row.sent.copy(previousId = 2)) else row
            }
            repeat(2) { server.enqueue(MockResponse().setBody(envelope("""{"memory_changes":[""", "length"))) }
            server.enqueue(MockResponse().setBody(response(999)))
            val req = request(cfg, rows)
            val insights = ConversationBatchProtocol.extract(client, cfg, req, emptyList(), track, wait = {})
            assertEquals(setOf(3L, 4L), insights.completedIds)
            assertEquals(setOf(3L, 4L), insights.skipped.single().sourceIds)
            val row = JSONObject()
            FullTidy.start(row, track, listOf(TidyWindow.of((1L..4).toList())), emptySet(), false, 0, 0, 1)
            val rest = ManualTidy(ConversationQueue(), rows).finishProfile(row, req, insights,
                100_000, false, continueUnfinished = true)
            assertEquals(1, ProfileEvidenceReview.read(JSONObject(row.toString())).size)
            assertEquals(setOf(3L, 4L), MemoryStorage.processed(row, track).through(4))
            val retry = requireNotNull(FullTidy.read(row, track))
            assertTrue(rest.queue.paused)
            assertEquals(listOf(1L, 2L), requireNotNull(retry.selection(rest.queue.copy(failures = 0, retryAt = 0),
                FullTidy.buffered(row, track))).history.map { it.sent.id })
        }
    }

    @Test fun originalHistoryAndImageTokensSurviveDeferredWorkAndCancelCleansBuffers() {
        val rows = (1L..45).map(::sample)
        var row = JSONObject()
        var work = ManualTidy(ConversationQueue(), rows)
        val started = TidyProgress.start(row, track, work.estimate(track).windows.size, work.count)
        work = FullTidy.attach(row, track, work)
        assertEquals(20, work.count)
        val plan = requireNotNull(FullTidy.read(row, track))
        plan.defer(row, track, work, emptySet(), "JSON 解析失败")
        row = JSONObject(row.toString())
        val next = requireNotNull(FullTidy.read(row, track))
        val buffered = FullTidy.buffered(row, track)
        assertEquals(45, buffered.size)
        assertEquals((21L..40).toList(), requireNotNull(next.selection(ConversationQueue(), buffered)).history.map { it.sent.id })
        val token = "a".repeat(64)
        val image = sample(50).copy(sent = sample(50).sent.copy(image = token), kind = "image")
        row.put(track.bufferField, JSONArray().put(image.json()))
        assertEquals(setOf(token), MemoryImages.retained(ConversationQueue(), row))
        assertNotNull(ManualTidy.cancel(row, track, ConversationQueue(), started.runId))
        assertFalse(row.has(track.bufferField))
        assertTrue(MemoryImages.retained(ConversationQueue(), row).isEmpty())
    }

    @Test fun missingFieldsAndWrongFactCountHaveSpecificReasons() {
        val messages = listOf(sample(1).sent)
        val missing = ConversationBatchProtocol.parse(envelope("{}"), messages, emptySet(), emptyList(), track)
        assertEquals("模型结果缺少 memory_changes 数组字段", missing.unfinished?.reason)
        val count = envelope(JSONObject().put("memory_changes_count", 3).put("memory_changes", JSONArray().put(op(1))).toString())
        assertEquals("档案数量不符（声明 3 条，返回 1 条）", ConversationBatchProtocol.parse(count, messages, emptySet(), emptyList(), track).unfinished?.reason)
        val noQuote = op(1).apply { remove("quote") }
        val invalid = ConversationBatchProtocol.parse(envelope(JSONObject().put("memory_changes", JSONArray().put(noQuote)).toString()),
            messages, emptySet(), emptyList(), track)
        assertTrue(invalid.changes.isEmpty())
        assertNull(invalid.unfinished)
        assertEquals(ProfileEvidence.INVALID_EVIDENCE, invalid.skipped.single().reason)
    }

    @Test fun requestMeasurementsIncludeBoundedContextAndOnlyCurrentBatchMessages() {
        val cfg = ReplySettings.fromInput("https://example.org", "test", "chat")
        val facts = (1L..100).map { id -> MemoryFact("旧主题$id", "旧档案$id".repeat(15), "旧原话", "对方", id, id) }
        val rows = (201L..220).map { id -> sample(id).copy(sent = sample(id).sent.copy(text = "本批原话".repeat(20))) }
        val req = ContactModelRequest.prepare(cfg, ContactBatch(rows, emptyList(), manualSelection = true, compact = true),
            facts, "不能传给档案的口吻", track = track)
        val evidenceText = req.payload.getJSONArray("messages").getJSONObject(1).getString("content")
        val evidence = JSONObject(evidenceText)
        assertEquals(rows.map { it.sent.id }, (0 until 20).map { evidence.getJSONArray("messages").getJSONArray(it).getLong(0) })
        assertFalse(evidenceText.contains("旧原话"))
        assertFalse(evidence.has("conversation_style"))
        assertTrue(req.known.size <= 20)
        assertTrue(MemoryTurn(req.known, emptyList()).contextPrefixJson().toString().length <= 2400)
        assertTrue(req.textChars <= TidyEstimate.PROFILE_BATCH_CHARS)
        assertEquals(4000, req.payload.getInt("max_tokens"))
        println("TIDY_SYNTHETIC_MEASUREMENT messages=${req.messages.size} user_chars=${evidenceText.length} system_plus_user_chars=${req.textChars} known_facts=${req.known.size} max_tokens=${req.payload.getInt("max_tokens")}")
    }
}
