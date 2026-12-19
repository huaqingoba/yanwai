package dev.jev.wechatmood.analysis

import dev.jev.wechatmood.core.*
import dev.jev.wechatmood.reply.ReplySettings
import dev.jev.wechatmood.reply.ThinkingEffort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LlmEmotionTest {
    private val analysis = ReplySettings.fromInput("https://api.openai.com/v1", "fake-key", "gpt-5", ThinkingEffort.MEDIUM)
    private val input = AnalysisInput("明天再说吧", "wxid_fiction", background = dev.jev.wechatmood.reply.ContactBackground("虚构同事", "r1"))
    private val body = """{"choices":[{"finish_reason":"stop","message":{"content":"{\"emotion\":\"不明确\",\"probabilities\":{\"不明确\":1},\"intent\":\"可能想暂停\",\"concern\":\"无法判断\",\"tone\":\"信息不足\"}"}}]}"""
    private fun settings() = RuntimeSettings(1, false, "install", intent = IntentSettings(analysis))

    @Test fun emotionsAndIntentUseTheConfiguredAnalysisModelInOneRequest() = runBlocking {
        var calls = 0
        val snapshot = settings()
        assertTrue(snapshot.canAnalyze)
        val mood = AnalysisRouter.analyze(input, snapshot, { cfg, payload ->
            calls++
            assertEquals(analysis.endpoint, cfg.endpoint)
            assertEquals(analysis.model, cfg.model)
            assertEquals(ThinkingEffort.MEDIUM, cfg.effort)
            assertEquals("medium", payload.getString("reasoning_effort"))
            assertTrue(payload.toString().contains("虚构同事"))
            body
        })
        assertEquals(1, calls)
        assertEquals(100, mood.distribution.sumOf { it.percent })
        assertEquals(EmotionDistribution.labels.values.toList(), mood.distribution.map { it.label })
        assertTrue(mood.distribution.any { it.percent > 0 })
        assertTrue(mood.distribution.all { it.percent in 0..100 })
        assertFalse(mood.detail.contains("LLM 定性"))
        assertTrue(mood.detail.contains("可能在意："))
    }

    @Test fun incompleteResponsesRemainRetryableAndKeepAValidDistribution() {
        listOf("{}", body.replace("stop", "length"), body.replace("可能想暂停", "")).forEach { raw ->
            val mood = LlmEmotionProtocol.parse(raw)
            assertTrue(mood.intentFailed)
            assertEquals(100, mood.distribution.sumOf { it.percent })
        }
    }

    @Test fun analysisPromptIncludesRoutedVoiceStyleWithoutTreatingItAsProfile() {
        val payload = LlmEmotionProtocol.payload(input.copy(contactVoiceStyle = "习惯短句、少用感叹号"), analysis)
        val prompt = payload.getJSONArray("messages").getJSONObject(0).getString("content")
        assertTrue(prompt.contains("联系人表达口吻"))
        assertTrue(prompt.contains("习惯短句、少用感叹号"))
        assertFalse(prompt.contains("contact_voice_style"))
    }

    @Test fun contactProfileGuidanceNamesTheCorrectAnalysisTarget() {
        val chat = LlmEmotionProtocol.payload(input.copy(contactProfile = "{\"contact_memory\":[]}"), analysis)
            .getJSONArray("messages").getJSONObject(0).getString("content")
        val moments = LlmEmotionProtocol.payload(input.copy(talker = "moments:post", contactProfile = "{\"contact_memory\":[]}"), analysis)
            .getJSONArray("messages").getJSONObject(0).getString("content")
        assertTrue(chat.contains("目标消息发送者的当前心理"))
        assertTrue(moments.contains("本条朋友圈作者的当前心理"))
    }

    @Test fun cancellationPropagatesWithoutFallbackOrDuplicateRequest() = runBlocking {
        var calls = 0
        try {
            AnalysisRouter.analyze(input, settings(), { _, _ ->
                calls++
                throw CancellationException("cancel")
            })
            fail("must cancel")
        } catch (_: CancellationException) { }
        assertEquals(1, calls)
    }

    @Test fun changingOnlyDisplaySettingsDoesNotInvalidateModelResults() {
        val before = settings()
        val after = RuntimeSettings(2, false, "install", intent = IntentSettings(analysis),
            cardDisplay = CardDisplaySettings(false, false, false))
        assertTrue(before.sameAnalysis(after))
        assertEquals(before.analysisFingerprint(), after.analysisFingerprint())
    }
}
