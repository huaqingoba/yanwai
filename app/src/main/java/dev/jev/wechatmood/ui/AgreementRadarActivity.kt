package dev.jev.wechatmood.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.provider.CalendarContract
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.DatePicker
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import android.app.DatePickerDialog
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.card.MaterialCardView
import dev.jev.wechatmood.R
import dev.jev.wechatmood.databinding.ReportPageBinding
import dev.jev.wechatmood.memory.AgreementEntry
import dev.jev.wechatmood.memory.AgreementItem
import dev.jev.wechatmood.memory.AgreementStatus
import dev.jev.wechatmood.memory.FactEvidence
import dev.jev.wechatmood.memory.MemoryStorage
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class AgreementRadarActivity : AppCompatActivity() {
    private lateinit var binding: ReportPageBinding
    private lateinit var list: ListView
    private lateinit var adapter: AgreementRows
    private var selected = AgreementStatus.TODO
    private var allStatuses = false
    private val filters = listOf(
        "待确认" to AgreementStatus.CANDIDATE,
        "待办" to AgreementStatus.TODO,
        "完成" to AgreementStatus.DONE,
        "忽略" to AgreementStatus.IGNORED,
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ReportPageBinding.inflate(layoutInflater)
        setContentView(binding.root)
        title = "约定雷达"
        binding.heading.text = title
        binding.back.setOnClickListener { finish() }
        binding.status.text = "还没有约定候选或待办。打开聊天整理档案后，已确认的计划和日期会出现在这里供你核对。"
        list = ListView(this).apply {
            cacheColorHint = android.graphics.Color.TRANSPARENT
            divider = android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
            dividerHeight = dp(10)
            setPadding(dp(16), dp(8), dp(16), dp(16))
            clipToPadding = false
            setBackgroundColor(ContextCompat.getColor(this@AgreementRadarActivity, R.color.page_background))
            emptyView = binding.status
        }
        adapter = AgreementRows()
        list.adapter = adapter
        list.setOnItemClickListener { _, _, position, _ -> showEvidence(adapter.getItem(position)) }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(this@AgreementRadarActivity, R.color.page_background))
        }
        val chipGroup = ChipGroup(this).apply {
            isSingleSelection = true
            isSelectionRequired = true
            setPadding(dp(12), dp(4), dp(12), dp(4))
            filters.forEach { (label, status) ->
                addView(Chip(this@AgreementRadarActivity).apply {
                    text = label
                    isCheckable = true
                    id = View.generateViewId()
                    tag = status
                })
            }
            addView(Chip(this@AgreementRadarActivity).apply {
                text = "全部"
                isCheckable = true
                id = View.generateViewId()
                tag = "all"
            })
        }
        chipGroup.setOnCheckedStateChangeListener { group, checkedIds ->
            val chip = checkedIds.firstOrNull()?.let { group.findViewById<Chip>(it) }
                ?: return@setOnCheckedStateChangeListener
            allStatuses = chip.tag == "all"
            (chip.tag as? AgreementStatus)?.let { selected = it }
            refresh()
        }
        chipGroup.check(chipGroup.getChildAt(1).id)
        content.addView(chipGroup, LinearLayout.LayoutParams(-1, -2))
        content.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        binding.contentArea.addView(content, 0, android.widget.FrameLayout.LayoutParams(-1, -1))
        refresh()
    }

    override fun onResume() { super.onResume(); if (::adapter.isInitialized) refresh() }

    private fun refresh() {
        if (!::adapter.isInitialized) return
        val all = MemoryStorage.agreementItems(this)
        val visible = all.filter { allStatuses || it.entry.status == selected }
        adapter.replace(visible)
        binding.status.text = when {
            allStatuses && all.isEmpty() -> "还没有约定候选或待办。聊天整理出的明确计划与重要日期会先列在「待确认」。"
            visible.isEmpty() && selected == AgreementStatus.CANDIDATE -> "没有待确认项目。新的候选会先显示原话和来源，等你核对后才加入待办。"
            visible.isEmpty() && selected == AgreementStatus.TODO -> {
                val waiting = all.count { it.entry.status == AgreementStatus.CANDIDATE }
                if (waiting > 0) "这里暂时没有待办；有 $waiting 条候选在「待确认」里等你核对。"
                else "这里暂时没有待办项目。"
            }
            visible.isEmpty() -> "这里暂时没有${selected.label}项目。"
            else -> ""
        }
    }

    private fun confirm(item: AgreementItem) {
        val message = buildString {
            append(item.contact).append(" · ").append(item.entry.kind.label).append("\n\n")
            append(item.entry.fact.topic).append("：").append(item.entry.fact.text)
            item.entry.dueAt.takeIf { it > 0 }?.let {
                append("\n\n").append(if (item.entry.dueAtFromModel) "模型日期建议（请核对）：" else "日期建议（请核对）：")
                    .append(formatDate(it))
            }
            append("\n\n")
            append(evidence(item.entry, compact = true))
            append("\n\n确认后只会加入本机待办；不会向聊天对象发送消息。提醒日期可之后再改，也可手动加入系统日历。")
        }
        MaterialAlertDialogBuilder(this).setTitle("把这条事项加入待办？").setMessage(message)
            .setNegativeButton("再看看", null)
            .setPositiveButton("确认加入") { _, _ -> decide(item, AgreementStatus.TODO) }
            .show().findViewById<TextView>(android.R.id.message)?.setTextIsSelectable(true)
    }

    private fun decide(item: AgreementItem, status: AgreementStatus,
        dueAt: Long = item.entry.dueAt, allDay: Boolean = item.entry.allDay) {
        runCatching {
            MemoryStorage.decideAgreementForContact(this, item.contactKey, item.entry, status, dueAt, allDay)
        }.onSuccess { refresh() }.onFailure {
            Toast.makeText(this, it.message ?: "保存失败，请刷新后重试", Toast.LENGTH_LONG).show()
            refresh()
        }
    }

    private fun chooseDate(item: AgreementItem) {
        val zone = ZoneId.systemDefault()
        val date = if (item.entry.dueAt > 0) Instant.ofEpochMilli(item.entry.dueAt).atZone(zone).toLocalDate()
            else LocalDate.now(zone)
        DatePickerDialog(this, { _: DatePicker, year: Int, month: Int, day: Int ->
            val selectedDate = LocalDate.of(year, month + 1, day)
            val time = if (item.entry.allDay || item.entry.dueAt <= 0) LocalTime.MIDNIGHT
                else Instant.ofEpochMilli(item.entry.dueAt).atZone(zone).toLocalTime()
            val due = selectedDate.atTime(time).atZone(zone).toInstant().toEpochMilli()
            decide(item, AgreementStatus.TODO, due, item.entry.allDay || item.entry.dueAt <= 0)
        }, date.year, date.monthValue - 1, date.dayOfMonth).show()
    }

    private fun addToCalendar(item: AgreementItem) {
        if (item.entry.dueAt <= 0) {
            Toast.makeText(this, "先为这条待办选择提醒日期", Toast.LENGTH_SHORT).show()
            chooseDate(item)
            return
        }
        MaterialAlertDialogBuilder(this).setTitle("打开系统日历？")
            .setMessage("将事项标题和聊天证据预填到系统日历。日历不会自动保存，打开后由你核对并决定是否保存。")
            .setNegativeButton("取消", null)
            .setPositiveButton("打开日历") { _, _ ->
                val entry = item.entry
                val description = evidence(entry, compact = false)
                val end = if (entry.allDay) Instant.ofEpochMilli(entry.dueAt).atZone(ZoneId.systemDefault())
                    .toLocalDate().plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
                else entry.dueAt + 60L * 60 * 1000
                val intent = Intent(Intent.ACTION_INSERT).setData(CalendarContract.Events.CONTENT_URI)
                    .putExtra(CalendarContract.Events.TITLE, "${entry.kind.label} · ${entry.fact.text}".take(120))
                    .putExtra(CalendarContract.Events.DESCRIPTION, description.take(4_000))
                    .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, entry.dueAt)
                    .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, end)
                    .putExtra(CalendarContract.Events.ALL_DAY, entry.allDay)
                if (!entry.allDay) intent.putExtra(CalendarContract.Events.EVENT_TIMEZONE, ZoneId.systemDefault().id)
                try { startActivity(intent) }
                catch (_: ActivityNotFoundException) {
                    Toast.makeText(this, "没有可用的系统日历应用", Toast.LENGTH_LONG).show()
                }
            }.show()
    }

    private fun showEvidence(item: AgreementItem) {
        val message = buildString {
            append(item.contact).append(" · ").append(item.entry.status.label).append(" · ").append(item.entry.kind.label)
            append("\n\n").append(item.entry.fact.topic).append("：").append(item.entry.fact.text)
            if (item.entry.dueAt > 0) append("\n\n提醒日期：").append(formatDate(item.entry.dueAt))
            if (item.sourceChanged) append("\n\n聊天档案已有更新或结束记录；这里保留你原先确认的待办快照。")
            append("\n\n").append(evidence(item.entry, compact = false))
        }
        MaterialAlertDialogBuilder(this).setTitle("原话与证据").setMessage(message)
            .setPositiveButton("关闭", null).show()
            .findViewById<TextView>(android.R.id.message)?.setTextIsSelectable(true)
    }

    private fun evidence(entry: AgreementEntry, compact: Boolean): String = buildString {
        val fact = entry.fact
        val proposals = listOfNotNull(fact.proposal, fact.question).distinctBy { it.id }
        for (source in proposals) {
            append(if (fact.proposal?.id == source.id) "提议" else "此前提问")
                .append(" · ").append(source.speaker.ifBlank { "未知" })
                .append(" · ").append(formatTimestamp(source.time)).append("\n“")
                .append(source.text).append("”\n")
        }
        val knownIds = proposals.mapTo(hashSetOf()) { it.id }
        val sources = FactEvidence.recorded(fact).filter { it.id !in knownIds }
        val shown = if (compact) sources.takeLast(2) else sources
        for (source in shown) {
            append("依据 · ").append(source.speaker.ifBlank { "未知" })
                .append(" · ").append(formatTimestamp(source.time)).append("\n“")
                .append(source.quote).append("”\n")
        }
        if (shown.isEmpty() && proposals.isEmpty()) append("聊天来源不可用")
        if (compact && sources.size > shown.size) append("…另有 ").append(sources.size - shown.size).append(" 条来源")
    }.trim()

    private fun formatTimestamp(time: Long): String = if (time <= 0) "未知时间" else
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(time))

    private fun formatDate(time: Long): String = DateTimeFormatter.ofPattern("yyyy-MM-dd")
        .withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(time))

    private fun dp(value: Int) = (resources.displayMetrics.density * value + .5f).toInt()

    private inner class AgreementRows : BaseAdapter() {
        private var items = emptyList<AgreementItem>()
        fun replace(values: List<AgreementItem>) { items = values; notifyDataSetChanged() }
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val holder = (convertView?.tag as? Holder) ?: createRow()
            val item = getItem(position)
            holder.item = item
            val entry = item.entry
            holder.heading.text = "${item.contact}  ·  ${entry.status.label}"
            holder.heading.setTypeface(null, Typeface.BOLD)
            holder.summary.text = "${entry.kind.label} · ${entry.fact.topic}\n${entry.fact.text}"
            holder.source.text = listOfNotNull(
                entry.dueAt.takeIf { it > 0 }?.let {
                    when {
                        entry.status == AgreementStatus.CANDIDATE && entry.dueAtFromModel -> "模型日期建议（请核对）：${formatDate(it)}"
                        entry.status == AgreementStatus.CANDIDATE -> "日期建议（请核对）：${formatDate(it)}"
                        else -> "提醒日期：${formatDate(it)}"
                    }
                },
                if (entry.status == AgreementStatus.TODO && entry.dueAt <= 0) "还没有提醒日期" else null,
                if (item.sourceChanged) "聊天档案已有更新；此处保留原待办" else null,
                evidence(entry, compact = true),
            ).joinToString("\n\n")
            holder.source.visibility = if (holder.source.text.isBlank()) View.GONE else View.VISIBLE
            val buttons = holder.buttons
            buttons.removeAllViews()
            when (entry.status) {
                AgreementStatus.CANDIDATE -> {
                    buttons.addView(actionButton("确认并加入待办") { confirm(item) }, weighted())
                    buttons.addView(actionButton("忽略") { decide(item, AgreementStatus.IGNORED) }, weighted())
                }
                AgreementStatus.TODO -> {
                    buttons.addView(actionButton("标记完成") { decide(item, AgreementStatus.DONE) }, weighted())
                    buttons.addView(actionButton("改提醒日期") { chooseDate(item) }, weighted())
                    holder.extra.removeAllViews()
                    holder.extra.addView(actionButton("添加到系统日历") { addToCalendar(item) }, weighted())
                }
                AgreementStatus.DONE -> {
                    buttons.addView(actionButton("恢复待办") { decide(item, AgreementStatus.TODO) }, weighted())
                    holder.extra.removeAllViews()
                }
                AgreementStatus.IGNORED -> {
                    buttons.addView(actionButton("确认并加入待办") { confirm(item) }, weighted())
                    holder.extra.removeAllViews()
                }
            }
            holder.extra.visibility = if (entry.status == AgreementStatus.TODO) View.VISIBLE else View.GONE
            holder.root.tag = holder
            return holder.root
        }

        private fun createRow(): Holder {
            val card = MaterialCardView(this@AgreementRadarActivity).apply {
                radius = dp(16).toFloat()
                cardElevation = dp(1).toFloat()
                setCardBackgroundColor(ContextCompat.getColor(this@AgreementRadarActivity, R.color.panel_surface))
                strokeWidth = dp(1)
                strokeColor = ContextCompat.getColor(this@AgreementRadarActivity, R.color.outline_subtle)
                isClickable = true
                isFocusable = true
            }
            val column = LinearLayout(this@AgreementRadarActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(14), dp(16), dp(12))
            }
            val heading = text(14f, R.color.text_secondary).also(column::addView)
            val summary = text(17f, R.color.text_primary).apply { setPadding(0, dp(7), 0, dp(4)) }.also(column::addView)
            val source = text(13f, R.color.text_secondary).apply { setPadding(0, dp(5), 0, dp(8)) }.also(column::addView)
            val buttons = LinearLayout(this@AgreementRadarActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }.also(column::addView)
            val extra = LinearLayout(this@AgreementRadarActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }.also(column::addView)
            card.addView(column, ViewGroup.LayoutParams(-1, -2))
            val holder = Holder(card, heading, summary, source, buttons, extra)
            card.setOnClickListener { (card.tag as? Holder)?.item?.let(::showEvidence) }
            card.tag = holder
            return holder
        }

        private fun actionButton(label: String, click: () -> Unit) = MaterialButton(this@AgreementRadarActivity).apply {
            text = label
            isAllCaps = false
            minHeight = dp(42)
            setPadding(dp(8), 0, dp(8), 0)
            setOnClickListener { click() }
        }

        private fun weighted() = LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(4); marginEnd = dp(4) }

        private fun text(size: Float, color: Int) = TextView(this@AgreementRadarActivity).apply {
            textSize = size
            setTextColor(ContextCompat.getColor(this@AgreementRadarActivity, color))
            setTextIsSelectable(true)
            setLineSpacing(dp(2).toFloat(), 1f)
        }

        private inner class Holder(val root: MaterialCardView, val heading: TextView, val summary: TextView,
            val source: TextView, val buttons: LinearLayout, val extra: LinearLayout) {
            var item: AgreementItem? = null
        }
    }
}
