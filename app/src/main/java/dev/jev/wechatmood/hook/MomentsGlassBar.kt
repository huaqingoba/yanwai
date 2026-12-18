package dev.jev.wechatmood.hook

import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import dev.jev.wechatmood.core.MoodLog

/** Solid lower half of WeChat's joined native and extension action panel. */
internal class MomentsGlassBar(
    context: android.content.Context,
    initialStyle: MomentsNativeMenuStyle,
    private val geometryDiagnostic: () -> String = { "" },
) : LinearLayout(context) {
    private var nativeStyle = initialStyle
    private var entranceAnimator: ValueAnimator? = null
    private var entranceTargetHeight = 0
    private var entranceGeneration = 0
    private val separatorPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val layoutListener = OnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
        if (left != oldLeft || top != oldTop || right != oldRight || bottom != oldBottom) logPresentation("layout")
    }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        clipChildren = true
        clipToPadding = true
        clipToOutline = true
        outlineProvider = ViewOutlineProvider.BACKGROUND
        elevation = 2f * resources.displayMetrics.density
        setWillNotDraw(false)
        applySurface()
        addOnLayoutChangeListener(layoutListener)
    }

    fun setNativeStyle(style: MomentsNativeMenuStyle) {
        if (style == nativeStyle) return
        val surfaceChanged = style.fillColor != nativeStyle.fillColor ||
            style.cornerRadiusPx != nativeStyle.cornerRadiusPx
        nativeStyle = style
        var layoutChanged = surfaceChanged
        for (index in 0 until childCount) {
            val child = getChildAt(index)
            if (child.tag == DIVIDER_TAG) {
                child.background = ColorDrawable(style.dividerColor)
                val params = child.layoutParams as? LayoutParams
                if (params != null && (params.width != style.dividerWidth ||
                        params.height != style.dividerHeight.coerceAtLeast(1))) {
                    params.width = style.dividerWidth.coerceAtLeast(1)
                    params.height = style.dividerHeight.coerceAtLeast(1)
                    child.layoutParams = params
                    layoutChanged = true
                }
                continue
            }
            val actionIndex = child.tag as? Int ?: continue
            val textStyle = if (actionIndex == 0) style.likeText else style.commentText
            val label = (child as? android.view.ViewGroup)?.findViewWithTag<TextView>(LABEL_TAG)
            val icon = (child as? android.view.ViewGroup)?.findViewWithTag<View>(ICON_TAG)
            if (label != null) {
                if (label.currentTextColor != textStyle.color) label.setTextColor(textStyle.color)
                if (label.typeface != textStyle.typeface) {
                    label.typeface = textStyle.typeface
                    layoutChanged = true
                }
                layoutChanged = fitLabel(label, textStyle.sizePx, child.width) || layoutChanged
            }
            ((icon as? android.widget.ImageView)?.drawable as? MomentsActionIconDrawable)?.setColor(textStyle.color)
        }
        applySurface()
        invalidate()
        if (layoutChanged) requestLayout()
        logPresentation("nativeStyleChanged")
    }

    fun alignActionGeometry(width: Int, dividerWidth: Int, dividerCenter: Int, dividerHeight: Int) {
        if (width <= 0 || childCount == 0) return
        val widths = MomentsGlassBarLayout.actionWidths(width, dividerWidth, dividerCenter)
        val nextWeightSum = widths.sum().toFloat()
        var actionIndex = 0
        var changed = weightSum != nextWeightSum
        weightSum = nextWeightSum
        for (index in 0 until childCount) {
            val child = getChildAt(index)
            val params = child.layoutParams as? LayoutParams ?: continue
            if (child.tag == DIVIDER_TAG) {
                val nextWidth = dividerWidth.coerceAtLeast(1)
                val nextHeight = dividerHeight.coerceAtLeast(1)
                if (params.width != nextWidth || params.height != nextHeight) {
                    params.width = nextWidth
                    params.height = nextHeight
                    child.layoutParams = params
                    changed = true
                }
            } else if (child.tag is Int) {
                val nextWeight = widths.getOrNull(actionIndex)?.toFloat() ?: 1f
                actionIndex++
                if (params.weight != nextWeight) {
                    params.weight = nextWeight
                    child.layoutParams = params
                    changed = true
                }
            }
        }
        if (changed) requestLayout()
    }

    private fun fitLabel(label: TextView, nativeSizePx: Float, cellWidth: Int): Boolean {
        if (nativeSizePx <= 0f) return false
        var changed = false
        if (label.textSize != nativeSizePx) {
            label.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, nativeSizePx)
            changed = true
        }
        val targetSize = if (cellWidth > 0) {
            val available = (cellWidth - dp(16) - dp(4) - dp(2)).coerceAtLeast(1)
            val measuredAtNativeSize = label.paint.measureText(label.text?.toString().orEmpty())
            if (measuredAtNativeSize > available && measuredAtNativeSize > 0f)
                nativeSizePx * available / measuredAtNativeSize else nativeSizePx
        } else nativeSizePx
        if (label.textSize != targetSize) {
            label.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, targetSize)
            changed = true
        }
        return changed
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun applySurface() {
        background = nativeStyle.joinedBackground(top = false)
        invalidateOutline()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        post { logPresentation("attached") }
    }

    override fun onDetachedFromWindow() {
        entranceGeneration++
        entranceAnimator?.let { runCatching { it.cancel() } }
        entranceAnimator = null
        if (entranceTargetHeight > 0) applyFinalEntranceState(entranceTargetHeight)
        super.onDetachedFromWindow()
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

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0) return
        separatorPaint.color = nativeStyle.dividerColor
        separatorPaint.style = Paint.Style.STROKE
        separatorPaint.strokeWidth = 1f
        canvas.drawLine(0f, 0.5f, width.toFloat(), 0.5f, separatorPaint)
    }

    internal fun presentationState(): String {
        val host = parent as? android.view.ViewGroup
        val location = IntArray(2).also(::getLocationOnScreen)
        val visible = Rect()
        val hasVisibleBounds = getGlobalVisibleRect(visible)
        val hostBounds = IntArray(2).also { host?.getLocationOnScreen(it) }
        val ancestry = generateSequence(host as? View) { it.parent as? android.view.ViewGroup }.joinToString(">") { parentView ->
            val group = parentView as? android.view.ViewGroup
            "${parentView.javaClass.simpleName}[clip=${group?.clipChildren},pad=${group?.clipToPadding}]"
        }
        val children = (0 until childCount).joinToString("|") { index ->
            val child = getChildAt(index)
            val action = child as? android.view.ViewGroup
            val label = action?.findViewWithTag<TextView>(LABEL_TAG)
            val icon = action?.findViewWithTag<View>(ICON_TAG)
            val text = label?.text?.toString()?.replace(' ', '_') ?: "<divider>"
            val iconBounds = icon?.let { "${it.left},${it.top},${it.right},${it.bottom}" } ?: "-"
            val labelBounds = label?.let { "${it.left},${it.top},${it.right},${it.bottom}" } ?: "-"
            "#$index{text=$text,visibility=${child.visibility},measured=${child.measuredWidth}x${child.measuredHeight}," +
                "bounds=${child.left},${child.top},${child.right},${child.bottom},iconBounds=$iconBounds," +
                "labelBounds=$labelBounds,clickable=${child.isClickable}}"
        }
        return "parent=${host?.javaClass?.name} childIndex=${host?.indexOfChild(this)} childCount=${host?.childCount} " +
            "visibility=$visibility shown=$isShown attached=$isAttachedToWindow alpha=$alpha " +
            "measured=${measuredWidth}x$measuredHeight bounds=$left,$top,$right,$bottom size=${width}x$height " +
            "screen=${location[0]},${location[1]} visible=$hasVisibleBounds:${visible.toShortString()} " +
            "hostScreen=${hostBounds[0]},${hostBounds[1]} hostSize=${host?.width}x${host?.height} " +
            "sameWindow=${windowToken != null && windowToken === host?.windowToken} z=$z elevation=$elevation " +
            "clipToOutline=$clipToOutline backdrop=false children=[$children] " +
            "fill=${Integer.toHexString(nativeStyle.fillColor)} fillSource=${nativeStyle.fillSource} " +
            "ink=${Integer.toHexString(nativeStyle.likeText.color)},${Integer.toHexString(nativeStyle.commentText.color)} " +
            "textSizePx=${nativeStyle.likeText.sizePx},${nativeStyle.commentText.sizePx} " +
            "radiusPx=${nativeStyle.cornerRadiusPx} divider=${Integer.toHexString(nativeStyle.dividerColor)} " +
            "dividerSource=${nativeStyle.dividerSource} ${geometryDiagnostic()}"
    }

    private fun logPresentation(phase: String) {
        MoodLog.i("MOMENTS_GLASS_PRESENTATION phase=$phase ${presentationState()}")
    }

    private companion object {
        const val LABEL_TAG = "moments-native-label"
        const val ICON_TAG = "moments-native-icon"
        const val DIVIDER_TAG = "moments-native-divider"
        const val ENTRANCE_WATCHDOG_GRACE_MS = 250L
    }
}

internal class MomentsActionIconDrawable(
    private val density: Float,
    private val action: MomentsAction,
    color: Int,
) : android.graphics.drawable.Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.8f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private var iconColor = color
    private var requestedAlpha = 255
    private var filter: ColorFilter? = null

    fun setColor(color: Int) {
        if (iconColor == color) return
        iconColor = color
        invalidateSelf()
    }

    override fun draw(canvas: Canvas) {
        val bounds = bounds
        val side = minOf(bounds.width(), bounds.height()).toFloat()
        if (side <= 0f) return
        val scale = side / 24f
        paint.color = iconColor
        paint.colorFilter = filter
        paint.alpha = android.graphics.Color.alpha(iconColor) * requestedAlpha / 255
        canvas.save()
        canvas.translate(bounds.left + (bounds.width() - side) / 2f, bounds.top + (bounds.height() - side) / 2f)
        canvas.scale(scale, scale)
        if (action == MomentsAction.ANALYZE) drawAnalysis(canvas) else drawReply(canvas)
        canvas.restore()
    }

    private fun drawAnalysis(canvas: Canvas) {
        canvas.drawCircle(10.2f, 10.2f, 6.4f, paint)
        canvas.drawLine(14.8f, 14.8f, 20f, 20f, paint)
        canvas.drawLine(7.4f, 8.4f, 12.8f, 8.4f, paint)
        canvas.drawLine(7.4f, 11.2f, 11.2f, 11.2f, paint)
    }

    private fun drawReply(canvas: Canvas) {
        val path = android.graphics.Path().apply {
            moveTo(5f, 4f); lineTo(19f, 4f); quadTo(21f, 4f, 21f, 6f)
            lineTo(21f, 15f); quadTo(21f, 17f, 19f, 17f); lineTo(11f, 17f)
            lineTo(6f, 21f); lineTo(7f, 17f); lineTo(5f, 17f); quadTo(3f, 17f, 3f, 15f)
            lineTo(3f, 6f); quadTo(3f, 4f, 5f, 4f); close()
        }
        canvas.drawPath(path, paint)
        paint.style = Paint.Style.FILL
        canvas.drawCircle(8f, 10.5f, 0.9f, paint)
        canvas.drawCircle(12f, 10.5f, 0.9f, paint)
        canvas.drawCircle(16f, 10.5f, 0.9f, paint)
        paint.style = Paint.Style.STROKE
    }

    override fun setAlpha(alpha: Int) { requestedAlpha = alpha.coerceIn(0, 255); invalidateSelf() }
    override fun setColorFilter(colorFilter: ColorFilter?) { filter = colorFilter; paint.colorFilter = colorFilter; invalidateSelf() }
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    override fun getIntrinsicWidth(): Int = (18f * density).toInt()
    override fun getIntrinsicHeight(): Int = (18f * density).toInt()
}
