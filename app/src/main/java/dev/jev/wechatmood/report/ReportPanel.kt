package dev.jev.wechatmood.report

import android.app.Activity
import android.database.ContentObserver
import android.os.Bundle
import android.view.View
import android.view.ViewTreeObserver
import android.widget.LinearLayout
import android.widget.ProgressBar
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

/** Drawer visibility owns observers; explicit submissions keep their independent lifetime. */
internal class ReportPanel(private val activity: Activity, private val talker: String, private val account: String?,
    parent: CoroutineScope, private val visible: () -> Boolean) {
    private val owner = ReportJobBridge.owner(account, talker)
    private var state = Bundle()
    private val session = ReportPanelSession(parent) {}
    private val scope = session.scope
    @Volatile private var submitting = false
    private var checking = false
    private var submissionFailed = false
    private var statusError: String? = null
    private var readFailure: String? = null
    private var statusListener: ((Bundle) -> Unit)? = null
    private var render: (() -> Unit)? = null
    private var lastWatchError = 0L
    val busy: Boolean get() = submitting
    val latestId: ReportId? get() = ReportId.parse(state.getString("report_hash"), state.getString("report_stamp"))
    fun readFailed(message: String) { readFailure = message; publish() }

    fun content(initial: ReportRange, choose: (ReportRange, (ReportRange) -> Unit) -> Unit,
        onOpenReport: () -> Unit, onTemperature: (((Boolean) -> Unit) -> Unit) = {}): View {
        val theme = AppDialog(activity).theme
        var selection = initial
        var temperatureBusy = false
        val generate = theme.action("生成报告", primary = true) { press(selection, rangeConfirmed = true) }
        val range = theme.action("范围 ${selection.shortLabel} ▾") {}
        range.setOnClickListener {
            choose(selection) { selection = it; range.text = "范围 ${it.shortLabel} ▾" }
        }
        val progress = ProgressBar(activity)
        val status = theme.label("可为当前对话生成关系报告。", 14f).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val resume = theme.action("继续生成") { command(ReportJobBridge.RESUME) }
        val cancel = theme.action("取消任务") { command(ReportJobBridge.CANCEL) }
        val result = theme.action("查看最近报告", onClick = onOpenReport)
        val temperature = theme.action("比较互动变化 · 关系温度计") {
            onTemperature { busy -> temperatureBusy = busy; render?.invoke() }
        }
        val retryHint = theme.label(ReportRetryActions.explanation, 12f, theme.muted)
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val actions = LinearLayout(activity)
            listOf(generate, range).forEachIndexed { index, button ->
                button.textSize = 13f
                button.minHeight = theme.dp(38)
                actions.addView(button, LinearLayout.LayoutParams(0, -2, 1f).apply {
                    if (index > 0) marginStart = theme.dp(6)
                })
            }
            addView(actions)
            addView(progress, LinearLayout.LayoutParams(theme.dp(28), theme.dp(28)).apply { topMargin = theme.dp(8) })
            addView(status, LinearLayout.LayoutParams(-1, -2).apply { topMargin = theme.dp(8); bottomMargin = theme.dp(8) })
            addView(retryHint)
            addView(resume, LinearLayout.LayoutParams(-1, -2))
            addView(cancel, LinearLayout.LayoutParams(-1, -2))
            addView(result, LinearLayout.LayoutParams(-1, -2).apply { topMargin = theme.dp(6) })
            addView(temperature, LinearLayout.LayoutParams(-1, -2).apply { topMargin = theme.dp(6) })
        }
        render = {
            val active = state.getString("phase") == ReportPhase.ACTIVE.name
            val failed = state.getString("phase") in listOf(ReportPhase.FAILED.name, ReportPhase.CANCELLED.name)
            progress.visibility = if (active || submitting || checking || temperatureBusy) View.VISIBLE else View.GONE
            generate.isEnabled = !active && !submitting && !checking && !temperatureBusy
            range.isEnabled = !active && !submitting && !checking && !temperatureBusy
            generate.text = if (submitting) "准备中…" else if (failed || readFailure != null) "重新生成" else "生成报告"
            status.text = when {
                submitting -> "正在准备聊天快照，切换页面后会继续。"
                temperatureBusy -> "正在统计本地聊天记录并比较互动变化…"
                statusError != null -> statusError
                readFailure != null -> readFailure
                submissionFailed -> "报告准备或提交失败，请重试生成。"
                active || failed -> detail(state)
                state.getBoolean("unread") -> "报告已生成，点下方查看。"
                else -> "可为当前对话生成关系报告；已保存的结果也可在历史页查看。"
            }
            status.setTextColor(if (failed || submissionFailed || statusError != null || readFailure != null) theme.error else theme.ink)
            resume.visibility = if (failed) View.VISIBLE else View.GONE
            retryHint.visibility = resume.visibility
            resume.isEnabled = !submitting && !checking
            cancel.visibility = if (active) View.VISIBLE else View.GONE
            result.text = if (state.getBoolean("unread")) "查看新报告" else "查看最近报告"
            temperature.visibility = if (talker.endsWith("@chatroom")) View.GONE else View.VISIBLE
            temperature.isEnabled = !active && !submitting && !checking && !temperatureBusy &&
                account?.matches(Regex("[0-9a-f]{64}")) == true
        }
        render?.invoke()
        return root
    }

    private fun publish() { render?.invoke(); statusListener?.invoke(state) }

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
                        state = latest
                        statusError = null
                        reconnect = false
                        publish()
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        reconnect = true
                        statusError = "报告状态暂时无法读取，正在重试连接。"
                        publish()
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
        if (submitting || checking || !visible()) return
        checking = true
        publish()
        scope.launch {
            try {
                state = withContext(Dispatchers.IO) { ReportJobBridge.call(activity, owner, ReportJobBridge.STATUS) }
                if (!visible()) return@launch
                if (state.getString("phase") == ReportPhase.ACTIVE.name) {
                    if (render == null) toast(detail(state))
                    return@launch
                }
                if (rangeConfirmed) submit(range, history, onAccepted)
                else AppDialog.builder(activity).setTitle("确认生成关系报告").setMessage("分析范围：${range.title}")
                    .setNegativeButton("取消", null).setPositiveButton("生成报告") { _, _ ->
                        if (visible()) submit(range, history, onAccepted)
                    }.show()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { if (visible()) toast("报告状态暂时无法读取，请稍后重试") }
            finally { checking = false; publish() }
        }
    }

    private fun submit(range: ReportRange, history: ReportHistory?, onAccepted: () -> Unit) {
        if (submitting || !visible()) return
        submitting = true
        submissionFailed = false
        readFailure = null
        publish()
        onAccepted()
        ReportSubmission.start(activity.applicationContext, talker, account, range, state.getInt("ticket"), history) { success ->
            submitting = false
            submissionFailed = !success
            publish()
        }
    }

    private fun command(method: String) {
        if (submitting || checking || !visible()) return
        ReportSubmission.command(activity.applicationContext, owner, method, state.getInt("ticket"))
    }

    private fun detail(status: Bundle) = status.getString("detail").orEmpty() +
        (if (status.getBoolean("fallback")) "\n后台执行受限，请保持微信在前台" else "") +
        (if (status.getBoolean("notifications", true)) "" else "\n可在言外的关系报告列表开启进度通知。")

    private fun toast(message: String) = Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    fun dismiss() { session.close(); statusListener = null; render = null }
}
