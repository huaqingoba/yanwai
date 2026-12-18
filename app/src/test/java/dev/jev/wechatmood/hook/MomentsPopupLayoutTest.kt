package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsPopupLayoutTest {
    @Test fun `658 by 137 extension gives both actions full weighted cells around the aligned divider`() {
        val children = MomentsGlassBarLayout.measure(658, 137, MOMENTS_ACTION_OPTIONS.size,
            dividerWidth = 3, dividerHeight = 65, nativeDividerCenter = 329)
        val actions = children.filter { it.actionIndex != null }
        val divider = children.single { it.actionIndex == null }

        assertEquals(listOf(0, 1), actions.map { it.actionIndex })
        assertEquals(listOf(328, 327), actions.map { it.width })
        assertEquals(137, actions.first().height)
        assertEquals(137, actions.last().height)
        assertEquals(328, divider.left)
        assertEquals(331, divider.right)
        assertTrue(kotlin.math.abs((divider.left + divider.right) / 2.0 - 329.0) <= 1.0)
        assertTrue(kotlin.math.abs((divider.top + divider.bottom) / 2.0 - 68.5) <= 0.5)
        assertTrue(MomentsGlassBarLayout.fits(658, 137, children))

        for (width in listOf(320, 658, 1080)) {
            val measured = MomentsGlassBarLayout.measure(width, 137, MOMENTS_ACTION_OPTIONS.size,
                dividerWidth = 3, dividerHeight = 65, nativeDividerCenter = width / 2)
            val cells = measured.filter { it.actionIndex != null }
            assertTrue("width=$width", cells.all { it.width > 0 })
            assertTrue("width=$width", kotlin.math.abs(cells[0].width - cells[1].width) <= 1)
            val divider = measured.single { it.actionIndex == null }
            assertTrue("width=$width divider=$divider", kotlin.math.abs(
                (divider.left + divider.right) / 2.0 - width / 2.0) <= 0.5)
            assertTrue("width=$width", MomentsGlassBarLayout.fits(width, 137, measured))
        }
    }

    @Test fun `popup height joins the native row directly to the same height extension`() {
        val size = MomentsPopupLayout.measure(
            nativeWidth = 658,
            nativeHeight = 137,
            barHeight = 68,
            gap = 0,
        )

        assertEquals(658, size.width)
        assertEquals(137, size.nativeHeight)
        assertEquals(68, size.barHeight)
        assertEquals(137, size.barTop)
        assertEquals(205, size.totalHeight)
    }

    @Test fun `wrapped native content and row offsets are included before adding the extension`() {
        val size = MomentsPopupLayout.measure(
            nativeWidth = 640,
            nativeHeight = 130,
            barHeight = 68,
            gap = 0,
            nativeLeft = 12,
            nativeTop = 8,
            contentTop = 0,
            contentHeight = 150,
            contentWidth = 658,
            bottomInset = 6,
        )

        assertEquals(658, size.width)
        assertEquals(12, size.barLeft)
        assertEquals(150, size.barTop)
        assertEquals(224, size.totalHeight)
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

    @Test fun `bar stays seam free when native menu is at top or bottom of resized decor`() {
        val atTop = MomentsPopupLayout.placeBar(menuTop = 0, menuBottom = 137, hostHeight = 274,
            barHeight = 137, gap = 0)
        assertEquals(MomentsPopupLayout.Side.BELOW, atTop.side)
        assertEquals(137, atTop.top)
        assertTrue(atTop.fits)
        assertEquals(atTop.top, 137)
        assertEquals(274, atTop.top + 137)

        val atBottom = MomentsPopupLayout.placeBar(menuTop = 137, menuBottom = 274, hostHeight = 274,
            barHeight = 137, gap = 0)
        assertEquals(MomentsPopupLayout.Side.ABOVE, atBottom.side)
        assertEquals(0, atBottom.top)
        assertTrue(atBottom.fits)
        assertEquals(atBottom.top + 137, 137)

        val measuredSecondOpen = MomentsPopupLayout.measure(658, 137, 143, 0)
        assertEquals(280, measuredSecondOpen.totalHeight)
        val reusedBottom = MomentsPopupLayout.placeBar(143, 280, 280, 143, 0)
        assertEquals(MomentsPopupLayout.Side.ABOVE, reusedBottom.side)
        assertEquals(0, reusedBottom.top)
        assertTrue(reusedBottom.fits)

        // Reuse and repeated measurement are absolute placements, never accumulated margins.
        repeat(8) {
            assertEquals(atBottom, MomentsPopupLayout.placeBar(137, 274, 274, 137, 0))
            assertEquals(reusedBottom, MomentsPopupLayout.placeBar(143, 280, 280, 143, 0))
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

    @Test fun `fresh popup expansions cover first open dismiss reopen and cross-post reuse`() {
        val expansion = MomentsPopupExpansion()
        val firstOpen = expansion.begin(274)
        assertTrue(expansion.needsRetry(firstOpen, attempt = 0, hostHeight = 137, barVisible = false))
        assertTrue(expansion.needsRetry(firstOpen, attempt = 5, hostHeight = 137, barVisible = false))
        assertFalse(expansion.needsRetry(firstOpen, attempt = 6, hostHeight = 274, barVisible = true))

        val reopened = expansion.begin(274)
        assertFalse(expansion.isCurrent(firstOpen))
        assertTrue(expansion.isCurrent(reopened))
        assertTrue(expansion.needsRetry(reopened, attempt = 0, hostHeight = 137, barVisible = false))
        val differentPost = expansion.begin(286)
        assertFalse(expansion.isCurrent(reopened))
        assertTrue(expansion.needsRetry(differentPost, attempt = 1, hostHeight = 137, barVisible = true))
        assertFalse(expansion.needsRetry(differentPost, attempt = MomentsPopupExpansion.MAX_RETRY_FRAMES,
            hostHeight = 137, barVisible = false))
    }

    @Test fun `narrow action cells keep an icon and four visible label characters`() {
        for (width in listOf(658, 320)) {
            val cells = MomentsGlassBarLayout.measure(width, 137, actionCount = 2, dividerWidth = 2,
                nativeDividerCenter = 0).filter { it.actionIndex != null }
            cells.forEach { cell ->
                val content = MomentsGlassBarLayout.actionContent(cell.width, 137, 4, density = 1f)
                assertTrue(content.iconWidth > 0)
                assertTrue(content.iconHeight > 0)
                assertTrue(content.labelWidth > 0)
                assertTrue(content.textSizePx * 4 <= content.labelWidth + .01f)
            }
        }
    }
}
