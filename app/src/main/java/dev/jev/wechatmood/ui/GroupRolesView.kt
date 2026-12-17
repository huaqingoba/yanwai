package dev.jev.wechatmood.ui

import android.app.Activity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.ToggleButton
import dev.jev.wechatmood.group.GroupRoleMap
import dev.jev.wechatmood.glass.LiquidGlassSpinner
import dev.jev.wechatmood.hook.ReplyTheme
import dev.jev.wechatmood.report.ReportRange
import java.time.Instant
import java.time.format.DateTimeFormatter

/** Local-only group role summary. The only retained data is the current display model. */
internal class GroupRolesView(private val activity: Activity, private val theme: ReplyTheme) {
    val root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val rangeLabels = listOf("最近 100 条", "最近 300 条", "最近 1,000 条", "全部记录")
    private val ranges = ReportRange.fixed
    private val range = LiquidGlassSpinner(activity).apply {
        adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, rangeLabels)
        setSelection(1)
        contentDescription = "选择群聊统计范围"
    }
    private val includeTopics = ToggleButton(activity).apply {
        textOn = "话题地图：开"; textOff = "话题地图：关"
        isChecked = false
        contentDescription = "开启或关闭本地关键词话题地图"
    }
    private val member = LiquidGlassSpinner(activity).apply { contentDescription = "筛选群聊成员" }
    private val status = theme.label("选择统计范围，结果只在本机计算。", 12f, theme.muted).apply {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private var snapshot: GroupRoleMap? = null
    private var memberKeys: List<String?> = listOf(null)
    private var selectedMember: String? = null
    private var onRead: ((ReportRange, Boolean) -> Unit)? = null

    init {
        val controls = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(range, LinearLayout.LayoutParams(-1, theme.dp(48)))
            addView(includeTopics, LinearLayout.LayoutParams(-1, theme.dp(48)))
            addView(member, LinearLayout.LayoutParams(-1, theme.dp(48)))
        }
        root.addView(theme.label("发起、回应与中继均来自当前群聊的本地记录。", 14f, bold = true))
        root.addView(theme.label("发起：与上一条相隔至少 30 分钟；回应：可核验引用或 5 分钟内的相邻接话。相邻接话只作线索。", 12f, theme.muted)
            .apply { setPadding(0, theme.dp(5), 0, theme.dp(5)) })
        root.addView(theme.label("中继：分享链接或微信卡片格式；话题按本地关键词归类。成员按记录中的发言人名称精确筛选。", 12f, theme.muted))
        root.addView(controls, LinearLayout.LayoutParams(-1, -2).apply { topMargin = theme.dp(8) })
        root.addView(status, LinearLayout.LayoutParams(-1, -2).apply { topMargin = theme.dp(6) })
        root.addView(content, LinearLayout.LayoutParams(-1, -2).apply { topMargin = theme.dp(8) })

        range.onItemSelectedListener = selection { onRead?.invoke(selectedRange(), includeTopics.isChecked) }
        includeTopics.setOnCheckedChangeListener { _, _ -> onRead?.invoke(selectedRange(), includeTopics.isChecked) }
        member.onItemSelectedListener = selection {
            selectedMember = memberKeys.getOrNull(member.selectedItemPosition)
            snapshot?.let(::render)
        }
    }

    fun setReader(reader: (ReportRange, Boolean) -> Unit) { onRead = reader }
    fun selectedRange() = ranges[range.selectedItemPosition.coerceIn(ranges.indices)]
    fun includesTopics() = includeTopics.isChecked

    fun loading() {
        status.text = "正在从已核对的当前微信账号读取此群记录…"
    }

    fun fail(message: String) {
        snapshot = null
        status.text = message
        content.removeAllViews()
    }

    fun show(value: GroupRoleMap) {
        val prior = selectedMember
        snapshot = value
        memberKeys = listOf(null) + value.members.map { it.speaker }
        val labels = listOf("全部成员") + value.members.map { person ->
            profileMemberName(person.speaker) ?: person.speaker
        }
        member.adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, labels)
        selectedMember = prior?.takeIf { it in memberKeys }
        member.setSelection(memberKeys.indexOf(selectedMember).coerceAtLeast(0))
        val from = value.firstAt?.let(::formatTime) ?: "—"
        val through = value.lastAt?.let(::formatTime) ?: "—"
        val sourceNote = if (value.includesTopics) " · 话题地图在本机按关键词归类" else ""
        status.text = "${selectedRange().title} · 本群共 ${value.available} 条消息 · 本次读取 ${value.rows} 条" +
            " · 发言人归属 ${value.members.size} 位 · $from — $through · 时区 ${value.zone.id}" +
            "${if (value.invalidTimes > 0) " · 时间无效 ${value.invalidTimes} 条" else ""}$sourceNote。"
        render(value)
    }

    private fun render(value: GroupRoleMap) {
        content.removeAllViews()
        val visible = value.members.filter { profileMemberMatches(it.speaker, selectedMember) }
        addCard("群聊概览", "统计 ${value.messages} 条消息 · 发言人 ${value.members.size} 位\n" +
            "未知成员 ${value.unknownMessages} 条 · 未能归属的引用回复 ${value.unresolvedQuotes} 条" +
            (if (value.messages > 0) "\n发起数不含统计范围最早一条消息；回复链使用当前范围内的消息 ID。" else ""))
        if (visible.isEmpty()) addCard("成员分工", "这个范围内还没有可归属的成员发言。")
        visible.forEach { person ->
            val busiest = person.hourly.withIndex().maxByOrNull { it.value }?.takeIf { it.value > 0 }
            val periods = listOf("清晨" to (0..5), "上午" to (6..10), "中午" to (11..13),
                "下午" to (14..17), "晚上" to (18..23)).mapNotNull { (name, hours) ->
                val count = hours.sumOf { person.hourly[it] }
                "$name $count 条".takeIf { count > 0 }
            }
            val text = "发言 ${person.messages} · 话题发起 ${person.starts} · 回应 ${person.replies}" +
                "（引用 ${person.quotedReplies} / 相邻接话 ${person.adjacentReplies}） · 中继 ${person.relays}" +
                (if (periods.isEmpty()) "" else "\n时段：${periods.joinToString(" · ")}") +
                (busiest?.let { "\n最活跃小时：${it.index} 时（${it.value} 条）" } ?: "")
            addCard(profileMemberName(person.speaker) ?: person.speaker, text)
        }
        val links = value.links.filter { link ->
            profileMemberMatches(link.from, selectedMember) || profileMemberMatches(link.to, selectedMember)
        }.take(12)
        if (links.isNotEmpty()) addCard("回应线索 · 回应者 → 被回复者", links.joinToString("\n") { link ->
            "${profileMemberName(link.from) ?: link.from} → ${profileMemberName(link.to) ?: link.to}：" +
                "引用 ${link.quoted} · 相邻 ${link.adjacent}"
        })
        if (value.includesTopics) {
            val topics = visible.flatMap { it.topics.entries }
                .groupBy({ it.key }, { it.value }).mapValues { (_, counts) -> counts.sum() }
                .entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            addCard("话题地图 · 关键词线索", if (topics.isEmpty()) "没有可显示的话题线索。" else
                topics.joinToString("\n") { "${it.key} · ${it.value} 条" })
        }
        if (value.unknownMessages > 0 || value.unresolvedQuotes > 0)
            addCard("归属说明", "未知发言人以及无法通过本群消息 ID 配对的引用均保持未归属；昵称变化也可能把同一成员拆成多行。")
    }

    private fun addCard(title: String, text: String) {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(theme.dp(12), theme.dp(10), theme.dp(12), theme.dp(10))
            background = theme.shape(theme.card, 12, theme.border)
            addView(theme.label(title, 14f, theme.accent, bold = true))
            addView(theme.label(text, 13f).apply { setPadding(0, theme.dp(4), 0, 0) })
        }
        content.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = theme.dp(7) })
    }

    private fun formatTime(value: Long) = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
        .withZone(java.time.ZoneId.systemDefault()).format(Instant.ofEpochMilli(value))

    private fun selection(action: () -> Unit) = object : android.widget.AdapterView.OnItemSelectedListener {
        override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) = action()
    }
}
