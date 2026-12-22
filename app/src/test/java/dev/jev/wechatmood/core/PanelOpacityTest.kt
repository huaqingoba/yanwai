package dev.jev.wechatmood.core

import org.junit.Assert.assertEquals
import org.junit.Test

class PanelOpacityTest {
    @Test fun normalizesToNearestFiveAndClampsRange() {
        assertEquals(80, PanelOpacity.DEFAULT)
        assertEquals(40, PanelOpacity.normalize(0))
        assertEquals(40, PanelOpacity.normalize(40))
        assertEquals(40, PanelOpacity.normalize(42))
        assertEquals(45, PanelOpacity.normalize(43))
        assertEquals(100, PanelOpacity.normalize(98))
        assertEquals(100, PanelOpacity.normalize(100))
        assertEquals(100, PanelOpacity.normalize(999))
        assertEquals(100, PanelOpacity.normalize(Int.MAX_VALUE))
        assertEquals(40, PanelOpacity.normalize(Int.MIN_VALUE))
    }

    @Test fun fractionUsesTheNormalizedPercent() {
        assertEquals(.4f, PanelOpacity.fraction(40), 0f)
        assertEquals(.8f, PanelOpacity.fraction(80), 0f)
        assertEquals(1f, PanelOpacity.fraction(102), 0f)
        assertEquals(.45f, PanelOpacity.fraction(43), 0f)
    }
}
