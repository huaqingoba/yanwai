package dev.jev.wechatmood.hook

internal object ReplyDrawerSizing {
    // Compact labels such as "身份 · 朋友" fit while leaving room for the chevron.
    const val MIN_SELECTOR_WIDTH_DP = 92f
    const val CONTROL_GAP_DP = 8
    const val TOOL_CONTROL_HEIGHT_DP = 44
    const val TOOL_GAP_DP = 4

    /** Generated reply choices expand the drawer; topic batches keep their existing compact behavior. */
    fun expandsResults(hasResult: Boolean, hasTopicBatch: Boolean) = hasResult && !hasTopicBatch

    /** Only the mounted reply page needs the tall result viewport; retained secondary pages stay compact. */
    fun expandsHomeResults(isHomePage: Boolean, isMainHomePage: Boolean, hasResult: Boolean,
        hasTopicBatch: Boolean) = isHomePage && isMainHomePage && expandsResults(hasResult, hasTopicBatch)

    /** Two-line tool labels keep room to wrap even when system fonts are enlarged. */
    fun toolControlHeight(fontScale: Float): Int =
        kotlin.math.ceil(TOOL_CONTROL_HEIGHT_DP * fontScale.coerceAtLeast(1f)).toInt()

    /** Main-page selectors use three columns when they fit, then wrap to two or one. */
    fun columns(availableWidthDp: Float, fontScale: Float): Int {
        val scale = fontScale.coerceAtLeast(1f)
        return when {
            availableWidthDp >= 3 * MIN_SELECTOR_WIDTH_DP * scale + 2 * CONTROL_GAP_DP -> 3
            availableWidthDp >= 2 * MIN_SELECTOR_WIDTH_DP * scale + CONTROL_GAP_DP -> 2
            else -> 1
        }
    }

    enum class Selector { IDENTITY, EFFORT, HISTORY }

    fun selectorRows(availableWidthDp: Float, fontScale: Float): List<List<Selector>> =
        Selector.entries.chunked(columns(availableWidthDp, fontScale))

    /** Current window bounds between the status and navigation bars, including runtime cutouts. */
    fun availableHeight(screenHeight: Int, statusBarHeight: Int, navigationBarHeight: Int): Int =
        (screenHeight - statusBarHeight - navigationBarHeight).coerceAtLeast(0)

    fun fitMode(page: ReplyPage, isMainHomePage: Boolean, hasResult: Boolean, hasTopicBatch: Boolean,
        fullscreen: Boolean): ReplyDrawerFitMode = ReplyDrawerFitMode(
        detail = page == ReplyPage.DETAIL,
        expandedResults = expandsHomeResults(page == ReplyPage.HOME, isMainHomePage, hasResult, hasTopicBatch),
        fullscreen = page == ReplyPage.DETAIL && fullscreen,
    )

    fun homeTransitionFitMode(toPage: ReplyHomePage, hasResult: Boolean,
        hasTopicBatch: Boolean) = fitMode(ReplyPage.HOME, isMainHomePage = toPage == ReplyHomePage.MAIN,
        hasResult = hasResult, hasTopicBatch = hasTopicBatch, fullscreen = false)

    /** Only the report reader fills the bounds; other pages keep their natural height up to 95%. */
    fun height(page: ReplyPage, available: Int, contentHeight: Int, expandResults: Boolean = false): Int =
        if (page == ReplyPage.DETAIL) available.coerceAtLeast(0)
        else {
            val cap = (available.coerceAtLeast(0) * 0.95f).toInt()
            val minimum = if (page == ReplyPage.HOME && expandResults) (available.coerceAtLeast(0) * 0.88f).toInt() else 0
            minOf(maxOf(contentHeight.coerceAtLeast(0), minimum), cap)
        }

    /** Fullscreen paints behind the visible status bar; its widgets use a separate top inset. */
    fun windowHeight(page: ReplyPage, screenHeight: Int, statusBarHeight: Int, navigationBarHeight: Int,
        fullscreen: Boolean, expandResults: Boolean = false): Int {
        if (page == ReplyPage.DETAIL && fullscreen) return screenHeight.coerceAtLeast(0)
        val available = availableHeight(screenHeight, statusBarHeight, navigationBarHeight)
        return height(page, available, available, expandResults) + navigationBarHeight
    }
}

/** Insets snapshot used to avoid repeating a window fit for page changes with the same layout. */
internal data class ReplyDrawerFitInsets(val left: Int, val top: Int, val right: Int, val bottom: Int)

internal data class ReplyDrawerFitEnvironment(
    val hostWidth: Int,
    val hostHeight: Int,
    val orientation: Int,
    val screenWidthDp: Int,
    val screenHeightDp: Int,
    val densityDpi: Int,
    val visibleFrameTop: Int,
    val visibleFrameBottom: Int,
    val hostSystemBars: ReplyDrawerFitInsets,
    val hostVisibleBars: ReplyDrawerFitInsets,
    val drawerSystemBars: ReplyDrawerFitInsets,
    val drawerVisibleBars: ReplyDrawerFitInsets,
    val drawerIme: ReplyDrawerFitInsets,
    val mandatoryGestures: ReplyDrawerFitInsets,
)

/** Only these states can change the Dialog's layout mode; MAIN/TOOLS and retained pages are absent. */
internal data class ReplyDrawerFitMode(
    val detail: Boolean,
    val expandedResults: Boolean,
    val fullscreen: Boolean,
)

internal data class ReplyDrawerAppliedFit(
    val mode: ReplyDrawerFitMode,
    val environment: ReplyDrawerFitEnvironment,
    val surfaceHeight: Int,
    val windowWidth: Int,
    val windowHeight: Int,
    val safeInsets: ReplyDrawerFitInsets,
)

internal enum class ReplyDrawerWindowHeightMode { MATCH_PARENT, FIXED }

internal enum class ReplyDrawerHeightReason(val diagnostic: String) {
    OPEN("open"), RESULT("result"), PAGE("page"), CONTENT("content"), IME("ime"), OTHER("other")
}

internal object ReplyDrawerHeightTransition {
    const val DURATION_MS = 180L
    const val MIN_ANIMATION_DELTA_PX = 4

    fun fromHeight(layoutHeight: Int, measuredHeight: Int): Int =
        if (layoutHeight > 0) layoutHeight else measuredHeight.coerceAtLeast(1)

    fun diagnosticHeight(layoutHeight: Int, pixelHeight: Int): Int =
        if (layoutHeight == -2) -2 else if (layoutHeight > 0) layoutHeight else pixelHeight.coerceAtLeast(1)

    fun shouldAnimate(from: Int, to: Int, reason: ReplyDrawerHeightReason, imeVisible: Boolean,
        detailFullscreen: Boolean, openingFitPending: Boolean = false,
        homeTransitionSettling: Boolean = false): Boolean = from > 0 && to > 0 && from != to &&
        reason != ReplyDrawerHeightReason.OPEN && reason != ReplyDrawerHeightReason.IME &&
        kotlin.math.abs(to - from) >= MIN_ANIMATION_DELTA_PX && !imeVisible && !detailFullscreen &&
        !openingFitPending && !homeTransitionSettling

    /** A cancelled animation leaves all owners at the last applied frame, never at its old target. */
    fun alignedFit(fit: ReplyDrawerAppliedFit, layoutHeight: Int, measuredHeight: Int): ReplyDrawerAppliedFit =
        fit.copy(windowHeight = fromHeight(layoutHeight, measuredHeight))
}

/** The pager owns the clock: window and viewport consume the same eased fraction, including reversal. */
internal data class ReplyHomeWindowHeightTransition(val from: Int, val target: Int) {
    companion object {
        const val DURATION_MS = 240L

        fun fromCurrent(layoutHeight: Int, lastAppliedHeight: Int?, bodyHeight: Int,
            targetHeight: Int) = ReplyHomeWindowHeightTransition(
            ReplyDrawerHeightTransition.fromHeight(layoutHeight,
                lastAppliedHeight?.takeIf { it > 0 } ?: bodyHeight), targetHeight.coerceAtLeast(1))
    }

    val needsAnimation get() = ReplyDrawerHeightTransition.shouldAnimate(from, target,
        ReplyDrawerHeightReason.PAGE, imeVisible = false, detailFullscreen = false)

    val envelopeHeight get() = maxOf(from, target).coerceAtLeast(1)

    fun heightAt(fraction: Float) = ReplyHomePageTransitionFrame.at(from, target, fraction.coerceIn(0f, 1f))
    fun viewportHeightAt(chromeHeight: Int, fraction: Float) =
        (heightAt(fraction) - chromeHeight).coerceAtLeast(1)
    fun isSettled(layoutHeight: Int) = layoutHeight == target
}

internal data class ReplyHomeWindowFrame(
    val windowHeight: Int,
    val backgroundHeight: Int,
    val clipHeight: Int,
    val translationY: Float,
) {
    companion object {
        fun at(frameWindowHeight: Int, backgroundHeight: Int): ReplyHomeWindowFrame {
            val window = frameWindowHeight.coerceAtLeast(1)
            val background = maxOf(window, backgroundHeight.coerceAtLeast(1))
            return ReplyHomeWindowFrame(window, background, window, (background - window).toFloat())
        }
    }

    val visibleBottom get() = translationY + clipHeight
    val visibleBodyHeight get() = windowHeight

    fun containsTouch(y: Float) = y >= translationY && y < visibleBottom
}

/** Both the attach/insets pass and the initial asynchronous history render belong to opening. */
internal class ReplyDrawerOpeningFit {
    companion object {
        const val MIN_OPENING_MS = 300L
        const val QUIET_FRAME_MS = 32L
    }
    var pending = false
        private set
    private var shownAt = 0L
    private var contentChangedAt = 0L
    private var firstLayoutComplete = false

    fun begin(now: Long) {
        pending = true
        shownAt = now
        contentChangedAt = now
        firstLayoutComplete = false
    }
    fun contentChanged(now: Long) { if (pending) contentChangedAt = now }
    fun firstLayout() { firstLayoutComplete = true }
    fun end() { pending = false }
    fun remainingDelay(now: Long): Long =
        maxOf(shownAt + MIN_OPENING_MS, contentChangedAt + QUIET_FRAME_MS).minus(now).coerceAtLeast(0L)

    fun finishIfStable(now: Long, initialContentLoading: Boolean, fitQueued: Boolean): Boolean {
        if (pending && firstLayoutComplete && !initialContentLoading && !fitQueued && remainingDelay(now) == 0L) end()
        return !pending
    }
}

internal data class ReplyDrawerFitRequest(val reason: ReplyDrawerHeightReason, val animate: Boolean)

/** One traversal consumes all layout/insets/content requests, retaining the strongest reason. */
internal class ReplyDrawerFitQueue {
    var pending: ReplyDrawerFitRequest? = null
        private set
    fun request(reason: ReplyDrawerHeightReason, animate: Boolean = true) {
        val previous = pending
        val selected = if (previous != null && priority(previous.reason) > priority(reason)) previous.reason else reason
        pending = ReplyDrawerFitRequest(selected, animate && previous?.animate != false)
    }
    fun take(): ReplyDrawerFitRequest? = pending.also { pending = null }
    fun clear() { pending = null }
    private fun priority(reason: ReplyDrawerHeightReason): Int = when (reason) {
        ReplyDrawerHeightReason.IME -> 5
        ReplyDrawerHeightReason.OPEN -> 4
        ReplyDrawerHeightReason.RESULT -> 3
        ReplyDrawerHeightReason.PAGE -> 2
        ReplyDrawerHeightReason.CONTENT -> 1
        ReplyDrawerHeightReason.OTHER -> 0
    }
}

internal object ReplyDrawerFitPolicy {
    fun windowHeightMode(mode: ReplyDrawerFitMode): ReplyDrawerWindowHeightMode = when {
        mode.fullscreen -> ReplyDrawerWindowHeightMode.MATCH_PARENT
        else -> ReplyDrawerWindowHeightMode.FIXED
    }

    fun isNoOp(previous: ReplyDrawerAppliedFit?, mode: ReplyDrawerFitMode,
        environment: ReplyDrawerFitEnvironment, actualWidth: Int, actualHeight: Int,
        targetWidth: Int = actualWidth, targetHeight: Int = actualHeight): Boolean =
        previous != null && previous.mode == mode && previous.environment == environment &&
            previous.windowWidth == targetWidth && previous.windowHeight == targetHeight &&
            actualWidth == targetWidth && actualHeight == targetHeight

    fun shouldSetLayout(actualWidth: Int, actualHeight: Int, targetWidth: Int, targetHeight: Int): Boolean =
        actualWidth != targetWidth || actualHeight != targetHeight
}
