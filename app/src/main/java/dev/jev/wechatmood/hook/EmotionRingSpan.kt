package dev.jev.wechatmood.hook

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.text.style.ReplacementSpan
import dev.jev.wechatmood.core.EmotionIndicator
import kotlin.math.ceil
import kotlin.math.max

/** One atomic inline chip, so Android can wrap between emotions, never inside a ring. */
class EmotionRingSpan(private var emotion: EmotionIndicator, private val density: Float,
    availableWidth: Int = Int.MAX_VALUE) : ReplacementSpan() {
    private val maxWidth = availableWidth.coerceAtLeast(1).toFloat()
    private val label = Paint()
    private val number = Paint()
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val baseMetrics = Paint.FontMetrics()
    private val labelMetrics = Paint.FontMetrics()
    private val numberMetrics = Paint.FontMetrics()
    private var diameter = 0f
    private var labelWidth = 0f
    private var stacked = false
    private var chipWidth = 0f
    private var extraHeight = 0f

    fun update(value: EmotionIndicator) {
        require(value.label == emotion.label) // Label/slot width stays fixed on probability-only changes.
        emotion = value
    }
    private fun prepare(paint: Paint) {
        label.set(paint)
        label.textSize *= 0.8f; label.color = emotion.color
        labelWidth = label.measureText(emotion.label)
        if (labelWidth > maxWidth) {
            label.textSize *= maxWidth / labelWidth
            labelWidth = label.measureText(emotion.label)
        }
        number.set(paint)
        number.textSize *= 0.65f
        diameter = max(24f * density, number.measureText("100%") + 6f * density).coerceAtMost(maxWidth)
        stacked = diameter + 3f * density + labelWidth > maxWidth
        chipWidth = if (stacked) max(diameter, labelWidth) else diameter + 3f * density + labelWidth
        paint.getFontMetrics(baseMetrics)
        label.getFontMetrics(labelMetrics)
        extraHeight = if (stacked) labelMetrics.descent - labelMetrics.ascent + 3f * density else 0f
    }

    override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
        prepare(paint)
        val height = max(diameter + extraHeight, baseMetrics.descent - baseMetrics.ascent) + 4f * density
        val center = (baseMetrics.ascent + baseMetrics.descent) / 2f
        fm?.apply {
            ascent = kotlin.math.floor(center - height / 2f).toInt()
            descent = ceil(center + height / 2f).toInt()
            top = ascent; bottom = descent; leading = 0
        }
        return ceil(chipWidth).toInt()
    }

    override fun draw(canvas: Canvas, text: CharSequence, start: Int, end: Int, x: Float,
        top: Int, y: Int, bottom: Int, paint: Paint) {
        prepare(paint)
        val centerY = y + (baseMetrics.ascent + baseMetrics.descent) / 2f - extraHeight / 2f
        val centerX = x + if (stacked) chipWidth / 2f else diameter / 2f
        val stroke = (2f * density).coerceAtMost(diameter / 4)
        rect.set(centerX - diameter / 2 + stroke / 2, centerY - diameter / 2 + stroke / 2,
            centerX + diameter / 2 - stroke / 2, centerY + diameter / 2 - stroke / 2)
        ring.style = Paint.Style.STROKE; ring.strokeWidth = stroke; ring.color = 0x446E7B89
        canvas.drawOval(rect, ring)
        ring.color = emotion.color
        // Display weight (including qualitative priors), never elapsed analysis progress.
        if (emotion.probability > 0) canvas.drawArc(rect, -90f, (emotion.probability * 360).toFloat(), false, ring)
        val numberWidth = number.measureText("100%")
        if (numberWidth > diameter - 2 * stroke) number.textSize *= (diameter - 2 * stroke) / numberWidth
        number.getFontMetrics(numberMetrics)
        canvas.drawText(emotion.percent, centerX - number.measureText(emotion.percent) / 2,
            centerY - (numberMetrics.ascent + numberMetrics.descent) / 2, number)
        if (stacked) canvas.drawText(emotion.label, centerX - labelWidth / 2,
            centerY + diameter / 2 + 3f * density - labelMetrics.ascent, label)
        else canvas.drawText(emotion.label, x + diameter + 3f * density,
            centerY - (labelMetrics.ascent + labelMetrics.descent) / 2, label)
    }
}
