package dev.jev.wechatmood.reply

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** 生成条数：面板写 prefs 的那个 int 必须真的进入提示词、输出预算与解析裁剪。 */
class ReplyVariantsTest {
    private val context = ReplyContext("wxid_a", listOf(ReplyMessage(1, "对方", 1_700_000_000_000L, "周末想去哪？")))
    private fun settings(variants: Int) =
        ReplySettings.fromInput("https://example.com/v1", "key", "m", variants = variants)

    @Test fun `variant count is clamped to one through five`() {
        assertEquals("reply_variant_count", ReplySettings.KEY_VARIANT_COUNT)
        assertEquals(1, ReplySettings.MIN_VARIANTS)
        assertEquals(5, ReplySettings.MAX_VARIANTS)
        assertEquals(3, ReplySettings.DEFAULT_VARIANTS)
        assertEquals(3, ReplySettings.variantsOf(null))
        assertEquals(1, ReplySettings.variantsOf(0))
        assertEquals(1, ReplySettings.variantsOf(-3))
        assertEquals(2, ReplySettings.variantsOf(2))
        assertEquals(5, ReplySettings.variantsOf(9))
        assertEquals(2, settings(2).variants)
        assertEquals(5, settings(9).variants)
        assertEquals(3, ReplySettings.fromInput("https://example.com/v1", "key", "m").variants)
        assertEquals(3, ReplySettings.empty().variants)
        val changed = settings(1).withVariants(3)
        assertEquals(3, changed.variants)
        assertEquals("m", changed.model)
        assertEquals("https://example.com/v1/chat/completions", changed.endpoint)
        assertEquals(settings(3).variants, changed.variants)
        assertEquals(1, changed.withVariants(0).variants)
        assertEquals(1, settings(1).variants)
        assertEquals(2, settings(2).variants)
        assertEquals(3, settings(3).variants)
        assertEquals(5, settings(5).variants)
    }

    @Test fun `single variant keeps the old request shape`() {
        val prompt = ReplyProtocol.systemPrompt("资料", 1, ReplyRelationship.FRIEND)
        val payload = ReplyProtocol.payload(settings(1), context, "想看电影", "自然一点", "资料",
            relationship = ReplyRelationship.FRIEND)
        assertFalse(payload.has("max_tokens"))
        assertEquals(prompt, payload.getJSONArray("messages").getJSONObject(0).getString("content"))
        assertFalse(prompt.contains("条候选回复"))
        // 越界值一律按 1 条处理，不产生新段落。
        assertEquals(prompt, ReplyProtocol.systemPrompt("资料", 0, ReplyRelationship.FRIEND))
        assertEquals(prompt, ReplyProtocol.systemPrompt("资料", -1, ReplyRelationship.FRIEND))
        assertEquals(1200, ReplyProtocol.maxTokens(1))
    }

    @Test fun `multiple variants append only a candidate section and raise the budget`() {
        val base = ReplyProtocol.systemPrompt("资料", 1, ReplyRelationship.FRIEND)
        val expectedBudgets = mapOf(2 to 1800, 3 to 2400, 4 to 3600, 5 to 4500)
        for ((count, expected) in expectedBudgets) {
            val prompt = ReplyProtocol.systemPrompt("资料", count, ReplyRelationship.FRIEND)
            assertTrue(prompt.startsWith(base))
            assertTrue(prompt.substring(base.length).trim().startsWith("【本次需要 $count 条候选回复】"))
            val payload = ReplyProtocol.payload(settings(count), context, "", "", "资料",
                relationship = ReplyRelationship.FRIEND)
            assertEquals(ReplyProtocol.maxTokens(count), payload.getInt("max_tokens"))
            assertEquals(expected, payload.getInt("max_tokens"))
            assertEquals(prompt, payload.getJSONArray("messages").getJSONObject(0).getString("content"))
        }
        for ((count, expected) in mapOf(1 to 1200, 2 to 1800, 3 to 2400, 4 to 3600, 5 to 4500)) {
            assertEquals(expected, ReplyProtocol.maxTokens(count))
            assertEquals(expected + count * 700, ReplyProtocol.outputTokens(count, includeCoach = true))
        }
    }

    @Test fun `parse keeps every part for one variant and takes the first n otherwise`() {
        val body = envelope("""{"replies":["甲","乙","丙"],"reason":"三个候选"}""")
        assertEquals(listOf("甲", "乙", "丙"), ReplyProtocol.parse(body).parts)
        assertEquals(listOf("甲", "乙", "丙"), ReplyProtocol.parse(body, 1).parts)
        assertEquals(listOf("甲", "乙"), ReplyProtocol.parse(body, 2).parts)
        assertEquals(listOf("甲", "乙", "丙"), ReplyProtocol.parse(body, 3).parts)
        // 模型少给时按实际条数返回，不补空条目。
        assertEquals(listOf("甲"), ReplyProtocol.parse(envelope("""{"replies":["甲"],"reason":""}"""), 3).parts)
    }

    @Test fun `evidence puts stable conversation fields before the per turn fields`() {
        val payload = ReplyProtocol.payload(settings(1), context, "想看电影", "自然一点", "资料")
        val evidence = payload.getJSONArray("messages").getJSONObject(1).getString("content")
        val order = listOf("context_source", "page_only", "requested_message_count", "contact_background",
            "relationship", "messages", "actual_message_count", "omitted_media", "context_trimmed",
            "voice_transcripts", "unavailable_voice", "focus_message_id", "media_included",
            "previous_suggestion", "draft", "direction").map { evidence.indexOf("\"$it\"") }
        assertTrue("证据块缺少字段：$evidence", order.all { it >= 0 })
        assertEquals("证据块字段顺序不稳定：$evidence", order.sorted(), order)
        assertTrue(evidence.indexOf("\"draft\"") > evidence.indexOf("\"messages\""))
        // 字段集合与旧实现一致：没有偷偷新增或删除字段。
        assertEquals(16, JSONObject(evidence).length())
    }

    private fun envelope(content: String, finish: String = "stop") = JSONObject().put("choices",
        org.json.JSONArray().put(JSONObject().put("finish_reason", finish)
            .put("message", JSONObject().put("content", content)))).toString()
}
