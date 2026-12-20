package dev.jev.wechatmood.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class AnalysisInputKeyTest {
    @Test fun supplementChangesTheInMemoryKeyAndEmptyValueKeepsThePreviousKey() {
        val input = AnalysisInput("好", "friend", zoneId = "UTC")
        val previousKey = MoodStore.keyOf(
            text = input.text,
            talker = input.talker,
            context = input.context,
            messageId = input.messageId,
            speaker = input.speaker,
            createdAt = input.createdAt,
            coverage = input.coverage,
            zoneId = "${input.zoneId}|background:${input.background.revision}:${input.backgroundReady}|settings:${input.settingsFingerprint}",
        )
        assertEquals(previousKey, input.key)
        assertEquals(previousKey, input.copy(supplement = "").key)
        assertEquals(previousKey, input.copy(supplement = "  ").key)
        assertNotEquals(previousKey, input.copy(supplement = "这是背景").key)
        assertNotEquals(input.copy(supplement = "背景一").key, input.copy(supplement = "背景二").key)
    }
}
