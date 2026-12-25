package dev.jev.wechatmood.report

import dev.jev.wechatmood.core.AnalysisInput
import dev.jev.wechatmood.core.ContextCoverage
import dev.jev.wechatmood.core.ContextMessage
import dev.jev.wechatmood.reply.ContactBackground
import dev.jev.wechatmood.core.Mood
import dev.jev.wechatmood.core.QuotedMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AnalysisCardHtmlTest {
    @Test fun `html is self contained and presents a polished responsive overview`() {
        val mood = Mood("开心", 0.6, 2, "",
            "意图解析：确认安排\n可能在意：时间\n情绪倾向：平和", intentFailed = true,
            emotions = mapOf("happy" to 0.75, "calm" to 0.25))
        val html = AnalysisCardHtml.render(mood,
            AnalysisInput("周末见吗？", "联系人", createdAt = 1_700_000_000_000, zoneId = "UTC"), now = 1_700_000_100_000)

        assertTrue(html.contains("<meta charset=\"utf-8\">"))
        assertTrue(html.contains("name=\"viewport\" content=\"width=device-width, initial-scale=1\""))
        assertTrue(html.contains("prefers-color-scheme: dark"))
        assertTrue(html.contains("@media (max-width: 420px)"))
        assertTrue(html.contains("@media print"))
        assertTrue(html.contains("言外 · 分析卡"))
        assertTrue(html.contains("周末见吗？"))
        assertTrue(html.contains("联系人"))
        assertTrue(html.contains("主情绪 · 开心"))
        assertTrue(html.contains("主要倾向：开心 75% · 平静 25%"))
        assertTrue(html.contains("风险提示 · 等级 2"))
        assertTrue(html.contains("解读不完整 · 仅供参考"))
        assertTrue(html.contains("情绪分布"))
        assertTrue(html.contains("width:75%"))
        assertTrue(html.contains("width:25%"))
        assertTrue(html.contains("role=\"meter\""))
        assertTrue(html.contains("意图解析"))
        assertTrue(html.contains("可能在意"))
        assertTrue(html.contains("情绪倾向"))
        assertTrue(html.contains("生成时间"))
        assertTrue(html.contains("2023-11-14 22:15:00 Z"))
        assertTrue(html.contains("言外 · 离线网页版"))
        assertTrue(html.contains("仅依据已有消息与分析结果生成，不代表对方的真实想法。请保管好含私人消息的文件。"))
        assertFalse(Regex("https?://|<script|<link|@import|url\\(", RegexOption.IGNORE_CASE).containsMatchIn(html))
    }

    @Test fun `stacked distribution totals one hundred and zero values are grouped`() {
        val html = AnalysisCardHtml.render(Mood("平静", 0.0, 0, "", "", emotions = mapOf(
            "开心" to 0.5, "平静" to 0.3, "失落" to 0.2)), now = 0)
        val segments = Regex("class=\"stack-segment tone-\\d+\" style=\"width:(\\d+)%\"")
            .findAll(html).map { it.groupValues[1].toInt() }.toList()
        assertEquals(listOf(50, 30, 20), segments)
        assertEquals(100, segments.sum())
        assertTrue(html.indexOf("开心</span><strong>50%</strong>") < html.indexOf("平静</span><strong>30%</strong>"))
        assertTrue(html.indexOf("平静</span><strong>30%</strong>") < html.indexOf("失落</span><strong>20%</strong>"))
        assertTrue(html.contains("其他（0%）：委屈、生气、缓和、焦虑、困惑、疲惫、不明确"))
        assertTrue(html.contains("class=\"emotion-row is-leading\""))
    }

    @Test fun `analysis sections retain line breaks list markers and semicolon clauses`() {
        val mood = Mood("不明确", 0.0, 0, "", """
            意图解析：
            1. 询问时间；
            2. 再确认安排
            可能在意：
            - 时间
            · 边界
            情绪倾向：平稳；稍显疲惫
        """.trimIndent())
        val html = AnalysisCardHtml.render(mood, now = 1_700_000_000_000)

        assertTrue(html.contains("<span class=\"section-index\">01</span><h2>意图解析</h2>"))
        assertTrue(html.contains("<ol class=\"answer-list\"><li>1. 询问时间；</li><li>2. 再确认安排</li></ol>"))
        assertTrue(html.contains("<ul class=\"answer-list\"><li>- 时间</li><li>· 边界</li></ul>"))
        assertTrue(html.contains("<p>平稳；</p><p>稍显疲惫</p>"))
        assertTrue(html.contains("<span class=\"section-index\">02</span><h2>可能在意</h2>"))
        assertTrue(html.contains("<span class=\"section-index\">03</span><h2>情绪倾向</h2>"))
    }

    @Test fun `context is ordered capped and includes coverage range and generation time`() {
        val context = (1..31).map { index ->
            ContextMessage("联系人", "合成上下文第 $index 条", 1_700_000_000_000 + index * 60_000L,
                isAfterTarget = index == 2)
        }
        val input = AnalysisInput("目标消息", "wxid_demo_chat", context = context, speaker = "联系人",
            createdAt = 1_700_000_000_000, zoneId = "UTC",
            coverage = ContextCoverage(source = "loaded_page", scanned = 12, omittedMedia = 2,
                omittedText = 1, truncated = true), analysisScope = "仅文字", contextBeforeLimit = 12, contextAfterLimit = 4)
        val html = AnalysisCardHtml.render(Mood("平静", 0.0, 0, "", ""), input, now = 1_700_000_100_000)

        assertTrue(html.contains("参考上下文"))
        assertTrue(html.contains("合成上下文第 1 条"))
        assertTrue(html.contains("合成上下文第 30 条"))
        assertFalse(html.contains("合成上下文第 31 条"))
        assertTrue(html.contains("另有 1 条未展示"))
        assertTrue(html.contains("<span class=\"context-position after\">之后</span>"))
        assertTrue(html.contains("<time>22:14</time>"))
        assertTrue(html.contains("本次范围：</strong>仅文字"))
        assertTrue(html.contains("扫描 12 条 · 省略图片 2 · 文本省略 1 · 截断 是 · 来源：loaded_page"))
        assertTrue(html.contains("目标之前 12 条 · 目标之后 4 条"))
        assertTrue(html.contains("生成时间"))
        assertTrue(html.contains("生成于 2023-11-14 22:15:00 Z"))
    }

    @Test fun `long context text is bounded in code points and visibly marked`() {
        val context = (1..24).map { index -> ContextMessage("联系人", "行$index" + "😀".repeat(300)) }
        val html = AnalysisCardHtml.render(Mood("平静", 0.0, 0, "", ""),
            AnalysisInput("目标", "联系人", context = context), now = 1_700_000_000_000)
        assertTrue(html.contains("…（已截断）"))
        assertTrue(html.contains("部分上下文文本已截断"))
        assertTrue(html.length < 60000)
    }

    @Test fun `new user and archive fields are escaped in every output section`() {
        val payload = "<script>alert(1)</script> </style> & \"quote\" '"
        val mood = Mood("不明确", 0.0, 0, payload, "意图解析：$payload\n可能在意：时间\n情绪倾向：平静")
        val input = AnalysisInput(payload, "联系人", context = listOf(ContextMessage(payload, payload)),
            quoted = QuotedMessage(payload, payload, 1, "demo-id", payload),
            coverage = ContextCoverage(source = payload), analysisScope = payload, background = ContactBackground(payload),
            supplement = payload, contactProfile = payload, contactVoiceStyle = payload)

        val html = AnalysisCardHtml.render(mood, input, now = 1_700_000_000_000)

        assertFalse(html.contains(payload))
        assertFalse(html.contains("<script>alert(1)</script>"))
        assertEquals(1, html.split("</style>").size - 1)
        assertTrue(html.contains("&lt;script&gt;alert(1)&lt;/script&gt;"))
        assertTrue(html.contains("&lt;/style&gt; &amp; &quot;quote&quot; &#39;"))
        assertTrue(html.contains("本次补充"))
        assertTrue(html.contains("参考背景（来自本机档案）"))
        assertTrue(html.contains("表达风格参考（来自本机档案）"))
        assertTrue(html.contains("引用内容"))
        assertTrue(html.contains("上下文覆盖"))
        assertTrue(html.contains("上下文上限"))
        assertTrue(html.contains("<span class=\"context-position\">之前</span>"))
    }

    @Test fun `empty input remains readable with friendly empty evidence`() {
        val html = AnalysisCardHtml.render(Mood("LLM 解读", 0.0, 0, "",
            listOf("意图解析：信息不足", "可能在意：信息不足", "情绪倾向：信息不足").joinToString("\n")),
            now = 1_700_000_000_000)

        assertTrue(html.contains("信息不足，暂无可用证据或附注。"))
        assertTrue(html.contains("信息不足，暂无可用情绪分布。"))
        assertTrue(html.contains("<h2>意图解析</h2>"))
        assertTrue(html.contains("2023-11-14 22:13:20 Z"))
    }

    @Test fun `very long unicode text is truncated without splitting code points`() {
        val html = AnalysisCardHtml.render(Mood("平静", 0.0, 0, "", ""),
            AnalysisInput("😀".repeat(5000), "联系人"), now = 1_700_000_000_000)

        assertTrue(html.contains("…（已截断）"))
        assertTrue(html.contains("😀"))
        assertTrue(html.length < 30000)
    }

    @Test fun `both card menus offer a local html export without requiring chat input`() {
        val menu = File("src/main/java/dev/jev/wechatmood/hook/MessageMenu.kt").readText()
        val chat = menu.substringAfter("fun showCardMenu(view: View, input: AnalysisInput)")
            .substringBefore("/** Same fixed eight actions")
        val other = menu.substringAfter("fun showCardMenu(view: View, reanalyze:")
            .substringBefore("private fun select")
        val export = File("src/main/java/dev/jev/wechatmood/report/AnalysisCardExport.kt").readText()

        assertTrue(chat.contains("CardMenuAction.WEB"))
        assertTrue(chat.contains("AnalysisCardExport.generate(view, input)"))
        assertTrue(chat.contains("CardMenuAction.EXPORT_IMAGE"))
        assertTrue(chat.contains("AnalysisCardExport.exportImage(view, input)"))
        assertTrue(File("src/main/java/dev/jev/wechatmood/hook/CardMenuModel.kt").readText()
            .contains("\"生成网页版解读\""))
        assertTrue(other.contains("CardMenuAction.WEB to generateWeb"))
        assertTrue(other.contains("CardMenuAction.EXPORT_IMAGE to exportImage"))
        assertTrue(File("src/main/java/dev/jev/wechatmood/hook/MomentsInlineAnalysisCard.kt").readText()
            .contains("AnalysisCardExport.generate(this, mood, lastOrigin)"))
        assertTrue(File("src/main/java/dev/jev/wechatmood/hook/MomentsInlineAnalysisCard.kt").readText()
            .contains("AnalysisCardExport.exportImage(this, mood, lastOrigin)"))
        assertTrue(export.contains(".html\""))
        assertTrue(export.contains("MoodStore.get(input.key)"))
        assertTrue(export.contains("还没有分析结果"))
        assertTrue(export.contains("ReportDownloads.publish"))
        assertTrue(export.contains("getExternalFilesDir"))
        assertTrue(export.contains("AnalysisCardHtml.render(mood, input, content = origin)"))
        assertTrue(export.contains("fun generateHtml(context: Context"))
        assertTrue(export.contains("ReportImages.saveAnalysis"))
        assertTrue(export.contains("AnalysisCardImage.render"))
        assertTrue(export.contains("yanwai-analysis-"))
        val history = File("src/main/java/dev/jev/wechatmood/hook/AnalysisHistoryDialog.kt").readText()
        assertTrue(history.contains("生成 HTML"))
        assertTrue(history.contains("导出图片"))
    }


    @Test fun `export content preserves descriptions quote interactions context and safe inline images`() {
        val content = AnalysisExportContent(kind = "chat", title = "聊天分析", talker = "synthetic-chat",
            speaker = "合成发言方", text = "[视频] 12秒\n[链接] 标题 · 描述 · example.com\n[表情]\n[文件] a.pdf · 1.2 MB",
            quotedName = "合成引用", quotedText = "引用内容", quotedType = "1", quotedUnavailable = "不可读取",
            context = listOf(ExportEntry("合成上下文发言方", "上下文 <文字>", after = true, quoted = "引用上下文")),
            extraLines = listOf("点赞：合成人员", "评论：合成评论", "可见范围：部分可见"),
            media = listOf(ExportMedia("image", "图片 <一>", "data:image/png;base64,iVBORw0KGgo="),
                ExportMedia("missing", "图片原图未能保存")))
        val html = AnalysisCardHtml.render(Mood("平静", 0.0, 0, "", "意图解析：合成意图"), content = content)
        assertTrue(html.contains("原文与媒体"))
        assertTrue(html.contains("[视频] 12秒"))
        assertTrue(html.contains("[链接] 标题 · 描述 · example.com"))
        assertTrue(html.contains("[表情]"))
        assertTrue(html.contains("[文件] a.pdf · 1.2 MB"))
        assertTrue(html.contains("&lt;文字&gt;"))
        assertTrue(html.contains("合成上下文发言方"))
        assertTrue(html.contains("引用上下文"))
        assertTrue(html.contains("<blockquote class=\"quoted\">"))
        assertTrue(html.contains("<li>点赞：合成人员</li>"))
        assertTrue(html.contains("src=\"data:image/png;base64,iVBORw0KGgo=\""))
        assertTrue(html.contains("alt=\"图片 &lt;一&gt;\""))
        assertTrue(html.contains("图片原图未能保存"))
        assertFalse(Regex("https?://|<script|<link|@import|url\\(", RegexOption.IGNORE_CASE).containsMatchIn(html))
    }

    @Test fun `html media budget omits overflow and refuses unsafe data uri attributes`() {
        val valid = "data:image/png;base64,iVBORw0KGgo="
        val content = AnalysisExportContent(media = (1..5).map { ExportMedia("image", "图片$it", valid) } +
            ExportMedia("image", "坏图", "javascript:alert(1)"))
        val html = AnalysisCardHtml.render(Mood("平静", 0.0, 0, "", ""), content = content)
        assertEquals(4, Regex("<img src=").findAll(html).count())
        assertTrue(html.contains("另有 1 项媒体未内嵌"))
        assertTrue(html.contains("坏图"))
        assertFalse(html.contains("javascript:"))
    }

    @Test fun `html with no input keeps a complete offline body and has no active network resources`() {
        val mood = Mood("LLM 解读", 0.0, 0, "",
            "意图解析：信息不足\n可能在意：希望获得回应\n情绪倾向：平静")
        val html = AnalysisCardHtml.render(mood, null, now = 1_700_000_000_000)
        assertTrue(html.contains("<body><main><article>"))
        assertTrue(html.contains("<footer>"))
        assertTrue(html.contains("<h2>意图解析</h2>"))
        assertFalse(Regex("https?://|<script|<link|@import|url\\(", RegexOption.IGNORE_CASE).containsMatchIn(html))
    }
}
