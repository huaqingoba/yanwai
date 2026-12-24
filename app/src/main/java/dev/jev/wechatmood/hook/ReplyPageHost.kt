package dev.jev.wechatmood.hook

import android.content.Context
import android.view.View
import android.widget.FrameLayout

internal enum class ReplyPage { HOME, STYLE, PROFILE, REPORT, HISTORY, SEARCH, GROUP_ROLES, DATA_TOOLS, AGENT, MORE, DETAIL }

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

    fun addPage(page: ReplyPage, view: View) {
        check(page !in pages)
        pages[page] = view
        addView(view, LayoutParams(-1, if (page == ReplyPage.DETAIL || page == ReplyPage.AGENT) -1 else -2))
        view.visibility = if (page == navigation.current) View.VISIBLE else View.GONE
    }

    fun show(page: ReplyPage, beforeDisplay: () -> Unit = {}, afterDisplay: () -> Unit = {}) {
        check(page in pages)
        navigation.open(page)
        beforeDisplay()
        display(page)
        afterDisplay()
    }

    private fun display(page: ReplyPage) {
        pages.forEach { (key, view) -> view.visibility = if (key == page) View.VISIBLE else View.GONE }
        requestLayout()
    }

    fun back(): Boolean {
        if (!navigation.back()) return false
        display(navigation.current)
        return true
    }
}
