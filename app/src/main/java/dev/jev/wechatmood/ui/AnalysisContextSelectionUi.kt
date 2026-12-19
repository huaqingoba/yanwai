package dev.jev.wechatmood.ui

import android.app.Activity
import android.app.AlertDialog
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.PopupMenu
import androidx.core.widget.doAfterTextChanged
import dev.jev.wechatmood.hook.AppDialog
import dev.jev.wechatmood.core.AnalysisSettings

internal object AnalysisContextSelectionUi {
    val OPTIONS = listOf(0, 10, 30, 50)

    fun label(direction: String, count: Int) = "$direction $count 条"

    fun show(activity: Activity, anchor: View, direction: String, current: Int, select: (Int) -> Unit) {
        PopupMenu(activity, anchor).apply {
            OPTIONS.forEach { count ->
                menu.add(0, count, count, if (count == 0) "0 条（不选${direction}上下文）" else "$count 条")
                    .isChecked = count == current
            }
            menu.add(0, -1, 101, "自定义…").isChecked = current !in OPTIONS
            menu.setGroupCheckable(0, true, true)
            setOnMenuItemClickListener { item ->
                if (item.itemId == -1) customDialog(activity, direction, current, select)
                else select(item.itemId.coerceIn(0, AnalysisSettings.MAX_CONTEXT_COUNT))
                true
            }
        }.show()
    }

    private fun customDialog(activity: Activity, direction: String, current: Int, select: (Int) -> Unit) {
        val style = AppDialog.forHost(activity) ?: AppDialog(activity)
        val input = EditText(activity).apply {
            style.input(this)
            inputType = InputType.TYPE_CLASS_NUMBER
            setSingleLine(true)
            isSaveEnabled = false
            hint = "0–${AnalysisSettings.MAX_CONTEXT_COUNT}"
            contentDescription = "分析${direction}上下文条数，0 到 ${AnalysisSettings.MAX_CONTEXT_COUNT}"
            setText(current.toString())
            selectAll()
        }
        val dialog = style.builder().setTitle("自定义分析${direction}上下文条数").setView(input)
            .setNegativeButton("取消", null).setPositiveButton("确定", null).show()
        input.doAfterTextChanged { text ->
            val valid = text.toString().trim().toIntOrNull()
                ?.takeIf { it in 0..AnalysisSettings.MAX_CONTEXT_COUNT }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = valid != null
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val count = input.text.toString().trim().toIntOrNull()
                ?.takeIf { it in 0..AnalysisSettings.MAX_CONTEXT_COUNT }
            if (count == null) input.error = "请输入 0–${AnalysisSettings.MAX_CONTEXT_COUNT}"
            else { select(count); dialog.dismiss() }
        }
        input.requestFocus()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
    }
}
