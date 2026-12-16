package dev.jev.wechatmood.analysis

import dev.jev.wechatmood.core.AnalysisInput
import dev.jev.wechatmood.core.ContextMessage
import dev.jev.wechatmood.core.IntentSettings
import dev.jev.wechatmood.reply.ReplySettings
import dev.jev.wechatmood.reply.ThinkingEffort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class IntentAnalysisTest {
    private val input = AnalysisInput("睡吧睡吧", "friend", listOf(ContextMessage("我", "累了一天，躺下了。")))
    private val llm = ReplySettings.fromInput("https://example.com/v1", "secret", "model", ThinkingEffort.HIGH)
    private val body = """{"emotion":"疲惫","probabilities":{"疲惫":0.8,"平静":0.2},"intent":"可能想休息","concern":"可能在意休息","tone":"文字表达疲惫"}"""
    private fun response(content: String = body, finish: String = "stop") = JSONObject().put("choices", JSONArray()
        .put(JSONObject().put("finish_reason", finish).put("message", JSONObject().put("content", content)))).toString()

    @Test fun analysisAndEmotionAreReturnedByOneRequestUsingAnalysisEffort() = runBlocking {
        var calls = 0
        val mood = IntentAnalysis.analyze(input, IntentSettings(llm), { settings, payload ->
            calls++
            assertEquals("model", settings.model)
            assertEquals(ThinkingEffort.HIGH, settings.effort)
            assertEquals("high", payload.getString("reasoning_effort"))
            val evidence = JSONObject(payload.getJSONArray("messages").getJSONObject(1).getString("content"))
            assertEquals(input.text, evidence.getString("message"))
            assertEquals(1, evidence.getJSONArray("context").length())
            response()
        })
        assertEquals(1, calls)
        assertFalse(mood.intentFailed)
        assertEquals(80, mood.distribution.single { it.label == "疲惫" }.percent)
        assertTrue(mood.detail.contains("可能在意：可能在意休息"))
        assertTrue(mood.detail.endsWith("仅供参考"))
    }

    @Test fun unconfiguredAnalysisModelFailsBeforeAnyRequest() = runBlocking {
        var calls = 0
        val error = runCatching {
            IntentAnalysis.analyze(input, IntentSettings(), { _, _ -> calls++; response() })
        }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        assertEquals(0, calls)
    }

    @Test fun cancellationPropagatesWithoutASecondRequest() = runBlocking {
        var calls = 0
        try {
            IntentAnalysis.analyze(input, IntentSettings(llm), { _, _ ->
                calls++
                throw CancellationException("left page")
            })
            fail("must cancel")
        } catch (_: CancellationException) { }
        assertEquals(1, calls)
    }

    @Test fun malformedAndTruncatedResultsRemainRetryableInsteadOfInventingFields() {
        for (value in listOf("{}", response(body, "length"), response(body.replace("可能想休息", "")))) {
            val mood = LlmEmotionProtocol.parse(value)
            assertTrue(mood.intentFailed)
            assertTrue(mood.detail.contains("点击卡片重试"))
        }
        assertEquals("可能想休息", IntentProtocol.parse(response(body)).intent)
    }
}
