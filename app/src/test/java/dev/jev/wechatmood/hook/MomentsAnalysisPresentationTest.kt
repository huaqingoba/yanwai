package dev.jev.wechatmood.hook

import dev.jev.wechatmood.core.CardDisplaySettings
import dev.jev.wechatmood.core.Mood
import org.junit.Assert.*
import org.junit.Test

class MomentsAnalysisPresentationTest {
    private val mood = Mood("分析", 0.2, 0, "",
        "意图解析：分享春游照片，也可能期待熟人互动。\n可能在意：希望有人注意到风景。\n情绪倾向：文字偏轻松。\n档案原文：PRIVATE_PROFILE_SENTINEL",
        emotions = mapOf("开心" to 0.7, "平静" to 0.3))

    @Test fun `default card content is a short emotion and intent summary while expanded content includes details`() {
        val summary = MomentsAnalysisPresentation.content(mood, CardDisplaySettings(), expanded = false,
            imageStatus = "已读 2/3 张图 · 图片读取失败，点击重试")
        val full = MomentsAnalysisPresentation.content(mood, CardDisplaySettings(), expanded = true,
            imageStatus = "已读 2/3 张图 · 图片读取失败，点击重试")
        assertTrue(summary.lines.any { it.emotion })
        assertEquals(setOf("开心", "平静"), summary.emotions.map { it.label }.toSet())
        assertTrue(summary.lines.any { it.text.startsWith("意图解析：") })
        assertTrue(summary.lines.any { it.text.contains("已读 2/3 张图") })
        assertFalse(summary.lines.any { it.text.startsWith("可能在意：") })
        assertTrue(full.lines.any { it.text.startsWith("可能在意：") })
        assertTrue(full.lines.any { it.emotion })
        assertEquals(summary.emotions, full.emotions)
    }

    @Test fun `loading presentation keeps the emotion row and normalized indicators`() {
        val loading = MomentsAnalysisPresentation.content(mood, CardDisplaySettings(), expanded = false,
            imageStatus = "", loading = true)
        assertTrue(loading.loading)
        assertTrue(loading.lines.first().emotion)
        assertEquals(listOf("开心", "平静"), loading.emotions.map { it.label })
    }

    @Test fun `copied and shared result is text output only and omits archive raw text`() {
        val text = MomentsAnalysisPresentation.shareText(mood, "文字 + 图1", "已读 1/1 张图")
        assertTrue(text.startsWith("朋友圈分析 · 文字 + 图1"))
        assertTrue(text.contains("情绪：开心 70%、平静 30%"))
        assertFalse(text.contains("%%"))
        assertTrue(text.contains("意图解析：分享春游照片"))
        assertTrue(text.contains("已读 1/1 张图"))
        assertFalse(text.contains("PRIVATE_PROFILE_SENTINEL"))
    }

    @Test fun `first card hint can be claimed once and remains retryable if persistence fails`() {
        var shown = false
        assertTrue(MomentsFirstCardTip.claim(shown) { shown = true; true })
        assertFalse(MomentsFirstCardTip.claim(shown) { throw AssertionError("repeat hint must not be claimed") })
        assertFalse(MomentsFirstCardTip.claim(false) { false })
    }
}
