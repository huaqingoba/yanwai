package dev.jev.wechatmood.hook

import dev.jev.wechatmood.core.Mood
import org.junit.Assert.*
import org.junit.Test

class MomentsAnalysisHistoryTest {
    @Test fun `history is isolated by sns id bounded and supports per entry post and global clearing`() {
        var persisted: String? = null
        val store = MomentsAnalysisHistoryStore({ persisted }, { persisted = it; true }, maxEntriesPerPost = 3, maxPosts = 10)
        val first = store.save("sns-private-1", "result 1", "文字 + 图1", 100)!!
        store.save("sns-private-1", "result 2", "仅文字", 200)
        store.save("sns-private-1", "result 3", "文字 + 全部图片", 300)
        store.save("sns-private-1", "result 4", "文字 + 图2", 400)
        store.save("sns-private-2", "other post", "仅文字", 250)

        assertEquals(listOf("result 4", "result 3", "result 2"), store.load("sns-private-1").map { it.result })
        assertEquals("文字 + 图2", store.load("sns-private-1").first().scope)
        assertEquals(400L, store.load("sns-private-1").first().createdAt)
        assertEquals(listOf("other post"), store.load("sns-private-2").map { it.result })
        assertFalse(requireNotNull(persisted).contains("sns-private-1"))
        assertFalse(store.deleteEntry("sns-private-1", first.id)) // The oldest record was already evicted.

        val latest = store.load("sns-private-1").first()
        assertTrue(store.deleteEntry("sns-private-1", latest.id))
        assertEquals(2, store.load("sns-private-1").size)
        assertTrue(store.deletePost("sns-private-1"))
        assertTrue(store.load("sns-private-1").isEmpty())
        assertEquals(1, store.postCount())
        assertTrue(store.clearAll())
        assertEquals(0, store.postCount())
        assertTrue(store.load("sns-private-2").isEmpty())
    }

    @Test fun `history rejects blank records and evicts oldest posts when bounded`() {
        var persisted: String? = null
        val store = MomentsAnalysisHistoryStore({ persisted }, { persisted = it; true }, maxEntriesPerPost = 2, maxPosts = 2)
        assertNull(store.save("", "result", "仅文字", 1))
        assertNull(store.save("sns", "", "仅文字", 1))
        store.save("old", "old result", "仅文字", 10)
        store.save("middle", "middle result", "仅文字", 20)
        store.save("new", "new result", "仅文字", 30)
        assertEquals(2, store.postCount())
        assertTrue(store.load("old").isEmpty())
        assertEquals("new result", store.load("new").single().result)
    }

    @Test fun `history round trip preserves normalized distribution and rebuilds a card mood`() {
        var persisted: String? = null
        val store = MomentsAnalysisHistoryStore({ persisted }, { persisted = it; true })
        val mood = Mood("LLM 解读", 0.0, 0, "",
            "意图解析：可能想分享近况\n可能在意：希望有人回应\n情绪倾向：文字偏轻松。",
            emotions = mapOf("开心" to 0.72, "平静" to 0.28))
        store.save("sns", "朋友圈分析 · 仅文字\n情绪：开心 72%、平静 28%\n意图解析：可能想分享近况",
            "仅文字", 100, mood)
        val restored = store.load("sns").single()
        assertEquals(mood.distribution, restored.distribution)
        assertEquals(mood.distribution, restored.asMood().distribution)
        assertEquals(100, restored.asMood().distribution.sumOf { it.percent })
        assertTrue(requireNotNull(persisted).contains("distribution"))
    }

    @Test fun `legacy text-only history falls back to parsed or unknown distribution`() {
        val key = dev.jev.wechatmood.core.AnalysisCacheKey.digest("moments-analysis-history", "legacy")
        val result = listOf("朋友圈分析 · 仅文字", "情绪：开心 70%、平静 30%", "意图解析：分享").joinToString(10.toChar().toString())
        val legacy = org.json.JSONObject().put("version", 1).put("posts",
            org.json.JSONObject().put(key, org.json.JSONArray().put(org.json.JSONObject()
                .put("id", "r").put("result", result).put("scope", "仅文字").put("created_at", 1)))).toString()
        val store = MomentsAnalysisHistoryStore({ legacy }, { true })
        val parsed = store.load("legacy").single()
        assertEquals(70, parsed.distribution.single { it.label == "开心" }.percent)
        assertEquals(30, parsed.distribution.single { it.label == "平静" }.percent)

        val unknownJson = legacy.replace("开心 70%、平静 30%", "无法判断")
        val unknownStore = MomentsAnalysisHistoryStore({ unknownJson }, { true })
        assertEquals(100, unknownStore.load("legacy").single().distribution.single { it.label == "不明确" }.percent)
    }
}
