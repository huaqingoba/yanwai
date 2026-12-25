package dev.jev.wechatmood.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import dev.jev.wechatmood.core.PanelBlur
import dev.jev.wechatmood.core.PanelStyleSettings
import dev.jev.wechatmood.hook.ReplyPalette
import kotlin.math.ceil

class PanelAppearancePreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val panel = RectF()
    private val clip = Path()
    private var source: Bitmap? = null
    private var blurred: Bitmap? = null
    private var blurredValue = -1
    private var style = PanelStyleSettings.DEFAULT
    private val density = resources.displayMetrics.density

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (source == null) createSource(width, height)
        prepareBlur()
    }

    fun setStyle(value: PanelStyleSettings) {
        style = value.normalized
        prepareBlur()
        invalidate()
    }

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        super.onSizeChanged(width, height, oldWidth, oldHeight)
        source?.recycle()
        blurred?.recycle()
        source = null
        blurred = null
        blurredValue = -1
        createSource(width, height)
        prepareBlur()
    }

    private fun createSource(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val scale = minOf(1f, 480f / width)
        val bitmapWidth = ceil(width * scale).toInt().coerceAtLeast(1)
        val bitmapHeight = ceil(height * scale).toInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(bitmapWidth, bitmapHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.scale(bitmapWidth / width.toFloat(), bitmapHeight / height.toFloat())
        canvas.drawColor(Color.rgb(19, 31, 35))
        paint.shader = android.graphics.LinearGradient(0f, 0f, width.toFloat(), height.toFloat(),
            Color.rgb(35, 73, 75), Color.rgb(34, 42, 64), android.graphics.Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
        paint.shader = null
        val avatarColors = intArrayOf(0xFFE6B69A.toInt(), 0xFF91B6A1.toInt(), 0xFFC3A5D5.toInt())
        val rows = 4
        for (index in 0 until rows) {
            val top = height * (.12f + index * .19f)
            paint.color = avatarColors[index % avatarColors.size]
            canvas.drawCircle(width * .09f, top + height * .045f, height * .026f, paint)
            paint.color = if (index % 2 == 0) 0xFF42615D.toInt() else 0xFF53627A.toInt()
            val left = if (index % 2 == 0) width * .17f else width * .37f
            val right = if (index % 2 == 0) width * .64f else width * .84f
            canvas.drawRoundRect(left, top, right, top + height * .095f, height * .025f, height * .025f, paint)
            paint.color = 0x99FFFFFF.toInt()
            canvas.drawRoundRect(left + width * .025f, top + height * .025f,
                left + (right - left) * .62f, top + height * .038f, height * .006f, height * .006f, paint)
        }
        source = bitmap
    }

    private fun prepareBlur() {
        val input = source ?: return
        if (blurredValue == style.blur && blurred != null) return
        blurred?.recycle()
        val scale = input.width.toFloat() / width.coerceAtLeast(1)
        val radius = PanelBlur.radius(style.blurSigmaDp * density, scale)
        val pixels = IntArray(input.width * input.height)
        input.getPixels(pixels, 0, input.width, 0, 0, input.width, input.height)
        blurred = Bitmap.createBitmap(PanelBlur.boxBlur(pixels, input.width, input.height, radius),
            input.width, input.height, Bitmap.Config.ARGB_8888)
        blurredValue = style.blur
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val image = source ?: return
        val imageBounds = RectF(0f, 0f, width.toFloat(), height.toFloat())
        paint.alpha = 255
        canvas.drawBitmap(image, null, imageBounds, paint)
        val left = width * .08f
        val top = height * .34f
        val right = width * .92f
        val bottom = height * .94f
        panel.set(left, top, right, bottom)
        paint.shader = null
        val radius = 24f * density
        clip.reset()
        clip.addRoundRect(panel, radius, radius, Path.Direction.CW)
        val checkpoint = canvas.save()
        canvas.clipPath(clip)
        blurred?.let { canvas.drawBitmap(it, null, imageBounds, paint) }
        // Same order as the drawer: local blur followed by one uniform surface tint.
        if (style.surfaceAlpha > 0f) {
            paint.color = ReplyPalette(resources.configuration.uiMode).dialogSurface
            paint.alpha = (style.surfaceAlpha * 255f + .5f).toInt()
            canvas.drawRoundRect(panel, radius, radius, paint)
        }
        paint.alpha = 255
        canvas.restoreToCount(checkpoint)
        paint.style = Paint.Style.FILL
        paint.color = 0xFF365348.toInt()
        for (index in 0..2) {
            val rowTop = top + height * (.15f + index * .14f)
            val rowWidth = width * if (index == 1) .42f else .61f
            canvas.drawRoundRect(left + width * .055f, rowTop,
                left + width * .055f + rowWidth, rowTop + height * .035f,
                height * .018f, height * .018f, paint)
        }
        paint.color = 0xFF6E8E7D.toInt()
        canvas.drawRoundRect(left + width * .055f, bottom - height * .12f,
            left + width * .4f, bottom - height * .075f, height * .02f, height * .02f, paint)
    }

    override fun onDetachedFromWindow() {
        source?.recycle()
        blurred?.recycle()
        source = null
        blurred = null
        blurredValue = -1
        super.onDetachedFromWindow()
    }
}
