package dev.jev.wechatmood.report

import dev.jev.wechatmood.core.AnalysisInput
import dev.jev.wechatmood.core.CardDisplaySettings
import dev.jev.wechatmood.core.Mood
import dev.jev.wechatmood.hook.AnalysisCardContent
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

object AnalysisCardHtml {
    private val headings = listOf("意图解析：", "可能在意：", "情绪倾向：")
    private val date = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss XXX", Locale.ROOT)

    fun render(mood: Mood, input: AnalysisInput? = null): String {
        val lines = AnalysisCardContent.lines(mood, CardDisplaySettings())
        val sections = headings.map { heading ->
            heading.removeSuffix("：") to (lines.firstOrNull { it.label == heading }
                ?.text?.removePrefix(heading)?.takeIf(String::isNotBlank) ?: "信息不足")
        }
        val metadata = buildList {
            input?.talker?.takeIf(String::isNotBlank)?.let { add("对象" to it) }
            input?.speaker?.takeIf(String::isNotBlank)?.let { add("发言方" to it) }
            if (input != null && input.createdAt > 0) {
                runCatching { date.format(Instant.ofEpochMilli(input.createdAt).atZone(ZoneId.of(input.zoneId))) }
                    .getOrNull()?.let { add("消息时间" to it) }
            }
        }
        val evidence = buildList {
            input?.text?.takeIf(String::isNotBlank)?.let { add("原文（截取）" to excerpt(it, 2000)) }
            val notes = lines.filter { !it.emotion && it.label == null && it.text.isNotBlank() }
                .joinToString("\n") { it.text }
            if (notes.isNotBlank()) add("卡片附注" to excerpt(notes, 6000))
            input?.quoted?.let { quote ->
                val text = listOfNotNull(quote.displayName, quote.text, quote.unavailableReason)
                    .filter(String::isNotBlank).joinToString("\n")
                if (text.isNotBlank()) add("引用内容" to excerpt(text, 2000))
            }
            input?.analysisScope?.takeIf(String::isNotBlank)?.let { add("分析范围" to it) }
            if (input != null) {
                val images = buildList {
                    if (input.imageExpectedCount > 0) add("配图数量：${input.imageExpectedCount}")
                    if (input.imageUnavailable) add("图片未能读取，解读需结合此限制。")
                }
                if (images.isNotEmpty()) add("图片信息" to images.joinToString("\n"))
            }
        }
        return buildString {
            append("""<!doctype html>
<html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>言外 · 分析卡</title><style>""")
            append(style)
            append("</style></head><body><main><article><header><p class=\"eyebrow\">离线解读 · 仅供参考</p><h1>言外 · 分析卡</h1>")
            input?.text?.takeIf(String::isNotBlank)?.let {
                append("<p class=\"summary\">").append(escape(excerpt(it, 120))).append("</p>")
            }
            if (metadata.isNotEmpty()) {
                append("<dl class=\"metadata\">")
                metadata.forEach { (label, text) ->
                    append("<div><dt>").append(escape(label)).append("</dt><dd>")
                        .append(escape(text)).append("</dd></div>")
                }
                append("</dl>")
            }
            append("</header><section><h2>情绪分布</h2><p class=\"muted\">展示相对倾向，不是对真实情绪的确定判断。</p><ul class=\"emotions\">")
            mood.distribution.forEach { emotion ->
                val percent = emotion.percent.coerceIn(0, 100)
                append("<li><div class=\"emotion-label\"><span>").append(escape(emotion.label))
                    .append("</span><strong>").append(percent).append("%</strong></div>")
                append("<div class=\"emotion-track\" role=\"meter\" aria-label=\"").append(escape(emotion.label))
                    .append("\" aria-valuemin=\"0\" aria-valuemax=\"100\" aria-valuenow=\"").append(percent)
                    .append("\"><span class=\"emotion-bar\" style=\"width:").append(percent).append("%\"></span></div></li>")
            }
            append("</ul></section>")
            sections.forEach { (title, text) ->
                append("<section><h2>").append(escape(title)).append("</h2><p>")
                    .append(escape(text)).append("</p></section>")
            }
            append("<section><h2>证据 / 附注</h2>")
            if (evidence.isEmpty()) append("<p class=\"muted\">信息不足，暂无可用证据或附注。</p>")
            evidence.forEach { (title, text) ->
                append("<div class=\"evidence\"><h3>").append(escape(title)).append("</h3><p>")
                    .append(escape(text)).append("</p></div>")
            }
            append("</section><footer>仅依据已有消息与分析结果生成，不代表对方的真实想法。请保管好含私人消息的文件。</footer></article></main></body></html>")
        }
    }

    private fun excerpt(text: String, limit: Int): String =
        if (text.codePointCount(0, text.length) <= limit) text
        else text.substring(0, text.offsetByCodePoints(0, limit)) + "…（已截断）"

    private fun escape(text: String): String = buildString {
        text.forEach { character ->
            append(when (character) {
                '&' -> "&amp;"
                '<' -> "&lt;"
                '>' -> "&gt;"
                '"' -> "&quot;"
                '\'' -> "&#39;"
                else -> character.toString()
            })
        }
    }

    private val style = """
        :root { color-scheme: light dark; --page: #f2f5f3; --card: #ffffff; --ink: #203d35;
          --muted: #64766e; --line: #dce5df; --track: #e7eee9; --accent: #287c65; --note: #f6f9f7; }
        * { box-sizing: border-box; }
        body { margin: 0; background: var(--page); color: var(--ink);
          font: 16px/1.65 system-ui, -apple-system, "Segoe UI", sans-serif; overflow-wrap: anywhere; }
        main { max-width: 720px; margin: 0 auto; padding: 20px 12px; }
        article { padding: 24px; background: var(--card); border: 1px solid var(--line); border-radius: 20px; }
        h1 { margin: 4px 0 12px; font-size: 26px; line-height: 1.35; }
        h2 { margin: 0 0 10px; font-size: 18px; }
        h3 { margin: 0 0 4px; font-size: 15px; color: var(--muted); }
        p { margin: 0; white-space: pre-wrap; }
        .eyebrow, .muted, footer { color: var(--muted); font-size: 15px; }
        .summary { margin-bottom: 14px; }
        .metadata { margin: 0; font-size: 15px; }
        .metadata div { display: flex; gap: 12px; padding: 2px 0; }
        dt { min-width: 4em; color: var(--muted); }
        dd { margin: 0; min-width: 0; }
        section { margin-top: 20px; padding-top: 18px; border-top: 1px solid var(--line); }
        .emotions { list-style: none; padding: 0; margin: 14px 0 0; }
        .emotions li + li { margin-top: 9px; }
        .emotion-label { display: flex; justify-content: space-between; gap: 12px; font-size: 15px; }
        .emotion-label strong { font-variant-numeric: tabular-nums; font-weight: 600; }
        .emotion-track { height: 7px; margin-top: 4px; background: var(--track); border-radius: 8px; overflow: hidden; }
        .emotion-bar { display: block; height: 100%; background: var(--accent); border-radius: inherit; }
        .evidence { margin-top: 10px; padding: 12px; background: var(--note); border-radius: 10px; }
        footer { margin-top: 24px; padding-top: 16px; border-top: 1px solid var(--line); }
        @media (max-width: 400px) { main { padding: 10px 8px; } article { padding: 18px 16px; } }
        @media (prefers-color-scheme: dark) {
          :root { --page: #111a16; --card: #1b2822; --ink: #e1eee6; --muted: #a7bbb0;
            --line: #36493e; --track: #354c40; --accent: #83c9aa; --note: #24352b; }
        }
    """.trimIndent()
}
