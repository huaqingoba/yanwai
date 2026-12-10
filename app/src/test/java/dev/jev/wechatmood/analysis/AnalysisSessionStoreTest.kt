package dev.jev.wechatmood.analysis

import dev.jev.wechatmood.core.*
import dev.jev.wechatmood.reply.*
import kotlinx.coroutines.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class AnalysisSessionStoreTest {
    private val config = ReplySettings.fromInput("https://example.test/v1", "key", "model")
    private val assistant = """{ "emotion":"平静", "intent":"可能是确认", "concern":"时间", "tone":"平和" }"""
    private val answer = JSONObject().put("choices", JSONArray().put(JSONObject().put("finish_reason", "stop")
        .put("message", JSONObject().put("content", assistant)))).toString()
    private val first = AnalysisInput("周六吗？", "friend", listOf(ContextMessage("我", "好啊\n“周末”", 1000, 10)),
        messageId = 11, createdAt = 2000, zoneId = "UTC", accountScope = "account-a",
        background = ContactBackground("旧同学", "1"))
    private fun next(last: AnalysisInput, id: Long = last.messageId + 1, text: String = "新消息$id") =
        last.copy(text = text, messageId = id, createdAt = last.createdAt + 2000,
            context = last.context + ContextMessage(last.speaker, last.text, last.createdAt, last.messageId, quoted = last.quoted))
    private fun full(input: AnalysisInput, cfg: ReplySettings = config, emotion: Boolean = true) =
        if (emotion) LlmEmotionProtocol.payload(input, cfg) else IntentProtocol.payload(input, cfg)

    private suspend fun request(store: AnalysisSessionStore, input: AnalysisInput, cfg: ReplySettings = config,
        original: JSONObject = full(input, cfg), body: String = answer): JSONObject {
        val sent = mutableListOf<JSONObject>()
        assertEquals(body, store.exchange(input, cfg, original, true, true, { true }) { sent += it; body })
        return sent.single()
    }

    @Test fun bothRoutesUseOriginalHttpBytesWhenDisabledOrColdAndAppendOnlyNewEvidenceOnHit() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val cfg = ReplySettings.fromInput(server.url("/v1").toString(), "test", "model", ThinkingEffort.HIGH)
            val client = ReplyHttpClient(recordUsage = { _, _ -> })
            for (emotion in listOf(true, false)) {
                val store = AnalysisSessionStore()
                val second = next(first, 13).let { it.copy(context = it.context + ContextMessage("我", "三点", 3000, 12)) }
                suspend fun wire(input: AnalysisInput, enabled: Boolean?): ByteArray {
                    val original = full(input, cfg, emotion)
                    server.enqueue(MockResponse().setBody(answer))
                    suspend fun send(p: JSONObject) = client.request(cfg, p) { it }
                    val result = if (enabled == null) send(original)
                        else store.exchange(input, cfg, original, enabled, emotion, { true }, ::send)
                    assertEquals(answer, result)
                    return server.takeRequest(2, TimeUnit.SECONDS)!!.body.readByteArray()
                }
                // Control is the unmodified protocol, passed straight to the same production HTTP client.
                val original1 = wire(first, null)
                val original2 = wire(second, null)
                assertArrayEquals(original1, wire(first, false))
                assertArrayEquals(original2, wire(second, false))
                assertArrayEquals(original1, wire(first, true))
                assertArrayEquals(original2, wire(second, false)) // Warm, but disabled for this request.
                val continued = JSONObject(wire(second, true).decodeToString()).getJSONArray("messages")
                val prior = JSONObject(original1.decodeToString()).getJSONArray("messages")
                assertEquals(4, continued.length())
                for (i in 0 until prior.length())
                    assertArrayEquals(prior.getJSONObject(i).toString().toByteArray(), continued.getJSONObject(i).toString().toByteArray())
                assertEquals(assistant, continued.getJSONObject(2).getString("content"))
                val delta = JSONObject(continued.getJSONObject(3).getString("content"))
                assertEquals(13L, delta.getLong("message_id"))
                assertEquals(11L, delta.getLong("previous_target_id"))
                assertEquals(1, delta.getJSONArray("new_context").length())
                assertEquals(12L, delta.getJSONArray("new_context").getJSONObject(0).getLong("message_id"))
                assertFalse(delta.has("context") || delta.has("time_note") || delta.has("contact_background"))
                assertTrue(delta.toString().length < JSONObject(original2.decodeToString()).getJSONArray("messages")
                    .getJSONObject(1).getString("content").length)
                val third = next(second)
                val more = JSONObject(wire(third, true).decodeToString()).getJSONArray("messages")
                assertEquals(6, more.length())
                for (i in 0 until continued.length())
                    assertEquals(continued.getJSONObject(i).toString(), more.getJSONObject(i).toString())
                assertFalse(JSONObject(more.getJSONObject(5).getString("content")).has("new_context"))
                val other = next(third).copy(talker = "other")
                assertArrayEquals(wire(other, null), wire(other, true))
            }
        }
    }

    @Test fun scopePromptHistoryOrChronologyChangesSendTheOriginalObject() = runBlocking {
        val second = next(first)
        suspend fun miss(input: AnalysisInput = second, cfg: ReplySettings = config, payload: JSONObject = full(input, cfg)) {
            val store = AnalysisSessionStore()
            request(store, first)
            val bytes = payload.toString().toByteArray()
            assertSame(payload, request(store, input, cfg, payload))
            assertArrayEquals(bytes, payload.toString().toByteArray())
        }
        miss(second.copy(talker = "other"))
        miss(second.copy(accountScope = "account-b"))
        miss(second.copy(background = ContactBackground("已更改", "1")))
        miss(second.copy(zoneId = "Asia/Shanghai"))
        miss(cfg = ReplySettings.fromInput(config.endpoint, "key", "model-b"))
        miss(cfg = ReplySettings.fromInput("https://other.test/v1", "key", config.model))
        miss(cfg = ReplySettings.fromInput(config.endpoint, "other", config.model))
        miss(payload = full(second).apply { getJSONArray("messages").getJSONObject(0).put("content", "不同的提示词") })
        miss(payload = full(second, emotion = false))
        miss(second.copy(context = second.context.map { if (it.messageId == 10L) it.copy(text = "已改写") else it }))
        miss(second.copy(context = emptyList()))
        miss(second.copy(context = second.context.take(1)))
        miss(second.copy(context = listOf(second.context.last().copy(messageId = 0))))
        miss(second.copy(context = second.context + ContextMessage("我", "重复 ID", 3000, 11)))
        miss(second.copy(messageId = first.messageId))
        miss(second.copy(messageId = 9))
        miss(second.copy(createdAt = first.createdAt - 1))
    }

    @Test fun rollingWindowKeepsContinuousTimeBlocksAndSpeakerTurns() = runBlocking {
        val store = AnalysisSessionStore()
        val late = first.copy(createdAt = first.createdAt + 3 * 60 * 60_000L)
        val page = next(late).copy(context = listOf(ContextMessage(late.speaker, late.text, late.createdAt, late.messageId)))
        val original = JSONObject(request(store, late).getJSONArray("messages").getJSONObject(1).getString("content"))
        val delta = JSONObject(request(store, page).getJSONArray("messages").getJSONObject(3).getString("content"))
        assertEquals(1, delta.getInt("time_block"))
        assertEquals(original.getInt("speaker_turn"), delta.getInt("speaker_turn"))
        assertFalse(delta.has("new_context"))
    }

    @Test fun ttlTurnLimitAndLruAllStartANewFullRequest() = runBlocking {
        var clock = 100L
        val store = AnalysisSessionStore(maxSessions = 1, maxTurns = 2, ttlMs = 10) { clock }
        suspend fun count(input: AnalysisInput) = request(store, input).getJSONArray("messages").length()
        val second = next(first)
        val third = next(second)
        assertEquals(2, count(first))
        clock += 10
        assertEquals(4, count(second))
        assertEquals(2, count(third))
        clock += 11
        assertEquals(2, count(next(third)))
        assertEquals(2, count(first.copy(talker = "other")))
        assertEquals(2, count(next(next(third))))
    }

    @Test fun failedOrIncompleteContinuationFallsBackOnceAndReseedsBothRoutes() = runBlocking {
        val second = next(first)
        for (emotion in listOf(true, false)) for (transportFailure in listOf(false, true)) {
            val store = AnalysisSessionStore()
            store.exchange(first, config, full(first, emotion = emotion), true, emotion, { true }) { answer }
            val original = full(second, emotion = emotion)
            val requests = mutableListOf<JSONObject>()
            val body = store.exchange(second, config, original, true, emotion, { true }) { p ->
                requests += p
                if (requests.size == 1) {
                    if (transportFailure) error("continuation rejected")
                    "{}"
                } else answer
            }
            assertEquals(answer, body)
            assertEquals(listOf(4, 2), requests.map { it.getJSONArray("messages").length() })
            assertSame(original, requests.last())
            val third = next(second)
            store.exchange(third, config, full(third, emotion = emotion), true, emotion, { true }) {
                assertEquals(4, it.getJSONArray("messages").length()); answer
            }
        }
    }

    @Test fun malformedCacheInputOrUnsavableResponseStillReturnsSingleTurnResult() = runBlocking {
        val store = AnalysisSessionStore()
        val malformed = JSONObject().put("unexpected", true)
        assertSame(malformed, request(store, first, original = malformed))
        request(store, first, body = "{}")
        assertEquals(2, request(store, next(first)).getJSONArray("messages").length())
        val failingClock = AnalysisSessionStore(now = { error("clock unavailable") })
        assertEquals(2, request(failingClock, first).getJSONArray("messages").length())
    }

    @Test fun cancellationNeverRetriesAndInvalidatedWorkCannotRecreateAPrefix() = runBlocking {
        val store = AnalysisSessionStore()
        request(store, first)
        val second = next(first)
        var calls = 0
        try {
            store.exchange(second, config, full(second), true, true, { true }) { calls++; throw CancellationException() }
            fail("expected cancellation")
        } catch (_: CancellationException) { assertEquals(1, calls) }
        for (clearAll in listOf(false, true)) {
            val release = CompletableDeferred<Unit>()
            val underway = launch(start = CoroutineStart.UNDISPATCHED) {
                store.exchange(second, config, full(second), true, true, { true }) { release.await(); answer }
            }
            if (clearAll) store.clear() else store.invalidateConversation(first.talker)
            release.complete(Unit)
            underway.join()
            assertEquals(2, request(store, next(second)).getJSONArray("messages").length())
        }
    }

    @Test fun outOfOrderCompletionsKeepTheNewerPrefix() = runBlocking {
        val store = AnalysisSessionStore()
        val release = CompletableDeferred<Unit>()
        val delayed = launch(start = CoroutineStart.UNDISPATCHED) {
            store.exchange(first, config, full(first), true, true, { true }) { release.await(); answer }
        }
        val second = next(first)
        val newer = request(store, second).getJSONArray("messages")
        release.complete(Unit)
        delayed.join()
        val continued = request(store, next(second)).getJSONArray("messages")
        assertEquals(4, continued.length())
        assertEquals(newer.getJSONObject(1).getString("content"), continued.getJSONObject(1).getString("content"))
    }

    @Test fun fullRetryAfterInvalidationReturnsItsResultWithoutRevivingTheOldSlot() = runBlocking {
        val store = AnalysisSessionStore()
        request(store, first)
        val second = next(first)
        val body = store.exchange(second, config, full(second), true, true, { true }) { payload ->
            if (payload.getJSONArray("messages").length() == 4) {
                store.invalidateConversation(first.talker)
                error("rejected after invalidation")
            }
            answer
        }
        assertEquals(answer, body)
        assertEquals(2, request(store, next(second)).getJSONArray("messages").length())
    }

    @Test fun legacySettingsDefaultOffAndTogglingRevokesInFlightSessions() {
        assertFalse(EmotionSettings.load { null }.reuseContext)
        val enabled = EmotionSettings.load { if (it == EmotionSettings.KEY_REUSE_CONTEXT) "true" else null }
        assertTrue(enabled.reuseContext)
        fun settings(revision: Long, emotion: EmotionSettings) =
            RuntimeSettings(revision, false, ApiSettings.fromInput(ApiSettings.DEFAULT_ENDPOINT, ""), "same", emotion = emotion)
        val off = settings(1, EmotionSettings())
        val on = settings(2, enabled)
        assertEquals(off.analysisFingerprint(), on.analysisFingerprint())
        var resets = 0
        val session = SettingsSession { resets++ }
        session.accept(off)
        session.accept(on)
        session.accept(settings(3, EmotionSettings()))
        assertEquals(3, resets)
    }
}
