package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Test

class MomentsButtonAlignmentTest {
    @Test fun `expanded header centers overlay on the lower icon group`() {
        assertEquals(
            692,
            momentsButtonTopForGroup(hostHeight = 1_000, groupTop = 700, groupHeight = 80, overlayHeight = 96),
        )
    }

    @Test fun `collapsed header clamps overlay to the top edge`() {
        assertEquals(
            0,
            momentsButtonTopForGroup(hostHeight = 1_000, groupTop = 20, groupHeight = 56, overlayHeight = 96),
        )
    }

    @Test fun `group translation participates in the centered position`() {
        assertEquals(
            130,
            momentsButtonTopForGroup(
                hostHeight = 600,
                groupTop = 100,
                groupHeight = 80,
                overlayHeight = 100,
                groupTranslationY = 40f,
            ),
        )
    }

    @Test fun `overlay position clamps to both host edges`() {
        assertEquals(
            0,
            momentsButtonTopForGroup(hostHeight = 200, groupTop = -100, groupHeight = 40, overlayHeight = 80),
        )
        assertEquals(
            120,
            momentsButtonTopForGroup(hostHeight = 200, groupTop = 180, groupHeight = 40, overlayHeight = 80),
        )
    }

    @Test fun `nonpositive dimensions fall back to zero`() {
        assertEquals(0, momentsButtonTopForGroup(hostHeight = 0, groupTop = 10, groupHeight = 20, overlayHeight = 20))
        assertEquals(0, momentsButtonTopForGroup(hostHeight = 100, groupTop = 10, groupHeight = 0, overlayHeight = 20))
        assertEquals(0, momentsButtonTopForGroup(hostHeight = 100, groupTop = 10, groupHeight = 20, overlayHeight = 0))
        assertEquals(0, momentsButtonTopForGroup(hostHeight = -1, groupTop = 10, groupHeight = 20, overlayHeight = 20))
        assertEquals(0, momentsButtonTopForGroup(hostHeight = 100, groupTop = 10, groupHeight = -1, overlayHeight = 20))
        assertEquals(0, momentsButtonTopForGroup(hostHeight = 100, groupTop = 10, groupHeight = 20, overlayHeight = -1))
    }

    @Test fun `unclamped overlay center matches the clamped group center`() {
        val hostHeight = 800
        val groupTop = 520
        val groupHeight = 76
        val overlayHeight = 112
        val groupTranslationY = -18.5f
        val overlayTop = momentsButtonTopForGroup(
            hostHeight,
            groupTop,
            groupHeight,
            overlayHeight,
            groupTranslationY,
        )
        val unclampedGroupCenter = groupTop + groupTranslationY + groupHeight / 2f
        val minimumCenter = overlayHeight / 2f
        val maximumCenter = hostHeight - overlayHeight / 2f
        val clampedGroupCenter = unclampedGroupCenter.coerceIn(minimumCenter, maximumCenter)

        assertEquals(clampedGroupCenter, overlayTop + overlayHeight / 2f, 0.5f)
    }
}
