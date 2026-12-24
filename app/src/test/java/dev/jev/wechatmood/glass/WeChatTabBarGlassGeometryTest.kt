package dev.jev.wechatmood.glass

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WeChatTabBarGlassGeometryTest {
    @Test fun capsuleUsesTwelveDpSidesEightDpBottomPlusInsetAndThirtyFourDpRadius() {
        val capsule = requireNotNull(WeChatTabBarGlassGeometry.capsule(400, 160, 2f, 20))
        assertEquals(24f, capsule.left, 0f)
        assertEquals(0f, capsule.top, 0f)
        assertEquals(376f, capsule.right, 0f)
        assertEquals(124f, capsule.bottom, 0f)
        assertEquals(68f, capsule.radius, 0f)
    }

    @Test fun selectedIndexCentersFollowTheAvailableTabSlots() {
        assertEquals(68f, WeChatTabBarGlassGeometry.indicatorCenterX(400, 2f, 4, 0)!!, 0f)
        assertEquals(156f, WeChatTabBarGlassGeometry.indicatorCenterX(400, 2f, 4, 1)!!, 0f)
        assertEquals(332f, WeChatTabBarGlassGeometry.indicatorCenterX(400, 2f, 4, 3)!!, 0f)
        assertEquals(332f, WeChatTabBarGlassGeometry.indicatorCenterX(400, 2f, 4, 20)!!, 0f)
        assertNull(WeChatTabBarGlassGeometry.indicatorCenterX(400, 2f, 0, 0))
    }

    @Test fun indicatorInterpolationUsesSmoothstepAndClampsFractions() {
        assertEquals(10f, WeChatTabBarGlassGeometry.interpolate(10f, 30f, 0f), 0f)
        assertEquals(20f, WeChatTabBarGlassGeometry.interpolate(10f, 30f, .5f), 0f)
        assertEquals(30f, WeChatTabBarGlassGeometry.interpolate(10f, 30f, 1f), 0f)
        assertEquals(10f, WeChatTabBarGlassGeometry.interpolate(10f, 30f, -1f), 0f)
        assertEquals(30f, WeChatTabBarGlassGeometry.interpolate(10f, 30f, 2f), 0f)
    }

    @Test fun capsuleRejectsDimensionsConsumedByInsets() {
        assertNull(WeChatTabBarGlassGeometry.capsule(40, 100, 2f, 0))
        assertNull(WeChatTabBarGlassGeometry.capsule(400, 16, 2f, 0))
    }
}
