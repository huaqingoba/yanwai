package dev.jev.wechatmood.hook

/** Layout contract for the extension row; action cells share all space around fixed separators. */
internal object MomentsGlassBarLayout {
    const val ROW_GAP_DP = 1

    data class ChildBounds(
        val actionIndex: Int?,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
    ) {
        val width get() = right - left
        val height get() = bottom - top
    }

    /** Pixel-equivalent of the horizontal LinearLayout weights used by MomentsGlassBar. */
    fun measure(width: Int, height: Int, actionCount: Int, dividerWidth: Int,
        dividerHeight: Int = height): List<ChildBounds> {
        require(width > 0 && height > 0 && actionCount > 0 && dividerWidth >= 0)
        require(dividerHeight in 1..height)
        require(width >= actionCount) { "Every action needs at least one pixel" }
        val dividerCount = actionCount - 1
        val actualDividerWidth = if (dividerCount == 0) 0 else
            minOf(dividerWidth, ((width - actionCount) / dividerCount).coerceAtLeast(0))
        val actionSpace = width - dividerCount * actualDividerWidth
        val baseWidth = actionSpace / actionCount
        val remainder = actionSpace % actionCount
        val result = ArrayList<ChildBounds>(actionCount * 2 - 1)
        var left = 0
        repeat(actionCount) { index ->
            val cellWidth = baseWidth + if (index < remainder) 1 else 0
            result += ChildBounds(index, left, 0, left + cellWidth, height)
            left += cellWidth
            if (index < dividerCount) {
                val dividerTop = (height - dividerHeight) / 2
                result += ChildBounds(null, left, dividerTop, left + actualDividerWidth,
                    dividerTop + dividerHeight)
                left += actualDividerWidth
            }
        }
        check(left == width)
        return result
    }

    fun fits(width: Int, height: Int, children: List<ChildBounds>): Boolean =
        width > 0 && height > 0 && children.isNotEmpty() &&
            children.all { it.left >= 0 && it.top >= 0 && it.right <= width && it.bottom <= height &&
                it.width > 0 && it.height > 0 } && children.last().right == width
}
