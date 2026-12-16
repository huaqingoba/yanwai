package dev.jev.wechatmood.report

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.ZoneId
import java.util.Locale

internal data class TemperatureReport(val snapshot: TemperatureSnapshot, val comparison: TemperatureComparison,
    val contact: String, val createdAt: Long, val historyCheck: TemperatureHistoryCheck = TemperatureHistoryCheck()) {
    fun toJson() = JSONObject().apply {
        put("schema_version", 1); put("report_kind", KIND); put("created_at", createdAt)
        put("contact", contact); put("range", "temperature")
        put("range_label", "最近两周对比上个月")
        put("requested_count", JSONObject.NULL); put("available_count", snapshot.available)
        put("actual_count", snapshot.baseline.statistics.total + snapshot.recent.statistics.total)
        put("model", JSONObject.NULL); put("insufficient", comparison.trend == TemperatureTrend.INSUFFICIENT)
        put("insufficient_reason", if (comparison.reasons.isEmpty()) JSONObject.NULL else comparison.reasons.joinToString("\n"))
        put("summary", JSONObject().put("text", summary()))
        put("temperature_snapshot", snapshot.toJson())
        put("temperature_history", JSONObject().put("checked_snapshots", historyCheck.checked)
            .put("reduced_dates", JSONArray(historyCheck.reducedDates.sorted().map(LocalDate::toString))))
        put("temperature_comparison", JSONObject().put("trend", comparison.trend.name)
            .put("reasons", JSONArray(comparison.reasons)).put("metrics", JSONArray(comparison.metrics.map { metric ->
                JSONObject().put("key", metric.key).put("label", metric.label)
                    .put("before", metric.before ?: JSONObject.NULL).put("after", metric.after ?: JSONObject.NULL)
                    .put("delta", metric.delta ?: JSONObject.NULL).put("unit", metric.unit).put("vote", metric.vote)
            })))
    }

    private fun summary() = when (comparison.trend) {
        TemperatureTrend.INSUFFICIENT -> "当前记录不足以比较：${comparison.reasons.firstOrNull() ?: "缺少可比较样本。"}"
        TemperatureTrend.STABLE -> "最近两周与上个月相比，主要互动指标没有达到明显变化阈值。"
        TemperatureTrend.WARMING -> "最近两周有多项互动指标上升。"
        TemperatureTrend.COOLING -> "最近两周有多项互动指标下降。"
        TemperatureTrend.MIXED -> "最近两周的互动指标变化不一致，无法归为升温、稳定或降温。"
    }

    companion object {
        const val KIND = "relationship_temperature"
        fun isTemperature(data: JSONObject) = data.optString("report_kind") == KIND
    }
}

internal object TemperatureReportHtml {
    private val dateTime = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.CHINA)
    private fun number(value: Double) = String.format(Locale.ROOT, "%.1f", value).removeSuffix(".0")
    private fun value(metric: TemperatureMetric): String? = when (metric.key) {
        "daily" -> metric.after?.let { "${number(it)} 条/日" }
        "mutual" -> metric.after?.let { "${number(it)}%" }
        "reply", "conversation" -> metric.after?.let(::duration)
        else -> null
    }
    private fun change(metric: TemperatureMetric): String = when {
        metric.delta == null -> "样本不足"
        metric.key == "daily" -> "${number(metric.before!!)} → ${number(metric.after!!)} 条/日（${signed(metric.delta!!)}）"
        metric.key == "mutual" -> "${number(metric.before!!)}% → ${number(metric.after!!)}%（${signed(metric.delta!!)} 个百分点）"
        else -> "${duration(metric.before!!)} → ${duration(metric.after!!)}"
    }
    private fun signed(value: Double) = (if (value > 0) "+" else "") + number(value)
    private fun duration(value: Double) = if (value < 60_000) "${number(value / 1000)} 秒" else "${number(value / 60_000)} 分钟"

    fun render(data: JSONObject, dark: Boolean? = null, skin: ReportSkin = ReportSkin.CLASSIC): String {
        require(TemperatureReport.isTemperature(data))
        val snapshot = TemperatureSnapshot.read(data.getJSONObject("temperature_snapshot"))
        val comparison = data.getJSONObject("temperature_comparison")
        val trend = TemperatureTrend.entries.single { it.name == comparison.getString("trend") }
        val reasons = comparison.getJSONArray("reasons").let { rows -> (0 until rows.length()).map(rows::getString) }
        val metrics = comparison.getJSONArray("metrics").let { rows -> (0 until rows.length()).map { index -> rows.getJSONObject(index) } }
        val scheme = if (skin == ReportSkin.WRAPPED) "dark" else when (dark) {
            true -> "dark"; false -> "light"; null -> "light dark"
        }
        val nightPalette = "body{background:#1e1f22;color:#e1eee6}section,header{background:#19251f;border-color:#394b40}" +
            ".sub,.muted{color:#abbcb1}.metric{border-color:#394b40}.state{background:#203d30;color:#8cd7c0}" +
            ".state[data-trend=COOLING]{background:#442729;color:#ffb4b0}" +
            ".state[data-trend=INSUFFICIENT],.state[data-trend=MIXED]{background:#3f3522;color:#efd08e}" +
            ".reason{background:#302a1d}"
        val styles = if (skin == ReportSkin.WRAPPED) wrappedStyle else when (dark) {
            true -> classicStyle + nightPalette
            false -> classicStyle
            null -> "$classicStyle@media(prefers-color-scheme:dark){$nightPalette}"
        }
        val label = when (trend) {
            TemperatureTrend.WARMING -> "升温"
            TemperatureTrend.STABLE -> "稳定"
            TemperatureTrend.COOLING -> "降温"
            TemperatureTrend.MIXED -> "变化不一致"
            TemperatureTrend.INSUFFICIENT -> "样本不足"
        }
        return buildString {
            append("""<!doctype html><html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover"><meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; connect-src 'none'; object-src 'none'; base-uri 'none'; form-action 'none"><meta name="color-scheme" content="$scheme"><title>关系温度计 · ${ReportHtml.escape(data.getString("contact"))}</title><style>$styles</style></head><body data-report-skin="${skin.id}"><header class="hero"><h1 class="hero-title">关系温度计</h1><p class="hero-contact"><span class="hero-name">${ReportHtml.escape(data.getString("contact"))}</span> · <span class="hero-date">${dateTime.format(Instant.ofEpochMilli(data.getLong("created_at")).atZone(ZoneId.systemDefault()))}</span></p><p class="state" data-trend="${trend.name}">$label</p><p class="warning">${RelationshipTemperature.CAUTION}</p></header><main class="container"><div class="report-content">""")
            append("<section class=\"temperature-panel\"><h2 class=\"section-label\">比较窗口</h2><p>最近两周：<span class=\"range\">${snapshot.periods.recent.label}</span> · ${snapshot.recent.statistics.total} 条消息</p>")
            append("<p>${snapshot.periods.baselineLabel}：<span class=\"range\">${snapshot.periods.baseline.label}</span> · ${snapshot.baseline.statistics.total} 条消息</p>")
            append("<p class=\"muted\">同一联系人、同一已核对账号；最近两周与上个月不重叠，交叠日期从上个月窗口剔除。最近两周按 14 个完整自然日计算。当前数据库共 ${snapshot.available} 条记录，${snapshot.invalidTimes} 条时间无效。</p>")
            append("<p class=\"muted\">已核对 ${data.optJSONObject("temperature_history")?.optInt("checked_snapshots", 0) ?: 0} 份同账号历史快照。</p>")
            append("</section>")
            append("<section class=\"temperature-panel\"><h2 class=\"section-label\">变化点</h2><div class=\"meta\">")
            for (row in metrics) {
                val key = row.getString("key")
                val metric = TemperatureMetric(key, row.getString("label"), nullable(row, "before"), nullable(row, "after"),
                    row.getString("unit"), row.getInt("vote"))
                append("<article class=\"metric\"><strong>${ReportHtml.escape(metric.label)}</strong><p>${ReportHtml.escape(value(metric) ?: "数据不足")}</p><p class=\"muted\">${ReportHtml.escape(change(metric))}</p></article>")
            }
            append("</div><p class=\"muted\">日均按各窗口自然日数归一化；双方发言日占比按双方都有发言的日期计算；最长连续对话按双方都发言且相邻间隔不超过 30 分钟统计；回复间隔取相邻交替发言的中位数，不代表已读耗时。</p></section>")
            if (reasons.isNotEmpty()) {
                append("<section class=\"temperature-panel\"><h2 class=\"section-label\">暂缓判断的原因</h2>")
                reasons.forEach { append("<p class=\"reason\">${ReportHtml.escape(it)}</p>") }
                append("</section>")
            }
            append("<section class=\"temperature-panel\"><h2 class=\"section-label\">判定规则</h2><p>${RelationshipTemperature.METHOD}</p><p>${RelationshipTemperature.THRESHOLDS}</p><p>${RelationshipTemperature.CAUTION}</p></section>")
            val stamp = Instant.ofEpochMilli(data.getLong("created_at"))
            append("</div></main><footer class=\"footer muted\">本报告仅统计互动记录。生成于 ${dateTime.format(stamp.atZone(ZoneId.systemDefault()))} · 未调用模型</footer></body></html>")
        }
    }

    private val classicStyle = """*{box-sizing:border-box}body{margin:0;padding:16px;background:#f5f7f5;color:#182b24;font:15px/1.65 system-ui,sans-serif}main{width:100%}.report-content{max-width:720px;margin:auto;display:grid;gap:12px}section,.hero{padding:18px;border:1px solid #d1ddd5;border-radius:16px;background:#fff}h1,h2,p{margin:0}h1{font-size:1.3rem}h2{font-size:1rem;margin-bottom:10px}.sub,.muted{color:#52655b;font-size:.875rem}.hero-contact,.hero-date{color:#52655b;font-size:.875rem}.state{margin:12px 0;padding:12px;border-radius:12px;background:#ddefe5;color:#20685c;font-size:1.25rem;font-weight:700}.state[data-trend="COOLING"]{background:#f8e8e7;color:#9b3336}.state[data-trend="INSUFFICIENT"],.state[data-trend="MIXED"]{background:#fff2d7;color:#79520c}.meta{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:8px}.metric{padding:12px;border:1px solid #d1ddd5;border-radius:12px}.metric strong{display:block;color:#20685c;font-size:1.15rem}.metric p{margin-top:4px}.reason{padding:10px 12px;border-left:3px solid #79520c;background:#fff8e9;margin-top:8px}.warning{font-size:.875rem}.range{font-variant-numeric:tabular-nums;white-space:nowrap}.section-label{font-size:1rem;margin-bottom:10px}.temperature-panel>p+p{margin-top:8px}.footer{margin:8px auto 0;max-width:720px}"""

    private val wrappedStyle = """
        ${WrappedReportPalette.variables}
        * { box-sizing: border-box; }
        body { margin: 0; font-family: -apple-system, "Noto Sans CJK SC", sans-serif; background: var(--bg); color: var(--text); min-height: 100vh; -webkit-font-smoothing: antialiased; }
        html, body, main.container { width: 100%; max-width: none; margin: 0; padding: 0; background: var(--bg); }
        .hero { position: relative; overflow: hidden; padding: 80px 24px 48px; text-align: center; border-bottom: 1px solid var(--border); }
        ${WrappedReportPalette.heroGradient}
        .hero-title { position: relative; font-size: clamp(42px, 10vw, 76px); font-weight: 900; line-height: 1; letter-spacing: -.03em; background: var(--grad-love); -webkit-background-clip: text; -webkit-text-fill-color: transparent; background-clip: text; margin-bottom: 16px; }
        .hero-contact { font-size: 24px; font-weight: 500; color: var(--text-muted); margin-bottom: 6px; overflow-wrap: anywhere; }
        .hero-name { color: var(--text); font-weight: 700; }
        .hero-date { font-size: 15px; font-weight: 400; color: var(--text-muted); }
        .report-content { width: 100%; max-width: 960px; margin: 0 auto; padding: 40px 24px 56px; display: grid; gap: 16px; }
        .temperature-panel { min-width: 0; padding: 24px; border: 1px solid var(--border); border-radius: var(--radius); background: var(--surface); }
        .section-label { font-size: 13px; font-weight: 700; letter-spacing: .12em; color: var(--text-subtle); margin-bottom: 16px; }
        .temperature-panel>p+p { margin-top: 8px; }
        .sub, .muted { color: var(--text-muted); font-size: 13px; }
        .range { font-variant-numeric: tabular-nums; white-space: nowrap; }
        .state { display: inline-flex; margin: 16px 0 10px; padding: 8px 16px; border: 1px solid rgba(168,85,247,.24); border-radius: 99px; background: rgba(168,85,247,.12); color: var(--accent-1); font-size: 18px; font-weight: 800; }
        .state[data-trend="COOLING"] { border-color: rgba(59,130,246,.24); background: rgba(59,130,246,.12); color: var(--accent-3); }
        .state[data-trend="INSUFFICIENT"], .state[data-trend="MIXED"] { border-color: rgba(245,158,11,.24); background: rgba(245,158,11,.1); color: var(--accent-warm); }
        .warning { padding: 14px 16px; border: 1px solid rgba(245,158,11,.2); border-left: 3px solid var(--accent-warm); border-radius: var(--radius-sm); background: rgba(245,158,11,.06); color: var(--accent-warm); font-size: 13px; line-height: 1.7; }
        .meta { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px; }
        .metric { min-width: 0; padding: 16px; border: 1px solid var(--border); border-radius: var(--radius-sm); background: var(--surface-2); overflow-wrap: anywhere; }
        .metric strong { display: block; color: var(--accent-1); font-size: 16px; font-weight: 800; }
        .metric p { margin-top: 4px; }
        .reason { margin-top: 8px; padding: 12px 14px; border-left: 3px solid var(--accent-warm); border-radius: 0 var(--radius-sm) var(--radius-sm) 0; background: rgba(245,158,11,.06); color: var(--text-muted); }
        .footer { padding: 0 24px 32px; color: var(--text-subtle); font-size: 12px; text-align: center; }
        @media (max-width: 520px) { .report-content { padding: 28px 16px 40px; } .temperature-panel { padding: 18px; } .meta { grid-template-columns: 1fr; } }
    """.trimIndent()

    private fun nullable(row: JSONObject, key: String) = if (row.isNull(key)) null else row.getDouble(key)
}
