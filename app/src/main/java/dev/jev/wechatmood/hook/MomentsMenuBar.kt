package dev.jev.wechatmood.hook

import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.animation.Animation
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.ScaleAnimation
import android.view.animation.TranslateAnimation
import android.widget.LinearLayout
import android.widget.TextView
import dev.jev.wechatmood.core.MoodLog

/** Rounded lower row of the extended Moments menu. */
internal class MomentsMenuBar(
    context: android.content.Context,
    initialStyle: MomentsMenuStyle,
    private val geometryDiagnostic: () -> String = { "" },
) : LinearLayout(context) {
    private var nativeStyle = initialStyle
    private var entranceAnimator: ValueAnimator? = null
    private var popupEntranceAnimation: Animation? = null
    private var entranceTargetHeight = 0
    private var entranceGeneration = 0
    private var preparedWidth = 0
    private var preparedRowHeight = 0
    private var preparingGeometry = false
    private var presentationOpenPhase = "initial"
    private val layoutListener = OnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
        if (left != oldLeft || top != oldTop || right != oldRight || bottom != oldBottom)
            logPresentation("${presentationOpenPhase}_layout")
    }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        clipChildren = true
        clipToPadding = true
        clipToOutline = false
        elevation = 0f
        setWillNotDraw(false)
        applySurface()
        addOnLayoutChangeListener(layoutListener)
    }

    private val dividerLine = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    /** Restore the thin horizontal seam the glass drawable used to paint between the native and extension rows. */
    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        val width = width.toFloat()
        val height = height.toFloat()
        if (width <= 0f || height <= 0f) return
        val inset = minOf(nativeStyle.cornerRadiusPx, width / 2f).coerceAtLeast(0f)
        if (width - inset * 2f <= 0f) return
        val base = nativeStyle.dividerColor
        dividerLine.color = Color.argb(255, Color.red(base), Color.green(base), Color.blue(base))
        dividerLine.strokeWidth = resources.displayMetrics.density.coerceAtLeast(1f)
        val y = dividerLine.strokeWidth / 2f
        canvas.drawLine(inset, y, width - inset, y, dividerLine)
    }

    fun setNativeStyle(style: MomentsMenuStyle) {
        if (style == nativeStyle) return
        val surfaceChanged = style.fillColor != nativeStyle.fillColor ||
            style.cornerRadiusPx != nativeStyle.cornerRadiusPx
        nativeStyle = style
        var layoutChanged = surfaceChanged
        for (index in 0 until childCount) {
            val child = getChildAt(index)
            if (child.tag == DIVIDER_TAG) {
                child.background = dividerBackground(nativeStyle.dividerColor)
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
            }
            ((icon as? android.widget.ImageView)?.drawable as? MomentsActionIconDrawable)?.setColor(textStyle.color)
        }
        if (width > 0) alignActionGeometry(width, style.dividerWidth, style.dividerHeight)
        applySurface()
        invalidate()
        if (layoutChanged) requestLayout()
        logPresentation("nativeStyleChanged")
    }

    fun alignActionGeometry(width: Int, dividerWidth: Int, dividerHeight: Int) {
        if (width <= 0 || childCount == 0) return
        applyActionGeometry(width, dividerWidth, dividerHeight, requestLayout = true)
    }

    /**
     * Configure action cells before LinearLayout measures its children.  On the first
     * detail/list opening the host has not laid out the native row yet, so waiting for
     * positionExtension() leaves weighted labels with their construction-time width for
     * one frame.  An exact width is already available in the parent measure spec; use it
     * to install the cell-local label width before super.onMeasure().
     */
    private fun applyActionGeometry(width: Int, dividerWidth: Int, dividerHeight: Int,
        requestLayout: Boolean) {
        if (width <= 0 || childCount == 0) return
        val actionViews = (0 until childCount).mapNotNull { index ->
            getChildAt(index).takeIf { it.tag is Int } as? LinearLayout
        }
        if (actionViews.isEmpty()) return
        val labels = actionViews.map { button ->
            button.findViewWithTag<TextView>(LABEL_TAG)?.text?.toString().orEmpty()
        }
        val rowHeight = actionViews.firstOrNull()?.let { button ->
            button.height.takeIf { it > 0 }
                ?: (button.layoutParams as? LayoutParams)?.height?.takeIf { it > 0 }
        } ?: preparedRowHeight.takeIf { it > 0 } ?: 1
        val preparedActions = MomentsMenuBarLayout.prepareActions(width, rowHeight, dividerWidth,
            labels, resources.displayMetrics.density)
        val widths = preparedActions.map { it.cellWidth }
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
                val index = actionIndex
                val cellWidth = widths.getOrNull(index) ?: 1
                val nextWeight = cellWidth.toFloat()
                actionIndex++
                if (params.weight != nextWeight) {
                    params.weight = nextWeight
                    child.layoutParams = params
                    changed = true
                }
                val rowHeight = child.height.takeIf { it > 0 } ?: child.layoutParams.height
                (child as? LinearLayout)?.let { configureAction(it, cellWidth, rowHeight.coerceAtLeast(1)) }
            }
        }
        preparedWidth = width
        if (requestLayout && changed && !preparingGeometry) requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        val width = MeasureSpec.getSize(widthMeasureSpec)
        if (widthMode == MeasureSpec.EXACTLY && width > 0 && childCount > 0 && !preparingGeometry) {
            val heightMode = MeasureSpec.getMode(heightMeasureSpec)
            val measuredRowHeight = when {
                heightMode != MeasureSpec.UNSPECIFIED && MeasureSpec.getSize(heightMeasureSpec) > 0 ->
                    MeasureSpec.getSize(heightMeasureSpec)
                else -> (0 until childCount).asSequence()
                    .mapNotNull { (getChildAt(it).layoutParams as? LayoutParams)?.height }
                    .firstOrNull { it > 0 } ?: preparedRowHeight
            }
            val dividerHeight = nativeStyle.dividerHeight.takeIf { it > 0 }
                ?: (measuredRowHeight * 0.48f).toInt().coerceAtLeast(1)
            if (preparedWidth != width || preparedRowHeight != measuredRowHeight) {
                preparingGeometry = true
                try {
                    applyActionGeometry(width, nativeStyle.dividerWidth.coerceAtLeast(1),
                        dividerHeight, requestLayout = false)
                    preparedRowHeight = measuredRowHeight
                } finally {
                    preparingGeometry = false
                }
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun configureAction(button: LinearLayout, cellWidth: Int, rowHeight: Int) {
        if (button.tag !is Int) return
        val label = button.findViewWithTag<TextView>(LABEL_TAG) ?: return
        val icon = button.findViewWithTag<View>(ICON_TAG) ?: return
        val content = MomentsMenuBarLayout.actionContent(cellWidth, rowHeight,
            label.text?.length?.coerceAtLeast(1) ?: 1, resources.displayMetrics.density)
        val nextOrientation = if (content.vertical) VERTICAL else HORIZONTAL
        if (button.orientation != nextOrientation) button.orientation = nextOrientation
        if (button.gravity != Gravity.CENTER) button.gravity = Gravity.CENTER
        if (button.paddingLeft != content.horizontalPadding || button.paddingTop != content.verticalPadding ||
            button.paddingRight != content.horizontalPadding || button.paddingBottom != content.verticalPadding) {
            button.setPadding(content.horizontalPadding, content.verticalPadding,
                content.horizontalPadding, content.verticalPadding)
        }

        val iconParams = icon.layoutParams as? LayoutParams ?: LayoutParams(content.iconWidth, content.iconHeight)
        val nextIconWidth = content.iconWidth
        val nextIconHeight = content.iconHeight
        val nextIconGap = if (content.vertical) 0 else content.contentGap
        val nextBottomGap = if (content.vertical) content.contentGap else 0
        if (iconParams.width != nextIconWidth || iconParams.height != nextIconHeight ||
            iconParams.marginEnd != nextIconGap || iconParams.bottomMargin != nextBottomGap) {
            iconParams.width = nextIconWidth
            iconParams.height = nextIconHeight
            iconParams.marginEnd = nextIconGap
            iconParams.bottomMargin = nextBottomGap
            icon.layoutParams = iconParams
        }

        if (!label.isSingleLine) label.isSingleLine = true
        if (label.ellipsize != null) label.ellipsize = null
        if (label.maxLines != 1) label.maxLines = 1
        if (label.minWidth != 1) label.minWidth = 1
        if (label.maxWidth != content.labelWidth) label.maxWidth = content.labelWidth
        if (label.includeFontPadding) label.includeFontPadding = false
        if (label.paddingLeft != 0 || label.paddingTop != 0 || label.paddingRight != 0 || label.paddingBottom != 0)
            label.setPadding(0, 0, 0, 0)
        val measuredTextWidth = label.paint.measureText(label.text?.toString().orEmpty())
        val measuredAtRequestedSize = if (label.textSize > 0f)
            measuredTextWidth * content.textSizePx / label.textSize else measuredTextWidth
        val fittedTextSize = if (measuredAtRequestedSize > content.labelWidth && measuredAtRequestedSize > 0f)
            content.textSizePx * content.labelWidth / measuredAtRequestedSize * .98f
        else content.textSizePx
        if (kotlin.math.abs(label.textSize - fittedTextSize) > .01f)
            label.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, fittedTextSize.coerceAtLeast(1f))
        val labelParams = label.layoutParams as? LayoutParams ?: LayoutParams(content.labelWidth, -2)
        // A weighted TextView can be measured once against the row's pre-padding width on its
        // first frame. Give it the computed, cell-local width directly so first-open geometry
        // cannot extend past the action button before a second layout pass repairs it.
        val nextLabelWidth = content.labelWidth
        val nextLabelHeight = if (content.vertical) -2 else LayoutParams.MATCH_PARENT
        val nextLabelWeight = 0f
        if (labelParams.width != nextLabelWidth || labelParams.height != nextLabelHeight ||
            labelParams.weight != nextLabelWeight) {
            labelParams.width = nextLabelWidth
            labelParams.height = nextLabelHeight
            labelParams.weight = nextLabelWeight
            label.layoutParams = labelParams
        }
        // A narrow native menu stacks the icon but keeps the same single-line action label.
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun applySurface() {
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = nativeStyle.cornerRadiusPx
            setColor(nativeStyle.fillColor)
            setStroke(dp(1).coerceAtLeast(1), MomentsMenuPalette.border(
                context.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
                    android.content.res.Configuration.UI_MODE_NIGHT_YES))
        }
        clipToOutline = true
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        post { logPresentation("attached") }
    }

    override fun onDetachedFromWindow() {
        entranceGeneration++
        entranceAnimator?.let { runCatching { it.cancel() } }
        entranceAnimator = null
        popupEntranceAnimation = null
        clearAnimation()
        if (entranceTargetHeight > 0) applyFinalEntranceState(entranceTargetHeight)
        super.onDetachedFromWindow()
    }

    /** Reserve the second row before animating, then restore alpha even if a host drops callbacks. */
    fun animateEntrance(targetHeight: Int) {
        if (targetHeight <= 0) return
        val generation = ++entranceGeneration
        entranceAnimator?.let { runCatching { it.cancel() } }
        entranceAnimator = null
        popupEntranceAnimation = null
        clearAnimation()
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
                    duration = MomentsMenuBarMotion.DURATION_MS
                    interpolator = DecelerateInterpolator()
                    addUpdateListener { frame ->
                        runCatching {
                            ensureEntranceHeight(targetHeight)
                            alpha = frame.animatedValue as Float
                        }.onFailure { error ->
                            MoodLog.w("MOMENTS_MENU_ENTRANCE_FRAME_FAILED ${error.javaClass.simpleName}")
                            if (generation == entranceGeneration && entranceAnimator === frame) {
                                entranceAnimator = null
                                runCatching { frame.cancel() }
                                applyFinalEntranceState(targetHeight)
                            }
                        }
                    }
                }
            }.onFailure { error ->
                MoodLog.w("MOMENTS_MENU_ENTRANCE_CREATE_FAILED ${error.javaClass.simpleName}")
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
                }, MomentsMenuBarMotion.DURATION_MS + ENTRANCE_WATCHDOG_GRACE_MS)
            }.onFailure { error ->
                MoodLog.w("MOMENTS_MENU_ENTRANCE_START_FAILED ${error.javaClass.simpleName}")
                if (generation == entranceGeneration) {
                    if (entranceAnimator === animator) entranceAnimator = null
                    runCatching { animator.cancel() }
                    applyFinalEntranceState(targetHeight)
                }
            }
        }
    }

    fun animateDetailPopupEntrance(
        targetHeight: Int,
        nativeMenu: View,
        nativeAnimationCaptured: Boolean,
    ) {
        if (targetHeight <= 0) return
        val generation = ++entranceGeneration
        entranceAnimator?.let { runCatching { it.cancel() } }
        entranceAnimator = null
        popupEntranceAnimation?.let { runCatching { clearAnimation() } }
        popupEntranceAnimation = null
        entranceTargetHeight = targetHeight
        applyFinalEntranceState(targetHeight)

        val nativeAnimation = newDetailPopupAnimation()
        val extensionAnimation = newDetailPopupAnimation()
        nativeMenu.clearAnimation()
        nativeMenu.startAnimation(nativeAnimation)
        extensionAnimation.setAnimationListener(object : Animation.AnimationListener {
            override fun onAnimationStart(animation: Animation?) = Unit
            override fun onAnimationRepeat(animation: Animation?) = Unit
            override fun onAnimationEnd(animation: Animation?) {
                if (generation == entranceGeneration && popupEntranceAnimation === extensionAnimation) {
                    popupEntranceAnimation = null
                    clearAnimation()
                    applyFinalEntranceState(targetHeight)
                    post { logPresentation("detailEntranceComplete") }
                }
            }
        })
        popupEntranceAnimation = extensionAnimation
        startAnimation(extensionAnimation)
        postDelayed({
            if (generation == entranceGeneration && popupEntranceAnimation === extensionAnimation) {
                popupEntranceAnimation = null
                clearAnimation()
                applyFinalEntranceState(targetHeight)
                logPresentation("detailEntranceWatchdog")
            }
        }, extensionAnimation.startOffset + extensionAnimation.duration + ENTRANCE_WATCHDOG_GRACE_MS)
        MoodLog.i("MOMENTS_MENU_DETAIL_ENTRANCE type=ScaleAnimation " +
            "startOffset=${extensionAnimation.startOffset} duration=${extensionAnimation.duration} " +
            "fromX=${MomentsDetailPopupEntrance.FROM_X} toX=${MomentsDetailPopupEntrance.TO_X} " +
            "pivotX=${MomentsDetailPopupEntrance.PIVOT_X} pivotY=${MomentsDetailPopupEntrance.PIVOT_Y} " +
            "nativeAnimationCaptured=$nativeAnimationCaptured sameAsNativeDetailMenu=true synchronizedViews=2")
    }

    private fun newDetailPopupAnimation(): ScaleAnimation = ScaleAnimation(
        MomentsDetailPopupEntrance.FROM_X,
        MomentsDetailPopupEntrance.TO_X,
        MomentsDetailPopupEntrance.FROM_Y,
        MomentsDetailPopupEntrance.TO_Y,
        Animation.RELATIVE_TO_SELF,
        MomentsDetailPopupEntrance.PIVOT_X,
        Animation.RELATIVE_TO_SELF,
        MomentsDetailPopupEntrance.PIVOT_Y,
    ).apply {
        startOffset = MomentsDetailPopupEntrance.START_OFFSET_MS
        duration = MomentsDetailPopupEntrance.DURATION_MS
        interpolator = AccelerateDecelerateInterpolator()
    }

    /** Match the native Improve contentView's delayed right-to-left entrance exactly. */
    fun animateImprovePopupEntrance(targetHeight: Int) {
        if (targetHeight <= 0) return
        val generation = ++entranceGeneration
        entranceAnimator?.let { runCatching { it.cancel() } }
        entranceAnimator = null
        popupEntranceAnimation?.let { runCatching { clearAnimation() } }
        popupEntranceAnimation = null
        entranceTargetHeight = targetHeight
        applyFinalEntranceState(targetHeight)

        val animation = TranslateAnimation(
            Animation.RELATIVE_TO_SELF, MomentsImprovePopupEntrance.FROM_X,
            Animation.RELATIVE_TO_SELF, MomentsImprovePopupEntrance.TO_X,
            Animation.RELATIVE_TO_SELF, 0f,
            Animation.RELATIVE_TO_SELF, 0f,
        ).apply {
            startOffset = MomentsImprovePopupEntrance.START_OFFSET_MS
            duration = MomentsImprovePopupEntrance.DURATION_MS
            setAnimationListener(object : Animation.AnimationListener {
                override fun onAnimationStart(animation: Animation?) = Unit
                override fun onAnimationRepeat(animation: Animation?) = Unit
                override fun onAnimationEnd(animation: Animation?) {
                    if (generation == entranceGeneration && popupEntranceAnimation === this@apply) {
                        popupEntranceAnimation = null
                        clearAnimation()
                        applyFinalEntranceState(targetHeight)
                        post { logPresentation("popupEntranceComplete") }
                    }
                }
            })
        }
        popupEntranceAnimation = animation
        startAnimation(animation)
        postDelayed({
            if (generation == entranceGeneration && popupEntranceAnimation === animation) {
                popupEntranceAnimation = null
                clearAnimation()
                applyFinalEntranceState(targetHeight)
                logPresentation("popupEntranceWatchdog")
            }
        }, MomentsImprovePopupEntrance.START_OFFSET_MS + MomentsImprovePopupEntrance.DURATION_MS +
            ENTRANCE_WATCHDOG_GRACE_MS)
        MoodLog.i("MOMENTS_MENU_POPUP_ENTRANCE startOffset=${MomentsImprovePopupEntrance.START_OFFSET_MS} " +
            "duration=${MomentsImprovePopupEntrance.DURATION_MS} fromX=${MomentsImprovePopupEntrance.FROM_X} " +
            "toX=${MomentsImprovePopupEntrance.TO_X} sameAsNativeImproveContent=true")
    }

    /** Reused popup rows skip the entrance animation but still recover their complete render state. */
    fun ensureVisible(targetHeight: Int) {
        if (targetHeight <= 0) return
        entranceGeneration++
        entranceAnimator?.let { runCatching { it.cancel() } }
        entranceAnimator = null
        popupEntranceAnimation = null
        clearAnimation()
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
            val labelTextWidth = label?.paint?.measureText(label.text?.toString().orEmpty()) ?: 0f
            val labelInsideButton = action?.let { button ->
                label?.let { labelView -> labelView.left >= 0 && labelView.top >= 0 &&
                    labelView.right <= button.width && labelView.bottom <= button.height }
            } ?: false
            "#$index{text=$text,visibility=${child.visibility},measured=${child.measuredWidth}x${child.measuredHeight}," +
                "bounds=${child.left},${child.top},${child.right},${child.bottom},iconBounds=$iconBounds," +
                "iconWidth=${icon?.width ?: 0}x${icon?.height ?: 0},labelBounds=$labelBounds," +
                "labelWidth=${label?.width ?: 0},labelTextWidthPx=$labelTextWidth," +
                "textSizePx=${label?.textSize ?: 0f},singleLine=${label?.isSingleLine == true}," +
                "ellipsize=${label?.ellipsize},labelInsideButton=$labelInsideButton," +
                "labelVisible=${label != null && label.visibility == View.VISIBLE && label.alpha > 0f &&
                    label.width > 0 && labelInsideButton && labelTextWidth <= label.width + 1f && text.isNotBlank()}," +
                "clickable=${child.isClickable}}"
        }
        return "parent=${host?.javaClass?.name} childIndex=${host?.indexOfChild(this)} childCount=${host?.childCount} " +
            "visibility=$visibility shown=$isShown attached=$isAttachedToWindow alpha=$alpha " +
            "measured=${measuredWidth}x$measuredHeight bounds=$left,$top,$right,$bottom size=${width}x$height " +
            "screen=${location[0]},${location[1]} visible=$hasVisibleBounds:${visible.toShortString()} " +
            "hostScreen=${hostBounds[0]},${hostBounds[1]} hostSize=${host?.width}x${host?.height} " +
            "sameWindow=${windowToken != null && windowToken === host?.windowToken} z=$z elevation=$elevation " +
            "clipToOutline=$clipToOutline rowBackground=transparent backdrop=false children=[$children] " +
            "fill=${Integer.toHexString(nativeStyle.fillColor)} fillSource=${nativeStyle.fillSource} " +
            "ink=${Integer.toHexString(nativeStyle.likeText.color)},${Integer.toHexString(nativeStyle.commentText.color)} " +
            "textSizePx=${nativeStyle.likeText.sizePx},${nativeStyle.commentText.sizePx} " +
            "radiusPx=${nativeStyle.cornerRadiusPx} divider=${Integer.toHexString(nativeStyle.dividerColor)} " +
            "dividerSource=${nativeStyle.dividerSource} ${geometryDiagnostic()}"
    }

    private fun logPresentation(phase: String) {
        MoodLog.i("MOMENTS_MENU_PRESENTATION phase=$phase ${presentationState()}")
    }

    fun logOpened(phase: String = "opened") {
        presentationOpenPhase = phase
        logPresentation("${phase}_opened")
        post {
            if (presentationOpenPhase == phase) logPresentation("${phase}_layout")
        }
    }

    internal companion object {
        const val LABEL_TAG = "moments-native-label"
        const val ICON_TAG = "moments-native-icon"
        const val DIVIDER_TAG = "moments-native-divider"
        const val ENTRANCE_WATCHDOG_GRACE_MS = 250L

        /** Thin rounded capsule used as the vertical separator between the two action cells. */
        fun dividerBackground(color: Int, density: Float = 1f): GradientDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = density * 2f
            setColor(color)
        }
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
