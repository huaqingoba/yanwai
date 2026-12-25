package dev.jev.wechatmood.hook

import kotlin.math.abs

/** Physical pixels in the overlay host's coordinate system, including translations and scroll. */
internal data class MomentsButtonRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top

    fun intersects(other: MomentsButtonRect): Boolean =
        width > 0 && height > 0 && other.width > 0 && other.height > 0 &&
            left < other.right && right > other.left && top < other.bottom && bottom > other.top

    fun offset(dx: Int, dy: Int): MomentsButtonRect =
        MomentsButtonRect(left + dx, top + dy, right + dx, bottom + dy)
}

internal data class MomentsFilterButtonLayout(val rect: MomentsButtonRect, val slotWidth: Int) {
    fun rightMargin(hostWidth: Int): Int = hostWidth - rect.right
}

internal object MomentsFilterLayoutPolicy {
    private const val BUTTON_COUNT = 2

    /**
     * Anchor to the native group's actual left edge, then fit both buttons into a free interval.
     * The native group itself is always an obstacle, preserving its drawing and hit areas.
     * Without a measured group, retain the previous two-slot end inset as the preferred position.
     * Null means no usable space; the caller must keep the overlay invisible and retry on pre-draw.
     */
    fun layout(
        hostWidth: Int,
        hostHeight: Int,
        groupRect: MomentsButtonRect?,
        slotWidth: Int,
        slotHeight: Int,
        titleRects: List<MomentsButtonRect> = emptyList(),
        nativeRects: List<MomentsButtonRect> = emptyList(),
        gap: Int = 0,
        minimumSlotWidth: Int = slotWidth,
        contentLeft: Int = 0,
        contentRight: Int = hostWidth,
    ): MomentsFilterButtonLayout? {
        if (hostWidth <= 0 || hostHeight <= 0 || slotWidth <= 0 || slotHeight <= 0) return null
        val leftEdge = contentLeft.coerceIn(0, hostWidth)
        val rightEdge = contentRight.coerceIn(leftEdge, hostWidth)
        val height = slotHeight.coerceAtMost(hostHeight)
        val top = groupRect?.takeIf { it.height > 0 }?.let {
            momentsButtonTopForGroup(hostHeight, it.top, it.height, height)
        } ?: ((hostHeight - height) / 2)
        val row = MomentsButtonRect(leftEdge, top, rightEdge, top + height)
        val clearance = gap.coerceAtLeast(0)
        val blocked = (titleRects + nativeRects + listOfNotNull(groupRect?.takeIf { it.width > 0 })).asSequence()
            .filter { it.intersects(row) }
            .map { (it.left - clearance).coerceAtLeast(leftEdge) to (it.right + clearance).coerceAtMost(rightEdge) }
            .sortedBy { it.first }
            .toList()
        val free = mutableListOf<Pair<Int, Int>>()
        var cursor = leftEdge
        blocked.forEach { (left, right) ->
            if (left > cursor) free += cursor to left
            cursor = maxOf(cursor, right)
        }
        if (cursor < rightEdge) free += cursor to rightEdge

        val preferredRight = groupRect?.takeIf { it.width > 0 }?.let { it.left - clearance }
            ?: (rightEdge - slotWidth * BUTTON_COUNT)
        val minimum = minimumSlotWidth.coerceIn(1, slotWidth)
        // Prefer normal touch targets anywhere in the bar; shrink only when none fit.
        val candidates = free.mapNotNull { (left, right) ->
            val fittedSlot = minOf(slotWidth, (right - left) / BUTTON_COUNT)
            if (fittedSlot < minimum) return@mapNotNull null
            val fittedRight = preferredRight.coerceIn(left + fittedSlot * BUTTON_COUNT, right)
            MomentsFilterButtonLayout(
                MomentsButtonRect(fittedRight - fittedSlot * BUTTON_COUNT, top, fittedRight, top + height),
                fittedSlot,
            )
        }
        return candidates.sortedWith(
            compareByDescending<MomentsFilterButtonLayout> { it.slotWidth }
                .thenBy {
                    val group = groupRect?.takeIf { it.width > 0 }
                    when {
                        group == null -> 0L
                        it.rect.right <= group.left -> (group.left - it.rect.right).toLong()
                        it.rect.left >= group.right -> (it.rect.left - group.right).toLong()
                        else -> 0L
                    }
                }
                .thenBy { abs(it.rect.right.toLong() - preferredRight) }
                .thenByDescending { it.rect.right },
        ).firstOrNull()
    }
}
