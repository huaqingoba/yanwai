package dev.jev.wechatmood.hook

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsGlassPaletteTest {
    @Test fun nativeInkSelectsAContrastingGlassSurfaceIndependentOfSystemTheme() {
        val white = 0xFFFFFFFF.toInt()
        val black = 0xFF000000.toInt()
        assertTrue(MomentsGlassPalette.usesDarkSurface(white))
        assertFalse(MomentsGlassPalette.usesDarkSurface(black))

        for ((ink, surface, alpha) in listOf(
            Triple(white, MomentsGlassPalette.DARK_FILL, MomentsGlassPalette.DARK_TINT_ALPHA),
            Triple(black, MomentsGlassPalette.LIGHT_FILL, MomentsGlassPalette.LIGHT_TINT_ALPHA),
        )) {
            for (backdrop in listOf(black, white)) {
                val visibleSurface = MomentsGlassPalette.composite(surface, backdrop, alpha)
                assertTrue("contrast ${MomentsGlassPalette.contrastRatio(ink, visibleSurface)}",
                    MomentsGlassPalette.contrastRatio(ink, visibleSurface) >= 4.5)
            }
        }
    }
}
