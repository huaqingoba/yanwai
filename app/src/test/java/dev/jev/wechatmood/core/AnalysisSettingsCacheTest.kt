package dev.jev.wechatmood.core

import dev.jev.wechatmood.reply.*
import org.junit.Assert.*
import org.junit.Test

class AnalysisSettingsCacheTest {
    private fun analysis(effort: ThinkingEffort, key: String = "analysis-key") =
        ReplySettings.fromInput("https://example.test/v1", key, "analysis-model", effort)
    private fun runtime(revision: Long, intent: ReplySettings = analysis(ThinkingEffort.MINIMAL),
        replyEffort: ThinkingEffort = ThinkingEffort.MINIMAL, memoryEffort: ThinkingEffort = ThinkingEffort.MINIMAL,
        display: CardDisplaySettings = CardDisplaySettings()) = RuntimeSettings(revision, false, "install",
            reply = ReplySettings.fromInput("https://reply.test/v1", "reply-key", "reply-model", replyEffort),
            intent = IntentSettings(intent), cardDisplay = display, memoryEffort = memoryEffort)

    @Test fun changingReplyOrMemoryEffortDoesNotInvalidateAnalysisButAnalysisEffortDoes() {
        MoodStore.clear()
        try {
            var resets = 0
            val session = SettingsSession { resets++ }
            val before = runtime(1)
            session.accept(before)
            val key = AnalysisCacheKey.of(AnalysisInput("好", "alice", messageId = 1, createdAt = 1,
                accountScope = "a".repeat(64)), before)
            val mood = Mood("完整结果", 0.0, 0, "", "智能分析\n意图解析：安排\n可能在意：时间")
            MoodStore.complete(requireNotNull(MoodStore.acquire("cached")), mood)

            val replyChanged = runtime(2, replyEffort = ThinkingEffort.HIGH)
            assertEquals(SettingsAcceptance.ADOPTED, session.accept(replyChanged, fromProvider = false))
            assertEquals(key, AnalysisCacheKey.of(AnalysisInput("好", "alice", messageId = 1, createdAt = 1,
                accountScope = "a".repeat(64)), replyChanged))
            val memoryChanged = runtime(3, replyEffort = ThinkingEffort.HIGH, memoryEffort = ThinkingEffort.HIGH)
            session.accept(memoryChanged, fromProvider = false)
            assertSame(mood, MoodStore.get("cached"))
            assertEquals(1, resets)

            val analysisChanged = runtime(4, intent = analysis(ThinkingEffort.HIGH), replyEffort = ThinkingEffort.HIGH,
                memoryEffort = ThinkingEffort.HIGH)
            session.accept(analysisChanged, fromProvider = false)
            assertNull(MoodStore.get("cached"))
            assertEquals(2, resets)
        } finally { MoodStore.clear() }
    }

    @Test fun legacyAnalysisEffortFallsBackToReplyUntilAnIndependentValueExists() {
        val values = mutableMapOf(ReplySettings.KEY_THINKING_EFFORT to "HIGH")
        assertEquals(ThinkingEffort.HIGH, IntentSettings.load(values::get).llm.effort)
        values[IntentSettings.KEY_THINKING_EFFORT] = "LOW"
        assertEquals(ThinkingEffort.LOW, IntentSettings.load(values::get).llm.effort)
    }

    @Test fun analysisProfilesKeepTheirCredentialsAndEffortIndependent() {
        val values = mutableMapOf(ReplySettings.KEY_API_KEY to "private-reply", ReplySettings.KEY_MODEL to "reply-model",
            ReplySettings.KEY_THINKING_EFFORT to "HIGH")
        val settings = ReplySettings.fromInput("https://api.deepseek.com/v1", "intent-key", "intent-model", ThinkingEffort.LOW)
        values.putAll(IntentProfiles.valuesToSave(ReplyProvider.DEEPSEEK, settings, values::get))
        assertEquals("private-reply", values[ReplySettings.KEY_API_KEY])
        assertEquals("intent-key", IntentSettings.load(values::get).llm.apiKey)
        assertEquals(ThinkingEffort.LOW, IntentSettings.load(values::get).llm.effort)
        assertEquals(ThinkingEffort.HIGH, ReplySettings.readEffort(values::get))
    }
}
