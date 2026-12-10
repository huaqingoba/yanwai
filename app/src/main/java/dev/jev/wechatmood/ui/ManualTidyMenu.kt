package dev.jev.wechatmood.ui

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.ListPopupWindow
import android.widget.TextView
import android.widget.Toast
import androidx.core.widget.doAfterTextChanged
import dev.jev.wechatmood.hook.AppDialog
import dev.jev.wechatmood.memory.BatchCheckpoint
import dev.jev.wechatmood.memory.ContactSample
import dev.jev.wechatmood.memory.LearningTrack
import dev.jev.wechatmood.memory.ManualTidy
import dev.jev.wechatmood.memory.TidyChoices
import dev.jev.wechatmood.memory.TidyEstimate
import dev.jev.wechatmood.memory.TidyHistoryReader
import dev.jev.wechatmood.memory.TidyHistoryTransfer
import dev.jev.wechatmood.memory.TidySize
import dev.jev.wechatmood.memory.TidySizePage
import dev.jev.wechatmood.reply.parseMessageCount
import dev.jev.wechatmood.usage.ModelPrice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Both entry points use the same menu and the same queue/history selection protocol. */
internal class ManualTidyMenu(
    private val activity: Activity,
    private val scope: CoroutineScope,
    private val current: () -> Boolean,
    private val track: LearningTrack,
    private val dispatch: (Bundle, List<ContactSample>) -> Bundle?,
    private val read: suspend (Int, Set<Long>, Long) -> TidyHistoryReader.Result,
    private val historySizes: suspend (Set<Long>, Long) -> TidySizePage = { reserved, through ->
        val page = read(TidySize.PAGE, reserved, through)
        TidySizePage(page.rows.map { TidySize.of(it.sent, track) }, page.available)
    },
    private val verify: suspend () -> Boolean = { current() },
    private val onStarted: () -> Unit = {},
) {
    private data class Preview(val epoch: String, val reserved: Set<Long>, val price: ModelPrice?,
        val checkpoint: BatchCheckpoint?, val choices: TidyChoices, val all: TidyEstimate? = null, val remaining: TidyEstimate? = null)
    private var popup: ListPopupWindow? = null
    private var custom: AlertDialog? = null

    private suspend fun call(args: Bundle, rows: List<ContactSample> = emptyList()) = withContext(Dispatchers.IO) {
        dispatch(args, rows) ?: error("设置服务暂时不可用")
    }

    fun show(button: TextView, label: String) {
        var preview: Preview? = null
        val options = TidyOptions(activity)
        val menu = ListPopupWindow(activity, null, android.R.attr.popupMenuStyle).apply {
            anchorView = button
            isModal = true
            val density = activity.resources.displayMetrics.density
            width = minOf(button.rootView.width, (420 * density).toInt())
            setAdapter(options)
            setOnItemClickListener { _, _, position, _ ->
                val option = options.getItem(position)
                if (option.enabled && current()) {
                    dismiss()
                    option.select()
                }
            }
        }
        popup = menu
        fun select(limit: Int, full: TidyEstimate? = null, resume: Boolean = false) {
            if (!current()) return
            val snapshot = preview ?: return
            button.isEnabled = false
            scope.launch {
                try {
                    check(verify()) { "聊天账号已变化，请重新选择" }
                    val args = Bundle().apply {
                        putInt("limit", limit)
                        putBoolean("recent", limit > 0)
                        putBoolean("allHistory", full != null)
                        putString("menuEpoch", snapshot.epoch)
                        if (full != null) {
                            putInt("expectedCount", full.count)
                            putLongArray("previewReserved", snapshot.reserved.toLongArray())
                            putBoolean("resume", resume)
                            putLong("shownUpTo", snapshot.checkpoint?.lastBatchUpTo ?: 0)
                            putLong("shownAt", snapshot.checkpoint?.lastBatchAt ?: 0)
                        }
                    }
                    var result = if (full == null) call(args) else withContext(Dispatchers.IO) {
                        TidyHistoryTransfer.sendWindows(full.windows, args) { dispatch(it, emptyList()) }
                            ?: error("设置服务暂时不可用")
                    }
                    while (result.containsKey("historyEpoch")) {
                        val epoch = result.getString("historyEpoch")
                        val reserved = result.getLongArray("reserved")?.toSet().orEmpty()
                        val history = read(limit, reserved, Long.MAX_VALUE)
                        check(verify()) { "聊天账号已变化，请重新选择" }
                        args.putString("historyEpoch", epoch)
                        args.putBoolean("historyUnavailable", !history.available)
                        result = call(args, history.rows.take(limit))
                    }
                    if (!current()) return@launch
                    check(result.getBoolean("started")) { result.getString("reason").orEmpty().ifBlank { "整理失败" } }
                    val count = result.getInt("count")
                    toast(if (count == 0) "没有剩余消息，整理已完成" else "已开始整理${label}，本次整理 $count 条")
                    onStarted()
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { if (current()) toast(e.message ?: "整理失败，请重试") }
                finally { button.isEnabled = true }
            }
        }
        val ranges = (ManualTidy.OPTIONS + 0).associateWith { limit ->
            val title = if (limit == 0) "全部待整理" else "最近 $limit 条"
            options.add("$title · 正在估算…") { select(limit) }
        }
        val customItem = options.add("自定义…（1–${ManualTidy.MAX_MESSAGES}）") {
            preview?.let { p ->
                custom = messageCountDialog(activity, "自定义${label}整理条数", ManualTidy.MAX_MESSAGES, 100,
                    estimate = { p.choices.estimate(it).label(p.price) }) { select(it) }
            }
        }
        val all = options.add("全部聊天记录（正在统计…）") {
            val p = preview ?: return@add
            val full = p.all ?: return@add
            val checkpoint = p.checkpoint
            val rest = p.remaining
            if (checkpoint == null || rest == null) select(ManualTidy.ALL_HISTORY_LIMIT, full)
            else custom = AlertDialog.Builder(activity).setTitle("继续整理${label}？")
                .setMessage("上次整理到第 ${checkpoint.batches}/${checkpoint.totalBatches} 批（共 ${checkpoint.messages} 条已处理），" +
                    "从断点继续（剩余 ${rest.count} 条）？或从头重跑？\n\n继续 · ${rest.label(p.price)}\n从头开始 · ${full.label(p.price)}")
                .setPositiveButton("继续") { _, _ -> select(ManualTidy.ALL_HISTORY_LIMIT, rest, resume = true) }
                .setNegativeButton("从头开始") { _, _ -> select(ManualTidy.ALL_HISTORY_LIMIT, full) }.show()
        }
        val counting = scope.launch {
            try {
                val info = call(Bundle().apply { putBoolean("preview", true); putBoolean("estimate", true) })
                info.getString("activeFullRun")?.let { run ->
                    options.rows.clear()
                    options.add("取消本次全量整理（保留进度）") {
                        scope.launch {
                            try {
                                check(verify()) { "聊天账号已变化，请重新选择" }
                                val result = call(Bundle().apply {
                                    putString("cancelFullRun", run); putString("menuEpoch", info.getString("menuEpoch"))
                                })
                                if (current()) toast(if (result.getBoolean("cancelled")) "已取消，已完成批次的进度已保留"
                                    else result.getString("reason") ?: "整理已结束")
                            } catch (e: CancellationException) { throw e }
                            catch (e: Exception) { if (current()) toast(e.message ?: "取消失败") }
                        }
                    }.enabled = true
                    options.notifyDataSetChanged()
                    return@launch
                }
                val epoch = info.getString("historyEpoch") ?: error(info.getString("reason") ?: "无法读取队列")
                val reserved = info.getLongArray("reserved")?.toSet().orEmpty()
                if (!current()) return@launch
                val price = info.getString("price")?.let { ModelPrice.fromJson(JSONObject(it)) }
                val checkpoint = info.getString("checkpoint")?.let { BatchCheckpoint.read(JSONObject(it)) }
                val queued = TidySize.get(info).toMutableList()
                var count = queued.size
                while (count == TidySize.PAGE) {
                    val more = call(Bundle().apply {
                        putBoolean("preview", true); putBoolean("estimate", true)
                        putString("menuEpoch", epoch); putLong("until", queued.last().id - 1)
                    })
                    check(more.getLongArray("reserved")?.toSet() == reserved) { "待整理队列已变化，请重新选择" }
                    val page = TidySize.get(more)
                    queued += page
                    count = page.size
                }
                val history = mutableListOf<TidySize>()
                var through = Long.MAX_VALUE
                var page: TidySizePage
                do {
                    page = historySizes(reserved, through)
                    if (!current()) return@launch
                    history.addAll(page.rows)
                    if (preview == null) {
                        val choices = TidyChoices(queued, history, track)
                        preview = Preview(epoch, reserved, price, checkpoint, choices)
                        for ((limit, item) in ranges) {
                            val title = if (limit == 0) "全部待整理" else "最近 $limit 条"
                            item.title = "$title · ${choices.estimate(limit).label(price)}"
                            item.enabled = true
                        }
                        customItem.enabled = true
                        options.notifyDataSetChanged()
                    }
                    if (page.rows.isNotEmpty()) through = page.rows.minOf { it.id } - 1
                } while (page.available && page.rows.size == TidySize.PAGE && through > 0)
                check(page.available) { "历史暂不可用" }
                val fullPreview = withContext(Dispatchers.Default) {
                    val choices = TidyChoices(queued, history, track)
                    val full = choices.full()
                    val remaining = checkpoint?.let { choices.full(it.lastBatchUpTo) }
                    Preview(epoch, reserved, price, checkpoint, choices, full, remaining)
                }
                if (!current()) return@launch
                preview = fullPreview
                val estimate = requireNotNull(fullPreview.all)
                all.title = "全部聊天记录（${estimate.count} 条）· ${estimate.label(price)}"
                all.enabled = estimate.count > 0 || checkpoint != null
                options.notifyDataSetChanged()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                val reason = e.message ?: "读取失败"
                all.title = "全部聊天记录（$reason）"
                if (preview == null) ranges.values.forEach { it.title = it.title.replace("正在估算…", reason) }
                options.notifyDataSetChanged()
            }
        }
        menu.setOnDismissListener { counting.cancel(); popup = null }
        menu.show()
    }

    fun dismiss() { popup?.dismiss(); custom?.dismiss() }
    private fun toast(message: String) = Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
}

/** The anchored picker needs wrapping rows so a narrow screen still shows the quoted price. */
private class TidyOptions(private val activity: Activity) : BaseAdapter() {
    class Option(var title: String, val select: () -> Unit, var enabled: Boolean = false)
    val rows = mutableListOf<Option>()
    fun add(title: String, select: () -> Unit) = Option(title, select).also(rows::add)
    override fun getCount() = rows.size
    override fun getItem(position: Int) = rows[position]
    override fun getItemId(position: Int) = position.toLong()
    override fun areAllItemsEnabled() = false
    override fun isEnabled(position: Int) = rows[position].enabled
    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = convertView as? TextView ?: (activity.layoutInflater
            .inflate(android.R.layout.simple_list_item_1, parent, false) as TextView).apply {
            minHeight = layoutParams.height.coerceAtLeast(0)
            layoutParams.height = ViewGroup.LayoutParams.WRAP_CONTENT
            setSingleLine(false)
        }
        view.text = rows[position].title
        view.isEnabled = isEnabled(position)
        return view
    }
}

internal fun messageCountDialog(activity: Activity, title: String, maximum: Int, initial: Int,
    estimate: ((Int) -> String)? = null, select: (Int) -> Unit): AlertDialog {
    val style = AppDialog.forHost(activity)
    val builder = style?.builder() ?: AlertDialog.Builder(activity)
    val input = EditText(if (style == null) activity else builder.context).apply {
        style?.input(this)
        inputType = InputType.TYPE_CLASS_TEXT
        setRawInputType(InputType.TYPE_CLASS_NUMBER)
        setSingleLine(true)
        isSaveEnabled = false
        hint = "1～$maximum"
        contentDescription = "$title，1 到 $maximum"
        setText(initial.toString())
        selectAll()
    }
    val dialog = builder.setTitle(title).setView(input).apply {
        estimate?.let { setMessage(it(initial)) }
    }
        .setNegativeButton("取消", null).setPositiveButton("确定", null).show()
    if (estimate != null) input.doAfterTextChanged { text ->
        val count = text.toString().trim().toIntOrNull()?.takeIf { it in 1..maximum }
        dialog.setMessage(count?.let(estimate) ?: "输入 1～$maximum 条可查看预估")
    }
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        val count = try { parseMessageCount(input.text.toString(), maximum) }
            catch (e: IllegalArgumentException) { input.error = e.message; return@setOnClickListener }
        select(count)
        dialog.dismiss()
    }
    input.requestFocus()
    dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
    return dialog
}
