package dev.jev.wechatmood.hook

import android.content.Context
import android.text.Layout
import android.text.TextPaint
import android.util.TypedValue
import android.widget.FrameLayout
import android.widget.TextView
import dev.jev.wechatmood.reply.ReplyKnowledgeMode

/** Uses the actual third of the row, including font scale, before shortening the prefix. */
internal class ReplyKnowledgePicker(context: Context, private val theme: ReplyTheme, click: () -> Unit) : FrameLayout(context) {
    val button: TextView = theme.action("知识库 读取中 ▾", onClick = click).apply {
        minHeight = theme.dp(38)
        setSingleLine(true)
        setPadding(theme.dp(3), 0, theme.dp(3), 0)
        isEnabled = false
    }
    private var label = "读取中"

    init { addView(button, LayoutParams(-1, theme.dp(38))) }

    fun showMode(mode: ReplyKnowledgeMode?) {
        label = mode?.label ?: "重试"
        button.isEnabled = true
        button.contentDescription = "知识库全局档位，当前$label，适用于所有聊天"
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val available = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) Int.MAX_VALUE
            else MeasureSpec.getSize(widthMeasureSpec) - button.compoundPaddingLeft - button.compoundPaddingRight
        fun fits(text: String, size: Float): Boolean {
            val paint = TextPaint(button.paint).apply {
                textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, size, resources.displayMetrics)
            }
            return Layout.getDesiredWidth(text, paint) <= available
        }
        val full = "知识库 $label ▾"
        val size = if (fits(full, 12f)) 12f else 11f
        button.text = if (fits(full, size)) full else "库：$label ▾"
        button.textSize = size
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
