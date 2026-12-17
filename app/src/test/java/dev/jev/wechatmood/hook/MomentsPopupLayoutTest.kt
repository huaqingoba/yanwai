package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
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
}
