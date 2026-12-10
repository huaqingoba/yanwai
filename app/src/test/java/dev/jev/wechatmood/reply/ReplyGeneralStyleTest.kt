package dev.jev.wechatmood.reply

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/**
 * 通用口吻的回落规则：
 * 1. 联系人专属口吻非空 → 只用专属，通用口吻一个字都不进提示词（逐字节等于只传专属）。
 * 2. 专属为空、通用非空 → 用通用口吻，输出等于把通用口吻当 personalStyle 的结果。
 * 3. 两者都为空 → 输出与加入通用口吻之前完全一致（金标准另由 VoiceStyleRegressionTest 覆盖）。
 */
class ReplyGeneralStyleTest {
    private val context = ReplyContext("wxid_a", listOf(ReplyMessage(1, "对方", 1_700_000_000_000L, "周末想去哪？")))

    private fun settings(variants: Int = 1) =
        ReplySettings.fromInput("https://example.com/v1", "key", "m", variants = variants)

    private fun systemOf(payload: JSONObject): String =
        payload.getJSONArray("messages").getJSONObject(0).getString("content")

    @Test fun `contact style wins over general style byte for byte`() {
        val contactOnly = ReplyProtocol.systemPrompt("资料", 1, ReplyRelationship.FRIEND, personalStyle = "专用口吻")
        val both = ReplyProtocol.systemPrompt("资料", 1, ReplyRelationship.FRIEND,
            personalStyle = "专用口吻", generalStyle = "通用口吻")
        assertEquals(contactOnly, both)
        assertTrue(both.contains("专用口吻"))
        assertFalse(both.contains("通用口吻"))
        // 请求体同样只带专属口吻。
        val payload = ReplyProtocol.payload(settings(), context.copy(personalStyle = "专用口吻"),
            "", "", "资料", relationship = ReplyRelationship.FRIEND, generalStyle = "通用口吻")
        assertTrue(systemOf(payload).contains("专用口吻"))
        assertFalse(systemOf(payload).contains("通用口吻"))
    }

    @Test fun `blank contact style falls back to general style`() {
        val fallback = ReplyProtocol.systemPrompt("资料", 1, ReplyRelationship.FRIEND, generalStyle = "通用口吻")
        assertEquals(ReplyProtocol.systemPrompt("资料", 1, ReplyRelationship.FRIEND, personalStyle = "通用口吻"), fallback)
        assertTrue(fallback.contains("【我的口吻"))
        assertTrue(fallback.contains("通用口吻"))
        // 空白专属口吻也按「没有」处理，回落同样生效。
        assertEquals(fallback, ReplyProtocol.systemPrompt("资料", 1, ReplyRelationship.FRIEND,
            personalStyle = "  \n\t ", generalStyle = "通用口吻"))
        // 多候选时段落顺序不变：口吻在候选规则之前。
        val two = ReplyProtocol.systemPrompt("资料", 2, ReplyRelationship.FRIEND, generalStyle = "通用口吻")
        assertTrue(two.indexOf("【我的口吻") < two.indexOf("【本次需要 2 条候选回复】"))
    }

    @Test fun `both empty keeps the request identical`() {
        val base = ReplyProtocol.payload(settings(), context, "想看电影", "自然一点", "资料",
            relationship = ReplyRelationship.FRIEND)
        val withEmptyGeneral = ReplyProtocol.payload(settings(), context, "想看电影", "自然一点", "资料",
            relationship = ReplyRelationship.FRIEND, generalStyle = "")
        val withBlankGeneral = ReplyProtocol.payload(settings(), context, "想看电影", "自然一点", "资料",
            relationship = ReplyRelationship.FRIEND, generalStyle = " \n ")
        assertEquals(base.toString(), withEmptyGeneral.toString())
        assertEquals(base.toString(), withBlankGeneral.toString())
        assertFalse(systemOf(base).contains("我的口吻"))
        // 单条候选不带 max_tokens，新增参数不会多写出任何字段。
        assertFalse(base.has("max_tokens"))
        assertEquals(base.keys().asSequence().toSet(), withEmptyGeneral.keys().asSequence().toSet())
    }
}
