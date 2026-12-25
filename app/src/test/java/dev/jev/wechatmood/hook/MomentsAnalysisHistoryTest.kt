package dev.jev.wechatmood.hook

import dev.jev.wechatmood.core.AnalysisHistoryLimits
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

    @Test fun `dynamic limits keep twenty per object and cap records across objects before one write`() {
        var persisted: String? = null
        var writes = 0
        val limits = AnalysisHistoryLimits(32)
        val store = MomentsAnalysisHistoryStore({ persisted }, { writes++; persisted = it; true }, limits = { limits })
        for (index in 0 until 22) store.save("synthetic-post-a", "result-$index", "text", index + 1L)
        assertEquals(20, store.load("synthetic-post-a").size)
        assertEquals(listOf(22L, 21L), store.load("synthetic-post-a").take(2).map { it.createdAt })
        val posts = org.json.JSONObject()
        for (post in 0 until 161) {
            val records = org.json.JSONArray()
            for (entry in 0 until 20) records.put(org.json.JSONObject().put("id", "seed-$post-$entry")
                .put("result", "synthetic-result").put("scope", "text").put("created_at", (post * 20 + entry + 1).toLong()))
            posts.put(dev.jev.wechatmood.core.AnalysisCacheKey.digest("moments-analysis-history", "seed-post-$post"), records)
        }
        persisted = org.json.JSONObject().put("version", 1).put("posts", posts).toString()
        val before = writes
        store.save("synthetic-latest-post", "latest", "text", 10000)
        assertEquals(before + 1, writes)
        assertEquals(limits.maxRecords, store.stats().records)
        assertTrue(store.stats().objects <= limits.maxObjects)
        assertTrue(store.stats().bytes > 0)
        assertTrue(requireNotNull(persisted).contains("\"version\":1"))
    }

    @Test fun `dynamic object cap removes oldest objects and byte cap removes old rows but keeps newest`() {
        var persisted: String? = null
        val objectLimits = AnalysisHistoryLimits(32)
        val objects = MomentsAnalysisHistoryStore({ persisted }, { persisted = it; true }, limits = { objectLimits })
        for (index in 0..1000) objects.save("synthetic-object-$index", "value-$index", "text", index + 1L)
        assertEquals(1000, objects.stats().objects)
        assertTrue(objects.load("synthetic-object-0").isEmpty())
        assertEquals(1, objects.load("synthetic-object-1000").size)

        val tiny = AnalysisHistoryLimits(1)
        val bytes = MomentsAnalysisHistoryStore({ persisted }, { persisted = it; true }, limits = { tiny })
        bytes.clearAll()
        bytes.save("synthetic-byte-post", "x".repeat(200_000), "text", 10)
        bytes.save("synthetic-byte-post", "y".repeat(900_000), "text", 20)
        assertEquals(1, bytes.stats().records)
        assertTrue(bytes.stats().bytes <= tiny.maxBytes)
        assertEquals("y".repeat(900_000), bytes.load("synthetic-byte-post").single().result)

        bytes.clearAll()
        bytes.save("synthetic-byte-post", "z".repeat(1_100_000), "text", 30)
        assertEquals(1, bytes.stats().records)
        assertTrue(bytes.stats().bytes > tiny.maxBytes)
        assertEquals("z".repeat(1_100_000), bytes.load("synthetic-byte-post").single().result)
    }

    @Test fun `legacy constructor retains five entries and one hundred objects`() {
        var persisted: String? = null
        val store = MomentsAnalysisHistoryStore({ persisted }, { persisted = it; true })
        for (index in 0..5) store.save("synthetic-legacy-post", "result-$index", "text", index + 1L)
        assertEquals(5, store.load("synthetic-legacy-post").size)
        for (index in 0..100) store.save("synthetic-legacy-object-$index", "result", "text", 100L + index)
        assertEquals(100, store.postCount())
        assertTrue(store.load("synthetic-legacy-object-0").isEmpty())
    }

    @Test fun `origin round trips and dropped callbacks include deletes clearing and retention trim`() {
        var persisted: String? = null
        val dropped = mutableListOf<MomentsAnalysisHistoryStore.Record>()
        val store = MomentsAnalysisHistoryStore({ persisted }, { persisted = it; true },
            maxEntriesPerPost = 2, maxPosts = 2, onDropped = { dropped += it })
        val first = store.save("synthetic-post-a", "result 1", "text", 1, origin = "{\"text\":\"原文一\"}")!!
        assertEquals(first.origin, store.load("synthetic-post-a").single().origin)
        val legacy = org.json.JSONObject(persisted!!).getJSONObject("posts")
            .getJSONArray(dev.jev.wechatmood.core.AnalysisCacheKey.digest("moments-analysis-history", "synthetic-post-a"))
            .getJSONObject(0).apply { remove("origin") }
        val legacyRoot = org.json.JSONObject(persisted!!).put("posts", org.json.JSONObject().put(
            dev.jev.wechatmood.core.AnalysisCacheKey.digest("moments-analysis-history", "legacy"),
            org.json.JSONArray().put(legacy)))
        assertEquals("", MomentsAnalysisHistoryStore({ legacyRoot.toString() }, { true }).load("legacy").single().origin)
        store.save("synthetic-post-a", "result 2", "text", 2, origin = "second")
        val third = store.save("synthetic-post-a", "result 3", "text", 3, origin = "third")!!
        assertEquals(first.id, dropped.last().id)
        assertTrue(store.deleteEntry("synthetic-post-a", third.id))
        assertEquals("third", dropped.last().origin)
        assertTrue(store.deletePost("synthetic-post-a"))
        assertTrue(dropped.any { it.origin == "second" })
        store.save("synthetic-clear", "result", "text", 4, origin = "clear")
        assertTrue(store.clearAll())
        assertTrue(dropped.any { it.origin == "clear" })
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
