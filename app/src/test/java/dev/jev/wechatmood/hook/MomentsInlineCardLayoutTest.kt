package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsInlineCardLayoutTest {
    @Test fun `row identity requires the captured author body and time to stay stable`() {
        val identity = MomentsInlineRowIdentity("作者甲", "正文甲", "12月20日", "sns-a")

        assertTrue(identity.matches(MomentsInlineRowIdentity("作者甲", "正文甲", "12月20日", "sns-a")))
        assertFalse(identity.matches(MomentsInlineRowIdentity("作者乙", "正文甲", "12月20日", "sns-a")))
        assertFalse(identity.matches(MomentsInlineRowIdentity("作者甲", "正文乙", "12月20日", "sns-a")))
        assertFalse(identity.matches(MomentsInlineRowIdentity("作者甲", "正文甲", "12月21日", "sns-a")))
    }

    @Test fun `empty body rows still reject changed author or time`() {
        val identity = MomentsInlineRowIdentity("作者甲", "", "12月20日")

        assertTrue(identity.matches(MomentsInlineRowIdentity("作者甲", "", "12月20日")))
        assertFalse(identity.matches(MomentsInlineRowIdentity("作者乙", "", "12月20日")))
        assertFalse(identity.matches(MomentsInlineRowIdentity("作者甲", "", "12月21日")))
        assertFalse(identity.matches(MomentsInlineRowIdentity("作者甲", "新正文", "12月20日")))
    }

    @Test fun `item bottom card tracks the content column instead of a full width row`() {
        val aligned = MomentsInlineCardLayout.align(
            parentWidth = 1080,
            parentPaddingLeft = 0,
            parentPaddingRight = 0,
            contentLeft = 112,
            contentRight = 1032,
        )

        assertEquals(112, aligned.leftMargin)
        assertEquals(48, aligned.rightMargin)
        assertEquals(920, aligned.width)
    }

    @Test fun `below time card inside content column does not duplicate the column padding`() {
        val aligned = MomentsInlineCardLayout.align(
            parentWidth = 920,
            parentPaddingLeft = 32,
            parentPaddingRight = 24,
            contentLeft = 32,
            contentRight = 896,
        )

        assertEquals(0, aligned.leftMargin)
        assertEquals(0, aligned.rightMargin)
        assertEquals(864, aligned.width)
    }

    @Test fun `narrow rows and different avatar insets remain bounded and nonnegative`() {
        val cases = listOf(
            Triple(320, 72, 296),
            Triple(658, 108, 626),
            Triple(1440, 168, 1384),
        )
        cases.forEach { (parentWidth, contentLeft, contentRight) ->
            val aligned = MomentsInlineCardLayout.align(parentWidth, 0, 0, contentLeft, contentRight)
            assertEquals(contentLeft, aligned.leftMargin)
            assertEquals(parentWidth - contentRight, aligned.rightMargin)
            assertEquals(contentRight - contentLeft, aligned.width)
            assertTrue(aligned.leftMargin >= 0)
            assertTrue(aligned.rightMargin >= 0)
            assertTrue(aligned.width <= parentWidth)
        }
    }

    @Test fun `out of bounds or reversed content is clamped to the parent's padded width`() {
        val aligned = MomentsInlineCardLayout.align(
            parentWidth = 320,
            parentPaddingLeft = 12,
            parentPaddingRight = 16,
            contentLeft = -40,
            contentRight = 500,
        )

        assertEquals(0, aligned.leftMargin)
        assertEquals(0, aligned.rightMargin)
        assertEquals(292, aligned.width)
        val empty = MomentsInlineCardLayout.align(320, 12, 16, 250, 100)
        assertEquals(238, empty.leftMargin)
        assertEquals(0, empty.width)
        assertEquals(54, empty.rightMargin)
    }
}
