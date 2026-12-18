package dev.jev.wechatmood.glass

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.View
import kotlin.math.ceil

internal fun Context.glassDark() = resources.configuration.uiMode and
    Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

/** Published bitmaps are immutable and GC-owned: several drawables may share a frame. */
internal class GlassBackdrop(val levels: List<Bitmap>, val area: RectF) {
    val image get() = levels[1]

    companion object {
        fun prepare(bitmap: Bitmap, area: RectF): GlassBackdrop {
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            val levels = GlassBlur.pyramid(pixels, bitmap.width, bitmap.height).map {
                Bitmap.createBitmap(it.pixels, it.width, it.height, Bitmap.Config.ARGB_8888)
            }
            return GlassBackdrop(levels, area)
        }

        /** Only the target + bleed is rasterized; same-window callers can omit the target subtree. */
        fun capture(source: View, target: View, excludeTarget: Boolean = false): GlassBackdrop? {
            if (!GlassMaterial.supportsBlur(Build.VERSION.SDK_INT) || source.width <= 0 || source.height <= 0 ||
                target.width <= 0 || target.height <= 0 || !target.isAttachedToWindow) return null
            var ancestor: View? = target
            var targetInsideSource = false
            while (ancestor != null) {
                if (ancestor === source) {
                    targetInsideSource = true
                    if (!excludeTarget) return null // Never sample a surface into itself.
                    break
                }
                ancestor = ancestor.parent as? View
            }
            var bitmap: Bitmap? = null
            return try {
                val sourceOrigin = IntArray(2); val targetOrigin = IntArray(2)
                source.getLocationOnScreen(sourceOrigin); target.getLocationOnScreen(targetOrigin)
                val x = (targetOrigin[0] - sourceOrigin[0]).toFloat()
                val y = (targetOrigin[1] - sourceOrigin[1]).toFloat()
                val bleed = target.resources.displayMetrics.density * GlassMaterial.SAMPLE_BLEED_DP
                val area = RectF(x - bleed, y - bleed, x + target.width + bleed, y + target.height + bleed)
                // Keep the expanded source rectangle even at screen edges. The backdrop shader
                // clamps its actual edge pixels; no transparent/black padding enters the blur.
                area.intersect(0f, 0f, source.width.toFloat(), source.height.toFloat())
                if (area.width() <= 0 || area.height() <= 0) return null
                val scale = minOf(1f, GlassMaterial.CAPTURE_EDGE / maxOf(area.width(), area.height()))
                val w = ceil(area.width() * scale).toInt().coerceAtLeast(1)
                val h = ceil(area.height() * scale).toInt().coerceAtLeast(1)
                bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(if (target.context.glassDark()) 0xFF15251F.toInt() else 0xFFF0F6F3.toInt())
                val canvas = Canvas(bitmap)
                canvas.scale(w / area.width(), h / area.height())
                canvas.translate(-area.left, -area.top)
                val originalAlpha = target.alpha.takeIf { excludeTarget && targetInsideSource }
                try {
                    // Inline glass surfaces share the Activity window. Omit the complete target
                    // subtree during this one synchronous snapshot so its labels/icons cannot
                    // appear as a blurred ghost behind the newly installed surface.
                    if (originalAlpha != null) target.alpha = 0f
                    source.draw(canvas)
                } finally {
                    if (originalAlpha != null) target.alpha = originalAlpha
                }
                area.offset(-x, -y) // Store in target-local coordinates, including bleed.
                prepare(bitmap, area)
            } catch (_: Exception) {
                null // Hardware-only host images may reject a software canvas. Keep the readable fill.
            } catch (_: OutOfMemoryError) {
                null
            } finally { bitmap?.recycle() }
        }
    }
}

/** Prepared, shared background input. No UI subtree is recorded to make ordinary cards. */
internal class GlassScene(private val owner: View) {
    val background = GlassAmbientDrawable(owner.context.glassDark())
    private var cached: GlassBackdrop? = null
    private var width = 0
    private var height = 0
    private var dark = owner.context.glassDark()

    fun frame(): GlassBackdrop? {
        if (!GlassMaterial.supportsBlur(Build.VERSION.SDK_INT) || owner.width <= 0 || owner.height <= 0) return null
        if (width == owner.width && height == owner.height && dark == owner.context.glassDark()) return cached
        width = owner.width; height = owner.height; dark = owner.context.glassDark()
        background.dark = dark
        var bitmap: Bitmap? = null
        cached = try {
            val scale = minOf(1f, GlassMaterial.SCENE_EDGE.toFloat() / maxOf(width, height))
            bitmap = Bitmap.createBitmap(ceil(width * scale).toInt().coerceAtLeast(1),
                ceil(height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.scale(bitmap.width.toFloat() / width, bitmap.height.toFloat() / height)
            background.setBounds(0, 0, width, height)
            background.draw(canvas)
            GlassBackdrop.prepare(bitmap, RectF(0f, 0f, width.toFloat(), height.toFloat()))
        } catch (_: Exception) { null }
        catch (_: OutOfMemoryError) { null }
        finally { bitmap?.recycle() }
        return cached
    }

    fun updateTheme() { background.dark = owner.context.glassDark(); width = 0; owner.invalidate() }
    fun release() { cached = null; width = 0; height = 0 }
}

/** Large, quiet color fields give transparent surfaces depth without competing with text. */
internal class GlassAmbientDrawable(var dark: Boolean) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var gradients = emptyArray<Shader>()
    private var lastWidth = 0
    private var lastHeight = 0
    private var lastDark = !dark
    override fun draw(canvas: Canvas) {
        val w = bounds.width().toFloat(); val h = bounds.height().toFloat()
        if (w <= 0 || h <= 0) return
        if (lastWidth != bounds.width() || lastHeight != bounds.height() || lastDark != dark) {
            lastWidth = bounds.width(); lastHeight = bounds.height(); lastDark = dark
            gradients = arrayOf(
                RadialGradient(w * .04f, h * .12f, w * .95f,
                    if (dark) 0x6B247965 else 0x7056D6B5, 0, Shader.TileMode.CLAMP),
                RadialGradient(w * 1.08f, h * .48f, w * .9f,
                    if (dark) 0x3D596DAB else 0x6288A8DF, 0, Shader.TileMode.CLAMP),
                RadialGradient(w * .22f, h * .96f, w * .85f,
                    if (dark) 0x3238877C else 0x55D9C895, 0, Shader.TileMode.CLAMP))
        }
        canvas.drawColor(if (dark) 0xFF101B18.toInt() else 0xFFF1F6F4.toInt())
        for (shader in gradients) { paint.shader = shader; canvas.drawRect(bounds, paint) }
        paint.shader = null
    }
    override fun setAlpha(alpha: Int) { /* The scene is always opaque. Surface alpha is separate. */ }
    override fun setColorFilter(colorFilter: ColorFilter?) { }
    @Deprecated("Deprecated in Android")
    override fun getOpacity() = PixelFormat.OPAQUE
}
