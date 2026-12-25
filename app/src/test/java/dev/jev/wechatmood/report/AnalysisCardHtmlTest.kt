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

    @Test fun `identity is collapsed by default while timestamps remain visible`() {
        val input = AnalysisInput("合成原文", "wxid_demo_contact", speaker = "合成发言方",
            createdAt = 1_700_000_000_000, zoneId = "UTC")
        val content = AnalysisExportContent(talker = "wxid_archive_fallback", speaker = "合成归档发言方",
            createdAt = 1_700_000_060_000, zoneId = "Asia/Shanghai")
        val html = AnalysisCardHtml.render(Mood("平静", 0.0, 0, "", ""), input,
            now = 1_700_000_100_000, content = content)
        val identity = collapsedFold(html, "meta-fold")
        val summary = identity.substringAfter("<summary>").substringBefore("</summary>")
        val visible = html.substringBefore(identity).substringAfter("<dl class=\"metadata\">").substringBefore("</dl>")

        assertTrue(summary.contains("<span class=\"meta-fold-title\">发言方与微信 ID</span>"))
        assertTrue(summary.contains("<span class=\"meta-fold-hint\">点击展开 / 收起</span>"))
        assertTrue(identity.contains("<dl class=\"metadata identity-metadata\">"))
        assertTrue(identity.contains("<dt>对象</dt><dd>wxid_demo_contact</dd>"))
        assertTrue(identity.contains("<dt>发言方</dt><dd>合成发言方</dd>"))
        assertTrue(identity.indexOf("<dt>对象</dt>") < identity.indexOf("<dt>发言方</dt>"))
        assertEquals("<div><dt>消息时间</dt><dd>2023-11-14 22:13:20 Z</dd></div>" +
            "<div><dt>生成时间</dt><dd>2023-11-14 22:15:00 Z</dd></div>", visible)
        assertFalse(identity.contains("<dt>消息时间</dt>"))
        assertFalse(identity.contains("<dt>生成时间</dt>"))
        assertFalse(visible.contains("<dt>对象</dt>"))
        assertFalse(visible.contains("<dt>发言方</dt>"))
        assertFalse(html.contains("wxid_archive_fallback"))
        assertFalse(html.contains("合成归档发言方"))
        assertTrue(html.contains("<details class=\"evidence-panel\" open>"))
    }

    @Test fun `identity falls back to export content and escapes both values`() {
        val content = AnalysisExportContent(talker = "wxid_<demo>&\"", speaker = "合成<发言方>&'",
            createdAt = 1_700_000_000_000, zoneId = "UTC")
        val html = AnalysisCardHtml.render(Mood("平静", 0.0, 0, "", ""), content = content,
            now = 1_700_000_100_000)
        val identity = collapsedFold(html, "meta-fold")
        val visible = html.substringBefore(identity).substringAfter("<dl class=\"metadata\">").substringBefore("</dl>")

        assertTrue(identity.contains("<dt>对象</dt><dd>wxid_&lt;demo&gt;&amp;&quot;</dd>"))
        assertTrue(identity.contains("<dt>发言方</dt><dd>合成&lt;发言方&gt;&amp;&#39;</dd>"))
        assertFalse(identity.contains(content.talker))
        assertFalse(identity.contains(content.speaker))
        assertTrue(visible.contains("<dt>消息时间</dt><dd>2023-11-14 22:13:20 Z</dd>"))
        assertTrue(visible.contains("<dt>生成时间</dt><dd>2023-11-14 22:15:00 Z</dd>"))
    }

    @Test fun `identity skips each blank field without replacing an explicit blank input`() {
        val content = AnalysisExportContent(talker = "wxid_archive_fallback", speaker = "合成归档发言方")
        val cases = listOf(
            AnalysisInput("合成原文", "wxid_demo_contact", speaker = " \n") to
                "<dt>对象</dt><dd>wxid_demo_contact</dd>",
            AnalysisInput("合成原文", " \t", speaker = "合成发言方") to
                "<dt>发言方</dt><dd>合成发言方</dd>",
        )
        cases.forEach { (input, expected) ->
            val html = AnalysisCardHtml.render(Mood("平静", 0.0, 0, "", ""), input,
                now = 1_700_000_000_000, content = content)
            val identity = collapsedFold(html, "meta-fold")
            assertTrue(identity.contains(expected))
            assertEquals(1, Regex("<dt>").findAll(identity).count())
            assertFalse(identity.contains("wxid_archive_fallback"))
            assertFalse(identity.contains("合成归档发言方"))
        }
    }

    @Test fun `missing identity omits the fold and still shows generation time`() {
        val blankInput = AnalysisInput("合成原文", " \t", speaker = " \n", zoneId = "UTC")
        val cases = listOf<Pair<AnalysisInput?, AnalysisExportContent?>>(
            null to null,
            blankInput to null,
            null to AnalysisExportContent(),
            blankInput to AnalysisExportContent(talker = "wxid_archive_fallback", speaker = "合成归档发言方"),
        )
        cases.forEach { (input, content) ->
            val html = AnalysisCardHtml.render(Mood("平静", 0.0, 0, "", ""), input,
                now = 1_700_000_000_000, content = content)
            assertFalse(html.contains("<details class=\"meta-fold\""))
            assertFalse(html.contains("<dl class=\"metadata identity-metadata\">"))
            assertTrue(html.contains("<dl class=\"metadata\"><div><dt>生成时间</dt>"))
            assertFalse(html.contains("<dt>消息时间</dt>"))
        }
    }

    @Test fun `origin is collapsed and counts unicode characters media and notes`() {
        val text = "合成😀\n原文"
        val content = AnalysisExportContent(kind = "moments", text = text,
            extraLines = listOf("合成附注"),
            media = listOf(ExportMedia("emoji", "合成表情", "data:image/png;base64,iVBORw0KGgo=")))
        val html = AnalysisCardHtml.render(Mood("平静", 0.0, 0, "", ""), content = content,
            now = 1_700_000_000_000)
        val origin = collapsedFold(html, "origin-fold")
        val summary = origin.substringAfter("<summary>").substringBefore("</summary>")
        val body = origin.substringAfter("<div class=\"origin-body\">")

        assertTrue(html.contains("<section class=\"origin-section\">" + origin + "</section>"))
        assertTrue(summary.contains("<span class=\"origin-title\">原文与媒体</span>"))
        assertTrue(summary.contains("<span class=\"origin-meta\">原文 6 字 · 媒体 1 项 · 附注 1 条</span>"))
        assertFalse(summary.contains(text))
        assertTrue(body.contains("朋友圈原文"))
        assertTrue(body.contains("<p class=\"origin-text\">" + text + "</p>"))
        assertTrue(body.contains("<li>合成附注</li>"))
        assertTrue(body.contains("<img src=\"data:image/png;base64,iVBORw0KGgo=\""))
        assertTrue(body.contains("合成表情"))
        assertFalse(Regex("https?://|<script|<link|@import|url\\(|\\son[a-z]+\\s*=",
            RegexOption.IGNORE_CASE).containsMatchIn(html))
    }

    @Test fun `empty origin is collapsed with zero counts and a readable placeholder`() {
        val html = AnalysisCardHtml.render(Mood("平静", 0.0, 0, "", ""), content = AnalysisExportContent(),
            now = 1_700_000_000_000)
        val origin = collapsedFold(html, "origin-fold")
        val summary = origin.substringAfter("<summary>").substringBefore("</summary>")

        assertTrue(summary.contains("原文与媒体"))
        assertTrue(summary.contains("<span class=\"origin-meta\">原文 0 字 · 媒体 0 项</span>"))
        assertFalse(summary.contains("附注"))
        assertTrue(origin.contains("<div class=\"origin-body\">"))
        assertTrue(origin.contains("聊天原文"))
        assertTrue(origin.contains("<p class=\"origin-text\">（无文字内容）</p>"))
        assertFalse(origin.contains("<img "))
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
        assertFalse(html.contains("<details class=\"meta-fold\""))
        assertFalse(html.contains("<details class=\"origin-fold\""))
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
                ExportMedia("missing", "图片原图未能保存")), scope = "合成分析范围", supplement = "合成本次补充")
        val html = AnalysisCardHtml.render(Mood("平静", 0.0, 0, "", "意图解析：合成意图"), content = content)
        val origin = collapsedFold(html, "origin-fold")
        val summary = origin.substringAfter("<summary>").substringBefore("</summary>")
        val body = origin.substringAfter("<div class=\"origin-body\">")
        assertTrue(summary.contains("原文与媒体"))
        assertTrue(summary.contains("原文 ${content.text.codePointCount(0, content.text.length)} 字 · 媒体 2 项 · 附注 3 条"))
        assertTrue(body.contains(content.text))
        assertTrue(body.contains("引用对象：合成引用"))
        assertTrue(body.contains("引用内容"))
        assertTrue(body.contains("内容类型：1"))
        assertTrue(body.contains("无法读取：不可读取"))
        assertTrue(body.contains("<blockquote class=\"quoted\">"))
        assertTrue(body.contains("<li>点赞：合成人员</li>"))
        assertTrue(body.contains("<li>评论：合成评论</li>"))
        assertTrue(body.contains("<li>可见范围：部分可见</li>"))
        assertTrue(body.contains("<img src=\"data:image/png;base64,iVBORw0KGgo=\""))
        assertTrue(body.contains("图片原图未能保存"))
        assertTrue(html.contains("合成分析范围"))
        assertTrue(html.contains("合成本次补充"))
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
        val origin = collapsedFold(html, "origin-fold")
        val summary = origin.substringAfter("<summary>").substringBefore("</summary>")
        val body = origin.substringAfter("<div class=\"origin-body\">")
        assertTrue(summary.contains("原文 0 字 · 媒体 6 项"))
        assertEquals(4, Regex("<img src=").findAll(body).count())
        assertTrue(body.contains("另有 1 项媒体未内嵌"))
        assertTrue(body.contains("坏图"))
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
        assertFalse(html.contains("<details class=\"meta-fold\""))
        assertFalse(html.contains("<details class=\"origin-fold\""))
        assertFalse(Regex("https?://|<script|<link|@import|url\\(", RegexOption.IGNORE_CASE).containsMatchIn(html))
    }

    private fun collapsedFold(html: String, className: String): String {
        val blocks = Regex("""<details class="$className"[^>]*>.*?</details>""", RegexOption.DOT_MATCHES_ALL)
            .findAll(html).toList()
        assertEquals("Expected one $className details block", 1, blocks.size)
        val block = blocks.single().value
        assertEquals("The fold must be closed by default", """<details class="$className">""",
            block.substringBefore('>') + ">")
        return block
    }
}
