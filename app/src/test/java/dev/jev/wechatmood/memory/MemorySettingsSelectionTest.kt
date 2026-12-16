package dev.jev.wechatmood.memory

import dev.jev.wechatmood.reply.ReplySettings
import dev.jev.wechatmood.reply.ThinkingEffort
import org.junit.Assert.*
import org.junit.Test

class MemorySettingsSelectionTest {
    private val replyValues = mapOf(
        ReplySettings.KEY_ENDPOINT to "https://reply.example/v1",
        ReplySettings.KEY_API_KEY to "reply-secret",
        ReplySettings.KEY_MODEL to "reply-model",
        ReplySettings.KEY_THINKING_EFFORT to "HIGH",
    )
    private val independent = mapOf(
        MemorySettings.KEY_ENDPOINT to "https://memory.example/v1",
        MemorySettings.KEY_API_KEY to "memory-secret",
        MemorySettings.KEY_MODEL to "memory-model",
        MemorySettings.KEY_THINKING_EFFORT to "LOW",
    )
    private val values = replyValues + independent

    @Test fun absentMemoryEffortDefaultsToTheExactLegacyReplyConfiguration() {
        val oldPath = ReplySettings.fromInput(replyValues.getValue(ReplySettings.KEY_ENDPOINT),
            replyValues.getValue(ReplySettings.KEY_API_KEY), replyValues.getValue(ReplySettings.KEY_MODEL), ThinkingEffort.HIGH)
        val selected = MemorySettings.settings(read = replyValues::get)
        assertEquals(oldPath.endpoint, selected.endpoint)
        assertEquals(oldPath.apiKey, selected.apiKey)
        assertEquals(oldPath.model, selected.model)
        assertEquals(oldPath.effort, selected.effort)
        assertEquals(oldPath.connectionFingerprint, selected.connectionFingerprint)
    }

    @Test fun configuredMemoryEffortOverridesReplyEffortWhenReusingItsConnection() {
        val selected = MemorySettings.settings(read = values::get)
        assertEquals("reply-model", selected.model)
        assertEquals(ThinkingEffort.LOW, selected.effort)
    }

    @Test fun disabledReuseUsesACompleteIndependentProfileAndHasItsOwnCacheIdentity() {
        val selected = MemorySettings.settings(false, values::get)
        assertEquals("https://memory.example/v1/chat/completions", selected.endpoint)
        assertEquals("memory-secret", selected.apiKey)
        assertEquals("memory-model", selected.model)
        assertEquals(ThinkingEffort.LOW, selected.effort)
        assertEquals("memory", selected.configurationScope)
        val reply = ReplySettings.fromInput(replyValues.getValue(ReplySettings.KEY_ENDPOINT),
            replyValues.getValue(ReplySettings.KEY_API_KEY), replyValues.getValue(ReplySettings.KEY_MODEL), ThinkingEffort.HIGH)
        assertNotEquals(reply.connectionFingerprint, selected.connectionFingerprint)
    }

    @Test fun disabledReuseWithEmptyOrPartialFieldsFallsBackAsOneReplyProfile() {
        for (partial in listOf(emptyMap(), mapOf(MemorySettings.KEY_ENDPOINT to independent.getValue(MemorySettings.KEY_ENDPOINT),
            MemorySettings.KEY_API_KEY to independent.getValue(MemorySettings.KEY_API_KEY)))) {
            val selected = MemorySettings.settings(false, (replyValues + partial)::get)
            assertEquals("reply-model", selected.model)
            assertEquals("reply-secret", selected.apiKey)
            assertEquals(ThinkingEffort.HIGH, selected.effort)
            assertEquals("reply", selected.configurationScope)
        }
    }

    @Test fun memoryProbeIsSyntheticAndDoesNotUseReplyGenerationOrTopicsPayloads() {
        val payload = MemoryModelProbe.payload(MemorySettings.settings(false, values::get))
        assertEquals("memory-model", payload.getString("model"))
        assertTrue(payload.getJSONArray("messages").getJSONObject(1).getString("content").contains("好呀，周末公园见"))
        assertFalse(payload.toString().contains("reply-secret"))
        assertFalse(payload.toString().contains("memory-secret"))
    }
}
