package dev.jev.wechatmood.report

import dev.jev.wechatmood.memory.MemoryFact
import dev.jev.wechatmood.reply.ReplyFailureKind
import dev.jev.wechatmood.reply.ReplyHttpClient
import dev.jev.wechatmood.reply.ReplyMessage
import dev.jev.wechatmood.reply.ReplyRequestFailure
import dev.jev.wechatmood.reply.ReplySettings
import dev.jev.wechatmood.usage.ChatKind
import dev.jev.wechatmood.usage.UsageScope
import dev.jev.wechatmood.voice.VoiceSource
import dev.jev.wechatmood.voice.VoiceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.StringWriter
import java.util.concurrent.TimeUnit

class ReportBackgroundTest {
    @get:Rule val temp = TemporaryFolder()
    private val first = 9007199254740993L
    private fun input(n: Int): ReportInput {
        val messages = (0 until n).map { ReplyMessage(first + it, if (it % 2 == 0) "我" else "林", 1000L + it, "聊天原文$it") }
        return ReportInput(ReportSample("friend", ReportRange.fixed.last(), n, messages),
            UsageScope(ChatKind.PRIVATE, "verified-account-and-contact", "林", "关系分析报告"))
    }

    private fun response(id: Long): MockResponse {
        val reasons = JSONObject()
        val result = JSONObject().put("insufficient_reasons", reasons)
        for (key in listOf("initiative", "beloved", "cold", "symmetry", "power", "attachment", "sternberg", "danger", "advice")) {
            result.put(key, JSONObject.NULL)
            reasons.put(key, "双方没有就后续计划给出可以核对的回应")
        }
        result.put("summary", JSONObject().put("text", "双方在核对时间").put("evidence_ids", JSONArray().put(id.toString())))
        val choice = JSONObject().put("finish_reason", "stop")
            .put("message", JSONObject().put("content", result.toString()))
        return MockResponse().setBody(JSONObject().put("choices", JSONArray().put(choice)).toString())
    }

    private fun config(server: MockWebServer) = ReplySettings.fromInput(server.url("/v1").toString(), "test-key", "chat-model")
    private fun client() = ReplyHttpClient(recordUsage = { _, _ -> })
    private fun modelInput(server: MockWebServer): JSONObject {
        val request = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        val messages = JSONObject(request.body.readUtf8()).getJSONArray("messages")
        return JSONObject(messages.getJSONObject(1).getString("content"))
    }

    @Test fun snapshotRoundTripKeepsExactIdsAndOmitsRawVoiceAndCredentials() {
        val original = input(3).copy(profileContext = listOf(
            MemoryFact("爱好", "喜欢散步", "隐私引用不随报告快照传输", "对方", 99, 1002)))
        val (text, waiting, ready) = original.sample.messages
        val voice = VoiceSource("friend", waiting.id, waiting.time, 0, "private-file-token")
        val sample = original.sample.copy(range = requireNotNull(ReportRange.custom("3")), messages = listOf(
            text.copy(text = "原文".repeat(260000)), waiting.copy(text = "private-audio", voice = voice, voiceState = VoiceState.WAITING),
            ready.copy(text = "周六见", voice = voice.copy(id = ready.id), voiceState = VoiceState.READY)))
        val encoded = StringWriter().also(original.copy(sample = sample)::writeTo).toString()
        assertTrue(encoded.toByteArray().size > 1024 * 1024)
        assertFalse(encoded.contains("private-file-token") || encoded.contains("private-audio") || encoded.contains("api_key"))
        val restored = ReportInput.readFrom(encoded.reader().buffered())
        assertEquals(original.usage, restored.usage)
        assertEquals(original.profileContext.map { it.topic to it.text }, restored.profileContext.map { it.topic to it.text })
        assertEquals("林", restored.contact)
        assertEquals("custom", restored.sample.range.key)
        assertEquals(sample.messages.map { it.id }, restored.sample.messages.map { it.id })
        assertEquals(ReportAnalyzer.evidence(sample.messages).toString(), ReportAnalyzer.evidence(restored.sample.messages).toString())
    }

    @Test fun reportArchiveContextIsCutOffByMessageTimeAndNeverAddsEvidenceIds() {
        val start = 1_700_000_000_000L
        val selection = input(10).sample.copy(messages = input(10).sample.messages.mapIndexed { index, message ->
            message.copy(time = start + index)
        })
        val cutoff = selection.messages.last().time
        val facts = listOf(
            MemoryFact("称呼", "旧称呼", "", "对方", 100, cutoff - 1),
            MemoryFact("称呼", "范围之后的新称呼", "", "对方", 101, cutoff + 1),
            MemoryFact("普通信息", "过期背景", "", "对方", 102,
                cutoff - 90L * 24 * 60 * 60 * 1000))
        val payload = ReportAnalyzer.payload(selection, ReplySettings.empty(), facts)
        val messages = payload.getJSONArray("messages")
        val user = JSONObject(messages.getJSONObject(1).getString("content"))
        val history = user.getJSONArray("historical_profile_context")
        assertEquals(1, history.length())
        assertEquals("旧称呼", history.getJSONObject(0).getString("text"))
        assertFalse(history.toString().contains("范围之后") || history.toString().contains("过期背景"))
        assertFalse(history.getJSONObject(0).has("id") || history.getJSONObject(0).has("evidence_ids"))
        assertTrue(messages.getJSONObject(0).getString("content").contains("只能以 messages 为依据"))
    }

    @Test fun cancellingInFlightResumesOnlyTheUnfinishedBatchAndSynthesis() = runBlocking {
        val request = input(301)
        val work = ReportWork(temp.newFolder())
        ReportWork.write(work.input, request::writeTo)
        MockWebServer().use { server ->
            server.enqueue(response(first))
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val settings = config(server)
            val worker = launch(Dispatchers.IO) { work.generate(request, settings, client(), ReportWork::write) }
            assertEquals(150, modelInput(server).getJSONArray("messages").length())
            val second = modelInput(server)
            assertEquals(151, second.getJSONArray("messages").length())
            worker.cancelAndJoin()
            assertFalse(work.result.exists())
            assertEquals(1, work.completed(301))

            val restored = ReportWork(work.dir)
            server.enqueue(response(first + 150))
            server.enqueue(response(first))
            val read = restored.input.bufferedReader().use(ReportInput::readFrom)
            restored.generate(read, settings, client(), ReportWork::write)
            assertEquals(second.toString(), modelInput(server).toString())
            val synthesis = modelInput(server)
            assertEquals(2, synthesis.getJSONArray("batches").length())
            assertEquals(setOf(first.toString(), (first + 150).toString()), synthesis.getJSONObject("speakers").keys().asSequence().toSet())
            assertFalse(synthesis.toString().contains("聊天原文"))
            assertEquals(301, JSONObject(restored.result.readText()).getInt("actual_count"))
            val savedEvidence = JSONObject(restored.result.readText()).getJSONObject("evidence_messages")
            assertEquals(setOf(first.toString()), savedEvidence.keys().asSequence().toSet())
            assertEquals("聊天原文0", savedEvidence.getJSONObject(first.toString()).getString("text"))
            val statistics = JSONObject(restored.result.readText()).getJSONObject("local_statistics")
            assertEquals(301, statistics.getInt("total"))
            assertEquals(151, statistics.getInt("self"))
            assertEquals(150, statistics.getInt("other"))
            assertEquals(2, restored.completed(301))
            restored.generate(read, settings, client()) { _, _ -> fail("A saved result was regenerated") }
            assertEquals(4, server.requestCount)
        }
    }

    @Test fun failedSynthesisRejectsUncitedIdsAndRetriesWithoutReplayingBatches() {
        val request = input(301)
        val work = ReportWork(temp.newFolder())
        MockWebServer().use { server ->
            server.enqueue(response(first))
            server.enqueue(response(first + 150))
            // Belongs to the chat, but no batch supplied it to either synthesis attempt.
            repeat(2) { server.enqueue(response(first + 1)) }
            val settings = config(server)
            val error = assertThrows(ReplyRequestFailure::class.java) {
                runBlocking { work.generate(request, settings, client(), ReportWork::write) }
            }
            assertEquals(ReplyFailureKind.REPORT_VALIDATION, error.kind)
            assertEquals(1, error.retryCount)
            assertTrue(error.message.orEmpty().contains("summary.evidence_ids"))
            assertEquals(2, work.completed(301))
            assertFalse(work.result.exists())
            server.enqueue(response(first + 150))
            runBlocking { ReportWork(work.dir).generate(request, settings, client(), ReportWork::write) }
            assertEquals(5, server.requestCount)
            assertEquals((first + 150).toString(), JSONObject(work.result.readText())
                .getJSONObject("summary").getJSONArray("evidence_ids").getString(0))
            val savedEvidence = JSONObject(work.result.readText()).getJSONObject("evidence_messages")
            assertEquals(setOf((first + 150).toString()), savedEvidence.keys().asSequence().toSet())
            assertEquals("聊天原文150", savedEvidence.getJSONObject((first + 150).toString()).getString("text"))
        }
    }

    @Test fun malformedSecondBatchPreservesFirstCheckpointAndResumeSkipsItWhileRegenerateStartsAtFirst() = runBlocking {
        val request = input(301)
        val work = ReportWork(temp.newFolder())
        ReportWork.write(work.input, request::writeTo)
        var checkpoints = 0
        MockWebServer().use { server ->
            server.enqueue(response(first))
            repeat(2) {
                server.enqueue(MockResponse().setBody("{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"{invalid}\"}}]}"))
            }
            val error = try {
                work.generate(request, config(server), client()) { file, json -> ReportWork.write(file, json); checkpoints++ }
                error("malformed batch accepted")
            } catch (e: ReplyRequestFailure) { e }
            assertEquals(ReplyFailureKind.REPORT_JSON, error.kind)
            assertEquals(1, checkpoints)
            assertEquals(1, work.completed(301))
            assertFalse(work.result.exists())
            modelInput(server)
            val failedBatch = modelInput(server)
            assertEquals(failedBatch.toString(), modelInput(server).toString())
            val retained = File(work.dir, "batch-0.json").readText()

            server.enqueue(response(first + 150))
            server.enqueue(response(first))
            val resumed = ReportWork(work.dir)
            resumed.generate(resumed.input.bufferedReader().use(ReportInput::readFrom), config(server), client(), ReportWork::write)
            assertEquals(failedBatch.toString(), modelInput(server).toString())
            assertEquals(2, modelInput(server).getJSONArray("batches").length())
            assertEquals(retained, File(work.dir, "batch-0.json").readText())

            val regenerated = ReportWork(temp.newFolder())
            server.enqueue(response(first))
            server.enqueue(response(first + 150))
            server.enqueue(response(first))
            regenerated.generate(request, config(server), client(), ReportWork::write)
            val fromStart = modelInput(server).getJSONArray("messages")
            assertEquals(first.toString(), fromStart.getJSONObject(0).getString("id"))
            assertEquals(150, fromStart.length())
            assertEquals(8, server.requestCount)
        }
    }

    @Test fun savedShortReportCanBePublishedTwiceWithoutNetworkOrDuplicateHistory() = runBlocking {
        val request = input(9)
        val work = ReportWork(temp.newFolder())
        val noHttp = ReplyHttpClient(Call.Factory { error("unexpected upload") })
        work.generate(request, ReplySettings.empty(), noHttp, ReportWork::write)
        val files = temp.newFolder()
        val hash = "a".repeat(64)
        val id = ReportStore.receive(files, hash, work.result.readText())
        ReportWork(work.dir).generate(request, ReplySettings.empty(), noHttp) { _, _ -> fail("unexpected write") }
        assertEquals(id, ReportStore.receive(files, hash, work.result.readText()))
        assertEquals(9, ReportStore.list(files).single().count)
        assertEquals(1, work.completed(9))
    }

    @Test fun handoffKeepsTheFrozenChatAfterTheHostActivityPauses() {
        // Android/Xposed supplies the adapter. Its pause hook invalidates the UI epoch on a normal app switch.
        val root = File("src/main/java/dev/jev/wechatmood")
        val pause = File(root, "hook/MessageSniffer.kt").readText().substringAfter("fun pause(activity: Activity)")
            .substringBefore("fun refresh()")
        assertTrue(pause.contains("resetAccountScope()"))
        val submission = File(root, "report/ReportSubmission.kt").readText()
        assertTrue(submission.contains("MessageSniffer.reportAnchor(talker)"))
        val afterFreeze = submission.substringAfter("MessageSniffer.reportAnchor(talker)")
        assertTrue(afterFreeze.contains("ReplyDatabaseHistory.reportHistory(anchor)") && afterFreeze.contains("source.read(range)"))
        assertFalse(afterFreeze.contains("pendingAccountScope()") || afterFreeze.contains("currentReplyTalker()"))
        assertTrue(afterFreeze.contains("ReportJobBridge.submit(app, owner, ticket"))
        assertNotEquals(ReportJobBridge.owner("account-a", "friend"), ReportJobBridge.owner("account-b", "friend"))
        assertNotEquals(ReportJobBridge.owner(null, "friend"), ReportJobBridge.owner(null, "other"))
    }

    @Test fun staleCancelCannotAffectAResumedOrReplacedRun() {
        val old = ReportRun(7, 7, ReportPhase.ACTIVE, "friend", "林", 301, "model-destination")
        val cancelled = ReportRun.read(old.copy(phase = ReportPhase.CANCELLED).json())
        val resumed = cancelled.copy(id = 8, phase = ReportPhase.ACTIVE)
        assertTrue(old.accepts(7))
        assertFalse(cancelled.accepts(7))
        assertEquals(old.draft, resumed.draft)
        assertFalse(resumed.accepts(7))
        assertTrue(resumed.accepts(8))
        assertFalse(resumed.copy(id = 9, draft = 9).accepts(8))
    }

    @Test fun openingAnOlderReportOrAnotherContactPreservesTheLatestUnreadMarker() {
        val latest = ReportId("a".repeat(64), 12)
        val older = latest.copy(stamp = 11)
        val other = ReportId("b".repeat(64), 12)
        val prefs = mapOf("unread.ownerA" to ReportJobs.marker(latest), "unread.ownerB" to ReportJobs.marker(other),
            "job.ownerA" to ReportJobs.marker(latest))
        assertTrue(ReportJobs.readMarkers(prefs, older).isEmpty())
        assertEquals(setOf("unread.ownerA"), ReportJobs.readMarkers(prefs, latest))
        assertEquals(setOf("unread.ownerB"), ReportJobs.readMarkers(prefs, other))
    }

    @Test fun expeditedQuotaFallsBackOnceAndPreAndroid12UsesOnlyRegularJobs() {
        fun attempts(sdk: Int, accepted: Boolean?): Pair<Boolean, List<Boolean>> {
            val calls = mutableListOf<Boolean>()
            val scheduled = ReportJobService.scheduleWithQuota(sdk) { expedited ->
                calls += expedited
                expedited == accepted
            }
            return scheduled to calls
        }
        assertEquals(true to listOf(true), attempts(35, true))
        assertEquals(true to listOf(true, false), attempts(31, false))
        assertEquals(false to listOf(true, false), attempts(35, null))
        assertEquals(true to listOf(false), attempts(28, false))
    }
}
