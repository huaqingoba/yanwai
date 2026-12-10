package dev.jev.wechatmood.report

import android.app.Activity
import android.app.AlertDialog
import android.database.ContentObserver
import android.os.Bundle
import android.view.View
import android.view.ViewTreeObserver
import android.widget.Toast
import dev.jev.wechatmood.hook.AppDialog
import dev.jev.wechatmood.reply.ReplyContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The panel owns status reads and its controls. The user's submission has its own lifetime. */
internal class ReportPanel(private val activity: Activity, private val talker: String, private val account: String?,
    private val scope: CoroutineScope, private val visible: () -> Boolean) {
    private val owner = ReportJobBridge.owner(account, talker)
    private var state = Bundle()
    private var controls: AlertDialog? = null

    fun watch(anchor: View, onStatus: (Bundle) -> Unit = {}) {
        scope.launch {
            val refresh = Channel<Unit>(Channel.CONFLATED)
            val observer = object : ContentObserver(null) {
                override fun onChange(selfChange: Boolean) { refresh.trySend(Unit) }
            }
            val focus = ViewTreeObserver.OnWindowFocusChangeListener { if (it) refresh.trySend(Unit) }
            val tree = anchor.viewTreeObserver
            tree.addOnWindowFocusChangeListener(focus)
            val resolver = activity.contentResolver
            val registered = runCatching { resolver.registerContentObserver(ReportJobBridge.changes, false, observer) }.isSuccess
            refresh.trySend(Unit)
            var reconnect = false
            try {
                while (isActive) {
                    // Some host installations can only reach the bridge by binding its fallback service.
                    if (registered && !reconnect) refresh.receive() else withTimeoutOrNull(2000) { refresh.receive() }
                    if (!visible() || anchor.windowVisibility != View.VISIBLE) continue
                    try {
                        val latest = withContext(Dispatchers.IO) { ReportJobBridge.call(activity, owner, ReportJobBridge.STATUS) }
                        if (controls?.isShowing == true) {
                            if (state.getInt("ticket") != latest.getInt("ticket") || state.getString("phase") != latest.getString("phase"))
                                controls?.dismiss()
                            else if (latest.getString("phase") != null) controls?.setMessage(detail(latest))
                        }
                        state = latest
                        reconnect = false
                        onStatus(latest)
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { reconnect = true }
                }
            } finally {
                if (registered) resolver.unregisterContentObserver(observer)
                if (tree.isAlive) tree.removeOnWindowFocusChangeListener(focus)
                refresh.close()
            }
        }
    }

    fun press(range: ReportRange, page: ReplyContext? = null, onAccepted: () -> Unit = {}) {
        if (!visible() || controls?.isShowing == true) return
        val ticket = state.getInt("ticket")
        fun submit() {
            ReportSubmission.start(activity.applicationContext, talker, account, range, ticket, page)
            onAccepted()
        }
        fun command(method: String) {
            if (method != ReportJobBridge.OPEN) {
                ReportSubmission.command(activity.applicationContext, owner, method, ticket)
                onAccepted()
                return
            }
            scope.launch {
                try {
                    val result = withContext(Dispatchers.IO) { ReportJobBridge.call(activity, owner, method, ticket) }
                    if (visible()) {
                        ReportBridge.open(activity, ReportBridge.viewIntent(result))
                        onAccepted()
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) {
                    if (visible()) Toast.makeText(activity, "无法打开这份报告，可在历史中查看", Toast.LENGTH_LONG).show()
                }
            }
        }
        val builder = AppDialog.builder(activity).setTitle("关系分析报告").setNegativeButton("关闭", null)
        when (state.getString("phase")) {
            ReportPhase.ACTIVE.name -> builder.setMessage(detail(state))
                .setPositiveButton("取消任务") { _, _ -> command(ReportJobBridge.CANCEL) }
            ReportPhase.FAILED.name, ReportPhase.CANCELLED.name -> builder.setMessage(detail(state))
                .setPositiveButton("继续生成") { _, _ -> command(ReportJobBridge.RESUME) }
                .setNeutralButton("重新生成") { _, _ -> submit() }
            else -> if (state.getBoolean("unread")) builder.setMessage("本对话有新报告。")
                .setPositiveButton("打开报告") { _, _ -> command(ReportJobBridge.OPEN) }
                .setNeutralButton("生成新报告") { _, _ -> submit() }
            else { submit(); return }
        }
        controls = builder.show()
    }

    private fun detail(status: Bundle) = status.getString("detail").orEmpty() +
        if (status.getBoolean("notifications", true)) "" else "\n可在言外的关系报告列表开启结果通知。"

    fun dismiss() { controls?.dismiss() }
}
