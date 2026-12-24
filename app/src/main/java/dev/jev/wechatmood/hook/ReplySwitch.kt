package dev.jev.wechatmood.hook

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.Switch
import androidx.core.view.ViewCompat
import kotlin.math.ceil
import kotlin.math.roundToInt

/** Keeps Switch interaction/accessibility, without depending on the host's widget drawables. */
internal class ReplySwitch(context: Context, private val theme: ReplyTheme, label: CharSequence,
    private val compact: Boolean = false) : Switch(context) {
    val label: String = label.toString().replace('\n', ' ').replace('\r', ' ')
    private val metrics = ReplySwitchGeometry.metrics(compact, resources.displayMetrics.density)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val labelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP,
            if (compact) 12f else 14f, resources.displayMetrics)
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }
    private val labelMetrics = Paint.FontMetrics().also { labelPaint.getFontMetrics(it) }
    private val stroke = resources.displayMetrics.density.coerceAtLeast(1f)
    private val offTrackColor = ReplySwitchColors.offTrack(theme.soft, theme.muted)
    private var fittedLabel = ""
    private var fraction = 0f
    private var animator: ValueAnimator? = null
    // CompoundButton/Switch constructors can call the overridden setters before our fields exist.
    private var initialized = false

    init {
        showText = false
        thumbDrawable = null
        trackDrawable = null
        buttonDrawable = null
        backgroundTintList = null
        background = null
        stateListAnimator = null
        text = this.label // Retain the full label in the inherited accessibility node.
        contentDescription = this.label
        isFocusable = true
        isClickable = true
        val horizontal = theme.dp(if (compact) 6 else 4)
        setPadding(horizontal, 0, horizontal, 0)
        fraction = ReplySwitchGeometry.fraction(isChecked)
        alpha = if (isEnabled) 1f else .45f
        initialized = true
        updateStateDescription()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val labelWidth = ceil(labelPaint.measureText(label).toDouble()).toInt()
            .coerceAtMost(theme.dp(220))
        val desiredWidth = paddingLeft + paddingRight + labelWidth + metrics.gap + metrics.trackWidth
        setMeasuredDimension(resolveSize(desiredWidth, widthMeasureSpec),
            resolveSize(theme.dp(if (compact) 40 else 48), heightMeasureSpec))
        val available = ReplySwitchGeometry.labelWidth(measuredWidth, paddingLeft, paddingRight, metrics)
        fittedLabel = TextUtils.ellipsize(label, labelPaint, available.toFloat(), TextUtils.TruncateAt.END).toString()
    }

    override fun onDraw(canvas: Canvas) {
        val centerY = (paddingTop + height - paddingBottom) / 2f
        labelPaint.color = if (isEnabled) theme.ink else theme.muted
        canvas.drawText(fittedLabel, paddingLeft.toFloat(),
            centerY - (labelMetrics.ascent + labelMetrics.descent) / 2f, labelPaint)

        val trackLeft = width - paddingRight - metrics.trackWidth
        val left = trackLeft.toFloat()
        val right = (width - paddingRight).toFloat()
        val top = centerY - metrics.trackHeight / 2f
        val bottom = centerY + metrics.trackHeight / 2f
        val radius = metrics.trackHeight / 2f
        val halfStroke = stroke / 2f

        paint.style = Paint.Style.FILL
        paint.color = dev.jev.wechatmood.core.PanelColor.mix(offTrackColor, theme.accent, fraction)
        canvas.drawRoundRect(left, top, right, bottom, radius, radius, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = stroke
        paint.color = dev.jev.wechatmood.core.PanelColor.mix(theme.muted, theme.accent, fraction)
        canvas.drawRoundRect(left + halfStroke, top + halfStroke, right - halfStroke, bottom - halfStroke,
            radius - halfStroke, radius - halfStroke, paint)

        val thumbX = ReplySwitchGeometry.thumbCenterX(trackLeft, metrics, fraction)
        val thumbRadius = metrics.thumbDiameter / 2f
        paint.style = Paint.Style.FILL
        paint.color = dev.jev.wechatmood.core.PanelColor.mix(theme.card, theme.onAccent, fraction)
        canvas.drawCircle(thumbX, centerY, thumbRadius, paint)
        if (fraction < 1f) {
            paint.style = Paint.Style.STROKE
            paint.color = dev.jev.wechatmood.core.PanelColor.alpha(theme.muted, 1f - fraction)
            canvas.drawCircle(thumbX, centerY, thumbRadius - halfStroke, paint)
        }
    }

    override fun setChecked(checked: Boolean) {
        val previous = isChecked
        super.setChecked(checked)
        if (!initialized) return
        // Stop the platform's separate thumb animator; only our fraction drives the visible switch.
        super.jumpDrawablesToCurrentState()
        if (previous == isChecked) return
        updateStateDescription()
        val target = ReplySwitchGeometry.fraction(isChecked)
        animator?.cancel()
        animator = null
        if (!isAttachedToWindow || !isLaidOut || !isEnabled || !ValueAnimator.areAnimatorsEnabled() || fraction == target) {
            snapToState()
            return
        }
        animator = ValueAnimator.ofFloat(fraction, target).apply {
            duration = 160L
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener {
                fraction = (it.animatedValue as Float).coerceIn(0f, 1f)
                invalidate()
            }
            start()
        }
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        if (!initialized) return
        if (!enabled) snapToState()
        alpha = if (enabled) 1f else .45f
        invalidate()
    }

    override fun jumpDrawablesToCurrentState() {
        super.jumpDrawablesToCurrentState()
        if (initialized) snapToState()
    }

    override fun onDetachedFromWindow() {
        snapToState()
        super.onDetachedFromWindow()
    }

    private fun snapToState() {
        animator?.cancel()
        animator = null
        fraction = ReplySwitchGeometry.fraction(isChecked)
        invalidate()
    }

    private fun updateStateDescription() {
        ViewCompat.setStateDescription(this, if (isChecked) "已开启" else "已关闭")
    }
}

/** Pixel geometry is independent of Android so density/endpoint regressions can run on the JVM. */
internal object ReplySwitchGeometry {
    data class Metrics(val trackWidth: Int, val trackHeight: Int, val thumbDiameter: Int, val inset: Int, val gap: Int) {
        val travel: Int get() = trackWidth - 2 * inset - thumbDiameter
    }

    fun metrics(compact: Boolean, density: Float): Metrics {
        fun dp(value: Int) = (value * density).roundToInt()
        return Metrics(dp(if (compact) 34 else 46), dp(if (compact) 20 else 28),
            dp(if (compact) 14 else 22), dp(3), dp(10))
    }

    fun thumbCenterX(trackLeft: Int, metrics: Metrics, fraction: Float): Float =
        trackLeft + metrics.inset + metrics.thumbDiameter / 2f + metrics.travel * fraction.coerceIn(0f, 1f)

    fun fraction(checked: Boolean): Float = if (checked) 1f else 0f

    fun labelWidth(width: Int, paddingLeft: Int, paddingRight: Int, metrics: Metrics): Int =
        (width - paddingLeft - paddingRight - metrics.gap - metrics.trackWidth).coerceAtLeast(0)
}

internal object ReplySwitchColors {
    fun offTrack(soft: Int, muted: Int): Int = dev.jev.wechatmood.core.PanelColor.mix(soft, muted, .35f)
}
