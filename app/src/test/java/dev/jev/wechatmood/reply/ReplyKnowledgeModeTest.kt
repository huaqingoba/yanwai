package dev.jev.wechatmood.reply

import org.junit.Assert.*
import org.junit.Test

class ReplyKnowledgeModeTest {
    @Test fun globalSelectionClearsOnlyChatOverridesAndAllChatsUseEachChosenMode() {
        val talkers = listOf("friend", "other", "family@chatroom")
        val prefs = mutableMapOf<String, Int>("unrelated" to 7, "reply_knowledge_mode_diagnostics" to 8)
        talkers.forEach { prefs[ReplyKnowledgeMode.chatKey(it)] = ReplyKnowledgeMode.TRIM_BOTH.id }
        for (mode in ReplyKnowledgeMode.entries) {
            ReplyKnowledgeMode.overrideKeys(prefs.keys).forEach(prefs::remove)
            prefs[ReplyKnowledgeMode.KEY] = mode.id
            talkers.forEach {
                assertEquals(mode, ChatKnowledgeMode.read(prefs, it).effective)
                assertNull(ChatKnowledgeMode.read(prefs, it).chatOverride)
            }
            assertEquals(7, prefs["unrelated"])
            assertEquals(8, prefs["reply_knowledge_mode_diagnostics"])
        }
    }

    @Test fun `old switches map to the nearest mode and a valid new key always wins`() {
        val mappings = mapOf(
            (null to null) to ReplyKnowledgeMode.HALF,
            (false to null) to ReplyKnowledgeMode.FULL,
            (true to null) to ReplyKnowledgeMode.TRIM_BOTH,
            (null to true) to ReplyKnowledgeMode.FULL,
            (null to false) to ReplyKnowledgeMode.HALF,
            (false to true) to ReplyKnowledgeMode.FULL,
            (false to false) to ReplyKnowledgeMode.HALF,
            (true to true) to ReplyKnowledgeMode.TRIM_BOTH,
            (true to false) to ReplyKnowledgeMode.TRIM_BOTH,
        )
        for ((legacy, expected) in mappings) {
            val prefs = mutableMapOf<String, Any>()
            legacy.first?.let { prefs[ReplyKnowledgeMode.LEGACY_SELECT] = it }
            legacy.second?.let { prefs[ReplyKnowledgeMode.LEGACY_GUANXI] = it }
            assertEquals(expected, ReplyKnowledgeMode.global(prefs))
            prefs[ReplyKnowledgeMode.KEY] = -1
            assertEquals(expected, ReplyKnowledgeMode.global(prefs))
            for (mode in ReplyKnowledgeMode.entries) {
                prefs[ReplyKnowledgeMode.KEY] = mode.id
                assertEquals(mode, ReplyKnowledgeMode.global(prefs))
                prefs[ReplyKnowledgeMode.KEY] = mode.id.toString()
                assertEquals(mode, ReplyKnowledgeMode.global(prefs))
            }
        }
    }

    @Test fun `each chat cycles independently and follows subsequent global changes after clearing`() {
        val talker = "同名/123@chatroom"
        val other = "同名/124@chatroom"
        val key = ReplyKnowledgeMode.chatKey(talker)
        assertTrue(key.matches(Regex("reply_knowledge_mode_[a-f0-9]{64}")))
        assertEquals(key, ReplyKnowledgeMode.chatKey(talker))
        assertNotEquals(key, ReplyKnowledgeMode.chatKey(other))
        val prefs = mutableMapOf<String, Int>()
        fun state() = ChatKnowledgeMode.read(prefs, talker)
        assertEquals("知识库：跟随全局（当前：半裁剪）", state().menuLabel)
        for (mode in ReplyKnowledgeMode.entries) {
            assertEquals(mode, state().nextOverride())
            prefs[key] = mode.id
            assertEquals(mode, state().effective)
            assertEquals("知识库：${mode.label}（仅本聊天）", state().menuLabel)
            assertNull(ChatKnowledgeMode.read(prefs, other).chatOverride)
        }
        prefs[ReplyKnowledgeMode.KEY] = ReplyKnowledgeMode.FULL.id
        assertEquals(ReplyKnowledgeMode.FULL, ChatKnowledgeMode.read(prefs, other).effective)
        assertEquals(ReplyKnowledgeMode.TRIM_BOTH, state().effective)
        assertNull(state().nextOverride())
        prefs.remove(key)
        assertEquals("知识库：跟随全局（当前：全量）", state().menuLabel)
        prefs[ReplyKnowledgeMode.KEY] = ReplyKnowledgeMode.TRIM_BOTH.id
        assertEquals(ReplyKnowledgeMode.TRIM_BOTH, state().effective)
    }
}
