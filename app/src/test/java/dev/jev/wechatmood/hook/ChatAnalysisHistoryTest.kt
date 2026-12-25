package dev.jev.wechatmood.hook

import dev.jev.wechatmood.core.Mood
import org.junit.Assert.*
import org.junit.Test

class ChatAnalysisHistoryTest {
    @Test fun `history round trips sorted records deduplicates stable results and supports every deletion`() {
        var persisted: String? = null
        val store = ChatAnalysisHistoryStore({ persisted }, { persisted = it; true })
        val mood = Mood("LLM 解读", 0.0, 0, "",
            "意图解析：确认安排\n可能在意：时间\n情绪倾向：平和", emotions = mapOf("开心" to 0.7, "平静" to 0.3))
        val first = store.recordIfChanged("wxid_demo_key_a", "聊天分析\n情绪：开心 70%、平静 30%\n意图解析：确认安排",
            "单聊", 100, mood)!!
        assertNull(store.recordIfChanged("wxid_demo_key_a", first.result, "单聊", 200, mood))
        store.recordIfChanged("wxid_demo_key_a", "聊天分析\n情绪：开心 70%、平静 30%\n意图解析：确认时间",
            "单聊", 300, mood)
        store.save("wxid_demo_key_b", "聊天分析\n群聊消息", "群聊", 250, mood)

        val loaded = store.load("wxid_demo_key_a")
        assertEquals(listOf(300L, 100L), loaded.map { it.createdAt })
        assertEquals(mood.distribution, loaded.last().distribution)
        assertEquals(mood.distribution, loaded.last().asMood().distribution)
        assertTrue(requireNotNull(persisted).contains("\"version\":1"))
        assertTrue(requireNotNull(persisted).contains("\"distribution\""))
        assertFalse(requireNotNull(persisted).contains("wxid_demo_key_a"))
        assertEquals(2, store.postCount())

        assertTrue(store.deleteEntry("wxid_demo_key_a", loaded.first().id))
        assertEquals(1, store.load("wxid_demo_key_a").size)
        assertTrue(store.deletePost("wxid_demo_key_a"))
        assertTrue(store.load("wxid_demo_key_a").isEmpty())
        assertEquals(1, store.postCount())
        assertTrue(store.clearAll())
        assertEquals(0, store.postCount())
        assertTrue(store.load("wxid_demo_key_b").isEmpty())
    }

    @Test fun `record-if-changed can explicitly restore cleared current result but ignores normal duplicate binds`() {
        var persisted: String? = null
        val store = ChatAnalysisHistoryStore({ persisted }, { persisted = it; true })
        val mood = Mood("开心", 0.0, 0, "", "意图解析：问候", emotions = mapOf("开心" to 1.0))
        val result = ChatAnalysisPresentation.resultText(mood)
        val first = store.recordIfChanged("key", result, "单聊", 100, mood)!!
        assertTrue(store.deletePost("key"))
        assertNull(store.recordIfChanged("key", result, "单聊", 200, mood))
        assertEquals(0, store.postCount())
        assertNotNull(store.recordIfChanged("key", result, "单聊", 300, mood, ensureStored = true))
        assertEquals(first.result, store.load("key").single().result)
        assertEquals(1, store.signatureCount)
    }

    @Test fun `origin is forwarded once while duplicate history remains deduplicated`() {
        var persisted: String? = null
        var writes = 0
        val store = ChatAnalysisHistoryStore({ persisted }, { writes++; persisted = it; true })
        val mood = Mood("平静", 0.0, 0, "", "意图解析：合成")
        val first = store.recordIfChanged("synthetic-chat", "合成结果", "单聊", 100, mood, origin = "snapshot-1")!!
        assertEquals("snapshot-1", first.origin)
        val before = writes
        assertNull(store.recordIfChanged("synthetic-chat", "合成结果", "单聊", 200, mood, origin = "snapshot-2"))
        assertEquals(before, writes)
        assertEquals("snapshot-1", store.load("synthetic-chat").single().origin)
    }

    @Test fun `invalid failed records are rejected and signature memory remains bounded`() {
        val store = ChatAnalysisHistoryStore({ null }, { true }, maxSignatures = 2)
        val failed = Mood("失败", 0.0, 0, "", "分析失败", intentFailed = true)
        assertNull(store.recordIfChanged("", "x", "单聊", 1, failed))
        assertNull(store.recordIfChanged("key", "x", "单聊", 0, failed))
        assertNull(store.recordIfChanged("key", "x", "单聊", 1, failed))
        val mood = Mood("开心", 0.0, 0, "", "意图解析：好", emotions = mapOf("开心" to 1.0))
        (1..5).forEach { store.recordIfChanged("key$it", "结果$it", "单聊", it.toLong(), mood) }
        assertEquals(2, store.signatureCount)
    }
}
