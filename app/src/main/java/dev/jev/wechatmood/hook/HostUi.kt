package dev.jev.wechatmood.hook

import android.app.Activity
import android.app.AlertDialog
import android.content.res.ColorStateList
import android.view.View
import android.widget.Switch
import android.widget.Toast

import dev.jev.wechatmood.analysis.SignalAnalyzer
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.AnalysisInput
import dev.jev.wechatmood.core.Diagnostics
import dev.jev.wechatmood.core.KnowledgeModeProvider
import dev.jev.wechatmood.reply.ReplyImage
import dev.jev.wechatmood.reply.ReplyHistoryAnchor
import dev.jev.wechatmood.report.ReportRangeDialog
import dev.jev.wechatmood.report.WrappedEntryDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Owns chat actions; the analysis switch is mounted only in the expanded plus row. */
class HostUi(private val activity: Activity) {
    private val replyUi = ReplyHostUi(activity) { createAnalysisControl() }
    private var control: Switch? = null
    private var syncing = false
    private var status = ""
    private var messages = emptyList<AnalysisInput>()
    private var talker: String? = null
    private var dialog: AlertDialog? = null
    private val menuScope = MainScope()
    private var knowledgeSave: Job? = null
    val hasExternalReply get() = replyUi.hasExternalReply
    fun showStatus(value: String, current: List<AnalysisInput>, currentTalker: String? = null) {
        if (talker != currentTalker) dialog?.dismiss()
        talker = currentTalker
        status = value
        messages = current
        replyUi.update(currentTalker)
        syncControl()
    }

    private fun syncControl() {
        syncing = true
        control?.apply {
            visibility = View.VISIBLE
            isChecked = ModulePrefs.isChatEnabled(talker)
            isEnabled = talker != null
            contentDescription = "当前聊天分析开关，本地记住选择；$status；长按打开菜单与设置"
        }
        syncing = false
    }

    private fun createAnalysisControl(): View {
        removeControl()
        val theme = ReplyTheme(activity)
        val toggle = Switch(activity).apply {
            text = "分析"
            textSize = 14f
            setTextColor(theme.ink)
            val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
            thumbTintList = ColorStateList(states, intArrayOf(theme.accent, theme.muted))
            trackTintList = ColorStateList(states, intArrayOf(theme.soft, theme.border))
            switchPadding = dp(3)
            minHeight = dp(48)
            setPadding(dp(4), 0, dp(4), 0)
            setOnCheckedChangeListener { _, checked ->
                if (!syncing) {
                    if (!MessageSniffer.setChatEnabled(talker, checked)) {
                        syncing = true
                        isChecked = ModulePrefs.isChatEnabled(talker)
                        syncing = false
                        Diagnostics.showFailure(activity, "开关未保存", "当前聊天已变化或本地保存失败，请重新进入聊天后重试。")
                    } else if (!checked) BubbleDecorator.clearAll()
                    MessageSniffer.refresh()
                }
            }
            setOnLongClickListener { showActions(); true }
        }
        control = toggle
        syncControl()
        toggle.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                control = toggle
                syncControl()
            }
            override fun onViewDetachedFromWindow(view: View) {
                // The host can temporarily detach and reuse the same panel and switch.
                if (control === view) control = null
            }
        })
        return toggle
    }

    private fun showActions() {
        if (dialog?.isShowing == true) return
        val selectedTalker = talker
        val selectedMessages = messages
        val previousSave = knowledgeSave
        val mode = menuScope.async(Dispatchers.IO) {
            previousSave?.join()
            selectedTalker?.let { runCatching { KnowledgeModeProvider.get(activity, it) }.getOrNull() }
        }
        fun currentChat() = selectedTalker == talker && !activity.isFinishing && !activity.isDestroyed
        val knowledgeLabel = StringBuilder("知识库：读取中…")
        val items = arrayOf<CharSequence>("帮我回 / 上次建议", "分析本屏", "助手设置", "导出运行日志", knowledgeLabel,
            "生成关系分析报告…", "年度 Wrapped / 聊天彩蛋…")
        val menu = AppDialog.builder(activity).setTitle("言外 · $status")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> replyUi.open()
                    1 -> if (MessageSniffer.setChatEnabled(selectedTalker, true)) {
                        selectedMessages.forEach { SignalAnalyzer.retryFailure(it.key) }
                        MessageSniffer.refresh()
                    } else Diagnostics.showFailure(activity, "分析开关未保存", "当前聊天未识别、已变化或本地保存失败，请重新进入聊天后重试。")
                    2 -> openSettings()
                    3 -> menuScope.launch {
                        val state = mode.await()
                        if (currentChat()) Diagnostics.show(activity, state)
                    }
                    4 -> knowledgeSave = menuScope.launch {
                        val state = mode.await()
                        if (!currentChat()) return@launch
                        val message = when {
                            selectedTalker == null -> "当前聊天未识别"
                            state == null -> "知识库档位读取失败，请重试"
                            else -> withContext(Dispatchers.IO) {
                                runCatching { KnowledgeModeProvider.put(activity, selectedTalker, state.nextOverride()).menuLabel }
                                    .getOrDefault("知识库档位保存失败，请重试")
                            }
                        }
                        if (currentChat()) Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
                    }
                    5 -> if (selectedTalker != null && currentChat()) {
                        dialog = ReportRangeDialog(activity, selectedTalker, menuScope).show()
                    } else Toast.makeText(activity, "当前聊天未识别，请重新进入聊天后重试", Toast.LENGTH_SHORT).show()
                    6 -> if (selectedTalker != null && currentChat()) {
                        dialog = WrappedEntryDialog(activity, selectedTalker, menuScope).show()
                    } else Toast.makeText(activity, "当前聊天未识别，请重新进入聊天后重试", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("关闭", null).create()
        dialog = menu
        menu.show()
        menuScope.launch {
            val state = mode.await()
            if (dialog === menu && menu.isShowing && currentChat()) {
                knowledgeLabel.replace(0, knowledgeLabel.length, state?.menuLabel ?: "知识库：暂不可用")
                menu.listView.invalidateViews()
            }
        }
    }

    fun showSettings() {
        replyUi.hide()
        talker = null
        messages = emptyList()
        dialog?.dismiss()
        removeControl()
    }

    private fun openSettings() = HostSettingsEntry.open(activity)
    fun suggestReply(focusMessageId: Long, focusAnchor: ReplyHistoryAnchor,
        captureImage: (suspend () -> ReplyImage)? = null) =
        replyUi.open(focusMessageId, captureImage, focusAnchor)
    fun suggestMomentsReply(context: dev.jev.wechatmood.reply.ReplyContext,
        identity: dev.jev.wechatmood.reply.ReplyIdentitySetting, historyLimit: Int) =
        replyUi.openMoments(context, identity, historyLimit)
    fun hide() { replyUi.hide(); removeControl(); dialog?.dismiss(); messages = emptyList(); talker = null }
    fun dispose() { hide(); menuScope.cancel(); replyUi.dispose() }
    private fun removeControl() {
        control?.setOnCheckedChangeListener(null)
        control?.setOnLongClickListener(null)
        control = null
    }
    private fun dp(n: Int) = (n * activity.resources.displayMetrics.density).toInt()
}
