package dev.jev.wechatmood.hook

/** Layout contract for the extension row; native measurements never control action weights. */
internal object MomentsGlassBarLayout {
    const val ROW_GAP_DP = 0
    const val TEXT_SIZE_SP = 14f
    const val ICON_SIZE_DP = 16f
    const val CONTENT_GAP_DP = 4f
    const val CONTENT_PADDING_DP = 4f
    private const val COMPACT_CELL_MIN_DP = 76f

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

    data class ActionContent(
        val vertical: Boolean,
        val iconWidth: Int,
        val iconHeight: Int,
        val labelWidth: Int,
        val contentGap: Int,
        val horizontalPadding: Int,
        val verticalPadding: Int,
        val textSizePx: Float,
    )

    data class PreparedAction(val cellWidth: Int, val content: ActionContent)

    data class LabelBounds(val left: Int, val right: Int) {
        val width get() = right - left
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
        // PopupDecorView can report an unlaid-out native divider at x=0 or x=1. The
        // extension always divides its available width evenly, independent of that state.
        val baseWidth = actionSpace / actionCount
        val remainder = actionSpace % actionCount
        val actionWidths = List(actionCount) { index -> baseWidth + if (index < remainder) 1 else 0 }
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

    /** Geometry installed synchronously before the first exact-width view measurement. */
    fun prepareActions(width: Int, rowHeight: Int, dividerWidth: Int, labels: List<String>, density: Float): List<PreparedAction> {
        require(labels.isNotEmpty())
        val widths = actionWidths(width, dividerWidth)
        require(widths.size == labels.size) { "Action labels and action cells differ" }
        return labels.indices.map { index ->
            PreparedAction(widths[index], actionContent(widths[index], rowHeight,
                labels[index].length.coerceAtLeast(1), density))
        }
    }

    /** Keep 14sp text and 16dp icons at normal widths; use a stacked compact cell when needed. */
    fun actionContent(cellWidth: Int, rowHeight: Int, labelLength: Int, density: Float,
        requestedTextSp: Float = TEXT_SIZE_SP): ActionContent {
        require(cellWidth > 0 && rowHeight > 0 && labelLength > 0 && density > 0f)
        val compact = cellWidth < COMPACT_CELL_MIN_DP * density
        val horizontalPadding = minOf(dp(CONTENT_PADDING_DP, density), ((cellWidth - 1) / 2).coerceAtLeast(0))
        val verticalPadding = minOf(dp(2f, density), ((rowHeight - 1) / 2).coerceAtLeast(0))
        val iconSide = minOf(dp(ICON_SIZE_DP, density),
            (cellWidth - 2 * horizontalPadding).coerceAtLeast(1),
            (rowHeight - 2 * verticalPadding).coerceAtLeast(1)).coerceAtLeast(1)
        val gap = minOf(dp(if (compact) 2f else CONTENT_GAP_DP, density),
            (rowHeight - iconSide - 2 * verticalPadding).coerceAtLeast(0))
        val labelWidth = if (compact) {
            (cellWidth - 2 * horizontalPadding).coerceAtLeast(1)
        } else {
            (cellWidth - 2 * horizontalPadding - iconSide - gap).coerceAtLeast(1)
        }
        val requestedPx = requestedTextSp * density
        // CJK glyph advance is approximately one em. The live TextView additionally fits
        // against its actual Paint measurement after layout to cover font-specific metrics.
        val widthFitPx = labelWidth.toFloat() / labelLength * .94f
        val heightFitPx = (rowHeight - 2 * verticalPadding - iconSide - gap).coerceAtLeast(1) / 1.2f
        val textSizePx = minOf(requestedPx, widthFitPx, heightFitPx).coerceAtLeast(1f)
        return ActionContent(compact, iconSide, iconSide, labelWidth, gap,
            horizontalPadding, verticalPadding, textSizePx)
    }

    /** Expected button-local label bounds after the first exact-width measure. */
    fun actionLabelBounds(cellWidth: Int, content: ActionContent): LabelBounds {
        require(cellWidth > 0)
        val left = if (content.vertical) {
            content.horizontalPadding + ((cellWidth - 2 * content.horizontalPadding - content.labelWidth) / 2)
        } else {
            content.horizontalPadding + content.iconWidth + content.contentGap
        }
        return LabelBounds(left, left + content.labelWidth)
    }

    fun labelVisible(cellWidth: Int, content: ActionContent, measuredTextWidth: Float): Boolean {
        val bounds = actionLabelBounds(cellWidth, content)
        return content.labelWidth > 0 && measuredTextWidth > 0f && bounds.left >= 0 &&
            bounds.right <= cellWidth && measuredTextWidth <= bounds.width + 1f
    }

    private fun dp(value: Float, density: Float) = (value * density + .5f).toInt().coerceAtLeast(0)

    fun fits(width: Int, height: Int, children: List<ChildBounds>): Boolean =
        width > 0 && height > 0 && children.isNotEmpty() &&
            children.all { it.left >= 0 && it.top >= 0 && it.right <= width && it.bottom <= height &&
                it.width > 0 && it.height > 0 } && children.last().right == width
}
