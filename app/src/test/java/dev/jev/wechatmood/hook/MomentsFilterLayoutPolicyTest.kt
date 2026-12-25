package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsFilterLayoutPolicyTest {
    private val title = MomentsButtonRect(600, 40, 840, 124)
    private val navigation = MomentsButtonRect(0, 0, 164, 164)
    private val camera = MomentsButtonRect(1344, 0, 1440, 164)

    private fun place(
        width: Int = 1440,
        height: Int = 164,
        group: MomentsButtonRect? = camera,
        slot: Int = 96,
        slotHeight: Int = 164,
        titles: List<MomentsButtonRect> = listOf(title),
        native: List<MomentsButtonRect> = listOf(navigation, camera),
        gap: Int = 8,
        minimumSlot: Int = slot,
        contentLeft: Int = 0,
        contentRight: Int = width,
    ): MomentsFilterButtonLayout? = MomentsFilterLayoutPolicy.layout(
        width, height, group, slot, slotHeight, titles, native, gap, minimumSlot, contentLeft, contentRight,
    )

    @Test fun `1440 pixel toolbar keeps both buttons outside centered title back and camera`() {
        val layout = requireNotNull(place())

        assertEquals(MomentsButtonRect(1144, 0, 1336, 164), layout.rect)
        assertEquals(96, layout.slotWidth)
        assertEquals(104, layout.rightMargin(1440))
        listOf(title, navigation, camera).forEach { assertFalse(layout.rect.intersects(it)) }
    }

    @Test fun `a cached container width that would cover the title is not used as an inset`() {
        // A possible stale width, not a measured value from the user's device.
        val staleContainerWidth = 600
        val previousRight = 1440 - staleContainerWidth
        val previous = MomentsButtonRect(previousRight - 192, 0, previousRight, 164)
        assertTrue(previous.intersects(title))

        val fixed = requireNotNull(place())
        assertFalse(fixed.rect.intersects(title))
        assertNotEquals(staleContainerWidth, fixed.rightMargin(1440))
    }

    @Test fun `buttons sit beside the measured native group and reserve its full bounds`() {
        val group = MomentsButtonRect(1248, 0, 1344, 164)
        val layout = requireNotNull(place(group = group, native = listOf(navigation)))

        assertEquals(MomentsButtonRect(1048, 0, 1240, 164), layout.rect)
        assertEquals(1440 - group.left + 8, layout.rightMargin(1440))
        assertEquals(192, layout.rect.width)
        assertFalse(layout.rect.intersects(group))
    }

    @Test fun `native actions remain unobscured even when their views have no click listener`() {
        val layout = requireNotNull(place(titles = emptyList()))

        assertEquals(camera.left - 8, layout.rect.right)
        assertFalse(layout.rect.intersects(camera))
    }

    @Test fun `inset native group falls back to its other side when the left gap cannot fit`() {
        val insetGroup = MomentsButtonRect(900, 0, 996, 164)
        val layout = requireNotNull(place(group = insetGroup, native = listOf(navigation, insetGroup)))

        assertEquals(MomentsButtonRect(1004, 0, 1196, 164), layout.rect)
        assertFalse(layout.rect.intersects(title))
        assertFalse(layout.rect.intersects(insetGroup))
    }

    @Test fun `translated and scrolled group coordinates move both axes together`() {
        val group = MomentsButtonRect(1000, 700, 1100, 780)
        val original = requireNotNull(place(height = 1000, group = group, slotHeight = 96,
            titles = emptyList(), native = listOf(group)))
        val movedGroup = group.offset(40, -200)
        val moved = requireNotNull(place(height = 1000, group = movedGroup, slotHeight = 96,
            titles = emptyList(), native = listOf(movedGroup)))

        assertEquals(MomentsButtonRect(800, 692, 992, 788), original.rect)
        assertEquals(original.rect.offset(40, -200), moved.rect)
    }

    @Test fun `without title and measured group retain the previous two slot fallback inset`() {
        val layout = requireNotNull(place(group = null, titles = emptyList(), native = listOf(navigation)))

        assertEquals(MomentsButtonRect(1056, 0, 1248, 164), layout.rect)
        assertEquals(192, layout.rightMargin(1440))
    }

    @Test fun `unmeasured group falls back to the same position as an absent group`() {
        val emptyGroup = MomentsButtonRect(0, 0, 0, 0)
        assertEquals(place(group = null, native = emptyList()), place(group = emptyGroup, native = emptyList()))
    }

    @Test fun `title protection still applies when no native group was located`() {
        val fallbackTitle = MomentsButtonRect(1056, 20, 1256, 144)
        val layout = requireNotNull(place(group = null, titles = listOf(fallbackTitle), native = listOf(navigation)))

        assertFalse(layout.rect.intersects(fallbackTitle))
        assertFalse(layout.rect.intersects(navigation))
        assertTrue(layout.rect.right <= 1440)
    }

    @Test fun `a late title or an animating title causes the previous position to be rejected`() {
        val before = requireNotNull(place(titles = emptyList()))
        val animatedTitle = before.rect
        val after = requireNotNull(place(titles = listOf(title, animatedTitle)))

        assertNotEquals(before.rect, after.rect)
        assertFalse(after.rect.intersects(animatedTitle))
        assertFalse(after.rect.intersects(title))
        assertFalse(after.rect.intersects(navigation))
    }

    @Test fun `long title can move the buttons to the safe interval between back and title`() {
        val longTitle = MomentsButtonRect(500, 20, 1340, 144)
        val layout = requireNotNull(place(titles = listOf(longTitle)))

        assertEquals(492, layout.rect.right)
        assertFalse(layout.rect.intersects(longTitle))
        assertFalse(layout.rect.intersects(navigation))
    }

    @Test fun `normal slots stay full size even when a closer interval would require shrinking`() {
        val group = MomentsButtonRect(480, 0, 600, 56)
        val layout = requireNotNull(place(width = 600, height = 56, group = group, slot = 80, slotHeight = 56,
            titles = listOf(MomentsButtonRect(216, 0, 344, 56)),
            native = listOf(MomentsButtonRect(0, 0, 56, 56), group), gap = 0, minimumSlot = 40))

        assertEquals(80, layout.slotWidth)
        assertEquals(MomentsButtonRect(56, 0, 216, 56), layout.rect)
    }

    @Test fun `crowded bar shrinks both slots equally while retaining title and native clearance`() {
        val group = MomentsButtonRect(432, 0, 480, 56)
        val compactTitle = MomentsButtonRect(160, 10, 320, 46)
        val back = MomentsButtonRect(0, 0, 56, 56)
        val layout = requireNotNull(place(width = 480, height = 56, group = group, slot = 96, slotHeight = 56,
            titles = listOf(compactTitle), native = listOf(back, group), minimumSlot = 48))

        assertEquals(48, layout.slotWidth)
        assertEquals(MomentsButtonRect(328, 0, 424, 56), layout.rect)
        listOf(compactTitle, back, group).forEach { assertFalse(layout.rect.intersects(it)) }
    }

    @Test fun `impossible bar returns no placement instead of covering title or return arrow`() {
        assertNull(place(width = 320, height = 56, group = MomentsButtonRect(272, 0, 320, 56), slot = 48,
            slotHeight = 56, titles = listOf(MomentsButtonRect(56, 0, 272, 56)),
            native = listOf(MomentsButtonRect(0, 0, 56, 56), MomentsButtonRect(272, 0, 320, 56)), minimumSlot = 24))
        assertNull(place(titles = listOf(MomentsButtonRect(0, 0, 1440, 164))))
    }

    @Test fun `space can recover after a previously impossible title layout`() {
        assertNull(place(titles = listOf(MomentsButtonRect(0, 0, 1440, 164))))
        assertEquals(MomentsButtonRect(1144, 0, 1336, 164), requireNotNull(place()).rect)
    }

    @Test fun `host horizontal padding is respected`() {
        val layout = requireNotNull(place(group = MomentsButtonRect(1400, 0, 1600, 164),
            titles = emptyList(), native = emptyList(), contentLeft = 32, contentRight = 1408))

        assertEquals(1392, layout.rect.right)
        assertTrue(layout.rect.left >= 32)
        assertEquals(48, layout.rightMargin(1440))
    }

    @Test fun `offscreen preferred group edge never moves overlay outside host`() {
        listOf(MomentsButtonRect(-500, 0, -400, 164), MomentsButtonRect(2000, 0, 2200, 164)).forEach { group ->
            val layout = requireNotNull(place(group = group, titles = emptyList(), native = emptyList()))
            assertTrue(layout.rect.left >= 0)
            assertTrue(layout.rect.right <= 1440)
        }
    }

    @Test fun `group below host clamps overlay to bottom and tall slots fit the host height`() {
        val bottom = requireNotNull(place(height = 200, group = MomentsButtonRect(1344, 300, 1440, 380),
            slotHeight = 80, titles = emptyList(), native = emptyList()))
        assertEquals(120, bottom.rect.top)
        assertEquals(200, bottom.rect.bottom)
        val tall = requireNotNull(place(height = 56, slotHeight = 192, titles = emptyList(), native = emptyList()))
        assertEquals(0, tall.rect.top)
        assertEquals(56, tall.rect.height)
    }

    @Test fun `titles in a different vertical band do not displace a safe overlay`() {
        val above = MomentsButtonRect(1100, -100, 1400, 0)
        val below = MomentsButtonRect(1100, 164, 1400, 300)
        val expected = place(titles = emptyList())

        assertEquals(expected, place(titles = listOf(above, below)))
    }

    @Test fun `overlapping title and navigation obstacles merge without leaving an unsafe gap`() {
        val titles = listOf(MomentsButtonRect(100, 0, 800, 164), MomentsButtonRect(700, 0, 1200, 164))
        val layout = requireNotNull(place(titles = titles, slot = 48))

        assertEquals(MomentsButtonRect(1240, 0, 1336, 164), layout.rect)
        (titles + listOf(navigation, camera)).forEach { assertFalse(layout.rect.intersects(it)) }
    }

    @Test fun `odd available width still produces two equal slots`() {
        val layout = requireNotNull(place(width = 201, height = 56, group = null, slot = 96, slotHeight = 56,
            titles = emptyList(), native = emptyList(), minimumSlot = 48, contentLeft = 40, contentRight = 201))

        assertEquals(80, layout.slotWidth)
        assertEquals(160, layout.rect.width)
        assertTrue(layout.rect.left >= 40)
        assertTrue(layout.rect.right <= 201)
    }

    @Test fun `invalid and empty host dimensions have no placement`() {
        assertNull(place(width = 0))
        assertNull(place(width = -1))
        assertNull(place(height = 0))
        assertNull(place(height = -1))
        assertNull(place(slot = 0))
        assertNull(place(slot = -1))
        assertNull(place(slotHeight = 0))
        assertNull(place(slotHeight = -1))
        assertNull(place(contentLeft = 100, contentRight = 100))
    }

    @Test fun `edge touching and empty rectangles are not overlaps`() {
        val rect = MomentsButtonRect(10, 10, 20, 20)
        assertTrue(rect.intersects(MomentsButtonRect(19, 19, 30, 30)))
        assertFalse(rect.intersects(MomentsButtonRect(20, 10, 30, 20)))
        assertFalse(rect.intersects(MomentsButtonRect(10, 20, 20, 30)))
        assertFalse(rect.intersects(MomentsButtonRect(15, 10, 15, 20)))
        assertFalse(MomentsButtonRect(20, 10, 10, 20).intersects(rect))
    }

    @Test fun `varying screen widths titles and native positions always remain within safe bounds`() {
        var checked = 0
        for (width in listOf(240, 320, 480, 720, 1080, 1440)) {
            for (height in listOf(56, 164)) {
                for (slot in listOf(24, 48, 96, 192)) {
                    for (titleCenter in listOf(width / 3, width / 2, width * 2 / 3)) {
                        for (titleWidth in listOf(width / 6, width / 3, width / 2)) {
                            val movingTitle = MomentsButtonRect(titleCenter - titleWidth / 2, 0,
                                titleCenter + titleWidth / 2, height)
                            val back = MomentsButtonRect(0, 0, height, height)
                            val action = MomentsButtonRect(width - 48, 0, width, height)
                            val layout = place(width, height, action, slot, height, listOf(movingTitle),
                                listOf(back, action), gap = 4, minimumSlot = 24) ?: continue
                            checked++
                            assertTrue(layout.rect.left >= 0)
                            assertTrue(layout.rect.right <= width)
                            assertTrue(layout.rect.top >= 0)
                            assertTrue(layout.rect.bottom <= height)
                            assertEquals(layout.slotWidth * 2, layout.rect.width)
                            assertTrue(layout.slotWidth in 24..slot)
                            listOf(movingTitle, back, action).forEach { obstacle ->
                                assertFalse("host=$width title=$movingTitle overlay=${layout.rect}", layout.rect.intersects(obstacle))
                            }
                        }
                    }
                }
            }
        }
        assertTrue("Expected many actual visible placements, got $checked", checked > 200)
    }
}
