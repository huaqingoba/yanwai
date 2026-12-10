package dev.jev.wechatmood.report

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.widget.doAfterTextChanged
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.hook.AppDialog
import dev.jev.wechatmood.hook.MessageSniffer
import dev.jev.wechatmood.hook.ReplyDatabaseHistory
import dev.jev.wechatmood.reply.ReplyContext
import dev.jev.wechatmood.reply.ReplyHttpClient
import dev.jev.wechatmood.reply.ReplyRequestFailure
import dev.jev.wechatmood.usage.UsageScope
import dev.jev.wechatmood.voice.VoiceState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class ReportRangeDialog(private val activity: Activity, private val talker: String, parent: CoroutineScope,
    private val startImmediately: Boolean = false) {
    private val scope = CoroutineScope(parent.coroutineContext + Job(parent.coroutineContext[Job]))
    private val epoch = ReplyDatabaseHistory.pendingAccountScope()
    private val style = AppDialog(activity)
    private val builder = style.builder()
    private val context = builder.context
    private val prefs = activity.getSharedPreferences(ModulePrefs.FILE_NAME, Context.MODE_PRIVATE)
    private val group = RadioGroup(context).also(style::spaceItems)
    private val field = style.input(EditText(context))
    private val status = TextView(context).also { style.bodyText(it, secondary = true) }
    private val buttons = (ReportRange.fixed.map { it.key } + "custom").associateWith {
        style.radio(RadioButton(context)).apply {
            id = View.generateViewId()
            group.addView(this)
        }
    }
    private var page: ReplyContext? = null
    private var busy = false
    private var pendingSave: ReportResult? = null
    private lateinit var dialog: AlertDialog

    fun show(initial: ReportRange = savedRange(prefs), onRangeSelected: ((ReportRange) -> Unit)? = null): AlertDialog {
        val form = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            isFocusableInTouchMode = true
            if (!startImmediately) {
                addView(group)
                addView(field, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.itemGap })
            }
            addView(status, LinearLayout.LayoutParams(-1, -2).apply {
                if (!startImmediately) topMargin = style.itemGap
            })
        }
        field.apply {
            // Keep the pasted text intact for validation, including a minus sign or decimal point.
            inputType = InputType.TYPE_CLASS_TEXT
            setRawInputType(InputType.TYPE_CLASS_NUMBER)
            setSingleLine()
            imeOptions = EditorInfo.IME_ACTION_DONE
            hint = "输入 1–5000 的整数"
            contentDescription = "自定义消息条数，1 到 5000"
            val customCount = if (initial.key == "custom") initial.requested else savedCustom(prefs)
            setText(customCount.toString())
            setSelectAllOnFocus(true)
        }
        group.check(buttons.getValue(initial.key).id)
        status.text = "正在读取本屏消息…"
        status.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        val title = if (startImmediately) "生成关系报告 · ${initial.title}" else "关系分析报告 · 选择范围"
        val confirm = when {
            startImmediately -> "重试生成"
            onRangeSelected != null -> "确定"
            else -> "开始生成"
        }
        dialog = builder.setTitle(title).setView(ScrollView(context).apply { addView(form) })
            .setNegativeButton("取消", null).setPositiveButton(confirm, null).create()
        dialog.setOnDismissListener {
            scope.cancel()
            page = null
            pendingSave = null
        }
        dialog.show()
        dialog.window?.clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
        fun confirmSelection() {
            val range = selected() ?: return
            if (!stillOpen()) return
            remember(range)
            onRangeSelected?.invoke(range)
            dialog.dismiss()
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (onRangeSelected == null) selected()?.let(::generate) else confirmSelection()
        }
        // A preset takes one tap. A custom value is a draft until the user confirms it.
        if (onRangeSelected != null) ReportRange.fixed.forEach { range ->
            buttons.getValue(range.key).setOnClickListener { confirmSelection() }
        }
        fun selectionChanged() {
            if (onRangeSelected == null) selected()?.let(::remember)
            updateControls()
            selectionHint()
        }
        group.setOnCheckedChangeListener { _, _ -> selectionChanged() }
        field.doAfterTextChanged { selectionChanged() }
        updateControls()
        scope.launch {
            try {
                page = MessageSniffer.reportPage(talker)
                if (!stillOpen()) return@launch
                if (startImmediately) generate(initial) else {
                    updateControls()
                    selectionHint()
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { status.text = "无法读取当前聊天，请关闭后重新选择范围。" }
        }
        return dialog
    }

    private fun custom() = ReportRange.custom(field.text.toString())
    private fun selected() = ReportRange.fixed.firstOrNull { buttons.getValue(it.key).isChecked } ?: custom()

    private fun remember(range: ReportRange) {
        prefs.edit().apply {
            putString(RANGE_KEY, range.key)
            if (range.key == "custom") putInt(CUSTOM_KEY, requireNotNull(range.requested))
        }.apply()
    }

    private fun selectionHint() {
        val available = page?.messages?.size ?: return
        val range = selected()
        status.text = when {
            range == null -> "请输入 1–5000 的整数。"
            range.actual(available) < ReportAnalyzer.MIN_MESSAGES ->
                "本次可用 ${range.actual(available)} 条。少于 ${ReportAnalyzer.MIN_MESSAGES} 条时将保存数据不足说明。"
            else -> "本次使用 ${range.actual(available)} 条文字或语音。语音只读取已有转写。"
        }
    }

    private fun updateControls() {
        val available = page?.messages?.size
        val editable = available != null && !busy && pendingSave == null
        for ((buttonKey, button) in buttons) {
            val range = ReportRange.fixed.firstOrNull { it.key == buttonKey } ?: custom()
            button.text = when {
                available == null -> range?.title ?: "自定义…"
                range != null -> range.optionLabel(available)
                else -> "自定义…（1–5000，本屏可用 $available 条）"
            }
            button.isEnabled = editable
        }
        field.visibility = if (buttons.getValue("custom").isChecked) View.VISIBLE else View.GONE
        field.isEnabled = editable
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply {
            if (pendingSave != null) text = "重试保存"
            isEnabled = available != null && !busy && selected() != null
            if (startImmediately) visibility = if (isEnabled) View.VISIBLE else View.GONE
        }
    }

    private fun stillOpen(): Boolean {
        if (dialog.isShowing && !activity.isFinishing && !activity.isDestroyed &&
            epoch == ReplyDatabaseHistory.pendingAccountScope() &&
            runCatching { MessageSniffer.currentReplyTalker() }.getOrNull() == talker)
            return true
        dialog.dismiss()
        return false
    }

    private suspend fun analyze(source: ReplyContext, sample: ReportSample): ReportResult {
        val (usage, prepared) = withContext(Dispatchers.IO) {
            if (sample.messages.size >= ReportAnalyzer.MIN_MESSAGES && !ModulePrefs.bridgeAvailable) ModulePrefs.reload(force = true)
            val account = ReplyDatabaseHistory.replyAccount(source)
            val usage = UsageScope.host(account, talker, "关系分析报告")
            if (account == null || sample.messages.size < ReportAnalyzer.MIN_MESSAGES || sample.messages.none { it.voice != null })
                return@withContext usage to sample
            val messages = sample.messages.map { message ->
                ensureActive()
                val text = message.voice?.let { ReplyDatabaseHistory.voiceRecord(it, null) }?.let(ReplyDatabaseHistory::voiceText)
                if (text == null) message else message.copy(text = text, voiceState = VoiceState.READY)
            }
            usage to sample.copy(messages = messages)
        }
        if (!stillOpen()) throw CancellationException("聊天已变化")
        val settings = ModulePrefs.replySettings()
        return withContext(Dispatchers.IO) {
            val contact = if (usage.key.isEmpty()) talker else usage.label
            ReportAnalyzer.analyze(prepared, contact, settings, ReplyHttpClient(recordUsage = usage.recorder()))
        }
    }

    private fun generate(range: ReportRange) {
        val source = page ?: return
        if (busy || !stillOpen()) return
        busy = true
        updateControls()
        val sample = ReportSample.select(source, range)
        status.text = "正在生成 · 实际 ${sample.messages.size} 条"
        scope.launch {
            try {
                val result = pendingSave ?: analyze(source, sample).also { pendingSave = it }
                if (!stillOpen()) return@launch
                status.text = "正在保存报告…"
                val pending = withContext(Dispatchers.IO) { ReportBridge.save(activity, result) }
                if (stillOpen()) {
                    val message = try {
                        ReportBridge.open(activity, pending)
                        result.insufficientReason ?: "关系分析报告已保存 · 实际 ${result.count} 条"
                    } catch (e: Exception) {
                        "报告已保存，可在言外「更多 → 关系报告」查看。打开失败：${e.localizedMessage ?: e.javaClass.simpleName}"
                    }
                    Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
                    dialog.dismiss()
                }
            } catch (e: CancellationException) { throw e }
            catch (e: ReplyRequestFailure) { status.text = e.message }
            catch (e: Exception) {
                status.text = when {
                    pendingSave != null -> "报告已生成，可重试保存。写入失败：${e.localizedMessage ?: e.javaClass.simpleName}"
                    !ModulePrefs.replySettings().isConfigured -> "请先在言外的「回复」设置中保存地址、API Key 和模型名。"
                    else -> "报告生成失败，请重试。"
                }
            } finally {
                busy = false
                if (dialog.isShowing) updateControls()
            }
        }
    }

    companion object {
        private const val RANGE_KEY = "report_range"
        private const val CUSTOM_KEY = "report_range_custom"

        private fun savedCustom(prefs: SharedPreferences) =
            prefs.getInt(CUSTOM_KEY, 100).takeIf { it in 1..5000 } ?: 100

        fun savedRange(prefs: SharedPreferences) = ReportRange.restore(prefs.getString(RANGE_KEY, null), savedCustom(prefs))
    }
}
