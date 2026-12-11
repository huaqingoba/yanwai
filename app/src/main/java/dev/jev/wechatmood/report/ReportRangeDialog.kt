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
import androidx.core.widget.doAfterTextChanged
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.hook.AppDialog
import dev.jev.wechatmood.hook.MessageSniffer
import dev.jev.wechatmood.hook.ReplyDatabaseHistory
import dev.jev.wechatmood.reply.ChatHistoryUnavailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class ReportRangeDialog(private val activity: Activity, private val talker: String, parent: CoroutineScope) {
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
    private var history: ReportHistory? = null
    private var panel: ReportPanel? = null
    private lateinit var dialog: AlertDialog

    fun show(initial: ReportRange = savedRange(prefs), onRangeSelected: ((ReportRange) -> Unit)? = null): AlertDialog {
        val form = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            isFocusableInTouchMode = true
            addView(group)
            addView(field, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.itemGap })
            addView(status, LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.itemGap })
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
        status.text = "正在统计当前聊天的数据库记录…"
        status.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        val confirm = if (onRangeSelected != null) "确定" else "开始生成"
        dialog = builder.setTitle("关系分析报告 · 选择范围").setView(ScrollView(context).apply { addView(form) })
            .setNegativeButton("取消", null).setPositiveButton(confirm, null).create()
        dialog.setOnDismissListener {
            scope.cancel()
            history = null
            panel?.dismiss()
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
            if (onRangeSelected != null) confirmSelection()
            else if (stillOpen()) selected()?.let { range ->
                remember(range)
                panel?.press(range, history, rangeConfirmed = true, onAccepted = dialog::dismiss)
            }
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
                val anchor = MessageSniffer.reportAnchor(talker)
                val source = withContext(Dispatchers.IO) { ReplyDatabaseHistory.reportHistory(anchor) }
                if (!stillOpen()) return@launch
                if (onRangeSelected == null) {
                    panel = ReportPanel(activity, talker, source.account, scope, ::stillOpen).also { it.watch(group) }
                }
                history = source
                updateControls()
                selectionHint()
            } catch (e: CancellationException) { throw e }
            catch (e: ChatHistoryUnavailable) { status.text = e.message }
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
        val available = history?.total ?: return
        val range = selected()
        status.text = when {
            range == null -> "请输入 1–5000 的整数。"
            range.actual(available) < ReportAnalyzer.MIN_MESSAGES ->
                "本次范围共 ${range.actual(available)} 条。少于 ${ReportAnalyzer.MIN_MESSAGES} 条可分析消息时将保存数据不足说明。"
            else -> "本次范围共 ${range.actual(available)} 条，分析其中的文字、引用回复和语音。语音只读取已有转写。"
        }
    }

    private fun updateControls() {
        val available = history?.total
        val editable = available != null
        for ((buttonKey, button) in buttons) {
            val range = ReportRange.fixed.firstOrNull { it.key == buttonKey } ?: custom()
            button.text = when {
                available == null -> range?.title ?: "自定义…"
                range != null -> range.optionLabel(available)
                else -> "自定义…（1–5000，聊天记录共 $available 条）"
            }
            button.isEnabled = editable
        }
        field.visibility = if (buttons.getValue("custom").isChecked) View.VISIBLE else View.GONE
        field.isEnabled = editable
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply {
            isEnabled = available != null && selected() != null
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

    companion object {
        private const val RANGE_KEY = "report_range"
        private const val CUSTOM_KEY = "report_range_custom"

        private fun savedCustom(prefs: SharedPreferences) =
            prefs.getInt(CUSTOM_KEY, 100).takeIf { it in 1..5000 } ?: 100

        fun savedRange(prefs: SharedPreferences) = ReportRange.restore(prefs.getString(RANGE_KEY, null), savedCustom(prefs))
    }
}
