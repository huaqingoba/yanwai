package dev.jev.wechatmood.hook

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout

internal enum class ReplyPage { HOME, STYLE, PROFILE, REPORT, HISTORY, DETAIL }

/** Secondary pages have one return destination; top-bar clicks never grow a back stack. */
internal class ReplyPageNavigation {
    var current = ReplyPage.HOME
        private set

    fun open(page: ReplyPage) { current = page }
    fun back(): Boolean {
        if (current == ReplyPage.HOME) return false
        current = ReplyPage.HOME
        return true
    }
}

/** Pages stay attached: switching cannot cancel jobs, lose edits, or recreate a WebView. */
internal class ReplyPageHost(context: Context) : FrameLayout(context) {
    val navigation = ReplyPageNavigation()
    private val pages = linkedMapOf<ReplyPage, View>()
    private var animation: ValueAnimator? = null
    private var animatedHeight: Int? = null
    private var animateFrom: Int? = null

    fun addPage(page: ReplyPage, view: View) {
        check(page !in pages)
        pages[page] = view
        addView(view, LayoutParams(-1, -2))
        view.visibility = if (page == navigation.current) View.VISIBLE else View.GONE
    }

    fun show(page: ReplyPage) {
        check(page in pages)
        if (navigation.current == page) return
        navigation.open(page)
        display(page)
    }

    private fun display(page: ReplyPage) {
        animation?.cancel()
        animateFrom = height.takeIf { it > 0 }
        animatedHeight = null
        pages.forEach { (key, view) -> view.visibility = if (key == page) View.VISIBLE else View.GONE }
        requestLayout()
    }

    fun back(): Boolean {
        if (!navigation.back()) return false
        display(navigation.current)
        return true
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val target = measuredHeight
        animateFrom?.let { from ->
            animateFrom = null
            if (from != target) {
                val next = ValueAnimator.ofInt(from, target).apply {
                    duration = 180
                    interpolator = DecelerateInterpolator()
                    addUpdateListener { animatedHeight = it.animatedValue as Int; requestLayout() }
                    addListener(object : AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animator: Animator) {
                            if (animation === animator) { animatedHeight = null; animation = null; requestLayout() }
                        }
                    })
                }
                animatedHeight = from
                animation = next
                post { if (animation === next) next.start() }
            }
        }
        animatedHeight?.let {
            val cap = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) Int.MAX_VALUE
                else MeasureSpec.getSize(heightMeasureSpec)
            setMeasuredDimension(measuredWidth, it.coerceAtMost(cap))
        }
    }

    override fun onDetachedFromWindow() {
        animation?.cancel()
        super.onDetachedFromWindow()
    }
}
