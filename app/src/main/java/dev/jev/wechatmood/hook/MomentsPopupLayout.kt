package dev.jev.wechatmood.hook

/** Window bounds for an independent glass row hosted beside the native popup content. */
internal object MomentsPopupLayout {
    data class BarPlacement(val top: Int, val side: Side, val fits: Boolean)

    enum class Side { BELOW, ABOVE }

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

    /** Place the extension against the native row's actual host-local bounds after popup relayout. */
    fun placeBar(menuTop: Int, menuBottom: Int, hostHeight: Int, barHeight: Int, gap: Int): BarPlacement {
        require(menuTop >= 0 && menuBottom >= menuTop && hostHeight >= 0 && barHeight > 0 && gap >= 0)
        val below = menuBottom + gap
        if (below + barHeight <= hostHeight) return BarPlacement(below, Side.BELOW, true)
        val above = menuTop - gap - barHeight
        if (above >= 0) return BarPlacement(above, Side.ABOVE, true)

        // Keep the row adjacent to the larger available side. The caller's containment check
        // rejects this fallback if a malformed host cannot fit both rows without overlap.
        return if (hostHeight - menuBottom >= menuTop) BarPlacement(below, Side.BELOW, false)
        else BarPlacement(above, Side.ABOVE, false)
    }

    fun containsBar(hostHeight: Int, barTop: Int, barBottom: Int, visibleRectNonEmpty: Boolean,
        sameParent: Boolean = true, sameWindow: Boolean = true): Boolean =
        sameParent && sameWindow && visibleRectNonEmpty && hostHeight > 0 &&
            barTop >= 0 && barTop < barBottom && barBottom <= hostHeight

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

/** Pins an intrinsically measured native row while its containing popup is expanded. */
internal class MomentsPopupNativeRowHeight {
    private var originalHeight: Int? = null
    private var installedHeight: Int? = null

    fun pin(currentHeight: Int, measuredHeight: Int): Int {
        require(measuredHeight > 0)
        if (installedHeight == null) originalHeight = currentHeight
        installedHeight = measuredHeight
        return measuredHeight
    }

    /** Restore only our own value so a later host-side layout change is preserved. */
    fun restore(currentHeight: Int): Int {
        val restored = if (currentHeight == installedHeight) originalHeight ?: currentHeight else currentHeight
        originalHeight = null
        installedHeight = null
        return restored
    }
}

/** A fresh generation per popup open prevents a previous post's delayed resize from winning. */
internal class MomentsPopupExpansion {
    class Request internal constructor(val generation: Long, val targetHeight: Int)

    private var generation = 0L

    fun begin(targetHeight: Int): Request {
        require(targetHeight > 0)
        generation++
        return Request(generation, targetHeight)
    }

    fun isCurrent(request: Request): Boolean = request.generation == generation

    fun needsRetry(request: Request, attempt: Int, hostHeight: Int, barVisible: Boolean): Boolean =
        isCurrent(request) && attempt < MAX_RETRY_FRAMES &&
            (hostHeight < request.targetHeight || !barVisible)

    companion object {
        const val MAX_RETRY_FRAMES = 12
    }
}
