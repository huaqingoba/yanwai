package dev.jev.wechatmood.hook

/** Async content may grow the current secondary page; a page/bounds change measures it afresh. */
internal object ReplyDrawerContentFit {
    const val RECHECK_DELAY_MS = 64L
    const val MIN_CHANGE_PX = 4

    fun isSecondary(page: ReplyPage) = page != ReplyPage.HOME && page != ReplyPage.DETAIL

    fun shouldRequest(page: ReplyPage, imeVisible: Boolean, fullscreen: Boolean) =
        isSecondary(page) && !imeVisible && !fullscreen

    fun height(page: ReplyPage, measuredHeight: Int, previousHeight: Int, limit: Int,
        reason: ReplyDrawerHeightReason, environmentUnchanged: Boolean): Int {
        if (!isSecondary(page) || reason != ReplyDrawerHeightReason.CONTENT ||
            !environmentUnchanged || previousHeight <= 0) return measuredHeight
        val current = previousHeight.coerceAtMost(limit.coerceAtLeast(1))
        val target = measuredHeight.coerceIn(1, limit.coerceAtLeast(1))
        return if (target - current >= MIN_CHANGE_PX) target else current
    }
}
