package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsPopupLayoutTest {
    @Test fun `popup height includes the native row gap and measured glass row`() {
        val size = MomentsPopupLayout.measure(
            nativeWidth = 658,
            nativeHeight = 137,
            barHeight = 68,
            gap = 4,
        )

        assertEquals(658, size.width)
        assertEquals(137, size.nativeHeight)
        assertEquals(68, size.barHeight)
        assertEquals(141, size.barTop)
        assertEquals(209, size.totalHeight)
    }

    @Test fun `wrapped native content and row offsets are included before adding the extension`() {
        val size = MomentsPopupLayout.measure(
            nativeWidth = 640,
            nativeHeight = 130,
            barHeight = 68,
            gap = 4,
            nativeLeft = 12,
            nativeTop = 8,
            contentTop = 0,
            contentHeight = 150,
            contentWidth = 658,
            bottomInset = 6,
        )

        assertEquals(658, size.width)
        assertEquals(12, size.barLeft)
        assertEquals(154, size.barTop)
        assertEquals(228, size.totalHeight)
    }

    @Test fun `popup position centers around the anchor and clamps to the visible frame`() {
        assertEquals(930, MomentsPopupLayout.popupTop(1000, 68, 209, 160, 3168))
        assertEquals(2894, MomentsPopupLayout.popupTop(3100, 68, 274, 160, 3168))
        assertEquals(160, MomentsPopupLayout.popupTop(100, 68, 274, 160, 3168))
    }

    @Test fun `fallback window offsets preserve start center and end alignment`() {
        assertEquals(120, MomentsPopupLayout.windowOffset(10, 100, 140, 110, MomentsPopupLayout.Alignment.START))
        assertEquals(130, MomentsPopupLayout.windowOffset(10, 100, 140, 100, MomentsPopupLayout.Alignment.CENTER))
        assertEquals(-130, MomentsPopupLayout.windowOffset(10, 100, 140, 100, MomentsPopupLayout.Alignment.END))
    }

    @Test fun `bar stays adjacent when native menu is at top or bottom of resized decor`() {
        val atTop = MomentsPopupLayout.placeBar(menuTop = 0, menuBottom = 137, hostHeight = 287,
            barHeight = 137, gap = 13)
        assertEquals(MomentsPopupLayout.Side.BELOW, atTop.side)
        assertEquals(150, atTop.top)
        assertTrue(atTop.fits)
        assertEquals(atTop.top, 137 + 13)
        assertEquals(287, atTop.top + 137)

        val atBottom = MomentsPopupLayout.placeBar(menuTop = 150, menuBottom = 287, hostHeight = 287,
            barHeight = 137, gap = 13)
        assertEquals(MomentsPopupLayout.Side.ABOVE, atBottom.side)
        assertEquals(0, atBottom.top)
        assertTrue(atBottom.fits)
        assertEquals(atBottom.top + 137 + 13, 150)

        val measuredSecondOpen = MomentsPopupLayout.measure(658, 137, 143, 13)
        assertEquals(293, measuredSecondOpen.totalHeight)
        val reusedBottom = MomentsPopupLayout.placeBar(156, 293, 293, 143, 13)
        assertEquals(MomentsPopupLayout.Side.ABOVE, reusedBottom.side)
        assertEquals(0, reusedBottom.top)
        assertTrue(reusedBottom.fits)

        // Reuse and repeated measurement are absolute placements, never accumulated margins.
        repeat(8) {
            assertEquals(atBottom, MomentsPopupLayout.placeBar(150, 287, 287, 137, 13))
            assertEquals(reusedBottom, MomentsPopupLayout.placeBar(156, 293, 293, 143, 13))
        }
    }

    @Test fun `popup containment rejects off-window and globally invisible rows`() {
        assertTrue(MomentsPopupLayout.containsBar(287, 0, 137, visibleRectNonEmpty = true))
        assertFalse(MomentsPopupLayout.containsBar(287, 300, 437, visibleRectNonEmpty = true))
        assertFalse(MomentsPopupLayout.containsBar(287, 0, 137, visibleRectNonEmpty = false))
        assertFalse(MomentsPopupLayout.containsBar(287, 150, 287, visibleRectNonEmpty = true,
            sameParent = false))
        assertFalse(MomentsPopupLayout.containsBar(287, 150, 287, visibleRectNonEmpty = true,
            sameWindow = false))
        assertFalse(MomentsPopupLayout.containsBar(287, 150, 288, visibleRectNonEmpty = true))
    }
}
