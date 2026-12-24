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

/** Live locally blurred backdrop with a dense palette tint; content fades independently. */
// Injected into WeChat with its host context; module AppCompat themes/resources are not available.
@SuppressLint("AppCompatCustomView")
class FrostedAnalysisView @JvmOverloads constructor(context: Context, private val momentsSurface: Boolean = false) : TextView(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val bounds = RectF()
    private val strokeBounds = RectF()
    private val clip = Path()
    private val snapshotMatrix = Matrix()
    private val snapshotRootOrigin = IntArray(2)
    private val snapshotCardOrigin = IntArray(2)
    private var backdropShader: BitmapShader? = null
    private var shaderBackdrop: Snapshot? = null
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
        if (!content.loading) {
            if (wasLoading) refreshBackdrop()
            requestBackdropIfNeeded()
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
        requestBackdropIfNeeded()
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
        clip.reset(); clip.addRoundRect(bounds, radius, radius, Path.Direction.CW)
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
        backdropCapture?.refresh()
        requestBackdropIfNeeded()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        registerAttachedCard(this)
        val root = rootView
        backdropCapture = AnalysisCardBackdropCapture(this, root).also { it.updateVisibility() }
        ensureTrimCallbacks(context)
        requestBackdropIfNeeded()
    }

    override fun onDetachedFromWindow() {
        finishAnimations() // A recycled/detached card cannot return half faded or at an intermediate height.
        unregisterAttachedCard(this)
        backdropCapture?.close()
        backdropCapture = null
        releaseBackdrop()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (!excludingCapture) backdropCapture?.updateVisibility()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (!excludingCapture) backdropCapture?.updateVisibility()
    }

    private fun requestBackdropIfNeeded() {
        if ((rendered != null || desired != null) && rendered?.loading != true && desired?.loading != true) {
            backdropCapture?.updateVisibility()
        }
    }

    /** Publish one prepared frame atomically. Failed/obsolete captures never clear the visible frame. */
    internal fun acceptSharedBackdrop(value: AnalysisBackdropFrame, area: RectF, root: View,
        capturedLeft: Int, capturedTop: Int, release: () -> Unit) {
        if (!isAttachedToWindow || !isShown || windowVisibility != View.VISIBLE ||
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

    internal fun acceptBackdrop(value: AnalysisBackdropFrame?) {
        if (value == null || !isAttachedToWindow || !isShown ||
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
        previous?.release?.invoke()
        invalidate()
    }

    override fun draw(canvas: Canvas) {
        if (capturing) return
        if (surface.readSettings(ModulePrefs.analysisSettings())) updateTextPalette()
        val style = ModulePrefs.panelStyle
        val transparency = style.transparency
        val surfaceTransparency = style.transparency
        val checkpoint = canvas.save()
        canvas.clipPath(clip)
        paint.style = Paint.Style.FILL
        paint.alpha = 255
        paint.shader = null
        val loading = rendered?.loading == true || desired?.loading == true
        val frame = snapshot?.takeUnless { it.image.isRecycled }
        if (!loading && frame != null && AnalysisCardBackdrop.drawsBackdrop(true, style.blur)) {
            if (shaderBackdrop !== frame || backdropShader == null) {
                backdropShader = BitmapShader(frame.image, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                shaderBackdrop = frame
            }
            val mapping = AnalysisCardBackdrop.mapping(frame.image.width, frame.image.height,
                frame.area.left, frame.area.top, frame.area.width(), frame.area.height())
            if (mapping != null) {
                var deltaX = 0f
                var deltaY = 0f
                frame.root?.get()?.let { root ->
                    runCatching {
                        root.getLocationOnScreen(snapshotRootOrigin)
                        getLocationOnScreen(snapshotCardOrigin)
                        deltaX = (snapshotCardOrigin[0] - snapshotRootOrigin[0] - frame.capturedLeft).toFloat()
                        deltaY = (snapshotCardOrigin[1] - snapshotRootOrigin[1] - frame.capturedTop).toFloat()
                    }
                }
                val followed = AnalysisCardBackdrop.followOffset(mapping, deltaX, deltaY)
                snapshotMatrix.setScale(followed.scaleX, followed.scaleY)
                snapshotMatrix.postTranslate(followed.translateX, followed.translateY)
                requireNotNull(backdropShader).setLocalMatrix(snapshotMatrix)
            }
            paint.shader = backdropShader
            canvas.drawRect(bounds, paint)
            paint.shader = null
        }
        paint.shader = drawing.gradient(bounds.height(), frame != null, surfaceTransparency, dark, momentsSurface)
        canvas.drawRect(bounds, paint)
        paint.shader = null
        paint.color = if (momentsSurface) AnalysisCardBackdrop.momentsStrokeColor(dark)
            else if (dark) 0x558D9691 else 0x55828E87
        paint.alpha = 255
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = resources.displayMetrics.density
        canvas.drawRoundRect(strokeBounds, radius, radius, paint)
        paint.style = Paint.Style.FILL
        canvas.restoreToCount(checkpoint)
        super.draw(canvas)
    }

    private data class Snapshot(val image: Bitmap, val area: RectF, val release: (() -> Unit)?,
        val root: WeakReference<View>?, val capturedLeft: Int, val capturedTop: Int)

    companion object {
        internal var capturing = false
        @Volatile private var excludingCapture = false
        private val attachedCards = java.util.Collections.newSetFromMap(
            java.util.WeakHashMap<FrostedAnalysisView, Boolean>(),
        )

        internal fun withCaptureExcluded(block: () -> Unit) {
            val previousCapturing = capturing
            val previousExcludingCapture = excludingCapture
            capturing = true
            excludingCapture = true
            try {
                block()
            } finally {
                excludingCapture = previousExcludingCapture
                capturing = previousCapturing
            }
        }

        internal fun refreshAttachedPanels() {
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
