package dev.jev.wechatmood.report

import android.app.Activity
import android.app.AlertDialog
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import dev.jev.wechatmood.hook.AppDialog
import dev.jev.wechatmood.hook.MessageSniffer
import dev.jev.wechatmood.hook.ReplyDatabaseHistory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId

/** Contact and period are chosen before a local-only annual report is read or saved. */
internal class WrappedEntryDialog(private val activity: Activity, private val currentTalker: String,
    parent: CoroutineScope) {
    private val scope = CoroutineScope(parent.coroutineContext + Job(parent.coroutineContext[Job]))
    private val accountEpoch = ReplyDatabaseHistory.pendingAccountScope()
    private val style = AppDialog(activity)
    private val context = style.builder().context
    private val search = style.input(EditText(context)).apply {
        hint = "搜索联系人或群聊"
        setSingleLine()
        contentDescription = "搜索年度 Wrapped 联系人"
    }
    private val status = TextView(context).also { style.bodyText(it, secondary = true) }
    private val periods = RadioGroup(context).also(style::spaceItems)
    private val includeOriginal = CheckBox(context).apply {
        text = "在卡片中包含相关原文片段"
        textSize = 13f
        setTextColor(style.theme.ink)
        buttonTintList = android.content.res.ColorStateList.valueOf(style.theme.accent)
    }
    private val visibleContacts = mutableListOf<WrappedContact>()
    private val periodById = mutableMapOf<Int, WrappedTimeRange>()
    private var allContacts = emptyList<WrappedContact>()
    private var anchor: dev.jev.wechatmood.reply.ReplyContext? = null
    private var account: String? = null
    private var selected: WrappedContact? = null
    private var bounds: WrappedHistoryBounds? = null
    private var range: WrappedTimeRange? = null
    private var generating = false
    private lateinit var list: ListView
    private lateinit var dialog: AlertDialog
    private lateinit var adapter: ContactAdapter

    fun show(): AlertDialog {
        val hint = TextView(context).apply {
            text = "只统计本机微信数据库当前保留、可核对的记录；不保证覆盖完整历史。原文默认关闭，生成结果只保存在本地。"
            style.bodyText(this, secondary = true)
        }
        list = ListView(context).apply {
            dividerHeight = style.theme.dp(4)
            isNestedScrollingEnabled = true
        }
        adapter = ContactAdapter()
        list.adapter = adapter
        list.setOnItemClickListener { _, _, position, _ -> choose(visibleContacts[position]) }
        val form = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(hint)
            addView(search, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.itemGap })
            addView(list, LinearLayout.LayoutParams(-1, style.theme.dp(208)).apply { topMargin = style.theme.dp(6) })
            addView(status, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.itemGap })
            addView(periods, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.itemGap })
            addView(includeOriginal, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.itemGap })
        }
        status.text = "正在读取当前微信账号的联系人…"
        dialog = style.builder().setTitle("年度 Wrapped · 选择联系人")
            .setView(ScrollView(context).apply { addView(form) })
            .setNegativeButton("取消", null).setPositiveButton("生成 Wrapped", null).create()
        dialog.setOnDismissListener { scope.cancel(); anchor = null }
        dialog.show()
        dialog.window?.clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { generate() }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = filterContacts()
            override fun afterTextChanged(s: Editable?) = Unit
        })
        periods.setOnCheckedChangeListener { _, id ->
            range = periodById[id]
            updateControls()
        }
        updateControls()
        loadContacts()
        return dialog
    }

    private fun loadContacts() {
        scope.launch {
            try {
                if (!stillOpen()) return@launch
                val page = MessageSniffer.reportAnchor(currentTalker)
                val source = withContext(Dispatchers.IO) { ReplyDatabaseHistory.wrappedContacts(page) }
                if (!stillOpen()) return@launch
                anchor = page
                account = source.account
                allContacts = source.contacts
                filterContacts()
                status.text = if (allContacts.isEmpty()) "当前账号没有可选择的联系人。"
                    else "当前账号有 ${allContacts.size} 个联系人或群聊；选择一项后再选择统计范围。"
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (stillOpen()) status.text = e.message ?: "无法读取联系人，请回到聊天后重试。"
            }
        }
    }

    private fun filterContacts() {
        val query = search.text?.toString()?.trim().orEmpty()
        visibleContacts.clear()
        visibleContacts += allContacts.asSequence().filter {
            query.isBlank() || it.label.contains(query, ignoreCase = true) || it.talker.contains(query, ignoreCase = true)
        }.toList()
        adapter.notifyDataSetChanged()
    }

    private fun choose(contact: WrappedContact) {
        if (generating || selected == contact) return
        selected = contact
        bounds = null
        range = null
        periods.removeAllViews()
        periodById.clear()
        status.text = "正在读取 ${contact.label} 的历史范围…"
        updateControls()
        scope.launch {
            try {
                val page = anchor ?: return@launch
                val verified = requireNotNull(account)
                val loaded = withContext(Dispatchers.IO) { ReplyDatabaseHistory.wrappedBounds(page, verified, contact.talker) }
                if (!stillOpen() || selected != contact) return@launch
                bounds = loaded
                if (loaded.total == 0) {
                    status.text = "${contact.label} 没有可读取的聊天记录。"
                    return@launch
                }
                val zone = ZoneId.systemDefault()
                addPeriod(WrappedTimeRange(null, zone), "全部保留历史 · ${loaded.total} 条")
                loaded.yearCounts.toSortedMap(compareByDescending { it }).forEach { (year, count) ->
                    if (count > 0) addPeriod(WrappedTimeRange(year, zone), "$year 年 · $count 条")
                }
                val latestYear = loaded.yearCounts.filterValues { it > 0 }.keys.maxOrNull()
                val default = periodById.entries.firstOrNull { it.value.year == latestYear }
                    ?: periodById.entries.firstOrNull()
                default?.let { periods.check(it.key) }
                val first = loaded.firstAt?.let { Instant.ofEpochMilli(it).atZone(zone).year }
                val last = loaded.lastAt?.let { Instant.ofEpochMilli(it).atZone(zone).year }
                status.text = if (first != null && last != null)
                    "数据库记录覆盖 $first–$last 年；只有当前仍保留的消息会进入统计。"
                else "没有有效时间戳；只能选择全部保留历史。"
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (stillOpen() && selected == contact) status.text = e.message ?: "无法读取该联系人的历史范围。"
            } finally { updateControls() }
        }
    }

    private fun addPeriod(value: WrappedTimeRange, label: String) {
        val id = View.generateViewId()
        periodById[id] = value
        periods.addView(style.radio(RadioButton(context)).apply { this.id = id; text = label })
    }

    private fun generate() {
        val contact = selected ?: return
        val pickedRange = range ?: return
        if (generating || !stillOpen()) return
        val verified = account ?: return
        generating = true
        status.text = "正在完整扫描 ${contact.label} 的 ${pickedRange.label} 聊天记录…"
        updateControls()
        scope.launch {
            try {
                val page = MessageSniffer.reportAnchor(currentTalker)
                val pending = WrappedGeneration.create(activity.applicationContext, page, verified, contact.talker,
                    pickedRange, includeOriginal.isChecked)
                if (!stillOpen()) return@launch
                dialog.dismiss()
                ReportBridge.open(activity, pending)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (stillOpen()) status.text = e.message ?: "年度 Wrapped 生成失败，请重试。"
            } finally {
                generating = false
                updateControls()
            }
        }
    }

    private fun stillOpen(): Boolean {
        if (dialog.isShowing && !activity.isFinishing && !activity.isDestroyed &&
            accountEpoch == ReplyDatabaseHistory.pendingAccountScope() &&
            runCatching { MessageSniffer.currentReplyTalker() }.getOrNull() == currentTalker) return true
        dialog.dismiss()
        return false
    }

    private fun updateControls() {
        if (!::dialog.isInitialized || !dialog.isShowing) return
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = selected != null && range != null && !generating
        includeOriginal.isEnabled = !generating
        search.isEnabled = !generating
        list.isEnabled = !generating
        periods.isEnabled = !generating
        for (index in 0 until periods.childCount) periods.getChildAt(index).isEnabled = !generating
    }

    private inner class ContactAdapter : BaseAdapter() {
        override fun getCount() = visibleContacts.size
        override fun getItem(position: Int) = visibleContacts[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View {
            val row = convertView as? TextView ?: style.theme.label("", 13f)
            val contact = getItem(position)
            row.text = "${contact.label}\n${contact.talker}"
            row.setPadding(style.theme.dp(10), style.theme.dp(8), style.theme.dp(10), style.theme.dp(8))
            row.isSelected = selected == contact
            return row
        }
    }

}
