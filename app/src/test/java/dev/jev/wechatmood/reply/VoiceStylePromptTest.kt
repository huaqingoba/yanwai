package dev.jev.wechatmood.reply

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** 口吻学习请求：指令、观测统计、返回解析。移植自 2.33 的 VoiceStylePrompt，只改外部依赖。 */
class VoiceStylePromptTest {
    private fun settings() = ReplySettings.fromInput("https://example.com/v1", "key", "m")

    @Test fun `observations only count my own plain text`() {
        val turns = listOf(
            VoiceStylePrompt.LessonTurn("我", "好呀"),
            VoiceStylePrompt.LessonTurn("我", "行吧"),
            VoiceStylePrompt.LessonTurn("对方", "在吗"),
            VoiceStylePrompt.LessonTurn("我", "【引用：周末去哪】"),
            VoiceStylePrompt.LessonTurn("我", "   "),
        )
        val observed = VoiceStylePrompt.observations(turns, conversation = false)
        assertEquals(2, observed.getInt("written_messages"))
        assertEquals(2, observed.getInt("unpunctuated_endings"))
        assertEquals(0, observed.getInt("question_endings"))
        assertFalse(observed.has("bubbles_per_turn"))
        assertFalse(observed.has("multi_bubble_runs"))
    }

    @Test fun `punctuation and endings are measured`() {
        val turns = listOf(
            VoiceStylePrompt.LessonTurn("我", "好呀"),
            VoiceStylePrompt.LessonTurn("我", "行呀"),
            VoiceStylePrompt.LessonTurn("我", "真的吗？"),
            VoiceStylePrompt.LessonTurn("我", "哈哈哈哈"),
        )
        val observed = VoiceStylePrompt.observations(turns, conversation = false)
        assertEquals(4, observed.getInt("written_messages"))
        assertEquals(1, observed.getInt("question_endings"))
        // 三条没有句末标点；「真的吗？」有一条。
        assertEquals(3, observed.getInt("unpunctuated_endings"))
        // 只有「呀」出现两次，才会进 recurring_endings。
        assertEquals(1, observed.getJSONObject("recurring_endings").length())
        assertEquals(2, observed.getJSONObject("recurring_endings").getInt("呀"))
        assertEquals(1, observed.getInt("with_laughter"))
        assertEquals(3.0, observed.getDouble("median_characters"), 0.01)
    }

    @Test fun `ordered dialogue counts bubble runs`() {
        val turns = listOf(
            VoiceStylePrompt.LessonTurn("我", "好", 1_000, newTurn = true),
            VoiceStylePrompt.LessonTurn("我", "那我定", 30_000),
            VoiceStylePrompt.LessonTurn("对方", "行", 40_000),
            VoiceStylePrompt.LessonTurn("我", "嗯", 400_000, newTurn = true),
        )
        val observed = VoiceStylePrompt.observations(turns, conversation = true)
        val histogram = observed.getJSONObject("bubbles_per_turn")
        assertEquals(1, histogram.getInt("1"))
        assertEquals(1, histogram.getInt("2"))
        assertEquals(1, observed.getInt("multi_bubble_runs"))
        // 相隔超过两分钟的消息不算连发。
        assertTrue(VoiceStylePrompt.adjacent(1_000, 30_000))
        assertFalse(VoiceStylePrompt.adjacent(1_000, 400_000))
        assertFalse(VoiceStylePrompt.adjacent(0, 0))
    }

    @Test fun `request keeps the 2_33 payload shape`() {
        val payload = VoiceStylePrompt.request(settings(),
            listOf(VoiceStylePrompt.LessonTurn("我", "好呀")), "prior", conversation = false)
        assertEquals("m", payload.getString("model"))
        assertEquals(1200, payload.getInt("max_tokens"))
        assertFalse(payload.getBoolean("stream"))
        val messages = payload.getJSONArray("messages")
        assertEquals(2, messages.length())
        assertEquals("system", messages.getJSONObject(0).getString("role"))
        assertEquals("user", messages.getJSONObject(1).getString("role"))
        val user = JSONObject(messages.getJSONObject(1).getString("content"))
        assertEquals("prior", user.getString("prior_style"))
        assertFalse(user.getBoolean("ordered_dialogue"))
        assertTrue(user.has("observations"))
        assertEquals(1, user.getJSONArray("conversation").length())
        assertEquals("我", user.getJSONArray("conversation").getJSONObject(0).getString("speaker"))
    }

    @Test fun `parse rejects empty or oversized style`() {
        fun body(content: String) = JSONObject().put("choices", org.json.JSONArray().put(
            JSONObject().put("message", JSONObject().put("content", content)).put("finish_reason", "stop"))).toString()
        assertEquals("句末不打句号", VoiceStylePrompt.parse(body("{\"style\":\"  句末不打句号 \"}")))
        assertThrows(IllegalStateException::class.java) { VoiceStylePrompt.parse(body("{\"style\":\"  \"}")) }
        assertThrows(IllegalStateException::class.java) {
            VoiceStylePrompt.parse(body(JSONObject().put("style", "好".repeat(1300)).toString()))
        }
    }
}
