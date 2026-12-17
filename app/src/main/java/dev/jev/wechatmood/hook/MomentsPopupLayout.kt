package dev.jev.wechatmood.hook

/** Window bounds for an independent glass row hosted beside the native popup content. */
internal object MomentsPopupLayout {
    data class Size(
        val width: Int,
        val nativeHeight: Int,
        val barHeight: Int,
        val gap: Int,
        val barLeft: Int,
        val barTop: Int,
        val totalHeight: Int,
    )

    fun measure(
        nativeWidth: Int,
        nativeHeight: Int,
        barHeight: Int,
        gap: Int,
        nativeLeft: Int = 0,
        nativeTop: Int = 0,
        rightInset: Int = 0,
        bottomInset: Int = 0,
        contentTop: Int = nativeTop,
        contentHeight: Int = nativeHeight,
        contentWidth: Int = nativeWidth,
    ): Size {
        require(nativeWidth > 0 && nativeHeight > 0 && barHeight > 0)
        require(gap >= 0 && nativeLeft >= 0 && nativeTop >= 0 && rightInset >= 0 && bottomInset >= 0)
        require(contentTop >= 0 && contentHeight > 0 && contentWidth > 0)
        val barTop = maxOf(nativeTop + nativeHeight, contentTop + contentHeight) + gap
        return Size(maxOf(nativeLeft + nativeWidth, contentWidth) + rightInset, nativeHeight, barHeight, gap,
            nativeLeft, barTop, barTop + barHeight + bottomInset)
    }

    fun popupTop(anchorTop: Int, anchorHeight: Int, totalHeight: Int, visibleTop: Int, visibleBottom: Int): Int {
        require(anchorHeight >= 0 && totalHeight > 0 && visibleBottom >= visibleTop)
        val desiredTop = anchorTop + (anchorHeight - totalHeight) / 2
        val latestTop = (visibleBottom - totalHeight).coerceAtLeast(visibleTop)
        return desiredTop.coerceIn(visibleTop, latestTop)
    }

    enum class Alignment { START, CENTER, END }

    /** Preserve WindowManager gravity while moving and resizing the fallback popup window. */
    fun windowOffset(oldOffset: Int, oldSize: Int, newSize: Int, screenDelta: Int, alignment: Alignment): Int =
        oldOffset + when (alignment) {
            Alignment.START -> screenDelta
            Alignment.CENTER -> screenDelta + (newSize - oldSize) / 2
            Alignment.END -> -screenDelta - (newSize - oldSize)
        }
}
