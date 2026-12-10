package dev.jev.wechatmood.reply

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/**
 * 回归金标准：`app/src/test/resources/golden/` 里的 5 个文件是**移植前**（HEAD 5a27600）由同一段
 * 构造代码写出的原始字节：system prompt（1 条 / 2 条候选 / UNSPECIFIED）与两个完整请求体。
 * 只要口吻为空字符串，现在的输出必须与这些文件逐字节相同。
 */
class VoiceStyleRegressionTest {
    private val context = ReplyContext("wxid_a", listOf(
        ReplyMessage(1, "对方", 1_700_000_000_000L, "周末想去哪？"),
        ReplyMessage(2, "我", 1_700_000_060_000L, "都行，你定")))

    private fun settings(variants: Int) =
        ReplySettings.fromInput("https://example.com/v1", "key", "m", variants = variants)

    private fun golden(name: String): String = requireNotNull(
        javaClass.classLoader?.getResourceAsStream("golden/$name")) { "缺少金标准文件 $name" }
        .bufferedReader(Charsets.UTF_8).use { it.readText() }

    @Test fun `system prompt is byte identical without voice data`() {
        assertEquals(golden("reply_system_1.txt"), ReplyProtocol.systemPrompt("资料", 1, ReplyRelationship.FRIEND))
        assertEquals(golden("reply_system_2.txt"), ReplyProtocol.systemPrompt("资料", 2, ReplyRelationship.FRIEND))
        assertEquals(golden("reply_system_unspecified.txt"), ReplyProtocol.systemPrompt("", 1))
        // 显式传空 / 只有空白，都等同于「没有口吻数据」。
        val base = ReplyProtocol.systemPrompt("资料", 1, ReplyRelationship.FRIEND)
        assertEquals(base, ReplyProtocol.systemPrompt("资料", 1, ReplyRelationship.FRIEND, ""))
        assertEquals(base, ReplyProtocol.systemPrompt("资料", 1, ReplyRelationship.FRIEND, "  \n\t "))
        assertEquals(ReplyProtocol.systemPrompt("资料", 2, ReplyRelationship.FRIEND),
            ReplyProtocol.systemPrompt("资料", 2, ReplyRelationship.FRIEND, ""))
    }

    @Test fun `request body is byte identical without voice data`() {
        assertEquals(golden("reply_payload_1.json"), ReplyProtocol.payload(settings(1), context,
            "想看电影", "自然一点", "资料", relationship = ReplyRelationship.FRIEND).toString())
        assertEquals(golden("reply_payload_2.json"), ReplyProtocol.payload(settings(2), context,
            "想看电影", "自然一点", "资料", relationship = ReplyRelationship.FRIEND).toString())
        assertEquals(golden("reply_payload_1.json"), ReplyProtocol.payload(settings(1),
            context.copy(personalStyle = ""), "想看电影", "自然一点", "资料",
            relationship = ReplyRelationship.FRIEND).toString())
    }

    @Test fun `voice data only appends a trailing section`() {
        val base = ReplyProtocol.systemPrompt("资料", 1, ReplyRelationship.FRIEND)
        val styled = ReplyProtocol.systemPrompt("资料", 1, ReplyRelationship.FRIEND, "句末不加句号，常说确实")
        assertTrue(styled.startsWith(base))
        assertTrue(styled.substring(base.length).startsWith("\n\n【我的口吻"))
        assertTrue(styled.contains("句末不加句号，常说确实"))
        // 2 条候选时段落顺序：口吻说明 → 候选规则。
        val two = ReplyProtocol.systemPrompt("资料", 2, ReplyRelationship.FRIEND, "短句")
        assertTrue(two.startsWith(base))
        assertTrue(two.endsWith("【本次需要 2 条候选回复】\n- replies 数组恰好 2 项，每项是一条可以直接发送的完整消息，按推荐度从高到低排列。\n"
            + "- 2 项是同一轮互斥的候选版本，不是接续发送的连续消息；不要编号、不要说明、不要互相引用。\n"
            + "- 各候选要拉开明显差异：角度、态度或推进方式不同，不能只换几个词、不能同义复述。\n"
            + "- 每项仍贴合我的口吻、长度和称呼；一句能说完就只写一条，不为了凑条数加语气词或追问。"))
        assertTrue(two.indexOf("【我的口吻") < two.indexOf("【本次需要 2 条候选回复】"))
        // 超长口吻按 2.33 的 2000 字截断。
        val long = ReplyProtocol.systemPrompt("资料", 1, ReplyRelationship.FRIEND, "好".repeat(2500))
        assertFalse(long.contains("好".repeat(2001)))
    }

    @Test fun `payload carries the contact style without touching evidence`() {
        val styled = ReplyProtocol.payload(settings(1), context.copy(personalStyle = "习惯一句一停"),
            "想看电影", "自然一点", "资料", relationship = ReplyRelationship.FRIEND)
        val system = styled.getJSONArray("messages").getJSONObject(0).getString("content")
        assertTrue(system.contains("习惯一句一停"))
        // 用户证据块（messages[1]）必须与金标准里的一字不差。
        val goldenEvidence = JSONObject(golden("reply_payload_1.json")).getJSONArray("messages")
            .getJSONObject(1).getString("content")
        assertEquals(goldenEvidence, styled.getJSONArray("messages").getJSONObject(1).getString("content"))
    }

    @Test fun `conversation cache never reuses a prefix across different styles`() {
        val cache = ReplyConversationCache()
        val key = cache.keyFor(settings(1), context, ReplyRelationship.FRIEND, "")
        assertEquals(key, cache.keyFor(settings(1), context, ReplyRelationship.FRIEND, ""))
        assertNotEquals(key, cache.keyFor(settings(1), context.copy(personalStyle = "短句"),
            ReplyRelationship.FRIEND, ""))
    }
}
