package dev.jev.wechatmood.memory

import dev.jev.wechatmood.reply.ReplySettings
import dev.jev.wechatmood.usage.ModelPrice
import dev.jev.wechatmood.usage.PriceCurrency
import dev.jev.wechatmood.usage.TimePriceRule
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.ZoneId
import java.util.Locale

class TidySavingsTest {
    private val profile = LearningTrack.PROFILE
    private val style = LearningTrack.STYLE
    private val config = ReplySettings.fromInput("https://example.org", "test", "chat")
    private fun message(id: Long) = MemoryMessage(id, 100_000 - id, "对方", "我计划去杭州看展$id")
    private fun fact(id: Long, topic: String) = MemoryChange(MemoryFact(topic, "计划去杭州", message(id).text, "对方", id, message(id).time))
    private fun own(id: Long) = ContactSample(message(id).copy(speaker = "我"), true, null, null, "text", 100_000)

    @Test fun thousandMessagesThenRecent300ProducesNoNewFacts() {
        var row = JSONObject()
        var calls = 0
        fun run(ids: LongRange, replay: Boolean): List<MemoryChange> = ids.chunked(20).flatMap { batch ->
            val messages = batch.map(::message)
            // The stub model proposes new topic names on replay, including for old rows with no original fact.
            calls++
            val ops = JSONArray(messages.filter { replay || it.id % 10 == 1L }.map { msg ->
                JSONObject().put("op", "keep").put("subject", "contact").put("topic", "${if (replay) "重放" else "初次"}${msg.id}")
                    .put("text", "计划去杭州").put("quote", msg.text).put("id", msg.id)
            })
            val body = JSONObject().put("choices", JSONArray().put(JSONObject().put("finish_reason", "stop")
                .put("message", JSONObject().put("content", JSONObject().put("memory_changes", ops).toString())))).toString()
            val result = ConversationBatchProtocol.parse(body, messages, emptySet(), MemoryStorage.book(row).facts.values.toList(), profile)
            MemoryStorage.applyProfileBatch(row, result.changes, batch, 200_000, false)
        }
        assertEquals(100, run(1L..1000L, false).size)
        row = JSONObject(MemoryStorage.encodeRow(row, 1))
        assertEquals(1000L, row.getLong("processedUpTo"))
        assertEquals((1L..1000L).toList(), row.getJSONArray("seenRecent").ids())
        assertFalse(row.has("unprocessedRanges"))
        val stored = MemoryStorage.book(row).facts.toMap()
        assertEquals(emptyList<MemoryChange>(), run(701L..1000L, true))
        assertEquals(65, calls)
        assertTrue(run(1L..20L, true).isEmpty())
        assertEquals(stored, MemoryStorage.book(row).facts)
        assertEquals(1000L, row.getLong("processedUpTo"))
    }

    @Test fun legacySeenMigratesAndLateLowerIdsAreAppliedOnce() {
        val legacy = JSONObject().put("facts", JSONArray()).put("retired", JSONObject()).put("seen", JSONArray(listOf(7, 50)))
        var row = JSONObject().put("book", legacy.toString())
        MemoryStorage.storeBook(row, MemoryStorage.book(row))
        assertFalse(row.has("processedUpTo"))
        fun apply(ids: List<Long>, changes: List<MemoryChange>) =
            MemoryStorage.applyProfileBatch(row, changes, ids, 200_000, false)
        val first = listOf(fact(20, "城市"), fact(4, "工作"), fact(7, "旧消息"), fact(20, "爱好"))
        assertEquals(setOf("城市", "工作", "爱好"), apply(listOf(20, 4, 7), first).map { it.fact.topic }.toSet())
        assertEquals(50L, row.getLong("processedUpTo"))
        apply((100L..900L).toList(), emptyList())
        row = JSONObject(MemoryStorage.encodeRow(row, 1))
        val late = listOf(fact(49, "晚到"), fact(20, "已淘汰"), fact(3, "更早"), fact(50, "旧记录"))
        assertEquals(setOf(49L, 3L), apply(listOf(50, 49, 20, 3), late).map { it.fact.messageId }.toSet())
        assertTrue(apply(listOf(49, 3), late).isEmpty())
        assertEquals(900L, row.getLong("processedUpTo"))
    }

    @Test fun cancelledFullRunResumesOnlyRemainingMessages() {
        val originals = (1L..350L).map { id -> own(id).let { it.copy(sent = it.sent.copy(text = it.sent.text.repeat(36))) } }
        for (track in LearningTrack.entries) {
            var row = JSONObject()
            var queue = ConversationQueue().append(350, originals.filter { it.sent.id % 3 == 0L })
            val submitted = mutableListOf<Long>()
            fun choices() = TidyChoices(queue.flush(0).manualIds.map { TidySize.of(originals[it.toInt() - 1].sent, track) },
                originals.map { TidySize.of(it.sent, track) }, track)
            fun submit(onlyPart: Boolean, now: Long) {
                val plan = requireNotNull(FullTidy.read(row, track))
                val window = requireNotNull(plan.selection(queue, originals.reversed()))
                val candidate = window.batch(20, track)
                val request = ContactModelRequest.prepare(config,
                    if (onlyPart) candidate.fitting { it.samples.size <= 7 } else candidate,
                    emptyList(), "", track = track)
                val ids = request.messages.map { it.id }
                assertTrue(ids.all { it > plan.after })
                submitted.addAll(ids)
                if (track == profile) MemoryStorage.applyProfileBatch(row, emptyList(), ids, now, false)
                else {
                    val seen = row.optJSONObject("styleProcessed")?.let(ProcessedMessages::read) ?: ProcessedMessages()
                    seen.record(ids)
                    row.put("styleProcessed", JSONObject().also(seen::write))
                }
                val rest = window.finished(request.batch)
                queue = rest.queue
                rest.saveHistory(row, track)
                plan.finished(row, track, ids, rest, now)
            }
            FullTidy.start(row, track, choices().full().windows, emptySet(), false, 0, 0, 100)
            submit(false, 200)
            submit(true, 300)
            val checkpoint = requireNotNull(FullTidy.checkpoint(row, track))
            assertEquals(2, checkpoint.batches)
            assertEquals(submitted.size, checkpoint.messages)
            assertEquals(submitted.max(), checkpoint.lastBatchUpTo)
            assertEquals(300L, checkpoint.lastBatchAt)
            queue = FullTidy.interrupt(row, track, queue)
            row = JSONObject(MemoryStorage.encodeRow(row.put(track.queueField, queue.json()), 1))
            queue = ConversationQueue.read(row.getJSONObject(track.queueField))
            assertNull(FullTidy.read(row, track))
            assertEquals(checkpoint, FullTidy.checkpoint(row, track))
            val seen = FullTidy.seenAtCheckpoint(row, track, checkpoint)
            val resume = choices().full(seen)
            assertEquals(350 - submitted.size, resume.count)
            val beforeResume = submitted.size
            FullTidy.start(row, track, resume.windows, emptySet(), true, checkpoint.lastBatchUpTo, 300, 400, TidyWindow.membership(seen), resume.skipped)
            while (FullTidy.read(row, track) != null) submit(false, 500)
            assertTrue(submitted.drop(beforeResume).all { it > checkpoint.lastBatchUpTo })
            assertEquals((1L..350L).toList(), submitted.sorted())
            assertNull(FullTidy.checkpoint(row, track))
        }
    }

    @Test fun checkpointExpiryRestartAndTrackClearAreIndependent() {
        val saved = BatchCheckpoint(80, 1_000, 2, 5, 80)
        val day = 24 * 60 * 60_000L
        assertTrue(saved.fresh(1_000 + day - 1))
        assertFalse(saved.fresh(1_000 + day))
        val row = JSONObject().put(profile.checkpointField, saved.json()).put(style.checkpointField, saved.json())
            .put("styleProcessed", JSONObject().put("processedUpTo", 65))
        MemoryStorage.applyProfileBatch(row, emptyList(), listOf(200L), 1_000, false)
        val windows = TidyEstimate.of((1L..100L).map { TidySize.of(message(it), profile) }, profile).windows
        assertThrows(IllegalStateException::class.java) {
            FullTidy.start(row, profile, windows, emptySet(), false, 0, 0, 1_001)
        }
        val restart = FullTidy.start(row, profile, windows, emptySet(), false, 80, 1_000, 1_001)
        assertEquals(0L, restart.after)
        assertEquals(100, restart.windows.sumOf { it.count })
        assertNull(FullTidy.checkpoint(row, profile))
        assertEquals(200L, row.getLong("processedUpTo"))
        MemoryStorage.clearTrack(row, profile)
        assertFalse(row.has("processedUpTo"))
        assertFalse(row.has("seenRecent"))
        assertNull(FullTidy.read(row, profile))
        assertEquals(65L, row.getJSONObject("styleProcessed").getLong("processedUpTo"))
        assertEquals(saved, FullTidy.checkpoint(row, style))
        FullTidy.start(row, style, windows, emptySet(), false, 0, 0, 1_000 + day)
        assertNull(FullTidy.checkpoint(row, style))
    }

    @Test fun estimatedTokensMatchTextAndPerBatchPromptAndUseCurrentPrice() {
        val rows = (1L..300L).map { own(it).copy(sent = own(it).sent.copy(text = "字".repeat(256))) }
        for (track in LearningTrack.entries) {
            val sizes = rows.map { TidySize.of(it.sent, track) }
            val estimate = TidyChoices(sizes.take(10), sizes, track).estimate(300)
            val prompt = ConversationBatchProtocol.request(config, emptyList(), emptySet(), emptyList(), "", track)
                .getJSONArray("messages").getJSONObject(0).getString("content")
            val expected = (300 * 256 + estimate.windows.size * prompt.length) * 1.2
            assertEquals(300, estimate.count)
            assertTrue(estimate.windows.size > 1)
            assertEquals(expected, estimate.tokens.toDouble(), expected * 0.2)
            val price = ModelPrice("chat", PriceCurrency.USD, 4.0, outputPerMillion = 80.0,
                timeRules = listOf(TimePriceRule(0, 60, 50, false)))
            val amount = String.format(Locale.US, "%.2f", estimate.tokens * 2.0 / 1_000_000)
            assertTrue(estimate.label(price, 0, ZoneId.of("UTC")).endsWith("$" + amount))
            assertTrue(estimate.label(null).contains("共 ${estimate.windows.size} 批"))
            assertTrue(estimate.label(null).endsWith("token · 未设单价"))
            assertEquals(0L, TidyEstimate.of(emptyList(), track).tokens)
        }
    }

    @Test fun smallWindowsCommitAll18342IdsAndMergeTheSameTopicAcrossWindows() {
        val rows = (1L..18_342L).map { id ->
            ContactSample(MemoryMessage(id, id, "对方", "好"), false, null, null, "text", 100_000)
        }
        val sizes = rows.map { TidySize.of(it.sent, profile, it.authored) }
        val choices = TidyChoices(sizes.take(200), sizes, profile)
        val estimate = choices.full()
        assertEquals(18_342, estimate.count)
        assertEquals(List(917) { 20 } + 2, estimate.windows.map { it.count })
        assertEquals((8343L..18_342L).toList().reversed(), choices.recentIds(10_000))
        val row = JSONObject()
        FullTidy.start(row, profile, estimate.windows, emptySet(), false, 0, 0, 1)
        val sent = mutableListOf<Long>()
        for ((i, window) in estimate.windows.withIndex()) {
            val plan = requireNotNull(FullTidy.read(row, profile))
            assertEquals("第 ${i + 1}/${estimate.windows.size} 批", plan.progress(row, profile))
            val work = requireNotNull(plan.selection(ConversationQueue(), rows.subList(sent.size, sent.size + window.count)))
            val request = ContactModelRequest.prepare(config, work.batch(20, profile), MemoryStorage.book(row).facts.values.toList(), "", track = profile)
            val parts = request.payload.getJSONArray("messages")
            assertTrue((0 until parts.length()).sumOf { parts.getJSONObject(it).getString("content").length } <= 60_000)
            sent += request.messages.map { it.id }
            val last = request.messages.last()
            val change = MemoryChange(MemoryFact("城市", "长期居住杭州", last.text, last.speaker, last.id, last.time,
                relation = FactRelation.REINFORCEMENT))
            work.finishProfile(row, request, BatchInsights(listOf(change), ""), 100_000, false)
        }
        assertEquals(rows.map { it.sent.id }, sent)
        assertNull(FullTidy.read(row, profile))
        assertEquals("已完成 ${estimate.windows.size}/${estimate.windows.size} 批", row.getJSONObject(profile.resultField).getString("message"))
        val reopened = JSONObject(row.toString())
        assertEquals(20L, MemoryStorage.book(reopened).facts.values.single().messageId)
        assertEquals(18_342L, MemoryStorage.book(reopened).facts.values.single().time)
        val processed = MemoryStorage.processed(reopened, profile)
        assertEquals(18_342, processed.count)
        assertFalse(processed.lowerBound)
        assertEquals(0, MemoryStorage.processed(reopened, style).count)
        for (limit in listOf(100, 300)) {
            val ids = choices.recentIds(limit)
            val confirmation = requireNotNull(processed.repeatConfirmation(ids, null))
            assertNull(processed.repeatConfirmation(ids, confirmation))
            assertNull(processed.repeatConfirmation(ids + 50_000L, null))
            for (changed in listOf((1L..limit.toLong()).toList(), ids + 50_000L)) {
                assertThrows(IllegalStateException::class.java) { processed.repeatConfirmation(changed, confirmation) }
            }
        }
        processed.record(sent)
        assertEquals(18_342, processed.count)
    }

    @Test fun legacyQueueReceiptsAndSeenIdsAreCountedOnceAndNeverInferredFromTheCursor() {
        val row = JSONObject().put("seenRecent", JSONArray(listOf(3, 6))).put("processedUpTo", 100)
            .put(profile.queueField, ConversationQueue(receipts = mapOf(1L to 0L, 3L to 0L)).json())
            .put(style.queueField, ConversationQueue(receipts = mapOf(5L to 0L)).json())
        val before = row.toString()
        assertEquals(setOf(1L, 3L, 6L), MemoryStorage.processed(row, profile).through(100))
        assertEquals(setOf(5L), MemoryStorage.processed(row, style).through(100))
        assertEquals(before, row.toString())
        MemoryStorage.applyProfileBatch(row, emptyList(), listOf(3L, 7L), 10, false)
        assertEquals(4, MemoryStorage.processed(JSONObject(row.toString()), profile).count)
        MemoryStorage.clearTrack(row, profile)
        assertEquals(0, MemoryStorage.processed(row, profile).count)
        assertEquals(1, MemoryStorage.processed(row, style).count)
    }

    @Test fun recentPlanKeepsItsConfirmedIdsWhenAnEarlierAutomaticReservationFinishes() {
        val row = JSONObject()
        val ids = setOf(100L, 102L, 104L)
        val windows = listOf(TidyWindow.of(ids.sorted()))
        FullTidy.start(row, style, windows, emptySet(), false, 0, 0, 1, selectedIds = ids)
        val plan = requireNotNull(FullTidy.read(JSONObject(row.toString()), style))
        val history = (90L..110L).map(::own)
        val work = requireNotNull(plan.selection(ConversationQueue(), history))
        assertEquals(ids, work.batch(20, style).messages().map { it.id }.toSet())
        assertFalse(plan.fromStart)
    }
}
