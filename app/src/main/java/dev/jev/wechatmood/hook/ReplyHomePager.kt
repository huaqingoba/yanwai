package dev.jev.wechatmood.hook

import android.content.Context
import android.view.MotionEvent
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import kotlin.math.abs

internal enum class ReplyHomePage(val index: Int) {
    MAIN(0), TOOLS(1);

    val pageNumber get() = index + 1
}

/** Stateless-per-drawer navigation shared by the swipe rail and its page dots. */
internal class ReplyHomePageNavigation {
    var current = ReplyHomePage.MAIN
        private set

    fun show(page: ReplyHomePage) { current = page }

    fun pageAt(scrollX: Int, pageWidth: Int): ReplyHomePage {
        if (pageWidth <= 0) return current
        current = if (scrollX >= pageWidth / 2) ReplyHomePage.TOOLS else ReplyHomePage.MAIN
        return current
    }

    fun pageForSwipe(fingerDeltaX: Float): ReplyHomePage =
        if (fingerDeltaX < 0f) ReplyHomePage.TOOLS else ReplyHomePage.MAIN
}

/** Fixed-width swipe pages resize to the selected page's natural height within the drawer's height spec. */
internal class ReplyHomePager(context: Context, private val onPageChanged: (ReplyHomePage) -> Unit) : HorizontalScrollView(context) {
    val navigation = ReplyHomePageNavigation()
    private val rail = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
    private val pages = mutableListOf<View>()
    private var downX = 0f

    init {
        isHorizontalScrollBarEnabled = false
        isFillViewport = false
        isSmoothScrollingEnabled = true
        overScrollMode = View.OVER_SCROLL_NEVER
        addView(rail, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> downX = event.x
                MotionEvent.ACTION_UP -> {
                    val distance = event.x - downX
                    val target = if (abs(distance) >= dp(14)) navigation.pageForSwipe(distance)
                        else navigation.pageAt(scrollX, width)
                    post { showPage(target) }
                }
                MotionEvent.ACTION_CANCEL -> {
                    val target = navigation.pageAt(scrollX, width)
                    post { showPage(target) }
                }
            }
            false // Keep HorizontalScrollView's normal nested horizontal/vertical gesture handling.
        }
        setOnScrollChangeListener { _, x, _, _, _ ->
            val previous = navigation.current
            val page = navigation.pageAt(x, width)
            if (page != previous) requestLayout()
            onPageChanged(page)
        }
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) downX = event.x
        return super.onInterceptTouchEvent(event)
    }

    fun addPage(page: View) {
        check(pages.size < ReplyHomePage.entries.size) { "The reply home has exactly two pages" }
        pages += page
        rail.addView(page, LinearLayout.LayoutParams(maxOf(width, 1), LayoutParams.WRAP_CONTENT))
    }

    fun showPage(page: ReplyHomePage, smooth: Boolean = true) {
        val changed = navigation.current != page
        navigation.show(page)
        if (changed) requestLayout()
        onPageChanged(page)
        val target = width * page.index
        if (smooth) smoothScrollTo(target, 0) else scrollTo(target, 0)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val pageWidth = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
        if (pageWidth > 0) {
            val railWidth = pageWidth * pages.size + rail.paddingLeft + rail.paddingRight
            if (rail.layoutParams.width != railWidth) {
                rail.layoutParams = rail.layoutParams.apply { width = railWidth }
            }
            pages.forEach { page ->
                val params = page.layoutParams as LinearLayout.LayoutParams
                if (params.width != pageWidth) page.layoutParams = params.apply { width = pageWidth }
            }
        }

        // The rail is wider than the viewport, so its default WRAP_CONTENT measurement uses the
        // tallest page. Measure the selected page first and constrain the rail to that height;
        // otherwise a taller tools page leaves blank space below the shorter reply page.
        val activePage = pages.getOrNull(navigation.current.index)
        if (activePage != null) {
            val pageWidthSpec = MeasureSpec.makeMeasureSpec(pageWidth, MeasureSpec.EXACTLY)
            val pageHeightSpec = getChildMeasureSpec(heightMeasureSpec,
                paddingTop + paddingBottom + rail.paddingTop + rail.paddingBottom, LayoutParams.WRAP_CONTENT)
            activePage.measure(pageWidthSpec, pageHeightSpec)
            val railHeight = activePage.measuredHeight + rail.paddingTop + rail.paddingBottom
            if (rail.layoutParams.height != railHeight) rail.layoutParams.height = railHeight
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        super.onSizeChanged(width, height, oldWidth, oldHeight)
        if (width > 0 && oldWidth > 0) post { showPage(navigation.current, smooth = false) }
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
