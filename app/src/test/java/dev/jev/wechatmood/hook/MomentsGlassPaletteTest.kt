package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsGlassPaletteTest {
    @Test fun nativeOpaqueBackgroundWinsAndTheExtensionNeverUsesTranslucentTint() {
        val nativeDark = 0xFF343C46.toInt()
        val nativeLight = 0xFFF8F9FA.toInt()
        assertEquals(nativeDark, MomentsGlassPalette.fill(nativeDark, darkTheme = false))
        assertEquals(nativeLight, MomentsGlassPalette.fill(nativeLight, darkTheme = true))
        assertEquals(MomentsGlassPalette.DARK_FILL,
            MomentsGlassPalette.fill(0x88202A35.toInt(), darkTheme = true))
        assertEquals(255, MomentsGlassPalette.fill(nativeDark, darkTheme = false) ushr 24)
    }

    @Test fun fallbackColorsAreOpaqueAndKeepReadableNativeInkInBothThemes() {
        val dark = MomentsGlassPalette.DARK_FILL
        val light = MomentsGlassPalette.LIGHT_FILL
        assertEquals(0xFF202935.toInt(), dark)
        assertEquals(0xFFF4F6F8.toInt(), light)
        assertEquals(255, dark ushr 24)
        assertEquals(255, light ushr 24)
        assertEquals(0xFFFFFFFF.toInt(), MomentsGlassPalette.ink(null, darkTheme = true))
        assertEquals(0xFF343A40.toInt(), MomentsGlassPalette.ink(null, darkTheme = false))
        assertTrue(MomentsGlassPalette.contrastRatio(MomentsGlassPalette.ink(null, true), dark) >= 4.5)
        assertTrue(MomentsGlassPalette.contrastRatio(MomentsGlassPalette.ink(null, false), light) >= 4.5)
        assertEquals(0x66FFFFFF, MomentsGlassPalette.divider(null, dark, darkTheme = true))
        assertEquals(0x55767E82, MomentsGlassPalette.divider(null, light, darkTheme = false))
    }
}
