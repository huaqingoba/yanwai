package dev.jev.wechatmood.hook

import android.animation.ValueAnimator
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.glass.GlassBackdrop
import dev.jev.wechatmood.glass.GlassMaterial
import dev.jev.wechatmood.glass.LiquidGlass
import dev.jev.wechatmood.glass.LiquidGlassDrawable

/** Independent sampled-glass extension row; the host's original Moments row is left untouched. */
internal class MomentsGlassBar(
    context: android.content.Context,
    private val backdropRoot: View,
    initialTextColor: Int,
    private val geometryDiagnostic: () -> String = { "" },
) : LinearLayout(context) {
    private var nativeTextColor = initialTextColor
    private var glass = makeSurface(initialTextColor)
    private var observer: ViewTreeObserver? = null
    private var entranceAnimator: ValueAnimator? = null
    private var entranceTargetHeight = 0
    private var entranceGeneration = 0
    private var capturedBounds = false
    private var captureFailed = false
    private var drawStateLogged = false
    private val radiusDp = 10f
    private val radius get() = radiusDp * resources.displayMetrics.density
    private val capture = Runnable { captureBackdrop("settled") }
    private val captureListener = ViewTreeObserver.OnPreDrawListener {
        if (!capturedBounds && !captureFailed) captureBackdrop("preDraw")
        true
    }
    private val layoutListener = OnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
        if (left != oldLeft || top != oldTop || right != oldRight || bottom != oldBottom) {
            capturedBounds = false
            captureFailed = false
            scheduleBackdropCapture()
            logPresentation("layout")
        }
    }

    init {
        orientation = HORIZONTAL
        clipChildren = true
        clipToPadding = true
        clipToOutline = true
        outlineProvider = ViewOutlineProvider.BACKGROUND
        background = glass
        elevation = 2f * resources.displayMetrics.density
        addOnLayoutChangeListener(layoutListener)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        capturedBounds = false
        observer = viewTreeObserver.also { it.addOnPreDrawListener(captureListener) }
        scheduleBackdropCapture()
        post { logPresentation("attached") }
    }

    override fun onDetachedFromWindow() {
        entranceGeneration++
        entranceAnimator?.let { runCatching { it.cancel() } }
        entranceAnimator = null
        removeCallbacks(capture)
        if (entranceTargetHeight > 0) applyFinalEntranceState(entranceTargetHeight)
        observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(captureListener)
        observer = null
        glass.setBackdrop(null)
        capturedBounds = false
        captureFailed = false
        super.onDetachedFromWindow()
    }

    fun setNativeTextColor(color: Int) {
        nativeTextColor = color
        for (index in 0 until childCount) (getChildAt(index) as? TextView)?.setTextColor(color)
        val replacement = makeSurface(color)
        glass.setBackdrop(null)
        glass = replacement
        background = replacement
        if (width > 0 && height > 0) replacement.setBounds(0, 0, width, height)
        capturedBounds = false
        captureFailed = false
        if (isAttachedToWindow) scheduleBackdropCapture()
        invalidate()
        logPresentation("inkChanged")
    }

    private fun makeSurface(textColor: Int): LiquidGlassDrawable {
        val darkSurface = MomentsGlassPalette.usesDarkSurface(textColor)
        val fill = MomentsGlassPalette.fillForText(textColor)
        val border = if (darkSurface) 0x88FFFFFF.toInt() else 0x88718A7E.toInt()
        return LiquidGlass.surface(this, radiusDp = radiusDp, fill = fill,
            tintAlpha = MomentsGlassPalette.tintAlphaForText(textColor), border = border)
    }

    /** Reserve the second row before animating, then restore alpha even if a host drops callbacks. */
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
                            post { logPresentation("entranceComplete") }
                        }
                    }
                })
                entranceAnimator = animator
                animator.start()
                postDelayed({
                    if (generation == entranceGeneration && entranceAnimator === animator) {
                        entranceAnimator = null
                        runCatching { animator.cancel() }
                        applyFinalEntranceState(targetHeight)
                        logPresentation("entranceWatchdog")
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

    /** Reused popup rows skip the entrance animation but still recover their complete render state. */
    fun ensureVisible(targetHeight: Int) {
        if (targetHeight <= 0) return
        entranceGeneration++
        entranceAnimator?.let { runCatching { it.cancel() } }
        entranceAnimator = null
        entranceTargetHeight = targetHeight
        applyFinalEntranceState(targetHeight)
        if (isAttachedToWindow) scheduleBackdropCapture()
        logPresentation("ensureVisible")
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
        bringToFront()
    }

    private fun scheduleBackdropCapture() {
        removeCallbacks(capture)
        if (isAttachedToWindow && isShown) postDelayed(capture, GlassMaterial.SETTLE_MS)
    }

    private fun captureBackdrop(phase: String) {
        // A pre-draw capture supersedes the delayed settle callback for the same bounds.
        removeCallbacks(capture)
        if (!isAttachedToWindow || width <= 0 || height <= 0) return
        val backdrop = GlassBackdrop.capture(backdropRoot, this)
        glass.setBackdrop(backdrop)
        capturedBounds = true
        captureFailed = backdrop == null && GlassMaterial.supportsBlur(android.os.Build.VERSION.SDK_INT)
        invalidate()
        if (captureFailed) MoodLog.w("MOMENTS_GLASS_BACKDROP_FAILED phase=$phase api=${android.os.Build.VERSION.SDK_INT}")
        else MoodLog.i("MOMENTS_GLASS_BACKDROP phase=$phase sampled=${backdrop != null} api=${android.os.Build.VERSION.SDK_INT} " +
            "bounds=${width}x$height ink=${Integer.toHexString(nativeTextColor)} " +
            "fill=${Integer.toHexString(MomentsGlassPalette.fillForText(nativeTextColor))}")
        logPresentation("capture:$phase")
        observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(captureListener)
        observer = null
    }

    override fun draw(canvas: android.graphics.Canvas) {
        super.draw(canvas)
        if (!drawStateLogged) {
            drawStateLogged = true
            post { logPresentation("firstDraw") }
        }
    }

    internal fun presentationState(): String {
        val host = parent as? ViewGroup
        val location = IntArray(2).also(::getLocationOnScreen)
        val visible = Rect()
        val hasVisibleBounds = getGlobalVisibleRect(visible)
        val hostBounds = IntArray(2).also { host?.getLocationOnScreen(it) }
        val ancestry = generateSequence(host as? View) { it.parent as? ViewGroup }.joinToString(">") { parentView ->
            val group = parentView as? ViewGroup
            "${parentView.javaClass.simpleName}[clip=${group?.clipChildren},pad=${group?.clipToPadding}]"
        }
        val children = (0 until childCount).joinToString("|") { index ->
            val child = getChildAt(index)
            val text = (child as? TextView)?.text?.toString()?.replace(' ', '_') ?: "<divider>"
            "#$index{text=$text,visibility=${child.visibility},measured=${child.measuredWidth}x${child.measuredHeight}," +
                "bounds=${child.left},${child.top},${child.right},${child.bottom},clickable=${child.isClickable}}"
        }
        return "parent=${host?.javaClass?.name} childIndex=${host?.indexOfChild(this)} childCount=${host?.childCount} " +
            "visibility=$visibility shown=$isShown attached=$isAttachedToWindow alpha=$alpha " +
            "measured=${measuredWidth}x$measuredHeight bounds=$left,$top,$right,$bottom size=${width}x$height " +
            "screen=${location[0]},${location[1]} visible=$hasVisibleBounds:${visible.toShortString()} " +
            "hostScreen=${hostBounds[0]},${hostBounds[1]} hostSize=${host?.width}x${host?.height} " +
            "sameWindow=${windowToken != null && windowToken === host?.windowToken} z=$z elevation=$elevation " +
            "clipToOutline=$clipToOutline backdrop=${glass.hasBackdrop} children=[$children] fill=" +
            "${Integer.toHexString(MomentsGlassPalette.fillForText(nativeTextColor))} " +
            "ink=${Integer.toHexString(nativeTextColor)} ancestry=$ancestry ${geometryDiagnostic()}"
    }

    private fun logPresentation(phase: String) {
        MoodLog.i("MOMENTS_GLASS_PRESENTATION phase=$phase ${presentationState()}")
    }

    private companion object {
        const val ENTRANCE_WATCHDOG_GRACE_MS = 250L
    }
}
