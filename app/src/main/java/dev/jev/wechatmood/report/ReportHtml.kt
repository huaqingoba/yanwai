package dev.jev.wechatmood.report

import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal object ReportHtml {
    private val date = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.CHINA)
    private val severity = mapOf("high" to "高", "medium" to "中", "low" to "低")
    private val quantity = Regex("""(?<![0-9.])[0-9]{1,12}(?:\.[0-9]{1,4})?[ \u00a0]*(?:分钟|小时|个月|条|轮|次|天|周|年|分|秒|%|％)""")

    private fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;")
        .replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")

    private fun evidence(finding: JSONObject) = buildString {
        val ids = finding.getJSONArray("evidence_ids")
        append("""<div class="refs" aria-label="证据消息 ID"><span>证据</span>""")
        for (i in 0 until ids.length()) append("""<span class="ref">#${escape(ids.getString(i))}</span>""")
        append("</div>")
    }

    private fun prose(text: String) = quantity.replace(escape(text)) { """<span class="quantity">${it.value}</span>""" }

    private fun note(finding: JSONObject, key: String) =
        "<p>${prose(finding.getString(key))}</p>${evidence(finding)}"

    fun render(report: ReportResult): String = render(report.toJson())

    fun render(data: JSONObject, dark: Boolean? = null): String = buildString {
        val reasons = data.getJSONObject("insufficient_reasons")
        fun missing(path: String) =
            """<p class="missing"><strong>数据不足</strong> · ${prose(reasons.getString(path))}</p>"""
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
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <meta name="color-scheme" content="$scheme"><title>$contact · 关系分析报告</title>
            <style>:root{color-scheme:$scheme;--page-padding:$pagePadding}$palette$css</style></head><body><main>""")
        append("""<header><h1>关系分析报告</h1><p class="contact">$contact</p>
            <div class="meta"><time datetime="$instant">生成于 ${date.format(instant.atZone(ZoneId.systemDefault()))}</time>
            <span>${escape(data.getString("range_label"))}</span><span>实际 ${data.getInt("actual_count")}&nbsp;条</span></div></header>""")
        if (!data.isNull("insufficient_reason")) {
            append("""<section><h2>数据不足</h2><p>${prose(data.getString("insufficient_reason"))}</p></section>""")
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
            val symmetryScore = symmetry?.getInt("score")
            if (symmetry != null) {
                append("""<div class="reading"><span class="number">$symmetryScore / 10</span>
                    <span class="sample">有效样本 ${symmetry.getInt("effective_samples")}&nbsp;轮</span></div>""")
            }
            append("""<div class="dots" aria-hidden="true">""")
            repeat(10) { append(if (symmetryScore != null && it < symmetryScore) """<i class="on"></i>""" else "<i></i>") }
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
            append("</section><section><h2>军师建议</h2>")
            val advice = data.optJSONObject("advice")
            if (advice == null) append(missing("advice")) else {
                append("<h3>核心诊断</h3>${claim(advice, "diagnosis", "advice.diagnosis")}")
                for ((key, label) in adviceActions) {
                    append("""<article class="action"><h3>$label</h3>${claim(advice, key, "advice.$key")}</article>""")
                }
            }
            append("</section><section><h2>本段小结</h2>${claim(data, "summary")}</section>")
        }
        append("""<footer><p>本报告仅供参考。所选聊天片段无法代表完整关系，模型推断不能作为心理诊断。</p>
            <p>生成模型 · ${escape(model)}</p></footer></main></body></html>""")
    }

    private const val dayColors = "--bg:#FFFFFF;--card:#FCFEFC;--ink:#182B24;--muted:#52655B;" +
        "--line:#D1DDD5;--soft:#DDEFE5;--accent:#20685C;--high:#9B3336;--mid:#79520C"
    private const val nightColors = "--bg:#1E1F22;--card:#19251F;--ink:#E1EEE6;--muted:#ABBCB1;" +
        "--line:#394B40;--soft:#203D30;--accent:#8CD7C0;--high:#FFB4B0;--mid:#EFD08E"
    private const val css = """
        *{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--ink);
          font:normal .875rem/1.65 system-ui,sans-serif;overflow-wrap:anywhere}
        main{width:100%;margin:auto;padding:var(--page-padding);display:grid;gap:12px}
        main>*{min-width:0}header,section{border:1px solid var(--line);border-radius:14px;padding:16px;background:var(--card)}
        header{border-top:3px solid var(--accent)}h1,h2,h3,p{margin:0}h1,h2{font-size:1rem;line-height:1.4}
        h2,h3,.contact,.number{font-weight:650}h2{margin-bottom:10px}h3{font-size:.875rem}
        .contact{margin:8px 0}.meta,.refs,.signal,.reading{display:flex;flex-wrap:wrap;align-items:baseline;gap:4px 10px}
        .meta,.refs,.ticks,.sample,footer,.badge{font-size:.75rem;color:var(--muted)}
        .meta>span,.number,.sample,.badge,.quantity{white-space:nowrap}.reading{justify-content:space-between}
        .number{color:var(--accent);font-variant-numeric:tabular-nums}
        article+article,.divided{margin-top:14px;padding-top:12px;border-top:1px solid var(--line)}
        p{margin-top:5px}.rail{position:relative;height:8px;margin:8px 0 2px;background:var(--line);border-radius:8px;overflow:hidden}
        .rail i{display:block;height:100%;background:var(--accent)}.rail:after{content:"";position:absolute;
          left:50%;top:0;bottom:0;border-left:1px solid var(--card)}
        .ticks{display:grid;grid-template-columns:1fr 1fr 1fr;font-variant-numeric:tabular-nums}
        .ticks span:nth-child(2){text-align:center}.ticks span:last-child{text-align:right}
        .dots{display:grid;grid-template-columns:repeat(10,minmax(0,12px));gap:6px;margin:10px 0}
        .dots i{height:12px;border-radius:50%;border:1px solid var(--muted)}.dots .on{background:var(--accent);border-color:var(--accent)}
        .refs{margin-top:6px;gap:3px 6px}.ref{max-width:100%}.ref,.badge{padding:1px 6px;border-radius:5px;background:var(--soft)}
        .badge{font-weight:650;border:1px solid currentColor}.high{color:var(--high)}.medium{color:var(--mid)}.low{color:var(--accent)}
        .action{margin-top:10px;padding:10px 12px;border:0;border-left:3px solid var(--accent);border-radius:0 12px 12px 0;background:var(--soft)}
        .missing,footer{color:var(--muted)}footer{padding:0 2px}footer p{margin:0 0 4px}
    """
}
