package dev.jev.wechatmood.report

import org.json.JSONObject
import java.text.BreakIterator
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal object ReportHtml {
    private val date = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.CHINA)
    private val severity = mapOf("high" to "高", "medium" to "中", "low" to "低")
    private val quantity = Regex("""(?<![0-9.])[0-9]{1,12}(?:\.[0-9]{1,4})?[ \u00a0]*(?:分钟|小时|个月|条|轮|次|天|周|年|分|秒|%|％)""")

    internal fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;")
        .replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")

    private fun evidence(finding: JSONObject) = buildString {
        val ids = finding.getJSONArray("evidence_ids")
        append("""<div class="refs" aria-label="证据消息 ID"><span>证据</span>""")
        for (i in 0 until ids.length()) append("""<span class="ref">${ReportEvidenceHtml.id(ids.getString(i))}</span>""")
        append("</div>")
    }

    private fun prose(text: String) = quantity.replace(escape(text)) { """<span class="quantity">${it.value}</span>""" }

    private fun note(finding: JSONObject, key: String, oneSentence: Boolean = false): String {
        val full = finding.getString(key)
        val boundary = if (oneSentence) BreakIterator.getSentenceInstance(Locale.CHINA).apply { setText(full) }.next()
            else BreakIterator.DONE
        val text = if (boundary == BreakIterator.DONE) full else full.substring(0, boundary).trimEnd()
        return "<p>${prose(text)}</p>${evidence(finding)}"
    }

    private fun number(value: Double): String = String.format(Locale.CHINA, "%.1f", value).removeSuffix(".0")

    private fun duration(millis: Double?): String = when {
        millis == null -> "数据不足"
        millis == 0.0 -> "0 秒"
        millis < 1000 -> "小于 1 秒"
        millis < 60_000 -> "${number(millis / 1000)} 秒"
        millis < 3_600_000 -> "${number(millis / 60_000)} 分钟"
        millis < 86_400_000 -> "${number(millis / 3_600_000)} 小时"
        else -> "${number(millis / 86_400_000)} 天"
    }

    private fun composition(data: JSONObject): String = buildString {
        append("""<section id="composition" aria-labelledby="composition-title"><p class="eyebrow">读懂你们的互动</p><h2 id="composition-title">关系成分表</h2><div class="ingredients">""")
        for ((key, label, maximum) in listOf(Triple("initiative", "主动投入", 100), Triple("beloved", "情感回馈", 100),
            Triple("cold", "冷淡程度", 100), Triple("symmetry", "互动对称性", 10), Triple("attachment", "依恋倾向", 0))) {
            val finding = data.optJSONObject(key)
            val value = finding?.let { if (key == "attachment") escape(it.getString("type")) else "${number(it.getDouble("score"))}/$maximum" }
                ?: "数据不足"
            append("""<div class="ingredient" data-ingredient="$key"><div class="ingredient-line"><span>$label</span><span class="ingredient-leader" aria-hidden="true"></span><strong>$value</strong></div>""")
            append("""<span class="evidence-count">证据 ${finding?.getJSONArray("evidence_ids")?.length() ?: 0} 条</span>""")
            if (finding != null) {
                if (key == "attachment") append("""<p class="ingredient-basis">依据：${prose(finding.getString("basis"))}</p>""")
            }
            append("</div>")
        }
        append("</div></section>")
    }

    private fun statistics(stats: ReportStatistics?): String = buildString {
        append("""<section id="data-panel" aria-labelledby="data-title"><p class="eyebrow">聊天留下的足迹</p><h2 id="data-title">数据面板</h2>""")
        if (stats == null) {
            append("""<p class="missing">这份旧报告未记录本地统计。</p></section>""")
            return@buildString
        }
        val scope = if (stats.source == "database") "所选聊天记录，含媒体消息" else "本报告保留的可用消息，未包含被省略的媒体"
        append("""<p class="panel-caption">$scope</p><dl class="stats-grid">""")
        fun metric(key: String, label: String, value: String, detail: String) {
            append("""<div class="stat" data-stat="$key"><dt>$label</dt><dd><strong>$value</strong></dd><dd class="stat-detail">$detail</dd></div>""")
        }
        metric("total", "总消息数", "${stats.total} 条", "我发 ${stats.self} 条 / ${if (stats.groupChat) "其他成员" else "对方"} ${stats.other} 条")
        metric("daily-average", "日均消息数", stats.dailyAverage?.let { "${number(it)} 条" } ?: "数据不足",
            if (stats.calendarDays == 0L) "没有有效时间" else "覆盖 ${stats.calendarDays} 个自然日")
        metric("longest-conversation", "最长连续对话", duration(stats.longestConversationMillis?.toDouble()),
            if (stats.longestConversationMillis == null) "未观察到双方连续交谈" else "${stats.longestConversationMessages} 条 · 间隔不超过 30 分钟")
        metric("reply-median", "回复间隔（中位数）", duration(stats.replyMedianMillis),
            if (stats.groupChat) "群聊不合并成员计算回复" else "${stats.replySamples} 个相邻交替发言样本")
        append("</dl>")
        fun timestamp(value: Long?): String = value?.let {
            val instant = Instant.ofEpochMilli(it)
            """<time datetime="$instant">${date.format(instant.atZone(stats.zone))}</time>"""
        } ?: "暂无有效时间"
        append("""<dl class="time-range"><div><dt>首条时间</dt><dd>${timestamp(stats.firstAt)}</dd></div><div><dt>末条时间</dt><dd>${timestamp(stats.lastAt)}</dd></div></dl>""")
        append("""<details class="stat-method"><summary>统计口径</summary><p>统计范围为$scope。日均以有有效时间的 ${stats.timestamped} 条消息，除以首末日期之间的自然日数（含空白日）。连续对话须双方均有发言，任意相邻消息间隔不超过 30 分钟。回复间隔只计相邻双方交替发言且间隔不超过 24 小时的记录，取中位数；不代表已读耗时。</p>
            <p>时间按 ${escape(stats.zone.id)} 统计；${stats.total - stats.timestamped} 条缺少有效时间，不进入时间统计。趋势截至末条有效记录所在日期，只展示所选范围内的数据。</p></details></section>""")
    }

    fun render(report: ReportResult): String = render(report.toJson())

    fun render(data: JSONObject, dark: Boolean? = null): String = buildString {
        val reasons = data.getJSONObject("insufficient_reasons")
        fun missing(path: String) =
            """<p class="missing"><strong>数据不足</strong> · ${prose(reasons.optString(path, "这份报告未记录本项结论。"))}</p>"""
        fun claim(parent: JSONObject, key: String, path: String = key) =
            parent.optJSONObject(key)?.let { note(it, "text") } ?: missing(path)
        fun heading(title: String, value: String) =
            """<div class="reading"><h3>$title</h3><span class="number">$value</span></div>"""

        val instant = Instant.ofEpochMilli(data.getLong("created_at"))
        val contact = escape(data.getString("contact"))
        val model = if (data.isNull("model")) "未调用" else data.getString("model")
        val scheme = when (dark) { true -> "dark"; false -> "light"; null -> "light dark" }
        // The activity supplies fixed dp insets around its WebView. Exported HTML supplies its own.
        val pagePadding = if (dark == null) "12px 16px" else "0"
        val palette = when (dark) {
            true -> ":root{$nightColors}"
            false -> ":root{$dayColors}"
            null -> ":root{$dayColors}@media(prefers-color-scheme:dark){:root{$nightColors}}"
        }
        append("""<!doctype html><html lang="zh-CN"><head><meta charset="utf-8">
            <meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline' file:; style-src 'unsafe-inline'; connect-src 'none'; object-src 'none'; base-uri 'none'; form-action 'none'">
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <meta name="color-scheme" content="$scheme"><title>$contact · 关系分析报告</title>
            <style>:root{color-scheme:$scheme;--page-padding:$pagePadding}$palette$css${ReportEvidenceHtml.css}</style></head><body><main>""")
        append("""<header><h1>关系分析报告</h1><p class="contact">$contact</p>
            <div class="meta"><time datetime="$instant">生成于 ${date.format(instant.atZone(ZoneId.systemDefault()))}</time>
            <span>${escape(data.getString("range_label"))}</span><span>分析可用 ${data.getInt("actual_count")}&nbsp;条</span></div></header>""")
        val stats = data.optJSONObject("local_statistics")?.let(ReportStatistics::fromJson)
        append(ReportCharts.notice(stats))
        append(statistics(stats))
        append(ReportCharts.render(stats))
        append(composition(data))
        if (!data.isNull("insufficient_reason")) {
            append("""<section id="verdict" class="verdict" aria-labelledby="verdict-title"><p class="eyebrow">本段互动的观察结论</p><h2 id="verdict-title">鉴定结果</h2>
                <p class="relationship-type">关系类型：尚未判定</p><p>${prose(data.getString("insufficient_reason"))}</p>
                <aside class="red-line" aria-label="红线提醒"><h3>红线提醒</h3><p>本次可用消息不足，尚无法评估具体红线。</p></aside></section>""")
        } else {
            append("<section><h2>互动指数</h2>")
            for ((key, label) in reportIndices) {
                val item = data.optJSONObject(key)
                val score = item?.getInt("score")
                append("""<article>${heading(label, score?.toString() ?: "—")}""")
                append("""<div class="rail" aria-hidden="true">""")
                if (score != null) append("""<i style="width:$score%"></i>""")
                append("""</div><div class="ticks"><span>0</span><span>50</span><span>100</span></div>""")
                append(if (item == null) missing(key) else note(item, "basis"))
                append("</article>")
            }
            append("</section><section><h2>互动对称性</h2>")
            val symmetry = data.optJSONObject("symmetry")
            val symmetryScore = symmetry?.getDouble("score")
            if (symmetry != null) {
                append("""<div class="reading"><span class="number">${number(symmetryScore!!)} / 10</span>
                    <span class="sample">有效样本 ${symmetry.getInt("effective_samples")}&nbsp;轮</span></div>""")
            }
            append("""<div class="dots" aria-hidden="true">""")
            repeat(10) { append(if (symmetryScore != null && it + 1 <= symmetryScore) """<i class="on"></i>""" else "<i></i>") }
            append("</div>")
            append(if (symmetry == null) missing("symmetry") else note(symmetry, "basis"))
            append("""<article class="divided"><h3>话语权</h3>${claim(data, "power")}</article></section>""")

            append("<section><h2>依恋表现</h2>")
            val attachment = data.optJSONObject("attachment")
            if (attachment == null) append(missing("attachment")) else {
                append("<h3>${escape(attachment.getString("type"))}</h3>${note(attachment, "basis")}")
            }
            append("</section><section><h2>Sternberg 爱情三角</h2>")
            val triangle = data.optJSONObject("sternberg")
            if (triangle == null) append(missing("sternberg")) else {
                for ((key, label) in sternbergAxes) {
                    val item = triangle.optJSONObject(key)
                    append("<article>${heading(label, item?.let { "${it.getInt("score")} / 10" } ?: "—")}")
                    append(if (item == null) missing("sternberg.$key") else note(item, "basis"))
                    append("</article>")
                }
                append("<article><h3>组合类型</h3>${claim(triangle, "type", "sternberg.type")}</article>")
            }
            append("</section><section><h2>危险信号</h2>")
            val danger = data.optJSONArray("danger")
            when {
                danger == null -> append(missing("danger"))
                danger.length() == 0 -> append("<p>本段消息中未列出有证据支持的危险信号。</p>")
                else -> {
                    val signals = (0 until danger.length()).map(danger::getJSONObject)
                    for (signal in signals.sortedBy { severity.keys.indexOf(it.getString("severity")) }) {
                        val level = signal.getString("severity")
                        append("""<article><div class="signal"><span class="badge $level">${severity.getValue(level)}风险</span>
                            <h3>${escape(signal.getString("type"))}</h3></div>${note(signal, "basis")}</article>""")
                    }
                }
            }
            append("""</section><section id="verdict" class="verdict" aria-labelledby="verdict-title"><p class="eyebrow">本段互动的观察结论</p><h2 id="verdict-title">鉴定结果</h2>""")
            val relationship = data.optJSONObject("relationship_type")
            append("""<div class="verdict-summary"><p class="relationship-type">关系类型：${relationship?.let { escape(it.getString("text")) } ?: "尚未判定"}</p>""")
            if (relationship == null) append(missing("relationship_type")) else append(evidence(relationship))
            val summary = data.optJSONObject("summary")?.let { note(it, "text", oneSentence = true) } ?: missing("summary")
            append("""<div class="verdict-takeaway">$summary</div></div><h3 class="advice-title">军师建议</h3>""")
            val advice = data.optJSONObject("advice")
            if (advice == null) append(missing("advice")) else {
                append("<h3>核心诊断</h3>${claim(advice, "diagnosis", "advice.diagnosis")}")
                for ((key, label) in adviceActions) {
                    append("""<article class="action" data-advice="$key"><h3>$label</h3>${claim(advice, key, "advice.$key")}</article>""")
                }
            }
            val redLine = advice?.optJSONObject("red_line")
            append("""<aside class="red-line" aria-label="红线提醒"><h3>红线提醒</h3>""")
            append(when {
                redLine != null -> note(redLine, "text")
                danger == null -> "<p>本段证据不足，尚无法评估具体红线。</p>"
                danger.length() > 0 -> "<p>本段有 ${danger.length()} 项有证据支持的危险信号，请结合上文留意关系边界。</p>"
                else -> "<p>本段消息未列出有证据支持的危险信号。</p>"
            })
            append("</aside>")
            append("</section>")
        }
        append("""<footer><p>本报告仅供参考。所选聊天片段无法代表完整关系，模型推断不能作为心理诊断。</p>
            <p>生成模型 · ${escape(model)}</p></footer></main>""")
        append(ReportCharts.scripts(stats))
        append(ReportEvidenceHtml.render(data))
        append("</body></html>")
    }

    private const val dayColors = "--bg:#FFFFFF;--card:#FCFEFC;--ink:#182B24;--muted:#52655B;" +
        "--line:#D1DDD5;--soft:#DDEFE5;--primary:#20685C;--accent:#79520C;--danger:#9B3336;--neutral:#52655B"
    private const val nightColors = "--bg:#1E1F22;--card:#19251F;--ink:#E1EEE6;--muted:#ABBCB1;" +
        "--line:#394B40;--soft:#203D30;--primary:#8CD7C0;--accent:#EFD08E;--danger:#FFB4B0;--neutral:#ABBCB1"
    private const val css = """
        *{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--ink);
          font:normal .875rem/1.65 system-ui,sans-serif;overflow-wrap:anywhere}
        main{width:100%;margin:auto;padding:var(--page-padding);display:grid;gap:12px}
        main>*{min-width:0}header,section{border:1px solid var(--line);border-radius:14px;padding:16px;background:var(--card)}
        header{border-top:3px solid var(--primary)}h1,h2,h3,p{margin:0}h1,h2{font-size:1rem;line-height:1.4}
        h2,h3,.contact,.number{font-weight:650}h2{margin-bottom:10px}h3{font-size:.875rem}
        .contact{margin:8px 0}.meta,.refs,.signal,.reading{display:flex;flex-wrap:wrap;align-items:baseline;gap:4px 10px}
        .meta,.refs,.ticks,.sample,footer,.badge{font-size:.75rem;color:var(--muted)}
        .meta>span,.number,.sample,.badge,.quantity{white-space:nowrap}.reading{justify-content:space-between}
        .number{color:var(--primary);font-variant-numeric:tabular-nums}
        article+article,.divided{margin-top:14px;padding-top:12px;border-top:1px solid var(--line)}
        p{margin-top:5px}.rail{position:relative;height:8px;margin:8px 0 2px;background:var(--line);border-radius:8px;overflow:hidden}
        .rail i{display:block;height:100%;background:var(--primary)}.rail:after{content:"";position:absolute;
          left:50%;top:0;bottom:0;border-left:1px solid var(--card)}
        .ticks{display:grid;grid-template-columns:1fr 1fr 1fr;font-variant-numeric:tabular-nums}
        .ticks span:nth-child(2){text-align:center}.ticks span:last-child{text-align:right}
        .dots{display:grid;grid-template-columns:repeat(10,minmax(0,12px));gap:6px;margin:10px 0}
        .dots i{height:12px;border-radius:50%;border:1px solid var(--muted)}.dots .on{background:var(--primary);border-color:var(--primary)}
        .refs{margin-top:6px;gap:3px 6px}.ref{max-width:100%}.ref,.badge{padding:1px 6px;border-radius:5px;background:var(--soft)}
        .badge{font-weight:650;border:1px solid currentColor}.high{color:var(--danger)}.medium{color:var(--accent)}.low{color:var(--primary)}
        .action{margin-top:10px;padding:10px 12px;border:0;border-left:3px solid var(--primary);border-radius:0 12px 12px 0;background:var(--soft)}
        dl,dd,figure{margin:0}.eyebrow,.panel-caption,.chart-caption,.stat-detail{color:var(--muted)}
        .eyebrow{font-size:.875rem;margin:0 0 4px}.ingredients{border-top:2px solid var(--ink);border-bottom:2px solid var(--ink);padding:4px 0}
        .ingredient{padding:10px 0}.ingredient+.ingredient{border-top:1px solid var(--line)}
        .ingredient-line{display:flex;align-items:baseline;gap:8px}.ingredient-line>span:first-child{flex-shrink:0}
        .ingredient-line strong{max-width:55%;text-align:right;font-family:ui-monospace,monospace;color:var(--primary)}
        .ingredient-leader{flex:1;min-width:12px;border-bottom:2px dotted var(--muted)}
        .evidence-count{display:block;text-align:right;font-size:.6875rem;color:var(--muted);margin-top:3px}
        .ingredient-basis{color:var(--muted)}.panel-caption{margin-bottom:12px}
        .stats-grid{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:10px;margin-bottom:16px}
        .stat{padding:12px;border:1px solid var(--line);border-radius:12px;min-width:0}
        .stat dt{color:var(--muted)}.stat strong{display:block;font-size:1.25rem;line-height:1.5;color:var(--primary);font-variant-numeric:tabular-nums}
        .stat-detail{margin-top:4px}.time-range{display:grid;gap:8px;margin-top:14px}.time-range>div{display:flex;flex-wrap:wrap;justify-content:space-between;gap:4px 12px}
        .time-range dt{color:var(--muted)}.time-range dd{font-variant-numeric:tabular-nums}
        details{margin-top:12px}summary{color:var(--primary);cursor:pointer;padding:4px 0}
        .chart{margin-top:16px;min-width:0}.chart+.chart{border-top:1px solid var(--line);padding-top:16px}
        .chart-caption{margin-top:4px;font-size:.875rem}
        [hidden]{display:none!important}.chart-canvas{position:relative;width:100%;height:240px;margin-top:12px}
        .chart-canvas canvas{width:100%;height:100%}.chart-ready .chart-fallback{display:none}
        .chart-notice{padding:10px 12px;margin:0;border:1px solid var(--accent);border-radius:10px;color:var(--accent)}
        .chart-fallback{margin-top:8px}.table-scroll{overflow-x:auto;margin-top:6px}
        table{width:100%;border-collapse:collapse;font-size:.8125rem;font-variant-numeric:tabular-nums;white-space:nowrap}
        th,td{padding:6px 8px;text-align:right;border-bottom:1px solid var(--line)}
        th:first-child{text-align:left}thead th{color:var(--muted)}tbody th{font-weight:400}
        .verdict{border:2px solid var(--primary);padding:20px 16px}.verdict-summary{padding:12px 0 18px;margin-bottom:16px;border-bottom:1px solid var(--line)}
        .relationship-type{font-size:1.25rem;line-height:1.5;font-weight:750;color:var(--primary)}
        .verdict-takeaway{margin-top:12px}.advice-title{font-size:1rem;margin-bottom:8px}
        .red-line{border-left:3px solid var(--danger);border-top:1px solid var(--line);border-radius:0 12px 12px 0;padding:12px;margin-top:16px}
        .red-line h3{color:var(--danger)}
        @media(min-width:640px){.stats-grid{grid-template-columns:repeat(4,minmax(0,1fr))}}
        @media(max-width:340px){header,section{padding:12px}.stat{padding:8px}}
        .missing,footer{color:var(--muted)}footer{padding:0 2px}footer p{margin:0 0 4px}
    """
}
