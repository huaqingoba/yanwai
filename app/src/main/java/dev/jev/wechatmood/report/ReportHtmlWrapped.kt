package dev.jev.wechatmood.report

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Direct port of she-love-me/scripts/generate_html_report.py (reference: scripts_generate_html_report.py), render_html + its render_* blocks.
 * Upstream: github.com/863401402/she-love-me (MIT, copyright 2026 她不一样).
 * The complete license is included in every document and assets/report/SheLoveMe-LICENSE.txt.
 *
 * 数据映射表（只使用已经保存的 findings / local_statistics，不推算缺失结论）：
 * | 模板卡片                         | 言外字段                         | 规则                       | 缺失时 |
 * | 主动指数（旧称舔狗指数）         | initiative.score / basis          | 原值 0–100                 | 删卡片 |
 * | 被爱指数 / 冷淡指数             | beloved / cold 的 score / basis   | 分别取 0–100，互不作补数    | 删卡片 |
 * | 恋爱成分表                     | 上述三项 + symmetry + sternberg   | 100 分直接用；10 分乘 10    | 删该行 |
 * | 情感投入不对称 / calibration    | symmetry + effective_samples      | 原值 0–10；条宽乘 10       | 删区块 |
 * | Sternberg 爱情三角              | sternberg.{passion,intimacy,commitment,type} | 分数乘 10；保留依据 | 删该行 |
 * | 危险预警 / 危险信号计数         | danger[]                          | 逐项呈现；长度为已举证项数 | null 删块；[] 明确无信号 |
 * | 关键数据 / 双方对比 / 三张图    | local_statistics                  | 本地总数、占比、14 天、24 小时 | 删缺失项 |
 * | 鉴定发现                       | power / attachment / summary      | 原文及 evidence_ids        | 删该项 |
 * | 军师建议                       | advice.{diagnosis,stop,start,red_line} | 原文，不编造路线图      | 删该项 |
 * | 最终鉴定结果                   | relationship_type + summary       | 关系类型 + 总结原文        | 删该项 |
 * | 证据回查（render_evidence 位置）| finding.evidence_ids / evidence_messages | 展示 ID，长按查看保存原文 | 无引用删块 |
 * Gottman、双方人格表、关系阶段、语言模式、人格画像、祖师爷寄语：当前 schema 无对应数据，整块删除。
 * CSS is copied verbatim except the system font stack and full-width page shell. Mobile safety overrides follow separately.
 * Chart configuration is copied verbatim; ReportCharts supplies the shared local data and asset tag.
 */
internal object ReportHtmlWrapped {
    private val date = DateTimeFormatter.ofPattern("yyyy.MM.dd", Locale.CHINA)
    private val timestamp = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.CHINA)
    private fun number(value: Double) = String.format(Locale.ROOT, "%.1f", value).removeSuffix(".0")
    private fun text(node: JSONObject?, key: String) = (node?.opt(key) as? String)?.takeIf { it.isNotBlank() }
    private fun escaped(value: String) = ReportHtml.escape(value)
    private fun score(node: JSONObject?, maximum: Double): Double? = (node?.opt("score") as? Number)?.toDouble()
        ?.takeIf { it.isFinite() && it in 0.0..maximum }
    private fun objects(array: JSONArray?) = (0 until (array?.length() ?: 0)).mapNotNull { array?.optJSONObject(it) }

    private data class Finding(val title: String, val node: JSONObject, val value: String)

    private fun findings(data: JSONObject): List<Finding> = buildList {
        fun addFinding(title: String, node: JSONObject?, key: String) {
            val value = text(node, key) ?: return
            add(Finding(title, node!!, value))
        }
        reportIndices.forEach { (key, label) -> addFinding(label, data.optJSONObject(key), "basis") }
        addFinding("互动对称性", data.optJSONObject("symmetry"), "basis")
        addFinding("话语权", data.optJSONObject("power"), "text")
        addFinding("依恋表现", data.optJSONObject("attachment"), "basis")
        val triangle = data.optJSONObject("sternberg")
        sternbergAxes.forEach { (key, label) -> addFinding("Sternberg · $label", triangle?.optJSONObject(key), "basis") }
        addFinding("Sternberg · 组合类型", triangle?.optJSONObject("type"), "text")
        objects(data.optJSONArray("danger")).forEach { addFinding(text(it, "type") ?: "危险信号", it, "basis") }
        val advice = data.optJSONObject("advice")
        (mapOf("diagnosis" to "核心问题") + adviceActions).forEach { (key, label) -> addFinding(label, advice?.optJSONObject(key), "text") }
        addFinding("关系类型", data.optJSONObject("relationship_type"), "text")
        addFinding("小结", data.optJSONObject("summary"), "text")
    }

    private fun ids(node: JSONObject): List<String> {
        val ids = node.optJSONArray("evidence_ids") ?: return emptyList()
        return (0 until ids.length()).mapNotNull { (ids.opt(it) as? String)?.takeIf(String::isNotBlank) }.distinct()
    }

    private fun references(node: JSONObject): String = ids(node).takeIf { it.isNotEmpty() }?.joinToString(" · ",
        prefix = "<div class=\"stat-sub\">证据消息：", postfix = "</div>", transform = ReportEvidenceHtml::id).orEmpty()

    private fun section(label: String, body: String): String = if (body.isBlank()) "" else """
  <section class="section">
    <p class="section-label">$label</p>
    $body
  </section>
"""

    private fun indices(data: JSONObject): String {
        val cards = listOf(Triple("initiative", "simp", "🔥"), Triple("beloved", "loved", "💜"), Triple("cold", "cold", "🧊"))
            .joinToString("") { (key, style, emoji) ->
                val node = data.optJSONObject(key)
                val value = score(node, 100.0)?.let(::number) ?: return@joinToString ""
                val label = when (key) { "initiative" -> "主动指数"; "beloved" -> "被爱指数"; else -> "冷淡指数" }
                // The original cold card has no description slot; its basis remains in evidence below.
                val description = if (key == "cold") "" else text(node, "basis")?.let {
                    """<div class="score-desc">${escaped(it)}</div>"""
                }.orEmpty()
                """
      <div class="score-card $style">
        <div class="score-emoji">$emoji</div>
        <div class="score-label">$label</div>
        <div class="score-value">$value</div>
        <div class="score-bar"><div class="score-bar-fill" style="width:$value%"></div></div>
        $description
      </div>
"""
            }
        return if (cards.isBlank()) "" else section("鉴定指数", """<div class="score-grid">$cards</div>""")
    }

    private fun ingredients(data: JSONObject): String {
        val rows = buildString {
            fun row(node: JSONObject?, label: String, style: String, maximum: Double) {
                val value = score(node, maximum)?.let { number(it * 100 / maximum) } ?: return
                append("""
      <div class="ingredient-row">
        <span class="ingredient-name">$label</span>
        <div class="ingredient-track"><div class="ingredient-fill $style" style="width:$value%"></div></div>
        <span class="ingredient-pct">$value%</span>
      </div>
""")
            }
            row(data.optJSONObject("initiative"), "🔥 主动投入", "i-simp", 100.0)
            row(data.optJSONObject("beloved"), "💜 被爱成分", "i-loved", 100.0)
            row(data.optJSONObject("cold"), "🧊 冷淡成分", "i-cold", 100.0)
            row(data.optJSONObject("symmetry"), "互动对称性", "i-loved", 10.0)
            val triangle = data.optJSONObject("sternberg")
            sternbergAxes.forEach { (key, label) -> row(triangle?.optJSONObject(key), label, "s-$key", 10.0) }
        }
        return if (rows.isBlank()) "" else section("恋爱成分表", """<div class="ingredient-list">$rows</div>""")
    }

    private fun duration(millis: Double): String = when {
        millis == 0.0 -> "0 秒"
        millis < 1000 -> "小于 1 秒"
        millis < 60_000 -> "${number(millis / 1000)} 秒"
        millis < 3_600_000 -> "${number(millis / 60_000)} 分钟"
        millis < 86_400_000 -> "${number(millis / 3_600_000)} 小时"
        else -> "${number(millis / 86_400_000)} 天"
    }

    private fun statistics(stats: ReportStatistics?, data: JSONObject): String {
        val cards = buildString {
            fun card(label: String, value: String, detail: String) {
                append("""
      <div class="stat-card">
        <div class="stat-meta">$label</div>
        <div class="stat-main">$value</div>
        <div class="stat-sub">$detail</div>
      </div>
""")
            }
            if (stats != null) {
                card("总消息数", "${stats.total}", "你 ${stats.self} 条 · ${if (stats.groupChat) "其他成员" else "对方"} ${stats.other} 条" +
                    if (stats.unknownSender > 0) " · 未区分 ${stats.unknownSender} 条" else "")
                if (stats.total > 0) card("消息占比", """${number(stats.self * 100.0 / stats.total)}<span style="font-size:.5em;font-weight:500;color:var(--text-muted)">%</span>""",
                    "你 · ${if (stats.groupChat) "其他成员" else "对方"} ${number(stats.other * 100.0 / stats.total)}%" +
                        if (stats.unknownSender > 0) " · 未区分 ${number(stats.unknownSender * 100.0 / stats.total)}%" else "")
                stats.replyMedianMillis?.let { card("回复间隔（中位数）", duration(it), "${stats.replySamples} 个相邻交替发言样本 · 不代表已读时间") }
                stats.dailyAverage?.let { card("日均消息", number(it), "条 / 天 · 覆盖 ${stats.calendarDays} 个自然日") }
                stats.longestConversationMillis?.let { card("最长连续对话", duration(it.toDouble()), "${stats.longestConversationMessages} 条 · 间隔不超过 30 分钟") }
            }
            data.optJSONArray("danger")?.let { card("危险信号", it.length().toString(), "本段消息中有证据支持的信号数") }
        }
        return if (cards.isBlank()) "" else section("关键数据", """<div class="stat-grid">$cards</div>""")
    }

    private fun comparison(stats: ReportStatistics?): String {
        if (stats == null || stats.total == 0) return ""
        val mine = number(stats.self * 100.0 / stats.total)
        val theirs = number(stats.other * 100.0 / stats.total)
        val other = if (stats.groupChat) "其他成员" else "对方"
        return section("双方对比", """
    <div class="compare-list">
      <div class="compare-row">
        <div class="compare-header">
          <span>你 · 消息量 $mine%</span>
          <span>$theirs% · $other</span>
        </div>
        <div class="compare-track">
          <div class="compare-you" style="width:$mine%"></div>
          <div class="compare-them" style="width:$theirs%"></div>
        </div>
        ${if (stats.unknownSender > 0) """<div class="stat-sub">未区分发送方 ${stats.unknownSender} 条（${number(stats.unknownSender * 100.0 / stats.total)}%）</div>""" else ""}
      </div>
    </div>
""")
    }

    private fun charts(stats: ReportStatistics?): String {
        if (stats == null || stats.total == 0) return ""
        fun chart(id: String, title: String, summary: String, style: String = "") = """
      <div class="chart-card"$style>
        <div class="chart-title">$title</div>
        <div class="chart-wrap" hidden><canvas id="$id" role="img" aria-label="$title"></canvas></div>
        <div class="chart-fallback stat-sub">$summary</div>
      </div>
"""
        val trend = if (stats.daily.isEmpty()) "" else chart("trendChart", "消息趋势（最近14天）",
            stats.daily.joinToString(" · ") { "${it.date}：${it.count} 条" }, " style=\"margin-bottom:12px\"")
        val hours = if (stats.timestamped == 0) "" else chart("hourChart", "活跃时段分布",
            stats.hourly.mapIndexed { hour, count -> "$hour 时：$count 条" }.joinToString(" · ") + " · 时区 ${escaped(stats.zone.id)}")
        val share = chart("pieChart", "消息占比", "你 ${stats.self} 条 · ${if (stats.groupChat) "其他成员" else "对方"} ${stats.other} 条" +
            if (stats.unknownSender > 0) " · 未区分 ${stats.unknownSender} 条" else "")
        return section("数据可视化", ReportCharts.notice(stats) + trend + """<div class="charts-row">$hours$share</div>""")
    }

    private fun danger(data: JSONObject): String {
        val warnings = data.optJSONArray("danger") ?: return ""
        val cards = if (warnings.length() == 0) """<p style="color:var(--text-subtle);font-size:13px;">本次鉴定未发现明显危险信号</p>""" else
            objects(warnings).joinToString("") { warning ->
                val type = text(warning, "type") ?: return@joinToString ""
                val basis = text(warning, "basis") ?: return@joinToString ""
                val (level, color, bg, border) = when (text(warning, "severity")) {
                    "high" -> listOf("高危", "#f97316", "rgba(249,115,22,.12)", "rgba(249,115,22,.25)")
                    "medium" -> listOf("中危", "#eab308", "rgba(234,179,8,.12)", "rgba(234,179,8,.25)")
                    "low" -> listOf("低危", "#22c55e", "rgba(34,197,94,.12)", "rgba(34,197,94,.25)")
                    else -> listOf("未分级", "#6b7280", "rgba(107,114,128,.12)", "rgba(107,114,128,.25)")
                }
                """
        <div class="warning-card" style="border-color:$border;background:$bg;">
          <div class="warning-header">
            <span class="warning-type">${escaped(type)}</span>
            <span class="warning-badge" style="color:$color;background:$bg;border-color:$border;">$level</span>
          </div>
          <p class="warning-evidence">${escaped(basis)}</p>
          ${references(warning)}
        </div>
"""
            }
        return section("⚠️ 危险预警", cards)
    }

    private fun diagnosis(data: JSONObject): String {
        val triangle = data.optJSONObject("sternberg")
        val rows = sternbergAxes.entries.joinToString("") { (key, label) ->
            val node = triangle?.optJSONObject(key)
            val value = score(node, 10.0)?.let { number(it * 10) } ?: return@joinToString ""
            """
      <div class="sternberg-row">
        <span class="sternberg-label">$label ${key.replaceFirstChar(Char::uppercase)}</span>
        <div class="sternberg-track"><div class="sternberg-fill s-$key" style="width:$value%"></div></div>
        <span class="sternberg-val">$value</span>
      </div>
"""
        }
        val type = text(triangle?.optJSONObject("type"), "text")?.let { """<div class="sternberg-type">→ ${escaped(it)}</div>""" }.orEmpty()
        val sternberg = if (rows.isBlank() && type.isBlank()) "" else """
    <div class="analysis-row">
      <div class="analysis-card">
        <div class="analysis-card-title">Sternberg 爱情三角</div>
        <div class="sternberg-wrap">$rows$type</div>
      </div>
    </div>
"""
        val node = data.optJSONObject("symmetry")
        val symmetry = score(node, 10.0)?.let { value ->
            val color = when { value >= 7 -> "#a855f7"; value >= 4 -> "#eab308"; else -> "#ef4444" }
            val samples = (node?.opt("effective_samples") as? Number)?.toInt()?.takeIf { it > 0 }
            """
    <div class="analysis-card" style="margin-top:12px">
      <div class="analysis-card-title">情感投入不对称</div>
      <div class="asym-wrap">
        <div class="asym-score-row">
          <div class="asym-score-info">
            <div class="asym-score-val" style="color:$color">${number(value)}<span style="font-size:.5em;font-weight:500;color:var(--text-muted)">/10</span></div>
            <div class="asym-score-label">聊天行为对称性</div>
          </div>
          ${samples?.let { """<div class="asym-roles"><span class="asym-role">有效样本 $it 轮</span></div>""" }.orEmpty()}
        </div>
        <div class="asym-bar-track"><div class="asym-bar-fill" style="width:${number(value * 10)}%;background:$color;"></div></div>
        ${text(node, "basis")?.let { """<p class="asym-anchor-desc">${escaped(it)}</p>""" }.orEmpty()}
        ${text(data.optJSONObject("power"), "text")?.let { """<div class="asym-power"><span class="asym-power-label">权力动态</span> ${escaped(it)}</div>""" }.orEmpty()}
      </div>
    </div>
"""
        }.orEmpty()
        return section("关系诊断", sternberg + symmetry)
    }

    private fun strategist(data: JSONObject): String {
        val advice = data.optJSONObject("advice") ?: return ""
        val body = buildString {
            text(advice.optJSONObject("diagnosis"), "text")?.let { append("""
      <div class="core-problem-card">
        <div class="core-problem-label">核心问题</div>
        <p class="core-problem-text">${escaped(it)}</p>
        ${references(advice.getJSONObject("diagnosis"))}
      </div>
""") }
            val columns = listOf("stop", "start").joinToString("") { key ->
                val node = advice.optJSONObject(key)
                val value = text(node, "text") ?: return@joinToString ""
                val title = if (key == "stop") "立即停止" else "立即开始"
                val emoji = if (key == "stop") "❌" else "✅"
                """
        <div class="strategy-col">
          <div class="strategy-col-title $key-title">$title</div>
          <ul class="strategy-list"><li class="strategy-$key-item">$emoji ${escaped(value)}${references(node!!)}</li></ul>
        </div>
"""
            }
            if (columns.isNotBlank()) append("""<div class="strategy-grid">$columns</div>""")
            text(advice.optJSONObject("red_line"), "text")?.let { append("""
      <div class="walkaway-card">
        <div class="walkaway-label">🚩 止损红线（Walk-away Point）</div>
        <p class="walkaway-trigger">${escaped(it)}</p>
        ${references(advice.getJSONObject("red_line"))}
      </div>
""") }
        }
        return if (body.isBlank()) "" else section("🎯 军师建议", """<div class="strategist-wrap">$body</div>""")
    }

    private fun keyFindings(data: JSONObject): String {
        val cards = listOf(Triple("power", "话语权", "text"), Triple("attachment", "依恋表现", "basis"), Triple("summary", "小结", "text"))
            .mapNotNull { (key, label, field) ->
                val node = data.optJSONObject(key) ?: return@mapNotNull null
                val value = text(node, field) ?: return@mapNotNull null
                Finding(if (key == "attachment") text(node, "type") ?: label else label, node, value)
            }.mapIndexed { index, finding -> """
        <div class="finding-card">
          <div class="finding-index">${(index + 1).toString().padStart(2, '0')}</div>
          <div class="finding-body">
            <div class="finding-title">${escaped(finding.title)}</div>
            <p class="finding-analysis">${escaped(finding.value)}</p>
            ${references(finding.node)}
          </div>
        </div>
""" }.joinToString("")
        return if (cards.isBlank()) "" else section("鉴定发现", """<div class="findings-list">$cards</div>""")
    }

    private fun verdict(data: JSONObject): String {
        val node = data.optJSONObject("relationship_type")
        val type = text(node, "text")
        val summary = text(data.optJSONObject("summary"), "text") ?: text(data, "insufficient_reason")
        if (type == null && summary == null) return ""
        return section("最终鉴定", """
    <div class="verdict-card">
      <div class="verdict-meta-row">
        <span class="verdict-type-badge">她不一样 · 深度分析报告</span>
      </div>
      ${type?.let { """<div class="verdict-type">${escaped(it)}</div>""" }.orEmpty()}
      ${if (type != null && summary != null) """<div class="verdict-divider"></div>""" else ""}
      ${summary?.let { """<div class="verdict-text">${escaped(it)}</div>""" }.orEmpty()}
    </div>
""")
    }

    /** Full context remains in the chat; the popup shows only the cited snapshots saved with this report. */
    private fun evidence(data: JSONObject): String {
        val cited = findings(data).filter { ids(it.node).isNotEmpty() }
        if (cited.isEmpty()) return ""
        val cards = cited.joinToString("\n") { finding -> """
    <div class="stat-card"><h3>${escaped(finding.title)}</h3><p>${escaped(finding.value)}</p>${references(finding.node)}</div>
""" }
        return """<section><h2>证据回查</h2><p>长按消息 ID 查看报告中保存的原文；完整语境请回到聊天记录核对。</p>$cards</section>"""
    }

    fun render(report: ReportResult): String = render(report.toJson())

    /** Offline yearly recap that reuses this document's wrapped skin and shared report statistics. */
    fun renderWrapped(data: JSONObject): String {
        val contact = escaped(text(data, "contact") ?: "联系人")
        val range = escaped(WrappedReportData.rangeLabel(data))
        val stats = data.optJSONObject("local_statistics")?.let { runCatching { ReportStatistics.fromJson(it) }.getOrNull() }
        val hourly = stats?.hourly.orEmpty()
        val peak = data.optJSONObject("wrapped_peak_hour")
        val emoji = data.optJSONObject("wrapped_emoji")
        val topic = data.optJSONObject("wrapped_first_topic")
        val latest = data.optJSONObject("wrapped_latest_chat")
        val created = (data.opt("created_at") as? Number)?.toLong()?.let(Instant::ofEpochMilli)
        fun timeText(value: Long?): String = value?.let {
            val instant = Instant.ofEpochMilli(it)
            timestamp.format(instant.atZone(stats?.zone ?: ZoneId.systemDefault()))
        } ?: "时间未知"
        fun timeMarkup(value: Long?): String = value?.let {
            val instant = Instant.ofEpochMilli(it)
            """<time datetime="$instant">${escaped(timeText(it))}</time>"""
        } ?: "时间未知"
        fun card(label: String, value: String, detail: String) = """
      <div class="stat-card"><div class="stat-meta">${escaped(label)}</div>
        <div class="stat-main">$value</div><div class="stat-sub">${escaped(detail)}</div></div>
"""
        val messages = if (stats == null) """<p class="wrapped-empty">这份记录没有可用的本地统计。</p>""" else buildString {
            append(card("保留消息", String.format(Locale.ROOT, "%,d", stats.total),
                "其中 ${stats.timestamped} 条带有效时间；设备数据库当前可读记录"))
            val peakValue = peak?.optInt("hour")?.let { "${it} 时" } ?: "数据不足"
            val peakCount = peak?.optInt("count") ?: 0
            append(card("最常聊天时段", peakValue, if (peakCount > 0) "$peakCount 条消息 · ${stats.zone.id}" else "没有有效时间记录"))
            val longest = stats.longestConversationMillis?.let { duration(it.toDouble()) } ?: "未观察到"
            append(card("最长连续对话", longest, "${stats.longestConversationMessages} 条 · 相邻消息间隔不超过 30 分钟"))
            val emojiValue = emoji?.optString("value")?.takeIf(String::isNotBlank)?.let(::escaped) ?: "数据不足"
            val emojiCount = emoji?.optInt("count") ?: 0
            append(card("最常见表情", emojiValue, if (emojiCount > 0) "聊天中出现 $emojiCount 次" else "没有识别到表情"))
        }
        val months = data.optJSONArray("wrapped_monthly")
        val monthRows = if (months == null || months.length() == 0) "" else {
            val values = (0 until months.length()).mapNotNull { months.optJSONObject(it) }
            val max = values.maxOfOrNull { it.optInt("count") }?.coerceAtLeast(1) ?: 1
            values.joinToString("") { month ->
                val count = month.optInt("count").coerceAtLeast(0)
                val width = (count * 100.0 / max).coerceIn(0.0, 100.0)
                """<div class="wrapped-month"><span>${escaped(month.optString("month"))}</span><i><b style="width:${number(width)}%"></b></i><strong>$count</strong></div>"""
            }
        }
        val hourBars = if (hourly.size != 24 || stats == null || stats.timestamped == 0) "" else {
            val max = hourly.maxOrNull()?.coerceAtLeast(1) ?: 1
            hourly.mapIndexed { hour, count ->
                val height = (count * 100.0 / max).coerceIn(0.0, 100.0)
                """<div class="wrapped-hour" title="$hour 时：$count 条"><i style="height:${number(height)}%"></i><span>$hour</span></div>"""
            }.joinToString("")
        }
        val topicCard = if (topic == null) """
      <div class="wrapped-feature"><h3>第一次提到的主题</h3><p class="wrapped-empty">本地已确认档案里没有能与这段聊天记录核对的主题。</p></div>
""" else buildString {
            append("""<div class="wrapped-feature"><h3>第一次提到的主题</h3><p class="wrapped-topic">${escaped(topic.optString("topic"))}</p>""")
            append("""<p class="stat-sub">${escaped(topic.optString("speaker").ifBlank { "发言者未知" })} · ${timeMarkup(topic.optLong("time").takeIf { it > 0 })}</p>""")
            topic.optString("quote").takeIf(String::isNotBlank)?.let {
                append("""<blockquote class="wrapped-quote">${escaped(it)}</blockquote>""")
            }
            append("</div>")
        }
        val emojiQuote = emoji?.optString("quote")?.takeIf(String::isNotBlank)?.let {
            """<blockquote class="wrapped-quote">${escaped(it)}</blockquote>"""
        }.orEmpty()
        val emojiOriginal = if (emoji != null && emojiQuote.isNotBlank()) """
      <div class="wrapped-feature"><h3>表情出现的原文</h3>$emojiQuote</div>
""" else ""
        val lateCard = if (latest == null) "" else """
      <div class="wrapped-feature"><h3>今年最晚一次聊天</h3><p class="wrapped-topic">${timeMarkup(latest.optLong("time").takeIf { it > 0 })}</p>
        <p class="stat-sub">${escaped(latest.optString("speaker", "发言者未知"))} · 该时刻之后没有本范围内的保留消息</p></div>
"""
        val coverage = if (stats == null || stats.timestamped == 0) "所选历史没有有效时间戳，无法按日期统计。" else {
            val first = timeText(stats.firstAt)
            val last = timeText(stats.lastAt)
            "当前数据库中可读记录覆盖 $first 至 $last；微信清理、迁移或备份缺失会影响结果，这不代表完整全年。"
        }
        val rawNotice = when {
            data.optBoolean("originals_included") -> "本卡片包含选中的原文片段。"
            data.optBoolean("originals_requested") -> "已选择包含原文，但这段历史没有可核对的文字片段。"
            else -> "本卡片未保存聊天原文。"
        }
        val generated = created?.let { timestamp.format(it.atZone(ZoneId.systemDefault())) }.orEmpty()
        return """<!DOCTYPE html><html lang="zh-CN"><head>
<meta charset="UTF-8"><meta name="viewport" content="width=device-width, initial-scale=1.0, viewport-fit=cover">
<meta name="color-scheme" content="dark"><meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline' file:; style-src 'unsafe-inline'; connect-src 'none'; object-src 'none'; base-uri 'none'; form-action 'none">
<title>年度 Wrapped · $contact</title><style>$css</style><style>$mobileSafety
  .wrapped-hero-label { font-size:13px;letter-spacing:.16em;color:var(--text-muted); }
  .wrapped-range { margin-top:16px;color:var(--text-muted);font-size:15px; }
  .wrapped-months { display:flex;flex-direction:column;gap:10px; }
  .wrapped-month { display:grid;grid-template-columns:86px minmax(0,1fr) 48px;align-items:center;gap:12px;color:var(--text-muted);font-size:12px; }
  .wrapped-month i { display:block;height:7px;border-radius:99px;background:var(--surface-2);overflow:hidden; }
  .wrapped-month b { display:block;height:100%;border-radius:99px;background:var(--grad-love); }
  .wrapped-month strong { text-align:right;color:var(--text); }
  .wrapped-hours { display:grid;grid-template-columns:repeat(24,minmax(0,1fr));gap:4px;align-items:end;height:112px;padding-top:12px; }
  .wrapped-hour { display:flex;flex-direction:column;justify-content:end;align-items:center;height:100%;gap:6px;color:var(--text-subtle);font-size:9px; }
  .wrapped-hour i { display:block;width:100%;min-height:2px;border-radius:4px 4px 1px 1px;background:var(--grad-love); }
  .wrapped-feature { background:var(--surface);border:1px solid var(--border);border-radius:var(--radius);padding:22px;margin-bottom:12px; }
  .wrapped-feature h3 { font-size:12px;letter-spacing:.08em;color:var(--text-subtle);margin-bottom:12px; }
  .wrapped-topic { font-size:22px;font-weight:800;overflow-wrap:anywhere; }
  .wrapped-quote { margin-top:14px;padding:12px 14px;border-left:2px solid var(--accent-1);background:var(--surface-2);border-radius:0 10px 10px 0;color:var(--text-muted);font-size:13px;line-height:1.7;white-space:pre-wrap;overflow-wrap:anywhere; }
  .wrapped-warning { border:1px solid rgba(245,158,11,.22);border-left:3px solid #f59e0b;border-radius:12px;padding:14px 16px;color:#fbbf24;font-size:12px;line-height:1.7;background:rgba(245,158,11,.06); }
  .wrapped-empty { color:var(--text-muted);font-size:13px;line-height:1.7; }
  @media(max-width:500px){.wrapped-month{grid-template-columns:72px minmax(0,1fr) 40px;gap:8px}.wrapped-hours{gap:2px}.wrapped-hour{font-size:8px}.wrapped-feature{padding:18px}}
</style><style>:root{--evidence-bg:#181322;--evidence-ink:var(--text);--evidence-muted:var(--text-muted);--evidence-line:var(--border)}</style></head>
<body><header class="hero"><p class="wrapped-hero-label">CHAT WRAPPED</p><h1 class="hero-title">这一年</h1>
<p class="hero-contact">与 <span>$contact</span> 的聊天</p><p class="wrapped-range">$range</p>
<p class="hero-date">生成于 ${escaped(generated)}</p></header>
<main class="container"><div class="report-content">
<section class="section"><p class="section-label">这一年的数字</p><div class="stat-grid">$messages</div></section>
${if (monthRows.isNotBlank()) """<section class="section"><p class="section-label">每月消息节奏</p><div class="wrapped-feature"><div class="wrapped-months">$monthRows</div></div></section>""" else ""}
${if (hourBars.isNotBlank()) """<section class="section"><p class="section-label">聊天发生在几点</p><div class="wrapped-feature"><div class="wrapped-hours">$hourBars</div><p class="stat-sub">小时按 ${escaped(stats?.zone?.id.orEmpty())} 本地时区归类。</p></div></section>""" else ""}
<section class="section"><p class="section-label">聊天彩蛋</p>$topicCard$emojiOriginal$lateCard</section>
<section class="section"><p class="section-label">统计范围与隐私</p><div class="wrapped-warning">${escaped(coverage)} $rawNotice 分享前请检查联系人姓名和原文；生成结果默认只保存在本机，不会自动上传或发布。</div></section>
</div></main><footer class="footer">全部统计在本地完成 · 未调用模型 · ${escaped(stats?.zone?.id.orEmpty())} · MIT 开源模板</footer></body></html>"""
    }

    fun render(data: JSONObject): String {
        val contact = escaped(text(data, "contact") ?: "联系人")
        val instant = (data.opt("created_at") as? Number)?.toLong()?.let(Instant::ofEpochMilli)
        val generated = instant?.let {
            """<p class="hero-date"><time datetime="$it">生成于 ${timestamp.format(it.atZone(ZoneId.systemDefault()))}</time></p>"""
        }.orEmpty()
        val stats = data.optJSONObject("local_statistics")?.let { runCatching { ReportStatistics.fromJson(it) }.getOrNull() }
        val heroStats = stats?.let {
            val range = if (it.firstAt != null && it.lastAt != null)
                "${date.format(Instant.ofEpochMilli(it.firstAt).atZone(it.zone))} — ${date.format(Instant.ofEpochMilli(it.lastAt).atZone(it.zone))} · ${it.calendarDays} 天 · " else ""
            val scope = if (it.source == "database") "条消息" else "条可用消息"
            """<p class="hero-date">$range${String.format(Locale.ROOT, "%,d", it.total)} $scope</p>"""
        }.orEmpty()
        return """<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0, viewport-fit=cover">
<meta name="color-scheme" content="dark">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline' file:; style-src 'unsafe-inline'; connect-src 'none'; object-src 'none'; base-uri 'none'; form-action 'none'">
<title>她不一样 · $contact</title>
<!--
$license
-->
<style>
$css</style>
<style>$mobileSafety</style>
<style>:root{--evidence-bg:#181322;--evidence-ink:var(--text);--evidence-muted:var(--text-muted);--evidence-line:var(--border)}${ReportEvidenceHtml.css}</style>
</head>
<body>

<!-- Hero -->
<header class="hero">
  <p class="hero-eyebrow">深度关系分析</p>
  <h1 class="hero-title">她不一样</h1>
  <p class="hero-contact">与 <span>$contact</span> 的聊天记录</p>
  $heroStats
  $generated
</header>

<main class="container">
<div class="report-content">
${indices(data)}
${ingredients(data)}
${statistics(stats, data)}
${comparison(stats)}
${charts(stats)}
${danger(data)}
${diagnosis(data)}
${strategist(data)}
${keyFindings(data)}
${verdict(data)}
${evidence(data)}
</div>
</main>

<footer class="footer">

  <p style="margin:0 0 14px;font-size:14px;line-height:1.9;color:var(--text-muted);max-width:620px;margin-left:auto;margin-right:auto;font-style:italic;opacity:.85;">
    你愿意走到这里，本身就已经说明了一切。<br>
    能为一段感情认真复盘、鼓起勇气直视现实的人，从来不缺被爱的资格。<br>
    算法能还原对话的节奏，却读不懂你在屏幕前的那一声心跳。<br>
    这份报告是一面镜子——照见的是数据，照不见的，才是真正的你们。<br><br>
    放下这份冰冷的报告，去现实里，用真心换真心。<br>
    爱情从来不需要算法背书，它只需要你，开口。
  </p>
  仅供参考 · 导出与统计在本地执行，AI 分析的数据流取决于所选模型 · 本页字体与图表库离线可用 · 她不一样 · MIT 开源模板${instant?.let { " · ${date.format(it.atZone(ZoneId.systemDefault()))}" }.orEmpty()}
</footer>

${ReportCharts.scripts(stats, chartScript)}
${ReportEvidenceHtml.render(data)}
</body>
</html>"""
    }

    // Only width/safe-area adaptations and the existing chart failure fallback are added to the port.
    private const val mobileSafety = """
  body { overflow-wrap: anywhere; }
  .hero { padding-top: calc(80px + env(safe-area-inset-top)); }
  .footer { padding-bottom: calc(32px + env(safe-area-inset-bottom)); }
  .hero, .footer, canvas { max-width: 100%; }
  .container > *, .score-grid > *, .stat-grid > *, .charts-row > *, .analysis-row > *, .finding-body { min-width: 0; }
  .chart-wrap canvas { max-width: 100%; }
  [hidden] { display: none !important; }
  @media (max-width: 360px) {
    .ingredient-row { grid-template-columns: minmax(0,90px) minmax(0,1fr) 40px; }
    .sternberg-row { grid-template-columns: minmax(0,130px) minmax(0,1fr) 40px; }
  }
"""

    private const val license = """
MIT License

Copyright (c) 2026 她不一样

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
"""

    private const val chartScript = """
(function () {
'use strict';
if (typeof window.Chart !== 'function') return;
var failed = false;
function draw(id, config) {
  var canvas = document.getElementById(id);
  if (!canvas) return;
  var frame = canvas.parentElement;
  try {
    frame.hidden = false;
    if (!canvas.getContext('2d')) throw new Error('Canvas unavailable');
    var chart = new Chart(canvas, config);
    if (!chart.ctx) throw new Error('Chart unavailable');
    frame.parentElement.querySelector('.chart-fallback').hidden = true;
  } catch (error) {
    failed = true;
    var partial = Chart.getChart(canvas);
    if (partial) partial.destroy();
    frame.hidden = true;
  }
}
try {
const d = JSON.parse(document.getElementById('report-chart-data').textContent);
const base = {
  responsive: true,
  maintainAspectRatio: false,
  plugins: {
    legend: { display: false },
    tooltip: {
      backgroundColor: '#18181f',
      borderColor: 'rgba(255,255,255,0.06)',
      borderWidth: 1,
      titleColor: '#f5f5fa',
      bodyColor: '#aaaabd',
      padding: 12,
    }
  }
};

draw('trendChart', {
  type: 'line',
  data: {
    labels: d.days,
    datasets: [{
      data: d.dailyTotals,
      borderColor: '#a855f7',
      backgroundColor: 'rgba(168,85,247,.08)',
      fill: true,
      tension: 0.4,
      pointRadius: 0,
      borderWidth: 2,
    }]
  },
  options: {
    ...base,
    scales: {
      x: { ticks: { color: '#7d7d92', maxTicksLimit: 8, font: { size: 12 } }, grid: { color: 'rgba(255,255,255,0.04)' }, border: { display: false } },
      y: { ticks: { color: '#7d7d92', font: { size: 12 } }, grid: { color: 'rgba(255,255,255,0.04)' }, border: { display: false } }
    }
  }
});

draw('hourChart', {
  type: 'bar',
  data: {
    labels: d.hours.map(function (_, hour) { return String(hour); }),
    datasets: [{
      data: d.hours,
      backgroundColor: 'rgba(168,85,247,.5)',
      borderColor: 'rgba(168,85,247,.8)',
      borderWidth: 1,
      borderRadius: 3,
    }]
  },
  options: {
    ...base,
    scales: {
      x: { ticks: { color: '#7d7d92', font: { size: 12 }, maxTicksLimit: 8 }, grid: { display: false }, border: { display: false } },
      y: { ticks: { color: '#7d7d92', font: { size: 12 } }, grid: { color: 'rgba(255,255,255,0.04)' }, border: { display: false } }
    }
  }
});

draw('pieChart', {
  type: 'doughnut',
  data: {
    labels: ['你', d.otherLabel, '未区分'].slice(0, d.share[2] > 0 ? 3 : 2),
    datasets: [{
      data: d.share.slice(0, d.share[2] > 0 ? 3 : 2),
      backgroundColor: ['rgba(245,158,11,.8)', 'rgba(168,85,247,.8)', '#7d7d92'].slice(0, d.share[2] > 0 ? 3 : 2),
      borderColor: ['#f59e0b', '#a855f7', '#7d7d92'].slice(0, d.share[2] > 0 ? 3 : 2),
      borderWidth: 2,
    }]
  },
  options: {
    ...base,
    plugins: {
      ...base.plugins,
      legend: {
        display: true,
        position: 'bottom',
        labels: { color: '#aaaabd', font: { size: 12 }, padding: 16, boxWidth: 10 }
      }
    },
    cutout: '65%'
  }
});

  document.getElementById('chart-fallback-notice').hidden = !failed;
} catch (error) {
  // The template's summaries remain readable if the chart library or payload fails.
}
}());
"""

    // Original <style> from lines 791–1784, with the page shell separated from its reading insets.
    private const val css = """
  :root {
    --bg: #0a0a0f;
    --surface: #111118;
    --surface-2: #18181f;
    --border: rgba(255,255,255,0.08);
    --border-hover: rgba(255,255,255,0.16);
    --text: #f5f5fa;
    --text-muted: #aaaabd;
    --text-subtle: #7d7d92;
    --accent-1: #a855f7;
    --accent-2: #ec4899;
    --accent-3: #3b82f6;
    --accent-warm: #f59e0b;
    --grad-love: linear-gradient(135deg, #a855f7, #ec4899);
    --grad-simp: linear-gradient(135deg, #f59e0b, #ef4444);
    --grad-cold: linear-gradient(135deg, #3b82f6, #06b6d4);
    --radius: 16px;
    --radius-sm: 10px;
  }

  * { margin: 0; padding: 0; box-sizing: border-box; }

  body {
    font-family: -apple-system, "Noto Sans CJK SC", sans-serif;
    background: var(--bg);
    color: var(--text);
    min-height: 100vh;
    -webkit-font-smoothing: antialiased;
  }

  /* ── Hero ── */
  .hero {
    position: relative;
    overflow: hidden;
    padding: 80px 24px 64px;
    text-align: center;
    border-bottom: 1px solid var(--border);
  }
  .hero::before {
    content: '';
    position: absolute;
    inset: 0;
    background:
      radial-gradient(ellipse 60% 50% at 30% 0%, rgba(168,85,247,.18) 0%, transparent 70%),
      radial-gradient(ellipse 60% 50% at 70% 0%, rgba(236,72,153,.18) 0%, transparent 70%);
    pointer-events: none;
  }
  .hero-eyebrow {
    font-size: 13px;
    font-weight: 600;
    letter-spacing: .15em;
    text-transform: uppercase;
    color: var(--text-muted);
    margin-bottom: 20px;
  }
  .hero-title {
    font-size: clamp(48px, 10vw, 96px);
    font-weight: 900;
    line-height: 1;
    letter-spacing: -.03em;
    background: var(--grad-love);
    -webkit-background-clip: text;
    -webkit-text-fill-color: transparent;
    background-clip: text;
    margin-bottom: 16px;
  }
  .hero-contact {
    font-size: 24px;
    font-weight: 500;
    color: var(--text-muted);
    margin-bottom: 8px;
  }
  .hero-contact span { color: var(--text); font-weight: 700; }
  .hero-date { font-size: 15px; color: var(--text-muted); }

  /* ── Layout ── */
  html, body, main.container { width: 100%; max-width: none; margin: 0; padding: 0; background: var(--bg); }
  .report-content { width: 100%; max-width: 960px; margin: 0 auto; padding: 48px 24px 80px; }
  .section { margin-bottom: 64px; }
  .section-label {
    font-size: 13px;
    font-weight: 600;
    letter-spacing: .12em;
    text-transform: uppercase;
    color: var(--text-subtle);
    margin-bottom: 20px;
  }

  /* ── Score Hero Cards ── */
  .score-grid { display: grid; grid-template-columns: repeat(3, 1fr); gap: 12px; }
  .score-card {
    background: var(--surface);
    border: 1px solid var(--border);
    border-radius: var(--radius);
    padding: 28px 20px;
    text-align: center;
    position: relative;
    overflow: hidden;
    transition: border-color .2s;
  }
  .score-card:hover { border-color: var(--border-hover); }
  .score-card::before {
    content: '';
    position: absolute;
    top: 0; left: 0; right: 0;
    height: 2px;
  }
  .score-card.simp::before { background: var(--grad-simp); }
  .score-card.loved::before { background: var(--grad-love); }
  .score-card.cold::before { background: var(--grad-cold); }
  .score-emoji { font-size: 24px; margin-bottom: 12px; }
  .score-label { font-size: 13px; font-weight: 600; color: var(--text-muted); letter-spacing: .08em; text-transform: uppercase; margin-bottom: 8px; }
  .score-value { font-size: 64px; font-weight: 900; line-height: 1; letter-spacing: 0; }
  .score-card.simp .score-value { background: var(--grad-simp); -webkit-background-clip: text; -webkit-text-fill-color: transparent; background-clip: text; }
  .score-card.loved .score-value { background: var(--grad-love); -webkit-background-clip: text; -webkit-text-fill-color: transparent; background-clip: text; }
  .score-card.cold .score-value { background: var(--grad-cold); -webkit-background-clip: text; -webkit-text-fill-color: transparent; background-clip: text; }
  .score-bar {
    margin-top: 16px;
    height: 3px;
    background: var(--surface-2);
    border-radius: 99px;
    overflow: hidden;
  }
  .score-bar-fill { height: 100%; border-radius: 99px; }
  .score-card.simp .score-bar-fill { background: var(--grad-simp); }
  .score-card.loved .score-bar-fill { background: var(--grad-love); }
  .score-card.cold .score-bar-fill { background: var(--grad-cold); }

  /* ── 成分表 ── */
  .ingredient-list { display: flex; flex-direction: column; gap: 14px; }
  .ingredient-row {
    display: grid;
    grid-template-columns: 110px 1fr 52px;
    align-items: center;
    gap: 14px;
  }
  .ingredient-name { font-size: 14px; font-weight: 600; color: var(--text); }
  .ingredient-track {
    height: 6px;
    background: var(--surface-2);
    border-radius: 99px;
    overflow: hidden;
  }
  .ingredient-fill { height: 100%; border-radius: 99px; }
  .i-simp { background: var(--grad-simp); }
  .i-loved { background: var(--grad-love); }
  .i-cold { background: var(--grad-cold); }
  .i-tool { background: linear-gradient(90deg, #374151, #6b7280); }
  .ingredient-pct { font-size: 14px; font-weight: 700; text-align: right; }

  /* ── Stat Grid ── */
  .stat-grid { display: grid; grid-template-columns: repeat(2, 1fr); gap: 12px; }
  @media(min-width:640px) { .stat-grid { grid-template-columns: repeat(4, 1fr); } }
  .stat-card {
    background: var(--surface);
    border: 1px solid var(--border);
    border-radius: var(--radius-sm);
    padding: 20px 16px;
    transition: border-color .2s;
  }
  .stat-card:hover { border-color: var(--border-hover); }
  .stat-meta { font-size: 12px; font-weight: 600; color: var(--text-subtle); letter-spacing: .05em; text-transform: uppercase; margin-bottom: 10px; }
  .stat-main { font-size: 28px; font-weight: 800; letter-spacing: -.02em; line-height: 1; }
  .stat-sub { font-size: 13px; color: var(--text-muted); margin-top: 6px; line-height: 1.5; }

  /* ── Compare Bars ── */
  .compare-list { display: flex; flex-direction: column; gap: 20px; }
  .compare-row { }
  .compare-header {
    display: flex;
    justify-content: space-between;
    font-size: 12px;
    font-weight: 600;
    color: var(--text-muted);
    margin-bottom: 8px;
  }
  .compare-track {
    position: relative;
    height: 8px;
    background: var(--surface-2);
    border-radius: 99px;
    overflow: hidden;
  }
  .compare-you {
    position: absolute;
    left: 0; top: 0; bottom: 0;
    border-radius: 99px;
    background: var(--grad-simp);
  }
  .compare-them {
    position: absolute;
    right: 0; top: 0; bottom: 0;
    border-radius: 99px;
    background: var(--grad-love);
  }

  /* ── Danger Warnings ── */
  .warning-card {
    border: 1px solid;
    border-radius: var(--radius-sm);
    padding: 18px 20px;
    margin-bottom: 12px;
  }
  .warning-header {
    display: flex;
    justify-content: space-between;
    align-items: center;
    margin-bottom: 10px;
  }
  .warning-type {
    font-size: 14px;
    font-weight: 700;
    color: var(--text);
  }
  .warning-badge {
    font-size: 11px;
    font-weight: 700;
    border: 1px solid;
    border-radius: 99px;
    padding: 3px 10px;
    letter-spacing: .06em;
  }
  .warning-evidence {
    font-size: 13px;
    line-height: 1.7;
    color: var(--text-muted);
  }

  /* ── Sternberg ── */
  .sternberg-wrap { display: flex; flex-direction: column; gap: 16px; }
  .sternberg-row {
    display: grid;
    grid-template-columns: 130px 1fr 40px;
    align-items: center;
    gap: 14px;
  }
  .sternberg-label { font-size: 12px; font-weight: 600; color: var(--text-muted); }
  .sternberg-track {
    height: 8px;
    background: var(--surface-2);
    border-radius: 99px;
    overflow: hidden;
  }
  .sternberg-fill { height: 100%; border-radius: 99px; }
  .s-passion    { background: linear-gradient(90deg, #ec4899, #f97316); }
  .s-intimacy   { background: linear-gradient(90deg, #a855f7, #3b82f6); }
  .s-commitment { background: linear-gradient(90deg, #22c55e, #06b6d4); }
  .sternberg-val { font-size: 14px; font-weight: 700; text-align: right; color: var(--text-muted); }
  .sternberg-type {
    margin-top: 8px;
    font-size: 14px;
    font-weight: 600;
    color: var(--accent-1);
    padding: 10px 16px;
    background: rgba(168,85,247,.08);
    border: 1px solid rgba(168,85,247,.15);
    border-radius: var(--radius-sm);
  }

  /* ── Gottman ── */
  .gottman-wrap { display: flex; flex-direction: column; gap: 14px; }
  .gottman-ratio-row {
    display: flex;
    justify-content: space-between;
    align-items: center;
  }
  .gottman-ratio-val {
    font-size: 40px;
    font-weight: 900;
    letter-spacing: -.03em;
    color: var(--text);
  }
  .gottman-ratio-label { font-size: 11px; color: var(--text-muted); margin-top: 4px; }
  .gottman-risk-badge {
    font-size: 12px;
    font-weight: 700;
    border: 1px solid;
    border-radius: 99px;
    padding: 6px 14px;
    letter-spacing: .06em;
  }
  .gottman-bar-track {
    height: 6px;
    background: var(--surface-2);
    border-radius: 99px;
    overflow: hidden;
  }
  .gottman-bar-fill { height: 100%; border-radius: 99px; }
  .gottman-horsemen-label { font-size: 11px; font-weight: 600; color: var(--text-subtle); letter-spacing: .08em; text-transform: uppercase; margin-top: 4px; }
  .gottman-horsemen { display: flex; flex-wrap: wrap; gap: 8px; margin-top: 4px; }
  .horseman-chip {
    font-size: 12px;
    font-weight: 600;
    color: #ef4444;
    background: rgba(239,68,68,.1);
    border: 1px solid rgba(239,68,68,.2);
    border-radius: 99px;
    padding: 4px 12px;
  }

  /* ── Personality Table ── */
  .personality-table {
    background: var(--surface);
    border: 1px solid var(--border);
    border-radius: var(--radius-sm);
    overflow: hidden;
    margin-bottom: 16px;
  }
  .pt-row {
    display: grid;
    grid-template-columns: 90px 1fr 1fr;
    border-bottom: 1px solid var(--border);
  }
  .pt-row:last-child { border-bottom: none; }
  .pt-cell {
    padding: 14px 16px;
    font-size: 13px;
    color: var(--text-muted);
    border-right: 1px solid var(--border);
  }
  .pt-cell:last-child { border-right: none; }
  .pt-header .pt-cell { font-size: 11px; font-weight: 700; letter-spacing: .08em; text-transform: uppercase; color: var(--text-subtle); }
  .pt-you   { color: #f59e0b !important; font-weight: 600; }
  .pt-them  { color: #a855f7 !important; font-weight: 600; }
  .pt-label { font-weight: 600; color: var(--text-subtle) !important; font-size: 11px !important; text-transform: uppercase; letter-spacing: .06em; }
  .pursue-alert {
    font-size: 13px;
    line-height: 1.7;
    color: #f97316;
    background: rgba(249,115,22,.08);
    border: 1px solid rgba(249,115,22,.2);
    border-radius: var(--radius-sm);
    padding: 14px 16px;
    margin-bottom: 12px;
  }
  .lang-mismatch-alert {
    font-size: 13px;
    line-height: 1.7;
    color: #eab308;
    background: rgba(234,179,8,.08);
    border: 1px solid rgba(234,179,8,.2);
    border-radius: var(--radius-sm);
    padding: 14px 16px;
  }

  /* ── Strategist ── */
  .strategist-wrap { display: flex; flex-direction: column; gap: 16px; }
  .core-problem-card {
    background: rgba(168,85,247,.06);
    border: 1px solid rgba(168,85,247,.15);
    border-radius: var(--radius-sm);
    padding: 20px;
  }
  .core-problem-label { font-size: 11px; font-weight: 700; letter-spacing: .1em; text-transform: uppercase; color: var(--accent-1); margin-bottom: 10px; }
  .core-problem-text { font-size: 14px; line-height: 1.8; color: var(--text-muted); }
  .strategy-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }
  @media(max-width:560px) { .strategy-grid { grid-template-columns: 1fr; } }
  .strategy-col {
    background: var(--surface);
    border: 1px solid var(--border);
    border-radius: var(--radius-sm);
    padding: 18px;
  }
  .strategy-col-title { font-size: 11px; font-weight: 700; letter-spacing: .1em; text-transform: uppercase; margin-bottom: 14px; }
  .stop-title  { color: #ef4444; }
  .start-title { color: #22c55e; }
  .strategy-list { list-style: none; display: flex; flex-direction: column; gap: 10px; }
  .strategy-stop-item,
  .strategy-start-item { font-size: 13px; line-height: 1.7; color: var(--text-muted); }
  .roadmap-card {
    background: var(--surface);
    border: 1px solid var(--border);
    border-radius: var(--radius-sm);
    padding: 20px;
  }
  .roadmap-label { font-size: 11px; font-weight: 700; letter-spacing: .1em; text-transform: uppercase; color: var(--accent-3); margin-bottom: 10px; }
  .roadmap-text { font-size: 14px; line-height: 1.9; color: var(--text-muted); }

  /* ── Findings ── */
  .findings-list { display: flex; flex-direction: column; gap: 12px; }
  .finding-card {
    display: grid;
    grid-template-columns: 40px 1fr;
    gap: 16px;
    align-items: start;
    background: var(--surface);
    border: 1px solid var(--border);
    border-radius: var(--radius-sm);
    padding: 20px;
    transition: border-color .2s;
  }
  .finding-card:hover { border-color: var(--border-hover); }
  .finding-index {
    font-size: 11px;
    font-weight: 700;
    color: var(--text-subtle);
    font-variant-numeric: tabular-nums;
    letter-spacing: .05em;
    padding-top: 2px;
  }
  .finding-title { font-size: 14px; font-weight: 700; color: var(--text); margin-bottom: 10px; }
  .finding-quote {
    font-size: 13px;
    font-style: italic;
    color: var(--accent-1);
    border-left: 2px solid rgba(168,85,247,.4);
    padding-left: 12px;
    margin-bottom: 10px;
    line-height: 1.6;
  }
  .finding-analysis { font-size: 13px; line-height: 1.7; color: var(--text-muted); }

  /* ── Verdict ── */
  .verdict-card {
    position: relative;
    background: var(--surface);
    border: 1px solid var(--border);
    border-radius: var(--radius);
    padding: 48px 40px;
    text-align: center;
    overflow: hidden;
  }
  .verdict-card::before {
    content: '';
    position: absolute;
    inset: 0;
    background: radial-gradient(ellipse 80% 60% at 50% 100%, rgba(168,85,247,.08) 0%, transparent 70%);
    pointer-events: none;
  }
  .verdict-meta-row {
    display: flex;
    justify-content: center;
    gap: 10px;
    flex-wrap: wrap;
    margin-bottom: 20px;
  }
  .verdict-type-badge {
    display: inline-block;
    font-size: 11px;
    font-weight: 700;
    letter-spacing: .12em;
    text-transform: uppercase;
    color: var(--accent-1);
    background: rgba(168,85,247,.12);
    border: 1px solid rgba(168,85,247,.2);
    border-radius: 99px;
    padding: 6px 14px;
  }
  .verdict-trend-badge {
    display: inline-block;
    font-size: 11px;
    font-weight: 700;
    letter-spacing: .08em;
    color: var(--text-muted);
    background: var(--surface-2);
    border: 1px solid var(--border);
    border-radius: 99px;
    padding: 6px 14px;
  }
  .verdict-type {
    font-size: clamp(32px, 6vw, 52px);
    font-weight: 900;
    letter-spacing: -.03em;
    background: var(--grad-love);
    -webkit-background-clip: text;
    -webkit-text-fill-color: transparent;
    background-clip: text;
    margin-bottom: 8px;
  }
  .verdict-label {
    font-size: 15px;
    color: var(--text-muted);
    margin-bottom: 28px;
  }
  .verdict-divider {
    width: 40px;
    height: 1px;
    background: var(--border);
    margin: 0 auto 28px;
  }
  .verdict-text {
    font-size: 16px;
    line-height: 1.8;
    color: var(--text-muted);
    max-width: 600px;
    margin: 0 auto;
  }

  /* ── Charts ── */
  .chart-card {
    background: var(--surface);
    border: 1px solid var(--border);
    border-radius: var(--radius);
    padding: 28px;
  }
  .chart-title { font-size: 15px; font-weight: 700; color: var(--text); margin-bottom: 20px; }
  .chart-wrap { position: relative; height: 180px; }
  .charts-row { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }

  /* ── Analysis Row ── */
  .analysis-row { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }
  @media(max-width:560px) { .analysis-row { grid-template-columns: 1fr; } }
  .analysis-card {
    background: var(--surface);
    border: 1px solid var(--border);
    border-radius: var(--radius-sm);
    padding: 24px;
  }
  .analysis-card-title {
    font-size: 11px;
    font-weight: 700;
    letter-spacing: .1em;
    text-transform: uppercase;
    color: var(--text-subtle);
    margin-bottom: 16px;
  }

  /* ── Footer ── */
  .footer {
    text-align: center;
    padding: 32px 24px;
    font-size: 11px;
    color: var(--text-subtle);
    border-top: 1px solid var(--border);
    letter-spacing: .03em;
  }

  @media (max-width: 500px) {
    .score-grid { grid-template-columns: 1fr; }
    .charts-row { grid-template-columns: 1fr; }
    .ingredient-row { grid-template-columns: 90px 1fr 40px; }
    .verdict-card { padding: 32px 20px; }
    .analysis-row { grid-template-columns: 1fr; }
    .portrait-grid { grid-template-columns: 1fr; }
    .lang-cards { grid-template-columns: repeat(2, 1fr); }
  }

  /* ── Score Description ── */
  .score-desc {
    margin-top: 10px;
    font-size: 12px;
    color: var(--text-muted);
    line-height: 1.6;
    text-align: left;
  }

  /* ── Relationship Stage Timeline ── */
  .stage-wrap { padding: 4px 0; }
  .stage-timeline {
    display: flex;
    align-items: flex-start;
    gap: 0;
    overflow-x: auto;
    padding-bottom: 12px;
    margin-bottom: 20px;
    scrollbar-width: none;
  }
  .stage-timeline::-webkit-scrollbar { display: none; }
  .stage-node {
    display: flex;
    flex-direction: column;
    align-items: center;
    flex: 1;
    min-width: 80px;
    position: relative;
  }
  .stage-node::before {
    content: '';
    position: absolute;
    top: 8px;
    left: 50%;
    width: 100%;
    height: 2px;
    background: var(--surface-2);
    z-index: 0;
  }
  .stage-node:last-child::before { display: none; }
  .stage-dot {
    width: 18px;
    height: 18px;
    border-radius: 50%;
    background: var(--surface-2);
    border: 2px solid var(--border);
    position: relative;
    z-index: 1;
    margin-bottom: 8px;
    transition: all .3s;
  }
  .stage-node.active .stage-dot {
    background: var(--accent-1);
    border-color: var(--accent-1);
    box-shadow: 0 0 12px rgba(168,85,247,.5);
    transform: scale(1.3);
  }
  .stage-label {
    font-size: 10px;
    color: var(--text-subtle);
    text-align: center;
    line-height: 1.4;
  }
  .stage-node.active .active-label {
    color: var(--accent-1);
    font-weight: 600;
    font-size: 11px;
  }
  .situ-badge {
    background: rgba(234,179,8,.08);
    border: 1px solid rgba(234,179,8,.2);
    border-radius: var(--radius-sm);
    padding: 10px 14px;
    font-size: 13px;
    color: #eab308;
    font-weight: 500;
    margin-bottom: 12px;
  }
  .stage-evidence {
    font-size: 12px;
    color: var(--text-muted);
    margin-top: 6px;
    margin-bottom: 12px;
  }
  .stage-desc {
    font-size: 13px;
    color: var(--text-muted);
    line-height: 1.7;
    margin-bottom: 12px;
  }
  .stage-risk-row, .stage-adv-row {
    display: flex;
    gap: 10px;
    font-size: 13px;
    margin-bottom: 8px;
    align-items: flex-start;
  }
  .stage-risk-label { color: #ef4444; font-weight: 600; white-space: nowrap; }
  .stage-adv-label  { color: #22c55e; font-weight: 600; white-space: nowrap; }
  .stage-risk-text, .stage-adv-text { color: var(--text-muted); }

  /* ── Emotional Asymmetry ── */
  .asym-wrap { padding: 4px 0; }
  .asym-score-row {
    display: flex;
    align-items: center;
    justify-content: space-between;
    margin-bottom: 12px;
    gap: 16px;
  }
  .asym-score-val { font-size: 48px; font-weight: 900; line-height: 1; letter-spacing: -.03em; }
  .asym-score-label { font-size: 11px; color: var(--text-muted); font-weight: 500; margin-top: 4px; }
  .asym-roles { display: flex; flex-direction: column; gap: 6px; }
  .asym-role {
    font-size: 12px;
    font-weight: 600;
    padding: 4px 10px;
    border-radius: 99px;
    border: 1px solid;
  }
  .anchor-role { color: #a855f7; border-color: rgba(168,85,247,.3); background: rgba(168,85,247,.08); }
  .float-role  { color: #6b7280; border-color: rgba(107,114,128,.3); background: rgba(107,114,128,.08); }
  .asym-bar-track { height: 4px; background: var(--surface-2); border-radius: 99px; overflow: hidden; margin-bottom: 14px; }
  .asym-bar-fill  { height: 100%; border-radius: 99px; transition: width .6s; }
  .asym-anchor-desc { font-size: 13px; color: var(--text-muted); line-height: 1.7; margin-bottom: 10px; }
  .asym-conflict { font-size: 13px; color: var(--text-muted); }
  .asym-conflict-label { color: #eab308; font-weight: 600; margin-right: 8px; }

  /* ── Language Patterns ── */
  .lang-wrap { padding: 4px 0; }
  .lang-cards {
    display: grid;
    grid-template-columns: repeat(4, 1fr);
    gap: 10px;
    margin-bottom: 14px;
  }
  .lang-card {
    background: var(--surface);
    border: 1px solid var(--border);
    border-radius: var(--radius-sm);
    padding: 16px 12px;
    text-align: center;
  }
  .lang-card-label { font-size: 12px; font-weight: 600; color: var(--text-subtle); letter-spacing: .05em; text-transform: uppercase; margin-bottom: 8px; }
  .lang-card-val   { font-size: 18px; font-weight: 800; margin-bottom: 4px; }
  .lang-card-sub   { font-size: 12px; color: var(--text-subtle); }
  .lang-stats-row {
    display: flex;
    align-items: center;
    gap: 10px;
    font-size: 12px;
    color: var(--text-muted);
    margin-bottom: 12px;
    flex-wrap: wrap;
  }
  .lang-stat-sep { color: var(--text-subtle); }
  .lang-finding {
    background: var(--surface);
    border: 1px solid var(--border);
    border-left: 3px solid var(--accent-1);
    border-radius: var(--radius-sm);
    padding: 14px 16px;
  }
  .lang-finding-label { font-size: 10px; font-weight: 600; color: var(--accent-1); letter-spacing: .08em; text-transform: uppercase; margin-bottom: 8px; display: block; }
  .lang-finding p { font-size: 13px; color: var(--text-muted); line-height: 1.7; }

  /* ── Personality Portrait ── */
  .portrait-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 16px; margin-bottom: 20px; }
  .portrait-person {
    background: var(--surface);
    border: 1px solid var(--border);
    border-radius: var(--radius);
    padding: 20px;
  }
  .portrait-person-title { font-size: 13px; font-weight: 700; color: var(--text-muted); letter-spacing: .05em; text-transform: uppercase; margin-bottom: 12px; }
  .portrait-traits { display: flex; flex-wrap: wrap; gap: 6px; margin-bottom: 14px; }
  .trait-chip {
    font-size: 12px;
    font-weight: 600;
    padding: 4px 10px;
    border-radius: 99px;
    background: rgba(168,85,247,.12);
    border: 1px solid rgba(168,85,247,.25);
    color: #c084fc;
  }
  .portrait-needs { font-size: 13px; color: var(--text-muted); margin-bottom: 14px; line-height: 1.6; }
  .needs-label { color: var(--accent-1); font-weight: 600; margin-right: 6px; }
  .portrait-defenses-title { font-size: 11px; font-weight: 600; color: var(--text-subtle); text-transform: uppercase; letter-spacing: .05em; margin-bottom: 10px; }
  .defense-item {
    background: var(--surface-2);
    border-radius: var(--radius-sm);
    padding: 10px 12px;
    margin-bottom: 8px;
  }
  .defense-type { font-size: 12px; font-weight: 700; color: #f97316; margin-bottom: 4px; }
  .defense-detail { font-size: 12px; color: var(--text-muted); margin-bottom: 4px; }
  .defense-quote {
    font-size: 12px;
    color: var(--text-muted);
    font-style: italic;
    padding: 4px 8px;
    border-left: 2px solid rgba(249,115,22,.3);
    margin: 6px 0;
  }
  .defense-meaning { font-size: 12px; color: #6b7280; line-height: 1.6; margin-top: 4px; }
  .b5-section { margin-top: 14px; }
  .b5-row { display: flex; justify-content: space-between; align-items: center; padding: 5px 0; border-bottom: 1px solid var(--border); font-size: 12px; }
  .b5-label { color: var(--text-muted); }
  .b5-val { font-weight: 600; font-size: 11px; max-width: 60%; text-align: right; line-height: 1.4; }
  .portrait-trust { font-size: 12px; color: var(--text-muted); margin-top: 12px; line-height: 1.6; }
  .trust-label { color: #3b82f6; font-weight: 600; margin-right: 6px; }

  /* ── Needs-Behavior Map ── */
  .nbm-section {
    background: var(--surface);
    border: 1px solid var(--border);
    border-radius: var(--radius);
    padding: 20px;
  }
  .nbm-title { font-size: 12px; font-weight: 700; color: var(--text-muted); text-transform: uppercase; letter-spacing: .06em; margin-bottom: 16px; }
  .nbm-list { display: flex; flex-direction: column; gap: 14px; }
  .nbm-item {
    background: var(--surface-2);
    border-radius: var(--radius-sm);
    padding: 14px;
  }
  .nbm-behavior { font-size: 13px; font-style: italic; color: var(--text); margin-bottom: 4px; }
  .nbm-arrow { font-size: 18px; color: var(--accent-1); margin: 2px 0; }
  .nbm-need { font-size: 13px; font-weight: 700; color: #c084fc; margin-bottom: 6px; }
  .nbm-decode { font-size: 12px; color: var(--text-muted); line-height: 1.6; }

  /* ── Strategy Quote/Script ── */
  .strategy-reason { font-size: 11px; color: var(--text-muted); margin-top: 4px; line-height: 1.5; }
  .strategy-timing {
    font-size: 11px;
    color: #a855f7;
    margin-top: 4px;
    font-weight: 500;
  }
  .strategy-quote {
    font-size: 11px;
    font-style: italic;
    color: #6b7280;
    padding: 4px 8px;
    border-left: 2px solid rgba(239,68,68,.4);
    margin-top: 6px;
  }
  .strategy-script {
    font-size: 11px;
    font-style: italic;
    color: #6b7280;
    padding: 4px 8px;
    border-left: 2px solid rgba(34,197,94,.4);
    margin-top: 6px;
  }

  /* ── Walk-away Point ── */
  .walkaway-card {
    background: rgba(239,68,68,.06);
    border: 1px solid rgba(239,68,68,.2);
    border-left: 3px solid #ef4444;
    border-radius: var(--radius-sm);
    padding: 18px 20px;
  }
  .walkaway-label { font-size: 12px; font-weight: 700; color: #ef4444; letter-spacing: .06em; margin-bottom: 10px; }
  .walkaway-trigger { font-size: 13px; color: var(--text-muted); line-height: 1.7; margin-bottom: 6px; }
  .walkaway-reason { font-size: 12px; color: #6b7280; line-height: 1.6; }

  /* ── Repair Attempts ── */
  .repair-section { margin-top: 14px; }
  .repair-label { font-size: 11px; font-weight: 600; color: var(--text-subtle); text-transform: uppercase; letter-spacing: .07em; margin-bottom: 8px; }
  .repair-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 6px; }
  .repair-item { background: var(--surface-2); border-radius: 6px; padding: 8px 10px; display: flex; flex-direction: column; gap: 2px; }
  .repair-key { font-size: 10px; color: var(--text-subtle); font-weight: 600; text-transform: uppercase; letter-spacing: .05em; }
  .repair-val { font-size: 12px; color: var(--text-muted); line-height: 1.5; }

  /* ── Emotional Availability ── */
  .ea-card {
    background: var(--surface);
    border: 1px solid var(--border);
    border-radius: var(--radius-sm);
    padding: 16px 18px;
    margin-top: 12px;
  }
  .ea-header { display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px; }
  .ea-label { font-size: 12px; font-weight: 700; color: var(--text-muted); }
  .ea-badge { font-size: 11px; font-weight: 700; border: 1px solid; border-radius: 99px; padding: 3px 10px; letter-spacing: .05em; }
  .ea-evidence { font-size: 13px; color: var(--text-muted); line-height: 1.7; margin-bottom: 6px; }
  .ea-risk { font-size: 12px; color: #6b7280; line-height: 1.6; }

  /* ── Pursue-Distance Loop Steps ── */
  .loop-steps { margin-top: 10px; display: flex; flex-direction: column; gap: 6px; }
  .loop-step { display: flex; align-items: flex-start; gap: 8px; font-size: 12px; color: var(--text-muted); line-height: 1.5; }
  .loop-num { min-width: 20px; height: 20px; border-radius: 50%; background: rgba(249,115,22,.2); color: #f97316; font-size: 11px; font-weight: 700; display: flex; align-items: center; justify-content: center; flex-shrink: 0; }

  /* ── Asymmetry Power/Turning ── */
  .asym-power { font-size: 12px; color: var(--text-muted); margin-top: 8px; line-height: 1.6; }
  .asym-power-label { color: #3b82f6; font-weight: 600; margin-right: 6px; }
  .asym-turning { margin-top: 12px; background: var(--surface-2); border-radius: var(--radius-sm); padding: 12px 14px; }
  .asym-turning-label { font-size: 11px; font-weight: 600; color: #eab308; letter-spacing: .06em; }
  .asym-turning-date { font-size: 11px; color: var(--text-subtle); margin-left: 8px; }
  .asym-turning-event { font-size: 12px; color: var(--text-muted); margin-top: 6px; line-height: 1.6; }

  /* ── Patriarch Wisdom ── */
  .patriarch-wrap {
    background: linear-gradient(135deg, rgba(251,191,36,.05) 0%, rgba(245,158,11,.03) 100%);
    border: 1px solid rgba(251,191,36,.2);
    border-left: 3px solid #f59e0b;
    border-radius: var(--radius);
    padding: 28px;
    position: relative;
    overflow: hidden;
  }
  .patriarch-wrap::before {
    content: '';
    position: absolute;
    top: -40px; right: -40px;
    width: 120px; height: 120px;
    border-radius: 50%;
    background: radial-gradient(circle, rgba(251,191,36,.08) 0%, transparent 70%);
    pointer-events: none;
  }
  .patriarch-avatar-row {
    display: flex;
    align-items: center;
    gap: 14px;
    margin-bottom: 22px;
  }
  .patriarch-avatar {
    font-size: 36px;
    width: 56px;
    height: 56px;
    background: rgba(251,191,36,.1);
    border: 1px solid rgba(251,191,36,.25);
    border-radius: 50%;
    display: flex;
    align-items: center;
    justify-content: center;
    flex-shrink: 0;
  }
  .patriarch-name {
    font-size: 15px;
    font-weight: 700;
    color: #f59e0b;
    margin-bottom: 4px;
  }
  .patriarch-subtitle {
    font-size: 11px;
    color: var(--text-subtle);
    letter-spacing: .04em;
  }
  .patriarch-read {
    background: rgba(0,0,0,.2);
    border: 1px solid rgba(251,191,36,.12);
    border-radius: var(--radius-sm);
    padding: 16px 18px;
    margin-bottom: 20px;
  }
  .patriarch-read-label {
    font-size: 10px;
    font-weight: 700;
    letter-spacing: .1em;
    text-transform: uppercase;
    color: #f59e0b;
    margin-bottom: 8px;
    display: block;
  }
  .patriarch-read-text {
    font-size: 14px;
    color: var(--text);
    line-height: 1.8;
    font-style: italic;
  }
  .patriarch-tactics-title {
    font-size: 11px;
    font-weight: 700;
    letter-spacing: .1em;
    text-transform: uppercase;
    color: rgba(251,191,36,.6);
    margin-bottom: 12px;
  }
  .patriarch-tactics {
    display: flex;
    flex-direction: column;
    gap: 12px;
    margin-bottom: 20px;
  }
  .patriarch-tactic {
    display: grid;
    grid-template-columns: 36px 1fr;
    gap: 12px;
    align-items: start;
    background: rgba(0,0,0,.15);
    border: 1px solid rgba(251,191,36,.1);
    border-radius: var(--radius-sm);
    padding: 14px;
  }
  .patriarch-tactic-num {
    font-size: 11px;
    font-weight: 800;
    color: #f59e0b;
    font-variant-numeric: tabular-nums;
    padding-top: 2px;
  }
  .patriarch-tactic-title {
    font-size: 14px;
    font-weight: 700;
    color: var(--text);
    margin-bottom: 8px;
  }
  .patriarch-tactic-logic {
    font-size: 13px;
    color: var(--text-muted);
    line-height: 1.7;
    margin-bottom: 8px;
  }
  .patriarch-tactic-action {
    font-size: 12px;
    color: #f59e0b;
    background: rgba(245,158,11,.08);
    border: 1px solid rgba(245,158,11,.15);
    border-radius: 6px;
    padding: 8px 12px;
    line-height: 1.6;
  }
  .patriarch-mistake {
    background: rgba(239,68,68,.05);
    border: 1px solid rgba(239,68,68,.15);
    border-radius: var(--radius-sm);
    padding: 16px 18px;
    margin-bottom: 20px;
  }
  .patriarch-mistake-label {
    font-size: 11px;
    font-weight: 700;
    letter-spacing: .08em;
    color: #ef4444;
    margin-bottom: 8px;
  }
  .patriarch-mistake-text {
    font-size: 13px;
    color: var(--text-muted);
    line-height: 1.7;
  }
  .patriarch-quote {
    font-size: 15px;
    font-weight: 600;
    color: #f59e0b;
    font-style: italic;
    text-align: center;
    border: none;
    padding: 0;
    margin: 0;
    line-height: 1.7;
    opacity: .9;
  }
"""
}
