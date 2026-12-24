package dev.jev.wechatmood.hook

import android.annotation.SuppressLint
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.graphics.*
import android.text.Spanned
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.TextView
import java.lang.ref.WeakReference
import dev.jev.wechatmood.core.CardPalette
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.glass.GlassEdges
import dev.jev.wechatmood.glass.GlassMaterial
import dev.jev.wechatmood.glass.GlassTintPolicy
import dev.jev.wechatmood.glass.GlassBackdrop
import dev.jev.wechatmood.glass.GlassLensShader
import dev.jev.wechatmood.glass.GlassShape

/** Live locally blurred backdrop with a dense palette tint; content fades independently. */
// Injected into WeChat with its host context; module AppCompat themes/resources are not available.
@SuppressLint("AppCompatCustomView")
class FrostedAnalysisView @JvmOverloads constructor(context: Context, private val momentsSurface: Boolean = false) : TextView(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val bounds = RectF()
    private val strokeBounds = RectF()
    private val clip = Path()
    private val glassEdges = GlassEdges()
    private val snapshotMatrix = Matrix()
    private val snapshotRootOrigin = IntArray(2)
    private val snapshotCardOrigin = IntArray(2)
    private var backdropShader: BitmapShader? = null
    private var shaderBackdrop: Snapshot? = null
    private val lensShader = GlassLensShader()
    private val drawing = AnalysisCardDrawingCache { height, top, bottom ->
        LinearGradient(0f, 0f, 0f, height, top, bottom, Shader.TileMode.CLAMP)
    }
    private val surface = AnalysisCardSurfaceState()
    private val dark get() = surface.palette.isDark(
        resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES)
    private var snapshot: Snapshot? = null
    private var backdropCapture: AnalysisCardBackdropCapture? = null
    private var backdropLogged = false
    private val radius get() = 18f * resources.displayMetrics.density
    private var contentAlpha = 1f
    private var contentAnimator: ValueAnimator? = null
    private var heightAnimator: ValueAnimator? = null
    private var desired: AnalysisCardMotion.Content? = null
    private var rendered: AnalysisCardMotion.Content? = null
    private var displayedHeight = 0
    private var targetHeight = 0
    private var loadingHeight = 0
    private var measuredCardWidth = 0
    private var formattedAvailableWidth = 0
    private var smoothNextMeasure = false
    private var entrancePending = false
    internal var onContentApplied: ((AnalysisCardMotion.Content, Int, Int) -> Unit)? = null

    init { updateTextPalette() }

    fun updatePalette(palette: CardPalette = surface.palette) {
        val paletteChanged = surface.updatePalette(palette)
        if (paletteChanged) updateTextPalette()
        if (paletteChanged) invalidate()
    }

    private fun updateTextPalette() {
        setTextColor(when {
            momentsSurface && dark -> 0xFFE1EEE6.toInt()
            momentsSurface -> 0xFF182B24.toInt()
            dark -> 0xFFF0F1F5.toInt()
            else -> 0xFF202229.toInt()
        })
        (text as? Spanned)?.getSpans(0, text.length, AnalysisCardLabelSpan::class.java)
            ?.forEach { it.dark = dark }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateGeometry()
        updateTextPalette()
        invalidate()
    }

    private fun curve() = when (AnalysisCardMotion.curve) {
        AnalysisCardMotion.Curve.DECELERATE -> DecelerateInterpolator()
    }

    fun render(content: AnalysisCardMotion.Content, change: AnalysisCardMotion.Change) {
        if (change == AnalysisCardMotion.Change.NONE) return
        val wasLoading = rendered?.loading == true || desired?.loading == true
        desired = content
        if (!momentsSurface) {
            if (!content.loading) {
                if (wasLoading) refreshBackdrop()
                requestBackdropIfNeeded()
            }
        }
        if (change == AnalysisCardMotion.Change.RINGS && rendered?.lines == content.lines &&
            rendered?.emotions?.map { it.label } == content.emotions.map { it.label }) {
            val spans = (text as? Spanned)?.getSpans(0, text.length, EmotionRingSpan::class.java)
            if (spans?.size == content.emotions.size) {
                spans.zip(content.emotions).forEach { (span, emotion) -> span.update(emotion) }
                rendered = content
                updateDescription(content)
                onContentApplied?.invoke(content, spans.size, formattedAvailableWidth)
                invalidate()
                return
            }
        }
        cancelContentAnimation()
        val animated = isAttachedToWindow && isShown && ValueAnimator.areAnimatorsEnabled()
        if (change == AnalysisCardMotion.Change.ENTER || change == AnalysisCardMotion.Change.DIRECT || !animated) {
            applyContent(content, false)
            contentAlpha = 1f
            if (change == AnalysisCardMotion.Change.ENTER && ValueAnimator.areAnimatorsEnabled()) {
                alpha = 0f
                scaleX = AnalysisCardMotion.ENTER_SCALE
                scaleY = AnalysisCardMotion.ENTER_SCALE
                translationY = AnalysisCardMotion.ENTER_TRANSLATION_DP * resources.displayMetrics.density
                entrancePending = true // Start only after the first nonzero content measurement.
            }
            invalidate()
        } else {
            fadeContent(0f, AnalysisCardMotion.CONTENT_OUT_MS) {
                applyContent(requireNotNull(desired), true)
                fadeContent(1f, AnalysisCardMotion.CONTENT_IN_MS)
            }
        }
    }

    private fun applyContent(content: AnalysisCardMotion.Content, smooth: Boolean) {
        loadingHeight = if (content.loading) maxOf(loadingHeight, displayedHeight) else 0
        smoothNextMeasure = smooth
        setFormattedContent(content, availableTextWidth())
        rendered = content
        updateDescription(content)
        onContentApplied?.invoke(content, diagnosticEmotionSpanCount(), formattedAvailableWidth)
    }

    private fun setFormattedContent(content: AnalysisCardMotion.Content, availableWidth: Int) {
        formattedAvailableWidth = availableWidth.coerceAtLeast(1)
        text = AnalysisCardText.format(content, resources.displayMetrics.density,
            formattedAvailableWidth, dark)
    }

    /**
     * MATCH_PARENT and WRAP_CONTENT are layout directives, not pixel widths.
     * Before the first measure the parent column is the only reliable source;
     * after measure, measuredWidth/width is authoritative. Keep a density
     * sized fallback so the loading ring is never squeezed to a single pixel.
     */
    private fun availableTextWidth(): Int {
        val parentView = parent as? ViewGroup
        val parentWidth = parentView?.let { maxOf(it.width, it.measuredWidth) } ?: 0
        val margins = (layoutParams as? ViewGroup.MarginLayoutParams)
        return AnalysisCardText.resolveAvailableWidth(
            layoutWidth = layoutParams?.width,
            measuredWidth = measuredWidth,
            viewWidth = width,
            parentWidth = parentWidth,
            paddingLeft = paddingLeft,
            paddingRight = paddingRight,
            parentPaddingLeft = parentView?.paddingLeft ?: 0,
            parentPaddingRight = parentView?.paddingRight ?: 0,
            marginLeft = margins?.leftMargin ?: 0,
            marginRight = margins?.rightMargin ?: 0,
            fallbackWidth = (AnalysisCardMotion.WIDTH_DP * resources.displayMetrics.density).toInt().coerceAtLeast(1),
        )
    }

    internal fun diagnosticAvailableWidth(): Int = availableTextWidth()

    internal fun diagnosticEmotionSpanCount(): Int =
        (text as? Spanned)?.getSpans(0, text.length, EmotionRingSpan::class.java)?.size ?: 0

    private fun updateDescription(content: AnalysisCardMotion.Content) {
        contentDescription = content.lines.joinToString("\n") { line ->
            if (line.emotion) content.emotions.joinToString("，") { "${it.label} ${it.percent}" }
            else line.text
        }
    }

    private fun cancelContentAnimation() {
        contentAnimator?.removeAllListeners()
        contentAnimator?.cancel()
        contentAnimator = null
    }

    private fun fadeContent(to: Float, durationMs: Long, after: (() -> Unit)? = null) {
        val animator = ValueAnimator.ofFloat(contentAlpha, to).apply {
            duration = durationMs
            interpolator = curve()
            addUpdateListener { contentAlpha = it.animatedValue as Float; invalidate() }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) { contentAnimator = null; after?.invoke() }
            })
        }
        contentAnimator = animator
        animator.start()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val actualWidth = availableTextWidth()
        val current = rendered ?: desired
        if (current != null && actualWidth != formattedAvailableWidth) {
            setFormattedContent(current, actualWidth)
            // The span metrics can change when MATCH_PARENT receives its real
            // width. Measure once more so height/wrapping follows the mounted
            // ring geometry instead of the pre-measure fallback.
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            onContentApplied?.invoke(current, diagnosticEmotionSpanCount(), formattedAvailableWidth)
        }
        val natural = maxOf(measuredHeight, loadingHeight)
        val cardWidth = measuredWidth
        if (displayedHeight == 0 || measuredCardWidth != cardWidth || !isAttachedToWindow || !ValueAnimator.areAnimatorsEnabled()) {
            heightAnimator?.cancel(); heightAnimator = null
            displayedHeight = natural
            targetHeight = natural
        } else if (natural != targetHeight) {
            heightAnimator?.cancel(); heightAnimator = null
            targetHeight = natural
            if (smoothNextMeasure) {
                val startHeight = displayedHeight
                heightAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = AnalysisCardMotion.HEIGHT_MS
                    interpolator = curve()
                    addUpdateListener {
                        displayedHeight = AnalysisCardMotion.heightAt(startHeight, natural, it.animatedValue as Float)
                        requestLayout()
                    }
                    start()
                }
            } else displayedHeight = natural
        }
        measuredCardWidth = cardWidth
        smoothNextMeasure = false
        setMeasuredDimension(cardWidth, displayedHeight)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (!momentsSurface) requestBackdropIfNeeded()
        if (entrancePending && isAttachedToWindow) {
            entrancePending = false
            animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f)
                .setDuration(AnalysisCardMotion.ENTER_MS).setInterpolator(curve()).start()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateGeometry()
    }

    private fun updateGeometry() {
        bounds.set(0f, 0f, width.toFloat(), height.toFloat().coerceAtLeast(1f))
        GlassShape.build(clip, bounds, radius)
        strokeBounds.set(bounds)
        val inset = resources.displayMetrics.density / 2
        strokeBounds.inset(inset, inset)
    }

    /** Fade just the text/rings: the frosted card surface remains fully drawn. */
    override fun onDraw(canvas: Canvas) {
        if (contentAlpha >= 1f) { super.onDraw(canvas); return }
        val checkpoint = canvas.saveLayerAlpha(0f, 0f, width.toFloat(), height.toFloat(), (contentAlpha * 255).toInt())
        super.onDraw(canvas)
        canvas.restoreToCount(checkpoint)
    }

    fun finishAnimations() {
        entrancePending = false
        animate().withEndAction(null).cancel()
        cancelContentAnimation()
        heightAnimator?.cancel(); heightAnimator = null
        val settledHeight = targetHeight
        val needsLayout = displayedHeight != settledHeight
        displayedHeight = settledHeight
        desired?.takeIf { it != rendered }?.let { applyContent(it, false) }
        alpha = 1f; scaleX = 1f; scaleY = 1f; translationY = 0f; contentAlpha = 1f
        if (needsLayout) requestLayout()
        invalidate()
    }

    fun close(after: () -> Unit) {
        // Closing during entry must fade from the current frame, never snap back to alpha/scale 1.
        entrancePending = false
        animate().withEndAction(null).cancel()
        cancelContentAnimation()
        heightAnimator?.cancel(); heightAnimator = null
        if (!isAttachedToWindow || !isShown || !ValueAnimator.areAnimatorsEnabled()) { after(); return }
        animate().alpha(0f).scaleX(AnalysisCardMotion.CLOSE_SCALE).scaleY(AnalysisCardMotion.CLOSE_SCALE)
            .setDuration(AnalysisCardMotion.CLOSE_MS).setInterpolator(curve()).withEndAction(after).start()
    }

    /** Explicit reanalysis invalidates in-flight pixels and requests the next throttled frame. */
    fun refreshBackdrop() {
        if (momentsSurface) return
        backdropCapture?.refresh()
        requestBackdropIfNeeded()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        registerAttachedCard(this)
        if (momentsSurface) return
        val root = rootView
        backdropCapture = AnalysisCardBackdropCapture(this, root).also { it.updateVisibility() }
        ensureTrimCallbacks(context)
        requestBackdropIfNeeded()
    }

    override fun onDetachedFromWindow() {
        finishAnimations() // A recycled/detached card cannot return half faded or at an intermediate height.
        unregisterAttachedCard(this)
        if (momentsSurface) {
            super.onDetachedFromWindow()
            return
        }
        backdropCapture?.close()
        backdropCapture = null
        releaseBackdrop()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (!excludingGpuCapture) backdropCapture?.updateVisibility()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (!excludingGpuCapture) backdropCapture?.updateVisibility()
    }

    private fun requestBackdropIfNeeded() {
        if (!momentsSurface && (rendered != null || desired != null) &&
            rendered?.loading != true && desired?.loading != true) {
            backdropCapture?.updateVisibility()
        }
    }

    /** Publish one prepared frame atomically. Failed/obsolete captures never clear the visible frame. */
    internal fun acceptSharedBackdrop(value: GlassBackdrop, area: RectF, root: View,
        capturedLeft: Int, capturedTop: Int, release: () -> Unit) {
        if (momentsSurface || !isAttachedToWindow || !isShown || windowVisibility != View.VISIBLE ||
            value.image.isRecycled) {
            release()
            return
        }
        val previous = snapshot
        snapshot = Snapshot(value.image, RectF(area), release, WeakReference(root), capturedLeft, capturedTop)
        backdropShader = null
        shaderBackdrop = null
        previous?.release?.invoke()
        if (!backdropLogged) {
            backdropLogged = true
            MoodLog.i("ANALYSIS_CARD_BACKDROP w=${value.image.width} h=${value.image.height} areaW=${area.width()}")
        }
        invalidate()
    }

    internal fun acceptBackdrop(value: GlassBackdrop?) {
        if (momentsSurface || value == null || !isAttachedToWindow || !isShown ||
            windowVisibility != View.VISIBLE || value.image.isRecycled) {
            value?.recycle()
            return
        }
        val previous = snapshot
        snapshot = Snapshot(value.image, RectF(value.area), { value.recycle() }, null, 0, 0)
        backdropShader = null
        shaderBackdrop = null
        previous?.release?.invoke()
        if (!backdropLogged) {
            backdropLogged = true
            MoodLog.i("ANALYSIS_CARD_BACKDROP w=${value.image.width} h=${value.image.height} areaW=${value.area.width()}")
        }
        invalidate()
    }

    /** Low-memory trim releases the current frame and invalidates any outstanding publication. */
    internal fun releaseBackdropForTrim() {
        releaseBackdrop()
    }

    private fun releaseBackdrop() {
        val previous = snapshot
        snapshot = null
        backdropShader = null
        shaderBackdrop = null
        lensShader.release()
        previous?.release?.invoke()
        invalidate()
    }

    override fun draw(canvas: Canvas) {
        if (capturing) return // Exclude all analysis surfaces AND their text from the host snapshot.
        if (surface.readSettings(ModulePrefs.analysisSettings())) updateTextPalette()
        val material = ModulePrefs.glassMaterial
        val glassBackgroundOpacity = material.backgroundOpacityPercent()
        val glassVeilScale = GlassTintPolicy.glassVeilScale(material.transparencyAmount())
        val surfaceOpacity = (glassBackgroundOpacity * glassVeilScale).toInt().coerceIn(0, 100)
        val checkpoint = canvas.save()
        canvas.clipPath(clip)
        paint.style = Paint.Style.FILL
        paint.alpha = 255 // Reset the translucent stroke alpha left by the previous frame.
        paint.shader = null
        val loading = rendered?.loading == true || desired?.loading == true
        val frame = snapshot?.takeUnless { it.image.isRecycled }?.takeUnless { momentsSurface }
        val wantsBackdrop = AnalysisCardBackdrop.drawsBackdrop(hasSnapshot = true, opacity = surfaceOpacity)
        val gpuDrawn = !loading && wantsBackdrop && backdropCapture?.drawGpu(canvas) == true
        val gpuMode = backdropCapture?.isGpuMode() == true
        if (loading) {
            paint.shader = drawing.gradient(bounds.height(), false, surfaceOpacity, dark, momentsSurface)
            canvas.drawRect(bounds, paint)
            paint.shader = null
            paint.color = if (surfaceOpacity == 0) Color.TRANSPARENT
                else if (dark) 0x6634403B else 0x66EEF3F0
            canvas.drawRoundRect(bounds, radius, radius, paint)
        } else if (gpuDrawn) {
            paint.shader = drawing.gradient(bounds.height(), true, surfaceOpacity, dark, momentsSurface)
            paint.alpha = 255
            canvas.drawRect(bounds, paint)
            paint.shader = null
        } else if (!gpuMode && AnalysisCardBackdrop.drawsBackdrop(hasSnapshot = frame != null, opacity = surfaceOpacity)) {
            val current = requireNotNull(frame)
            if (shaderBackdrop !== current || backdropShader == null) {
                val texture = BitmapShader(current.image, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                backdropShader = texture
                shaderBackdrop = current
            }
            paint.color = Color.WHITE
            val texture = requireNotNull(backdropShader)
            val mapping = AnalysisCardBackdrop.mapping(current.image.width, current.image.height,
                current.area.left, current.area.top, current.area.width(), current.area.height())
            if (mapping != null) {
                var deltaX = 0f
                var deltaY = 0f
                current.root?.get()?.let { root ->
                    runCatching {
                        root.getLocationOnScreen(snapshotRootOrigin)
                        getLocationOnScreen(snapshotCardOrigin)
                        deltaX = (snapshotCardOrigin[0] - snapshotRootOrigin[0] - current.capturedLeft).toFloat()
                        deltaY = (snapshotCardOrigin[1] - snapshotRootOrigin[1] - current.capturedTop).toFloat()
                    }
                }
                val followed = AnalysisCardBackdrop.followOffset(mapping, deltaX, deltaY)
                snapshotMatrix.setScale(followed.scaleX, followed.scaleY)
                snapshotMatrix.postTranslate(followed.translateX, followed.translateY)
                texture.setLocalMatrix(snapshotMatrix)
            }
            if (lensShader.draw(canvas, bounds, paint, texture, current.image, current.area,
                    radius, resources.displayMetrics.density, material)) {
                // The Aura lens runs after the matrix/blur prepared in the shared backdrop.
            } else {
                paint.shader = texture
                canvas.drawRect(bounds, paint)
                paint.shader = null
            }
            // One palette tint remains independently adjustable above the live sample.
            paint.shader = drawing.gradient(bounds.height(), true, surfaceOpacity, dark, momentsSurface)
            paint.alpha = 255
            canvas.drawRect(bounds, paint)
            paint.shader = null
        } else {
            // Missing frames and 100% opacity use the readable opaque palette fallback.
            paint.shader = drawing.gradient(bounds.height(), frame != null, surfaceOpacity, dark, momentsSurface)
            paint.alpha = 255
            canvas.drawRect(bounds, paint)
            paint.shader = null
        }
        paint.color = if (momentsSurface) AnalysisCardBackdrop.momentsStrokeColor(dark)
            else if (dark) 0x32E3E8F0 else 0x322B2D34
        paint.alpha = ((paint.color ushr 24) * surfaceOpacity / 100f + .5f).toInt()
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = resources.displayMetrics.density
        canvas.drawRoundRect(strokeBounds, radius, radius, paint)
        paint.style = Paint.Style.FILL
        glassEdges.draw(canvas, bounds.width(), bounds.height(), radius, resources.displayMetrics.density, dark,
            material.highlightAmount())
        canvas.restoreToCount(checkpoint)
        super.draw(canvas)
    }

    private data class Snapshot(val image: Bitmap, val area: RectF, val release: (() -> Unit)?,
        val root: WeakReference<View>?, val capturedLeft: Int, val capturedTop: Int)

    companion object {
        internal var capturing = false
        @Volatile private var excludingGpuCapture = false
        private val attachedCards = java.util.Collections.newSetFromMap(
            java.util.WeakHashMap<FrostedAnalysisView, Boolean>(),
        )

        internal fun withGpuCaptureExcluded(source: View, block: () -> Unit) {
            val previousCapturing = capturing
            val previousExcludingGpuCapture = excludingGpuCapture
            capturing = true
            excludingGpuCapture = true
            try {
                block()
            } finally {
                excludingGpuCapture = previousExcludingGpuCapture
                capturing = previousCapturing
            }
        }

        internal fun refreshAttachedMaterials() {
            val cards = synchronized(attachedCards) { attachedCards.toList() }
            cards.forEach {
                it.backdropCapture?.refresh()
                it.invalidate()
            }
        }

        private fun registerAttachedCard(card: FrostedAnalysisView) = synchronized(attachedCards) {
            attachedCards.add(card)
        }

        private fun unregisterAttachedCard(card: FrostedAnalysisView) = synchronized(attachedCards) {
            attachedCards.remove(card)
        }

        private var trimApplication: WeakReference<Context>? = null
        private val trimCallbacks = object : ComponentCallbacks2 {
            override fun onConfigurationChanged(newConfig: Configuration) = Unit
            override fun onLowMemory() = trimBackdrops()
            override fun onTrimMemory(level: Int) {
                if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) trimBackdrops()
            }
        }

        private fun ensureTrimCallbacks(context: Context) {
            val application = runCatching {
                context.javaClass.getMethod("getApplicationContext").invoke(context) as? Context
            }.getOrNull() ?: return
            synchronized(trimCallbacks) {
                if (trimApplication?.get() === application) return
                trimApplication = WeakReference(application)
                runCatching { application.registerComponentCallbacks(trimCallbacks) }
            }
        }

        private fun trimBackdrops() {
            trimCaptureInstances()
        }

        private val captures = java.util.Collections.newSetFromMap(
            java.util.WeakHashMap<AnalysisCardBackdropCapture, Boolean>(),
        )

        internal fun registerCapture(capture: AnalysisCardBackdropCapture) = synchronized(captures) { captures.add(capture) }
        internal fun unregisterCapture(capture: AnalysisCardBackdropCapture) = synchronized(captures) { captures.remove(capture) }
        private fun trimCaptureInstances() {
            val values = synchronized(captures) { captures.toList() }
            values.forEach(AnalysisCardBackdropCapture::trimMemory)
        }
    }
}
