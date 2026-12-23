/*
 * Copyright 2026 NEORUAA and Glasmio contributors.
 * NativeView adapter derived from NEORUAA/Glasmio glasmio-glass.
 * SPDX-License-Identifier: Apache-2.0. Modified for 言外 p117.
 */
package dev.jev.wechatmood.glass.glasmio

import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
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
import dev.jev.wechatmood.glass.GlassBackdrop
import dev.jev.wechatmood.glass.GpuGlassBackdrop
import dev.jev.wechatmood.glass.LiveBackdropDrawable
import dev.jev.wechatmood.glass.isDescendant
import dev.jev.wechatmood.core.GlassMaterialSettings
import dev.jev.wechatmood.core.ModulePrefs
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.math.min

/** Glasmio NavigationGlassMaterial surface for an injected native Android View. */
internal class GlasmioGlassDrawable(
    private val view: View,
    private val material: GlasmioMaterial,
    private val cornerDp: Float,
    private val settingsProvider: () -> GlassMaterialSettings = { ModulePrefs.glassMaterial },
) : Drawable(), LiveBackdropDrawable {
    private val density = view.resources.displayMetrics.density
    private val dark get() = view.resources.configuration.uiMode and
        Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private val path = Path()
    private val box = RectF()
    private val rect = RectF()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private var cpuFrame: GlassBackdrop? = null
    private var gpu: GpuGlassBackdrop? = null
    private var liveMaterialRefresh: (() -> Unit)? = null
    private var radiusPx = cornerDp * density
    private var pressProgress = 0f
    private var pressX = 0f
    private var pressY = 0f
    private var nativeShaders: NativeCanvasShaders? = null
    private var lastNativeSize = 0
    private var lastNativeSettings: GlassMaterialSettings? = null

    override fun onBoundsChange(bounds: Rect) {
        box.set(0f, 0f, bounds.width().toFloat(), bounds.height().toFloat())
        radiusPx = min(cornerDp * density, min(box.width(), box.height()) * .5f)
        path.rewind()
        path.addRoundRect(box, radiusPx, radiusPx, Path.Direction.CW)
        nativeShaders?.configure(box.width(), box.height(), radiusPx, density, material, settingsProvider().normalized)
        invalidateSelf()
    }

    override fun setBackdrop(value: GlassBackdrop?) {
        if (cpuFrame === value) return
        val old = cpuFrame
        cpuFrame = value
        old?.recycle()
        invalidateSelf()
    }

    override fun setLiveMaterialRefresh(refresh: (() -> Unit)?) { liveMaterialRefresh = refresh }

    override fun liveBlurSigmaDp(): Float {
        val settings = settingsProvider().normalized
        val base = GlasmioMaterialGeometry.optics(
            min(box.width(), box.height()) / density, material, settings).blurDp
        return if (pressProgress > 0f) GlasmioMaterialGeometry.pressBlurDp(pressProgress) *
            (if (settings.blur == 0) 0f else settings.blur / 100f)
        else base
    }
    override fun liveCaptureBleedDp(): Float {
        val sizeDp = min(box.width(), box.height()) / density
        val optics = GlasmioMaterialGeometry.optics(sizeDp, material, settingsProvider())
        val blur = if (pressProgress > 0f) GlasmioMaterialGeometry.pressBlurDp(pressProgress) else optics.blurDp
        return blur + maxOf(optics.amountDp, optics.outerAmountDp) + 1f
    }

    fun setGpuBackdrop(value: GpuGlassBackdrop?) {
        if (gpu === value) return
        gpu?.close()
        gpu = value
        value?.setPressProgress(pressProgress)
        invalidateSelf()
    }

    fun gpuRadiusPx(): Float = if (box.width() > 0f && box.height() > 0f)
        min(cornerDp * density, min(box.width(), box.height()) * .5f)
    else cornerDp * density

    fun refreshMaterial() {
        gpu?.refreshMaterial()
        liveMaterialRefresh?.invoke()
        invalidateSelf()
    }

    fun currentPressProgress() = pressProgress

    fun setPressProgress(value: Float, x: Float = box.centerX(), y: Float = box.centerY()) {
        val next = value.coerceIn(0f, 1f)
        if (pressProgress == next && pressX == x && pressY == y) return
        pressProgress = next
        pressX = x.coerceIn(0f, box.width())
        pressY = y.coerceIn(0f, box.height())
        gpu?.setPressProgress(next, pressX, pressY)
        liveMaterialRefresh?.invoke()
        invalidateSelf()
    }

    override fun draw(canvas: Canvas) {
        if (box.isEmpty || opacity == 0) return
        val save = canvas.save()
        canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
        canvas.clipPath(path)
        val gpuReady = canvas.isHardwareAccelerated && gpu?.draw(canvas) == true
        if (!gpuReady) cpuFrame?.let { frame ->
            if (!frame.image.isRecycled) {
                rect.set(frame.area)
                paint.alpha = opacity
                canvas.drawBitmap(frame.image, null, rect, paint)
            }
        }
        drawNavigationMaterial(canvas)
        if (Build.VERSION.SDK_INT >= 33 && canvas.isHardwareAccelerated) {
            val shaders = nativeShaders ?: NativeCanvasShaders().also { nativeShaders = it }
            val sizeKey = 31 * bounds.width() + bounds.height()
            val settings = settingsProvider().normalized
            if (sizeKey != lastNativeSize || lastNativeSettings != settings) {
                shaders.configure(box.width(), box.height(), radiusPx, density, material, settings)
                lastNativeSize = sizeKey
                lastNativeSettings = settings
            }
            paint.alpha = opacity
            paint.shader = shaders.inner
            canvas.drawRect(box, paint)
            paint.shader = shaders.highlight
            canvas.drawRect(box, paint)
            paint.shader = null
        } else {
            drawCanvasHighlight(canvas)
        }
        canvas.restoreToCount(save)
    }

    private fun drawNavigationMaterial(canvas: Canvas) {
        val settings = settingsProvider().normalized
        val materialAlpha = (settings.backgroundOpacity / 100f) * (1f - settings.transparencyAmount())
        for (fill in GlasmioNavigationFills.fills(material, dark)) {
            paint.color = fill.color
            paint.alpha = (opacity * fill.alpha * materialAlpha).toInt().coerceIn(0, 255)
            if (Build.VERSION.SDK_INT >= 29) {
                paint.blendMode = when (fill.blend) {
                    GlasmioBlend.SrcOver -> android.graphics.BlendMode.SRC_OVER
                    GlasmioBlend.Plus -> android.graphics.BlendMode.PLUS
                    GlasmioBlend.Luminosity -> android.graphics.BlendMode.LUMINOSITY
                }
            } else paint.blendMode = null
            canvas.drawRect(box, paint)
        }
        paint.blendMode = null
    }

    private fun drawCanvasHighlight(canvas: Canvas) {
        paint.shader = android.graphics.LinearGradient(0f, 0f, box.width() * .45f, box.height(),
            if (dark) 0x36FFFFFF else 0x58FFFFFF, Color.TRANSPARENT, Shader.TileMode.CLAMP)
        paint.alpha = opacity
        canvas.drawRoundRect(box, radiusPx, radiusPx, paint)
        paint.shader = null
        if (pressProgress > 0f) {
            paint.shader = android.graphics.RadialGradient(pressX, pressY,
                min(box.width(), box.height()) * .75f,
                intArrayOf(0x55FFFFFF, 0x00FFFFFF), floatArrayOf(0f, 1f), Shader.TileMode.CLAMP)
            paint.alpha = (opacity * pressProgress).toInt()
            canvas.drawRoundRect(box, radiusPx, radiusPx, paint)
            paint.shader = null
        }
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = density
        paint.color = if (dark) 0x66FFFFFF.toInt() else 0x99FFFFFF.toInt()
        paint.alpha = (opacity * if (pressProgress > 0f) .9f else .65f).toInt()
        canvas.drawRoundRect(RectF(box).apply { inset(density * .5f, density * .5f) },
            (radiusPx - density * .5f).coerceAtLeast(0f),
            (radiusPx - density * .5f).coerceAtLeast(0f), paint)
        paint.style = Paint.Style.FILL
    }

    @androidx.annotation.RequiresApi(33)
    private class NativeCanvasShaders {
        val highlight = RuntimeShader(GlasmioGlassSdfShader + GlasmioCasdfHighlightFunctions + """
half4 main(float2 p) {
    float3 field = glassField(p, 0.0);
    return nativeCasdfHighlight(field.x, field.yz, 1.0);
}
""")
        val inner = RuntimeShader(GlasmioGlassSdfShader + GlasmioGlassEdgeFunctions + """
float nativeInnerDistance(float2 p) { return glassDistance(p); }
""" + GlasmioNativeInnerShadowMain)

        fun configure(width: Float, height: Float, radius: Float, density: Float, material: GlasmioMaterial,
            settings: GlassMaterialSettings) {
            val corners = radius.coerceAtMost(min(width, height) * .5f)
            highlight.setFloatUniform("size", width, height)
            highlight.setFloatUniform("cornerRadii", corners, corners, corners, corners)
            highlight.setColorUniform("color", Color.WHITE)
            highlight.setFloatUniform("angle", 0f)
            highlight.setFloatUniform("curvature", .75f)
            highlight.setFloatUniform("height", density)
            val gain = if (material == GlasmioMaterial.Clear) 1.2f else 1.0589f
            highlight.setFloatUniform("colorGain", gain * settings.highlight / 100f)
            inner.setFloatUniform("size", width, height)
            inner.setFloatUniform("cornerRadii", corners, corners, corners, corners)
            inner.setFloatUniform("innerOffset", 0f, 8f * density)
            inner.setFloatUniform("innerSigma", 5f * density)
            inner.setFloatUniform("innerWidth", 4f * density)
            inner.setFloatUniform("innerOpacity", .06f * settings.highlight / 100f)
        }

    }

    override fun getOutline(outline: android.graphics.Outline) {
        outline.setRoundRect(bounds, radiusPx)
        outline.alpha = .95f
    }

    override fun setAlpha(value: Int) { opacity = value.coerceIn(0, 255); invalidateSelf() }
    private var opacity = 255
    override fun getAlpha() = opacity
    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) { paint.colorFilter = colorFilter; invalidateSelf() }
    @Deprecated("Deprecated in Android")
    override fun getOpacity() = PixelFormat.TRANSLUCENT

    init { synchronized(registry) { registry[this] = WeakReference(view) } }

    fun dispose() {
        gpu?.close()
        gpu = null
        cpuFrame?.let { if (!it.image.isRecycled) it.recycle() }
        cpuFrame = null
        liveMaterialRefresh = null
        synchronized(registry) { registry.remove(this) }
    }

    companion object {
        private val registry = WeakHashMap<GlasmioGlassDrawable, WeakReference<View>>()

        /** Exclude glass RenderNodes from each other's capture while retaining foreground content. */
        fun <T> withRegisteredGlassBackgroundsExcluded(source: View, block: () -> T): T {
            val values = synchronized(registry) { registry.toList() }
            val restore = ArrayList<Pair<GlasmioGlassDrawable, Int>>()
            try {
                values.forEach { (drawable, reference) ->
                    val target = reference.get() ?: return@forEach
                    if (!target.isAttachedToWindow || !isDescendant(target, source)) return@forEach
                    restore += drawable to drawable.opacity
                    drawable.setAlpha(0)
                }
                return block()
            } finally {
                restore.forEach { (drawable, alpha) -> drawable.setAlpha(alpha) }
            }
        }
    }
}
