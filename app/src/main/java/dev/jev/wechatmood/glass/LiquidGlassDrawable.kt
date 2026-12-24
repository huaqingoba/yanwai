package dev.jev.wechatmood.glass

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
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.SystemClock
import android.view.View
import dev.jev.wechatmood.core.GlassMaterialSettings
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.ModulePrefs

private const val DRAW_DIAGNOSTIC_INTERVAL_MS = 10_000L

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
    private val minimumTintAlpha: Float = 0f,
    private val washAlphaOverride: Float? = null,
    private val minimumHighlightAlpha: Float = 0f,
) : Drawable() {
    var owner: View? = null
    internal var diagnosticTag: String? = null
    private var lastDiagnosticAt = 0L
    private var hasLoggedDiagnostic = false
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
    private val lens = if (liquidLens) GlassLensShader() else null
    private var gpuBackdrop: GpuGlassBackdrop? = null
    private val materialCache = GlassMaterialCacheState()
    private var liveMaterialRefresh: (() -> Unit)? = null
    private var innerShadow: Shader? = null
    private var shadowHeight = 0f
    private var gradient: Shader? = null
    private var lastColor = 0
    private var backdropExpected = false
    private var backdropFrostColors: IntArray? = null
    private var backdropFrost: Shader? = null
    private var lastX = Float.NaN
    private var lastY = Float.NaN
    private var opacity = 255
    private var materialOverride: GlassMaterialSettings? = null
    private var pressProgress = 0f

    internal val hasBackdrop get() = frozen != null || gpuBackdrop != null

    internal fun gpuRadiusPx(): Float = radius

    internal fun currentMaterial(): GlassMaterialSettings = material()

    private fun material(): GlassMaterialSettings = materialOverride ?:
        if (owner?.context?.packageName == "com.tencent.mm") ModulePrefs.glassMaterial
        else GlassMaterialSettings.DEFAULT

    fun setMaterial(value: GlassMaterialSettings?) {
        val next = value?.normalized
        if (materialOverride == next) return
        materialOverride = next
        refreshMaterial()
    }

    fun setPressed(value: Boolean) {
        setPressProgress(if (value) 1f else 0f)
    }

    fun setPressProgress(value: Float) {
        val next = value.coerceIn(0f, 1f)
        if (pressProgress == next) return
        pressProgress = next
        gpuBackdrop?.setPressProgress(next)
        invalidateMaterialCaches()
        liveMaterialRefresh?.invoke()
        invalidateSelf()
        owner?.invalidate()
    }

    internal fun refreshMaterial() {
        invalidateMaterialCaches()
        if (gpuBackdrop?.refreshMaterial() != true) gpuBackdrop?.requestRecord()
        liveMaterialRefresh?.invoke()
        invalidateSelf()
        owner?.invalidate()
    }

    internal fun setLiveMaterialRefresh(refresh: (() -> Unit)?) { liveMaterialRefresh = refresh }

    private fun invalidateMaterialCaches() {
        gradient = null
        backdropFrost = null
        innerShadow = null
        materialCache.invalidate()
    }

    fun setBackdrop(value: GlassBackdrop?) {
        if (frozen === value) return
        val previous = frozen
        frozen = value
        if (value == null) {
            // Dropping the CPU backdrop must also release shader references to its pixels.
            frame = null
            texture = null
            lens?.release()
        }
        previous?.recycle()
        invalidateSelf()
    }

    fun setGpuBackdrop(value: GpuGlassBackdrop?) {
        if (gpuBackdrop === value) return
        val previous = gpuBackdrop
        gpuBackdrop = value
        if (value != null && frozen != null) setBackdrop(null)
        previous?.takeUnless { it === value }?.close()
        invalidateMaterialCaches()
        invalidateSelf()
    }

    /** A live CPU sample may not have arrived when the popup draws its first frame. */
    fun setBackdropExpected(expected: Boolean) {
        if (backdropExpected == expected) return
        backdropExpected = expected
        gradient = null
        materialCache.invalidate()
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
        materialCache.invalidate()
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
        materialCache.invalidate()
        invalidateSelf()
    }

    override fun onBoundsChange(bounds: Rect) {
        box.set(0f, 0f, bounds.width().toFloat(), bounds.height().toFloat())
        GlassShape.build(path, box, radius)
        gradient = null
        innerShadow = null
        backdropFrost = null
        materialCache.invalidate()
        lastX = Float.NaN
    }

    override fun isStateful() = fills.isStateful
    override fun onStateChange(state: IntArray): Boolean {
        val next = fills.getColorForState(state, fills.defaultColor)
        if (next == lastColor) return false
        gradient = null
        materialCache.invalidate()
        invalidateSelf()
        return true
    }

    private fun sample(): Shader? {
        if (gpuBackdrop != null) return null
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
        return texture
    }

    override fun draw(canvas: Canvas) {
        if (box.width() <= 0 || box.height() <= 0 || opacity == 0) return
        val material = material()
        val materialTintAlpha = GlassTintPolicy.alpha(tintAlpha, material.backgroundOpacity, minimumTintAlpha)
        val washAlpha = GlassTintPolicy.washAlpha(materialTintAlpha, material.transparencyAmount(), washAlphaOverride)
        if (!decorationOnly && washAlpha == 0f && !liquidLens) return
        val checkpoint = canvas.save()
        canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
        canvas.clipPath(path)
        paint.style = Paint.Style.FILL
        paint.alpha = opacity
        val gpuDrawn = gpuBackdrop?.draw(canvas) == true
        val sampled = if (gpuDrawn) null else sample()
        val hasBackdrop = sampled != null || gpuDrawn
        val visibleWashAlpha = GlassTintPolicy.visibleWashAlpha(washAlpha, backdropExpected, hasBackdrop)
        val hasGlassBackdrop = hasBackdrop || gpuBackdrop != null || backdropExpected
        logDrawDiagnostics(gpuDrawn, visibleWashAlpha)
        if (sampled != null && lens?.draw(canvas, box, paint, sampled, requireNotNull(frame).image,
                requireNotNull(frame).area, radius, density, material, pressProgress) != true) {
            paint.shader = sampled
            canvas.drawRect(box, paint)
        }
        if (hasGlassBackdrop) backdropFrostColors?.let { colors ->
            if (backdropFrost == null) backdropFrost = LinearGradient(0f, 0f, 0f, box.height(),
                colors[0], colors[1], Shader.TileMode.CLAMP)
            paint.shader = backdropFrost
            paint.alpha = (opacity * visibleWashAlpha + .5f).toInt()
            canvas.drawRect(box, paint)
        }
        val color = fills.getColorForState(state, fills.defaultColor)
        if (!decorationOnly && Color.alpha(color) > 0) {
            val alpha = if (hasGlassBackdrop) visibleWashAlpha else maxOf(washAlpha, .94f)
            val gradientKey = GlassMaterialCacheState.GradientKey(color, hasGlassBackdrop, alpha)
            val changedGradientKey = materialCache.needsGradient(gradientKey)
            if (gradient == null || changedGradientKey) {
                lastColor = color
                val topWhite = (if (hasGlassBackdrop && liquidLens) { if (dark) .08f else .18f }
                    else if (hasGlassBackdrop) { if (dark) .22f else .55f } else { if (dark) .025f else .12f })
                val bottomWhite = (if (hasGlassBackdrop && liquidLens) { if (dark) .03f else .06f }
                    else if (hasGlassBackdrop) { if (dark) .08f else .30f } else 0f)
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
        val edgeAlpha = if (decorationOnly) 1f else if (liquidLens) {
            GlassTintPolicy.highlightAlpha(material.highlightAmount(), minimumHighlightAlpha)
        } else materialTintAlpha
        val strokeColor = border
        if (strokeColor != null) {
            paint.color = GlassMaterial.alpha(strokeColor, .7f)
            paint.alpha = (Color.alpha(paint.color) * opacity / 255f * materialTintAlpha + .5f).toInt()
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
    private fun logDrawDiagnostics(gpuDrawn: Boolean, washAlpha: Float) {
        val tag = diagnosticTag ?: return
        val now = SystemClock.uptimeMillis()
        if (hasLoggedDiagnostic && now - lastDiagnosticAt < DRAW_DIAGNOSTIC_INTERVAL_MS) return
        hasLoggedDiagnostic = true
        lastDiagnosticAt = now
        MoodLog.i("${tag}_DRAW gpuDrawn=$gpuDrawn washAlpha=$washAlpha source=${gpuBackdrop?.sourceDiagnostic() ?: "none"}")
    }

    private fun drawInnerShadow(canvas: Canvas) {
        if (innerShadow == null) {
            shadowHeight = minOf(24f * density, box.height() / 4f)
            innerShadow = LinearGradient(0f, 0f, 0f, shadowHeight,
                0x1C000000, Color.TRANSPARENT, Shader.TileMode.CLAMP)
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
        outline.alpha = .38f
    }
    override fun setAlpha(alpha: Int) { opacity = alpha.coerceIn(0, 255); invalidateSelf() }
    override fun getAlpha() = opacity
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter; invalidateSelf() }
    @Deprecated("Deprecated in Android")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
