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

/** Pixel position for the GPU-backed horizontal release animation. */
internal object ReplyHomePageTransitionFrame {
    fun at(start: Int, end: Int, fraction: Float) =
        (start + (end - start) * fraction).roundToInt()

    fun viewportHeight(naturalHeight: Int, heightLimit: Int, expanded: Boolean) =
        if (expanded && heightLimit > 0) heightLimit else naturalHeight

    fun heightAt(start: Int, end: Int, fraction: Float) =
        if (abs(end - start) < ReplyDrawerHeightTransition.MIN_ANIMATION_DELTA_PX) end else at(start, end, fraction)
}

internal enum class ReplyHomeMeasureAction { SYNC_CONTENT, START_PAGE_TRANSITION, KEEP_VIEWPORT }

/** A new height spec is never a request to navigate to another page. */
internal object ReplyHomeMeasurePolicy {
    fun action(initializing: Boolean, settling: Boolean, preparing: Boolean, touching: Boolean,
        hasAnimator: Boolean, windowHeightAnimating: Boolean): ReplyHomeMeasureAction = when {
        initializing || windowHeightAnimating -> ReplyHomeMeasureAction.SYNC_CONTENT
        touching || preparing || hasAnimator -> ReplyHomeMeasureAction.KEEP_VIEWPORT
        settling -> ReplyHomeMeasureAction.START_PAGE_TRANSITION
        else -> ReplyHomeMeasureAction.SYNC_CONTENT
    }
}

/** Body geometry for one frame while the pager viewport follows the visible page height. */
internal data class ReplyHomeViewportFrame(
    val visibleBodyHeight: Int,
    val reservedBodyHeight: Int,
    val clipHeight: Int,
    val translationY: Float,
) {
    companion object {
        fun canClearAfterLayout(bodyHeight: Int, targetHeight: Int) =
            targetHeight > 0 && bodyHeight == targetHeight

        fun chromeHeight(bodyHeight: Int, pageHostHeight: Int, pageDotsHeight: Int) =
            (bodyHeight - pageHostHeight + pageDotsHeight).coerceAtLeast(0)

        fun at(baseHeight: Int, visiblePageHeight: Int, reservedPageHeight: Int, bodyHeight: Int): ReplyHomeViewportFrame {
            val stableBodyHeight = baseHeight.coerceAtLeast(0)
            val reservedBody = stableBodyHeight + reservedPageHeight
            val visibleBody = (stableBodyHeight + visiblePageHeight).coerceIn(1, reservedBody.coerceAtLeast(1))
            return ReplyHomeViewportFrame(
                visibleBodyHeight = visibleBody,
                reservedBodyHeight = reservedBody,
                clipHeight = visibleBody.coerceAtMost(bodyHeight.coerceAtLeast(0)),
                // The body can be taller than its natural pages in EXACTLY mode. Anchor the
                // clipped frame to its actual bottom edge so unused weighted space is not shown.
                translationY = (bodyHeight - visibleBody).coerceAtLeast(0).toFloat(),
            )
        }
    }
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

/** Fixed-width pages retain natural measurements; a transition reserves height only at its edges. */
internal class ReplyHomePager(context: Context, private val onPageChanged: (ReplyHomePage) -> Unit,
    private val singlePageMode: Boolean = false) : HorizontalScrollView(context) {
    val navigation = ReplyHomePageNavigation()
    private val rail = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
    private val pages = mutableListOf<View>()
    private var downX = 0f
    private var touching = false
    private var horizontalGesture = false
    private var pageWidth = 0
    private var pageHeightLimit = 0
    private var previewPage = ReplyHomePage.MAIN
    private var alignOnLayout = true
    private var viewportHeight = -1
    private var contentHeight = 0
    private var transitionFrameHeight = 0
    private var transitionStartHeight = 0
    private var transitionReservedHeight = 0
    private var settling = false
    private var preparingTransition = false
    private var transitionPreparationGeneration = 0
    private var animator: ValueAnimator? = null
    private var transitionPosted = false
    private var transitionLayersActive = false
    private var transitionLayerReleasePosted = false
    private val releaseTransitionLayers = Runnable {
        transitionLayerReleasePosted = false
        clearTransitionLayers()
    }
    var onTransitionSettled: (() -> Unit)? = null
    var isPageExpanded: ((ReplyHomePage) -> Boolean)? = null
    var onTransitionPreparing: ((fromPage: ReplyHomePage, toPage: ReplyHomePage, fromHeight: Int,
        reservedHeight: Int, ready: () -> Unit) -> Unit)? = null
    var onTransitionPreparationCancelled: (() -> Unit)? = null
    var onTransitionCancelled: (() -> Unit)? = null
    var onTransitionDiagnostic: ((phase: String, fromHeight: Int, targetHeight: Int, viewportHeight: Int) -> Unit)? = null
    var onViewportFrame: ((visiblePageHeight: Int, reservedPageHeight: Int) -> Unit)? = null
    var onViewportWillSettle: (() -> Unit)? = null
    var isWindowHeightAnimating: (() -> Boolean)? = null
    var measuringWindowHeight = false
    var windowMeasurementPage: ReplyHomePage? = null
    val isTransitionActive get() = settling || preparingTransition || animator != null || transitionPosted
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
            if (touching) {
                val page = navigation.pageAt(x, pageWidth)
                if (page != previewPage) {
                    previewPage = page
                    onPageChanged(page)
                }
            }
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            downX = event.x
            touching = true
            horizontalGesture = false
            if (isTransitionActive) cancelPageTransition() else stopTransition()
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
        if (isTransitionActive) cancelPageTransition() else stopTransition()
        val shouldSettle = smooth && animationsAvailable() &&
            (page != previousPage || scrollX != pageWidth * page.index || settling)
        if (shouldSettle && page != previousPage) {
            settling = true
            cancelTransitionLayerRelease()
            transitionSource = previousPage
            val fromHeight = transitionFrameHeight.takeIf { it > 0 } ?: viewportHeight
            val reservedHeight = maxOf(fromHeight, measuredPageHeight(previousPage), measuredPageHeight(page))
            if (viewportHeight != reservedHeight) {
                viewportHeight = reservedHeight
                requestLayout()
            }
            transitionFrameHeight = fromHeight
            onViewportFrame?.invoke(fromHeight, reservedHeight)
            val prepare = onTransitionPreparing
            if (prepare != null) {
                preparingTransition = true
                val generation = ++transitionPreparationGeneration
                prepare(previousPage, page, fromHeight, reservedHeight) {
                    if (!preparingTransition || generation != transitionPreparationGeneration) return@prepare
                    preparingTransition = false
                    commitPage(page, previousPage, smooth = true)
                }
                return
            }
        }
        commitPage(page, previousPage, smooth = shouldSettle)
    }

    private fun commitPage(page: ReplyHomePage, previousPage: ReplyHomePage, smooth: Boolean) {
        navigation.show(page)
        previewPage = page
        onPageChanged(page)
        settling = smooth && animationsAvailable()
        if (settling) cancelTransitionLayerRelease()
        if (!settling) {
            alignOnLayout = true
            viewportHeight = -1
        } else {
            transitionSource = previousPage
        }
        // Measure the destination and current page width before choosing any animation endpoints.
        requestLayout()
    }

    private fun measuredPageHeight(page: ReplyHomePage, heightLimit: Int = pageHeightLimit): Int {
        val naturalHeight = (pages.getOrNull(page.index)?.measuredHeight ?: 0) +
            rail.paddingTop + rail.paddingBottom + paddingTop + paddingBottom
        return ReplyHomePageTransitionFrame.viewportHeight(naturalHeight, heightLimit,
            isPageExpanded?.invoke(page) == true)
    }

    private var transitionSource = ReplyHomePage.MAIN

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val heightLimit = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) 0
            else MeasureSpec.getSize(heightMeasureSpec)
        val nextWidth = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
        if (!measuringWindowHeight && pageWidth != nextWidth) {
            cancelPageTransition()
            pageWidth = nextWidth
            alignOnLayout = true
        }
        if (nextWidth > 0) {
            val railWidth = nextWidth * pages.size + rail.paddingLeft + rail.paddingRight
            rail.layoutParams.width = railWidth
            pages.forEach { page ->
                page.layoutParams.width = nextWidth
            }
        }

        // Measure BOTH pages against the parent's height cap, never the animated viewport. The
        // rail keeps their natural sizes so incoming rows/scroll regions are not squeezed by the
        // shorter page. Only the pager viewport follows the selected page's animated height.
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        if (measuringWindowHeight) {
            // A fit may measure an offscreen destination. Do not change any live animation state,
            // enqueue callbacks, or borrow the old reserved viewport for this natural measurement.
            val height = measuredPageHeight(windowMeasurementPage ?: navigation.current, heightLimit)
            setMeasuredDimension(measuredWidth, resolveSize(height, heightMeasureSpec))
            return
        }
        pageHeightLimit = heightLimit
        contentHeight = measuredPageHeight(navigation.current)
        when (ReplyHomeMeasurePolicy.action(
            initializing = viewportHeight < 0 || alignOnLayout || !animationsAvailable(),
            settling = settling, preparing = preparingTransition, touching = touching,
            hasAnimator = animator != null, windowHeightAnimating = isWindowHeightAnimating?.invoke() == true,
        )) {
            ReplyHomeMeasureAction.SYNC_CONTENT -> {
                val cancelled = isTransitionActive
                stopTransition()
                viewportHeight = contentHeight
                transitionFrameHeight = contentHeight
                settling = false
                if (cancelled) {
                    val reserved = transitionReservedHeight.coerceAtLeast(contentHeight)
                    onViewportFrame?.invoke(contentHeight, reserved)
                    onViewportWillSettle?.invoke()
                    onTransitionCancelled?.invoke()
                }
            }
            ReplyHomeMeasureAction.START_PAGE_TRANSITION -> {
                // LinearLayout may measure twice. Read only the final dimensions next frame.
                if (!transitionPosted) {
                    transitionPosted = true
                    postOnAnimation(transition)
                }
            }
            ReplyHomeMeasureAction.KEEP_VIEWPORT -> Unit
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
        if (!settling || touching || preparingTransition || alignOnLayout || animator != null || !animationsAvailable()) return
        val targetX = pageWidth * navigation.current.index
        val otherHeight = measuredPageHeight(transitionSource)
        val fromHeight = transitionFrameHeight.takeIf { it > 0 } ?: viewportHeight
        val reservedHeight = maxOf(fromHeight, contentHeight, otherHeight)
        val targetHeight = contentHeight
        transitionReservedHeight = reservedHeight
        if (viewportHeight != reservedHeight) {
            viewportHeight = reservedHeight
            requestLayout()
            if (!transitionPosted) {
                transitionPosted = true
                postOnAnimation(transition)
            }
            return
        }
        transitionFrameHeight = fromHeight
        transitionStartHeight = fromHeight
        onViewportFrame?.invoke(fromHeight, reservedHeight)
        onTransitionDiagnostic?.invoke("start", fromHeight, targetHeight, viewportHeight)
        val fromX = scrollX
        val endX = targetX
        if (fromX == endX && fromHeight == targetHeight) {
            finishTransition()
            return
        }
        enableTransitionLayers()
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 240L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                val fraction = it.animatedValue as Float
                val frameX = ReplyHomePageTransitionFrame.at(fromX, endX, fraction)
                val frameHeight = ReplyHomePageTransitionFrame.heightAt(fromHeight, targetHeight, fraction)
                transitionFrameHeight = frameHeight
                scrollTo(frameX, 0)
                onViewportFrame?.invoke(frameHeight, reservedHeight)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    animator = null
                    if (settling && scrollX != targetX) {
                        if (!transitionPosted) {
                            transitionPosted = true
                            postOnAnimation(transition)
                        }
                    } else finishTransition()
                }
            })
            start()
        }
    }

    private fun finishTransition() {
        if (!settling) return
        val reservedHeight = transitionReservedHeight.coerceAtLeast(contentHeight)
        val heightChanged = viewportHeight != contentHeight
        transitionFrameHeight = contentHeight
        viewportHeight = contentHeight
        onViewportFrame?.invoke(contentHeight, reservedHeight)
        onTransitionDiagnostic?.invoke("settle", transitionStartHeight, contentHeight, viewportHeight)
        settling = false
        // Register cleanup before the owner's coalesced, non-animated final window alignment.
        onViewportWillSettle?.invoke()
        if (heightChanged) requestLayout()
        releaseTransitionLayersAfterFrame()
        onTransitionSettled?.invoke()
    }

    private fun stopTransition() {
        removeCallbacks(transition)
        transitionPosted = false
        if (preparingTransition) {
            preparingTransition = false
            transitionPreparationGeneration++
            onTransitionPreparationCancelled?.invoke()
        }
        animator?.let {
            it.removeAllUpdateListeners()
            it.removeAllListeners()
            it.cancel()
        }
        animator = null
        releaseTransitionLayersAfterFrame()
    }

    fun cancelPageTransition() {
        val cancelled = isTransitionActive
        stopTransition()
        settling = false
        viewportHeight = -1
        alignOnLayout = true
        if (cancelled) {
            val reserved = transitionReservedHeight.coerceAtLeast(contentHeight)
            transitionFrameHeight = contentHeight
            onViewportFrame?.invoke(contentHeight, reserved)
            onViewportWillSettle?.invoke()
            onTransitionCancelled?.invoke()
        }
    }

    /** Cache each static page while the rail moves; do not retain GPU textures after settlement. */
    private fun enableTransitionLayers() {
        cancelTransitionLayerRelease()
        if (transitionLayersActive || !isHardwareAccelerated) return
        pages.forEach { it.setLayerType(View.LAYER_TYPE_HARDWARE, null) }
        transitionLayersActive = true
    }

    /** Keep the final translated frame cached through one display traversal before releasing it. */
    private fun releaseTransitionLayersAfterFrame() {
        if (!transitionLayersActive || transitionLayerReleasePosted || !isAttachedToWindow) {
            if (!isAttachedToWindow) clearTransitionLayers()
            return
        }
        transitionLayerReleasePosted = true
        postOnAnimation(releaseTransitionLayers)
    }

    private fun cancelTransitionLayerRelease() {
        if (!transitionLayerReleasePosted) return
        removeCallbacks(releaseTransitionLayers)
        transitionLayerReleasePosted = false
    }

    private fun clearTransitionLayers() {
        cancelTransitionLayerRelease()
        if (!transitionLayersActive) return
        pages.forEach { it.setLayerType(View.LAYER_TYPE_NONE, null) }
        transitionLayersActive = false
    }

    private fun resetTransition() {
        cancelPageTransition()
        clearTransitionLayers()
        touching = false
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
    ANALYSIS_IMAGE, ANALYSIS_EMOJI, ANALYSIS_CONTEXT, ANALYSIS_CONTEXT_BEFORE, ANALYSIS_CONTEXT_AFTER,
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
        ReplyHomeControl.ANALYSIS_IMAGE, ReplyHomeControl.ANALYSIS_EMOJI, ReplyHomeControl.ANALYSIS_CONTEXT,
        ReplyHomeControl.ANALYSIS_CONTEXT_BEFORE, ReplyHomeControl.ANALYSIS_CONTEXT_AFTER,
        ReplyHomeControl.PHRASE_LIBRARY, ReplyHomeControl.SAVE_PHRASE, ReplyHomeControl.GROUP_ROLES)
    val all = ReplyHomeControl.entries.toSet()
}
