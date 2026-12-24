package dev.jev.wechatmood.hook

/** Window bounds for an independent menu row hosted beside the native popup content. */
internal object MomentsPopupLayout {
    enum class DetailDetachAction { KEEP, REATTACH_MENU, REATTACH, WAIT_FOR_HOST, RESTORE_NATIVE }

    data class BarPlacement(val top: Int, val side: Side, val fits: Boolean)

    data class AnchorSnapshot(
        val left: Int,
        val top: Int,
        val width: Int,
        val height: Int,
        val visibleLeft: Int,
        val visibleTop: Int,
        val visibleRight: Int,
        val visibleBottom: Int,
        val trusted: Boolean,
        val source: String,
    )

    data class PopupPlacement(
        val left: Int,
        val top: Int,
        val side: Side,
        val fullyVisible: Boolean,
        val anchorTrusted: Boolean,
    )

    /** Screen-space layout bounds; drawing outside an ancestor does not extend touch dispatch. */
    data class TouchBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        fun contains(other: TouchBounds): Boolean = other.left < other.right && other.top < other.bottom &&
            left <= other.left && top <= other.top && right >= other.right && bottom >= other.bottom

        override fun toString() = "$left,$top,$right,$bottom"
    }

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

    /** Reserve the complete native row and extension row in a detail-page overlay host. */
    fun twoRowHeight(nativeHeight: Int, extensionHeight: Int, gap: Int): Int? {
        if (nativeHeight <= 0 || extensionHeight <= 0 || gap < 0) return null
        return nativeHeight + gap + extensionHeight
    }

    fun ancestorsCover(bounds: TouchBounds, ancestors: List<TouchBounds>): Boolean =
        ancestors.isNotEmpty() && ancestors.all { it.contains(bounds) }

    /** A detached child is still part of the visible native menu while its overlay host is attached. */
    fun detailMenuIsVisible(nativeMenuVisible: Boolean, menuInOverlay: Boolean, wrapperVisible: Boolean,
        wrapperInHostTree: Boolean, wrapperAttached: Boolean): Boolean =
        nativeMenuVisible && menuInOverlay && wrapperVisible && wrapperInHostTree && wrapperAttached

    /** Keep the extension row until the native menu hides; repair the child or wrapper after transient detaches. */
    fun detailDetachAction(nativeMenuVisible: Boolean, wrapperHasParent: Boolean,
        wrapperAttached: Boolean, nativeHostAttached: Boolean, nativeMenuAttached: Boolean = true,
        activityFinishing: Boolean = false): DetailDetachAction = when {
        !nativeMenuVisible || activityFinishing -> DetailDetachAction.RESTORE_NATIVE
        !nativeHostAttached -> DetailDetachAction.WAIT_FOR_HOST
        !nativeMenuAttached && wrapperAttached -> DetailDetachAction.REATTACH_MENU
        wrapperAttached || wrapperHasParent -> DetailDetachAction.KEEP
        else -> DetailDetachAction.REATTACH
    }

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

    /**
     * Place the complete native-plus-extension card against the click-time anchor snapshot.
     * Prefer below, flip above when the lower side is short, and clamp both axes to the
     * captured visible frame. An anchor that has gone off-screen falls back to the frame center.
     */
    fun placePopup(
        anchorLeft: Int,
        anchorTop: Int,
        anchorWidth: Int,
        anchorHeight: Int,
        popupWidth: Int,
        popupHeight: Int,
        visibleLeft: Int,
        visibleTop: Int,
        visibleRight: Int,
        visibleBottom: Int,
        horizontalGap: Int = 0,
        verticalGap: Int = 0,
    ): PopupPlacement {
        require(anchorWidth >= 0 && anchorHeight >= 0 && popupWidth > 0 && popupHeight > 0)
        require(visibleRight >= visibleLeft && visibleBottom >= visibleTop)
        require(horizontalGap >= 0 && verticalGap >= 0)

        val frameWidth = visibleRight - visibleLeft
        val frameHeight = visibleBottom - visibleTop
        val anchorRight = anchorLeft + anchorWidth
        val anchorBottom = anchorTop + anchorHeight
        val anchorTrusted = anchorWidth == 0 || anchorHeight == 0 ||
            (anchorRight > visibleLeft && anchorLeft < visibleRight &&
                anchorBottom > visibleTop && anchorTop < visibleBottom)
        val effectiveLeft = if (anchorTrusted) anchorLeft else visibleLeft + frameWidth / 2
        val effectiveTop = if (anchorTrusted) anchorTop else visibleTop + frameHeight / 2
        val effectiveWidth = if (anchorTrusted) anchorWidth else 0
        val effectiveHeight = if (anchorTrusted) anchorHeight else 0

        val below = effectiveTop + effectiveHeight + verticalGap
        val above = effectiveTop - verticalGap - popupHeight
        val latestTop = (visibleBottom - popupHeight).coerceAtLeast(visibleTop)
        val side: Side
        val requestedTop: Int
        when {
            below + popupHeight <= visibleBottom -> {
                side = Side.BELOW
                requestedTop = below
            }
            above >= visibleTop -> {
                side = Side.ABOVE
                requestedTop = above
            }
            else -> {
                side = Side.BELOW
                requestedTop = below
            }
        }
        val top = requestedTop.coerceIn(visibleTop, latestTop)

        // Preserve the existing left-of-anchor preference; clamp it when the anchor is near
        // the left edge, and keep the card's left edge at the frame edge if it is wider than it.
        val desiredLeft = effectiveLeft - popupWidth - horizontalGap
        val latestLeft = visibleRight - popupWidth
        val left = if (latestLeft < visibleLeft) visibleLeft else desiredLeft.coerceIn(visibleLeft, latestLeft)
        val fullyVisible = popupWidth <= frameWidth && popupHeight <= frameHeight &&
            left >= visibleLeft && top >= visibleTop && left + popupWidth <= visibleRight &&
            top + popupHeight <= visibleBottom
        return PopupPlacement(left, top, side, fullyVisible, anchorTrusted)
    }

    fun popupTop(anchorTop: Int, anchorHeight: Int, totalHeight: Int, visibleTop: Int, visibleBottom: Int): Int {
        require(anchorHeight >= 0 && totalHeight > 0 && visibleBottom >= visibleTop)
        val below = anchorTop + anchorHeight
        if (below + totalHeight <= visibleBottom) return below
        val above = anchorTop - totalHeight
        if (above >= visibleTop) return above
        val latestTop = (visibleBottom - totalHeight).coerceAtLeast(visibleTop)
        return below.coerceIn(visibleTop, latestTop)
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

/** WeChat 8.0.78's Improve content view uses this same delayed 200ms right-to-left entrance. */
internal object MomentsImprovePopupEntrance {
    const val START_OFFSET_MS = 100L
    const val DURATION_MS = 200L
    const val FROM_X = 1f
    const val TO_X = 0f
}

internal object MomentsDetailPopupEntrance {
    const val START_OFFSET_MS = 100L
    const val DURATION_MS = 200L
    const val FROM_X = 0f
    const val TO_X = 1f
    const val FROM_Y = 1f
    const val TO_Y = 1f
    const val PIVOT_TYPE_RELATIVE_TO_SELF = 1
    const val PIVOT_X = 1f
    const val PIVOT_Y = 0f
    const val INTERPOLATOR = "AccelerateDecelerateInterpolator"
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
