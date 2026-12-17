package dev.jev.wechatmood.hook

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import kotlin.math.abs
import kotlin.math.roundToInt

internal enum class ReplyHomePage(val index: Int) {
    MAIN(0), TOOLS(1);

    val pageNumber get() = index + 1
}

/** A stage changes one axis at a time, so neither page is clipped while the rail moves. */
internal object ReplyHomePageTransitionFrame {
    fun at(start: Int, end: Int, fraction: Float) =
        (start + (end - start) * fraction).roundToInt()
}

/** Stateless-per-drawer navigation shared by the swipe rail and its page dots. */
internal class ReplyHomePageNavigation {
    var current = ReplyHomePage.MAIN
        private set

    fun show(page: ReplyHomePage) { current = page }

    fun pageAt(scrollX: Int, pageWidth: Int): ReplyHomePage {
        if (pageWidth <= 0) return current
        // A drag previews the dots without changing the committed page or its height.
        return if (scrollX >= pageWidth / 2) ReplyHomePage.TOOLS else ReplyHomePage.MAIN
    }

    fun pageForSwipe(fingerDeltaX: Float): ReplyHomePage =
        if (fingerDeltaX < 0f) ReplyHomePage.TOOLS else ReplyHomePage.MAIN
}

/** Fixed-width pages retain their natural measurements; staged animations own scroll and viewport height. */
internal class ReplyHomePager(context: Context, private val onPageChanged: (ReplyHomePage) -> Unit,
    private val singlePageMode: Boolean = false) : HorizontalScrollView(context) {
    val navigation = ReplyHomePageNavigation()
    private val rail = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
    private val pages = mutableListOf<View>()
    private var downX = 0f
    private var touching = false
    private var horizontalGesture = false
    private var pageWidth = 0
    private var alignOnLayout = true
    private var viewportHeight = -1
    private var contentHeight = 0
    private var settling = false
    private var animator: ValueAnimator? = null
    private var transitionPosted = false
    private val transition = Runnable {
        transitionPosted = false
        startTransition()
    }

    init {
        isHorizontalScrollBarEnabled = false
        isFillViewport = false
        isSmoothScrollingEnabled = true
        overScrollMode = View.OVER_SCROLL_NEVER
        addView(rail, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        setOnScrollChangeListener { _, x, _, _, _ ->
            if (touching) onPageChanged(navigation.pageAt(x, pageWidth))
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            downX = event.x
            touching = true
            horizontalGesture = false
            stopTransition()
        }
        // Observe the whole gesture, including DOWN/UP delivered to a page's vertical ScrollView.
        // HorizontalScrollView still owns interception and follows the finger normally.
        val handled = super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            touching = false
            if (horizontalGesture) {
                val distance = event.x - downX
                val target = if (event.actionMasked == MotionEvent.ACTION_UP && abs(distance) >= dp(14))
                    navigation.pageForSwipe(distance) else navigation.pageAt(scrollX, pageWidth)
                showPage(target)
            } else if (settling || viewportHeight != contentHeight) requestLayout()
            horizontalGesture = false
        }
        return handled
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        if (singlePageMode) return false
        if (event.actionMasked == MotionEvent.ACTION_DOWN) downX = event.x
        val intercepted = super.onInterceptTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_MOVE && intercepted) horizontalGesture = true
        return intercepted
    }

    // The release animation below replaces the native fling; two scrollers must never compete.
    override fun fling(velocityX: Int) = Unit

    fun addPage(page: View) {
        check(pages.size < ReplyHomePage.entries.size) { "The reply home has exactly two pages" }
        pages += page
        rail.addView(page, LinearLayout.LayoutParams(maxOf(width, 1), LayoutParams.WRAP_CONTENT))
    }

    fun showPage(page: ReplyHomePage, smooth: Boolean = true) {
        if (singlePageMode && page != ReplyHomePage.MAIN) return
        val previousPage = navigation.current
        stopTransition()
        navigation.show(page)
        onPageChanged(page)
        settling = smooth && animationsAvailable()
        if (!settling) {
            alignOnLayout = true
            viewportHeight = -1
        } else {
            transitionSource = previousPage
        }
        // Measure the destination and current page width before choosing any animation endpoints.
        requestLayout()
    }

    private var transitionSource = ReplyHomePage.MAIN

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val nextWidth = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
        if (pageWidth != nextWidth) {
            stopTransition()
            pageWidth = nextWidth
            alignOnLayout = true
        }
        if (pageWidth > 0) {
            val railWidth = pageWidth * pages.size + rail.paddingLeft + rail.paddingRight
            rail.layoutParams.width = railWidth
            pages.forEach { page ->
                page.layoutParams.width = pageWidth
            }
        }

        // Measure BOTH pages against the parent's height cap, never the animated viewport. The
        // rail keeps their natural sizes so incoming rows/scroll regions are not squeezed by the
        // shorter page. Only this viewport shrinks; an idle drawer still fits the selected page.
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        contentHeight = (pages.getOrNull(navigation.current.index)?.measuredHeight ?: 0) +
            rail.paddingTop + rail.paddingBottom + paddingTop + paddingBottom
        if (viewportHeight < 0 || alignOnLayout || !animationsAvailable()) {
            stopTransition()
            viewportHeight = contentHeight
            settling = false
        } else if (!touching && (settling || viewportHeight != contentHeight)) {
            // LinearLayout may measure twice for overflow. Coalesce and read the FINAL dimensions
            // on the next animation frame, rather than starting an animator inside measurement.
            if (!transitionPosted) {
                transitionPosted = true
                postOnAnimation(transition)
            }
        }
        setMeasuredDimension(measuredWidth, resolveSize(viewportHeight, heightMeasureSpec))
    }

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        // The framework's focus visibility scroll also must not fight a height animation.
        // In particular, NEVER post a non-smooth showPage for a height-only size change.
        if (width != oldWidth) super.onSizeChanged(width, height, oldWidth, oldHeight)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (alignOnLayout) {
            scrollTo(pageWidth * navigation.current.index, 0)
            alignOnLayout = false
        }
    }

    private fun animationsAvailable() = isLaidOut && isShown && ValueAnimator.areAnimatorsEnabled()

    private fun startTransition() {
        if (touching || alignOnLayout || animator != null || !animationsAvailable()) return
        val targetX = pageWidth * navigation.current.index
        val otherHeight = pages.getOrNull(transitionSource.index)?.let {
            it.measuredHeight + rail.paddingTop + rail.paddingBottom + paddingTop + paddingBottom
        } ?: contentHeight
        val safeRailHeight = if (scrollX != targetX) maxOf(contentHeight, otherHeight) else contentHeight
        val phase = when {
            viewportHeight < safeRailHeight -> TransitionPhase.EXPAND
            scrollX != targetX -> TransitionPhase.SLIDE
            viewportHeight != contentHeight -> TransitionPhase.COLLAPSE
            else -> {
                settling = false
                return
            }
        }
        val fromX = scrollX
        val endX = if (phase == TransitionPhase.SLIDE) targetX else fromX
        val fromHeight = viewportHeight
        val endHeight = when (phase) {
            TransitionPhase.EXPAND -> safeRailHeight
            TransitionPhase.SLIDE -> fromHeight
            TransitionPhase.COLLAPSE -> contentHeight
        }
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 240L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                val fraction = it.animatedValue as Float
                val frameX = ReplyHomePageTransitionFrame.at(fromX, endX, fraction)
                val frameHeight = ReplyHomePageTransitionFrame.at(fromHeight, endHeight, fraction)
                if (phase == TransitionPhase.SLIDE) scrollTo(frameX, 0)
                if (viewportHeight != frameHeight) {
                    viewportHeight = frameHeight
                    requestLayout()
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    animator = null
                    if (settling && (scrollX != targetX || viewportHeight != contentHeight)) {
                        if (!transitionPosted) {
                            transitionPosted = true
                            postOnAnimation(transition)
                        }
                    } else settling = false
                }
            })
            start()
        }
    }

    private enum class TransitionPhase { EXPAND, SLIDE, COLLAPSE }

    private fun stopTransition() {
        removeCallbacks(transition)
        transitionPosted = false
        animator?.let {
            it.removeAllUpdateListeners()
            it.removeAllListeners()
            it.cancel()
        }
        animator = null
    }

    private fun resetTransition() {
        stopTransition()
        touching = false
        settling = false
        viewportHeight = -1
        alignOnLayout = true
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility != View.VISIBLE) resetTransition()
    }

    override fun onDetachedFromWindow() {
        resetTransition()
        super.onDetachedFromWindow()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}

/** Reviewable placement contract for the complete home-control set. */
internal enum class ReplyHomeControl {
    IDENTITY, THINKING, HISTORY, ROLE_BACKGROUND, INSTRUCTION, SAVE_ROLE, GENERATE_REPLY, FIND_TOPIC,
    CUSTOM_IDENTITY, IDENTITY_BACKGROUND, SAVE_INSTRUCTION, CLEAR_INSTRUCTION,
    RESULTS, COPY_REPLY, SHORTER_REPLY, EXPLANATION, CLEAR_RESULTS, STALE_CONTEXT, PROGRESS,
    SEARCH, MEMORY_TIMELINE, KNOWLEDGE, VARIANTS, ANALYSIS_THINKING, MEMORY_THINKING,
    PHRASE_LIBRARY, SAVE_PHRASE, GROUP_ROLES,
}

internal object ReplyHomeControlPlacement {
    val main = setOf(ReplyHomeControl.IDENTITY, ReplyHomeControl.THINKING, ReplyHomeControl.HISTORY,
        ReplyHomeControl.ROLE_BACKGROUND, ReplyHomeControl.INSTRUCTION, ReplyHomeControl.SAVE_ROLE,
        ReplyHomeControl.CUSTOM_IDENTITY, ReplyHomeControl.IDENTITY_BACKGROUND,
        ReplyHomeControl.SAVE_INSTRUCTION, ReplyHomeControl.CLEAR_INSTRUCTION,
        ReplyHomeControl.GENERATE_REPLY, ReplyHomeControl.FIND_TOPIC, ReplyHomeControl.RESULTS,
        ReplyHomeControl.COPY_REPLY, ReplyHomeControl.SHORTER_REPLY, ReplyHomeControl.EXPLANATION,
        ReplyHomeControl.CLEAR_RESULTS, ReplyHomeControl.STALE_CONTEXT, ReplyHomeControl.PROGRESS)
    val tools = setOf(ReplyHomeControl.SEARCH, ReplyHomeControl.MEMORY_TIMELINE, ReplyHomeControl.KNOWLEDGE,
        ReplyHomeControl.VARIANTS, ReplyHomeControl.ANALYSIS_THINKING, ReplyHomeControl.MEMORY_THINKING,
        ReplyHomeControl.PHRASE_LIBRARY, ReplyHomeControl.SAVE_PHRASE, ReplyHomeControl.GROUP_ROLES)
    val all = ReplyHomeControl.entries.toSet()
}
