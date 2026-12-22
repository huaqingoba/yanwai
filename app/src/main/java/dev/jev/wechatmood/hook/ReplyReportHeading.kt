package dev.jev.wechatmood.hook

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.text.Layout
import android.text.TextPaint
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import dev.jev.wechatmood.report.ReportPhase
import kotlin.math.ceil

/** The heading stays outside the page host; every action remains usable during background work. */
internal class ReplyReportHeading(
    context: Context, private val theme: ReplyTheme,
    onStyle: () -> Unit, onProfile: () -> Unit, onReport: () -> Unit,
    onHistory: () -> Unit, onMore: () -> Unit, onClose: () -> Unit, onOpenApp: () -> Unit,
) : LinearLayout(context) {
    private var unread = false
    private var generating = false
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = theme.error }
    private val badge = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = theme.accent }
    private val badgeText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = theme.onAccent
        textAlign = Paint.Align.CENTER
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 8f, resources.displayMetrics)
    }
    private val title = theme.label("帮我回", 18f, bold = true).apply {
        isAccessibilityHeading = true
        setSingleLine(true)
        contentDescription = "帮我回，长按打开言外"
        // 长按标题直达言外 App；点击仍无动作，避免误触改版。
        setOnLongClickListener { onOpenApp(); true }
    }
    private val style = button("口吻", onStyle)
    private val profile = button("档案", onProfile)
    private val report = button("报告", onReport)
    private val history = button("历史", onHistory)
    private val more = button("更多", onMore)
    private val close = button("关闭", onClose).apply { contentDescription = "关闭面板" }
    private val actions = listOf(style, profile, report, history, more, close)

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isBaselineAligned = false
        addView(title, LayoutParams(0, -2, 1f))
        actions.forEach { addView(it, LayoutParams(-2, theme.dp(38)).apply { marginStart = theme.dp(4) }) }
    }

    fun setMomentsOnly(enabled: Boolean) {
        if (!enabled) return
        title.text = "帮我评论"
        title.contentDescription = "帮我评论，长按打开言外"
        close.contentDescription = "关闭朋友圈评论面板"
    }

    private fun button(text: String, click: () -> Unit) = theme.action(text, quiet = true, onClick = click).apply {
        minimumWidth = theme.dp(36)
        minHeight = theme.dp(38)
        setSingleLine(true)
        setPadding(theme.dp(4), 0, theme.dp(4), 0)
        textSize = 13f
        tag = "reply_entry_$text"
    }

    fun showStatus(value: String?, hasUnread: Boolean, detail: String?, isBusy: Boolean = false) {
        generating = isBusy || value == ReportPhase.ACTIVE.name
        unread = hasUnread
        report.contentDescription = listOfNotNull("关系报告", "生成中".takeIf { generating }, detail,
            "有未读报告".takeIf { unread }).joinToString("，")
        // Keep the report entry enabled: it opens the progress page during submission too.
        invalidate()
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (generating) {
            val half = badgeText.measureText("生成中") / 2f + theme.dp(3)
            val center = report.right - half
            // Overlay the lower right edge. Neither indicator takes part in measure/layout,
            // so all six labels keep their shared padding, height and centered baseline.
            val bottom = report.bottom.toFloat()
            val top = bottom - maxOf(theme.dp(11).toFloat(), badgeText.fontSpacing)
            canvas.drawRoundRect(center - half, top, center + half, bottom, theme.dp(3).toFloat(), theme.dp(3).toFloat(), badge)
            val baseline = (top + bottom - badgeText.fontMetrics.ascent - badgeText.fontMetrics.descent) / 2f
            canvas.drawText("生成中", center, baseline, badgeText)
        }
        if (unread) {
            val radius = theme.dp(3).toFloat()
            canvas.drawCircle(report.right - radius, report.top + radius, radius, dot)
        }
    }

    private fun TextView.widthFor(label: CharSequence, sizeSp: Float): Int {
        val candidate = TextPaint(paint).apply {
            textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sizeSp, resources.displayMetrics)
        }
        return maxOf(minimumWidth, ceil(Layout.getDesiredWidth(label, candidate)).toInt() + compoundPaddingLeft + compoundPaddingRight)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val available = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) Int.MAX_VALUE
            else MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        val format = ReportHeadingFormat.fitting(available) { candidate ->
            title.widthFor(title.text, candidate.titleSp) + actions.sumOf {
                it.widthFor(if (it === close) candidate.close else it.text, candidate.actionSp) + theme.dp(4)
            }
        }
        title.textSize = format.titleSp
        actions.forEach { it.textSize = format.actionSp }
        close.text = format.close
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

/** Shrink type before replacing the close label. Touch targets never fall below 36dp. */
internal enum class ReportHeadingFormat(val titleSp: Float, val actionSp: Float, val close: String) {
    FULL(18f, 13f, "关闭"),
    COMPACT(16f, 12f, "关闭"),
    SMALL(14f, 11f, "关闭"),
    ICON_CLOSE(14f, 11f, "×");

    companion object {
        fun fitting(available: Int, width: (ReportHeadingFormat) -> Int) =
            entries.firstOrNull { width(it) <= available } ?: ICON_CLOSE
    }
}
