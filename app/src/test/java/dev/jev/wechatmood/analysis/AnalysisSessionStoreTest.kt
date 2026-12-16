package dev.jev.wechatmood.analysis

import dev.jev.wechatmood.core.*
import dev.jev.wechatmood.reply.ReplySettings
import dev.jev.wechatmood.reply.ThinkingEffort
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AnalysisSessionStoreTest {
    private val config = ReplySettings.fromInput("https://example.test/v1", "key", "model", ThinkingEffort.HIGH)
    private val answer = JSONObject().put("choices", JSONArray().put(JSONObject().put("finish_reason", "stop")
        .put("message", JSONObject().put("content", """{"emotion":"平静","probabilities":{"平静":1},"intent":"可能在确认","concern":"无法判断","tone":"表达平和"}""")))).toString()
    private val first = AnalysisInput("周六吗？", "friend", messageId = 11, createdAt = 2000,
        zoneId = "UTC", accountScope = "account-a")
    private val second = first.copy(text = "三点见", messageId = 12, createdAt = 3000,
        context = listOf(ContextMessage("对方", first.text, first.createdAt, first.messageId)))
    private fun payload(input: AnalysisInput) = LlmEmotionProtocol.payload(input, config)

    @Test fun successfulTurnsReuseTheExactAssistantPrefixAndSendOnlyTheNewTarget() = runBlocking {
        val store = AnalysisSessionStore()
        val sent = mutableListOf<JSONObject>()
        store.exchange(first, config, payload(first), true, { true }) { sent += it; answer }
        store.exchange(second, config, payload(second), true, { true }) { sent += it; answer }
        assertEquals(2, sent.size)
        assertEquals(2, sent[0].getJSONArray("messages").length())
        val continued = sent[1].getJSONArray("messages")
        assertEquals(4, continued.length())
        assertEquals("assistant", continued.getJSONObject(2).getString("role"))
        val next = JSONObject(continued.getJSONObject(3).getString("content"))
        assertTrue(next.getBoolean("continuation"))
        assertEquals(11L, next.getLong("previous_target_id"))
        assertEquals("high", sent[1].getString("reasoning_effort"))
    }

    @Test fun imageRequestsBypassTextSessionAndCancellationIsNotRetried() = runBlocking {
        val store = AnalysisSessionStore()
        val visual = second.copy(imageKey = "image-key", imageDataUri = "data:image/jpeg;base64,AA==")
        val original = payload(visual)
        var calls = 0
        store.exchange(visual, config, original, true, { true }) { sent ->
            calls++
            assertSame(original, sent)
            answer
        }
        assertEquals(1, calls)
        try {
            store.exchange(second, config, payload(second), true, { true }) {
                calls++
                throw kotlinx.coroutines.CancellationException("cancelled")
            }
            fail("cancellation must propagate")
        } catch (_: kotlinx.coroutines.CancellationException) { }
        assertEquals(2, calls)
    }
}
