package dev.jev.wechatmood.ui

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.text.InputType
import android.view.WindowManager
import android.widget.EditText
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import dev.jev.wechatmood.hook.AppDialog
import dev.jev.wechatmood.memory.ContactSample
import dev.jev.wechatmood.memory.ManualTidy
import dev.jev.wechatmood.memory.TidyHistoryReader
import dev.jev.wechatmood.reply.parseMessageCount
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Both entry points use the same menu and the same queue/history selection protocol. */
internal class ManualTidyMenu(
    private val activity: Activity,
    private val scope: CoroutineScope,
    private val current: () -> Boolean,
    private val dispatch: (Bundle, List<ContactSample>) -> Bundle?,
    private val read: suspend (Int, Set<Long>) -> TidyHistoryReader.Result,
    private val historyIds: suspend (Set<Long>) -> List<Long>? = { reserved ->
        read(ManualTidy.ALL_HISTORY_LIMIT, reserved).takeIf { it.available }?.rows?.map { it.sent.id }
    },
    private val verify: suspend () -> Boolean = { current() },
    private val onStarted: () -> Unit = {},
) {
    private data class Preview(val epoch: String, val count: Int)
    private var popup: PopupMenu? = null
    private var custom: AlertDialog? = null

    private suspend fun call(args: Bundle, rows: List<ContactSample> = emptyList()) = withContext(Dispatchers.IO) {
        dispatch(args, rows) ?: error("设置服务暂时不可用")
    }

    fun show(button: TextView, label: String) {
        var preview: Preview? = null
        val menu = PopupMenu(activity, button)
        popup = menu
        fun select(limit: Int, allHistory: Boolean = false) {
            if (!current()) return
            val snapshot = preview
            button.isEnabled = false
            scope.launch {
                try {
                    check(verify()) { "聊天账号已变化，请重新选择" }
                    val args = Bundle().apply {
                        putInt("limit", limit)
                        putBoolean("recent", limit > 0)
                        putBoolean("allHistory", allHistory)
                        snapshot?.let { putString("menuEpoch", it.epoch) }
                        if (allHistory) putInt("expectedCount", requireNotNull(snapshot).count)
                    }
                    var result = call(args)
                    while (result.containsKey("historyEpoch")) {
                        val epoch = result.getString("historyEpoch")
                        val reserved = result.getLongArray("reserved")?.toSet().orEmpty()
                        val history = read(limit, reserved)
                        check(verify()) { "聊天账号已变化，请重新选择" }
                        args.putString("historyEpoch", epoch)
                        args.putBoolean("historyUnavailable", !history.available)
                        result = call(args, history.rows.take(limit))
                    }
                    if (!current()) return@launch
                    check(result.getBoolean("started")) { result.getString("reason").orEmpty().ifBlank { "整理失败" } }
                    toast("已开始整理${label}，本次整理 ${result.getInt("count")} 条")
                    onStarted()
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { if (current()) toast(e.message ?: "整理失败，请重试") }
                finally { button.isEnabled = true }
            }
        }
        for (limit in ManualTidy.OPTIONS) {
            menu.menu.add("最近 $limit 条").setOnMenuItemClickListener { select(limit); true }
        }
        menu.menu.add("全部待整理").setOnMenuItemClickListener { select(0); true }
        menu.menu.add("自定义…（1–${ManualTidy.MAX_MESSAGES}）").setOnMenuItemClickListener {
            custom = messageCountDialog(activity, "自定义${label}整理条数", ManualTidy.MAX_MESSAGES,
                ManualTidy.OPTIONS.last()) { select(it) }
            true
        }
        val all = menu.menu.add("全部聊天记录（正在统计…）").setOnMenuItemClickListener {
            select(ManualTidy.ALL_HISTORY_LIMIT, allHistory = true); true
        }
        all.isEnabled = false
        val counting = scope.launch {
            try {
                val info = call(Bundle().apply { putBoolean("preview", true) })
                val epoch = info.getString("historyEpoch") ?: error(info.getString("reason") ?: "无法读取队列")
                val reserved = info.getLongArray("reserved")?.toSet().orEmpty()
                if (!current()) return@launch
                val ids = historyIds(reserved) ?: error("历史暂不可用")
                if (!current()) return@launch
                val count = ManualTidy.newestIds(info.getLongArray("queued")?.toSet().orEmpty(), ids, ManualTidy.ALL_HISTORY_LIMIT).size
                preview = Preview(epoch, count)
                all.title = "全部聊天记录（$count 条）"
                all.isEnabled = count > 0
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { all.title = "全部聊天记录（${e.message ?: "读取失败"}）" }
        }
        menu.setOnDismissListener { counting.cancel(); popup = null }
        menu.show()
    }

    fun dismiss() { popup?.dismiss(); custom?.dismiss() }
    private fun toast(message: String) = Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
}

internal fun messageCountDialog(activity: Activity, title: String, maximum: Int, initial: Int,
    select: (Int) -> Unit): AlertDialog {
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
    val dialog = builder.setTitle(title).setView(input)
        .setNegativeButton("取消", null).setPositiveButton("确定", null).show()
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
