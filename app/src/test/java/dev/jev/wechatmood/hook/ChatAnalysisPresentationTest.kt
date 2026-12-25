package dev.jev.wechatmood.hook

import dev.jev.wechatmood.core.AnalysisInput
import dev.jev.wechatmood.core.Mood
import org.junit.Assert.*
import org.junit.Test

class ChatAnalysisPresentationTest {
    @Test fun `result includes title emotion sections and image notes without archive data`() {
        val mood = Mood("LLM 解读", 0.0, 0, "",
            "图片说明：窗边有一杯咖啡\n意图解析：询问安排\n可能在意：希望尽快确定时间\n情绪倾向：轻松\n档案原文：PRIVATE_PROFILE_SENTINEL",
            emotions = mapOf("开心" to 0.7, "平静" to 0.3))
        val input = AnalysisInput("合成消息", "wxid_demo_chat@chatroom")
        val text = ChatAnalysisPresentation.resultText(mood, input)
        assertTrue(text.startsWith("聊天分析\n情绪：开心 70%、平静 30%"))
        assertTrue(text.contains("意图解析：询问安排"))
        assertTrue(text.contains("可能在意：希望尽快确定时间"))
        assertTrue(text.contains("情绪倾向：轻松"))
        assertTrue(text.contains("图片说明：窗边有一杯咖啡"))
        assertFalse(text.contains("PRIVATE_PROFILE_SENTINEL"))
        assertEquals("群聊", ChatAnalysisPresentation.scope(input))
        assertEquals("单聊", ChatAnalysisPresentation.scope(AnalysisInput("消息", "wxid_demo_contact")))
    }

    @Test fun `empty and failed result are friendly and share text is capped`() {
        assertTrue(ChatAnalysisPresentation.resultText(null).startsWith("聊天分析\n暂无分析结果"))
        val failed = Mood("失败", 0.0, 0, "", "分析失败：暂不可用", intentFailed = true)
        assertTrue(ChatAnalysisPresentation.resultText(failed).contains("请重新分析"))
        val large = Mood("开心", 0.0, 0, "", "意图解析：" + "字".repeat(9000),
            emotions = mapOf("开心" to 1.0))
        assertEquals(8000, ChatAnalysisPresentation.shareText(large).length)
    }
}
