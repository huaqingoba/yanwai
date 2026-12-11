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
import dev.jev.wechatmood.memory.TidyWindow
import dev.jev.wechatmood.memory.TidyChoices
import dev.jev.wechatmood.memory.TidyEstimate
import dev.jev.wechatmood.memory.TidyHistoryReader
import dev.jev.wechatmood.memory.TidyHistoryTransfer
import dev.jev.wechatmood.memory.TidySize
import dev.jev.wechatmood.memory.TidySizePage
import dev.jev.wechatmood.reply.parseMessageCount
import dev.jev.wechatmood.reply.ChatHistoryUnavailable
import dev.jev.wechatmood.usage.ModelPrice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import org.json.JSONObject

/** Both entry points use the same menu and the same queue/history selection protocol. */
internal class ManualTidyMenu(
    private val activity: Activity,
    private val scope: CoroutineScope,
    private val current: () -> Boolean,
    private val track: LearningTrack,
    private val dispatch: (Bundle, List<ContactSample>) -> Bundle?,
    private val read: suspend (Int, Set<Long>, Long) -> TidyHistoryReader.Result,
    private val historySizes: suspend (Set<Long>, Long) -> TidySizePage,
    private val verify: suspend () -> Boolean = { current() },
    private val onStarted: () -> Unit = {},
    private val onStatus: ((Bundle) -> Unit)? = null,
) {
    private data class Preview(val epoch: String, val price: ModelPrice?,
        val checkpoint: BatchCheckpoint?, val seen: Set<Long>, val choices: TidyChoices,
        val chatCount: Long?,
        val all: TidyEstimate? = null, val remaining: TidyEstimate? = null)

    private var popup: PopupMenu? = null
    private var custom: AlertDialog? = null
    private var monitor: Job? = null
    private var starting: Job? = null
    private var latest = Bundle()

    private fun publish(status: Bundle) { latest = status; onStatus?.invoke(status) }

    /** Drawer pages keep their own monitor even while another page is visible. */
    fun observe(button: TextView, label: String) { watch(button, label, null, null, null) }

    fun retryUnfinished(button: TextView, label: String) = retry(button, label, latest.getString("menuEpoch"))

    fun cancelFullRun() {
        val run = latest.getString("activeFullRun") ?: return
        val epoch = latest.getString("menuEpoch")
        scope.launch {
            try {
                check(verify()) { "聊天账号已变化，请重新选择" }
                val result = call(Bundle().apply { putString("cancelFullRun", run); putString("menuEpoch", epoch) })
                if (current()) publish(result)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (current()) toast(e.message ?: "取消失败") }
        }
    }

    private suspend fun call(args: Bundle, rows: List<ContactSample> = emptyList()) = withContext(Dispatchers.IO) {
        dispatch(args, rows) ?: error("设置服务暂时不可用")
    }

    fun show(button: TextView, label: String) {
        val menu = PopupMenu(activity, button)
        popup = menu
        fun add(title: String, enabled: Boolean = true, order: Int = 1, action: () -> Unit): MenuItem =
            menu.menu.add(0, android.view.View.NO_ID, order, title).apply {
                isEnabled = enabled
                setOnMenuItemClickListener { if (current()) action(); true }
            }
        var reminderText = ""
        val reminder = add("", order = 0) { showNotice(label, reminderText) }.apply { isVisible = false }
        var historyReady = false
        var preview: Preview? = null
        fun select(limit: Int, full: TidyEstimate? = null, resume: Boolean = false) {
            val p = preview
            val planned = full ?: if (!historyReady || limit <= 0) null else p?.choices?.estimate(limit)?.takeIf {
                it.count > 0 && (limit > TidySize.PAGE || it.windows.size > 1)
            }
            val args = Bundle().apply {
                putInt("limit", limit)
                putBoolean("recent", limit != 0)
                p?.let { putString("menuEpoch", it.epoch) }
                if (planned != null && p != null) {
                    putBoolean("allHistory", full != null)
                    if (full != null) putLong("chatCount", requireNotNull(p.chatCount))
                    putInt("expectedCount", planned.count)
                    if (full == null) {
                        putLongArray("selectionIds", p.choices.recentIds(limit).sorted().toLongArray())
                        putLong("estimatedTokens", planned.tokens)
                    }
                    putBoolean("resume", resume)
                    putLong("shownUpTo", p.checkpoint?.lastBatchUpTo ?: 0)
                    putLong("shownAt", p.checkpoint?.lastBatchAt ?: 0)
                    if (resume) putString("checkpointSelection", TidyWindow.membership(p.seen)?.json()?.toString())
                    putInt("skipped", planned.skipped)
                }
            }
            start(button, label, args, planned)
        }
        val ranges = (ManualTidy.OPTIONS + 0).associateWith { limit ->
            add(tidyRangeTitle(limit, "估算中…"), enabled = limit == 0) { select(limit) }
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
            select(ManualTidy.ALL_HISTORY, full)
        }
        val counting = scope.launch {
            try {
                val info = call(Bundle().apply { putBoolean("preview", true); putBoolean("estimate", true) })
                if (!current()) return@launch
                info.getString("activeFullRun")?.let { run ->
                    menu.dismiss()
                    watch(button, label, info.getString("menuEpoch"), run, info.getString("status"))
                    return@launch
                }
                val epoch = info.getString("historyEpoch") ?: error(info.getString("reason") ?: "无法读取队列")
                if (info.getBoolean("canRetry")) add("$RETRY · ${info.getString("status")}") { retry(button, label, epoch) }
                val notice = info.getString("notice").orEmpty()
                if (notice.isNotEmpty()) add("查看上次整理提示") { showNotice(label, notice) }
                val reserved = info.getLongArray("reserved")?.toSet().orEmpty()
                val price = info.getString("price")?.let { ModelPrice.fromJson(JSONObject(it)) }
                val checkpoint = info.getString("checkpoint")?.let { BatchCheckpoint.read(JSONObject(it)) }
                val seen = mutableSetOf<Long>()
                var ids = info.getLongArray("checkpointSeen")
                while (ids != null) {
                    seen.addAll(ids.toList())
                    if (ids.size < TidySize.PAGE) break
                    val more = call(Bundle().apply {
                        putBoolean("preview", true); putBoolean("estimate", true); putString("menuEpoch", epoch)
                        putLong("seenBefore", ids.last() - 1)
                    })
                    check(more.getString("checkpoint") == info.getString("checkpoint")) { "整理断点已变化，请重新选择" }
                    ids = requireNotNull(more.getLongArray("checkpointSeen"))
                }
                val organized = info.getInt("processedCount")
                val lowerBound = info.getBoolean("processedLowerBound")
                var chatCount: Long? = null
                var historyFailure: String? = null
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
                val choices = TidyChoices.load(queued, track, reserved, readPage = { through ->
                    if (!current()) throw CancellationException()
                    val sizes = try { historySizes(emptySet(), through) }
                        catch (e: CancellationException) { throw e }
                        catch (e: Exception) { TidySizePage(emptyList(), false, failure = ChatHistoryUnavailable.readFailure(e).message) }
                    sizes.also {
                        if (through == Long.MAX_VALUE) chatCount = it.chatCount
                        if (!it.available) historyFailure = it.failure ?: "微信聊天数据库暂不可读"
                    }
                }) { choices, hasHistory ->
                    if (current()) {
                        historyReady = hasHistory
                        preview = Preview(epoch, price, checkpoint, seen, choices, chatCount)
                        for ((limit, item) in ranges) {
                            if (limit == 0 || hasHistory || historyFailure != null) {
                                item.title = tidyRangeTitle(limit, choices.estimate(limit).label(price, costFirst = true))
                                item.isEnabled = true
                            }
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
                customItem.title = "$customTitle · ${choices.estimate(100).label(price, costFirst = true)}"
                customItem.isEnabled = true
                if (!historyReady) {
                    all.title = "全部聊天记录 · ${historyFailure ?: "微信聊天数据库暂不可读"}"
                    return@launch
                }
                all.title = tidyAllTitle(requireNotNull(chatCount) { "聊天总数暂不可用" }, organized, lowerBound, estimate) +
                    " · " + estimate.label(price, costFirst = true)
                if (organized > 0 || lowerBound) {
                    reminderText = tidyRerunNotice(organized, lowerBound, estimate.windows.size)
                    reminder.title = reminderText
                    reminder.contentDescription = reminderText
                    reminder.isVisible = true
                }
                all.isEnabled = estimate.count > 0
                fullPreview.remaining?.let { remaining ->
                    add("继续上次整理（剩余 ${remaining.count} 条） · ${remaining.label(price)}") {
                        select(ManualTidy.ALL_HISTORY, remaining, resume = true)
                    }
                }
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

    private suspend fun confirm(title: String, message: String): Boolean = suspendCancellableCoroutine { answer ->
        val dialog = AppDialog.builder(activity).setTitle(title).setMessage(message)
            .setPositiveButton("继续") { _, _ -> if (answer.isActive) answer.resume(true) }
            .setNegativeButton("取消", null).create()
        dialog.setOnDismissListener { if (answer.isActive) answer.resume(false) }
        answer.invokeOnCancellation { activity.runOnUiThread { dialog.dismiss() } }
        custom = dialog
        dialog.show()
    }

    private fun start(button: TextView, label: String, args: Bundle, plan: TidyEstimate? = null) {
        if (!current()) return
        button.isEnabled = false
        if (onStatus != null) publish(Bundle().apply { putString("status", "正在准备整理…"); putBoolean("busy", true) })
        starting = scope.launch {
            try {
                var rows = emptyList<ContactSample>()
                var result: Bundle
                while (true) {
                    check(verify()) { "聊天账号已变化，请重新选择" }
                    result = if (plan == null) call(args, rows) else withContext(Dispatchers.IO) {
                        TidyHistoryTransfer.sendWindows(plan.windows, args) { dispatch(it, emptyList()) }
                            ?: error("设置服务暂时不可用")
                    }
                    if (result.getBoolean("confirmFull")) {
                        val full = requireNotNull(plan)
                        val resume = args.getBoolean("resume")
                        val total = if (resume) full.count.toLong() else args.getLong("chatCount")
                        val count = result.getInt("processedCount")
                        val lowerBound = result.getBoolean("processedLowerBound")
                        val message = buildString {
                            if (!resume && (count > 0 || lowerBound)) appendLine(tidyRerunNotice(count, lowerBound, full.windows.size))
                            append(requireNotNull(tidyBatchConfirmation(total, full)))
                        }
                        if (!current() || !confirm("整理${label}？", message)) return@launch
                        args.putBoolean("confirmedFull", true)
                        args.putString("menuEpoch", result.getString("menuEpoch"))
                        continue
                    }
                    if (result.containsKey("repeatSelection")) {
                        val message = tidyRepeatConfirmation(result.getInt("calls"), result.getLong("tokens"), label)
                        if (!current() || !confirm("重复整理${label}？", message)) return@launch
                        args.putLong("confirmedSelection", result.getLong("repeatSelection"))
                        args.putString("menuEpoch", result.getString("menuEpoch"))
                        continue
                    }
                    if (!result.containsKey("historyEpoch")) break
                    args.putString("historyEpoch", result.getString("historyEpoch"))
                    val reserved = result.getLongArray("reserved")?.toSet().orEmpty()
                    val refresh = result.getLongArray("refreshIds")
                    rows = if (refresh != null) {
                        refresh.toList().mapNotNull { id -> read(1, reserved, id).rows.find { it.sent.id == id && it.sent.complete } }
                    } else {
                        val limit = args.getInt("limit")
                        val history = read(limit, reserved, Long.MAX_VALUE)
                        args.putBoolean("historyUnavailable", !history.available)
                        args.putString("historyFailure", history.failure)
                        history.rows
                    }
                }
                if (!current()) return@launch
                check(result.getBoolean("started")) { result.getString("reason").orEmpty().ifBlank { "整理失败" } }
                val count = result.getInt("count")
                if (count == 0) showNotice(label, result.getString("notice").orEmpty().ifBlank { "没有剩余消息，整理已完成" })
                else {
                    toast("已开始整理${label}，本次整理 $count 条")
                    watch(button, label, args.getString("menuEpoch"), result.getString("activeFullRun"), result.getString("status"))
                }
                onStarted()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (current()) {
                toast(e.message ?: "整理失败，请重试")
                if (onStatus != null) publish(Bundle().apply { putString("status", e.message ?: "整理失败，请重试") })
            } }
            finally { button.isEnabled = true }
        }
    }

    private fun watch(button: TextView, label: String, epoch: String?, run: String?, initial: String?) {
        monitor?.cancel()
        if (onStatus != null && initial != null) publish(Bundle().apply {
            putString("status", initial); putBoolean("busy", true)
            putString("menuEpoch", epoch); putString("activeFullRun", run)
        })
        val progress = run?.takeIf { onStatus == null }?.let {
            AppDialog.builder(activity).setTitle("${label}整理中").setMessage(initial)
                .setNeutralButton("后台继续", null)
                .setNegativeButton("取消整理") { _, _ ->
                    scope.launch {
                        try {
                            check(verify()) { "聊天账号已变化，请重新选择" }
                            val reply = call(Bundle().apply { putString("cancelFullRun", run); putString("menuEpoch", epoch) })
                            if (current() && !reply.getBoolean("cancelled")) toast(reply.getString("reason") ?: "整理已结束")
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { if (current()) toast(e.message ?: "取消失败") }
                    }
                }.show().also { custom = it }
        }
        monitor = scope.launch {
            try {
                while (current()) {
                    delay(1000)
                    val state = try {
                        call(Bundle().apply {
                            putBoolean("statusOnly", true)
                            if (onStatus == null) {
                                epoch?.let { putString("menuEpoch", it) }
                                run?.let { putString("watchRun", it) }
                            } else putBoolean("preview", true)
                        })
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        if (onStatus == null) throw e
                        if (current()) publish(Bundle(latest).apply { putString("status", "暂时读不到整理进度，正在重试…") })
                        continue
                    }
                    if (!current()) return@launch
                    if (onStatus != null) {
                        publish(state)
                        continue
                    }
                    if (!state.containsKey("busy")) return@launch
                    if (state.getBoolean("busy")) {
                        progress?.setMessage(state.getString("status"))
                        continue
                    }
                    if (state.getBoolean("canRetry")) {
                        custom = AppDialog.builder(activity).setTitle("${label}整理未完成").setMessage(state.getString("status"))
                            .setPositiveButton(RETRY) { _, _ -> retry(button, label, state.getString("menuEpoch")) }
                            .setNegativeButton("关闭", null).show()
                    } else {
                        val message = listOf(state.getString("status"), state.getString("notice")).filterNotNull()
                            .filter(String::isNotBlank).distinct().joinToString("\n")
                        if (message.isNotEmpty()) showNotice(label, message)
                    }
                    return@launch
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (current()) toast(e.message ?: "暂时读不到整理进度") }
            finally { progress?.dismiss() }
        }
    }

    private fun showNotice(label: String, message: String) {
        if (onStatus != null) {
            publish(Bundle().apply { putString("status", message) })
            return
        }
        custom = AppDialog.builder(activity).setTitle("${label}整理提示").setMessage(message).setPositiveButton("确定", null).show()
    }

    fun dismiss() { starting?.cancel(); monitor?.cancel(); popup?.dismiss(); custom?.dismiss() }
    private fun toast(message: String) = Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()

    private companion object { const val RETRY = "重试未完成部分" }
}

internal fun tidyRangeTitle(limit: Int, estimate: String): String =
    (if (limit == 0) "全部待整理" else "最近 $limit 条") + " · " + estimate

internal fun tidyAllTitle(total: Long, organized: Int, lowerBound: Boolean, estimate: TidyEstimate): String = buildString {
    append("全部聊天记录（$total 条")
    if (organized > 0) append(" · 已整理 ${if (lowerBound) "至少 " else ""}$organized 条")
    else if (lowerBound) append(" · 已整理条数未知")
    append("）")
    if (total != estimate.count.toLong()) append(" · 可整理 ${estimate.count} 条")
    if (estimate.windows.size > 1) append(" · 分批处理")
}

internal fun tidyRerunNotice(count: Int, lowerBound: Boolean, calls: Int): String {
    val previous = if (lowerBound && count == 0) "已整理过（旧版条数未知）"
        else "已整理过 ${if (lowerBound) "至少 " else ""}$count 条"
    return "$previous，全部重跑会再调用 $calls 次模型；只想更新最近内容建议选『最近 100 / 300 条』"
}

internal fun tidyBatchConfirmation(total: Long, estimate: TidyEstimate): String? {
    val batches = estimate.windows.size
    if (batches <= 1) return null
    val minutes = (batches * 18L / 60).coerceAtLeast(1)
    val upper = ((batches * 30L + 59) / 60).coerceAtLeast(minutes)
    val duration = if (minutes == upper) "$minutes 分钟" else "$minutes–$upper 分钟"
    val available = if (total == estimate.count.toLong()) "" else "，其中 ${estimate.count} 条可整理"
    return "共 $total 条$available，将分 $batches 批整理，预计 $duration、调用 $batches 次模型，确定继续？"
}

internal fun tidyRepeatConfirmation(calls: Int, tokens: Long, label: String): String {
    val frequency = if (calls == 1) "一次" else " $calls 次"
    return "这批已整理过，重跑不会改动$label，仍会调用${frequency}模型（约 $tokens token）。确定继续？"
}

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
        hint = "1–$maximum"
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
        dialog.setMessage(count?.let(estimate) ?: "输入 1–$maximum 条可查看预估")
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
