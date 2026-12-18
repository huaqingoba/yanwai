package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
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

    @Test fun glassTintsStayNeutralAndReadablyContrastBothBackdropExtremes() {
        val dark = MomentsGlassPalette.DARK_FILL
        val light = MomentsGlassPalette.LIGHT_FILL
        assertEquals(0xFF202935.toInt(), dark)
        assertEquals(0xFFF4F6F8.toInt(), light)
        val red = dark ushr 16 and 255
        val green = dark ushr 8 and 255
        val blue = dark and 255
        assertTrue("dark tint is neutral blue-gray", blue > green && green >= red)
        val lightChannels = intArrayOf(light ushr 16 and 255, light ushr 8 and 255, light and 255)
        assertTrue("light tint remains neutral white", lightChannels.max() - lightChannels.min() <= 4)
        assertTrue("dark tint remains translucent", MomentsGlassPalette.DARK_TINT_ALPHA in 0.64f..0.70f)
        assertTrue("light tint remains translucent", MomentsGlassPalette.LIGHT_TINT_ALPHA in 0.66f..0.70f)
        for ((ink, surface, alpha) in listOf(
            Triple(0xFFFFFFFF.toInt(), dark, MomentsGlassPalette.DARK_TINT_ALPHA),
            Triple(0xFF000000.toInt(), light, MomentsGlassPalette.LIGHT_TINT_ALPHA),
        )) for (backdrop in listOf(0xFF000000.toInt(), 0xFFFFFFFF.toInt())) {
            val visible = MomentsGlassPalette.composite(surface, backdrop, alpha)
            assertTrue("${Integer.toHexString(ink)} on ${Integer.toHexString(visible)}",
                MomentsGlassPalette.contrastRatio(ink, visible) >= 4.5)
        }
        for (backdrop in listOf(0xFF000000.toInt(), 0xFFFFFFFF.toInt())) {
            val visible = MomentsGlassPalette.composite(light, backdrop, MomentsGlassPalette.LIGHT_TINT_ALPHA)
            assertTrue("WeChat dark-gray ink on ${Integer.toHexString(visible)}",
                MomentsGlassPalette.contrastRatio(0xFF343A40.toInt(), visible) >= 4.5)
        }
    }
}
