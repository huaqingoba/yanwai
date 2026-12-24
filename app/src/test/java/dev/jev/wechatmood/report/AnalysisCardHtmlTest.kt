package dev.jev.wechatmood.report

import dev.jev.wechatmood.core.AnalysisInput
import dev.jev.wechatmood.core.Mood
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AnalysisCardHtmlTest {
    @Test fun `html is self contained and provides a responsive color scheme`() {
        val html = AnalysisCardHtml.render(Mood("开心", 0.6, 0, "", "意图解析：确认安排\n可能在意：时间\n情绪倾向：平和",
            emotions = mapOf("happy" to 0.75, "calm" to 0.25)), AnalysisInput("周末见吗？", "联系人", createdAt = 1_700_000_000_000))

        assertTrue(html.contains("<meta charset=\"utf-8\">"))
        assertTrue(html.contains("name=\"viewport\" content=\"width=device-width, initial-scale=1\""))
        assertTrue(html.contains("prefers-color-scheme: dark"))
        assertTrue(html.contains("言外 · 分析卡"))
        assertTrue(html.contains("周末见吗？"))
        assertTrue(html.contains("联系人"))
        assertTrue(html.contains("情绪分布"))
        assertTrue(html.contains("width:75%"))
        assertTrue(html.contains("width:25%"))
        assertTrue(html.contains("意图解析"))
        assertTrue(html.contains("可能在意"))
        assertTrue(html.contains("情绪倾向"))
        assertFalse(Regex("https?://|<script|<link|@import|url\\(", RegexOption.IGNORE_CASE).containsMatchIn(html))
    }

    @Test fun `all user and model content is escaped and empty evidence is friendly`() {
        val payload = "<script>alert(1)</script> & \"quote\" '"
        val mood = Mood("不明确", 0.0, 0, payload, "意图解析：$payload")

        val html = AnalysisCardHtml.render(mood, AnalysisInput(payload, payload))

        assertFalse(html.contains(payload))
        assertFalse(html.contains("<script>alert(1)</script>"))
        assertTrue(html.contains("&lt;script&gt;alert(1)&lt;/script&gt;"))
        assertTrue(html.contains("&amp; &quot;quote&quot; &#39;"))
        assertTrue(AnalysisCardHtml.render(Mood("不明确", 0.0, 0, "", ""))
            .contains("信息不足，暂无可用证据或附注。"))
    }

    @Test fun `very long unicode text is truncated without splitting code points`() {
        val html = AnalysisCardHtml.render(Mood("平静", 0.0, 0, "", ""),
            AnalysisInput("😀".repeat(5000), "联系人"))

        assertTrue(html.contains("…（已截断）"))
        assertTrue(html.contains("😀"))
        assertTrue(html.length < 30000)
    }

    @Test fun `chat card menu alone offers a local html export`() {
        val menu = File("src/main/java/dev/jev/wechatmood/hook/MessageMenu.kt").readText()
        val chat = menu.substringAfter("fun showCardMenu(view: View, input: AnalysisInput)")
            .substringBefore("/** Card-owned actions")
        val other = menu.substringAfter("fun showCardMenu(view: View, reanalyze:")
            .substringBefore("private fun select")
        val export = File("src/main/java/dev/jev/wechatmood/report/AnalysisCardExport.kt").readText()

        assertTrue(chat.contains("生成网页版解读"))
        assertTrue(chat.contains("AnalysisCardExport.generate(view, input)"))
        assertFalse(other.contains("生成网页版解读"))
        assertTrue(export.contains(".html\""))
        assertTrue(export.contains("MoodStore.get(input.key)"))
        assertTrue(export.contains("还没有分析结果"))
        assertTrue(export.contains("ReportDownloads.publish"))
        assertTrue(export.contains("getExternalFilesDir"))
    }
}
