package dev.jev.wechatmood.ui

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.text.InputType
import android.view.MenuItem
import android.view.WindowManager
import android.widget.EditText
import android.widget.PopupMenu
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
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
        val checkpoint: BatchCheckpoint?, val seen: Set<Long>, val choices: TidyChoices,
        val all: TidyEstimate? = null, val remaining: TidyEstimate? = null)

    private var popup: PopupMenu? = null
    private var custom: AlertDialog? = null
    private var monitor: Job? = null
    private var starting: Job? = null

    private suspend fun call(args: Bundle, rows: List<ContactSample> = emptyList()) = withContext(Dispatchers.IO) {
        dispatch(args, rows) ?: error("设置服务暂时不可用")
    }

    fun show(button: TextView, label: String) {
        val menu = PopupMenu(activity, button)
        popup = menu
        fun add(title: String, enabled: Boolean = true, action: () -> Unit): MenuItem =
            menu.menu.add(title).apply {
                isEnabled = enabled
                setOnMenuItemClickListener { if (current()) action(); true }
            }
        var preview: Preview? = null
        fun select(limit: Int, full: TidyEstimate? = null, resume: Boolean = false, queueOnly: Boolean = false) {
            val p = preview
            val args = Bundle().apply {
                putInt("limit", limit)
                putBoolean("recent", limit > 0 && !queueOnly)
                p?.let { putString("menuEpoch", it.epoch) }
                if (full != null && p != null) {
                    putBoolean("allHistory", true)
                    putInt("expectedCount", full.count)
                    putLongArray("previewReserved", p.reserved.toLongArray())
                    putBoolean("resume", resume)
                    putLong("shownUpTo", p.checkpoint?.lastBatchUpTo ?: 0)
                    putLong("shownAt", p.checkpoint?.lastBatchAt ?: 0)
                    if (resume) putLongArray("shownSeen", p.seen.toLongArray())
                    putInt("skipped", full.skipped)
                }
            }
            start(button, label, args, full)
        }
        val ranges = (ManualTidy.OPTIONS + 0).associateWith { limit ->
            val local = ManualTidy.queueOnly(limit)
            add(tidyRangeTitle(limit, "估算中…"), enabled = local) { select(limit, queueOnly = local) }
        }
        val customTitle = "自定义…（1–${ManualTidy.MAX_MESSAGES}）"
        val customItem = add("$customTitle · 估算中…", enabled = false) {
            preview?.let { p ->
                custom = messageCountDialog(activity, "自定义${label}整理条数", ManualTidy.MAX_MESSAGES, 100,
                    estimate = { p.choices.estimate(it).label(p.price) }) { select(it) }
            }
        }
        val all = add("全部聊天记录 · 估算中…", enabled = false) {
            val p = preview ?: return@add
            val full = p.all ?: return@add
            val checkpoint = p.checkpoint
            val rest = p.remaining
            if (checkpoint == null || rest == null) select(ManualTidy.ALL_HISTORY_LIMIT, full)
            else custom = AppDialog.builder(activity).setTitle("继续整理${label}？")
                .setMessage("上次整理到第 ${checkpoint.batches}/${checkpoint.totalBatches} 批（共 ${checkpoint.messages} 条已处理），" +
                    "从断点继续（剩余 ${rest.count} 条）？或从头重跑？\n\n继续 · ${rest.label(p.price)}\n从头开始 · ${full.label(p.price)}")
                .setPositiveButton("继续") { _, _ -> select(ManualTidy.ALL_HISTORY_LIMIT, rest, resume = true) }
                .setNegativeButton("从头开始") { _, _ -> select(ManualTidy.ALL_HISTORY_LIMIT, full) }.show()
        }
        val counting = scope.launch {
            try {
                val info = call(Bundle().apply { putBoolean("preview", true); putBoolean("estimate", true) })
                if (!current()) return@launch
                info.getString("activeFullRun")?.let { run ->
                    menu.menu.clear()
                    add("取消本次全量整理（保留进度）") {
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
                    }
                    return@launch
                }
                val epoch = info.getString("historyEpoch") ?: error(info.getString("reason") ?: "无法读取队列")
                if (info.getBoolean("canRetry")) add("$RETRY · ${info.getString("status")}") { retry(button, label, epoch) }
                val notice = info.getString("notice").orEmpty()
                if (notice.isNotEmpty()) add("查看上次整理提示") { showNotice(label, notice) }
                val reserved = info.getLongArray("reserved")?.toSet().orEmpty()
                val price = info.getString("price")?.let { ModelPrice.fromJson(JSONObject(it)) }
                val checkpoint = info.getString("checkpoint")?.let { BatchCheckpoint.read(JSONObject(it)) }
                val seen = info.getLongArray("checkpointSeen")?.toSet().orEmpty()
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
                val choices = TidyChoices.load(queued, track, readPage = { through ->
                    if (!current()) throw CancellationException()
                    historySizes(reserved, through)
                }) { choices, hasHistory ->
                    if (current()) {
                        preview = Preview(epoch, reserved, price, checkpoint, seen, choices)
                        for ((limit, item) in ranges) {
                            val local = ManualTidy.queueOnly(limit)
                            if (local || hasHistory || queued.size >= limit) {
                                item.title = tidyRangeTitle(limit, choices.estimate(limit, local).label(price, costFirst = true))
                                item.isEnabled = true
                            }
                        }
                        if (hasHistory) {
                            customItem.title = "$customTitle · ${choices.estimate(100).label(price, costFirst = true)}"
                            customItem.isEnabled = true
                        }
                    }
                }
                if (!current()) return@launch
                val p = requireNotNull(preview)
                val fullPreview = withContext(Dispatchers.Default) {
                    p.copy(choices = choices, all = choices.full(), remaining = checkpoint?.let { choices.full(seen) })
                }
                if (!current()) return@launch
                preview = fullPreview
                val estimate = requireNotNull(fullPreview.all)
                all.title = "全部聊天记录 · ${estimate.label(price, costFirst = true)}（${estimate.count} 条）"
                all.isEnabled = estimate.count > 0 || checkpoint != null
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (!current()) return@launch
                all.title = "全部聊天记录 · 无法估算（${e.message ?: "读取失败"}）"
                for ((limit, item) in ranges) {
                    if (item.title?.endsWith("估算中…") == true) item.title = tidyRangeTitle(limit, "无法估算")
                }
                if (!customItem.isEnabled) customItem.title = "$customTitle · 无法估算"
            }
        }
        menu.setOnDismissListener { counting.cancel(); popup = null }
        menu.show()
    }

    private fun retry(button: TextView, label: String, epoch: String?) = start(button, label, Bundle().apply {
        putBoolean("retryUnfinished", true)
        epoch?.let { putString("menuEpoch", it) }
    })

    private fun start(button: TextView, label: String, args: Bundle, full: TidyEstimate? = null) {
        if (!current()) return
        button.isEnabled = false
        starting = scope.launch {
            try {
                check(verify()) { "聊天账号已变化，请重新选择" }
                var result = if (full == null) call(args) else withContext(Dispatchers.IO) {
                    TidyHistoryTransfer.sendWindows(full.windows, args) { dispatch(it, emptyList()) }
                        ?: error("设置服务暂时不可用")
                }
                while (result.containsKey("historyEpoch")) {
                    args.putString("historyEpoch", result.getString("historyEpoch"))
                    val reserved = result.getLongArray("reserved")?.toSet().orEmpty()
                    val refresh = result.getLongArray("refreshIds")
                    val rows = if (refresh != null) {
                        refresh.toList().mapNotNull { id -> read(1, reserved, id).rows.find { it.sent.id == id && it.sent.complete } }
                    } else {
                        val limit = args.getInt("limit")
                        val history = read(limit, reserved, Long.MAX_VALUE)
                        args.putBoolean("historyUnavailable", !history.available)
                        history.rows.take(limit)
                    }
                    check(verify()) { "聊天账号已变化，请重新选择" }
                    result = call(args, rows)
                }
                if (!current()) return@launch
                check(result.getBoolean("started")) { result.getString("reason").orEmpty().ifBlank { "整理失败" } }
                val count = result.getInt("count")
                if (count == 0) showNotice(label, result.getString("notice").orEmpty().ifBlank { "没有剩余消息，整理已完成" })
                else {
                    toast("已开始整理${label}，本次整理 $count 条")
                    watch(button, label, args.getString("menuEpoch"))
                }
                onStarted()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (current()) toast(e.message ?: "整理失败，请重试") }
            finally { button.isEnabled = true }
        }
    }

    private fun watch(button: TextView, label: String, epoch: String?) {
        monitor?.cancel()
        monitor = scope.launch {
            while (current()) {
                delay(1500)
                val state = try { call(Bundle().apply {
                    putBoolean("statusOnly", true)
                    epoch?.let { putString("menuEpoch", it) }
                }) } catch (e: CancellationException) { throw e } catch (_: Exception) { return@launch }
                if (!current() || !state.containsKey("busy")) return@launch
                if (state.getBoolean("busy")) continue
                if (state.getBoolean("canRetry")) {
                    custom = AppDialog.builder(activity).setTitle("${label}整理未完成").setMessage(state.getString("status"))
                        .setPositiveButton(RETRY) { _, _ -> retry(button, label, state.getString("menuEpoch")) }
                        .setNegativeButton("关闭", null).show()
                } else {
                    val message = state.getString("status").orEmpty().ifBlank { state.getString("notice").orEmpty() }
                    if (message.isNotEmpty()) showNotice(label, message)
                }
                return@launch
            }
        }
    }

    private fun showNotice(label: String, message: String) {
        custom = AppDialog.builder(activity).setTitle("${label}整理提示").setMessage(message).setPositiveButton("确定", null).show()
    }

    fun dismiss() { starting?.cancel(); monitor?.cancel(); popup?.dismiss(); custom?.dismiss() }
    private fun toast(message: String) = Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()

    private companion object { const val RETRY = "重试未完成部分" }
}

internal fun tidyRangeTitle(limit: Int, estimate: String): String =
    (if (limit == 0) "全部待整理" else "最近 $limit 条") + " · " + estimate

internal fun messageCountDialog(activity: Activity, title: String, maximum: Int, initial: Int,
    estimate: ((Int) -> String)? = null, select: (Int) -> Unit): AlertDialog {
    val style = AppDialog.forHost(activity)
    val builder = style?.builder() ?: AppDialog.builder(activity)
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
