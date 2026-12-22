package dev.jev.wechatmood.glass

import android.annotation.TargetApi
import android.content.res.ColorStateList
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.View

/** View material, also safe with an injected host Context: it uses no module resources. */
internal class LiquidGlassDrawable(
    private val dark: Boolean,
    private val density: Float,
    private var radius: Float,
    private var fills: ColorStateList,
    private var tintAlpha: Float = .84f,
    private var border: Int? = null,
    private val decorationOnly: Boolean = false,
    private val liquidLens: Boolean = false,
) : Drawable() {
    var owner: View? = null
    private val path = Path()
    private val box = RectF()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val edges = GlassEdges()
    private val matrix = Matrix()
    private val origin = IntArray(2)
    private val sceneOrigin = IntArray(2)
    private var frozen: GlassBackdrop? = null
    private var frame: GlassBackdrop? = null
    private var texture: BitmapShader? = null
    private var refraction: GlassRefraction? = null
    private var shaderAttempted = false
    private val lens = if (liquidLens) GlassLensShader() else null
    private var innerShadow: Shader? = null
    private var shadowHeight = 0f
    private var gradient: Shader? = null
    private var lastColor = 0
    private var lastHasBackdrop = false
    private var systemBlurActive = false
    private var backdropExpected = false
    private var backdropFrostColors: IntArray? = null
    private var backdropFrost: Shader? = null
    private var lastX = Float.NaN
    private var lastY = Float.NaN
    private var opacity = 255

    internal val hasBackdrop get() = frozen != null

    fun setBackdrop(value: GlassBackdrop?) {
        if (frozen === value) return
        val previous = frozen
        frozen = value
        if (value == null) {
            // Dropping the CPU backdrop must also release shader references to its pixels.
            frame = null
            texture = null
            lens?.release()
            if (refraction != null) {
                refraction = null
                shaderAttempted = false
            }
        }
        previous?.recycle()
        invalidateSelf()
    }

    fun setSystemBlurActive(active: Boolean) {
        if (systemBlurActive == active) return
        systemBlurActive = active
        gradient = null
        lastHasBackdrop = false
        invalidateSelf()
    }

    /** A live CPU sample may not have arrived when the popup draws its first frame. */
    fun setBackdropExpected(expected: Boolean) {
        if (backdropExpected == expected) return
        backdropExpected = expected
        gradient = null
        lastHasBackdrop = false
        invalidateSelf()
    }

    /** Optional contrast floor underneath tint, shadow and rims; ordinary surfaces stay unchanged. */
    fun setBackdropFrost(top: Int, bottom: Int) {
        val colors = backdropFrostColors
        if (colors != null && colors[0] == top && colors[1] == bottom) return
        backdropFrostColors = intArrayOf(top, bottom)
        backdropFrost = null
        invalidateSelf()
    }

    fun setRadius(value: Float): Boolean {
        if (radius == value) return false
        radius = value
        GlassShape.build(path, box, radius)
        gradient = null
        innerShadow = null
        invalidateSelf()
        return true
    }

    fun setBorderColor(value: Int?): Boolean {
        if (border == value) return false
        border = value
        invalidateSelf()
        return true
    }

    fun setTintAlpha(value: Float) {
        val next = value.coerceIn(0f, 1f)
        if (next == tintAlpha) return
        tintAlpha = next
        gradient = null
        invalidateSelf()
    }

    override fun onBoundsChange(bounds: Rect) {
        box.set(0f, 0f, bounds.width().toFloat(), bounds.height().toFloat())
        GlassShape.build(path, box, radius)
        gradient = null
        innerShadow = null
        backdropFrost = null
        lastX = Float.NaN
    }

    override fun isStateful() = fills.isStateful
    override fun onStateChange(state: IntArray): Boolean {
        if (fills.getColorForState(state, fills.defaultColor) == lastColor) return false
        gradient = null
        invalidateSelf()
        return true
    }

    private fun sample(): Shader? {
        if (systemBlurActive) return null
        if (decorationOnly) return null
        val view = owner
        var source = frozen
        if (source == null && !GlassMaterial.supportsBlur(Build.VERSION.SDK_INT)) return null
        var x = 0f; var y = 0f
        if (source == null && view != null) {
            var parent = view.parent
            while (parent is View) {
                if (parent is GlassSceneOwner) {
                    source = parent.glassScene.frame()
                    view.getLocationInWindow(origin)
                    parent.getLocationInWindow(sceneOrigin)
                    x = (origin[0] - sceneOrigin[0]).toFloat()
                    y = (origin[1] - sceneOrigin[1]).toFloat()
                    break
                }
                parent = parent.parent
            }
        }
        source ?: return null
        if (source !== frame) {
            frame = source
            texture = BitmapShader(source.image, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            lastX = Float.NaN
        }
        if (x != lastX || y != lastY) {
            matrix.setScale(source.area.width() / source.image.width, source.area.height() / source.image.height)
            matrix.postTranslate(source.area.left - x, source.area.top - y)
            texture?.setLocalMatrix(matrix)
            lens?.invalidateInput()
            lastX = x; lastY = y
        }
        // Ordinary app cards/buttons retain their p102 material. Only opted-in large surfaces
        // use the rounded-rect 24dp lens, vibrancy, clear tint and inner shadow.
        if (!liquidLens && GlassMaterial.supportsRefraction(Build.VERSION.SDK_INT)) {
            if (!shaderAttempted) {
                shaderAttempted = true
                refraction = runCatching { GlassRefraction() }.getOrNull()
            }
            refraction?.let { effect ->
                val result = runCatching { effect.shader(requireNotNull(texture), box.width(), box.height(), density) }
                result.getOrNull()?.let { return it }
                refraction = null // Per-surface failure cannot poison another panel or the host.
            }
        }
        return texture
    }

    override fun draw(canvas: Canvas) {
        if (box.width() <= 0 || box.height() <= 0 || opacity == 0) return
        if (!decorationOnly && tintAlpha == 0f) return // Includes the sampled texture and every edge.
        val checkpoint = canvas.save()
        canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
        canvas.clipPath(path)
        paint.style = Paint.Style.FILL
        paint.alpha = opacity
        val sampled = sample()
        val hasBackdrop = sampled != null
        val hasGlassBackdrop = hasBackdrop || systemBlurActive || backdropExpected
        if (sampled != null && lens?.draw(canvas, box, paint, sampled, radius, density) != true) {
            paint.shader = sampled
            canvas.drawRect(box, paint)
        }
        if (hasGlassBackdrop) backdropFrostColors?.let { colors ->
            if (backdropFrost == null) backdropFrost = LinearGradient(0f, 0f, 0f, box.height(),
                colors[0], colors[1], Shader.TileMode.CLAMP)
            paint.shader = backdropFrost
            paint.alpha = opacity
            canvas.drawRect(box, paint)
        }
        val color = fills.getColorForState(state, fills.defaultColor)
        if (!decorationOnly && Color.alpha(color) > 0) {
            if (gradient == null || color != lastColor || hasGlassBackdrop != lastHasBackdrop) {
                lastColor = color; lastHasBackdrop = hasGlassBackdrop
                val alpha = if (hasGlassBackdrop) tintAlpha else maxOf(tintAlpha, .94f)
                val topWhite = if (hasGlassBackdrop && liquidLens) { if (dark) .08f else .18f }
                    else if (hasGlassBackdrop) { if (dark) .22f else .55f } else { if (dark) .025f else .12f }
                val bottomWhite = if (hasGlassBackdrop && liquidLens) { if (dark) .03f else .06f }
                    else if (hasGlassBackdrop) { if (dark) .08f else .30f } else 0f
                val top = GlassMaterial.alpha(GlassMaterial.mix(color, Color.WHITE, topWhite), alpha)
                val bottom = GlassMaterial.alpha(GlassMaterial.mix(color, Color.WHITE, bottomWhite), alpha)
                gradient = LinearGradient(0f, 0f, box.width() * .3f, box.height(), top, bottom, Shader.TileMode.CLAMP)
            }
            paint.shader = gradient
            paint.alpha = opacity
            canvas.drawRect(box, paint)
        }
        if (hasGlassBackdrop && liquidLens) drawInnerShadow(canvas)
        paint.shader = null
        val edgeAlpha = if (decorationOnly || liquidLens) 1f else tintAlpha
        val strokeColor = border
        if (strokeColor != null) {
            paint.color = GlassMaterial.alpha(strokeColor, .7f)
            paint.alpha = (Color.alpha(paint.color) * opacity / 255f * edgeAlpha + .5f).toInt()
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = density * 2f
            canvas.drawPath(path, paint)
        }
        // Edges are part of the background, so neither text nor icons are blurred/refracted.
        edges.draw(canvas, box.width(), box.height(), radius, density, dark, edgeAlpha * opacity / 255f,
            liquid = liquidLens)
        canvas.restoreToCount(checkpoint)
    }

    /** Cached top-edge approximation to WeKit's clipped, downward-offset blurred inner shadow. */
    private fun drawInnerShadow(canvas: Canvas) {
        if (innerShadow == null) {
            shadowHeight = minOf(24f * density, box.height() / 4f)
            innerShadow = LinearGradient(0f, 0f, 0f, shadowHeight,
                0x26000000, Color.TRANSPARENT, Shader.TileMode.CLAMP)
        }
        paint.style = Paint.Style.FILL
        paint.shader = innerShadow
        paint.alpha = opacity
        // draw() already clips the complete material to the same rounded-rectangle path.
        canvas.drawRect(0f, 0f, box.width(), shadowHeight, paint)
    }

    override fun getOutline(outline: Outline) {
        // Outline paths need drawable-local translation, unlike the canvas clip above.
        if (bounds.left == 0 && bounds.top == 0) outline.setConvexPath(path)
        else outline.setRoundRect(bounds, GlassMaterial.radius(box.width(), box.height(), radius))
        outline.alpha = .3f
    }
    override fun setAlpha(alpha: Int) { opacity = alpha.coerceIn(0, 255); invalidateSelf() }
    override fun getAlpha() = opacity
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter; invalidateSelf() }
    @Deprecated("Deprecated in Android")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** Stable program per surface, geometry uniforms shared with its clip bounds. No time uniform. */
@TargetApi(33)
private class GlassRefraction {
    private val program = RuntimeShader("""
        uniform shader backdrop;
        uniform float2 size;
        uniform float lens;
        half4 main(float2 coord) {
            float2 unit = (coord / max(size, float2(1.0))) * 2.0 - 1.0;
            float2 edge = pow(abs(unit), float2(8.0));
            float2 offset = unit * edge * lens;
            return backdrop.eval(coord - offset);
        }
    """.trimIndent())
    private var width = -1f
    private var height = -1f
    private var lastDensity = -1f
    private var input: Shader? = null
    fun shader(texture: Shader, w: Float, h: Float, density: Float): Shader {
        if (input !== texture) { program.setInputShader("backdrop", texture); input = texture }
        if (w != width || h != height) { program.setFloatUniform("size", w, h); width = w; height = h }
        if (density != lastDensity) { program.setFloatUniform("lens", density * 2.4f); lastDensity = density }
        return program
    }
}
