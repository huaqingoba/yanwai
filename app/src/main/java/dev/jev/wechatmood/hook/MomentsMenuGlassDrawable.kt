package dev.jev.wechatmood.hook

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.view.View
import dev.jev.wechatmood.glass.LiquidGlassDrawable
import dev.jev.wechatmood.glass.GlassBackdrop

/** One full-size glass surface and its continuous cross divider behind both menu rows. */
internal class MomentsMenuGlassDrawable(
    private val glass: LiquidGlassDrawable,
    private val density: Float,
    private val radiusPx: Float,
    private val dividerColor: Int,
    private val geometry: () -> Geometry,
) : Drawable() {
    data class Geometry(val centerX: Float, val seamY: Float)

    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private var alpha = 255

    val hasBackdrop: Boolean get() = glass.hasBackdrop

    fun setBackdrop(backdrop: dev.jev.wechatmood.glass.GlassBackdrop?) {
        glass.setBackdrop(backdrop)
        invalidateSelf()
    }

    override fun onBoundsChange(bounds: Rect) {
        glass.setBounds(bounds)
    }

    override fun draw(canvas: Canvas) {
        glass.bounds = bounds
        glass.state = state
        glass.draw(canvas)

        val width = bounds.width().toFloat()
        val height = bounds.height().toFloat()
        if (width <= 0f || height <= 0f) return
        val cross = geometry()
        val inset = minOf(radiusPx, width / 2f, height / 2f).coerceAtLeast(density)
        line.color = dividerColor
        line.alpha = (android.graphics.Color.alpha(dividerColor) * alpha / 255).coerceIn(0, 255)
        line.strokeWidth = (density * .65f).coerceAtLeast(.8f)
        val checkpoint = canvas.save()
        canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
        val left = inset
        val right = width - inset
        val top = inset
        val bottom = height - inset
        if (right > left && cross.seamY in top..bottom) {
            canvas.drawLine(left, cross.seamY, right, cross.seamY, line)
        }
        if (bottom > top && cross.centerX in left..right) {
            canvas.drawLine(cross.centerX, top, cross.centerX, bottom, line)
        }
        canvas.restoreToCount(checkpoint)
    }

    override fun getOutline(outline: Outline) {
        glass.bounds = bounds
        glass.getOutline(outline)
    }

    override fun isStateful() = glass.isStateful
    override fun onStateChange(state: IntArray): Boolean {
        glass.state = state
        invalidateSelf()
        return true
    }

    override fun setAlpha(alpha: Int) {
        this.alpha = alpha.coerceIn(0, 255)
        glass.alpha = this.alpha
        invalidateSelf()
    }

    override fun getAlpha() = alpha
    override fun setColorFilter(colorFilter: ColorFilter?) {
        glass.colorFilter = colorFilter
        line.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Android")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** Removable frozen-snapshot binding for a popup-owned surface (unlike Activity-local scene views). */
internal class MomentsGlassBackdropBinding(
    private val target: View,
    private val source: View,
    private val drawable: LiquidGlassDrawable,
) : AutoCloseable {
    private var closed = false
    private var captureAttempts = 0
    private val capture: Runnable = Runnable {
        if (!closed && target.isAttachedToWindow && target.isShown) {
            val captured = GlassBackdrop.capture(source, target, excludeTarget = true)
            drawable.setBackdrop(captured)
            if (captured == null && (target.width <= 0 || target.height <= 0) &&
                captureAttempts++ < MAX_LAYOUT_RETRIES) {
                target.postOnAnimation(capture)
            } else captureAttempts = 0
        }
    }
    private val layoutListener = View.OnLayoutChangeListener { _, left, top, right, bottom,
        oldLeft, oldTop, oldRight, oldBottom ->
        if (left != oldLeft || top != oldTop || right != oldRight || bottom != oldBottom) request()
    }
    private val listener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) = request()
        override fun onViewDetachedFromWindow(view: View) {
            target.removeCallbacks(capture)
            drawable.setBackdrop(null)
        }
    }

    init {
        target.addOnAttachStateChangeListener(listener)
        target.addOnLayoutChangeListener(layoutListener)
        request()
    }

    fun request() {
        if (closed) return
        target.removeCallbacks(capture)
        target.postOnAnimation(capture)
    }

    override fun close() {
        if (closed) return
        closed = true
        target.removeCallbacks(capture)
        target.removeOnAttachStateChangeListener(listener)
        target.removeOnLayoutChangeListener(layoutListener)
        drawable.setBackdrop(null)
    }

    private companion object { const val MAX_LAYOUT_RETRIES = 8 }
}
