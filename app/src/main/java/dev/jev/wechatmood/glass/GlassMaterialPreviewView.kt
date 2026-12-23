package dev.jev.wechatmood.glass

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import dev.jev.wechatmood.core.GlassMaterialSettings

/** Small dependency-free preview used by the appearance page while values are dragged. */
internal class GlassMaterialPreviewView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : View(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val card = RectF()
    private var material = GlassMaterialSettings.DEFAULT

    init {
        contentDescription = "液态玻璃材质实时预览"
        minimumHeight = (164 * resources.displayMetrics.density).toInt()
    }

    fun setMaterial(value: GlassMaterialSettings) {
        material = value.normalized
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val density = resources.displayMetrics.density
        val w = width.toFloat()
        val h = height.toFloat()
        paint.shader = LinearGradient(0f, 0f, w, h, intArrayOf(0xFFB8D8FF.toInt(), 0xFFDFC8FF.toInt(), 0xFFB9F2D8.toInt()),
            null, Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, w, h, paint)
        paint.shader = null
        paint.color = 0x335A6EA8
        canvas.drawCircle(w * .16f, h * .28f, 38f * density, paint)
        paint.color = 0x3371B38D
        canvas.drawCircle(w * .84f, h * .76f, 48f * density, paint)
        card.set(18f * density, 18f * density, w - 18f * density, h - 18f * density)
        val radius = 24f * density
        val blur = material.blur / 300f
        val refraction = material.refraction / 200f
        val thickness = material.thickness / 200f
        val transparency = material.transparency / 100f
        val press = material.press / 200f
        val glow = (2f + blur * 8f + thickness * 3f) * density
        paint.style = Paint.Style.FILL
        paint.color = Color.argb((18f + blur * 72f).toInt().coerceIn(0, 100), 255, 255, 255)
        canvas.drawRoundRect(RectF(card.left - glow, card.top - glow, card.right + glow, card.bottom + glow),
            radius + glow, radius + glow, paint)
        val alpha = (material.backgroundOpacity / 250f * 180f * (1f - transparency * .35f))
            .toInt().coerceIn(0, 220)
        paint.color = Color.argb(alpha, 248, 253, 255)
        canvas.drawRoundRect(card, radius, radius, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = (1.5f + material.highlight / 100f * 2f + press * .75f) * density
        paint.color = Color.argb((80 + material.highlight / 200f * 150f).toInt().coerceIn(0, 255), 255, 255, 255)
        canvas.drawRoundRect(card, radius, radius, paint)
        val offset = density * (1f + refraction * 2f + thickness)
        if (material.dispersion) {
            paint.strokeWidth = density + refraction * density
            paint.color = 0x8896C7FF.toInt()
            canvas.drawRoundRect(RectF(card.left - offset, card.top, card.right - offset, card.bottom), radius, radius, paint)
            paint.color = 0x88FFB1D8.toInt()
            canvas.drawRoundRect(RectF(card.left + offset, card.top, card.right + offset, card.bottom), radius, radius, paint)
        } else if (refraction > 0f || thickness > 0f) {
            paint.strokeWidth = density
            paint.color = 0x6687A7C8
            canvas.drawRoundRect(RectF(card.left - offset * .5f, card.top, card.right - offset * .5f, card.bottom), radius, radius, paint)
        }
        paint.style = Paint.Style.FILL
        paint.shader = LinearGradient(card.left, card.top, card.right, card.bottom,
            0x66FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP)
        canvas.drawRoundRect(card, radius, radius, paint)
        paint.shader = null
        paint.color = 0xAA395065.toInt()
        paint.textSize = 16f * density
        canvas.drawText("言外 · Aura 液态玻璃", card.left + 18f * density, card.top + 34f * density, paint)
        paint.textSize = 12f * density
        canvas.drawText("拖动下方参数，预览会立即更新", card.left + 18f * density, card.top + 57f * density, paint)
    }
}
