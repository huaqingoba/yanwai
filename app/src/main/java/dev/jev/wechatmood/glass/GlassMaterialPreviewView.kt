package dev.jev.wechatmood.glass

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.util.AttributeSet
import android.view.View
import androidx.annotation.RequiresApi
import dev.jev.wechatmood.core.GlassPreviewBackdrop
import dev.jev.wechatmood.core.GlassMaterialSettings
import dev.jev.wechatmood.core.MoodLog
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max

/** Uses a real WeChat chat snapshot as its source when one has been synchronized. */
internal class GlassMaterialPreviewView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : View(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val backgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val card = RectF()
    private val cardPath = Path()
    private val imageRect = RectF()
    private var material = GlassMaterialSettings.DEFAULT
    private var background: Bitmap? = null
    private var backgroundAt = 0L
    private var backgroundRevision = 0
    private var blurredBackground: Bitmap? = null
    private var blurredKey: BlurKey? = null
    private var gpuPreview: Api31Preview? = null
    private var nodeWidth = 0
    private var nodeHeight = 0
    private var nodeDirty = true
    private var lastRenderFailureAt = 0L
    private val density get() = resources.displayMetrics.density

    private data class BlurKey(val width: Int, val height: Int, val blur: Int, val revision: Int)

    init {
        contentDescription = "液态玻璃材质实时预览，触摸卡片可查看按压折射增强"
        minimumHeight = (200 * density).toInt()
        setOnClickListener { /* Keep the view clickable so the pressed material can be previewed. */ }
        refreshBackgroundFromDisk()
    }

    fun setMaterial(value: GlassMaterialSettings) {
        val next = value.normalized
        if (material.blur != next.blur) clearBlurCache()
        material = next
        invalidate()
    }

    /** Reloads the most recent chat frame after returning from WeChat. */
    fun refreshBackgroundFromDisk() {
        val file = File(context.filesDir, GlassPreviewBackdrop.FILE_NAME)
        if (!file.isFile || file.length() <= 0L) {
            replaceBackground(null, 0L)
            return
        }
        val metadata = context.getSharedPreferences(GlassPreviewBackdrop.METADATA_PREFS, Context.MODE_PRIVATE)
        val capturedAt = metadata.getLong(GlassPreviewBackdrop.KEY_AT, file.lastModified())
        if (background != null && backgroundAt == capturedAt) return
        val decoded = runCatching {
            BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inScaled = false
            })
        }.getOrNull()
        replaceBackground(decoded, capturedAt.takeIf { decoded != null } ?: 0L)
    }

    fun backgroundSourceLabel(): String {
        val image = background
        if (image == null || backgroundAt <= 0L) return "去微信打开一个聊天，聊天背景会自动同步到这里"
        val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(backgroundAt))
        return "微信聊天背景 · $time"
    }

    private fun replaceBackground(value: Bitmap?, capturedAt: Long) {
        val previous = background
        if (previous !== value) previous?.takeUnless { it.isRecycled }?.recycle()
        background = value?.takeUnless { it.isRecycled }
        backgroundAt = capturedAt
        backgroundRevision++
        nodeDirty = true
        clearBlurCache()
        invalidate()
    }

    private fun clearBlurCache() {
        blurredBackground?.takeUnless { it.isRecycled }?.recycle()
        blurredBackground = null
        blurredKey = null
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        refreshBackgroundFromDisk()
    }

    override fun onDetachedFromWindow() {
        background?.takeUnless { it.isRecycled }?.recycle()
        background = null
        backgroundAt = 0L
        clearBlurCache()
        releaseRenderNode()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        nodeDirty = true
        clearBlurCache()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        drawBackdrop(canvas)

        val margin = 18f * density
        val cardWidth = w * .89f
        val cardHeight = minOf(h * .62f, cardWidth * .56f).coerceAtLeast(minOf(104f * density, h - margin))
        card.set((w - cardWidth) * .5f, (h - cardHeight) * .5f,
            (w + cardWidth) * .5f, (h + cardHeight) * .5f)
        val radius = minOf(24f * density, card.width() * .5f, card.height() * .5f)
        cardPath.reset()
        cardPath.addRoundRect(card, radius, radius, Path.Direction.CW)

        val pressed = isPressed
        val gpu = drawGpuBackdrop(canvas, radius, pressed)
        canvas.save()
        canvas.clipPath(cardPath)
        if (!gpu) drawCanvasBackdrop(canvas)
        drawTintAndRim(canvas, radius, pressed)
        drawCardContent(canvas)
        canvas.restore()
    }

    private fun drawBackdrop(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val image = background
        if (image != null && !image.isRecycled) {
            val scale = max(w / image.width, h / image.height)
            val sourceWidth = w / scale
            val sourceHeight = h / scale
            val sourceLeft = ((image.width - sourceWidth) * .5f).coerceAtLeast(0f)
            val sourceTop = ((image.height - sourceHeight) * .5f).coerceAtLeast(0f)
            val source = Rect(sourceLeft.toInt(), sourceTop.toInt(),
                (sourceLeft + sourceWidth).toInt().coerceAtMost(image.width),
                (sourceTop + sourceHeight).toInt().coerceAtMost(image.height))
            imageRect.set(0f, 0f, w, h)
            canvas.drawBitmap(image, source, imageRect, backgroundPaint)
            return
        }
        paint.style = Paint.Style.FILL
        paint.shader = LinearGradient(0f, 0f, w, h,
            intArrayOf(0xFFB8D8FF.toInt(), 0xFFDFC8FF.toInt(), 0xFFB9F2D8.toInt()),
            null, Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, w, h, paint)
        paint.shader = null
        paint.color = 0x335A6EA8
        canvas.drawCircle(w * .16f, h * .28f, 38f * density, paint)
        paint.color = 0x3371B38D
        canvas.drawCircle(w * .84f, h * .76f, 48f * density, paint)
    }

    private fun drawGpuBackdrop(canvas: Canvas, radius: Float, pressed: Boolean): Boolean {
        if (Build.VERSION.SDK_INT < 31 || !canvas.isHardwareAccelerated) return false
        return try {
            val nodeWidth = ceil(card.width()).toInt().coerceAtLeast(1)
            val nodeHeight = ceil(card.height()).toInt().coerceAtLeast(1)
            val node = gpuPreview ?: Api31Preview().also { gpuPreview = it }
            if (nodeDirty || nodeWidth != this.nodeWidth || nodeHeight != this.nodeHeight) {
                node.record(nodeWidth, nodeHeight) { recording ->
                    recording.translate(-card.left, -card.top)
                    drawBackdrop(recording)
                }
                this.nodeWidth = nodeWidth
                this.nodeHeight = nodeHeight
                nodeDirty = false
            }
            val rect = GpuGlassGeometry.Rect(0f, 0f, nodeWidth.toFloat(), nodeHeight.toFloat())
            val geometry = GpuGlassGeometry.Geometry(0f, 0f, rect, 0f, 0f)
            val uniforms = GpuGlassGeometry.uniforms(nodeWidth, nodeHeight, geometry, radius, density,
                material = material, pressed = pressed)
            node.update(uniforms)
            canvas.save()
            canvas.clipPath(cardPath)
            canvas.translate(card.left, card.top)
            node.draw(canvas)
            canvas.restore()
            true
        } catch (error: Throwable) {
            logRenderFailure(error)
            false
        }
    }

    private fun drawCanvasBackdrop(canvas: Canvas) {
        val blur = blurredBackdrop() ?: return
        val scaleX = blur.width.toFloat() / width.coerceAtLeast(1)
        val scaleY = blur.height.toFloat() / height.coerceAtLeast(1)
        val source = Rect((card.left * scaleX).toInt().coerceIn(0, blur.width - 1),
            (card.top * scaleY).toInt().coerceIn(0, blur.height - 1),
            ceil(card.right * scaleX).toInt().coerceIn(1, blur.width),
            ceil(card.bottom * scaleY).toInt().coerceIn(1, blur.height))
        canvas.drawBitmap(blur, source, card, backgroundPaint)
    }

    /** The software path blurs a downscaled copy of the same real image, never a substitute chat scene. */
    private fun blurredBackdrop(): Bitmap? {
        val key = BlurKey(width, height, material.blur, backgroundRevision)
        if (blurredKey == key) return blurredBackground
        clearBlurCache()
        return try {
            val sampleWidth = minOf(width.coerceAtLeast(1), 600)
            val sampleHeight = ceil(height.coerceAtLeast(1) * sampleWidth.toFloat() / width.coerceAtLeast(1))
                .toInt().coerceAtLeast(1)
            val input = Bitmap.createBitmap(sampleWidth, sampleHeight, Bitmap.Config.ARGB_8888)
            try {
                val sampleCanvas = Canvas(input)
                sampleCanvas.scale(sampleWidth.toFloat() / width.coerceAtLeast(1),
                    sampleHeight.toFloat() / height.coerceAtLeast(1))
                drawBackdrop(sampleCanvas)
                val pixels = IntArray(sampleWidth * sampleHeight)
                input.getPixels(pixels, 0, sampleWidth, 0, 0, sampleWidth, sampleHeight)
                val textureScale = sampleWidth.toFloat() / width.coerceAtLeast(1)
                val radius = GlassBlur.radius(material.blurSigmaDp() * density, textureScale)
                val blurred = GlassBlur.pyramid(pixels, sampleWidth, sampleHeight, radius).first()
                Bitmap.createBitmap(blurred.pixels, sampleWidth, sampleHeight, Bitmap.Config.ARGB_8888)
            } finally {
                input.recycle()
            }.also {
                blurredBackground = it
                blurredKey = key
            }
        } catch (error: Throwable) {
            logRenderFailure(error)
            null
        }
    }

    private fun drawTintAndRim(canvas: Canvas, radius: Float, pressed: Boolean) {
        val tint = (0.68f * material.backgroundOpacity /
            GlassMaterialSettings.DEFAULT_BACKGROUND_OPACITY.toFloat()).coerceIn(0f, 1f)
        val tintAlpha = (tint * 255f + .5f).toInt()
        paint.style = Paint.Style.FILL
        paint.shader = LinearGradient(card.left, card.top, card.left + card.width() * .35f, card.bottom,
            Color.argb((tintAlpha * .90f).toInt(), 250, 254, 255),
            Color.argb((tintAlpha * .64f).toInt(), 216, 239, 237), Shader.TileMode.CLAMP)
        canvas.drawRoundRect(card, radius, radius, paint)
        paint.shader = LinearGradient(0f, card.top, 0f, card.top + minOf(25f * density, card.height() * .28f),
            0x2A132A32, Color.TRANSPARENT, Shader.TileMode.CLAMP)
        canvas.drawRoundRect(card, radius, radius, paint)
        paint.shader = null

        val highlight = (material.highlightAmount() + if (pressed) material.press / 100f else 0f).coerceIn(0f, 2f)
        val refraction = material.refractionAmountPx(density, pressed) + material.refractionHeightPx(density) * .18f
        if (material.dispersion && refraction > 0f) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = density * (0.7f + highlight * .3f)
            paint.color = Color.argb((72f + 42f * highlight).toInt().coerceIn(0, 180), 118, 184, 255)
            canvas.save()
            canvas.translate(-refraction * .035f, 0f)
            canvas.drawRoundRect(card, radius, radius, paint)
            paint.color = Color.argb((72f + 42f * highlight).toInt().coerceIn(0, 180), 255, 158, 206)
            canvas.translate(refraction * .07f, 0f)
            canvas.drawRoundRect(card, radius, radius, paint)
            canvas.restore()
        }
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = density * (1.2f + highlight * .65f)
        paint.color = Color.argb((82f + highlight * 76f).toInt().coerceIn(0, 230), 255, 255, 255)
        canvas.drawRoundRect(card, radius, radius, paint)
        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        paint.shader = null
    }

    private fun drawCardContent(canvas: Canvas) {
        val inset = 18f * density
        paint.style = Paint.Style.FILL
        paint.shader = null
        paint.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        paint.color = 0xE8324652.toInt()
        paint.textSize = 15f * density
        canvas.drawText("言外 · Aura 液态玻璃", card.left + inset, card.top + 31f * density, paint)
        paint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        paint.color = 0xB8324652.toInt()
        paint.textSize = 11f * density
        canvas.drawText("拖动下方参数，实时查看材质变化", card.left + inset, card.top + 50f * density, paint)

        val bubbleTop = card.top + 64f * density
        val bubbleHeight = 25f * density
        paint.color = 0x35FFFFFF
        canvas.drawRoundRect(card.left + inset, bubbleTop, card.right - inset, bubbleTop + bubbleHeight,
            12f * density, 12f * density, paint)
        paint.color = 0xD82D454F.toInt()
        paint.textSize = 10f * density
        canvas.drawText("在真实聊天背景上预览", card.left + inset + 10f * density,
            bubbleTop + 17f * density, paint)
        paint.color = 0x2BFFFFFF
        canvas.drawRoundRect(card.left + card.width() * .36f, bubbleTop + 32f * density,
            card.right - inset, bubbleTop + 54f * density, 11f * density, 11f * density, paint)
        paint.color = 0xB82D454F.toInt()
        canvas.drawText("折射 · 色散 · 高光", card.left + card.width() * .36f + 10f * density,
            bubbleTop + 47f * density, paint)
    }

    private fun logRenderFailure(error: Throwable) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastRenderFailureAt < 10_000L) return
        lastRenderFailureAt = now
        MoodLog.w("GLASS_PREVIEW_GPU_FALLBACK reason=${error.javaClass.simpleName}")
    }

    private fun releaseRenderNode() {
        gpuPreview?.close()
        gpuPreview = null
        nodeWidth = 0
        nodeHeight = 0
        nodeDirty = true
    }

    @RequiresApi(31)
    private class Api31Preview {
        private val node = RenderNode("YanwaiGlassMaterialPreview")
        private var lastBlurRadius = Float.NaN
        private var runtimePreview: Api33Preview? = null

        fun record(width: Int, height: Int, drawSource: (Canvas) -> Unit) {
            node.setPosition(0, 0, width, height)
            val recording = node.beginRecording(width, height)
            try { drawSource(recording) } finally { node.endRecording() }
        }

        fun update(uniforms: GpuGlassGeometry.Uniforms) {
            if (Build.VERSION.SDK_INT >= 33) {
                val renderer = runtimePreview ?: Api33Preview().also { runtimePreview = it }
                check(node.setRenderEffect(renderer.update(uniforms)))
            } else if (lastBlurRadius != uniforms.blurRadius) {
                val blur = if (uniforms.blurRadius <= 0f) RenderEffect.createOffsetEffect(0f, 0f)
                    else RenderEffect.createBlurEffect(uniforms.blurRadius, uniforms.blurRadius, Shader.TileMode.CLAMP)
                check(node.setRenderEffect(blur))
                lastBlurRadius = uniforms.blurRadius
            }
        }

        fun draw(canvas: Canvas) { canvas.drawRenderNode(node) }

        fun close() {
            runCatching { node.setRenderEffect(null) }
            runCatching { node.discardDisplayList() }
            runtimePreview = null
            lastBlurRadius = Float.NaN
        }
    }

    @RequiresApi(33)
    private class Api33Preview {
        private val shader = android.graphics.RuntimeShader(GlassLensShader.SOURCE)
        private var lastUniforms: GpuGlassGeometry.Uniforms? = null
        private var lastEffect: RenderEffect? = null

        fun update(uniforms: GpuGlassGeometry.Uniforms): RenderEffect {
            if (lastUniforms == uniforms) return requireNotNull(lastEffect)
            shader.setFloatUniform("size", uniforms.sizeWidth, uniforms.sizeHeight)
            shader.setFloatUniform("offset", uniforms.offsetX, uniforms.offsetY)
            shader.setFloatUniform("cornerRadii", uniforms.cornerRadius, uniforms.cornerRadius,
                uniforms.cornerRadius, uniforms.cornerRadius)
            shader.setFloatUniform("refractionHeight", uniforms.refractionHeight)
            shader.setFloatUniform("refractionAmount", uniforms.refractionAmount)
            shader.setFloatUniform("depthEffect", uniforms.depthEffect)
            shader.setFloatUniform("chromaticAberration", uniforms.chromaticAberration)
            shader.setFloatUniform("highlightStrength", uniforms.highlightStrength)
            shader.setFloatUniform("transparency", uniforms.transparency)
            val blur = if (uniforms.blurRadius <= 0f) RenderEffect.createOffsetEffect(0f, 0f)
                else RenderEffect.createBlurEffect(uniforms.blurRadius, uniforms.blurRadius, Shader.TileMode.CLAMP)
            val lens = RenderEffect.createRuntimeShaderEffect(shader, "content")
            return RenderEffect.createChainEffect(lens, blur).also {
                lastUniforms = uniforms
                lastEffect = it
            }
        }
    }
}
