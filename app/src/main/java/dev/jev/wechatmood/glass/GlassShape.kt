package dev.jev.wechatmood.glass

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader

/** The clip, rim and native shadow all use this same G2 corner profile. */
internal object GlassShape {
    fun build(path: Path, box: RectF, requestedRadius: Float) {
        val r = GlassMaterial.radius(box.width(), box.height(), requestedRadius)
        path.rewind()
        path.moveTo(box.left + r, box.top)
        path.lineTo(box.right - r, box.top)
        corner(path, box.right - r, box.top, r, 0)
        path.lineTo(box.right, box.bottom - r)
        corner(path, box.right - r, box.bottom - r, r, 1)
        path.lineTo(box.left + r, box.bottom)
        corner(path, box.left, box.bottom - r, r, 2)
        path.lineTo(box.left, box.top + r)
        corner(path, box.left, box.top, r, 3)
        path.close()
    }

    private data class Point(val x: Float, val y: Float)
    private fun corner(path: Path, left: Float, top: Float, radius: Float, rotation: Int) {
        val midX = GlassMaterial.MID_X
        val midY = GlassMaterial.MID_Y
        fun map(point: Point): Point = when (rotation) {
            1 -> Point(1f - point.y, point.x)
            2 -> Point(1f - point.x, 1f - point.y)
            3 -> Point(point.y, 1f - point.x)
            else -> point
        }
        fun put(point: Point) = map(point).let { Point(left + it.x * radius, top + it.y * radius) }
        val start = put(Point(0f, 0f))
        val shoulder = put(Point(midX, midY))
        val end = put(Point(1f, 1f))
        val firstControl = put(Point(GlassMaterial.SHOULDER, 0f))
        val firstFinish = put(Point(GlassMaterial.MID_CONTROL_X, GlassMaterial.MID_CONTROL_Y))
        val secondStart = put(Point(GlassMaterial.SECOND_CONTROL_X, GlassMaterial.SECOND_CONTROL_Y))
        val secondFinish = put(Point(1f, GlassMaterial.SIDE_CONTROL))
        path.lineTo(start.x, start.y)
        path.cubicTo(firstControl.x, firstControl.y, firstFinish.x, firstFinish.y, shoulder.x, shoulder.y)
        path.cubicTo(secondStart.x, secondStart.y, secondFinish.x, secondFinish.y, end.x, end.y)
    }
}

/** Directional bevel/rim drawn under content. Rebuilt only on geometry or palette changes. */
internal class GlassEdges {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val inset = RectF()
    private val rim = Path()
    private val inner = Path()
    private var lastWidth = -1f
    private var lastHeight = -1f
    private var lastRadius = -1f
    private var lastDensity = -1f
    private var lastDark = false
    private var lastLiquid = false
    private var highlight: Shader? = null
    private var glint: Shader? = null

    fun draw(canvas: Canvas, width: Float, height: Float, radius: Float, density: Float, dark: Boolean,
        alphaScale: Float = 1f, liquid: Boolean = false) {
        if (width <= 0 || height <= 0 || alphaScale <= 0f) return
        val alpha = alphaScale.coerceIn(0f, 1f)
        if (width != lastWidth || height != lastHeight || radius != lastRadius || density != lastDensity ||
            dark != lastDark || liquid != lastLiquid) {
            lastWidth = width; lastHeight = height; lastRadius = radius; lastDensity = density; lastDark = dark
            lastLiquid = liquid
            inset.set(density * .5f, density * .5f, width - density * .5f, height - density * .5f)
            GlassShape.build(rim, inset, radius)
            inset.inset(density * 1.4f, density * 1.4f)
            GlassShape.build(inner, inset, (radius - density * 1.4f).coerceAtLeast(0f))
            highlight = LinearGradient(0f, 0f, width * .4f, height,
                if (liquid) intArrayOf(0x78FFFFFF, 0x20FFFFFF, 0x42FFFFFF) else
                    intArrayOf(if (dark) 0x83FFFFFF.toInt() else 0xE6FFFFFF.toInt(),
                    if (dark) 0x16D7FFF1 else 0x29698480, if (dark) 0x43CBF1E7 else 0x83FFFFFF.toInt()),
                floatArrayOf(0f, .55f, 1f), Shader.TileMode.CLAMP)
            glint = LinearGradient(0f, 0f, width * .55f, height.coerceAtMost(density * 72),
                if (dark) 0x12FFFFFF else 0x39FFFFFF, Color.TRANSPARENT, Shader.TileMode.CLAMP)
        }
        paint.alpha = (255 * alpha + .5f).toInt() // Do not retain the last frame's inner-line alpha.
        if (!liquid) {
            paint.style = Paint.Style.FILL; paint.shader = glint
            canvas.drawPath(rim, paint)
        }
        if (liquid) {
            // A soft white band just inside the rim approximates WeKit's BloomStroke.
            paint.shader = null
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = density * 2.4f
            paint.color = 0x1AFFFFFF
            paint.alpha = ((paint.color ushr 24) * alpha + .5f).toInt()
            canvas.drawPath(inner, paint)
        }
        paint.alpha = (255 * alpha + .5f).toInt()
        paint.style = Paint.Style.STROKE; paint.strokeWidth = density
        paint.shader = highlight
        canvas.drawPath(rim, paint)
        paint.shader = null
        if (!liquid) {
            paint.strokeWidth = density * .65f
            paint.color = if (dark) 0x0EFFFFFF else 0x220A4037
            paint.alpha = ((paint.color ushr 24) * alpha + .5f).toInt()
            canvas.drawPath(inner, paint)
        }
        paint.style = Paint.Style.FILL
    }
}
