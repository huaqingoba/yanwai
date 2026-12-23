package dev.jev.wechatmood.glass

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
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
import java.lang.ref.WeakReference
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.ceil
import kotlin.math.max

/** Uses a real WeChat chat snapshot as its source when one has been synchronized. */
internal class GlassMaterialPreviewView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : View(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val backgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val lens = GlassLensShader()
    private val card = RectF()
    private val cardPath = Path()
    private val imageRect = RectF()
    private var material = GlassMaterialSettings.DEFAULT
    private var background: Bitmap? = null
    private var backgroundAt = 0L
    private var backgroundRevision = 0
    private var blurredBackground: Bitmap? = null
    private var blurredKey: BlurKey? = null
    private var pendingBlurKey: BlurKey? = null
    private var blurWorker: ThreadPoolExecutor? = null
    private var blurTasks = 0
    private val retiredBlurSources = mutableListOf<Bitmap>()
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
        if (previous !== value) retireBlurSource(previous)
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
        pendingBlurKey = null
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        refreshBackgroundFromDisk()
    }

    override fun onDetachedFromWindow() {
        releaseRenderNode()
        retireBlurSource(background)
        background = null
        backgroundAt = 0L
        clearBlurCache()
        blurWorker?.shutdown()
        blurWorker = null
        super.onDetachedFromWindow()
    }

    private fun retireBlurSource(bitmap: Bitmap?) {
        val source = bitmap?.takeUnless { it.isRecycled } ?: return
        if (blurTasks > 0) retiredBlurSources += source else source.recycle()
    }

    private fun finishBlurTask() {
        blurTasks = (blurTasks - 1).coerceAtLeast(0)
        if (blurTasks == 0) {
            retiredBlurSources.forEach { if (!it.isRecycled) it.recycle() }
            retiredBlurSources.clear()
        }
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
        val cardWidth = w * .92f
        val cardHeight = minOf(h * .78f, cardWidth * .56f).coerceAtLeast(minOf(104f * density, h - margin))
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
        if (Build.VERSION.SDK_INT < 33 || !canvas.isHardwareAccelerated) return false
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
                material = GlassMaterialPreviewPolicy.gpuMaterial(material),
                pressProgress = if (pressed) 1f else 0f)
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
        val texture = BitmapShader(blur, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        val sourceArea = RectF(-card.left, -card.top, width - card.left, height - card.top)
        texture.setLocalMatrix(Matrix().apply {
            setScale(sourceArea.width() / blur.width, sourceArea.height() / blur.height)
            postTranslate(sourceArea.left, sourceArea.top)
        })
        val radius = minOf(24f * density, card.width() / 2f, card.height() / 2f)
        if (!lens.draw(canvas, card, backgroundPaint, texture, blur, sourceArea, radius, density,
                material, if (isPressed) 1f else 0f)) {
            val source = Rect((card.left / width.coerceAtLeast(1) * blur.width).toInt().coerceIn(0, blur.width - 1),
                (card.top / height.coerceAtLeast(1) * blur.height).toInt().coerceIn(0, blur.height - 1),
                ceil(card.right / width.coerceAtLeast(1) * blur.width).toInt().coerceIn(1, blur.width),
                ceil(card.bottom / height.coerceAtLeast(1) * blur.height).toInt().coerceIn(1, blur.height))
            canvas.drawBitmap(blur, source, card, backgroundPaint)
        }
    }

    /** The software path blurs a downscaled copy of the same real image, never a substitute chat scene. */
    private fun blurredBackdrop(): Bitmap? {
        val key = BlurKey(width, height, material.blur, backgroundRevision)
        if (blurredKey == key) return blurredBackground
        if (pendingBlurKey == key) return null
        clearBlurCache()
        val source = background?.takeUnless { it.isRecycled } ?: return null
        val sampleWidth = minOf(width.coerceAtLeast(1), 600)
        val sampleHeight = ceil(height.coerceAtLeast(1) * sampleWidth.toFloat() / width.coerceAtLeast(1))
            .toInt().coerceAtLeast(1)
        var ownsBlurTask = false
        try {
            val selectedMaterial = material
            val selectedDensity = density
            val reference = WeakReference(this)
            val main = android.os.Handler(android.os.Looper.getMainLooper())
            val executor = blurWorker ?: ThreadPoolExecutor(0, 1, 1L, TimeUnit.SECONDS,
                ArrayBlockingQueue<Runnable>(1), { task ->
                    Thread(task, "YanwaiGlassPreviewBlur").apply {
                        isDaemon = true
                        priority = Thread.NORM_PRIORITY - 1
                    }
                }).also { blurWorker = it }
            pendingBlurKey = key
            blurTasks++
            ownsBlurTask = true
            executor.execute {
                var result: Bitmap? = null
                var failure: Throwable? = null
                var scaled: Bitmap? = null
                try {
                    scaled = Bitmap.createScaledBitmap(source, sampleWidth, sampleHeight, true)
                    val pixels = IntArray(sampleWidth * sampleHeight)
                    scaled.getPixels(pixels, 0, sampleWidth, 0, 0, sampleWidth, sampleHeight)
                    AuraColorMatrix.applyInPlace(pixels)
                    val textureScale = sampleWidth.toFloat() / key.width.coerceAtLeast(1)
                    val radius = GlassBlur.radius(selectedMaterial.blurSigmaDp() * selectedDensity, textureScale)
                    val blurred = GlassBlur.single(pixels, sampleWidth, sampleHeight, radius)
                    result = Bitmap.createBitmap(blurred.pixels, sampleWidth, sampleHeight, Bitmap.Config.ARGB_8888)
                } catch (error: Exception) {
                    failure = error
                } catch (error: OutOfMemoryError) {
                    failure = error
                } finally { if (scaled !== source) scaled?.recycle() }
                val completed = result
                val failureReason = failure?.javaClass?.simpleName
                main.post {
                    val view = reference.get()
                    if (view == null) completed?.recycle()
                    else {
                        view.finishBlurTask()
                        if (failureReason != null) view.logRenderFailure(IllegalStateException(failureReason))
                        if (view.pendingBlurKey == key) view.pendingBlurKey = null
                        if (completed != null && view.isAttachedToWindow && view.width == key.width &&
                            view.height == key.height && view.material.blur == key.blur &&
                            view.backgroundRevision == key.revision) {
                            view.blurredBackground?.takeUnless { it.isRecycled }?.recycle()
                            view.blurredBackground = completed
                            view.blurredKey = key
                            view.invalidate()
                        } else completed?.recycle()
                    }
                }
            }
        } catch (error: Throwable) {
            pendingBlurKey = null
            if (ownsBlurTask) finishBlurTask()
            logRenderFailure(error)
        }
        return null
    }

    private fun drawTintAndRim(canvas: Canvas, radius: Float, pressed: Boolean) {
        val tint = GlassMaterialPreviewPolicy.tintAlpha(material)
        val tintAlpha = (tint * 255f + .5f).toInt()
        paint.style = Paint.Style.FILL
        paint.shader = LinearGradient(card.left, card.top, card.left + card.width() * .35f, card.bottom,
            Color.argb((tintAlpha * .90f).toInt(), 250, 254, 255),
            Color.argb((tintAlpha * .64f).toInt(), 216, 239, 237), Shader.TileMode.CLAMP)
        canvas.drawRoundRect(card, radius, radius, paint)
        paint.shader = LinearGradient(0f, card.top, 0f, card.top + minOf(25f * density, card.height() * .28f),
            0x1A132A32, Color.TRANSPARENT, Shader.TileMode.CLAMP)
        canvas.drawRoundRect(card, radius, radius, paint)
        paint.shader = null

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = density * 1.2f
        paint.color = Color.argb((0x70 * material.highlightAmount() + .5f).toInt(), 255, 255, 255)
        canvas.drawRoundRect(card, radius, radius, paint)
        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        paint.shader = null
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
        private val colorMatrixPaint = Paint().apply {
            colorFilter = ColorMatrixColorFilter(ColorMatrix(AuraColorMatrix.values))
        }
        private var lastBlurRadius = Float.NaN
        private var runtimePreview: Api33Preview? = null
        private var installedEffect: RenderEffect? = null

        fun record(width: Int, height: Int, drawSource: (Canvas) -> Unit) {
            node.setPosition(0, 0, width, height)
            val recording = node.beginRecording(width, height)
            try {
                val layer = recording.saveLayer(0f, 0f, width.toFloat(), height.toFloat(), colorMatrixPaint)
                try { drawSource(recording) } finally { recording.restoreToCount(layer) }
            } finally { node.endRecording() }
        }

        fun update(uniforms: GpuGlassGeometry.Uniforms) {
            if (Build.VERSION.SDK_INT >= 33) {
                val renderer = runtimePreview ?: Api33Preview().also { runtimePreview = it }
                val effect = renderer.update(uniforms)
                if (effect !== installedEffect) {
                    node.setRenderEffect(effect)
                    installedEffect = effect
                }
            } else if (lastBlurRadius != uniforms.blurRadius) {
                val blur = if (uniforms.blurRadius <= 0f) RenderEffect.createOffsetEffect(0f, 0f)
                    else RenderEffect.createBlurEffect(uniforms.blurRadius, uniforms.blurRadius, Shader.TileMode.CLAMP)
                node.setRenderEffect(blur)
                installedEffect = blur
                lastBlurRadius = uniforms.blurRadius
            }
        }

        fun draw(canvas: Canvas) { canvas.drawRenderNode(node) }

        fun close() {
            runCatching { node.setRenderEffect(null) }
            runCatching { node.discardDisplayList() }
            runtimePreview = null
            lastBlurRadius = Float.NaN
            installedEffect = null
        }
    }

    @RequiresApi(33)
    private class Api33Preview {
        private val shader = android.graphics.RuntimeShader(GlassLensShader.SOURCE)
        private var lastUniforms: GpuGlassGeometry.Uniforms? = null
        private var lastEffectKey: Pair<Float, Boolean>? = null
        private var lastEffect: RenderEffect? = null
        private var lastBlurRadius = Float.NaN
        private var blur: RenderEffect? = null
        private var lens: RenderEffect? = null

        fun update(uniforms: GpuGlassGeometry.Uniforms): RenderEffect {
            if (lastUniforms != uniforms) {
                shader.setFloatUniform("size", uniforms.sizeWidth, uniforms.sizeHeight)
                shader.setFloatUniform("offset", uniforms.offsetX, uniforms.offsetY)
                shader.setFloatUniform("cornerRadii", uniforms.cornerRadius, uniforms.cornerRadius,
                    uniforms.cornerRadius, uniforms.cornerRadius)
                shader.setFloatUniform("refractionHeight", uniforms.refractionHeight)
                shader.setFloatUniform("refractionAmount", uniforms.refractionAmount)
                shader.setFloatUniform("depthEffect", uniforms.depthEffect)
                shader.setFloatUniform("chromaticAberration", uniforms.chromaticAberration)
                lastUniforms = uniforms
            }
            val lensEnabled = uniforms.refractionHeight > 0f && uniforms.refractionAmount != 0f
            val key = uniforms.blurRadius to lensEnabled
            if (lastEffectKey == key) return requireNotNull(lastEffect)
            val blurEffect = if (blur == null || lastBlurRadius != uniforms.blurRadius) {
                (if (uniforms.blurRadius <= 0f) RenderEffect.createOffsetEffect(0f, 0f)
                    else RenderEffect.createBlurEffect(uniforms.blurRadius, uniforms.blurRadius, Shader.TileMode.CLAMP))
                    .also { blur = it; lastBlurRadius = uniforms.blurRadius }
            } else requireNotNull(blur)
            val next = if (lensEnabled) {
                val lensEffect = lens ?: RenderEffect.createRuntimeShaderEffect(shader, "content").also { lens = it }
                RenderEffect.createChainEffect(lensEffect, blurEffect)
            } else blurEffect
            lastEffectKey = key
            lastEffect = next
            return next
        }
    }
}
