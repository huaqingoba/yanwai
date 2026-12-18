package dev.jev.wechatmood.hook

/** Layout contract for the extension row; action cells share all space around fixed separators. */
internal object MomentsGlassBarLayout {
    const val ROW_GAP_DP = 0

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
        dividerHeight: Int = height, nativeDividerCenter: Int? = null): List<ChildBounds> {
        require(width > 0 && height > 0 && actionCount > 0 && dividerWidth >= 0)
        require(dividerHeight in 1..height)
        require(width >= actionCount) { "Every action needs at least one pixel" }
        val dividerCount = actionCount - 1
        val actualDividerWidth = if (dividerCount == 0) 0 else
            minOf(dividerWidth, ((width - actionCount) / dividerCount).coerceAtLeast(0))
        val actionSpace = width - dividerCount * actualDividerWidth
        val actionWidths = if (actionCount == 2 && dividerCount == 1 && nativeDividerCenter != null) {
            val dividerLeft = (nativeDividerCenter - actualDividerWidth / 2)
                .coerceIn(1, (width - actualDividerWidth - 1).coerceAtLeast(1))
            listOf(dividerLeft, width - dividerLeft - actualDividerWidth)
        } else {
            val baseWidth = actionSpace / actionCount
            val remainder = actionSpace % actionCount
            List(actionCount) { index -> baseWidth + if (index < remainder) 1 else 0 }
        }
        val result = ArrayList<ChildBounds>(actionCount * 2 - 1)
        var left = 0
        repeat(actionCount) { index ->
            val cellWidth = actionWidths[index]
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

    fun actionWidths(width: Int, dividerWidth: Int, nativeDividerCenter: Int? = null): List<Int> =
        measure(width, 1, actionCount = 2, dividerWidth = dividerWidth, dividerHeight = 1,
            nativeDividerCenter = nativeDividerCenter).filter { it.actionIndex != null }.map { it.width }

    fun fits(width: Int, height: Int, children: List<ChildBounds>): Boolean =
        width > 0 && height > 0 && children.isNotEmpty() &&
            children.all { it.left >= 0 && it.top >= 0 && it.right <= width && it.bottom <= height &&
                it.width > 0 && it.height > 0 } && children.last().right == width
}
