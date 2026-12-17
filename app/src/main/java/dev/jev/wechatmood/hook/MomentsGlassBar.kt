package dev.jev.wechatmood.hook

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.LinearGradient
import android.view.View
import android.view.ViewTreeObserver
import android.animation.ValueAnimator
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
import dev.jev.wechatmood.core.MoodLog
import kotlin.math.ceil
import kotlin.math.floor

/** Independent translucent extension surface; the host's original Moments row is left untouched. */
internal class MomentsGlassBar(context: Context, private val backdropRoot: View) : LinearLayout(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val bounds = RectF()
    private val clip = Path()
    private var backdrop: Bitmap? = null
    private var captureFailed = false
    private var observer: ViewTreeObserver? = null
    private var entranceAnimator: ValueAnimator? = null
    private var entranceTargetHeight = 0
    private var entranceGeneration = 0
    private val radius get() = 10f * resources.displayMetrics.density

    private val captureListener = ViewTreeObserver.OnPreDrawListener {
        if (backdrop == null && !captureFailed) captureBackdrop()
        true
    }

    init {
        setWillNotDraw(false)
        background = null
        clipChildren = true
        clipToPadding = true
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        observer = backdropRoot.viewTreeObserver.also { it.addOnPreDrawListener(captureListener) }
        post { if (backdrop == null && !captureFailed) captureBackdrop() }
    }

    override fun onDetachedFromWindow() {
        entranceGeneration++
        entranceAnimator?.let { runCatching { it.cancel() } }
        entranceAnimator = null
        if (entranceTargetHeight > 0) applyFinalEntranceState(entranceTargetHeight)
        observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(captureListener)
        observer = null
        backdrop?.takeUnless { it.isRecycled }?.recycle()
        backdrop = null
        captureFailed = false
        super.onDetachedFromWindow()
    }

    /**
     * Reserve the complete row before doing an optional alpha entrance. A popup measurement must never
     * observe the extension at height zero, and a missed attach/post callback must leave it usable.
     */
    fun animateEntrance(targetHeight: Int) {
        if (targetHeight <= 0) return
        val generation = ++entranceGeneration
        entranceAnimator?.let { runCatching { it.cancel() } }
        entranceAnimator = null
        entranceTargetHeight = targetHeight
        applyFinalEntranceState(targetHeight)
        if (!isAttachedToWindow || parent == null) return
        postOnAnimation {
            if (generation != entranceGeneration) return@postOnAnimation
            if (parent == null || !isAttachedToWindow) {
                applyFinalEntranceState(targetHeight)
                return@postOnAnimation
            }
            // Keep the measured height fixed; only the optional decoration is animated.
            val animator = runCatching {
                alpha = 0f
                ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = MomentsGlassBarMotion.DURATION_MS
                    interpolator = DecelerateInterpolator()
                    addUpdateListener { frame ->
                        runCatching {
                            ensureEntranceHeight(targetHeight)
                            alpha = frame.animatedValue as Float
                        }.onFailure { error ->
                            MoodLog.w("MOMENTS_GLASS_ENTRANCE_FRAME_FAILED ${error.javaClass.simpleName}")
                            if (generation == entranceGeneration && entranceAnimator === frame) {
                                entranceAnimator = null
                                runCatching { frame.cancel() }
                                applyFinalEntranceState(targetHeight)
                            }
                        }
                    }
                }
            }.onFailure { error ->
                MoodLog.w("MOMENTS_GLASS_ENTRANCE_CREATE_FAILED ${error.javaClass.simpleName}")
                applyFinalEntranceState(targetHeight)
            }.getOrNull() ?: return@postOnAnimation
            runCatching {
                animator.addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        if (generation == entranceGeneration && entranceAnimator === animator) {
                            entranceAnimator = null
                            applyFinalEntranceState(targetHeight)
                        }
                    }
                })
                entranceAnimator = animator
                animator.start()
                // If the platform drops an animation callback, force the complete row back into view.
                postDelayed({
                    if (generation == entranceGeneration && entranceAnimator === animator) {
                        entranceAnimator = null
                        runCatching { animator.cancel() }
                        applyFinalEntranceState(targetHeight)
                    }
                }, MomentsGlassBarMotion.DURATION_MS + ENTRANCE_WATCHDOG_GRACE_MS)
            }.onFailure { error ->
                MoodLog.w("MOMENTS_GLASS_ENTRANCE_START_FAILED ${error.javaClass.simpleName}")
                if (generation == entranceGeneration) {
                    if (entranceAnimator === animator) entranceAnimator = null
                    runCatching { animator.cancel() }
                    applyFinalEntranceState(targetHeight)
                }
            }
        }
    }

    /** Reused popup rows skip the entrance animation but must still recover from any partial state. */
    fun ensureVisible(targetHeight: Int) {
        if (targetHeight <= 0) return
        entranceGeneration++
        entranceAnimator?.let { runCatching { it.cancel() } }
        entranceAnimator = null
        entranceTargetHeight = targetHeight
        applyFinalEntranceState(targetHeight)
    }

    private fun ensureEntranceHeight(targetHeight: Int) {
        val params = layoutParams ?: return
        if (params.height != targetHeight) {
            params.height = targetHeight
            layoutParams = params
            requestLayout()
        }
    }

    private fun applyFinalEntranceState(targetHeight: Int) {
        ensureEntranceHeight(targetHeight)
        visibility = View.VISIBLE
        alpha = 1f
    }

    private companion object {
        const val ENTRANCE_WATCHDOG_GRACE_MS = 250L
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        bounds.set(0f, 0f, w.toFloat(), h.toFloat())
        clip.reset()
        clip.addRoundRect(bounds, radius, radius, Path.Direction.CW)
    }

    override fun draw(canvas: Canvas) {
        val save = canvas.save()
        canvas.clipPath(clip)
        drawGlass(canvas)
        super.draw(canvas)
        canvas.restoreToCount(save)
    }

    private fun drawGlass(canvas: Canvas) {
        val dark = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        val image = backdrop?.takeUnless { it.isRecycled }
        if (image != null && backdropRoot.width > 0 && backdropRoot.height > 0) {
            val rootLocation = IntArray(2).also(backdropRoot::getLocationOnScreen)
            val barLocation = IntArray(2).also(this::getLocationOnScreen)
            val scaleX = image.width.toFloat() / backdropRoot.width
            val scaleY = image.height.toFloat() / backdropRoot.height
            val left = floor((barLocation[0] - rootLocation[0]) * scaleX).toInt().coerceIn(0, image.width - 1)
            val top = floor((barLocation[1] - rootLocation[1]) * scaleY).toInt().coerceIn(0, image.height - 1)
            val right = ceil((barLocation[0] - rootLocation[0] + width) * scaleX).toInt().coerceIn(left + 1, image.width)
            val bottom = ceil((barLocation[1] - rootLocation[1] + height) * scaleY).toInt().coerceIn(top + 1, image.height)
            canvas.drawBitmap(image, Rect(left, top, right, bottom), bounds, paint)
        } else {
            paint.shader = null
            paint.color = if (dark) 0x88313943.toInt() else 0x99F8FAFC.toInt()
            canvas.drawRoundRect(bounds, radius, radius, paint)
        }
        val tintTop = if (dark) 0x66303842.toInt() else 0x66FFFFFF
        val tintBottom = if (dark) 0x55323A45.toInt() else 0x66E8EEF2
        paint.shader = LinearGradient(0f, 0f, 0f, height.toFloat(), tintTop, tintBottom, Shader.TileMode.CLAMP)
        paint.color = Color.WHITE
        canvas.drawRoundRect(bounds, radius, radius, paint)
        paint.shader = null
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = resources.displayMetrics.density
        paint.color = if (dark) 0x77FFFFFF.toInt() else 0x88FFFFFF.toInt()
        val inset = paint.strokeWidth / 2f
        canvas.drawRoundRect(RectF(inset, inset, width - inset, height - inset), radius, radius, paint)
        paint.style = Paint.Style.FILL
    }

    private fun captureBackdrop() {
        val rootWidth = backdropRoot.width
        val rootHeight = backdropRoot.height
        if (rootWidth <= 0 || rootHeight <= 0) return
        var captured: Bitmap? = null
        try {
            val scale = minOf(1f / AnalysisCardBackdrop.DOWNSAMPLE,
                AnalysisCardBackdrop.MAX_WIDTH.toFloat() / rootWidth,
                AnalysisCardBackdrop.MAX_HEIGHT.toFloat() / rootHeight)
            val bitmapWidth = (rootWidth * scale).toInt().coerceAtLeast(1)
            val bitmapHeight = (rootHeight * scale).toInt().coerceAtLeast(1)
            captured = Bitmap.createBitmap(bitmapWidth, bitmapHeight, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(captured)
            canvas.scale(bitmapWidth.toFloat() / rootWidth, bitmapHeight.toFloat() / rootHeight)
            backdropRoot.draw(canvas)
            val pixels = IntArray(bitmapWidth * bitmapHeight)
            captured.getPixels(pixels, 0, bitmapWidth, 0, 0, bitmapWidth, bitmapHeight)
            AnalysisCardBackdrop.soften(pixels, bitmapWidth, bitmapHeight)
            captured.setPixels(pixels, 0, bitmapWidth, 0, 0, bitmapWidth, bitmapHeight)
            backdrop?.takeUnless { it.isRecycled }?.recycle()
            backdrop = captured
            observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(captureListener)
            observer = null
            invalidate()
        } catch (error: Exception) {
            captured?.takeUnless { it.isRecycled }?.recycle()
            captureFailed = true
            observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(captureListener)
            observer = null
            MoodLog.w("MOMENTS_GLASS_SNAPSHOT_FAILED ${error.javaClass.simpleName}")
            invalidate()
        }
    }
}
