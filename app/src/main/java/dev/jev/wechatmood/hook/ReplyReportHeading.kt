package dev.jev.wechatmood.hook

import android.content.Context
import android.text.Layout
import android.text.TextPaint
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.TextView
import dev.jev.wechatmood.report.ReportRange
import kotlin.math.ceil

/** Measure against the drawer's inner width, including the current font scale and range label. */
internal class ReplyReportHeading(
    context: Context, private val theme: ReplyTheme, initial: ReportRange,
    onGenerate: (ReportRange) -> Unit, onChoose: (ReportRange, (ReportRange) -> Unit) -> Unit,
    onHistory: () -> Unit, onClose: () -> Unit,
) : LinearLayout(context) {
    private var selection = initial
    private val title = theme.label("帮我回", 18f, bold = true).apply { isAccessibilityHeading = true }
    private val titlePaint = TextPaint(title.paint)
    private val generate = button("生成报告") { onGenerate(selection) }.apply { contentDescription = "生成关系报告" }
    private val range = button("") { onChoose(selection, ::showRange) }.apply { setTextColor(theme.muted) }
    private val history = button("历史", onHistory).apply {
        setTextColor(theme.muted)
        contentDescription = "本对话历史报告"
    }
    private val close = theme.action("关闭", quiet = true, onClick = onClose).apply { contentDescription = "关闭" }
    private val items = listOf(title, generate, range, history, close)
    private var format: ReportHeadingFormat? = null

    init {
        orientation = HORIZONTAL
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

    private fun TextView.widthFor(label: CharSequence, textPaint: TextPaint = paint) =
        maxOf(minimumWidth, ceil(Layout.getDesiredWidth(label, textPaint)).toInt() + compoundPaddingLeft + compoundPaddingRight)

    private fun closeWidth(format: ReportHeadingFormat) =
        maxOf(theme.dp(if (format.close == "关闭") 56 else 44), close.widthFor(format.close))

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val available = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) Int.MAX_VALUE
            else MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        val next = ReportHeadingFormat.fitting(available) { candidate ->
            titlePaint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, candidate.titleSp, resources.displayMetrics)
            title.widthFor(title.text, titlePaint) + generate.widthFor(candidate.generate) +
                range.widthFor(candidate.rangeLabel(selection)) + history.widthFor(history.text) + closeWidth(candidate)
        }
        val rangeLabel = next.rangeLabel(selection)
        if (format != next || range.text != rangeLabel) {
            format = next
            title.textSize = next.titleSp
            generate.text = next.generate
            range.text = rangeLabel
            close.text = next.close
            for (view in items) {
                val params = view.layoutParams as LayoutParams
                // At large font scales each action keeps a share of the row and can wrap within it.
                params.weight = when {
                    next == ReportHeadingFormat.SHORT -> view.widthFor(view.text).coerceAtLeast(theme.dp(44)).toFloat()
                    view === title -> 1f
                    else -> 0f
                }
                params.width = when {
                    params.weight > 0f -> 0
                    view === close -> closeWidth(next)
                    else -> WRAP_CONTENT
                }
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

internal enum class ReportHeadingFormat(val titleSp: Float, val generate: String, val close: String) {
    FULL(18f, "生成报告", "关闭"),
    NARROW(16f, "生成报告", "关闭"),
    ICON_CLOSE(16f, "生成报告", "×"),
    SHORT(16f, "生成", "×");

    fun rangeLabel(range: ReportRange) = when (this) {
        FULL -> "范围:${range.shortLabel} ▾"
        SHORT -> "${range.shortLabel}▾"
        else -> "范围:${range.shortLabel}▾"
    }

    companion object {
        fun fitting(available: Int, width: (ReportHeadingFormat) -> Int) =
            entries.firstOrNull { width(it) <= available } ?: SHORT
    }
}
