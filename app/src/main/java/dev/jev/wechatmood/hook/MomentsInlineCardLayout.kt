package dev.jev.wechatmood.hook

/** Pure host-local inset calculation for inline Moments cards. */
internal object MomentsInlineCardLayout {
    data class Alignment(
        val leftMargin: Int,
        val rightMargin: Int,
        val width: Int,
        val contentLeft: Int,
        val contentRight: Int,
    )

    /**
     * Convert a content column's bounds in its parent's coordinates to child margins.
     * Parent padding is already consumed by MATCH_PARENT measurement, so it is removed here.
     */
    fun align(
        parentWidth: Int,
        parentPaddingLeft: Int,
        parentPaddingRight: Int,
        contentLeft: Int,
        contentRight: Int,
    ): Alignment {
        require(parentWidth >= 0)
        val innerLeft = parentPaddingLeft.coerceIn(0, parentWidth)
        val innerRight = (parentWidth - parentPaddingRight).coerceIn(innerLeft, parentWidth)
        val left = contentLeft.coerceIn(innerLeft, innerRight)
        val right = contentRight.coerceIn(left, innerRight)
        val leftMargin = left - innerLeft
        val rightMargin = innerRight - right
        return Alignment(leftMargin, rightMargin, innerRight - innerLeft - leftMargin - rightMargin,
            contentLeft, contentRight)
    }
}
