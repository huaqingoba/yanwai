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
import dev.jev.wechatmood.hook.ReplyTheme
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
import dev.jev.wechatmood.memory.TidyProgress
import dev.jev.wechatmood.memory.TidyResultPreview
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
    private val queryProgress: (() -> Bundle?)? = null,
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
    private val state = ManualTidyState()
    private var anchor: TextView? = null
    private var anchorLabel = ""
    private var idleText: CharSequence = "整理 ▾"
    private var failedStart: (() -> Unit)? = null
    private var startFailure: Bundle? = null
    private var lastServerRun: String? = null
    private var cancellation: Job? = null
    private var shownResult: String? = null
    private var reviewing: Job? = null

    private fun publish(status: Bundle) {
        latest = status
        anchor?.apply {
            text = if (state.busy) state.buttonText else idleText
            // Starting another selection is disabled. A running task's only action is cancellation.
            isEnabled = state.canStart || state.canCancel
            alpha = if (state.busy) 0.65f else 1f
            contentDescription = if (state.canCancel) "${status.getString("status")}，点按或长按取消整理"
                else if (state.busy) "正在准备${anchorLabel}整理" else "整理${anchorLabel}，选择对话条数"
        }
        onStatus?.invoke(status)
    }

    private fun bind(button: TextView, label: String) {
        if (anchor !== button) idleText = button.text
        anchor = button; anchorLabel = label
        button.setOnClickListener { if (state.canCancel) cancelFullRun() else if (state.canStart) show(button, label) }
        button.setOnLongClickListener { if (state.canCancel) { cancelFullRun(); true } else false }
    }

    private fun progress(status: Bundle) = status.getString("tidyProgress")?.let { TidyProgress.read(JSONObject(it)) }

    private fun feedback(progress: TidyProgress?) {
        if (progress != null && TidyFeedback.take(progress)) toast(progress.message(track))
    }

    private suspend fun reviewResult(status: Bundle, force: Boolean = false): Boolean {
        val raw = status.getString("resultPreview") ?: return false
        val preview = TidyResultPreview.read(JSONObject(raw))
        if (!force && shownResult == preview.id) return true
        shownResult = preview.id
        custom?.dismiss()
        val decision = tidyPreviewDialog(activity, preview) { custom = it } ?: return true
        check(verify()) { "聊天账号已变化，请重新打开预览" }
        val result = call(Bundle().apply {
            putString(if (decision.write) "confirmPreview" else "discardPreview", preview.id)
            putString("menuEpoch", status.getString("menuEpoch"))
            putStringArrayList("acceptedPending", ArrayList(decision.acceptedPending))
        })
        check(result.getBoolean("previewResolved")) { result.getString("reason") ?: "预览处理失败，请重试" }
        state.prepared(progress(result))
        publish(result)
        toast(result.getString("status").orEmpty())
        onStarted()
        return true
    }

    /** Drawer pages keep their own monitor even while another page is visible. */
    fun observe(button: TextView, label: String) { watch(button, label, null, null, null) }

    fun retryUnfinished(button: TextView, label: String) {
        if (!state.canStart) return
        failedStart?.invoke() ?: retry(button, label, latest.getString("menuEpoch"))
    }

    fun cancelFullRun() {
        val run = state.progress?.takeIf { state.canCancel }?.runId ?: return
        val epoch = latest.getString("menuEpoch")
        if (!current() || cancellation?.isActive == true || custom?.isShowing == true) return
        custom = AppDialog.builder(activity).setTitle("取消整理？")
            .setMessage("已完成批次会保留，当前未完成批次将停止。")
            .setNegativeButton("继续整理", null).setPositiveButton("取消整理") { _, _ ->
                cancellation = scope.launch {
                    try {
                        check(verify()) { "聊天账号已变化，请重新选择" }
                        val result = call(Bundle().apply { putString("cancelRun", run); putString("menuEpoch", epoch) })
                        if (!current()) return@launch
                        if (!result.getBoolean("cancelled")) toast(result.getString("reason") ?: "这次整理已结束")
                        else {
                            val progress = progress(result)
                            state.prepared(progress)
                            publish(result)
                            feedback(progress)
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { if (current()) toast(e.message ?: "取消失败，请重试") }
                }
            }.show()
    }

    private suspend fun call(args: Bundle, rows: List<ContactSample> = emptyList()) = withContext(Dispatchers.IO) {
        dispatch(args, rows) ?: error("设置服务暂时不可用")
    }

    fun show(button: TextView, label: String) {
        bind(button, label)
        if (!current() || !state.canStart) return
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
            val estimate = full ?: if (limit == 0 || (historyReady && limit > 0)) p?.choices?.estimate(limit) else null
            val planned = full ?: estimate?.takeIf {
                it.count > 0 && (limit > TidySize.PAGE || it.windows.size > 1)
            }
            val args = Bundle().apply {
                putInt("limit", limit)
                putBoolean("recent", limit != 0)
                p?.let { putString("menuEpoch", it.epoch) }
                if (limit > 0 && estimate != null) {
                    putLong("estimatedTokens", estimate.tokens)
                    putLong("estimatedOutputTokens", estimate.outputTokens)
                }
                if (planned != null && p != null) {
                    putBoolean("allHistory", full != null)
                    if (full != null) putLong("chatCount", requireNotNull(p.chatCount))
                    putInt("expectedCount", planned.count)
                    if (full == null) {
                        putLongArray("selectionIds", p.choices.recentIds(limit).sorted().toLongArray())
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
                if (info.containsKey("resultPreview")) {
                    menu.dismiss()
                    // Dismissing the popup cancels its counting job; the result dialog owns a new one.
                    reviewing = scope.launch {
                        try { reviewResult(info, force = true) }
                        catch (e: CancellationException) { throw e }
                        catch (e: Exception) { if (current()) toast(e.message ?: "预览处理失败，请重试") }
                    }
                    return@launch
                }
                if (info.getBoolean("busy")) {
                    menu.dismiss()
                    state.prepared(progress(info))
                    publish(info)
                    watch(button, label, info.getString("menuEpoch"), info.getString("activeFullRun"), info.getString("status"))
                    return@launch
                }
                val epoch = info.getString("historyEpoch") ?: error(info.getString("reason") ?: "无法读取队列")
                if (info.getBoolean("canRetry")) add("$RETRY · ${info.getString("status")}") { retry(button, label, epoch) }
                val notice = info.getString("notice").orEmpty()
                if (notice.isNotEmpty()) add("查看上次整理提示") { showNotice(label, notice) }
                val reserved = info.getLongArray("reserved")?.toSet().orEmpty()
                val price = info.getString("price")?.let { ModelPrice.fromJson(JSONObject(it)) }
                val checkpoint = info.getString("checkpoint")?.let { BatchCheckpoint.read(JSONObject(it)) }
                val reviewableFacts = info.getInt("reviewableFacts")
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
                val choices = TidyChoices.load(queued, track, reserved, reviewableFacts = reviewableFacts, readPage = { through ->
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
        if (!current() || !state.canStart) return
        bind(button, label)
        state.prepare()
        failedStart = null; startFailure = null
        publish(Bundle().apply { putString("status", "正在准备${label}整理…"); putBoolean("busy", true) })
        starting = scope.launch {
            var accepted = false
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
                accepted = true
                val progress = progress(result)
                state.prepared(progress)
                lastServerRun = progress?.runId
                publish(result)
                feedback(progress)
                val count = result.getInt("count")
                if (count == 0) showNotice(label, result.getString("notice").orEmpty().ifBlank { "没有剩余消息，整理已完成" })
                else {
                    watch(button, label, args.getString("menuEpoch"), result.getString("activeFullRun"), result.getString("status"))
                }
                onStarted()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (current()) {
                state.prepared(null)
                val reason = if (e is SecurityException) TidyProgress.failureReason(e) else e.message ?: "整理失败，请重试"
                val message = "${label}整理失败：$reason"
                toast(message)
                failedStart = { start(button, label, Bundle(args).apply {
                    remove("historyEpoch"); remove("historyUnavailable"); remove("historyFailure")
                }, plan) }
                startFailure = Bundle().apply { putString("status", message); putBoolean("canRetry", true) }
                publish(requireNotNull(startFailure))
                if (onStatus == null) custom = AppDialog.builder(activity).setTitle("${label}整理未完成").setMessage(message)
                    .setPositiveButton(RETRY) { _, _ -> retryUnfinished(button, label) }.setNegativeButton("关闭", null).show().also(::emphasizeRetry)
                if (monitor?.isActive != true) watch(button, label, null, null, null)
            } }
            finally {
                if (!accepted && state.preparing) {
                    state.prepared(null)
                    if (current()) publish(Bundle())
                }
            }
        }
    }

    private fun watch(button: TextView, label: String, epoch: String?, run: String?, initial: String?) {
        bind(button, label)
        monitor?.cancel()
        val progressDialog = run?.takeIf { onStatus == null }?.let {
            AppDialog.builder(activity).setTitle("${label}整理中").setMessage(initial)
                .setNeutralButton("后台继续", null)
                .setNegativeButton("取消整理") { _, _ -> custom = null; cancelFullRun() }
                .show().also { custom = it }
        }
        monitor = scope.launch {
            try {
                while (current()) {
                    if (state.preparing) { delay(500); continue }
                    val revision = state.revision
                    val status = try {
                        if (queryProgress != null) withContext(Dispatchers.IO) {
                            queryProgress.invoke() ?: error("设置服务暂时不可用")
                        } else call(Bundle().apply {
                            putBoolean("statusOnly", true)
                            if (onStatus == null) {
                                epoch?.let { putString("menuEpoch", it) }
                                run?.let { putString("watchRun", it) }
                            } else putBoolean("preview", true)
                        })
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        if (current() && !state.preparing && revision == state.revision)
                            publish(Bundle(latest).apply { putString("status", "整理状态暂时无法读取，正在重试连接。") })
                        delay(500)
                        continue
                    }
                    if (!current()) return@launch
                    val latestProgress = progress(status)
                    if (!state.accept(latestProgress, revision)) continue
                    if (startFailure != null && (latestProgress == null || latestProgress.runId == lastServerRun)) {
                        publish(requireNotNull(startFailure))
                        delay(500)
                        continue
                    }
                    failedStart = null; startFailure = null
                    lastServerRun = latestProgress?.runId
                    publish(status)
                    if (status.containsKey("resultPreview")) {
                        progressDialog?.dismiss()
                        reviewResult(status)
                        if (onStatus == null) return@launch
                        delay(500)
                        continue
                    }
                    feedback(latestProgress)
                    if (status.getBoolean("busy")) progressDialog?.setMessage(status.getString("status"))
                    else if (onStatus == null) {
                        if (status.getBoolean("canRetry")) {
                            custom = AppDialog.builder(activity).setTitle("${label}整理未完成").setMessage(status.getString("status"))
                                .setPositiveButton(RETRY) { _, _ -> retryUnfinished(button, label) }
                                .setNegativeButton("关闭", null).show().also(::emphasizeRetry)
                        }
                        return@launch
                    }
                    delay(500)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (current()) toast(e.message ?: "暂时读不到整理进度") }
            finally { progressDialog?.dismiss() }
        }
    }

    private fun showNotice(label: String, message: String) {
        if (onStatus != null) {
            publish(Bundle().apply { putString("status", message) })
            return
        }
        custom = AppDialog.builder(activity).setTitle("${label}整理提示").setMessage(message).setPositiveButton("确定", null).show()
    }

    private fun emphasizeRetry(dialog: AlertDialog) {
        val theme = ReplyTheme(activity)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
            backgroundTintList = null
            background = theme.shape(theme.accent, 12)
            setTextColor(theme.onAccent)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
    }

    fun dismiss() { starting?.cancel(); monitor?.cancel(); reviewing?.cancel(); cancellation?.cancel(); popup?.dismiss(); custom?.dismiss() }
    private fun toast(message: String) = Toast.makeText(activity, message, Toast.LENGTH_LONG).show()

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
