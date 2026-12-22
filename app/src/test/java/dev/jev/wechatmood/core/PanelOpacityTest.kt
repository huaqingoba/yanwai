package dev.jev.wechatmood.core

import org.junit.Assert.assertEquals
import org.junit.Test

class PanelOpacityTest {
    @Test fun normalizesToNearestFiveAndClampsRange() {
        assertEquals(45, PanelOpacity.DEFAULT)
        assertEquals(0, PanelOpacity.MIN)
        assertEquals(100, PanelOpacity.MAX)
        assertEquals(5, PanelOpacity.STEP)
        assertEquals(0, PanelOpacity.normalize(0))
        assertEquals(0, PanelOpacity.normalize(2))
        assertEquals(5, PanelOpacity.normalize(3))
        assertEquals(0, PanelOpacity.normalize(-1))
        assertEquals(0, PanelOpacity.normalize(-500))
        assertEquals(40, PanelOpacity.normalize(40))
        assertEquals(40, PanelOpacity.normalize(42))
        assertEquals(45, PanelOpacity.normalize(43))
        assertEquals(100, PanelOpacity.normalize(98))
        assertEquals(100, PanelOpacity.normalize(100))
        assertEquals(100, PanelOpacity.normalize(999))
        assertEquals(100, PanelOpacity.normalize(Int.MAX_VALUE))
        assertEquals(0, PanelOpacity.normalize(Int.MIN_VALUE))
        for (value in 0..100 step 5) assertEquals(value, PanelOpacity.normalize(value))
    }

    @Test fun fractionUsesTheNormalizedPercent() {
        assertEquals(0f, PanelOpacity.fraction(0), 0f)
        assertEquals(0f, PanelOpacity.fraction(Int.MIN_VALUE), 0f)
        assertEquals(.4f, PanelOpacity.fraction(40), 0f)
        assertEquals(.8f, PanelOpacity.fraction(80), 0f)
        assertEquals(.45f, PanelOpacity.fraction(PanelOpacity.DEFAULT), 0f)
        assertEquals(1f, PanelOpacity.fraction(102), 0f)
        assertEquals(.45f, PanelOpacity.fraction(43), 0f)
    }
}
