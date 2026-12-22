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
import android.view.Choreographer
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.animation.DecelerateInterpolator
import android.widget.TextView
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap
import dev.jev.wechatmood.core.CardPalette
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.glass.GlassEdges
import dev.jev.wechatmood.glass.GlassMaterial
import dev.jev.wechatmood.glass.GlassShape

/** Static blurred backdrop with a dense tint; content fades independently of the surface. */
// Injected into WeChat with its host context; module AppCompat themes/resources are not available.
@SuppressLint("AppCompatCustomView")
class FrostedAnalysisView @JvmOverloads constructor(context: Context, private val momentsSurface: Boolean = false) : TextView(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val bounds = RectF()
    private val strokeBounds = RectF()
    private val clip = Path()
    private val glassEdges = GlassEdges()
    private val snapshotMatrix = Matrix()
    private var matrixCrop: AnalysisCardBackdrop.CenterCrop? = null
    private val drawing = AnalysisCardDrawingCache { height, top, bottom ->
        LinearGradient(0f, 0f, 0f, height, top, bottom, Shader.TileMode.CLAMP)
    }
    private val surface = AnalysisCardSurfaceState()
    private val snapshotState = surface.snapshotState
    private var appearancePreview: Pair<Int, CardPalette>? = null
    private val dark get() = surface.palette.isDark(
        resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES)
    private var snapshot: Snapshot? = null
    private var backdrop: Backdrop? = null
    private var attachedRoot: View? = null
    private val radius get() = 18f * resources.displayMetrics.density
    private var contentAlpha = 1f
    private var snapshotReleased = false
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

    fun updateOpacity(opacity: Int, palette: CardPalette = surface.palette) {
        updateOpacity(opacity, palette, preview = false)
    }

    fun updateOpacity(opacity: Int, palette: CardPalette, preview: Boolean) {
        appearancePreview = if (preview) opacity to palette else null
        val opacityChanged = surface.updateOpacity(opacity)
        val paletteChanged = surface.updatePalette(palette)
        if (paletteChanged) updateTextPalette()
        if (opacityChanged || paletteChanged) invalidate()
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
            snapshotState.render(change)
            if (!content.loading) {
                if (wasLoading) snapshotState.refresh()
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

    /** Explicit reanalysis can take one new snapshot; routine content/scroll refreshes cannot. */
    fun refreshBackdrop() {
        if (momentsSurface) return
        snapshotState.refresh()
        requestBackdropIfNeeded()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (momentsSurface) return
        snapshotState.attach()
        val root = rootView
        attachedRoot = root
        ensureTrimCallbacks(context)
        backdrop = synchronized(backdrops) {
            backdrops.getOrPut(root) { Backdrop(root) }.also { it.add(this) }
        }
        if (snapshotReleased) {
            snapshotReleased = false
            snapshotState.refresh()
        }
        requestBackdropIfNeeded()
    }

    override fun onDetachedFromWindow() {
        finishAnimations() // A recycled/detached card cannot return half faded or at an intermediate height.
        if (momentsSurface) {
            super.onDetachedFromWindow()
            return
        }
        snapshotState.detach()
        val root = attachedRoot
        val currentBackdrop = backdrop
        currentBackdrop?.let {
            if (it.remove(this)) {
                it.close()
                if (root != null) synchronized(backdrops) {
                    if (backdrops[root] === it) backdrops.remove(root)
                }
            }
        }
        backdrop = null; attachedRoot = null
        super.onDetachedFromWindow()
    }

    private fun requestBackdropIfNeeded() {
        if (momentsSurface || (rendered == null && desired == null) ||
            rendered?.loading == true || desired?.loading == true) return
        if (snapshotState.needsCapture) backdrop?.request(this)
    }

    override fun draw(canvas: Canvas) {
        if (capturing) return // Exclude all analysis surfaces AND their text from the host snapshot.
        val preview = appearancePreview
        if (preview == null) {
            if (surface.readSettings(ModulePrefs.analysisSettings())) updateTextPalette()
        } else {
            surface.updateOpacity(preview.first)
            if (surface.updatePalette(preview.second)) updateTextPalette()
        }
        val checkpoint = canvas.save()
        canvas.clipPath(clip)
        paint.style = Paint.Style.FILL
        paint.alpha = 255 // Reset the translucent stroke alpha left by the previous frame.
        paint.shader = null
        val loading = rendered?.loading == true || desired?.loading == true
        val image = snapshot?.image?.takeUnless { it.isRecycled }?.takeUnless { momentsSurface }
        val crop = if (loading) null else image?.let {
            drawing.crop(it.width, it.height, bounds.width(), bounds.height())
        }
        if (loading) {
            paint.shader = drawing.gradient(bounds.height(), false, surface.opacity, dark, momentsSurface)
            canvas.drawRect(bounds, paint)
            paint.shader = null
            paint.color = if (surface.opacity == 0) Color.TRANSPARENT
                else if (dark) 0x6634403B else 0x66EEF3F0
            canvas.drawRoundRect(bounds, radius, radius, paint)
        } else if (AnalysisCardBackdrop.drawsBackdrop(hasSnapshot = crop != null, opacity = surface.opacity)) {
            val transform = requireNotNull(crop)
            if (matrixCrop !== transform) {
                snapshotMatrix.setScale(transform.scale, transform.scale)
                snapshotMatrix.postTranslate(transform.translateX, transform.translateY)
                matrixCrop = transform
            }
            paint.color = Color.WHITE
            canvas.drawBitmap(requireNotNull(image), snapshotMatrix, paint)
            // One full-card gradient: missing snapshots and 100% opacity use the opaque palette.
            paint.shader = drawing.gradient(bounds.height(), true, surface.opacity, dark, momentsSurface)
            canvas.drawRect(bounds, paint)
            paint.shader = null
        } else {
            // One full-card gradient: missing snapshots and 100% opacity use the opaque palette.
            paint.shader = drawing.gradient(bounds.height(), crop != null, surface.opacity, dark, momentsSurface)
            canvas.drawRect(bounds, paint)
            paint.shader = null
        }
        paint.color = if (momentsSurface) AnalysisCardBackdrop.momentsStrokeColor(dark)
            else if (dark) 0x32E3E8F0 else 0x322B2D34
        paint.alpha = ((paint.color ushr 24) * surface.opacity / 100f + .5f).toInt()
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = resources.displayMetrics.density
        canvas.drawRoundRect(strokeBounds, radius, radius, paint)
        paint.style = Paint.Style.FILL
        glassEdges.draw(canvas, bounds.width(), bounds.height(), radius, resources.displayMetrics.density, dark,
            surface.opacity / 100f)
        canvas.restoreToCount(checkpoint)
        super.draw(canvas)
    }

    private fun acceptSnapshot(value: Snapshot?): Bitmap? {
        if (!snapshotState.consume()) return null
        val previous = snapshot?.image
        snapshot = value
        invalidate()
        return previous
    }

    private fun releaseSnapshotForBackdrop(): Bitmap? {
        val image = snapshot?.image
        if (image != null) snapshotReleased = true
        snapshot = null
        matrixCrop = null
        invalidate()
        return image
    }

    private fun holdsSnapshot(image: Bitmap): Boolean = snapshot?.image === image

    private data class Snapshot(val image: Bitmap, val rootWidth: Int, val rootHeight: Int)

    private class Backdrop(root: View) : ViewTreeObserver.OnPreDrawListener, Choreographer.FrameCallback {
        private val rootReference = WeakReference(root)
        private val root get() = rootReference.get()
        private val cards = Collections.newSetFromMap(WeakHashMap<FrostedAnalysisView, Boolean>())
        private val pending = Collections.newSetFromMap(WeakHashMap<FrostedAnalysisView, Boolean>())
        private var lastCapture: Long? = null
        private var cachedFrame: Snapshot? = null
        private val schedule = AnalysisCardCaptureSchedule()
        private var observer: ViewTreeObserver? = null
        private val choreographer = Choreographer.getInstance()
        private var frameTimeNanos: Long? = null

        fun add(card: FrostedAnalysisView) { cards += card }

        fun remove(card: FrostedAnalysisView): Boolean {
            pending.remove(card)
            val image = card.releaseSnapshotForBackdrop()
            cards.remove(card)
            recycleIfUnreferenced(image)
            return cards.isEmpty()
        }

        fun request(card: FrostedAnalysisView) {
            if (root == null) return
            pending.add(card)
            if (observer?.isAlive != true) {
                choreographer.removeFrameCallback(this)
                schedule.stop()
                frameTimeNanos = null
                observer = root?.viewTreeObserver?.also { it.addOnPreDrawListener(this) }
            }
            wake()
        }

        private fun ready(): Boolean {
            val currentRoot = root ?: return false
            return currentRoot.width > 0 && currentRoot.height > 0 &&
                pending.any { it.snapshotState.needsCapture && it.width > 0 && it.height > 0 }
        }

        private fun wake() {
            if (schedule.request(ready())) {
                choreographer.postFrameCallback(this)
                root?.invalidate()
            }
        }

        override fun doFrame(frameTimeNanos: Long) {
            this.frameTimeNanos = frameTimeNanos
            schedule.frame()
            if (ready()) root?.invalidate() else this.frameTimeNanos = null
        }

        override fun onPreDraw(): Boolean {
            val currentRoot = root ?: return true
            if (capturing || currentRoot.width == 0 || currentRoot.height == 0) return true
            val ready = pending.filter { it.snapshotState.needsCapture && it.width > 0 && it.height > 0 }
            if (ready.isEmpty()) return true
            val frame = frameTimeNanos ?: run { wake(); return true }
            val value = captureFrame(frame)
            val released = Collections.newSetFromMap(IdentityHashMap<Bitmap, Boolean>())
            ready.forEach { it.acceptSnapshot(value)?.let(released::add); pending.remove(it) }
            released.forEach(::recycleIfUnreferenced)
            if (pending.isEmpty()) stopListening() // No capture listener remains while chatting/scrolling.
            else frameTimeNanos = null // A later layout must capture its own frame, not reuse a sleeping request's image.
            return true
        }

        private fun capture(): Snapshot? {
            val currentRoot = root ?: return null
            var image: Bitmap? = null
            return try {
                val scale = minOf(1f / AnalysisCardBackdrop.DOWNSAMPLE,
                    AnalysisCardBackdrop.MAX_WIDTH.toFloat() / currentRoot.width,
                    AnalysisCardBackdrop.MAX_HEIGHT.toFloat() / currentRoot.height)
                val w = (currentRoot.width * scale).toInt().coerceAtLeast(1)
                val h = (currentRoot.height * scale).toInt().coerceAtLeast(1)
                val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                image = bitmap
                bitmap.eraseColor(AnalysisCardBackdrop.opaqueTop)
                val canvas = Canvas(bitmap)
                canvas.scale(w.toFloat() / currentRoot.width, h.toFloat() / currentRoot.height)
                capturing = true
                currentRoot.draw(canvas)
                val pixels = IntArray(w * h)
                bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
                AnalysisCardBackdrop.soften(pixels, w, h)
                bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
                Snapshot(bitmap, currentRoot.width, currentRoot.height)
            } catch (error: Exception) {
                image?.recycle()
                MoodLog.e("CARD_SNAPSHOT_FAILED 使用配色回退", error)
                null // Settle once onto the 92% palette gradient; no content-area message.
            } finally { capturing = false }
        }

        private fun captureFrame(frame: Long): Snapshot? {
            if (lastCapture != frame) {
                val previous = cachedFrame
                cachedFrame = capture()
                lastCapture = frame
                recycleIfUnreferenced(previous?.image)
            }
            return cachedFrame
        }

        private fun recycleIfUnreferenced(image: Bitmap?) {
            if (image == null || image.isRecycled || cachedFrame?.image === image || cards.any { it.holdsSnapshot(image) }) return
            image.recycle()
        }

        fun trimMemory() {
            stopListening()
            pending.clear()
            val images = Collections.newSetFromMap(IdentityHashMap<Bitmap, Boolean>())
            cachedFrame?.image?.let(images::add)
            cachedFrame = null
            lastCapture = null
            cards.forEach { card ->
                card.releaseSnapshotForBackdrop()?.let(images::add)
                card.snapshotState.refresh()
                card.invalidate()
            }
            images.forEach(::recycleIfUnreferenced)
        }

        private fun stopListening() {
            choreographer.removeFrameCallback(this)
            schedule.stop()
            observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(this)
            observer = null
            frameTimeNanos = null
        }

        fun close() {
            stopListening()
            pending.clear()
            val image = cachedFrame?.image
            cachedFrame = null
            lastCapture = null
            recycleIfUnreferenced(image)
        }
    }

    companion object {
        private var capturing = false
        private val backdrops = WeakHashMap<View, Backdrop>()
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
            synchronized(backdrops) {
                if (trimApplication?.get() === application) return
                trimApplication = WeakReference(application)
                application.registerComponentCallbacks(trimCallbacks)
            }
        }

        private fun trimBackdrops() {
            val values = synchronized(backdrops) { backdrops.values.toList() }
            values.forEach { it.trimMemory() }
        }
    }
}
