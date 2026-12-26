package dev.jev.wechatmood.report

import dev.jev.wechatmood.core.AnalysisInput
import dev.jev.wechatmood.core.ContextCoverage
import dev.jev.wechatmood.core.ContextMessage
import dev.jev.wechatmood.reply.ContactBackground
import dev.jev.wechatmood.core.Mood
import dev.jev.wechatmood.core.QuotedMessage
import dev.jev.wechatmood.hook.ContactIdentity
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
        assertTrue(identity.contains("<dd class=\"wxid-fields\"><span class=\"wxid-value\">wxid_demo_contact</span></dd>"))
        assertTrue(identity.contains("<dt>发言方</dt><dd>合成发言方</dd>"))
        assertTrue(identity.indexOf("<dt>对象 <label") < identity.indexOf("<dt>发言方</dt>"))
        assertEquals("<div><dt>消息时间</dt><dd>2023-11-14 22:13:20 Z</dd></div>" +
            "<div><dt>生成时间</dt><dd>2023-11-14 22:15:00 Z</dd></div>", visible)
        assertFalse(identity.contains("<dt>消息时间</dt>"))
        assertFalse(identity.contains("<dt>生成时间</dt>"))
        assertFalse(visible.contains("<dt>对象 "))
        assertFalse(visible.contains("<dt>发言方</dt>"))
        assertFalse(html.contains("wxid_archive_fallback"))
        assertFalse(html.contains("合成归档发言方"))
        assertTrue(html.contains("<details class=\"evidence-panel\" open>"))
    }

    @Test fun `identity falls back to export content and escapes wxid alias and speaker`() {
        val content = AnalysisExportContent(talker = "wxid_<demo>&\"'", alias = "demo_<alias>&\"'", speaker = "合成<发言方>&\"'",
            createdAt = 1_700_000_000_000, zoneId = "UTC")
        val html = AnalysisCardHtml.render(Mood("平静", 0.0, 0, "", ""), content = content,
            now = 1_700_000_100_000)
        val identity = collapsedFold(html, "meta-fold")
        val visible = html.substringBefore(identity).substringAfter("<dl class=\"metadata\">").substringBefore("</dl>")

        assertTrue(identity.contains("<span class=\"wxid-value\">wxid_&lt;demo&gt;&amp;&quot;&#39;</span>"))
        assertTrue(identity.contains("<dt>发言方</dt><dd>合成&lt;发言方&gt;&amp;&quot;&#39;</dd>"))
        assertTrue(identity.contains("<span class=\"wxid-alias\">微信号：demo_&lt;alias&gt;&amp;&quot;&#39;</span>"))
        assertFalse(identity.contains(content.alias))
        assertFalse(identity.contains(content.talker))
        assertFalse(identity.contains(content.speaker))
        assertTrue(visible.contains("<dt>消息时间</dt><dd>2023-11-14 22:13:20 Z</dd>"))
        assertTrue(visible.contains("<dt>生成时间</dt><dd>2023-11-14 22:15:00 Z</dd>"))
    }

    @Test fun `identity skips each unavailable field and preserves an explicitly blank talker`() {
        val content = AnalysisExportContent(talker = "wxid_archive_fallback")
        val cases = listOf(
            AnalysisInput("合成原文", "wxid_demo_contact", speaker = " \n") to
                "<span class=\"wxid-value\">wxid_demo_contact</span>",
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
            blankInput to AnalysisExportContent(talker = "wxid_archive_fallback", alias = "demo_alias"),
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

        val section = html.substringAfter("<section class=\"context-section\">").substringBefore("</section>")
        assertTrue(section.startsWith("<details class=\"context-fold\"><summary>"))
        assertFalse(html.contains("<details class=\"context-fold\" open"))
        assertTrue(section.substringAfter("<summary>").substringBefore("</summary>").contains(
            "<span class=\"context-fold-title\">参考上下文</span>"))
        assertTrue(section.contains("共 31 条 · 之前 30 · 之后 1 · 另有 1 条未展示"))
        assertTrue(section.contains("<div class=\"context-body\"><p class=\"muted section-lead\">按原顺序展示"))
        assertTrue(section.contains("<details class=\"scope-details\">"))
        assertTrue(section.endsWith("</div></details>"))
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

    @Test fun `alias appears below wxid and the accessible eye toggles both fields using css only`() {
        val html = AnalysisCardHtml.render(Mood("平静", 0.0, 0, "", ""), content = AnalysisExportContent(
            talker = "wxid_demo_contact", speaker = "合成发言方", alias = "demo_alias"))
        val identity = collapsedFold(html, "meta-fold")
        assertTrue(identity.contains("<input type=\"checkbox\" id=\"hide-wxid\" class=\"wxid-toggle\""))
        assertFalse(identity.substringAfter("<input ").substringBefore('>').contains("checked"))
        assertEquals(1, Regex("id=\"hide-wxid\"").findAll(identity).count())
        assertTrue(identity.contains("<dt>对象 <label class=\"wxid-eye\" for=\"hide-wxid\""))
        assertTrue(identity.contains("aria-label=\"隐藏或显示微信 ID 与微信号\""))
        assertTrue(identity.contains("<dd class=\"wxid-fields\"><span class=\"wxid-value\">wxid_demo_contact</span>" +
            "<span class=\"wxid-alias\">微信号：demo_alias</span></dd>"))
        assertTrue(identity.contains("<dd class=\"wxid-hidden\" aria-live=\"polite\">微信 ID 与微信号已隐藏</dd>"))
        assertTrue(html.contains(".wxid-toggle:checked ~ .wxid-fields{display:none}"))
        assertTrue(html.contains(".wxid-hidden{display:none}"))
        assertTrue(html.contains(".wxid-toggle:checked ~ .wxid-hidden{display:block"))
        assertTrue(html.contains(".wxid-toggle:checked ~ dt .eye-open{display:none}"))
        assertTrue(html.contains(".wxid-toggle:checked ~ dt .eye-closed{display:inline-flex}"))
        assertTrue(html.contains(".wxid-toggle:focus-visible ~ dt .wxid-eye { outline: 2px solid var(--accent)"))
        assertFalse(Regex("https?://|<script|<link|@import|url\\(|\\son[a-z]+\\s*=",
            RegexOption.IGNORE_CASE).containsMatchIn(html))
    }

    @Test fun `missing or whitespace alias omits its node and missing talker omits the entire object`() {
        val mood = Mood("平静", 0.0, 0, "", "")
        listOf("", " ", "\t\n").forEach { alias ->
            val html = AnalysisCardHtml.render(mood, content = AnalysisExportContent(talker = "wxid_demo_contact",
                speaker = "合成发言方", alias = alias))
            assertFalse(html.contains("class=\"wxid-alias\""))
            assertFalse(html.contains("微信号："))
            assertTrue(collapsedFold(html, "meta-fold").contains("微信 ID 已隐藏"))
        }
        val legacy = AnalysisExportContent.fromJson("{\"talker\":\"wxid_demo_contact\",\"alias\":null}")!!
        assertFalse(AnalysisCardHtml.render(mood, content = legacy).contains("class=\"wxid-alias\""))
        val noTalker = AnalysisCardHtml.render(mood, content = AnalysisExportContent(
            speaker = "合成发言方", alias = "demo_alias"))
        val identity = collapsedFold(noTalker, "meta-fold")
        assertEquals("<div><dt>发言方</dt><dd>合成发言方</dd></div>",
            identity.substringAfter("<dl class=\"metadata identity-metadata\">").substringBefore("</dl>"))
        assertFalse(identity.contains("hide-wxid"))
        assertFalse(identity.contains("demo_alias"))
    }

    @Test fun `generic or blank input speaker uses saved nickname and updates generic context`() {
        val mood = Mood("平静", 0.0, 0, "", "")
        val content = AnalysisExportContent(talker = "wxid_demo_contact", speaker = "合成微信昵称", alias = "demo_alias")
        listOf("对方", "", " \n").forEach { speaker ->
            val input = AnalysisInput("合成原文", "wxid_demo_contact", speaker = speaker,
                context = listOf(ContextMessage("对方", "合成前文"), ContextMessage("我", "合成后文")))
            val html = AnalysisCardHtml.render(mood, input, content = content)
            assertTrue(collapsedFold(html, "meta-fold").contains("<dt>发言方</dt><dd>合成微信昵称</dd>"))
            val context = html.substringAfter("<section class=\"context-section\">").substringBefore("</section>")
            assertTrue(context.contains("<strong>合成微信昵称</strong>"))
            assertTrue(context.contains("<strong>我</strong>"))
            assertFalse(context.contains("<strong>对方</strong>"))
        }
        val blankTalker = AnalysisCardHtml.render(mood, AnalysisInput("合成原文", " ", speaker = " "), content = content)
        val identity = collapsedFold(blankTalker, "meta-fold")
        assertTrue(identity.contains("<dt>发言方</dt><dd>合成微信昵称</dd>"))
        assertFalse(identity.contains("hide-wxid"))
    }

    @Test fun `outgoing roles and explicit group names remain stable while generic context labels remain intact`() {
        val mood = Mood("平静", 0.0, 0, "", "")
        listOf("wxid_demo_contact" to "我", "demo_group@chatroom" to "合成群成员").forEach { (talker, speaker) ->
            val html = AnalysisCardHtml.render(mood, AnalysisInput("合成原文", talker, speaker = speaker,
                context = listOf(ContextMessage("对方", "合成前文"))),
                content = AnalysisExportContent(speaker = "合成微信昵称"))
            val identity = collapsedFold(html, "meta-fold")
            assertTrue(identity.contains("<dt>发言方</dt><dd>$speaker</dd>"))
            assertTrue(html.contains("<strong>对方</strong>"))
            assertTrue(identity.contains(talker))
        }
    }

    @Test fun `saved context alone is collapsed with counts and quotes and empty context has no fold`() {
        val mood = Mood("平静", 0.0, 0, "", "")
        val origin = AnalysisExportContent(speaker = "合成发言方", context = listOf(
            ExportEntry("对方", "合成前文", quoted = "合成引用"), ExportEntry("我", "合成后文", after = true)))
        val html = AnalysisCardHtml.render(mood, content = origin)
        val section = html.substringAfter("<section class=\"context-section\">").substringBefore("</section>")
        assertTrue(section.startsWith("<details class=\"context-fold\"><summary>"))
        assertTrue(section.contains("<span class=\"context-fold-meta\">共 2 条 · 之前 1 · 之后 1</span>"))
        assertTrue(section.contains("合成前文"))
        assertTrue(section.contains("合成后文"))
        assertTrue(section.contains("引用：合成引用"))
        assertTrue(section.contains("<strong>合成发言方</strong>"))
        assertFalse(section.contains("未展示"))
        assertFalse(section.contains("<details class=\"context-fold\" open"))
        listOf(AnalysisCardHtml.render(mood), AnalysisCardHtml.render(mood, content = origin.copy(context = emptyList())),
            AnalysisCardHtml.render(mood, AnalysisInput("合成原文", "wxid_demo_contact"))).forEach { empty ->
            assertFalse(empty.contains("<details class=\"context-fold\""))
            assertFalse(empty.contains("<section class=\"context-section\">"))
        }
    }

    @Test fun `identity and context controls share responsive focusable theme colors with readable contrast`() {
        val html = AnalysisCardHtml.render(Mood("平静", 0.0, 0, "", ""))
        val palettes = Regex(":root \\{([^}]+)}").findAll(html).map { it.groupValues[1] }.toList()
        assertEquals(2, palettes.size)
        fun luminance(hex: String): Double {
            val channels = listOf(1, 3, 5).map { offset -> hex.substring(offset, offset + 2).toInt(16) / 255.0 }
                .map { if (it <= 0.04045) it / 12.92 else Math.pow((it + 0.055) / 1.055, 2.4) }
            return channels[0] * 0.2126 + channels[1] * 0.7152 + channels[2] * 0.0722
        }
        palettes.forEach { palette ->
            fun color(name: String) = Regex("--$name: (#[0-9a-f]{6})").find(palette)!!.groupValues[1]
            listOf("muted", "accent").forEach { name ->
                val levels = listOf(luminance(color(name)), luminance(color("note"))).sorted()
                assertTrue("$name contrast must reach 4.5:1", (levels[1] + 0.05) / (levels[0] + 0.05) >= 4.5)
            }
        }
        assertTrue(html.contains(".wxid-value { display: block; word-break: break-all; }"))
        assertTrue(html.contains(".wxid-alias { display: block;"))
        val narrow = html.substringAfter("@media (max-width: 420px)").substringBefore("@media print")
        assertTrue(narrow.contains(".origin-meta, .context-fold-meta { order: 1; flex-basis: 100%; }"))
        assertTrue(narrow.contains(".origin-body, .context-body { padding: 0 12px 12px; }"))
        assertTrue(html.contains(".context-fold > summary:focus-visible"))
        assertTrue(html.contains(".context-fold[open] > summary::after"))
        assertTrue(html.contains(".evidence-panel > summary { display: flex; justify-content: space-between;"))
    }

    @Test fun `eye uses two crisp inline svg paths with pupils and an explicit off slash without scripts or links`() {
        val html = AnalysisCardHtml.render(Mood("平静", 0.0, 0, "", ""), content = AnalysisExportContent(
            talker = "wxid_demo_a", speaker = "合成成员甲"))
        val identity = collapsedFold(html, "meta-fold")
        val icons = Regex("<svg[^>]+>.*?</svg>").findAll(identity).map { it.value }.toList()
        assertEquals(2, icons.size)
        assertTrue(icons.first().contains("class=\"eye-icon eye-open\""))
        assertTrue(icons.last().contains("class=\"eye-icon eye-closed\""))
        icons.forEach { icon ->
            assertTrue(icon.contains("viewBox=\"0 0 24 24\" aria-hidden=\"true\" focusable=\"false\""))
            assertTrue(icon.contains("<path d=\"M12 5.2C6.9"))
            assertTrue(icon.contains("fill=\"none\" stroke=\"currentColor\" stroke-width=\"1.9\""))
            assertTrue(icon.contains("<circle cx=\"12\" cy=\"12\" r=\"3.1\" fill=\"currentColor\"/>"))
        }
        assertTrue(icons.last().contains("<path d=\"M3.5 3.5 20.5 20.5\""))
        assertTrue(icons.last().contains("stroke-linecap=\"round\""))
        assertTrue(identity.contains("role=\"button\" tabindex=\"-1\" title=\"隐藏 / 显示微信 ID 与微信号\""))
        assertTrue(html.contains("min-width: 28px; min-height: 28px;"))
        assertTrue(html.contains(".wxid-eye svg { width: 18px; height: 18px; display: block; }"))
        assertTrue(html.contains(".wxid-eye .eye-closed{display:none}"))
        assertTrue(html.contains(".wxid-toggle:checked ~ dt .eye-open{display:none}"))
        assertTrue(html.contains(".wxid-toggle:checked ~ dt .eye-closed{display:inline-flex}"))
        assertTrue(html.contains(".wxid-toggle:checked ~ .wxid-fields{display:none}"))
        assertTrue(html.contains(".wxid-eye:hover, .wxid-toggle:focus-visible ~ dt .wxid-eye"))
        assertFalse(html.contains(".eye-open::after"))
        assertFalse(html.contains(".eye-closed::before"))
        assertFalse(Regex("http|xmlns=|url\\(|<script|<link|@import|\\son[a-z]+\\s*=",
            RegexOption.IGNORE_CASE).containsMatchIn(html))
    }

    @Test fun `group object lists every speaking member once and input wxids cannot override saved nickname displays`() {
        val input = AnalysisInput("合成原文", "synthetic-chat@chatroom", speaker = "wxid_demo_a", context = listOf(
            ContextMessage("wxid_demo_b", "合成前文", 10), ContextMessage("我", "合成我的后文", 30, isAfterTarget = true),
            ContextMessage("wxid_demo_a", "合成目标前文", 5), ContextMessage("合成群昵称", "合成名字前文", 2)))
        val content = AnalysisExportOrigin.fromChat(input, identities = mapOf(
            "wxid_demo_a" to ContactIdentity("合成成员甲", alias = "demo_a"),
            "wxid_demo_b" to ContactIdentity("合成成员乙", alias = "demo_b")),
            groupName = "合成群名", memberGroupNames = mapOf("wxid_demo_a" to "合成群昵称甲"))
        listOf<AnalysisInput?>(input, null).forEach { current ->
            val html = AnalysisCardHtml.render(Mood("平静", 0.0, 0, "", ""), current, content = content)
            val identity = collapsedFold(html, "meta-fold")
            val fields = identity.substringAfter("<dd class=\"wxid-fields\">").substringBefore("</dd>")
            assertTrue(fields.startsWith("<div class=\"group-head\"><span class=\"group-name\">合成群名</span>" +
                "<span class=\"wxid-value group-room-id\">synthetic-chat@chatroom</span></div><div class=\"wxid-members\">"))
            val members = fields.substringAfter("<div class=\"wxid-members\">")
            assertEquals(2, Regex("class=\"wxid-member\"").findAll(members).count())
            assertTrue(members.contains("<div class=\"wxid-member\"><span class=\"wxid-group-name\">合成群昵称甲</span> · " +
                "<span class=\"wxid-name\">合成成员甲</span><span class=\"wxid-value\">wxid_demo_a</span>" +
                "<span class=\"wxid-alias\">微信号：demo_a</span></div>"))
            assertTrue(members.contains("<div class=\"wxid-member\"><span class=\"wxid-name\">合成成员乙</span>" +
                "<span class=\"wxid-value\">wxid_demo_b</span><span class=\"wxid-alias\">微信号：demo_b</span></div>"))
            assertTrue(members.indexOf("wxid_demo_a") < members.indexOf("wxid_demo_b"))
            assertFalse(fields.contains("我"))
            assertEquals(1, Regex("id=\"hide-wxid\"").findAll(identity).count())
            assertEquals(2, Regex("<svg ").findAll(identity).count())
            assertTrue(identity.contains("<dt>发言方</dt><dd>合成成员甲</dd>"))
            assertTrue(identity.contains("<dd class=\"wxid-hidden\" aria-live=\"polite\">微信 ID 与微信号已隐藏</dd>"))
            assertTrue(html.contains(".wxid-toggle:checked ~ .wxid-fields{display:none}"))
            assertTrue(html.contains("synthetic-chat@chatroom"))
            val context = html.substringAfter("<section class=\"context-section\">").substringBefore("</section>")
            listOf("合成成员甲", "合成成员乙", "我", "合成群昵称").forEach {
                assertTrue(context.contains("<strong>$it</strong>"))
            }
            assertTrue(context.contains("共 4 条 · 之前 3 · 之后 1"))
            assertTrue(context.contains("<span class=\"context-position after\">之后</span>"))
            assertFalse(context.contains("wxid_"))
            assertFalse(Regex("http|xmlns=|url\\(|<script|<link|@import", RegexOption.IGNORE_CASE).containsMatchIn(html))
        }
        assertEquals("wxid_demo_a", input.speaker)
        assertEquals("wxid_demo_b", input.context.first().speaker)
    }

    @Test fun `unenriched old group snapshots show room and available speaking ids while preserving self`() {
        val mood = Mood("平静", 0.0, 0, "", "")
        val saved = AnalysisExportContent.fromJson("""{"talker":"synthetic-chat@chatroom","speaker":"wxid_demo_a",
            "alias":"room_alias","context":[{"speaker":"wxid_demo_b","text":"合成前文"},
            {"speaker":"我","text":"合成我的前文"},{"speaker":"wxid_demo_a","text":"合成重复前文"}]}""")!!
        val html = AnalysisCardHtml.render(mood, content = saved)
        val identity = collapsedFold(html, "meta-fold")
        assertEquals(2, Regex("class=\"wxid-member\"").findAll(identity).count())
        assertTrue(identity.contains("<span class=\"wxid-value\">wxid_demo_a</span>"))
        assertTrue(identity.contains("<span class=\"wxid-value\">wxid_demo_b</span>"))
        assertTrue(identity.contains("<dt>发言方</dt><dd>wxid_demo_a</dd>"))
        assertFalse(identity.contains("class=\"wxid-alias\""))
        assertFalse(html.contains("room_alias"))
        assertTrue(html.contains("synthetic-chat@chatroom"))
        assertTrue(html.contains("<strong>我</strong>"))
        val inputOnly = AnalysisCardHtml.render(mood, AnalysisInput("合成原文", "synthetic-chat@chatroom",
            speaker = "wxid_demo_a", context = listOf(ContextMessage("wxid_demo_b", "合成前文"))))
        assertEquals(2, Regex("class=\"wxid-member\"").findAll(inputOnly).count())
        assertTrue(inputOnly.contains("synthetic-chat@chatroom"))
    }

    @Test fun `content chatroom fallback is used when supplied input talker is blank`() {
        val html = AnalysisCardHtml.render(Mood("平静", 0.0, 0, "", ""),
            AnalysisInput("合成原文", "", speaker = "wxid_demo_a",
                context = listOf(ContextMessage("wxid_demo_b", "合成前文"))), content = AnalysisExportContent(
                talker = "synthetic-chat@chatroom", speaker = "wxid_demo_a",
                context = listOf(ExportEntry("wxid_demo_b", "合成前文"))))
        val identity = collapsedFold(html, "meta-fold")
        assertTrue(identity.contains("<dt>发言方</dt><dd>wxid_demo_a</dd>"))
        assertTrue(identity.contains("<span class=\"wxid-value\">wxid_demo_a</span>"))
        assertTrue(identity.contains("<span class=\"wxid-value\">wxid_demo_b</span>"))
        assertTrue(html.contains("synthetic-chat@chatroom"))
        assertTrue(html.contains("<strong>wxid_demo_b</strong>"))
    }

    @Test fun `groups with only display names unknown members or self still show the room identity`() {
        val mood = Mood("平静", 0.0, 0, "", "")
        listOf("合成群昵称", "我", "对方（群成员未知）", "").forEach { speaker ->
            val origin = AnalysisExportContent(talker = "synthetic-chat@chatroom", speaker = speaker,
                alias = "room_alias", context = listOf(ExportEntry("我", "合成我的前文"),
                    ExportEntry("合成上下文昵称", "合成前文")))
            val html = AnalysisCardHtml.render(mood, content = origin)
            val identity = collapsedFold(html, "meta-fold")
            assertTrue(identity.contains("<div class=\"identity-id\" data-group=\"true\">"))
            assertTrue(identity.contains("<span class=\"wxid-value group-room-id\">synthetic-chat@chatroom</span>"))
            assertTrue(identity.contains("id=\"hide-wxid\""))
            assertFalse(identity.contains("class=\"wxid-member\""))
            assertTrue(identity.contains("微信 ID 与微信号已隐藏"))
            assertFalse(html.contains("room_alias"))
            if (speaker.isNotBlank()) assertTrue(identity.contains("<dt>发言方</dt><dd>$speaker</dd>"))
            else assertFalse(identity.contains("<dt>发言方</dt>"))
        }
    }

    @Test fun `group member names and aliases are escaped and saved participant names resolve raw context ids`() {
        val content = AnalysisExportContent(talker = "synthetic-chat@chatroom", speaker = "wxid_demo_a",
            participants = listOf(ExportIdentity("wxid_demo_a", "合成<成员>&\"'", "demo_<a>&\"'"),
                ExportIdentity("wxid_demo_b", "合成成员乙")), context = listOf(ExportEntry("wxid_demo_b", "合成前文")))
        val html = AnalysisCardHtml.render(Mood("平静", 0.0, 0, "", ""), content = content)
        val identity = collapsedFold(html, "meta-fold")
        assertTrue(identity.contains("<span class=\"wxid-name\">合成&lt;成员&gt;&amp;&quot;&#39;</span>"))
        assertTrue(identity.contains("<span class=\"wxid-alias\">微信号：demo_&lt;a&gt;&amp;&quot;&#39;</span>"))
        assertTrue(identity.contains("<dt>发言方</dt><dd>合成&lt;成员&gt;&amp;&quot;&#39;</dd>"))
        assertFalse(identity.contains(content.participants.first().name))
        assertFalse(identity.contains(content.participants.first().alias))
        assertEquals(1, Regex("class=\"wxid-alias\"").findAll(identity).count())
        assertTrue(html.contains("<strong>合成成员乙</strong>"))
        assertTrue(html.contains("synthetic-chat@chatroom"))
    }

    @Test fun `group participant styles support narrow wrapping without nested metadata boxes`() {
        val html = AnalysisCardHtml.render(Mood("平静", 0.0, 0, "", ""))
        assertTrue(html.contains(".group-head { display: flex; flex-wrap: wrap; align-items: baseline; gap: 4px 8px;"))
        assertTrue(html.contains(".group-name { font-weight: 750; color: var(--ink); font-size: 13px; }"))
        assertTrue(html.contains(".wxid-members { display: grid; gap: 10px; min-width: 0; }"))
        assertTrue(html.contains(".wxid-member { min-width: 0; padding: 8px 10px; border: 1px solid var(--line);"))
        assertTrue(html.contains(".wxid-group-name, .wxid-name { color: var(--ink); font-weight: 650; }"))
        assertTrue(html.contains(".wxid-member .wxid-value, .group-room-id { display: block; color: var(--muted);"))
        assertTrue(html.contains(".wxid-value { display: block; word-break: break-all; }"))
        assertTrue(html.contains(".identity-id[data-group] { grid-column: 1 / -1; }"))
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

    @Test fun `group object starts with room name and id then pairs group and contact names with each wxid`() {
        val content = AnalysisExportContent(talker = "synthetic-chat@chatroom", groupName = "合成<群名>&",
            participants = listOf(ExportIdentity("wxid_demo_a", "合成微信昵称甲", "demo_a", "合成群昵称甲"),
                ExportIdentity("wxid_demo_b", "合成微信昵称乙")))
        val html = AnalysisCardHtml.render(Mood("平静", 0.0, 0, "", ""), content = content)
        val identity = collapsedFold(html, "meta-fold")
        val objectStart = identity.indexOf("<dt>对象 <label")
        val fieldStart = identity.indexOf("<dd class=\"wxid-fields\">")
        val members = identity.substring(fieldStart).substringAfter("<dd class=\"wxid-fields\">").substringBefore("</dd>")
        assertTrue(objectStart in 0 until fieldStart)
        assertTrue(members.startsWith("<div class=\"group-head\"><span class=\"group-name\">合成&lt;群名&gt;&amp;</span>" +
            "<span class=\"wxid-value group-room-id\">synthetic-chat@chatroom</span></div><div class=\"wxid-members\">"))
        assertEquals(2, Regex("<div class=\"wxid-member\">").findAll(members).count())
        assertEquals(1, Regex("class=\"wxid-group-name\"").findAll(members).count())
        assertTrue(members.contains("<span class=\"wxid-group-name\">合成群昵称甲</span> · " +
            "<span class=\"wxid-name\">合成微信昵称甲</span><span class=\"wxid-value\">wxid_demo_a</span>" +
            "<span class=\"wxid-alias\">微信号：demo_a</span>"))
        assertTrue(members.contains("<span class=\"wxid-name\">合成微信昵称乙</span>" +
            "<span class=\"wxid-value\">wxid_demo_b</span></div>"))
        assertTrue(html.contains(".wxid-toggle:checked ~ .wxid-fields{display:none}"))
        assertTrue(identity.contains("微信 ID 与微信号已隐藏"))
        assertFalse(Regex("http|xmlns=|url\\(|<script", RegexOption.IGNORE_CASE).containsMatchIn(html))
    }
}
