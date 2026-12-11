package dev.jev.wechatmood.report

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** Chart.js enhances ordinary HTML summaries and tables; no script is needed to read the report. */
internal object ReportCharts {
    const val ASSET_PATH = "report/chart.umd.min.js"
    const val SCRIPT_URL = "file:///android_asset/report/chart.umd.min.js"
    private fun number(value: Double) = String.format(Locale.CHINA, "%.1f", value).removeSuffix(".0")
    private fun percent(count: Int, total: Int) = if (total == 0) "0" else number(count * 100.0 / total)

    fun notice(stats: ReportStatistics?): String = if (stats == null) "" else
        """<p id="chart-fallback-notice" class="chart-notice" role="status">图表加载失败，已显示文字摘要</p>"""

    fun render(stats: ReportStatistics?): String = buildString {
        append("""<section id="trend-charts" aria-labelledby="trends-title"><h2 id="trends-title">趋势图表</h2>""")
        if (stats == null) {
            append("""<p class="missing">本报告未记录本地统计，暂无图表。</p></section>""")
            return@buildString
        }
        val other = if (stats.groupChat) "其他成员" else "对方"
        val split = stats.daily.isNotEmpty() && stats.daily.all { it.self != null && it.other != null }
        fun canvas(id: String, label: String) {
            append("""<div class="chart-canvas" hidden><canvas id="$id" role="img" aria-label="$label" aria-describedby="$id-summary">$label</canvas></div>""")
        }
        append("""<figure class="chart" id="daily-chart"><h3>最近 14 天每日消息量</h3>""")
        canvas("daily-canvas", "最近十四天每日消息量，我与$other 的双线趋势")
        append("""<div class="chart-fallback" id="daily-canvas-summary">""")
        if (stats.daily.isEmpty()) append("<p>缺少有效时间，暂无每日趋势。</p>") else {
            val total = stats.daily.sumOf { it.count }
            val peak = stats.daily.maxOf { it.count }
            append("<p>最近 14 天日均 ${number(total / 14.0)} 条，峰值 $peak 条，共 $total 条。</p>")
            if (!split) append("<p>旧报告未记录每日双方条数，当前显示每日总量表格。</p>")
        }
        append("</div>")
        if (stats.daily.isNotEmpty()) {
            append("""<p class="chart-caption">截至 ${stats.daily.last().date} · 所选范围内，空白日计 0</p>""")
            tableStart("每日消息明细", listOf("日期", "我发", other, "未区分", "合计"))
            for (day in stats.daily) row(day.date.toString(), day.self?.toString() ?: "未记录",
                day.other?.toString() ?: "未记录", day.unknownSender?.toString() ?: "未记录", "${day.count} 条")
            tableEnd()
        }
        append("</figure>")

        append("""<figure class="chart" id="sender-chart"><h3>双方消息占比</h3>""")
        canvas("sender-canvas", "我与$other 的消息占比环形图")
        append("""<div class="chart-fallback" id="sender-canvas-summary">""")
        if (stats.total == 0) append("<p>所选范围内没有消息，暂无占比。</p>") else {
            append("<p>我发 ${stats.self} 条（${percent(stats.self, stats.total)}%），$other ${stats.other} 条（${percent(stats.other, stats.total)}%）")
            if (stats.unknownSender > 0) append("，未区分 ${stats.unknownSender} 条（${percent(stats.unknownSender, stats.total)}%）")
            append("。</p>")
        }
        append("</div>")
        tableStart("发送方消息明细", listOf("发送方", "消息数", "占比"))
        row("我", "${stats.self} 条", "${percent(stats.self, stats.total)}%")
        row(other, "${stats.other} 条", "${percent(stats.other, stats.total)}%")
        if (stats.unknownSender > 0) row("未区分", "${stats.unknownSender} 条", "${percent(stats.unknownSender, stats.total)}%")
        tableEnd()
        append("</figure>")

        append("""<figure class="chart" id="hourly-chart"><h3>24 小时活跃时段</h3>""")
        canvas("hourly-canvas", "零至二十三点的消息量柱状图")
        append("""<div class="chart-fallback" id="hourly-canvas-summary">""")
        if (stats.timestamped == 0) append("<p>缺少有效时间，暂无活跃时段。</p>") else {
            val peak = stats.hourly.maxOrNull() ?: 0
            val hours = stats.hourly.indices.filter { stats.hourly[it] == peak }.joinToString("、") { "$it 时" }
            append("<p>最活跃：$hours，各 $peak 条；有有效时间的消息共 ${stats.timestamped} 条。</p>")
        }
        append("</div>")
        append("""<p class="chart-caption">所选范围累计 · 时区 ${ReportHtml.escape(stats.zone.id)}</p>""")
        tableStart("每小时消息明细", listOf("时段", "消息数"))
        stats.hourly.forEachIndexed { hour, count ->
            val label = hour.toString().padStart(2, '0')
            row("$label:00–$label:59", "$count 条")
        }
        tableEnd()
        append("</figure></section>")
    }

    private fun StringBuilder.tableStart(title: String, columns: List<String>) {
        // Open without JavaScript. Only successfully drawn charts may collapse their own table.
        append("""<details class="chart-details" open><summary>$title</summary><div class="table-scroll"><table><thead><tr>""")
        columns.forEach { append("<th scope=\"col\">$it</th>") }
        append("</tr></thead><tbody>")
    }

    private fun StringBuilder.row(vararg cells: String) {
        append("<tr>")
        cells.forEachIndexed { index, cell ->
            if (index == 0) append("<th scope=\"row\">$cell</th>") else append("<td>$cell</td>")
        }
        append("</tr>")
    }

    private fun StringBuilder.tableEnd() { append("</tbody></table></div></details>") }

    fun scripts(stats: ReportStatistics?, templateScript: String? = null): String {
        if (stats == null) return ""
        // Only local counts and fixed labels enter JavaScript, never contact names or model prose.
        val data = JSONObject().put("otherLabel", if (stats.groupChat) "其他成员" else "对方")
            .put("days", JSONArray(stats.daily.map { it.date.toString() }))
            .put("selfDaily", JSONArray(stats.daily.map { it.self ?: JSONObject.NULL }))
            .put("otherDaily", JSONArray(stats.daily.map { it.other ?: JSONObject.NULL }))
            .put("splitAvailable", stats.daily.isNotEmpty() && stats.daily.all { it.self != null && it.other != null })
            .put("share", JSONArray(listOf(stats.self, stats.other, stats.unknownSender)))
            .put("hours", JSONArray(stats.hourly)).put("timestamped", stats.timestamped).put("total", stats.total)
        // Wrapped keeps the upstream chart styling and canvas IDs while sharing this exact local payload
        // and pinned asset/inline protocol. Do not add fields to the classic payload (golden output).
        if (templateScript != null) data.put("dailyTotals", JSONArray(stats.daily.map { it.count }))
        return """<script id="report-chart-data" type="application/json">$data</script>
            <script src="$SCRIPT_URL"></script><script>${templateScript ?: script}</script>"""
    }

    private const val script = """
        (function () {
            'use strict';
            var notice = document.getElementById('chart-fallback-notice');
            if (typeof window.Chart !== 'function') return;
            var data;
            try { data = JSON.parse(document.getElementById('report-chart-data').textContent); }
            catch (error) { return; }
            var charts = [];
            var failed = false;
            var attempted = 0;
            function palette() {
                var style = getComputedStyle(document.documentElement);
                function color(name) { return style.getPropertyValue('--' + name).trim(); }
                return { primary: color('primary'), accent: color('accent'), danger: color('danger'),
                    neutral: color('neutral'), ink: color('ink'), line: color('line'), card: color('card') };
            }
            function draw(id, config) {
                attempted++;
                var canvas = document.getElementById(id);
                var frame = canvas.parentElement;
                var figure = frame.parentElement;
                var chart;
                try {
                    frame.hidden = false;
                    if (!canvas.getContext('2d')) throw new Error('Canvas unavailable');
                    chart = new Chart(canvas, config);
                    if (!chart.ctx) throw new Error('Chart unavailable');
                    charts.push(chart);
                    figure.classList.add('chart-ready');
                    figure.querySelector('.chart-details').open = false;
                } catch (error) {
                    failed = true;
                    var partial = chart || Chart.getChart(canvas);
                    if (partial) partial.destroy();
                    frame.hidden = true;
                }
            }
            function options(cartesian) {
                var result = { responsive: true, maintainAspectRatio: false, animation: false };
                if (cartesian) result.scales = { y: { beginAtZero: true, ticks: { precision: 0 } } };
                return result;
            }
            function applyTheme() {
                var colors = palette();
                Chart.defaults.color = colors.ink;
                Chart.defaults.borderColor = colors.line;
                charts.forEach(function (chart) {
                    chart.data.datasets.forEach(function (dataset, index) {
                        if (chart.config.type === 'doughnut') {
                            dataset.backgroundColor = [colors.primary, colors.accent, colors.neutral];
                            dataset.borderColor = colors.card;
                        } else {
                            dataset.backgroundColor = index === 0 ? colors.primary : colors.accent;
                            dataset.borderColor = dataset.backgroundColor;
                        }
                    });
                    chart.options.color = colors.ink;
                    chart.options.plugins.legend.labels.color = colors.ink;
                    Object.keys(chart.options.scales || {}).forEach(function (key) {
                        var scale = chart.options.scales[key];
                        scale.grid.color = colors.line;
                        scale.border.color = colors.line;
                        scale.ticks.color = colors.ink;
                    });
                    chart.update('none');
                });
            }
            try {
                applyTheme();
                var colors = palette();
                if (data.splitAvailable) draw('daily-canvas', { type: 'line',
                    data: { labels: data.days.map(function (day) { return day.slice(5); }), datasets: [
                        { label: '我', data: data.selfDaily, borderColor: colors.primary, backgroundColor: colors.primary },
                        { label: data.otherLabel, data: data.otherDaily, borderColor: colors.accent, backgroundColor: colors.accent }
                    ] }, options: options(true) });
                if (data.total > 0) draw('sender-canvas', { type: 'doughnut',
                    data: { labels: ['我', data.otherLabel, '未区分'], datasets: [
                        { data: data.share, backgroundColor: [colors.primary, colors.accent, colors.neutral], borderColor: colors.card }
                    ] }, options: options(false) });
                if (data.timestamped > 0) draw('hourly-canvas', { type: 'bar',
                    data: { labels: data.hours.map(function (_, hour) { return String(hour).padStart(2, '0') + '时'; }), datasets: [
                        { label: '消息量', data: data.hours, backgroundColor: colors.primary, borderColor: colors.primary }
                    ] }, options: options(true) });
                if (!failed && (attempted > 0 || data.total === 0)) notice.hidden = true;
                var scheme = window.matchMedia('(prefers-color-scheme: dark)');
                if (scheme.addEventListener) scheme.addEventListener('change', applyTheme);
                else if (scheme.addListener) scheme.addListener(applyTheme);
            } catch (error) {
                // Keep all not-yet-rendered summaries and their already-open tables visible.
                notice.hidden = false;
            }
        }());
    """
}
