package dev.jev.wechatmood.hook

import dev.jev.wechatmood.glass.GlassMaterial
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

class ReplySwitchPaletteTest {
    @Test fun offTracksAndThumbsRemainDistinctInBothPalettes() {
        for (mode in listOf(0x10, 0x20)) {
            val palette = ReplyPalette(mode)
            val off = ReplySwitchColors.offTrack(palette.soft, palette.muted)
            assertEquals(255, off ushr 24)
            assertNotEquals(palette.accent, off)
            assertTrue("mode=$mode off thumb", contrast(palette.card, off) >= 1.5)
            assertTrue("mode=$mode off outline", contrast(palette.muted, off) >= 2.0)
            assertTrue("mode=$mode on thumb", contrast(palette.onAccent, palette.accent) >= 4.5)
        }
    }

    @Test fun offTrackOutlinesRemainVisibleOverTheGlassPanelAtBackdropExtremes() {
        for (mode in listOf(0x10, 0x20)) {
            val palette = ReplyPalette(mode)
            for (backdrop in listOf(0xFF000000.toInt(), 0xFFFFFFFF.toInt())) {
                val panel = GlassMaterial.mix(backdrop, palette.dialogSurface, GlassMaterial.DIALOG_TINT_ALPHA)
                assertTrue("mode=$mode backdrop=$backdrop off contour", contrast(palette.muted, panel) >= 3.0)
            }
        }
    }

    private fun contrast(first: Int, second: Int): Double {
        fun luminance(color: Int): Double {
            fun channel(shift: Int): Double {
                val value = (color ushr shift and 255) / 255.0
                return if (value <= .04045) value / 12.92 else ((value + .055) / 1.055).pow(2.4)
            }
            return .2126 * channel(16) + .7152 * channel(8) + .0722 * channel(0)
        }
        val low = minOf(luminance(first), luminance(second))
        val high = maxOf(luminance(first), luminance(second))
        return (high + .05) / (low + .05)
    }
}
