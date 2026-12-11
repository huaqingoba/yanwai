package dev.jev.wechatmood.report

import android.app.Activity
import android.app.AlertDialog
import android.database.ContentObserver
import android.os.Bundle
import android.view.View
import android.view.ViewTreeObserver
import android.widget.Toast
import dev.jev.wechatmood.hook.AppDialog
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
    parent: CoroutineScope, private val visible: () -> Boolean) {
    private val owner = ReportJobBridge.owner(account, talker)
    private var state = Bundle()
    private var controls: AlertDialog? = null
    private val session = ReportPanelSession(parent) { controls?.dismiss(); controls = null }
    private val scope = session.scope
    @Volatile private var submitting = false
    private var statusListener: ((Bundle) -> Unit)? = null
    private var lastWatchError = 0L
    val busy: Boolean get() = submitting

    fun watch(anchor: View, onStatus: (Bundle) -> Unit = {}) {
        statusListener = onStatus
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
                    catch (e: Exception) {
                        reconnect = true
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (now - lastWatchError > 5000L) {
                            lastWatchError = now
                            dev.jev.wechatmood.core.MoodLog.e("REPORT_FAILED stage=status", e)
                            if (visible()) Toast.makeText(activity, "报告状态暂时无法读取，请稍后重试", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            } finally {
                if (registered) resolver.unregisterContentObserver(observer)
                if (tree.isAlive) tree.removeOnWindowFocusChangeListener(focus)
                refresh.close()
            }
        }
    }

    fun press(range: ReportRange, history: ReportHistory? = null, rangeConfirmed: Boolean = false, onAccepted: () -> Unit = {}) {
        if (submitting) return
        if (!visible()) { Toast.makeText(activity, "报告面板已关闭，请重新打开", Toast.LENGTH_SHORT).show(); return }
        if (controls?.isShowing == true) { Toast.makeText(activity, "报告操作进行中，请先关闭提示", Toast.LENGTH_SHORT).show(); return }
        // The drawer can be opened from a stale host screen. A click always gets one fresh
        // report_progress read before deciding whether this is idle, running, failed or done.
        scope.launch {
            try {
                state = withContext(Dispatchers.IO) { ReportJobBridge.call(activity, owner, ReportJobBridge.REPORT_PROGRESS) }
                statusListener?.invoke(state)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (visible()) Toast.makeText(activity, "报告状态暂时无法读取，请稍后重试", Toast.LENGTH_SHORT).show()
                return@launch
            }
            if (visible() && !submitting && controls?.isShowing != true) showPress(range, history, rangeConfirmed, onAccepted)
        }
    }

    private fun showPress(range: ReportRange, history: ReportHistory?, rangeConfirmed: Boolean, onAccepted: () -> Unit) {
        val ticket = state.getInt("ticket")
        fun submitConfirmed() {
            if (submitting || !visible()) return
            submitting = true
            statusListener?.invoke(state)
            onAccepted()
            ReportSubmission.start(activity.applicationContext, talker, account, range, ticket, history) {
                submitting = false
                statusListener?.invoke(state)
            }
        }
        fun submit() {
            if (rangeConfirmed) submitConfirmed()
            else controls = AppDialog.builder(activity).setTitle("确认生成关系报告")
                .setMessage("分析范围：${range.title}")
                .setNegativeButton("取消", null)
                .setPositiveButton("生成报告") { _, _ -> submitConfirmed() }.show()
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
            ReportPhase.FAILED.name, ReportPhase.CANCELLED.name -> builder.setMessage(detail(state) + "\n\n" + ReportRetryActions.explanation)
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
        (if (status.getBoolean("fallback")) "\n后台执行受限，请保持微信在前台" else "") +
        (if (status.getBoolean("notifications", true)) "" else "\n可在言外的关系报告列表开启进度通知。")

    fun dismiss() { session.close(); statusListener = null }

    fun heading(range: ReportRange, chooseRange: () -> Unit) {
        if (submitting) {
            Toast.makeText(activity, "报告正在准备中，请稍候", Toast.LENGTH_SHORT).show()
            return
        }
        when (reportHeadingAction(state.getString("phase"), state.getBoolean("unread"))) {
            ReportHeadingAction.OPEN_RANGE -> chooseRange()
            else -> press(range)
        }
    }
}
