package dev.jev.wechatmood.hook

import android.content.Context
import android.text.Layout
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.TextView
import dev.jev.wechatmood.report.ReportRange
import kotlin.math.ceil

/** Measure against the drawer's inner width, including the current font scale and range label. */
internal class ReplyReportHeading(
    context: Context, private val theme: ReplyTheme, initial: ReportRange,
    onGenerate: () -> Unit, onChoose: ((ReportRange) -> Unit) -> Unit, onHistory: () -> Unit, onClose: () -> Unit,
) : LinearLayout(context) {
    private val title = theme.label("帮我回", 18f, bold = true).apply { isAccessibilityHeading = true }
    private val fullTitleWidth = title.widthFor("帮我回")
    private val generate = button("生成报告", onGenerate).apply { contentDescription = "生成关系报告" }
    private val range = button("", { onChoose(::showRange) }).apply { setTextColor(theme.muted) }
    private val history = button("历史", onHistory).apply {
        setTextColor(theme.muted)
        contentDescription = "本对话历史报告"
    }
    private val close = theme.action("关闭", quiet = true, onClick = onClose).apply { contentDescription = "关闭" }
    private val items = listOf(title, generate, range, history, close)
    private var selection = initial
    private var compact: Boolean? = null

    init {
        gravity = Gravity.CENTER_VERTICAL
        isBaselineAligned = false
        items.forEach { addView(it, LayoutParams(WRAP_CONTENT, WRAP_CONTENT)) }
        showRange(initial)
    }

    private fun button(text: String, click: () -> Unit) = theme.action(text, quiet = true, onClick = click).apply {
        minimumWidth = theme.dp(44)
        setPadding(theme.dp(4), paddingTop, theme.dp(4), paddingBottom)
    }

    private fun showRange(value: ReportRange) {
        selection = value
        range.contentDescription = "选择聊天范围，当前${value.title}"
        requestLayout()
    }

    private fun TextView.widthFor(label: CharSequence) =
        maxOf(minimumWidth, ceil(Layout.getDesiredWidth(label, paint)).toInt() + paddingLeft + paddingRight)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val fullRange = "范围:${selection.shortLabel} ▾"
        val closeWidth = maxOf(theme.dp(56), close.widthFor("关闭"))
        val fullWidth = fullTitleWidth + generate.widthFor("生成报告") + range.widthFor(fullRange) +
            history.widthFor("历史") + closeWidth
        val narrow = MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED &&
            fullWidth > MeasureSpec.getSize(widthMeasureSpec)
        val rangeLabel = if (narrow) "${selection.shortLabel}▾" else fullRange
        if (compact != narrow || range.text != rangeLabel) {
            compact = narrow
            title.textSize = if (narrow) 16f else 18f
            generate.text = if (narrow) "生成" else "生成报告"
            range.text = rangeLabel
            close.text = if (narrow) "×" else "关闭"
            for (view in items) {
                val params = view.layoutParams as LayoutParams
                // At large font scales each action keeps a share of the row and can wrap within it.
                params.weight = when {
                    narrow -> view.widthFor(view.text).coerceAtLeast(theme.dp(44)).toFloat()
                    view === title -> 1f
                    else -> 0f
                }
                params.width = when {
                    params.weight > 0f -> 0
                    view === close -> closeWidth
                    else -> WRAP_CONTENT
                }
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
